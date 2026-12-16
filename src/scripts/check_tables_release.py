#!/usr/bin/env python3
"""
check_tables_release.py -- check a "ppflow_tables_v1" release against the bundled schema and code tables.

USE
  from check_tables_release import check_release, count_time_oddities
  findings = check_release(Path("<release_dir>"), "engine")    # [] means the release passes
  count_time_oddities(Path("<release_dir>"))                   # converted: departures counted, not failed

  python3 src/scripts/check_tables_release.py <release_dir> --profile engine|converted
                                              [--same-people-as <dir>] [--json]
  Exit 0 with no findings, 1 with findings, 2 for a usage error or a missing folder. Text output is one
  line per finding, "check <n> <table> <city> <key>: <message>" (an empty table, city or key written as
  "-"), then "PASS" or "FAIL (<k> findings)", then, for the converted profile, the two counts of
  count_time_oddities (left out when the release holds a symbolic link or junction or cannot be listed, as it
  is then not read). --json prints one object: "findings" (a list of objects with check, table, city, key,
  message) and, for the converted profile, "time_oddities" (null in that case). --same-people-as (check 8) is a usage
  error under the converted profile, where check 8 does not run.

  Every finding names its check by the numbers of spec 4.4 ("1" to "8"), the table and city it is about
  ("" where it is about the whole release), the row's key or the file's path or line, and what is wrong.
  The release's own schema.json and codes.json are never trusted: every rule reads the bundled copies
  (tables_schema.load_schema, load_codes), and the release's copies must equal them.

CHECKS
  1  Shape. The release folder can be listed and holds no symbolic link or junction, to a file or a folder
     (each one, or the unlistable folder, is a finding and the later checks are skipped, so nothing outside the
     release is read; the release folder itself may be a link);
     run_facts.json names the layout, and has converted_from exactly when the profile is converted;
     trip_step is "plain" or "routed" under the engine profile and "converted" under the converted one;
     under the engine profile cities_expected is a non-empty list of five-digit municipality codes, each with
     a persons file, and no city has files without being in it;
     schema.json and codes.json equal the bundled ones (of the profile); each table folder holds only <table>/<pref>/<table>_<city>.csv; households, persons, days, stays, trips
     and legs exist for every city (trips and legs may hold a header alone); offers exists, for every
     city, exactly when trip_step is "routed"; a file that cannot be read is a finding; each file is UTF-8 with LF line ends and no byte-order mark, has the schema's header, and
     every cell parses by its column's type; codes are in codes.json; person_id is in 1 .. 2^53 - 1;
     persons.car_access and persons.bicycle are 0 or 1 where filled;
     persons.anchor_gcode is empty exactly when anchor_type is empty and a 5-digit code otherwise;
     gcode is the file's city; age_class is the class of the age; rows are sorted by key, keys unique;
     MANIFEST.sha256 lists every other file with its true hash. On the plain step no person is older than
     settings.max_age.
  2  Ids join inside a city: persons and households, households' member counts, one days row per person,
     stays, trips and days rows of listed persons, legs and offers rows of listed trips.
  3  Every person has stays numbered 1..n; the first is home (purpose 1) at the household's home point.
  4  The day rules of spec 4.2, for every listed person with a stay. Stays: two in a row differ in point or
     purpose; place_fallback is 0/1, and 1 only on shop, restaurant, hospital, building; purpose home is
     place_kind home, which is at the household's home point; work and school are at the person's anchor of
     that type. Trips: seq 1..m in day order (from_seq rises with seq); each joins stays k and k + 1; a pair at
     two points has exactly one trip, a pair at one point none and touches in time; fallback is 0/1, and 1
     only on a trip home, whose to_seq stay has place_kind home (spec 4.2, 6.1). Times: they chain from 0
     through stays and trips to 86400 (or the last stay's later start); a trip takes at least a second and
     departs before 86400; only the last trip's arr_s, its legs and the last stay pass 86400, and a trip
     arriving after 86400 reaches a stay of purpose 1 (home; spec 6.2: only the trip home arrives after
     midnight); nothing is below 0 or above settings.max_time_s, offers' time_s included. Legs: n_legs of
     them, numbered 1..n, chained in time and space from the from_seq stay's point to the to_seq stay's
     point; a leg takes no time only where its two points are equal; walk, bicycle, car have one leg of that
     mode, train, bus, community bus at least one; a train trip, and a bus or community bus trip of the
     routed step, has at least three legs whose first and last are not of its mode (access and egress; a
     car leg to the station is one such); on the plain step a bus or community bus trip has that shape or
     one leg of its mode; a fallback trip, of any mode, has exactly one leg, of its own mode (spec 6.1),
     and the main-mode leg rules are not run on it. Offers: options 1..k, chosen 0/1 with exactly one
     chosen, matching the trip's mode and car_role; none on a fallback trip; on every offers row (spec
     4.2) the mode is in 1, 2, 3, 4, 5, 7 (never 6), car_role is filled exactly on car, and fare and
     n_stations are filled exactly on train, bus and community bus. Distances: straight_m within 1 m of
     the engine's straight line between the two stays; route_m empty on a rail or bus trip and on a
     fallback trip, and, in a plain release, on every trip unless settings.road_routes_used is true (spec
     4.2: until enhancement 8 is in; check 5 reads the setting, and where it is missing or not a boolean
     this rule is not applied).
     Speed: on the plain step every leg of a trip that is not a fallback satisfies
     straight distance <= bound * (arr_s - dep_s + 1), the bound being settings.max_speed_mps of the leg's
     mode (1 to 5; check 5 reads the setting); a leg of mode 7 has no bound and is a finding.
     Profile converted runs only the part of spec 7.3: at most one trip leaves a stay; from_seq and to_seq
     name stays k and k + 1; n_legs 1 and one legs row per trip; straight_m within 1 m; fallback 0 (a
     value other than 0 or 1 is reported as such, 1 as a fallback a converted release cannot hold). It
     reads no settings.max_time_s.
  5  Modes and the hard limits of spec 6.2, read from settings (driving_age, motorbike_age, cycling_age,
     max_walk_m; train_service_start_s on the plain step), a missing one being a finding; on the plain
     step also road_routes_used, a JSON boolean (true or false), for the route_m rule of check 4, and max_age
     (a whole number) and max_speed_mps (an object of positive numbers for modes "1" to "5"), for the age rule
     of check 1 and the speed rule of check 4; each missing or malformed one is a finding. Trip and leg
     modes are in 1, 2, 3, 4, 5, 7; car_role is filled exactly on car, and a car trip's leg carries the
     trip's. On a trip that is not a fallback, and on its legs: driver needs car_access 1 and the driving
     age; passenger needs another member of the household with a car; motorbike the motorbike age; bicycle
     the cycling age; a walk trip's straight_m is at most max_walk_m; a plain-step rail trip departs no
     earlier than the first train. A round (trips from one home stay to the next, a home stay ending it
     even when no trip reaches it; fallback trips left out) that uses an own vehicle (bicycle, car as
     driver, motorbike) as main mode uses it on every trip. On a rail or bus trip, an own vehicle is used
     on the home side only (the legs before the first leg of the trip's mode when it leaves home, after
     the last when it reaches home); a ride as passenger is held to the household limit wherever the leg
     lies, the far end included (spec 4.4 item 5); the own vehicles taken to the home station on a round's
     first trip are those brought back from it on its last, when a home stay ends the round (reached by its
     last trip or at that trip's point after it) and the last trip is not a fallback.
     Profile converted runs the mode sets only (spec 7.3): a trip's main mode in 1 to 7, 6 (mix) included;
     a leg's mode in 1, 2, 3, 4, 5, 7, or 6 when its trip's mode is 6 (a converted trip's one leg holds the
     old row, so its mode is the row's). No car_role rule, no limit, no round, and no setting is read.
  6  Every city with a persons file has counts.<city>.failures, a JSON object; every failure count and every
     limit of limits is a whole number of 0 or more; each failure count is at most its limit (a reason with
     no limit is a finding), or, for a reason with a rate in limit_rates_per_100k, at most the larger of the limit
     (its floor) and rate x the city's kept persons / 100000 (each rate a whole number of 0 or more with a floor;
     counts.<city>.kept_persons then equals the rows of the city's persons file); in a plain or routed release, a city with trips has some by rail, bus or community bus,
     or a reason in zero_transit_reasons.
  7  Weights: for every simulated group of population with a population, at least one person kept, kept
     equal to the group's persons rows, and every weight population / kept within one part in a million;
     a person of a group missing from population, not simulated, or of population 0 is a finding.
  8  Only when same_people_as is given: the two releases have one population_seed and sampling_fraction
     (else one finding saying the check does not apply), and the households/ and persons/ lines of their
     manifests (path and sha256) are equal. Of the other release only run_facts.json and MANIFEST.sha256 are
     read, and it is not scanned for links: the caller names it, and its tables are compared by hash only.
  Checks 6 to 8 run under the engine profile only; spec 7.3 applies none of them to a converted release,
  so check_release refuses same_people_as with the converted profile (ValueError), as main refuses
  --same-people-as (exit 2).

  Converted releases (profile converted, spec 7.3): the release's schema.json is schema.converted.json,
  where what the old files never recorded is nullable; a rule that reads such a column skips a row where
  it is empty (the car_members part of check 2, for one). Negative and out-of-order departures are
  counted by count_time_oddities and reported, never failed.

  A city whose files are missing or cannot be read gets one check-1 finding saying that the later checks
  were skipped for it. Cities are read one at a time. A bad release never raises: a file or folder the
  checker cannot read (OSError), the release folder itself included when its stat is refused, or JSON
  nested too deep to parse (RecursionError) is a check-1 finding. FileNotFoundError is raised only when
  the release folder does not exist or is not a folder.

Pure stdlib.
"""
# "Path | None" on the Python 3.9 some machines still run, which also has no itertools.pairwise (RUF007);
# the scripts here keep a shebang without the executable bit (EXE001).
# ruff: noqa: EXE001, RUF007
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import stat
import sys
from collections import Counter, defaultdict, namedtuple
from dataclasses import asdict, dataclass
from pathlib import Path

