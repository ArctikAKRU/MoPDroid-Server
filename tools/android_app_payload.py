#!/usr/bin/env python3
"""Build and verify APK input payloads from a staged Android runtime tree.

The staged runtime tree contains native executables under lib/arm64-v8a and
runtime assets under share/, sql/, modules/, templates/ and licenses/, plus a
manifest.json integrity file. An APK must ship native libraries as JNI libs and
the runtime tree under assets/runtime/ (including manifest.json). This tool
verifies the staged manifest and files, then emits that deterministic payload
layout for Android compilation/packaging. It does not build or sign an APK.
"""
import argparse
import hashlib
import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import unicodedata
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
STAGE_SCHEMA = "loa-android-runtime-stage/v1"
PAYLOAD_SCHEMA = "loa-android-app-payload/v1"
ABI = "arm64-v8a"
PLATFORM = "android-30"
NATIVE_DIR = f"lib/{ABI}"
RUNTIME_ROOTS = ("licenses", "modules", "share", "sql", "templates")
REQUIRED_FILES = (
    "licenses/COMPONENTS.txt",
    "share/mariadb/bootstrap.sql",
    "share/mariadb/english/errmsg.sys",
    "share/mariadb/mariadb_upgrade_info",
    "sql/base/auth.sql",
    "sql/base/characters.sql",
    "templates/authserver.conf.in",
    "templates/mariadb.cnf.in",
    "templates/playerbots.conf.in",
    "templates/post-init.sql.in",
    "templates/worldserver.conf.in",
)
REQUIRED_PREFIXES = (
    "modules/mod_playerbots/data/sql/playerbots/",
    "sql/updates/",
)
REQUIRED_ARTIFACTS = (
    "authserver", "companion_backend", "companion_backup",
    "companion_control", "companion_data", "companion_db",
    "companion_runtime", "mapextractor", "mariadb", "mariadb-admin",
    "mariadbd", "mmaps_generator", "my_print_defaults",
    "vmap4assembler", "vmap4extractor", "worldserver",
)
MAX_PATH_BYTES = 1024
MAX_COMPONENT_BYTES = 255
LEGACY_ACCOUNT_MARKERS = (
    b"account-ensure-admin",
    b"COMPANION_DB_ADMIN_OK",
    b"ADMIN_PROVISION_FAILED",
    b"provision_default_admin",
)
ACCOUNT_SEED_RE = re.compile(
    rb"^insert\s+into\s+(?:`?[a-z0-9_]+`?\.)?`?(account(?:_access)?)`?"
    rb"(?:[\s(]|$)")
WORLD_SEED_DIR = "assets/world"
PROTECTED_DIRTY_PATHS = ("tests/loader_inputs_check.py",)


class PayloadFailure(Exception):
    pass


def fail(message):
    raise PayloadFailure(message)


def check(condition, message):
    if not condition:
        fail(message)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        while True:
            chunk = handle.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def fold_path(path):
    normalized = unicodedata.normalize("NFC", path).replace("\u00df", "ss")
    return normalized.lower()


def validate_path(path):
    check(isinstance(path, str) and path, f"INVALID_PATH {path!r}")
    check(not any(ord(ch) < 0x20 or ord(ch) == 0x7f for ch in path),
          f"INVALID_PATH_CONTROL {path!r}")
    check("\\" not in path and not path.startswith("/") and
          not path.endswith("/"), f"INVALID_PATH {path!r}")
    check(len(path.encode("utf-8")) <= MAX_PATH_BYTES,
          f"INVALID_PATH_TOO_LONG {path!r}")
    for part in path.split("/"):
        check(part not in ("", ".", ".."), f"INVALID_PATH {path!r}")
        check(len(part.encode("utf-8")) <= MAX_COMPONENT_BYTES,
              f"INVALID_PATH_COMPONENT_TOO_LONG {path!r}")


