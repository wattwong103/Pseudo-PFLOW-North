#!/usr/bin/env python3
"""Regenerate the missing BUS trajectory segments for a Pseudo-PFLOW Ver3.0 city.

Why this is needed
------------------
Before the fix in this repository, `TripGenerator_WebAPI_refactor.extractNodesFromMixedResults`
classified any route feature that carries a `station` name as rail, routed it on
the *railway* network and labelled it TRAIN. Bus stops carry station names too, so
bus segments were routed on a network they do not belong to, the lookup returned
null, and no nodes were emitted -- the old code said as much:

    // nodes may be empty for bus-only routes without railway network coverage

Result: trip files contain BUS legs, trajectories contain zero BUS points, and the
travellers teleport from boarding stop to alighting stop. Output generated after
the fix does not need this script; it repairs output generated before it.

What this does
--------------
Only BUS legs are rebuilt; every existing point is preserved byte-for-byte. For
each BUS leg in the trip file we route origin->destination on the DRM road network,
anchor the leg where the existing trajectory stops moving (see anchor()), give it a
duration from the route length at BUS_SPEED_KMH, and merge the new points into the
person's trajectory in time order. A leg with no road route, or whose two ends snap
to the same road node, is written as its two stops (an approximate line beats a
teleport), as the generator now does. A person with BUS legs but no trajectory rows
gets those rows appended at the end of the file. A city with no BUS legs is copied
unchanged, so --out-root holds every city.

Synthesized rows match the input's width: 9 columns (pid ... link) or 10 (... trip_id,
as this repository's PersonAccessor.writeTrajectory writes), with trip_id taken from
the trip row's 10th column (0 for a legacy 9-column trip row). Timestamps are JST
(UTC+9) on --base-date whatever the host's time zone. Blank lines in a trajectory
file are dropped and counted.

The input is the Ver3.0 trip layout, one row per leg (subtrip). On v3.3 collapsed
rows (one row per logical trip, rep_mode in column 7) a BUS row spans the whole
trip, so the rebuilt line runs from the trip's origin to its destination.

The same (origin, destination) stop pair recurs across passengers -- 125,009 bus
legs in city 11237 reduce to 28,045 distinct pairs (77.6% duplication) -- so routes
are cached and each pair is solved once.

Limitation: DRM is a road network, so the path is the shortest road route between
stops, not the surveyed bus alignment. Stop spacing is short (median 0.44 km in
11237) so the deviation is small, but it is an approximation.
"""
from __future__ import annotations

import argparse
import bisect
import datetime
import heapq
import json
import math
import multiprocessing
import os
import shutil
import sys
import time
from collections import defaultdict
from concurrent.futures import ProcessPoolExecutor, as_completed
from pathlib import Path

BUS = 5
BUS_SPEED_KMH = 20.0
EARTH_KM_PER_DEG_LAT = 111.0
GRID_DEG = 0.01           # RoadNetwork's spatial index cell
JST = datetime.timezone(datetime.timedelta(hours=9))

# Option A anchoring, see anchor().
RUN_GAP = 300             # points closer than this are one continuous movement
MAX_SHIFT = 300           # never push a leg further than the measured overrun
                          # (median 62s, p95 219s, max 298s in city 11237);
                          # without this the walk would run to the end of the
                          # day, because trajectory points are seconds apart.

# ELabor id -> name, as PersonAccessor.writeTrajectory prints it (column 8).
LABOR_NAMES = {21: "WORKER", 22: "JOBLESS", 23: "NO_LABOR", 4: "UNDEFINED",
               10: "INFANT", 11: "PRE_SCHOOL", 12: "PRIMARY_SCHOOL",
               13: "SECONDARY_SCHOOL", 14: "HIGH_SCHOOL", 15: "COLLEGE",
               16: "JUNIOR_COLLEGE"}


def km(lon1, lat1, lon2, lat2):
    mlat = math.radians((lat1 + lat2) / 2)
    return math.hypot((lon2 - lon1) * EARTH_KM_PER_DEG_LAT * math.cos(mlat),
                      (lat2 - lat1) * EARTH_KM_PER_DEG_LAT)


