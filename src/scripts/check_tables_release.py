#!/usr/bin/env python3
"""
check_tables_release.py -- check a "ppflow_tables_v1" release against the bundled schema and code tables.

USE
  from check_tables_release import check_release
  findings = check_release(Path("<release_dir>"), "engine")    # [] means the release passes

  Every finding names its check by the numbers of spec 4.4 ("1" to "8"), the table and city it is about
  ("" where it is about the whole release), the row's key or the file's path or line, and what is wrong.
  The release's own schema.json and codes.json are never trusted: every rule reads the bundled copies
  (tables_schema.load_schema, load_codes), and the release's copies must equal them.

CHECKS WRITTEN SO FAR
  1  Shape. run_facts.json names the layout; schema.json and codes.json equal the bundled ones; each
     table folder holds only <table>/<pref>/<table>_<city>.csv; households, persons, days, stays, trips
     and legs exist for every city (trips and legs may hold a header alone); offers exists, for every
     city, exactly when trip_step is "routed"; a file that cannot be read is a finding; each file is UTF-8 with LF line ends and no byte-order mark, has the schema's header, and
     every cell parses by its column's type; codes are in codes.json; person_id is in 1 .. 2^53 - 1;
     gcode is the file's city; age_class is the class of the age; rows are sorted by key, keys unique;
     MANIFEST.sha256 lists every other file with its true hash.
  2  Ids join inside a city: persons and households, households' member counts, one days row per person,
     stays, trips and days rows of listed persons, legs and offers rows of listed trips.
  3  Every person has stays numbered 1..n; the first is home (purpose 1) at the household's home point.
  4  The day rules of spec 4.2, for every listed person with a stay. Stays: two in a row differ in point or
     purpose; place_fallback is 0/1, and 1 only on shop, restaurant, hospital, building; purpose home is
     place_kind home, which is at the household's home point; work and school are at the person's anchor of
     that type. Trips: seq 1..m in day order (from_seq rises with seq); each joins stays k and k + 1; a pair at
     two points has exactly one trip, a pair at one point none and touches in time; fallback is 0/1. Times: they chain from 0 through stays and trips to 86400
     (or the last stay's later start); a trip takes at least a second and departs before 86400; only the
     last trip's arr_s, its legs and the last stay pass 86400; nothing is below 0 or above
     settings.max_time_s. Legs: n_legs of them, numbered 1..n, chained in time and space from the from_seq
     stay's point to the to_seq stay's point; walk, bicycle, car have one leg of that mode, train, bus,
     community bus at least one. Offers: options 1..k, chosen 0/1 with exactly one chosen, matching the
     trip's mode and car_role; none on a fallback trip. Distances: straight_m within 1 m of the engine's
     straight line between the two stays; route_m empty on a rail or bus trip and on a fallback trip.
     Profile converted runs only the part of spec 7.3: at most one trip leaves a stay; from_seq and to_seq
     name stays k and k + 1; n_legs 1 and one legs row per trip; straight_m within 1 m; fallback 0/1. It
     reads no settings.max_time_s.

  A city whose files are missing or cannot be read gets one check-1 finding saying that the later checks
  were skipped for it. Cities are read one at a time. A bad release never raises: a file or folder the
  checker cannot read (OSError) or JSON nested too deep to parse (RecursionError) is a check-1 finding.

Pure stdlib.
"""
from __future__ import annotations  # "Path | None" on the Python 3.9 some machines still run

import hashlib
import json
import os
import re
from collections import Counter, defaultdict, namedtuple
from dataclasses import dataclass
from pathlib import Path

import tables_distance
from tables_schema import LAYOUT, TABLES, load_codes, load_schema, parse_cell

MANIFEST = "MANIFEST.sha256"
RUN_FACTS = "run_facts.json"
BUNDLED_COPIES = ("schema.json", "codes.json")
REQUIRED_TABLES = ("households", "persons", "days", "stays", "trips", "legs")  # spec 4.1; trips, legs may be header-only
TRIP_STEPS_WITHOUT_OFFERS = ("plain", "converted")
TRIP_STEP_WITH_OFFERS = "routed"
PERSON_ID_LIMIT = 2 ** 53  # person_id must stay below it: tools that read numbers as decimals lose whole numbers above
HOME_PURPOSE = 1
OLDEST_AGE_CLASS = 85
DAY_S = 86400  # 24:00; only the values of the day's last trip named in spec 4.2 may pass it
ONE_LEG_MODES = (1, 2, 3)  # walk, bicycle, car: exactly one leg, of the trip's own mode
TRANSIT_MODES = (4, 5, 7)  # train, bus, community bus: at least one leg of the trip's own mode; no road route
FALLBACK_PLACE_KINDS = ("shop", "restaurant", "hospital", "building")  # place_fallback 1 only on these
ANCHOR_PLACE_KINDS = ("work", "school")  # at the person's anchor, whose anchor_type is the same word
STRAIGHT_M_TOLERANCE_M = 1.0
ENGINE = "engine"  # the profile whose release the engine wrote; "converted" runs only the spec 7.3 part of check 4
FLAGS = (0, 1)  # the values of place_fallback, fallback and chosen (spec 4.2)

