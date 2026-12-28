#!/usr/bin/env python3
"""First run of a packaged app, from nothing to a character that persists.

Runs the files inside an APK that carries the server database content, with
the app's own Java code, x86-64 builds of the same helpers, extractors and
servers and a scripted client, in a folder that is deleted afterwards: game
folder checked and copied, tables, maps and movement maps generated, private
database, world content, each with a kill on the way, first start, own account,
character, movement, stop, second start, same character, backup, restore,
an address of the local network and back to this device only, and a character
moved by file into another account under another name.

With --old-apk and --old-revision it begins with that older app, its Java code
and its helpers, and the app is updated on the way: after its extractor failed
(with that --old-program), while the movement maps are generated, or after the
first character has played. With --reuse-in the older app only generates.
After its update the data is copied to a folder and imported into a second,
empty app, which goes on alone.

Not covered: Android itself, the ARM64 programs, a real game folder
(client_data.py makes up a tiny one) with its size and duration, graphics,
older game servers and extractors (today's x86-64 builds stand in).

Usage (after: source /tools/android34/env):
  python3 tests/android_first_run_check.py --apk APK --flavor NAME
      [--old-apk APK --old-revision REV
       (--update-at refusal|generation|character [--old-program FILE] |
        --reuse-in NAME2 [--receipt])]
"""
import argparse
import hashlib
import importlib.util
import json
import os
import re
import secrets
import shlex
import shutil
import signal
import socket
import stat
import struct
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import companion_backend_check as backend  # noqa: E402
import companion_db_init_check as db_init  # noqa: E402
from android_first_run import client_data  # noqa: E402

REPO = Path(__file__).resolve().parent.parent
CORE = "contrib/android/app/src/main/java/org/loa/companion/core"
BUILD = Path("/work/build/linux-x64")
LIBRARIES = Path("/work/build/deps/usr/lib/x86_64-linux-gnu")
PROGRAMS = ("server/authserver/authserver", "server/worldserver/worldserver",
            "tools/map_extractor/mapextractor",
            "tools/vmap4_extractor/vmap4extractor",
            "tools/vmap4_assembler/vmap4assembler",
            "tools/mmaps_generator/mmaps_generator")
READY_ITEMS = 7
STANDARD_PORTS = (3724, 8085)


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def fail(message):
    raise SystemExit("ANDROID_FIRST_RUN_CHECK_FAIL " + message)


def check(condition, message):
    if not condition:
        fail(message)


def passed(name, detail=""):
    print(f"ASSERT_OK: {name} {detail}".rstrip(), flush=True)


class Phone:
    """One private folder and the programs of one app."""

    def __init__(self, base, flavor, apk, source=REPO, others=()):
        self.base = base
        self.host = "127.0.0.1"
        self.overlay = flavor["overlay"]
        self.update = None
        self.root = base / "files"
        self.libs = base / "libs-0"
        self.assets = base / "assets"
        self.classes = base / "classes"
        self.root.mkdir(mode=0o700)
        self.log = open(base / "steps.log", "a+", encoding="utf-8")
        self.install(apk, source, others)
        self.new_server_ports()

    def new_server_ports(self):
        """The ports of the app that sets the server up. A newer app has to
        leave them as they are, whatever it would choose for a new one."""
        self.auth_port, self.world_port = (int(re.search(
            rf"DEFAULT_{name}_PORT = (\d+);", self.identity.read_text())[1])
            for name in ("AUTH", "WORLD"))

    def install(self, apk, source=REPO, others=()):
        """The programs of that app. The private folder is not touched. As on
        a phone, they lie in another place after each installation. others:
        builds that take the place of today's programs of the same name."""
        former = self.libs
        self.libs = former.with_name(f"libs-{int(former.name[5:]) + 1}")
        for path in (former, self.assets, self.classes):
            shutil.rmtree(path, ignore_errors=True)
        for path in (self.libs, self.assets, self.classes):
            path.mkdir(mode=0o700)
        with zipfile.ZipFile(apk) as archive:
            for info in archive.infolist():
                if info.filename.startswith(("assets/runtime/",
                                             "assets/world/")):
                    archive.extract(info, self.base)
        for name in ("backend", "backup", "data", "db", "runtime"):
            backend.compile_source(
                source / f"contrib/android/companion/companion_{name}.cpp",
                self.libs / f"libcompanion_{name}.so")
        for program, name in ((db_init.DEFAULT_ENGINE, "mariadbd"),
                              (db_init.DEFAULT_LINUX_BUILD / "client/mariadb", "mariadb_cli"),
                              *((BUILD / "src" / path, Path(path).name)
                                for path in PROGRAMS)):
            shutil.copy2(program, self.libs / f"lib{name}.so")
        for path in others:
            shutil.copy2(path, self.libs / f"lib{path.name}.so")
        for path in self.libs.iterdir():
            path.chmod(0o700)
        sources = [path for path in (source / CORE).glob("*.java")
                   if self.overlay is None or path.name != "AppFlavor.java"]
        self.identity = source / CORE / "AppFlavor.java"
        if self.overlay is not None:
            overlay = source / Path(self.overlay).relative_to(REPO)
            if not overlay.is_dir():     # a flavor newer than that app
                overlay = Path(self.overlay)
            self.identity = overlay / "org/loa/companion/core/AppFlavor.java"
            sources.append(self.identity)
        sources.append(REPO / "tests/android_first_run/FirstRun.java")
        self.finds_objects = (source / CORE / "SolidObjects.java").is_file()
        # An older app does not keep why a tile has no movement map.
        self.tiles_explained = (source / CORE / "MmapReplay.java").is_file()
        if self.tiles_explained:
            sources.append(REPO / "tests/android_first_run/Reuse.java")
        if (source / CORE / "AppIdentity.java").is_file():
            sources.append(REPO / "tests/android_first_run/Ports.java")
        if (source / CORE / "DesiredRun.java").is_file():
            sources.append(REPO / "tests/android_first_run/Resume.java")
        self.has_network = (source / CORE / "LocalNetwork.java").is_file()
        if self.has_network:
            sources.append(REPO / "tests/android_first_run/Network.java")
        self.has_gm = "boolean gameMaster" in (
            source / CORE / "AccountAdmin.java").read_text()
        if self.has_gm:
            sources.append(REPO / "tests/android_first_run/GameMaster.java")
        self.tells_database = (source / CORE / "DatabaseAccess.java").is_file()
        if self.tells_database:
            sources.append(REPO / "tests/android_first_run/DatabaseFacts.java")
        self.moves_characters = (
            source / CORE / "CharacterTransfer.java").is_file()
        if self.moves_characters:
            sources.append(REPO / "tests/android_first_run/Characters.java")
        done = subprocess.run(["javac", "-d", str(self.classes),
                               *map(str, sources)],
                              capture_output=True, text=True, timeout=300)
        check(done.returncode == 0, "JAVA_COMPILE " + done.stderr[-1500:])

    def reached(self, point):
        """The update, if it is planned for this point."""
        if self.update is not None and self.update[0] == point:
            self.kill()
            self.install(self.update[1])
            if point != "character":     # there is no server yet
                self.new_server_ports()
            passed("APP_UPDATED", f"at={point}")

    def command(self, name, *more):
        main = ("Reuse" if name in ("settle", "lose", "export", "import")
                else "Ports" if name in ("ports", "gaps")
                else "Network" if name == "network"
                else "GameMaster" if name == "account-role"
                else "DatabaseFacts" if name == "database"
                else "Resume" if name in ("want", "resume")
                else "Characters" if name in ("character-out", "character-in")
                else "FirstRun")
        return ["java", "-cp", str(self.classes), main, name,
                str(self.root), str(self.libs), str(self.assets),
                *map(str, more)]

    def step_killed_at(self, line, name, *more, only=None):
        """The app and all its processes end without warning at that line,
        or only the program of that name, as soon as it is seen."""
        app = subprocess.Popen(self.command(name, *more), stdin=subprocess.DEVNULL,
                               stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True)
        seen = []
        for text in app.stdout:
            seen.append(text)
            if text.startswith(line):
                break
        if only is not None:
            while app.poll() is None and not self.kill(only):
                time.sleep(0.01)
            rest = app.stdout.read()
            app.wait(timeout=60)
            app.stdout.close()
            self.log.write(f"== {name}, {only} killed\n{''.join(seen)}{rest}")
            return rest.splitlines()
        app.kill()
        self.kill()
        app.wait(timeout=60)
        app.stdout.close()
        self.log.write(f"== {name}, killed\n{''.join(seen)}")
        check(seen and seen[-1].startswith(line),
              f"NOT_REACHED {line} " + "".join(seen)[-1500:])
        return "".join(seen).splitlines()

    def step(self, name, *more, stdin="", timeout=2400, expect=True):
        done = subprocess.run(self.command(name, *more), input=stdin,
                              capture_output=True, text=True, timeout=timeout)
        self.log.write(f"== {name} {done.returncode}\n{done.stdout}"
                       f"{done.stderr}\n")
        self.log.flush()
        ok = done.returncode == 0 and "ok=false" not in done.stdout
        check(ok == expect, f"STEP_{name.upper()} rc={done.returncode} " +
              (done.stdout + done.stderr)[-1500:] + self.last_words())
        return done.stdout if expect else done.stdout + done.stderr

    def last_words(self):
        """The end of the logs, for a failed start."""
        out = []
        for name in ("runtime.log", "Server.log", "DBErrors.log"):
            path = self.root / "logs" / name
            if path.is_file():
                out.append(f"\n-- {name}\n" + "\n".join(
                    path.read_text(errors="replace").splitlines()[-8:]))
        return "".join(out)[:4000]

    def sql(self, query):
        """Reads as the app's own database user, which the server uses too."""
        values = dict(line.split("=", 1) for line in (
            self.root / "config/db-credentials").read_text().splitlines()
            if "=" in line)
        socket = next(line.split("=", 1)[1].strip() for line in (
            self.root / "config/mariadb.cnf").read_text().splitlines()
            if line.replace(" ", "").startswith("socket="))
        settings = self.base / "query.cnf"
        settings.touch(mode=0o600)
        settings.write_text(f"[client]\nuser={values['DB_USER']}\n"
                            f"password={values['DB_PASSWORD']}\n"
                            f"socket={socket}\n")
        done = subprocess.run([str(self.libs / "libmariadb_cli.so"),
                               f"--defaults-file={settings}", "-NB", "-e",
                               query], capture_output=True, text=True,
                              timeout=60)
        check(done.returncode == 0, "QUERY " + done.stderr[-300:])
        return done.stdout.strip()

    def state(self):
        path = self.root / "run/runtime.state"
        return dict(line.split("=", 1) for line in
                    path.read_text().splitlines() if "=" in line)

    def client(self, *args, password, timeout=240):
        # With a clean logout, as the game does it: the character is saved.
        env = {**os.environ, "MOP_PASSWORD": password,
               "HEADLESS_LOGOUT": "1",
               "MOP_HEADLESS_DEFAULTS": str(self.base / "none.json")}
        done = subprocess.run(
            [sys.executable, str(REPO / "contrib/headless-client/headless.py"),
             "--host", self.host, "--auth-port", str(self.auth_port),
             "--world-port", str(self.world_port), *args],
            env=env, capture_output=True, text=True, errors="replace",
            timeout=timeout, cwd=self.base)
        self.log.write(f"== client {done.returncode}\n{done.stdout}"
                       f"{done.stderr}\n")
        self.log.flush()
        return done

    def kill(self, only=""):
        """Nothing of a failed run stays behind."""
        killed = 0
        for path in Path("/proc").glob("[0-9]*"):
            try:
                target = os.readlink(path / "exe")
            except OSError:
                continue
            if target.startswith(f"{self.libs}/{only}"):
                try:
                    os.kill(int(path.name), signal.SIGKILL)
                    killed += 1
                except OSError:
                    pass
        return killed


