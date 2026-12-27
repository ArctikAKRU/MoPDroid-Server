#!/usr/bin/env python3
"""Reproducible Linux worldserver offline database update check.

Runs automatically under a disposable qdb instance when needed:
  python3 tests/worldserver_db_update_check.py --binary /path/to/worldserver

Uses a synthetic source tree with shipped auth/character bases, a minimal
synthetic world base and playerbots schema-only base, and synthetic updates
for all four databases, then the real update with the bot name lists, and that
no query names a table that nothing creates. Verifies --update-databases-only/-u creates,
populates, updates, repeats idempotently, rejects invalid updates, and
recovers without starting the world server or preparing statements.
"""
import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import uuid
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
AUTH_SQL = REPO / "sql/base/auth.sql"
CHARACTERS_SQL = REPO / "sql/base/characters.sql"
NAME_LISTS = REPO / "modules/mod_playerbots/data/sql/characters"
NAME_LISTS_UPDATE = (REPO / "sql/updates/characters" /
                     "2026_12_24_00_characters_playerbots_name_lists.sql")
PLAYERBOTS_BASE = REPO / "modules/mod_playerbots/data/sql/playerbots/base"
DEFAULT_BINARY = Path("/work/build/linux-x64/src/server/worldserver/worldserver")
WORLD_BASE_NAME = "world_548_20240722.sql"


class TestFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise TestFailure(message)


def tail(path, lines=50):
    try:
        data = Path(path).read_text(errors="replace").splitlines()
    except OSError:
        return ""
    return "\n".join(data[-lines:])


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
    if os.environ.get("WORLDSERVER_DBUPDATE_WRAPPED") == "1":
        raise TestFailure("NO_DISPOSABLE_DB: qdb did not provide MYSQL_UNIX_PORT")
    env = os.environ.copy()
    env["WORLDSERVER_DBUPDATE_WRAPPED"] = "1"
    cmd = ["qdb", "worldserver_db_update", sys.executable, os.path.abspath(__file__)]
    cmd.extend(sys.argv[1:])
    try:
        os.execvpe(cmd[0], cmd, env)
    except OSError as exc:
        raise TestFailure(f"NO_QDB: {exc}") from exc


def db_args(client, sock, db=None):
    args = [client, "--no-defaults", "--protocol=socket", f"--socket={sock}",
            "-u", "root", "-N", "-B"]
    if db:
        args.append(db)
    return args


def db_exec(client, sock, statement, db=None):
    proc = subprocess.run(db_args(client, sock, db) + ["-e", statement],
                          capture_output=True, text=True)
    if proc.returncode != 0:
        detail = proc.stderr.strip().splitlines()
        raise TestFailure(f"SQL_FAILED rc={proc.returncode}: {detail[-1] if detail else ''}")
    return proc.stdout.strip()


def write_config(path, workdir, dbs, source_dir, client):
    logs = workdir / "Logs"
    logs.mkdir(exist_ok=True)
    db_port = os.environ.get("MYSQL_TCP_PORT", "3306")
    conf = f"""[worldserver]
LogsDir = "{logs}"
PidFile = "{workdir / 'worldserver.pid'}"
SourceDirectory = "{source_dir}"
MySQLExecutable = "{client}"
LoginDatabaseInfo = "127.0.0.1;{db_port};root;;{dbs['auth']}"
CharacterDatabaseInfo = "127.0.0.1;{db_port};root;;{dbs['characters']}"
WorldDatabaseInfo = "127.0.0.1;{db_port};root;;{dbs['world']}"
PlayerbotsDatabaseInfo = "127.0.0.1;{db_port};root;;{dbs['playerbots']}"
LoginDatabase.WorkerThreads = 1
LoginDatabase.SynchThreads = 1
CharacterDatabase.WorkerThreads = 1
CharacterDatabase.SynchThreads = 1
WorldDatabase.WorkerThreads = 1
WorldDatabase.SynchThreads = 1
PlayerbotsDatabase.WorkerThreads = 1
PlayerbotsDatabase.SynchThreads = 1
Updates.EnableDatabases = 15
Updates.AutoSetup = 1
Updates.Redundancy = 1
Updates.AllowRehash = 1
Updates.ArchivedRedundancy = 0
Updates.CleanDeadRefMaxCount = 3
Appender.Console=1,3,0
Logger.root=3,Console
Console.Enable = 0
"""
    path.write_text(conf)


