#!/usr/bin/env python3
"""Host-side checks for deterministic WDT/ADT/extracted terrain audit."""
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TOOL = REPO / "tools/terrain_audit.py"
COVERAGE_TOOL = REPO / "tools/terrain_coverage_check.py"


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def emit(text):
    print(text, flush=True)


def make_dbc(records):
    strings = b""
    offsets = []
    for _map_id, name in records:
        offsets.append(len(strings))
        strings += name.encode("ascii") + b"\0"
    record_size = 8
    body = b"".join(struct.pack("<II", map_id, offset)
                    for (map_id, _), offset in zip(records, offsets))
    return (b"WDBC" + struct.pack("<4I", len(records), 2, record_size, len(strings))
            + body + strings)


def make_wdt(active, version=18, reversed_magic=True, wmo=None):
    return wdt_chunks(active, version=version, reversed_magic=reversed_magic, wmo=wmo)


def wdt_chunks(active, version=18, reversed_magic=True, wmo=None, duplicate=None,
               include_main=True):
    main = bytearray(64 * 64 * 8)
    for x, y in active:
        struct.pack_into("<I", main, (y * 64 + x) * 8, 1)
    mver, mainc, mwmo = ((b"REVM", b"NIAM", b"OMWM") if reversed_magic
                         else (b"MVER", b"MAIN", b"MWMO"))
    data = mver + struct.pack("<I", 4) + struct.pack("<I", version)
    if wmo is not None:
        data += mwmo + struct.pack("<I", len(wmo)) + wmo
    if include_main:
        main_chunk = mainc + struct.pack("<I", len(main)) + bytes(main)
        data += main_chunk
        if duplicate == "main":
            data += main_chunk
    if duplicate == "version":
        data += mver + struct.pack("<I", 4) + struct.pack("<I", version)
    return data


def make_adt(version=18, reversed_magic=True):
    mver, mhdr = ((b"REVM", b"RDHM") if reversed_magic else (b"MVER", b"MHDR"))
    return (mver + struct.pack("<I", 4) + struct.pack("<I", version)
            + mhdr + struct.pack("<I", 64) + b"\0" * 64)


def map_bytes(build=18414, magic=b"MAPS"):
    return (magic + struct.pack("<4I", 10, build, 0, 0)
            + struct.pack("<6I", 0, 0, 0, 0, 0, 0)
            + struct.pack("<I", 0))


def make_fixture(base):
    base = Path(base)
    wdt_root = base / "wdt"
    adt_root = base / "adt"
    data_root = base / "data"
    maps = data_root / "maps"
    maps.mkdir(parents=True)
    (base / "Map.dbc").write_bytes(make_dbc([
        (1, "TestMap"), (34, "WmoMap"), (860, "NewRaceStartZone")]))
    maps_def = {
        1: ("TestMap", [(25, 29)], None),
        34: ("WmoMap", [], b"wmo\0"),
        860: ("NewRaceStartZone", [(25, 29)], None),
    }
    for map_id, (name, active, wmo) in maps_def.items():
        wdt_dir = wdt_root / "World" / "Maps" / name
        wdt_dir.mkdir(parents=True)
        (wdt_dir / f"{name}.wdt").write_bytes(make_wdt(active, wmo=wmo))
        adt_dir = adt_root / name
        adt_dir.mkdir(parents=True)
        for x, y in active:
            (adt_dir / f"{name}_{x:02d}_{y:02d}.adt").write_bytes(make_adt())
            (maps / f"{map_id:04d}_{y:02d}_{x:02d}.map").write_bytes(map_bytes())
    return base, wdt_root, adt_root, data_root


def run_audit(root, args=(), expected_rc=0):
    out = Path(root) / "report.json"
    cmd = [sys.executable, str(TOOL),
           "--map-dbc", str(Path(root) / "Map.dbc"),
           "--wdt-root", str(Path(root) / "wdt"),
           "--adt-root", str(Path(root) / "adt"),
           "--maps-root", str(Path(root) / "data"),
           "--output", str(out),
           *args]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    check(proc.returncode == expected_rc,
          f"RC expected={expected_rc} got={proc.returncode} out={proc.stdout!r} err={proc.stderr!r}")
    report = json.loads(out.read_text(encoding="utf-8")) if out.is_file() else None
    return proc, report


