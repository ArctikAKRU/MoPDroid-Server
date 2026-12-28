#!/usr/bin/env python3
"""Cross-build verification for the Android ARM64 MariaDB server artifacts.

Validates verified source inputs, the added Bionic patch, NDK/CMake build
metadata, ELF64 AArch64 PIE binaries, linkage, license mirrors, and
documentation caveats. This is cross-build evidence only; it does not execute
the binaries or establish Android runtime readiness.
"""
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
DEFAULT_BUILD_DIR = Path("/work/build/mariadb-android-arm64")
DEFAULT_SOURCE_DIR = Path("/work/build/mariadb-11.8.10-src")
DEFAULT_DEPS_ROOT = Path("/work/build")
DEFAULT_NDK_ROOT = Path("/ndk")
DEFAULT_VERIFIED_ROOT = Path("/packages/verified")

EXPECTED_NEEDED = {"libdl.so", "libm.so", "libc.so"}
EXPECTED_ABI = "arm64-v8a"
EXPECTED_PLATFORM = "android-30"
EXPECTED_NDK_REVISION = "28.2.13676358"
EXPECTED_NDK_RELEASE = "r28c"
MIN_LOAD_ALIGN = 0x4000
EM_AARCH64 = 183
ET_DYN = 3

ARCHIVE_HASHES = {
    "sources/mariadb-11.8.10.tar.gz":
        "77d62a86477d5b836da960f5228eb4e13458692ab775f2ad95d55fd4a4d3b117",
    "sources/openssl-3.5.10.tar.gz":
        "809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03",
    "mariadb/extras/pcre2-10.49.zip":
        "40fa9173e167648fb872beaaeab667c8778eb37fabeefffa99a7753edb1a9479",
    "mariadb/extras/fmt-12.2.0.zip":
        "a2f4a8d51178f954e4c339007f77edd76ba0cb2e36f87a48e5a5403d9be5878f",
}

CACHE_EXPECTED = {
    "ANDROID_ABI": EXPECTED_ABI,
    "ANDROID_PLATFORM": EXPECTED_PLATFORM,
    "ANDROID_STL": "c++_static",
    "CMAKE_BUILD_TYPE": "Release",
    "CMAKE_GENERATOR": "Ninja",
    "WITH_SSL": "bundled",
    "CONC_WITH_SSL": "WOLFSSL",
    "CONC_DEFAULT_SSL_VERIFY_SERVER_CERT": "ON",
    "PLUGIN_AUTH_MYSQL_SHA2": "STATIC",
    "PLUGIN_AUTH_PARSEC": "STATIC",
    "WITH_ZLIB": "system",
    "WITH_PCRE": "system",
    "WITH_LIBFMT": "system",
    "CMAKE_DISABLE_FIND_PACKAGE_OpenSSL": "TRUE",
    "WITH_MARIABACKUP": "OFF",
    "WITH_UNIT_TESTS": "OFF",
    "WITH_EMBEDDED_SERVER": "OFF",
    "WITH_WSREP": "False",
    "WITH_READLINE": "OFF",
    "PLUGIN_INNOBASE": "STATIC",
    "PLUGIN_PERFSCHEMA": "STATIC",
    "PLUGIN_TOKUDB": "NO",
    "PLUGIN_ROCKSDB": "NO",
    "PLUGIN_CONNECT": "NO",
    "PLUGIN_COLUMNSTORE": "NO",
    "PLUGIN_GSSAPI": "OFF",
    "PLUGIN_AUTH_GSSAPI": "NO",
}

BINARIES = {
    "mariadbd": "sql/mariadbd",
    "mariadb": "client/mariadb",
    "mariadb-admin": "client/mariadb-admin",
    "my_print_defaults": "extra/my_print_defaults",
}