# Which code table of codes.json each coded column takes its values from.
CODED_COLUMNS = {
    "mode": "mode",
    "purpose": "purpose",
    "labor": "labor",
    "labor_today": "labor",
    "gender": "gender",
    "day_type": "day_type",
    "place_kind": "place_kind",
    "role": "role",
    "car_role": "car_role",
    "anchor_type": "anchor_type",
}

_BOM = b"\xef\xbb\xbf"
_PREF = re.compile(r"[0-9]{2}")
_MANIFEST_LINE = re.compile(r"([0-9a-f]{64})  (.+)")


@dataclass(frozen=True)
class Finding:
    check: str
    table: str
    city: str
    key: str
    message: str


def check_release(release_dir: Path, profile: str, same_people_as: Path | None = None) -> list[Finding]:
    """Check one release; return its findings, an empty list when it passes.

    Never raises for a bad release; raises FileNotFoundError only when release_dir is not a folder.
    """
    release_dir = Path(release_dir)
    if not release_dir.is_dir():
        raise FileNotFoundError(f"{release_dir} is not a folder")
    if same_people_as is not None:
        raise NotImplementedError("check 8 (same_people_as) is not written yet")
    schema, codes = load_schema(profile), load_codes()
    findings = []
    try:
        facts = _check_run_facts(release_dir, findings)
        _check_bundled_copies(release_dir, {"schema.json": schema, "codes.json": codes}, findings)
        files = _check_table_folders(release_dir, findings)
        required = _required_tables(facts)
        _check_tables_present(files, facts, required, findings)
        _check_manifest(release_dir, findings)
        # The converted profile applies no time rule of check 4 (spec 7.3), so it needs no max_time_s.
        max_time_s = _int_setting(facts, "max_time_s", "4", findings) if profile == ENGINE else None
        for city in sorted(set().union(*files.values())):
            data = _read_city(city, files, required, schema["tables"], codes, findings)
            if data is None:
                continue
            _check_ids_join(city, data, findings)
            _check_first_stay(city, data, findings)
            _check_days(city, data, profile, max_time_s, findings)
    except OSError as exc:
        # The targeted handlers below cover the reads of files and folders; this catches what is left
        # (a stat refused on an unreadable release folder, say), so a bad release still never raises.
        findings.append(Finding("1", "", "", "", f"the release cannot be read: {exc}; later checks skipped"))
    return findings


def _required_tables(facts) -> tuple:
    """The tables every city must have a file of: offers too when trip_step is routed."""
    if isinstance(facts, dict) and facts.get("trip_step") == TRIP_STEP_WITH_OFFERS:
        return REQUIRED_TABLES + ("offers",)
    return REQUIRED_TABLES


def _int_setting(facts, name: str, check: str, findings: list):
    """settings[name] of run_facts.json, a whole number; None when it cannot be had. A missing or malformed
    setting is a finding of the check whose rule reads it; when run_facts.json itself is unreadable, check 1
    has already said so and no further finding is added."""
    if not isinstance(facts, dict):
        return None
    settings = facts.get("settings")
    if not isinstance(settings, dict) or name not in settings:
        findings.append(Finding(check, "", "", RUN_FACTS, f"settings.{name} is missing from run_facts.json; "
                                                          f"the rule that reads it cannot be applied"))
        return None
    value = settings[name]
    if isinstance(value, bool) or not isinstance(value, int):
        findings.append(Finding(check, "", "", RUN_FACTS, f"settings.{name} is {value!r}; expected a whole number"))
        return None
    return value


# ---- check 1: the release as a whole ------------------------------------------------------------------

def _check_run_facts(release_dir: Path, findings: list):
    """run_facts.json exists, is a JSON object and names the layout; return it, or None if unreadable."""
    def bad(message):
        findings.append(Finding("1", "", "", RUN_FACTS, message))

    path = release_dir / RUN_FACTS
    if not path.is_file():
        bad("run_facts.json is missing")
        return None
    try:
        facts = json.loads(path.read_bytes().decode("utf-8"))
    except OSError as exc:
        bad(f"run_facts.json cannot be read: {exc}")
        return None
    except (UnicodeDecodeError, ValueError, RecursionError) as exc:
        bad(f"run_facts.json is not JSON: {exc}")
        return None
    if not isinstance(facts, dict):
        bad("run_facts.json is not a JSON object")
        return None
    if facts.get("layout") != LAYOUT:
        bad(f"layout is {facts.get('layout')!r}; expected {LAYOUT!r}")
    return facts


def _check_bundled_copies(release_dir: Path, bundled: dict, findings: list) -> None:
    """The release's schema.json and codes.json equal the bundled ones, compared as parsed JSON."""
    for name, reference in bundled.items():
        path = release_dir / name
        if not path.is_file():
            findings.append(Finding("1", "", "", name, f"{name} is missing"))
            continue
        try:
            copy = json.loads(path.read_bytes().decode("utf-8"))
        except OSError as exc:
            findings.append(Finding("1", "", "", name, f"{name} cannot be read: {exc}"))
            continue
        except (UnicodeDecodeError, ValueError, RecursionError) as exc:
            findings.append(Finding("1", "", "", name, f"{name} is not JSON: {exc}"))
            continue
        if copy != reference:
            findings.append(Finding("1", "", "", name, f"{name} differs from the checker's bundled copy"))


