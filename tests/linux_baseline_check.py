#!/usr/bin/env python3
"""Reproducible Linux baseline check for the LoA Pandaria playerbots server.

Validates the native Linux x64 build artifacts and toolchain metadata, then
runs the public synthetic database/lifecycle verification suite in order.
"""
import argparse
import os
import re
import shutil
import struct
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_BUILD_DIR = Path("/work/build/linux-x64")
TESTS = (
    ("offline_db_init_check", [sys.executable, "tests/offline_db_init_check.py"],
     "OFFLINE_DB_INIT_PASS"),
    ("game_data_manifest_check", [sys.executable, "tests/game_data_manifest_check.py"],
     "GAME_DATA_MANIFEST_PASS"),
    ("terrain_coverage_check", [sys.executable, "tests/terrain_coverage_check.py"],
     "TERRAIN_COVERAGE_CHECK_PASS"),
    ("terrain_audit_check", [sys.executable, "tests/terrain_audit_check.py"],
     "TERRAIN_AUDIT_CHECK_PASS"),
    ("mmap_audit_check", [sys.executable, "tests/mmap_audit_check.py"],
     "MMAP_AUDIT_CHECK_PASS"),
    ("mmap_coverage_receipt_check",
     [sys.executable, "tests/mmap_coverage_receipt_check.py"],
     "MMAP_COVERAGE_RECEIPT_CHECK_PASS"),
    ("extract_navigation_check",
     [sys.executable, "tests/extract_navigation_check.py"],
     "EXTRACT_NAVIGATION_CHECK_PASS"),
    ("extract_terrain_check",
     [sys.executable, "tests/extract_terrain_check.py"],
     "EXTRACT_TERRAIN_CHECK_PASS"),
    ("mmaps_output_check",
     [sys.executable, "tests/mmaps_output_check.py"],
     "MMAPS_OUTPUT_CHECK_PASS"),
    ("navpath_route_check",
     [sys.executable, "tests/navpath_route_check.py"],
     "NAVPATH_ROUTE_CHECK_PASS"),
    ("authserver_update_only_check", [sys.executable, "tests/authserver_update_only_check.py"],
     "AUTHSERVER_UPDATE_ONLY_PASS"),
    ("authserver_db_update_check", [sys.executable, "tests/authserver_db_update_check.py"],
     "AUTHSERVER_DB_UPDATE_PASS"),
    ("authserver_lifecycle_check", [sys.executable, "tests/authserver_lifecycle_check.py"],
     "AUTHSERVER_LIFECYCLE_PASS"),
    ("worldserver_db_update_check", [sys.executable, "tests/worldserver_db_update_check.py"],
     "WORLDSERVER_DB_UPDATE_PASS"),
    ("db_ensure_running_acceptance", ["bash", "tests/db-ensure-running.test.sh"],
     "ACCEPTANCE_PASS"),
    ("readiness_import_check",
     [sys.executable, "tests/readiness_import_check.py"],
     "READINESS_IMPORT_CHECK_PASS"),
    ("readiness_check", [sys.executable, "tests/readiness_check_test.py"],
     "READINESS_CHECK_PASS"),
    ("stack_lifecycle_check", [sys.executable, "tests/stack_lifecycle_check.py"],
     "STACK_LIFECYCLE_PASS"),
    ("control_contract_check", [sys.executable, "tests/control_contract_check.py"],
     "CONTROL_CONTRACT_PASS"),
    ("cmake_allocator_options_check", [sys.executable, "tests/cmake_allocator_options_check.py"],
     "CMAKE_ALLOCATOR_OPTIONS_PASS"),
    ("companion_db_init_check",
     [sys.executable, "tests/companion_db_init_check.py"],
     "COMPANION_DB_INIT_CHECK_PASS"),
    ("companion_world_import_check",
     [sys.executable, "tests/companion_world_import_check.py"],
     "COMPANION_WORLD_IMPORT_CHECK_PASS"),
    ("android_arm64_portability_check",
     [sys.executable, "tests/android_arm64_portability_check.py"],
     "ANDROID_ARM64_PORTABILITY_CHECK_PASS"),
    ("android_arm64_tools_check",
     [sys.executable, "tests/android_arm64_tools_check.py"],
     "ANDROID_ARM64_TOOLS_CHECK_PASS"),
    ("android_companion_app_check",
     [sys.executable, "tests/android_companion_app_check.py"],
     "ANDROID_COMPANION_APP_CHECK_PASS"),
    ("companion_doc_check",
     [sys.executable, "tests/companion_doc_check.py"],
     "COMPANION_DOC_CHECK_PASS"),
    ("release_export_check",
     [sys.executable, "tests/release_export_check.py"],
     "RELEASE_EXPORT_CHECK_PASS"),
    ("release_docs_check",
     [sys.executable, "tests/release_docs_check.py"],
     "RELEASE_DOCS_CHECK_PASS"),
    ("android_app_payload_check",
     [sys.executable, "tests/android_app_payload_check.py"],
     "ANDROID_APP_PAYLOAD_CHECK_PASS"),
    ("android_companion_apk_check",
     [sys.executable, "tests/android_companion_apk_check.py"],
     "ANDROID_COMPANION_APK_CHECK_PASS"),
    ("companion_runtime_check",
     [sys.executable, "tests/companion_runtime_check.py"],
     "COMPANION_RUNTIME_CHECK_PASS"),
    ("companion_backup_check",
     [sys.executable, "tests/companion_backup_check.py"],
     "COMPANION_BACKUP_CHECK_PASS"),
    ("companion_character_check",
     [sys.executable, "tests/companion_character_check.py"],
     "COMPANION_CHARACTER_CHECK_PASS"),
    ("companion_data_check",
     [sys.executable, "tests/companion_data_check.py"],
     "COMPANION_DATA_CHECK_PASS"),
    ("companion_control_check",
     [sys.executable, "tests/companion_control_check.py"],
     "COMPANION_CONTROL_CHECK_PASS"),
    ("companion_backend_check",
     [sys.executable, "tests/companion_backend_check.py"],
     "COMPANION_BACKEND_CHECK_PASS"),
    ("companion_control_integration_check",
     [sys.executable, "tests/companion_control_integration_check.py"],
     "COMPANION_CONTROL_INTEGRATION_CHECK_PASS"),
    ("map_extractor_coordinate_check",
     [sys.executable, "tests/map_extractor_coordinate_check.py"],
     "MAP_EXTRACTOR_COORDINATE_CHECK_PASS"),
    ("map_extractor_mpq_check",
     [sys.executable, "tests/map_extractor_mpq_check.py"],
     "MAP_EXTRACTOR_MPQ_CHECK_PASS"),
    ("map_extractor_source_probe_check",
     [sys.executable, "tests/map_extractor_source_probe_check.py"],
     "MAP_EXTRACTOR_SOURCE_PROBE_CHECK_PASS host_only=yes"),
    ("source_archives_check",
     [sys.executable, "tests/source_archives_check.py"],
     "SOURCE_ARCHIVES_CHECK_PASS"),
    ("solid_objects_check",
     [sys.executable, "tests/solid_objects_check.py"],
     "SOLID_OBJECTS_CHECK_PASS"),
    ("world_startup_exit_check",
     [sys.executable, "tests/world_startup_exit_check.py"],
     "WORLD_STARTUP_EXIT_CHECK_PASS"),
    ("rmtest_log_check",
     [sys.executable, "tests/rmtest_log_check.py"],
     "RMTEST_LOG_CHECK_PASS"),
    ("rmtest_runtime_helpers_check",
     [sys.executable, "tests/rmtest_runtime_helpers_check.py"],
     "RMTEST_RUNTIME_HELPERS_PASS"),
)
# Tests of files that tools/release_export.py leaves out of the public source,
# and the file that only the public source has.
CHECKOUT_ONLY = {"companion_doc_check", "release_export_check"}
PUBLIC_MARK = REPO / "UPSTREAM-BASE.txt"


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def run_capture(cmd, cwd=REPO, timeout=60, env=None):
    try:
        proc = subprocess.run(cmd, cwd=str(cwd), env=env, capture_output=True,
                              text=True, timeout=timeout)
    except FileNotFoundError as exc:
        raise CheckFailure(f"COMMAND_NOT_FOUND {cmd[0]}: {exc}") from exc
    except subprocess.TimeoutExpired as exc:
        raise CheckFailure(f"COMMAND_TIMEOUT {timeout}s: {' '.join(map(str, cmd))}") from exc
    return proc


