#!/usr/bin/env python3
"""Validate extracted terrain tiles against an independent active-tile inventory."""
import argparse
import hashlib
import json
import os
import re
import stat
import struct
import sys
import tempfile
from pathlib import Path

INVENTORY_SCHEMA = "loa-terrain-expected/v1"
SIDECAR_SCHEMA = "loa-terrain-coverage/v1"
MAP_NAME_RE = re.compile(r"^maps/([0-9]{4,})_([0-9]{2})_([0-9]{2})\.map$")
TILE_NAME_RE = re.compile(r"^([0-9]{4,})_([0-9]{2})_([0-9]{2})\.map$")
MAP_MAGIC = b"MAPS"
MAP_VERSION = 10
HEADER_SIZE = 44
SECTIONS = (
    (3, 4, b"AREA"),
    (5, 6, b"MHGT"),
    (7, 8, b"MLIQ"),
    (9, 10, None),
)


class CoverageError(Exception):
    pass


def expected_hash(paths):
    canonical = "".join(path + "\n" for path in sorted(paths))
    return hashlib.sha256(canonical.encode("ascii")).hexdigest()


def load_inventory(path):
    try:
        obj = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise CoverageError(f"TERRAIN_SOURCE_INVALID {exc}") from exc
    if not isinstance(obj, dict) or set(obj.keys()) != {"schema", "tiles"}:
        raise CoverageError("TERRAIN_SOURCE_INVALID inventory-keys")
    if obj["schema"] != INVENTORY_SCHEMA:
        raise CoverageError("TERRAIN_SOURCE_INVALID inventory-schema")
    tiles = obj["tiles"]
    if not isinstance(tiles, list) or any(not isinstance(t, str) for t in tiles):
        raise CoverageError("TERRAIN_SOURCE_INVALID tiles")
    result = set()
    for tile in tiles:
        match = MAP_NAME_RE.fullmatch(tile)
        if not match:
            raise CoverageError(f"TERRAIN_SOURCE_INVALID tile-name {tile!r}")
        map_id = int(match.group(1))
        x, y = int(match.group(3)), int(match.group(2))
        if x >= 64 or y >= 64:
            raise CoverageError(f"TERRAIN_SOURCE_INVALID tile-coordinate {tile!r}")
        canonical = f"maps/{map_id:04d}_{y:02d}_{x:02d}.map"
        if tile != canonical:
            raise CoverageError(f"TERRAIN_SOURCE_INVALID tile-name {tile!r}")
        if tile in result:
            raise CoverageError(f"TERRAIN_SOURCE_INVALID duplicate {tile!r}")
        result.add(tile)
    return result


def parse_map_dbc(path):
    try:
        data = Path(path).read_bytes()
    except OSError as exc:
        raise CoverageError(f"TERRAIN_SOURCE_MISSING map-dbc: {exc}") from exc
    if len(data) < 20 or data[:4] != b"WDBC":
        raise CoverageError("TERRAIN_SOURCE_INVALID map-dbc-magic")
    record_count, field_count, record_size, string_size = struct.unpack_from("<4I", data, 4)
    if field_count < 2 or record_size < 8 or string_size > len(data):
        raise CoverageError("TERRAIN_SOURCE_INVALID map-dbc-header")
    if record_size != field_count * 4:
        raise CoverageError("TERRAIN_SOURCE_INVALID map-dbc-record-size")
    records_offset = 20
    strings_offset = records_offset + record_count * record_size
    if strings_offset + string_size > len(data):
        raise CoverageError("TERRAIN_SOURCE_INVALID map-dbc-size")
    strings = data[strings_offset:strings_offset + string_size]
    result = {}
    seen_names = set()
    for index in range(record_count):
        base = records_offset + index * record_size
        map_id, name_offset = struct.unpack_from("<II", data, base)
        if map_id in result:
            raise CoverageError(f"TERRAIN_SOURCE_INVALID map-dbc-id {map_id}")
        if name_offset >= len(strings):
            raise CoverageError(f"TERRAIN_SOURCE_INVALID map-dbc-name-offset {map_id}")
        end = strings.find(b"\0", name_offset)
        if end < 0:
            raise CoverageError(f"TERRAIN_SOURCE_INVALID map-dbc-name {map_id}")
        try:
            name = strings[name_offset:end].decode("ascii")
        except UnicodeDecodeError as exc:
            raise CoverageError(f"TERRAIN_SOURCE_INVALID map-dbc-name {map_id}") from exc
        if (not name or name != name.strip() or "/" in name or "\\" in name
                or name in (".", "..")
                or any(ord(ch) < 0x20 or ord(ch) > 0x7e or ord(ch) == 0x7f
                       for ch in name)):
            raise CoverageError(f"TERRAIN_SOURCE_INVALID map-dbc-name {map_id}")
        folded = name.casefold()
        if folded in seen_names:
            raise CoverageError(f"TERRAIN_SOURCE_INVALID map-dbc-name-dup {map_id}")
        seen_names.add(folded)
        result[map_id] = name
    return result


