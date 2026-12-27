#!/usr/bin/env python3
"""Synthetic and repository checks for the ARM64 portability lint."""
import importlib.util
import shutil
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TOOL = REPO / "tools/android_arm64_portability_lint.py"


class TestFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise TestFailure(message)


def write(root, rel, text):
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)


def load_tool():
    spec = importlib.util.spec_from_file_location("portability_lint", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def valid_endian_fixture(root):
    write(root, "src/server/shared/DataStores/DB2StorageLoader.h", """
class DB2FileLoader {
public:
    float getFloat(size_t field) const { float val; std::memcpy(&val, offset, sizeof(val)); EndianConvert(val); return val; }
    uint32 getUInt(size_t field) const { uint32 val; std::memcpy(&val, offset, sizeof(val)); EndianConvert(val); return val; }
};
""")
    write(root, "src/common/DataStores/DBCFileLoader.h", """
class DBCFileLoader {
public:
    float getFloat(size_t field) const { float val; std::memcpy(&val, offset, sizeof(val)); EndianConvert(val); return val; }
    uint32 getUInt(size_t field) const { uint32 val; std::memcpy(&val, offset, sizeof(val)); EndianConvert(val); return val; }
    uint64 getUInt64(size_t field) const { uint64 val; std::memcpy(&val, offset, sizeof(val)); EndianConvert(val); return val; }
};
""")
    fread_ok = """
void load() {
    uint32 header;
    if (fread(&header, 4, 1, f) != 1) return;
    EndianConvert(header);
}
"""
    write(root, "src/server/shared/DataStores/DB2StorageLoader.cpp", fread_ok)
    write(root, "src/common/DataStores/DBCFileLoader.cpp", fread_ok)
    write(root, "src/server/game/Maps/Map.h", """
static_assert(TRINITY_ENDIAN == TRINITY_LITTLEENDIAN, "little endian");
static_assert(sizeof(map_fileheader) == 44, "layout");
static_assert(sizeof(map_areaHeader) == 8, "layout");
static_assert(sizeof(map_heightHeader) == 16, "layout");
static_assert(sizeof(map_liquidHeader) == 16, "layout");
""")
    for rel in ("src/common/Collision/Management/MMapManager.cpp",
                "src/common/Collision/Maps/MapTree.cpp",
                "src/common/Collision/Models/WorldModel.cpp"):
        write(root, rel, 'static_assert(TRINITY_ENDIAN == TRINITY_LITTLEENDIAN, "little endian");\n')


def test_x86(tool, root):
    write(root, "src/bad.cpp", """
#include <immintrin.h>
void f() { __m128 x; _mm_add_epi32(x, x); }
""")
    findings = tool.scan_x86_intrinsics(root)
    joined = "\n".join(item[2] for item in findings)
    check("immintrin.h" in joined, "X86_UNGUARDED_HEADER_MISSED")
    check("_mm_add_epi32" in joined, "X86_UNGUARDED_INTRINSIC_MISSED")
    write(root, "src/bad.cpp", """
// _mm_add_epi32 in a comment is ignored
#if defined(__x86_64__)
#include <emmintrin.h>
void f() { _mm_add_epi32(a, b); }
#endif
""")
    check(not tool.scan_x86_intrinsics(root), "X86_GUARDED_FALSE_POSITIVE")
    write(root, "src/bad.cpp", """
#if defined(__aarch64__)
void f() { _mm_add_epi32(a, b); }
#endif
""")
    findings = tool.scan_x86_intrinsics(root)
    check(any("_mm_add_epi32" in item[2] for item in findings),
          "X86_ARM_BRANCH_INTRINSIC_MISSED")
    write(root, "src/bad.cpp", """
#if defined(__aarch64__)
#include <mm_malloc.h>
#else
#include <emmintrin.h>
#endif
void* f() { return _mm_malloc(16, 16); }
void g(void* p) { _mm_free(p); }
""")
    check(not tool.scan_x86_intrinsics(root), "X86_ALLOC_SHIM_FALSE_POSITIVE")
    write(root, "src/bad.cpp", "void* f() { return _mm_malloc(16, 16); }\n")
    findings = tool.scan_x86_intrinsics(root)
    check(any("without ARM fallback" in item[2] for item in findings),
          "X86_ALLOC_WITHOUT_SHIM_MISSED")
    write(root, "src/bad.cpp", "#include <immintrin.h>\n")
    check(tool.scan_x86_intrinsics(root), "X86_HEADER_ONLY_MISSED")


def test_unaligned(tool, root):
    write(root, "src/server/shared/DataStores/sample.h",
          "float v = *reinterpret_cast<float*>(offset + file.GetOffset(field));\n")
    findings = tool.scan_unaligned_loader_casts(root)
    check(findings, "UNALIGNED_REINTERPRET_MISSED")
    write(root, "src/server/shared/DataStores/sample.h",
          "*((uint32*)(&dataTable[offset])) = getRecord(y).getUInt(x);\n")
    findings = tool.scan_unaligned_loader_casts(root)
    check(findings, "UNALIGNED_C_CAST_MISSED")
    write(root, "src/server/shared/DataStores/sample.h",
          "std::memcpy(&dataTable[offset], &val, sizeof(val));\n"
          "const char* s = reinterpret_cast<const char*>(buffer + offset);\n"
          "*((uint8*)(&dataTable[offset])) = 1;\n")
    check(not tool.scan_unaligned_loader_casts(root),
          "UNALIGNED_SAFE_FALSE_POSITIVE")
    write(root, "src/server/shared/DataStores/sample.h",
          "MapInstanced* m = reinterpret_cast<MapInstanced*>(this);\n")
    check(not tool.scan_unaligned_loader_casts(root),
          "UNALIGNED_NON_BUFFER_FALSE_POSITIVE")


def test_long(tool, root):
    write(root, "src/server/game/Maps/Map.cpp", "long pos = ftell(file);\n")
    check(tool.scan_long_assumptions(root), "LONG_FTELL_MISSED")
    write(root, "src/server/game/Maps/Map.cpp",
          "uint32 n = sizeof(long); uint64 m = sizeof(uint64);\n")
    check(tool.scan_long_assumptions(root), "LONG_SIZEOF_MISSED")
    write(root, "src/server/game/Maps/Map.cpp",
          "std::streamoff pos = ftell(file); uint64 m = sizeof(uint64);\n")
    check(not tool.scan_long_assumptions(root), "LONG_SAFE_FALSE_POSITIVE")


def test_endian(tool, root):
    valid_endian_fixture(root)
    check(not tool.scan_endianness(root), "ENDIAN_VALID_FIXTURE_FAILED")
    write(root, "src/server/shared/DataStores/DB2StorageLoader.h", """
class DB2FileLoader {
public:
    uint32 getUInt(size_t field) const { uint32 val; std::memcpy(&val, offset, sizeof(val)); return val; }
};
""")
    findings = tool.scan_endianness(root)
    check(any("missing EndianConvert" in item[2] for item in findings),
          "ENDIAN_ACCESSOR_MISSED")
    valid_endian_fixture(root)
    write(root, "src/common/DataStores/DBCFileLoader.cpp", """
void load() {
    uint64 value;
    if (fread(&value, 8, 1, f) != 1) return;
}
""")
    findings = tool.scan_endianness(root)
    check(any("fread field missing EndianConvert" in item[2] for item in findings),
          "ENDIAN_FREAD_MISSED")
    valid_endian_fixture(root)
    write(root, "src/server/game/Maps/Map.h", """
static_assert(sizeof(map_fileheader) == 44, "layout");
""")
    findings = tool.scan_endianness(root)
    check(any("little-endian" in item[2] for item in findings),
          "ENDIAN_MAP_ASSERT_MISSED")
    valid_endian_fixture(root)
    write(root, "src/common/Collision/Maps/MapTree.cpp", "int x;\n")
    findings = tool.scan_endianness(root)
    check(any("MapTree.cpp" in item[0] for item in findings),
          "ENDIAN_COLLISION_ASSERT_MISSED")


def test_missing_files(tool, root):
    findings = tool.scan_endianness(root)
    check(findings, "ENDIAN_MISSING_LOADER_FILES_NOT_REPORTED")


def test_resolver_flags(tool, root):
    header = root / "src/common/Asio/Resolver.h"
    header.parent.mkdir(parents=True, exist_ok=True)
    header.write_text(
        "boost::asio::ip::resolver_base::flags flags = "
        "boost::asio::ip::resolver_base::all_matching;\n"
    )
    findings = tool.scan_resolver_flags(root)
    check(any("Resolver.h" in item[0] for item in findings),
          "RESOLVER_AI_ALL_FLAG_MISSED")
    header.write_text(
        "boost::asio::ip::resolver_base::flags flags{};\n"
    )
    check(not tool.scan_resolver_flags(root), "RESOLVER_DEFAULT_FLAG_REJECTED")


def main():
    tool = load_tool()
    tmp = Path(tempfile.mkdtemp(prefix="arm64-portability."))
    try:
        for name, test in (
                ("x86", test_x86),
                ("unaligned", test_unaligned),
                ("long", test_long),
                ("endian", test_endian),
                ("missing", test_missing_files),
                ("resolver", test_resolver_flags),
        ):
            root = tmp / name
            root.mkdir()
            test(tool, root)
            print("PORTABILITY_CASE_OK " + name)
        lines = []
        findings, counts = tool.run_check(
            REPO, tool.DEFAULT_BUILD_DIR, emit=lines.append,
            compile_targets=False,
        )
        check(not findings, "REPOSITORY_SOURCE_LINT_FINDINGS: %r" % (findings[:5],))
        print("REPOSITORY_SOURCE_LINT_OK %s" % counts)
        print("ANDROID_ARM64_PORTABILITY_CHECK_PASS")
        return 0
    except TestFailure as exc:
        print("ASSERT_FAIL: %s" % exc)
        return 1
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