LICENSE_FILES = {
    "wolfSSL-COPYING": ("GNU GENERAL PUBLIC LICENSE", "Version 3"),
    "wolfSSL-LICENSING": ("MariaDB Server", "MariaDB Client Libraries", "GPLv2"),
    "MariaDB-COPYING": ("GNU GENERAL PUBLIC LICENSE", "Version 2"),
    "MariaDB-Connector-C-COPYING.LIB": (
        "GNU LESSER GENERAL PUBLIC LICENSE",
        "Version 2.1",
    ),
    "OpenSSL-LICENSE.txt": ("Apache License", "Version 2.0"),
    "PCRE2-LICENCE.md": ("PCRE2 Licence", "BSD-3-Clause", "PCRE2-exception"),
    "zlib-LICENSE": ("This software is provided 'as-is'", "Jean-loup Gailly"),
}


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def run_capture(cmd, timeout=120, cwd=None):
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout,
                              cwd=str(cwd) if cwd else None)
    except FileNotFoundError as exc:
        raise CheckFailure(f"COMMAND_NOT_FOUND {cmd[0]}: {exc}") from exc
    except subprocess.TimeoutExpired as exc:
        raise CheckFailure(f"COMMAND_TIMEOUT {timeout}s: {' '.join(map(str, cmd))}") from exc
    return proc


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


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


def check_verified_inputs(verified_root):
    results = []
    for relative, expected in ARCHIVE_HASHES.items():
        path = verified_root / relative
        check(path.is_file(), f"MISSING_VERIFIED_ARCHIVE {path}")
        actual = sha256_file(path)
        check(actual == expected,
              f"VERIFIED_ARCHIVE_HASH_MISMATCH {relative}: {actual} != {expected}")
        results.append((relative, actual))
    return results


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


def check_compiler_metadata(build_dir, ndk_root):
    c_files = sorted(build_dir.glob("CMakeFiles/*/CMakeCCompiler.cmake"))
    cxx_files = sorted(build_dir.glob("CMakeFiles/*/CMakeCXXCompiler.cmake"))
    check(len(c_files) == 1, f"UNEXPECTED_C_COMPILER_FILES {c_files}")
    check(len(cxx_files) == 1, f"UNEXPECTED_CXX_COMPILER_FILES {cxx_files}")
    c_compiler = parse_cmake_var(c_files[0], "CMAKE_C_COMPILER")
    cxx_compiler = parse_cmake_var(cxx_files[0], "CMAKE_CXX_COMPILER")
    c_version = parse_cmake_var(c_files[0], "CMAKE_C_COMPILER_VERSION")
    cxx_version = parse_cmake_var(cxx_files[0], "CMAKE_CXX_COMPILER_VERSION")
    ndk_prefix = str(ndk_root.resolve())
    check(c_compiler.startswith(ndk_prefix), f"C_COMPILER_OUTSIDE_NDK {c_compiler!r}")
    check(cxx_compiler.startswith(ndk_prefix), f"CXX_COMPILER_OUTSIDE_NDK {cxx_compiler!r}")
    check(Path(c_compiler).name.startswith("clang"), f"UNEXPECTED_C_COMPILER {c_compiler!r}")
    check(Path(cxx_compiler).name.startswith("clang++"),
          f"UNEXPECTED_CXX_COMPILER {cxx_compiler!r}")
    check(c_version.startswith("19."), f"UNEXPECTED_C_COMPILER_VERSION {c_version!r}")
    check(cxx_version.startswith("19."), f"UNEXPECTED_CXX_COMPILER_VERSION {cxx_version!r}")
    return c_compiler, cxx_compiler, c_version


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
        "PCRE2_INCLUDE_DIR": deps_root / "pcre2-arm64/install/include",
        "LIBFMT_INCLUDE_DIR": deps_root / "fmt-12.2.0-src/fmt-12.2.0/include",
    }
    for key, expected in expected_paths.items():
        actual = cache.get(key, "")
        check(Path(actual) == expected if actual else False,
              f"UNEXPECTED_CACHE_PATH {key}={actual!r} expected={expected}")
    return cache


def ninja_block(text, target):
    start = text.find(f"build {target}:")
    check(start >= 0, f"MISSING_NINJA_TARGET {target}")
    end = text.find("\nbuild ", start + 1)
    return text[start:end if end != -1 else len(text)]


