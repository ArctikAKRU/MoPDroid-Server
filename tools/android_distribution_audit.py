#!/usr/bin/env python3
"""Host-only distribution audit for companion stages, payloads and APKs.

Checks license/attribution completeness, expected native inventory, manifest
provenance shape and prohibited content (game assets, personal database dumps,
archives, private keys, logs and unrelated/third-party components). It does not
replace final release-engineering/legal review, signing or device evidence.

The one archive an APK may have is the server database content prepared by
android_world_seed.py. Unconfirmed redistribution rights for the established
LoA channel are advisory after integrity and provenance checks succeed.
"""
import argparse
import hashlib
import importlib.util
import json
import os
import re
import stat
import sys
import unicodedata
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
STAGE_TOOL = REPO / "tools/android_runtime_stage.py"
SEED_TOOL = REPO / "tools/android_world_seed.py"
SEED_PREFIX = "assets/world/"
ABI = "arm64-v8a"
RUNTIME_ROOTS = ("licenses", "modules", "share", "sql", "templates")
MANIFEST_SCHEMA = "loa-android-runtime-stage/v1"
PAYLOAD_SCHEMA = "loa-android-app-payload/v1"
MAX_PATH_BYTES = 1024
MAX_SCAN_CHUNK = 1024 * 1024

