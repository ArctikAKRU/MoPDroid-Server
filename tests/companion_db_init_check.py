#!/usr/bin/env python3
"""Build and verify the native companion database initialization helper on Linux.

The helper itself is portable C++17 code intended for the Android ARM64
companion. This test compiles the host binary, stages minimal runtime assets
from the Linux MariaDB 11.8.10 build, and exercises initialization, credential
hardening, restart persistence, idempotency, unsafe paths, lock contention, and
failed bootstrap cleanup against the Linux 11.8.10 engine.

This is host-side functional evidence for the shared SQL/runtime logic, not
Android device execution evidence.
"""
import argparse
import errno
import fcntl
import hashlib
import importlib.util
import os
import re
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SOURCE = REPO / "contrib/android/companion/companion_db.cpp"
STAGE_TOOL = REPO / "tools/android_runtime_stage.py"
LEASE_HOOK_SUPPORT = REPO / "tests/lease_interleave_support.py"
DEFAULT_LINUX_BUILD = Path("/work/build/mariadb-linux-x64")
DEFAULT_ENGINE = DEFAULT_LINUX_BUILD / "sql/mariadbd"
DEFAULT_CLIENT = Path("/opt/mariadb/bin/mariadb")


class CheckFailure(Exception):
    pass


EXPECTED_CASES = (
    "valid_init",
    "database_access",
    "restart_persistence",
    "gm_accounts",
    "no_default_accounts",
    "least_privilege",
    "realm_port_update", "realm_address_update",
    "db_helper_held_lease_no_engine",
    "db_helper_blocked_and_legacy_engine_controls",
    "db_helper_unleased_live_no_engine",
    "db_helper_ambiguous_no_engine",
    "db_lease_live_socket_interleaving",
    "db_lease_contention_socket_preserved",
    "idempotency",
    "incomplete",
    "symlink_data",
    "lock_contention",
    "playerbots_config",
    "broken_bootstrap",
    "symlink_template",
    "missing_auth_schema",
    "corrupt_auth_schema",
)
EXECUTED_CASES = []
REPORT_LINES = []


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def emit(text=""):
    print(text, flush=True)
    REPORT_LINES.append(text)


def record_case(name):
    check(name in EXPECTED_CASES, f"UNEXPECTED_CASE {name}")
    check(name not in EXECUTED_CASES, f"DUPLICATE_CASE {name}")
    EXECUTED_CASES.append(name)
    emit(f"CASE {name}")


def run_capture(cmd, timeout=120, input_text=None, env=None):
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout,
                              input=input_text, env=env)
    except FileNotFoundError as exc:
        raise CheckFailure(f"COMMAND_NOT_FOUND {cmd[0]}: {exc}") from exc
    except subprocess.TimeoutExpired as exc:
        raise CheckFailure(f"COMMAND_TIMEOUT {timeout}s: {' '.join(map(str, cmd))}") from exc
    return proc


