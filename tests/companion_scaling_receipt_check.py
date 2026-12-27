#!/usr/bin/env python3
"""Host-only checks for the sanitized resource-scaling receipt validator."""
import copy
import json
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / "tools"))
import companion_scaling_receipt as receipt  # noqa: E402

FIXTURE = REPO / "tests/fixtures/resource_scaling_valid.json"


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def base_record():
    return json.loads(FIXTURE.read_text(encoding="utf-8"))


def build_record(bots=50, block=1, position=0, cell="default", seed=7,
                 origin="device", step_ms=60000, duration_ms=None,
                 steady_ms=None):
    record = base_record()
    record["origin"] = origin
    record["run"] = {"block": block, "position": position, "cell": cell,
                     "bots": bots, "seed": seed}
    steady = record["phase_ms"]["steady"] if steady_ms is None else steady_ms
    duration = 30 * 60 * 1000 if duration_ms is None else duration_ms
    record["phase_ms"]["steady"] = steady
    end = steady + duration
    record["phase_ms"]["end"] = end
    count = duration // step_ms + 1
    samples = []
    for index in range(count):
        template = copy.deepcopy(record["samples"][0])
        template["t_ms"] = steady + index * step_ms
        template["bots"]["online"] = bots
        template["bots"]["active"] = max(0, bots - 2)
        samples.append(template)
    record["samples"] = samples
    return record


def expect_error(record, code):
    data = json.dumps(record).encode("utf-8")
    try:
        receipt.validate_receipt(data)
    except receipt.ReceiptError as exc:
        check(str(exc) == code, f"expected {code} got {exc}")
        return
    raise CheckFailure(f"expected error {code}")


def expect_invalid_bytes(data, code):
    try:
        receipt.validate_receipt(data)
    except receipt.ReceiptError as exc:
        check(str(exc) == code, f"expected {code} got {exc}")
        return
    raise CheckFailure(f"expected error {code}")


def check_valid_and_summary():
    record = base_record()
    result = receipt.validate_receipt(FIXTURE.read_bytes())
    check(result["labels"] == ["synthetic"],
          f"FIXTURE_LABEL {result['labels']}")
    check("usable" not in result["labels"] and
          "comparable" not in result["labels"], "FIXTURE_CLAIMED_USABLE")
    check(result["reasons"] == [], f"FIXTURE_REASONS {result['reasons']}")
    check(result["declared_origin"] == "fixture", "FIXTURE_ORIGIN")
    check(result["origin_authenticated"] is False, "ORIGIN_AUTHENTICATED")
    summary = result["summary"]
    check(summary["sample_count"] == 61, "SUMMARY_SAMPLES")
    check(summary["bots_requested"] == 50, "SUMMARY_BOTS")
    check(summary["bots_online_median"] == 50, "SUMMARY_ONLINE")
    check(summary["bots_active_median"] == 48, "SUMMARY_ACTIVE")
    check(summary["warmup_ms"] == 900000, "SUMMARY_WARMUP")
    check(summary["steady_ms"] == 1800000, "SUMMARY_STEADY")
    check(summary["roles"]["app"]["cpu_ms_delta"] == 9000,
          "SUMMARY_CPU_DELTA")
    check(summary["roles"]["world"]["pss_kb_median"] == 870000,
          "SUMMARY_PSS")
    device = copy.deepcopy(record)
    device["origin"] = "device"
    result = receipt.validate_receipt(json.dumps(device).encode("utf-8"))
    check(result["labels"] == ["usable"], f"DEVICE_LABEL {result['labels']}")
    check(result["origin_authenticated"] is False, "DEVICE_AUTHENTICATED")