def realms(phone, account, password):
    """The realm list, asked for on the connection of a login. The real client
    takes the address of the world from it; the scripted one is told."""
    headless = load("headless", REPO / "contrib/headless-client/headless.py")
    headless.log = lambda message: None
    connect = socket.create_connection
    kept = []

    def connect_and_keep(*args, **kwargs):
        made = connect(*args, **kwargs)
        kept.append(made.dup())
        return made

    socket.create_connection = connect_and_keep
    try:
        headless.auth_login(phone.host, phone.auth_port, account, password)
    finally:
        socket.create_connection = connect
    with kept[0] as login, login.makefile("rb") as answer:
        login.sendall(bytes([0x10, 0, 0, 0, 0]))
        command, size = struct.unpack("<BH", answer.read(3))
        body = answer.read(size)
    check(command == 0x10, f"REALM_ANSWER {command}")
    count, = struct.unpack_from("<H", body, 4)
    found = []
    rest = body[6:]
    for _ in range(count):
        locked, flags = rest[1], rest[2]
        name, address, rest = rest[3:].split(b"\0", 2)
        rest = rest[7 + (5 if flags & 4 else 0):]
        found.append((name.decode(), address.decode(), locked, flags & 2))
    check(len(rest) == 2, f"REALM_LAYOUT {body.hex()}")
    return found


def people(phone):
    """Accounts, access rights and characters that are not a bot's."""
    return phone.sql(
        "SELECT (SELECT COUNT(*) FROM auth.account WHERE username NOT LIKE "
        "'RNDBOT%'), (SELECT COUNT(*) FROM auth.account_access), (SELECT "
        "COUNT(*) FROM characters.characters WHERE account NOT IN (SELECT id "
        "FROM auth.account WHERE username LIKE 'RNDBOT%'))").split("\t")


def server_files(phone, libs=None):
    """Both files byte by byte; with the place the programs had before."""
    return [(phone.root / "config" / name).read_bytes().replace(
        str(phone.libs).encode(), str(libs or phone.libs).encode())
        for name in ("authserver.conf", "worldserver.conf")]


def owner_writes(phone):
    """A comment that is not UTF-8, with odd spacing and no last line end."""
    for name in ("authserver.conf", "worldserver.conf"):
        with open(phone.root / "config" / name, "ab") as file:
            file.write(b"\n\n#\tK\xf6ln \xc3\xb6  \n;  x=1\t")


def start(phone, label, step="start"):
    done = phone.step(step)
    check(step == "start" or "AFTER_END RESTART allowed=true\n" in done,
          f"{label}_DECISION {done[-800:]}")
    state = phone.state()
    check((state.get("state"), state.get("restart_count")) ==
          ("running", "0"), f"{label}_STATE {state}" + phone.last_words())
    items = None
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        items = {item["id"]: (item["status"], item["code"]) for item in
                 json.loads(phone.step("ready").splitlines()[0])["items"]}
        if all(status == "pass" for status, _ in items.values()):
            break
        if not phone.tiles_explained and [
                name for name, item in items.items() if item[0] != "pass"
                ] == ["mmap_coverage"]:
            check(items["mmap_coverage"][1] == "INCOMPLETE_TILE_COVERAGE",
                  f"{label}_COVERAGE {items}")
            passed(label, f"ready={READY_ITEMS - 1}/{READY_ITEMS} "
                   "restarts=0 older_app=tiles_not_explained")
            return
        time.sleep(3)
    check(len(items) == READY_ITEMS and
          all(status == "pass" for status, _ in items.values()),
          f"{label}_READINESS {items}")
    passed(label, f"ready={len(items)}/{READY_ITEMS} restarts=0")


