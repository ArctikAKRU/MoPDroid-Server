#!/usr/bin/env python3
"""Validate sanitized host/device resource-scaling receipts.

Host preparation only: this module has no clock, network, device or file
discovery. It validates aggregate receipts and labels fixture-origin data as
synthetic; fixture validation never establishes device resource behavior.
"""
import argparse
import json
import math
import re
import statistics
import sys
from pathlib import Path

SCHEMA = 1
MAX_BYTES = 4 * 1024 * 1024
MAX_SAMPLES = 5000
MAX_DEPTH = 16
TEXT_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
MIN_WARMUP_MS = 15 * 60 * 1000
MAX_WARMUP_MS = 30 * 60 * 1000
MIN_STEADY_MS = 30 * 60 * 1000
MAX_SAMPLE_GAP_MS = 60 * 1000
CPU_PCT_STEP_MS = 5 * 60 * 1000
PSS_DRIFT_LIMIT = 0.01
BOT_COUNTS = frozenset({0, 10, 25, 50, 100})
ROLES = ("app", "database", "auth", "world", "other")
REQUIRED_ROLES = ("app", "database", "auth", "world")
UNAVAILABLE_WHY = frozenset({"unsupported", "denied", "failed",
                             "not_sampled"})
EXIT_VALUES = frozenset({"clean", "aborted", "failed"})
ORIGINS = frozenset({"fixture", "device"})
POWERS = frozenset({"unplugged", "charging"})
SCREENS = frozenset({"off", "on"})
CELLS = frozenset({"zero", "low", "default", "high", "endurance", "custom"})
ROOT_KEYS = frozenset({
    "schema", "clock", "origin", "run", "match", "pre", "phase_ms",
    "samples", "exit"})
RUN_KEYS = frozenset({"block", "position", "cell", "bots", "seed"})
MATCH_KEYS = frozenset({
    "build", "config", "data", "device", "sdk", "power", "screen", "radio"})
PRE_KEYS = frozenset({"ambient_c", "battery_c", "charge_pct", "thermal"})
PHASE_KEYS = frozenset({"start", "db", "auth", "world", "steady", "end"})
SAMPLE_KEYS = frozenset({"t_ms", "bots", "proc", "battery", "thermal"})
BOTS_KEYS = frozenset({"online", "active"})
PROC_KEYS = frozenset({
    "role", "gen", "cpu_ms", "rss_kb", "pss_kb", "uss_kb",
    "swap_pss_kb", "mem_why"})
BATTERY_KEYS = frozenset({
    "current_ua", "charge_counter_uah", "temp_deci_c", "why"})
THERMAL_KEYS = frozenset({"status", "why"})


class ReceiptError(Exception):
    pass


def fail(code):
    raise ReceiptError(code)


def is_int(value):
    return isinstance(value, int) and not isinstance(value, bool)


def is_number(value):
    if not isinstance(value, (int, float)) or isinstance(value, bool):
        return False
    try:
        return math.isfinite(value)
    except OverflowError:
        return False


def reject_constant(_value):
    fail("NON_FINITE_NUMBER")


