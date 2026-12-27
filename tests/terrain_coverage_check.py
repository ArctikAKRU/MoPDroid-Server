#!/usr/bin/env python3
"""Host-side checks for terrain coverage inventory and sidecar validation."""
import argparse
import importlib.util
import json
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TOOL = REPO / "tools/terrain_coverage_check.py"
MANIFEST_TOOL = REPO / "tools/game_data_manifest.py"


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def emit(text):
    print(text, flush=True)


def load_module(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def map_bytes(build=18414, magic=b"MAPS", version=10):
    return struct.pack("<4s10I", magic, version, build, 0, 0, 0, 0, 0, 0, 0, 0)


def make_dbc_header(records, strings):
    record_size = 8
    return (b"WDBC" + struct.pack("<4I", len(records), 2, record_size, len(strings))
            + b"".join(struct.pack("<II", map_id, offset) for map_id, offset in records)
            + strings)


def make_wdt(active):
    main = bytearray(64 * 64 * 8)
    for x, y in active:
        struct.pack_into("<I", main, (y * 64 + x) * 8, 1)
    return (b"MVER" + struct.pack("<I", 4) + struct.pack("<I", 18)
            + b"MAIN" + struct.pack("<I", len(main)) + bytes(main))


def run_tool(args, expected_rc=0):
    proc = subprocess.run([sys.executable, str(TOOL)] + list(args),
                          capture_output=True, text=True, timeout=60)
    check(proc.returncode == expected_rc,
          f"RC expected={expected_rc} got={proc.returncode} stdout={proc.stdout!r} stderr={proc.stderr!r}")
    return proc


def make_root(base, tiles, builds=None):
    root = base / "data"
    for name in ("dbc", "maps", "vmaps", "mmaps", "cameras"):
        (root / name).mkdir(parents=True, exist_ok=True)
    (root / "dbc/sample.dbc").write_bytes(
        struct.pack("<4sIIII", b"WDBC", 0, 1, 4, 0))
    (root / "vmaps/0001_01_01.vmtile").write_bytes(b"vmap")
    (root / "mmaps/0001_01_01.mmtile").write_bytes(b"mmap")
    (root / "cameras/0001.cam").write_bytes(b"camera")
    builds = builds or {}
    for tile in tiles:
        (root / tile).write_bytes(map_bytes(builds.get(tile, 18414)))
    return root


def inventory(path, tiles):
    path.write_text(json.dumps({"schema": "loa-terrain-expected/v1",
                                "tiles": sorted(tiles)}, indent=2) + "\n",
                    encoding="utf-8")
    return path


def make_manifest(root, manifest_module, manifest_path):
    manifest = manifest_module.create_manifest(
        root, 18414, "enUS", {"source": "synthetic-terrain-fixture"})
    manifest_path.write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n",
                             encoding="utf-8")
    return manifest


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--report")
    args = parser.parse_args()
    tool = load_module(TOOL, "terrain_coverage_check")
    manifest_module = load_module(MANIFEST_TOOL, "game_data_manifest")
    with tempfile.TemporaryDirectory(prefix="terrain-coverage-") as tmp_name:
        tmp = Path(tmp_name)
        tile = "maps/0001_01_01.map"
        root = make_root(tmp, [tile])
        inv = inventory(tmp / "inventory.json", [tile])
        sidecar = root / "dbc/terrain-coverage.json"
        proc = run_tool(["--root", str(root), "--inventory", str(inv),
                         "--output", str(sidecar)])
        check("TERRAIN_COVERAGE_PASS expected=1 present=1 header_build=18414" in proc.stdout,
              f"PASS_OUTPUT {proc.stdout!r}")
        check(sidecar.is_file(), "SIDECAR_MISSING")
        first = sidecar.read_bytes()
        run_tool(["--root", str(root), "--inventory", str(inv),
                  "--output", str(sidecar)])
        check(sidecar.read_bytes() == first, "SIDECAR_NONDETERMINISTIC")
        emit("terrain_sidecar_deterministic=ok")

        manifest = make_manifest(root, manifest_module, tmp / "manifest.json")
        check(any(entry["path"] == "dbc/terrain-coverage.json"
                  for entry in manifest["files"]), "SIDECAR_NOT_LISTED")
        check(manifest["coverage"]["maps"] == 1, "MAP_COVERAGE_COUNT")
        verify = subprocess.run([
            sys.executable, str(MANIFEST_TOOL), "verify",
            "--manifest", str(tmp / "manifest.json"), "--root", str(root),
            "--require-terrain-coverage"], capture_output=True, text=True, timeout=60)
        check(verify.returncode == 0 and "DATA_MANIFEST_VERIFY_PASS" in verify.stdout,
              f"STRICT_VERIFY_FAILED {verify.stderr!r}")
        target = tmp / "staged"
        state = tmp / "stage-state.jsonl"
        stage = subprocess.run([
            sys.executable, str(MANIFEST_TOOL), "stage",
            "--manifest", str(tmp / "manifest.json"),
            "--source", str(root), "--target", str(target),
            "--state", str(state), "--require-terrain-coverage"],
            capture_output=True, text=True, timeout=120)
        check(stage.returncode == 0 and (target / ".loa-game-data-staged.json").is_file(),
              f"STRICT_STAGE_FAILED {stage.stderr!r}")
        emit("strict_manifest_verify_and_stage=ok")

        tampered = json.loads(sidecar.read_text(encoding="utf-8"))
        tampered["expected_tiles"] = 2
        sidecar.write_text(json.dumps(tampered, indent=2, sort_keys=True) + "\n",
                           encoding="utf-8")
        tampered_manifest = make_manifest(root, manifest_module, tmp / "manifest-tampered.json")
        try:
            manifest_module.verify_data(tampered_manifest, root,
                                        require_marker=False, allow_marker=False,
                                        check_extra=True, require_terrain_coverage=True)
            raise CheckFailure("TAMPER_ACCEPTED")
        except manifest_module.ManifestError as exc:
            check("TERRAIN_SIDECAR_MISMATCH" in str(exc), f"TAMPER_CODE {exc}")
        sidecar.unlink()
        legacy_manifest = manifest_module.create_manifest(
            root, 18414, "enUS", {"source": "synthetic-terrain-fixture"})
        manifest_module.verify_data(
            legacy_manifest, root, require_marker=False, allow_marker=False,
            check_extra=True, require_terrain_coverage=False)
        try:
            manifest_module.verify_data(
                legacy_manifest, root, require_marker=False, allow_marker=False,
                check_extra=True, require_terrain_coverage=True)
            raise CheckFailure("MISSING_STRICT_ACCEPTED")
        except manifest_module.ManifestError as exc:
            check("TERRAIN_SOURCE_MISSING" in str(exc), f"MISSING_CODE {exc}")
        emit("sidecar_tamper_and_missing_rejected=ok")

        missing_root = make_root(tmp / "missing", [])
        bad_sidecar = tmp / "bad-sidecar.json"
        proc = run_tool(["--root", str(missing_root), "--inventory", str(inv),
                         "--output", str(bad_sidecar)], expected_rc=1)
        check("TERRAIN_TILES_MISSING" in proc.stderr and not bad_sidecar.exists(),
              f"MISSING_CASE {proc.stderr!r}")
        (missing_root / "maps/0001_01_01.map").write_bytes(map_bytes())
        (missing_root / "maps/0001_01_02.map").write_bytes(map_bytes())
        proc = run_tool(["--root", str(missing_root), "--inventory", str(inv),
                         "--output", str(bad_sidecar)], expected_rc=1)
        check("TERRAIN_TILES_ORPHAN" in proc.stderr, f"ORPHAN_CASE {proc.stderr!r}")
        (missing_root / "maps/0001_01_02.map").unlink()
        (missing_root / "maps/bad.map").write_bytes(map_bytes())
        proc = run_tool(["--root", str(missing_root), "--inventory", str(inv),
                         "--output", str(bad_sidecar)], expected_rc=1)
        check("TERRAIN_NAME_INVALID" in proc.stderr, f"NAME_CASE {proc.stderr!r}")
        (missing_root / "maps/bad.map").unlink()
        (missing_root / "maps/0001_01_01.map").write_bytes(map_bytes(magic=b"NOPE"))
        proc = run_tool(["--root", str(missing_root), "--inventory", str(inv),
                         "--output", str(bad_sidecar)], expected_rc=1)
        check("TERRAIN_HEADER_INVALID" in proc.stderr, f"HEADER_CASE {proc.stderr!r}")
        (missing_root / "maps/0001_01_01.map").write_bytes(map_bytes(build=18273))
        proc = run_tool(["--root", str(missing_root), "--inventory", str(inv),
                         "--output", str(bad_sidecar)], expected_rc=1)
        check("TERRAIN_BUILD_MISMATCH" in proc.stderr, f"MISMATCH_CASE {proc.stderr!r}")
        run_tool(["--root", str(missing_root), "--inventory", str(inv),
                  "--output", str(bad_sidecar), "--allow-build-override"])
        override = json.loads(bad_sidecar.read_text(encoding="utf-8"))
        check(override["build_override"] is True and override["header_build"] == 18273,
              "OVERRIDE_SIDECAR")
        (missing_root / "maps/0001_01_02.map").write_bytes(map_bytes(build=18414))
        inv_two = inventory(tmp / "inventory-two.json", [tile, "maps/0001_01_02.map"])
        proc = run_tool(["--root", str(missing_root), "--inventory", str(inv_two),
                         "--output", str(tmp / "mixed.json")], expected_rc=1)
        check("TERRAIN_BUILD_INCONSISTENT" in proc.stderr, f"MIXED_CASE {proc.stderr!r}")
        check(not (tmp / "mixed.json").exists(), "FAILURE_WROTE_SIDECAR")
        emit("terrain_failure_cases=ok")

        wdt_base = tmp / "wdt"
        map_root = wdt_base / "raw/TestMap"
        map_root.mkdir(parents=True)
        strings = b"TestMap\0"
        map_dbc = wdt_base / "Map.dbc"
        map_dbc.write_bytes(make_dbc_header([(1, 0)], strings))
        (map_root / "TestMap.wdt").write_bytes(make_wdt([(1, 1)]))
        wdt_data = make_root(wdt_base / "wdt-data", [tile])
        wdt_sidecar = wdt_data / "dbc/terrain-coverage.json"
        proc = run_tool(["--root", str(wdt_data), "--map-dbc", str(map_dbc),
                         "--wdt-root", str(wdt_base / "raw"), "--output", str(wdt_sidecar)])
        check("TERRAIN_COVERAGE_PASS expected=1 present=1" in proc.stdout,
              f"WDT_PASS {proc.stdout!r} {proc.stderr!r}")
        (map_root / "TestMap.wdt").unlink()
        proc = run_tool(["--root", str(wdt_data), "--map-dbc", str(map_dbc),
                         "--wdt-root", str(wdt_base / "raw"),
                         "--output", str(wdt_base / "missing.json")], expected_rc=1)
        check("TERRAIN_SOURCE_MISSING" in proc.stderr, f"WDT_MISSING {proc.stderr!r}")
        (map_root / "TestMap.wdt").write_bytes(b"BAD")
        proc = run_tool(["--root", str(wdt_data), "--map-dbc", str(map_dbc),
                         "--wdt-root", str(wdt_base / "raw"),
                         "--output", str(wdt_base / "fail.json")], expected_rc=1)
        check("TERRAIN_SOURCE_INVALID" in proc.stderr, f"WDT_INVALID {proc.stderr!r}")
        emit("raw_wdt_inventory=ok")

        zero_base = tmp / "zero"
        (zero_base / "raw/ZeroMap").mkdir(parents=True)
        (zero_base / "raw/ZeroMap/ZeroMap.wdt").write_bytes(make_wdt([(2, 3)]))
        zero_dbc = zero_base / "Map.dbc"
        zero_dbc.write_bytes(make_dbc_header([(0, 0)], b"ZeroMap\0"))
        zero_data = make_root(zero_base / "data", ["maps/0000_03_02.map"])
        proc = run_tool(["--root", str(zero_data), "--map-dbc", str(zero_dbc),
                         "--wdt-root", str(zero_base / "raw"),
                         "--output", str(zero_base / "zero.json")])
        check("TERRAIN_COVERAGE_PASS expected=1 present=1" in proc.stdout,
              f"ZERO_MAP {proc.stdout!r} {proc.stderr!r}")
        dup_dbc = zero_base / "dup.dbc"
        dup_dbc.write_bytes(make_dbc_header([(1, 0), (1, 4)], b"Foo\0Bar\0"))
        proc = run_tool(["--root", str(zero_data), "--map-dbc", str(dup_dbc),
                         "--wdt-root", str(zero_base / "raw"),
                         "--output", str(zero_base / "dup.json")], expected_rc=1)
        check("map-dbc-id 1" in proc.stderr, f"DUP_ID {proc.stderr!r}")
        case_dbc = zero_base / "case.dbc"
        case_dbc.write_bytes(make_dbc_header([(1, 0), (2, 8)],
                                             b"TestMap\0testmap\0"))
        proc = run_tool(["--root", str(zero_data), "--map-dbc", str(case_dbc),
                         "--wdt-root", str(zero_base / "raw"),
                         "--output", str(zero_base / "case.json")], expected_rc=1)
        check("map-dbc-name-dup" in proc.stderr, f"CASE_DUP {proc.stderr!r}")
        size_dbc = zero_base / "size.dbc"
        size_dbc.write_bytes(
            b"WDBC" + struct.pack("<4I", 1, 2, 12, 8)
            + struct.pack("<II", 1, 0) + b"\0" * 4 + b"ZeroMap\0")
        proc = run_tool(["--root", str(zero_data), "--map-dbc", str(size_dbc),
                         "--wdt-root", str(zero_base / "raw"),
                         "--output", str(zero_base / "size.json")], expected_rc=1)
        check("map-dbc-record-size" in proc.stderr, f"RECORD_SIZE {proc.stderr!r}")
        alias_data = make_root(tmp / "alias", [])
        (alias_data / "maps/00001_01_01.map").write_bytes(map_bytes())
        proc = run_tool(["--root", str(alias_data), "--inventory", str(inv),
                         "--output", str(tmp / "alias.json")], expected_rc=1)
        check("TERRAIN_NAME_INVALID" in proc.stderr, f"ALIAS {proc.stderr!r}")
        space_root = zero_base / "space"
        (space_root / "raw/Space Map").mkdir(parents=True)
        (space_root / "raw/Space Map/Space Map.wdt").write_bytes(make_wdt([(4, 5)]))
        space_dbc = space_root / "Map.dbc"
        space_dbc.write_bytes(make_dbc_header([(7, 0)], b"Space Map\0"))
        space_data = make_root(space_root / "data", ["maps/0007_05_04.map"])
        proc = run_tool(["--root", str(space_data), "--map-dbc", str(space_dbc),
                         "--wdt-root", str(space_root / "raw"),
                         "--output", str(space_root / "space.json")])
        check("TERRAIN_COVERAGE_PASS expected=1 present=1" in proc.stdout,
              f"SPACE_NAME {proc.stdout!r} {proc.stderr!r}")
        lead_dbc = space_root / "lead.dbc"
        lead_dbc.write_bytes(make_dbc_header([(7, 0)], b" Space Map\0"))
        proc = run_tool(["--root", str(space_data), "--map-dbc", str(lead_dbc),
                         "--wdt-root", str(space_root / "raw"),
                         "--output", str(space_root / "lead.json")], expected_rc=1)
        check("map-dbc-name 7" in proc.stderr, f"LEAD_SPACE {proc.stderr!r}")
        emit("map_dbc_and_name_strictness=ok")

    emit("TERRAIN_COVERAGE_CHECK_PASS")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except CheckFailure as exc:
        print(f"TERRAIN_COVERAGE_CHECK_FAIL: {exc}", file=sys.stderr)
        sys.exit(1)
