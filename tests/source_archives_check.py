#!/usr/bin/env python3
"""What the extractors make of a game folder that is complete, and of one
that lacks something or is damaged.

Two complete folders stand for the originals seen so far: enUS with 44
archives that matter among others, and enGB with 80 because the client has
filled Data/Cache. Every other case spoils one thing. The extractors must
then fail and name the archive or the file, and must never go on as if
nothing had happened. All archives are made up by client_data.py; no file of
a game client is used and no size or fault is taken from one.
"""
import argparse
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from android_first_run import client_data as client  # noqa: E402

REPO = Path(__file__).resolve().parent.parent
PLAIN = Path("/work/build/linux-x64")
# Another build of the extractors, for example one with memory checks.
BUILD = Path(os.environ.get("LOA_BUILD_DIR", PLAIN))
LIBRARIES = Path("/work/build/deps/usr/lib/x86_64-linux-gnu")
PROBLEM = re.compile(
    r"^SOURCE_PROBLEM v1 kind=([a-z_]{1,32}) error=([0-9]{1,10}) "
    r"archives=([A-Za-z0-9/._,-]{0,400}) file=([ -~]{0,200})$", re.M)
HUMAN = "World/Maps/Made0000/Made0000_{1}_{0}".format(
    *client.tile_of(*client.HUMAN_START[1:]))
MAPS = "0,1,389,530,609,648,654,860"


class Failure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise Failure(message)


class Bench:
    def __init__(self, base):
        self.base = base
        self.number = 0
        self.tool = base / "mpq_pack"
        done = subprocess.run(
            ["g++", "-std=c++17", "-O2", "-isystem",
             str(REPO / "dep/StormLib/src"),
             str(REPO / "tests/android_first_run/mpq_pack.cpp"),
             str(PLAIN / "dep/StormLib/libstorm.a"), f"-L{LIBRARIES}",
             f"-Wl,-rpath,{LIBRARIES}", "-lz", "-lbz2", "-ldl", "-lpthread",
             "-o", str(self.tool)], capture_output=True, text=True,
            timeout=300)
        check(done.returncode == 0, "PACK_TOOL " + done.stderr[-800:])
        self.us = base / "enUS"
        self.gb = base / "enGB"
        for folder, locale, cache in ((self.us, "enUS", False),
                                      (self.gb, "enGB", True)):
            folder.mkdir()
            client.write(REPO, folder, self.tool, locale, cache)
        self.world = client.world_files()

    def copy(self, original=None):
        """A game folder of its own: links, so spoil() replaces files."""
        self.number += 1
        folder = self.base / f"case{self.number}"
        shutil.copytree(original or self.us, folder, copy_function=os.link)
        return folder

    def own(self, folder, name):
        """The archive as a file that no other folder shares."""
        path = folder / "Data" / name
        body = path.read_bytes()
        path.unlink()
        path.write_bytes(body)
        return path

    def pack(self, folder, name, files):
        path = folder / "Data" / name
        path.unlink(missing_ok=True)
        client.pack_archive(self.tool, path, files)

    def damage(self, folder, name, inside):
        done = subprocess.run(
            [str(self.tool), "--damage", str(self.own(folder, name)),
             inside.replace("/", "\\")], timeout=30)
        check(done.returncode == 0, f"DAMAGE {name} {inside}")

    def run(self, program, arguments, folder):
        done = subprocess.run(
            [str(BUILD / "src/tools" / program), *map(str, arguments)],
            cwd=folder, stdin=subprocess.DEVNULL, capture_output=True,
            text=True, errors="replace", timeout=300)
        output = done.stdout + done.stderr
        check(done.returncode >= 0,
              f"CRASHED {-done.returncode} {output[-600:]}")
        check("runtime error:" not in output and "Sanitizer" not in output,
              f"MEMORY {output[-2000:]}")
        return done.returncode, output, [
            (kind, archives, name) for kind, _, archives, name in
            PROBLEM.findall(output)]

    def probe(self, folder, locale="enUS"):
        code, output, problems = self.run(
            "map_extractor/mapextractor",
            ["-i", folder, "--probe-source", locale], folder)
        first = output.splitlines()[0] if output else ""
        check(first.startswith("COMPANION_SOURCE_PROBE v1 status="),
              f"PROBE_LINE {output[-300:]!r}")
        check(all(PROBLEM.fullmatch(line) for line in
                  output.splitlines()[1:]), f"PROBE_MORE {output[-600:]!r}")
        return code, first.split("status=")[1], problems

    def tables(self, folder):
        out = folder / "tables"
        out.mkdir()
        return (out, *self.run("map_extractor/mapextractor", [
            "-i", folder, "-o", out, "-e", 6, "-b", 18414], folder))

    def map(self, folder, number=0):
        out = folder / "terrain"
        out.mkdir()
        return (out, *self.run("map_extractor/mapextractor", [
            "-i", folder, "-o", out, "-e", 1, "-b", 18414, "-m", number,
            "-n", out / "tiles.txt"], folder))

    def objects(self, folder, table):
        out = folder / "objects"
        out.mkdir()
        return (out, *self.run("vmap4_extractor/vmap4extractor", [
            "-d", folder / "Data", "-b", 18414, "-m", MAPS,
            "--gameobjects", table], out))


