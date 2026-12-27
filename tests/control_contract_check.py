#!/usr/bin/env python3
"""Synthetic contract tests for tools/control_server.py (contract v1)."""

import hashlib
import http.client
import json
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

TESTS_DIR = Path(__file__).resolve().parent
REPO = TESTS_DIR.parent
CONTROL = REPO / "tools/control_server.py"
STACK = REPO / "tools/stack_manager.py"
READINESS = REPO / "tools/readiness_check.py"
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
    if os.environ.get("CONTROL_CONTRACT_WRAPPED") == "1":
        raise TestFailure("NO_DISPOSABLE_DB")
    env = os.environ.copy()
    env["CONTROL_CONTRACT_WRAPPED"] = "1"
    cmd = ["qdb", "control_contract", sys.executable, os.path.abspath(__file__)]
    cmd.extend(sys.argv[1:])
    os.execvpe(cmd[0], cmd, env)


def db_exec(client, sock, statement, db=None):
    args = [client, "--no-defaults", "--protocol=socket", f"--socket={sock}",
            "-u", "root", "-N", "-B"]
    if db:
        args.append(db)
    proc = subprocess.run(args + ["-e", statement], capture_output=True, text=True)
    if proc.returncode != 0:
        raise TestFailure("SQL_FAILED")


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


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
p.add_argument("--stop-delay", type=float, default=0.0)
a = p.parse_args()
def log(kind):
    with open(a.event, "a") as h:
        h.write(f"{kind}:{a.name}\\n")
log("start")
with open(a.pidfile, "w") as h:
    h.write(str(os.getpid()))
srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", a.port))
srv.listen(8)
srv.settimeout(0.2)
def stop_handler(signum, frame):
    if a.stop_delay:
        time.sleep(a.stop_delay)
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


def make_request(port):
    def request(method, path, token=None, body=None, headers=None,
                version="1", raw_body=None, content_type="application/json"):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        hdrs = dict(headers or {})
        if version is not None:
            hdrs["X-LoA-Contract-Version"] = version
        if token is not None:
            hdrs["Authorization"] = "Bearer " + token
        data = None
        if raw_body is not None:
            data = raw_body if isinstance(raw_body, bytes) else raw_body.encode()
        elif body is not None:
            data = json.dumps(body).encode()
        if data is not None and content_type is not None:
            hdrs["Content-Type"] = content_type
        conn.request(method, path, body=data, headers=hdrs)
        resp = conn.getresponse()
        raw = resp.read()
        hdr = {k.lower(): v for k, v in resp.getheaders()}
        conn.close()
        try:
            obj = json.loads(raw.decode("utf-8")) if raw else {}
        except (UnicodeDecodeError, json.JSONDecodeError):
            obj = {"raw": raw.decode("utf-8", errors="replace")}
        return resp.status, hdr, obj
    return request


def raw_request(port, method, path, headers, body=None):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    conn.putrequest(method, path, skip_host=True, skip_accept_encoding=True)
    for name, value in headers:
        conn.putheader(name, value)
    data = None
    if body is not None:
        data = body if isinstance(body, bytes) else body.encode()
        conn.putheader("Content-Length", str(len(data)))
        conn.putheader("Content-Type", "application/json")
    conn.endheaders(data)
    resp = conn.getresponse()
    raw = resp.read()
    hdr = {k.lower(): v for k, v in resp.getheaders()}
    conn.close()
    try:
        obj = json.loads(raw.decode("utf-8")) if raw else {}
    except (UnicodeDecodeError, json.JSONDecodeError):
        obj = {"raw": raw.decode("utf-8", errors="replace")}
    return resp.status, hdr, obj


def items_by_id(obj):
    return {item["id"]: item for item in obj.get("items", [])}


def wait_for(predicate, timeout, label):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(0.1)
    raise TestFailure(f"TIMEOUT {label} last={last!r}")