def base_instant(base_date: str):
    """(midnight of base_date in JST as an aware datetime, the same instant in epoch ms)."""
    base = datetime.datetime.strptime(base_date, "%Y-%m-%d").replace(tzinfo=JST)
    return base, int(base.timestamp() * 1000)


class RoadNetwork:
    """Minimal DRM reader + A* over node coordinates."""

    def __init__(self, tsv: Path, bbox=None):
        self.adj = defaultdict(list)       # node -> [(node, cost_s)]
        self.xy = {}                       # node -> (lon, lat)
        self._grid = defaultdict(list)
        self.load(tsv, bbox)

    def load(self, tsv: Path, bbox):
        n = 0
        with tsv.open() as f:
            for line in f:
                p = line.rstrip("\n").split("\t")
                if len(p) < 12:
                    continue
                a, b = p[1], p[2]
                try:
                    ax, ay, bx, by = float(p[8]), float(p[9]), float(p[10]), float(p[11])
                except ValueError:
                    continue
                if bbox and not (bbox[0] <= ax <= bbox[2] and bbox[1] <= ay <= bbox[3]):
                    continue
                d = km(ax, ay, bx, by)
                t = d / BUS_SPEED_KMH * 3600   # average bus running speed
                self.adj[a].append((b, t))
                self.adj[b].append((a, t))
                self.xy[a] = (ax, ay)
                self.xy[b] = (bx, by)
                n += 1
        for nd, (x, y) in self.xy.items():
            self._grid[self._cell(x, y)].append(nd)
        self.links = n

    @staticmethod
    def _cell(lon, lat):
        return (math.floor(lon / GRID_DEG), math.floor(lat / GRID_DEG))

    def nearest(self, lon, lat, max_km=1.5, max_ring=4):
        """Closest node within max_km. Rings of cells are searched outwards; the search
        stops only once no node in a farther ring can beat the best found, so a node just
        across a cell boundary is not missed."""
        best, bd = None, max_km
        gx, gy = self._cell(lon, lat)
        # a node in ring r+1 is at least r cells away along x or y
        cell_km = GRID_DEG * EARTH_KM_PER_DEG_LAT * min(1.0, math.cos(math.radians(lat)))
        for r in range(0, max_ring):
            for i in range(gx - r, gx + r + 1):
                for j in range(gy - r, gy + r + 1):
                    if max(abs(i - gx), abs(j - gy)) != r:
                        continue           # inner rings were searched already
                    for nd in self._grid.get((i, j), ()):
                        x, y = self.xy[nd]
                        d = km(lon, lat, x, y)
                        if d < bd:
                            best, bd = nd, d
            if best is not None and bd <= r * cell_km:
                return best
        return best

    def astar(self, s, g, limit=20000):
        if s == g:
            return [s]
        gx, gy = self.xy[g]
        h = lambda n: km(*self.xy[n], gx, gy) / BUS_SPEED_KMH * 3600
        open_h = [(h(s), 0.0, s)]
        best = {s: 0.0}
        came = {}
        seen = 0
        while open_h:
            _, c, n = heapq.heappop(open_h)
            if n == g:
                path = [n]
                while n in came:
                    n = came[n]
                    path.append(n)
                return path[::-1]
            if c > best.get(n, 1e18):
                continue
            seen += 1
            if seen > limit:
                return None
            for m, w in self.adj[n]:
                nc = c + w
                if nc < best.get(m, 1e18):
                    best[m] = nc
                    came[m] = n
                    heapq.heappush(open_h, (nc + h(m), nc, m))
        return None


def collect_bus_legs(trip: Path):
    """person -> [(dep, olon, olat, dlon, dlat, purpose, trip_id, labor_id)].

    Trip rows have 12 columns (Ver3.0, v3.3: ..., trip_id, ...) or 9 (legacy: pid, dep,
    olon, olat, dlon, dlat, mode, purpose, labor); a 9-column row has trip_id 0."""
    legs = defaultdict(list)
    with trip.open() as f:
        for line in f:
            c = line.rstrip("\r\n").split(",")
            if len(c) < 9:
                continue
            if int(c[6]) == BUS:
                legs[c[0]].append((int(c[1]), float(c[2]), float(c[3]),
                                   float(c[4]), float(c[5]), int(c[7]),
                                   c[9] if len(c) > 9 else "0", int(c[8])))
    return legs