def kinds(report, category):
    return [entry.get("kind") for entry in report["issues"][category]]


def main():
    with tempfile.TemporaryDirectory(prefix="terrain-audit-") as tmp:
        root, _, _, _ = make_fixture(tmp + "/base")
        proc, report = run_audit(root, ["--required-tile", "860:25:29"])
        check(proc.stdout.startswith("TERRAIN_AUDIT_PASS"), f"PASS_OUTPUT {proc.stdout!r}")
        check(report["schema"] == "loa-terrain-audit/v1" and report["result"] == "pass",
              "REPORT_SCHEMA")
        check(report["summary"]["map_dbc_records"] == 3, "MAP_COUNT")
        check(report["summary"]["wdt_present"] == 3 and report["summary"]["wdt_missing"] == 0,
              "WDT_COUNT")
        check(report["summary"]["active_maps"] == 2 and report["summary"]["wmo_only_maps"] == 1,
              "MAP_CLASSIFICATION")
        check(report["summary"]["expected_tiles"] == 2 and
              report["summary"]["present_tiles"] == 2, "TILE_COUNT")
        check(report["summary"]["adt_present_tiles"] == 2, "ADT_COUNT")
        check(report["summary"]["builds"] == {"18414": 2}, "BUILD_COUNT")
        check(report["summary"]["issues"] == {"missing": 0, "unexpected": 0, "invalid": 0,
                                              "unreadable": 0, "excluded": 1}, "ISSUE_COUNT")
        check(report["issues"]["excluded"][0]["kind"] == "global_wmo_only", "WMO_EXCLUSION")
        required = report["summary"]["required_tiles"][0]
        check(required["tile"] == "860:25:29" and required["output"] == "maps/0860_29_25.map"
              and required["status"] == "pass" and required["wdt_active"],
              f"REQUIRED_TILE {required!r}")
        first = (Path(root) / "report.json").read_bytes()
        run_audit(root, ["--required-tile", "860:25:29"])
        check((Path(root) / "report.json").read_bytes() == first, "NONDETERMINISTIC")
        emit("complete_and_map860_axes=ok")

        swapped = Path(root) / "data/maps/0860_25_29.map"
        swapped.write_bytes(map_bytes())
        proc, report = run_audit(root, expected_rc=1)
        check(any(entry["kind"] == "orphan_map" and entry["output"] == "maps/0860_25_29.map"
                  for entry in report["issues"]["unexpected"]), "SWAPPED_UNEXPECTED")
        swapped.unlink()
        emit("swapped_axes=ok")

        expected_map = Path(root) / "data/maps/0860_29_25.map"
        saved = expected_map.read_bytes()
        expected_map.unlink()
        proc, report = run_audit(root, ["--required-tile", "860:25:29"], expected_rc=1)
        check("missing_map" in kinds(report, "missing") and
              "required_tile" in kinds(report, "missing"), "MISSING_MAP")
        expected_map.write_bytes(saved)
        emit("missing_map=ok")

        adt_path = Path(root) / "adt/NewRaceStartZone/NewRaceStartZone_25_29.adt"
        saved_adt = adt_path.read_bytes()
        adt_path.unlink()
        proc, report = run_audit(root, expected_rc=1)
        check("missing_adt" in kinds(report, "missing"), "MISSING_ADT")
        adt_path.write_bytes(make_adt(version=17))
        proc, report = run_audit(root, expected_rc=1)
        check("adt_version" in kinds(report, "invalid"), "BAD_ADT_VERSION")
        adt_path.write_bytes(saved_adt)
        emit("adt_missing_and_invalid=ok")

        expected_map.write_bytes(map_bytes(magic=b"BAD!"))
        proc, report = run_audit(root, expected_rc=1)
        check("invalid_map" in kinds(report, "invalid"), "BAD_MAP_HEADER")
        expected_map.write_bytes(saved)
        emit("invalid_map_header=ok")

        wdt_path = Path(root) / "wdt/World/Maps/NewRaceStartZone/NewRaceStartZone.wdt"
        saved_wdt = wdt_path.read_bytes()
        wdt_path.write_bytes(make_wdt([(25, 29)], version=17))
        proc, report = run_audit(root, expected_rc=1)
        check("wdt_version" in kinds(report, "invalid"), "BAD_WDT_VERSION")
        wdt_path.write_bytes(make_wdt([(25, 29)], reversed_magic=False))
        proc, report = run_audit(root, ["--required-tile", "860:25:29"])
        check(proc.returncode == 0, "PLAIN_MAGIC_ACCEPTED")
        wdt_path.write_bytes(wdt_chunks([(25, 29)], duplicate="main"))
        proc, report = run_audit(root, expected_rc=1)
        check("wdt_duplicate_chunk" in kinds(report, "invalid"), "DUPLICATE_MAIN")
        wdt_path.write_bytes(wdt_chunks([(25, 29)], duplicate="version"))
        proc, report = run_audit(root, expected_rc=1)
        check("wdt_duplicate_chunk" in kinds(report, "invalid"), "DUPLICATE_VERSION")
        wdt_path.write_bytes(wdt_chunks([(25, 29)], include_main=False))
        proc, report = run_audit(root, expected_rc=1)
        check("wdt_no_main" in kinds(report, "invalid"), "MISSING_MAIN")
        wdt_path.write_bytes(saved_wdt)
        emit("wdt_version_and_magic=ok")

        expected_map.write_bytes(map_bytes(build=18273))
        proc, report = run_audit(root, expected_rc=1)
        check("map_build_mismatch" in kinds(report, "invalid"), "BUILD_MISMATCH")
        expected_map.write_bytes(map_bytes())
        Path(root / "data/maps/0001_29_25.map").write_bytes(map_bytes(build=18273))
        proc, report = run_audit(root, ["--allow-build-override"], expected_rc=1)
        check("build_inconsistent" in kinds(report, "invalid"), "BUILD_INCONSISTENT")
        Path(root / "data/maps/0001_29_25.map").write_bytes(map_bytes(build=18273))
        expected_map.write_bytes(map_bytes(build=18273))
        proc, report = run_audit(root, ["--allow-build-override"])
        check(proc.returncode == 0 and report["summary"]["build_override"], "BUILD_OVERRIDE")
        expected_map.write_bytes(saved)
        Path(root / "data/maps/0001_29_25.map").write_bytes(saved)
        emit("build_policy=ok")

        if os.geteuid() != 0:
            expected_map.chmod(0)
            proc, report = run_audit(root, expected_rc=1)
            check("read_failed" in kinds(report, "unreadable"), "UNREADABLE_MAP")
            expected_map.chmod(0o600)
            adt_path.unlink()
            adt_path.symlink_to(Path(root) / "missing.adt")
            proc, report = run_audit(root, expected_rc=1)
            check("symlink" in kinds(report, "invalid"), "SYMLINK_ADT")
            adt_path.unlink()
            adt_path.write_bytes(saved_adt)
            emit("unreadable_and_symlink=ok")

        (Path(root) / "Map.dbc").write_bytes(make_dbc([
            (1, "TestMap"), (34, "WmoMap"), (860, "NewRaceStartZone"),
            (999, "UnusedMap")]))
        proc, report = run_audit(root, expected_rc=1)
        check("missing_wdt" in kinds(report, "missing"), "MISSING_WDT_UNRESOLVED")
        excl = Path(root) / "exclusions.json"
        excl.write_text(json.dumps({
            "schema": "loa-terrain-exclusions/v1",
            "exclusions": [{"map_id": 999, "kind": "unused_map",
                            "reason": "unused map record",
                            "evidence": "Map.dbc record without source data"}]}),
            encoding="utf-8")
        proc, report = run_audit(root, ["--exclusions", str(excl)])
        check(proc.returncode == 0 and
              "missing_wdt" in kinds(report, "excluded"), "UNUSED_MAP_EXCLUDED")
        excl.write_text(json.dumps({
            "schema": "loa-terrain-exclusions/v1",
            "exclusions": [{"map_id": 999, "kind": "unused_map",
                            "reason": "unused map record", "evidence": ""}]}),
            encoding="utf-8")
        proc, report = run_audit(root, ["--exclusions", str(excl)], expected_rc=1)
        check("TERRAIN_AUDIT_FAIL" in proc.stderr, "EMPTY_EVIDENCE_REJECTED")
        excl.write_text(json.dumps({
            "schema": "loa-terrain-exclusions/v1",
            "exclusions": [{"map_id": 1, "x": 10, "y": 10, "kind": "unused_tile",
                            "reason": "not active", "evidence": "fixture"}]}),
            encoding="utf-8")
        proc, report = run_audit(root, ["--exclusions", str(excl)], expected_rc=1)
        check("unmatched_exclusion_tile" in kinds(report, "invalid"), "INACTIVE_TILE_EXCLUSION")
        emit("unresolved_and_exclusions=ok")

        excl.write_text(json.dumps({
            "schema": "loa-terrain-exclusions/v1",
            "exclusions": [{"map_id": 1, "kind": "unused_map",
                            "reason": "active", "evidence": "fixture"}]}),
            encoding="utf-8")
        proc, report = run_audit(root, ["--exclusions", str(excl)], expected_rc=1)
        check("unmatched_exclusion_map" in kinds(report, "invalid"), "ACTIVE_MAP_EXCLUSION")
        excl.write_text(json.dumps({
            "schema": "loa-terrain-exclusions/v1",
            "exclusions": [{"map_id": 1, "x": 25, "y": 29, "kind": "unused_tile",
                            "reason": "present", "evidence": "fixture"}]}),
            encoding="utf-8")
        proc, report = run_audit(root, ["--exclusions", str(excl)], expected_rc=1)
        check("stale_exclusion_tile" in kinds(report, "invalid"), "STALE_TILE_EXCLUSION")
        excl.write_text('{"schema":"loa-terrain-exclusions/v1","exclusions":[{"map_id":true,"kind":"unused_map","reason":"r","evidence":"e"}]}', encoding="utf-8")
        proc, report = run_audit(root, ["--exclusions", str(excl)], expected_rc=1)
        check("TERRAIN_AUDIT_FAIL" in proc.stderr, "BOOL_MAP_ID_REJECTED")
        excl.write_text('{"schema":"loa-terrain-exclusions/v1","exclusions":[{"map_id":1,"kind":"unused_map","reason":"r","reason":"x","evidence":"e"}]}', encoding="utf-8")
        proc, report = run_audit(root, ["--exclusions", str(excl)], expected_rc=1)
        check("TERRAIN_AUDIT_FAIL" in proc.stderr, "DUPLICATE_JSON_KEY_REJECTED")
        excl.unlink()
        emit("exclusion_strictness=ok")

        wmo_wdt = Path(root) / "wdt/World/Maps/WmoMap/WmoMap.wdt"
        saved_wmo = wmo_wdt.read_bytes()
        wmo_wdt.write_bytes(wdt_chunks([], wmo=b"\0\0\0"))
        proc, report = run_audit(root, expected_rc=1)
        check("empty_wdt_no_wmo" in kinds(report, "unexpected"), "NULL_WMO_NOT_EXCLUDED")
        wmo_wdt.write_bytes(saved_wmo)
        emit("all_null_wmo_rejected=ok")

        dup_wdt = Path(root) / "wdt/TestMap"
        dup_wdt.mkdir()
        (dup_wdt / "TestMap.wdt").write_bytes(
            (Path(root) / "wdt/World/Maps/TestMap/TestMap.wdt").read_bytes())
        proc, report = run_audit(root, expected_rc=1)
        check("duplicate_source" in kinds(report, "invalid"), "DUPLICATE_WDT_LAYOUT")
        shutil.rmtree(dup_wdt)
        real_dir = Path(root) / "wdt/World/Maps/TestMap"
        moved = Path(root) / "moved-testmap"
        real_dir.rename(moved)
        real_dir.symlink_to(moved)
        proc, report = run_audit(root, expected_rc=1)
        check("symlink_component" in kinds(report, "invalid"), "SYMLINK_COMPONENT")
        real_dir.unlink()
        moved.rename(real_dir)
        emit("duplicate_and_symlink_layout=ok")

        (Path(root) / "Map.dbc").write_bytes(make_dbc([
            (1, "TestMap"), (34, "WmoMap"), (860, "NewRaceStartZone")]))
        proc, report = run_audit(root, ["--required-tile", "0860:025:029"])
        check(proc.returncode == 0, "REQUIRED_LEADING_ZEROS")
        proc, report = run_audit(root, ["--required-tile", "860:64:0"], expected_rc=1)
        check("TERRAIN_AUDIT_REQUIRED_INVALID" in proc.stderr, "REQUIRED_RANGE")
        emit("required_tile_validation=ok")

        coverage_root = Path(root) / "coverage"
        (coverage_root / "maps").mkdir(parents=True)
        for tile in ("0001_29_25.map", "0860_29_25.map"):
            (coverage_root / "maps" / tile).write_bytes(map_bytes())
        coverage_out = Path(root) / "terrain-coverage.json"
        cov = subprocess.run([
            sys.executable, str(COVERAGE_TOOL),
            "--root", str(coverage_root),
            "--map-dbc", str(Path(root) / "Map.dbc"),
            "--wdt-root", str(Path(root) / "wdt"),
            "--output", str(coverage_out)],
            capture_output=True, text=True, timeout=60)
        check(cov.returncode == 0 and
              "TERRAIN_COVERAGE_PASS expected=2 present=2 header_build=18414" in cov.stdout,
              f"REVERSED_WDT_COVERAGE {cov.returncode} {cov.stdout!r} {cov.stderr!r}")
        (coverage_root / "maps/0860_29_25.map").unlink()
        cov = subprocess.run([
            sys.executable, str(COVERAGE_TOOL),
            "--root", str(coverage_root),
            "--map-dbc", str(Path(root) / "Map.dbc"),
            "--wdt-root", str(Path(root) / "wdt"),
            "--output", str(coverage_out)],
            capture_output=True, text=True, timeout=60)
        check(cov.returncode == 1 and "TERRAIN_TILES_MISSING" in cov.stderr and
              "map=0860 expected=1 present=0 missing=1 whole-map" in cov.stderr,
              f"COVERAGE_MISSING_SUMMARY {cov.returncode} {cov.stdout!r} {cov.stderr!r}")
        (coverage_root / "maps/0860_29_25.map").write_bytes(map_bytes())
        cov_wdt = Path(root) / "wdt/World/Maps/NewRaceStartZone/NewRaceStartZone.wdt"
        saved_cov_wdt = cov_wdt.read_bytes()
        cov_wdt.write_bytes(wdt_chunks([(25, 29)], duplicate="main"))
        cov = subprocess.run([
            sys.executable, str(COVERAGE_TOOL),
            "--root", str(coverage_root),
            "--map-dbc", str(Path(root) / "Map.dbc"),
            "--wdt-root", str(Path(root) / "wdt"),
            "--output", str(coverage_out)],
            capture_output=True, text=True, timeout=60)
        check(cov.returncode == 1 and "wdt-duplicate-chunk" in cov.stderr,
              f"COVERAGE_DUPLICATE_CHUNK {cov.returncode} {cov.stderr!r}")
        cov_wdt.write_bytes(saved_cov_wdt)
        emit("reversed_wdt_magic_coverage=ok")

    emit("TERRAIN_AUDIT_CHECK_PASS")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except CheckFailure as exc:
        print(f"TERRAIN_AUDIT_CHECK_FAIL: {exc}", file=sys.stderr)
        sys.exit(1)