def write_world_base(workdir):
    (workdir / WORLD_BASE_NAME).write_text("""
DROP TABLE IF EXISTS `updates`;
CREATE TABLE `updates` (
  `name` varchar(200) NOT NULL,
  `hash` char(40) DEFAULT '',
  `state` enum('RELEASED','ARCHIVED','CUSTOM') NOT NULL DEFAULT 'RELEASED',
  `timestamp` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `speed` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

DROP TABLE IF EXISTS `updates_include`;
CREATE TABLE `updates_include` (
  `path` varchar(200) NOT NULL,
  `state` enum('RELEASED','ARCHIVED','CUSTOM') NOT NULL DEFAULT 'RELEASED',
  PRIMARY KEY (`path`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
INSERT INTO `updates_include` (`path`, `state`) VALUES
('$/sql/updates/world', 'RELEASED');

DROP TABLE IF EXISTS `version`;
CREATE TABLE `version` (
  `core_version` varchar(120) DEFAULT NULL,
  `core_revision` varchar(40) DEFAULT NULL,
  `db_version` varchar(120) DEFAULT NULL,
  `cache_id` int(10) unsigned DEFAULT NULL,
  PRIMARY KEY (`core_version`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
""")


def write_playerbots_base(source):
    base = source / "modules/mod_playerbots/data/sql/playerbots/base"
    base.mkdir(parents=True)
    for path in sorted(PLAYERBOTS_BASE.glob("*.sql")):
        if path.name in ("updates.sql", "updates_include.sql"):
            continue
        text = path.read_text(encoding="utf-8", errors="replace")
        match = re.search(r"^(?:INSERT INTO|REPLACE INTO|LOCK TABLES)\b", text, re.M)
        if match:
            text = text[:match.start()]
        (base / path.name).write_text(text)

    (base / "updates.sql").write_text("""
DROP TABLE IF EXISTS `updates`;
CREATE TABLE `updates` (
  `name` varchar(200) NOT NULL,
  `hash` char(40) DEFAULT '',
  `state` enum('RELEASED','ARCHIVED','CUSTOM') NOT NULL DEFAULT 'RELEASED',
  `timestamp` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `speed` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
""")
    (base / "updates_include.sql").write_text("""
DROP TABLE IF EXISTS `updates_include`;
CREATE TABLE `updates_include` (
  `path` varchar(200) NOT NULL,
  `state` enum('RELEASED','ARCHIVED','CUSTOM') NOT NULL DEFAULT 'RELEASED',
  PRIMARY KEY (`path`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
INSERT INTO `updates_include` (`path`, `state`) VALUES
('$/data/sql/playerbots/updates', 'RELEASED');
""")


def update_dir(source, key):
    dirs = {
        "auth": source / "sql/updates/master/auth",
        "characters": source / "sql/updates/characters",
        "world": source / "sql/updates/world",
        "playerbots": source / "modules/mod_playerbots/data/sql/playerbots/updates",
    }
    return dirs[key]


def add_update(source, key, filename, sql):
    path = update_dir(source, key) / filename
    path.write_text(sql)
    return path


def run_update_only(binary, config, workdir, output, extra_args, timeout):
    env = os.environ.copy()
    env["TMPDIR"] = str(workdir)
    with open(output, "wb") as log:
        proc = subprocess.run(
            [str(binary), "-c", str(config)] + extra_args,
            cwd=str(workdir),
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=log,
            stderr=subprocess.STDOUT,
            timeout=timeout,
        )
    return proc.returncode, Path(output).read_text(errors="replace")


def run_ok(binary, config, workdir, output, extra_args, timeout):
    rc, text = run_update_only(binary, config, workdir, output, extra_args, timeout)
    check(rc == 0, f"EXPECTED_EXIT_0 rc={rc}\n{tail(output)}")
    return text


def run_failed(binary, config, workdir, output, extra_args, timeout):
    rc, text = run_update_only(binary, config, workdir, output, extra_args, timeout)
    check(rc == 1, f"EXPECTED_EXIT_1 rc={rc}\n{tail(output)}")
    return text


