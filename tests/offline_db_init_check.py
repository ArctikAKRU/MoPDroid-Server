#!/usr/bin/env python3
"""Reproducible check for tools/offline-db-init.sh using disposable MariaDB.

Runs automatically under a qdb instance when needed:
  python3 tests/offline_db_init_check.py

Uses a synthetic source tree to verify dry-run resolution, missing-world-base
rejection, four-database import with module characters SQL, playerbots isolation
from characters, repeat idempotence, and cleanup.
"""
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SCRIPT = REPO / "tools/offline-db-init.sh"
DB_NAMES = ("acore_auth", "acore_characters", "acore_playerbots", "acore_world")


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
    raise TestFailure("NO_SQL_CLIENT: mariadb/mysql client not found")


def ensure_qdb():
    sock = os.environ.get("MYSQL_UNIX_PORT")
    if sock and Path(sock).exists():
        return sock
    if os.environ.get("OFFLINE_DB_INIT_WRAPPED") == "1":
        raise TestFailure("NO_DISPOSABLE_DB: qdb did not provide MYSQL_UNIX_PORT")
    env = os.environ.copy()
    env["OFFLINE_DB_INIT_WRAPPED"] = "1"
    cmd = ["qdb", "offline_db_init", sys.executable, os.path.abspath(__file__)]
    cmd.extend(sys.argv[1:])
    try:
        os.execvpe(cmd[0], cmd, env)
    except OSError as exc:
        raise TestFailure(f"NO_QDB: {exc}") from exc


def db_exec(client, sock, statement, db=None):
    args = [client, "--no-defaults", "--protocol=socket", f"--socket={sock}",
            "-u", "root", "-N", "-B"]
    if db:
        args.append(db)
    proc = subprocess.run(args + ["-e", statement], capture_output=True, text=True)
    if proc.returncode != 0:
        detail = proc.stderr.strip().splitlines()
        raise TestFailure(f"SQL_FAILED rc={proc.returncode}: {detail[-1] if detail else ''}")
    return proc.stdout.strip()


def drop_databases(client, sock):
    for name in DB_NAMES:
        db_exec(client, sock, f"DROP DATABASE IF EXISTS `{name}`;")


def run_script(client, source, world_base=None, dry_run=False):
    cmd = ["bash", str(SCRIPT), "--client", client,
           "--source-dir", str(source),
           "--host", "127.0.0.1",
           "--port", os.environ.get("MYSQL_TCP_PORT", "3306"),
           "--user", "root"]
    if world_base is not None:
        cmd.extend(["--world-base", str(world_base)])
    if dry_run:
        cmd.append("--dry-run")
    return subprocess.run(cmd, capture_output=True, text=True)


def make_source(tmp):
    source = tmp / "source"
    (source / "sql/base").mkdir(parents=True)
    pb_char = source / "modules/mod_playerbots/data/sql/characters"
    pb_char.mkdir(parents=True)
    pb_bar = source / "modules/mod_playerbots/data/sql/playerbots/base"
    pb_bar.mkdir(parents=True)
    (source / "sql/base/auth.sql").write_text("""
CREATE TABLE IF NOT EXISTS auth_probe (id INT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
""")
    (source / "sql/base/characters.sql").write_text("""
CREATE TABLE IF NOT EXISTS characters_probe (id INT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
""")
    (pb_char / "01_names.sql").write_text("""
CREATE TABLE IF NOT EXISTS playerbots_char_probe (id INT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
""")
    (pb_bar / "01_alpha.sql").write_text("""
CREATE TABLE IF NOT EXISTS playerbots_probe_alpha (id INT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
""")
    (pb_bar / "02_beta.sql").write_text("""
CREATE TABLE IF NOT EXISTS playerbots_probe_beta (id INT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
""")
    world_base = tmp / "world.sql"
    world_base.write_text("""
CREATE TABLE IF NOT EXISTS world_probe (id INT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO world_probe (id) VALUES (1);
""")
    return source, world_base