def settle_tiles(phone):
    """The new app on data of the older one, without generating it again."""
    data = phone.root / "game-data"
    lost = next(data.glob("mmaps/0860_*.mmtile"))
    content = lost.read_bytes()
    phone.step("lose", lost.name)
    before = fingerprint(data)
    # Newer ones of these apps keep the reasons; then one tile is open.
    known = (data / "dbc/mmap-generator-skips.txt").exists()
    ended = phone.step_killed_at("CHECKED 0/1" if known else "CHECKED 1/3",
                                 "settle")
    check(f"UNSETTLED {1 if known else 3}" in ended, f"UNSETTLED {ended}")
    check(fingerprint(data) == before, "CHANGED_BEFORE_THE_END")
    done = phone.step("settle")
    check("SETTLED " + ("0+1 | " if known else
                        "2+1 | 2 places of the game world have nothing to "
                        "walk on. ") +
          "1 missing movement map was built again.\nUNSETTLED 0\n" in done,
          "SETTLE " + done[-800:])
    check(lost.read_bytes() == content, "BUILT_DIFFERENTLY")
    after = fingerprint(data)
    changed = {name for name in before if after.get(name) != before[name] and
               (data / name).is_file()}
    check(changed == {".loa-game-data-staged.json"} and
          {name for name in after if name not in before} ==
          {f"mmaps/{lost.name}"} | (set() if known else
                                    {"dbc/mmap-generator-skips.txt"}),
          f"CHANGED {changed}")
    check(not (phone.root / "mmap-replay").exists(), "REPLAY_LEFT_BEHIND")
    passed("OLDER_DATA_SETTLED_AFTER_A_KILL",
           f"explained={0 if known else 2} built_again=1 identical=yes "
           "other_files=unchanged")


def bots_online(phone, wanted):
    deadline = time.monotonic() + 180
    count = 0
    while time.monotonic() < deadline:
        count = int(phone.sql("SELECT COUNT(*) FROM characters.characters "
                              "WHERE online = 1"))
        if count >= wanted:
            break
        time.sleep(3)
    return count


def left_world(phone, name):
    """Saved: after a lost connection the server would wait 60 s for that."""
    deadline = time.monotonic() + 100
    while time.monotonic() < deadline:
        if phone.sql("SELECT online FROM characters.characters WHERE name = "
                     f"'{name}'") == "0":
            return
        time.sleep(1)
    fail("STILL_ONLINE " + name)


def position(phone, name):
    row = phone.sql("SELECT guid, race, class, map, position_x, position_y "
                    f"FROM characters.characters WHERE name = '{name}'")
    check(row, "CHARACTER_MISSING " + phone.last_words())
    return [float(value) for value in row.split("\t")]


def walk(phone, x, y, account, password):
    """Logs in, walks there and leaves the game as a player does."""
    height = phone.sql("SELECT position_z FROM characters.characters WHERE "
                       "name = 'Firsthero'")
    done = phone.client("--cmd", "play", "--account", account, "--hold", "12",
                        "--step", f"walk {x:.2f},{y:.2f},{height}",
                        password=password)
    check(done.returncode == 0 and "LOGIN-OK" in done.stdout,
          "PLAY " + (done.stdout + done.stderr)[-1500:] + phone.last_words())
    left_world(phone, "Firsthero")
    return done


def reachable(host, port):
    try:
        socket.create_connection((host, port), timeout=5).close()
        return True
    except OSError:
        return False


def realm_choice(folder, address, clients):
    """What the original server code answers these clients."""
    source = REPO / "src/server/shared/Realms/Realm.cpp"
    commands = subprocess.run(["ninja", "-C", str(BUILD), "-t", "commands",
                               "authserver"], capture_output=True, text=True,
                              timeout=60).stdout.splitlines()
    words = shlex.split(next(line for line in commands
                             if line.endswith(f"-c {source}")))
    flags = [word for word in words[words.index("time") + 2:]
             if word.startswith(("-D", "-I", "-std", "-march"))]
    tool = folder / "realm_choice"
    done = subprocess.run(["g++", *flags, "-include", "memory", "-isystem",
                           str(BUILD.parent / "deps/usr/include"), "-o",
                           str(tool), str(source),
                           str(REPO / "tests/android_first_run/"
                               "realm_choice.cpp")],
                          capture_output=True, text=True, timeout=300)
    check(done.returncode == 0, "REALM_CHOICE " + done.stderr[-1500:])
    return subprocess.run([str(tool), address, *clients], check=True,
                          capture_output=True, text=True,
                          timeout=60).stdout.split()


def gm_accounts(phone, password):
    """Two accounts made in the app: one named admin without the mark, one
    with it. What counts is what the running server lets them do. Its command
    levelup is one that only the role of full administrators has."""
    heroes = {"Plainhero": "ADMIN", "Keeperhero": "KEEPER"}

    def levels():
        return [int(phone.sql("SELECT level FROM characters.characters WHERE "
                              f"name = '{name}'")) for name in heroes]

    def command(name):
        """Said in the character's own language, as the real client does it.
        Returns whether the others heard it, and the level the server names.
        A line that got lost would look like a refused command."""
        done = phone.client("--cmd", "play", "--account", heroes[name],
                            "--hold", "10", "--step", "say .levelup 4",
                            "--step", "say .account", **{"password": password})
        check(done.returncode == 0 and "LOGIN-OK" in done.stdout,
              f"GM_LOGIN {name} " + (done.stdout + done.stderr)[-1500:])
        left_world(phone, name)
        heard = re.findall(r"chat type=(\w+) lang=(\d+) .*?msg=\"(.*)\"",
                           done.stdout)
        level = [text.rsplit(" ", 1)[1] for kind, _, text in heard
                 if kind == "SYSTEM" and text.startswith("Your account level")]
        return ("SAY", "7", ".levelup 4") in heard, level

    start(phone, "START_FOR_THE_GM_ACCOUNT")
    before = people(phone)
    for name, marked, role in (("admin", "false", "player, without GM rights"),
                               ("Keeper", "true", "GM, with full administ")):
        made = phone.step("account-role", name, marked, stdin=password + "\n")
        check(f"Account {name.upper()} created (id " in made and
              f"Role: {role}" in made, f"GM_ROLE_TOLD {made}")
    check([before[0], before[1]] == ["1", "0"] and
          people(phone)[:2] == ["3", "1"] and phone.sql(
              "SELECT a.username, r.gmlevel, r.RealmID FROM auth.account a "
              "JOIN auth.account_access r ON r.id = a.id") ==
          "KEEPER\t3\t-1", f"GM_RIGHTS {people(phone)}")
    # Again, with the mark: nobody is promoted by a second try.
    check("ACCOUNT_EXISTS" in phone.step(
        "account-role", "admin", "true", stdin="other\n", expect=False) and
        people(phone)[:2] == ["3", "1"], "GM_BY_A_SECOND_TRY")
    for name, account in heroes.items():
        done = phone.client("--cmd", "create", "--account", account,
                            "--create-name", name, "--create-race", "1",
                            "--create-class", "1", **{"password": password})
        check(done.returncode == 0, "GM_CREATE " + done.stdout[-1500:])
    check(levels() == [1, 1], f"GM_FIRST_LEVELS {levels()}")
    answers = [(True, ["0"]), (False, ["3"])]
    said = [command(name) for name in heroes]
    check(levels() == [1, 5] and said == answers,
          f"GM_COMMANDS {levels()} {said}")
    phone.step("stop")
    passed("GM_ONLY_BY_THE_MARK", "admin_unmarked=only_talk level=0 "
           "marked=obeyed level=3 second_try=no_change")
    start(phone, "START_WITH_THE_GM_ACCOUNT")
    said = [command(name) for name in heroes]
    check(levels() == [1, 9] and said == answers and
          people(phone)[:2] == ["3", "1"],
          f"GM_AFTER_RESTART {levels()} {said}")
    phone.step("stop")
    passed("GM_RIGHTS_PERSIST", "restart=same")


