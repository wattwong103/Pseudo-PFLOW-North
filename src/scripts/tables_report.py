#!/usr/bin/env python3
"""
tables_report.py -- compute weighted summary metrics and attach public reference numbers
for a ppflow_tables_v1 release (spec 4.4, S2 Task 14 & S3 Task 12).

Every metric is weighted by persons.weight. Only entries marked public whose source_id names a
source marked public are copied from references.json (a public entry whose source cannot be checked,
or a duplicate id, stops the load); entries of another cut name their cut explicitly,
and numbers without a matching public reference carry "reference": null. Pure stdlib.
"""
# The scripts here keep a shebang without the executable bit (EXE001), as check_tables_release.py does.
# ruff: noqa: EXE001
from __future__ import annotations

import csv
import json
import sys
from collections import defaultdict
from pathlib import Path

_SCRIPTS_DIR = str(Path(__file__).resolve().parent)
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

from tables_schema import load_codes, load_schema, parse_cell


def _main_mode_order(codes: dict | None = None) -> tuple[tuple[int, str], ...]:
    mode_table = (codes if codes is not None else load_codes())["mode"]
    return tuple(
        (int(code), name)
        for code, name in sorted(mode_table.items(), key=lambda kv: int(kv[0]))
    )


MAIN_MODE_ORDER = _main_mode_order()
CAR_MODE = 3
CAR_ROLES = tuple(load_codes()["car_role"])  # driver, passenger, motorbike: the names a mode 3 trip carries
WORKER_LABOR = 21
AGE_BANDS = ("0-17", "18-39", "40-64", "65+")
DISTANCE_CLASSES = ("<1km", "1-3km", "3-10km", "10km+")
TOKYO_23_WARDS = frozenset(f"131{i:02d}" for i in range(1, 24))

_PT2018_MODE_ENTRY_IDS = {
    "walk": "pt2018.residents.mode.walk.pct",
    "bicycle": "pt2018.residents.mode.bicycle.pct",
    "car": "pt2018.residents.mode.car.pct",
    "train": "pt2018.residents.mode.rail.pct",
    "bus": "pt2018.residents.mode.bus.pct",
}


def load_public_references(references_path: Path) -> dict[str, dict]:
    """Load and return ONLY public entries (keyed by entry id) from a references.json file.

    Fails closed; a malformed file is a ValueError (TRY004 is silenced on purpose: callers report
    a bad references file as a bad input value). An entry is kept iff entry['public'] is strictly True AND its source_id is a
    non-empty string naming an object in the top-level 'sources' whose 'public' is strictly True.
    A public entry whose source cannot be checked (no 'sources' block, a missing, non-string or
    unknown source_id, or a source that is not an object) stops the load, naming the entry, as
    does an entry id that appears more than once anywhere in the file.
    """
    path = Path(references_path)
    if not path.is_file():
        raise FileNotFoundError(f"References file not found: {path}")
    doc = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(doc, dict) or not isinstance(doc.get("entries"), list):
        raise ValueError(f"Invalid references JSON structure in {path}: expected top-level 'entries' list")  # noqa: TRY004

    sources = doc.get("sources")

    seen_ids: set[str] = set()
    public_by_id: dict[str, dict] = {}
    for idx, entry in enumerate(doc["entries"]):
        if not isinstance(entry, dict):
            raise ValueError(f"Invalid entry at index {idx} in {path}")  # noqa: TRY004
        entry_id = entry.get("id")
        if not isinstance(entry_id, str) or not entry_id:
            raise ValueError(f"Entry at index {idx} in {path} is missing a non-empty string 'id'")
        if entry_id in seen_ids:
            raise ValueError(f"Entry id {entry_id!r} appears more than once in {path} (duplicate id)")
        seen_ids.add(entry_id)
        if entry.get("public") is not True:
            continue
        source_id = entry.get("source_id")
        if not isinstance(sources, dict):
            raise ValueError(  # noqa: TRY004
                f"Entry {entry_id!r} in {path} is marked public, but the file has no 'sources' object "
                "to check its source against"
            )
        if not isinstance(source_id, str) or not source_id or source_id not in sources:
            raise ValueError(
                f"Entry {entry_id!r} in {path} is marked public, but its source_id {source_id!r} "
                "is not a source listed in 'sources'"
            )
        src_meta = sources[source_id]
        if not isinstance(src_meta, dict):
            raise ValueError(f"Source {source_id!r} in {path} is not an object (entry {entry_id!r})")  # noqa: TRY004
        if src_meta.get("public") is not True:
            continue
        public_by_id[entry_id] = entry
    return public_by_id


