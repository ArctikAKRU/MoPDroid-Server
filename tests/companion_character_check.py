#!/usr/bin/env python3
"""Import and export of one character with the native helper and a real engine.

Made-up characters only (tests/character_file). Checks what is refused, what is
converted and told, that an import is whole or not there at all, and that nothing
else in the database changes. Host evidence: Linux MariaDB 11.8.10, no Android.
"""
import argparse
import hashlib
import importlib.util
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / "tests/character_file"))
sys.dont_write_bytecode = True
import made_up  # noqa: E402

spec = importlib.util.spec_from_file_location(
    "db_init", REPO / "tests/companion_db_init_check.py")
db_init = importlib.util.module_from_spec(spec)
spec.loader.exec_module(db_init)
check = db_init.check
CheckFailure = db_init.CheckFailure
CASES = []


def passed(name):
    CASES.append(name)
    print(f"CASE_PASS {name}", flush=True)


def hexed(text):
    return text.encode().hex().upper()


class Server:
    """One installation with a stopped database, as the app has it."""

    def __init__(self, root, helper, engine, client, linux_build):
        self.root, self.helper, self.plans = root, helper, {}
        self.engine, self.client = Path(engine), Path(client)
        root.mkdir(mode=0o700)
        self.runtime = db_init.make_runtime_fixture(root, linux_build)
        made_up.game_tables(root / "game-data/dbc")
        done = db_init.run_capture(db_init.init_args(
            helper, self.runtime, root, engine=engine, client=client), timeout=180)
        check(done.returncode == 0, f"INIT_FAILED {done.stderr[-300:]}")
        self.secret = db_init.parse_credentials(root / "config/db-credentials")
        self.cnf = root / "test-client.cnf"
        db_init.write_client_cnf(self.cnf, root / "run/db.sock", "root",
                                 self.secret["DB_ROOT_PASSWORD"])
        self.app_cnf = root / "test-app.cnf"
        db_init.write_client_cnf(self.app_cnf, root / "run/db.sock",
                                 self.secret["DB_USER"], self.secret["DB_PASSWORD"])

    def sql(self, *statements):
        """Runs statements with the database started for them."""
        proc = db_init.start_server(self.engine, self.root / "config/mariadb.cnf",
                                    self.root / "log/test-server.log")
        try:
            db_init.wait_server(self.client, self.cnf, self.root / "run/db.sock", proc)
            out = []
            for statement in statements:
                done = db_init.query(self.client, self.cnf, statement, timeout=180)
                check(done.returncode == 0, f"SQL_FAILED {done.stderr[-300:]}")
                out.append(done.stdout)
        finally:
            db_init.stop_server(proc)
        return out if len(out) != 1 else out[0]

    def command(self, name, **more):
        args = [str(self.helper), name]
        for key, path in {
                "config-dir": "config", "db-data-dir": "dbdata", "run-dir": "run",
                "tmp-dir": "tmp", "log-dir": "log", "socket": "run/db.sock"}.items():
            args += [f"--{key}", str(self.root / path)]
        args += ["--mariadbd", str(more.pop("engine", self.engine)),
                 "--mariadb-cli", str(more.pop("client", self.client))]
        if name in ("character-inspect", "character-import"):
            args += ["--game-data-dir", str(self.root / "game-data")]
        for key, value in more.items():
            args += [f"--{key.replace('_', '-')}", str(value)]
        return args

    def run(self, name, **more):
        done = subprocess.run(self.command(name, **more), capture_output=True,
                              text=True, timeout=300)
        left = [path.name for path in (self.root / "run").iterdir()
                if path.name.startswith(".client-")]
        check(not left, f"TEMPORARY_FILES_LEFT {left}")
        return done

    def file(self, content, name="picked.pdump"):
        path = self.root / "tmp" / name
        path.write_bytes(content)
        path.chmod(0o600)
        return path

    def inspect(self, content):
        return self.run("character-inspect", source=self.file(content))

    def plan(self, content):
        """The mark of what the preview shows; made once for each file."""
        key = hashlib.sha256(content).hexdigest()
        if key not in self.plans:
            seen = fields(self.inspect(content).stdout, "SOURCE")
            if not seen:
                return "0" * 64             # refused; the import says why again
            self.plans[key] = seen[0]["plan"]
        return self.plans[key]

    def bring(self, content, account=1, name="Newname", **more):
        more.setdefault("plan", self.plan(content))
        path = self.file(content)
        return self.run("character-import", source=path, account=account,
                        sha256=more.pop("sha256", hashlib.sha256(content).hexdigest()),
                        name_hex=hexed(name), **more)

    def everything(self):
        """Every row of both databases that hold people's data."""
        tables = [line.split("\t") for line in self.sql(
            "SELECT TABLE_SCHEMA, TABLE_NAME, GROUP_CONCAT(CONCAT('IFNULL(HEX(`',"
            "COLUMN_NAME,'`),0)') ORDER BY ORDINAL_POSITION) FROM "
            "information_schema.COLUMNS WHERE TABLE_SCHEMA IN ('characters','auth') "
            "GROUP BY TABLE_SCHEMA, TABLE_NAME;").splitlines()]
        script = "".join(
            f"SELECT '{schema}.{table}',CONCAT_WS(',',{columns}) FROM "
            f"`{schema}`.`{table}`;\n" for schema, table, columns in tables)
        out = {}
        for line in self.sql(script).splitlines():
            table, _, values = line.partition("\t")
            out.setdefault(table, []).append(values)
        return {table: sorted(rows) for table, rows in out.items()}


def refused(done, code):
    check(done.returncode == 1 and
          re.fullmatch(rf"COMPANION_CHARACTER_FAIL code={code}( detail=\S+)?\n",
                       done.stderr) is not None,
          f"EXPECTED {code} GOT rc={done.returncode} {done.stderr[-300:]!r}")
    return done.stderr


def fields(output, kind):
    out = []
    for line in output.splitlines():
        name, _, rest = line.partition(" ")
        if name == f"COMPANION_CHARACTER_{kind}":
            out.append(dict(word.split("=", 1) for word in rest.split()))
    return out


def omitted(output):
    """(reason, item) -> all that is not zero."""
    out = {}
    for one in fields(output, "OMITTED"):
        values = {key: int(value) for key, value in one.items()
                  if key not in ("reason", "entry", "name_hex") and value != "0"}
        if "name_hex" in one:
            values["name"] = bytes.fromhex(one["name_hex"]).decode()
        out[one["reason"], one["entry"]] = values
    return out


def notes(output):
    return {note["code"]: int(note["count"]) for note in fields(output, "NOTE")}