def first_line(text):
    for line in text.splitlines():
        if line.strip():
            return line.strip()
    return ""


def parse_cache(path):
    values = {}
    for line in path.read_text(errors="replace").splitlines():
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        if ":" in key:
            key = key.split(":", 1)[0]
        values[key.strip()] = value.strip()
    return values


def check_elf_binary(path):
    check(path.is_file(), f"MISSING_BINARY {path}")
    check(os.access(path, os.X_OK), f"NOT_EXECUTABLE {path}")
    check(path.stat().st_size > 0, f"EMPTY_BINARY {path}")
    header = path.read_bytes()[:64]
    check(len(header) >= 64 and header[:4] == b"\x7fELF", f"NOT_ELF {path}")
    check(header[4] == 2, f"NOT_ELF64 {path}")
    check(header[5] == 1, f"NOT_LITTLE_ENDIAN_ELF {path}")
    e_type, e_machine = struct.unpack_from("<HH", header, 16)
    check(e_machine == 62, f"NOT_X86_64_ELF machine={e_machine}")
    check(e_type in (2, 3), f"UNEXPECTED_ELF_TYPE type={e_type}")
    return path.stat().st_size


def check_dependencies(path):
    ldd = shutil.which("ldd")
    check(ldd is not None, "MISSING_LDD")
    proc = run_capture([ldd, str(path)], timeout=30)
    check(proc.returncode == 0, f"LDD_FAILED {path}: {proc.stderr.strip()}")
    missing = [line.strip() for line in proc.stdout.splitlines() if "=> not found" in line]
    check(not missing, f"MISSING_SHARED_LIBRARIES {path}: {missing}")
    return len([line for line in proc.stdout.splitlines() if "=>" in line])


