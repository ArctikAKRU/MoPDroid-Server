#!/usr/bin/env python3
"""Host-side checks for mmaps_generator output paths, atomic writes and resume.

Directory-validation cases use a minimal maps/vmaps/dbc tree. Generation cases
use a small synthetic --file mesh and LiquidType.dbc fixture, so no real game
data is required. All fixtures are synthetic and host-only.
"""
import argparse
import os
import resource
import signal
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_BINARY = (Path("/work/build/linux-x64/src/tools/mmaps_generator")
                  / "mmaps_generator")
SAN_RC = 86
SAN_MARKS = ("ERROR: AddressSanitizer", "ERROR: LeakSanitizer",
             "runtime error:", "SUMMARY: UndefinedBehaviorSanitizer")
_PROCESS_ENV = {}


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def setup_dirs(root):
    (root / "maps").mkdir(parents=True, exist_ok=True)
    (root / "vmaps").mkdir(parents=True, exist_ok=True)
    (root / "dbc").mkdir(parents=True, exist_ok=True)
    (root / "maps/0001_01_01.map").write_bytes(b"map")
    (root / "vmaps/0001.vmtree").write_bytes(b"vmap")


def setup_full(root):
    setup_dirs(root)
    liquid = struct.pack("<4sIIII", b"WDBC", 1, 4, 16, 0)
    liquid += struct.pack("<IIII", 1, 0, 0, 0)
    (root / "dbc/LiquidType.dbc").write_bytes(liquid)
    verts = [16200.0, 0.0, 16200.0,
             16300.0, 0.0, 16200.0,
             16300.0, 0.0, 16300.0,
             16200.0, 0.0, 16300.0]
    inds = [0, 2, 1, 0, 3, 2]
    mesh = struct.pack("<iiiII", 1, 1, 1, len(verts), len(inds))
    mesh += struct.pack("<%df" % len(verts), *verts)
    mesh += struct.pack("<%di" % len(inds), *inds)
    (root / "mesh.bin").write_bytes(mesh)


def run(binary, cwd, args, preexec_fn=None, timeout=30):
    env = None
    if _PROCESS_ENV:
        env = os.environ.copy()
        env.update(_PROCESS_ENV)
    proc = subprocess.run([str(binary)] + args, cwd=str(cwd),
                          capture_output=True, text=True, timeout=timeout,
                          preexec_fn=preexec_fn, env=env)
    if _PROCESS_ENV:
        output = (proc.stdout or "") + (proc.stderr or "")
        if (proc.returncode < 0 or proc.returncode == SAN_RC or
                any(mark in output for mark in SAN_MARKS)):
            raise CheckFailure(
                f"SANITIZER_ERROR args={args} rc={proc.returncode} "
                f"out={output[-1200:]!r}")
    return proc


def no_probe_leftovers(directory):
    return not any(p.name.startswith(".mmaps-write-probe-")
                   for p in Path(directory).iterdir())


