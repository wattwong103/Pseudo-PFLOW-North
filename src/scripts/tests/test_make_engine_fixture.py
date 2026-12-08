"""Tests for make_engine_fixture.py (PPFLOW V3.3 Stage S2 Task 2)."""
from __future__ import annotations

import csv
from pathlib import Path
import re
import sys
import zipfile

import pytest

SCRIPTS_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = SCRIPTS_DIR.parents[1]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import make_engine_fixture  # noqa: E402

LON_MIN, LON_MAX = 139.70, 139.80
LAT_MIN, LAT_MAX = 35.65, 35.72


def _collect_bytes(root: Path) -> dict[str, bytes]:
    files = sorted(p for p in root.rglob("*") if p.is_file())
    assert files, f"no files written under {root}"
    return {p.relative_to(root).as_posix(): p.read_bytes() for p in files}


def _assert_box(lon: float, lat: float, where: str) -> None:
    assert LON_MIN <= lon <= LON_MAX, f"{where}: lon {lon} outside [{LON_MIN}, {LON_MAX}]"
    assert LAT_MIN <= lat <= LAT_MAX, f"{where}: lat {lat} outside [{LAT_MIN}, {LAT_MAX}]"


def _mesh3_code(lon: float, lat: float) -> str:
    p = int(lat * 1.5)
    u = int(lon - 100.0)
    lat_rem1 = lat * 1.5 - p
    lon_rem1 = lon - 100.0 - u
    q = int(lat_rem1 * 8.0)
    v = int(lon_rem1 * 8.0)
    r = int((lat_rem1 * 8.0 - q) * 10.0)
    w = int((lon_rem1 * 8.0 - v) * 10.0)
    return f"{p:02d}{u:02d}{q}{v}{r}{w}"


def _mesh3_bbox(code: str) -> tuple[float, float, float, float]:
    assert len(code) == 8 and code.isdigit()
    p, u = int(code[0:2]), int(code[2:4])
    q, v = int(code[4]), int(code[5])
    r, w = int(code[6]), int(code[7])
    lat_min = p / 1.5 + q / 12.0 + r / 120.0
    lat_max = lat_min + 1.0 / 120.0
    lon_min = 100.0 + u + v / 8.0 + w / 80.0
    lon_max = lon_min + 1.0 / 80.0
    return lon_min, lat_min, lon_max, lat_max


def _tokyo_bessel_to_wgs84(lon: float, lat: float) -> tuple[float, float]:
    """Standard Japanese TKY2JGD / EPSG:4301 -> EPSG:4326 approximation around Tokyo."""
    wgs_lat = lat - 0.00010695 * lat + 0.000017464 * lon + 0.0046017
    wgs_lon = lon - 0.000046038 * lat - 0.000083043 * lon + 0.010040
    return wgs_lon, wgs_lat


def test_fixture_is_deterministic(tmp_path: Path) -> None:
    first = tmp_path / "run_a"
    second = tmp_path / "run_b"
    make_engine_fixture.write_fixture(first)
    make_engine_fixture.write_fixture(second)

    bytes_a = _collect_bytes(first)
    bytes_b = _collect_bytes(second)
    assert bytes_a == bytes_b

    committed = REPO_ROOT / "src" / "test" / "resources" / "fixture_v33"
    assert committed.is_dir(), f"committed fixture missing at {committed}"
    assert _collect_bytes(committed) == bytes_a


