"""scripts/repair/patch_bus_trajectory.py on synthetic data (Antigravity review of PR for PPFLOW-1204).

Everything is made up here: a four-node road line, a few persons, two cities. No real
trajectory, trip or network file is read.
"""
import multiprocessing
import sys
import time
from pathlib import Path

import pytest

REPAIR_DIR = Path(__file__).resolve().parents[3] / "scripts" / "repair"
if str(REPAIR_DIR) not in sys.path:
    sys.path.insert(0, str(REPAIR_DIR))

import patch_bus_trajectory as pbt  # noqa: E402

LAT = 35.680
LONS = [139.700, 139.703, 139.706, 139.709]       # road line N0 - N1 - N2 - N3
JST_2020_10_01_MS = 1601478000000                  # 2020-10-01 00:00 JST = 2020-09-30 15:00 UTC


# ---------------------------------------------------------------- fixtures

def _drm_row(gid, a, b, ax, ay, bx, by):
    return f"{gid}\t{a}\t{b}\t270\t3\t1\t1\t5\t{ax}\t{ay}\t{bx}\t{by}\tLINESTRING({ax} {ay},{bx} {by})\n"


@pytest.fixture
def net(tmp_path):
    rows = "".join(_drm_row(f"L{i}", f"N{i}", f"N{i+1}", LONS[i], LAT, LONS[i + 1], LAT) for i in range(3))
    f = tmp_path / "drm_13.tsv"
    f.write_text(rows, encoding="utf-8")
    return pbt.RoadNetwork(f)


@pytest.fixture
def utc_host(monkeypatch):
    """Run as if on a UTC host (CI, a Linux VM), where a naive date is 9 h off JST."""
    if not hasattr(time, "tzset"):
        pytest.skip("time.tzset is POSIX only")
    monkeypatch.setenv("TZ", "UTC")
    time.tzset()
    yield
    monkeypatch.undo()
    time.tzset()


def _ms(sec_of_day):
    return JST_2020_10_01_MS + sec_of_day * 1000


def _traj_row(pid, sec, lon, lat, mode=1, occ="WORKER", trip_id="1000", width=10):
    hh, mm, ss = sec // 3600, sec % 3600 // 60, sec % 60
    cols = [str(pid), str(_ms(sec)), f"2020-10-01 {hh:02d}:{mm:02d}:{ss:02d}", f"{lon:.6f}", f"{lat:.6f}",
            str(mode), "2", occ, ""]
    if width >= 10:
        cols.append(trip_id)
    return ",".join(cols) + "\n"


def _trip_row(pid, dep, olon, olat, dlon, dlat, mode=pbt.BUS, labor=21, trip_id=1001):
    return f"{pid},{dep},{olon},{olat},{dlon},{dlat},{mode},2,{labor},{trip_id},{dep + 600},600\n"


def _city(tmp_path, name, trips, trajs):
    d = tmp_path / name
    d.mkdir()
    trip = d / f"trip_{name}.csv"
    traj = d / f"trajectory_{name}.csv"
    trip.write_text("".join(trips), encoding="utf-8")
    traj.write_text("".join(trajs), encoding="utf-8")
    out = tmp_path / "out" / f"trajectory_{name}.csv"
    return (name, str(trip), str(traj), str(out), "2020-10-01", 0)


def _rows(path):
    return [line.split(",") for line in Path(path).read_text(encoding="utf-8").splitlines()]


def _bus(rows, pid):
    return [r for r in rows if r[0] == str(pid) and r[5] == str(pbt.BUS)]


# ---------------------------------------------------------------- time zone (HIGH)

def test_base_instant_is_jst_midnight_on_a_utc_host(utc_host):
    base, base_ms = pbt.base_instant("2020-10-01")
    assert base_ms == JST_2020_10_01_MS, "a naive strptime would give 2020-10-01 00:00 UTC, 9 h late"
    assert base.strftime("%Y-%m-%d %H:%M:%S") == "2020-10-01 00:00:00"


# ---------------------------------------------------------------- anchor (MEDIUM)

def test_anchor_walks_past_a_point_exactly_at_departure():
    # still moving at dep=28800: points at 28700, 28800, 28900, then a long stop
    assert pbt.anchor([28700, 28800, 28900, 34200], 28800) == 28900


def test_anchor_walks_past_points_in_the_same_second():
    assert pbt.anchor([100, 150, 170, 170, 190], 160) == 190


def test_anchor_stops_at_a_gap_and_at_max_shift():
    assert pbt.anchor([100, 150, 170, 600], 160) == 170           # 430 s gap ends the movement
    assert pbt.anchor(list(range(0, 2000, 10)), 105) == 400       # 105 + MAX_SHIFT(300) = 405
    assert pbt.anchor([], 160) == 160
    assert pbt.anchor([500], 160) == 160                          # nothing before dep


# ---------------------------------------------------------------- nearest (LOW)

