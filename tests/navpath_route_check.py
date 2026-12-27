#!/usr/bin/env python3
"""Host-side navmesh route checks using the repository navpath CLI.

Builds navpath from the repository Detour sources and validates path, partial
path, nearest, height, header, and corruption handling against a synthetic
asymmetric, sloped, disconnected-island mesh. With --genuine-data it also
validates fixed genuine build-18414 routes on map 860, including reverse
routes, tile counts, per-point ground height, and tile header structure. This
checks navigation query behavior only; it does not replace combined Android or
Linux runtime evidence.
"""
import argparse
import json
import math
import os
import queue
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
NAVPATH_SRC = REPO / "contrib/headless-client/navpath/src/navpath.cpp"
FIXTURE_SRC = REPO / "tests/navpath_fixture.cpp"
DETOUR = REPO / "dep/recastnavigation/Detour"
DETOUR_SOURCES = (
    "DetourAlloc.cpp", "DetourAssert.cpp", "DetourCommon.cpp",
    "DetourNavMesh.cpp", "DetourNavMeshQuery.cpp", "DetourNode.cpp",
)
GENUINE_ROUTES = (
    # label, map, start, end, min path yards, max path yards
    ("wandering-isle-ji", 860, (1470.97, 3466.06, 181.64),
     (1407.1, 3637.3, 83.5), 580.0, 645.0),
    ("wandering-isle-jojo", 860, (1470.97, 3466.06, 181.64),
     (1039.5, 3283.1, 129.5), 1190.0, 1320.0),
)
NAV_GRID = 1600.0 / 3.0
MMAP_MAGIC = 0x4d4d4150
DT_NAVMESH_MAGIC = 0x444e4156
DT_NAVMESH_VERSION = 7
MMAP_VERSION = 7
TILE_HEADER = struct.Struct("<4I4B")
NAV_HEADER = struct.Struct("<15i")
SAN_RC = 86
SAN_MARKS = ("ERROR: AddressSanitizer", "ERROR: LeakSanitizer",
             "runtime error:", "SUMMARY: UndefinedBehaviorSanitizer")


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


_SANITIZER_ENV = {}


def check_sanitized(proc, label):
    if not _SANITIZER_ENV:
        return
    output = (proc.stdout or "") + (proc.stderr or "")
    if (proc.returncode < 0 or proc.returncode == SAN_RC or
            any(mark in output for mark in SAN_MARKS)):
        raise CheckFailure(
            f"SANITIZER_ERROR {label} rc={proc.returncode} "
            f"out={output[-1200:]!r}")


def run(cmd, timeout=180, cwd=None):
    env = None
    if _SANITIZER_ENV:
        env = os.environ.copy()
        env.update(_SANITIZER_ENV)
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout,
                          cwd=str(cwd) if cwd else None, env=env)
    check_sanitized(proc, " ".join(str(part) for part in cmd[:2]))
    return proc


def compiler():
    override = os.environ.get("CXX")
    if override:
        resolved = shutil.which(override)
        if not resolved:
            raise CheckFailure(f"CXX_COMPILER_UNUSABLE {override!r}")
        return resolved
    for name in ("c++", "g++", "clang++"):
        if shutil.which(name):
            return name
    raise CheckFailure("CXX_COMPILER_MISSING")


