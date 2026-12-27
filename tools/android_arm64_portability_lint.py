#!/usr/bin/env python3
"""Static ARM64 portability lint for DB2/DBC and map loader code.

This is build/source evidence only. It does not establish Android runtime
readiness.
"""
import argparse
import re
import shlex
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_BUILD_DIR = Path("/work/build/android-arm64")

SOURCE_SUFFIXES = {".c", ".cc", ".cpp", ".cxx", ".h", ".hpp", ".hxx"}
X86_SCAN_ROOTS = ("src", "modules")

LOADER_GLOBS = (
    "src/common/DataStores/**/*.h",
    "src/common/DataStores/**/*.hpp",
    "src/common/DataStores/**/*.cpp",
    "src/server/shared/DataStores/**/*.h",
    "src/server/shared/DataStores/**/*.hpp",
    "src/server/shared/DataStores/**/*.cpp",
    "src/server/game/DataStores/DB2*.h",
    "src/server/game/DataStores/DB2*.cpp",
    "src/server/game/DataStores/DBC*.h",
    "src/server/game/DataStores/DBC*.cpp",
    "src/server/game/Maps/Map.h",
    "src/server/game/Maps/Map.cpp",
    "src/common/Collision/**/*.h",
    "src/common/Collision/**/*.cpp",
    "src/tools/**/*.h",
    "src/tools/**/*.hpp",
    "src/tools/**/*.cpp",
)

COMPILE_TARGETS = {
    "src/common/CMakeFiles/common.dir/DataStores/DBCFileLoader.cpp.o":
        "src/common/DataStores/DBCFileLoader.cpp",
    "src/common/CMakeFiles/common.dir/Collision/Management/MMapManager.cpp.o":
        "src/common/Collision/Management/MMapManager.cpp",
    "src/common/CMakeFiles/common.dir/Collision/Maps/MapTree.cpp.o":
        "src/common/Collision/Maps/MapTree.cpp",
    "src/common/CMakeFiles/common.dir/Collision/Models/WorldModel.cpp.o":
        "src/common/Collision/Models/WorldModel.cpp",
    "src/server/shared/CMakeFiles/shared.dir/DataStores/DB2StorageLoader.cpp.o":
        "src/server/shared/DataStores/DB2StorageLoader.cpp",
    "src/server/shared/CMakeFiles/shared.dir/DataStores/DBCDatabaseLoader.cpp.o":
        "src/server/shared/DataStores/DBCDatabaseLoader.cpp",
    "src/server/game/CMakeFiles/game.dir/DataStores/DB2Stores.cpp.o":
        "src/server/game/DataStores/DB2Stores.cpp",
    "src/server/game/CMakeFiles/game.dir/Maps/Map.cpp.o":
        "src/server/game/Maps/Map.cpp",
}

MAP_ENDIAN_FILES = (
    "src/server/game/Maps/Map.h",
    "src/common/Collision/Management/MMapManager.cpp",
    "src/common/Collision/Maps/MapTree.cpp",
    "src/common/Collision/Models/WorldModel.cpp",
)

MAP_LAYOUT_ASSERTS = (
    "sizeof(map_fileheader)",
    "sizeof(map_areaHeader)",
    "sizeof(map_heightHeader)",
    "sizeof(map_liquidHeader)",
)

X86_INTRINSIC_RE = re.compile(
    r"\b(?:__m128[a-z0-9_]*|__m256[a-z0-9_]*|__m512[a-z0-9_]*|"
    r"__builtin_ia32_[a-z0-9_]+|_mm256_[a-z0-9_]+|_mm512_[a-z0-9_]+)\b"
)
X86_MM_RE = re.compile(r"\b(_mm_[a-z0-9_]+)\b")
ALLOC_SHIM_TOKENS = {"_mm_malloc", "_mm_free"}
X86_HEADER_RE = re.compile(
    r"#\s*include\s*[<\"](?:emmintrin|xmmintrin|immintrin|smmintrin|"
    r"nmmintrin|pmmintrin|tmmintrin|mmintrin|x86intrin)\.h[>\"]"
)
X86_ARCH_RE = re.compile(
    r"\b(?:__x86_64__|__x86_64|__amd64__|__i386__|__i386|_M_X64|_M_AMD64|"
    r"_M_IX86|__SSE(?:\d+)?__|__AVX(?:\d+)?__|__MMX__)\b"
)
ARM_ARCH_RE = re.compile(
    r"\b(?:__aarch64__|__arm__|__ARM_NEON|__ARM_ARCH(?:_\w+)?|_M_ARM64)\b"
)
PREPROC_RE = re.compile(r"^\s*#\s*(if|ifdef|ifndef|elif|else|endif)\b(.*)$")