# Labour groups the engine does not simulate keep no persons in a release (disclosure S4).
_UNSIMULATED_LABOUR = ((22, "jobless"), (4, "undefined"))


def _population_notes(min_age: int | None, labors: set[int]) -> list[str]:
    """Notes naming where the release's persons differ from the references' residents aged 5 and over."""
    if min_age is None:
        return ["population not compared: this release has no persons"]
    notes: list[str] = []
    if min_age < 5:
        notes.append(
            f"population cut differs: the reference counts residents aged 5 and over; this release's "
            f"persons include ages {min_age} to 4 (youngest person aged {min_age})"
        )
    missing = [f"{name} (labour {code})" for code, name in _UNSIMULATED_LABOUR if code not in labors]
    if missing:
        notes.append(
            "population cut differs: the reference counts all residents; this release has no "
            + " or ".join(missing)
            + " persons, groups the engine does not simulate"
        )
    return notes


def _format_city_scope(cities: list[str]) -> str:
    if not cities:
        return "no municipalities"
    if set(cities) == TOKYO_23_WARDS:
        return "Tokyo 23 wards (13101..13123)"
    if len(cities) <= 5:
        return ", ".join(cities)
    return f"{len(cities)} municipalities ({cities[0]}..{cities[-1]})"


def _make_reference_record(
    entry: dict | None,
    *,
    is_pct_share: bool,
    cut: str,
    cut_notes: list[str],
    population_notes: list[str] | None = None,
) -> dict | None:
    if entry is None:
        return None
    unit = entry.get("unit", "")
    unit_is_pct = isinstance(unit, str) and unit.strip().startswith("%")
    if unit_is_pct != is_pct_share:
        expected = "a percentage ('%...')" if is_pct_share else "not a percentage"
        raise ValueError(
            f"Reference {entry['id']!r} has unit {unit!r}; this report slot needs a unit that is {expected}"
        )
    raw_val = entry.get("value")
    val_in_report_unit = (
        float(raw_val) / 100.0
        if is_pct_share and isinstance(raw_val, (int, float)) and not isinstance(raw_val, bool)
        else raw_val
    )
    notes = list(cut_notes)
    notes.extend(
        population_notes
        if population_notes is not None
        else ["population not compared: the release's ages and labour groups were not given"]
    )
    notes.append(
        f"year and day type not compared: the reference is from {entry.get('year')}; "
        "the release records neither"
    )
    # The population and year notes say what was not compared; only a cut note decides whether the cut matches.
    cut_matches = len(cut_notes) == 0
    return {
        "id": entry["id"],
        "value": raw_val,
        "value_in_report_unit": val_in_report_unit,
        "unit": unit,
        "year": entry.get("year"),
        "source": entry.get("source", ""),
        "source_id": entry.get("source_id"),
        "definition": entry.get("definition", ""),
        "geography": entry.get("geography", ""),
        "terms_of_use": entry.get("terms_of_use", ""),
        "cut_matches": cut_matches,
        "cut": cut,
        "cut_note": "; ".join(notes) if notes else None,
    }