def check_build_rules(build_dir, deps_root, ndk_root):
    ninja_path = build_dir / "build.ninja"
    rules_path = build_dir / "CMakeFiles/rules.ninja"
    check(ninja_path.is_file(), f"MISSING_BUILD_NINJA {ninja_path}")
    check(rules_path.is_file(), f"MISSING_NINJA_RULES {rules_path}")
    text = ninja_path.read_text(errors="replace")
    rules_text = rules_path.read_text(errors="replace")
    wolf = "extra/wolfssl/libwolfssl.a"
    for define in ("-DHAVE_WOLFSSL", "-DWOLFSSL_USER_SETTINGS", "-DHAVE_TLS"):
        check(define in text, f"MISSING_TLS_DEFINE {define}")
    pcre2_lib = deps_root / "pcre2-arm64/install/lib"
    ndk_zlib = (ndk_root / "toolchains/llvm/prebuilt/linux-x86_64/sysroot/"
                "usr/lib/aarch64-linux-android/libz.a")
    clang = ndk_root / "toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
    global_markers = (
        str(clang), "-L" + str(pcre2_lib),
        wolf, str(ndk_zlib),
    )
    for marker in global_markers:
        check(marker in text or marker in rules_text,
              f"BUILD_NINJA_MISSING {marker!r}")

    block_common = (
        "-L" + str(pcre2_lib), str(ndk_zlib), "-static-libstdc++",
    )
    expected_blocks = {
        "sql/mariadbd": block_common + (wolf,
            "-lpcre2-8", "sql/libsql.a", "storage/innobase/libinnobase.a"),
        "client/mariadb": block_common + (wolf,
            "libmariadb/libmariadb/libmariadb.a", "mysys/libmysys.a",
            "extra/readline/libreadline.a",
            str(deps_root / "android-stubs/lib/libcurses.a")),
        "client/mariadb-admin": block_common + (wolf,
            "libmariadb/libmariadb/libmariadb.a", "mysys/libmysys.a"),
        "extra/my_print_defaults": block_common + (
            "mysys/libmysys.a", "strings/libstrings.a"),
    }
    for target, markers in expected_blocks.items():
        graph = subprocess.check_output(["ninja", "-C", str(build_dir), "-t",
                                         "commands", target], text=True)
        check(not re.search(r"lib(?:ssl|crypto)\.(?:a|so)\b|ossl-arm64| -l(?:ssl|crypto)\b", graph),
              f"OPENSSL_IN_MARIADB_BUILD {target}")
        block = ninja_block(text, target)
        if target == "extra/my_print_defaults":
            check(wolf not in block, "UNEXPECTED_TLS_DEPENDENCY")
        for marker in markers:
            check(marker in block, f"NINJA_TARGET_MISSING {target}: {marker!r}")
        check("/opt/mariadb" not in block, f"HOST_MARIADB_LINK_IN_TARGET {target}")
    return clang, pcre2_lib, ndk_zlib


SHARED_PATCHES = 10
PATCH_SPECS = (
    ("0004-bundled-wolfssl-connector.patch", "libmariadb/CMakeLists.txt",
     ("SET(SSL_LIBRARIES wolfssl)", "+#define HAVE_SNI", "+#define WOLFSSL_SYS_CA_CERTS",
      "mysql->net.pvio->type == PVIO_TYPE_SOCKET",
      "+#define HAVE_OPENSSL_CHECK_HOST 1", "+#define HAVE_BIO_METH_NEW 1"),
     None),
    ("0001-get_password-include-ctype.patch", "mysys/get_password.c",
     ("--- a/mysys/get_password.c", "+++ b/mysys/get_password.c",
      "@@ -25,0 +26 @@", "+#include <ctype.h>"),
     ("#include <m_ctype.h>", "#include <ctype.h>")),
    ("0002-client-mysql-no-curses-headers.patch", "client/mysql.cc",
     ("--- a/client/mysql.cc", "+++ b/client/mysql.cc",
       "-#ifdef HAVE_VIDATTR",
      "+#if defined(HAVE_VIDATTR) && defined(HAVE_CURSES_H) && defined(HAVE_TERM_H)"),
     None),
    ("0003-readline-histlib-string-h.patch", "extra/readline/histlib.h",
     ("--- a/extra/readline/histlib.h", "+++ b/extra/readline/histlib.h",
      "+#  if !defined(strchr) && !defined(HAVE_STRING_H)"),
     None),
)