def load_stage_module():
    spec = importlib.util.spec_from_file_location("android_runtime_stage", STAGE_TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def load_lease_hook_support():
    spec = importlib.util.spec_from_file_location("lease_interleave_support",
                                                   LEASE_HOOK_SUPPORT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def lease_is_locked(path):
    fd = os.open(str(path), os.O_RDWR | os.O_CLOEXEC)
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return True
        fcntl.flock(fd, fcntl.LOCK_UN)
        return False
    finally:
        os.close(fd)


def compile_host(output):
    compiler = shutil.which("g++") or shutil.which("c++")
    check(compiler is not None, "NO_CXX_COMPILER")
    proc = run_capture([
        compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
        "-o", str(output), str(SOURCE),
    ], timeout=120)
    check(proc.returncode == 0,
          f"HOST_COMPILE_FAILED: {proc.stderr[-800:]}")
    check(output.is_file() and os.access(output, os.X_OK), "HOST_BINARY_MISSING")


def make_runtime_fixture(root, linux_build, broken_bootstrap=False,
                         missing_auth=False, corrupt_auth=False):
    module = load_stage_module()
    templates = module.build_templates()
    bootstrap_text, _ = module.build_bootstrap_sql(linux_build)
    if broken_bootstrap:
        bootstrap_text = "THIS IS NOT VALID SQL;\n"
    runtime = root / "runtime"
    (runtime / "share/mariadb").mkdir(parents=True)
    (runtime / "templates").mkdir()
    (runtime / "sql/base").mkdir(parents=True)
    if corrupt_auth:
        (runtime / "sql/base/auth.sql").write_text("THIS IS NOT VALID SQL;\n",
                                                   encoding="utf-8")
    elif not missing_auth:
        (runtime / "sql/base/auth.sql").write_text(
            (REPO / "sql/base/auth.sql").read_text(encoding="utf-8"),
            encoding="utf-8")
    (runtime / "share/mariadb/bootstrap.sql").write_text(bootstrap_text, encoding="utf-8")
    (runtime / "share/mariadb/mariadb_upgrade_info").write_text(
        "11.8.10-MariaDB", encoding="utf-8")
    for name, text in templates.items():
        (runtime / "templates" / name).write_text(text, encoding="utf-8")
    return runtime


def init_args(binary, runtime, root, data_name="dbdata", socket_rel="run/db.sock",
              engine=DEFAULT_ENGINE, client=DEFAULT_CLIENT):
    return [
        str(binary), "init",
        "--runtime-dir", str(runtime),
        "--config-dir", str(root / "config"),
        "--db-data-dir", str(root / data_name),
        "--run-dir", str(root / "run"),
        "--tmp-dir", str(root / "tmp"),
        "--log-dir", str(root / "log"),
        "--game-data-dir", str(root / "game-data"),
        "--socket", str(root / socket_rel),
        "--mariadbd", str(engine),
        "--mariadb-cli", str(client),
        "--ready-timeout", "25",
        "--init-timeout", "60",
    ]


def write_client_cnf(path, socket, user, password=None):
    lines = ["[client]", f"user={user}"]
    if password is not None:
        lines.append(f"password={password}")
    lines.extend([f'socket="{socket}"', "protocol=socket", "connect-timeout=5"])
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    path.chmod(0o600)


def query(client, cnf, sql, timeout=20):
    return run_capture([
        str(client), f"--defaults-file={cnf}", "-N", "-B",
    ], timeout=timeout, input_text=sql)


def parse_credentials(path):
    values = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            values[key] = value
    return values


def start_server(engine, config_path, log_path):
    log = open(log_path, "ab")
    proc = subprocess.Popen(
        [str(engine), f"--defaults-file={config_path}"],
        stdout=log, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
    log.close()
    return proc


def wait_server(client, cnf_path, socket_path, proc, timeout=25):
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        if proc.poll() is not None:
            raise CheckFailure(f"RESTART_SERVER_EXITED_EARLY rc={proc.returncode}")
        probe = query(client, cnf_path, "SELECT 1;\n", timeout=5)
        if probe.returncode == 0 and probe.stdout.strip() == "1":
            return
        last = probe.stderr.strip()
        time.sleep(0.25)
    raise CheckFailure(f"RESTART_SERVER_NOT_READY {last}")


def stop_server(proc, timeout=30):
    if proc.poll() is not None:
        check(proc.returncode == 0,
              f"RESTART_SERVER_EARLY_FAILURE rc={proc.returncode}")
        return
    proc.terminate()
    try:
        rc = proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait(timeout=5)
        raise CheckFailure("RESTART_SERVER_STOP_TIMEOUT")
    check(rc == 0, f"RESTART_SERVER_NONGRACEFUL_SHUTDOWN rc={rc}")


def build_proc_net_blocker(root, block_proc_dir=False):
    compiler = shutil.which("cc") or shutil.which("gcc") or shutil.which("clang")
    check(compiler is not None, "NO_C_COMPILER")
    suffix = "proc_dir" if block_proc_dir else "net_unix"
    source = root / f"block_{suffix}.c"
    output = root / f"block_{suffix}.so"
    source.write_text(r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <string.h>
#include <stdio.h>
#ifdef BLOCK_PROC_DIR
#include <dirent.h>
DIR* opendir(const char* p) {
    if (strcmp(p, "/proc") == 0) { errno = EACCES; return 0; }
    static DIR* (*real_opendir)(const char*) = 0;
    if (!real_opendir) real_opendir = dlsym(RTLD_NEXT, "opendir");
    return real_opendir(p);
}
#endif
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
    compile_args = [compiler, "-shared", "-fPIC", "-O2", "-o", str(output),
                    str(source), "-ldl"]
    if block_proc_dir:
        compile_args.append("-DBLOCK_PROC_DIR")
    built = run_capture(compile_args, timeout=60)
    check(built.returncode == 0,
          f"PROC_NET_BLOCKER_COMPILE_FAILED {built.stderr[-300:]}")
    return output


def no_temp_dirs(parent, base):
    return not list(parent.glob(base + ".tmp.*"))


def account_args(binary, root, client, username):
    return [
        str(binary), "account-create",
        "--config-dir", str(root / "config"),
        "--run-dir", str(root / "run"),
        "--mariadb-cli", str(client),
        "--socket", str(root / "run/db.sock"),
        "--username", username,
    ]


def account_count_args(binary, root, client):
    return [
        str(binary), "account-count",
        "--config-dir", str(root / "config"),
        "--run-dir", str(root / "run"),
        "--mariadb-cli", str(client),
        "--socket", str(root / "run/db.sock"),
    ]


def legacy_admin_args(binary, root, client):
    return [
        str(binary), "account-ensure-admin",
        "--config-dir", str(root / "config"),
        "--run-dir", str(root / "run"),
        "--mariadb-cli", str(client),
        "--socket", str(root / "run/db.sock"),
    ]


def realm_port_args(binary, root, client, world_port, expected_world_port,
                    engine=DEFAULT_ENGINE, config_dir=None, socket_path=None):
    config = config_dir if config_dir is not None else root / "config"
    socket = socket_path if socket_path is not None else root / "run/db.sock"
    return [
        str(binary), "update-realm-port",
        "--config-dir", str(config),
        "--db-data-dir", str(root / "dbdata"),
        "--run-dir", str(root / "run"),
        "--tmp-dir", str(root / "tmp"),
        "--log-dir", str(root / "log"),
        "--socket", str(socket),
        "--mariadbd", str(engine),
        "--mariadb-cli", str(client),
        "--world-port", str(world_port),
        "--expected-world-port", str(expected_world_port),
    ]


def verify_lease_live_socket_interleaving(binary, helper_root, engine, client):
    support = load_lease_hook_support()
    hook_root = helper_root / "lease-interleave"
    hook_root.mkdir(mode=0o700, exist_ok=True)
    hook, detail = support.build_hook(hook_root)
    check(hook is not None, f"LEASE_INTERLEAVE_HOOK_BUILD {detail}")
    engine_wrapper = support.build_engine_wrapper(hook_root, engine)
    lease = helper_root / "run/.mariadb.lease"
    sock = helper_root / "run/db.sock"
    check(not lease.exists() or not lease_is_locked(lease),
          "DB_LEASE_INTERLEAVE_LEASE_HELD_BEFORE_UNLINK")
    lease.unlink(missing_ok=True)
    sock.unlink(missing_ok=True)

    def run_live_case(name, listening):
        ready = hook_root / f"ready-{name}"
        go = hook_root / f"go-{name}"
        timed_out = hook_root / f"timeout-{name}"
        for marker in (ready, go, timed_out):
            marker.unlink(missing_ok=True)
        env = os.environ.copy()
        env["LD_PRELOAD"] = str(hook)
        env["LOA_LEASE_INTERLEAVE_PATH"] = str(lease.resolve())
        env["LOA_LEASE_INTERLEAVE_READY"] = str(ready)
        env["LOA_LEASE_INTERLEAVE_GO"] = str(go)
        env["LOA_LEASE_INTERLEAVE_TIMEOUT"] = str(timed_out)
        contended = hook_root / f"contended-{name}"
        contended.unlink(missing_ok=True)
        env["LOA_LEASE_INTERLEAVE_CONTENDED"] = str(contended)
        engine_marker = hook_root / f"engine-{name}"
        engine_marker.unlink(missing_ok=True)
        env["LOA_TEST_ENGINE_MARKER"] = str(engine_marker)
        env["LOA_TEST_ENGINE_PHASE"] = f"db_live_{name}"

        def diagnostics():
            return (
                f"ready={ready.exists()} go={go.exists()} "
                f"timeout={timed_out.exists()} "
                f"contended={contended.exists()} "
                f"engine={engine_marker.exists()} "
                f"engine_tag={support.marker_has_line(engine_marker, 'engine')} "
                f"wrapper_records={len(support.wrapper_records(engine_marker, f'db_live_{name}'))}")
        proc = subprocess.Popen(
            realm_port_args(binary, helper_root, client, 8085, 8085,
                            engine=engine_wrapper),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env,
            start_new_session=True)
        live = None
        probe_fd = None
        try:
            reached = support.wait_marker(ready, timeout=15, proc=proc)
            if not reached:
                snapshot = diagnostics()
                out, err = support.reap_process(proc)
                check(False, f"DB_LEASE_INTERLEAVE_NOT_REACHED {name} "
                             f"{snapshot} rc={proc.returncode} "
                             f"out={(out or '')[-300:]!r} "
                             f"err={(err or '')[-300:]!r}")
            check(not timed_out.exists(),
                  f"DB_LEASE_INTERLEAVE_HOOK_TIMEOUT {name}")
            check(lease.is_file(), f"DB_LEASE_INTERLEAVE_LEASE_MISSING {name}")
            lease_stat = os.lstat(lease)
            check(stat.S_ISREG(lease_stat.st_mode),
                  f"DB_LEASE_INTERLEAVE_LEASE_TYPE {name}")
            probe_fd = os.open(str(lease),
                               os.O_RDWR | os.O_CLOEXEC | os.O_NOFOLLOW)
            probe_stat = os.fstat(probe_fd)
            check(stat.S_ISREG(probe_stat.st_mode) and
                  (probe_stat.st_dev, probe_stat.st_ino) ==
                  (lease_stat.st_dev, lease_stat.st_ino),
                  f"DB_LEASE_INTERLEAVE_PROBE_IDENTITY {name}")
            try:
                fcntl.flock(probe_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                fcntl.flock(probe_fd, fcntl.LOCK_UN)
                check(False, f"DB_LEASE_INTERLEAVE_LEASE_NOT_HELD {name}")
            except BlockingIOError:
                pass
            live = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            live.bind(str(sock))
            if listening:
                live.listen(5)
            socket_stat = os.lstat(sock)
            check(stat.S_ISSOCK(socket_stat.st_mode),
                  f"DB_LEASE_INTERLEAVE_SOCKET_TYPE {name}")
            data_snapshot = support.path_metadata_snapshot(helper_root / "dbdata")
            go.write_text("go\n", encoding="utf-8")
            try:
                out, err = proc.communicate(timeout=40)
            except subprocess.TimeoutExpired as exc:
                snapshot = diagnostics()
                out, err = support.reap_process(proc)
                check(False,
                      f"DB_LEASE_INTERLEAVE_LIVE_TIMEOUT {name} "
                      f"{snapshot} "
                      f"err={(getattr(exc, 'stderr', '') or '')[-300:]!r}")
            leftovers = support.wait_no_fixture_processes(
                helper_root, timeout=10, settle=0.3)
            check(not leftovers,
                  f"DB_LEASE_INTERLEAVE_LIVE_LEFTOVER {name} "
                  f"{support.describe_fixture_processes(leftovers)} "
                  f"{diagnostics()}")
            check(proc.returncode != 0 and "DB_ALREADY_RUNNING" in err,
                  f"DB_LEASE_INTERLEAVE_LIVE_NOT_REJECTED {name} "
                  f"rc={proc.returncode} out={out[-300:]!r} err={err[-500:]!r}")
            check(not timed_out.exists(),
                  f"DB_LEASE_INTERLEAVE_HOOK_TIMEOUT {name}")
            check(not contended.exists(),
                  f"DB_LEASE_INTERLEAVE_WRONG_REJECTION_REASON {name}")
            check(not engine_marker.exists() and
                  len(support.wrapper_records(
                      engine_marker, f"db_live_{name}")) == 0,
                  f"DB_LEASE_INTERLEAVE_ENGINE_LAUNCHED {name} "
                  f"{diagnostics()}")
            check(support.path_metadata_snapshot(helper_root / "dbdata") ==
                  data_snapshot, f"DB_LEASE_INTERLEAVE_DATA_CHANGED {name}")
            check(sock.exists(), f"DB_LEASE_INTERLEAVE_SOCKET_REMOVED {name}")
            after_socket = os.lstat(sock)
            check(stat.S_ISSOCK(after_socket.st_mode) and
                  (after_socket.st_dev, after_socket.st_ino) ==
                  (socket_stat.st_dev, socket_stat.st_ino),
                  f"DB_LEASE_INTERLEAVE_SOCKET_REPLACED {name}")
            check(lease.exists(), f"DB_LEASE_INTERLEAVE_LEASE_UNLINKED {name}")
            after_lease = os.lstat(lease)
            check(stat.S_ISREG(after_lease.st_mode) and
                  (after_lease.st_dev, after_lease.st_ino) ==
                  (lease_stat.st_dev, lease_stat.st_ino),
                  f"DB_LEASE_INTERLEAVE_LEASE_REPLACED {name}")
            check(not lease_is_locked(lease),
                  f"DB_LEASE_INTERLEAVE_LEASE_STILL_HELD {name}")
            if listening:
                client_probe = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                try:
                    client_probe.settimeout(2)
                    client_probe.connect(str(sock))
                finally:
                    client_probe.close()
        finally:
            try:
                support.reap_process(proc)
            finally:
                support.kill_fixture_processes(helper_root, timeout=5)
                if probe_fd is not None:
                    os.close(probe_fd)
                if live is not None:
                    live.close()
                sock.unlink(missing_ok=True)
                lease.unlink(missing_ok=True)
                for marker in (ready, go, timed_out, contended, engine_marker):
                    marker.unlink(missing_ok=True)

    run_live_case("bound", False)
    run_live_case("listening", True)
    record_case("db_lease_live_socket_interleaving")

    lease_fd = os.open(str(lease),
                       os.O_RDWR | os.O_CREAT | os.O_CLOEXEC | os.O_NOFOLLOW,
                       0o600)
    stale = None
    socket_pin = None
    contended = hook_root / "contended"
    ready_contended = hook_root / "ready-contended"
    engine_contended_absent = hook_root / "engine-contended-absent"
    engine_contended_stale = hook_root / "engine-contended-stale"
    try:
        os.fchmod(lease_fd, 0o600)
        fcntl.flock(lease_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        lease_stat = os.lstat(lease)
        lease_open_stat = os.fstat(lease_fd)
        check(stat.S_ISREG(lease_open_stat.st_mode) and
              (lease_open_stat.st_dev, lease_open_stat.st_ino) ==
              (lease_stat.st_dev, lease_stat.st_ino),
              "DB_LEASE_CONTENTION_LEASE_IDENTITY")
        env = os.environ.copy()
        env.pop("LOA_LEASE_INTERLEAVE_GO", None)
        env.pop("LOA_LEASE_INTERLEAVE_TIMEOUT", None)
        env["LD_PRELOAD"] = str(hook)
        env["LOA_LEASE_INTERLEAVE_PATH"] = str(lease.resolve())
        env["LOA_LEASE_INTERLEAVE_CONTENDED"] = str(contended)
        env["LOA_LEASE_INTERLEAVE_READY"] = str(ready_contended)
        env["LOA_TEST_ENGINE_MARKER"] = str(engine_contended_absent)
        env["LOA_TEST_ENGINE_PHASE"] = "db_contention_absent"
        contended.unlink(missing_ok=True)
        ready_contended.unlink(missing_ok=True)
        engine_contended_absent.unlink(missing_ok=True)
        data_snapshot = support.path_metadata_snapshot(helper_root / "dbdata")
        absent = run_capture(realm_port_args(binary, helper_root, client, 8085,
                                             8085, engine=engine_wrapper),
                             timeout=30, env=env)
        leftovers = support.wait_no_fixture_processes(
            helper_root, timeout=10, settle=0.3)
        check(not leftovers,
              f"DB_LEASE_CONTENTION_ABSENT_LEFTOVER "
              f"{support.describe_fixture_processes(leftovers)}")
        check(absent.returncode != 0 and
              "DB_ALREADY_RUNNING" in absent.stderr,
              f"DB_LEASE_CONTENTION_ABSENT_NOT_REJECTED {absent.stderr}")
        check(not sock.exists(), "DB_LEASE_CONTENTION_ABSENT_CREATED_SOCKET")
        check(not ready_contended.exists(),
              "DB_LEASE_CONTENTION_ABSENT_WRONG_REASON")
        check(not engine_contended_absent.exists() and
              len(support.wrapper_records(
                  engine_contended_absent, "db_contention_absent")) == 0,
              "DB_LEASE_CONTENTION_ABSENT_ENGINE_LAUNCHED")
        check(support.path_metadata_snapshot(helper_root / "dbdata") ==
              data_snapshot, "DB_LEASE_CONTENTION_ABSENT_DATA_CHANGED")
        check(contended.read_text(encoding="utf-8").strip() ==
              f"errno={errno.EAGAIN}", "DB_LEASE_CONTENTION_ABSENT_MARKER")
        stale = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        stale.bind(str(sock))
        stale.close()
        stale = None
        socket_stat = os.lstat(sock)
        check(stat.S_ISSOCK(socket_stat.st_mode),
              "DB_LEASE_CONTENTION_SOCKET_TYPE")
        socket_pin = os.open(str(sock), os.O_PATH | os.O_NOFOLLOW | os.O_CLOEXEC)
        contended.unlink(missing_ok=True)
        ready_contended.unlink(missing_ok=True)
        env["LOA_TEST_ENGINE_MARKER"] = str(engine_contended_stale)
        env["LOA_TEST_ENGINE_PHASE"] = "db_contention_stale"
        engine_contended_stale.unlink(missing_ok=True)
        data_snapshot = support.path_metadata_snapshot(helper_root / "dbdata")
        held = run_capture(realm_port_args(binary, helper_root, client, 8085,
                                           8085, engine=engine_wrapper),
                           timeout=30, env=env)
        leftovers = support.wait_no_fixture_processes(
            helper_root, timeout=10, settle=0.3)
        check(not leftovers,
              f"DB_LEASE_CONTENTION_STALE_LEFTOVER "
              f"{support.describe_fixture_processes(leftovers)}")
        check(held.returncode != 0 and "DB_ALREADY_RUNNING" in held.stderr,
              f"DB_HELPER_HELD_LEASE_NOT_REJECTED {held.stderr}")
        check(not ready_contended.exists(),
              "DB_LEASE_CONTENTION_STALE_WRONG_REASON")
        check(not engine_contended_stale.exists() and
              len(support.wrapper_records(
                  engine_contended_stale, "db_contention_stale")) == 0,
              "DB_LEASE_CONTENTION_STALE_ENGINE_LAUNCHED")
        check(support.path_metadata_snapshot(helper_root / "dbdata") ==
              data_snapshot, "DB_LEASE_CONTENTION_STALE_DATA_CHANGED")
        check(contended.read_text(encoding="utf-8").strip() ==
              f"errno={errno.EAGAIN}", "DB_LEASE_CONTENTION_STALE_MARKER")
        check(sock.exists(), "DB_LEASE_CONTENTION_SOCKET_REMOVED")
        after_socket = os.lstat(sock)
        check(stat.S_ISSOCK(after_socket.st_mode) and
              (after_socket.st_dev, after_socket.st_ino) ==
              (socket_stat.st_dev, socket_stat.st_ino),
              "DB_LEASE_CONTENTION_SOCKET_REPLACED")
        check(lease.exists(), "DB_LEASE_CONTENTION_LEASE_UNLINKED")
        after_lease = os.lstat(lease)
        check(stat.S_ISREG(after_lease.st_mode) and
              (after_lease.st_dev, after_lease.st_ino) ==
              (lease_stat.st_dev, lease_stat.st_ino),
              "DB_LEASE_CONTENTION_LEASE_REPLACED")
        check(lease_is_locked(lease), "DB_LEASE_CONTENTION_LOCK_LOST")
    finally:
        support.kill_fixture_processes(helper_root, timeout=5)
        if stale is not None:
            stale.close()
        if socket_pin is not None:
            os.close(socket_pin)
        sock.unlink(missing_ok=True)
        contended.unlink(missing_ok=True)
        ready_contended.unlink(missing_ok=True)
        engine_contended_absent.unlink(missing_ok=True)
        engine_contended_stale.unlink(missing_ok=True)
        fcntl.flock(lease_fd, fcntl.LOCK_UN)
        os.close(lease_fd)
        lease.unlink(missing_ok=True)
    record_case("db_lease_contention_socket_preserved")


def verify_realm_port_update(binary, helper_root, engine, client):
    config_dir = helper_root / "config"
    sock = str(helper_root / "run/db.sock")
    creds = parse_credentials(config_dir / "db-credentials")
    app_cnf = helper_root / "run/port-app.cnf"
    write_client_cnf(app_cnf, sock, creds["DB_USER"], creds["DB_PASSWORD"])
    check(not Path(sock).exists(), "PORT_TEST_SOCKET_PRESENT_BEFORE")
    # A realm that points to another computer is not ours to change.
    server = start_server(engine, config_dir / "mariadb.cnf",
                          helper_root / "log/port-foreign.log")
    try:
        wait_server(client, app_cnf, sock, server)
        foreign = query(client, app_cnf,
                        "UPDATE auth.realmlist SET address='203.0.113.7' "
                        "WHERE id=1; SELECT address FROM auth.realmlist "
                        "WHERE id=1;\n")
        check(foreign.returncode == 0 and
              foreign.stdout.strip() == "203.0.113.7",
              f"REALM_FOREIGN_SETUP_FAILED {foreign.stderr}")
    finally:
        stop_server(server)
    upstream = run_capture(realm_port_args(binary, helper_root, client, 8185,
                                           8085, engine=engine), timeout=90)
    check(upstream.returncode != 0 and
          "REALMLIST_ENDPOINT_UNEXPECTED" in upstream.stderr,
          f"REALM_UPSTREAM_ENDPOINT_NOT_REJECTED {upstream.stderr}")
    check(not Path(sock).exists(), "REALM_UPSTREAM_SOCKET_LEFT")
    server = start_server(engine, config_dir / "mariadb.cnf",
                          helper_root / "log/port-repair.log")
    try:
        wait_server(client, app_cnf, sock, server)
        repaired = query(client, app_cnf,
                         "UPDATE auth.realmlist SET address='127.0.0.1', "
                         "localAddress='127.0.0.1', port=8085 WHERE id=1;\n")
        check(repaired.returncode == 0, f"REALM_REPAIR_FAILED {repaired.stderr}")
    finally:
        stop_server(server)

    updated = run_capture(realm_port_args(binary, helper_root, client, 8185,
                                          8085, engine=engine), timeout=90)
    check(updated.returncode == 0 and
          "COMPANION_DB_REALM_PORT_OK port=8185 previous=8085" in updated.stdout,
          f"REALM_PORT_UPDATE_FAILED {updated.returncode} {updated.stderr}")
    check(not Path(sock).exists(), "REALM_PORT_SOCKET_LEFT")

    server = start_server(engine, config_dir / "mariadb.cnf",
                          helper_root / "log/port-verify.log")
    try:
        wait_server(client, app_cnf, sock, server)
        row = query(client, app_cnf,
                    "SELECT port, address, localAddress FROM auth.realmlist WHERE id=1;\n")
        check(row.returncode == 0 and
              row.stdout.strip() == "8185\t127.0.0.1\t127.0.0.1",
              f"REALM_PORT_NOT_APPLIED {row.stdout!r} {row.stderr!r}")
        lease_path = helper_root / "run/.mariadb.lease"
        check(lease_path.exists(), "REALM_PORT_BUSY_LEASE_MISSING")
        lease_before = lease_path.stat()
        busy = run_capture(realm_port_args(binary, helper_root, client, 8285,
                                           8185, engine=engine), timeout=30)
        check(busy.returncode != 0 and "DB_ALREADY_RUNNING" in busy.stderr,
              f"REALM_PORT_BUSY_DB_NOT_REJECTED {busy.stderr}")
        check(Path(sock).exists(), "REALM_PORT_BUSY_SOCKET_REMOVED")
        lease_after = lease_path.stat()
        check((lease_after.st_dev, lease_after.st_ino) ==
              (lease_before.st_dev, lease_before.st_ino),
              "REALM_PORT_BUSY_LEASE_UNLINKED")
        lease_path.unlink()
        busy_absent = run_capture(realm_port_args(binary, helper_root, client,
                                                  8285, 8185, engine=engine),
                                  timeout=30)
        check(busy_absent.returncode != 0 and
              "DB_ALREADY_RUNNING" in busy_absent.stderr,
              f"REALM_PORT_BUSY_UNLEASED_DB_NOT_REJECTED {busy_absent.stderr}")
        check(Path(sock).exists(),
              "REALM_PORT_BUSY_UNLEASED_SOCKET_REMOVED")
        check(not lease_path.exists(),
              "REALM_PORT_BUSY_UNLEASED_LEASE_CREATED")
        changed = query(client, app_cnf,
                        "UPDATE auth.realmlist SET address='10.0.0.1' WHERE id=1;\n")
        check(changed.returncode == 0, f"REALM_PORT_TEST_UPDATE_FAILED {changed.stderr}")
    finally:
        stop_server(server)

    rejected = run_capture(realm_port_args(binary, helper_root, client, 8285,
                                           8185, engine=engine), timeout=90)
    check(rejected.returncode != 0 and
          "REALMLIST_ENDPOINT_UNEXPECTED" in rejected.stderr,
          f"REALM_ENDPOINT_NOT_REJECTED {rejected.stderr}")
    check(not Path(sock).exists(), "REALM_ENDPOINT_SOCKET_LEFT")

    server = start_server(engine, config_dir / "mariadb.cnf",
                          helper_root / "log/port-restore.log")
    try:
        wait_server(client, app_cnf, sock, server)
        row = query(client, app_cnf,
                    "SELECT port, address FROM auth.realmlist WHERE id=1;\n")
        check(row.returncode == 0 and row.stdout.strip() == "8185\t10.0.0.1",
              f"REALM_ENDPOINT_REJECT_CHANGED_ROW {row.stdout!r}")
        restored = query(client, app_cnf,
                         "UPDATE auth.realmlist SET address='127.0.0.1', "
                         "localAddress='127.0.0.1' WHERE id=1;\n")
        check(restored.returncode == 0, f"REALM_ENDPOINT_RESTORE_FAILED {restored.stderr}")
    finally:
        stop_server(server)

    mismatch = run_capture(realm_port_args(binary, helper_root, client, 8285,
                                           9999, engine=engine), timeout=90)
    check(mismatch.returncode != 0 and
          "REALMLIST_PORT_UNEXPECTED" in mismatch.stderr,
          f"REALM_PORT_MISMATCH_NOT_REJECTED {mismatch.stderr}")

    restored = run_capture(realm_port_args(binary, helper_root, client, 8085,
                                           8185, engine=engine), timeout=90)
    check(restored.returncode == 0 and
          "COMPANION_DB_REALM_PORT_OK port=8085 previous=8185" in restored.stdout,
          f"REALM_PORT_RESTORE_FAILED {restored.stderr}")
    idempotent = run_capture(realm_port_args(binary, helper_root, client, 8085,
                                             1234, engine=engine), timeout=90)
    check(idempotent.returncode == 0 and
          "COMPANION_DB_REALM_PORT_OK port=8085 previous=8085" in idempotent.stdout,
          f"REALM_PORT_IDEMPOTENT_FAILED {idempotent.stderr}")

    server = start_server(engine, config_dir / "mariadb.cnf",
                          helper_root / "log/port-final.log")
    try:
        wait_server(client, app_cnf, sock, server)
        row = query(client, app_cnf,
                    "SELECT port, address, localAddress FROM auth.realmlist WHERE id=1;\n")
        check(row.returncode == 0 and
              row.stdout.strip() == "8085\t127.0.0.1\t127.0.0.1",
              f"REALM_PORT_FINAL_ROW {row.stdout!r}")
    finally:
        stop_server(server)
    record_case("realm_port_update")

    # The address the realm gives to clients, for this device or one address
    # of the local network. Nothing else in the row changes.
    def realm(command, *extra, timeout=90):
        args = realm_port_args(binary, helper_root, client, 0, 0, engine=engine)
        args[1] = command
        return run_capture(args[:args.index("--world-port")] + list(extra),
                           timeout=timeout)

    def realm_rows(log):
        server = start_server(engine, config_dir / "mariadb.cnf",
                              helper_root / f"log/{log}")
        try:
            wait_server(client, app_cnf, sock, server)
            rows = query(client, app_cnf,
                         "SELECT * FROM auth.realmlist ORDER BY id;\n"
                         "SELECT COUNT(*) FROM auth.account;\n")
            check(rows.returncode == 0, f"REALM_ROWS {rows.stderr}")
            running = realm("read-realm")
            check(running.returncode == 0 and running.stdout.startswith(
                "COMPANION_DB_REALM port="), f"REALM_READ_RUNNING {running}")
            busy = realm("update-realm-address", "--world-port", "8085",
                         "--realm-address", "127.0.0.1")
            check(busy.returncode != 0 and "DB_ALREADY_RUNNING" in busy.stderr,
                  f"REALM_ADDRESS_WHILE_RUNNING {busy.stderr}")
            return rows.stdout, running.stdout.strip()
        finally:
            stop_server(server)

    rows, told = realm_rows("realm-before.log")
    check(told == "COMPANION_DB_REALM port=8085 address=127.0.0.1 "
                  "local_address=127.0.0.1", f"REALM_READ {told}")
    for address in ("0.0.0.0", "8.8.8.8", "192.168.1.256", "192.168.01.2",
                    "example.org", "192.168.1.2'; DROP TABLE x; --", ""):
        bad = realm("update-realm-address", "--world-port", "8085",
                    "--realm-address", address)
        check(bad.returncode != 0 and ("REALMLIST_ADDRESS_INVALID" in bad.stderr
                                       or not address),
              f"REALM_ADDRESS_ACCEPTED {address} {bad.stderr}")
    bad = realm("update-realm-address", "--world-port", "8085")
    check(bad.returncode != 0, "REALM_ADDRESS_MISSING_ACCEPTED")
    bad = realm("update-realm-address", "--world-port", "8086",
                "--realm-address", "192.168.50.7")
    check(bad.returncode != 0 and "REALMLIST_PORT_UNEXPECTED" in bad.stderr,
          f"REALM_ADDRESS_WRONG_PORT {bad.stderr}")
    for _ in range(2):
        lan = realm("update-realm-address", "--world-port", "8085",
                    "--realm-address", "192.168.50.7")
        check(lan.returncode == 0 and "COMPANION_DB_REALM_ADDRESS_OK "
              "address=192.168.50.7" in lan.stdout,
              f"REALM_ADDRESS_FAILED {lan.stderr}")
    check(not Path(sock).exists(), "REALM_ADDRESS_SOCKET_LEFT")
    changed, told = realm_rows("realm-lan.log")
    check(changed == rows.replace("127.0.0.1", "192.168.50.7", 2) and
          "192.168.50.7" in told, f"REALM_ADDRESS_ROW {changed!r} {rows!r}")
    # The port alone is only changed for this device; with an address both
    # change in one step, from the former port or from none that is known.
    port = realm("update-realm-port", "--world-port", "8185",
                 "--expected-world-port", "8085")
    check(port.returncode != 0 and
          "REALMLIST_ENDPOINT_UNEXPECTED" in port.stderr,
          f"REALM_LAN_PORT {port.stderr}")
    port = realm("update-realm-port", "--world-port", "8185",
                 "--expected-world-port", "8085", "--realm-address",
                 "192.168.50.7")
    check(port.returncode != 0 and "INVALID_ARGUMENT" in port.stderr,
          f"REALM_PORT_WITH_ADDRESS {port.stderr}")
    for new, former, code in (("8185", "8086", "REALMLIST_PORT_UNEXPECTED"),
                              ("40185", "8085", ""), ("40185", "8085", ""),
                              ("8085", "40185", "")):
        both = realm("update-realm-address", "--world-port", new,
                     "--expected-world-port", former, "--realm-address",
                     "10.0.0.9" if new == "40185" else "192.168.50.7")
        check((both.returncode == 0) == (not code) and code in both.stderr and
              (code or f" port={new} " in both.stdout),
              f"REALM_PORT_AND_ADDRESS {new} {both}")
    # Said to be done, but something else was stored: no success.
    for change in ("CREATE TRIGGER auth.elsewhere BEFORE UPDATE ON "
                   "auth.realmlist FOR EACH ROW SET NEW.localAddress="
                   "'10.9.9.9';", "DROP TRIGGER auth.elsewhere;"):
        server = start_server(engine, config_dir / "mariadb.cnf",
                              helper_root / "log/realm-trigger.log")
        try:
            wait_server(client, app_cnf, sock, server)
            done = query(client, helper_root / "run/root.cnf", change + "\n")
            check(done.returncode == 0, f"REALM_TRIGGER {done.stderr}")
        finally:
            stop_server(server)
        stored = realm("update-realm-address", "--world-port", "8085",
                       "--realm-address", "10.0.0.8")
        check(stored.returncode == 0 if change.startswith("DROP") else
              stored.returncode != 0 and not stored.stdout and
              "REALMLIST_ENDPOINT_UNEXPECTED" in stored.stderr,
              f"REALM_STORED_OTHERWISE {stored}")
    # An address nobody expected is told without its text, and replaced.
    server = start_server(engine, config_dir / "mariadb.cnf",
                          helper_root / "log/realm-odd.log")
    try:
        wait_server(client, app_cnf, sock, server)
        odd = query(client, app_cnf, "UPDATE auth.realmlist SET "
                                     "address='a b;c' WHERE id=1;\n")
        check(odd.returncode == 0, "REALM_ODD_SETUP")
    finally:
        stop_server(server)
    told = realm("read-realm")
    check(told.returncode == 0 and "address=other " in told.stdout,
          f"REALM_ODD_READ {told}")
    back = realm("update-realm-address", "--world-port", "8085",
                 "--realm-address", "127.0.0.1")
    check(back.returncode == 0 and "previous=other" in back.stdout,
          f"REALM_ADDRESS_BACK {back.stderr}")
    check(realm_rows("realm-after.log")[0] == rows, "REALM_ROW_NOT_RESTORED")
    record_case("realm_address_update")

    support = load_lease_hook_support()
    engine_wrapper = support.build_engine_wrapper(helper_root, engine)
    lease = helper_root / "run/.mariadb.lease"
    check(lease.is_file() and stat.S_ISREG(lease.stat().st_mode) and
          lease.stat().st_uid == os.geteuid() and
          stat.S_IMODE(lease.stat().st_mode) == 0o600,
          f"DB_LAUNCH_LEASE_INVALID {lease}")
    check(not Path(sock).exists(), "REALM_PORT_TEST_SOCKET_PRESENT")
    stale = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        stale.bind(sock)
    finally:
        stale.close()
    check(Path(sock).exists(), "STALE_SOCKET_FIXTURE_MISSING")
    lease_fd = os.open(str(lease), os.O_RDWR | os.O_CLOEXEC)
    held_marker = helper_root / "engine-held-marker"
    held_marker.unlink(missing_ok=True)
    held_env = os.environ.copy()
    held_env["LOA_TEST_ENGINE_MARKER"] = str(held_marker)
    held_env["LOA_TEST_ENGINE_PHASE"] = "db_held"
    try:
        fcntl.flock(lease_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        held = run_capture(realm_port_args(binary, helper_root, client, 8085,
                                           8085, engine=engine_wrapper),
                           timeout=30, env=held_env)
        leftovers = support.wait_no_fixture_processes(
            helper_root, timeout=10, settle=0.3)
        check(not leftovers,
              f"DB_HELPER_HELD_LEFTOVER "
              f"{support.describe_fixture_processes(leftovers)}")
        check(held.returncode != 0 and "DB_ALREADY_RUNNING" in held.stderr,
              f"DB_HELPER_HELD_LEASE_NOT_REJECTED {held.stderr}")
        check(not held_marker.exists() and
              len(support.wrapper_records(held_marker, "db_held")) == 0,
              "DB_HELPER_HELD_ENGINE_LAUNCHED")
        check(Path(sock).exists(), "STALE_SOCKET_REMOVED_WHILE_LEASE_HELD")
    finally:
        fcntl.flock(lease_fd, fcntl.LOCK_UN)
        os.close(lease_fd)
    record_case("db_helper_held_lease_no_engine")

    blocker = build_proc_net_blocker(helper_root)
    blocked_env = os.environ.copy()
    blocked_env["LD_PRELOAD"] = str(blocker)
    blocked_marker = helper_root / "engine-blocked-marker"
    blocked_marker.unlink(missing_ok=True)
    blocked_env["LOA_TEST_ENGINE_MARKER"] = str(blocked_marker)
    blocked_env["LOA_TEST_ENGINE_PHASE"] = "db_blocked"
    blocked = run_capture(realm_port_args(binary, helper_root, client, 8085,
                                          8085, engine=engine_wrapper),
                          timeout=90, env=blocked_env)
    leftovers = support.wait_no_fixture_processes(
        helper_root, timeout=10, settle=0.3)
    check(not leftovers,
          f"DB_HELPER_BLOCKED_LEFTOVER "
          f"{support.describe_fixture_processes(leftovers)}")
    check(blocked.returncode == 0 and
          "COMPANION_DB_REALM_PORT_OK port=8085 previous=8085" in blocked.stdout,
          f"DB_HELPER_BLOCKED_PROC_SOCKET_CLEANUP_FAILED {blocked.returncode} "
          f"{blocked.stderr}")
    check("engine" in blocked_marker.read_text(
              encoding="utf-8").splitlines() and
          len(support.wrapper_records(blocked_marker, "db_blocked")) == 1,
          "DB_HELPER_BLOCKED_ENGINE_MARKER_MISSING")
    check(not Path(sock).exists(), "DB_HELPER_BLOCKED_STALE_SOCKET_LEFT")

    lease.unlink(missing_ok=True)
    stale = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        stale.bind(sock)
    finally:
        stale.close()
    check(Path(sock).exists(), "LEGACY_STALE_SOCKET_FIXTURE_MISSING")
    legacy_marker = helper_root / "engine-legacy-marker"
    legacy_marker.unlink(missing_ok=True)
    legacy_env = blocked_env.copy()
    legacy_env["LOA_TEST_ENGINE_MARKER"] = str(legacy_marker)
    legacy_env["LOA_TEST_ENGINE_PHASE"] = "db_legacy"
    legacy = run_capture(realm_port_args(binary, helper_root, client, 8085,
                                         8085, engine=engine_wrapper), timeout=90,
                         env=legacy_env)
    leftovers = support.wait_no_fixture_processes(
        helper_root, timeout=10, settle=0.3)
    check(not leftovers,
          f"DB_HELPER_LEGACY_LEFTOVER "
          f"{support.describe_fixture_processes(leftovers)}")
    check(legacy.returncode == 0 and
          "COMPANION_DB_REALM_PORT_OK port=8085 previous=8085" in legacy.stdout,
          f"DB_HELPER_LEGACY_BLOCKED_FAILED {legacy.returncode} "
          f"{legacy.stderr}")
    check("engine" in legacy_marker.read_text(
              encoding="utf-8").splitlines() and
          len(support.wrapper_records(legacy_marker, "db_legacy")) == 1,
          "DB_HELPER_LEGACY_ENGINE_MARKER_MISSING")
    check(not Path(sock).exists(), "DB_HELPER_LEGACY_STALE_SOCKET_LEFT")
    check(lease.is_file(), "DB_HELPER_LEGACY_LEASE_NOT_REPLACED")
    record_case("db_helper_blocked_and_legacy_engine_controls")

    lease.unlink(missing_ok=True)
    live = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        live.bind(sock)
        live.listen(1)
        live_marker = helper_root / "engine-blocked-live-marker"
        live_marker.unlink(missing_ok=True)
        live_env = blocked_env.copy()
        live_env["LOA_TEST_ENGINE_MARKER"] = str(live_marker)
        live_env["LOA_TEST_ENGINE_PHASE"] = "db_live_refused"
        live_result = run_capture(
            realm_port_args(binary, helper_root, client, 8085, 8085,
                            engine=engine_wrapper), timeout=30, env=live_env)
        leftovers = support.wait_no_fixture_processes(
            helper_root, timeout=10, settle=0.3)
        check(not leftovers,
              f"DB_HELPER_LIVE_LEFTOVER "
              f"{support.describe_fixture_processes(leftovers)}")
        check(live_result.returncode != 0 and
              "DB_ALREADY_RUNNING" in live_result.stderr,
              f"DB_HELPER_BLOCKED_LIVE_NOT_REJECTED {live_result.stderr}")
        check(not live_marker.exists() and
              len(support.wrapper_records(live_marker, "db_live_refused")) == 0,
              "DB_HELPER_BLOCKED_LIVE_ENGINE_LAUNCHED")
        check(Path(sock).exists(), "DB_HELPER_LIVE_SOCKET_REMOVED")
    finally:
        live.close()
        Path(sock).unlink(missing_ok=True)
    record_case("db_helper_unleased_live_no_engine")

    lease.unlink(missing_ok=True)
    stale = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        stale.bind(sock)
    finally:
        stale.close()
    ambiguous_blocker = build_proc_net_blocker(helper_root,
                                                block_proc_dir=True)
    ambiguous_env = os.environ.copy()
    ambiguous_env["LD_PRELOAD"] = str(ambiguous_blocker)
    ambiguous_marker = helper_root / "engine-ambiguous-marker"
    ambiguous_marker.unlink(missing_ok=True)
    ambiguous_env["LOA_TEST_ENGINE_MARKER"] = str(ambiguous_marker)
    ambiguous_env["LOA_TEST_ENGINE_PHASE"] = "db_ambiguous"
    ambiguous = run_capture(realm_port_args(binary, helper_root, client, 8085,
                                            8085, engine=engine_wrapper),
                            timeout=30, env=ambiguous_env)
    leftovers = support.wait_no_fixture_processes(
        helper_root, timeout=10, settle=0.3)
    check(not leftovers,
          f"DB_HELPER_AMBIGUOUS_LEFTOVER "
          f"{support.describe_fixture_processes(leftovers)}")
    check(ambiguous.returncode != 0 and
          "SOCKET_STATE_AMBIGUOUS" in ambiguous.stderr and
          "stage=proc_open" in ambiguous.stderr and
          "errno=EACCES" in ambiguous.stderr,
          f"DB_HELPER_AMBIGUOUS_NOT_REJECTED {ambiguous.stderr}")
    check(not ambiguous_marker.exists() and
          len(support.wrapper_records(ambiguous_marker, "db_ambiguous")) == 0,
          "DB_HELPER_AMBIGUOUS_ENGINE_LAUNCHED")
    check(Path(sock).exists(), "DB_HELPER_AMBIGUOUS_SOCKET_REMOVED")
    Path(sock).unlink(missing_ok=True)
    record_case("db_helper_ambiguous_no_engine")
    verify_lease_live_socket_interleaving(binary, helper_root, engine, client)


def expected_srp6(account, password, salt_db_hex):
    salt_wire = bytes.fromhex(salt_db_hex)[::-1]
    inner = hashlib.sha1(
        account.upper().encode("ascii") + b":" +
        password.upper().encode("ascii")).digest()
    x = int.from_bytes(hashlib.sha1(salt_wire + inner).digest(), "little")
    n_value = int(
        "894B645E89E1535BBDAD5B8B290650530801B18EBFBF5E8FAB3C82872A3E9BB7", 16)
    return pow(7, x, n_value).to_bytes(32, "big").hex()


def verify_account_creation(binary, root, client, root_cnf):
    check((root / "config/db-credentials").stat().st_mode & 0o777 == 0o600,
          "ACCOUNT_CREDENTIALS_MODE")
    schema = run_capture([
        str(client), f"--defaults-file={root_cnf}", "--database=auth", "-N", "-B",
    ], timeout=60, input_text=(REPO / "sql/base/auth.sql").read_text(encoding="utf-8"))
    check(schema.returncode == 0, f"ACCOUNT_SCHEMA_LOAD_FAILED {schema.stderr[-400:]}")
    legacy = run_capture(legacy_admin_args(binary, root, client), timeout=25)
    check(legacy.returncode != 0 and "INVALID_ARGUMENT" in legacy.stderr,
          f"LEGACY_ADMIN_COMMAND_ACCEPTED {legacy.returncode} {legacy.stderr}")
    live_temp = root / "run/.client-cnf.2147483647.1"
    live_temp.write_text("live", encoding="utf-8")
    initial_count = run_capture(account_count_args(binary, root, client),
                                timeout=25)
    check(live_temp.is_file(), "ACCOUNT_COUNT_DELETED_LIVE_TEMP")
    live_temp.unlink()
    check(initial_count.returncode == 0 and
          "COMPANION_DB_ACCOUNT_COUNT count=" in initial_count.stdout,
          f"ACCOUNT_COUNT_FAILED {initial_count.returncode} "
          f"{initial_count.stderr}")
    initial_value = initial_count.stdout.strip().rsplit("count=", 1)[1]
    initial_db = query(client, root_cnf,
                       "SELECT COUNT(*) FROM auth.account;\n")
    check(initial_db.returncode == 0 and
          initial_value == initial_db.stdout.strip() and
          initial_value.isdigit(),
          f"ACCOUNT_COUNT_MISMATCH {initial_value} "
          f"{initial_db.stdout!r}")
    bots = query(client, root_cnf, "INSERT INTO auth.account (username) VALUES "
                 "('RNDBOT0'), ('RNDBOT17');\n")
    with_bots = run_capture(account_count_args(binary, root, client), timeout=25)
    check(bots.returncode == 0 and with_bots.stdout == initial_count.stdout,
          f"ACCOUNT_COUNT_INCLUDES_BOTS {with_bots.stdout!r} {bots.stderr}")
    query(client, root_cnf,
          "DELETE FROM auth.account WHERE username LIKE 'RNDBOT%';\n")
    count_with_user = run_capture(
        account_count_args(binary, root, client) +
        ["--username", "PLAYER_ONE"], timeout=25)
    check(count_with_user.returncode != 0 and
          "INVALID_ARGUMENT" in count_with_user.stderr,
          f"ACCOUNT_COUNT_ACCEPTED_USERNAME {count_with_user.stderr}")
    password = "S3cretPass!9"
    created = run_capture(
        account_args(binary, root, client, "Player_One"),
        timeout=25, input_text=password + "\n")
    check(created.returncode == 0 and
          "COMPANION_DB_ACCOUNT_OK username=PLAYER_ONE id=" in created.stdout,
          f"ACCOUNT_CREATE_FAILED {created.returncode} {created.stderr}")
    check(password not in created.stdout and password not in created.stderr,
          "ACCOUNT_PASSWORD_ECHOED")
    account_id = created.stdout.strip().rsplit("id=", 1)[1]
    check(account_id.isdigit() and int(account_id) > 0, "ACCOUNT_ID_INVALID")
    after_count = run_capture(account_count_args(binary, root, client),
                              timeout=25)
    check(after_count.returncode == 0 and
          "COMPANION_DB_ACCOUNT_COUNT count=" +
          str(int(initial_value) + 1) == after_count.stdout.strip(),
          f"ACCOUNT_COUNT_NOT_UPDATED {initial_value} "
          f"{after_count.stdout!r} {after_count.stderr}")

    row = query(
        client, root_cnf,
        "SELECT username, sha_pass_hash, v, s, expansion, locked, "
        "failed_logins, online FROM auth.account WHERE id=" + account_id + ";\n")
    check(row.returncode == 0, f"ACCOUNT_ROW_QUERY_FAILED {row.stderr}")
    fields = row.stdout.rstrip("\n").split("\t")
    check(len(fields) == 8 and fields[0] == "PLAYER_ONE",
          f"ACCOUNT_ROW_INVALID {fields}")
    _, sha_pass_hash, v_db, s_db, expansion, locked, failed, online = fields
    check(sha_pass_hash == "" and expansion == "4" and locked == "0" and
          failed == "0" and online == "0", f"ACCOUNT_ROW_DEFAULTS {fields[1:]}")
    check(len(v_db) == 64 and len(s_db) == 64 and
          all(c in "0123456789abcdef" for c in v_db + s_db),
          "ACCOUNT_VS_FORMAT")
    salt_wire = bytes.fromhex(s_db)[::-1]
    inner = hashlib.sha1(
        b"PLAYER_ONE:" + password.upper().encode("ascii")).digest()
    x = int.from_bytes(hashlib.sha1(salt_wire + inner).digest(), "little")
    n_value = int(
        "894B645E89E1535BBDAD5B8B290650530801B18EBFBF5E8FAB3C82872A3E9BB7", 16)
    expected = pow(7, x, n_value).to_bytes(32, "big").hex()
    check(v_db == expected, "ACCOUNT_SRP6_VERIFIER_MISMATCH")

    duplicate = run_capture(
        account_args(binary, root, client, "player_one"),
        timeout=25, input_text=password + "\n")
    check(duplicate.returncode != 0 and
          "COMPANION_DB_ACCOUNT_FAIL code=ACCOUNT_EXISTS" in duplicate.stderr,
          f"ACCOUNT_DUPLICATE_NOT_REJECTED {duplicate.stderr}")

    short = run_capture(
        account_args(binary, root, client, "A"),
        timeout=25, input_text="x\n")
    check(short.returncode == 0 and "username=A id=" in short.stdout,
          f"ACCOUNT_SHORT_NOT_ACCEPTED {short.stderr}")
    spaced = run_capture(
        account_args(binary, root, client, "Space_User"),
        timeout=25, input_text=" a!?\n")
    check(spaced.returncode == 0 and "username=SPACE_USER id=" in spaced.stdout,
          f"ACCOUNT_SPACE_PASSWORD_NOT_ACCEPTED {spaced.stderr}")
    spaced_id = spaced.stdout.strip().rsplit("id=", 1)[1]
    spaced_salt = query(
        client, root_cnf,
        "SELECT s FROM auth.account WHERE id=" + spaced_id + ";\n").stdout.strip()
    spaced_salt_wire = bytes.fromhex(spaced_salt)[::-1]
    spaced_inner = hashlib.sha1(b"SPACE_USER: A!?").digest()
    spaced_x = int.from_bytes(
        hashlib.sha1(spaced_salt_wire + spaced_inner).digest(), "little")
    spaced_expected = pow(7, spaced_x, n_value).to_bytes(32, "big").hex()
    spaced_v = query(
        client, root_cnf,
        "SELECT v FROM auth.account WHERE id=" + spaced_id + ";\n").stdout.strip()
    check(spaced_v == spaced_expected,
          "ACCOUNT_SPACE_PASSWORD_SRP6_MISMATCH")

    test_absent = query(client, root_cnf,
                        "SELECT COUNT(*) FROM auth.account WHERE username='TEST';\n")
    check(test_absent.returncode == 0 and test_absent.stdout.strip() == "0",
          "DEFAULT_TEST_ACCOUNT_PRESENT")

    plain = run_capture(
        account_args(binary, root, client, "admin"),
        timeout=25, input_text="keep\n")
    check(plain.returncode == 0, f"PLAIN_ADMIN_CREATE_FAILED {plain.stderr}")
    plain_id = plain.stdout.strip().rsplit("id=", 1)[1]
    plain_access = query(client, root_cnf,
                         "SELECT COUNT(*) FROM auth.account_access WHERE id=" +
                         plain_id + ";\n")
    check(plain_access.returncode == 0 and plain_access.stdout.strip() == "0",
          "PLAIN_ADMIN_RECEIVED_ACCESS")
    dropped = query(client, root_cnf,
                    "DELETE FROM auth.account WHERE id=" + plain_id + ";\n")
    check(dropped.returncode == 0, f"PLAIN_ADMIN_CLEANUP_FAILED {dropped.stderr}")

    verify_gm_accounts(binary, root, client, root_cnf, password)

    for username, code in (("abcdefghijklmnopq", "INVALID_VALUE"),
                           ("bad-name", "INVALID_VALUE")):
        bad = run_capture(
            account_args(binary, root, client, username),
            timeout=25, input_text=password + "\n")
        check(bad.returncode != 0 and code in bad.stderr,
              f"ACCOUNT_BAD_USERNAME {username} {bad.stderr}")
    for bad_password in ("\n", "A" * 17 + "\n", "line1\nline2\n",
                         "caf\u00e9\n"):
        bad = run_capture(
            account_args(binary, root, client, "Other_User"),
            timeout=25, input_text=bad_password)
        check(bad.returncode != 0 and "PASSWORD_INVALID" in bad.stderr,
              f"ACCOUNT_BAD_PASSWORD {bad.stderr}")
    no_argv = run_capture(
        account_args(binary, root, client, "Other_User") +
        ["--password", password], timeout=25, input_text=password + "\n")
    check(no_argv.returncode != 0 and "INVALID_ARGUMENT" in no_argv.stderr,
          f"ACCOUNT_PASSWORD_ARGV_ACCEPTED {no_argv.stderr}")
    count = query(client, root_cnf,
                  "SELECT COUNT(*) FROM auth.account WHERE username='OTHER_USER';\n")
    check(count.returncode == 0 and count.stdout.strip() == "0",
          "ACCOUNT_FAILED_INPUT_CREATED_ROW")
    for path in list((root / "config").glob("*")) + list((root / "run").glob("*")):
        if path.is_file():
            check(password.encode() not in path.read_bytes(),
                  f"ACCOUNT_PASSWORD_STORED {path.name}")


def verify_database_access(binary, root, engine, client, app_cnf, root_cnf,
                           creds):
    """What the page Database Access tells, from a stopped, a normal and a
    wrongly opened database. The server is stopped before and after."""
    def ask(through=None):
        args = account_count_args(binary, root, client)
        done = run_capture([str(binary), "database-access", *args[2:-1],
                            through or args[-1]], timeout=25)
        told = done.stdout + done.stderr
        for secret in (*creds.values(), str(root), "*"):
            check(secret not in told, "DATABASE_ACCESS_TELLS_TOO_MUCH")
        return done

    stopped = ask()
    check(stopped.returncode != 0 and stopped.stderr ==
          "COMPANION_DB_ACCESS_FAIL code=DB_NOT_RUNNING\n",
          f"DATABASE_ACCESS_STOPPED {stopped.stderr!r}")
    private = root / "config/mariadb.cnf"
    with socket.create_server(("127.0.0.1", 0)) as free:
        port = free.getsockname()[1]
    opened = root / "run/opened.cnf"
    text = private.read_text(encoding="utf-8")
    check(text.count("skip-networking\n") == 1, "SKIP_NETWORKING_LINE")
    opened.write_text(text.replace("skip-networking\n", f"port={port}\n"),
                      encoding="utf-8")
    opened.chmod(0o600)
    sock = str(root / "run/db.sock")
    for config, facts in ((private, "networking=off port=0"),
                          (opened, f"networking=on port={port}")):
        server = start_server(engine, config, root / "log/access.log")
        try:
            wait_server(client, app_cnf, sock, server)
            told = ask()
            check(told.returncode == 0 and re.fullmatch(
                r"COMPANION_DB_ACCESS version=11\.8\.\d+-MariaDB\S* " +
                facts + r" login=mysql_native_password\n", told.stdout),
                f"DATABASE_ACCESS {facts} {told.stdout!r} {told.stderr!r}")
            # Another file than the one the database names as its own.
            other = root / "run/other.sock"
            os.link(sock, other)
            told = ask(str(other))
            other.unlink()
            check(told.returncode != 0 and not told.stdout and
                  told.stderr == "COMPANION_DB_ACCESS_FAIL "
                  "code=DB_SOCKET_UNEXPECTED\n",
                  f"DATABASE_ACCESS_SOCKET {told.stdout!r} {told.stderr!r}")
            # A login that also works without the password is not called one
            # by password.
            user = f"'{creds['DB_USER']}'@'localhost'"
            hashed = query(client, root_cnf, "SELECT JSON_VALUE(Priv, "
                           "'$.authentication_string') FROM mysql.global_priv "
                           f"WHERE User='{creds['DB_USER']}';\n")
            check(hashed.returncode == 0 and re.fullmatch(
                r"\*[0-9A-F]{40}\n", hashed.stdout), "DATABASE_ACCESS_HASH")
            word = f"mysql_native_password USING '{hashed.stdout.strip()}'"
            for way, name in (("unix_socket OR " + word, "other"),
                              (word, "mysql_native_password")):
                changed = query(client, root_cnf, f"ALTER USER {user} "
                                f"IDENTIFIED VIA {way};\n")
                check(changed.returncode == 0, "DATABASE_ACCESS_ALTER")
                told = ask()
                check(told.returncode == 0 and told.stdout.endswith(
                    f" login={name}\n"), f"DATABASE_ACCESS_LOGIN {name} "
                    f"{told.stdout!r} {told.stderr!r}")
            listening = [line.split()[1] for line in Path(
                f"/proc/{server.pid}/net/tcp").read_text().splitlines()[1:]
                if line.split()[3] == "0A" and
                line.split()[1].endswith(f":{port:04X}")]
            check(bool(listening) == (config == opened),
                  f"DATABASE_ACCESS_LISTENERS {listening}")
        finally:
            stop_server(server)
    opened.unlink()
    record_case("database_access")


def verify_gm_accounts(binary, root, client, root_cnf, password):
    """Rights only by the explicit role, only for the new id, all or nothing."""
    def sql(text):
        done = query(client, root_cnf, text)
        check(done.returncode == 0, f"GM_SQL {done.stderr}")
        return done.stdout.strip("\n")

    def create(username, *more, secret=password):
        return run_capture(account_args(binary, root, client, username) +
                           list(more), timeout=25, input_text=secret + "\n")

    def refused(done, code, label):
        check(done.returncode != 0 and not done.stdout and
              f"COMPANION_DB_ACCOUNT_FAIL code={code}" in done.stderr and
              password not in done.stderr,
              f"{label} rc={done.returncode} {done.stdout!r} {done.stderr!r}")

    def everything():
        return sql("SELECT * FROM auth.account ORDER BY id;\n"
                   "SELECT * FROM auth.account_access ORDER BY id, RealmID;\n")

    def access(account_id):
        return sql("SELECT gmlevel, RealmID FROM auth.account_access WHERE "
                   f"id={account_id};\n")

    before = everything()
    check(sql("SELECT COUNT(*) FROM auth.account_access;\n") == "0",
          "GM_START_NOT_EMPTY")
    made = create("Chosen_GM", "--role", "gm")
    check(made.returncode == 0 and re.fullmatch(
        r"COMPANION_DB_ACCOUNT_OK username=CHOSEN_GM id=[1-9]\d* role=gm\n",
        made.stdout), f"GM_CREATE {made.stdout!r} {made.stderr!r}")
    gm_id = int(made.stdout.split("id=")[1].split()[0])
    check(access(gm_id) == "3\t-1", f"GM_RIGHTS {access(gm_id)!r}")
    check(sql("SELECT COUNT(*) FROM auth.account_access;\n") == "1",
          "GM_OTHER_RIGHTS")
    check(sql("SELECT COUNT(*) FROM auth.account WHERE "
              f"id={gm_id} AND LENGTH(v)=64 AND LENGTH(s)=64;\n") == "1",
          "GM_ACCOUNT_ROW")
    lines = [line for line in everything().splitlines()
             if line and line not in before.splitlines()]
    check(len(lines) == 2, f"GM_CHANGED_OTHERS {len(lines)}")

    for name, role in (("Administrator", ()), ("GM", ()),
                       ("root", ("--role", "player"))):
        plain = create(name, *role)
        check(plain.returncode == 0 and "role=" not in plain.stdout,
              f"PLAIN_NAME {name} {plain.stderr}")
        check(access(plain.stdout.strip().rsplit("id=", 1)[1]) == "",
              f"PLAIN_NAME_RIGHTS {name}")
    for role in ("GM", "admin", "3", "4", "console", "gm "):
        refused(create("Other_Role", "--role", role), "INVALID_ARGUMENT",
                "ROLE_VALUE")

    # A second try promotes nobody, demotes nobody and changes no password.
    before = everything()
    refused(create("player_one", "--role", "gm", secret="other"),
            "ACCOUNT_EXISTS", "GM_DUPLICATE_OF_PLAYER")
    refused(create("chosen_gm", secret="other"), "ACCOUNT_EXISTS",
            "PLAYER_DUPLICATE_OF_GM")
    refused(create("chosen_gm", "--role", "gm", secret="other"),
            "ACCOUNT_EXISTS", "GM_DUPLICATE_OF_GM")
    check(everything() == before, "DUPLICATE_CHANGED_SOMETHING")

    # At the same time: one wins, with exactly the role it asked for.
    for turn in range(3):
        name = f"Race_{turn}"
        running = []
        for role in ("gm", "player", "gm", "player"):
            process = subprocess.Popen(
                account_args(binary, root, client, name) + ["--role", role],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE, text=True)
            running.append((role, process))
        for _, process in running:
            process.stdin.write(password + "\n")
            process.stdin.flush()
        won = []
        for role, process in running:
            out, err = process.communicate(timeout=60)
            if process.returncode == 0:
                won.append((role, out))
            else:
                check("code=ACCOUNT_EXISTS" in err, f"RACE_LOST {err!r}")
        check(len(won) == 1, f"RACE_WINNERS {won}")
        role, out = won[0]
        winner = out.split("id=")[1].split()[0]
        check(("role=gm" in out) == (role == "gm") and
              access(winner) == ("3\t-1" if role == "gm" else "") and
              sql("SELECT COUNT(*) FROM auth.account WHERE username="
                  f"'{name.upper()}';\n") == "1", f"RACE_ROLE {won}")

    # The rights cannot be stored: no account stays behind.
    before = everything()
    sql("CREATE TRIGGER auth.refuse_rights BEFORE INSERT ON "
        "auth.account_access FOR EACH ROW SIGNAL SQLSTATE '45000';\n")
    refused(create("No_Rights", "--role", "gm"), "ACCOUNT_GM_NOT_CREATED",
            "GM_GRANT_FAILED")
    check(everything() == before, "GM_GRANT_FAILURE_LEFT_SOMETHING")
    plain = create("Plain_Still")
    check(plain.returncode == 0, f"PLAIN_WITH_TRIGGER {plain.stderr}")
    sql("DROP TRIGGER auth.refuse_rights;\n")

    # Stored with another level than asked for: taken back as well.
    before = everything()
    sql("CREATE TRIGGER auth.other_level BEFORE INSERT ON "
        "auth.account_access FOR EACH ROW SET NEW.gmlevel=1;\n")
    refused(create("Other_Level", "--role", "gm"), "ACCOUNT_GM_NOT_CREATED",
            "GM_OTHER_LEVEL")
    sql("DROP TRIGGER auth.other_level;\n")
    check(everything() == before, "GM_OTHER_LEVEL_LEFT_SOMETHING")

    # Storage that cannot take rights back, or a server without the role.
    for change, undo in (
            ("ALTER TABLE auth.account_access ENGINE=Aria;",
             "ALTER TABLE auth.account_access ENGINE=InnoDB;"),
            ("UPDATE auth.rbac_default_permissions SET secId=9 WHERE secId=3;",
             "UPDATE auth.rbac_default_permissions SET secId=3 WHERE "
             "secId=9;")):
        sql(change + "\n")
        refused(create("No_Storage", "--role", "gm"), "ACCOUNT_GM_UNSUPPORTED",
                "GM_STORAGE")
        sql(undo + "\n")
        check(everything() == before, "GM_STORAGE_LEFT_SOMETHING")

    # Rights left behind by a deleted account do not reach the next one.
    for role in ((), ("--role", "gm")):
        following = int(sql("SELECT MAX(id) FROM auth.account;\n")) + 1
        sql("INSERT INTO auth.account_access (id, gmlevel, RealmID) VALUES " +
            ", ".join(f"({following + ahead}, 3, 1)" for ahead in
                      range(100)) + ";\n")
        before = everything()
        refused(create("Left_Over", *role), "ACCOUNT_GM_NOT_CREATED" if role
                else "ACCOUNT_INSERT_FAILED", "LEFT_OVER_RIGHTS")
        check(everything() == before, "LEFT_OVER_CHANGED_SOMETHING")
        sql(f"DELETE FROM auth.account_access WHERE id>={following};\n")
        # The same for single permissions, which the server adds to a role.
        sql("INSERT INTO auth.rbac_account_permissions (accountId, "
            "permissionId, granted, realmId) VALUES " +
            ", ".join(f"({following + ahead}, 287, 1, -1)" for ahead in
                      range(100)) + ";\n")
        refused(create("Left_Over", *role), "ACCOUNT_GM_NOT_CREATED" if role
                else "ACCOUNT_INSERT_FAILED", "LEFT_OVER_PERMISSION")
        sql("DELETE FROM auth.rbac_account_permissions WHERE "
            f"accountId>={following};\n")
        check(sql("SELECT COUNT(*) FROM auth.account WHERE "
                  "username='LEFT_OVER';\n") == "0", "LEFT_OVER_ACCOUNT")
    again = create("Left_Over", "--role", "gm")
    check(again.returncode == 0, f"AFTER_LEFT_OVER {again.stderr}")
    check(access(gm_id) == "3\t-1", "GM_RIGHTS_LOST")
    record_case("gm_accounts")


def verify_valid_init(binary, root, runtime, engine, client):
    helper_root = root / "valid"
    helper_root.mkdir()
    for name in ("run", "tmp", "log", "config"):
        (helper_root / name).mkdir()
    (helper_root / "run").chmod(0o700)
    (helper_root / "tmp").chmod(0o700)
    (helper_root / "log").chmod(0o700)
    (helper_root / "config").chmod(0o700)
    (helper_root / "dbdata").mkdir()
    (helper_root / "dbdata").chmod(0o700)
    stale = helper_root / "dbdata.tmp.999999"
    stale.mkdir()
    (stale / "stale-file").write_text("stale", encoding="utf-8")
    stale_run_file = helper_root / "run/mariadb-init.999999.cnf"
    stale_run_file.write_text("stale", encoding="utf-8")

    proc = run_capture(init_args(binary, runtime, helper_root, engine=engine,
                                client=client), timeout=150)
    check(proc.returncode == 0,
          f"VALID_INIT_FAILED rc={proc.returncode} stdout={proc.stdout[-400:]} "
          f"stderr={proc.stderr[-600:]}")
    check("COMPANION_DB_INIT_OK" in proc.stdout, "VALID_INIT_MARKER_MISSING")
    check(not stale.exists(), "STALE_TEMP_NOT_REMOVED")
    check(not stale_run_file.exists(), "STALE_RUN_TEMP_NOT_REMOVED")
    check(no_temp_dirs(helper_root, "dbdata"), "TEMP_DATA_LEFT_AFTER_SUCCESS")

    data_dir = helper_root / "dbdata"
    config_dir = helper_root / "config"
    marker = data_dir / ".loa-init-complete"
    check(marker.is_file() and not marker.is_symlink(), "INIT_MARKER_MISSING")
    marker_text = marker.read_text(encoding="utf-8")
    check("format=loa-db-init/v1" in marker_text and
          "engine_version=11.8.10-MariaDB" in marker_text,
          f"BAD_INIT_MARKER {marker_text!r}")
    check((data_dir / "mariadb_upgrade_info").read_text(encoding="utf-8") ==
          "11.8.10-MariaDB", "UPGRADE_INFO_BAD")
    check(stat.S_IMODE(data_dir.stat().st_mode) == 0o700, "DATA_DIR_MODE")

    creds_path = config_dir / "db-credentials"
    check(creds_path.is_file() and not creds_path.is_symlink(), "CREDENTIALS_MISSING")
    check(stat.S_IMODE(creds_path.stat().st_mode) == 0o600, "CREDENTIALS_MODE")
    creds = parse_credentials(creds_path)
    for key in ("DB_USER", "DB_PASSWORD", "DB_ROOT_PASSWORD"):
        check(key in creds and creds[key], f"CREDENTIALS_MISSING_KEY {key}")
    check(creds["DB_PASSWORD"] != creds["DB_ROOT_PASSWORD"], "SAME_DB_PASSWORDS")
    for secret in (creds["DB_PASSWORD"], creds["DB_ROOT_PASSWORD"]):
        check(secret not in proc.stdout and secret not in proc.stderr,
              "SECRET_LEAKED_TO_OUTPUT")
        log_text = (helper_root / "log/mariadb-init.log").read_text(
            encoding="utf-8", errors="replace")
        check(secret not in log_text, "SECRET_LEAKED_TO_LOG")

    for name in ("mariadb.cnf", "authserver.conf", "worldserver.conf",
                 "playerbots.conf"):
        path = config_dir / name
        check(path.is_file() and not path.is_symlink(), f"CONFIG_MISSING {name}")
        check(stat.S_IMODE(path.stat().st_mode) == 0o600, f"CONFIG_MODE {name}")
        text = path.read_text(encoding="utf-8")
        check("{{" not in text and "}}" not in text, f"UNRESOLVED_PLACEHOLDER {name}")
    mysql_cnf = (config_dir / "mariadb.cnf").read_text(encoding="utf-8")
    for needle in ("skip-networking", "bind-address=127.0.0.1",
                   "max-connections=32", f"socket={helper_root}/run/db.sock",
                   f"datadir={data_dir}", "performance-schema=OFF"):
        check(needle in mysql_cnf, f"MYSQL_CNF_MISSING {needle!r}")
    auth_cnf = (config_dir / "authserver.conf").read_text(encoding="utf-8")
    world_cnf = (config_dir / "worldserver.conf").read_text(encoding="utf-8")
    playerbots_cnf = (config_dir / "playerbots.conf").read_text(encoding="utf-8")
    for needle in ("AiPlayerbot.Enabled = 0",
                   "AiPlayerbot.RandomBotAutologin = 0",
                   "AiPlayerbot.MinRandomBots = 0",
                   "AiPlayerbot.MaxRandomBots = 0",
                   "AiPlayerbot.RandomBotGuildCount = 0",
                   "AiPlayerbot.RandomBotAccountCount = 0",
                   "AiPlayerbot.RandomBotLoginAtStartup = 0"):
        check(needle in playerbots_cnf, f"PLAYERBOTS_CONF_MISSING {needle!r}")
    check('BindIP = "127.0.0.1"' in auth_cnf, "AUTH_NOT_LOOPBACK")
    check('BindIP = "127.0.0.1"' in world_cnf, "WORLD_NOT_LOOPBACK")
    check("Ra.Enable = 0" in world_cnf, "WORLD_RA_ENABLED")
    check("SOAP.Enabled = 0" in world_cnf, "WORLD_SOAP_ENABLED")
    check('SOAP.IP = "127.0.0.1"' in world_cnf and
          'Ra.IP = "127.0.0.1"' in world_cnf, "WORLD_REMOTE_IP_NOT_LOOPBACK")
    check(f'LoginDatabaseInfo = ".;{helper_root}/run/db.sock;'
          f'{creds["DB_USER"]};{creds["DB_PASSWORD"]};auth"' in auth_cnf,
          "AUTH_DB_CONNECTION")
    for schema in ("auth", "world", "characters", "playerbots"):
        check(f'.;{helper_root}/run/db.sock;{creds["DB_USER"]};'
              f'{creds["DB_PASSWORD"]};{schema}"' in world_cnf,
              f"WORLD_DB_CONNECTION_{schema}")
    check(not list((helper_root / "run").glob("mariadb-init.*.cnf")),
          "TEMP_CNF_LEFT")
    record_case("valid_init")

    sock = str(helper_root / "run/db.sock")
    root_cnf = helper_root / "run/root.cnf"
    app_cnf = helper_root / "run/app.cnf"
    write_client_cnf(root_cnf, sock, "root", creds["DB_ROOT_PASSWORD"])
    write_client_cnf(app_cnf, sock, creds["DB_USER"], creds["DB_PASSWORD"])

    server = start_server(engine, config_dir / "mariadb.cnf",
                          helper_root / "log/restart.log")
    try:
        wait_server(client, app_cnf, sock, server)
        seeded = query(client, root_cnf,
                       "SELECT COUNT(*) FROM auth.account;\n")
        check(seeded.returncode == 0 and seeded.stdout.strip() == "0",
              f"FRESH_ACCOUNT_SET_NOT_EMPTY {seeded.stdout!r}")
        access_total = query(client, root_cnf,
                             "SELECT COUNT(*) FROM auth.account_access;\n")
        check(access_total.returncode == 0 and
              access_total.stdout.strip() == "0",
              f"FRESH_ACCESS_SET_NOT_EMPTY {access_total.stdout!r}")
        no_pass = run_capture([
            str(client), "--no-defaults", "--protocol=socket", f"--socket={sock}",
            "-u", "root", "-N", "-B", "-e", "SELECT 1",
        ], timeout=15)
        check(no_pass.returncode != 0, "ROOT_PASSWORDLESS_ALLOWED_AFTER_RESTART")
        realm = query(client, app_cnf,
                      "SELECT port, address, localAddress FROM auth.realmlist WHERE id=1;\n")
        check(realm.returncode == 0 and
              realm.stdout.strip() == "8085\t127.0.0.1\t127.0.0.1",
              f"FRESH_REALMLIST_NOT_LOOPBACK {realm.stdout!r} {realm.stderr!r}")
        meta = query(client, app_cnf,
                     "SELECT @@skip_networking, @@port, @@bind_address;\n")
        check(meta.returncode == 0, f"RESTART_META_QUERY_FAILED {meta.stderr}")
        fields = meta.stdout.strip().split("\t")
        check(fields == ["1", "0", "127.0.0.1"], f"RESTART_NETWORK_POLICY {fields}")
        remote = query(client, root_cnf,
                       "SELECT User, Host FROM mysql.global_priv "
                       "WHERE Host <> 'localhost';\n")
        check(remote.returncode == 0 and not remote.stdout.strip(),
              f"REMOTE_ACCOUNT_REMAINS_AFTER_RESTART {remote.stdout!r}")
        created = query(client, app_cnf,
                        "CREATE TABLE auth.companion_restart_probe "
                        "(id INT PRIMARY KEY, note VARCHAR(32));\n"
                        "INSERT INTO auth.companion_restart_probe VALUES (1,'persisted');\n")
        check(created.returncode == 0, f"RESTART_WRITE_FAILED {created.stderr}")
    finally:
        stop_server(server)

    verify_database_access(binary, helper_root, engine, client, app_cnf,
                           root_cnf, creds)

    server = start_server(engine, config_dir / "mariadb.cnf",
                          helper_root / "log/restart2.log")
    try:
        wait_server(client, app_cnf, sock, server)
        persisted = query(client, app_cnf,
                          "SELECT note FROM auth.companion_restart_probe WHERE id=1;\n")
        check(persisted.returncode == 0 and persisted.stdout.strip() == "persisted",
              f"RESTART_PERSISTENCE_FAILED {persisted.stdout!r} {persisted.stderr!r}")
        record_case("restart_persistence")
        verify_account_creation(binary, helper_root, client, root_cnf)
        record_case("no_default_accounts")
        denied_db = query(client, app_cnf,
                          "CREATE DATABASE companion_forbidden_restart;\n")
        check(denied_db.returncode != 0, "APP_USER_OVERPRIVILEGED_AFTER_RESTART")
        record_case("least_privilege")
        dropped = query(client, app_cnf,
                        "DROP TABLE auth.companion_restart_probe;\n")
        check(dropped.returncode == 0, f"RESTART_CLEANUP_FAILED {dropped.stderr}")
    finally:
        stop_server(server)

    stopped_count = run_capture(
        account_count_args(binary, helper_root, client), timeout=25)
    check(stopped_count.returncode != 0 and
          "DB_NOT_RUNNING" in stopped_count.stderr,
          f"ACCOUNT_COUNT_WHILE_STOPPED {stopped_count.returncode} "
          f"{stopped_count.stderr}")
    stopped = run_capture(
        account_args(binary, helper_root, client, "Stopped_User"),
        timeout=25, input_text="S3cretPass!9\n")
    check(stopped.returncode != 0 and "DB_NOT_RUNNING" in stopped.stderr,
          f"ACCOUNT_STOPPED_DB_NOT_REJECTED {stopped.stderr}")
    check(not list((helper_root / "run").glob(".client-*")),
          "ACCOUNT_TEMP_CLIENT_FILE_LEFT")
    verify_realm_port_update(binary, helper_root, engine, client)

    marker_hash = hashlib.sha256(marker.read_bytes()).hexdigest()
    rerun = run_capture(init_args(binary, runtime, helper_root, engine=engine,
                                  client=client), timeout=60)
    check(rerun.returncode != 0 and "DB_ALREADY_INITIALIZED" in rerun.stderr,
          f"IDEMPOTENT_RERUN_NOT_REJECTED rc={rerun.returncode} {rerun.stderr}")
    check(hashlib.sha256(marker.read_bytes()).hexdigest() == marker_hash,
          "RERUN_CHANGED_DATA")
    check(parse_credentials(creds_path) == creds, "RERUN_CHANGED_CREDENTIALS")
    check(no_temp_dirs(helper_root, "dbdata"), "TEMP_DATA_LEFT_AFTER_RERUN")
    record_case("idempotency")

    incomplete_root = root / "incomplete"
    incomplete_root.mkdir()
    (incomplete_root / "dbdata").mkdir()
    (incomplete_root / "dbdata/junk").write_text("x", encoding="utf-8")
    inc_run = run_capture(init_args(binary, runtime, incomplete_root,
                                    engine=engine, client=client), timeout=60)
    check(inc_run.returncode != 0 and "DB_INIT_INCOMPLETE" in inc_run.stderr,
          f"INCOMPLETE_INIT_NOT_REJECTED {inc_run.stderr}")
    check(not (incomplete_root / "config/db-credentials").exists(),
          "INCOMPLETE_WROTE_CREDENTIALS")
    record_case("incomplete")

    link_root = root / "linkdata"
    link_root.mkdir()
    target = link_root / "target"
    target.mkdir()
    (link_root / "dbdata").symlink_to(target)
    link_run = run_capture(init_args(binary, runtime, link_root,
                                     engine=engine, client=client), timeout=60)
    check(link_run.returncode != 0 and "DB_UNSAFE_DATA_DIR" in link_run.stderr,
          f"SYMLINK_DATA_NOT_REJECTED {link_run.stderr}")
    record_case("symlink_data")

    lock_root = root / "locked"
    lock_root.mkdir()
    (lock_root / "run").mkdir()
    (lock_root / "run").chmod(0o700)
    lock_path = lock_root / "run/.db-init.lock"
    with lock_path.open("a+b") as lock_file:
        fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = run_capture(init_args(binary, runtime, lock_root,
                                       engine=engine, client=client), timeout=60)
    check(locked.returncode != 0 and "DB_INIT_LOCKED" in locked.stderr,
          f"LOCK_CONTENTION_NOT_REJECTED {locked.stderr}")
    check(not (lock_root / "dbdata").exists(), "LOCK_FAILURE_PUBLISHED_DATA")
    record_case("lock_contention")

    bots_root = root / "bots"
    bots_root.mkdir()
    bots = run_capture(init_args(binary, runtime, bots_root, engine=engine,
                                 client=client) + ["--playerbots-bots", "2"],
                       timeout=150)
    check(bots.returncode == 0, f"PLAYERBOTS_INIT_FAILED {bots.stderr}")
    bots_cnf = (bots_root / "config/playerbots.conf").read_text(encoding="utf-8")
    for needle in ("AiPlayerbot.Enabled = 1",
                   "AiPlayerbot.RandomBotAutologin = 1",
                   "AiPlayerbot.MinRandomBots = 2",
                   "AiPlayerbot.MaxRandomBots = 2",
                   "AiPlayerbot.RandomBotAccountCount = 1",
                   "AiPlayerbot.AddClassAccountPoolSize = 0",
                   "AiPlayerbot.RandomBotGuildCount = 0",
                   "AiPlayerbot.RandomBotLoginAtStartup = 1"):
        check(needle in bots_cnf, f"PLAYERBOTS_BOTS_CONF_MISSING {needle!r}")
    record_case("playerbots_config")


def verify_failure_paths(binary, root, linux_build, engine, client):
    root.mkdir(parents=True)
    broken_runtime = make_runtime_fixture(root / "broken-runtime.tmp", linux_build,
                                          broken_bootstrap=True)
    broken_root = root / "broken"
    broken_root.mkdir()
    broken = run_capture(init_args(binary, broken_runtime, broken_root,
                                   engine=engine, client=client), timeout=90)
    check(broken.returncode != 0 and "BOOTSTRAP_FAILED" in broken.stderr,
          f"BROKEN_BOOTSTRAP_NOT_REJECTED rc={broken.returncode} {broken.stderr}")
    check(not (broken_root / "dbdata").exists(), "BROKEN_BOOTSTRAP_PUBLISHED_DATA")
    check(no_temp_dirs(broken_root, "dbdata"), "BROKEN_BOOTSTRAP_TEMP_LEFT")
    check((broken_root / "log/mariadb-init.log").is_file(),
          "BROKEN_BOOTSTRAP_LOG_MISSING")
    record_case("broken_bootstrap")

    good_runtime = make_runtime_fixture(root / "symlink-runtime.tmp", linux_build)
    template = good_runtime / "templates/mariadb.cnf.in"
    target = root / "outside-template"
    target.write_text("bad", encoding="utf-8")
    template.unlink()
    template.symlink_to(target)
    symlink_root = root / "symlink-template"
    symlink_root.mkdir()
    result = run_capture(init_args(binary, good_runtime, symlink_root,
                                   engine=engine, client=client), timeout=60)
    check(result.returncode != 0 and "UNSAFE_PATH" in result.stderr,
          f"SYMLINK_TEMPLATE_NOT_REJECTED {result.stderr}")
    check(not (symlink_root / "dbdata").exists(), "SYMLINK_TEMPLATE_PUBLISHED_DATA")
    record_case("symlink_template")

    missing_auth_runtime = make_runtime_fixture(root / "missing-auth-runtime.tmp",
                                                linux_build, missing_auth=True)
    missing_auth_root = root / "missing-auth"
    missing_auth_root.mkdir()
    result = run_capture(init_args(binary, missing_auth_runtime, missing_auth_root,
                                   engine=engine, client=client), timeout=120)
    check(result.returncode != 0 and "AUTH_SCHEMA_IMPORT_FAILED" in result.stderr,
          f"MISSING_AUTH_SCHEMA_NOT_REJECTED {result.stderr}")
    check(not (missing_auth_root / "dbdata/.loa-init-complete").exists(),
          "MISSING_AUTH_SCHEMA_PUBLISHED_MARKER")
    check(not (missing_auth_root / "dbdata").exists(),
          "MISSING_AUTH_SCHEMA_PUBLISHED_DATA")
    check(no_temp_dirs(missing_auth_root, "dbdata"),
          "MISSING_AUTH_SCHEMA_TEMP_LEFT")
    record_case("missing_auth_schema")

    corrupt_auth_runtime = make_runtime_fixture(root / "corrupt-auth-runtime.tmp",
                                                linux_build, corrupt_auth=True)
    corrupt_auth_root = root / "corrupt-auth"
    corrupt_auth_root.mkdir()
    result = run_capture(init_args(binary, corrupt_auth_runtime, corrupt_auth_root,
                                   engine=engine, client=client), timeout=120)
    check(result.returncode != 0 and "AUTH_SCHEMA_IMPORT_FAILED" in result.stderr,
          f"CORRUPT_AUTH_SCHEMA_NOT_REJECTED {result.stderr}")
    check(not (corrupt_auth_root / "dbdata/.loa-init-complete").exists(),
          "CORRUPT_AUTH_SCHEMA_PUBLISHED_MARKER")
    check(not (corrupt_auth_root / "dbdata").exists(),
          "CORRUPT_AUTH_SCHEMA_PUBLISHED_DATA")
    check(no_temp_dirs(corrupt_auth_root, "dbdata"),
          "CORRUPT_AUTH_SCHEMA_TEMP_LEFT")
    record_case("corrupt_auth_schema")


def main():
    parser = argparse.ArgumentParser(description="Verify native companion DB init helper")
    parser.add_argument("--linux-build", default=str(DEFAULT_LINUX_BUILD))
    parser.add_argument("--engine", default=str(DEFAULT_ENGINE))
    parser.add_argument("--client", default=str(DEFAULT_CLIENT))
    parser.add_argument("--report", default="")
    args = parser.parse_args()

    temp_root = Path(tempfile.mkdtemp(prefix="cdbi-", dir="/tmp"))
    try:
        os.chmod(temp_root, 0o700)
        linux_build = Path(args.linux_build)
        engine = Path(args.engine)
        client = Path(args.client)
        check(SOURCE.is_file(), f"MISSING_SOURCE {SOURCE}")
        check(linux_build.is_dir(), f"MISSING_LINUX_BUILD {linux_build}")
        check(engine.is_file() and os.access(engine, os.X_OK),
              f"MISSING_LINUX_ENGINE {engine}")
        if not client.is_file():
            found = shutil.which("mariadb") or shutil.which("mysql")
            check(found is not None, f"MISSING_SQL_CLIENT {client}")
            client = Path(found)
        check(client.is_file() and os.access(client, os.X_OK),
              f"SQL_CLIENT_NOT_EXECUTABLE {client}")

        binary = temp_root / "companion_db"
        compile_host(binary)
        runtime = make_runtime_fixture(temp_root / "runtime.tmp", linux_build)
        verify_valid_init(binary, temp_root, runtime, engine, client)
        verify_failure_paths(binary, temp_root / "failures", linux_build, engine, client)
        support = load_lease_hook_support()
        leftovers = support.fixture_processes(temp_root)
        check(not leftovers,
              f"DB_FINAL_LEFTOVER_PROCESS "
              f"{support.describe_fixture_processes(leftovers)}")
        revision = support.source_revision(REPO)
        binary_sha256 = support.sha256_file(binary)
        emit(f"source_revision={revision}")
        emit(f"binary_sha256={binary_sha256}")
        emit(f"cases_executed={len(EXECUTED_CASES)} "
             f"expected={len(EXPECTED_CASES)}")
        check(len(EXECUTED_CASES) == len(EXPECTED_CASES) and
              tuple(EXECUTED_CASES) == EXPECTED_CASES,
              f"DB_CASE_COUNT_MISMATCH executed={EXECUTED_CASES!r} "
              f"expected={EXPECTED_CASES!r}")
        emit("cases=" + ",".join(EXECUTED_CASES) +
             " cleanup host_only=yes")
        emit("COMPANION_DB_INIT_CHECK_PASS")
        if args.report:
            Path(args.report).write_text(
                "\n".join(REPORT_LINES) + "\n", encoding="utf-8")
        return 0
    except CheckFailure as exc:
        emit(f"COMPANION_DB_INIT_CHECK_FAIL: {exc}")
        if args.report:
            Path(args.report).write_text(
                "\n".join(REPORT_LINES) + "\n", encoding="utf-8")
        return 1
    finally:
        try:
            cleanup_support = load_lease_hook_support()
            cleanup_support.kill_fixture_processes(temp_root, timeout=5)
        except Exception:
            pass
        shutil.rmtree(temp_root, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
