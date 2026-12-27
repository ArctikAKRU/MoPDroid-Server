#!/usr/bin/env python3
"""Verification for the Android NDK ARM64 authserver/worldserver build.

Validates Android CMake metadata, ELF64 AArch64 PIE binaries, linker
metadata, 16 KiB load-segment alignment, static dependency archives,
dependency licenses/provenance, and the Readline termcap shim.
"""
import argparse
import os
import re
import shutil
import struct
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_BUILD_DIR = Path("/work/build/android-arm64")
DEFAULT_DEPS_ROOT = Path("/work/build")
DEFAULT_NDK_ROOT = Path("/ndk")

EXPECTED_NEEDED = {"libdl.so", "libz.so", "libm.so", "libc.so"}
EXPECTED_ABI = "arm64-v8a"
EXPECTED_PLATFORM = "android-30"
EXPECTED_NDK_REVISION = "28.2.13676358"
EXPECTED_NDK_RELEASE = "r28c"
MIN_LOAD_ALIGN = 0x4000
EM_AARCH64 = 183
ET_DYN = 3

CACHE_EXPECTED = {
    "ANDROID_ABI": EXPECTED_ABI,
    "ANDROID_PLATFORM": EXPECTED_PLATFORM,
    "ANDROID_STL": "c++_static",
    "CMAKE_BUILD_TYPE": "Release",
    "SERVERS": "ON",
    "PLAYERBOTS": "ON",
    "NOJEM": "1",
    "TOOLS": "OFF",
    "USE_COREPCH": "ON",
    "USE_SCRIPTPCH": "ON",
    "CMAKE_FIND_ROOT_PATH_MODE_PACKAGE": "BOTH",
    "Boost_USE_STATIC_LIBS": "ON",
    "OPENSSL_USE_STATIC_LIBS": "TRUE",
}

LICENSE_FILES = {
    "Boost-LICENSE_1_0.txt": ("Boost Software License - Version 1.0",),
    "OpenSSL-LICENSE.txt": ("Apache License", "Version 2.0"),
    "MariaDB-Connector-C-COPYING.LIB": (
        "GNU LESSER GENERAL PUBLIC LICENSE",
        "Version 2.1",
    ),
    "Readline-COPYING": ("GNU GENERAL PUBLIC LICENSE", "Version 3"),
}

SOURCE_LICENSE_PATHS = {
    "Boost-LICENSE_1_0.txt": "boost-src/boost_1_89_0/LICENSE_1_0.txt",
    "OpenSSL-LICENSE.txt": "ossl-3.5.10/LICENSE.txt",
    "MariaDB-Connector-C-COPYING.LIB": "mariadb-connector-src/COPYING.LIB",
    "Readline-COPYING": "readline-src/COPYING",
}

BOOST_ARCHIVES = (
    "libboost_filesystem.a",
    "libboost_atomic.a",
    "libboost_program_options.a",
    "libboost_iostreams.a",
    "libboost_random.a",
    "libboost_regex.a",
)

