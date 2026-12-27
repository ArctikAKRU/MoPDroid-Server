#!/usr/bin/env python3
"""Reproducible Linux authserver offline update-only check.

Runs automatically under a disposable qdb instance when needed:
  python3 tests/authserver_update_only_check.py --binary /path/to/authserver

Uses a minimal synthetic auth base containing only updater tables, invalid
RealmServerPort/PID settings, and synthetic updates to verify that
--update-databases-only/-u creates, populates, updates, repeats idempotently,
rejects invalid updates, and recovers without preparing statements or
starting the auth listener.
"""
import argparse
import fcntl
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_BINARY = Path("/work/build/linux-x64/src/server/authserver/authserver")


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
    if os.environ.get("AUTHSERVER_UPDATE_ONLY_WRAPPED") == "1":
        raise TestFailure("NO_DISPOSABLE_DB: qdb did not provide MYSQL_UNIX_PORT")
    env = os.environ.copy()
    env["AUTHSERVER_UPDATE_ONLY_WRAPPED"] = "1"
    cmd = ["qdb", "authserver_update_only", sys.executable, os.path.abspath(__file__)]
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


def write_config(path, workdir, dbname, source_dir, client):
    logs = workdir / "Logs"
    logs.mkdir(exist_ok=True)
    db_port = os.environ.get("MYSQL_TCP_PORT", "3306")
    conf = f"""[authserver]
LogsDir = "{logs}"
RealmServerPort = 99999
BindIP = "127.0.0.1"
PidFile = "{workdir / 'authserver.pid'}"
SourceDirectory = "{source_dir}"
MySQLExecutable = "{client}"
LoginDatabaseInfo = "127.0.0.1;{db_port};root;;{dbname}"
LoginDatabase.WorkerThreads = 1
LoginDatabase.SynchThreads = 1
Updates.EnableDatabases = 1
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


def write_minimal_base(source):
    base = source / "sql/base/auth.sql"
    base.parent.mkdir(parents=True)
    (source / "sql/updates/master/auth").mkdir(parents=True)
    base.write_text("""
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
('$/sql/updates/master/auth', 'RELEASED');
""")


def add_update(source, filename, sql):
    path = source / "sql/updates/master/auth" / filename
    path.write_text(sql)
    return path


def run_update_only(binary, config, workdir, output, extra_args, timeout):
    env = os.environ.copy()
    env["TMPDIR"] = str(workdir)
    with open(output, "wb") as log:
        try:
            proc = subprocess.run(
                [str(binary), "-c", str(config)] + extra_args,
                cwd=str(workdir),
                env=env,
                stdin=subprocess.DEVNULL,
                stdout=log,
                stderr=subprocess.STDOUT,
                timeout=timeout,
            )
        except subprocess.TimeoutExpired as exc:
            raise TestFailure(f"TIMEOUT {timeout}s\n{tail(output)}") from exc
    return proc.returncode, Path(output).read_text(errors="replace")


def run_ok(binary, config, workdir, output, extra_args, timeout):
    rc, text = run_update_only(binary, config, workdir, output, extra_args, timeout)
    check(rc == 0, f"EXPECTED_EXIT_0 rc={rc}\n{tail(output)}")
    return text


def run_failed(binary, config, workdir, output, extra_args, timeout):
    rc, text = run_update_only(binary, config, workdir, output, extra_args, timeout)
    check(rc == 1, f"EXPECTED_EXIT_1 rc={rc}\n{tail(output)}")
    return text


def assert_cleanup(workdir):
    check(not (workdir / "create_table.sql").exists(), "CREATE_TABLE_SQL_NOT_CLEANED")
    check(not list(workdir.glob("tc-db-update-*")), "DB_UPDATE_TEMP_DIRECTORY_LEFT")
    check(not (workdir / "authserver.pid").exists(), "PID_FILE_CREATED_IN_UPDATE_ONLY")


def main():
    parser = argparse.ArgumentParser(description="Authserver offline database updater verification")
    parser.add_argument("--binary", default=os.environ.get("AUTHSERVER_BIN", str(DEFAULT_BINARY)))
    parser.add_argument("--timeout", type=float, default=20.0)
    args = parser.parse_args()
    binary = Path(args.binary)

    sock = ensure_qdb()
    client = find_client()
    check(binary.is_file() and os.access(binary, os.X_OK), f"MISSING_BINARY: {binary}")

    tmp = Path(tempfile.mkdtemp(prefix="authserver-updateonly.", dir="/tmp"))
    source = tmp / "source"
    write_minimal_base(source)

    dbname = f"authupdonly_{os.getpid()}_{uuid.uuid4().hex[:8]}"
    config = tmp / "authserver.conf"
    write_config(config, tmp, dbname, source, client)
    results = []
    try:
        first = "2099_01_01_00_synthetic_update_only_first.sql"
        add_update(source, first, """