def _check_table_folders(release_dir: Path, findings: list) -> dict:
    """Each table folder holds only <pref>/<table>_<city>.csv with <pref> the city's first two digits.

    Returns {table: {city: path}} for the table folders that exist.
    """
    files = {}
    for table in TABLES:
        folder = release_dir / table
        if not folder.exists():
            continue
        if not folder.is_dir():
            findings.append(Finding("1", table, "", table, f"{table} is not a folder"))
            continue
        name = re.compile(rf"{table}_([0-9]{{5}})\.csv")
        found = {}
        try:
            pref_dirs = sorted(folder.iterdir())
        except OSError as exc:
            findings.append(Finding("1", table, "", table, f"the {table} folder cannot be read: {exc}"))
            continue
        for pref_dir in pref_dirs:
            rel = pref_dir.relative_to(release_dir).as_posix()
            if not (pref_dir.is_dir() and _PREF.fullmatch(pref_dir.name)):
                findings.append(Finding("1", table, "", rel, "not a two-digit prefecture folder"))
                continue
            try:
                paths = sorted(pref_dir.iterdir())
            except OSError as exc:
                findings.append(Finding("1", table, "", rel, f"folder cannot be read: {exc}"))
                continue
            for path in paths:
                match = name.fullmatch(path.name)
                if not (path.is_file() and match and match.group(1)[:2] == pref_dir.name):
                    findings.append(Finding("1", table, "", path.relative_to(release_dir).as_posix(),
                                            f"not a {table}_<city>.csv file of prefecture {pref_dir.name}"))
                    continue
                found[match.group(1)] = path
        files[table] = found
    return files


def _check_tables_present(files: dict, facts, required: tuple, findings: list) -> None:
    """Every required table (see _required_tables) has a file for every city; offers is absent unless
    trip_step is routed."""
    cities = set().union(*files.values())
    if not cities:
        findings.append(Finding("1", "", "", "", "the release holds no table file"))
    for table in required:
        why = f", but trip_step is {TRIP_STEP_WITH_OFFERS!r}" if table == "offers" else ""
        if table not in files:
            findings.append(Finding("1", table, "", table, f"the {table} folder is missing{why}"))
            continue
        for city in sorted(cities - files[table].keys()):
            findings.append(Finding("1", table, city, "", f"{table}_{city}.csv is missing{why}"))
    if facts is None:
        return  # run_facts.json is unreadable, already a finding: the offers rule cannot be applied
    trip_step = facts.get("trip_step")
    if trip_step in TRIP_STEPS_WITHOUT_OFFERS:
        if "offers" in files:
            findings.append(Finding("1", "offers", "", "offers",
                                    f"an offers folder is present, but trip_step is {trip_step!r}; "
                                    f"offers come with the {TRIP_STEP_WITH_OFFERS!r} step only"))
    elif trip_step != TRIP_STEP_WITH_OFFERS:
        findings.append(Finding("1", "", "", RUN_FACTS,
                                f"trip_step is {trip_step!r}; expected one of "
                                f"{TRIP_STEPS_WITHOUT_OFFERS + (TRIP_STEP_WITH_OFFERS,)}"))


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _check_manifest(release_dir: Path, findings: list) -> None:
    """MANIFEST.sha256 lists every file of the release but itself, each with its true sha256."""
    def bad(key, message):
        findings.append(Finding("1", "", "", key, message))

    path = release_dir / MANIFEST
    if not path.is_file():
        bad(MANIFEST, "MANIFEST.sha256 is missing")
        return
    try:
        text = path.read_bytes().decode("utf-8")
    except OSError as exc:
        bad(MANIFEST, f"MANIFEST.sha256 cannot be read: {exc}")
        return
    except UnicodeDecodeError as exc:
        bad(MANIFEST, f"MANIFEST.sha256 is not UTF-8: {exc}")
        return
    lines = text.split("\n")
    if lines[-1] == "":
        lines.pop()
    listed = {}
    for number, line in enumerate(lines, 1):
        match = _MANIFEST_LINE.fullmatch(line)
        if not match:
            bad(f"{MANIFEST} line {number}", "not a '<sha256>  <path>' line")
            continue
        digest, rel = match.groups()
        if rel in listed:
            bad(rel, "listed twice in MANIFEST.sha256")
            continue
        listed[rel] = digest
    actual = {}
    def unreadable(exc):  # os.walk would otherwise pass over a folder it cannot list without a word
        bad(Path(exc.filename or release_dir).relative_to(release_dir).as_posix(), f"folder cannot be read: {exc}")

    for folder, _, names in os.walk(release_dir, onerror=unreadable):
        for name in names:
            p = Path(folder) / name
            if p.is_file():
                actual[p.relative_to(release_dir).as_posix()] = p
    actual.pop(MANIFEST, None)
    for rel in sorted(listed.keys() - actual.keys()):
        bad(rel, "MANIFEST.sha256 lists itself" if rel == MANIFEST
            else "listed in MANIFEST.sha256 but not a file of the release")
    for rel in sorted(actual.keys() - listed.keys()):
        bad(rel, "not listed in MANIFEST.sha256")
    for rel in sorted(actual.keys() & listed.keys()):
        try:
            digest = _sha256(actual[rel])
        except OSError as exc:
            bad(rel, f"cannot be read to check its sha256: {exc}")
            continue
        if digest != listed[rel]:
            bad(rel, "sha256 differs from the one MANIFEST.sha256 lists")


