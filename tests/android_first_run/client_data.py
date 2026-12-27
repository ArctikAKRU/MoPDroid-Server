"""A made-up game folder that the extractors and the world server accept.

The formats come from the source of the server and its extractors. The tables
hold zeros and just the IDs the server insists on, the terrain is low hills
with a crate. Nothing here is taken from a game client.
"""
import math
import re
import struct
import subprocess
import tempfile
from pathlib import Path

LOCALE = "enGB"
# The update chain of 5.4.8 (18414), complete in both originals seen so far:
# one archive for all languages and one for the chosen language per build.
UPDATES = (16016, 16048, 16057, 16309, 16357, 16516, 16650, 16844, 16965,
           17116, 17266, 17325, 17345, 17538, 17645, 17688, 17898, 18273)
CHAIN_HEAD = UPDATES[-1]

RACES = {1: 7, 2: 1, 3: 7, 4: 7, 5: 1, 6: 1, 7: 7, 8: 1, 9: 1, 10: 1, 11: 7,
         22: 7, 24: 42, 25: 7, 26: 1}
EXPANSIONS = {530: 1, 571: 2, 609: 2, 646: 3, 648: 3, 654: 3, 860: 4, 870: 4,
              1173: 4}
# World::SetInitialWorldSettings wants the tiles of all starting areas.
START_AREAS = ((0, -6240.32, 331.033), (0, -8949.95, -132.493),
               (1, -618.518, -4251.67), (0, 1676.35, 1677.45),
               (1, 10311.3, 832.463), (1, -2917.58, -257.98),
               (530, 10349.6, -6357.29), (530, -3961.64, -13931.2),
               (648, -8423.81, 1361.3), (654, -1451.53, 1403.35),
               (609, 2356.21, -5662.21), (860, 1471.67, 3466.25))
# Terrain that is nothing but holes: the generator has no ground to walk on
# there and says so instead of writing a tile. One map comes before the point
# at which the generation gets interrupted, one after it.
HOLES = ((1, 20, 20), (860, 20, 20))
# A dungeon: no terrain at all, just one large object.
HALL = 389
HUMAN_START = (0, -8949.95, -132.493)
HUMAN_GROUND = 83.0


def records():
    """File name -> {ID: {field number: value}}."""
    sections = {}
    for race in RACES:
        for gender in (0, 1):
            for kind in range(5):
                sections[len(sections) + 1] = {1: race, 2: gender, 3: kind}
    only = {name: {number: {}} for name, number in (
        ("GemProperties.dbc", 2467), ("Spell.dbc", 163227),
        ("BattlePetAbility.db2", 1238), ("BattlePetSpecies.db2", 1386),
        ("BattlePetState.db2", 176), ("BroadcastText.db2", 77161),
        ("Item.db2", 112353), ("ItemExtendedCost.db2", 5280),
        ("QuestPackageItem.db2", 2256), ("SceneScript.db2", 11156))}
    return {
        **only,
        "AreaTable.dbc": {12: {1: 0}, 14: {1: 1}, 6863: {}},
        "Map.dbc": {number: {1: f"Made{number:04}", 5: f"Map {number}", 11: -1,
                             15: EXPANSIONS.get(number, 0)}
                    for number in range(1174)},
        "CinematicCamera.dbc": {1: {1: "Cameras\\Made.mdx"}},
        # A door with a solid part, a gate that is a building, a file the
        # client does not have, and a kind that never has a solid part.
        "GameObjectDisplayInfo.dbc": {
            101: {1: "World\\Made\\Crate.mdx"},
            102: {1: "World\\Made\\Hall.wmo"},
            103: {1: "World\\Made\\Gone.mdx"},
            104: {1: "World\\Made\\Light.mdl"}},
        "ChrRaces.dbc": {race: {2: 1, 4: 49, 5: 50, 7: team,
                                14: f"Race {race}"}
                         for race, team in RACES.items()},
        "ChrClasses.dbc": {number: {3: f"Class {number}"}
                           for number in range(1, 12)},
        # A new character knows the language of its side. The server drops what
        # is said in a language the speaker does not know, commands too.
        "SkillLine.dbc": {skill: {1: 10, 2: name}
                          for skill, name in ((98, "Common"), (109, "Orcish"))},
        "SkillRaceClassInfo.dbc": {
            number: {1: skill, 2: sum(1 << (race - 1) for race, side in
                                      RACES.items() if side == team),
                     3: 0x7ff, 5: 1}
            for number, skill, team in ((1, 98, 7), (2, 109, 1))},
        "CharSections.dbc": sections,
        "CharTitles.dbc": {number: {} for number in range(1, 400)},
        "Achievement.dbc": {number: {1: -1, 2: -1}
                            for number in range(1, 9000)},
        "Faction.dbc": {number: {1: -1} for number in range(1, 1500)},
        "FactionTemplate.dbc": {number: {1: 1} for number in range(1, 3500)},
        "CreatureModelData.dbc": {1: {2: "x.mdx", 4: 1.0}},
        "CreatureDisplayInfo.dbc": {number: {1: 1, 4: 1.0}
                                    for number in range(1, 60000)},
    }


