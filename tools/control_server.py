#!/usr/bin/env python3
"""Versioned loopback-only app-to-app control server (contract v1).

Callers authenticate with an explicitly paired bearer token. Pairing codes are
one-time, short-lived, hashed at rest and rate limited. The server exposes only
status, readiness, start and stop; it never accepts SQL, shell commands,
account credentials or automatic login. Mutating calls require idempotency
keys and execute single-flight in a background operation.
"""

import argparse
import datetime
import errno
import fcntl
import hashlib
import hmac
import ipaddress
import json
import os
import re
import secrets
import signal
import socket
import stat
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
import readiness_check  # noqa: E402
import stack_manager  # noqa: E402

CONTRACT_VERSION = 1
SERVER_VERSION = "0.1.0"
PAIRINGS_SCHEMA = "loa-control-pairings/v1"
CLIENTS_SCHEMA = "loa-control-clients/v1"
ENDPOINT_SCHEMA = "loa-control-endpoint/v1"
VALID_SCOPES = ("read", "control")
PAIR_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
IDEMPOTENCY_RE = re.compile(r"^[A-Za-z0-9._:-]{1,128}$")
LABEL_RE = re.compile(r"^[A-Za-z0-9._ -]{1,64}$")
MAX_BODY = 4096
READINESS_CACHE_DEFAULT = 10
IDEMPOTENCY_TTL = 600
PAIR_RATE_LIMIT = 5
PAIR_RATE_WINDOW = 60
PAIR_FAILURES_SCHEMA = "loa-control-pair-failures/v1"
CONTROL_LOCK_TIMEOUT = 2.0


class ControlError(Exception):
    def __init__(self, status, code, message, retryable=False, headers=None):
        super().__init__(code)
        self.status = status
        self.code = code
        self.message = message
        self.retryable = retryable
        self.headers = headers or {}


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


def _ensure_control_dir(control_dir):
    path = Path(control_dir)
    try:
        st = os.lstat(path)
    except FileNotFoundError:
        try:
            path.mkdir(parents=True, mode=0o700, exist_ok=True)
        except OSError as exc:
            raise ControlError(500, "CONTROL_DIR_INVALID", "control directory unavailable") from exc
        st = os.lstat(path)
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
        raise ControlError(500, "CONTROL_DIR_INVALID", "control directory must be a real directory")
    try:
        fd = os.open(path, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0)
                     | getattr(os, "O_NOFOLLOW", 0))
    except OSError as exc:
        raise ControlError(500, "CONTROL_DIR_INVALID", "control directory cannot be opened safely") from exc
    try:
        fst = os.fstat(fd)
        if not stat.S_ISDIR(fst.st_mode) or fst.st_uid != os.geteuid():
            raise ControlError(500, "CONTROL_DIR_INVALID", "control directory ownership invalid")
        if stat.S_IMODE(fst.st_mode) & 0o077:
            os.fchmod(fd, 0o700)
    finally:
        os.close(fd)
    return path


