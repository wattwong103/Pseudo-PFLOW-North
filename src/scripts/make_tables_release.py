#!/usr/bin/env python3
"""
make_tables_release.py -- assemble and verify an immutable ppflow_tables_v1 release
(or a -BASELINE-NOT-A-RELEASE report folder when report_only=True) from a V3.3 run folder.

Pure stdlib.
"""
# The scripts here keep a shebang without the executable bit (EXE001), as check_tables_release.py does.
# ruff: noqa: EXE001
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import shutil
import stat
import subprocess
import sys
import time
from collections import Counter
from pathlib import Path

_SCRIPTS_DIR = str(Path(__file__).resolve().parent)
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

import tables_report
from check_tables_release import Finding, _finding_line, check_release
from make_people_release import NAME_RE
from run_tables_pipeline import (
    CENSUS_PERSON_TREE,
    PIPELINE_PROPS_FILE,
    RELEASES_TREE,
    START_FILE,
    check_not_forbidden_tree,
    collect_input_hashes,
    fingerprint_classes,
    is_credential_key,
    parse_properties_file,
    resolve_real_ancestors,
    strip_url_userinfo,
    verify_reused_files,
)
from tables_schema import LAYOUT

MANIFEST = "MANIFEST.sha256"
RUN_FACTS = "run_facts.json"
BASELINE_SUFFIX = "-BASELINE-NOT-A-RELEASE"
BUNDLED_DIR = Path(__file__).resolve().parent / LAYOUT
RENAME_ATTEMPTS = 5
RENAME_BACKOFF_S = 0.5


class ReleaseCheckError(RuntimeError):
    """Raised when check_release finds errors on a release build with report_only=False."""

    def __init__(self, findings: list[Finding]) -> None:
        self.findings = list(findings)
        preview = "; ".join(_finding_line(f) for f in self.findings[:5])
        more = f" (+{len(self.findings) - 5} more)" if len(self.findings) > 5 else ""
        super().__init__(f"Release failed {len(self.findings)} check finding(s): {preview}{more}")


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _write_json(path: Path, data: dict) -> None:
    with open(path, "w", encoding="utf-8", newline="") as f:
        f.write(json.dumps(data, indent=2, sort_keys=True) + "\n")


def _write_manifest(release_dir: Path) -> None:
    entries = sorted(
        (p.relative_to(release_dir).as_posix(), p)
        for p in release_dir.rglob("*")
        if p.is_file() and p.relative_to(release_dir).as_posix() != MANIFEST
    )
    with open(release_dir / MANIFEST, "w", encoding="utf-8", newline="") as f:
        f.write("".join(f"{_sha256(p)}  {rel}\n" for rel, p in entries))


def _is_credential_key(name: str) -> bool:
    return is_credential_key(name)


def _clear_read_only_and_retry(func, path, _exc) -> None:
    """rmtree error handler: clear read-only bit and retry without stopping the walk."""
    try:
        os.chmod(path, os.stat(path).st_mode | stat.S_IWRITE)
        func(path)
    except OSError:
        pass


def _remove_partial(partial: Path) -> None:
    handler = {"onexc" if sys.version_info >= (3, 12) else "onerror": _clear_read_only_and_retry}
    try:
        shutil.rmtree(partial, **handler)
    except OSError as exc:
        print(
            f"warning: could not remove {partial}: {exc}; delete it by hand before re-running",
            file=sys.stderr,
        )
        return
    if os.path.lexists(partial):
        print(
            f"warning: could not remove {partial}; delete it by hand before re-running",
            file=sys.stderr,
        )


def _rename_with_retry(src: Path, dst: Path) -> None:
    """Rename, retrying on PermissionError (sync client or scanner holding a handle)."""
    delay = RENAME_BACKOFF_S
    for attempt in range(1, RENAME_ATTEMPTS + 1):
        try:
            src.rename(dst)
            return
        except PermissionError:
            if attempt == RENAME_ATTEMPTS:
                raise
            time.sleep(delay)
            delay *= 2


def _check_not_in_releases(path: Path) -> None:
    check_not_forbidden_tree(path, label="report_only destination", trees=(RELEASES_TREE,))


def _dropbox_folder_above(path: Path) -> Path | None:
    """The nearest folder at or above path (as given, and with links resolved) that holds a .dropbox file
    or a .dropbox.cache folder, the marks of a Dropbox folder; None when there is none. A .dropbox folder
    alone (the Dropbox app's settings in a home directory) is not one."""
    raw = Path(os.path.abspath(os.path.expanduser(str(path))))
    for base in (raw, resolve_real_ancestors(path)):
        for folder in (base, *base.parents):
            if (folder / ".dropbox").is_file() or (folder / ".dropbox.cache").is_dir():
                return folder
    return None


def _check_report_only_not_in_dropbox(path: Path) -> None:
    folder = _dropbox_folder_above(path)
    if folder is not None:
        raise ValueError(
            f"report_only destination ({path}) is inside a Dropbox folder ({folder}); the "
            f"{BASELINE_SUFFIX} folder is a full copy of the person-level tables, so write it outside Dropbox"
        )