CAST_TYPE_RE = (
    r"(?:(?:const|volatile|signed|unsigned|struct|class)\s+)*"
    r"(?:u?int(?:8|16|32|64)(?:_t)?|float|double|char|void|short|int|long|"
    r"LocalizedString|std::[A-Za-z_]\w*)"
    r"(?:\s+(?:const|volatile))*"
)
REINTERPRET_CAST_RE = re.compile(
    r"reinterpret_cast\s*<\s*([^<>]+?)\s*>\s*\(([^)]*)\)"
)
C_STYLE_CAST_RE = re.compile(
    r"\(\s*(" + CAST_TYPE_RE + r")\s*(\*+)\s*\)"
)
BUFFER_ARG_RE = re.compile(
    r"\b(?:offset|dataTable|dataValue|stringTable|stringPool|stringHolders|"
    r"buffer|entry|ptr|rawData)\b|\bdata\s*[\[+]|\bdata\s*\)"
)
LONG_ASSUMPTION_RE = re.compile(
    r"\bsizeof\s*\(\s*(?:(?:unsigned|signed)\s+)?long(?:\s+long)?\s*\)|"
    r"\(\s*(?:(?:unsigned|signed)\s+)?long(?:\s+long)?\s*\*\s*\)|"
    r"\b(?:unsigned\s+|signed\s+)?long(?:\s+long)?\s+[A-Za-z_]\w*\b|"
    r"\(\s*(?:(?:unsigned|signed)\s+)?long(?:\s+long)?\s*\)\s*(?:ftell|strtol|atol)\b"
)
ACCESSOR_RE = re.compile(
    r"\b(?:float|uint32|uint64)\s+(get[A-Za-z0-9_]+)\s*\([^)]*\)\s*const\s*\{"
)
FREAD_ADDR_RE = re.compile(r"fread\s*\(\s*&([A-Za-z_]\w*)")
ENDIAN_ASSERT_RE = re.compile(
    r"static_assert\s*\(\s*TRINITY_ENDIAN\s*==\s*TRINITY_LITTLEENDIAN"
)


def strip_comments(text):
    out = []
    i = 0
    state = "code"
    quote = ""
    length = len(text)
    while i < length:
        char = text[i]
        nxt = text[i + 1] if i + 1 < length else ""
        if state == "code":
            if char == "/" and nxt == "/":
                state = "line"
                out.append("  ")
                i += 2
                continue
            if char == "/" and nxt == "*":
                state = "block"
                out.append("  ")
                i += 2
                continue
            if char in ("\"", "'"):
                state = "string"
                quote = char
            out.append(char)
            i += 1
            continue
        if state == "line":
            if char == "\n":
                state = "code"
                out.append("\n")
            else:
                out.append(" ")
            i += 1
            continue
        if state == "block":
            if char == "*" and nxt == "/":
                state = "code"
                out.append("  ")
                i += 2
                continue
            out.append("\n" if char == "\n" else " ")
            i += 1
            continue
        out.append(char)
        if char == "\\" and i + 1 < length:
            out.append(text[i + 1])
            i += 2
            continue
        if char == quote:
            state = "code"
        i += 1
    return "".join(out)


def condition_kind(expr):
    has_x86 = bool(X86_ARCH_RE.search(expr))
    has_arm = bool(ARM_ARCH_RE.search(expr))
    if has_x86 and not has_arm:
        return "x86"
    if has_arm and not has_x86:
        return "arm"
    if has_x86 and has_arm:
        return "mixed"
    return "generic"


