"""Made-up characters in the format of the server's ".pdump" command.

Nothing here comes from a real character: every name, number and text is
invented. The columns are read from sql/base/characters.sql, so a changed table
shows up as a failing test.
"""
import re
import struct
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent.parent
NOTES = ("IMPORTANT NOTE: THIS DUMPFILE IS MADE FOR USE WITH THE 'PDUMP' COMMAND "
         "ONLY - EITHER THROUGH INGAME CHAT OR ON CONSOLE!\r\n"
         "IMPORTANT NOTE: DO NOT apply it directly - it will irreversibly DAMAGE "
         "and CORRUPT your database! You have been warned!\r\n\r\n")
PLAYER = 0x070 << 52
ITEM = 0x400 << 52
KNOWN_ITEMS = (25, 38, 4496, 6948, 45978, 90001)
WORLD_ITEMS = (90002,)
KNOWN_SPELLS = (133, 465, 668, 1459, 2580, 6673, 21562, 33388, 75973)
KNOWN_QUESTS = (28714, 28715, 31450, 32863)
ACHIEVEMENTS = {6: 0, 7: 0, 978: 0, 2143: 0x20000, 5362: 0x4000}
MAPS = (0, 1, 571, 860, 870)


def layouts():
    text = (REPO / "sql/base/characters.sql").read_text(encoding="utf-8")
    out = {}
    for name, body in re.findall(
            r"CREATE TABLE (?:IF NOT EXISTS )?`(\w+)` \((.*?)\n\)[^;]*;", text, re.S):
        columns = []
        for column, rest in re.findall(r"^\s*`(\w+)` (.*)$", body, re.M):
            default = re.search(r"DEFAULT '([^']*)'", rest)
            columns.append((column, default[1] if default else
                            "0" if re.match(r"\w*int|float", rest) and
                            "NOT NULL" in rest else ""))
        out[name] = columns
    return out


LAYOUTS = layouts()


def row(table, **values):
    names = [name for name, _ in LAYOUTS[table]]
    assert set(values) <= set(names), (table, set(values) - set(names))
    return [str(values.get(name, default)) for name, default in LAYOUTS[table]]


def numbers(count, value=0):
    return f"{value} " * count


def quoted(value):
    data = value if isinstance(value, bytes) else value.encode()
    out = bytearray(b"'")
    for byte in data:
        out += {0: b"\\0", 10: b"\\n", 13: b"\\r", 26: b"\\Z", 34: b'\\"',
                39: b"\\'", 92: b"\\\\"}.get(byte, bytes((byte,)))
    return bytes(out + b"'")


def line(table, values):
    return (b"INSERT INTO `" + table.encode() + b"` VALUES (" +
            b", ".join(quoted(value) for value in values) + b");")


def dump(tables, notes=NOTES, end=b"\r\n"):
    out = notes.encode()
    for table, rows in tables.items():
        for values in rows:
            out += line(table, values) + end
    return out + end                    # as the server ends its files


