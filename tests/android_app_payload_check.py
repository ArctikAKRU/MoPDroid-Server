#!/usr/bin/env python3
"""Host checks for the APK input payload builder (no APK/SDK/device claims)."""
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TOOL = REPO / "tools/android_app_payload.py"
ABI = "arm64-v8a"
RUNTIME_FILES = (
    "licenses/COMPONENTS.txt",
    "licenses/Project-COPYING",
    "licenses/MariaDB-COPYING",
    "licenses/MariaDB-Connector-C-COPYING.LIB",
    "licenses/wolfSSL-LICENSING",
    "licenses/wolfSSL-COPYING",
    "licenses/OpenSSL-LICENSE.txt",
    "licenses/PCRE2-LICENCE.md",
    "licenses/zlib-LICENSE",
    "licenses/Boost-LICENSE_1_0.txt",
    "licenses/Readline-COPYING",
    "licenses/GPL-3.0.txt",
    "licenses/AGPL-3.0.txt",
    "licenses/MariaDB-THIRDPARTY.txt",
    "licenses/NDK-sysroot-NOTICE.txt",
    "licenses/THIRD-PARTY-NOTICES.txt",
    "licenses/Recast-License.txt",
    "licenses/SFMT-LICENSE.txt",
    "licenses/bzip2-LICENSE",
    "licenses/fmt-LICENSE.rst",
    "modules/mod_playerbots/data/sql/playerbots/base/a.sql",
    "share/mariadb/bootstrap.sql",
    "share/mariadb/english/errmsg.sys",
    "share/mariadb/mariadb_upgrade_info",
    "sql/base/auth.sql",
    "sql/base/characters.sql",
    "sql/updates/world/001.sql",
    "templates/authserver.conf.in",
    "templates/mariadb.cnf.in",
    "templates/playerbots.conf.in",
    "templates/post-init.sql.in",
    "templates/worldserver.conf.in",
)
ARTIFACTS = (
    "authserver", "companion_backend", "companion_backup",
    "companion_control", "companion_data", "companion_db",
    "companion_runtime", "mapextractor", "mariadb", "mariadb-admin",
    "mariadbd", "mmaps_generator", "my_print_defaults",
    "vmap4assembler", "vmap4extractor", "worldserver",
)
ARTIFACT_LIBS = {
    "authserver": "libauthserver.so",
    "companion_backend": "libcompanion_backend.so",
    "companion_backup": "libcompanion_backup.so",
    "companion_control": "libcompanion_control.so",
    "companion_data": "libcompanion_data.so",
    "companion_db": "libcompanion_db.so",
    "companion_runtime": "libcompanion_runtime.so",
    "mapextractor": "libmapextractor.so",
    "mariadb": "libmariadb_cli.so",
    "mariadb-admin": "libmariadb_admin.so",
    "mariadbd": "libmariadbd.so",
    "mmaps_generator": "libmmaps_generator.so",
    "my_print_defaults": "libmy_print_defaults.so",
    "vmap4assembler": "libvmap4assembler.so",
    "vmap4extractor": "libvmap4extractor.so",
    "worldserver": "libworldserver.so",
}
LICENSE_SOURCES = {
    "licenses/Project-COPYING": "COPYING.md",
    "licenses/MariaDB-COPYING":
        "contrib/android/mariadb/licenses/MariaDB-COPYING",
    "licenses/MariaDB-Connector-C-COPYING.LIB":
        "contrib/android/mariadb/licenses/MariaDB-Connector-C-COPYING.LIB",
    "licenses/wolfSSL-LICENSING": "contrib/android/mariadb/licenses/wolfSSL-LICENSING",
    "licenses/wolfSSL-COPYING": "contrib/android/mariadb/licenses/wolfSSL-COPYING",
    "licenses/OpenSSL-LICENSE.txt":
        "contrib/android/mariadb/licenses/OpenSSL-LICENSE.txt",
    "licenses/PCRE2-LICENCE.md":
        "contrib/android/mariadb/licenses/PCRE2-LICENCE.md",
    "licenses/zlib-LICENSE":
        "contrib/android/mariadb/licenses/zlib-LICENSE",
    "licenses/Boost-LICENSE_1_0.txt":
        "contrib/android/arm64/licenses/Boost-LICENSE_1_0.txt",
    "licenses/Readline-COPYING":
        "contrib/android/arm64/licenses/Readline-COPYING",
    "licenses/GPL-3.0.txt": "doc/GPL-3.0.txt",
    "licenses/AGPL-3.0.txt":
        "contrib/android/licenses/AGPL-3.0.txt",
    "licenses/MariaDB-THIRDPARTY.txt":
        "contrib/android/licenses/MariaDB-THIRDPARTY.txt",
    "licenses/NDK-sysroot-NOTICE.txt":
        "contrib/android/licenses/NDK-sysroot-NOTICE.txt",
    "licenses/THIRD-PARTY-NOTICES.txt":
        "contrib/android/licenses/THIRD-PARTY-NOTICES.txt",
    "licenses/Recast-License.txt":
        "dep/recastnavigation/License.txt",
    "licenses/SFMT-LICENSE.txt":
        "dep/SFMT/LICENSE.txt",
    "licenses/bzip2-LICENSE":
        "dep/bzip2/LICENSE",
    "licenses/fmt-LICENSE.rst":
        "dep/fmt/LICENSE.rst",
}


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    return sha256_bytes(Path(path).read_bytes())


