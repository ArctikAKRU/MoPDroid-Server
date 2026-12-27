#!/usr/bin/env python3
"""Deterministic WDT/ADT/extracted-terrain completeness audit."""
import argparse
import errno
import json
import os
import re
import stat
import struct
import sys
import tempfile
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
import terrain_coverage_check as coverage  # noqa: E402

AUDIT_SCHEMA = "loa-terrain-audit/v1"
EXCLUSIONS_SCHEMA = "loa-terrain-exclusions/v1"
TILE_NAME_RE = coverage.TILE_NAME_RE
MAP_NAME_RE = coverage.MAP_NAME_RE
REQUIRED_TILE_RE = re.compile(r"^([0-9]+):([0-9]{1,3}):([0-9]{1,3})$")
ALLOWED_EXCLUSION_KINDS = {"unused_map", "global_wmo_only", "unused_tile"}


class AuditError(Exception):
    pass


def err_label(exc):
    name = errno.errorcode.get(exc.errno) if exc.errno is not None else None
    return name or "IO_ERROR"


class Issue(Exception):
    def __init__(self, category, kind, detail, **fields):
        super().__init__(detail)
        self.entry = {"kind": kind, "detail": detail, **fields}
        self.category = category


def emit_issue(issues, issue):
    issues[issue.category].append(issue.entry)


def ensure_no_symlink_components(root, path, label):
    try:
        rel = path.relative_to(root)
    except ValueError as exc:
        raise Issue("invalid", "path_escape", f"{label}: outside root", path=label) from exc
    current = root
    last_index = len(rel.parts) - 1
    for index, part in enumerate(rel.parts):
        current = current / part
        try:
            st = current.lstat()
        except FileNotFoundError:
            return
        except OSError as exc:
            if exc.errno == errno.ENOTDIR:
                raise Issue("invalid", "not_directory", f"{label}: {err_label(exc)}",
                            path=label) from exc
            raise Issue("unreadable", "stat_failed", f"{label}: {err_label(exc)}",
                        path=label) from exc
        if stat.S_ISLNK(st.st_mode):
            kind = "symlink" if index == last_index else "symlink_component"
            raise Issue("invalid", kind, f"{label}: symlink path component", path=label)


def locate_file(root, map_name, filename, label):
    found = []
    for base in (root / map_name, root / "World" / "Maps" / map_name):
        candidate = base / filename
        try:
            candidate.lstat()
            found.append(candidate)
        except FileNotFoundError:
            continue
        except OSError as exc:
            if exc.errno == errno.ENOTDIR:
                raise Issue("invalid", "not_directory", f"{label}: {err_label(exc)}",
                            path=label) from exc
            raise Issue("unreadable", "stat_failed", f"{label}: {err_label(exc)}",
                        path=label) from exc
    if len(found) > 1:
        raise Issue("invalid", "duplicate_source", f"{label}: present in both layouts",
                    path=label)
    if not found:
        return None
    ensure_no_symlink_components(root, found[0], label)
    return found[0]


def read_regular(path, label):
    try:
        st = path.lstat()
    except FileNotFoundError as exc:
        raise Issue("missing", "file_missing", f"{label}: disappeared", path=label) from exc
    except OSError as exc:
        if exc.errno == errno.ENOTDIR:
            raise Issue("invalid", "not_directory", f"{label}: {err_label(exc)}",
                        path=label) from exc
        raise Issue("unreadable", "stat_failed", f"{label}: {err_label(exc)}",
                    path=label) from exc
    if stat.S_ISLNK(st.st_mode):
        raise Issue("invalid", "symlink", f"{label}: symlink", path=label)
    if not stat.S_ISREG(st.st_mode):
        raise Issue("invalid", "not_regular", f"{label}: not a regular file", path=label)
    if st.st_size == 0:
        raise Issue("invalid", "empty_file", f"{label}: empty", path=label)
    try:
        return path.read_bytes()
    except OSError as exc:
        raise Issue("unreadable", "read_failed", f"{label}: {err_label(exc)}",
                    path=label) from exc


