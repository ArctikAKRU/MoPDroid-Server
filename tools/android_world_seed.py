#!/usr/bin/env python3
"""Prepare and verify the server database content that ships inside the APK.

Input is the official database package named in
contrib/android/world/world-seed.json, never a dump of an installed database.
Only its world.sql is used. The result is a directory with seed.json, which the
app reads, and world-seed.zip. Nothing is downloaded.

The embedded rights flag records evidence at build time. Host distribution
policy is separate. See contrib/android/world/PROVENANCE.md.
"""
import argparse
import hashlib
import io
import json
import os
import re
import shutil
import sys
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DESCRIPTOR = REPO / "contrib/android/world/world-seed.json"
DESCRIPTOR_SCHEMA = "loa-world-seed-source/v1"
SEED_SCHEMA = "loa-world-seed/v1"
INFO_NAME = "seed.json"
ARCHIVE_NAME = "world-seed.zip"
SQL_NAME = "world.sql"
CHUNK = 1024 * 1024
MAX_INFO_BYTES = 16 * 1024
MAX_WORLD_BYTES = 2 * 1024 * 1024 * 1024

# Tables of accounts and characters. These three names also exist in the world
# database; the second group records players there and has to be empty.
PLAYER_SCHEMAS = ("sql/base/auth.sql", "sql/base/characters.sql")
SHARED_TABLES = {"updates", "updates_include", "players_reports_status"}
EMPTY_TABLES = {"players_reports_status", "characters_npcbot_logs"}

SESSION = (rb"@OLD_[A-Z_]+=@@[A-Z_]+(?:, [A-Z_]+=(?:0|'[A-Z_]*'))?|"
           rb"[A-Z_]+=@OLD_[A-Z_]+|TIME_ZONE='\+00:00'|NAMES utf8mb4|"
           rb"@saved_cs_client +=(?: @@character_set_client)|"
           rb"character_set_client = (?:utf8mb4|@saved_cs_client)")
PLAIN_RE = re.compile(
    rb"(?:--.*|/\*!\d{5} SET (?:" + SESSION + rb") \*/;|UNLOCK TABLES;)?")
TABLE_RE = re.compile(
    rb"(?:/\*!40000 ALTER TABLE `(\w+)` (?:DIS|EN)ABLE KEYS \*/;|"
    rb"LOCK TABLES `(\w+)` WRITE;)")
DROP_RE = re.compile(rb"DROP TABLE IF EXISTS `(\w+)`;")
CREATE_RE = re.compile(rb"CREATE TABLE `(\w+)` \(")
INSERT_RE = re.compile(rb"INSERT INTO `(\w+)` VALUES \(")
CREATE_ANY_RE = re.compile(
    rb"CREATE TABLE (?:IF NOT EXISTS )?`(\w+)`", re.IGNORECASE)
UPDATE_RE = re.compile(
    rb"\('([^'/\\]+\.sql)','[0-9A-Fa-f]*','(?:RELEASED|ARCHIVED)',")


class SeedFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise SeedFailure(message)


def is_sha256(value):
    return isinstance(value, str) and re.fullmatch(
        r"[0-9a-f]{64}", value) is not None


def is_count(value, limit):
    return type(value) is int and 0 < value <= limit


def load_descriptor():
    try:
        data = json.loads(DESCRIPTOR.read_text(encoding="utf-8"))
        source, world = data["source"], data["world_sql"]
        rights = data["redistribution"]
        ok = (data["schema"] == DESCRIPTOR_SCHEMA and
              re.fullmatch(r"[a-z0-9-]{1,64}", data["id"]) and
              re.fullmatch(r"[0-9a-f]{40}", source["revision"]) and
              re.fullmatch(r"[A-Za-z0-9._-]+\.zip", source["package"]) and
              source["project"] and source["release"].startswith("https://")
              and is_sha256(source["package_sha256"]) and
              is_sha256(world["sha256"]) and
              is_count(world["bytes"], MAX_WORLD_BYTES) and
              is_count(world["tables"], 10000) and
              is_count(world["updates"], 100000) and
              is_count(data["database_bytes"], 1 << 40) and
              data["license"] and
              rights["status"] in ("confirmed", "unconfirmed") and
              isinstance(rights["basis"], str))
    except (OSError, ValueError, KeyError, TypeError, AttributeError) as exc:
        raise SeedFailure(f"WORLD_SEED_SOURCE_INVALID {exc!r}") from exc
    check(ok, "WORLD_SEED_SOURCE_INVALID")
    # Only the established upstream channel is covered by the owner decision.
    # Revisions and hashes still follow the reviewed, versioned descriptor.
    check(source["project"] == "LoA-Pandaria-Playerbots" and
          source["release"] == ("https://github.com/1LineAtaTime/"
                                "LoA-Pandaria-Playerbots/releases/tag/ci-playerbot") and
          source["package"] == "playerbot-ci-database.zip" and
          data["license"] == "GPL-2.0" and
          set(source) == {"project", "release", "revision", "package", "package_sha256"} and
          set(rights) == {"status", "basis"} and
          set(data) == {"schema", "id", "source", "world_sql", "database_bytes",
                        "license", "redistribution"},
          "WORLD_SEED_POLICY_REVIEW_REQUIRED: review upstream origin, license or terms")
    return data


