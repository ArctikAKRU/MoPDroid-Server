#!/usr/bin/env python3
"""Create, verify, and safely stage build-18414 game data manifests."""

import argparse
import errno
import hashlib
import json
import os
import re
import stat
import struct
import sys
import tempfile
import unicodedata
from pathlib import Path, PurePosixPath

try:
    import fcntl
except ImportError:
    fcntl = None

SCHEMA = "loa-game-data-manifest/v1"
STATE_SCHEMA = "loa-game-data-stage-state/v1"
MARKER_SCHEMA = "loa-game-data-staged/v1"
MARKER_NAME = ".loa-game-data-staged.json"
TMP_PREFIX = ".loa-stage-tmp-"
BUILD = 18414
REQUIRED_ROOTS = ("dbc", "maps", "vmaps", "mmaps", "cameras")
LOCALE_RE = re.compile(r"^[a-z]{2}[A-Z]{2}$")
SHA_RE = re.compile(r"^[0-9a-f]{64}$")
CHUNK = 1024 * 1024
MAX_COMPONENT_BYTES = 255
MAX_PATH_BYTES = 4096
PLACEHOLDER_SHA256 = hashlib.sha256(b"\0" * 256).hexdigest()
TERRAIN_SIDECAR_REL = "dbc/terrain-coverage.json"
TERRAIN_SIDECAR_SCHEMA = "loa-terrain-coverage/v1"
FREE_SPACE_MARGIN = 1024 * 1024


class ManifestError(Exception):
    pass


def canonical_json(obj):
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=True)


def manifest_digest(manifest):
    return hashlib.sha256(canonical_json(manifest).encode("utf-8")).hexdigest()


def _validate_rel_path(path):
    if not isinstance(path, str) or not path:
        raise ManifestError("INVALID_PATH empty")
    if any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in path):
        raise ManifestError(f"INVALID_PATH control-character {path!r}")
    if "\\" in path or path.startswith("/") or path.endswith("/"):
        raise ManifestError(f"INVALID_PATH {path!r}")
    try:
        encoded = path.encode("utf-8")
    except UnicodeEncodeError as exc:
        raise ManifestError(f"INVALID_PATH encoding {path!r}") from exc
    if len(encoded) > MAX_PATH_BYTES:
        raise ManifestError(f"INVALID_PATH too-long {path!r}")
    parts = PurePosixPath(path).parts
    if not parts or any(part in ("", ".", "..") for part in parts):
        raise ManifestError(f"INVALID_PATH {path!r}")
    if PurePosixPath(path).as_posix() != path:
        raise ManifestError(f"INVALID_PATH {path!r}")
    if any(len(part.encode("utf-8")) > MAX_COMPONENT_BYTES for part in parts):
        raise ManifestError(f"INVALID_PATH component-too-long {path!r}")
    if parts[0] not in REQUIRED_ROOTS:
        raise ManifestError(f"INVALID_ROOT {path!r}")
    return parts


def _validate_generator(generator):
    if not isinstance(generator, dict):
        raise ManifestError("INVALID_GENERATOR must be object")
    source = generator.get("source")
    if not isinstance(source, str) or not source.strip():
        raise ManifestError("INVALID_GENERATOR missing source")


def _validate_build_locale(build, locale):
    if isinstance(build, bool) or not isinstance(build, int) or build != BUILD:
        raise ManifestError(f"INCOMPATIBLE_BUILD expected={BUILD} got={build!r}")
    if not isinstance(locale, str) or not LOCALE_RE.fullmatch(locale):
        raise ManifestError(f"INVALID_LOCALE {locale!r}")


def validate_manifest(manifest):
    if not isinstance(manifest, dict):
        raise ManifestError("INVALID_MANIFEST not-object")
    expected = {"schema", "build", "locale", "generator", "roots", "coverage", "files"}
    if set(manifest.keys()) != expected:
        raise ManifestError("INVALID_MANIFEST keys")
    if manifest["schema"] != SCHEMA:
        raise ManifestError(f"UNSUPPORTED_SCHEMA {manifest['schema']!r}")
    _validate_build_locale(manifest["build"], manifest["locale"])
    _validate_generator(manifest["generator"])
    roots = manifest["roots"]
    if not isinstance(roots, list) or tuple(roots) != REQUIRED_ROOTS:
        raise ManifestError("INVALID_ROOTS")
    files = manifest["files"]
    if not isinstance(files, list) or not files:
        raise ManifestError("EMPTY_MANIFEST")
    seen = set()
    seen_folded = set()
    paths = []
    counts = {root: 0 for root in REQUIRED_ROOTS}
    for entry in files:
        if not isinstance(entry, dict) or set(entry.keys()) != {"path", "size", "sha256"}:
            raise ManifestError("INVALID_FILE_ENTRY")
        rel = entry["path"]
        parts = _validate_rel_path(rel)
        if rel in seen:
            raise ManifestError(f"DUPLICATE_PATH {rel}")
        folded = unicodedata.normalize("NFC", rel).casefold()
        if folded in seen_folded:
            raise ManifestError(f"CASE_COLLISION {rel}")
        seen.add(rel)
        seen_folded.add(folded)
        paths.append(rel)
        size = entry["size"]
        if isinstance(size, bool) or not isinstance(size, int) or size < 0:
            raise ManifestError(f"INVALID_SIZE {rel}")
        if size == 0 and PurePosixPath(rel).suffix.lower() != ".dbc":
            raise ManifestError(f"INVALID_SIZE {rel}")
        digest = entry["sha256"]
        if not isinstance(digest, str) or not SHA_RE.fullmatch(digest):
            raise ManifestError(f"INVALID_SHA256 {rel}")
        counts[parts[0]] += 1
    if paths != sorted(paths):
        raise ManifestError("UNSORTED_FILES")
    coverage = manifest["coverage"]
    if not isinstance(coverage, dict) or set(coverage.keys()) != set(REQUIRED_ROOTS):
        raise ManifestError("INVALID_COVERAGE_KEYS")
    for root in REQUIRED_ROOTS:
        value = coverage[root]
        if isinstance(value, bool) or not isinstance(value, int) or value < 0:
            raise ManifestError(f"INVALID_COVERAGE {root}")
        if value != counts[root]:
            raise ManifestError(f"COVERAGE_MISMATCH {root} declared={value} actual={counts[root]}")
    return manifest


