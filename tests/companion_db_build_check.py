#!/usr/bin/env python3
"""Verify the cross-built Android ARM64 native companion helpers."""
import argparse
import hashlib
import os
import re
import shutil
import struct
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_BUILD_DIR = Path("/work/build/android-companion")
DEFAULT_NDK_ROOT = Path("/ndk")
SOURCE_FILES = (
    REPO / "contrib/android/companion/companion_db.cpp",
    REPO / "contrib/android/companion/companion_runtime.cpp",
    REPO / "contrib/android/companion/companion_backup.cpp",
    REPO / "contrib/android/companion/companion_data.cpp",
    REPO / "contrib/android/companion/companion_control.cpp",
    REPO / "contrib/android/companion/companion_backend.cpp",
    REPO / "contrib/android/companion/companion_game_data.hpp",
    REPO / "contrib/android/companion/companion_srp6.hpp",
    REPO / "contrib/android/companion/companion_listener_errors.hpp",
    REPO / "contrib/android/companion/CMakeLists.txt",
)
FORBIDDEN_SOURCE = ("system(", "popen(", "/bin/sh", "bash")
ALLOWED_NEEDED = {"libc.so", "libm.so", "libdl.so"}


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def run_capture(cmd, timeout=60):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except FileNotFoundError as exc:
        raise CheckFailure(f"COMMAND_NOT_FOUND {cmd[0]}: {exc}") from exc


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def check_elf(path, marker):
    check(path.is_file() and os.access(path, os.X_OK), f"MISSING_BINARY {path}")
    size = path.stat().st_size
    header = path.read_bytes()[:64]
    check(header[:4] == b"\x7fELF" and header[4] == 2 and header[5] == 1,
          "NOT_ELF64_LE")
    e_type, e_machine = struct.unpack_from("<HH", header, 16)
    check(e_type == 3 and e_machine == 183, "NOT_AARCH64_PIE")
    readelf = shutil.which("readelf") or shutil.which("llvm-readelf")
    check(readelf is not None, "MISSING_READELF")
    headers = run_capture([readelf, "-lW", str(path)])
    check(headers.returncode == 0, "READELF_HEADERS_FAILED")
    aligns = []
    for line in headers.stdout.splitlines():
        parts = line.split()
        if parts and parts[0] == "LOAD":
            aligns.append(int(parts[-1], 16))
    check(aligns and min(aligns) >= 0x4000, f"BAD_LOAD_ALIGN {aligns}")
    check("Requesting program interpreter: /system/bin/linker64]" in headers.stdout,
          "BAD_INTERPRETER")
    dynamic = run_capture([readelf, "-dW", str(path)])
    check(dynamic.returncode == 0, "READELF_DYNAMIC_FAILED")
    needed = set()
    for line in dynamic.stdout.splitlines():
        if "(NEEDED)" in line:
            match = re.search(r"Shared library: \[([^\]]+)\]", line)
            if match:
                needed.add(match.group(1))
        check("RPATH" not in line and "RUNPATH" not in line,
              f"UNEXPECTED_RPATH {line.strip()}")
    check(needed and needed <= ALLOWED_NEEDED, f"BAD_NEEDED {sorted(needed)}")
    check(marker in path.read_bytes(), f"WHICH_MARKER_MISSING {marker!r}")
    return size, sorted(needed), min(aligns)


def check_cmake(build_dir):
    cache_path = build_dir / "CMakeCache.txt"
    check(cache_path.is_file(), f"MISSING_CMAKE_CACHE {cache_path}")
    values = {}
    for line in cache_path.read_text(encoding="utf-8", errors="replace").splitlines():
        if line.startswith("#") or "=" not in line or ":" not in line:
            continue
        key = line.split(":", 1)[0]
        values[key] = line.split("=", 1)[1]
    expected = {
        "ANDROID_ABI": "arm64-v8a",
        "ANDROID_PLATFORM": "android-30",
        "ANDROID_STL": "c++_static",
        "CMAKE_BUILD_TYPE": "Release",
    }
    for key, value in expected.items():
        check(values.get(key) == value,
              f"BAD_CMAKE_{key} {values.get(key)!r}")
    compiler = values.get("CMAKE_CXX_COMPILER", "")
    if not compiler:
        compiler_files = sorted((build_dir / "CMakeFiles").glob("*/CMakeCXXCompiler.cmake"))
        if compiler_files:
            match = re.search(r'set\(CMAKE_CXX_COMPILER "([^"]+)"\)',
                              compiler_files[-1].read_text(encoding="utf-8", errors="replace"))
            if match:
                compiler = match.group(1)
    check(compiler.endswith("/clang++") and "/ndk/" in compiler,
          f"BAD_CXX_COMPILER {compiler}")
    return expected, compiler


