#!/usr/bin/env python3
"""Host-only tests for the native companion world SQL importer."""
import argparse
import fcntl
import importlib.util
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
INIT_TEST = REPO / "tests/companion_db_init_check.py"
DEFAULT_LINUX_BUILD = Path("/work/build/mariadb-linux-x64")
DEFAULT_ENGINE = DEFAULT_LINUX_BUILD / "sql/mariadbd"
DEFAULT_CLIENT = Path("/opt/mariadb/bin/mariadb")


def load_init_module():
    spec = importlib.util.spec_from_file_location(
        "companion_db_init_check", INIT_TEST)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


m = load_init_module()
check = m.check
CheckFailure = m.CheckFailure


def world_args(binary, root, client, world_sql, engine=DEFAULT_ENGINE,
               max_chunk_bytes=None, chunk_timeout=None, config_dir=None,
               db_data_dir=None, run_dir=None, tmp_dir=None, log_dir=None,
               socket_path=None):
    config = config_dir if config_dir is not None else root / "config"
    data = db_data_dir if db_data_dir is not None else root / "dbdata"
    run = run_dir if run_dir is not None else root / "run"
    tmp = tmp_dir if tmp_dir is not None else root / "tmp"
    logs = log_dir if log_dir is not None else root / "log"
    sock = socket_path if socket_path is not None else root / "run/db.sock"
    args = [
        str(binary), "import-world",
        "--config-dir", str(config),
        "--db-data-dir", str(data),
        "--run-dir", str(run),
        "--tmp-dir", str(tmp),
        "--log-dir", str(logs),
        "--socket", str(sock),
        "--mariadbd", str(engine),
        "--mariadb-cli", str(client),
        "--world-sql", str(world_sql),
    ]
    if max_chunk_bytes is not None:
        args += ["--max-chunk-bytes", str(max_chunk_bytes)]
    if chunk_timeout is not None:
        args += ["--chunk-timeout", str(chunk_timeout)]
    return args


def interrupt_at_gate(args, helper_root, client, app_cnf):
    """Kills the helper in the second part of a dump made with gate_in."""
    proc = subprocess.Popen(args, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, text=True)
    checkpoint0 = helper_root / "dbdata/.loa-world-import/chunk_0.done"
    deadline = time.time() + 30
    while time.time() < deadline and not checkpoint0.exists():
        if proc.poll() is not None:
            break
        time.sleep(0.02)
    check(checkpoint0.exists() and proc.poll() is None,
          "WORLD_RESUME_CHECKPOINT_NOT_REACHED")
    gate_seen = False
    deadline = time.time() + 20
    while time.time() < deadline and proc.poll() is None:
        if (helper_root / "run/db.sock").exists():
            try:
                q = m.query(
                    client, app_cnf,
                    "SELECT COUNT(*) FROM information_schema.TABLES "
                    "WHERE TABLE_SCHEMA='world' AND "
                    "TABLE_NAME='resume_gate';\n", timeout=3)
                if q.returncode == 0 and q.stdout.strip() == "1":
                    gate_seen = True
                    break
            except Exception:
                pass
        time.sleep(0.05)
    check(gate_seen and proc.poll() is None, "WORLD_RESUME_GATE_NOT_REACHED")
    os.kill(proc.pid, signal.SIGKILL)
    proc.wait(timeout=5)
    proc.stdout.close()
    proc.stderr.close()
    wait_absent(helper_root / "run/db.sock",
                helper_root / "run/mariadb.pid")


def progress_lines(text):
    """(parts, all parts, bytes, all bytes) of each progress line."""
    rows = []
    for line in text.splitlines():
        if not line.startswith("COMPANION_DB_PROGRESS"):
            continue
        found = re.fullmatch(r"COMPANION_DB_PROGRESS pass=world "
                             r"files=(\d+)/(\d+) bytes=(\d+)/(\d+)", line)
        check(found, f"WORLD_PROGRESS_LINE_INVALID {line!r}")
        rows.append(tuple(int(value) for value in found.groups()))
    return rows


