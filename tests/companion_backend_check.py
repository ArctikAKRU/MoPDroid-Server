#!/usr/bin/env python3
"""Host-side checks for the native companion backend-helper adapter.

The adapter is compiled for Linux and bridges the fixed control-helper protocol
to companion_runtime, companion_db-initialized MariaDB 11.8.10, synthetic
auth/world services, and the native readiness checks. This is host-side
functional evidence only, not Android device execution.
"""
import argparse
import fcntl
import json
import os
import re
import shutil
import signal
import socket
import stat
import struct
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

TESTS_DIR = Path(__file__).resolve().parent
REPO = TESTS_DIR.parent
sys.path.insert(0, str(TESTS_DIR))
sys.path.insert(0, str(REPO / "tools"))
import companion_runtime_check as rt  # noqa: E402

BACKEND_SOURCE = REPO / "contrib/android/companion/companion_backend.cpp"
RUNTIME_SOURCE = REPO / "contrib/android/companion/companion_runtime.cpp"
INIT_SOURCE = REPO / "contrib/android/companion/companion_db.cpp"
MANIFEST_TOOL = REPO / "tools/game_data_manifest.py"
TERRAIN_TOOL = REPO / "tools/terrain_coverage_check.py"
DEFAULT_LINUX_BUILD = Path("/work/build/mariadb-linux-x64")
DEFAULT_ENGINE = DEFAULT_LINUX_BUILD / "sql/mariadbd"
DEFAULT_CLIENT = Path("/opt/mariadb/bin/mariadb")


def check(condition, message):
    if not condition:
        raise rt.CheckFailure(message)


def exact_services(items):
    return (isinstance(items, list) and len(items) == 2 and
            all(isinstance(s, dict) for s in items) and
            {s.get("name") for s in items} == {"auth", "world"})


def compile_source(source, output):
    compiler = shutil.which("g++") or shutil.which("c++")
    check(compiler is not None, "NO_CXX_COMPILER")
    proc = rt.run_capture([
        compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
        "-I", str(REPO / "contrib/android/companion"),
        "-o", str(output), str(source),
    ], timeout=300)
    check(proc.returncode == 0,
          f"HOST_COMPILE_FAILED {source.name}: {proc.stderr[-800:]}")


def make_game_data(root, manifest_module):
    data = root / "game-data"
    if data.exists() or data.is_symlink():
        if data.is_symlink():
            data.unlink()
        else:
            shutil.rmtree(data)
    for name in ("dbc", "maps", "vmaps", "mmaps", "cameras"):
        (data / name).mkdir(parents=True, exist_ok=True)
    (data / "dbc/sample.dbc").write_bytes(
        struct.pack("<4sIIII", b"WDBC", 0, 1, 4, 0))
    (data / "maps/0001_01_02.map").write_bytes(
        struct.pack("<4s10I", b"MAPS", 10, 18414, 0, 0, 0, 0, 0, 0, 0, 0))
    (data / "vmaps/0001_02_01.vmtile").write_bytes(b"vmap")
    (data / "mmaps/0001_01_02.mmtile").write_bytes(b"mmap")
    (data / "cameras/0001.cam").write_bytes(b"cam")
    inventory = root / "inventory.json"
    inventory.write_text(json.dumps({
        "schema": "loa-terrain-expected/v1",
        "tiles": ["maps/0001_01_02.map"],
    }, indent=2) + "\n", encoding="utf-8")
    proc = rt.run_capture([
        sys.executable, str(TERRAIN_TOOL), "--root", str(data),
        "--inventory", str(inventory),
        "--output", str(data / "dbc/terrain-coverage.json"),
    ], timeout=60)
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


def write_backend_config(path, values):
    lines = ["format=loa-backend-config/v1"]
    for key in sorted(values):
        lines.append(f"{key}={values[key]}")
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    path.chmod(0o600)


def helper_run(binary, config_path, args, timeout=240, env=None):
    merged = os.environ.copy()
    if env:
        merged.update(env)
    merged["COMPANION_BACKEND_CONFIG"] = str(config_path)
    return rt.run_capture([str(binary), *args], timeout=timeout, env=merged)


def build_proc_net_blocker(root, block_proc_dir=False):
    compiler = shutil.which("cc") or shutil.which("gcc") or shutil.which("clang")
    check(compiler is not None, "NO_C_COMPILER")
    suffix = "proc_dir" if block_proc_dir else "net_unix"
    source = root / f"backend_block_{suffix}.c"
    output = root / f"backend_block_{suffix}.so"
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
    built = rt.run_capture(compile_args, timeout=60)
    check(built.returncode == 0,
          f"BACKEND_BLOCKER_COMPILE_FAILED {built.stderr[-400:]!r}")
    return output


def write_runtime_state(path, values):
    lines = ["format=loa-runtime-state/v1"]
    for key in sorted(values):
        lines.append(f"{key}={values[key]}")
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    path.chmod(0o600)


def dead_process_identity():
    for _ in range(5):
        proc = subprocess.Popen(["sleep", "0.15"])
        start = rt.proc_start(proc.pid)
        proc.wait(timeout=30)
        if start is not None:
            return proc.pid, start
    raise rt.CheckFailure("DEAD_PROCESS_IDENTITY_FAILED")


def current_boot_id():
    return Path("/proc/sys/kernel/random/boot_id").read_text(
        encoding="utf-8").strip()


def recovery_state(sup, children, raw_state="running", extra=None):
    values = {
        "state": raw_state,
        "boot_id": current_boot_id(),
        "supervisor_pid": str(sup[0]),
        "supervisor_start": sup[1],
        "db_state": "ready",
        "auth_state": "ready",
        "world_state": "ready",
        "db_pid": str(children["db"][0]),
        "db_start": children["db"][1],
        "auth_pid": str(children["auth"][0]),
        "auth_start": children["auth"][1],
        "world_pid": str(children["world"][0]),
        "world_start": children["world"][1],
        "restart_count": "0",
        "last_error": "",
        "state_updated_ms": str(int(time.time() * 1000)),
    }
    if extra:
        values.update(extra)
    return values


def expect_recovery_failure(backend, cfg, state_path, values, code, label):
    write_runtime_state(state_path, values)
    proc = helper_run(backend, cfg, ["start"], timeout=60)
    check(proc.returncode != 0 and f"CODE={code}" in proc.stderr,
          f"{label}_WRONG rc={proc.returncode} err={proc.stderr[-400:]!r}")
    after = rt.parse_kv(state_path)
    check(after.get("supervisor_pid") == str(values["supervisor_pid"]) and
          after.get("supervisor_start") == values["supervisor_start"],
          f"{label}_MUTATED_STATE {after}")


def start_verify_responder(path, handler, accept_timeout=5):
    result = {"request": b"", "accepted": False, "error": None}
    ready = threading.Event()

    def worker():
        server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            server.bind(str(path))
            os.chmod(path, 0o600)
            server.listen(1)
            server.settimeout(accept_timeout)
            ready.set()
            conn, _ = server.accept()
            result["accepted"] = True
            conn.settimeout(2)
            data = b""
            while b"\n" not in data and len(data) < 512:
                try:
                    chunk = conn.recv(512)
                except socket.timeout:
                    break
                if not chunk:
                    break
                data += chunk
            result["request"] = data
            reply = handler(data) if handler else b""
            if reply:
                try:
                    conn.sendall(reply)
                except OSError:
                    pass
            conn.close()
        except Exception as exc:
            result["error"] = repr(exc)
        finally:
            server.close()

    thread = threading.Thread(target=worker, daemon=True)
    thread.start()
    ready.wait(2)
    return thread, result


def make_synthetic_verify_run(root, config_values, run_dir, values):
    run_dir.mkdir()
    run_dir.chmod(0o700)
    write_runtime_state(run_dir / "runtime.state", values)
    config = root / f"{run_dir.name}.conf"
    synthetic = dict(config_values)
    synthetic["run_dir"] = run_dir
    write_backend_config(config, synthetic)
    return config


def parse_json_stdout(proc, label):
    check(proc.returncode == 0,
          f"{label}_FAILED rc={proc.returncode} err={proc.stderr[-400:]!r}")
    try:
        return json.loads(proc.stdout)
    except json.JSONDecodeError as exc:
        raise rt.CheckFailure(f"{label}_BAD_JSON out={proc.stdout!r}") from exc


def item_map(data):
    return {item.get("id"): item for item in data.get("items", [])}


def parse_creds(path):
    values = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    return values


def write_global_cnf(path, socket_path, user, password):
    path.write_text(
        "[client]\n"
        f"user={user}\npassword={password}\n"
        f'socket="{socket_path}"\nprotocol=socket\nconnect-timeout=5\n',
        encoding="utf-8")
    path.chmod(0o600)


def sql_exec(cnf_path, statement, database=None, timeout=20):
    args = [str(DEFAULT_CLIENT), f"--defaults-file={cnf_path}", "-N", "-B"]
    if database:
        args.append(database)
    args += ["-e", statement]
    proc = rt.run_capture(args, timeout=timeout)
    check(proc.returncode == 0,
          f"SQL_EXEC_FAILED db={database} err={proc.stderr[-300:]!r}")
    return proc.stdout


def arm_stale_socket_recovery(files, dead_sup, dead_children, manual_stop):
    socket_path = files / "run/db.sock"
    socket_path.unlink(missing_ok=True)
    stale = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        stale.bind(str(socket_path))
    finally:
        stale.close()
    write_runtime_state(files / "run/runtime.state",
                        recovery_state(dead_sup, dead_children))
    marker = files / "state/manual-stop"
    if manual_stop:
        marker.write_text("format=loa-manual-stop/v1\nstop=manual\n",
                          encoding="utf-8")
        marker.chmod(0o600)
    else:
        marker.unlink(missing_ok=True)


def write_native_service(output, script):
    """Packaged servers are ELF files; run the scripted service from one."""
    source = output.with_suffix(".launcher.c")
    source.write_text(
        "#include <unistd.h>\n"
        "int main(int argc, char** argv) {\n"
        "    char* args[64];\n"
        "    int n = 0;\n"
        f"    args[n++] = \"{sys.executable}\";\n"
        f"    args[n++] = \"{script}\";\n"
        "    for (int i = 1; i < argc && n < 63; ++i) args[n++] = argv[i];\n"
        "    args[n] = 0;\n"
        "    execv(args[0], args);\n"
        "    return 127;\n"
        "}\n", encoding="utf-8")
    compiler = shutil.which("cc") or shutil.which("gcc") or shutil.which("clang")
    check(compiler is not None, "NO_C_COMPILER")
    built = rt.run_capture([compiler, "-O1", "-w", "-o", str(output),
                            str(source)], timeout=60)
    source.unlink()
    check(built.returncode == 0,
          f"SERVICE_LAUNCHER_COMPILE_FAILED {built.stderr[-400:]!r}")


def run_java_recovery_sequences(root, backend, runtime_bin, init_bin,
                                auth_bin, world_bin, init_module,
                                manifest_module):
    import android_companion_app_check as app_check
    java_root = root / "java-recovery"
    java_root.mkdir()
    classes = root / "java-recovery-classes"
    classes.mkdir()
    try:
        javac, java, java_opts = app_check.jdk_tools(root)
    except Exception as exc:
        raise rt.CheckFailure(f"JAVA_TOOLS_FAILED {exc}")
    sources = sorted(
        str(p) for p in list(app_check.CORE_MAIN.glob("*.java"))
        + list(app_check.CORE_TEST.glob("*.java")))
    proc = rt.run_capture([
        javac, *[opt.replace("-Djava.home=", "-J-Djava.home=")
                 for opt in java_opts],
        "-d", str(classes), *sources,
    ], timeout=180)
    check(proc.returncode == 0,
          f"JAVA_SEQUENCE_COMPILE_FAILED out={proc.stdout[-800:]!r} "
          f"err={proc.stderr[-1200:]!r}")

    files = java_root / "files"
    files.mkdir()
    files.chmod(0o700)
    for name in ("runtime", "db", "db/data", "db/tmp", "db/backups", "run",
                 "logs", "game-data", "game-import", "extraction-output",
                 "extraction-work", "config", "state", "control"):
        path = files / name
        path.mkdir(parents=True, exist_ok=True)
        path.chmod(0o700)
    runtime_fixture = init_module.make_runtime_fixture(
        files, DEFAULT_LINUX_BUILD)
    runtime_fixture.chmod(0o700)
    old_libs = java_root / "init-libs"
    old_libs.mkdir()
    old_client = old_libs / "libmariadb_cli.so"
    shutil.copy2(DEFAULT_CLIENT, old_client)
    old_client.chmod(0o755)
    initial_auth = rt.free_port()
    initial_world = rt.free_port()
    while initial_world == initial_auth:
        initial_world = rt.free_port()
    init_args = init_module.init_args(
        init_bin, runtime_fixture, files, data_name="db/data",
        socket_rel="run/db.sock", engine=DEFAULT_ENGINE, client=old_client)
    init_args[init_args.index("--tmp-dir") + 1] = str(files / "db/tmp")
    init_args[init_args.index("--log-dir") + 1] = str(files / "logs")
    init_proc = rt.run_capture(
        init_args + ["--auth-port", str(initial_auth),
                     "--world-port", str(initial_world)],
        timeout=150)
    check(init_proc.returncode == 0,
          f"JAVA_SEQUENCE_INIT_FAILED out={init_proc.stdout[-300:]!r} "
          f"err={init_proc.stderr[-500:]!r}")
    updates = {
        "auth": ["2026_01_01_00_auth.sql"],
        "characters": ["2026_01_01_00_characters.sql"],
        "world": ["2026_01_01_00_world.sql"],
        "playerbots": ["2026_01_01_00_playerbots.sql"],
    }
    for key, names in updates.items():
        if key == "playerbots":
            directory = (runtime_fixture / "modules/mod_playerbots/"
                         "sql/updates" / key)
        else:
            directory = runtime_fixture / "sql/updates" / key
        directory.mkdir(parents=True, exist_ok=True)
        for name in names:
            (directory / name).write_text("SELECT 1;\n", encoding="utf-8")
    make_game_data(files, manifest_module)
    libs = java_root / "native-libs"
    libs.mkdir()
    copies = (
        (libs / "libcompanion_runtime.so", runtime_bin),
        (libs / "libcompanion_db.so", init_bin),
        (libs / "libcompanion_backend.so", backend),
        (libs / "libmariadbd.so", DEFAULT_ENGINE),
        (libs / "libmariadb_cli.so", DEFAULT_CLIENT),
    )
    for destination, source in copies:
        shutil.copy2(source, destination)
        destination.chmod(0o700)
    for destination, script in ((libs / "libauthserver.so", auth_bin),
                                (libs / "libworldserver.so", world_bin)):
        write_native_service(destination, script)
        destination.chmod(0o700)
    config_path = files / "config/backend.conf"
    identities = [dead_process_identity() for _ in range(4)]
    dead_sup = identities[0]
    dead_children = {"db": identities[1], "auth": identities[2],
                     "world": identities[3]}

    def run_sequence(label, auth_port, world_port, explicit):
        cmd = [
            java, *java_opts, "-cp", str(classes),
            "org.loa.companion.core.CoreSelfTest", "recoverysequence",
            str(files), str(libs), str(libs / "libcompanion_backend.so"),
            str(auth_port), str(world_port), str(explicit).lower(),
        ]
        result = rt.run_capture(cmd, timeout=300)
        check(result.returncode == 0 and
              "COMPANION_RECOVERY_SEQUENCE_OK" in result.stdout,
              f"JAVA_RECOVERY_SEQUENCE_FAILED {label} "
              f"rc={result.returncode} out={result.stdout[-800:]!r} "
              f"err={result.stderr[-1200:]!r}")

    def verify_running_then_stop(label, check_port=None):
        proc = helper_run(backend, config_path, ["status"], timeout=20)
        status = parse_json_stdout(proc, f"JAVA_SEQUENCE_STATUS_{label}")
        check(status.get("state") == "running",
              f"JAVA_SEQUENCE_NOT_RUNNING {label} {status}")
        if check_port is not None:
            creds = parse_creds(files / "config/db-credentials")
            cnf = java_root / f"{label}.cnf"
            write_global_cnf(cnf, files / "run/db.sock", "root",
                             creds["DB_ROOT_PASSWORD"])
            port_text = sql_exec(
                cnf, "SELECT port FROM auth.realmlist WHERE id=1;",
                timeout=20).strip()
            check(port_text == str(check_port),
                  f"JAVA_SEQUENCE_REALMLIST_PORT {label} got={port_text!r} "
                  f"want={check_port}")
        proc = helper_run(backend, config_path, ["stop", "default"],
                          timeout=60)
        check(proc.returncode == 0,
              f"JAVA_SEQUENCE_STOP_FAILED {label} {proc.stderr[-300:]!r}")

    try:
        check(not (files / "run/runtime.state").exists() and
              not (files / "state/runtime-started").exists(),
              "JAVA_SEQUENCE_FIRST_START_NOT_FRESH")
        run_sequence("first_start", initial_auth, initial_world, True)
        check((files / "state/runtime-started").is_file(),
              "JAVA_SEQUENCE_FIRST_START_NOT_RECORDED")
        verify_running_then_stop("first_start")
        print("ASSERT_OK: JAVA_SERVICE_ENTRY_FIRST_START", flush=True)

        (files / "state/port-sync.journal").unlink(missing_ok=True)
        arm_stale_socket_recovery(files, dead_sup, dead_children, True)
        run_sequence("manual_no_journal", initial_auth, initial_world, True)
        for name in ("authserver.conf", "worldserver.conf"):
            text = (files / "config" / name).read_text(encoding="utf-8")
            check(f"MySQLExecutable = \"{libs / 'libmariadb_cli.so'}\"" in
                  text, f"JAVA_SEQUENCE_REBASE_MISSING {name}")
        auth_text = (files / "config/authserver.conf").read_text(
            encoding="utf-8")
        world_text = (files / "config/worldserver.conf").read_text(
            encoding="utf-8")
        check(f"RealmServerPort = {initial_auth}" in auth_text and
              f"WorldServerPort = {initial_world}" in world_text,
              "JAVA_SEQUENCE_NO_JOURNAL_PORTS_CHANGED")
        check(not (files / "state/manual-stop").exists(),
              "JAVA_SEQUENCE_MANUAL_STOP_NOT_CLEARED")
        verify_running_then_stop("manual_no_journal")
        print("ASSERT_OK: JAVA_SERVICE_ENTRY_RECOVERY_WITHOUT_JOURNAL",
              flush=True)

        arm_stale_socket_recovery(files, dead_sup, dead_children, False)
        run_sequence("auto_no_journal", initial_auth, initial_world, False)
        verify_running_then_stop("auto_no_journal")
        print("ASSERT_OK: JAVA_SERVICE_ENTRY_AUTO_PREPARE_NO_JOURNAL",
              flush=True)

        next_auth = rt.free_port()
        next_world = rt.free_port()
        while next_auth in (initial_auth, initial_world):
            next_auth = rt.free_port()
        while next_world in (initial_auth, initial_world, next_auth):
            next_world = rt.free_port()
        journal_text = (
            "format=loa-port-sync/v1\n"
            f"old_auth={initial_auth}\n"
            f"old_world={initial_world}\n"
            f"new_auth={next_auth}\n"
            f"new_world={next_world}\n")
        journal = files / "state/port-sync.journal"
        journal.write_text(journal_text, encoding="utf-8")
        journal.chmod(0o600)
        arm_stale_socket_recovery(files, dead_sup, dead_children, False)
        run_sequence("manual_with_journal", next_auth, next_world, True)
        check(not journal.exists(),
              "JAVA_SEQUENCE_JOURNAL_NOT_CLEARED")
        auth_text = (files / "config/authserver.conf").read_text(
            encoding="utf-8")
        world_text = (files / "config/worldserver.conf").read_text(
            encoding="utf-8")
        check(f"RealmServerPort = {next_auth}" in auth_text and
              f"WorldServerPort = {next_world}" in world_text,
              "JAVA_SEQUENCE_JOURNAL_PORTS_NOT_APPLIED")
        verify_running_then_stop("manual_with_journal",
                                 check_port=next_world)
        print("ASSERT_OK: JAVA_SERVICE_ENTRY_RECOVERY_WITH_JOURNAL",
              flush=True)
    finally:
        try:
            helper_run(backend, config_path, ["stop", "default"], timeout=60)
        except Exception:
            pass