import tables_distance
from tables_schema import LAYOUT, PROFILES, TABLES, load_codes, load_schema, parse_cell

MANIFEST = "MANIFEST.sha256"
RUN_FACTS = "run_facts.json"
BUNDLED_COPIES = ("schema.json", "codes.json")
REQUIRED_TABLES = ("households", "persons", "days", "stays", "trips", "legs")  # spec 4.1; trips, legs may be header-only
TRIP_STEPS_WITHOUT_OFFERS = ("plain", "converted")
TRIP_STEP_WITH_OFFERS = "routed"
# The trip_step values each profile takes (check 1): tuples, so a malformed value (a JSON list) never raises.
PROFILE_TRIP_STEPS = {"engine": ("plain", "routed"), "converted": ("converted",)}
PERSON_ID_LIMIT = 2 ** 53  # person_id must stay below it: tools that read numbers as decimals lose whole numbers above
HOME_PURPOSE = 1
OLDEST_AGE_CLASS = 85
DAY_S = 86400  # 24:00; only the values of the day's last trip named in spec 4.2 may pass it
ONE_LEG_MODES = (1, 2, 3)  # walk, bicycle, car: exactly one leg, of the trip's own mode
TRANSIT_MODES = (4, 5, 7)  # train, bus, community bus: at least one leg of the trip's own mode; no road route
BUS_MODES = (5, 7)  # bus, community bus: may have one leg of their own mode on the plain step (enhancement 7)
FALLBACK_PLACE_KINDS = ("shop", "restaurant", "hospital", "building")  # place_fallback 1 only on these
ANCHOR_PLACE_KINDS = ("work", "school")  # at the person's anchor, whose anchor_type is the same word
STRAIGHT_M_TOLERANCE_M = 1.0
ENGINE = "engine"  # the profile whose release the engine wrote; "converted" runs only the spec 7.3 part
CONVERTED_FROM = "converted_from"  # the run_facts.json key a converted release has and an engine release lacks
FLAGS = (0, 1)  # the values of place_fallback, fallback and chosen (spec 4.2)
PERSON_FLAGS = ("car_access", "bicycle")  # persons columns that are 0 or 1 where filled (spec 4.2; check 1)
MAIN_MODES = (1, 2, 3, 4, 5, 7)  # of trips and legs in an engine release; never 0 or 6 (mix)
MIX = 6  # "mix": never in an engine release; a converted release's old rows may hold it (spec 7.3)
CONVERTED_MAIN_MODES = MAIN_MODES + (MIX,)  # spec 7.3: old files hold 6 (mix), which GUFM reads as rail
WALK, BICYCLE, CAR, TRAIN = 1, 2, 3, 4
# The settings check 5 reads (spec 6.2): name -> whole number (True) or any number (False).
LIMIT_SETTINGS = {"driving_age": True, "motorbike_age": True, "cycling_age": True, "max_walk_m": False}
TRAIN_START_SETTING = "train_service_start_s"  # read on the plain step only: the routed step has timetables
ROAD_ROUTES_SETTING = "road_routes_used"  # plain step only: true when route_m holds road-route lengths (spec 4.2)
MAX_AGE_SETTING = "max_age"  # plain step only: no person is older (check 1)
MAX_SPEED_SETTING = "max_speed_mps"  # plain step only: object, mode "1".."5" -> metres per second (check 4)
SPEED_BOUND_MODES = (1, 2, 3, 4, 5)  # modes that have a speed bound; mode 7 (community bus) has none
PLAIN_STEP = "plain"
MANIFEST_PEOPLE_LINE = re.compile(r"[0-9a-f]{64}  ((?:households|persons)/.+)")  # the lines check 8 compares
WEIGHT_TOLERANCE = 1e-6  # one part in a million (spec 4.4, check 7)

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
_GCODE = re.compile(r"[0-9]{5}")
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

    Never raises for a bad release. Raises for bad arguments only: ValueError when profile is not one of
    PROFILES, or when same_people_as is given with the converted profile (check 8 does not apply to a
    converted release, and silence would read as a pass); FileNotFoundError when release_dir does not exist
    or is not a folder. A release folder whose stat is refused for another reason is a check-1 finding.
    """
    if profile not in PROFILES:
        raise ValueError(f"unknown profile {profile!r}; expected one of {PROFILES}")
    if profile != ENGINE and same_people_as is not None:
        raise ValueError("same_people_as applies to the engine profile only: check 8 does not apply to a "
                         "converted release")
    release_dir = Path(release_dir)
    # One stat, read here rather than through is_dir(), whose handling of errors differs by Python version:
    # a path that does not exist (or is not a folder) is a bad argument; any other refusal (an unreadable
    # parent folder, say) is a bad release, so a check-1 finding.
    try:
        mode = release_dir.stat().st_mode
    except (FileNotFoundError, NotADirectoryError, ValueError):  # ValueError: a path the OS cannot take (NUL)
        raise FileNotFoundError(f"{release_dir} is not a folder") from None
    except OSError as exc:
        return [Finding("1", "", "", "", f"the release folder cannot be read: {exc}; later checks skipped")]
    if not stat.S_ISDIR(mode):
        raise FileNotFoundError(f"{release_dir} is not a folder")
    refused = _refuse_links(release_dir)
    if refused:  # nothing more is read: a link could lead any later read outside the release
        return refused
    schema, codes = load_schema(profile), load_codes()
    findings = []
    try:
        facts = _check_run_facts(release_dir, findings)
        _check_profile(facts, profile, findings)
        _check_bundled_copies(release_dir, {"schema.json": schema, "codes.json": codes}, findings)
        files = _check_table_folders(release_dir, findings)
        required = _required_tables(facts)
        _check_tables_present(files, facts, required, findings)
        _check_manifest(release_dir, findings)
        engine = profile == ENGINE
        trip_step = facts.get("trip_step") if isinstance(facts, dict) else None  # check 1 judges its value
        # The converted profile (spec 7.3) applies no time rule of check 4 and no limit of check 5, and runs
        # no check 6, 7 or 8, so it reads no setting at all.
        max_time_s = _setting(facts, "max_time_s", "4", findings) if engine else None
        limits = _limit_settings(facts, findings) if engine else None
        road_routes_used = limits[ROAD_ROUTES_SETTING] if engine else None  # read by the route_m rule of check 4
        max_age, speed_bounds = _bound_settings(facts, findings) if engine else (None, None)
        groups = _population_groups(facts, findings) if engine else None
        if engine:
            _check_failure_counts(facts, files.get("persons", {}), findings)
        rates = _limit_rates(facts)
        cities = sorted(set().union(*files.values()))
        if engine:
            _check_expected_cities(facts, files.get("persons", {}), cities, findings)
        for city in cities:
            data = _read_city(city, files, required, schema["tables"], codes, findings)
            if data is None:
                continue
            _check_ids_join(city, data, findings)
            _check_first_stay(city, data, findings)
            _check_ages(city, data, max_age, findings)
            _check_days(city, data, profile, trip_step, max_time_s, road_routes_used, speed_bounds, findings)
            if engine:
                _check_kept_persons(city, data, facts, rates, findings)
                _check_modes(city, data, limits, findings)
                _check_transit_trips(city, data, facts, findings)
                _check_weights(city, data, groups, findings)
            else:
                _check_converted_modes(city, data, findings)
        if engine:
            _check_groups_without_a_city(groups, cities, findings)
            if same_people_as is not None:
                _check_same_people(release_dir, facts, Path(same_people_as), findings)
    except OSError as exc:
        # The targeted handlers below cover the reads of files and folders; this catches what is left
        # (a stat refused on an unreadable release folder, say), so a bad release still never raises.
        findings.append(Finding("1", "", "", "", f"the release cannot be read: {exc}; later checks skipped"))
    return findings


def _check_expected_cities(facts, person_cities, cities, findings: list) -> None:
    """Engine profile: run_facts.json names the municipalities the run was set to simulate (cities_expected,
    from the start record), and the release's files agree: each has a persons file, and no city has files
    that the record does not name. A missing or malformed list is a finding, so a release cannot hide a
    lost city by leaving the list out."""
    def bad(city, message):
        findings.append(Finding("1", "", city, RUN_FACTS, message))

    if not isinstance(facts, dict):
        return  # run_facts.json is unreadable: already a check-1 finding
    expected = facts.get("cities_expected")
    if (not isinstance(expected, list) or not expected
            or not all(isinstance(c, str) and re.fullmatch(r"[0-9]{5}", c) for c in expected)):
        bad("", f"cities_expected is {expected!r}; expected a non-empty list of five-digit municipality codes")
        return
    for city in sorted(set(expected) - set(person_cities)):
        bad(city, f"city {city} is in cities_expected but the release has no persons file for it")
    for city in sorted(set(cities) - set(expected)):
        bad(city, f"city {city} has files in the release but is not in cities_expected")


def _required_tables(facts) -> tuple:
    """The tables every city must have a file of: offers too when trip_step is routed."""
    if isinstance(facts, dict) and facts.get("trip_step") == TRIP_STEP_WITH_OFFERS:
        return REQUIRED_TABLES + ("offers",)
    return REQUIRED_TABLES


def _setting(facts, name: str, check: str, findings: list, whole: bool = True):
    """settings[name] of run_facts.json, a whole number (any number when whole is False); None when it cannot
    be had. A missing or malformed setting is a finding of the check whose rule reads it; when run_facts.json
    itself is unreadable, check 1 has already said so and no further finding is added."""
    if not isinstance(facts, dict):
        return None
    settings = facts.get("settings")
    if not isinstance(settings, dict) or name not in settings:
        findings.append(Finding(check, "", "", RUN_FACTS, f"settings.{name} is missing from run_facts.json; "
                                                          f"the rule that reads it cannot be applied"))
        return None
    value = settings[name]
    kinds = int if whole else (int, float)
    if isinstance(value, bool) or not isinstance(value, kinds) or (isinstance(value, float)
                                                                   and not math.isfinite(value)):
        expected = "a whole number" if whole else "a number"
        findings.append(Finding(check, "", "", RUN_FACTS, f"settings.{name} is {value!r}; expected {expected}"))
        return None
    return value


def _bool_setting(facts, name: str, check: str, findings: list):
    """settings[name] of run_facts.json, a JSON boolean (true or false; a number or text is not one); None
    when it cannot be had, a missing or malformed value being a finding as in _setting."""
    if not isinstance(facts, dict):
        return None
    settings = facts.get("settings")
    if not isinstance(settings, dict) or name not in settings:
        findings.append(Finding(check, "", "", RUN_FACTS, f"settings.{name} is missing from run_facts.json; "
                                                          f"the rule that reads it cannot be applied"))
        return None
    value = settings[name]
    if not isinstance(value, bool):
        findings.append(Finding(check, "", "", RUN_FACTS, f"settings.{name} is {value!r}; expected true or false"))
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


def _check_profile(facts, profile: str, findings: list) -> None:
    """The profile matches the release: a release with converted_from in run_facts.json is checked with the
    converted profile, and one without it with the engine profile; trip_step is one the profile takes
    (PROFILE_TRIP_STEPS), so an engine release relabelled "converted" cannot drop the plain-step rules."""
    if not isinstance(facts, dict):
        return  # run_facts.json is unreadable: already a check-1 finding
    if profile == ENGINE and CONVERTED_FROM in facts:
        findings.append(Finding("1", "", "", RUN_FACTS, f"run_facts.json has {CONVERTED_FROM}, so this is a "
                                                        f"converted release; check it with profile 'converted'"))
    elif profile != ENGINE and CONVERTED_FROM not in facts:
        findings.append(Finding("1", "", "", RUN_FACTS, f"run_facts.json has no {CONVERTED_FROM}, so this is not "
                                                        f"a converted release; check it with profile 'engine'"))
    allowed = PROFILE_TRIP_STEPS[profile]
    trip_step = facts.get("trip_step")
    if trip_step not in allowed:
        findings.append(Finding("1", "", "", RUN_FACTS, f"trip_step is {trip_step!r}; the {profile} profile takes "
                                                        f"{' or '.join(map(repr, allowed))}"))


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
    trip_step is routed. An unknown trip_step is reported by _check_profile."""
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
    if trip_step in TRIP_STEPS_WITHOUT_OFFERS and "offers" in files:
        findings.append(Finding("1", "offers", "", "offers",
                                f"an offers folder is present, but trip_step is {trip_step!r}; "
                                f"offers come with the {TRIP_STEP_WITH_OFFERS!r} step only"))


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


