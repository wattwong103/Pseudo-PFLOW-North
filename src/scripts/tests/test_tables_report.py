"""Tests for tables_report.py (S2 Task 14)."""
from __future__ import annotations

import pytest

from make_tables_example import write_example
import tables_report


def test_report_on_the_example(tmp_path):
    release = write_example(tmp_path)
    rep = tables_report.report(release)

    # Five persons, weights 2.0 each -> total weight 10.0; 9 trips total (weighted 18.0).
    # Modes: train 2/9, car 3/9, bicycle 3/9, walk 1/9, bus 0, community_bus 0.
    shares = rep["main_mode_share"]
    assert shares["train"] == pytest.approx(2.0 / 9.0)
    assert shares["car"] == pytest.approx(3.0 / 9.0)
    assert shares["bicycle"] == pytest.approx(3.0 / 9.0)
    assert shares["walk"] == pytest.approx(1.0 / 9.0)
    assert shares["bus"] == pytest.approx(0.0)
    assert shares["community_bus"] == pytest.approx(0.0)

    # At home all day: 1 of 5 (person A).
    assert rep["share_at_home_all_day"] == pytest.approx(1.0 / 5.0)

    # Trips per person who goes out: 9 / 4.
    assert rep["trips_per_person_who_goes_out"] == pytest.approx(9.0 / 4.0)

    # Workers (labor 21) with a stay of place_kind 'work': B and C -> 2 / 2 = 1.0.
    assert rep["worker_work_stay_share"] == pytest.approx(1.0)

    # Share of days with a car trip: C and E -> 2 / 5.
    assert rep["share_of_days_with_car_trip"] == pytest.approx(2.0 / 5.0)

    # Car share by age band:
    # 0-17: person E (age 9) has 2 trips (walk, car) -> 1/2
    # 18-39: B (age 35, 2 train) + D (age 20, 3 bike) -> 0/5
    # 40-64: C (age 42, 2 car) -> 2/2 = 1.0
    # 65+: A (age 70, 0 trips) -> None
    by_age = rep["car_share_by_age_band"]
    assert by_age["0-17"] == pytest.approx(0.5)
    assert by_age["18-39"] == pytest.approx(0.0)
    assert by_age["40-64"] == pytest.approx(1.0)
    assert by_age["65+"] is None

    # Departures by hour sum to 1.0 over 9 trips.
    dep_hours = rep["departures_by_hour"]
    assert sum(dep_hours.values()) == pytest.approx(1.0)
    assert dep_hours["7"] == pytest.approx(1.0 / 9.0)   # B trip 1 at 27000
    assert dep_hours["8"] == pytest.approx(2.0 / 9.0)   # C trip 1 (30600), E trip 1 (28800)
    assert dep_hours["17"] == pytest.approx(2.0 / 9.0)  # C trip 2 (61200), D trip 2 (61200)

    # Mean travel time and stay length are populated overall and by purpose.
    assert rep["mean_travel_time_s"]["overall"] == pytest.approx(
        (2400 + 2400 + 1800 + 1800 + 900 + 900 + 1500 + 900 + 600) / 9.0
    )
    assert "office" in rep["mean_travel_time_s"]["by_purpose"]
    assert rep["mean_stay_length_s"]["overall"] > 0.0
    assert "home" in rep["mean_stay_length_s"]["by_purpose"]

    # Car share by distance class keys are all present.
    by_dist = rep["car_share_by_distance_class"]
    assert set(by_dist.keys()) == {"<1km", "1-3km", "3-10km", "10km+"}


def test_report_respects_unequal_person_weights(tmp_path):
    release = write_example(tmp_path)
    persons_csv = release / "persons" / "13" / "persons_13101.csv"
    lines = persons_csv.read_text(encoding="utf-8").splitlines()
    # Give person A (first row, at home all day) weight 10.000000 and others 1.000000 -> total weight 14.0.
    updated = [lines[0]]
    for idx, row in enumerate(lines[1:]):
        cols = row.split(",")
        cols[-1] = "10.000000" if idx == 0 else "1.000000"
        updated.append(",".join(cols))
    persons_csv.write_text("\n".join(updated) + "\n", encoding="utf-8")

    rep = tables_report.report(release)
    assert rep["share_at_home_all_day"] == pytest.approx(10.0 / 14.0)
    assert rep["trips_per_person_who_goes_out"] == pytest.approx(9.0 / 4.0)
