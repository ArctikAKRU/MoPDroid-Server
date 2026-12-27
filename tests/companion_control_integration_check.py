#!/usr/bin/env python3
"""Host-side end-to-end check: native control server -> native backend adapter.

Runs the real C++ control server against the real C++ backend-helper adapter,
a real Linux MariaDB 11.8.10 instance initialized by companion_db, the native
runtime supervisor, and synthetic auth/world services over loopback. This is
host-side integration evidence only, not Android device execution.
"""
import argparse
import http.client
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

TESTS_DIR = Path(__file__).resolve().parent
REPO = TESTS_DIR.parent
sys.path.insert(0, str(TESTS_DIR))
import companion_backend_check as bk  # noqa: E402

rt = bk.rt
check = bk.check

CONTROL_SOURCE = REPO / "contrib/android/companion/companion_control.cpp"
DEFAULT_LINUX_BUILD = bk.DEFAULT_LINUX_BUILD
DEFAULT_ENGINE = bk.DEFAULT_ENGINE
DEFAULT_CLIENT = bk.DEFAULT_CLIENT

READINESS_IDS = (
    "database_reachable", "database_engine", "schema_current",
    "manifest_complete", "no_placeholder_tiles", "mmap_coverage",
    "loopback_only_ports", "auth_service", "world_service",
)


def wait_for(predicate, timeout, label):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        try:
            value = predicate()
        except Exception as exc:  # pragma: no cover - diagnostic path
            last = repr(exc)
            value = False
        if value:
            return value
        last = value
        time.sleep(0.2)
    raise rt.CheckFailure(f"TIMEOUT {label} last={last!r}")


def connect_ok(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.2):
            return True
    except OSError:
        return False


def make_request(port):
    def request(method, path, token=None, body=None, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
        hdrs = dict(headers or {})
        hdrs["X-LoA-Contract-Version"] = "1"
        if token is not None:
            hdrs["Authorization"] = "Bearer " + token
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            hdrs["Content-Type"] = "application/json"
        conn.request(method, path, body=data, headers=hdrs)
        resp = conn.getresponse()
        raw = resp.read()
        conn.close()
        try:
            obj = json.loads(raw.decode("utf-8")) if raw else {}
        except (UnicodeDecodeError, json.JSONDecodeError):
            obj = {"raw": raw.decode("utf-8", errors="replace")}
        return resp.status, {k.lower(): v for k, v in resp.getheaders()}, obj
    return request


def pair_cli(binary, control_dir, scope="control", label="integration"):
    cmd = [str(binary), "pair", "--control-dir", str(control_dir),
           "--scope", scope, "--label", label]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=10)
    check(proc.returncode == 0, f"PAIR_CLI_FAILED {proc.stderr!r}")
    codes = [line.split("=", 1)[1] for line in proc.stdout.splitlines()
             if line.startswith("PAIRING_CODE=")]
    check(len(codes) == 1, f"PAIR_CODE_MISSING {proc.stdout!r}")
    return codes[0]


def start_operation(req, token, key, path="/v1/start", body=None):
    st, _, obj = req("POST", path, token=token, body=body,
                     headers={"Idempotency-Key": key})
    check(st == 202 and obj.get("accepted") is True and obj.get("operation_id"),
          f"OPERATION_NOT_ACCEPTED path={path} key={key} status={st} obj={obj}")
    return obj