def _attach_references(
    summary: dict,
    cities: list[str],
    public_refs: dict[str, dict],
    population_notes: list[str] | None = None,
) -> dict:
    is_exact_wards23 = set(cities) == TOKYO_23_WARDS
    city_scope = _format_city_scope(cities)
    geo_notes_wards23 = (
        []
        if is_exact_wards23
        else [
            (
                f"geography cut differs: reference covers all 23 Tokyo wards (13101..13123), "
                f"whereas this release covers {city_scope}"
            )
        ]
    )

    # 1. Main mode shares
    mode_refs: dict[str, dict] = {}
    for mode_name, val in summary["main_mode_share"].items():
        entry_id = _PT2018_MODE_ENTRY_IDS.get(mode_name)
        entry = public_refs.get(entry_id) if entry_id else None
        notes = list(geo_notes_wards23)
        cut = "2018 Tokyo PT 23-ward residents aged 5+, one main mode per trip"
        if mode_name == "car":
            notes.append(
                "mode-group cut differs: PT car excludes motorbikes (published separately), "
                "whereas ppflow_tables_v1 mode 3 combines driver, passenger, and motorbike"
            )
        elif mode_name == "bus":
            notes.append(
                "mode-group cut differs: PT public bus group includes route buses, trams, and highway buses"
            )
        mode_refs[mode_name] = {
            "value": val,
            "reference": _make_reference_record(
                entry,
                is_pct_share=True,
                cut=cut,
                cut_notes=notes,
                population_notes=population_notes,
            ),
        }

    # 2. Mean travel time & mean stay length (no public reference on file; restricted 31 Aug entries excluded)
    travel_refs = {
        "overall": {
            "value": summary["mean_travel_time_s"]["overall"],
            "reference": None,
        },
        "by_purpose": {
            p: {"value": v, "reference": None}
            for p, v in summary["mean_travel_time_s"]["by_purpose"].items()
        },
    }
    stay_refs = {
        "overall": {
            "value": summary["mean_stay_length_s"]["overall"],
            "reference": None,
        },
        "by_purpose": {
            p: {"value": v, "reference": None}
            for p, v in summary["mean_stay_length_s"]["by_purpose"].items()
        },
    }

    # 3. Departures by hour (residents' own hourly departures not published; start_in_wards hours 03..23 carry explicit cut)
    hour_refs: dict[str, dict] = {}
    for h_key, val in summary["departures_by_hour"].items():
        ref_rec = None
        if h_key.isdigit():
            h_int = int(h_key)
            res_entry = public_refs.get(f"pt2018.residents.hour.{h_int:02d}.pct")
            if res_entry is not None:
                ref_rec = _make_reference_record(
                    res_entry,
                    is_pct_share=True,
                    cut="2018 Tokyo PT 23-ward residents aged 5+, trip start hour",
                    cut_notes=list(geo_notes_wards23),
                    population_notes=population_notes,
                )
            elif 3 <= h_int <= 23:
                siw_entry = public_refs.get(f"pt2018.start_in_wards.hour.{h_int:02d}.pct")
                if siw_entry is not None:
                    notes = [
                        (
                            "population cut differs: reference counts trips starting in Tokyo's 23 wards "
                            "(start_in_wards, 03:00-26:59 survey day) by any survey respondent, not residents' own departures"
                        )
                    ]
                    notes.extend(geo_notes_wards23)
                    ref_rec = _make_reference_record(
                        siw_entry,
                        is_pct_share=True,
                        cut="2018 Tokyo PT trips starting in Tokyo 23 wards (start_in_wards, 03:00-26:59 survey day)",
                        cut_notes=notes,
                        population_notes=population_notes,
                    )
        hour_refs[h_key] = {"value": val, "reference": ref_rec}

    # 4. Trips per person who goes out & share at home all day
    tpo_entry = public_refs.get("pt2018.residents.trips_per_person_who_went_out")
    tpo_slot = {
        "value": summary["trips_per_person_who_goes_out"],
        "reference": _make_reference_record(
            tpo_entry,
            is_pct_share=False,
            cut="2018 Tokyo PT 23-ward residents aged 5+ who made at least one trip",
            cut_notes=list(geo_notes_wards23),
            population_notes=population_notes,
        ),
    }

    home_entry = public_refs.get("pt2018.residents.home_all_day_pct")
    home_slot = {
        "value": summary["share_at_home_all_day"],
        "reference": _make_reference_record(
            home_entry,
            is_pct_share=True,
            cut="2018 Tokyo PT 23-ward residents aged 5+ at home all day",
            cut_notes=list(geo_notes_wards23),
            population_notes=population_notes,
        ),
    }

    # 5. Worker work-stay share & share of days with car trip (no matching public reference on file)
    worker_slot = {"value": summary["worker_work_stay_share"], "reference": None}
    car_day_slot = {"value": summary["share_of_days_with_car_trip"], "reference": None}

    # 6. Car share by age band (no matching public 4-band resident table)
    age_refs = {
        band: {"value": summary["car_share_by_age_band"][band], "reference": None}
        for band in AGE_BANDS
    }

    # 7. Car share by distance class (<1km has 2021 9-central-cities table on a different cut; wider bands null)
    dist_refs: dict[str, dict] = {}
    for d_cls in DISTANCE_CLASSES:
        ref_rec = None
        if d_cls == "<1km":
            npt_entry = public_refs.get("npt2021.central_cities.weekday.distance.0-1km.mode.car.pct")
            if npt_entry is not None:
                ref_rec = _make_reference_record(
                    npt_entry,
                    is_pct_share=True,
                    cut="2021 MLIT National Urban Traffic Survey, 9 central cities of 3 metro areas (central_cities, provisional), weekday 0-1 km four-wheel car share",
                    cut_notes=[
                        (
                            f"area, year, and mode-group cuts differ: 2021 nationwide survey across 9 central cities "
                            f"(not 2018 {city_scope} residents), and four-wheel car only (ppflow_tables_v1 mode 3 includes motorbike)"
                        )
                    ],
                    population_notes=population_notes,
                )
        dist_refs[d_cls] = {
            "value": summary["car_share_by_distance_class"][d_cls],
            "reference": ref_rec,
        }

    return {
        "main_mode_share": mode_refs,
        "mean_travel_time_s": travel_refs,
        "mean_stay_length_s": stay_refs,
        "departures_by_hour": hour_refs,
        "trips_per_person_who_goes_out": tpo_slot,
        "share_at_home_all_day": home_slot,
        "worker_work_stay_share": worker_slot,
        "car_share_by_age_band": age_refs,
        "car_share_by_distance_class": dist_refs,
        "share_of_days_with_car_trip": car_day_slot,
    }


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


