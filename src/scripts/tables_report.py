#!/usr/bin/env python3
"""
tables_report.py -- compute weighted summary metrics for a ppflow_tables_v1 release (spec 4.4, S2 Task 14).

Every metric is weighted by persons.weight. No external reference numbers are attached in S2 (added in S3).
Pure stdlib.
"""
from __future__ import annotations

import csv
import json
import sys
from collections import defaultdict
from pathlib import Path

_SCRIPTS_DIR = str(Path(__file__).resolve().parent)
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

from tables_schema import load_codes, load_schema, parse_cell  # noqa: E402

def _main_mode_order(codes: dict | None = None) -> tuple[tuple[int, str], ...]:
    mode_table = (codes if codes is not None else load_codes())["mode"]
    return tuple(
        (int(code), name)
        for code, name in sorted(mode_table.items(), key=lambda kv: int(kv[0]))
    )


MAIN_MODE_ORDER = _main_mode_order()
CAR_MODE = 3
WORKER_LABOR = 21
AGE_BANDS = ("0-17", "18-39", "40-64", "65+")
DISTANCE_CLASSES = ("<1km", "1-3km", "3-10km", "10km+")


def _age_band(age: int) -> str:
    if age <= 17:
        return "0-17"
    if age <= 39:
        return "18-39"
    if age <= 64:
        return "40-64"
    return "65+"


def _distance_class(straight_m: float) -> str:
    if straight_m < 1000.0:
        return "<1km"
    if straight_m < 3000.0:
        return "1-3km"
    if straight_m < 10000.0:
        return "3-10km"
    return "10km+"


def _list_city_files(release: Path, table: str) -> dict[str, Path]:
    folder = release / table
    if not folder.is_dir():
        return {}
    found: dict[str, Path] = {}
    prefix = f"{table}_"
    for pref_dir in sorted(folder.iterdir()):
        if not pref_dir.is_dir():
            continue
        for csv_path in sorted(pref_dir.iterdir()):
            name = csv_path.name
            if csv_path.is_file() and name.startswith(prefix) and name.endswith(".csv"):
                city = name[len(prefix) : -len(".csv")]
                found[city] = csv_path
    return found


def _read_typed_rows(path: Path, columns: list[dict]) -> list[dict]:
    with open(path, encoding="utf-8", newline="") as f:
        reader = csv.reader(f)
        header = next(reader, None)
        expected = [c["name"] for c in columns]
        if header != expected:
            raise ValueError(f"{path}: header {header!r} != {expected!r}")
        rows = []
        for cells in reader:
            rows.append({col["name"]: parse_cell(cell, col) for cell, col in zip(cells, columns)})
        return rows


