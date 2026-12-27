#!/usr/bin/env python3
"""Host-side checks for the resumable full terrain extraction driver."""
import json
import os
import shutil
import stat
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SCRIPT = REPO / "tools" / "extract_terrain.py"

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
    print("fake terrain failure")
    sys.exit(7)
tiles_map = json.loads(Path(os.environ["FAKE_TILES_FILE"]).read_text())
tiles = list(tiles_map.get(str(mid), []))
if os.environ.get("FAKE_DROP_MAP") == str(mid) and tiles:
    tiles = tiles[1:]
if os.environ.get("FAKE_EXTRA_MAP") == str(mid):
    tiles.append([0, 0])
build = int(os.environ.get("FAKE_HEADER_BUILD", "18273"))
maps = out / "maps"
maps.mkdir(parents=True, exist_ok=True)
for x, y in tiles:
    if os.environ.get("FAKE_BAD_TILE_MAP") == str(mid):
        payload = b"NOPE"
    else:
        payload = struct.pack("<4s10I", b"MAPS", 10, build,
                              0, 0, 0, 0, 0, 0, 0, 0)
    (maps / f"{mid:04d}_{y:02d}_{x:02d}.map").write_bytes(payload)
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


def make_dbc(records):
    strings = b""
    offsets = []
    for _map_id, name in records:
        offsets.append(len(strings))
        strings += name.encode("ascii") + b"\0"
    body = b"".join(struct.pack("<II", map_id, offset)
                    for (map_id, _), offset in zip(records, offsets))
    return (b"WDBC" + struct.pack("<4I", len(records), 2, 8, len(strings))
            + body + strings)


def make_wdt(active, wmo=None):
    main = bytearray(64 * 64 * 8)
    for x, y in active:
        struct.pack_into("<I", main, (y * 64 + x) * 8, 1)
    data = b"MVER" + struct.pack("<I", 4) + struct.pack("<I", 18)
    if wmo is not None:
        data += b"MWMO" + struct.pack("<I", len(wmo)) + wmo
    data += b"MAIN" + struct.pack("<I", len(main)) + bytes(main)
    return data


def make_adt():
    return (b"MVER" + struct.pack("<I", 4) + struct.pack("<I", 18)
            + b"MHDR" + struct.pack("<I", 64) + b"\0" * 64)


def make_fixture(base):
    base = Path(base)
    tool_dir = base / "tools"
    write_tool(tool_dir / "map_extractor/mapextractor", MAP_TOOL)
    mpq_root = base / "mpq"
    (mpq_root / "Data").mkdir(parents=True)
    wdt_root = base / "wdt"
    adt_root = base / "adt"
    maps_def = {
        0: ("ZeroMap", [(1, 1)], None),
        1: ("TestMap", [(25, 29), (26, 29)], None),
        2: ("SecondMap", [(3, 2)], None),
        34: ("WmoMap", [], b"wmo\0"),
    }
    dbc = base / "Map.dbc"
    dbc.write_bytes(make_dbc([(mid, spec[0])
                              for mid, spec in sorted(maps_def.items())]))
    for map_id, (name, active, wmo) in maps_def.items():
        wdt_dir = wdt_root / "World" / "Maps" / name
        wdt_dir.mkdir(parents=True)
        (wdt_dir / f"{name}.wdt").write_bytes(make_wdt(active, wmo=wmo))
        adt_dir = adt_root / name
        adt_dir.mkdir(parents=True)
        for x, y in active:
            (adt_dir / f"{name}_{x:02d}_{y:02d}.adt").write_bytes(make_adt())
    tiles_file = base / "tiles.json"
    tiles_file.write_text(json.dumps({"0": [[1, 1]],
                                      "1": [[25, 29], [26, 29]],
                                      "2": [[3, 2]]}), encoding="utf-8")
    inventory = base / "inventory.json"
    inventory_tiles = []
    for map_id, (_name, active, _wmo) in sorted(maps_def.items()):
        for x, y in active:
            inventory_tiles.append(f"maps/{map_id:04d}_{y:02d}_{x:02d}.map")
    inventory.write_text(json.dumps(
        {"schema": "loa-terrain-expected/v1", "tiles": sorted(inventory_tiles)},
        sort_keys=True), encoding="utf-8")
    return {
        "base": base, "tool_dir": tool_dir, "mpq_root": mpq_root,
        "map_dbc": dbc, "wdt_root": wdt_root, "adt_root": adt_root,
        "tiles_file": tiles_file, "inventory": inventory,
        "data": base / "data", "work": base / "work",
        "calls": base / "calls.jsonl",
    }