PROHIBITED_SUFFIXES = {
    ".mpq", ".dbc", ".db2", ".wdt", ".adt", ".map", ".vmtile", ".mmtile",
    ".cam", ".wmo", ".m2", ".mdx", ".blp", ".anim", ".skin",
    ".db", ".sqlite", ".sqlite3", ".mdb", ".dump", ".bak", ".backup",
    ".zip", ".tar", ".tgz", ".gz", ".xz", ".bz2", ".7z", ".rar",
    ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore",
    ".log", ".sock", ".pid",
}
PROHIBITED_BASENAMES = {
    "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519",
    "credentials", "credential", "creds", "secrets", "secret",
    "password", "passwd", ".env", "world.sql", "dump.sql",
    "backup.sql", "database.sql", "auth_dump.sql", "characters_dump.sql",
    ".ds_store", "thumbs.db",
}
PROHIBITED_PATH_COMPONENTS = {
    "dbc", "db2", "maps", "vmaps", "mmaps", "cameras",
}
PROHIBITED_MARKERS = (
    (b"emucoach", "PROHIBITED_COMPONENT"),
    (b"begin private key", "PRIVATE_KEY_MATERIAL"),
    (b"begin rsa private key", "PRIVATE_KEY_MATERIAL"),
    (b"begin ec private key", "PRIVATE_KEY_MATERIAL"),
    (b"begin openssh private key", "PRIVATE_KEY_MATERIAL"),
    (b"begin pgp private key", "PRIVATE_KEY_MATERIAL"),
)
# Keyed by staged license filename; all markers are matched case-insensitively.
LICENSE_MARKERS = {
    "Project-COPYING": (b"gnu general public license", b"version 2"),
    "MariaDB-COPYING": (b"gnu general public license", b"version 2"),
    "MariaDB-Connector-C-COPYING.LIB": (
        b"gnu lesser general public license", b"version 2.1"),
    "wolfSSL-COPYING": (b"gnu general public license", b"version 3"),
    "wolfSSL-LICENSING": (b"mariadb server", b"mariadb client libraries", b"gplv2"),
    "OpenSSL-LICENSE.txt": (b"apache license", b"version 2.0"),
    "PCRE2-LICENCE.md": (b"redistribution and use", b"pcre2"),
    "zlib-LICENSE": (b"permission is granted", b"as-is"),
    "Boost-LICENSE_1_0.txt": (b"boost software license",),
    "Readline-COPYING": (b"gnu general public license", b"version 3"),
    "GPL-3.0.txt": (b"gnu general public license", b"version 3"),
    "AGPL-3.0.txt": (b"gnu affero general public license", b"version 3"),
    "MariaDB-THIRDPARTY.txt": (
        b"redistribution and use", b"permission is hereby granted"),
    "NDK-sysroot-NOTICE.txt": (b"android open source project",),
    "THIRD-PARTY-NOTICES.txt": (
        b"stormlib", b"lua.org", b"morgan mcguire", b"genivia",
        b"nemanja trifunovic", b"llvm exceptions", b"redistribution and use"),
    "Recast-License.txt": (b"mikko mononen", b"as-is"),
    "SFMT-LICENSE.txt": (b"mutsuo saito", b"redistribution and use"),
    "bzip2-LICENSE": (b"julian r seward", b"redistribution and use"),
    "fmt-LICENSE.rst": (b"victor zverovich", b"permission is hereby granted"),
}
# Independently reviewed SHA-256 values for staged notice sources. Changing a
# repository mirror or the generated component notice must update this policy
# deliberately rather than silently changing what the audit trusts.
LICENSE_POLICY_SHA256 = {
    "Project-COPYING": "8177f97513213526df2cf6184d8ff986c675afb514d4e68a404010521b880643",
    "MariaDB-COPYING": "240a15a1d0f34d3abca462cdb7e5fb89470967563f16b0e71169e51c1e74cf2b",
    "MariaDB-Connector-C-COPYING.LIB": "dc626520dcd53a22f727af3ee42c770e56c97a64fe3adb063799d8ab032fe551",
    "wolfSSL-LICENSING": "d4952a47f020a56e6ee267e0937b5ba0580b148bc5355216dffaf33d5671b960",
    "wolfSSL-COPYING": "8ceb4b9ee5adedde47b31e975c1d90c73ad27b6b165a1dcd80c7c545eb65b903",
    "OpenSSL-LICENSE.txt": "7d5450cb2d142651b8afa315b5f238efc805dad827d91ba367d8516bc9d49e7a",
    "PCRE2-LICENCE.md": "197d8a73ffee0d6b09adba2f9c677b5f5aede24edf89258a68e48248d010d811",
    "zlib-LICENSE": "e32ff4e00d9d94930537635291da39e7e612703334bf6fde8c7f1686fe8a45a2",
    "Boost-LICENSE_1_0.txt": "c9bff75738922193e67fa726fa225535870d2aa1059f91452c411736284ad566",
    "Readline-COPYING": "8ceb4b9ee5adedde47b31e975c1d90c73ad27b6b165a1dcd80c7c545eb65b903",
    "GPL-3.0.txt": "f51a732c36a182d9489bc3f074b24aff519214acd72207a70aa24ca171e022f2",
    "AGPL-3.0.txt": "57c8ff33c9c0cfc3ef00e650a1cc910d7ee479a8bc509f6c9209a7c2a11399d6",
    "MariaDB-THIRDPARTY.txt": "4179d952c4d5b690bbc4d50e54655093c76e15ee4c5bc6648991a215072109d7",
    "NDK-sysroot-NOTICE.txt": "2905ac5c59628352af990c748a8f4c3675a04f36eca7914612e3068661d2c6a6",
    "THIRD-PARTY-NOTICES.txt": "2ecd9600fc5aa28defb3532d86a0d37cf5715706cf916cdb171453deed411b3f",
    "Recast-License.txt": "5881db2682bc4871837e36b5af4460f59905a7944848221406f841eaa3fda8c4",
    "SFMT-LICENSE.txt": "9d6db9b6702bf80c926b36d61f6282bf48d0a9a8044db2bd31e524aa08ccac0f",
    "bzip2-LICENSE": "4919cfb14a73cd64fcef67b107613970cf1659a09aa675dba31314f373bc7204",
    "fmt-LICENSE.rst": "825c9324e70f8c839c8ba910543dd4a7daee243b86ef960594c11381a19980b8",
    "COMPONENTS.txt": "ce58fc7502287a2dc45910aca11f137dfa5a3faa6f6a0f9102250bb7736d754e",
}
COMPONENT_NOTICE_MARKERS = (
    b"mariadb server", b"connector/c", b"wolfssl 5.9.4", b"openssl", b"pcre2", b"zlib",
    b"boost", b"readline", b"corresponding", b"build scripts", b"relinking",
    b"gpl-2.0", b"lgpl-2.1", b"gpl-3.0", b"agpl-3.0", b"stormlib", b"lua",
    b"g3d", b"gsoap", b"utf8-cpp", b"recast", b"sfmt", b"bzip2", b"fmt",
    b"llvm", b"apache-2.0",
)
ACCOUNT_SEED_RE = re.compile(
    rb"^insert\s+into\s+(?:`?[a-z0-9_]+`?\.)?`?(account(?:_access)?)`?"
    rb"(?:[\s(]|$)")