def run_tool(*args):
    return subprocess.run(
        [sys.executable, str(TOOL), *map(str, args)],
        cwd=str(REPO), capture_output=True, text=True, timeout=60)


def fail_tool(expected, *args):
    proc = run_tool(*args)
    check(proc.returncode != 0,
          f"EXPECTED_FAILURE {expected}: rc={proc.returncode} "
          f"out={proc.stdout[-300:]!r}")
    check(expected in proc.stdout + proc.stderr,
          f"WRONG_FAILURE expected={expected!r} "
          f"out={proc.stdout[-500:]!r} err={proc.stderr[-500:]!r}")


def current_revision():
    proc = subprocess.run(
        ["git", "-C", str(REPO), "rev-parse", "HEAD"],
        capture_output=True, text=True, timeout=30)
    check(proc.returncode == 0, f"GIT_REVISION_FAILED {proc.stderr}")
    return proc.stdout.strip()


def fixture_provenance():
    return {
        "source_revision": current_revision(),
        "source_clean": True,
        "submodules": {},
        "compiler": "fixture clang",
        "sdk": {
            "abi": ABI,
            "platform": "android-30",
            "ndk_revision": "fixture",
        },
        "strip_tool": {
            "version": "fixture strip",
            "sha256": "0" * 64,
        },
        "build_flags": {
            "abi": ABI,
            "platform": "android-30",
            "mariadb_version": "11.8.10-MariaDB",
            "strip_args": ["--strip-unneeded"],
            "cross_build_only": True,
        },
    }