def check_provenance_shape(provenance):
    check(isinstance(provenance, dict), "MANIFEST_PROVENANCE_MISSING")
    required = {"source_revision", "source_clean", "submodules",
                "compiler", "sdk", "strip_tool", "build_flags"}
    check(required <= set(provenance),
          "MANIFEST_PROVENANCE_FIELDS_MISSING")
    revision = provenance.get("source_revision")
    check(isinstance(revision, str) and
          re.fullmatch(r"[0-9a-f]{40}", revision) is not None,
          "MANIFEST_PROVENANCE_REVISION_INVALID")
    check(provenance.get("source_clean") is True,
          "MANIFEST_PROVENANCE_SOURCE_NOT_CLEAN")
    check(isinstance(provenance.get("submodules"), dict),
          "MANIFEST_PROVENANCE_SUBMODULES_INVALID")
    check(isinstance(provenance.get("compiler"), str) and
          provenance["compiler"],
          "MANIFEST_PROVENANCE_COMPILER_INVALID")
    sdk = provenance.get("sdk")
    check(isinstance(sdk, dict) and sdk.get("abi") == ABI and
          sdk.get("platform") == PLATFORM,
          "MANIFEST_PROVENANCE_SDK_INVALID")
    strip = provenance.get("strip_tool")
    check(isinstance(strip, dict) and
          isinstance(strip.get("version"), str) and strip["version"] and
          isinstance(strip.get("sha256"), str) and
          re.fullmatch(r"[0-9a-f]{64}", strip["sha256"]) is not None,
          "MANIFEST_PROVENANCE_STRIP_INVALID")
    flags = provenance.get("build_flags")
    check(isinstance(flags, dict) and flags.get("abi") == ABI and
          flags.get("platform") == PLATFORM and
          flags.get("cross_build_only") is True,
          "MANIFEST_PROVENANCE_FLAGS_INVALID")
    return provenance