def contents(folder):
    return {str(path.relative_to(folder)): path.read_bytes()
            for path in sorted(folder.rglob("*")) if path.is_file()}


CASES = []


def case(function):
    CASES.append(function)
    return function


def one(found, kind, archives, name=""):
    check(found == [(kind, archives, name)], f"PROBLEM {found}, expected "
          f"{(kind, archives, name)}")


@case
def complete_folders(bench):
    """Both layouts give the same data, whatever else lies in Data."""
    results = []
    for original, locale, opened in ((bench.us, "enUS", 44),
                                     (bench.gb, "enGB", 80)):
        folder = bench.copy(original)
        for name in ("art.MPQ", "world2.MPQ", "sound.MPQ", "alternate.MPQ",
                     f"{locale}/speech-{locale}.MPQ"):
            (folder / "Data" / name).write_bytes(b"not looked at")
        code, line, problems = bench.probe(folder, locale)
        check((code, line, problems) == (
            0, f"ok locale={locale} build=18273 opened={opened} canary=ok",
            []), f"PROBE {code} {line} {problems}")
        tables, code, output, problems = bench.tables(folder)
        check(code == 0 and not problems and " 0 failed, 0 recovered" in
              output, f"TABLES {code} {output[-600:]}")
        terrain, code, output, problems = bench.map(folder)
        check(code == 0 and not problems and (terrain / "tiles.txt")
              .read_text().endswith("end 3\n"),
              f"MAP {code} {output[-600:]}")
        objects, code, output, problems = bench.objects(
            folder, tables / "dbc/GameObjectDisplayInfo.dbc")
        check(code == 0 and not problems and "World\\Made\\Gone.m2" in output
              and "Work complete. No errors." in output,
              f"OBJECTS {code} {output[-600:]}")
        found = {**contents(terrain), **contents(objects)}
        found.update({name.replace(locale, "xxXX"): body for name, body in
                      contents(tables).items()})
        results.append(found)
    check(results[0] == results[1] and len(results[0]) > 200,
          f"LAYOUTS_DIFFER {len(results[0])} {len(results[1])}")


@case
def missing_archives(bench):
    for name in ("world.MPQ", "misc.MPQ", "expansion4.MPQ",
                 "enUS/locale-enUS.MPQ"):
        folder = bench.copy()
        (folder / "Data" / name).unlink()
        code, line, problems = bench.probe(folder)
        check(code != 0 and line.startswith("open_failed "),
              f"{name} {code} {line}")
        one(problems, "archive_missing", f"Data/{name}")


@case
def missing_archive_for_solid_objects(bench):
    table = bench.tables(bench.copy())[0] / "dbc/GameObjectDisplayInfo.dbc"
    for name in ("world.MPQ", "misc.MPQ", "expansion4.MPQ"):
        folder = bench.copy()
        (folder / "Data" / name).unlink()
        _, code, output, problems = bench.objects(folder, table)
        check(code != 0 and "No errors" not in output,
              f"{name} {code} {output[-300:]}")
        one(problems, "archive_missing", f"Data/{name}")