def check_parsing_and_structure():
    good = json.dumps(base_record(), separators=(",", ":"))
    duplicate = good.replace('"schema":1', '"schema":1,"schema":1', 1)
    expect_invalid_bytes(duplicate.encode("utf-8"), "DUPLICATE_KEY")
    expect_invalid_bytes(good.replace("22.5", "NaN", 1).encode("utf-8"),
                         "NON_FINITE_NUMBER")
    expect_invalid_bytes(b"{not json", "INVALID_JSON")
    expect_invalid_bytes(b"\xff\xfe", "INVALID_UTF8")
    expect_invalid_bytes(b" " * (receipt.MAX_BYTES + 1), "EXCESS_SIZE")
    deep = "[" * (receipt.MAX_DEPTH + 2) + "]" * (receipt.MAX_DEPTH + 2)
    expect_invalid_bytes(deep.encode("utf-8"), "EXCESS_DEPTH")
    record = base_record()
    record["run"]["block"] = True
    expect_error(record, "INVALID_INTEGER")
    record = base_record()
    record["schema"] = 2
    expect_error(record, "SCHEMA_INVALID")
    record = base_record()
    record["extra"] = "secret-sentinel-value"
    expect_error(record, "UNKNOWN_FIELD")
    record = base_record()
    del record["pre"]
    expect_error(record, "MISSING_FIELD")
    record = base_record()
    record["run"]["cell"] = "zero"
    expect_error(record, "CELL_BOT_MISMATCH")
    record = base_record()
    record["match"]["power"] = "battery"
    expect_error(record, "POWER_INVALID")
    record = base_record()
    record["samples"] = "not-a-list"
    expect_error(record, "TYPE_SAMPLES")
    # Enum fields must reject unhashable JSON values without traceback.
    for label, mutate, code in (
            ("origin", lambda r: r.__setitem__("origin", [1]),
             "ORIGIN_INVALID"),
            ("cell", lambda r: r["run"].__setitem__("cell", {"a": 1}),
             "CELL_INVALID"),
            ("power", lambda r: r["match"].__setitem__("power", [1]),
             "POWER_INVALID"),
            ("screen", lambda r: r["match"].__setitem__("screen", {"x": 2}),
             "SCREEN_INVALID"),
            ("exit", lambda r: r.__setitem__("exit", [1]),
             "EXIT_INVALID"),
            ("role", lambda r: r["samples"][0]["proc"][0].__setitem__(
                "role", ["world"]), "ROLE_INVALID"),
            ("battery-why", lambda r: r["samples"][0]["battery"].__setitem__(
                "why", {"x": 1}), "BATTERY_WHY_INVALID"),
            ("thermal-why", lambda r: r["samples"][0]["thermal"].__setitem__(
                "why", ["x"]), "THERMAL_WHY_INVALID"),
    ):
        record = base_record()
        mutate(record)
        try:
            expect_error(record, code)
        except Exception as exc:
            raise CheckFailure(f"ENUM_TYPE {label}: {exc}")
    # Huge integers must not crash numeric validation.
    for field in ("ambient_c", "battery_c", "charge_pct"):
        for huge in (10 ** 400, -(10 ** 400)):
            record = base_record()
            record["pre"][field] = huge
            expect_error(record, "INVALID_PRE_VALUE")
    raw = FIXTURE.read_text(encoding="utf-8")
    expect_invalid_bytes(raw.replace("22.5", "1e999", 1).encode("utf-8"),
                         "INVALID_PRE_VALUE")
    # Sanitized alias text rejects paths, addresses, bidi controls and
    # surrogate escapes without echoing values.
    for bad_text in ("/private/path", "user@example.com", "fixed value",
                     "\u202efixed", "\udc80"):
        record = base_record()
        record["match"]["radio"] = bad_text
        try:
            expect_error(record, "INVALID_TEXT")
        except Exception as exc:
            raise CheckFailure(f"SANITIZED_TEXT {bad_text!r}: {exc}")
    record = base_record()
    record["clock"] = "monotonic"
    expect_error(record, "CLOCK_INVALID")
    duplicate_nested = raw.replace('"t_ms": 930000',
                                   '"t_ms": 930000, "t_ms": 930000', 1)
    expect_invalid_bytes(duplicate_nested.encode("utf-8"), "DUPLICATE_KEY")
    fixture_bytes = FIXTURE.read_bytes()
    padded = fixture_bytes + b" " * (receipt.MAX_BYTES - len(fixture_bytes))
    result = receipt.validate_receipt(padded)
    check(result["labels"] == ["synthetic"], "BYTE_BOUNDARY_VALID")
    expect_invalid_bytes(padded + b" ", "EXCESS_SIZE")
    # Sample-count boundary: 5000 parses, 5001 fails before iteration.
    record = base_record()
    record["origin"] = "device"
    record["run"].update({"bots": 0, "cell": "zero"})
    record["exit"] = "aborted"
    for key in receipt.PHASE_KEYS:
        record["phase_ms"][key] = None if key != "start" else 0
    base_sample = {
        "t_ms": 0,
        "bots": {"online": 0, "active": 0},
        "proc": [{
            "role": "app", "gen": 1, "cpu_ms": 0, "rss_kb": 1,
            "pss_kb": 0, "uss_kb": 0, "swap_pss_kb": 0, "mem_why": None}],
        "battery": {"current_ua": None, "charge_counter_uah": None,
                    "temp_deci_c": None, "why": "not_sampled"},
        "thermal": {"status": None, "why": "not_sampled"},
    }
    record["samples"] = []
    for index in range(receipt.MAX_SAMPLES):
        sample = copy.deepcopy(base_sample)
        sample["t_ms"] = index
        record["samples"].append(sample)
    encoded = json.dumps(record, separators=(",", ":")).encode("utf-8")
    check(len(encoded) <= receipt.MAX_BYTES, f"SAMPLE_FIXTURE_SIZE {len(encoded)}")
    result = receipt.validate_receipt(encoded)
    check(result["declared_origin"] == "device", "SAMPLE_MAX_VALID")
    record["samples"].append(copy.deepcopy(base_sample))
    expect_error(record, "EXCESS_SAMPLES")