WDT_MAGIC_KINDS = {
    b"MVER": ("MVER", False), b"REVM": ("MVER", True),
    b"MAIN": ("MAIN", False), b"NIAM": ("MAIN", True),
    b"MWMO": ("MWMO", False), b"OMWM": ("MWMO", True),
    b"MPHD": ("MPHD", False), b"DHPM": ("MPHD", True),
}


def parse_wdt_chunks(path):
    try:
        data = Path(path).read_bytes()
    except OSError as exc:
        raise CoverageError(f"TERRAIN_SOURCE_MISSING wdt: {exc}") from exc
    offset = 0
    version = None
    orientation = None
    main_found = False
    seen_chunks = set()
    chunks = []
    while offset < len(data):
        if offset + 8 > len(data):
            raise CoverageError(f"TERRAIN_SOURCE_INVALID wdt-truncated {path.name}")
        fourcc = data[offset:offset + 4]
        size = struct.unpack_from("<I", data, offset + 4)[0]
        offset += 8
        if offset + size > len(data):
            raise CoverageError(f"TERRAIN_SOURCE_INVALID wdt-chunk {path.name}")
        chunk = data[offset:offset + size]
        known = WDT_MAGIC_KINDS.get(fourcc)
        kind = None
        if known is not None:
            kind, reversed_order = known
            if orientation is None:
                orientation = reversed_order
            elif orientation != reversed_order:
                raise CoverageError(f"TERRAIN_SOURCE_INVALID wdt-magic-order {path.name}")
            if kind in seen_chunks:
                raise CoverageError(f"TERRAIN_SOURCE_INVALID wdt-duplicate-chunk {path.name}")
            seen_chunks.add(kind)
        if kind == "MVER":
            if size != 4:
                raise CoverageError(f"TERRAIN_SOURCE_INVALID wdt-version {path.name}")
            version = struct.unpack_from("<I", chunk, 0)[0]
        elif kind == "MAIN":
            main_found = True
        chunks.append((kind, chunk))
        offset += size
    if version is None:
        raise CoverageError(f"TERRAIN_SOURCE_INVALID wdt-no-version {path.name}")
    if version != 18:
        raise CoverageError(f"TERRAIN_SOURCE_INVALID wdt-version {path.name}")
    if not main_found:
        raise CoverageError(f"TERRAIN_SOURCE_INVALID wdt-no-main {path.name}")
    return chunks


def parse_wdt_active_tiles(path):
    chunks = parse_wdt_chunks(path)
    active = []
    for kind, chunk in chunks:
        if kind != "MAIN":
            continue
        if len(chunk) != 64 * 64 * 8:
            raise CoverageError(f"TERRAIN_SOURCE_INVALID wdt-main {Path(path).name}")
        for y in range(64):
            for x in range(64):
                flags = struct.unpack_from("<I", chunk, (y * 64 + x) * 8)[0]
                if flags & 0x1:
                    active.append((x, y))
    return active


