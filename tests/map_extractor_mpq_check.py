#!/usr/bin/env python3
"""Synthetic StormLib MPQ fixture for map extractor loader classification."""
import argparse
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
FIXTURE = REPO / "tests/map_extractor_mpq_fixture.cpp"
DEFAULT_BUILD_DIR = Path("/work/build/linux-x64")
SAN_RC = 86
SAN_MARKS = ("ERROR: AddressSanitizer", "ERROR: LeakSanitizer",
             "runtime error:", "SUMMARY: UndefinedBehaviorSanitizer")


def sanitizer_failure(result, label):
    output = (result.stdout or "") + (result.stderr or "")
    if (result.returncode < 0 or result.returncode == SAN_RC or
            any(mark in output for mark in SAN_MARKS)):
        return f"{label} SANITIZER_ERROR rc={result.returncode} {output[-1200:]}"
    return None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sanitize", action="store_true",
                        help="build and run with ASan and UBSan")
    args = parser.parse_args(argv)
    compiler = shutil.which("g++")
    if compiler is None:
        print("ASSERT_FAIL: MISSING_COMPILER")
        return 1
    build_dir_value = os.environ.get("LOA_BUILD_DIR")
    if not build_dir_value and args.sanitize:
        candidate = DEFAULT_BUILD_DIR.parent / (DEFAULT_BUILD_DIR.name + "-sanitize")
        if (candidate / "dep/StormLib/libstorm.a").is_file():
            build_dir_value = str(candidate)
    build_dir = Path(build_dir_value or str(DEFAULT_BUILD_DIR)).resolve()
    storm_lib = build_dir / "dep/StormLib/libstorm.a"
    if not storm_lib.is_file():
        print(f"ASSERT_FAIL: MISSING_STORM_LIB {storm_lib}")
        return 1
    workdir = Path(tempfile.mkdtemp(prefix="map-extractor-mpq."))
    try:
        binary = workdir / "fixture"
        deps_lib = build_dir.parent / "deps/usr/lib/x86_64-linux-gnu"
        flags = (["-O1", "-g", "-fno-omit-frame-pointer",
                  "-fsanitize=address,undefined,float-cast-overflow",
                  "-fno-sanitize-recover=all"]
                 if args.sanitize else [])
        env = None
        if args.sanitize:
            env = os.environ.copy()
            env.update({
                "ASAN_OPTIONS": (f"exitcode={SAN_RC}:halt_on_error=1:"
                                 "detect_leaks=1:strict_string_checks=1:"
                                 "check_initialization_order=1:"
                                 "detect_stack_use_after_return=1:"
                                 "max_allocation_size_mb=512"),
                "UBSAN_OPTIONS": (f"exitcode={SAN_RC}:halt_on_error=1:"
                                  "print_stacktrace=1"),
            })
        command = [
            compiler, *flags, "-std=c++17", "-Wall", "-Wextra", "-Werror",
            "-I", str(REPO / "src/tools/map_extractor"),
            "-I", str(REPO / "src/tools/map_extractor/loadlib"),
            "-isystem", str(REPO / "dep/StormLib/src"),
            str(FIXTURE),
            str(REPO / "src/tools/map_extractor/loadlib.cpp"),
            str(REPO / "src/tools/map_extractor/wdt.cpp"),
            str(REPO / "src/tools/map_extractor/adt.cpp"),
            str(storm_lib),
        ]
        if deps_lib.is_dir():
            command.extend(["-L", str(deps_lib), f"-Wl,-rpath,{deps_lib}"])
        command.extend(["-lbz2", "-lz", "-ldl", "-lpthread",
                        "-o", str(binary)])
        compile_result = subprocess.run(
            command, capture_output=True, text=True, timeout=90, env=env)
        if compile_result.returncode != 0:
            print(f"ASSERT_FAIL: COMPILE_FAILED {compile_result.stderr.strip()}")
            return 1
        run_result = subprocess.run([str(binary), str(workdir)],
                                    capture_output=True, text=True, timeout=30,
                                    env=env)
        if args.sanitize:
            failure = sanitizer_failure(run_result, "FIXTURE")
            if failure:
                print(f"ASSERT_FAIL: {failure}")
                return 1
        if run_result.returncode != 0:
            detail = (run_result.stdout + run_result.stderr).strip()
            print(f"ASSERT_FAIL: FIXTURE_FAILED rc={run_result.returncode} {detail}")
            return 1
        suffix = " sanitizer=yes" if args.sanitize else ""
        print(f"MAP_EXTRACTOR_MPQ_CHECK_PASS{suffix}")
        return 0
    finally:
        shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
