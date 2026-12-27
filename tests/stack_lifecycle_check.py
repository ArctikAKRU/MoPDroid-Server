#!/usr/bin/env python3
"""Synthetic lifecycle checks for tools/stack_manager.py.

Uses a real disposable MariaDB instance plus synthetic auth/world services to
verify start/stop ordering, exclusive locking, stale lock reclaim, crash
recovery, failed-start cleanup and stop-timeout escalation.
"""

import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

TESTS_DIR = Path(__file__).resolve().parent
REPO = TESTS_DIR.parent
STACK = REPO / "tools/stack_manager.py"
DB_HELPER = REPO / "tools/db-ensure-running.sh"


class TestFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise TestFailure(message)


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def port_open(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.2):
            return True
    except OSError:
        return False


def write_exec(path, text):
    path.write_text(text)
    path.chmod(0o755)
    return path


SERVICE_STUB = '''#!/usr/bin/env python3
import argparse, os, signal, socket, sys, time
p = argparse.ArgumentParser()
p.add_argument("--event")
p.add_argument("--name")
p.add_argument("--port", type=int)
p.add_argument("--pidfile")
p.add_argument("--ignore-term", action="store_true")
p.add_argument("--fail", action="store_true")
p.add_argument("--ready-marker")
p.add_argument("--marker-delay", type=float, default=0)
a = p.parse_args()
def log(kind):
    with open(a.event, "a") as h:
        h.write(f"{kind}:{a.name}\\n")
if a.fail:
    log("fail")
    sys.exit(3)
log("start")
with open(a.pidfile, "w") as h:
    h.write(str(os.getpid()))
srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", a.port))
srv.listen(8)
if a.ready_marker:
    if a.marker_delay > 0:
        time.sleep(a.marker_delay)
    print(a.ready_marker, flush=True)
srv.settimeout(0.2)
def stop_handler(signum, frame):
    if a.ignore_term:
        return
    log("stop")
    try:
        srv.close()
    except OSError:
        pass
    sys.exit(0)
signal.signal(signal.SIGTERM, stop_handler)
while True:
    try:
        conn, _ = srv.accept()
        conn.close()
    except socket.timeout:
        continue
    except OSError:
        break
'''

FAKE_DB = '''#!/usr/bin/env bash
if [ -n "${FAKE_DB_EVENT:-}" ]; then :; fi
EVENT_FILE="$1"
shift
if [[ " $* " == *" --stop "* ]]; then
  echo "db:stop" >> "$EVENT_FILE"
  echo "DB_STOPPED"
else
  echo "db:start" >> "$EVENT_FILE"
  echo "DB_STARTED"
fi
exit 0
'''


def make_db_wrapper(tmp, real_event):
    path = tmp / "db_wrapper.sh"
    write_exec(path, f'''#!/usr/bin/env bash
if [[ " $* " == *" --stop "* ]]; then
  echo "db:stop" >> "{real_event}"
else
  echo "db:start" >> "{real_event}"
fi
exec bash "{DB_HELPER}" "$@"
''')
    return path


def make_fake_db(tmp, event):
    path = tmp / "fake_db.sh"
    write_exec(path, """#!/usr/bin/env bash
if [[ " $* " == *" --stop "* ]]; then
  echo "db:stop" >> "%s"
  echo "DB_STOPPED"
else
  echo "db:start" >> "%s"
  echo "DB_STARTED"
fi
exit 0
""" % (event, event))
    return path


def base_service(stub, tmp, event, name, port):
    return {
        "name": name,
        "binary": str(stub),
        "args": ["--event", str(event), "--name", name,
                 "--port", str(port), "--pidfile", str(tmp / f"{name}.pid")],
        "pid_file": str(tmp / f"{name}.pid"),
        "ready": {"tcp_host": "127.0.0.1", "tcp_port": port},
        "startup_timeout_seconds": 10,
        "stop_timeout_seconds": 5,
    }


def run_stack(config_path, action, timeout=1):
    return subprocess.run(
        [sys.executable, str(STACK), "--config", str(config_path), action],
        capture_output=True, text=True, timeout=timeout)


def wait_path(path, timeout=5):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if Path(path).exists():
            return True
        time.sleep(0.1)
    return False


