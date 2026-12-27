#!/usr/bin/env python3
"""Native companion control endpoint check (host-compiled C++)."""
import http.client
import json
import os
import signal
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SOURCE = REPO / "contrib/android/companion/companion_control.cpp"


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def free_port():
    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    return port


def wait_for(predicate, timeout, label):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if predicate():
            return
        time.sleep(0.05)
    raise CheckFailure(f"TIMEOUT {label}")


def connect_ok(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.2):
            return True
    except OSError:
        return False


FAKE_BACKEND = r'''#!/usr/bin/env python3
import json, os, sys, time
state_path = os.environ.get("FAKE_BACKEND_STATE")
events_path = os.environ.get("FAKE_BACKEND_EVENTS")

def load():
    try:
        with open(state_path) as f:
            return json.load(f)
    except Exception:
        return {"state": "stopped", "auth_ready": True, "fail_start": False,
                "start_delay": 0.6, "stop_delay": 0.2}

def save(data):
    tmp = state_path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(data, f)
    os.replace(tmp, state_path)

def event(name):
    with open(events_path, "a") as f:
        f.write(name + "\n")

def stopped_status(data):
    return {"state": "stopped", "database": {"state": "stopped"},
            "services": [{"name": "auth", "state": "stopped", "ready": False},
                         {"name": "world", "state": "stopped", "ready": False}],
            "last_error": data.get("last_error")}

def status(data):
    if data.get("state") != "running":
        out = stopped_status(data)
        if data.get("last_error"):
            out["last_error"] = data["last_error"]
        return out
    auth_ready = data.get("auth_ready", True)
    if not auth_ready:
        return {"state": "degraded", "database": {"state": "running"},
                "services": [{"name": "auth", "state": "degraded", "ready": False},
                             {"name": "world", "state": "running", "ready": True}],
                "last_error": "AUTH_EXITED"}
    return {"state": "running", "database": {"state": "running"},
            "services": [{"name": "auth", "state": "running", "ready": True},
                         {"name": "world", "state": "running", "ready": True}],
            "last_error": None}

cmd = sys.argv[1] if len(sys.argv) > 1 else ""
data = load()
if cmd == "status":
    if data.get("status_mode") == "malformed":
        print("not-json")
    else:
        print(json.dumps(status(data)))
elif cmd == "readiness":
    items = [{"id": "database_reachable", "status": "pass", "code": "OK"},
             {"id": "schema_current", "status": "pass", "code": "OK"},
             {"id": "manifest_complete", "status": "pass", "code": "OK"},
             {"id": "no_placeholder_tiles", "status": "pass", "code": "OK"},
             {"id": "mmap_coverage", "status": "pass", "code": "OK"},
             {"id": "loopback_only_ports", "status": "pass", "code": "OK"}]
    if data.get("readiness_mode") == "duplicate_id":
        items.append({"id": "auth_service", "status": "pass", "code": "OK"})
    print(json.dumps({"items": items}))
elif cmd == "start":
    event("start")
    time.sleep(float(data.get("start_delay", 0.2)))
    if data.get("fail_start"):
        sys.stderr.write("CODE=START_FAILED\n")
        sys.exit(1)
    data.update({"state": "running", "auth_ready": True, "last_error": None})
    save(data)
elif cmd == "stop":
    event("stop:" + (sys.argv[2] if len(sys.argv) > 2 else "default"))
    time.sleep(float(data.get("stop_delay", 0.1)))
    data.update({"state": "stopped", "last_error": None})
    save(data)
else:
    sys.exit(2)
'''


def write_exec(path, text):
    path.write_text(text)
    path.chmod(0o755)
    return path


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


def raw_request(port, method, path, headers, body=b""):
    lines = [f"{method} {path} HTTP/1.1"]
    for name, value in headers:
        lines.append(f"{name}: {value}")
    if body or method == "POST":
        if not any(k.lower() == "content-length" for k, _ in headers):
            lines.append(f"Content-Length: {len(body)}")
    raw = ("\r\n".join(lines) + "\r\n\r\n").encode() + body
    with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
        sock.sendall(raw)
        chunks = []
        while True:
            part = sock.recv(4096)
            if not part:
                break
            chunks.append(part)
    data = b"".join(chunks)
    head, _, payload = data.partition(b"\r\n\r\n")
    status_line = head.split(b"\r\n", 1)[0].decode()
    status = int(status_line.split()[1])
    try:
        obj = json.loads(payload.decode()) if payload else {}
    except (UnicodeDecodeError, json.JSONDecodeError):
        obj = {"raw": payload.decode(errors="replace")}
    return status, obj