def _check_not_in_census_person(path: Path) -> None:
    check_not_forbidden_tree(path, label="dest_root", trees=(CENSUS_PERSON_TREE,))


def _is_link(path: Path) -> bool:
    if path.is_symlink():
        return True
    isjunction = getattr(os.path, "isjunction", None)
    if isjunction is not None:
        return bool(isjunction(path))
    return False


def _require_inside_run_dir(path: Path, run_root_real: Path) -> None:
    if _is_link(path):
        raise ValueError(f"Refusing symlink in run folder: {path}")
    resolved = path.resolve()
    try:
        resolved.relative_to(run_root_real)
    except ValueError:
        raise ValueError(
            f"Refusing path resolving outside run folder ({run_root_real}): {path} -> {resolved}"
        ) from None


def _check_path_chain_inside_run(path: Path, run_dir: Path) -> None:
    run_root_real = run_dir.resolve()
    rel = path.relative_to(run_dir)
    cur = run_dir
    for part in rel.parts:
        cur = cur / part
        if not cur.exists() and not _is_link(cur):
            return
        _require_inside_run_dir(cur, run_root_real)


def _copy_table_tree(
    src_table_dir: Path, dst_table_dir: Path, run_dir: Path | None = None
) -> set[str]:
    cities: set[str] = set()
    root = run_dir if run_dir is not None else src_table_dir
    run_root_real = root.resolve()
    if run_dir is not None:
        _check_path_chain_inside_run(src_table_dir, run_dir)
    elif _is_link(src_table_dir):
        raise ValueError(f"Refusing symlink in run folder: {src_table_dir}")

    if not src_table_dir.is_dir():
        raise FileNotFoundError(f"Missing required table directory: {src_table_dir}")
    _require_inside_run_dir(src_table_dir, run_root_real)

    table_name = src_table_dir.name
    prefix = f"{table_name}_"
    for pref_dir in sorted(src_table_dir.iterdir()):
        _require_inside_run_dir(pref_dir, run_root_real)
        if not pref_dir.is_dir():
            continue
        for src_file in sorted(pref_dir.iterdir()):
            _require_inside_run_dir(src_file, run_root_real)
            if not src_file.is_file() or not src_file.name.endswith(".csv"):
                continue
            if src_file.name.startswith(prefix):
                cities.add(src_file.name[len(prefix) : -len(".csv")])
            dst_file = dst_table_dir / pref_dir.name / src_file.name
            dst_file.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src_file, dst_file)
    return cities


def _persons_rows(persons_dir: Path) -> dict[str, int]:
    """The data rows (lines after the header) of each city's persons file under persons_dir: the kept persons
    of the city, which a failure rate (limit_rate.<reason>) is taken against."""
    rows: dict[str, int] = {}
    for src_file in sorted(persons_dir.glob("*/persons_*.csv")):
        city = src_file.name[len("persons_") : -len(".csv")]
        # As check_tables_release reads a file: lines split on LF alone, the header is the first.
        text = src_file.read_bytes().decode("utf-8")
        rows[city] = max(len(text[:-1].split("\n")) - 1, 0) if text else 0
    return rows


def _load_run_properties(run_dir: Path, start_facts: dict) -> dict[str, str]:
    """Read and verify the resolved properties recorded in the run folder at start time."""
    pipe_cfg = run_dir / PIPELINE_PROPS_FILE
    _check_path_chain_inside_run(pipe_cfg, run_dir)
    if not pipe_cfg.is_file():
        raise FileNotFoundError(f"Missing required {PIPELINE_PROPS_FILE} in {run_dir}: {pipe_cfg}")
    recorded_sha = start_facts.get("pipeline_properties_sha256")
    if not isinstance(recorded_sha, str) or not recorded_sha:
        raise ValueError(
            f"{START_FILE} is missing pipeline_properties_sha256 for {PIPELINE_PROPS_FILE}"
        )
    actual_sha = _sha256(pipe_cfg)
    if actual_sha != recorded_sha:
        raise ValueError(
            f"Refusing release: {pipe_cfg} sha256 ({actual_sha}) "
            f"differs from recorded pipeline_properties_sha256 ({recorded_sha})"
        )
    return parse_properties_file(pipe_cfg)


_BOUND_PREFIX = "bound."
_BOUND_AGE_KEY = "bound.max_age"
_BOUND_SPEED_PREFIX = "bound.max_speed_mps."
_BOUND_SPEED_MODES = ("1", "2", "3", "4", "5")  # walk, bicycle, car, train, bus; community bus (7) has none