def scan_x86_intrinsics(repo):
    findings = []
    for root_name in X86_SCAN_ROOTS:
        root = repo / root_name
        if not root.is_dir():
            continue
        for path in sorted(root.rglob("*")):
            if not path.is_file() or path.suffix.lower() not in SOURCE_SUFFIXES:
                continue
            text = strip_comments(path.read_text(errors="replace"))
            lines = text.splitlines()
            stack = []
            shim_lines = []
            rel = str(path.relative_to(repo))
            for number, line in enumerate(lines, 1):
                stripped = line.strip()
                pre = PREPROC_RE.match(stripped)
                if pre:
                    directive = pre.group(1)
                    expr = pre.group(2).strip()
                    if directive in ("if", "ifdef", "ifndef"):
                        if directive == "if":
                            kind = condition_kind(expr)
                        elif directive == "ifdef":
                            kind = condition_kind(expr)
                        else:
                            inverted = condition_kind(expr)
                            if inverted == "x86":
                                kind = "arm"
                            elif inverted == "arm":
                                kind = "arm_neg"
                            else:
                                kind = "generic"
                        stack.append({
                            "kind": kind,
                            "branch_guarded": kind == "x86",
                            "else_guarded": kind in ("arm", "arm_neg"),
                        })
                        continue
                    if directive == "elif" and stack:
                        kind = condition_kind(expr)
                        frame = stack[-1]
                        frame["kind"] = kind
                        frame["branch_guarded"] = kind == "x86"
                        continue
                    if directive == "else" and stack:
                        frame = stack[-1]
                        frame["branch_guarded"] = frame["else_guarded"]
                        frame["else_guarded"] = False
                        continue
                    if directive == "endif" and stack:
                        stack.pop()
                        continue
                guarded = any(frame["branch_guarded"] for frame in stack)
                if not guarded:
                    if "mm_malloc.h" in line or re.search(
                            r"\bvoid\s*\*\s*_mm_malloc\s*\(", line):
                        shim_lines.append(number)
                if guarded:
                    continue
                tokens = []
                tokens.extend(X86_INTRINSIC_RE.findall(line))
                tokens.extend(X86_HEADER_RE.findall(line))
                if tokens:
                    findings.append((
                        rel, number,
                        "x86-only intrinsic/header in unguarded branch: "
                        + ",".join(sorted(set(tokens))),
                    ))
                for token in X86_MM_RE.findall(line):
                    if token in ALLOC_SHIM_TOKENS:
                        continue
                    if guarded:
                        continue
                    findings.append((
                        rel, number,
                        "x86-only intrinsic in unguarded branch: " + token,
                    ))
                for token in X86_MM_RE.findall(line):
                    if token not in ALLOC_SHIM_TOKENS:
                        continue
                    if guarded:
                        continue
                    if any(shim_line <= number for shim_line in shim_lines):
                        continue
                    findings.append((
                        rel, number,
                        "x86-only allocator intrinsic without ARM fallback: " + token,
                    ))
    return findings


def target_alignment(target):
    clean = re.sub(r"\b(?:const|volatile|struct|class)\b", " ", target).strip()
    stars = clean.count("*")
    if stars == 0:
        return 1
    base = " ".join(clean.replace("*", " ").split())
    base_type = base.split()[-1] if base else base
    if stars == 1:
        if base_type in {
            "char", "signed", "unsigned", "int8", "uint8", "int8_t",
            "uint8_t", "void", "byte",
        } and base_type not in ("signed", "unsigned"):
            return 1
        if base_type in ("char", "void", "int8", "uint8", "int8_t",
                         "uint8_t", "byte"):
            return 1
        return 4
    return 8


def iter_loader_files(repo):
    files = set()
    for pattern in LOADER_GLOBS:
        for path in repo.glob(pattern):
            if path.is_file() and path.suffix.lower() in SOURCE_SUFFIXES:
                files.add(path)
    return sorted(files)


def scan_unaligned_loader_casts(repo, files=None):
    findings = []
    for path in (files if files is not None else iter_loader_files(repo)):
        rel = str(path.relative_to(repo))
        text = strip_comments(path.read_text(errors="replace"))
        for number, line in enumerate(text.splitlines(), 1):
            stripped = line.strip()
            if not stripped:
                continue
            has_buffer = bool(BUFFER_ARG_RE.search(line))
            if has_buffer:
                for match in REINTERPRET_CAST_RE.finditer(line):
                    target, _arg = match.group(1), match.group(2)
                    if target_alignment(target) > 1:
                        findings.append((rel, number,
                                         "alignment-increasing reinterpret_cast: "
                                         + stripped))
                for match in C_STYLE_CAST_RE.finditer(line):
                    before = line[match.start() - 1] if match.start() else ""
                    if before.isalnum() or before == "_":
                        continue
                    target = match.group(1) + match.group(2)
                    if target_alignment(target) > 1:
                        findings.append((rel, number,
                                         "alignment-increasing C-style cast: "
                                         + stripped))
    return findings