def belongings(phone, name):
    """What a character is and has, without the numbers this server gave."""
    me = ("(SELECT guid FROM characters.characters WHERE name = "
          f"'{name}')")
    queries = {
        "who": "SELECT race, class, gender, level, xp, money, playerBytes, "
               "playerBytes2, equipmentCache FROM characters.characters "
               f"WHERE guid = {me}",
        "titles": "SELECT knownTitles FROM characters.characters WHERE "
                  f"guid = {me}",
        "explored": "SELECT exploredZones FROM characters.characters WHERE "
                    f"guid = {me}",
        "items": "SELECT IFNULL(b.itemEntry, 0), i.slot, t.itemEntry, "
                 "t.count, t.charges, t.flags, t.enchantments, t.durability, "
                 "t.creatorGuid = 0 FROM characters.character_inventory i "
                 "JOIN characters.item_instance t ON t.guid = i.item AND "
                 "t.owner_guid = i.guid LEFT JOIN characters.item_instance b "
                 f"ON b.guid = i.bag WHERE i.guid = {me} ORDER BY 1, 2, 3"}
    for table, columns in (("spell", "spell, active, disabled"),
                           ("skills", "skill, value, max"),
                           ("queststatus", "quest, status, explored"),
                           ("achievement", "achievement, date"),
                           ("reputation", "faction, standing, flags"),
                           ("homebind", "mapId, zoneId, posX, posY, posZ")):
        queries[table] = (f"SELECT {columns} FROM characters.character_"
                          f"{table} WHERE guid = {me} ORDER BY 1, 2")
    return {kind: phone.sql(query) for kind, query in queries.items()}


def character_moves(phone, password):
    """The character of the game master, with what it got in the game, leaves
    as a file and comes back under another name, in the account of somebody
    without rights. The files are handled by the code of the page; what counts
    is what the running server makes of the new character."""
    file = phone.base / "Keeperhero.pdump"

    def play(account, name, *steps):
        done = phone.client("--cmd", "play", "--account", account, "--char",
                            phone.sql("SELECT guid FROM characters.characters "
                                      f"WHERE name = '{name}'"), "--hold", "8",
                            *(word for step in steps
                              for word in ("--step", step)),
                            **{"password": password})
        check(done.returncode == 0 and "LOGIN-OK" in done.stdout,
              f"MOVE_LOGIN {name} " + (done.stdout + done.stderr)[-1500:] +
              phone.last_words())
        left_world(phone, name)
        return done.stdout

    def others():
        """Everybody else, the bots too, and who may command."""
        return (phone.sql("SELECT COUNT(*) FROM characters.characters WHERE "
                          "name <> 'Movedhero'"),
                belongings(phone, "Firsthero"), belongings(phone, "Plainhero"),
                phone.sql("SELECT id, gmlevel, RealmID FROM "
                          "auth.account_access"))

    def marked(name):
        """Switched to being a game master (PLAYER_EXTRA_GM_ON)."""
        return phone.sql("SELECT extra_flags & 1 FROM characters.characters "
                         f"WHERE name = '{name}'")

    def obeyed(said):
        return '".levelup 4"' not in said, re.findall(
            r'Your account level is: (\d+)', said)

    start(phone, "START_BEFORE_THE_MOVE")
    # Worn, in the backpack, and the last two of the swords in the worn bag.
    play("KEEPER", "Keeperhero", "say .additem 4496 2", "say .additem 38",
         "say .additem 5976", "equip 4496", "equip 38", "equip 5976",
         "say .additem 2589 37", "say .additem 25 15",
         "say .modify money 123456", "say .quest add 28714",
         "say .achievement add 6", "say .titles add 5", "say .gm on")
    kept, rest = belongings(phone, "Keeperhero"), others()
    items = [line.split("\t")[:4] for line in kept["items"].splitlines()]
    check(len(items) == 21 and ["0", "3", "38", "1"] in items and
          ["0", "18", "5976", "1"] in items and
          ["0", "19", "4496", "1"] in items and
          ["4496", "1", "25", "1"] in items and
          kept["who"].split("\t")[3:6] == ["9", "0", "123456"] and
          kept["queststatus"] == "28714\t3\t0" and
          kept["achievement"].startswith("6\t") and
          kept["titles"].split() != ["0"] * 8 and
          marked("Keeperhero") == "1", f"NOTHING_TO_MOVE {kept}")
    before = people(phone)
    refused = phone.step("character-out", "Keeperhero", file, expect=False)
    check(not file.exists() and "DB_ALREADY_RUNNING" in refused,
          "MOVED_WHILE_RUNNING " + refused[-600:])
    phone.step("stop")

    contents = ("Level 9 Human Warrior: 21 items, 1 skill or profession, 1 "
                "quest in progress, 1 achievement\n")
    out = phone.step("character-out", "Keeperhero", file)
    check(f"PREVIEW Keeperhero, {contents}" in out and
          re.search(r"^SAVED \d+$", out, re.M) and
          file.stat().st_mode & 0o077 == 0, "MOVE_OUT " + out[-800:])
    content = file.read_bytes()
    taken = phone.step("character-in", file, "ADMIN", "Keeperhero")
    check(f"PREVIEW Keeperhero, {contents}NAME taken Keeperheroa\nTAKEN "
          "Keeperheroa\nUNFINISHED false\n" == taken, "MOVE_TAKEN " + taken)
    made = phone.step("character-in", file, "ADMIN", "Movedhero")
    check(f"PREVIEW Movedhero, {contents}IMPORTED Movedhero\nUNFINISHED "
          "false\n" in made and file.read_bytes() == content,
          "MOVE_IN " + made)

    start(phone, "START_AFTER_THE_MOVE")
    check(belongings(phone, "Movedhero") == kept and others() == rest and
          belongings(phone, "Keeperhero") == kept and
          marked("Movedhero") == "0" and people(phone) == [
              before[0], before[1], str(int(before[2]) + 1)],
          f"MOVED_DIFFERENTLY {belongings(phone, 'Movedhero')} {kept}")
    place = position(phone, "Movedhero")
    said = play("ADMIN", "Movedhero", "say .levelup 4", "say .account",
                f"walk {place[4] + 9:.2f},{place[5] + 6:.2f},"
                f"{kept['homebind'].rsplit(chr(9), 1)[1]}")
    check(obeyed(said) == (False, ["0"]), f"MOVED_RIGHTS {obeyed(said)}")
    # The server itself takes titles away whose achievement is not there; in
    # the made-up tables that is every one, so both lose it at the login. Only
    # the new one walks about and gets to know the place.
    play("KEEPER", "Keeperhero")
    for number in range(2):
        now = belongings(phone, "Movedhero")
        original = belongings(phone, "Keeperhero")
        walked = position(phone, "Movedhero")
        check({name for name in kept if now[name] != kept[name]} ==
              {"titles", "explored"} and
              {name for name in kept if original[name] != kept[name]} ==
              {"titles"} and now["titles"] == original["titles"] and
              others() == rest and marked("Movedhero") == "0" and
              8 < ((walked[4] - place[4]) ** 2 +
                   (walked[5] - place[5]) ** 2) ** 0.5 < 14,
              f"MOVED_AND_PLAYED {number} {now} {kept} {walked} {place}")
        phone.step("stop")
        if number == 0:
            start(phone, "START_WITH_BOTH")
            said = play("ADMIN", "Movedhero", "say .account")
            play("KEEPER", "Keeperhero")
            check(obeyed(said)[1] == ["0"], "MOVED_RIGHTS_LATER")
    passed("CHARACTER_MOVED_BY_FILE", "items=21 worn=3 in_bag=2 rights=none "
           "original=unchanged others=unchanged restart=same")