# ---- check 1: the files of one city -------------------------------------------------------------------

def _read_city(city: str, files: dict, required: tuple, tables: dict, codes: dict, findings: list):
    """Read and check (check 1) every table file of one city; return {table: rows}, or None when a
    required file is missing or a file cannot be read, in which case the later checks skip the city."""
    data, readable = {}, True
    for table in TABLES:
        path = files.get(table, {}).get(city)
        if path is None:
            readable = readable and table not in required
            data[table] = []
            continue
        rows = _read_table(path, table, city, tables[table], codes, findings)
        if rows is None:
            readable = False
        data[table] = rows or []
    if not readable:
        findings.append(Finding("1", "", city, "", "checks 2 and later skipped for this city: "
                                                   "a table file is missing or cannot be read"))
        return None
    return data


def _read_table(path: Path, table: str, city: str, spec: dict, codes: dict, findings: list):
    """Read one table file into rows (namedtuples of parsed cells); None if it cannot be read."""
    def bad(key, message):
        findings.append(Finding("1", table, city, key, message))

    try:
        raw = path.read_bytes()
    except OSError as exc:
        bad("", f"file cannot be read: {exc}")
        return None
    readable = True
    if raw.startswith(_BOM):
        bad("", "byte-order mark at the start of the file; write UTF-8 without one")
        readable = False
    if b"\r" in raw:
        bad("", "line end: carriage return found; every line must end with LF alone")
        readable = False
    if not readable:
        return None
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        bad("", f"not UTF-8: {exc}")
        return None
    if text == "":
        bad("", "empty file; a header row is required")
        return None
    if not text.endswith("\n"):
        bad("", "line end: the last line does not end with LF")
        return None
    lines = text[:-1].split("\n")
    columns = spec["columns"]
    names = [c["name"] for c in columns]
    if lines[0].split(",") != names:
        bad("line 1", f"header is {lines[0]!r}; expected {','.join(names)!r}")
        return None
    row_type = namedtuple(f"{table}_row", names)
    row_type.key_columns = tuple(spec["key"])
    rows = []
    for number, line in enumerate(lines[1:], 2):
        cells = line.split(",")
        if len(cells) != len(columns):
            bad(f"line {number}", f"{len(cells)} cells; expected {len(columns)}")
            readable = False
            continue
        try:
            rows.append(row_type(*(parse_cell(cell, column) for cell, column in zip(cells, columns))))
        except ValueError as exc:
            bad(f"line {number}", str(exc))
            readable = False
    if not readable:
        return None
    _check_rows(table, city, rows, codes, bad)
    return rows


def _key(row) -> tuple:
    return tuple(getattr(row, name) for name in type(row).key_columns)


def _key_text(row) -> str:
    return "/".join(str(value) for value in _key(row))


def _age_class(age: int) -> int:
    return min(age - age % 5, OLDEST_AGE_CLASS)


def _check_rows(table: str, city: str, rows: list, codes: dict, bad) -> None:
    """The row rules of check 1 on one parsed file: codes, person_id range, gcode, age_class, key order."""
    if not rows:
        return
    fields = type(rows[0])._fields
    coded = [(name, CODED_COLUMNS[name]) for name in fields if name in CODED_COLUMNS]
    for row in rows:
        for name, code_table in coded:
            value = getattr(row, name)
            if value is not None and str(value) not in codes[code_table]:
                bad(_key_text(row), f"{name} {value!r} is not a code of codes.json {code_table!r}")
        if "person_id" in fields and not 0 < row.person_id < PERSON_ID_LIMIT:
            bad(_key_text(row), f"person_id {row.person_id} is not in 1 .. 2^53 - 1")
        if table in ("households", "persons") and row.gcode != city:
            bad(_key_text(row), f"gcode {row.gcode!r} is not the file's city {city!r}")
        if table == "persons" and row.age is not None and row.age_class is not None \
                and row.age_class != _age_class(row.age):
            bad(_key_text(row), f"age_class {row.age_class} is not the class of age {row.age} "
                                f"({_age_class(row.age)})")
    for key, count in Counter(_key(row) for row in rows).items():
        if count > 1:
            bad("/".join(str(value) for value in key), f"key appears in {count} rows")
    for number, (before, row) in enumerate(zip(rows, rows[1:]), 3):
        if _key(before) > _key(row):
            bad(_key_text(row), f"rows are not sorted by key ({', '.join(type(row).key_columns)}): "
                                f"line {number} has a smaller key than line {number - 1}")
            break  # one finding per file: a file sorted the wrong way round would otherwise repeat it per row