def expected_from_wdt(map_dbc_path, wdt_root):
    maps = parse_map_dbc(map_dbc_path)
    wdt_root = Path(wdt_root)
    try:
        st = wdt_root.stat()
    except OSError as exc:
        raise CoverageError(f"TERRAIN_SOURCE_MISSING wdt-root: {exc}") from exc
    if not stat.S_ISDIR(st.st_mode):
        raise CoverageError("TERRAIN_SOURCE_MISSING wdt-root")
    expected = set()
    wdt_found = 0
    for map_id, name in sorted(maps.items()):
        wdt = None
        for base in (wdt_root / name, wdt_root / "World" / "Maps" / name):
            candidate = base / f"{name}.wdt"
            try:
                wst = candidate.lstat()
            except FileNotFoundError:
                continue
            except OSError as exc:
                raise CoverageError(
                    f"TERRAIN_SOURCE_MISSING map={map_id} name={name} wdt: {exc}") from exc
            wdt = candidate
            break
        if wdt is None:
            continue
        if stat.S_ISLNK(wst.st_mode) or not stat.S_ISREG(wst.st_mode):
            raise CoverageError(f"TERRAIN_SOURCE_INVALID map={map_id} name={name} wdt")
        wdt_found += 1
        for x, y in parse_wdt_active_tiles(wdt):
            expected.add(f"maps/{map_id:04d}_{y:02d}_{x:02d}.map")
    if not maps or wdt_found == 0:
        raise CoverageError("TERRAIN_SOURCE_MISSING no-readable-wdt")
    return expected


def validate_map_file(path):
    try:
        with path.open("rb") as handle:
            header = handle.read(HEADER_SIZE)
            if len(header) != HEADER_SIZE:
                raise CoverageError(f"TERRAIN_HEADER_INVALID {path.name}")
            if header[:4] != MAP_MAGIC:
                raise CoverageError(f"TERRAIN_HEADER_INVALID magic {path.name}")
            values = struct.unpack("<11I", header)
            if values[1] != MAP_VERSION:
                raise CoverageError(f"TERRAIN_HEADER_INVALID version {path.name}")
            size = path.stat().st_size
            if size < HEADER_SIZE:
                raise CoverageError(f"TERRAIN_HEADER_INVALID size {path.name}")
            for offset_index, size_index, magic in SECTIONS:
                offset = values[offset_index]
                length = values[size_index]
                if length == 0:
                    continue
                if offset < HEADER_SIZE or offset + length > size:
                    raise CoverageError(f"TERRAIN_HEADER_INVALID section {path.name}")
                if magic is not None and length >= 4:
                    handle.seek(offset)
                    if handle.read(4) != magic:
                        raise CoverageError(f"TERRAIN_HEADER_INVALID fourcc {path.name}")
            build = values[2]
            if build == 0:
                raise CoverageError(f"TERRAIN_HEADER_INVALID build {path.name}")
            return build
    except OSError as exc:
        raise CoverageError(f"TERRAIN_HEADER_INVALID {path.name}: {exc}") from exc


def scan_present(root):
    maps_dir = Path(root) / "maps"
    try:
        st = maps_dir.lstat()
    except OSError as exc:
        raise CoverageError(f"TERRAIN_SOURCE_MISSING {exc}") from exc
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
        raise CoverageError("TERRAIN_SOURCE_MISSING maps-dir")
    present = {}
    builds = {}
    for entry in sorted(os.scandir(maps_dir), key=lambda item: item.name):
        est = entry.stat(follow_symlinks=False)
        if stat.S_ISLNK(est.st_mode) or not stat.S_ISREG(est.st_mode):
            raise CoverageError(f"TERRAIN_NAME_INVALID {entry.name}")
        match = TILE_NAME_RE.fullmatch(entry.name)
        if not match:
            raise CoverageError(f"TERRAIN_NAME_INVALID {entry.name}")
        map_id = int(match.group(1))
        x, y = int(match.group(3)), int(match.group(2))
        if x >= 64 or y >= 64:
            raise CoverageError(f"TERRAIN_NAME_INVALID {entry.name}")
        canonical = f"{map_id:04d}_{y:02d}_{x:02d}.map"
        if entry.name != canonical:
            raise CoverageError(f"TERRAIN_NAME_INVALID {entry.name}")
        rel = "maps/" + entry.name
        build = validate_map_file(Path(entry.path))
        present[rel] = build
        builds.setdefault(build, 0)
        builds[build] += 1
    return present, builds


