#!/usr/bin/env python3
"""Ordered lifecycle manager for database, auth and world services.

Configuration is owner-controlled local JSON; the management API never accepts
commands or SQL. Start order is database then configured services; stop order
is reverse service order then database. PIDs are verified against recorded
process start times to avoid signaling reused PIDs. An exclusive flock guards
all mutating operations and is released by the kernel after a crash.
"""

import argparse
import errno
import fcntl
import ipaddress
import json
import os
import re
import signal
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

SCHEMA = "loa-stack-config/v1"
STATE_SCHEMA = "loa-stack-state/v1"
TOOLS_DIR = Path(__file__).resolve().parent
DEFAULT_DB_SCRIPT = TOOLS_DIR / "db-ensure-running.sh"
SERVICE_NAME_RE = re.compile(r"^[a-z][a-z0-9_]{0,31}$")
DB_MARKERS = ("DB_STARTED", "DB_ALREADY_RUNNING", "DB_RESTARTED")
DB_STOP_MARKERS = ("DB_STOPPED", "DB_NOT_RUNNING")


class StackError(Exception):
    def __init__(self, code, message=None):
        super().__init__(code)
        self.code = code
        self.message = message or code


def _fsync_dir(path):
    fd = None
    try:
        fd = os.open(path, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0)
                     | getattr(os, "O_NOFOLLOW", 0))
        os.fsync(fd)
    except OSError as exc:
        if exc.errno not in (errno.EINVAL, errno.ENOTSUP, errno.EOPNOTSUPP):
            raise
    finally:
        if fd is not None:
            os.close(fd)


def _atomic_write_json(path, obj):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".tmp-", dir=str(path.parent))
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(json.dumps(obj, indent=2, sort_keys=True) + "\n")
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp, path)
        _fsync_dir(path.parent)
    except BaseException:
        try:
            os.unlink(tmp)
        except FileNotFoundError:
            pass
        raise


def _read_json(path, default=None):
    try:
        with open(path, "r", encoding="utf-8") as handle:
            return json.load(handle)
    except FileNotFoundError:
        return default
    except (OSError, json.JSONDecodeError) as exc:
        raise StackError("STATE_CORRUPT", f"cannot read state: {type(exc).__name__}") from exc


def _is_loopback(host):
    try:
        return ipaddress.ip_address(str(host)).is_loopback
    except ValueError:
        return False