class ControlLock:
    def __init__(self, control_dir):
        self.dir = Path(control_dir)
        self.fd = None

    def __enter__(self):
        _ensure_control_dir(self.dir)
        lock_path = self.dir / ".control.lock"
        try:
            self.fd = os.open(lock_path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        except OSError as exc:
            raise ControlError(500, "LOCK_FAILED", "control lock unavailable") from exc
        try:
            if not stat.S_ISREG(os.fstat(self.fd).st_mode):
                raise ControlError(500, "LOCK_FAILED", "control lock is not a regular file")
            deadline = time.monotonic() + CONTROL_LOCK_TIMEOUT
            while True:
                try:
                    fcntl.flock(self.fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    break
                except OSError as exc:
                    if exc.errno not in (errno.EACCES, errno.EAGAIN):
                        raise ControlError(500, "LOCK_FAILED", "control lock failed") from exc
                    if time.monotonic() >= deadline:
                        raise ControlError(503, "CONTROL_BUSY", "control state busy",
                                           retryable=True, headers={"Retry-After": "1"})
                    time.sleep(0.02)
        except BaseException:
            os.close(self.fd)
            self.fd = None
            raise
        return self

    def __exit__(self, exc_type, exc, tb):
        if self.fd is not None:
            try:
                fcntl.flock(self.fd, fcntl.LOCK_UN)
            finally:
                os.close(self.fd)
                self.fd = None
        return False


def _atomic_write_json(path, obj, mode=0o600):
    path = Path(path)
    _ensure_control_dir(path.parent)
    fd, tmp = tempfile.mkstemp(prefix=".tmp-", dir=str(path.parent))
    try:
        os.fchmod(fd, mode)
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


def _load_json(path, default):
    try:
        with open(path, "r", encoding="utf-8") as handle:
            obj = json.load(handle)
    except FileNotFoundError:
        return default
    except (OSError, json.JSONDecodeError) as exc:
        raise ControlError(500, "STATE_CORRUPT", "control state unreadable") from exc
    if not isinstance(obj, dict):
        raise ControlError(500, "STATE_CORRUPT", "control state invalid")
    return obj


def _scopes_for(scope):
    if scope == "read":
        return ["read"]
    if scope == "control":
        return ["read", "control"]
    raise ControlError(400, "INVALID_SCOPE", "scope must be read or control")


def _pairings_path(control_dir):
    return Path(control_dir) / "pairings.json"


def _clients_path(control_dir):
    return Path(control_dir) / "clients.json"


def _pair_failures_path(control_dir):
    return Path(control_dir) / "pair-failures.json"


def _load_pair_failures(control_dir, now_epoch):
    try:
        data = _load_json(_pair_failures_path(control_dir),
                          {"schema": PAIR_FAILURES_SCHEMA, "attempts": []})
    except ControlError:
        return []
    attempts = data.get("attempts", [])
    if not isinstance(attempts, list):
        return []
    cutoff = now_epoch - PAIR_RATE_WINDOW
    return [float(value) for value in attempts
            if isinstance(value, (int, float)) and not isinstance(value, bool)
            and value > cutoff]


def _save_pair_failures(control_dir, attempts):
    _atomic_write_json(_pair_failures_path(control_dir),
                       {"schema": PAIR_FAILURES_SCHEMA, "attempts": attempts})


def create_pairing(control_dir, scope, label, ttl):
    scopes = _scopes_for(scope)
    if not isinstance(label, str) or not LABEL_RE.fullmatch(label or ""):
        if label in (None, ""):
            label = "client"
        else:
            raise ControlError(400, "INVALID_LABEL", "invalid client label")
    if not isinstance(ttl, int) or not 10 <= ttl <= 600:
        raise ControlError(400, "INVALID_TTL", "ttl must be 10..600 seconds")
    code = "".join(secrets.choice(PAIR_ALPHABET) for _ in range(8))
    now = int(time.time())
    with ControlLock(control_dir):
        data = _load_json(_pairings_path(control_dir),
                          {"schema": PAIRINGS_SCHEMA, "pairings": []})
        if data.get("schema") != PAIRINGS_SCHEMA:
            data = {"schema": PAIRINGS_SCHEMA, "pairings": []}
        active = [p for p in data.get("pairings", [])
                  if isinstance(p, dict) and p.get("expires_at", 0) > now]
        active.append({
            "id": secrets.token_hex(8),
            "code_hash": hashlib.sha256(code.encode("ascii")).hexdigest(),
            "label": label,
            "scopes": scopes,
            "expires_at": now + ttl,
            "created_at": now,
        })
        _atomic_write_json(_pairings_path(control_dir),
                           {"schema": PAIRINGS_SCHEMA, "pairings": active})
        os.chmod(control_dir, 0o700)
    return code, now + ttl


def revoke_client(control_dir, client_id):
    with ControlLock(control_dir):
        data = _load_json(_clients_path(control_dir),
                          {"schema": CLIENTS_SCHEMA, "clients": []})
        before = len(data.get("clients", []))
        kept = [c for c in data.get("clients", []) if c.get("client_id") != client_id]
        if len(kept) == before:
            return False
        _atomic_write_json(_clients_path(control_dir),
                           {"schema": CLIENTS_SCHEMA, "clients": kept})
        return True


def _load_clients(control_dir):
    data = _load_json(_clients_path(control_dir),
                      {"schema": CLIENTS_SCHEMA, "clients": []})
    clients = data.get("clients", [])
    if not isinstance(clients, list):
        raise ControlError(500, "STATE_CORRUPT", "clients state invalid")
    return clients


class AppState:
    def __init__(self, stack_config, readiness_config, control_dir,
                 readiness_cache_seconds=READINESS_CACHE_DEFAULT,
                 idle_timeout_seconds=None):
        self.stack_config = stack_config
        self.readiness_config = readiness_config
        self.control_dir = _ensure_control_dir(control_dir)
        self.readiness_cache_seconds = readiness_cache_seconds
        self.idle_timeout_seconds = (
            idle_timeout_seconds if idle_timeout_seconds is not None
            else stack_config.get("idle_timeout_seconds", 0))
        self.op_lock = threading.Lock()
        self.active_operation = None
        self.last_operation = None
        self.idempotency_lock = threading.Lock()
        self.idempotency = {}
        self.readiness_lock = threading.Lock()
        self.readiness_cache = None
        self.pair_lock = threading.Lock()
        self.last_activity = time.monotonic()
        self.stop_event = threading.Event()
        self.log_lock = threading.Lock()
        self.idle_thread = threading.Thread(target=self._idle_loop, daemon=True)
        self.idle_thread.start()

    def log(self, line):
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        entry = f"{stamp} {line}\n"
        with self.log_lock:
            try:
                with open(self.control_dir / "control.log", "a", encoding="utf-8") as handle:
                    handle.write(entry)
            except OSError:
                pass

    def touch(self):
        self.last_activity = time.monotonic()

    def _idle_loop(self):
        while not self.stop_event.wait(0.5):
            timeout = self.idle_timeout_seconds
            if not timeout or timeout <= 0:
                continue
            if time.monotonic() - self.last_activity < timeout:
                continue
            try:
                with self.op_lock:
                    if self.active_operation is not None:
                        continue
                    status = stack_manager.status_stack(self.stack_config)
                    if status.get("state") != "running":
                        continue
                    self._begin_operation_locked("stop", None, reason="idle_timeout")
                    self.last_activity = time.monotonic()
            except Exception:
                continue

    def _begin_operation_locked(self, action, timeout_seconds, reason=None,
                                actor=None):
        op_id = secrets.token_hex(8)
        op = {
            "id": op_id,
            "action": action,
            "status": "in_progress",
            "started_at": int(time.time()),
            "finished_at": None,
            "error": None,
        }
        if reason:
            op["reason"] = reason
        if actor:
            op["request_id"] = actor
        self.active_operation = op
        self.last_operation = op
        thread = threading.Thread(
            target=self._run_operation,
            args=(op, action, timeout_seconds),
            daemon=True)
        thread.start()
        return op

    def _run_operation(self, op, action, timeout_seconds):
        error = None
        try:
            if action == "start":
                stack_manager.start_stack(self.stack_config)
            else:
                stack_manager.stop_stack(self.stack_config, timeout_seconds)
        except stack_manager.StackError as exc:
            error = {"code": exc.code, "message": "lifecycle operation failed",
                     "retryable": True}
        except Exception:
            error = {"code": "INTERNAL_ERROR", "message": "lifecycle operation failed",
                     "retryable": True}
        with self.op_lock:
            op["finished_at"] = int(time.time())
            if error:
                op["status"] = "failed"
                op["error"] = error
            else:
                op["status"] = "succeeded"
            self.active_operation = None
        with self.readiness_lock:
            self.readiness_cache = None
        self.log(f"operation id={op['id']} action={action} status={op['status']}")

    def operation_summary(self):
        with self.op_lock:
            op = self.active_operation or self.last_operation
            if not op:
                return None
            summary = {
                "id": op["id"],
                "action": op["action"],
                "status": op["status"],
                "error": op.get("error"),
            }
            if op.get("reason"):
                summary["reason"] = op["reason"]
            return summary

    def idempotent_get(self, client_id, path, key, fingerprint):
        now = time.monotonic()
        with self.idempotency_lock:
            for stale_key in [k for k, v in self.idempotency.items()
                              if now - v[0] > IDEMPOTENCY_TTL]:
                del self.idempotency[stale_key]
            entry = self.idempotency.get((client_id, path, key))
            if entry and now - entry[0] <= IDEMPOTENCY_TTL:
                if entry[3] != fingerprint:
                    raise ControlError(409, "IDEMPOTENCY_CONFLICT",
                                       "idempotency key reused with a different request")
                return entry[1], entry[2]
        return None

    def idempotent_put(self, client_id, path, key, status, body, fingerprint):
        with self.idempotency_lock:
            self.idempotency[(client_id, path, key)] = (
                time.monotonic(), status, body, fingerprint)

    def readiness(self):
        status = stack_manager.status_stack(self.stack_config)
        state_key = status.get("state")
        now = time.monotonic()
        with self.readiness_lock:
            cached = self.readiness_cache
            if cached and self.readiness_cache_seconds > 0 and \
                    now - cached[0] <= self.readiness_cache_seconds and \
                    cached[2] == state_key:
                return cached[1]
        service_state = {entry["name"]: entry for entry in status.get("services", [])}
        config = json.loads(json.dumps(self.readiness_config))
        for port in config.get("ports", []):
            if port.get("listening") in ("auto", None):
                svc = service_state.get(port.get("name"))
                if svc is not None:
                    port["listening"] = svc.get("state") == "running"
        try:
            result = readiness_check.evaluate(config)
        except readiness_check.ConfigError as exc:
            result = {"schema": "loa-readiness/v1", "ready": False,
                      "counts": {"pass": 0, "warn": 0, "fail": 1},
                      "items": [{"id": "configuration", "status": "fail",
                                 "code": str(exc)}]}
        items = list(result.get("items", []))
        for entry in status.get("services", []):
            name = entry["name"]
            running = entry.get("state") == "running"
            ready = bool(entry.get("ready"))
            if running and ready:
                item = {"id": f"{name}_service", "status": "pass", "code": "OK"}
            else:
                item = {"id": f"{name}_service", "status": "fail",
                        "code": "SERVICE_NOT_RUNNING" if not running else "SERVICE_NOT_READY"}
            items.append(item)
        result["items"] = items
        result["counts"] = {
            "pass": sum(1 for i in items if i.get("status") == "pass"),
            "warn": sum(1 for i in items if i.get("status") == "warn"),
            "fail": sum(1 for i in items if i.get("status") == "fail"),
        }
        result["ready"] = result["counts"]["fail"] == 0
        result["checked_at"] = datetime.datetime.now(
            datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        with self.readiness_lock:
            self.readiness_cache = (time.monotonic(), result, state_key)
        return result


class ControlHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, server_address, handler, app):
        self.app = app
        super().__init__(server_address, handler)


def _request_fingerprint(body):
    encoded = json.dumps(body, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def _validate_host_header(value, server_address):
    if not value or not isinstance(value, str):
        raise ControlError(400, "INVALID_HOST", "valid loopback Host header required")
    host_header = value.strip()
    port_text = None
    if host_header.startswith("["):
        end = host_header.find("]")
        if end < 0:
            raise ControlError(400, "INVALID_HOST", "valid loopback Host header required")
        host = host_header[1:end]
        rest = host_header[end + 1:]
        if rest:
            if not rest.startswith(":"):
                raise ControlError(400, "INVALID_HOST", "valid loopback Host header required")
            port_text = rest[1:]
    else:
        if host_header.count(":") > 1:
            raise ControlError(400, "INVALID_HOST", "valid loopback Host header required")
        if ":" in host_header:
            host, port_text = host_header.rsplit(":", 1)
        else:
            host = host_header
    try:
        ip = ipaddress.ip_address(host)
    except ValueError as exc:
        raise ControlError(400, "INVALID_HOST", "valid loopback Host header required") from exc
    if not ip.is_loopback or (ip.version == 6 and ip.ipv4_mapped is not None):
        raise ControlError(400, "INVALID_HOST", "valid loopback Host header required")
    bound_port = int(server_address[1])
    if port_text is None:
        if bound_port != 80:
            raise ControlError(400, "INVALID_HOST", "Host header port must match control port")
    else:
        if not port_text.isdigit() or int(port_text) != bound_port:
            raise ControlError(400, "INVALID_HOST", "Host header port must match control port")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "LoA-Control/1"

    def version_string(self):
        return self.server_version

    def setup(self):
        super().setup()
        try:
            self.connection.settimeout(5)
        except OSError:
            pass

    def log_message(self, fmt, *args):
        return

    def do_GET(self):
        self._dispatch("GET")

    def do_POST(self):
        self._dispatch("POST")

    def do_PUT(self):
        self._dispatch("PUT")

    def do_DELETE(self):
        self._dispatch("DELETE")

    def do_PATCH(self):
        self._dispatch("PATCH")

    def do_OPTIONS(self):
        self._dispatch("OPTIONS")

    def do_HEAD(self):
        self._dispatch("HEAD")

    def _send_json(self, status, obj, headers=None):
        data = json.dumps(obj, sort_keys=True).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Request-Id", self.request_id)
        self.send_header("Connection", "close")
        self.close_connection = True
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        if self.command != "HEAD":
            try:
                self.wfile.write(data)
            except OSError:
                pass
        self._log_response(status)

    def _log_response(self, status):
        try:
            self.server.app.log(
                f"request id={self.request_id} method={self.command} "
                f"path={self.path.split('?', 1)[0]} status={status} "
                f"client={getattr(self, 'client_id', '-')}")
        except Exception:
            pass

    def _error(self, status, code, message, retryable=False, headers=None):
        self._send_json(status, {
            "contract_version": CONTRACT_VERSION,
            "error": {
                "code": code,
                "message": message,
                "retryable": bool(retryable),
                "request_id": self.request_id,
            },
        }, headers=headers)

    def _single_header(self, name):
        values = self.headers.get_all(name)
        if not values:
            return None
        if len(values) != 1:
            raise ControlError(400, "INVALID_REQUEST", f"duplicate {name} header")
        return values[0]

    def _read_body(self, required=False):
        length_header = self._single_header("Content-Length")
        if self._single_header("Transfer-Encoding") is not None:
            raise ControlError(400, "INVALID_REQUEST", "chunked encoding unsupported")
        if length_header is None:
            if required:
                raise ControlError(400, "INVALID_REQUEST", "request body required")
            return {}
        try:
            length = int(length_header)
        except ValueError as exc:
            raise ControlError(400, "INVALID_REQUEST", "invalid Content-Length") from exc
        if length < 0:
            raise ControlError(400, "INVALID_REQUEST", "invalid Content-Length")
        if length > MAX_BODY:
            raise ControlError(413, "PAYLOAD_TOO_LARGE", "request body too large")
        if length == 0:
            if required:
                raise ControlError(400, "INVALID_REQUEST", "request body required")
            return {}
        content_type = self._single_header("Content-Type") or ""
        if not content_type.lower().startswith("application/json"):
            raise ControlError(415, "UNSUPPORTED_MEDIA_TYPE", "application/json required")
        try:
            raw = self.rfile.read(length)
        except OSError as exc:
            raise ControlError(400, "INVALID_REQUEST", "request body truncated") from exc
        if len(raw) != length:
            raise ControlError(400, "INVALID_REQUEST", "request body truncated")
        try:
            body = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise ControlError(400, "INVALID_REQUEST", "invalid JSON body") from exc
        if not isinstance(body, dict):
            raise ControlError(400, "INVALID_REQUEST", "JSON object body required")
        return body

    def _authenticate(self):
        header = self._single_header("Authorization") or ""
        if not header.startswith("Bearer ") or len(header) > 520:
            raise ControlError(401, "UNAUTHORIZED", "valid paired bearer token required",
                               headers={"WWW-Authenticate": "Bearer"})
        token = header[7:]
        if not token or any(ord(ch) < 0x21 or ord(ch) > 0x7E for ch in token):
            raise ControlError(401, "UNAUTHORIZED", "valid paired bearer token required",
                               headers={"WWW-Authenticate": "Bearer"})
        token_hash = hashlib.sha256(token.encode("ascii")).hexdigest()
        try:
            clients = _load_clients(self.server.app.control_dir)
        except ControlError:
            raise ControlError(401, "UNAUTHORIZED", "valid paired bearer token required",
                               headers={"WWW-Authenticate": "Bearer"})
        matched = None
        for client in clients:
            stored = client.get("token_hash", "")
            same = hmac.compare_digest(token_hash, str(stored))
            if same:
                matched = client
        if matched is None:
            raise ControlError(401, "UNAUTHORIZED", "valid paired bearer token required",
                               headers={"WWW-Authenticate": "Bearer"})
        return matched

    def _handle_pair(self):
        app = self.server.app
        body = self._read_body(required=True)
        if set(body.keys()) - {"code", "client_label"}:
            raise ControlError(400, "INVALID_REQUEST", "unexpected pairing fields")
        code = body.get("code")
        label = body.get("client_label") or "client"
        if not isinstance(code, str) or not 1 <= len(code) <= 64:
            raise ControlError(401, "PAIRING_INVALID", "pairing code invalid")
        if not isinstance(label, str) or not LABEL_RE.fullmatch(label):
            raise ControlError(400, "INVALID_REQUEST", "invalid client_label")
        normalized = code.strip().upper()
        code_hash = hashlib.sha256(normalized.encode("ascii", errors="ignore")).hexdigest()
        response = None
        with ControlLock(app.control_dir):
            now_epoch = time.time()
            attempts = _load_pair_failures(app.control_dir, now_epoch)
            if len(attempts) >= PAIR_RATE_LIMIT:
                raise ControlError(429, "PAIRING_RATE_LIMITED",
                                   "too many pairing attempts", retryable=True,
                                   headers={"Retry-After": str(PAIR_RATE_WINDOW)})
            now_int = int(now_epoch)
            pdata = _load_json(_pairings_path(app.control_dir),
                               {"schema": PAIRINGS_SCHEMA, "pairings": []})
            pairings = pdata.get("pairings", [])
            if not isinstance(pairings, list):
                pairings = []
            active = []
            match = None
            for entry in pairings:
                if not isinstance(entry, dict):
                    continue
                if entry.get("expires_at", 0) <= now_int:
                    continue
                active.append(entry)
                stored_hash = str(entry.get("code_hash", ""))
                if len(stored_hash) == len(code_hash) and hmac.compare_digest(stored_hash, code_hash):
                    match = entry
            if match is not None:
                token = secrets.token_urlsafe(32)
                client_id = "client-" + secrets.token_hex(6)
                scopes = [s for s in match.get("scopes", []) if s in VALID_SCOPES]
                if "read" not in scopes:
                    scopes.append("read")
                client = {
                    "client_id": client_id,
                    "token_hash": hashlib.sha256(token.encode("ascii")).hexdigest(),
                    "label": label,
                    "scopes": scopes,
                    "created_at": now_int,
                }
                cdata = _load_json(_clients_path(app.control_dir),
                                   {"schema": CLIENTS_SCHEMA, "clients": []})
                clients = cdata.get("clients", [])
                if not isinstance(clients, list):
                    clients = []
                clients.append(client)
                active = [p for p in active if p.get("id") != match.get("id")]
                _atomic_write_json(_pairings_path(app.control_dir),
                                   {"schema": PAIRINGS_SCHEMA, "pairings": active})
                _atomic_write_json(_clients_path(app.control_dir),
                                   {"schema": CLIENTS_SCHEMA, "clients": clients})
                _save_pair_failures(app.control_dir, [])
                response = {
                    "contract_version": CONTRACT_VERSION,
                    "client_id": client_id,
                    "token": token,
                    "scopes": scopes,
                }
            else:
                _atomic_write_json(_pairings_path(app.control_dir),
                                   {"schema": PAIRINGS_SCHEMA, "pairings": active})
                attempts.append(now_epoch)
                _save_pair_failures(app.control_dir, attempts)
        if response is None:
            raise ControlError(401, "PAIRING_INVALID", "pairing code invalid")
        self._send_json(200, response)

    def _handle_status(self):
        status = stack_manager.status_stack(self.server.app.stack_config)
        app = self.server.app
        operation = app.operation_summary()
        with app.readiness_lock:
            cached = app.readiness_cache[1] if app.readiness_cache else None
        body = {
            "contract_version": CONTRACT_VERSION,
            "server_version": SERVER_VERSION,
            "state": status.get("state"),
            "database": {"state": status.get("database", {}).get("state")},
            "services": [
                {"name": entry["name"], "state": entry.get("state"),
                 "ready": bool(entry.get("ready"))}
                for entry in status.get("services", [])
            ],
            "operation": operation,
            "last_error": status.get("last_error"),
            "idle_timeout_seconds": app.idle_timeout_seconds,
            "shutdown_timeout_seconds": app.stack_config.get(
                "shutdown_timeout_seconds", 15),
            "last_readiness": {
                "ready": cached.get("ready"),
                "checked_at": cached.get("checked_at"),
            } if cached else None,
        }
        self._send_json(200, body)

    def _handle_readiness(self):
        result = self.server.app.readiness()
        body = dict(result)
        body["contract_version"] = CONTRACT_VERSION
        self._send_json(200, body)

    def _idempotency_key(self):
        key = self._single_header("Idempotency-Key")
        if key is None:
            raise ControlError(400, "IDEMPOTENCY_KEY_REQUIRED",
                               "Idempotency-Key header required")
        if not IDEMPOTENCY_RE.fullmatch(key):
            raise ControlError(400, "INVALID_IDEMPOTENCY_KEY",
                               "Idempotency-Key header invalid")
        return key

    def _handle_start(self):
        app = self.server.app
        key = self._idempotency_key()
        body = self._read_body(required=False)
        if body:
            raise ControlError(400, "INVALID_REQUEST", "start accepts an empty object")
        fingerprint = _request_fingerprint({})
        cached = app.idempotent_get(self.client_id, "/v1/start", key, fingerprint)
        if cached is not None:
            self._send_json(cached[0], cached[1])
            return
        with app.op_lock:
            cached = app.idempotent_get(self.client_id, "/v1/start", key, fingerprint)
            if cached is not None:
                self._send_json(cached[0], cached[1])
                return
            if app.active_operation is not None:
                raise ControlError(409, "OPERATION_BUSY",
                                   "another lifecycle operation is active",
                                   retryable=True, headers={"Retry-After": "2"})
            status = stack_manager.status_stack(app.stack_config)
            state = status.get("state")
            if state == "stopping":
                raise ControlError(409, "OPERATION_BUSY",
                                   "lifecycle stop is in progress",
                                   retryable=True, headers={"Retry-After": "2"})
            if state == "running":
                response = {
                    "contract_version": CONTRACT_VERSION,
                    "accepted": False,
                    "state": "running",
                    "operation_id": None,
                }
                app.idempotent_put(self.client_id, "/v1/start", key, 200, response, fingerprint)
                self._send_json(200, response)
                return
            op = app._begin_operation_locked("start", None,
                                             actor=self.request_id)
            response = {
                "contract_version": CONTRACT_VERSION,
                "accepted": True,
                "state": "starting",
                "operation_id": op["id"],
            }
            app.idempotent_put(self.client_id, "/v1/start", key, 202, response, fingerprint)
        self._send_json(202, response)

    def _handle_stop(self):
        app = self.server.app
        key = self._idempotency_key()
        body = self._read_body(required=False)
        timeout_seconds = None
        if set(body.keys()) - {"timeout_seconds"}:
            raise ControlError(400, "INVALID_REQUEST", "unexpected stop fields")
        if "timeout_seconds" in body:
            timeout_seconds = body["timeout_seconds"]
            if isinstance(timeout_seconds, bool) or not isinstance(timeout_seconds, int) \
                    or not 1 <= timeout_seconds <= 120:
                raise ControlError(400, "INVALID_REQUEST",
                                   "timeout_seconds must be 1..120")
        fingerprint = _request_fingerprint({"timeout_seconds": timeout_seconds})
        cached = app.idempotent_get(self.client_id, "/v1/stop", key, fingerprint)
        if cached is not None:
            self._send_json(cached[0], cached[1])
            return
        with app.op_lock:
            cached = app.idempotent_get(self.client_id, "/v1/stop", key, fingerprint)
            if cached is not None:
                self._send_json(cached[0], cached[1])
                return
            if app.active_operation is not None:
                raise ControlError(409, "OPERATION_BUSY",
                                   "another lifecycle operation is active",
                                   retryable=True, headers={"Retry-After": "2"})
            status = stack_manager.status_stack(app.stack_config)
            state = status.get("state")
            if state == "stopped":
                response = {
                    "contract_version": CONTRACT_VERSION,
                    "accepted": False,
                    "state": "stopped",
                    "operation_id": None,
                }
                app.idempotent_put(self.client_id, "/v1/stop", key, 200, response, fingerprint)
                self._send_json(200, response)
                return
            op = app._begin_operation_locked("stop", timeout_seconds,
                                             actor=self.request_id)
            response = {
                "contract_version": CONTRACT_VERSION,
                "accepted": True,
                "state": "stopping",
                "operation_id": op["id"],
            }
            app.idempotent_put(self.client_id, "/v1/stop", key, 202, response, fingerprint)
        self._send_json(202, response)

    def _dispatch(self, method):
        self.request_id = secrets.token_hex(8)
        self.client_id = "-"
        app = self.server.app
        try:
            host_values = self.headers.get_all("Host")
            host_header = host_values[0] if host_values and len(host_values) == 1 else None
            _validate_host_header(host_header, self.server.server_address)
            if self.headers.get_all("Origin") is not None:
                raise ControlError(403, "FORBIDDEN_ORIGIN", "browser origins are not allowed")
            parsed = urlsplit(self.path)
            if parsed.query or parsed.fragment:
                raise ControlError(400, "INVALID_REQUEST", "query strings are not supported")
            path = parsed.path
            if path not in ("/v1/pair", "/v1/status", "/v1/readiness",
                            "/v1/start", "/v1/stop"):
                # Authenticate first so unknown callers cannot probe route existence.
                self._authenticate()
                raise ControlError(404, "NOT_FOUND", "unknown endpoint")
            version = self._single_header("X-LoA-Contract-Version")
            if version is None:
                raise ControlError(400, "CONTRACT_VERSION_REQUIRED",
                                   "X-LoA-Contract-Version header required")
            if version != str(CONTRACT_VERSION):
                raise ControlError(426, "UNSUPPORTED_CONTRACT_VERSION",
                                   "unsupported contract version",
                                   headers={"X-LoA-Contract-Version": str(CONTRACT_VERSION)})
            if path == "/v1/pair":
                if method != "POST":
                    raise ControlError(405, "METHOD_NOT_ALLOWED", "method not allowed",
                                       headers={"Allow": "POST"})
                self._handle_pair()
                app.touch()
                return
            client = self._authenticate()
            self.client_id = client.get("client_id", "-")
            scopes = client.get("scopes", [])
            if path == "/v1/status":
                if method != "GET":
                    raise ControlError(405, "METHOD_NOT_ALLOWED", "method not allowed",
                                       headers={"Allow": "GET"})
                if "read" not in scopes:
                    raise ControlError(403, "FORBIDDEN_SCOPE", "read scope required")
                self._handle_status()
            elif path == "/v1/readiness":
                if method != "GET":
                    raise ControlError(405, "METHOD_NOT_ALLOWED", "method not allowed",
                                       headers={"Allow": "GET"})
                if "read" not in scopes:
                    raise ControlError(403, "FORBIDDEN_SCOPE", "read scope required")
                self._handle_readiness()
            elif path == "/v1/start":
                if method != "POST":
                    raise ControlError(405, "METHOD_NOT_ALLOWED", "method not allowed",
                                       headers={"Allow": "POST"})
                if "control" not in scopes:
                    raise ControlError(403, "FORBIDDEN_SCOPE", "control scope required")
                self._handle_start()
            elif path == "/v1/stop":
                if method != "POST":
                    raise ControlError(405, "METHOD_NOT_ALLOWED", "method not allowed",
                                       headers={"Allow": "POST"})
                if "control" not in scopes:
                    raise ControlError(403, "FORBIDDEN_SCOPE", "control scope required")
                self._handle_stop()
            app.touch()
        except ControlError as exc:
            self._error(exc.status, exc.code, exc.message, exc.retryable,
                        headers=exc.headers)
        except socket.timeout:
            try:
                self._error(408, "REQUEST_TIMEOUT", "request timed out", retryable=True)
            except OSError:
                pass
        except Exception as exc:
            app.log(f"internal_error request={self.request_id} type={type(exc).__name__}")
            try:
                self._error(500, "INTERNAL_ERROR", "internal error", retryable=False)
            except OSError:
                pass


def _validate_loopback_host(host):
    try:
        ip = ipaddress.ip_address(host)
    except ValueError as exc:
        raise ControlError(400, "NON_LOOPBACK_BIND", "bind host must be a loopback IP") from exc
    if not ip.is_loopback or (ip.version == 6 and ip.ipv4_mapped is not None):
        raise ControlError(400, "NON_LOOPBACK_BIND", "bind host must be loopback")


def serve(args):
    _validate_loopback_host(args.host)
    if not 0 <= args.port <= 65535:
        raise ControlError(400, "INVALID_PORT", "port out of range")
    try:
        stack_config = stack_manager.load_config(args.stack_config)
        with open(args.readiness_config, "r", encoding="utf-8") as handle:
            readiness_config = json.load(handle)
        readiness_check._validate_config(readiness_config)
    except (OSError, json.JSONDecodeError) as exc:
        raise ControlError(400, "CONFIG_INVALID", f"configuration read failed: {type(exc).__name__}") from exc
    app = AppState(stack_config, readiness_config, args.control_dir,
                   readiness_cache_seconds=args.readiness_cache_seconds,
                   idle_timeout_seconds=args.idle_timeout_seconds)
    server = ControlHTTPServer((args.host, args.port), Handler, app)
    bound_host, bound_port = server.server_address[:2]
    endpoint = {
        "schema": ENDPOINT_SCHEMA,
        "contract_version": CONTRACT_VERSION,
        "host": bound_host,
        "port": bound_port,
        "pid": os.getpid(),
    }
    _atomic_write_json(Path(args.control_dir) / "endpoint.json", endpoint)
    app.log(f"listening host={bound_host} port={bound_port} contract={CONTRACT_VERSION}")

    def stop_handler(signum, frame):
        app.stop_event.set()
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, stop_handler)
    signal.signal(signal.SIGINT, stop_handler)
    endpoint_path = Path(args.control_dir) / "endpoint.json"
    try:
        server.serve_forever(poll_interval=0.2)
    finally:
        app.stop_event.set()
        server.server_close()
        try:
            current = json.loads(endpoint_path.read_text(encoding="utf-8"))
            if isinstance(current, dict) and current.get("pid") == os.getpid():
                endpoint_path.unlink()
                _fsync_dir(endpoint_path.parent)
        except (OSError, json.JSONDecodeError):
            pass
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description="Loopback control server (contract v1)")
    sub = parser.add_subparsers(dest="command", required=True)
    serve_p = sub.add_parser("serve")
    serve_p.add_argument("--stack-config", required=True)
    serve_p.add_argument("--readiness-config", required=True)
    serve_p.add_argument("--control-dir", required=True)
    serve_p.add_argument("--host", default="127.0.0.1")
    serve_p.add_argument("--port", type=int, default=49152)
    serve_p.add_argument("--readiness-cache-seconds", type=int,
                         default=READINESS_CACHE_DEFAULT)
    serve_p.add_argument("--idle-timeout-seconds", type=int)
    pair_p = sub.add_parser("pair")
    pair_p.add_argument("--control-dir", required=True)
    pair_p.add_argument("--scope", choices=VALID_SCOPES, default="control")
    pair_p.add_argument("--label", default="client")
    pair_p.add_argument("--ttl", type=int, default=120)
    revoke_p = sub.add_parser("revoke")
    revoke_p.add_argument("--control-dir", required=True)
    revoke_p.add_argument("--client-id", required=True)
    args = parser.parse_args(argv)
    try:
        if args.command == "serve":
            if args.readiness_cache_seconds < 0:
                raise ControlError(400, "INVALID_CACHE_TTL", "cache seconds must be >= 0")
            return serve(args)
        if args.command == "pair":
            code, expires = create_pairing(args.control_dir, args.scope,
                                           args.label, args.ttl)
            print(f"PAIRING_CODE={code}")
            print(f"PAIRING_EXPIRES_AT={expires}")
            return 0
        if args.command == "revoke":
            if revoke_client(args.control_dir, args.client_id):
                print("CLIENT_REVOKED")
                return 0
            print("CLIENT_NOT_FOUND")
            return 1
    except ControlError as exc:
        print(f"CONTROL_FAILED {exc.code}: {exc.message}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