def load_manifest(path):
    try:
        with open(path, "r", encoding="utf-8") as handle:
            obj = json.load(handle)
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ManifestError(f"MANIFEST_READ_FAILED {exc}") from exc
    validate_manifest(obj)
    return obj


def _lstat_or_none(path):
    try:
        return os.lstat(path)
    except FileNotFoundError:
        return None


def _require_safe_host():
    if fcntl is None or not all(
            hasattr(os, name) for name in ("O_NOFOLLOW", "O_DIRECTORY", "O_NONBLOCK")):
        raise ManifestError("UNSUPPORTED_HOST required POSIX safe-open and flock support")
    for func in (os.open, os.mkdir, os.rename, os.unlink, os.lstat):
        if func not in os.supports_dir_fd:
            raise ManifestError("UNSUPPORTED_HOST required dir_fd operations")


def _real_abs(path):
    return os.path.realpath(os.path.abspath(os.fspath(path)))


def _is_within(child, parent):
    child_real = _real_abs(child)
    parent_real = _real_abs(parent)
    try:
        return os.path.commonpath([child_real, parent_real]) == parent_real
    except ValueError:
        return False


def _fsync_dir(path):
    try:
        fd = os.open(path, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0)
                     | getattr(os, "O_NOFOLLOW", 0))
    except OSError as exc:
        if exc.errno in (errno.EINVAL, errno.ENOTSUP, errno.EOPNOTSUPP):
            return
        raise
    try:
        try:
            os.fsync(fd)
        except OSError as exc:
            if exc.errno not in (errno.EINVAL, errno.ENOTSUP, errno.EOPNOTSUPP):
                raise
    finally:
        os.close(fd)


def _fsync_dir_fd(fd):
    try:
        os.fsync(fd)
    except OSError as exc:
        if exc.errno not in (errno.EINVAL, errno.ENOTSUP, errno.EOPNOTSUPP):
            raise


def _ensure_dir_tree(path):
    path = Path(path)
    st = _lstat_or_none(path)
    if st is not None:
        if stat.S_ISLNK(st.st_mode):
            raise ManifestError(f"SYMLINK_ROOT {path}")
        if not stat.S_ISDIR(st.st_mode):
            raise ManifestError(f"NOT_DIRECTORY {path}")
        return path
    parent = path.parent
    if parent != path:
        _ensure_dir_tree(parent)
    try:
        os.mkdir(path, 0o755)
    except FileExistsError:
        pass
    st = _lstat_or_none(path)
    if st is None:
        raise ManifestError(f"MISSING_ROOT {path}")
    if stat.S_ISLNK(st.st_mode):
        raise ManifestError(f"SYMLINK_ROOT {path}")
    if not stat.S_ISDIR(st.st_mode):
        raise ManifestError(f"NOT_DIRECTORY {path}")
    _fsync_dir(parent)
    return path


def _check_root_dir(root, must_exist=True):
    root = Path(root)
    st = _lstat_or_none(root)
    if st is None:
        if must_exist:
            raise ManifestError(f"MISSING_ROOT {root}")
        return _ensure_dir_tree(root)
    if stat.S_ISLNK(st.st_mode):
        raise ManifestError(f"SYMLINK_ROOT {root}")
    if not stat.S_ISDIR(st.st_mode):
        raise ManifestError(f"NOT_DIRECTORY {root}")
    return root


def _open_root_dir(root):
    try:
        return os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    except OSError as exc:
        if exc.errno == errno.ELOOP:
            raise ManifestError(f"SYMLINK_ROOT {root}") from exc
        raise ManifestError(f"OPEN_ROOT_FAILED {root}: {exc}") from exc