def make_sql(root, name, tables, sleep_in=None, invalid_in=None,
             gate_in=None):
    lines = ["-- synthetic world dump",
             "SET @OLD_CHARACTER_SET_CLIENT=@@CHARACTER_SET_CLIENT;"]
    for table in tables:
        lines += [
            f"DROP TABLE IF EXISTS `{table}`;",
            f"CREATE TABLE `{table}` (id INT PRIMARY KEY, v VARCHAR(120));",
        ]
        if gate_in == table:
            lines += [
                "CREATE TABLE IF NOT EXISTS `resume_gate` (v INT PRIMARY KEY);",
                "INSERT IGNORE INTO `resume_gate` VALUES (1);",
                "SELECT IF(ROW_COUNT()=1, SLEEP(15), 0);",
            ]
        for i in range(20):
            fill = ("x" if gate_in != table else "g") * 90
            lines.append(
                f"INSERT INTO `{table}` VALUES ({i}, '{fill}{i}');")
        if sleep_in == table:
            lines.append("SELECT SLEEP(20);")
        if invalid_in == table:
            lines.append("THIS IS NOT VALID SQL;")
        lines.append("UNLOCK TABLES;")
    path = root / name
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    path.chmod(0o600)
    return path


def start_query(root, engine, client, app_cnf, sql, timeout=20):
    server = m.start_server(engine, root / "config/mariadb.cnf",
                            root / "log/query.log")
    try:
        m.wait_server(client, app_cnf, root / "run/db.sock", server)
        return m.query(client, app_cnf, sql, timeout=timeout)
    finally:
        m.stop_server(server)


def world_tables(root, engine, client, app_cnf):
    result = start_query(
        root, engine, client, app_cnf,
        "SELECT TABLE_NAME FROM information_schema.TABLES "
        "WHERE TABLE_SCHEMA='world' AND TABLE_TYPE='BASE TABLE' "
        "ORDER BY TABLE_NAME;\n")
    check(result.returncode == 0, f"WORLD_TABLE_LIST_FAILED {result.stderr}")
    return [line for line in result.stdout.splitlines() if line]


def drop_world_and_clear_state(root, engine, client, app_cnf):
    names = world_tables(root, engine, client, app_cnf)
    if names:
        script = "USE world;\nSET FOREIGN_KEY_CHECKS=0;\n" + "".join(
            f"DROP TABLE IF EXISTS `{name}`;\n" for name in names)
        script += "SET FOREIGN_KEY_CHECKS=1;\n"
        result = start_query(root, engine, client, app_cnf, script)
        check(result.returncode == 0, f"WORLD_CLEAN_DROP_FAILED {result.stderr}")
    state = root / "dbdata/.loa-world-import"
    if state.exists():
        shutil.rmtree(state)
    check(world_tables(root, engine, client, app_cnf) == [],
          "WORLD_CLEAN_NOT_EMPTY")


def admin_snapshot(root, engine, client, app_cnf):
    result = start_query(
        root, engine, client, app_cnf,
        "SELECT id, username, sha_pass_hash, v, s, expansion FROM auth.account "
        "WHERE username='ADMIN';\n"
        "SELECT aa.id, aa.gmlevel, aa.RealmID FROM auth.account_access aa "
        "JOIN auth.account a ON a.id=aa.id WHERE a.username='ADMIN';\n")
    check(result.returncode == 0, f"ADMIN_SNAPSHOT_FAILED {result.stderr}")
    return result.stdout


def state_text(root):
    return (root / "dbdata/.loa-world-import/state").read_text(
        encoding="utf-8")


def wait_absent(*paths, timeout=10):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if all(not Path(p).exists() for p in paths):
            return
        time.sleep(0.1)
    raise CheckFailure(f"STALE_RUNTIME_PRESENT {paths}")


