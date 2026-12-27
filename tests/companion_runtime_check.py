#!/usr/bin/env python3
"""Host-side lifecycle checks for the native companion runtime helper.

The helper executable is compiled for Linux and drives the real Linux MariaDB
11.8.10 engine initialized by companion_db plus synthetic auth/world processes.
This is host-side functional evidence for the shared C++ lifecycle logic, not
Android device execution evidence.
"""
import argparse
import contextlib
import errno
import fcntl
import importlib.util
import json
import os
import shutil
import signal
import socket
import stat
import struct
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
RUNTIME_SOURCE = REPO / "contrib/android/companion/companion_runtime.cpp"
INIT_CHECK = REPO / "tests/companion_db_init_check.py"
TERRAIN_TOOL = REPO / "tools/terrain_coverage_check.py"
DEFAULT_LINUX_BUILD = Path("/work/build/mariadb-linux-x64")
DEFAULT_ENGINE = DEFAULT_LINUX_BUILD / "sql/mariadbd"
DEFAULT_CLIENT = Path("/opt/mariadb/bin/mariadb")


class CheckFailure(Exception):
    pass


EXECUTED_CASES = []
EMITTED_LINES = []
RUNTIME_EXPECTED_CASES = 64


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def emit(text):
    print(text, flush=True)
    EMITTED_LINES.append(text)
    if text.endswith("=ok host_only=yes"):
        name = text.split("=", 1)[0]
        if name not in EXECUTED_CASES:
            EXECUTED_CASES.append(name)


def record_case(name):
    check(name not in EXECUTED_CASES, f"DUPLICATE_CASE {name}")
    EXECUTED_CASES.append(name)
    emit(f"CASE {name}")


def run_capture(cmd, timeout=60, env=None):
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout,
                              env=env)
    except subprocess.TimeoutExpired as exc:
        raise CheckFailure(f"COMMAND_TIMEOUT {timeout}s: {' '.join(map(str, cmd))}") from exc
    return proc


ACTIVE_FIXTURE_ROOTS = set()
_CLEANUP_ACTIVE = False


def _proc_cmdline(pid):
    try:
        raw = Path(f"/proc/{pid}/cmdline").read_bytes()
    except OSError:
        return []
    return [part.decode("utf-8", "replace") for part in raw.split(b"\0") if part]


def _proc_owned_alive(pid):
    if pid == os.getpid():
        return False
    try:
        st = Path(f"/proc/{pid}").stat()
    except OSError:
        return False
    if st.st_uid != os.geteuid():
        return False
    try:
        stat_text = Path(f"/proc/{pid}/stat").read_text(
            encoding="utf-8", errors="replace")
        end = stat_text.rfind(")")
        if end >= 0 and stat_text[end + 1:].split():
            if stat_text[end + 1:].split()[0] == "Z":
                return False
    except OSError:
        return False
    return True


def _arg_uses_path(arg, path_text):
    return (arg == path_text or arg.startswith(path_text + "/") or
            ("=" + path_text + "/") in arg)


def fixture_processes(root):
    root_text = str(root)
    matches = []
    for entry in Path("/proc").iterdir():
        if not entry.name.isdigit():
            continue
        pid = int(entry.name)
        if not _proc_owned_alive(pid):
            continue
        cmdline = _proc_cmdline(pid)
        if any(_arg_uses_path(arg, root_text) for arg in cmdline):
            matches.append((pid, cmdline))
    return matches