TARGET_REQUIRED_LIBS = {
    "authserver": (
        "mariadb-connector-arm64/stage/lib/mariadb/libmariadb.a",
        "ossl-arm64/lib/libssl.a",
        "ossl-arm64/lib/libcrypto.a",
    ),
    "worldserver": (
        "mariadb-connector-arm64/stage/lib/mariadb/libmariadb.a",
        "ossl-arm64/lib/libssl.a",
        "ossl-arm64/lib/libcrypto.a",
        "readline-arm64/stage/lib/libreadline.a",
    ),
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


def parse_cmake_var(path, name):
    text = path.read_text(errors="replace")
    match = re.search(r'^set\(%s\s+"([^"]*)"\)' % re.escape(name), text, re.M)
    return match.group(1) if match else ""


def check_compiler_metadata(build_dir, ndk_root):
    cxx_files = sorted(build_dir.glob("CMakeFiles/*/CMakeCXXCompiler.cmake"))
    check(len(cxx_files) == 1, f"UNEXPECTED_CXX_COMPILER_FILES {cxx_files}")
    c_files = sorted(build_dir.glob("CMakeFiles/*/CMakeCCompiler.cmake"))
    check(len(c_files) == 1, f"UNEXPECTED_C_COMPILER_FILES {c_files}")

    cxx_compiler = parse_cmake_var(cxx_files[0], "CMAKE_CXX_COMPILER")
    c_compiler = parse_cmake_var(c_files[0], "CMAKE_C_COMPILER")
    cxx_version = parse_cmake_var(cxx_files[0], "CMAKE_CXX_COMPILER_VERSION")
    cxx_arch = parse_cmake_var(cxx_files[0], "CMAKE_CXX_COMPILER_ARCHITECTURE_ID")

    ndk_prefix = str(ndk_root.resolve())
    check(cxx_compiler.startswith(ndk_prefix), f"CXX_COMPILER_OUTSIDE_NDK {cxx_compiler!r}")
    check(c_compiler.startswith(ndk_prefix), f"C_COMPILER_OUTSIDE_NDK {c_compiler!r}")
    check(Path(cxx_compiler).name.startswith("clang++"), f"UNEXPECTED_CXX_COMPILER {cxx_compiler!r}")
    check(Path(c_compiler).name.startswith("clang"), f"UNEXPECTED_C_COMPILER {c_compiler!r}")
    check(cxx_version.startswith("19."), f"UNEXPECTED_CLANG_VERSION {cxx_version!r}")
    check(cxx_arch == "aarch64", f"UNEXPECTED_COMPILER_ARCH {cxx_arch!r}")

    system_file = next(iter(cxx_files[0].parent.glob("CMakeSystem.cmake")), None)
    check(system_file is not None, "MISSING_CMAKE_SYSTEM_FILE")
    system_processor = parse_cmake_var(system_file, "CMAKE_SYSTEM_PROCESSOR")
    check(system_processor == "aarch64", f"UNEXPECTED_SYSTEM_PROCESSOR {system_processor!r}")
    return c_compiler, cxx_compiler, cxx_version


def check_ndk(ndk_root):
    props = ndk_root / "source.properties"
    check(props.is_file(), f"MISSING_NDK_PROPERTIES {props}")
    text = props.read_text(errors="replace")
    check(f"Pkg.Revision = {EXPECTED_NDK_REVISION}" in text,
          f"UNEXPECTED_NDK_REVISION in {props}")
    check(f"Pkg.ReleaseName = {EXPECTED_NDK_RELEASE}" in text,
          f"UNEXPECTED_NDK_RELEASE in {props}")
    notice = ndk_root / "NOTICE"
    check(notice.is_file() and notice.stat().st_size > 0, f"MISSING_NDK_NOTICE {notice}")
    return notice


def check_cmake_metadata(build_dir, deps_root, ndk_root):
    cache_path = build_dir / "CMakeCache.txt"
    check(cache_path.is_file(), f"MISSING_CMAKE_CACHE {cache_path}")
    cache = parse_cache(cache_path)
    for key, expected in CACHE_EXPECTED.items():
        actual = cache.get(key, "")
        check(actual == expected, f"UNEXPECTED_CACHE {key}={actual!r} expected={expected!r}")

    toolchain = cache.get("CMAKE_TOOLCHAIN_FILE", "")
    expected_toolchain = str(ndk_root / "build/cmake/android.toolchain.cmake")
    check(toolchain == expected_toolchain,
          f"UNEXPECTED_TOOLCHAIN {toolchain!r} expected={expected_toolchain!r}")

    expected_paths = {
        "MYSQL_LIBRARY": deps_root / "mariadb-connector-arm64/stage/lib/mariadb/libmariadb.a",
        "OPENSSL_ROOT_DIR": deps_root / "ossl-arm64",
        "READLINE_LIBRARY": deps_root / "readline-arm64/stage/lib/libreadline.a",
        "Boost_DIR": deps_root / "boost-stage-arm64/lib/cmake/Boost-1.89.0",
        "BOOST_ROOT": deps_root / "boost-src/boost_1_89_0",
    }
    for key, expected in expected_paths.items():
        actual = cache.get(key, "")
        check(Path(actual) == expected, f"UNEXPECTED_CACHE_PATH {key}={actual!r} expected={expected}")

    expected_zlib = ndk_root / "toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libz.a"
    actual_zlib = cache.get("ZLIB_LIBRARY", "")
    check(Path(actual_zlib) == expected_zlib,
          f"UNEXPECTED_CACHE_PATH ZLIB_LIBRARY={actual_zlib!r} expected={expected_zlib}")

    c_compiler, cxx_compiler, cxx_version = check_compiler_metadata(build_dir, ndk_root)
    return cache, c_compiler, cxx_compiler, cxx_version


def parse_ninja_target(build_ninja, name):
    lines = build_ninja.read_text(errors="replace").splitlines()
    header = f"build src/server/{name}/{name}:"
    start = None
    for index, line in enumerate(lines):
        if line.startswith(header):
            start = index
            break
    check(start is not None, f"MISSING_NINJA_TARGET {name}")
    values = {}
    index = start + 1
    while index < len(lines) and lines[index].startswith("  "):
        line = lines[index].strip()
        if "=" in line:
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
        index += 1
    for key in ("FLAGS", "LINK_FLAGS", "LINK_LIBRARIES"):
        check(key in values, f"MISSING_NINJA_FIELD {name}.{key}")
    return values


def check_build_rules(build_dir, deps_root, ndk_root):
    build_ninja = build_dir / "build.ninja"
    check(build_ninja.is_file(), f"MISSING_BUILD_NINJA {build_ninja}")
    ninja_text = build_ninja.read_text(errors="replace")
    check("libjemalloc" not in ninja_text and "jemalloc.dir" not in ninja_text,
          "UNEXPECTED_JEMALLOC_BUILD_RULE_IN_ANDROID_BUILD")
    expected_boost = [str(deps_root / "boost-stage-arm64/lib" / archive)
                      for archive in BOOST_ARCHIVES]
    expected_ndk_zlib = str(
        ndk_root / "toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libz.a"
    )
    for name in ("authserver", "worldserver"):
        values = parse_ninja_target(build_ninja, name)
        flags = values["FLAGS"]
        link_flags = values["LINK_FLAGS"]
        libraries = values["LINK_LIBRARIES"]
        for marker in ("-DANDROID", "-std=c++17", "-Werror=format-security", "-O3", "-DNDEBUG"):
            check(marker in flags, f"MISSING_COMPILE_FLAG {name}: {marker}")
        check("-static-libstdc++" in link_flags, f"MISSING_STATIC_LIBCXX_FLAG {name}")
        check("jemalloc" not in libraries, f"UNEXPECTED_JEMALLOC_LINK {name}")
        for path in TARGET_REQUIRED_LIBS[name]:
            expected = str(deps_root / path)
            check(expected in libraries, f"MISSING_LINK_LIBRARY {name}: {expected}")
        for expected in expected_boost:
            check(expected in libraries, f"MISSING_BOOST_LIBRARY {name}: {expected}")
        check(expected_ndk_zlib in libraries, f"MISSING_NDK_ZLIB {name}")
        check("-lz" in libraries, f"MISSING_SYSTEM_ZLIB_LINK {name}")


def check_elf_header(path):
    check(path.is_file(), f"MISSING_BINARY {path}")
    check(os.access(path, os.X_OK), f"NOT_EXECUTABLE {path}")
    size = path.stat().st_size
    check(size > 0, f"EMPTY_BINARY {path}")
    with path.open("rb") as handle:
        header = handle.read(64)
    check(len(header) >= 64 and header[:4] == b"\x7fELF", f"NOT_ELF {path}")
    check(header[4] == 2, f"NOT_ELF64 {path}")
    check(header[5] == 1, f"NOT_LITTLE_ENDIAN_ELF {path}")
    e_type, e_machine = struct.unpack_from("<HH", header, 16)
    check(e_type == ET_DYN, f"NOT_PIE_DYN_ELF {path} type={e_type}")
    check(e_machine == EM_AARCH64, f"NOT_AARCH64_ELF {path} machine={e_machine}")
    return size


def check_elf_details(path):
    readelf = shutil.which("readelf")
    check(readelf is not None, "MISSING_READELF")
    file_tool = shutil.which("file")
    check(file_tool is not None, "MISSING_FILE_TOOL")

    proc = run_capture([readelf, "-lW", str(path)])
    check(proc.returncode == 0, f"READELF_PROGRAM_HEADERS_FAILED {path}: {proc.stderr.strip()}")
    aligns = []
    for line in proc.stdout.splitlines():
        if re.match(r"^\s*LOAD\s+", line):
            fields = line.split()
            check(len(fields) >= 2, f"MALFORMED_LOAD_SEGMENT {path}: {line!r}")
            try:
                align = int(fields[-1], 16)
            except ValueError as exc:
                raise CheckFailure(f"BAD_LOAD_ALIGNMENT {path}: {line!r}") from exc
            check(align >= MIN_LOAD_ALIGN,
                  f"LOAD_ALIGNMENT_TOO_SMALL {path}: {align:#x} < {MIN_LOAD_ALIGN:#x}")
            check(align & (align - 1) == 0,
                  f"LOAD_ALIGNMENT_NOT_POWER_OF_TWO {path}: {align:#x}")
            aligns.append(align)
    check(bool(aligns), f"NO_LOAD_SEGMENTS {path}")

    proc = run_capture([readelf, "-p", ".interp", str(path)])
    check(proc.returncode == 0, f"READELF_INTERP_FAILED {path}: {proc.stderr.strip()}")
    check("/system/bin/linker64" in proc.stdout,
          f"UNEXPECTED_INTERPRETER {path}: {proc.stdout.strip()!r}")

    proc = run_capture([readelf, "-dW", str(path)])
    check(proc.returncode == 0, f"READELF_DYNAMIC_FAILED {path}: {proc.stderr.strip()}")
    needed = []
    has_pie_flag = False
    for line in proc.stdout.splitlines():
        if "(NEEDED)" in line:
            match = re.search(r"Shared library: \[([^\]]+)\]", line)
            check(match is not None, f"MALFORMED_NEEDED_LINE {path}: {line!r}")
            needed.append(match.group(1))
        if "(RPATH)" in line or "(RUNPATH)" in line:
            raise CheckFailure(f"UNEXPECTED_RPATH {path}: {line.strip()}")
        if "(FLAGS_1)" in line and "PIE" in line:
            has_pie_flag = True
    check(set(needed) == EXPECTED_NEEDED,
          f"UNEXPECTED_NEEDED_LIBS {path}: {sorted(set(needed))} expected={sorted(EXPECTED_NEEDED)}")
    check(has_pie_flag, f"MISSING_DF_1_PIE {path}")

    proc = run_capture([file_tool, str(path)])
    check(proc.returncode == 0, f"FILE_TOOL_FAILED {path}: {proc.stderr.strip()}")
    description = proc.stdout.strip()
    for marker in ("ELF 64-bit LSB pie executable", "ARM aarch64",
                   "for Android 30", f"NDK {EXPECTED_NDK_RELEASE}"):
        check(marker in description, f"UNEXPECTED_FILE_METADATA {path}: missing {marker!r}")
    return needed, aligns, description


def inspect_archive(path):
    check(path.is_file(), f"MISSING_ARCHIVE {path}")
    check(path.stat().st_size > 0, f"EMPTY_ARCHIVE {path}")
    data = path.read_bytes()
    check(data.startswith(b"!<arch>\n"), f"NOT_AR_ARCHIVE {path}")
    offset = 8
    objects = 0
    names = []
    while offset + 60 <= len(data):
        header = data[offset:offset + 60]
        check(header[58:60] == b"`\n", f"MALFORMED_AR_HEADER {path} offset={offset}")
        name = header[:16].decode("ascii", "replace").strip()
        size_text = header[48:58].decode("ascii", "replace").strip()
        check(size_text.isdigit(), f"BAD_AR_MEMBER_SIZE {path}: {size_text!r}")
        size = int(size_text)
        start = offset + 60
        end = start + size
        check(end <= len(data), f"TRUNCATED_AR_MEMBER {path}: {name}")
        member = data[start:end]
        names.append(name.rstrip("/"))
        if len(member) >= 64 and member[:4] == b"\x7fELF":
            check(member[4] == 2, f"ARCHIVE_MEMBER_NOT_ELF64 {path}: {name}")
            check(member[5] == 1, f"ARCHIVE_MEMBER_NOT_LITTLE_ENDIAN {path}: {name}")
            e_machine = struct.unpack_from("<H", member, 18)[0]
            check(e_machine == EM_AARCH64,
                  f"ARCHIVE_MEMBER_NOT_AARCH64 {path}: {name} machine={e_machine}")
            objects += 1
        offset = end + (size & 1)
    check(objects > 0, f"ARCHIVE_HAS_NO_ELF_OBJECTS {path}")
    return objects, names


def check_dependency_archives(deps_root):
    archives = []
    for archive in BOOST_ARCHIVES:
        archives.append(deps_root / "boost-stage-arm64/lib" / archive)
    archives.extend((
        deps_root / "ossl-arm64/lib/libssl.a",
        deps_root / "ossl-arm64/lib/libcrypto.a",
        deps_root / "mariadb-connector-arm64/stage/lib/mariadb/libmariadb.a",
        deps_root / "readline-arm64/stage/lib/libreadline.a",
        deps_root / "readline-arm64/stage/lib/libhistory.a",
    ))
    results = []
    for archive in archives:
        resolved = archive.resolve()
        objects, names = inspect_archive(resolved)
        results.append((archive, resolved, objects, names))
    return results


def check_licenses(build_dir, deps_root, ndk_root):
    repo_licenses = REPO / "contrib/android/arm64/licenses"
    mirror_dir = build_dir / "dep-licenses"
    check(repo_licenses.is_dir(), f"MISSING_REPO_LICENSES {repo_licenses}")
    check(mirror_dir.is_dir(), f"MISSING_MIRRORED_LICENSES {mirror_dir}")

    mirrored = 0
    for name, markers in LICENSE_FILES.items():
        repo_path = repo_licenses / name
        check(repo_path.is_file() and repo_path.stat().st_size > 0,
              f"MISSING_REPO_LICENSE {repo_path}")
        text = repo_path.read_text(errors="replace")
        for marker in markers:
            check(marker in text, f"LICENSE_MARKER_MISSING {repo_path}: {marker!r}")

        source_path = deps_root / SOURCE_LICENSE_PATHS[name]
        check(source_path.is_file(), f"MISSING_SOURCE_LICENSE {source_path}")
        check(source_path.read_bytes() == repo_path.read_bytes(),
              f"LICENSE_COPY_MISMATCH {repo_path} source={source_path}")

        mirror_path = mirror_dir / name
        check(mirror_path.is_file() and mirror_path.read_bytes() == repo_path.read_bytes(),
              f"LICENSE_MIRROR_MISMATCH {mirror_path}")
        mirrored += 1

    stage_checks = (
        deps_root / "mariadb-connector-arm64/stage/COPYING.LIB",
        deps_root / "readline-arm64/stage/COPYING",
    )
    expected_stage = (
        repo_licenses / "MariaDB-Connector-C-COPYING.LIB",
        repo_licenses / "Readline-COPYING",
    )
    for stage_path, repo_path in zip(stage_checks, expected_stage):
        check(stage_path.is_file() and stage_path.read_bytes() == repo_path.read_bytes(),
              f"STAGED_LICENSE_MISMATCH {stage_path}")

    check(ndk_root / "NOTICE" and (ndk_root / "NOTICE").is_file(),
          f"MISSING_NDK_NOTICE {ndk_root / 'NOTICE'}")
    return mirrored


def check_readline_shim(deps_root, archives):
    repo_shim = REPO / "contrib/android/arm64/termcap_stub.c"
    repo_notice = REPO / "contrib/android/arm64/TERMCAP_SHIM_PROVENANCE.txt"
    stage_shim = deps_root / "readline-arm64/stage/termcap_stub.c"
    stage_notice = deps_root / "readline-arm64/stage/TERMCAP_SHIM_PROVENANCE.txt"
    doc = REPO / "doc/ANDROID_ARM64_BUILD.md"

    check(repo_shim.is_file() and repo_shim.stat().st_size > 0,
          f"MISSING_READLINE_SHIM {repo_shim}")
    check(stage_shim.is_file() and stage_shim.stat().st_size > 0,
          f"MISSING_STAGED_READLINE_SHIM {stage_shim}")
    check(repo_shim.read_bytes() == stage_shim.read_bytes(),
          f"READLINE_SHIM_COPY_MISMATCH {repo_shim} {stage_shim}")
    shim_text = repo_shim.read_text(errors="replace")
    for marker in ("int tgetent(", "return -1;", "int tgetflag(", "int tgetnum(",
                   "char *tgetstr(", "int tputs(", "char *tgoto("):
        check(marker in shim_text, f"READLINE_SHIM_MARKER_MISSING {marker!r}")

    check(repo_notice.is_file(), f"MISSING_READLINE_SHIM_NOTICE {repo_notice}")
    check(stage_notice.is_file() and stage_notice.read_bytes() == repo_notice.read_bytes(),
          f"READLINE_SHIM_NOTICE_MISMATCH {stage_notice}")
    check(doc.is_file(), f"MISSING_ANDROID_BUILD_DOC {doc}")
    doc_text = doc.read_text(errors="replace")
    for marker in ("termcap", "GPL-3.0", "arm64-v8a"):
        check(marker in doc_text, f"ANDROID_BUILD_DOC_MISSING {marker!r}")

    readline_archive = deps_root / "readline-arm64/stage/lib/libreadline.a"
    match = next((item for item in archives if item[0] == readline_archive), None)
    check(match is not None, "MISSING_READLINE_ARCHIVE_RESULT")
    check("termcap_stub.o" in match[3],
          "READLINE_ARCHIVE_MISSING_TERMCAP_STUB_OBJECT")
    return repo_shim, repo_notice, doc


def check_portability_lint(build_dir):
    tool = REPO / "tools/android_arm64_portability_lint.py"
    check(tool.is_file(), f"MISSING_PORTABILITY_LINT_TOOL {tool}")
    proc = run_capture(
        [sys.executable, str(tool), "--repo", str(REPO),
         "--build-dir", str(build_dir)],
        timeout=600,
    )
    output = proc.stdout + proc.stderr
    if proc.returncode != 0 or "ANDROID_ARM64_PORTABILITY_PASS" not in output:
        tail = "\n".join(output.strip().splitlines()[-10:])
        raise CheckFailure(f"ANDROID_PORTABILITY_LINT_FAILED: {tail}")
    return "ANDROID_ARM64_PORTABILITY_PASS" in output


def main():
    parser = argparse.ArgumentParser(description="Android ARM64 build verification")
    parser.add_argument("--build-dir", default=str(DEFAULT_BUILD_DIR))
    parser.add_argument("--deps-root", default=str(DEFAULT_DEPS_ROOT))
    parser.add_argument("--ndk-root", default=str(DEFAULT_NDK_ROOT))
    parser.add_argument("--report", default="", help="optional path to write the report")
    args = parser.parse_args()

    build_dir = Path(args.build_dir)
    deps_root = Path(args.deps_root)
    ndk_root = Path(args.ndk_root)

    lines = []

    def emit(text=""):
        print(text)
        lines.append(text)

    try:
        emit("== Android ARM64 build check ==")
        emit(f"repo={REPO}")
        emit(f"build_dir={build_dir}")
        emit(f"deps_root={deps_root}")
        emit(f"ndk_root={ndk_root}")

        ndk_notice = check_ndk(ndk_root)
        emit(f"ndk=release {EXPECTED_NDK_RELEASE} revision {EXPECTED_NDK_REVISION} notice={ndk_notice}")

        cache, c_compiler, cxx_compiler, cxx_version = check_cmake_metadata(
            build_dir, deps_root, ndk_root
        )
        emit(f"cmake_abi={cache['ANDROID_ABI']} platform={cache['ANDROID_PLATFORM']} "
             f"stl={cache['ANDROID_STL']} build_type={cache['CMAKE_BUILD_TYPE']}")
        emit(f"cmake_options=PLAYERBOTS={cache['PLAYERBOTS']} NOJEM={cache['NOJEM']} "
             f"TOOLS={cache['TOOLS']} core_pch={cache['USE_COREPCH']} "
             f"script_pch={cache['USE_SCRIPTPCH']}")
        emit(f"c_compiler={c_compiler}")
        emit(f"cxx_compiler={cxx_compiler} version={cxx_version}")

        check_build_rules(build_dir, deps_root, ndk_root)
        emit("build_rules=ok static_libstdc++=yes jemalloc=no")

        binaries = {
            "authserver": build_dir / "src/server/authserver/authserver",
            "worldserver": build_dir / "src/server/worldserver/worldserver",
        }
        for name, path in binaries.items():
            size = check_elf_header(path)
            needed, aligns, description = check_elf_details(path)
            emit(f"binary_{name}={path} ELF64/AArch64 PIE size={size} "
                 f"needed={','.join(sorted(set(needed)))} "
                 f"load_align={','.join(f'{a:#x}' for a in aligns)}")
            emit(f"file_{name}={description}")

        archives = check_dependency_archives(deps_root)
        for archive, resolved, objects, _ in archives:
            suffix = f" -> {resolved}" if archive != resolved else ""
            emit(f"archive={archive}{suffix} objects={objects} arch=AArch64")
        emit(f"archives_ok={len(archives)}")

        mirrored = check_licenses(build_dir, deps_root, ndk_root)
        emit(f"licenses_ok repo={len(LICENSE_FILES)} mirrored={mirrored} "
             f"ndk_notice={ndk_notice}")

        shim, shim_notice, doc = check_readline_shim(deps_root, archives)
        emit(f"readline_shim={shim} provenance={shim_notice} doc={doc}")

        check_portability_lint(build_dir)
        emit("portability_lint=ok build_evidence_only=yes")

        emit(f"ANDROID_ARM64_BUILD_PASS binaries={len(binaries)} archives={len(archives)} "
             f"licenses={len(LICENSE_FILES)}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 0
    except CheckFailure as exc:
        emit(f"ANDROID_ARM64_BUILD_FAIL: {exc}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 1


if __name__ == "__main__":
    sys.exit(main())