def main():
    parser = argparse.ArgumentParser(description="Verify native companion helper build")
    parser.add_argument("--build-dir", default=str(DEFAULT_BUILD_DIR))
    parser.add_argument("--ndk-root", default=str(DEFAULT_NDK_ROOT))
    parser.add_argument("--report", default="")
    args = parser.parse_args()
    lines = []

    def emit(text=""):
        print(text)
        lines.append(text)

    try:
        build_dir = Path(args.build_dir)
        ndk_root = Path(args.ndk_root)
        check(ndk_root.is_dir(), f"MISSING_NDK {ndk_root}")
        for source in SOURCE_FILES:
            check(source.is_file(), f"MISSING_SOURCE {source}")
        for source in SOURCE_FILES:
            if source.suffix not in (".cpp", ".hpp"):
                continue
            text = source.read_text(encoding="utf-8")
            for token in FORBIDDEN_SOURCE:
                check(token not in text,
                      f"FORBIDDEN_SOURCE_TOKEN {source.name}:{token!r}")
        text = SOURCE_FILES[0].read_text(encoding="utf-8")
        for token in ("DATABASE", "PASSWORD", "COMPANION_DB_INIT"):
            check(token in text, f"SOURCE_MISSING_MARKER {token!r}")
        runtime_text = SOURCE_FILES[1].read_text(encoding="utf-8")
        for token in ("COMPANION_RUNTIME_READY", "PR_SET_PDEATHSIG",
                      "runtime.state"):
            check(token in runtime_text, f"RUNTIME_SOURCE_MISSING {token!r}")
        backup_text = SOURCE_FILES[2].read_text(encoding="utf-8")
        for token in ("COMPANION_BACKUP_OK", "COMPANION_RESTORE_OK",
                      "RESTORE_JOURNAL_INVALID", "BACKUP_TAMPERED"):
            check(token in backup_text, f"BACKUP_SOURCE_MISSING {token!r}")
        data_text = SOURCE_FILES[3].read_text(encoding="utf-8")
        for token in ("COMPANION_DATA_STAGE_OK", "COMPANION_DATA_VERIFY_OK",
                      "STAGE_LOCKED", "OVERLAPPING_TREES"):
            check(token in data_text, f"DATA_SOURCE_MISSING {token!r}")
        control_text = SOURCE_FILES[4].read_text(encoding="utf-8")
        for token in ("loa-control-pairings/v1", "PAIRING_RATE_LIMITED",
                      "BACKEND_STATUS_INVALID", "BACKEND_OUTPUT_LIMIT"):
            check(token in control_text, f"CONTROL_SOURCE_MISSING {token!r}")
        backend_text = SOURCE_FILES[5].read_text(encoding="utf-8")
        for token in ("loa-backend-config/v1", "SOCKET_TABLE_UNREADABLE",
                      "RUNTIME_DEGRADED", "CONFIG_DIR_PERMISSIONS"):
            check(token in backend_text, f"BACKEND_SOURCE_MISSING {token!r}")
        srp_text = (REPO / "contrib/android/companion/companion_srp6.hpp").read_text(
            encoding="utf-8")
        for token in ("894B645E89E1535BBDAD5B8B290650530801B18EBFBF5E8FAB3C82872A3E9BB7",
                      "SRP_SALT_INVALID", "pow_mod"):
            check(token in srp_text, f"SRP_SOURCE_MISSING {token!r}")
        cmake, compiler = check_cmake(build_dir)
        binary = build_dir / "companion_db"
        size, needed, align = check_elf(binary, b"COMPANION_DB_INIT_OK")
        emit(f"source={SOURCE_FILES[0]} sha256={sha256_file(SOURCE_FILES[0])}")
        emit(f"runtime_source={SOURCE_FILES[1]} "
             f"sha256={sha256_file(SOURCE_FILES[1])}")
        emit(f"backup_source={SOURCE_FILES[2]} "
             f"sha256={sha256_file(SOURCE_FILES[2])}")
        emit(f"data_source={SOURCE_FILES[3]} "
             f"sha256={sha256_file(SOURCE_FILES[3])}")
        emit(f"control_source={SOURCE_FILES[4]} "
             f"sha256={sha256_file(SOURCE_FILES[4])}")
        emit(f"backend_source={SOURCE_FILES[5]} "
             f"sha256={sha256_file(SOURCE_FILES[5])}")
        emit(f"cmake_abi={cmake['ANDROID_ABI']} platform={cmake['ANDROID_PLATFORM']} "
             f"stl={cmake['ANDROID_STL']} build_type={cmake['CMAKE_BUILD_TYPE']}")
        emit(f"cxx_compiler={compiler}")
        emit(f"binary={binary} sha256={sha256_file(binary)} size={size} "
             f"needed={','.join(needed)} load_align={align:#x}")
        runtime_binary = build_dir / "companion_runtime"
        rsize, rneeded, ralign = check_elf(runtime_binary,
                                           b"COMPANION_RUNTIME_READY")
        emit(f"runtime_binary={runtime_binary} "
             f"sha256={sha256_file(runtime_binary)} size={rsize} "
             f"needed={','.join(rneeded)} load_align={ralign:#x}")
        backup_binary = build_dir / "companion_backup"
        bsize, bneeded, balign = check_elf(backup_binary, b"COMPANION_BACKUP_OK")
        emit(f"backup_binary={backup_binary} sha256={sha256_file(backup_binary)} "
             f"size={bsize} needed={','.join(bneeded)} load_align={balign:#x}")
        data_binary = build_dir / "companion_data"
        dsize, dneeded, dalign = check_elf(data_binary, b"COMPANION_DATA_STAGE_OK")
        emit(f"data_binary={data_binary} sha256={sha256_file(data_binary)} "
             f"size={dsize} needed={','.join(dneeded)} load_align={dalign:#x}")
        control_binary = build_dir / "companion_control"
        csize, cneeded, calign = check_elf(
            control_binary, b"loa-control-pairings/v1")
        emit(f"control_binary={control_binary} "
             f"sha256={sha256_file(control_binary)} size={csize} "
             f"needed={','.join(cneeded)} load_align={calign:#x}")
        backend_binary = build_dir / "companion_backend"
        ksize, kneeded, kalign = check_elf(
            backend_binary, b"COMPANION_BACKEND_CONFIG")
        emit(f"backend_binary={backend_binary} "
             f"sha256={sha256_file(backend_binary)} size={ksize} "
             f"needed={','.join(kneeded)} load_align={kalign:#x}")
        emit("host_functional_check=tests/companion_db_init_check.py "
             "tests/companion_world_import_check.py "
             "tests/companion_runtime_check.py tests/companion_backup_check.py "
             "tests/companion_data_check.py "
             "tests/companion_control_check.py "
             "tests/companion_backend_check.py "
             "tests/companion_control_integration_check.py host_only=yes")
        emit("COMPANION_DB_BUILD_PASS abi=arm64-v8a platform=android-30 "
             "cross_build_only=yes")
        emit("COMPANION_RUNTIME_BUILD_PASS abi=arm64-v8a platform=android-30 "
             "cross_build_only=yes")
        emit("COMPANION_BACKUP_BUILD_PASS abi=arm64-v8a platform=android-30 "
             "cross_build_only=yes")
        emit("COMPANION_DATA_BUILD_PASS abi=arm64-v8a platform=android-30 "
             "cross_build_only=yes")
        emit("COMPANION_CONTROL_BUILD_PASS abi=arm64-v8a platform=android-30 "
             "cross_build_only=yes")
        emit("COMPANION_BACKEND_BUILD_PASS abi=arm64-v8a platform=android-30 "
             "cross_build_only=yes")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 0
    except CheckFailure as exc:
        emit(f"COMPANION_DB_BUILD_FAIL: {exc}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 1


if __name__ == "__main__":
    sys.exit(main())