def main():
    tmp = Path(tempfile.mkdtemp(prefix="stack-lifecycle.", dir="/tmp"))
    event = tmp / "events.log"
    event.write_text("")
    stub = write_exec(tmp / "service_stub.py", SERVICE_STUB)
    pid_to_kill = []
    try:
        state_dir = tmp / "run"
        db_state = tmp / "db"
        auth_port = free_port()
        world_port = free_port()
        db_port = free_port()
        config = {
            "schema": "loa-stack-config/v1",
            "state_dir": str(state_dir),
            "shutdown_timeout_seconds": 5,
            "database": {
                "script": str(make_db_wrapper(tmp, event)),
                "state_dir": str(db_state),
                "port": db_port,
                "timeout": 30,
                "stop_timeout": 10,
                "max_connections": 24,
                "innodb_buffer_pool_mb": 32,
                "key_buffer_mb": 4,
                "performance_schema": False,
            },
            "services": [
                base_service(stub, tmp, event, "auth", auth_port),
                base_service(stub, tmp, event, "world", world_port),
            ],
        }
        config_path = tmp / "stack.json"
        config_path.write_text(json.dumps(config))

        bad = json.loads(json.dumps(config))
        bad["services"][0]["ready"]["tcp_host"] = "0.0.0.0"
        bad_path = tmp / "bad.json"
        bad_path.write_text(json.dumps(bad))
        bad_run = run_stack(bad_path, "status")
        check(bad_run.returncode != 0 and "CONFIG_INVALID" in bad_run.stdout,
              f"NON_LOOPBACK_CONFIG_ACCEPTED {bad_run.stdout}")
        print("ASSERT_OK: CONFIG_REJECTS_NON_LOOPBACK_ENDPOINT")

        for field, value in (("max_connections", 0),
                             ("innodb_buffer_pool_mb", 2049),
                             ("key_buffer_mb", True),
                             ("performance_schema", "on")):
            bad_tune = json.loads(json.dumps(config))
            bad_tune["database"][field] = value
            bad_tune_path = tmp / f"bad_tune_{field}.json"
            bad_tune_path.write_text(json.dumps(bad_tune))
            bad_tune_run = run_stack(bad_tune_path, "status")
            check(bad_tune_run.returncode != 0
                  and "CONFIG_INVALID" in bad_tune_run.stdout,
                  f"INVALID_DB_TUNING_ACCEPTED {field}={value} "
                  f"{bad_tune_run.stdout}")
        print("ASSERT_OK: CONFIG_REJECTS_INVALID_DB_TUNING")

        state_dir.mkdir(parents=True)
        holder = subprocess.Popen(
            ["bash", "-c", f'exec 9>>"{state_dir}/.stack.lock"; flock -n 9 || exit 9; exec sleep 30'])
        try:
            time.sleep(0.4)
            locked = run_stack(config_path, "start")
            check(locked.returncode == 7 and "STACK_LOCKED" in locked.stdout,
                  f"LOCK_NOT_ENFORCED rc={locked.returncode} out={locked.stdout}")
        finally:
            holder.kill()
            holder.wait(timeout=5)
        time.sleep(0.2)
        print("ASSERT_OK: EXCLUSIVE_LOCK_AND_STALE_RECLAIM")

        started = run_stack(config_path, "start", timeout=45)
        check(started.returncode == 0 and "STACK_START_PASS state=running" in started.stdout,
              f"START_FAILED rc={started.returncode} out={started.stdout} err={started.stderr}")
        events = event.read_text().splitlines()
        check(events == ["db:start", "start:auth", "start:world"],
              f"START_ORDER {events}")
        check(port_open(auth_port) and port_open(world_port), "SERVICE_PORTS_NOT_OPEN")
        check((db_state / "mariadb.sock").exists(), "DB_SOCKET_MISSING")
        client = shutil.which("mariadb") or shutil.which("mysql")
        check(client is not None, "SQL_CLIENT_MISSING")
        tuning = subprocess.run(
            [client, "--no-defaults", "--protocol=socket",
             f"--socket={db_state / 'mariadb.sock'}", "-u", "root", "-N", "-B",
             "-e", "SELECT CONCAT_WS(',', @@max_connections, "
                   "@@innodb_buffer_pool_size, @@key_buffer_size, "
                   "@@performance_schema)"],
            capture_output=True, text=True, timeout=10)
        check(tuning.returncode == 0
              and tuning.stdout.strip() == "24,33554432,4194304,OFF",
              f"STACK_DB_TUNING_WRONG rc={tuning.returncode} "
              f"out={tuning.stdout!r} err={tuning.stderr!r}")
        state_file = state_dir / "stack-state.json"
        check((state_file.stat().st_mode & 0o777) == 0o600, "STATE_MODE_NOT_600")
        status = json.loads(run_stack(config_path, "status").stdout)
        check(status["state"] == "running", f"STATUS_NOT_RUNNING {status}")
        pids = {s["name"]: s["pid"] for s in status["services"]}
        check(all(pids.values()), f"STATUS_MISSING_PIDS {pids}")
        print("ASSERT_OK: START_ORDER_AND_READY_PORTS")

        again = run_stack(config_path, "start", timeout=45)
        check(again.returncode == 0 and "state=running" in again.stdout,
              f"IDEMPOTENT_START_FAILED {again.stdout}")
        status2 = json.loads(run_stack(config_path, "status").stdout)
        pids2 = {s["name"]: s["pid"] for s in status2["services"]}
        check(pids2 == pids, f"IDEMPOTENT_START_RESTARTED {pids} -> {pids2}")
        events2 = event.read_text().splitlines()
        check([e for e in events2 if e.startswith("start:")] == ["start:auth", "start:world"],
              f"IDEMPOTENT_START_DUPLICATE_EVENTS {events2}")
        print("ASSERT_OK: IDEMPOTENT_START")

        os.kill(pids["auth"], signal.SIGKILL)
        time.sleep(0.3)
        degraded = json.loads(run_stack(config_path, "status").stdout)
        check(degraded["state"] == "degraded", f"CRASH_NOT_DETECTED {degraded}")
        recovered = run_stack(config_path, "start", timeout=45)
        check(recovered.returncode == 0 and "state=running" in recovered.stdout,
              f"CRASH_RECOVERY_FAILED {recovered.stdout}")
        status3 = json.loads(run_stack(config_path, "status").stdout)
        pids3 = {s["name"]: s["pid"] for s in status3["services"]}
        check(pids3["auth"] != pids["auth"], "CRASHED_SERVICE_NOT_RESTARTED")
        events3 = event.read_text().splitlines()
        check("stop:world" in events3 and "db:stop" in events3,
              f"CRASH_RECOVERY_ORDER {events3}")
        tail = events3[-3:]
        check(tail == ["db:start", "start:auth", "start:world"],
              f"CRASH_RECOVERY_TAIL {events3}")
        print("ASSERT_OK: CRASH_RECOVERY")

        stopped = run_stack(config_path, "stop", timeout=45)
        check(stopped.returncode == 0 and "STACK_STOP_PASS state=stopped" in stopped.stdout,
              f"STOP_FAILED rc={stopped.returncode} out={stopped.stdout}")
        events4 = event.read_text().splitlines()
        check("stop:world" in events4 and "stop:auth" in events4 and "db:stop" in events4,
              f"STOP_EVENTS {events4}")
        rev = events4[::-1]
        last_world = len(events4) - 1 - rev.index("stop:world")
        last_auth = len(events4) - 1 - rev.index("stop:auth")
        last_db = len(events4) - 1 - rev.index("db:stop")
        check(last_world < last_auth < last_db, f"STOP_ORDER {events4}")
        check(not port_open(auth_port) and not port_open(world_port), "SERVICE_PORTS_STILL_OPEN")
        check(not (db_state / "mariadb.sock").exists(), "DB_SOCKET_NOT_REMOVED")
        check(not (tmp / "auth.pid").exists() and not (tmp / "world.pid").exists(),
              "PIDFILES_NOT_REMOVED")
        stopped2 = run_stack(config_path, "stop", timeout=45)
        check(stopped2.returncode == 0 and "state=stopped" in stopped2.stdout,
              f"REPEAT_STOP_FAILED {stopped2.stdout}")
        print("ASSERT_OK: STOP_ORDER_AND_CLEANUP")

        esc_dir = tmp / "escalate"
        esc_events = tmp / "esc_events.log"
        esc_events.write_text("")
        esc_port = free_port()
        esc_config = {
            "schema": "loa-stack-config/v1",
            "state_dir": str(esc_dir),
            "shutdown_timeout_seconds": 1,
            "database": {
                "script": str(make_fake_db(tmp, esc_events)),
                "state_dir": str(tmp / "fakedb"),
                "port": free_port(),
                "timeout": 5,
                "stop_timeout": 2,
            },
            "services": [{
                "name": "stubborn",
                "binary": str(stub),
                "args": ["--event", str(esc_events), "--name", "stubborn",
                         "--port", str(esc_port), "--pidfile", str(tmp / "stubborn.pid"),
                         "--ignore-term"],
                "ready": {"tcp_host": "127.0.0.1", "tcp_port": esc_port},
                "startup_timeout_seconds": 5,
                "stop_timeout_seconds": 1,
            }],
        }
        esc_path = tmp / "esc.json"
        esc_path.write_text(json.dumps(esc_config))
        esc_start = run_stack(esc_path, "start", timeout=20)
        check(esc_start.returncode == 0, f"ESCALATE_START_FAILED {esc_start.stdout}")
        esc_status = json.loads(run_stack(esc_path, "status", timeout=20).stdout)
        stubborn_pid = esc_status["services"][0]["pid"]
        begin = time.monotonic()
        esc_stop = run_stack(esc_path, "stop", timeout=20)
        elapsed = time.monotonic() - begin
        check(esc_stop.returncode == 0 and "state=stopped" in esc_stop.stdout,
              f"ESCALATE_STOP_FAILED {esc_stop.stdout}")
        check(0.8 <= elapsed < 8.0, f"ESCALATE_TIMING {elapsed}")
        try:
            os.kill(stubborn_pid, 0)
            alive = True
        except OSError:
            alive = False
        check(not alive, "STUBBORN_SERVICE_STILL_ALIVE")
        log_text = (esc_dir / "logs/stubborn.log").read_text()
        check("SERVICE_STOP_ESCALATE_SIGKILL" in log_text, f"NO_ESCALATE_LOG {log_text}")
        check(not port_open(esc_port), "ESCALATE_PORT_STILL_OPEN")
        print("ASSERT_OK: STOP_TIMEOUT_ESCALATION")

        fail_dir = tmp / "failstart"
        fail_events = tmp / "fail_events.log"
        fail_events.write_text("")
        broken_port = free_port()
        fail_config = {
            "schema": "loa-stack-config/v1",
            "state_dir": str(fail_dir),
            "shutdown_timeout_seconds": 2,
            "database": {
                "script": str(make_fake_db(tmp, fail_events)),
                "state_dir": str(tmp / "fakedb2"),
                "port": free_port(),
                "timeout": 5,
                "stop_timeout": 2,
            },
            "services": [{
                "name": "broken",
                "binary": str(stub),
                "args": ["--event", str(fail_events), "--name", "broken",
                         "--port", str(broken_port), "--pidfile", str(tmp / "broken.pid"),
                         "--fail"],
                "ready": {"tcp_host": "127.0.0.1", "tcp_port": broken_port},
                "startup_timeout_seconds": 3,
            }],
        }
        fail_path = tmp / "fail.json"
        fail_path.write_text(json.dumps(fail_config))
        fail_run = run_stack(fail_path, "start", timeout=20)
        check(fail_run.returncode != 0 and "SERVICE_EXITED" in fail_run.stdout,
              f"FAILED_START_NOT_REPORTED rc={fail_run.returncode} out={fail_run.stdout}")
        fail_status = json.loads(run_stack(fail_path, "status", timeout=20).stdout)
        check(fail_status["state"] == "degraded" and
              fail_status["last_error"]["code"] == "SERVICE_EXITED",
              f"FAILED_START_STATE {fail_status}")
        fail_lines = fail_events.read_text().splitlines()
        check("db:start" in fail_lines and "db:stop" in fail_lines and
              fail_lines.index("db:start") < fail_lines.index("db:stop"),
              f"FAILED_START_NO_DB_CLEANUP {fail_lines}")
        print("ASSERT_OK: FAILED_START_CLEANUP")

        stale_dir = tmp / "stale"
        stale_events = tmp / "stale_events.log"
        stale_events.write_text("")
        stale_port = free_port()
        (stale_dir / "logs").mkdir(parents=True)
        stale_log = stale_dir / "logs" / "stale.log"
        stale_log.write_text("STALE_READY\n")
        stale_config = {
            "schema": "loa-stack-config/v1",
            "state_dir": str(stale_dir),
            "shutdown_timeout_seconds": 2,
            "database": {
                "script": str(make_fake_db(tmp, stale_events)),
                "state_dir": str(tmp / "fakedb3"),
                "port": free_port(),
                "timeout": 5,
                "stop_timeout": 2,
            },
            "services": [{
                "name": "stale",
                "binary": str(stub),
                "args": ["--event", str(stale_events), "--name", "stale",
                         "--port", str(stale_port), "--pidfile", str(tmp / "stale.pid"),
                         "--ready-marker", "STALE_READY", "--marker-delay", "2"],
                "ready": {"tcp_host": "127.0.0.1", "tcp_port": stale_port,
                          "log_contains": "STALE_READY"},
                "startup_timeout_seconds": 1,
            }],
        }
        stale_path = tmp / "stale.json"
        stale_path.write_text(json.dumps(stale_config))
        stale_run = run_stack(stale_path, "start", timeout=20)
        check(stale_run.returncode != 0 and "SERVICE_READY_TIMEOUT" in stale_run.stdout,
              f"STALE_LOG_MARKER_ACCEPTED rc={stale_run.returncode} out={stale_run.stdout}")
        print("ASSERT_OK: STALE_LOG_MARKER_IGNORED")

        occ_dir = tmp / "occupied"
        occ_events = tmp / "occ_events.log"
        occ_events.write_text("")
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind(("127.0.0.1", 0))
        listener.listen(8)
        occ_port = listener.getsockname()[1]
        occ_config = {
            "schema": "loa-stack-config/v1",
            "state_dir": str(occ_dir),
            "shutdown_timeout_seconds": 2,
            "database": {
                "script": str(make_fake_db(tmp, occ_events)),
                "state_dir": str(tmp / "fakedb4"),
                "port": free_port(),
                "timeout": 5,
                "stop_timeout": 2,
            },
            "services": [{
                "name": "foreign",
                "binary": str(stub),
                "args": ["--event", str(occ_events), "--name", "foreign",
                         "--port", str(occ_port), "--pidfile", str(tmp / "foreign.pid")],
                "ready": {"tcp_host": "127.0.0.1", "tcp_port": occ_port},
                "startup_timeout_seconds": 5,
            }],
        }
        occ_path = tmp / "occupied.json"
        occ_path.write_text(json.dumps(occ_config))
        try:
            occ_run = run_stack(occ_path, "start", timeout=20)
        finally:
            try:
                with socket.create_connection(("127.0.0.1", occ_port), timeout=1):
                    listener_alive = True
            except OSError:
                listener_alive = False
            listener.close()
        check(occ_run.returncode != 0 and "SERVICE_PORT_IN_USE" in occ_run.stdout,
              f"OCCUPIED_PORT_NOT_REJECTED rc={occ_run.returncode} out={occ_run.stdout}")
        check(listener_alive, "FOREIGN_LISTENER_DISRUPTED")
        occ_lines = occ_events.read_text().splitlines()
        check("start:foreign" not in occ_lines and
              "db:start" in occ_lines and "db:stop" in occ_lines,
              f"OCCUPIED_PORT_CLEANUP {occ_lines}")
        print("ASSERT_OK: OCCUPIED_PORT_PREFLIGHT")

        print("STACK_LIFECYCLE_PASS")
        return 0
    finally:
        for payload in (tmp / "stack.json", tmp / "esc.json", tmp / "fail.json",
                        tmp / "stale.json", tmp / "occupied.json"):
            if payload.exists():
                try:
                    subprocess.run([sys.executable, str(STACK), "--config", str(payload), "stop"],
                                   capture_output=True, timeout=20)
                except Exception:
                    pass
        for pid in pid_to_kill:
            try:
                os.kill(pid, signal.SIGKILL)
            except OSError:
                pass
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except TestFailure as exc:
        print(f"ASSERT_FAIL: {exc}")
        sys.exit(1)