def database_closed(phone, label):
    """No other program reaches the database, in either network mode. The page
    is told so by the engine; this host also shows the engine's sockets."""
    if not phone.tells_database:
        return
    told = phone.step("database")
    check(re.fullmatch(r"DATABASE private=true configured=true engine=MariaDB "
                       r"11\.8\.\d+ login=mysql_native_password\n", told),
          f"DATABASE_TOLD {told}")
    engine = [path for path in Path("/proc").glob("[0-9]*") if os.path.lexists(
        path / "exe") and readlink(path / "exe") ==
        f"{phone.libs}/libmariadbd.so"]
    check(len(engine) == 1, f"DATABASE_ENGINES {engine}")
    held = {readlink(path) for path in (engine[0] / "fd").iterdir()}
    network = {f"socket:[{line.split()[9]}]" for kind in
               ("tcp", "tcp6", "udp", "udp6") for line in
               (engine[0] / "net" / kind).read_text().splitlines()[1:]}
    check(any(name.startswith("socket:") for name in held) and
          not held & network, "DATABASE_HAS_A_NETWORK_SOCKET")
    check((phone.root / "run").stat().st_mode & 0o077 == 0,
          "DATABASE_SOCKET_FOR_OTHERS")
    passed("DATABASE_CLOSED_TO_OTHERS", f"mode={label}")


def readlink(path):
    try:
        return os.readlink(path)
    except OSError:
        return ""


def local_network(phone, x, y, account, password):
    """Offered at an address of the network, then for this device again. The
    app's own code sets an address this host does not have, which has to stop
    the start. For the game itself 127.0.0.2 takes its place in all files and
    in the realm list: builds for a host accept it, the app never does."""
    far, near = "192.168.213.77", "127.0.0.2"
    config = phone.root / "config/backend.conf"
    values = dict(line.split("=", 1) for line in
                  config.read_text().splitlines() if "=" in line)
    env = {**os.environ, "COMPANION_BACKEND_CONFIG": str(config),
           "HOME": str(phone.root), "TMPDIR": str(phone.root / "db/tmp"),
           "MYSQL_UNIX_PORT": values["socket"]}

    def helper(name, *args):
        done = subprocess.run([str(phone.libs / f"libcompanion_{name}.so"),
                               *args], env=env, capture_output=True, text=True,
                              timeout=900)
        check(done.returncode == 0, f"NETWORK_{args[0]} " + (
            done.stdout + done.stderr)[-800:] + phone.last_words())
        return done.stdout

    def move(old, new):
        for path in (config, phone.root / "config/authserver.conf",
                     phone.root / "config/worldserver.conf"):
            text = path.read_bytes()
            check(text.count(old.encode()) == 1, f"NETWORK_NAMED {path.name}")
            path.write_bytes(text.replace(old.encode(), new.encode()))
        port = str(phone.world_port)
        helper("db", "update-realm-address", "--config-dir",
               values["config_dir"], "--db-data-dir", values["db_data_dir"],
               "--run-dir", values["run_dir"], "--tmp-dir",
               str(phone.root / "db/tmp"), "--log-dir", values["log_dir"],
               "--socket", values["socket"], "--mariadbd", values["mariadbd"],
               "--mariadb-cli", values["mariadb_cli"], "--world-port", port,
               "--realm-address", new)

    # The phone itself, others in its network, one behind another router and
    # one that comes over 127.0.0.1 all get the one address that is served.
    clients = (far, "192.168.213.5", "192.168.1.5", "10.0.0.7", "127.0.0.1")
    check(realm_choice(phone.base, far, clients) == [f"{far}:8085"] * 5 and
          realm_choice(phone.base, "127.0.0.1", ["127.0.0.1"]) ==
          ["127.0.0.1:8085"], "REALM_CHOICE")
    passed("ONE_ADDRESS_FOR_EVERY_CLIENT", "code=original")

    ports = (phone.auth_port, phone.world_port)
    done = phone.step("network", "lan", far)
    check(f"NETWORK lan {far} realm={far}/{far}:{ports[1]}\n" in done,
          "NETWORK_SET " + done[-600:])
    refused = phone.step("start", expect=False)
    check("LAN_ADDRESS_MISSING" in refused, "NETWORK_REFUSED " +
          refused[-800:])
    check(not any(reachable("127.0.0.1", port) for port in ports),
          "NETWORK_STARTED_ELSEWHERE")
    passed("ABSENT_ADDRESS_REFUSED", "started=nothing")

    move(far, near)
    helper("backend", "start", "explicit")
    check(all(reachable(near, port) and not reachable("127.0.0.1", port)
              for port in ports), "NETWORK_LISTENERS")
    row = phone.sql("SELECT address, localAddress, port FROM auth.realmlist")
    check(row.split() == [near, near, str(ports[1])], f"NETWORK_REALM {row}")
    phone.host = near
    # A client of 127.x is given its own address, so the realm list cannot
    # show the stand-in; the choice for real addresses is checked above.
    check(len(realms(phone, account, password)) == 1, "NETWORK_LOGIN")
    walk(phone, x + 6, y, account, password)
    database_closed(phone, "local_network")
    helper("backend", "stop", "default")
    check(not any(reachable(near, port) for port in ports),
          "NETWORK_LEFT_OPEN")
    move(near, far)
    passed("PLAYED_AT_ONE_ADDRESS", f"address={near} this_device=closed "
           "stand_in=yes")

    done = phone.step("network", "local", "-")
    check(f"NETWORK local 127.0.0.1 realm=127.0.0.1/127.0.0.1:{ports[1]}\n"
          in done and "bind_address" not in config.read_text(),
          "NETWORK_BACK " + done[-600:])
    phone.host = "127.0.0.1"
    start(phone, "START_FOR_THIS_DEVICE_AGAIN")
    check(all(reachable("127.0.0.1", port) and not reachable(near, port)
              for port in ports), "NETWORK_NOT_CLOSED")
    database_closed(phone, "this_device")
    walk(phone, x, y, account, password)
    phone.step("stop")
    passed("THIS_DEVICE_ONLY_AGAIN")


def pack_tool(folder):
    """Builds the program that writes the archives of the game folder."""
    tool = folder / "mpq_pack"
    done = subprocess.run(
        ["g++", "-std=c++17", "-O2", "-isystem",
         str(REPO / "dep/StormLib/src"),
         str(REPO / "tests/android_first_run/mpq_pack.cpp"),
         str(BUILD / "dep/StormLib/libstorm.a"), f"-L{LIBRARIES}",
         f"-Wl,-rpath,{LIBRARIES}", "-lz", "-lbz2", "-ldl", "-lpthread",
         "-o", str(tool)], capture_output=True, text=True, timeout=300)
    check(done.returncode == 0, "PACK_TOOL " + done.stderr[-800:])
    return tool


def fingerprint(folder):
    return {str(path.relative_to(folder)): (
        path.stat().st_mtime_ns, "" if path.is_dir() else
        hashlib.sha256(path.read_bytes()).hexdigest())
        for path in sorted(folder.rglob("*"))}


def older_source(base, revision):
    """The app's code of an earlier revision."""
    folder = base / "older"
    folder.mkdir()
    packed = subprocess.run(["git", "-C", str(REPO), "archive", revision,
                             "contrib/android"], capture_output=True,
                            timeout=120)
    check(packed.returncode == 0, "OLD_REVISION " +
          packed.stderr.decode(errors="replace")[-300:])
    subprocess.run(["tar", "-x", "-C", str(folder)], input=packed.stdout,
                   check=True, timeout=120)
    return folder


def refused(phone):
    """The older app ends where the first real game folder ended: its
    extractor lists the furniture of a building in a way that its own check
    does not take. After the update the generation goes on from there."""
    output = phone.step("generate", expect=False)
    check("EXTRACTION_VMAPS_INCOMPLETE placed_list" in output and
          "STAGE vmaps 1/1" not in output, f"REFUSAL {output[-900:]}")
    work = phone.root / "extraction-output"
    before = {name: digest for name, digest in fingerprint(work).items()
              if name.endswith((".map", ".dbc", ".db2"))}
    check(len(before) > 200, f"REFUSAL_KEPT {len(before)}")
    phone.reached("refusal")
    output = "\n".join(phone.step_killed_at("STAGE vmaps 1/1", "generate"))
    after = fingerprint(work)
    check("RESUME true" in output and all(
        after.get(name) == digest for name, digest in before.items()),
        f"MADE_AGAIN {output[-1500:]}")
    passed("WENT_ON_AFTER_A_REFUSAL", f"files_kept={len(before)}")