def prepare(server):
    schema = (REPO / "sql/base/characters.sql").read_text(encoding="utf-8")
    updates = ""
    for path in sorted((REPO / "sql/updates/characters").glob("*.sql")):
        text = path.read_text(encoding="utf-8")
        # Not what the base has already, nor 100,000 names for bots.
        if path.name not in schema and "name_lists" not in path.name:
            updates += text + "\n"
    people = "".join(
        f"INSERT INTO auth.account (id,username,sha_pass_hash,v,s,expansion,"
        f"sessionkey) VALUES ({number},'{name}','','','',4,'');\n"
        for number, name in ((1, "FIRST"), (2, "SECOND"), (3, "FULL"), (4, "KNIGHT"),
                             (9, "RNDBOT7")))
    resident = made_up.character(guid=21, name="Resident", account=1, item=400,
                                 pet=50)
    rows = "USE characters;\n"
    for table, lines in resident.items():
        for values in lines:
            marks = ",".join("NULL" if value == "" and table == "characters" else
                             "X'%s'" % value.encode().hex() for value in values)
            rows += (f"INSERT INTO `{table}` VALUES ({marks});\n"
                     .replace("X''", "''"))
    # The rows of the resident are written by a server, so they are valid here.
    rows = rows.replace("NULL,NULL);", "0,0);")
    rows += ("INSERT INTO character_queststatus_objective VALUES (21,777,5);\n"
             "INSERT INTO character_queststatus_daily VALUES (21,32863,1700000000);\n"
             "INSERT INTO character_spell_charges VALUES (21,8,1700000000000,1);\n"
             "INSERT INTO character_pet_current VALUES (21,51);\n"
             "INSERT INTO character_aura_effect VALUES (21,0,0,40,-7);\n"
             "INSERT INTO pet_aura_effect VALUES (50,0,1,8,9);\n"
             "INSERT INTO character_bonus_roll VALUES (21,0.15);\n"
             "INSERT INTO account_spell VALUES (1,465,1,0),(1,21562,1,0);\n"
             # Its own one, one of the account that it earned, and two others.
             "INSERT INTO account_achievement SELECT 1,21,achievement,date FROM "
             "character_achievement WHERE guid=21;\n"
             "INSERT INTO account_achievement VALUES (1,21,7001,9),(1,99,7002,9),"
             "(3,21,7003,9);\n"
             "INSERT INTO account_battle_pet (id,accountId,species) VALUES (1,1,9),"
             "(2,1,9),(3,1,9),(4,3,9);\n"
             "INSERT INTO reserved_name VALUES ('forbidden');\n"
             "INSERT INTO mail (id,receiver,subject,body) VALUES (3,21,'a','b');\n"
             "INSERT INTO auth.realmcharacters VALUES (1,1,1);\n")
    for number in range(11):
        rows += ("INSERT INTO characters (guid,account,name,race,class,level,taximask)"
                 f" VALUES ({100 + number},3,'Full{chr(97 + number)}',1,8,1,'');\n")
    rows += ("INSERT INTO characters (guid,account,name,race,class,level,taximask) "
             "VALUES (150,4,'Knight',1,6,60,'');\n")
    numeric = "SET SESSION sql_mode='';\n"      # X'..' as text into numbers
    server.sql("USE characters;\nSET NAMES utf8mb4;\n" + schema + updates,
               people + made_up.WORLD_SQL,
               "SET NAMES utf8mb4;\n" + numeric + rows)


def changed(tables, table, **values):
    """A copy with other values in the first row of a table."""
    out = {name: [list(one) for one in rows] for name, rows in tables.items()}
    names = [name for name, _ in made_up.LAYOUTS[table]]
    for column, value in values.items():
        out[table][0][names.index(column)] = str(value)
    return out


def check_refused_files(server):
    sound = made_up.dump(made_up.character())
    text = sound.decode()
    insert = "INSERT INTO `character_skills` VALUES ("
    check(insert in text, "FIXTURE")
    one = "INSERT INTO `character_homebind`"
    cases = {
        "CHARACTER_FORMAT_UNKNOWN": (
            b"", b"hello\n", b"\0" * 50, b"\x89PNG\r\n" * 9,
            b"CREATE TABLE x (y INT);\n", b"DELETE FROM characters;\n",
            made_up.NOTES.encode(), text.replace(made_up.NOTES, "").encode(),
            ("-- MySQL dump 10.13\n" + text).encode()),
        "CHARACTER_STATEMENT_UNSUPPORTED": tuple(
            text.replace(one, other + "\n" + one).encode() for other in (
                "DROP TABLE `characters`;", "UPDATE `characters` SET `money`='1';",
                "DELETE FROM `characters`;", "SET @a=1;", "-- a remark",
                "INSERT INTO characters VALUES ('1');",
                "INSERT INTO `character_skills` (`guid`) VALUES ('1');",
                "INSERT INTO `character_skills` SELECT 1;",
                "REPLACE INTO `character_skills` VALUES ('77', '1', '1', '1');")),
        "CHARACTER_TABLE_UNSUPPORTED": tuple(
            text.replace(one, f"INSERT INTO `{table}` VALUES ('1');\n{one}").encode()
            for table in ("account", "auth`.`account", "account_access", "guild",
                          "character_queststatus_daily", "updates", "x" * 60)),
        "CHARACTER_ROW_BROKEN": (
            sound[:-5], sound[:sound.rindex(b"', '") + 2],
            text.replace(insert, insert + "1, ").encode(),
            text.replace(insert, insert + "NOW(), ").encode(),
            text.replace("'98', ", "'98' OR '1', ").encode(),
            text.replace("Zähler", "Z\\x").encode(),
            text.replace("Zähler", "Z', (SELECT 1), '").encode(),
            text.replace(one, "INSERT INTO `character_skills` VALUES ('77', '5', "
                         "'1', '1'); DROP TABLE `characters`;\n" + one).encode(),
            text.replace(one, "INSERT INTO `character_skills` VALUES ('77', '5', "
                         "'1', '1'), ('77', '6', '1', '1');\n" + one).encode()),
        "CHARACTER_LAYOUT_UNSUPPORTED": (
            text.replace("'98', ", "").encode(),
            text.replace("'98', ", "'98', '98', ").encode(),
            made_up.dump(changed(made_up.character(), "characters",
                                 taximask=made_up.numbers(114))),
            made_up.dump(changed(made_up.character(), "item_instance",
                                 enchantments=made_up.numbers(42)))),
        "CHARACTER_VALUE_MISSING": (
            made_up.dump(changed(made_up.character(), "characters", level="")),
            made_up.dump(changed(made_up.character(), "character_homebind", posX="")),
            made_up.dump(changed(made_up.character(), "character_pet", level=""))),
        "CHARACTER_VALUE_INVALID": tuple(
            made_up.dump(changed(made_up.character(), table, **{column: value}))
            for table, column, value in (
                ("characters", "level", 300), ("characters", "level", "8x"),
                ("characters", "level", "-1"), ("characters", "level", "0"),
                ("characters", "level", "0x50"), ("characters", "gender", 2),
                ("characters", "money", 10 ** 12), ("characters", "speccount", 3),
                ("characters", "position_x", "nan"),
                ("characters", "position_x", "1e99"),
                ("characters", "position_x", "1,5"),
                ("characters", "name", "Thirteenchars"),
                ("characters", "talentTree", "1;2"),
                ("characters", "xp", "99999999999999999999999"),
                ("character_skills", "value", 70000),
                ("character_inventory", "slot", 90),
                ("character_void_storage", "slot", 80),
                ("item_instance", "count", 0), ("item_instance", "text", "x" * 70000),
                ("character_pet", "specialization", -40000))) + (
            sound.replace("Zähler".encode(), b"Z\xe4hler"),
            sound.replace("Zähler".encode(), b"Z\\0hler")),
        "CHARACTER_ROW_TWICE": (
            text.replace(one, next(line for line in text.splitlines()
                                   if insert in line) + "\n" + one).encode(),),
        "CHARACTER_OWNER_MISMATCH": tuple(
            made_up.dump(changed(made_up.character(), table, **{column: 78}))
            for table, column in (("character_skills", "guid"),
                                  ("item_instance", "owner_guid"),
                                  ("character_pet", "owner"),
                                  ("character_equipmentsets", "guid"),
                                  ("character_void_storage", "playerGuid"))),
        "CHARACTER_ITEM_MISSING": (
            made_up.dump(changed(made_up.character(), "character_inventory", item=1)),
            made_up.dump(changed(made_up.character(), "character_inventory",
                                 bag=1003)),
            made_up.dump(changed(made_up.character(), "character_inventory",
                                 bag=5)),
            made_up.dump(changed(made_up.character(), "character_gifts",
                                 item_guid=5))),
        "CHARACTER_PET_MISSING": (
            made_up.dump(changed(made_up.character(), "pet_spell", guid=9)),),
        "CHARACTER_FILE_INCOMPLETE": tuple(     # cut between two lines, anywhere
            b"\r\n".join(sound.split(b"\r\n")[:count]) + b"\r\n"
            for count in range(4, sound.count(b"\r\n"))) + (
            sound[:-2], sound[:-4], b"== START DUMP ==\n" + sound,
            made_up.dump({name: rows for name, rows in made_up.character().items()
                          if name != "characters"}),),
        "CHARACTER_TOO_MANY_ROWS": (
            (text + next(line for line in text.splitlines()
                         if "`characters`" in line) + "\n").encode(),),
    }
    count = 0
    for code, files in cases.items():
        for content in files:
            started = time.monotonic()
            done = server.inspect(content)
            refused(done, code)
            check(done.stdout == "", "REFUSED_BUT_TOLD")
            check(time.monotonic() - started < 2, "DATABASE_STARTED_FOR_NOTHING")
            count += 1
    link = server.root / "tmp/link"
    link.symlink_to(server.file(sound))
    refused(server.run("character-inspect", source=link), "CHARACTER_FILE_UNSAFE")
    passed(f"files_refused_before_the_database count={count}")


