#!/usr/bin/env python3
"""Machine-readable readiness gate for the standalone server.

Checks database reachability and engine policy, applied update coverage,
staged game-data manifest/marker, placeholder maps, map/mmap/vmap tile
coverage, and loopback-only listener configuration. Exits 0 only when every
item passes or warns; any failed item makes the gate fail closed.
"""

import argparse
import hashlib
import ipaddress
import json
import os
import re
import socket
import stat
import struct
import subprocess
import sys
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
_tools_dir = str(TOOLS_DIR)
sys.path[:] = [_tools_dir] + [entry for entry in sys.path
                              if entry != _tools_dir]
import mmap_coverage_receipt as coverage_receipt  # noqa: E402
if Path(coverage_receipt.__file__).resolve().parent != TOOLS_DIR:
    raise ImportError("MMAP_COVERAGE_RECEIPT_PATH_INVALID")
GAME_MANIFEST = TOOLS_DIR / "game_data_manifest.py"
ENGINE_PROBE = TOOLS_DIR / "db-engine-probe.sh"
PLACEHOLDER_SHA256 = hashlib.sha256(b"\0" * 256).hexdigest()
TILE_RE = re.compile(r"^(\d+)_(\d+)_(\d+)\.(map|mmtile|vmtile)$")
MMAP_SKIP_RE = re.compile(
    r"^(\d{4,})_(\d{2})_(\d{2}) (no_data|no_vertices|no_polygons|no_detail_mesh)$")
MMAP_SIDECAR_LIMIT = 8 * 1024 * 1024
DB_NAME_RE = re.compile(r"^[A-Za-z0-9_]{1,64}$")
ROOT_FOR_DB = {
    "auth": "source_dir",
    "characters": "source_dir",
    "world": "source_dir",
    "playerbots": "playerbots_dir",
}


class ConfigError(Exception):
    pass


def _item(item_id, status, code, detail=""):
    result = {"id": item_id, "status": status, "code": code}
    if detail:
        result["detail"] = detail
    return result


def _safe_code(text, default="FAILED"):
    match = re.search(r"\b[A-Z][A-Z0-9_]{2,}\b", text or "")
    return match.group(0) if match else default


def _validate_config(config):
    if not isinstance(config, dict):
        raise ConfigError("CONFIG_NOT_OBJECT")
    db = config.get("db")
    if not isinstance(db, dict):
        raise ConfigError("CONFIG_MISSING_DB")
    client = db.get("client")
    if not isinstance(client, str) or not client:
        raise ConfigError("CONFIG_MISSING_DB_CLIENT")
    if "socket" not in db and ("host" not in db or "port" not in db):
        raise ConfigError("CONFIG_DB_ENDPOINT_REQUIRED")
    if "host" in db:
        try:
            host = ipaddress.ip_address(str(db["host"]))
        except ValueError as exc:
            raise ConfigError("CONFIG_DB_HOST_INVALID") from exc
        if not host.is_loopback:
            raise ConfigError("CONFIG_DB_HOST_NOT_LOOPBACK")
    databases = db.get("databases")
    if not isinstance(databases, dict) or not databases:
        raise ConfigError("CONFIG_MISSING_DATABASES")
    for key, value in databases.items():
        name = value.get("name") if isinstance(value, dict) else value
        if not isinstance(name, str) or not DB_NAME_RE.fullmatch(name):
            raise ConfigError(f"CONFIG_INVALID_DATABASE_NAME {key}")
    manifest = config.get("manifest")
    if not isinstance(manifest, dict):
        raise ConfigError("CONFIG_MISSING_MANIFEST")
    for field in ("manifest", "root"):
        if not isinstance(manifest.get(field), str) or not manifest[field]:
            raise ConfigError(f"CONFIG_MANIFEST_MISSING_{field.upper()}")
    data_dir = config.get("data_dir")
    if not isinstance(data_dir, str) or not data_dir:
        raise ConfigError("CONFIG_MISSING_DATA_DIR")
    ports = config.get("ports")
    if not isinstance(ports, list) or not ports:
        raise ConfigError("CONFIG_MISSING_PORTS")
    for entry in ports:
        if not isinstance(entry, dict) or not isinstance(entry.get("name"), str):
            raise ConfigError("CONFIG_INVALID_PORT_ENTRY")
        if not isinstance(entry.get("port"), int) or isinstance(entry.get("port"), bool):
            raise ConfigError("CONFIG_INVALID_PORT")
        if not isinstance(entry.get("host"), str):
            raise ConfigError("CONFIG_INVALID_PORT_HOST")
        if entry.get("listening") not in (None, True, False, "auto"):
            raise ConfigError("CONFIG_INVALID_PORT_LISTENING")