def main():
    sock = ensure_qdb()
    client = find_client()
    tmp = Path(tempfile.mkdtemp(prefix="offline-db-init.", dir="/tmp"))
    results = []
    try:
        drop_databases(client, sock)
        source, world_base = make_source(tmp)

        dry = run_script(client, source, world_base, dry_run=True)
        check(dry.returncode == 0, f"DRY_RUN_FAILED rc={dry.returncode}\n{dry.stdout}\n{dry.stderr}")
        check("DRY_RUN_OK (no database touched)" in dry.stdout, "DRY_RUN_MARKER_MISSING")
        for needle in ("auth.sql", "characters.sql", "01_names.sql", "01_alpha.sql", "02_beta.sql", "world.sql"):
            check(needle in dry.stdout, f"DRY_RUN_FILE_MISSING {needle}")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME LIKE 'acore_%';") == "0",
              "DRY_RUN_TOUCHED_DATABASES")
        results.append("DRY_RUN_RESOLUTION_NO_DB_SIDE_EFFECTS_OK")

        missing = tmp / "missing-world.sql"
        failed = run_script(client, source, missing)
        check(failed.returncode == 3, f"MISSING_WORLD_EXIT_WRONG rc={failed.returncode}\n{failed.stderr}")
        check("MISSING_WORLD_BASE" in failed.stderr, "MISSING_WORLD_DIAGNOSTIC_MISSING")
        check(failed.stdout.count("DB_OK") == 0, f"MISSING_WORLD_PARTIAL_DB_CREATE\n{failed.stdout}")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME LIKE 'acore_%';") == "0",
              "MISSING_WORLD_TOUCHED_DATABASES")
        results.append("MISSING_WORLD_BASE_REJECTED_BEFORE_CREATION_OK")

        run = run_script(client, source, world_base)
        check(run.returncode == 0, f"INIT_FAILED rc={run.returncode}\n{run.stdout}\n{run.stderr}")
        for needle in ("AUTH_DB_OK", "CHAR_DB_OK", "PLAYERBOTS_DB_OK", "WORLD_DB_OK",
                       "IMPORT_OK auth.sql", "IMPORT_OK characters.sql",
                       "IMPORT_OK 01_names.sql",
                       "IMPORT_OK 01_alpha.sql", "IMPORT_OK 02_beta.sql",
                       "IMPORT_OK world.sql", "OFFLINE_DB_INIT_DONE"):
            check(needle in run.stdout, f"INIT_OUTPUT_MISSING {needle!r}\n{run.stdout}")
        checks = {
            "acore_auth": "auth_probe",
            "acore_characters": "characters_probe",
            "acore_world": "world_probe",
        }
        for dbname, table in checks.items():
            check(db_exec(client, sock,
                          f"SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='{dbname}' AND TABLE_NAME='{table}';") == "1",
                  f"TABLE_MISSING {dbname}.{table}")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='acore_characters' AND TABLE_NAME='playerbots_char_probe';") == "1",
              "PLAYERBOTS_CHARACTERS_TABLE_MISSING")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='acore_playerbots' AND TABLE_NAME LIKE 'playerbots_probe_%';") == "2",
              "PLAYERBOTS_TABLES_MISSING")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='acore_characters' AND TABLE_NAME LIKE 'playerbots_probe_%';") == "0",
              "PLAYERBOTS_TABLES_LEAKED_INTO_CHARACTERS")
        results.append("FOUR_DATABASE_IMPORT_AND_PLAYERBOTS_ISOLATION_OK")

        db_exec(client, sock, "INSERT INTO auth_probe (id) VALUES (42);", db="acore_auth")
        repeat = run_script(client, source, world_base)
        check(repeat.returncode == 0, f"REPEAT_INIT_FAILED rc={repeat.returncode}\n{repeat.stdout}\n{repeat.stderr}")
        check("OFFLINE_DB_INIT_DONE" in repeat.stdout, "REPEAT_MARKER_MISSING")
        check(db_exec(client, sock, "SELECT COUNT(*) FROM auth_probe WHERE id=42;", db="acore_auth") == "1",
              "REPEAT_LOST_SENTINEL_ROW")
        check(db_exec(client, sock, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='acore_playerbots' AND TABLE_NAME LIKE 'playerbots_probe_%';") == "2",
              "REPEAT_PLAYERBOTS_TABLES_WRONG")
        results.append("REPEAT_INIT_IDEMPOTENT_OK")

        for item in results:
            print(f"ASSERT_OK: {item}")
        print("OFFLINE_DB_INIT_PASS")
        return 0
    finally:
        try:
            drop_databases(client, sock)
        except TestFailure:
            pass
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except TestFailure as exc:
        print(f"ASSERT_FAIL: {exc}")
        sys.exit(1)