def setup_update_tables(cnf_path, updates):
    create = """
CREATE TABLE IF NOT EXISTS `updates` (`name` varchar(255) NOT NULL, `hash` char(40) DEFAULT '',
  `state` varchar(20) DEFAULT 'RELEASED', `speed` int DEFAULT 0,
  PRIMARY KEY (`name`));
CREATE TABLE IF NOT EXISTS `updates_include` (`path` varchar(255) NOT NULL,
  `state` varchar(20) DEFAULT 'RELEASED');
"""
    for name, update_names in updates.items():
        sql_exec(cnf_path, create, database=name)
        for update_name in update_names:
            sql_exec(cnf_path,
                     f"INSERT INTO `updates` (`name`) VALUES ('{update_name}');",
                     database=name)
        sql_exec(cnf_path,
                 "INSERT INTO `updates_include` (`path`, `state`) VALUES "
                 f"('$/sql/updates/{name}', 'RELEASED');",
                 database=name)


def open_hold(backend, config_path):
    """Starts `hold`; the answer is its first line or its error code."""
    env = dict(os.environ, COMPANION_BACKEND_CONFIG=str(config_path))
    proc = subprocess.Popen([str(backend), "hold"], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            text=True, env=env)
    line = proc.stdout.readline().strip()
    if line:
        return proc, line
    _, err = proc.communicate(timeout=30)
    return None, err.split("\n")[0]


def close_hold(proc, label):
    out, err = proc.communicate(timeout=10)
    check(proc.returncode == 0 and not out and not err,
          f"{label} rc={proc.returncode} out={out!r} err={err!r}")


def check_hold(backend, config_path, config_values, run_dir, label):
    """A stopped server stays stopped while the app changes its files."""
    before = sorted((path.name, path.stat().st_size)
                    for path in run_dir.iterdir()
                    if not path.name.startswith("."))
    held, line = open_hold(backend, config_path)
    check(line == "COMPANION_STOPPED_HELD", f"{label}_REFUSED {line}")
    try:
        for args in (["start", "explicit"], ["prepare", "explicit"]):
            proc = helper_run(backend, config_path, args, timeout=30)
            check(proc.returncode != 0 and "_BUSY" in proc.stderr,
                  f"{label}_NOT_EXCLUSIVE {args} {proc.stderr[-200:]!r}")
        other, line = open_hold(backend, config_path)
        check(other is None and line == "CODE=RECOVERY_BUSY",
              f"{label}_TWICE {line}")
        # What the app writes meanwhile reaches the helper as nothing but
        # input that is ignored.
        held.stdin.write("anything\n")
        held.stdin.flush()
        time.sleep(0.2)
        check(held.poll() is None, f"{label}_ENDED_EARLY")
    finally:
        close_hold(held, f"{label}_CLOSE")
    held, line = open_hold(backend, config_path)
    check(held is not None, f"{label}_NOT_RELEASED {line}")
    held.kill()
    held.communicate(timeout=10)
    held, line = open_hold(backend, config_path)
    check(held is not None, f"{label}_KILLED_NOT_RELEASED {line}")
    close_hold(held, f"{label}_AGAIN")
    # Another server on the same port is not this one.
    blocker = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        blocker.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        blocker.bind(("127.0.0.1", config_values["auth_port"]))
        blocker.listen(1)
        held, line = open_hold(backend, config_path)
        check(held is not None, f"{label}_FOREIGN_PORT {line}")
        close_hold(held, f"{label}_FOREIGN_PORT_CLOSE")
    finally:
        blocker.close()
    after = sorted((path.name, path.stat().st_size)
                   for path in run_dir.iterdir()
                   if not path.name.startswith("."))
    check(before == after, f"{label}_WROTE {before} {after}")
    print(f"ASSERT_OK: {label}", flush=True)


def check_local_network_start(backend, config_path, config_values, root,
                              stack):
    """The whole start on one address of the local network, then back.

    127.0.0.2 stands for that address, see companion_runtime_check.py.
    """
    lan = "127.0.0.2"
    ports = (config_values["auth_port"], config_values["world_port"])
    files = [stack / "config/authserver.conf",
             stack / "config/worldserver.conf"]
    originals = [path.read_text(encoding="utf-8") for path in files]
    lan_config = root / "local-network.conf"
    for address, code in (("0.0.0.0", "CONFIG_INVALID"),
                          ("8.8.8.8", "CONFIG_INVALID"),
                          ("192.168.213.77", "LAN_ADDRESS_MISSING")):
        write_backend_config(lan_config,
                             {**config_values, "bind_address": address})
        for path, text in zip(files, originals):
            path.write_text(text.replace('BindIP = "127.0.0.1"',
                                         f'BindIP = "{address}"'),
                            encoding="utf-8")
        proc = helper_run(backend, lan_config, ["start", "explicit"],
                          timeout=60)
        check(proc.returncode != 0 and f"CODE={code}\n" in proc.stderr,
              f"LOCAL_NETWORK_{address}_ACCEPTED {proc.stderr[-300:]!r}")
    try:
        write_backend_config(lan_config,
                             {**config_values, "bind_address": lan})
        for path, text in zip(files, originals):
            changed = text.replace('BindIP = "127.0.0.1"', f'BindIP = "{lan}"')
            check(changed != text, "LOCAL_NETWORK_FIXTURE")
            path.write_text(changed, encoding="utf-8")
        proc = helper_run(backend, lan_config, ["start", "explicit"],
                          timeout=240)
        check(proc.returncode == 0,
              f"LOCAL_NETWORK_START {proc.stderr[-400:]!r}")
        proc = helper_run(backend, lan_config, ["readiness"], timeout=60)
        item = item_map(parse_json_stdout(proc, "LOCAL_NETWORK_READINESS"))[
            "loopback_only_ports"]
        check(item["status"] == "pass" and
              item["detail"].endswith(",scope=local_network"),
              f"LOCAL_NETWORK_READINESS {item}")
        # Whoever expects this device only is told that it is not so.
        proc = helper_run(backend, config_path, ["readiness"], timeout=60)
        item = item_map(parse_json_stdout(proc, "LOCAL_NETWORK_MISMATCH"))[
            "loopback_only_ports"]
        check(item["status"] == "fail" and
              "LISTENER_IDENTITY_MISMATCH" in item["detail"],
              f"LOCAL_NETWORK_MISMATCH {item}")
        for port in ports:
            check(rt.can_connect(lan, port) and
                  not rt.can_connect("127.0.0.1", port),
                  f"LOCAL_NETWORK_PORT {port}")
        proc = helper_run(backend, lan_config, ["stop", "default"],
                          timeout=60)
        check(proc.returncode == 0, f"LOCAL_NETWORK_STOP {proc.stderr!r}")
        check(not any(rt.can_connect(lan, port) for port in ports),
              "LOCAL_NETWORK_LEFT_OPEN")
    finally:
        for path, text in zip(files, originals):
            path.write_text(text, encoding="utf-8")
        lan_config.unlink()
    print("ASSERT_OK: LOCAL_NETWORK_START_AND_STOP", flush=True)


