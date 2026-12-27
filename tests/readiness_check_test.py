#!/usr/bin/env python3
"""Synthetic checks for tools/readiness_check.py using disposable MariaDB."""

import hashlib
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import uuid
from pathlib import Path

TESTS_DIR = Path(__file__).resolve().parent
REPO = TESTS_DIR.parent
TOOL = REPO / "tools/readiness_check.py"
MANIFEST_TOOL = REPO / "tools/game_data_manifest.py"
sys.path.insert(0, str(TESTS_DIR))
sys.path.insert(0, str(REPO / "tools"))
from game_data_manifest_check import make_fixture, write_file  # noqa: E402
from readiness_check import PLACEHOLDER_SHA256  # noqa: E402


class TestFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise TestFailure(message)


def find_client():
    for name in ("mariadb", "mysql"):
        path = shutil.which(name)
        if path:
            return path
    raise TestFailure("NO_SQL_CLIENT")


def ensure_qdb():
    sock = os.environ.get("MYSQL_UNIX_PORT")
    if sock and Path(sock).exists():
        return sock
    if os.environ.get("READINESS_CHECK_WRAPPED") == "1":
        raise TestFailure("NO_DISPOSABLE_DB")
    env = os.environ.copy()
    env["READINESS_CHECK_WRAPPED"] = "1"
    cmd = ["qdb", "readiness_check", sys.executable, os.path.abspath(__file__)]
    cmd.extend(sys.argv[1:])
    os.execvpe(cmd[0], cmd, env)


def db_exec(client, sock, statement, db=None):
    args = [client, "--no-defaults", "--protocol=socket", f"--socket={sock}",
            "-u", "root", "-N", "-B"]
    if db:
        args.append(db)
    proc = subprocess.run(args + ["-e", statement], capture_output=True, text=True)
    if proc.returncode != 0:
        raise TestFailure(f"SQL_FAILED {statement.splitlines()[0][:60]}")

def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def run_readiness(config_path):
    proc = subprocess.run(
        [sys.executable, str(TOOL), "--config", str(config_path)],
        capture_output=True, text=True, timeout=60)
    try:
        data = json.loads(proc.stdout)
    except json.JSONDecodeError as exc:
        raise TestFailure(f"BAD_JSON rc={proc.returncode} out={proc.stdout!r} err={proc.stderr!r}") from exc
    return proc.returncode, data


def item_map(data):
    return {item["id"]: item for item in data.get("items", [])}