def check_name_lists(client, sock, binary, config, source, tmp, characters,
                     scratch, timeout):
    """The bot name lists reach a database that was created from sql/base.

    The server asks for them when it creates its first bots, and a query for a
    table that does not exist ends it. That was the first start on a phone.
    """
    lists = ("playerbots_arena_team_names", "playerbots_guild_names",
             "playerbots_names")

    def present():
        return db_exec(client, sock, "SHOW TABLES LIKE 'playerbots\\_%names%';",
                       db=characters).split()

    check(present() == [], f"BASE_HAS_NAME_LISTS {present()}")
    # Left from an interrupted run, and a list the owner has made.
    db_exec(client, sock,
            "CREATE TABLE playerbots_names_new (id INT);"
            "CREATE TABLE playerbots_guild_names (name_id INT NOT NULL PRIMARY "
            "KEY, name VARCHAR(24) NOT NULL);"
            "INSERT INTO playerbots_guild_names VALUES (7, 'Mine');",
            db=characters)
    shutil.copyfile(NAME_LISTS_UPDATE,
                    update_dir(source, "characters") / NAME_LISTS_UPDATE.name)
    text = run_ok(binary, config, tmp, tmp / "names.out", ["-u"], timeout)
    check(f'Applying update "{NAME_LISTS_UPDATE.name}"' in text,
          f"NAME_LISTS_NOT_APPLIED\n{tail(tmp / 'names.out')}")
    check(sorted(present()) == sorted(lists), f"NAME_LISTS_WRONG {present()}")
    check(db_exec(client, sock, "SELECT CONCAT(name_id, name) FROM "
                  "playerbots_guild_names;", db=characters) == "7Mine",
          "NAME_LISTS_REPLACED_EXISTING")
    db_exec(client, sock, "DROP TABLE playerbots_guild_names;"
            f"DELETE FROM updates WHERE name='{NAME_LISTS_UPDATE.name}';",
            db=characters)
    run_ok(binary, config, tmp, tmp / "names.out", ["-u"], timeout)

    # Exactly the lists of the module, which the Linux script imports.
    db_exec(client, sock, f"CREATE DATABASE `{scratch}`;")
    for name in lists:
        with open(NAME_LISTS / f"{name}.sql", "rb") as handle:
            loaded = subprocess.run(db_args(client, sock, scratch),
                                    stdin=handle, capture_output=True)
        check(loaded.returncode == 0, f"NAME_LIST_FILE_BAD {name}")
        compare = [(db_exec(client, sock, f"CHECKSUM TABLE {name};",
                            db=db).split()[-1],
                    db_exec(client, sock, f"SHOW CREATE TABLE {name};", db=db))
                   for db in (characters, scratch)]
        check(compare[0] == compare[1] and compare[0][0] not in ("0", "NULL"),
              f"NAME_LISTS_DIFFER {name}")
    # What RandomPlayerbotFactory asks before it creates a character.
    count = db_exec(client, sock, "SELECT COUNT(*) FROM playerbots_names n "
                    "LEFT OUTER JOIN characters c ON c.name = n.name "
                    "WHERE c.guid IS NULL;", db=characters)
    check(int(count) > 90000, f"NAME_LISTS_SHORT {count}")


def tables_without_source():
    """Tables the server names in a literal query and nothing here creates."""
    create = re.compile(r"CREATE TABLE (?:IF NOT EXISTS )?`?(\w+)`?", re.I)
    sources = {
        "Login": ["sql/base/auth.sql", "sql/updates/master/auth/*.sql"],
        "Character": ["sql/base/characters.sql", "sql/updates/characters/*.sql"],
        "Playerbots": ["modules/mod_playerbots/data/sql/playerbots/base/*.sql",
                       "modules/mod_playerbots/data/sql/playerbots/updates/**/*.sql"],
    }
    have = {}
    for db, patterns in sources.items():
        have[db] = {name.lower().removesuffix("_new")
                    for pattern in patterns for path in REPO.glob(pattern)
                    for name in create.findall(path.read_text(errors="replace"))}
        check(len(have[db]) > 20, f"TABLE_SOURCES_EMPTY {db}")
    literal = r'((?:\s*"(?:[^"\\]|\\.)*")+)'
    call = re.compile(r"\b(Login|Character|Playerbots)Database\s*\.\s*"
                      r"\w*(?:Query|Execute)\s*\(" + literal)
    prepared = re.compile(r"PrepareStatement\(\s*\w+\s*," + literal)
    comment = re.compile(r'"(?:[^"\\\n]|\\.)*"|//[^\n]*|/\*.*?\*/', re.S)
    table = re.compile(r"(?<!KEY )\b(?:FROM|JOIN|INTO|UPDATE)\s+`?(\w+)`?"
                       r"(?!\w|\s*\.)", re.I)
    queries = 0
    missing = set()
    for root in ("src/server", "modules/mod_playerbots/src"):
        for path in (REPO / root).rglob("*.cpp"):
            text = comment.sub(lambda m: m[0] if m[0][0] == '"' else " ",
                               path.read_text(errors="replace"))
            hits = [(m[1], m[2]) for m in call.finditer(text)]
            own = path.name.removesuffix("Database.cpp")
            if own in have:
                hits += [(own, m[1]) for m in prepared.finditer(text)]
            for db, parts in hits:
                queries += 1
                sql = "".join(re.findall(r'"((?:[^"\\]|\\.)*)"', parts))
                missing |= {f"{db}:{name}" for name in table.findall(sql)
                            if name.lower() not in have[db] | {"select", "set"}}
    check(queries > 900, f"TABLE_SCAN_TOO_SMALL {queries}")
    return missing