def table(kind, layout, rows):
    size = sum(1 if field in "bX" else 4 for field in layout)
    index = next((number for number, field in enumerate(layout)
                  if field in "nd"), 0)
    strings = bytearray(b"\0")
    body = bytearray()
    for row, values in rows.items():
        for number, field in enumerate(layout):
            value = values.get(number, row if number == index else 0)
            if isinstance(value, str):
                offset = len(strings)
                strings += value.encode() + b"\0"
                value = offset
            if field in "bX":
                body += struct.pack("<B", value & 0xff)
            elif isinstance(value, float):
                body += struct.pack("<f", value)
            else:
                body += struct.pack("<I", value & 0xffffffff)
    head = struct.pack("<4s4I", kind, len(rows), len(layout), size,
                       len(strings))
    if kind == b"WDB2":
        head += struct.pack("<7I", 0, 18414, 0, 0, 0, 0, 0)
    return head + bytes(body) + bytes(strings)


def tables(repo):
    """File name -> content of every client table the server loads."""
    source = Path(repo) / "src/server/game/DataStores"
    layouts = {}
    for name in ("DBCfmt.h", "DB2fmt.h"):
        for match in re.finditer(
                r'(?:char const|const char) (\w+)\s*\[\]\s*=\s*'
                r'((?:"[^"]*"\s*)+);', (source / name).read_text()):
            layouts[match[1]] = "".join(re.findall(r'"([^"]*)"', match[2]))
    text = (source / "DBCStores.cpp").read_text()
    stores = dict(re.findall(r"DBCStorage\s*<\s*\w+\s*>\s*(\w+)\((\w+)\)",
                             text))
    found = [(b"WDBC", name, stores[store]) for store, name in re.findall(
        r'^\s*(?:LOAD_DBC|LoadDBC)\(\w+, \w+, (\w+),\s*dbcPath,\s*"([^"]+)"',
        text, re.M)]
    found += [(b"WDB2", name, layout) for name, layout in re.findall(
        r'DB2Storage<\w+>\s*\w+\("([^"]+)", (\w+)',
        (source / "DB2Stores.cpp").read_text())]
    rows = records()
    return {name: table(kind, layouts[layout], rows.get(name, {0: {}}))
            for kind, name, layout in found}


def chunk(name, body):
    return name[::-1] + struct.pack("<I", len(body)) + body


VERSION = chunk(b"MVER", struct.pack("<I", 18))


def tile_of(x, y):
    """Position in the world -> row and column in the game's own tile grid."""
    return tuple(63 - int(value / 533.3333 + 32.0) for value in (x, y))


def terrain(ground, area, holes=0):
    """Low hills, 16 x 16 cells of 9 x 9 outer and 8 x 8 inner heights.

    holes: the bits of the missing pieces in every cell.
    """
    cells = b""
    for cell in range(256):
        top, left = (8 * part for part in divmod(cell, 16))
        heights = [2 * math.sin((top + row / 2) / 8) *
                   math.sin((left + column + row % 2 / 2) / 8)
                   for row in range(17) for column in range(9 - row % 2)]
        head = [0] * 32
        head[1], head[2] = cell % 16, cell // 16
        head[5] = 136                       # offset of the heights
        head[13] = area
        head[15] = holes
        head[28] = struct.unpack("<I", struct.pack("<f", ground))[0]
        cells += chunk(b"MCNK", struct.pack("<32I", *head) + chunk(
            b"MCVT", struct.pack("<145f", *heights)))
    return VERSION + chunk(b"MHDR", bytes(64)) + cells


