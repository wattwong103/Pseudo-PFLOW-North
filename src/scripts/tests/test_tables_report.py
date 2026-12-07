"""Tests for tables_report.py (S2 Task 14)."""
from __future__ import annotations

import pytest

from make_tables_example import write_example
import tables_report


def test_report_on_the_example(tmp_path):
    release = write_example(tmp_path)
    rep = tables_report.report(release)

    # Five persons, weights 2.0 each -> total weight 10.0; 9 trips total (weighted 18.0).
    # Modes: train 2/9, car 3/9, bicycle 3/9, walk 1/9, bus 0, mix 0, community_bus 0.
    shares = rep["main_mode_share"]
    assert shares["train"] == pytest.approx(2.0 / 9.0)
    assert shares["car"] == pytest.approx(3.0 / 9.0)
    assert shares["bicycle"] == pytest.approx(3.0 / 9.0)
    assert shares["walk"] == pytest.approx(1.0 / 9.0)
    assert shares["bus"] == pytest.approx(0.0)
    assert shares["mix"] == pytest.approx(0.0)
    assert shares["community_bus"] == pytest.approx(0.0)
    assert sum(shares.values()) == pytest.approx(1.0)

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


def test_main_mode_shares_cover_every_mode_including_mix(tmp_path):
    assert (6, "mix") in tables_report.MAIN_MODE_ORDER
    release = write_example(tmp_path)
    trips_csv = release / "trips" / "13" / "trips_13101.csv"
    lines = trips_csv.read_text(encoding="utf-8").splitlines()
    # Change the first trip's mode (column 6) to 6 (mix).
    cols = lines[1].split(",")
    cols[6] = "6"
    lines[1] = ",".join(cols)
    trips_csv.write_text("\n".join(lines) + "\n", encoding="utf-8")

    rep = tables_report.report(release)
    shares = rep["main_mode_share"]
    assert shares["mix"] == pytest.approx(1.0 / 9.0)
    assert sum(shares.values()) == pytest.approx(1.0)


def test_report_respects_unequal_person_weights(tmp_path):
    release = write_example(tmp_path)
    persons_csv = release / "persons" / "13" / "persons_13101.csv"
    lines = persons_csv.read_text(encoding="utf-8").splitlines()
    # Distinct weights for A (0 trips), B (2 train: 2400s, 2400s), C (2 car: 1800s, 1800s),
    # D (3 bicycle: 900s, 900s, 1500s), E (1 walk: 900s, 1 car: 600s).
    # Total person weight = 10 + 5 + 3 + 4 + 1 = 23.0; going-out weight = 13.0.
    # Weighted trips = 2*5 + 2*3 + 3*4 + 2*1 = 30.0.
    # Weighted mode trips: train=10, car=7, bicycle=12, walk=1.
    # Weighted travel time = 5*4800 + 3*3600 + 4*3300 + 1*1500 = 49500.0 -> mean = 1650.0 s.
    weights = ("10.000000", "5.000000", "3.000000", "4.000000", "1.000000")
    updated = [lines[0]]
    for idx, row in enumerate(lines[1:]):
        cols = row.split(",")
        cols[-1] = weights[idx]
        updated.append(",".join(cols))
    persons_csv.write_text("\n".join(updated) + "\n", encoding="utf-8")

    rep = tables_report.report(release)
    assert rep["share_at_home_all_day"] == pytest.approx(10.0 / 23.0)
    assert rep["trips_per_person_who_goes_out"] == pytest.approx(30.0 / 13.0)

    shares = rep["main_mode_share"]
    assert shares["train"] == pytest.approx(10.0 / 30.0)
    assert shares["car"] == pytest.approx(7.0 / 30.0)
    assert shares["bicycle"] == pytest.approx(12.0 / 30.0)
    assert shares["walk"] == pytest.approx(1.0 / 30.0)
    assert shares["bus"] == pytest.approx(0.0)
    assert shares["mix"] == pytest.approx(0.0)
    assert shares["community_bus"] == pytest.approx(0.0)
    assert sum(shares.values()) == pytest.approx(1.0)

    assert rep["mean_travel_time_s"]["overall"] == pytest.approx(49500.0 / 30.0)
