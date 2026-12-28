#!/usr/bin/env python3
"""Verify the Android ARM64 runtime staging tool and staged payload.

Runs the staging tool against the cross-built ARM64 artifacts, checks the
manifest and stripped native-library metadata, validates loopback-only
templates, rejects tampering, and exercises the shipped MariaDB bootstrap SQL
and post-init credential SQL against the Linux 11.8.10 engine.

The payload binaries are ARM64 Android executables and are not executed on the
host. The Linux engine exercise validates shared SQL/support assets only and
is not Android runtime evidence.
"""
import argparse
import importlib.util
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
STAGE_TOOL = REPO / "tools/android_runtime_stage.py"
DEFAULT_MARIADB_BUILD = Path("/work/build/mariadb-android-arm64")
DEFAULT_SERVER_BUILD = Path("/work/build/android-arm64")
DEFAULT_OUTPUT = Path("/work/build/android-runtime-stage")
LINUX_ENGINE = Path("/work/build/mariadb-linux-x64/sql/mariadbd")
LINUX_ADMIN = Path("/work/build/mariadb-linux-x64/client/mariadb-admin")
CLIENT_CANDIDATES = (
    Path("/opt/mariadb/bin/mariadb"),
    Path("/work/build/mariadb-linux-x64/client/mariadb"),
)

EXPECTED_NATIVE_LIBS = {
    "mariadbd": "libmariadbd.so",
    "mariadb": "libmariadb_cli.so",
    "mariadb-admin": "libmariadb_admin.so",
    "my_print_defaults": "libmy_print_defaults.so",
    "authserver": "libauthserver.so",
    "worldserver": "libworldserver.so",
    "companion_db": "libcompanion_db.so",
    "companion_runtime": "libcompanion_runtime.so",
    "companion_backup": "libcompanion_backup.so",
    "companion_data": "libcompanion_data.so",
    "companion_control": "libcompanion_control.so",
    "companion_backend": "libcompanion_backend.so",
    "mapextractor": "libmapextractor.so",
    "vmap4extractor": "libvmap4extractor.so",
    "vmap4assembler": "libvmap4assembler.so",
    "mmaps_generator": "libmmaps_generator.so",
}
EXPECTED_NEEDED = {"libc.so", "libm.so", "libdl.so"}
EXPECTED_NEEDED_SERVER = {"libc.so", "libm.so", "libdl.so", "libz.so"}
PLACEHOLDER_PATTERN = re.compile(r"\{\{([A-Z0-9_]+)\}\}")

SYNTHETIC = {
    "RUNTIME_DIR": "/data/user/0/example.companion/files/runtime",
    "DB_DATA_DIR": "/data/user/0/example.companion/files/db/data",
    "DB_TMP_DIR": "/data/user/0/example.companion/files/db/tmp",
    "DB_SOCKET": "/data/user/0/example.companion/files/run/db.sock",
    "RUN_DIR": "/data/user/0/example.companion/files/run",
    "LOG_DIR": "/data/user/0/example.companion/files/logs",
    "DATA_DIR": "/data/user/0/example.companion/files/game-data",
    "MYSQL_CLI": "/data/app/example.companion/lib/arm64/libmariadb_cli.so",
    "DB_USER": "loaapp",
    "DB_PASSWORD": "SyntheticAppPass123",
    "DB_ROOT_PASSWORD": "SyntheticRootPass456",
    "AUTH_PORT": "3724",
    "WORLD_PORT": "8085",
    "PLAYERBOTS_ENABLED": "0",
    "PLAYERBOTS_RANDOM_AUTOLOGIN": "0",
    "PLAYERBOTS_MIN_RANDOM_BOTS": "0",
    "PLAYERBOTS_MAX_RANDOM_BOTS": "0",
    "PLAYERBOTS_RANDOM_ACCOUNT_COUNT": "0",
    "PLAYERBOTS_ADDCLASS_ACCOUNT_POOL": "0",
    "PLAYERBOTS_RANDOM_LOGIN_AT_STARTUP": "0",
}


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def emit(text=""):
    print(text, flush=True)


def run_capture(cmd, timeout=300, input_text=None, cwd=None):
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout,
                              input=input_text, cwd=str(cwd) if cwd else None)
    except FileNotFoundError as exc:
        raise CheckFailure(f"COMMAND_NOT_FOUND {cmd[0]}: {exc}") from exc
    except subprocess.TimeoutExpired as exc:
        raise CheckFailure(f"COMMAND_TIMEOUT {timeout}s: {' '.join(map(str, cmd))}") from exc
    return proc