def assert_cleanup(workdir):
    check(not (workdir / "create_table.sql").exists(), "CREATE_TABLE_SQL_NOT_CLEANED")
    check(not list(workdir.glob("tc-db-update-*")), "DB_UPDATE_TEMP_DIRECTORY_LEFT")
    check(not (workdir / "worldserver.pid").exists(), "PID_FILE_CREATED_IN_UPDATE_ONLY")


def main():
    parser = argparse.ArgumentParser(description="Worldserver offline database updater verification")
    parser.add_argument("--binary", default=os.environ.get("WORLDSERVER_BIN", str(DEFAULT_BINARY)))
    parser.add_argument("--timeout", type=float, default=30.0)
    args = parser.parse_args()
    binary = Path(args.binary)

    sock = ensure_qdb()
    client = find_client()
    check(binary.is_file() and os.access(binary, os.X_OK), f"MISSING_BINARY: {binary}")
    check(AUTH_SQL.is_file(), f"MISSING_BASE_SQL: {AUTH_SQL}")
    check(CHARACTERS_SQL.is_file(), f"MISSING_BASE_SQL: {CHARACTERS_SQL}")
    check(PLAYERBOTS_BASE.is_dir(), f"MISSING_PLAYERBOTS_BASE: {PLAYERBOTS_BASE}")

    tmp = Path(tempfile.mkdtemp(prefix="worldserver-dbupdate.", dir="/tmp"))
    source = tmp / "source"
    (source / "sql/base").mkdir(parents=True)
    for key in ("auth", "characters", "world", "playerbots"):
        update_dir(source, key).mkdir(parents=True)
    shutil.copyfile(AUTH_SQL, source / "sql/base/auth.sql")
    shutil.copyfile(CHARACTERS_SQL, source / "sql/base/characters.sql")
    write_playerbots_base(source)
    write_world_base(tmp)

    prefix = f"wsdbupd_{os.getpid()}_{uuid.uuid4().hex[:8]}"
    dbs = {key: f"{prefix}_{key}" for key in ("auth", "characters", "world", "playerbots")}
    config = tmp / "worldserver.conf"
    write_config(config, tmp, dbs, source, client)

    db_table_names = {
        "auth": "Auth",
        "characters": "Character",
        "world": "World",
        "playerbots": "Playerbots",
    }
    marker_tables = {
        "auth": "synthetic_auth_marks",
        "characters": "synthetic_char_marks",
        "world": "synthetic_world_marks",
        "playerbots": "synthetic_pb_marks",
    }
    first_files = {
        "auth": "2099_01_01_00_synthetic_auth_first.sql",
        "characters": "2099_01_01_01_synthetic_char_first.sql",
        "world": "2099_01_01_02_synthetic_world_first.sql",
        "playerbots": "2099_01_01_03_synthetic_pb_first.sql",
    }
    results = []
    try:
        for key, filename in first_files.items():
            add_update(source, key, filename, f"""
CREATE TABLE {marker_tables[key]} (
  id INT NOT NULL PRIMARY KEY,
  label VARCHAR(64) NOT NULL
) ENGINE=InnoDB;
INSERT INTO {marker_tables[key]} (id, label) VALUES (1, 'first');
""")

        text = run_ok(binary, config, tmp, tmp / "run1.out",
                      ["--update-databases-only"], args.timeout)
        for key, dbname in dbs.items():
            check(f'Creating database "{dbname}"' in text,
                  f"RUN1_CREATE_LOG_MISSING {key}\n{tail(tmp / 'run1.out')}")
            check(f"Database {db_table_names[key]} is empty, auto populating it..." in text,
                  f"RUN1_POPULATE_LOG_MISSING {key}\n{tail(tmp / 'run1.out')}")
            check(f'Applying update "{first_files[key]}"' in text,
                  f"RUN1_UPDATE_LOG_MISSING {key}\n{tail(tmp / 'run1.out')}")
            check(db_exec(client, sock, f"SELECT COUNT(*) FROM updates WHERE name='{first_files[key]}';",
                          db=dbname) == "1", f"RUN1_BOOKKEEPING_MISSING {key}")
            check(db_exec(client, sock,
                          f"SELECT CONCAT(id, ':', label) FROM {marker_tables[key]} ORDER BY id;",
                          db=dbname) == "1:first", f"RUN1_UPDATE_DATA_MISSING {key}")
        check(text.count(">> Applied 1 query.") == 4,
              f"RUN1_APPLIED_COUNT_WRONG\n{tail(tmp / 'run1.out')}")
        check("Database updates completed." in text,
              f"RUN1_COMPLETION_LOG_MISSING\n{tail(tmp / 'run1.out')}")
        check("Realm running as realm ID" not in text,
              f"RUN1_STARTED_WORLD_DB_FLOW\n{tail(tmp / 'run1.out')}")
        check(db_exec(client, sock, "SELECT COUNT(*) FROM playerbots_travelnode_path;",
                      db=dbs["playerbots"]) == "0", "PLAYERBOTS_BASE_DID_NOT_STAY_SCHEMA_ONLY")
        check(db_exec(client, sock, "SELECT COUNT(*) FROM playerbots_speech;",
                      db=dbs["playerbots"]) == "0", "PLAYERBOTS_BASE_DATA_NOT_TRIMMED")
        assert_cleanup(tmp)
        results.append("AUTO_CREATE_POPULATE_UPDATE_ALL_FOUR_DATABASES_OK")

        text = run_ok(binary, config, tmp, tmp / "run2.out", ["-u"], args.timeout)
        for key in dbs:
            check(f">> {db_table_names[key]} database is up-to-date!" in text,
                  f"REPEAT_NOT_UP_TO_DATE {key}\n{tail(tmp / 'run2.out')}")
        checks = ("Applying update \"", "Creating database", "is empty, auto populating it")
        for needle in checks:
            check(needle not in text,
                  f"REPEAT_UNEXPECTED {needle!r}\n{tail(tmp / 'run2.out')}")
        for key, dbname in dbs.items():
            check(db_exec(client, sock, f"SELECT COUNT(*) FROM {marker_tables[key]};",
                          db=dbname) == "1", f"REPEAT_CHANGED_DATA {key}")
        assert_cleanup(tmp)
        results.append("REPEAT_SHORT_OPTION_IDEMPOTENT_OK")

        second = {
            "world": "2099_01_01_04_synthetic_world_second.sql",
            "playerbots": "2099_01_01_05_synthetic_pb_second.sql",
        }
        add_update(source, "world", second["world"],
                   "INSERT INTO synthetic_world_marks (id, label) VALUES (2, 'second');\n")
        add_update(source, "playerbots", second["playerbots"],
                   "INSERT INTO synthetic_pb_marks (id, label) VALUES (2, 'second');\n")
        text = run_ok(binary, config, tmp, tmp / "run3.out",
                      ["--update-databases-only"], args.timeout)
        for key, filename in second.items():
            check(f'Applying update "{filename}"' in text,
                  f"INCREMENTAL_NOT_APPLIED {key}\n{tail(tmp / 'run3.out')}")
            check(db_exec(client, sock, f"SELECT COUNT(*) FROM updates WHERE name LIKE '2099_%';",
                          db=dbs[key]) == "2", f"INCREMENTAL_BOOKKEEPING_WRONG {key}")
            check(db_exec(client, sock,
                          f"SELECT GROUP_CONCAT(id ORDER BY id) FROM {marker_tables[key]};",
                          db=dbs[key]) == "1,2", f"INCREMENTAL_DATA_WRONG {key}")
        for key in ("auth", "characters"):
            check(f">> {db_table_names[key]} database is up-to-date!" in text,
                  f"INCREMENTAL_UNTOUCHED_NOT_UP_TO_DATE {key}\n{tail(tmp / 'run3.out')}")
        for key in ("auth", "characters"):
            check(db_exec(client, sock, f"SELECT COUNT(*) FROM updates WHERE name='{first_files[key]}';",
                          db=dbs[key]) == "1", f"INCREMENTAL_BOOKKEEPING_CHANGED {key}")
        assert_cleanup(tmp)
        results.append("INCREMENTAL_WORLD_AND_PLAYERBOTS_UPDATES_OK")

        bad = "2099_01_01_06_synthetic_world_bad.sql"
        bad_path = add_update(source, "world", bad, """
INSERT INTO synthetic_world_marks (id, label) VALUES (999, 'must-rollback');
THIS IS NOT VALID SQL;
""")
        text = run_failed(binary, config, tmp, tmp / "run4.out", ["-u"], args.timeout)
        check(f'Applying update "{bad}"' in text,
              f"BAD_UPDATE_NOT_ATTEMPTED\n{tail(tmp / 'run4.out')}")
        check("Applying of file" in text and "failed!" in text,
              f"BAD_UPDATE_NOT_REPORTED\n{tail(tmp / 'run4.out')}")
        check("Database updates completed." not in text,
              f"BAD_UPDATE_REPORTED_SUCCESS\n{tail(tmp / 'run4.out')}")
        check(db_exec(client, sock, "SELECT COUNT(*) FROM updates WHERE name LIKE '2099_%';",
                      db=dbs["world"]) == "2", "BAD_UPDATE_WAS_RECORDED")
        check(db_exec(client, sock, "SELECT COUNT(*) FROM synthetic_world_marks WHERE id=999;",
                      db=dbs["world"]) == "0", "BAD_UPDATE_DML_NOT_ROLLED_BACK")
        check(db_exec(client, sock, "SELECT GROUP_CONCAT(id ORDER BY id) FROM synthetic_pb_marks;",
                      db=dbs["playerbots"]) == "1,2", "BAD_UPDATE_CHANGED_PLAYERBOTS")
        assert_cleanup(tmp)
        results.append("INVALID_WORLD_UPDATE_REJECTED_AND_ROLLED_BACK_OK")

        bad_path.unlink()
        recovered = "2099_01_01_07_synthetic_world_recovered.sql"
        add_update(source, "world", recovered,
                   "INSERT INTO synthetic_world_marks (id, label) VALUES (3, 'recovered');\n")
        text = run_ok(binary, config, tmp, tmp / "run5.out",
                      ["--update-databases-only"], args.timeout)
        check(f'Applying update "{recovered}"' in text,
              f"RECOVERY_NOT_APPLIED\n{tail(tmp / 'run5.out')}")
        check(f'Applying update "{bad}"' not in text,
              f"BAD_UPDATE_RETRIED\n{tail(tmp / 'run5.out')}")
        check(db_exec(client, sock, "SELECT GROUP_CONCAT(id ORDER BY id) FROM synthetic_world_marks;",
                      db=dbs["world"]) == "1,2,3", "RECOVERY_DATA_WRONG")
        check(db_exec(client, sock,
                      "SELECT GROUP_CONCAT(name ORDER BY name) FROM updates WHERE name LIKE '2099_%';",
                      db=dbs["world"]) == f"{first_files['world']},{second['world']},{recovered}",
              "RECOVERY_BOOKKEEPING_WRONG")
        assert_cleanup(tmp)
        results.append("RECOVERY_AFTER_FAILED_WORLD_UPDATE_OK")

        check_name_lists(client, sock, binary, config, source, tmp,
                         dbs["characters"], f"{prefix}_scratch", args.timeout)
        results.append("BOT_NAME_LISTS_REACH_A_DATABASE_FROM_BASE_OK")

        # The two are used by one support command only and are not in any schema.
        missing = tables_without_source() - {"Login:account_data",
                                             "Login:character_account_data"}
        check(not missing, f"TABLES_WITHOUT_SOURCE {sorted(missing)}")
        results.append("EVERY_TABLE_IN_A_QUERY_IS_CREATED_OK")

        for item in results:
            print(f"ASSERT_OK: {item}")
        print("WORLDSERVER_DB_UPDATE_PASS")
        return 0
    finally:
        for dbname in [*dbs.values(), f"{prefix}_scratch"]:
            try:
                db_exec(client, sock, f"DROP DATABASE IF EXISTS `{dbname}`;")
            except TestFailure:
                pass
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except TestFailure as exc:
        print(f"ASSERT_FAIL: {exc}")
        sys.exit(1)