def crate():
    """A model with nothing but a solid box, 8 yards wide and 6 high."""
    corners = [(x, y, z) for x in (-4.0, 4.0) for y in (-4.0, 4.0)
               for z in (0.0, 6.0)]
    faces = (0, 1, 3, 0, 3, 2, 4, 6, 7, 4, 7, 5, 0, 4, 5, 0, 5, 1,
             2, 3, 7, 2, 7, 6, 0, 2, 6, 0, 6, 4, 1, 5, 7, 1, 7, 3)
    head = bytearray(304)
    head[:4] = b"MD20"
    struct.pack_into("<4I", head, 216, len(faces), 304, len(corners),
                     304 + 2 * len(faces))
    return (bytes(head) + struct.pack(f"<{len(faces)}H", *faces) +
            b"".join(struct.pack("<3f", *corner) for corner in corners))


# Models inside the hall: the name as the building has it -> archived name.
# Buildings still use the endings of the game's first years, in any case; only
# the files themselves have been renamed.
FURNITURE = {"World\\Made\\Shelf.mdx": "World/Made/Shelf.m2",
             "WORLD\\MADE\\OLD STOOL.MDL": "World/Made/Old Stool.m2",
             "World\\Made\\Crate.m2": "World/Made/Crate.m2"}


def furniture(copies):
    """The chunks of a building that name and place the models inside it."""
    names, places = b"", b""
    for number, name in enumerate(FURNITURE):
        for copy in range(copies):
            places += struct.pack("<I3f4ffI", len(names),
                                  25.0 + 8 * number, 20.0 + copy % 40, 0.0,
                                  0.0, 0.0, 0.0, 1.0, 0.5, 0)
        # As in the game: the next name begins at a multiple of four.
        names += name.encode() + bytes(4 - len(name) % 4)
    count = copies * len(FURNITURE)
    sets = struct.pack("<20s3I", b"Set_$DefaultGlobal", 0, count, 0)
    return (len(FURNITURE), count, 1), (
        chunk(b"MODS", sets) + chunk(b"MODN", names) +
        chunk(b"MODD", places)), chunk(
            b"MODR", struct.pack(f"<{count}H", *range(count)))


