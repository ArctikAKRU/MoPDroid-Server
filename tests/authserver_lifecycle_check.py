#!/usr/bin/env python3
"""Reproducible Linux authserver lifecycle check.

Runs automatically under a disposable qdb instance when needed:
  python3 tests/authserver_lifecycle_check.py --binary /path/to/authserver

Uses the shipped auth schema with synthetic realmlist/build_info/realmcharacters
rows, then verifies bounded startup, graceful SIGTERM shutdown with an idle
client, repeat startup on the same database, and bounded startup failures.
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


def tail(path, lines=30):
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
    if os.environ.get("AUTHSERVER_LIFECYCLE_WRAPPED") == "1":
        raise TestFailure("NO_DISPOSABLE_DB: qdb did not provide MYSQL_UNIX_PORT")
    env = os.environ.copy()
    env["AUTHSERVER_LIFECYCLE_WRAPPED"] = "1"
    cmd = ["qdb", "authserver_lifecycle", sys.executable, os.path.abspath(__file__)]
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


def import_base_schema(client, sock, db):
    with open(BASE_SQL, "rb") as handle:
        proc = subprocess.run(db_args(client, sock, db), stdin=handle,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    check(proc.returncode == 0, f"SCHEMA_IMPORT_FAILED rc={proc.returncode}")


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def port_is_free(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(("127.0.0.1", port))
            return True
        except OSError:
            return False


def write_config(path, workdir, port, dbname, worker=1, synch=1):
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
SourceDirectory = ""
MySQLExecutable = ""
IPLocationFile = ""
LoginDatabaseInfo = "127.0.0.1;{db_port};root;;{dbname}"
LoginDatabase.WorkerThreads = {worker}
LoginDatabase.SynchThreads = {synch}
Updates.EnableDatabases = 0
Updates.AutoSetup = 0
Updates.Redundancy = 0
Updates.ArchivedRedundancy = 0
Updates.AllowRehash = 0
Updates.CleanDeadRefMaxCount = 0
Appender.Console=1,3,0
Appender.Auth=2,3,0,Auth.log,w
Logger.root=3,Console Auth
"""
    path.write_text(conf)
    return pidfile


