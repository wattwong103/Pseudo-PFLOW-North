#!/usr/bin/env python3
"""
make_tables_example.py -- write a small hand-made "ppflow_tables_v1" release, for readers and the checker.

USAGE
  python3 src/scripts/make_tables_example.py <dest>
  writes <dest>/v3.3-plain-20270101-example-s50/ and refuses a folder that already exists.

WHAT IT HOLDS
  One city, 13101, and five persons written out by hand (nothing is drawn at random), each showing one
  rule of the layout:
    A  at home all day: one stay, 0 to 86400, and no trip
    B  to the office and back by train, three legs each way (walk, train, walk) through two stations
    C  to the office by car as driver, then a business stay at the same point with no trip between
       the two, then home by car
    D  to school, shopping and home by bicycle; the last trip arrives after midnight (87300)
    E  a child: to school on foot, home by car as passenger (the member with the car is not sampled)
  Ids follow the person-id rule (city x 10^9 + household number x 100 + slot). Every person stands
  for two (weight 2.000000, sampling fraction 0.5). The release's schema.json is a copy of the
  bundled schema.engine.json and its codes.json a copy of the bundled codes.json.

FORMAT
  CSV with a header row, UTF-8, LF line ends, rows sorted by the table's key columns. Longitude and
  latitude with 7 decimals, straight_m with 1, weight with 6. straight_m is the engine's straight-line
  distance between the trip's two stays (tables_distance.straight_m). route_m is empty: a plain release
  has no road route lengths yet. MANIFEST.sha256 lists "<sha256>  <path>" for every other file.

Pure stdlib.
"""
import argparse
import csv
import hashlib
import json
import shutil
import sys
from pathlib import Path

from tables_distance import straight_m
from tables_schema import LAYOUT, TABLES, load_schema

EXAMPLE_NAME = "v3.3-plain-20270101-example-s50"
MANIFEST = "MANIFEST.sha256"
CITY = "13101"

_BUNDLED = Path(__file__).parent / LAYOUT

# Points (longitude, latitude), each written once so that every row naming it holds the same numbers.
HOME_1 = (139.7415420, 35.6824790)
HOME_2 = (139.7450000, 35.6850000)
HOME_3 = (139.7500000, 35.6900000)
HOME_4 = (139.7550000, 35.6950000)
HOME_5 = (139.7380000, 35.6880000)
OFFICE_B = (139.7752860, 35.6874920)
STATION_NEAR_HOME_B = (139.7480000, 35.6860000)
STATION_NEAR_OFFICE_B = (139.7740000, 35.6880000)
OFFICE_C = (139.7650000, 35.6810000)
SCHOOL_D = (139.7620000, 35.7000000)
SHOP_D = (139.7700000, 35.6990000)
SCHOOL_E = (139.7440000, 35.6910000)

A, B, C, D, E = 13101000000101, 13101000000201, 13101000000301, 13101000000401, 13101000000501

# household_id, home, family_type, members, car_members
HOUSEHOLDS = [
    ("13101_1", HOME_1, 16, 1, 0),
    ("13101_2", HOME_2, 16, 1, 0),
    ("13101_3", HOME_3, 16, 1, 1),
    ("13101_4", HOME_4, 16, 1, 0),
    ("13101_5", HOME_5, 3, 2, 1),
]

# person_id, household_id, age, gender, age_class, role, labor, car_access, bicycle, anchor_type, anchor
PERSONS = [
    (A, "13101_1", 70, 2, 70, "head", 23, 0, 0, None, None),
    (B, "13101_2", 35, 1, 35, "head", 21, 0, 1, "work", OFFICE_B),
    (C, "13101_3", 42, 2, 40, "head", 21, 1, 0, "work", OFFICE_C),
    (D, "13101_4", 20, 1, 20, "head", 15, 0, 1, "school", SCHOOL_D),
    (E, "13101_5", 9, 2, 5, "child", 12, 0, 0, "school", SCHOOL_E),
]
WEIGHT = 2.0

# person_id, labor_today, day_type
DAYS = [(A, 23, 1), (B, 21, 2), (C, 21, 2), (D, 15, 4), (E, 12, 2)]