_IO_REPARSE_TAG_MOUNT_POINT = 0xA0000003  # a Windows junction's reparse tag (stat names it on Windows only)


def _is_link(path: Path) -> bool:
    """A symbolic link, or a Windows junction, for which os.path.islink is False: os.path.isjunction where it
    exists (Python 3.12+), else the mount-point reparse tag of its lstat (Windows, Python 3.8+)."""
    if os.path.islink(path):
        return True
    isjunction = getattr(os.path, "isjunction", None)
    if isjunction is not None:
        return isjunction(path)
    try:
        return getattr(os.lstat(path), "st_reparse_tag", 0) == _IO_REPARSE_TAG_MOUNT_POINT
    except OSError:
        return False


def _refuse_links(release_dir: Path) -> list[Finding]:
    """The check-1 findings that stop a release from being read at all: the release folder cannot be listed
    (its links cannot be seen, while the later reads open run_facts.json, the table folders and the manifest by
    name), or it holds symbolic links or junctions (_links_in). Empty when the release may be read."""
    try:
        os.listdir(release_dir)
    except OSError as exc:
        return [Finding("1", "", "", "", f"the release folder cannot be listed, so it cannot be checked for "
                                         f"symbolic links: {exc}; later checks skipped")]
    return [Finding("1", "", "", rel, "is a symbolic link or junction; a release holds none, so later checks are "
                                      "skipped") for rel in _links_in(release_dir)]


def _links_in(release_dir: Path) -> list[str]:
    """The release-relative paths of every symbolic link or junction inside the release, to a file or a folder,
    broken or not, sorted. A linked folder is listed by os.walk and pruned from it before it is entered, so each
    link is seen once and nothing outside is walked. A folder below the release folder that cannot be listed is
    passed over here (the manifest's walk reports it under check 1): every later read lists such a folder before
    it opens what is in it, so none reaches a link there. Only the release folder's own entries are opened by
    name, so _refuse_links refuses a release folder that cannot be listed. The scan runs once, before the reads;
    a link made between the two is not seen (a release is a finished folder, not one being written). The
    release folder itself may be a link."""
    links = []
    for folder, dirs, names in os.walk(release_dir, onerror=lambda exc: None):
        found = [n for n in dirs + names if _is_link(Path(folder) / n)]
        dirs[:] = [n for n in dirs if n not in found]
        links += [(Path(folder) / n).relative_to(release_dir).as_posix() for n in found]
    return sorted(links)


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
    """The row rules of check 1 on one parsed file: codes, person_id range, gcode, age_class, the 0/1 flags
    and anchor_gcode of persons, key order."""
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
        if table == "persons":
            for name in PERSON_FLAGS:
                value = getattr(row, name)
                if value is not None and value not in FLAGS:  # empty where the schema allows it: skipped
                    bad(_key_text(row), f"{name} {value} is not 0 or 1")
            if row.anchor_type is None:
                if row.anchor_gcode is not None:
                    bad(_key_text(row), f"anchor_gcode {row.anchor_gcode!r} is filled, though anchor_type is empty")
            elif row.anchor_gcode is None:
                bad(_key_text(row), f"anchor_gcode is empty, though anchor_type is {row.anchor_type!r}")
            elif not _GCODE.fullmatch(row.anchor_gcode):
                bad(_key_text(row), f"anchor_gcode {row.anchor_gcode!r} is not a 5-digit municipality code")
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


