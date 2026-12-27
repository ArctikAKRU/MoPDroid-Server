#!/usr/bin/env python3
"""Opt-in real-data worldserver lifecycle, auth and gameplay verification.

Requires a build-18414 data directory and populated world/playerbots databases
(or --db-zip to import world.sql/playerbots.sql into disposable databases).
"""
import argparse
import os
import random
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import uuid
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_AUTH_BINARY = Path("/work/build/linux-x64/src/server/authserver/authserver")
DEFAULT_WORLD_BINARY = Path("/work/build/linux-x64/src/server/worldserver/worldserver")
HEADLESS = REPO / "contrib/headless-client/headless.py"
AUTH_SQL = REPO / "sql/base/auth.sql"
CHARACTERS_SQL = REPO / "sql/base/characters.sql"
PLAYERBOTS_CHARACTERS_SQL = REPO / "modules/mod_playerbots/data/sql/characters"
AUTH_CONF_DIST = REPO / "src/server/authserver/authserver.conf.dist"
WORLD_CONF_DIST = REPO / "src/server/worldserver/worldserver.conf.dist"
PLAYERBOTS_CONF_DIST = REPO / "modules/mod_playerbots/config/playerbots.conf.dist"
DEFAULT_DATA_DIR = Path("/work/data/18414/run1")
DEFAULT_DB_ZIP = Path("/packages/verified/database/playerbot-ci-database.zip")


class TestFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise TestFailure(message)


def read_logs(paths):
    parts = []
    for path in paths:
        path = Path(path)
        if path.is_file():
            try:
                parts.append(path.read_text(errors="replace"))
            except OSError:
                pass
    return "\n".join(parts)


def tail(path, lines=60):
    try:
        data = Path(path).read_text(errors="replace").splitlines()
    except OSError:
        return ""
    return "\n".join(data[-lines:])


def find_client():
    for name in ("mariadb", "mysql"):
        path = shutil.which(name)
        if path:
            return path
    raise TestFailure("NO_SQL_CLIENT: mariadb/mysql client not found")


def maybe_wrap_qdb(args):
    if args.db_port is not None:
        return
    env_port = os.environ.get("MYSQL_TCP_PORT")
    env_sock = os.environ.get("MYSQL_UNIX_PORT")
    if env_port and (not env_sock or Path(env_sock).exists()):
        args.db_port = int(env_port)
        args.db_socket = args.db_socket or env_sock
        return
    if os.environ.get("WORLDSERVER_RUNTIME_WRAPPED") == "1":
        raise TestFailure("NO_DISPOSABLE_DB: qdb did not provide MYSQL_TCP_PORT")
    env = os.environ.copy()
    env["WORLDSERVER_RUNTIME_WRAPPED"] = "1"
    qdb_name = os.environ.get("WORLDSERVER_RUNTIME_QDB_NAME", "worldsrv_runtime")
    cmd = ["qdb", qdb_name, sys.executable, os.path.abspath(__file__)] + sys.argv[1:]
    try:
        os.execvpe(cmd[0], cmd, env)
    except OSError as exc:
        raise TestFailure(f"NO_QDB: {exc}") from exc


def client_base(args):
    cmd = [args.db_client, "--no-defaults"]
    if args.db_socket:
        cmd.extend(["--protocol=socket", f"--socket={args.db_socket}"])
    else:
        cmd.extend(["--protocol=tcp", f"--host={args.db_host}", f"--port={args.db_port}"])
    cmd.extend(["-u", args.db_user, "-N", "-B"])
    if args.db_password:
        cmd.append(f"--password={args.db_password}")
    return cmd


def db_exec(args, statement, db=None):
    cmd = client_base(args) + (["-e", statement] if db is None else [db, "-e", statement])
    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.returncode != 0:
        detail = proc.stderr.strip().splitlines()
        raise TestFailure(f"SQL_FAILED rc={proc.returncode}: {detail[-1] if detail else ''}")
    return proc.stdout.strip()


def import_file(args, path, db):
    cmd = client_base(args) + [db]
    with open(path, "rb") as handle:
        proc = subprocess.run(cmd, stdin=handle, stdout=subprocess.DEVNULL,
                              stderr=subprocess.PIPE)
    if proc.returncode != 0:
        detail = proc.stderr.decode(errors="replace").strip().splitlines()
        raise TestFailure(f"IMPORT_FAILED {Path(path).name}: {detail[-1] if detail else ''}")


