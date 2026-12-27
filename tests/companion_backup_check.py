#!/usr/bin/env python3
"""Host-side backup/restore recovery checks for the native companion helper.

Purges durable DB/config copies into a hash manifest, verifies tamper refusal,
restores through the crash-safe journal, and recovers an interrupted swap using
the real Linux MariaDB 11.8.10 initialization layout. This is host-side
functional evidence, not Android device execution evidence.
"""
import argparse
import fcntl
import hashlib
import importlib.util
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SOURCE = REPO / "contrib/android/companion/companion_backup.cpp"
TRANSFER_CHECK = REPO / "tests/companion_backup_transfer.py"
INIT_CHECK = REPO / "tests/companion_db_init_check.py"
DEFAULT_LINUX_BUILD = Path("/work/build/mariadb-linux-x64")
DEFAULT_ENGINE = DEFAULT_LINUX_BUILD / "sql/mariadbd"
DEFAULT_CLIENT = Path("/opt/mariadb/bin/mariadb")


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def emit(text):
    print(text, flush=True)


def run_capture(cmd, timeout=120):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        raise CheckFailure(f"COMMAND_TIMEOUT {timeout}s: {' '.join(map(str, cmd))}") from exc


def load_module(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def compile_helper(output):
    compiler = shutil.which("g++") or shutil.which("c++")
    check(compiler is not None, "NO_CXX_COMPILER")
    proc = run_capture([
        compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
        "-o", str(output), str(SOURCE),
    ], timeout=120)
    check(proc.returncode == 0, f"HOST_COMPILE_FAILED {proc.stderr[-700:]}")


def parse_kv(path):
    values = {}
    if not path.is_file():
        return values
    for line in path.read_text(encoding="utf-8").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    return values


def helper_args(binary, root, backup_dir, command="backup"):
    return [
        str(binary), command,
        "--config-dir", str(root / "config"),
        "--db-data-dir", str(root / "dbdata"),
        "--run-dir", str(root / "run"),
        "--log-dir", str(root / "log"),
        "--backup-dir", str(backup_dir),
    ]


def run_ok(binary, root, backup_dir, command="backup"):
    proc = run_capture(helper_args(binary, root, backup_dir, command), timeout=60)
    marker = "COMPANION_BACKUP_OK" if command == "backup" else "COMPANION_RESTORE_OK"
    check(proc.returncode == 0 and marker in proc.stdout,
          f"{command.upper()}_FAILED rc={proc.returncode} "
          f"out={proc.stdout[-300:]!r} err={proc.stderr[-400:]!r}")
    return proc


def run_fail(binary, root, backup_dir, command, code):
    proc = run_capture(helper_args(binary, root, backup_dir, command), timeout=60)
    check(proc.returncode == 1 and f"code={code}" in proc.stderr,
          f"EXPECTED_{code} command={command} rc={proc.returncode} "
          f"out={proc.stdout[-300:]!r} err={proc.stderr[-300:]!r}")
    return proc


def verify_manifest(backup_dir):
    manifest_path = backup_dir / "manifest.txt"
    completion = parse_kv(backup_dir / ".loa-backup-complete")
    raw = manifest_path.read_bytes()
    check(completion.get("format") == "loa-db-backup/v1", "COMPLETION_FORMAT")
    check(completion.get("engine_version") == "11.8.10-MariaDB", "COMPLETION_ENGINE")
    check(completion.get("manifest_sha256") == hashlib.sha256(raw).hexdigest(),
          "COMPLETION_HASH_MISMATCH")
    lines = raw.decode("utf-8").splitlines()
    check(lines and lines[0] == "format=loa-backup-manifest/v1", "MANIFEST_FORMAT")
    seen = {".loa-backup-complete", "manifest.txt"}
    for line in lines[1:]:
        kind, digest, mode, size, rel = line.split("\t")
        seen.add(rel)
        path = backup_dir / rel
        check(path.exists() and not path.is_symlink(), f"MANIFEST_MISSING {rel}")
        if kind == "d":
            check(mode == "0700" and size == "0" and digest == "-",
                  f"MANIFEST_DIR_BAD {rel}")
            check(stat.S_IMODE(path.stat().st_mode) == 0o700, f"DIR_MODE {rel}")
        else:
            check(kind == "f" and mode == "0600", f"MANIFEST_FILE_BAD {rel}")
            data = path.read_bytes()
            check(int(size) == len(data), f"MANIFEST_SIZE {rel}")
            check(hashlib.sha256(data).hexdigest() == digest, f"MANIFEST_HASH {rel}")
            check(stat.S_IMODE(path.stat().st_mode) == 0o600, f"FILE_MODE {rel}")
    actual = set()
    for base in ("db", "config"):
        for path in (backup_dir / base).rglob("*"):
            actual.add(str(path.relative_to(backup_dir)))
    check(seen - {".loa-backup-complete", "manifest.txt"} ==
          actual | {"db", "config"}, "MANIFEST_TREE_MISMATCH")
    return manifest_path


def proc_start_ticks(pid):
    data = Path(f"/proc/{pid}/stat").read_text(encoding="utf-8", errors="replace")
    fields = data[data.rfind(")") + 2:].split()
    return fields[19]


def clone_backup(source, dest):
    shutil.copytree(source, dest, copy_function=shutil.copy2)
    for path in [dest, *dest.rglob("*")]:
        if path.is_dir():
            path.chmod(0o700)
        elif path.is_file():
            path.chmod(0o600)


def write_private(path, text):
    path.write_text(text, encoding="utf-8")
    path.chmod(0o600)


def check_installation_files(binary, stack, backup):
    """The backup was made before game data was imported."""
    kept = {"game-data-manifest.json": "current set\n",
            "game-data-manifest.pending.json": "being published\n",
            "backend.conf": "current install paths\n"}
    for name, text in kept.items():
        write_private(stack / "config" / name, text)
    run_ok(binary, stack, backup, "restore")
    for name, text in kept.items():
        path = stack / "config" / name
        check(path.is_file() and path.read_text() == text and
              stat.S_IMODE(path.stat().st_mode) == 0o600,
              f"RESTORE_CHANGED_INSTALLATION {name}")
    later = backup.parent / "with-game-data"
    run_ok(binary, stack, later, "backup")
    for name in kept:
        (stack / "config" / name).unlink()
    run_ok(binary, stack, later, "restore")
    for name in kept:
        check(not (stack / "config" / name).exists(),
              f"RESTORE_BROUGHT_INSTALLATION {name}")
    shutil.rmtree(later)
    emit("restore_keeps_game_data_and_install_files=ok host_only=yes")


def check_killed_copies(binary, stack, backups, backup):
    sides = [stack / ".dbdata.restore.staged", stack / ".config.restore.staged"]
    for side in sides:
        side.mkdir(mode=0o700)
        write_private(side / "half-copied", "x")
    run_ok(binary, stack, backup, "restore")
    check(not any(side.exists() for side in sides), "KILLED_RESTORE_LEFT")
    old = stack / ".dbdata.restore.old"
    old.mkdir(mode=0o700)
    write_private(old / "unknown", "x")
    run_fail(binary, stack, backup, "restore", "RESTORE_RESIDUE")
    check((old / "unknown").read_text() == "x" and (stack / "dbdata").is_dir(),
          "UNKNOWN_OLD_DATA_TOUCHED")
    shutil.rmtree(old)

    ended = subprocess.Popen(["true"])
    ended.wait()
    gone = backups / f"killed.tmp.{ended.pid}"
    alive = backups / f"running.tmp.{os.getpid()}"
    named = backups / "mine.tmp.notes"
    for path in (gone, alive, named):
        path.mkdir(mode=0o700)
        write_private(path / "part", "x")
    run_ok(binary, stack, backups / "after-killed", "backup")
    check(not gone.exists(), "KILLED_BACKUP_LEFT")
    check((alive / "part").exists() and (named / "part").exists(),
          "UNRELATED_BACKUP_REMOVED")
    for path in (alive, named, backups / "after-killed"):
        shutil.rmtree(path)
    emit("killed_restore_and_backup_copies=ok host_only=yes")


def check_lease_kept(binary, stack, backups):
    """No database may start while the helper copies."""
    lease = stack / "run/.mariadb.lease"
    big = stack / "dbdata/big"
    with big.open("wb") as handle:
        handle.truncate(600 * 1024 * 1024)
    big.chmod(0o600)
    dest = backups / "slow"
    proc = subprocess.Popen(helper_args(binary, stack, dest),
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        temp = backups / f"slow.tmp.{proc.pid}"
        deadline = time.monotonic() + 30
        while not temp.exists() and proc.poll() is None and \
                time.monotonic() < deadline:
            time.sleep(0.005)
        check(temp.exists() and proc.poll() is None, "SLOW_BACKUP_NOT_SEEN")
        with lease.open("r+b") as handle:
            try:
                fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                raise CheckFailure("DATABASE_COULD_START_DURING_BACKUP")
            except BlockingIOError:
                pass
        run_fail(binary, stack, backups / "second", "backup", "RUNTIME_ACTIVE")
        run_fail(binary, stack, backups / "backup1", "restore", "RUNTIME_ACTIVE")
        check(proc.wait(timeout=60) == 0, "SLOW_BACKUP_FAILED")
    finally:
        if proc.poll() is None:
            proc.kill()
        proc.communicate()
    shutil.rmtree(dest)
    big.unlink()
    emit("lease_kept_while_copying=ok host_only=yes")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--report")
    args = parser.parse_args()
    init_module = load_module(INIT_CHECK, "companion_db_init_check")
    with tempfile.TemporaryDirectory(prefix="companion-backup-") as tmp:
        root = Path(tmp)
        binary = root / "companion_backup"
        compile_helper(binary)
        compiler = shutil.which("g++") or shutil.which("c++")
        init_binary = root / "companion_db"
        proc = run_capture([
            compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
            "-o", str(init_binary),
            str(REPO / "contrib/android/companion/companion_db.cpp"),
        ], timeout=120)
        check(proc.returncode == 0, f"INIT_COMPILE_FAILED {proc.stderr[-500:]}")
        runtime = init_module.make_runtime_fixture(root, DEFAULT_LINUX_BUILD)
        stack = root / "stack"
        stack.mkdir()
        init_stack = init_module.init_args(init_binary, runtime, stack,
                                           engine=DEFAULT_ENGINE,
                                           client=DEFAULT_CLIENT)
        proc = run_capture(init_stack, timeout=150)
        check(proc.returncode == 0, f"INIT_FAILED {proc.stderr[-400:]}")
        creds = parse_kv(stack / "config/db-credentials")
        check(creds.get("DB_PASSWORD"), "INIT_CREDS_MISSING")
        sentinel = stack / "dbdata/durable-sentinel"
        sentinel.write_text("durable-character-state\n", encoding="utf-8")
        sentinel.chmod(0o600)
        extra = stack / "config/extra-config"
        extra.write_text("keep-me\n", encoding="utf-8")
        extra.chmod(0o600)
        lease_sentinel = stack / "run/.mariadb.lease"
        lease_sentinel.write_text("lease-sentinel-backup\n", encoding="utf-8")
        lease_sentinel.chmod(0o600)

        backups = root / "backups"
        backups.mkdir()
        b1 = backups / "backup1"
        out = run_ok(binary, stack, b1, "backup")
        check(not any(p.name == ".mariadb.lease" for p in b1.rglob("*")),
              "BACKUP_INCLUDED_LEASE")
        lease_sentinel.unlink()
        check(creds["DB_PASSWORD"] not in out.stdout and
              creds["DB_PASSWORD"] not in out.stderr, "BACKUP_SECRET_LEAK")
        check(not (backups / ("backup1.tmp." + str(os.getpid()))).exists(),
              "BACKUP_TEMP_LEFT")
        verify_manifest(b1)
        check((b1 / "db/durable-sentinel").read_text() == "durable-character-state\n",
              "BACKUP_SENTINEL")
        check((b1 / "config/db-credentials").read_text() ==
              (stack / "config/db-credentials").read_text(), "BACKUP_CREDS")
        for log_name in ("backup.log", "restore.log"):
            log_path = stack / "log" / log_name
            if log_path.exists():
                check(creds["DB_PASSWORD"] not in log_path.read_text(errors="replace"),
                      "BACKUP_LOG_SECRET")
        emit("backup_manifest_sha256_modes=ok host_only=yes")

        run_fail(binary, stack, b1, "backup", "BACKUP_EXISTS")

        lease_path = stack / "run/.mariadb.lease"
        lease_path.write_bytes(b"")
        lease_path.chmod(0o600)
        lease_handle = lease_path.open("r+b")
        fcntl.flock(lease_handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            run_fail(binary, stack, backups / "blocked-lease", "backup",
                     "RUNTIME_ACTIVE")
        finally:
            fcntl.flock(lease_handle.fileno(), fcntl.LOCK_UN)
            lease_handle.close()
            lease_path.unlink(missing_ok=True)
        state_path = stack / "run/runtime.state"
        state_path.write_text(
            "format=loa-runtime-state/v1\nstate=stopped\n"
            f"db_pid={os.getpid()}\ndb_start={proc_start_ticks(os.getpid())}\n"
            "auth_pid=0\nauth_start=0\nworld_pid=0\nworld_start=0\n",
            encoding="utf-8")
        state_path.chmod(0o600)
        run_fail(binary, stack, backups / "blocked-active", "backup",
                 "RUNTIME_ACTIVE")
        state_path.write_text("format=loa-runtime-state/v1\nstate=running\n",
                              encoding="utf-8")
        run_fail(binary, stack, backups / "blocked-state", "backup",
                 "RUNTIME_NOT_STOPPED")
        state_path.unlink()
        pidfile = stack / "run/authserver.pid"
        pidfile.write_text("1234\n", encoding="utf-8")
        run_fail(binary, stack, backups / "blocked-pid", "backup",
                 "RUNTIME_NOT_STOPPED")
        pidfile.unlink()
        emit("clean_stop_and_active_gates=ok host_only=yes")

        b2 = backups / "tampered-content"
        clone_backup(b1, b2)
        (b2 / "db/durable-sentinel").write_text("tampered\n", encoding="utf-8")
        (b2 / "db/durable-sentinel").chmod(0o600)
        run_fail(binary, stack, b2, "restore", "BACKUP_TAMPERED")
        b3 = backups / "tampered-extra"
        clone_backup(b1, b3)
        extra_file = b3 / "db/unlisted"
        extra_file.write_text("x", encoding="utf-8")
        extra_file.chmod(0o600)
        run_fail(binary, stack, b3, "restore", "BACKUP_TAMPERED")
        b4 = backups / "tampered-missing-marker"
        clone_backup(b1, b4)
        (b4 / ".loa-backup-complete").unlink()
        run_fail(binary, stack, b4, "restore", "BACKUP_TAMPERED")
        b5 = backups / "tampered-manifest"
        clone_backup(b1, b5)
        manifest = (b5 / "manifest.txt").read_text(encoding="utf-8")
        (b5 / "manifest.txt").write_text(manifest + "\n", encoding="utf-8")
        (b5 / "manifest.txt").chmod(0o600)
        run_fail(binary, stack, b5, "restore", "BACKUP_TAMPERED")
        b6 = backups / "tampered-symlink"
        clone_backup(b1, b6)
        (b6 / "db/durable-sentinel").unlink()
        (b6 / "db/durable-sentinel").symlink_to(b6 / "db/mariadb_upgrade_info")
        run_fail(binary, stack, b6, "restore", "BACKUP_TAMPERED")
        emit("tamper_extra_missing_manifest_symlink_rejected=ok host_only=yes")

        sentinel.write_text("modified-after-backup\n", encoding="utf-8")
        (stack / "config/extra-config").write_text("changed\n", encoding="utf-8")
        (stack / "config/junk").write_text("junk\n", encoding="utf-8")
        (stack / "dbdata/junk").write_text("junk\n", encoding="utf-8")
        restore_lease = stack / "run/.mariadb.lease"
        restore_lease.write_text("lease-sentinel-restore\n", encoding="utf-8")
        restore_lease.chmod(0o600)
        restore_lease_stat = restore_lease.stat()
        out = run_ok(binary, stack, b1, "restore")
        check(restore_lease.exists() and
              restore_lease.read_text() == "lease-sentinel-restore\n",
              "RESTORE_LEASE_CHANGED")
        after_lease = restore_lease.stat()
        check((after_lease.st_dev, after_lease.st_ino) ==
              (restore_lease_stat.st_dev, restore_lease_stat.st_ino),
              "RESTORE_LEASE_REPLACED")
        check(creds["DB_PASSWORD"] not in out.stdout and
              creds["DB_PASSWORD"] not in out.stderr, "RESTORE_SECRET_LEAK")
        check(sentinel.read_text() == "durable-character-state\n", "RESTORE_SENTINEL")
        check(extra.read_text() == "keep-me\n", "RESTORE_CONFIG_EXTRA")
        check(not (stack / "config/junk").exists(), "RESTORE_STALE_CONFIG")
        check(not (stack / "dbdata/junk").exists(), "RESTORE_STALE_DB")
        check(not (stack / "run/.restore-journal").exists(), "RESTORE_JOURNAL_LEFT")
        check(not (stack / "dbdata.restore.old").exists() and
              not (stack / ".dbdata.restore.old").exists(), "RESTORE_OLD_LEFT")
        for leftover in stack.parent.glob(".dbdata.restore.*"):
            check(False, f"RESTORE_SIDE_LEFT {leftover}")
        for leftover in stack.parent.glob(".config.restore.*"):
            check(False, f"RESTORE_SIDE_LEFT {leftover}")
        check(stat.S_IMODE((stack / "dbdata").stat().st_mode) == 0o700,
              "RESTORE_DB_DIR_MODE")
        check(stat.S_IMODE((stack / "config/mariadb.cnf").stat().st_mode) == 0o600,
              "RESTORE_CONFIG_MODE")
        emit("restore_preserves_durable_data_and_config=ok host_only=yes")

        check_installation_files(binary, stack, b1)
        check_killed_copies(binary, stack, backups, b1)
        check_lease_kept(binary, stack, backups)

        journal = stack / "run/.restore-journal"
        db_old = stack / ".dbdata.restore.old"
        cfg_old = stack / ".config.restore.old"
        db_staged = stack / ".dbdata.restore.staged"
        cfg_staged = stack / ".config.restore.staged"
        os.rename(stack / "dbdata", db_old)
        os.rename(stack / "config", cfg_old)
        db_staged.mkdir()
        db_staged.chmod(0o700)
        cfg_staged.mkdir()
        cfg_staged.chmod(0o700)
        journal.write_text(
            "format=loa-restore-journal/v1\n"
            "phase=cfg_old_moved\n"
            f"target_db={stack / 'dbdata'}\nstaged_db={db_staged}\n"
            f"old_db={db_old}\ntarget_cfg={stack / 'config'}\n"
            f"staged_cfg={cfg_staged}\nold_cfg={cfg_old}\n",
            encoding="utf-8")
        journal.chmod(0o600)
        run_ok(binary, stack, b1, "restore")
        check(not journal.exists() and not db_old.exists() and not cfg_old.exists(),
              "JOURNAL_RECOVERY_RESIDUE")
        check(sentinel.read_text() == "durable-character-state\n",
              "JOURNAL_RECOVERY_RESTORE")
        emit("interrupted_restore_journal_rollback=ok host_only=yes")

        db_old.mkdir()
        db_old.chmod(0o700)
        (db_old / "obsolete").write_text("old", encoding="utf-8")
        cfg_old.mkdir()
        cfg_old.chmod(0o700)
        (cfg_old / "obsolete").write_text("old", encoding="utf-8")
        journal.write_text(
            "format=loa-restore-journal/v1\n"
            "phase=cfg_new_installed\n"
            f"target_db={stack / 'dbdata'}\nstaged_db={db_staged}\n"
            f"old_db={db_old}\ntarget_cfg={stack / 'config'}\n"
            f"staged_cfg={cfg_staged}\nold_cfg={cfg_old}\n",
            encoding="utf-8")
        journal.chmod(0o600)
        run_ok(binary, stack, b1, "restore")
        check(not journal.exists() and not db_old.exists() and not cfg_old.exists(),
              "JOURNAL_COMMIT_RESIDUE")
        check(sentinel.read_text() == "durable-character-state\n",
              "JOURNAL_COMMIT_RESTORE")
        emit("interrupted_restore_journal_commit=ok host_only=yes")

        journal.write_text("format=bad\n", encoding="utf-8")
        journal.chmod(0o600)
        run_fail(binary, stack, b1, "backup", "RESTORE_JOURNAL_PRESENT")
        run_fail(binary, stack, b1, "restore", "RESTORE_JOURNAL_INVALID")
        journal.unlink()
        emit("journal_invalid_and_backup_refusal=ok host_only=yes")

        load_module(TRANSFER_CHECK, "companion_backup_transfer").run(
            sys.modules[__name__], init_module, root, binary, init_binary,
            runtime, DEFAULT_ENGINE, DEFAULT_CLIENT)

    lines = [
        "COMPANION_BACKUP_CHECK_PASS host_only=yes backend=linux_mariadb_11.8.10 "
        "cross_build_only=no",
    ]
    for line in lines:
        emit(line)
        if args.report:
            Path(args.report).write_text(line + "\n", encoding="utf-8")


if __name__ == "__main__":
    try:
        main()
    except CheckFailure as exc:
        print(f"COMPANION_BACKUP_CHECK_FAIL {exc}", flush=True)
        sys.exit(1)
    except Exception as exc:
        print(f"COMPANION_BACKUP_CHECK_ERROR {type(exc).__name__}: {exc}", flush=True)
        sys.exit(1)