# ---- check 2: ids join --------------------------------------------------------------------------------

def _check_ids_join(city: str, data: dict, findings: list) -> None:
    def bad(table, key, message):
        findings.append(Finding("2", table, city, key, message))

    households = {h.household_id: h for h in data["households"]}
    persons = {p.person_id: p for p in data["persons"]}
    listed = defaultdict(list)
    for person in data["persons"]:
        if person.household_id in households:
            listed[person.household_id].append(person)
        else:
            bad("persons", _key_text(person),
                f"household {person.household_id!r} is not in households_{city}.csv")
    for household in data["households"]:
        members = listed.get(household.household_id, [])
        car_holders = sum(1 for person in members if person.car_access == 1)
        key = _key_text(household)
        if not members:
            bad("households", key, f"no person of persons_{city}.csv lives in this household")
        if household.members is not None and len(members) > household.members:
            bad("households", key, f"{len(members)} persons listed, more than members {household.members}")
        if household.car_members is not None:
            if car_holders > household.car_members:
                bad("households", key, f"{car_holders} listed persons have car_access 1, "
                                       f"more than car_members {household.car_members}")
            if household.members is not None and household.car_members > household.members:
                bad("households", key, f"car_members {household.car_members} is more than "
                                       f"members {household.members}")
    days = Counter(day.person_id for day in data["days"])
    for person_id in persons:
        if days[person_id] != 1:
            bad("days", str(person_id), f"{days[person_id]} days rows for this person; expected exactly one")
    for table in ("days", "stays", "trips"):
        for row in data[table]:
            if row.person_id not in persons:
                bad(table, _key_text(row), f"person {row.person_id} is not in persons_{city}.csv")
    trips = {(trip.person_id, trip.seq) for trip in data["trips"]}
    for table in ("legs", "offers"):
        for row in data[table]:
            if (row.person_id, row.trip_seq) not in trips:
                bad(table, _key_text(row), f"trip {row.person_id}/{row.trip_seq} is not in trips_{city}.csv")


# ---- check 3: the first stay --------------------------------------------------------------------------

def _check_first_stay(city: str, data: dict, findings: list) -> None:
    def bad(key, message):
        findings.append(Finding("3", "stays", city, key, message))

    households = {h.household_id: h for h in data["households"]}
    stays = defaultdict(list)
    for stay in data["stays"]:
        stays[stay.person_id].append(stay)
    for person in data["persons"]:
        own = sorted(stays.get(person.person_id, []), key=lambda stay: stay.seq)
        if not own:
            bad(str(person.person_id), "no stay; every person has at least one")
            continue
        if [stay.seq for stay in own] != list(range(1, len(own) + 1)):
            bad(str(person.person_id), f"stay seq does not run 1..{len(own)} without a gap")
        first = own[0]
        if first.purpose != HOME_PURPOSE:
            bad(_key_text(first), f"the first stay has purpose {first.purpose}; expected {HOME_PURPOSE} (home)")
        home = households.get(person.household_id)
        if home is not None and (first.lon, first.lat) != (home.home_lon, home.home_lat):
            bad(_key_text(first), f"the first stay is at ({first.lon}, {first.lat}), not at the household's "
                                  f"home point ({home.home_lon}, {home.home_lat})")


# ---- check 4: stays, trips, times, legs, offers, distances --------------------------------------------

def _point(stay) -> tuple:
    return (stay.lon, stay.lat)


def _check_days(city: str, data: dict, profile: str, max_time_s, findings: list) -> None:
    """Check 4 for every listed person with at least one stay (check 3 reports a person with none).

    Rows are indexed by their seq, never by position, so a day that already broke checks 2 or 3 is still
    read without raising. max_time_s is None when the setting is missing (already a finding): the upper
    time bound is then not applied.

    Under the converted profile only the part of spec 7.3 runs: at most one trip leaves a stay, from_seq
    and to_seq name two consecutive stays, each trip has n_legs 1 and one legs row, straight_m is within
    1 m, fallback is 0 or 1. No time, merge, place, leg-point or offers rule runs there, so the columns the
    converted schema leaves empty (stays.start_s, trips.arr_s, legs.arr_s, place_kind, ...) are never read.
    """
    def bad(table, key, message):
        findings.append(Finding("4", table, city, key, message))

    households = {h.household_id: h for h in data["households"]}
    of_person = {table: defaultdict(list) for table in ("stays", "trips", "legs", "offers")}
    for table, groups in of_person.items():
        for row in data[table]:
            groups[row.person_id].append(row)
    for person in data["persons"]:
        stays = sorted(of_person["stays"].get(person.person_id, []), key=lambda stay: stay.seq)
        if not stays:
            continue
        trips = sorted(of_person["trips"].get(person.person_id, []), key=lambda trip: trip.seq)
        stay_at = {stay.seq: stay for stay in stays}
        legs, offers = defaultdict(list), defaultdict(list)
        for leg in sorted(of_person["legs"].get(person.person_id, []), key=lambda leg: leg.leg_seq):
            legs[leg.trip_seq].append(leg)
        for offer in sorted(of_person["offers"].get(person.person_id, []), key=lambda offer: offer.option):
            offers[offer.trip_seq].append(offer)
        if profile == ENGINE:
            _check_stays(person, stays, households.get(person.household_id), bad)
            _check_trip_pairs(person.person_id, stays, trips, stay_at, bad)
            _check_times(stays, trips, legs, stay_at, max_time_s, bad)
        else:
            _check_trip_joins(person.person_id, trips, stay_at, bad)
        for trip in trips:
            if trip.fallback not in FLAGS:
                bad("trips", _key_text(trip), f"fallback {trip.fallback} is not 0 or 1")
            if profile == ENGINE:
                _check_legs(trip, legs.get(trip.seq, []), stay_at, bad)
                _check_offers(trip, offers.get(trip.seq, []), bad)
                _check_route_m(trip, bad)
            else:
                _check_one_leg(trip, legs.get(trip.seq, []), bad)
            _check_straight_m(trip, stay_at, bad)


