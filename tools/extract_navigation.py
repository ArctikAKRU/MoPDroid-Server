#!/usr/bin/env python3
"""Resumable map/vmap/mmap extraction pipeline for selected map IDs."""
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

TOOL_RELS = {
    "mapextractor": "map_extractor/mapextractor",
    "vmap4extractor": "vmap4_extractor/vmap4extractor",
    "vmap4assembler": "vmap4_assembler/vmap4assembler",
    "mmaps_generator": "mmaps_generator/mmaps_generator",
}
TOOLS_DIR = Path(__file__).resolve().parent


class ExtractError(Exception):
    pass


def sha256_file(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def parse_map_ids(values, files):
    tokens = []
    for value in values:
        tokens.extend(part.strip() for part in value.split(","))
    for name in files:
        try:
            text = Path(name).read_text(encoding="utf-8")
        except OSError as exc:
            raise ExtractError(f"MAPS_FILE_UNREADABLE {name}: {exc}") from exc
        for line in text.splitlines():
            line = line.split("#", 1)[0]
            for part in line.replace(",", " ").split():
                tokens.append(part.strip())
    map_ids = set()
    for token in tokens:
        if not token:
            continue
        try:
            map_id = int(token)
        except ValueError as exc:
            raise ExtractError(f"INVALID_MAP_ID {token!r}") from exc
        if map_id < 0 or map_id > 999999:
            raise ExtractError(f"INVALID_MAP_ID {token!r}")
        map_ids.add(map_id)
    if not map_ids:
        raise ExtractError("NO_MAPS_SELECTED")
    return sorted(map_ids)


def resolve_tools(tool_dir):
    tool_dir = Path(tool_dir).resolve()
    tools = {}
    for name, rel in TOOL_RELS.items():
        path = tool_dir / rel
        if not path.is_file() or not os.access(path, os.X_OK):
            raise ExtractError(f"MISSING_TOOL {name} {path}")
        tools[name] = path
    return tools


def command_signature(parts):
    payload = json.dumps(parts, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


class State:
    def __init__(self, path, resume):
        self.path = path
        self.resume = resume
        self.entries = {}
        if path.is_file():
            try:
                obj = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError) as exc:
                raise ExtractError(f"STATE_UNREADABLE {path}: {exc}") from exc
            if not isinstance(obj, dict) or not isinstance(obj.get("stages"), dict):
                raise ExtractError(f"STATE_INVALID {path}")
            self.entries = obj["stages"]

    def complete(self, key, signature, verify):
        if not self.resume:
            return False
        entry = self.entries.get(key)
        if not isinstance(entry, dict) or entry.get("signature") != signature:
            return False
        return bool(verify())

    def mark(self, key, signature):
        self.entries[key] = {"signature": signature}
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_name(self.path.name + ".tmp")
        tmp.write_text(
            json.dumps({"schema": "loa-extract-state/v1", "stages": self.entries},
                       indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        tmp.replace(self.path)


def run_logged(stage, cmd, cwd, log_path):
    log_path.parent.mkdir(parents=True, exist_ok=True)
    with log_path.open("wb") as log:
        proc = subprocess.run(
            [str(part) for part in cmd], cwd=str(cwd), stdin=subprocess.DEVNULL,
            stdout=log, stderr=subprocess.STDOUT, check=False)
    if proc.returncode != 0:
        tail = ""
        try:
            text = log_path.read_text(encoding="utf-8", errors="replace")
            tail = "\n".join(text.splitlines()[-5:])
        except OSError:
            pass
        detail = f" log={log_path} tail={tail!r}" if tail else f" log={log_path}"
        raise ExtractError(f"COMMAND_FAILED stage={stage} rc={proc.returncode}{detail}")


def ensure_dir(path, label):
    path = Path(path)
    if path.is_symlink():
        raise ExtractError(f"SYMLINK_DIR {label} {path}")
    if path.exists() and not path.is_dir():
        raise ExtractError(f"NOT_DIRECTORY {label} {path}")
    path.mkdir(parents=True, exist_ok=True)
    return path


def run_pipeline(args):
    map_ids = parse_map_ids(args.map, args.maps_file)
    mpq_root = Path(args.mpq_root)
    if not mpq_root.is_dir():
        raise ExtractError(f"MISSING_MPQ_ROOT {mpq_root}")
    if not (mpq_root / "Data").is_dir():
        raise ExtractError(f"MISSING_MPQ_DATA {mpq_root / 'Data'}")
    tools = resolve_tools(args.tool_dir)
    data_dir = Path(args.data_dir).resolve()
    work_dir = Path(args.work_dir).resolve()
    if work_dir == data_dir or data_dir in work_dir.parents:
        raise ExtractError("WORK_DIR_INSIDE_DATA_DIR")
    ensure_dir(data_dir, "data")
    ensure_dir(work_dir, "work")
    logs_dir = ensure_dir(work_dir / "logs", "logs")
    maps_dir = ensure_dir(data_dir / "maps", "maps")
    vmaps_dir = ensure_dir(data_dir / "vmaps", "vmaps")
    mmaps_dir = ensure_dir(data_dir / "mmaps", "mmaps")
    state = State(work_dir / "state.json", args.resume)
    tool_hashes = {name: sha256_file(path) for name, path in tools.items()}

    map_signatures = {}
    for map_id in map_ids:
        sig = command_signature([
            "map", map_id, str(mpq_root), tool_hashes["mapextractor"]])
        map_signatures[map_id] = sig
        key = f"map:{map_id}"

        def has_maps(map_id=map_id):
            return any((maps_dir / f"{map_id:04d}_{y:02d}_{x:02d}.map").is_file()
                       for y in range(64) for x in range(64))

        if state.complete(key, sig, has_maps):
            continue
        run_logged(
            f"map:{map_id}",
            [tools["mapextractor"], "-i", str(mpq_root), "-o", str(data_dir),
             "-e", "3", "-m", str(map_id)],
            data_dir, logs_dir / f"map_{map_id:04d}.log")
        if not has_maps():
            raise ExtractError(f"NO_MAP_OUTPUT map={map_id}")
        state.mark(key, sig)

    vmap_sig = command_signature([
        "vmaps", map_ids, str(mpq_root),
        tool_hashes["vmap4extractor"], tool_hashes["vmap4assembler"]])
    vmaps_key = "vmaps"

    def has_vmaps():
        return any((vmaps_dir / f"{map_id:04d}.vmtree").is_file()
                   for map_id in map_ids)

    if not state.complete(vmaps_key, vmap_sig, has_vmaps):
        scratch = work_dir / "vmap-scratch"
        if scratch.exists():
            if scratch.is_symlink():
                raise ExtractError(f"SYMLINK_DIR scratch {scratch}")
            shutil.rmtree(scratch)
        ensure_dir(scratch, "scratch")
        run_logged(
            "vmap4extractor",
            [tools["vmap4extractor"], "-d", str(mpq_root / "Data"),
             "-m", ",".join(str(map_id) for map_id in map_ids),
             "--skipGameobjects"],
            scratch, logs_dir / "vmap4extractor.log")
        run_logged(
            "vmap4assembler",
            [tools["vmap4assembler"], str(scratch / "Buildings"), str(vmaps_dir)],
            scratch, logs_dir / "vmap4assembler.log")
        if not any(vmaps_dir.iterdir()):
            raise ExtractError("NO_VMAP_OUTPUT")
        state.mark(vmaps_key, vmap_sig)

    liquid_dbc = data_dir / "dbc" / "LiquidType.dbc"
    if not liquid_dbc.is_file():
        raise ExtractError(f"MISSING_LIQUID_DBC {liquid_dbc}")
    reports_dir = ensure_dir(work_dir / "skip-reports", "skip-reports")
    mmap_signatures = {}
    for map_id in map_ids:
        sig = command_signature([
            "mmaps", map_id, args.threads, tool_hashes["mmaps_generator"],
            map_signatures[map_id], vmap_sig])
        mmap_signatures[map_id] = sig
        key = f"mmap:{map_id}"
        report_path = reports_dir / f"{map_id:04d}.txt"

        def has_report(report_path=report_path):
            return report_path.is_file()

        if state.complete(key, sig, has_report):
            continue
        run_logged(
            f"mmap:{map_id}",
            [tools["mmaps_generator"], str(map_id),
             "--threads", str(args.threads), "--skipReport", str(report_path)],
            data_dir, logs_dir / f"mmap_{map_id:04d}.log")
        if not report_path.is_file():
            raise ExtractError(f"MISSING_SKIP_REPORT map={map_id}")
        state.mark(key, sig)

    report_lines = []
    for map_id in map_ids:
        report_path = reports_dir / f"{map_id:04d}.txt"
        try:
            lines = [line.strip() for line in report_path.read_text(
                encoding="utf-8").splitlines() if line.strip()]
        except OSError as exc:
            raise ExtractError(f"SKIP_REPORT_UNREADABLE {report_path}: {exc}") from exc
        report_lines.extend(lines)
    merged_report = work_dir / "skip-report.txt"
    merged_report.write_text(
        ("\n".join(sorted(report_lines)) + "\n") if report_lines else "",
        encoding="utf-8")

    audit_output = work_dir / "mmap-audit.json"
    audit_cmd = [sys.executable, str(TOOLS_DIR / "mmap_audit.py"),
                 "--data-dir", str(data_dir),
                 "--skip-report", str(merged_report),
                 "--output", str(audit_output)]
    for tile in args.required_tile:
        audit_cmd.extend(["--required-tile", tile])
    run_logged("mmap_audit", audit_cmd, work_dir, logs_dir / "mmap_audit.log")

    try:
        audit = json.loads(audit_output.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise ExtractError(f"AUDIT_REPORT_INVALID {exc}") from exc
    if audit.get("result") != "pass":
        raise ExtractError(f"AUDIT_FAILED {audit_output}")
    counts = audit.get("counts", {})
    print(f"EXTRACTION_PASS maps={len(map_ids)} audit_maps={counts.get('maps')} "
          f"mmaps={counts.get('mmaps')} vmaps={counts.get('vmaps')} "
          f"generator_skips={counts.get('generator_skips')} report={merged_report}")
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tool-dir", required=True)
    parser.add_argument("--mpq-root", required=True)
    parser.add_argument("--data-dir", required=True)
    parser.add_argument("--work-dir", required=True)
    parser.add_argument("--map", action="append", default=[],
                        help="map ID or comma-separated map IDs")
    parser.add_argument("--maps-file", action="append", default=[],
                        help="file with map IDs (whitespace/comma separated, # comments)")
    parser.add_argument("--threads", type=int, default=1)
    parser.add_argument("--required-tile", action="append", default=[])
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args(argv)
    try:
        if args.threads < 1:
            raise ExtractError("INVALID_THREADS")
        return run_pipeline(args)
    except (ExtractError, OSError) as exc:
        print(f"EXTRACTION_FAIL {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