def _check_days(city: str, data: dict, profile: str, trip_step, max_time_s, road_routes_used, speed_bounds,
                findings: list) -> None:
    """Check 4 for every listed person with at least one stay (check 3 reports a person with none).

    Rows are indexed by their seq, never by position, so a day that already broke checks 2 or 3 is still
    read without raising. max_time_s is None when the setting is missing (already a finding): the upper
    time bound is then not applied. trip_step is run_facts.json's (None when it cannot be read); the leg
    shape of a bus trip depends on it. road_routes_used is settings.road_routes_used of a plain release,
    None where it is not read or cannot be had (see _check_route_m). speed_bounds is the plain step's
    settings.max_speed_mps (see _bound_settings), None where the rule is not applied.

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
            elif profile != ENGINE and trip.fallback != 0:
                bad("trips", _key_text(trip), f"fallback {trip.fallback} in a converted release; spec 7.3 has "
                                              f"fallback 0 on every converted trip")
            elif trip.fallback == 1:
                _check_fallback_goes_home(trip, stay_at, bad)
            if profile == ENGINE:
                _check_legs(trip, legs.get(trip.seq, []), stay_at, trip_step, bad)
                _check_leg_speeds(trip, legs.get(trip.seq, []), speed_bounds, bad)
                _check_offers(trip, offers.get(trip.seq, []), max_time_s, bad)
                _check_route_m(trip, road_routes_used, bad)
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
    pass midnight, and a trip arriving after midnight reaches a home stay; every time lies in 0 ..
    max_time_s."""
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
        # Spec 6.2: only the trip home keeps an arrival after midnight (a fallback trip is a trip home, 6.1).
        if trip.arr_s > DAY_S and after is not None and after.purpose != HOME_PURPOSE:
            bad("trips", key, f"arr_s {trip.arr_s} is after {DAY_S}, but the trip reaches stay {after.seq} of "
                              f"purpose {after.purpose}; only the trip home (purpose {HOME_PURPOSE}) may arrive "
                              f"after midnight")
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


def _check_fallback_goes_home(trip, stay_at: dict, bad) -> None:
    """Engine profile: fallback 1 only on a trip home, one whose to_seq stay has place_kind home (spec 4.2,
    trips.fallback; 6.1, "a trip home does not fail"). A to_seq that names no stay is reported elsewhere."""
    end = stay_at.get(trip.to_seq)
    if end is not None and not _is_home(end):
        bad("trips", _key_text(trip), f"fallback 1 on a trip to stay {end.seq} of place_kind {end.place_kind!r}; "
                                      f"only a trip home (place_kind 'home') can be a fallback")


def _check_legs(trip, legs: list, stay_at: dict, trip_step, bad) -> None:
    """The trip's legs (sorted by leg_seq) number n_legs, chain in time and space from the from_seq stay's
    point to the to_seq stay's point, and fit the trip's main mode (a rail or bus trip: _check_transit_shape).
    A fallback trip (fallback 1) has exactly one leg, of its own mode, whatever the mode (spec 6.1); the main-mode
    rules are then not run, so a fault gives one finding."""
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
        elif leg.arr_s == leg.dep_s and (leg.from_lon, leg.from_lat) != (leg.to_lon, leg.to_lat):
            bad("legs", _key_text(leg), f"the leg takes no time (dep_s = arr_s = {leg.dep_s}) between two points, "
                                        f"({leg.from_lon}, {leg.from_lat}) and ({leg.to_lon}, {leg.to_lat}); a leg "
                                        f"may take no time only where its two points are the same")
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
    if trip.fallback == 1:  # spec 6.1; the mode rules below would only repeat the finding
        if modes != [trip.mode]:
            bad("trips", key, f"a fallback trip has exactly one leg, of its own mode {trip.mode} (spec 6.1); its "
                              f"legs have modes {modes}")
    elif trip.mode in ONE_LEG_MODES and modes != [trip.mode]:
        bad("trips", key, f"a trip of mode {trip.mode} has exactly one leg, of that mode; its legs have "
                          f"modes {modes}")
    elif trip.mode in TRANSIT_MODES and trip.mode not in modes:
        bad("trips", key, f"a trip of mode {trip.mode} has at least one leg of that mode; its legs have "
                          f"modes {modes}")
    elif trip.mode in TRANSIT_MODES:
        _check_transit_shape(trip, modes, trip_step, bad)


def _check_transit_shape(trip, modes: list, trip_step, bad) -> None:
    """A rail or bus trip with a leg of its own mode has access, main and egress legs (spec 4.2, Legs): at least
    three legs, the first and the last not of the trip's mode (a car leg to the station is one such). One leg of
    its own mode is allowed instead on a bus or community bus trip of the plain step (no stops until
    enhancement 7). A fallback trip never reaches here: _check_legs holds it to exactly one leg of its own mode
    (spec 6.1). A trip_step that is neither plain nor routed (check 1 says so) gets no plain-step allowance."""
    one_leg_allowed = trip.mode in BUS_MODES and trip_step == PLAIN_STEP
    if one_leg_allowed and modes == [trip.mode]:
        return
    breaks = []
    if len(modes) < 3:
        breaks.append(f"it has {len(modes)} legs, fewer than three")
    if modes[0] == trip.mode:
        breaks.append(f"its first leg is of mode {trip.mode}")
    if modes[-1] == trip.mode:
        breaks.append(f"its last leg is of mode {trip.mode}")
    if breaks:
        allowance = (f", or one leg of mode {trip.mode}" if one_leg_allowed else "")
        bad("trips", _key_text(trip), f"a trip of mode {trip.mode} has an access leg, legs of mode {trip.mode} "
                                      f"and an egress leg (at least three, the first and last of another mode)"
                                      f"{allowance}; its legs have modes {modes}: {'; '.join(breaks)}")


def _check_offers(trip, offers: list, max_time_s, bad) -> None:
    """A trip's offers rows (sorted by option): none for a fallback trip; otherwise options 1..k and exactly
    one chosen, with the trip's mode and car_role. Every row follows the offer rules of spec 4.2: chosen
    0/1, mode a main mode (never 6), car_role filled exactly on car, fare and n_stations filled exactly on
    train, bus and community bus; time_s in 0 .. settings.max_time_s (spec 4.4 item 4: the bound applies to
    every row; with max_time_s None, already a finding, only the lower bound)."""
    if not offers:
        return
    key = _key_text(trip)
    for offer in offers:
        offer_key = _key_text(offer)
        if offer.time_s < 0 or (max_time_s is not None and offer.time_s > max_time_s):
            bad("offers", offer_key, f"time_s {offer.time_s} is outside 0 .. settings.max_time_s ({max_time_s})")
        if offer.chosen not in FLAGS:
            bad("offers", offer_key, f"chosen {offer.chosen} is not 0 or 1")
        if offer.mode not in MAIN_MODES:
            bad("offers", offer_key, f"mode {offer.mode} is not a main mode {MAIN_MODES}; an option is written "
                                     f"with its own main mode, never as 6 (mix)")
            continue  # the car_role and fare rules read the mode: one finding for one fault
        if (offer.car_role is not None) != (offer.mode == CAR):
            bad("offers", offer_key, f"car_role {offer.car_role!r} on an option of mode {offer.mode}; car_role is "
                                     f"filled exactly when the mode is {CAR} (car)")
        transit = offer.mode in TRANSIT_MODES
        if (offer.fare is not None, offer.n_stations is not None) != (transit, transit):
            bad("offers", offer_key, f"fare {offer.fare!r} and n_stations {offer.n_stations!r} on an option of "
                                     f"mode {offer.mode}; both are filled exactly when the mode is one of "
                                     f"{TRANSIT_MODES} (train, bus, community bus)")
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