def _check_stays(person, stays: list, home, bad) -> None:
    """Consecutive stays differ in point or purpose; place_kind and place_fallback agree with the point."""
    for before, stay in zip(stays, stays[1:]):
        if _point(before) == _point(stay) and before.purpose == stay.purpose:
            bad("stays", _key_text(stay), f"stay {stay.seq} has the point and purpose of stay {before.seq}; "
                                          f"the engine merges such stays into one")
    for stay in stays:
        key = _key_text(stay)
        if stay.place_fallback not in FLAGS:
            bad("stays", key, f"place_fallback {stay.place_fallback} is not 0 or 1")
        elif stay.place_fallback == 1 and stay.place_kind not in FALLBACK_PLACE_KINDS:
            bad("stays", key, f"place_fallback 1 on a {stay.place_kind!r} stay; only a stay of place_kind "
                              f"{', '.join(FALLBACK_PLACE_KINDS)} can be a fallback")
        if stay.purpose == HOME_PURPOSE and stay.place_kind != "home":
            bad("stays", key, f"purpose {HOME_PURPOSE} (home) with place_kind {stay.place_kind!r}; expected 'home'")
        if stay.place_kind == "home" and home is not None and _point(stay) != (home.home_lon, home.home_lat):
            bad("stays", key, f"place_kind 'home' at ({stay.lon}, {stay.lat}), not at the household's home "
                              f"point ({home.home_lon}, {home.home_lat})")
        if stay.place_kind in ANCHOR_PLACE_KINDS:
            if person.anchor_type != stay.place_kind:
                bad("stays", key, f"place_kind {stay.place_kind!r}, but the person's anchor_type is "
                                  f"{person.anchor_type!r}")
            elif _point(stay) != (person.anchor_lon, person.anchor_lat):
                bad("stays", key, f"place_kind {stay.place_kind!r} at ({stay.lon}, {stay.lat}), not at the "
                                  f"person's anchor ({person.anchor_lon}, {person.anchor_lat})")


def _check_trip_joins(person_id: int, trips: list, stay_at: dict, bad) -> Counter:
    """Both profiles: each trip joins two consecutive stays of the person, and at most one trip leaves a
    stay. Return how many trips leave each stay."""
    leaving = Counter(trip.from_seq for trip in trips)
    for trip in trips:
        key = _key_text(trip)
        if trip.to_seq != trip.from_seq + 1:
            bad("trips", key, f"to_seq {trip.to_seq} is not from_seq + 1 ({trip.from_seq + 1})")
        for name in ("from_seq", "to_seq"):
            if getattr(trip, name) not in stay_at:
                bad("trips", key, f"{name} {getattr(trip, name)} is not a stay of this person")
    for seq, count in sorted(leaving.items()):
        if count > 1:
            bad("trips", str(person_id), f"{count} trips have from_seq {seq}; at most one trip leaves a stay")
    return leaving