def _plain_bounds(layered_props: dict[str, str]) -> tuple[int, dict[str, float]]:
    """The bounds a plain release is checked against (owner's decision D1), from the run's bound.* keys:
    bound.max_age (a whole number of 0 or more) and bound.max_speed_mps.<mode> for modes 1 to 5 (a positive
    finite number, metres per second). There is no default: a missing or malformed key, and any other
    bound.* key, refuses the release with a message naming the key."""
    allowed = {_BOUND_AGE_KEY} | {f"{_BOUND_SPEED_PREFIX}{mode}" for mode in _BOUND_SPEED_MODES}
    for key in sorted(layered_props):
        if key.startswith(_BOUND_PREFIX) and key not in allowed:
            raise ValueError(
                f"Refusing release: unknown setting {key}; the bound keys are {', '.join(sorted(allowed))}"
            )
    for key in sorted(allowed):
        if key not in layered_props or layered_props[key].strip() == "":
            raise ValueError(f"Refusing plain release: setting {key} is missing; a plain release is checked "
                             f"against speed and age bounds and has no default for any of them")
    raw_age = layered_props[_BOUND_AGE_KEY].strip()
    if not re.fullmatch(r"[0-9]{1,9}", raw_age):
        raise ValueError(f"Refusing plain release: {_BOUND_AGE_KEY} is {raw_age!r}; expected a whole number "
                         f"of 0 or more")
    speeds: dict[str, float] = {}
    for mode in _BOUND_SPEED_MODES:
        key = f"{_BOUND_SPEED_PREFIX}{mode}"
        raw = layered_props[key].strip()
        try:
            value = float(raw)
        except ValueError:
            value = float("nan")
        if not math.isfinite(value) or value <= 0:
            raise ValueError(f"Refusing plain release: {key} is {raw!r}; expected a positive finite number "
                             f"(metres per second)")
        speeds[mode] = value
    return int(raw_age), speeds


def _build_settings(
    layered_props: dict[str, str], trip_step: str | None = None
) -> tuple[dict, dict[str, int], dict[str, int], dict[str, str]]:
    def _int_prop(key: str, default: int) -> int:
        raw = layered_props.get(key)
        return int(raw.strip()) if raw is not None and raw.strip() != "" else default

    def _float_prop(key: str, default: float) -> float:
        raw = layered_props.get(key)
        return float(raw.strip()) if raw is not None and raw.strip() != "" else default

    def _bool_prop(key: str, default: bool) -> bool:
        raw = layered_props.get(key)
        if raw is None or raw.strip() == "":
            return default
        lower = raw.strip().lower()
        if lower in ("true", "false"):
            return lower == "true"
        raise ValueError(f"Expected boolean 'true' or 'false' for {key}, got {raw!r}")

    # Omit path-bearing internal launcher keys and any credential-like keys from resolved.
    path_keys = {
        "api.tls.trustStore",
        "v33.run.dir",
        "v33.census.root",
        "legacy.stat.root",
        "legacy.input.dir",
        "legacy.output.dir",
        "legacy.skymonitor.gen1",
        "legacy.skymonitor.gen2",
        "legacy.census.download.dir",
        "legacy.census.data.500",
        "legacy.pt.data.dir",
        "legacy.markov.trip.dir",
        "legacy.markov.output.dir",
        "legacy.person.trip.dir",
        "legacy.sampling.output",
        "root",
        "inputDir",
        "outputDir",
        "busStopDir",
        "networkDir",
    }

    resolved: dict[str, str] = {}
    withheld: list[str] = []
    limits: dict[str, int] = {}
    limit_rates: dict[str, int] = {}
    zero_transit_reasons: dict[str, str] = {}

    for key in sorted(layered_props):
        val = layered_props[key]
        if _is_credential_key(key):
            withheld.append(key)
            continue
        if key.startswith("limit.") and len(key) > len("limit."):
            limits[key[len("limit.") :]] = int(val.strip())
        if key.startswith("limit_rate.") and len(key) > len("limit_rate."):
            try:
                limit_rates[key[len("limit_rate.") :]] = int(val.strip())
            except ValueError:
                raise ValueError(f"{key} must be a whole number (failures per 100000 kept persons), got {val!r}") from None
        if key.startswith("zero.transit.reason.") and len(key) > len("zero.transit.reason."):
            zero_transit_reasons[key[len("zero.transit.reason.") :]] = val.strip()
        if key in path_keys:
            continue
        cleaned = strip_url_userinfo(val)
        if cleaned is None:
            withheld.append(key)
            continue
        resolved[key] = cleaned

    canonical_resolved = json.dumps(resolved, sort_keys=True, separators=(",", ":")).encode("utf-8")
    settings: dict = {
        "cycling_age": _int_prop("cycling.age", 6),
        "driving_age": _int_prop("driving.age", 18),
        "max_time_s": _int_prop("max.time", 108000),
        "max_walk_m": _float_prop("max.walk.distance", 3000.0),
        "motorbike_age": _int_prop("motorbike.age", 16),
        "resolved": resolved,
        "road_routes_used": _bool_prop("road.time", False),
        "sha256": hashlib.sha256(canonical_resolved).hexdigest(),
        "train_service_start_s": _int_prop("train.service.start", 18000),
        "withheld": sorted(withheld),
    }
    if trip_step == "plain":
        settings["max_age"], settings["max_speed_mps"] = _plain_bounds(layered_props)
    return settings, limits, limit_rates, zero_transit_reasons


_collect_input_hashes = collect_input_hashes


