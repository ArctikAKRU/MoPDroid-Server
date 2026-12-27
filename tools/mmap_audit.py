#!/usr/bin/env python3
"""Structural and coverage audit for extracted navigation tiles."""
import argparse
import json
import os
import re
import stat
import struct
import sys
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))
import terrain_coverage_check as terrain
import mmap_coverage_receipt as coverage_receipt

SCHEMA = "loa-mmap-audit/v1"
TILE_NAME_RE = re.compile(r"^([0-9]{1,10})_([0-9]{2})_([0-9]{2})\.(map|mmtile|vmtile)$")
MMAP_MAGIC = 0x4d4d4150
MMAP_VERSION = 7
DT_NAVMESH_MAGIC = 0x444e4156
DT_NAVMESH_VERSION = 7
MMAP_HEADER_SIZE = 20
DT_MESH_HEADER_SIZE = 100
MAP_HEADER_SIZE = 44
MAP_HEIGHT_NO_HEIGHT = 0x0001
ROOTS = (("maps", "map", True), ("mmaps", "mmtile", True), ("vmaps", "vmtile", False))
SKIP_REPORT_RE = re.compile(r"^([0-9]{1,10})_([0-9]{2})_([0-9]{2}) ([a-z_]+)$")
LEGITIMATE_SKIP_REASONS = frozenset({
    "no_data", "no_vertices", "no_polygons", "no_detail_mesh"})
MMAP_SKIPS_SIDECAR = "dbc/mmap-generator-skips.txt"
MMAP_WMO_SIDECAR = "dbc/mmap-global-wmo-map-ids.txt"


class AuditFailure(Exception):
    pass


def add_issue(issues, code, detail):
    issues.append({"code": code, "detail": detail})


def scan_root(data_dir, root, ext, canonical_yx, issues):
    base = Path(data_dir) / root
    try:
        st = base.lstat()
    except OSError:
        add_issue(issues, f"MISSING_{root.upper()}_DIR", root)
        return None
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
        add_issue(issues, f"INVALID_{root.upper()}_DIR", root)
        return None
    tiles = set()
    try:
        entries = sorted(os.scandir(base), key=lambda item: item.name)
    except OSError:
        add_issue(issues, f"SCAN_FAILED_{root.upper()}", root)
        return None
    for entry in entries:
        est = entry.stat(follow_symlinks=False)
        if stat.S_ISLNK(est.st_mode):
            add_issue(issues, f"SYMLINK_IN_{root.upper()}", entry.name)
            continue
        if not entry.name.endswith("." + ext):
            continue
        if not stat.S_ISREG(est.st_mode):
            add_issue(issues, f"NON_REGULAR_{root.upper()}", entry.name)
            continue
        match = TILE_NAME_RE.fullmatch(entry.name)
        if not match:
            add_issue(issues, f"UNPARSED_{root.upper()}_NAME", entry.name)
            continue
        map_id = int(match.group(1))
        first, second = int(match.group(2)), int(match.group(3))
        if canonical_yx:
            y, x = first, second
            expected_name = f"{map_id:04d}_{y:02d}_{x:02d}.{ext}"
        else:
            x, y = first, second
            expected_name = f"{map_id:04d}_{x:02d}_{y:02d}.{ext}"
        if entry.name != expected_name:
            add_issue(issues, f"NONCANONICAL_{root.upper()}_NAME", entry.name)
            continue
        if x >= 64 or y >= 64:
            add_issue(issues, f"INVALID_COORDINATE_{root.upper()}", entry.name)
            continue
        if est.st_size == 0:
            add_issue(issues, f"ZERO_SIZE_{root.upper()}", entry.name)
            continue
        tiles.add((map_id, y, x))
    return tiles


