#!/usr/bin/env python3
"""Reproducible Linux authserver database auto-setup/update check.

Runs automatically under a disposable qdb instance when needed:
  python3 tests/authserver_db_update_check.py --binary /path/to/authserver

Uses a synthetic source tree containing the shipped auth base schema and
synthetic updates, then verifies noninteractive database creation/population,
incremental update application, invalid-update rejection with rollback, and
recovery after removing the bad update.
"""
import argparse
import os
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
BASE_SQL = REPO / "sql/base/auth.sql"
DEFAULT_BINARY = Path("/work/build/linux-x64/src/server/authserver/authserver")


class TestFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise TestFailure(message)


def tail(path, lines=40):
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
    if os.environ.get("AUTHSERVER_DBUPDATE_WRAPPED") == "1":
        raise TestFailure("NO_DISPOSABLE_DB: qdb did not provide MYSQL_UNIX_PORT")
    env = os.environ.copy()
    env["AUTHSERVER_DBUPDATE_WRAPPED"] = "1"
    cmd = ["qdb", "authserver_db_update", sys.executable, os.path.abspath(__file__)]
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


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def write_config(path, workdir, port, dbname, source_dir, client):
    logs = workdir / "Logs"
    logs.mkdir(exist_ok=True)
    pidfile = workdir / "authserver.pid"
    db_port = os.environ.get("MYSQL_TCP_PORT", "3306")
    conf = f"""[authserver]
LogsDir = "{logs}"
MaxPingTime = 30
RealmServerPort = {port}
BindIP = "127.0.0.1"
PidFile = "{pidfile}"
UseProcessors = 0
ProcessPriority = 0
RealmsStateUpdateDelay = 20
WrongPass.MaxCount = 0
WrongPass.BanTime = 600
WrongPass.BanType = 0
StrictVersionCheck = 0
BanExpiryCheckInterval = 60
SourceDirectory = "{source_dir}"
MySQLExecutable = "{client}"
IPLocationFile = ""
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
Appender.Auth=2,3,0,Auth.log,w
Logger.root=3,Console Auth
Console.Enable = 0
"""
    path.write_text(conf)
    return pidfile