def _check_route_m(trip, road_routes_used, bad) -> None:
    """route_m is empty on a rail or bus trip and on a fallback trip; in a plain release it is empty on every
    trip unless settings.road_routes_used is true (spec 4.2, Distances: until enhancement 8 is in).
    road_routes_used is None in a routed release, where it is not read, and where the setting is missing or
    malformed (a check-5 finding): the plain-release rule is then not applied. One finding per trip: the
    rail-or-bus and fallback rules speak first. No bound on a filled route_m yet (stage S3)."""
    key = _key_text(trip)
    if trip.route_m is not None:
        if trip.mode in TRANSIT_MODES:
            bad("trips", key, f"route_m {trip.route_m} on a trip of mode {trip.mode}; a rail or bus trip "
                              f"uses no road route")
        elif trip.fallback == 1:
            bad("trips", key, f"route_m {trip.route_m} on a fallback trip; it uses no road route")
        elif road_routes_used is False:
            bad("trips", key, f"route_m {trip.route_m} in a plain release whose settings.{ROAD_ROUTES_SETTING} "
                              f"is false; route_m is empty until road routes are used")


def _check_leg_speeds(trip, legs: list, speed_bounds, bad) -> None:
    """Plain release: no leg of a trip that is not a fallback is faster than its mode's bound,
    settings.max_speed_mps (metres per second). The leg's speed is its straight distance over arr_s - dep_s + 1
    seconds, so the rule is the multiplication distance > bound * seconds, never a division. A leg that takes
    no time or runs back in time is skipped: the leg rules of _check_legs already report it. A rail leg timed under its chord is a rail leg faster than the
    engine's trains, so the mode-4 bound is the rail check. A mode with no bound (community bus) is a finding.
    speed_bounds is None where the setting is missing or malformed (already a check-5 finding), and a mode
    whose own value is malformed is skipped; no tolerance is added."""
    if speed_bounds is None or trip.fallback == 1:
        return
    for leg in legs:
        key = _key_text(leg)
        if leg.mode not in SPEED_BOUND_MODES:
            bad("legs", key, f"mode {leg.mode} has no speed bound in settings.{MAX_SPEED_SETTING}; a plain "
                             f"release holds a leg to the bound of its mode")
            continue
        bound = speed_bounds.get(leg.mode)
        if bound is None or leg.arr_s <= leg.dep_s:
            continue  # a malformed bound (check 5), or a leg that takes no time or runs back in time (said above)
        try:
            distance = tables_distance.straight_m(leg.from_lon, leg.from_lat, leg.to_lon, leg.to_lat)
        except (ValueError, OverflowError) as exc:  # points far outside lon/lat range; never raise
            bad("legs", key, f"the leg's speed cannot be computed between ({leg.from_lon}, {leg.from_lat}) and "
                             f"({leg.to_lon}, {leg.to_lat}): {exc}")
            continue
        seconds = leg.arr_s - leg.dep_s + 1
        if distance > bound * seconds:
            bad("legs", key, f"mode {leg.mode} leg covers {distance:.1f} m in {seconds} s "
                             f"({distance / seconds:.4f} m/s), above the bound {bound} m/s of "
                             f"settings.{MAX_SPEED_SETTING}.{leg.mode}")


# ---- check 5: modes and the hard limits of spec 6.2 ----------------------------------------------------

def _limit_settings(facts, findings: list) -> dict:
    """The settings check 5 reads, by name; a value is None where the setting is missing or malformed
    (already a check-5 finding), and the rule that reads it is then not applied."""
    limits = {name: _setting(facts, name, "5", findings, whole)
              for name, whole in LIMIT_SETTINGS.items()}
    plain = isinstance(facts, dict) and facts.get("trip_step") == PLAIN_STEP
    limits[TRAIN_START_SETTING] = _setting(facts, TRAIN_START_SETTING, "5", findings) if plain else None
    limits[ROAD_ROUTES_SETTING] = _bool_setting(facts, ROAD_ROUTES_SETTING, "5", findings) if plain else None
    return limits


def _bound_settings(facts, findings: list) -> tuple:
    """(max_age, speed_bounds) of a plain release (spec D1: settings.max_age, a whole number of 0 or more, and
    settings.max_speed_mps, an object with "1" to "5", each a positive finite number); (None, None) on any
    other step, which is not held to the bounds. A missing or malformed setting is one check-5 finding (one per
    mode for a bad entry of max_speed_mps), and the rule that reads it is then not applied: max_age None, or
    speed_bounds None (whole object) or None for that mode."""
    if not isinstance(facts, dict) or facts.get("trip_step") != PLAIN_STEP:
        return None, None
    max_age = _setting(facts, MAX_AGE_SETTING, "5", findings)
    if max_age is not None and max_age < 0:
        findings.append(Finding("5", "", "", RUN_FACTS, f"settings.{MAX_AGE_SETTING} is {max_age!r}; expected a "
                                                        f"whole number of 0 or more"))
        max_age = None
    settings = facts.get("settings")
    if not isinstance(settings, dict) or MAX_SPEED_SETTING not in settings:
        findings.append(Finding("5", "", "", RUN_FACTS, f"settings.{MAX_SPEED_SETTING} is missing from "
                                                        f"run_facts.json; the rule that reads it cannot be applied"))
        return max_age, None
    table = settings[MAX_SPEED_SETTING]
    if not isinstance(table, dict):
        findings.append(Finding("5", "", "", RUN_FACTS, f"settings.{MAX_SPEED_SETTING} is {table!r}; expected an "
                                                        f"object with a number for each mode 1 to 5"))
        return max_age, None
    speed_bounds = {}
    for mode in SPEED_BOUND_MODES:
        value = table.get(str(mode))
        if value is None and str(mode) not in table:
            findings.append(Finding("5", "", "", RUN_FACTS, f"settings.{MAX_SPEED_SETTING}.{mode} is missing from "
                                                            f"run_facts.json; the rule that reads it cannot be "
                                                            f"applied"))
            speed_bounds[mode] = None
        elif (isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value)
                or value <= 0):
            findings.append(Finding("5", "", "", RUN_FACTS, f"settings.{MAX_SPEED_SETTING}.{mode} is {value!r}; "
                                                            f"expected a positive finite number"))
            speed_bounds[mode] = None
        else:
            speed_bounds[mode] = value
    return max_age, speed_bounds


def _check_ages(city: str, data: dict, max_age, findings: list) -> None:
    """Plain release, check 1: no person is older than settings.max_age. max_age is None where it is not read
    or cannot be had (a check-5 finding), and the rule is then not applied."""
    if max_age is None:
        return
    for person in data["persons"]:
        if person.age is not None and person.age > max_age:
            findings.append(Finding("1", "persons", city, _key_text(person),
                                    f"age {person.age} is above settings.{MAX_AGE_SETTING} {max_age}"))


def _vehicle(mode, car_role):
    """The person's own vehicle a trip or leg uses: 'bicycle', 'driver' or 'motorbike'; None for any other
    mode, and for a ride as passenger, which is not the person's vehicle."""
    if mode == BICYCLE:
        return "bicycle"
    if mode == CAR and car_role in ("driver", "motorbike"):
        return car_role
    return None


def _is_home(stay) -> bool:
    return stay is not None and stay.place_kind == "home"


def _home_side(trip, legs: list, stay_at: dict):
    """The positions in legs of the home-side legs of a rail or bus trip: those before its first leg of the
    trip's own mode when it leaves a home stay, and those after its last such leg when it reaches one. An
    empty set for a trip of another mode; None when a rail or bus trip has no leg of its own mode (check 4
    says so), as its sides cannot be told."""
    if trip.mode not in TRANSIT_MODES:
        return set()
    own = [i for i, leg in enumerate(legs) if leg.mode == trip.mode]
    if not own:
        return None
    side = set()
    if _is_home(stay_at.get(trip.from_seq)):
        side.update(range(own[0]))
    if _is_home(stay_at.get(trip.to_seq)):
        side.update(range(own[-1] + 1, len(legs)))
    return side


def _check_modes(city: str, data: dict, limits: dict, findings: list) -> None:
    """Check 5 for every listed person: mode sets and car_role filling on every trip and leg; the hard
    limits of spec 6.2 on every trip that is not a fallback (fallback = 1) and on its legs."""
    def bad(table, key, message):
        findings.append(Finding("5", table, city, key, message))

    households = {h.household_id: h for h in data["households"]}
    of_person = {table: defaultdict(list) for table in ("stays", "trips", "legs")}
    for table, groups in of_person.items():
        for row in data[table]:
            groups[row.person_id].append(row)
    for person in data["persons"]:
        trips = sorted(of_person["trips"].get(person.person_id, []), key=lambda trip: trip.seq)
        stay_at = {stay.seq: stay for stay in of_person["stays"].get(person.person_id, [])}
        legs = defaultdict(list)
        for leg in sorted(of_person["legs"].get(person.person_id, []), key=lambda leg: leg.leg_seq):
            legs[leg.trip_seq].append(leg)
        home = households.get(person.household_id)
        for trip in trips:
            _check_mode_sets(trip, legs.get(trip.seq, []), bad)
            if trip.fallback != 1:
                _check_trip_limits(trip, legs.get(trip.seq, []), stay_at, person, home, limits, bad)
        _check_rounds(person.person_id, trips, legs, stay_at, bad)


