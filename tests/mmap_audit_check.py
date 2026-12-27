#!/usr/bin/env python3
"""Host-side checks for the offline mmap/vmap/map structural audit tool."""
import json
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TOOL = REPO / "tools/mmap_audit.py"
MMAP_MAGIC = 0x4d4d4150
MMAP_VERSION = 7
DT_NAVMESH_MAGIC = 0x444e4156
DT_NAVMESH_VERSION = 7
MAP_HEADER_SIZE = 44


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def map_bytes(build=18414, terrain=True):
    if terrain:
        header = (b"MAPS" + struct.pack("<10I", 10, build, 0, 0, 44, 20, 0, 0, 0, 0))
        return header + b"MHGT" + struct.pack("<I", 0) + b"\0" * 12
    return b"MAPS" + struct.pack("<10I", 10, build, 0, 0, 0, 0, 0, 0, 0, 0)


def nav_header(magic=DT_NAVMESH_MAGIC, version=DT_NAVMESH_VERSION,
               x=0, y=0, layer=0, poly_count=1, vert_count=3):
    return struct.pack(
        "<15i10f",
        magic, version, x, y, layer, 0, poly_count, vert_count,
        0, 0, 0, 0, 0, 0, 0,
        0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0)


def mmtile_bytes(header_magic=MMAP_MAGIC, dt_version=DT_NAVMESH_VERSION,
                 mmap_version=MMAP_VERSION, size_override=None,
                 nav=None, uses_liquids=1):
    payload = nav if nav is not None else nav_header()
    size = len(payload) if size_override is None else size_override
    header = (struct.pack("<4I", header_magic, dt_version, mmap_version, size)
              + bytes([uses_liquids, 0, 0, 0]))
    return header + payload


def vmap_stem(map_id, y, x):
    return f"{map_id:04d}_{x:02d}_{y:02d}"


def write_fixture(root, tiles=((1, 2, 3), (0, 22, 36)), build=18414):
    root = Path(root)
    for name in ("maps", "mmaps", "vmaps"):
        (root / name).mkdir(parents=True, exist_ok=True)
    for map_id, y, x in tiles:
        stem = f"{map_id:04d}_{y:02d}_{x:02d}"
        (root / "maps" / f"{stem}.map").write_bytes(map_bytes(build))
        (root / "vmaps" / f"{vmap_stem(map_id, y, x)}.vmtile").write_bytes(b"vmaps-data")
        (root / "mmaps" / f"{stem}.mmtile").write_bytes(mmtile_bytes())
    return root


def run_audit(data_dir, args=(), expected_rc=0):
    output = Path(data_dir) / "report.json"
    cmd = [sys.executable, str(TOOL), "--data-dir", str(data_dir),
           "--output", str(output), *args]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    check(proc.returncode == expected_rc,
          f"RC expected={expected_rc} got={proc.returncode} "
          f"out={proc.stdout!r} err={proc.stderr!r}")
    report = json.loads(output.read_text(encoding="utf-8")) if output.is_file() else None
    return proc, report


def codes(report):
    return [issue["code"] for issue in report["issues"]]