def generate(phone):
    """From the owner's game folder to published data and a full database."""
    game = phone.base / "game"
    game.mkdir()
    tables = client_data.write(REPO, game, pack_tool(phone.base))
    for path in (*game.rglob("*"), game):
        path.chmod(stat.S_IRUSR | (stat.S_IXUSR if path.is_dir() else 0))
    before = fingerprint(game)
    copied = phone.step("copy", game)
    check("COPIED files=44 locale=enGB build=18273" in copied,
          "COPY " + copied[-500:])
    passed("GAME_FOLDER_CHECKED_AND_COPIED", f"client_tables={tables}")

    if phone.update is not None and phone.update[0] == "refusal":
        refused(phone)
    # An older app knows nothing of the map without terrain.
    phone.step_killed_at(f"STAGE mmaps 2/{8 if phone.finds_objects else 7}",
                         "generate")
    phone.reached("generation")
    today = phone.finds_objects
    maps, walked = (8, 14) if today else (7, 12)
    ended = phone.step_killed_at(f"STAGE mmaps 4/{maps}", "generate",
                                 only="libmmaps_generator.so")
    if today:
        check(any(line.startswith("FAILED Extraction interrupted before "
                                  "completion. The program that builds")
                  for line in ended), f"GENERATOR_ENDED {ended[-12:]}")
    resumed = phone.step_killed_at("GENERATED", "generate")
    for line in ("RESUME true", "STAGE tables 1/1 reused",
                 "STAGE vmaps 1/1 reused", f"STAGE mmaps 4/{maps} reused",
                 f"STAGE mmaps {maps}/{maps}",
                 f"GENERATED maps={maps} tiles=14 mmap_tiles={walked}"):
        check(line in resumed, f"RESUME missing {line!r} {resumed}")
    passed("GENERATED_AFTER_TWO_KILLS",
           f"maps={maps} tiles=14 finished_maps=kept")
    check(not (phone.root / "game-data/maps").exists(), "PUBLISHED_TOO_EARLY")

    lines = phone.step_killed_at("FILLED ", "generate")
    for line in ("RESUME true", "ONLY_PUBLICATION_LEFT"):
        check(line in lines, f"PUBLISH missing {line!r} {lines}")
    check(not [line for line in lines if line.startswith("STAGE")],
          f"GENERATED_AGAIN {lines}")

    data = phone.root / "game-data"
    count = {kind: len(list(data.glob(kind))) for kind in (
        "dbc/*.dbc", "dbc/enGB/*.db2", "maps/*.map", "vmaps/*.vmtile",
        "vmaps/*.vmo", "mmaps/*.mmtile", "cameras/*.m2")}
    check(count["dbc/*.dbc"] + count["dbc/enGB/*.db2"] == tables and
          list(count.values())[2:] == [14, 12, 4 if today else 1, walked, 1],
          f"DATA {count}")
    # The reasons for the two terrain tiles without a movement map, one of
    # them on a map that was finished before the interruptions, and for the
    # two empty corners of the map that is just one object.
    skips = data / "dbc/mmap-generator-skips.txt"
    if today:
        check(skips.read_text() == "0001_20_20 no_vertices\n"
              "0389_31_32 no_vertices\n0389_32_31 no_vertices\n"
              "0860_20_20 no_vertices\n", f"SKIPS {skips.read_text()!r}")
        check((data / "dbc/mmap-global-wmo-map-ids.txt").read_text() ==
              "0389\n" and (data / "vmaps/0389.vmtree").exists() and
              {path.name for path in data.glob("mmaps/0389*")} ==
              {"0389.mmap", "0389_31_31.mmtile", "0389_32_32.mmtile"},
              "MAP_WITHOUT_TERRAIN")
        passed("MAP_WITHOUT_TERRAIN", "solid_objects=yes mmap_tiles=2")
        doors = (data / "vmaps/GameObjectModels.dtree").read_bytes()
        found, at = {}, 8
        while at < len(doors):
            number, _, size = struct.unpack_from("<IBI", doors, at)
            found[number] = doors[at + 9:at + 9 + size].decode()
            at += 9 + size + 24
        check(doors[:8] == b"VMAP_4.3" and found == {
            101: "Crate.m2", 102: "Hall.wmo"}, f"DOORS {found}")
        passed("DOORS_AND_LIFTS", "solid=2 without_a_file=1")
    # The newest archive of the update chain has the hills at 83 yards.
    ground = (data / "maps/0000_48_32.map").read_bytes()
    lowest, highest = struct.unpack_from("<2f", ground, 60)
    check(80.9 < lowest < 81.1 and 84.9 < highest < 85.1,
          f"OLD_TERRAIN {lowest} {highest}")
    left = [name for name in ("game-data.next", "game-data.previous",
                              "extraction-output") if any(
                                  (phone.root / name).rglob("*"))]
    left += [str(path) for path in phone.root.rglob("*.MPQ")]
    check(not left, f"LEFT_BEHIND {left}")
    check(fingerprint(game) == before, "GAME_FOLDER_CHANGED")
    passed("PUBLISHED_AFTER_A_KILL",
           "generated_again=no temporary_files=gone game_folder=unchanged")

    # This kill also hit the database while it took in the server content.
    blocked = phone.step("start", expect=False)
    check("START_BLOCKED WORLD_CONTENT_INCOMPLETE" in blocked,
          "STARTED_HALF_FILLED " + blocked[-500:])
    output = phone.step("fill")
    kept = re.search(r"^CONTINUE (\d+)/(\d+)$", output, re.M)
    check(kept and 0 < int(kept[1]) < int(kept[2]) and
          "import resumed and completed\nSETUP_COMPLETE\n" in output,
          "FILL " + output[-1500:])
    passed("DATABASE_FILLED_AFTER_A_KILL", f"kept={kept[1]}/{kept[2]}")
    if today:
        settled = phone.step("settle")
        check(settled.startswith("UNSETTLED 0\n") and
              "SETTLED 0+0 " in settled, "UNSETTLED " + settled[-500:])


def finished_elsewhere(copy, generator):
    """The set as the workstation tools finish it, such as 1ece1a: with a
    coverage receipt of its own and without the app's list of files."""
    tool = load("mmap_coverage_receipt",
                REPO / "tools/mmap_coverage_receipt.py")
    (copy / "game-data-manifest.json").unlink()
    program, config = tool.sha256_file(generator), tool.config_hash(
        tool.DEFAULT_CONFIG)
    objects = (copy / tool.WMO_SIDECAR).read_text().split()
    entries = [{"tile": tile, "reason": reason, "exit_code": 0, "mmtiles": 0,
                "skip_line": f"{tile} {reason}"} for tile, reason in
               map(str.split, (copy / tool.SKIP_SIDECAR).read_text()
                   .splitlines()) if tile[:4] in objects]
    check(entries, "NO_PLACE_OUTSIDE_THE_TERRAIN")
    replay = copy / tool.REPLAY_SIDECAR
    replay.write_text(json.dumps({
        "schema": tool.REPLAY_SCHEMA, "build": 18414,
        "generator_sha256": program, "config_sha256": config,
        "entries": entries}))
    tool.generate(copy, copy / tool.RECEIPT_SIDECAR, 18414, program, config,
                  replay)