def distributable(descriptor):
    """Confirmed needs the reason, so it cannot be set in passing."""
    rights = descriptor["redistribution"]
    return rights["status"] == "confirmed" and bool(rights["basis"].strip())


def expected_info(descriptor, archive_bytes, archive_sha256):
    source, world = descriptor["source"], descriptor["world_sql"]
    return {
        "schema": SEED_SCHEMA,
        "id": descriptor["id"],
        "source_project": source["project"],
        "source_release": source["release"],
        "source_revision": source["revision"],
        "license": descriptor["license"],
        "distributable": distributable(descriptor),
        "archive_bytes": archive_bytes,
        "archive_sha256": archive_sha256,
        "world_bytes": world["bytes"],
        "world_sha256": world["sha256"],
        "database_bytes": descriptor["database_bytes"],
    }


def player_tables():
    names = set()
    for rel in PLAYER_SCHEMAS:
        with open(REPO / rel, "rb") as handle:
            for line in handle:
                match = CREATE_ANY_RE.match(line)
                if match:
                    names.add(match.group(1).decode())
    check("account" in names and "characters" in names,
          "WORLD_SEED_PLAYER_TABLES_UNKNOWN")
    return names - SHARED_TABLES


class HashingReader(io.RawIOBase):
    def __init__(self, handle):
        super().__init__()
        self.handle = handle
        self.digest = hashlib.sha256()
        self.size = 0

    def readable(self):
        return True

    def readinto(self, target):
        data = self.handle.read(min(len(target), CHUNK))
        target[:len(data)] = data
        self.digest.update(data)
        self.size += len(data)
        return len(data)


def scan_world_sql(handle, descriptor):
    """Only tables with rows, of the world only, as the source file says."""
    world = descriptor["world_sql"]
    players = player_tables()
    raw = HashingReader(handle)
    tables = set()
    updates = set()
    inside = False
    for line in io.BufferedReader(raw, CHUNK):
        check(raw.size <= world["bytes"], "WORLD_SEED_SQL_SIZE")
        line = line.rstrip(b"\n")
        if inside:
            check(line.startswith((b"  ", b") ENGINE=")),
                  "WORLD_SEED_STATEMENT create")
            inside = not (line.startswith(b") ") and line.endswith(b";"))
            continue
        match = CREATE_RE.fullmatch(line)
        if match:
            name = match.group(1).decode()
            check(name not in players, f"WORLD_SEED_PLAYER_TABLE {name}")
            check(name not in tables, f"WORLD_SEED_TABLE_TWICE {name}")
            tables.add(name)
            inside = True
            continue
        match = INSERT_RE.match(line)
        if match:
            name = match.group(1).decode()
            check(name in tables and line.endswith(b");"),
                  f"WORLD_SEED_INSERT {name}")
            check(name not in EMPTY_TABLES,
                  f"WORLD_SEED_PLAYER_ROWS {name}")
            if name == "updates":
                updates.update(found.decode() for found in
                               UPDATE_RE.findall(line))
            continue
        match = TABLE_RE.fullmatch(line)
        if match:
            name = (match.group(1) or match.group(2)).decode()
            check(name in tables, f"WORLD_SEED_TABLE_UNKNOWN {name}")
            continue
        check(DROP_RE.fullmatch(line) or PLAIN_RE.fullmatch(line),
              "WORLD_SEED_STATEMENT " + ascii(line[:40]))
    check(not inside, "WORLD_SEED_STATEMENT create")
    check(raw.size == world["bytes"], "WORLD_SEED_SQL_SIZE")
    check(raw.digest.hexdigest() == world["sha256"], "WORLD_SEED_SQL_HASH")
    check(len(tables) == world["tables"], "WORLD_SEED_TABLE_COUNT")
    check(len(updates) == world["updates"], "WORLD_SEED_UPDATE_COUNT")
    # The server refuses a database that is ahead of its own updates. What the
    # seed lacks is applied by the server's updater at the first start.
    known = {path.name for path in (REPO / "sql/updates/world").glob("*.sql")}
    ahead = sorted(updates - known)
    check(not ahead, f"WORLD_SEED_NEWER_THAN_SERVER {ahead[:3]}")
    return {"tables": len(tables), "pending_updates": len(known - updates)}


def sha256_stream(handle):
    digest = hashlib.sha256()
    size = 0
    while True:
        chunk = handle.read(CHUNK)
        if not chunk:
            return size, digest.hexdigest()
        digest.update(chunk)
        size += len(chunk)