def pair_cli(binary, control_dir, scopes, label="synthetic-client", ttl=None):
    cmd = [str(binary), "pair", "--control-dir", str(control_dir)]
    for scope in scopes:
        cmd.extend(["--scope", scope])
    cmd.extend(["--label", label])
    if ttl is not None:
        cmd.extend(["--ttl-seconds", str(ttl)])
    return subprocess.run(cmd, capture_output=True, text=True, timeout=10)


def main():
    tmp = Path(tempfile.mkdtemp(prefix="companion-control.", dir="/tmp"))
    binary = tmp / "companion_control"
    compiled = subprocess.run(
        ["g++", "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
         "-o", str(binary), str(SOURCE)],
        capture_output=True, text=True, timeout=120)
    check(compiled.returncode == 0, f"COMPILE_FAILED {compiled.stderr}")
    print("ASSERT_OK: NATIVE_CONTROL_COMPILES")

    backend = write_exec(tmp / "fake_backend.py", FAKE_BACKEND)
    state_path = tmp / "backend-state.json"
    events_path = tmp / "backend-events.log"
    state_path.write_text(json.dumps({"state": "stopped", "auth_ready": True,
                                      "fail_start": False, "start_delay": 0.8,
                                      "stop_delay": 0.2}))
    events_path.write_text("")

    control_dir = tmp / "control"
    pair_symlink_target = tmp / "real-control"
    pair_symlink_target.mkdir()
    control_dir.symlink_to(pair_symlink_target, target_is_directory=True)
    bad_pair = pair_cli(binary, control_dir, ["read"])
    check(bad_pair.returncode != 0 and "CONTROL_DIR_INVALID" in bad_pair.stderr,
          f"SYMLINK_CONTROL_DIR_ACCEPTED {bad_pair.returncode} {bad_pair.stderr}")
    control_dir.unlink()
    print("ASSERT_OK: CONTROL_DIR_HARDENING")

    bad_scope = pair_cli(binary, control_dir, ["root"])
    check(bad_scope.returncode != 0, "BAD_SCOPE_ACCEPTED")
    bad_bind = subprocess.run(
        [str(binary), "serve", "--control-dir", str(control_dir),
         "--backend-helper", str(backend), "--host", "0.0.0.0",
         "--port", str(free_port())],
        capture_output=True, text=True, timeout=10)
    check(bad_bind.returncode != 0 and "NON_LOOPBACK_BIND" in bad_bind.stderr,
          f"NON_LOOPBACK_BIND_ACCEPTED {bad_bind.returncode} {bad_bind.stderr}")
    print("ASSERT_OK: BIND_AND_SCOPE_VALIDATION")

    port = free_port()
    server_log = tmp / "server.log"
    env = os.environ.copy()
    env["FAKE_BACKEND_STATE"] = str(state_path)
    env["FAKE_BACKEND_EVENTS"] = str(events_path)
    server_proc = None
    try:
        with open(server_log, "wb") as log_handle:
            server_proc = subprocess.Popen(
                [str(binary), "serve", "--control-dir", str(control_dir),
                 "--backend-helper", str(backend), "--host", "127.0.0.1",
                 "--port", str(port), "--readiness-cache-seconds", "5",
                 "--idle-timeout-seconds", "1"],
                stdout=log_handle, stderr=subprocess.STDOUT,
                stdin=subprocess.DEVNULL, env=env)
        wait_for(lambda: (control_dir / "endpoint.json").exists(), 5, "endpoint")
        endpoint = json.loads((control_dir / "endpoint.json").read_text())
        check(endpoint["host"] == "127.0.0.1" and endpoint["port"] == port and
              endpoint["contract_version"] == 1, f"ENDPOINT_INVALID {endpoint}")
        wait_for(lambda: connect_ok(port), 5, "control listening")
        check((control_dir.stat().st_mode & 0o777) == 0o700, "CONTROL_DIR_MODE")
        req = make_request(port)

        st, _, obj = req("GET", "/v1/status")
        check(st == 401 and obj["error"]["code"] == "UNAUTHORIZED", f"NO_AUTH {st} {obj}")
        st, _, obj = req("GET", "/v1/status", token="not-a-token")
        check(st == 401 and obj["error"]["code"] == "UNAUTHORIZED", f"BAD_AUTH {st} {obj}")
        st, _, obj = req("GET", "/v1/status", version=None)
        check(st == 400 and obj["error"]["code"] == "CONTRACT_VERSION_REQUIRED",
              f"VERSION_REQUIRED {st} {obj}")
        st, _, obj = req("GET", "/v1/status", token="not-a-token", version="2")
        check(st == 426 and obj["error"]["code"] == "UNSUPPORTED_CONTRACT_VERSION",
              f"BAD_VERSION {st} {obj}")
        st, _, obj = req("GET", "/v1/sql")
        check(st == 401, f"UNKNOWN_UNAUTHENTICATED {st} {obj}")
        st, _, obj = req("POST", "/v1/start", body={})
        check(st == 401, f"START_UNAUTHENTICATED {st} {obj}")
        print("ASSERT_OK: FAIL_CLOSED_UNAUTHENTICATED")

        p = pair_cli(binary, control_dir, ["control"], label="synthetic-control")
        check(p.returncode == 0, f"PAIR_CLI_FAILED {p.stderr}")
        code_control = [line.split("=", 1)[1] for line in p.stdout.splitlines()
                        if line.startswith("PAIRING_CODE=")]
        check(len(code_control) == 1 and len(code_control[0]) == 8,
              f"PAIR_CODE_MISSING {p.stdout}")
        code_control = code_control[0]
        st, _, obj = req("POST", "/v1/pair",
                         body={"code": "WRONGCD1", "client_label": "x"})
        check(st == 401 and obj["error"]["code"] == "PAIRING_INVALID",
              f"WRONG_PAIR_CODE {st} {obj}")
        st, _, obj = req("POST", "/v1/pair",
                         body={"code": code_control, "client_label": "synthetic-control"})
        check(st == 200 and obj["contract_version"] == 1, f"PAIR_FAILED {st} {obj}")
        token_control = obj["token"]
        client_control = obj["client_id"]
        check(set(obj["scopes"]) == {"read", "control"}, f"PAIR_SCOPES {obj['scopes']}")
        st, _, obj = req("POST", "/v1/pair",
                         body={"code": code_control, "client_label": "synthetic-control"})
        check(st == 401 and obj["error"]["code"] == "PAIRING_INVALID",
              f"PAIR_CODE_REUSED {st} {obj}")
        pairings = json.loads((control_dir / "pairings.json").read_text())
        check(pairings["pairings"] == [], f"PAIRING_NOT_CONSUMED {pairings}")
        pairings_text = (control_dir / "pairings.json").read_text()
        clients_text = (control_dir / "clients.json").read_text()
        clients = json.loads(clients_text)
        check(code_control not in pairings_text and
              token_control not in clients_text and
              len(clients["clients"]) == 1 and
              len(clients["clients"][0]["token_hash"]) == 64,
              "TOKEN_NOT_HASHED_AT_REST")
        check(((control_dir / "clients.json").stat().st_mode & 0o777) == 0o600 and
              ((control_dir / "pairings.json").stat().st_mode & 0o777) == 0o600 and
              ((control_dir / "endpoint.json").stat().st_mode & 0o777) == 0o600,
              "CONTROL_STATE_FILE_MODE")
        st, _, obj = req("POST", "/v1/pair", body={"code": "AAAAAAAA",
                                                   "client_label": "x",
                                                   "extra": 1})
        check(st == 400 and obj["error"]["code"] == "INVALID_REQUEST",
              f"PAIR_UNKNOWN_FIELD {st} {obj}")
        st, _, obj = req("POST", "/v1/pair", raw_body="{not-json",
                         content_type="application/json")
        check(st == 400 and obj["error"]["code"] == "INVALID_REQUEST",
              f"PAIR_MALFORMED_JSON {st} {obj}")
        st, _, obj = req("POST", "/v1/pair", body={"code": "AAAAAAAA"},
                         content_type="text/plain")
        check(st == 415 and obj["error"]["code"] == "UNSUPPORTED_MEDIA_TYPE",
              f"PAIR_CONTENT_TYPE {st} {obj}")
        print("ASSERT_OK: PAIRING_AND_TOKEN_HYGIENE")

        p = pair_cli(binary, control_dir, ["read"], label="synthetic-read")
        check(p.returncode == 0, f"PAIR_READ_CLI_FAILED {p.stderr}")
        code_read = [line.split("=", 1)[1] for line in p.stdout.splitlines()
                     if line.startswith("PAIRING_CODE=")][0]
        st, _, obj = req("POST", "/v1/pair",
                         body={"code": code_read, "client_label": "synthetic-read"})
        check(st == 200 and set(obj["scopes"]) == {"read"}, f"PAIR_READ_FAILED {st} {obj}")
        token_read = obj["token"]
        st, _, obj = req("POST", "/v1/start", token=token_read,
                         headers={"Idempotency-Key": "read-start"})
        check(st == 403 and obj["error"]["code"] == "FORBIDDEN_SCOPE",
              f"READ_SCOPE_START {st} {obj}")
        st, _, obj = req("GET", "/v1/status", token=token_read)
        check(st == 200 and obj["state"] == "stopped", f"READ_STATUS {st} {obj}")
        check(obj.get("contract_version") == 1 and "database" in obj and
              "services" in obj and "operation" in obj and
              "last_readiness" in obj and
              obj.get("idle_timeout_seconds") == 1,
              f"STATUS_SCHEMA {obj}")
        st, _, obj = req("GET", "/v1/status", token=token_read, version=None)
        check(st == 400 and obj["error"]["code"] == "CONTRACT_VERSION_REQUIRED",
              f"VERSION_REQUIRED_AUTH {st} {obj}")
        st, hdrs, obj = req("GET", "/v1/status", token=token_read, version="2")
        check(st == 426 and obj["error"]["code"] == "UNSUPPORTED_CONTRACT_VERSION" and
              hdrs.get("x-loa-contract-version") == "1",
              f"BAD_VERSION_AUTH {st} {hdrs} {obj}")
        st, _, obj = req("GET", "/v1/sql", token=token_control)
        check(st == 404 and obj["error"]["code"] == "NOT_FOUND",
              f"UNKNOWN_ROUTE {st} {obj}")
        st, hdrs, obj = req("POST", "/v1/status", token=token_control,
                            headers={"Idempotency-Key": "x"})
        check(st == 405 and hdrs.get("allow") == "GET",
              f"METHOD_NOT_ALLOWED {st} {hdrs} {obj}")

        st, _, obj = req("GET", "/v1/status", token=token_read,
                         headers={"Host": "evil.example"})
        check(st == 400 and obj["error"]["code"] == "INVALID_HOST",
              f"BAD_HOST_ACCEPTED {st} {obj}")
        st, _, obj = req("GET", "/v1/status", token=token_read,
                         headers={"Host": "127.0.0.1:9"})
        check(st == 400 and obj["error"]["code"] == "INVALID_HOST",
              f"WRONG_HOST_PORT_ACCEPTED {st} {obj}")
        st, _, obj = req("GET", "/v1/status", token=token_read,
                         headers={"Origin": "http://127.0.0.1"})
        check(st == 403 and obj["error"]["code"] == "FORBIDDEN_ORIGIN",
              f"ORIGIN_ACCEPTED {st} {obj}")
        st, _, obj = req("GET", "/v1/status?x=1", token=token_read)
        check(st == 400 and obj["error"]["code"] == "INVALID_REQUEST",
              f"QUERY_ACCEPTED {st} {obj}")
        st, obj = raw_request(port, "GET", "/v1/status", [
            ("Host", f"127.0.0.1:{port}"),
            ("X-LoA-Contract-Version", "1"),
            ("X-LoA-Contract-Version", "1"),
            ("Authorization", "Bearer " + token_read),
        ])
        check(st == 400 and obj["error"]["code"] == "INVALID_REQUEST",
              f"DUPLICATE_VERSION_ACCEPTED {st} {obj}")
        print("ASSERT_OK: VERSION_SCOPE_AND_ROUTE_ENFORCEMENT")

        st, _, obj = req("GET", "/v1/readiness", token=token_control)
        items = {item["id"]: item for item in obj.get("items", [])}
        check(st == 200 and obj["ready"] is False, f"READINESS_STOPPED {st} {obj}")
        for item_id in ("database_reachable", "schema_current", "manifest_complete",
                        "no_placeholder_tiles", "mmap_coverage", "loopback_only_ports"):
            check(items[item_id]["status"] in ("pass", "warn"),
                  f"READINESS_ITEM {item_id} {items[item_id]}")
        check(items["auth_service"]["status"] == "fail" and
              items["auth_service"]["code"] == "SERVICE_NOT_RUNNING",
              f"READINESS_SERVICE {items['auth_service']}")
        print("ASSERT_OK: READINESS_GATE_WHILE_STOPPED")

        st, _, obj = req("POST", "/v1/start", token=token_control, body={})
        check(st == 400 and obj["error"]["code"] == "IDEMPOTENCY_KEY_REQUIRED",
              f"MISSING_IDEMPOTENCY {st} {obj}")
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-1"})
        check(st == 202 and obj["accepted"] is True and
              obj["state"] == "starting" and obj["operation_id"],
              f"START_ACCEPTED {st} {obj}")
        start_op = obj["operation_id"]
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-1"})
        check(st == 202 and obj["operation_id"] == start_op,
              f"START_IDEMPOTENT {st} {obj}")
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-2"})
        check(st == 409 and obj["error"]["code"] == "OPERATION_BUSY",
              f"OPERATION_BUSY {st} {obj}")
        print("ASSERT_OK: START_IDEMPOTENCY_AND_SINGLE_FLIGHT")

        def state_is(token, wanted):
            s, _, o = req("GET", "/v1/status", token=token)
            return s == 200 and o.get("state") == wanted

        wait_for(lambda: state_is(token_control, "running"), 10, "started")
        st, _, obj = req("GET", "/v1/readiness", token=token_control)
        items = {item["id"]: item for item in obj.get("items", [])}
        check(st == 200 and obj["ready"] is True and obj["counts"]["fail"] == 0 and
              items["auth_service"]["status"] == "pass" and
              items["world_service"]["status"] == "pass",
              f"READINESS_RUNNING {st} {obj}")
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-again"})
        check(st == 200 and obj["accepted"] is False and obj["state"] == "running",
              f"START_ALREADY {st} {obj}")
        check(events_path.read_text().splitlines().count("start") == 1,
              f"START_ALREADY_RESTARTED {events_path.read_text()}")
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-1"})
        check(st == 202 and obj["operation_id"] == start_op,
              f"START_REPLAY_AFTER_DONE {st} {obj}")
        print("ASSERT_OK: START_READINESS_AND_IDEMPOTENCY")

        data = json.loads(state_path.read_text())
        data["auth_ready"] = False
        state_path.write_text(json.dumps(data))
        st, _, obj = req("GET", "/v1/readiness", token=token_control)
        items = {item["id"]: item for item in obj.get("items", [])}
        check(st == 200 and obj["ready"] is False and
              items["auth_service"]["status"] == "fail",
              f"STALE_READINESS_CACHE {st} {obj}")
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-recover"})
        check(st == 202, f"RECOVERY_START {st} {obj}")
        wait_for(lambda: state_is(token_control, "running"), 10, "recovered")
        print("ASSERT_OK: READINESS_CACHE_INVALIDATION")

        data = json.loads(state_path.read_text())
        data["status_mode"] = "malformed"
        state_path.write_text(json.dumps(data))
        st, _, obj = req("GET", "/v1/status", token=token_control)
        check(st == 200 and obj.get("state") == "degraded" and
              obj.get("last_error") == "BACKEND_STATUS_INVALID",
              f"MALFORMED_STATUS_ACCEPTED {st} {obj}")
        st, _, obj = req("GET", "/v1/readiness", token=token_control)
        items = {item["id"]: item for item in obj.get("items", [])}
        check(st == 200 and obj.get("ready") is False and
              items.get("backend_status", {}).get("status") == "fail" and
              items["backend_status"].get("code") == "BACKEND_STATUS_INVALID",
              f"STATUS_FAILURE_READINESS_OPEN {st} {obj}")
        data.pop("status_mode", None)
        data["readiness_mode"] = "duplicate_id"
        state_path.write_text(json.dumps(data))
        st, _, obj = req("GET", "/v1/readiness", token=token_control)
        items = {item["id"]: item for item in obj.get("items", [])}
        check(st == 200 and obj.get("ready") is False and
              items.get("configuration", {}).get("status") == "fail" and
              items["configuration"].get("code") == "BACKEND_READINESS_INVALID",
              f"DUPLICATE_ITEM_ACCEPTED {st} {obj}")
        data.pop("readiness_mode", None)
        state_path.write_text(json.dumps(data))
        print("ASSERT_OK: MALFORMED_BACKEND_FAILS_CLOSED", flush=True)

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
        st, _, obj = req("POST", "/v1/stop", token=token_control,
                         headers={"Idempotency-Key": "stop-badtype"},
                         body={"timeout_seconds": "5"})
        check(st == 400 and obj["error"]["code"] == "INVALID_REQUEST",
              f"STOP_BAD_TYPE {st} {obj}")
        st, _, obj = req("POST", "/v1/stop", token=token_control)
        check(st == 400 and obj["error"]["code"] == "IDEMPOTENCY_KEY_REQUIRED",
              f"STOP_NO_KEY {st} {obj}")
        st, _, obj = req("POST", "/v1/stop", token=token_control,
                         headers={"Idempotency-Key": "stop-extra"},
                         body={"timeout_seconds": 5, "extra": 1})
        check(st == 400 and obj["error"]["code"] == "INVALID_REQUEST",
              f"STOP_UNKNOWN_FIELD {st} {obj}")
        print("ASSERT_OK: INPUT_VALIDATION")

        data = json.loads(state_path.read_text())
        data["stop_delay"] = 1.2
        state_path.write_text(json.dumps(data))
        st, _, obj = req("POST", "/v1/stop", token=token_control,
                         headers={"Idempotency-Key": "stop-1"},
                         body={"timeout_seconds": 12})
        check(st == 202 and obj["accepted"] is True and
              obj["state"] == "stopping" and obj["operation_id"],
              f"STOP_ACCEPTED {st} {obj}")
        stop_op = obj["operation_id"]
        st, _, obj2 = req("POST", "/v1/stop", token=token_control,
                          headers={"Idempotency-Key": "stop-1"},
                          body={"timeout_seconds": 12})
        check(st == 202 and obj2 == obj,
              f"STOP_IDEMPOTENT {st} {obj2}")
        st, _, obj = req("POST", "/v1/stop", token=token_control,
                         headers={"Idempotency-Key": "stop-1"},
                         body={"timeout_seconds": 13})
        check(st == 409 and obj["error"]["code"] == "IDEMPOTENCY_CONFLICT",
              f"STOP_IDEMPOTENCY_CONFLICT {st} {obj}")
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-during-stop"})
        check(st == 409 and obj["error"]["code"] == "OPERATION_BUSY",
              f"START_DURING_STOP {st} {obj}")
        wait_for(lambda: state_is(token_control, "stopped"), 10, "stopped")
        st, _, obj = req("GET", "/v1/status", token=token_control)
        check(st == 200 and obj["operation"]["id"] == stop_op and
              obj["operation"]["status"] == "succeeded" and
              "stop:12" in events_path.read_text().splitlines(),
              f"STOP_OP {obj} {events_path.read_text()}")
        st, _, obj = req("POST", "/v1/stop", token=token_control,
                         headers={"Idempotency-Key": "stop-again"})
        check(st == 200 and obj["accepted"] is False and obj["state"] == "stopped",
              f"STOP_ALREADY {st} {obj}")
        st, _, obj = req("GET", "/v1/readiness", token=token_control)
        items = {item["id"]: item for item in obj.get("items", [])}
        check(obj["ready"] is False and items["auth_service"]["status"] == "fail",
              f"READINESS_AFTER_STOP {obj}")
        print("ASSERT_OK: STOP_TIMEOUT_AND_REPLAY")

        data = json.loads(state_path.read_text())
        data["start_delay"] = 0.1
        data["stop_delay"] = 0.1
        data["fail_start"] = True
        state_path.write_text(json.dumps(data))
        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-fail"})
        check(st == 202, f"FAIL_START_ACCEPTED {st} {obj}")
        wait_for(lambda: (req("GET", "/v1/status", token=token_control)[2]
                          .get("operation", {}) or {}).get("status") == "failed",
                 10, "failed start")
        st, _, obj = req("GET", "/v1/status", token=token_control)
        check(obj["operation"]["error"]["code"] == "START_FAILED",
              f"OP_ERROR_CODE {obj}")
        data = json.loads(state_path.read_text())
        data["fail_start"] = False
        state_path.write_text(json.dumps(data))
        print("ASSERT_OK: BACKEND_ERROR_PROPAGATION")

        st, _, obj = req("POST", "/v1/start", token=token_control,
                         headers={"Idempotency-Key": "start-idle"})
        check(st == 202, f"IDLE_START {st} {obj}")
        wait_for(lambda: state_is(token_control, "running"), 10, "idle running")
        time.sleep(3.0)
        st, _, obj = req("GET", "/v1/status", token=token_control)
        check(st == 200 and obj["state"] == "stopped" and
              obj["operation"]["action"] == "stop" and
              obj["operation"].get("reason") == "idle_timeout",
              f"IDLE_SHUTDOWN {obj}")
        print("ASSERT_OK: IDLE_TIMEOUT_SHUTDOWN")

        p = pair_cli(binary, control_dir, ["read"], label="revoke-me")
        code_revoke = [line.split("=", 1)[1] for line in p.stdout.splitlines()
                       if line.startswith("PAIRING_CODE=")][0]
        st, _, obj = req("POST", "/v1/pair",
                         body={"code": code_revoke, "client_label": "revoke-me"})
        check(st == 200, f"REVOKE_PAIR_FAILED {st} {obj}")
        token_revoke = obj["token"]
        check(req("GET", "/v1/status", token=token_revoke)[0] == 200,
              "REVOKE_TOKEN_INVALID")
        revoked = subprocess.run(
            [str(binary), "revoke", "--control-dir", str(control_dir),
             "--client-id", obj["client_id"]],
            capture_output=True, text=True, timeout=10)
        check(revoked.returncode == 0 and "CLIENT_REVOKED" in revoked.stdout,
              f"REVOKE_FAILED {revoked.stdout} {revoked.stderr}")
        st, _, _ = req("GET", "/v1/status", token=token_revoke)
        check(st == 401, f"REVOKED_TOKEN_ACCEPTED {st}")
        print("ASSERT_OK: TOKEN_REVOCATION")

        p = pair_cli(binary, control_dir, ["read"], label="rate-limit")
        code_limited = [line.split("=", 1)[1] for line in p.stdout.splitlines()
                        if line.startswith("PAIRING_CODE=")][0]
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
        for secret in (token_control, token_read, token_revoke,
                       code_control, code_read, code_limited):
            check(secret not in log_text, "SECRET_LEAKED_IN_CONTROL_LOG")
        server_log_text = server_log.read_text(errors="replace")
        check(token_control not in server_log_text, "SECRET_LEAKED_IN_SERVER_LOG")
        print("ASSERT_OK: REDACTED_LOGS")
        print("COMPANION_CONTROL_CHECK_PASS")
        return 0
    finally:
        if server_proc is not None:
            server_proc.terminate()
            try:
                server_proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                server_proc.kill()
                server_proc.wait(timeout=5)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except CheckFailure as exc:
        print(f"COMPANION_CONTROL_CHECK_FAIL {exc}", file=sys.stderr)
        sys.exit(1)