def validate_config(config):
    if not isinstance(config, dict):
        raise StackError("CONFIG_INVALID", "configuration must be an object")
    if config.get("schema") not in (None, SCHEMA):
        raise StackError("CONFIG_INVALID", "unsupported configuration schema")
    if not isinstance(config.get("state_dir"), str) or not config["state_dir"]:
        raise StackError("CONFIG_INVALID", "state_dir missing")
    for field, minimum in (("shutdown_timeout_seconds", 1),
                           ("startup_timeout_seconds", 1),
                           ("idle_timeout_seconds", 0)):
        if field in config:
            value = config[field]
            if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
                raise StackError("CONFIG_INVALID", f"{field} invalid")
    db = config.get("database")
    if not isinstance(db, dict):
        raise StackError("CONFIG_INVALID", "database block required")
    if not isinstance(db.get("state_dir"), str) or not db["state_dir"]:
        raise StackError("CONFIG_INVALID", "database.state_dir missing")
    for field in ("port", "timeout", "stop_timeout"):
        value = db.get(field)
        if isinstance(value, bool) or not isinstance(value, int) or value < 1:
            raise StackError("CONFIG_INVALID", f"database.{field} invalid")
    if db["port"] > 65535:
        raise StackError("CONFIG_INVALID", "database.port invalid")
    for field, minimum, maximum in (
            ("max_connections", 1, 512),
            ("innodb_buffer_pool_mb", 16, 2048),
            ("key_buffer_mb", 1, 512)):
        if field in db:
            value = db[field]
            if (isinstance(value, bool) or not isinstance(value, int)
                    or value < minimum or value > maximum):
                raise StackError("CONFIG_INVALID", f"database.{field} invalid")
    if "performance_schema" in db and not isinstance(db["performance_schema"], bool):
        raise StackError("CONFIG_INVALID", "database.performance_schema invalid")
    script = db.get("script") or str(DEFAULT_DB_SCRIPT)
    if not isinstance(script, str) or not script:
        raise StackError("CONFIG_INVALID", "database.script invalid")
    for field in ("server", "client", "init_db"):
        if field in db and (not isinstance(db[field], str) or not db[field]):
            raise StackError("CONFIG_INVALID", f"database.{field} invalid")
    services = config.get("services", [])
    if not isinstance(services, list):
        raise StackError("CONFIG_INVALID", "services must be a list")
    seen = set()
    for service in services:
        if not isinstance(service, dict):
            raise StackError("CONFIG_INVALID", "service entry must be an object")
        name = service.get("name")
        if not isinstance(name, str) or not SERVICE_NAME_RE.fullmatch(name):
            raise StackError("CONFIG_INVALID", "service name invalid")
        if name in seen:
            raise StackError("CONFIG_INVALID", "duplicate service name")
        seen.add(name)
        if not isinstance(service.get("binary"), str) or not service["binary"]:
            raise StackError("CONFIG_INVALID", f"{name} binary missing")
        args = service.get("args", [])
        if not isinstance(args, list) or not all(isinstance(a, str) for a in args):
            raise StackError("CONFIG_INVALID", f"{name} args invalid")
        if "cwd" in service and not isinstance(service["cwd"], str):
            raise StackError("CONFIG_INVALID", f"{name} cwd invalid")
        if "pid_file" in service and not isinstance(service["pid_file"], str):
            raise StackError("CONFIG_INVALID", f"{name} pid_file invalid")
        if "log_file" in service and not isinstance(service["log_file"], str):
            raise StackError("CONFIG_INVALID", f"{name} log_file invalid")
        for field in ("startup_timeout_seconds", "stop_timeout_seconds"):
            if field in service:
                value = service[field]
                if isinstance(value, bool) or not isinstance(value, int) or value < 1:
                    raise StackError("CONFIG_INVALID", f"{name} {field} invalid")
        ready = service.get("ready", {})
        if not isinstance(ready, dict):
            raise StackError("CONFIG_INVALID", f"{name} ready block invalid")
        if "tcp_port" in ready:
            port = ready["tcp_port"]
            if isinstance(port, bool) or not isinstance(port, int) or not 1 <= port <= 65535:
                raise StackError("CONFIG_INVALID", f"{name} ready.tcp_port invalid")
            host = ready.get("tcp_host", "127.0.0.1")
            if not _is_loopback(host):
                raise StackError("CONFIG_INVALID", f"{name} ready.tcp_host must be loopback")
        if "log_file" in ready and not isinstance(ready["log_file"], str):
            raise StackError("CONFIG_INVALID", f"{name} ready.log_file invalid")
        if "log_contains" in ready and not isinstance(ready["log_contains"], str):
            raise StackError("CONFIG_INVALID", f"{name} ready.log_contains invalid")
    return config


def load_config(path):
    try:
        with open(path, "r", encoding="utf-8") as handle:
            config = json.load(handle)
    except (OSError, json.JSONDecodeError) as exc:
        raise StackError("CONFIG_READ_FAILED", type(exc).__name__) from exc
    return validate_config(config)


def _proc_start_ticks(pid):
    try:
        with open(f"/proc/{pid}/stat", "r", encoding="utf-8", errors="replace") as handle:
            data = handle.read()
    except OSError:
        return None
    end = data.rfind(")")
    if end < 0:
        return None
    fields = data[end + 1:].split()
    if len(fields) <= 19:
        return None
    return fields[19]


def _pid_alive(pid, start_ticks=None):
    if not isinstance(pid, int) or pid <= 0:
        return False
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return False
    try:
        with open(f"/proc/{pid}/stat", "r", encoding="utf-8", errors="replace") as handle:
            data = handle.read()
        end = data.rfind(")")
        if end >= 0:
            fields = data[end + 1:].split()
            if fields and fields[0] == "Z":
                return False
    except OSError:
        pass
    if start_ticks is not None:
        current = _proc_start_ticks(pid)
        if current is None:
            return False
        if str(current) != str(start_ticks):
            return False
    return True