def check_first_start(backend, config_path, config_values, root, stack,
                      guard_bins):
    """Fresh install: real prepare before the first start, then lost state."""
    run_dir = stack / "run"
    log_dir = stack / "log"
    state_dir = stack / "state"
    state_dir.mkdir(exist_ok=True)
    state_dir.chmod(0o700)
    state_path = run_dir / "runtime.state"
    marker = state_dir / "runtime-started"
    socket_path = run_dir / "db.sock"
    evidence = [run_dir / "authserver.pid", run_dir / "worldserver.pid",
                log_dir / "runtime.log", log_dir / "authserver.out",
                log_dir / "worldserver.out", state_dir / "pending-boot"]

    def prepare(cfg=config_path, args=("prepare", "explicit")):
        return helper_run(backend, cfg, list(args), timeout=60)

    def expect_code(label, code, **kwargs):
        proc = prepare(**kwargs)
        check(proc.returncode != 0 and f"CODE={code}\n" in proc.stderr and
              "COMPANION_PREPARE" not in proc.stdout,
              f"{label}_WRONG rc={proc.returncode} out={proc.stdout[-200:]!r} "
              f"err={proc.stderr[-300:]!r}")

    def expect_stopped(label, **kwargs):
        proc = prepare(**kwargs)
        check(proc.returncode == 0 and
              proc.stdout.strip() == "COMPANION_PREPARE_STOPPED",
              f"{label}_FAILED rc={proc.returncode} "
              f"out={proc.stdout[-200:]!r} err={proc.stderr[-300:]!r}")

    check(not os.path.lexists(state_path) and
          not any(os.path.lexists(path) for path in [marker, *evidence]),
          "FIRST_START_FIXTURE_NOT_FRESH")
    check((run_dir / ".mariadb.lease").exists(),
          "FIRST_START_DB_INIT_LEASE_MISSING")

    expect_code("FIRST_START_AUTOMATIC", "RECOVERY_NOT_SAFE",
                args=("prepare",))
    check((run_dir / ".runtime.lock").exists(),
          "FIRST_START_LOCK_LEFTOVER_MISSING")
    print("ASSERT_OK: FIRST_START_AUTOMATIC_PREPARE_REFUSED", flush=True)

    expect_stopped("FIRST_START_PREPARE")
    expect_stopped("FIRST_START_PREPARE_AGAIN")
    check(not os.path.lexists(state_path) and not os.path.lexists(marker),
          "FIRST_START_PREPARE_WROTE_STATE")
    proc = helper_run(backend, config_path, ["status"], timeout=20)
    status = parse_json_stdout(proc, "FIRST_START_STATUS")
    check(status.get("state") == "stopped" and
          status.get("identity") == "none" and
          status.get("identity_verified") is False,
          f"FIRST_START_IDENTITY_INVENTED {status}")

    runtime_out = log_dir / "companion_runtime.out"
    verify_socket = run_dir / "listener-verify.sock"
    runtime_out.write_text("", encoding="utf-8")
    leftover = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        leftover.bind(str(verify_socket))
    finally:
        leftover.close()
    expect_stopped("FIRST_START_KILLED_BEFORE_STATE")
    runtime_out.unlink()
    verify_socket.unlink()
    print("ASSERT_OK: FIRST_START_PREPARE_WITHOUT_STATE", flush=True)

    state_path.write_text("garbage\n", encoding="utf-8")
    state_path.chmod(0o600)
    expect_code("FIRST_START_CORRUPT", "CONFIG_INVALID")
    check(state_path.read_text(encoding="utf-8") == "garbage\n",
          "FIRST_START_CORRUPT_MUTATED")
    state_path.unlink()
    state_path.symlink_to(run_dir / "missing-target")
    expect_code("FIRST_START_SYMLINK", "STATE_UNSAFE")
    check(state_path.is_symlink(), "FIRST_START_SYMLINK_TOUCHED")
    state_path.unlink()
    print("ASSERT_OK: FIRST_START_BAD_STATE_REFUSED", flush=True)

    for name, code in ((".runtime.lock", "RUNTIME_LOCKED"),
                       (".backend.lock", "RECOVERY_BUSY"),
                       (".mariadb.lease", "RECOVERY_DB_IN_USE")):
        lock_fd = os.open(run_dir / name, os.O_RDWR | os.O_CLOEXEC)
        try:
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            expect_code(f"FIRST_START_HELD_{name}", code)
        finally:
            os.close(lock_fd)
    print("ASSERT_OK: FIRST_START_HELD_LOCKS_REFUSED", flush=True)

    for port_key, code in (("auth_port", "AUTH_PORT_IN_USE"),
                           ("world_port", "WORLD_PORT_IN_USE")):
        blocker = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            blocker.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            blocker.bind(("127.0.0.1", config_values[port_key]))
            blocker.listen(1)
            expect_code(f"FIRST_START_{port_key}", code)
        finally:
            blocker.close()
    print("ASSERT_OK: FIRST_START_BUSY_PORT_REFUSED", flush=True)

    guard_values = dict(config_values)
    guard_values.update(mariadbd=guard_bins["db"],
                        authserver=guard_bins["auth"],
                        worldserver=guard_bins["world"])
    guard_cfg = root / "first-start-guard.conf"
    write_backend_config(guard_cfg, guard_values)
    expect_stopped("FIRST_START_GUARD_BASELINE", cfg=guard_cfg)
    for key, code in (("db", "RECOVERY_DB_IN_USE"),
                      ("auth", "RECOVERY_ORPHAN_ALIVE"),
                      ("world", "RECOVERY_ORPHAN_ALIVE")):
        actor, _ = rt.spawn_guard_actor(root, guard_bins[key], key,
                                        mode="exit")
        try:
            expect_code(f"FIRST_START_PROCESS_{key}", code, cfg=guard_cfg)
            check(actor.poll() is None,
                  f"FIRST_START_PROCESS_{key}_SIGNALED")
        finally:
            if actor.poll() is None:
                actor.kill()
            actor.wait(timeout=5)
    guard_cfg.unlink()
    print("ASSERT_OK: FIRST_START_RUNNING_PROCESS_REFUSED", flush=True)

    live = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        live.bind(str(socket_path))
        live.listen(1)
        expect_code("FIRST_START_LIVE_SOCKET", "RECOVERY_DB_IN_USE")
        check(socket_path.exists(), "FIRST_START_LIVE_SOCKET_REMOVED")
    finally:
        live.close()
    expect_stopped("FIRST_START_STALE_SOCKET")
    check(not os.path.lexists(socket_path), "FIRST_START_STALE_SOCKET_LEFT")
    print("ASSERT_OK: FIRST_START_SOCKET_HANDLING", flush=True)

    for path in evidence:
        path.write_text("", encoding="utf-8")
        path.chmod(0o600)
        expect_code(f"FIRST_START_EVIDENCE_{path.name}",
                    "RECOVERY_STATE_LOST")
        check(path.exists(), f"FIRST_START_EVIDENCE_{path.name}_REMOVED")
        path.unlink()
        recorded = rt.parse_kv(marker)
        check(recorded.get("format") == "loa-runtime-started/v1" and
              recorded.get("boot_id") == current_boot_id(),
              f"FIRST_START_MARKER_BAD {recorded}")
        marker.unlink()
    print("ASSERT_OK: FIRST_START_EARLIER_RUN_EVIDENCE_REFUSED", flush=True)

    check_hold(backend, config_path, config_values, run_dir,
               "HOLD_BEFORE_FIRST_START")
    expect_stopped("FIRST_START_FINAL_PREPARE")
    proc = helper_run(backend, config_path, ["start", "explicit"],
                      timeout=240)
    check(proc.returncode == 0,
          f"FIRST_START_AFTER_PREPARE_FAILED rc={proc.returncode} "
          f"err={proc.stderr[-400:]!r}")
    recorded = rt.parse_kv(marker)
    check(recorded.get("format") == "loa-runtime-started/v1" and
          recorded.get("boot_id") == current_boot_id() and
          stat.S_IMODE(marker.lstat().st_mode) == 0o600,
          f"FIRST_START_MARKER_NOT_WRITTEN {recorded}")
    proc = prepare()
    check(proc.returncode == 0 and "COMPANION_PREPARE_RUNNING" in proc.stdout,
          f"FIRST_START_NOT_RUNNING {proc.stderr[-300:]!r}")
    held, line = open_hold(backend, config_path)
    check(held is None and line == "CODE=RUNTIME_NOT_STOPPED",
          f"HOLD_WHILE_RUNNING {line}")
    print("ASSERT_OK: HOLD_WHILE_RUNNING_REFUSED", flush=True)
    saved_state = state_path.read_bytes()
    state_path.unlink()
    proc = prepare()
    check("COMPANION_PREPARE_STOPPED" not in proc.stdout,
          f"FIRST_START_LIVE_WITHOUT_STATE_ACCEPTED {proc.stdout!r}")
    deadline = time.time() + 30
    while time.time() < deadline and not state_path.exists():
        time.sleep(0.2)
    if not state_path.exists():
        state_path.write_bytes(saved_state)
        state_path.chmod(0o600)
    proc = helper_run(backend, config_path, ["stop", "default"], timeout=60)
    check(proc.returncode == 0, f"FIRST_START_STOP_FAILED {proc.stderr!r}")
    expect_stopped("FIRST_START_SECOND_PREPARE")
    print("ASSERT_OK: FIRST_START_PREPARE_THEN_START", flush=True)
    check_local_network_start(backend, config_path, config_values, root, stack)
    expect_stopped("LOCAL_NETWORK_ENDED")

    server_log = log_dir / "Server.log"
    secret = "Access denied for user 'loa' password hunter2 /data/private"
    populate = ("Could not populate the World database, see log for details.\n")
    query_log = log_dir / "DBErrors.log"
    no_table = ("Your database structure is not up to date. Please make sure "
                "you've executed all queries in the sql/updates folders.")
    cases = (
        ("REASON", {"FAKE_WORLD_LOG_TEXT": secret + "\n" + populate},
         "stage=world_exit_populate_world_db numeric=3"),
        ("NO_REASON", {"FAKE_WORLD_LOG_TEXT": secret + "\n"},
         "stage=world_exit numeric=3"),
        ("SIGNAL", {"FAKE_WORLD_LOG_TEXT": "",
                    "FAKE_WORLD_EXIT_SIGNAL": "9"},
         "stage=world_signal numeric=9"),
        # The server's own words before it ends itself with abort().
        ("NO_TABLE", {"FAKE_WORLD_LOG_FILE": str(query_log),
                      "FAKE_WORLD_LOG_TEXT": f"{secret}\n{no_table}\n",
                      "FAKE_WORLD_EXIT_SIGNAL": "6"},
         "stage=world_signal_db_table_or_column_missing numeric=6"),
        # As on the phone: the first thread is gone a moment before the rest.
        ("LATE_THREAD", {"FAKE_WORLD_LOG_FILE": str(query_log),
                         "FAKE_WORLD_LOG_TEXT": f"{no_table}\n",
                         "FAKE_WORLD_LATE_THREAD": "1",
                         "FAKE_WORLD_EXIT_SIGNAL": "6"},
         "stage=world_signal_db_table_or_column_missing numeric=6"),
        ("BAD_QUERY", {"FAKE_WORLD_LOG_FILE": str(query_log),
                       "FAKE_WORLD_LOG_TEXT": "Error while parsing SQL. Core "
                                              "fix required.\n"},
         "stage=world_exit_db_query_invalid numeric=3"),
        ("STALE_LOG", None, "stage=world_exit numeric=3"),
    )
    for label, extra, detail in cases:
        env = os.environ.copy()
        env["FAKE_WORLD_MODE"] = "exit"
        if extra is None:
            for log, text in ((server_log, populate), (query_log, no_table)):
                log.write_text(text, encoding="utf-8")
                log.chmod(0o600)
        else:
            env["FAKE_WORLD_LOG_FILE"] = str(server_log)
            env.update(extra)
        proc = helper_run(backend, config_path, ["start", "explicit"],
                          timeout=240, env=env)
        check(proc.returncode != 0 and
              "CODE=WORLD_EXITED\n" in proc.stderr and
              f"DETAIL={detail}\n" in proc.stderr,
              f"WORLD_EXIT_{label}_WRONG rc={proc.returncode} "
              f"err={proc.stderr[-400:]!r}")
        runtime_log = (log_dir / "runtime.log").read_text(encoding="utf-8")
        check(f"startup failed WORLD_EXITED {detail}" in runtime_log,
              f"WORLD_EXIT_{label}_NOT_LOGGED {runtime_log[-300:]!r}")
        check("hunter2" not in proc.stdout + proc.stderr + runtime_log,
              f"WORLD_EXIT_{label}_LOG_TEXT_LEAKED")
        proc = helper_run(backend, config_path, ["status"], timeout=20)
        status = parse_json_stdout(proc, f"WORLD_EXIT_{label}_STATUS")
        # Exactly what ServerLifecycle.isConfirmedLost needs in the app.
        check(status.get("failure_class") == "identity_lost" and
              status.get("recovery_safe") is True and
              status.get("identity") in ("dead", "zombie", "mismatch") and
              status.get("identity_verified") is False and
              status.get("recorded_error") == "WORLD_EXITED" and
              status.get("recorded_detail") == detail,
              f"WORLD_EXIT_{label}_STATUS_WRONG {status}")
        expect_stopped(f"WORLD_EXIT_{label}_ENDED")
    server_log.unlink()
    query_log.unlink()
    print("ASSERT_OK: WORLD_EXIT_REPORTED_AND_PROVEN_ENDED", flush=True)

    state_path.unlink()
    expect_code("LOST_STATE_SAME_BOOT", "RECOVERY_STATE_LOST")
    expect_code("LOST_STATE_AUTOMATIC", "RECOVERY_NOT_SAFE",
                args=("prepare",))
    check(not os.path.lexists(state_path), "LOST_STATE_INVENTED")
    saved_marker = marker.read_bytes()
    for text in ("garbage\n", "format=loa-runtime-started/v2\n",
                 "format=loa-runtime-started/v1\nboot_id=not a boot\n"):
        marker.write_text(text, encoding="utf-8")
        expect_code("LOST_STATE_BAD_MARKER", "STATE_UNSAFE")
    marker.unlink()
    marker.symlink_to(run_dir / "missing-target")
    expect_code("LOST_STATE_SYMLINK_MARKER", "STATE_UNSAFE")
    marker.unlink()
    marker.write_text("format=loa-runtime-started/v1\n", encoding="utf-8")
    marker.chmod(0o600)
    expect_code("LOST_STATE_NO_BOOT", "RECOVERY_STATE_LOST")
    check(marker.read_bytes() == saved_marker, "LOST_STATE_BOOT_NOT_RECORDED")
    earlier_boot = "00000000-0000-4000-8000-000000000001"
    marker.write_text("format=loa-runtime-started/v1\n"
                      f"boot_id={earlier_boot}\n", encoding="utf-8")
    lock_fd = os.open(run_dir / ".runtime.lock", os.O_RDWR | os.O_CLOEXEC)
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        expect_code("LOST_STATE_REBOOT_LOCKED", "RUNTIME_LOCKED")
    finally:
        os.close(lock_fd)
    expect_stopped("LOST_STATE_AFTER_REBOOT")
    print("ASSERT_OK: LOST_STATE_NEEDS_DEVICE_RESTART", flush=True)

    shutil.rmtree(state_dir)
    for path in evidence:
        path.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--report")
    args = parser.parse_args()
    check(exact_services([{"name": "auth"}, {"name": "world"}]),
          "EXACT_SERVICES_VALID")
    check(not exact_services([]), "EXACT_SERVICES_MISSING")
    check(not exact_services([{"name": "auth"}]), "EXACT_SERVICES_MISSING_ONE")
    check(not exact_services([{"name": "auth"}, {"name": "auth"}]),
          "EXACT_SERVICES_DUPLICATE")
    check(not exact_services([{"name": "auth"}, {"name": "world"},
                              {"name": "extra"}]), "EXACT_SERVICES_EXTRA")
    check(not exact_services([{"name": "auth"}, {"name": "other"}]),
          "EXACT_SERVICES_UNKNOWN")
    print("ASSERT_OK: EXACT_SERVICE_ROLE_NEGATIVE_CASES", flush=True)
    init_module = rt.load_module(rt.INIT_CHECK, "companion_db_init_check")
    manifest_module = rt.load_module(MANIFEST_TOOL, "game_data_manifest")
    with tempfile.TemporaryDirectory(prefix="companion-backend-") as tmp:
        root = Path(tmp)
        backend = root / "companion_backend"
        runtime_bin = root / "companion_runtime"
        init_bin = root / "companion_db"
        compile_source(BACKEND_SOURCE, backend)
        compile_source(RUNTIME_SOURCE, runtime_bin)
        compile_source(INIT_SOURCE, init_bin)
        runtime_fixture = init_module.make_runtime_fixture(
            root, DEFAULT_LINUX_BUILD)
        auth_port = rt.free_port()
        world_port = rt.free_port()
        while world_port == auth_port:
            world_port = rt.free_port()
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
        game_data, manifest_path = make_game_data(stack, manifest_module)
        bins = root / "bin"
        bins.mkdir()
        auth_bin = bins / "fake_auth.py"
        world_bin = bins / "fake_world.py"
        rt.write_fake_service(auth_bin, "auth")
        rt.write_fake_service(world_bin, "world")
        guard_bins = rt.write_process_fixture(root)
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
            "startup_timeout": 120,
            "shutdown_timeout": 30,
            "restart_attempts": 0,
            "restart_backoff": 1,
            "idle_timeout": 0,
            "battery_stop_percent": 0,
            "battery_start_min_percent": 0,
            "on_power_save": "ignore",
            "power_debounce": 30,
            "power_state_max_age": 120,
        }
        write_backend_config(config_path, config_values)
        creds = parse_creds(stack / "config/db-credentials")
        root_cnf = root / "root.cnf"
        write_global_cnf(root_cnf, stack / "run/db.sock", "root",
                         creds["DB_ROOT_PASSWORD"])
        try:
            proc = helper_run(backend, config_path, ["status"], timeout=20)
            status = parse_json_stdout(proc, "INITIAL_STATUS")
            check(status.get("state") == "stopped" and
                  status.get("database", {}).get("state") == "stopped",
                  f"INITIAL_STATUS_BAD {status}")
            raw_services = status.get("services", [])
            services = {s.get("name"): s for s in raw_services}
            check(exact_services(raw_services) and
                  all(not s.get("ready") for s in services.values()),
                  f"INITIAL_SERVICES_BAD {status}")
            proc = helper_run(backend, config_path, ["metrics"], timeout=20)
            metrics = parse_json_stdout(proc, "INITIAL_METRICS")
            check(metrics.get("state") == "stopped" and
                  metrics.get("uptime_seconds") is None and
                  metrics.get("memory_kb") == 0 and
                  metrics.get("memory_source") == "none" and
                  metrics.get("players_online") is None and
                  metrics.get("active_bots") is None,
                  f"INITIAL_METRICS_BAD {metrics}")
            print("ASSERT_OK: INITIAL_STATUS_STOPPED", flush=True)

            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            data = parse_json_stdout(proc, "STOPPED_READINESS")
            items = item_map(data)
            for item_id in ("database_reachable", "database_engine",
                            "schema_current", "manifest_complete",
                            "no_placeholder_tiles", "mmap_coverage",
                            "loopback_only_ports"):
                check(item_id in items, f"MISSING_READINESS_ITEM {item_id}")
            check(items["database_reachable"]["status"] == "fail",
                  f"STOPPED_DB_REACHABLE {items['database_reachable']}")
            check(items["manifest_complete"]["status"] == "pass" and
                  items["no_placeholder_tiles"]["status"] == "pass" and
                  items["mmap_coverage"]["status"] == "pass" and
                  items["loopback_only_ports"]["status"] == "pass",
                  f"STOPPED_LOCAL_ITEMS {items}")
            print("ASSERT_OK: STOPPED_READINESS_ITEMS", flush=True)

            dead = subprocess.Popen(["/bin/true"])
            dead.wait(timeout=5)
            stale_cnf = stack / f"run/.readiness-cnf.{dead.pid}.1"
            stale_cnf.write_text("[client]\npassword=stale\n", encoding="utf-8")
            stale_cnf.chmod(0o600)
            live_cnf = stack / f"run/.readiness-cnf.{os.getpid()}.1"
            live_cnf.write_text("[client]\npassword=live\n", encoding="utf-8")
            live_cnf.chmod(0o600)
            outside = root / "outside.cnf"
            outside.write_text("keep\n", encoding="utf-8")
            symlink_cnf = stack / f"run/.readiness-cnf.{dead.pid}.2"
            symlink_cnf.symlink_to(outside)
            try:
                proc = helper_run(backend, config_path, ["readiness"], timeout=60)
                parse_json_stdout(proc, "SWEEP_READINESS")
                check(not stale_cnf.exists(), "STALE_CNF_NOT_SWEPT")
                check(live_cnf.exists(), "LIVE_CNF_SWEPT")
                check(symlink_cnf.is_symlink() and outside.exists(),
                      "SYMLINK_CNF_TOUCHED")
            finally:
                for path in (live_cnf, symlink_cnf, stale_cnf):
                    try:
                        path.unlink()
                    except FileNotFoundError:
                        pass
            print("ASSERT_OK: STALE_READINESS_CNF_SWEPT", flush=True)

            check_first_start(backend, config_path, config_values, root,
                              stack, guard_bins)

            log_path = stack / "log/companion_runtime.out"
            log_path.parent.mkdir(parents=True, exist_ok=True)
            old_log_size = 1024 * 1024 + 123
            log_path.write_bytes(b"R" * old_log_size)
            log_path.chmod(0o600)
            proc = helper_run(backend, config_path, ["start"], timeout=240)
            check(proc.returncode == 0,
                  f"START_FAILED rc={proc.returncode} out={proc.stdout[-300:]!r} "
                  f"err={proc.stderr[-400:]!r}")
            rotated_log = stack / "log/companion_runtime.out.1"
            check(rotated_log.is_file() and
                  rotated_log.stat().st_size == old_log_size and
                  rotated_log.read_bytes()[:16] == b"R" * 16 and
                  stat.S_IMODE(rotated_log.stat().st_mode) == 0o600,
                  "RUNTIME_OUT_LOG_NOT_ROTATED")
            check(log_path.is_file() and not log_path.is_symlink() and
                  stat.S_IMODE(log_path.stat().st_mode) == 0o600 and
                  log_path.stat().st_size <= 1024 * 1024,
                  "RUNTIME_OUT_LOG_MODE_OR_MISSING")
            print("ASSERT_OK: RUNTIME_LOG_ROTATED_AND_CAPPED", flush=True)
            proc = helper_run(backend, config_path, ["status"], timeout=20)
            status = parse_json_stdout(proc, "RUNNING_STATUS")
            raw_services = status.get("services", [])
            services = {s.get("name"): s for s in raw_services}
            check(status.get("state") == "running" and
                  status.get("database", {}).get("state") == "running" and
                  exact_services(raw_services) and
                  all(s.get("state") == "running" and s.get("ready") is True
                      for s in services.values()),
                  f"RUNNING_STATUS_BAD {status}")
            supervisor = rt.parse_kv(stack / "run/runtime.state").get(
                "supervisor_pid")
            check(supervisor and supervisor.isdigit(), "SUPERVISOR_PID_MISSING")
            sql_exec(root_cnf, """
CREATE TABLE `characters`.`characters` (
  `guid` int unsigned NOT NULL AUTO_INCREMENT,
  `account` int unsigned NOT NULL,
  `online` tinyint unsigned NOT NULL DEFAULT 0,
  PRIMARY KEY (`guid`), KEY `idx_online` (`online`)
);
CREATE TABLE `playerbots`.`playerbots_account_type` (
  `account_id` int unsigned NOT NULL,
  `account_type` tinyint unsigned NOT NULL DEFAULT 0,
  PRIMARY KEY (`account_id`)
);
INSERT INTO `characters`.`characters` (`account`, `online`) VALUES
  (10, 1), (20, 1), (30, 1), (40, 0);
INSERT INTO `playerbots`.`playerbots_account_type`
  (`account_id`, `account_type`) VALUES (20, 1), (30, 2), (40, 1);
""")
            proc = helper_run(backend, config_path, ["metrics"], timeout=20)
            metrics = parse_json_stdout(proc, "RUNNING_METRICS")
            check(metrics.get("state") == "running" and
                  isinstance(metrics.get("uptime_seconds"), int) and
                  metrics.get("uptime_seconds") >= 0 and
                  isinstance(metrics.get("memory_kb"), int) and
                  metrics.get("memory_kb") > 0 and
                  metrics.get("memory_source") in ("pss", "rss") and
                  metrics.get("players_online") == 1 and
                  metrics.get("active_bots") == 2,
                  f"RUNNING_METRICS_BAD {metrics}")
            print("ASSERT_OK: START_AND_STATUS_RUNNING", flush=True)

            proc = helper_run(backend, config_path, ["start"], timeout=30)
            check(proc.returncode == 0, f"IDEMPOTENT_START_FAILED {proc.stderr!r}")
            again = rt.parse_kv(stack / "run/runtime.state").get("supervisor_pid")
            check(again == supervisor, f"IDEMPOTENT_START_RESTARTED {supervisor} != {again}")
            print("ASSERT_OK: START_IDEMPOTENT", flush=True)

            setup_update_tables(root_cnf, updates)
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            data = parse_json_stdout(proc, "RUNNING_READINESS")
            items = item_map(data)
            for item_id, item in items.items():
                check(item.get("status") in ("pass", "warn"),
                      f"RUNNING_ITEM_FAILED {item_id} {item}")
            check(items["database_engine"]["status"] == "pass" and
                  items["database_engine"]["code"] == "SUPPORTED_ENGINE",
                  f"ENGINE_ITEM_BAD {items['database_engine']}")
            check("auth=listening" in items["loopback_only_ports"].get("detail", "") and
                  "world=listening" in items["loopback_only_ports"].get("detail", "") and
                  "proof=verified" in items["loopback_only_ports"].get("detail", ""),
                  f"LOOPBACK_DETAIL_BAD {items['loopback_only_ports']}")
            print("ASSERT_OK: RUNNING_READINESS_PASS", flush=True)

            alt_auth_port = rt.free_port()
            while alt_auth_port in (auth_port, world_port):
                alt_auth_port = rt.free_port()
            alt_world_port = rt.free_port()
            while alt_world_port in (alt_auth_port, auth_port, world_port):
                alt_world_port = rt.free_port()
            alt_cfg = root / "changed-ports.conf"
            alt_values = dict(config_values)
            alt_values["auth_port"] = alt_auth_port
            alt_values["world_port"] = alt_world_port
            write_backend_config(alt_cfg, alt_values)
            proc = helper_run(backend, alt_cfg, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "CHANGED_PORTS_READINESS"))
            check(items["loopback_only_ports"]["status"] == "fail" and
                  items["loopback_only_ports"]["code"] == "LISTENER_PROOF_REJECTED" and
                  "LISTENER_IDENTITY_MISMATCH" in
                  items["loopback_only_ports"].get("detail", ""),
                  f"CHANGED_PORTS_NOT_REJECTED {items['loopback_only_ports']}")
            proc = helper_run(backend, alt_cfg, ["start"], timeout=30)
            check(proc.returncode != 0 and
                  "CODE=LISTENER_PROOF_REJECTED" in proc.stderr,
                  f"CHANGED_PORTS_START_NOT_REJECTED rc={proc.returncode} "
                  f"err={proc.stderr[-300:]!r}")
            print("ASSERT_OK: CHANGED_CONFIG_REJECTED_WHILE_RUNNING", flush=True)

            sup_proc = subprocess.Popen(["sleep", "60"])
            auth_proc = subprocess.Popen(["sleep", "60"])
            world_proc = subprocess.Popen(["sleep", "60"])
            try:
                for proc_item in (sup_proc, auth_proc, world_proc):
                    check(rt.proc_start(proc_item.pid) is not None,
                          "SYNTHETIC_CHILD_START_MISSING")
                base_state = {
                    "state": "running",
                    "supervisor_pid": str(sup_proc.pid),
                    "supervisor_start": rt.proc_start(sup_proc.pid),
                    "listener_verify_token": "a" * 32,
                    "auth_listener_generation": "b" * 32,
                    "world_listener_generation": "c" * 32,
                    "auth_listener_state": "verified",
                    "world_listener_state": "verified",
                    "auth_pid": str(auth_proc.pid),
                    "auth_start": rt.proc_start(auth_proc.pid),
                    "auth_state": "ready",
                    "world_pid": str(world_proc.pid),
                    "world_start": rt.proc_start(world_proc.pid),
                    "world_state": "ready",
                }

                wrong_run = root / "fake-run-wrong-peer"
                wrong_cfg = make_synthetic_verify_run(
                    root, config_values, wrong_run, base_state)
                thread, responder = start_verify_responder(
                    wrong_run / "listener-verify.sock", lambda data: b"")
                proc = helper_run(backend, wrong_cfg, ["readiness"], timeout=60)
                items = item_map(parse_json_stdout(proc, "WRONG_PEER_READINESS"))
                check(items["loopback_only_ports"]["status"] == "fail" and
                      items["loopback_only_ports"]["code"] == "LISTENER_PROOF_REJECTED",
                      f"WRONG_PEER_NOT_REJECTED {items['loopback_only_ports']}")
                thread.join(timeout=5)
                check(responder["accepted"] and responder["request"] == b"",
                      f"TOKEN_SENT_TO_WRONG_PEER {responder}")
                print("ASSERT_OK: WRONG_RESPONDER_PEER_REJECTED_BEFORE_TOKEN",
                      flush=True)

                own_pid = os.getpid()
                own_start = rt.proc_start(own_pid)
                check(own_start is not None, "SELF_START_MISSING")
                own_state = dict(base_state)
                own_state["supervisor_pid"] = str(own_pid)
                own_state["supervisor_start"] = own_start

                stale_run = root / "fake-run-stale"
                stale_cfg = make_synthetic_verify_run(
                    root, config_values, stale_run, own_state)
                stale_state_path = stale_run / "runtime.state"

                def stale_handler(data):
                    fields = data.decode("utf-8", errors="replace").strip().split()
                    if len(fields) != 6 or fields[0] != "VERIFY":
                        return b""
                    mutated = dict(own_state)
                    mutated["world_listener_generation"] = "d" * 32
                    write_runtime_state(stale_state_path, mutated)
                    return (f"OK {fields[2]} {fields[3]} {fields[4]} "
                            f"{fields[5]}\n").encode("utf-8")

                thread, responder = start_verify_responder(
                    stale_run / "listener-verify.sock", stale_handler)
                proc = helper_run(backend, stale_cfg, ["readiness"], timeout=60)
                items = item_map(parse_json_stdout(proc, "STALE_VERIFY_READINESS"))
                check(items["loopback_only_ports"]["status"] == "fail" and
                      items["loopback_only_ports"]["code"] == "LISTENER_UNVERIFIED" and
                      "state changed during verification" in
                      items["loopback_only_ports"].get("detail", ""),
                      f"STALE_VERIFY_NOT_REJECTED {items['loopback_only_ports']}")
                thread.join(timeout=5)
                check(responder["request"].startswith(b"VERIFY "),
                      f"STALE_VERIFY_NO_REQUEST {responder}")
                print("ASSERT_OK: STALE_VERIFICATION_REJECTED", flush=True)

                bad_port = auth_port + 1
                while bad_port == world_port or bad_port > 65535:
                    bad_port += 1
                bad_run = root / "fake-run-bad-port"
                bad_cfg = make_synthetic_verify_run(
                    root, config_values, bad_run, own_state)

                def bad_port_handler(data):
                    fields = data.decode("utf-8", errors="replace").strip().split()
                    if len(fields) != 6 or fields[0] != "VERIFY":
                        return b""
                    return (f"OK {fields[2]} {fields[3]} {bad_port} "
                            f"{fields[5]}\n").encode("utf-8")

                thread, responder = start_verify_responder(
                    bad_run / "listener-verify.sock", bad_port_handler)
                proc = helper_run(backend, bad_cfg, ["readiness"], timeout=60)
                items = item_map(parse_json_stdout(proc, "BAD_PORT_READINESS"))
                check(items["loopback_only_ports"]["status"] == "fail" and
                      items["loopback_only_ports"]["code"] == "LISTENER_PROOF_INVALID",
                      f"BAD_PORT_REPLY_NOT_REJECTED "
                      f"{items['loopback_only_ports']}")
                thread.join(timeout=5)
                check(responder["request"].startswith(b"VERIFY "),
                      f"BAD_PORT_REPLY_NO_REQUEST {responder}")
                print("ASSERT_OK: UNATTESTED_PORT_REPLY_REJECTED", flush=True)
            finally:
                for proc_item in (sup_proc, auth_proc, world_proc):
                    try:
                        proc_item.kill()
                        proc_item.wait(timeout=5)
                    except Exception:
                        pass

            creds_path = stack / "config/db-credentials"
            creds_bytes = creds_path.read_bytes()
            try:
                creds_path.chmod(0o644)
                proc = helper_run(backend, config_path, ["readiness"], timeout=60)
                items = item_map(parse_json_stdout(proc, "CREDS_MODE_READINESS"))
                check(items["database_reachable"]["status"] == "fail" and
                      items["database_reachable"]["code"] == "SQL_QUERY_FAILED",
                      f"CREDS_MODE_NOT_REJECTED {items['database_reachable']}")
                creds_path.chmod(0o600)

                real_creds = stack / "config/db-credentials.real"
                creds_path.rename(real_creds)
                creds_path.symlink_to(real_creds)
                try:
                    proc = helper_run(backend, config_path, ["readiness"], timeout=60)
                    items = item_map(parse_json_stdout(proc, "CREDS_LINK_READINESS"))
                    check(items["database_reachable"]["status"] == "fail" and
                          items["database_reachable"]["code"] == "SQL_QUERY_FAILED",
                          f"CREDS_SYMLINK_NOT_REJECTED {items['database_reachable']}")
                finally:
                    creds_path.unlink(missing_ok=True)
                    real_creds.rename(creds_path)

                spoof_src = root / "spoof_creds_uid.c"
                spoof_so = root / "spoof_creds_uid.so"
                spoof_src.write_text(
                    "#define _GNU_SOURCE\n"
                    "#include <dlfcn.h>\n"
                    "#include <string.h>\n"
                    "#include <sys/stat.h>\n"
                    "#include <unistd.h>\n"
                    "int lstat(const char *path, struct stat *buf) {\n"
                    "  static int (*real)(const char *, struct stat *) = 0;\n"
                    "  if (!real) real = dlsym(RTLD_NEXT, \"lstat\");\n"
                    "  int rc = real(path, buf);\n"
                    "  if (rc == 0 && path && strstr(path, \"db-credentials\") &&\n"
                    "      buf && buf->st_uid == geteuid()) buf->st_uid += 1;\n"
                    "  return rc;\n"
                    "}\n",
                    encoding="utf-8")
                cc = shutil.which("gcc") or shutil.which("cc")
                check(cc is not None, "NO_C_COMPILER")
                compiled = rt.run_capture([
                    cc, "-shared", "-fPIC", "-O2", "-o", str(spoof_so),
                    str(spoof_src), "-ldl",
                ], timeout=60)
                check(compiled.returncode == 0,
                      f"SPOOF_SHIM_COMPILE_FAILED {compiled.stderr[-400:]!r}")
                env = os.environ.copy()
                env["COMPANION_BACKEND_CONFIG"] = str(config_path)
                env["LD_PRELOAD"] = str(spoof_so)
                proc = rt.run_capture([str(backend), "readiness"], timeout=60, env=env)
                items = item_map(parse_json_stdout(proc, "CREDS_OWNER_READINESS"))
                check(items["database_reachable"]["status"] == "fail" and
                      items["database_reachable"]["code"] == "SQL_QUERY_FAILED",
                      f"CREDS_OWNER_NOT_REJECTED {items['database_reachable']}")
            finally:
                if creds_path.is_symlink():
                    creds_path.unlink(missing_ok=True)
                if creds_path.exists():
                    creds_path.write_bytes(creds_bytes)
                creds_path.chmod(0o600)
            print("ASSERT_OK: CREDENTIAL_MODE_SYMLINK_OWNER_ENFORCED", flush=True)

            pending = source / "sql/updates/auth/2026_02_01_00_pending.sql"
            pending.write_text("SELECT 1;\n", encoding="utf-8")
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "PENDING_READINESS"))
            check(items["schema_current"]["status"] == "fail" and
                  items["schema_current"]["code"] == "PENDING_UPDATES",
                  f"PENDING_UPDATE_BAD {items['schema_current']}")
            pending.unlink()
            print("ASSERT_OK: PENDING_UPDATES_FAIL_CLOSED", flush=True)

            sql_exec(root_cnf,
                     "INSERT INTO `updates` (`name`) VALUES "
                     "('2027_01_01_00_future.sql');", database="auth")
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "NEWER_READINESS"))
            check(items["schema_current"]["status"] == "fail" and
                  items["schema_current"]["code"] == "SCHEMA_NEWER_THAN_BINARY",
                  f"NEWER_SCHEMA_BAD {items['schema_current']}")
            sql_exec(root_cnf,
                     "DELETE FROM `updates` WHERE `name`="
                     "'2027_01_01_00_future.sql';", database="auth")
            print("ASSERT_OK: NEWER_SCHEMA_FAIL_CLOSED", flush=True)

            sql_exec(root_cnf,
                     "INSERT INTO `updates_include` (`path`, `state`) VALUES "
                     "('$/../outside', 'RELEASED');", database="auth")
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "UNSAFE_PATH_READINESS"))
            check(items["schema_current"]["status"] == "fail" and
                  items["schema_current"]["code"] == "UNSAFE_UPDATE_PATH",
                  f"UNSAFE_UPDATE_PATH_BAD {items['schema_current']}")
            sql_exec(root_cnf,
                     "DELETE FROM `updates_include` WHERE `path`="
                     "'$/../outside';", database="auth")
            print("ASSERT_OK: UNSAFE_UPDATE_PATH_FAIL_CLOSED", flush=True)

            map_file = game_data / "maps/0001_01_02.map"
            saved_map = map_file.read_bytes()
            map_file.write_bytes(b"\0" * 256)
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "PLACEHOLDER_READINESS"))
            check(items["no_placeholder_tiles"]["status"] == "fail" and
                  items["no_placeholder_tiles"]["code"] == "PLACEHOLDER_MAP",
                  f"PLACEHOLDER_MAP_BAD {items['no_placeholder_tiles']}")
            map_file.write_bytes(saved_map)
            print("ASSERT_OK: PLACEHOLDER_MAP_FAIL_CLOSED", flush=True)

            mmap_file = game_data / "mmaps/0001_01_02.mmtile"
            saved_mmap = mmap_file.read_bytes()
            mmap_file.unlink()
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "TILE_READINESS"))
            check(items["mmap_coverage"]["status"] == "fail" and
                  items["mmap_coverage"]["code"] == "INCOMPLETE_TILE_COVERAGE" and
                  " missing_mmap=1 " in items["mmap_coverage"]["detail"] and
                  items["mmap_coverage"]["detail"].endswith(
                      " skip_conflicts=0 first_missing_mmap=0001_01_02"),
                  f"TILE_COVERAGE_BAD {items['mmap_coverage']}")
            # Many of them: the report stays short and still counts them all.
            many = [game_data / f"maps/0001_{number:02}_40.map"
                    for number in range(30)]
            for path in many:
                path.write_bytes(map_file.read_bytes())
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "TILES_READINESS"))
            detail = items["mmap_coverage"]["detail"]
            check(" missing_mmap=31 " in detail and detail.endswith(
                " first_missing_mmap=0001_01_02,0001_00_40,0001_01_40,"
                "0001_02_40,0001_03_40"), f"TILE_SAMPLE {detail}")
            for path in many:
                path.unlink()
            skip_sidecar = game_data / "dbc/mmap-generator-skips.txt"
            skip_sidecar.write_text("0001_01_02 no_vertices\n", encoding="utf-8")
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "TILE_SKIP_READINESS"))
            check(items["mmap_coverage"]["status"] == "pass" and
                  items["mmap_coverage"]["code"] == "OK",
                  f"TILE_SKIP_BAD {items['mmap_coverage']}")
            mmap_file.write_bytes(saved_mmap)
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "TILE_CONFLICT_READINESS"))
            check(items["mmap_coverage"]["code"] == "INCOMPLETE_TILE_COVERAGE" and
                  items["mmap_coverage"]["detail"].endswith(
                      " skip_conflicts=1 first_skip_conflict=0001_01_02"),
                  f"TILE_CONFLICT {items['mmap_coverage']}")
            mmap_file.unlink()
            skip_sidecar.write_text("0001_01_02 error_add_tile\n", encoding="utf-8")
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "TILE_BAD_SKIP_READINESS"))
            check(items["mmap_coverage"]["status"] == "fail" and
                  items["mmap_coverage"]["code"] == "MMAP_COVERAGE_SIDECAR_INVALID",
                  f"TILE_BAD_SKIP {items['mmap_coverage']}")
            skip_sidecar.write_text("0001_01_02 no_vertices\n", encoding="utf-8")
            bad_receipt = game_data / "dbc/mmap-coverage-receipt.json"
            bad_receipt.write_text("{\n", encoding="utf-8")
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "TILE_BAD_RECEIPT_READINESS"))
            check(items["mmap_coverage"]["status"] == "fail" and
                  items["mmap_coverage"]["code"] == "COVERAGE_RECEIPT_INVALID",
                  f"TILE_BAD_RECEIPT {items['mmap_coverage']}")
            bad_receipt.unlink()
            skip_sidecar.unlink()
            mmap_file.write_bytes(saved_mmap)
            print("ASSERT_OK: TILE_COVERAGE_FAIL_CLOSED", flush=True)

            wmo_sidecar = game_data / "dbc/mmap-global-wmo-map-ids.txt"
            wmo_sidecar.write_text("0034\n", encoding="utf-8")
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "WMO_NO_TREE_READINESS"))
            check(items["mmap_coverage"]["status"] == "fail" and
                  items["mmap_coverage"]["code"] == "MMAP_COVERAGE_SIDECAR_INVALID",
                  f"WMO_NO_TREE {items['mmap_coverage']}")
            wmo_tree = game_data / "vmaps/0034.vmtree"
            wmo_tree.write_bytes(b"vmtree-global")
            proc = helper_run(backend, config_path, ["readiness"], timeout=60)
            items = item_map(parse_json_stdout(proc, "WMO_TREE_READINESS"))
            check(items["mmap_coverage"]["status"] == "pass" and
                  items["mmap_coverage"]["code"] == "OK",
                  f"WMO_TREE {items['mmap_coverage']}")
            wmo_tree.unlink()
            wmo_sidecar.unlink()
            print("ASSERT_OK: WMO_DERIVATION_FAIL_CLOSED", flush=True)

            proc = helper_run(backend, config_path, ["stop", "default"], timeout=60)
            check(proc.returncode == 0,
                  f"STOP_FAILED rc={proc.returncode} err={proc.stderr[-400:]!r}")
            proc = helper_run(backend, config_path, ["status"], timeout=20)
            status = parse_json_stdout(proc, "STOPPED_STATUS")
            check(status.get("state") == "stopped" and
                  status.get("database", {}).get("state") == "stopped" and
                  exact_services(status.get("services", [])) and
                  all(not s.get("ready") for s in status.get("services", [])),
                  f"STOPPED_STATUS_BAD {status}")
            proc = helper_run(backend, config_path, ["metrics"], timeout=20)
            stopped_metrics = parse_json_stdout(proc, "STOPPED_METRICS")
            check(stopped_metrics.get("state") == "stopped" and
                  stopped_metrics.get("uptime_seconds") is None and
                  stopped_metrics.get("memory_kb") == 0 and
                  stopped_metrics.get("memory_source") == "none" and
                  stopped_metrics.get("players_online") is None and
                  stopped_metrics.get("active_bots") is None,
                  f"STOPPED_METRICS_BAD {stopped_metrics}")
            print("ASSERT_OK: STOP_AND_STATUS_STOPPED", flush=True)

            proc = helper_run(backend, config_path, ["stop", "default"], timeout=30)
            check(proc.returncode == 0, f"IDEMPOTENT_STOP_FAILED {proc.stderr!r}")
            proc = helper_run(backend, config_path, ["stop", "0"], timeout=30)
            check(proc.returncode != 0 and "CODE=INVALID_ARGUMENT" in proc.stderr,
                  f"BAD_STOP_TIMEOUT_ACCEPTED rc={proc.returncode} err={proc.stderr!r}")
            print("ASSERT_OK: STOP_IDEMPOTENT_AND_VALIDATED", flush=True)

            lock_fd = os.open(stack / "run/.backend.lock",
                              os.O_RDWR | os.O_CREAT, 0o600)
            try:
                fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                proc = helper_run(backend, config_path, ["start"], timeout=30)
                check(proc.returncode != 0 and "CODE=START_BUSY" in proc.stderr,
                      f"LOCK_CONTENTION_NOT_REPORTED rc={proc.returncode} "
                      f"err={proc.stderr!r}")
            finally:
                fcntl.flock(lock_fd, fcntl.LOCK_UN)
                os.close(lock_fd)
            print("ASSERT_OK: START_LOCK_CONTENTION", flush=True)

            blocker = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            blocker.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            blocker.bind(("127.0.0.1", auth_port))
            blocker.listen(1)
            try:
                proc = helper_run(backend, config_path, ["start"], timeout=90)
                check(proc.returncode != 0 and
                      "CODE=AUTH_PORT_IN_USE" in proc.stderr,
                      f"PORT_CONFLICT_NOT_REPORTED rc={proc.returncode} "
                      f"err={proc.stderr[-400:]!r}")
            finally:
                blocker.close()
            proc = helper_run(backend, config_path, ["start"], timeout=240)
            check(proc.returncode == 0,
                  f"START_AFTER_FAILURE_FAILED rc={proc.returncode} "
                  f"err={proc.stderr[-400:]!r}")
            proc = helper_run(backend, config_path, ["stop", "default"], timeout=60)
            check(proc.returncode == 0, f"CLEANUP_STOP_FAILED {proc.stderr!r}")
            print("ASSERT_OK: START_FAILURE_PROPAGATION_AND_RECOVERY", flush=True)

            state_dir = stack / "state"
            state_dir.mkdir()
            state_dir.chmod(0o700)
            recovery_values = dict(config_values)
            recovery_values["state_dir"] = state_dir
            recovery_cfg = root / "recovery.conf"
            write_backend_config(recovery_cfg, recovery_values)
            orphan_values = dict(recovery_values)
            orphan_values["mariadbd"] = guard_bins["db"]
            orphan_values["authserver"] = guard_bins["auth"]
            orphan_values["worldserver"] = guard_bins["world"]
            orphan_cfg = root / "orphan-recovery.conf"
            write_backend_config(orphan_cfg, orphan_values)
            state_path = stack / "run/runtime.state"

            dead_sup = dead_process_identity()
            dead_children = {key: dead_process_identity()
                             for key in ("db", "auth", "world")}
            initial_old_preview = recovery_state(
                dead_sup, dead_children,
                extra={"stop_reason": "none", "restart_blocked": "0"})
            write_runtime_state(state_path, initial_old_preview)
            proc = helper_run(backend, recovery_cfg, ["status"], timeout=20)
            status = parse_json_stdout(proc, "COLD_LOST_STATUS")
            check(status.get("state") == "degraded" and
                  status.get("failure_class") == "identity_lost" and
                  status.get("identity") == "dead" and
                  status.get("identity_verified") is False and
                  status.get("recovery_safe") is True and
                  status.get("persisted_state") == "running" and
                  status.get("last_error") == "SUPERVISOR_IDENTITY_DEAD" and
                  status.get("last_good", {}).get("state") == "running",
                  f"COLD_LOST_STATUS_BAD {status}")
            proc = helper_run(backend, recovery_cfg, ["start"], timeout=240)
            check(proc.returncode == 0,
                  f"COLD_RECOVERY_START_FAILED rc={proc.returncode} "
                  f"out={proc.stdout[-300:]!r} err={proc.stderr[-400:]!r}")
            recovered = rt.parse_kv(state_path)
            check(recovered.get("state") == "running" and
                  recovered.get("supervisor_pid") != str(dead_sup[0]) and
                  recovered.get("listener_verify_token") and
                  int(recovered.get("supervisor_pid", "0")) > 0,
                  f"COLD_RECOVERY_STATE_BAD {recovered}")
            sup_proc = helper_run(backend, recovery_cfg, ["status"], timeout=20)
            status = parse_json_stdout(sup_proc, "COLD_RECOVERED_STATUS")
            check(status.get("state") == "running" and
                  status.get("identity_verified") is True and
                  status.get("failure_class") == "none" and
                  status.get("persisted_state") == "running",
                  f"COLD_RECOVERED_STATUS_BAD {status}")
            proc = helper_run(backend, recovery_cfg, ["stop", "default"], timeout=60)
            check(proc.returncode == 0, f"COLD_RECOVERY_STOP_FAILED {proc.stderr!r}")
            print("ASSERT_OK: COLD_IDENTITY_LOST_OLD_PREVIEW_RECOVERY", flush=True)

            malformed = recovery_state(dead_sup, dead_children)
            malformed["auth_start"] = "0"
            expect_recovery_failure(
                backend, recovery_cfg, state_path, malformed,
                "RECOVERY_NOT_SAFE", "MALFORMED_CHILD")
            print("ASSERT_OK: COLD_RECOVERY_MALFORMED_CHILD_REJECTED", flush=True)

            missing_db = recovery_state(dead_sup, dead_children)
            missing_db["db_pid"] = ""
            missing_db["db_start"] = ""
            expect_recovery_failure(
                backend, recovery_cfg, state_path, missing_db,
                "RECOVERY_NOT_SAFE", "MISSING_RUNNING_DB_RECORD")
            print("ASSERT_OK: COLD_RECOVERY_REQUIRES_RUNNING_CHILD_RECORDS",
                  flush=True)

            socket_path = stack / "run/db.sock"
            live_db = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                live_db.bind(str(socket_path))
                live_db.listen(1)
                expect_recovery_failure(
                    backend, recovery_cfg, state_path,
                    recovery_state(dead_sup, dead_children),
                    "RECOVERY_DB_IN_USE", "UNTRACKED_DB_SOCKET")
            finally:
                live_db.close()
                try:
                    socket_path.unlink()
                except FileNotFoundError:
                    pass
            print("ASSERT_OK: COLD_RECOVERY_UNTRACKED_DB_SOCKET_BLOCKED",
                  flush=True)

            explicit_state = recovery_state(dead_sup, dead_children)
            state_dir_auto = stack / "state/manual-stop"
            state_dir_auto.write_text(
                "format=loa-manual-stop/v1\nstop=manual\n", encoding="utf-8")
            state_dir_auto.chmod(0o600)
            derived_cfg = root / "recovery-derived.conf"
            write_backend_config(derived_cfg, config_values)
            try:
                expect_recovery_failure(
                    backend, derived_cfg, state_path, explicit_state,
                    "RECOVERY_MANUAL_STOP", "DERIVED_STATE_DIR_MANUAL_STOP")
            finally:
                state_dir_auto.unlink(missing_ok=True)
            print("ASSERT_OK: COLD_RECOVERY_DERIVED_STATE_DIR_MANUAL_STOP",
                  flush=True)

            runtime_base_args = [
                str(runtime_bin), "run",
                "--config-dir", str(stack / "config"),
                "--db-data-dir", str(stack / "dbdata"),
                "--run-dir", str(stack / "run"),
                "--log-dir", str(stack / "log"),
                "--game-data-dir", str(game_data),
                "--game-manifest", str(manifest_path),
                "--socket", str(stack / "run/db.sock"),
                "--mariadbd", str(DEFAULT_ENGINE),
                "--authserver", str(auth_bin),
                "--worldserver", str(world_bin),
                "--auth-port", str(auth_port),
                "--world-port", str(world_port),
                "--startup-timeout", "10",
                "--shutdown-timeout", "5",
                "--restart-attempts", "0",
                "--restart-backoff", "1",
            ]
            stale_orphan = subprocess.Popen(["sleep", "60"])
            try:
                stale_start = rt.proc_start(stale_orphan.pid)
                check(stale_start is not None, "RUNTIME_GEN_ORPHAN_START")
                stale_children = dict(dead_children)
                stale_children["auth"] = (stale_orphan.pid, stale_start)
                stale_state = recovery_state(dead_sup, stale_children)
                write_runtime_state(state_path, stale_state)
                proc = rt.run_capture(
                    runtime_base_args + [
                        "--state-dir", str(state_dir),
                        "--expected-generation", "wrong-generation",
                    ], timeout=30)
                check(proc.returncode != 0 and
                      "code=RECOVERY_GENERATION_CHANGED" in proc.stderr,
                      f"RUNTIME_EXPECTED_GENERATION_NOT_REJECTED "
                      f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
                check(stale_orphan.poll() is None,
                      "RUNTIME_GENERATION_MISMATCH_SIGNALED_ORPHAN")
                after = rt.parse_kv(state_path)
                check(after.get("supervisor_start") == dead_sup[1],
                      "RUNTIME_GENERATION_MISMATCH_MUTATED_STATE")
            finally:
                if stale_orphan.poll() is None:
                    stale_orphan.kill()
                    stale_orphan.wait(timeout=5)
            state_dir_auto.write_text(
                "format=loa-manual-stop/v1\nstop=manual\n", encoding="utf-8")
            state_dir_auto.chmod(0o600)
            try:
                write_runtime_state(
                    state_path, recovery_state(dead_sup, dead_children))
                proc = rt.run_capture(
                    runtime_base_args + ["--state-dir", str(state_dir)],
                    timeout=30)
                check(proc.returncode != 0 and
                      "code=RECOVERY_MANUAL_STOP" in proc.stderr,
                      f"RUNTIME_MANUAL_STOP_NOT_REJECTED rc={proc.returncode} "
                      f"err={proc.stderr[-300:]!r}")
            finally:
                state_dir_auto.unlink(missing_ok=True)
            print("ASSERT_OK: RUNTIME_RECHECKS_EXPECTED_GENERATION_AND_MANUAL_STOP",
                  flush=True)

            pending = recovery_state(dead_sup, dead_children, raw_state="starting")
            expect_recovery_failure(
                backend, recovery_cfg, state_path, pending,
                "RECOVERY_PENDING_ACTION", "PENDING_STARTING")
            pending = recovery_state(dead_sup, dead_children, raw_state="stopping")
            expect_recovery_failure(
                backend, recovery_cfg, state_path, pending,
                "RECOVERY_PENDING_ACTION", "PENDING_STOPPING")
            print("ASSERT_OK: COLD_RECOVERY_PENDING_ACTION_BLOCKED", flush=True)

            boot_path = Path("/proc/sys/kernel/random/boot_id")
            current_boot = boot_path.read_text(encoding="utf-8").strip()
            later_boot = "00000000-0000-0000-0000-000000000000"
            if later_boot == current_boot:
                later_boot = "ffffffff-ffff-ffff-ffff-ffffffffffff"
            pending_marker = state_dir / "pending-boot"
            try:
                same_boot_state = recovery_state(
                    dead_sup, dead_children, raw_state="starting",
                    extra={"boot_id": current_boot})
                expect_recovery_failure(
                    backend, recovery_cfg, state_path, same_boot_state,
                    "RECOVERY_PENDING_ACTION", "PENDING_SAME_BOOT_DEFAULT")
                # On request it starts again without a device restart, once
                # nothing of the interrupted run is left.
                nothing_recorded = {"boot_id": current_boot}
                for role in ("db", "auth", "world"):
                    nothing_recorded.update({role + "_state": "spawning",
                                             role + "_pid": "",
                                             role + "_start": ""})
                for label, values in (
                        ("RECORDED", same_boot_state),
                        ("SPAWNING", recovery_state(
                            dead_sup, dead_children, raw_state="stopping",
                            extra=nothing_recorded))):
                    write_runtime_state(state_path, values)
                    proc = helper_run(backend, recovery_cfg,
                                      ["start", "explicit"], timeout=240)
                    check(proc.returncode == 0,
                          f"PENDING_SAME_BOOT_{label}_WRONG "
                          f"rc={proc.returncode} err={proc.stderr[-400:]!r}")
                    check(rt.parse_kv(state_path).get("state") == "running",
                          f"PENDING_SAME_BOOT_{label}_NOT_RUNNING")
                    proc = helper_run(backend, recovery_cfg,
                                      ["stop", "default"], timeout=60)
                    check(proc.returncode == 0,
                          f"PENDING_SAME_BOOT_{label}_STOP {proc.stderr!r}")

                legacy_pending = recovery_state(
                    dead_sup, dead_children, raw_state="starting",
                    extra={"boot_id": ""})
                write_runtime_state(state_path, legacy_pending)
                proc = helper_run(backend, recovery_cfg,
                                  ["start", "explicit"], timeout=60)
                check(proc.returncode != 0 and
                      "CODE=RECOVERY_PENDING_ACTION" in proc.stderr,
                      f"PENDING_LEGACY_MARKER_WRONG rc={proc.returncode} "
                      f"err={proc.stderr[-400:]!r}")
                marker_text = pending_marker.read_text(encoding="utf-8")
                marker = {}
                for line in marker_text.splitlines():
                    if "=" in line:
                        key, value = line.split("=", 1)
                        marker[key] = value
                generation = marker.get("generation", "")
                check(marker.get("format") == "loa-pending-boot/v1" and
                      marker.get("boot_id") == current_boot and
                      "|" in generation,
                      f"PENDING_LEGACY_MARKER_BAD {marker_text!r}")
                pending_marker.write_text(
                    "format=loa-pending-boot/v1\n"
                    f"boot_id={later_boot}\n"
                    f"generation={generation}\n", encoding="utf-8")
                pending_marker.chmod(0o600)
                proc = helper_run(backend, recovery_cfg,
                                  ["start", "explicit"], timeout=240)
                check(proc.returncode == 0,
                      f"PENDING_LEGACY_LATER_BOOT_WRONG rc={proc.returncode} "
                      f"out={proc.stdout[-300:]!r} err={proc.stderr[-400:]!r}")
                proc = helper_run(backend, recovery_cfg,
                                  ["stop", "default"], timeout=60)
                check(proc.returncode == 0,
                      f"PENDING_LEGACY_STOP_WRONG {proc.stderr[-300:]!r}")

                later_state = recovery_state(
                    dead_sup, dead_children, raw_state="stopping",
                    extra={"boot_id": later_boot})
                write_runtime_state(state_path, later_state)
                proc = helper_run(backend, recovery_cfg,
                                  ["start", "explicit"], timeout=240)
                check(proc.returncode == 0,
                      f"PENDING_LATER_BOOT_WRONG rc={proc.returncode} "
                      f"out={proc.stdout[-300:]!r} err={proc.stderr[-400:]!r}")
                proc = helper_run(backend, recovery_cfg,
                                  ["stop", "default"], timeout=60)
                check(proc.returncode == 0,
                      f"PENDING_LATER_BOOT_STOP_WRONG {proc.stderr[-300:]!r}")

                spawning = recovery_state(
                    dead_sup, dead_children, raw_state="starting",
                    extra={"boot_id": later_boot,
                           "db_state": "spawning", "db_pid": "",
                           "db_start": "", "auth_state": "stopped",
                           "auth_pid": "", "auth_start": "",
                           "world_state": "stopped", "world_pid": "",
                           "world_start": ""})
                write_runtime_state(state_path, spawning)
                proc = helper_run(backend, recovery_cfg,
                                  ["start", "explicit"], timeout=240)
                check(proc.returncode == 0,
                      f"PENDING_SPAWNING_LATER_BOOT_WRONG rc={proc.returncode} "
                      f"out={proc.stdout[-300:]!r} err={proc.stderr[-400:]!r}")
                proc = helper_run(backend, recovery_cfg,
                                  ["stop", "default"], timeout=60)
                check(proc.returncode == 0,
                      f"PENDING_SPAWNING_STOP_WRONG {proc.stderr[-300:]!r}")
                print("ASSERT_OK: COLD_RECOVERY_PENDING_BOOT_GATED", flush=True)
            finally:
                pending_marker.unlink(missing_ok=True)

            manual_stop = state_dir / "manual-stop"
            manual_stop.write_text(
                "format=loa-manual-stop/v1\nstop=manual\n", encoding="utf-8")
            manual_stop.chmod(0o600)
            try:
                expect_recovery_failure(
                    backend, recovery_cfg, state_path,
                    recovery_state(dead_sup, dead_children),
                    "RECOVERY_MANUAL_STOP", "MANUAL_STOP")
            finally:
                manual_stop.unlink(missing_ok=True)
            print("ASSERT_OK: COLD_RECOVERY_MANUAL_STOP_BLOCKED", flush=True)

            lock_path = stack / "run/.runtime.lock"
            lock_fd = os.open(lock_path, os.O_RDWR | os.O_CREAT | os.O_CLOEXEC, 0o600)
            try:
                fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                expect_recovery_failure(
                    backend, recovery_cfg, state_path,
                    recovery_state(dead_sup, dead_children),
                    "RUNTIME_LOCKED", "LIVE_RUNTIME_LOCK")
            finally:
                fcntl.flock(lock_fd, fcntl.LOCK_UN)
                os.close(lock_fd)
            print("ASSERT_OK: COLD_RECOVERY_RUNTIME_LOCK_BLOCKED", flush=True)

            blocker = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            blocker.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            blocker.bind(("127.0.0.1", auth_port))
            blocker.listen(1)
            try:
                expect_recovery_failure(
                    backend, recovery_cfg, state_path,
                    recovery_state(dead_sup, dead_children),
                    "AUTH_PORT_IN_USE", "COLD_RECOVERY_PORT")
            finally:
                blocker.close()
            print("ASSERT_OK: COLD_RECOVERY_PORT_CONFLICT_BLOCKED", flush=True)

            reused = subprocess.Popen(["sleep", "60"])
            try:
                reused_start = rt.proc_start(reused.pid)
                check(reused_start is not None, "REUSED_PID_START_MISSING")
                reused_state = recovery_state(dead_sup, dead_children)
                reused_state["auth_pid"] = str(reused.pid)
                reused_state["auth_start"] = str(int(reused_start) + 1)
                write_runtime_state(state_path, reused_state)
                proc = helper_run(backend, recovery_cfg, ["start"], timeout=240)
                check(proc.returncode == 0,
                      f"REUSED_PID_START_FAILED rc={proc.returncode} "
                      f"err={proc.stderr[-400:]!r}")
                check(reused.poll() is None, "REUSED_PID_SIGNALED")
                proc = helper_run(backend, recovery_cfg, ["stop", "default"], timeout=60)
                check(proc.returncode == 0, f"REUSED_PID_STOP_FAILED {proc.stderr!r}")
                check(reused.poll() is None, "REUSED_PID_SIGNALED_AFTER_STOP")
            finally:
                if reused.poll() is None:
                    reused.kill()
                    reused.wait(timeout=5)
            print("ASSERT_OK: COLD_RECOVERY_REUSED_PID_LEFT_ALONE", flush=True)

            orphans = {}
            try:
                child_ids = {}
                for key in ("db", "auth", "world"):
                    orphan, orphan_start = rt.spawn_guard_actor(
                        root, guard_bins[key], key, mode="exit")
                    orphans[key] = orphan
                    child_ids[key] = (orphan.pid, orphan_start)
                write_runtime_state(
                    state_path, recovery_state(dead_sup, child_ids))
                proc = helper_run(backend, orphan_cfg, ["prepare"], timeout=120)
                check(proc.returncode == 0 and
                      "COMPANION_PREPARE_STOPPED" in proc.stdout,
                      f"ORPHAN_RECOVERY_FAILED rc={proc.returncode} "
                      f"err={proc.stderr[-400:]!r}")
                for key, orphan in orphans.items():
                    try:
                        orphan.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        raise rt.CheckFailure(f"MATCHING_ORPHAN_ALIVE_{key}")
                proc = helper_run(backend, recovery_cfg, ["start"], timeout=240)
                check(proc.returncode == 0,
                      f"ORPHAN_START_FAILED rc={proc.returncode} "
                      f"err={proc.stderr[-400:]!r}")
                proc = helper_run(backend, recovery_cfg, ["stop", "default"], timeout=60)
                check(proc.returncode == 0, f"ORPHAN_STOP_FAILED {proc.stderr!r}")
            finally:
                for orphan in orphans.values():
                    if orphan.poll() is None:
                        orphan.kill()
                        orphan.wait(timeout=5)
            print("ASSERT_OK: COLD_RECOVERY_TERMINATES_MATCHING_ORPHANS", flush=True)

            write_runtime_state(state_path, recovery_state(dead_sup, dead_children))
            race_env = os.environ.copy()
            race_env["COMPANION_BACKEND_CONFIG"] = str(recovery_cfg)
            race_env["FAKE_WORLD_START_DELAY"] = "4"
            first = subprocess.Popen(
                [str(backend), "start"], stdout=subprocess.PIPE,
                stderr=subprocess.PIPE, text=True, env=race_env)
            try:
                time.sleep(0.7)
                second = helper_run(backend, recovery_cfg, ["start"], timeout=30)
                check(second.returncode != 0 and
                      "CODE=START_BUSY" in second.stderr,
                      f"CONCURRENT_RECOVERY_NOT_BUSY rc={second.returncode} "
                      f"err={second.stderr[-300:]!r}")
                first_out, first_err = first.communicate(timeout=240)
                check(first.returncode == 0,
                      f"CONCURRENT_RECOVERY_WINNER_FAILED rc={first.returncode} "
                      f"out={first_out[-200:]!r} err={first_err[-400:]!r}")
                state = rt.parse_kv(state_path)
                check(state.get("state") == "running" and
                      state.get("supervisor_pid") and
                      state.get("supervisor_pid") != str(dead_sup[0]),
                      f"CONCURRENT_RECOVERY_STATE_BAD {state}")
            finally:
                if first.poll() is None:
                    first.kill()
                    first.wait(timeout=5)
            proc = helper_run(backend, recovery_cfg, ["stop", "default"], timeout=60)
            check(proc.returncode == 0, f"CONCURRENT_STOP_FAILED {proc.stderr!r}")
            print("ASSERT_OK: COLD_RECOVERY_CONCURRENT_START_SINGLE_SUPERVISOR",
                  flush=True)

            for cycle in range(10):
                proc = helper_run(backend, config_path, ["start"], timeout=240)
                check(proc.returncode == 0,
                      f"RESTART_CYCLE_START_FAILED cycle={cycle} "
                      f"err={proc.stderr[-300:]!r}")
                proc = helper_run(backend, config_path, ["status"], timeout=20)
                status = parse_json_stdout(proc, f"RESTART_STATUS_{cycle}")
                raw_services = status.get("services", [])
                services = {s.get("name"): s for s in raw_services}
                check(status.get("state") == "running" and
                      status.get("identity") == "verified" and
                      status.get("identity_verified") is True and
                      status.get("telemetry", {}).get("state") == "fresh" and
                      exact_services(raw_services) and
                      all(s.get("ready") is True for s in services.values()),
                      f"RESTART_CYCLE_STATUS_BAD cycle={cycle} status={status}")
                proc = helper_run(backend, config_path, ["stop", "default"],
                                  timeout=60)
                check(proc.returncode == 0,
                      f"RESTART_CYCLE_STOP_FAILED cycle={cycle} "
                      f"err={proc.stderr[-300:]!r}")
                proc = helper_run(backend, config_path, ["status"], timeout=20)
                status = parse_json_stdout(proc, f"RESTART_STOP_STATUS_{cycle}")
                check(status.get("state") == "stopped",
                      f"RESTART_CYCLE_NOT_STOPPED cycle={cycle} status={status}")
            print("ASSERT_OK: TEN_CLEAN_RESTART_CYCLES", flush=True)

            def make_stale_socket(path):
                stale = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                try:
                    stale.bind(str(path))
                    stale.listen(1)
                finally:
                    stale.close()
                check(path.exists() and stat.S_ISSOCK(path.lstat().st_mode),
                      f"STALE_SOCKET_FIXTURE_MISSING {path}")

            def expect_prepare_failure(values, code, label, args=None,
                                       detail=None):
                write_runtime_state(state_path, values)
                before = socket_path.lstat() if socket_path.exists() else None
                proc = helper_run(backend, recovery_cfg,
                                  args or ["prepare"], timeout=60)
                check(proc.returncode != 0 and f"CODE={code}" in proc.stderr and
                      (detail is None or
                       f"DETAIL={detail}" in proc.stderr),
                      f"{label}_WRONG rc={proc.returncode} "
                      f"err={proc.stderr[-400:]!r}")
                after = socket_path.lstat() if socket_path.exists() else None
                if before is not None:
                    check(after is not None and
                          (after.st_dev, after.st_ino, after.st_mode) ==
                          (before.st_dev, before.st_ino, before.st_mode),
                          f"{label}_MUTATED_SOCKET before={before} after={after}")
                elif after is not None:
                    raise rt.CheckFailure(f"{label}_CREATED_SOCKET {after}")
                state_after = rt.parse_kv(state_path)
                check(state_after.get("supervisor_pid") ==
                      str(values["supervisor_pid"]) and
                      state_after.get("supervisor_start") ==
                      values["supervisor_start"],
                      f"{label}_MUTATED_STATE {state_after}")

            socket_path = stack / "run/db.sock"
            config_snapshot = {
                p: p.read_bytes() for p in (
                    config_path,
                    stack / "config/authserver.conf",
                    stack / "config/worldserver.conf",
                    stack / "config/backend.conf",
                ) if p.exists()
            }
            db_marker = stack / "dbdata/.loa-init-complete"
            marker_before = db_marker.read_bytes() if db_marker.exists() else None

            socket_path.unlink(missing_ok=True)
            make_stale_socket(socket_path)
            write_runtime_state(state_path,
                                recovery_state(dead_sup, dead_children))
            proc = helper_run(backend, recovery_cfg, ["prepare"], timeout=60)
            check(proc.returncode == 0 and
                  "COMPANION_PREPARE_STOPPED" in proc.stdout and
                  not socket_path.exists(),
                  f"PREPARE_STALE_SOCKET_FAILED rc={proc.returncode} "
                  f"out={proc.stdout[-300:]!r} err={proc.stderr[-400:]!r}")
            proc = helper_run(backend, recovery_cfg, ["start"], timeout=240)
            check(proc.returncode == 0,
                  f"PREPARE_THEN_START_FAILED rc={proc.returncode} "
                  f"err={proc.stderr[-400:]!r}")
            proc = helper_run(backend, recovery_cfg, ["prepare"], timeout=30)
            check(proc.returncode == 0 and
                  "COMPANION_PREPARE_RUNNING" in proc.stdout,
                  f"PREPARE_RUNNING_FAILED rc={proc.returncode} "
                  f"out={proc.stdout[-300:]!r} err={proc.stderr[-300:]!r}")
            proc = helper_run(backend, recovery_cfg, ["stop", "default"],
                              timeout=60)
            check(proc.returncode == 0, f"PREPARE_STOP_FAILED {proc.stderr!r}")
            for path, content in config_snapshot.items():
                check(path.read_bytes() == content,
                      f"PREPARE_MUTATED_CONFIG {path}")
            if marker_before is not None:
                check(db_marker.read_bytes() == marker_before,
                      "PREPARE_MUTATED_DB_MARKER")
            print("ASSERT_OK: PREPARE_CLEANS_STALE_SOCKET_THEN_START", flush=True)

            socket_path.unlink(missing_ok=True)
            write_runtime_state(state_path,
                                recovery_state(dead_sup, dead_children))
            socket_path.unlink(missing_ok=True)
            proc = helper_run(backend, recovery_cfg, ["prepare"], timeout=30)
            check(proc.returncode == 0 and
                  "COMPANION_PREPARE_STOPPED" in proc.stdout,
                  f"PREPARE_STOPPED_STATE_FAILED rc={proc.returncode} "
                  f"out={proc.stdout[-300:]!r} err={proc.stderr[-300:]!r}")
            socket_path.unlink(missing_ok=True)
            make_stale_socket(socket_path)
            write_runtime_state(state_path, {
                "state": "stopped",
                "db_state": "stopped",
                "auth_state": "stopped",
                "world_state": "stopped",
            })
            proc = helper_run(backend, recovery_cfg, ["prepare"], timeout=30)
            check(proc.returncode == 0 and
                  "COMPANION_PREPARE_STOPPED" in proc.stdout and
                  not socket_path.exists(),
                  f"PREPARE_CLEAN_STOPPED_WITH_SOCKET_FAILED "
                  f"rc={proc.returncode} out={proc.stdout[-300:]!r} "
                  f"err={proc.stderr[-300:]!r}")
            print("ASSERT_OK: PREPARE_HANDLES_STOPPED_SESSION", flush=True)

            live = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                live.bind(str(socket_path))
                live.listen(1)
                expect_prepare_failure(
                    recovery_state(dead_sup, dead_children),
                    "RECOVERY_DB_IN_USE", "PREPARE_LIVE_LISTENER")
            finally:
                live.close()
                socket_path.unlink(missing_ok=True)
            print("ASSERT_OK: PREPARE_REFUSES_LIVE_LISTENER", flush=True)

            bound = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                bound.bind(str(socket_path))
                expect_prepare_failure(
                    recovery_state(dead_sup, dead_children),
                    "RECOVERY_DB_IN_USE", "PREPARE_BOUND_NOT_LISTENING")
            finally:
                bound.close()
                socket_path.unlink(missing_ok=True)
            print("ASSERT_OK: PREPARE_REFUSES_LIVE_BOUND_SOCKET", flush=True)

            for kind, setup, cleanup in (
                ("FILE", lambda: socket_path.write_bytes(b"not-a-socket"),
                 lambda: socket_path.unlink(missing_ok=True)),
                ("DIR", lambda: socket_path.mkdir(),
                 lambda: socket_path.rmdir()),
                ("SYMLINK", lambda: socket_path.symlink_to(
                    stack / "config/backend.conf"),
                 lambda: socket_path.unlink(missing_ok=True)),
                ("FIFO", lambda: os.mkfifo(socket_path),
                 lambda: socket_path.unlink(missing_ok=True)),
            ):
                setup()
                try:
                    expect_prepare_failure(
                        recovery_state(dead_sup, dead_children),
                        "SOCKET_TYPE_UNSAFE", f"PREPARE_{kind}")
                finally:
                    cleanup()
            print("ASSERT_OK: PREPARE_REFUSES_UNEXPECTED_OBJECT_TYPES", flush=True)

            make_stale_socket(socket_path)
            run_dir = stack / "run"
            run_dir.chmod(0o755)
            try:
                expect_prepare_failure(
                    recovery_state(dead_sup, dead_children),
                    "RUN_DIR_UNSAFE", "PREPARE_UNSAFE_SOCKET_PARENT",
                    detail="stage=prepare_run_dir_mode")
            finally:
                run_dir.chmod(0o700)
                socket_path.unlink(missing_ok=True)
            print("ASSERT_OK: PREPARE_REQUIRES_PRIVATE_SOCKET_PARENT",
                  flush=True)

            make_stale_socket(socket_path)
            runtime_lock = stack / "run/.runtime.lock"
            runtime_lock.write_text("stale-unlocked-lock\n", encoding="utf-8")
            runtime_lock.chmod(0o600)
            proc = helper_run(backend, recovery_cfg, ["prepare"], timeout=30)
            check(proc.returncode == 0 and
                  "COMPANION_PREPARE_STOPPED" in proc.stdout and
                  not socket_path.exists(),
                  f"PREPARE_STALE_UNLOCKED_LOCK_FAILED "
                  f"rc={proc.returncode} out={proc.stdout[-300:]!r} "
                  f"err={proc.stderr[-300:]!r}")
            print("ASSERT_OK: PREPARE_ACCEPTS_STALE_UNLOCKED_LOCK", flush=True)

            make_stale_socket(socket_path)
            lock_fd = os.open(runtime_lock,
                              os.O_RDWR | os.O_CREAT | os.O_CLOEXEC, 0o600)
            try:
                fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                expect_prepare_failure(
                    recovery_state(dead_sup, dead_children),
                    "RUNTIME_LOCKED", "PREPARE_STALE_LOCK_HELD")
            finally:
                fcntl.flock(lock_fd, fcntl.LOCK_UN)
                os.close(lock_fd)
            socket_path.unlink(missing_ok=True)
            print("ASSERT_OK: PREPARE_REQUIRES_RUNTIME_LOCK", flush=True)

            make_stale_socket(socket_path)
            pending_stop = recovery_state(dead_sup, dead_children,
                                          raw_state="stopping")
            try:
                expect_prepare_failure(
                    pending_stop, "RECOVERY_PENDING_ACTION",
                    "PREPARE_PENDING_STOP")
                expect_prepare_failure(
                    dict(pending_stop, boot_id=""), "RECOVERY_PENDING_ACTION",
                    "PREPARE_PENDING_STOP_NO_BOOT",
                    args=["prepare", "explicit"])
            finally:
                (state_dir / "pending-boot").unlink(missing_ok=True)
                socket_path.unlink(missing_ok=True)
            print("ASSERT_OK: PREPARE_BLOCKS_PENDING_STOP", flush=True)

            # Same boot, no PID on record: a server that did start is found by
            # its binary and left alone; with a PID on record it is ended.
            spawning = {}
            for role in ("db", "auth", "world"):
                spawning.update({role + "_state": "spawning",
                                 role + "_pid": "", role + "_start": ""})
            for role, code in (("db", "RECOVERY_DB_IN_USE"),
                               ("auth", "RECOVERY_ORPHAN_ALIVE"),
                               ("world", "RECOVERY_ORPHAN_ALIVE")):
                left, left_start = rt.spawn_guard_actor(
                    root, guard_bins[role], role, mode="exit")
                try:
                    for command in (["prepare", "explicit"],
                                    ["start", "explicit"]):
                        write_runtime_state(state_path, recovery_state(
                            dead_sup, dead_children, raw_state="starting",
                            extra=spawning))
                        proc = helper_run(backend, orphan_cfg, command,
                                          timeout=60)
                        check(proc.returncode != 0 and
                              f"CODE={code}" in proc.stderr and
                              left.poll() is None,
                              f"PENDING_UNRECORDED_{role} {command} "
                              f"{proc.stderr[-300:]!r}")
                    recorded = dict(spawning)
                    recorded.update({role + "_pid": str(left.pid),
                                     role + "_start": left_start})
                    write_runtime_state(state_path, recovery_state(
                        dead_sup, dead_children, raw_state="starting",
                        extra=recorded))
                    proc = helper_run(backend, orphan_cfg, ["prepare"],
                                      timeout=60)
                    check(proc.returncode != 0 and left.poll() is None and
                          "CODE=RECOVERY_PENDING_ACTION" in proc.stderr,
                          f"PENDING_RECORDED_DEFAULT_{role} "
                          f"{proc.stderr[-300:]!r}")
                    proc = helper_run(backend, orphan_cfg,
                                      ["prepare", "explicit"], timeout=60)
                    check(proc.returncode == 0 and
                          "COMPANION_PREPARE_STOPPED" in proc.stdout,
                          f"PENDING_RECORDED_{role} {proc.stderr[-300:]!r}")
                    left.wait(timeout=10)
                finally:
                    if left.poll() is None:
                        left.kill()
                        left.wait(timeout=5)
            # What a child that has not executed its binary yet looks like.
            lock_fd = os.open(runtime_lock,
                              os.O_RDWR | os.O_CREAT | os.O_CLOEXEC, 0o600)
            try:
                fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                for command in (["prepare", "explicit"], ["start", "explicit"]):
                    expect_prepare_failure(
                        recovery_state(dead_sup, dead_children,
                                       raw_state="starting", extra=spawning),
                        "RUNTIME_LOCKED", "PENDING_LOCK_HELD", args=command)
            finally:
                os.close(lock_fd)
            print("ASSERT_OK: PENDING_SAME_BOOT_NEEDS_PROVEN_ABSENCE",
                  flush=True)

            orphan, orphan_start = rt.spawn_guard_actor(
                root, guard_bins["db"], "db", mode="exit")
            try:
                orphan_children = dict(dead_children)
                orphan_children["db"] = (orphan.pid, orphan_start)
                make_stale_socket(socket_path)
                write_runtime_state(
                    state_path,
                    recovery_state(dead_sup, orphan_children))
                proc = helper_run(backend, orphan_cfg, ["prepare"],
                                  timeout=60)
                check(proc.returncode == 0 and
                      "COMPANION_PREPARE_STOPPED" in proc.stdout and
                      not socket_path.exists(),
                      f"PREPARE_ORPHAN_FAILED rc={proc.returncode} "
                      f"out={proc.stdout[-300:]!r} err={proc.stderr[-400:]!r}")
                orphan.wait(timeout=10)
                check(orphan.poll() is not None,
                      "PREPARE_ORPHAN_STILL_ALIVE")
            finally:
                if orphan.poll() is None:
                    orphan.kill()
                    orphan.wait(timeout=5)
                socket_path.unlink(missing_ok=True)
            print("ASSERT_OK: PREPARE_TERMINATES_VERIFIED_ORPHAN", flush=True)

            lease_path = stack / "run/.mariadb.lease"
            net_blocker = build_proc_net_blocker(root)
            net_env = {"LD_PRELOAD": str(net_blocker)}
            lease_path.unlink(missing_ok=True)
            socket_path.unlink(missing_ok=True)
            make_stale_socket(socket_path)
            write_runtime_state(state_path,
                                recovery_state(dead_sup, dead_children))
            proc = helper_run(backend, recovery_cfg, ["prepare"], timeout=60,
                              env=net_env)
            check(proc.returncode == 0 and
                  "COMPANION_PREPARE_STOPPED" in proc.stdout and
                  not socket_path.exists(),
                  f"PREPARE_LEGACY_BLOCKED_SOCKET_FAILED rc={proc.returncode} "
                  f"out={proc.stdout[-300:]!r} err={proc.stderr[-400:]!r}")
            print("ASSERT_OK: PREPARE_LEGACY_BLOCKED_PROC_SOCKET_CLEANED",
                  flush=True)

            lease_path.unlink(missing_ok=True)
            socket_path.unlink(missing_ok=True)
            live = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                live.bind(str(socket_path))
                live.listen(1)
                write_runtime_state(state_path,
                                    recovery_state(dead_sup, dead_children))
                proc = helper_run(backend, recovery_cfg, ["prepare"],
                                  timeout=60, env=net_env)
                check(proc.returncode != 0 and
                      "CODE=RECOVERY_DB_IN_USE" in proc.stderr and
                      "DETAIL=stage=socket_probe_connect" in proc.stderr and
                      socket_path.exists(),
                      f"PREPARE_LEGACY_BLOCKED_LIVE_FAILED "
                      f"rc={proc.returncode} err={proc.stderr[-400:]!r}")
            finally:
                live.close()
                socket_path.unlink(missing_ok=True)
            print("ASSERT_OK: PREPARE_LEGACY_BLOCKED_REFUSES_LIVE_LISTENER",
                  flush=True)

            lease_path.unlink(missing_ok=True)
            make_stale_socket(socket_path)
            proc_blocker = build_proc_net_blocker(root, block_proc_dir=True)
            proc = helper_run(backend, recovery_cfg, ["prepare"], timeout=60,
                              env={"LD_PRELOAD": str(proc_blocker)})
            check(proc.returncode != 0 and
                  "CODE=SOCKET_STATE_AMBIGUOUS" in proc.stderr and
                  "DETAIL=stage=proc_open" in proc.stderr and
                  "errno=EACCES" in proc.stderr and
                  socket_path.exists(),
                  f"PREPARE_AMBIGUOUS_PROC_NOT_REJECTED "
                  f"rc={proc.returncode} err={proc.stderr[-400:]!r}")
            socket_path.unlink(missing_ok=True)
            lease_path.write_bytes(b"")
            lease_path.chmod(0o600)
            print("ASSERT_OK: PREPARE_AMBIGUOUS_BLOCKED_PROC_PRESERVES_SOCKET",
                  flush=True)

            def proc_start_time(pid):
                stat_text = Path(f"/proc/{pid}/stat").read_text()
                fields = stat_text[stat_text.rfind(")") + 2:].split()
                return fields[19]

            actor_ready_seq = [0]

            def spawn_actor(role, order="", mode="exit", marker="", sleep_s=0.0):
                actor_ready_seq[0] += 1
                ready = root / f"review-actor-{actor_ready_seq[0]}-{role}.ready"
                proc = subprocess.Popen([
                    str(guard_bins[role]), role,
                    order or "-", mode, marker or "-", str(sleep_s),
                    str(ready),
                ])
                deadline = time.time() + 5
                while time.time() < deadline and not ready.exists():
                    check(proc.poll() is None,
                          f"REVIEW_ACTOR_EXITED_EARLY {role}")
                    time.sleep(0.01)
                check(ready.exists(), f"REVIEW_ACTOR_NOT_READY {role}")
                return proc

            def children_for(procs):
                child_ids = dict(dead_children)
                for role, proc in procs.items():
                    child_ids[role] = (proc.pid, proc_start_time(proc.pid))
                return child_ids

            def stop_procs(procs):
                for proc in procs:
                    if proc.poll() is None:
                        proc.kill()
                        proc.wait(timeout=5)

            review_values = dict(recovery_values)
            review_values["shutdown_timeout"] = 2
            review_values["mariadbd"] = guard_bins["db"]
            review_values["authserver"] = guard_bins["auth"]
            review_values["worldserver"] = guard_bins["world"]
            review_cfg = root / "review-timeout.conf"
            write_backend_config(review_cfg, review_values)

            socket_path.unlink(missing_ok=True)
            order_path = root / "review-order.txt"
            order_path.write_text("", encoding="utf-8")
            actors = {
                role: spawn_actor(role, order=str(order_path), mode="exit")
                for role in ("world", "auth", "db")
            }
            try:
                write_runtime_state(state_path, recovery_state(
                    dead_sup, children_for(actors)))
                proc = helper_run(backend, review_cfg, ["prepare"], timeout=60)
                check(proc.returncode == 0 and
                      "COMPANION_PREPARE_STOPPED" in proc.stdout,
                      f"REVIEW_ORDER_PREPARE_FAILED rc={proc.returncode} "
                      f"err={proc.stderr[-400:]!r}")
                for actor in actors.values():
                    actor.wait(timeout=10)
                ordered = order_path.read_text(encoding="utf-8").splitlines()
                check(ordered == ["world", "auth", "db"],
                      f"REVIEW_ORPHAN_ORDER_BAD {ordered}")
            finally:
                stop_procs(list(actors.values()))
            print("ASSERT_OK: REVIEW_ORPHAN_ORDER_WORLD_AUTH_DB", flush=True)

            victim = spawn_actor("world", mode="ignore")
            victim_start = proc_start_time(victim.pid)
            self_start = proc_start_time(os.getpid())
            try:
                malformed_cases = [
                    {"world_pid": "12x"},
                    {"world_pid": "99999999999999999999"},
                    {"world_pid": "-1"},
                    {"world_pid": "0"},
                    {"world_start": "123x"},
                    {"world_start": "0"},
                    {"world_pid": ""},
                    {"world_start": ""},
                    {"auth_pid": str(victim.pid),
                     "auth_start": victim_start},
                    {"world_pid": str(os.getpid()),
                     "world_start": self_start},
                ]
                for index, overrides in enumerate(malformed_cases):
                    values = recovery_state(dead_sup, dead_children,
                                            extra={"boot_id": current_boot_id()})
                    values["world_pid"] = str(victim.pid)
                    values["world_start"] = victim_start
                    values.update(overrides)
                    write_runtime_state(state_path, values)
                    proc = helper_run(backend, review_cfg,
                                      ["prepare"], timeout=30)
                    check(proc.returncode != 0 and
                          "CODE=RECOVERY_NOT_SAFE" in proc.stderr,
                          f"REVIEW_TARGET_VALIDATION_{index}_WRONG "
                          f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
                    check(victim.poll() is None,
                          f"REVIEW_TARGET_VALIDATION_{index}_SIGNALLED")
                print("ASSERT_OK: REVIEW_ORPHAN_TARGET_VALIDATION",
                      flush=True)

                values = recovery_state(
                    dead_sup, children_for({"world": victim}),
                    extra={"boot_id": current_boot_id()})
                values["auth_state"] = "ready"
                values["auth_pid"] = "bad-pid"
                values["auth_start"] = "bad-start"
                write_runtime_state(state_path, values)
                proc = helper_run(backend, review_cfg, ["prepare"],
                                  timeout=30)
                check(proc.returncode != 0 and
                      "CODE=RECOVERY_NOT_SAFE" in proc.stderr and
                      victim.poll() is None,
                      f"REVIEW_VALIDATE_BEFORE_SIGNAL_WRONG "
                      f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
                print("ASSERT_OK: REVIEW_VALIDATES_ALL_BEFORE_SIGNAL",
                      flush=True)

                mismatch = subprocess.Popen(["sleep", "60"])
                try:
                    mismatch_start = proc_start_time(mismatch.pid)
                    mismatch_state = recovery_state(
                        dead_sup, dead_children,
                        extra={"boot_id": current_boot_id()})
                    mismatch_state["world_pid"] = str(mismatch.pid)
                    mismatch_state["world_start"] = mismatch_start
                    write_runtime_state(state_path, mismatch_state)
                    proc = helper_run(backend, review_cfg, ["prepare"],
                                      timeout=30)
                    check(proc.returncode != 0 and
                          "CODE=RECOVERY_ORPHAN_UNVERIFIED" in proc.stderr and
                          mismatch.poll() is None,
                          f"REVIEW_EXECUTABLE_MISMATCH_WRONG "
                          f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
                finally:
                    stop_procs([mismatch])
                print("ASSERT_OK: REVIEW_ORPHAN_EXECUTABLE_MISMATCH_REJECTED",
                      flush=True)

                live_db = spawn_actor("db", mode="ignore")
                try:
                    socket_path.unlink(missing_ok=True)
                    write_runtime_state(state_path, recovery_state(
                        dead_sup, dead_children,
                        extra={"boot_id": current_boot_id()}))
                    proc = helper_run(backend, review_cfg, ["prepare"],
                                      timeout=30)
                    check(proc.returncode != 0 and
                          "CODE=RECOVERY_DB_IN_USE" in proc.stderr and
                          live_db.poll() is None,
                          f"REVIEW_LIVE_DB_PROCESS_WRONG "
                          f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
                finally:
                    stop_procs([live_db])
                print("ASSERT_OK: REVIEW_LIVE_DB_PROCESS_REJECTED", flush=True)

                marker_file = root / "review-lock-marker.txt"
                lock_actor = spawn_actor(
                    "world", mode="sleep", marker=str(marker_file),
                    sleep_s=1.2)
                try:
                    write_runtime_state(state_path, recovery_state(
                        dead_sup, children_for({"world": lock_actor})))
                    env = os.environ.copy()
                    env["COMPANION_BACKEND_CONFIG"] = str(review_cfg)
                    pending_prepare = subprocess.Popen(
                        [str(backend), "prepare"], stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE, text=True, env=env)
                    try:
                        deadline = time.time() + 8
                        while time.time() < deadline:
                            if marker_file.exists():
                                break
                            check(pending_prepare.poll() is None,
                                  f"REVIEW_LOCK_PREPARE_EXITED_EARLY "
                                  f"{pending_prepare.returncode}")
                            time.sleep(0.02)
                        check(marker_file.exists(),
                              "REVIEW_LOCK_PREPARE_NOT_WAITING")
                        lock_probe = os.open(
                            stack / "run/.runtime.lock",
                            os.O_RDWR | os.O_CLOEXEC)
                        try:
                            blocked = False
                            try:
                                fcntl.flock(lock_probe,
                                            fcntl.LOCK_EX | fcntl.LOCK_NB)
                            except BlockingIOError:
                                blocked = True
                            check(blocked, "REVIEW_PREPARE_NOT_HOLDING_LOCK")
                            (stack / "run/.runtime.lock").chmod(0o000)
                            proc = helper_run(backend, recovery_cfg,
                                              ["status"], timeout=20)
                            check(proc.returncode == 0 and
                                  "identity_lost" in proc.stdout,
                                  f"REVIEW_RECONCILE_PROBED_LOCK "
                                  f"rc={proc.returncode} out={proc.stdout[-300:]!r} "
                                  f"err={proc.stderr[-300:]!r}")
                        finally:
                            (stack / "run/.runtime.lock").chmod(0o600)
                            os.close(lock_probe)
                        out, err = pending_prepare.communicate(timeout=20)
                        check(pending_prepare.returncode == 0 and
                              "COMPANION_PREPARE_STOPPED" in out,
                              f"REVIEW_LOCK_PREPARE_FAILED "
                              f"rc={pending_prepare.returncode} out={out[-300:]!r} "
                              f"err={err[-300:]!r}")
                    finally:
                        if pending_prepare.poll() is None:
                            pending_prepare.kill()
                            pending_prepare.communicate(timeout=5)
                    released = os.open(
                        stack / "run/.runtime.lock",
                        os.O_RDWR | os.O_CLOEXEC)
                    try:
                        fcntl.flock(released, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        fcntl.flock(released, fcntl.LOCK_UN)
                    finally:
                        os.close(released)
                finally:
                    stop_procs([lock_actor])
                print("ASSERT_OK: REVIEW_LOCK_HELD_AND_RECONCILE_NO_LOCK_PROBE",
                      flush=True)

                later_boot = "00000000-0000-0000-0000-000000000000"
                if later_boot == current_boot_id():
                    later_boot = "ffffffff-ffff-ffff-ffff-ffffffffffff"
                stale_boot_state = recovery_state(
                    dead_sup, children_for({"world": victim}),
                    extra={"boot_id": later_boot})
                write_runtime_state(state_path, stale_boot_state)
                proc = helper_run(backend, recovery_cfg, ["prepare"],
                                  timeout=60)
                check(proc.returncode == 0 and victim.poll() is None,
                      f"REVIEW_STALE_BOOT_SIGNALLED rc={proc.returncode} "
                      f"err={proc.stderr[-300:]!r}")

                legacy_state = recovery_state(
                    dead_sup, children_for({"world": victim}),
                    extra={"boot_id": ""})
                expect_prepare_failure(
                    legacy_state, "RECOVERY_BOOT_UNVERIFIED",
                    "REVIEW_LEGACY_LIVE_PID")
                check(victim.poll() is None,
                      "REVIEW_LEGACY_LIVE_PID_SIGNALLED")

                replaced_state = recovery_state(
                    dead_sup, children_for({"world": victim}),
                    extra={"boot_id": current_boot_id()})
                replaced_state["world_start"] = str(
                    int(victim_start) + 1000000)
                write_runtime_state(state_path, replaced_state)
                proc = helper_run(backend, recovery_cfg, ["prepare"],
                                  timeout=60)
                check(proc.returncode == 0 and victim.poll() is None,
                      f"REVIEW_REPLACED_PID_SIGNALLED rc={proc.returncode} "
                      f"err={proc.stderr[-300:]!r}")
                print("ASSERT_OK: REVIEW_BOOT_AND_REPLACED_TARGETS_UNSIGNALLED",
                      flush=True)
            finally:
                stop_procs([victim])

            manual_stop = state_dir / "manual-stop"
            manual_text = "format=loa-manual-stop/v1\nstop=manual\n"
            try:
                manual_stop.write_text(manual_text, encoding="utf-8")
                manual_stop.chmod(0o600)
                expect_prepare_failure(
                    recovery_state(dead_sup, dead_children),
                    "RECOVERY_MANUAL_STOP", "REVIEW_MANUAL_AUTOMATIC")
                check(manual_stop.read_text(encoding="utf-8") == manual_text,
                      "REVIEW_MANUAL_MARKER_MUTATED")
                write_runtime_state(
                    state_path, recovery_state(dead_sup, dead_children))
                proc = helper_run(backend, recovery_cfg,
                                  ["prepare", "explicit"], timeout=60)
                check(proc.returncode == 0 and
                      "COMPANION_PREPARE_STOPPED" in proc.stdout and
                      manual_stop.exists() and
                      manual_stop.read_text(encoding="utf-8") == manual_text,
                      f"REVIEW_MANUAL_EXPLICIT_WRONG rc={proc.returncode} "
                      f"out={proc.stdout[-300:]!r} err={proc.stderr[-300:]!r}")
                state_after = rt.parse_kv(state_path)
                check(state_after.get("supervisor_pid") ==
                      str(dead_sup[0]), "REVIEW_MANUAL_EXPLICIT_STARTED")
            finally:
                manual_stop.unlink(missing_ok=True)
            print("ASSERT_OK: REVIEW_MANUAL_MODE_NAMED", flush=True)

            automatic_marker_actor = spawn_actor(
                "world", mode="mark", marker=str(manual_stop))
            try:
                write_runtime_state(state_path, recovery_state(
                    dead_sup, children_for({"world": automatic_marker_actor})))
                proc = helper_run(backend, review_cfg, ["prepare"],
                                  timeout=60)
                check(proc.returncode != 0 and
                      "CODE=RECOVERY_MANUAL_STOP" in proc.stderr and
                      manual_stop.exists(),
                      f"REVIEW_MANUAL_BETWEEN_AUTOMATIC_WRONG "
                      f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
                manual_stop.unlink(missing_ok=True)
            finally:
                stop_procs([automatic_marker_actor])
            explicit_marker_actor = spawn_actor(
                "world", mode="mark", marker=str(manual_stop))
            try:
                write_runtime_state(state_path, recovery_state(
                    dead_sup, children_for({"world": explicit_marker_actor})))
                proc = helper_run(backend, review_cfg,
                                  ["prepare", "explicit"], timeout=60)
                check(proc.returncode == 0 and manual_stop.exists() and
                      manual_stop.read_text(encoding="utf-8") == manual_text,
                      f"REVIEW_MANUAL_BETWEEN_EXPLICIT_WRONG "
                      f"rc={proc.returncode} out={proc.stdout[-300:]!r} "
                      f"err={proc.stderr[-300:]!r}")
            finally:
                stop_procs([explicit_marker_actor])
                manual_stop.unlink(missing_ok=True)
            print("ASSERT_OK: REVIEW_MANUAL_MARKER_BETWEEN_CHECKS", flush=True)

            (state_dir / "pending-boot").unlink(missing_ok=True)
            for role, port in (("auth", auth_port), ("world", world_port)):
                positive = recovery_state(
                    dead_sup, dead_children, raw_state="starting",
                    extra={"boot_id": later_boot,
                           f"{role}_state": "spawning",
                           f"{role}_pid": "", f"{role}_start": ""})
                write_runtime_state(state_path, positive)
                proc = helper_run(backend, recovery_cfg,
                                  ["prepare", "explicit"], timeout=60)
                check(proc.returncode == 0,
                      f"REVIEW_SPAWNING_{role}_POSITIVE_WRONG "
                      f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
                blocker = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                blocker.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                blocker.bind(("127.0.0.1", port))
                blocker.listen(1)
                try:
                    write_runtime_state(state_path, positive)
                    proc = helper_run(backend, recovery_cfg,
                                      ["prepare", "explicit"], timeout=60)
                    expected = f"{role.upper()}_PORT_IN_USE"
                    check(proc.returncode != 0 and
                          f"CODE={expected}" in proc.stderr,
                          f"REVIEW_SPAWNING_{role}_HIDDEN_WRONG "
                          f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
                finally:
                    blocker.close()
            positive_db = recovery_state(
                dead_sup, dead_children, raw_state="starting",
                extra={"boot_id": later_boot,
                       "db_state": "spawning", "db_pid": "", "db_start": ""})
            write_runtime_state(state_path, positive_db)
            proc = helper_run(backend, recovery_cfg,
                              ["prepare", "explicit"], timeout=60)
            check(proc.returncode == 0,
                  f"REVIEW_SPAWNING_DB_POSITIVE_WRONG "
                  f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
            socket_path.unlink(missing_ok=True)
            db_listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                db_listener.bind(str(socket_path))
                db_listener.listen(1)
                socket_path.chmod(0o600)
                write_runtime_state(state_path, positive_db)
                proc = helper_run(backend, recovery_cfg,
                                  ["prepare", "explicit"], timeout=60)
                check(proc.returncode != 0 and
                      "CODE=RECOVERY_DB_IN_USE" in proc.stderr,
                      f"REVIEW_SPAWNING_DB_HIDDEN_WRONG "
                      f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
            finally:
                db_listener.close()
                socket_path.unlink(missing_ok=True)
            print("ASSERT_OK: REVIEW_SPAWNING_ABSENCE_PROOF_PER_ROLE",
                  flush=True)

            socket_path.unlink(missing_ok=True)
            make_stale_socket(socket_path)
            socket_path.chmod(0o000)
            try:
                write_runtime_state(
                    state_path, recovery_state(dead_sup, dead_children))
                proc = helper_run(backend, recovery_cfg,
                                  ["prepare"], timeout=60)
                check(proc.returncode != 0 and
                      "CODE=SOCKET_ACCESS_DENIED" in proc.stderr and
                      socket_path.exists(),
                      f"REVIEW_SOCKET_DENIED_WRONG rc={proc.returncode} "
                      f"err={proc.stderr[-300:]!r}")
            finally:
                socket_path.chmod(0o600)
                socket_path.unlink(missing_ok=True)
            print("ASSERT_OK: REVIEW_SOCKET_DENIED_LEFT_UNTOUCHED", flush=True)

            race_src = root / "guard_race.c"
            race_so = root / "guard_race.so"
            race_src.write_text(
                "#define _GNU_SOURCE\n"
                "#include <dlfcn.h>\n"
                "#include <fcntl.h>\n"
                "#include <stdlib.h>\n"
                "#include <string.h>\n"
                "#include <sys/socket.h>\n"
                "#include <sys/un.h>\n"
                "#include <unistd.h>\n"
                "int connect(int fd, const struct sockaddr *addr, socklen_t len) {\n"
                "  static int (*real)(int, const struct sockaddr *, socklen_t) = 0;\n"
                "  if (!real) real = dlsym(RTLD_NEXT, \"connect\");\n"
                "  const char *target = getenv(\"GUARD_RACE_SOCKET\");\n"
                "  const char *marker = getenv(\"GUARD_RACE_MARKER\");\n"
                "  if (target && marker && addr && addr->sa_family == AF_UNIX &&\n"
                "      strcmp(((const struct sockaddr_un *)addr)->sun_path, target) == 0 &&\n"
                "      access(marker, F_OK) != 0) {\n"
                "    int m = open(marker, O_CREAT | O_WRONLY, 0600);\n"
                "    if (m >= 0) close(m);\n"
                "    unlink(target);\n"
                "    int nfd = socket(AF_UNIX, SOCK_STREAM, 0);\n"
                "    if (nfd >= 0) {\n"
                "      struct sockaddr_un na; memset(&na, 0, sizeof(na));\n"
                "      na.sun_family = AF_UNIX; strncpy(na.sun_path, target, sizeof(na.sun_path) - 1);\n"
                "      bind(nfd, (struct sockaddr *)&na, sizeof(na));\n"
                "      close(nfd);\n"
                "    }\n"
                "  }\n"
                "  return real(fd, addr, len);\n"
                "}\n",
                encoding="utf-8")
            review_cc = shutil.which("gcc") or shutil.which("cc")
            check(review_cc is not None, "NO_C_COMPILER")
            compiled = rt.run_capture([
                review_cc, "-shared", "-fPIC", "-O2", "-o", str(race_so),
                str(race_src), "-ldl",
            ], timeout=60)
            check(compiled.returncode == 0,
                  f"REVIEW_RACE_SHIM_FAILED {compiled.stderr[-300:]!r}")
            make_stale_socket(socket_path)
            original_inode = socket_path.lstat().st_ino
            race_marker = root / "guard-race.marker"
            race_env = os.environ.copy()
            race_env.update({
                "COMPANION_BACKEND_CONFIG": str(recovery_cfg),
                "LD_PRELOAD": str(race_so),
                "GUARD_RACE_SOCKET": str(socket_path),
                "GUARD_RACE_MARKER": str(race_marker),
            })
            write_runtime_state(
                state_path, recovery_state(dead_sup, dead_children))
            proc = rt.run_capture([str(backend), "prepare"], timeout=60,
                                  env=race_env)
            check(proc.returncode != 0 and
                  "CODE=SOCKET_CHANGED" in proc.stderr and
                  socket_path.exists() and
                  socket_path.lstat().st_ino != original_inode,
                  f"REVIEW_SOCKET_REPLACED_WRONG rc={proc.returncode} "
                  f"err={proc.stderr[-300:]!r}")
            socket_path.unlink(missing_ok=True)
            print("ASSERT_OK: REVIEW_SOCKET_REPLACED_LEFT_UNTOUCHED", flush=True)

            socket_path.unlink(missing_ok=True)
            db_ignore = spawn_actor("db", mode="ignore")
            try:
                write_runtime_state(state_path, recovery_state(
                    dead_sup, children_for({"db": db_ignore})))
                started = time.time()
                proc = helper_run(backend, review_cfg, ["prepare"],
                                  timeout=30)
                elapsed = time.time() - started
                check(proc.returncode != 0 and
                      "CODE=RECOVERY_ORPHAN_ALIVE" in proc.stderr and
                      elapsed >= 1.5 and db_ignore.poll() is None,
                      f"REVIEW_DB_TIMEOUT_WRONG rc={proc.returncode} "
                      f"elapsed={elapsed} err={proc.stderr[-300:]!r}")
            finally:
                stop_procs([db_ignore])
            print("ASSERT_OK: REVIEW_DB_TIMEOUT_NO_SILENT_FORCE", flush=True)

            for slow_role in ("world", "auth", "db"):
                delayed = {}
                order_reset = root / f"retry-order-{slow_role}.txt"
                order_reset.write_text("", encoding="utf-8")
                marker_path = root / f"retry-marker-{slow_role}.txt"
                for role in ("world", "auth", "db"):
                    if role == slow_role:
                        mode = "sleep" if role == "db" else "ignore"
                        delayed[role] = spawn_actor(
                            role, order=str(order_reset), mode=mode,
                            marker=str(marker_path),
                            sleep_s=1.2 if role == "db" else 0.0)
                    else:
                        delayed[role] = spawn_actor(
                            role, order=str(order_reset), mode="exit")
                try:
                    write_runtime_state(state_path, recovery_state(
                        dead_sup, children_for(delayed)))
                    env = os.environ.copy()
                    env["COMPANION_BACKEND_CONFIG"] = str(review_cfg)
                    interrupted = subprocess.Popen(
                        [str(backend), "prepare"], stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE, text=True, env=env)
                    deadline = time.time() + 8
                    while time.time() < deadline and not marker_path.exists():
                        check(interrupted.poll() is None,
                              f"REVIEW_RETRY_{slow_role}_EXITED_EARLY")
                        time.sleep(0.01)
                    check(marker_path.exists(),
                          f"REVIEW_RETRY_{slow_role}_NOT_REACHED")
                    check(delayed[slow_role].poll() is None,
                          f"REVIEW_RETRY_{slow_role}_NOT_LIVE")
                    interrupted.kill()
                    interrupted.communicate(timeout=5)
                    proc = helper_run(backend, review_cfg, ["prepare"],
                                      timeout=60)
                    check(proc.returncode == 0 and
                          "COMPANION_PREPARE_STOPPED" in proc.stdout,
                          f"REVIEW_RETRY_{slow_role}_PREPARE_FAILED "
                          f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
                    for actor in delayed.values():
                        actor.wait(timeout=10)
                    proc = helper_run(backend, recovery_cfg, ["start"],
                                      timeout=240)
                    check(proc.returncode == 0,
                          f"REVIEW_RETRY_{slow_role}_START_FAILED "
                          f"rc={proc.returncode} err={proc.stderr[-300:]!r}")
                    sql_exec(root_cnf, "SELECT 1", database="auth")
                    proc = helper_run(backend, recovery_cfg,
                                      ["stop", "default"], timeout=60)
                    check(proc.returncode == 0,
                          f"REVIEW_RETRY_{slow_role}_STOP_FAILED "
                          f"err={proc.stderr[-300:]!r}")
                finally:
                    stop_procs(list(delayed.values()))
                    socket_path.unlink(missing_ok=True)
                print(f"ASSERT_OK: REVIEW_RETRY_AFTER_INTERRUPT_{slow_role.upper()}",
                      flush=True)

            socket_path.unlink(missing_ok=True)
            synthetic_run = root / "synthetic-run"
            synthetic_run.mkdir(mode=0o700)
            (synthetic_run / "log").mkdir(mode=0o700)
            synthetic_cfg = root / "synthetic.conf"
            synthetic_values = dict(config_values)
            synthetic_values["run_dir"] = synthetic_run
            synthetic_values["socket"] = synthetic_run / "db.sock"
            synthetic_values["log_dir"] = synthetic_run / "log"
            write_backend_config(synthetic_cfg, synthetic_values)
            state_path = synthetic_run / "runtime.state"
            wall_now = int(time.time() * 1000)
            mono_now = int(time.monotonic() * 1000)
            service_info = {
                "db_state": "ready",
                "auth_state": "ready",
                "world_state": "ready",
            }

            def write_state(overrides):
                values = {"format": "loa-runtime-state/v1",
                          "state": "running"}
                values.update(service_info)
                values.update(overrides)
                lines = [f"{k}={v}" for k, v in values.items()
                         if v is not None]
                state_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
                state_path.chmod(0o600)

            def status_json(label):
                proc = helper_run(backend, synthetic_cfg, ["status"], timeout=20)
                return parse_json_stdout(proc, label)

            def expect_code(args, code, label, env=None):
                proc = helper_run(backend, synthetic_cfg, args, timeout=30,
                                  env=env)
                check(proc.returncode != 0 and f"CODE={code}" in proc.stderr,
                      f"{label} rc={proc.returncode} err={proc.stderr[-300:]!r}")

            write_state({"state_updated_ms": str(wall_now - 5000)})
            data = status_json("SYNTHETIC_MISSING")
            check(data.get("state") == "degraded" and
                  data.get("identity") == "missing" and
                  data.get("identity_verified") is False and
                  data.get("recovery_safe") is False and
                  data.get("failure_class") == "identity_unverified" and
                  data.get("last_error") == "SUPERVISOR_IDENTITY_MISSING" and
                  data.get("database", {}).get("state") == "unverified" and
                  exact_services(data.get("services", [])) and
                  all(s.get("state") == "unverified"
                      for s in data.get("services", [])) and
                  data.get("last_good", {}).get("state") == "running" and
                  data["last_good"].get("age_seconds", -1) >= 4,
                  f"SYNTHETIC_MISSING_BAD {data}")
            expect_code(["start"], "SUPERVISOR_IDENTITY_MISSING",
                        "MISSING_START_NOT_BLOCKED")
            expect_code(["stop", "default"], "SUPERVISOR_IDENTITY_MISSING",
                        "MISSING_STOP_REPORTED_NOT_RUNNING")

            write_state({"supervisor_pid": "not-a-pid",
                         "supervisor_start": "123",
                         "state_updated_ms": str(wall_now)})
            data = status_json("SYNTHETIC_MALFORMED")
            check(data.get("identity") == "malformed" and
                  data.get("last_error") == "SUPERVISOR_IDENTITY_MALFORMED" and
                  data.get("failure_class") == "identity_unverified",
                  f"SYNTHETIC_MALFORMED_BAD {data}")
            expect_code(["start"], "SUPERVISOR_IDENTITY_MALFORMED",
                        "MALFORMED_START_NOT_BLOCKED")
            expect_code(["stop", "default"], "SUPERVISOR_IDENTITY_MALFORMED",
                        "MALFORMED_STOP_REPORTED_NOT_RUNNING")

            write_state({"supervisor_pid": str(os.getpid()),
                         "supervisor_start": "999999999999",
                         "state_updated_ms": str(wall_now)})
            data = status_json("SYNTHETIC_MISMATCH")
            check(data.get("identity") == "mismatch" and
                  data.get("identity_verified") is False and
                  data.get("recovery_safe") is True and
                  data.get("failure_class") == "identity_lost" and
                  data.get("last_error") == "SUPERVISOR_IDENTITY_MISMATCH" and
                  data.get("last_good", {}).get("database", {}).get("state")
                  == "running",
                  f"SYNTHETIC_MISMATCH_BAD {data}")

            dead_child = subprocess.Popen(["/bin/true"])
            dead_pid = dead_child.pid
            dead_child.wait(timeout=5)
            write_state({"supervisor_pid": str(dead_pid),
                         "supervisor_start": "123",
                         "state_updated_ms": str(wall_now)})
            data = status_json("SYNTHETIC_DEAD")
            check(data.get("identity") == "dead" and
                  data.get("recovery_safe") is True and
                  data.get("failure_class") == "identity_lost" and
                  data.get("last_error") == "SUPERVISOR_IDENTITY_DEAD",
                  f"SYNTHETIC_DEAD_BAD {data}")

            zombie_pid = os.fork()
            if zombie_pid == 0:
                os._exit(0)
            try:
                deadline = time.time() + 5
                while time.time() < deadline:
                    try:
                        stat_text = Path(f"/proc/{zombie_pid}/stat").read_text()
                    except FileNotFoundError:
                        stat_text = ""
                    if " Z " in stat_text or ") Z " in stat_text:
                        break
                    time.sleep(0.02)
                write_state({"supervisor_pid": str(zombie_pid),
                             "supervisor_start": "123",
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_ZOMBIE")
                check(data.get("identity") == "zombie" and
                      data.get("recovery_safe") is True and
                      data.get("failure_class") == "identity_lost",
                      f"SYNTHETIC_ZOMBIE_BAD {data}")
            finally:
                try:
                    os.waitpid(zombie_pid, 0)
                except ChildProcessError:
                    pass

            sleeper = subprocess.Popen(["sleep", "60"])
            try:
                sleeper_start = proc_start_time(sleeper.pid)
                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "heartbeat_ms": "1",
                             "state_updated_ms": str(wall_now - 3000)})
                data = status_json("SYNTHETIC_TELEMETRY_STALE")
                check(data.get("state") == "degraded" and
                      data.get("identity") == "verified" and
                      data.get("identity_verified") is True and
                      data.get("recovery_safe") is False and
                      data.get("failure_class") == "telemetry_stale" and
                      data.get("last_error") == "RUNTIME_TELEMETRY_STALE" and
                      data.get("telemetry", {}).get("state") == "stale" and
                      data.get("database", {}).get("state") == "unverified" and
                      data.get("last_good", {}).get("state") == "running" and
                      exact_services(data.get("last_good", {}).get("services", [])) and
                      all(s.get("ready") is True for s in
                          data.get("last_good", {}).get("services", [])),
                      f"SYNTHETIC_TELEMETRY_STALE_BAD {data}")
                expect_code(["start"], "RUNTIME_TELEMETRY_STALE",
                            "TELEMETRY_STALE_START_NOT_BLOCKED")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "heartbeat_ms": str(mono_now + 600000),
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_FUTURE_HEARTBEAT")
                check(data.get("failure_class") == "telemetry_stale" and
                      data.get("telemetry", {}).get("state") == "stale",
                      f"SYNTHETIC_FUTURE_HEARTBEAT_BAD {data}")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "heartbeat_ms": "not-a-number",
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_MALFORMED_HEARTBEAT")
                check(data.get("state") == "degraded" and
                      data.get("identity_verified") is True and
                      data.get("recovery_safe") is False and
                      data.get("failure_class") == "telemetry_unverified" and
                      data.get("last_error") == "RUNTIME_TELEMETRY_INVALID" and
                      data.get("telemetry", {}).get("state") == "unavailable" and
                      data.get("last_good", {}).get("state") == "running" and
                      exact_services(data.get("services", [])) and
                      all(not s.get("ready") for s in
                          data.get("services", [])),
                      f"SYNTHETIC_MALFORMED_HEARTBEAT_BAD {data}")
                expect_code(["start"], "RUNTIME_TELEMETRY_INVALID",
                            "MALFORMED_HEARTBEAT_START_NOT_BLOCKED")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_LEGACY")
                check(data.get("state") == "degraded" and
                      data.get("identity_verified") is True and
                      data.get("recovery_safe") is False and
                      data.get("failure_class") == "telemetry_unverified" and
                      data.get("last_error") ==
                      "RUNTIME_TELEMETRY_UNAVAILABLE" and
                      data.get("telemetry", {}).get("state") ==
                      "unavailable" and
                      data.get("last_good", {}).get("state") == "running" and
                      exact_services(data.get("services", [])) and
                      all(not s.get("ready") for s in
                          data.get("services", [])),
                      f"SYNTHETIC_LEGACY_BAD {data}")
                expect_code(["start"], "RUNTIME_TELEMETRY_UNAVAILABLE",
                            "LEGACY_START_REPORTED_UNAVAILABLE")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "heartbeat_ms": str(mono_now),
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_FRESH")
                check(data.get("state") == "running" and
                      data.get("identity_verified") is True and
                      data.get("failure_class") == "none" and
                      data.get("recovery_safe") is False and
                      data.get("telemetry", {}).get("state") == "fresh" and
                      data.get("database", {}).get("state") == "running" and
                      bool(data.get("runtime_generation")),
                      f"SYNTHETIC_FRESH_BAD {data}")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "heartbeat_ms": str(mono_now),
                             "auth_pid": "1234",
                             "auth_start": "5678",
                             "state_updated_ms": str(wall_now)})
                changed_generation = status_json("SYNTHETIC_GENERATION")
                check(changed_generation.get("runtime_generation") !=
                      data.get("runtime_generation") and
                      changed_generation.get("state") == "running",
                      f"SYNTHETIC_GENERATION_BAD {changed_generation}")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "state": "bogus",
                             "heartbeat_ms": str(mono_now),
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_INVALID_STATE")
                check(data.get("state") == "degraded" and
                      data.get("identity_verified") is True and
                      data.get("recovery_safe") is False and
                      data.get("failure_class") == "data_invalid" and
                      data.get("last_error") == "RUNTIME_STATE_INVALID" and
                      data.get("last_good") is None,
                      f"SYNTHETIC_INVALID_STATE_BAD {data}")
                expect_code(["start"], "RUNTIME_STATE_INVALID",
                            "INVALID_STATE_START_NOT_BLOCKED")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "world_state": "bogus",
                             "heartbeat_ms": str(mono_now),
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_INVALID_WORLD")
                check(data.get("state") == "degraded" and
                      data.get("recovery_safe") is False and
                      data.get("failure_class") == "data_invalid" and
                      data.get("last_error") == "RUNTIME_STATE_INVALID",
                      f"SYNTHETIC_INVALID_WORLD_BAD {data}")
                expect_code(["start"], "RUNTIME_STATE_INVALID",
                            "INVALID_WORLD_START_NOT_BLOCKED")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "world_state": None,
                             "heartbeat_ms": str(mono_now),
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_MISSING_WORLD")
                check(data.get("state") == "degraded" and
                      data.get("recovery_safe") is False and
                      data.get("failure_class") == "data_invalid" and
                      data.get("last_error") == "RUNTIME_STATE_INVALID",
                      f"SYNTHETIC_MISSING_WORLD_BAD {data}")
                expect_code(["start"], "RUNTIME_STATE_INVALID",
                            "MISSING_WORLD_START_NOT_BLOCKED")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "state": "stopped",
                             "world_state": "ready",
                             "heartbeat_ms": str(mono_now),
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_BAD_STOPPED")
                check(data.get("state") == "degraded" and
                      data.get("recovery_safe") is False and
                      data.get("failure_class") == "data_invalid" and
                      data.get("last_error") == "RUNTIME_STATE_INVALID",
                      f"SYNTHETIC_BAD_STOPPED_BAD {data}")
                expect_code(["start"], "RUNTIME_STATE_INVALID",
                            "BAD_STOPPED_START_NOT_BLOCKED")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "world_state": "stopped",
                             "heartbeat_ms": str(mono_now),
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_CONTRADICTORY_STATE")
                check(data.get("state") == "degraded" and
                      data.get("recovery_safe") is False and
                      data.get("failure_class") == "data_invalid" and
                      data.get("last_error") == "RUNTIME_STATE_INVALID" and
                      exact_services(data.get("services", [])) and
                      all(not s.get("ready") for s in
                          data.get("services", [])),
                      f"SYNTHETIC_CONTRADICTORY_STATE_BAD {data}")

                write_state({"supervisor_pid": str(sleeper.pid),
                             "supervisor_start": sleeper_start,
                             "state": "degraded",
                             "db_state": "stopped",
                             "auth_state": "stopped",
                             "world_state": "stopped",
                             "last_error": "AUTH_EXITED",
                             "heartbeat_ms": str(mono_now),
                             "state_updated_ms": str(wall_now)})
                data = status_json("SYNTHETIC_CONFIRMED_FAILURE")
                check(data.get("state") == "degraded" and
                      data.get("identity_verified") is True and
                      data.get("recovery_safe") is True and
                      data.get("failure_class") == "service" and
                      data.get("last_error") == "AUTH_EXITED" and
                      data.get("telemetry", {}).get("state") == "fresh",
                      f"SYNTHETIC_CONFIRMED_FAILURE_BAD {data}")
            finally:
                sleeper.kill()
                sleeper.wait(timeout=5)

            shim_src = root / "block_proc_stat.c"
            shim_so = root / "block_proc_stat.so"
            shim_src.write_text(
                "#define _GNU_SOURCE\n"
                "#include <dlfcn.h>\n"
                "#include <errno.h>\n"
                "#include <fcntl.h>\n"
                "#include <stdarg.h>\n"
                "#include <string.h>\n"
                "static int blocked(const char *p) { if (!p) return 0; "
                "size_t n = strlen(p); return strncmp(p, \"/proc/\", 6) == 0 "
                "&& n > 5 && strcmp(p + n - 5, \"/stat\") == 0; }\n"
                "#define WRAP(name) int name(const char *path, int flags, ...) { \\\n"
                "  if (blocked(path)) { errno = EACCES; return -1; } \\\n"
                "  va_list ap; va_start(ap, flags); \\\n"
                "  mode_t mode = 0; \\\n"
                "  if (flags & (O_CREAT | O_TMPFILE)) mode = va_arg(ap, mode_t); \\\n"
                "  va_end(ap); \\\n"
                "  static int (*real)(const char *, int, ...) = 0; \\\n"
                "  if (!real) real = dlsym(RTLD_NEXT, #name); \\\n"
                "  if (flags & (O_CREAT | O_TMPFILE)) return real(path, flags, mode); \\\n"
                "  return real(path, flags); }\n"
                "WRAP(open)\nWRAP(open64)\n", encoding="utf-8")
            cc = shutil.which("gcc") or shutil.which("cc")
            check(cc is not None, "NO_C_COMPILER")
            compiled = rt.run_capture([
                cc, "-shared", "-fPIC", "-O2", "-o", str(shim_so),
                str(shim_src), "-ldl"], timeout=60)
            check(compiled.returncode == 0,
                  f"STAT_SHIM_COMPILE_FAILED {compiled.stderr[-300:]!r}")
            write_state({"supervisor_pid": str(os.getpid()),
                         "supervisor_start": "123",
                         "state_updated_ms": str(wall_now)})
            unreadable_env = os.environ.copy()
            unreadable_env["LD_PRELOAD"] = str(shim_so)
            proc = helper_run(backend, synthetic_cfg, ["status"], timeout=20,
                              env=unreadable_env)
            data = parse_json_stdout(proc, "SYNTHETIC_UNREADABLE")
            check(data.get("identity") == "unreadable" and
                  data.get("identity_verified") is False and
                  data.get("recovery_safe") is False and
                  data.get("failure_class") == "identity_unverified" and
                  data.get("last_error") == "SUPERVISOR_IDENTITY_UNREADABLE",
                  f"SYNTHETIC_UNREADABLE_BAD {data}")
            expect_code(["start"], "SUPERVISOR_IDENTITY_UNREADABLE",
                        "UNREADABLE_START_NOT_BLOCKED", env=unreadable_env)
            expect_code(["stop", "default"], "SUPERVISOR_IDENTITY_UNREADABLE",
                        "UNREADABLE_STOP_REPORTED_NOT_RUNNING",
                        env=unreadable_env)
            fifo_started = time.monotonic()
            synthetic_cfg.unlink()
            os.mkfifo(synthetic_cfg, 0o600)
            proc = helper_run(backend, synthetic_cfg, ["status"], timeout=5)
            fifo_elapsed = time.monotonic() - fifo_started
            check(proc.returncode != 0 and
                  ("CODE=CONFIG_UNSAFE" in proc.stderr or
                   "CODE=READ_FAILED" in proc.stderr) and fifo_elapsed < 3,
                  f"FIFO_CONFIG_NOT_NONBLOCKING rc={proc.returncode} "
                  f"elapsed={fifo_elapsed:.2f} err={proc.stderr[-300:]!r}")
            print("ASSERT_OK: SUPERVISOR_IDENTITY_AND_TELEMETRY_CLASSES",
                  flush=True)
            print("ASSERT_OK: FIFO_CONFIG_REJECTED_NONBLOCKING", flush=True)

            loss_env = os.environ.copy()
            loss_env["COMPANION_BACKEND_CONFIG"] = str(config_path)
            loss_env["FAKE_WORLD_START_DELAY"] = "4"
            loss_proc = subprocess.Popen(
                [str(backend), "start"], stdout=subprocess.PIPE,
                stderr=subprocess.PIPE, text=True, env=loss_env)
            killed_auth_pid = None
            loss_deadline = time.time() + 180
            while time.time() < loss_deadline:
                state = rt.parse_kv(stack / "run/runtime.state")
                if (state.get("auth_state") == "ready" and
                        state.get("world_state") == "starting" and
                        state.get("auth_pid")):
                    killed_auth_pid = int(state["auth_pid"])
                    break
                if loss_proc.poll() is not None:
                    break
                time.sleep(0.05)
            check(killed_auth_pid is not None,
                  f"AUTH_LOSS_SETUP_FAILED rc={loss_proc.poll()}")
            os.kill(killed_auth_pid, signal.SIGKILL)
            loss_out, loss_err = loss_proc.communicate(timeout=180)
            check(loss_proc.returncode != 0 and
                  ("CODE=AUTH_EXITED" in loss_err or
                   "CODE=AUTH_LISTENER_REVOKED" in loss_err),
                  f"AUTH_LOSS_NOT_REJECTED rc={loss_proc.returncode} "
                  f"out={loss_out[-200:]!r} err={loss_err[-400:]!r}")
            loss_state = rt.parse_kv(stack / "run/runtime.state")
            check(loss_state.get("state") == "degraded" and
                  loss_state.get("last_error") in
                  ("AUTH_EXITED", "AUTH_LISTENER_REVOKED"),
                  f"AUTH_LOSS_STATE_BAD {loss_state}")
            helper_run(backend, config_path, ["stop", "default"], timeout=60)
            print("ASSERT_OK: AUTH_LOSS_DURING_WORLD_STARTUP_FAIL_CLOSED",
                  flush=True)

            # The system ends the supervisor while the world loads: the signal
            # is reported, and how far it came and the memory in use remain.
            killed_env = dict(loss_env, FAKE_WORLD_START_DELAY="30",
                              FAKE_WORLD_LOADING="log")
            killed_proc = subprocess.Popen(
                [str(backend), "start"], stdout=subprocess.PIPE,
                stderr=subprocess.PIPE, text=True, env=killed_env)
            killed_deadline = time.time() + 180
            state = {}
            while time.time() < killed_deadline and killed_proc.poll() is None:
                state = rt.parse_kv(stack / "run/runtime.state")
                if (state.get("state") == "starting" and
                        state.get("world_steps") and
                        state.get("world_pid") and
                        "world=" in state.get("memory_mb", "")):
                    break
                time.sleep(0.05)
            check(killed_proc.poll() is None and state.get("world_steps") and
                  state.get("world_state") == "spawning",
                  f"SUPERVISOR_KILL_SETUP_FAILED {state}")
            os.kill(int(state["supervisor_pid"]), signal.SIGKILL)
            _, killed_err = killed_proc.communicate(timeout=60)
            check(killed_proc.returncode != 0 and
                  "CODE=RUNTIME_KILLED" in killed_err and
                  "stage=supervisor_signal numeric=9" in killed_err,
                  f"SUPERVISOR_KILL_NOT_NAMED {killed_err[-300:]!r}")
            # The cause of an earlier restart is not why this run ended.
            killed_state = stack / "run/runtime.state"
            text, count = re.subn(r"(?m)^last_error=.*$",
                                  "last_error=DB_EXITED",
                                  killed_state.read_text(encoding="utf-8"))
            check(count == 1, "SUPERVISOR_KILL_STATE_SETUP")
            killed_state.write_text(text, encoding="utf-8")
            data = parse_json_stdout(
                helper_run(backend, config_path, ["status"], timeout=20),
                "SUPERVISOR_KILLED")
            check(data.get("identity") == "dead" and
                  data.get("last_error") == "SUPERVISOR_IDENTITY_DEAD" and
                  "recorded_error" not in data and
                  re.fullmatch(r"item_set_names@\d+",
                               data.get("loading_steps", "")) and
                  re.fullmatch(r"db=\d+ auth=\d+ world=\d+ free=\d+",
                               data.get("memory_mb", "")),
                  f"SUPERVISOR_KILLED_STATUS {data}")
            proc = helper_run(backend, config_path, ["prepare", "explicit"],
                              timeout=60)
            check(proc.returncode == 0 and
                  not any(rt.pid_alive(int(state[role + "_pid"]),
                                       state[role + "_start"])
                          for role in ("db", "auth", "world")),
                  f"SUPERVISOR_KILLED_PREPARE {proc.stderr[-300:]!r}")
            proc = helper_run(backend, config_path, ["start"], timeout=60)
            check(proc.returncode != 0 and
                  "CODE=RECOVERY_PENDING_ACTION" in proc.stderr,
                  f"SUPERVISOR_KILLED_AUTOMATIC {proc.stderr[-300:]!r}")
            proc = helper_run(backend, config_path, ["start", "explicit"],
                              timeout=240)
            check(proc.returncode == 0,
                  f"SUPERVISOR_KILLED_START_AGAIN {proc.stderr[-300:]!r}")
            helper_run(backend, config_path, ["stop", "default"], timeout=60)
            print("ASSERT_OK: SUPERVISOR_KILLED_DURING_START_NAMED",
                  flush=True)

            missing_cfg = root / "missing-runtime.conf"
            missing_values = dict(config_values)
            missing_values["runtime"] = root / "does-not-exist-runtime"
            write_backend_config(missing_cfg, missing_values)
            proc = helper_run(backend, missing_cfg, ["start"], timeout=60)
            check(proc.returncode != 0 and
                  "CODE=RUNTIME_EXEC_FAILED" in proc.stderr,
                  f"MISSING_RUNTIME_BAD rc={proc.returncode} err={proc.stderr[-300:]!r}")
            print("ASSERT_OK: MISSING_RUNTIME_EXEC_FAILED", flush=True)

            fake_ready = root / "fake_ready_runtime"
            fake_ready.write_text(
                "#!/bin/sh\n"
                "python3 -c \"import sys; sys.stdout.write('N' * 2097152 + '\\n')\"\n"
                "echo COMPANION_RUNTIME_READY\nexit 0\n",
                encoding="utf-8")
            fake_ready.chmod(0o755)
            ready_cfg = root / "ready-runtime.conf"
            ready_values = dict(config_values)
            ready_values["runtime"] = fake_ready
            write_backend_config(ready_cfg, ready_values)
            proc = helper_run(backend, ready_cfg, ["start"], timeout=60)
            check(proc.returncode != 0 and
                  "CODE=RUNTIME_DEGRADED" in proc.stderr,
                  f"FAKE_READY_NOT_REJECTED rc={proc.returncode} "
                  f"err={proc.stderr[-300:]!r}")
            check(log_path.stat().st_size <= 1024 * 1024,
                  f"RUNTIME_LOG_CAP_EXCEEDED {log_path.stat().st_size}")
            print("ASSERT_OK: READY_REQUIRES_RUNNING_STATE", flush=True)
            print("ASSERT_OK: RUNTIME_LOG_CAP_ENFORCED", flush=True)

            unsafe_dir = root / "unsafe-config-dir"
            unsafe_dir.mkdir()
            unsafe_cfg = unsafe_dir / "backend.conf"
            write_backend_config(unsafe_cfg, config_values)
            unsafe_dir.chmod(0o770)
            proc = helper_run(backend, unsafe_cfg, ["status"], timeout=20)
            check(proc.returncode != 0 and
                  "CODE=CONFIG_DIR_PERMISSIONS" in proc.stderr,
                  f"UNSAFE_CONFIG_DIR_BAD rc={proc.returncode} err={proc.stderr!r}")
            unsafe_dir.chmod(0o700)
            print("ASSERT_OK: CONFIG_PARENT_DIR_PERMISSIONS_ENFORCED", flush=True)

            shim_src = root / "block_proc.c"
            shim_so = root / "block_proc.so"
            shim_src.write_text(
                "#define _GNU_SOURCE\n"
                "#include <dlfcn.h>\n"
                "#include <errno.h>\n"
                "#include <fcntl.h>\n"
                "#include <stdarg.h>\n"
                "#include <string.h>\n"
                "static int blocked(const char *p) { return p && "
                "(strcmp(p, \"/proc/net/tcp\") == 0 || "
                "strcmp(p, \"/proc/net/tcp6\") == 0); }\n"
                "#define WRAP(name) int name(const char *path, int flags, ...) { \\\n"
                "  if (blocked(path)) { errno = EACCES; return -1; } \\\n"
                "  va_list ap; va_start(ap, flags); \\\n"
                "  mode_t mode = 0; \\\n"
                "  if (flags & (O_CREAT | O_TMPFILE)) mode = va_arg(ap, mode_t); \\\n"
                "  va_end(ap); \\\n"
                "  static int (*real)(const char *, int, ...) = 0; \\\n"
                "  if (!real) real = dlsym(RTLD_NEXT, #name); \\\n"
                "  if (flags & (O_CREAT | O_TMPFILE)) return real(path, flags, mode); \\\n"
                "  return real(path, flags); }\n"
                "WRAP(open)\nWRAP(open64)\n",
                encoding="utf-8")
            cc = shutil.which("gcc") or shutil.which("cc")
            check(cc is not None, "NO_C_COMPILER")
            compiled = rt.run_capture([
                cc, "-shared", "-fPIC", "-O2", "-o", str(shim_so),
                str(shim_src), "-ldl",
            ], timeout=60)
            check(compiled.returncode == 0,
                  f"SHIM_COMPILE_FAILED {compiled.stderr[-400:]!r}")
            env = os.environ.copy()
            env["COMPANION_BACKEND_CONFIG"] = str(config_path)
            env["LD_PRELOAD"] = str(shim_so)
            proc = rt.run_capture([str(backend), "readiness"], timeout=60, env=env)
            items = item_map(parse_json_stdout(proc, "UNREADABLE_PROC_READINESS"))
            check(items["loopback_only_ports"]["status"] == "fail" and
                  items["loopback_only_ports"]["code"] == "SOCKET_TABLE_UNREADABLE",
                  f"UNREADABLE_PROC_NOT_FAIL_CLOSED "
                  f"{items.get('loopback_only_ports')}")
            print("ASSERT_OK: UNREADABLE_SOCKET_TABLE_FAILS_CLOSED", flush=True)

            config_path.chmod(0o644)
            proc = helper_run(backend, config_path, ["status"], timeout=20)
            check(proc.returncode != 0 and "CODE=CONFIG_PERMISSIONS" in proc.stderr,
                  f"CONFIG_PERMS_BAD rc={proc.returncode} err={proc.stderr!r}")
            config_path.chmod(0o600)
            print("ASSERT_OK: CONFIG_PERMISSIONS_ENFORCED", flush=True)
            run_java_recovery_sequences(
                root, backend, runtime_bin, init_bin, auth_bin, world_bin,
                init_module, manifest_module)
        finally:
            try:
                helper_run(backend, config_path, ["stop", "default"], timeout=60)
            except Exception:
                pass
    line = ("COMPANION_BACKEND_CHECK_PASS host_only=yes "
            "backend=linux_mariadb_11.8.10 services=fake_auth_world "
            "cross_build_only=no")
    print(line, flush=True)
    if args.report:
        Path(args.report).write_text(line + "\n", encoding="utf-8")


if __name__ == "__main__":
    try:
        main()
    except rt.CheckFailure as exc:
        print(f"COMPANION_BACKEND_CHECK_FAIL {exc}", flush=True)
        sys.exit(1)
    except Exception as exc:
        print(f"COMPANION_BACKEND_CHECK_ERROR {type(exc).__name__}: {exc}", flush=True)
        sys.exit(1)