def cleanup_fixture_root(root):
    global _CLEANUP_ACTIVE
    if _CLEANUP_ACTIVE:
        return
    _CLEANUP_ACTIVE = True
    try:
        matches = fixture_processes(root)
        for pid, _ in matches:
            try:
                os.kill(pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
        deadline = time.time() + 3
        while time.time() < deadline and fixture_processes(root):
            time.sleep(0.05)
        for pid, _ in fixture_processes(root):
            try:
                os.kill(pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        deadline = time.time() + 1
        while time.time() < deadline and fixture_processes(root):
            time.sleep(0.05)
    finally:
        _CLEANUP_ACTIVE = False


def preflight_leftover_runtime_fixture():
    prefix = str(Path(tempfile.gettempdir()) / "companion-runtime-")
    leftovers = []
    for entry in Path("/proc").iterdir():
        if not entry.name.isdigit():
            continue
        pid = int(entry.name)
        if not _proc_owned_alive(pid):
            continue
        cmdline = _proc_cmdline(pid)
        if any(_arg_uses_path(arg, prefix) or
               (arg.startswith("--") and "=" + prefix in arg)
               for arg in cmdline):
            leftovers.append((pid, cmdline))
    if leftovers:
        pid, cmdline = leftovers[0]
        detail = " ".join(cmdline[:3])[:200]
        raise CheckFailure(
            f"LEFTOVER_FIXTURE_PROCESS pid={pid} cmd={detail!r}")


def _fixture_signal_handler(signum, frame):
    for root in list(ACTIVE_FIXTURE_ROOTS):
        cleanup_fixture_root(root)
    raise SystemExit(128 + signum)


@contextlib.contextmanager
def runtime_fixture():
    preflight_leftover_runtime_fixture()
    for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(sig, _fixture_signal_handler)
    root = Path(tempfile.mkdtemp(prefix="companion-runtime-"))
    ACTIVE_FIXTURE_ROOTS.add(root)
    try:
        yield root
    finally:
        cleanup_fixture_root(root)
        ACTIVE_FIXTURE_ROOTS.discard(root)
        shutil.rmtree(root, ignore_errors=True)



def load_module(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def compile_runtime(output):
    compiler = shutil.which("g++") or shutil.which("c++")
    check(compiler is not None, "NO_CXX_COMPILER")
    proc = run_capture([
        compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
        "-o", str(output), str(RUNTIME_SOURCE),
    ], timeout=300)
    check(proc.returncode == 0, f"HOST_COMPILE_FAILED: {proc.stderr[-800:]}")


def free_port():
    for _ in range(100):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            sock.bind(("127.0.0.1", 0))
            return sock.getsockname()[1]
    raise CheckFailure("NO_FREE_PORT")


def parse_kv(path):
    values = {}
    try:
        for line in path.read_text(encoding="utf-8").splitlines():
            if "=" in line:
                key, value = line.split("=", 1)
                values[key.strip()] = value.strip()
    except OSError:
        return {}
    return values


def current_boot_id():
    return Path("/proc/sys/kernel/random/boot_id").read_text(
        encoding="utf-8").strip()


def write_runtime_state(root, overrides):
    values = {
        "state": "running",
        "boot_id": current_boot_id(),
        "supervisor_pid": "",
        "supervisor_start": "",
        "db_state": "stopped",
        "db_pid": "",
        "db_start": "",
        "auth_state": "stopped",
        "auth_pid": "",
        "auth_start": "",
        "world_state": "stopped",
        "world_pid": "",
        "world_start": "",
        "last_error": "",
    }
    values.update(overrides)
    lines = ["format=loa-runtime-state/v1"]
    for key, value in values.items():
        lines.append(f"{key}={value}")
    path = root / "run/runtime.state"
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    path.chmod(0o600)


def write_review_actor(path):
    path.write_text(r'''#!/usr/bin/env python3
import signal, sys, time
mode = sys.argv[1]
marker = sys.argv[2]
ready = sys.argv[3]
def handle(signum, frame):
    if marker != "-":
        with open(marker, "a", encoding="utf-8") as handle:
            handle.write("term\n")
            handle.flush()
    if mode == "exit":
        sys.exit(0)
signal.signal(signal.SIGTERM, handle)
signal.signal(signal.SIGINT, handle)
if ready != "-":
    with open(ready, "w", encoding="utf-8") as handle:
        handle.write("ready\n")
        handle.flush()
while True:
    time.sleep(0.05)
''', encoding="utf-8")
    path.chmod(0o755)


def write_process_fixture(root):
    cc = shutil.which("gcc") or shutil.which("cc")
    check(cc is not None, "NO_C_COMPILER")
    source = root / "process_fixture.c"
    base = root / "process_fixture.bin"
    source.write_text(r"""
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

static volatile sig_atomic_t stop_flag = 0;
static volatile sig_atomic_t seen = 0;
static const char *role = "";
static const char *order = "";
static const char *mode = "";
static const char *marker = "";

static void append_text(const char *path, const char *text, int flags)
{
    int fd = open(path, flags | O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
    if (fd < 0)
        return;
    size_t len = strlen(text);
    while (len > 0) {
        ssize_t n = write(fd, text, len);
        if (n <= 0)
            break;
        text += n;
        len -= (size_t)n;
    }
    close(fd);
    chmod(path, 0600);
}

static void handle(int sig)
{
    (void)sig;
    if (!seen) {
        seen = 1;
        if (order[0] && strcmp(order, "-") != 0) {
            char line[128];
            size_t len = strlen(role);
            if (len > sizeof(line) - 2)
                len = sizeof(line) - 2;
            memcpy(line, role, len);
            line[len] = '\n';
            line[len + 1] = 0;
            append_text(order, line, O_APPEND);
        }
        if (marker[0] && strcmp(marker, "-") != 0) {
            if (strcmp(mode, "mark") == 0) {
                append_text(marker,
                            "format=loa-manual-stop/v1\nstop=manual\n",
                            O_TRUNC);
            } else {
                char line[128];
                size_t len = strlen(role);
                if (len > sizeof(line) - 2)
                    len = sizeof(line) - 2;
                memcpy(line, role, len);
                line[len] = '\n';
                line[len + 1] = 0;
                append_text(marker, line, O_APPEND);
            }
        }
    }
    if (strcmp(mode, "ignore") == 0)
        return;
    stop_flag = 1;
}

int main(int argc, char **argv)
{
    if (argc < 7)
        return 2;
    role = argv[1];
    order = argv[2];
    mode = argv[3];
    marker = argv[4];
    double sleep_s = atof(argv[5]);
    const char *ready = argv[6];
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    if (strcmp(ready, "-") != 0) {
        int fd = open(ready, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        if (fd >= 0) {
            ssize_t ignored = write(fd, "ready\n", 6);
            (void)ignored;
            close(fd);
            chmod(ready, 0600);
        }
    }
    while (!stop_flag) {
        struct timespec pause = {0, 50000000};
        nanosleep(&pause, NULL);
    }
    if (strcmp(mode, "sleep") == 0 && sleep_s > 0) {
        struct timespec request;
        request.tv_sec = (time_t)sleep_s;
        request.tv_nsec = (long)((sleep_s - (double)request.tv_sec) *
                                 1000000000.0);
        while (nanosleep(&request, &request) != 0 && errno == EINTR) {
        }
    }
    return 0;
}
""", encoding="utf-8")
    proc = run_capture([cc, "-O2", "-o", str(base), str(source)], timeout=60)
    check(proc.returncode == 0, f"PROCESS_FIXTURE_COMPILE_FAILED {proc.stderr[-500:]}")
    binaries = {}
    for role in ("db", "auth", "world"):
        target = root / f"process_fixture_{role}.bin"
        shutil.copy2(base, target)
        target.chmod(0o755)
        binaries[role] = target
    return binaries


def spawn_guard_actor(root, binary, role, mode="ignore", marker="-"):
    ready = root / f"guard-actor-{role}-{time.time_ns()}.ready"
    proc = subprocess.Popen([
        str(binary), role, "-", mode, marker, "0", str(ready),
    ])
    deadline = time.time() + 5
    while time.time() < deadline and not ready.exists():
        check(proc.poll() is None, f"GUARD_ACTOR_EXITED {role}")
        time.sleep(0.01)
    check(ready.exists(), f"GUARD_ACTOR_NOT_READY {role}")
    start = proc_start(proc.pid)
    check(bool(start), "GUARD_ACTOR_NO_START")
    return proc, start


def spawn_review_actor(root, script, mode="ignore", marker=""):
    ready = root / f"review-actor-{time.time_ns()}.ready"
    proc = subprocess.Popen([
        sys.executable, str(script), mode, marker or "-", str(ready),
    ])
    deadline = time.time() + 5
    while time.time() < deadline and not ready.exists():
        check(proc.poll() is None, f"RUNTIME_REVIEW_ACTOR_EXITED {mode}")
        time.sleep(0.01)
    check(ready.exists(), f"RUNTIME_REVIEW_ACTOR_NOT_READY {mode}")
    start = proc_start(proc.pid)
    check(bool(start), "RUNTIME_REVIEW_ACTOR_NO_START")
    return proc, start


def stop_review_actor(proc):
    if proc is None:
        return
    if proc.poll() is None:
        try:
            os.kill(proc.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            pass


def block_tcp_port(port):
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", port))
    sock.listen(1)
    return sock


def proc_start(pid):
    try:
        data = Path(f"/proc/{pid}/stat").read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    end = data.rfind(")")
    if end < 0:
        return None
    fields = data[end + 1:].split()
    if not fields or fields[0] == "Z" or len(fields) <= 19:
        return None
    return fields[19]


def pid_alive(pid, start):
    return bool(pid and start and proc_start(pid) == start)


def wait_gone(pid, start, timeout=10):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if not pid_alive(pid, start):
            return True
        time.sleep(0.1)
    return not pid_alive(pid, start)


def write_fake_service(path, kind):
    body = r'''#!/usr/bin/env python3
import array, os, signal, socket, struct, sys, threading, time
KIND = "__KIND__"
launch_marker = os.environ.get("FAKE_LAUNCH_MARKER")
if launch_marker:
    with open(launch_marker, "a", encoding="utf-8") as handle:
        handle.write(KIND + "\n")
        handle.flush()
MAGIC = b"LOASN001"
ROLE = 1 if KIND == "auth" else 2
def conf(path):
    out = {}
    for line in open(path, encoding="utf-8"):
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        out[k.strip()] = v.strip().strip('"')
    return out
def parse_frame(data):
    if len(data) != 88 or data[:8] != MAGIC:
        raise RuntimeError("bad frame")
    version, typ, role, port = struct.unpack("<IIII", data[8:24])
    if version != 1:
        raise RuntimeError("bad version")
    return typ, role, port, data[24:56].decode("ascii"), data[56:88].decode("ascii")
def build_frame(typ, role, port, generation, nonce):
    return MAGIC + struct.pack("<IIII", 1, typ, role, port) + generation.encode("ascii") + nonce.encode("ascii")
def stop(signum, frame):
    order = os.environ.get("FAKE_ORDER_FILE")
    if order:
        with open(order, "a", encoding="utf-8") as handle:
            handle.write(KIND + "\n")
            handle.flush()
    sys.exit(0)
signal.signal(signal.SIGTERM, stop)
signal.signal(signal.SIGINT, stop)
cfg = conf(sys.argv[sys.argv.index("-c") + 1])
mode = os.environ.get("FAKE_WORLD_MODE", "ready") if KIND == "world" else "ready"
if KIND == "world" and mode == "exit":
    log_file = os.environ.get("FAKE_WORLD_LOG_FILE")
    if log_file:
        with open(log_file, "w", encoding="utf-8") as handle:
            handle.write(os.environ.get("FAKE_WORLD_LOG_TEXT", ""))
    end = int(os.environ.get("FAKE_WORLD_EXIT_SIGNAL", "0"))
    if os.environ.get("FAKE_WORLD_LATE_THREAD"):
        # Only the first thread ends now (x86-64 exit); the process follows.
        import ctypes
        threading.Thread(target=lambda: (
            time.sleep(1), os.kill(os.getpid(), end))).start()
        ctypes.CDLL(None).syscall(60, 0)
    if end:
        os.kill(os.getpid(), end)
    sys.exit(3)
if KIND == "world" and mode == "exit_once":
    marker = os.environ.get("FAKE_WORLD_ONCE_FILE")
    if marker and not os.path.exists(marker):
        open(marker, "w", encoding="utf-8").write("1")
        sys.exit(4)
stale_ready = False
if KIND == "world" and mode == "stale_ready_once":
    marker = os.environ.get("FAKE_WORLD_ONCE_FILE")
    if marker and not os.path.exists(marker):
        open(marker, "w", encoding="utf-8").write("1")
    else:
        stale_ready = True
port = int(cfg["RealmServerPort" if KIND == "auth" else "WorldServerPort"])
proof_fd = int(os.environ["LOA_LISTENER_PROOF_FD"])
if os.environ.get("LOA_SUPERVISED_LISTENERS") != "1":
    sys.exit(20)
if os.environ.get("LOA_LISTENER_ROLE") != KIND:
    sys.exit(21)
if int(os.environ.get("LOA_LISTENER_PORT", "0")) != port:
    sys.exit(22)
generation = os.environ["LOA_LISTENER_GENERATION"]
challenge = os.environ["LOA_LISTENER_CHALLENGE"]
listener_mode = os.environ.get("FAKE_" + KIND.upper() + "_LISTENER_MODE",
                              os.environ.get("FAKE_LISTENER_MODE", ""))
if KIND == "world":
    delay = float(os.environ.get("FAKE_WORLD_START_DELAY", "0"))
    if mode == "exit_delayed":
        time.sleep(delay)
        sys.exit(3)
    loading = os.environ.get("FAKE_WORLD_LOADING", "")
    until = time.time() + delay
    while loading and time.time() < until:
        if loading == "work":
            sum(range(20000))
            continue
        with open(os.path.join(cfg["LogsDir"], "Server.log"), "a",
                  encoding="utf-8") as handle:
            handle.write("Loading Item set names...\n>> Loaded 5 things\n"
                         "Loading /secret/path...\n")
        time.sleep(0.5)
    if delay > 0:
        time.sleep(max(0.0, until - time.time()))
chan = socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET, fileno=proof_fd)
chan.setsockopt(socket.SOL_SOCKET, socket.SO_PASSCRED, 1)
data, anc, flags, addr = chan.recvmsg(88, socket.CMSG_SPACE(4) + socket.CMSG_SPACE(12),
                                     socket.MSG_CMSG_CLOEXEC)
typ, role, frame_port, frame_generation, frame_challenge = parse_frame(data)
if typ != 1 or role != ROLE or frame_port != port or frame_generation != generation or frame_challenge != challenge:
    sys.exit(23)
fds = []
creds = None
for level, ctype, cdata in anc:
    if level == socket.SOL_SOCKET and ctype == socket.SCM_RIGHTS:
        fds.extend(struct.unpack("<" + "i" * (len(cdata) // 4), cdata))
    elif level == socket.SOL_SOCKET and ctype == socket.SCM_CREDENTIALS:
        creds = struct.unpack("3i", cdata[:12])
if len(fds) != 1 or creds is None or creds[0] != os.getppid() or creds[1] != os.getuid() or creds[2] != os.getgid():
    sys.exit(24)
listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM, fileno=fds[0])
def send_proof(nonce, frame_port=None, frame_role=None, frame_generation=None, extra_fd=False):
    frame = build_frame(2, frame_role or ROLE, frame_port or port,
                        frame_generation or generation, nonce)
    fds = [listener.fileno()] + ([listener.fileno()] if extra_fd else [])
    ancdata = [
        (socket.SOL_SOCKET, socket.SCM_RIGHTS, array.array("i", fds).tobytes()),
        (socket.SOL_SOCKET, socket.SCM_CREDENTIALS,
         struct.pack("3i", os.getpid(), os.getuid(), os.getgid())),
    ]
    chan.sendmsg([frame], ancdata)
initial_port = port
initial_role = ROLE
initial_generation = generation
extra_fd = False
if listener_mode == "wrong_port":
    initial_port = port + 1
elif listener_mode == "wrong_role":
    initial_role = 3 - ROLE
elif listener_mode == "stale_generation":
    initial_generation = "0" * 32
elif listener_mode == "extra_fd":
    extra_fd = True
send_proof(challenge, initial_port, initial_role, initial_generation, extra_fd)
if listener_mode == "close_proof_later":
    def drop_channel():
        time.sleep(1.5)
        try:
            chan.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
    threading.Thread(target=drop_channel, daemon=True).start()
def serve():
    while True:
        try:
            data, anc, flags, addr = chan.recvmsg(
                88, socket.CMSG_SPACE(4) + socket.CMSG_SPACE(12), socket.MSG_CMSG_CLOEXEC)
        except OSError:
            break
        if not data:
            break
        try:
            typ, role, frame_port, frame_generation, nonce = parse_frame(data)
        except Exception:
            break
        if typ != 3 or role != ROLE or frame_port != port or frame_generation != generation:
            break
        try:
            if listener_mode == "bad_verify":
                send_proof("0" * 32)
            elif listener_mode == "ignore_verify":
                pass
            else:
                send_proof(nonce)
        except OSError:
            break
threading.Thread(target=serve, daemon=True).start()
extra_result = os.environ.get("FAKE_EXTRA_LISTENER_RESULT")
if extra_result:
    result = "allowed"
    extra_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        extra_sock.bind(("127.0.0.1", 0))
        extra_sock.listen(1)
    except OSError as exc:
        result = "blocked:" + str(exc.errno)
    finally:
        extra_sock.close()
    with open(extra_result, "a", encoding="utf-8") as handle:
        handle.write(KIND + ":" + result + "\n")
        handle.flush()
open(cfg["PidFile"], "w", encoding="utf-8").write(str(os.getpid()))
if KIND == "world":
    log_dir = cfg["LogsDir"]
    os.makedirs(log_dir, exist_ok=True)
    line = "Load playerbots failed\n" if mode == "playerbots_fail" else (
        "" if mode == "no_marker" or stale_ready else "World initialized in 1 ms\n")
    if line:
        with open(os.path.join(log_dir, "Server.log"), "a", encoding="utf-8") as handle:
            handle.write(line)
            handle.flush()
    if mode == "stale_ready_once" and not stale_ready:
        time.sleep(0.5)
        sys.exit(5)
while True:
    time.sleep(0.1)
'''.replace("__KIND__", kind)
    path.write_text(body, encoding="utf-8")
    path.chmod(0o755)

def init_stack(init_module, init_binary, root, runtime, auth_port, world_port):
    for name in ("run", "tmp", "log", "config", "dbdata"):
        path = root / name
        path.mkdir()
        path.chmod(0o700)
    cmd = init_module.init_args(init_binary, runtime, root, engine=DEFAULT_ENGINE,
                                client=DEFAULT_CLIENT)
    cmd += ["--auth-port", str(auth_port), "--world-port", str(world_port)]
    proc = run_capture(cmd, timeout=150)
    check(proc.returncode == 0, f"INIT_FAILED {proc.stdout[-300:]} {proc.stderr[-400:]}")


def runtime_args(binary, root, engine, auth_bin, world_bin, auth_port, world_port,
                 startup_timeout=10, restart_attempts=0, restart_backoff=1,
                 shutdown_timeout=5, extras=None):
    args = [
        str(binary), "run",
        "--config-dir", str(root / "config"),
        "--db-data-dir", str(root / "dbdata"),
        "--run-dir", str(root / "run"),
        "--log-dir", str(root / "log"),
        "--game-data-dir", str(root / "game-data"),
        "--game-manifest", str(root / "config/game-data-manifest.json"),
        "--socket", str(root / "run/db.sock"),
        "--mariadbd", str(engine),
        "--authserver", str(auth_bin),
        "--worldserver", str(world_bin),
        "--auth-port", str(auth_port),
        "--world-port", str(world_port),
        "--startup-timeout", str(startup_timeout),
        "--shutdown-timeout", str(shutdown_timeout),
        "--restart-attempts", str(restart_attempts),
        "--restart-backoff", str(restart_backoff),
    ]
    if extras:
        args.extend(extras)
    return args


def make_game_data(root, manifest_module, placeholder_map=False):
    data = root / "game-data"
    if data.exists() or data.is_symlink():
        if data.is_symlink():
            data.unlink()
        else:
            shutil.rmtree(data)
    for name in ("dbc", "maps", "vmaps", "mmaps", "cameras"):
        (data / name).mkdir(parents=True, exist_ok=True)
    (data / "dbc/sample.dbc").write_bytes(struct.pack("<4sIIII", b"WDBC", 0, 1, 4, 0))
    map_bytes = (b"\0" * 256 if placeholder_map
                 else struct.pack("<4s10I", b"MAPS", 10, 18414, 0, 0, 0, 0, 0, 0, 0, 0))
    (data / "maps/0001_01_01.map").write_bytes(map_bytes)
    (data / "vmaps/0001.vmtile").write_bytes(b"vmap")
    (data / "mmaps/0001.mmtile").write_bytes(b"mmap")
    (data / "cameras/0001.cam").write_bytes(b"cam")
    if not placeholder_map:
        inventory = root / "inventory.json"
        inventory.write_text(json.dumps({
            "schema": "loa-terrain-expected/v1",
            "tiles": ["maps/0001_01_01.map"],
        }, indent=2) + "\n", encoding="utf-8")
        proc = run_capture([sys.executable, str(TERRAIN_TOOL), "--root", str(data),
                            "--inventory", str(inventory),
                            "--output", str(data / "dbc/terrain-coverage.json")], timeout=60)
        check(proc.returncode == 0, f"TERRAIN_FIXTURE_FAILED {proc.stderr!r}")
    manifest = manifest_module.create_manifest(
        data, 18414, "enUS", {"source": "synthetic-fixture"})
    manifest_path = root / "config/game-data-manifest.json"
    manifest_path.write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    manifest_path.chmod(0o600)
    marker = {
        "schema": "loa-game-data-staged/v1",
        "manifest_sha256": manifest_module.manifest_digest(manifest),
        "build": 18414,
        "locale": "enUS",
        "files": len(manifest["files"]),
    }
    (data / ".loa-game-data-staged.json").write_text(
        json.dumps(marker, sort_keys=True, separators=(",", ":")) + "\n",
        encoding="utf-8")
    return data, manifest_path


def wait_state(root, expected, proc, timeout=15):
    state_path = root / "run/runtime.state"
    deadline = time.time() + timeout
    while time.time() < deadline:
        values = parse_kv(state_path)
        if values.get("state") == expected:
            if expected == "running" and values.get("supervisor_pid") != str(proc.pid):
                time.sleep(0.1)
                continue
            return values
        if proc.poll() is not None:
            out, err = proc.communicate(timeout=5)
            raise CheckFailure(f"RUNTIME_EXITED_EARLY rc={proc.returncode} "
                               f"out={out[-300:]!r} err={err[-300:]!r}")
        time.sleep(0.1)
    raise CheckFailure(f"STATE_TIMEOUT expected={expected} state={parse_kv(state_path)}")


def start_and_wait(binary, root, engine, auth_bin, world_bin, auth_port, world_port,
                   env=None, startup_timeout=10, restart_attempts=0,
                   restart_backoff=1, shutdown_timeout=5, extras=None):
    run_env = os.environ.copy()
    if env:
        run_env.update(env)
    proc = subprocess.Popen(
        runtime_args(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, startup_timeout,
                     restart_attempts=restart_attempts,
                     restart_backoff=restart_backoff,
                     shutdown_timeout=shutdown_timeout, extras=extras),
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=run_env,
        start_new_session=True)
    state = wait_state(root, "running", proc, timeout=startup_timeout + 8)
    return proc, state


def stop_runtime(binary, root):
    stop = run_capture([
        str(binary), "stop", "--run-dir", str(root / "run"),
        "--shutdown-timeout", "5",
    ], timeout=25)
    check(stop.returncode == 0, f"STOP_COMMAND_FAILED {stop.stderr}")
    check("COMPANION_RUNTIME_STOPPED" in stop.stdout, f"STOP_MARKER {stop.stdout!r}")


def status_runtime(binary, root):
    proc = run_capture([str(binary), "status", "--run-dir", str(root / "run")],
                       timeout=10)
    check(proc.returncode == 0, f"STATUS_FAILED {proc.stderr}")
    return proc.stdout.strip()


def run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, expected_code, env=None, startup_timeout=10,
                     restart_attempts=0, restart_backoff=1,
                     shutdown_timeout=5, extras=None):
    run_env = os.environ.copy()
    if env:
        run_env.update(env)
    proc = run_capture(runtime_args(binary, root, engine, auth_bin, world_bin,
                                    auth_port, world_port, startup_timeout,
                                    restart_attempts=restart_attempts,
                                    restart_backoff=restart_backoff,
                                    shutdown_timeout=shutdown_timeout,
                                    extras=extras),
                       timeout=startup_timeout + 15 + restart_attempts *
                       restart_backoff, env=run_env)
    check(proc.returncode == 1, f"EXPECTED_FAILURE {expected_code} rc={proc.returncode} "
                                f"out={proc.stdout[-300:]!r} err={proc.stderr[-300:]!r}")
    check(f"code={expected_code}" in proc.stderr,
          f"WRONG_ERROR expected={expected_code} stderr={proc.stderr!r}")
    return proc


def verify_listener_protocol_validation(root):
    source = root / "listener_protocol_test.cpp"
    binary = root / "listener_protocol_test"
    source.write_text(r"""
#include "SupervisedListenerProtocol.h"
#include "companion_lan.hpp"
#include "companion_listener_errors.hpp"
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <string>
#include <sys/socket.h>
#include <sys/un.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <unistd.h>

static int expect(bool condition, const char* label, const std::string& error)
{
    if (!condition)
        std::fprintf(stderr, "%s error=%s\n", label, error.c_str());
    return condition ? 0 : 1;
}

static int count_open_fds()
{
    DIR* dir = ::opendir("/proc/self/fd");
    if (!dir)
        return -1;
    int count = 0;
    while (::readdir(dir))
        ++count;
    ::closedir(dir);
    return count;
}

static bool send_test_frame(int fd, loa_listener::Frame const& frame,
                            int const* rights, int count)
{
    msghdr msg {};
    iovec iov {};
    iov.iov_base = const_cast<loa_listener::Frame*>(&frame);
    iov.iov_len = sizeof(frame);
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int) * 4)] {};
    if (count > 0)
    {
        msg.msg_control = control;
        msg.msg_controllen = CMSG_SPACE(sizeof(int) * static_cast<size_t>(count));
        cmsghdr* cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(int) * static_cast<size_t>(count));
        std::memcpy(CMSG_DATA(cmsg), rights,
                    sizeof(int) * static_cast<size_t>(count));
    }
    return ::sendmsg(fd, &msg, MSG_NOSIGNAL) ==
           static_cast<ssize_t>(sizeof(frame));
}

static int make_tcp4(uint32_t addr, bool listen_it, bool reuse_port, uint16_t* out_port)
{
    int fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, IPPROTO_TCP);
    if (fd < 0)
        return -1;
#ifdef SO_REUSEPORT
    if (reuse_port)
    {
        int one = 1;
        if (::setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &one, sizeof(one)) != 0)
        {
            ::close(fd);
            return -1;
        }
    }
#endif
    sockaddr_in sa {};
    sa.sin_family = AF_INET;
    sa.sin_port = 0;
    sa.sin_addr.s_addr = htonl(addr);
    if (::bind(fd, reinterpret_cast<sockaddr*>(&sa), sizeof(sa)) != 0)
    {
        ::close(fd);
        return -1;
    }
    if (listen_it && ::listen(fd, 4) != 0)
    {
        ::close(fd);
        return -1;
    }
    socklen_t len = sizeof(sa);
    if (::getsockname(fd, reinterpret_cast<sockaddr*>(&sa), &len) != 0)
    {
        ::close(fd);
        return -1;
    }
    *out_port = ntohs(sa.sin_port);
    return fd;
}

int main(int argc, char** argv)
{
    if (argc != 2)
        return 2;
    std::string err;
    loa_listener::SocketIdentity id1, id2;
    uint16_t port = 0;
    int valid = make_tcp4(INADDR_LOOPBACK, true, false, &port);
    if (valid < 0)
        return 3;
    if (expect(loa_listener::ValidateListenerFd(valid, "127.0.0.1", port, &id1, err) &&
               loa_listener::ValidateListenerFd(valid, "127.0.0.1", port, &id2, err) &&
               loa_listener::SameIdentity(id1, id2), "valid", err))
        return 4;
    if (expect(!loa_listener::ValidateListenerFd(valid, "127.0.0.1", uint16_t(port + 1), nullptr, err) &&
               err == "WRONG_PORT", "wrong_port", err))
        return 5;
    ::close(valid);

    uint16_t wildcard_port = 0;
    int wildcard = make_tcp4(INADDR_ANY, true, false, &wildcard_port);
    if (wildcard < 0)
        return 6;
    if (expect(!loa_listener::ValidateListenerFd(wildcard, "127.0.0.1", wildcard_port, nullptr, err) &&
               err == "NON_LOOPBACK_BIND", "wildcard", err))
        return 7;
    ::close(wildcard);

    uint16_t unlistened_port = 0;
    int unlistened = make_tcp4(INADDR_LOOPBACK, false, false, &unlistened_port);
    if (unlistened < 0)
        return 8;
    if (expect(!loa_listener::ValidateListenerFd(unlistened, "127.0.0.1", unlistened_port, nullptr, err) &&
               err == "NOT_LISTENING", "unlistened", err))
        return 9;
    ::close(unlistened);

    int udp = ::socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, IPPROTO_UDP);
    if (udp < 0)
        return 10;
    sockaddr_in udp_addr {};
    udp_addr.sin_family = AF_INET;
    udp_addr.sin_port = 0;
    udp_addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (::bind(udp, reinterpret_cast<sockaddr*>(&udp_addr), sizeof(udp_addr)) != 0)
        return 11;
    socklen_t udp_len = sizeof(udp_addr);
    ::getsockname(udp, reinterpret_cast<sockaddr*>(&udp_addr), &udp_len);
    uint16_t udp_port = ntohs(udp_addr.sin_port);
    if (expect(!loa_listener::ValidateListenerFd(udp, "127.0.0.1", udp_port, nullptr, err) &&
               err == "NOT_STREAM", "udp", err))
        return 12;
    ::close(udp);

    std::string unix_path = std::string(argv[1]) + "/listener-test.sock";
    int unix_fd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (unix_fd < 0)
        return 13;
    sockaddr_un unix_addr {};
    unix_addr.sun_family = AF_UNIX;
    std::strncpy(unix_addr.sun_path, unix_path.c_str(), sizeof(unix_addr.sun_path) - 1);
    ::unlink(unix_path.c_str());
    if (::bind(unix_fd, reinterpret_cast<sockaddr*>(&unix_addr), sizeof(unix_addr)) != 0 ||
        ::listen(unix_fd, 4) != 0)
        return 14;
    if (expect(!loa_listener::ValidateListenerFd(unix_fd, "127.0.0.1", port, nullptr, err) &&
               err == "NOT_TCP_AF_INET", "unix", err))
        return 15;
    ::close(unix_fd);
    ::unlink(unix_path.c_str());

    int v6 = ::socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, IPPROTO_TCP);
    if (v6 < 0)
        return 16;
    sockaddr_in6 v6_addr {};
    v6_addr.sin6_family = AF_INET6;
    v6_addr.sin6_port = 0;
    v6_addr.sin6_addr = in6addr_loopback;
    if (::bind(v6, reinterpret_cast<sockaddr*>(&v6_addr), sizeof(v6_addr)) != 0 ||
        ::listen(v6, 4) != 0)
        return 17;
    socklen_t v6_len = sizeof(v6_addr);
    ::getsockname(v6, reinterpret_cast<sockaddr*>(&v6_addr), &v6_len);
    uint16_t v6_port = ntohs(v6_addr.sin6_port);
    if (expect(!loa_listener::ValidateListenerFd(v6, "127.0.0.1", v6_port, nullptr, err) &&
               err == "NOT_TCP_AF_INET", "ipv6", err))
        return 18;
    ::close(v6);

#ifdef SO_REUSEPORT
    uint16_t reuse_port = 0;
    int reuse = make_tcp4(INADDR_LOOPBACK, true, true, &reuse_port);
    if (reuse >= 0)
    {
        if (expect(!loa_listener::ValidateListenerFd(reuse, "127.0.0.1", reuse_port, nullptr, err) &&
                   err == "REUSEPORT_SET", "reuseport", err))
            return 19;
        ::close(reuse);
    }
#endif

    int seq_fd[2] = {-1, -1};
    if (::socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, seq_fd) != 0)
        return 20;
    if (!loa_listener::EnablePassCred(seq_fd[0]))
        return 21;
    int source_fd = ::open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (source_fd < 0)
        return 22;
    loa_listener::Frame sent {};
    loa_listener::FillFrame(sent, loa_listener::MsgAdopt, loa_listener::RoleAuth,
                            43924, std::string(32, 'a'), std::string(32, 'b'));
    int baseline_fds = count_open_fds();
    int two[2] = {source_fd, source_fd};
    if (!send_test_frame(seq_fd[1], sent, two, 2))
        return 23;
    loa_listener::Frame received {};
    int received_fd = -1;
    loa_listener::PeerCred peer;
    bool ok = loa_listener::RecvFrame(seq_fd[0], received, received_fd, peer, true,
                                      500, err);
    if (expect(!ok && err == "BAD_RIGHTS_COUNT" && received_fd == -1 &&
               count_open_fds() == baseline_fds, "rights_count_cleanup", err))
        return 24;
    int three[3] = {source_fd, source_fd, source_fd};
    if (!send_test_frame(seq_fd[1], sent, three, 3))
        return 25;
    ok = loa_listener::RecvFrame(seq_fd[0], received, received_fd, peer, true,
                                 500, err);
    if (expect(!ok &&
               (err == "CONTROL_TRUNCATED" || err == "BAD_RIGHTS_COUNT") &&
               received_fd == -1 && count_open_fds() == baseline_fds,
               "control_trunc_cleanup", err))
        return 26;
    int one[1] = {source_fd};
    if (!send_test_frame(seq_fd[1], sent, one, 1))
        return 27;
    ok = loa_listener::RecvFrame(seq_fd[0], received, received_fd, peer, false,
                                 500, err);
    if (expect(!ok && err == "UNEXPECTED_LISTENER_FD" && received_fd == -1 &&
               count_open_fds() == baseline_fds, "unexpected_fd_cleanup", err))
        return 28;
    ::close(source_fd);
    ::close(seq_fd[0]);
    ::close(seq_fd[1]);

    int pair_fd[2] = {-1, -1};
    if (::socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, pair_fd) != 0)
        return 20;
    char byte = 'x';
    if (::write(pair_fd[1], &byte, 1) != 1)
        return 21;
    ::close(pair_fd[1]);
    if (!loa_listener::WaitFd(pair_fd[0], POLLIN, 500))
    {
        std::fprintf(stderr, "waitfd_hup_data\n");
        return 22;
    }
    ::close(pair_fd[0]);
    if (loa_listener_errors::failure_code("AUTH", "LISTENER_SOCKET_FAILED") !=
            "AUTH_LISTENER_SOCKET_FAILED" ||
        loa_listener_errors::failure_code("WORLD", "LISTENER_OPTION_FAILED") !=
            "WORLD_LISTENER_OPTION_FAILED" ||
        loa_listener_errors::failure_code("AUTH", "LISTENER_BIND_FAILED") !=
            "AUTH_LISTENER_BIND_FAILED" ||
        loa_listener_errors::failure_code("WORLD", "LISTENER_LISTEN_FAILED") !=
            "WORLD_LISTENER_LISTEN_FAILED" ||
        loa_listener_errors::failure_code("WORLD", "NOT_TCP_AF_INET") !=
            "WORLD_LISTENER_NOT_TCP_AF_INET" ||
        loa_listener_errors::failure_code("AUTH", "NON_LOOPBACK_BIND") !=
            "AUTH_LISTENER_NON_LOOPBACK_BIND" ||
        loa_listener_errors::failure_code("AUTH", "LISTENER_ADDRESS_MISSING") !=
            "AUTH_LISTENER_ADDRESS_MISSING" ||
        loa_listener_errors::failure_code("WORLD", "WRONG_BOUND_ADDRESS") !=
            "WORLD_LISTENER_WRONG_BOUND_ADDRESS" ||
        loa_listener_errors::failure_code("AUTH", "/secret/path\nCODE") !=
            "AUTH_LISTENER_BIND_FAILED")
    {
        std::fprintf(stderr, "listener_failure_code_map\n");
        return 29;
    }

    // One exact private address, in one spelling.
    for (char const* good : {"127.0.0.1", "10.0.0.1", "10.255.255.254",
                             "172.16.0.1", "172.31.9.9", "192.168.1.20"})
    {
        in_addr address {};
        if (!loa_listener::ParseListenerAddress(good, address) ||
            address.s_addr != ::inet_addr(good))
        {
            std::fprintf(stderr, "address_refused %s\n", good);
            return 30;
        }
    }
    for (std::string const& bad : {std::string("0.0.0.0"), std::string(""),
             std::string("8.8.8.8"), std::string("172.15.0.1"),
             std::string("172.32.0.1"), std::string("192.169.1.1"),
             std::string("100.64.0.1"), std::string("169.254.1.1"),
             std::string("127.0.0.3"), std::string("224.0.0.1"),
             std::string("255.255.255.255"), std::string("192.168.1"),
             std::string("192.168.01.1"), std::string("192.168.1.256"),
             std::string("192.168.1.1 "), std::string("::1"),
             std::string("localhost"), std::string("192.168.1.1\0x", 13)})
    {
        in_addr address {};
        if (loa_listener::ParseListenerAddress(bad, address) ||
            address.s_addr != 0)
        {
            std::fprintf(stderr, "address_accepted %s\n", bad.c_str());
            return 31;
        }
    }
    uint16_t lan_port = 0;
    int lan = make_tcp4(INADDR_LOOPBACK + 1, true, false, &lan_port);
    int local = make_tcp4(INADDR_LOOPBACK, true, false, &port);
    int any = make_tcp4(INADDR_ANY, true, false, &wildcard_port);
    if (lan < 0 || local < 0 || any < 0)
        return 32;
    err.clear();
    if (expect(loa_listener::ValidateListenerFd(lan, "127.0.0.2", lan_port, nullptr, err) &&
               !loa_listener::ValidateListenerFd(lan, "127.0.0.1", lan_port, nullptr, err) &&
               err == "NON_LOOPBACK_BIND" &&
               !loa_listener::ValidateListenerFd(local, "127.0.0.2", port, nullptr, err) &&
               err == "WRONG_BOUND_ADDRESS" &&
               !loa_listener::ValidateListenerFd(any, "127.0.0.2", wildcard_port, nullptr, err) &&
               err == "WRONG_BOUND_ADDRESS" &&
               !loa_listener::ValidateListenerFd(any, "0.0.0.0", wildcard_port, nullptr, err) &&
               err == "BAD_EXPECTED_ADDRESS", "lan_address", err))
        return 33;
    ::close(lan);
    ::close(local);
    ::close(any);

    // Only an interface that leads into a local network.
    in_addr_t mine = ::inet_addr("192.168.1.20");
    unsigned int up = IFF_UP | IFF_BROADCAST;
    struct { char const* name; unsigned int flags; char const* result; } const
        cases[] = {
            {"wlan0", up, ""}, {"wlan1", up, ""}, {"ap0", up, ""},
            {"swlan0", up, ""}, {"eth0", up, ""}, {"rndis0", up, ""},
            {"bt-pan", up, ""}, {"wlan0", IFF_BROADCAST, "LAN_INTERFACE_REFUSED"},
            {"rmnet_data0", up, "LAN_INTERFACE_REFUSED"},
            {"ccmni0", up, "LAN_INTERFACE_REFUSED"},
            {"tun0", up | IFF_POINTOPOINT, "LAN_INTERFACE_REFUSED"},
            {"wlan0", up | IFF_POINTOPOINT, "LAN_INTERFACE_REFUSED"},
            {"wlanx", up, "LAN_INTERFACE_REFUSED"},
            {"apn0", up, "LAN_INTERFACE_REFUSED"},
            {"", up, "LAN_INTERFACE_REFUSED"},
            {"lo", up | IFF_LOOPBACK, "LAN_INTERFACE_REFUSED"}};
    for (auto const& item : cases)
    {
        std::vector<companion_lan::Interface> list = {
            {"lo", ::inet_addr("127.0.0.1"), IFF_UP | IFF_LOOPBACK},
            {item.name, mine, item.flags}};
        if (companion_lan::judge(list, mine) != item.result)
        {
            std::fprintf(stderr, "interface %s\n", item.name);
            return 34;
        }
        list.push_back({"wlan9", mine, up});
        if (companion_lan::judge(list, mine) != "LAN_ADDRESS_AMBIGUOUS" ||
            companion_lan::judge(list, ::inet_addr("192.168.1.21")) !=
                "LAN_ADDRESS_MISSING")
            return 35;
    }
    if (!companion_lan::check_address("127.0.0.1").empty() ||
        companion_lan::check_address("192.168.213.77") != "LAN_ADDRESS_MISSING" ||
        companion_lan::check_address("0.0.0.0") != "LAN_ADDRESS_INVALID")
        return 36;
    // Without flags in the list the interface itself is asked.
    unsigned int asked = companion_lan::interface_flags("lo", 0);
    if (!(asked & IFF_UP) || !(asked & IFF_LOOPBACK) ||
        companion_lan::interface_flags("lo", IFF_RUNNING) != IFF_RUNNING ||
        companion_lan::interface_flags("nothing0", 0) != 0 ||
        companion_lan::interface_flags("a-name-that-is-far-too-long", 0) != 0)
        return 37;
    std::printf("PROTOCOL_OK\n");
    return 0;
}
""", encoding="utf-8")
    compiler = shutil.which("g++") or shutil.which("c++")
    proc = run_capture([
        compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
        "-I", str(REPO / "src/server/shared/Networking"),
        "-I", str(REPO / "contrib/android/companion"),
        "-o", str(binary), str(source),
    ], timeout=300)
    check(proc.returncode == 0, f"PROTOCOL_TEST_COMPILE_FAILED {proc.stderr[-500:]}")
    run = run_capture([str(binary), str(root)], timeout=30)
    check(run.returncode == 0 and "PROTOCOL_OK" in run.stdout,
          f"PROTOCOL_TEST_FAILED rc={run.returncode} out={run.stdout} err={run.stderr}")
    emit("listener_protocol_validation=ok host_only=yes")


def query_verify(root, line):
    path = root / "run/listener-verify.sock"
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as sock:
        sock.settimeout(5)
        sock.connect(str(path))
        sock.sendall(line.encode("utf-8"))
        data = b""
        while b"\n" not in data and len(data) < 512:
            chunk = sock.recv(512)
            if not chunk:
                break
            data += chunk
        return data.decode("utf-8", errors="replace")


def verify_listener_channel_protocol(state, root, auth_port, world_port):
    token = state.get("listener_verify_token", "")
    auth_gen = state.get("auth_listener_generation", "")
    world_gen = state.get("world_listener_generation", "")
    check(len(token) == 32 and all(c in "0123456789abcdef" for c in token),
          f"VERIFY_TOKEN_BAD {state}")
    check(len(auth_gen) == 32 and len(world_gen) == 32 and auth_gen != world_gen,
          f"LISTENER_GENERATIONS_BAD {state}")
    check(state.get("auth_listener_state") == "verified" and
          state.get("world_listener_state") == "verified",
          f"LISTENER_STATE_BAD {state}")
    ports = f"{auth_port} {world_port}"
    ok = query_verify(root, f"VERIFY {token} {auth_gen} {world_gen} {ports}\n")
    check(ok == f"OK {auth_gen} {world_gen} {ports}\n", f"VERIFY_OK_BAD {ok!r}")
    bad_token = query_verify(
        root, f"VERIFY {'0' * 32} {auth_gen} {world_gen} {ports}\n")
    check(bad_token == "ERR UNAUTHORIZED\n", f"VERIFY_TOKEN_NOT_REJECTED {bad_token!r}")
    stale = query_verify(
        root, f"VERIFY {token} {'0' * 32} {world_gen} {ports}\n")
    check(stale == "ERR STALE_GENERATION\n", f"VERIFY_STALE_NOT_REJECTED {stale!r}")
    bad_port = world_port + 1 if world_port < 65535 else world_port - 1
    mismatch = query_verify(
        root, f"VERIFY {token} {auth_gen} {world_gen} {auth_port} {bad_port}\n")
    check(mismatch == "ERR LISTENER_IDENTITY_MISMATCH\n",
          f"VERIFY_PORT_MISMATCH_NOT_REJECTED {mismatch!r}")
    mismatch = query_verify(
        root, f"VERIFY {token} {auth_gen} {world_gen} {bad_port} {world_port}\n")
    check(mismatch == "ERR LISTENER_IDENTITY_MISMATCH\n",
          f"VERIFY_ROLE_PORT_MISMATCH_NOT_REJECTED {mismatch!r}")
    malformed = query_verify(root, "VERIFY nope\n")
    check(malformed == "ERR BAD_REQUEST\n", f"VERIFY_MALFORMED_NOT_REJECTED {malformed!r}")
    malformed = query_verify(root, f"VERIFY {token} {auth_gen} {world_gen}\n")
    check(malformed == "ERR BAD_REQUEST\n",
          f"VERIFY_MISSING_PORTS_NOT_REJECTED {malformed!r}")


def verify_stack(binary, init_module, root, engine, auth_bin, world_bin, auth_port,
                 world_port, order_file):
    proc, state = start_and_wait(binary, root, engine, auth_bin, world_bin,
                                 auth_port, world_port,
                                 env={"FAKE_ORDER_FILE": str(order_file)})
    status = status_runtime(binary, root)
    check("COMPANION_RUNTIME_STATUS state=running" in status, f"STATUS_NOT_RUNNING {status}")
    check("db=ready" in status and "auth=ready" in status and "world=ready" in status,
          f"STATUS_SERVICES {status}")
    check(pid_alive(int(state["supervisor_pid"]), state["supervisor_start"]),
          "SUPERVISOR_NOT_ALIVE")
    for name in ("db", "auth", "world"):
        check(pid_alive(int(state[f"{name}_pid"]), state[f"{name}_start"]),
              f"{name.upper()}_NOT_ALIVE")
    verify_listener_channel_protocol(state, root, auth_port, world_port)

    creds = parse_kv(root / "config/db-credentials")
    cnf = root / "run/check-client.cnf"
    init_module.write_client_cnf(cnf, str(root / "run/db.sock"),
                                 creds["DB_USER"], creds["DB_PASSWORD"])
    query = init_module.query(DEFAULT_CLIENT, cnf, "SELECT 1;\n")
    check(query.returncode == 0 and query.stdout.strip() == "1",
          f"RUNTIME_DB_QUERY_FAILED {query.stderr}")

    stop_runtime(binary, root)
    out, err = proc.communicate(timeout=20)
    check(proc.returncode == 0, f"RUN_STOP_RC rc={proc.returncode} err={err}")
    check("COMPANION_RUNTIME_READY" in out and "COMPANION_RUNTIME_STOPPED" in out,
          f"RUN_MARKERS out={out!r}")
    for name in ("db", "auth", "world"):
        check(wait_gone(int(state[f"{name}_pid"]), state[f"{name}_start"], timeout=8),
              f"{name.upper()}_LEFT_RUNNING")
    check(not (root / "run/db.sock").exists(), "SOCKET_NOT_CLEANED")
    check((root / "run/.mariadb.lease").exists(),
          "LEASE_FILE_REMOVED_ON_STOP")
    check(not lease_is_locked(root / "run/.mariadb.lease"),
          "LEASE_LOCKED_AFTER_STOP")
    check(not (root / "run/authserver.pid").exists(), "AUTH_PID_CLEANED")
    check(not (root / "run/worldserver.pid").exists(), "WORLD_PID_CLEANED")
    check(not (root / "run/listener-verify.sock").exists(), "VERIFY_SOCKET_NOT_CLEANED")
    final = parse_kv(root / "run/runtime.state")
    check(final.get("state") == "stopped", f"FINAL_STATE {final}")
    order = order_file.read_text(encoding="utf-8").splitlines()
    check("world" in order and "auth" in order and
          order.index("world") < order.index("auth"), f"STOP_ORDER {order}")
    emit("stack_ready_status_db_query_stop_order=ok host_only=yes")

    proc, state2 = start_and_wait(binary, root, engine, auth_bin, world_bin,
                                  auth_port, world_port)
    check(state2.get("auth_listener_generation") != state.get("auth_listener_generation") and
          state2.get("world_listener_generation") != state.get("world_listener_generation") and
          state2.get("listener_verify_token") != state.get("listener_verify_token"),
          "LISTENER_GENERATION_NOT_FRESH")
    verify_listener_channel_protocol(state2, root, auth_port, world_port)
    stop_runtime(binary, root)
    proc.communicate(timeout=20)
    check(proc.returncode == 0, "RESTART_AFTER_STOP_FAILED")
    emit("restart_after_stopped_state=ok host_only=yes")

    order_file.write_text("", encoding="utf-8")
    proc, state = start_and_wait(binary, root, engine, auth_bin, world_bin,
                                 auth_port, world_port,
                                 env={"FAKE_ORDER_FILE": str(order_file)})
    children = {name: (int(state[f"{name}_pid"]), state[f"{name}_start"])
                for name in ("db", "auth", "world")}
    sup_pid = int(state["supervisor_pid"])
    os.kill(sup_pid, signal.SIGKILL)
    proc.communicate(timeout=15)
    for name, (pid, start) in children.items():
        check(wait_gone(pid, start, timeout=10), f"ORPHAN_NOT_TERMINATED {name}")
    check("state=stale" in status_runtime(binary, root), "STALE_STATUS_NOT_REPORTED")
    emit("supervisor_kill_pdeathsig_cleanup=ok host_only=yes")
    proc, state = start_and_wait(binary, root, engine, auth_bin, world_bin,
                                 auth_port, world_port)
    stop_runtime(binary, root)
    proc.communicate(timeout=20)
    check(proc.returncode == 0, "STALE_RECOVERY_RESTART_FAILED")
    emit("stale_state_recovery_restart=ok host_only=yes")


def runtime_fd_targets(pid):
    targets = []
    fd_dir = Path(f"/proc/{pid}/fd")
    try:
        entries = list(fd_dir.iterdir())
    except OSError:
        return targets
    for entry in entries:
        try:
            targets.append(os.readlink(entry))
        except OSError:
            pass
    return targets


def lease_is_locked(path):
    fd = os.open(path, os.O_RDWR)
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return True
        fcntl.flock(fd, fcntl.LOCK_UN)
        return False
    finally:
        os.close(fd)


def wait_lease_unlocked(path, timeout=10):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if not lease_is_locked(path):
            return True
        time.sleep(0.1)
    return not lease_is_locked(path)


def verify_unlink_hook_contract(root, init_module):
    support = init_module.load_lease_hook_support()
    contract_root = root / "unlink-hook-contract"
    contract_root.mkdir(mode=0o700, exist_ok=True)
    hook, detail = support.build_hook(contract_root)
    check(hook is not None, f"UNLINK_HOOK_BUILD_FAILED {detail}")
    probe, detail = support.build_unlink_probe(contract_root)
    check(probe is not None, f"UNLINK_PROBE_BUILD_FAILED {detail}")
    modes = (
        ("plain", "unlink"),
        ("at_cwd", "unlinkat_cwd"),
        ("at_dirfd", "unlinkat_dirfd"),
    )
    for name, mode in modes:
        target = contract_root / f"target-{name}"
        target.write_text("remove\n", encoding="utf-8")
        ready = contract_root / f"ready-{name}"
        go = contract_root / f"go-{name}"
        timed_out = contract_root / f"timeout-{name}"
        for path in (ready, go, timed_out):
            path.unlink(missing_ok=True)
        if mode == "unlinkat_dirfd":
            command = [str(probe), mode, str(contract_root), target.name]
        else:
            command = [str(probe), mode, str(target)]
        env = os.environ.copy()
        env["LD_PRELOAD"] = str(hook)
        env["LOA_UNLINK_INTERLEAVE_PATH"] = str(target.resolve())
        env["LOA_UNLINK_INTERLEAVE_READY"] = str(ready)
        env["LOA_UNLINK_INTERLEAVE_GO"] = str(go)
        env["LOA_UNLINK_INTERLEAVE_TIMEOUT"] = str(timed_out)
        proc = subprocess.Popen(
            command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
            env=env, start_new_session=True)
        try:
            reached = support.wait_marker(ready, timeout=10, proc=proc)
            if not reached:
                snapshot = (
                    f"ready={ready.exists()} go={go.exists()} "
                    f"timeout={timed_out.exists()} target={target.exists()} "
                    f"rc={proc.returncode}")
                out, err = support.reap_process(proc)
                check(False, f"UNLINK_HOOK_NOT_REACHED {name} {snapshot} "
                             f"out={(out or '')[-200:]!r} "
                             f"err={(err or '')[-200:]!r}")
            check(not timed_out.exists(), f"UNLINK_HOOK_TIMEOUT {name}")
            check(target.exists(),
                  f"UNLINK_HOOK_REMOVED_BEFORE_GO {name}")
            go.write_text("go\n", encoding="utf-8")
            try:
                out, err = proc.communicate(timeout=10)
            except subprocess.TimeoutExpired as exc:
                snapshot = (
                    f"ready={ready.exists()} go={go.exists()} "
                    f"timeout={timed_out.exists()} target={target.exists()}")
                out, err = support.reap_process(proc)
                check(False, f"UNLINK_HOOK_RELEASE_TIMEOUT {name} {snapshot} "
                             f"err={(getattr(exc, 'stderr', '') or '')[-200:]!r}")
            check(proc.returncode == 0,
                  f"UNLINK_HOOK_PROBE_FAILED {name} rc={proc.returncode} "
                  f"err={err[-200:]!r}")
            check(not target.exists(), f"UNLINK_HOOK_TARGET_REMAINS {name}")
            check(not timed_out.exists(), f"UNLINK_HOOK_TIMEOUT {name}")
        finally:
            try:
                support.reap_process(proc)
            finally:
                target.unlink(missing_ok=True)
                for path in (ready, go, timed_out):
                    path.unlink(missing_ok=True)
    record_case("unlink_hook_plain_and_relative_coverage")


def verify_wrapper_contract(root, init_module):
    support = init_module.load_lease_hook_support()
    contract_root = root / "wrapper-contract"
    contract_root.mkdir(mode=0o700, exist_ok=True)
    probe = contract_root / "probe_engine.py"
    probe.write_text(
        f"#!{sys.executable}\n"
        "import json, os, sys\n"
        "with open(os.environ['LOA_WRAPPER_PROBE_OUT'], 'w', "
        "encoding='utf-8') as handle:\n"
        "    json.dump({'pid': os.getpid(), 'argv': sys.argv[1:]}, handle)\n"
        "sys.exit(int(os.environ.get('LOA_WRAPPER_PROBE_EXIT', '0')))\n",
        encoding="utf-8")
    probe.chmod(0o755)
    wrapper = support.build_engine_wrapper(
        contract_root, probe, name="contract-engine-wrapper.sh")
    marker = contract_root / "engine-marker"
    probe_out = contract_root / "probe-output.json"
    args = ["first arg", "", "quote'\"", "--flag=two words", "unicode-é"]
    env = os.environ.copy()
    env["LOA_TEST_ENGINE_MARKER"] = str(marker)
    env["LOA_TEST_ENGINE_PHASE"] = "wrapper_contract"
    env["LOA_WRAPPER_PROBE_OUT"] = str(probe_out)
    env["LOA_WRAPPER_PROBE_EXIT"] = "7"
    proc = subprocess.Popen(
        [str(wrapper)] + args, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        text=True, env=env, start_new_session=True)
    try:
        try:
            out, err = proc.communicate(timeout=15)
        except subprocess.TimeoutExpired as exc:
            out, err = support.reap_process(proc)
            check(False, f"WRAPPER_CONTRACT_TIMEOUT "
                         f"err={(getattr(exc, 'stderr', '') or '')[-200:]!r}")
        check(proc.returncode == 7,
              f"WRAPPER_CONTRACT_STATUS rc={proc.returncode} err={err[-200:]!r}")
        probe_data = json.loads(probe_out.read_text(encoding="utf-8"))
        check(probe_data.get("pid") == proc.pid,
              f"WRAPPER_CONTRACT_EXEC_PID {probe_data.get('pid')} != {proc.pid}")
        check(probe_data.get("argv") == args,
              f"WRAPPER_CONTRACT_ARGV {probe_data.get('argv')!r}")
        records = support.wrapper_records(marker, "wrapper_contract")
        check(len(records) == 1,
              f"WRAPPER_CONTRACT_RECORD_COUNT {len(records)}")
        check(records[0].get("pid") == proc.pid and
              records[0].get("args") == args,
              f"WRAPPER_CONTRACT_RECORD {records[0]!r}")
        check(support.marker_has_line(marker, "engine"),
              "WRAPPER_CONTRACT_ENGINE_MARKER_MISSING")
    finally:
        support.reap_process(proc)

    env2 = env.copy()
    env2["LOA_TEST_ENGINE_PHASE"] = "wrapper_contract_empty"
    env2["LOA_WRAPPER_PROBE_EXIT"] = "0"
    proc2 = subprocess.Popen(
        [str(wrapper)], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        text=True, env=env2, start_new_session=True)
    try:
        try:
            out, err = proc2.communicate(timeout=15)
        except subprocess.TimeoutExpired as exc:
            out, err = support.reap_process(proc2)
            check(False, f"WRAPPER_CONTRACT_EMPTY_TIMEOUT "
                         f"err={(getattr(exc, 'stderr', '') or '')[-200:]!r}")
        check(proc2.returncode == 0,
              f"WRAPPER_CONTRACT_EMPTY_STATUS rc={proc2.returncode} "
              f"err={err[-200:]!r}")
        probe_data2 = json.loads(probe_out.read_text(encoding="utf-8"))
        check(probe_data2.get("pid") == proc2.pid and
              probe_data2.get("argv") == [],
              f"WRAPPER_CONTRACT_EMPTY_PROBE {probe_data2!r}")
        all_records = support.wrapper_records(marker)
        check(len(all_records) == 2,
              f"WRAPPER_CONTRACT_TOTAL_COUNT {len(all_records)}")
        empty = support.wrapper_records(marker, "wrapper_contract_empty")
        check(len(empty) == 1 and empty[0].get("args") == [] and
              empty[0].get("pid") == proc2.pid,
              f"WRAPPER_CONTRACT_EMPTY_RECORD {empty!r}")
    finally:
        support.reap_process(proc2)
    record_case("engine_wrapper_argv_and_status_contract")


def verify_engine_gate_contract(root, init_module):
    support = init_module.load_lease_hook_support()
    contract_root = root / "engine-gate-contract"
    contract_root.mkdir(mode=0o700, exist_ok=True)
    gate, detail = support.build_engine_gate(contract_root)
    check(gate is not None, f"ENGINE_GATE_BUILD_FAILED {detail}")
    probe, detail = support.build_unlink_probe(contract_root)
    check(probe is not None, f"ENGINE_GATE_PROBE_BUILD_FAILED {detail}")
    match_arg = str(probe)
    launch_marker = contract_root / "launch-marker"
    ready = contract_root / "launch-ready"
    go = contract_root / "launch-go"
    timed_out = contract_root / "launch-timeout"
    env = os.environ.copy()
    env["LD_PRELOAD"] = str(gate)
    env["LOA_ENGINE_GATE_MATCH"] = match_arg
    env["LOA_ENGINE_GATE_LAUNCH_MARKER"] = str(launch_marker)
    env["LOA_ENGINE_GATE_PHASE"] = "gate_contract"
    env["LOA_ENGINE_GATE_PAUSE_READY"] = str(ready)
    env["LOA_ENGINE_GATE_PAUSE_GO"] = str(go)
    env["LOA_ENGINE_GATE_PAUSE_TIMEOUT"] = str(timed_out)
    env["LOA_ENGINE_GATE_PAUSE_ACTION"] = "exit"
    proc = subprocess.Popen(
        [str(probe), match_arg], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        text=True, env=env, start_new_session=True)
    try:
        reached = support.wait_marker(ready, timeout=10, proc=proc)
        if not reached:
            snapshot = (
                f"ready={ready.exists()} go={go.exists()} "
                f"timeout={timed_out.exists()} "
                f"launch_records={len(support.engine_launch_records(launch_marker))} "
                f"rc={proc.returncode}")
            out, err = support.reap_process(proc)
            check(False, f"ENGINE_GATE_LAUNCH_NOT_REACHED {snapshot} "
                         f"out={(out or '')[-200:]!r} "
                         f"err={(err or '')[-200:]!r}")
        records = support.engine_launch_records(launch_marker, "gate_contract")
        check(len(records) == 1 and records[0].get("pid") == proc.pid and
              records[0].get("kind") == "engine",
              f"ENGINE_GATE_LAUNCH_RECORD {records!r} pid={proc.pid}")
        go.write_text("go\n", encoding="utf-8")
        try:
            out, err = proc.communicate(timeout=10)
        except subprocess.TimeoutExpired as exc:
            out, err = support.reap_process(proc)
            check(False, f"ENGINE_GATE_LAUNCH_RELEASE_TIMEOUT "
                         f"err={(getattr(exc, 'stderr', '') or '')[-200:]!r}")
        check(proc.returncode == 0 and not timed_out.exists(),
              f"ENGINE_GATE_LAUNCH_EXIT rc={proc.returncode} "
              f"err={err[-200:]!r}")
    finally:
        support.reap_process(proc)
        for path in (ready, go, timed_out):
            path.unlink(missing_ok=True)

    target = contract_root / "engine-removed.sock"
    target.write_text("socket-placeholder\n", encoding="utf-8")
    unlink_ready = contract_root / "unlink-ready"
    unlink_go = contract_root / "unlink-go"
    unlink_timeout = contract_root / "unlink-timeout"
    unlink_env = os.environ.copy()
    unlink_env["LD_PRELOAD"] = str(gate)
    unlink_env["LOA_ENGINE_GATE_MATCH"] = match_arg
    unlink_env["LOA_ENGINE_GATE_LAUNCH_MARKER"] = str(launch_marker)
    unlink_env["LOA_ENGINE_GATE_PHASE"] = "gate_contract_unlink"
    unlink_env["LOA_ENGINE_GATE_UNLINK_PATH"] = str(target.resolve())
    unlink_env["LOA_ENGINE_GATE_UNLINK_READY"] = str(unlink_ready)
    unlink_env["LOA_ENGINE_GATE_UNLINK_GO"] = str(unlink_go)
    unlink_env["LOA_ENGINE_GATE_UNLINK_TIMEOUT"] = str(unlink_timeout)
    proc2 = subprocess.Popen(
        [str(probe), "unlink", str(target), match_arg],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        env=unlink_env, start_new_session=True)
    try:
        reached = support.wait_marker(unlink_ready, timeout=10, proc=proc2)
        if not reached:
            snapshot = (
                f"ready={unlink_ready.exists()} go={unlink_go.exists()} "
                f"timeout={unlink_timeout.exists()} target={target.exists()} "
                f"launch_records={len(support.engine_launch_records(launch_marker))} "
                f"rc={proc2.returncode}")
            out, err = support.reap_process(proc2)
            check(False, f"ENGINE_GATE_UNLINK_NOT_REACHED {snapshot} "
                         f"out={(out or '')[-200:]!r} "
                         f"err={(err or '')[-200:]!r}")
        check(not target.exists(), "ENGINE_GATE_UNLINK_NOT_REMOVED")
        records2 = support.engine_launch_records(
            launch_marker, "gate_contract_unlink")
        check(len(records2) == 1 and records2[0].get("pid") == proc2.pid,
              f"ENGINE_GATE_UNLINK_RECORD {records2!r} pid={proc2.pid}")
        unlink_go.write_text("go\n", encoding="utf-8")
        try:
            out, err = proc2.communicate(timeout=10)
        except subprocess.TimeoutExpired as exc:
            out, err = support.reap_process(proc2)
            check(False, f"ENGINE_GATE_UNLINK_RELEASE_TIMEOUT "
                         f"err={(getattr(exc, 'stderr', '') or '')[-200:]!r}")
        check(proc2.returncode == 0 and not unlink_timeout.exists(),
              f"ENGINE_GATE_UNLINK_EXIT rc={proc2.returncode} "
              f"err={err[-200:]!r}")
    finally:
        support.reap_process(proc2)
        for path in (unlink_ready, unlink_go, unlink_timeout):
            path.unlink(missing_ok=True)
        target.unlink(missing_ok=True)
    record_case("engine_gate_launch_and_after_unlink_contract")


def verify_reap_contract(root, init_module):
    support = init_module.load_lease_hook_support()
    contract_root = root / "reap-contract"
    contract_root.mkdir(mode=0o700, exist_ok=True)
    script = contract_root / "reap_child.py"
    script.write_text(
        "import os, subprocess, sys, time\n"
        "child = subprocess.Popen([sys.executable, '-c', "
        "'import time; time.sleep(30)'], start_new_session=True)\n"
        "with open(sys.argv[1], 'w', encoding='utf-8') as handle:\n"
        "    handle.write(str(child.pid))\n"
        "time.sleep(30)\n",
        encoding="utf-8")
    pid_file = contract_root / "descendant.pid"
    proc = subprocess.Popen(
        [sys.executable, str(script), str(pid_file)],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        start_new_session=True)
    child_pid = None
    try:
        deadline = time.time() + 10
        while time.time() < deadline:
            if pid_file.exists():
                text = pid_file.read_text(encoding="utf-8").strip()
                if text.isdigit():
                    child_pid = int(text)
                    break
            time.sleep(0.05)
        check(child_pid is not None, "REAP_CONTRACT_CHILD_NOT_STARTED")
        started = time.time()
        out, err = support.reap_process(proc, timeout=1)
        elapsed = time.time() - started
        check(elapsed < 4.0,
              f"REAP_CONTRACT_SECOND_WAIT_UNBOUNDED elapsed={elapsed:.2f}")
        check(out is None and err is None,
              f"REAP_CONTRACT_RETURN {out!r} {err!r}")
    finally:
        support.reap_process(proc)
        if child_pid is not None:
            try:
                os.kill(child_pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            deadline = time.time() + 5
            while time.time() < deadline:
                try:
                    os.kill(child_pid, 0)
                except ProcessLookupError:
                    break
                time.sleep(0.05)
    record_case("reap_process_bounded_descendant_pipe")


def verify_lease_interleavings(binary, init_module, stack, engine, auth_bin,
                               world_bin, auth_port, world_port, root):
    support = init_module.load_lease_hook_support()
    lease = stack / "run/.mariadb.lease"
    socket_path = stack / "run/db.sock"
    check(lease.exists() and not lease_is_locked(lease),
          "RUNTIME_INTERLEAVE_LEASE_PRECONDITION")
    check(not socket_path.exists(), "RUNTIME_INTERLEAVE_SOCKET_PRESENT")
    hook_root = root / "lease-interleave"
    hook_root.mkdir(mode=0o700, exist_ok=True)
    hook, detail = support.build_hook(hook_root)
    check(hook is not None, f"RUNTIME_INTERLEAVE_HOOK_BUILD {detail}")
    engine_wrapper = support.build_engine_wrapper(hook_root, engine)

    def run_prelease_unlink_case():
        ready = hook_root / "unlink-ready"
        go = hook_root / "unlink-go"
        timed_out = hook_root / "unlink-timeout"
        engine_marker = hook_root / "engine-prelease"
        services_marker = hook_root / "services-prelease"
        lease_audit = hook_root / "lease-prelease-audit"
        for marker in (ready, go, timed_out, engine_marker, services_marker,
                       lease_audit):
            marker.unlink(missing_ok=True)
        socket_path.unlink(missing_ok=True)
        stale = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            stale.bind(str(socket_path))
        finally:
            stale.close()
        check(socket_path.exists(),
              "RUNTIME_PRE_UNLINK_SOCKET_FIXTURE_MISSING")

        def diagnostics():
            locked = "missing"
            if lease.exists():
                locked = str(lease_is_locked(lease))
            return (
                f"ready={ready.exists()} go={go.exists()} "
                f"timeout={timed_out.exists()} "
                f"socket={socket_path.exists()} lease_locked={locked} "
                f"services={services_marker.exists()} "
                f"service_auth={support.marker_has_line(services_marker, 'auth')} "
                f"service_world={support.marker_has_line(services_marker, 'world')} "
                f"engine={engine_marker.exists()} "
                f"engine_tag={support.marker_has_line(engine_marker, 'engine')} "
                f"wrapper_records={len(support.wrapper_records(engine_marker, 'prelease'))} "
                f"lease_audit={support.read_text_lines(lease_audit)!r}")

        env = os.environ.copy()
        env["LD_PRELOAD"] = str(hook)
        env["LOA_UNLINK_INTERLEAVE_PATH"] = str(socket_path.resolve())
        env["LOA_UNLINK_INTERLEAVE_READY"] = str(ready)
        env["LOA_UNLINK_INTERLEAVE_GO"] = str(go)
        env["LOA_UNLINK_INTERLEAVE_TIMEOUT"] = str(timed_out)
        env["LOA_LEASE_AUDIT_PATH"] = str(lease.resolve())
        env["LOA_LEASE_AUDIT_LOG"] = str(lease_audit)
        env["FAKE_LAUNCH_MARKER"] = str(services_marker)
        env["LOA_TEST_ENGINE_MARKER"] = str(engine_marker)
        env["LOA_TEST_ENGINE_PHASE"] = "prelease"
        proc = subprocess.Popen(
            runtime_args(binary, stack, engine_wrapper, auth_bin, world_bin,
                         auth_port, world_port, startup_timeout=10,
                         shutdown_timeout=2),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env,
            start_new_session=True)
        probe_fd = None
        try:
            reached = support.wait_marker(ready, timeout=15, proc=proc)
            if not reached:
                snapshot = diagnostics()
                out, err = support.reap_process(proc)
                check(False, f"RUNTIME_PRE_UNLINK_NOT_REACHED {snapshot} "
                             f"rc={proc.returncode} out={(out or '')[-300:]!r} "
                             f"err={(err or '')[-300:]!r}")
            check(not timed_out.exists(),
                  f"RUNTIME_PRE_UNLINK_HOOK_TIMEOUT {diagnostics()}")
            check(socket_path.exists(),
                  f"RUNTIME_PRE_UNLINK_SOCKET_REMOVED_BEFORE_GO {diagnostics()}")
            check(not engine_marker.exists(),
                  f"RUNTIME_PRE_UNLINK_ENGINE_LAUNCHED_BEFORE_GO {diagnostics()}")
            check(lease.exists(),
                  f"RUNTIME_PRE_UNLINK_LEASE_MISSING {diagnostics()}")
            lease_stat = os.lstat(lease)
            check(stat.S_ISREG(lease_stat.st_mode),
                  f"RUNTIME_PRE_UNLINK_LEASE_TYPE {diagnostics()}")
            probe_fd = os.open(str(lease),
                               os.O_RDWR | os.O_CLOEXEC | os.O_NOFOLLOW)
            probe_stat = os.fstat(probe_fd)
            check(stat.S_ISREG(probe_stat.st_mode) and
                  (probe_stat.st_dev, probe_stat.st_ino) ==
                  (lease_stat.st_dev, lease_stat.st_ino),
                  f"RUNTIME_PRE_UNLINK_LEASE_IDENTITY {diagnostics()}")
            try:
                fcntl.flock(probe_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                fcntl.flock(probe_fd, fcntl.LOCK_UN)
                check(False,
                      f"RUNTIME_PRE_UNLINK_LEASE_NOT_HELD {diagnostics()}")
            except BlockingIOError:
                pass
            go.write_text("go\n", encoding="utf-8")
            try:
                wait_state(stack, "running", proc, timeout=25)
            except CheckFailure as exc:
                snapshot = diagnostics()
                out, err = support.reap_process(proc)
                check(False, f"RUNTIME_PRE_UNLINK_START_FAILED {exc} "
                             f"{snapshot} rc={proc.returncode} "
                             f"out={(out or '')[-400:]!r} "
                             f"err={(err or '')[-400:]!r}")
            check(not timed_out.exists(),
                  f"RUNTIME_PRE_UNLINK_HOOK_TIMEOUT {diagnostics()}")
            check(socket_path.exists() and
                  stat.S_ISSOCK(os.lstat(socket_path).st_mode),
                  f"RUNTIME_PRE_UNLINK_SOCKET_NOT_RUNNING {diagnostics()}")
            audit_lines = support.read_text_lines(lease_audit)
            check(len(audit_lines) == 1 and
                  audit_lines[0].startswith("lock pid="),
                  f"RUNTIME_PRE_UNLINK_LEASE_ACQUISITIONS "
                  f"{audit_lines!r} {diagnostics()}")
            records = support.wrapper_records(engine_marker, "prelease")
            check(len(records) == 1 and
                  support.marker_has_line(engine_marker, "engine"),
                  f"RUNTIME_PRE_UNLINK_ENGINE_MARKER {diagnostics()}")
            check(support.marker_has_line(services_marker, "auth") and
                  support.marker_has_line(services_marker, "world"),
                  f"RUNTIME_PRE_UNLINK_SERVICES_MARKER {diagnostics()}")
            stop_runtime(binary, stack)
            out, err = proc.communicate(timeout=25)
            check(proc.returncode == 0 and "COMPANION_RUNTIME_READY" in out,
                  f"RUNTIME_PRE_UNLINK_STOP_FAILED rc={proc.returncode} "
                  f"out={(out or '')[-300:]!r} err={(err or '')[-300:]!r}")
            check(not socket_path.exists(),
                  f"RUNTIME_PRE_UNLINK_SOCKET_LEFT {diagnostics()}")
            check(lease.exists() and wait_lease_unlocked(lease, timeout=5),
                  f"RUNTIME_PRE_UNLINK_LEASE_NOT_RELEASED {diagnostics()}")
            leftovers = support.wait_no_fixture_processes(
                root, timeout=10, settle=0.3)
            check(not leftovers,
                  f"RUNTIME_PRE_UNLINK_LEFTOVER "
                  f"{support.describe_fixture_processes(leftovers)}")
            record_case("lease_pre_unlink_requires_held_lease")
        finally:
            try:
                support.reap_process(proc)
            finally:
                support.kill_fixture_processes(root, timeout=5)
                if probe_fd is not None:
                    os.close(probe_fd)
                socket_path.unlink(missing_ok=True)
                for marker in (ready, go, timed_out, engine_marker,
                               services_marker, lease_audit):
                    marker.unlink(missing_ok=True)

    def run_socket_case(name, mode):
        ready = hook_root / f"ready-{name}"
        go = hook_root / f"go-{name}"
        timed_out = hook_root / f"timeout-{name}"
        for marker in (ready, go, timed_out):
            marker.unlink(missing_ok=True)
        check(not socket_path.exists(), f"RUNTIME_LEASE_INTERLEAVE_SOCKET_PRESENT {name}")
        env = os.environ.copy()
        env["LD_PRELOAD"] = str(hook)
        env["LOA_LEASE_INTERLEAVE_PATH"] = str(lease.resolve())
        env["LOA_LEASE_INTERLEAVE_READY"] = str(ready)
        env["LOA_LEASE_INTERLEAVE_GO"] = str(go)
        env["LOA_LEASE_INTERLEAVE_TIMEOUT"] = str(timed_out)
        contended = hook_root / f"contended-{name}"
        contended.unlink(missing_ok=True)
        env["LOA_LEASE_INTERLEAVE_CONTENDED"] = str(contended)
        launch_marker = hook_root / f"launch-{name}"
        launch_marker.unlink(missing_ok=True)
        env["FAKE_LAUNCH_MARKER"] = str(launch_marker)
        engine_marker = hook_root / f"engine-{name}"
        engine_marker.unlink(missing_ok=True)
        env["LOA_TEST_ENGINE_MARKER"] = str(engine_marker)
        env["LOA_TEST_ENGINE_PHASE"] = f"socket_{name}"

        def diagnostics():
            return (
                f"ready={ready.exists()} go={go.exists()} "
                f"timeout={timed_out.exists()} "
                f"contended={contended.exists()} "
                f"services={launch_marker.exists()} "
                f"service_auth={support.marker_has_line(launch_marker, 'auth')} "
                f"service_world={support.marker_has_line(launch_marker, 'world')} "
                f"engine={engine_marker.exists()} "
                f"engine_tag={support.marker_has_line(engine_marker, 'engine')} "
                f"wrapper_records={len(support.wrapper_records(engine_marker))}")
        proc = subprocess.Popen(
            runtime_args(binary, stack, engine_wrapper, auth_bin, world_bin,
                         auth_port, world_port, startup_timeout=10,
                         shutdown_timeout=2),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env,
            start_new_session=True)
        live = None
        probe_fd = None
        try:
            reached = support.wait_marker(ready, timeout=15, proc=proc)
            if not reached:
                snapshot = diagnostics()
                out, err = support.reap_process(proc)
                check(False, f"RUNTIME_LEASE_INTERLEAVE_NOT_REACHED {name} "
                             f"{snapshot} rc={proc.returncode} "
                             f"out={(out or '')[-300:]!r} "
                             f"err={(err or '')[-300:]!r}")
            check(not timed_out.exists(),
                  f"RUNTIME_LEASE_INTERLEAVE_HOOK_TIMEOUT {name}")
            check(lease_is_locked(lease),
                  f"RUNTIME_LEASE_INTERLEAVE_LEASE_NOT_HELD {name}")
            lease_stat = os.lstat(lease)
            check(stat.S_ISREG(lease_stat.st_mode),
                  f"RUNTIME_LEASE_INTERLEAVE_LEASE_TYPE {name}")
            probe_fd = os.open(str(lease),
                               os.O_RDWR | os.O_CLOEXEC | os.O_NOFOLLOW)
            probe_stat = os.fstat(probe_fd)
            check(stat.S_ISREG(probe_stat.st_mode) and
                  (probe_stat.st_dev, probe_stat.st_ino) ==
                  (lease_stat.st_dev, lease_stat.st_ino),
                  f"RUNTIME_LEASE_INTERLEAVE_PROBE_IDENTITY {name}")
            try:
                fcntl.flock(probe_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                fcntl.flock(probe_fd, fcntl.LOCK_UN)
                check(False, f"RUNTIME_LEASE_INTERLEAVE_LEASE_NOT_HELD {name}")
            except BlockingIOError:
                pass
            live = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            live.bind(str(socket_path))
            if mode == "listening":
                live.listen(5)
            elif mode == "stale":
                live.close()
                live = None
            socket_stat = os.lstat(socket_path)
            check(stat.S_ISSOCK(socket_stat.st_mode),
                  f"RUNTIME_LEASE_INTERLEAVE_SOCKET_TYPE {name}")
            data_snapshot = support.path_metadata_snapshot(stack / "dbdata")
            go.write_text("go\n", encoding="utf-8")
            if mode in ("bound", "listening"):
                try:
                    out, err = proc.communicate(timeout=40)
                except subprocess.TimeoutExpired as exc:
                    snapshot = diagnostics()
                    out, err = support.reap_process(proc)
                    check(False,
                          f"RUNTIME_LEASE_INTERLEAVE_LIVE_TIMEOUT {name} "
                          f"{snapshot} "
                          f"err={(getattr(exc, 'stderr', '') or '')[-300:]!r}")
                leftovers = support.wait_no_fixture_processes(
                    root, timeout=10, settle=0.3)
                check(not leftovers,
                      f"RUNTIME_LEASE_INTERLEAVE_LIVE_LEFTOVER {name} "
                      f"{support.describe_fixture_processes(leftovers)} "
                      f"{diagnostics()}")
                check(proc.returncode == 1 and "code=RECOVERY_DB_IN_USE" in err,
                      f"RUNTIME_LEASE_INTERLEAVE_LIVE_NOT_REJECTED {name} "
                      f"rc={proc.returncode} out={out[-300:]!r} "
                      f"err={err[-500:]!r}")
                check(not timed_out.exists(),
                      f"RUNTIME_LEASE_INTERLEAVE_HOOK_TIMEOUT {name}")
                check(not contended.exists(),
                      f"RUNTIME_LEASE_INTERLEAVE_WRONG_REJECTION_REASON {name}")
                check(not launch_marker.exists(),
                      f"RUNTIME_LEASE_INTERLEAVE_SERVICE_LAUNCHED {name}")
                check(not engine_marker.exists() and
                      len(support.wrapper_records(
                          engine_marker, f"socket_{name}")) == 0,
                      f"RUNTIME_LEASE_INTERLEAVE_ENGINE_LAUNCHED {name} "
                      f"{diagnostics()}")
                check(support.path_metadata_snapshot(stack / "dbdata") ==
                      data_snapshot, f"RUNTIME_LEASE_INTERLEAVE_DATA_CHANGED {name}")
                check(socket_path.exists(),
                      f"RUNTIME_LEASE_INTERLEAVE_SOCKET_REMOVED {name}")
                after_socket = os.lstat(socket_path)
                check(stat.S_ISSOCK(after_socket.st_mode) and
                      (after_socket.st_dev, after_socket.st_ino) ==
                      (socket_stat.st_dev, socket_stat.st_ino),
                      f"RUNTIME_LEASE_INTERLEAVE_SOCKET_REPLACED {name}")
                check(lease.exists(),
                      f"RUNTIME_LEASE_INTERLEAVE_LEASE_UNLINKED {name}")
                after_lease = os.lstat(lease)
                check(stat.S_ISREG(after_lease.st_mode) and
                      (after_lease.st_dev, after_lease.st_ino) ==
                      (lease_stat.st_dev, lease_stat.st_ino),
                      f"RUNTIME_LEASE_INTERLEAVE_LEASE_REPLACED {name}")
                check(wait_lease_unlocked(lease, timeout=5),
                      f"RUNTIME_LEASE_INTERLEAVE_LEASE_STILL_HELD {name}")
                if mode == "listening":
                    client_probe = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                    try:
                        client_probe.settimeout(2)
                        client_probe.connect(str(socket_path))
                    finally:
                        client_probe.close()
            else:
                try:
                    wait_state(stack, "running", proc, timeout=20)
                except CheckFailure as exc:
                    out, err = support.reap_process(proc)
                    check(False, f"RUNTIME_LEASE_STALE_START_FAILED {name} "
                                 f"{exc} rc={proc.returncode} "
                                 f"out={out[-500:]!r} err={err[-500:]!r}")
                check(not timed_out.exists(),
                      f"RUNTIME_LEASE_INTERLEAVE_HOOK_TIMEOUT {name}")
                check(not contended.exists(),
                      "RUNTIME_LEASE_STALE_WRONG_REJECTION_REASON")
                check(support.marker_has_line(launch_marker, "auth") and
                      support.marker_has_line(launch_marker, "world"),
                      "RUNTIME_LEASE_STALE_SERVICES_NOT_LAUNCHED")
                check(support.marker_has_line(engine_marker, "engine") and
                      len(support.wrapper_records(
                          engine_marker, f"socket_{name}")) == 1,
                      f"RUNTIME_LEASE_STALE_ENGINE_NOT_LAUNCHED {diagnostics()}")
                check(socket_path.exists(),
                      "RUNTIME_LEASE_STALE_SOCKET_MISSING_AFTER_START")
                running_socket = os.lstat(socket_path)
                check(stat.S_ISSOCK(running_socket.st_mode),
                      "RUNTIME_LEASE_STALE_SOCKET_TYPE_AFTER_START")
                stop_runtime(binary, stack)
                out, err = proc.communicate(timeout=25)
                check(proc.returncode == 0 and "COMPANION_RUNTIME_READY" in out,
                      f"RUNTIME_LEASE_STALE_START_FAILED rc={proc.returncode} "
                      f"out={out[-300:]!r} err={err[-300:]!r}")
                leftovers = support.wait_no_fixture_processes(
                    root, timeout=10, settle=0.3)
                check(not leftovers,
                      f"RUNTIME_LEASE_STALE_LEFTOVER {name} "
                      f"{support.describe_fixture_processes(leftovers)} "
                      f"{diagnostics()}")
                check(not socket_path.exists(),
                      "RUNTIME_LEASE_STALE_SOCKET_LEFT_AFTER_STOP")
                check(lease.exists(),
                      "RUNTIME_LEASE_STALE_LEASE_UNLINKED_AFTER_STOP")
                check(wait_lease_unlocked(lease, timeout=5),
                      "RUNTIME_LEASE_STALE_LEASE_STILL_HELD")
        finally:
            try:
                support.reap_process(proc)
            finally:
                support.kill_fixture_processes(root, timeout=5)
                if probe_fd is not None:
                    os.close(probe_fd)
                if live is not None:
                    live.close()
                socket_path.unlink(missing_ok=True)
                for marker in (ready, go, timed_out, contended, launch_marker,
                               engine_marker):
                    marker.unlink(missing_ok=True)

    run_prelease_unlink_case()
    check(lease.exists() and not lease_is_locked(lease),
          "RUNTIME_PRE_UNLINK_LEASE_PRECONDITION_AFTER")
    check(not socket_path.exists(),
          "RUNTIME_PRE_UNLINK_SOCKET_PRESENT_AFTER")
    run_socket_case("bound", "bound")
    run_socket_case("listening", "listening")
    emit("lease_acquired_live_socket_interleaving=ok host_only=yes")
    run_socket_case("stale", "stale")
    emit("lease_acquired_stale_socket_cleanup=ok host_only=yes")

    lease_fd = os.open(str(lease),
                       os.O_RDWR | os.O_CREAT | os.O_CLOEXEC | os.O_NOFOLLOW,
                       0o600)
    stale = None
    socket_pin = None
    contended = hook_root / "contended"
    ready_contended = hook_root / "ready-contended"
    launch_contended = hook_root / "launch-contended"
    engine_contended = hook_root / "engine-contended"

    def contention_diagnostics(label):
        locked = "missing"
        if lease.exists():
            locked = str(lease_is_locked(lease))
        return (
            f"{label} ready={ready_contended.exists()} "
            f"contended={contended.exists()} "
            f"services={launch_contended.exists()} "
            f"service_auth={support.marker_has_line(launch_contended, 'auth')} "
            f"service_world={support.marker_has_line(launch_contended, 'world')} "
            f"engine={engine_contended.exists()} "
            f"engine_tag={support.marker_has_line(engine_contended, 'engine')} "
            f"wrapper_records={len(support.wrapper_records(engine_contended))} "
            f"lease_locked={locked}")

    try:
        os.fchmod(lease_fd, 0o600)
        fcntl.flock(lease_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        lease_stat = os.lstat(lease)
        lease_open_stat = os.fstat(lease_fd)
        check(stat.S_ISREG(lease_open_stat.st_mode) and
              (lease_open_stat.st_dev, lease_open_stat.st_ino) ==
              (lease_stat.st_dev, lease_stat.st_ino),
              "RUNTIME_LEASE_CONTENTION_LEASE_IDENTITY")
        env = os.environ.copy()
        env.pop("LOA_LEASE_INTERLEAVE_GO", None)
        env.pop("LOA_LEASE_INTERLEAVE_TIMEOUT", None)
        env["LD_PRELOAD"] = str(hook)
        env["LOA_LEASE_INTERLEAVE_PATH"] = str(lease.resolve())
        env["LOA_LEASE_INTERLEAVE_CONTENDED"] = str(contended)
        env["LOA_LEASE_INTERLEAVE_READY"] = str(ready_contended)
        env["FAKE_LAUNCH_MARKER"] = str(launch_contended)
        env["LOA_TEST_ENGINE_MARKER"] = str(engine_contended)
        env["LOA_TEST_ENGINE_PHASE"] = "contention"
        contended.unlink(missing_ok=True)
        ready_contended.unlink(missing_ok=True)
        launch_contended.unlink(missing_ok=True)
        engine_contended.unlink(missing_ok=True)
        data_snapshot = support.path_metadata_snapshot(stack / "dbdata")
        try:
            run_expect_error(binary, stack, engine_wrapper, auth_bin, world_bin,
                             auth_port, world_port, "RECOVERY_DB_IN_USE",
                             env=env, startup_timeout=10, shutdown_timeout=2)
        except CheckFailure as exc:
            leftovers = support.wait_no_fixture_processes(
                root, timeout=5, settle=0.3)
            raise CheckFailure(
                f"RUNTIME_LEASE_CONTENTION_ABSENT_FAILED {exc} "
                f"{contention_diagnostics('absent')} "
                f"leftover={support.describe_fixture_processes(leftovers)}") from exc
        leftovers = support.wait_no_fixture_processes(
            root, timeout=10, settle=0.3)
        check(not leftovers,
              f"RUNTIME_LEASE_CONTENTION_ABSENT_LEFTOVER "
              f"{support.describe_fixture_processes(leftovers)} "
              f"{contention_diagnostics('absent')}")
        check(not socket_path.exists(),
              "RUNTIME_LEASE_CONTENTION_ABSENT_CREATED_SOCKET")
        check(not ready_contended.exists(),
              "RUNTIME_LEASE_CONTENTION_ABSENT_WRONG_REASON")
        check(not launch_contended.exists(),
              "RUNTIME_LEASE_CONTENTION_ABSENT_SERVICES_LAUNCHED")
        check(not engine_contended.exists() and
              len(support.wrapper_records(engine_contended, "contention")) == 0,
              "RUNTIME_LEASE_CONTENTION_ABSENT_ENGINE_LAUNCHED")
        check(support.path_metadata_snapshot(stack / "dbdata") ==
              data_snapshot, "RUNTIME_LEASE_CONTENTION_ABSENT_DATA_CHANGED")
        check(contended.read_text(encoding="utf-8").strip() ==
              f"errno={errno.EAGAIN}",
              "RUNTIME_LEASE_CONTENTION_ABSENT_MARKER")
        stale = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        stale.bind(str(socket_path))
        stale.close()
        stale = None
        socket_stat = os.lstat(socket_path)
        check(stat.S_ISSOCK(socket_stat.st_mode),
              "RUNTIME_LEASE_CONTENTION_SOCKET_TYPE")
        socket_pin = os.open(str(socket_path),
                             os.O_PATH | os.O_NOFOLLOW | os.O_CLOEXEC)
        contended.unlink(missing_ok=True)
        ready_contended.unlink(missing_ok=True)
        launch_contended.unlink(missing_ok=True)
        engine_contended.unlink(missing_ok=True)
        data_snapshot = support.path_metadata_snapshot(stack / "dbdata")
        try:
            run_expect_error(binary, stack, engine_wrapper, auth_bin, world_bin,
                             auth_port, world_port, "RECOVERY_DB_IN_USE",
                             env=env, startup_timeout=10, shutdown_timeout=2)
        except CheckFailure as exc:
            leftovers = support.wait_no_fixture_processes(
                root, timeout=5, settle=0.3)
            raise CheckFailure(
                f"RUNTIME_LEASE_CONTENTION_STALE_FAILED {exc} "
                f"{contention_diagnostics('stale')} "
                f"leftover={support.describe_fixture_processes(leftovers)}") from exc
        leftovers = support.wait_no_fixture_processes(
            root, timeout=10, settle=0.3)
        check(not leftovers,
              f"RUNTIME_LEASE_CONTENTION_STALE_LEFTOVER "
              f"{support.describe_fixture_processes(leftovers)} "
              f"{contention_diagnostics('stale')}")
        check(not ready_contended.exists(),
              "RUNTIME_LEASE_CONTENTION_STALE_WRONG_REASON")
        check(not launch_contended.exists(),
              "RUNTIME_LEASE_CONTENTION_STALE_SERVICES_LAUNCHED")
        check(not engine_contended.exists() and
              len(support.wrapper_records(engine_contended, "contention")) == 0,
              "RUNTIME_LEASE_CONTENTION_STALE_ENGINE_LAUNCHED")
        check(support.path_metadata_snapshot(stack / "dbdata") ==
              data_snapshot, "RUNTIME_LEASE_CONTENTION_STALE_DATA_CHANGED")
        check(contended.read_text(encoding="utf-8").strip() ==
              f"errno={errno.EAGAIN}",
              "RUNTIME_LEASE_CONTENTION_STALE_MARKER")
        check(socket_path.exists(), "RUNTIME_LEASE_CONTENTION_SOCKET_REMOVED")
        after_socket = os.lstat(socket_path)
        check(stat.S_ISSOCK(after_socket.st_mode) and
              (after_socket.st_dev, after_socket.st_ino) ==
              (socket_stat.st_dev, socket_stat.st_ino),
              "RUNTIME_LEASE_CONTENTION_SOCKET_REPLACED")
        check(lease.exists(), "RUNTIME_LEASE_CONTENTION_LEASE_UNLINKED")
        after_lease = os.lstat(lease)
        check(stat.S_ISREG(after_lease.st_mode) and
              (after_lease.st_dev, after_lease.st_ino) ==
              (lease_stat.st_dev, lease_stat.st_ino),
              "RUNTIME_LEASE_CONTENTION_LEASE_REPLACED")
        check(lease_is_locked(lease), "RUNTIME_LEASE_CONTENTION_LOCK_LOST")
    finally:
        support.kill_fixture_processes(root, timeout=5)
        if stale is not None:
            stale.close()
        if socket_pin is not None:
            os.close(socket_pin)
        socket_path.unlink(missing_ok=True)
        contended.unlink(missing_ok=True)
        ready_contended.unlink(missing_ok=True)
        launch_contended.unlink(missing_ok=True)
        engine_contended.unlink(missing_ok=True)
        fcntl.flock(lease_fd, fcntl.LOCK_UN)
        os.close(lease_fd)
    emit("lease_contention_socket_preserved=ok host_only=yes")


def verify_supervisor_death_windows(binary, init_module, stack, engine,
                                     auth_bin, world_bin, auth_port, world_port,
                                     root):
    support = init_module.load_lease_hook_support()
    hook_root = root / "supervisor-death-windows"
    hook_root.mkdir(mode=0o700, exist_ok=True)
    gate, detail = support.build_engine_gate(hook_root)
    check(gate is not None, f"DEATH_WINDOW_GATE_BUILD_FAILED {detail}")
    engine_wrapper = support.build_engine_wrapper(
        hook_root, engine, name="death-engine-wrapper.sh")
    lease = stack / "run/.mariadb.lease"
    socket_path = stack / "run/db.sock"
    state_path = stack / "run/runtime.state"
    saved_state = state_path.read_bytes() if state_path.exists() else None
    saved_mode = (stat.S_IMODE(state_path.stat().st_mode)
                  if state_path.exists() else 0o600)
    match_arg = str(engine)
    lease_resolved = str(lease.resolve())
    check(lease.exists() and not lease_is_locked(lease),
          "DEATH_WINDOW_LEASE_PRECONDITION")
    check(not socket_path.exists(), "DEATH_WINDOW_SOCKET_PRECONDITION")

    def second_supervisor_env(window_root, tag):
        launch = window_root / f"engine-launch-{tag}"
        wrapper = window_root / f"wrapper-marker-{tag}"
        env = os.environ.copy()
        env["LD_PRELOAD"] = str(gate)
        env["LOA_ENGINE_GATE_MATCH"] = match_arg
        env["LOA_ENGINE_GATE_LAUNCH_MARKER"] = str(launch)
        env["LOA_ENGINE_GATE_PHASE"] = f"{tag}_second"
        env["LOA_TEST_ENGINE_MARKER"] = str(wrapper)
        env["LOA_TEST_ENGINE_PHASE"] = f"{tag}_second_wrapper"
        return env, launch, wrapper

    def window_prebind():
        window_root = hook_root / "prebind"
        window_root.mkdir(mode=0o700, exist_ok=True)
        launch = window_root / "engine-launch"
        ready = window_root / "pause-ready"
        go = window_root / "pause-go"
        timed_out = window_root / "pause-timeout"
        wrapper_marker = window_root / "wrapper-marker"
        for path in (launch, ready, go, timed_out, wrapper_marker):
            path.unlink(missing_ok=True)
        socket_path.unlink(missing_ok=True)
        env = os.environ.copy()
        env["LD_PRELOAD"] = str(gate)
        env["LOA_ENGINE_GATE_MATCH"] = match_arg
        env["LOA_ENGINE_GATE_LAUNCH_MARKER"] = str(launch)
        env["LOA_ENGINE_GATE_PHASE"] = "prebind"
        env["LOA_ENGINE_GATE_PAUSE_READY"] = str(ready)
        env["LOA_ENGINE_GATE_PAUSE_GO"] = str(go)
        env["LOA_ENGINE_GATE_PAUSE_TIMEOUT"] = str(timed_out)
        env["LOA_ENGINE_GATE_PAUSE_IGNORE_TERM"] = "1"
        env["LOA_ENGINE_GATE_PAUSE_ACTION"] = "exit"
        env["LOA_TEST_ENGINE_MARKER"] = str(wrapper_marker)
        env["LOA_TEST_ENGINE_PHASE"] = "prebind_wrapper"
        proc = subprocess.Popen(
            runtime_args(binary, stack, engine_wrapper, auth_bin, world_bin,
                         auth_port, world_port, startup_timeout=20,
                         shutdown_timeout=20, restart_attempts=0),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env,
            start_new_session=True)

        def diagnostics():
            state = parse_kv(state_path)
            engine_pid = state.get("db_pid", "")
            return (
                f"ready={ready.exists()} go={go.exists()} "
                f"timeout={timed_out.exists()} "
                f"launch_records={len(support.engine_launch_records(launch, 'prebind'))} "
                f"wrapper_records={len(support.wrapper_records(wrapper_marker, 'prebind_wrapper'))} "
                f"engine_pid={engine_pid} "
                f"engine_alive={pid_alive(int(engine_pid), state.get('db_start', '')) if engine_pid.isdigit() else False} "
                f"lease_locked={lease_is_locked(lease) if lease.exists() else 'missing'} "
                f"socket={socket_path.exists()} rc={proc.returncode}")

        try:
            reached = support.wait_marker(ready, timeout=15, proc=proc)
            if not reached:
                snapshot = diagnostics()
                out, err = support.reap_process(proc)
                check(False, f"DEATH_PREBIND_NOT_REACHED {snapshot} "
                             f"out={(out or '')[-300:]!r} "
                             f"err={(err or '')[-300:]!r}")
            check(not timed_out.exists(),
                  f"DEATH_PREBIND_HOOK_TIMEOUT {diagnostics()}")
            records = support.engine_launch_records(launch, "prebind")
            check(len(records) == 1,
                  f"DEATH_PREBIND_ENGINE_RECORD {records!r} {diagnostics()}")
            check(len(support.wrapper_records(
                wrapper_marker, "prebind_wrapper")) == 1,
                f"DEATH_PREBIND_WRAPPER_RECORD {diagnostics()}")
            engine_pid = records[0].get("pid")
            check(isinstance(engine_pid, int),
                  f"DEATH_PREBIND_ENGINE_PID {records!r}")
            state = {}
            deadline = time.time() + 10
            while time.time() < deadline:
                state = parse_kv(state_path)
                if state.get("db_pid") == str(engine_pid) and \
                        state.get("db_start"):
                    break
                if proc.poll() is not None:
                    break
                time.sleep(0.05)
            check(state.get("db_pid") == str(engine_pid) and
                  bool(state.get("db_start")),
                  f"DEATH_PREBIND_STATE db_pid={state.get('db_pid')} "
                  f"expected={engine_pid} {diagnostics()}")
            db_start = state["db_start"]
            check(pid_alive(engine_pid, db_start),
                  f"DEATH_PREBIND_ENGINE_NOT_ALIVE {diagnostics()}")
            check(not socket_path.exists(),
                  f"DEATH_PREBIND_SOCKET_EARLY {diagnostics()}")
            check(lease.exists() and lease_is_locked(lease),
                  f"DEATH_PREBIND_LEASE_NOT_HELD {diagnostics()}")
            lease_stat = os.lstat(lease)
            check(lease_resolved in runtime_fd_targets(engine_pid),
                  f"DEATH_PREBIND_ENGINE_LEASE_FD_MISSING {diagnostics()} "
                  f"fds={runtime_fd_targets(engine_pid)!r}")
            os.kill(proc.pid, signal.SIGKILL)
            proc.communicate(timeout=10)
            check(pid_alive(engine_pid, db_start),
                  f"DEATH_PREBIND_ENGINE_DIED {diagnostics()}")
            check(lease.exists() and lease_is_locked(lease),
                  f"DEATH_PREBIND_LEASE_UNLOCKED_AFTER_KILL {diagnostics()}")
            check(lease_resolved in runtime_fd_targets(engine_pid),
                  f"DEATH_PREBIND_LEASE_FD_LOST {diagnostics()}")
            state_path.unlink(missing_ok=True)
            env2, launch2, wrapper2 = second_supervisor_env(
                window_root, "prebind")
            try:
                run_expect_error(
                    binary, stack, engine_wrapper, auth_bin, world_bin,
                    auth_port, world_port, "RECOVERY_DB_IN_USE", env=env2,
                    startup_timeout=5, shutdown_timeout=2)
            except CheckFailure as exc:
                check(False, f"DEATH_PREBIND_SECOND_SUPERVISOR_FAILED {exc} "
                             f"{diagnostics()} "
                             f"second_launch={support.engine_launch_records(launch2)!r} "
                             f"second_wrapper={support.wrapper_records(wrapper2)!r}")
            check(len(support.engine_launch_records(launch2)) == 0 and
                  len(support.wrapper_records(wrapper2)) == 0,
                  f"DEATH_PREBIND_SECOND_ENGINE_LAUNCHED "
                  f"{support.engine_launch_records(launch2)!r} "
                  f"{support.wrapper_records(wrapper2)!r}")
            check(pid_alive(engine_pid, db_start),
                  f"DEATH_PREBIND_ENGINE_LOST {diagnostics()}")
            check(lease.exists() and lease_is_locked(lease),
                  f"DEATH_PREBIND_LEASE_LOST {diagnostics()}")
            after_lease = os.lstat(lease)
            check((after_lease.st_dev, after_lease.st_ino) ==
                  (lease_stat.st_dev, lease_stat.st_ino),
                  f"DEATH_PREBIND_LEASE_REPLACED {diagnostics()}")
            check(not socket_path.exists(),
                  f"DEATH_PREBIND_SECOND_CREATED_SOCKET {diagnostics()}")
            go.write_text("go\n", encoding="utf-8")
            check(wait_gone(engine_pid, db_start, timeout=15),
                  f"DEATH_PREBIND_ENGINE_DID_NOT_EXIT {diagnostics()}")
            check(wait_lease_unlocked(lease, timeout=10),
                  f"DEATH_PREBIND_LEASE_STILL_HELD {diagnostics()}")
            leftovers = support.wait_no_fixture_processes(
                root, timeout=10, settle=0.3)
            check(not leftovers,
                  f"DEATH_PREBIND_LEFTOVER "
                  f"{support.describe_fixture_processes(leftovers)}")
            check(not socket_path.exists(),
                  f"DEATH_PREBIND_SOCKET_LEFT {diagnostics()}")
            record_case("supervisor_death_before_socket_bind")
        finally:
            if ready.exists() and not go.exists():
                try:
                    go.write_text("go\n", encoding="utf-8")
                except OSError:
                    pass
            support.kill_fixture_processes(root, timeout=5)
            support.reap_process(proc)

    def window_shutdown():
        window_root = hook_root / "shutdown"
        window_root.mkdir(mode=0o700, exist_ok=True)
        launch = window_root / "engine-launch"
        wrapper_marker = window_root / "wrapper-marker"
        ready = window_root / "unlink-ready"
        go = window_root / "unlink-go"
        timed_out = window_root / "unlink-timeout"
        for path in (launch, wrapper_marker, ready, go, timed_out):
            path.unlink(missing_ok=True)
        state_path.unlink(missing_ok=True)
        socket_path.unlink(missing_ok=True)
        env = os.environ.copy()
        env["LD_PRELOAD"] = str(gate)
        env["LOA_ENGINE_GATE_MATCH"] = match_arg
        env["LOA_ENGINE_GATE_LAUNCH_MARKER"] = str(launch)
        env["LOA_ENGINE_GATE_PHASE"] = "shutdown_window"
        env["LOA_ENGINE_GATE_UNLINK_PATH"] = str(socket_path.resolve())
        env["LOA_ENGINE_GATE_UNLINK_READY"] = str(ready)
        env["LOA_ENGINE_GATE_UNLINK_GO"] = str(go)
        env["LOA_ENGINE_GATE_UNLINK_TIMEOUT"] = str(timed_out)
        env["LOA_ENGINE_GATE_UNLINK_IGNORE_TERM"] = "1"
        env["LOA_TEST_ENGINE_MARKER"] = str(wrapper_marker)
        env["LOA_TEST_ENGINE_PHASE"] = "shutdown_wrapper"
        proc = subprocess.Popen(
            runtime_args(binary, stack, engine_wrapper, auth_bin, world_bin,
                         auth_port, world_port, startup_timeout=20,
                         shutdown_timeout=20, restart_attempts=0),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env,
            start_new_session=True)
        state = {}
        db_pid = 0
        db_start = ""

        def diagnostics():
            return (
                f"ready={ready.exists()} go={go.exists()} "
                f"timeout={timed_out.exists()} socket={socket_path.exists()} "
                f"state={parse_kv(state_path)} "
                f"engine_alive={pid_alive(db_pid, db_start) if db_pid else False} "
                f"lease_locked={lease_is_locked(lease) if lease.exists() else 'missing'} "
                f"launch_records={len(support.engine_launch_records(launch))} "
                f"wrapper_records={len(support.wrapper_records(wrapper_marker))}")

        try:
            try:
                state = wait_state(stack, "running", proc, timeout=25)
            except CheckFailure as exc:
                snapshot = diagnostics()
                out, err = support.reap_process(proc)
                check(False, f"DEATH_SHUTDOWN_START_FAILED {exc} {snapshot} "
                             f"out={(out or '')[-300:]!r} "
                             f"err={(err or '')[-300:]!r}")
            sup_pid = int(state["supervisor_pid"])
            sup_start = state["supervisor_start"]
            db_pid = int(state["db_pid"])
            db_start = state["db_start"]
            check(len(support.engine_launch_records(
                launch, "shutdown_window")) == 1 and
                  len(support.wrapper_records(
                      wrapper_marker, "shutdown_wrapper")) == 1,
                  f"DEATH_SHUTDOWN_START_RECORDS {diagnostics()}")
            check(not ready.exists(),
                  f"DEATH_SHUTDOWN_UNLINK_EARLY {diagnostics()}")
            check(socket_path.exists(),
                  f"DEATH_SHUTDOWN_SOCKET_MISSING {diagnostics()}")
            lease_stat = os.lstat(lease)
            check(lease_resolved in runtime_fd_targets(db_pid),
                  f"DEATH_SHUTDOWN_ENGINE_LEASE_FD_MISSING {diagnostics()}")
            os.kill(sup_pid, signal.SIGTERM)
            reached = support.wait_marker(ready, timeout=15, proc=proc)
            if not reached:
                snapshot = diagnostics()
                out, err = support.reap_process(proc)
                check(False, f"DEATH_SHUTDOWN_UNLINK_NOT_REACHED {snapshot} "
                             f"out={(out or '')[-300:]!r} "
                             f"err={(err or '')[-300:]!r}")
            check(not timed_out.exists(),
                  f"DEATH_SHUTDOWN_UNLINK_HOOK_TIMEOUT {diagnostics()}")
            check(not socket_path.exists(),
                  f"DEATH_SHUTDOWN_SOCKET_STILL_PRESENT {diagnostics()}")
            check(pid_alive(sup_pid, sup_start),
                  f"DEATH_SHUTDOWN_SUPERVISOR_ALREADY_GONE {diagnostics()}")
            check(pid_alive(db_pid, db_start),
                  f"DEATH_SHUTDOWN_ENGINE_ALREADY_GONE {diagnostics()}")
            check(lease.exists() and lease_is_locked(lease),
                  f"DEATH_SHUTDOWN_LEASE_NOT_HELD {diagnostics()}")
            check(lease_resolved in runtime_fd_targets(db_pid),
                  f"DEATH_SHUTDOWN_LEASE_FD_LOST {diagnostics()}")
            os.kill(sup_pid, signal.SIGKILL)
            proc.communicate(timeout=10)
            check(pid_alive(db_pid, db_start),
                  f"DEATH_SHUTDOWN_ENGINE_DIED {diagnostics()}")
            check(lease.exists() and lease_is_locked(lease),
                  f"DEATH_SHUTDOWN_LEASE_LOST {diagnostics()}")
            check(lease_resolved in runtime_fd_targets(db_pid),
                  f"DEATH_SHUTDOWN_LEASE_FD_LOST_AFTER_KILL {diagnostics()}")
            for role in ("auth", "world"):
                role_pid = int(state[f"{role}_pid"])
                role_start = state[f"{role}_start"]
                check(wait_gone(role_pid, role_start, timeout=10),
                      f"DEATH_SHUTDOWN_{role.upper()}_LEFT {diagnostics()}")
            state_path.unlink(missing_ok=True)
            env2, launch2, wrapper2 = second_supervisor_env(
                window_root, "shutdown")
            try:
                run_expect_error(
                    binary, stack, engine_wrapper, auth_bin, world_bin,
                    auth_port, world_port, "RECOVERY_DB_IN_USE", env=env2,
                    startup_timeout=5, shutdown_timeout=2)
            except CheckFailure as exc:
                check(False, f"DEATH_SHUTDOWN_SECOND_SUPERVISOR_FAILED {exc} "
                             f"{diagnostics()} "
                             f"second_launch={support.engine_launch_records(launch2)!r} "
                             f"second_wrapper={support.wrapper_records(wrapper2)!r}")
            check(len(support.engine_launch_records(launch2)) == 0 and
                  len(support.wrapper_records(wrapper2)) == 0,
                  f"DEATH_SHUTDOWN_SECOND_ENGINE_LAUNCHED "
                  f"{support.engine_launch_records(launch2)!r} "
                  f"{support.wrapper_records(wrapper2)!r}")
            check(pid_alive(db_pid, db_start),
                  f"DEATH_SHUTDOWN_ENGINE_LOST {diagnostics()}")
            check(lease.exists() and lease_is_locked(lease),
                  f"DEATH_SHUTDOWN_LEASE_LOST_SECOND {diagnostics()}")
            after_lease = os.lstat(lease)
            check((after_lease.st_dev, after_lease.st_ino) ==
                  (lease_stat.st_dev, lease_stat.st_ino),
                  f"DEATH_SHUTDOWN_LEASE_REPLACED {diagnostics()}")
            check(not socket_path.exists(),
                  f"DEATH_SHUTDOWN_SECOND_CREATED_SOCKET {diagnostics()}")
            go.write_text("go\n", encoding="utf-8")
            check(wait_gone(db_pid, db_start, timeout=15),
                  f"DEATH_SHUTDOWN_ENGINE_DID_NOT_EXIT {diagnostics()}")
            check(wait_lease_unlocked(lease, timeout=10),
                  f"DEATH_SHUTDOWN_LEASE_STILL_HELD {diagnostics()}")
            leftovers = support.wait_no_fixture_processes(
                root, timeout=10, settle=0.3)
            check(not leftovers,
                  f"DEATH_SHUTDOWN_LEFTOVER "
                  f"{support.describe_fixture_processes(leftovers)}")
            check(not socket_path.exists(),
                  f"DEATH_SHUTDOWN_SOCKET_LEFT {diagnostics()}")
            record_case(
                "supervisor_death_during_shutdown_after_socket_unlink")
        finally:
            if ready.exists() and not go.exists():
                try:
                    go.write_text("go\n", encoding="utf-8")
                except OSError:
                    pass
            support.kill_fixture_processes(root, timeout=5)
            support.reap_process(proc)

    try:
        window_prebind()
        window_shutdown()
    finally:
        support.kill_fixture_processes(root, timeout=5)
        if saved_state is not None:
            state_path.write_bytes(saved_state)
            state_path.chmod(saved_mode)
        else:
            state_path.unlink(missing_ok=True)
        socket_path.unlink(missing_ok=True)


def verify_unleased_live_db_refusal(binary, init_module, stack, engine,
                                    auth_bin, world_bin, auth_port, world_port):
    lease = stack / "run/.mariadb.lease"
    socket = stack / "run/db.sock"
    creds = parse_kv(stack / "config/db-credentials")
    cnf = stack / "run/unleased-client.cnf"
    init_module.write_client_cnf(cnf, str(socket), creds["DB_USER"],
                                 creds["DB_PASSWORD"])
    server = init_module.start_server(
        engine, stack / "config/mariadb.cnf",
        stack / "log/unleased-db.log")
    try:
        init_module.wait_server(DEFAULT_CLIENT, cnf, str(socket), server)
        check(socket.exists(), "UNLEASED_UDB_SOCKET_MISSING")
        check(lease.exists() and not lease_is_locked(lease),
              "UNLEASED_DB_LEASE_PRECONDITION")
        lease_stat = lease.stat()
        run_expect_error(binary, stack, engine, auth_bin, world_bin,
                         auth_port, world_port, "RECOVERY_DB_IN_USE",
                         startup_timeout=10, shutdown_timeout=2)
        check(socket.exists(), "UNLEASED_DB_SOCKET_REMOVED")
        check(lease.exists(), "UNLEASED_DB_LEASE_UNLINKED")
        after = lease.stat()
        check((after.st_dev, after.st_ino) ==
              (lease_stat.st_dev, lease_stat.st_ino),
              "UNLEASED_DB_LEASE_REPLACED")
        lease.unlink()
        run_expect_error(binary, stack, engine, auth_bin, world_bin,
                         auth_port, world_port, "RECOVERY_DB_IN_USE",
                         startup_timeout=10, shutdown_timeout=2)
        check(socket.exists(), "UNLEASED_ABSENT_LEASE_SOCKET_REMOVED")
        check(not lease.exists(), "UNLEASED_ABSENT_LEASE_CREATED")
    finally:
        init_module.stop_server(server)
    emit("unleased_live_db_refused_socket_preserved=ok host_only=yes")


def verify_orphan_lease_and_fd_regressions(binary, init_module, stack, engine,
                                           auth_bin, world_bin, auth_port,
                                           world_port):
    lease = stack / "run/.mariadb.lease"
    socket = stack / "run/db.sock"
    proc, state = start_and_wait(binary, stack, engine, auth_bin, world_bin,
                                 auth_port, world_port)
    try:
        db_pid = int(state["db_pid"])
        db_start = state["db_start"]
        sup_pid = int(state["supervisor_pid"])
        auth_pid = int(state["auth_pid"])
        world_pid = int(state["world_pid"])
        lease_text = str(lease)
        db_fds = runtime_fd_targets(db_pid)
        sup_fds = runtime_fd_targets(sup_pid)
        auth_fds = runtime_fd_targets(auth_pid)
        world_fds = runtime_fd_targets(world_pid)
        check(lease_text in db_fds or any(t.endswith("/.mariadb.lease") for t in db_fds),
              f"DB_LEASE_FD_MISSING {db_fds}")
        check(lease_text in sup_fds or any(t.endswith("/.mariadb.lease") for t in sup_fds),
              f"RUNTIME_LEASE_FD_MISSING {sup_fds}")
        for role, targets in (("auth", auth_fds), ("world", world_fds)):
            check(not any(t.endswith("/.mariadb.lease") for t in targets),
                  f"{role.upper()}_INHERITED_LEASE {targets}")
        emit("lease_fd_inheritance_boundary=ok host_only=yes")

        os.kill(db_pid, signal.SIGSTOP)
        os.kill(sup_pid, signal.SIGKILL)
        proc.communicate(timeout=15)
        proc = None
        check(pid_alive(db_pid, db_start), "STOPPED_DB_NOT_ORPHANED")
        for role in ("auth", "world"):
            pid = int(state[f"{role}_pid"])
            start = state[f"{role}_start"]
            check(wait_gone(pid, start, timeout=10),
                  f"ORPHAN_{role.upper()}_NOT_RELEASED")
        check(lease.exists(), "ORPHAN_LEASE_MISSING")
        check(lease_is_locked(lease), "ORPHAN_LEASE_NOT_HELD")
        run_expect_error(binary, stack, engine, auth_bin, world_bin,
                         auth_port, world_port, "RECOVERY_ORPHAN_ALIVE",
                         startup_timeout=10, shutdown_timeout=1)
        check(pid_alive(db_pid, db_start), "ORPHAN_DB_SIGNALLED_BY_REFUSAL")
        check(socket.exists(), "ORPHAN_SOCKET_REMOVED")
        check(lease_is_locked(lease), "ORPHAN_LEASE_RELEASED_BY_REFUSAL")
        session = os.getsid(db_pid) if Path(f"/proc/{db_pid}").exists() else None
        if session is not None:
            check(session == db_pid, "ORPHAN_DB_PROCESS_GROUP_CHANGED")
        os.kill(db_pid, signal.SIGCONT)
        check(wait_gone(db_pid, db_start, timeout=10),
              "ORPHAN_DB_DID_NOT_EXIT_AFTER_RESUME")
        check(wait_lease_unlocked(lease, timeout=10),
              "ORPHAN_LEASE_NOT_RELEASED_AFTER_EXIT")
        creds = parse_kv(stack / "config/db-credentials")
        cnf = stack / "run/orphan-client.cnf"
        init_module.write_client_cnf(cnf, str(socket), creds["DB_USER"],
                                     creds["DB_PASSWORD"])
        proc, state = start_and_wait(binary, stack, engine, auth_bin, world_bin,
                                     auth_port, world_port)
        check(int(state["db_pid"]) != db_pid, "ORPHAN_DB_NOT_REPLACED")
        query = init_module.query(
            DEFAULT_CLIENT, cnf, "SELECT COUNT(*) FROM auth.realmlist;\n")
        check(query.returncode == 0 and query.stdout.strip() == "1",
              f"ORPHAN_RECOVERY_QUERY_FAILED {query.stdout!r} {query.stderr}")
        stop_runtime(binary, stack)
        proc.communicate(timeout=20)
        check(proc.returncode == 0, "ORPHAN_RECOVERY_STOP_FAILED")
        proc = None
        emit("orphan_supervisor_lease_refusal_recovery=ok host_only=yes")
    finally:
        if proc is not None and proc.poll() is None:
            try:
                proc.kill()
                proc.communicate(timeout=10)
            except Exception:
                pass


def verify_db_kill_runtime_state_distinction(binary, init_module, stack,
                                             engine, auth_bin, world_bin,
                                             auth_port, world_port):
    lease = stack / "run/.mariadb.lease"
    proc, state = start_and_wait(binary, stack, engine, auth_bin, world_bin,
                                 auth_port, world_port, restart_attempts=1,
                                 restart_backoff=3)
    try:
        old_db = (int(state["db_pid"]), state["db_start"])
        os.kill(old_db[0], signal.SIGKILL)
        deadline = time.time() + 8
        observed = None
        while time.time() < deadline:
            values = parse_kv(stack / "run/runtime.state")
            if values.get("last_error") == "DB_EXITED" and \
                    values.get("db_state") == "stopped" and \
                    values.get("state") in ("starting", "degraded"):
                observed = values
                break
            check(proc.poll() is None or values.get("state") == "degraded",
                  f"DB_KILL_RUNTIME_EXITED_UNEXPECTED {values}")
            time.sleep(0.05)
        check(observed is not None, "DB_KILL_STATE_NOT_OBSERVED")
        check(proc.poll() is None or observed.get("state") == "degraded",
              "DB_KILL_RUNTIME_NOT_REPORTED_ACTIVE")
        check(lease.exists() and lease_is_locked(lease),
              "DB_KILL_RUNTIME_LEASE_LOST")
        for role in ("auth", "world"):
            pid = int(observed[f"{role}_pid"]) if observed.get(f"{role}_pid") else 0
            start = observed.get(f"{role}_start", "")
            if pid and start:
                check(not pid_alive(pid, start),
                      f"DB_KILL_{role.upper()}_STILL_ALIVE")
        final = wait_state(stack, "running", proc, timeout=20)
        check(int(final["db_pid"]) != old_db[0], "DB_KILL_DB_NOT_RESTARTED")
        creds = parse_kv(stack / "config/db-credentials")
        cnf = stack / "run/db-kill-client.cnf"
        init_module.write_client_cnf(cnf, str(stack / "run/db.sock"),
                                     creds["DB_USER"], creds["DB_PASSWORD"])
        query = init_module.query(
            DEFAULT_CLIENT, cnf, "SELECT COUNT(*) FROM auth.realmlist;\n")
        check(query.returncode == 0 and query.stdout.strip() == "1",
              f"DB_KILL_RECOVERY_QUERY_FAILED {query.stdout!r} {query.stderr}")
        emit("db_kill_reports_degraded_db_while_runtime_active=ok host_only=yes")
        stop_runtime(binary, stack)
        proc.communicate(timeout=20)
        check(proc.returncode == 0, "DB_KILL_RECOVERY_STOP_FAILED")
        proc = None
    finally:
        if proc is not None and proc.poll() is None:
            try:
                proc.kill()
                proc.communicate(timeout=10)
            except Exception:
                pass


def verify_delayed_world_adoption(binary, root, engine, auth_bin, world_bin,
                                 auth_port, world_port, order_file):
    started = time.time()
    proc, state = start_and_wait(binary, root, engine, auth_bin, world_bin,
                                 auth_port, world_port,
                                 env={"FAKE_WORLD_START_DELAY": "3",
                                      "FAKE_ORDER_FILE": str(order_file)},
                                 startup_timeout=10)
    check(time.time() - started >= 2.5,
          "WORLD_DELAY_NOT_HONORED")
    status = status_runtime(binary, root)
    check("COMPANION_RUNTIME_STATUS state=running" in status and
          "world=ready" in status, f"DELAYED_WORLD_STATUS {status}")
    verify_listener_channel_protocol(state, root, auth_port, world_port)
    stop_runtime(binary, root)
    out, err = proc.communicate(timeout=20)
    check(proc.returncode == 0 and "COMPANION_RUNTIME_STOPPED" in out,
          f"DELAYED_WORLD_STOP rc={proc.returncode} out={out[-300:]!r} err={err[-300:]!r}")
    emit("world_delayed_adoption=ok host_only=yes")

    run_env = os.environ.copy()
    run_env.update({"FAKE_WORLD_START_DELAY": "20",
                    "FAKE_ORDER_FILE": str(order_file)})
    proc = subprocess.Popen(
        runtime_args(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, startup_timeout=30),
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=run_env)
    deadline = time.time() + 8
    while time.time() < deadline:
        state = parse_kv(root / "run/runtime.state")
        if state.get("state") == "starting" and \
                state.get("supervisor_pid") == str(proc.pid) and \
                state.get("db_state") == "ready" and \
                state.get("auth_state") == "ready" and \
                state.get("world_state") == "spawning":
            break
        check(proc.poll() is None,
              f"STOP_DURING_DELAY_EXITED_EARLY rc={proc.returncode}")
        time.sleep(0.1)
    check(parse_kv(root / "run/runtime.state").get("state") == "starting",
          f"STOP_DURING_DELAY_NOT_STARTING "
          f"{parse_kv(root / 'run/runtime.state')}")
    started = time.time()
    stop_runtime(binary, root)
    out, err = proc.communicate(timeout=20)
    check(time.time() - started < 8, "STOP_DURING_DELAY_NOT_RESPONSIVE")
    final = parse_kv(root / "run/runtime.state")
    check(proc.returncode == 0 and "COMPANION_RUNTIME_STOPPED" in out and
          final.get("state") == "stopped" and not final.get("last_error"),
          f"STOP_DURING_DELAY_FAILED rc={proc.returncode} state={final} "
          f"out={out[-300:]!r} err={err[-300:]!r}")
    check(not (root / "run/db.sock").exists(), "STOP_DURING_DELAY_SOCKET_LEFT")
    emit("world_stop_during_delay=ok host_only=yes")

    started = time.time()
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "WORLD_LISTENER_START_TIMEOUT",
                     env={"FAKE_WORLD_MODE": "ready",
                          "FAKE_WORLD_START_DELAY": "20",
                          "FAKE_ORDER_FILE": str(order_file)},
                     startup_timeout=10)
    check(time.time() - started < 21, "WORLD_DELAY_TIMEOUT_NOT_BOUNDED")
    check("stage=world_loading_quiet" in
          (root / "log/runtime.log").read_text(encoding="utf-8"),
          "WORLD_DELAY_TIMEOUT_REASON_MISSING")
    state = parse_kv(root / "run/runtime.state")
    check(state.get("state") == "degraded" and
          state.get("last_error") == "WORLD_LISTENER_START_TIMEOUT",
          f"WORLD_DELAY_TIMEOUT_STATE {state}")
    emit("world_listener_start_timeout=ok host_only=yes")

    started = time.time()
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "WORLD_EXITED",
                     env={"FAKE_WORLD_MODE": "exit_delayed",
                          "FAKE_WORLD_START_DELAY": "2",
                          "FAKE_ORDER_FILE": str(order_file)},
                     startup_timeout=10)
    check(time.time() - started < 8, "WORLD_EXIT_DURING_DELAY_NOT_BOUNDED")
    state = parse_kv(root / "run/runtime.state")
    check(state.get("state") == "degraded" and
          state.get("last_error") == "WORLD_EXITED",
          f"WORLD_EXIT_DURING_DELAY_STATE {state}")
    emit("world_exit_during_delay=ok host_only=yes")
    check(not (root / "run/db.sock").exists(), "DELAY_FAILURE_SOCKET_LEFT")


def verify_long_world_loading(binary, root, engine, auth_bin, world_bin,
                              auth_port, world_port, order_file):
    """Loading may take longer than startup_timeout while it makes progress."""
    def launch(loading, seconds, startup_timeout, **options):
        env = os.environ.copy()
        env.update({"FAKE_WORLD_START_DELAY": str(seconds),
                    "FAKE_WORLD_LOADING": loading,
                    "FAKE_ORDER_FILE": str(order_file)})
        return subprocess.Popen(
            runtime_args(binary, root, engine, auth_bin, world_bin, auth_port,
                         world_port, startup_timeout, **options),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env)

    for loading, seconds, startup_timeout in (("log", 9, 4), ("work", 16, 7)):
        proc = launch(loading, seconds, startup_timeout)
        started = time.time()
        steps = set()
        oldest = 0.0
        while time.time() - started < seconds + 12:
            state = parse_kv(root / "run/runtime.state")
            if state.get("supervisor_pid") == str(proc.pid):
                steps.add(state.get("world_step", ""))
                oldest = max(oldest, time.monotonic() -
                             int(state["heartbeat_ms"]) / 1000)
                if state.get("state") == "running":
                    break
            check(proc.poll() is None,
                  f"LONG_LOADING_ENDED {loading} rc={proc.returncode}")
            time.sleep(0.1)
        check(state.get("state") == "running" and
              state.get("restart_count") == "0" and
              time.time() - started > seconds - 1,
              f"LONG_LOADING_NOT_RUNNING {loading} {state}")
        check(oldest < 4, f"LONG_LOADING_HEARTBEAT {loading} {oldest}")
        check(steps == ({"", "item_set_names"} if loading == "log" else {""}),
              f"LONG_LOADING_STEPS {loading} {steps}")
        stop_runtime(binary, root)
        proc.communicate(timeout=20)
        check(proc.returncode == 0, f"LONG_LOADING_STOP {loading}")
    emit("world_long_loading=ok host_only=yes")

    # Progress without end: one attempt until the limit, no second one.
    started = time.time()
    proc = launch("log", 90, 4, restart_attempts=2,
                  extras=["--world-load-extra", "5"])
    _, err = proc.communicate(timeout=40)
    took = time.time() - started
    state = parse_kv(root / "run/runtime.state")
    check(proc.returncode == 1 and 17 <= took < 30 and
          "code=WORLD_LISTENER_START_TIMEOUT" in err and
          "detail=stage=world_loading_limit_after_item_set_names" in err and
          state.get("state") == "degraded" and
          state.get("restart_count") == "0",
          f"ENDLESS_LOADING rc={proc.returncode} took={took:.1f} {err} {state}")
    emit("world_loading_limit=ok host_only=yes")


def can_connect(host, port):
    try:
        with socket.create_connection((host, port), timeout=2):
            return True
    except OSError:
        return False


def verify_local_network_mode(binary, root, engine, auth_bin, world_bin,
                              auth_port, world_port):
    """The ports listen on the one chosen address and nowhere else.

    127.0.0.2 stands for the local network: test hosts often have none, and
    only builds for such hosts accept it.
    """
    lan = "127.0.0.2"
    files = [root / "config/authserver.conf", root / "config/worldserver.conf"]
    originals = [path.read_text(encoding="utf-8") for path in files]

    def bind(address):
        for path, text in zip(files, originals):
            changed = text.replace('BindIP = "127.0.0.1"',
                                   f'BindIP = "{address}"')
            check(changed != text or address == "127.0.0.1", "LAN_CONFIG_SETUP")
            path.write_text(changed, encoding="utf-8")

    def refused(code, address):
        run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                         world_port, code,
                         extras=["--bind-address", address] if address else None)

    try:
        # The files and the command have to agree, whichever is open.
        refused("CONFIG_INVALID", lan)
        bind(lan)
        refused("CONFIG_INVALID", None)
        for path, text in zip(files, originals):
            path.write_text(text, encoding="utf-8")
            refused("CONFIG_INVALID", lan)
            bind(lan)
        for address in ("0.0.0.0", "8.8.8.8", "100.64.0.1", "localhost"):
            refused("INVALID_ARGUMENT", address)
        # An address this device does not have.
        bind("192.168.213.77")
        refused("LAN_ADDRESS_MISSING", "192.168.213.77")

        bind(lan)
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as blocker:
            blocker.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            blocker.bind((lan, auth_port))
            blocker.listen(1)
            refused("AUTH_PORT_IN_USE", lan)
        proc, state = start_and_wait(binary, root, engine, auth_bin, world_bin,
                                     auth_port, world_port,
                                     extras=["--bind-address", lan])
        check(state["auth_listener_state"] == "verified" and
              state["world_listener_state"] == "verified",
              f"LAN_LISTENERS {state}")
        for port in (auth_port, world_port):
            check(can_connect(lan, port) and
                  not can_connect("127.0.0.1", port),
                  f"LAN_PORT_NOT_ON_ONE_ADDRESS {port}")
        # Who asks for proof has to expect the same address.
        question = (f"VERIFY {state['listener_verify_token']} "
                    f"{state['auth_listener_generation']} "
                    f"{state['world_listener_generation']} "
                    f"{auth_port} {world_port}")
        for expected in ("", " 127.0.0.1", " 192.168.213.77", " 0.0.0.0"):
            answer = query_verify(root, question + expected + "\n")
            check(answer == "ERR LISTENER_IDENTITY_MISMATCH\n",
                  f"LAN_PROOF_FOR{expected} {answer!r}")
        answer = query_verify(root, f"{question} {lan}\n")
        check(answer.startswith("OK "), f"LAN_PROOF {answer!r}")
        stop_runtime(binary, root)
        proc.communicate(timeout=20)
        check(proc.returncode == 0, "LAN_STOP_FAILED")
        check(not can_connect(lan, auth_port), "LAN_PORT_LEFT_OPEN")
    finally:
        for path, text in zip(files, originals):
            path.write_text(text, encoding="utf-8")
    proc, _ = start_and_wait(binary, root, engine, auth_bin, world_bin,
                             auth_port, world_port)
    for port in (auth_port, world_port):
        check(can_connect("127.0.0.1", port) and not can_connect(lan, port),
              f"LOCAL_ONLY_AGAIN {port}")
    stop_runtime(binary, root)
    proc.communicate(timeout=20)
    emit("local_network_mode=ok host_only=yes")


def verify_closed_doors(binary, root, engine, auth_bin, world_bin, auth_port,
                        world_port):
    """No start with a database on the network or an open remote console."""
    for name, line, instead in (
            ("mariadb.cnf", "skip-networking\n", ""),
            ("mariadb.cnf", "bind-address=127.0.0.1\n",
             "bind-address=0.0.0.0\n"),
            ("worldserver.conf", "Ra.Enable = 0\n", "Ra.Enable = 1\n"),
            ("worldserver.conf", "SOAP.Enabled = 0\n", "SOAP.Enabled = 1\n"),
            ("worldserver.conf", 'SOAP.IP = "127.0.0.1"\n',
             'SOAP.IP = "0.0.0.0"\n')):
        path = root / "config" / name
        original = path.read_text(encoding="utf-8")
        check(original.count(line) == 1, f"CLOSED_DOOR_LINE {line!r}")
        path.write_text(original.replace(line, instead), encoding="utf-8")
        try:
            run_expect_error(binary, root, engine, auth_bin, world_bin,
                             auth_port, world_port, "CONFIG_INVALID")
        finally:
            path.write_text(original, encoding="utf-8")
        check(not (root / "run/db.sock").exists(), "CLOSED_DOOR_DB_STARTED")
    emit("closed_doors_required=ok host_only=yes")


def verify_failures(binary, root, engine, auth_bin, world_bin, auth_port, world_port,
                    order_file, manifest_module):
    extra_result = root / "extra-listener-result.txt"
    proc, state = start_and_wait(binary, root, engine, auth_bin, world_bin,
                                 auth_port, world_port,
                                 env={"FAKE_ORDER_FILE": str(order_file),
                                      "FAKE_EXTRA_LISTENER_RESULT": str(extra_result)})
    deadline = time.time() + 5
    while time.time() < deadline and not extra_result.exists():
        time.sleep(0.1)
    lines = extra_result.read_text(encoding="utf-8").splitlines()
    check("auth:blocked:1" in lines and "world:blocked:1" in lines,
          f"EXTRA_LISTENER_NOT_BLOCKED {lines}")
    stop_runtime(binary, root)
    out, err = proc.communicate(timeout=20)
    check(proc.returncode == 0, f"EXTRA_LISTENER_STOP_RC rc={proc.returncode} err={err}")
    emit("extra_listener_bind_listen_blocked=ok host_only=yes")

    for role, mode, expected in (
            ("auth", "wrong_port", "AUTH_LISTENER_INVALID"),
            ("world", "wrong_port", "WORLD_LISTENER_INVALID"),
            ("world", "wrong_role", "WORLD_LISTENER_INVALID"),
            ("world", "stale_generation", "WORLD_LISTENER_INVALID"),
            ("world", "extra_fd", "WORLD_LISTENER_INVALID"),
            ("world", "bad_verify", "WORLD_LISTENER_REVOKED"),
            ("world", "ignore_verify", "WORLD_LISTENER_REVOKED"),
            ("world", "close_proof_later", "WORLD_LISTENER_REVOKED")):
        run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                         world_port, expected,
                         env={"FAKE_ORDER_FILE": str(order_file),
                              f"FAKE_{role.upper()}_LISTENER_MODE": mode},
                         startup_timeout=10)
    emit("listener_protocol_negative_and_revoke_cases=ok host_only=yes")
    proc = run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                            world_port, "PLAYERBOTS_CONFIG_FAILED",
                            env={"FAKE_WORLD_MODE": "playerbots_fail",
                                 "FAKE_ORDER_FILE": str(order_file)})
    state = parse_kv(root / "run/runtime.state")
    check(state.get("state") == "degraded" and
          state.get("last_error") == "PLAYERBOTS_CONFIG_FAILED", f"FAIL_STATE {state}")
    check(not (root / "run/db.sock").exists(), "FAIL_SOCKET_LEFT")
    emit("playerbots_config_failure_cleanup=ok host_only=yes")

    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "WORLD_EXITED",
                     env={"FAKE_WORLD_MODE": "exit",
                          "FAKE_ORDER_FILE": str(order_file)})
    state = parse_kv(root / "run/runtime.state")
    check(state.get("state") == "degraded" and
          state.get("last_error") == "WORLD_EXITED", f"EXIT_STATE {state}")
    emit("world_early_exit_cleanup=ok host_only=yes")

    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "WORLD_READY_TIMEOUT",
                     env={"FAKE_WORLD_MODE": "no_marker",
                          "FAKE_ORDER_FILE": str(order_file)},
                     startup_timeout=12)
    emit("world_readiness_timeout_cleanup=ok host_only=yes")

    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as blocker:
        blocker.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        blocker.bind(("127.0.0.1", auth_port))
        blocker.listen(1)
        run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                         world_port, "AUTH_PORT_IN_USE")
    emit("port_collision_rejected=ok host_only=yes")

    lock_fd = os.open(root / "run/.runtime.lock", os.O_RDWR | os.O_CREAT, 0o600)
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                         world_port, "RUNTIME_LOCKED")
    finally:
        fcntl.flock(lock_fd, fcntl.LOCK_UN)
        os.close(lock_fd)
    emit("lock_contention_rejected=ok host_only=yes")

    auth_conf = root / "config/authserver.conf"
    original = auth_conf.read_text(encoding="utf-8")
    auth_conf.write_text(original.replace('BindIP = "127.0.0.1"', 'BindIP = "0.0.0.0"'),
                         encoding="utf-8")
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "CONFIG_INVALID")
    auth_conf.write_text(original, encoding="utf-8")
    auth_conf.chmod(0o644)
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "CONFIG_PERMISSIONS")
    auth_conf.chmod(0o600)

    playerbots = root / "config/playerbots.conf"
    saved = root / "run/playerbots.saved"
    shutil.move(playerbots, saved)
    playerbots.symlink_to(saved)
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "UNSAFE_PATH")
    playerbots.unlink()
    shutil.move(saved, playerbots)

    marker = root / "dbdata/.loa-init-complete"
    saved_marker = root / "run/marker.saved"
    shutil.move(marker, saved_marker)
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "DB_INIT_MARKER_INVALID")
    shutil.move(saved_marker, marker)
    journal = root / "run/.restore-journal"
    journal.write_text("format=loa-restore-journal/v1\n", encoding="utf-8")
    journal.chmod(0o600)
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "RESTORE_JOURNAL_PRESENT")
    journal.unlink()
    emit("unsafe_config_permissions_symlink_marker_journal_rejected=ok host_only=yes")

    data = root / "game-data"
    map_file = data / "maps/0001_01_01.map"
    original_map = map_file.read_bytes()
    map_file.write_bytes(original_map + b"x")
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "GAME_DATA_HASH_MISMATCH")
    map_file.write_bytes(original_map)
    (data / "maps/extra.map").write_bytes(b"extra")
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "GAME_DATA_EXTRA_FILE")
    (data / "maps/extra.map").unlink()
    map_file.rename(root / "run/map.saved")
    map_file.symlink_to(root / "run/map.saved")
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "GAME_DATA_UNSAFE")
    map_file.unlink()
    (root / "run/map.saved").rename(map_file)
    map_file.unlink()
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "GAME_DATA_MISSING")
    make_game_data(root, manifest_module, placeholder_map=True)
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "GAME_DATA_PLACEHOLDER")
    make_game_data(root, manifest_module)
    marker_file = data / ".loa-game-data-staged.json"
    saved_marker = marker_file.read_text(encoding="utf-8")
    marker_file.write_text(saved_marker.replace('"enUS"', '"enGB"'), encoding="utf-8")
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "GAME_DATA_MARKER_INVALID")
    marker_file.write_text(saved_marker, encoding="utf-8")
    manifest_file = root / "config/game-data-manifest.json"
    saved_manifest = manifest_file.read_text(encoding="utf-8")
    manifest_file.write_text(saved_manifest.replace('loa-game-data-manifest/v1',
                                                     'loa-game-data-manifest/v2'),
                             encoding="utf-8")
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "GAME_DATA_MANIFEST_INVALID")
    manifest_file.write_text(saved_manifest, encoding="utf-8")
    sidecar_file = data / "dbc/terrain-coverage.json"
    saved_sidecar = sidecar_file.read_bytes()
    tampered = json.loads(saved_sidecar.decode("utf-8"))
    tampered["expected_tiles"] = 99
    sidecar_file.write_text(json.dumps(tampered, indent=2, sort_keys=True) + "\n",
                            encoding="utf-8")
    tampered_manifest = manifest_module.create_manifest(
        data, 18414, "enUS", {"source": "synthetic-fixture"})
    manifest_file.write_text(
        json.dumps(tampered_manifest, indent=2, sort_keys=True) + "\n",
        encoding="utf-8")
    marker_file.write_text(json.dumps({
        "schema": "loa-game-data-staged/v1",
        "manifest_sha256": manifest_module.manifest_digest(tampered_manifest),
        "build": 18414,
        "locale": "enUS",
        "files": len(tampered_manifest["files"]),
    }, sort_keys=True, separators=(",", ":")) + "\n", encoding="utf-8")
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "TERRAIN_SIDECAR_MISMATCH")
    sidecar_file.write_bytes(saved_sidecar)
    make_game_data(root, manifest_module)
    emit("game_data_manifest_hash_extra_symlink_missing_placeholder_rejected=ok host_only=yes")