def build_binary(cxx, sources, output, extra_sources=(), sanitize=False):
    includes = [f"-I{DETOUR / 'Include'}"]
    srcs = [str(part) for part in sources]
    detour_srcs = [str(DETOUR / "Source" / name) for name in extra_sources]
    if not sanitize:
        cmd = [cxx, "-O2", "-DNDEBUG", "-std=c++17", *includes,
               *srcs, *detour_srcs, "-o", str(output)]
        proc = run(cmd)
        check(proc.returncode == 0,
              f"COMPILE_FAILED out={output.name} err={proc.stderr[-1200:]!r}")
        return
    flags = ["-O1", "-g", "-fno-omit-frame-pointer",
             "-fsanitize=address,undefined,float-cast-overflow",
             "-fno-sanitize-recover=all"]
    objects = []
    obj_dir = output.parent / (output.name + ".objs")
    obj_dir.mkdir(exist_ok=True)
    for index, source in enumerate(srcs):
        obj = obj_dir / f"main{index}.o"
        proc = run([cxx, *flags, "-std=c++17", *includes, "-c", source,
                    "-o", str(obj)])
        check(proc.returncode == 0,
              f"COMPILE_FAILED out={output.name} err={proc.stderr[-1200:]!r}")
        objects.append(str(obj))
    for index, source in enumerate(detour_srcs):
        obj = obj_dir / f"detour{index}.o"
        # Detour serializes tile links at 4-byte-aligned offsets inside the
        # wire format; keep alignment sanitizer off for that upstream code.
        proc = run([cxx, *flags, "-fno-sanitize=alignment", "-std=c++17",
                    *includes, "-c", source, "-o", str(obj)])
        check(proc.returncode == 0,
              f"COMPILE_FAILED out={output.name} err={proc.stderr[-1200:]!r}")
        objects.append(str(obj))
    proc = run([cxx, *flags, "-std=c++17", *objects, "-o", str(output)])
    check(proc.returncode == 0,
          f"COMPILE_FAILED out={output.name} err={proc.stderr[-1200:]!r}")


def query(exe, data_dir, args, timeout=60):
    proc = run([str(exe), "--data", str(data_dir), *args], timeout=timeout)
    try:
        payload = json.loads(proc.stdout)
    except json.JSONDecodeError as exc:
        raise CheckFailure(f"NAVPATH_BAD_JSON rc={proc.returncode} "
                           f"out={proc.stdout[-300:]!r} err={proc.stderr[-500:]!r}") from exc
    return proc, payload