def scan_long_assumptions(repo, files=None):
    findings = []
    for path in (files if files is not None else iter_loader_files(repo)):
        rel = str(path.relative_to(repo))
        text = strip_comments(path.read_text(errors="replace"))
        for number, line in enumerate(text.splitlines(), 1):
            if LONG_ASSUMPTION_RE.search(line):
                findings.append((rel, number,
                                 "long-size/position assumption: " + line.strip()))
    return findings


def method_block(text, start_brace):
    depth = 0
    for index in range(start_brace, len(text)):
        if text[index] == "{":
            depth += 1
        elif text[index] == "}":
            depth -= 1
            if depth == 0:
                return text[start_brace:index + 1]
    return text[start_brace:]


def check_accessor_endian(repo, path):
    findings = []
    rel = str(path.relative_to(repo))
    text = strip_comments(path.read_text(errors="replace"))
    checked = 0
    for match in ACCESSOR_RE.finditer(text):
        checked += 1
        block = method_block(text, text.find("{", match.start()))
        if "EndianConvert(" not in block and "EndianConvert (" not in block:
            line = text.count("\n", 0, match.start()) + 1
            findings.append((rel, line,
                             "multi-byte accessor missing EndianConvert: "
                             + match.group(1)))
    if not checked:
        findings.append((rel, 1, "no multi-byte accessor methods found"))
    return findings


def check_fread_endian(repo, path):
    findings = []
    rel = str(path.relative_to(repo))
    text = strip_comments(path.read_text(errors="replace"))
    lines = text.splitlines()
    for number, line in enumerate(lines, 1):
        for match in FREAD_ADDR_RE.finditer(line):
            var = match.group(1)
            window = "\n".join(lines[number - 1:number + 8])
            if not re.search(r"EndianConvert\s*\(\s*" + re.escape(var) + r"\b",
                             window):
                findings.append((rel, number,
                                 "fread field missing EndianConvert: " + var))
    return findings


def scan_endianness(repo, files=None):
    findings = []
    loader_files = files if files is not None else iter_loader_files(repo)
    for name in ("src/server/shared/DataStores/DB2StorageLoader.h",
                 "src/common/DataStores/DBCFileLoader.h"):
        path = repo / name
        if path.is_file():
            findings.extend(check_accessor_endian(repo, path))
        else:
            findings.append((name, 1, "missing loader header"))
    for name in ("src/server/shared/DataStores/DB2StorageLoader.cpp",
                 "src/common/DataStores/DBCFileLoader.cpp"):
        path = repo / name
        if path.is_file():
            findings.extend(check_fread_endian(repo, path))
        else:
            findings.append((name, 1, "missing loader source"))
    for name in MAP_ENDIAN_FILES:
        path = repo / name
        if not path.is_file():
            findings.append((name, 1, "missing map/collision loader file"))
            continue
        text = strip_comments(path.read_text(errors="replace"))
        if not ENDIAN_ASSERT_RE.search(text):
            findings.append((name, 1, "missing little-endian static_assert"))
    map_header = repo / "src/server/game/Maps/Map.h"
    if map_header.is_file():
        text = strip_comments(map_header.read_text(errors="replace"))
        for expression in MAP_LAYOUT_ASSERTS:
            if not re.search(r"static_assert\s*\(\s*" + re.escape(expression)
                             + r"\s*==", text):
                findings.append((
                    "src/server/game/Maps/Map.h", 1,
                    "missing layout static_assert: " + expression,
                ))
    return findings


RESOLVER_AI_ALL_RE = re.compile(r"\bresolver_base::all_matching\b|\bAI_ALL\b")


def scan_resolver_flags(repo):
    findings = []
    for root_name in ("src", "modules"):
        root = repo / root_name
        if not root.is_dir():
            continue
        for path in sorted(root.rglob("*")):
            if not path.is_file() or path.suffix.lower() not in SOURCE_SUFFIXES:
                continue
            rel = str(path.relative_to(repo))
            text = strip_comments(path.read_text(errors="replace"))
            for number, line in enumerate(text.splitlines(), 1):
                if RESOLVER_AI_ALL_RE.search(line):
                    findings.append((
                        rel, number,
                        "resolver flag unsupported on Android: " + line.strip(),
                    ))
    return findings