def reuse(first, second, receipt):
    """The data of one app in another, empty one; the first one keeps it."""
    generate(first)
    first.reached("data")
    own = {name: fingerprint(first.root / name)
           for name in ("game-data", "db", "config")}
    shared = second.base / "Documents"
    shared.mkdir()
    (shared / "letter.txt").write_text("private")
    first.step_killed_at("HALFWAY ", "export", shared, "stop")
    copy = next(shared.glob("* game data enGB *"))
    check("IMPORT_COPY_NOT_FINISHED" in second.step(
          "import", shared, expect=False), "HALF_A_COPY_IMPORTED")
    done = first.step("export", shared)
    check({name: fingerprint(first.root / name) for name in own} == own,
          "EXPORT_CHANGED_THE_APP")
    files = {str(path.relative_to(copy)) for path in copy.rglob("*")
             if path.is_file()}
    data = {str(path.relative_to(first.root / "game-data")) for path in
            (first.root / "game-data").rglob("*") if path.is_file()}
    check(files == data - {".loa-game-data-staged.json"} |
          {"game-data-manifest.json"} and f"files={len(files) - 1} " in done,
          f"EXPORTED {sorted(files ^ data)[:9]} {done[-400:]}")
    secrets = [line.split("=", 1)[1].encode() for line in
               (first.root / "config/db-credentials").read_text().splitlines()
               if "PASS" in line]
    check(secrets and not any(secret in path.read_bytes() for path in
                              copy.rglob("*") if path.is_file()
                              for secret in secrets), "SECRET_IN_THE_COPY")
    passed("DATA_COPIED_AFTER_A_KILL", f"files={len(files) - 1} "
           "first_app=unchanged database=no accounts=no settings=no")
    if receipt:
        finished_elsewhere(copy, first.libs / "libmmaps_generator.so")
    before = fingerprint(shared)
    done = second.step("import", shared, *(["no list"] if receipt else []))
    check(f"IMPORTED files={len(files) - 1 + 2 * receipt} locale=enGB" in
          done, "IMPORT " + done[-500:])
    check(fingerprint(shared) == before, "IMPORT_CHANGED_THE_COPY")
    passed("COPY_IMPORTED_INTO_AN_EMPTY_APP",
           f"compared_with_list={'no' if receipt else 'yes'}")
    # Until this app, a generation left these groups out without a word.
    complete = "vmaps/GameObjectModels.dtree" in files
    known = "dbc/mmap-generator-skips.txt" in files
    gaps = second.step("gaps")
    check(gaps == "GAPS missing_dungeons=" + (
        "none doors_and_lifts=present" if complete else
        "389 doors_and_lifts=missing") +
        f" unsettled={0 if known else 2}\n", gaps)
    passed("GAPS_NAMED", gaps[5:].strip())
    check("SETUP_COMPLETE" in second.step("fill"), "FILL")
    if receipt:
        data = second.root / "game-data"
        before = fingerprint(data)
        done = second.step("settle")
        check("SETTLED 0+0 | Nothing was missing.\n" in done and
              fingerprint(data) == before, "RECEIPT_TOUCHED " + done)
        passed("SET_WITH_ITS_OWN_RECEIPT", "check_needed=no unchanged=yes")
    else:
        settle_tiles(second)
    check({name: fingerprint(first.root / name) for name in own} == own,
          "FIRST_APP_CHANGED")