class ServeClient:
    def __init__(self, exe, data_dir, timeout=60):
        env = None
        if _SANITIZER_ENV:
            env = os.environ.copy()
            env.update(_SANITIZER_ENV)
        self.timeout = timeout
        self.stderr_file = tempfile.TemporaryFile(mode="w+", encoding="utf-8")
        self.proc = subprocess.Popen(
            [str(exe), "--data", str(data_dir), "--serve"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=self.stderr_file, text=True, env=env)
        self.lines = queue.Queue()
        self.reader = threading.Thread(target=self._read_stdout, daemon=True)
        self.reader.start()
        self.next_id = 1

    def _read_stdout(self):
        try:
            for line in self.proc.stdout:
                self.lines.put(line)
        finally:
            self.lines.put(None)

    def read_line(self, label):
        try:
            line = self.lines.get(timeout=self.timeout)
        except queue.Empty as exc:
            self.proc.kill()
            raise CheckFailure(f"SERVE_TIMEOUT {label}") from exc
        if line is None:
            raise CheckFailure(f"SERVE_EOF {label}")
        return line

    def request(self, payload):
        rid = self.next_id
        self.next_id += 1
        body = dict(payload)
        body["id"] = rid
        try:
            self.proc.stdin.write(json.dumps(body) + "\n")
            self.proc.stdin.flush()
        except BrokenPipeError as exc:
            raise CheckFailure(f"SERVE_WRITE_FAILED id={rid} "
                               f"op={payload.get('op')}") from exc
        line = self.read_line(f"id={rid} op={payload.get('op')}")
        check(line.strip() != "", f"SERVE_EMPTY id={rid} op={payload.get('op')}")
        try:
            response = json.loads(line)
        except json.JSONDecodeError as exc:
            raise CheckFailure(f"SERVE_BAD_JSON op={payload.get('op')} "
                               f"line={line[:300]!r}") from exc
        check(response.get("id") == rid,
              f"SERVE_ID op={payload.get('op')} got={response.get('id')} want={rid}")
        return response

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        try:
            if self.proc.poll() is None:
                try:
                    self.proc.stdin.write(json.dumps({"op": "quit"}) + "\n")
                    self.proc.stdin.flush()
                    line = self.read_line("quit")
                except (BrokenPipeError, CheckFailure):
                    line = ""
                if line:
                    response = json.loads(line)
                    if exc_type is None:
                        check(response.get("ok") is True, f"SERVE_QUIT {response}")
                try:
                    self.proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    self.proc.kill()
                    self.proc.wait(timeout=10)
            self.stderr_file.flush()
            self.stderr_file.seek(0)
            stderr = self.stderr_file.read()
            output = stderr
            if _SANITIZER_ENV and (
                    self.proc.returncode < 0 or
                    self.proc.returncode == SAN_RC or
                    any(mark in output for mark in SAN_MARKS)):
                raise CheckFailure(
                    f"SERVE_SANITIZER_ERROR rc={self.proc.returncode} "
                    f"err={output[-1200:]!r}")
            if exc_type is None:
                check(self.proc.returncode == 0,
                      f"SERVE_RC {self.proc.returncode} err={output[-500:]!r}")
        finally:
            for stream in (self.proc.stdin, self.proc.stdout):
                if stream:
                    stream.close()
            self.reader.join(timeout=5)
            self.stderr_file.close()
        return False


def fmt(point):
    return ",".join(f"{value:.2f}" for value in point)


def distance(a, b):
    return math.sqrt(sum((x - y) ** 2 for x, y in zip(a, b)))


def parse_tile_header(path):
    raw = path.read_bytes()
    check(len(raw) >= TILE_HEADER.size + NAV_HEADER.size,
          f"TILE_HEADER_SHORT {path.name} bytes={len(raw)}")
    magic, dt_version, mmap_version, size, uses_liquids, p0, p1, p2 = \
        TILE_HEADER.unpack_from(raw, 0)
    check(TILE_HEADER.size == 20, "TILE_HEADER_STRUCT_SIZE")
    check(NAV_HEADER.size == 60, "NAV_HEADER_STRUCT_SIZE")
    check(magic == MMAP_MAGIC, f"TILE_MMAP_MAGIC {magic:#x}")
    check(dt_version == DT_NAVMESH_VERSION,
          f"TILE_DT_VERSION {dt_version}")
    check(mmap_version == MMAP_VERSION,
          f"TILE_MMAP_VERSION {mmap_version}")
    check(size > 0 and size == len(raw) - TILE_HEADER.size,
          f"TILE_SIZE size={size} bytes={len(raw)}")
    check((p0, p1, p2) == (0, 0, 0),
          f"TILE_HEADER_PADDING {(p0, p1, p2)}")
    nav = NAV_HEADER.unpack_from(raw, TILE_HEADER.size)
    check(nav[0] == DT_NAVMESH_MAGIC, f"TILE_NAV_MAGIC {nav[0]:#x}")
    check(nav[1] == DT_NAVMESH_VERSION, f"TILE_NAV_VERSION {nav[1]}")
    return {
        "uses_liquids": uses_liquids,
        "tile_x": nav[2], "tile_y": nav[3], "layer": nav[4],
        "poly_count": nav[6], "vert_count": nav[7],
        "detail_mesh_count": nav[9], "detail_tri_count": nav[11],
        "off_mesh_count": nav[13], "bytes": len(raw),
    }


def validate_path(payload, start, end, min_length, max_length):
    check(payload.get("ok") is True, f"PATH_NOT_OK {payload}")
    check(payload.get("partial") is False, f"PATH_PARTIAL {payload.get('end')}")
    check(payload.get("points") == len(payload.get("path", [])),
          "PATH_POINT_COUNT")
    points = payload["path"]
    check(len(points) >= 20, f"PATH_TOO_SHORT points={len(points)}")
    check(min_length <= payload["length"] <= max_length,
          f"PATH_LENGTH {payload['length']} not in {min_length}..{max_length}")
    check(0.0 <= payload.get("end_dist", 99.0) <= 2.5,
          f"PATH_END_DIST {payload.get('end_dist')}")
    check(distance(points[0], start) <= 7.1,
          f"PATH_START_FAR {points[0]} vs {start}")
    check(distance(points[-1], end) <= 7.1,
          f"PATH_END_FAR {points[-1]} vs {end}")
    gaps = [distance(points[i], points[i + 1])
            for i in range(len(points) - 1)]
    check(max(gaps) <= 7.5, f"PATH_GAP {max(gaps):.2f}")
    return len(points)


def plane_height(x, y):
    return 20.0 + 0.1 * (x - 1000.0) + 0.05 * y


def synthetic_checks(tmp, exe, fixture):
    data = tmp / "synthetic"
    proc = run([str(fixture), str(data)])
    check(proc.returncode == 0, f"FIXTURE_FAILED rc={proc.returncode} "
                                f"err={proc.stderr[-500:]!r}")
    tile = data / "mmaps/9001_29_31.mmtile"
    check(tile.is_file(), f"FIXTURE_TILE_MISSING {tile}")
    check(not (data / "mmaps/9001_31_31.mmtile").exists(),
          "FIXTURE_SYMMETRIC_TILE_NAME")
    parsed = parse_tile_header(tile)
    check(parsed["poly_count"] == 2 and parsed["vert_count"] == 8,
          f"SYNTHETIC_HEADER_COUNTS {parsed}")
    check(parsed["uses_liquids"] == 1, "SYNTHETIC_LIQUIDS_FLAG")

    start = (1120.0, 130.0, plane_height(1120.0, 130.0))
    end = (1230.0, 270.0, plane_height(1230.0, 270.0))
    proc, payload = query(exe, data, ["--map", "9001", "--from", fmt(start),
                                      "--to", fmt(end)])
    check(proc.returncode == 0, f"SYNTHETIC_PATH_RC {proc.returncode}")
    points = validate_path(payload, start, end, 170.0, 190.0)
    check(payload.get("polys") == 1 and payload.get("tiles_loaded") == 1,
          f"SYNTHETIC_PATH_TILE {payload.get('polys')}/{payload.get('tiles_loaded')}")

    proc, payload = query(exe, data, ["--map", "9001", "--from", fmt(end),
                                      "--to", fmt(start)])
    check(proc.returncode == 0, "SYNTHETIC_REVERSE_RC")
    validate_path(payload, end, start, 170.0, 190.0)

    with ServeClient(exe, data) as serve:
        for x, y in ((start[0], start[1]), (end[0], end[1]),
                     (1180.0, 180.0)):
            want = plane_height(x, y)
            response = serve.request({"op": "height", "map": 9001,
                                      "pos": [x, y, want]})
            check(response.get("ok") is True,
                  f"SYNTHETIC_HEIGHT {x},{y} {response}")
            heights = response.get("heights", [])
            check(heights and any(abs(z - want) <= 0.15 for z in heights),
                  f"SYNTHETIC_HEIGHT_VALUES {x},{y} want={want} {response}")
            check(abs(response.get("z", 999.0) - want) <= 0.15,
                  f"SYNTHETIC_HEIGHT_HINT {x},{y} want={want} {response}")

        near = (1180.0, 180.0, plane_height(1180.0, 180.0))
        response = serve.request({"op": "nearest", "map": 9001,
                                  "pos": list(near)})
        check(response.get("ok") is True and response.get("dist", 99.0) <= 0.5,
              f"SYNTHETIC_NEAREST {response}")
        check(distance(response.get("pos", (99, 99, 99)), near) <= 0.5,
              f"SYNTHETIC_NEAREST_POS {response.get('pos')}")

        # Disconnected island: findPath yields a reachable partial corridor on
        # the start island rather than a clean route to the requested end.
        island = (1360.0, 410.0, plane_height(1360.0, 410.0))
        partial = serve.request({"op": "path", "map": 9001,
                                 "from": list(start), "to": list(island)})
        check(partial.get("ok") is True and partial.get("partial") is True,
              f"SYNTHETIC_PARTIAL_FLAG {partial}")
        ppoints = partial.get("path", [])
        check(ppoints and partial.get("points") == len(ppoints),
              f"SYNTHETIC_PARTIAL_POINTS {partial}")
        check(distance(ppoints[-1], island) > 80.0,
              f"SYNTHETIC_PARTIAL_REACHED {ppoints[-1]}")
        check(all(p[0] <= 1250.1 and p[1] <= 300.1 and
                  abs(p[2] - plane_height(p[0], p[1])) <= 0.25
                  for p in ppoints),
              f"SYNTHETIC_PARTIAL_OFF_ISLAND {ppoints[-1]}")
        reverse_partial = serve.request({"op": "path", "map": 9001,
                                         "from": list(island),
                                         "to": list(start)})
        check(reverse_partial.get("ok") is True and
              reverse_partial.get("partial") is True,
              f"SYNTHETIC_NO_PATH_REVERSE {reverse_partial}")
        rpoints = reverse_partial.get("path", [])
        check(rpoints and distance(rpoints[-1], start) > 80.0 and
              all(1329.0 <= p[0] <= 1391.0 and
                  379.0 <= p[1] <= 441.0 and
                  abs(p[2] - plane_height(p[0], p[1])) <= 0.25
                  for p in rpoints),
              f"SYNTHETIC_NO_PATH_REVERSE_ESCAPE {rpoints[-1]}")

    boundary_start = (1450.0, 150.0, plane_height(1450.0, 150.0))
    boundary_end = (1680.0, 250.0, plane_height(1680.0, 250.0))
    proc, payload = query(exe, data, ["--map", "9002",
                                      "--from", fmt(boundary_start),
                                      "--to", fmt(boundary_end)])
    check(proc.returncode == 0, f"SYNTHETIC_BOUNDARY_RC {proc.returncode}")
    validate_path(payload, boundary_start, boundary_end, 240.0, 300.0)
    check(payload.get("tiles_loaded") == 2,
          f"SYNTHETIC_BOUNDARY_TILES {payload.get('tiles_loaded')}")
    bpoints = payload["path"]
    check(any(p[0] <= 1600.0 for p in bpoints) and
          any(p[0] >= 1600.0 for p in bpoints),
          f"SYNTHETIC_BOUNDARY_CROSSING {bpoints[0]} {bpoints[-1]}")
    check(all(abs(p[2] - plane_height(p[0], p[1])) <= 0.3
              for p in bpoints),
          "SYNTHETIC_BOUNDARY_HEIGHT")
    proc, payload = query(exe, data, ["--map", "9002",
                                      "--from", fmt(boundary_end),
                                      "--to", fmt(boundary_start)])
    check(proc.returncode == 0, "SYNTHETIC_BOUNDARY_REVERSE_RC")
    validate_path(payload, boundary_end, boundary_start, 240.0, 300.0)
    check(payload.get("tiles_loaded") == 2,
          f"SYNTHETIC_BOUNDARY_REVERSE_TILES {payload.get('tiles_loaded')}")

    lower = (1150.0, 200.0, 10.0)
    upper = (1350.0, 200.0, 50.0)
    proc, payload = query(exe, data, ["--map", "9003",
                                      "--from", fmt(lower),
                                      "--to", fmt(upper)])
    check(proc.returncode == 0, f"SYNTHETIC_LEVEL_RC {proc.returncode}")
    validate_path(payload, lower, upper, 195.0, 235.0)
    check(payload.get("tiles_loaded") == 1 and
          payload.get("polys", 0) >= 3,
          f"SYNTHETIC_LEVEL_TOPOLOGY {payload.get('tiles_loaded')}/"
          f"{payload.get('polys')}")
    lpoints = payload["path"]
    check(abs(lpoints[0][2] - 10.0) <= 0.3 and
          abs(lpoints[-1][2] - 50.0) <= 0.3,
          f"SYNTHETIC_LEVEL_ENDS {lpoints[0]} {lpoints[-1]}")
    ramp = [p for p in lpoints if 1200.0 <= p[0] <= 1300.0]
    check(len(ramp) >= 5 and
          all(ramp[i][2] <= ramp[i + 1][2] + 0.05
              for i in range(len(ramp) - 1)),
          f"SYNTHETIC_LEVEL_RAMP {ramp[:4]} {ramp[-4:]}")
    proc, payload = query(exe, data, ["--map", "9003",
                                      "--from", fmt(upper),
                                      "--to", fmt(lower)])
    check(proc.returncode == 0, "SYNTHETIC_LEVEL_REVERSE_RC")
    validate_path(payload, upper, lower, 195.0, 235.0)

    near_skipped = (1450.0, 200.0, plane_height(1450.0, 200.0))
    inside_skipped = (1650.0, 200.0, plane_height(1650.0, 200.0))
    proc, payload = query(exe, data, ["--map", "9004",
                                      "--from", fmt(near_skipped),
                                      "--to", fmt(inside_skipped)])
    check(proc.returncode != 0 and payload.get("ok") is False and
          payload.get("reason") == "end_off_mesh",
          f"SYNTHETIC_SKIPPED_END {payload}")
    proc, payload = query(exe, data, ["--map", "9004",
                                      "--from", fmt(inside_skipped),
                                      "--to", fmt(near_skipped)])
    check(proc.returncode != 0 and payload.get("ok") is False and
          payload.get("reason") == "start_off_mesh",
          f"SYNTHETIC_SKIPPED_START {payload}")
    proc, payload = query(exe, data, ["--map", "9004",
                                      "--from", fmt(inside_skipped),
                                      "--to", fmt((1700.0, 230.0,
                                                   plane_height(1700.0, 230.0)))])
    check(proc.returncode != 0 and payload.get("ok") is False and
          payload.get("reason") in ("no_tiles", "start_off_mesh"),
          f"SYNTHETIC_SKIPPED_ONLY {payload}")

    proc, payload = query(exe, data, ["--map", "9999", "--from", fmt(start),
                                      "--to", fmt(end)])
    check(proc.returncode != 0 and payload.get("ok") is False and
          payload.get("reason") == "no_mmap",
          f"SYNTHETIC_MISSING_MAP {proc.returncode} {payload}")

    proc, payload = query(exe, data, ["--map", "9001", "--from", "900,900,0",
                                      "--to", fmt(end)])
    check(proc.returncode != 0 and payload.get("ok") is False and
          payload.get("reason") == "start_off_mesh",
          f"SYNTHETIC_START_OFF_MESH {payload}")

    proc, payload = query(exe, data, ["--map", "9001", "--from", fmt(start),
                                      "--to", "900,900,0"])
    check(proc.returncode != 0 and payload.get("ok") is False and
          payload.get("reason") == "end_off_mesh",
          f"SYNTHETIC_END_OFF_MESH {payload}")

    tile_bytes = tile.read_bytes()
    data_size = struct.unpack_from("<I", tile_bytes, 12)[0]

    def corrupt(name, mutate, expected_stderr):
        broken = tmp / name
        shutil.copytree(data, broken)
        target = broken / "mmaps/9001_29_31.mmtile"
        raw = bytearray(target.read_bytes())
        changed = mutate(raw)
        target.write_bytes(changed)
        proc, payload = query(exe, broken, ["--map", "9001", "--from",
                                            fmt(start), "--to", fmt(end)])
        check(proc.returncode != 0 and payload.get("ok") is False and
              payload.get("reason") == "no_tiles" and
              expected_stderr in proc.stderr,
              f"SYNTHETIC_CORRUPT_{name} rc={proc.returncode} {payload} "
              f"err={proc.stderr!r}")

    def set_u32(offset, value):
        def mutate(raw):
            struct.pack_into("<I", raw, offset, value)
            return raw
        return mutate

    nav_offset = TILE_HEADER.size
    corrupt("bad_magic", set_u32(0, 0x11111111), "bad header")
    corrupt("bad_dt_version", set_u32(4, DT_NAVMESH_VERSION + 1),
            "bad header")
    corrupt("bad_mmap_version", set_u32(8, MMAP_VERSION + 1), "bad header")
    corrupt("size_too_large", set_u32(12, data_size + 4096),
            "corrupted data size")
    corrupt("size_too_small", set_u32(12, data_size - 4),
            "corrupted data size")
    corrupt("size_zero", set_u32(12, 0), "corrupted data size")
    corrupt("truncated_payload", lambda raw: raw[:-8],
            "corrupted data size")
    corrupt("trailing_bytes", lambda raw: raw + b"TRAIL",
            "corrupted data size")
    corrupt("poly_count_huge", set_u32(nav_offset + 6 * 4, 0x7fffffff),
            "invalid tile data")
    corrupt("vertex_count_negative", set_u32(nav_offset + 7 * 4, 0xffffffff),
            "invalid tile data")
    corrupt("links_zero", set_u32(nav_offset + 8 * 4, 0),
            "invalid tile data")
    corrupt("detail_count_huge", set_u32(nav_offset + 9 * 4, 0x7fffffff),
            "invalid tile data")
    corrupt("offmesh_base_out_of_range",
            set_u32(nav_offset + 14 * 4, 0x7fffffff),
            "invalid tile data")
    replay_dbc = data / "dbc"
    replay_dbc.mkdir(exist_ok=True)
    (replay_dbc / "mmap-skip-replay.json").write_text(
        json.dumps({"entries": [{"tile": "9004_28_31"}]}),
        encoding="utf-8")
    check(replay_skip_checks(exe, data) == 1, "SYNTHETIC_REPLAY_SAMPLE")
    return {"synthetic_points": points, "header": parsed}


def validate_ground_contact(serve, map_id, points, label):
    for index, point in enumerate(points):
        near = serve.request({"op": "nearest", "map": map_id,
                              "pos": list(point), "h_ext": 1.0,
                              "v_ext": 1.0})
        check(near.get("ok") is True and near.get("dist", 99.0) <= 1.0,
              f"GENUINE_GROUND_NEAR {label} point={index} path={point} "
              f"near={near}")
        pos = near.get("pos", (999, 999, 999))
        horizontal = math.hypot(pos[0] - point[0], pos[1] - point[1])
        check(horizontal <= 1.0 and abs(pos[2] - point[2]) <= 1.0,
              f"GENUINE_GROUND_OFFSET {label} point={index} path={point} "
              f"horizontal={horizontal:.2f} near={near}")
        response = serve.request({"op": "height", "map": map_id,
                                  "pos": list(point)})
        heights = response.get("heights", []) if response.get("ok") else []
        height_match = any(abs(z - point[2]) <= 1.0 for z in heights)
        if not height_match:
            # Height's getPolyHeight requires the point to be strictly inside
            # a polygon. Resampled points on an edge, or points over a tile
            # seam where a second level exists, can miss it; the tight nearest
            # check above remains the ground-contact guard in that case.
            check((not response.get("ok") or heights) and
                  response.get("reason", "no_mesh_here") == "no_mesh_here" and
                  near.get("dist", 99.0) <= 0.25,
                  f"GENUINE_GROUND_CONTACT {label} point={index} "
                  f"path={point} response={response} near={near}")


def replay_skip_checks(exe, data_dir):
    data = Path(data_dir)
    replay = data / "dbc/mmap-skip-replay.json"
    if not replay.is_file():
        return 0
    try:
        payload = json.loads(replay.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise CheckFailure(f"GENUINE_REPLAY_INVALID {exc}") from exc
    entries = payload.get("entries") if isinstance(payload, dict) else None
    check(isinstance(entries, list), "GENUINE_REPLAY_ENTRIES")
    tiles = []
    for entry in entries:
        label = entry.get("tile") if isinstance(entry, dict) else None
        check(isinstance(label, str) and len(label) == 10 and
              label[4] == "_" and label[7] == "_" and
              label[:4].isdigit() and label[5:7].isdigit() and
              label[8:].isdigit(), f"GENUINE_REPLAY_TILE {label!r}")
        check(not (data / "mmaps" / f"{label}.mmtile").exists(),
              f"GENUINE_REPLAY_TILE_PRESENT {label}")
        tiles.append((int(label[:4]), int(label[5:7]), int(label[8:])))
    check(tiles, "GENUINE_REPLAY_EMPTY")
    tiles.sort()
    indexes = sorted({0, len(tiles) // 4, len(tiles) // 2,
                      3 * len(tiles) // 4, len(tiles) - 1})
    for index in indexes:
        map_id, first, second = tiles[index]
        x = (31.5 - first) * NAV_GRID
        y = (31.5 - second) * NAV_GRID
        proc, result = query(exe, data, [
            "--map", str(map_id), "--from", fmt((x, y, 0.0)),
            "--to", fmt((x + 1.0, y, 0.0))])
        check(proc.returncode != 0 and result.get("ok") is False and
              result.get("reason") in ("no_tiles", "start_off_mesh"),
              f"GENUINE_REPLAY_NOT_SKIPPED map={map_id} tile={first}_{second} "
              f"result={result}")
    return len(indexes)


def genuine_checks(exe, data_dir):
    data = Path(data_dir)
    check((data / "mmaps").is_dir(),
          f"GENUINE_MMAPS_MISSING {data}")
    tiles = sorted((data / "mmaps").glob("0860_*.mmtile"))
    check(tiles, f"GENUINE_TILES_MISSING {data}")
    parsed = parse_tile_header(tiles[0])
    check(parsed["layer"] == 0 and 0 <= parsed["tile_x"] < 64 and
          0 <= parsed["tile_y"] < 64 and parsed["poly_count"] > 0 and
          parsed["vert_count"] > 0,
          f"GENUINE_HEADER_VALUES {tiles[0].name} {parsed}")
    results = []
    with ServeClient(exe, data) as serve:
        for label, map_id, start, end, min_length, max_length in GENUINE_ROUTES:
            serve.request({"op": "unload", "map": map_id})
            payload = serve.request({"op": "path", "map": map_id,
                                     "from": list(start), "to": list(end)})
            points = validate_path(payload, start, end, min_length, max_length)
            check(payload.get("tiles_loaded", 0) > 1,
                  f"GENUINE_TILES_LOADED {label} {payload.get('tiles_loaded')}")
            validate_ground_contact(serve, map_id, payload["path"], label)

            serve.request({"op": "unload", "map": map_id})
            reverse = serve.request({"op": "path", "map": map_id,
                                     "from": list(end), "to": list(start)})
            forward_length = payload["length"]
            validate_path(reverse, end, start, forward_length * 0.95,
                          forward_length * 1.05)
            check(reverse.get("tiles_loaded", 0) > 1,
                  f"GENUINE_REVERSE_TILES {label} {reverse.get('tiles_loaded')}")
            validate_ground_contact(serve, map_id, reverse["path"],
                                    f"{label}-reverse")
            results.append((label, points, forward_length,
                            reverse["length"]))
    start = GENUINE_ROUTES[0][2]
    proc, payload = query(exe, data, ["--map", "860", "--nearest", fmt(start)])
    check(proc.returncode == 0 and payload.get("ok") is True and
          payload.get("dist", 99.0) <= 2.0,
          f"GENUINE_NEAREST {payload}")
    proc, payload = query(exe, data, ["--map", "860", "--height",
                                      f"{start[0]:.2f},{start[1]:.2f}"])
    check(proc.returncode == 0 and payload.get("ok") is True and
          payload.get("heights"), f"GENUINE_HEIGHT {payload}")
    return results


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--genuine-data",
                        help="optional DataDir with genuine mmaps to check")
    parser.add_argument("--sanitize", action="store_true",
                        help="build and run with ASan and UBSan")
    args = parser.parse_args(argv)
    try:
        global _SANITIZER_ENV
        if args.sanitize:
            _SANITIZER_ENV = {
                "ASAN_OPTIONS": (f"exitcode={SAN_RC}:halt_on_error=1:"
                                 "detect_leaks=1:strict_string_checks=1:"
                                 "check_initialization_order=1:"
                                 "detect_stack_use_after_return=1:"
                                 "max_allocation_size_mb=512"),
                "UBSAN_OPTIONS": (f"exitcode={SAN_RC}:halt_on_error=1:"
                                  "print_stacktrace=1"),
            }
        cxx = compiler()
        with tempfile.TemporaryDirectory(prefix="navpath-route-") as tmp_name:
            tmp = Path(tmp_name)
            exe = tmp / "navpath"
            build_binary(cxx, [NAVPATH_SRC], exe,
                         extra_sources=DETOUR_SOURCES,
                         sanitize=args.sanitize)
            fixture = tmp / "navpath_fixture"
            build_binary(cxx, [FIXTURE_SRC], fixture,
                         extra_sources=DETOUR_SOURCES +
                         ("DetourNavMeshBuilder.cpp",),
                         sanitize=args.sanitize)
            synthetic_checks(tmp, exe, fixture)
            genuine_count = 0
            replay_count = 0
            if args.genuine_data:
                genuine_count = len(genuine_checks(exe, args.genuine_data))
                replay_count = replay_skip_checks(exe, args.genuine_data)
            label = "genuine=yes" if args.genuine_data else "genuine=no"
            sane = " sanitizer=yes" if args.sanitize else ""
            replay_text = (f" replay_sampled={replay_count}"
                           if args.genuine_data else "")
            print(f"NAVPATH_ROUTE_CHECK_PASS host_only=yes synthetic=yes "
                  f"{label} genuine_routes={genuine_count}{replay_text}{sane}")
            return 0
    except CheckFailure as exc:
        print(f"NAVPATH_ROUTE_CHECK_FAIL {exc}", file=sys.stderr)
        return 1
    except Exception as exc:
        print(f"NAVPATH_ROUTE_CHECK_ERROR {type(exc).__name__}: {exc}",
              file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