def _verify_input_hashes(start_facts: dict, actual_inputs: dict[str, str]) -> dict[str, str]:
    recorded_inputs = start_facts.get("input_sha256")
    if not isinstance(recorded_inputs, dict) or not all(
        isinstance(k, str) and isinstance(v, str) for k, v in recorded_inputs.items()
    ):
        raise ValueError(f"{START_FILE} is missing a valid input_sha256 mapping")

    if actual_inputs != recorded_inputs:
        for key in sorted(set(recorded_inputs) | set(actual_inputs)):
            rec = recorded_inputs.get(key)
            act = actual_inputs.get(key)
            if rec != act:
                if rec is None:
                    raise ValueError(
                        f"Refusing release: input file {key} was added after start "
                        f"(not recorded in {START_FILE} input_sha256)"
                    )
                if act is None:
                    raise ValueError(
                        f"Refusing release: input file {key} is missing since start "
                        f"(recorded in {START_FILE} input_sha256)"
                    )
                raise ValueError(
                    f"Refusing release: input file {key} changed since start "
                    f"({act} != {rec})"
                )
    return dict(sorted(recorded_inputs.items()))


_KAJIWARA_PREFIX = "census/kajiwara/"
_KAJIWARA_NAME_RE = re.compile(r"([0-9]{5})_[^/]*\.csv")


def _expected_cities(recorded_inputs: dict[str, str]) -> list[str]:
    """The municipalities the run was set to simulate: the five-digit prefixes of the census household files
    named in the start record's input_sha256 (the population step reads every .csv of census/kajiwara/).
    A household file whose name does not start with five digits and '_', or no household file at all, stops
    the release: the expected cities are never guessed from the files present."""
    cities: set[str] = set()
    for key in sorted(recorded_inputs):
        if not key.startswith(_KAJIWARA_PREFIX):
            continue
        match = _KAJIWARA_NAME_RE.fullmatch(key[len(_KAJIWARA_PREFIX):])
        if match is None:
            raise ValueError(
                f"Refusing release: {START_FILE} input {key} does not start with a five-digit municipality "
                f"code and '_', so the expected cities cannot be read from it"
            )
        cities.add(match.group(1))
    if not cities:
        raise ValueError(
            f"Refusing release: {START_FILE} input_sha256 names no {_KAJIWARA_PREFIX}*.csv household file, "
            f"so the expected cities cannot be read"
        )
    return sorted(cities)


def _classpath_jars(start_facts: dict) -> list[dict]:
    jars = start_facts.get("classpath_jars")
    if not isinstance(jars, list) or not all(
        isinstance(j, dict)
        and set(j) == {"name", "sha256"}
        and isinstance(j["name"], str)
        and isinstance(j["sha256"], str)
        for j in jars
    ):
        raise ValueError(f"{START_FILE} is missing a valid classpath_jars list")
    return [{"name": j["name"], "sha256": j["sha256"]} for j in jars]


def _load_disclosures(repo: Path) -> list[dict]:
    path = repo / "src" / "main" / "resources" / "v33_disclosures.json"
    if not path.is_file():
        raise FileNotFoundError(f"Missing required disclosures file: {path}")
    return json.loads(path.read_text(encoding="utf-8"))


_PREF_CODE_RE = re.compile(r"[0-9]{2}")


def _bus_stop_prefs(trip_counts: dict, path: Path) -> dict | None:
    """The plain step's record of the bus-stop files it read, or None when it read none (North, 8 Dec 2026: stops
    across the border are loaded when their file is present; each missing neighbour file is recorded). The record
    is carried into run_facts.json unchanged; a malformed one refuses the release."""
    if "bus_stop_prefs" not in trip_counts:
        return None
    rec = trip_counts["bus_stop_prefs"]
    where = f"{path} section 'bus_stop_prefs'"
    if not isinstance(rec, dict) or set(rec) != {"loaded", "missing"}:
        raise ValueError(f"{where} must be a JSON object with exactly the keys 'loaded' and 'missing'")
    for key in ("loaded", "missing"):
        codes = rec[key]
        if not isinstance(codes, list) or not all(
            isinstance(c, str) and _PREF_CODE_RE.fullmatch(c) for c in codes
        ):
            raise ValueError(f"{where} field '{key}' must be a list of two-digit prefecture codes")
        if codes != sorted(set(codes)):
            raise ValueError(f"{where} field '{key}' must be sorted with no repeats")
    if not rec["loaded"]:
        raise ValueError(f"{where} field 'loaded' must name at least the run's own prefecture")
    both = sorted(set(rec["loaded"]) & set(rec["missing"]))
    if both:
        raise ValueError(f"{where} lists {', '.join(both)} as both loaded and missing")
    return {"loaded": list(rec["loaded"]), "missing": list(rec["missing"])}