def _check_mode_sets(trip, legs: list, bad) -> None:
    """Main and leg modes are in MAIN_MODES; car_role is filled exactly on car; a car trip's leg of mode car
    carries the trip's car_role. These hold on a fallback trip too."""
    key = _key_text(trip)
    if trip.mode not in MAIN_MODES:
        bad("trips", key, f"mode {trip.mode} is not a main mode of an engine release {MAIN_MODES}")
    if (trip.car_role is not None) != (trip.mode == CAR):
        bad("trips", key, f"car_role {trip.car_role!r} on a trip of mode {trip.mode}; car_role is filled "
                          f"exactly when the mode is {CAR} (car)")
    for leg in legs:
        leg_key = _key_text(leg)
        if leg.mode not in MAIN_MODES:
            bad("legs", leg_key, f"mode {leg.mode} is not a mode of an engine release {MAIN_MODES}")
        if (leg.car_role is not None) != (leg.mode == CAR):
            bad("legs", leg_key, f"car_role {leg.car_role!r} on a leg of mode {leg.mode}; car_role is filled "
                                 f"exactly when the mode is {CAR} (car)")
        if trip.mode == CAR and leg.mode == CAR and leg.car_role != trip.car_role:
            bad("legs", leg_key, f"car_role {leg.car_role!r} on the leg of a car trip whose car_role is "
                                 f"{trip.car_role!r}; the leg carries the trip's")


def _check_converted_modes(city: str, data: dict, findings: list) -> None:
    """Check 5 under the converted profile (spec 7.3): the mode sets only. A trip's main mode is in
    CONVERTED_MAIN_MODES (6 allowed); a leg's mode is in MAIN_MODES, or 6 when its trip's mode is 6: a
    converted trip's one leg holds the old row, so a mix row gives a mix leg. A leg of mode 6 under a trip
    of another mode, or of no listed trip, is a finding. No car_role rule (the converted schema leaves
    car_role empty), no limit and no round."""
    def bad(table, key, message):
        findings.append(Finding("5", table, city, key, message))

    trip_mode = {}
    for trip in data["trips"]:
        trip_mode[(trip.person_id, trip.seq)] = trip.mode
        if trip.mode not in CONVERTED_MAIN_MODES:
            bad("trips", _key_text(trip), f"mode {trip.mode} is not a main mode of a converted release "
                                          f"{CONVERTED_MAIN_MODES}")
    for leg in data["legs"]:
        mix_under_mix = leg.mode == MIX and trip_mode.get((leg.person_id, leg.trip_seq)) == MIX
        if leg.mode not in MAIN_MODES and not mix_under_mix:
            bad("legs", _key_text(leg), f"mode {leg.mode} is not a leg mode of a converted release {MAIN_MODES}; "
                                        f"6 (mix) is allowed on a leg only under a trip of mode 6")


def _role_breaches(mode, car_role, person, home, limits: dict) -> list:
    """What breaks the limits of driver, passenger, motorbike and bicycle for one trip or leg, wherever the leg
    lies (spec 4.4 item 5)."""
    out = []
    driving_age, motorbike_age, cycling_age = (limits["driving_age"], limits["motorbike_age"],
                                               limits["cycling_age"])
    if mode == CAR and car_role == "driver":
        if person.car_access != 1:
            out.append(f"car as driver, but the person's car_access is {person.car_access}")
        if driving_age is not None and person.age < driving_age:
            out.append(f"car as driver at age {person.age}, below settings.driving_age {driving_age}")
    if mode == CAR and car_role == "passenger" and home is not None:
        others = home.car_members - person.car_access
        if others < 1:
            out.append(f"car as passenger, but no other member of household {home.household_id} has a car "
                       f"(car_members {home.car_members}, the person's own car_access {person.car_access})")
    if mode == CAR and car_role == "motorbike" and motorbike_age is not None and person.age < motorbike_age:
        out.append(f"motorbike at age {person.age}, below settings.motorbike_age {motorbike_age}")
    if mode == BICYCLE and cycling_age is not None and person.age < cycling_age:
        out.append(f"bicycle at age {person.age}, below settings.cycling_age {cycling_age}")
    return out


def _check_trip_limits(trip, legs: list, stay_at: dict, person, home, limits: dict, bad) -> None:
    """The hard limits on one trip that is not a fallback, and on every one of its legs; on a rail or bus trip,
    no own vehicle at the far end (a ride as passenger there is held to the household's limit like any other)."""
    key = _key_text(trip)
    for message in _role_breaches(trip.mode, trip.car_role, person, home, limits):
        bad("trips", key, message)
    max_walk_m = limits["max_walk_m"]
    if trip.mode == WALK and max_walk_m is not None and not trip.straight_m <= max_walk_m:
        bad("trips", key, f"a walk of straight_m {trip.straight_m}, over settings.max_walk_m {max_walk_m}")
    train_start = limits[TRAIN_START_SETTING]
    if trip.mode == TRAIN and train_start is not None and trip.dep_s < train_start:
        bad("trips", key, f"rail departing at {trip.dep_s}, before settings.{TRAIN_START_SETTING} "
                          f"{train_start}, on the plain step")
    home_side = _home_side(trip, legs, stay_at)
    for i, leg in enumerate(legs):
        far = home_side is not None and trip.mode in TRANSIT_MODES and leg.mode != trip.mode \
            and i not in home_side
        for message in _role_breaches(leg.mode, leg.car_role, person, home, limits):
            bad("legs", _key_text(leg), message)
        vehicle = _vehicle(leg.mode, leg.car_role)
        if far and vehicle is not None:
            bad("legs", _key_text(leg), f"own vehicle ({vehicle}) at the far end of a trip of mode {trip.mode}; "
                                        f"a person's own vehicle is on the home side only")


def _check_rounds(person_id: int, trips: list, legs: dict, stay_at: dict, bad) -> None:
    """A vehicle stays with its person. A round is the trips from one home stay to the next, as the engine
    keeps it: any stay with place_kind home ends the round, whether a trip reaches it or it follows another
    stay at the same point, and the next trip starts a new round even when it leaves a stay of another kind
    at that point. Fallback trips are left out of a round. A round that uses an own vehicle as main mode uses
    it on every trip; a vehicle taken to the home station on the round's first trip comes back from it on the
    last, when a home stay ends the round and its last trip is not a fallback."""
    home_seqs = [seq for seq, stay in stay_at.items() if _is_home(stay)]  # not every number up to a bad seq
    rounds = []
    previous = None
    for trip in trips:  # sorted by seq
        # The stays from where the previous trip arrived to where this one leaves follow each other with no
        # trip between them, at one point (check 4): a home stay among them ends the round.
        if previous is None or _is_home(stay_at.get(trip.from_seq)) or any(
                previous.to_seq <= seq < trip.from_seq for seq in home_seqs):
            rounds.append([])
        rounds[-1].append(trip)
        previous = trip
    for number, members in enumerate(rounds):
        kept = [trip for trip in members if trip.fallback != 1]
        if not kept:
            continue
        seqs = ", ".join(str(trip.seq) for trip in kept)
        vehicles = {_vehicle(trip.mode, trip.car_role) for trip in kept}
        if len(vehicles) > 1 and vehicles - {None}:
            used = sorted(vehicle for vehicle in vehicles if vehicle is not None)
            bad("trips", str(person_id), f"the round of trips {seqs} uses {', '.join(used)} on some trips only; "
                                         f"an own vehicle taken from home is used on every trip of the round")
        first, last = kept[0], kept[-1]
        # A home stay ends every round but the day's last (it is what starts the next one), and the last one
        # when it comes at or after where the round's last trip arrives. The engine brings a parked vehicle
        # back only on a trip that reaches home, so one left at the station shows here too.
        ends_at_home = number < len(rounds) - 1 or any(seq >= members[-1].to_seq for seq in home_seqs)
        if members[-1].fallback == 1 or not ends_at_home:
            continue  # a fallback trip home, or the round does not end at home: not tested
        out_side = _home_side(first, legs.get(first.seq, []), stay_at)
        back_side = _home_side(last, legs.get(last.seq, []), stay_at)
        if out_side is None or back_side is None:
            continue  # a rail or bus trip with no leg of its own mode: check 4 says so
        out = {_vehicle(leg.mode, leg.car_role) for i, leg in enumerate(legs.get(first.seq, []))
               if i in out_side} - {None}
        back = {_vehicle(leg.mode, leg.car_role) for i, leg in enumerate(legs.get(last.seq, []))
                if i in back_side} - {None}
        if out != back:
            bad("trips", str(person_id), f"the round of trips {seqs} takes {sorted(out) or 'no own vehicle'} to "
                                         f"the home station and brings {sorted(back) or 'no own vehicle'} "
                                         f"back from it; a vehicle left there is the one that brings the "
                                         f"person home")