def validate_mmtile(path, issues):
    name = path.name
    try:
        size = path.stat().st_size
        with path.open("rb") as handle:
            prefix = handle.read(MMAP_HEADER_SIZE + DT_MESH_HEADER_SIZE)
    except OSError:
        add_issue(issues, "MMTILE_UNREADABLE", name)
        return
    if len(prefix) < MMAP_HEADER_SIZE:
        add_issue(issues, "MMTILE_HEADER_TRUNCATED", name)
        return
    magic, dt_version, mmap_version, data_size = struct.unpack_from("<4I", prefix, 0)
    if magic != MMAP_MAGIC:
        add_issue(issues, "MMTILE_MAGIC_INVALID", name)
        return
    if dt_version != DT_NAVMESH_VERSION:
        add_issue(issues, "MMTILE_DTVERSION_INVALID", name)
        return
    if mmap_version != MMAP_VERSION:
        add_issue(issues, "MMTILE_VERSION_INVALID", name)
        return
    if data_size != size - MMAP_HEADER_SIZE:
        add_issue(issues, "MMTILE_SIZE_MISMATCH", name)
        return
    if data_size < DT_MESH_HEADER_SIZE:
        add_issue(issues, "MMTILE_DATA_TOO_SMALL", name)
        return
    if len(prefix) < MMAP_HEADER_SIZE + DT_MESH_HEADER_SIZE:
        add_issue(issues, "MMTILE_NAVMESH_HEADER_TRUNCATED", name)
        return
    values = struct.unpack_from("<15i", prefix, MMAP_HEADER_SIZE)
    nav_magic, nav_version, x, y, layer = values[0], values[1], values[2], values[3], values[4]
    poly_count, vert_count = values[6], values[7]
    if nav_magic != DT_NAVMESH_MAGIC:
        add_issue(issues, "NAVMESH_MAGIC_INVALID", name)
        return
    if nav_version != DT_NAVMESH_VERSION:
        add_issue(issues, "NAVMESH_VERSION_INVALID", name)
        return
    if x < 0 or x >= 64 or y < 0 or y >= 64:
        add_issue(issues, "NAVMESH_COORDINATE_INVALID", name)
        return
    if layer != 0:
        add_issue(issues, "NAVMESH_LAYER_INVALID", name)
        return
    if poly_count <= 0 or vert_count <= 0:
        add_issue(issues, "NAVMESH_EMPTY", name)
        return
    return


def map_has_geometry(path):
    with path.open("rb") as handle:
        header = handle.read(MAP_HEADER_SIZE)
        if len(header) != MAP_HEADER_SIZE:
            return True
        values = struct.unpack("<11I", header)
        height_offset, height_size = values[5], values[6]
        liquid_offset, liquid_size = values[7], values[8]
        if liquid_offset and liquid_size:
            return True
        if height_size >= 8:
            handle.seek(height_offset)
            height_header = handle.read(8)
            if len(height_header) < 8:
                return True
            flags = struct.unpack_from("<I", height_header, 4)[0]
            if not (flags & MAP_HEIGHT_NO_HEIGHT):
                return True
    return False


def validate_maps(data_dir, maps, issues):
    builds = {}
    geometry = {}
    for map_id, y, x in sorted(maps):
        path = Path(data_dir) / "maps" / f"{map_id:04d}_{y:02d}_{x:02d}.map"
        try:
            build = terrain.validate_map_file(path)
        except terrain.CoverageError as exc:
            add_issue(issues, "MAP_TILE_INVALID", f"{path.name}: {exc}")
            continue
        builds[str(build)] = builds.get(str(build), 0) + 1
        try:
            geometry[(map_id, y, x)] = map_has_geometry(path)
        except OSError:
            geometry[(map_id, y, x)] = True
    return builds, geometry