def _merge_city_counts(
    cities: list[str],
    person_facts: dict,
    activity_counts: dict,
    trip_counts: dict,
    *,
    person_cities: set[str] | None = None,
    kept_persons: dict[str, int] | None = None,
) -> dict[str, dict]:
    if not isinstance(activity_counts, dict):
        raise ValueError("activity_counts.json must contain a JSON object")  # noqa: TRY004
    if not isinstance(trip_counts, dict):
        raise ValueError("trip_counts.json must contain a JSON object")  # noqa: TRY004
    trip_cities = trip_counts.get("cities")
    if not isinstance(trip_cities, dict):
        raise ValueError("trip_counts.json section 'cities' must be a JSON object")  # noqa: TRY004
    trip_failure_counts = trip_counts.get("counts")
    if not isinstance(trip_failure_counts, dict):
        raise ValueError("trip_counts.json section 'counts' must be a JSON object")  # noqa: TRY004

    required = set(cities) if person_cities is None else set(person_cities)
    for city in sorted(required):
        if city not in activity_counts or not isinstance(activity_counts[city], dict):
            raise ValueError(
                f"Municipality {city} is missing or invalid in activity_counts.json"
            )
        if city not in trip_cities or not isinstance(trip_cities[city], dict):
            raise ValueError(
                f"Municipality {city} is missing or invalid in trip_counts.json (cities)"
            )
        if city not in trip_failure_counts or not isinstance(trip_failure_counts[city], dict):
            raise ValueError(
                f"Municipality {city} is missing or invalid in trip_counts.json (counts)"
            )

    kept_persons = kept_persons if kept_persons is not None else {}
    merged: dict[str, dict] = {}
    anchors_map = person_facts.get("anchors", {})
    beyond_map = person_facts.get("schools_beyond_search_limit", {})
    no_home_map = person_facts.get("rows_without_home_point", {})

    for city in sorted(cities):
        failures: dict[str, int] = {}
        by_car: dict[str, dict[str, int]] = {}
        notes: dict[str, int] = {}

        for src in (activity_counts.get(city, {}), trip_failure_counts.get(city, {})):
            if not isinstance(src, dict):
                continue
            for reason, n in src.get("failures", {}).items():
                failures[reason] = failures.get(reason, 0) + int(n)
            for reason, split in src.get("failures_by_car_access", {}).items():
                cur = by_car.setdefault(reason, {"0": 0, "1": 0})
                cur["0"] += int(split.get("0", 0))
                cur["1"] += int(split.get("1", 0))
            for note_name, n in src.get("notes", {}).items():
                notes[note_name] = notes.get(note_name, 0) + int(n)

        if int(beyond_map.get(city, 0)) > 0:
            notes["schools_beyond_search_limit"] = int(beyond_map[city])
        if int(no_home_map.get(city, 0)) > 0:
            notes["rows_without_home_point"] = int(no_home_map[city])

        t_city = trip_cities.get(city, {})
        if not isinstance(t_city, dict):
            t_city = {}
        merged[city] = {
            "anchors_unresolved": dict(sorted(anchors_map.get(city, {}).items())),
            "count_unit": "kept_persons_unweighted",
            "failures": dict(sorted(failures.items())),
            "failures_by_car_access": dict(sorted(by_car.items())),
            "kept_persons": int(kept_persons.get(city, 0)),
            "largest_time_s": int(t_city.get("largest_time_s", 0)),
            "legs_by_mode": dict(sorted(t_city.get("legs_by_mode", {}).items())),
            "notes": dict(sorted(notes.items())),
            "persons_ending_away_from_home": int(t_city.get("persons_ending_away_from_home", 0)),
            "persons_home_all_day": int(t_city.get("persons_home_all_day", 0)),
            "trips_by_mode": dict(sorted(t_city.get("trips_by_mode", {}).items())),
        }
    return merged


def _collect_handoff_hashes(run_dir: Path, run_number: int) -> dict[str, str]:
    """Hash every step 1-3 hand-off file in run_dir, refusing any symlinks. A missing part (a folder, a
    municipality's file, or a facts or counts file) is an error, not skipped."""
    run_root_real = run_dir.resolve()
    hashes: dict[str, str] = {}

    def _hash_pref_tree(tree: Path) -> None:
        if not tree.exists() and not _is_link(tree):
            raise FileNotFoundError(
                f"Missing step 1-3 hand-off folder in run folder {run_dir}: "
                f"{tree.relative_to(run_dir).as_posix()}"
            )
        _check_path_chain_inside_run(tree, run_dir)
        if not tree.is_dir():
            raise ValueError(f"Expected directory in run folder: {tree}")
        _require_inside_run_dir(tree, run_root_real)
        for pref_dir in sorted(tree.iterdir(), key=lambda p: p.name):
            _require_inside_run_dir(pref_dir, run_root_real)
            if not pref_dir.is_dir():
                continue
            for fpath in sorted(pref_dir.iterdir(), key=lambda p: p.name):
                _require_inside_run_dir(fpath, run_root_real)
                if fpath.is_file() and fpath.name.endswith(".csv"):
                    hashes[fpath.relative_to(run_dir).as_posix()] = _sha256(fpath)

    _hash_pref_tree(run_dir / "population")
    _hash_pref_tree(run_dir / "tables" / "households")
    _hash_pref_tree(run_dir / "tables" / "persons")
    _hash_pref_tree(run_dir / "days" / str(run_number) / "activities")

    for rel_json in (
        "facts/population_facts.json",
        "facts/person_facts.json",
        f"days/{run_number}/activity_counts.json",
    ):
        jpath = run_dir / Path(rel_json)
        if not jpath.exists() and not _is_link(jpath):
            raise FileNotFoundError(f"Missing step 1-3 hand-off file in run folder {run_dir}: {rel_json}")
        _check_path_chain_inside_run(jpath, run_dir)
        if not jpath.is_file():
            raise ValueError(f"Expected regular file in run folder: {jpath}")
        _require_inside_run_dir(jpath, run_root_real)
        hashes[rel_json] = _sha256(jpath)

    # Every municipality in tables/persons has its population and households file; every municipality
    # with an activities or daysin file has both.
    def _cities(prefix: str, stem: str) -> set[str]:
        pattern = re.compile(rf"{re.escape(prefix)}[0-9]{{2}}/{stem}_([0-9]{{5}})\.csv")
        return {m.group(1) for m in (pattern.fullmatch(rel) for rel in hashes) if m is not None}

    act_prefix = f"days/{run_number}/activities/"
    persons_cities = _cities("tables/persons/", "persons")
    act_cities = _cities(act_prefix, "activities") | _cities(act_prefix, "daysin")
    if not persons_cities or not act_cities:
        empty = "tables/persons" if not persons_cities else f"days/{run_number}/activities"
        raise FileNotFoundError(f"Missing step 1-3 hand-off files in run folder {run_dir}: {empty} is empty")
    expected: list[str] = []
    for city in sorted(persons_cities):
        expected += [
            f"population/{city[:2]}/population_{city}.csv",
            f"tables/households/{city[:2]}/households_{city}.csv",
        ]
    for city in sorted(act_cities):
        expected += [
            f"{act_prefix}{city[:2]}/activities_{city}.csv",
            f"{act_prefix}{city[:2]}/daysin_{city}.csv",
        ]
    missing = [rel for rel in expected if rel not in hashes]
    if missing:
        raise FileNotFoundError(
            f"Missing step 1-3 hand-off file(s) in run folder {run_dir}: {', '.join(missing)}"
        )
    return dict(sorted(hashes.items()))