# ---- check 6: failure counts and rail-and-bus trips ----------------------------------------------------

def _is_count(value) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _is_tally(value) -> bool:
    """A whole number of 0 or more: what a failure count and a limit are."""
    return _is_count(value) and value >= 0


def _limit_rates(facts) -> dict:
    """run_facts.json's limit_rates_per_100k when it is a JSON object, else {} (absent in a release built before
    rates existed; a value that is not an object is check 6's finding, made by _check_failure_counts)."""
    rates = facts.get("limit_rates_per_100k") if isinstance(facts, dict) else None
    return rates if isinstance(rates, dict) else {}


def _check_failure_counts(facts, cities, findings: list) -> None:
    """Every city with a persons file (cities) has counts.<city>.failures, a JSON object; every failure count
    and every limit of limits is a whole number of 0 or more; every count is at most its limit; a reason
    with no limit is a finding. A reason may carry a rate in limit_rates_per_100k (absent in a release built
    before rates existed, which is no finding): a whole number of 0 or more, with a limit (its floor) in
    limits; the count then passes when it is at most the larger of the floor and rate x the city's
    counts.<city>.kept_persons / 100000, compared in whole numbers (over when count > floor and
    count x 100000 > rate x kept_persons). kept_persons itself is held to the persons file by
    _check_kept_persons."""
    def bad(city, key, message):
        findings.append(Finding("6", "", city, key, message))

    if not isinstance(facts, dict):
        return  # run_facts.json is unreadable: already a check-1 finding
    counts, limits = facts.get("counts"), facts.get("limits")
    if not isinstance(counts, dict) or not isinstance(limits, dict):
        bad("", RUN_FACTS, f"counts is {counts!r} and limits is {limits!r}; both must be JSON objects")
        return
    rates = facts.get("limit_rates_per_100k", {})
    if not isinstance(rates, dict):
        bad("", "limit_rates_per_100k", f"limit_rates_per_100k is {rates!r}; expected a JSON object")
        rates = {}
    for reason, limit in sorted(limits.items()):
        if not _is_tally(limit):
            bad("", reason, f"limit {limit!r} of reason {reason!r} is not a whole number of 0 or more")
    for reason, rate in sorted(rates.items()):
        if not _is_tally(rate):
            bad("", reason, f"rate {rate!r} of reason {reason!r} is not a whole number of 0 or more")
        if reason not in limits:
            bad("", reason, f"reason {reason!r} has a rate in limit_rates_per_100k but no floor in limits; "
                            f"a rate needs its floor")
    for city in sorted(set(counts) | set(cities)):
        entry = counts.get(city)
        failures = entry.get("failures") if isinstance(entry, dict) else None
        if not isinstance(failures, dict):
            bad(city, RUN_FACTS, f"counts.{city}.failures is {failures!r}; expected a JSON object (every city "
                                 f"with a persons file has its failure counts)")
            continue
        persons = entry.get("kept_persons")
        for reason, count in sorted(failures.items()):
            if not _is_tally(count):
                bad(city, reason, f"count {count!r} of reason {reason!r} is not a whole number of 0 or more")
            elif reason not in limits:
                bad(city, reason, f"{count} failures of reason {reason!r}, which has no limit in limits")
            elif not _is_tally(limits[reason]) or count <= limits[reason]:
                continue
            elif (reason in rates and _is_tally(rates[reason]) and _is_tally(persons) and city in cities):
                # The rate is used only with a kept_persons that a persons file can vouch for.
                if count * 100000 > rates[reason] * persons:
                    bad(city, reason, f"{count} failures of reason {reason!r}, over its effective limit "
                                      f"{max(limits[reason], rates[reason] * persons // 100000)}: floor "
                                      f"{limits[reason]}, rate {rates[reason]} per 100000, {persons} kept persons")
            else:
                # No rate, or one that cannot be used (invalid, or no usable kept_persons, or no persons file):
                # the floor alone judges the count, whatever else is reported about the rate.
                bad(city, reason, f"{count} failures of reason {reason!r}, over its limit {limits[reason]}")
        if rates and city not in cities and any(r in rates for r in failures):
            bad(city, "kept_persons", f"counts.{city} has no persons file, so a rate in limit_rates_per_100k "
                                      f"cannot be taken against its kept_persons; the floor alone applies")


def _check_kept_persons(city: str, data: dict, facts, rates: dict, findings: list) -> None:
    """When a reason has a rate, counts.<city>.kept_persons (what the rate is taken against) is a whole number
    of 0 or more equal to the rows of the city's persons file. With no rate in the release it is not read."""
    if not rates:
        return
    counts = facts.get("counts") if isinstance(facts, dict) else None
    entry = counts.get(city) if isinstance(counts, dict) else None
    kept = entry.get("kept_persons") if isinstance(entry, dict) else None
    rows = len(data["persons"])
    if not _is_tally(kept) or kept != rows:
        findings.append(Finding("6", "persons", city, "kept_persons",
                                f"counts.{city}.kept_persons is {kept!r}; a rate in limit_rates_per_100k reads it, "
                                f"so it must be the {rows} rows of the city's persons file"))


def _check_transit_trips(city: str, data: dict, facts, findings: list) -> None:
    """In a plain or a routed release, a city with trips has some of rail, bus or community bus, unless
    zero_transit_reasons names why not."""
    if not isinstance(facts, dict) or facts.get("trip_step") not in (PLAIN_STEP, TRIP_STEP_WITH_OFFERS):
        return
    if not data["trips"] or any(trip.mode in TRANSIT_MODES for trip in data["trips"]):
        return
    reasons = facts.get("zero_transit_reasons")
    reason = reasons.get(city) if isinstance(reasons, dict) else None
    if not (isinstance(reason, str) and reason != ""):
        findings.append(Finding("6", "trips", city, "", f"{len(data['trips'])} trips, none of mode "
                                                        f"{', '.join(map(str, TRANSIT_MODES))}, and "
                                                        f"zero_transit_reasons names no reason for the city"))


# ---- check 7: weights ------------------------------------------------------------------------------------

def _population_groups(facts, findings: list):
    """run_facts.json's population as {(gcode, labor): entry}; None when it cannot be had (a finding)."""
    def bad(key, message):
        findings.append(Finding("7", "", "", key, message))

    if not isinstance(facts, dict):
        return None  # run_facts.json is unreadable: already a check-1 finding
    population = facts.get("population")
    if not isinstance(population, list):
        bad(RUN_FACTS, f"population is {population!r}; expected a list of groups")
        return None
    groups = {}
    for number, entry in enumerate(population):
        key = f"{RUN_FACTS} population[{number}]"
        # population and kept below 2^53, as person_id: a JSON number above it is not read exactly by every
        # tool, and population / kept stays a float the weight rule can compare.
        if not (isinstance(entry, dict) and isinstance(entry.get("gcode"), str) and _is_count(entry.get("labor"))
                and all(_is_count(entry.get(name)) and 0 <= entry[name] < PERSON_ID_LIMIT
                        for name in ("population", "kept"))
                and isinstance(entry.get("simulated"), bool)):
            bad(key, f"{entry!r} is not a group: expected gcode (text), labor (a whole number), population and "
                     f"kept (whole numbers in 0 .. 2^53 - 1) and simulated (true or false)")
            continue
        group = (entry["gcode"], entry["labor"])
        if group in groups:
            bad(key, f"group gcode {group[0]} labor {group[1]} is listed twice")
            continue
        groups[group] = entry
    return groups


