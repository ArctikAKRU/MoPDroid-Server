#!/usr/bin/env python3
"""Host checks for the licensing/attribution and asset-hygiene audit.

Synthetic fixture targets only; no device, signing, owner data or proprietary
assets are involved. Runs the audit CLI against valid stage/payload/APK fixtures
and named negative mutations.
"""
import contextlib
import hashlib
import io
import importlib.util
import json
import os
import shutil
import subprocess
import sys
import tempfile
import warnings
import zipfile
from pathlib import Path

warnings.filterwarnings("ignore", message="Duplicate name")
REPO = Path(__file__).resolve().parent.parent
TESTS = REPO / "tests"
sys.path.insert(0, str(TESTS))
from android_app_payload_check import build_stage, fixture_elf  # noqa: E402

AUDIT = REPO / "tools/android_distribution_audit.py"
PAYLOAD_TOOL = REPO / "tools/android_app_payload.py"
ABI = "arm64-v8a"
CASES = 0


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def note_case(name):
    global CASES
    CASES += 1


def run_audit(*args):
    return subprocess.run(
        [sys.executable, str(AUDIT), *map(str, args)],
        cwd=str(REPO), capture_output=True, text=True, timeout=120)


def expect_audit_fail(expected, *args):
    proc = run_audit(*args)
    output = proc.stdout + proc.stderr
    check(proc.returncode != 0,
          f"EXPECTED_FAILURE {expected}: rc=0 out={output[-500:]!r}")
    check(expected in output,
          f"WRONG_FAILURE expected={expected!r} out={output[-800:]!r}")


def expect_audit_pass(*args):
    proc = run_audit(*args)
    output = proc.stdout + proc.stderr
    check(proc.returncode == 0,
          f"AUDIT_PASS_FAILED rc={proc.returncode} out={output[-800:]!r}")
    check("ANDROID_DISTRIBUTION_AUDIT_PASS" in proc.stdout,
          f"PASS_MARKER_MISSING out={output[-500:]!r}")
    return proc.stdout


