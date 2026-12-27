#!/usr/bin/env python3
"""Host-only probe check for map extractor source validation mode."""
import argparse
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
FIXTURE = REPO / "tests/map_extractor_source_fixture.cpp"
DEFAULT_BUILD_DIR = Path("/work/build/linux-x64")


def build_fixture(workdir, build_dir):
    compiler = shutil.which("g++")
    if compiler is None:
        raise RuntimeError("MISSING_COMPILER")
    binary = workdir / "fixture"
    command = [
        compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
        "-isystem", str(REPO / "dep/StormLib/src"),
        str(FIXTURE),
        str(build_dir / "dep/StormLib/libstorm.a"),
        "-lz", "-ldl", "-lpthread", "-o", str(binary),
    ]
    deps_lib = build_dir.parent / "deps/usr/lib/x86_64-linux-gnu"
    if deps_lib.is_dir():
        command[1:1] = ["-L", str(deps_lib), f"-Wl,-rpath,{deps_lib}"]
        command.append("-lbz2")
    result = subprocess.run(command, capture_output=True, text=True,
                            timeout=90)
    if result.returncode != 0:
        raise RuntimeError("FIXTURE_COMPILE_FAILED " + result.stderr[-800:])
    return binary


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-dir",
                        default=os.environ.get("LOA_BUILD_DIR",
                                               str(DEFAULT_BUILD_DIR)))
    args = parser.parse_args(argv)
    build_dir = Path(args.build_dir).resolve()
    extractor = build_dir / "src/tools/map_extractor/mapextractor"
    if not extractor.is_file():
        print(f"ASSERT_FAIL: MISSING_MAP_EXTRACTOR {extractor}")
        return 1
    workdir = Path(tempfile.mkdtemp(prefix="source-probe."))
    try:
        fixture = build_fixture(workdir, build_dir)
        for variant in ("good", "bad-canary", "missing-common"):
            result = subprocess.run([str(fixture), str(workdir), variant],
                                    capture_output=True, text=True, timeout=30)
            if result.returncode != 0:
                print(f"ASSERT_FAIL: FIXTURE_{variant} rc={result.returncode}")
                return 1
        good = workdir / "good"
        run = subprocess.run([
            str(extractor), "-i", str(good), "--probe-source", "enUS"
        ], cwd=good, capture_output=True, text=True, timeout=60)
        lines = run.stdout.splitlines()
        expected = ("COMPANION_SOURCE_PROBE v1 status=ok locale=enUS "
                    "build=18273 opened=9 canary=ok")
        if run.returncode != 0 or lines != [expected]:
            print(f"ASSERT_FAIL: GOOD_PROBE rc={run.returncode} "
                  f"stdout={run.stdout!r} stderr={run.stderr!r}")
            return 1
        for variant, status, named in (
                ("bad-canary", "bad_canary", "kind=file_malformed error=0 "
                 "archives=Data/enUS/locale-enUS.MPQ "
                 "file=DBFilesClient/Map.dbc"),
                ("missing-common", "open_failed", "kind=archive_missing "
                 "error=2 archives=Data/expansion4.MPQ file=")):
            root = workdir / variant
            bad = subprocess.run([
                str(extractor), "-i", str(root), "--probe-source", "enUS"
            ], cwd=root, capture_output=True, text=True, timeout=60)
            line, *rest = bad.stdout.splitlines() or [""]
            if (bad.returncode == 0 or
                    rest != ["SOURCE_PROBLEM v1 " + named] or
                    not line.startswith("COMPANION_SOURCE_PROBE v1 status=" +
                                        status + " ") or
                    "locale=enUS" not in line or "canary=" not in line):
                print(f"ASSERT_FAIL: {variant} PROBE rc={bad.returncode} "
                      f"stdout={bad.stdout!r} stderr={bad.stderr!r}")
                return 1
        bad_locale = subprocess.run([
            str(extractor), "-i", str(good), "--probe-source", "xxXX"
        ], cwd=good, capture_output=True, text=True, timeout=60)
        if (bad_locale.returncode == 0 or
                bad_locale.stdout.strip() !=
                "COMPANION_SOURCE_PROBE v1 status=bad_locale locale=- "
                "build=0 opened=0 canary=no"):
            print(f"ASSERT_FAIL: BAD_LOCALE rc={bad_locale.returncode} "
                  f"stdout={bad_locale.stdout!r}")
            return 1
        print("MAP_EXTRACTOR_SOURCE_PROBE_CHECK_PASS host_only=yes")
        return 0
    finally:
        shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