def _db_base_args(db):
    args = [db["client"], "--no-defaults"]
    if db.get("socket"):
        args += ["--protocol=socket", f"--socket={db['socket']}"]
    else:
        args += ["--protocol=tcp", "-h", str(db["host"]), "-P", str(db["port"])]
    args += ["-u", str(db.get("user") or "root"), "-N", "-B"]
    return args


def _run_sql(db, statement, database=None, timeout=10):
    args = _db_base_args(db) + ["-e", statement]
    if database:
        args.insert(len(_db_base_args(db)), database)
    try:
        proc = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise RuntimeError(f"SQL_EXEC_FAILED {type(exc).__name__}") from exc
    if proc.returncode != 0:
        raise RuntimeError("SQL_QUERY_FAILED")
    return proc.stdout.splitlines()


def _check_database(config):
    db = config["db"]
    try:
        rows = _run_sql(db, "SELECT 1")
    except RuntimeError as exc:
        return _item("database_reachable", "fail", str(exc).split(" ", 1)[0],
                     "database connection failed")
    if not rows or rows[0].strip() != "1":
        return _item("database_reachable", "fail", "DB_PROBE_BAD_RESULT",
                     "unexpected SELECT 1 result")
    return _item("database_reachable", "pass", "OK")


def _check_engine(config):
    db = config["db"]
    cmd = ["bash", str(ENGINE_PROBE), "--client", db["client"]]
    if db.get("socket"):
        cmd += ["--socket", str(db["socket"])]
    else:
        cmd += ["--host", str(db["host"]), "--port", str(db["port"])]
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=15)
    except (OSError, subprocess.TimeoutExpired) as exc:
        return _item("database_engine", "fail", "ENGINE_PROBE_FAILED",
                     type(exc).__name__)
    text = (proc.stdout + proc.stderr).strip()
    if proc.returncode == 0 and "DB_ENGINE_SUPPORTED" in proc.stdout:
        return _item("database_engine", "pass", "SUPPORTED_ENGINE", "MariaDB 11.8 target")
    if proc.returncode == 0 and "DB_ENGINE_SUBSTITUTE" in proc.stdout:
        return _item("database_engine", "warn", "SUBSTITUTE_ENGINE",
                     "non-target MariaDB version")
    code = _safe_code(text, "UNSUPPORTED_ENGINE")
    return _item("database_engine", "fail", code, "unsupported database engine version")


def _update_order(name):
    match = re.match(r"^(\d+(?:_\d+)*)", str(name))
    if not match:
        return None
    try:
        return tuple(int(part) for part in match.group(1).split("_"))
    except ValueError:
        return None


def _walk_update_files(directory, max_depth=10):
    directory = Path(directory)
    if not directory.is_dir():
        return []
    results = []
    for current, dirs, files in os.walk(directory, followlinks=False):
        rel = Path(current).relative_to(directory)
        if len(rel.parts) > max_depth:
            dirs[:] = []
            continue
        kept = []
        for name in sorted(dirs):
            path = Path(current) / name
            if not path.is_symlink():
                kept.append(name)
        dirs[:] = kept
        for name in sorted(files):
            path = Path(current) / name
            if path.is_symlink():
                continue
            if name.endswith(".sql") and path.is_file():
                results.append(path)
    return results