def _verify_git_provenance(start_facts: dict, repo_override: Path | None) -> Path:
    if repo_override is None:
        raise ValueError("--repo is required to verify release provenance")
    gen_code = start_facts.get("generating_code")
    if not isinstance(gen_code, dict):
        raise ValueError("run_facts.start.json is missing generating_code")  # noqa: TRY004
    if gen_code.get("clean") is not True:
        raise ValueError(
            "Refusing release: generating_code.clean is false in run_facts.start.json (dirty working tree)"
        )

    recorded_repo_dir = start_facts.get("repo_dir")
    if not isinstance(recorded_repo_dir, str) or not recorded_repo_dir.strip():
        raise ValueError("run_facts.start.json is missing repo_dir")

    repo = Path(repo_override).resolve()
    recorded_repo = Path(recorded_repo_dir).resolve()
    if repo != recorded_repo:
        raise ValueError(
            f"Refusing release: --repo ({repo}) differs from recorded repository ({recorded_repo})"
        )

    head = subprocess.check_output(
        ["git", "rev-parse", "HEAD"], cwd=repo, text=True
    ).strip()
    recorded_commit = gen_code.get("commit")
    if head != recorded_commit:
        raise ValueError(
            f"Refusing release: repository HEAD commit ({head}) differs from recorded commit ({recorded_commit})"
        )
    status = subprocess.check_output(
        ["git", "status", "--porcelain"], cwd=repo, text=True
    )
    if status.strip() != "":
        raise ValueError("Refusing release: repository working tree is no longer clean")

    recorded_classes = start_facts.get("classes_sha256")
    if not isinstance(recorded_classes, str) or not recorded_classes:
        raise ValueError("run_facts.start.json is missing classes_sha256")
    actual_classes = fingerprint_classes(repo)
    if actual_classes != recorded_classes:
        raise ValueError(
            f"Refusing release: target/classes fingerprint ({actual_classes}) "
            f"differs from recorded classes_sha256 ({recorded_classes})"
        )
    return repo


