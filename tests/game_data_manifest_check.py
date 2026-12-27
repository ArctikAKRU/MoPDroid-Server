#!/usr/bin/env python3
"""Black-box checks for tools/game_data_manifest.py using synthetic fixtures."""

import fcntl
import hashlib
import importlib.util
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TOOL = REPO / "tools/game_data_manifest.py"
ROOTS = ("dbc", "maps", "vmaps", "mmaps", "cameras")


class TestFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise TestFailure(message)


def run_tool(*args):
    return subprocess.run(
        [sys.executable, str(TOOL), *args],
        capture_output=True,
        text=True,
        timeout=60,
    )


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def write_file(path, data):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return path


def write_dbc(path, magic=b"WDBC", count=2, field_count=1, record_size=4,
              string_block=0, trailing=b""):
    data = struct.pack("<4sIIII", magic, count, field_count, record_size, string_block)
    data += b"\0" * (count * record_size)
    data += b"\0" * string_block
    data += trailing
    return write_file(path, data)


def write_db2(path, magic=b"WDB2", count=1, field_count=1, record_size=4,
              string_block=0, build=18414, min_index=0, max_index=0, trailing=b""):
    data = struct.pack(
        "<4sIIIIIII", magic, count, field_count, record_size, string_block,
        0x12345678, build, 0,
    )
    if build > 12880:
        data += struct.pack("<IIII", min_index, max_index, 0, 0)
        if max_index != 0:
            data += b"\0" * ((max_index - min_index + 1) * 6)
    data += b"\0" * (count * record_size)
    data += b"\0" * string_block
    data += trailing
    return write_file(path, data)


def make_fixture(root):
    root = Path(root)
    for name in ROOTS:
        (root / name).mkdir(parents=True, exist_ok=True)
    write_db2(root / "dbc/enUS/Spell.db2")
    write_dbc(root / "dbc/Spell.dbc")
    write_file(root / "maps/0001_01_02.map", b"map-data-1")
    write_file(root / "maps/0001_01_03.map", b"map-data-2")
    write_file(root / "vmaps/0001_01_02.vmtree", b"vmtree-data")
    write_file(root / "vmaps/0001_02_01.vmtile", b"vmtile-data")
    write_file(root / "mmaps/0001_01_02.mmtile", b"mmtile-data")
    write_file(root / "cameras/cameras.001", b"camera-data")
    return root


def snapshot(root):
    result = {}
    for path in sorted(Path(root).rglob("*")):
        if path.is_file() and not path.is_symlink():
            st = path.stat()
            result[path.relative_to(root).as_posix()] = (
                st.st_size,
                sha256_file(path),
                st.st_mtime_ns,
            )
    return result


def content_snapshot(root):
    return {
        path: (size, digest)
        for path, (size, digest, _mtime) in snapshot(root).items()
        if path != ".loa-game-data-staged.json"
    }


def create_manifest(data_dir, output, build=18414, locale="enUS"):
    return run_tool(
        "create",
        "--data-dir", str(data_dir),
        "--output", str(output),
        "--build", str(build),
        "--locale", locale,
        "--generator-json", '{"source":"synthetic-fixture","tools":["test"]}',
    )


def load_json(path):
    return json.loads(Path(path).read_text())


def write_json(path, obj):
    Path(path).write_text(json.dumps(obj, indent=2, sort_keys=True) + "\n")


def expect_fail(result, marker, label):
    check(result.returncode != 0, f"{label}: expected failure got rc=0 stdout={result.stdout!r}")
    text = result.stdout + result.stderr
    check(marker in text, f"{label}: missing {marker!r} in {text!r}")