CREATE TABLE synthetic_marks (
  id INT NOT NULL PRIMARY KEY,
  label VARCHAR(64) NOT NULL
) ENGINE=InnoDB;
INSERT INTO synthetic_marks (id, label) VALUES (1, 'first');
""")

        text = run_ok(binary, config, tmp, tmp / "run1.out",
                      ["--update-databases-only"], args.timeout)
        for needle in ("Creating database", "Database Auth is empty, auto populating it...",
                       f'Applying update "{first}"', ">> Applied 1 query.",
                       "Database updates completed."):
            check(needle in text, f"RUN1_LOG_MISSING {needle!r}\n{tail(tmp / 'run1.out')}")
        for needle in ("Started auth database connection pool.", "Halting process..."):
            check(needle not in text, f"RUN1_STARTED_SERVER {needle!r}\n{tail(tmp / 'run1.out')}")
        check(db_exec(client, sock,
                      "SELECT CONCAT(id, ':', label) FROM synthetic_marks ORDER BY id;",
                      db=dbname) == "1:first", "RUN1_UPDATE_DATA_MISSING")
        check(db_exec(client, sock,
                      f"SELECT COUNT(*) FROM updates WHERE name='{first}';",
                      db=dbname) == "1", "RUN1_BOOKKEEPING_MISSING")
        assert_cleanup(tmp)
        results.append("AUTO_CREATE_POPULATE_UPDATE_MINIMAL_SCHEMA_OK")

        text = run_ok(binary, config, tmp, tmp / "run2.out", ["-u"], args.timeout)
        check(">> Auth database is up-to-date!" in text,
              f"REPEAT_NOT_UP_TO_DATE\n{tail(tmp / 'run2.out')}")
        for needle in ('Applying update "', "Creating database", "is empty, auto populating it"):
            check(needle not in text,
                  f"REPEAT_UNEXPECTED {needle!r}\n{tail(tmp / 'run2.out')}")
        check("Database updates completed." in text,
              f"REPEAT_COMPLETION_LOG_MISSING\n{tail(tmp / 'run2.out')}")
        check(db_exec(client, sock, "SELECT COUNT(*) FROM synthetic_marks;",
                      db=dbname) == "1", "REPEAT_CHANGED_DATA")
        assert_cleanup(tmp)
        results.append("REPEAT_SHORT_OPTION_IDEMPOTENT_OK")

        bad = "2099_01_01_01_synthetic_update_only_bad.sql"
        bad_path = add_update(source, bad, """
INSERT INTO synthetic_marks (id, label) VALUES (999, 'must-rollback');
THIS IS NOT VALID SQL;
""")
        text = run_failed(binary, config, tmp, tmp / "run3.out", ["-u"], args.timeout)
        check(f'Applying update "{bad}"' in text,
              f"BAD_UPDATE_NOT_ATTEMPTED\n{tail(tmp / 'run3.out')}")
        check("Applying of file" in text and "failed!" in text,
              f"BAD_UPDATE_NOT_REPORTED\n{tail(tmp / 'run3.out')}")
        check("Database updates completed." not in text,
              f"BAD_UPDATE_REPORTED_SUCCESS\n{tail(tmp / 'run3.out')}")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM updates WHERE name LIKE '2099_%';",
                      db=dbname) == "1", "BAD_UPDATE_WAS_RECORDED")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM synthetic_marks WHERE id=999;",
                      db=dbname) == "0", "BAD_UPDATE_DML_NOT_ROLLED_BACK")
        assert_cleanup(tmp)
        results.append("INVALID_UPDATE_REJECTED_AND_ROLLED_BACK_OK")

        bad_path.unlink()
        recovered = "2099_01_01_02_synthetic_update_only_recovered.sql"
        add_update(source, recovered,
                   "INSERT INTO synthetic_marks (id, label) VALUES (2, 'recovered');\n")
        text = run_ok(binary, config, tmp, tmp / "run4.out",
                      ["--update-databases-only"], args.timeout)
        check(f'Applying update "{recovered}"' in text,
              f"RECOVERY_NOT_APPLIED\n{tail(tmp / 'run4.out')}")
        check(f'Applying update "{bad}"' not in text,
              f"BAD_UPDATE_RETRIED\n{tail(tmp / 'run4.out')}")
        check(db_exec(client, sock,
                      "SELECT GROUP_CONCAT(id ORDER BY id) FROM synthetic_marks;",
                      db=dbname) == "1,2", "RECOVERY_DATA_WRONG")
        check(db_exec(client, sock,
                      "SELECT GROUP_CONCAT(name ORDER BY name) FROM updates WHERE name LIKE '2099_%';",
                      db=dbname) == f"{first},{recovered}", "RECOVERY_BOOKKEEPING_WRONG")
        assert_cleanup(tmp)
        results.append("RECOVERY_AFTER_FAILED_UPDATE_OK")

        killed = "2099_01_01_03_synthetic_update_only_killed.sql"
        add_update(source, killed, """