@case
def truncated_archives(bench):
    table = bench.tables(bench.copy())[0] / "dbc/GameObjectDisplayInfo.dbc"
    for name in ("world.MPQ", "misc.MPQ", "model.MPQ",
                 "enUS/locale-enUS.MPQ", "wow-update-base-16357.MPQ",
                 "enUS/wow-update-enUS-18273.MPQ"):
        folder = bench.copy()
        path = bench.own(folder, name)
        with path.open("r+b") as file:
            file.truncate(path.stat().st_size // 2)
        code, line, problems = bench.probe(folder)
        check(code != 0 and line.startswith("open_failed "),
              f"{name} {code} {line}")
        one(problems, "archive_damaged", f"Data/{name}")
        _, code, output, problems = bench.objects(folder, table)
        check(code != 0 and "No errors" not in output,
              f"OBJECTS {name} {code} {output[-300:]}")
        one(problems, "archive_damaged", f"Data/{name}")


@case
def truncated_cache(bench):
    for name in ("Cache/patch-base-17898.MPQ",
                 "Cache/enGB/patch-enGB-16016.MPQ"):
        folder = bench.copy(bench.gb)
        bench.own(folder, name).write_bytes(b"MPQ\x1a" + bytes(60))
        code, line, problems = bench.probe(folder, "enGB")
        check(code != 0 and line.startswith("open_failed "),
              f"{name} {code} {line}")
        one(problems, "archive_damaged", f"Data/{name}")


@case
def unreadable_archive(bench):
    folder = bench.copy()
    bench.own(folder, "wow-update-base-17116.MPQ").chmod(0)
    if os.access(folder / "Data/wow-update-base-17116.MPQ", os.R_OK):
        return                                          # as root
    code, line, problems = bench.probe(folder)
    check(code != 0 and line.startswith("open_failed "), f"{code} {line}")
    one(problems, "archive_unreadable", "Data/wow-update-base-17116.MPQ")


@case
def other_version(bench):
    """An older chain is told by its number, which the app then refuses."""
    folder = bench.copy()
    bench.pack(folder, "enUS/wow-update-enUS-18273.MPQ", {
        "component.wow-enUS.txt": b'<componentinfo version="17898"/>\n'})
    bench.pack(folder, "enUS/locale-enUS.MPQ", {
        "DBFilesClient/Map.dbc": client.tables(REPO)["Map.dbc"]})
    code, line, _ = bench.probe(folder)
    check(" build=17898 " in line, f"{code} {line}")


@case
def first_reads(bench):
    """Seconds of reading instead of hours until the same fault."""
    old = client.table(b"WDBC", "nx" + "i" * 17, {0: {1: "Outdated"}})
    liquids = "DBFilesClient/LiquidType.dbc"
    wdt = "World/Maps/Made0860/Made0860.wdt"
    # The first tile that the grid of this map lists.
    row, column = min([client.tile_of(x, y) for number, x, y in
                       client.START_AREAS if number == 1] +
                      [place[1:] for place in client.HOLES if place[0] == 1])
    first = f"World/Maps/Made0001/Made0001_{column}_{row}.adt"
    for archive, inside, status in (
            ("enUS/wow-update-enUS-18273.MPQ", "component.wow-enUS.txt",
             "bad_component"),
            ("enUS/wow-update-enUS-18273.MPQ", "DBFilesClient/Map.dbc",
             "bad_canary"),
            ("misc.MPQ", liquids, "bad_table"),
            ("world.MPQ", wdt, "bad_world"),
            ("world.MPQ", first, "bad_world")):
        folder = bench.copy()
        if inside.startswith("component"):
            # Long enough to be stored in more than a few bytes.
            bench.pack(folder, archive, {inside: b'<a version="18273"/>' + (
                b"\n%d" % 7 ** 900), "DBFilesClient/Map.dbc": old})
        bench.damage(folder, archive, inside)
        code, line, problems = bench.probe(folder)
        check(code != 0 and line.startswith(status + " "),
              f"{inside} {code} {line}")
        one(problems, "file_damaged", f"Data/{archive}", inside)
    folder = bench.copy()
    bench.pack(folder, "misc.MPQ", {})
    code, line, problems = bench.probe(folder)
    check(code != 0 and line.startswith("bad_table "), f"{code} {line}")
    one(problems, "file_missing", "Data/misc.MPQ", liquids)
    folder = bench.copy()
    bench.pack(folder, "world.MPQ", {})
    bench.pack(folder, "wow-update-base-18273.MPQ", {})
    code, line, problems = bench.probe(folder)
    check(code != 0 and line.startswith("bad_world "), f"{code} {line}")
    one(problems, "file_missing", "", "World/Maps")


@case
def terrain_tiles(bench):
    """A tile that the map lists is there and readable, or the map fails."""
    crossroads = "World/Maps/Made0001/Made0001_{1}_{0}.adt".format(
        *client.tile_of(*client.START_AREAS[2][1:]))
    folder = bench.copy()
    bench.damage(folder, "world.MPQ", crossroads)
    out, code, output, problems = bench.map(folder, 1)
    check(code != 0, f"DAMAGED {code} {output[-300:]}")
    one(problems, "file_damaged", "Data/world.MPQ", crossroads)
    for body, kind, archives in (
            (None, "file_missing", ""),
            (client.VERSION + b"garbage" * 40, "file_malformed",
             "Data/world.MPQ")):
        folder = bench.copy()
        world = dict(bench.world)
        world.pop(crossroads)
        if body:
            world[crossroads] = body
        bench.pack(folder, "world.MPQ", world)
        out, code, output, problems = bench.map(folder, 1)
        check(code != 0, f"{kind} {code} {output[-300:]}")
        one(problems, kind, archives, crossroads)


@case
def tables(bench):
    """A damaged table is not replaced by an older one without a word."""
    folder = bench.copy()
    name = "DBFilesClient/Map.dbc"
    bench.damage(folder, "enUS/wow-update-enUS-18273.MPQ", name)
    out, code, output, problems = bench.tables(folder)
    check(code != 0 and not (out / "dbc/Map.dbc").exists(),
          f"{code} {output[-300:]}")
    one(problems, "file_damaged", "Data/enUS/wow-update-enUS-18273.MPQ", name)


@case
def solid_objects(bench):
    """Walls that cannot be read are an error, not just missing."""
    table = bench.tables(bench.copy())[0] / "dbc/GameObjectDisplayInfo.dbc"
    for inside in ("World/Made/Hall_000.wmo", "World/Made/Hall.wmo",
                   "World/Made/Crate.m2", HUMAN + "_obj0.adt"):
        folder = bench.copy()
        bench.damage(folder, "world.MPQ", inside)
        _, code, output, problems = bench.objects(folder, table)
        check(code != 0 and "No errors" not in output,
              f"{inside} {code} {output[-300:]}")
        check(problems and len(set(problems)) == len(problems),
              f"{inside} {code} {problems} {output[-700:]}")
        one(problems[:1], "file_damaged", "Data/world.MPQ", inside)


def update_for_another_version():
    """An incremental update that fits no file here."""
    body = b"PTCH" + bytes(200)
    return struct.pack("<3I16s", 28, 0x80000000, len(body), b"") + body


@case
def updates_that_do_not_fit(bench):
    """Sound archives of different versions. For tables there is the newest
    version that can be read, which the summary names; terrain has none."""
    folder = bench.copy()
    bench.pack(folder, "enUS/wow-update-enUS-17898.MPQ", {
        "DBFilesClient/AreaTable.dbc.ptch": update_for_another_version()})
    out, code, output, problems = bench.tables(folder)
    check(code == 0 and not problems and " 0 failed, 1 recovered" in output
          and (out / "dbc/AreaTable.dbc").read_bytes() ==
          client.tables(REPO)["AreaTable.dbc"], f"{code} {output[-500:]}")
    name = HUMAN + ".adt"
    folder = bench.copy()
    bench.pack(folder, "wow-update-base-18273.MPQ", {
        name + ".ptch": update_for_another_version()})
    out, code, output, problems = bench.map(folder)
    check(code != 0, f"{code} {output[-500:]}")
    one(problems, "file_mismatch",
        "Data/wow-update-base-18273.MPQ,Data/world.MPQ", name)
    # An update to something that is in an archive without use for a server.
    table = bench.tables(bench.copy())[0] / "dbc/GameObjectDisplayInfo.dbc"
    folder = bench.copy()
    bench.pack(folder, "wow-update-base-18273.MPQ", {
        "World/Made/Gone.m2.ptch": update_for_another_version(),
        name: bench.world[name]})
    _, code, output, problems = bench.objects(folder, table)
    check(code == 0 and not problems and "Gone.m2, err=10004" in output,
          f"{code} {output[-500:]}")


@case
def lists_of_names(bench):
    """Without its list of names an archive would keep tables to itself."""
    archive = "enUS/locale-enUS.MPQ"
    # A file that the list does not name is no table and does no harm. The
    # library reads names only up to ~P, so it does not know this one.
    folder = bench.copy()
    bench.pack(folder, "enUS/wow-update-enUS-16016.MPQ",
               {"Notes.txt~Patch(1)": b"without a name" * 9})
    code, line, problems = bench.probe(folder)
    check((code, problems) == (0, []), f"{code} {line} {problems}")
    out, code, output, problems = bench.tables(folder)
    check((code, problems) == (0, []), f"{code} {output[-500:]}")
    whole = bench.tables(bench.copy())[0]
    check(contents(out) == contents(whole), "TABLES_WITH_UNNAMED_FILE")
    folder = bench.copy()
    bench.damage(folder, archive, "(listfile)")
    code, line, problems = bench.probe(folder)
    check(code != 0 and line.startswith("bad_list "), f"{code} {line}")
    one(problems, "file_damaged", f"Data/{archive}", "(listfile)")
    _, code, output, problems = bench.tables(folder)
    check(code != 0, f"{code} {output[-500:]}")
    one(problems[:1], "file_damaged", f"Data/{archive}", "(listfile)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("names", nargs="*", help="only these cases")
    args = parser.parse_args()
    base = Path(tempfile.mkdtemp(prefix="source-archives."))
    failed = 0
    try:
        bench = Bench(base)
        for function in CASES:
            name = function.__name__.upper()
            if args.names and function.__name__ not in args.names:
                continue
            try:
                function(bench)
                print(f"PASS {name}", flush=True)
            except Failure as exc:
                failed += 1
                print(f"ASSERT_FAIL: {name} {exc}", flush=True)
    except Failure as exc:
        failed += 1
        print(f"ASSERT_FAIL: {exc}")
    finally:
        shutil.rmtree(base, ignore_errors=True)
    if failed:
        return 1
    print(f"SOURCE_ARCHIVES_CHECK_PASS cases={len(CASES)} host_only=yes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