def main():
    tmp = Path(tempfile.mkdtemp(prefix="game-data-manifest.", dir="/tmp"))
    try:
        source = make_fixture(tmp / "source")
        before = snapshot(source)
        manifest_path = tmp / "manifest.json"
        created = create_manifest(source, manifest_path)
        check(created.returncode == 0, f"CREATE_FAILED {created.stdout!r} {created.stderr!r}")
        check("DATA_MANIFEST_CREATED files=8" in created.stdout, f"CREATE_MARKER {created.stdout!r}")
        manifest = load_json(manifest_path)
        check(manifest["schema"] == "loa-game-data-manifest/v1", "SCHEMA_FIELD")
        check(manifest["build"] == 18414, "BUILD_FIELD")
        check(manifest["locale"] == "enUS", "LOCALE_FIELD")
        check(manifest["roots"] == list(ROOTS), "ROOTS_FIELD")
        expected_counts = {"dbc": 2, "maps": 2, "vmaps": 2, "mmaps": 1, "cameras": 1}
        check(manifest["coverage"] == expected_counts, f"COVERAGE {manifest['coverage']}")
        paths = [entry["path"] for entry in manifest["files"]]
        check(paths == sorted(paths), "FILES_SORTED")
        for entry in manifest["files"]:
            path = source / entry["path"]
            check(entry["size"] == path.stat().st_size, f"SIZE_FIELD {entry['path']}")
            check(entry["sha256"] == sha256_file(path), f"SHA_FIELD {entry['path']}")
        check(snapshot(source) == before, "SOURCE_CHANGED_BY_CREATE")
        generator_file = tmp / "generator.json"
        write_json(generator_file, {"source": "synthetic-file-fixture", "tools": ["test"]})
        manifest_file_path = tmp / "manifest-from-generator-file.json"
        created_from_file = run_tool(
            "create",
            "--data-dir", str(source),
            "--output", str(manifest_file_path),
            "--build", "18414",
            "--locale", "enUS",
            "--generator-file", str(generator_file),
        )
        check(created_from_file.returncode == 0, f"CREATE_GENERATOR_FILE_FAILED {created_from_file.stderr!r}")
        manifest_from_file = load_json(manifest_file_path)
        check(manifest_from_file["generator"] == {"source": "synthetic-file-fixture", "tools": ["test"]},
              "GENERATOR_FILE_PROVENANCE")
        check(manifest_from_file["files"] == manifest["files"], "GENERATOR_FILE_FILES_DIFFER")
        print("ASSERT_OK: CREATE_MANIFEST_AND_SOURCE_READONLY")

        verified = run_tool("verify", "--manifest", str(manifest_path), "--root", str(source))
        check(verified.returncode == 0, f"VERIFY_FAILED {verified.stdout!r} {verified.stderr!r}")
        check("DATA_MANIFEST_VERIFY_PASS files=8" in verified.stdout, "VERIFY_MARKER")
        print("ASSERT_OK: VERIFY_HAPPY_PATH")

        original_map = (source / "maps/0001_01_02.map").read_bytes()
        write_file(source / "maps/0001_01_02.map", b"corrupt")
        corrupt_verify = run_tool("verify", "--manifest", str(manifest_path), "--root", str(source))
        expect_fail(corrupt_verify, "DATA_MANIFEST_VERIFY_FAIL", "VERIFY_CORRUPT")
        write_file(source / "maps/0001_01_02.map", original_map)
        print("ASSERT_OK: VERIFY_REJECTS_CORRUPT_FILE")

        target = tmp / "target"
        state = tmp / "stage.state.jsonl"
        staged = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(target),
            "--state", str(state),
        )
        check(staged.returncode == 0, f"STAGE_FAILED {staged.stdout!r} {staged.stderr!r}")
        check("DATA_STAGE_PASS files=8 reused=0 copied=8" in staged.stdout, f"STAGE_MARKER {staged.stdout!r}")
        target_verify = run_tool("verify", "--manifest", str(manifest_path), "--root", str(target))
        check(target_verify.returncode == 0, f"TARGET_VERIFY_FAILED {target_verify.stderr!r}")
        marker = target / ".loa-game-data-staged.json"
        check(marker.is_file(), "STAGE_MARKER_MISSING")
        marker_obj = load_json(marker)
        check(marker_obj["schema"] == "loa-game-data-staged/v1", "STAGE_MARKER_SCHEMA")
        check(marker_obj["files"] == 8 and marker_obj["build"] == 18414, "STAGE_MARKER_FIELDS")
        check(content_snapshot(target) == content_snapshot(source), "TARGET_BYTES_DIFFER")
        require_verify = run_tool(
            "verify", "--manifest", str(manifest_path), "--root", str(target),
            "--require-marker",
        )
        check(require_verify.returncode == 0, f"REQUIRE_MARKER_FAILED {require_verify.stderr!r}")
        marker.unlink()
        missing_marker = run_tool(
            "verify", "--manifest", str(manifest_path), "--root", str(target),
            "--require-marker",
        )
        expect_fail(missing_marker, "MISSING_MARKER", "VERIFY_REQUIRE_MISSING_MARKER")
        write_file(marker, b"not-json")
        bad_marker = run_tool("verify", "--manifest", str(manifest_path), "--root", str(target))
        expect_fail(bad_marker, "INVALID_MARKER", "VERIFY_INVALID_MARKER")
        print("ASSERT_OK: STAGE_COMPLETION_MARKER")
        state_lines = state.read_text().splitlines()
        check(len(state_lines) == 1 + 8, f"STATE_LINE_COUNT {len(state_lines)}")
        header = json.loads(state_lines[0])
        check(header["schema"] == "loa-game-data-stage-state/v1", "STATE_HEADER_SCHEMA")
        check(header["build"] == 18414 and header["locale"] == "enUS", "STATE_HEADER_METADATA")
        for line in state_lines[1:]:
            record = json.loads(line)
            check(record["path"] in paths, f"STATE_UNKNOWN_PATH {record['path']}")
        print("ASSERT_OK: STAGE_AND_STATE_CHECKPOINT")

        inode_before = {p: (target / p).stat().st_ino for p in paths}
        mtime_before = {p: (target / p).stat().st_mtime_ns for p in paths}
        repeat = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(target),
            "--state", str(state),
        )
        check(repeat.returncode == 0, f"REPEAT_STAGE_FAILED {repeat.stdout!r} {repeat.stderr!r}")
        check("DATA_STAGE_PASS files=8 reused=8 copied=0" in repeat.stdout, f"REPEAT_MARKER {repeat.stdout!r}")
        check({p: (target / p).stat().st_ino for p in paths} == inode_before, "REUSED_FILE_REWRITTEN")
        check({p: (target / p).stat().st_mtime_ns for p in paths} == mtime_before, "REUSED_FILE_MTIME_CHANGED")
        check(len(state.read_text().splitlines()) == 1 + 8, "STATE_DUPLICATED_RECORDS")
        check(load_json(marker)["schema"] == "loa-game-data-staged/v1", "MARKER_NOT_REWRITTEN")
        print("ASSERT_OK: REPEAT_STAGE_REUSES_WITHOUT_REWRITE")

        state_lines = state.read_text().splitlines(keepends=True)
        state.write_text(state_lines[0] + '{"broken":\n' + "".join(state_lines[1:]))
        corrupt_state_rerun = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(target),
            "--state", str(state),
        )
        check(corrupt_state_rerun.returncode == 0,
              f"CORRUPT_STATE_RERUN_FAILED {corrupt_state_rerun.stderr!r}")
        check("reused=8 copied=0" in corrupt_state_rerun.stdout, "CORRUPT_STATE_RERUN_MARKER")
        rewritten_state = state.read_text().splitlines()
        check(len(rewritten_state) == 1 + 8, f"CORRUPT_STATE_NOT_RESET {len(rewritten_state)}")
        for line in rewritten_state:
            json.loads(line)
        print("ASSERT_OK: CORRUPT_MIDDLE_STATE_RESETS_CLEANLY")

        write_file(target / "maps/0001_01_02.map", b"corrupt-target")
        (target / "vmaps/0001_02_01.vmtile").unlink()
        untouched_inode = (target / "cameras/cameras.001").stat().st_ino
        repaired = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(target),
            "--state", str(state),
        )
        check(repaired.returncode == 0, f"REPAIR_STAGE_FAILED {repaired.stdout!r} {repaired.stderr!r}")
        check("DATA_STAGE_PASS files=8 reused=6 copied=2" in repaired.stdout, f"REPAIR_MARKER {repaired.stdout!r}")
        check(content_snapshot(target) == content_snapshot(source), "REPAIR_CONTENT_MISMATCH")
        check((target / "cameras/cameras.001").stat().st_ino == untouched_inode, "UNTOUCHED_FILE_REWRITTEN")
        target_verify = run_tool("verify", "--manifest", str(manifest_path), "--root", str(target))
        check(target_verify.returncode == 0, "REPAIR_VERIFY_FAILED")
        print("ASSERT_OK: CORRUPT_AND_MISSING_UNITS_REPAIRED")

        partial = tmp / "partial"
        write_file(partial / "maps/0001_01_02.map", original_map)
        partial_state = tmp / "partial.state.jsonl"
        resumed = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(partial),
            "--state", str(partial_state),
        )
        check(resumed.returncode == 0, f"RESUME_STAGE_FAILED {resumed.stdout!r} {resumed.stderr!r}")
        check("DATA_STAGE_PASS files=8 reused=1 copied=7" in resumed.stdout, f"RESUME_MARKER {resumed.stdout!r}")
        check(content_snapshot(partial) == content_snapshot(source), "RESUME_CONTENT_MISMATCH")
        with partial_state.open("a", encoding="utf-8") as handle:
            handle.write('{"path":"maps/truncated')
        rerun_truncated = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(partial),
            "--state", str(partial_state),
        )
        check(rerun_truncated.returncode == 0, f"TRUNCATED_STATE_RERUN_FAILED {rerun_truncated.stderr!r}")
        check("reused=8 copied=0" in rerun_truncated.stdout, f"TRUNCATED_STATE_MARKER {rerun_truncated.stdout!r}")
        stale_temp = partial / "maps/.loa-stage-tmp-stale"
        write_file(stale_temp, b"leftover")
        cleanup_rerun = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(partial),
            "--state", str(partial_state),
        )
        check(cleanup_rerun.returncode == 0, f"STALE_TEMP_CLEANUP_FAILED {cleanup_rerun.stderr!r}")
        check("reused=8 copied=0" in cleanup_rerun.stdout, "STALE_TEMP_CLEANUP_MARKER")
        check(not stale_temp.exists(), "STALE_TEMP_NOT_REMOVED")
        print("ASSERT_OK: PARTIAL_STAGE_RESUME_AND_TRUNCATED_STATE")

        kill_source = make_fixture(tmp / "kill-source")
        big_map = kill_source / "maps/0002_00_00.map"
        block = b"x" * (1024 * 1024)
        with big_map.open("wb") as handle:
            for _ in range(96):
                handle.write(block)
        kill_manifest = tmp / "kill-manifest.json"
        kill_created = create_manifest(kill_source, kill_manifest)
        check(kill_created.returncode == 0, "KILL_STAGE_FIXTURE_CREATE_FAILED")
        kill_target = tmp / "kill-target"
        write_file(kill_target / "cameras/cameras.001", b"camera-data")
        kill_state = tmp / "kill.state.jsonl"
        kill_before = (kill_target / "cameras/cameras.001").stat().st_ino
        kill_proc = subprocess.Popen(
            [sys.executable, str(TOOL), "stage", "--manifest", str(kill_manifest),
             "--source", str(kill_source), "--target", str(kill_target),
             "--state", str(kill_state)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        caught = False
        deadline = time.monotonic() + 10
        try:
            while time.monotonic() < deadline and kill_proc.poll() is None:
                try:
                    for entry in os.scandir(kill_target / "maps"):
                        if entry.name.startswith(".loa-stage-tmp-"):
                            caught = True
                            break
                except FileNotFoundError:
                    pass
                if caught:
                    break
                time.sleep(0.001)
            check(caught, "KILL_STAGE_TEMP_NOT_OBSERVED")
            check(kill_proc.poll() is None, "KILL_STAGE_FINISHED_TOO_FAST")
            kill_proc.kill()
            kill_rc = kill_proc.wait(timeout=5)
            check(kill_rc == -9, f"KILL_STAGE_RC {kill_rc}")
        finally:
            if kill_proc.poll() is None:
                kill_proc.kill()
                kill_proc.wait(timeout=5)
        check(not (kill_target / ".loa-game-data-staged.json").exists(),
              "KILL_STAGE_MARKER_PRESENT")
        kill_resume = run_tool(
            "stage", "--manifest", str(kill_manifest), "--source", str(kill_source),
            "--target", str(kill_target), "--state", str(kill_state))
        check(kill_resume.returncode == 0 and "DATA_STAGE_PASS" in kill_resume.stdout,
              f"KILL_STAGE_RESUME_FAILED {kill_resume.stdout!r} {kill_resume.stderr!r}")
        check((kill_target / "cameras/cameras.001").stat().st_ino == kill_before,
              "KILL_STAGE_REWROTE_VALID_FILE")
        kill_verify = run_tool(
            "verify", "--manifest", str(kill_manifest), "--root", str(kill_target),
            "--require-marker")
        check(kill_verify.returncode == 0 and "DATA_MANIFEST_VERIFY_PASS" in kill_verify.stdout,
              f"KILL_STAGE_VERIFY_FAILED {kill_verify.stderr!r}")
        leftovers = [p for p in kill_target.rglob(".loa-stage-tmp-*")]
        check(not leftovers, f"KILL_STAGE_TEMP_LEFTOVER {leftovers}")
        print("ASSERT_OK: REAL_SIGKILL_STAGE_RECOVERY")

        manifest2_path = tmp / "manifest2.json"
        manifest2 = json.loads(manifest_path.read_text())
        manifest2["generator"] = {"source": "synthetic-fixture-v2"}
        write_json(manifest2_path, manifest2)
        inode_before_upgrade = {p: (target / p).stat().st_ino for p in paths}
        upgraded = run_tool(
            "stage",
            "--manifest", str(manifest2_path),
            "--source", str(source),
            "--target", str(target),
            "--state", str(state),
        )
        check(upgraded.returncode == 0, f"MANIFEST_CHANGE_STAGE_FAILED {upgraded.stdout!r} {upgraded.stderr!r}")
        check("reused=8 copied=0" in upgraded.stdout, f"MANIFEST_CHANGE_MARKER {upgraded.stdout!r}")
        check({p: (target / p).stat().st_ino for p in paths} == inode_before_upgrade, "MANIFEST_CHANGE_REWROTE_DATA")
        new_header = json.loads(state.read_text().splitlines()[0])
        check(new_header["manifest_sha256"] != header["manifest_sha256"], "STATE_HEADER_DID_NOT_CHANGE")
        print("ASSERT_OK: MANIFEST_CHANGE_REUSES_VALID_FILES_AND_RESETS_STATE")

        extra_target = tmp / "extra-target"
        extra_state = tmp / "extra.state.jsonl"
        extra_staged = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(extra_target),
            "--state", str(extra_state),
        )
        check(extra_staged.returncode == 0, f"EXTRA_TARGET_SETUP_FAILED {extra_staged.stderr!r}")
        extra_file = extra_target / "maps/extra.map"
        write_file(extra_file, b"unexpected")
        extra_verify = run_tool("verify", "--manifest", str(manifest_path), "--root", str(extra_target))
        expect_fail(extra_verify, "UNEXPECTED_FILE", "VERIFY_EXTRA_TARGET_FILE")
        extra_stage = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(extra_target),
            "--state", str(extra_state),
        )
        expect_fail(extra_stage, "UNEXPECTED_FILE", "STAGE_EXTRA_TARGET_FILE")
        extra_file.unlink()
        extra_restage = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(extra_target),
            "--state", str(extra_state),
        )
        check(extra_restage.returncode == 0, f"EXTRA_TARGET_RESTAGE_FAILED {extra_restage.stderr!r}")
        print("ASSERT_OK: EXTRA_TARGET_FILE_REJECTION")

        base_manifest = load_json(manifest_path)
        unsafe_cases = []
        case = json.loads(json.dumps(base_manifest))
        case["files"][0]["path"] = "../escape.map"
        unsafe_cases.append(("traversal", case))
        case = json.loads(json.dumps(base_manifest))
        case["files"][0]["path"] = "/tmp/escape.map"
        unsafe_cases.append(("absolute", case))
        case = json.loads(json.dumps(base_manifest))
        case["files"][0]["path"] = "maps\\escape.map"
        unsafe_cases.append(("backslash", case))
        case = json.loads(json.dumps(base_manifest))
        case["files"][0]["path"] = "other/escape.map"
        unsafe_cases.append(("root", case))
        case = json.loads(json.dumps(base_manifest))
        case["files"][1]["path"] = case["files"][0]["path"]
        unsafe_cases.append(("duplicate", case))
        case = json.loads(json.dumps(base_manifest))
        case["files"][1]["path"] = "dbc/Spell.DBC"
        case["files"][2]["path"] = "dbc/Spell.dbc"
        unsafe_cases.append(("case_collision", case))
        case = json.loads(json.dumps(base_manifest))
        case["files"][1]["path"] = "dbc/e\u0301.dbc"
        case["files"][2]["path"] = "dbc/\u00e9.dbc"
        unsafe_cases.append(("unicode_collision", case))
        case = json.loads(json.dumps(base_manifest))
        case["schema"] = "loa-game-data-manifest/v2"
        unsafe_cases.append(("schema", case))
        case = json.loads(json.dumps(base_manifest))
        case["build"] = 12345
        unsafe_cases.append(("build", case))
        case = json.loads(json.dumps(base_manifest))
        case["locale"] = "english"
        unsafe_cases.append(("locale", case))
        case = json.loads(json.dumps(base_manifest))
        case["coverage"]["maps"] += 1
        unsafe_cases.append(("coverage", case))
        case = json.loads(json.dumps(base_manifest))
        case["unexpected"] = True
        unsafe_cases.append(("unknown_key", case))
        for label, obj in unsafe_cases:
            bad_path = tmp / f"bad-{label}.json"
            write_json(bad_path, obj)
            result = run_tool("verify", "--manifest", str(bad_path), "--root", str(source))
            expect_fail(result, "DATA_MANIFEST_VERIFY_FAIL", f"UNSAFE_{label}")
            escaped = tmp.parent / "escape.map"
            check(not escaped.exists(), f"UNSAFE_{label}_ESCAPED_PATH")
        print("ASSERT_OK: MANIFEST_SCHEMA_PATH_CORRUPTION_REJECTION")

        sym_source = make_fixture(tmp / "sym-source")
        sym_manifest = tmp / "sym-manifest.json"
        created = create_manifest(sym_source, sym_manifest)
        check(created.returncode == 0, "SYM_FIXTURE_CREATE_FAILED")
        link_path = sym_source / "maps/0001_01_02.map"
        link_path.unlink()
        os.symlink("../cameras/cameras.001", link_path)
        sym_verify = run_tool("verify", "--manifest", str(sym_manifest), "--root", str(sym_source))
        expect_fail(sym_verify, "DATA_MANIFEST_VERIFY_FAIL", "VERIFY_SYMLINK")

        sym_target = tmp / "sym-target"
        outside = tmp / "outside"
        outside.mkdir()
        sym_target.mkdir()
        os.symlink(str(outside), sym_target / "maps")
        sym_stage = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(sym_target),
            "--state", str(tmp / "sym-stage.state"),
        )
        expect_fail(sym_stage, "DATA_STAGE_FAIL", "STAGE_TARGET_SYMLINK")
        check(not any(outside.iterdir()), "STAGE_FOLLOWED_TARGET_SYMLINK")
        sym_inside = tmp / "sym-inside"
        os.makedirs(sym_inside / "maps", exist_ok=True)
        os.symlink(str(outside), sym_inside / "maps/0001_01_02.map")
        sym_stage2 = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(sym_inside),
            "--state", str(tmp / "sym-inside.state"),
        )
        expect_fail(sym_stage2, "DATA_STAGE_FAIL", "STAGE_TARGET_FILE_SYMLINK")
        check(not any(outside.iterdir()), "STAGE_REPLACED_SYMLINK_OUTSIDE")
        sym_root_target = tmp / "sym-root-target"
        os.symlink(str(outside), sym_root_target)
        sym_root_stage = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(sym_root_target),
            "--state", str(tmp / "sym-root.state"),
        )
        expect_fail(sym_root_stage, "DATA_STAGE_FAIL", "STAGE_TARGET_ROOT_SYMLINK")
        check(not any(outside.iterdir()), "STAGE_FOLLOWED_TARGET_ROOT_SYMLINK")
        print("ASSERT_OK: SYMLINK_REJECTION_SOURCE_AND_TARGET")

        inside_state_target = tmp / "inside-state-target"
        inside_state_source = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(inside_state_target),
            "--state", str(source / "stage.state.jsonl"),
        )
        expect_fail(inside_state_source, "STATE_INSIDE_TREE", "STAGE_STATE_INSIDE_SOURCE")
        check(not (source / "stage.state.jsonl").exists(), "STAGE_CREATED_STATE_IN_SOURCE")
        inside_state_target2 = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(inside_state_target),
            "--state", str(inside_state_target / "stage.state.jsonl"),
        )
        expect_fail(inside_state_target2, "STATE_INSIDE_TREE", "STAGE_STATE_INSIDE_TARGET")
        nested_target = source / "nested-target"
        overlap_stage = run_tool(
            "stage",
            "--manifest", str(manifest_path),
            "--source", str(source),
            "--target", str(nested_target),
            "--state", str(tmp / "overlap.state.jsonl"),
        )
        expect_fail(overlap_stage, "OVERLAPPING_TREES", "STAGE_OVERLAPPING_TREES")
        check(not nested_target.exists(), "STAGE_CREATED_OVERLAPPING_TARGET")
        print("ASSERT_OK: STATE_PLACEMENT_AND_TREE_OVERLAP_REJECTION")

        lock_target = tmp / "lock-target"
        lock_state = tmp / "lock.state.jsonl"
        lock_path = Path(str(lock_state) + ".lock")
        lock_path.parent.mkdir(parents=True, exist_ok=True)
        lock_fd = os.open(lock_path, os.O_RDWR | os.O_CREAT, 0o600)
        try:
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            locked_stage = run_tool(
                "stage",
                "--manifest", str(manifest_path),
                "--source", str(source),
                "--target", str(lock_target),
                "--state", str(lock_state),
            )
            expect_fail(locked_stage, "STAGE_LOCKED", "STAGE_CONCURRENT_LOCK")
        finally:
            fcntl.flock(lock_fd, fcntl.LOCK_UN)
            os.close(lock_fd)
        print("ASSERT_OK: STAGE_LOCK_CONTENTION_REJECTION")

        fifo_source = make_fixture(tmp / "fifo-source")
        os.mkfifo(fifo_source / "maps/fifo.map")
        fifo_create = create_manifest(fifo_source, tmp / "fifo-manifest.json")
        expect_fail(fifo_create, "DATA_MANIFEST_CREATE_FAIL", "CREATE_FIFO_SOURCE")
        check("UNSUPPORTED_FILE" in fifo_create.stderr, f"CREATE_FIFO_REASON {fifo_create.stderr!r}")
        print("ASSERT_OK: NON_REGULAR_SOURCE_REJECTION")

        corrupt_source = make_fixture(tmp / "corrupt-source")
        corrupt_manifest = tmp / "corrupt-manifest.json"
        created = create_manifest(corrupt_source, corrupt_manifest)
        check(created.returncode == 0, "CORRUPT_FIXTURE_CREATE_FAILED")
        write_file(corrupt_source / "mmaps/0001_01_02.mmtile", b"changed-after-manifest")
        corrupt_target = tmp / "corrupt-target"
        corrupt_stage = run_tool(
            "stage",
            "--manifest", str(corrupt_manifest),
            "--source", str(corrupt_source),
            "--target", str(corrupt_target),
            "--state", str(tmp / "corrupt-stage.state"),
        )
        expect_fail(corrupt_stage, "DATA_STAGE_FAIL", "STAGE_CORRUPT_SOURCE")
        check(not corrupt_target.exists(), "STAGE_TOUCHED_TARGET_ON_CORRUPT_SOURCE")
        print("ASSERT_OK: STAGE_REJECTS_CORRUPT_SOURCE_WITHOUT_TARGET_WRITES")

        spec = importlib.util.spec_from_file_location("game_data_manifest_under_test", TOOL)
        manifest_module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(manifest_module)
        space_target = tmp / "space-target"
        space_state = tmp / "space.state.jsonl"
        original_space = manifest_module._available_space_bytes
        try:
            manifest_module._available_space_bytes = lambda path: 0
            try:
                manifest_module.stage_data(
                    load_json(manifest_path), str(source), str(space_target), str(space_state))
            except manifest_module.ManifestError as exc:
                check("INSUFFICIENT_SPACE" in str(exc), f"SPACE_CHECK_WRONG_ERROR {exc}")
            else:
                raise TestFailure("SPACE_CHECK_DID_NOT_FAIL")
            check(not space_target.exists(), "SPACE_TARGET_CREATED_ON_FAILURE")
            check(not space_state.exists(), "SPACE_STATE_CREATED_ON_FAILURE")
            manifest_module.stage_data(
                load_json(manifest_path), str(source), str(target), str(state))
        finally:
            manifest_module._available_space_bytes = original_space
        print("ASSERT_OK: FREE_SPACE_PRECHECK_AND_REUSE_ACCOUNTING")

        bad_dbc = make_fixture(tmp / "bad-dbc")
        write_dbc(bad_dbc / "dbc/Spell.dbc", magic=b"NOPE")
        bad_create = create_manifest(bad_dbc, tmp / "bad-dbc-manifest.json")
        expect_fail(bad_create, "DATA_MANIFEST_CREATE_FAIL", "CREATE_BAD_DBC")
        check("BAD_DBC_MAGIC" in bad_create.stderr, f"CREATE_BAD_DBC_MAGIC {bad_create.stderr!r}")
        bad_db2 = make_fixture(tmp / "bad-db2")
        write_db2(bad_db2 / "dbc/enUS/Spell.db2", magic=b"NOPE")
        bad_db2_create = create_manifest(bad_db2, tmp / "bad-db2-manifest.json")
        expect_fail(bad_db2_create, "DATA_MANIFEST_CREATE_FAIL", "CREATE_BAD_DB2")
        check("BAD_DB2_MAGIC" in bad_db2_create.stderr, f"CREATE_BAD_DB2_MAGIC {bad_db2_create.stderr!r}")
        malformed_bytes = struct.pack("<4sIIII", b"WDBC", 2, 1, 4, 0) + b"\0" * 4
        write_file(source / "maps/0001_01_02.map", original_map)
        malformed = tmp / "malformed"
        for name in ROOTS:
            (malformed / name).mkdir(parents=True)
        write_file(malformed / "dbc/Bad.dbc", malformed_bytes)
        malformed_manifest = {
            "schema": "loa-game-data-manifest/v1",
            "build": 18414,
            "locale": "enUS",
            "generator": {"source": "synthetic-malformed"},
            "roots": list(ROOTS),
            "coverage": {"dbc": 1, "maps": 0, "vmaps": 0, "mmaps": 0, "cameras": 0},
            "files": [{
                "path": "dbc/Bad.dbc",
                "size": len(malformed_bytes),
                "sha256": sha256_bytes(malformed_bytes),
            }],
        }
        malformed_path = tmp / "malformed.json"
        write_json(malformed_path, malformed_manifest)
        malformed_verify = run_tool("verify", "--manifest", str(malformed_path), "--root", str(malformed))
        expect_fail(malformed_verify, "DATA_MANIFEST_VERIFY_FAIL", "VERIFY_MALFORMED_DBC")
        check("TRUNCATED_DBC" in malformed_verify.stderr, f"VERIFY_MALFORMED_DBC_REASON {malformed_verify.stderr!r}")
        trailing_dbc = make_fixture(tmp / "trailing-dbc")
        write_dbc(trailing_dbc / "dbc/Spell.dbc", trailing=b"x")
        trailing_dbc_create = create_manifest(trailing_dbc, tmp / "trailing-dbc.json")
        expect_fail(trailing_dbc_create, "DATA_MANIFEST_CREATE_FAIL", "CREATE_TRAILING_DBC")
        check("TRAILING_DBC" in trailing_dbc_create.stderr, f"CREATE_TRAILING_DBC_REASON {trailing_dbc_create.stderr!r}")
        trailing_db2 = make_fixture(tmp / "trailing-db2")
        write_db2(trailing_db2 / "dbc/enUS/Spell.db2", trailing=b"x")
        trailing_db2_create = create_manifest(trailing_db2, tmp / "trailing-db2.json")
        expect_fail(trailing_db2_create, "DATA_MANIFEST_CREATE_FAIL", "CREATE_TRAILING_DB2")
        check("TRAILING_DB2" in trailing_db2_create.stderr, f"CREATE_TRAILING_DB2_REASON {trailing_db2_create.stderr!r}")
        placeholder_source = make_fixture(tmp / "placeholder-source")
        write_file(placeholder_source / "maps/0860_29_25.map", b"\0" * 256)
        placeholder_create = create_manifest(placeholder_source, tmp / "placeholder.json")
        expect_fail(placeholder_create, "DATA_MANIFEST_CREATE_FAIL", "CREATE_PLACEHOLDER_MAP")
        check("PLACEHOLDER_MAP_REJECTED" in placeholder_create.stderr,
              f"CREATE_PLACEHOLDER_REASON {placeholder_create.stderr!r}")
        zero_dbc_source = make_fixture(tmp / "zero-dbc-source")
        write_file(zero_dbc_source / "dbc/Empty.dbc", b"")
        zero_dbc_manifest = tmp / "zero-dbc.json"
        zero_dbc_create = create_manifest(zero_dbc_source, zero_dbc_manifest)
        check(zero_dbc_create.returncode == 0, f"CREATE_ZERO_DBC_FAILED {zero_dbc_create.stderr!r}")
        zero_dbc_verify = run_tool(
            "verify", "--manifest", str(zero_dbc_manifest), "--root", str(zero_dbc_source))
        check(zero_dbc_verify.returncode == 0, f"VERIFY_ZERO_DBC_FAILED {zero_dbc_verify.stderr!r}")
        zero_dbc_target = tmp / "zero-dbc-target"
        zero_dbc_stage = run_tool(
            "stage",
            "--manifest", str(zero_dbc_manifest),
            "--source", str(zero_dbc_source),
            "--target", str(zero_dbc_target),
            "--state", str(tmp / "zero-dbc.state.jsonl"),
        )
        check(zero_dbc_stage.returncode == 0, f"STAGE_ZERO_DBC_FAILED {zero_dbc_stage.stderr!r}")
        check((zero_dbc_target / "dbc/Empty.dbc").stat().st_size == 0, "ZERO_DBC_NOT_PRESERVED")
        zero_map_source = make_fixture(tmp / "zero-map-source")
        write_file(zero_map_source / "maps/empty.map", b"")
        zero_map_create = create_manifest(zero_map_source, tmp / "zero-map.json")
        expect_fail(zero_map_create, "DATA_MANIFEST_CREATE_FAIL", "CREATE_ZERO_MAP")
        check("ZERO_SIZE" in zero_map_create.stderr, f"CREATE_ZERO_MAP_REASON {zero_map_create.stderr!r}")
        print("ASSERT_OK: DBC_DB2_FORMAT_REJECTION")

        missing_root = make_fixture(tmp / "missing-root")
        shutil.rmtree(missing_root / "cameras")
        missing_create = create_manifest(missing_root, tmp / "missing-root.json")
        expect_fail(missing_create, "DATA_MANIFEST_CREATE_FAIL", "CREATE_MISSING_ROOT")
        check("MISSING_ROOT" in missing_create.stderr, f"CREATE_MISSING_ROOT_REASON {missing_create.stderr!r}")
        print("ASSERT_OK: REQUIRED_ROOT_REJECTION")

        print("GAME_DATA_MANIFEST_PASS")
        return 0
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except TestFailure as exc:
        print(f"ASSERT_FAIL: {exc}")
        sys.exit(1)