# The tables of the account and character schemas that may come with rows.
# Everything else there belongs to an account or a character, and a new
# installation has none; an unknown table is refused.
BASE_ROWS = {
    "sql/base/auth.sql": (
        "build_info", "rbac_default_permissions", "rbac_linked_permissions",
        "rbac_permissions", "realm_classes", "realm_diff_stats",
        "realm_races", "realmlist", "updates", "updates_include", "uptime"),
    "sql/base/characters.sql": (
        "addons", "blackmarket_auctions", "creature_respawn",
        "gameobject_respawn", "instance_reset", "pool_quest_save", "updates",
        "updates_include", "worldstates"),
}
INSERT_RE = re.compile(
    rb"\b(?:insert|replace)\s+(?:\w+\s+)*into\b|"
    rb"^\W*(?:insert|replace|load\s+data)\b")
BASE_INSERT_RE = re.compile(rb"^(?:insert|replace)\s+into\s+`(\w+)`[\s(]")


class AuditFailure(Exception):
    pass


def fail(message):
    raise AuditFailure(message)


def check(condition, message):
    if not condition:
        fail(message)


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def load_tool(path):
    spec = importlib.util.spec_from_file_location(
        f"{path.stem}_for_distribution_audit", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


STAGE = load_tool(STAGE_TOOL)
SEED = load_tool(SEED_TOOL)
EXPECTED_LICENSE_FILES = tuple(
    sorted({name for name, _ in STAGE.LICENSE_SOURCES} | {"COMPONENTS.txt"}))
EXPECTED_NATIVE_LIBS = tuple(
    sorted(lib_name for _, lib_name, _, _ in STAGE.NATIVE_BINARIES))


def expected_license_bytes():
    result = {}
    for name, repo_rel in STAGE.LICENSE_SOURCES:
        path = REPO / repo_rel
        check(path.is_file() and not path.is_symlink(),
              f"MISSING_LICENSE_SOURCE {repo_rel}")
        result[name] = path.read_bytes()
    result["COMPONENTS.txt"] = STAGE.COMPONENT_NOTICES.encode("utf-8")
    for name, expected_sha in LICENSE_POLICY_SHA256.items():
        actual_sha = sha256_bytes(result[name])
        check(actual_sha == expected_sha,
              f"LICENSE_POLICY_MISMATCH {name}: {actual_sha} != {expected_sha}")
    return result


def validate_relative_path(rel, label):
    check(isinstance(rel, str) and rel, f"INVALID_PATH {label}")
    check(not rel.startswith("/") and "\\" not in rel,
          f"INVALID_PATH {label}: {rel}")
    check(len(rel.encode("utf-8")) <= MAX_PATH_BYTES,
          f"INVALID_PATH_TOO_LONG {label}: {rel}")
    parts = rel.split("/")
    for part in parts:
        check(part not in ("", ".", ".."),
              f"INVALID_PATH {label}: {rel}")
        check(not any(ord(ch) < 0x20 or ord(ch) == 0x7f for ch in part),
              f"INVALID_PATH_CONTROL {label}: {rel}")
        check(len(part.encode("utf-8")) <= 255,
              f"INVALID_PATH_COMPONENT_TOO_LONG {label}: {rel}")
    return parts


def validate_path_policy(rel, label):
    parts = validate_relative_path(rel, label)
    lowered = [part.casefold() for part in parts]
    name = lowered[-1]
    check(not name.startswith("emucoach"),
          f"PROHIBITED_COMPONENT {label}: {rel}")
    check(name not in PROHIBITED_BASENAMES,
          f"PROHIBITED_FILE {label}: {rel}")
    for part in lowered[:-1]:
        check(part not in PROHIBITED_PATH_COMPONENTS,
              f"PROHIBITED_ASSET_DIRECTORY {label}: {rel}")
    suffix = Path(name).suffix
    check(suffix not in PROHIBITED_SUFFIXES,
          f"PROHIBITED_ASSET_EXTENSION {label}: {rel}")
    if suffix == ".sql":
        allowed = (
            rel.startswith("sql/base/") or
            rel.startswith("sql/updates/") or
            rel.startswith("modules/mod_playerbots/data/sql/") or
            rel == "share/mariadb/bootstrap.sql"
        )
        check(allowed, f"UNEXPECTED_SQL_LOCATION {label}: {rel}")
    return parts


def check_sql_line(line, rel, label):
    line = line.strip().lower()
    check(ACCOUNT_SEED_RE.match(line) is None,
          f"ACCOUNT_PROVISIONING {label}: {rel}")
    if rel.startswith("sql/base/") and INSERT_RE.search(line):
        match = BASE_INSERT_RE.match(line + b" ")
        table = match.group(1).decode() if match else "?"
        check(table in BASE_ROWS.get(rel, ()),
              f"PRESET_PLAYER_DATA {label}: {rel} {table}")


# The bundled wolfSSL 5.9.4 parser (wolfcrypt/src/asn.c) has adjacent,
# NUL-terminated PEM delimiters and cipher labels in its read-only data.
# Recognize exactly one reviewed table in the three TLS executables.
# No DER/PEM body is present. Hashing, ELF validation and source comparison
# always see the original bytes. A changed or split table fails closed.
WOLFSSL_PROGRAMS = {"libmariadbd.so", "libmariadb_cli.so", "libmariadb_admin.so"}
PEM_TABLE_START = b"\0-----" + b"BEGIN EC " + b"PRIVATE KEY-----\0"
PEM_TABLE_SIZE = 731
PEM_TABLE_SHA256 = "ddfa13147291a2864400eee9819acf988fffa28df37a9cb0b7a259a25270646c"


def scan_stream(handle, rel, label, sql_file, allow_elf=False):
    check_parser = allow_elf and rel in WOLFSSL_PROGRAMS
    max_marker = max(len(marker) for marker, _ in PROHIBITED_MARKERS)
    tail = b""
    first = True
    line_tail = b""
    while True:
        chunk = handle.read(MAX_SCAN_CHUNK)
        if not chunk:
            break
        if first:
            if not allow_elf:
                check(not chunk.startswith(b"\x7fELF"),
                      f"PROHIBITED_ELF_ASSET {label}: {rel}")
            first = False
        if check_parser:
            pos = chunk.find(PEM_TABLE_START)
            if pos >= 0:
                end = pos + PEM_TABLE_SIZE
                check(hashlib.sha256(chunk[pos:end]).hexdigest() == PEM_TABLE_SHA256,
                      f"PRIVATE_KEY_MATERIAL {label}: {rel}")
                chunk = chunk[:pos] + bytes(PEM_TABLE_SIZE) + chunk[end:]
                check_parser = False
        lowered = chunk.lower()
        window = tail + lowered
        for marker, code in PROHIBITED_MARKERS:
            check(marker not in window, f"{code} {label}: {rel}")
        tail = window[-max_marker:]
        if sql_file:
            line_tail += chunk
            while b"\n" in line_tail:
                line, line_tail = line_tail.split(b"\n", 1)
                check_sql_line(line, rel, label)
    if sql_file and line_tail:
        check_sql_line(line_tail, rel, label)


def scan_bytes(data, rel, label, sql_file=False, allow_elf=False):
    scan_stream(_BytesReader(data), rel, label, sql_file, allow_elf)


class _BytesReader:
    def __init__(self, data):
        self.data = data
        self.offset = 0

    def read(self, size=-1):
        if size < 0:
            size = len(self.data) - self.offset
        end = min(len(self.data), self.offset + max(0, size))
        chunk = self.data[self.offset:end]
        self.offset = end
        return chunk


class _HashingReader:
    def __init__(self, handle):
        self.handle = handle
        self.digest = hashlib.sha256()
        self.size = 0

    def read(self, size=-1):
        chunk = self.handle.read(size)
        self.digest.update(chunk)
        self.size += len(chunk)
        return chunk


def scan_hashed(opener, rel, label, sql_file=False, allow_elf=False):
    with opener() as handle:
        reader = _HashingReader(handle)
        scan_stream(reader, rel, label, sql_file, allow_elf)
        return reader.size, reader.digest.hexdigest()


NATIVE_BY_ARTIFACT = {
    name: lib_name for name, lib_name, _, _ in STAGE.NATIVE_BINARIES
}


def manifest_native_expectations(manifest, label):
    artifacts = manifest.get("artifacts")
    check(isinstance(artifacts, dict) and
          set(artifacts) == set(NATIVE_BY_ARTIFACT),
          f"MANIFEST_ARTIFACTS_INVALID {label}")
    raw_files = manifest.get("files")
    check(isinstance(raw_files, list) and raw_files,
          f"MANIFEST_FILES_INVALID {label}")
    files = {}
    for item in raw_files:
        check(isinstance(item, dict), f"MANIFEST_FILES_INVALID {label}")
        rel = item.get("path")
        size = item.get("size")
        digest = item.get("sha256")
        check(isinstance(rel, str) and rel not in files,
              f"MANIFEST_FILES_INVALID {label}")
        check(isinstance(size, int) and size >= 0 and
              isinstance(digest, str) and
              re.fullmatch(r"[0-9a-f]{64}", digest) is not None,
              f"MANIFEST_FILES_INVALID {label}: {rel}")
        files[rel] = (size, digest)
    expected = {}
    for name, lib_name in NATIVE_BY_ARTIFACT.items():
        info = artifacts.get(name)
        check(isinstance(info, dict),
              f"MANIFEST_ARTIFACT_INVALID {label}: {name}")
        rel = info.get("path")
        check(rel == f"lib/{ABI}/{lib_name}",
              f"MANIFEST_ARTIFACT_INVALID {label}: {name}")
        check(rel in files,
              f"MANIFEST_ARTIFACT_MISSING {label}: {name}")
        size, digest = files[rel]
        check(info.get("size") == size and info.get("sha256") == digest,
              f"MANIFEST_ARTIFACT_MISMATCH {label}: {name}")
        expected[lib_name] = (size, digest)
    return files, expected


def validate_native_elf(handle, rel, label, size):
    header = handle.read(64)
    check(len(header) >= 4, f"NATIVE_ELF_TRUNCATED {label}: {rel}")
    check(header[:4] == b"\x7fELF", f"NATIVE_NOT_ELF {label}: {rel}")
    check(len(header) == 64, f"NATIVE_ELF_TRUNCATED {label}: {rel}")
    check(header[4] == 2, f"NATIVE_ELF_CLASS {label}: {rel}")
    check(header[5] == 1, f"NATIVE_ELF_ENDIAN {label}: {rel}")
    check(int.from_bytes(header[16:18], "little") == STAGE.ET_DYN,
          f"NATIVE_ELF_TYPE {label}: {rel}")
    check(int.from_bytes(header[18:20], "little") == STAGE.EM_AARCH64,
          f"NATIVE_ELF_MACHINE {label}: {rel}")
    e_phoff = int.from_bytes(header[32:40], "little")
    e_ehsize = int.from_bytes(header[52:54], "little")
    e_phentsize = int.from_bytes(header[54:56], "little")
    e_phnum = int.from_bytes(header[56:58], "little")
    check(e_ehsize == 64 and e_phentsize == 56 and 1 <= e_phnum <= 1024,
          f"NATIVE_ELF_HEADER {label}: {rel}")
    check(e_phoff >= 64 and
          e_phoff + e_phnum * e_phentsize <= size,
          f"NATIVE_ELF_PROGRAM_HEADERS {label}: {rel}")


def audit_runtime_entries(entries, label):
    """Audit runtime entries.

    entries: list of (relative_path, size, open_binary_callable).
    Returns (source_revision, entry_count, license_count, manifest).
    """
    seen = {}
    for rel, size, opener in entries:
        folded = unicodedata.normalize("NFC", rel).casefold()
        check(folded not in seen,
              f"CASE_COLLISION {label}: {seen.get(folded)} / {rel}")
        seen[folded] = rel

    observed = {}
    licenses = {}
    manifest_bytes = None
    for rel, size, opener in entries:
        parts = validate_path_policy(rel, label)
        if parts[0] not in RUNTIME_ROOTS and rel != "manifest.json":
            fail(f"PROHIBITED_RUNTIME_PATH {label}: {rel}")
        with opener() as handle:
            if rel == "manifest.json":
                manifest_bytes = handle.read()
                check(len(manifest_bytes) <= 64 * 1024 * 1024,
                      f"MANIFEST_TOO_LARGE {label}")
                scan_bytes(manifest_bytes, rel, label)
                observed[rel] = (len(manifest_bytes),
                                 sha256_bytes(manifest_bytes))
                continue
            if rel.startswith("licenses/"):
                check(len(parts) == 2, f"UNEXPECTED_LICENSE_PATH {label}: {rel}")
                name = parts[1]
                check(name in EXPECTED_LICENSE_FILES,
                      f"UNEXPECTED_LICENSE_FILE {label}: {rel}")
                data = handle.read()
                licenses[name] = data
                scan_bytes(data, rel, label)
                observed[rel] = (len(data), sha256_bytes(data))
                continue
            is_sql = rel.endswith(".sql")
            observed[rel] = scan_hashed(opener, rel, label, is_sql)

    check(manifest_bytes is not None, f"MISSING_MANIFEST {label}")
    try:
        manifest = json.loads(manifest_bytes.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as exc:
        fail(f"MANIFEST_INVALID {label}: {exc}")
    check(isinstance(manifest, dict) and
          manifest.get("schema") == MANIFEST_SCHEMA,
          f"MANIFEST_SCHEMA_INVALID {label}")
    provenance = manifest.get("provenance")
    check(isinstance(provenance, dict) and
          re.fullmatch(r"[0-9a-f]{40}",
                       str(provenance.get("source_revision", ""))) is not None,
          f"MANIFEST_PROVENANCE_INVALID {label}")
    revision = provenance["source_revision"]

    expected = expected_license_bytes()
    missing = sorted(set(expected) - set(licenses))
    check(not missing, f"MISSING_LICENSE_FILE {label}: {missing[:5]}")
    for name in sorted(expected):
        data = licenses[name]
        if name == "COMPONENTS.txt":
            check(data == expected[name],
                  f"COMPONENTS_NOTICE_STALE {label}")
            lowered = data.lower()
            for marker in COMPONENT_NOTICE_MARKERS:
                check(marker in lowered,
                      f"COMPONENTS_NOTICE_INCOMPLETE {label}: {marker!r}")
            continue
        check(sha256_bytes(data) == sha256_bytes(expected[name]),
              f"LICENSE_MIRROR_MISMATCH {label}: {name}")
        lowered = data.lower()
        for marker in LICENSE_MARKERS[name]:
            check(marker in lowered,
                  f"LICENSE_TEXT_INCOMPLETE {label}: {name}")

    all_files, _ = manifest_native_expectations(manifest, label)
    runtime_expected = {rel: entry for rel, entry in all_files.items()
                        if not rel.startswith(f"lib/{ABI}/")}
    check(set(observed) == set(runtime_expected) | {rel for rel in observed
                                                    if rel == "manifest.json"},
          f"MANIFEST_FILE_SET_MISMATCH {label}")
    for rel, entry in runtime_expected.items():
        check(rel in observed and observed[rel] == entry,
              f"MANIFEST_FILE_MISMATCH {label}: {rel}")
    check(len(runtime_expected) + 1 == len(observed) or
          set(runtime_expected) == set(observed) - {"manifest.json"},
          f"MANIFEST_FILE_SET_MISMATCH {label}")
    check(all_files.get("manifest.json") is None,
          f"MANIFEST_SELF_ENTRY {label}")
    return revision, len(entries), len(licenses), manifest


def audit_native_entries(entries, label, expected_native):
    observed = {}
    for rel, size, opener in entries:
        validate_relative_path(rel, label)
        parts = rel.split("/")
        check(len(parts) == 1, f"UNEXPECTED_NATIVE_PATH {label}: {rel}")
        name = parts[0]
        check(name in EXPECTED_NATIVE_LIBS,
              f"UNEXPECTED_NATIVE_LIBRARY {label}: {name}")
        check(name not in observed, f"DUPLICATE_NATIVE_LIBRARY {label}: {name}")
        expected_size, expected_sha = expected_native.get(name, (-1, ""))
        check(size == expected_size,
              f"NATIVE_LIBRARY_MANIFEST_MISMATCH {label}: {name}")
        with opener() as handle:
            validate_native_elf(handle, rel, label, size)
            handle.seek(0)
            scan_stream(handle, rel, label, False, allow_elf=True)
            handle.seek(0)
            digest = hashlib.sha256()
            while True:
                chunk = handle.read(MAX_SCAN_CHUNK)
                if not chunk:
                    break
                digest.update(chunk)
        check(digest.hexdigest() == expected_sha,
              f"NATIVE_LIBRARY_MANIFEST_MISMATCH {label}: {name}")
        observed[name] = True
    missing = sorted(set(expected_native) - set(observed))
    extra = sorted(set(observed) - set(expected_native))
    check(not missing, f"MISSING_NATIVE_LIBRARY {label}: {missing[:5]}")
    check(not extra, f"UNEXPECTED_NATIVE_LIBRARY {label}: {extra[:5]}")
    return len(observed)


def audit_world_seed(entries, label, private_test):
    """Report the verified rights evidence independently of technical acceptance."""
    if not entries:
        return "none"
    try:
        info = SEED.verify_seed(dict(entries))
    except (SEED.SeedFailure, zipfile.BadZipFile) as exc:
        fail(f"{exc} {label}")
    if private_test:
        return "private_test_only"
    if info["distributable"]:
        return "distributable"
    print(f"ANDROID_DISTRIBUTION_AUDIT_WARN WORLD_SEED_RIGHTS_UNCONFIRMED {label}: "
          "verified LoA seed, redistribution rights remain unconfirmed",
          file=sys.stderr)
    return "rights_unconfirmed"


def audit_filesystem_target(root, kind, private_test=False):
    root = Path(root)
    check(root.is_dir() and not root.is_symlink(),
          f"TARGET_DIRECTORY_INVALID {kind}")
    runtime_entries = []
    native_entries = []
    seed_entries = []
    for current, dirs, names in os.walk(root, followlinks=False):
        current_path = Path(current)
        for name in dirs:
            path = current_path / name
            check(not path.is_symlink(), f"SYMLINK_DIRECTORY {kind}: {path}")
        for name in names:
            path = current_path / name
            check(not path.is_symlink(), f"SYMLINK {kind}: {path}")
            check(path.is_file(), f"UNSUPPORTED_FILE {kind}: {path}")
            rel = path.relative_to(root).as_posix()
            if kind == "stage":
                if rel.startswith("lib/"):
                    check(rel.startswith(f"lib/{ABI}/"),
                          f"UNEXPECTED_ABI {kind}: {rel}")
                    lib_rel = rel[len(f"lib/{ABI}/"):]
                    native_entries.append((
                        lib_rel, path.stat().st_size,
                        lambda p=path: open(p, "rb")))
                    continue
                runtime_entries.append((
                    rel, path.stat().st_size,
                    lambda p=path: open(p, "rb")))
            elif kind == "payload":
                if rel.startswith("jniLibs/"):
                    check(rel.startswith(f"jniLibs/{ABI}/"),
                          f"UNEXPECTED_ABI {kind}: {rel}")
                    lib_rel = rel[len(f"jniLibs/{ABI}/"):]
                    native_entries.append((
                        lib_rel, path.stat().st_size,
                        lambda p=path: open(p, "rb")))
                    continue
                if rel.startswith("assets/runtime/"):
                    runtime_entries.append((
                        rel[len("assets/runtime/"):], path.stat().st_size,
                        lambda p=path: open(p, "rb")))
                    continue
                if rel.startswith(SEED_PREFIX):
                    seed_entries.append((rel[len(SEED_PREFIX):],
                                         lambda p=path: open(p, "rb")))
                    continue
                if rel == "payload.json":
                    data = path.read_bytes()
                    scan_bytes(data, rel, kind)
                    try:
                        info = json.loads(data.decode("utf-8"))
                    except (UnicodeDecodeError, ValueError) as exc:
                        fail(f"PAYLOAD_INFO_INVALID {kind}: {exc}")
                    check(isinstance(info, dict) and
                          info.get("schema") == PAYLOAD_SCHEMA,
                          f"PAYLOAD_SCHEMA_INVALID {kind}")
                    continue
                fail(f"UNEXPECTED_PAYLOAD_PATH {kind}: {rel}")
            else:
                fail(f"UNSUPPORTED_TARGET_KIND {kind}")
    revision, runtime_files, license_count, manifest = audit_runtime_entries(
        runtime_entries, kind)
    _, expected_native = manifest_native_expectations(manifest, kind)
    native_count = audit_native_entries(
        native_entries, kind, expected_native)
    if kind == "payload":
        info_path = root / "payload.json"
        check(info_path.is_file(), f"MISSING_PAYLOAD_INFO {kind}")
        info = json.loads(info_path.read_text(encoding="utf-8"))
        check(info.get("source_revision") == revision,
              f"PAYLOAD_SOURCE_REVISION_MISMATCH {kind}")
    world = audit_world_seed(seed_entries, kind, private_test)
    return (revision, runtime_files + len(seed_entries), license_count,
            native_count, world)


APK_ALLOWED_TOP = {"AndroidManifest.xml", "resources.arsc", "classes.dex"}
APK_META_RE = re.compile(
    r"META-INF/(?:MANIFEST\.MF|[A-Za-z0-9_.-]+\.(?:SF|RSA|DSA|EC))")


def apk_entry_allowed(rel):
    if rel in APK_ALLOWED_TOP:
        return True
    if rel.startswith("res/"):
        return True
    return APK_META_RE.fullmatch(rel) is not None


def audit_apk(apk, private_test=False):
    apk = Path(apk)
    check(apk.is_file() and not apk.is_symlink(),
          f"TARGET_APK_INVALID {apk}")
    runtime_entries = []
    native_entries = []
    other_entries = []
    seed_entries = []
    with zipfile.ZipFile(apk, "r") as archive:
        check(archive.comment == b"", "APK_ARCHIVE_COMMENT")
        names = [info.filename for info in archive.infolist()
                 if not info.is_dir()]
        check(len(names) == len(set(names)), "APK_DUPLICATE_ENTRY")
        for info in archive.infolist():
            if info.is_dir():
                continue
            rel = info.filename
            validate_relative_path(rel, "apk")
            check((info.flag_bits & 0x1) == 0,
                  f"APK_ENCRYPTED_ENTRY apk: {rel}")
            check(not stat.S_ISLNK(info.external_attr >> 16),
                  f"APK_SYMLINK_ENTRY apk: {rel}")
            if rel.startswith("assets/runtime/"):
                runtime_entries.append((
                    rel[len("assets/runtime/"):], info.file_size,
                    lambda n=rel: archive.open(n, "r")))
            elif rel.startswith(SEED_PREFIX):
                # Stored as it is, so the phone inflates it only once.
                check(info.compress_type == zipfile.ZIP_STORED or
                      not rel.endswith(".zip"),
                      f"WORLD_SEED_COMPRESSED_TWICE apk: {rel}")
                seed_entries.append((rel[len(SEED_PREFIX):],
                                     lambda n=rel: archive.open(n, "r")))
            elif rel.startswith("lib/"):
                check(rel.startswith(f"lib/{ABI}/"),
                      f"UNEXPECTED_ABI apk: {rel}")
                native_entries.append((
                    rel[len(f"lib/{ABI}/"):], info.file_size,
                    lambda n=rel: archive.open(n, "r")))
            else:
                check(apk_entry_allowed(rel),
                      f"UNEXPECTED_APK_ENTRY apk: {rel}")
                other_entries.append((rel, info.file_size,
                                      lambda n=rel: archive.open(n, "r")))
        revision, runtime_files, license_count, manifest = \
            audit_runtime_entries(runtime_entries, "apk")
        _, expected_native = manifest_native_expectations(manifest, "apk")
        native_count = audit_native_entries(
            native_entries, "apk", expected_native)
        for rel, _, opener in other_entries:
            validate_path_policy(rel, "apk")
            with opener() as handle:
                scan_stream(handle, rel, "apk", rel.endswith(".sql"))
        world = audit_world_seed(seed_entries, "apk", private_test)
    return (revision, runtime_files + len(other_entries) + len(seed_entries),
            license_count, native_count, world)


def audit_target(args):
    if args.stage:
        return ("stage",) + audit_filesystem_target(args.stage, "stage")
    if args.payload:
        return ("payload",) + audit_filesystem_target(
            args.payload, "payload", args.private_test)
    if args.apk:
        return ("apk",) + audit_apk(args.apk, args.private_test)
    fail("NO_TARGET")


def main():
    parser = argparse.ArgumentParser(
        description="Audit companion distribution licensing and asset hygiene")
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--stage", help="staged runtime directory")
    group.add_argument("--payload", help="prepared APK payload directory")
    group.add_argument("--apk", help="signed companion APK")
    parser.add_argument("--expected-source-revision",
                        help="optional required source revision")
    parser.add_argument("--private-test", action="store_true",
                        help="label a seeded evaluation build as private test only")
    args = parser.parse_args()
    try:
        (target, revision, runtime_files, license_count, native_count,
         world) = audit_target(args)
        if args.expected_source_revision:
            check(revision == args.expected_source_revision,
                  "AUDIT_SOURCE_REVISION_MISMATCH "
                  f"{revision} != {args.expected_source_revision}")
        print(f"ANDROID_DISTRIBUTION_AUDIT_PASS target={target} "
              f"files={runtime_files} licenses={license_count} "
              f"native_libs={native_count} source_revision={revision} "
              f"known_prohibited_patterns=none world_content={world} "
              f"host_only=yes")
        return 0
    except AuditFailure as exc:
        print(f"ANDROID_DISTRIBUTION_AUDIT_FAIL {exc}")
        return 1
    except (OSError, zipfile.BadZipFile, json.JSONDecodeError) as exc:
        print(f"ANDROID_DISTRIBUTION_AUDIT_FAIL {exc}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