def generate_args(out, cwd, *extra):
    return ["--silent", "--output", str(out),
            "--skipReport", str(Path(cwd) / "skip.txt"),
            "--file", str(Path(cwd) / "mesh.bin")] + list(extra)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binary", default=str(DEFAULT_BINARY),
                        help="mmaps_generator binary to exercise")
    parser.add_argument("--sanitize", action="store_true",
                        help="run with ASan and UBSan failure options")
    args = parser.parse_args(argv)
    sanitize = args.sanitize
    binary_path = args.binary
    global _PROCESS_ENV
    if sanitize:
        _PROCESS_ENV = {
            "ASAN_OPTIONS": (f"exitcode={SAN_RC}:halt_on_error=1:"
                             "detect_leaks=1:strict_string_checks=1:"
                             "check_initialization_order=1:"
                             "detect_stack_use_after_return=1:"
                             "max_allocation_size_mb=512"),
            "UBSAN_OPTIONS": (f"exitcode={SAN_RC}:halt_on_error=1:"
                              "print_stacktrace=1"),
        }
    try:
        binary = Path(binary_path)
        check(binary.is_file(), f"MISSING_MMAPS_GENERATOR {binary}")
        with tempfile.TemporaryDirectory(prefix="mmaps-output-") as tmp_name:
            tmp = Path(tmp_name)

            # Directory validation and default resolution (exits at DBC load).
            cwd = tmp / "default"
            cwd.mkdir()
            setup_dirs(cwd)
            proc = run(binary, cwd, ["--silent", "1"])
            check(proc.returncode == 251,
                  f"DEFAULT_RC {proc.returncode} {proc.stdout!r}")
            check((cwd / "mmaps").is_dir(), "DEFAULT_MMAPS_DIR_MISSING")
            check(no_probe_leftovers(cwd / "mmaps"), "PROBE_LEFTOVER_DEFAULT")

            cwd = tmp / "custom"
            cwd.mkdir()
            setup_dirs(cwd)
            nested = cwd / "out/nested/maps-out"
            proc = run(binary, cwd, ["--silent", "--output", str(nested),
                                     "1"])
            check(proc.returncode == 251 and nested.is_dir() and
                  not (cwd / "mmaps").exists() and
                  no_probe_leftovers(nested),
                  f"CUSTOM_RC {proc.returncode} {proc.stdout!r}")
            sentinel = nested / "sentinel.txt"
            sentinel.write_bytes(b"keep")
            proc = run(binary, cwd, ["--silent", "--output", str(nested),
                                     "1"])
            check(proc.returncode == 251 and not (cwd / "mmaps").exists() and
                  sentinel.read_bytes() == b"keep" and
                  no_probe_leftovers(nested),
                  "EXISTING_OUTPUT_PRESERVED")

            regular = cwd / "regular-file"
            regular.write_bytes(b"file")
            proc = run(binary, cwd, ["--silent", "--output", str(regular),
                                     "1"])
            check(proc.returncode == 253 and
                  "output directory" in proc.stdout and
                  "unavailable" in proc.stdout and
                  regular.is_file() and regular.read_bytes() == b"file",
                  f"REGULAR_FILE_RC {proc.returncode} {proc.stdout!r}")

            for args in (["--silent", "--output"],
                         ["--silent", "--output", "", "1"]):
                proc = run(binary, cwd, args)
                check(proc.returncode == 255,
                      f"EMPTY_OUTPUT_ACCEPTED {args} rc={proc.returncode}")

            cwd = tmp / "debug-missing"
            cwd.mkdir()
            setup_dirs(cwd)
            debug_out = cwd / "debug-out"
            proc = run(binary, cwd, ["--silent", "--debugOutput", "true",
                                     "--output", str(debug_out), "1"])
            check(proc.returncode == 253 and debug_out.is_dir() and
                  "'meshes' directory does not exist" in proc.stdout,
                  f"DEBUG_MESHES_RC {proc.returncode} {proc.stdout!r}")
            (cwd / "meshes").mkdir()
            proc = run(binary, cwd, ["--silent", "--debugOutput", "true",
                                     "--output", str(debug_out), "1"])
            check(proc.returncode == 251,
                  f"DEBUG_MESHES_PRESENT_RC {proc.returncode} "
                  f"{proc.stdout!r}")

            # Read-only output directory must fail before generation.
            cwd = tmp / "readonly"
            cwd.mkdir()
            setup_full(cwd)
            ro_out = cwd / "ro-out"
            ro_out.mkdir()
            ro_out.chmod(0o555)
            try:
                proc = run(binary, cwd, generate_args(ro_out, cwd))
                check(proc.returncode == 253 and
                      "output directory" in proc.stdout and
                      "unavailable" in proc.stdout and
                      not list(ro_out.iterdir()),
                      f"READONLY_RC {proc.returncode} "
                      f"{proc.stdout!r}")
            finally:
                ro_out.chmod(0o755)

            # Successful synthetic generation: valid header/tile, no temp files.
            cwd = tmp / "generate"
            cwd.mkdir()
            setup_full(cwd)
            out = cwd / "out"
            proc = run(binary, cwd, generate_args(out, cwd))
            check(proc.returncode == 0,
                  f"GENERATE_RC {proc.returncode} {proc.stderr!r}")
            base = out / "0001.mmap"
            tile = out / "0001_01_01.mmtile"
            skip = cwd / "skip.txt"
            check(base.is_file() and base.stat().st_size == 28,
                  "GENERATE_BASE_HEADER")
            check(tile.is_file() and tile.stat().st_size >= 120,
                  "GENERATE_TILE")
            tile_bytes = tile.read_bytes()
            header_size = struct.unpack_from("<I", tile_bytes, 12)[0]
            check(header_size == len(tile_bytes) - 20,
                  "GENERATE_TILE_PAYLOAD_SIZE")
            check(skip.read_text() == "", "GENERATE_SKIP_REPORT")
            check(not list(out.glob("*.tmp")), "GENERATE_TMP_LEFTOVER")

            # Second run skips the valid tile and reproduces identical bytes.
            proc = run(binary, cwd, generate_args(out, cwd))
            check(proc.returncode == 0 and
                  tile.read_bytes() == tile_bytes and
                  not list(out.glob("*.tmp")),
                  f"GENERATE_RESUME_RC {proc.returncode} {proc.stderr!r}")

            # Truncated/malformed tiles with valid outer header rebuild.
            tile.write_bytes(tile_bytes[:100])
            proc = run(binary, cwd, generate_args(out, cwd))
            check(proc.returncode == 0 and tile.read_bytes() == tile_bytes,
                  f"TRUNCATED_RESUME_RC {proc.returncode} {proc.stderr!r}")
            for label, payload in (("zero", 0), ("below_header", 99),
                                   ("bad_inner_magic", None),
                                   ("trailing", None)):
                if label == "trailing":
                    bad = tile_bytes + b"\0"
                else:
                    size = len(tile_bytes) - 20 if payload is None else payload
                    bad = bytearray(tile_bytes[:20])
                    struct.pack_into("<I", bad, 12, size)
                    bad.extend((b"\0" * 100) if payload is None
                               else (b"\0" * payload))
                    if label == "bad_inner_magic":
                        struct.pack_into("<I", bad, 20, 0)
                tile.write_bytes(bytes(bad))
                proc = run(binary, cwd, generate_args(out, cwd))
                check(proc.returncode == 0 and
                      tile.read_bytes() == tile_bytes,
                      f"MALFORMED_RESUME_{label}_RC {proc.returncode} "
                      f"{proc.stderr!r}")

            # Stale temporary files are replaced, not resumed or promoted.
            (out / "0001.mmap.tmp").write_bytes(b"stale-temp")
            (out / "0001_01_01.mmtile.tmp").write_bytes(b"stale-temp")
            proc = run(binary, cwd, generate_args(out, cwd))
            check(proc.returncode == 0 and
                  tile.read_bytes() == tile_bytes and
                  not list(out.glob("*.tmp")) and
                  base.stat().st_size == 28,
                  f"STALE_TEMP_RC {proc.returncode} {proc.stderr!r}")

            # Failed rebuild of a malformed tile removes the invalid file.
            bad = bytearray(tile_bytes[:20])
            struct.pack_into("<I", bad, 12, 0)
            tile.write_bytes(bytes(bad))
            (out / "0001_01_01.mmtile.tmp").mkdir()
            proc = run(binary, cwd, generate_args(out, cwd))
            check(proc.returncode != 0 and
                  "error_open_tile" in skip.read_text() and
                  not tile.exists() and base.stat().st_size == 28,
                  f"FAILED_REBUILD_RC {proc.returncode} "
                  f"stderr={proc.stderr!r} skip={skip.read_text()!r}")
            (out / "0001_01_01.mmtile.tmp").rmdir()
            proc = run(binary, cwd, generate_args(out, cwd))
            check(proc.returncode == 0 and
                  tile.read_bytes() == tile_bytes,
                  f"FAILED_REBUILD_RETRY_RC {proc.returncode} "
                  f"{proc.stderr!r}")

            # Existing skip report is truncated for this run.
            skip.write_text("0001_01_01 no_data\n")
            proc = run(binary, cwd, generate_args(out, cwd))
            check(proc.returncode == 0 and skip.read_text() == "",
                  f"STALE_SKIP_REPORT_RC {proc.returncode} "
                  f"skip={skip.read_text()!r}")

            # Missing skip report parent fails before publishing outputs.
            report_out = cwd / "report-out"
            report_args = ["--silent", "--output", str(report_out),
                           "--skipReport", str(cwd / "no-dir/skip.txt"),
                           "--file", str(cwd / "mesh.bin")]
            proc = run(binary, cwd, report_args)
            check(proc.returncode != 0 and
                  not (report_out / "0001.mmap").exists() and
                  not (report_out / "0001_01_01.mmtile").exists(),
                  f"SKIP_REPORT_MISSING_RC {proc.returncode} "
                  f"{proc.stderr!r}")

            # Header final path blocked by a directory: open/write failure
            # must return nonzero and preserve existing files.
            cwd = tmp / "header-fail"
            cwd.mkdir()
            setup_full(cwd)
            out = cwd / "out"
            out.mkdir()
            (out / "0001.mmap.tmp").mkdir()
            proc = run(binary, cwd, generate_args(out, cwd))
            check(proc.returncode != 0 and
                  "Cannot open" in proc.stderr and
                  "0001.mmap" in proc.stderr and
                  not (out / "0001.mmap").exists() and
                  (out / "0001.mmap.tmp").is_dir(),
                  f"HEADER_OPEN_FAIL_RC {proc.returncode} {proc.stderr!r}")

            cwd = tmp / "header-rename-fail"
            cwd.mkdir()
            setup_full(cwd)
            out = cwd / "out"
            out.mkdir()
            (out / "0001.mmap").mkdir()
            proc = run(binary, cwd, generate_args(out, cwd))
            check(proc.returncode != 0 and
                  "Cannot write" in proc.stderr and
                  "0001.mmap" in proc.stderr and
                  not list(out.glob("*.tmp")) and
                  (out / "0001.mmap").is_dir(),
                  f"HEADER_RENAME_FAIL_RC {proc.returncode} "
                  f"{proc.stderr!r}")

            # One tile cannot be opened: skip recorded, failure nonzero.
            cwd = tmp / "tile-fail"
            cwd.mkdir()
            setup_full(cwd)
            out = cwd / "out"
            out.mkdir()
            (out / "0001_01_01.mmtile.tmp").mkdir()
            proc = run(binary, cwd, generate_args(out, cwd))
            check(proc.returncode != 0 and
                  "Cannot open" in proc.stderr and
                  "0001_01_01.mmtile" in proc.stderr and
                  "0001_01_01 error_open_tile" in
                  (cwd / "skip.txt").read_text() and
                  not (out / "0001_01_01.mmtile").exists() and
                  (out / "0001.mmap").stat().st_size == 28,
                  f"TILE_OPEN_FAIL_RC {proc.returncode} {proc.stderr!r}")

            # Simulated full disk during tile write: failure reported, temp
            # removed, header remains, no partial tile published.
            cwd = tmp / "disk-full"
            cwd.mkdir()
            setup_full(cwd)
            out = cwd / "out"
            def limit_file_size():
                signal.signal(signal.SIGXFSZ, signal.SIG_IGN)
                resource.setrlimit(resource.RLIMIT_FSIZE, (256, 256))
            proc = run(binary, cwd, generate_args(out, cwd),
                       preexec_fn=limit_file_size)
            check(proc.returncode != 0 and
                  "error_write_tile" in (cwd / "skip.txt").read_text() and
                  not (out / "0001_01_01.mmtile").exists() and
                  not list(out.glob("*.tmp")) and
                  (out / "0001.mmap").stat().st_size == 28,
                  f"DISK_FULL_RC {proc.returncode} "
                  f"{proc.stderr!r} skip={(cwd / 'skip.txt').read_text()!r}")

            # Long path >1024 bytes with each component within limits.
            cwd = tmp / "long-path"
            cwd.mkdir()
            setup_full(cwd)
            long_out = cwd
            for i in range(24):
                long_out = long_out / (("dir%02d" % i) + "x" * 56)
            check(len(str(long_out)) > 1024, "LONG_PATH_FIXTURE_TOO_SHORT")
            proc = run(binary, cwd, generate_args(long_out, cwd))
            check(proc.returncode == 0 and
                  (long_out / "0001.mmap").stat().st_size == 28 and
                  (long_out / "0001_01_01.mmtile").is_file(),
                  f"LONG_PATH_RC {proc.returncode} {proc.stderr!r}")

            # Path over platform limit fails cleanly.
            cwd = tmp / "too-long-path"
            cwd.mkdir()
            setup_dirs(cwd)
            too_long = cwd
            for i in range(40):
                too_long = too_long / (("part%02d" % i) + "y" * 190)
            check(len(str(too_long)) > 4096, "TOO_LONG_FIXTURE_TOO_SHORT")
            proc = run(binary, cwd, ["--silent", "--output", str(too_long),
                                     "1"])
            check(proc.returncode == 253 and
                  "output directory" in proc.stdout and
                  "unavailable" in proc.stdout,
                  f"TOO_LONG_RC {proc.returncode} {proc.stdout!r}")

        suffix = " sanitizer=yes" if sanitize else ""
        print(f"MMAPS_OUTPUT_CHECK_PASS host_only=yes{suffix}", flush=True)
        return 0
    except CheckFailure as exc:
        print(f"MMAPS_OUTPUT_CHECK_FAIL {exc}", file=sys.stderr, flush=True)
        return 1
    except Exception as exc:
        print(f"MMAPS_OUTPUT_CHECK_ERROR {type(exc).__name__}: {exc}",
              file=sys.stderr, flush=True)
        return 1


if __name__ == "__main__":
    sys.exit(main())