def load_tool_module():
    spec = importlib.util.spec_from_file_location("android_runtime_stage", STAGE_TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def render_template(text, values):
    remaining = []
    def replace(match):
        key = match.group(1)
        if key not in values:
            remaining.append(key)
            return match.group(0)
        return values[key]
    rendered = PLACEHOLDER_PATTERN.sub(replace, text)
    check(not remaining, f"UNKNOWN_TEMPLATE_PLACEHOLDERS {sorted(set(remaining))}")
    check("{{" not in rendered and "}}" not in rendered,
          "UNRESOLVED_TEMPLATE_PLACEHOLDER")
    return rendered


def parse_config(text):
    values = {}
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#") or stripped.startswith("[") or "=" not in stripped:
            continue
        key, value = stripped.split("=", 1)
        values[key.strip()] = value.strip()
    return values


def stage_fresh(output, mariadb_build, server_build):
    proc = run_capture([
        sys.executable, str(STAGE_TOOL), "--output", str(output),
        "--mariadb-build", str(mariadb_build),
        "--server-build", str(server_build),
    ])
    check(proc.returncode == 0, f"STAGE_COMMAND_FAILED rc={proc.returncode}\n{proc.stdout[-500:]}\n{proc.stderr[-500:]}")
    check("ANDROID_RUNTIME_STAGE_PASS" in proc.stdout,
          f"STAGE_MARKER_MISSING: {proc.stdout[-300:]}")
    check("cross_build_only=yes" in proc.stdout, "STAGE_MISSING_CROSS_BUILD_LABEL")


def verify_manifest(output):
    manifest_path = output / "manifest.json"
    check(manifest_path.is_file(), "MISSING_MANIFEST")
    text = manifest_path.read_text(encoding="utf-8")
    for forbidden in ("/work/", "/packages/", "/ndk/", "/home/", "run1"):
        check(forbidden not in text, f"MANIFEST_CONTAINS_HOST_PATH {forbidden!r}")
    manifest = json.loads(text)
    check(manifest["schema"] == "loa-android-runtime-stage/v1", "BAD_SCHEMA")
    check(manifest["abi"] == "arm64-v8a", "BAD_ABI")
    check(manifest["android_platform"] == "android-30", "BAD_PLATFORM")
    check(manifest["cross_build_only"] is True, "BAD_CROSS_BUILD_FLAG")
    check(manifest["mariadb_version"] == "11.8.10-MariaDB", "BAD_MARIADB_VERSION")
    check(manifest["apk_packaging"]["extract_native_libs"] is True,
          "EXTRACT_NATIVE_LIBS_NOT_REQUIRED")
    provenance = manifest.get("provenance")
    check(isinstance(provenance, dict), "MISSING_PROVENANCE")
    check(re.fullmatch(r"[0-9a-f]{40}",
                       provenance.get("source_revision", "")) is not None,
          "BAD_PROVENANCE_REVISION")
    check(provenance.get("source_clean") is True, "PROVENANCE_NOT_CLEAN")
    check(isinstance(provenance.get("submodules"), dict),
          "BAD_PROVENANCE_SUBMODULES")
    check(provenance.get("sdk", {}).get("abi") == "arm64-v8a" and
          provenance.get("sdk", {}).get("platform") == "android-30",
          "BAD_PROVENANCE_SDK")
    check(re.fullmatch(r"[0-9a-f]{64}",
                       provenance.get("strip_tool", {}).get("sha256", ""))
          is not None, "BAD_PROVENANCE_STRIP")
    artifacts = manifest["artifacts"]
    check(set(artifacts) == set(EXPECTED_NATIVE_LIBS), "NATIVE_LIB_SET_MISMATCH")
    for name, lib_name in EXPECTED_NATIVE_LIBS.items():
        info = artifacts[name]
        check(Path(info["path"]).name == lib_name, f"BAD_NATIVE_LIB_NAME {name}")
        check(info["path"] == f"lib/arm64-v8a/{lib_name}",
              f"BAD_NATIVE_LIB_PATH {name}")
        expected_needed = (EXPECTED_NEEDED_SERVER if name in (
            "authserver", "worldserver", "mapextractor", "vmap4extractor",
            "vmap4assembler", "mmaps_generator") else EXPECTED_NEEDED)
        check(set(info["needed"]) == expected_needed,
              f"BAD_NEEDED_LIBS {name}: {info['needed']}")
        check(info["stripped"] is True, f"NOT_STRIPPED_MANIFEST {name}")
        path = output / info["path"]
        check(path.is_file() and os.access(path, os.X_OK), f"MISSING_STAGED_LIB {name}")
        check(path.stat().st_size == info["size"], f"SIZE_MISMATCH {name}")
        check(path.stat().st_size < 100 * 1024 * 1024, f"LIB_TOO_LARGE {name}")
        if name == "companion_db":
            check(b"COMPANION_DB_INIT_OK" in path.read_bytes(),
                  "COMPANION_DB_HELPER_MARKER_MISSING")
        if name == "companion_runtime":
            check(b"COMPANION_RUNTIME_READY" in path.read_bytes(),
                  "COMPANION_RUNTIME_HELPER_MARKER_MISSING")
        if name == "companion_backup":
            check(b"COMPANION_BACKUP_OK" in path.read_bytes(),
                  "COMPANION_BACKUP_HELPER_MARKER_MISSING")
        if name == "companion_data":
            check(b"COMPANION_DATA_STAGE_OK" in path.read_bytes(),
                  "COMPANION_DATA_HELPER_MARKER_MISSING")
        if name == "companion_control":
            check(b"NON_LOOPBACK_BIND" in path.read_bytes() and
                  b"loa-control-pair-failures/v1" in path.read_bytes(),
                  "COMPANION_CONTROL_HELPER_MARKER_MISSING")
        if name == "companion_backend":
            check(b"COMPANION_BACKEND_CONFIG" in path.read_bytes() and
                  b"START_TIMEOUT" in path.read_bytes(),
                  "COMPANION_BACKEND_HELPER_MARKER_MISSING")
        check((output / "licenses" / "MariaDB-COPYING").is_file(),
              "MISSING_MARIADB_LICENSE")
    auth_sql = output / "sql/base/auth.sql"
    char_sql = output / "sql/base/characters.sql"
    check(auth_sql.is_file() and char_sql.is_file(), "MISSING_BASE_SQL")
    check((output / "sql/updates/world").is_dir(), "MISSING_WORLD_UPDATES")
    check((output / "modules/mod_playerbots/data/sql/playerbots/base").is_dir(),
          "MISSING_PLAYERBOTS_SQL")
    for notice in ("COMPONENTS.txt", "Project-COPYING", "MariaDB-COPYING",
                   "MariaDB-Connector-C-COPYING.LIB", "OpenSSL-LICENSE.txt",
                   "wolfSSL-COPYING", "wolfSSL-LICENSING",
                   "PCRE2-LICENCE.md", "zlib-LICENSE", "Boost-LICENSE_1_0.txt",
                   "Readline-COPYING", "GPL-3.0.txt", "AGPL-3.0.txt",
                   "MariaDB-THIRDPARTY.txt", "NDK-sysroot-NOTICE.txt",
                   "THIRD-PARTY-NOTICES.txt", "Recast-License.txt",
                   "SFMT-LICENSE.txt", "bzip2-LICENSE", "fmt-LICENSE.rst"):
        check((output / "licenses" / notice).is_file(), f"MISSING_LICENSE_ASSET {notice}")
    return manifest


# The libraries in the link command of each program, and how the notice names
# them. The project's own ones need no notice of their own.
OWN_LIBRARIES = {"common", "database", "shared", "game", "modules", "scripts"}
NOTICE_OF_LIBRARY = {
    "Detour": "Recast and Detour", "Recast": "Recast and Detour",
    "boost": "Boost 1.89.0", "bzip2": "bzip2 1.0.6",
    "crypto": "OpenSSL 3.5.10", "ssl": "OpenSSL 3.5.10", "fmt": "fmt",
    "g3dlib": "G3D", "gsoap": "gSOAP", "lua": "Lua",
    "mariadb": "MariaDB Connector/C", "readline": "GNU Readline 8.3",
    "sfmt": "SFMT", "storm": "StormLib", "z": "zlib",
}


def check_linked_libraries(server_build):
    """Every library that is compiled in is named, for the right programs."""
    tool = load_tool_module()
    libraries = tool.COMPONENT_NOTICES.split(
        "The libraries compiled into them:")[1]
    tools_build = Path(f"{server_build}-tools")
    for build, programs in ((server_build, ("authserver", "worldserver")),
                            (tools_build, ("mapextractor", "vmap4extractor",
                                           "vmap4assembler",
                                           "mmaps_generator"))):
        for program in programs:
            proc = run_capture(["ninja", "-C", str(build), "-t", "commands",
                                program])
            check(proc.returncode == 0, f"LINK_COMMAND {program}")
            linked = set(re.findall(r"/?lib([A-Za-z0-9_]+)\.a\b",
                                    proc.stdout.splitlines()[-1]))
            check("z" in linked, f"LINK_COMMAND_EMPTY {program}")
            for library in sorted(linked - OWN_LIBRARIES):
                name = NOTICE_OF_LIBRARY.get(library.split("_")[0])
                check(name is not None and name in libraries,
                      f"LIBRARY_WITHOUT_NOTICE {program} {library}")
                if program == "mapextractor":
                    check(library in ("bzip2", "storm", "z"),
                          f"NOTICE_PROGRAMS_OUTDATED {program} {library}")


def check_templates(output):
    templates = output / "templates"
    names = ("mariadb.cnf.in", "authserver.conf.in", "worldserver.conf.in",
             "post-init.sql.in", "playerbots.conf.in")
    for name in names:
        check((templates / name).is_file(), f"MISSING_TEMPLATE {name}")
    rendered = {}
    for name in names:
        text = (templates / name).read_text(encoding="utf-8")
        rendered[name] = render_template(text, SYNTHETIC)

    mariadb = parse_config(rendered["mariadb.cnf.in"])
    check(mariadb.get("skip-networking") is None, "SKIP_NETWORKING_SHOULD_BE_FLAG")
    check("skip-networking" in rendered["mariadb.cnf.in"], "MISSING_SKIP_NETWORKING")
    check(mariadb.get("bind-address") == "127.0.0.1", "DB_BIND_NOT_LOOPBACK")
    check(mariadb.get("socket") == SYNTHETIC["DB_SOCKET"], "DB_SOCKET_TEMPLATE")
    check(mariadb.get("datadir") == SYNTHETIC["DB_DATA_DIR"], "DB_DATADIR_TEMPLATE")
    check(mariadb.get("lc-messages-dir", "").endswith("/share/mariadb"),
          "DB_MESSAGES_DIR_TEMPLATE")
    check("0.0.0.0" not in rendered["mariadb.cnf.in"], "DB_TEMPLATE_WILDCARD")
    check("root" not in rendered["mariadb.cnf.in"], "DB_TEMPLATE_ROOT_ACCOUNT")

    auth = parse_config(rendered["authserver.conf.in"])
    world = parse_config(rendered["worldserver.conf.in"])
    check(auth["BindIP"] == '"127.0.0.1"', "AUTH_BIND_NOT_LOOPBACK")
    check(world["BindIP"] == '"127.0.0.1"', "WORLD_BIND_NOT_LOOPBACK")
    check(world["Ra.Enable"] == "0", "WORLD_REMOTE_ACCESS_ENABLED")
    check(world["Ra.IP"] == '"127.0.0.1"', "WORLD_RA_NOT_LOOPBACK")
    check(world["SOAP.Enabled"] == "0", "WORLD_SOAP_ENABLED")
    check(world["SOAP.IP"] == '"127.0.0.1"', "WORLD_SOAP_NOT_LOOPBACK")
    check(world.get("Logger.playerbots") == "3,Console Server",
          "WORLD_PLAYERBOTS_LOGGER_TEMPLATE")
    check(auth["Updates.EnableDatabases"] == "1", "AUTH_UPDATES_DISABLED")
    check(auth["Updates.AutoSetup"] == "1", "AUTH_AUTOSETUP_DISABLED")
    check(world["Updates.EnableDatabases"] == "15", "WORLD_UPDATES_DISABLED")
    check(world["Updates.AutoSetup"] == "1", "WORLD_AUTOSETUP_DISABLED")
    check(world["WorldServerPort"] == "8085", "WORLD_PORT_TEMPLATE")
    check(auth["RealmServerPort"] == "3724", "AUTH_PORT_TEMPLATE")
    check(world["DataDir"] == f'"{SYNTHETIC["DATA_DIR"]}/"', "WORLD_DATADIR_TEMPLATE")
    check(world["SourceDirectory"] == f'"{SYNTHETIC["RUNTIME_DIR"]}"',
          "WORLD_SOURCE_TEMPLATE")
    check(auth["MySQLExecutable"] == f'"{SYNTHETIC["MYSQL_CLI"]}"',
          "AUTH_MYSQL_CLI_TEMPLATE")
    check(world["MySQLExecutable"] == f'"{SYNTHETIC["MYSQL_CLI"]}"',
          "WORLD_MYSQL_CLI_TEMPLATE")
    for key, dbname in (("LoginDatabaseInfo", "auth"),
                        ("WorldDatabaseInfo", "world"),
                        ("CharacterDatabaseInfo", "characters"),
                        ("PlayerbotsDatabaseInfo", "playerbots")):
        expected = (f'".;{SYNTHETIC["DB_SOCKET"]};{SYNTHETIC["DB_USER"]};'
                    f'{SYNTHETIC["DB_PASSWORD"]};{dbname}"')
        check(world[key] == expected, f"WORLD_DB_INFO_TEMPLATE {key}: {world[key]}")
    check(auth["LoginDatabaseInfo"] ==
          f'".;{SYNTHETIC["DB_SOCKET"]};{SYNTHETIC["DB_USER"]};'
          f'{SYNTHETIC["DB_PASSWORD"]};auth"', "AUTH_DB_INFO_TEMPLATE")
    for label, text in (("auth", rendered["authserver.conf.in"]),
                        ("world", rendered["worldserver.conf.in"])):
        active = "\n".join(
            line for line in text.splitlines()
            if not line.lstrip().startswith("#")
        )
        check("0.0.0.0" not in active, f"{label}_CONFIG_WILDCARD")
        check("root;root" not in active, f"{label}_CONFIG_DEFAULT_ROOT_CREDENTIALS")

    playerbots = parse_config(rendered["playerbots.conf.in"])
    for key, value in (
        ("AiPlayerbot.Enabled", "0"),
        ("AiPlayerbot.RandomBotAutologin", "0"),
        ("AiPlayerbot.MinRandomBots", "0"),
        ("AiPlayerbot.MaxRandomBots", "0"),
        ("AiPlayerbot.RandomBotGuildCount", "0"),
        ("AiPlayerbot.RandomBotAccountCount", "0"),
        ("AiPlayerbot.AddClassAccountPoolSize", "0"),
        ("AiPlayerbot.RandomBotLoginAtStartup", "0"),
        ("AiPlayerbot.RandomBotRandomPassword", "1"),
    ):
        check(playerbots.get(key) == value,
              f"PLAYERBOTS_TEMPLATE_BAD {key}: {playerbots.get(key)!r}")

    post_init = rendered["post-init.sql.in"]
    for marker in ("CREATE DATABASE IF NOT EXISTS `auth`",
                   "CREATE DATABASE IF NOT EXISTS `characters`",
                   "CREATE DATABASE IF NOT EXISTS `world`",
                   "CREATE DATABASE IF NOT EXISTS `playerbots`",
                   f"CREATE USER IF NOT EXISTS '{SYNTHETIC['DB_USER']}'@'localhost'",
                   "GRANT ALL PRIVILEGES ON `auth`.*",
                   "ALTER USER 'root'@'localhost'",
                   "DROP USER IF EXISTS 'root'@'127.0.0.1'",
                   "DROP USER IF EXISTS 'root'@'::1'"):
        check(marker in post_init, f"POST_INIT_MARKER_MISSING {marker!r}")
    return rendered



def check_dist_defaults():
    specs = {
        "src/server/authserver/authserver.conf.dist": {
            "BindIP": '"127.0.0.1"',
        },
        "src/server/worldserver/worldserver.conf.dist": {
            "BindIP": '"127.0.0.1"',
            "Ra.IP": '"127.0.0.1"',
        },
    }
    for rel, expected in specs.items():
        path = REPO / rel
        check(path.is_file(), f"MISSING_DIST_CONFIG {rel}")
        active = [line for line in path.read_text(errors="replace").splitlines()
                  if not line.lstrip().startswith("#")]
        active_map = {}
        for line in active:
            if "=" in line:
                key, value = line.split("=", 1)
                active_map[key.strip()] = value.strip()
        for key, value in expected.items():
            check(active_map.get(key) == value,
                  f"DIST_DEFAULT_NOT_LOOPBACK {rel}: {key}={active_map.get(key)!r}")
        check(not any("0.0.0.0" in line for line in active),
              f"DIST_WILDCARD_DEFAULT {rel}")
    return len(specs)


def check_tamper(output, tool_module):
    target = output / "templates/mariadb.cnf.in"
    original = target.read_bytes()
    try:
        tampered = bytearray(original)
        tampered[0] ^= 0x01
        target.write_bytes(bytes(tampered))
        try:
            tool_module.verify_stage(output)
            raise CheckFailure("TAMPER_NOT_DETECTED")
        except tool_module.StageFailure as exc:
            check("MANIFEST_HASH_MISMATCH" in str(exc),
                  f"TAMPER_WRONG_ERROR: {exc}")
    finally:
        target.write_bytes(original)

    stray = output / "stray.tmp"
    try:
        stray.write_text("unexpected")
        try:
            tool_module.verify_stage(output)
            raise CheckFailure("EXTRA_FILE_NOT_DETECTED")
        except tool_module.StageFailure as exc:
            check("STAGE_UNEXPECTED_FILE" in str(exc),
                  f"EXTRA_FILE_WRONG_ERROR: {exc}")
    finally:
        if stray.exists():
            stray.unlink()

    link = output / "stray-link"
    try:
        link.symlink_to("templates")
        try:
            tool_module.verify_stage(output)
            raise CheckFailure("SYMLINK_NOT_DETECTED")
        except tool_module.StageFailure as exc:
            check("SYMLINK" in str(exc), f"SYMLINK_WRONG_ERROR: {exc}")
    finally:
        if link.is_symlink() or link.exists():
            link.unlink()

    tool_module.verify_stage(output)

    with tempfile.TemporaryDirectory(prefix="stage-symlink-", dir="/tmp") as tmp:
        root = Path(tmp)
        (root / "tree").mkdir()
        (root / "tree/file").write_text("x")
        (root / "tree/link").symlink_to("file")
        files = []
        try:
            tool_module.copy_safe_tree(root, root / "out", "tree", files)
            raise CheckFailure("TREE_SYMLINK_NOT_REJECTED")
        except tool_module.StageFailure as exc:
            check("SYMLINK" in str(exc), f"TREE_SYMLINK_WRONG_ERROR: {exc}")


def find_client():
    for candidate in CLIENT_CANDIDATES:
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return candidate
    raise CheckFailure("MISSING_SQL_CLIENT_FOR_BOOTSTRAP_CHECK")


def wait_for_server(client, sock, proc, password=None, timeout=25):
    deadline = time.time() + timeout
    last = ""
    cmd = [str(client), "--no-defaults", "--protocol=socket",
           f"--socket={sock}", "-u", "root", "-N", "-B"]
    if password is not None:
        cmd.append(f"-p{password}")
    cmd.extend(["-e", "SELECT 1"])
    while time.time() < deadline:
        if proc.poll() is not None:
            raise CheckFailure(f"SERVER_EXITED_EARLY rc={proc.returncode}")
        probe = run_capture(cmd, timeout=5)
        if probe.returncode == 0 and probe.stdout.strip() == "1":
            return
        last = probe.stderr.strip()
        time.sleep(0.25)
    raise CheckFailure(f"SERVER_NOT_READY: {last}")


def client_query(client, sock, sql, user="root", password=None, db=None, timeout=15):
    cmd = [str(client), "--no-defaults", "--protocol=socket", f"--socket={sock}",
           "-u", user, "-N", "-B"]
    if password is not None:
        cmd.append(f"-p{password}")
    if db:
        cmd.append(db)
    cmd.extend(["-e", sql])
    return run_capture(cmd, timeout=timeout)


def stop_server(admin, sock, user, password, proc, timeout=20):
    cmd = [str(admin), "--no-defaults", "--protocol=socket", f"--socket={sock}",
           "-u", user, f"-p{password}", "shutdown"]
    proc_cmd = run_capture(cmd, timeout=timeout)
    check(proc_cmd.returncode == 0,
          f"SHUTDOWN_COMMAND_FAILED rc={proc_cmd.returncode}: {proc_cmd.stderr.strip()}")
    try:
        rc = proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)
        raise CheckFailure("SERVER_DID_NOT_STOP_GRACEFULLY")
    check(rc == 0, f"UNEXPECTED_SERVER_EXIT rc={rc}")