def import_zip_member(args, zip_path, member, db):
    cmd = client_base(args) + [db]
    with zipfile.ZipFile(zip_path) as archive:
        try:
            stream = archive.open(member)
        except KeyError as exc:
            raise TestFailure(f"ZIP_MEMBER_MISSING {member}") from exc
        proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
                                stderr=subprocess.PIPE)
        try:
            while True:
                chunk = stream.read(1024 * 1024)
                if not chunk:
                    break
                proc.stdin.write(chunk)
        finally:
            stream.close()
            try:
                proc.stdin.close()
            except BrokenPipeError:
                pass
        stderr = proc.stderr.read()
        rc = proc.wait()
    if rc != 0:
        detail = stderr.decode(errors="replace").strip().splitlines()
        raise TestFailure(f"ZIP_IMPORT_FAILED {member}: {detail[-1] if detail else ''}")


def query_rows(args, statement, db=None):
    output = db_exec(args, statement, db)
    return [line.split("\t") for line in output.splitlines() if line]


def walk_sql(directory, depth=1):
    for path in sorted(directory.iterdir()):
        if path.is_dir():
            if depth < 10:
                yield from walk_sql(path, depth + 1)
        elif path.suffix == ".sql":
            yield path


def apply_source_updates(args, dbs):
    roots = {
        "auth": REPO,
        "characters": REPO,
        "world": REPO,
        "playerbots": REPO / "modules/mod_playerbots",
    }
    applied_count = 0
    for key, dbname in dbs.items():
        applied = {row[0] for row in query_rows(args, "SELECT `name` FROM `updates`", dbname)}
        available = {}
        for row in query_rows(args, "SELECT `path`, `state` FROM `updates_include`", dbname):
            path_text = row[0]
            state = row[1] if len(row) > 1 else "RELEASED"
            if path_text.startswith("$"):
                directory = roots[key] / path_text[1:].lstrip("/")
            else:
                directory = Path(path_text)
            if not directory.is_dir():
                continue
            for update_file in walk_sql(directory):
                check(update_file.name not in available,
                      f"DUPLICATE_UPDATE_NAME {key}:{update_file.name}")
                available[update_file.name] = (
                    update_file, "RELEASED" if state == "RELEASED" else "ARCHIVED")
        pending = sorted(name for name in available if name not in applied)
        for name in pending:
            update_file, state = available[name]
            check(re.fullmatch(r"[A-Za-z0-9._-]+\.sql", name) is not None,
                  f"INVALID_UPDATE_NAME {name}")
            started = time.monotonic()
            import_file(args, update_file, dbname)
            elapsed_ms = int((time.monotonic() - started) * 1000)
            db_exec(args,
                    "REPLACE INTO `updates` (`name`, `hash`, `state`, `speed`) "
                    f"VALUES ('{name}', '', '{state}', {elapsed_ms});",
                    db=dbname)
            applied.add(name)
            applied_count += 1
        remaining = sorted(name for name in available if name not in applied)
        check(not remaining, f"PENDING_UPDATES_{key} {remaining[:3]}")
    return applied_count


def set_key(conf, key, value):
    pattern = re.compile(r"(?m)^\s*" + re.escape(key) + r"\s*=.*$")
    updated, count = pattern.subn(f"{key} = {value}", conf, count=1)
    check(count == 1, f"CONFIG_KEY_MISSING {key}")
    return updated


def write_auth_config(path, workdir, args, auth_port, auth_db):
    logs = workdir / "auth_logs"
    logs.mkdir(exist_ok=True)
    conf = AUTH_CONF_DIST.read_text()
    db_info = f'"{args.db_host};{args.db_port};{args.db_user};{args.db_password};{auth_db}"'
    for key, value in (
        ("LogsDir", f'"{logs}"'),
        ("RealmServerPort", str(auth_port)),
        ("BindIP", '"127.0.0.1"'),
        ("PidFile", f'"{workdir / "authserver.pid"}"'),
        ("LoginDatabaseInfo", db_info),
        ("SourceDirectory", f'"{REPO}"'),
        ("MySQLExecutable", f'"{args.db_client}"'),
        ("Updates.EnableDatabases", "0"),
        ("Updates.AutoSetup", "0"),
        ("Appender.Console", "1,3,0"),
    ):
        conf = set_key(conf, key, value)
    path.write_text(conf)