def start_authserver(binary, config, workdir, output):
    with open(output, "wb") as log:
        proc = subprocess.Popen(
            [str(binary), "-c", str(config)],
            cwd=str(workdir),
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


def expect_failure(binary, config, workdir, output, timeout, expected_logs,
                   forbidden_logs=()):
    proc = start_authserver(binary, config, workdir, output)
    try:
        try:
            rc = wait_exit(proc, output, timeout)
        finally:
            terminate_process(proc)
        check(rc == 1, f"EXPECTED_EXIT_1 rc={rc}\n{tail(output)}")
        text = Path(output).read_text(errors="replace")
        for needle in expected_logs:
            check(needle in text, f"LOG_MISSING {needle!r}\n{tail(output)}")
        for needle in forbidden_logs:
            check(needle not in text, f"LOG_UNEXPECTED {needle!r}\n{tail(output)}")
    finally:
        terminate_process(proc)


def main():
    parser = argparse.ArgumentParser(description="Authserver lifecycle verification")
    parser.add_argument("--binary", default=os.environ.get("AUTHSERVER_BIN", str(DEFAULT_BINARY)))
    parser.add_argument("--timeout", type=float, default=20.0)
    args = parser.parse_args()
    binary = Path(args.binary)

    sock = ensure_qdb()
    client = find_client()
    check(binary.is_file() and os.access(binary, os.X_OK), f"MISSING_BINARY: {binary}")
    check(BASE_SQL.is_file(), f"MISSING_BASE_SQL: {BASE_SQL}")

    tmp = Path(tempfile.mkdtemp(prefix="authserver-lifecycle.", dir="/tmp"))
    dbname = f"authlc_{os.getpid()}_{uuid.uuid4().hex[:8]}"
    missing_db = dbname + "_missing"
    active = []
    created_db = False
    results = []
    try:
        db_exec(client, sock,
                f"CREATE DATABASE `{dbname}` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;")
        created_db = True
        import_base_schema(client, sock, dbname)
        db_exec(client, sock, """
DELETE FROM realmlist;
INSERT INTO realmlist (id, name, address, port, localAddress, localSubnetMask, icon, flag, timezone, allowedSecurityLevel, population, gamebuild)
VALUES (9001, 'LifecycleSynthetic', '127.0.0.1', 8099, '127.0.0.1', '255.255.255.0', 0, 0, 0, 0, 0, 18414);
DELETE FROM build_info;
INSERT INTO build_info (build, majorVersion, minorVersion, bugfixVersion, hotfixVersion, winChecksumSeed, macChecksumSeed)
VALUES (18414, 5, 4, 8, NULL, NULL, NULL);
DELETE FROM realmcharacters;
INSERT INTO realmcharacters (realmid, acctid, numchars) VALUES (9001, 424242, 3);
""", db=dbname)
        results.append("SCHEMA_FIXTURE_OK")

        port = free_port()
        config = tmp / "authserver.conf"
        pidfile = write_config(config, tmp, port, dbname)

        if pidfile.exists():
            pidfile.unlink()
        out1 = tmp / "run1.out"
        proc1 = start_authserver(binary, config, tmp, out1)
        active.append(proc1)
        wait_ready(proc1, port, pidfile, out1, args.timeout)
        idle = socket.create_connection(("127.0.0.1", port), timeout=2.0)
        try:
            idle.sendall(b"\x00")
            stop_gracefully(proc1, out1, args.timeout)
        finally:
            idle.close()
        active.remove(proc1)
        text1 = out1.read_text(errors="replace")
        check("Started auth database connection pool." in text1,
              f"START_DB_LOG_MISSING\n{tail(out1)}")
        check('Added realm "LifecycleSynthetic" at 127.0.0.1:8099.' in text1,
              f"REALM_LOG_MISSING\n{tail(out1)}")
        check("Halting process..." in text1, f"HALT_LOG_MISSING\n{tail(out1)}")
        check(f"All connections on DatabasePool '{dbname}' closed." in text1,
              f"CLOSE_LOG_MISSING\n{tail(out1)}")
        check(port_is_free(port), f"PORT_NOT_RELEASED after run1 port={port}")
        check(pidfile.read_text().strip() == str(proc1.pid),
              "PIDFILE_CHANGED after stop")
        results.append("START_READY_GRACEFUL_STOP_OK")
        results.append("PIDFILE_MATCHES_CHILD_OK")

        if pidfile.exists():
            pidfile.unlink()
        out2 = tmp / "run2.out"
        proc2 = start_authserver(binary, config, tmp, out2)
        active.append(proc2)
        wait_ready(proc2, port, pidfile, out2, args.timeout)
        stop_gracefully(proc2, out2, args.timeout)
        active.remove(proc2)
        text2 = out2.read_text(errors="replace")
        check('Added realm "LifecycleSynthetic" at 127.0.0.1:8099.' in text2,
              f"REPEAT_REALM_LOG_MISSING\n{tail(out2)}")
        check("Halting process..." in text2, f"REPEAT_HALT_LOG_MISSING\n{tail(out2)}")
        check(port_is_free(port), f"PORT_NOT_RELEASED after run2 port={port}")
        sentinel = db_exec(client, sock,
                           "SELECT numchars FROM realmcharacters WHERE realmid=9001 AND acctid=424242;",
                           db=dbname)
        check(sentinel == "3", f"SENTINEL_CHANGED value={sentinel!r}")
        results.append("REPEAT_START_OK")

        occupier = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            occupier.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            occupier.bind(("127.0.0.1", 0))
            occupier.listen(1)
            occ_port = occupier.getsockname()[1]
            occ_conf = tmp / "occupied.conf"
            occ_pid = write_config(occ_conf, tmp, occ_port, dbname)
            if occ_pid.exists():
                occ_pid.unlink()
            expect_failure(binary, occ_conf, tmp, tmp / "occupied.out", args.timeout,
                           ("Failed to initialize network", "StartNetwork failed to bind"),
                           ("Halting process...",))
        finally:
            occupier.close()
        results.append("OCCUPIED_PORT_BOUNDED_FAILURE_OK")

        try:
            db_exec(client, sock, "UPDATE realmlist SET flag=3 WHERE id=9001;", db=dbname)
            nr_conf = tmp / "norealm.conf"
            write_config(nr_conf, tmp, free_port(), dbname)
            expect_failure(binary, nr_conf, tmp, tmp / "norealm.out", args.timeout,
                           ("No valid realms specified.",),
                           ("Failed to initialize network",))
        finally:
            db_exec(client, sock, "UPDATE realmlist SET flag=0 WHERE id=9001;", db=dbname)
        results.append("EMPTY_REALMLIST_BOUNDED_FAILURE_OK")

        miss_conf = tmp / "missingdb.conf"
        write_config(miss_conf, tmp, free_port(), missing_db)
        expect_failure(binary, miss_conf, tmp, tmp / "missingdb.out", args.timeout,
                       ("NOT opened",),
                       ("Halting process...",))
        results.append("MISSING_DATABASE_BOUNDED_FAILURE_OK")

        bad_conf = tmp / "badthreads.conf"
        write_config(bad_conf, tmp, free_port(), dbname, worker=0)
        expect_failure(binary, bad_conf, tmp, tmp / "badthreads.out", args.timeout,
                       ("invalid number of worker threads",),
                       ("Halting process...",))
        results.append("INVALID_WORKER_THREADS_BOUNDED_FAILURE_OK")

        bad_synch_conf = tmp / "badsynch.conf"
        write_config(bad_synch_conf, tmp, free_port(), dbname, synch=0)
        expect_failure(binary, bad_synch_conf, tmp, tmp / "badsynch.out", args.timeout,
                       ("invalid number of synchronous threads",),
                       ("Halting process...",))
        results.append("INVALID_SYNCH_THREADS_BOUNDED_FAILURE_OK")

        sentinel = db_exec(client, sock,
                           "SELECT numchars FROM realmcharacters WHERE realmid=9001 AND acctid=424242;",
                           db=dbname)
        check(sentinel == "3", f"FINAL_SENTINEL_CHANGED value={sentinel!r}")
        realm = db_exec(client, sock,
                        "SELECT CONCAT(flag, ':', name) FROM realmlist WHERE id=9001;",
                        db=dbname)
        check(realm == "0:LifecycleSynthetic", f"FINAL_REALM_CHANGED value={realm!r}")
        for item in results:
            print(f"ASSERT_OK: {item}")
        print("AUTHSERVER_LIFECYCLE_PASS")
        return 0
    finally:
        for proc in active:
            terminate_process(proc)
        if created_db:
            for name in (dbname, missing_db):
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