def _open_regular_beneath(root, rel):
    parts = PurePosixPath(rel).parts
    cur_fd = None
    fd = None
    try:
        cur_fd = _open_root_dir(root)
        for part in parts[:-1]:
            try:
                next_fd = os.open(
                    part,
                    os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                    dir_fd=cur_fd,
                )
            except OSError as exc:
                if exc.errno == errno.ELOOP:
                    raise ManifestError(f"SYMLINK_REJECTED {rel}") from exc
                raise ManifestError(f"OPEN_FAILED {rel}: {exc}") from exc
            os.close(cur_fd)
            cur_fd = next_fd
        try:
            fd = os.open(
                parts[-1],
                os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
                dir_fd=cur_fd,
            )
        except OSError as exc:
            if exc.errno == errno.ELOOP:
                raise ManifestError(f"SYMLINK_REJECTED {rel}") from exc
            raise ManifestError(f"OPEN_FAILED {rel}: {exc}") from exc
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            raise ManifestError(f"NOT_REGULAR_FILE {rel}")
        result = fd
        fd = None
        return result, st
    finally:
        if fd is not None:
            os.close(fd)
        if cur_fd is not None:
            os.close(cur_fd)


def _open_regular_nofollow(path, rel=None):
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    try:
        fd = os.open(path, flags)
    except OSError as exc:
        label = rel if rel is not None else str(path)
        raise ManifestError(f"OPEN_FAILED {label}: {exc}") from exc
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            raise ManifestError(f"NOT_REGULAR_FILE {rel if rel is not None else path}")
        return fd, st
    except Exception:
        os.close(fd)
        raise


def _resolve_child(root, rel, must_exist=True):
    parts = PurePosixPath(rel).parts
    root = Path(root)
    st = _lstat_or_none(root)
    if st is None:
        if must_exist:
            raise ManifestError(f"MISSING_ROOT {root}")
        return root.joinpath(*parts), None
    if stat.S_ISLNK(st.st_mode):
        raise ManifestError(f"SYMLINK_ROOT {root}")
    if not stat.S_ISDIR(st.st_mode):
        raise ManifestError(f"NOT_DIRECTORY {root}")
    cur = root
    for index, part in enumerate(parts):
        cur = cur / part
        st = _lstat_or_none(cur)
        if st is None:
            if must_exist:
                raise ManifestError(f"MISSING_PATH {rel}")
            return root.joinpath(*parts), None
        if stat.S_ISLNK(st.st_mode):
            raise ManifestError(f"SYMLINK_REJECTED {rel}")
        if index < len(parts) - 1 and not stat.S_ISDIR(st.st_mode):
            raise ManifestError(f"NOT_DIRECTORY_COMPONENT {rel}")
        if index == len(parts) - 1 and must_exist and not stat.S_ISREG(st.st_mode):
            raise ManifestError(f"NOT_REGULAR_FILE {rel}")
    return cur, st


def _open_regular_nofollow(path, rel=None):
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(path, flags)
    except OSError as exc:
        label = rel if rel is not None else str(path)
        raise ManifestError(f"OPEN_FAILED {label}: {exc}") from exc
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            raise ManifestError(f"NOT_REGULAR_FILE {rel if rel is not None else path}")
        return fd, st
    except Exception:
        os.close(fd)
        raise


def _hash_fd(fd):
    digest = hashlib.sha256()
    total = 0
    while True:
        chunk = os.read(fd, CHUNK)
        if not chunk:
            break
        digest.update(chunk)
        total += len(chunk)
    return total, digest.hexdigest()


def _read_exact_fd(fd, count):
    data = bytearray()
    while len(data) < count:
        chunk = os.read(fd, count - len(data))
        if not chunk:
            break
        data.extend(chunk)
    return bytes(data)


def _validate_format_fd(rel, fd, size):
    suffix = PurePosixPath(rel).suffix.lower()
    if suffix not in (".dbc", ".db2"):
        return
    if size == 0 and suffix == ".dbc":
        return
    try:
        os.lseek(fd, 0, os.SEEK_SET)
    except OSError as exc:
        raise ManifestError(f"FORMAT_READ_FAILED {rel}: {exc}") from exc
    header = _read_exact_fd(fd, 48)
    if suffix == ".dbc":
        if len(header) < 20:
            raise ManifestError(f"SHORT_DBC_HEADER {rel}")
        if header[:4] != b"WDBC":
            raise ManifestError(f"BAD_DBC_MAGIC {rel}")
        count, fields, record_size, string_size = struct.unpack("<IIII", header[4:20])
        if fields == 0 or record_size == 0:
            raise ManifestError(f"BAD_DBC_HEADER {rel}")
        expected = 20 + count * record_size + string_size
        if size < expected:
            raise ManifestError(f"TRUNCATED_DBC {rel}")
        if size > expected:
            raise ManifestError(f"TRAILING_DBC {rel}")
        return
    if len(header) < 32:
        raise ManifestError(f"SHORT_DB2_HEADER {rel}")
    if header[:4] != b"WDB2":
        raise ManifestError(f"BAD_DB2_MAGIC {rel}")
    (count, fields, record_size, string_size, _table_hash,
     build, _unk1) = struct.unpack("<IIIIIII", header[4:32])
    if fields == 0 or record_size == 0:
        raise ManifestError(f"BAD_DB2_HEADER {rel}")
    header_size = 32
    index_size = 0
    if build > 12880:
        if len(header) < 48:
            raise ManifestError(f"SHORT_DB2_HEADER {rel}")
        min_index, max_index, _locale, _unk5 = struct.unpack("<IIII", header[32:48])
        header_size = 48
        if max_index != 0:
            if max_index < min_index:
                raise ManifestError(f"BAD_DB2_HEADER {rel}")
            index_size = (max_index - min_index + 1) * 6
    expected = header_size + index_size + count * record_size + string_size
    if size < expected:
        raise ManifestError(f"TRUNCATED_DB2 {rel}")
    if size > expected:
        raise ManifestError(f"TRAILING_DB2 {rel}")