def _check_schema(config):
    db = config["db"]
    databases = db["databases"]
    source_dir = config.get("source_dir")
    playerbots_dir = config.get("playerbots_dir") or (
        str(Path(source_dir) / "modules/mod_playerbots") if source_dir else None)
    roots = {
        "auth": Path(source_dir) if source_dir else None,
        "characters": Path(source_dir) if source_dir else None,
        "world": Path(source_dir) if source_dir else None,
        "playerbots": Path(playerbots_dir) if playerbots_dir else None,
    }
    summaries = []
    for key, value in databases.items():
        name = value.get("name") if isinstance(value, dict) else value
        updates_enabled = True if not isinstance(value, dict) else bool(value.get("updates", True))
        try:
            exists = _run_sql(
                db,
                "SELECT COUNT(*) FROM information_schema.SCHEMATA "
                f"WHERE SCHEMA_NAME='{name}'")
        except RuntimeError as exc:
            return _item("schema_current", "fail", str(exc).split(" ", 1)[0],
                         f"schema query failed for {key}")
        if not exists or exists[0].strip() != "1":
            return _item("schema_current", "fail", "MISSING_DATABASE", f"{key} database missing")
        if not updates_enabled:
            summaries.append(f"{key}=ok")
            continue
        try:
            tables = _run_sql(
                db,
                "SELECT TABLE_NAME FROM information_schema.TABLES "
                f"WHERE TABLE_SCHEMA='{name}' AND TABLE_NAME IN ('updates','updates_include')")
        except RuntimeError as exc:
            return _item("schema_current", "fail", str(exc).split(" ", 1)[0],
                         f"update table query failed for {key}")
        if set(tables) != {"updates", "updates_include"}:
            return _item("schema_current", "fail", "MISSING_UPDATES_TABLE",
                         f"{key} database lacks update tracking tables")
        try:
            applied = {row.strip() for row in _run_sql(db, "SELECT `name` FROM `updates`", name)}
            includes = _run_sql(db, "SELECT `path`, `state` FROM `updates_include`", name)
        except RuntimeError as exc:
            return _item("schema_current", "fail", str(exc).split(" ", 1)[0],
                         f"update state query failed for {key}")
        root = roots.get(key)
        available = {}
        for raw in includes:
            parts = raw.split("\t")
            path_text = parts[0].strip() if parts else ""
            if not path_text:
                continue
            if path_text.startswith("$"):
                rel = path_text[1:].lstrip("/")
                if ".." in Path(rel).parts:
                    return _item("schema_current", "fail", "UNSAFE_UPDATE_PATH",
                                 f"{key} updates_include escapes source root")
                if root is None:
                    continue
                directory = (root / rel)
                try:
                    resolved = directory.resolve()
                    root_resolved = root.resolve()
                    if os.path.commonpath([str(resolved), str(root_resolved)]) != str(root_resolved):
                        return _item("schema_current", "fail", "UNSAFE_UPDATE_PATH",
                                     f"{key} updates_include escapes source root")
                except (OSError, ValueError):
                    return _item("schema_current", "fail", "UNSAFE_UPDATE_PATH",
                                 f"{key} updates_include invalid path")
            else:
                candidate = Path(path_text)
                if not candidate.is_absolute() and root is not None:
                    candidate = root / candidate
                try:
                    resolved = candidate.resolve()
                    allowed = root.resolve() if root is not None else None
                    if allowed is None or os.path.commonpath(
                            [str(resolved), str(allowed)]) != str(allowed):
                        return _item("schema_current", "fail", "UNSAFE_UPDATE_PATH",
                                     f"{key} updates_include outside source root")
                    directory = resolved
                except (OSError, ValueError):
                    return _item("schema_current", "fail", "UNSAFE_UPDATE_PATH",
                                 f"{key} updates_include invalid path")
            for update_file in _walk_update_files(directory):
                if update_file.name in available:
                    return _item("schema_current", "fail", "DUPLICATE_UPDATE_NAME",
                                 f"{key} duplicate update name")
                available[update_file.name] = update_file
        available_orders = [order for order in
                            (_update_order(name) for name in available)
                            if order is not None]
        if available_orders:
            latest = max(available_orders)
            newer = [name for name in applied
                     if (_update_order(name) is not None and
                         _update_order(name) > latest)]
            if newer:
                return _item("schema_current", "fail", "SCHEMA_NEWER_THAN_BINARY",
                             f"{key} has {len(newer)} database update(s) newer than binary")
        pending = sorted(name for name in available if name not in applied)
        if pending:
            return _item("schema_current", "fail", "PENDING_UPDATES",
                         f"{key} has {len(pending)} pending update(s)")
        summaries.append(f"{key}=current")
    return _item("schema_current", "pass", "OK", ",".join(summaries))