# person_id, seq, purpose, point, place_kind, start_s, end_s
STAYS = [
    (A, 1, 1, HOME_1, "home", 0, 86400),
    (B, 1, 1, HOME_2, "home", 0, 27000),
    (B, 2, 2, OFFICE_B, "work", 29400, 64800),
    (B, 3, 1, HOME_2, "home", 67200, 86400),
    (C, 1, 1, HOME_3, "home", 0, 30600),
    (C, 2, 2, OFFICE_C, "work", 32400, 46800),
    (C, 3, 500, OFFICE_C, "work", 46800, 61200),
    (C, 4, 1, HOME_3, "home", 63000, 86400),
    (D, 1, 1, HOME_4, "home", 0, 32400),
    (D, 2, 3, SCHOOL_D, "school", 33300, 61200),
    (D, 3, 100, SHOP_D, "shop", 62100, 85800),
    (D, 4, 1, HOME_4, "home", 87300, 87300),
    (E, 1, 1, HOME_5, "home", 0, 28800),
    (E, 2, 3, SCHOOL_E, "school", 29700, 54000),
    (E, 3, 1, HOME_5, "home", 54600, 86400),
]

# person_id, seq, from_seq, to_seq, dep_s, arr_s, mode, car_role
TRIPS = [
    (B, 1, 1, 2, 27000, 29400, 4, None),
    (B, 2, 2, 3, 64800, 67200, 4, None),
    (C, 1, 1, 2, 30600, 32400, 3, "driver"),
    (C, 2, 3, 4, 61200, 63000, 3, "driver"),
    (D, 1, 1, 2, 32400, 33300, 2, None),
    (D, 2, 2, 3, 61200, 62100, 2, None),
    (D, 3, 3, 4, 85800, 87300, 2, None),
    (E, 1, 1, 2, 28800, 29700, 1, None),
    (E, 2, 2, 3, 54000, 54600, 3, "passenger"),
]

# person_id, trip_seq, leg_seq, mode, car_role, from, to, dep_s, arr_s
LEGS = [
    (B, 1, 1, 1, None, HOME_2, STATION_NEAR_HOME_B, 27000, 27600),
    (B, 1, 2, 4, None, STATION_NEAR_HOME_B, STATION_NEAR_OFFICE_B, 27600, 28800),
    (B, 1, 3, 1, None, STATION_NEAR_OFFICE_B, OFFICE_B, 28800, 29400),
    (B, 2, 1, 1, None, OFFICE_B, STATION_NEAR_OFFICE_B, 64800, 65400),
    (B, 2, 2, 4, None, STATION_NEAR_OFFICE_B, STATION_NEAR_HOME_B, 65400, 66600),
    (B, 2, 3, 1, None, STATION_NEAR_HOME_B, HOME_2, 66600, 67200),
    (C, 1, 1, 3, "driver", HOME_3, OFFICE_C, 30600, 32400),
    (C, 2, 1, 3, "driver", OFFICE_C, HOME_3, 61200, 63000),
    (D, 1, 1, 2, None, HOME_4, SCHOOL_D, 32400, 33300),
    (D, 2, 1, 2, None, SCHOOL_D, SHOP_D, 61200, 62100),
    (D, 3, 1, 2, None, SHOP_D, HOME_4, 85800, 87300),
    (E, 1, 1, 1, None, HOME_5, SCHOOL_E, 28800, 29700),
    (E, 2, 1, 3, "passenger", SCHOOL_E, HOME_5, 54000, 54600),
]

RUN_FACTS = {
    "layout": LAYOUT,
    "trip_step": "plain",
    "population_seed": 1,
    "run_number": 1,
    "sampling_fraction": 0.5,
    "settings": {"max_time_s": 108000, "driving_age": 18, "motorbike_age": 16, "cycling_age": 6,
                 "max_walk_m": 3000.0, "train_service_start_s": 18000},
    "population": [
        {"gcode": CITY, "labor": 12, "population": 2, "kept": 1, "simulated": True},
        {"gcode": CITY, "labor": 15, "population": 2, "kept": 1, "simulated": True},
        {"gcode": CITY, "labor": 21, "population": 4, "kept": 2, "simulated": True},
        {"gcode": CITY, "labor": 23, "population": 2, "kept": 1, "simulated": True},
    ],
    "limits": {},
    "counts": {CITY: {"failures": {}}},
    "zero_transit_reasons": {},
    "disclosures": [],
}


def _deg(value: float) -> str:
    return f"{value:.7f}"


def _text(value) -> str:
    return "" if value is None else str(value)