def check_import(server):
    source = made_up.character()
    content = made_up.dump(source)
    before = server.everything()
    done = server.inspect(content)
    check(done.returncode == 0, f"INSPECT {done.stderr}")
    check(server.everything() == before, "INSPECT_CHANGED_SOMETHING")
    seen = fields(done.stdout, "PREVIEW")[0]
    check((seen["name_hex"], seen["race"], seen["class"], seen["gender"],
           seen["level"], seen["items"], seen["pets"]) ==
          (hexed("Oldname"), "1", "8", "1", "85", "8", "3"), f"PREVIEW {seen}")
    told = notes(done.stdout)
    check(told == {"ACHIEVEMENTS_OF_ACCOUNT": 2, "ADMIN_STATE_LEFT_OUT": 1,
                   "EFFECTS_LEFT_OUT": 2, "MAKERS_LEFT_OUT": 2,
                   "PARTS_NOT_IN_FILE": 1}, f"NOTES {told}")
    check(fields(done.stdout, "NAME") == [{"state": "free"}], "NAME_STATE")
    accounts = {one["name_hex"]: one["blocked"]
                for one in fields(done.stdout, "ACCOUNT")}
    check(accounts == {hexed("FIRST"): "none", hexed("SECOND"): "none",
                       hexed("FULL"): "CHARACTER_ACCOUNT_FULL",
                       hexed("KNIGHT"): "none"}, f"ACCOUNTS {accounts}")

    done = server.bring(content, account=1, name="nEWNAME")
    check(done.returncode == 0, f"IMPORT {done.stderr}")
    result = fields(done.stdout, "IMPORT_OK")[0]
    check(result["account"] == "1" and result["guid"] == "151", f"RESULT {result}")
    check(fields(done.stdout, "PREVIEW")[0]["name_hex"] == hexed("Newname"), "NAME")
    after = server.everything()
    for table, rows in before.items():
        if table != "auth.realmcharacters":
            check(set(rows) <= set(after.get(table, [])), f"CHANGED {table}")
    # 0x97 = 151 is the new number; nothing else has appeared.
    expected = {name: len(rows) for name, rows in source.items()}
    expected.update(character_achievement=3, character_aura=0, pet_aura=0,
                    character_declinedname=0)
    for table, rows in after.items():
        schema, _, name = table.partition(".")
        more = len(rows) - len(before.get(table, []))
        check(more == (expected.get(name, 0) if schema == "characters" else 0),
              f"ROWS {table} {more}")
    out = server.sql(
        "SELECT account,name,slot,playerFlags,extra_flags,at_login,grantableLevels,"
        "online,latency,money,level,last_login,taxi_path_point,project_original_guid "
        "IS NULL,deleteDate IS NULL,ROUND(position_x,2) FROM characters.characters "
        "WHERE guid=151;",
        "SELECT i.guid,i.itemEntry,v.bag,v.slot,i.creatorGuid,i.owner_guid FROM "
        "characters.character_inventory v JOIN characters.item_instance i ON "
        "i.guid=v.item WHERE v.guid=151 ORDER BY i.guid;",
        "SELECT id,owner,(SELECT COUNT(*) FROM characters.pet_spell s WHERE "
        "s.guid=p.id) FROM characters.character_pet p WHERE owner=151 ORDER BY id;",
        "SELECT item0,item1,setguid FROM characters.character_equipmentsets WHERE "
        "guid=151; SELECT item_guid FROM characters.character_gifts WHERE guid=151; "
        "SELECT itemId,slot,creatorGuid FROM characters.character_void_storage WHERE "
        "playerGuid=151 ORDER BY slot;",
        "SELECT * FROM auth.realmcharacters;",
        "SELECT HEX(data) FROM characters.character_account_data WHERE guid=151 AND "
        "type=1; SELECT HEX(name) FROM characters.character_cuf_profiles WHERE "
        "guid=151;")
    check(out[0] == "1\tNewname\t1\t536871936\t0\t0\t0\t0\t0\t123456789\t85\t0\t0\t1\t1\t"
                    "-8949.95\n", f"CHARACTER {out[0]!r}")
    check(out[1].splitlines() == [
        "408\t25\t0\t15\t0\t151", "409\t4496\t0\t19\t0\t151",
        "410\t4496\t0\t20\t0\t151", "411\t6948\t0\t23\t0\t151",
        "412\t38\t409\t0\t151\t151", "413\t45978\t409\t1\t0\t151",
        "414\t90001\t410\t7\t0\t151", "415\t90002\t0\t39\t0\t151"],
        f"ITEMS {out[1]!r}")
    check(out[2] == "53\t151\t1\n54\t151\t1\n55\t151\t1\n", f"PETS {out[2]!r}")
    check(out[3] == "408\t0\t10\n413\n64\t0\t151\n65\t3\t0\n", f"REFERENCES {out[3]!r}")
    check(out[4] == "1\t1\t2\n", f"REALM {out[4]!r}")
    check(out[5].split() == ["bind 'A' \"B\"\r\nline \\ two\x1a".encode().hex().upper(),
                             hexed("Zähler")], f"TEXTS {out[5]!r}")
    passed("import_converts_and_keeps_the_rest")

    again = server.bring(content, account=2, name="Second")
    check(again.returncode == 0, f"SECOND {again.stderr}")
    third = server.bring(content, account=1, name="Third")
    check(third.returncode == 0, f"THIRD {third.stderr}")
    final = server.everything()
    for table, rows in after.items():
        if table != "auth.realmcharacters":
            check(set(rows) <= set(final[table]), f"CHANGED_BY_REPEAT {table}")
    check(len(final["characters.item_instance"]) ==
          len(after["characters.item_instance"]) + 16, "ITEMS_OF_REPEAT")
    check(server.sql("SELECT * FROM auth.realmcharacters ORDER BY acctid;") ==
          "1\t1\t3\n1\t2\t1\n", "REALM_REPEAT")
    passed("same_file_again_in_two_accounts")