def test_fixture_has_no_row_from_real_inputs(tmp_path: Path) -> None:
    dest = tmp_path / "fixture"
    make_engine_fixture.write_fixture(dest)

    # 1. Check household files: 30 in 13101, 10 in 13102, every household number < 100,
    #    every coordinate inside box, one 13-member household.
    hh_counts: dict[str, int] = {}
    max_members = 0
    for hh_csv in sorted((dest / "census" / "kajiwara").glob("*.csv")):
        gcode = hh_csv.name[:5]
        with open(hh_csv, encoding="utf-8", newline="") as f:
            rows = list(csv.reader(f))
        assert len(rows) > 1
        data_rows = rows[1:]
        hh_counts[gcode] = len(data_rows)
        for idx, row in enumerate(data_rows, start=2):
            assert len(row) >= 77, f"{hh_csv.name}:{idx} has {len(row)} cols"
            hh_num = int(row[0])
            assert 0 <= hh_num < 100, f"{hh_csv.name}:{idx} household number {hh_num} >= 100"
            if row[75] != "":
                _assert_box(float(row[75]), float(row[76]), f"{hh_csv.name}:{idx}")
            members = 0
            for age_col in [14, 16, 18, 20, *range(22, 75, 2)]:
                if row[age_col] != "" and int(row[age_col]) >= 0:
                    members += 1
            max_members = max(max_members, members)

    assert hh_counts == {"13101": 30, "13102": 10}
    assert max_members >= 13

    # 2. Check coordinates in all point-bearing processing CSVs (plus EPSG:4301 -> EPSG:4326).
    proc = dest / "processing"
    point_specs = [
        ("base_station.csv", 1, 2),
        ("city_boundary.csv", 6, 7),
        ("city_hospital.csv", 1, 2),
        ("city_restaurant.csv", 20, 21),
        ("city_retail.csv", 20, 21),
        ("city_pre_school.csv", 2, 3),
        ("city_school.csv", 3, 4),
        ("city_tatemono.csv", 1, 2),
        ("school/primary_13.csv", 2, 3),
        ("school/secondary_13.csv", 2, 3),
    ]
    for rel_path, lon_col, lat_col in point_specs:
        csv_path = proc / rel_path
        with open(csv_path, encoding="utf-8", newline="") as f:
            rows = list(csv.reader(f))[1:]
        assert rows, f"{rel_path} has no data rows"
        for idx, row in enumerate(rows, start=2):
            lon, lat = float(row[lon_col]), float(row[lat_col])
            _assert_box(lon, lat, f"{rel_path}:{idx}")
            if rel_path in ("city_restaurant.csv", "city_retail.csv"):
                wgs_lon, wgs_lat = _tokyo_bessel_to_wgs84(lon, lat)
                _assert_box(wgs_lon, wgs_lat, f"{rel_path}:{idx}(WGS84)")
                assert _mesh3_code(lon, lat) == _mesh3_code(wgs_lon, wgs_lat), (
                    f"{rel_path}:{idx} shifted 3rd-order mesh on EPSG:4301->4326"
                )

    # city_boundary.csv column 1 must use t/f (S3 Task 2 contract).
    with open(proc / "city_boundary.csv", encoding="utf-8", newline="") as f:
        daitoshi_flags = [row[1] for row in list(csv.reader(f))[1:]]
    assert set(daitoshi_flags) == {"t", "f"}

    # School reference household numbers must also be < 100.
    for rel_path in ("school/primary_13.csv", "school/secondary_13.csv"):
        with open(proc / rel_path, encoding="utf-8", newline="") as f:
            for idx, row in enumerate(list(csv.reader(f))[1:], start=2):
                _, hh_str = row[0].split("_")
                assert 0 <= int(hh_str) < 100, f"{rel_path}:{idx} household {row[0]}"

    # 13102 has no pre-school, no hospital (Task 9 zero_weights), and no restaurant (Task 10 fallback);
    # 13101 and 13102 share at least one mesh, and every mesh bbox lies inside the fixture box.
    with open(proc / "city_pre_school.csv", encoding="utf-8", newline="") as f:
        preschool_cities = {row[0] for row in list(csv.reader(f))[1:]}
    assert preschool_cities == {"13101"}

    with open(proc / "city_restaurant.csv", encoding="utf-8", newline="") as f:
        restaurant_cities = {row[7] for row in list(csv.reader(f))[1:]}
    assert restaurant_cities == {"13101"}

    meshes_by_city: dict[str, set[str]] = {"13101": set(), "13102": set()}
    with open(proc / "mesh_ecensus.csv", encoding="utf-8", newline="") as f:
        for idx, row in enumerate(list(csv.reader(f))[1:], start=2):
            lon0, lat0, lon1, lat1 = _mesh3_bbox(row[0])
            _assert_box(lon0, lat0, f"mesh_ecensus:{idx}:sw")
            _assert_box(lon1, lat1, f"mesh_ecensus:{idx}:ne")
            meshes_by_city.setdefault(row[1], set()).add(row[0])
    assert meshes_by_city["13101"] & meshes_by_city["13102"], "expected a shared mesh"
    assert len(meshes_by_city["13102"]) >= 2

    # Reachable all-zero rows exist in both Markov (purpose 200 or 300) and act_transport.csv.
    with open(proc / "markov" / "fixture_trip_nolabor_male_prob.csv", encoding="utf-8", newline="") as f:
        mk_rows = list(csv.reader(f))
    has_reachable_zero_mk = False
    for row in mk_rows:
        for cell in row[1:]:
            parts = cell.strip().split()
            purpose = int(parts[0])
            probs = [float(parts[j]) for j in range(2, len(parts), 2)]
            if purpose in (200, 300) and all(p == 0.0 for p in probs):
                has_reachable_zero_mk = True
    assert has_reachable_zero_mk

    with open(proc / "act_transport.csv", encoding="utf-8", newline="") as f:
        mode_rows = list(csv.reader(f))[1:]
    assert any(
        int(r[1]) == 2 and int(r[3]) == 1 and int(r[4]) == 2 and int(r[5]) == 5
        and all(float(r[c]) == 0.0 for c in (12, 13, 18, 19))
        for r in mode_rows
    )

    # Check bus stops zip, railnetwork.tsv, and drm_{11,12,13,14}.tsv lie strictly inside fixture box.
    bus_zip = proc / "bus_stop" / "P11-22_13_GML.zip"
    assert bus_zip.is_file()
    with zipfile.ZipFile(bus_zip, "r") as zf:
        xml_text = zf.read("P11-22_13.xml").decode("utf-8")
    pos_matches = re.findall(r"<gml:pos>([0-9.]+)\s+([0-9.]+)</gml:pos>", xml_text)
    assert len(pos_matches) >= 20
    for idx, (lat_s, lon_s) in enumerate(pos_matches, start=1):
        _assert_box(float(lon_s), float(lat_s), f"P11-22_13.xml:{idx}")

    coord_pair_re = re.compile(r"([0-9.]+)\s+([0-9.]+)")
    rail_tsv = proc / "network" / "railnetwork.tsv"
    assert rail_tsv.is_file()
    for idx, line in enumerate(rail_tsv.read_text(encoding="utf-8").splitlines(), start=1):
        cols = line.split("\t")
        assert len(cols) == 9
        _assert_box(float(cols[4]), float(cols[5]), f"railnetwork.tsv:{idx}:src")
        _assert_box(float(cols[6]), float(cols[7]), f"railnetwork.tsv:{idx}:tgt")
        for mx, my in coord_pair_re.findall(cols[8]):
            _assert_box(float(mx), float(my), f"railnetwork.tsv:{idx}:wkt")

    for pref in ("11", "12", "13", "14"):
        drm_tsv = proc / "network" / f"drm_{pref}.tsv"
        assert drm_tsv.is_file()
        for idx, line in enumerate(drm_tsv.read_text(encoding="utf-8").splitlines(), start=1):
            cols = line.split("\t")
            assert len(cols) == 13
            for mx, my in coord_pair_re.findall(cols[12]):
                _assert_box(float(mx), float(my), f"drm_{pref}.tsv:{idx}:wkt")


def test_refuses_existing_folder(tmp_path: Path) -> None:
    existing = tmp_path / "already_here"
    existing.mkdir()
    with pytest.raises(FileExistsError):
        make_engine_fixture.write_fixture(existing)
    assert make_engine_fixture.main([str(existing)]) == 1