def _table_rows() -> dict:
    """The rows of every table of the plain step, as lists of text in schema column order."""
    stay_points = {(pid, seq): point for pid, seq, _, point, *_ in STAYS}
    households = [[hid, CITY, _deg(home[0]), _deg(home[1]), str(family), str(members), str(cars)]
                  for hid, home, family, members, cars in HOUSEHOLDS]
    persons = [[str(pid), hid, CITY, str(age), str(gender), str(age_class), role, str(labor), str(car),
                str(bike), _text(anchor_type), _deg(anchor[0]) if anchor else "",
                _deg(anchor[1]) if anchor else "", f"{WEIGHT:.6f}"]
               for pid, hid, age, gender, age_class, role, labor, car, bike, anchor_type, anchor in PERSONS]
    days = [[str(pid), str(labor_today), str(day_type), "0"] for pid, labor_today, day_type in DAYS]
    stays = [[str(pid), str(seq), str(purpose), _deg(point[0]), _deg(point[1]), kind, "0", str(start), str(end)]
             for pid, seq, purpose, point, kind, start, end in STAYS]
    trips = []
    for pid, seq, from_seq, to_seq, dep, arr, mode, car_role in TRIPS:
        (lon1, lat1), (lon2, lat2) = stay_points[pid, from_seq], stay_points[pid, to_seq]
        n_legs = sum(1 for leg in LEGS if leg[:2] == (pid, seq))
        trips.append([str(pid), str(seq), str(from_seq), str(to_seq), str(dep), str(arr), str(mode),
                      _text(car_role), f"{straight_m(lon1, lat1, lon2, lat2):.1f}", "", "0", str(n_legs)])
    legs = [[str(pid), str(trip_seq), str(leg_seq), str(mode), _text(car_role), _deg(start[0]), _deg(start[1]),
             _deg(end[0]), _deg(end[1]), str(dep), str(arr)]
            for pid, trip_seq, leg_seq, mode, car_role, start, end, dep, arr in LEGS]
    return {"households": households, "persons": persons, "days": days, "stays": stays,
            "trips": trips, "legs": legs}


def _sort_key(columns: list, key: list):
    """Order rows by the table's key columns: whole numbers as numbers, text by code point."""
    index = {c["name"]: (i, c["type"]) for i, c in enumerate(columns)}
    picks = [index[name] for name in key]
    return lambda row: tuple(int(row[i]) if kind == "int" else row[i] for i, kind in picks)


def _write_table(release_dir: Path, table: str, city: str, columns: list, rows: list) -> None:
    """Write <table>/<pref>/<table>_<city>.csv: header row, UTF-8, LF line ends."""
    path = release_dir / table / city[:2] / f"{table}_{city}.csv"
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f, lineterminator="\n")
        writer.writerow([c["name"] for c in columns])
        writer.writerows(rows)


def write_run_facts(release_dir: Path, facts: dict) -> None:
    """Write run_facts.json: indented JSON, LF line ends."""
    with open(release_dir / "run_facts.json", "w", newline="", encoding="utf-8") as f:
        f.write(json.dumps(facts, indent=2) + "\n")


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def write_manifest(release_dir: Path) -> None:
    """Write MANIFEST.sha256: "<sha256>  <posix-relative-path>" for every other file, sorted by path."""
    release_dir = Path(release_dir)
    entries = sorted((p.relative_to(release_dir).as_posix(), p) for p in release_dir.rglob("*")
                     if p.is_file() and p.relative_to(release_dir).as_posix() != MANIFEST)
    with open(release_dir / MANIFEST, "w", newline="", encoding="utf-8") as f:
        f.write("".join(f"{_sha256(p)}  {rel}\n" for rel, p in entries))


def write_example(dest: Path) -> Path:
    """Write the plain-step example release into <dest>/<EXAMPLE_NAME>/ and return that folder."""
    release_dir = Path(dest) / EXAMPLE_NAME
    if release_dir.exists():
        raise FileExistsError(f"{release_dir} already exists; the example is never overwritten")
    release_dir.mkdir(parents=True)
    schema, tables = load_schema("engine")["tables"], _table_rows()
    for table in TABLES:
        if table not in tables:
            continue  # offers: routed step only
        columns, rows = schema[table]["columns"], tables[table]
        _write_table(release_dir, table, CITY, columns, sorted(rows, key=_sort_key(columns, schema[table]["key"])))
    write_run_facts(release_dir, RUN_FACTS)
    shutil.copyfile(_BUNDLED / "schema.engine.json", release_dir / "schema.json")
    shutil.copyfile(_BUNDLED / "codes.json", release_dir / "codes.json")
    write_manifest(release_dir)
    return release_dir


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Write the hand-made ppflow_tables_v1 example release(s).")
    parser.add_argument("dest", type=Path, help="folder to write the example release into")
    args = parser.parse_args(argv)
    try:
        path = write_example(args.dest)
    except FileExistsError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    print(path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