def test_nearest_finds_a_closer_node_across_the_cell_boundary(tmp_path):
    # Y shares the query's 0.01-degree cell but is ~0.9 km away; X is ~20 m away in the next cell
    f = tmp_path / "drm.tsv"
    f.write_text(_drm_row("L", "Y", "X", 139.7001, 35.6805, 139.7101, 35.6805), encoding="utf-8")
    assert pbt.RoadNetwork(f).nearest(139.7099, 35.6805) == "X"


# ---------------------------------------------------------------- one city end to end

def test_city_end_to_end(tmp_path, net, utc_host):
    task = _city(
        tmp_path, "13101",
        trips=[
            # P1: bus N0 -> N3 at 08:00, still walking until 08:01:40 in the trajectory
            _trip_row(1, 28800, LONS[0], LAT, LONS[3], LAT, trip_id=1001),
            # P2: a bus leg and no trajectory rows at all; labor 22 = JOBLESS
            _trip_row(2, 36000, LONS[0], LAT, LONS[3], LAT, labor=22, trip_id=2001),
            # P3: both stops snap to N1
            _trip_row(3, 39600, LONS[1] + 0.0001, LAT + 0.0001, LONS[1] - 0.0001, LAT - 0.0001, trip_id=3001),
            # P4: stops 5 km from any road node
            _trip_row(4, 43200, 139.80, 35.70, 139.81, 35.70, trip_id=4001),
            # a walk leg is not touched
            _trip_row(1, 34000, LONS[3], LAT, LONS[0], LAT, mode=1, trip_id=1002),
        ],
        trajs=[
            _traj_row(1, 28700, LONS[0] - 0.001, LAT),
            _traj_row(1, 28800, LONS[0] - 0.0005, LAT),
            _traj_row(1, 28900, LONS[0], LAT),
            _traj_row(1, 34200, LONS[3], LAT),
            _traj_row(3, 39000, LONS[1], LAT, occ="COLLEGE"),
            _traj_row(4, 43000, 139.80, 35.70),
        ])

    pbt._set_net(net)
    r = pbt.process_city(task)
    rows = _rows(task[3])

    assert r["bus_legs"] == 4
    assert {len(row) for row in rows} == {10}, "BUS rows match the 10-column input (trip_id last)"

    b1 = _bus(rows, 1)
    assert [float(row[3]) for row in b1] == LONS, "routed along the road N0 -> N3"
    assert int(b1[0][1]) == _ms(28900), "anchored at 08:01:40 JST, past the point at 08:00 (on a UTC host)"
    assert b1[0][2] == "2020-10-01 08:01:40", "the date column is JST wall time too"
    assert {row[9] for row in b1} == {"1001"}, "trip_id comes from the trip row"
    assert {row[7] for row in b1} == {"WORKER"}
    p1 = [int(row[1]) for row in rows if row[0] == "1"]
    assert p1 == sorted(p1), "the person's rows stay in time order"
    assert len([row for row in rows if row[0] == "1"]) == 4 + 4

    b2 = _bus(rows, 2)
    assert len(b2) == 4, "a bus-only person with no trajectory rows is written"
    assert {row[7] for row in b2} == {"JOBLESS"} and {row[9] for row in b2} == {"2001"}
    assert rows[-1][0] == "2", "appended after the existing persons"

    b3 = _bus(rows, 3)
    assert [(float(row[3]), float(row[4])) for row in b3] == [
        (round(LONS[1] + 0.0001, 6), round(LAT + 0.0001, 6)), (round(LONS[1] - 0.0001, 6), round(LAT - 0.0001, 6))
    ], "stops on one road node: the two stops are written, not nothing"
    assert r["same_node_pairs"] == 1

    assert len(_bus(rows, 4)) == 2, "no road route: the two stops are written"
    assert r["unroutable_pairs"] == 1
    assert r["rows_in"] == 6 and r["rows_out"] == 6 + r["points_added"]


def _modes(rows, pid):
    seq = []
    for row in rows:
        if row[0] == str(pid) and (not seq or seq[-1] != row[5]):
            seq.append(row[5])
    return seq


def test_bus_leg_follows_the_row_it_is_anchored_to(tmp_path, net):
    # still walking at 08:00; the anchor row is at 08:01:40.500, a sub-second time
    anchor_row = _traj_row(1, 28900, LONS[0], LAT).split(",")
    anchor_row[1] = str(_ms(28900) + 500)
    task = _city(tmp_path, "13109",
                 trips=[_trip_row(1, 28800, LONS[0], LAT, LONS[3], LAT)],
                 trajs=[_traj_row(1, 28700, LONS[0] - 0.001, LAT), _traj_row(1, 28800, LONS[0] - 0.0005, LAT),
                        ",".join(anchor_row), _traj_row(1, 34200, LONS[3], LAT)])
    pbt._set_net(net)
    pbt.process_city(task)
    rows = _rows(task[3])
    assert _modes(rows, 1) == ["1", str(pbt.BUS), "1"], "walk, bus, walk: no ping-pong at the anchor"
    assert int(_bus(rows, 1)[0][1]) == _ms(28900) + 500, "the leg starts at the anchor row's ms"