def character(guid=77, name="Oldname", account=5, item=1000, pet=300):
    """A character with a bit of everything, as another server writes it."""
    first = row("characters", guid=guid, account=account, name=name, race=1,
                **{"class": 8}, gender=1, level=85, xp=12, money=123456789,
                playerBytes=50463234, playerBytes2=33554432,
                playerFlags=0x400 | 0x8 | 0x8000, position_x="-8949.95",
                position_y="-132.493", position_z="83.5312", map=0, zone=12,
                orientation="1.25", taximask=numbers(162, 4), cinematic=1,
                totaltime=90000, leveltime=500, logout_time=1700000000,
                talentTree="64 0 ", extra_flags=5, at_login=4, health=900,
                power1=700, speccount=2, activespec=1, latency=33,
                exploredZones=numbers(200, 4294967295),
                equipmentCache=numbers(46), knownTitles=numbers(8, 2),
                actionBars=15, grantableLevels=3, stable_slots=1)
    names = [column for column, _ in LAYOUTS["characters"]]
    # The ".pdump" command writes nothing for NULL.
    for column in ("last_login", "taxi_path_point"):
        first[names.index(column)] = ""
    carried = [  # number, entry, bag, slot, maker
        (item, 25, 0, 15, 0), (item + 1, 4496, 0, 19, 0),
        (item + 2, 4496, 0, 20, 0), (item + 3, 6948, 0, 23, 0),
        (item + 4, 38, item + 1, 0, guid), (item + 5, 45978, item + 1, 1, 4242),
        (item + 6, 90001, item + 2, 7, 0), (item + 7, 90002, 0, 39, 0)]
    tables = {
        "characters": [first],
        "character_account_data": [
            row("character_account_data", guid=guid, type=1, time=5,
                data="bind 'A' \"B\"\r\nline \\ two\x1a"),
            row("character_account_data", guid=guid, type=5, time=6, data="")],
        "character_achievement": [
            row("character_achievement", guid=guid, achievement=number, date=9)
            for number in (6, 7, 978, 2143, 5362)],
        "character_achievement_progress": [
            row("character_achievement_progress", guid=guid, criteria=number,
                counter=2 ** 40 + number, date=8) for number in range(1, 40)],
        "character_action": [
            row("character_action", guid=guid, spec=spec, button=button,
                action=133, type=0) for spec in (0, 1) for button in range(6)],
        "character_aura": [
            row("character_aura", guid=guid, slot=0, caster_guid=PLAYER | guid,
                item_guid=0, spell=1459, effect_mask=3, maxduration=3600000,
                remaintime=1000)],
        "character_currency": [
            row("character_currency", guid=guid, currency=395, total_count=40000)],
        "character_cuf_profiles": [
            row("character_cuf_profiles", guid=guid, id=0, name="Zähler")],
        "character_declinedname": [
            row("character_declinedname", guid=guid, genitive="Oldnames")],
        "character_equipmentsets": [
            row("character_equipmentsets", guid=guid, setguid=9, setindex=0,
                name="Travel \"set\"", iconname="INV_Misc", item0=item,
                item1=item + 900)],
        "character_gifts": [
            row("character_gifts", guid=guid, item_guid=item + 5, entry=25)],
        "character_glyphs": [
            row("character_glyphs", guid=guid, spec=0, glyph1=312),
            row("character_glyphs", guid=guid, spec=1)],
        "character_homebind": [
            row("character_homebind", guid=guid, mapId=1, zoneId=14, posX="10.5",
                posY="-20.25", posZ="30.125")],
        "character_inventory": [
            row("character_inventory", guid=guid, bag=bag, slot=slot, item=number)
            for number, _, bag, slot, _ in carried],
        "character_pet": [
            row("character_pet", id=pet + number, entry=510, owner=guid,
                modelid=525, PetType=1, level=85, name=f"Pet{number}", slot=number,
                abdata=numbers(20, 1)) for number in range(3)],
        "character_pet_declinedname": [
            row("character_pet_declinedname", id=pet, owner=guid, genitive="Pets")],
        "character_queststatus": [
            row("character_queststatus", guid=guid, quest=28714, status=3)],
        "character_queststatus_rewarded": [
            row("character_queststatus_rewarded", guid=guid, quest=number)
            for number in (28715, 31450)],
        "character_reputation": [
            row("character_reputation", guid=guid, faction=72, standing="4500.5",
                flags=17)],
        "character_research_projects": [
            row("character_research_projects", guid=guid, projectId=4)],
        "character_skills": [
            row("character_skills", guid=guid, skill=98, value=300, max=300)],
        "character_spell": [
            row("character_spell", guid=guid, spell=spell)
            for spell in (133, 668, 1459, 2580, 33388, 75973)],
        "character_spell_cooldown": [
            row("character_spell_cooldown", guid=guid, spell=133, item=25,
                time=1700000500)],
        "character_talent": [
            row("character_talent", guid=guid, spell=6673, spec=1)],
        "character_void_storage": [
            row("character_void_storage", itemId=60 + slot, playerGuid=guid,
                itemEntry=25, slot=slot, creatorGuid=maker)
            for slot, maker in ((0, guid), (3, 4242))],
        "item_instance": [
            row("item_instance", guid=number, itemEntry=entry, owner_guid=guid,
                creatorGuid=maker, count=1, charges="0 0 0 0 -1 ",
                enchantments=numbers(39, 7), durability=20, text="", pet_species=0)
            for number, entry, _, _, maker in carried],
        "pet_aura": [
            row("pet_aura", guid=pet, slot=0, caster_guid=0, spell=1459)],
        "pet_spell": [
            row("pet_spell", guid=pet + number, spell=133, active=1)
            for number in range(3)],
        "pet_spell_cooldown": [
            row("pet_spell_cooldown", guid=pet + 1, spell=133, time=5)],
    }
    return tables