def check_version(path):
    proc = run_capture([str(path), "--version"], timeout=30)
    check(proc.returncode == 0, f"VERSION_FAILED rc={proc.returncode} {path}: {proc.stderr.strip()}")
    line = first_line(proc.stdout)
    check("Pandaria 5.4.8" in line, f"UNEXPECTED_VERSION_LINE {path}: {line!r}")
    check("Release" in line, f"UNEXPECTED_BUILD_TYPE {path}: {line!r}")
    return line


def git_info():
    head = run_capture(["git", "rev-parse", "HEAD"], timeout=15)
    branch = run_capture(["git", "rev-parse", "--abbrev-ref", "HEAD"], timeout=15)
    status = run_capture(["git", "status", "--porcelain"], timeout=15)
    check(head.returncode == 0 and branch.returncode == 0 and status.returncode == 0,
          "GIT_METADATA_FAILED")
    dirty = [line for line in status.stdout.splitlines() if line.strip()]
    return head.stdout.strip(), branch.stdout.strip(), dirty


def git_version_info(build_dir):
    revision = build_dir / "revision.h"
    check(revision.is_file(), f"MISSING_REVISION_HEADER {revision}")
    text = revision.read_text(errors="replace")
    values = {}
    for key in ("_FULL_VERSION", "_HASH", "_BRANCH"):
        match = re.search(r"#define\s+%s\s+\"([^\"]*)\"" % key, text)
        if match:
            values[key] = match.group(1)
    return values


TEST_TIMEOUTS = {"companion_runtime_check": 360.0,
                 "companion_backup_check": 360.0,
                 "companion_character_check": 600.0,
                 "companion_world_import_check": 240.0,
                 "companion_backend_check": 300.0}


def run_test(name, cmd, marker, timeout):
    started = time.monotonic()
    proc = run_capture(cmd, timeout=timeout)
    elapsed = time.monotonic() - started
    combined = (proc.stdout or "") + (proc.stderr or "")
    if proc.returncode != 0 or marker not in combined:
        tail = "\n".join(combined.splitlines()[-80:])
        raise CheckFailure(f"TEST_FAILED {name} rc={proc.returncode} marker={marker!r}\n{tail}")
    return elapsed