def _check_manifest(config):
    manifest = config["manifest"]
    tool = Path(manifest.get("tool") or GAME_MANIFEST)
    cmd = [sys.executable, str(tool), "verify",
           "--manifest", manifest["manifest"], "--root", manifest["root"]]
    if manifest.get("require_marker", True):
        cmd.append("--require-marker")
    if manifest.get("require_terrain_coverage", True):
        cmd.append("--require-terrain-coverage")
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired) as exc:
        return _item("manifest_complete", "fail", "MANIFEST_VERIFY_FAILED",
                     type(exc).__name__)
    if proc.returncode == 0 and "DATA_MANIFEST_VERIFY_PASS" in proc.stdout:
        return _item("manifest_complete", "pass", "OK")
    code = _safe_code(proc.stderr, "MANIFEST_VERIFY_FAILED")
    return _item("manifest_complete", "fail", code, "game data manifest verification failed")


def _scan_placeholders(data_dir):
    maps_dir = Path(data_dir) / "maps"
    if not maps_dir.is_dir() or maps_dir.is_symlink():
        return "fail", "MISSING_MAPS_DIR", "maps directory missing"
    count = 0
    try:
        entries = sorted(maps_dir.rglob("*.map"))
    except OSError:
        return "fail", "MAP_SCAN_FAILED", "maps directory unreadable"
    for path in entries:
        if path.is_symlink():
            return "fail", "MAP_SYMLINK", "symlink map tile rejected"
        try:
            size = path.stat().st_size
        except OSError:
            return "fail", "MAP_STAT_FAILED", "map tile unreadable"
        count += 1
        if size == 0:
            return "fail", "ZERO_MAP", "zero-byte map tile present"
        if size == 256:
            digest = hashlib.sha256(path.read_bytes()).hexdigest()
            if digest == PLACEHOLDER_SHA256:
                return "fail", "PLACEHOLDER_MAP", "synthetic placeholder map tile present"
    if count == 0:
        return "fail", "EMPTY_MAPS", "no map tiles present"
    return "pass", "OK", f"{count} map tile(s)"


def _tile_set(data_dir, root, ext, canonical_yx):
    base = Path(data_dir) / root
    if not base.is_dir() or base.is_symlink():
        return None, f"MISSING_{root.upper()}_DIR"
    tiles = set()
    try:
        for entry in os.scandir(base):
            if entry.is_symlink():
                return None, f"SYMLINK_IN_{root.upper()}"
            if not entry.name.endswith("." + ext):
                continue
            match = TILE_RE.fullmatch(entry.name)
            if not match:
                return None, f"UNPARSED_{root.upper()}_NAME"
            if not entry.is_file(follow_symlinks=False):
                return None, f"NON_REGULAR_{root.upper()}"
            if entry.stat(follow_symlinks=False).st_size == 0:
                return None, f"ZERO_SIZE_{root.upper()}"
            map_id = int(match.group(1))
            first, second = int(match.group(2)), int(match.group(3))
            if canonical_yx:
                y, x = first, second
            else:
                x, y = first, second
            tiles.add((map_id, y, x))
    except OSError:
        return None, f"SCAN_FAILED_{root.upper()}"
    return tiles, None


def _read_mmap_sidecar(data_dir, name):
    path = Path(data_dir) / "dbc" / name
    try:
        st = path.lstat()
    except FileNotFoundError:
        return None, None
    except OSError:
        return None, "MMAP_COVERAGE_SIDECAR_INVALID"
    if not stat.S_ISREG(st.st_mode) or stat.S_ISLNK(st.st_mode):
        return None, "MMAP_COVERAGE_SIDECAR_INVALID"
    if st.st_size > MMAP_SIDECAR_LIMIT:
        return None, "MMAP_COVERAGE_SIDECAR_INVALID"
    try:
        text = path.read_text(encoding="utf-8")
    except (OSError, UnicodeError):
        return None, "MMAP_COVERAGE_SIDECAR_INVALID"
    return text, None


def _vmtree_ids(data_dir):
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
            return None
        try:
            est = entry.stat(follow_symlinks=False)
        except OSError:
            return None
        if stat.S_ISLNK(est.st_mode) or not stat.S_ISREG(est.st_mode) or est.st_size == 0:
            return None
        ids.add(tree_id)
    return ids


