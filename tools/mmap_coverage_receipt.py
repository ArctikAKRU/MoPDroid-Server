#!/usr/bin/env python3
"""Generate and verify content-addressed mmap skip/coverage receipts.

The receipt binds the skip and global-WMO sidecars, generator/config identity,
clean replay evidence for Recast-filtered skips, and an independent map/vmap
geometry proof for every omitted terrain tile. It does not trust the generator
skip report on its own: in-map skips must be proven to contain no usable
terrain/liquid triangles, or have clean single-tile replay evidence only when
the raw inputs contain geometry that Recast legitimately filtered to zero
vertices. Outside-map skips are accepted only for vmtree-derived global-WMO-only
map ids.
"""
import argparse
import hashlib
import json
import os
import re
import stat
import struct
import sys
from pathlib import Path

SCHEMA = "loa-mmap-coverage-receipt/v1"
REPLAY_SCHEMA = "loa-mmap-skip-replay/v1"
ALLOWED_REASONS = frozenset({
    "no_data", "no_vertices", "no_polygons", "no_detail_mesh"})
RECEIPT_KEYS = frozenset({
    "schema", "build", "generator_sha256", "config_sha256",
    "skip_report_sha256", "wmo_ids_sha256", "replay_evidence_sha256",
    "proof_root", "counts"})
COUNT_KEYS = frozenset({
    "maps", "mmaps", "vmaps", "vmtrees", "global_wmo_ids", "skips",
    "skips_in_maps", "skips_outside_global", "proof_no_geometry",
    "proof_zero_geometry", "proof_recast_filtered", "proof_outside_global",
    "replay_entries"})
REPLAY_KEYS = frozenset({
    "schema", "build", "generator_sha256", "config_sha256", "entries"})
REPLAY_ENTRY_KEYS = frozenset({
    "tile", "reason", "exit_code", "mmtiles", "skip_line"})
SKIP_RE = re.compile(r"^([0-9]{4})_([0-9]{2})_([0-9]{2}) ([a-z_]+)$")
VMAP_TREE_RE = re.compile(r"^([0-9]{4})\.vmtree$")
VMAP_TILE_RE = re.compile(r"^([0-9]{4})_([0-9]{2})_([0-9]{2})\.vmtile$")
MAP_TILE_RE = re.compile(r"^([0-9]{4})_([0-9]{2})_([0-9]{2})\.map$")
MMAP_TILE_RE = re.compile(r"^([0-9]{4})_([0-9]{2})_([0-9]{2})\.mmtile$")
SKIP_SIDECAR = "dbc/mmap-generator-skips.txt"
WMO_SIDECAR = "dbc/mmap-global-wmo-map-ids.txt"
REPLAY_SIDECAR = "dbc/mmap-skip-replay.json"
RECEIPT_SIDECAR = "dbc/mmap-coverage-receipt.json"
VMAP_MAGIC = b"VMAP_4.3"
V9_SIZE = 129
V8_SIZE = 128
H_H = (0x1111, 0x2222, 0x4444, 0x8888)
H_V = (0x000F, 0x00F0, 0x0F00, 0xF000)
MOD_HAS_BOUND = 1 << 2
PORTIONS = (
    ("ENTIRE", (0, 0)),
    ("LEFT", (1, 0)),
    ("RIGHT", (-1, 0)),
    ("TOP", (0, 1)),
    ("BOTTOM", (0, -1)),
)
DEFAULT_CONFIG = {
    "maxAngle": None,
    "maxAngleNotSteep": None,
    "skipLiquid": False,
    "skipContinents": False,
    "skipJunkMaps": True,
    "skipBattlegrounds": False,
    "skipArenas": False,
    "skipDungeons": False,
    "skipTransports": False,
    "bigBaseUnit": False,
    "offMeshInput": None,
    "output": "mmaps",
}


class ReceiptError(Exception):
    pass


def fail(message):
    raise ReceiptError(message)