INSERT INTO synthetic_marks (id, label) VALUES (3, 'before-kill');
SELECT SLEEP(2);
INSERT INTO synthetic_marks (id, label) VALUES (4, 'after-kill');
""")
        kill_output = tmp / "run5-kill.out"
        env = os.environ.copy()
        env["TMPDIR"] = str(tmp)
        with open(kill_output, "wb") as log:
            kill_proc = subprocess.Popen(
                [str(binary), "-c", str(config), "-u"],
                cwd=str(tmp), env=env, stdin=subprocess.DEVNULL,
                stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            deadline = time.monotonic() + 10
            saw_sleep = False
            while time.monotonic() < deadline:
                if kill_proc.poll() is not None:
                    raise TestFailure(f"SIGKILL_UPDATER_EXITED_EARLY rc={kill_proc.returncode}\n{tail(kill_output)}")
                sleeping = db_exec(
                    client, sock,
                    "SELECT COUNT(*) FROM information_schema.PROCESSLIST "
                    "WHERE INFO LIKE 'SELECT SLEEP(%';")
                if sleeping.strip() == "1":
                    saw_sleep = True
                    break
                time.sleep(0.05)
            check(saw_sleep, f"SIGKILL_UPDATER_NEVER_ENTERED_UPDATE\n{tail(kill_output)}")
            os.killpg(kill_proc.pid, signal.SIGKILL)
            kill_proc.wait(timeout=5)
        finally:
            if kill_proc.poll() is None:
                kill_proc.kill()
                kill_proc.wait(timeout=5)
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            sleeping = db_exec(
                client, sock,
                "SELECT COUNT(*) FROM information_schema.PROCESSLIST "
                "WHERE INFO LIKE 'SELECT SLEEP(%';")
            if sleeping.strip() == "0":
                break
            time.sleep(0.1)
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM synthetic_marks WHERE id IN (3, 4);",
                      db=dbname) == "0", "SIGKILL_UPDATE_DML_NOT_ROLLED_BACK")
        check(db_exec(client, sock,
                      f"SELECT COUNT(*) FROM updates WHERE name='{killed}';",
                      db=dbname) == "0", "SIGKILL_UPDATE_WAS_RECORDED")
        stale_before = set(tmp.glob("tc-db-update-*"))
        check(len(stale_before) <= 1, f"UNEXPECTED_TEMP_LEFTOVERS {stale_before}")
        live_dir = tmp / "tc-db-update-live-synthetic"
        live_dir.mkdir(mode=0o700)
        live_lock = open(live_dir / ".lock", "w")
        fcntl.flock(live_lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        recent_legacy = tmp / "tc-db-update-recent-legacy"
        recent_legacy.mkdir()
        old_legacy = tmp / "tc-db-update-old-legacy"
        old_legacy.mkdir()
        old_time = time.time() - 3600
        os.utime(old_legacy, (old_time, old_time))
        text = run_ok(binary, config, tmp, tmp / "run6-recover.out",
                      ["-u"], args.timeout)
        check(f'Applying update "{killed}"' in text,
              f"SIGKILL_RECOVERY_NOT_APPLIED\n{tail(tmp / 'run6-recover.out')}")
        check(db_exec(client, sock,
                      "SELECT GROUP_CONCAT(id ORDER BY id) FROM synthetic_marks;",
                      db=dbname) == "1,2,3,4", "SIGKILL_RECOVERY_DATA_WRONG")
        check(db_exec(client, sock,
                      f"SELECT COUNT(*) FROM updates WHERE name='{killed}';",
                      db=dbname) == "1", "SIGKILL_RECOVERY_BOOKKEEPING_MISSING")
        stale_after = set(tmp.glob("tc-db-update-*"))
        check(live_dir in stale_after, "LIVE_TEMP_DIRECTORY_REMOVED")
        check(recent_legacy in stale_after, "RECENT_LEGACY_TEMP_DIRECTORY_REMOVED")
        check(old_legacy not in stale_after, "OLD_LEGACY_TEMP_DIRECTORY_NOT_CLEANED")
        check(stale_after == {live_dir, recent_legacy},
              f"SIGKILL_RECOVERY_LEFT_STALE_TEMP_DIRECTORY {stale_after}")
        live_lock.close()
        for leftover in stale_after:
            shutil.rmtree(leftover)
        assert_cleanup(tmp)
        results.append("SIGKILL_MID_UPDATE_RECOVERY_OK")
        results.append("STALE_TEMP_CLEANUP_PRESERVES_LIVE_AND_RECENT_DIRS_OK")

        for item in results:
            print(f"ASSERT_OK: {item}")
        print("AUTHSERVER_UPDATE_ONLY_PASS")
        return 0
    finally:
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
