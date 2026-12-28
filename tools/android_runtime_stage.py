#!/usr/bin/env python3
"""Stage the Android ARM64 server runtime payload and manifests.

Takes the cross-built ARM64 MariaDB and auth/world binaries, strips debug
information into APK native-library names, copies the minimal MariaDB runtime
assets plus the SQL trees needed by the DB updater, generates loopback-only
configuration templates, and writes a deterministic integrity manifest.

This is packaging/staging evidence only. It does not execute the Android
binaries or establish Android runtime readiness.
"""
import argparse
import hashlib
import importlib.util
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_MARIADB_BUILD = Path("/work/build/mariadb-android-arm64")
DEFAULT_SERVER_BUILD = Path("/work/build/android-arm64")
DEFAULT_COMPANION_BUILD = Path("/work/build/android-companion")
DEFAULT_TOOLS_BUILD = Path("/work/build/android-arm64-tools")
DEFAULT_NDK_ROOT = Path("/ndk")
DEFAULT_OUTPUT = Path("/work/build/android-runtime-stage")

EXPECTED_ABI = "arm64-v8a"
EXPECTED_PLATFORM = "android-30"
MARIADB_VERSION = "11.8.10-MariaDB"
MIN_LOAD_ALIGN = 0x4000
EM_AARCH64 = 183
ET_DYN = 3
ALLOWED_NEEDED = {"libc.so", "libm.so", "libdl.so", "libz.so"}
STRIPPED_SECTIONS = (".symtab", ".debug_info", ".debug_line", ".debug_abbrev",
                     ".debug_str", ".debug_ranges")
PROTECTED_DIRTY_PATHS = ("tests/loader_inputs_check.py",)

NATIVE_BINARIES = (
    ("mariadbd", "libmariadbd.so", "mariadb", "sql/mariadbd"),
    ("mariadb", "libmariadb_cli.so", "mariadb", "client/mariadb"),
    ("mariadb-admin", "libmariadb_admin.so", "mariadb", "client/mariadb-admin"),
    ("my_print_defaults", "libmy_print_defaults.so", "mariadb",
     "extra/my_print_defaults"),
    ("authserver", "libauthserver.so", "server",
     "src/server/authserver/authserver"),
    ("worldserver", "libworldserver.so", "server",
     "src/server/worldserver/worldserver"),
    ("companion_db", "libcompanion_db.so", "companion", "companion_db"),
    ("companion_runtime", "libcompanion_runtime.so", "companion",
     "companion_runtime"),
    ("companion_backup", "libcompanion_backup.so", "companion",
     "companion_backup"),
    ("companion_data", "libcompanion_data.so", "companion", "companion_data"),
    ("companion_control", "libcompanion_control.so", "companion",
     "companion_control"),
    ("companion_backend", "libcompanion_backend.so", "companion",
     "companion_backend"),
    ("mapextractor", "libmapextractor.so", "tools",
     "src/tools/map_extractor/mapextractor"),
    ("vmap4extractor", "libvmap4extractor.so", "tools",
     "src/tools/vmap4_extractor/vmap4extractor"),
    ("vmap4assembler", "libvmap4assembler.so", "tools",
     "src/tools/vmap4_assembler/vmap4assembler"),
    ("mmaps_generator", "libmmaps_generator.so", "tools",
     "src/tools/mmaps_generator/mmaps_generator"),
)

BOOTSTRAP_SQL_SOURCES = (
    "mariadb_system_tables.sql",
    "mariadb_performance_tables.sql",
    "mariadb_system_tables_data.sql",
    "fill_help_tables.sql",
    "maria_add_gis_sp_bootstrap.sql",
    "mariadb_sys_schema.sql",
)

SQL_TREES = (
    "sql/base",
    "sql/updates",
    "modules/mod_playerbots/data/sql",
)

LICENSE_SOURCES = (
    ("Project-COPYING", "COPYING.md"),
    ("MariaDB-COPYING", "contrib/android/mariadb/licenses/MariaDB-COPYING"),
    ("MariaDB-Connector-C-COPYING.LIB",
     "contrib/android/mariadb/licenses/MariaDB-Connector-C-COPYING.LIB"),
    ("wolfSSL-LICENSING", "contrib/android/mariadb/licenses/wolfSSL-LICENSING"),
    ("wolfSSL-COPYING", "contrib/android/mariadb/licenses/wolfSSL-COPYING"),
    ("OpenSSL-LICENSE.txt", "contrib/android/mariadb/licenses/OpenSSL-LICENSE.txt"),
    ("PCRE2-LICENCE.md", "contrib/android/mariadb/licenses/PCRE2-LICENCE.md"),
    ("zlib-LICENSE", "contrib/android/mariadb/licenses/zlib-LICENSE"),
    ("Boost-LICENSE_1_0.txt", "contrib/android/arm64/licenses/Boost-LICENSE_1_0.txt"),
    ("Readline-COPYING", "contrib/android/arm64/licenses/Readline-COPYING"),
    ("GPL-3.0.txt", "doc/GPL-3.0.txt"),
    ("AGPL-3.0.txt", "contrib/android/licenses/AGPL-3.0.txt"),
    ("MariaDB-THIRDPARTY.txt",
     "contrib/android/licenses/MariaDB-THIRDPARTY.txt"),
    ("NDK-sysroot-NOTICE.txt",
     "contrib/android/licenses/NDK-sysroot-NOTICE.txt"),
    ("THIRD-PARTY-NOTICES.txt",
     "contrib/android/licenses/THIRD-PARTY-NOTICES.txt"),
    ("Recast-License.txt", "dep/recastnavigation/License.txt"),
    ("SFMT-LICENSE.txt", "dep/SFMT/LICENSE.txt"),
    ("bzip2-LICENSE", "dep/bzip2/LICENSE"),
    ("fmt-LICENSE.rst", "dep/fmt/LICENSE.rst"),
)

