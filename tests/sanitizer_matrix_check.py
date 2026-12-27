#!/usr/bin/env python3
"""Host-side ASan and UBSan matrix for extraction tools and navmesh loaders.

Runs the synthetic map extractor, MPQ, navpath route, and mmaps generator
output/resume checks with sanitizers enabled. A small negative fixture also
verifies that deliberate leaks, heap overflows, and signed overflow fail with
the reserved sanitizer exit code and report marker.
"""
import argparse
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_MMAPS_BINARY = (Path("/work/build/linux-x64-sanitize/src/tools"
                             "/mmaps_generator/mmaps_generator"))
SAN_RC = 86
SAN_MARKS = ("ERROR: AddressSanitizer", "ERROR: LeakSanitizer",
             "runtime error:", "SUMMARY: UndefinedBehaviorSanitizer")

SANITIZED_CHECKS = (
    ("map_extractor_coordinate",
     ["tests/map_extractor_coordinate_check.py", "--sanitize"],
     "MAP_EXTRACTOR_COORDINATE_CHECK_PASS sanitizer=yes"),
    ("map_extractor_mpq",
     ["tests/map_extractor_mpq_check.py", "--sanitize"],
     "MAP_EXTRACTOR_MPQ_CHECK_PASS sanitizer=yes"),
    ("navpath_route",
     ["tests/navpath_route_check.py", "--sanitize"],
     "NAVPATH_ROUTE_CHECK_PASS host_only=yes synthetic=yes genuine=no "
     "genuine_routes=0 sanitizer=yes"),
)

NEGATIVE_SOURCE = r'''
#include <climits>
#include <cstdlib>
#include <iostream>
#include <string>

volatile int sink = 0;

int main(int argc, char** argv)
{
    std::string mode = argc > 1 ? argv[1] : "";
    if (mode == "leak")
    {
        int* values = new int[4];
        values[0] = 7;
        sink = values[0];
        return 0;
    }
    if (mode == "heap")
    {
        char* bytes = static_cast<char*>(std::malloc(4));
        bytes[4] = 1;
        sink = bytes[4];
        std::free(bytes);
        return 0;
    }
    if (mode == "signed")
    {
        volatile int value = INT_MAX;
        sink = value + 1;
        return 0;
    }
    return 0;
}
'''


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def sanitizer_env():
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
    return env


def run_command(cmd, timeout, env=None, cwd=REPO):
    try:
        return subprocess.run(cmd, capture_output=True, text=True,
                              timeout=timeout, env=env, cwd=str(cwd))
    except FileNotFoundError as exc:
        raise CheckFailure(f"COMMAND_NOT_FOUND {cmd[0]}") from exc
    except subprocess.TimeoutExpired as exc:
        raise CheckFailure(f"COMMAND_TIMEOUT {timeout}s {cmd}") from exc


def compiler():
    override = os.environ.get("CXX")
    if override:
        resolved = shutil.which(override)
        check(resolved is not None, f"CXX_COMPILER_UNUSABLE {override!r}")
        return resolved
    for name in ("c++", "g++", "clang++"):
        resolved = shutil.which(name)
        if resolved:
            return resolved
    raise CheckFailure("CXX_COMPILER_MISSING")


def check_negative_runtime(workdir):
    source = workdir / "negative.cpp"
    binary = workdir / "negative"
    source.write_text(NEGATIVE_SOURCE, encoding="utf-8")
    flags = ["-O1", "-g", "-fno-omit-frame-pointer",
             "-fsanitize=address,undefined,float-cast-overflow",
             "-fno-sanitize=object-size", "-fno-sanitize-recover=all"]
    proc = run_command([compiler(), *flags, "-std=c++17", str(source),
                        "-o", str(binary)], 60)
    check(proc.returncode == 0,
          f"NEGATIVE_COMPILE_FAILED {proc.stderr[-1200:]!r}")
    env = sanitizer_env()
    expected = (
        ("leak", "LeakSanitizer"),
        ("heap", "AddressSanitizer"),
        ("signed", "runtime error:"),
    )
    for mode, marker in expected:
        proc = run_command([str(binary), mode], 30, env=env)
        output = (proc.stdout or "") + (proc.stderr or "")
        check(proc.returncode == SAN_RC and marker in output,
              f"NEGATIVE_SELFTEST_{mode} rc={proc.returncode} "
              f"out={output[-1000:]!r}")
    return len(expected)


def run_sanitized_check(label, script, marker):
    proc = run_command([sys.executable, *script], 600)
    output = (proc.stdout or "") + (proc.stderr or "")
    check(proc.returncode == 0,
          f"{label.upper()}_FAILED rc={proc.returncode} out={output[-1200:]!r}")
    check(marker in (proc.stdout or ""),
          f"{label.upper()}_MARKER_MISSING out={output[-800:]!r}")
    check(not any(mark in output for mark in SAN_MARKS),
          f"{label.upper()}_SANITIZER_MARKER out={output[-1200:]!r}")
    return marker


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mmaps-binary", default=str(DEFAULT_MMAPS_BINARY),
                        help="sanitized mmaps_generator executable")
    parser.add_argument("--skip-mmaps", action="store_true",
                        help="explicit local skip when no sanitized mmaps tree exists")
    args = parser.parse_args(argv)
    try:
        checks = 0
        for label, script, marker in SANITIZED_CHECKS:
            run_sanitized_check(label, script, marker)
            checks += 1
        mmaps_state = "yes"
        mmaps_binary = Path(args.mmaps_binary)
        if not mmaps_binary.is_file():
            if args.skip_mmaps:
                check(not os.environ.get("CI") and
                      os.environ.get("LOA_REQUIRE_SANITIZER_MMAPS") != "1",
                      "MMAPS_SKIP_FORBIDDEN_IN_REQUIRED_LANE")
                mmaps_state = "skipped"
            else:
                raise CheckFailure(
                    f"MISSING_SANITIZED_MMAPS_GENERATOR {mmaps_binary}")
        if mmaps_state == "yes":
            proc = run_command(
                [sys.executable, "tests/mmaps_output_check.py",
                 "--binary", str(mmaps_binary), "--sanitize"], 600)
            output = (proc.stdout or "") + (proc.stderr or "")
            check(proc.returncode == 0,
                  f"MMAPS_FAILED rc={proc.returncode} out={output[-1200:]!r}")
            check("MMAPS_OUTPUT_CHECK_PASS host_only=yes sanitizer=yes"
                  in (proc.stdout or ""),
                  f"MMAPS_MARKER_MISSING out={output[-800:]!r}")
            check(not any(mark in output for mark in SAN_MARKS),
                  f"MMAPS_SANITIZER_MARKER out={output[-1200:]!r}")
            checks += 1
        with tempfile.TemporaryDirectory(prefix="sanitizer-negative-") as tmp:
            negative = check_negative_runtime(Path(tmp))
        if mmaps_state == "skipped":
            print("SANITIZER_MATRIX_SKIP mmaps sanitized_generator=missing")
        print(f"SANITIZER_MATRIX_CHECK_PASS host_only=yes checks={checks} "
              f"mmaps={mmaps_state} negative={negative} sanitizer=yes")
        return 0
    except CheckFailure as exc:
        print(f"SANITIZER_MATRIX_CHECK_FAIL {exc}", file=sys.stderr)
        return 1
    except Exception as exc:
        print(f"SANITIZER_MATRIX_CHECK_ERROR {type(exc).__name__}: {exc}",
              file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