def verify_restart(binary, root, engine, auth_bin, world_bin, auth_port, world_port,
                   order_file):
    once = root / "world-once"
    env = os.environ.copy()
    env.update({"FAKE_WORLD_MODE": "exit_once",
                "FAKE_WORLD_ONCE_FILE": str(once),
                "FAKE_ORDER_FILE": str(order_file)})
    proc = subprocess.Popen(
        runtime_args(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, startup_timeout=10, restart_attempts=2,
                     restart_backoff=1),
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env)
    deadline = time.monotonic() + 45
    state = {}
    while time.monotonic() < deadline:
        state = parse_kv(root / "run/runtime.state")
        if state.get("state") == "running":
            break
        if proc.poll() is not None:
            out, err = proc.communicate()
            raise CheckFailure(f"RESTART_EXITED rc={proc.returncode} out={out!r} err={err!r}")
        time.sleep(0.1)
    check(state.get("state") == "running", f"RESTART_NOT_READY {state}")
    check(once.exists(), "RESTART_FAULT_NOT_TRIGGERED")
    check(state.get("restart_count") == "1", f"RESTART_COUNT {state}")
    # A running server that is killed: restarted, and the cause is on record.
    os.kill(int(state["world_pid"]), signal.SIGKILL)
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline and proc.poll() is None:
        state = parse_kv(root / "run/runtime.state")
        if (state.get("state"), state.get("restart_count")) == ("running", "2"):
            break
        time.sleep(0.1)
    check(state.get("state") == "running" and
          state.get("restart_count") == "2", f"RESTART_AFTER_KILL {state}")
    check("restart after service exit WORLD_EXITED stage=world_signal numeric=9"
          in (root / "log/runtime.log").read_text(encoding="utf-8"),
          "RESTART_CAUSE_NOT_LOGGED")
    for name in ("db", "auth", "world"):
        check(pid_alive(int(state[f"{name}_pid"]), state[f"{name}_start"]),
              f"RESTART_{name.upper()}_NOT_ALIVE")
    stop_runtime(binary, root)
    out, err = proc.communicate(timeout=20)
    check(proc.returncode == 0, f"RESTART_STOP_RC rc={proc.returncode} err={err}")
    check("COMPANION_RUNTIME_READY" in out and "COMPANION_RUNTIME_STOPPED" in out,
          f"RESTART_MARKERS out={out!r}")
    final = parse_kv(root / "run/runtime.state")
    check(final.get("state") == "stopped" and final.get("restart_count") == "2"
          and not final.get("last_detail"), f"RESTART_FINAL {final}")
    emit("world_crash_auto_restart=ok host_only=yes")

    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "WORLD_EXITED",
                     env={"FAKE_WORLD_MODE": "exit",
                          "FAKE_ORDER_FILE": str(order_file),
                          "FAKE_WORLD_ONCE_FILE": str(root / "unused")},
                     restart_attempts=1, restart_backoff=1)
    exhausted = parse_kv(root / "run/runtime.state")
    check(exhausted.get("state") == "degraded" and
          exhausted.get("restart_count") == "1" and
          exhausted.get("last_error") == "WORLD_EXITED" and
          exhausted.get("last_detail") == "stage=world_exit numeric=3",
          f"RESTART_EXHAUSTED {exhausted}")
    emit("restart_attempts_bounded=ok host_only=yes")

    stale_marker = root / "world-stale-ready"
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "WORLD_READY_TIMEOUT",
                     env={"FAKE_WORLD_MODE": "stale_ready_once",
                          "FAKE_WORLD_ONCE_FILE": str(stale_marker),
                          "FAKE_ORDER_FILE": str(order_file)},
                     startup_timeout=10, restart_attempts=1,
                     restart_backoff=1)
    stale_state = parse_kv(root / "run/runtime.state")
    check(stale_state.get("state") == "degraded" and
          stale_state.get("restart_count") == "1" and
          stale_state.get("last_error") == "WORLD_READY_TIMEOUT",
          f"STALE_READY_STATE {stale_state}")
    emit("restart_ignores_stale_world_ready_log=ok host_only=yes")