def check_phases_and_times():
    record = base_record()
    record["phase_ms"]["start"] = 1
    expect_error(record, "PHASE_START_INVALID")
    record = base_record()
    record["phase_ms"]["auth"] = 3000
    record["phase_ms"]["db"] = 4000
    expect_error(record, "PHASE_ORDER")
    record = base_record()
    record["samples"][1]["t_ms"] = record["samples"][0]["t_ms"]
    expect_error(record, "SAMPLE_TIME_ORDER")
    record = base_record()
    record["samples"][1]["t_ms"] = record["samples"][0]["t_ms"] - 1
    expect_error(record, "SAMPLE_TIME_ORDER")
    record = base_record()
    record["samples"][0]["t_ms"] = record["phase_ms"]["steady"] - 1
    expect_error(record, "SAMPLE_OUTSIDE_STEADY")
    record = base_record()
    record["samples"][-1]["t_ms"] = record["phase_ms"]["end"] + 1
    expect_error(record, "SAMPLE_OUTSIDE_STEADY")
    # Exact cadence boundary: 60 s is allowed; 60 s + 1 ms is a suspend gap.
    record = base_record()
    for index in range(1, 61):
        record["samples"][index]["t_ms"] = record["phase_ms"]["steady"] + \
            index * 60000
    record["samples"] = record["samples"][:31]
    record["phase_ms"]["end"] = record["phase_ms"]["steady"] + 30 * 60000
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check("SAMPLE_GAP" not in result["reasons"], "GAP_BOUNDARY_REJECTED")
    record["samples"][1]["t_ms"] += 1
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check("SAMPLE_GAP" in result["reasons"], "GAP_BOUNDARY_MISSED")
    # Missing phases/aborted runs are incomplete, not usable.
    record = build_record(origin="device")
    record["exit"] = "aborted"
    record["phase_ms"]["end"] = None
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check(result["labels"] == ["incomplete"] and
          "RUN_NOT_CLEAN" in result["reasons"] and
          "MISSING_PHASE" in result["reasons"], f"ABORTED {result}")
    record = build_record(origin="device")
    record["phase_ms"]["end"] = record["phase_ms"]["steady"] + 1799999
    record["samples"] = [sample for sample in record["samples"]
                         if sample["t_ms"] <= record["phase_ms"]["end"]]
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check(result["labels"] == ["incomplete"] and
          "STEADY_WINDOW_SHORT" in result["reasons"], "STEADY_SHORT")


def check_warmup_boundaries():
    for warmup, unstable in ((900000, False), (1800000, False),
                             (899999, True), (1800001, True)):
        record = build_record(
            origin="device", steady_ms=30000 + warmup, step_ms=60000)
        result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
        check(("WARMUP_OUT_OF_RANGE" in result["reasons"]) == unstable,
              f"WARMUP_BOUNDARY {warmup} {result['reasons']}")