def exercise_bootstrap_assets(output, rendered):
    engine = LINUX_ENGINE
    admin = LINUX_ADMIN
    client = find_client()
    for path in (engine, admin):
        check(path.is_file(), f"MISSING_LINUX_ENGINE_BINARY {path}")

    manifest = json.loads((output / "manifest.json").read_text())
    bootstrap = output / "share/mariadb/bootstrap.sql"
    check(bootstrap.is_file(), "MISSING_BOOTSTRAP_SQL")
    bootstrap_text = bootstrap.read_text(encoding="utf-8")
    check("@current_hostname" not in bootstrap_text,
          "BOOTSTRAP_CONTAINS_HOSTNAME_REFERENCE")
    check("SET @auth_root_socket=NULL;" in bootstrap_text,
          "BOOTSTRAP_MISSING_ROOT_MODE")
    check(manifest["bootstrap_sql"]["sha256"] ==
          subprocess.run(["sha256sum", str(bootstrap)], capture_output=True,
                         text=True).stdout.split()[0],
          "BOOTSTRAP_SHA_MANIFEST_MISMATCH")
    source_names = [item["name"] for item in manifest["bootstrap_sql"]["sources"]]
    check(source_names == [
        "mariadb_system_tables.sql", "mariadb_performance_tables.sql",
        "mariadb_system_tables_data.sql", "fill_help_tables.sql",
        "maria_add_gis_sp_bootstrap.sql", "mariadb_sys_schema.sql",
    ], f"BAD_BOOTSTRAP_SOURCES {source_names}")

    root_password = SYNTHETIC["DB_ROOT_PASSWORD"]
    app_password = SYNTHETIC["DB_PASSWORD"]
    app_user = SYNTHETIC["DB_USER"]

    runtime = output
    with tempfile.TemporaryDirectory(prefix="ars-run-", dir="/tmp") as tmpdir:
        tmp = Path(tmpdir)
        os.chmod(tmp, 0o700)
        run_dir = tmp / "run"
        tmp_dir = tmp / "tmp"
        data_dir = tmp / "data"
        for directory in (run_dir, tmp_dir, data_dir):
            directory.mkdir()
        sock = str(tmp / "db.sock")
        check(len(sock) < 95, "TEST_SOCKET_PATH_TOO_LONG")
        config_path = tmp / "my.cnf"
        values = dict(SYNTHETIC)
        values.update({
            "RUNTIME_DIR": str(runtime),
            "DB_DATA_DIR": str(data_dir),
            "DB_TMP_DIR": str(tmp_dir),
            "DB_SOCKET": sock,
            "RUN_DIR": str(run_dir),
        })
        config_path.write_text(render_template(
            (runtime / "templates/mariadb.cnf.in").read_text(), values))

        proc = run_capture([
            str(engine), "--no-defaults", "--bootstrap",
            f"--basedir={runtime}", f"--datadir={data_dir}",
            f"--lc-messages-dir={runtime / 'share/mariadb'}",
            f"--plugin-dir={runtime / 'plugins'}",
            f"--tmpdir={tmp_dir}", "--log-warnings=0",
            "--enforce-storage-engine=", "--max_allowed_packet=8M",
            "--net_buffer_length=16K",
        ], input_text=bootstrap_text, timeout=120)
        check(proc.returncode == 0,
              f"BOOTSTRAP_FAILED rc={proc.returncode}: {proc.stderr[-500:]}")
        check((data_dir / "mysql").is_dir(), "BOOTSTRAP_NO_MYSQL_DIR")
        upgrade_info = (runtime / "share/mariadb/mariadb_upgrade_info").read_text()
        check(upgrade_info == "11.8.10-MariaDB", "BAD_UPGRADE_INFO_ASSET")
        (data_dir / "mariadb_upgrade_info").write_text(upgrade_info)

        server = subprocess.Popen(
            [str(engine), f"--defaults-file={config_path}"],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        try:
            wait_for_server(client, sock, server)
            query = client_query(
                client, sock,
                "SELECT VERSION(), @@skip_networking, @@port, @@bind_address")
            check(query.returncode == 0, f"VERSION_QUERY_FAILED {query.stderr}")
            version, skip_net, port, bind_addr = query.stdout.strip().split("\t")
            check(version.startswith("11.8.10-MariaDB"), f"BAD_ENGINE_VERSION {version}")
            check(skip_net == "1", f"NETWORKING_NOT_DISABLED skip_networking={skip_net}")
            check(port == "0", f"UNEXPECTED_DB_PORT {port}")
            check(bind_addr == "127.0.0.1", f"DB_BIND_NOT_LOOPBACK {bind_addr}")

            hosts = client_query(
                client, sock,
                "SELECT User,Host FROM mysql.global_priv ORDER BY User,Host")
            check(hosts.returncode == 0, f"GRANT_QUERY_FAILED {hosts.stderr}")
            rows = [line.split("\t") for line in hosts.stdout.splitlines() if line]
            check(any(row == ["root", "localhost"] for row in rows),
                  "BOOTSTRAP_MISSING_ROOT_LOCALHOST")
            allowed_bootstrap = {
                ("root", "localhost"), ("root", "127.0.0.1"),
                ("root", "::1"), ("mariadb.sys", "localhost"),
            }
            check({tuple(row) for row in rows} <= allowed_bootstrap,
                  f"BOOTSTRAP_UNEXPECTED_ACCOUNTS {rows}")

            post = rendered["post-init.sql.in"]
            applied = run_capture(
                [str(client), "--no-defaults", "--protocol=socket",
                 f"--socket={sock}", "-u", "root"], input_text=post, timeout=30)
            check(applied.returncode == 0,
                  f"POST_INIT_FAILED rc={applied.returncode}: {applied.stderr[-400:]}")

            no_pass = client_query(client, sock, "SELECT 1")
            check(no_pass.returncode != 0 and "Access denied" in no_pass.stderr,
                  "ROOT_PASSWORDLESS_LOGIN_STILL_ALLOWED")

            hosts = client_query(
                client, sock,
                "SELECT User,Host FROM mysql.global_priv WHERE Host <> 'localhost'",
                password=root_password)
            check(hosts.returncode == 0 and not hosts.stdout.strip(),
                  f"REMOTE_LOCAL_ACCOUNTS_REMAIN {hosts.stdout!r} {hosts.stderr!r}")

            app = client_query(
                client, sock,
                "CREATE TABLE stage_probe (id INT PRIMARY KEY, note VARCHAR(32));"
                "INSERT INTO stage_probe VALUES (1, 'persisted');",
                user=app_user, password=app_password, db="auth")
            check(app.returncode == 0, f"APP_USER_QUERY_FAILED {app.stderr}")
            denied = client_query(
                client, sock, "CREATE DATABASE forbidden_probe",
                user=app_user, password=app_password)
            check(denied.returncode != 0 and "Access denied" in denied.stderr,
                  f"APP_USER_OVERPRIVILEGED {denied.returncode}")
            denied_mysql = client_query(
                client, sock, "CREATE TABLE mysql.probe (id INT)",
                user=app_user, password=app_password)
            check(denied_mysql.returncode != 0 and
                  "denied" in denied_mysql.stderr.lower(),
                  f"APP_USER_CAN_WRITE_MYSQL_SCHEMA {denied_mysql.returncode} "
                  f"{denied_mysql.stderr.strip()}")

            stop_server(admin, sock, "root", root_password, server)
        finally:
            if server.poll() is None:
                server.kill()
                server.wait(timeout=10)

        restarted = subprocess.Popen(
            [str(engine), f"--defaults-file={config_path}"],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        try:
            wait_for_server(client, sock, restarted, root_password)
            persisted = client_query(
                client, sock, "SELECT note FROM stage_probe WHERE id=1",
                user=app_user, password=app_password, db="auth")
            check(persisted.returncode == 0 and persisted.stdout.strip() == "persisted",
                  f"RESTART_PERSISTENCE_FAILED {persisted.stdout!r} {persisted.stderr!r}")
            no_pass = client_query(client, sock, "SELECT 1")
            check(no_pass.returncode != 0, "RESTART_ROOT_PASSWORD_LOST")
            stop_server(admin, sock, "root", root_password, restarted)
        finally:
            if restarted.poll() is None:
                restarted.kill()
                restarted.wait(timeout=10)
    return "persistence=ok socket_only=yes least_privilege=ok"


ACCOUNT_SEED_RE = re.compile(
    rb"^insert\s+into\s+(?:`?[a-z0-9_]+`?\.)?`?(account(?:_access)?)`?"
    rb"(?:[\s(]|$)")
LEGACY_ACCOUNT_MARKERS = (
    b"account-ensure-admin",
    b"COMPANION_DB_ADMIN_OK",
    b"ADMIN_PROVISION_FAILED",
    b"provision_default_admin",
)


def find_account_provisioning(output):
    hits = []
    for path in sorted(Path(output).rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(output).as_posix()
        if rel.startswith("sql/") or rel.startswith("templates/"):
            data = path.read_bytes()
            for marker in LEGACY_ACCOUNT_MARKERS:
                if marker in data:
                    hits.append(f"{rel}:{marker.decode('ascii')}")
            for line in data.splitlines():
                if ACCOUNT_SEED_RE.match(line.strip().lower()):
                    hits.append(f"{rel}:seed")
        if path.name == "libcompanion_db.so":
            data = path.read_bytes()
            for marker in LEGACY_ACCOUNT_MARKERS:
                if marker in data:
                    hits.append(f"{rel}:{marker.decode('ascii')}")
    return hits


def run_stage_tool(arguments):
    return subprocess.run(
        [sys.executable, str(STAGE_TOOL)] + [str(arg) for arg in arguments],
        text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)


def check_source_freshness(output, args):
    fresh = run_stage_tool([
        "--check", "--verify-sources", "--output", output,
        "--mariadb-build", args.mariadb_build,
        "--server-build", args.server_build,
    ])
    check(fresh.returncode == 0 and
          "ANDROID_RUNTIME_STAGE_SOURCE_VERIFY_PASS" in fresh.stdout,
          f"SOURCE_VERIFY_FAILED {fresh.stdout.strip()[-500:]}")
    manifest_path = Path(output) / "manifest.json"
    original = manifest_path.read_bytes()
    try:
        manifest = json.loads(original)
        manifest["artifacts"]["companion_db"]["source_sha256"] = "0" * 64
        manifest_path.write_text(
            json.dumps(manifest, indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        stale = run_stage_tool([
            "--check", "--verify-sources", "--output", output,
            "--mariadb-build", args.mariadb_build,
            "--server-build", args.server_build,
        ])
        check(stale.returncode != 0 and
              "SOURCE_HASH_MISMATCH companion_db" in stale.stdout,
              f"STALE_SOURCE_ACCEPTED {stale.stdout.strip()[-500:]}")

        manifest = json.loads(original)
        manifest["provenance"]["source_revision"] = "0" * 40
        manifest_path.write_text(
            json.dumps(manifest, indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        stale_rev = run_stage_tool([
            "--check", "--verify-sources", "--output", output,
            "--mariadb-build", args.mariadb_build,
            "--server-build", args.server_build,
        ])
        check(stale_rev.returncode != 0 and
              "STAGE_SOURCE_REVISION_STALE" in stale_rev.stdout,
              f"STALE_REVISION_ACCEPTED {stale_rev.stdout.strip()[-500:]}")
    finally:
        manifest_path.write_bytes(original)


def main():
    parser = argparse.ArgumentParser(description="Android ARM64 runtime staging checks")
    parser.add_argument("--mariadb-build", default=str(DEFAULT_MARIADB_BUILD))
    parser.add_argument("--server-build", default=str(DEFAULT_SERVER_BUILD))
    parser.add_argument("--keep", action="store_true",
                        help="keep the temporary staged output directory")
    parser.add_argument("--report", default="")
    args = parser.parse_args()
    lines = []

    def emit_both(text=""):
        emit(text)
        lines.append(text)

    temp_root = Path(tempfile.mkdtemp(prefix="ars-stage-", dir="/tmp"))
    try:
        output = temp_root / "android-runtime-stage"
        stage_fresh(output, Path(args.mariadb_build), Path(args.server_build))
        manifest = verify_manifest(output)
        hits = find_account_provisioning(output)
        check(not hits,
              f"STAGE_ACCOUNT_PROVISIONING_PRESENT {hits[:5]}")
        emit_both(f"stage_files={manifest['file_count']} "
                  f"stage_bytes={manifest['total_bytes']} "
                  f"native_libs={len(manifest['artifacts'])} "
                  "account_provisioning=none")
        for name in sorted(manifest["artifacts"]):
            info = manifest["artifacts"][name]
            emit_both(f"native_lib_{name}={info['path']} size={info['size']} "
                      f"needed={','.join(info['needed'])} stripped=yes")

        check_linked_libraries(Path(args.server_build))
        emit_both("linked_libraries=all_with_notice")

        rendered = check_templates(output)
        check_dist_defaults()
        emit_both("templates=ok loopback_only=yes socket_only_db=yes "
                  "updates_enabled=yes remote_access_disabled=yes "
                  "dist_defaults_loopback=yes")

        tool_module = load_tool_module()
        check_tamper(output, tool_module)
        emit_both("manifest_integrity=ok tamper_detected=yes extra_file_rejected=yes "
                  "symlink_rejected=yes")
        check_source_freshness(output, args)
        emit_both("source_freshness=ok restrip=ok stale_source_rejected=yes")

        bootstrap_result = exercise_bootstrap_assets(output, rendered)
        emit_both(f"bootstrap_sql=ok linux_engine=11.8.10 {bootstrap_result} "
                  f"cross_build_only=yes")
        emit_both("ANDROID_RUNTIME_STAGE_CHECK_PASS stage_files="
                  f"{manifest['file_count']} native_libs={len(manifest['artifacts'])} "
                  "cross_build_only=yes")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 0
    except CheckFailure as exc:
        emit_both(f"ANDROID_RUNTIME_STAGE_CHECK_FAIL: {exc}")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 1
    finally:
        if args.keep:
            emit(f"kept_temp_output={temp_root}")
        else:
            shutil.rmtree(temp_root, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