def anchor(ts, dep, run_gap=RUN_GAP, max_shift=MAX_SHIFT):
    """First instant at/after dep when the traveller is not mid-movement.

    The trip file's dep_time and the trajectory's own timing disagree: for 15.6% of
    bus legs in city 11237 the preceding leg's trajectory is still in motion at the
    declared departure (median 62s, p95 219s, max 298s of overrun). Trusting dep_time
    drops bus points on top of a traveller who is still somewhere else, which is what
    produced the bus<->train ping-pong jumps. So walk forward from dep through points
    that continue the movement (gap < run_gap, within max_shift of dep). ts is the
    person's sorted existing times, in the same unit as dep, run_gap and max_shift
    (process_city passes ms, so the leg starts exactly at the anchor row's time); a point
    exactly at dep, or several points at the same time, continue the movement like any
    other.
    """
    if not ts:
        return dep
    i = bisect.bisect_left(ts, dep)
    if i == 0 or i >= len(ts):
        return dep
    limit = dep + max_shift
    t = dep
    while i < len(ts) and ts[i] <= limit and ts[i] - ts[i - 1] < run_gap:
        t = ts[i]
        i += 1
    return t


NET = None   # the road network; set in the parent, or in each worker by _set_net


def _set_net(net):
    global NET
    NET = net


def _file_width(path: Path, default=10):
    with path.open("rb") as f:
        for line in f:
            line = line.rstrip(b"\r\n")
            if line:
                return len(line.split(b","))
    return default


def _bus_row(width, pid, pp, occ):
    """One synthesized BUS row with `width` columns: pid, ms, date, lon, lat, BUS,
    purpose, occupation, link (empty), then trip_id, then any further columns empty."""
    ms, dt, x, y, purpose, trip_id = pp[:6]
    cols = [pid, str(ms), dt, f"{x:.6f}", f"{y:.6f}", str(BUS), str(purpose), occ, ""]
    if width >= 10:
        cols.append(trip_id)
    cols.extend([""] * (width - len(cols)))
    return ",".join(cols[:max(width, 9)]).encode()