def write_power_state(path, seq, plugged, level, power_save):
    path.write_text(
        f"version=1\nseq={seq}\nplugged={plugged}\nlevel={level}\n"
        f"power_save={power_save}\n", encoding="utf-8")
    path.chmod(0o600)


def verify_power_policies(binary, root, engine, auth_bin, world_bin, auth_port,
                          world_port, order_file):
    power = root / "run/power.state"
    activity = root / "run/activity.state"
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "INVALID_ARGUMENT",
                     extras=["--idle-timeout", "999999"])
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "INVALID_ARGUMENT",
                     extras=["--on-power-save", "typo"])
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "INVALID_ARGUMENT",
                     extras=["--power-state-file", str(root / "outside.state")])
    if activity.exists() or activity.is_symlink():
        activity.unlink()
    activity.symlink_to(power)
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "INVALID_ARGUMENT",
                     extras=["--activity-file", str(activity)])
    activity.unlink()
    outside = root / "outside"
    outside.mkdir(exist_ok=True)
    (outside / "power.state").write_text("version=1\n", encoding="utf-8")
    link_dir = root / "run/linkdir"
    if link_dir.exists() or link_dir.is_symlink():
        link_dir.unlink()
    link_dir.symlink_to(outside, target_is_directory=True)
    run_expect_error(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, "INVALID_ARGUMENT",
                     extras=["--power-state-file", str(link_dir / "power.state")])
    link_dir.unlink()
    emit("power_input_validation=ok host_only=yes")

    write_power_state(power, 1, 0, 15, 0)
    proc = run_capture(runtime_args(
        binary, root, engine, auth_bin, world_bin, auth_port, world_port,
        extras=["--power-state-file", str(power),
                "--battery-start-min-percent", "20"]), timeout=20)
    check(proc.returncode == 1, f"POWER_START_REFUSED_RC rc={proc.returncode}")
    check("code=BATTERY_START_REFUSED" in proc.stderr,
          f"POWER_START_REFUSED_CODE {proc.stderr!r}")
    state = parse_kv(root / "run/runtime.state")
    check(state.get("state") == "degraded" and
          state.get("last_error") == "BATTERY_START_REFUSED" and
          state.get("stop_reason") == "battery" and
          state.get("restart_blocked") == "power" and
          state.get("power_state") == "ok" and
          state.get("battery_level") == "15" and not state.get("db_pid"),
          f"POWER_START_REFUSED_STATE {state}")
    emit("power_start_min_refused=ok host_only=yes")

    write_power_state(power, 1, 1, 10, 0)
    order_file.write_text("", encoding="utf-8")
    proc, state = start_and_wait(
        binary, root, engine, auth_bin, world_bin, auth_port, world_port,
        env={"FAKE_ORDER_FILE": str(order_file)},
        extras=["--power-state-file", str(power),
                "--battery-stop-percent", "20",
                "--battery-start-min-percent", "15",
                "--power-debounce", "0"])
    time.sleep(0.5)
    state = parse_kv(root / "run/runtime.state")
    check(state.get("state") == "running" and
          state.get("plugged") == "1" and
          state.get("battery_level") == "10",
          f"POWER_CHARGING_LOW_STATE {state}")
    stop_runtime(binary, root)
    out, err = proc.communicate(timeout=20)
    check(proc.returncode == 0 and "COMPANION_RUNTIME_STOPPED" in out,
          f"POWER_CHARGING_LOW_STOP rc={proc.returncode} out={out!r}")
    order = order_file.read_text(encoding="utf-8").splitlines()
    check("world" in order and "auth" in order and
          order.index("world") < order.index("auth"), f"POWER_STOP_ORDER {order}")
    emit("power_charging_low_allowed=ok host_only=yes")

    write_power_state(power, 1, 0, 80, 0)
    order_file.write_text("", encoding="utf-8")
    proc, state = start_and_wait(
        binary, root, engine, auth_bin, world_bin, auth_port, world_port,
        env={"FAKE_ORDER_FILE": str(order_file)},
        extras=["--power-state-file", str(power),
                "--battery-stop-percent", "20",
                "--power-debounce", "1"])
    write_power_state(power, 2, 0, 10, 0)
    out, err = proc.communicate(timeout=15)
    check(proc.returncode == 0 and "COMPANION_RUNTIME_STOPPED" in out,
          f"POWER_LOW_STOP rc={proc.returncode} err={err!r}")
    final = parse_kv(root / "run/runtime.state")
    check(final.get("state") == "stopped" and
          final.get("stop_reason") == "battery" and
          final.get("restart_blocked") == "0" and
          final.get("power_state") == "ok" and
          final.get("battery_level") == "10",
          f"POWER_LOW_FINAL {final}")
    order = order_file.read_text(encoding="utf-8").splitlines()
    check("world" in order and "auth" in order and
          order.index("world") < order.index("auth"), f"POWER_LOW_ORDER {order}")
    emit("power_battery_stop_debounced=ok host_only=yes")

    write_power_state(power, 1, 0, 80, 0)
    once_file = root / "run/power-restart-once"
    if once_file.exists():
        once_file.unlink()
    run_env = os.environ.copy()
    run_env.update({"FAKE_WORLD_MODE": "exit_once",
                    "FAKE_WORLD_ONCE_FILE": str(once_file)})
    proc = subprocess.Popen(
        runtime_args(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, restart_attempts=2, restart_backoff=3,
                     extras=["--power-state-file", str(power),
                             "--battery-start-min-percent", "20",
                             "--power-debounce", "0"]),
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=run_env)
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        state = parse_kv(root / "run/runtime.state")
        if state.get("restart_count") == "1":
            break
        if proc.poll() is not None:
            out, err = proc.communicate()
            raise CheckFailure(f"POWER_RESTART_EXITED_EARLY rc={proc.returncode} "
                               f"out={out!r} err={err!r}")
        time.sleep(0.1)
    check(state.get("restart_count") == "1",
          f"POWER_RESTART_NOT_REACHED {state}")
    write_power_state(power, 2, 0, 10, 0)
    out, err = proc.communicate(timeout=10)
    check(proc.returncode == 0 and "COMPANION_RUNTIME_STOPPED" in out,
          f"POWER_RESTART_BLOCKED rc={proc.returncode} err={err!r}")
    final = parse_kv(root / "run/runtime.state")
    check(final.get("state") == "stopped" and
          final.get("stop_reason") == "battery" and
          final.get("restart_blocked") == "power" and
          final.get("restart_count") == "1" and
          not final.get("world_pid") and
          final.get("battery_level") == "10",
          f"POWER_RESTART_BLOCKED_FINAL {final}")
    emit("power_restart_backoff_blocked=ok host_only=yes")

    write_power_state(power, 1, 1, 80, 1)
    proc, state = start_and_wait(
        binary, root, engine, auth_bin, world_bin, auth_port, world_port,
        extras=["--power-state-file", str(power), "--on-power-save", "stop",
                "--power-debounce", "1"])
    out, err = proc.communicate(timeout=15)
    check(proc.returncode == 0 and "COMPANION_RUNTIME_STOPPED" in out,
          f"POWER_SAVE_STOP rc={proc.returncode} err={err!r}")
    final = parse_kv(root / "run/runtime.state")
    check(final.get("state") == "stopped" and
          final.get("stop_reason") == "power_save",
          f"POWER_SAVE_FINAL {final}")
    write_power_state(power, 2, 1, 80, 0)
    time.sleep(0.5)
    check("state=stopped" in status_runtime(binary, root),
          "POWER_SAVE_RESTARTED_SPONTANEOUSLY")
    emit("power_save_stop_no_auto_restart=ok host_only=yes")

    if power.exists():
        power.unlink()
    proc, state = start_and_wait(
        binary, root, engine, auth_bin, world_bin, auth_port, world_port,
        extras=["--power-state-file", str(power),
                "--battery-stop-percent", "50",
                "--battery-start-min-percent", "50"])
    time.sleep(0.5)
    state = parse_kv(root / "run/runtime.state")
    check(state.get("state") == "running" and
          state.get("power_state") == "unknown",
          f"POWER_UNKNOWN_STATE {state}")
    stop_runtime(binary, root)
    proc.communicate(timeout=20)
    emit("power_unknown_fails_open=ok host_only=yes")

    write_power_state(power, 1, 1, 80, 0)
    activity.write_text("seq=1\n", encoding="utf-8")
    order_file.write_text("", encoding="utf-8")
    proc, state = start_and_wait(
        binary, root, engine, auth_bin, world_bin, auth_port, world_port,
        env={"FAKE_ORDER_FILE": str(order_file)},
        extras=["--idle-timeout", "1", "--activity-file", str(activity),
                "--power-state-file", str(power)])
    token = 2
    deadline = time.monotonic() + 2.4
    while time.monotonic() < deadline:
        activity.write_text(f"seq={token}\n", encoding="utf-8")
        token += 1
        time.sleep(0.3)
        check(proc.poll() is None, "IDLE_STOPPED_WITH_ACTIVITY")
    out, err = proc.communicate(timeout=10)
    check(proc.returncode == 0 and "COMPANION_RUNTIME_STOPPED" in out,
          f"IDLE_STOP rc={proc.returncode} err={err!r}")
    final = parse_kv(root / "run/runtime.state")
    check(final.get("state") == "stopped" and
          final.get("stop_reason") == "idle" and
          final.get("restart_blocked") == "0",
          f"IDLE_FINAL {final}")
    order = order_file.read_text(encoding="utf-8").splitlines()
    check("world" in order and "auth" in order and
          order.index("world") < order.index("auth"), f"IDLE_ORDER {order}")
    emit("idle_heartbeat_and_timeout_stop=ok host_only=yes")

    power.write_text("version=1\nseq=1\nplugged=0\nlevel=abc\npower_save=0\n",
                     encoding="utf-8")
    proc, state = start_and_wait(
        binary, root, engine, auth_bin, world_bin, auth_port, world_port,
        extras=["--power-state-file", str(power), "--battery-stop-percent", "50"])
    time.sleep(0.5)
    state = parse_kv(root / "run/runtime.state")
    check(state.get("state") == "running" and
          state.get("power_state") == "invalid",
          f"POWER_INVALID_STATE {state}")
    stop_runtime(binary, root)
    proc.communicate(timeout=20)
    emit("power_invalid_fails_open=ok host_only=yes")