def write_world_config(path, workdir, args, world_port, auth_db, character_db, world_db, playerbots_db):
    logs = workdir / "world_logs"
    logs.mkdir(exist_ok=True)
    conf = WORLD_CONF_DIST.read_text()
    def db_info(name):
        return f'"{args.db_host};{args.db_port};{args.db_user};{args.db_password};{name}"'
    for key, value in (
        ("LogsDir", f'"{logs}"'),
        ("DataDir", f'"{workdir / "data"}/"'),
        ("RealmID", "1"),
        ("PidFile", f'"{workdir / "worldserver.pid"}"'),
        ("WorldServerPort", str(world_port)),
        ("BindIP", '"127.0.0.1"'),
        ("LoginDatabaseInfo", db_info(auth_db)),
        ("WorldDatabaseInfo", db_info(world_db)),
        ("CharacterDatabaseInfo", db_info(character_db)),
        ("PlayerbotsDatabaseInfo", db_info(playerbots_db)),
        ("LoginDatabase.WorkerThreads", "1"),
        ("LoginDatabase.SynchThreads", "1"),
        ("WorldDatabase.WorkerThreads", "1"),
        ("WorldDatabase.SynchThreads", "1"),
        ("CharacterDatabase.WorkerThreads", "1"),
        ("CharacterDatabase.SynchThreads", "1"),
        ("PlayerbotsDatabase.WorkerThreads", "1"),
        ("PlayerbotsDatabase.SynchThreads", "1"),
        ("SourceDirectory", f'"{REPO}"'),
        ("MySQLExecutable", f'"{args.db_client}"'),
        ("Updates.EnableDatabases", "0"),
        ("Updates.AutoSetup", "0"),
        ("Updates.Redundancy", "0"),
        ("Updates.AllowRehash", "0"),
        ("Updates.ArchivedRedundancy", "0"),
        ("Updates.CleanDeadRefMaxCount", "0"),
        ("ThreadPool", "2"),
        ("Network.Threads", "2"),
        ("Console.Enable", "0"),
        ("Ra.Enable", "0"),
        ("SOAP.Enabled", "0"),
        ("DBC.Locale", "0"),
        ("Appender.Console", "1,3,0"),
        ("Appender.Server", "2,3,0,Server.log,w"),
        ("Logger.root", "3,Console Server"),
    ):
        conf = set_key(conf, key, value)
    path.write_text(conf)


def write_playerbots_config(path, bots=0):
    conf = PLAYERBOTS_CONF_DIST.read_text()
    values = [
        ("AiPlayerbot.Enabled", "1" if bots else "0"),
        ("AiPlayerbot.RandomBotAutologin", "1" if bots else "0"),
        ("AiPlayerbot.MinRandomBots", str(bots)),
        ("AiPlayerbot.MaxRandomBots", str(bots)),
        ("AiPlayerbot.RandomBotGuildCount", "0"),
    ]
    if bots:
        values.extend([
            ("AiPlayerbot.RandomBotAccountCount", "1"),
            ("AiPlayerbot.AddClassAccountPoolSize", "0"),
            ("AiPlayerbot.DeleteRandomBotAccounts", "0"),
            ("AiPlayerbot.DisabledWithoutRealPlayer", "0"),
            ("AiPlayerbot.RandomBotLoginAtStartup", "1"),
        ])
    for key, value in values:
        conf = set_key(conf, key, value)
    path.write_text(conf)


def build_data_overlay(source, workdir, placeholders):
    overlay = workdir / "data"
    overlay.mkdir()
    placeholder_paths = [Path(p) for p in placeholders]
    special_dirs = {p.parts[0] for p in placeholder_paths if len(p.parts) > 1}
    for entry in source.iterdir():
        dst = overlay / entry.name
        if entry.is_dir() and entry.name in special_dirs:
            dst.mkdir()
            for child in entry.iterdir():
                (dst / child.name).symlink_to(child)
        else:
            dst.symlink_to(entry, target_is_directory=entry.is_dir())
    for rel in placeholder_paths:
        target = overlay / rel
        if target.exists():
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(b"\0" * 256)


def free_port():
    for _ in range(100):
        candidate = random.randint(18000, 30000)
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            try:
                sock.bind(("127.0.0.1", candidate))
                return candidate
            except OSError:
                continue
    raise TestFailure("NO_FREE_PORT")


def port_open(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.2):
            return True
    except OSError:
        return False