def test_end_to_end_mode_sequence_has_no_ping_pong(tmp_path, net):
    task = _city(tmp_path, "13110",
                 trips=[_trip_row(1, 28800, LONS[0], LAT, LONS[3], LAT)],
                 trajs=[_traj_row(1, 28700, LONS[0] - 0.001, LAT), _traj_row(1, 28800, LONS[0] - 0.0005, LAT),
                        _traj_row(1, 28900, LONS[0], LAT), _traj_row(1, 34200, LONS[3], LAT)])
    pbt._set_net(net)
    pbt.process_city(task)
    assert _modes(_rows(task[3]), 1) == ["1", str(pbt.BUS), "1"]


def test_nine_column_input_gets_nine_column_bus_rows(tmp_path, net):
    task = _city(tmp_path, "13102",
                 trips=[_trip_row(1, 28800, LONS[0], LAT, LONS[3], LAT)],
                 trajs=[_traj_row(1, 28000, LONS[0], LAT, width=9), _traj_row(1, 30000, LONS[3], LAT, width=9)])
    pbt._set_net(net)
    pbt.process_city(task)
    rows = _rows(task[3])
    assert len(_bus(rows, 1)) == 4
    assert {len(row) for row in rows} == {9}


def test_legacy_nine_column_trip_rows_are_read(tmp_path, net):
    legacy = f"1,28800,{LONS[0]},{LAT},{LONS[3]},{LAT},{pbt.BUS},2,21\n"   # pid ... labor, no trip_id
    task = _city(tmp_path, "13107", trips=[legacy], trajs=[_traj_row(1, 28000, LONS[0], LAT)])
    pbt._set_net(net)
    r = pbt.process_city(task)
    assert r["bus_legs"] == 1, "a 9-column trip row is not skipped"
    b = _bus(_rows(task[3]), 1)
    assert len(b) == 4 and {row[9] for row in b} == {"0"}, "trip_id 0 when the trip row has none"


def test_blank_lines_and_split_person_blocks_get_bus_rows_once(tmp_path, net):
    task = _city(tmp_path, "13108",
                 trips=[_trip_row(1, 28800, LONS[0], LAT, LONS[3], LAT)],
                 trajs=[_traj_row(1, 28000, LONS[0], LAT), "\n",
                        _traj_row(2, 28000, LONS[1], LAT, mode=1),
                        _traj_row(1, 30000, LONS[3], LAT)])
    pbt._set_net(net)
    r = pbt.process_city(task)
    rows = _rows(task[3])
    assert len(_bus(rows, 1)) == 4, "person 1's rows come in two blocks; its BUS rows are written once"
    assert r["blank_lines_dropped"] == 1
    assert all(row != [""] for row in rows)


def test_city_without_bus_legs_is_copied_unchanged(tmp_path, net):
    task = _city(tmp_path, "13103",
                 trips=[_trip_row(1, 28800, LONS[0], LAT, LONS[3], LAT, mode=1)],
                 trajs=[_traj_row(1, 28800, LONS[0], LAT), _traj_row(1, 29000, LONS[3], LAT)])
    pbt._set_net(net)
    r = pbt.process_city(task)
    assert r["bus_legs"] == 0
    assert Path(task[3]).read_bytes() == Path(task[2]).read_bytes()


def test_rerun_replaces_an_existing_output(tmp_path, net):
    task = _city(tmp_path, "13104",
                 trips=[_trip_row(1, 28800, LONS[0], LAT, LONS[3], LAT)],
                 trajs=[_traj_row(1, 28000, LONS[0], LAT)])
    pbt._set_net(net)
    pbt.process_city(task)
    first = Path(task[3]).read_bytes()
    pbt.process_city(task)
    assert Path(task[3]).read_bytes() == first
    assert not Path(task[3] + ".part").exists()


# ---------------------------------------------------------------- worker processes (HIGH)

def test_parallel_run_works_under_spawn(tmp_path, net):
    """spawn (macOS, Windows) and forkserver (Linux, Python 3.14+) do not inherit the
    parent's globals: the network must reach each worker through the initializer."""
    tasks = [
        _city(tmp_path, "13105", trips=[_trip_row(1, 28800, LONS[0], LAT, LONS[3], LAT)],
              trajs=[_traj_row(1, 28000, LONS[0], LAT)]),
        _city(tmp_path, "13106", trips=[_trip_row(1, 28800, LONS[3], LAT, LONS[0], LAT)],
              trajs=[_traj_row(1, 28000, LONS[3], LAT)]),
    ]
    pbt._set_net(None)   # nothing to inherit, as in a spawned worker
    results = pbt.run_tasks(tasks, 2, net, mp_context=multiprocessing.get_context("spawn"),
                            report=lambda *a: None)
    assert sorted(r["city"] for r in results) == ["13105", "13106"]
    assert all(r["points_added"] == 4 for r in results)