def _validate_entry_file(rel, root, entry, check_format=True):
    fd, st = _open_regular_beneath(root, rel)
    try:
        size, digest = _hash_fd(fd)
        if st.st_size != entry["size"] or size != entry["size"]:
            raise ManifestError(f"SIZE_MISMATCH {rel}")
        if digest != entry["sha256"]:
            raise ManifestError(f"HASH_MISMATCH {rel}")
        if check_format:
            _validate_format_fd(rel, fd, size)
    finally:
        os.close(fd)


def _write_text_atomic(path, text, mode=0o600):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".tmp-", dir=str(path.parent))
    try:
        os.fchmod(fd, mode)
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(text)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp, path)
        _fsync_dir(path.parent)
    except BaseException:
        try:
            os.unlink(tmp)
        except FileNotFoundError:
            pass
        raise


def _scan_root(data_dir, root_name):
    base = _check_root_dir(Path(data_dir) / root_name, must_exist=True)
    results = []

    def walk(cur, rel_parts):
        try:
            with os.scandir(cur) as iterator:
                entries = sorted(iterator, key=lambda item: item.name)
        except OSError as exc:
            raise ManifestError(f"SCAN_FAILED {exc}") from exc
        for entry in entries:
            rel = "/".join(rel_parts + [entry.name])
            _validate_rel_path(rel)
            st = entry.stat(follow_symlinks=False)
            if stat.S_ISLNK(st.st_mode):
                raise ManifestError(f"SYMLINK_REJECTED {rel}")
            if stat.S_ISDIR(st.st_mode):
                walk(Path(entry.path), rel_parts + [entry.name])
            elif stat.S_ISREG(st.st_mode):
                fd, fst = _open_regular_beneath(data_dir, rel)
                try:
                    size, digest = _hash_fd(fd)
                    if size != fst.st_size:
                        raise ManifestError(f"SIZE_CHANGED {rel}")
                    if size == 0:
                        if PurePosixPath(rel).suffix.lower() != ".dbc":
                            raise ManifestError(f"ZERO_SIZE {rel}")
                    else:
                        _validate_format_fd(rel, fd, size)
                finally:
                    os.close(fd)
                if rel.startswith("maps/0860_") and size == 256 and digest == PLACEHOLDER_SHA256:
                    raise ManifestError(f"PLACEHOLDER_MAP_REJECTED {rel}")
                results.append({"path": rel, "size": size, "sha256": digest})
            else:
                raise ManifestError(f"UNSUPPORTED_FILE {rel}")

    walk(base, [root_name])
    return results


def create_manifest(data_dir, build, locale, generator):
    _require_safe_host()
    _validate_build_locale(build, locale)
    _validate_generator(generator)
    data_dir = _check_root_dir(data_dir, must_exist=True)
    files = []
    for root_name in REQUIRED_ROOTS:
        files.extend(_scan_root(data_dir, root_name))
    files.sort(key=lambda item: item["path"])
    counts = {root: 0 for root in REQUIRED_ROOTS}
    for item in files:
        counts[item["path"].split("/", 1)[0]] += 1
    manifest = {
        "schema": SCHEMA,
        "build": build,
        "locale": locale,
        "generator": generator,
        "roots": list(REQUIRED_ROOTS),
        "coverage": counts,
        "files": files,
    }
    validate_manifest(manifest)
    return manifest


def _marker_expected(manifest):
    return {
        "schema": MARKER_SCHEMA,
        "manifest_sha256": manifest_digest(manifest),
        "build": manifest["build"],
        "locale": manifest["locale"],
        "files": len(manifest["files"]),
    }


def _read_marker(root, manifest, require):
    marker_rel = MARKER_NAME
    try:
        fd, _ = _open_regular_beneath(root, marker_rel)
    except ManifestError as exc:
        if "OPEN_FAILED" in str(exc):
            if require:
                raise ManifestError("MISSING_MARKER") from exc
            return False
        raise
    try:
        raw = _read_all_fd(fd)
    finally:
        os.close(fd)
    try:
        obj = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ManifestError("INVALID_MARKER") from exc
    if obj != _marker_expected(manifest):
        raise ManifestError("MARKER_MISMATCH")
    return True


def _read_all_fd(fd):
    chunks = []
    while True:
        chunk = os.read(fd, CHUNK)
        if not chunk:
            break
        chunks.append(chunk)
    return b"".join(chunks)