def verify_pending_and_stop_guards(binary, root, engine, auth_bin, world_bin,
                                   auth_port, world_port, order_file):
    run_dir = root / "run"
    status = run_capture([
        str(binary), "status", "--run-dir", str(run_dir) + "/",
    ], timeout=10)
    check(status.returncode == 0 and "state=stopped" in status.stdout,
          f"TRAILING_RUN_DIR_STATUS {status.stdout!r} {status.stderr!r}")
    state_dir = root / "manual-state"
    state_dir.mkdir(mode=0o700, exist_ok=True)
    marker = state_dir / "manual-stop"
    marker.write_text("format=loa-manual-stop/v1\nstop=manual\n",
                      encoding="utf-8")
    marker.chmod(0o600)
    try:
        proc = run_capture(runtime_args(
            binary, root, engine, auth_bin, world_bin, auth_port, world_port,
            extras=["--state-dir", str(state_dir) + "/"]), timeout=20)
        check(proc.returncode != 0 and "code=RECOVERY_MANUAL_STOP" in proc.stderr,
              f"TRAILING_STATE_DIR_MARKER {proc.returncode} {proc.stderr!r}")
    finally:
        marker.unlink(missing_ok=True)
    emit("trailing_separator_manual_marker=ok host_only=yes")

    lock_path = run_dir / ".runtime.lock"
    lock_fd = os.open(lock_path, os.O_RDWR | os.O_CREAT | os.O_CLOEXEC, 0o600)
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        stop = run_capture([
            str(binary), "stop", "--run-dir", str(run_dir),
            "--shutdown-timeout", "5",
        ], timeout=10)
        check(stop.returncode != 0 and
              "code=RUNTIME_STOP_PENDING" in stop.stderr,
              f"STOP_LOCK_PENDING {stop.returncode} {stop.stderr!r}")
    finally:
        fcntl.flock(lock_fd, fcntl.LOCK_UN)
        os.close(lock_fd)
    emit("stop_lock_pending=ok host_only=yes")

    run_env = os.environ.copy()
    run_env.update({"FAKE_WORLD_START_DELAY": "3",
                    "FAKE_ORDER_FILE": str(order_file)})
    proc = subprocess.Popen(
        runtime_args(binary, root, engine, auth_bin, world_bin, auth_port,
                     world_port, startup_timeout=12,
                     extras=["--state-dir", str(state_dir)]),
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=run_env)
    try:
        deadline = time.time() + 10
        while time.time() < deadline:
            state = parse_kv(run_dir / "runtime.state")
            if state.get("supervisor_pid") == str(proc.pid) and \
                    state.get("world_pid"):
                break
            check(proc.poll() is None,
                  f"MARKER_RACE_EXITED_EARLY rc={proc.returncode}")
            time.sleep(0.1)
        state = parse_kv(run_dir / "runtime.state")
        check(state.get("supervisor_pid") == str(proc.pid) and
              state.get("world_pid"),
              f"MARKER_RACE_NOT_STARTED {state}")
        marker.write_text("format=loa-manual-stop/v1\nstop=manual\n",
                          encoding="utf-8")
        marker.chmod(0o600)
        out, err = proc.communicate(timeout=20)
        final = parse_kv(run_dir / "runtime.state")
        check(proc.returncode == 0 and
              "COMPANION_RUNTIME_STOPPED" in out and
              final.get("state") == "stopped" and
              not final.get("last_error"),
              f"MARKER_RACE_STOP_FAILED rc={proc.returncode} state={final} "
              f"out={out[-300:]!r} err={err[-300:]!r}")
        check(not (run_dir / "db.sock").exists(),
              "MARKER_RACE_SOCKET_LEFT")
    finally:
        marker.unlink(missing_ok=True)
        if proc.poll() is None:
            proc.kill()
            proc.communicate(timeout=10)
    emit("manual_marker_before_running=ok host_only=yes")