def _check_trip_pairs(person_id: int, stays: list, trips: list, stay_at: dict, bad) -> None:
    """Trips (sorted by seq) run 1..m in day order and each joins two consecutive stays; a pair of stays
    at two points has exactly one trip, a pair at one point has none and touches in time."""
    if [trip.seq for trip in trips] != list(range(1, len(trips) + 1)):
        bad("trips", str(person_id), f"trip seq does not run 1..{len(trips)} without a gap")
    # Spec 6.2: trips are in time order, and 4.2 takes the last trip from that order; with the time chain
    # of _check_times, a from_seq rising with seq makes seq order the day's order.
    for before, trip in zip(trips, trips[1:]):
        if trip.from_seq <= before.from_seq:
            bad("trips", _key_text(trip), f"trip {trip.seq} leaves stay {trip.from_seq}, but trip {before.seq} "
                                          f"leaves stay {before.from_seq}; trips are numbered in day order")
    leaving = _check_trip_joins(person_id, trips, stay_at, bad)
    for before, stay in zip(stays, stays[1:]):
        if _point(before) == _point(stay):
            if leaving[before.seq]:
                bad("trips", str(person_id), f"a trip leaves stay {before.seq}, but stay {stay.seq} is at "
                                             f"the same point; no trip joins two stays at one point")
            if before.end_s != stay.start_s:
                bad("stays", _key_text(stay), f"stays {before.seq} and {stay.seq} are at one point but do not "
                                              f"touch: end_s {before.end_s}, start_s {stay.start_s}")
        elif not leaving[before.seq]:
            bad("trips", str(person_id), f"no trip leaves stay {before.seq}, though stay {stay.seq} is at "
                                         f"another point; exactly one trip joins them")


def _check_times(stays: list, trips: list, legs: dict, stay_at: dict, max_time_s, bad) -> None:
    """Times chain from 0 to 86400 through stays and trips; only the last trip, its legs and the last stay
    pass midnight; every time lies in 0 .. max_time_s."""
    first, last = stays[0], stays[-1]
    if first.start_s != 0:
        bad("stays", _key_text(first), f"the first stay starts at {first.start_s}; expected 0")
    end = max(last.start_s, DAY_S)
    if last.end_s != end:
        bad("stays", _key_text(last), f"the last stay ends at {last.end_s}; expected {end} "
                                      f"({DAY_S}, or its own start if that is later)")
    for stay in stays:
        if stay.end_s < stay.start_s:
            bad("stays", _key_text(stay), f"end_s {stay.end_s} is before start_s {stay.start_s}")
    for trip in trips:
        key = _key_text(trip)
        before, after = stay_at.get(trip.from_seq), stay_at.get(trip.to_seq)
        if before is not None and trip.dep_s != before.end_s:
            bad("trips", key, f"dep_s {trip.dep_s} is not end_s {before.end_s} of stay {before.seq}")
        if after is not None and trip.arr_s != after.start_s:
            bad("trips", key, f"arr_s {trip.arr_s} is not start_s {after.start_s} of stay {after.seq}")
        if trip.arr_s < trip.dep_s + 1:
            bad("trips", key, f"arr_s {trip.arr_s} is less than a second after dep_s {trip.dep_s}; "
                              f"a move between two places takes at least one second")
        if trip.dep_s >= DAY_S:
            bad("trips", key, f"dep_s {trip.dep_s} is at or after {DAY_S}; no trip departs then")
    last_trip = trips[-1].seq if trips else None
    # (table, row, column, may pass midnight); a trip's dep_s has its own rule above.
    times = [("stays", stay, name, i == len(stays) - 1)
             for i, stay in enumerate(stays) for name in ("start_s", "end_s")]
    times += [("trips", trip, "arr_s", trip.seq == last_trip) for trip in trips]
    times += [("legs", leg, name, trip.seq == last_trip)
              for trip in trips for leg in legs.get(trip.seq, []) for name in ("dep_s", "arr_s")]
    for table, row, name, may_pass_midnight in times:
        value = getattr(row, name)
        if value > DAY_S and not may_pass_midnight:
            bad(table, _key_text(row), f"{name} {value} is after {DAY_S}; only the last trip, its legs and "
                                       f"the last stay may pass midnight")
    for table, row, name, _ in times + [("trips", trip, "dep_s", False) for trip in trips]:
        value = getattr(row, name)
        if value < 0 or (max_time_s is not None and value > max_time_s):
            bad(table, _key_text(row), f"{name} {value} is outside 0 .. settings.max_time_s ({max_time_s})")