def verify_seed(openers):
    """openers: {file name: callable that opens it, seekable}."""
    descriptor = load_descriptor()
    check(set(openers) == {INFO_NAME, ARCHIVE_NAME},
          f"WORLD_SEED_FILES {sorted(openers)[:5]}")
    with openers[INFO_NAME]() as handle:
        raw = handle.read(MAX_INFO_BYTES + 1)
    try:
        check(len(raw) <= MAX_INFO_BYTES, "WORLD_SEED_INFO_INVALID")
        info = json.loads(raw.decode("utf-8"))
    except ValueError as exc:
        raise SeedFailure("WORLD_SEED_INFO_INVALID") from exc
    with openers[ARCHIVE_NAME]() as handle:
        size, digest = sha256_stream(handle)
    check(info == expected_info(descriptor, size, digest),
          "WORLD_SEED_INFO_MISMATCH")
    with openers[ARCHIVE_NAME]() as handle, \
            zipfile.ZipFile(handle, "r") as archive:
        members = archive.infolist()
        check(archive.comment == b"" and
              [item.filename for item in members] == [SQL_NAME] and
              members[0].flag_bits & 0x1 == 0 and
              members[0].file_size == descriptor["world_sql"]["bytes"],
              "WORLD_SEED_ARCHIVE_INVALID")
        with archive.open(members[0]) as sql:
            facts = scan_world_sql(sql, descriptor)
    return dict(info, **facts)


def seed_files(directory):
    directory = Path(directory)
    check(directory.is_dir() and not directory.is_symlink(),
          "WORLD_SEED_DIRECTORY_INVALID")
    openers = {}
    for path in directory.iterdir():
        check(path.is_file() and not path.is_symlink(),
              f"WORLD_SEED_FILES {path.name}")
        openers[path.name] = lambda p=path: open(p, "rb")
    return openers


def build_seed(package, output):
    descriptor = load_descriptor()
    package, output = Path(package), Path(output)
    check(not output.exists() and not output.is_symlink(),
          f"WORLD_SEED_OUTPUT_EXISTS {output}")
    check(package.is_file(), "WORLD_SEED_PACKAGE_MISSING")
    with open(package, "rb") as handle:
        _, digest = sha256_stream(handle)
    check(digest == descriptor["source"]["package_sha256"],
          "WORLD_SEED_PACKAGE_HASH")
    temp = output.parent / f"{output.name}.tmp.{os.getpid()}"
    temp.mkdir(parents=True)
    try:
        archive_path = temp / ARCHIVE_NAME
        # A fixed date, so the same input gives the same file.
        member = zipfile.ZipInfo(SQL_NAME, (2000, 1, 1, 0, 0, 0))
        member.compress_type = zipfile.ZIP_DEFLATED
        member.external_attr = 0o100644 << 16
        member.file_size = descriptor["world_sql"]["bytes"]
        with zipfile.ZipFile(package) as source, \
                zipfile.ZipFile(archive_path, "w", zipfile.ZIP_DEFLATED,
                                compresslevel=9) as archive, \
                source.open(SQL_NAME) as sql, \
                archive.open(member, "w") as target:
            shutil.copyfileobj(sql, target, CHUNK)
        with open(archive_path, "rb") as handle:
            size, digest = sha256_stream(handle)
        (temp / INFO_NAME).write_text(json.dumps(expected_info(
            descriptor, size, digest), indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        for path in temp.iterdir():
            os.chmod(path, 0o644)
        result = verify_seed(seed_files(temp))
        os.replace(temp, output)
        return result
    except BaseException:
        shutil.rmtree(temp, ignore_errors=True)
        raise


def main():
    parser = argparse.ArgumentParser(
        description="Prepare the bundled server database content")
    parser.add_argument("--package", help="official database package (.zip)")
    parser.add_argument("--output", required=True, help="seed directory")
    parser.add_argument("--check", action="store_true",
                        help="verify an existing seed directory")
    args = parser.parse_args()
    try:
        if args.check:
            result = verify_seed(seed_files(args.output))
        else:
            check(args.package, "WORLD_SEED_PACKAGE_MISSING")
            result = build_seed(args.package, args.output)
    except (SeedFailure, OSError, KeyError, zipfile.BadZipFile) as exc:
        print(f"ANDROID_WORLD_SEED_FAIL {exc}")
        return 1
    print(f"ANDROID_WORLD_SEED_PASS id={result['id']} "
          f"archive_bytes={result['archive_bytes']} "
          f"archive_sha256={result['archive_sha256']} "
          f"world_bytes={result['world_bytes']} tables={result['tables']} "
          f"pending_updates={result['pending_updates']} "
          f"distributable={'yes' if result['distributable'] else 'no'} "
          f"host_only=yes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