def main():
    try:
        with tempfile.TemporaryDirectory(prefix="mmap-audit-") as tmp:
            base = write_fixture(Path(tmp) / "base")
            proc, report = run_audit(base, ["--required-tile", "1:3:2"])
            check(proc.stdout.startswith("MMAP_AUDIT_PASS"), f"PASS_OUTPUT {proc.stdout!r}")
            check(report["schema"] == "loa-mmap-audit/v1" and
                  report["result"] == "pass" and
                  report["counts"] == {"maps": 2, "mmaps": 2, "vmaps": 2,
                                       "required": 1, "terrainless_mmaps": 0,
                                       "generator_skips": 0,
                                       "outside_global_wmo_skips": 0} and
                  report["map_builds"] == {"18414": 2} and
                  report["issues"] == [] and
                  report["omissions"] == {"terrainless_mmaps": [],
                                          "generator_skips": [],
                                          "outside_global_wmo_skips": [],
                                          "missing_vmaps": 0},
                  f"PASS_REPORT {report}")
            print("ASSERT_OK: VALID_FIXTURE_PASS", flush=True)

            missing = write_fixture(Path(tmp) / "missing-mmap")
            (missing / "mmaps/0001_02_03.mmtile").unlink()
            proc, report = run_audit(missing, expected_rc=1)
            check("MISSING_MMAP_TILES" in codes(report),
                  f"MISSING_MMAP {report}")
            print("ASSERT_OK: MISSING_MMAP_TILE_REJECTED", flush=True)

            extra = write_fixture(Path(tmp) / "extra-mmap")
            (extra / "mmaps/0001_02_04.mmtile").write_bytes(mmtile_bytes())
            proc, report = run_audit(extra, expected_rc=1)
            check("EXTRA_MMAP_TILES" in codes(report),
                  f"EXTRA_MMAP {report}")
            print("ASSERT_OK: EXTRA_MMAP_TILE_REJECTED", flush=True)

            missing_vm = write_fixture(Path(tmp) / "missing-vmap")
            (missing_vm / "vmaps/0001_03_02.vmtile").unlink()
            proc, report = run_audit(missing_vm)
            check(proc.returncode == 0 and report["result"] == "pass" and
                  report["omissions"]["missing_vmaps"] == 1,
                  f"MISSING_VMAP_ALLOWED {report}")
            print("ASSERT_OK: TERRAIN_ONLY_VMAP_OMISSION_ALLOWED", flush=True)

            extra_vm = write_fixture(Path(tmp) / "extra-vmap")
            (extra_vm / "vmaps/0000_36_23.vmtile").write_bytes(b"vmaps-data")
            proc, report = run_audit(extra_vm, expected_rc=1)
            check("EXTRA_VMAP_TILES" in codes(report), f"EXTRA_VMAP {report}")
            print("ASSERT_OK: EXTRA_VMAP_TILE_REJECTED", flush=True)

            terrainless = write_fixture(Path(tmp) / "terrainless-mmap")
            (terrainless / "maps/0001_02_03.map").write_bytes(map_bytes(terrain=False))
            (terrainless / "mmaps/0001_02_03.mmtile").unlink()
            (terrainless / "vmaps/0001_03_02.vmtile").unlink()
            proc, report = run_audit(terrainless)
            check(proc.returncode == 0 and report["result"] == "pass" and
                  report["counts"]["terrainless_mmaps"] == 1 and
                  report["omissions"]["terrainless_mmaps"] == ["maps/0001_02_03.map"],
                  f"TERRAINLESS {report}")
            print("ASSERT_OK: TERRAINLESS_MMAP_OMISSION_SEPARATED", flush=True)

            terrainless_vmap = write_fixture(Path(tmp) / "terrainless-vmap")
            (terrainless_vmap / "maps/0001_02_03.map").write_bytes(map_bytes(terrain=False))
            (terrainless_vmap / "mmaps/0001_02_03.mmtile").unlink()
            proc, report = run_audit(terrainless_vmap, expected_rc=1)
            check("MISSING_MMAP_TILES" in codes(report),
                  f"TERRAINLESS_WITH_VMAP {report}")
            print("ASSERT_OK: MODELLED_TERRAINLESS_TILE_REQUIRES_MMAP", flush=True)

            reported = write_fixture(Path(tmp) / "reported-skip")
            (reported / "mmaps/0001_02_03.mmtile").unlink()
            skip_file = reported / "skip-report.txt"
            skip_file.write_text("0001_02_03 no_vertices\n", encoding="utf-8")
            proc, report = run_audit(reported, ["--skip-report", str(skip_file)])
            check(proc.returncode == 0 and report["result"] == "pass" and
                  report["counts"]["generator_skips"] == 1 and
                  report["counts"]["terrainless_mmaps"] == 0 and
                  report["omissions"]["generator_skips"] == [
                      "maps/0001_02_03.map no_vertices"],
                  f"REPORTED_SKIP {report}")
            print("ASSERT_OK: REPORTED_MMAP_OMISSION_ACCOUNTED", flush=True)

            error_skip = write_fixture(Path(tmp) / "error-skip")
            (error_skip / "mmaps/0001_02_03.mmtile").unlink()
            error_file = error_skip / "skip-report.txt"
            error_file.write_text("0001_02_03 error_navmesh\n", encoding="utf-8")
            proc, report = run_audit(error_skip, ["--skip-report", str(error_file)],
                                     expected_rc=1)
            check("MMAP_GENERATOR_OMISSION_FAILURE" in codes(report),
                  f"ERROR_SKIP {report}")
            print("ASSERT_OK: GENERATOR_OMISSION_ERROR_REJECTED", flush=True)

            unreported = write_fixture(Path(tmp) / "unreported-skip")
            (unreported / "mmaps/0001_02_03.mmtile").unlink()
            empty_file = unreported / "skip-report.txt"
            empty_file.write_text("", encoding="utf-8")
            proc, report = run_audit(unreported, ["--skip-report", str(empty_file)],
                                     expected_rc=1)
            check("MISSING_MMAP_TILES" in codes(report),
                  f"UNREPORTED_SKIP {report}")
            print("ASSERT_OK: UNREPORTED_MMAP_OMISSION_REJECTED", flush=True)

            conflict = write_fixture(Path(tmp) / "conflict-skip")
            conflict_file = conflict / "skip-report.txt"
            conflict_file.write_text("0001_02_03 no_vertices\n", encoding="utf-8")
            proc, report = run_audit(conflict, ["--skip-report", str(conflict_file)],
                                     expected_rc=1)
            check("CONFLICTING_SKIP_REPORT" in codes(report),
                  f"CONFLICT_SKIP {report}")
            malformed = write_fixture(Path(tmp) / "malformed-skip")
            malformed_file = malformed / "skip-report.txt"
            malformed_file.write_text("not a report line\n", encoding="utf-8")
            proc, report = run_audit(malformed, ["--skip-report", str(malformed_file)],
                                     expected_rc=1)
            check("INVALID_SKIP_REPORT" in codes(report),
                  f"MALFORMED_SKIP {report}")
            alias_skip = write_fixture(Path(tmp) / "alias-skip")
            (alias_skip / "mmaps/0001_02_03.mmtile").unlink()
            alias_file = alias_skip / "skip-report.txt"
            alias_file.write_text("1_02_03 no_vertices\n", encoding="utf-8")
            proc, report = run_audit(alias_skip, ["--skip-report", str(alias_file)],
                                     expected_rc=1)
            check("INVALID_SKIP_REPORT" in codes(report),
                  f"ALIAS_SKIP {report}")
            print("ASSERT_OK: INVALID_SKIP_REPORT_REJECTED", flush=True)

            skip_sidecar = write_fixture(Path(tmp) / "skip-sidecar")
            (skip_sidecar / "mmaps/0001_02_03.mmtile").unlink()
            (skip_sidecar / "dbc").mkdir()
            (skip_sidecar / "dbc/mmap-generator-skips.txt").write_text(
                "0001_02_03 no_vertices\n", encoding="utf-8")
            proc, report = run_audit(skip_sidecar)
            check(proc.returncode == 0 and report["result"] == "pass" and
                  report["counts"]["generator_skips"] == 1,
                  f"SIDECAR_SKIP {report}")
            print("ASSERT_OK: SIDECAR_SKIP_ACCEPTED", flush=True)

            wmo_extra = write_fixture(Path(tmp) / "wmo-extra")
            (wmo_extra / "mmaps/0034_10_11.mmtile").write_bytes(mmtile_bytes())
            proc, report = run_audit(wmo_extra, expected_rc=1)
            check("EXTRA_MMAP_TILES" in codes(report),
                  f"WMO_EXTRA_UNALLOWED {report}")
            (wmo_extra / "dbc").mkdir()
            (wmo_extra / "dbc/mmap-global-wmo-map-ids.txt").write_text(
                "0034\n", encoding="utf-8")
            proc, report = run_audit(wmo_extra, expected_rc=1)
            check("WMO_MAP_IDS_DERIVATION_MISMATCH" in codes(report),
                  f"WMO_WITHOUT_VMTREE_REJECTED {report}")
            (wmo_extra / "vmaps/0034.vmtree").write_bytes(b"vmtree-global")
            proc, report = run_audit(wmo_extra)
            check(proc.returncode == 0 and report["result"] == "pass",
                  f"WMO_EXTRA_ALLOWED {report}")
            (wmo_extra / "dbc/mmap-global-wmo-map-ids.txt").write_text(
                "34\n", encoding="utf-8")
            proc, report = run_audit(wmo_extra, expected_rc=1)
            check("INVALID_WMO_MAP_IDS" in proc.stderr,
                  f"WMO_BAD_ID {proc.stderr!r}")
            print("ASSERT_OK: WMO_ONLY_EXTRA_MMAPS_GATED", flush=True)

            release_missing = write_fixture(Path(tmp) / "release-missing-sidecar")
            proc, report = run_audit(release_missing, ["--release"], expected_rc=1)
            check("MISSING_SKIP_REPORT" in codes(report),
                  f"RELEASE_MISSING_SIDECAR {report}")
            print("ASSERT_OK: RELEASE_REQUIRES_SKIP_SIDECAR", flush=True)

            outside_bad = write_fixture(Path(tmp) / "outside-bad")
            (outside_bad / "dbc").mkdir()
            (outside_bad / "dbc/mmap-generator-skips.txt").write_text(
                "0034_10_11 no_data\n", encoding="utf-8")
            proc, report = run_audit(outside_bad, expected_rc=1)
            check("SKIP_OUTSIDE_GLOBAL_WMO" in codes(report),
                  f"OUTSIDE_SKIP_NOT_GLOBAL {report}")
            (outside_bad / "vmaps/0034.vmtree").write_bytes(b"vmtree-global")
            (outside_bad / "dbc/mmap-global-wmo-map-ids.txt").write_text(
                "0034\n", encoding="utf-8")
            proc, report = run_audit(outside_bad)
            check(proc.returncode == 0 and report["result"] == "pass" and
                  report["counts"]["outside_global_wmo_skips"] == 1 and
                  report["omissions"]["outside_global_wmo_skips"] ==
                  ["maps/0034_10_11.map no_data"],
                  f"OUTSIDE_SKIP_GLOBAL_ALLOWED {report}")
            print("ASSERT_OK: OUTSIDE_GLOBAL_SKIP_SCOPED", flush=True)

            release_noreceipt = write_fixture(Path(tmp) / "release-noreceipt")
            (release_noreceipt / "mmaps/0001_02_03.mmtile").unlink()
            (release_noreceipt / "dbc").mkdir()
            (release_noreceipt / "dbc/mmap-generator-skips.txt").write_text(
                "0001_02_03 no_vertices\n", encoding="utf-8")
            proc, report = run_audit(release_noreceipt, ["--release"], expected_rc=1)
            check("COVERAGE_RECEIPT_INVALID" in codes(report),
                  f"RELEASE_REQUIRES_RECEIPT {report}")
            print("ASSERT_OK: RELEASE_REQUIRES_COVERAGE_RECEIPT", flush=True)

            proc, report = run_audit(base, ["--required-tile", "860:25:29"], expected_rc=1)
            check("MISSING_REQUIRED_MAP" in codes(report) and
                  "MISSING_REQUIRED_MMAP" in codes(report) and
                  "MISSING_REQUIRED_VMAP" not in codes(report),
                  f"REQUIRED_TILE {report}")
            print("ASSERT_OK: REQUIRED_TILE_ENFORCED", flush=True)

            corrupt_cases = [
                ("bad-magic", mmtile_bytes(header_magic=0x12345678),
                 "MMTILE_MAGIC_INVALID"),
                ("bad-dtversion", mmtile_bytes(dt_version=6),
                 "MMTILE_DTVERSION_INVALID"),
                ("bad-mmapversion", mmtile_bytes(mmap_version=6),
                 "MMTILE_VERSION_INVALID"),
                ("bad-size", mmtile_bytes(size_override=99),
                 "MMTILE_SIZE_MISMATCH"),
                ("bad-nav-magic", mmtile_bytes(nav=nav_header(magic=0x11111111)),
                 "NAVMESH_MAGIC_INVALID"),
                ("bad-nav-version", mmtile_bytes(nav=nav_header(version=6)),
                 "NAVMESH_VERSION_INVALID"),
                ("bad-nav-coord", mmtile_bytes(nav=nav_header(x=64)),
                 "NAVMESH_COORDINATE_INVALID"),
                ("bad-nav-layer", mmtile_bytes(nav=nav_header(layer=1)),
                 "NAVMESH_LAYER_INVALID"),
                ("empty-nav", mmtile_bytes(nav=nav_header(poly_count=0)),
                 "NAVMESH_EMPTY"),
                ("short-data", mmtile_bytes(nav=b"\0" * 50),
                 "MMTILE_DATA_TOO_SMALL"),
                ("short-prefix", mmtile_bytes()[0:19],
                 "MMTILE_HEADER_TRUNCATED"),
            ]
            for name, data, expected_code in corrupt_cases:
                root = write_fixture(Path(tmp) / ("corrupt-" + name))
                (root / "mmaps/0001_02_03.mmtile").write_bytes(data)
                proc, report = run_audit(root, expected_rc=1)
                check(expected_code in codes(report),
                      f"CORRUPT_{name} expected={expected_code} got={codes(report)}")
            print(f"ASSERT_OK: CORRUPT_MMTILE_CASES_REJECTED cases={len(corrupt_cases)}",
                  flush=True)

            symlink_root = write_fixture(Path(tmp) / "symlink-mmap")
            target = Path(tmp) / "outside.mmtile"
            target.write_bytes(mmtile_bytes())
            (symlink_root / "mmaps/0001_02_03.mmtile").unlink()
            (symlink_root / "mmaps/0001_02_03.mmtile").symlink_to(target)
            proc, report = run_audit(symlink_root, expected_rc=1)
            check("SYMLINK_IN_MMAPS" in codes(report), f"SYMLINK {report}")

            zero_root = write_fixture(Path(tmp) / "zero-mmap")
            (zero_root / "mmaps/0001_02_03.mmtile").write_bytes(b"")
            proc, report = run_audit(zero_root, expected_rc=1)
            check("ZERO_SIZE_MMAPS" in codes(report), f"ZERO {report}")

            name_root = write_fixture(Path(tmp) / "bad-name")
            (name_root / "mmaps/0001_02_03.mmtile").rename(
                name_root / "mmaps/not-a-tile.mmtile")
            proc, report = run_audit(name_root, expected_rc=1)
            check("UNPARSED_MMAPS_NAME" in codes(report), f"BAD_NAME {report}")

            coord_root = write_fixture(Path(tmp) / "bad-coord")
            (coord_root / "mmaps/0001_02_03.mmtile").rename(
                coord_root / "mmaps/0001_64_03.mmtile")
            proc, report = run_audit(coord_root, expected_rc=1)
            check("INVALID_COORDINATE_MMAPS" in codes(report),
                  f"BAD_COORD {report}")

            alias_root = write_fixture(Path(tmp) / "alias-names")
            (alias_root / "maps/1_02_03.map").write_bytes(map_bytes())
            (alias_root / "mmaps/00001_02_03.mmtile").write_bytes(mmtile_bytes())
            (alias_root / "vmaps/1_03_02.vmtile").write_bytes(b"vmaps-data")
            proc, report = run_audit(alias_root, expected_rc=1)
            check(all(code in codes(report) for code in (
                      "NONCANONICAL_MAPS_NAME", "NONCANONICAL_MMAPS_NAME",
                      "NONCANONICAL_VMAPS_NAME")),
                  f"ALIAS_NAMES {report}")
            print("ASSERT_OK: INVALID_TILE_NAMES_AND_SYMLINKS_REJECTED", flush=True)

            mixed = write_fixture(Path(tmp) / "mixed-build", tiles=((1, 2, 3),))
            (mixed / "maps/0000_22_36.map").write_bytes(map_bytes(build=18273))
            (mixed / "mmaps/0000_22_36.mmtile").write_bytes(mmtile_bytes())
            (mixed / "vmaps/0000_36_22.vmtile").write_bytes(b"vmaps-data")
            proc, report = run_audit(mixed, expected_rc=1)
            check("MIXED_MAP_BUILDS" in codes(report), f"MIXED_BUILD {report}")
            print("ASSERT_OK: MIXED_MAP_BUILDS_REJECTED", flush=True)

            bad_map = write_fixture(Path(tmp) / "bad-map")
            (bad_map / "maps/0001_02_03.map").write_bytes(b"BAD!" + b"\0" * 40)
            proc, report = run_audit(bad_map, expected_rc=1)
            check("MAP_TILE_INVALID" in codes(report), f"BAD_MAP {report}")
            print("ASSERT_OK: INVALID_MAP_HEADER_REJECTED", flush=True)

        print("MMAP_AUDIT_CHECK_PASS host_only=yes cross_build_only=no", flush=True)
        return 0
    except CheckFailure as exc:
        print(f"MMAP_AUDIT_CHECK_FAIL {exc}", file=sys.stderr, flush=True)
        return 1
    except Exception as exc:
        print(f"MMAP_AUDIT_CHECK_ERROR {type(exc).__name__}: {exc}",
              file=sys.stderr, flush=True)
        return 1


if __name__ == "__main__":
    sys.exit(main())