def summarize_missing(expected, present):
    present_set = set(present)
    per_map = {}
    for path in sorted(expected - present_set):
        map_id = path.split("/", 1)[1].split("_", 1)[0]
        per_map.setdefault(map_id, [0, 0])[0] += 1
    present_counts = {}
    for path in present:
        map_id = path.split("/", 1)[1].split("_", 1)[0]
        present_counts[map_id] = present_counts.get(map_id, 0) + 1
    lines = []
    for map_id in sorted(per_map, key=lambda value: int(value))[:20]:
        missing = per_map[map_id][0]
        total = missing + present_counts.get(map_id, 0)
        kind = "whole-map" if present_counts.get(map_id, 0) == 0 else "partial"
        lines.append(f"map={map_id} expected={total} present={present_counts.get(map_id, 0)} missing={missing} {kind}")
    if len(per_map) > 20:
        lines.append(f"... {len(per_map) - 20} more maps")
    lines.append(f"maps_missing={len(per_map)} tiles_missing={len(expected - present_set)}")
    return "\n".join(lines)


def check_terrain(root, inventory_path, target_build, allow_build_override, output_path,
                  map_dbc=None, wdt_root=None):
    if map_dbc or wdt_root:
        if not map_dbc or not wdt_root:
            raise CoverageError("TERRAIN_SOURCE_INVALID both-map-dbc-and-wdt-root-required")
        expected = expected_from_wdt(map_dbc, wdt_root)
    else:
        expected = load_inventory(inventory_path)
    present, builds = scan_present(root)
    missing = expected - set(present)
    orphan = set(present) - expected
    if missing:
        raise CoverageError("TERRAIN_TILES_MISSING\n" + summarize_missing(expected, present))
    if orphan:
        sample = ", ".join(sorted(orphan)[:10])
        raise CoverageError(f"TERRAIN_TILES_ORPHAN count={len(orphan)} sample={sample}")
    if len(builds) > 1:
        raise CoverageError("TERRAIN_BUILD_INCONSISTENT " + " ".join(
            f"build={b}:count={c}" for b, c in sorted(builds.items())))
    header_build = next(iter(builds)) if builds else None
    build_override = False
    if header_build is not None and header_build != target_build:
        if not allow_build_override:
            raise CoverageError(
                f"TERRAIN_BUILD_MISMATCH expected={target_build} observed={header_build}")
        build_override = True
    sidecar = {
        "schema": SIDECAR_SCHEMA,
        "target_build": target_build,
        "header_build": header_build,
        "expected_tiles": len(expected),
        "present_tiles": len(present),
        "maps_expected": len({path.split("_", 1)[0] for path in expected}),
        "maps_present": len({path.split("_", 1)[0] for path in present}),
        "expected_tiles_sha256": expected_hash(expected),
        "result": "pass",
        "build_override": build_override,
    }
    output_path = Path(output_path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    text = json.dumps(sidecar, indent=2, sort_keys=True) + "\n"
    fd, temp_name = tempfile.mkstemp(prefix=".tmp-terrain-", dir=str(output_path.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(text)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp_name, output_path)
    except BaseException:
        try:
            os.unlink(temp_name)
        except FileNotFoundError:
            pass
        raise
    return sidecar


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", required=True)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--inventory")
    source.add_argument("--map-dbc")
    parser.add_argument("--wdt-root")
    parser.add_argument("--target-build", type=int, default=18414)
    parser.add_argument("--allow-build-override", action="store_true")
    parser.add_argument("--output", required=True)
    args = parser.parse_args(argv)
    if args.wdt_root and not args.map_dbc:
        parser.error("--wdt-root requires --map-dbc")
    try:
        sidecar = check_terrain(args.root, args.inventory, args.target_build,
                                args.allow_build_override, args.output,
                                map_dbc=args.map_dbc, wdt_root=args.wdt_root)
    except CoverageError as exc:
        print(f"TERRAIN_COVERAGE_FAIL: {exc}", file=sys.stderr)
        return 1
    except OSError as exc:
        print(f"TERRAIN_COVERAGE_FAIL: {exc}", file=sys.stderr)
        return 1
    print(f"TERRAIN_COVERAGE_PASS expected={sidecar['expected_tiles']} "
          f"present={sidecar['present_tiles']} header_build={sidecar['header_build']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
