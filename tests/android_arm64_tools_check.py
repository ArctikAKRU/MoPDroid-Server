#!/usr/bin/env python3
"""Verification for the Android NDK ARM64 map/vmap/mmap extraction tools."""
import argparse
import os
import re
import struct
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_BUILD_DIR = Path("/work/build/android-arm64-tools")
DEFAULT_NDK_ROOT = Path("/ndk")

EXPECTED_ABI = "arm64-v8a"
EXPECTED_PLATFORM = "android-30"
EXPECTED_NDK_REVISION = "28.2.13676358"
EXPECTED_NEEDED = {"libdl.so", "libz.so", "libm.so", "libc.so"}
FORBIDDEN_NEEDED = {
    "libc++_shared.so",
    "libstdc++.so",
    "libbz2.so",
    "libbz2.so.1",
    "libbz2.so.1.0",
    "libcrypto.so",
    "libssl.so",
    "libmariadb.so",
    "libreadline.so",
}
EM_AARCH64 = 183
ET_DYN = 3
MIN_LOAD_ALIGN = 0x4000
TOOLS = {
    "mapextractor": "src/tools/map_extractor/mapextractor",
    "vmap4extractor": "src/tools/vmap4_extractor/vmap4extractor",
    "vmap4assembler": "src/tools/vmap4_assembler/vmap4assembler",
    "mmaps_generator": "src/tools/mmaps_generator/mmaps_generator",
}


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def run_capture(cmd, timeout=60):
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except FileNotFoundError as exc:
        raise CheckFailure(f"COMMAND_NOT_FOUND {cmd[0]}: {exc}") from exc
    except subprocess.TimeoutExpired as exc:
        raise CheckFailure(f"COMMAND_TIMEOUT {timeout}s: {' '.join(map(str, cmd))}") from exc
    return proc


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


def readelf_path(ndk_root):
    for candidate in (
        ndk_root / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf",
        ndk_root / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf.exe",
    ):
        if candidate.is_file():
            return str(candidate)
    raise CheckFailure("MISSING_LLVM_READELF")


def check_cmake_metadata(build_dir, ndk_root):
    cache_path = build_dir / "CMakeCache.txt"
    check(cache_path.is_file(), f"MISSING_CMAKE_CACHE {cache_path}")
    cache = parse_cache(cache_path)
    expected = {
        "ANDROID_ABI": EXPECTED_ABI,
        "ANDROID_PLATFORM": EXPECTED_PLATFORM,
        "ANDROID_STL": "c++_static",
        "CMAKE_BUILD_TYPE": "Release",
        "TOOLS": "ON",
        "NOJEM": "1",
    }
    for key, value in expected.items():
        check(cache.get(key) == value,
              f"UNEXPECTED_CMAKE_{key} {cache.get(key)!r} expected={value!r}")
    cxx_files = sorted((build_dir / "CMakeFiles").glob("*/CMakeCXXCompiler.cmake"))
    c_files = sorted((build_dir / "CMakeFiles").glob("*/CMakeCCompiler.cmake"))
    check(len(cxx_files) == 1, f"UNEXPECTED_CXX_COMPILER_FILES {cxx_files}")
    check(len(c_files) == 1, f"UNEXPECTED_C_COMPILER_FILES {c_files}")
    cxx_compiler = parse_cmake_var(cxx_files[0], "CMAKE_CXX_COMPILER")
    c_compiler = parse_cmake_var(c_files[0], "CMAKE_C_COMPILER")
    check(cxx_compiler.startswith(str(ndk_root.resolve())),
          f"CXX_COMPILER_OUTSIDE_NDK {cxx_compiler!r}")
    check(c_compiler.startswith(str(ndk_root.resolve())),
          f"C_COMPILER_OUTSIDE_NDK {c_compiler!r}")
    cache["CMAKE_CXX_COMPILER"] = cxx_compiler
    cache["CMAKE_C_COMPILER"] = c_compiler
    return cache


def parse_cmake_var(path, name):
    text = path.read_text(errors="replace")
    match = re.search(r'^set\(%s\s+"([^"]*)"\)' % re.escape(name), text, re.M)
    return match.group(1) if match else ""


def check_build_sources():
    bzip2 = (REPO / "dep/bzip2/CMakeLists.txt").read_text()
    check("if(UNIX AND NOT ANDROID)" in bzip2, "BZIP2_ANDROID_BUNDLE_GUARD_MISSING")
    check("add_library(bzip2 STATIC" in bzip2, "BZIP2_BUNDLED_STATIC_MISSING")
    storm = (REPO / "dep/StormLib/CMakeLists.txt").read_text()
    check("if (ANDROID)" in storm, "STORMLIB_ANDROID_BRANCH_MISSING")
    check("set(LINK_LIBS z bzip2)" in storm, "STORMLIB_ANDROID_LINK_MISSING")


