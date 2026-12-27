#!/usr/bin/env python3
"""Verify NOJEM allocator opt-out behavior in disposable CMake configs.

Configures Linux Ninja trees with NOJEM=1 and NOJEM=0 and checks that the
jemalloc target/archive/link entries appear only when requested. Also: each
folder compiles its own list of modules, and configuring one without playerbots
changes neither the source nor the folder configured before.
"""
import argparse
import re
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_DEPS_PREFIX = Path("/work/build/deps/usr")


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def run_capture(cmd, timeout=120):
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except FileNotFoundError as exc:
        raise CheckFailure(f"COMMAND_NOT_FOUND {cmd[0]}: {exc}") from exc
    except subprocess.TimeoutExpired as exc:
        raise CheckFailure(f"COMMAND_TIMEOUT {timeout}s: {' '.join(map(str, cmd))}") from exc
    return proc


def configure_tree(build_dir, prefix, nojem, playerbots="ON"):
    lib_dir = prefix / "lib/x86_64-linux-gnu"
    cmd = [
        "cmake", "-S", str(REPO), "-B", str(build_dir), "-G", "Ninja",
        "-Wno-dev",
        "-DCMAKE_BUILD_TYPE=Release",
        "-DSERVERS=ON",
        f"-DPLAYERBOTS={playerbots}",
        "-DTOOLS=0",
        f"-DNOJEM={nojem}",
        f"-DCMAKE_PREFIX_PATH={prefix}",
        f"-DBOOST_ROOT={prefix}",
        "-DBoost_USE_STATIC_LIBS=ON",
        f"-DMYSQL_INCLUDE_DIR={prefix / 'include/mariadb'}",
        f"-DMYSQL_LIBRARY={lib_dir / 'libmariadb.a'}",
        f"-DREADLINE_INCLUDE_DIR={prefix / 'include'}",
        f"-DREADLINE_LIBRARY={lib_dir / 'libreadline.a'}",
        f"-DZLIB_INCLUDE_DIR={prefix / 'include'}",
        f"-DZLIB_LIBRARY={lib_dir / 'libz.a'}",
    ]
    proc = run_capture(cmd)
    if proc.returncode != 0:
        tail = "\n".join((proc.stdout + proc.stderr).splitlines()[-40:])
        raise CheckFailure(f"CMAKE_CONFIGURE_FAILED nojem={nojem}\n{tail}")
    return proc


def link_libraries(build_ninja, name):
    text = build_ninja.read_text(errors="replace")
    match = re.search(
        r"^build src/server/%s/%s:.*?\n(?:  .*\n)+" % (name, name),
        text,
        re.M,
    )
    check(match is not None, f"MISSING_NINJA_TARGET {name} in {build_ninja}")
    link_match = re.search(r"^  LINK_LIBRARIES = (.*)$", match.group(0), re.M)
    check(link_match is not None, f"MISSING_LINK_LIBRARIES {name}")
    return link_match.group(1).split()


def check_nojem_enabled(build_dir):
    build_ninja = build_dir / "build.ninja"
    text = build_ninja.read_text(errors="replace")
    check("libjemalloc" not in text and "jemalloc.dir" not in text,
          "NOJEM_1_STILL_HAS_JEMALLOC_BUILD_RULES")
    for name in ("authserver", "worldserver"):
        libs = link_libraries(build_ninja, name)
        jemalloc = [token for token in libs if "jemalloc" in token]
        check(not jemalloc, f"NOJEM_1_UNEXPECTED_JEMALLOC_LINK {name}: {jemalloc}")


def check_nojem_disabled(build_dir):
    build_ninja = build_dir / "build.ninja"
    text = build_ninja.read_text(errors="replace")
    check(re.search(r"^build dep/jemalloc/libjemalloc\.a:", text, re.M) is not None,
          "NOJEM_0_MISSING_JEMALLOC_ARCHIVE_TARGET")
    check("dep/jemalloc/CMakeFiles/jemalloc.dir/src/jemalloc.c.o" in text,
          "NOJEM_0_MISSING_JEMALLOC_COMPILE_RULE")
    for name in ("authserver", "worldserver"):
        libs = link_libraries(build_ninja, name)
        check("dep/jemalloc/libjemalloc.a" in libs,
              f"NOJEM_0_MISSING_JEMALLOC_LINK {name}")


def source_state():
    """Names, sizes and times of the files next to the modules."""
    return {p.name: (p.stat().st_size, p.stat().st_mtime_ns)
            for p in (REPO / "modules").iterdir() if p.is_file()}


def check_module_list(build_dir, playerbots):
    loader = build_dir / "ModulesLoader.cpp"
    calls = re.findall(r"^\s+(AddSC_\w+)\(\);", loader.read_text(), re.M)
    check(("AddSC_mod_playerbots" in calls) == playerbots,
          f"MODULE_LIST playerbots={playerbots} {calls}")
    rules = re.findall(r"^build \S*ModulesLoader\.cpp\.o: \S+ (\S+)",
                       (build_dir / "build.ninja").read_text(), re.M)
    check([Path(rule).resolve() for rule in rules] == [loader.resolve()]
          or rules == ["ModulesLoader.cpp"],
          f"MODULE_LIST_NOT_FROM_THE_BUILD_FOLDER {rules}")


def main():
    parser = argparse.ArgumentParser(description="Verify NOJEM CMake allocator options")
    parser.add_argument("--deps-prefix", default=str(DEFAULT_DEPS_PREFIX))
    parser.add_argument("--report", default="", help="optional path to write the report")
    args = parser.parse_args()
    prefix = Path(args.deps_prefix)

    lines = []

    def emit(text=""):
        print(text)
        lines.append(text)

    try:
        check(prefix.is_dir(), f"MISSING_DEPS_PREFIX {prefix}")
        emit("== CMake allocator options check ==")
        emit(f"deps_prefix={prefix}")
        with tempfile.TemporaryDirectory(prefix="loa-alloc-check-") as temp_root:
            root = Path(temp_root)
            before = source_state()
            for nojem, checker, label in (
                (1, check_nojem_enabled, "disabled"),
                (0, check_nojem_disabled, "enabled"),
            ):
                build_dir = root / f"nojem-{nojem}"
                configure_tree(build_dir, prefix, nojem)
                checker(build_dir)
                emit(f"NOJEM={nojem} target_rules=ok allocator=jemalloc-{label}")
                check_module_list(build_dir, True)
            configure_tree(root / "tools-only", prefix, 1, "OFF")
            check_module_list(root / "tools-only", False)
            check_module_list(root / "nojem-1", True)
            check(source_state() == before, "CONFIGURE_CHANGED_THE_SOURCE")
            emit("module_list=per_folder source=unchanged")
        emit("CMAKE_ALLOCATOR_OPTIONS_PASS configs=3")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 0
    except CheckFailure as exc:
        emit(f"CMAKE_ALLOCATOR_OPTIONS_FAIL: {exc}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 1


if __name__ == "__main__":
    sys.exit(main())