def process_city(args):
    city, trip, traj, out, base_date, limit = args
    trip, traj, out = Path(trip), Path(traj), Path(out)
    t0 = time.time()
    legs = collect_bus_legs(trip)
    if limit:
        keep = set(list(legs)[:limit])
        legs = {k: v for k, v in legs.items() if k in keep}
    nleg = sum(len(v) for v in legs.values())
    if nleg == 0:
        out.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(traj, out)
        return {"city": city, "bus_legs": 0, "skipped": "no bus legs, copied unchanged"}

    pairs = {(l[1], l[2], l[3], l[4]) for v in legs.values() for l in v}
    cache = {}
    miss = same_node = 0
    for key in pairs:
        s_ = NET.nearest(key[0], key[1])
        g_ = NET.nearest(key[2], key[3])
        path = NET.astar(s_, g_) if (s_ and g_) else None
        if path is None:
            miss += 1
            cache[key] = [(key[0], key[1]), (key[2], key[3])]
        elif len(path) < 2:
            same_node += 1
            cache[key] = [(key[0], key[1]), (key[2], key[3])]
        else:
            cache[key] = [NET.xy[n] for n in path]

    base, base_ms = base_instant(base_date)

    existing = defaultdict(list)
    with traj.open("rb") as f:
        for line in f:
            c = line.split(b",", 3)
            if len(c) < 2:
                continue
            pid = c[0].decode()
            if pid in legs:
                existing[pid].append(int(c[1]) - base_ms)   # ms, not floored seconds
    for v in existing.values():
        v.sort()

    newpts = defaultdict(list)
    labor = {}
    shifted = 0
    for pid, ls in legs.items():
        for dep, ox, oy, dx, dy, purpose, trip_id, labor_id in ls:
            labor.setdefault(pid, labor_id)
            pts = cache[(ox, oy, dx, dy)]
            # anchored in ms, so the first BUS point is exactly the anchor row's time
            start_ms = anchor(existing.get(pid), dep * 1000, RUN_GAP * 1000, MAX_SHIFT * 1000)
            if start_ms > dep * 1000:
                shifted += 1
            dist = sum(km(pts[i][0], pts[i][1], pts[i + 1][0], pts[i + 1][1])
                       for i in range(len(pts) - 1))
            span_ms = max(60.0, dist / BUS_SPEED_KMH * 3600) * 1000
            leg_start = base_ms + start_ms
            for k, (x, y) in enumerate(pts):
                off = start_ms + int(span_ms * k / (len(pts) - 1))
                dt = (base + datetime.timedelta(milliseconds=off)).strftime("%Y-%m-%d %H:%M:%S")
                newpts[pid].append((base_ms + off, dt, x, y, purpose, trip_id, leg_start))
    existing.clear()

    written = kept = added = blank = 0
    file_width = _file_width(traj)
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = out.with_suffix(out.suffix + ".part")

    def eol_of(line):
        return b"\r\n" if line.endswith(b"\r\n") else (b"\n" if line.endswith(b"\n") else b"")

    with traj.open("rb") as src, tmp.open("wb") as dst:
        last_eol = b"\n"

        def flush(pid, buf):
            nonlocal written, kept, added
            # pop: a person whose rows are not contiguous gets their BUS rows once
            pts = sorted(newpts.pop(pid, ()), key=lambda r: r[0])
            kept += len(buf)
            if buf and not eol_of(buf[-1]):
                buf[-1] += last_eol        # last line of the file had no newline
            if not pts:
                for l in buf:
                    dst.write(l)
                    written += 1
                return
            if buf:
                eol = eol_of(buf[0]) or last_eol
                first = buf[0].rstrip(b"\r\n").split(b",")
                width = len(first)
                occ = first[7].decode() if len(first) > 7 else "UNDEFINED"
            else:
                eol = last_eol
                width = file_width
                occ = LABOR_NAMES.get(labor.get(pid), "UNDEFINED")
            def before(pp, row_ms):
                # A BUS point goes before an existing row that is later, or at the same time
                # when that row is not the one the leg is anchored to: the leg's first point
                # follows the row it starts from (the previous leg's last row), never precedes it.
                return pp[0] < row_ms or (pp[0] == row_ms and row_ms > pp[6])

            k = 0
            for l in buf:
                ms = int(l.split(b",", 2)[1])
                while k < len(pts) and before(pts[k], ms):
                    dst.write(_bus_row(width, pid, pts[k], occ) + eol)
                    written += 1
                    added += 1
                    k += 1
                dst.write(l)
                written += 1
            while k < len(pts):
                dst.write(_bus_row(width, pid, pts[k], occ) + eol)
                written += 1
                added += 1
                k += 1

        cur = None
        buf = []
        for line in src:
            if eol_of(line):
                last_eol = eol_of(line)
            if not line.strip():
                blank += 1
                continue
            pid = line.split(b",", 1)[0].decode()
            if pid != cur:
                if cur is not None:
                    flush(cur, buf)
                cur = pid
                buf = []
            buf.append(line)
        if cur is not None:
            flush(cur, buf)
        # persons with BUS legs but no trajectory rows at all
        for pid in sorted(newpts):
            flush(pid, [])
    tmp.replace(out)   # replace(), unlike rename(), overwrites an existing file on Windows
    return {"city": city, "bus_legs": nleg, "bus_persons": len(legs),
            "distinct_pairs": len(pairs), "unroutable_pairs": miss,
            "same_node_pairs": same_node,
            "points_added": added, "rows_in": kept, "rows_out": written,
            "blank_lines_dropped": blank,
            "legs_time_shifted": shifted,
            "sec": round(time.time() - t0, 1)}


def _progress(i, n, r):
    print(f"  [{i}/{n}] {r['city']}  legs={r.get('bus_legs', 0):,}  "
          f"added={r.get('points_added', 0):,}  miss={r.get('unroutable_pairs', 0):,}  "
          f"({r.get('sec', '-')}s)", flush=True)