def canonical_json(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"))


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    digest = hashlib.sha256()
    try:
        with open(path, "rb") as handle:
            for chunk in iter(lambda: handle.read(1 << 20), b""):
                digest.update(chunk)
    except OSError as exc:
        fail(f"INPUT_READ_FAILED {path}: {exc}")
    return digest.hexdigest()


def is_hex64(text):
    return (isinstance(text, str) and len(text) == 64 and
            all(c in "0123456789abcdef" for c in text))


def read_regular(path, limit=64 * 1024 * 1024):
    try:
        st = path.lstat()
    except OSError:
        return None
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        fail(f"UNSAFE_FILE {path}")
    if st.st_size > limit:
        fail(f"FILE_TOO_LARGE {path}")
    try:
        return path.read_bytes()
    except OSError as exc:
        fail(f"READ_FAILED {path}: {exc}")


def scan_tiles(root, regex, axes, issues):
    try:
        st = root.lstat()
    except OSError:
        issues.append(f"MISSING_TILE_DIR {root.name}")
        return set()
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
        issues.append(f"INVALID_TILE_DIR {root.name}")
        return set()
    tiles = set()
    for entry in sorted(os.scandir(root), key=lambda e: e.name):
        try:
            est = entry.stat(follow_symlinks=False)
        except OSError:
            issues.append(f"SCAN_FAILED {entry.name}")
            continue
        if stat.S_ISLNK(est.st_mode):
            issues.append(f"SYMLINK_IN_TILES {entry.name}")
            continue
        match = regex.fullmatch(entry.name)
        if not match:
            continue
        if not stat.S_ISREG(est.st_mode) or est.st_size == 0:
            issues.append(f"NONREGULAR_OR_EMPTY {entry.name}")
            continue
        map_id, first, second = (int(match.group(i)) for i in (1, 2, 3))
        if map_id < 0 or first >= 64 or second >= 64:
            issues.append(f"INVALID_TILE {entry.name}")
            continue
        if axes == "yx":
            y, x = first, second
        else:
            x, y = first, second
        tiles.add((map_id, y, x))
    return tiles


def scan_vmtrees(root, issues):
    trees = set()
    try:
        entries = sorted(os.scandir(root), key=lambda e: e.name)
    except OSError:
        issues.append("VMAP_TREE_SCAN_FAILED")
        return trees
    for entry in entries:
        match = VMAP_TREE_RE.fullmatch(entry.name)
        if not match:
            continue
        try:
            est = entry.stat(follow_symlinks=False)
        except OSError:
            issues.append(f"VMAP_TREE_STAT_FAILED {entry.name}")
            continue
        if stat.S_ISLNK(est.st_mode) or not stat.S_ISREG(est.st_mode):
            issues.append(f"UNSAFE_VMAP_TREE {entry.name}")
            continue
        if est.st_size == 0:
            issues.append(f"EMPTY_VMAP_TREE {entry.name}")
            continue
        trees.add(int(match.group(1)))
    return trees


def parse_skip_lines(text, issues):
    skips = {}
    for lineno, raw in enumerate(text.splitlines(), 1):
        line = raw.strip()
        if not line:
            continue
        match = SKIP_RE.fullmatch(line)
        if not match:
            issues.append(f"INVALID_SKIP_LINE line={lineno}")
            continue
        map_id, y, x = (int(match.group(i)) for i in (1, 2, 3))
        if (not line.startswith(f"{map_id:04d}_{y:02d}_{x:02d} ") or
                x >= 64 or y >= 64):
            issues.append(f"INVALID_SKIP_LINE line={lineno}")
            continue
        reason = match.group(4)
        if reason not in ALLOWED_REASONS:
            issues.append(f"INVALID_SKIP_REASON {line}")
            continue
        tile = (map_id, y, x)
        if tile in skips:
            issues.append(f"DUPLICATE_SKIP {line}")
            continue
        skips[tile] = reason
    return skips


def parse_wmo_ids(text, issues):
    ids = set()
    for lineno, raw in enumerate(text.splitlines(), 1):
        line = raw.strip()
        if not line:
            continue
        if not line.isdigit():
            issues.append(f"INVALID_WMO_ID line={lineno}")
            continue
        map_id = int(line)
        if map_id <= 0 or line != f"{map_id:04d}" or map_id in ids:
            issues.append(f"INVALID_WMO_ID line={lineno}")
            continue
        ids.add(map_id)
    return ids


def map_path(data_dir, tile):
    map_id, y, x = tile
    return data_dir / "maps" / f"{map_id:04d}_{y:02d}_{x:02d}.map"


def vmap_path(data_dir, tile):
    map_id, y, x = tile
    return data_dir / "vmaps" / f"{map_id:04d}_{x:02d}_{y:02d}.vmtile"


def vmtree_path(data_dir, map_id):
    return data_dir / "vmaps" / f"{map_id:04d}.vmtree"


def parse_spawn(data, offset):
    if offset + 4 + 2 + 4 + 24 + 4 + 4 > len(data):
        fail("VMTILE_SPAWN_TRUNCATED")
    flags, = struct.unpack_from("<I", data, offset)
    offset += 4
    offset += 2 + 4 + 12 + 12 + 4
    if flags & MOD_HAS_BOUND:
        if offset + 24 > len(data):
            fail("VMTILE_BOUND_TRUNCATED")
        offset += 24
    if offset + 4 > len(data):
        fail("VMTILE_NAME_LEN_TRUNCATED")
    name_len, = struct.unpack_from("<I", data, offset)
    offset += 4
    if name_len > 500 or offset + name_len > len(data):
        fail("VMTILE_NAME_INVALID")
    name = data[offset:offset + name_len]
    try:
        name = name.decode("ascii")
    except UnicodeDecodeError:
        fail("VMTILE_NAME_ENCODING")
    return offset + name_len, name


def parse_vmtile(data):
    if len(data) < 12 or data[:8] != VMAP_MAGIC:
        fail("VMTILE_HEADER_INVALID")
    num_spawns, = struct.unpack_from("<I", data, 8)
    if num_spawns > 100000:
        fail("VMTILE_SPAWN_COUNT_INVALID")
    offset = 12
    names = []
    for _ in range(num_spawns):
        offset, name = parse_spawn(data, offset)
        if offset + 4 > len(data):
            fail("VMTILE_NODE_REF_TRUNCATED")
        offset += 4
        names.append(name)
    return names


def parse_vmtree_models(data):
    if len(data) < 9 or data[:8] != VMAP_MAGIC:
        fail("VMTREE_HEADER_INVALID")
    tiled = data[8]
    if tiled != 0:
        return []
    pos = data.find(b"GOBJ", 9)
    if pos < 0:
        return []
    try:
        _, name = parse_spawn(data, pos + 4)
    except ReceiptError:
        return []
    return [name]


class MapCache:
    def __init__(self, data_dir):
        self.data_dir = Path(data_dir)
        self.cache = {}

    def get(self, tile):
        if tile in self.cache:
            return self.cache[tile]
        path = map_path(self.data_dir, tile)
        data = None
        if path.exists() or path.is_symlink():
            data = read_regular(path)
        if data is None:
            result = {"exists": False}
            self.cache[tile] = result
            return result
        result = {"exists": True, "raw": data}
        if len(data) < 44:
            result["short"] = True
            self.cache[tile] = result
            return result
        magic, version, build, _, _, height_off, height_size, liquid_off, \
            liquid_size, holes_off, holes_size = struct.unpack_from("<11I", data, 0)
        result.update({
            "build": build,
            "have_terrain": False,
            "have_liquid": False,
            "terrain_ok": False,
            "liquid_ok": False,
            "holes": [0] * 256,
            "liquid_flags": [0] * 256,
            "usable_liquid_cells": 0,
        })
        if height_off and height_size >= 8 and height_off + 16 <= len(data):
            _, flags = struct.unpack_from("<II", data, height_off)
            result["have_terrain"] = not (flags & 1)
            if result["have_terrain"]:
                count = V9_SIZE * V9_SIZE + V8_SIZE * V8_SIZE
                unit = 1 if flags & 4 else 2 if flags & 2 else 4
                result["terrain_ok"] = height_off + 16 + count * unit <= len(data)
        if (holes_off and holes_size and holes_size >= 512 and
                holes_off + holes_size <= len(data)):
            result["holes"] = list(struct.unpack_from("<256H", data, holes_off))
        result["have_liquid"] = bool(liquid_off and liquid_size)
        if (result["have_liquid"] and liquid_off and
                liquid_off + 16 <= len(data)):
            lflags, lf, _, _, _, _, _, _ = struct.unpack_from(
                "<BBHBBBBf", data, liquid_off + 4)
            if lflags & 1:
                result["liquid_flags"] = [lf] * 256
                result["liquid_ok"] = True
            elif liquid_off + 16 + 768 <= len(data):
                result["liquid_flags"] = list(
                    struct.unpack_from("<256B", data, liquid_off + 16 + 512))
                result["liquid_ok"] = True
            result["usable_liquid_cells"] = sum(
                1 for value in result["liquid_flags"] if value in (1, 2, 4, 8))
        self.cache[tile] = result
        return result


def is_hole(holes, square):
    row = square // 128
    col = square % 128
    cell_row = row // 8
    cell_col = col // 8
    hole_row = (row % 8) // 2
    hole_col = (col % 8) // 2
    return bool(holes[cell_row * 16 + cell_col] &
                H_H[hole_col] & H_V[hole_row])


def portion_squares(portion):
    if portion == "ENTIRE":
        return range(16384)
    if portion == "LEFT":
        return range(0, 16385 - 128, 128)
    if portion == "RIGHT":
        return range(127, 16384, 128)
    if portion == "TOP":
        return range(0, 128)
    return range(16256, 16384)


def portion_has_triangle(map_cache, tile, portion):
    info = map_cache.get(tile)
    if not info.get("exists") or info.get("short"):
        return False
    usable = info.get("usable_liquid_cells", 0) > 0
    if usable:
        return True
    if not info.get("have_terrain") or not info.get("terrain_ok"):
        return False
    holes = info["holes"]
    liquid_ok = info.get("have_liquid") and info.get("liquid_ok")
    flags = info["liquid_flags"]
    for square in portion_squares(portion):
        if is_hole(holes, square):
            continue
        flag = flags[(square // 128) // 8 * 16 + (square % 128) // 8] \
            if liquid_ok else 0
        if flag != 16:
            return True
    return False


def raw_geometry_triangle(map_cache, tile):
    return portion_has_triangle(map_cache, tile, "ENTIRE")


def tile_has_raw_triangles(map_cache, tile):
    if not raw_geometry_triangle(map_cache, tile):
        return False
    map_id, y, x = tile
    for portion, (dx, dy) in PORTIONS:
        if portion_has_triangle(map_cache, (map_id, y + dy, x + dx), portion):
            return True
    return False


def cached_sha256(path, cache):
    key = str(path)
    if key not in cache:
        cache[key] = sha256_file(path)
    return cache[key]


def collect_input_hashes(data_dir, map_cache, tile, sha_cache):
    map_id, y, x = tile
    entries = []
    for py, px in ((y, x), (y, x + 1), (y, x - 1), (y + 1, x), (y - 1, x)):
        if py < 0 or py >= 64 or px < 0 or px >= 64:
            continue
        path = data_dir / "maps" / f"{map_id:04d}_{py:02d}_{px:02d}.map"
        if path.exists() or path.is_symlink():
            entries.append((f"maps/{path.name}", cached_sha256(path, sha_cache)))
    tree = vmtree_path(data_dir, map_id)
    if tree.exists() or tree.is_symlink():
        tree_data = read_regular(tree)
        entries.append(("vmaps/%s" % tree.name, sha256_bytes(tree_data)))
        for model in parse_vmtree_models(tree_data):
            normalized = model.replace("\\", "/")
            model_path = data_dir / "vmaps" / (normalized + ".vmo")
            if model_path.exists() or model_path.is_symlink():
                entries.append(("vmaps/%s" % model_path.name,
                                cached_sha256(model_path, sha_cache)))
    vmtile = vmap_path(data_dir, tile)
    if vmtile.exists() or vmtile.is_symlink():
        data = read_regular(vmtile)
        entries.append(("vmaps/%s" % vmtile.name, sha256_bytes(data)))
        for model in parse_vmtile(data):
            normalized = model.replace("\\", "/")
            model_path = data_dir / "vmaps" / (normalized + ".vmo")
            if model_path.exists() or model_path.is_symlink():
                entries.append(("vmaps/%s" % model_path.name,
                                cached_sha256(model_path, sha_cache)))
    entries.sort()
    return sha256_bytes(canonical_json(entries).encode("utf-8"))


def load_replay(path, build, generator_sha, config_sha, issues):
    data = read_regular(path, 16 * 1024 * 1024)
    if data is None:
        issues.append("REPLAY_EVIDENCE_MISSING")
        return None
    try:
        obj = json.loads(data.decode("utf-8"))
    except (UnicodeError, json.JSONDecodeError):
        issues.append("REPLAY_EVIDENCE_INVALID")
        return None
    if not isinstance(obj, dict) or set(obj.keys()) != REPLAY_KEYS:
        issues.append("REPLAY_EVIDENCE_INVALID")
        return None
    if (obj.get("schema") != REPLAY_SCHEMA or obj.get("build") != build or
            obj.get("generator_sha256") != generator_sha or
            obj.get("config_sha256") != config_sha):
        issues.append("REPLAY_EVIDENCE_BINDING_MISMATCH")
        return None
    if not isinstance(obj.get("entries"), list):
        issues.append("REPLAY_EVIDENCE_INVALID")
        return None
    result = {}
    previous = None
    for entry in obj["entries"]:
        if not isinstance(entry, dict) or set(entry.keys()) != REPLAY_ENTRY_KEYS:
            issues.append("REPLAY_EVIDENCE_INVALID")
            return None
        tile_label = entry.get("tile")
        reason = entry.get("reason")
        if (not isinstance(tile_label, str) or not isinstance(reason, str) or
                reason not in ALLOWED_REASONS or
                entry.get("exit_code") != 0 or entry.get("mmtiles") != 0 or
                entry.get("skip_line") != f"{tile_label} {reason}"):
            issues.append("REPLAY_EVIDENCE_INVALID")
            return None
        match = re.fullmatch(r"([0-9]{4})_([0-9]{2})_([0-9]{2})", tile_label)
        if not match:
            issues.append("REPLAY_EVIDENCE_INVALID")
            return None
        tile = tuple(int(match.group(i)) for i in (1, 2, 3))
        if tile_label != f"{tile[0]:04d}_{tile[1]:02d}_{tile[2]:02d}":
            issues.append("REPLAY_EVIDENCE_INVALID")
            return None
        if previous is not None and not (previous < tile):
            issues.append("REPLAY_EVIDENCE_ORDER_OR_DUPLICATE")
            return None
        previous = tile
        result[tile] = reason
    return result


def build_model(data_dir, issues, build=None, generator_sha=None, config_sha=None,
                replay_path=None):
    data_dir = Path(data_dir)
    maps = scan_tiles(data_dir / "maps", MAP_TILE_RE, "yx", issues)
    mmaps = scan_tiles(data_dir / "mmaps", MMAP_TILE_RE, "yx", issues)
    vmaps = scan_tiles(data_dir / "vmaps", VMAP_TILE_RE, "xy", issues)
    trees = scan_vmtrees(data_dir / "vmaps", issues)
    skip_path = data_dir / SKIP_SIDECAR
    wmo_path = data_dir / WMO_SIDECAR
    skip_text = read_regular(skip_path)
    wmo_text = read_regular(wmo_path)
    if skip_text is None:
        issues.append("SKIP_SIDECAR_MISSING")
        skips = {}
    else:
        skips = parse_skip_lines(skip_text.decode("utf-8", "strict"), issues)
    if wmo_text is None:
        issues.append("WMO_SIDECAR_MISSING")
        wmo_ids = set()
    else:
        wmo_ids = parse_wmo_ids(wmo_text.decode("utf-8", "strict"), issues)
    map_ids = {tile[0] for tile in maps}
    vmap_ids = {tile[0] for tile in vmaps}
    derived_wmo = trees - map_ids
    if derived_wmo != (trees - vmap_ids):
        issues.append("VMAP_TREE_AND_VMAP_ID_SETS_DISAGREE")
    if wmo_text is not None and wmo_ids != derived_wmo:
        issues.append("WMO_SIDECAR_DERIVATION_MISMATCH")
    if wmo_ids & map_ids or wmo_ids & vmap_ids:
        issues.append("WMO_IDS_OVERLAP_TERRAIN")
    conflicts = set(skips) & mmaps
    if conflicts:
        issues.append(f"SKIP_MMAP_CONFLICT count={len(conflicts)}")
    missing = maps - mmaps - set(skips)
    if missing:
        issues.append(f"MISSING_MMAP_TILES count={len(missing)}")
    extra_mm = mmaps - maps - {tile for tile in mmaps if tile[0] in wmo_ids}
    if extra_mm:
        issues.append(f"EXTRA_MMAP_TILES count={len(extra_mm)}")
    extra_vm = vmaps - maps
    if extra_vm:
        issues.append(f"EXTRA_VMAP_TILES count={len(extra_vm)}")
    outside = {tile for tile in skips if tile not in maps}
    for tile in sorted(outside):
        if tile[0] not in derived_wmo:
            issues.append(f"SKIP_OUTSIDE_GLOBAL_WMO {tile}")
    if build is None:
        issue_builds = set()
        cache_check = MapCache(data_dir)
        for tile in maps:
            info = cache_check.get(tile)
            if info.get("exists") and "build" in info:
                issue_builds.add(info["build"])
        if len(issue_builds) != 1:
            issues.append(f"MIXED_OR_UNKNOWN_MAP_BUILD {sorted(issue_builds)}")
            build = next(iter(issue_builds), None)
        else:
            build = next(iter(issue_builds))
    replay = None
    if generator_sha is not None and config_sha is not None:
        if replay_path is None:
            replay_path = data_dir / REPLAY_SIDECAR
        replay = load_replay(Path(replay_path), build, generator_sha,
                             config_sha, issues)
    if replay is None:
        replay = {}
    map_cache = MapCache(data_dir)
    sha_cache = {}
    proofs = []
    counts = {
        "maps": len(maps), "mmaps": len(mmaps), "vmaps": len(vmaps),
        "vmtrees": len(trees), "global_wmo_ids": len(derived_wmo),
        "skips": len(skips), "skips_in_maps": len(set(skips) & maps),
        "skips_outside_global": len(outside),
        "proof_no_geometry": 0, "proof_zero_geometry": 0,
        "proof_recast_filtered": 0, "proof_outside_global": 0,
        "replay_entries": len(replay),
    }
    used_replay = set()
    if not issues:
        for tile, reason in sorted(skips.items()):
            if tile not in maps:
                if tile[0] not in derived_wmo:
                    continue
                if replay.get(tile) != reason:
                    issues.append(f"MISSING_REPLAY_PROOF {tile}")
                    continue
                used_replay.add(tile)
                proof = "outside_global_wmo"
                counts["proof_outside_global"] += 1
            else:
                if reason == "no_data":
                    info = map_cache.get(tile)
                    vmtile = vmap_path(data_dir, tile)
                    try:
                        has_vmap = (vmtile.exists() or vmtile.is_symlink()) and (
                            len(parse_vmtile(read_regular(vmtile))) > 0)
                    except ReceiptError:
                        issues.append(f"VMTILE_INVALID {tile}")
                        continue
                    if (not info.get("exists") or
                            info.get("have_terrain") or
                            info.get("have_liquid") or has_vmap):
                        issues.append(f"NO_DATA_PROOF_FAILED {tile}")
                        continue
                    proof = "no_geometry"
                    counts["proof_no_geometry"] += 1
                elif reason == "no_vertices":
                    vmtile = vmap_path(data_dir, tile)
                    spawn_names = []
                    if vmtile.exists() or vmtile.is_symlink():
                        try:
                            spawn_names = parse_vmtile(read_regular(vmtile))
                        except ReceiptError:
                            issues.append(f"VMTILE_INVALID {tile}")
                            continue
                    raw_tri = tile_has_raw_triangles(map_cache, tile)
                    if not spawn_names and not raw_tri:
                        proof = "zero_geometry"
                        counts["proof_zero_geometry"] += 1
                    elif replay.get(tile) == reason:
                        used_replay.add(tile)
                        proof = "recast_filtered"
                        counts["proof_recast_filtered"] += 1
                    else:
                        issues.append(f"NO_VERTICES_PROOF_FAILED {tile}")
                        continue
                else:
                    if replay.get(tile) == reason:
                        used_replay.add(tile)
                        proof = "replay_filtered"
                    else:
                        issues.append(f"UNPROVEN_SKIP_REASON {tile} {reason}")
                        continue
                    counts["proof_recast_filtered"] += 1
            input_sha = collect_input_hashes(data_dir, map_cache, tile,
                                             sha_cache)
            label = f"{tile[0]:04d}_{tile[1]:02d}_{tile[2]:02d}"
            proofs.append({
                "tile": label, "reason": reason, "proof": proof,
                "input_sha256": input_sha,
            })
    unused_replay = set(replay) - used_replay
    if replay and unused_replay:
        issues.append(f"UNUSED_REPLAY_ENTRIES count={len(unused_replay)}")
    proof_root = sha256_bytes(
        "".join(canonical_json(item) + "\n" for item in proofs).encode("utf-8"))
    return {
        "issues": issues, "build": build, "maps": maps, "mmaps": mmaps,
        "vmaps": vmaps, "trees": trees, "wmo_ids": wmo_ids,
        "derived_wmo": derived_wmo, "skips": skips, "replay": replay,
        "proof_root": proof_root, "counts": counts,
        "skip_report_sha256": sha256_bytes(skip_text) if skip_text is not None else None,
        "wmo_ids_sha256": sha256_bytes(wmo_text) if wmo_text is not None else None,
        "replay_evidence_sha256": (sha256_file(Path(replay_path))
                                   if replay_path is not None and
                                   Path(replay_path).is_file() else None),
        "proofs": proofs,
    }


def config_hash(config):
    return sha256_bytes(canonical_json(config).encode("utf-8"))


def validate_receipt_shape(receipt):
    if not isinstance(receipt, dict) or set(receipt.keys()) != RECEIPT_KEYS:
        fail("RECEIPT_INVALID")
    if receipt.get("schema") != SCHEMA:
        fail("RECEIPT_SCHEMA_INVALID")
    if not isinstance(receipt.get("build"), int) or receipt["build"] <= 0:
        fail("RECEIPT_BUILD_INVALID")
    for key in ("generator_sha256", "config_sha256", "skip_report_sha256",
                "wmo_ids_sha256", "replay_evidence_sha256", "proof_root"):
        if not is_hex64(receipt.get(key)):
            fail(f"RECEIPT_HASH_INVALID {key}")
    counts = receipt.get("counts")
    if not isinstance(counts, dict) or set(counts.keys()) != COUNT_KEYS:
        fail("RECEIPT_COUNTS_INVALID")
    for key, value in counts.items():
        if not isinstance(value, int) or value < 0:
            fail(f"RECEIPT_COUNTS_INVALID {key}")
    if (counts["proof_no_geometry"] + counts["proof_zero_geometry"] +
            counts["proof_recast_filtered"] + counts["proof_outside_global"] !=
            counts["skips"]):
        fail("RECEIPT_PROOF_SUM_INVALID")
    if counts["skips_in_maps"] + counts["skips_outside_global"] != counts["skips"]:
        fail("RECEIPT_SKIP_SUM_INVALID")
    return counts


def verify_receipt(data_dir, receipt_path=None, full=False,
                   generator_sha=None, config_sha=None, replay_path=None):
    data_dir = Path(data_dir)
    if receipt_path is None:
        receipt_path = data_dir / RECEIPT_SIDECAR
    raw = read_regular(receipt_path, 4 * 1024 * 1024)
    if raw is None:
        fail("RECEIPT_MISSING")
    try:
        receipt = json.loads(raw.decode("utf-8"))
    except (UnicodeError, json.JSONDecodeError):
        fail("RECEIPT_INVALID")
    counts = validate_receipt_shape(receipt)
    issues = []
    model = build_model(
        data_dir, issues, build=receipt["build"],
        generator_sha=receipt["generator_sha256"],
        config_sha=receipt["config_sha256"],
        replay_path=replay_path if replay_path is not None else
        data_dir / REPLAY_SIDECAR)
    if issues:
        fail(f"RECEIPT_INPUT_INVALID {issues[0]}")
    if model["skip_report_sha256"] != receipt["skip_report_sha256"]:
        fail("RECEIPT_SKIP_HASH_MISMATCH")
    if model["wmo_ids_sha256"] != receipt["wmo_ids_sha256"]:
        fail("RECEIPT_WMO_HASH_MISMATCH")
    if model["replay_evidence_sha256"] != receipt["replay_evidence_sha256"]:
        fail("RECEIPT_REPLAY_HASH_MISMATCH")
    if model["counts"] != counts:
        fail("RECEIPT_COUNTS_MISMATCH")
    if full and model["proof_root"] != receipt["proof_root"]:
        fail("RECEIPT_PROOF_ROOT_MISMATCH")
    if generator_sha is not None and receipt["generator_sha256"] != generator_sha:
        fail("RECEIPT_GENERATOR_MISMATCH")
    if config_sha is not None and receipt["config_sha256"] != config_sha:
        fail("RECEIPT_CONFIG_MISMATCH")
    return receipt


def generate(data_dir, output, build, generator_sha, config_sha,
             replay_path=None, config=None):
    issues = []
    model = build_model(data_dir, issues, build=build,
                        generator_sha=generator_sha,
                        config_sha=config_sha, replay_path=replay_path)
    if issues:
        fail(f"GENERATE_FAILED {issues[0]}")
    receipt = {
        "schema": SCHEMA,
        "build": build,
        "generator_sha256": generator_sha,
        "config_sha256": config_sha,
        "skip_report_sha256": model["skip_report_sha256"],
        "wmo_ids_sha256": model["wmo_ids_sha256"],
        "replay_evidence_sha256": model["replay_evidence_sha256"],
        "proof_root": model["proof_root"],
        "counts": model["counts"],
    }
    validate_receipt_shape(receipt)
    output = Path(output)
    output.parent.mkdir(parents=True, exist_ok=True)
    tmp = output.parent / (output.name + ".tmp")
    tmp.write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n",
                   encoding="utf-8")
    os.replace(tmp, output)
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    gen = sub.add_parser("generate")
    gen.add_argument("--data-dir", required=True)
    gen.add_argument("--output")
    gen.add_argument("--build", type=int, default=18414)
    gen.add_argument("--generator-sha256", required=True)
    gen.add_argument("--config-json", default=canonical_json(DEFAULT_CONFIG))
    gen.add_argument("--replay-evidence")
    ver = sub.add_parser("verify")
    ver.add_argument("--data-dir", required=True)
    ver.add_argument("--receipt")
    ver.add_argument("--replay-evidence")
    ver.add_argument("--full", action="store_true")
    ver.add_argument("--generator-sha256")
    ver.add_argument("--config-json")
    args = parser.parse_args()
    try:
        if args.command == "generate":
            try:
                config = json.loads(args.config_json)
            except json.JSONDecodeError:
                fail("CONFIG_INVALID")
            output = args.output or (Path(args.data_dir) / RECEIPT_SIDECAR)
            receipt = generate(args.data_dir, output, args.build,
                               args.generator_sha256, config_hash(config),
                               args.replay_evidence, config)
            counts = receipt["counts"]
            print(f"MMAP_COVERAGE_RECEIPT_PASS maps={counts['maps']} "
                  f"mmaps={counts['mmaps']} skips={counts['skips']} "
                  f"replay={counts['replay_entries']}")
        else:
            config_sha = None
            config = None
            if args.config_json:
                try:
                    config = json.loads(args.config_json)
                except json.JSONDecodeError:
                    fail("CONFIG_INVALID")
                config_sha = config_hash(config)
            receipt = verify_receipt(
                args.data_dir, args.receipt, args.full,
                args.generator_sha256, config_sha, args.replay_evidence)
            counts = receipt["counts"]
            print(f"MMAP_COVERAGE_RECEIPT_VERIFY_PASS maps={counts['maps']} "
                  f"mmaps={counts['mmaps']} skips={counts['skips']} "
                  f"full={'yes' if args.full else 'no'}")
    except ReceiptError as exc:
        print(f"MMAP_COVERAGE_RECEIPT_FAIL {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