def parse_required_tile(value):
    parts = value.split(":")
    if len(parts) != 3:
        raise AuditFailure(f"INVALID_REQUIRED_TILE {value!r}")
    try:
        map_id, x, y = (int(part) for part in parts)
    except ValueError as exc:
        raise AuditFailure(f"INVALID_REQUIRED_TILE {value!r}") from exc
    if map_id < 0 or x < 0 or x >= 64 or y < 0 or y >= 64:
        raise AuditFailure(f"INVALID_REQUIRED_TILE {value!r}")
    return (map_id, y, x)


def tile_label(root, map_id, y, x):
    if root == "vmaps":
        return f"vmaps/{map_id:04d}_{x:02d}_{y:02d}.vmtile"
    return f"{root}/{map_id:04d}_{y:02d}_{x:02d}.{'map' if root == 'maps' else 'mmtile'}"


def parse_skip_report(path, issues):
    skips = {}
    try:
        lines = Path(path).read_text(encoding="utf-8").splitlines()
    except OSError:
        add_issue(issues, "INVALID_SKIP_REPORT", f"unreadable={path}")
        return skips
    for lineno, line in enumerate(lines, 1):
        if not line.strip():
            continue
        match = SKIP_REPORT_RE.fullmatch(line.strip())
        if not match:
            add_issue(issues, "INVALID_SKIP_REPORT", f"line={lineno}")
            continue
        map_id, y, x = (int(match.group(i)) for i in (1, 2, 3))
        canonical_prefix = f"{map_id:04d}_{y:02d}_{x:02d}"
        if (x >= 64 or y >= 64 or
                not line.strip().startswith(canonical_prefix + " ")):
            add_issue(issues, "INVALID_SKIP_REPORT", f"line={lineno}")
            continue
        reason = match.group(4)
        tile = (map_id, y, x)
        if reason not in LEGITIMATE_SKIP_REASONS:
            add_issue(issues, "MMAP_GENERATOR_OMISSION_FAILURE", f"{line.strip()}")
            continue
        if tile in skips:
            add_issue(issues, "INVALID_SKIP_REPORT", f"duplicate line={lineno}")
            continue
        skips[tile] = reason
    return skips


def parse_wmo_map_ids(path):
    ids = set()
    try:
        lines = Path(path).read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeError) as exc:
        raise AuditFailure(f"INVALID_WMO_MAP_IDS unreadable={path}") from exc
    for lineno, line in enumerate(lines, 1):
        item = line.strip()
        if not item:
            continue
        if not item.isdigit():
            raise AuditFailure(f"INVALID_WMO_MAP_IDS line={lineno}")
        map_id = int(item)
        if map_id <= 0 or item != f"{map_id:04d}" or map_id in ids:
            raise AuditFailure(f"INVALID_WMO_MAP_IDS line={lineno}")
        ids.add(map_id)
    return ids


def scan_vmtree_ids(data_dir, issues):
    base = Path(data_dir) / "vmaps"
    ids = set()
    try:
        entries = sorted(os.scandir(base), key=lambda item: item.name)
    except OSError:
        return ids
    for entry in entries:
        if not entry.name.endswith(".vmtree"):
            continue
        stem = entry.name[:-7]
        if len(stem) == 4 and stem.isdigit():
            tree_id = int(stem)
        elif (len(stem) == 10 and stem[4] == "_" and stem[:4].isdigit()
              and stem[5:7].isdigit() and stem[8:10].isdigit()):
            tree_id = int(stem[:4])
        else:
            add_issue(issues, "INVALID_VMAP_TREE_NAME", entry.name)
            continue
        try:
            est = entry.stat(follow_symlinks=False)
        except OSError:
            add_issue(issues, "VMAP_TREE_UNREADABLE", entry.name)
            continue
        if stat.S_ISLNK(est.st_mode) or not stat.S_ISREG(est.st_mode):
            add_issue(issues, "UNSAFE_VMAP_TREE", entry.name)
            continue
        if est.st_size == 0:
            add_issue(issues, "EMPTY_VMAP_TREE", entry.name)
            continue
        ids.add(tree_id)
    return ids