def _reap_child(pid):
    if not isinstance(pid, int) or pid <= 0:
        return
    deadline = time.monotonic() + 1.0
    while time.monotonic() < deadline:
        try:
            reaped, _ = os.waitpid(pid, os.WNOHANG)
        except ChildProcessError:
            return
        except OSError:
            return
        if reaped == pid:
            return
        time.sleep(0.01)


def _tcp_ready(host, port, timeout=0.25):
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def _port_closed(host, port, timeout=2.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if not _tcp_ready(host, port, 0.15):
            return True
        time.sleep(0.05)
    return not _tcp_ready(host, port, 0.15)


def _state_path(config):
    return Path(config["state_dir"]) / "stack-state.json"


def _log_path(config, name):
    logs = Path(config["state_dir"]) / "logs"
    logs.mkdir(parents=True, exist_ok=True)
    return logs / f"{name}.log"


def _append_log(path, text):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "a", encoding="utf-8") as handle:
        handle.write(text)
        if not text.endswith("\n"):
            handle.write("\n")


def _new_state(config):
    return {
        "schema": STATE_SCHEMA,
        "state": "stopped",
        "updated_at": int(time.time()),
        "operation": None,
        "last_error": None,
        "database": {"state": "stopped", "port": config["database"]["port"]},
        "services": [],
    }


def _load_state(config):
    state = _read_json(_state_path(config), None)
    if state is None:
        return _new_state(config)
    if state.get("schema") != STATE_SCHEMA:
        raise StackError("STATE_CORRUPT", "unsupported state schema")
    base = _new_state(config)
    base.update(state)
    return base


def _save_state(config, state):
    state["updated_at"] = int(time.time())
    _atomic_write_json(_state_path(config), state)


class _Lock:
    def __init__(self, config):
        self.path = Path(config["state_dir"]) / ".stack.lock"
        self.fd = None

    def __enter__(self):
        Path(self.path.parent).mkdir(parents=True, exist_ok=True)
        try:
            self.fd = os.open(self.path, os.O_RDWR | os.O_CREAT, 0o600)
        except OSError as exc:
            raise StackError("LOCK_FAILED", type(exc).__name__) from exc
        try:
            fcntl.flock(self.fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            os.close(self.fd)
            self.fd = None
            if exc.errno in (errno.EACCES, errno.EAGAIN):
                raise StackError("STACK_LOCKED", "another lifecycle operation is active") from exc
            raise StackError("LOCK_FAILED", type(exc).__name__) from exc
        return self

    def __exit__(self, exc_type, exc, tb):
        if self.fd is not None:
            try:
                fcntl.flock(self.fd, fcntl.LOCK_UN)
            finally:
                os.close(self.fd)
                self.fd = None
        return False


def _run_db_script(config, stop=False, timeout_extra=10):
    db = config["database"]
    script = db.get("script") or str(DEFAULT_DB_SCRIPT)
    cmd = ["bash", script, "--state-dir", db["state_dir"],
           "--port", str(db["port"]), "--timeout", str(db["timeout"])]
    if stop:
        cmd += ["--stop", "--stop-timeout", str(db["stop_timeout"])]
    else:
        cmd += ["--stop-timeout", str(db["stop_timeout"])]
    for field, flag in (("server", "--server"), ("client", "--client"),
                        ("init_db", "--init-db")):
        if db.get(field):
            cmd += [flag, db[field]]
    for field, flag in (("max_connections", "--max-connections"),
                        ("innodb_buffer_pool_mb", "--innodb-buffer-pool-mb"),
                        ("key_buffer_mb", "--key-buffer-mb")):
        if field in db:
            cmd += [flag, str(db[field])]
    if "performance_schema" in db:
        cmd += ["--performance-schema", "on" if db["performance_schema"] else "off"]
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True,
                              timeout=db["timeout"] + timeout_extra)
    except (OSError, subprocess.TimeoutExpired) as exc:
        _append_log(_log_path(config, "database"),
                    f"DB_SCRIPT_EXCEPTION {type(exc).__name__}")
        return None, f"DB_SCRIPT_{type(exc).__name__.upper()}"
    output = (proc.stdout or "") + (proc.stderr or "")
    _append_log(_log_path(config, "database"), output)
    markers = DB_STOP_MARKERS if stop else DB_MARKERS
    if proc.returncode != 0 or not any(line.strip() in markers for line in output.splitlines()):
        return proc.returncode, "DATABASE_STOP_FAILED" if stop else "DATABASE_START_FAILED"
    return proc.returncode, None