def wait_operation_done(req, token, timeout, label):
    def done():
        st, _, obj = req("GET", "/v1/status", token=token)
        if st != 200:
            return None
        op = obj.get("operation") or {}
        if op.get("status") in ("succeeded", "failed"):
            return obj
        return None
    return wait_for(done, timeout, label)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--report")
    args = parser.parse_args()
    init_module = rt.load_module(rt.INIT_CHECK, "companion_db_init_check")
    manifest_module = rt.load_module(bk.MANIFEST_TOOL, "game_data_manifest")
    with tempfile.TemporaryDirectory(prefix="companion-control-int-") as tmp:
        root = Path(tmp)
        control = root / "companion_control"
        backend = root / "companion_backend"
        runtime_bin = root / "companion_runtime"
        init_bin = root / "companion_db"
        bk.compile_source(CONTROL_SOURCE, control)
        bk.compile_source(bk.BACKEND_SOURCE, backend)
        bk.compile_source(bk.RUNTIME_SOURCE, runtime_bin)
        bk.compile_source(bk.INIT_SOURCE, init_bin)
        print("ASSERT_OK: NATIVE_CONTROL_AND_BACKEND_COMPILE", flush=True)

        runtime_fixture = init_module.make_runtime_fixture(
            root, DEFAULT_LINUX_BUILD)
        auth_port = rt.free_port()
        world_port = rt.free_port()
        control_port = rt.free_port()
        while len({auth_port, world_port, control_port}) != 3:
            auth_port = rt.free_port()
            world_port = rt.free_port()
            control_port = rt.free_port()
        stack = root / "stack"
        stack.mkdir()
        for name in ("run", "tmp", "log", "config", "dbdata"):
            path = stack / name
            path.mkdir()
            path.chmod(0o700)
        init_proc = rt.run_capture(
            init_module.init_args(init_bin, runtime_fixture, stack,
                                  engine=DEFAULT_ENGINE, client=DEFAULT_CLIENT)
            + ["--auth-port", str(auth_port), "--world-port", str(world_port)],
            timeout=150)
        check(init_proc.returncode == 0,
              f"INIT_FAILED out={init_proc.stdout[-300:]!r} "
              f"err={init_proc.stderr[-400:]!r}")

        game_data, manifest_path = bk.make_game_data(stack, manifest_module)
        bins = root / "bin"
        bins.mkdir()
        auth_bin = bins / "fake_auth.py"
        world_bin = bins / "fake_world.py"
        rt.write_fake_service(auth_bin, "auth")
        rt.write_fake_service(world_bin, "world")
        source = root / "source"
        playerbots = root / "playerbots"
        updates = {
            "auth": ["2026_01_01_00_auth.sql"],
            "characters": ["2026_01_01_00_characters.sql"],
            "world": ["2026_01_01_00_world.sql"],
            "playerbots": ["2026_01_01_00_playerbots.sql"],
        }
        for key, names in updates.items():
            base = playerbots if key == "playerbots" else source
            directory = base / "sql/updates" / key
            directory.mkdir(parents=True, exist_ok=True)
            for name in names:
                (directory / name).write_text("SELECT 1;\n", encoding="utf-8")
        config_path = root / "backend.conf"
        config_values = {
            "runtime": runtime_bin,
            "config_dir": stack / "config",
            "db_data_dir": stack / "dbdata",
            "run_dir": stack / "run",
            "log_dir": stack / "log",
            "game_data_dir": game_data,
            "game_manifest": manifest_path,
            "socket": stack / "run/db.sock",
            "mariadbd": DEFAULT_ENGINE,
            "authserver": auth_bin,
            "worldserver": world_bin,
            "mariadb_cli": DEFAULT_CLIENT,
            "source_dir": source,
            "playerbots_dir": playerbots,
            "auth_port": auth_port,
            "world_port": world_port,
            "startup_timeout": 10,
            "shutdown_timeout": 5,
            "restart_attempts": 0,
            "restart_backoff": 1,
            "idle_timeout": 0,
            "battery_stop_percent": 0,
            "battery_start_min_percent": 0,
            "on_power_save": "ignore",
            "power_debounce": 30,
            "power_state_max_age": 120,
        }
        bk.write_backend_config(config_path, config_values)
        creds = bk.parse_creds(stack / "config/db-credentials")
        root_cnf = root / "root.cnf"
        bk.write_global_cnf(root_cnf, stack / "run/db.sock", "root",
                            creds["DB_ROOT_PASSWORD"])

        control_dir = root / "control"
        code = pair_cli(control, control_dir, "control")
        server_log = root / "control-server.log"
        env = os.environ.copy()
        env["COMPANION_BACKEND_CONFIG"] = str(config_path)
        server_proc = None
        try:
            with open(server_log, "wb") as log_handle:
                server_proc = subprocess.Popen(
                    [str(control), "serve", "--control-dir", str(control_dir),
                     "--backend-helper", str(backend), "--host", "127.0.0.1",
                     "--port", str(control_port),
                     "--readiness-cache-seconds", "0",
                     "--shutdown-timeout", "5"],
                    stdout=log_handle, stderr=subprocess.STDOUT,
                    stdin=subprocess.DEVNULL, env=env)
            wait_for(lambda: (control_dir / "endpoint.json").exists(), 5,
                     "control endpoint")
            endpoint = json.loads((control_dir / "endpoint.json").read_text())
            check(endpoint.get("host") == "127.0.0.1" and
                  endpoint.get("port") == control_port and
                  endpoint.get("contract_version") == 1,
                  f"ENDPOINT_INVALID {endpoint}")
            wait_for(lambda: connect_ok(control_port), 5, "control listener")
            req = make_request(control_port)

            st, _, obj = req("GET", "/v1/status")
            check(st == 401 and obj.get("error", {}).get("code") == "UNAUTHORIZED",
                  f"UNAUTHENTICATED_STATUS {st} {obj}")
            st, _, obj = req("POST", "/v1/pair",
                             body={"code": code, "client_label": "integration"})
            check(st == 200 and obj.get("contract_version") == 1,
                  f"PAIR_FAILED {st} {obj}")
            token = obj["token"]
            print("ASSERT_OK: CONTROL_START_AND_PAIRING", flush=True)

            st, _, status = req("GET", "/v1/status", token=token)
            check(st == 200 and status.get("state") == "stopped" and
                  status.get("database", {}).get("state") == "stopped",
                  f"STOPPED_STATUS {st} {status}")
            raw_services = status.get("services", [])
            services = {s["name"]: s for s in raw_services}
            check(bk.exact_services(raw_services) and
                  all(not s["ready"] for s in services.values()),
                  f"STOPPED_SERVICES {status}")
            check(status.get("shutdown_timeout_seconds") == 5,
                  f"STOPPED_TIMEOUT_FIELD {status}")
            print("ASSERT_OK: CONTROL_STATUS_STOPPED_FROM_REAL_BACKEND", flush=True)

            st, _, readiness = req("GET", "/v1/readiness", token=token)
            items = bk.item_map(readiness)
            check(st == 200 and readiness.get("schema") == "loa-readiness/v1" and
                  readiness.get("ready") is False,
                  f"STOPPED_READINESS {st} {readiness}")
            for item_id in READINESS_IDS:
                check(item_id in items, f"MISSING_READINESS_ITEM {item_id}")
            check(items["database_reachable"]["status"] == "fail",
                  f"STOPPED_DB_REACHABLE {items['database_reachable']}")
            check(items["manifest_complete"]["status"] == "pass" and
                  items["no_placeholder_tiles"]["status"] == "pass" and
                  items["mmap_coverage"]["status"] == "pass" and
                  items["loopback_only_ports"]["status"] == "pass",
                  f"STOPPED_LOCAL_ITEMS {items}")
            check(items["auth_service"]["status"] == "fail" and
                  items["world_service"]["status"] == "fail",
                  f"STOPPED_SERVICE_ITEMS {items}")
            check(readiness.get("counts", {}).get("fail", 0) >= 3,
                  f"STOPPED_COUNTS {readiness.get('counts')}")
            print("ASSERT_OK: STOPPED_READINESS_ITEMS", flush=True)

            op = start_operation(req, token, "int-start-1")
            check(op.get("state") in ("starting", "stopped"),
                  f"START_STATE {op}")
            status = wait_operation_done(req, token, 120, "start operation")
            check(status["operation"]["status"] == "succeeded",
                  f"START_OPERATION_FAILED {status}")
            check(status.get("state") == "running" and
                  status.get("database", {}).get("state") == "running",
                  f"RUNNING_STATUS {status}")
            raw_services = status.get("services", [])
            services = {s["name"]: s for s in raw_services}
            check(bk.exact_services(raw_services) and
                  all(s["state"] == "running" and s["ready"]
                      for s in services.values()),
                  f"RUNNING_SERVICES {status}")
            state = rt.parse_kv(stack / "run/runtime.state")
            supervisor = state.get("supervisor_pid", "")
            check(supervisor.isdigit(), f"RUNTIME_SUPERVISOR_MISSING {state}")
            check(state.get("state") == "running", f"RUNTIME_STATE {state}")
            runtime_log = stack / "log/companion_runtime.out"
            check(runtime_log.is_file() and not runtime_log.is_symlink() and
                  (runtime_log.stat().st_mode & 0o777) == 0o600,
                  "RUNTIME_LOG_INVALID")
            print("ASSERT_OK: CONTROL_STARTED_REAL_RUNTIME_AND_MARIADB", flush=True)

            bk.setup_update_tables(root_cnf, updates)
            st, _, readiness = req("GET", "/v1/readiness", token=token)
            items = bk.item_map(readiness)
            check(st == 200 and readiness.get("ready") is True and
                  readiness.get("counts", {}).get("fail") == 0,
                  f"RUNNING_READINESS {st} {readiness}")
            for item_id in READINESS_IDS:
                check(items.get(item_id, {}).get("status") == "pass",
                      f"RUNNING_ITEM {item_id} {items.get(item_id)}")
            check(items["database_engine"]["code"] == "SUPPORTED_ENGINE",
                  f"ENGINE_ITEM {items['database_engine']}")
            detail = items["loopback_only_ports"].get("detail", "")
            check("auth=listening" in detail and "world=listening" in detail,
                  f"LOOPBACK_DETAIL {detail!r}")
            print("ASSERT_OK: RUNNING_READINESS_ALL_ITEMS_PASS", flush=True)

            st, _, obj = req("POST", "/v1/start", token=token,
                             headers={"Idempotency-Key": "int-start-again"})
            check(st == 200 and obj.get("accepted") is False and
                  obj.get("state") == "running", f"START_ALREADY {st} {obj}")
            check(rt.parse_kv(stack / "run/runtime.state").get(
                "supervisor_pid") == supervisor,
                "START_ALREADY_RESTARTED_SUPERVISOR")
            op = start_operation(req, token, "int-start-1")
            status = req("GET", "/v1/status", token=token)[2]
            check(status.get("operation", {}).get("id") == op["operation_id"],
                  f"START_REPLAY {status}")
            print("ASSERT_OK: START_ALREADY_AND_REPLAY", flush=True)

            pending = source / "sql/updates/auth/2026_02_01_00_pending.sql"
            pending.write_text("SELECT 1;\n", encoding="utf-8")
            st, _, readiness = req("GET", "/v1/readiness", token=token)
            items = bk.item_map(readiness)
            check(st == 200 and readiness.get("ready") is False and
                  items["schema_current"]["status"] == "fail" and
                  items["schema_current"]["code"] == "PENDING_UPDATES",
                  f"PENDING_UPDATE {st} {items.get('schema_current')}")
            pending.unlink()
            st, _, readiness = req("GET", "/v1/readiness", token=token)
            check(st == 200 and readiness.get("ready") is True,
                  f"PENDING_CLEARED {readiness}")
            print("ASSERT_OK: PENDING_UPDATE_FAIL_CLOSED_AND_RECOVERS", flush=True)

            start_operation(req, token, "int-stop-1", "/v1/stop",
                            body={"timeout_seconds": 10})
            status = wait_operation_done(req, token, 60, "stop operation")
            check(status["operation"]["status"] == "succeeded" and
                  status.get("state") == "stopped" and
                  status.get("database", {}).get("state") == "stopped",
                  f"STOP_RESULT {status}")
            raw_services = status.get("services", [])
            services = {s["name"]: s for s in raw_services}
            check(bk.exact_services(raw_services) and
                  all(not s["ready"] for s in services.values()),
                  f"STOP_SERVICES {status}")
            state = rt.parse_kv(stack / "run/runtime.state")
            check(state.get("state") == "stopped", f"STOP_RUNTIME_STATE {state}")
            st, _, readiness = req("GET", "/v1/readiness", token=token)
            items = bk.item_map(readiness)
            check(st == 200 and readiness.get("ready") is False and
                  items["auth_service"]["status"] == "fail" and
                  items["database_reachable"]["status"] == "fail",
                  f"POST_STOP_READINESS {readiness}")
            print("ASSERT_OK: CONTROL_STOP_ORDERED_AND_READINESS_FAILS", flush=True)

            blocker = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            blocker.bind(("127.0.0.1", auth_port))
            blocker.listen(1)
            try:
                start_operation(req, token, "int-start-conflict")
                status = wait_operation_done(req, token, 90, "conflict start")
                op_summary = status.get("operation", {})
                check(op_summary.get("status") == "failed" and
                      op_summary.get("error", {}).get("code") ==
                      "AUTH_PORT_IN_USE",
                      f"CONFLICT_ERROR_PROPAGATION {op_summary}")
            finally:
                blocker.close()
            start_operation(req, token, "int-start-recover")
            status = wait_operation_done(req, token, 120, "recovery start")
            check(status["operation"]["status"] == "succeeded" and
                  status.get("state") == "running",
                  f"RECOVERY_START {status}")
            state = rt.parse_kv(stack / "run/runtime.state")
            supervisor = state.get("supervisor_pid", "")
            check(supervisor.isdigit() and rt.pid_alive(
                      int(supervisor), state.get("supervisor_start", "")),
                  f"RECOVERY_SUPERVISOR {state}")
            old_pid = server_proc.pid
            server_proc.kill()
            server_proc.wait(timeout=5)
            state = rt.parse_kv(stack / "run/runtime.state")
            check(state.get("state") == "running" and
                  state.get("supervisor_pid") == supervisor and
                  rt.pid_alive(int(supervisor),
                               state.get("supervisor_start", "")),
                  f"RUNTIME_SURVIVED_CONTROL_KILL {state}")
            with open(server_log, "ab") as log_handle:
                server_proc = subprocess.Popen(
                    [str(control), "serve", "--control-dir", str(control_dir),
                     "--backend-helper", str(backend), "--host", "127.0.0.1",
                     "--port", str(control_port),
                     "--readiness-cache-seconds", "0",
                     "--shutdown-timeout", "5"],
                    stdout=log_handle, stderr=subprocess.STDOUT,
                    stdin=subprocess.DEVNULL, env=env)
            wait_for(lambda: (lambda endpoint: endpoint
                              if endpoint.get("pid") != old_pid and
                              endpoint.get("port") == control_port else None)(
                                 json.loads((control_dir / "endpoint.json").read_text())),
                     5, "restarted control endpoint")
            wait_for(lambda: connect_ok(control_port), 5,
                     "restarted control listener")
            req = make_request(control_port)
            st, _, status = req("GET", "/v1/status", token=token)
            raw_services = status.get("services", [])
            services = {s["name"]: s for s in raw_services}
            check(st == 200 and status.get("state") == "running" and
                  status.get("database", {}).get("state") == "running" and
                  bk.exact_services(raw_services) and
                  all(s["state"] == "running" and s["ready"]
                      for s in services.values()),
                  f"RECONNECT_STATUS {st} {status}")
            st, _, readiness = req("GET", "/v1/readiness", token=token)
            check(st == 200 and readiness.get("ready") is True,
                  f"RECONNECT_READINESS {st} {readiness}")
            state = rt.parse_kv(stack / "run/runtime.state")
            check(state.get("supervisor_pid") == supervisor,
                  f"RECONNECT_RESTARTED_SUPERVISOR {state}")
            print("ASSERT_OK: CONTROL_KILL_RUNTIME_SURVIVES_AND_RECONNECTS",
                  flush=True)
            start_operation(req, token, "int-stop-2", "/v1/stop",
                            body={"timeout_seconds": 10})
            status = wait_operation_done(req, token, 60, "final stop")
            check(status["operation"]["status"] == "succeeded" and
                  status.get("state") == "stopped",
                  f"FINAL_STOP {status}")
            print("ASSERT_OK: ERROR_CODE_PROPAGATION_AND_RECOVERY", flush=True)

            control_log = (control_dir / "control.log").read_text()
            check(token not in control_log and code not in control_log,
                  "SECRET_LEAKED_CONTROL_LOG")
            check((control_dir / "clients.json").stat().st_mode & 0o777 == 0o600,
                  "CLIENTS_FILE_MODE")
        finally:
            if server_proc is not None:
                server_proc.terminate()
                try:
                    server_proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    server_proc.kill()
                    server_proc.wait(timeout=5)
            try:
                bk.helper_run(backend, config_path, ["stop", "default"],
                              timeout=60)
            except Exception:
                pass
    line = ("COMPANION_CONTROL_INTEGRATION_CHECK_PASS host_only=yes "
            "control=native backend=native mariadb=11.8.10 "
            "services=fake_auth_world cross_build_only=no")
    print(line, flush=True)
    if args.report:
        Path(args.report).write_text(line + "\n", encoding="utf-8")


if __name__ == "__main__":
    try:
        main()
    except rt.CheckFailure as exc:
        print(f"COMPANION_CONTROL_INTEGRATION_CHECK_FAIL {exc}", flush=True)
        sys.exit(1)
    except Exception as exc:
        print(f"COMPANION_CONTROL_INTEGRATION_CHECK_ERROR "
              f"{type(exc).__name__}: {exc}", flush=True)
        sys.exit(1)