def _check_legs(trip, legs: list, stay_at: dict, bad) -> None:
    """The trip's legs (sorted by leg_seq) number n_legs, chain in time and space from the from_seq stay's
    point to the to_seq stay's point, and fit the trip's main mode."""
    key = _key_text(trip)
    if not legs:
        bad("trips", key, "the trip has no leg; every trip has at least one")
        return
    if trip.n_legs != len(legs):
        bad("trips", key, f"n_legs is {trip.n_legs}, but the trip has {len(legs)} legs rows")
    if [leg.leg_seq for leg in legs] != list(range(1, len(legs) + 1)):
        bad("legs", key, f"leg_seq does not run 1..{len(legs)} without a gap")
    if legs[0].dep_s != trip.dep_s:
        bad("legs", _key_text(legs[0]), f"the first leg departs at {legs[0].dep_s}, not at the trip's "
                                        f"dep_s {trip.dep_s}")
    if legs[-1].arr_s != trip.arr_s:
        bad("legs", _key_text(legs[-1]), f"the last leg arrives at {legs[-1].arr_s}, not at the trip's "
                                         f"arr_s {trip.arr_s}")
    for leg in legs:
        if leg.arr_s < leg.dep_s:
            bad("legs", _key_text(leg), f"arr_s {leg.arr_s} is before dep_s {leg.dep_s}")
    for before, leg in zip(legs, legs[1:]):
        if leg.dep_s != before.arr_s:
            bad("legs", _key_text(leg), f"dep_s {leg.dep_s} is not the previous leg's arr_s {before.arr_s}")
        if (leg.from_lon, leg.from_lat) != (before.to_lon, before.to_lat):
            bad("legs", _key_text(leg), f"starts at ({leg.from_lon}, {leg.from_lat}), not where the previous "
                                        f"leg ended ({before.to_lon}, {before.to_lat})")
    start, end = stay_at.get(trip.from_seq), stay_at.get(trip.to_seq)
    if start is not None and (legs[0].from_lon, legs[0].from_lat) != _point(start):
        bad("legs", _key_text(legs[0]), f"the first leg starts at ({legs[0].from_lon}, {legs[0].from_lat}), "
                                        f"not at stay {start.seq}'s point ({start.lon}, {start.lat})")
    if end is not None and (legs[-1].to_lon, legs[-1].to_lat) != _point(end):
        bad("legs", _key_text(legs[-1]), f"the last leg ends at ({legs[-1].to_lon}, {legs[-1].to_lat}), "
                                         f"not at stay {end.seq}'s point ({end.lon}, {end.lat})")
    modes = [leg.mode for leg in legs]
    if trip.mode in ONE_LEG_MODES and modes != [trip.mode]:
        bad("trips", key, f"a trip of mode {trip.mode} has exactly one leg, of that mode; its legs have "
                          f"modes {modes}")
    elif trip.mode in TRANSIT_MODES and trip.mode not in modes:
        bad("trips", key, f"a trip of mode {trip.mode} has at least one leg of that mode; its legs have "
                          f"modes {modes}")


def _check_offers(trip, offers: list, bad) -> None:
    """A trip's offers rows (sorted by option): none for a fallback trip; otherwise options 1..k and exactly
    one chosen, with the trip's mode and car_role."""
    if not offers:
        return
    key = _key_text(trip)
    for offer in offers:
        if offer.chosen not in FLAGS:
            bad("offers", _key_text(offer), f"chosen {offer.chosen} is not 0 or 1")
    if trip.fallback == 1:
        bad("offers", key, f"{len(offers)} offers rows for a fallback trip; nothing was compared on it")
        return
    if [offer.option for offer in offers] != list(range(1, len(offers) + 1)):
        bad("offers", key, f"option does not run 1..{len(offers)} without a gap")
    chosen = [offer for offer in offers if offer.chosen == 1]
    if len(chosen) != 1:
        bad("offers", key, f"{len(chosen)} rows have chosen 1; expected exactly one")
    elif (chosen[0].mode, chosen[0].car_role) != (trip.mode, trip.car_role):
        bad("offers", _key_text(chosen[0]), f"the chosen option has mode {chosen[0].mode} and car_role "
                                            f"{chosen[0].car_role!r}; the trip has mode {trip.mode} and "
                                            f"car_role {trip.car_role!r}")


def _check_one_leg(trip, legs: list, bad) -> None:
    """Converted profile (spec 7.3): each trip has n_legs 1 and exactly one legs row."""
    key = _key_text(trip)
    if trip.n_legs != 1:
        bad("trips", key, f"n_legs is {trip.n_legs}; a trip of a converted release has one leg")
    if len(legs) != 1:
        bad("trips", key, f"the trip has {len(legs)} legs rows; a trip of a converted release has exactly one")


def _check_straight_m(trip, stay_at: dict, bad) -> None:
    """straight_m is the engine's straight-line distance between the trip's two stays, within 1 m."""
    key = _key_text(trip)
    start, end = stay_at.get(trip.from_seq), stay_at.get(trip.to_seq)
    if start is not None and end is not None:
        try:
            expected = tables_distance.straight_m(start.lon, start.lat, end.lon, end.lat)
        except (ValueError, OverflowError) as exc:  # points far outside lon/lat range; never raise
            bad("trips", key, f"straight_m cannot be computed between stays {start.seq} and {end.seq} "
                              f"(({start.lon}, {start.lat}) and ({end.lon}, {end.lat})): {exc}")
        else:
            if not abs(trip.straight_m - expected) <= STRAIGHT_M_TOLERANCE_M:  # "not <=": an inf or nan fails too
                bad("trips", key, f"straight_m {trip.straight_m} is not {expected:.1f} (within "
                                  f"{STRAIGHT_M_TOLERANCE_M} m), the distance between stays {start.seq} and "
                                  f"{end.seq}")


def _check_route_m(trip, bad) -> None:
    """route_m is empty on a rail or bus trip and on a fallback trip. No bound on a filled route_m yet
    (stage S3)."""
    key = _key_text(trip)
    if trip.route_m is not None:
        if trip.mode in TRANSIT_MODES:
            bad("trips", key, f"route_m {trip.route_m} on a trip of mode {trip.mode}; a rail or bus trip "
                              f"uses no road route")
        elif trip.fallback == 1:
            bad("trips", key, f"route_m {trip.route_m} on a fallback trip; it uses no road route")