def _service_entry_state(service):
    return {
        "name": service["name"],
        "state": "stopped",
        "pid": None,
        "start_ticks": None,
        "ready": False,
        "log_offset": 0,
        "tcp_host": (service.get("ready") or {}).get("tcp_host"),
        "tcp_port": (service.get("ready") or {}).get("tcp_port"),
    }


def _service_ready(service, entry, log_path):
    ready = service.get("ready") or {}
    if ready.get("tcp_port"):
        host = ready.get("tcp_host", "127.0.0.1")
        if not _tcp_ready(host, ready["tcp_port"]):
            return False
    if ready.get("log_contains"):
        path = Path(ready.get("log_file") or log_path)
        offset = entry.get("log_offset", 0)
        if not isinstance(offset, int) or isinstance(offset, bool) or offset < 0:
            offset = 0
        try:
            with path.open("rb") as handle:
                size = os.fstat(handle.fileno()).st_size
                if size < offset:
                    offset = 0
                handle.seek(offset)
                text = handle.read().decode("utf-8", errors="replace")
        except OSError:
            return False
        if ready["log_contains"] not in text:
            return False
    if service.get("pid_file"):
        try:
            recorded = int(Path(service["pid_file"]).read_text(encoding="utf-8").strip())
        except (OSError, ValueError):
            return False
        if recorded != entry["pid"]:
            return False
    return True


