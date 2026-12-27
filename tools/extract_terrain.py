#!/usr/bin/env python3
"""Resumable full terrain extraction with coverage and optional audit gates."""
import argparse
import errno
import hashlib
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
import terrain_coverage_check as coverage  # noqa: E402

STATE_SCHEMA = "loa-terrain-extract-state/v2"


class ExtractError(Exception):
    pass


def sha256_file(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def command_signature(parts):
    payload = json.dumps(parts, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


def fsync_dir(path):
    fd = os.open(str(path), os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def ensure_dir(path, label):
    path = Path(path)
    try:
        st = path.lstat()
    except FileNotFoundError:
        path.mkdir(parents=True, exist_ok=True)
        return path
    if stat.S_ISLNK(st.st_mode):
        raise ExtractError(f"SYMLINK_DIR {label} {path}")
    if not stat.S_ISDIR(st.st_mode):
        raise ExtractError(f"NOT_DIRECTORY {label} {path}")
    return path


class State:
    def __init__(self, path, resume, run_info):
        self.path = path
        self.resume = resume
        self.run_info = run_info
        self.entries = {}
        if path.is_symlink():
            raise ExtractError(f"STATE_UNSAFE {path}")
        if path.is_file():
            if not resume:
                path.unlink()
                fsync_dir(path.parent)
                return
            try:
                obj = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError) as exc:
                raise ExtractError(f"STATE_UNREADABLE {path}: {exc}") from exc
            if (not isinstance(obj, dict) or obj.get("schema") != STATE_SCHEMA
                    or not isinstance(obj.get("stages"), dict)
                    or not isinstance(obj.get("run"), dict)):
                raise ExtractError(f"STATE_INVALID {path}")
            if obj["run"] != run_info:
                fields = sorted(key for key in set(obj["run"]) | set(run_info)
                                if obj["run"].get(key) != run_info.get(key))
                raise ExtractError(
                    f"TERRAIN_STATE_MISMATCH fields={','.join(fields)}")
            self.entries = obj["stages"]
        elif path.exists():
            raise ExtractError(f"STATE_UNSAFE {path}")

    def complete(self, key, signature, verify):
        if not self.resume:
            return False
        entry = self.entries.get(key)
        if not isinstance(entry, dict) or entry.get("signature") != signature:
            return False
        files = entry.get("files")
        if not isinstance(files, dict):
            return False
        return bool(verify(files))

    def mark(self, key, signature, files):
        self.entries[key] = {"signature": signature, "files": files}
        self.path.parent.mkdir(parents=True, exist_ok=True)
        text = json.dumps({"schema": STATE_SCHEMA, "run": self.run_info,
                           "stages": self.entries},
                          indent=2, sort_keys=True) + "\n"
        fd, temp_name = tempfile.mkstemp(prefix=".tmp-terrain-state-",
                                         dir=str(self.path.parent))
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as handle:
                handle.write(text)
                handle.flush()
                os.fsync(handle.fileno())
            os.replace(temp_name, self.path)
            fsync_dir(self.path.parent)
        except BaseException:
            try:
                os.unlink(temp_name)
            except FileNotFoundError:
                pass
            raise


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


def find_wdt(wdt_root, name):
    root = Path(wdt_root)
    for base in (root / name, root / "World" / "Maps" / name):
        candidate = base / f"{name}.wdt"
        try:
            st = candidate.lstat()
        except FileNotFoundError:
            continue
        except OSError as exc:
            raise ExtractError(f"WDT_STAT_FAILED {candidate}: {exc}") from exc
        if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
            raise ExtractError(f"UNSAFE_WDT {candidate}")
        return candidate
    return None


def source_fingerprint(map_dbc, wdt_root, map_names):
    digest = hashlib.sha256()
    digest.update(b"loa-terrain-source/v1\n")
    digest.update(("map-dbc:" + sha256_file(map_dbc) + "\n").encode("ascii"))
    for map_id, name in sorted(map_names.items()):
        wdt = find_wdt(wdt_root, name)
        if wdt is None:
            continue
        digest.update(
            f"wdt:{map_id}:{name}:{sha256_file(wdt)}\n".encode("ascii"))
    return digest.hexdigest()


def group_inventory(expected):
    per_map = {}
    for rel in sorted(expected):
        name = rel.split("/", 1)[1]
        match = coverage.TILE_NAME_RE.fullmatch(name)
        if not match:
            raise ExtractError(f"TERRAIN_INVENTORY_NAME_INVALID {rel}")
        map_id = int(match.group(1))
        canonical = f"{map_id:04d}_{int(match.group(2)):02d}_" \
                    f"{int(match.group(3)):02d}.map"
        if name != canonical:
            raise ExtractError(f"TERRAIN_INVENTORY_NAME_INVALID {rel}")
        per_map.setdefault(map_id, set()).add(name)
    if not per_map:
        raise ExtractError("TERRAIN_INVENTORY_EMPTY")
    return per_map


def expected_inventory(map_dbc, wdt_root):
    try:
        map_names = coverage.parse_map_dbc(map_dbc)
        expected = coverage.expected_from_wdt(map_dbc, wdt_root)
    except coverage.CoverageError as exc:
        raise ExtractError(f"TERRAIN_INVENTORY_FAILED {exc}") from exc
    return expected, group_inventory(expected), map_names


def expected_inventory_file(inventory):
    path = Path(inventory)
    try:
        st = path.lstat()
    except OSError as exc:
        raise ExtractError(f"MISSING_INVENTORY {path}: {exc}") from exc
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        raise ExtractError(f"UNSAFE_INVENTORY {path}")
    try:
        expected = coverage.load_inventory(path)
    except coverage.CoverageError as exc:
        raise ExtractError(f"TERRAIN_INVENTORY_FAILED {exc}") from exc
    return expected, group_inventory(expected)


def inventory_fingerprint(inventory):
    digest = hashlib.sha256()
    digest.update(b"loa-terrain-source-inventory/v1\n")
    digest.update(("inventory:" + sha256_file(inventory) + "\n").encode("ascii"))
    return digest.hexdigest()


def map_outputs_valid(maps_dir, filenames, recorded):
    if set(recorded) != set(filenames):
        return False
    for name in sorted(filenames):
        path = Path(maps_dir) / name
        try:
            st = path.lstat()
        except OSError:
            return False
        if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
            return False
        try:
            if not isinstance(recorded.get(name), str):
                return False
            if sha256_file(path) != recorded[name]:
                return False
            coverage.validate_map_file(path)
        except (coverage.CoverageError, OSError):
            return False
    return True


def publish_file(source, dest, maps_dir):
    source = Path(source)
    dest = Path(dest)
    try:
        st = dest.lstat()
    except FileNotFoundError:
        st = None
    if st is not None and (stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode)):
        raise ExtractError(f"DEST_UNSAFE {dest}")
    try:
        os.replace(source, dest)
        return
    except OSError as exc:
        if exc.errno != errno.EXDEV:
            raise
    fd, temp_name = tempfile.mkstemp(prefix=".tmp-map-", dir=str(maps_dir))
    try:
        with os.fdopen(fd, "wb") as out, source.open("rb") as inp:
            shutil.copyfileobj(inp, out, 1024 * 1024)
            out.flush()
            os.fsync(out.fileno())
        os.chmod(temp_name, 0o644)
        os.replace(temp_name, dest)
    except BaseException:
        try:
            os.unlink(temp_name)
        except FileNotFoundError:
            pass
        raise
    source.unlink()


def validate_staging(staging_maps, expected_names, map_id):
    try:
        st = staging_maps.lstat()
    except OSError as exc:
        raise ExtractError(
            f"NO_MAP_OUTPUT map={map_id} missing={len(expected_names)}") from exc
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
        raise ExtractError(f"STAGING_UNSAFE map={map_id} {staging_maps}")
    produced = {}
    with os.scandir(staging_maps) as entries:
        for entry in entries:
            est = entry.stat(follow_symlinks=False)
            if stat.S_ISLNK(est.st_mode) or not stat.S_ISREG(est.st_mode):
                raise ExtractError(f"STAGING_UNSAFE map={map_id} name={entry.name}")
            produced[entry.name] = Path(entry.path)
    expected_set = set(expected_names)
    produced_set = set(produced)
    if produced_set != expected_set:
        missing = sorted(expected_set - produced_set)
        extra = sorted(produced_set - expected_set)
        raise ExtractError(
            f"TILE_SET_MISMATCH map={map_id} missing={len(missing)} "
            f"extra={len(extra)} missing_sample={missing[:3]} "
            f"extra_sample={extra[:3]}")
    for name in sorted(produced_set):
        try:
            coverage.validate_map_file(produced[name])
        except (coverage.CoverageError, OSError) as exc:
            raise ExtractError(f"TILE_INVALID map={map_id} name={name}: {exc}") from exc
    return produced


def run_pipeline(args):
    mpq_root = Path(args.mpq_root)
    if not mpq_root.is_dir():
        raise ExtractError(f"MISSING_MPQ_ROOT {mpq_root}")
    if not (mpq_root / "Data").is_dir():
        raise ExtractError(f"MISSING_MPQ_DATA {mpq_root / 'Data'}")
    tool = Path(args.tool_dir).resolve() / "map_extractor" / "mapextractor"
    if not tool.is_file() or not os.access(tool, os.X_OK):
        raise ExtractError(f"MISSING_TOOL mapextractor {tool}")
    if args.inventory:
        if args.map_dbc or args.wdt_root:
            raise ExtractError("INVENTORY_CONFLICTS_WITH_WDT_SOURCE")
        if args.adt_root:
            raise ExtractError("AUDIT_REQUIRES_MAP_DBC_AND_WDT_ROOT")
        map_dbc = None
        wdt_root = None
        inventory = Path(args.inventory)
        expected, per_map = expected_inventory_file(inventory)
        source_fp = inventory_fingerprint(inventory)
    else:
        if not args.map_dbc:
            raise ExtractError("MISSING_MAP_DBC_ARGUMENT")
        if not args.wdt_root:
            raise ExtractError("MISSING_WDT_ROOT_ARGUMENT")
        map_dbc = Path(args.map_dbc)
        try:
            map_st = map_dbc.lstat()
        except OSError as exc:
            raise ExtractError(f"MISSING_MAP_DBC {map_dbc}") from exc
        if stat.S_ISLNK(map_st.st_mode) or not stat.S_ISREG(map_st.st_mode):
            raise ExtractError(f"UNSAFE_MAP_DBC {map_dbc}")
        wdt_root = Path(args.wdt_root)
        if not wdt_root.is_dir():
            raise ExtractError(f"MISSING_WDT_ROOT {wdt_root}")
        inventory = None
        expected, per_map, map_names = expected_inventory(map_dbc, wdt_root)
        source_fp = source_fingerprint(map_dbc, wdt_root, map_names)
    tool_hash = sha256_file(tool)

    data_dir = Path(args.data_dir).resolve()
    work_dir = Path(args.work_dir).resolve()
    if work_dir == data_dir or data_dir in work_dir.parents:
        raise ExtractError("WORK_DIR_INSIDE_DATA_DIR")
    ensure_dir(data_dir, "data")
    ensure_dir(work_dir, "work")
    maps_dir = ensure_dir(data_dir / "maps", "maps")
    ensure_dir(data_dir / "dbc", "dbc")
    logs_dir = ensure_dir(work_dir / "logs", "logs")
    staging_root = ensure_dir(work_dir / "staging", "staging")
    state_path = work_dir / "state.json"

    existing_maps = [entry.name for entry in os.scandir(maps_dir)]
    if existing_maps:
        if not args.resume:
            raise ExtractError(
                f"TERRAIN_OUTPUT_NOT_EMPTY count={len(existing_maps)} dir={maps_dir}")
        if not state_path.is_file():
            raise ExtractError(f"TERRAIN_STATE_MISSING {state_path}")

    run_info = {
        "source_fingerprint": source_fp,
        "target_build": args.target_build,
        "allow_build_override": bool(args.allow_build_override),
        "tool_sha256": tool_hash,
    }
    state = State(state_path, args.resume, run_info)
    sidecar_path = data_dir / "dbc" / "terrain-coverage.json"
    try:
        sidecar_st = sidecar_path.lstat()
    except FileNotFoundError:
        sidecar_st = None
    if sidecar_st is not None:
        if stat.S_ISLNK(sidecar_st.st_mode) or not stat.S_ISREG(sidecar_st.st_mode):
            raise ExtractError(f"SIDECAR_UNSAFE {sidecar_path}")
        sidecar_path.unlink()
        fsync_dir(sidecar_path.parent)
    extracted = 0
    resumed = 0

    for map_id in sorted(per_map):
        names = sorted(per_map[map_id])
        sig = command_signature([
            "terrain", map_id, str(mpq_root), str(args.target_build),
            tool_hash, source_fp, sorted(names)])
        key = f"map:{map_id}"

        def map_complete(recorded, names=names):
            return map_outputs_valid(maps_dir, names, recorded)

        if state.complete(key, sig, map_complete):
            resumed += 1
            continue

        staging = staging_root / f"map_{map_id:04d}"
        if staging.is_symlink():
            raise ExtractError(f"SYMLINK_DIR staging {staging}")
        if staging.exists():
            if not staging.is_dir():
                raise ExtractError(f"NOT_DIRECTORY staging {staging}")
            shutil.rmtree(staging)
        ensure_dir(staging, "staging")
        run_logged(
            f"map:{map_id}",
            [tool, "-i", str(mpq_root), "-o", str(staging), "-e", "1",
             "-m", str(map_id), "-b", str(args.target_build)],
            staging, logs_dir / f"map_{map_id:04d}.log")
        produced = validate_staging(staging / "maps", names, map_id)
        for name in sorted(names):
            publish_file(produced[name], maps_dir / name, maps_dir)
        fsync_dir(maps_dir)
        if staging.exists():
            shutil.rmtree(staging)
        published = {name: sha256_file(maps_dir / name) for name in names}
        state.mark(key, sig, published)
        extracted += 1

    try:
        if inventory is not None:
            sidecar = coverage.check_terrain(
                str(data_dir), str(inventory), args.target_build,
                args.allow_build_override, sidecar_path)
        else:
            sidecar = coverage.check_terrain(
                str(data_dir), None, args.target_build,
                args.allow_build_override, sidecar_path,
                map_dbc=str(map_dbc), wdt_root=str(wdt_root))
    except coverage.CoverageError as exc:
        raise ExtractError(f"TERRAIN_COVERAGE_FAILED {exc}") from exc

    if args.adt_root:
        audit_output = (Path(args.audit_output) if args.audit_output
                        else work_dir / "terrain-audit.json")
        audit_cmd = [
            sys.executable, str(TOOLS_DIR / "terrain_audit.py"),
            "--map-dbc", str(map_dbc), "--wdt-root", str(wdt_root),
            "--adt-root", args.adt_root, "--maps-root", str(data_dir),
            "--output", str(audit_output),
            "--target-build", str(args.target_build)]
        if args.allow_build_override:
            audit_cmd.append("--allow-build-override")
        if args.exclusions:
            audit_cmd.extend(["--exclusions", args.exclusions])
        for tile in args.required_tile:
            audit_cmd.extend(["--required-tile", tile])
        run_logged("terrain_audit", audit_cmd, work_dir,
                   logs_dir / "terrain_audit.log")
        try:
            report = json.loads(audit_output.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise ExtractError(f"AUDIT_REPORT_INVALID {exc}") from exc
        if report.get("result") != "pass":
            raise ExtractError(f"AUDIT_FAILED {audit_output}")

    print(f"TERRAIN_EXTRACT_PASS maps={len(per_map)} tiles={len(expected)} "
          f"extracted={extracted} resumed={resumed} "
          f"header_build={sidecar.get('header_build')} "
          f"build_override={'yes' if sidecar.get('build_override') else 'no'} "
          f"sidecar={sidecar_path}")
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tool-dir", required=True)
    parser.add_argument("--mpq-root", required=True)
    parser.add_argument("--inventory")
    parser.add_argument("--map-dbc")
    parser.add_argument("--wdt-root")
    parser.add_argument("--data-dir", required=True)
    parser.add_argument("--work-dir", required=True)
    parser.add_argument("--target-build", type=int, default=18414)
    parser.add_argument("--allow-build-override", action="store_true")
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--adt-root")
    parser.add_argument("--exclusions")
    parser.add_argument("--audit-output")
    parser.add_argument("--required-tile", action="append", default=[])
    args = parser.parse_args(argv)
    try:
        if args.target_build <= 0:
            raise ExtractError("INVALID_TARGET_BUILD")
        if args.audit_output and not args.adt_root:
            raise ExtractError("AUDIT_OUTPUT_REQUIRES_ADT_ROOT")
        return run_pipeline(args)
    except (ExtractError, OSError) as exc:
        print(f"TERRAIN_EXTRACT_FAIL {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