def run(phone, restarts, prepare):
    prepare(phone)

    # The database runs only with the server, so this is the first look at
    # it; the bots are there by now.
    start(phone, "FIRST_START")
    check(people(phone) == ["0", "0", "0"], f"PRESET_PEOPLE {people(phone)}")
    check("0" == phone.step("accounts").splitlines()[0].split("=")[-1],
          "PRESET_ACCOUNT_COUNT")
    bots = int(phone.sql("SELECT COUNT(*) FROM characters.characters"))
    online = bots_online(phone, 50)
    check(bots >= 50 and online >= 50, f"BOTS {bots} online {online}")
    passed("NO_PRESET_PLAYERS_AND_BOTS_ONLINE", f"bots={bots} online={online}")

    account, password = "FIRSTPLAYER", "Pw" + secrets.token_hex(6)
    phone.step("account", account, stdin=password + "\n")
    check(people(phone) == ["1", "0", "0"], f"ACCOUNT_RIGHTS {people(phone)}")
    wrong = phone.client("--cmd", "test", "--account", account,
                         password=password + "x")
    check(wrong.returncode != 0, "WRONG_PASSWORD_ACCEPTED")
    done = phone.client("--cmd", "create", "--account", account,
                        "--create-name", "Firsthero", "--create-race", "1",
                        "--create-class", "1", password=password)
    check(done.returncode == 0, "CREATE " + (done.stdout +
          done.stderr)[-1500:] + phone.last_words())
    guid, race, job, number, x, y = position(phone, "Firsthero")
    check((race, job) == (1, 1), f"CREATED_WRONG {race} {job}")
    passed("ACCOUNT_LOGIN_CHARACTER", "rights=none wrong_password=refused")
    listed = realms(phone, account, password)
    check(len(listed) == 1 and listed[0][1:] ==
          (f"127.0.0.1:{phone.world_port}", 0, 0), f"REALM {listed}")
    passed("REALM_LIST_NAMES_THIS_WORLD", listed[0][1])

    done = walk(phone, x + 12, y + 5, account, password)
    moved = position(phone, "Firsthero")
    distance = ((moved[4] - x) ** 2 + (moved[5] - y) ** 2) ** 0.5
    check(moved[0] == guid and moved[3] == number and 8 < distance < 20,
          f"NOT_MOVED {distance:.1f} {done.stdout[-1200:]}")
    passed("ENTERED_WORLD_AND_MOVED", f"yards={distance:.1f}")

    phone.step("stop")
    check(phone.state().get("state") == "stopped", "STOP_STATE")
    private = (phone.root / "config/db-credentials").read_bytes()
    explained = phone.tiles_explained
    owner_writes(phone)
    written, former = server_files(phone), phone.libs
    phone.reached("character")
    if not explained:
        settle_tiles(phone)
    # Whatever server content the app carries, a full database stays.
    check("BUNDLED_WORLD_NOT_OFFERED" in phone.step("fill", expect=False),
          "FILLED_AGAIN")
    for role, port in (("AUTH", phone.auth_port), ("WORLD", phone.world_port)):
        with socket.create_server(("127.0.0.1", port)) as other:
            refused = phone.step("start", expect=False)
            check(f"{role}_PORT_IN_USE" in refused,
                  f"{role}_PORT_TAKEN " + refused[-800:])
            with socket.create_connection(("127.0.0.1", port), timeout=5):
                other.accept()[0].close()
    passed("OCCUPIED_PORT_REFUSED", "other_server=untouched ports=unchanged")
    start(phone, "SECOND_START")
    check(server_files(phone, former) == written, "START_CHANGED_FILES")
    check((phone.root / "config/db-credentials").read_bytes() == private,
          "NEW_DATABASE_PASSWORD")
    check(position(phone, "Firsthero")[:4] == moved[:4] and
          abs(position(phone, "Firsthero")[4] - moved[4]) < 0.5 and
          people(phone) == ["1", "0", "1"], "NOT_PERSISTENT")
    check(int(phone.sql("SELECT COUNT(*) FROM characters.characters")) ==
          bots + 1, "BOTS_MADE_AGAIN")
    done = phone.client("--cmd", "play", "--account", account, "--hold", "5",
                        password=password)
    check(done.returncode == 0 and "LOGIN-OK" in done.stdout,
          "SECOND_LOGIN " + (done.stdout + done.stderr)[-1200:])
    left_world(phone, "Firsthero")
    phone.step("stop")
    passed("CHARACTER_PERSISTS")

    # What comes after the backup is gone once it is restored, the rest is
    # there again.
    check("COMPANION_BACKUP_OK" in phone.step("backup", "first-backup"),
          "BACKUP")
    start(phone, "START_AFTER_BACKUP")
    walk(phone, x, y, account, password)
    back = position(phone, "Firsthero")
    phone.step("account", "LATERPLAYER", stdin=password + "\n")
    check(abs(back[4] - moved[4]) > 5 and
          people(phone) == ["2", "0", "1"], f"NOTHING_TO_RESTORE {back}")
    phone.step("stop")
    restored = phone.step("restore")
    check("RESTORE first-backup\n" in restored and
          "COMPANION_RESTORE_OK" in restored, "RESTORE " + restored[-800:])
    start(phone, "START_AFTER_RESTORE")
    again = position(phone, "Firsthero")
    check(again[:4] == moved[:4] and abs(again[4] - moved[4]) < 0.5 and
          abs(again[5] - moved[5]) < 0.5 and
          people(phone) == ["1", "0", "1"], f"NOT_RESTORED {again}")
    later = phone.client("--cmd", "test", "--account", "LATERPLAYER",
                         password=password)
    check(later.returncode != 0, "LATER_ACCOUNT_STILL_THERE")
    walk(phone, x, y, account, password)
    phone.step("stop")
    passed("BACKUP_RESTORED", "later_account=gone character=as_saved")

    if (phone.auth_port, phone.world_port) != STANDARD_PORTS:
        # Every start so far was at the ports of the older app.
        before = f"{phone.auth_port}/{phone.world_port}"
        done = phone.step("ports", *STANDARD_PORTS)
        check(f"PORTS {before} -> 3724/8085 address=127.0.0.1\n" in done,
              "PORTS " + done[-800:])
        phone.auth_port, phone.world_port = STANDARD_PORTS
        start(phone, "START_AT_THE_STANDARD_ADDRESS")
        listed = realms(phone, account, password)
        check([realm[1] for realm in listed] == ["127.0.0.1:8085"],
              f"REALM {listed}")
        walk(phone, x, y, account, password)
        phone.step("stop")
        passed("OLD_PORTS_KEPT_UNTIL_ASKED", f"before={before} "
               "now=3724/8085 realm=127.0.0.1:8085")

        written = server_files(phone)
    if phone.has_network:
        check(server_files(phone, former) == written or
              server_files(phone) == written, "FILES_BEFORE_NETWORK")
        written = server_files(phone)
        local_network(phone, x, y, account, password)
        check(server_files(phone) == written, "NETWORK_CHANGED_FILES")

    # The phone ends the app and every process of it in the middle of the
    # game. What was saved is there, and nobody has to import anything again.
    start(phone, "START_BEFORE_THE_KILL")
    check("WANTED true\n" in phone.step("want"), "NOT_WANTED")
    walk(phone, x + 6, y, account, password)
    before = (people(phone), position(phone, "Firsthero"), phone.sql(
        "SELECT COUNT(*) FROM characters.characters"))
    check(phone.kill() >= 3, "NOTHING_TO_KILL")
    start(phone, "RESTARTED_AFTER_THE_KILL", "resume")
    check(before == (people(phone), position(phone, "Firsthero"), phone.sql(
        "SELECT COUNT(*) FROM characters.characters")), "LOST_BY_THE_KILL")
    check("AFTER_END ATTACH allowed=false\n" in phone.step("resume"),
          "A_LIVING_SERVER_IS_ONLY_WATCHED")
    walk(phone, x, y, account, password)
    phone.step("stop")
    check("AFTER_END ENDED allowed=false\n" in phone.step("resume") and
          phone.state().get("state") == "stopped", "STOPPED_SERVER_RESTARTED")
    passed("KILLED_WHILE_RUNNING", "restarted=once data=same login=again "
           "continuity=no")

    persons = ["1", "0", "1"]
    if phone.has_gm:
        gm_accounts(phone, password)
        persons = ["3", "1", "3"]
    if phone.has_gm and phone.moves_characters:
        character_moves(phone, password)
        persons = ["3", "1", "4"]

    kept = None
    for number in range(1, restarts + 1):
        start(phone, f"RESTART_{number}")
        online = bots_online(phone, 50)
        now = (people(phone), position(phone, "Firsthero"), phone.sql(
            "SELECT COUNT(*) FROM characters.characters"))
        check(online >= 50 and now == (kept or now) and
              now[0] == persons, f"RESTART {online} {now} {kept}")
        kept = now
        phone.step("stop")
        check(phone.state().get("state") == "stopped", "STOP_STATE")
    # Backup and restore, both addresses, a kill and all these starts.
    check(b"K\xf6ln" in written[0] and server_files(phone) == written,
          "SERVER_FILES_CHANGED")
    passed("SERVER_FILES_BYTE_FOR_BYTE")

    secret = [str(path.relative_to(phone.root)) for path in
              phone.root.rglob("*") if path.is_file() and
              not path.is_relative_to(phone.root / "game-data") and
              password.encode() in path.read_bytes()]
    check(not secret, f"PASSWORD_ON_DISK {secret}")
    # Of 127.0.0.2, see local_network().
    check(not re.search(r"\b(?!127\.0\.0\.[12]\b)\d+\.\d+\.\d+\.\d+:\d+",
                        (phone.root / "logs/runtime.log").read_text()),
          "FOREIGN_ADDRESS")
    passed("PASSWORD_NOT_ON_DISK")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--flavor", required=True)
    parser.add_argument("--keep", action="store_true",
                        help="leave the folder of the run for a look")
    parser.add_argument("--restarts", type=int, default=0, metavar="N",
                        help="then start and stop it N more times")
    parser.add_argument("--old-apk", type=Path,
                        help="begin with this older app")
    parser.add_argument("--old-revision", metavar="REV",
                        help="the source revision of the older app")
    parser.add_argument("--update-at", default="character",
                        choices=("refusal", "generation", "character"))
    parser.add_argument("--old-program", type=Path, action="append",
                        default=[], metavar="FILE",
                        help="an x86-64 program of the older app, in place "
                             "of today's of the same name")
    parser.add_argument("--reuse-in", metavar="FLAVOR",
                        help="the older app only generates; its data is then "
                             "copied into an empty app of this flavor")
    parser.add_argument("--receipt", action="store_true",
                        help="with --reuse-in: as a set finished on a "
                             "workstation, with a receipt and without a list")
    args = parser.parse_args()
    check((args.old_apk is None) == (args.old_revision is None),
          "OLD_APK_AND_OLD_REVISION_BELONG_TOGETHER")
    builder = load("android_companion_apk",
                   REPO / "tools/android_companion_apk.py")
    # A short path: the database socket allows about 100 characters.
    base = Path(tempfile.mkdtemp(prefix="run1.", dir="/tmp"))
    phone = first = None
    try:
        flavor = builder.flavor_config(args.flavor)
        prepare = generate
        if args.reuse_in is not None:
            check(args.old_apk is not None, "REUSE_NEEDS_THE_OLDER_APP")
            for name in ("1", "2"):
                (base / name).mkdir()
            first = Phone(base / "1", flavor, args.old_apk,
                          older_source(base, args.old_revision))
            first.update = ("data", args.apk)
            phone = Phone(base / "2", builder.flavor_config(args.reuse_in),
                          args.apk)

            def prepare(second):
                reuse(first, second, args.receipt)
        elif args.old_apk is None:
            phone = Phone(base, flavor, args.apk)
        else:
            phone = Phone(base, flavor, args.old_apk,
                          older_source(base, args.old_revision),
                          args.old_program)
            phone.update = (args.update_at, args.apk)
        run(phone, args.restarts, prepare)
    finally:
        for used in (first, phone):
            if used is not None:
                used.kill()
                used.log.close()
        if args.keep:
            print(f"KEPT {base}")
        else:
            shutil.rmtree(base, ignore_errors=True)
    print("ANDROID_FIRST_RUN_CHECK_PASS host_only=yes game_folder=made_up "
          "programs=x86_64 arm64=no")


if __name__ == "__main__":
    main()