def start_authserver(binary, config, workdir, output, tmpdir=None):
    env = os.environ.copy()
    env["TMPDIR"] = str(workdir if tmpdir is None else tmpdir)
    with open(output, "wb") as log:
        proc = subprocess.Popen(
            [str(binary), "-c", str(config)],
            cwd=str(workdir),
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
    return proc


def wait_ready(proc, port, pidfile, output, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        rc = proc.poll()
        if rc is not None:
            raise TestFailure(f"EXITED_BEFORE_READY rc={rc}\n{tail(output)}")
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.25):
                pass
        except OSError:
            time.sleep(0.1)
            continue
        try:
            recorded = int(pidfile.read_text().strip())
        except (OSError, ValueError):
            time.sleep(0.05)
            continue
        check(recorded == proc.pid, f"PIDFILE_MISMATCH recorded={recorded} child={proc.pid}")
        return
    raise TestFailure(f"NOT_READY within {timeout}s\n{tail(output)}")


def wait_exit(proc, output, timeout):
    try:
        return proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        raise TestFailure(f"DID_NOT_EXIT within {timeout}s\n{tail(output)}") from exc


def stop_gracefully(proc, output, timeout):
    check(proc.poll() is None, f"PROCESS_ALREADY_GONE\n{tail(output)}")
    proc.send_signal(signal.SIGTERM)
    rc = wait_exit(proc, output, timeout)
    check(rc == 0, f"GRACEFUL_EXIT rc={rc}\n{tail(output)}")


def terminate_process(proc):
    if proc is None or proc.poll() is not None:
        return
    try:
        proc.send_signal(signal.SIGTERM)
    except ProcessLookupError:
        return
    try:
        proc.wait(timeout=3)
        return
    except subprocess.TimeoutExpired:
        pass
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    try:
        proc.wait(timeout=3)
    except subprocess.TimeoutExpired:
        pass


def run_ready(binary, config, workdir, port, output, timeout, tmpdir=None):
    proc = start_authserver(binary, config, workdir, output, tmpdir)
    try:
        wait_ready(proc, port, workdir / "authserver.pid", output, timeout)
        stop_gracefully(proc, output, timeout)
    finally:
        terminate_process(proc)
    return Path(output).read_text(errors="replace")


def run_failed(binary, config, workdir, output, timeout, tmpdir=None):
    proc = start_authserver(binary, config, workdir, output, tmpdir)
    try:
        try:
            rc = wait_exit(proc, output, timeout)
        finally:
            terminate_process(proc)
        check(rc == 1, f"EXPECTED_EXIT_1 rc={rc}\n{tail(output)}")
    finally:
        terminate_process(proc)
    return Path(output).read_text(errors="replace")


def add_update(source, filename, sql):
    path = source / "sql/updates/master/auth" / filename
    path.write_text(sql)
    return path


def main():
    parser = argparse.ArgumentParser(description="Authserver database updater verification")
    parser.add_argument("--binary", default=os.environ.get("AUTHSERVER_BIN", str(DEFAULT_BINARY)))
    parser.add_argument("--timeout", type=float, default=20.0)
    args = parser.parse_args()
    binary = Path(args.binary)

    sock = ensure_qdb()
    client = find_client()
    check(binary.is_file() and os.access(binary, os.X_OK), f"MISSING_BINARY: {binary}")
    check(BASE_SQL.is_file(), f"MISSING_BASE_SQL: {BASE_SQL}")

    tmp = Path(tempfile.mkdtemp(prefix="authserver-dbupdate.", dir="/tmp"))
    source = tmp / "source"
    (source / "sql/base").mkdir(parents=True)
    (source / "sql/updates/master/auth").mkdir(parents=True)
    shutil.copyfile(BASE_SQL, source / "sql/base/auth.sql")

    dbname = f"authupd_{os.getpid()}_{uuid.uuid4().hex[:8]}"
    port = free_port()
    config = tmp / "authserver.conf"
    pidfile = write_config(config, tmp, port, dbname, source, client)
    results = []
    try:
        unusable_tmp = tmp / "not-a-directory"
        unusable_tmp.write_text("not a directory\n")
        text = run_ready(binary, config, tmp, port, tmp / "run1.out", args.timeout,
                         tmpdir=unusable_tmp)
        for needle in ("Creating database", "Database Auth is empty, auto populating it...",
                       "Applying '", "Started auth database connection pool."):
            check(needle in text, f"RUN1_LOG_MISSING {needle!r}\n{tail(tmp / 'run1.out')}")
        check("Applying update" not in text, f"RUN1_UNEXPECTED_UPDATE\n{tail(tmp / 'run1.out')}")
        check("Auth database is up-to-date!" in text,
              f"RUN1_NOT_UP_TO_DATE\n{tail(tmp / 'run1.out')}")
        check(not (tmp / "create_table.sql").exists(), "CREATE_TABLE_SQL_NOT_CLEANED")
        check(not list(tmp.glob("tc-db-update-*")), "RUN1_USED_TEMP_DIRECTORY")
        check(db_exec(client, sock,
                      f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='{dbname}' AND table_name='account';"
                      ) == "1", "BASE_SCHEMA_NOT_POPULATED")
        check(db_exec(client, sock,
                      f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='{dbname}' AND table_name='synthetic_marks';"
                      ) == "0", "SYNTHETIC_TABLE_PREEXISTED")
        results.append("AUTO_CREATE_POPULATE_WITHOUT_TEMP_DIR_OK")

        first = "2099_01_01_00_synthetic_first.sql"
        add_update(source, first, """
CREATE TABLE synthetic_marks (
  id INT NOT NULL PRIMARY KEY,
  label VARCHAR(64) NOT NULL
) ENGINE=InnoDB;
INSERT INTO synthetic_marks (id, label) VALUES (1, 'first');
""")
        if pidfile.exists():
            pidfile.unlink()
        text = run_ready(binary, config, tmp, port, tmp / "run2.out", args.timeout)
        for needle in (f'Applying update "{first}"', "Started auth database connection pool."):
            check(needle in text, f"FIRST_LOG_MISSING {needle!r}\n{tail(tmp / 'run2.out')}")
        check(not list(tmp.glob("tc-db-update-*")), "FIRST_WRAPPER_NOT_CLEANED")
        check(db_exec(client, sock,
                      "SELECT CONCAT(id, ':', label) FROM synthetic_marks ORDER BY id;",
                      db=dbname) == "1:first", "FIRST_UPDATE_DATA_MISSING")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM updates WHERE name LIKE '2099_%';",
                      db=dbname) == "1", "FIRST_UPDATE_BOOKKEEPING_MISSING")
        results.append("FIRST_UPDATE_OK")

        if pidfile.exists():
            pidfile.unlink()
        text = run_ready(binary, config, tmp, port, tmp / "run3.out", args.timeout)
        check("Auth database is up-to-date!" in text,
              f"REPEAT_NOT_UP_TO_DATE\n{tail(tmp / 'run3.out')}")
        check(f'Applying update "{first}"' not in text,
              f"FIRST_UPDATE_REAPPLIED\n{tail(tmp / 'run3.out')}")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM synthetic_marks;",
                      db=dbname) == "1", "REPEAT_CHANGED_DATA")
        results.append("REPEAT_START_IDEMPOTENT_OK")

        second = "2099_01_01_01_synthetic_second.sql"
        add_update(source, second,
                   "INSERT INTO synthetic_marks (id, label) VALUES (2, 'second');\n")
        if pidfile.exists():
            pidfile.unlink()
        text = run_ready(binary, config, tmp, port, tmp / "run4.out", args.timeout)
        check(f'Applying update "{second}"' in text,
              f"SECOND_UPDATE_NOT_APPLIED\n{tail(tmp / 'run4.out')}")
        check(f'Applying update "{first}"' not in text,
              f"FIRST_UPDATE_REAPPLIED_ON_INCREMENT\n{tail(tmp / 'run4.out')}")
        check(db_exec(client, sock,
                      "SELECT GROUP_CONCAT(id ORDER BY id) FROM synthetic_marks;",
                      db=dbname) == "1,2", "SECOND_UPDATE_DATA_MISSING")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM updates WHERE name LIKE '2099_%';",
                      db=dbname) == "2", "SECOND_UPDATE_BOOKKEEPING_MISSING")
        results.append("INCREMENTAL_UPDATE_OK")

        bad = "2099_01_01_02_synthetic_bad.sql"
        bad_path = add_update(source, bad, """
INSERT INTO synthetic_marks (id, label) VALUES (999, 'must-rollback');
THIS IS NOT VALID SQL;
""")
        if pidfile.exists():
            pidfile.unlink()
        text = run_failed(binary, config, tmp, tmp / "run5.out", args.timeout)
        check(f'Applying update "{bad}"' in text,
              f"BAD_UPDATE_NOT_ATTEMPTED\n{tail(tmp / 'run5.out')}")
        check("Applying of file" in text and "failed!" in text,
              f"BAD_UPDATE_NOT_REPORTED\n{tail(tmp / 'run5.out')}")
        check("Started auth database connection pool." not in text,
              f"BAD_UPDATE_STILL_STARTED_SERVER\n{tail(tmp / 'run5.out')}")
        check(not list(tmp.glob("tc-db-update-*")), "FAILED_WRAPPER_NOT_CLEANED")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM updates WHERE name LIKE '2099_%';",
                      db=dbname) == "2", "BAD_UPDATE_WAS_RECORDED")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM synthetic_marks WHERE id=999;",
                      db=dbname) == "0", "BAD_UPDATE_DML_NOT_ROLLED_BACK")
        results.append("INVALID_UPDATE_REJECTED_AND_ROLLED_BACK_OK")

        bad_path.unlink()
        recovered = "2099_01_01_03_synthetic_recovered.sql"
        add_update(source, recovered,
                   "INSERT INTO synthetic_marks (id, label) VALUES (3, 'recovered');\n")
        if pidfile.exists():
            pidfile.unlink()
        text = run_ready(binary, config, tmp, port, tmp / "run6.out", args.timeout)
        check(f'Applying update "{recovered}"' in text,
              f"RECOVERY_UPDATE_NOT_APPLIED\n{tail(tmp / 'run6.out')}")
        check(f'Applying update "{bad}"' not in text,
              f"BAD_UPDATE_RETRIED\n{tail(tmp / 'run6.out')}")
        check(db_exec(client, sock,
                      "SELECT GROUP_CONCAT(id ORDER BY id) FROM synthetic_marks;",
                      db=dbname) == "1,2,3", "RECOVERY_DATA_WRONG")
        check(db_exec(client, sock,
                      "SELECT GROUP_CONCAT(name ORDER BY name) FROM updates WHERE name LIKE '2099_%';",
                      db=dbname) == f"{first},{second},{recovered}",
              "RECOVERY_BOOKKEEPING_WRONG")
        results.append("RECOVERY_AFTER_FAILED_UPDATE_OK")

        bom = "2099_01_01_04_synthetic_bom.sql"
        bom_path = source / "sql/updates/master/auth" / bom
        bom_path.write_bytes(b"\xef\xbb\xbfINSERT INTO synthetic_marks (id, label) VALUES (4, 'bom');\n")
        if pidfile.exists():
            pidfile.unlink()
        text = run_ready(binary, config, tmp, port, tmp / "run7.out", args.timeout)
        check(f'Applying update "{bom}"' in text,
              f"BOM_UPDATE_NOT_APPLIED\n{tail(tmp / 'run7.out')}")
        check(db_exec(client, sock,
                      "SELECT label FROM synthetic_marks WHERE id=4;",
                      db=dbname) == "bom", "BOM_UPDATE_DATA_WRONG")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM updates WHERE name LIKE '2099_%';",
                      db=dbname) == "4", "BOM_UPDATE_BOOKKEEPING_MISSING")
        results.append("UTF8_BOM_UPDATE_OK")

        delimiter = "2099_01_01_05_synthetic_delimiter.sql"
        add_update(source, delimiter, """DELIMITER $$
CREATE TRIGGER synthetic_marks_before_insert
BEFORE INSERT ON synthetic_marks
FOR EACH ROW
SET NEW.label = CONCAT(NEW.label, '!trig')$$
""")
        if pidfile.exists():
            pidfile.unlink()
        text = run_ready(binary, config, tmp, port, tmp / "run8.out", args.timeout)
        check(f'Applying update "{delimiter}"' in text,
              f"DELIMITER_UPDATE_NOT_APPLIED\n{tail(tmp / 'run8.out')}")
        check(db_exec(client, sock,
                      f"SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema='{dbname}' AND trigger_name='synthetic_marks_before_insert';",
                      ) == "1", "DELIMITER_TRIGGER_MISSING")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM updates WHERE name LIKE '2099_%';",
                      db=dbname) == "5", "DELIMITER_UPDATE_BOOKKEEPING_MISSING")
        db_exec(client, sock,
                "INSERT INTO synthetic_marks (id, label) VALUES (5, 'five');", db=dbname)
        check(db_exec(client, sock,
                      "SELECT label FROM synthetic_marks WHERE id=5;",
                      db=dbname) == "five!trig", "DELIMITER_TRIGGER_NOT_ACTIVE")
        results.append("CUSTOM_DELIMITER_UPDATE_COMMITTED_OK")

        ddl_bad = "2099_01_01_06_synthetic_ddl_fail.sql"
        add_update(source, ddl_bad, """
ALTER TABLE synthetic_marks ADD COLUMN partial_col INT NULL;
THIS IS NOT VALID SQL;
""")
        if pidfile.exists():
            pidfile.unlink()
        text = run_failed(binary, config, tmp, tmp / "run9.out", args.timeout)
        check(f'Applying update "{ddl_bad}"' in text,
              f"DDL_BAD_UPDATE_NOT_ATTEMPTED\n{tail(tmp / 'run9.out')}")
        check("Applying of file" in text and "failed!" in text,
              f"DDL_BAD_UPDATE_NOT_REPORTED\n{tail(tmp / 'run9.out')}")
        check(db_exec(client, sock,
                      "SELECT COUNT(*) FROM updates WHERE name LIKE '2099_%';",
                      db=dbname) == "5", "DDL_BAD_UPDATE_WAS_RECORDED")
        check(db_exec(client, sock,
                      f"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='{dbname}' AND table_name='synthetic_marks' AND column_name='partial_col';",
                      ) == "1", "DDL_PARTIAL_LIMITATION_CHANGED")
        check(not list(tmp.glob("tc-db-update-*")), "DDL_FAILED_WRAPPER_NOT_CLEANED")
        results.append("DDL_FAILURE_NOT_RECORDED_PARTIAL_DDL_CONFIRMED")

        for item in results:
            print(f"ASSERT_OK: {item}")
        print("AUTHSERVER_DB_UPDATE_PASS")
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