def verify_review_recovery_guards(binary, root, engine, auth_bin, world_bin,
                                  auth_port, world_port):
    run_dir = root / "run"
    state_path = run_dir / "runtime.state"
    actor_script = root / "review_actor.py"
    write_review_actor(actor_script)
    fixtures = write_process_fixture(root)
    previous_boot = "00000000-0000-0000-0000-000000000001"
    current_boot = Path("/proc/sys/kernel/random/boot_id").read_text(
        encoding="utf-8").strip()

    def clean_run_files():
        for path in run_dir.iterdir():
            if not path.is_dir():
                path.unlink(missing_ok=True)

    def reset_state(overrides):
        clean_run_files()
        write_runtime_state(root, overrides)

    actors = []
    proc = None
    try:
        actor, actor_start = spawn_review_actor(root, actor_script)
        actors.append(actor)

        reset_state({
            "boot_id": "",
            "world_state": "running",
            "world_pid": str(actor.pid),
            "world_start": actor_start,
        })
        run_expect_error(binary, root, engine, auth_bin, world_bin,
                         auth_port, world_port, "RECOVERY_BOOT_UNVERIFIED")
        check(pid_alive(actor.pid, actor_start),
              "REVIEW_RUNTIME_LEGACY_TARGET_SIGNALLED")
        emit("review_runtime_legacy_live_match_rejected=ok host_only=yes")

        reset_state({
            "world_state": "running",
            "world_pid": str(actor.pid),
            "world_start": actor_start,
            "auth_state": "running",
            "auth_pid": "abc",
            "auth_start": "1",
        })
        run_expect_error(binary, root, engine, auth_bin, world_bin,
                         auth_port, world_port, "RECOVERY_NOT_SAFE")
        check(pid_alive(actor.pid, actor_start),
              "REVIEW_RUNTIME_VALIDATION_SIGNALLED_WORLD")
        emit("review_runtime_validates_all_before_signal=ok host_only=yes")

        reset_state({
            "world_state": "running",
            "world_pid": str(actor.pid),
            "world_start": actor_start + "x",
        })
        run_expect_error(binary, root, engine, auth_bin, world_bin,
                         auth_port, world_port, "RECOVERY_ORPHAN_UNVERIFIED")
        check(pid_alive(actor.pid, actor_start),
              "REVIEW_RUNTIME_MALFORMED_START_SIGNALLED")

        reset_state({
            "world_state": "running",
            "world_pid": str(actor.pid),
            "world_start": "",
        })
        run_expect_error(binary, root, engine, auth_bin, world_bin,
                         auth_port, world_port, "RECOVERY_ORPHAN_UNVERIFIED")
        check(pid_alive(actor.pid, actor_start),
              "REVIEW_RUNTIME_MISSING_START_SIGNALLED")

        reset_state({
            "world_state": "running",
            "world_pid": str(actor.pid),
            "world_start": actor_start,
            "auth_state": "running",
            "auth_pid": str(actor.pid),
            "auth_start": actor_start,
        })
        run_expect_error(binary, root, engine, auth_bin, world_bin,
                         auth_port, world_port, "RECOVERY_NOT_SAFE")
        check(pid_alive(actor.pid, actor_start),
              "REVIEW_RUNTIME_DUPLICATE_SIGNALLED")

        reset_state({
            "world_state": "running",
            "world_pid": str(os.getpid()),
            "world_start": "1",
        })
        run_expect_error(binary, root, engine, auth_bin, world_bin,
                         auth_port, world_port, "RECOVERY_NOT_SAFE")
        emit("review_runtime_target_validation=ok host_only=yes")

        reset_state({"state": "starting", "boot_id": previous_boot,
                     "db_state": "spawning"})
        listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock_path = run_dir / "db.sock"
        sock_path.unlink(missing_ok=True)
        listener.bind(str(sock_path))
        listener.listen(1)
        try:
            run_expect_error(binary, root, engine, auth_bin, world_bin,
                             auth_port, world_port, "RECOVERY_DB_IN_USE",
                             shutdown_timeout=1,
                             extras=["--allow-pending", "1"])
        finally:
            listener.close()
            sock_path.unlink(missing_ok=True)

        reset_state({"state": "starting", "boot_id": previous_boot,
                     "auth_state": "spawning"})
        blocker = block_tcp_port(auth_port)
        try:
            run_expect_error(binary, root, engine, auth_bin, world_bin,
                             auth_port, world_port, "AUTH_PORT_IN_USE",
                             shutdown_timeout=1,
                             extras=["--allow-pending", "1"])
        finally:
            blocker.close()

        reset_state({"state": "starting", "boot_id": previous_boot,
                     "world_state": "spawning"})
        blocker = block_tcp_port(world_port)
        try:
            run_expect_error(binary, root, engine, auth_bin, world_bin,
                             auth_port, world_port, "WORLD_PORT_IN_USE",
                             shutdown_timeout=1,
                             extras=["--allow-pending", "1"])
        finally:
            blocker.close()

        for boot in (previous_boot, current_boot):
            reset_state({"state": "starting", "boot_id": boot,
                         "db_state": "spawning", "auth_state": "spawning",
                         "world_state": "spawning"})
            proc, state = start_and_wait(
                binary, root, engine, auth_bin, world_bin, auth_port,
                world_port, extras=["--allow-pending", "1"])
            check(state.get("state") == "running",
                  f"REVIEW_RUNTIME_SPAWNING_PROOF_START {boot} {state}")
            stop_runtime(binary, root)
            out, err = proc.communicate(timeout=20)
            check(proc.returncode == 0 and "COMPANION_RUNTIME_STOPPED" in out,
                  f"REVIEW_RUNTIME_SPAWNING_PROOF_STOP {proc.returncode} "
                  f"{err!r}")
            proc = None

        # Same boot: only on request, and never past a server still running.
        for extras, code in (([], "RECOVERY_PENDING_ACTION"),
                             (["--allow-pending", "1"],
                              "RECOVERY_ORPHAN_ALIVE")):
            left, left_start = spawn_guard_actor(
                root, fixtures["world"], "world")
            actors.append(left)
            reset_state({"state": "starting", "boot_id": current_boot,
                         "world_state": "spawning"})
            run_expect_error(binary, root, engine, auth_bin,
                             fixtures["world"], auth_port, world_port, code,
                             shutdown_timeout=1, extras=extras)
            check(pid_alive(left.pid, left_start),
                  f"REVIEW_RUNTIME_SAME_BOOT_SIGNALLED {code}")
            left.kill()
            left.wait(timeout=5)
        emit("review_runtime_spawning_absence_proof=ok host_only=yes")

        reset_state({
            "boot_id": previous_boot,
            "world_state": "running",
            "world_pid": str(actor.pid),
            "world_start": actor_start,
        })
        proc, state = start_and_wait(
            binary, root, engine, auth_bin, world_bin, auth_port, world_port)
        check(state.get("state") == "running",
              f"REVIEW_RUNTIME_PREVIOUS_BOOT_START {state}")
        check(pid_alive(actor.pid, actor_start),
              "REVIEW_RUNTIME_PREVIOUS_BOOT_SIGNALLED")
        stop_runtime(binary, root)
        proc.communicate(timeout=20)
        proc = None
        check(pid_alive(actor.pid, actor_start),
              "REVIEW_RUNTIME_PREVIOUS_BOOT_STOP_SIGNALLED")

        reset_state({
            "world_state": "running",
            "world_pid": str(actor.pid),
            "world_start": str(int(actor_start) + 9),
        })
        proc, state = start_and_wait(
            binary, root, engine, auth_bin, world_bin, auth_port, world_port)
        check(state.get("state") == "running",
              f"REVIEW_RUNTIME_REPLACED_START {state}")
        check(pid_alive(actor.pid, actor_start),
              "REVIEW_RUNTIME_REPLACED_SIGNALLED")
        stop_runtime(binary, root)
        proc.communicate(timeout=20)
        proc = None
        check(pid_alive(actor.pid, actor_start),
              "REVIEW_RUNTIME_REPLACED_STOP_SIGNALLED")
        emit("review_runtime_boot_and_replaced_targets_unsignalled=ok host_only=yes")

        stop_review_actor(actor)
        actors.clear()
        db_actor, db_start = spawn_guard_actor(
            root, fixtures["db"], "db", mode="ignore")
        actors.append(db_actor)
        reset_state({
            "db_state": "running",
            "db_pid": str(db_actor.pid),
            "db_start": db_start,
        })
        started = time.time()
        run_expect_error(binary, root, fixtures["db"], auth_bin, world_bin,
                         auth_port, world_port, "RECOVERY_ORPHAN_ALIVE",
                         shutdown_timeout=1)
        elapsed = time.time() - started
        check(0.7 <= elapsed < 6,
              f"REVIEW_RUNTIME_DB_TIMEOUT_ELAPSED {elapsed}")
        check(pid_alive(db_actor.pid, db_start),
              "REVIEW_RUNTIME_DB_TIMEOUT_SIGNALLED")
        stop_review_actor(db_actor)
        actors.clear()
        emit("review_runtime_db_timeout_no_force=ok host_only=yes")

        mismatch_victim = subprocess.Popen(["sleep", "60"])
        try:
            mismatch_start = proc_start(mismatch_victim.pid)
            check(bool(mismatch_start), "REVIEW_RUNTIME_MISMATCH_NO_START")
            reset_state({
                "world_state": "running",
                "world_pid": str(mismatch_victim.pid),
                "world_start": mismatch_start,
            })
            run_expect_error(binary, root, engine, auth_bin,
                             fixtures["world"], auth_port, world_port,
                             "RECOVERY_ORPHAN_UNVERIFIED",
                             shutdown_timeout=1)
            check(mismatch_victim.poll() is None,
                  "REVIEW_RUNTIME_MISMATCH_SIGNALLED")
        finally:
            stop_review_actor(mismatch_victim)
        emit("review_runtime_executable_mismatch_rejected=ok host_only=yes")

        db_live, db_live_start = spawn_guard_actor(
            root, fixtures["db"], "db", mode="ignore")
        actors.append(db_live)
        reset_state({})
        try:
            run_expect_error(binary, root, fixtures["db"], auth_bin,
                             world_bin, auth_port, world_port,
                             "RECOVERY_DB_IN_USE", shutdown_timeout=1)
            check(pid_alive(db_live.pid, db_live_start),
                  "REVIEW_RUNTIME_LIVE_DB_SIGNALLED")
        finally:
            stop_review_actor(db_live)
            actors.clear()
        emit("review_runtime_live_db_process_rejected=ok host_only=yes")

        world_actor, world_start = spawn_review_actor(
            root, actor_script, mode="ignore")
        actors.append(world_actor)
        reset_state({
            "world_state": "running",
            "world_pid": str(world_actor.pid),
            "world_start": world_start,
        })
        proc, state = start_and_wait(
            binary, root, engine, auth_bin, world_bin, auth_port, world_port,
            shutdown_timeout=1)
        check(state.get("state") == "running",
              f"REVIEW_RUNTIME_WORLD_ESCALATION_START {state}")
        check(wait_gone(world_actor.pid, world_start, timeout=4),
              "REVIEW_RUNTIME_WORLD_NOT_ESCALATED")
        world_actor.wait(timeout=5)
        stop_runtime(binary, root)
        proc.communicate(timeout=20)
        proc = None
        actors.clear()
        emit("review_runtime_world_escalation=ok host_only=yes")

        reset_state({})
        proc, state = start_and_wait(
            binary, root, engine, auth_bin, world_bin, auth_port, world_port,
            shutdown_timeout=1)
        db_pid = int(state["db_pid"])
        db_start_token = state["db_start"]
        check(pid_alive(db_pid, db_start_token),
              "REVIEW_RUNTIME_STOP_DB_NOT_ALIVE")
        os.kill(db_pid, signal.SIGSTOP)
        started = time.time()
        stop = run_capture([
            str(binary), "stop", "--run-dir", str(run_dir),
            "--shutdown-timeout", "1",
        ], timeout=25)
        elapsed = time.time() - started
        check(stop.returncode != 0 and
              "code=RECOVERY_ORPHAN_ALIVE" in stop.stderr,
              f"REVIEW_RUNTIME_STOP_DB_TIMEOUT {stop.returncode} "
              f"{stop.stderr!r}")
        check(elapsed < 12, f"REVIEW_RUNTIME_STOP_DB_TIMEOUT_NOT_BOUNDED {elapsed}")
        failed_state = parse_kv(state_path)
        check(failed_state.get("state") != "stopped" and
              failed_state.get("last_error") == "RECOVERY_ORPHAN_ALIVE",
              f"REVIEW_RUNTIME_STOP_DB_STATE_CLEARED {failed_state}")
        check(pid_alive(db_pid, db_start_token),
              "REVIEW_RUNTIME_STOP_DB_SIGNALLED")
        out, err = proc.communicate(timeout=10)
        supervisor_rc = proc.returncode
        proc = None
        check(supervisor_rc != 0,
              f"REVIEW_RUNTIME_STOP_DB_SUPERVISOR_RC {supervisor_rc}")
        try:
            os.kill(db_pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        check(wait_gone(db_pid, db_start_token, timeout=5),
              "REVIEW_RUNTIME_STOP_DB_CLEANUP_FAILED")
        for name in ("auth", "world"):
            if failed_state.get(f"{name}_pid"):
                pid = int(failed_state[f"{name}_pid"])
                start = failed_state[f"{name}_start"]
                if pid_alive(pid, start):
                    try:
                        os.kill(pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    wait_gone(pid, start, timeout=5)
        emit("review_runtime_stop_db_timeout_state=ok host_only=yes")
    finally:
        for item in actors:
            stop_review_actor(item)
        if proc is not None and proc.poll() is None:
            try:
                proc.kill()
                proc.communicate(timeout=10)
            except Exception:
                pass
        clean_run_files()


def verify_guard_lease_regressions(root):
    compiler = shutil.which("g++") or shutil.which("c++")
    check(compiler is not None, "NO_CXX_COMPILER")
    source = root / "guard_lease_test.cpp"
    binary = root / "guard_lease_test"
    source.write_text(r"""
#include "companion_process_guard.hpp"
#include "companion_db_lease.hpp"
#include "companion_socket_guard.hpp"
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>
#include <cstdio>
#include <cstring>
#include <filesystem>
namespace fs = std::filesystem;
#ifdef LOA_UID_SIM
extern "C" uid_t loa_test_geteuid() noexcept { return 10912; }
#endif
static int make_socket(const fs::path& path)
{
    int fd = ::socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0)
        return -1;
    sockaddr_un addr {};
    addr.sun_family = AF_UNIX;
    std::strncpy(addr.sun_path, path.c_str(), sizeof(addr.sun_path) - 1);
    if (::bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0)
        return -1;
    return fd;
}
int main(int argc, char** argv)
{
    if (argc < 3)
        return 2;
    std::string mode = argv[1];
    fs::path root = argv[2];
    if (mode == "identity") {
        fs::path trusted = root / "trusted";
        fs::path binary = trusted / "libmariadbd.so";
        struct stat st {};
        bool script = false;
        if (!loa_process_guard::binary_identity(binary, st, script, trusted))
            return 10;
        fs::path lookalike = root / "lookalike/libmariadbd.so";
        if (loa_process_guard::binary_identity(lookalike, st, script, trusted))
            return 11;
        pid_t child = ::fork();
        if (child == 0) {
            ::execl(binary.c_str(), binary.c_str(), static_cast<char*>(nullptr));
            ::_exit(127);
        }
        ::usleep(50000);
        bool unverified = false;
        bool matched = loa_process_guard::pid_matches_binary(
            child, binary, unverified, trusted);
        ::kill(child, SIGKILL);
        ::waitpid(child, nullptr, 0);
        if (!matched || unverified)
            return 12;
        std::string detail;
        if (loa_process_guard::binary_identity(
                trusted / "libauthserver.so", st, script, trusted, &detail))
            return 13;
        if (detail.find("stage=trusted_binary_script") == std::string::npos)
            return 14;
        if (loa_process_guard::binary_identity(
                trusted / "libworldserver.so", st, script, trusted, &detail))
            return 15;
        if (detail.find("stage=trusted_binary_elf_arch") == std::string::npos)
            return 16;
        if (loa_process_guard::binary_identity(
                trusted / "libcompanion_runtime.so", st, script, trusted,
                &detail))
            return 17;
        if (detail.find("stage=trusted_binary_mode") == std::string::npos)
            return 18;
        if (loa_process_guard::binary_identity(
                trusted / "libcompanion_backend.so", st, script, trusted,
                &detail))
            return 19;
        if (detail.find("stage=trusted_binary_type") == std::string::npos)
            return 20;
        return 0;
    }
    if (mode == "uid_sim") {
        fs::path trusted = root / "trusted";
        struct stat st {};
        bool script = false;
        std::string detail;
        if (!loa_process_guard::binary_identity(
                trusted / "libmariadbd.so", st, script, trusted, &detail))
            return 60;
        if (loa_process_guard::binary_identity(
                root / "lookalike/libmariadbd.so", st, script, trusted,
                &detail))
            return 61;
        if (detail.find("stage=trusted_binary_path") == std::string::npos)
            return 62;
        return 0;
    }
    if (mode == "scan_state") {
        fs::path trusted = root / "trusted";
        fs::path binary = trusted / "libmariadbd.so";
        std::string detail;
        if (loa_process_guard::scan_binary_processes(
                binary, 0, trusted, &detail) !=
            loa_process_guard::ScanState::Absent)
            return 63;
        pid_t child = ::fork();
        if (child == 0) {
            ::execl(binary.c_str(), binary.c_str(),
                    static_cast<char*>(nullptr));
            ::_exit(127);
        }
        ::usleep(60000);
        if (loa_process_guard::scan_binary_processes(
                binary, 0, trusted, &detail) !=
            loa_process_guard::ScanState::Present)
            return 64;
        ::kill(child, SIGKILL);
        ::waitpid(child, nullptr, 0);
        if (loa_process_guard::scan_binary_processes(
                binary, 0, trusted, &detail) !=
            loa_process_guard::ScanState::Absent)
            return 65;
        return 0;
    }
    if (mode == "scan_blocked") {
        fs::path trusted = root / "trusted";
        fs::path binary = trusted / "libmariadbd.so";
        std::string detail;
        if (loa_process_guard::scan_binary_processes(
                binary, 0, trusted, &detail) !=
            loa_process_guard::ScanState::Unverified)
            return 66;
        if (detail.find("stage=proc_open") == std::string::npos ||
            detail.find("errno=EACCES") == std::string::npos)
            return 67;
        return 0;
    }
    if (mode == "lease") {
        fs::path socket_path = root / "db.sock";
        fs::path lease_path = root / ".mariadb.lease";
        fs::path target = root / "not-a-lease";
        { std::FILE* f = std::fopen(target.c_str(), "w"); if (!f) return 30; std::fclose(f); }
        ::chmod(target.c_str(), 0600);
        std::error_code ec;
        fs::create_symlink(target, lease_path, ec);
        if (ec) return 30;
        bool legacy_absent = false;
        loa_db_lease::Guard guard;
        std::string symlink_detail;
        std::string symlink_code = loa_db_lease::acquire_for_cleanup(
            root, guard, legacy_absent, &symlink_detail);
        fs::remove(lease_path);
        fs::remove(target);
        if (symlink_code != "RECOVERY_LOCK_UNSAFE" || guard.held())
            return 31;
        if (symlink_detail.find("stage=lease_open") == std::string::npos)
            return 32;
        legacy_absent = false;
        std::string code = loa_db_lease::acquire_for_cleanup(
            root, guard, legacy_absent);
        if (!code.empty() || !legacy_absent || guard.held())
            return 20;
        bool created = false;
        code = loa_db_lease::create_for_launch(root, guard, nullptr, &created);
        if (!code.empty() || !guard.held() || !created)
            return 21;
        loa_db_lease::Guard other;
        if (loa_db_lease::acquire_existing(root, other, false) !=
            loa_db_lease::AcquireState::Busy)
            return 22;
        int holder = make_socket(socket_path);
        if (holder < 0)
            return 23;
        ::close(holder);
        if (!loa_socket_guard::remove_stale_socket(
                socket_path, root, nullptr, guard.fd).empty() ||
            fs::exists(socket_path))
            return 24;
        int invalid = ::open("/dev/null", O_RDONLY | O_CLOEXEC);
        if (invalid < 0)
            return 25;
        int held = make_socket(socket_path);
        if (held < 0)
            return 26;
        code = loa_socket_guard::remove_stale_socket(
            socket_path, root, nullptr, invalid);
        ::close(invalid);
        ::close(held);
        ::unlink(socket_path.c_str());
        if (code != "SOCKET_STATE_AMBIGUOUS")
            return 27;
        pid_t child = ::fork();
        if (child == 0) {
            guard.inherit_for_child();
            ::execl("/bin/sleep", "sleep", "0.5", static_cast<char*>(nullptr));
            ::_exit(127);
        }
        guard.release();
        ::usleep(50000);
        loa_db_lease::Guard probe;
        if (loa_db_lease::acquire_existing(root, probe, false) !=
            loa_db_lease::AcquireState::Busy)
            return 28;
        ::kill(child, SIGKILL);
        ::waitpid(child, nullptr, 0);
        ::usleep(50000);
        if (loa_db_lease::acquire_existing(root, probe, false) !=
            loa_db_lease::AcquireState::Exclusive)
            return 29;
        probe.release();
        loa_db_lease::Guard again;
        created = true;
        code = loa_db_lease::create_for_launch(root, again, nullptr, &created);
        if (!code.empty() || !again.held() || created)
            return 33;
        again.release();
        if (!fs::exists(lease_path))
            return 34;
        return 0;
    }
    if (mode == "legacy_socket") {
        fs::path socket_path = root / "db.sock";
        fs::path run = root;
        ::chmod(run.c_str(), 0700);
        int holder = make_socket(socket_path);
        if (holder < 0)
            return 30;
        ::close(holder);
        std::string code = loa_socket_guard::remove_stale_socket(
            socket_path, run);
        if (std::string(argv[3]) == "blocked") {
            if (code != "SOCKET_STATE_AMBIGUOUS" || !fs::exists(socket_path))
                return 31;
            return 0;
        }
        if (!code.empty() || fs::exists(socket_path))
            return 32;
        return 0;
    }
    if (mode == "lease_socket") {
        fs::path socket_path = root / "db.sock";
        fs::path run = root;
        ::chmod(run.c_str(), 0700);
        loa_db_lease::Guard guard;
        bool legacy_absent = false;
        if (!loa_db_lease::acquire_for_cleanup(run, guard, legacy_absent).empty() ||
            !legacy_absent)
            return 40;
        if (!loa_db_lease::create_for_launch(run, guard).empty())
            return 41;
        int holder = make_socket(socket_path);
        if (holder < 0)
            return 42;
        ::close(holder);
        std::string code = loa_socket_guard::remove_stale_socket(
            socket_path, run, nullptr, guard.fd);
        if (!code.empty() || fs::exists(socket_path))
            return 43;
        return 0;
    }
    if (mode == "legacy_socket_proven") {
        fs::path socket_path = root / "db.sock";
        ::chmod(root.c_str(), 0700);
        int holder = make_socket(socket_path);
        if (holder < 0)
            return 70;
        if (::listen(holder, 1) != 0)
            return 71;
        ::close(holder);
        std::string detail;
        std::string code = loa_socket_guard::remove_stale_socket(
            socket_path, root, nullptr, -1, true, &detail);
        if (!code.empty() || fs::exists(socket_path))
            return 72;
        return 0;
    }
    if (mode == "legacy_socket_proven_listener") {
        fs::path socket_path = root / "db.sock";
        ::chmod(root.c_str(), 0700);
        int holder = make_socket(socket_path);
        if (holder < 0)
            return 73;
        if (::listen(holder, 1) != 0)
            return 74;
        std::string detail;
        std::string code = loa_socket_guard::remove_stale_socket(
            socket_path, root, nullptr, -1, true, &detail);
        bool retained = fs::exists(socket_path);
        ::close(holder);
        ::unlink(socket_path.c_str());
        if (code != "RECOVERY_DB_IN_USE" || !retained)
            return 75;
        return 0;
    }
    if (mode == "legacy_socket_proven_bound") {
        fs::path socket_path = root / "db.sock";
        ::chmod(root.c_str(), 0700);
        int holder = make_socket(socket_path);
        if (holder < 0)
            return 76;
        std::string detail;
        std::string code = loa_socket_guard::remove_stale_socket(
            socket_path, root, nullptr, -1, true, &detail);
        bool retained = fs::exists(socket_path);
        ::close(holder);
        ::unlink(socket_path.c_str());
        if (code != "RECOVERY_DB_IN_USE" || !retained)
            return 77;
        return 0;
    }
    if (mode == "legacy_bound_probe") {
        fs::path socket_path = root / "db.sock";
        ::chmod(root.c_str(), 0700);
        int holder = make_socket(socket_path);
        if (holder < 0)
            return 78;
        std::string detail;
        std::string code = loa_socket_guard::probe_stale_socket(
            socket_path, root, -1, false, &detail);
        bool retained = fs::exists(socket_path);
        ::close(holder);
        ::unlink(socket_path.c_str());
        if (code != "RECOVERY_DB_IN_USE" || !retained)
            return 79;
        if (detail.find("stage=socket_holder_match") == std::string::npos)
            return 80;
        return 0;
    }
    return 3;
}
""", encoding="utf-8")
    proc = run_capture([compiler, "-std=c++17", "-O2", "-Wall", "-Wextra",
                        "-Werror", "-I", str(REPO / "contrib/android/companion"),
                        "-o", str(binary), str(source)], timeout=120)
    check(proc.returncode == 0, f"GUARD_LEASE_COMPILE_FAILED {proc.stderr[-400:]}")
    uid_binary = root / "guard_uid_sim_test"
    proc = run_capture([compiler, "-std=c++17", "-O2", "-Wall", "-Wextra",
                        "-Werror", "-DLOA_UID_SIM",
                        "-Dgeteuid=loa_test_geteuid",
                        "-I", str(REPO / "contrib/android/companion"),
                        "-o", str(uid_binary), str(source)], timeout=120)
    check(proc.returncode == 0,
          f"GUARD_UID_SIM_COMPILE_FAILED {proc.stderr[-400:]}")
    identity = root / "guard-identity"
    (identity / "trusted").mkdir(parents=True)
    (identity / "lookalike").mkdir()
    tiny = identity / "wait.c"
    tiny.write_text("#include <unistd.h>\nint main(void){usleep(200000);return 0;}\n",
                    encoding="utf-8")
    cc = shutil.which("gcc") or shutil.which("cc")
    check(cc is not None, "NO_C_COMPILER")
    for target in (identity / "trusted/libmariadbd.so",
                   identity / "lookalike/libmariadbd.so"):
        built = run_capture([cc, "-o", str(target), str(tiny)], timeout=60)
        check(built.returncode == 0, f"GUARD_TINY_COMPILE_FAILED {built.stderr[-200:]}")
        target.chmod(0o755)
    wrong_arch = bytearray((identity / "trusted/libmariadbd.so").read_bytes())
    current_machine = int.from_bytes(wrong_arch[18:20], "little")
    replacement = 62 if current_machine != 62 else 183
    wrong_arch[18:20] = replacement.to_bytes(2, "little")
    wrong_target = identity / "trusted/libworldserver.so"
    wrong_target.write_bytes(wrong_arch)
    wrong_target.chmod(0o755)
    writable = identity / "trusted/libcompanion_runtime.so"
    writable.write_bytes((identity / "trusted/libmariadbd.so").read_bytes())
    writable.chmod(0o777)
    symlink_target = identity / "trusted/libcompanion_backend.so"
    symlink_target.symlink_to(identity / "trusted/libmariadbd.so")
    (identity / "trusted").chmod(0o755)
    script = identity / "trusted/libauthserver.so"
    script.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    script.chmod(0o755)
    proc = run_capture([str(binary), "identity", str(identity)], timeout=30)
    check(proc.returncode == 0, f"TRUSTED_ELF_GUARD_FAILED rc={proc.returncode}")
    lease_root = root / "guard-lease"
    lease_root.mkdir()
    lease_root.chmod(0o700)
    proc = run_capture([str(binary), "lease", str(lease_root)], timeout=30)
    check(proc.returncode == 0, f"LEASE_GUARD_FAILED rc={proc.returncode}")
    normal = root / "guard-socket-normal"
    normal.mkdir()
    proc = run_capture([str(binary), "legacy_socket", str(normal), "readable"],
                       timeout=30)
    check(proc.returncode == 0, f"LEGACY_SOCKET_GUARD_FAILED rc={proc.returncode}")
    blocked_so = root / "block_proc_net.so"
    blocked_src = root / "block_proc_net.c"
    blocked_src.write_text(r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <string.h>
#include <stdio.h>
static int (*real_open)(const char*,int,...) = 0;
static int (*real_open64)(const char*,int,...) = 0;
static int (*real_openat)(int,const char*,int,...) = 0;
static int (*real_openat64)(int,const char*,int,...) = 0;
FILE* fopen(const char* p, const char* m) {
    if (strcmp(p, "/proc/net/unix") == 0) { errno = EACCES; return 0; }
    static FILE* (*real_fopen)(const char*, const char*) = 0;
    if (!real_fopen) real_fopen = dlsym(RTLD_NEXT, "fopen");
    return real_fopen(p, m);
}
FILE* fopen64(const char* p, const char* m) {
    if (strcmp(p, "/proc/net/unix") == 0) { errno = EACCES; return 0; }
    static FILE* (*real_fopen64)(const char*, const char*) = 0;
    if (!real_fopen64) real_fopen64 = dlsym(RTLD_NEXT, "fopen64");
    return real_fopen64(p, m);
}
int open(const char* p, int f, ...) {
    mode_t m = 0; if (f & O_CREAT) { va_list a; va_start(a, f); m = va_arg(a, int); va_end(a); }
    if (strcmp(p, "/proc/net/unix") == 0) { errno = EACCES; return -1; }
    if (!real_open) real_open = dlsym(RTLD_NEXT, "open");
    return real_open(p, f, m);
}
int open64(const char* p, int f, ...) {
    mode_t m = 0; if (f & O_CREAT) { va_list a; va_start(a, f); m = va_arg(a, int); va_end(a); }
    if (strcmp(p, "/proc/net/unix") == 0) { errno = EACCES; return -1; }
    if (!real_open64) real_open64 = dlsym(RTLD_NEXT, "open64");
    return real_open64(p, f, m);
}
int openat(int d, const char* p, int f, ...) {
    mode_t m = 0; if (f & O_CREAT) { va_list a; va_start(a, f); m = va_arg(a, int); va_end(a); }
    if (strcmp(p, "/proc/net/unix") == 0) { errno = EACCES; return -1; }
    if (!real_openat) real_openat = dlsym(RTLD_NEXT, "openat");
    return real_openat(d, p, f, m);
}
int openat64(int d, const char* p, int f, ...) {
    mode_t m = 0; if (f & O_CREAT) { va_list a; va_start(a, f); m = va_arg(a, int); va_end(a); }
    if (strcmp(p, "/proc/net/unix") == 0) { errno = EACCES; return -1; }
    if (!real_openat64) real_openat64 = dlsym(RTLD_NEXT, "openat64");
    return real_openat64(d, p, f, m);
}
""", encoding="utf-8")
    built = run_capture([cc, "-shared", "-fPIC", "-O2", "-o", str(blocked_so),
                         str(blocked_src), "-ldl"], timeout=60)
    check(built.returncode == 0, f"BLOCK_PROC_NET_COMPILE_FAILED {built.stderr[-200:]}")
    blocked_env = os.environ.copy()
    blocked_env["LD_PRELOAD"] = str(blocked_so)
    blocked = root / "guard-socket-blocked"
    blocked.mkdir()
    proc = run_capture([str(binary), "legacy_socket", str(blocked), "blocked"],
                       timeout=30, env=blocked_env)
    check(proc.returncode == 0,
          f"BLOCKED_LEGACY_SOCKET_GUARD_FAILED rc={proc.returncode}")
    for mode, label, env in (
        ("legacy_socket_proven", "PROVEN_STALE", blocked_env),
        ("legacy_socket_proven_listener", "PROVEN_LISTENER", blocked_env),
        ("legacy_socket_proven_bound", "PROVEN_BOUND", None),
        ("legacy_bound_probe", "BOUND_PROBE", None),
    ):
        mode_root = root / f"guard-{mode}"
        mode_root.mkdir()
        proc = run_capture([str(binary), mode, str(mode_root)],
                           timeout=30, env=env)
        check(proc.returncode == 0,
              f"GUARD_{label}_FAILED rc={proc.returncode}")
    proc = run_capture([str(uid_binary), "uid_sim", str(identity)], timeout=30)
    check(proc.returncode == 0,
          f"UID_SIM_IDENTITY_FAILED rc={proc.returncode}")
    proc = run_capture([str(binary), "scan_state", str(identity)], timeout=30)
    check(proc.returncode == 0,
          f"SCAN_STATE_FAILED rc={proc.returncode}")
    proc_so = root / "block_proc_dir.so"
    proc_src = root / "block_proc_dir.c"
    proc_src.write_text(r"""
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <string.h>
DIR* opendir(const char* p) {
    if (strcmp(p, "/proc") == 0) { errno = EACCES; return 0; }
    static DIR* (*real_opendir)(const char*) = 0;
    if (!real_opendir) real_opendir = dlsym(RTLD_NEXT, "opendir");
    return real_opendir(p);
}
""", encoding="utf-8")
    built = run_capture([cc, "-shared", "-fPIC", "-O2", "-o", str(proc_so),
                         str(proc_src), "-ldl"], timeout=60)
    check(built.returncode == 0,
          f"BLOCK_PROC_DIR_COMPILE_FAILED {built.stderr[-200:]}")
    proc_env = os.environ.copy()
    proc_env["LD_PRELOAD"] = str(proc_so)
    proc = run_capture([str(binary), "scan_blocked", str(identity)],
                       timeout=30, env=proc_env)
    check(proc.returncode == 0,
          f"BLOCKED_PROC_SCAN_FAILED rc={proc.returncode}")
    lease_blocked = root / "guard-socket-lease-blocked"
    lease_blocked.mkdir()
    proc = run_capture([str(binary), "lease_socket", str(lease_blocked)],
                       timeout=30, env=blocked_env)
    check(proc.returncode == 0,
          f"BLOCKED_LEASE_SOCKET_GUARD_FAILED rc={proc.returncode}")
    emit("dependency_guard_and_lease_regressions=ok host_only=yes")


def verify_exec_locked(binary, root):
    work = root / "exec-locked"
    work.mkdir()
    lock = work / "child.lock"
    lock.write_bytes(b"")
    lock.chmod(0o600)
    tool = work / "tool.py"
    tool.write_text("""#!/usr/bin/env python3
import os, sys, time
out = sys.argv[1]
stop = sys.argv[2]
with open(out, "w", encoding="utf-8") as handle:
    handle.write("\\n".join(sys.argv[3:]))
while not os.path.exists(stop):
    time.sleep(0.01)
""", encoding="utf-8")
    tool.chmod(0o755)
    out = work / "args.txt"
    stop = work / "stop.txt"

    for args, code in (
            (["exec-locked", "relative.lock", str(tool)], "EXEC_LOCK_PATH"),
            (["exec-locked", str(lock), "relative-tool"], "EXEC_TOOL_PATH"),
            (["exec-locked", str(work / "missing.lock"), str(tool)],
             "EXEC_LOCK_OPEN"),
    ):
        proc = run_capture([str(binary), *args], timeout=30)
        check(proc.returncode != 0 and f"code={code}" in proc.stderr,
              f"EXEC_LOCKED_FAILURE {code} {proc.returncode} {proc.stderr}")
    symlink = work / "lock-link"
    os.symlink(lock, symlink)
    proc = run_capture([str(binary), "exec-locked", str(symlink), str(tool)],
                       timeout=30)
    check(proc.returncode != 0 and "code=EXEC_LOCK_OPEN" in proc.stderr,
          f"EXEC_LOCKED_SYMLINK {proc.returncode} {proc.stderr}")
    dir_lock = work / "lock-dir"
    dir_lock.mkdir()
    proc = run_capture([str(binary), "exec-locked", str(dir_lock), str(tool)],
                       timeout=30)
    check(proc.returncode != 0 and "code=EXEC_LOCK_OPEN" in proc.stderr,
          f"EXEC_LOCKED_DIR {proc.returncode} {proc.stderr}")
    fifo_lock = work / "lock-fifo"
    os.mkfifo(fifo_lock)
    proc = run_capture([str(binary), "exec-locked", str(fifo_lock), str(tool)],
                       timeout=5)
    check(proc.returncode != 0 and "code=EXEC_LOCK_OPEN" in proc.stderr,
          f"EXEC_LOCKED_FIFO {proc.returncode} {proc.stderr}")
    proc = run_capture([str(binary), "exec-locked", "/dev/null", str(tool)],
                       timeout=30)
    check(proc.returncode != 0 and "code=EXEC_LOCK_UNSAFE" in proc.stderr,
          f"EXEC_LOCKED_UNSAFE {proc.returncode} {proc.stderr}")
    missing_tool = work / "missing-tool"
    proc = run_capture([str(binary), "exec-locked", str(lock),
                        str(missing_tool)], timeout=30)
    check(proc.returncode != 0 and "code=EXEC_FAILED" in proc.stderr,
          f"EXEC_LOCKED_TOOL_FAILURE {proc.returncode} {proc.stderr}")

    with open(lock, "r+b") as held:
        fcntl.lockf(held, fcntl.LOCK_EX | fcntl.LOCK_NB)
        proc = run_capture([str(binary), "exec-locked", str(lock),
                            str(tool), str(out), str(stop)],
                           timeout=30)
        check(proc.returncode != 0 and "code=EXEC_LOCK_BUSY" in proc.stderr,
              f"EXEC_LOCKED_BUSY {proc.returncode} {proc.stderr}")

    proc = subprocess.Popen([str(binary), "exec-locked", str(lock),
                             str(tool), str(out), str(stop),
                             "space arg", "--flag"],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            text=True)
    deadline = time.time() + 5
    while time.time() < deadline and not out.exists():
        check(proc.poll() is None,
              f"EXEC_LOCKED_TOOL_EXITED {proc.returncode}")
        time.sleep(0.02)
    check(out.exists(), "EXEC_LOCKED_TOOL_NOT_STARTED")
    with open(lock, "r+b") as probe:
        busy = False
        try:
            fcntl.lockf(probe, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            busy = exc.errno in (errno.EACCES, errno.EAGAIN)
        check(busy, "EXEC_LOCKED_FD_NOT_INHERITED")
    stop.write_text("stop\n", encoding="utf-8")
    stdout, stderr = proc.communicate(timeout=10)
    check(proc.returncode == 0,
          f"EXEC_LOCKED_TOOL_RC {proc.returncode} {stdout} {stderr}")
    check(out.read_text(encoding="utf-8") == "space arg\n--flag",
          f"EXEC_LOCKED_ARGS {out.read_text(encoding='utf-8')!r}")
    fork_tool = work / "fork_tool.py"
    fork_tool.write_text("""#!/usr/bin/env python3
import os, sys, time
out = sys.argv[1]
pidfile = sys.argv[2]
child = os.fork()
if child == 0:
    devnull = os.open(os.devnull, os.O_RDWR)
    for fd in (0, 1, 2):
        os.dup2(devnull, fd)
    if devnull > 2:
        os.close(devnull)
    time.sleep(30)
    os._exit(0)
with open(pidfile, "w", encoding="utf-8") as handle:
    handle.write(str(child))
with open(out, "w", encoding="utf-8") as handle:
    handle.write("parent-exit")
os._exit(0)
""", encoding="utf-8")
    fork_tool.chmod(0o755)
    fork_out = work / "fork-out.txt"
    fork_pid = work / "fork-pid.txt"
    fork_proc = run_capture([str(binary), "exec-locked", str(lock),
                             str(fork_tool), str(fork_out), str(fork_pid)],
                            timeout=10)
    check(fork_proc.returncode == 0 and fork_out.exists(),
          f"EXEC_LOCKED_FORK_PARENT {fork_proc.returncode} {fork_proc.stderr}")
    child_pid = int(fork_pid.read_text(encoding="utf-8"))
    try:
        with open(lock, "r+b") as probe:
            busy = False
            try:
                fcntl.lockf(probe, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError as exc:
                busy = exc.errno in (errno.EACCES, errno.EAGAIN)
            check(busy, "EXEC_LOCKED_FORK_DROPPED_LOCK")
    finally:
        try:
            os.kill(child_pid, 9)
        except ProcessLookupError:
            pass
        deadline = time.time() + 5
        while time.time() < deadline:
            try:
                os.kill(child_pid, 0)
            except ProcessLookupError:
                break
            time.sleep(0.02)
    deadline = time.time() + 5
    while time.time() < deadline:
        with open(lock, "r+b") as probe:
            try:
                fcntl.lockf(probe, fcntl.LOCK_EX | fcntl.LOCK_NB)
                fcntl.lockf(probe, fcntl.LOCK_UN)
                break
            except OSError:
                time.sleep(0.02)
    else:
        raise AssertionError("EXEC_LOCKED_FORK_STUCK")
    with open(lock, "r+b") as probe:
        fcntl.lockf(probe, fcntl.LOCK_EX | fcntl.LOCK_NB)
        fcntl.lockf(probe, fcntl.LOCK_UN)
    os.unlink(out)
    os.unlink(stop)
    os.unlink(lock)
    proc = run_capture([str(binary), "exec-locked", str(lock), str(tool),
                        str(out), str(stop)], timeout=30)
    check(proc.returncode != 0 and "code=EXEC_LOCK_OPEN" in proc.stderr,
          f"EXEC_LOCKED_DELETED {proc.returncode} {proc.stderr}")
    emit("exec_locked_child_lease=ok host_only=yes")


def verify_empty_status(binary, root):
    empty = root / "empty-run"
    empty.mkdir()
    status = run_capture([str(binary), "status", "--run-dir", str(empty)])
    check(status.returncode == 0 and "state=stopped" in status.stdout,
          f"EMPTY_STATUS {status.stdout} {status.stderr}")
    stop = run_capture([str(binary), "stop", "--run-dir", str(empty)])
    check(stop.returncode == 0 and "NOT_RUNNING" in stop.stdout,
          f"EMPTY_STOP {stop.stdout} {stop.stderr}")
    (empty / "runtime.state").write_text(
        "format=loa-runtime-state/v1\nstate=starting\nsupervisor_pid=\n"
        "supervisor_start=\ndb_pid=\ndb_start=\nauth_pid=\nauth_start=\n"
        "world_pid=\nworld_start=\n", encoding="utf-8")
    status = run_capture([str(binary), "status", "--run-dir", str(empty)])
    check(status.returncode == 0 and "state=stale" in status.stdout,
          f"EMPTY_PID_STATUS {status.stdout} {status.stderr}")
    stop = run_capture([str(binary), "stop", "--run-dir", str(empty)])
    check(stop.returncode == 0 and "NOT_RUNNING" in stop.stdout,
          f"EMPTY_PID_STOP {stop.stdout} {stop.stderr}")
    emit("empty_status_stop=ok host_only=yes")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--report")
    args = parser.parse_args()
    init_module = load_module(INIT_CHECK, "companion_db_init_check")
    manifest_module = load_module(REPO / "tools/game_data_manifest.py",
                                  "game_data_manifest")
    with runtime_fixture() as root:
        binary = root / "companion_runtime"
        init_binary = root / "companion_db"
        compile_runtime(binary)
        compiler = shutil.which("g++") or shutil.which("c++")
        proc = run_capture([
            compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
            "-o", str(init_binary),
            str(REPO / "contrib/android/companion/companion_db.cpp"),
        ], timeout=120)
        check(proc.returncode == 0, f"INIT_COMPILE_FAILED {proc.stderr[-500:]}")
        runtime = init_module.make_runtime_fixture(root, DEFAULT_LINUX_BUILD)
        auth_port = free_port()
        world_port = free_port()
        while world_port == auth_port:
            world_port = free_port()
        stack = root / "stack"
        stack.mkdir()
        init_stack(init_module, init_binary, stack, runtime, auth_port, world_port)
        make_game_data(stack, manifest_module)
        bins = root / "bin"
        bins.mkdir()
        auth_bin = bins / "fake_auth.py"
        world_bin = bins / "fake_world.py"
        write_fake_service(auth_bin, "auth")
        write_fake_service(world_bin, "world")
        verify_listener_protocol_validation(root)
        verify_unlink_hook_contract(root, init_module)
        verify_wrapper_contract(root, init_module)
        verify_engine_gate_contract(root, init_module)
        verify_reap_contract(root, init_module)
        order_file = root / "stop-order.txt"
        order_file.write_text("", encoding="utf-8")

        verify_stack(binary, init_module, stack, DEFAULT_ENGINE, auth_bin,
                     world_bin, auth_port, world_port, order_file)
        verify_lease_interleavings(binary, init_module, stack, DEFAULT_ENGINE,
                                   auth_bin, world_bin, auth_port, world_port,
                                   root)
        verify_supervisor_death_windows(binary, init_module, stack,
                                        DEFAULT_ENGINE, auth_bin, world_bin,
                                        auth_port, world_port, root)
        verify_unleased_live_db_refusal(binary, init_module, stack,
                                        DEFAULT_ENGINE, auth_bin, world_bin,
                                        auth_port, world_port)
        verify_orphan_lease_and_fd_regressions(binary, init_module, stack,
                                               DEFAULT_ENGINE, auth_bin,
                                               world_bin, auth_port,
                                               world_port)
        verify_db_kill_runtime_state_distinction(binary, init_module, stack,
                                                 DEFAULT_ENGINE, auth_bin,
                                                 world_bin, auth_port,
                                                 world_port)
        verify_pending_and_stop_guards(binary, stack, DEFAULT_ENGINE, auth_bin,
                                       world_bin, auth_port, world_port,
                                       order_file)
        verify_delayed_world_adoption(binary, stack, DEFAULT_ENGINE, auth_bin,
                                      world_bin, auth_port, world_port,
                                      order_file)
        verify_long_world_loading(binary, stack, DEFAULT_ENGINE, auth_bin,
                                  world_bin, auth_port, world_port,
                                  order_file)
        verify_failures(binary, stack, DEFAULT_ENGINE, auth_bin, world_bin,
                        auth_port, world_port, order_file, manifest_module)
        verify_closed_doors(binary, stack, DEFAULT_ENGINE, auth_bin, world_bin,
                            auth_port, world_port)
        verify_local_network_mode(binary, stack, DEFAULT_ENGINE, auth_bin,
                                  world_bin, auth_port, world_port)
        verify_restart(binary, stack, DEFAULT_ENGINE, auth_bin, world_bin,
                       auth_port, world_port, order_file)
        verify_power_policies(binary, stack, DEFAULT_ENGINE, auth_bin, world_bin,
                              auth_port, world_port, order_file)
        verify_review_recovery_guards(binary, stack, DEFAULT_ENGINE, auth_bin,
                                      world_bin, auth_port, world_port)
        verify_guard_lease_regressions(root)
        verify_exec_locked(binary, root)
        verify_empty_status(binary, root)
        support = init_module.load_lease_hook_support()
        runtime_sha256 = support.sha256_file(binary)
        init_sha256 = support.sha256_file(init_binary)
        revision = support.source_revision(REPO)
        leftovers = fixture_processes(root)
        if leftovers:
            pid, cmdline = leftovers[0]
            detail = " ".join(cmdline[:5])[:240]
            check(False, f"RUNTIME_FINAL_LEFTOVER_PROCESS count={len(leftovers)} "
                         f"pid={pid} cmd={detail!r}")
        emit(f"source_revision={revision}")
        emit(f"runtime_binary_sha256={runtime_sha256} "
             f"db_binary_sha256={init_sha256}")
        emit(f"cases_executed={len(EXECUTED_CASES)} "
             f"expected={RUNTIME_EXPECTED_CASES}")
        check(len(EXECUTED_CASES) == RUNTIME_EXPECTED_CASES,
              f"RUNTIME_CASE_COUNT_MISMATCH executed={len(EXECUTED_CASES)} "
              f"expected={RUNTIME_EXPECTED_CASES}")

    lines = [
        "COMPANION_RUNTIME_CHECK_PASS host_only=yes backend=linux_mariadb_11.8.10 "
        "services=fake_auth_world cross_build_only=no",
    ]
    for line in lines:
        emit(line)
    if args.report:
        Path(args.report).write_text(
            "\n".join(EMITTED_LINES) + "\n", encoding="utf-8")


if __name__ == "__main__":
    try:
        main()
    except CheckFailure as exc:
        print(f"COMPANION_RUNTIME_CHECK_FAIL {exc}", flush=True)
        sys.exit(1)
    except Exception as exc:
        print(f"COMPANION_RUNTIME_CHECK_ERROR {type(exc).__name__}: {exc}", flush=True)
        sys.exit(1)