def check_refused_imports(server):
    source = made_up.character()
    content = made_up.dump(source)
    before = server.everything()

    def bring(content, **more):
        return server.bring(content, **{"name": "Another", **more})

    text = refused(bring(content, name="rESIDENT"), "CHARACTER_NAME_TAKEN")
    found = re.search(r"suggestion_hex=([0-9A-F]+)", text)
    check(found and bytes.fromhex(found[1]).decode() == "Residenta", f"OTHER {text}")
    for name in ("X", "Thirteenchars", "Two words", "Ab1", "Aaab", "Name-Realm",
                 "x'; DROP TABLE y", "Абvg", "\u202eevil"):
        refused(bring(content, name=name), "CHARACTER_NAME_INVALID")
    refused(bring(content, name="Forbidden"), "CHARACTER_NAME_RESERVED")
    refused(bring(content, account=3), "CHARACTER_ACCOUNT_FULL")
    for account in (9, 77):                     # an account of the bots, none
        refused(bring(content, account=account), "CHARACTER_ACCOUNT_MISSING")
    knight = made_up.dump(changed(source, "characters", **{"class": 6}))
    refused(bring(knight, account=4), "CHARACTER_DEATH_KNIGHT_LIMIT")
    refused(bring(content, sha256="0" * 64), "CHARACTER_SOURCE_CHANGED")
    refused(bring(content, plan="0" * 64), "CHARACTER_PLAN_CHANGED")
    refused(bring(made_up.dump(changed(source, "characters", level=91))),
            "CHARACTER_LEVEL_TOO_HIGH")
    refused(bring(made_up.dump(changed(source, "characters", race=9))),
            "CHARACTER_RACE_CLASS_UNKNOWN")
    config = server.root / "config/worldserver.conf"
    saved = config.read_text(encoding="utf-8")

    def setting(name, value):
        line = f"{name} = {value}"
        text, count = re.subn(rf"(?m)^{name}\s*=.*$", line, saved)
        config.write_text(text if count else f"{saved}\n{line}\n",
                          encoding="utf-8")

    try:
        setting("GameType", 1)
        refused(bring(made_up.dump(changed(source, "characters", race=2)),
                             name="Other"), "CHARACTER_OTHER_FACTION")
        setting("CharactersPerRealm", 1)        # the owner allows fewer
        refused(bring(content, account=4), "CHARACTER_ACCOUNT_FULL")
    finally:
        config.write_text(saved, encoding="utf-8")
    spell = server.root / "game-data/dbc/Spell.dbc"
    spell.rename(spell.with_suffix(".away"))
    refused(bring(content), "CHARACTER_GAME_DATA_MISSING")
    spell.write_bytes(b"WDBC" + b"\1" * 40)
    refused(bring(content), "CHARACTER_GAME_TABLE_INVALID")
    spell.with_suffix(".away").replace(spell)
    check(server.everything() == before, "REFUSED_IMPORT_CHANGED_SOMETHING")
    server.sql("ALTER TABLE characters.character_skills ADD COLUMN extra INT;")
    refused(bring(content), "CHARACTER_SCHEMA_UNSUPPORTED")
    server.sql("ALTER TABLE characters.character_skills DROP COLUMN extra;"
               "ALTER TABLE characters.character_skills ENGINE=MyISAM;")
    refused(bring(content), "CHARACTER_SCHEMA_UNSUPPORTED")
    server.sql("ALTER TABLE characters.character_skills ENGINE=InnoDB;")
    check(server.everything() == before, "REFUSED_IMPORT_CHANGED_SOMETHING")
    passed("names_accounts_limits_and_schema")


def check_numbers(server):
    """No item gets a number that is still written anywhere, though the item
    itself is gone: it would turn up there."""
    content = made_up.dump(made_up.character())
    places = (("character_inventory", "guid,bag,slot,item", "9999,0,0,{}"),
              ("mail_items", "mail_id,item_guid,receiver", "9999,{},9999"),
              ("auctionhouse", "id,itemguid", "9999,{}"),
              ("guild_bank_item", "guildid,TabId,SlotId,item_guid", "9999,0,0,{}"),
              ("character_gifts", "guid,item_guid", "9999,{}"))
    for step, (table, columns, values) in enumerate(places, 1):
        most = int(server.sql("SELECT MAX(guid) FROM characters.item_instance;"))
        wanted = most + 1000 * step
        server.sql(f"SET SESSION sql_mode=''; INSERT INTO characters.{table} "
                   f"({columns}) VALUES ({values.format(wanted)});")
        done = server.bring(content, account=4, name="Number" + "abcde"[step - 1])
        check(done.returncode == 0, f"NUMBERS {table} {done.stderr}")
        guid = fields(done.stdout, "IMPORT_OK")[0]["guid"]
        first = server.sql("SELECT MIN(guid) FROM characters.item_instance WHERE "
                           f"owner_guid={guid};")
        check(int(first) == wanted + 1, f"NUMBER_USED_AGAIN {table} {first}")
        column = values.split(",").index("{}")
        server.sql(f"DELETE FROM characters.{table} WHERE "
                   f"{columns.split(',')[column]}={wanted};")
    passed(f"no_number_twice places={len(places)}")


