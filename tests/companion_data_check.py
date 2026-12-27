#!/usr/bin/env python3
"""Host-side checks for the native companion game-data staging helper.

Exercises the shared manifest validation code and resumable atomic staged
import against synthetic build-18414 fixtures. This is host functional
evidence only; it does not execute Android binaries or prove device behavior.
"""
import argparse
import fcntl
import hashlib
import importlib.util
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SOURCE = REPO / "contrib/android/companion/companion_data.cpp"
HEADER = REPO / "contrib/android/companion/companion_game_data.hpp"
MANIFEST_TOOL = REPO / "tools/game_data_manifest.py"
TERRAIN_TOOL = REPO / "tools/terrain_coverage_check.py"


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def emit(text):
    print(text, flush=True)


def run_capture(cmd, timeout=60, env=None):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout,
                              env=env)
    except subprocess.TimeoutExpired as exc:
        raise CheckFailure(f"COMMAND_TIMEOUT {cmd}") from exc


def load_module(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def compile_helper(output):
    compiler = shutil.which("g++") or shutil.which("c++")
    check(compiler is not None, "NO_CXX_COMPILER")
    proc = run_capture([
        compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
        "-DLOA_COMPANION_DATA_TEST_HOOK",
        "-I", str(SOURCE.parent), "-o", str(output), str(SOURCE),
    ], timeout=120)
    check(proc.returncode == 0, f"HOST_COMPILE_FAILED: {proc.stderr[-800:]}")


def valid_map_bytes(build=18414):
    return struct.pack("<4s10I", b"MAPS", 10, build, 0, 0, 0, 0, 0, 0, 0, 0)


def make_source(root, manifest_module, locale="enUS", placeholder=False):
    source = root / "source"
    for name in ("dbc", "maps", "vmaps", "mmaps", "cameras"):
        (source / name).mkdir(parents=True, exist_ok=True)
    (source / "dbc/sample.dbc").write_bytes(struct.pack("<4sIIII", b"WDBC", 0, 1, 4, 0))
    (source / "maps/0001_01_01.map").write_bytes(
        b"\0" * 256 if placeholder else valid_map_bytes())
    (source / "vmaps/0001_01_01.vmtile").write_bytes(b"vmap-data")
    (source / "mmaps/0001_01_01.mmtile").write_bytes(b"mmap-data")
    (source / "cameras/0001.cam").write_bytes(b"camera-data")
    if not placeholder:
        inventory = root / "inventory.json"
        inventory.write_text(json.dumps({
            "schema": "loa-terrain-expected/v1",
            "tiles": ["maps/0001_01_01.map"],
        }, indent=2) + "\n", encoding="utf-8")
        proc = run_capture([
            sys.executable, str(TERRAIN_TOOL), "--root", str(source),
            "--inventory", str(inventory),
            "--output", str(source / "dbc/terrain-coverage.json"),
        ], timeout=60)
        check(proc.returncode == 0, f"TERRAIN_FIXTURE_FAILED {proc.stderr!r}")
    manifest = manifest_module.create_manifest(
        source, 18414, locale, {"source": "synthetic-fixture"})
    manifest_path = root / "manifest.json"
    manifest_path.write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    manifest_path.chmod(0o600)
    return source, manifest_path, manifest


def run_helper(binary, args, expected_rc=0, env=None):
    proc = run_capture([str(binary)] + list(args), timeout=60, env=env)
    check(proc.returncode == expected_rc,
          f"RC expected={expected_rc} got={proc.returncode} code={proc.stderr!r}")
    return proc


def expect_code(binary, args, code, env=None):
    proc = run_helper(binary, args, expected_rc=1, env=env)
    check(f"code={code}" in proc.stderr,
          f"WRONG_CODE expected={code} stderr={proc.stderr!r}")
    return proc


def verify_target_hashes(target, manifest):
    for entry in manifest["files"]:
        path = target / entry["path"]
        check(path.is_file() and not path.is_symlink(), f"MISSING_FILE {entry['path']}")
        data = path.read_bytes()
        check(len(data) == entry["size"], f"SIZE_MISMATCH {entry['path']}")
        check(hashlib.sha256(data).hexdigest() == entry["sha256"],
              f"HASH_MISMATCH {entry['path']}")


LIVE = "game-data"
SCRATCH = ".companion-staging-preflight"
CRASH_POINTS = ("publish_after_pending", "publish_after_retire",
                "publish_after_switch", "publish_after_commit")


def shared_args(anchor, live=None, state=None):
    return ["--anchor", str(anchor),
            "--state", str(state or anchor / "state/game-data-stage.state"),
            "--live", str(live or anchor / LIVE),
            "--live-manifest", str(anchor / "config/game-data-manifest.json"),
            "--pending", str(anchor / "config/game-data-manifest.pending.json")]


def preflight_args(anchor, **kwargs):
    return ["preflight"] + shared_args(anchor, **kwargs)


def recover_args(anchor):
    return ["recover"] + shared_args(anchor)


def publish_args(anchor, manifest_path, digest):
    return ["publish"] + shared_args(anchor) + [
        "--manifest", str(manifest_path), "--expected-manifest-sha256", digest]


def stage_next_args(anchor, source, manifest_path):
    return ["stage", "--anchor", str(anchor), "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(anchor / (LIVE + ".next")),
            "--live", str(anchor / LIVE),
            "--state", str(anchor / "state/game-data-stage.state")]


def make_anchor(path):
    for name in ("config", "state", LIVE):
        (path / name).mkdir(parents=True)
    return path


def tree_snapshot(path):
    """Content, type and mtime of every entry, so any write is visible."""
    out = {}
    for item in sorted([path] + list(path.rglob("*"))):
        st = item.lstat()
        data = item.read_bytes() if item.is_file() and not item.is_symlink() else None
        out[str(item.relative_to(path))] = (st.st_mode, st.st_mtime_ns, data)
    return out


def injected(point, kind):
    env = os.environ.copy()
    env[f"LOA_COMPANION_DATA_TEST_{kind}_POINT"] = point
    return env


def check_preflight(binary, root):
    anchor = make_anchor(root)
    live = anchor / LIVE
    (live / "maps").mkdir()
    (live / "maps/keep.map").write_bytes(b"published")
    (anchor / "config/backend.conf").write_text("keep")
    before = tree_snapshot(live)
    for victim in (live, anchor, anchor / "state", anchor / "config",
                   anchor / (LIVE + ".next")):
        expect_code(binary, preflight_args(anchor) + ["--scratch", str(victim)],
                    "UNKNOWN_ARGUMENT")
    run_helper(binary, preflight_args(anchor))
    check(tree_snapshot(live) == before, "PREFLIGHT_TOUCHED_LIVE")
    check((anchor / "config/backend.conf").read_text() == "keep" and
          sorted(p.name for p in anchor.iterdir()) == ["config", LIVE, "state"] and
          [p.name for p in (anchor / "config").iterdir()] == ["backend.conf"],
          "PREFLIGHT_LEFT_RESIDUE")
    emit("preflight_cannot_target_or_touch_live_data=ok host_only=yes")

    state = anchor / "state/game-data-stage.state"
    lock = Path(str(state) + ".lock")
    lock.unlink()
    lock.mkdir()
    expect_code(binary, preflight_args(anchor), "INVALID_LOCK_PATH")
    lock.rmdir()
    sentinel = root.parent / "preflight-sentinel"
    sentinel.mkdir()
    (sentinel / "keep").write_text("keep")
    lock.symlink_to(sentinel / "keep")
    expect_code(binary, preflight_args(anchor), "INVALID_LOCK_PATH")
    lock.unlink()
    state.symlink_to(sentinel / "keep")
    expect_code(binary, preflight_args(anchor), "INVALID_STATE_PATH")
    state.unlink()
    for name in (LIVE + ".next", LIVE + ".previous"):
        (anchor / name).symlink_to(sentinel)
        expect_code(binary, preflight_args(anchor), "TARGET_UNSAFE")
        (anchor / name).unlink()
    pending = anchor / "config/game-data-manifest.pending.json"
    pending.mkdir()
    expect_code(binary, preflight_args(anchor), "GAME_DATA_MANIFEST_INVALID")
    pending.rmdir()
    if os.geteuid() != 0:
        (anchor / "config").chmod(0o500)
        expect_code(binary, preflight_args(anchor), "PREFLIGHT_FAILED")
        (anchor / "config").chmod(0o700)
    expect_code(binary, preflight_args(anchor, live=live / "maps"),
                "LIVE_PATH_UNSAFE")
    expect_code(binary, preflight_args(anchor, state=live / "x.state"),
                "STATE_INSIDE_TREE")
    (anchor / SCRATCH).symlink_to(sentinel)
    expect_code(binary, preflight_args(anchor), "PREFLIGHT_UNSAFE")
    (anchor / SCRATCH).unlink()
    check((sentinel / "keep").read_text() == "keep", "PREFLIGHT_SENTINEL")
    check(tree_snapshot(live) == before, "PREFLIGHT_REJECT_TOUCHED_LIVE")
    emit("preflight_checks_real_lock_state_and_manifest_paths=ok host_only=yes")

    proc = run_capture([str(binary)] + preflight_args(anchor),
                       env=injected("preflight_scratch", "CRASH"))
    check(proc.returncode == -9 and (anchor / SCRATCH).is_dir(),
          f"PREFLIGHT_KILL {proc.returncode}")
    (anchor / SCRATCH / "nested").mkdir()
    (anchor / SCRATCH / "nested/link").symlink_to(sentinel)
    run_helper(binary, preflight_args(anchor))
    check(not (anchor / SCRATCH).exists() and
          (sentinel / "keep").read_text() == "keep", "PREFLIGHT_STALE_SCRATCH")
    emit("preflight_recovers_from_killed_run=ok host_only=yes")

    ok = 0
    for _ in range(10):
        procs = [subprocess.Popen([str(binary)] + preflight_args(anchor),
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                  text=True) for _ in range(8)]
        for proc in procs:
            out, err = proc.communicate(timeout=60)
            if proc.returncode == 0:
                ok += 1
            else:
                check("code=STAGE_LOCKED" in err, f"PREFLIGHT_RACE {err!r}")
    check(ok >= 10 and not (anchor / SCRATCH).exists() and
          tree_snapshot(live) == before, f"PREFLIGHT_RACE_RESULT ok={ok}")
    emit("preflight_concurrent_runs_exclude_each_other=ok host_only=yes")


def variant_set(root, manifest_module, extra_name, vmap):
    """A valid set differing from its peers in one file's content and one name."""
    root.mkdir()
    source, manifest_path, _ = make_source(root, manifest_module)
    (source / "vmaps/0001_01_01.vmtile").write_bytes(vmap)
    (source / "cameras" / extra_name).write_bytes(vmap)
    manifest = manifest_module.create_manifest(
        source, 18414, "enUS", {"source": "synthetic-fixture"})
    return source, manifest


def check_publication(binary, root, manifest_module):
    root.mkdir()
    digest_of = manifest_module.manifest_digest
    sets = {name: variant_set(root / f"set-{name}", manifest_module,
                              f"only-{name}.cam", f"vmap-{name}".encode())
            for name in ("a", "b", "c")}
    counter = [0]

    def prepare(published):
        counter[0] += 1
        anchor = make_anchor(root / f"case-{counter[0]}")
        for name, (source, manifest) in sets.items():
            shutil.copytree(source, anchor / f"src-{name}")
            (anchor / f"config/{name}.json").write_text(json.dumps(manifest))
        if published:
            run_helper(binary, stage(anchor, published))
            run_helper(binary, publish(anchor, published))
            assert_live(anchor, published)
        return anchor

    def stage(anchor, name):
        return stage_next_args(anchor, anchor / f"src-{name}",
                               anchor / f"config/{name}.json")

    def publish(anchor, name):
        return publish_args(anchor, anchor / f"config/{name}.json",
                            digest_of(sets[name][1]))

    def final_manifest(anchor):
        return anchor / "config/game-data-manifest.json"

    def assert_live(anchor, name):
        """The published pair is exactly one whole set with nothing left over."""
        proc = run_helper(binary, [
            "verify", "--anchor", str(anchor),
            "--manifest", str(final_manifest(anchor)),
            "--data-dir", str(anchor / LIVE), "--require-marker",
            "--expected-manifest-sha256", digest_of(sets[name][1])])
        check("COMPANION_DATA_VERIFY_OK" in proc.stdout, f"LIVE_SET {name}")
        verify_target_hashes(anchor / LIVE, sets[name][1])
        check(not (anchor / "config/game-data-manifest.pending.json").exists() and
              not (anchor / (LIVE + ".previous")).exists(),
              f"TRANSACTION_RESIDUE {name}")

    def relaunch(anchor):
        """CompanionLayout.ensureLayout recreates an empty live directory."""
        (anchor / LIVE).mkdir(exist_ok=True)

    anchor = prepare("a")
    before = tree_snapshot(anchor / LIVE)
    for point in ("stage_file_copied", "stage_before_marker", "stage_after_marker"):
        proc = run_capture([str(binary)] + stage(anchor, "b"),
                           env=injected(point, "CRASH"))
        check(proc.returncode == -9, f"STAGE_KILL {point} {proc.returncode}")
        check(tree_snapshot(anchor / LIVE) == before, f"STAGE_TOUCHED_LIVE {point}")
        assert_live(anchor, "a")
    low_space = os.environ.copy()
    low_space["LOA_COMPANION_DATA_TEST_AVAILABLE_BYTES"] = "1"
    expect_code(binary, stage(anchor, "c"), "INSUFFICIENT_SPACE", env=low_space)
    broken = anchor / "src-b/vmaps/0001_01_01.vmtile"
    saved = broken.read_bytes()
    broken.write_bytes(b"changed")
    expect_code(binary, stage(anchor, "b"), "GAME_DATA_HASH_MISMATCH")
    broken.write_bytes(saved)
    check(tree_snapshot(anchor / LIVE) == before, "STAGE_FAILURE_TOUCHED_LIVE")
    assert_live(anchor, "a")
    emit("failed_or_killed_stage_preserves_published_set=ok host_only=yes")

    proc = run_helper(binary, stage(anchor, "c"))
    files = {str(p.relative_to(anchor / (LIVE + ".next")))
             for p in (anchor / (LIVE + ".next")).rglob("*") if p.is_file()}
    check(files == {e["path"] for e in sets["c"][1]["files"]} |
          {".loa-game-data-staged.json"}, f"STALE_STAGING_NOT_PRUNED {files}")
    link = anchor / (LIVE + ".next") / "maps/link.map"
    link.symlink_to(final_manifest(anchor))
    run_helper(binary, stage(anchor, "b"))
    check(not link.is_symlink() and final_manifest(anchor).is_file(),
          "STAGING_LINK_FOLLOWED")
    run_helper(binary, publish(anchor, "b"))
    assert_live(anchor, "b")
    check(not (anchor / (LIVE + ".next")).exists(), "STAGING_LEFT_AFTER_PUBLISH")
    emit("replacement_set_with_removed_files_publishes=ok host_only=yes")

    for published in ("a", None):
        for point in CRASH_POINTS:
            for relaunched in (False, True):
                anchor = prepare(published)
                run_helper(binary, stage(anchor, "b"))
                proc = run_capture([str(binary)] + publish(anchor, "b"),
                                   env=injected(point, "CRASH"))
                check(proc.returncode == -9, f"PUBLISH_KILL {point}")
                if relaunched:
                    relaunch(anchor)
                run_helper(binary, recover_args(anchor))
                forward = point in CRASH_POINTS[2:]
                if forward or published:
                    assert_live(anchor, "b" if forward else published)
                else:
                    check(not final_manifest(anchor).exists() and
                          not (anchor / LIVE).joinpath("maps").exists() and
                          not (anchor / "config/game-data-manifest.pending.json"
                               ).exists(), f"FIRST_INSTALL_ROLLBACK {point}")
                again = run_helper(binary, recover_args(anchor))
                check("state=clean" in again.stdout, f"RECOVER_IDEMPOTENT {again.stdout}")
                run_helper(binary, stage(anchor, "b"))
                run_helper(binary, publish(anchor, "b"))
                assert_live(anchor, "b")
    emit("publish_killed_at_every_step_recovers_and_converges=ok host_only=yes")

    for published in ("a", None):
        for point in CRASH_POINTS[:3]:
            anchor = prepare(published)
            run_helper(binary, stage(anchor, "b"))
            expect_code(binary, publish(anchor, "b"), "TEST_INJECTED_FAILURE",
                        env=injected(point, "FAIL"))
            if point == "publish_after_switch":
                assert_live(anchor, "b")
            elif published:
                assert_live(anchor, "a")
            else:
                check(not final_manifest(anchor).exists(), f"FAIL_FIRST {point}")
    emit("publish_step_failure_never_leaves_mixed_state=ok host_only=yes")

    anchor = prepare("a")
    before = tree_snapshot(anchor / LIVE)
    expect_code(binary, publish(anchor, "b"), "STAGED_SET_INVALID")
    run_helper(binary, stage(anchor, "c"))
    expect_code(binary, publish(anchor, "b"), "STAGED_SET_INVALID")
    expect_code(binary, publish_args(anchor, anchor / "config/c.json",
                                     digest_of(sets["b"][1])),
                "MANIFEST_DIGEST_MISMATCH")
    wrong = stage(anchor, "b")
    wrong[wrong.index("--target") + 1] = str(anchor / LIVE)
    expect_code(binary, wrong, "TARGET_NOT_STAGING")
    wrong = stage(anchor, "b")
    wrong[wrong.index("--source") + 1] = str(anchor / LIVE)
    expect_code(binary, wrong, "OVERLAPPING_TREES")
    run_helper(binary, ["discard"] + shared_args(anchor))
    check(not (anchor / (LIVE + ".next")).exists() and
          tree_snapshot(anchor / LIVE) == before, "DISCARD_SCOPE")
    assert_live(anchor, "a")
    shutil.copytree(anchor / LIVE, anchor / (LIVE + ".previous"))
    (anchor / LIVE / ".loa-game-data-staged.json").unlink()
    expect_code(binary, recover_args(anchor), "PUBLISH_STATE_AMBIGUOUS")
    check((anchor / (LIVE + ".previous/.loa-game-data-staged.json")).exists(),
          "AMBIGUOUS_STATE_DELETED")
    emit("publish_rejects_mismatched_set_and_paths=ok host_only=yes")

    anchor = prepare("a")
    hook = anchor / "stage-hook"
    env = os.environ.copy()
    env["LOA_COMPANION_DATA_TEST_HOOK_FILE"] = str(hook)
    paused = subprocess.Popen([str(binary)] + stage(anchor, "b"), env=env,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline and not hook.exists():
            time.sleep(0.02)
        check(hook.exists(), "PAUSED_STAGE_TIMEOUT")
        for args in (preflight_args(anchor), stage(anchor, "b"),
                     publish(anchor, "b"), recover_args(anchor),
                     ["discard"] + shared_args(anchor)):
            expect_code(binary, args, "STAGE_LOCKED")
    finally:
        paused.kill()
        paused.communicate(timeout=15)
    assert_live(anchor, "a")
    run_helper(binary, stage(anchor, "b"))
    run_helper(binary, publish(anchor, "b"))
    assert_live(anchor, "b")
    emit("orphaned_stage_helper_blocks_every_other_operation=ok host_only=yes")


def unreadable_is_not_damage(binary, verify_args, target, manifest):
    """Resume discards finished work on damage codes, so these must differ."""
    if os.geteuid() == 0:
        emit("unreadable_entry_is_inconclusive=skipped_root host_only=yes")
        return
    entry = target / manifest["files"][0]["path"]
    extra = target / "maps" / "unreadable-dir"
    extra.mkdir()
    try:
        extra.chmod(0)
        expect_code(binary, verify_args, "READ_FAILED")
    finally:
        extra.chmod(0o700)
        extra.rmdir()
    mode = entry.stat().st_mode & 0o777
    try:
        entry.chmod(0)
        expect_code(binary, verify_args, "READ_FAILED")
    finally:
        entry.chmod(mode)
    run_helper(binary, verify_args)
    emit("unreadable_entry_is_inconclusive=ok host_only=yes")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--report")
    args = parser.parse_args()
    manifest_module = load_module(MANIFEST_TOOL, "game_data_manifest")
    with tempfile.TemporaryDirectory(prefix="companion-data-") as tmp:
        root = Path(tmp)
        binary = root / "companion_data"
        compile_helper(binary)
        source, manifest_path, manifest = make_source(root, manifest_module)
        target = root / "staged"
        state = root / "state.jsonl"
        anchor = root
        base = [str(binary), "stage", "--anchor", str(anchor),
                "--manifest", str(manifest_path),
                "--source", str(source), "--target", str(target),
                "--state", str(state)]

        verify_args = ["verify", "--anchor", str(anchor),
                       "--manifest", str(manifest_path),
                       "--data-dir", str(target)]
        expect_code(binary, verify_args + ["--require-marker"],
                    "GAME_DATA_MISSING")
        expect_code(binary, verify_args, "GAME_DATA_MISSING")

        proc = run_helper(binary, base[1:])
        check("COMPANION_DATA_STAGE_OK files=6 reused=0 copied=6" in proc.stdout,
              f"STAGE_FIRST {proc.stdout!r} {proc.stderr!r}")
        verify_target_hashes(target, manifest)
        marker = json.loads((target / ".loa-game-data-staged.json").read_text())
        check(marker["manifest_sha256"] == manifest_module.manifest_digest(manifest),
              "MARKER_DIGEST")
        unreadable_is_not_damage(binary, verify_args, target, manifest)
        check(marker["files"] == 6 and marker["build"] == 18414,
              "MARKER_FIELDS")
        verify = run_helper(binary, verify_args + ["--require-marker"])
        check("COMPANION_DATA_VERIFY_OK files=6" in verify.stdout, "VERIFY_OK")
        header = json.loads(state.read_text().splitlines()[0])
        check(header["schema"] == "loa-game-data-stage-state/v1" and
              header["manifest_sha256"] == marker["manifest_sha256"],
              "STATE_HEADER")
        check(len(state.read_text().splitlines()) == 7, "STATE_LINES")
        emit("stage_fresh_verify_marker_state=ok host_only=yes")

        proc = run_helper(binary, base[1:])
        check("reused=6 copied=0" in proc.stdout, f"STAGE_RERUN {proc.stdout!r}")
        check(len(state.read_text().splitlines()) == 7, "STATE_DUPLICATED")
        emit("stage_rerun_idempotent=ok host_only=yes")

        (target / "maps/0001_01_01.map").unlink()
        (target / "mmaps/0001_01_01.mmtile").write_bytes(b"corrupt")
        (target / "maps").mkdir(exist_ok=True)
        (target / "maps/.loa-stage-tmp-stale").write_bytes(b"partial")
        proc = run_helper(binary, base[1:])
        check("reused=4 copied=2" in proc.stdout, f"STAGE_RESUME {proc.stdout!r}")
        verify_target_hashes(target, manifest)
        check(not (target / "maps/.loa-stage-tmp-stale").exists(),
              "STALE_TEMP_NOT_CLEANED")
        check(len(state.read_text().splitlines()) == 7, "STATE_DUPLICATED_RESUME")
        emit("stage_resume_corruption_stale_temp=ok host_only=yes")

        def passes(proc):
            found = {}
            for line in proc.stdout.splitlines():
                match = re.fullmatch(r"COMPANION_DATA_PROGRESS pass=([a-z]+) "
                                     r"files=(\d+/\d+) bytes=(\d+/\d+)", line)
                check(match or "PROGRESS" not in line, f"PROGRESS_LINE {line!r}")
                if match:
                    found.setdefault(match[1], []).append((match[2], match[3]))
            return [(name, seen[0], seen[-1]) for name, seen in found.items()]

        check(not passes(proc), "PROGRESS_WITHOUT_FLAG")
        sizes = {entry["path"]: entry["size"] for entry in manifest["files"]}
        whole = (("0/6", f"0/{sum(sizes.values())}"),
                 ("6/6", f"{sum(sizes.values())}/{sum(sizes.values())}"))
        one = sizes["maps/0001_01_01.map"]
        (target / "maps/0001_01_01.map").unlink()
        proc = run_helper(binary, base[1:] + ["--progress"])
        check(passes(proc) == [
            ("source", *whole), ("existing", *whole),
            ("copy", ("0/1", f"0/{one}"), ("1/1", f"{one}/{one}")),
            ("staged", *whole)], f"PROGRESS_STAGE {proc.stdout!r}")
        check(proc.stdout.splitlines()[-1].startswith("COMPANION_DATA_STAGE_OK "),
              f"PROGRESS_AFTER_RESULT {proc.stdout!r}")
        proc = run_helper(binary, base[1:] + ["--progress"])
        check([name for name, _, _ in passes(proc)] ==
              ["source", "existing", "staged"], f"PROGRESS_REUSED {proc.stdout!r}")
        proc = run_helper(binary, verify_args + ["--require-marker", "--progress"])
        check(passes(proc) == [("verify", *whole)],
              f"PROGRESS_VERIFY {proc.stdout!r}")
        expect_code(binary, base[1:] + ["--progress", "--progress"],
                    "DUPLICATE_ARGUMENT")
        emit("stage_verify_progress_on_request=ok host_only=yes")

        corrupt_source = source / "maps/0001_01_01.map"
        original = corrupt_source.read_bytes()
        corrupt_source.write_bytes(b"tampered-source")
        expect_code(binary, base[1:], "GAME_DATA_HASH_MISMATCH")
        corrupt_source.write_bytes(original)
        emit("stage_source_tamper_rejected=ok host_only=yes")

        lock_fd = os.open(str(state) + ".lock", os.O_RDWR | os.O_CREAT, 0o600)
        try:
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            expect_code(binary, base[1:], "STAGE_LOCKED")
        finally:
            fcntl.flock(lock_fd, fcntl.LOCK_UN)
            os.close(lock_fd)
        emit("stage_lock_contention_rejected=ok host_only=yes")

        expect_code(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(source),
        ], "OVERLAPPING_TREES")
        expect_code(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(target),
            "--state", str(target / "state.jsonl"),
        ], "STATE_INSIDE_TREE")
        emit("stage_overlap_and_state_path_rejected=ok host_only=yes")

        extra = target / "maps/extra.map"
        extra.write_bytes(b"extra")
        expect_code(binary, base[1:], "GAME_DATA_EXTRA_FILE")
        extra.unlink()
        map_target = target / "vmaps/0001_01_01.vmtile"
        saved = root / "saved.vmtile"
        map_target.rename(saved)
        map_target.symlink_to(saved)
        expect_code(binary, base[1:], "SYMLINK_REJECTED")
        map_target.unlink()
        saved.rename(map_target)
        emit("stage_target_extra_and_symlink_rejected=ok host_only=yes")

        bad_manifest = root / "bad-manifest.json"
        bad_manifest.write_text(
            manifest_path.read_text().replace("loa-game-data-manifest/v1",
                                              "loa-game-data-manifest/v2"),
            encoding="utf-8")
        expect_code(binary, [
            "verify", "--anchor", str(anchor),
            "--manifest", str(bad_manifest),
            "--data-dir", str(target),
        ], "GAME_DATA_MANIFEST_INVALID")
        emit("stage_manifest_schema_rejected=ok host_only=yes")

        sidecar_path = target / "dbc/terrain-coverage.json"
        saved_sidecar = sidecar_path.read_bytes()
        tampered = json.loads(saved_sidecar.decode("utf-8"))
        tampered["expected_tiles"] = 99
        sidecar_path.write_text(json.dumps(tampered, indent=2, sort_keys=True) + "\n",
                                encoding="utf-8")
        tampered_manifest = manifest_module.create_manifest(
            target, 18414, "enUS", {"source": "synthetic-fixture"})
        tampered_manifest_path = root / "tampered-manifest.json"
        tampered_manifest_path.write_text(
            json.dumps(tampered_manifest, indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        expect_code(binary, [
            "verify", "--anchor", str(anchor),
            "--manifest", str(tampered_manifest_path),
            "--data-dir", str(target),
        ], "TERRAIN_SIDECAR_MISMATCH")
        sidecar_path.write_bytes(saved_sidecar)
        emit("stage_sidecar_tamper_rejected=ok host_only=yes")

        legacy_source = root / "legacy-source"
        shutil.copytree(source, legacy_source)
        (legacy_source / "dbc/terrain-coverage.json").unlink()
        legacy_manifest = manifest_module.create_manifest(
            legacy_source, 18414, "enUS", {"source": "synthetic-fixture"})
        legacy_manifest_path = root / "legacy-manifest.json"
        legacy_manifest_path.write_text(
            json.dumps(legacy_manifest, indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        expect_code(binary, [
            "verify", "--anchor", str(anchor),
            "--manifest", str(legacy_manifest_path),
            "--data-dir", str(legacy_source),
        ], "TERRAIN_SOURCE_MISSING")
        run_helper(binary, [
            "verify", "--anchor", str(anchor),
            "--manifest", str(legacy_manifest_path),
            "--data-dir", str(legacy_source),
            "--allow-missing-terrain-coverage",
        ])
        emit("stage_strict_sidecar_default_and_legacy_flag=ok host_only=yes")

        placeholder_root = root / "placeholder"
        placeholder_root.mkdir()
        psource, pmanifest, _ = make_source(placeholder_root, manifest_module,
                                            placeholder=True)
        expect_code(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(pmanifest),
            "--source", str(psource), "--target", str(root / "pstaged"),
        ], "GAME_DATA_PLACEHOLDER")
        emit("stage_placeholder_rejected=ok host_only=yes")

        fifo_source = root / "fifo-source"
        fsource, fmanifest, _ = make_source(fifo_source, manifest_module)
        fifo_path = fsource / "maps/0001_01_01.map"
        fifo_path.unlink()
        os.mkfifo(fifo_path)
        proc = run_helper(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(fmanifest),
            "--source", str(fsource), "--target", str(root / "fifo-staged"),
        ], expected_rc=1)
        check("code=GAME_DATA_UNSAFE" in proc.stderr,
              f"FIFO_CODE {proc.stderr!r}")
        emit("stage_source_special_file_rejected=ok host_only=yes")

        empty_target = root / "no-space-target"
        low_space_env = os.environ.copy()
        low_space_env["LOA_COMPANION_DATA_TEST_AVAILABLE_BYTES"] = "1"
        expect_code(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(empty_target),
            "--state", str(root / "space-state.jsonl"),
        ], "INSUFFICIENT_SPACE", env=low_space_env)
        check(not empty_target.exists(), "SPACE_TARGET_CREATED")
        emit("stage_free_space_precheck_failed=ok host_only=yes")

        kill_target = root / "kill-staged"
        kill_state = root / "kill-state.jsonl"
        hook_file = root / "stage-hook"
        env = os.environ.copy()
        env["LOA_COMPANION_DATA_TEST_HOOK_FILE"] = str(hook_file)
        proc = subprocess.Popen([
            str(binary), "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(kill_target),
            "--state", str(kill_state),
        ], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env)
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline and not hook_file.exists():
            if proc.poll() is not None:
                out, err = proc.communicate()
                raise CheckFailure(f"HOOK_EXITED_EARLY {proc.returncode} {out!r} {err!r}")
            time.sleep(0.02)
        check(hook_file.exists(), "STAGE_HOOK_TIMEOUT")
        temps = list(kill_target.rglob(".loa-stage-tmp-*"))
        check(len(temps) == 1, f"STAGE_TEMP_MISSING {temps}")
        proc.kill()
        proc.wait(timeout=15)
        check(proc.returncode == -9, f"STAGE_KILL_RC {proc.returncode}")
        check(not (kill_target / ".loa-game-data-staged.json").exists(),
              "MARKER_AFTER_KILL")
        emit("stage_sigkill_leaves_no_marker_temp=ok host_only=yes")

        proc = run_helper(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(kill_target),
            "--state", str(kill_state),
        ])
        check("reused=0 copied=6" in proc.stdout, f"STAGE_KILL_RESUME {proc.stdout!r}")
        verify_target_hashes(kill_target, manifest)
        check(not list(kill_target.rglob(".loa-stage-tmp-*")), "KILL_TEMP_NOT_CLEANED")
        run_helper(binary, [
            "verify", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--data-dir", str(kill_target), "--require-marker",
        ])
        emit("stage_sigkill_resume_verified=ok host_only=yes")


        lock_dir = root / "nonregular-lock-state.jsonl.lock"
        lock_dir.mkdir()
        expect_code(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(root / "lock-target"),
            "--state", str(root / "nonregular-lock-state.jsonl"),
        ], "INVALID_LOCK_PATH")
        lock_dir.rmdir()
        lock_link = root / "symlink-lock-state.jsonl.lock"
        lock_link.symlink_to(root / "unused-lock")
        expect_code(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(root / "symlink-lock-target"),
            "--state", str(root / "symlink-lock-state.jsonl"),
        ], "INVALID_LOCK_PATH")
        lock_link.unlink()
        emit("stage_nonregular_and_symlink_lock_rejected=ok host_only=yes")

        symlink_state = root / "symlink-state.jsonl"
        symlink_state.symlink_to(root / "outside-state.jsonl")
        expect_code(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(root / "state-symlink-target"),
            "--state", str(symlink_state),
        ], "INVALID_STATE_PATH")
        symlink_state.unlink()
        emit("stage_symlink_state_rejected=ok host_only=yes")

        outside = root.parent / f"companion-outside-{os.getpid()}"
        outside.mkdir()
        try:
            expect_code(binary, [
                "stage", "--anchor", str(anchor),
                "--manifest", str(manifest_path),
                "--source", str(source), "--target", str(outside / "target"),
                "--state", str(root / "escape-state.jsonl"),
            ], "OUTSIDE_ANCHOR")
            expect_code(binary, [
                "verify", "--anchor", str(anchor),
                "--manifest", str(manifest_path),
                "--data-dir", str(outside),
            ], "OUTSIDE_ANCHOR")
            expect_code(binary, preflight_args(anchor, live=outside / "live"),
                        "OUTSIDE_ANCHOR")
            expect_code(binary, preflight_args(anchor, state=outside / "s.state"),
                        "OUTSIDE_ANCHOR")
        finally:
            shutil.rmtree(outside, ignore_errors=True)
        emit("out_of_anchor_paths_rejected=ok host_only=yes")

        bad_anchor_file = root / "anchor-file"
        bad_anchor_file.write_text("not-a-directory")
        expect_code(binary, preflight_args(bad_anchor_file), "ANCHOR_UNSAFE")
        expect_code(binary, preflight_args(Path("/")), "ANCHOR_UNSAFE")
        alias_anchor = root / "alias-anchor"
        alias_anchor.symlink_to(anchor)
        expect_code(binary, preflight_args(alias_anchor), "ANCHOR_UNSAFE")
        alias_anchor.unlink()
        open_anchor = root / "world-writable-anchor"
        open_anchor.mkdir()
        open_anchor.chmod(0o777)
        expect_code(binary, preflight_args(open_anchor), "ANCHOR_UNSAFE")
        emit("anchor_validation_rejects_root_file_and_alias_leaf=ok host_only=yes")

        exposed = root / "exposed-target"
        exposed.mkdir()
        link_parent = anchor / "alias-parent-link"
        link_parent.symlink_to(exposed)
        expect_code(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(link_parent / "nested"),
            "--state", str(root / "link-parent-state.jsonl"),
        ], "TARGET_UNSAFE")
        link_parent.unlink()
        manifest_link_dir = anchor / "manifest-link-dir"
        manifest_link_dir.symlink_to(exposed)
        expect_code(binary, [
            "verify", "--anchor", str(anchor),
            "--manifest", str(manifest_link_dir / "manifest.json"),
            "--data-dir", str(target),
        ], "GAME_DATA_MANIFEST_INVALID")
        manifest_link_dir.unlink()
        source_link = root / "source-link"
        source_link.symlink_to(source)
        expect_code(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source_link), "--target", str(root / "source-link-target"),
            "--state", str(root / "source-link-state.jsonl"),
        ], "GAME_DATA_UNSAFE")
        source_link.unlink()
        source_child_link = source / "maps/0001_01_01.map"
        saved_child = root / "saved-child.map"
        saved_child.write_bytes(source_child_link.read_bytes())
        source_child_link.unlink()
        source_child_link.symlink_to(saved_child)
        expect_code(binary, [
            "stage", "--anchor", str(anchor),
            "--manifest", str(manifest_path),
            "--source", str(source), "--target", str(root / "source-child-target"),
            "--state", str(root / "source-child-state.jsonl"),
        ], "GAME_DATA_UNSAFE")
        source_child_link.unlink()
        saved_child.rename(source_child_link)
        emit("malicious_descendant_symlinks_rejected=ok host_only=yes")

        alias_parent = root / "alias-parent"
        real_parent = root / "real-parent"
        real_parent.mkdir()
        alias_parent.symlink_to(real_parent)
        alias_root = alias_parent / "files"
        (real_parent / "files").mkdir()
        alias_source = alias_root / "source"
        shutil.copytree(source, alias_source)
        alias_manifest = alias_root / "manifest.json"
        shutil.copy2(manifest_path, alias_manifest)
        alias_target = alias_root / "staged"
        alias_state = alias_root / "state.jsonl"
        proc = run_helper(binary, [
            "stage", "--anchor", str(alias_root),
            "--manifest", str(alias_manifest),
            "--source", str(alias_source), "--target", str(alias_target),
            "--state", str(alias_state),
        ])
        check("COMPANION_DATA_STAGE_OK files=6 reused=0 copied=6" in proc.stdout,
              f"ALIAS_STAGE {proc.stdout!r} {proc.stderr!r}")
        verify = run_helper(binary, [
            "verify", "--anchor", str(alias_root),
            "--manifest", str(alias_manifest),
            "--data-dir", str(alias_target), "--require-marker",
        ])
        check("COMPANION_DATA_VERIFY_OK files=6" in verify.stdout, "ALIAS_VERIFY")
        for name in ("config", "state"):
            (alias_root / name).mkdir()
        proc = run_helper(binary, preflight_args(alias_root))
        check("COMPANION_DATA_PREFLIGHT_OK" in proc.stdout, "ALIAS_PREFLIGHT")
        check(not (alias_root / SCRATCH).exists(),
              "PREFLIGHT_SCRATCH_NOT_REMOVED")
        run_helper(binary, stage_next_args(alias_root, alias_source,
                                           alias_manifest))
        run_helper(binary, publish_args(alias_root, alias_manifest,
                                        manifest_module.manifest_digest(manifest)))
        verify_target_hashes(alias_root / LIVE, manifest)
        emit("android_alias_ancestor_route_works=ok host_only=yes")

        exposed.rmdir()
        check_preflight(binary, root / "preflight-suite")
        check_publication(binary, root / "publish-suite", manifest_module)

    line = ("COMPANION_DATA_CHECK_PASS host_only=yes "
            "cross_build_only=no")
    emit(line)
    if args.report:
        Path(args.report).write_text(line + "\n", encoding="utf-8")


if __name__ == "__main__":
    try:
        main()
    except CheckFailure as exc:
        print(f"COMPANION_DATA_CHECK_FAIL {exc}", flush=True)
        sys.exit(1)
    except Exception as exc:
        print(f"COMPANION_DATA_CHECK_ERROR {type(exc).__name__}: {exc}", flush=True)
        sys.exit(1)