def make_payload(stage, payload):
    manifest_bytes = (stage / "manifest.json").read_bytes()
    manifest = json.loads(manifest_bytes.decode("utf-8"))
    entries = {item["path"]: item for item in manifest["files"]}
    artifact_names = {info["path"]: name
                      for name, info in manifest["artifacts"].items()}
    assets = payload / "assets/runtime"
    libs = payload / f"jniLibs/{ABI}"
    assets.mkdir(parents=True)
    libs.mkdir(parents=True)
    runtime = []
    native = {}
    for rel, item in entries.items():
        src = stage / rel
        if rel.startswith("lib/"):
            dest = libs / Path(rel).name
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src, dest)
            dest.chmod(0o755)
            name = artifact_names[rel]
            native[name] = {
                "path": f"jniLibs/{ABI}/{dest.name}",
                "size": item["size"],
                "sha256": item["sha256"],
            }
        else:
            dest = assets / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src, dest)
            dest.chmod(0o644)
            runtime.append(rel)
    (assets / "manifest.json").write_bytes(manifest_bytes)
    provenance = manifest["provenance"]
    canonical = json.dumps(provenance, sort_keys=True, separators=(",", ":"))
    info = {
        "schema": "loa-android-app-payload/v1",
        "abi": ABI,
        "stage_manifest_sha256": hashlib.sha256(manifest_bytes).hexdigest(),
        "source_revision": provenance["source_revision"],
        "provenance_sha256": hashlib.sha256(canonical.encode()).hexdigest(),
        "runtime_files": len(runtime),
        "runtime_bytes": sum(entries[rel]["size"] for rel in runtime),
        "native_libs": native,
        "assets_dir": "assets/runtime",
        "note": "Synthetic audit fixture.",
    }
    (payload / "payload.json").write_text(
        json.dumps(info, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return info


def make_apk(payload, apk):
    with zipfile.ZipFile(apk, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("AndroidManifest.xml", b"<manifest />")
        archive.writestr("classes.dex", b"dex\n035\0" + b"\0" * 64)
        archive.writestr("resources.arsc", b"\0" * 16)
        archive.writestr("META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\n")
        for path in sorted((payload / "assets/runtime").rglob("*")):
            if path.is_file():
                rel = path.relative_to(payload / "assets/runtime").as_posix()
                archive.write(path, f"assets/runtime/{rel}")
        for path in sorted((payload / f"jniLibs/{ABI}").rglob("*")):
            if path.is_file():
                archive.write(path, f"lib/{ABI}/{path.name}")


def mutate_stage(base, tmp, name):
    target = tmp / f"stage-{name}"
    shutil.copytree(base, target)
    return target


def refresh_manifest(stage):
    manifest_path = stage / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    files = []
    for item in manifest["files"]:
        path = stage / item["path"]
        data = path.read_bytes()
        item = {
            "path": item["path"],
            "size": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
        }
        files.append(item)
    manifest["files"] = files
    manifest["file_count"] = len(files)
    manifest["total_bytes"] = sum(item["size"] for item in files)
    by_path = {item["path"]: item for item in files}
    for info in manifest["artifacts"].values():
        item = by_path[info["path"]]
        info["size"] = item["size"]
        info["sha256"] = item["sha256"]
    manifest_path.write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n",
        encoding="utf-8")


def load_module(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def world_sql(update, extra=""):
    head = ("/*!40101 SET @OLD_SQL_MODE=@@SQL_MODE, "
            "SQL_MODE='NO_AUTO_VALUE_ON_ZERO' */;\n"
            "/*!50503 SET NAMES utf8mb4 */;\n")
    body = ""
    for name, rows in (("creature", "(1,'a; b')"),
                       ("characters_npcbot_logs", ""),
                       ("updates", f"('{update}','','RELEASED','x',0)")):
        body += (f"DROP TABLE IF EXISTS `{name}`;\n"
                 f"CREATE TABLE `{name}` (\n  `id` int NOT NULL\n"
                 ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;\n"
                 f"\nLOCK TABLES `{name}` WRITE;\n"
                 f"/*!40000 ALTER TABLE `{name}` DISABLE KEYS */;\n" +
                 (f"INSERT INTO `{name}` VALUES {rows};\n" if rows else "") +
                 "UNLOCK TABLES;\n")
    return (head + body + extra +
            "/*!40101 SET SQL_MODE=@OLD_SQL_MODE */;\n").encode()


def seed_source(seed, tmp, name, sql, **changes):
    """An official package with this world.sql and the file that names it."""
    package = tmp / f"{name}.zip"
    with zipfile.ZipFile(package, "w", zipfile.ZIP_DEFLATED) as archive:
        for member in ("auth.sql", "characters.sql", "playerbots.sql"):
            archive.writestr(member, b"-- not used\n")
        archive.writestr("world.sql", sql)
    source = json.loads((REPO / "contrib/android/world/world-seed.json")
                        .read_text(encoding="utf-8"))
    source["source"]["package_sha256"] = hashlib.sha256(
        package.read_bytes()).hexdigest()
    source["world_sql"] = {
        "sha256": hashlib.sha256(sql).hexdigest(), "bytes": len(sql),
        "tables": sql.count(b"CREATE TABLE"), "updates": 1}
    source["world_sql"].update(changes.pop("world_sql", {}))
    source.update(changes)
    descriptor = tmp / f"{name}.json"
    descriptor.write_text(json.dumps(source), encoding="utf-8")
    seed.DESCRIPTOR = descriptor
    return package


def expect_failure(module_error, expected, call, *args, **kwargs):
    try:
        call(*args, **kwargs)
    except module_error as exc:
        check(expected in str(exc), f"WRONG_FAILURE {expected}: {exc}")
        note_case(f"seed-{expected.lower()}")
        return
    raise CheckFailure(f"EXPECTED_FAILURE {expected}")


def expect_seed_advisory(label, call, *args):
    warnings_out = io.StringIO()
    with contextlib.redirect_stderr(warnings_out):
        result = call(*args)
    message = warnings_out.getvalue()
    check(result[4] == "rights_unconfirmed" and
          message.count("WORLD_SEED_RIGHTS_UNCONFIRMED") == 1 and
          f"_WARN WORLD_SEED_RIGHTS_UNCONFIRMED {label}:" in message,
          f"SEED_ADVISORY {label} {message}")
    note_case(f"seed-advisory-{label}")


def check_world_seed(tmp, stage):
    """Server database content: what it may contain, who may ship it."""
    seed = load_module(REPO / "tools/android_world_seed.py", "seed_fixture")
    # The file in the repository names real content; it has to be readable.
    seed.distributable(seed.load_descriptor())
    update = sorted(path.name for path in
                    (REPO / "sql/updates/world").glob("*.sql"))[0]
    good = world_sql(update)
    bad = [
        ("WORLD_SEED_PLAYER_TABLE account", world_sql(
            update, "CREATE TABLE `account` (\n  `id` int\n"
            ") ENGINE=InnoDB;\n"), {}),
        ("WORLD_SEED_PLAYER_ROWS", world_sql(
            update, "INSERT INTO `characters_npcbot_logs` VALUES (1);\n"), {}),
        ("WORLD_SEED_STATEMENT", world_sql(
            update, "GRANT ALL ON *.* TO `x`;\n"), {}),
        ("WORLD_SEED_STATEMENT", world_sql(
            update, "/*!50000 CREATE USER `x` */;\n"), {}),
        ("WORLD_SEED_STATEMENT", world_sql(
            update, "INSERT INTO `auth`.`account` VALUES (1);\n"), {}),
        ("WORLD_SEED_STATEMENT", world_sql(update, "USE auth;\n"), {}),
        ("WORLD_SEED_INSERT account", world_sql(
            update, "INSERT INTO `account` VALUES (1);\n"), {}),
        ("WORLD_SEED_NEWER_THAN_SERVER", world_sql("2999_01_01_00.sql"), {}),
        ("WORLD_SEED_SQL_HASH", good, {"world_sql": {"sha256": "0" * 64}}),
        ("WORLD_SEED_ARCHIVE_INVALID", good + b"\n",
         {"world_sql": {"bytes": len(good)}}),
        ("WORLD_SEED_TABLE_COUNT", good, {"world_sql": {"tables": 2}}),
        ("WORLD_SEED_UPDATE_COUNT", good, {"world_sql": {"updates": 2}}),
    ]
    for index, (expected, sql, changes) in enumerate(bad):
        package = seed_source(seed, tmp, f"seed-bad-{index}", sql, **changes)
        target = tmp / f"seed-bad-{index}"
        expect_failure(seed.SeedFailure, expected, seed.build_seed, package,
                       target)
        check(not target.exists() and not list(tmp.glob("*.tmp.*")),
              "SEED_PARTIAL_OUTPUT_LEFT")
    package = seed_source(seed, tmp, "seed", good)
    source = seed.DESCRIPTOR
    other = tmp / "seed-other.zip"
    other.write_bytes(package.read_bytes() + b"x")
    expect_failure(seed.SeedFailure, "WORLD_SEED_PACKAGE_HASH",
                   seed.build_seed, other, tmp / "seed-other")
    ready = tmp / "seed-ready"
    result = seed.build_seed(package, ready)
    check(result["pending_updates"] > 0 and not result["distributable"],
          f"SEED_FACTS {result}")
    again = tmp / "seed-again"
    seed.build_seed(package, again)
    check((ready / "world-seed.zip").read_bytes() ==
          (again / "world-seed.zip").read_bytes(), "SEED_NOT_DETERMINISTIC")
    expect_failure(seed.SeedFailure, "WORLD_SEED_OUTPUT_EXISTS",
                   seed.build_seed, package, ready)

    # A changed copy: rights claimed in it, another file, another archive.
    for name, expected in (("claim", "WORLD_SEED_INFO_MISMATCH"),
                           ("extra", "WORLD_SEED_FILES"),
                           ("archive", "WORLD_SEED_ARCHIVE_INVALID")):
        target = tmp / f"seed-{name}"
        shutil.copytree(ready, target)
        info = json.loads((target / "seed.json").read_text(encoding="utf-8"))
        if name == "claim":
            info["distributable"] = True
        elif name == "extra":
            (target / "auth.sql").write_bytes(b"x")
        else:
            with zipfile.ZipFile(target / "world-seed.zip", "a") as archive:
                archive.writestr("auth.sql", b"x")
            data = (target / "world-seed.zip").read_bytes()
            info.update(archive_bytes=len(data), archive_sha256=hashlib
                        .sha256(data).hexdigest())
        (target / "seed.json").write_text(json.dumps(info))
        expect_failure(seed.SeedFailure, expected, seed.verify_seed,
                       seed.seed_files(target))

    audit = load_module(AUDIT, "audit_seed_fixture")
    audit.SEED.DESCRIPTOR = source
    tool = load_module(PAYLOAD_TOOL, "payload_seed_fixture")
    tool.load_audit_module = lambda: audit
    tool.check_stage_source_current = lambda manifest: None
    payload = tmp / "payload-seed"
    tool.build_payload(stage, payload, ready)
    check(tool.verify_payload(payload)["world_seed"].keys() ==
          {"seed.json", "world-seed.zip"}, "PAYLOAD_SEED_RECORD")
    note_case("payload-seed")
    expect_seed_advisory("payload", audit.audit_filesystem_target, payload, "payload")
    target = tmp / "payload-seed-changed"
    shutil.copytree(payload, target)
    (target / "assets/world/seed.json").write_text("{}")
    expect_failure(tool.PayloadFailure, "PAYLOAD_WORLD_SEED_MISMATCH",
                   tool.verify_payload, target)
    info = json.loads((payload / "payload.json").read_text(encoding="utf-8"))
    del info["world_seed"]
    (target / "payload.json").write_text(json.dumps(info))
    expect_failure(tool.PayloadFailure, "PAYLOAD_WORLD_SEED_UNRECORDED",
                   tool.verify_payload, target)

    apk = tmp / "seed.apk"
    make_apk(payload, apk)
    plain = tmp / "seed-plain.apk"
    shutil.copyfile(apk, plain)
    with zipfile.ZipFile(apk, "a") as archive:
        archive.write(ready / "seed.json", "assets/world/seed.json",
                      zipfile.ZIP_DEFLATED)
        archive.write(ready / "world-seed.zip", "assets/world/world-seed.zip",
                      zipfile.ZIP_STORED)
    check(audit.audit_apk(plain)[4] == "none" and
          audit.audit_apk(apk, True)[4] == "private_test_only", "APK_SEED")
    note_case("apk-seed-private-test")
    expect_seed_advisory("apk", audit.audit_apk, apk)

    # A different origin or changed licensing terms need review. No flag,
    # including private evaluation, waives the provenance or integrity checks.
    changed = tmp / "changed-source.json"
    for section, key, value in (
            ("source", "project", "DifferentProject"),
            ("source", "release", "https://example.org/other"),
            ("source", "package", "different.zip"),
            (None, "license", "different-license"),
            ("redistribution", "requirements", "new terms")):
        descriptor = json.loads(source.read_text())
        fields = descriptor if section is None else descriptor[section]
        fields[key] = value
        changed.write_text(json.dumps(descriptor))
        audit.SEED.DESCRIPTOR = changed
        for private in (False, True):
            expect_failure(audit.AuditFailure, "WORLD_SEED_POLICY_REVIEW_REQUIRED",
                           audit.audit_apk, apk, private)
    audit.SEED.DESCRIPTOR = source
    # The command line knows the real content only, so it refuses this too.
    expect_audit_fail("WORLD_SEED_", "--apk", apk)
    note_case("apk-seed-cli")
    with zipfile.ZipFile(plain, "a") as archive:
        archive.write(ready / "seed.json", "assets/world/seed.json",
                      zipfile.ZIP_DEFLATED)
        archive.write(ready / "world-seed.zip", "assets/world/world-seed.zip",
                      zipfile.ZIP_DEFLATED)
    expect_failure(audit.AuditFailure, "WORLD_SEED_COMPRESSED_TWICE",
                   audit.audit_apk, plain, True)

    # Confirmed needs a reason; then the same content may be distributed.
    for basis, allowed in (("", False), ("fixture: written permission", True)):
        rights = {"status": "confirmed", "basis": basis}
        package = seed_source(seed, tmp, "seed-rights", good,
                              redistribution=rights)
        check(seed.build_seed(package, tmp / f"seed-rights-{allowed}")
              ["distributable"] is allowed, "SEED_RIGHTS_WITHOUT_BASIS")
    note_case("seed-rights")
    audit.SEED.DESCRIPTOR = seed.DESCRIPTOR
    confirmed = tmp / "payload-seed-confirmed"
    tool.build_payload(stage, confirmed, tmp / "seed-rights-True")
    check(audit.audit_filesystem_target(confirmed, "payload")[4] ==
          "distributable", "PAYLOAD_SEED_CONFIRMED")
    note_case("payload-seed-confirmed")

    builder = load_module(REPO / "tools/android_companion_apk.py",
                          "apk_seed_fixture")
    recorded = {"world_seed": {}}
    builder.check_world_mode({}, {"name": "production"}, False)
    builder.check_world_mode(recorded, {"name": "stageqa23"}, True)
    builder.check_world_mode(recorded, {"name": "production"}, False)
    expect_failure(builder.ApkFailure, "PRIVATE_TEST_WITH_PRODUCTION_FLAVOR",
                   builder.check_world_mode, recorded, {"name": "production"}, True)

    # Read the builder's label from the audit, never infer clearance from flavor.
    audit.SEED.DESCRIPTOR = source
    builder.load_distribution_audit = lambda: audit
    with contextlib.redirect_stderr(io.StringIO()):
        check(builder.audit_companion_apk(apk, False) == "rights_unconfirmed" and
              builder.audit_companion_apk(apk, True) == "private_test_only",
              "APK_WORLD_LABEL")
    note_case("seed-builder-label")


def main():
    with tempfile.TemporaryDirectory(prefix="loa-dist-audit-") as tmp_name:
        tmp = Path(tmp_name)
        stage = tmp / "stage"
        files, manifest, manifest_bytes = build_stage(stage)
        revision = manifest["provenance"]["source_revision"]
        out = expect_audit_pass("--stage", stage)
        check(f"source_revision={revision}" in out, "STAGE_REVISION_MARKER")
        note_case("stage-valid")

        payload = tmp / "payload"
        make_payload(stage, payload)
        expect_audit_pass("--payload", payload)
        note_case("payload-valid")
        proc = subprocess.run(
            [sys.executable, str(PAYLOAD_TOOL), "--check", "--output",
             str(payload)],
            cwd=str(REPO), capture_output=True, text=True, timeout=120)
        check(proc.returncode == 0,
              f"PAYLOAD_VERIFY_INTEGRATION_FAILED {proc.stdout[-500:]!r} "
              f"{proc.stderr[-500:]!r}")
        note_case("payload-verify-integration")

        apk = tmp / "fixture.apk"
        make_apk(payload, apk)
        expect_audit_pass("--apk", apk)
        note_case("apk-valid")

        cases = []

        target = mutate_stage(stage, tmp, "missing-license")
        (target / "licenses/PCRE2-LICENCE.md").unlink()
        cases.append(("MISSING_LICENSE_FILE", target))
        target = mutate_stage(stage, tmp, "missing-wolfssl-exception")
        (target / "licenses/wolfSSL-LICENSING").unlink()
        cases.append(("MISSING_LICENSE_FILE", target))
        target = mutate_stage(stage, tmp, "components-stale")
        (target / "licenses/COMPONENTS.txt").write_text("stale\n")
        cases.append(("COMPONENTS_NOTICE_STALE", target))
        target = mutate_stage(stage, tmp, "mirror-mismatch")
        data = bytearray((target / "licenses/OpenSSL-LICENSE.txt").read_bytes())
        data[0] ^= 1
        (target / "licenses/OpenSSL-LICENSE.txt").write_bytes(bytes(data))
        cases.append(("LICENSE_MIRROR_MISMATCH", target))
        target = mutate_stage(stage, tmp, "unexpected-license")
        (target / "licenses/EXTRA.txt").write_text("extra\n")
        cases.append(("UNEXPECTED_LICENSE_FILE", target))
        target = mutate_stage(stage, tmp, "extra-native")
        (target / f"lib/{ABI}/libextra.so").write_bytes(b"not-elf")
        cases.append(("UNEXPECTED_NATIVE_LIBRARY", target))
        target = mutate_stage(stage, tmp, "missing-native")
        (target / f"lib/{ABI}/libmariadb_cli.so").unlink()
        cases.append(("MISSING_NATIVE_LIBRARY", target))
        target = mutate_stage(stage, tmp, "unexpected-abi")
        (target / "lib/armeabi-v7a").mkdir(parents=True)
        (target / "lib/armeabi-v7a/libx.so").write_bytes(b"x")
        cases.append(("UNEXPECTED_ABI", target))
        target = mutate_stage(stage, tmp, "prohibited-mpq")
        (target / "share/mariadb/bad.mpq").write_bytes(b"x")
        cases.append(("PROHIBITED_ASSET_EXTENSION", target))
        target = mutate_stage(stage, tmp, "prohibited-dir")
        (target / "modules/dbc").mkdir(parents=True)
        (target / "modules/dbc/note.txt").write_text("x")
        cases.append(("PROHIBITED_ASSET_DIRECTORY", target))
        target = mutate_stage(stage, tmp, "prohibited-basename")
        (target / "share/mariadb/world.sql").write_text("x")
        cases.append(("PROHIBITED_FILE", target))
        target = mutate_stage(stage, tmp, "emucoach-marker")
        (target / "templates/authserver.conf.in").write_text("EmuCoach\n")
        cases.append(("PROHIBITED_COMPONENT", target))
        target = mutate_stage(stage, tmp, "private-key-marker")
        (target / "templates/worldserver.conf.in").write_text(
            "-----BEGIN PRIVATE KEY-----\n")
        cases.append(("PRIVATE_KEY_MATERIAL", target))
        target = mutate_stage(stage, tmp, "prohibited-archive")
        (target / "share/mariadb/user-db.tar.gz").write_bytes(b"x")
        cases.append(("PROHIBITED_ASSET_EXTENSION", target))
        target = mutate_stage(stage, tmp, "account-seed")
        (target / "sql/updates/world/001.sql").write_text(
            "INSERT INTO `account` VALUES (1, 'TEST');\n")
        cases.append(("ACCOUNT_PROVISIONING", target))
        for number, (name, text) in enumerate((
                ("characters", "insert  into `characters`(`guid`,`name`) "
                 "values (1,'Someone');\n"),
                ("characters", "INSERT INTO `mail` VALUES\n(1);\n"),
                ("characters", "insert into\n`item_instance` values (1);\n"),
                ("characters", "INSERT IGNORE INTO `addons` VALUES ('a',1);\n"),
                ("characters", "SET @a=1; insert into `mail` values (1);\n"),
                ("characters", "/*!40000 insert into `mail` values (1) */;"),
                ("auth", "INSERT INTO `realmcharacters` VALUES (1, 1, 4);\n"),
                ("auth", "REPLACE INTO `account_banned` VALUES (1);\n"),
                ("other", "INSERT INTO `updates` VALUES ('a');\n"))):
            target = mutate_stage(stage, tmp, f"player-rows-{number}")
            path = target / f"sql/base/{name}.sql"
            before = path.read_text() if path.exists() else ""
            path.write_text(before + "\n" + text)
            cases.append(("PRESET_PLAYER_DATA", target))
        target = mutate_stage(stage, tmp, "elf-asset")
        (target / "modules/payload.bin").write_bytes(b"\x7fELF" + b"\0" * 16)
        cases.append(("PROHIBITED_ELF_ASSET", target))
        target = mutate_stage(stage, tmp, "symlink")
        link = target / "licenses/COMPONENTS.txt"
        link.unlink()
        link.symlink_to(tmp / "outside")
        cases.append(("SYMLINK", target))
        target = mutate_stage(stage, tmp, "native-not-elf")
        (target / f"lib/{ABI}/libauthserver.so").write_bytes(b"not-elf")
        refresh_manifest(target)
        cases.append(("NATIVE_NOT_ELF", target))
        target = mutate_stage(stage, tmp, "native-wrong-machine")
        data = bytearray(fixture_elf(b"authserver"))
        data[18:20] = (62).to_bytes(2, "little")
        (target / f"lib/{ABI}/libauthserver.so").write_bytes(bytes(data))
        refresh_manifest(target)
        cases.append(("NATIVE_ELF_MACHINE", target))
        target = mutate_stage(stage, tmp, "native-manifest-hash")
        path = target / f"lib/{ABI}/libauthserver.so"
        path.write_bytes(path.read_bytes() + b"x")
        cases.append(("NATIVE_LIBRARY_MANIFEST_MISMATCH", target))
        target = mutate_stage(stage, tmp, "runtime-manifest-hash")
        path = target / "share/mariadb/bootstrap.sql"
        path.write_bytes(path.read_bytes() + b"\n-- extra\n")
        cases.append(("MANIFEST_FILE_MISMATCH", target))
        target = mutate_stage(stage, tmp, "runtime-unexpected-file")
        (target / "share/mariadb/note.txt").write_text("harmless\n")
        cases.append(("MANIFEST_FILE_SET_MISMATCH", target))
        target = mutate_stage(stage, tmp, "manifest-provenance")
        m = json.loads((target / "manifest.json").read_text(encoding="utf-8"))
        m.pop("provenance", None)
        (target / "manifest.json").write_text(json.dumps(m))
        cases.append(("MANIFEST_PROVENANCE_INVALID", target))
        target = mutate_stage(stage, tmp, "manifest-schema")
        m = json.loads((target / "manifest.json").read_text(encoding="utf-8"))
        m["schema"] = "loa-android-runtime-stage/v999"
        (target / "manifest.json").write_text(json.dumps(m))
        cases.append(("MANIFEST_SCHEMA_INVALID", target))

        for expected, target in cases:
            expect_audit_fail(expected, "--stage", target)
            note_case(f"stage-{expected.lower()}")

        expect_audit_fail("AUDIT_SOURCE_REVISION_MISMATCH", "--stage", stage,
                          "--expected-source-revision", "0" * 40)
        note_case("source-revision-pin")

        target = tmp / "payload-missing-license"
        shutil.copytree(payload, target)
        (target / "assets/runtime/licenses/zlib-LICENSE").unlink()
        expect_audit_fail("MISSING_LICENSE_FILE", "--payload", target)
        note_case("payload-missing-license")

        target = tmp / "payload-prohibited"
        shutil.copytree(payload, target)
        (target / "assets/runtime/modules/bad.mpq").write_bytes(b"x")
        expect_audit_fail("PROHIBITED_ASSET_EXTENSION", "--payload", target)
        note_case("payload-prohibited-mpq")

        target = tmp / "payload-unexpected-path"
        shutil.copytree(payload, target)
        (target / "extra.txt").write_text("x")
        expect_audit_fail("UNEXPECTED_PAYLOAD_PATH", "--payload", target)
        note_case("payload-unexpected-path")

        target = tmp / "payload-schema"
        shutil.copytree(payload, target)
        info = json.loads((target / "payload.json").read_text(encoding="utf-8"))
        info["schema"] = "loa-android-app-payload/v999"
        (target / "payload.json").write_text(json.dumps(info))
        expect_audit_fail("PAYLOAD_SCHEMA_INVALID", "--payload", target)
        note_case("payload-schema")

        target = tmp / "payload-revision"
        shutil.copytree(payload, target)
        info = json.loads((target / "payload.json").read_text(encoding="utf-8"))
        info["source_revision"] = "0" * 40
        (target / "payload.json").write_text(json.dumps(info))
        expect_audit_fail("PAYLOAD_SOURCE_REVISION_MISMATCH",
                          "--payload", target)
        note_case("payload-revision")

        target = tmp / "apk-missing-license.apk"
        with zipfile.ZipFile(apk) as src, \
                zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as dst:
            for info in src.infolist():
                if info.filename == "assets/runtime/licenses/GPL-3.0.txt":
                    continue
                dst.writestr(info, src.read(info.filename))
        expect_audit_fail("MISSING_LICENSE_FILE", "--apk", target)
        note_case("apk-missing-license")

        target = tmp / "apk-prohibited.apk"
        shutil.copyfile(apk, target)
        with zipfile.ZipFile(target, "a") as archive:
            archive.writestr("assets/runtime/modules/bad.mpq", b"x")
        expect_audit_fail("PROHIBITED_ASSET_EXTENSION", "--apk", target)
        note_case("apk-prohibited-mpq")

        target = tmp / "apk-unexpected-abi.apk"
        shutil.copyfile(apk, target)
        with zipfile.ZipFile(target, "a") as archive:
            archive.writestr("lib/armeabi-v7a/libx.so", b"x")
        expect_audit_fail("UNEXPECTED_ABI", "--apk", target)
        note_case("apk-unexpected-abi")

        target = tmp / "apk-emucoach.apk"
        shutil.copyfile(apk, target)
        with zipfile.ZipFile(target, "a") as archive:
            archive.writestr("assets/runtime/templates/note.txt", b"EmuCoach")
        expect_audit_fail("PROHIBITED_COMPONENT", "--apk", target)
        note_case("apk-emucoach")

        target = tmp / "apk-extra-lib.apk"
        shutil.copyfile(apk, target)
        with zipfile.ZipFile(target, "a") as archive:
            archive.writestr(f"lib/{ABI}/libextra.so", b"x")
        expect_audit_fail("UNEXPECTED_NATIVE_LIBRARY", "--apk", target)
        note_case("apk-extra-lib")

        target = tmp / "apk-duplicate.apk"
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(target, "w") as archive:
                archive.writestr("AndroidManifest.xml", b"<manifest />")
                archive.writestr("AndroidManifest.xml", b"<manifest />")
        expect_audit_fail("APK_DUPLICATE_ENTRY", "--apk", target)
        note_case("apk-duplicate")

        target = tmp / "apk-extra-entry.apk"
        with zipfile.ZipFile(apk, "r") as src, \
                zipfile.ZipFile(target, "w") as dst:
            for info in src.infolist():
                dst.writestr(info, src.read(info.filename))
            dst.writestr("classes2.dex", b"dex\n035\0" + b"\0" * 64)
        expect_audit_fail("UNEXPECTED_APK_ENTRY", "--apk", target)
        note_case("apk-extra-entry")

        target = tmp / "apk-comment.apk"
        with zipfile.ZipFile(apk, "r") as src, \
                zipfile.ZipFile(target, "w") as dst:
            for info in src.infolist():
                dst.writestr(info, src.read(info.filename))
            dst.comment = b"unexpected comment"
        expect_audit_fail("APK_ARCHIVE_COMMENT", "--apk", target)
        note_case("apk-comment")

        target = tmp / "apk-metadata-marker.apk"
        shutil.copyfile(apk, target)
        with zipfile.ZipFile(target, "a") as archive:
            archive.writestr("AndroidManifest.xml", b"<manifest>EmuCoach</manifest>")
        # Replacing a duplicate is rejected first; build a fresh archive with
        # replaced manifest bytes instead.
        fresh = tmp / "apk-metadata-marker2.apk"
        with zipfile.ZipFile(apk) as src, \
                zipfile.ZipFile(fresh, "w", zipfile.ZIP_DEFLATED) as dst:
            for info in src.infolist():
                data = src.read(info.filename)
                if info.filename == "AndroidManifest.xml":
                    data = b"<manifest>EmuCoach</manifest>"
                dst.writestr(info.filename, data)
        expect_audit_fail("PROHIBITED_COMPONENT", "--apk", fresh)
        note_case("apk-metadata-marker")

        spec = importlib.util.spec_from_file_location(
            "audit_policy_fixture", AUDIT)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        # Even at the correct path, a PEM block, unknown table, or
        # modified delimiter must trigger the original credential rule.
        for bad in (module.PEM_TABLE_START + b"X" * 731,
                    module.PEM_TABLE_START[:-1] + b"\nsynthetic\n",
                    b"-----BEGIN PRIVATE KEY-----\nsynthetic\n"):
            try:
                module.scan_bytes(b"\x7fELF" + bad, "libmariadbd.so",
                                  "tamper", allow_elf=True)
            except module.AuditFailure as exc:
                check("PRIVATE_KEY_MATERIAL" in str(exc), f"WRONG_PEM_FAILURE {exc}")
            else:
                raise CheckFailure("PRIVATE_KEY_IN_NATIVE_ACCEPTED")
            note_case("pem-negative-control")
        policy_repo = tmp / "policy-repo"
        for _, source_rel in module.STAGE.LICENSE_SOURCES:
            source = REPO / source_rel
            dest = policy_repo / source_rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, dest)
        module.REPO = policy_repo
        (policy_repo / "COPYING.md").write_bytes(
            (policy_repo / "COPYING.md").read_bytes() + b"\nextra")
        try:
            module.expected_license_bytes()
        except module.AuditFailure as exc:
            check("LICENSE_POLICY_MISMATCH Project-COPYING" in str(exc),
                  f"WRONG_POLICY_FAILURE {exc}")
        else:
            raise CheckFailure("LICENSE_POLICY_PIN_NOT_ENFORCED")
        note_case("license-policy-pin")
        shutil.copyfile(REPO / "COPYING.md", policy_repo / "COPYING.md")
        original_notices = module.STAGE.COMPONENT_NOTICES
        module.STAGE.COMPONENT_NOTICES = (
            original_notices + "\nUnreviewed extra component notice.\n")
        try:
            module.expected_license_bytes()
        except module.AuditFailure as exc:
            check("LICENSE_POLICY_MISMATCH COMPONENTS.txt" in str(exc),
                  f"WRONG_NOTICE_POLICY_FAILURE {exc}")
        else:
            raise CheckFailure("COMPONENT_NOTICE_PIN_NOT_ENFORCED")
        module.STAGE.COMPONENT_NOTICES = original_notices
        note_case("component-notice-pin")
        check_world_seed(tmp, stage)

    print(f"ANDROID_DISTRIBUTION_AUDIT_CHECK_PASS cases={CASES} "
          f"host_only=yes fixture_only=yes")


if __name__ == "__main__":
    try:
        main()
    except CheckFailure as exc:
        print(f"ANDROID_DISTRIBUTION_AUDIT_CHECK_FAIL {exc}",
              file=sys.stderr)
        sys.exit(1)
    except subprocess.TimeoutExpired as exc:
        print(f"ANDROID_DISTRIBUTION_AUDIT_CHECK_FAIL TIMEOUT {exc}",
              file=sys.stderr)
        sys.exit(1)