def verify_trainer_query(binary, root, engine, client, helper_root, app_cnf):
    """The world server's trainer query right after an import.

    MariaDB may have no row counts then. The query must still look the
    referenced trainers up by key: comparing all rows with all rows takes
    minutes with the real table, longer than a server start may take.
    """
    source = (REPO / "src/server/game/Globals/ObjectMgr.cpp").read_text(
        encoding="utf-8")
    body = source[source.index("void ObjectMgr::LoadTrainerSpell()"):]
    call = re.search(r'WorldDatabase\.Query\(((?:\s*"[^"\n]*")+)\);', body)
    check(call is not None, "TRAINER_QUERY_NOT_FOUND")
    query = "".join(re.findall(r'"([^"\n]*)"', call.group(1)))
    rows = [(entry, spell, spell % 7, entry % 5, spell % 3, entry % 90)
            for entry in range(1, 41) for spell in range(100, 150)]
    rows += [(900, -1, 0, 0, 0, 0), (901, -40, 0, 0, 0, 0),
             (901, 7, 1, 2, 3, 4), (902, -555, 0, 0, 0, 0)]
    dump = root / "world-trainer.sql"
    dump.write_text(
        "DROP TABLE IF EXISTS `npc_trainer`;\n"
        "CREATE TABLE `npc_trainer` (\n"
        "  `entry` mediumint unsigned NOT NULL DEFAULT 0,\n"
        "  `spell` mediumint NOT NULL DEFAULT 0,\n"
        "  `spellcost` int unsigned NOT NULL DEFAULT 0,\n"
        "  `reqskill` smallint unsigned NOT NULL DEFAULT 0,\n"
        "  `reqskillvalue` smallint unsigned NOT NULL DEFAULT 0,\n"
        "  `reqlevel` tinyint unsigned NOT NULL DEFAULT 0,\n"
        "  PRIMARY KEY (`entry`,`spell`)) ENGINE=InnoDB;\n"
        "INSERT INTO `npc_trainer` VALUES " +
        ",".join(str(row).replace(" ", "") for row in rows) + ";\n" +
        "".join(f"CREATE TABLE `after_{n}` (id INT PRIMARY KEY);\n"
                f"INSERT INTO `after_{n}` VALUES (1),(2),(3);\n"
                for n in range(12)),
        encoding="utf-8")
    dump.chmod(0o600)
    done = m.run_capture(world_args(binary, helper_root, client, dump, engine),
                         timeout=120)
    check(done.returncode == 0, f"TRAINER_IMPORT_FAILED {done.stderr}")
    keys = m.parse_credentials(helper_root / "config/db-credentials")
    root_cnf = root / "trainer-root.cnf"
    m.write_client_cnf(root_cnf, helper_root / "run/db.sock", "root",
                       keys["DB_ROOT_PASSWORD"])
    counted = start_query(
        helper_root, engine, client, root_cnf,
        "SELECT table_name FROM mysql.innodb_table_stats WHERE "
        "database_name='world' AND n_rows=0;\n"
        "SELECT COUNT(*) FROM mysql.innodb_table_stats WHERE "
        "database_name='world';\n")
    check(counted.returncode == 0 and counted.stdout.split() == ["13"],
          f"WORLD_ROWS_NOT_COUNTED {counted.stdout} {counted.stderr}")
    # Databases of earlier imports have tables without a count.
    uncounted = start_query(
        helper_root, engine, client, root_cnf,
        "DELETE FROM mysql.innodb_index_stats WHERE "
        "table_name='npc_trainer' AND stat_name LIKE 'n\\_diff%';\n"
        "UPDATE mysql.innodb_table_stats SET n_rows=0 WHERE "
        "table_name='npc_trainer';\nSELECT ROW_COUNT();\n")
    check(uncounted.returncode == 0 and uncounted.stdout.strip() == "1",
          f"TRAINER_STATISTICS {uncounted.stdout} {uncounted.stderr}")
    asked = start_query(helper_root, engine, client, app_cnf,
                        f"USE world; EXPLAIN {query};\nSELECT '--';\n"
                        f"{query};\n")
    check(asked.returncode == 0, f"TRAINER_QUERY_FAILED {asked.stderr}")
    plan, _, found = asked.stdout.partition("--\n")
    plan = [line.split("\t") for line in plan.splitlines()]
    check([row[2:6] for row in plan[:2]] ==
          [["b", "ALL", "NULL", "NULL"], ["a", "ref", "PRIMARY", "PRIMARY"]],
          f"TRAINER_QUERY_COMPARES_ALL_ROWS {plan}")
    want = {row for row in rows if row[1] > 0}
    want |= {(taker[0],) + row[1:] for taker in rows if taker[1] < 0
             for row in rows if row[0] == -taker[1]}
    got = [tuple(map(int, line.split("\t"))) for line in found.splitlines()]
    check(len(got) == len(want) == 2101 and set(got) == want,
          f"TRAINER_QUERY_ROWS {len(got)} {len(want)}")