COMPONENT_NOTICES = """\
Android ARM64 companion runtime component notices

The programs, each with its license as a whole:

authserver, worldserver, vmap4extractor, vmap4assembler, mmaps_generator,
mapextractor: GPL-3.0 or later (GPL-3.0.txt). Their own code comes from
MaNGOS, TrinityCore, SkyFire, AzerothCore and Legends of Azeroth Pandaria and is
GPL-2.0 or later (Project-COPYING), the map extractor GPL-3.0 or later.
Version 3 applies to the compiled programs because of the libraries in them.
worldserver also contains code of AzerothCore under the AGPL-3.0 or later
(AGPL-3.0.txt): who changes it and lets others play on it over a network has to
offer them its source.
companion_db, companion_runtime, companion_backup, companion_data,
companion_control, companion_backend and the Android app: GPL-2.0
(Project-COPYING).
mariadbd, mariadb, mariadb-admin, my_print_defaults (MariaDB Server 11.8.10 and
client tools): GPL-2.0 (MariaDB-COPYING, MariaDB-THIRDPARTY.txt).

The libraries compiled into them:

MariaDB Connector/C (game programs and MariaDB clients): LGPL-2.1
(MariaDB-Connector-C-COPYING.LIB).
wolfSSL 5.9.4 (mariadbd, mariadb, mariadb-admin): GPL-2.0 elected under
the exception for MariaDB Server and MariaDB Client Libraries
(wolfSSL-LICENSING, wolfSSL-COPYING).
OpenSSL 3.5.10 (authserver, worldserver and map tools except mapextractor):
Apache-2.0 (OpenSSL-LICENSE.txt).
Boost 1.89.0 (same programs as OpenSSL): Boost Software License 1.0
(Boost-LICENSE_1_0.txt).
GNU Readline 8.3 (worldserver): GPL-3.0 (Readline-COPYING, GPL-3.0.txt).
PCRE2 10.49 (MariaDB): BSD-3-Clause with PCRE2 exception (PCRE2-LICENCE.md).
zlib (all): zlib license (zlib-LICENSE).
bzip2 1.0.6 (mapextractor, vmap4extractor, mmaps_generator): bzip2-LICENSE.
Recast and Detour (all but mapextractor): zlib license (Recast-License.txt).
SFMT (all but mapextractor): BSD-3-Clause (SFMT-LICENSE.txt).
fmt (all but mapextractor): MIT (fmt-LICENSE.rst).
StormLib, Lua, G3D, gSOAP, UTF8-CPP, LLVM runtime: THIRD-PARTY-NOTICES.txt.
Start files of the Android NDK (all): NDK-sysroot-NOTICE.txt.

These binaries are statically linked against the listed dependencies. Any
distributed companion package must include these notices, the corresponding
source and build scripts, and the relinking materials required by the
LGPL-2.1 components (MariaDB Connector/C) and GPL components. This file is a
summary, not a substitute for the full license texts.
"""

MARIADB_CNF_TEMPLATE = """\
# Companion MariaDB defaults (loopback disabled, private Unix socket only)
[mariadbd]
basedir={{RUNTIME_DIR}}
datadir={{DB_DATA_DIR}}
socket={{DB_SOCKET}}
pid-file={{RUN_DIR}}/mariadb.pid
tmpdir={{DB_TMP_DIR}}
lc-messages-dir={{RUNTIME_DIR}}/share/mariadb
plugin-dir={{RUNTIME_DIR}}/plugins
bind-address=127.0.0.1
skip-networking
skip-name-resolve
max-connections=32
innodb-buffer-pool-size=256M
key-buffer-size=16M
performance-schema=OFF
"""

POST_INIT_SQL_TEMPLATE = """\
CREATE DATABASE IF NOT EXISTS `auth` DEFAULT CHARACTER SET utf8 COLLATE utf8_general_ci;
CREATE DATABASE IF NOT EXISTS `characters` DEFAULT CHARACTER SET utf8 COLLATE utf8_general_ci;
CREATE DATABASE IF NOT EXISTS `world` DEFAULT CHARACTER SET utf8 COLLATE utf8_general_ci;
CREATE DATABASE IF NOT EXISTS `playerbots` DEFAULT CHARACTER SET utf8 COLLATE utf8_general_ci;
CREATE USER IF NOT EXISTS '{{DB_USER}}'@'localhost' IDENTIFIED BY '{{DB_PASSWORD}}';
GRANT ALL PRIVILEGES ON `auth`.* TO '{{DB_USER}}'@'localhost';
GRANT ALL PRIVILEGES ON `characters`.* TO '{{DB_USER}}'@'localhost';
GRANT ALL PRIVILEGES ON `world`.* TO '{{DB_USER}}'@'localhost';
GRANT ALL PRIVILEGES ON `playerbots`.* TO '{{DB_USER}}'@'localhost';
ALTER USER 'root'@'localhost' IDENTIFIED BY '{{DB_ROOT_PASSWORD}}';
DROP USER IF EXISTS 'root'@'127.0.0.1';
DROP USER IF EXISTS 'root'@'::1';
FLUSH PRIVILEGES;
"""


class StageFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise StageFailure(message)


def emit(text):
    print(text, flush=True)


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run_capture(cmd, timeout=120, input_text=None, cwd=None):
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout,
                              input=input_text, cwd=str(cwd) if cwd else None)
    except FileNotFoundError as exc:
        raise StageFailure(f"COMMAND_NOT_FOUND {cmd[0]}: {exc}") from exc
    except subprocess.TimeoutExpired as exc:
        raise StageFailure(f"COMMAND_TIMEOUT {timeout}s: {' '.join(map(str, cmd))}") from exc
    return proc


def find_readelf():
    for name in ("readelf", "llvm-readelf"):
        path = shutil.which(name)
        if path:
            return path
    raise StageFailure("MISSING_READELF")


def find_strip(ndk_root, explicit):
    candidates = []
    if explicit:
        candidates.append(Path(explicit))
    candidates.append(ndk_root / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip")
    for candidate in candidates:
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return candidate
    raise StageFailure("MISSING_LLVM_STRIP")


def check_elf(path, expect_stripped):
    check(path.is_file(), f"MISSING_BINARY {path}")
    check(os.access(path, os.X_OK), f"NOT_EXECUTABLE {path}")
    size = path.stat().st_size
    check(size > 0, f"EMPTY_BINARY {path}")
    with path.open("rb") as handle:
        header = handle.read(64)
    check(len(header) >= 64 and header[:4] == b"\x7fELF", f"NOT_ELF {path}")
    check(header[4] == 2 and header[5] == 1, f"NOT_ELF64_LE {path}")
    e_type, e_machine = struct.unpack_from("<HH", header, 16)
    check(e_type == ET_DYN, f"NOT_PIE_DYN_ELF {path} type={e_type}")
    check(e_machine == EM_AARCH64, f"NOT_AARCH64_ELF {path} machine={e_machine}")

    readelf = find_readelf()
    proc = run_capture([readelf, "-lW", str(path)])
    check(proc.returncode == 0, f"READELF_HEADERS_FAILED {path}: {proc.stderr.strip()}")
    aligns = []
    for line in proc.stdout.splitlines():
        parts = line.split()
        if parts and parts[0] == "LOAD":
            check(len(parts) >= 7, f"UNPARSEABLE_LOAD_SEGMENT {path}")
            aligns.append(int(parts[-1], 16))
    check(aligns and min(aligns) >= MIN_LOAD_ALIGN,
          f"LOAD_ALIGNMENT_BELOW_16K {path}: {aligns}")
    interp = re.search(r"Requesting program interpreter: ([^\]]+)\]", proc.stdout)
    check(interp is not None, f"MISSING_INTERPRETER {path}")
    check(interp.group(1) == "/system/bin/linker64",
          f"UNEXPECTED_INTERPRETER {path}: {interp.group(1)}")

    proc = run_capture([readelf, "-dW", str(path)])
    check(proc.returncode == 0, f"READELF_DYNAMIC_FAILED {path}: {proc.stderr.strip()}")
    needed = set()
    for line in proc.stdout.splitlines():
        if "(NEEDED)" in line:
            match = re.search(r"Shared library: \[([^\]]+)\]", line)
            check(match is not None, f"UNPARSEABLE_NEEDED {path}: {line}")
            needed.add(match.group(1))
        check("RPATH" not in line and "RUNPATH" not in line,
              f"UNEXPECTED_RPATH {path}: {line.strip()}")
    check(needed and needed <= ALLOWED_NEEDED,
          f"UNEXPECTED_NEEDED_BIB {path}: {sorted(needed)}")

    proc = run_capture([readelf, "-SW", str(path)])
    check(proc.returncode == 0, f"READELF_SECTIONS_FAILED {path}: {proc.stderr.strip()}")
    if expect_stripped:
        for section in STRIPPED_SECTIONS:
            pattern = r"\]\s+" + re.escape(section) + r"\s"
            check(re.search(pattern, proc.stdout) is None,
                  f"BINARY_NOT_STRIPPED {path}: {section}")
    return {
        "size": size,
        "needed": sorted(needed),
        "load_align_min": min(aligns),
        "stripped": bool(expect_stripped),
    }


def set_config_key(text, key, value, path):
    pattern = re.compile(r"(?m)^\s*" + re.escape(key) + r"\s*=.*$")
    updated, count = pattern.subn(f"{key} = {value}", text, count=1)
    check(count == 1, f"CONFIG_KEY_MISSING {path}: {key}")
    return updated


def ensure_config_key(text, key, value, path):
    pattern = re.compile(r"(?m)^\s*" + re.escape(key) + r"\s*=.*$")
    matches = pattern.findall(text)
    check(len(matches) <= 1, f"CONFIG_KEY_DUPLICATE {path}: {key}")
    if matches:
        return pattern.sub(f"{key} = {value}", text, count=1)
    return text.rstrip("\n") + f"\n{key} = {value}\n"


def render_server_config(source_path, replacements):
    text = source_path.read_text(encoding="utf-8", errors="strict")
    for key, value in replacements:
        text = set_config_key(text, key, value, source_path)
    return text


def build_templates():
    auth_source = REPO / "src/server/authserver/authserver.conf.dist"
    world_source = REPO / "src/server/worldserver/worldserver.conf.dist"
    for source_path in (auth_source, world_source):
        check(source_path.is_file(), f"MISSING_CONFIG_DIST {source_path}")

    db_socket_info = (
        '".;{{DB_SOCKET}};{{DB_USER}};{{DB_PASSWORD}};%s"'
    )
    auth_conf = render_server_config(auth_source, (
        ("LogsDir", '"{{LOG_DIR}}"'),
        ("RealmServerPort", "{{AUTH_PORT}}"),
        ("BindIP", '"127.0.0.1"'),
        ("PidFile", '"{{RUN_DIR}}/authserver.pid"'),
        ("SourceDirectory", '"{{RUNTIME_DIR}}"'),
        ("MySQLExecutable", '"{{MYSQL_CLI}}"'),
        ("LoginDatabaseInfo", db_socket_info % "auth"),
        ("Updates.EnableDatabases", "1"),
        ("Updates.AutoSetup", "1"),
        ("Updates.Redundancy", "1"),
        ("Updates.AllowRehash", "1"),
        ("Updates.ArchivedRedundancy", "0"),
        ("Updates.CleanDeadRefMaxCount", "3"),
    ))

    world_conf = render_server_config(world_source, (
        ("LogsDir", '"{{LOG_DIR}}"'),
        ("DataDir", '"{{DATA_DIR}}/"'),
        ("RealmID", "1"),
        ("WorldServerPort", "{{WORLD_PORT}}"),
        ("BindIP", '"127.0.0.1"'),
        ("PidFile", '"{{RUN_DIR}}/worldserver.pid"'),
        ("SourceDirectory", '"{{RUNTIME_DIR}}"'),
        ("MySQLExecutable", '"{{MYSQL_CLI}}"'),
        ("LoginDatabaseInfo", db_socket_info % "auth"),
        ("WorldDatabaseInfo", db_socket_info % "world"),
        ("CharacterDatabaseInfo", db_socket_info % "characters"),
        ("PlayerbotsDatabaseInfo", db_socket_info % "playerbots"),
        ("Updates.EnableDatabases", "15"),
        ("Updates.AutoSetup", "1"),
        ("Updates.Redundancy", "1"),
        ("Updates.AllowRehash", "1"),
        ("Updates.ArchivedRedundancy", "0"),
        ("Updates.CleanDeadRefMaxCount", "3"),
        ("Console.Enable", "0"),
        ("Ra.Enable", "0"),
        ("Ra.IP", '"127.0.0.1"'),
        ("SOAP.Enabled", "0"),
        ("SOAP.IP", '"127.0.0.1"'),
    ))
    world_conf = ensure_config_key(world_conf, "Logger.playerbots",
                                   "3,Console Server", world_source)
    playerbots_source = REPO / "modules/mod_playerbots/config/playerbots.conf.dist"
    check(playerbots_source.is_file(),
          f"MISSING_PLAYERBOTS_CONFIG_DIST {playerbots_source}")
    playerbots_conf = playerbots_source.read_text(encoding="utf-8", errors="strict")
    for key, value in (
        ("AiPlayerbot.Enabled", "{{PLAYERBOTS_ENABLED}}"),
        ("AiPlayerbot.RandomBotAutologin", "{{PLAYERBOTS_RANDOM_AUTOLOGIN}}"),
        ("AiPlayerbot.MinRandomBots", "{{PLAYERBOTS_MIN_RANDOM_BOTS}}"),
        ("AiPlayerbot.MaxRandomBots", "{{PLAYERBOTS_MAX_RANDOM_BOTS}}"),
        ("AiPlayerbot.RandomBotGuildCount", "0"),
        ("AiPlayerbot.RandomBotAccountCount", "{{PLAYERBOTS_RANDOM_ACCOUNT_COUNT}}"),
        ("AiPlayerbot.AddClassAccountPoolSize", "{{PLAYERBOTS_ADDCLASS_ACCOUNT_POOL}}"),
        ("AiPlayerbot.DeleteRandomBotAccounts", "0"),
        ("AiPlayerbot.DisabledWithoutRealPlayer", "0"),
        ("AiPlayerbot.RandomBotLoginAtStartup",
         "{{PLAYERBOTS_RANDOM_LOGIN_AT_STARTUP}}"),
        # Otherwise the password of a bot account is its name.
        ("AiPlayerbot.RandomBotRandomPassword", "1"),
    ):
        playerbots_conf = set_config_key(playerbots_conf, key, value, playerbots_source)
    return {
        "mariadb.cnf.in": MARIADB_CNF_TEMPLATE,
        "authserver.conf.in": auth_conf,
        "worldserver.conf.in": world_conf,
        "post-init.sql.in": POST_INIT_SQL_TEMPLATE,
        "playerbots.conf.in": playerbots_conf,
    }


def build_bootstrap_sql(mariadb_build):
    scripts_dir = mariadb_build / "scripts"
    parts = [
        "-- Generated bootstrapping SQL for the standalone Android companion.\n",
        "-- Derived from MariaDB 11.8.10 bootstrap scripts; hostname-variable\n",
        "-- lines are filtered out so no device hostname is stored.\n",
        "create database if not exists mysql;\n",
        "use mysql;\n",
        "SET @auth_root_socket=NULL;\n",
    ]
    sources = []
    for name in BOOTSTRAP_SQL_SOURCES:
        source = scripts_dir / name
        check(source.is_file(), f"MISSING_BOOTSTRAP_SQL {source}")
        text = source.read_text(encoding="utf-8", errors="strict")
        filtered = [line for line in text.splitlines()
                    if "@current_hostname" not in line]
        parts.append(f"\n-- Source: {name}\n")
        parts.append("\n".join(filtered))
        parts.append("\n")
        sources.append({
            "name": name,
            "sha256": sha256_file(source),
            "size": source.stat().st_size,
        })
    return "".join(parts), sources


def copy_safe_tree(source_root, dest_root, rel_root, files):
    source = source_root / rel_root
    check(source.is_dir(), f"MISSING_SOURCE_TREE {source}")
    for current, dirs, names in os.walk(source, followlinks=False):
        current_path = Path(current)
        for name in sorted(dirs):
            check(not (current_path / name).is_symlink(),
                  f"SYMLINK_DIRECTORY_IN_TREE {current_path / name}")
        for name in sorted(names):
            source_file = current_path / name
            check(not source_file.is_symlink(),
                  f"SYMLINK_IN_TREE {source_file}")
            check(source_file.is_file(), f"NON_REGULAR_FILE_IN_TREE {source_file}")
            relative = source_file.relative_to(source_root)
            dest = dest_root / relative
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source_file, dest)
            dest.chmod(0o644)
            files.append(relative.as_posix())