def _scan_extra_files(root, expected_paths):
    root = Path(root)

    def walk(cur, rel_parts):
        try:
            with os.scandir(cur) as iterator:
                entries = sorted(iterator, key=lambda item: item.name)
        except OSError as exc:
            raise ManifestError(f"SCAN_FAILED {exc}") from exc
        for entry in entries:
            rel = "/".join(rel_parts + [entry.name])
            st = entry.stat(follow_symlinks=False)
            if stat.S_ISLNK(st.st_mode):
                raise ManifestError(f"SYMLINK_REJECTED {rel}")
            if stat.S_ISDIR(st.st_mode):
                walk(Path(entry.path), rel_parts + [entry.name])
            elif stat.S_ISREG(st.st_mode):
                if rel not in expected_paths:
                    raise ManifestError(f"UNEXPECTED_FILE {rel}")
            else:
                raise ManifestError(f"UNSUPPORTED_FILE {rel}")

    for root_name in REQUIRED_ROOTS:
        walk(root / root_name, [root_name])


def _verify_terrain_sidecar(manifest, root, require_terrain_coverage):
    paths = {entry["path"] for entry in manifest["files"]}
    if TERRAIN_SIDECAR_REL not in paths:
        if require_terrain_coverage:
            raise ManifestError("TERRAIN_SOURCE_MISSING")
        return
    fd, _ = _open_regular_beneath(root, TERRAIN_SIDECAR_REL)
    try:
        raw = _read_all_fd(fd)
    finally:
        os.close(fd)
    try:
        sidecar = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ManifestError("TERRAIN_SIDECAR_MISMATCH invalid-json") from exc
    keys = {"schema", "target_build", "header_build", "expected_tiles",
            "present_tiles", "maps_expected", "maps_present",
            "expected_tiles_sha256", "result", "build_override"}
    if not isinstance(sidecar, dict) or set(sidecar.keys()) != keys:
        raise ManifestError("TERRAIN_SIDECAR_MISMATCH keys")
    if sidecar["schema"] != TERRAIN_SIDECAR_SCHEMA or sidecar["result"] != "pass":
        raise ManifestError("TERRAIN_SIDECAR_MISMATCH schema-or-result")
    map_paths = sorted(path for path in paths
                       if path.startswith("maps/") and path.endswith(".map"))
    if sidecar["target_build"] != manifest["build"]:
        raise ManifestError("TERRAIN_SIDECAR_MISMATCH target-build")
    header_build = sidecar["header_build"]
    if header_build is not None and (isinstance(header_build, bool)
                                     or not isinstance(header_build, int)
                                     or header_build <= 0):
        raise ManifestError("TERRAIN_SIDECAR_MISMATCH header-build")
    if sidecar["expected_tiles"] != len(map_paths) or sidecar["present_tiles"] != len(map_paths):
        raise ManifestError("TERRAIN_SIDECAR_MISMATCH tile-counts")
    if sidecar["present_tiles"] != manifest["coverage"]["maps"]:
        raise ManifestError("TERRAIN_SIDECAR_MISMATCH coverage-count")
    expected_hash = hashlib.sha256("".join(path + "\n" for path in map_paths).encode("ascii")).hexdigest()
    if sidecar["expected_tiles_sha256"] != expected_hash:
        raise ManifestError("TERRAIN_SIDECAR_MISMATCH tile-hash")
    map_ids = {path.split("/", 1)[1].split("_", 1)[0] for path in map_paths}
    if sidecar["maps_expected"] != len(map_ids) or sidecar["maps_present"] != len(map_ids):
        raise ManifestError("TERRAIN_SIDECAR_MISMATCH map-counts")
    override = bool(header_build is not None and header_build != manifest["build"])
    if sidecar["build_override"] is not override:
        raise ManifestError("TERRAIN_SIDECAR_MISMATCH build-override")


def verify_data(manifest, root, require_marker=False, allow_marker=True, check_extra=True,
                require_terrain_coverage=False):
    _require_safe_host()
    root = _check_root_dir(root, must_exist=True)
    for root_name in REQUIRED_ROOTS:
        _check_root_dir(root / root_name, must_exist=True)
    expected = {entry["path"] for entry in manifest["files"]}
    for entry in manifest["files"]:
        rel = entry["path"]
        _resolve_child(root, rel, must_exist=True)
        _validate_entry_file(rel, root, entry)
    if check_extra:
        _scan_extra_files(root, expected)
    _read_marker(root, manifest, require=require_marker)
    _verify_terrain_sidecar(manifest, root, require_terrain_coverage)
    return len(manifest["files"])