def object_pairs(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            fail("DUPLICATE_KEY")
        result[key] = value
    return result


def check_depth(value, depth=0):
    if depth > MAX_DEPTH:
        fail("EXCESS_DEPTH")
    if isinstance(value, dict):
        for item in value.values():
            check_depth(item, depth + 1)
    elif isinstance(value, list):
        for item in value:
            check_depth(item, depth + 1)


def parse_receipt(data):
    if not isinstance(data, (bytes, bytearray)):
        fail("INPUT_NOT_BYTES")
    if len(data) > MAX_BYTES:
        fail("EXCESS_SIZE")
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        fail("INVALID_UTF8")
    try:
        parsed = json.loads(
            text, object_pairs_hook=object_pairs,
            parse_constant=reject_constant)
    except ReceiptError:
        raise
    except (ValueError, RecursionError):
        fail("INVALID_JSON")
    check_depth(parsed)
    return parsed


def require_object(value, keys, label):
    if not isinstance(value, dict):
        fail("TYPE_" + label.upper())
    if set(value) != set(keys):
        unknown = set(value) - set(keys)
        missing = set(keys) - set(value)
        if unknown:
            fail("UNKNOWN_FIELD")
        if missing:
            fail("MISSING_FIELD")
        fail("KEYS_" + label.upper())
    return value


def require_enum(value, allowed, code):
    if not isinstance(value, str) or value not in allowed:
        fail(code)
    return value


def require_text(value):
    if not isinstance(value, str) or TEXT_RE.fullmatch(value) is None:
        fail("INVALID_TEXT")
    return value


def require_range(value, low, high):
    if not is_int(value) or value < low or value > high:
        fail("INVALID_INTEGER")
    return value


def validate_run_schema(root):
    require_object(root, ROOT_KEYS, "root")
    if not is_int(root["schema"]) or root["schema"] != SCHEMA:
        fail("SCHEMA_INVALID")
    require_enum(root["clock"], {"elapsed_realtime_including_suspend"},
                 "CLOCK_INVALID")
    origin = require_enum(root["origin"], ORIGINS, "ORIGIN_INVALID")
    run = require_object(root["run"], RUN_KEYS, "run")
    require_range(run["block"], 1, 100000)
    require_range(run["position"], 0, 1000)
    require_enum(run["cell"], CELLS, "CELL_INVALID")
    bots = require_range(run["bots"], 0, 1000)
    require_range(run["seed"], 0, 2 ** 63 - 1)
    if run["cell"] == "zero" and bots != 0:
        fail("CELL_BOT_MISMATCH")
    if run["cell"] == "low" and bots not in (10, 25):
        fail("CELL_BOT_MISMATCH")
    if run["cell"] == "default" and bots != 50:
        fail("CELL_BOT_MISMATCH")
    if run["cell"] == "high" and bots != 100:
        fail("CELL_BOT_MISMATCH")
    if run["cell"] == "endurance" and bots not in (0, 50):
        fail("CELL_BOT_MISMATCH")
    match = require_object(root["match"], MATCH_KEYS, "match")
    for field in ("build", "config", "data", "device", "radio"):
        require_text(match[field])
    require_range(match["sdk"], 1, 1000)
    require_enum(match["power"], POWERS, "POWER_INVALID")
    require_enum(match["screen"], SCREENS, "SCREEN_INVALID")
    pre = require_object(root["pre"], PRE_KEYS, "pre")
    for field in ("ambient_c", "battery_c"):
        if not is_number(pre[field]) or abs(pre[field]) > 200:
            fail("INVALID_PRE_VALUE")
    if not is_number(pre["charge_pct"]) or pre["charge_pct"] < 0 or \
            pre["charge_pct"] > 100:
        fail("INVALID_PRE_VALUE")
    require_range(pre["thermal"], 0, 6)
    phases = require_object(root["phase_ms"], PHASE_KEYS, "phase")
    for field in PHASE_KEYS:
        value = phases[field]
        if value is not None and (not is_int(value) or value < 0 or
                                  value > 10 ** 12):
            fail("INVALID_PHASE")
    if phases["start"] != 0:
        fail("PHASE_START_INVALID")
    if not isinstance(root["samples"], list):
        fail("TYPE_SAMPLES")
    if len(root["samples"]) > MAX_SAMPLES:
        fail("EXCESS_SAMPLES")
    require_enum(root["exit"], EXIT_VALUES, "EXIT_INVALID")
    return bots


def validate_samples(root, bots):
    previous_t = None
    previous_cpu = {}
    previous_gen = {}
    phase = root["phase_ms"]
    steady = phase["steady"]
    end = phase["end"]
    bot_tolerance = max(1, bots * 0.02)
    unstable = set()
    incomplete = set()
    for index, sample in enumerate(root["samples"]):
        require_object(sample, SAMPLE_KEYS, "sample")
        t_ms = require_range(sample["t_ms"], 0, 10 ** 12)
        if previous_t is not None:
            if t_ms <= previous_t:
                fail("SAMPLE_TIME_ORDER")
            if t_ms - previous_t > MAX_SAMPLE_GAP_MS:
                unstable.add("SAMPLE_GAP")
        previous_t = t_ms
        if steady is not None and (t_ms < steady or
                                   (end is not None and t_ms > end)):
            fail("SAMPLE_OUTSIDE_STEADY")
        bots_sample = require_object(sample["bots"], BOTS_KEYS, "bots")
        online = require_range(bots_sample["online"], 0, 10000)
        active = require_range(bots_sample["active"], 0, 10000)
        if active > online:
            fail("ACTIVE_GT_ONLINE")
        if bots == 0 and online != 0:
            fail("ZERO_BOT_ACTIVITY")
        if bots > 0 and abs(online - bots) > bot_tolerance:
            unstable.add("BOT_COUNT_OFF_TARGET")
        procs = sample["proc"]
        if not isinstance(procs, list) or not procs:
            fail("PROC_LIST_INVALID")
        seen_roles = set()
        for proc in procs:
            require_object(proc, PROC_KEYS, "proc")
            role = require_enum(proc["role"], ROLES, "ROLE_INVALID")
            if role in seen_roles:
                fail("DUPLICATE_PROC_ROLE")
            seen_roles.add(role)
            gen = require_range(proc["gen"], 1, 10 ** 9)
            cpu_ms = require_range(proc["cpu_ms"], 0, 10 ** 15)
            memory = (proc["rss_kb"], proc["pss_kb"], proc["uss_kb"],
                      proc["swap_pss_kb"])
            if proc["mem_why"] is None:
                if any(not is_int(value) for value in memory):
                    fail("NULL_WITHOUT_WHY")
                rss = require_range(memory[0], 1, 10 ** 12)
                pss = require_range(memory[1], 0, 10 ** 12)
                uss = require_range(memory[2], 0, 10 ** 12)
                require_range(memory[3], 0, 10 ** 12)
                if uss > pss * 1.05 + 4096:
                    fail("USS_GT_PSS")
                if pss > rss * 1.05 + 4096:
                    fail("PSS_GT_RSS")
            else:
                require_enum(proc["mem_why"], UNAVAILABLE_WHY,
                             "MEM_WHY_INVALID")
                if any(value is not None for value in memory):
                    fail("WHY_WITH_VALUE")
                incomplete.add("MEMORY_UNAVAILABLE")
            if role in previous_cpu:
                if gen < previous_gen[role]:
                    fail("PROCESS_GEN_DECREASE")
                if gen == previous_gen[role]:
                    if cpu_ms < previous_cpu[role]:
                        fail("CPU_COUNTER_DECREASE")
                elif index > 0:
                    unstable.add("PROCESS_RESTART")
            previous_cpu[role] = cpu_ms
            previous_gen[role] = gen
        if root["exit"] == "clean" and not set(REQUIRED_ROLES) <= seen_roles:
            incomplete.add("ROLE_MISSING")
        battery = require_object(sample["battery"], BATTERY_KEYS, "battery")
        values = (battery["current_ua"], battery["charge_counter_uah"],
                  battery["temp_deci_c"])
        if battery["why"] is None:
            if any(not is_int(value) for value in values):
                fail("NULL_WITHOUT_WHY")
            if battery["current_ua"] < -10 ** 9 or battery["current_ua"] > 10 ** 9:
                fail("INVALID_BATTERY")
            if battery["charge_counter_uah"] < 0 or \
                    battery["charge_counter_uah"] > 10 ** 12:
                fail("INVALID_BATTERY")
            if battery["temp_deci_c"] < -500 or \
                    battery["temp_deci_c"] > 2000:
                fail("INVALID_BATTERY")
        else:
            require_enum(battery["why"], UNAVAILABLE_WHY,
                         "BATTERY_WHY_INVALID")
            if any(value is not None for value in values):
                fail("WHY_WITH_VALUE")
        thermal = require_object(sample["thermal"], THERMAL_KEYS, "thermal")
        if thermal["why"] is None:
            require_range(thermal["status"], 0, 6)
        else:
            require_enum(thermal["why"], UNAVAILABLE_WHY,
                         "THERMAL_WHY_INVALID")
            if thermal["status"] is not None:
                fail("WHY_WITH_VALUE")
            incomplete.add("THERMAL_UNAVAILABLE")
    return unstable, incomplete


def pss_drift_unstable(samples):
    if len(samples) < 2:
        return False
    points = []
    for sample in samples:
        total = 0
        for proc in sample["proc"]:
            if proc["pss_kb"] is None or proc["swap_pss_kb"] is None:
                return False
            total += proc["pss_kb"] + proc["swap_pss_kb"]
        points.append((sample["t_ms"], total))
    median = statistics.median(value for _, value in points)
    if median <= 0:
        return False
    x_values = [t for t, _ in points]
    y_values = [value for _, value in points]
    x_mean = sum(x_values) / len(x_values)
    y_mean = sum(y_values) / len(y_values)
    denominator = sum((x - x_mean) ** 2 for x in x_values)
    if denominator <= 0:
        return False
    slope = sum((x - x_mean) * (y - y_mean)
                for x, y in zip(x_values, y_values)) / denominator
    per_step = slope * CPU_PCT_STEP_MS
    return abs(per_step) >= median * PSS_DRIFT_LIMIT


def summarize(root):
    samples = root["samples"]
    roles = {}
    for role in ROLES:
        rss_values = []
        pss_values = []
        uss_values = []
        cpu_total = 0
        for sample in samples:
            for proc in sample["proc"]:
                if proc["role"] == role and proc["pss_kb"] is not None:
                    rss_values.append(proc["rss_kb"])
                    pss_values.append(proc["pss_kb"])
                    uss_values.append(proc["uss_kb"])
        entries = [(sample, proc) for sample in samples
                   for proc in sample["proc"] if proc["role"] == role]
        if not entries:
            continue
        first_sample, first = entries[0]
        last_sample, last = entries[-1]
        span_ms = last_sample["t_ms"] - first_sample["t_ms"]
        if (span_ms > 0 and last["gen"] == first["gen"] and
                last["cpu_ms"] >= first["cpu_ms"]):
            cpu_total = last["cpu_ms"] - first["cpu_ms"]
        roles[role] = {
            "memory_available": bool(rss_values),
            "rss_kb_median": (statistics.median(rss_values)
                              if rss_values else None),
            "pss_kb_median": (statistics.median(pss_values)
                              if pss_values else None),
            "uss_kb_median": (statistics.median(uss_values)
                              if uss_values else None),
            "cpu_ms_delta": cpu_total,
            "cpu_pct_one_core": round(
                cpu_total * 1000.0 / span_ms, 3) if span_ms > 0 else 0.0,
        }
    online = statistics.median(
        sample["bots"]["online"] for sample in samples) if samples else None
    active = statistics.median(
        sample["bots"]["active"] for sample in samples) if samples else None
    phase = root["phase_ms"]
    return {
        "sample_count": len(samples),
        "bots_requested": root["run"]["bots"],
        "bots_online_median": online,
        "bots_active_median": active,
        "warmup_ms": None if phase["world"] is None or phase["steady"] is None
        else phase["steady"] - phase["world"],
        "steady_ms": None if phase["steady"] is None or phase["end"] is None
        else phase["end"] - phase["steady"],
        "roles": roles,
    }


def validate_parsed(root):
    bots = validate_run_schema(root)
    phase = root["phase_ms"]
    incomplete = set()
    unstable = set()
    if root["exit"] != "clean":
        incomplete.add("RUN_NOT_CLEAN")
    present = [phase[field] for field in
               ("start", "db", "auth", "world", "steady", "end")]
    if any(value is None for value in present):
        incomplete.add("MISSING_PHASE")
    else:
        for earlier, later in zip(present, present[1:]):
            if later < earlier:
                fail("PHASE_ORDER")
        warmup = phase["steady"] - phase["world"]
        steady = phase["end"] - phase["steady"]
        if warmup < MIN_WARMUP_MS or warmup > MAX_WARMUP_MS:
            unstable.add("WARMUP_OUT_OF_RANGE")
        if steady < MIN_STEADY_MS:
            incomplete.add("STEADY_WINDOW_SHORT")
    sample_unstable, sample_incomplete = validate_samples(root, bots)
    unstable |= sample_unstable
    incomplete |= sample_incomplete
    if not root["samples"] and root["exit"] == "clean":
        incomplete.add("NO_SAMPLES")
    if (root["exit"] == "clean" and root["samples"] and
            pss_drift_unstable(root["samples"])):
        unstable.add("PSS_SLOPE_DRIFT")
    labels = []
    if root["origin"] == "fixture":
        labels.append("synthetic")
    else:
        if incomplete:
            labels.append("incomplete")
        if unstable:
            labels.append("unstable")
        if not incomplete and not unstable:
            labels.append("usable")
    reasons = sorted(incomplete | unstable)
    return {
        "labels": labels,
        "reasons": reasons,
        "declared_origin": root["origin"],
        "origin_authenticated": False,
        "summary": summarize(root),
    }


def validate_receipt(data):
    return validate_parsed(parse_receipt(data))


def validate_set(receipts):
    if not isinstance(receipts, list) or not receipts:
        fail("EMPTY_SET")
    parsed = [parse_receipt(data) for data in receipts]
    results = [validate_parsed(item) for item in parsed]
    reasons = set()
    origins = {root["origin"] for root in parsed}
    if "fixture" in origins:
        reasons.add("SYNTHETIC_INPUT")
    if len(origins) > 1:
        reasons.add("MIXED_ORIGIN")
    match_fields = MATCH_KEYS
    first_match = parsed[0]["match"]
    for field in match_fields:
        if any(root["match"][field] != first_match[field] for root in parsed):
            reasons.add("MISMATCH_" + field.upper())
    blocks = {}
    for root in parsed:
        run = root["run"]
        blocks.setdefault(run["block"], []).append(root)
    for result in results:
        for reason in result["reasons"]:
            reasons.add(reason)
    if len(blocks) < 5:
        reasons.add("FEWER_THAN_FIVE_BLOCKS")
    for block, roots in sorted(blocks.items()):
        positions = [root["run"]["position"] for root in roots]
        if len(set(positions)) != len(positions):
            reasons.add("DUPLICATE_BLOCK_POSITION")
        if len({root["run"]["seed"] for root in roots}) > 1:
            reasons.add("BLOCK_SEED_MISMATCH")
        bot_counts = [root["run"]["bots"] for root in roots]
        if len(set(bot_counts)) != len(bot_counts):
            reasons.add("DUPLICATE_BLOCK_CELL")
        present = {root["run"]["bots"] for root in roots
                   if root["run"]["cell"] != "custom"}
        if 0 not in present:
            reasons.add("MISSING_ZERO_CELL")
        if not BOT_COUNTS <= present:
            reasons.add("INCOMPLETE_BLOCK")
        for root in roots:
            run = root["run"]
            if run["cell"] == "custom":
                reasons.add("CUSTOM_CELL")
    if any(result["labels"] != ["usable"] for result in results):
        reasons.add("RUN_NOT_USABLE")
    labels = []
    if "fixture" in origins:
        labels.append("synthetic")
    else:
        if reasons:
            labels.append("incomplete")
        else:
            labels.append("comparable")
    return {
        "labels": labels,
        "reasons": sorted(reasons),
        "declared_origins": sorted(origins),
        "origin_authenticated": False,
        "blocks": sorted(blocks),
        "runs": len(parsed),
        "results": sorted(
            ({"labels": result["labels"], "reasons": result["reasons"]}
             for result in results),
            key=lambda item: (item["labels"], item["reasons"])),
    }


def validate_set_bytes(items):
    return validate_set(items)


def read_bytes(path):
    try:
        data = Path(path).read_bytes()
    except OSError:
        fail("FILE_UNREADABLE")
    return data


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("validate", "validate-set"))
    parser.add_argument("files", nargs="+")
    args = parser.parse_args()
    try:
        if args.mode == "validate":
            if len(args.files) != 1:
                fail("USAGE_SINGLE_FILE")
            result = validate_receipt(read_bytes(args.files[0]))
        else:
            result = validate_set_bytes(
                [read_bytes(path) for path in args.files])
        print(json.dumps(result, sort_keys=True, separators=(",", ":")))
        return 0
    except ReceiptError as exc:
        print("SCALING_RECEIPT_FAIL code=" + str(exc))
        return 1
    except Exception:
        print("SCALING_RECEIPT_FAIL code=INTERNAL")
        return 1


if __name__ == "__main__":
    sys.exit(main())