def report(release: Path) -> dict:
    """Return weighted summary metrics for one ppflow_tables_v1 engine release."""
    release = Path(release)
    schema = load_schema("engine")["tables"]
    codes = load_codes()
    mode_order = _main_mode_order(codes)
    purpose_names: dict[int, str] = {int(k): v for k, v in codes["purpose"].items()}

    persons_files = _list_city_files(release, "persons")
    stays_files = _list_city_files(release, "stays")
    trips_files = _list_city_files(release, "trips")

    total_person_weight = 0.0
    home_all_day_weight = 0.0
    going_out_weight = 0.0
    car_day_weight = 0.0

    worker_total_weight = 0.0
    worker_with_work_stay_weight = 0.0

    total_trip_weight = 0.0
    mode_trip_weight: dict[int, float] = defaultdict(float)

    travel_time_weighted_sum = 0.0
    travel_time_by_purpose_sum: dict[str, float] = defaultdict(float)
    travel_time_by_purpose_wt: dict[str, float] = defaultdict(float)

    stay_len_weighted_sum = 0.0
    stay_len_total_wt = 0.0
    stay_len_by_purpose_sum: dict[str, float] = defaultdict(float)
    stay_len_by_purpose_wt: dict[str, float] = defaultdict(float)

    dep_hour_weight: dict[str, float] = {str(h): 0.0 for h in range(24)}

    age_band_trip_wt: dict[str, float] = {b: 0.0 for b in AGE_BANDS}
    age_band_car_wt: dict[str, float] = {b: 0.0 for b in AGE_BANDS}

    dist_class_trip_wt: dict[str, float] = {d: 0.0 for d in DISTANCE_CLASSES}
    dist_class_car_wt: dict[str, float] = {d: 0.0 for d in DISTANCE_CLASSES}

    for city, p_path in sorted(persons_files.items()):
        persons = _read_typed_rows(p_path, schema["persons"]["columns"])
        stays = (
            _read_typed_rows(stays_files[city], schema["stays"]["columns"])
            if city in stays_files
            else []
        )
        trips = (
            _read_typed_rows(trips_files[city], schema["trips"]["columns"])
            if city in trips_files
            else []
        )

        stays_by_pid: dict[int, list[dict]] = defaultdict(list)
        for s in stays:
            stays_by_pid[s["person_id"]].append(s)
        trips_by_pid: dict[int, list[dict]] = defaultdict(list)
        for t in trips:
            trips_by_pid[t["person_id"]].append(t)

        for p in persons:
            pid = p["person_id"]
            w = float(p["weight"])
            age = int(p["age"])
            band = _age_band(age)
            p_stays = stays_by_pid.get(pid, [])
            p_trips = trips_by_pid.get(pid, [])
            stay_by_seq = {s["seq"]: s for s in p_stays}

            total_person_weight += w
            if not p_trips:
                home_all_day_weight += w
            else:
                going_out_weight += w

            if any(t["mode"] == CAR_MODE for t in p_trips):
                car_day_weight += w

            if p["labor"] == WORKER_LABOR:
                worker_total_weight += w
                if any(s["place_kind"] == "work" for s in p_stays):
                    worker_with_work_stay_weight += w

            for s in p_stays:
                dur = float(s["end_s"] - s["start_s"])
                p_name = purpose_names.get(s["purpose"], str(s["purpose"]))
                stay_len_weighted_sum += w * dur
                stay_len_total_wt += w
                stay_len_by_purpose_sum[p_name] += w * dur
                stay_len_by_purpose_wt[p_name] += w

            for t in p_trips:
                total_trip_weight += w
                mode = int(t["mode"])
                mode_trip_weight[mode] += w

                tt = float(t["arr_s"] - t["dep_s"])
                travel_time_weighted_sum += w * tt
                dest_stay = stay_by_seq.get(t["to_seq"])
                if dest_stay is not None:
                    p_name = purpose_names.get(dest_stay["purpose"], str(dest_stay["purpose"]))
                    travel_time_by_purpose_sum[p_name] += w * tt
                    travel_time_by_purpose_wt[p_name] += w

                dep_s = int(t["dep_s"])
                if dep_s < 0:
                    dep_hour_weight["<0"] = dep_hour_weight.get("<0", 0.0) + w
                elif dep_s >= 86400:
                    dep_hour_weight["24+"] = dep_hour_weight.get("24+", 0.0) + w
                else:
                    dep_hour_weight[str(dep_s // 3600)] += w

                age_band_trip_wt[band] += w
                if mode == CAR_MODE:
                    age_band_car_wt[band] += w

                d_cls = _distance_class(float(t["straight_m"]))
                dist_class_trip_wt[d_cls] += w
                if mode == CAR_MODE:
                    dist_class_car_wt[d_cls] += w

    main_mode_share = {
        name: (mode_trip_weight[code] / total_trip_weight if total_trip_weight > 0.0 else 0.0)
        for code, name in mode_order
    }
    departures_by_hour = {
        k: (v / total_trip_weight if total_trip_weight > 0.0 else 0.0)
        for k, v in dep_hour_weight.items()
    }
    mean_travel_by_purpose = {
        k: travel_time_by_purpose_sum[k] / travel_time_by_purpose_wt[k]
        for k in sorted(travel_time_by_purpose_wt)
        if travel_time_by_purpose_wt[k] > 0.0
    }
    mean_stay_by_purpose = {
        k: stay_len_by_purpose_sum[k] / stay_len_by_purpose_wt[k]
        for k in sorted(stay_len_by_purpose_wt)
        if stay_len_by_purpose_wt[k] > 0.0
    }

    return {
        "main_mode_share": main_mode_share,
        "mean_travel_time_s": {
            "overall": (
                travel_time_weighted_sum / total_trip_weight if total_trip_weight > 0.0 else None
            ),
            "by_purpose": mean_travel_by_purpose,
        },
        "mean_stay_length_s": {
            "overall": (
                stay_len_weighted_sum / stay_len_total_wt if stay_len_total_wt > 0.0 else None
            ),
            "by_purpose": mean_stay_by_purpose,
        },
        "departures_by_hour": departures_by_hour,
        "trips_per_person_who_goes_out": (
            total_trip_weight / going_out_weight if going_out_weight > 0.0 else 0.0
        ),
        "share_at_home_all_day": (
            home_all_day_weight / total_person_weight if total_person_weight > 0.0 else 0.0
        ),
        "worker_work_stay_share": (
            worker_with_work_stay_weight / worker_total_weight
            if worker_total_weight > 0.0
            else None
        ),
        "car_share_by_age_band": {
            b: (age_band_car_wt[b] / age_band_trip_wt[b] if age_band_trip_wt[b] > 0.0 else None)
            for b in AGE_BANDS
        },
        "car_share_by_distance_class": {
            d: (
                dist_class_car_wt[d] / dist_class_trip_wt[d]
                if dist_class_trip_wt[d] > 0.0
                else None
            )
            for d in DISTANCE_CLASSES
        },
        "share_of_days_with_car_trip": (
            car_day_weight / total_person_weight if total_person_weight > 0.0 else 0.0
        ),
    }


def main(argv: list[str] | None = None) -> int:
    import argparse

    parser = argparse.ArgumentParser(
        description="Print weighted report metrics for a ppflow_tables_v1 release as JSON."
    )
    parser.add_argument("release_dir", type=Path, help="path to the release directory")
    args = parser.parse_args(argv)
    print(json.dumps(report(args.release_dir), indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
