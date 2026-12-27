#!/usr/bin/env python3
"""Host-side checks for the resumable navigation extraction pipeline."""
import json
import os
import stat
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SCRIPT = REPO / "tools" / "extract_navigation.py"

MAP_TOOL = r'''#!/usr/bin/env python3
import json, os, struct, sys
from pathlib import Path
log = os.environ.get("FAKE_CALL_LOG")
if log:
    with open(log, "a", encoding="utf-8") as handle:
        handle.write(json.dumps({"tool": "mapextractor", "argv": sys.argv[1:],
                                 "cwd": os.getcwd()}) + "\n")
argv = sys.argv[1:]
out = Path(argv[argv.index("-o") + 1])
mid = int(argv[argv.index("-m") + 1])
if os.environ.get("FAKE_FAIL_MAP") == str(mid):
    print("fake map failure")
    sys.exit(7)
(out / "maps").mkdir(parents=True, exist_ok=True)
header = b"MAPS" + struct.pack("<10I", 10, 18414, 0, 0, 44, 20, 0, 0, 0, 0)
payload = header + b"MHGT" + struct.pack("<I", 0) + b"\0" * 12
(out / "maps" / f"{mid:04d}_02_03.map").write_bytes(payload)
'''

VMAP_EX = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
log = os.environ.get("FAKE_CALL_LOG")
if log:
    with open(log, "a", encoding="utf-8") as handle:
        handle.write(json.dumps({"tool": "vmap4extractor", "argv": sys.argv[1:],
                                 "cwd": os.getcwd()}) + "\n")
argv = sys.argv[1:]
ids = [part for part in argv[argv.index("-m") + 1].split(",") if part]
Path("Buildings").mkdir(exist_ok=True)
Path("Buildings", "maps.txt").write_text(",".join(ids), encoding="utf-8")
'''

VMAP_ASM = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
log = os.environ.get("FAKE_CALL_LOG")
if log:
    with open(log, "a", encoding="utf-8") as handle:
        handle.write(json.dumps({"tool": "vmap4assembler", "argv": sys.argv[1:],
                                 "cwd": os.getcwd()}) + "\n")
src = Path(sys.argv[1])
dest = Path(sys.argv[2])
dest.mkdir(exist_ok=True)
ids = [part for part in (src / "maps.txt").read_text(encoding="utf-8").split(",") if part]
for mid in ids:
    (dest / f"{int(mid):04d}.vmtree").write_bytes(b"vmtree-data")
    (dest / f"{int(mid):04d}_03_02.vmtile").write_bytes(b"vmaps-data")
'''

MMAP_TOOL = r'''#!/usr/bin/env python3
import json, os, struct, sys
from pathlib import Path
log = os.environ.get("FAKE_CALL_LOG")
if log:
    with open(log, "a", encoding="utf-8") as handle:
        handle.write(json.dumps({"tool": "mmaps_generator", "argv": sys.argv[1:],
                                 "cwd": os.getcwd()}) + "\n")
argv = sys.argv[1:]
mid = int(argv[0])
report = Path(argv[argv.index("--skipReport") + 1])
report.parent.mkdir(parents=True, exist_ok=True)
Path("mmaps").mkdir(exist_ok=True)
if mid == 2:
    report.write_text("0002_02_03 no_vertices\n", encoding="utf-8")
else:
    report.write_text("", encoding="utf-8")
    nav = struct.pack("<15i10f", 0x444e4156, 7, 0, 0, 0, 0, 1, 3,
                      0, 0, 0, 0, 0, 0, 0,
                      0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0)
    header = struct.pack("<4I", 0x4d4d4150, 7, 7, len(nav)) + bytes([1, 0, 0, 0])
    (Path("mmaps") / f"{mid:04d}_02_03.mmtile").write_bytes(header + nav)
'''


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def write_tool(path, body):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(body, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR)


def setup(tmp):
    root = Path(tmp)
    tool_dir = root / "tools"
    write_tool(tool_dir / "map_extractor/mapextractor", MAP_TOOL)
    write_tool(tool_dir / "vmap4_extractor/vmap4extractor", VMAP_EX)
    write_tool(tool_dir / "vmap4_assembler/vmap4assembler", VMAP_ASM)
    write_tool(tool_dir / "mmaps_generator/mmaps_generator", MMAP_TOOL)
    mpq_root = root / "mpq"
    (mpq_root / "Data").mkdir(parents=True)
    data_dir = root / "data"
    (data_dir / "dbc").mkdir(parents=True)
    (data_dir / "dbc/LiquidType.dbc").write_bytes(b"liquid")
    return tool_dir, mpq_root, data_dir, root / "work", root / "calls.jsonl"


def run_pipeline(tool_dir, mpq_root, data_dir, work_dir, calls, maps,
                 extra=(), env_extra=None):
    env = os.environ.copy()
    env["FAKE_CALL_LOG"] = str(calls)
    if env_extra:
        env.update(env_extra)
    cmd = [sys.executable, str(SCRIPT),
           "--tool-dir", str(tool_dir), "--mpq-root", str(mpq_root),
           "--data-dir", str(data_dir), "--work-dir", str(work_dir),
           "--threads", "2"]
    for map_id in maps:
        cmd.extend(["--map", str(map_id)])
    cmd.extend(extra)
    return subprocess.run(cmd, capture_output=True, text=True, timeout=60, env=env)


def read_calls(path):
    if not path.is_file():
        return []
    return [json.loads(line) for line in path.read_text(
        encoding="utf-8").splitlines() if line.strip()]