def check_patch_provenance(source_dir, patches_dir):
    patch_bin = shutil.which("patch")
    check(patch_bin is not None, "MISSING_PATCH_TOOL")
    applied = []
    for patch_name, source_rel, markers, ordered_lines in PATCH_SPECS:
        repo_patch = patches_dir / patch_name
        check(repo_patch.is_file(), f"MISSING_MARIADB_PATCH {repo_patch}")
        patch_text = repo_patch.read_text(errors="replace")
        for marker in markers:
            check(marker in patch_text, f"PATCH_MARKER_MISSING {patch_name}: {marker!r}")
        source_file = source_dir / source_rel
        check(source_file.is_file(), f"MISSING_SOURCE_FILE {source_file}")
        source_text = source_file.read_text(errors="replace")
        if ordered_lines:
            first, second = ordered_lines
            check(re.search(re.escape(first) + r"\s*\n" + re.escape(second),
                            source_text) is not None,
                  f"SOURCE_PATCH_MARKER_MISSING {source_rel}")
        proc = run_capture(
            [patch_bin, "--batch", "--reverse", "--dry-run", "--fuzz=0", "-p1",
             "-i", str(repo_patch)],
            cwd=source_dir,
        )
        output = proc.stdout + proc.stderr
        check(proc.returncode == 0 and "FAILED" not in output,
              f"PATCH_REVERSE_DRY_RUN_FAILED {patch_name}: {output.strip()[-300:]}")
        applied.append(repo_patch)
    shared = sorted((patches_dir / "shared").iterdir())
    check(len(shared) == SHARED_PATCHES, f"SHARED_PATCHES {len(shared)}")
    for repo_patch in shared:
        proc = run_capture(
            [patch_bin, "--batch", "--reverse", "--dry-run", "--fuzz=0", "-p1",
             "-i", str(repo_patch)], cwd=source_dir)
        output = proc.stdout + proc.stderr
        check(proc.returncode == 0 and "FAILED" not in output,
              f"PATCH_REVERSE_DRY_RUN_FAILED {repo_patch.name}: "
              f"{output.strip()[-300:]}")
        applied.append(repo_patch)
    stub = REPO / "contrib/android/mariadb/curses_termcap_stub.c"
    check(stub.is_file(), f"MISSING_CURSES_STUB_SOURCE {stub}")
    stub_text = stub.read_text(errors="replace")
    for symbol in ("setupterm", "vidattr", "tgetent", "tgetstr", "tgetflag",
                   "tgetnum", "tgoto", "tputs"):
        check(symbol in stub_text, f"CURSES_STUB_MISSING {symbol}")
    archive = REPO.parent / "build/android-stubs/lib/libcurses.a"
    if archive.is_file():
        proc = run_capture(["ar", "t", str(archive)])
        check(proc.returncode == 0 and "curses_termcap_stub.o" in proc.stdout,
              "CURSES_STUB_ARCHIVE_MISSING_MEMBER")
    return applied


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
    check(proc.returncode == 0,
          f"READELF_PROGRAM_HEADERS_FAILED {path}: {proc.stderr.strip()}")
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
    check(proc.returncode == 0,
          f"READELF_INTERP_FAILED {path}: {proc.stderr.strip()}")
    check("/system/bin/linker64" in proc.stdout,
          f"UNEXPECTED_INTERPRETER {path}: {proc.stdout.strip()!r}")

    proc = run_capture([readelf, "-dW", str(path)])
    check(proc.returncode == 0,
          f"READELF_DYNAMIC_FAILED {path}: {proc.stderr.strip()}")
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
          f"UNEXPECTED_NEEDED_LIBS {path}: {sorted(set(needed))} "
          f"expected={sorted(EXPECTED_NEEDED)}")
    check(has_pie_flag, f"MISSING_DF_1_PIE {path}")

    proc = run_capture([file_tool, str(path)])
    check(proc.returncode == 0, f"FILE_TOOL_FAILED {path}: {proc.stderr.strip()}")
    description = proc.stdout.strip()
    for marker in ("ELF 64-bit LSB pie executable", "ARM aarch64",
                   f"for Android 30", f"NDK {EXPECTED_NDK_RELEASE} (13676358)"):
        check(marker in description,
              f"UNEXPECTED_FILE_METADATA {path}: missing {marker!r}")
    return needed, aligns, description