def _check_weights(city: str, data: dict, groups, findings: list) -> None:
    """For every simulated group of this city with a population: at least one person kept, as many persons
    rows as kept, and every weight population / kept within one part in a million. A person of a group
    missing from population, not simulated, or of population 0 is a finding."""
    def bad(table, key, message):
        findings.append(Finding("7", table, city, key, message))

    if groups is None:
        return
    rows = Counter()
    for person in data["persons"]:
        entry = groups.get((city, person.labor))
        # Spec 4.4 item 7: a simulated group has at least one person in the population, so a group of
        # population 0 is not simulated whatever its flag says, and no one can be kept from it.
        if entry is None or not entry["simulated"] or entry["population"] <= 0:
            why = ("is not in run_facts.json's population" if entry is None
                   else "is not simulated" if not entry["simulated"]
                   else "has population 0, so no one can be kept from it")
            bad("persons", _key_text(person), f"the person's group (gcode {city}, labor {person.labor}) {why}")
            continue
        rows[person.labor] += 1
        if entry["kept"] >= 1:
            expected = entry["population"] / entry["kept"]
            if not abs(person.weight - expected) <= WEIGHT_TOLERANCE * expected:
                bad("persons", _key_text(person), f"weight {person.weight} is not population / kept = "
                                                  f"{entry['population']} / {entry['kept']} = {expected:.6f}")
    for (gcode, labor), entry in sorted(groups.items()):
        if gcode != city or not entry["simulated"] or entry["population"] <= 0:
            continue
        key = f"labor {labor}"
        if entry["kept"] < 1:
            bad("", key, f"population {entry['population']}, but kept is {entry['kept']}; a simulated group "
                         f"keeps at least one person")
        if entry["kept"] != rows[labor]:
            bad("persons", key, f"kept is {entry['kept']} in run_facts.json, but persons_{city}.csv has "
                                f"{rows[labor]} persons of the group")


def _check_groups_without_a_city(groups, cities: list, findings: list) -> None:
    """A simulated group with a population whose city has no table file at all keeps no one."""
    if groups is None:
        return
    for (gcode, labor), entry in sorted(groups.items()):
        if gcode not in cities and entry["simulated"] and entry["population"] > 0:
            findings.append(Finding("7", "persons", gcode, f"labor {labor}",
                                    f"a simulated group of population {entry['population']}, but the release "
                                    f"has no file of city {gcode}"))


# ---- check 8: the same people as an earlier release ------------------------------------------------------

def _people_manifest(release_dir: Path):
    """The households/ and persons/ lines of a release's MANIFEST.sha256 as {path: sha256}; or the reason
    they cannot be read, as text. Lines of another shape are left out (check 1 reports them)."""
    try:
        text = (release_dir / MANIFEST).read_bytes().decode("utf-8")
    except (OSError, UnicodeDecodeError) as exc:
        return f"{release_dir / MANIFEST} cannot be read: {exc}"
    entries = {}
    for line in text.split("\n"):
        match = MANIFEST_PEOPLE_LINE.fullmatch(line)
        if match:
            entries[match.group(1)] = line[:64]
    return entries


def _check_same_people(release_dir: Path, facts, other_dir: Path, findings: list) -> None:
    """Releases of one population_seed and sampling_fraction have identical households and persons files:
    their manifests' households/ and persons/ lines (path and sha256) are equal. This release's manifest is
    verified by check 1; the earlier release's is taken as it stands."""
    def bad(key, message):
        findings.append(Finding("8", "", "", key, message))

    if not isinstance(facts, dict):
        bad(RUN_FACTS, "this release's run_facts.json cannot be read; check 8 cannot be applied")
        return
    try:
        other = json.loads((other_dir / RUN_FACTS).read_bytes().decode("utf-8"))
    except (OSError, UnicodeDecodeError, ValueError, RecursionError) as exc:
        bad(str(other_dir), f"the earlier release's run_facts.json cannot be read ({exc}); check 8 cannot be "
                            f"applied")
        return
    if not isinstance(other, dict):
        bad(str(other_dir), "the earlier release's run_facts.json is not a JSON object; check 8 cannot be applied")
        return
    differ = [f"{name} {facts.get(name)!r} here and {other.get(name)!r} there"
              for name in ("population_seed", "sampling_fraction")
              if facts.get(name) is None or facts.get(name) != other.get(name)]
    if differ:
        bad(RUN_FACTS, f"check 8 does not apply to this pair: it compares releases of one population_seed and "
                       f"sampling_fraction, and these have {'; '.join(differ)}")
        return
    mine, theirs = _people_manifest(release_dir), _people_manifest(other_dir)
    for entries in (mine, theirs):
        if isinstance(entries, str):
            bad(MANIFEST, f"{entries}; check 8 cannot be applied")
    if isinstance(mine, str) or isinstance(theirs, str):
        return
    for rel in sorted(mine.keys() | theirs.keys()):
        if rel not in theirs:
            bad(rel, "in this release but not in the earlier one; the same people give the same files")
        elif rel not in mine:
            bad(rel, "in the earlier release but not in this one; the same people give the same files")
        elif mine[rel] != theirs[rel]:
            bad(rel, "differs from the earlier release's file (sha256); the same people give the same files")


# ---- converted releases: departures counted, not failed (spec 7.3) ---------------------------------------

def count_time_oddities(release_dir: Path) -> dict | None:
    """Count, over every stays file of a converted release, the departures spec 7.3 reports and does not
    fail: "negative_departures", stays other than a person's last whose end_s is below 0, and
    "out_of_order_departures", stays other than the first and the last whose end_s is below the end_s of
    the stay before. A file that cannot be read is left out: check_release reports it under check 1.
    None, with nothing read, when the release holds a symbolic link or junction or cannot be listed:
    check_release refuses it under check 1."""
    release_dir = Path(release_dir)
    if _refuse_links(release_dir):
        return None
    spec, codes, scratch = load_schema("converted")["tables"]["stays"], load_codes(), []
    counts = {"negative_departures": 0, "out_of_order_departures": 0}
    for city, path in sorted(_check_table_folders(release_dir, scratch).get("stays", {}).items()):
        of_person = defaultdict(list)
        for stay in _read_table(path, "stays", city, spec, codes, scratch) or []:
            of_person[stay.person_id].append(stay)
        for stays in of_person.values():
            stays.sort(key=lambda stay: stay.seq)
            counts["negative_departures"] += sum(1 for stay in stays[:-1] if stay.end_s < 0)
            counts["out_of_order_departures"] += sum(1 for before, stay in zip(stays, stays[1:-1])
                                                     if stay.end_s < before.end_s)
    return counts


# ---- command line ----------------------------------------------------------------------------------------

def _finding_line(finding: Finding) -> str:
    """check <n> <table> <city> <key>: <message>, an empty table, city or key written as '-'."""
    fields = (finding.table, finding.city, finding.key)
    return f"check {finding.check} {' '.join(field or '-' for field in fields)}: {finding.message}"


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(prog="check_tables_release.py",
                                     description="Check a ppflow_tables_v1 release (spec 4.4). Exit 0 with no "
                                                 "findings, 1 with findings, 2 for a usage error or a missing folder.")
    parser.add_argument("release_dir", type=Path, help="the release folder to check")
    parser.add_argument("--profile", required=True, choices=PROFILES,
                        help="engine: a release the engine wrote; converted: one converted from an older layout")
    parser.add_argument("--same-people-as", type=Path, metavar="DIR",
                        help="an earlier release of the same population_seed and sampling_fraction (check 8; "
                             "engine profile only)")
    parser.add_argument("--json", action="store_true", help="print one JSON object instead of text lines")
    try:
        args = parser.parse_args(argv)
    except SystemExit as exc:  # argparse exits 2 on a usage error and 0 after --help
        return exc.code if isinstance(exc.code, int) else 2
    converted = args.profile != ENGINE
    if converted and args.same_people_as is not None:
        # Check 8 does not run under the converted profile: a PASS would claim a check that never ran.
        print("error: --same-people-as applies to the engine profile only", file=sys.stderr)
        return 2
    try:
        findings = check_release(args.release_dir, args.profile, args.same_people_as)
    except FileNotFoundError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    oddities = None
    if converted:
        try:
            oddities = count_time_oddities(args.release_dir)
        except OSError as exc:  # the release is unreadable: check_release has said so under check 1
            print(f"error: departures cannot be counted: {exc}", file=sys.stderr)
    if args.json:
        result = {"findings": [asdict(finding) for finding in findings]}
        if converted:
            result["time_oddities"] = oddities
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        for finding in findings:
            print(_finding_line(finding))
        print(f"FAIL ({len(findings)} findings)" if findings else "PASS")
        if oddities is not None:
            print(f"negative departures: {oddities['negative_departures']}")
            print(f"out-of-order departures: {oddities['out_of_order_departures']}")
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main())