def verify_world_import_check(binary, root, engine, client,
                              linux_build):
    runtime = m.make_runtime_fixture(root / "runtime", linux_build)
    helper_root = root / "valid"
    helper_root.mkdir()
    for name in ("run", "tmp", "log", "config", "dbdata"):
        (helper_root / name).mkdir()
        (helper_root / name).chmod(0o700)
    init = m.run_capture(m.init_args(binary, runtime, helper_root,
                                     engine=engine, client=client),
                         timeout=150)
    check(init.returncode == 0,
          f"WORLD_INIT_FIXTURE_FAILED {init.returncode} {init.stderr[-500:]}")
    creds = m.parse_credentials(helper_root / "config/db-credentials")
    app_cnf = root / "app.cnf"
    m.write_client_cnf(app_cnf, helper_root / "run/db.sock",
                       creds["DB_USER"], creds["DB_PASSWORD"])
    fixture_server = m.start_server(
        engine, helper_root / "config/mariadb.cnf",
        helper_root / "log/fixture.log")
    try:
        m.wait_server(client, app_cnf, helper_root / "run/db.sock",
                      fixture_server)
        fixture = m.run_capture(
            m.account_args(binary, helper_root, client, "Admin"),
            timeout=25, input_text="FixturePass!1\n")
    finally:
        m.stop_server(fixture_server)
    check(fixture.returncode == 0 and
          "COMPANION_DB_ACCOUNT_OK username=ADMIN id=" in fixture.stdout,
          f"WORLD_ADMIN_FIXTURE_CREATE_FAILED {fixture.stderr}")
    admin_before = admin_snapshot(helper_root, engine, client, app_cnf)
    check("\tADMIN\t" in admin_before, "WORLD_ADMIN_FIXTURE_MISSING")

    good_sql = make_sql(root, "world.sql", [
        "test_world_a", "test_world_b", "test_world_c"])
    args = world_args(binary, helper_root, client, good_sql, engine, 1024)

    uninit = root / "uninit"
    uninit.mkdir()
    for name in ("run", "tmp", "log", "config", "dbdata"):
        (uninit / name).mkdir()
        (uninit / name).chmod(0o700)
    no_init_sql = make_sql(root, "uninit-world.sql", ["only_table"])
    rejected = m.run_capture(
        world_args(binary, uninit, client, no_init_sql, engine, 1024),
        timeout=30)
    check(rejected.returncode != 0 and
          "code=DB_NOT_INITIALIZED" in rejected.stderr,
          f"WORLD_UNINIT_NOT_REJECTED {rejected.stderr}")

    missing = m.run_capture(
        world_args(binary, helper_root, client,
                   root / "missing-world.sql", engine, 1024), timeout=30)
    check(missing.returncode != 0 and "code=WORLD_SQL_UNSAFE" in missing.stderr,
          f"WORLD_MISSING_NOT_REJECTED {missing.stderr}")

    link_sql = root / "world-link.sql"
    link_sql.symlink_to(good_sql)
    symlink = m.run_capture(
        world_args(binary, helper_root, client, link_sql, engine, 1024),
        timeout=30)
    check(symlink.returncode != 0 and
          "code=WORLD_SQL_UNSAFE" in symlink.stderr,
          f"WORLD_SYMLINK_NOT_REJECTED {symlink.stderr}")

    unsafe_sql = make_sql(root, "world-unsafe.sql", ["only_table"])
    unsafe_sql.chmod(0o660)
    unsafe = m.run_capture(
        world_args(binary, helper_root, client, unsafe_sql, engine, 1024),
        timeout=30)
    check(unsafe.returncode != 0 and "code=WORLD_SQL_UNSAFE" in unsafe.stderr,
          f"WORLD_MODE_NOT_REJECTED {unsafe.stderr}")

    invalid_sql = root / "world-invalid.sql"
    invalid_sql.write_text("-- no tables here\nSELECT 1;\n",
                           encoding="utf-8")
    invalid_sql.chmod(0o600)
    invalid = m.run_capture(
        world_args(binary, helper_root, client, invalid_sql, engine, 1024),
        timeout=30)
    check(invalid.returncode != 0 and
          "code=WORLD_SQL_INVALID" in invalid.stderr,
          f"WORLD_INVALID_NOT_REJECTED {invalid.stderr}")
    check(not (helper_root / "dbdata/.loa-world-import").exists(),
          "WORLD_INVALID_LEFT_STATE")

    server = m.start_server(engine, helper_root / "config/mariadb.cnf",
                            helper_root / "log/busy.log")
    try:
        m.wait_server(client, app_cnf, helper_root / "run/db.sock", server)
        busy = m.run_capture(args, timeout=30)
        check(busy.returncode != 0 and
              "code=DB_ALREADY_RUNNING" in busy.stderr,
              f"WORLD_BUSY_NOT_REJECTED {busy.stderr}")
    finally:
        m.stop_server(server)

    lock_path = helper_root / "run/.db-init.lock"
    lock_fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = m.run_capture(args, timeout=30)
        check(locked.returncode != 0 and
              "code=WORLD_IMPORT_LOCKED" in locked.stderr,
              f"WORLD_LOCK_NOT_REJECTED {locked.stderr}")
    finally:
        fcntl.flock(lock_fd, fcntl.LOCK_UN)
        os.close(lock_fd)

    # The app's WorldContent check relies on exactly these file names.
    world_dir = helper_root / "dbdata/world"
    check(world_dir.is_dir() and not list(world_dir.glob("*.frm")),
          "WORLD_NOT_EMPTY_AFTER_INIT")
    twice = m.run_capture(args + ["--progress", "--progress"], timeout=30)
    check(twice.returncode != 0 and "code=INVALID_ARGUMENT" in twice.stderr,
          f"WORLD_PROGRESS_FLAG_TWICE {twice.stderr}")
    imported = m.run_capture(args + ["--progress"], timeout=180)
    size = good_sql.stat().st_size
    rows = progress_lines(imported.stdout)
    check(rows[0] == (0, 3, 0, size) and rows == sorted(rows) and
          rows[-1] == (3, 3, size, size) and
          {row[0] for row in rows} == {0, 1, 2, 3},
          f"WORLD_PROGRESS_INVALID {rows}")
    check(imported.returncode == 0 and
          "COMPANION_DB_WORLD_IMPORT_OK tables=3" in imported.stdout,
          f"WORLD_FRESH_IMPORT_FAILED {imported.returncode} {imported.stderr}")
    check(creds["DB_PASSWORD"] not in imported.stdout + imported.stderr and
          creds["DB_ROOT_PASSWORD"] not in imported.stdout + imported.stderr,
          "WORLD_SECRET_ECHOED")
    state_dir = helper_root / "dbdata/.loa-world-import"
    check((state_dir.stat().st_mode & 0o777) == 0o700,
          "WORLD_STATE_DIR_MODE")
    state_file = state_dir / "state"
    state = state_text(helper_root)
    check(len(list(world_dir.glob("*.frm"))) == 3,
          "WORLD_TABLE_FILES_MISSING_AFTER_IMPORT")
    check("format=loa-world-import/v1" in state and
          "state=complete" in state and "expected_tables=3" in state and
          "chunks=3" in state,
          f"WORLD_STATE_INVALID {state}")
    check((state_file.stat().st_mode & 0o777) == 0o600,
          "WORLD_STATE_FILE_MODE")
    check(len(list(state_dir.glob("chunk_*.done"))) == 3,
          "WORLD_CHECKPOINT_MISSING")
    for checkpoint in state_dir.glob("chunk_*.done"):
        check((checkpoint.stat().st_mode & 0o777) == 0o600,
              "WORLD_CHECKPOINT_MODE")
    wait_absent(helper_root / "run/db.sock",
                helper_root / "run/mariadb.pid")

    verify = start_query(
        helper_root, engine, client, app_cnf,
        "SELECT COUNT(*) FROM information_schema.TABLES "
        "WHERE TABLE_SCHEMA='world' AND TABLE_TYPE='BASE TABLE';\n"
        "SELECT COUNT(*) FROM world.test_world_a;\n"
        "SELECT id, v FROM world.test_world_b WHERE id=7;\n"
        "SELECT COUNT(*) FROM world.test_world_c;\n")
    check(verify.returncode == 0 and
          verify.stdout.splitlines() == [
              "3", "20", "7\t" + "x" * 90 + "7", "20"],
          f"WORLD_FRESH_DATA_INVALID {verify.returncode} "
          f"{verify.stdout!r} {verify.stderr}")
    check(admin_snapshot(helper_root, engine, client, app_cnf) == admin_before,
          "WORLD_IMPORT_CHANGED_AUTH_ADMIN")

    for log_name in ("world-import-sql.log", "mariadb-world-import.log"):
        log_path = helper_root / "log" / log_name
        if log_path.exists():
            log_text = log_path.read_text(encoding="utf-8", errors="replace")
            check(creds["DB_PASSWORD"] not in log_text and
                  creds["DB_ROOT_PASSWORD"] not in log_text,
                  f"WORLD_SECRET_IN_LOG {log_name}")

    repeat = m.run_capture(args, timeout=60)
    check(repeat.returncode == 0 and
          "COMPANION_DB_WORLD_IMPORT_OK already=yes tables=3" in repeat.stdout,
          f"WORLD_REPEAT_NOT_IDEMPOTENT {repeat.returncode} {repeat.stderr}")
    changed_sql = make_sql(root, "world-changed.sql", [
        "test_world_a", "test_world_b", "test_world_c", "extra"])
    changed = m.run_capture(
        world_args(binary, helper_root, client, changed_sql, engine, 1024),
        timeout=60)
    check(changed.returncode != 0 and
          "code=WORLD_SQL_CHANGED" in changed.stderr,
          f"WORLD_CHANGED_NOT_REJECTED {changed.stderr}")
    check(world_tables(helper_root, engine, client, app_cnf) ==
          ["test_world_a", "test_world_b", "test_world_c"],
          "WORLD_CHANGED_MUTATED_TABLES")

    shutil.rmtree(state_dir)
    populated = m.run_capture(args, timeout=60)
    check(populated.returncode != 0 and
          "code=WORLD_ALREADY_POPULATED" in populated.stderr,
          f"WORLD_POPULATED_NOT_REJECTED {populated.stderr}")
    check(len(world_tables(helper_root, engine, client, app_cnf)) == 3,
          "WORLD_POPULATED_MUTATED_TABLES")

    state_dir.mkdir(mode=0o700)
    state_file.write_text(
        "format=loa-world-import/v1\nstate=in_progress\nsql_sha256=bad\n",
        encoding="utf-8")
    state_file.chmod(0o600)
    corrupt = m.run_capture(args, timeout=30)
    check(corrupt.returncode != 0 and
          "code=WORLD_IMPORT_STATE_INVALID" in corrupt.stderr,
          f"WORLD_CORRUPT_STATE_NOT_REJECTED {corrupt.stderr}")
    drop_world_and_clear_state(helper_root, engine, client, app_cnf)

    resume_sql = make_sql(root, "world-resume.sql", [
        "test_world_a", "test_world_b", "test_world_c"],
        gate_in="test_world_b")
    resume_args = world_args(binary, helper_root, client, resume_sql,
                             engine, 1024)
    interrupt_at_gate(resume_args, helper_root, client, app_cnf)
    check("state=in_progress" in state_text(helper_root),
          "WORLD_RESUME_STATE_NOT_PENDING")
    first_part = int(re.search(r"^chunk_1=(\d+):", state_text(helper_root),
                               re.M).group(1))
    resumed = m.run_capture(resume_args + ["--progress"], timeout=120)
    check(resumed.returncode == 0 and
          "COMPANION_DB_WORLD_IMPORT_RESUME done=1 total=3" in resumed.stdout
          and "COMPANION_DB_WORLD_IMPORT_OK tables=4" in resumed.stdout,
          f"WORLD_RESUME_FAILED {resumed.returncode} {resumed.stderr}")
    # What the earlier run did counts as done, and only from finished parts.
    size = resume_sql.stat().st_size
    rows = progress_lines(resumed.stdout)
    check(rows[0] == (1, 3, first_part, size) and rows == sorted(rows) and
          rows[-1] == (3, 3, size, size),
          f"WORLD_RESUME_PROGRESS_INVALID {rows}")
    verify = start_query(
        helper_root, engine, client, app_cnf,
        "SELECT COUNT(*) FROM world.test_world_a;\n"
        "SELECT COUNT(*) FROM world.test_world_b;\n"
        "SELECT COUNT(*) FROM world.test_world_c;\n"
        "SELECT COUNT(*) FROM world.resume_gate;\n")
    check(verify.returncode == 0 and
          verify.stdout.splitlines() == ["20", "20", "20", "1"],
          f"WORLD_RESUME_DATA_INVALID {verify.stdout!r} {verify.stderr}")
    check(admin_snapshot(helper_root, engine, client, app_cnf) == admin_before,
          "WORLD_RESUME_CHANGED_AUTH_ADMIN")
    drop_world_and_clear_state(helper_root, engine, client, app_cnf)

    # Start over with another package: only for an unfinished import.
    over = ["--discard-unfinished"]
    other_sql = make_sql(root, "world-other.sql", ["other_a", "other_b"])
    other_args = world_args(binary, helper_root, client, other_sql, engine,
                            1024)
    interrupt_at_gate(resume_args, helper_root, client, app_cnf)
    before = world_tables(helper_root, engine, client, app_cnf)
    refused = m.run_capture(other_args, timeout=60)
    check(refused.returncode != 0 and
          "code=WORLD_SQL_CHANGED" in refused.stderr and
          len(before) >= 2 and before == world_tables(
              helper_root, engine, client, app_cnf),
          f"WORLD_OTHER_PACKAGE_NOT_REFUSED {refused.stderr}")
    twice = m.run_capture(other_args + over + over, timeout=30)
    check(twice.returncode != 0 and "code=INVALID_ARGUMENT" in twice.stderr,
          f"WORLD_DISCARD_FLAG_TWICE {twice.stderr}")

    # Fails while the tables are removed. The finished parts must be forgotten
    # by then, or the next run would skip tables that are gone.
    seen = root / "seen-at-drop"
    broken_client = root / "broken-client.sh"
    broken_client.write_text(
        "#!/bin/sh\n"
        f"sql=$(mktemp {root}/sql.XXXXXX)\n"
        "cat > \"$sql\"\n"
        "if head -n 1 \"$sql\" | grep -q '^USE world;'; then\n"
        f"  ls {state_dir} > {seen}\n"
        f"  echo 'DROP TABLE world.test_world_a;' | {client} \"$@\"\n"
        "  exit 1\n"
        "fi\n"
        f"{client} \"$@\" < \"$sql\"\n", encoding="utf-8")
    broken_client.chmod(0o700)
    halfway = m.run_capture(
        world_args(binary, helper_root, broken_client, other_sql, engine,
                   1024) + over, timeout=60)
    check(halfway.returncode != 0 and
          "code=WORLD_IMPORT_ROLLBACK_FAILED" in halfway.stderr and
          "DISCARDED" not in halfway.stdout,
          f"WORLD_DISCARD_FAILURE_HIDDEN {halfway.stdout} {halfway.stderr}")
    check(seen.read_text(encoding="utf-8").split() == ["state"],
          f"WORLD_DISCARD_ORDER {seen.read_text(encoding='utf-8')!r}")
    check("test_world_a" not in world_tables(helper_root, engine, client,
                                             app_cnf) and
          "state=in_progress" in state_text(helper_root),
          "WORLD_DISCARD_FAILURE_STATE")
    again = m.run_capture(resume_args, timeout=120)
    check(again.returncode == 0 and
          "COMPANION_DB_WORLD_IMPORT_OK tables=4" in again.stdout,
          f"WORLD_CONTINUE_AFTER_DISCARD_FAILED {again.stderr}")
    drop_world_and_clear_state(helper_root, engine, client, app_cnf)

    interrupt_at_gate(resume_args, helper_root, client, app_cnf)
    replaced = m.run_capture(other_args + over, timeout=120)
    check(replaced.returncode == 0 and
          "COMPANION_DB_WORLD_IMPORT_DISCARDED\n" in replaced.stdout and
          "COMPANION_DB_WORLD_IMPORT_OK tables=2" in replaced.stdout and
          "RESUME" not in replaced.stdout,
          f"WORLD_START_OVER_FAILED {replaced.stdout} {replaced.stderr}")
    check(world_tables(helper_root, engine, client, app_cnf) ==
          ["other_a", "other_b"], "WORLD_START_OVER_TABLES")
    check(admin_snapshot(helper_root, engine, client, app_cnf) == admin_before,
          "WORLD_START_OVER_CHANGED_AUTH_ADMIN")

    # A finished database stays, with and without its journal.
    for sql_args, want in ((other_args, "already=yes tables=2"),
                           (args, "code=WORLD_SQL_CHANGED")):
        kept = m.run_capture(sql_args + over, timeout=60)
        check(want in kept.stdout + kept.stderr and
              "DISCARDED" not in kept.stdout,
              f"WORLD_FINISHED_REPLACED {kept.stdout} {kept.stderr}")
    shutil.rmtree(state_dir)
    kept = m.run_capture(args + over, timeout=60)
    check("code=WORLD_ALREADY_POPULATED" in kept.stderr,
          f"WORLD_WITHOUT_JOURNAL_REPLACED {kept.stdout} {kept.stderr}")
    check(world_tables(helper_root, engine, client, app_cnf) ==
          ["other_a", "other_b"], "WORLD_FINISHED_TABLES_CHANGED")
    drop_world_and_clear_state(helper_root, engine, client, app_cnf)

    plain = m.run_capture(world_args(binary, helper_root, client, good_sql,
                                     engine, 1024), timeout=180)
    check(plain.returncode == 0 and not progress_lines(plain.stdout) and
          len(plain.stdout.splitlines()) == 1,
          f"WORLD_PROGRESS_WITHOUT_FLAG {plain.stdout!r} {plain.stderr}")
    drop_world_and_clear_state(helper_root, engine, client, app_cnf)

    verify_trainer_query(binary, root, engine, client, helper_root, app_cnf)
    drop_world_and_clear_state(helper_root, engine, client, app_cnf)

    timeout_sql = make_sql(root, "world-timeout.sql",
                           ["timeout_a", "timeout_b"], sleep_in="timeout_b")
    timed = m.run_capture(
        world_args(binary, helper_root, client, timeout_sql, engine,
                   1024, chunk_timeout=1), timeout=60)
    check(timed.returncode != 0 and
          "code=WORLD_SQL_IMPORT_FAILED detail=chunk=1" in timed.stderr,
          f"WORLD_TIMEOUT_NOT_FAILED {timed.returncode} {timed.stderr}")
    check(not state_dir.exists(), "WORLD_TIMEOUT_LEFT_STATE")
    wait_absent(helper_root / "run/db.sock",
                helper_root / "run/mariadb.pid")
    check(world_tables(helper_root, engine, client, app_cnf) == [],
          "WORLD_TIMEOUT_LEFT_TABLES")

    error_sql = make_sql(root, "world-error.sql",
                         ["error_a", "error_b"], invalid_in="error_b")
    errored = m.run_capture(
        world_args(binary, helper_root, client, error_sql, engine, 1024),
        timeout=60)
    check(errored.returncode != 0 and
          "code=WORLD_SQL_IMPORT_FAILED detail=chunk=1" in errored.stderr,
          f"WORLD_ERROR_NOT_FAILED {errored.returncode} {errored.stderr}")
    check(not state_dir.exists(), "WORLD_ERROR_LEFT_STATE")
    check(world_tables(helper_root, engine, client, app_cnf) == [],
          "WORLD_ERROR_LEFT_TABLES")

    retry_sql = make_sql(root, "world-retry.sql", ["retry_a", "retry_b"])
    retried = m.run_capture(
        world_args(binary, helper_root, client, retry_sql, engine, 1024),
        timeout=120)
    check(retried.returncode == 0 and
          "COMPANION_DB_WORLD_IMPORT_OK tables=2" in retried.stdout,
          f"WORLD_RETRY_AFTER_ROLLBACK_FAILED {retried.stderr}")
    check(admin_snapshot(helper_root, engine, client, app_cnf) == admin_before,
          "WORLD_ROLLBACK_CHANGED_AUTH_ADMIN")

    cases = ("uninitialized,missing,symlink,mode,invalid_sql,busy,lock,"
             "fresh_multi_chunk,admin_preserved,idempotent,changed,"
             "populated,corrupt_state,resume_after_kill,start_over,"
             "start_over_interrupted,finished_never_replaced,"
             "trainer_query,timeout_rollback,"
             "sql_error_rollback,retry_after_rollback")
    return cases


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--linux-build", default=str(DEFAULT_LINUX_BUILD))
    parser.add_argument("--engine", default=str(DEFAULT_ENGINE))
    parser.add_argument("--client", default=str(DEFAULT_CLIENT))
    parser.add_argument("--report", default="")
    args = parser.parse_args()
    lines = []

    def emit(text=""):
        print(text)
        lines.append(text)

    temp_root = Path(tempfile.mkdtemp(prefix="cwi-", dir="/tmp"))
    try:
        os.chmod(temp_root, 0o700)
        linux_build = Path(args.linux_build)
        engine = Path(args.engine)
        client = Path(args.client)
        check(engine.is_file() and os.access(engine, os.X_OK),
              f"MISSING_LINUX_ENGINE {engine}")
        if not client.is_file():
            found = shutil.which("mariadb") or shutil.which("mysql")
            check(found is not None, f"MISSING_SQL_CLIENT {client}")
            client = Path(found)
        check(client.is_file() and os.access(client, os.X_OK),
              f"SQL_CLIENT_NOT_EXECUTABLE {client}")
        binary = temp_root / "companion_db"
        m.compile_host(binary)
        cases = verify_world_import_check(binary, temp_root, engine, client,
                                          linux_build)
        emit(f"cases={cases} host_only=yes")
        emit("COMPANION_WORLD_IMPORT_CHECK_PASS")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 0
    except CheckFailure as exc:
        emit(f"COMPANION_WORLD_IMPORT_CHECK_FAIL: {exc}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 1
    finally:
        shutil.rmtree(temp_root, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