def main():
    sock = ensure_qdb()
    client = find_client()
    tmp = Path(tempfile.mkdtemp(prefix="control-contract.", dir="/tmp"))
    dbname = f"ctrl_{os.getpid()}_{uuid.uuid4().hex[:8]}"
    server_proc = None
    config_path = None
    try:
        db_exec(client, sock,
                f"CREATE DATABASE `{dbname}` CHARACTER SET utf8mb4;")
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
        staged_proc = subprocess.run(
            [sys.executable, str(MANIFEST_TOOL), "stage",
             "--manifest", str(manifest), "--source", str(fixture),
             "--target", str(staged), "--state", str(tmp / "stage.state.jsonl")],
            capture_output=True, text=True)
        check(staged_proc.returncode == 0, f"MANIFEST_STAGE_FAILED {staged_proc.stderr!r}")

        event = tmp / "events.log"
        event.write_text("")
        control_dir = tmp / "control"
        state_dir = tmp / "run"
        stub = write_exec(tmp / "service_stub.py", SERVICE_STUB)
        auth_port = free_port()
        world_port = free_port()
        db_port = free_port()
        fake_db = write_exec(tmp / "fake_db.sh", f'''#!/usr/bin/env bash
if [[ " $* " == *" --stop "* ]]; then
  echo "db:stop" >> "{event}"
  echo "DB_STOPPED"
else
  sleep 0.5
  echo "db:start" >> "{event}"
  echo "DB_STARTED"
fi
exit 0
''')
        stack_config = {
            "schema": "loa-stack-config/v1",
            "state_dir": str(state_dir),
            "shutdown_timeout_seconds": 5,
            "database": {
                "script": str(fake_db),
                "state_dir": str(tmp / "fakedb"),
                "port": db_port,
                "timeout": 5,
                "stop_timeout": 3,
            },
            "services": [
                {"name": "auth", "binary": str(stub),
                 "args": ["--event", str(event), "--name", "auth",
                          "--port", str(auth_port),
                          "--pidfile", str(tmp / "auth.pid"),
                          "--stop-delay", "0.4"],
                 "ready": {"tcp_host": "127.0.0.1", "tcp_port": auth_port},
                 "startup_timeout_seconds": 5, "stop_timeout_seconds": 4},
                {"name": "world", "binary": str(stub),
                 "args": ["--event", str(event), "--name", "world",
                          "--port", str(world_port),
                          "--pidfile", str(tmp / "world.pid"),
                          "--stop-delay", "0.4"],
                 "ready": {"tcp_host": "127.0.0.1", "tcp_port": world_port},
                 "startup_timeout_seconds": 5, "stop_timeout_seconds": 4},
            ],
        }
        config_path = tmp / "stack.json"
        config_path.write_text(json.dumps(stack_config))
        readiness_config = {
            "data_dir": str(staged),
            "db": {"client": client, "socket": sock, "user": "root",
                   "databases": {"auth": {"name": dbname, "updates": False}}},
            "manifest": {"manifest": str(manifest), "root": str(staged),
                         "require_marker": True,
                         "require_terrain_coverage": False},
            "ports": [
                {"name": "auth", "host": "127.0.0.1", "port": auth_port,
                 "listening": "auto"},
                {"name": "world", "host": "127.0.0.1", "port": world_port,
                 "listening": "auto"},
            ],
        }
        readiness_path = tmp / "readiness.json"
        readiness_path.write_text(json.dumps(readiness_config))

        bad_bind = subprocess.run(
            [sys.executable, str(CONTROL), "serve",
             "--stack-config", str(config_path),
             "--readiness-config", str(readiness_path),
             "--control-dir", str(tmp / "badcontrol"),
             "--host", "0.0.0.0", "--port", str(free_port())],
            capture_output=True, text=True, timeout=10)
        check(bad_bind.returncode != 0 and "NON_LOOPBACK_BIND" in bad_bind.stderr,
              f"NON_LOOPBACK_BIND_ACCEPTED rc={bad_bind.returncode} err={bad_bind.stderr!r}")
        print("ASSERT_OK: NON_LOOPBACK_BIND_REJECTED")

        real_control_dir = tmp / "real-control"
        real_control_dir.mkdir()
        link_control_dir = tmp / "link-control"
        link_control_dir.symlink_to(real_control_dir, target_is_directory=True)
        symlink_pair = subprocess.run(
            [sys.executable, str(CONTROL), "pair", "--control-dir", str(link_control_dir),
             "--scope", "read", "--label", "synthetic"],
            capture_output=True, text=True, timeout=10)
        check(symlink_pair.returncode != 0 and "CONTROL_DIR_INVALID" in symlink_pair.stderr,
              f"SYMLINK_CONTROL_DIR_ACCEPTED {symlink_pair.returncode} {symlink_pair.stderr!r}")
        print("ASSERT_OK: CONTROL_DIR_HARDENING")

        port = free_port()
        server_log = tmp / "server.log"
        with open(server_log, "wb") as log_handle:
            server_proc = subprocess.Popen(
                [sys.executable, str(CONTROL), "serve",
                 "--stack-config", str(config_path),
                 "--readiness-config", str(readiness_path),
                 "--control-dir", str(control_dir),
                 "--host", "127.0.0.1", "--port", str(port),
                 "--readiness-cache-seconds", "5",
                 "--idle-timeout-seconds", "1"],
                stdout=log_handle, stderr=subprocess.STDOUT,
                stdin=subprocess.DEVNULL)
        wait_for(lambda: os.path.exists(control_dir / "endpoint.json"), 5, "endpoint")
        endpoint = json.loads((control_dir / "endpoint.json").read_text())
        check(endpoint["host"] == "127.0.0.1" and endpoint["port"] == port,
              f"ENDPOINT_INVALID {endpoint}")
        wait_for(lambda: _connect(port), 5, "control listening")
        check((control_dir.stat().st_mode & 0o777) == 0o700, "CONTROL_DIR_MODE")
        req = make_request(port)

        st, _, obj = req("GET", "/v1/status")
        check(st == 401 and obj["error"]["code"] == "UNAUTHORIZED", f"NO_AUTH {st} {obj}")
        st, _, obj = req("GET", "/v1/status", token="not-a-token")
        check(st == 401 and obj["error"]["code"] == "UNAUTHORIZED", f"BAD_AUTH {st} {obj}")
        st, _, obj = req("GET", "/v1/status", version=None)
        check(st == 400 and obj["error"]["code"] == "CONTRACT_VERSION_REQUIRED",
              f"VERSION_REQUIRED {st} {obj}")
        st, _, obj = req("GET", "/v1/sql")
        check(st == 401, f"UNKNOWN_UNAUTHENTICATED {st} {obj}")
        st, _, obj = req("POST", "/v1/start", body={})
        check(st == 401, f"START_UNAUTHENTICATED {st} {obj}")
        print("ASSERT_OK: FAIL_CLOSED_UNAUTHENTICATED")

        pair_control = subprocess.run(
            [sys.executable, str(CONTROL), "pair", "--control-dir", str(control_dir),
             "--scope", "control", "--label", "synthetic-client"],
            capture_output=True, text=True, timeout=10)
        check(pair_control.returncode == 0, f"PAIR_CLI_FAILED {pair_control.stderr}")
        code_control = None
        for line in pair_control.stdout.splitlines():
            if line.startswith("PAIRING_CODE="):
                code_control = line.split("=", 1)[1]
        check(code_control and len(code_control) == 8, "PAIR_CODE_MISSING")
        st, _, obj = req("POST", "/v1/pair", body={"code": "WRONGCD1", "client_label": "x"})
        check(st == 401 and obj["error"]["code"] == "PAIRING_INVALID",
              f"WRONG_PAIR_CODE {st} {obj}")
        st, _, obj = req("POST", "/v1/pair",
                         body={"code": code_control, "client_label": "synthetic-client"})
        check(st == 200 and obj["contract_version"] == 1, f"PAIR_FAILED {st} {obj}")
        token_control = obj["token"]
        client_control = obj["client_id"]
        check(set(obj["scopes"]) == {"read", "control"}, f"PAIR_SCOPES {obj['scopes']}")
        st, _, obj = req("POST", "/v1/pair",
                         body={"code": code_control, "client_label": "synthetic-client"})
        check(st == 401 and obj["error"]["code"] == "PAIRING_INVALID",
              f"REUSED_PAIR_CODE {st} {obj}")
        pair_read = subprocess.run(
            [sys.executable, str(CONTROL), "pair", "--control-dir", str(control_dir),
             "--scope", "read", "--label", "read-client"],
            capture_output=True, text=True, timeout=10)
        check(pair_read.returncode == 0, "PAIR_READ_CLI_FAILED")
        code_read = [l.split("=", 1)[1] for l in pair_read.stdout.splitlines()
                     if l.startswith("PAIRING_CODE=")][0]
        st, _, obj = req("POST", "/v1/pair", body={"code": code_read,
                                                   "client_label": "read-client"})
        check(st == 200 and obj["scopes"] == ["read"], f"PAIR_READ_FAILED {st} {obj}")
        token_read = obj["token"]
        pairings_text = (control_dir / "pairings.json").read_text()
        clients_text = (control_dir / "clients.json").read_text()
        check(code_control not in pairings_text and code_read not in pairings_text,
              "PAIR_CODE_STORED_PLAINTEXT")
        check(token_control not in clients_text and token_read not in clients_text,
              "TOKEN_STORED_PLAINTEXT")
        check((control_dir / "clients.json").stat().st_mode & 0o777 == 0o600,
              "CLIENTS_FILE_MODE")
        print("ASSERT_OK: EXPLICIT_PAIRING_AND_HASHED_STORAGE")

        st, _, obj = req("GET", "/v1/status", token=token_read, version=None)
        check(st == 400 and obj["error"]["code"] == "CONTRACT_VERSION_REQUIRED",
              f"MISSING_VERSION {st} {obj}")
        st, _, obj = req("GET", "/v1/status", token=token_read, version="2")
        check(st == 426 and obj["error"]["code"] == "UNSUPPORTED_CONTRACT_VERSION",
              f"VERSION_MISMATCH {st} {obj}")
        st, hdrs, obj = req("GET", "/v1/status", token=token_read,
                            headers={"Origin": "https://example.invalid"})
        check(st == 403 and obj["error"]["code"] == "FORBIDDEN_ORIGIN",
              f"ORIGIN_ALLOWED {st} {obj}")
        st, _, obj = req("GET", "/v1/sql", token=token_control)
        check(st == 404 and obj["error"]["code"] == "NOT_FOUND", f"UNKNOWN_ROUTE {st} {obj}")
        st, hdrs, obj = req("POST", "/v1/status", token=token_control)
        check(st == 405 and hdrs.get("allow") == "GET", f"METHOD_NOT_ALLOWED {st} {obj}")
        st, _, obj = req("POST", "/v1/start", token=token_read,
                         headers={"Idempotency-Key": "read-start"})
        check(st == 403 and obj["error"]["code"] == "FORBIDDEN_SCOPE",
              f"READ_SCOPE_START {st} {obj}")
        st, _, obj = req("GET", "/v1/status", token=token_read)
        check(st == 200 and obj["state"] == "stopped", f"READ_STATUS {st} {obj}")

        st, _, obj = req("GET", "/v1/status", token=token_read,
                         headers={"Host": "evil.example"})
        check(st == 400 and obj["error"]["code"] == "INVALID_HOST",
              f"BAD_HOST_ACCEPTED {st} {obj}")
        st, _, obj = req("GET", "/v1/status", token=token_read,
                         headers={"Host": "127.0.0.1:9"})
        check(st == 400 and obj["error"]["code"] == "INVALID_HOST",
              f"WRONG_HOST_PORT_ACCEPTED {st} {obj}")
        st, _, obj = raw_request(port, "GET", "/v1/status", [
            ("Host", f"127.0.0.1:{port}"),
            ("X-LoA-Contract-Version", "1"),
            ("X-LoA-Contract-Version", "1"),
            ("Authorization", f"Bearer {token_read}"),
        ])
        check(st == 400 and obj["error"]["code"] == "INVALID_REQUEST",
              f"DUPLICATE_VERSION_ACCEPTED {st} {obj}")
        print("ASSERT_OK: VERSION_SCOPE_AND_ROUTE_ENFORCEMENT")

        st, hdrs, obj = req("GET", "/v1/readiness", token=token_control)
        check(st == 200 and obj["ready"] is False, f"READINESS_STOPPED {st} {obj}")
        items = items_by_id(obj)
        for item_id in ("database_reachable", "schema_current", "manifest_complete",
                        "no_placeholder_tiles", "mmap_coverage", "loopback_only_ports"):
            check(items[item_id]["status"] in ("pass", "warn"),
                  f"READINESS_ITEM {item_id} {items[item_id]}")
        check(items["auth_service"]["status"] == "fail" and
              items["auth_service"]["code"] == "SERVICE_NOT_RUNNING",
              f"STOPPED_SERVICE {items.get('auth_service')}")
        check(items["world_service"]["status"] == "fail", "WORLD_STOPPED_PASS")
        st, _, obj = req("GET", "/v1/status", token=token_control)
        check(st == 200 and obj["contract_version"] == 1 and
              obj["state"] == "stopped" and obj["database"]["state"] == "stopped",
              f"STATUS_STOPPED {obj}")
        check(token_control not in json.dumps(obj), "TOKEN_IN_STATUS")
        print("ASSERT_OK: READINESS_GATE_WHILE_STOPPED")

        st, _, obj = req("POST", "/v1/start", token=token_control)
        check(st == 400 and obj["error"]["code"] == "IDEMPOTENCY_KEY_REQUIRED",
              f"START_NO_KEY {st} {obj}")
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-1"})
        check(st == 202 and obj["accepted"] is True and obj["state"] == "starting",
              f"START_ACCEPT {st} {obj}")
        start_op = obj["operation_id"]
        st2, _, obj2 = req("POST", "/v1/start", token=token_control,
                           headers={"Idempotency-Key": "start-1"})
        check(st2 == 202 and obj2 == obj, f"START_IDEMPOTENT_REPLAY {st2} {obj2}")
        st3, _, obj3 = req("POST", "/v1/start", token=token_control,
                           headers={"Idempotency-Key": "start-other"})
        check(st3 == 409 and obj3["error"]["code"] == "OPERATION_BUSY" and
              obj3["error"]["retryable"] is True, f"START_BUSY {st3} {obj3}")
        wait_for(lambda: _state_is(req, token_control, "running"), 10, "running")
        st, _, obj = req("GET", "/v1/status", token=token_control)
        check(st == 200 and obj["state"] == "running", f"STATUS_RUNNING {obj}")
        check(obj["operation"]["action"] == "start" and
              obj["operation"]["status"] == "succeeded",
              f"START_OP {obj['operation']}")
        check(obj["operation"]["id"] == start_op, "START_OP_ID_DIFFERS")
        check([s["name"] for s in obj["services"]] == ["auth", "world"] and
              all(s["state"] == "running" for s in obj["services"]),
              f"SERVICES_NOT_RUNNING {obj['services']}")
        events = event.read_text().splitlines()
        check(events[:4] == ["db:start", "start:auth", "start:world"],
              f"START_EVENT_ORDER {events}")
        readiness = wait_for(
            lambda: (lambda o: o if o.get("ready") else None)(
                req("GET", "/v1/readiness", token=token_control)[2]),
            10, "ready")
        items = items_by_id(readiness)
        for item_id in ("database_reachable", "schema_current", "manifest_complete",
                        "no_placeholder_tiles", "mmap_coverage", "loopback_only_ports",
                        "auth_service", "world_service"):
            check(items[item_id]["status"] in ("pass", "warn"),
                  f"READY_ITEM {item_id} {items[item_id]}")
        check(readiness["counts"]["fail"] == 0, f"READINESS_COUNTS {readiness['counts']}")
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-again"})
        check(st == 200 and obj["accepted"] is False and obj["state"] == "running",
              f"START_ALREADY {st} {obj}")
        events_after = event.read_text().splitlines()
        check(events_after == events, f"START_ALREADY_RESTARTED {events_after}")
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-1"})
        check(st == 202 and obj["accepted"] is True and obj["operation_id"] == start_op,
              f"START_REPLAY_AFTER_DONE {st} {obj}")
        print("ASSERT_OK: START_READINESS_AND_IDEMPOTENCY")

        st, _, obj = req("GET", "/v1/readiness", token=token_control)
        check(st == 200 and obj["ready"] is True, f"READINESS_PRIME {st} {obj}")
        status_running = json.loads(stack_status(config_path))
        pids_running = {entry["name"]: entry["pid"]
                        for entry in status_running["services"]}
        os.kill(pids_running["auth"], signal.SIGKILL)
        time.sleep(0.3)
        st, _, obj = req("GET", "/v1/readiness", token=token_control)
        items = items_by_id(obj)
        check(st == 200 and obj["ready"] is False and
              items["auth_service"]["status"] == "fail",
              f"STALE_READINESS_CACHE {st} {obj}")
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-recover"})
        check(st == 202, f"RECOVERY_START {st} {obj}")
        wait_for(lambda: _state_is(req, token_control, "running"), 10, "recovered")
        print("ASSERT_OK: READINESS_CACHE_INVALIDATION")

        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "huge"},
                         raw_body=b"{" + b" " * 5000 + b"}")
        check(st == 413 and obj["error"]["code"] == "PAYLOAD_TOO_LARGE",
              f"OVERSIZE_BODY {st} {obj}")
        st, _, obj = req("POST", "/v1/stop", token=token_control,
                         headers={"Idempotency-Key": "stop-invalid"},
                         body={"timeout_seconds": 0})
        check(st == 400 and obj["error"]["code"] == "INVALID_REQUEST",
              f"STOP_BAD_TIMEOUT {st} {obj}")
        st, _, obj = req("POST", "/v1/stop", token=token_control)
        check(st == 400 and obj["error"]["code"] == "IDEMPOTENCY_KEY_REQUIRED",
              f"STOP_NO_KEY {st} {obj}")
        print("ASSERT_OK: REQUEST_LIMITS_AND_VALIDATION")

        st, _, obj = req("POST", "/v1/stop", token=token_control,
                         headers={"Idempotency-Key": "stop-1"},
                         body={"timeout_seconds": 5})
        check(st == 202 and obj["accepted"] is True and obj["state"] == "stopping",
              f"STOP_ACCEPT {st} {obj}")
        stop_op = obj["operation_id"]
        st2, _, obj2 = req("POST", "/v1/stop", token=token_control,
                           headers={"Idempotency-Key": "stop-1"},
                           body={"timeout_seconds": 5})
        check(st2 == 202 and obj2 == obj, f"STOP_IDEMPOTENT_REPLAY {st2} {obj2}")
        st_conflict, _, obj_conflict = req(
            "POST", "/v1/stop", token=token_control,
            headers={"Idempotency-Key": "stop-1"},
            body={"timeout_seconds": 6})
        check(st_conflict == 409 and
              obj_conflict["error"]["code"] == "IDEMPOTENCY_CONFLICT",
              f"STOP_IDEMPOTENCY_CONFLICT {st_conflict} {obj_conflict}")
        st3, _, obj3 = req("POST", "/v1/stop", token=token_control,
                           headers={"Idempotency-Key": "stop-other"})
        check(st3 == 409 and obj3["error"]["code"] == "OPERATION_BUSY",
              f"STOP_BUSY {st3} {obj3}")
        wait_for(lambda: _state_is(req, token_control, "stopped"), 15, "stopped")
        st, _, obj = req("GET", "/v1/status", token=token_control)
        check(obj["operation"]["id"] == stop_op and
              obj["operation"]["status"] == "succeeded",
              f"STOP_OP {obj['operation']}")
        events = event.read_text().splitlines()
        rev = events[::-1]
        last_world = len(events) - 1 - rev.index("stop:world")
        last_auth = len(events) - 1 - rev.index("stop:auth")
        last_db = len(events) - 1 - rev.index("db:stop")
        check(last_world < last_auth < last_db, f"STOP_ORDER {events}")
        st, _, obj = req("POST", "/v1/stop", token=token_control,
                         headers={"Idempotency-Key": "stop-again"})
        check(st == 200 and obj["accepted"] is False and obj["state"] == "stopped",
              f"STOP_ALREADY {st} {obj}")
        st, _, obj = req("GET", "/v1/readiness", token=token_control)
        items = items_by_id(obj)
        check(obj["ready"] is False and items["auth_service"]["status"] == "fail",
              f"READINESS_AFTER_STOP {obj}")
        print("ASSERT_OK: STOP_ORDER_AND_REPLAY")

        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-idle"})
        check(st == 202, f"IDLE_START {st} {obj}")
        wait_for(lambda: _state_is(req, token_control, "running"), 10, "idle running")
        time.sleep(3.0)
        st, _, obj = req("GET", "/v1/status", token=token_control)
        check(st == 200 and obj["state"] == "stopped" and
              obj["operation"]["action"] == "stop" and
              obj["operation"].get("reason") == "idle_timeout",
              f"IDLE_SHUTDOWN {obj}")
        print("ASSERT_OK: IDLE_TIMEOUT_SHUTDOWN")

        pair_revoke = subprocess.run(
            [sys.executable, str(CONTROL), "pair", "--control-dir", str(control_dir),
             "--scope", "read", "--label", "revoke-me"],
            capture_output=True, text=True, timeout=10)
        code_revoke = [l.split("=", 1)[1] for l in pair_revoke.stdout.splitlines()
                       if l.startswith("PAIRING_CODE=")][0]
        st, _, obj = req("POST", "/v1/pair", body={"code": code_revoke,
                                                   "client_label": "revoke-me"})
        check(st == 200, "REVOKE_PAIR_FAILED")
        token_revoke = obj["token"]
        check(req("GET", "/v1/status", token=token_revoke)[0] == 200, "REVOKE_TOKEN_INVALID")
        revoked = subprocess.run(
            [sys.executable, str(CONTROL), "revoke", "--control-dir", str(control_dir),
             "--client-id", obj["client_id"]],
            capture_output=True, text=True, timeout=10)
        check(revoked.returncode == 0 and "CLIENT_REVOKED" in revoked.stdout,
              f"REVOKE_FAILED {revoked.stdout} {revoked.stderr}")
        st, _, _ = req("GET", "/v1/status", token=token_revoke)
        check(st == 401, f"REVOKED_TOKEN_ACCEPTED {st}")
        print("ASSERT_OK: TOKEN_REVOCATION")

        limited = subprocess.run(
            [sys.executable, str(CONTROL), "pair", "--control-dir", str(control_dir),
             "--scope", "read", "--label", "rate-limit"],
            capture_output=True, text=True, timeout=10)
        code_limited = [l.split("=", 1)[1] for l in limited.stdout.splitlines()
                        if l.startswith("PAIRING_CODE=")][0]
        for attempt in range(5):
            st, _, obj = req("POST", "/v1/pair",
                             body={"code": f"BADCODE{attempt}",
                                   "client_label": "rate-limit"})
            check(st == 401 and obj["error"]["code"] == "PAIRING_INVALID",
                  f"RATE_ATTEMPT {attempt} {st} {obj}")
        st, _, obj = req("POST", "/v1/pair",
                         body={"code": code_limited, "client_label": "rate-limit"})
        check(st == 429 and obj["error"]["code"] == "PAIRING_RATE_LIMITED",
              f"PAIRING_RATE_NOT_PERSISTED {st} {obj}")
        failures = json.loads((control_dir / "pair-failures.json").read_text())
        check(failures.get("schema") == "loa-control-pair-failures/v1" and
              len(failures.get("attempts", [])) >= 5,
              f"PAIR_FAILURES_NOT_PERSISTED {failures}")
        print("ASSERT_OK: PAIRING_RATE_LIMIT_PERSISTED")

        log_text = (control_dir / "control.log").read_text()
        for secret in (token_control, token_read, token_revoke, code_control, code_read):
            check(secret not in log_text, "SECRET_LEAKED_IN_CONTROL_LOG")
        server_log_text = server_log.read_text(errors="replace")
        check(token_control not in server_log_text, "SECRET_LEAKED_IN_SERVER_LOG")
        print("ASSERT_OK: REDACTED_LOGS")
        print("CONTROL_CONTRACT_PASS")
        return 0
    finally:
        if server_proc is not None:
            server_proc.terminate()
            try:
                server_proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                server_proc.kill()
                server_proc.wait(timeout=5)
        if config_path is not None:
            try:
                subprocess.run([sys.executable, str(STACK), "--config", str(config_path),
                                "stop"], capture_output=True, timeout=20)
            except Exception:
                pass
        try:
            db_exec(client, sock, f"DROP DATABASE IF EXISTS `{dbname}`;")
        except TestFailure:
            pass
        shutil.rmtree(tmp, ignore_errors=True)


def _connect(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.2):
            return True
    except OSError:
        return False


def _state_is(req, token, expected):
    st, _, obj = req("GET", "/v1/status", token=token)
    return st == 200 and obj.get("state") == expected


def stack_status(config_path):
    proc = subprocess.run(
        [sys.executable, str(STACK), "--config", str(config_path), "status"],
        capture_output=True, text=True, timeout=20)
    if proc.returncode != 0:
        raise TestFailure(f"STACK_STATUS_FAILED {proc.returncode} {proc.stdout} {proc.stderr}")
    return proc.stdout


if __name__ == "__main__":
    try:
        sys.exit(main())
    except TestFailure as exc:
        print(f"ASSERT_FAIL: {exc}")
        sys.exit(1)