def main():
    parser = argparse.ArgumentParser(description="Reproducible Linux baseline verification")
    parser.add_argument("--build-dir", default=str(DEFAULT_BUILD_DIR))
    parser.add_argument("--timeout", type=float, default=120.0)
    parser.add_argument("--report", default="", help="optional path to write the report")
    args = parser.parse_args()
    build_dir = Path(args.build_dir)
    os.environ["LOA_BUILD_DIR"] = str(build_dir)

    lines = []

    def emit(text=""):
        print(text)
        lines.append(text)

    try:
        head, branch, dirty = git_info()
        emit("== Linux baseline environment ==")
        emit(f"git_branch={branch}")
        emit(f"git_head={head}")
        emit(f"git_dirty_entries={len(dirty)}")
        emit(f"repo={REPO}")
        emit(f"build_dir={build_dir}")
        emit(f"python={sys.version.split()[0]}")

        cache_path = build_dir / "CMakeCache.txt"
        check(cache_path.is_file(), f"MISSING_CMAKE_CACHE {cache_path}")
        cache = parse_cache(cache_path)
        build_type = cache.get("CMAKE_BUILD_TYPE", "")
        playerbots = cache.get("PLAYERBOTS", "")
        cxx = cache.get("CMAKE_CXX_COMPILER", "")
        cc = cache.get("CMAKE_C_COMPILER", "")
        check(build_type == "Release", f"UNEXPECTED_BUILD_TYPE {build_type!r}")
        check(playerbots == "ON", f"PLAYERBOTS_NOT_ENABLED {playerbots!r}")
        check(bool(cxx), "CXX_COMPILER_MISSING_FROM_CACHE")
        emit(f"cmake_build_type={build_type}")
        emit(f"playerbots={playerbots}")
        emit(f"cc={cc}")
        emit(f"cxx={cxx}")
        cmake = run_capture(["cmake", "--version"], timeout=15)
        emit(f"cmake={first_line(cmake.stdout)}")
        cxx_version = run_capture([cxx, "--version"], timeout=15)
        emit(f"cxx_version={first_line(cxx_version.stdout)}")
        mariadb = shutil.which("mariadb") or shutil.which("mysql")
        check(mariadb is not None, "SQL_CLIENT_NOT_FOUND")
        client_version = run_capture([mariadb, "--version"], timeout=15)
        emit(f"mariadb_client={first_line(client_version.stdout)}")
        emit(f"sql_client_path={mariadb}")

        git_rev = git_version_info(build_dir)
        for key in sorted(git_rev):
            emit(f"build_{key}={git_rev[key]}")

        binaries = {
            "authserver": build_dir / "src/server/authserver/authserver",
            "worldserver": build_dir / "src/server/worldserver/worldserver",
        }
        for name, path in binaries.items():
            size = check_elf_binary(path)
            deps = check_dependencies(path)
            version_line = check_version(path)
            emit(f"binary_{name}={path} ELF64/x86-64 size={size} deps={deps}")
            emit(f"version_{name}={version_line}")

        required_sql = (
            REPO / "sql/base/auth.sql",
            REPO / "sql/base/characters.sql",
            REPO / "modules/mod_playerbots/data/sql/playerbots/base",
        )
        for path in required_sql:
            check(path.exists(), f"MISSING_REQUIRED_SQL {path}")
        emit("required_sql=ok")

        emit("== Linux baseline tests ==")
        tests = TESTS
        if PUBLIC_MARK.is_file():
            tests = [t for t in TESTS if t[0] not in CHECKOUT_ONLY]
            emit(f"not in the public source: {sorted(CHECKOUT_ONLY)}")
        for name, cmd, marker in tests:
            timeout = max(args.timeout, TEST_TIMEOUTS.get(name, args.timeout))
            elapsed = run_test(name, cmd, marker, timeout)
            emit(f"PASS {name} elapsed={elapsed:.2f}s marker={marker}")

        emit(f"LINUX_BASELINE_PASS tests={len(tests)}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 0
    except CheckFailure as exc:
        emit(f"LINUX_BASELINE_FAIL: {exc}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 1


if __name__ == "__main__":
    sys.exit(main())
