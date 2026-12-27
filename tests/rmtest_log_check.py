#!/usr/bin/env python3
"""Host-only deterministic checks for rmtest log windows and diagnostics."""
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
FIXTURE = REPO / "tests/rmtest_log_fixture.cpp"


def main():
    compiler = shutil.which("g++")
    if compiler is None:
        print("RMTEST_LOG_CHECK_FAIL: MISSING_COMPILER")
        return 1
    workdir = Path(tempfile.mkdtemp(prefix="rmtest-log-check.", dir="/tmp"))
    try:
        binary = workdir / "fixture"
        compiled = subprocess.run(
            [compiler, "-std=c++17", "-Wall", "-Wextra", "-Werror",
             "-I", str(REPO / "contrib/android/rmtest"),
             str(FIXTURE), "-o", str(binary)],
            capture_output=True, text=True, timeout=60)
        if compiled.returncode != 0:
            print(f"RMTEST_LOG_CHECK_FAIL: COMPILE {compiled.stderr.strip()}")
            return 1
        run = subprocess.run([str(binary)], capture_output=True, text=True, timeout=30)
        if run.returncode != 0 or "RMTEST_LOG_FIXTURE_PASS" not in run.stdout:
            print(f"RMTEST_LOG_CHECK_FAIL: RUN rc={run.returncode} out={run.stdout.strip()} err={run.stderr.strip()}")
            return 1
        print("RMTEST_LOG_CHECK_PASS")
        return 0
    finally:
        shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