def check_licenses(deps_root, source_dir):
    repo_licenses = REPO / "contrib/android/mariadb/licenses"
    source_licenses = {
        "wolfSSL-COPYING": source_dir / "extra/wolfssl/wolfssl/COPYING",
        "wolfSSL-LICENSING": source_dir / "extra/wolfssl/wolfssl/LICENSING",
        "MariaDB-COPYING": source_dir / "COPYING",
        "MariaDB-Connector-C-COPYING.LIB": source_dir / "libmariadb/COPYING.LIB",
        "OpenSSL-LICENSE.txt": deps_root / "ossl-3.5.10/LICENSE.txt",
        "PCRE2-LICENCE.md":
            deps_root / "pcre2-arm64/install/share/doc/pcre2/LICENCE.md",
        "zlib-LICENSE": source_dir / "zlib/LICENSE",
    }
    mirrored = 0
    for name, markers in LICENSE_FILES.items():
        repo_path = repo_licenses / name
        check(repo_path.is_file(), f"MISSING_REPO_LICENSE {repo_path}")
        text = repo_path.read_text(errors="replace")
        for marker in markers:
            check(marker in text, f"LICENSE_MARKER_MISSING {name}: {marker!r}")
        source_path = source_licenses[name]
        check(source_path.is_file(), f"MISSING_SOURCE_LICENSE {source_path}")
        check(repo_path.read_bytes() == source_path.read_bytes(),
              f"LICENSE_MIRROR_MISMATCH {name}: {repo_path} {source_path}")
        mirrored += 1

    existing = {
        "MariaDB-Connector-C-COPYING.LIB":
            REPO / "contrib/android/arm64/licenses/MariaDB-Connector-C-COPYING.LIB",
        "OpenSSL-LICENSE.txt":
            REPO / "contrib/android/arm64/licenses/OpenSSL-LICENSE.txt",
    }
    for name, path in existing.items():
        check(path.is_file() and path.read_bytes() == (repo_licenses / name).read_bytes(),
              f"EXISTING_LICENSE_MISMATCH {path}")
    return mirrored


def check_docs():
    mariadb_doc = REPO / "doc/ANDROID_MARIADB_BUILD.md"
    provenance = REPO / "contrib/android/mariadb/PROVENANCE.md"
    companion_doc = REPO / "doc/ANDROID_COMPANION.md"
    for path in (mariadb_doc, provenance, companion_doc):
        check(path.is_file(), f"MISSING_DOC {path}")
    mariadb_text = mariadb_doc.read_text(errors="replace")
    for marker in ("11.8.10", "arm64-v8a", "Bionic", "not Android runtime",
                   "GPLv2", "mariadbd"):
        check(marker in mariadb_text, f"MARIADB_DOC_MISSING {marker!r}")
    companion_text = companion_doc.read_text(errors="replace")
    for marker in ("Android runtime proof", "extractNativeLibs",
                   "bootstrap.sql", "post-init.sql.in", "skip-networking",
                   "libcompanion_db.so", "libcompanion_runtime.so",
                   "libcompanion_backup.so", "libcompanion_data.so",
                   "COMPANION_DB_INIT_CHECK_PASS",
                   "COMPANION_RUNTIME_CHECK_PASS",
                   "COMPANION_BACKUP_CHECK_PASS",
                   "COMPANION_DATA_CHECK_PASS",
                   "Keystore", "manual-login", "GPL-3.0", "recovery"):
        check(marker in companion_text,
              f"COMPANION_DOC_MISSING {marker!r}")
    provenance_text = provenance.read_text(errors="replace")
    for marker in ("0002-client-mysql-no-curses-headers.patch",
                   "0003-readline-histlib-string-h.patch",
                   "0004-bundled-wolfssl-connector.patch", "curses_termcap_stub.c", "Readline"):
        check(marker in provenance_text,
              f"PROVENANCE_MISSING {marker!r}")
    return mariadb_doc, provenance, companion_doc