def run_tool(fx, extra=(), env_extra=None, inventory=False):
    env = os.environ.copy()
    env["FAKE_TILES_FILE"] = str(fx["tiles_file"])
    env["FAKE_CALL_LOG"] = str(fx["calls"])
    if env_extra:
        env.update(env_extra)
    cmd = [sys.executable, str(SCRIPT),
           "--tool-dir", str(fx["tool_dir"]), "--mpq-root", str(fx["mpq_root"])]
    if inventory:
        cmd.extend(["--inventory", str(fx["inventory"])])
    else:
        cmd.extend(["--map-dbc", str(fx["map_dbc"]),
                    "--wdt-root", str(fx["wdt_root"])])
    cmd.extend(["--data-dir", str(fx["data"]), "--work-dir", str(fx["work"])])
    cmd.extend(extra)
    return subprocess.run(cmd, capture_output=True, text=True, timeout=60, env=env)


def read_calls(path):
    if not path.is_file():
        return []
    return [json.loads(line) for line in path.read_text(
        encoding="utf-8").splitlines() if line.strip()]


def main():
    try:
        with tempfile.TemporaryDirectory(prefix="extract-terrain-") as tmp:
            root = Path(tmp)

            mismatch = make_fixture(root / "mismatch")
            proc = run_tool(mismatch)
            check(proc.returncode == 1 and
                  "TERRAIN_COVERAGE_FAILED TERRAIN_BUILD_MISMATCH" in proc.stderr,
                  f"BUILD_MISMATCH out={proc.stdout!r} err={proc.stderr!r}")
            check(not (mismatch["data"] / "dbc/terrain-coverage.json").exists(),
                  "MISMATCH_SIDECAR_WRITTEN")
            proc = run_tool(mismatch)
            check(proc.returncode == 1 and
                  "TERRAIN_OUTPUT_NOT_EMPTY" in proc.stderr,
                  f"FRESH_NONEMPTY {proc.stderr!r}")
            print("ASSERT_OK: BUILD_MISMATCH_AND_FRESH_NONEMPTY_REFUSED", flush=True)

            fx = make_fixture(root / "main")
            proc = run_tool(fx, [
                "--allow-build-override", "--adt-root", str(fx["adt_root"]),
                "--required-tile", "1:25:29"])
            check(proc.returncode == 0,
                  f"MAIN_RC out={proc.stdout!r} err={proc.stderr!r}")
            check(proc.stdout.startswith(
                "TERRAIN_EXTRACT_PASS maps=3 tiles=4 extracted=3 resumed=0 "
                "header_build=18273 build_override=yes"),
                f"MAIN_OUTPUT {proc.stdout!r}")
            sidecar_path = fx["data"] / "dbc/terrain-coverage.json"
            sidecar_bytes = sidecar_path.read_bytes()
            sidecar = json.loads(sidecar_bytes.decode("utf-8"))
            check(sidecar["schema"] == "loa-terrain-coverage/v1" and
                  sidecar["result"] == "pass" and
                  sidecar["target_build"] == 18414 and
                  sidecar["header_build"] == 18273 and
                  sidecar["build_override"] is True and
                  sidecar["expected_tiles"] == 4 and
                  sidecar["present_tiles"] == 4 and
                  sidecar["maps_expected"] == 3 and
                  sidecar["maps_present"] == 3,
                  f"SIDECAR {sidecar}")
            report = json.loads(
                (fx["work"] / "terrain-audit.json").read_text(encoding="utf-8"))
            check(report["result"] == "pass" and
                  report["summary"]["expected_tiles"] == 4 and
                  report["summary"]["present_tiles"] == 4 and
                  report["summary"]["wmo_only_maps"] == 1 and
                  report["summary"]["required_tiles"][0]["status"] == "pass",
                  f"AUDIT {report}")
            expected_files = {
                "0000_01_01.map", "0001_29_25.map", "0001_29_26.map",
                "0002_02_03.map"}
            present_files = {entry.name for entry in
                             os.scandir(fx["data"] / "maps")}
            check(present_files == expected_files,
                  f"OUTPUT_FILES {sorted(present_files)}")
            calls = read_calls(fx["calls"])
            check([int(e["argv"][e["argv"].index("-m") + 1]) for e in calls] == [0, 1, 2],
                  f"CALL_IDS {calls}")
            for entry in calls:
                argv = entry["argv"]
                check(argv[argv.index("-e") + 1] == "1" and
                      argv[argv.index("-b") + 1] == "18414",
                      f"CALL_ARGS {argv}")
            print("ASSERT_OK: FULL_EXTRACTION_SIDECAR_AND_AUDIT", flush=True)

            fx["calls"].write_text("", encoding="utf-8")
            proc = run_tool(fx, ["--allow-build-override", "--resume"])
            check(proc.returncode == 0 and
                  proc.stdout.startswith(
                      "TERRAIN_EXTRACT_PASS maps=3 tiles=4 extracted=0 resumed=3"),
                  f"RESUME out={proc.stdout!r} err={proc.stderr!r}")
            check(read_calls(fx["calls"]) == [],
                  f"RESUME_CALLED {read_calls(fx['calls'])}")
            check(sidecar_path.read_bytes() == sidecar_bytes,
                  "RESUME_SIDECAR_NONDETERMINISTIC")

            damaged = fx["data"] / "maps/0001_29_25.map"
            damaged.write_bytes(b"BAD!" + damaged.read_bytes()[4:])
            proc = run_tool(fx, ["--allow-build-override", "--resume"])
            check(proc.returncode == 0 and
                  proc.stdout.startswith(
                      "TERRAIN_EXTRACT_PASS maps=3 tiles=4 extracted=1 resumed=2"),
                  f"RESUME_DAMAGED out={proc.stdout!r} err={proc.stderr!r}")
            calls = read_calls(fx["calls"])
            check(len(calls) == 1 and
                  calls[0]["argv"][calls[0]["argv"].index("-m") + 1] == "1",
                  f"RESUME_DAMAGED_CALLS {calls}")
            check(sidecar_path.read_bytes() == sidecar_bytes,
                  "REPAIR_SIDECAR_NONDETERMINISTIC")
            print("ASSERT_OK: RESUME_SKIPS_AND_REPAIRS_DAMAGED_MAP", flush=True)

            fx["calls"].write_text("", encoding="utf-8")
            proc = run_tool(fx, ["--resume"])
            check(proc.returncode == 1 and
                  "TERRAIN_STATE_MISMATCH fields=allow_build_override" in proc.stderr,
                  f"MIXED_OVERRIDE {proc.stderr!r}")
            check(read_calls(fx["calls"]) == [] and sidecar_path.is_file(),
                  "MIXED_OVERRIDE_SIDE_EFFECT")
            print("ASSERT_OK: MIXED_OVERRIDE_RESUME_REFUSED", flush=True)

            fx["calls"].write_text("", encoding="utf-8")
            orphan = fx["data"] / "maps/0001_00_00.map"
            orphan.write_bytes(struct.pack("<4s10I", b"MAPS", 10, 18273,
                                           0, 0, 0, 0, 0, 0, 0, 0))
            proc = run_tool(fx, ["--allow-build-override", "--resume"])
            check(proc.returncode == 1 and
                  "TERRAIN_COVERAGE_FAILED TERRAIN_TILES_ORPHAN" in proc.stderr,
                  f"ORPHAN {proc.stderr!r}")
            check(not sidecar_path.exists(),
                  "ORPHAN_LEFT_STALE_SIDECAR")
            check(read_calls(fx["calls"]) == [], "ORPHAN_EXTRACTED")
            orphan.unlink()
            proc = run_tool(fx, ["--allow-build-override", "--resume"])
            check(proc.returncode == 0 and sidecar_path.read_bytes() == sidecar_bytes,
                  f"ORPHAN_RECOVERY {proc.stdout!r} {proc.stderr!r}")
            print("ASSERT_OK: ORPHAN_REJECTED_AND_SIDECAR_REBUILT", flush=True)

            nostate = root / "nostate"
            shutil.copytree(fx["data"], nostate / "data")
            (nostate / "tools").mkdir(parents=True)
            shutil.copytree(fx["tool_dir"], nostate / "tools", dirs_exist_ok=True)
            (nostate / "mpq").mkdir()
            shutil.copytree(fx["mpq_root"] / "Data", nostate / "mpq/Data")
            shutil.copytree(fx["wdt_root"], nostate / "wdt")
            nostate_fx = dict(fx)
            nostate_fx.update({
                "base": nostate, "tool_dir": nostate / "tools",
                "mpq_root": nostate / "mpq", "wdt_root": nostate / "wdt",
                "data": nostate / "data", "work": nostate / "work",
                "calls": nostate / "calls.jsonl"})
            proc = run_tool(nostate_fx, ["--allow-build-override", "--resume"])
            check(proc.returncode == 1 and
                  "TERRAIN_STATE_MISSING" in proc.stderr,
                  f"STATE_MISSING {proc.stderr!r}")
            print("ASSERT_OK: RESUME_WITHOUT_STATE_REFUSED", flush=True)

            fail = make_fixture(root / "fail")
            proc = run_tool(fail, ["--allow-build-override"],
                            env_extra={"FAKE_FAIL_MAP": "2"})
            check(proc.returncode == 1 and
                  "COMMAND_FAILED stage=map:2 rc=7" in proc.stderr,
                  f"FAIL_MAP out={proc.stdout!r} err={proc.stderr!r}")
            state = json.loads((fail["work"] / "state.json").read_text())
            check("map:1" in state["stages"] and "map:2" not in state["stages"],
                  f"FAIL_STATE {state}")
            present = {entry.name for entry in os.scandir(fail["data"] / "maps")}
            check(present == {"0000_01_01.map", "0001_29_25.map", "0001_29_26.map"},
                  f"FAIL_PUBLISHED {sorted(present)}")
            fail["calls"].write_text("", encoding="utf-8")
            proc = run_tool(fail, ["--allow-build-override", "--resume"])
            check(proc.returncode == 0 and
                  proc.stdout.startswith(
                      "TERRAIN_EXTRACT_PASS maps=3 tiles=4 extracted=1 resumed=2"),
                  f"FAIL_RESUME out={proc.stdout!r} err={proc.stderr!r}")
            calls = read_calls(fail["calls"])
            check(len(calls) == 1 and
                  calls[0]["argv"][calls[0]["argv"].index("-m") + 1] == "2",
                  f"FAIL_RESUME_CALLS {calls}")
            print("ASSERT_OK: FAILED_MAP_NOT_PUBLISHED_AND_RESUMES", flush=True)

            for label, env, needle in (
                    ("drop", {"FAKE_DROP_MAP": "1"},
                     "TILE_SET_MISMATCH map=1 missing=1"),
                    ("extra", {"FAKE_EXTRA_MAP": "1"},
                     "TILE_SET_MISMATCH map=1 missing=0 extra=1"),
                    ("invalid", {"FAKE_BAD_TILE_MAP": "1"},
                     "TILE_INVALID map=1")):
                bad = make_fixture(root / label)
                proc = run_tool(bad, ["--allow-build-override"], env_extra=env)
                check(proc.returncode == 1 and needle in proc.stderr,
                      f"BAD_{label} out={proc.stdout!r} err={proc.stderr!r}")
                published = {entry.name for entry in
                             os.scandir(bad["data"] / "maps")}
                check(published == {"0000_01_01.map"},
                      f"BAD_{label}_PUBLISHED {sorted(published)}")
                state = json.loads((bad["work"] / "state.json").read_text()) \
                    if (bad["work"] / "state.json").is_file() else {"stages": {}}
                check("map:1" not in state["stages"],
                      f"BAD_{label}_MARKED {state}")
            print("ASSERT_OK: TILE_SET_AND_VALIDATION_REFUSALS", flush=True)

            stale = make_fixture(root / "stale")
            proc = run_tool(stale, ["--allow-build-override"])
            check(proc.returncode == 0, f"STALE_SETUP {proc.stderr!r}")
            stale_sidecar = stale["data"] / "dbc/terrain-coverage.json"
            stale_sidecar_bytes = stale_sidecar.read_bytes()
            wdt = stale["wdt_root"] / "World/Maps/TestMap/TestMap.wdt"
            original_wdt = wdt.read_bytes()
            wdt.write_bytes(original_wdt + b"XXXX" + struct.pack("<I", 0))
            stale["calls"].write_text("", encoding="utf-8")
            proc = run_tool(stale, ["--allow-build-override", "--resume"])
            check(proc.returncode == 1 and
                  "TERRAIN_STATE_MISMATCH fields=source_fingerprint" in proc.stderr,
                  f"STALE_SOURCE {proc.stderr!r}")
            check(read_calls(stale["calls"]) == [] and
                  stale_sidecar.read_bytes() == stale_sidecar_bytes,
                  "STALE_SOURCE_SIDE_EFFECT")
            wdt.write_bytes(original_wdt)
            proc = run_tool(stale, ["--allow-build-override", "--resume"])
            check(proc.returncode == 0 and
                  stale_sidecar.read_bytes() == stale_sidecar_bytes,
                  f"STALE_SOURCE_RECOVERY {proc.stdout!r} {proc.stderr!r}")
            print("ASSERT_OK: STALE_SOURCE_RESUME_REFUSED", flush=True)

            symlink = make_fixture(root / "symlink")
            staging = symlink["base"] / "work/staging"
            staging.mkdir(parents=True)
            (staging / "map_0000").symlink_to(symlink["base"] / "elsewhere")
            proc = run_tool(symlink, ["--allow-build-override"])
            check(proc.returncode == 1 and "SYMLINK_DIR staging" in proc.stderr,
                  f"SYMLINK_STAGING {proc.stderr!r}")
            print("ASSERT_OK: SYMLINKED_STAGING_REFUSED", flush=True)

            guard = make_fixture(root / "guard")
            proc = run_tool(guard, ["--work-dir", str(guard["data"] / "nested")])
            check(proc.returncode == 1 and "WORK_DIR_INSIDE_DATA_DIR" in proc.stderr,
                  f"GUARD {proc.stderr!r}")
            proc = run_tool(guard, ["--audit-output", str(guard["base"] / "a.json")])
            check(proc.returncode == 1 and
                  "AUDIT_OUTPUT_REQUIRES_ADT_ROOT" in proc.stderr,
                  f"AUDIT_GUARD {proc.stderr!r}")
            print("ASSERT_OK: INPUT_GUARDS", flush=True)

            inv = make_fixture(root / "inventory")
            inv["calls"].write_text("", encoding="utf-8")
            proc = run_tool(inv, ["--allow-build-override"], inventory=True)
            check(proc.returncode == 0 and
                  proc.stdout.startswith(
                      "TERRAIN_EXTRACT_PASS maps=3 tiles=4 extracted=3 resumed=0 "
                      "header_build=18273 build_override=yes"),
                  f"INVENTORY_MAIN out={proc.stdout!r} err={proc.stderr!r}")
            check((inv["data"] / "dbc/terrain-coverage.json").is_file(),
                  "INVENTORY_SIDECAR_MISSING")
            check(len(read_calls(inv["calls"])) == 3,
                  "INVENTORY_CALL_COUNT")
            inv_calls = inv["calls"]
            inv_calls.write_text("", encoding="utf-8")
            proc = run_tool(inv, ["--allow-build-override", "--resume"],
                            inventory=True)
            check(proc.returncode == 0 and
                  proc.stdout.startswith(
                      "TERRAIN_EXTRACT_PASS maps=3 tiles=4 extracted=0 resumed=3"),
                  f"INVENTORY_RESUME out={proc.stdout!r} err={proc.stderr!r}")
            check(read_calls(inv_calls) == [], "INVENTORY_RESUME_RERAN")
            original_inv = inv["inventory"].read_bytes()
            inv["inventory"].write_text(json.dumps(
                {"schema": "loa-terrain-expected/v1",
                 "tiles": ["maps/0000_01_01.map", "maps/0001_29_25.map"]},
                sort_keys=True), encoding="utf-8")
            proc = run_tool(inv, ["--allow-build-override", "--resume"],
                            inventory=True)
            check(proc.returncode == 1 and
                  "TERRAIN_STATE_MISMATCH fields=source_fingerprint" in proc.stderr,
                  f"INVENTORY_STALE {proc.stderr!r}")
            check(read_calls(inv_calls) == [], "INVENTORY_STALE_RERAN")
            inv["inventory"].write_bytes(original_inv)
            # Prove inventory mode does not depend on raw WDT/Map.dbc inputs.
            shutil.rmtree(inv["wdt_root"])
            inv["map_dbc"].unlink()
            proc = run_tool(inv, ["--allow-build-override", "--resume"],
                            inventory=True)
            check(proc.returncode == 0,
                  f"INVENTORY_WITHOUT_WDT {proc.stderr!r}")
            proc = run_tool(inv, [
                "--audit-output", str(inv["base"] / "a.json"),
                "--adt-root", str(inv["adt_root"])], inventory=True)
            check(proc.returncode == 1 and
                  "AUDIT_REQUIRES_MAP_DBC_AND_WDT_ROOT" in proc.stderr,
                  f"INVENTORY_AUDIT_GUARD {proc.stderr!r}")
            print("ASSERT_OK: INVENTORY_MODE_AND_GUARDS", flush=True)

            inv_conflict = make_fixture(root / "inventory-conflict")
            proc = run_tool(inv_conflict, [
                "--map-dbc", str(inv_conflict["map_dbc"]),
                "--wdt-root", str(inv_conflict["wdt_root"])],
                inventory=True)
            check(proc.returncode == 1 and
                  "INVENTORY_CONFLICTS_WITH_WDT_SOURCE" in proc.stderr,
                  f"INVENTORY_CONFLICT {proc.stderr!r}")
            bad_inv = make_fixture(root / "inventory-bad")
            bad_inv["inventory"].write_text(json.dumps(
                {"schema": "loa-terrain-expected/v1",
                 "tiles": ["maps/../evil.map"]}), encoding="utf-8")
            proc = run_tool(bad_inv, ["--allow-build-override"], inventory=True)
            check(proc.returncode == 1 and
                  "TERRAIN_INVENTORY_FAILED" in proc.stderr,
                  f"INVENTORY_BAD {proc.stderr!r}")
            link_inv = make_fixture(root / "inventory-link")
            target = link_inv["base"] / "linked.json"
            target.write_bytes(link_inv["inventory"].read_bytes())
            link_inv["inventory"].unlink()
            link_inv["inventory"].symlink_to(target)
            proc = run_tool(link_inv, ["--allow-build-override"], inventory=True)
            check(proc.returncode == 1 and "UNSAFE_INVENTORY" in proc.stderr,
                  f"INVENTORY_LINK {proc.stderr!r}")
            print("ASSERT_OK: INVENTORY_SOURCE_REFUSALS", flush=True)

        print("EXTRACT_TERRAIN_CHECK_PASS host_only=yes", flush=True)
        return 0
    except CheckFailure as exc:
        print(f"EXTRACT_TERRAIN_CHECK_FAIL {exc}", file=sys.stderr, flush=True)
        return 1
    except Exception as exc:
        print(f"EXTRACT_TERRAIN_CHECK_ERROR {type(exc).__name__}: {exc}",
              file=sys.stderr, flush=True)
        return 1


if __name__ == "__main__":
    sys.exit(main())