def stage_component_notices():
    import importlib.util
    path = REPO / "tools/android_runtime_stage.py"
    spec = importlib.util.spec_from_file_location(
        "android_runtime_stage_fixture", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.COMPONENT_NOTICES.encode("utf-8")


def fixture_elf(tag=b""):
    header = bytearray(64)
    header[0:4] = b"\x7fELF"
    header[4] = 2
    header[5] = 1
    header[6] = 1
    header[16:18] = (3).to_bytes(2, "little")
    header[18:20] = (183).to_bytes(2, "little")
    header[20:24] = (1).to_bytes(4, "little")
    header[32:40] = (64).to_bytes(8, "little")
    header[52:54] = (64).to_bytes(2, "little")
    header[54:56] = (56).to_bytes(2, "little")
    header[56:58] = (1).to_bytes(2, "little")
    program = bytearray(56)
    program[0:4] = (1).to_bytes(4, "little")
    program[4:8] = (5).to_bytes(4, "little")
    return bytes(header) + bytes(program) + tag


def build_stage(root):
    files = {}
    for rel in RUNTIME_FILES:
        files[rel] = f"runtime-fixture:{rel}".encode("utf-8")
    for rel, source_rel in LICENSE_SOURCES.items():
        files[rel] = (REPO / source_rel).read_bytes()
    files["licenses/COMPONENTS.txt"] = stage_component_notices()
    artifact_paths = {}
    for name in ARTIFACTS:
        rel = f"lib/{ABI}/{ARTIFACT_LIBS[name]}"
        artifact_paths[name] = rel
        files[rel] = fixture_elf(name.encode("utf-8"))
    total = sum(len(data) for data in files.values())
    manifest = {
        "schema": "loa-android-runtime-stage/v1",
        "abi": ABI,
        "android_platform": 30,
        "mariadb_version": "11.8.10-MariaDB",
        "cross_build_only": True,
        "provenance": fixture_provenance(),
        "apk_packaging": {
            "native_libs_dir": f"lib/{ABI}",
            "extract_native_libs": True,
            "executables": {
                name: {
                    "apk_entry": artifact_paths[name],
                    "install_path": "nativeLibraryDir/" +
                                    Path(artifact_paths[name]).name,
                }
                for name in sorted(ARTIFACTS)
            },
        },
        "artifacts": {
            name: {
                "path": artifact_paths[name],
                "sha256": sha256_bytes(files[artifact_paths[name]]),
                "size": len(files[artifact_paths[name]]),
            }
            for name in sorted(ARTIFACTS)
        },
        "files": [
            {"path": path, "size": len(files[path]),
             "sha256": sha256_bytes(files[path])}
            for path in sorted(files)
        ],
        "file_count": len(files),
        "total_bytes": total,
    }
    root.mkdir(parents=True, exist_ok=True)
    for rel, data in files.items():
        path = root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
    manifest_bytes = (json.dumps(manifest, indent=2, sort_keys=True) +
                      "\n").encode("utf-8")
    (root / "manifest.json").write_bytes(manifest_bytes)
    return files, manifest, manifest_bytes


def tree_snapshot(root):
    snapshot = {}
    for path in sorted(root.rglob("*")):
        rel = path.relative_to(root).as_posix()
        if path.is_symlink():
            snapshot[rel] = ("symlink", os.readlink(path))
        elif path.is_dir():
            snapshot[rel] = ("dir", stat_mode(path))
        else:
            snapshot[rel] = ("file", stat_mode(path), sha256_file(path))
    return snapshot


def stat_mode(path):
    return os.stat(path).st_mode & 0o777


def rewrite_stage_file(stage, rel, data):
    path = Path(stage) / rel
    path.write_bytes(data)
    manifest = json.loads((Path(stage) / "manifest.json").read_text(
        encoding="utf-8"))
    for item in manifest["files"]:
        if item["path"] == rel:
            item["size"] = len(data)
            item["sha256"] = sha256_bytes(data)
            break
    else:
        raise CheckFailure(f"REWRITE_MISSING {rel}")
    manifest["total_bytes"] = sum(item["size"] for item in manifest["files"])
    for info in manifest["artifacts"].values():
        if info.get("path") == rel:
            info["size"] = len(data)
            info["sha256"] = sha256_bytes(data)
    raw = (json.dumps(manifest, indent=2, sort_keys=True) + "\n").encode(
        "utf-8")
    (Path(stage) / "manifest.json").write_bytes(raw)
    return raw


def rewrite_payload_asset(payload, rel, data):
    manifest_path = Path(payload) / "assets/runtime/manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    for item in manifest["files"]:
        if item["path"] == rel:
            item["size"] = len(data)
            item["sha256"] = sha256_bytes(data)
            break
    else:
        raise CheckFailure(f"PAYLOAD_REWRITE_MISSING {rel}")
    manifest["total_bytes"] = sum(item["size"] for item in manifest["files"])
    raw = (json.dumps(manifest, indent=2, sort_keys=True) + "\n").encode(
        "utf-8")
    manifest_path.write_bytes(raw)
    (Path(payload) / "assets/runtime" / rel).write_bytes(data)
    info_path = Path(payload) / "payload.json"
    info = json.loads(info_path.read_text(encoding="utf-8"))
    info["stage_manifest_sha256"] = sha256_bytes(raw)
    info["runtime_bytes"] = sum(
        item["size"] for item in manifest["files"]
        if not item["path"].startswith("lib/"))
    info_path.write_text(json.dumps(info, indent=2, sort_keys=True) + "\n",
                         encoding="utf-8")


def main():
    with tempfile.TemporaryDirectory(prefix="loa-app-payload-") as tmp_name:
        tmp = Path(tmp_name)
        stage = tmp / "stage"
        files, manifest, manifest_bytes = build_stage(stage)
        output = tmp / "payload"

        proc = run_tool("--stage", stage, "--output", output)
        check(proc.returncode == 0,
              f"PAYLOAD_BUILD_FAILED rc={proc.returncode} "
              f"out={proc.stdout[-1000:]!r} err={proc.stderr[-1000:]!r}")
        check("ANDROID_APP_PAYLOAD_PASS" in proc.stdout,
              f"BUILD_MARKER_MISSING {proc.stdout!r}")
        check("apk=no" in proc.stdout and "host_only=yes" in proc.stdout,
              "BUILD_LABEL_MISSING")

        info = json.loads((output / "payload.json").read_text(encoding="utf-8"))
        check(info["schema"] == "loa-android-app-payload/v1", "INFO_SCHEMA")
        check(info["runtime_files"] == len(RUNTIME_FILES), "INFO_RUNTIME_COUNT")
        check(info["stage_manifest_sha256"] == sha256_bytes(manifest_bytes),
              "INFO_MANIFEST_SHA")
        check(set(info["native_libs"].keys()) == set(ARTIFACTS),
              "INFO_NATIVE_LIBS")
        asset_root = output / "assets/runtime"
        check((asset_root / "manifest.json").read_bytes() == manifest_bytes,
              "ASSET_MANIFEST_COPY")
        check(not (asset_root / "lib").exists(), "ASSET_CONTAINS_LIB")
        for rel, data in files.items():
            if rel.startswith("lib/"):
                dest = output / "jniLibs" / ABI / Path(rel).name
                check(dest.read_bytes() == data, f"LIB_CONTENT {rel}")
                check(stat_mode(dest) == 0o755, f"LIB_MODE {rel}")
            else:
                dest = asset_root / rel
                check(dest.read_bytes() == data, f"ASSET_CONTENT {rel}")
                check(stat_mode(dest) == 0o644, f"ASSET_MODE {rel}")
        check(stat_mode(asset_root / "manifest.json") == 0o644,
              "ASSET_MANIFEST_MODE")
        check(not list(tmp.glob("payload.tmp.*")), "TEMP_DIR_LEFT")

        proc = run_tool("--check", "--output", output)
        check(proc.returncode == 0,
              f"PAYLOAD_VERIFY_FAILED out={proc.stdout[-800:]!r} "
              f"err={proc.stderr[-800:]!r}")
        check("ANDROID_APP_PAYLOAD_VERIFY_PASS" in proc.stdout,
              f"VERIFY_MARKER_MISSING {proc.stdout!r}")

        before = tree_snapshot(output)
        proc = run_tool("--stage", stage, "--output", output)
        check(proc.returncode == 0, f"REBUILD_FAILED {proc.stdout[-800:]!r}")
        after = tree_snapshot(output)
        check(before == after, "REBUILD_NOT_DETERMINISTIC")

        missing_dir = tmp / "missing-stage"
        missing_dir.mkdir()
        fail_tool("STAGE_MANIFEST_MISSING", "--stage", missing_dir,
                  "--output", tmp / "out-missing")
        fail_tool("STAGE_DIRECTORY_INVALID", "--stage", tmp / "absent-stage",
                  "--output", tmp / "out-absent")

        bad_stage = tmp / "stage-bad-json"
        shutil.copytree(stage, bad_stage)
        (bad_stage / "manifest.json").write_text("{", encoding="utf-8")
        fail_tool("MANIFEST_INVALID", "--stage", bad_stage,
                  "--output", tmp / "out-bad-json")

        bad_stage = tmp / "stage-bad-schema"
        shutil.copytree(stage, bad_stage)
        raw = manifest_bytes.decode("utf-8").replace(
            "loa-android-runtime-stage/v1", "loa-android-runtime-stage/v2")
        (bad_stage / "manifest.json").write_text(raw, encoding="utf-8")
        fail_tool("MANIFEST_SCHEMA_INVALID", "--stage", bad_stage,
                  "--output", tmp / "out-bad-schema")

        bad_stage = tmp / "stage-bad-hash"
        shutil.copytree(stage, bad_stage)
        target = bad_stage / "share/mariadb/bootstrap.sql"
        raw = bytearray(target.read_bytes())
        raw[0] ^= 1
        target.write_bytes(bytes(raw))
        fail_tool("STAGE_HASH_MISMATCH", "--stage", bad_stage,
                  "--output", tmp / "out-bad-hash")

        bad_stage = tmp / "stage-extra"
        shutil.copytree(stage, bad_stage)
        (bad_stage / "share/mariadb/extra.txt").write_text("extra")
        fail_tool("STAGE_UNEXPECTED_FILES", "--stage", bad_stage,
                  "--output", tmp / "out-extra")

        bad_stage = tmp / "stage-missing-file"
        shutil.copytree(stage, bad_stage)
        (bad_stage / "templates/post-init.sql.in").unlink()
        fail_tool("STAGE_MISSING_FILES", "--stage", bad_stage,
                  "--output", tmp / "out-missing-file")

        bad_stage = tmp / "stage-symlink"
        shutil.copytree(stage, bad_stage)
        link = bad_stage / "licenses/COMPONENTS.txt"
        link.unlink()
        link.symlink_to(tmp / "outside")
        fail_tool("STAGE_SYMLINK", "--stage", bad_stage,
                  "--output", tmp / "out-symlink")

        bad_stage = tmp / "stage-required"
        shutil.copytree(stage, bad_stage)
        data = manifest_bytes.decode("utf-8").replace(
            "templates/post-init.sql.in", "templates/other.in")
        (bad_stage / "manifest.json").write_text(data, encoding="utf-8")
        fail_tool("MANIFEST_REQUIRED_FILE_MISSING", "--stage", bad_stage,
                  "--output", tmp / "out-required")

        bad_stage = tmp / "stage-artifacts"
        shutil.copytree(stage, bad_stage)
        data = manifest_bytes.decode("utf-8")
        start = data.index('"artifacts"')
        key = data.index('"mariadbd": {', start)
        data = data[:key] + '"mariadbdX": {' + data[key + len('"mariadbd": {'):]
        (bad_stage / "manifest.json").write_text(data, encoding="utf-8")
        fail_tool("MANIFEST_ARTIFACTS_INVALID", "--stage", bad_stage,
                  "--output", tmp / "out-artifacts")

        bad_stage = tmp / "stage-traversal"
        shutil.copytree(stage, bad_stage)
        data = manifest_bytes.decode("utf-8").replace(
            '"path": "sql/base/auth.sql"', '"path": "sql/../auth.sql"')
        (bad_stage / "manifest.json").write_text(data, encoding="utf-8")
        fail_tool("INVALID_PATH", "--stage", bad_stage,
                  "--output", tmp / "out-traversal")

        bad_stage = tmp / "stage-missing-provenance"
        shutil.copytree(stage, bad_stage)
        manifest = json.loads(
            (bad_stage / "manifest.json").read_text(encoding="utf-8"))
        manifest.pop("provenance", None)
        (bad_stage / "manifest.json").write_text(
            json.dumps(manifest, indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        fail_tool("MANIFEST_PROVENANCE_MISSING", "--stage", bad_stage,
                  "--output", tmp / "out-missing-provenance")

        bad_stage = tmp / "stage-stale-revision"
        shutil.copytree(stage, bad_stage)
        manifest = json.loads(
            (bad_stage / "manifest.json").read_text(encoding="utf-8"))
        manifest["provenance"]["source_revision"] = "0" * 40
        (bad_stage / "manifest.json").write_text(
            json.dumps(manifest, indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        fail_tool("STAGE_SOURCE_REVISION_STALE", "--stage", bad_stage,
                  "--output", tmp / "out-stale-revision")

        bad_stage = tmp / "stage-source-not-clean"
        shutil.copytree(stage, bad_stage)
        manifest = json.loads(
            (bad_stage / "manifest.json").read_text(encoding="utf-8"))
        manifest["provenance"]["source_clean"] = False
        (bad_stage / "manifest.json").write_text(
            json.dumps(manifest, indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        fail_tool("MANIFEST_PROVENANCE_SOURCE_NOT_CLEAN", "--stage", bad_stage,
                  "--output", tmp / "out-source-not-clean")

        bad_stage = tmp / "stage-account-seed"
        shutil.copytree(stage, bad_stage)
        rewrite_stage_file(
            bad_stage, "sql/base/auth.sql",
            b"INSERT INTO `account` VALUES (1, 'TEST');\n")
        fail_tool("STAGE_ACCOUNT_PROVISIONING", "--stage", bad_stage,
                  "--output", tmp / "out-account-seed")

        bad_stage = tmp / "stage-legacy-helper"
        shutil.copytree(stage, bad_stage)
        rewrite_stage_file(
            bad_stage, f"lib/{ABI}/libcompanion_db.so",
            b"elf-fixture:companion_db COMPANION_DB_ADMIN_OK")
        fail_tool("STAGE_LEGACY_ACCOUNT_HELPER", "--stage", bad_stage,
                  "--output", tmp / "out-legacy-helper")

        tampered = tmp / "payload-tampered-asset"
        shutil.copytree(output, tampered)
        target = tampered / "assets/runtime/share/mariadb/bootstrap.sql"
        raw = bytearray(target.read_bytes())
        raw[0] ^= 1
        target.write_bytes(bytes(raw))
        fail_tool("PAYLOAD_ASSET_HASH_MISMATCH", "--check",
                  "--output", tampered)

        tampered = tmp / "payload-tampered-lib"
        shutil.copytree(output, tampered)
        target = tampered / f"jniLibs/{ABI}/libmariadbd.so"
        raw = bytearray(target.read_bytes())
        raw[0] ^= 1
        target.write_bytes(bytes(raw))
        fail_tool("PAYLOAD_LIB_HASH_MISMATCH", "--check",
                  "--output", tampered)

        tampered = tmp / "payload-extra"
        shutil.copytree(output, tampered)
        (tampered / "assets/runtime/share/mariadb/extra.txt").write_text("x")
        fail_tool("PAYLOAD_ASSET_SET_MISMATCH", "--check",
                  "--output", tampered)

        tampered = tmp / "payload-missing-lib"
        shutil.copytree(output, tampered)
        (tampered / f"jniLibs/{ABI}/libmariadbd.so").unlink()
        fail_tool("PAYLOAD_LIB_SET_MISMATCH", "--check",
                  "--output", tampered)

        tampered = tmp / "payload-bad-info"
        shutil.copytree(output, tampered)
        payload_info = json.loads(
            (tampered / "payload.json").read_text(encoding="utf-8"))
        payload_info["runtime_files"] += 1
        (tampered / "payload.json").write_text(
            json.dumps(payload_info), encoding="utf-8")
        fail_tool("PAYLOAD_RUNTIME_COUNT_MISMATCH", "--check",
                  "--output", tampered)

        tampered = tmp / "payload-account-seed"
        shutil.copytree(output, tampered)
        rewrite_payload_asset(
            tampered, "sql/base/auth.sql",
            b"INSERT INTO `account_access` VALUES (1, 3, -1, NULL);\n")
        fail_tool("PAYLOAD_ACCOUNT_PROVISIONING", "--check",
                  "--output", tampered)

        tampered = tmp / "payload-legacy-helper"
        shutil.copytree(output, tampered)
        lib_path = tampered / f"jniLibs/{ABI}/libcompanion_db.so"
        lib_data = (lib_path.read_bytes() +
                    b" account-ensure-admin")
        lib_path.write_bytes(lib_data)
        manifest_path = tampered / "assets/runtime/manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        rel = f"lib/{ABI}/libcompanion_db.so"
        for item in manifest["files"]:
            if item["path"] == rel:
                item["size"] = len(lib_data)
                item["sha256"] = sha256_bytes(lib_data)
                break
        manifest["total_bytes"] = sum(
            item["size"] for item in manifest["files"])
        manifest["artifacts"]["companion_db"]["size"] = len(lib_data)
        manifest["artifacts"]["companion_db"]["sha256"] = sha256_bytes(
            lib_data)
        raw_manifest = (json.dumps(manifest, indent=2, sort_keys=True) +
                        "\n").encode("utf-8")
        manifest_path.write_bytes(raw_manifest)
        payload_info = json.loads(
            (tampered / "payload.json").read_text(encoding="utf-8"))
        payload_info["stage_manifest_sha256"] = sha256_bytes(raw_manifest)
        payload_info["runtime_bytes"] = sum(
            item["size"] for item in manifest["files"]
            if not item["path"].startswith("lib/"))
        payload_info["native_libs"]["companion_db"]["size"] = len(lib_data)
        payload_info["native_libs"]["companion_db"]["sha256"] = sha256_bytes(
            lib_data)
        (tampered / "payload.json").write_text(
            json.dumps(payload_info, indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        fail_tool("PAYLOAD_LEGACY_ACCOUNT_HELPER", "--check",
                  "--output", tampered)

    print("ANDROID_APP_PAYLOAD_CHECK_PASS host_only=yes synthetic=yes "
          "apk=no", flush=True)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except CheckFailure as exc:
        print(f"ANDROID_APP_PAYLOAD_CHECK_FAIL {exc}", flush=True)
        sys.exit(1)