def _load_or_init_state(state_path, manifest, digest):
    header = {
        "schema": STATE_SCHEMA,
        "manifest_sha256": digest,
        "build": manifest["build"],
        "locale": manifest["locale"],
    }
    entries = {entry["path"]: entry for entry in manifest["files"]}
    existing = set()
    reset = True
    if os.path.lexists(state_path):
        if os.path.islink(state_path) or not os.path.isfile(state_path):
            raise ManifestError(f"INVALID_STATE_PATH {state_path}")
        try:
            fd, _ = _open_regular_beneath(state_path.parent, state_path.name)
            try:
                raw = _read_all_fd(fd)
            finally:
                os.close(fd)
            lines = raw.splitlines(keepends=True)
        except (ManifestError, OSError, UnicodeDecodeError):
            lines = []
        if lines and lines[0].endswith(b"\n"):
            try:
                parsed_header = json.loads(lines[0].decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                parsed_header = None
            if parsed_header == header:
                reset = False
                for index, line in enumerate(lines[1:]):
                    final = index == len(lines) - 2
                    if not line.endswith(b"\n"):
                        if final:
                            try:
                                json.loads(line.decode("utf-8"))
                            except (UnicodeDecodeError, json.JSONDecodeError):
                                break
                        else:
                            reset = True
                            break
                    try:
                        record = json.loads(line.decode("utf-8"))
                    except (UnicodeDecodeError, json.JSONDecodeError):
                        reset = True
                        break
                    if (not isinstance(record, dict)
                            or set(record.keys()) != {"path", "size", "sha256"}):
                        reset = True
                        break
                    rel = record.get("path")
                    entry = entries.get(rel)
                    if (entry is not None and record.get("size") == entry["size"]
                            and record.get("sha256") == entry["sha256"]):
                        existing.add(rel)
                if reset:
                    existing.clear()
    if reset:
        _write_text_atomic(state_path, canonical_json(header) + "\n")
    return existing


def _write_all_fd(fd, data):
    view = memoryview(data)
    while view:
        written = os.write(fd, view)
        if written <= 0:
            raise ManifestError("WRITE_FAILED")
        view = view[written:]


def _append_state(state_path, entry):
    record = {
        "path": entry["path"],
        "size": entry["size"],
        "sha256": entry["sha256"],
    }
    data = (canonical_json(record) + "\n").encode("utf-8")
    flags = os.O_WRONLY | os.O_APPEND | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK
    try:
        fd = os.open(state_path, flags, 0o600)
    except OSError as exc:
        raise ManifestError(f"STATE_OPEN_FAILED {exc}") from exc
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise ManifestError(f"INVALID_STATE_PATH {state_path}")
        _write_all_fd(fd, data)
        os.fsync(fd)
    finally:
        os.close(fd)


def _acquire_stage_lock(state_path):
    lock_path = Path(str(state_path) + ".lock")
    _ensure_dir_tree(lock_path.parent)
    st = _lstat_or_none(lock_path)
    if st is not None:
        if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
            raise ManifestError(f"INVALID_LOCK_PATH {lock_path}")
    try:
        fd = os.open(lock_path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    except OSError as exc:
        raise ManifestError(f"LOCK_OPEN_FAILED {lock_path}: {exc}") from exc
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise ManifestError(f"INVALID_LOCK_PATH {lock_path}")
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            if exc.errno in (errno.EACCES, errno.EAGAIN):
                raise ManifestError("STAGE_LOCKED") from exc
            raise ManifestError(f"LOCK_FAILED {exc}") from exc
        return fd
    except BaseException:
        os.close(fd)
        raise


def _cleanup_stale_temps(root):
    root = Path(root)

    def walk(cur):
        try:
            with os.scandir(cur) as iterator:
                entries = sorted(iterator, key=lambda item: item.name)
        except OSError as exc:
            raise ManifestError(f"SCAN_FAILED {exc}") from exc
        removed = False
        for entry in entries:
            st = entry.stat(follow_symlinks=False)
            if stat.S_ISDIR(st.st_mode):
                walk(Path(entry.path))
            elif stat.S_ISREG(st.st_mode) and entry.name.startswith(TMP_PREFIX):
                try:
                    os.unlink(entry.path)
                except FileNotFoundError:
                    pass
                removed = True
            elif stat.S_ISLNK(st.st_mode):
                raise ManifestError(f"SYMLINK_REJECTED {entry.name}")
        if removed:
            _fsync_dir(cur)

    walk(root)


def _open_target_parent_fd(target, rel):
    parts = PurePosixPath(rel).parts
    cur_fd = _open_root_dir(target)
    try:
        for part in parts[:-1]:
            try:
                next_fd = os.open(
                    part,
                    os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                    dir_fd=cur_fd,
                )
            except FileNotFoundError:
                try:
                    os.mkdir(part, 0o755, dir_fd=cur_fd)
                except FileExistsError:
                    pass
                except OSError as exc:
                    raise ManifestError(f"TARGET_MKDIR_FAILED {rel}: {exc}") from exc
                _fsync_dir_fd(cur_fd)
                try:
                    next_fd = os.open(
                        part,
                        os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                        dir_fd=cur_fd,
                    )
                except OSError as exc:
                    if exc.errno == errno.ELOOP:
                        raise ManifestError(f"SYMLINK_REJECTED {rel}") from exc
                    raise ManifestError(f"TARGET_OPEN_FAILED {rel}: {exc}") from exc
            except OSError as exc:
                if exc.errno == errno.ELOOP:
                    raise ManifestError(f"SYMLINK_REJECTED {rel}") from exc
                if exc.errno == errno.ENOTDIR:
                    raise ManifestError(f"NOT_DIRECTORY_COMPONENT {rel}") from exc
                raise ManifestError(f"TARGET_OPEN_FAILED {rel}: {exc}") from exc
            os.close(cur_fd)
            cur_fd = next_fd
        return cur_fd, parts[-1]
    except BaseException:
        os.close(cur_fd)
        raise


def _atomic_write_fd(dir_fd, filename, data, mode):
    tmp_name = TMP_PREFIX + os.urandom(8).hex()
    fd = None
    created = False
    try:
        fd = os.open(
            tmp_name,
            os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
            0o600,
            dir_fd=dir_fd,
        )
        created = True
        _write_all_fd(fd, data)
        os.fsync(fd)
        os.fchmod(fd, mode)
        os.close(fd)
        fd = None
        os.rename(tmp_name, filename, src_dir_fd=dir_fd, dst_dir_fd=dir_fd)
        created = False
        _fsync_dir_fd(dir_fd)
    finally:
        if fd is not None:
            os.close(fd)
        if created:
            try:
                os.unlink(tmp_name, dir_fd=dir_fd)
            except FileNotFoundError:
                pass


def _write_marker(target, manifest):
    target_fd = _open_root_dir(target)
    try:
        data = (canonical_json(_marker_expected(manifest)) + "\n").encode("utf-8")
        _atomic_write_fd(target_fd, MARKER_NAME, data, 0o644)
    finally:
        os.close(target_fd)


def _invalidate_marker(target):
    marker_path = Path(target) / MARKER_NAME
    st = _lstat_or_none(marker_path)
    if st is None:
        return
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        raise ManifestError(f"INVALID_MARKER_PATH {marker_path}")
    try:
        os.unlink(marker_path)
    except FileNotFoundError:
        return
    _fsync_dir(target)


def _existing_dir_or_none(path):
    st = _lstat_or_none(path)
    if st is None:
        return False
    if stat.S_ISLNK(st.st_mode):
        raise ManifestError(f"SYMLINK_ROOT {path}")
    if not stat.S_ISDIR(st.st_mode):
        raise ManifestError(f"NOT_DIRECTORY {path}")
    return True


def _space_check_path(path):
    cur = Path(path)
    while True:
        st = _lstat_or_none(cur)
        if st is not None:
            if stat.S_ISLNK(st.st_mode):
                raise ManifestError(f"SYMLINK_ROOT {cur}")
            if not stat.S_ISDIR(st.st_mode):
                return None
            return cur
        parent = cur.parent
        if parent == cur:
            raise ManifestError("SPACE_CHECK_FAILED")
        cur = parent


def _available_space_bytes(path):
    try:
        st = os.statvfs(path)
    except OSError as exc:
        raise ManifestError(f"SPACE_CHECK_FAILED {exc}") from exc
    return st.f_bavail * st.f_frsize


def _copy_verified_atomic(source_root, target_root, rel, entry):
    src_fd, st = _open_regular_beneath(source_root, rel)
    try:
        if st.st_size != entry["size"]:
            raise ManifestError(f"SOURCE_CHANGED {rel}")
        parent_fd, dest_name = _open_target_parent_fd(target_root, rel)
        try:
            tmp_name = TMP_PREFIX + os.urandom(8).hex()
            tmp_fd = None
            created = False
            try:
                tmp_fd = os.open(
                    tmp_name,
                    os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                    0o600,
                    dir_fd=parent_fd,
                )
                created = True
                digest = hashlib.sha256()
                total = 0
                while True:
                    chunk = os.read(src_fd, CHUNK)
                    if not chunk:
                        break
                    digest.update(chunk)
                    total += len(chunk)
                    _write_all_fd(tmp_fd, chunk)
                os.fsync(tmp_fd)
                os.fchmod(tmp_fd, 0o644)
                os.close(tmp_fd)
                tmp_fd = None
                if total != entry["size"] or digest.hexdigest() != entry["sha256"]:
                    raise ManifestError(f"SOURCE_CHANGED_DURING_COPY {rel}")
                os.rename(tmp_name, dest_name, src_dir_fd=parent_fd, dst_dir_fd=parent_fd)
                created = False
                _fsync_dir_fd(parent_fd)
            finally:
                if tmp_fd is not None:
                    os.close(tmp_fd)
                if created:
                    try:
                        os.unlink(tmp_name, dir_fd=parent_fd)
                    except FileNotFoundError:
                        pass
        finally:
            os.close(parent_fd)
    finally:
        os.close(src_fd)


def stage_data(manifest, source, target, state_path=None, require_terrain_coverage=False):
    _require_safe_host()
    validate_manifest(manifest)
    source = _check_root_dir(source, must_exist=True)
    target_path = Path(target)
    if (_real_abs(source) == _real_abs(target_path)
            or _is_within(target_path, source) or _is_within(source, target_path)):
        raise ManifestError("OVERLAPPING_TREES")
    if state_path is None:
        state_path = str(target_path) + ".stage-state.jsonl"
    state_path = Path(state_path)
    if _is_within(state_path, source) or _is_within(state_path, target_path):
        raise ManifestError(f"STATE_INSIDE_TREE {state_path}")
    verify_data(manifest, source, require_marker=False, allow_marker=False, check_extra=True,
                require_terrain_coverage=require_terrain_coverage)
    lock_fd = _acquire_stage_lock(state_path)
    try:
        existing_valid = set()
        required_bytes = 0
        if _existing_dir_or_none(target_path):
            for root_name in REQUIRED_ROOTS:
                root_path = target_path / root_name
                _existing_dir_or_none(root_path)
        for entry in manifest["files"]:
            rel = entry["path"]
            _, st = _resolve_child(target_path, rel, must_exist=False)
            valid_existing = False
            if st is not None:
                if stat.S_ISDIR(st.st_mode):
                    raise ManifestError(f"TARGET_IS_DIRECTORY {rel}")
                if not stat.S_ISREG(st.st_mode):
                    raise ManifestError(f"TARGET_NOT_REGULAR {rel}")
                try:
                    _validate_entry_file(rel, target_path, entry)
                    valid_existing = True
                except ManifestError:
                    valid_existing = False
            if valid_existing:
                existing_valid.add(rel)
            else:
                required_bytes += entry["size"]
        space_path = _space_check_path(target_path)
        if space_path is not None:
            reserve = max(FREE_SPACE_MARGIN, (required_bytes * 5 + 99) // 100) \
                if required_bytes else 0
            needed_bytes = required_bytes + reserve
            available_bytes = _available_space_bytes(space_path)
            if available_bytes < needed_bytes:
                raise ManifestError(
                    f"INSUFFICIENT_SPACE required={needed_bytes} available={available_bytes}")
        target_path = _check_root_dir(target_path, must_exist=False)
        for root_name in REQUIRED_ROOTS:
            _check_root_dir(target_path / root_name, must_exist=False)
        _invalidate_marker(target_path)
        _cleanup_stale_temps(target_path)
        digest = manifest_digest(manifest)
        state_paths = _load_or_init_state(state_path, manifest, digest)
        reused = 0
        copied = 0
        for entry in manifest["files"]:
            rel = entry["path"]
            if rel in existing_valid:
                reused += 1
            else:
                _copy_verified_atomic(source, target_path, rel, entry)
                copied += 1
            if rel not in state_paths:
                _append_state(state_path, entry)
                state_paths.add(rel)
        verified = verify_data(
            manifest, target_path, require_marker=False, allow_marker=True, check_extra=True,
            require_terrain_coverage=require_terrain_coverage)
        _write_marker(target_path, manifest)
        return verified, reused, copied, str(state_path)
    finally:
        os.close(lock_fd)


def _build_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    create = sub.add_parser("create")
    create.add_argument("--data-dir", required=True)
    create.add_argument("--output", required=True)
    create.add_argument("--build", type=int, default=BUILD)
    create.add_argument("--locale", required=True)
    generator = create.add_mutually_exclusive_group()
    generator.add_argument("--generator-json")
    generator.add_argument("--generator-file")
    verify = sub.add_parser("verify")
    verify.add_argument("--manifest", required=True)
    verify.add_argument("--root", required=True)
    verify.add_argument("--require-marker", action="store_true")
    verify.add_argument("--require-terrain-coverage", action="store_true")
    stage = sub.add_parser("stage")
    stage.add_argument("--manifest", required=True)
    stage.add_argument("--source", required=True)
    stage.add_argument("--target", required=True)
    stage.add_argument("--state")
    stage.add_argument("--require-terrain-coverage", action="store_true")
    return parser


def main(argv=None):
    args = _build_parser().parse_args(argv)
    if args.command == "create":
        try:
            if args.generator_file:
                generator = json.loads(Path(args.generator_file).read_text(encoding="utf-8"))
            else:
                raw_generator = args.generator_json
                if raw_generator is None:
                    raw_generator = '{"source":"owner-supplied-local-files"}'
                generator = json.loads(raw_generator)
            manifest = create_manifest(args.data_dir, args.build, args.locale, generator)
            _write_text_atomic(args.output, json.dumps(manifest, indent=2, sort_keys=True) + "\n")
        except (ManifestError, OSError, json.JSONDecodeError, ValueError) as exc:
            print(f"DATA_MANIFEST_CREATE_FAIL: {exc}", file=sys.stderr)
            return 1
        print(f"DATA_MANIFEST_CREATED files={len(manifest['files'])}")
        return 0
    if args.command == "verify":
        try:
            manifest = load_manifest(args.manifest)
            count = verify_data(
                manifest, args.root,
                require_marker=args.require_marker,
                allow_marker=True,
                check_extra=True,
                require_terrain_coverage=args.require_terrain_coverage,
            )
        except (ManifestError, OSError) as exc:
            print(f"DATA_MANIFEST_VERIFY_FAIL: {exc}", file=sys.stderr)
            return 1
        print(f"DATA_MANIFEST_VERIFY_PASS files={count}")
        return 0
    try:
        manifest = load_manifest(args.manifest)
        count, reused, copied, state = stage_data(
            manifest, args.source, args.target, args.state,
            require_terrain_coverage=args.require_terrain_coverage)
    except (ManifestError, OSError) as exc:
        print(f"DATA_STAGE_FAIL: {exc}", file=sys.stderr)
        return 1
    print(f"DATA_STAGE_PASS files={count} reused={reused} copied={copied} state={state}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