def parse_wdt(path, label):
    data = read_regular(path, label)
    offset = 0
    version = None
    orientation = None
    active = []
    wmo_nonempty = False
    main_found = False
    seen_chunks = set()
    chunks = 0
    while offset < len(data):
        if offset + 8 > len(data):
            raise Issue("invalid", "wdt_truncated", f"{label}: truncated chunk header",
                        path=label)
        fourcc = data[offset:offset + 4]
        size = struct.unpack_from("<I", data, offset + 4)[0]
        offset += 8
        if offset + size > len(data):
            raise Issue("invalid", "wdt_chunk_bounds", f"{label}: chunk out of bounds",
                        path=label)
        chunk = data[offset:offset + size]
        known = coverage.WDT_MAGIC_KINDS.get(fourcc)
        kind = None
        if known is not None:
            kind, reversed_order = known
            if orientation is None:
                orientation = reversed_order
            elif orientation != reversed_order:
                raise Issue("invalid", "wdt_magic_order", f"{label}: mixed chunk byte order",
                            path=label)
            if kind in seen_chunks:
                raise Issue("invalid", "wdt_duplicate_chunk",
                            f"{label}: duplicate {kind} chunk", path=label)
            seen_chunks.add(kind)
        if kind == "MVER":
            if size != 4:
                raise Issue("invalid", "wdt_version_size", f"{label}: MVER size",
                            path=label)
            version = struct.unpack_from("<I", chunk, 0)[0]
        elif kind == "MAIN":
            if size != 64 * 64 * 8:
                raise Issue("invalid", "wdt_main_size", f"{label}: MAIN size {size}",
                            path=label)
            main_found = True
            for y in range(64):
                for x in range(64):
                    flags = struct.unpack_from("<I", chunk, (y * 64 + x) * 8)[0]
                    if flags & 0x1:
                        active.append((x, y))
        elif kind == "MWMO":
            if any(byte != 0 for byte in chunk):
                wmo_nonempty = True
        chunks += 1
        offset += size
    if version is None:
        raise Issue("invalid", "wdt_no_version", f"{label}: missing MVER", path=label)
    if version != 18:
        raise Issue("invalid", "wdt_version", f"{label}: version {version}",
                    path=label, version=version)
    if not main_found:
        raise Issue("invalid", "wdt_no_main", f"{label}: missing MAIN", path=label)
    if chunks < 2:
        raise Issue("invalid", "wdt_structure", f"{label}: too few chunks", path=label)
    return {"active": sorted(set(active)), "wmo_nonempty": wmo_nonempty}


def parse_adt(path, label):
    try:
        st = path.lstat()
    except FileNotFoundError as exc:
        raise Issue("missing", "file_missing", f"{label}: disappeared", path=label) from exc
    except OSError as exc:
        if exc.errno == errno.ENOTDIR:
            raise Issue("invalid", "not_directory", f"{label}: {err_label(exc)}",
                        path=label) from exc
        raise Issue("unreadable", "stat_failed", f"{label}: {err_label(exc)}",
                    path=label) from exc
    if stat.S_ISLNK(st.st_mode):
        raise Issue("invalid", "symlink", f"{label}: symlink", path=label)
    if not stat.S_ISREG(st.st_mode):
        raise Issue("invalid", "not_regular", f"{label}: not a regular file", path=label)
    if st.st_size < 12 + 8 + 64:
        raise Issue("invalid", "adt_truncated", f"{label}: too short", path=label)
    try:
        with path.open("rb") as handle:
            head = handle.read(12)
            if len(head) != 12:
                raise Issue("invalid", "adt_truncated", f"{label}: short MVER", path=label)
            magic = head[:4]
            if magic not in (b"MVER", b"REVM"):
                raise Issue("invalid", "adt_no_version", f"{label}: missing MVER", path=label)
            reversed_order = magic == b"REVM"
            size = struct.unpack_from("<I", head, 4)[0]
            if size != 4:
                raise Issue("invalid", "adt_version_size", f"{label}: MVER size", path=label)
            version = struct.unpack_from("<I", head, 8)[0]
            if version != 18:
                raise Issue("invalid", "adt_version", f"{label}: version {version}",
                            path=label, version=version)
            mhdr = handle.read(8)
            if len(mhdr) != 8:
                raise Issue("invalid", "adt_truncated", f"{label}: short MHDR header",
                            path=label)
            expected = b"RDHM" if reversed_order else b"MHDR"
            if mhdr[:4] != expected:
                raise Issue("invalid", "adt_structure", f"{label}: missing MHDR after MVER",
                            path=label)
            mhdr_size = struct.unpack_from("<I", mhdr, 4)[0]
            if mhdr_size != 64 or 12 + 8 + mhdr_size > st.st_size:
                raise Issue("invalid", "adt_structure", f"{label}: invalid MHDR size",
                            path=label)
    except Issue:
        raise
    except OSError as exc:
        raise Issue("unreadable", "read_failed", f"{label}: {err_label(exc)}",
                    path=label) from exc
    return {"version": 18}


