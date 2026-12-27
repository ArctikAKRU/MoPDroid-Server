#!/usr/bin/env python3
"""Walls, buildings and what stands in them: from a game folder to the files
of the server, and the app's own check of the result.

The extractor, the assembler and SolidObjects.java work on the same files
here, as in a generation. The folder is made up by client_data.py. As in the
game, its buildings name their furniture with the endings .mdx and .mdl while
the files end in .m2.
"""
import argparse
import re
import resource
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import android_companion_app_check as app  # noqa: E402
import source_archives_check as archives  # noqa: E402
from android_first_run import client_data as client  # noqa: E402

REPO = Path(__file__).resolve().parent.parent
MODELS = {"Crate.m2", "Shelf.m2", "Old_Stool.m2"}
check = archives.check
CASES = []


def case(function):
    CASES.append(function)


def listed(path):
    """The extractor's list, read without any mercy."""
    body, at, found = path.read_bytes(), 0, []
    while at < len(body):
        area, x, y, flags, _, number = struct.unpack_from("<4IHI", body, at)
        at += 22 + 28 + (24 if flags & 4 else 0)
        size, = struct.unpack_from("<I", body, at)
        name = body[at + 4:at + 4 + size]
        at += 4 + size
        check(len(name) == size and at <= len(body), f"LIST_ENDS {at}")
        found.append((area, x, y, flags, number, name))
    return found


def named(path):
    """The names in a finished tile or tree, each with its length."""
    return {match[2] for match in re.finditer(
        rb"(?s)(.\0\0\0)([ -~]{3,80}\.(?:m2|wmo)\0?)", path.read_bytes())
        if match[1][0] == len(match[2])}


class Generation:
    """What the app does for the solid objects, with the same programs."""

    def __init__(self, bench, folder, maps=archives.MAPS):
        tables, code, output, _ = bench.tables(folder)
        check(code == 0, f"TABLES {output[-400:]}")
        self.table = tables / "dbc/GameObjectDisplayInfo.dbc"
        self.work = folder / "work"
        self.out = folder / "vmaps"
        self.work.mkdir()
        self.out.mkdir()
        self.bench = bench
        self.arguments = ["-d", folder / "Data", "-b", 18414, "-m", maps,
                          "--gameobjects", self.table]
        self.raw = self.work / "Buildings"

    def extract(self):
        return self.bench.run("vmap4_extractor/vmap4extractor",
                              self.arguments, self.work)

    def assemble(self):
        code, output, _ = self.bench.run("vmap4_assembler/vmap4assembler",
                                         [self.raw, self.out], self.work)
        check(code == 0, f"ASSEMBLER {code} {output[-400:]}")

    def run(self):
        code, output, problems = self.extract()
        check(code == 0 and not problems, f"EXTRACTOR {code} {output[-400:]}")
        self.assemble()
        return self

    def verdict(self, *maps):
        done = subprocess.run(
            [*self.bench.java, "org.loa.companion.core.CompareObjects",
             *map(str, (self.raw, self.out, self.table, *maps))],
            capture_output=True, text=True, timeout=120)
        check(done.returncode == 0, f"JAVA {done.stderr[-600:]}")
        return done.stdout.strip()

    def readable(self):
        """Each model that the finished files name is there, under the name
        the server asks for."""
        names = {name for kind in ("*.vmtile", "*.vmtree")
                 for path in self.out.glob(kind) for name in named(path)}
        there = {path.name for path in self.out.iterdir()}
        check(all(name.decode() + ".vmo" in there for name in names),
              f"NOT_FOUND_BY_THE_SERVER {names} {sorted(there)}")
        check({Path(name).suffix for name in there} ==
              {".vmtree", ".vmtile", ".vmo", ".dtree"}, f"{sorted(there)}")
        return {name.decode() for name in names}


@case
def furniture_of_a_map_without_terrain(bench):
    """The first real game folder stopped here: placed_list."""
    made = Generation(bench, bench.copy()).run()
    verdict = made.verdict(client.HALL)
    check(verdict.startswith("COMPLETE maps=8 tiles=12 models=4 "), verdict)
    inside = [entry for entry in listed(made.raw / "dir_bin")
              if entry[0] == client.HALL]
    check(sorted(entry[5] for entry in inside) == [
        b"Crate.m2", b"Hall.wmo", b"Old_Stool.m2", b"Shelf.m2"] and
        all(entry[1:3] == (65, 65) for entry in inside), f"LIST {inside}")
    check(len({entry[4] for entry in inside}) == 4, f"NUMBERS {inside}")
    check(made.readable() == {"Hall.wmo", *MODELS}, "NAMES")