def check_process_and_bot_rules():
    record = base_record()
    record["samples"][0]["proc"][0]["role"] = "auth"
    expect_error(record, "DUPLICATE_PROC_ROLE")
    record = base_record()
    record["samples"][0]["proc"][0]["gen"] = 0
    expect_error(record, "INVALID_INTEGER")
    record = base_record()
    record["samples"][1]["proc"][0]["cpu_ms"] = \
        record["samples"][0]["proc"][0]["cpu_ms"] - 1
    expect_error(record, "CPU_COUNTER_DECREASE")
    record = base_record()
    for sample in record["samples"][1:]:
        sample["proc"][0]["gen"] = 2
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check(result["labels"] == ["synthetic"] and
          "PROCESS_RESTART" in result["reasons"], "PROCESS_RESTART")
    record = base_record()
    record["samples"][0]["proc"][0]["gen"] = 2
    record["samples"][1]["proc"][0]["gen"] = 1
    expect_error(record, "PROCESS_GEN_DECREASE")
    record = base_record()
    record["samples"][0]["proc"][0]["uss_kb"] = 200000
    expect_error(record, "USS_GT_PSS")
    record = base_record()
    record["samples"][0]["proc"][0]["pss_kb"] = 200000
    expect_error(record, "PSS_GT_RSS")
    record = build_record(bots=0, cell="zero", origin="device")
    record["samples"][0]["bots"]["online"] = 1
    record["samples"][0]["bots"]["active"] = 0
    expect_error(record, "ZERO_BOT_ACTIVITY")
    record = base_record()
    record["samples"][0]["bots"]["active"] = 51
    expect_error(record, "ACTIVE_GT_ONLINE")
    record = build_record(bots=50, origin="device")
    record["samples"][0]["bots"]["online"] = 51
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check(result["labels"] == ["usable"], f"BOT_BOUNDARY_PASS {result}")
    record["samples"][0]["bots"]["online"] = 52
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check(result["labels"] == ["unstable"] and
          "BOT_COUNT_OFF_TARGET" in result["reasons"], "BOT_BOUNDARY_FAIL")
    # Requested 100 but only 60 online must not be summarized as 100.
    record = build_record(bots=100, cell="high", origin="device")
    for sample in record["samples"]:
        sample["bots"]["online"] = 60
        sample["bots"]["active"] = 50
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check(result["labels"] == ["unstable"] and
          result["summary"]["bots_requested"] == 100 and
          result["summary"]["bots_online_median"] == 60, "BOT_ACHIEVED")
    # Unavailable memory metrics require a reason and mark incomplete.
    record = build_record(origin="device")
    for sample in record["samples"]:
        proc = sample["proc"][0]
        proc.update({"rss_kb": None, "pss_kb": None, "uss_kb": None,
                     "swap_pss_kb": None, "mem_why": "denied"})
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check(result["labels"] == ["incomplete"] and
          "MEMORY_UNAVAILABLE" in result["reasons"] and
          result["summary"]["roles"]["app"]["memory_available"] is False,
          f"MEMORY_UNAVAILABLE {result}")
    record = build_record(origin="device")
    record["samples"][0]["proc"][0]["mem_why"] = "denied"
    expect_error(record, "WHY_WITH_VALUE")
    record = build_record(origin="device")
    record["samples"][0]["thermal"] = {
        "status": None, "why": "not_sampled"}
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check(result["labels"] == ["incomplete"] and
          "THERMAL_UNAVAILABLE" in result["reasons"], "THERMAL_UNAVAILABLE")
    record = build_record(origin="device")
    record["samples"][0]["proc"] = [
        proc for proc in record["samples"][0]["proc"]
        if proc["role"] != "world"]
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check("incomplete" in result["labels"] and
          "ROLE_MISSING" in result["reasons"], f"ROLE_MISSING {result}")
    record = build_record(origin="device")
    for sample in record["samples"]:
        for proc in sample["proc"]:
            proc["pss_kb"] = 0
            proc["uss_kb"] = 0
            proc["swap_pss_kb"] = 0
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check(result["labels"] == ["usable"], f"ZERO_PSS {result}")


def check_battery_rules():
    record = base_record()
    record["samples"][0]["battery"]["current_ua"] = None
    expect_error(record, "NULL_WITHOUT_WHY")
    record = base_record()
    record["samples"][0]["battery"]["why"] = "unsupported"
    expect_error(record, "WHY_WITH_VALUE")
    record = base_record()
    record["samples"][0]["battery"] = {
        "current_ua": None, "charge_counter_uah": None,
        "temp_deci_c": None, "why": "unsupported"}
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check(result["labels"] == ["synthetic"], "BATTERY_UNSUPPORTED")
    record = base_record()
    record["samples"][0]["battery"]["why"] = "other"
    expect_error(record, "BATTERY_WHY_INVALID")
    record = base_record()
    record["samples"][0]["battery"]["temp_deci_c"] = 3000
    expect_error(record, "INVALID_BATTERY")