def main():
    try:
        with tempfile.TemporaryDirectory(prefix="extract-nav-") as tmp:
            tool_dir, mpq_root, data_dir, work_dir, calls = setup(tmp)
            proc = run_pipeline(
                tool_dir, mpq_root, data_dir, work_dir, calls, [1, 2],
                ["--required-tile", "1:3:2"])
            check(proc.returncode == 0,
                  f"PIPELINE_RC out={proc.stdout!r} err={proc.stderr!r}")
            check(proc.stdout.startswith("EXTRACTION_PASS maps=2 audit_maps=2 "
                                         "mmaps=1 vmaps=2 generator_skips=1"),
                  f"PIPELINE_OUTPUT {proc.stdout!r}")
            audit = json.loads((work_dir / "mmap-audit.json").read_text())
            check(audit["result"] == "pass" and
                  audit["omissions"]["generator_skips"] == [
                      "maps/0002_02_03.map no_vertices"],
                  f"AUDIT {audit}")
            merged = (work_dir / "skip-report.txt").read_text(encoding="utf-8")
            check(merged == "0002_02_03 no_vertices\n", f"MERGED_REPORT {merged!r}")
            logged = read_calls(calls)
            tools = [entry["tool"] for entry in logged]
            check(tools.count("mapextractor") == 2 and
                  tools.count("vmap4extractor") == 1 and
                  tools.count("vmap4assembler") == 1 and
                  tools.count("mmaps_generator") == 2,
                  f"CALL_COUNTS {tools}")
            vmap_call = next(e for e in logged if e["tool"] == "vmap4extractor")
            check("-m" in vmap_call["argv"] and
                  vmap_call["argv"][vmap_call["argv"].index("-m") + 1] == "1,2" and
                  "--skipGameobjects" in vmap_call["argv"] and
                  Path(vmap_call["cwd"]) == work_dir / "vmap-scratch",
                  f"VMAP_CALL {vmap_call}")
            mmap_calls = [e for e in logged if e["tool"] == "mmaps_generator"]
            check(all(Path(e["cwd"]) == data_dir for e in mmap_calls),
                  f"MMAP_CWD {mmap_calls}")
            print("ASSERT_OK: PIPELINE_AND_SKIP_REPORT_MERGE", flush=True)

            calls.write_text("", encoding="utf-8")
            proc = run_pipeline(
                tool_dir, mpq_root, data_dir, work_dir, calls, [1, 2],
                ["--required-tile", "1:3:2", "--resume"])
            check(proc.returncode == 0 and proc.stdout.startswith("EXTRACTION_PASS"),
                  f"RESUME_RC out={proc.stdout!r} err={proc.stderr!r}")
            check(read_calls(calls) == [], f"RESUME_CALLED {read_calls(calls)}")
            print("ASSERT_OK: RESUME_SKIPS_COMPLETED_STAGES", flush=True)

            fail_dir = Path(tmp) / "fail"
            (fail_dir / "data/dbc").mkdir(parents=True)
            (fail_dir / "data/dbc/LiquidType.dbc").write_bytes(b"liquid")
            proc = run_pipeline(
                tool_dir, mpq_root, fail_dir / "data", fail_dir / "work",
                fail_dir / "calls.jsonl", [3],
                env_extra={"FAKE_FAIL_MAP": "3"})
            check(proc.returncode == 1 and
                  "EXTRACTION_FAIL COMMAND_FAILED stage=map:3 rc=7" in proc.stderr,
                  f"FAIL_CASE out={proc.stdout!r} err={proc.stderr!r}")
            state = fail_dir / "work" / "state.json"
            check(not state.exists() or "map:3" not in json.loads(
                state.read_text())["stages"], "FAILED_MAP_MARKED_COMPLETE")
            proc = run_pipeline(
                tool_dir, mpq_root, fail_dir / "data", fail_dir / "work",
                fail_dir / "calls.jsonl", [3], ["--resume"])
            check(proc.returncode == 0 and proc.stdout.startswith("EXTRACTION_PASS"),
                  f"FAIL_RESUME out={proc.stdout!r} err={proc.stderr!r}")
            print("ASSERT_OK: FAILED_STAGE_NOT_MARKED_AND_RESUMES", flush=True)

            bad = run_pipeline(
                tool_dir, mpq_root, fail_dir / "data",
                fail_dir / "data" / "nested-work", fail_dir / "calls.jsonl", [1])
            check(bad.returncode == 1 and "WORK_DIR_INSIDE_DATA_DIR" in bad.stderr,
                  f"WORK_DIR_GUARD {bad.stderr!r}")
            empty = subprocess.run(
                [sys.executable, str(SCRIPT), "--tool-dir", str(tool_dir),
                 "--mpq-root", str(mpq_root), "--data-dir", str(data_dir),
                 "--work-dir", str(work_dir)],
                capture_output=True, text=True, timeout=60)
            check(empty.returncode == 1 and "NO_MAPS_SELECTED" in empty.stderr,
                  f"NO_MAPS {empty.stderr!r}")
            print("ASSERT_OK: INPUT_GUARDS", flush=True)

        print("EXTRACT_NAVIGATION_CHECK_PASS host_only=yes", flush=True)
        return 0
    except CheckFailure as exc:
        print(f"EXTRACT_NAVIGATION_CHECK_FAIL {exc}", file=sys.stderr, flush=True)
        return 1
    except Exception as exc:
        print(f"EXTRACT_NAVIGATION_CHECK_ERROR {type(exc).__name__}: {exc}",
              file=sys.stderr, flush=True)
        return 1


if __name__ == "__main__":
    sys.exit(main())