def main():
    parser = argparse.ArgumentParser(description="Android ARM64 MariaDB build verification")
    parser.add_argument("--build-dir", default=str(DEFAULT_BUILD_DIR))
    parser.add_argument("--source-dir", default=str(DEFAULT_SOURCE_DIR))
    parser.add_argument("--deps-root", default=str(DEFAULT_DEPS_ROOT))
    parser.add_argument("--ndk-root", default=str(DEFAULT_NDK_ROOT))
    parser.add_argument("--verified-root", default=str(DEFAULT_VERIFIED_ROOT))
    parser.add_argument("--report", default="", help="optional path to write the report")
    args = parser.parse_args()

    build_dir = Path(args.build_dir)
    source_dir = Path(args.source_dir)
    deps_root = Path(args.deps_root)
    ndk_root = Path(args.ndk_root)
    verified_root = Path(args.verified_root)
    lines = []

    def emit(text=""):
        print(text)
        lines.append(text)

    try:
        emit("== Android ARM64 MariaDB build check ==")
        emit(f"repo={REPO}")
        emit(f"build_dir={build_dir}")
        emit(f"source_dir={source_dir}")
        emit(f"deps_root={deps_root}")
        emit(f"ndk_root={ndk_root}")
        emit(f"verified_root={verified_root}")

        ndk_notice = check_ndk(ndk_root)
        emit(f"ndk=release {EXPECTED_NDK_RELEASE} revision {EXPECTED_NDK_REVISION} "
             f"notice={ndk_notice}")

        verified = check_verified_inputs(verified_root)
        for relative, digest in verified:
            emit(f"verified_input={relative} sha256={digest}")

        cache = check_cmake_metadata(build_dir, deps_root, ndk_root)
        c_compiler, cxx_compiler, c_version = check_compiler_metadata(build_dir, ndk_root)
        emit(f"cmake_abi={cache['ANDROID_ABI']} platform={cache['ANDROID_PLATFORM']} "
             f"stl={cache['ANDROID_STL']} build_type={cache['CMAKE_BUILD_TYPE']} "
             f"ssl={cache['WITH_SSL']} pcre={cache['WITH_PCRE']} "
             f"mariabackup={cache['WITH_MARIABACKUP']} wsrep={cache['WITH_WSREP']}")
        emit(f"c_compiler={c_compiler} version={c_version}")
        emit(f"cxx_compiler={cxx_compiler}")

        clang, pcre2_lib, ndk_zlib = check_build_rules(build_dir, deps_root, ndk_root)
        emit(f"build_rules=ok clang={clang} pcre2_lib={pcre2_lib} ndk_zlib={ndk_zlib}")

        patches = check_patch_provenance(
            source_dir, REPO / "contrib/android/mariadb/patches")
        emit(f"patch_provenance=ok patches={len(patches)} reverse_dry_run=clean "
             f"curses_stub=ok")

        for name, relative in BINARIES.items():
            path = build_dir / relative
            size = check_elf_header(path)
            needed, aligns, description = check_elf_details(path)
            emit(f"binary_{name}={path} ELF64/AArch64 PIE size={size} "
                 f"needed={','.join(sorted(set(needed)))} "
                 f"load_align={','.join(f'{a:#x}' for a in aligns)}")
            emit(f"file_{name}={description}")

        mirrored = check_licenses(deps_root, source_dir)
        emit(f"licenses_ok repo={mirrored} ndk_notice={ndk_notice}")

        docs = check_docs()
        emit(f"docs={','.join(map(str, docs))} runtime_claimed=no")

        emit(f"ANDROID_MARIADB_BUILD_PASS binaries=4 licenses={mirrored} cross_build_only=yes")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 0
    except CheckFailure as exc:
        emit(f"ANDROID_MARIADB_BUILD_FAIL: {exc}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 1


if __name__ == "__main__":
    sys.exit(main())