def _unique_json_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID duplicate-json-key")
        result[key] = value
    return result


def load_exclusions(path):
    if path is None:
        return {}, {}, set()
    try:
        obj = json.loads(Path(path).read_text(encoding="utf-8"),
                         object_pairs_hook=_unique_json_object)
    except AuditError:
        raise
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise AuditError(f"TERRAIN_AUDIT_EXCLUSIONS_INVALID {exc}") from exc
    if not isinstance(obj, dict) or set(obj.keys()) != {"schema", "exclusions"}:
        raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID keys")
    if obj["schema"] != EXCLUSIONS_SCHEMA or not isinstance(obj["exclusions"], list):
        raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID schema")
    maps = {}
    tiles = {}
    invalid = set()
    for item in obj["exclusions"]:
        if not isinstance(item, dict):
            raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID entry")
        kind = item.get("kind")
        if kind not in ALLOWED_EXCLUSION_KINDS:
            raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID kind")
        allowed_fields = {"map_id", "kind", "reason", "evidence"}
        if kind == "unused_tile":
            allowed_fields.update({"x", "y"})
        if set(item.keys()) != allowed_fields:
            raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID fields")
        map_id = item.get("map_id")
        reason = item.get("reason")
        evidence = item.get("evidence")
        if (not isinstance(map_id, int) or isinstance(map_id, bool) or map_id <= 0
                or not isinstance(reason, str) or not reason.strip()
                or not isinstance(evidence, str) or not evidence.strip()):
            raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID item")
        if kind == "unused_tile":
            x = item.get("x")
            y = item.get("y")
            if (not isinstance(x, int) or isinstance(x, bool)
                    or not isinstance(y, int) or isinstance(y, bool)
                    or not 0 <= x < 64 or not 0 <= y < 64):
                raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID tile")
            key = (map_id, x, y)
            if key in tiles:
                raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID duplicate")
            tiles[key] = {"reason": reason.strip(), "evidence": evidence.strip()}
        elif kind == "unused_map":
            if map_id in maps:
                raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID duplicate")
            maps[map_id] = {"kind": kind, "reason": reason.strip(),
                            "evidence": evidence.strip()}
        else:
            if map_id in maps:
                raise AuditError("TERRAIN_AUDIT_EXCLUSIONS_INVALID duplicate")
            maps[map_id] = {"kind": kind, "reason": reason.strip(),
                            "evidence": evidence.strip()}
            invalid.add(map_id)
    return maps, tiles, invalid

def map_reference(map_id, map_name):
    return {"map_id": map_id, "map_name": map_name}


