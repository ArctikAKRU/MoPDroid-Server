#!/usr/bin/env python3
"""Host-only checks for rmtest process identity, orphan and listener helpers."""
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
FIXTURE = REPO / "tests/rmtest_runtime_helpers_fixture.cpp"


def main():
    compiler = shutil.which("g++")
    if compiler is None:
        print("RMTEST_RUNTIME_HELPERS_FAIL: MISSING_COMPILER")
        return 1
    workdir = Path(tempfile.mkdtemp(prefix="rmtest-runtime-helpers.", dir="/tmp"))
    try:
        binary = workdir / "fixture"
        compiled = subprocess.run(
            [compiler, "-std=c++17", "-Wall", "-Wextra", "-Werror",
             "-I", str(REPO / "contrib/android/rmtest"),
             str(FIXTURE), "-o", str(binary)],
            capture_output=True, text=True, timeout=120)
        if compiled.returncode != 0:
            print(f"RMTEST_RUNTIME_HELPERS_FAIL: COMPILE {compiled.stderr.strip()}")
            return 1
        run = subprocess.run([str(binary)], capture_output=True, text=True,
                             timeout=60)
        if run.returncode != 0 or "RM_RUNTIME_HELPERS_PASS" not in run.stdout:
            print(f"RMTEST_RUNTIME_HELPERS_FAIL: RUN rc={run.returncode} "
                  f"out={run.stdout.strip()} err={run.stderr.strip()}")
            return 1
        print("RMTEST_RUNTIME_HELPERS_PASS")
        return 0
    finally:
        shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