def run_tasks(tasks, jobs, net, mp_context=None, report=_progress):
    """Run process_city over tasks. Workers get the network through an initializer, so
    this works under every start method: fork (shares memory), spawn (macOS, Windows)
    and forkserver (Linux default from Python 3.14). Without mp_context, fork is used
    where the platform has it, to keep one shared copy of a large network."""
    _set_net(net)
    results = []
    if jobs > 1 and len(tasks) > 1:
        if mp_context is None and "fork" in multiprocessing.get_all_start_methods():
            mp_context = multiprocessing.get_context("fork")
        with ProcessPoolExecutor(max_workers=jobs, mp_context=mp_context,
                                 initializer=_set_net, initargs=(net,)) as ex:
            futs = {ex.submit(process_city, t): t[0] for t in tasks}
            for i, f in enumerate(as_completed(futs), 1):
                r = f.result()
                results.append(r)
                report(i, len(tasks), r)
    else:
        for i, t in enumerate(tasks, 1):
            r = process_city(t)
            results.append(r)
            report(i, len(tasks), r)
    return results


def _env_path(name: str) -> Path | None:
    value = (os.environ.get(name) or "").strip()
    return Path(value) if value else None


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--pref", type=int, required=True, help="prefecture code 1-47")
    ap.add_argument("--root", type=Path,
                    default=_env_path("PFLOW_V3_OUTPUT_ROOT"),
                    help="Ver3 output root holding pref_NN/ (or set PFLOW_V3_OUTPUT_ROOT)")
    ap.add_argument("--drm-dir", type=Path,
                    default=_env_path("PFLOW_DRM_DIR"),
                    help="directory of drm_NN.tsv files (or set PFLOW_DRM_DIR)")
    ap.add_argument("--out-root", type=Path, required=True)
    ap.add_argument("--cities", nargs="*", help="restrict to these city codes")
    ap.add_argument("--base-date", default="2020-10-01", help="JST date of the trajectories")
    ap.add_argument("--limit-persons", type=int, default=0)
    ap.add_argument("--jobs", type=int, default=4)
    ap.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()
    if a.root is None:
        ap.error("--root or the PFLOW_V3_OUTPUT_ROOT environment variable is required")
    if a.drm_dir is None:
        ap.error("--drm-dir or the PFLOW_DRM_DIR environment variable is required")

    pdir = a.root / f"pref_{a.pref:02d}"
    tdir = next((d for d in pdir.rglob("trip") if d.is_dir()), None)
    jdir = next((d for d in pdir.rglob("trajectory") if d.is_dir()), None)
    if not tdir or not jdir:
        print(f"ERROR: trip/trajectory not found under {pdir}", file=sys.stderr)
        return 1

    tasks = []
    for t in sorted(tdir.rglob("trip_*.csv")):
        city = t.stem.replace("trip_", "")
        if a.cities and city not in a.cities:
            continue
        j = next((p for p in jdir.rglob(f"trajectory_{city}.csv")), None)
        if j is None:
            print(f"  WARN {city}: no trajectory, skipping", file=sys.stderr)
            continue
        out = a.out_root / f"pref_{a.pref:02d}" / f"trajectory_{city}.csv"
        tasks.append((city, str(t), str(j), str(out), a.base_date, a.limit_persons))

    print(f"prefecture {a.pref:02d}: {len(tasks)} cities")
    for c, t, j, o, *_ in tasks:
        print(f"  {c}  trip={Path(t).stat().st_size/2**20:.0f}MB  traj={Path(j).stat().st_size/2**30:.2f}GB")
    if a.dry_run or not tasks:
        return 0

    drm = a.drm_dir / f"drm_{a.pref:02d}.tsv"
    print(f"loading {drm} ...", flush=True)
    t0 = time.time()
    net = RoadNetwork(drm, None)
    print(f"  {net.links:,} links / {len(net.xy):,} nodes  ({time.time()-t0:.1f}s)", flush=True)

    results = run_tasks(tasks, a.jobs, net)

    a.out_root.mkdir(parents=True, exist_ok=True)
    rep = {"pref": a.pref, "generated_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
           "cities": results,
           "total_points_added": sum(r.get("points_added", 0) for r in results),
           "total_unroutable": sum(r.get("unroutable_pairs", 0) for r in results),
           "elapsed_sec": round(time.time() - t0, 1)}
    (a.out_root / f"_report_pref{a.pref:02d}.json").write_text(
        json.dumps(rep, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n追加 {rep['total_points_added']:,} 点 / 経路失敗 {rep['total_unroutable']:,} "
          f"/ {rep['elapsed_sec']/60:.1f} 分")
    return 0


if __name__ == "__main__":
    sys.exit(main())