def wrapper(server, name, body):
    path = server.root / name
    path.write_text("#!/usr/bin/env python3\n" + body.format(
        client=str(server.client), root=str(server.root)), encoding="utf-8")
    path.chmod(0o700)
    return path


MANGLE = """
import os, subprocess, sys
script = sys.stdin.buffer.read()
if b"START TRANSACTION" not in script or b"PREPARE put" not in script:
    sys.exit(subprocess.run(["{client}"] + sys.argv[1:], input=script).returncode)
open("{root}/script-seen", "a").write("x")
lines = script.split(b"\\n")
"""


def check_failures(server):
    content = made_up.dump(made_up.character())
    before = server.everything()
    seen = server.root / "script-seen"
    # An error of the engine at many places, from the first row to the commit.
    client = wrapper(server, "client-error", MANGLE + """
at = int(open("{root}/where").read() or 0) * len(lines) // 1000
while lines[at][:6] in (b"SELECT", b"PREPAR") and at + 1 < len(lines): at += 1
lines.insert(at, b"SIGNAL SQLSTATE 'HY000' SET MYSQL_ERRNO=1114;")
sys.exit(subprocess.run(["{client}"] + sys.argv[1:], input=b"\\n".join(lines)).returncode)
""")
    places = (120, 180, 250, 330, 420, 510, 600, 700, 800, 900, 960, 990)
    for place in places:
        (server.root / "where").write_text(str(place))
        text = refused(server.bring(content, name="Broken", client=client),
                       "CHARACTER_IMPORT_FAILED")
        check("sql_error=1114" in text, f"ERROR_NUMBER {text}")
    check(len(seen.read_text()) == len(places), "SCRIPT_NOT_REACHED")
    check(server.everything() == before, "FAILED_IMPORT_LEFT_SOMETHING")
    passed(f"error_of_the_engine places={len(places)}")

    # A row that is stored in another way than it was meant.
    client = wrapper(server, "client-other", MANGLE + """
at = next(i for i, line in enumerate(lines) if line.startswith(b"EXECUTE look"))
lines.insert(at, b"UPDATE characters.characters SET money=money+1 ORDER BY guid DESC LIMIT 1;")
sys.exit(subprocess.run(["{client}"] + sys.argv[1:], input=b"\\n".join(lines)).returncode)
""")
    refused(server.bring(content, name="Broken", client=client),
            "CHARACTER_IMPORT_FAILED")
    # The end of the script is lost, so there is no commit.
    client = wrapper(server, "client-cut", MANGLE + """
sys.exit(subprocess.run(["{client}"] + sys.argv[1:],
                        input=b"\\n".join(lines[:len(lines) - 4])).returncode)
""")
    refused(server.bring(content, name="Broken", client=client),
            "CHARACTER_IMPORT_FAILED")
    # The client dies in the middle.
    client = wrapper(server, "client-killed", MANGLE + """
half = subprocess.Popen(["{client}"] + sys.argv[1:], stdin=subprocess.PIPE)
half.stdin.write(b"\\n".join(lines[:len(lines) * 2 // 3]) + b"\\n"); half.stdin.flush()
import time; time.sleep(1.5); half.kill(); half.wait(); os.kill(os.getpid(), 9)
""")
    refused(server.bring(content, name="Broken", client=client),
            "CHARACTER_IMPORT_FAILED")
    check(server.everything() == before, "FAILED_IMPORT_LEFT_SOMETHING")
    passed("other_value_lost_end_and_killed_client")

    # The engine dies in the middle, then the helper itself, then everything.
    client = wrapper(server, "client-engine", MANGLE + """
half = subprocess.Popen(["{client}"] + sys.argv[1:], stdin=subprocess.PIPE)
half.stdin.write(b"\\n".join(lines[:len(lines) * 2 // 3]) + b"\\n"); half.stdin.flush()
import time; time.sleep(1.5)
for entry in os.listdir("/proc"):
    if entry.isdigit():
        try: line = open("/proc/" + entry + "/cmdline", "rb").read()
        except OSError: continue
        if b"--defaults-file={root}/config/mariadb.cnf" in line: os.kill(int(entry), 9)
half.stdin.close(); sys.exit(half.wait())
""")
    refused(server.bring(content, name="Broken", client=client),
            "CHARACTER_IMPORT_UNCERTAIN")
    check(server.everything() == before, "DEAD_ENGINE_LEFT_SOMETHING")
    client = wrapper(server, "client-wait", MANGLE + """
half = subprocess.Popen(["{client}"] + sys.argv[1:], stdin=subprocess.PIPE)
half.stdin.write(b"\\n".join(lines[:len(lines) // 2]) + b"\\n"); half.stdin.flush()
open("{root}/in-the-middle", "w").close()
import time; time.sleep(60)
""")
    path = server.file(content)
    proc = subprocess.Popen(server.command(
        "character-import", source=path, account=1, name_hex=hexed("Broken"),
        sha256=hashlib.sha256(content).hexdigest(), plan=server.plan(content),
        client=client),
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    deadline = time.time() + 60
    while not (server.root / "in-the-middle").exists():
        check(time.time() < deadline and proc.poll() is None, "MIDDLE_NOT_REACHED")
        time.sleep(0.05)
    time.sleep(1)
    proc.send_signal(signal.SIGKILL)
    proc.wait()
    deadline = time.time() + 30
    while True:
        found = subprocess.run(["pgrep", "-f", "--", f"--defaults-file={server.root}/"],
                               stdout=subprocess.DEVNULL).returncode
        check(found in (0, 1), "PGREP")
        if found == 1:
            break
        check(time.time() < deadline, "ENGINE_LEFT_BEHIND")
        time.sleep(0.2)
    for left in (server.root / "run").glob(".client-*"):
        left.unlink()                           # as the start of the app does
    check(server.everything() == before, "KILLED_HELPER_LEFT_SOMETHING")
    passed("killed_engine_and_killed_helper")

    # The answer is lost after the commit: what is stored decides.
    client = wrapper(server, "client-lost", MANGLE + """
subprocess.run(["{client}"] + sys.argv[1:], input=script, stdout=subprocess.DEVNULL)
sys.exit(1)
""")
    done = server.bring(content, account=2, name="Lostword", client=client)
    check(done.returncode == 0, f"LOST_ANSWER {done.stderr}")
    refused(server.bring(content, account=2, name="Lostword"), "CHARACTER_NAME_TAKEN")
    passed("lost_answer_after_the_commit")

    # Something else is there in the end than what was checked before the commit.
    client = wrapper(server, "client-late", MANGLE + """
at = lines.index(b"COMMIT;")
lines.insert(at, b"UPDATE characters.characters SET money=money+1 ORDER BY guid DESC LIMIT 1;")
sys.exit(subprocess.run(["{client}"] + sys.argv[1:], input=b"\\n".join(lines)).returncode)
""")
    text = refused(server.bring(content, account=4, name="Altered", client=client),
                   "CHARACTER_IMPORT_UNCERTAIN")
    check("detail=different" in text, f"ALTERED {text}")
    passed("other_result_after_the_commit")


def check_left_out(server):
    """What this server cannot hold is counted, never dropped in silence."""
    source = made_up.character(guid=900, item=70000, pet=8000)
    entry = [name for name, _ in made_up.LAYOUTS["item_instance"]].index("itemEntry")
    source["item_instance"][1][entry] = "70"        # a bag, only half known here
    source["character_spell"].append(made_up.row("character_spell", guid=900, spell=99))
    source["character_queststatus_rewarded"].append(
        made_up.row("character_queststatus_rewarded", guid=900, quest=5))
    source["character_achievement"].append(
        made_up.row("character_achievement", guid=900, achievement=8))
    source["character_account_data"].append(
        made_up.row("character_account_data", guid=900, type=4, data="x"))
    source["mail"] = [made_up.row("mail", id=5, receiver=900, sender=4)]
    source["mail_items"] = [made_up.row("mail_items", mail_id=5, item_guid=70020,
                                        receiver=900)]
    # All that is stored is unknown here; so there is no opened storage either.
    source["character_void_storage"] = [made_up.row(
        "character_void_storage", itemId=99, playerGuid=900, itemEntry=71, slot=9)]
    names = [name for name, _ in made_up.LAYOUTS["item_instance"]]
    for place, values in ((4, {"count": 3, "text": "A note",
                               "enchantments": "0 0 0 5 9 9 " + "0 " * 33}),
                          (5, {"transmogrifyId": 25, "reforgeID": 113,
                               "upgradeID": 491})):
        for name, value in values.items():
            source["item_instance"][place][names.index(name)] = str(value)
    source = changed(source, "character_equipmentsets", item1=70004)
    for number in (70020, 70021):               # in the mail, and nowhere
        source["item_instance"].append(made_up.row(
            "item_instance", guid=number, itemEntry=25, owner_guid=900))
    source = changed(source, "characters", instance_id=44, map=631, health=0,
                     playerFlags=0x10, transguid=6, trans_x=4)
    # Dead, but in no dungeon: alive again, at its inn as well.
    done = server.bring(made_up.dump(changed(made_up.character(), "characters",
                                             health=0)), account=4, name="Fallen")
    check(done.returncode == 0 and
          {"REVIVED", "PLACED_AT_HOME"} <= notes(done.stdout).keys(),
          f"DEAD {done.stderr} {done.stdout}")
    guid = fields(done.stdout, "IMPORT_OK")[0]["guid"]
    out = server.sql("SELECT map,position_x,health FROM characters.characters "
                     f"WHERE guid={guid};")
    check(out == "1\t10.5\t1\n", f"DEAD_PLACE {out!r}")
    done = server.bring(made_up.dump(source), account=2, name="Leftout")
    check(done.returncode == 0, f"LEFT_OUT {done.stderr}")
    told = notes(done.stdout)
    check(told == {"ACHIEVEMENTS_OF_ACCOUNT": 2, "ACHIEVEMENTS_UNKNOWN": 1,
                   "ADMIN_STATE_LEFT_OUT": 1, "DECLINED_NAME_LEFT_OUT": 1,
                   "EFFECTS_LEFT_OUT": 2, "ITEMS_IN_UNKNOWN_BAG": 2, "ITEMS_UNKNOWN": 2,
                   "ITEMS_WITHOUT_PLACE": 1, "MAIL_LEFT_OUT": 1,
                   "PARTS_NOT_IN_FILE": 1, "PLACED_AT_HOME": 1, "QUESTS_UNKNOWN": 1,
                   "REVIVED": 1, "SETTINGS_LEFT_OUT": 1, "SPELLS_UNKNOWN": 1},
          f"NOTES {told}")
    # Each item by its number, before anybody agrees and just the same after it.
    lost = omitted(done.stdout)
    check(lost == omitted(server.inspect(made_up.dump(source)).stdout), "OMITTED_SAME")
    check(lost == {
        ("unknown", "70"): {"stacks": 1, "count": 1, "worn": 1, "holds": 2,
                            "enchanted": 1},
        ("unknown", "71"): {"stacks": 1, "count": 1, "stored": 1},
        ("in_unknown_bag", "38"): {"stacks": 1, "count": 3, "written": 1, "sets": 1,
                                   "name": made_up.item_name(38)},
        ("in_unknown_bag", "45978"): {
            "stacks": 1, "count": 1, "enchanted": 1, "transmogrified": 1,
            "reforged": 1, "upgraded": 1, "wrapped": 1,
            "name": made_up.item_name(45978)},
        ("mail", "25"): {"stacks": 1, "count": 1, "name": made_up.item_name(25)},
        ("without_place", "25"): {"stacks": 1, "count": 1,
                                  "name": made_up.item_name(25)}}, f"OMITTED {lost}")
    guid = fields(done.stdout, "IMPORT_OK")[0]["guid"]
    out = server.sql(f"SELECT map,zone,position_x,position_y,position_z,health,"
                     f"playerFlags,instance_id,transguid,trans_x FROM "
                     f"characters.characters WHERE guid={guid}; SELECT COUNT(*) FROM "
                     f"characters.item_instance WHERE owner_guid={guid};")
    check(out == "1\t14\t10.5\t-20.25\t30.125\t1\t0\t0\t0\t0\n5\n", f"HOME {out!r}")
    passed("left_out_is_counted")


def check_languages(server):
    """The item tables come from where the server reads them, or not at all."""
    content = made_up.dump(made_up.character())
    tables = server.root / "game-data/dbc"
    keep = server.root / "keep-dbc"
    shutil.copytree(tables, keep)
    conf = server.root / "config/worldserver.conf"
    manifest = server.root / "config/game-data-manifest.json"
    sound = conf.read_text(encoding="utf-8")
    fewer = tuple(number for number in made_up.KNOWN_ITEMS if number != 38)

    def case(code, folders, language=None, checked=None, lost=0, break_it=None):
        shutil.rmtree(tables)
        shutil.copytree(keep, tables)
        shutil.rmtree(tables / "enGB")
        for folder, numbers in folders.items():
            made_up.item_tables(tables / folder, numbers)
        conf.write_text(sound if language is None else re.sub(
            r"(?m)^\s*DBC\.Locale\s*=.*$", "", sound) +
            f"\nDBC.Locale = {language}\n", encoding="utf-8")
        manifest.unlink(missing_ok=True)
        if checked:
            manifest.write_text('{"schema":1,"build":18414,"locale":"%s","files":[]}' %
                                checked, encoding="utf-8")
        if break_it:
            break_it()
        done = server.inspect(content)
        if code:
            refused(done, code)
            check("COMPANION" not in done.stdout, "TOLD_WITHOUT_TABLES")
        else:
            check(done.returncode == 0 and
                  notes(done.stdout).get("ITEMS_UNKNOWN", 0) == lost,
                  f"LANGUAGE {folders} {language} {done.stdout} {done.stderr}")

    every = made_up.KNOWN_ITEMS
    case(None, {"enGB": every})                                     # as extracted
    case(None, {"enUS": every, "enGB": fewer})
    case(None, {"enUS": fewer, "enGB": every, ".": every}, lost=1)  # not mixed
    case(None, {".": every})                                        # old extractor
    case(None, {"deDE": every, "enGB": fewer, ".": fewer}, language=3)
    case(None, {"ruRU": every}, language=8, checked="ruRU")
    case(None, {".": every, "enGB": fewer}, language=3)
    case(None, {"enGB": every}, language=99)                        # as the server
    case(None, {"frFR": every}, checked="frFR")
    case("CHARACTER_GAME_DATA_MISSING", {"enGB": every}, language=3)
    case("CHARACTER_GAME_DATA_MISSING", {"frFR": every})
    case("CHARACTER_GAME_DATA_MISSING", {})
    case("CHARACTER_GAME_DATA_MISSING", {"frFR": every}, checked="../f")
    for name in ("Item.db2", "Item-sparse.db2"):
        path = tables / "enGB" / name
        case("CHARACTER_GAME_DATA_MISSING", {"enGB": every, ".": every},
             break_it=path.unlink)                                  # half a language
        case("CHARACTER_GAME_TABLE_INVALID", {"enGB": every, ".": every},
             break_it=lambda: path.write_bytes(path.read_bytes()[:-1]))
        case("CHARACTER_GAME_TABLE_INVALID", {"enGB": every, ".": every},
             break_it=lambda: path.write_bytes(b""))
        case("CHARACTER_GAME_TABLE_INVALID", {"enGB": every},
             break_it=lambda: path.write_bytes(b"WDB5" + path.read_bytes()[4:]))
        case(None, {"enGB": every},                 # the server does not mind it
             break_it=lambda: path.write_bytes(path.read_bytes() + b"more"))

    def link_folder():
        (tables / "enGB").rename(tables / "aside")
        (tables / "enGB").symlink_to("aside")

    def link_file():
        (tables / "enGB/Item.db2").rename(tables / "enGB/aside")
        (tables / "enGB/Item.db2").symlink_to("aside")

    case("CHARACTER_GAME_TABLE_INVALID", {"enGB": every}, break_it=link_folder)
    case("CHARACTER_GAME_TABLE_INVALID", {"enGB": every}, break_it=link_file)
    for name in ("Map.dbc", "Spell.dbc", "Achievement.dbc"):
        case("CHARACTER_GAME_DATA_MISSING", {"enGB": every},
             break_it=(tables / name).unlink)
    conf.write_text(sound, encoding="utf-8")
    manifest.unlink(missing_ok=True)

    # Seen with one set of tables, agreed to, and then with another.
    shutil.rmtree(tables)
    shutil.copytree(keep, tables)
    seen = fields(server.inspect(content).stdout, "SOURCE")[0]["plan"]
    made_up.item_tables(tables / "enGB", fewer)
    before = server.everything()
    refused(server.bring(content, account=2, name="Changed", plan=seen),
            "CHARACTER_PLAN_CHANGED")
    check(server.everything() == before, "CHANGED_PLAN_LEFT_SOMETHING")
    shutil.rmtree(tables)
    keep.rename(tables)
    passed("item_tables_of_the_right_language")


def check_native(server):
    before = server.everything()
    output = server.root / "tmp/out.pdump"
    done = server.run("character-export", guid=21, account=1, output=output)
    check(done.returncode == 0, f"EXPORT {done.stderr}")
    check(server.everything() == before, "EXPORT_CHANGED_SOMETHING")
    content = output.read_bytes()
    result = fields(done.stdout, "EXPORT_OK")[0]
    check(result["sha256"] == hashlib.sha256(content).hexdigest() and
          int(result["bytes"]) == len(content) and
          output.stat().st_mode & 0o777 == 0o600, "EXPORT_RESULT")
    told = notes(done.stdout)
    check(told == {"ACHIEVEMENTS_OF_ACCOUNT": 1, "ADMIN_STATE_LEFT_OUT": 1,
                   "BATTLE_PETS_OF_ACCOUNT": 3, "MAIL_LEFT_OUT": 1, "MAKERS_LEFT_OUT": 2,
                   "SPELLS_OF_ACCOUNT": 2}, f"EXPORT_NOTES {told}")
    text = content.decode()
    # The ".pdump" command skips every line with a note and knows the others.
    plain = [line for line in text.splitlines()
             if line and not line.startswith("IMPORTANT NOTE:")]
    known = re.findall(r'\{ "(\w+)",\s+DTT_', (
        REPO / "src/server/game/Tools/PlayerDump.cpp").read_text())
    check(len(known) == 33 and all(
        re.match(r"INSERT INTO `(\w+)` VALUES \('.*'\);$", line, re.S) and
        line.split("`")[1] in known for line in plain), "NOT_FOR_PDUMP")
    first = next(line for line in plain if "`characters`" in line)
    check("'0', 'Resident'" in first and "FIRST" not in text and
          server.secret["DB_PASSWORD"] not in text, "PRIVATE_IN_EXPORT")
    for damaged in (content[:-30], content.replace(b"Resident", b"President"),
                    content + b"x\n", content[:content.rindex(b"IMPORTANT NOTE:")],
                    content.replace(b"CHARACTER 1", b"CHARACTER 2")):
        done = server.inspect(damaged)
        check(done.returncode == 1 and re.search(
            r"code=CHARACTER_(FILE_CHANGED|FILE_INCOMPLETE|VERSION_UNSUPPORTED)",
            done.stderr) is not None, f"DAMAGED {done.stderr}")
    passed("export_is_complete_and_protected")

    done = server.bring(content, account=2, name="Residentb")
    check(done.returncode == 0, f"REIMPORT {done.stderr}")
    guid = int(fields(done.stdout, "IMPORT_OK")[0]["guid"])
    check("PARTS_NOT_IN_FILE" not in notes(done.stdout), "NATIVE_HAS_ALL")
    after = server.everything()
    for table, rows in before.items():
        if table != "auth.realmcharacters":
            check(set(rows) <= set(after[table]), f"CHANGED_BY_REIMPORT {table}")
    out = server.sql(
        "SELECT (SELECT COUNT(*) FROM characters.character_spell WHERE guid=%d AND "
        "spell IN (465,21562)),(SELECT amount FROM characters.character_aura_effect "
        "WHERE guid=%d),(SELECT caster_guid=%d FROM characters.character_aura WHERE "
        "guid=%d),(SELECT amount FROM characters.character_queststatus_objective "
        "WHERE guid=%d),(SELECT COUNT(*) FROM characters.character_pet_current c JOIN "
        "characters.character_pet p ON p.id=c.pet_id AND p.owner=c.owner AND p.slot=1 "
        "WHERE c.owner=%d),(SELECT COUNT(*) FROM characters.account_spell);" % (
            guid, guid, made_up.PLAYER | guid, guid, guid, guid))
    check(out == "2\t-7\t1\t5\t1\t2\n", f"EXTRA_PARTS {out!r}")
    # Back out again: the same character but for its numbers and its name.
    second = server.root / "tmp/again.pdump"
    done = server.run("character-export", guid=guid, account=2, output=second)
    check(done.returncode == 0, f"EXPORT_AGAIN {done.stderr}")

    def shape(data):
        rows = []
        for line in data.decode().splitlines():
            if "INSERT INTO" in line:
                table = line.split("`")[1]
                values = re.findall(r"'((?:[^'\\]|\\.)*)'", line)
                names = [name for name, _ in made_up.LAYOUTS[table]]
                rows.append((table, tuple(
                    "" if name in ("guid", "owner", "owner_guid", "playerGuid", "bag",
                                   "item", "item_guid", "id", "setguid", "itemId",
                                   "item0", "pet_id", "creatorGuid", "caster_guid",
                                   "slot", "name") and not (
                        name in ("id", "slot", "name") and table not in (
                            "characters", "character_pet",
                            "character_pet_declinedname")) else value
                    for name, value in zip(names, values))))
        return sorted(rows)

    first_shape, second_shape = shape(content), shape(second.read_bytes())
    lost = [one for one in first_shape if one not in second_shape]
    # A new name has no declined forms, achievements of the account stay there.
    check(sorted({table for table, _ in lost}) ==
          ["character_achievement", "character_declinedname"] and len(lost) == 3 and
          all(one in first_shape for one in second_shape),
          f"ROUND_TRIP {[table for table, _ in lost]}")
    out = server.sql(
        "SELECT d.owner=%d, d.id<>8000, d.genitive FROM "
        "characters.character_pet_declinedname d JOIN characters.character_pet p "
        "ON p.id=d.id AND p.owner=d.owner WHERE p.owner=%d;" % (guid, guid))
    check(out == "1\t1\tPets\n", f"PET_NAME {out!r}")
    passed("round_trip_keeps_everything_else")

    refused(server.run("character-export", guid=21, account=2, output=output),
            "CHARACTER_MISSING")
    server.sql("DELETE FROM characters.item_instance WHERE guid=400;"
               "UPDATE characters.character_pet_current SET pet_id=7 WHERE owner=21;")
    done = server.run("character-export", guid=21, account=1, output=output)
    check(done.returncode == 0 and notes(done.stdout)["ROWS_WITHOUT_ITEM"] == 2,
          f"LOST_ROWS {done.stdout} {done.stderr}")
    done = server.run("character-list")
    check(done.returncode == 0, f"LIST {done.stderr}")
    listed = {one["guid"]: one for one in fields(done.stdout, "ENTRY")}
    check(listed["21"]["name_hex"] == hexed("Resident") and
          {one["account"] for one in listed.values()} == {"1", "2", "3", "4"} and
          hexed("RNDBOT7") not in done.stdout, "LIST")
    passed("wrong_account_lost_rows_and_list")


def check_private(server):
    """Nothing of a character is left in logs or temporary folders."""
    for path in (server.root / "tmp").glob("*"):
        path.unlink()
    words = [b"Oldname", b"Newname", b"Lostword", b"Leftout", b"123456789",
             hexed("Newname").encode(), "Zähler".encode()]
    for folder in ("log", "run", "tmp", "config"):
        for path in (server.root / folder).rglob("*"):
            if path.is_file():
                data = path.read_bytes()
                check(not any(word in data for word in words),
                      f"PRIVATE_LEFT_IN {path.name}")
    passed("nothing_private_left")


def check_damage(root):
    compiler = shutil.which("g++") or shutil.which("c++")
    program = root / "fuzz"
    built = db_init.run_capture([
        compiler, "-std=c++17", "-O1", "-g", "-Wall", "-Wextra", "-Werror",
        "-fsanitize=address,undefined", "-fno-sanitize-recover=all",
        str(REPO / "tests/character_file/fuzz.cpp"), "-o", str(program)], timeout=180)
    check(built.returncode == 0, f"FUZZ_BUILD {built.stderr[-500:]}")
    sample = root / "sample.pdump"
    sample.write_bytes(made_up.dump(made_up.character()))
    made_up.item_tables(root)
    done = subprocess.run([str(program), str(sample), "30000",
                           str(root / "Item-sparse.db2")], capture_output=True,
                          text=True, timeout=300,
                          env={**os.environ, "ASAN_OPTIONS": "detect_leaks=0"})
    check(done.returncode == 0 and done.stdout.startswith("FUZZ_PASS"),
          f"FUZZ {done.stdout[-300:]} {done.stderr[-600:]}")
    passed("damaged_files_with_memory_checks rounds=30000")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--linux-build", type=Path, default=db_init.DEFAULT_LINUX_BUILD)
    parser.add_argument("--engine", type=Path, default=db_init.DEFAULT_ENGINE)
    parser.add_argument("--client", type=Path, default=db_init.DEFAULT_CLIENT)
    args = parser.parse_args()
    root = Path(tempfile.mkdtemp(prefix="chr."))
    try:
        helper = root / "companion_db"
        db_init.compile_host(helper)
        check_damage(root)
        server = Server(root / "s", helper, args.engine, args.client,
                        args.linux_build)
        done = server.bring(made_up.dump(made_up.character()))
        refused(done, "CHARACTER_SCHEMA_UNSUPPORTED")       # never started yet
        prepare(server)
        check_refused_files(server)
        check_import(server)
        check_refused_imports(server)
        check_numbers(server)
        check_failures(server)
        check_left_out(server)
        check_languages(server)
        check_native(server)
        check_private(server)
        print(f"COMPANION_CHARACTER_CHECK_PASS cases={len(CASES)} host_only=yes "
              "engine=linux_mariadb_11.8.10 characters=made_up")
        return 0
    except CheckFailure as error:
        print(f"COMPANION_CHARACTER_CHECK_FAIL {error}", file=sys.stderr)
        return 1
    finally:
        shutil.rmtree(root, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