def run_audit(data_dir, required, skip_report_path=None, wmo_map_ids=None,
              release=False):
    wmo_map_ids = set(wmo_map_ids or ())
    issues = []
    maps = scan_root(data_dir, "maps", "map", True, issues)
    mmaps = scan_root(data_dir, "mmaps", "mmtile", True, issues)
    vmaps = scan_root(data_dir, "vmaps", "vmtile", False, issues)
    maps = maps or set()
    mmaps = mmaps or set()
    vmaps = vmaps or set()

    builds, geometry = validate_maps(data_dir, maps, issues)
    skip_report = None
    if skip_report_path is not None:
        skip_report = parse_skip_report(skip_report_path, issues)
        for tile in sorted(set(skip_report) & mmaps):
            add_issue(issues, "CONFLICTING_SKIP_REPORT", tile_label("maps", *tile))
    elif release:
        add_issue(issues, "MISSING_SKIP_REPORT", "release requires generator skip sidecar")
    map_ids = {tile[0] for tile in maps}
    vmap_ids = {tile[0] for tile in vmaps}
    tree_ids = scan_vmtree_ids(data_dir, issues)
    derived_wmo = tree_ids - map_ids
    if derived_wmo != (tree_ids - vmap_ids):
        add_issue(issues, "VMAP_TREE_AND_VMAP_ID_SETS_DISAGREE",
                  "vmtree ids do not agree with map/vmap ids")
    if wmo_map_ids != derived_wmo:
        add_issue(issues, "WMO_MAP_IDS_DERIVATION_MISMATCH",
                  f"sidecar={len(wmo_map_ids)} derived={len(derived_wmo)}")
    if wmo_map_ids & map_ids or wmo_map_ids & vmap_ids:
        add_issue(issues, "WMO_MAP_IDS_OVERLAP_TERRAIN", "global WMO id overlaps terrain")
    outside_global_skips = []
    if skip_report is not None:
        for tile in sorted(skip_report):
            if tile not in maps:
                if tile[0] not in derived_wmo:
                    add_issue(issues, "SKIP_OUTSIDE_GLOBAL_WMO", tile_label("maps", *tile))
                else:
                    outside_global_skips.append(tile)
    for map_id, y, x in sorted(mmaps):
        validate_mmtile(
            Path(data_dir) / "mmaps" / f"{map_id:04d}_{y:02d}_{x:02d}.mmtile",
            issues)

    missing_mm_all = maps - mmaps
    missing_mm = set()
    omitted_terrainless = set()
    omitted_reported = {}
    for tile in missing_mm_all:
        if skip_report is not None:
            reason = skip_report.get(tile)
            if reason is not None:
                omitted_reported[tile] = reason
            else:
                missing_mm.add(tile)
        elif (not release and geometry.get(tile) is False and
              tile not in vmaps):
            omitted_terrainless.add(tile)
        else:
            missing_mm.add(tile)
    allowed_wmo_mm = {tile for tile in mmaps - maps if tile[0] in wmo_map_ids}
    extra_mm = mmaps - maps - allowed_wmo_mm
    extra_vm = vmaps - maps
    if missing_mm:
        add_issue(issues, "MISSING_MMAP_TILES", f"count={len(missing_mm)}")
    if extra_mm:
        add_issue(issues, "EXTRA_MMAP_TILES", f"count={len(extra_mm)}")
    if extra_vm:
        add_issue(issues, "EXTRA_VMAP_TILES", f"count={len(extra_vm)}")
    if len(builds) > 1:
        add_issue(issues, "MIXED_MAP_BUILDS", str(sorted(builds)))

    if release:
        try:
            coverage_receipt.verify_receipt(data_dir, full=True)
        except coverage_receipt.ReceiptError as exc:
            add_issue(issues, "COVERAGE_RECEIPT_INVALID", str(exc))

    for tile in required:
        map_id, y, x = tile
        label = f"{map_id}:{x}:{y}"
        if tile not in maps:
            add_issue(issues, "MISSING_REQUIRED_MAP", label)
        if tile not in mmaps:
            add_issue(issues, "MISSING_REQUIRED_MMAP", label)

    return {
        "schema": SCHEMA,
        "result": "fail" if issues else "pass",
        "counts": {
            "maps": len(maps),
            "mmaps": len(mmaps),
            "vmaps": len(vmaps),
            "required": len(required),
            "terrainless_mmaps": len(omitted_terrainless),
            "generator_skips": len(omitted_reported),
            "outside_global_wmo_skips": len(outside_global_skips),
        },
        "map_builds": builds,
        "omissions": {
            "terrainless_mmaps": sorted(
                tile_label("maps", *tile) for tile in omitted_terrainless),
            "generator_skips": [
                f"{tile_label('maps', *tile)} {reason}"
                for tile, reason in sorted(omitted_reported.items())
            ],
            "outside_global_wmo_skips": [
                f"{tile_label('maps', *tile)} {skip_report[tile]}"
                for tile in sorted(outside_global_skips)
            ],
            "missing_vmaps": len(maps - vmaps),
        },
        "issues": issues[:200],
        "issue_count": len(issues),
    }