@case
def furniture_on_terrain(bench):
    """A house that reaches into two tiles stands in the list of both."""
    folder = bench.copy()
    row, column = client.tile_of(*client.HUMAN_START[1:])
    middle = 32 * 533.33333
    x, y = client.HUMAN_START[1:]
    house = (client.VERSION +
             client.chunk(b"MWMO", b"World\\Made\\Hall.wmo\0") +
             client.chunk(b"MODF", client.hall_place(
                 (middle - y, client.HUMAN_GROUND, middle - x), 900)))
    tiles = [f"World/Maps/Made0000/Made0000_{column + step}_{row}_obj0.adt"
             for step in (0, 1)]
    bench.pack(folder, "wow-update-base-18273.MPQ", {
        archives.HUMAN + ".adt": bench.world[archives.HUMAN + ".adt"],
        **{name: house for name in tiles}})
    made = Generation(bench, folder).run()
    found = [entry for entry in listed(made.raw / "dir_bin")
             if entry[0] == 0 and entry[5] != b"Crate.m2"]
    check(sorted(entry[5] for entry in found) == [
        b"Hall.wmo", b"Hall.wmo", b"Old_Stool.m2", b"Old_Stool.m2",
        b"Shelf.m2", b"Shelf.m2"] and
        len({entry[4] for entry in found}) == 3 and
        len({entry[1:3] for entry in found}) == 2, f"LIST {found}")
    verdict = made.verdict(client.HALL)
    check(verdict.startswith("COMPLETE maps=8 tiles=13 models=4 "), verdict)
    check(made.readable() == {"Hall.wmo", *MODELS}, "NAMES")


@case
def list_that_cannot_be_written(bench):
    """A full disk must not leave a shorter list that looks complete."""
    folder = bench.copy()
    bench.pack(folder, "wow-update-base-18273.MPQ", {
        archives.HUMAN + ".adt": bench.world[archives.HUMAN + ".adt"],
        **client.hall(400)})
    made = Generation(bench, folder, str(client.HALL))
    code, output, _ = made.extract()
    size = (made.raw / "dir_bin").stat().st_size
    check(code == 0 and size > 1200 * 60 and all(
        path.stat().st_size < size / 2 for path in made.raw.iterdir()
        if path.name != "dir_bin"), f"FIXTURE {code} {size}")
    shutil.rmtree(made.raw)

    def limited():
        signal.signal(signal.SIGXFSZ, signal.SIG_IGN)
        resource.setrlimit(resource.RLIMIT_FSIZE, (size // 2, size // 2))

    done = subprocess.run(
        [str(archives.BUILD / "src/tools/vmap4_extractor/vmap4extractor"),
         *map(str, made.arguments)], cwd=made.work, capture_output=True,
        text=True, errors="replace", stdin=subprocess.DEVNULL, timeout=300,
        preexec_fn=limited)
    output = done.stdout + done.stderr
    check(done.returncode == 1 and "Work complete" not in output and
          "Could not write" in output, f"{done.returncode} {output[-300:]}")


def compile_check(base):
    """The app's own check, as a command."""
    javac, java, options = app.jdk_tools(base)
    classes = base / "classes"
    classes.mkdir()
    app.run([javac, *[option.replace("-Djava.home=", "-J-Djava.home=")
                      for option in options], "-d", str(classes),
             *map(str, sorted(app.CORE_MAIN.glob("*.java"))),
             str(REPO / "tests/solid_objects/CompareObjects.java")], 300)
    return [java, *options, "-cp", str(classes)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("names", nargs="*", help="only these cases")
    args = parser.parse_args()
    base = Path(tempfile.mkdtemp(prefix="solid-objects."))
    failed = 0
    try:
        bench = archives.Bench(base)
        bench.java = compile_check(base)
        for function in CASES:
            name = function.__name__.upper()
            if args.names and function.__name__ not in args.names:
                continue
            try:
                function(bench)
                print(f"PASS {name}", flush=True)
            except archives.Failure as exc:
                failed += 1
                print(f"ASSERT_FAIL: {name} {exc}", flush=True)
    except (archives.Failure, app.CheckFailure) as exc:
        failed += 1
        print(f"ASSERT_FAIL: {exc}")
    finally:
        shutil.rmtree(base, ignore_errors=True)
    if failed:
        return 1
    print(f"SOLID_OBJECTS_CHECK_PASS cases={len(CASES)} host_only=yes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