def audit(map_dbc, wdt_root, adt_root, maps_root, target_build,
          allow_build_override, exclusions_path, required_tiles):
    issues = {"missing": [], "unexpected": [], "invalid": [],
              "unreadable": [], "excluded": []}
    summary = {
        "map_dbc_records": 0,
        "wdt_present": 0,
        "wdt_missing": 0,
        "active_maps": 0,
        "wmo_only_maps": 0,
        "empty_maps": 0,
        "expected_tiles": 0,
        "present_tiles": 0,
        "adt_present_tiles": 0,
        "builds": {},
    }
    try:
        maps = coverage.parse_map_dbc(map_dbc)
    except coverage.CoverageError as exc:
        raise AuditError(str(exc)) from exc
    map_exclusions, tile_exclusions, invalid_exclusion_maps = load_exclusions(exclusions_path)
    for map_id in sorted(invalid_exclusion_maps):
        emit_issue(issues, Issue(
            "invalid", "unsupported_exclusion_kind",
            f"map {map_id}: global_wmo_only is derived from WDT; use unused_map or unused_tile",
            **map_reference(map_id, maps.get(map_id, "unknown"))))
    for map_id in sorted(set(map_exclusions) - set(maps)):
        emit_issue(issues, Issue(
            "invalid", "unknown_exclusion_map", f"map {map_id}: not in Map.dbc",
            map_id=map_id))

    summary["map_dbc_records"] = len(maps)
    expected_tiles = {}
    wdt_selected = set()
    used_map_exclusions = set()
    used_tile_exclusions = set()
    wdt_root = Path(wdt_root)
    adt_root = Path(adt_root)

    for map_id in sorted(maps):
        map_name = maps[map_id]
        ref = map_reference(map_id, map_name)
        try:
            wdt_path = locate_file(wdt_root, map_name, f"{map_name}.wdt",
                                   f"map {map_id} WDT")
        except Issue as issue:
            issue.entry.update(ref)
            emit_issue(issues, issue)
            continue
        if wdt_path is None:
            summary["wdt_missing"] += 1
            exclusion = map_exclusions.get(map_id)
            if exclusion and exclusion["kind"] in ("unused_map", "global_wmo_only"):
                if exclusion["kind"] == "global_wmo_only":
                    emit_issue(issues, Issue(
                        "invalid", "invalid_global_wmo_exclusion",
                        f"map {map_id}: no WDT to prove global-WMO-only", **ref))
                else:
                    used_map_exclusions.add(map_id)
                    emit_issue(issues, Issue(
                        "excluded", "missing_wdt",
                        f"map {map_id}: {exclusion['reason']}",
                        reason=exclusion["reason"], evidence=exclusion["evidence"],
                        **ref))
            else:
                emit_issue(issues, Issue(
                    "missing", "missing_wdt", f"map {map_id}: WDT absent", **ref))
            continue
        summary["wdt_present"] += 1
        try:
            wdt = parse_wdt(wdt_path, f"map {map_id} WDT")
        except Issue as issue:
            issue.entry.update(ref)
            issue.entry.setdefault("path", f"maps/{map_id:04d}")
            emit_issue(issues, issue)
            continue
        active = wdt["active"]
        if not active:
            if wdt["wmo_nonempty"]:
                summary["wmo_only_maps"] += 1
                emit_issue(issues, Issue(
                    "excluded", "global_wmo_only",
                    f"map {map_id}: WDT has nonempty MWMO and no active terrain tiles",
                    reason="global_wmo_only",
                    evidence="WDT contains nonempty MWMO chunk and MAIN has no active tiles",
                    **ref))
            else:
                summary["empty_maps"] += 1
                exclusion = map_exclusions.get(map_id)
                if exclusion and exclusion["kind"] == "unused_map":
                    used_map_exclusions.add(map_id)
                    emit_issue(issues, Issue(
                        "excluded", "empty_wdt_map",
                        f"map {map_id}: {exclusion['reason']}",
                        reason=exclusion["reason"], evidence=exclusion["evidence"],
                        **ref))
                else:
                    emit_issue(issues, Issue(
                        "unexpected", "empty_wdt_no_wmo",
                        f"map {map_id}: WDT has no active tiles and no MWMO", **ref))
            continue
        summary["active_maps"] += 1
        for x, y in active:
            output_rel = f"maps/{map_id:04d}_{y:02d}_{x:02d}.map"
            tile_key = (map_id, x, y)
            expected_tiles[output_rel] = (map_id, map_name, x, y)
            wdt_selected.add(tile_key)
            tile_ref = {**ref, "x": x, "y": y, "output": output_rel}
            adt_rel = f"{map_name}/{map_name}_{x:02d}_{y:02d}.adt"
            adt_path = None
            adt_locate_failed = False
            try:
                adt_path = locate_file(adt_root, map_name,
                                       f"{map_name}_{x:02d}_{y:02d}.adt",
                                       f"map {map_id} ADT {x}_{y}")
            except Issue as issue:
                issue.entry.update(tile_ref)
                emit_issue(issues, issue)
                adt_locate_failed = True
            adt_missing = adt_path is None and not adt_locate_failed
            if adt_path is not None:
                try:
                    parse_adt(adt_path, f"map {map_id} ADT {x}_{y}")
                    summary["adt_present_tiles"] += 1
                except Issue as issue:
                    issue.entry.update(tile_ref)
                    issue.entry.setdefault("path", adt_rel)
                    emit_issue(issues, issue)
            if adt_missing:
                exclusion = tile_exclusions.get(tile_key)
                if exclusion:
                    used_tile_exclusions.add(tile_key)
                    emit_issue(issues, Issue(
                        "excluded", "missing_adt",
                        f"map {map_id} tile {x},{y}: {exclusion['reason']}",
                        reason=exclusion["reason"],
                        evidence=exclusion["evidence"], **tile_ref))
                else:
                    emit_issue(issues, Issue(
                        "missing", "missing_adt",
                        f"map {map_id} tile {x},{y}: ADT absent or unreadable",
                        path=adt_rel, **tile_ref))

    maps_dir = Path(maps_root) / "maps"
    try:
        mst = maps_dir.lstat()
    except FileNotFoundError as exc:
        raise AuditError("TERRAIN_AUDIT_MAPS_MISSING maps-dir") from exc
    except OSError as exc:
        raise AuditError(f"TERRAIN_AUDIT_MAPS_UNREADABLE {err_label(exc)}") from exc
    if stat.S_ISLNK(mst.st_mode) or not stat.S_ISDIR(mst.st_mode):
        raise AuditError("TERRAIN_AUDIT_MAPS_INVALID maps-dir")
    present = {}
    try:
        entries = sorted(os.scandir(maps_dir), key=lambda item: item.name)
    except OSError as exc:
        raise AuditError(f"TERRAIN_AUDIT_MAPS_UNREADABLE {err_label(exc)}") from exc
    for entry in entries:
        rel = f"maps/{entry.name}"
        match = TILE_NAME_RE.fullmatch(entry.name)
        if not match:
            emit_issue(issues, Issue(
                "invalid", "invalid_map_name", f"{rel}: invalid tile filename",
                path=rel))
            continue
        map_id, y, x = int(match.group(1)), int(match.group(2)), int(match.group(3))
        if x >= 64 or y >= 64:
            emit_issue(issues, Issue(
                "invalid", "invalid_map_coordinate", f"{rel}: coordinate out of range",
                path=rel))
            continue
        path = Path(entry.path)
        try:
            est = entry.stat(follow_symlinks=False)
        except OSError as exc:
            emit_issue(issues, Issue(
                "unreadable", "stat_failed", f"{rel}: {err_label(exc)}", path=rel))
            continue
        if stat.S_ISLNK(est.st_mode):
            emit_issue(issues, Issue(
                "invalid", "symlink", f"{rel}: symlink", path=rel))
            continue
        if not stat.S_ISREG(est.st_mode):
            emit_issue(issues, Issue(
                "invalid", "not_regular", f"{rel}: not a regular file", path=rel))
            continue
        try:
            with path.open("rb") as handle:
                handle.read(1)
        except OSError as exc:
            emit_issue(issues, Issue(
                "unreadable", "read_failed", f"{rel}: {err_label(exc)}", path=rel))
            continue
        try:
            build = coverage.validate_map_file(path)
        except coverage.CoverageError as exc:
            emit_issue(issues, Issue(
                "invalid", "invalid_map", f"{rel}: {exc}", path=rel))
            continue
        present[rel] = build
        summary["builds"][str(build)] = summary["builds"].get(str(build), 0) + 1

    summary["expected_tiles"] = len(expected_tiles)
    summary["present_tiles"] = len(present)
    if len(summary["builds"]) > 1:
        emit_issue(issues, Issue(
            "invalid", "build_inconsistent",
            "mixed extracted map header builds: " + " ".join(
                f"{build}={summary['builds'][build]}"
                for build in sorted(summary["builds"], key=int))))

    for rel in sorted(expected_tiles):
        map_id, map_name, x, y = expected_tiles[rel]
        ref = {**map_reference(map_id, map_name), "x": x, "y": y, "output": rel}
        if rel in present:
            build = present[rel]
            if build != target_build:
                if allow_build_override:
                    issues["excluded"].append({
                        "kind": "build_override", "detail":
                        f"{rel}: build {build} recorded override to target {target_build}",
                        **ref, "build": build})
                else:
                    emit_issue(issues, Issue(
                        "invalid", "map_build_mismatch",
                        f"{rel}: header build {build} != target {target_build}",
                        build=build, **ref))
            continue
        tile_key = (map_id, x, y)
        exclusion = tile_exclusions.get(tile_key)
        if exclusion:
            used_tile_exclusions.add(tile_key)
            emit_issue(issues, Issue(
                "excluded", "missing_map",
                f"{rel}: {exclusion['reason']}",
                reason=exclusion["reason"], evidence=exclusion["evidence"], **ref))
        else:
            emit_issue(issues, Issue(
                "missing", "missing_map", f"{rel}: extracted map absent", **ref))

    for rel in sorted(set(present) - set(expected_tiles)):
        match = TILE_NAME_RE.fullmatch(rel.split("/", 1)[1])
        map_id, y, x = int(match.group(1)), int(match.group(2)), int(match.group(3))
        tile_key = (map_id, x, y)
        if tile_key in tile_exclusions:
            exclusion = tile_exclusions[tile_key]
            used_tile_exclusions.add(tile_key)
            emit_issue(issues, Issue(
                "excluded", "unexpected_map",
                f"{rel}: {exclusion['reason']}",
                map_id=map_id, map_name=maps.get(map_id, "unknown"), x=x, y=y,
                output=rel, reason=exclusion["reason"], evidence=exclusion["evidence"]))
        else:
            emit_issue(issues, Issue(
                "unexpected", "orphan_map", f"{rel}: not active in source WDT",
                map_id=map_id, map_name=maps.get(map_id, "unknown"), x=x, y=y,
                output=rel))

    for map_id in sorted(set(map_exclusions) - used_map_exclusions):
        if map_exclusions[map_id]["kind"] == "unused_map":
            emit_issue(issues, Issue(
                "invalid", "unmatched_exclusion_map",
                f"map {map_id}: unused_map exclusion for a map with active terrain",
                map_id=map_id, map_name=maps.get(map_id, "unknown")))

    for tile_key in sorted(set(tile_exclusions)):
        key_map, x, y = tile_key
        if key_map not in maps:
            emit_issue(issues, Issue(
                "invalid", "unknown_exclusion_tile",
                f"tile {key_map}:{x}:{y}: map not in Map.dbc",
                map_id=key_map, x=x, y=y))
        elif tile_key not in wdt_selected:
            emit_issue(issues, Issue(
                "invalid", "unmatched_exclusion_tile",
                f"tile {key_map}:{x}:{y}: not an active WDT tile",
                map_id=key_map, x=x, y=y))
        elif tile_key not in used_tile_exclusions:
            emit_issue(issues, Issue(
                "invalid", "stale_exclusion_tile",
                f"tile {key_map}:{x}:{y}: exclusion did not suppress a missing item",
                map_id=key_map, x=x, y=y))

    required_results = []
    for item in required_tiles:
        match = REQUIRED_TILE_RE.fullmatch(item)
        if not match:
            raise AuditError(f"TERRAIN_AUDIT_REQUIRED_INVALID {item}")
        map_id, x, y = int(match.group(1)), int(match.group(2)), int(match.group(3))
        if map_id <= 0 or not 0 <= x < 64 or not 0 <= y < 64:
            raise AuditError(f"TERRAIN_AUDIT_REQUIRED_INVALID {item}")
        output_rel = f"maps/{map_id:04d}_{y:02d}_{x:02d}.map"
        active = (map_id, x, y) in wdt_selected
        present_file = output_rel in present
        status = "pass" if active and present_file else "fail"
        if status == "fail":
            emit_issue(issues, Issue(
                "missing", "required_tile",
                f"{item}: required startup tile active={active} present={present_file}",
                map_id=map_id, map_name=maps.get(map_id, "unknown"), x=x, y=y,
                output=output_rel))
        required_results.append({
            "tile": item, "map_id": map_id, "x": x, "y": y,
            "output": output_rel, "wdt_active": active,
            "extracted_present": present_file, "status": status,
        })

    summary["issues"] = {key: len(value) for key, value in issues.items()}
    summary["required_tiles"] = required_results
    summary["build_override"] = bool(allow_build_override)
    summary["target_build"] = target_build
    def issue_sort_key(entry):
        def as_int(value):
            return value if isinstance(value, int) and not isinstance(value, bool) else -1
        return (as_int(entry.get("map_id")), as_int(entry.get("y")),
                as_int(entry.get("x")), str(entry.get("kind", "")),
                str(entry.get("detail", "")), json.dumps(entry, sort_keys=True))
    for key in ("missing", "unexpected", "invalid", "unreadable", "excluded"):
        issues[key].sort(key=issue_sort_key)
    failed = any(issues[key] for key in ("missing", "unexpected", "invalid", "unreadable"))
    return {
        "schema": AUDIT_SCHEMA,
        "result": "fail" if failed else "pass",
        "target_build": target_build,
        "summary": summary,
        "issues": issues,
    }