def _load_mmap_sidecars(data_dir):
    skips = set()
    text, err = _read_mmap_sidecar(data_dir, "mmap-generator-skips.txt")
    if err:
        return None, None, err
    if text is not None:
        for raw in text.splitlines():
            line = raw.strip()
            if not line:
                continue
            match = MMAP_SKIP_RE.fullmatch(line)
            if not match:
                return None, None, "MMAP_COVERAGE_SIDECAR_INVALID"
            map_id, y, x = (int(match.group(i)) for i in (1, 2, 3))
            canonical = f"{map_id:04d}_{y:02d}_{x:02d}"
            if not line.startswith(canonical + " "):
                return None, None, "MMAP_COVERAGE_SIDECAR_INVALID"
            tile = (map_id, y, x)
            if tile in skips:
                return None, None, "MMAP_COVERAGE_SIDECAR_INVALID"
            skips.add(tile)
    wmo_ids = set()
    text, err = _read_mmap_sidecar(data_dir, "mmap-global-wmo-map-ids.txt")
    if err:
        return None, None, err
    if text is not None:
        for raw in text.splitlines():
            line = raw.strip()
            if not line:
                continue
            if not line.isdigit():
                return None, None, "MMAP_COVERAGE_SIDECAR_INVALID"
            map_id = int(line)
            if map_id <= 0 or line != f"{map_id:04d}" or map_id in wmo_ids:
                return None, None, "MMAP_COVERAGE_SIDECAR_INVALID"
            wmo_ids.add(map_id)
    return skips, wmo_ids, None


def _check_tiles(data_dir):
    maps, err = _tile_set(data_dir, "maps", "map", True)
    if err:
        return _item("mmap_coverage", "fail", err, "map tile set invalid")
    mmaps, err = _tile_set(data_dir, "mmaps", "mmtile", True)
    if err:
        return _item("mmap_coverage", "fail", err, "mmap tile set invalid")
    vmaps, err = _tile_set(data_dir, "vmaps", "vmtile", False)
    if err:
        return _item("mmap_coverage", "fail", err, "vmap tile set invalid")
    skips, wmo_ids, err = _load_mmap_sidecars(data_dir)
    if err:
        return _item("mmap_coverage", "fail", err, "mmap coverage sidecar invalid")
    tree_ids = _vmtree_ids(data_dir)
    if tree_ids is None:
        return _item("mmap_coverage", "fail", "MMAP_COVERAGE_SIDECAR_INVALID",
                     "vmap tree sidecar invalid")
    map_ids = {tile[0] for tile in maps}
    vmap_ids = {tile[0] for tile in vmaps}
    derived_wmo = tree_ids - map_ids
    if (derived_wmo != (tree_ids - vmap_ids) or
            wmo_ids != derived_wmo or
            wmo_ids & map_ids or wmo_ids & vmap_ids):
        return _item("mmap_coverage", "fail", "MMAP_COVERAGE_SIDECAR_INVALID",
                     "global WMO id sidecar disagrees with vmap trees")
    for tile in skips:
        if tile not in maps and tile[0] not in derived_wmo:
            return _item("mmap_coverage", "fail",
                         "MMAP_COVERAGE_SIDECAR_INVALID",
                         "skip tile outside terrain and global WMO ids")
    receipt_path = Path(data_dir) / coverage_receipt.RECEIPT_SIDECAR
    if receipt_path.exists() or receipt_path.is_symlink():
        try:
            coverage_receipt.verify_receipt(data_dir, full=True)
        except coverage_receipt.ReceiptError as exc:
            return _item("mmap_coverage", "fail", "COVERAGE_RECEIPT_INVALID",
                         str(exc))
    missing_mm = []
    for tile in maps:
        if tile in mmaps or tile in skips:
            continue
        missing_mm.append(tile)
    conflict = skips & mmaps
    extra_mm = {tile for tile in mmaps
                if tile not in maps and tile[0] not in wmo_ids}
    missing_vm = maps - vmaps
    extra_vm = vmaps - maps
    if missing_mm or conflict or extra_mm or extra_vm:
        detail = (
            f"maps={len(maps)} mmaps={len(mmaps)} vmaps={len(vmaps)} "
            f"missing_mmap={len(missing_mm)} missing_vmap={len(missing_vm)} "
            f"extra_mmap={len(extra_mm)} extra_vmap={len(extra_vm)} "
            f"skipped={len(skips)} skip_conflicts={len(conflict)}"
        )
        return _item("mmap_coverage", "fail", "INCOMPLETE_TILE_COVERAGE", detail)
    return _item("mmap_coverage", "pass", "OK", f"tiles={len(maps)}")