def parse_elf(path):
    data = path.read_bytes()
    check(len(data) >= 64, f"SHORT_ELF {path}")
    check(data[:4] == b"\x7fELF", f"NOT_ELF {path}")
    check(data[4] == 2, f"NOT_ELF64 {path}")
    check(data[5] == 1, f"NOT_LITTLE_ENDIAN_ELF {path}")
    e_type, e_machine = struct.unpack_from("<HH", data, 16)
    check(e_type == ET_DYN, f"NOT_PIE {path} type={e_type}")
    check(e_machine == EM_AARCH64, f"NOT_AARCH64 {path} machine={e_machine}")
    phoff = struct.unpack_from("<Q", data, 32)[0]
    phentsize, phnum = struct.unpack_from("<HH", data, 54)
    check(phentsize >= 56, f"BAD_PHDR_ENTRY_SIZE {path}")
    aligns = []
    for index in range(phnum):
        offset = phoff + index * phentsize
        check(offset + 56 <= len(data), f"TRUNCATED_PHDR {path}")
        p_type = struct.unpack_from("<I", data, offset)[0]
        if p_type != 1:
            continue
        p_align = struct.unpack_from("<Q", data, offset + 48)[0]
        p_filesz = struct.unpack_from("<Q", data, offset + 32)[0]
        check(p_align >= MIN_LOAD_ALIGN,
              f"LOAD_ALIGN_TOO_SMALL {path} align={p_align:#x}")
        check(p_filesz > 0, f"EMPTY_LOAD_SEGMENT {path}")
        aligns.append(p_align)
    check(aligns, f"NO_LOAD_SEGMENTS {path}")
    return len(data), aligns


def check_debug_sections(readelf, path):
    proc = run_capture([readelf, "-S", str(path)])
    check(proc.returncode == 0, f"READELF_FAILED {path}: {proc.stderr.strip()}")
    debug_sections = [
        line.strip() for line in proc.stdout.splitlines()
        if re.search(r"\]\s+\.debug", line)
    ]
    check(not debug_sections,
          f"UNSTRIPPED_DEBUG_SECTIONS {path}: {debug_sections[:3]}")


def check_needed(readelf, path):
    proc = run_capture([readelf, "-d", str(path)])
    check(proc.returncode == 0, f"READELF_DYNAMIC_FAILED {path}: {proc.stderr.strip()}")
    needed = set(re.findall(r"Shared library:\s*\[([^\]]+)\]", proc.stdout))
    forbidden = sorted(needed & FORBIDDEN_NEEDED)
    check(not forbidden, f"FORBIDDEN_NEEDED {path}: {forbidden}")
    check(needed == EXPECTED_NEEDED,
          f"UNEXPECTED_NEEDED {path}: got={sorted(needed)} expected={sorted(EXPECTED_NEEDED)}")
    return sorted(needed)


def main():
    parser = argparse.ArgumentParser(description="Android ARM64 extraction tools verification")
    parser.add_argument("--build-dir", default=str(DEFAULT_BUILD_DIR))
    parser.add_argument("--ndk-root", default=str(DEFAULT_NDK_ROOT))
    parser.add_argument("--report", default="", help="optional path to write the report")
    args = parser.parse_args()

    build_dir = Path(args.build_dir)
    ndk_root = Path(args.ndk_root)
    lines = []

    def emit(text=""):
        print(text)
        lines.append(text)

    try:
        emit("== Android ARM64 extraction tools check ==")
        emit(f"repo={REPO}")
        emit(f"build_dir={build_dir}")
        emit(f"ndk_root={ndk_root}")

        notice = ndk_root / "NOTICE"
        check(notice.is_file(), f"MISSING_NDK_NOTICE {notice}")
        ndk_revision = (ndk_root / "source.properties").read_text(errors="replace")
        check(EXPECTED_NDK_REVISION in ndk_revision,
              f"UNEXPECTED_NDK_REVISION expected={EXPECTED_NDK_REVISION}")

        cache = check_cmake_metadata(build_dir, ndk_root)
        emit(f"cmake_abi={cache['ANDROID_ABI']} platform={cache['ANDROID_PLATFORM']} "
             f"stl={cache['ANDROID_STL']} build_type={cache['CMAKE_BUILD_TYPE']}")
        emit(f"cmake_options=TOOLS={cache['TOOLS']} NOJEM={cache['NOJEM']} "
             f"servers={cache.get('SERVERS')} playerbots={cache.get('PLAYERBOTS')}")
        check_build_sources()
        emit("dependencies=bundled_bzip2+stormlib_static android_links=zlib_system")

        readelf = readelf_path(ndk_root)
        for name, rel in TOOLS.items():
            path = build_dir / rel
            check(path.is_file(), f"MISSING_TOOL {name} {path}")
            check(os.access(path, os.X_OK), f"NOT_EXECUTABLE {name} {path}")
            size, aligns = parse_elf(path)
            check_debug_sections(readelf, path)
            needed = check_needed(readelf, path)
            emit(f"tool_{name}={path} ELF64/AArch64 PIE size={size} "
                 f"needed={','.join(needed)} "
                 f"load_align={','.join(f'{a:#x}' for a in aligns)}")
        emit(f"ANDROID_ARM64_TOOLS_CHECK_PASS tools={len(TOOLS)}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 0
    except CheckFailure as exc:
        emit(f"ANDROID_ARM64_TOOLS_CHECK_FAIL: {exc}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 1


if __name__ == "__main__":
    sys.exit(main())