def extract_compile_command(build_dir, target):
    proc = subprocess.run(
        ["ninja", "-C", str(build_dir), "-t", "commands", target],
        capture_output=True, text=True, timeout=60,
    )
    if proc.returncode != 0:
        raise RuntimeError(
            "NINJA_COMMAND_FAILED target=%s: %s"
            % (target, proc.stderr.strip().splitlines()[-1] if proc.stderr.strip() else "")
        )
    commands = [line for line in proc.stdout.splitlines() if line.strip()]
    if not commands:
        raise RuntimeError("NINJA_COMMAND_EMPTY target=" + target)
    tokens = shlex.split(commands[-1])
    if tokens[:3] == ["/usr/bin/cmake", "-E", "time"]:
        tokens = tokens[3:]
    cleaned = []
    skip = 0
    for token in tokens:
        if skip:
            skip -= 1
            continue
        if token in ("-MD", "-MT", "-MF", "-o"):
            skip = 1
            continue
        if token == "-c" or token == target:
            continue
        cleaned.append(token)
    return cleaned


def run_compile_lint(repo, build_dir, emit):
    findings = []
    for target, source in COMPILE_TARGETS.items():
        if not (repo / source).is_file():
            findings.append((source, 1, "missing compile source"))
            continue
        try:
            tokens = extract_compile_command(build_dir, target)
        except (RuntimeError, subprocess.TimeoutExpired, OSError) as exc:
            findings.append((source, 1, str(exc)))
            continue
        joined = " ".join(tokens)
        if "--target=aarch64" not in joined or "-DANDROID" not in joined:
            findings.append((source, 1, "compile command is not Android ARM64"))
            continue
        tokens += [
            "-Wunaligned-access",
            "-Wcast-align",
            "-fsyntax-only",
        ]
        try:
            proc = subprocess.run(
                tokens, cwd=str(build_dir), capture_output=True, text=True,
                timeout=180,
            )
        except subprocess.TimeoutExpired:
            findings.append((source, 1, "compile lint timed out"))
            continue
        output = proc.stdout + proc.stderr
        if proc.returncode != 0:
            errors = [line for line in output.splitlines() if "error:" in line]
            message = errors[0] if errors else "compile failed rc=%d" % proc.returncode
            findings.append((source, 1, message))
            continue
        source_abs = str((repo / source).resolve())
        for line in output.splitlines():
            if "warning:" not in line:
                continue
            if "[-Wunaligned-access]" not in line and "[-Wcast-align]" not in line:
                continue
            if source_abs not in line and source not in line:
                continue
            findings.append((source, 1, line.strip()))
        emit("compile_lint=%s ok" % source)
    return findings


def run_check(repo, build_dir, emit=None, compile_targets=True):
    if emit is None:
        emit = print
    findings = []
    files = iter_loader_files(repo)
    x86 = scan_x86_intrinsics(repo)
    unaligned = scan_unaligned_loader_casts(repo, files)
    longs = scan_long_assumptions(repo, files)
    endian = scan_endianness(repo, files)
    resolver = scan_resolver_flags(repo)
    findings.extend(("x86",) + item for item in x86)
    findings.extend(("unaligned",) + item for item in unaligned)
    findings.extend(("long",) + item for item in longs)
    findings.extend(("endian",) + item for item in endian)
    findings.extend(("resolver",) + item for item in resolver)
    if compile_targets:
        for item in run_compile_lint(repo, build_dir, emit):
            findings.append(("compile",) + item)
    emit("loader_files=%d x86_findings=%d unaligned_findings=%d "
         "long_findings=%d endian_findings=%d resolver_findings=%d"
         % (len(files), len(x86), len(unaligned), len(longs), len(endian),
            len(resolver)))
    for category, rel, line, message in findings:
        emit("PORTABILITY_FINDING %s %s:%d %s"
             % (category, rel, line, message))
    return findings, {
        "files": len(files),
        "x86": len(x86),
        "unaligned": len(unaligned),
        "long": len(longs),
        "endian": len(endian),
        "resolver": len(resolver),
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description="Android ARM64 static portability lint")
    parser.add_argument("--repo", default=str(REPO))
    parser.add_argument("--build-dir", default=str(DEFAULT_BUILD_DIR))
    parser.add_argument("--source-only", action="store_true",
                        help="skip cross-build syntax/compile lint")
    args = parser.parse_args(argv)
    repo = Path(args.repo).resolve()
    build_dir = Path(args.build_dir).resolve()
    findings, counts = run_check(
        repo, build_dir, compile_targets=not args.source_only,
    )
    if findings:
        print("ANDROID_ARM64_PORTABILITY_FAIL findings=%d" % len(findings))
        return 1
    print("ANDROID_ARM64_PORTABILITY_PASS loader_files=%d "
          "compile_targets=%d build_evidence_only=yes"
          % (counts["files"], 0 if args.source_only else len(COMPILE_TARGETS)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