def hall(copies=1):
    """Archived name -> content: two floors around the middle of a map.

    They touch two of the four tiles there; the other two stay empty.
    copies: how many of each model stand on the second floor.
    """
    corners, faces = [], []
    for low, high in ((-60.0, -10.0), (10.0, 60.0)):
        first = len(corners)
        corners += [(x, y, 0.0) for x in (low, high) for y in (low, high)]
        faces += [first + corner for corner in (0, 1, 2, 1, 3, 2,
                                                0, 2, 1, 1, 2, 3)]
    counts, inside, used = furniture(copies) if copies else ((0, 0, 0), b"",
                                                             b"")
    box = struct.pack("<6f", -60, -60, 0, 60, 60, 4)
    group = (struct.pack("<3I", 0, 0, 0x2000) + box + bytes(8) +
             struct.pack("<4I", 1, 0, 15, 5) + bytes(8) +
             # Render faces, which count as solid.
             chunk(b"MOPY", b"\x20\0" * (len(faces) // 3)) +
             chunk(b"MOVI", struct.pack(f"<{len(faces)}H", *faces)) +
             chunk(b"MOVT", b"".join(struct.pack("<3f", *corner)
                                     for corner in corners)) +
             chunk(b"MOBA", bytes(24)) + used)
    where = f"World/Maps/Made{HALL:04}/Made{HALL:04}.wdt"
    return {
        "World/Made/Hall.wmo": VERSION + chunk(b"MOHD", struct.pack(
            "<9I", 0, 1, 0, 0, *counts, 0, 77) + box + bytes(4)) + inside,
        "World/Made/Hall_000.wmo": VERSION + chunk(b"MOGP", group),
        where: (VERSION + chunk(b"MPHD", struct.pack("<I", 1) + bytes(28)) +
                chunk(b"MAIN", bytes(64 * 64 * 8)) +
                chunk(b"MWMO", b"World\\Made\\Hall.wmo\0") +
                chunk(b"MODF", hall_place((0.0, 0.0, 0.0), 1)))}


def hall_place(position, unique):
    """One entry of the list of buildings of a map or a tile."""
    x, y, z = position
    return (struct.pack("<2I", 0, unique) +
            struct.pack("<6f", x, y, z, 0, 0, 0) +
            struct.pack("<6f", x - 60, y, z - 60, x + 60, y + 4, z + 60) +
            struct.pack("<4H", 0, 0, 0, 1024))


def world_files(copies=1):
    """Archived name -> content: terrain, a crate in each area, the hall."""
    middle = 32 * 533.33333
    grids = {}
    files = {**hall(copies),
             **{name: crate() for name in FURNITURE.values()},
             "Cameras/Made.m2": b"MD20" + bytes(60)}
    for unique, area in enumerate(START_AREAS, 1):
        number, x, y = area
        row, column = tile_of(x, y)
        grids.setdefault(number, set()).add((row, column))
        human = area == HUMAN_START
        ground = HUMAN_GROUND if human else 0.0
        name = f"World/Maps/Made{number:04}/Made{number:04}_{column}_{row}"
        files[name + ".adt"] = terrain(ground, 12 if human else 0)
        files[name + "_obj0.adt"] = (
            VERSION + chunk(b"MMDX", b"World\\Made\\Crate.m2\0") +
            chunk(b"MDDF", struct.pack("<2I6f2H", 0, unique,
                                       middle - y + 25, ground - 1,
                                       middle - x + 25, 0, 0, 0, 1024, 0)))
    for number, row, column in HOLES:
        grids[number].add((row, column))
        files[f"World/Maps/Made{number:04}/Made{number:04}_{column}_{row}"
              ".adt"] = terrain(0.0, 0, 0xffff)
    for number, tiles in grids.items():
        grid = b"".join(struct.pack("<2I", (row, column) in tiles, 0)
                        for row in range(64) for column in range(64))
        files[f"World/Maps/Made{number:04}/Made{number:04}.wdt"] = (
            VERSION + chunk(b"MPHD", bytes(32)) + chunk(b"MAIN", grid))
    return files


def pack_archive(pack, path, files):
    """files: archived name -> content."""
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as folder:
        for inside, body in files.items():
            part = Path(folder) / inside
            part.parent.mkdir(parents=True, exist_ok=True)
            part.write_bytes(body)
        subprocess.run([str(pack), str(path), folder], check=True)


def write(repo, out, pack, locale=LOCALE, cache=False, copies=1):
    """Writes the folder out/Data; returns the number of client tables.

    pack: the built mpq_pack.cpp. cache: with Data/Cache, which the client
    fills itself with one more archive per update; not every folder has it.
    copies: see hall(); 0 for an empty one.
    """
    data = Path(out) / "Data"
    made = tables(repo)
    component = {f"component.wow-{locale}.txt":
                 f'<componentinfo version="{CHAIN_HEAD}"/>\n'.encode()}
    world = world_files(copies)
    row, column = tile_of(*HUMAN_START[1:])
    human = f"World/Maps/Made0000/Made0000_{column}_{row}.adt"
    old_maps = table(b"WDBC", "nx" + "i" * 17, {0: {1: "Outdated"}})
    archives = {
        "world.MPQ": {**world, human: terrain(0.0, 0)},
        "model.MPQ": {}, "expansion1.MPQ": {}, "expansion2.MPQ": {},
        "expansion3.MPQ": {}, "expansion4.MPQ": {},
        "misc.MPQ": {"DBFilesClient/LiquidType.dbc": made["LiquidType.dbc"]},
        # What the newest update replaces must not reach the server.
        f"{locale}/locale-{locale}.MPQ": {
            **{f"DBFilesClient/{name}": body for name, body in made.items()},
            "DBFilesClient/Map.dbc": old_maps, **component}}
    for build in UPDATES:
        archives[f"wow-update-base-{build}.MPQ"] = {}
        archives[f"{locale}/wow-update-{locale}-{build}.MPQ"] = {}
        if cache:
            archives[f"Cache/patch-base-{build}.MPQ"] = {}
            archives[f"Cache/{locale}/patch-{locale}-{build}.MPQ"] = {}
    archives[f"wow-update-base-{CHAIN_HEAD}.MPQ"] = {human: world[human]}
    archives[f"{locale}/wow-update-{locale}-{CHAIN_HEAD}.MPQ"] = {
        "DBFilesClient/Map.dbc": made["Map.dbc"], **component}
    for name, files in archives.items():
        pack_archive(pack, data / name, files)
    return len(made)