def check_pss_drift():
    record = build_record(origin="device")
    count = len(record["samples"])
    for index, sample in enumerate(record["samples"]):
        delta = int(index * 20000 / (count - 1))
        for proc in sample["proc"]:
            proc["pss_kb"] += delta
            proc["rss_kb"] += delta
            proc["uss_kb"] += delta
    result = receipt.validate_receipt(json.dumps(record).encode("utf-8"))
    check("PSS_SLOPE_DRIFT" in result["reasons"], "PSS_DRIFT_MISSED")
    check(result["labels"] == ["unstable"], f"PSS_LABEL {result['labels']}")


def check_sets():
    cells = [(0, "zero"), (10, "low"), (25, "low"), (50, "default"),
             (100, "high")]
    records = []
    for block in range(1, 6):
        for position, (bots, cell) in enumerate(cells):
            records.append(build_record(
                bots=bots, block=block, position=position, cell=cell,
                seed=block, origin="device"))
    blobs = [json.dumps(record).encode("utf-8") for record in records]
    result = receipt.validate_set(blobs)
    check(result["labels"] == ["comparable"] and result["reasons"] == [],
          f"SET_VALID {result}")
    check(result["origin_authenticated"] is False, "SET_AUTH")
    reordered = receipt.validate_set(list(reversed(blobs)))
    check(result == reordered, "SET_ORDER_DEPENDENT")
    fixture_blobs = [json.dumps(build_record(
        bots=bots, block=block, position=position, cell=cell,
        seed=block, origin="fixture")).encode("utf-8")
        for block in range(1, 6)
        for position, (bots, cell) in enumerate(cells)]
    result = receipt.validate_set(fixture_blobs)
    check(result["labels"] == ["synthetic"], f"SET_FIXTURE {result['labels']}")
    check("comparable" not in result["labels"], "SET_FIXTURE_COMPARABLE")
    mixed = [json.dumps(build_record(
        bots=bots, block=block, position=position, cell=cell,
        seed=block,
        origin="fixture" if index == 0 else "device")).encode("utf-8")
        for index, (block, position, (bots, cell)) in enumerate(
            ((block, position, (bots, cell))
             for block in range(1, 6)
             for position, (bots, cell) in enumerate(cells)))]
    result = receipt.validate_set(mixed)
    check("MIXED_ORIGIN" in result["reasons"] and
          "SYNTHETIC_INPUT" in result["reasons"] and
          "comparable" not in result["labels"], f"SET_MIXED {result}")
    # Match-field mismatches.
    mismatch = copy.deepcopy(records)
    mismatch[0]["match"]["power"] = "charging"
    result = receipt.validate_set([json.dumps(item).encode("utf-8")
                                   for item in mismatch])
    check("MISMATCH_POWER" in result["reasons"] and
          "comparable" not in result["labels"], "SET_MATCH_POWER")
    mismatch = copy.deepcopy(records)
    mismatch[0]["match"]["build"] = "B"
    result = receipt.validate_set([json.dumps(item).encode("utf-8")
                                   for item in mismatch])
    check("MISMATCH_BUILD" in result["reasons"], "SET_MATCH_BUILD")
    # Missing zero cell.
    no_zero = [blob for blob, record in zip(blobs, records)
               if record["run"]["bots"] != 0]
    result = receipt.validate_set(no_zero)
    check("MISSING_ZERO_CELL" in result["reasons"] and
          "INCOMPLETE_BLOCK" in result["reasons"], "SET_MISSING_ZERO")
    # Fewer than five blocks.
    four = [blob for blob, record in zip(blobs, records)
            if record["run"]["block"] <= 4]
    result = receipt.validate_set(four)
    check("FEWER_THAN_FIVE_BLOCKS" in result["reasons"], "SET_FOUR_BLOCKS")
    # Duplicate block position and duplicate bot cell.
    dup_pos = copy.deepcopy(records)
    dup_pos[1]["run"]["position"] = dup_pos[0]["run"]["position"]
    result = receipt.validate_set([json.dumps(item).encode("utf-8")
                                   for item in dup_pos])
    check("DUPLICATE_BLOCK_POSITION" in result["reasons"], "SET_DUP_POS")
    dup_cell = copy.deepcopy(records)
    dup_cell[1]["run"]["bots"] = 0
    dup_cell[1]["run"]["cell"] = "zero"
    for sample in dup_cell[1]["samples"]:
        sample["bots"]["online"] = 0
        sample["bots"]["active"] = 0
    result = receipt.validate_set([json.dumps(item).encode("utf-8")
                                   for item in dup_cell])
    check("DUPLICATE_BLOCK_CELL" in result["reasons"], "SET_DUP_CELL")
    custom = copy.deepcopy(records)
    custom[0]["run"]["cell"] = "custom"
    result = receipt.validate_set([json.dumps(item).encode("utf-8")
                                   for item in custom])
    check("CUSTOM_CELL" in result["reasons"] and
          "comparable" not in result["labels"], "SET_CUSTOM_CELL")
    unstable = copy.deepcopy(records)
    unstable[3]["samples"][0]["bots"]["online"] = 1
    unstable[3]["samples"][0]["bots"]["active"] = 0
    result = receipt.validate_set([json.dumps(item).encode("utf-8")
                                   for item in unstable])
    check("RUN_NOT_USABLE" in result["reasons"] and
          "comparable" not in result["labels"], "SET_RUN_NOT_USABLE")
    for field, value in (("build", "B"), ("config", "B"), ("data", "B"),
                         ("device", "D2"), ("sdk", 35), ("power", "charging"),
                         ("screen", "on"), ("radio", "other")):
        pair = copy.deepcopy(records[:2])
        pair[0]["match"][field] = value
        result = receipt.validate_set([json.dumps(item).encode("utf-8")
                                       for item in pair])
        reason = "MISMATCH_" + field.upper()
        check(reason in result["reasons"] and
              "comparable" not in result["labels"],
              f"SET_MATCH_{field.upper()} {result['reasons']}")
    seed_mismatch = copy.deepcopy(records)
    seed_mismatch[1]["run"]["seed"] = 999
    result = receipt.validate_set([json.dumps(item).encode("utf-8")
                                   for item in seed_mismatch])
    check("BLOCK_SEED_MISMATCH" in result["reasons"], "SET_SEED_MISMATCH")
    result = receipt.validate_set([blobs[0], blobs[0]])
    check("DUPLICATE_BLOCK_POSITION" in result["reasons"] and
          "DUPLICATE_BLOCK_CELL" in result["reasons"], "SET_DUPLICATE_RUN")
    try:
        receipt.validate_set([])
    except receipt.ReceiptError as exc:
        check(str(exc) == "EMPTY_SET", f"SET_EMPTY {exc}")
    else:
        raise CheckFailure("EMPTY_SET_ACCEPTED")