def main():
    parser = argparse.ArgumentParser(description="Audit extracted mmap/vmap/map tiles")
    parser.add_argument("--data-dir", required=True)
    parser.add_argument("--output")
    parser.add_argument("--required-tile", action="append", default=[],
                        help="map:x:y tile expected in maps and mmaps")
    parser.add_argument("--skip-report",
                        help="mmaps_generator --skipReport output accounting for omitted tiles")
    parser.add_argument("--global-wmo-map-ids",
                        help="file with documented global-WMO-only map ids allowed to have extra mmaps")
    parser.add_argument("--release", action="store_true",
                        help="strict release audit: require skip/receipt sidecars and verify receipt")
    args = parser.parse_args()
    try:
        required = [parse_required_tile(value) for value in args.required_tile]
        data_dir = Path(args.data_dir)
        skip_report = args.skip_report
        if skip_report is None:
            sidecar = data_dir / MMAP_SKIPS_SIDECAR
            if sidecar.exists() or sidecar.is_symlink():
                skip_report = str(sidecar)
        wmo_path = args.global_wmo_map_ids
        if wmo_path is None:
            sidecar = data_dir / MMAP_WMO_SIDECAR
            if sidecar.exists() or sidecar.is_symlink():
                wmo_path = str(sidecar)
        wmo_ids = parse_wmo_map_ids(wmo_path) if wmo_path is not None else set()
        report = run_audit(data_dir, required, skip_report, wmo_ids,
                           release=args.release)
    except (AuditFailure, OSError) as exc:
        print(f"MMAP_AUDIT_FAIL {exc}", file=sys.stderr)
        return 1
    if args.output:
        try:
            Path(args.output).write_text(
                json.dumps(report, indent=2, sort_keys=True) + "\n",
                encoding="utf-8")
        except OSError as exc:
            print(f"MMAP_AUDIT_FAIL OUTPUT_WRITE_FAILED {exc}", file=sys.stderr)
            return 1
    counts = report["counts"]
    summary = (f"maps={counts['maps']} mmaps={counts['mmaps']} "
               f"vmaps={counts['vmaps']} required={counts['required']} "
               f"terrainless_mmaps={counts['terrainless_mmaps']} "
               f"generator_skips={counts['generator_skips']}")
    if report["result"] == "pass":
        print(f"MMAP_AUDIT_PASS {summary}")
        return 0
    first = report["issues"][0] if report["issues"] else {"code": "UNKNOWN", "detail": ""}
    print(f"MMAP_AUDIT_FAIL {summary} issues={report['issue_count']} "
          f"first={first['code']} {first['detail']}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