def report(release: Path, references: Path | None = None) -> dict:
    """Return weighted summary metrics for one ppflow_tables_v1 engine release,
    attaching public reference numbers when references is provided."""
    release = Path(release)
    public_refs = load_public_references(references) if references is not None else {}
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

    car_role_trip_wt: dict[str, float] = dict.fromkeys(CAR_ROLES, 0.0)

    dist_class_trip_wt: dict[str, float] = {d: 0.0 for d in DISTANCE_CLASSES}
    dist_class_car_wt: dict[str, float] = {d: 0.0 for d in DISTANCE_CLASSES}

    min_age: int | None = None
    labors_present: set[int] = set()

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
            min_age = age if min_age is None else min(min_age, age)
            labors_present.add(int(p["labor"]))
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
                    role = t["car_role"]
                    if role in car_role_trip_wt:
                        car_role_trip_wt[role] += w
                    elif role is not None:
                        raise ValueError(
                            f"{trips_files[city]}: a car trip of person {pid} has car_role {role!r}; "
                            f"expected one of {', '.join(CAR_ROLES)}"
                        )
                    # An empty car_role is left out of car_role_share, not refused: the report runs before the
                    # checker, which reports that trip as a finding (check 5).

                d_cls = _distance_class(float(t["straight_m"]))
                dist_class_trip_wt[d_cls] += w
                if mode == CAR_MODE:
                    dist_class_car_wt[d_cls] += w

    main_mode_share = {
        name: (mode_trip_weight[code] / total_trip_weight if total_trip_weight > 0.0 else 0.0)
        for code, name in mode_order
    }
    car_role_share = {
        role: (car_role_trip_wt[role] / total_trip_weight if total_trip_weight > 0.0 else 0.0)
        for role in CAR_ROLES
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

    summary = {
        "main_mode_share": main_mode_share,
        "car_role_share": car_role_share,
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
    summary["references"] = _attach_references(
        summary,
        sorted(persons_files.keys()),
        public_refs,
        population_notes=_population_notes(min_age, labors_present),
    )
    return summary


def main(argv: list[str] | None = None) -> int:
    import argparse

    parser = argparse.ArgumentParser(
        description="Print weighted report metrics for a ppflow_tables_v1 release as JSON."
    )
    parser.add_argument("release_dir", type=Path, help="path to the release directory")
    parser.add_argument(
        "--references",
        type=Path,
        default=None,
        help="optional path to references.json (public entries only are copied)",
    )
    args = parser.parse_args(argv)
    print(json.dumps(report(args.release_dir, references=args.references), indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