def write_text_asset(dest_root, relative, text, files):
    dest = dest_root / relative
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_text(text, encoding="utf-8")
    dest.chmod(0o644)
    files.append(relative)


def stage(output, mariadb_build, server_build, companion_build, tools_build, ndk_root, strip_tool):
    check(mariadb_build.is_dir(), f"MISSING_MARIADB_BUILD {mariadb_build}")
    check(server_build.is_dir(), f"MISSING_SERVER_BUILD {server_build}")
    check(companion_build.is_dir(), f"MISSING_COMPANION_BUILD {companion_build}")
    check(tools_build.is_dir(), f"MISSING_TOOLS_BUILD {tools_build}")
    strip_bin = find_strip(ndk_root, strip_tool)
    readelf = find_readelf()

    output = Path(output).resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    temp_output = output.parent / (output.name + f".tmp.{os.getpid()}")
    if temp_output.exists():
        shutil.rmtree(temp_output)
    temp_output.mkdir(parents=True)

    try:
        emitted_files = []
        artifacts = {}
        lib_dir = temp_output / "lib" / EXPECTED_ABI
        lib_dir.mkdir(parents=True)

        sources = {"mariadb": mariadb_build, "server": server_build,
                   "companion": companion_build, "tools": tools_build}
        for name, lib_name, build_key, relative in NATIVE_BINARIES:
            source = sources[build_key] / relative
            check(source.is_file(), f"MISSING_NATIVE_SOURCE {source}")
            source_sha = sha256_file(source)
            dest = lib_dir / lib_name
            shutil.copyfile(source, dest)
            dest.chmod(0o755)
            proc = run_capture([str(strip_bin), "--strip-unneeded", str(dest)])
            check(proc.returncode == 0,
                  f"STRIP_FAILED {source}: {proc.stderr.strip()[-300:]}")
            elf = check_elf(dest, expect_stripped=True)
            rel_path = dest.relative_to(temp_output).as_posix()
            emitted_files.append(rel_path)
            artifacts[name] = {
                "path": rel_path,
                "source_name": name,
                "source_sha256": source_sha,
                "sha256": sha256_file(dest),
                "size": elf["size"],
                "needed": elf["needed"],
                "load_align_min": elf["load_align_min"],
                "stripped": True,
            }

        share_dir = temp_output / "share" / "mariadb"
        english_dir = share_dir / "english"
        english_dir.mkdir(parents=True)
        errmsg_source = mariadb_build / "sql/share/english/errmsg.sys"
        check(errmsg_source.is_file(), f"MISSING_ERRMSG {errmsg_source}")
        shutil.copyfile(errmsg_source, english_dir / "errmsg.sys")
        (english_dir / "errmsg.sys").chmod(0o644)
        emitted_files.append("share/mariadb/english/errmsg.sys")

        bootstrap_text, bootstrap_sources = build_bootstrap_sql(mariadb_build)
        write_text_asset(temp_output, "share/mariadb/bootstrap.sql",
                         bootstrap_text, emitted_files)
        write_text_asset(temp_output, "share/mariadb/mariadb_upgrade_info",
                         MARIADB_VERSION, emitted_files)

        for tree in SQL_TREES:
            copy_safe_tree(REPO, temp_output, tree, emitted_files)

        templates = build_templates()
        for name in sorted(templates):
            write_text_asset(temp_output, f"templates/{name}",
                             templates[name], emitted_files)

        license_dir = temp_output / "licenses"
        license_dir.mkdir(parents=True)
        for dest_name, repo_rel in LICENSE_SOURCES:
            source = REPO / repo_rel
            check(source.is_file(), f"MISSING_LICENSE_SOURCE {source}")
            dest = license_dir / dest_name
            shutil.copyfile(source, dest)
            dest.chmod(0o644)
            emitted_files.append(dest.relative_to(temp_output).as_posix())
        write_text_asset(temp_output, "licenses/COMPONENTS.txt",
                         COMPONENT_NOTICES, emitted_files)

        provenance = git_source_state()
        provenance.update(tool_provenance(strip_bin))

        files = []
        for rel in sorted(emitted_files):
            path = temp_output / rel
            check(path.is_file() and not path.is_symlink(),
                  f"STAGED_FILE_INVALID {rel}")
            files.append({
                "path": rel,
                "size": path.stat().st_size,
                "sha256": sha256_file(path),
            })

        manifest = {
            "schema": "loa-android-runtime-stage/v1",
            "abi": EXPECTED_ABI,
            "android_platform": EXPECTED_PLATFORM,
            "mariadb_version": MARIADB_VERSION,
            "cross_build_only": True,
            "apk_packaging": {
                "native_libs_dir": f"lib/{EXPECTED_ABI}",
                "extract_native_libs": True,
                "executables": {
                    name: {
                        "apk_entry": info["path"],
                        "install_path": f"nativeLibraryDir/{Path(info['path']).name}",
                    }
                    for name, info in sorted(artifacts.items())
                },
                "note": (
                    "APK native libraries are extracted to applicationInfo.nativeLibraryDir;"
                    " execute them there because writable app storage is not executable."
                ),
            },
            "provenance": provenance,
            "artifacts": artifacts,
            "bootstrap_sql": {
                "path": "share/mariadb/bootstrap.sql",
                "sha256": sha256_file(temp_output / "share/mariadb/bootstrap.sql"),
                "sources": bootstrap_sources,
                "upgrade_info": MARIADB_VERSION,
            },
            "templates": sorted(f"templates/{name}" for name in templates),
            "licenses": sorted(
                f"licenses/{name}" for name, _ in LICENSE_SOURCES
            ) + ["licenses/COMPONENTS.txt"],
            "files": files,
            "file_count": len(files),
            "total_bytes": sum(item["size"] for item in files),
        }
        manifest_path = temp_output / "manifest.json"
        manifest_path.write_text(
            json.dumps(manifest, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        manifest_path.chmod(0o644)

        verify_stage(temp_output)
        if output.exists():
            backup = output.parent / (output.name + f".old.{os.getpid()}")
            if backup.exists():
                shutil.rmtree(backup)
            os.replace(output, backup)
            os.replace(temp_output, output)
            shutil.rmtree(backup)
        else:
            os.replace(temp_output, output)
        return manifest
    except Exception:
        if temp_output.exists():
            shutil.rmtree(temp_output, ignore_errors=True)
        raise


def verify_stage(root):
    root = Path(root)
    manifest_path = root / "manifest.json"
    check(manifest_path.is_file(), f"MISSING_MANIFEST {manifest_path}")
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise StageFailure(f"MANIFEST_UNREADABLE: {exc}") from exc
    check(manifest.get("schema") == "loa-android-runtime-stage/v1",
          "UNEXPECTED_MANIFEST_SCHEMA")
    check(manifest.get("abi") == EXPECTED_ABI, "UNEXPECTED_MANIFEST_ABI")
    check(manifest.get("cross_build_only") is True,
          "MANIFEST_MISSING_CROSS_BUILD_ONLY")
    check_provenance_shape(manifest.get("provenance"), "STAGE")

    entries = {item["path"]: item for item in manifest.get("files", [])}
    check(len(entries) == manifest.get("file_count"),
          "MANIFEST_FILE_COUNT_MISMATCH")
    check(entries, "MANIFEST_HAS_NO_FILES")

    observed = set()
    for current, dirs, names in os.walk(root, followlinks=False):
        current_path = Path(current)
        for name in dirs:
            check(not (current_path / name).is_symlink(),
                  f"STAGE_SYMLINK_DIRECTORY {current_path / name}")
        for name in names:
            path = current_path / name
            check(not path.is_symlink(), f"STAGE_SYMLINK {path}")
            rel = path.relative_to(root).as_posix()
            if rel == "manifest.json":
                continue
            observed.add(rel)
            check(rel in entries, f"STAGE_UNEXPECTED_FILE {rel}")
            expected = entries[rel]
            check(path.stat().st_size == expected["size"],
                  f"MANIFEST_SIZE_MISMATCH {rel}")
            check(sha256_file(path) == expected["sha256"],
                  f"MANIFEST_HASH_MISMATCH {rel}")
    missing = sorted(set(entries) - observed)
    check(not missing, f"STAGE_MISSING_FILES {missing[:5]}")

    for name, info in manifest.get("artifacts", {}).items():
        path = root / info["path"]
        elf = check_elf(path, expect_stripped=info.get("stripped", True))
        check(elf["needed"] == info.get("needed"),
              f"ARTIFACT_NEEDED_MISMATCH {name}")
    audit_distribution(root, "stage")
    return manifest


def audit_distribution(target, kind):
    path = REPO / "tools/android_distribution_audit.py"
    spec = importlib.util.spec_from_file_location(
        "android_distribution_audit_for_stage", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    try:
        if kind == "stage":
            module.audit_filesystem_target(target, "stage")
        else:
            module.audit_apk(target)
    except module.AuditFailure as exc:
        raise StageFailure(f"DISTRIBUTION_AUDIT_FAIL {exc}") from exc


def git_capture(arguments):
    proc = run_capture(["git", "-C", str(REPO)] + list(arguments))
    check(proc.returncode == 0,
          f"GIT_COMMAND_FAILED {' '.join(arguments)}: {proc.stderr.strip()}")
    return proc.stdout


def git_source_state():
    revision = git_capture(["rev-parse", "HEAD"]).strip()
    check(re.fullmatch(r"[0-9a-f]{40}", revision) is not None,
          f"SOURCE_REVISION_INVALID {revision!r}")
    dirty = []
    status = git_capture(["status", "--porcelain", "--untracked-files=normal"])
    for line in status.splitlines():
        if not line:
            continue
        path = line[3:]
        if " -> " in path:
            path = path.split(" -> ", 1)[1]
        path = path.strip('"')
        if path in PROTECTED_DIRTY_PATHS:
            continue
        dirty.append(path)
    check(not dirty, f"SOURCE_TREE_DIRTY {' '.join(dirty[:5])}")
    submodules = {}
    sub_status = git_capture(["submodule", "status", "--recursive"])
    for line in sub_status.splitlines():
        if not line:
            continue
        marker, sha, path = line[0], line[1:].split()[0], line[1:].split()[1]
        check(marker == " ",
              f"SUBMODULE_NOT_CLEAN {marker}{path} {sha}")
        submodules[path] = sha
    return {
        "source_revision": revision,
        "source_clean": True,
        "submodules": submodules,
    }


def tool_provenance(strip_bin):
    clang = strip_bin.parent / "clang"
    check(clang.is_file(), f"MISSING_CLANG_TOOL {clang}")
    compiler = run_capture([str(clang), "--version"])
    check(compiler.returncode == 0, "CLANG_VERSION_FAILED")
    strip_version = run_capture([str(strip_bin), "--version"])
    check(strip_version.returncode == 0, "STRIP_VERSION_FAILED")
    ndk_props = Path(DEFAULT_NDK_ROOT) / "source.properties"
    ndk_revision = "unknown"
    if ndk_props.is_file():
        match = re.search(r"^Pkg\.Revision\s*=\s*(\S+)",
                          ndk_props.read_text(encoding="utf-8"), re.M)
        if match:
            ndk_revision = match.group(1)
    return {
        "compiler": compiler.stdout.splitlines()[0].strip(),
        "sdk": {
            "abi": EXPECTED_ABI,
            "platform": EXPECTED_PLATFORM,
            "ndk_revision": ndk_revision,
        },
        "strip_tool": {
            "version": strip_version.stdout.splitlines()[0].strip(),
            "sha256": sha256_file(strip_bin),
        },
        "build_flags": {
            "abi": EXPECTED_ABI,
            "platform": EXPECTED_PLATFORM,
            "mariadb_version": MARIADB_VERSION,
            "strip_args": ["--strip-unneeded"],
            "cross_build_only": True,
        },
    }


def check_provenance_shape(provenance, label):
    check(isinstance(provenance, dict), f"{label}_PROVENANCE_MISSING")
    required = {"source_revision", "source_clean", "submodules",
                "compiler", "sdk", "strip_tool", "build_flags"}
    check(required <= set(provenance),
          f"{label}_PROVENANCE_FIELDS_MISSING "
          f"{sorted(required - set(provenance))}")
    revision = provenance.get("source_revision")
    check(isinstance(revision, str) and
          re.fullmatch(r"[0-9a-f]{40}", revision) is not None,
          f"{label}_PROVENANCE_REVISION_INVALID")
    check(provenance.get("source_clean") is True,
          f"{label}_PROVENANCE_SOURCE_NOT_CLEAN")
    check(isinstance(provenance.get("submodules"), dict),
          f"{label}_PROVENANCE_SUBMODULES_INVALID")
    check(isinstance(provenance.get("compiler"), str) and
          provenance["compiler"],
          f"{label}_PROVENANCE_COMPILER_INVALID")
    sdk = provenance.get("sdk")
    check(isinstance(sdk, dict) and
          sdk.get("abi") == EXPECTED_ABI and
          sdk.get("platform") == EXPECTED_PLATFORM,
          f"{label}_PROVENANCE_SDK_INVALID")
    strip = provenance.get("strip_tool")
    check(isinstance(strip, dict) and
          isinstance(strip.get("version"), str) and strip["version"] and
          isinstance(strip.get("sha256"), str) and
          re.fullmatch(r"[0-9a-f]{64}", strip["sha256"]) is not None,
          f"{label}_PROVENANCE_STRIP_INVALID")
    flags = provenance.get("build_flags")
    check(isinstance(flags, dict) and flags.get("abi") == EXPECTED_ABI and
          flags.get("platform") == EXPECTED_PLATFORM and
          flags.get("cross_build_only") is True,
          f"{label}_PROVENANCE_FLAGS_INVALID")
    return provenance


def provenance_digest(provenance):
    canonical = json.dumps(provenance, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def verify_sources(root, mariadb_build, server_build, companion_build,
                   tools_build, ndk_root, strip_tool):
    root = Path(root)
    manifest = verify_stage(root)
    builds = {
        "mariadb": Path(mariadb_build),
        "server": Path(server_build),
        "companion": Path(companion_build),
        "tools": Path(tools_build),
    }
    for label, path in builds.items():
        check(path.is_dir(), f"MISSING_{label.upper()}_BUILD {path}")
    provenance = manifest["provenance"]
    current = git_source_state()
    check(current["source_revision"] == provenance["source_revision"],
          "STAGE_SOURCE_REVISION_STALE "
          f"{provenance['source_revision']} != {current['source_revision']}")
    check(current["submodules"] == provenance["submodules"],
          "STAGE_SUBMODULE_REVISION_STALE")
    entries = {item["path"]: item for item in manifest["files"]}
    strip_bin = find_strip(Path(ndk_root), strip_tool)
    scratch = Path(tempfile.mkdtemp(prefix="android-stage-sources.", dir="/tmp"))
    try:
        for name, lib_name, build_key, relative in NATIVE_BINARIES:
            info = manifest["artifacts"].get(name)
            check(info is not None, f"MISSING_ARTIFACT_MANIFEST {name}")
            source = builds[build_key] / relative
            check(source.is_file() and not source.is_symlink(),
                  f"MISSING_NATIVE_SOURCE {source}")
            check(sha256_file(source) == info.get("source_sha256"),
                  f"SOURCE_HASH_MISMATCH {name}")
            restrip = scratch / lib_name
            shutil.copyfile(source, restrip)
            restrip.chmod(0o755)
            proc = run_capture([str(strip_bin), "--strip-unneeded",
                                str(restrip)])
            check(proc.returncode == 0,
                  f"RESTRIP_FAILED {name}: {proc.stderr.strip()[-300:]}")
            check(sha256_file(restrip) == info.get("sha256"),
                  f"STAGED_OUTPUT_STALE {name}")
            entry = entries.get(info["path"])
            check(entry is not None and
                  entry["sha256"] == info.get("sha256") and
                  entry["size"] == restrip.stat().st_size,
                  f"STAGE_MANIFEST_ENTRY_STALE {name}")

        bootstrap_text, _ = build_bootstrap_sql(builds["mariadb"])
        staged = root / "share/mariadb/bootstrap.sql"
        check(staged.is_file() and
              staged.read_bytes() == bootstrap_text.encode("utf-8"),
              "STAGE_BOOTSTRAP_SQL_STALE")
        errmsg = builds["mariadb"] / "sql/share/english/errmsg.sys"
        check(errmsg.is_file(), f"MISSING_ERRMSG {errmsg}")
        staged = root / "share/mariadb/english/errmsg.sys"
        check(staged.is_file() and
              staged.read_bytes() == errmsg.read_bytes(),
              "STAGE_ERRMSG_STALE")

        for name, text in build_templates().items():
            staged = root / "templates" / name
            check(staged.is_file() and
                  staged.read_bytes() == text.encode("utf-8"),
                  f"STAGE_TEMPLATE_STALE {name}")
        for dest_name, repo_rel in LICENSE_SOURCES:
            source = REPO / repo_rel
            staged = root / "licenses" / dest_name
            check(source.is_file(), f"MISSING_LICENSE_SOURCE {source}")
            check(staged.is_file() and
                  staged.read_bytes() == source.read_bytes(),
                  f"STAGE_LICENSE_STALE {dest_name}")

        for tree in SQL_TREES:
            source_root = REPO / tree
            check(source_root.is_dir(), f"MISSING_SOURCE_TREE {source_root}")
            expected = {}
            for current, dirs, names in os.walk(source_root, followlinks=False):
                current_path = Path(current)
                for name in sorted(dirs):
                    check(not (current_path / name).is_symlink(),
                          f"SYMLINK_DIRECTORY_IN_TREE {current_path / name}")
                for name in sorted(names):
                    source = current_path / name
                    check(not source.is_symlink(),
                          f"SYMLINK_IN_TREE {source}")
                    check(source.is_file(),
                          f"NON_REGULAR_FILE_IN_TREE {source}")
                    expected[source.relative_to(REPO).as_posix()] = source
            actual = {rel: root / rel for rel in entries
                      if rel.startswith(tree + "/")}
            check(set(actual) == set(expected),
                  f"STAGE_SQL_TREE_SET_STALE {tree}")
            for rel, source in expected.items():
                check(sha256_file(actual[rel]) == sha256_file(source),
                      f"STAGE_SQL_TREE_STALE {rel}")
        return manifest
    finally:
        shutil.rmtree(scratch, ignore_errors=True)


def main():
    parser = argparse.ArgumentParser(description="Stage Android ARM64 runtime payload")
    parser.add_argument("--output", default=str(DEFAULT_OUTPUT))
    parser.add_argument("--mariadb-build", default=str(DEFAULT_MARIADB_BUILD))
    parser.add_argument("--server-build", default=str(DEFAULT_SERVER_BUILD))
    parser.add_argument("--companion-build", default=str(DEFAULT_COMPANION_BUILD))
    parser.add_argument("--tools-build", default=str(DEFAULT_TOOLS_BUILD))
    parser.add_argument("--ndk-root", default=str(DEFAULT_NDK_ROOT))
    parser.add_argument("--strip-tool", default="")
    parser.add_argument("--check", action="store_true",
                        help="verify an existing staged output without rebuilding")
    parser.add_argument("--verify-sources", action="store_true",
                        help="also verify staged files match current build "
                             "outputs, re-stripped binaries and repository assets")
    args = parser.parse_args()
    try:
        if args.check:
            manifest = verify_stage(args.output)
            if args.verify_sources:
                manifest = verify_sources(
                    args.output, args.mariadb_build, args.server_build,
                    args.companion_build, args.tools_build, args.ndk_root,
                    args.strip_tool)
                emit(f"ANDROID_RUNTIME_STAGE_SOURCE_VERIFY_PASS "
                     f"files={manifest['file_count']} "
                     f"native_libs={len(manifest['artifacts'])}")
            emit(f"ANDROID_RUNTIME_STAGE_VERIFY_PASS files={manifest['file_count']} "
                 f"native_libs={len(manifest['artifacts'])} cross_build_only=yes")
            return 0
        manifest = stage(args.output, Path(args.mariadb_build),
                         Path(args.server_build), Path(args.companion_build),
                         Path(args.tools_build), Path(args.ndk_root),
                         args.strip_tool)
        verify_stage(args.output)
        emit(f"ANDROID_RUNTIME_STAGE_PASS output={args.output} "
             f"files={manifest['file_count']} "
             f"native_libs={len(manifest['artifacts'])} "
             f"bytes={manifest['total_bytes']} cross_build_only=yes")
        return 0
    except StageFailure as exc:
        emit(f"ANDROID_RUNTIME_STAGE_FAIL: {exc}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