def main():
    sock = ensure_qdb()
    client = find_client()
    tmp = Path(tempfile.mkdtemp(prefix="readiness-check.", dir="/tmp"))
    prefix = f"rdy_{os.getpid()}_{uuid.uuid4().hex[:8]}"
    dbnames = {key: f"{prefix}_{key}" for key in ("auth", "characters", "world", "playerbots")}
    try:
        updates = {
            "auth": ["2026_01_01_00_auth.sql"],
            "characters": ["2026_01_01_00_characters.sql"],
            "world": ["2026_01_01_00_world.sql"],
            "playerbots": ["2026_01_01_00_playerbots.sql"],
        }
        source = tmp / "source"
        playerbots = tmp / "playerbots"
        for key in updates:
            root = playerbots if key == "playerbots" else source
            update_dir = root / "sql/updates" / key
            update_dir.mkdir(parents=True, exist_ok=True)
            for name in updates[key]:
                (update_dir / name).write_text("SELECT 1;\n")
            db_exec(client, sock,
                    f"CREATE DATABASE `{dbnames[key]}` CHARACTER SET utf8mb4;")
            db_exec(client, sock, """
CREATE TABLE `updates` (`name` varchar(255) NOT NULL, `hash` char(40) DEFAULT '',
  `state` varchar(20) DEFAULT 'RELEASED', `speed` int DEFAULT 0,
  PRIMARY KEY (`name`));
CREATE TABLE `updates_include` (`path` varchar(255) NOT NULL,
  `state` varchar(20) DEFAULT 'RELEASED');
""", db=dbnames[key])
            for name in updates[key]:
                db_exec(client, sock,
                        f"INSERT INTO `updates` (`name`) VALUES ('{name}');",
                        db=dbnames[key])
            db_exec(client, sock,
                    f"INSERT INTO `updates_include` (`path`, `state`) VALUES "
                    f"('$/sql/updates/{key}', 'RELEASED');",
                    db=dbnames[key])

        fixture = make_fixture(tmp / "fixture")
        write_file(fixture / "vmaps/0001_03_01.vmtile", b"vmtile-data-2")
        write_file(fixture / "mmaps/0001_01_03.mmtile", b"mmtile-data-2")
        manifest = tmp / "manifest.json"
        created = subprocess.run(
            [sys.executable, str(MANIFEST_TOOL), "create",
             "--data-dir", str(fixture), "--output", str(manifest),
             "--build", "18414", "--locale", "enUS",
             "--generator-json", '{"source":"synthetic-fixture"}'],
            capture_output=True, text=True)
        check(created.returncode == 0, f"MANIFEST_CREATE_FAILED {created.stderr!r}")
        staged = tmp / "staged"
        state = tmp / "stage.state.jsonl"
        staged_proc = subprocess.run(
            [sys.executable, str(MANIFEST_TOOL), "stage",
             "--manifest", str(manifest), "--source", str(fixture),
             "--target", str(staged), "--state", str(state)],
            capture_output=True, text=True)
        check(staged_proc.returncode == 0, f"MANIFEST_STAGE_FAILED {staged_proc.stderr!r}")

        config = {
            "source_dir": str(source),
            "playerbots_dir": str(playerbots),
            "data_dir": str(staged),
            "db": {
                "client": client,
                "socket": sock,
                "user": "root",
                "databases": dbnames,
            },
            "manifest": {
                "manifest": str(manifest),
                "root": str(staged),
                "require_marker": True,
                "require_terrain_coverage": False,
            },
            "ports": [{"name": "auth", "host": "127.0.0.1",
                       "port": free_port(), "listening": False}],
        }
        config_path = tmp / "readiness.json"

        def run_with(cfg):
            config_path.write_text(json.dumps(cfg))
            return run_readiness(config_path)

        rc, data = run_with(config)
        items = item_map(data)
        check(rc == 0 and data["ready"] is True, f"READY_FAILED rc={rc} data={data}")
        for item_id in ("database_reachable", "database_engine", "schema_current",
                        "manifest_complete", "no_placeholder_tiles",
                        "mmap_coverage", "loopback_only_ports"):
            check(item_id in items, f"MISSING_ITEM {item_id}")
            check(items[item_id]["status"] in ("pass", "warn"),
                  f"ITEM_FAILED {item_id} {items[item_id]}")
        check(items["database_engine"]["status"] == "pass",
              f"UNEXPECTED_ENGINE_STATUS {items['database_engine']}")
        print("ASSERT_OK: READINESS_HAPPY_PATH")

        new_update = source / "sql/updates/auth/2026_12_20_99_new.sql"
        new_update.write_text("SELECT 1;\n")
        rc, data = run_with(config)
        items = item_map(data)
        check(rc == 1 and data["ready"] is False, f"PENDING_UPDATE_READY rc={rc}")
        check(items["schema_current"]["status"] == "fail" and
              items["schema_current"]["code"] == "PENDING_UPDATES",
              f"PENDING_UPDATE_ITEM {items['schema_current']}")
        new_update.unlink()
        print("ASSERT_OK: PENDING_UPDATES_FAIL_CLOSED")

        db_exec(client, sock,
                "INSERT INTO `updates` (`name`) VALUES ('2026_12_31_99_future.sql');",
                db=dbnames["auth"])
        rc, data = run_with(config)
        items = item_map(data)
        check(rc == 1 and data["ready"] is False, f"FUTURE_SCHEMA_READY rc={rc}")
        check(items["schema_current"]["status"] == "fail" and
              items["schema_current"]["code"] == "SCHEMA_NEWER_THAN_BINARY",
              f"FUTURE_SCHEMA_ITEM {items['schema_current']}")
        db_exec(client, sock,
                "DELETE FROM `updates` WHERE `name`='2026_12_31_99_future.sql';",
                db=dbnames["auth"])
        print("ASSERT_OK: NEWER_SCHEMA_FAIL_CLOSED")

        db_exec(client, sock,
                "INSERT INTO `updates` (`name`) VALUES "
                "('custom_hotfix.sql'), ('2025_01_01_00_archived.sql');",
                db=dbnames["auth"])
        rc, data = run_with(config)
        items = item_map(data)
        check(rc == 0 and data["ready"] is True and
              items["schema_current"]["status"] == "pass",
              f"CUSTOM_ARCHIVED_REJECTED rc={rc} item={items['schema_current']}")
        db_exec(client, sock,
                "DELETE FROM `updates` WHERE `name` IN "
                "('custom_hotfix.sql', '2025_01_01_00_archived.sql');",
                db=dbnames["auth"])
        print("ASSERT_OK: CUSTOM_ARCHIVED_UPDATES_ACCEPTED")

        map_path = staged / "maps/0001_01_02.map"
        original_map = map_path.read_bytes()
        map_path.write_bytes(b"\0" * 256)
        check(hashlib.sha256(map_path.read_bytes()).hexdigest() == PLACEHOLDER_SHA256,
              "PLACEHOLDER_FIXTURE")
        rc, data = run_with(config)
        items = item_map(data)
        check(rc == 1 and data["ready"] is False, "PLACEHOLDER_READY")
        check(items["no_placeholder_tiles"]["status"] == "fail" and
              items["no_placeholder_tiles"]["code"] == "PLACEHOLDER_MAP",
              f"PLACEHOLDER_ITEM {items['no_placeholder_tiles']}")
        check(items["manifest_complete"]["status"] == "fail", "PLACEHOLDER_MANIFEST_PASSED")
        map_path.write_bytes(original_map)
        print("ASSERT_OK: PLACEHOLDER_MAP_FAIL_CLOSED")

        mm_path = staged / "mmaps/0001_01_02.mmtile"
        original_mm = mm_path.read_bytes()
        mm_path.unlink()
        rc, data = run_with(config)
        items = item_map(data)
        check(rc == 1 and data["ready"] is False, "MMAP_MISSING_READY")
        check(items["mmap_coverage"]["status"] == "fail" and
              items["mmap_coverage"]["code"] == "INCOMPLETE_TILE_COVERAGE",
              f"MMAP_ITEM {items['mmap_coverage']}")
        sidecar = staged / "dbc/mmap-generator-skips.txt"
        sidecar.write_text("0001_01_02 no_vertices\n", encoding="utf-8")
        rc, data = run_with(config)
        items = item_map(data)
        check(items["mmap_coverage"]["status"] == "pass" and
              items["mmap_coverage"]["code"] == "OK",
              f"MMAP_SKIP_ITEM {items['mmap_coverage']}")
        sidecar.write_text("0001_01_02 error_add_tile\n", encoding="utf-8")
        rc, data = run_with(config)
        items = item_map(data)
        check(items["mmap_coverage"]["status"] == "fail" and
              items["mmap_coverage"]["code"] == "MMAP_COVERAGE_SIDECAR_INVALID",
              f"MMAP_BAD_SKIP_ITEM {items['mmap_coverage']}")
        sidecar.unlink()
        mm_path.write_bytes(original_mm)
        print("ASSERT_OK: MMAP_COVERAGE_FAIL_CLOSED")

        bad_cfg = json.loads(json.dumps(config))
        bad_cfg["ports"][0]["host"] = "0.0.0.0"
        rc, data = run_with(bad_cfg)
        items = item_map(data)
        check(rc == 1 and items["loopback_only_ports"]["code"] == "NON_LOOPBACK_HOST",
              f"NON_LOOPBACK_HOST_NOT_REJECTED {items.get('loopback_only_ports')}")

        bad_cfg = json.loads(json.dumps(config))
        bad_cfg["ports"][0]["listening"] = True
        rc, data = run_with(bad_cfg)
        items = item_map(data)
        check(rc == 1 and items["loopback_only_ports"]["code"] == "PORT_NOT_LISTENING",
              f"NOT_LISTENING_NOT_REJECTED {items.get('loopback_only_ports')}")
        print("ASSERT_OK: LOOPBACK_PORT_CHECKS")

        bad_cfg = json.loads(json.dumps(config))
        bad_cfg["db"]["socket"] = str(tmp / "missing.sock")
        rc, data = run_with(bad_cfg)
        items = item_map(data)
        check(rc == 1 and items["database_reachable"]["status"] == "fail",
              f"DB_UNREACHABLE_NOT_REPORTED {items.get('database_reachable')}")
        check(items["schema_current"]["status"] == "fail", "SCHEMA_PASSED_WITHOUT_DB")
        print("ASSERT_OK: DATABASE_UNREACHABLE_FAIL_CLOSED")

        bad_cfg = json.loads(json.dumps(config))
        bad_cfg["db"]["host"] = "0.0.0.0"
        bad_cfg["db"].pop("socket")
        bad_cfg["db"]["port"] = 3306
        rc, data = run_with(bad_cfg)
        check(rc == 2 and data.get("ready") is False, f"NON_LOOPBACK_DB_CONFIG {data}")
        print("ASSERT_OK: CONFIG_VALIDATION")
        print("READINESS_CHECK_PASS")
        return 0
    finally:
        for name in dbnames.values():
            try:
                db_exec(client, sock, f"DROP DATABASE IF EXISTS `{name}`;")
            except TestFailure:
                pass
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except TestFailure as exc:
        print(f"ASSERT_FAIL: {exc}")
        sys.exit(1)
