"""Tests for make_engine_fixture.py (PPFLOW V3.3 Stage S2 Task 2)."""
import csv
from pathlib import Path
import sys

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

    # 2. Check coordinates in all point-bearing processing CSVs.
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
            _assert_box(float(row[lon_col]), float(row[lat_col]), f"{rel_path}:{idx}")

    # School reference household numbers must also be < 100.
    for rel_path in ("school/primary_13.csv", "school/secondary_13.csv"):
        with open(proc / rel_path, encoding="utf-8", newline="") as f:
            for idx, row in enumerate(list(csv.reader(f))[1:], start=2):
                _, hh_str = row[0].split("_")
                assert 0 <= int(hh_str) < 100, f"{rel_path}:{idx} household {row[0]}"

    # 13102 has no pre-school; 13101 and 13102 share at least one mesh.
    with open(proc / "city_pre_school.csv", encoding="utf-8", newline="") as f:
        preschool_cities = {row[0] for row in list(csv.reader(f))[1:]}
    assert "13101" in preschool_cities
    assert "13102" not in preschool_cities

    meshes_by_city: dict[str, set[str]] = {"13101": set(), "13102": set()}
    with open(proc / "mesh_ecensus.csv", encoding="utf-8", newline="") as f:
        for row in list(csv.reader(f))[1:]:
            meshes_by_city.setdefault(row[1], set()).add(row[0])
    assert meshes_by_city["13101"] & meshes_by_city["13102"], "expected a shared mesh"


def test_refuses_existing_folder(tmp_path: Path) -> None:
    existing = tmp_path / "already_here"
    existing.mkdir()
    with pytest.raises(FileExistsError):
        make_engine_fixture.write_fixture(existing)
    assert make_engine_fixture.main([str(existing)]) == 1
