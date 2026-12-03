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
        for city in sorted(set().union(*files.values())):
            data = _read_city(city, files, required, schema["tables"], codes, findings)
            if data is None:
                continue
            _check_ids_join(city, data, findings)
            _check_first_stay(city, data, findings)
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