def build(
    run_dir: Path,
    run_number: int,
    trip_step: str,
    dest_root: Path,
    name: str,
    same_people_as: Path | None = None,
    report_only: bool = False,
    repo: Path | None = None,
    references: Path | None = None,
) -> Path:
    """Assemble a ppflow_tables_v1 release (or baseline report folder) and run check_release."""
    run_dir = Path(run_dir)
    dest_root = Path(dest_root)
    if references is not None:
        references = Path(references)
        tables_report.load_public_references(references)
    check_not_forbidden_tree(run_dir, "run_dir")
    _check_not_in_census_person(dest_root)
    if report_only:
        _check_not_in_releases(dest_root)
        _check_report_only_not_in_dropbox(dest_root)

    if trip_step not in ("plain", "routed"):
        raise ValueError(f"trip_step must be 'plain' or 'routed', got {trip_step!r}")
    if not isinstance(name, str) or not NAME_RE.fullmatch(name):
        raise ValueError(
            f"Invalid release name {name!r}: must match "
            f"{NAME_RE.pattern} (e.g. v3.3-plain-20261207-13121-s50)"
        )

    target_name = f"{name}{BASELINE_SUFFIX}" if report_only else name
    release_dir = dest_root / target_name
    partial_dir = dest_root / f"{target_name}.partial"
    _check_not_in_census_person(dest_root / name)
    _check_not_in_census_person(release_dir)
    _check_not_in_census_person(partial_dir)
    if report_only:
        _check_not_in_releases(dest_root / name)
        _check_not_in_releases(release_dir)
        _check_not_in_releases(partial_dir)

    if os.path.lexists(release_dir) or os.path.lexists(dest_root / name):
        raise FileExistsError(f"Target release folder already exists under {dest_root}: {target_name}")
    if os.path.lexists(partial_dir):
        raise FileExistsError(
            f"{partial_dir} is left over from an interrupted run; inspect it and remove it by hand"
        )

    start_file = run_dir / START_FILE
    _check_path_chain_inside_run(start_file, run_dir)
    if not start_file.is_file():
        raise FileNotFoundError(f"Missing {START_FILE} in {run_dir}")
    start_facts = json.loads(start_file.read_text(encoding="utf-8"))
    resolved_repo = _verify_git_provenance(start_facts, repo)
    if "reused" in start_facts:
        verify_reused_files(run_dir, start_facts)

    person_facts_path = run_dir / "facts" / "person_facts.json"
    _check_path_chain_inside_run(person_facts_path, run_dir)
    if not person_facts_path.is_file():
        raise FileNotFoundError(f"Missing {person_facts_path}")
    person_facts = json.loads(person_facts_path.read_text(encoding="utf-8"))

    day_dir = run_dir / "days" / str(run_number)
    act_counts_path = day_dir / "activity_counts.json"
    _check_path_chain_inside_run(act_counts_path, run_dir)
    if not act_counts_path.is_file():
        raise FileNotFoundError(f"Missing {act_counts_path}")
    activity_counts = json.loads(act_counts_path.read_text(encoding="utf-8"))
    if not isinstance(activity_counts, dict):
        raise ValueError(f"{act_counts_path} must contain a JSON object keyed by municipality code")  # noqa: TRY004

    trip_counts_path = day_dir / trip_step / "trip_counts.json"
    _check_path_chain_inside_run(trip_counts_path, run_dir)
    if not trip_counts_path.is_file():
        raise FileNotFoundError(f"Missing {trip_counts_path}")
    trip_counts = json.loads(trip_counts_path.read_text(encoding="utf-8"))
    if not isinstance(trip_counts, dict):
        raise ValueError(f"{trip_counts_path} must contain a JSON object")  # noqa: TRY004
    if not isinstance(trip_counts.get("cities"), dict):
        raise ValueError(f"{trip_counts_path} section 'cities' must be a JSON object")  # noqa: TRY004
    if not isinstance(trip_counts.get("counts"), dict):
        raise ValueError(f"{trip_counts_path} section 'counts' must be a JSON object")  # noqa: TRY004
    bus_stop_prefs = _bus_stop_prefs(trip_counts, trip_counts_path)

    population_seed = int(start_facts["population_seed"])
    sampling_fraction = float(start_facts["sampling_fraction"])
    if int(person_facts["population_seed"]) != population_seed:
        raise ValueError("population_seed mismatch between start file and person_facts.json")
    if abs(float(person_facts["sampling_fraction"]) - sampling_fraction) > 1e-12:
        raise ValueError("sampling_fraction mismatch between start file and person_facts.json")

    run_props = _load_run_properties(run_dir, start_facts)
    run_props["run.number"] = str(int(run_number))
    settings, limits, limit_rates, zero_transit_reasons = _build_settings(run_props, trip_step)
    actual_inputs = collect_input_hashes(
        run_props, repo=resolved_repo, prefecture=start_facts.get("prefecture")
    )
    classpath_jars = _classpath_jars(start_facts)
    inputs = _verify_input_hashes(start_facts, actual_inputs)
    cities_expected = _expected_cities(inputs)
    handoff_sha256 = _collect_handoff_hashes(run_dir, run_number)
    reused_clean: dict | None = None
    if "reused" in start_facts:
        raw_reused = start_facts["reused"]
        if handoff_sha256 != raw_reused["files"]:
            raise ValueError(
                "Refusing release: hand-off files in run folder differ from reused.files in "
                f"{START_FILE}"
            )
        raw_src_gen = raw_reused["generating_code"]
        cleaned_src_repo = strip_url_userinfo(
            str(raw_src_gen["repository"]),
            allow_schemeless=True,
        )
        reused_clean = {
            "files": dict(sorted(raw_reused["files"].items())),
            "generating_code": {
                "branch": raw_src_gen["branch"],
                "clean": raw_src_gen["clean"],
                "commit": raw_src_gen["commit"],
                "repository": (
                    cleaned_src_repo if cleaned_src_repo is not None else resolved_repo.name
                ),
            },
        }
        for list_key in ("changed_src_files", "trip_settings_changed"):
            if list_key in raw_reused:
                listed = raw_reused[list_key]
                if not isinstance(listed, list) or not all(isinstance(x, str) for x in listed):
                    raise ValueError(f"{START_FILE} field 'reused.{list_key}' must be a list of strings")
                reused_clean[list_key] = sorted(listed)
    disclosures = _load_disclosures(resolved_repo)

    dest_root.mkdir(parents=True, exist_ok=True)
    partial_dir.mkdir(exist_ok=False)
    renamed = False
    try:
        hh_cities = _copy_table_tree(
            run_dir / "tables" / "households", partial_dir / "households", run_dir
        )
        p_cities = _copy_table_tree(
            run_dir / "tables" / "persons", partial_dir / "persons", run_dir
        )
        step_tables_dir = day_dir / trip_step / "tables"
        for tbl in ("days", "stays", "trips", "legs"):
            _copy_table_tree(step_tables_dir / tbl, partial_dir / tbl, run_dir)
        if trip_step == "routed":
            _copy_table_tree(step_tables_dir / "offers", partial_dir / "offers", run_dir)

        shutil.copyfile(BUNDLED_DIR / "schema.engine.json", partial_dir / "schema.json")
        shutil.copyfile(BUNDLED_DIR / "codes.json", partial_dir / "codes.json")

        cities = sorted(hh_cities | p_cities)
        merged_counts = _merge_city_counts(
            cities, person_facts, activity_counts, trip_counts, person_cities=p_cities,
            kept_persons=_persons_rows(partial_dir / "persons"),
        )
        rep = tables_report.report(partial_dir, references=references)

        check_nums = [str(i) for i in range(1, 9 if same_people_as is not None else 8)]
        cleaned_repo = strip_url_userinfo(
            str(start_facts["generating_code"]["repository"]),
            allow_schemeless=True,
        )
        gen_code_clean = {
            "branch": start_facts["generating_code"]["branch"],
            "clean": start_facts["generating_code"]["clean"],
            "commit": start_facts["generating_code"]["commit"],
            "repository": cleaned_repo if cleaned_repo is not None else resolved_repo.name,
        }

        facts: dict = {
            "checks": {n: "PASS" for n in check_nums},
            "classes_sha256": start_facts["classes_sha256"],
            "cities_expected": cities_expected,
            "classpath_jars": classpath_jars,
            "counts": merged_counts,
            "disclosures": disclosures,
            "generating_code": gen_code_clean,
            "handoff_sha256": handoff_sha256,
            "inputs": inputs,
            "java_version": start_facts.get("java_version", "unknown"),
            "layout": LAYOUT,
            "limit_rates_per_100k": limit_rates,
            "limits": limits,
            "machine": start_facts.get("machine", "unknown"),
            "population": person_facts["population"],
            "population_seed": population_seed,
            "report": rep,
            "run_number": int(run_number),
            "sampling_fraction": sampling_fraction,
            "settings": settings,
            "trip_step": trip_step,
            "zero_transit_reasons": zero_transit_reasons,
        }
        if reused_clean is not None:
            facts["reused"] = reused_clean
        if bus_stop_prefs is not None:
            facts["bus_stop_prefs"] = bus_stop_prefs

        _write_json(partial_dir / RUN_FACTS, facts)
        _write_manifest(partial_dir)

        findings = check_release(partial_dir, "engine", same_people_as)
        if not report_only:
            if findings:
                raise ReleaseCheckError(findings)
        else:
            by_check = Counter(f.check for f in findings)
            facts["baseline_findings"] = {k: by_check[k] for k in sorted(by_check)}
            facts["checks"] = {
                n: (f"FAIL ({by_check[n]})" if n in by_check else "PASS") for n in check_nums
            }
            _write_json(partial_dir / RUN_FACTS, facts)
            _write_manifest(partial_dir)

        _rename_with_retry(partial_dir, release_dir)
        renamed = True
        return release_dir
    finally:
        if not renamed and os.path.lexists(partial_dir):
            _remove_partial(partial_dir)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Build and verify an immutable ppflow_tables_v1 release from a V3.3 run folder."
    )
    parser.add_argument("--run-dir", required=True, type=Path)
    parser.add_argument("--run-number", required=True, type=int)
    parser.add_argument("--trip-step", required=True, choices=("plain", "routed"))
    parser.add_argument("--dest-root", required=True, type=Path)
    parser.add_argument("--name", required=True, type=str)
    parser.add_argument("--same-people-as", type=Path, default=None)
    parser.add_argument(
        "--report-only",
        action="store_true",
        help=(
            f"write <name>{BASELINE_SUFFIX} instead of a release; that folder is a full copy of the "
            "person-level tables (households, persons, days, stays, trips, legs), so --dest-root must not "
            "be inside 10_people/releases or a Dropbox folder"
        ),
    )
    parser.add_argument("--repo", required=True, type=Path)
    parser.add_argument("--references", type=Path, default=None)
    args = parser.parse_args(argv)

    try:
        out = build(
            args.run_dir,
            args.run_number,
            args.trip_step,
            args.dest_root,
            args.name,
            same_people_as=args.same_people_as,
            report_only=args.report_only,
            repo=args.repo,
            references=args.references,
        )
    except ReleaseCheckError as exc:
        for f in exc.findings:
            print(_finding_line(f), file=sys.stderr)
        print(f"FAIL ({len(exc.findings)} findings)", file=sys.stderr)
        return 1
    except (ValueError, FileExistsError, FileNotFoundError, subprocess.CalledProcessError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    print(out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