def client_table(rows, columns, second=False):
    """rows: number -> {column: value or text}. With an index table for WDB2."""
    texts = b"\0"
    for number, values in rows.items():
        for column, value in list(values.items()):
            if isinstance(value, str):
                rows[number] = {**rows[number], column: len(texts)}
                texts += value.encode() + b"\0"
    body = b"".join(struct.pack(f"<{columns}I", *(
        number if column == 0 else values.get(column, 0)
        for column in range(columns))) for number, values in sorted(rows.items()))
    head = struct.pack("<4s4I", b"WDB2" if second else b"WDBC", len(rows), columns,
                       columns * 4, len(texts))
    if second:
        least, most = min(rows), max(rows)
        head += struct.pack("<7I", 0, 18414, 0, least, most, 0, 0)
        head += bytes((most - least + 1) * 6)
    return head + body + texts


def item_name(number):
    return f"Thing {number} \u00e4"


def item_tables(directory, numbers=None):
    """The two item tables; Item.db2 knows one more, as in the real client."""
    numbers = KNOWN_ITEMS if numbers is None else numbers
    directory.mkdir(parents=True, exist_ok=True)
    (directory / "Item.db2").write_bytes(client_table(
        {number: {} for number in (*numbers, 70)}, 8, True))
    (directory / "Item-sparse.db2").write_bytes(client_table(
        {number: {100: item_name(number)} for number in numbers}, 134, True))


def game_tables(directory):
    """As the extractor leaves them: the item tables in the language's folder."""
    directory.mkdir(parents=True, exist_ok=True)
    plain = {number: {} for number in MAPS}
    (directory / "Map.dbc").write_bytes(client_table(plain, 19))
    (directory / "Spell.dbc").write_bytes(
        client_table({number: {} for number in KNOWN_SPELLS}, 24))
    (directory / "Achievement.dbc").write_bytes(
        client_table({number: {9: flags} for number, flags in
                      ACHIEVEMENTS.items()}, 15))
    item_tables(directory / "enGB")


WORLD_SQL = """
CREATE TABLE world.playercreateinfo (race TINYINT UNSIGNED, class TINYINT UNSIGNED,
 map SMALLINT UNSIGNED, zone INT UNSIGNED, position_x FLOAT, position_y FLOAT,
 position_z FLOAT, orientation FLOAT);
INSERT INTO world.playercreateinfo VALUES (1,8,0,12,-8914.57,-133.909,80.5378,5.1),
 (1,6,0,4298,1,2,3,4),(2,8,1,14,5,6,7,1),(2,6,0,4298,1,2,3,4);
CREATE TABLE world.quest_template (Id INT UNSIGNED PRIMARY KEY);
INSERT INTO world.quest_template VALUES %s;
CREATE TABLE world.item_template (entry INT UNSIGNED PRIMARY KEY);
INSERT INTO world.item_template VALUES %s;
""" % (",".join(f"({number})" for number in KNOWN_QUESTS),
       ",".join(f"({number})" for number in WORLD_ITEMS))