def write_report(path, report):
    output_path = Path(path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    text = json.dumps(report, indent=2, sort_keys=True) + "\n"
    fd, temp_name = tempfile.mkstemp(prefix=".tmp-terrain-audit-",
                                     dir=str(output_path.parent))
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


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--map-dbc", required=True)
    parser.add_argument("--wdt-root", required=True)
    parser.add_argument("--adt-root", required=True)
    parser.add_argument("--maps-root", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--target-build", type=int, default=18414)
    parser.add_argument("--allow-build-override", action="store_true")
    parser.add_argument("--exclusions")
    parser.add_argument("--required-tile", action="append", default=[])
    args = parser.parse_args(argv)
    try:
        report = audit(args.map_dbc, args.wdt_root, args.adt_root, args.maps_root,
                       args.target_build, args.allow_build_override,
                       args.exclusions, args.required_tile)
        write_report(args.output, report)
    except (AuditError, coverage.CoverageError, OSError) as exc:
        print(f"TERRAIN_AUDIT_FAIL: {exc}", file=sys.stderr)
        return 1
    counts = report["summary"]["issues"]
    marker = "TERRAIN_AUDIT_PASS" if report["result"] == "pass" else "TERRAIN_AUDIT_FAIL"
    print(f"{marker} expected={report['summary']['expected_tiles']} "
          f"present={report['summary']['present_tiles']} "
          f"missing={counts['missing']} unexpected={counts['unexpected']} "
          f"invalid={counts['invalid']} unreadable={counts['unreadable']} "
          f"excluded={counts['excluded']}")
    return 0 if report["result"] == "pass" else 1


if __name__ == "__main__":
    sys.exit(main())