def port_free(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(("127.0.0.1", port))
            return True
        except OSError:
            return False


def start_process(cmd, cwd, log_path):
    handle = open(log_path, "wb")
    try:
        proc = subprocess.Popen(cmd, cwd=str(cwd), stdin=subprocess.DEVNULL,
                                stdout=handle, stderr=subprocess.STDOUT,
                                start_new_session=True)
    finally:
        handle.close()
    return proc


def stop_process(proc, timeout=15):
    if proc.poll() is not None:
        return proc.returncode
    try:
        proc.send_signal(signal.SIGTERM)
    except ProcessLookupError:
        return proc.wait(timeout=timeout)
    try:
        return proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        pass
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    try:
        proc.wait(timeout=5)
    except subprocess.TimeoutExpired:
        pass
    return proc.returncode


def wait_ready(proc, port, timeout, log_path, label):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            raise TestFailure(f"{label}_EXITED rc={proc.returncode}\n{tail(log_path)}")
        if port_open(port):
            return
        time.sleep(0.1)
    raise TestFailure(f"{label}_TIMEOUT port={port}\n{tail(log_path)}")


def run_headless(args, auth_port, world_port, extra, timeout=60):
    cmd = [sys.executable, str(HEADLESS), "--host", "127.0.0.1",
           "--auth-port", str(auth_port), "--world-port", str(world_port),
           "--realm", "1", "--account", "headless", "--password", "PASS"] + extra
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        raise TestFailure(f"HEADLESS_TIMEOUT {' '.join(extra)}") from exc
    out = (proc.stdout or "") + (proc.stderr or "")
    check(proc.returncode == 0, f"HEADLESS_FAILED rc={proc.returncode} {' '.join(extra)}\n{out[-2000:]}")
    return out


def start_headless(args, auth_port, world_port, extra, log_path):
    cmd = [sys.executable, str(HEADLESS), "--host", "127.0.0.1",
           "--auth-port", str(auth_port), "--world-port", str(world_port),
           "--realm", "1", "--account", "headless", "--password", "PASS"] + extra
    handle = open(log_path, "wb")
    try:
        return subprocess.Popen(cmd, stdout=handle, stderr=subprocess.STDOUT,
                                stdin=subprocess.DEVNULL, start_new_session=True)
    finally:
        handle.close()


def wait_headless_marker(proc, log_path, marker, timeout, label):
    deadline = time.monotonic() + timeout
    text = ""
    while time.monotonic() < deadline:
        try:
            text = Path(log_path).read_text(errors="replace")
        except OSError:
            text = ""
        if marker in text:
            return text
        if proc.poll() is not None:
            try:
                text = Path(log_path).read_text(errors="replace")
            except OSError:
                text = ""
            if marker in text:
                return text
            break
        time.sleep(0.1)
    stop_headless(proc)
    check(False, f"{label}_FAILED rc={proc.returncode} {marker!r}\n{text[-2000:]}")
    raise AssertionError("unreachable")


def stop_headless(proc):
    if proc is None:
        return
    if proc.poll() is None:
        try:
            os.killpg(proc.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            pass
    try:
        os.killpg(proc.pid, 0)
    except ProcessLookupError:
        return
    raise TestFailure(f"HEADLESS_PROCESS_GROUP_ALIVE pid={proc.pid}")


def check_marker(text, marker, label):
    check(marker in text, f"MISSING_{label} {marker!r}\n{text[-2000:]}")


def wait_playerbot_login(proc, workdir, timeout):
    deadline = time.monotonic() + timeout
    pattern = re.compile(r"Bot .+ logged in - Active spec tab:")
    log_path = workdir / "world_run1.out"
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            raise TestFailure(
                f"WORLDSERVER_EXITED_DURING_PLAYERBOTS rc={proc.returncode}\n"
                f"{tail(workdir / 'world_logs' / 'Server.log')}\n{tail(log_path)}")
        paths = [log_path] + list((workdir / "world_logs").glob("**/*"))
        if pattern.search(read_logs(paths)):
            return
        time.sleep(0.5)
    raise TestFailure(
        f"PLAYERBOTS_LOGIN_TIMEOUT {timeout}s\n"
        f"{tail(workdir / 'world_logs' / 'Server.log')}\n{tail(log_path)}")


def main():
    parser = argparse.ArgumentParser(description="Worldserver real-data runtime verification")
    parser.add_argument("--auth-binary", default=os.environ.get("AUTHSERVER_BIN", str(DEFAULT_AUTH_BINARY)))
    parser.add_argument("--world-binary", default=os.environ.get("WORLDSERVER_BIN", str(DEFAULT_WORLD_BINARY)))
    parser.add_argument("--data-dir", default=os.environ.get("WORLDSERVER_RUNTIME_DATA_DIR", str(DEFAULT_DATA_DIR)))
    parser.add_argument("--placeholder-map", action="append", default=[],
                        help="relative map path to synthesize as a 256-byte zero placeholder if missing")
    parser.add_argument("--world-db", default="world")
    parser.add_argument("--playerbots-db", default="playerbots")
    parser.add_argument("--db-zip", default=None,
                        help=f"import disposable world/playerbots DBs from this zip (e.g. {DEFAULT_DB_ZIP})")
    parser.add_argument("--db-host", default=os.environ.get("MYSQL_HOST", "127.0.0.1"))
    parser.add_argument("--db-port", type=int, default=None)
    parser.add_argument("--db-socket", default="")
    parser.add_argument("--db-user", default="root")
    parser.add_argument("--db-password", default="")
    parser.add_argument("--db-client", default="")
    parser.add_argument("--timeout", type=float, default=90.0)
    parser.add_argument("--playerbots-bots", type=int, default=0,
                        help="enable random playerbots with this bot count (default: disabled)")
    parser.add_argument("--playerbots-timeout", type=float, default=180.0,
                        help="seconds to wait for a bot login when --playerbots-bots is set")
    parser.add_argument("--crash-recovery", action="store_true",
                        help="additionally SIGKILL both servers during an active world session and verify restart recovery")
    args = parser.parse_args()
    if args.db_socket and not Path(args.db_socket).exists():
        args.db_socket = ""
    try:
        maybe_wrap_qdb(args)
    except TestFailure as exc:
        print(f"WORLDSERVER_RUNTIME_FAIL: {exc}")
        return 1
    try:
        if not args.db_client:
            args.db_client = find_client()
        auth_binary = Path(args.auth_binary)
        world_binary = Path(args.world_binary)
        data_dir = Path(args.data_dir)
        db_zip = Path(args.db_zip) if args.db_zip else None
        for rel_value in args.placeholder_map:
            rel = Path(rel_value)
            check(not rel.is_absolute() and ".." not in rel.parts,
                  f"INVALID_PLACEHOLDER_MAP {rel_value}")
        for path, label in ((auth_binary, "AUTH_BINARY"), (world_binary, "WORLD_BINARY"), (HEADLESS, "HEADLESS")):
            check(path.is_file(), f"MISSING_{label} {path}")
        check(data_dir.is_dir(), f"MISSING_DATA_DIR {data_dir}")
        check(AUTH_SQL.is_file(), f"MISSING_AUTH_SCHEMA {AUTH_SQL}")
        check(CHARACTERS_SQL.is_file(), f"MISSING_CHARACTERS_SCHEMA {CHARACTERS_SQL}")
        check(PLAYERBOTS_CHARACTERS_SQL.is_dir(), f"MISSING_PLAYERBOTS_CHARACTERS_SQL {PLAYERBOTS_CHARACTERS_SQL}")
        check(AUTH_CONF_DIST.is_file() and WORLD_CONF_DIST.is_file() and PLAYERBOTS_CONF_DIST.is_file(),
              "MISSING_CONFIG_DIST")
        if db_zip is not None:
            check(db_zip.is_file(), f"MISSING_DB_ZIP {db_zip}")
    except TestFailure as exc:
        print(f"WORLDSERVER_RUNTIME_FAIL: {exc}")
        return 1

    suffix = uuid.uuid4().hex[:8]
    prefix = f"wsrt_{os.getpid()}_{suffix}"
    auth_db = f"{prefix}_auth"
    character_db = f"{prefix}_characters"
    world_db = f"{prefix}_world" if db_zip else args.world_db
    playerbots_db = f"{prefix}_playerbots" if db_zip else args.playerbots_db
    created_dbs = [auth_db, character_db] + ([world_db, playerbots_db] if db_zip else [])
    workdir = Path(tempfile.mkdtemp(prefix="worldserver-runtime.", dir="/tmp"))
    authport = free_port()
    worldport = free_port()
    while worldport == authport:
        worldport = free_port()
    auth_proc = None
    world_proc = None
    results = []
    try:
        for name in created_dbs:
            db_exec(args, f"CREATE DATABASE `{name}` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;")
        import_file(args, AUTH_SQL, auth_db)
        import_file(args, CHARACTERS_SQL, character_db)
        for module_sql in sorted(PLAYERBOTS_CHARACTERS_SQL.glob("*.sql")):
            import_file(args, module_sql, character_db)
        module_char_tables = db_exec(args,
            "SELECT COUNT(*) FROM information_schema.tables "
            f"WHERE table_schema='{character_db}' AND table_name IN "
            "('playerbots_names','playerbots_guild_names','playerbots_arena_team_names');")
        check(module_char_tables == "3",
              f"PLAYERBOTS_CHARACTERS_TABLES value={module_char_tables!r}")
        if db_zip is not None:
            import_zip_member(args, db_zip, "world.sql", world_db)
            import_zip_member(args, db_zip, "playerbots.sql", playerbots_db)
            applied_count = apply_source_updates(args, {
                "auth": auth_db,
                "characters": character_db,
                "world": world_db,
                "playerbots": playerbots_db,
            })
            world_table_count = db_exec(args,
                "SELECT COUNT(*) FROM information_schema.tables "
                f"WHERE table_schema='{world_db}' AND table_type='BASE TABLE';")
            check(world_table_count == "238", f"WORLD_TABLE_COUNT value={world_table_count!r}")
            results.append(f"SOURCE_UPDATES_OK count={applied_count}")
        else:
            world_tables = db_exec(args, f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='{world_db}' AND table_name='creature_template';")
            check(world_tables == "1", f"WORLD_DB_NOT_POPULATED {world_db}")
            playerbots_tables = db_exec(args, f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='{playerbots_db}' AND table_name='ai_playerbot_texts';")
            check(playerbots_tables == "1", f"PLAYERBOTS_DB_NOT_POPULATED {playerbots_db}")

        db_exec(args, f"""
DELETE FROM realmcharacters;
DELETE FROM realmlist;
INSERT INTO realmlist (id, name, address, localAddress, localSubnetMask, icon, flag, timezone, allowedSecurityLevel, population, gamebuild, port)
VALUES (1, 'Synthetic', '127.0.0.1', '127.0.0.1', '255.255.255.0', 0, 0, 0, 0, 0, 18414, {worldport});
DELETE FROM build_info;
INSERT INTO build_info (build, majorVersion, minorVersion, bugfixVersion, hotfixVersion, winChecksumSeed, macChecksumSeed)
VALUES (18414, 5, 4, 8, NULL, NULL, NULL);
INSERT INTO account (username, sha_pass_hash, expansion, v, s, locked, failed_logins, online)
VALUES ('HEADLESS', UPPER(SHA1('HEADLESS:PASS')), 4, '', '', 0, 0, 0);
INSERT INTO realmcharacters (realmid, acctid, numchars)
SELECT 1, id, 0 FROM account WHERE username = 'HEADLESS';
""", db=auth_db)

        build_data_overlay(data_dir, workdir, args.placeholder_map)
        auth_conf = workdir / "authserver.conf"
        world_conf = workdir / "worldserver.conf"
        write_auth_config(auth_conf, workdir, args, authport, auth_db)
        write_world_config(world_conf, workdir, args, worldport, auth_db, character_db, world_db, playerbots_db)
        check(args.playerbots_bots >= 0, f"INVALID_PLAYERBOTS_BOTS {args.playerbots_bots}")
        write_playerbots_config(workdir / "playerbots.conf", args.playerbots_bots)

        def start_pair(tag):
            nonlocal auth_proc, world_proc
            auth_log = workdir / f"auth_{tag}.out"
            auth_proc = start_process([str(auth_binary), "-c", str(auth_conf)], workdir, auth_log)
            wait_ready(auth_proc, authport, args.timeout, auth_log, f"AUTHSERVER_{tag}")
            auth_pidfile = workdir / "authserver.pid"
            check(auth_pidfile.is_file() and auth_pidfile.read_text().strip() == str(auth_proc.pid),
                  f"AUTHSERVER_PIDFILE_MISMATCH_{tag}")
            world_log = workdir / f"world_{tag}.out"
            world_proc = start_process([str(world_binary), "-c", str(world_conf)], workdir, world_log)
            try:
                wait_ready(world_proc, worldport, args.timeout, world_log, f"WORLDSERVER_{tag}")
            except TestFailure as exc:
                server_log = tail(workdir / "world_logs" / "Server.log", lines=120)
                raise TestFailure(f"{exc}\n--- world Server.log ---\n{server_log}") from exc
            world_pidfile = workdir / "worldserver.pid"
            check(world_pidfile.is_file() and world_pidfile.read_text().strip() == str(world_proc.pid),
                  f"WORLDSERVER_PIDFILE_MISMATCH_{tag}")
            flag = db_exec(args, "SELECT flag FROM realmlist WHERE id=1;", db=auth_db)
            check(flag == "0", f"REALM_FLAG_NOT_CLEARED_{tag} value={flag!r}")
            world_logs = [world_log] + list((workdir / "world_logs").glob("**/*"))
            world_text = read_logs(world_logs)
            check("World initialized in" in world_text,
                  f"WORLD_NOT_INITIALIZED_{tag}\n{tail(workdir / 'world_logs' / 'Server.log')}\n{tail(world_log)}")
            check("Load playerbots failed" not in world_text,
                  f"PLAYERBOTS_CONFIG_FAILED_{tag}\n{tail(workdir / 'world_logs' / 'Server.log')}\n{tail(world_log)}")
            return auth_log, world_log

        def stop_pair(tag):
            nonlocal auth_proc, world_proc
            wrc = stop_process(world_proc, timeout=15)
            arc = stop_process(auth_proc, timeout=15)
            world_proc = None
            auth_proc = None
            check(wrc == 0, f"WORLDSERVER_EXIT_{tag} rc={wrc}")
            check(arc == 0, f"AUTHSERVER_EXIT_{tag} rc={arc}")
            check(port_free(worldport), f"WORLDPORT_NOT_RELEASED_{tag} port={worldport}")
            check(port_free(authport), f"AUTHPORT_NOT_RELEASED_{tag} port={authport}")
            flag = db_exec(args, "SELECT flag & 2 FROM realmlist WHERE id=1;", db=auth_db)
            check(flag == "2", f"REALM_NOT_OFFLINE_{tag} value={flag!r}")
            online = db_exec(args, "SELECT online FROM account WHERE username='HEADLESS';", db=auth_db)
            check(online == "0", f"ACCOUNT_STILL_ONLINE_{tag} value={online!r}")

        start_pair("run1")
        results.append("START_READY_PIDFILE_FLAG_OK")

        if args.playerbots_bots:
            wait_playerbot_login(world_proc, workdir, args.playerbots_timeout)
            bot_accounts = int(db_exec(args,
                "SELECT COUNT(*) FROM account WHERE username LIKE 'RNDBOT%';", db=auth_db))
            check(bot_accounts >= 1, f"PLAYERBOTS_ACCOUNT_MISSING count={bot_accounts}")
            bot_chars = int(db_exec(args,
                "SELECT COUNT(*) FROM characters;", db=character_db))
            check(bot_chars >= 1, f"PLAYERBOTS_CHARACTER_MISSING count={bot_chars}")
            results.append(f"PLAYERBOTS_LOGIN_OK bots={args.playerbots_bots}")

        out = run_headless(args, authport, worldport, ["--cmd", "test"])
        check_marker(out, "auth OK account=headless", "AUTH_HANDSHAKE")
        results.append("AUTH_HANDSHAKE_OK")

        out = run_headless(args, authport, worldport, [
            "--cmd", "create", "--create-name", "Headlessa",
            "--create-race", "2", "--create-class", "1"])
        check_marker(out, "CREATE-RESULT code=47 name=CHAR_CREATE_SUCCESS", "CHAR_CREATE")
        check_marker(out, "CREATE-DONE", "CHAR_CREATE_DONE")
        count = db_exec(args, "SELECT COUNT(*) FROM characters WHERE name='Headlessa';", db=character_db)
        check(count == "1", f"CHARACTER_ROW_COUNT value={count!r}")
        results.append("CHAR_CREATE_PERSISTED_OK")

        out = run_headless(args, authport, worldport, [
            "--cmd", "play", "--char", "auto", "--hold", "1",
            "--step", "inventory", "--step", "objects",
            "--step", "quest-log", "--step", "relog",
            "--step", "quest-log"])
        check_marker(out, "LOGIN-OK map=", "WORLD_LOGIN")
        check_marker(out, "[OBJ]", "WORLD_OBJECTS")
        check_marker(out, "OK relog", "REL_LOG")
        check_marker(out, "relog: back in world map=", "REL_LOG_IN")
        check_marker(out, "[QUEST-LOG]", "QUEST_LOG")
        check(out.count("[QUEST-LOG]") >= 2, f"QUEST_LOG_NOT_REPEATED\n{out[-2000:]}")
        check_marker(out, "done, map=", "SESSION_END")
        check("STUCK" not in out and "Traceback" not in out, f"PLAY_ERROR\n{out[-2000:]}")
        count = db_exec(args, "SELECT COUNT(*) FROM characters WHERE name='Headlessa';", db=character_db)
        check(count == "1", f"CHARACTER_LOST_AFTER_PLAY value={count!r}")
        results.append("WORLD_LOGIN_GAMEPLAY_OK")

        stop_pair("run1")
        results.append("GRACEFUL_SHUTDOWN_RELEASE_OK")

        start_pair("run2")
        results.append("REPEAT_START_OK")

        out = run_headless(args, authport, worldport, [
            "--cmd", "play", "--char", "auto", "--hold", "1", "--step", "quest-log"])
        check_marker(out, "LOGIN-OK map=", "REPEAT_WORLD_LOGIN")
        check_marker(out, "[QUEST-LOG]", "REPEAT_QUEST_LOG")
        check_marker(out, "done, map=", "REPEAT_SESSION_END")
        check("STUCK" not in out and "Traceback" not in out, f"REPEAT_PLAY_ERROR\n{out[-2000:]}")
        count = db_exec(args, "SELECT COUNT(*) FROM characters WHERE name='Headlessa';", db=character_db)
        check(count == "1", f"CHARACTER_LOST_AFTER_REPEAT value={count!r}")
        results.append("REPEAT_WORLD_LOGIN_OK")

        stop_pair("run2")
        results.append("REPEAT_GRACEFUL_SHUTDOWN_OK")
        count = db_exec(args, "SELECT COUNT(*) FROM characters WHERE name='Headlessa';", db=character_db)
        check(count == "1", f"CHARACTER_LOST_AFTER_SHUTDOWN value={count!r}")

        if args.crash_recovery:
            start_pair("crash")
            session_log = workdir / "headless_crash.out"
            session = start_headless(args, authport, worldport, [
                "--cmd", "play", "--char", "auto", "--hold", "120"], session_log)
            try:
                wait_headless_marker(session, session_log, "LOGIN-OK map=", 60,
                                     "CRASH_SESSION_LOGIN")
                check(session.poll() is None,
                      f"CRASH_SESSION_EXITED_EARLY rc={session.returncode}")
                deadline = time.monotonic() + 5
                online = ""
                while time.monotonic() < deadline:
                    online = db_exec(args, "SELECT online FROM account WHERE username='HEADLESS';",
                                     db=auth_db)
                    if online == "1":
                        break
                    time.sleep(0.1)
                check(online == "1", f"ACCOUNT_NOT_ONLINE_BEFORE_CRASH value={online!r}")
                char_before = db_exec(args,
                    "SELECT guid, level FROM characters WHERE name='Headlessa';",
                    db=character_db)
                world_pid = world_proc.pid
                auth_pid = auth_proc.pid
                try:
                    os.killpg(world_pid, signal.SIGKILL)
                    os.killpg(auth_pid, signal.SIGKILL)
                except ProcessLookupError as exc:
                    raise TestFailure(f"CRASH_KILL_FAILED: {exc}") from exc
                wrc = world_proc.wait(timeout=10)
                arc = auth_proc.wait(timeout=10)
                world_proc = None
                auth_proc = None
                check(wrc == -signal.SIGKILL, f"WORLDSERVER_NOT_SIGNALED rc={wrc}")
                check(arc == -signal.SIGKILL, f"AUTHSERVER_NOT_SIGNALED rc={arc}")
                for label, pid in (("WORLD", world_pid), ("AUTH", auth_pid)):
                    try:
                        os.killpg(pid, 0)
                    except ProcessLookupError:
                        continue
                    raise TestFailure(f"{label}_PROCESS_GROUP_ALIVE pid={pid}")
            finally:
                stop_headless(session)
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline and not (port_free(worldport) and port_free(authport)):
                time.sleep(0.1)
            check(port_free(worldport) and not port_open(worldport),
                  f"CRASH_WORLDPORT_NOT_RELEASED port={worldport}")
            check(port_free(authport) and not port_open(authport),
                  f"CRASH_AUTHPORT_NOT_RELEASED port={authport}")
            online = db_exec(args, "SELECT online FROM account WHERE username='HEADLESS';", db=auth_db)
            check(online == "1", f"STALE_ONLINE_NOT_PRESENT_AFTER_CRASH value={online!r}")
            char_after = db_exec(args,
                "SELECT guid, level FROM characters WHERE name='Headlessa';",
                db=character_db)
            check(char_after and char_after == char_before,
                  f"CHARACTER_CHANGED_AFTER_CRASH before={char_before!r} after={char_after!r}")
            results.append("CRASH_KILL_PORTS_FREE_OK")

            start_pair("crash-restart")
            online = db_exec(args, "SELECT online FROM account WHERE username='HEADLESS';", db=auth_db)
            check(online == "0", f"STALE_ACCOUNT_ONLINE_AFTER_RECOVERY value={online!r}")
            results.append("CRASH_RESTART_READY_OK")

            out = run_headless(args, authport, worldport, [
                "--cmd", "play", "--char", "auto", "--hold", "1", "--step", "quest-log"])
            check_marker(out, "LOGIN-OK map=", "CRASH_RECOVERY_WORLD_LOGIN")
            check_marker(out, "[QUEST-LOG]", "CRASH_RECOVERY_QUEST_LOG")
            check_marker(out, "done, map=", "CRASH_RECOVERY_SESSION_END")
            check("STUCK" not in out and "Traceback" not in out,
                  f"CRASH_RECOVERY_PLAY_ERROR\n{out[-2000:]}")
            count = db_exec(args, "SELECT COUNT(*) FROM characters WHERE name='Headlessa';", db=character_db)
            check(count == "1", f"CHARACTER_LOST_AFTER_RECOVERY value={count!r}")
            results.append("CRASH_RECOVERY_GAMEPLAY_OK")

            stop_pair("crash-restart")
            results.append("CRASH_RECOVERY_SHUTDOWN_OK")

        print("WORLDSERVER_RUNTIME_PASS steps=" + ",".join(results))
        return 0
    except TestFailure as exc:
        print(f"WORLDSERVER_RUNTIME_FAIL: {exc}")
        return 1
    finally:
        if world_proc is not None:
            stop_process(world_proc, timeout=5)
        if auth_proc is not None:
            stop_process(auth_proc, timeout=5)
        for name in created_dbs:
            try:
                db_exec(args, f"DROP DATABASE IF EXISTS `{name}`;")
            except Exception:
                pass
        shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