def provenance_digest(provenance):
    canonical = json.dumps(provenance, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def git_capture(arguments):
    proc = subprocess.run(
        ["git", "-C", str(REPO)] + list(arguments),
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    check(proc.returncode == 0,
          f"GIT_COMMAND_FAILED {' '.join(arguments)}: {proc.stderr.strip()}")
    return proc.stdout


def current_source_state():
    revision = git_capture(["rev-parse", "HEAD"]).strip()
    check(re.fullmatch(r"[0-9a-f]{40}", revision) is not None,
          f"SOURCE_REVISION_INVALID {revision!r}")
    dirty = []
    status = git_capture(["status", "--porcelain", "--untracked-files=normal"])
    for line in status.splitlines():
        if not line:
            continue
        path = line[3:]
        if " -> " in path:
            path = path.split(" -> ", 1)[1]
        path = path.strip('"')
        if path in PROTECTED_DIRTY_PATHS:
            continue
        dirty.append(path)
    check(not dirty, f"SOURCE_TREE_DIRTY {' '.join(dirty[:5])}")
    submodules = {}
    sub_status = git_capture(["submodule", "status", "--recursive"])
    for line in sub_status.splitlines():
        if not line:
            continue
        fields = line[1:].split()
        marker, sha, path = line[0], fields[0], fields[1]
        check(marker == " ", f"SUBMODULE_NOT_CLEAN {marker}{path} {sha}")
        submodules[path] = sha
    return {"source_revision": revision, "submodules": submodules}


def check_stage_source_current(manifest):
    provenance = check_provenance_shape(manifest.get("provenance"))
    current = current_source_state()
    check(current["source_revision"] == provenance["source_revision"],
          "STAGE_SOURCE_REVISION_STALE "
          f"{provenance['source_revision']} != {current['source_revision']}")
    check(current["submodules"] == provenance["submodules"],
          "STAGE_SUBMODULE_REVISION_STALE")


def parse_manifest(raw):
    try:
        manifest = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as exc:
        fail(f"MANIFEST_INVALID {exc}")
    check(isinstance(manifest, dict), "MANIFEST_ROOT_NOT_OBJECT")
    check(manifest.get("schema") == STAGE_SCHEMA, "MANIFEST_SCHEMA_INVALID")
    check(manifest.get("abi") == ABI, "MANIFEST_ABI_INVALID")
    check(manifest.get("cross_build_only") is True,
          "MANIFEST_CROSS_BUILD_LABEL_REQUIRED")
    check_provenance_shape(manifest.get("provenance"))
    packaging = manifest.get("apk_packaging")
    check(isinstance(packaging, dict), "MANIFEST_APK_PACKAGING_MISSING")
    check(packaging.get("native_libs_dir") == NATIVE_DIR,
          "MANIFEST_NATIVE_LIBS_DIR_INVALID")
    check(packaging.get("extract_native_libs") is True,
          "MANIFEST_EXTRACT_NATIVE_LIBS_REQUIRED")
    executables = packaging.get("executables")
    check(isinstance(executables, dict), "MANIFEST_EXECUTABLES_MISSING")

    entries = manifest.get("files")
    check(isinstance(entries, list) and entries, "MANIFEST_NO_FILES")
    files = {}
    folded = set()
    total = 0
    for item in entries:
        check(isinstance(item, dict) and
              set(item.keys()) == {"path", "size", "sha256"},
              "MANIFEST_ENTRY_FIELDS_INVALID")
        path = item["path"]
        validate_path(path)
        first = path.split("/", 1)[0]
        if first == "lib":
            check(path.startswith(NATIVE_DIR + "/"),
                  f"MANIFEST_LIB_OUTSIDE_ABI {path}")
            rest = path[len(NATIVE_DIR) + 1:]
            check(rest and "/" not in rest,
                  f"MANIFEST_LIB_PATH_INVALID {path}")
        else:
            check(first in RUNTIME_ROOTS, f"MANIFEST_INVALID_ROOT {path}")
        size = item["size"]
        check(isinstance(size, int) and not isinstance(size, bool) and size >= 0,
              f"MANIFEST_SIZE_INVALID {path}")
        sha = item["sha256"]
        check(isinstance(sha, str) and len(sha) == 64 and
              all(ch in "0123456789abcdef" for ch in sha),
              f"MANIFEST_SHA256_INVALID {path}")
        check(path not in files, f"MANIFEST_DUPLICATE_PATH {path}")
        key = fold_path(path)
        check(key not in folded, f"MANIFEST_CASE_COLLISION {path}")
        folded.add(key)
        files[path] = (size, sha)
        total += size
    check(manifest.get("file_count") == len(files),
          "MANIFEST_FILE_COUNT_MISMATCH")
    check(manifest.get("total_bytes") == total,
          "MANIFEST_TOTAL_BYTES_MISMATCH")

    artifacts = manifest.get("artifacts")
    check(isinstance(artifacts, dict), "MANIFEST_ARTIFACTS_MISSING")
    check(set(artifacts.keys()) == set(REQUIRED_ARTIFACTS),
          "MANIFEST_ARTIFACTS_INVALID")
    check(isinstance(executables, dict) and
          set(executables.keys()) == set(REQUIRED_ARTIFACTS),
          "MANIFEST_EXECUTABLES_INVALID")
    artifact_paths = {}
    for name, info in artifacts.items():
        check(isinstance(info, dict), f"MANIFEST_ARTIFACT_INVALID {name}")
        path = info.get("path")
        check(path in files, f"MANIFEST_ARTIFACT_FILE_MISSING {name}")
        size, sha = files[path]
        check(info.get("size") == size and info.get("sha256") == sha,
              f"MANIFEST_ARTIFACT_MISMATCH {name}")
        check(path.startswith(NATIVE_DIR + "/"),
              f"MANIFEST_ARTIFACT_PATH_INVALID {name}")
        check(path not in artifact_paths.values(),
              f"MANIFEST_ARTIFACT_PATH_DUPLICATE {name}")
        artifact_paths[name] = path
        exe = executables.get(name)
        check(isinstance(exe, dict) and exe.get("apk_entry") == path,
              f"MANIFEST_EXECUTABLE_ENTRY_INVALID {name}")
    for path in files:
        if path.startswith("lib/"):
            check(path in artifact_paths.values(),
                  f"MANIFEST_UNREFERENCED_LIB {path}")

    runtime = {p: v for p, v in files.items() if not p.startswith("lib/")}
    for required in REQUIRED_FILES:
        check(required in runtime,
              f"MANIFEST_REQUIRED_FILE_MISSING {required}")
    for prefix in REQUIRED_PREFIXES:
        check(any(p.startswith(prefix) for p in runtime),
              f"MANIFEST_REQUIRED_GROUP_MISSING {prefix}")
    for root in RUNTIME_ROOTS:
        check(any(p.startswith(root + "/") for p in runtime),
              f"MANIFEST_REQUIRED_ROOT_MISSING {root}")
    return manifest, runtime, artifact_paths


def walk_files(root, label):
    observed = {}
    for current, dirs, names in os.walk(root, followlinks=False):
        current_path = Path(current)
        for name in dirs:
            path = current_path / name
            check(not path.is_symlink(), f"{label}_SYMLINK_DIRECTORY {path}")
        for name in names:
            path = current_path / name
            check(not path.is_symlink(), f"{label}_SYMLINK {path}")
            check(path.is_file(), f"{label}_UNSUPPORTED_FILE {path}")
            observed[path.relative_to(root).as_posix()] = path
    return observed


def check_account_provisioning_invariants(paths, label):
    for rel, path in sorted(paths.items()):
        if rel.startswith("sql/") or rel.startswith("templates/"):
            data = path.read_bytes()
            for marker in LEGACY_ACCOUNT_MARKERS:
                check(marker not in data,
                      f"{label}_LEGACY_ACCOUNT_HELPER {rel} " +
                      marker.decode("ascii"))
            for line in data.splitlines():
                if ACCOUNT_SEED_RE.match(line.strip().lower()):
                    fail(f"{label}_ACCOUNT_PROVISIONING {rel}")
        if rel.endswith("/libcompanion_db.so"):
            data = path.read_bytes()
            for marker in LEGACY_ACCOUNT_MARKERS:
                check(marker not in data,
                      f"{label}_LEGACY_ACCOUNT_HELPER {rel} " +
                      marker.decode("ascii"))


def load_stage(stage):
    stage = Path(stage)
    check(stage.is_dir() and not stage.is_symlink(),
          f"STAGE_DIRECTORY_INVALID {stage}")
    manifest_path = stage / "manifest.json"
    check(manifest_path.is_file() and not manifest_path.is_symlink(),
          "STAGE_MANIFEST_MISSING")
    raw = manifest_path.read_bytes()
    manifest, runtime, artifact_paths = parse_manifest(raw)
    entries = {item["path"]: (item["size"], item["sha256"])
               for item in manifest["files"]}
    observed = walk_files(stage, "STAGE")
    expected = set(entries) | {"manifest.json"}
    extra = sorted(set(observed) - expected)
    missing = sorted(expected - set(observed))
    check(not extra, f"STAGE_UNEXPECTED_FILES {extra[:5]}")
    check(not missing, f"STAGE_MISSING_FILES {missing[:5]}")
    for rel, (size, sha) in entries.items():
        path = observed[rel]
        check(path.stat().st_size == size, f"STAGE_SIZE_MISMATCH {rel}")
        check(sha256_file(path) == sha, f"STAGE_HASH_MISMATCH {rel}")
    check_account_provisioning_invariants(observed, "STAGE")
    return raw, manifest, runtime, artifact_paths


def copy_verified(source, dest, size, sha, mode, label):
    if dest.exists():
        fail(f"{label}_DEST_EXISTS {dest}")
    dest.parent.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256()
    written = 0
    with open(source, "rb") as src, open(dest, "wb") as dst:
        while True:
            chunk = src.read(1024 * 1024)
            if not chunk:
                break
            written += len(chunk)
            check(written <= size, f"{label}_SIZE_MISMATCH {source}")
            digest.update(chunk)
            dst.write(chunk)
    check(written == size, f"{label}_SIZE_MISMATCH {source}")
    check(digest.hexdigest() == sha, f"{label}_HASH_MISMATCH {source}")
    os.chmod(dest, mode)


def build_payload(stage, output, world_seed=None):
    raw_manifest, manifest, runtime, artifact_paths = load_stage(stage)
    check_stage_source_current(manifest)
    stage = Path(stage)
    output = Path(output).resolve()
    if output.exists() and output.is_symlink():
        fail(f"OUTPUT_SYMLINK {output}")
    output.parent.mkdir(parents=True, exist_ok=True)
    temp = output.parent / f"{output.name}.tmp.{os.getpid()}"
    if temp.exists():
        shutil.rmtree(temp)
    temp.mkdir(parents=True)
    try:
        asset_root = temp / "assets" / "runtime"
        asset_root.mkdir(parents=True)
        entries = {item["path"]: (item["size"], item["sha256"])
                   for item in manifest["files"]}
        for rel in sorted(runtime):
            size, sha = entries[rel]
            copy_verified(stage / rel, asset_root / rel, size, sha, 0o644,
                          "ASSET_COPY")
        manifest_dest = asset_root / "manifest.json"
        manifest_dest.write_bytes(raw_manifest)
        os.chmod(manifest_dest, 0o644)

        libs_root = temp / "jniLibs" / ABI
        libs_root.mkdir(parents=True)
        native = {}
        for name in sorted(artifact_paths):
            rel = artifact_paths[name]
            size, sha = entries[rel]
            dest = libs_root / Path(rel).name
            copy_verified(stage / rel, dest, size, sha, 0o755,
                          "NATIVE_COPY")
            native[name] = {
                "path": f"jniLibs/{ABI}/{dest.name}",
                "size": size,
                "sha256": sha,
            }
        runtime_bytes = sum(entries[rel][0] for rel in runtime)
        provenance = manifest["provenance"]
        info = {
            "schema": PAYLOAD_SCHEMA,
            "abi": ABI,
            "stage_manifest_sha256": hashlib.sha256(raw_manifest).hexdigest(),
            "source_revision": provenance["source_revision"],
            "provenance_sha256": provenance_digest(provenance),
            "runtime_files": len(runtime),
            "runtime_bytes": runtime_bytes,
            "native_libs": native,
            "assets_dir": "assets/runtime",
            "note": (
                "Copy assets/runtime into APK assets/ and jniLibs into the "
                "APK native library inputs. No proprietary game assets are "
                "included."
            ),
        }
        if world_seed is not None:
            info["world_seed"] = add_world_seed(Path(world_seed), temp)
        info_path = temp / "payload.json"
        info_path.write_text(
            json.dumps(info, indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        os.chmod(info_path, 0o644)

        verify_payload(temp)
        backup = output.parent / f"{output.name}.old.{os.getpid()}"
        if output.exists():
            if backup.exists():
                shutil.rmtree(backup)
            os.replace(output, backup)
            os.replace(temp, output)
            shutil.rmtree(backup)
        else:
            os.replace(temp, output)
        return info
    except Exception:
        if temp.exists():
            shutil.rmtree(temp, ignore_errors=True)
        raise


def add_world_seed(source, temp):
    """Copied as it is; verify_payload() checks what it contains."""
    check(source.is_dir() and not source.is_symlink(),
          f"WORLD_SEED_DIRECTORY_INVALID {source}")
    recorded = {}
    for rel, path in sorted(walk_files(source, "WORLD_SEED").items()):
        size, sha = path.stat().st_size, sha256_file(path)
        copy_verified(path, temp / WORLD_SEED_DIR / rel, size, sha, 0o644,
                      "WORLD_SEED_COPY")
        recorded[rel] = {"size": size, "sha256": sha}
    return recorded


def verify_world_seed(output, info):
    """The files the payload records are there; returns their paths."""
    root = output / WORLD_SEED_DIR
    recorded = info.get("world_seed")
    if recorded is None:
        check(not root.exists() and not root.is_symlink(),
              "PAYLOAD_WORLD_SEED_UNRECORDED")
        return set()
    check(root.is_dir() and not root.is_symlink() and
          isinstance(recorded, dict), "PAYLOAD_WORLD_SEED_MISSING")
    observed = {rel: {"size": path.stat().st_size, "sha256": sha256_file(path)}
                for rel, path in walk_files(root, "PAYLOAD_WORLD").items()}
    check(observed and observed == recorded, "PAYLOAD_WORLD_SEED_MISMATCH")
    return {f"{WORLD_SEED_DIR}/{rel}" for rel in observed}


def verify_payload(output):
    output = Path(output).resolve()
    check(output.is_dir() and not output.is_symlink(),
          f"PAYLOAD_DIRECTORY_INVALID {output}")
    info_path = output / "payload.json"
    check(info_path.is_file() and not info_path.is_symlink(),
          "PAYLOAD_INFO_MISSING")
    try:
        info = json.loads(info_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        fail(f"PAYLOAD_INFO_INVALID {exc}")
    check(info.get("schema") == PAYLOAD_SCHEMA, "PAYLOAD_SCHEMA_INVALID")
    check(info.get("abi") == ABI, "PAYLOAD_ABI_INVALID")
    asset_root = output / "assets" / "runtime"
    manifest_path = asset_root / "manifest.json"
    check(manifest_path.is_file() and not manifest_path.is_symlink(),
          "PAYLOAD_MANIFEST_MISSING")
    raw_manifest = manifest_path.read_bytes()
    manifest, runtime, artifact_paths = parse_manifest(raw_manifest)
    check(info.get("stage_manifest_sha256") ==
          hashlib.sha256(raw_manifest).hexdigest(),
          "PAYLOAD_MANIFEST_HASH_MISMATCH")
    provenance = manifest["provenance"]
    check(info.get("source_revision") == provenance["source_revision"],
          "PAYLOAD_SOURCE_REVISION_MISMATCH")
    check(info.get("provenance_sha256") == provenance_digest(provenance),
          "PAYLOAD_PROVENANCE_HASH_MISMATCH")
    entries = {item["path"]: (item["size"], item["sha256"])
               for item in manifest["files"]}

    observed_assets = walk_files(asset_root, "PAYLOAD_ASSET")
    expected_assets = set(runtime) | {"manifest.json"}
    check(set(observed_assets) == expected_assets,
          "PAYLOAD_ASSET_SET_MISMATCH")
    for rel in runtime:
        size, sha = entries[rel]
        path = observed_assets[rel]
        check(path.stat().st_size == size,
              f"PAYLOAD_ASSET_SIZE_MISMATCH {rel}")
        check(sha256_file(path) == sha,
              f"PAYLOAD_ASSET_HASH_MISMATCH {rel}")

    libs_root = output / "jniLibs" / ABI
    observed_libs = walk_files(libs_root, "PAYLOAD_LIB")
    expected_libs = {Path(rel).name: rel for rel in artifact_paths.values()}
    check(set(observed_libs) == set(expected_libs),
          "PAYLOAD_LIB_SET_MISMATCH")
    native = info.get("native_libs")
    check(isinstance(native, dict) and
          set(native.keys()) == set(REQUIRED_ARTIFACTS),
          "PAYLOAD_NATIVE_INFO_INVALID")
    for name, rel in artifact_paths.items():
        size, sha = entries[rel]
        dest = observed_libs[Path(rel).name]
        check(dest.stat().st_size == size,
              f"PAYLOAD_LIB_SIZE_MISMATCH {name}")
        check(sha256_file(dest) == sha,
              f"PAYLOAD_LIB_HASH_MISMATCH {name}")
        recorded = native.get(name, {})
        check(recorded.get("path") == f"jniLibs/{ABI}/{dest.name}" and
              recorded.get("size") == size and
              recorded.get("sha256") == sha,
              f"PAYLOAD_NATIVE_INFO_MISMATCH {name}")

    check(info.get("runtime_files") == len(runtime),
          "PAYLOAD_RUNTIME_COUNT_MISMATCH")
    check(info.get("runtime_bytes") ==
          sum(entries[rel][0] for rel in runtime),
          "PAYLOAD_RUNTIME_BYTES_MISMATCH")
    observed_top = {
        path.relative_to(output).as_posix()
        for path in output.rglob("*") if path.is_file()
    }
    expected_top = (
        {"payload.json", "assets/runtime/manifest.json"} |
        {f"assets/runtime/{rel}" for rel in runtime} |
        {f"jniLibs/{ABI}/{Path(rel).name}"
         for rel in artifact_paths.values()} |
        verify_world_seed(output, info)
    )
    check(observed_top == expected_top, "PAYLOAD_UNEXPECTED_FILES")
    invariant_paths = {
        rel: path for rel, path in observed_assets.items()
        if rel != "manifest.json"
    }
    invariant_paths.update({
        f"{NATIVE_DIR}/{name}": path
        for name, path in observed_libs.items()
    })
    check_account_provisioning_invariants(invariant_paths, "PAYLOAD")
    try:
        audit = load_audit_module()
        # An input for the APK, which is audited again on its own terms.
        audit.audit_filesystem_target(output, "payload", private_test=True)
    except Exception as exc:
        if exc.__class__.__name__ == "AuditFailure":
            fail(str(exc))
        raise
    return info


def load_audit_module():
    path = REPO / "tools/android_distribution_audit.py"
    spec = importlib.util.spec_from_file_location(
        "android_distribution_audit_for_payload", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def check_payload_source_current(output, info):
    manifest_path = Path(output) / "assets/runtime/manifest.json"
    manifest, _, _ = parse_manifest(manifest_path.read_bytes())
    check(info.get("source_revision") ==
          manifest["provenance"]["source_revision"],
          "PAYLOAD_SOURCE_REVISION_MISMATCH")
    check_stage_source_current(manifest)


def emit(message):
    print(message, flush=True)


def main():
    parser = argparse.ArgumentParser(
        description="Prepare verified APK inputs from a staged runtime")
    parser.add_argument("--stage", default="/work/build/android-runtime-stage")
    parser.add_argument("--output", default="/work/build/android-app-payload")
    parser.add_argument("--check", action="store_true",
                        help="verify an existing payload without rebuilding")
    parser.add_argument("--world-seed",
                        help="server database content to include, prepared by "
                             "android_world_seed.py")
    args = parser.parse_args()
    try:
        if args.check:
            info = verify_payload(args.output)
            emit(f"ANDROID_APP_PAYLOAD_VERIFY_PASS "
                 f"runtime_files={info['runtime_files']} "
                 f"native_libs={len(info['native_libs'])} "
                 f"world_seed={'yes' if 'world_seed' in info else 'no'} "
                 f"assets=yes apk=no host_only=yes")
            return 0
        info = build_payload(args.stage, args.output, args.world_seed)
        emit(f"ANDROID_APP_PAYLOAD_PASS runtime_files={info['runtime_files']} "
             f"runtime_bytes={info['runtime_bytes']} "
             f"native_libs={len(info['native_libs'])} "
             f"world_seed={'yes' if 'world_seed' in info else 'no'} "
             f"assets=yes apk=no host_only=yes")
        return 0
    except PayloadFailure as exc:
        emit(f"ANDROID_APP_PAYLOAD_FAIL {exc}")
        return 1
    except OSError as exc:
        emit(f"ANDROID_APP_PAYLOAD_FAIL {exc}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
