#!/usr/bin/env python3
"""Synthetic checks for the independent mmap coverage receipt verifier."""
import json
import shutil
import struct
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / "tools"))
import mmap_coverage_receipt as receipt  # noqa: E402

BUILD = 18414
GEN = "a" * 64
CFG = "b" * 64


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def expect_receipt_error(data_dir, marker, label, full=True, **kwargs):
    try:
        receipt.verify_receipt(data_dir, full=full, **kwargs)
    except receipt.ReceiptError as exc:
        check(marker in str(exc), f"{label}: wanted {marker!r} got {exc}")
        return
    raise CheckFailure(f"{label}: expected ReceiptError")


def minimal_map(build=BUILD):
    return struct.pack("<11I", 10, 10, build, 0, 0, 0, 0, 0, 0, 0, 0)


def vmtile_with_spawn():
    spawn = struct.pack("<IHI3f3ff", 0, 0, 1, 0, 0, 0, 0, 0, 0, 1.0)
    name = b"model.m2"
    return (b"VMAP_4.3" + struct.pack("<I", 1) + spawn +
            struct.pack("<I", len(name)) + name + struct.pack("<I", 0))


def write_fixture(root):
    root = Path(root)
    for name in ("maps", "mmaps", "vmaps", "dbc"):
        (root / name).mkdir(parents=True, exist_ok=True)
    for tile in ((1, 2, 4), (1, 2, 5), (1, 2, 6)):
        (root / "maps" / f"{tile[0]:04d}_{tile[1]:02d}_{tile[2]:02d}.map").write_bytes(
            minimal_map())
    (root / "maps/0001_02_03.map").write_bytes(minimal_map())
    (root / "mmaps/0001_02_03.mmtile").write_bytes(b"mmap")
    (root / "mmaps/0034_10_12.mmtile").write_bytes(b"mmap")
    (root / "vmaps/0001_05_02.vmtile").write_bytes(vmtile_with_spawn())
    (root / "vmaps/0034.vmtree").write_bytes(b"VMAP_4.3\x01")
    skip = ("0001_02_04 no_vertices\n"
            "0001_02_05 no_vertices\n"
            "0001_02_06 no_data\n"
            "0034_10_11 no_data\n")
    (root / "dbc/mmap-generator-skips.txt").write_text(skip, encoding="utf-8")
    (root / "dbc/mmap-global-wmo-map-ids.txt").write_text("0034\n", encoding="utf-8")
    entries = []
    for label, why in (("0001_02_05", "no_vertices"), ("0034_10_11", "no_data")):
        entries.append({
            "tile": label, "reason": why, "exit_code": 0, "mmtiles": 0,
            "skip_line": f"{label} {why}",
        })
    replay = {
        "schema": "loa-mmap-skip-replay/v1", "build": BUILD,
        "generator_sha256": GEN, "config_sha256": CFG, "entries": entries,
    }
    (root / "dbc/mmap-skip-replay.json").write_text(
        json.dumps(replay, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return root


def main():
    tmp = Path(tempfile.mkdtemp(prefix="mmap-receipt."))
    try:
        base = write_fixture(tmp / "base")
        out = base / "dbc/mmap-coverage-receipt.json"
        made = receipt.generate(base, out, BUILD, GEN, CFG)
        check(made["counts"] == {
            "maps": 4, "mmaps": 2, "vmaps": 1, "vmtrees": 1,
            "global_wmo_ids": 1, "skips": 4, "skips_in_maps": 3,
            "skips_outside_global": 1, "proof_no_geometry": 1,
            "proof_zero_geometry": 1, "proof_recast_filtered": 1,
            "proof_outside_global": 1, "replay_entries": 2,
        }, f"COUNTS {made['counts']}")
        model_issues = []
        model = receipt.build_model(base, model_issues, build=BUILD,
                                    generator_sha=GEN, config_sha=CFG)
        check(not model_issues, f"MODEL_ISSUES {model_issues}")
        maps = model["maps"]
        mmaps = model["mmaps"]
        skips = set(model["skips"])
        global_mmaps = mmaps - maps
        terrain_mmaps = mmaps & maps
        check(mmaps - maps == {(34, 10, 12)},
              f"GLOBAL_MMAP_SET {sorted(global_mmaps)}")
        check(maps - mmaps == skips & maps,
              "IN_MAP_COMPLEMENT exact set mismatch")
        check(not (skips & mmaps), "G_S_NOT_DISJOINT")
        check(not (maps - terrain_mmaps - skips),
              "G_UNION_S_NOT_EQUAL_TERRAIN")
        check(skips - maps == {(34, 10, 11)},
              f"OUTSIDE_SKIP_SET {sorted(skips - maps)}")
        check(len(maps) - len(maps & mmaps) == 3 != len(maps) - len(mmaps),
              "TOTAL_COUNTS_MUST_NOT_BE_USED_AS_SET_PROOF")
        print("ASSERT_OK: SET_RECONCILIATION", flush=True)
        verified = receipt.verify_receipt(base, full=True)
        check(verified == made, "VERIFY_ROUNDTRIP")
        print("ASSERT_OK: SYNTHETIC_RECEIPT_ROUNDTRIP", flush=True)

        expect_receipt_error(base, "RECEIPT_MISSING", "MISSING", full=True,
                             receipt_path=tmp / "absent.json")

        expect_receipt_error(base, "RECEIPT_GENERATOR_MISMATCH", "WRONG_GEN",
                             full=True, generator_sha="c" * 64)

        forged = dict(made)
        forged["proof_root"] = "0" * 64
        forged_base = tmp / "forged-proof"
        shutil.copytree(base, forged_base)
        (forged_base / "dbc/mmap-coverage-receipt.json").write_text(
            json.dumps(forged, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        expect_receipt_error(forged_base, "RECEIPT_PROOF_ROOT_MISMATCH",
                             "FORGED_PROOF_ROOT", full=True)

        bad_counts = json.loads(json.dumps(made))
        bad_counts["counts"]["maps"] = 5
        bad_counts_base = tmp / "bad-counts"
        shutil.copytree(base, bad_counts_base)
        (bad_counts_base / "dbc/mmap-coverage-receipt.json").write_text(
            json.dumps(bad_counts, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        expect_receipt_error(bad_counts_base, "RECEIPT_COUNTS_MISMATCH",
                             "FORGED_COUNTS", full=True)

        mutated_map = tmp / "mutated-map"
        shutil.copytree(base, mutated_map)
        (mutated_map / "maps/0001_02_06.map").write_bytes(minimal_map(18413))
        expect_receipt_error(mutated_map, "RECEIPT_PROOF_ROOT_MISMATCH",
                             "MUTATED_MAP", full=True)

        tampered_skip = tmp / "tampered-skip"
        shutil.copytree(base, tampered_skip)
        path = tampered_skip / "dbc/mmap-generator-skips.txt"
        path.write_text(path.read_text().replace("0001_02_06 no_data",
                                                 "0001_02_06 no_vertices"))
        expect_receipt_error(tampered_skip, "RECEIPT_SKIP_HASH_MISMATCH",
                             "TAMPERED_SKIP", full=True)

        duplicate = tmp / "duplicate-skip"
        shutil.copytree(base, duplicate)
        path = duplicate / "dbc/mmap-generator-skips.txt"
        path.write_text(path.read_text() + "0001_02_04 no_vertices\n")
        expect_receipt_error(duplicate, "RECEIPT_INPUT_INVALID",
                             "DUPLICATE_SKIP", full=True)

        conflict = tmp / "conflict-skip"
        shutil.copytree(base, conflict)
        path = conflict / "dbc/mmap-generator-skips.txt"
        path.write_text(path.read_text() + "0001_02_03 no_data\n")
        expect_receipt_error(conflict, "RECEIPT_INPUT_INVALID",
                             "CONFLICT_SKIP", full=True)

        no_tree = tmp / "no-tree"
        shutil.copytree(base, no_tree)
        (no_tree / "vmaps/0034.vmtree").unlink()
        expect_receipt_error(no_tree, "RECEIPT_INPUT_INVALID",
                             "WMO_WITHOUT_VMTREE", full=True)

        outside_bad = tmp / "outside-bad"
        shutil.copytree(base, outside_bad)
        path = outside_bad / "dbc/mmap-generator-skips.txt"
        path.write_text(path.read_text() +
                        "0099_01_02 no_data\n")
        expect_receipt_error(outside_bad, "RECEIPT_INPUT_INVALID",
                             "OUTSIDE_UNKNOWN_GLOBAL", full=True)

        tampered_replay = tmp / "tampered-replay"
        shutil.copytree(base, tampered_replay)
        path = tampered_replay / "dbc/mmap-skip-replay.json"
        obj = json.loads(path.read_text())
        path.write_text(json.dumps(obj, separators=(",", ":")))
        expect_receipt_error(tampered_replay, "RECEIPT_REPLAY_HASH_MISMATCH",
                             "TAMPERED_REPLAY", full=True)

        forged_replay = tmp / "forged-replay"
        shutil.copytree(base, forged_replay)
        path = forged_replay / "dbc/mmap-skip-replay.json"
        obj = json.loads(path.read_text())
        obj["entries"][1]["reason"] = "no_vertices"
        obj["entries"][1]["skip_line"] = "0034_10_11 no_vertices"
        path.write_text(json.dumps(obj, indent=2, sort_keys=True) + "\n")
        # Rebind receipt to forged replay bytes; proof must still reject.
        rb = forged_replay / "dbc/mmap-coverage-receipt.json"
        ro = json.loads(rb.read_text())
        ro["replay_evidence_sha256"] = receipt.sha256_file(path)
        rb.write_text(json.dumps(ro, indent=2, sort_keys=True) + "\n")
        expect_receipt_error(forged_replay, "RECEIPT_INPUT_INVALID",
                             "FORGED_REPLAY_BOUND", full=True)

        unused = tmp / "unused-replay"
        shutil.copytree(base, unused)
        path = unused / "dbc/mmap-skip-replay.json"
        obj = json.loads(path.read_text())
        extra = {
            "tile": "0001_02_04", "reason": "no_vertices",
            "exit_code": 0, "mmtiles": 0,
            "skip_line": "0001_02_04 no_vertices",
        }
        obj["entries"] = [extra] + obj["entries"]
        path.write_text(json.dumps(obj, indent=2, sort_keys=True) + "\n")
        rb = unused / "dbc/mmap-coverage-receipt.json"
        ro = json.loads(rb.read_text())
        ro["replay_evidence_sha256"] = receipt.sha256_file(path)
        ro["counts"]["replay_entries"] = 3
        rb.write_text(json.dumps(ro, indent=2, sort_keys=True) + "\n")
        expect_receipt_error(unused, "RECEIPT_INPUT_INVALID",
                             "UNUSED_REPLAY", full=True)

        print("ASSERT_OK: MMAP_RECEIPT_NEGATIVES_REJECTED", flush=True)
        print("MMAP_COVERAGE_RECEIPT_CHECK_PASS", flush=True)
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    try:
        main()
    except CheckFailure as exc:
        print(f"MMAP_COVERAGE_RECEIPT_CHECK_FAIL {exc}")
        sys.exit(1)