def check_cli():
    proc = subprocess.run(
        [sys.executable, str(REPO / "tools/companion_scaling_receipt.py"),
         "validate", str(FIXTURE)], capture_output=True, text=True, timeout=60)
    check(proc.returncode == 0, f"CLI_VALID_RC {proc.stdout} {proc.stderr}")
    output = json.loads(proc.stdout)
    check(output["labels"] == ["synthetic"], "CLI_VALID_LABEL")
    bad = base_record()
    bad["extra"] = "secret-sentinel-value"
    proc = subprocess.run(
        [sys.executable, str(REPO / "tools/companion_scaling_receipt.py"),
         "validate", "/dev/stdin"], input=json.dumps(bad),
        capture_output=True, text=True, timeout=60)
    check(proc.returncode != 0 and
          "SCALING_RECEIPT_FAIL code=UNKNOWN_FIELD" in proc.stdout,
          f"CLI_INVALID {proc.stdout} {proc.stderr}")
    check("secret-sentinel-value" not in proc.stdout + proc.stderr,
          "CLI_ECHOED_VALUE")


def main():
    check_valid_and_summary()
    check_parsing_and_structure()
    check_phases_and_times()
    check_warmup_boundaries()
    check_process_and_bot_rules()
    check_battery_rules()
    check_pss_drift()
    check_sets()
    check_cli()
    print("COMPANION_SCALING_RECEIPT_CHECK_PASS host_only=yes fixture_only=yes "
          "physical=no")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except CheckFailure as exc:
        print(f"COMPANION_SCALING_RECEIPT_CHECK_FAIL: {exc}")
        sys.exit(1)
    except Exception as exc:
        print(f"COMPANION_SCALING_RECEIPT_CHECK_FAIL: "
              f"{type(exc).__name__}: {exc}")
        sys.exit(1)