def _stop_service(config, service, entry, timeout):
    pid = entry.get("pid")
    if not _pid_alive(pid, entry.get("start_ticks")):
        return True
    try:
        os.killpg(pid, signal.SIGTERM)
    except (ProcessLookupError, PermissionError):
        try:
            os.kill(pid, signal.SIGTERM)
        except (ProcessLookupError, PermissionError):
            return not _pid_alive(pid, entry.get("start_ticks"))
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if not _pid_alive(pid, entry.get("start_ticks")):
            break
        time.sleep(0.1)
    if _pid_alive(pid, entry.get("start_ticks")):
        _append_log(_log_path(config, service["name"]),
                    f"SERVICE_STOP_ESCALATE_SIGKILL name={service['name']} pid={pid}")
        try:
            os.killpg(pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            try:
                os.kill(pid, signal.SIGKILL)
            except (ProcessLookupError, PermissionError):
                pass
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline and _pid_alive(pid, entry.get("start_ticks")):
            time.sleep(0.1)
    gone = not _pid_alive(pid, entry.get("start_ticks"))
    if gone:
        _reap_child(pid)
    if service.get("pid_file"):
        try:
            recorded = int(Path(service["pid_file"]).read_text(encoding="utf-8").strip())
            if recorded == pid:
                Path(service["pid_file"]).unlink()
        except (OSError, ValueError):
            pass
    return gone


def _stop_all(config, state, timeout_override=None):
    errors = []
    entries = {e["name"]: e for e in state.get("services", [])}
    for service in reversed(config.get("services", [])):
        name = service["name"]
        entry = entries.get(name) or _service_entry_state(service)
        was_started = entry.get("pid") is not None or entry.get("state") in (
            "starting", "running")
        timeout = (timeout_override or service.get("stop_timeout_seconds")
                   or config.get("shutdown_timeout_seconds", 15))
        if not _stop_service(config, service, entry, timeout):
            errors.append(f"SERVICE_STOP_FAILED_{name}")
        entry["state"] = "stopped"
        entry["pid"] = None
        entry["start_ticks"] = None
        entry["ready"] = False
        if was_started and service.get("ready", {}).get("tcp_port"):
            host = service["ready"].get("tcp_host", "127.0.0.1")
            if not _port_closed(host, service["ready"]["tcp_port"], timeout=2.0):
                errors.append(f"PORT_STILL_OPEN_{name}")
        entries[name] = entry
        state["services"] = [entries[s["name"]] for s in config.get("services", [])
                             if s["name"] in entries]
    db_timeout = config["database"].get("stop_timeout", 10)
    _, db_err = _run_db_script(
        config, stop=True,
        timeout_extra=max(5, timeout_override or db_timeout))
    if db_err:
        errors.append(db_err)
    state["database"]["state"] = "stopped" if not db_err else "degraded"
    return errors


def start_stack(config, timeout_override=None):
    validate_config(config)
    with _Lock(config):
        state = _load_state(config)
        entries = {e["name"]: e for e in state.get("services", [])}
        alive = []
        for service in config.get("services", []):
            entry = entries.get(service["name"])
            if entry and _pid_alive(entry.get("pid"), entry.get("start_ticks")):
                alive.append(service["name"])
        if state.get("state") == "running" and not alive and not config.get("services"):
            rc, db_err = _run_db_script(config, stop=False)
            if not db_err:
                state["database"]["state"] = "running"
                _save_state(config, state)
                return state
        if state.get("state") == "running" and alive and len(alive) == len(config.get("services", [])):
            all_ready = all(
                _service_ready(s, entries[s["name"]], _log_path(config, s["name"]))
                for s in config.get("services", []))
            rc, db_err = _run_db_script(config, stop=False)
            if all_ready and not db_err:
                state["state"] = "running"
                state["database"]["state"] = "running"
                state["last_error"] = None
                state["operation"] = "start"
                _save_state(config, state)
                return state
        if alive:
            errors = _stop_all(config, state, timeout_override)
            if errors:
                state["state"] = "degraded"
                state["last_error"] = {"code": errors[0], "message": "recovery stop failed"}
                _save_state(config, state)
                raise StackError(errors[0])
        state = _new_state(config)
        entries = {}
        state["state"] = "starting"
        state["operation"] = "start"
        state["last_error"] = None
        _save_state(config, state)
        try:
            _, db_err = _run_db_script(config, stop=False)
            if db_err:
                raise StackError(db_err)
            state["database"]["state"] = "running"
            _save_state(config, state)
            started = []
            for service in config.get("services", []):
                name = service["name"]
                entry = _service_entry_state(service)
                log_path = _log_path(config, name)
                binary = service["binary"]
                if not (Path(binary).is_file() and os.access(binary, os.X_OK)):
                    raise StackError("SERVICE_BINARY_MISSING", f"{name} binary unavailable")
                ready_cfg = service.get("ready") or {}
                if ready_cfg.get("tcp_port"):
                    ready_host = ready_cfg.get("tcp_host", "127.0.0.1")
                    if _tcp_ready(ready_host, ready_cfg["tcp_port"], 0.2):
                        raise StackError("SERVICE_PORT_IN_USE", f"{name} port already in use")
                try:
                    log_offset = os.lstat(log_path).st_size
                except OSError:
                    log_offset = 0
                entry["log_offset"] = log_offset
                log_handle = open(log_path, "ab", buffering=0)
                try:
                    proc = subprocess.Popen(
                        [binary] + list(service.get("args", [])),
                        cwd=service.get("cwd") or None,
                        stdin=subprocess.DEVNULL, stdout=log_handle,
                        stderr=subprocess.STDOUT, start_new_session=True,
                        close_fds=True,
                    )
                except OSError as exc:
                    log_handle.close()
                    raise StackError("SERVICE_START_FAILED", f"{name} spawn failed") from exc
                entry["state"] = "starting"
                entry["pid"] = proc.pid
                entry["start_ticks"] = _proc_start_ticks(proc.pid)
                entries[name] = entry
                state["services"] = [entries[s["name"]] for s in config.get("services", [])
                                     if s["name"] in entries]
                _save_state(config, state)
                started.append((service, entry, proc, log_handle))
                timeout = service.get("startup_timeout_seconds") or config.get(
                    "startup_timeout_seconds", 60)
                deadline = time.monotonic() + timeout
                ready = False
                while time.monotonic() < deadline:
                    rc = proc.poll()
                    if rc is not None:
                        raise StackError("SERVICE_EXITED", f"{name} exited before ready")
                    if _service_ready(service, entry, log_path):
                        ready = True
                        break
                    time.sleep(0.1)
                if not ready:
                    raise StackError("SERVICE_READY_TIMEOUT", f"{name} readiness timeout")
                entry["state"] = "running"
                entry["ready"] = True
                _save_state(config, state)
                log_handle.close()
                started[-1] = (service, entry, proc, None)
            state["state"] = "running"
            state["last_error"] = None
            _save_state(config, state)
            return state
        except StackError as exc:
            for _, _, _, handle in started:
                if handle is not None:
                    handle.close()
            errors = _stop_all(config, state, timeout_override)
            state["state"] = "degraded"
            state["last_error"] = {
                "code": exc.code,
                "message": exc.message,
                "also": errors[:3] if errors else None,
            }
            if state["last_error"]["also"] is None:
                state["last_error"].pop("also", None)
            _save_state(config, state)
            if errors:
                raise StackError(errors[0])
            raise


def stop_stack(config, timeout_override=None):
    validate_config(config)
    if timeout_override is not None:
        if isinstance(timeout_override, bool) or not isinstance(timeout_override, int) \
                or not 1 <= timeout_override <= 120:
            raise StackError("INVALID_TIMEOUT", "timeout_seconds out of range")
    with _Lock(config):
        state = _load_state(config)
        if state.get("state") == "stopped" and not any(
                _pid_alive(e.get("pid"), e.get("start_ticks"))
                for e in state.get("services", [])):
            _, db_err = _run_db_script(config, stop=True)
            state["database"]["state"] = "stopped"
            state["operation"] = "stop"
            if db_err:
                state["state"] = "degraded"
                state["last_error"] = {"code": db_err, "message": "database stop failed"}
                _save_state(config, state)
                raise StackError(db_err)
            state["state"] = "stopped"
            state["services"] = []
            _save_state(config, state)
            return state
        state["state"] = "stopping"
        state["operation"] = "stop"
        _save_state(config, state)
        errors = _stop_all(config, state, timeout_override)
        state["services"] = []
        if errors:
            state["state"] = "degraded"
            state["last_error"] = {"code": errors[0], "message": "stop failed"}
            _save_state(config, state)
            raise StackError(errors[0])
        state["state"] = "stopped"
        state["last_error"] = None
        _save_state(config, state)
        return state


def status_stack(config):
    validate_config(config)
    state = _load_state(config)
    effective = state.get("state", "stopped")
    entries = {e["name"]: e for e in state.get("services", [])}
    services = []
    any_dead = False
    for service in config.get("services", []):
        name = service["name"]
        entry = entries.get(name) or _service_entry_state(service)
        live = _pid_alive(entry.get("pid"), entry.get("start_ticks"))
        current = dict(entry)
        if not live:
            current["state"] = "stopped"
            current["ready"] = False
            current["pid"] = None
            current["start_ticks"] = None
            if effective == "running":
                any_dead = True
        else:
            current["state"] = entry.get("state") if entry.get("state") in (
                "starting", "running") else "running"
        services.append(current)
    if effective == "running" and any_dead:
        effective = "degraded"
    return {
        "state": effective,
        "operation": state.get("operation"),
        "last_error": state.get("last_error"),
        "database": dict(state.get("database", {"state": "stopped",
                                                "port": config["database"]["port"]})),
        "services": services,
        "updated_at": state.get("updated_at"),
    }


def service_alive(status, name):
    for entry in status.get("services", []):
        if entry.get("name") == name:
            return entry.get("state") == "running"
    return False


def main(argv=None):
    parser = argparse.ArgumentParser(description="Ordered server lifecycle manager")
    parser.add_argument("--config", required=True)
    parser.add_argument("action", choices=("start", "stop", "status"))
    parser.add_argument("--timeout-seconds", type=int)
    args = parser.parse_args(argv)
    try:
        config = load_config(args.config)
        if args.action == "start":
            state = start_stack(config, args.timeout_seconds)
            print(f"STACK_START_PASS state={state['state']} services={len(state.get('services', []))}")
        elif args.action == "stop":
            state = stop_stack(config, args.timeout_seconds)
            print(f"STACK_STOP_PASS state={state['state']}")
        else:
            print(json.dumps(status_stack(config), sort_keys=True))
    except StackError as exc:
        label = "STACK_FAILED"
        print(f"{label} {exc.code}: {exc.message}")
        if exc.code == "STACK_LOCKED":
            return 7
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