def _proc_loopback_violations(port):
    violations = []
    for path, family, is_v6 in (("/proc/net/tcp", socket.AF_INET, False),
                                ("/proc/net/tcp6", socket.AF_INET6, True)):
        try:
            with open(path, "r", encoding="ascii", errors="replace") as handle:
                lines = handle.readlines()[1:]
        except OSError:
            continue
        for line in lines:
            parts = line.split()
            if len(parts) < 4 or parts[3] != "0A":
                continue
            try:
                addr_hex, port_hex = parts[1].split(":")
                if int(port_hex, 16) != port:
                    continue
                if is_v6:
                    raw = b"".join(
                        struct.pack("<I", int(addr_hex[i:i + 8], 16))
                        for i in range(0, 32, 8))
                    addr = ipaddress.IPv6Address(raw)
                else:
                    addr = ipaddress.IPv4Address(struct.pack("<I", int(addr_hex, 16)))
            except (ValueError, struct.error):
                continue
            if not addr.is_loopback:
                violations.append(str(addr))
    return violations


def _check_ports(config):
    ports = config["ports"]
    details = []
    for entry in ports:
        name = entry["name"]
        host = entry["host"]
        port = entry["port"]
        if not (1 <= port <= 65535):
            return _item("loopback_only_ports", "fail", "INVALID_PORT",
                         f"{name} port out of range")
        try:
            ip = ipaddress.ip_address(host)
        except ValueError:
            return _item("loopback_only_ports", "fail", "NON_LOOPBACK_HOST",
                         f"{name} host must be a loopback IP literal")
        if not ip.is_loopback:
            return _item("loopback_only_ports", "fail", "NON_LOOPBACK_HOST",
                         f"{name} host is not loopback")
        violations = _proc_loopback_violations(port)
        if violations:
            return _item("loopback_only_ports", "fail", "NON_LOOPBACK_LISTENER",
                         f"{name} also listens on non-loopback address")
        mode = entry.get("listening", "auto")
        family = socket.AF_INET6 if ip.version == 6 else socket.AF_INET
        if mode is True or mode is False:
            pass
        elif mode in (None, "auto"):
            try:
                with socket.socket(family, socket.SOCK_STREAM) as sock:
                    sock.settimeout(0.5)
                    sock.connect((host, port))
                mode = True
            except OSError:
                mode = False
        if mode is True:
            try:
                with socket.socket(family, socket.SOCK_STREAM) as sock:
                    sock.settimeout(0.5)
                    sock.connect((host, port))
            except OSError:
                return _item("loopback_only_ports", "fail", "PORT_NOT_LISTENING",
                             f"{name} loopback port not accepting connections")
            details.append(f"{name}=listening")
        else:
            try:
                with socket.socket(family, socket.SOCK_STREAM) as sock:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                    sock.bind((host, port))
            except OSError:
                return _item("loopback_only_ports", "fail", "PORT_IN_USE",
                             f"{name} loopback port not bindable")
            details.append(f"{name}=bindable")
    return _item("loopback_only_ports", "pass", "OK", ",".join(details))


def evaluate(config):
    _validate_config(config)
    items = [
        _check_database(config),
        _check_engine(config),
        _check_schema(config),
        _check_manifest(config),
    ]
    status, code, detail = _scan_placeholders(config["data_dir"])
    items.append(_item("no_placeholder_tiles", status, code, detail))
    items.append(_check_tiles(config["data_dir"]))
    items.append(_check_ports(config))
    ready = all(item["status"] != "fail" for item in items)
    return {
        "schema": "loa-readiness/v1",
        "ready": ready,
        "counts": {
            "pass": sum(1 for item in items if item["status"] == "pass"),
            "warn": sum(1 for item in items if item["status"] == "warn"),
            "fail": sum(1 for item in items if item["status"] == "fail"),
        },
        "items": items,
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description="Server readiness gate")
    parser.add_argument("--config", required=True)
    args = parser.parse_args(argv)
    try:
        with open(args.config, "r", encoding="utf-8") as handle:
            config = json.load(handle)
        result = evaluate(config)
    except (OSError, json.JSONDecodeError, ConfigError) as exc:
        print(json.dumps({"schema": "loa-readiness/v1", "ready": False,
                          "error": str(exc)}, sort_keys=True))
        return 2
    print(json.dumps(result, indent=2, sort_keys=True))
    return 0 if result["ready"] else 1


if __name__ == "__main__":
    sys.exit(main())
