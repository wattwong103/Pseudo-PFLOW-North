#!/usr/bin/env python3
"""
compare_tables_runs.py -- compare two ppflow_tables_v1 engine releases (or --report-only baseline
folders) generated on the same population and activity hand-off (Stage S3 Task 1).

Verifies link-freedom, MANIFEST.sha256 on-disk integrity, identical households/ and persons/
manifest hashes, and matching run_facts.json provenance / hand-off hashes before computing any
metrics. Prints a Markdown before/after table by default (or JSON with --json).
Pure stdlib.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import sys
from collections import Counter
from pathlib import Path

_SCRIPTS_DIR = str(Path(__file__).resolve().parent)
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

import check_tables_release as chk
import tables_report
from run_tables_pipeline import is_trip_step_only_setting
from tables_schema import LAYOUT

MANIFEST = "MANIFEST.sha256"
RUN_FACTS = "run_facts.json"
CAR_SHARE_REFERENCE = 0.086  # 8.60%, 2018 Tokyo PT survey, 23-ward residents
_MANIFEST_LINE_RE = re.compile(r"([0-9a-f]{64})  (.+)")
_PERSONS_REL_RE = re.compile(r"persons/[0-9]{2}/persons_([0-9]{5})\.csv")
_DAYS_REL_RE = re.compile(r"days/[0-9]{2}/days_([0-9]{5})\.csv")
CHECK_NUMBERS = tuple(str(i) for i in range(1, 9))


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _extract_handoff_map(facts: dict, label: str) -> dict[str, str] | None:
    handoff = facts.get("handoff_sha256")
    reused = facts.get("reused")
    reused_files = None
    if reused is not None:
        if not isinstance(reused, dict):
            raise ValueError(f"{label}: run_facts.json 'reused' must be a JSON object")
        reused_files = reused.get("files")
        if (
            not isinstance(reused_files, dict)
            or not reused_files
            or not all(isinstance(k, str) and isinstance(v, str) for k, v in reused_files.items())
        ):
            raise ValueError(f"{label}: run_facts.json 'reused.files' must be a non-empty map")

    if handoff is not None:
        if (
            not isinstance(handoff, dict)
            or not handoff
            or not all(isinstance(k, str) and isinstance(v, str) for k, v in handoff.items())
        ):
            raise ValueError(
                f"{label}: run_facts.json 'handoff_sha256' must be a non-empty string map"
            )
        if reused_files is not None and handoff != reused_files:
            raise ValueError(
                f"{label}: run_facts.json 'handoff_sha256' differs from 'reused.files'"
            )
        return dict(sorted(handoff.items()))

    if reused_files is not None:
        return dict(sorted(reused_files.items()))
    return None


def _verify_and_load_release(folder: Path, label: str) -> tuple[dict[str, str], dict]:
    folder = Path(folder)
    if not folder.is_dir():
        raise FileNotFoundError(f"{label} folder does not exist or is not a directory: {folder}")

    refused = chk._refuse_links(folder)
    if refused:
        details = "; ".join(f"{f.key or '<root>'}: {f.message}" for f in refused)
        raise ValueError(f"{label} ({folder}) failed link/listability check: {details}")

    manifest_path = folder / MANIFEST
    if not manifest_path.is_file():
        raise ValueError(f"{label} ({folder}) is missing {MANIFEST}")
    text = manifest_path.read_bytes().decode("utf-8")
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    manifest: dict[str, str] = {}
    for line_no, line in enumerate(lines, 1):
        m = _MANIFEST_LINE_RE.fullmatch(line)
        if m is None:
            raise ValueError(f"{label} {MANIFEST} line {line_no} is malformed: {line!r}")
        digest, rel = m.groups()
        if rel == MANIFEST:
            raise ValueError(f"{label} {MANIFEST} must not list itself")
        if rel in manifest:
            raise ValueError(f"{label} {MANIFEST} lists {rel} more than once")
        manifest[rel] = digest

    def _raise_walk_error(err: OSError) -> None:
        raise err

    on_disk: dict[str, Path] = {}
    for root_str, _, filenames in os.walk(folder, followlinks=False, onerror=_raise_walk_error):
        root_path = Path(root_str)
        for fname in filenames:
            p = root_path / fname
            rel = p.relative_to(folder).as_posix()
            if rel != MANIFEST:
                on_disk[rel] = p

    missing_on_disk = sorted(set(manifest) - set(on_disk))
    if missing_on_disk:
        raise ValueError(
            f"{label} {MANIFEST} lists file(s) missing on disk: {', '.join(missing_on_disk)}"
        )
    unlisted_on_disk = sorted(set(on_disk) - set(manifest))
    if unlisted_on_disk:
        raise ValueError(
            f"{label} ({folder}) contains file(s) not listed in {MANIFEST}: "
            f"{', '.join(unlisted_on_disk)}"
        )
    for rel in sorted(manifest):
        actual_sha = _sha256(on_disk[rel])
        if actual_sha != manifest[rel]:
            raise ValueError(
                f"{label} file {rel} on-disk sha256 ({actual_sha}) differs from "
                f"{MANIFEST} ({manifest[rel]})"
            )

    facts_path = folder / RUN_FACTS
    if not facts_path.is_file():
        raise ValueError(f"{label} ({folder}) is missing {RUN_FACTS}")
    facts = json.loads(facts_path.read_text(encoding="utf-8"))
    if not isinstance(facts, dict):
        raise ValueError(f"{label} {RUN_FACTS} is not a JSON object")  # noqa: TRY004
    if facts.get("layout") != LAYOUT:
        raise ValueError(f"{label} layout is {facts.get('layout')!r}; expected {LAYOUT!r}")
    if "converted_from" in facts or facts.get("trip_step") not in ("plain", "routed"):
        raise ValueError(
            f"{label} is not an engine release (trip_step={facts.get('trip_step')!r})"
        )

    handoff = _extract_handoff_map(facts, label)
    if handoff is not None:
        for manifest_rel, manifest_sha in sorted(manifest.items()):
            if manifest_rel.startswith(("households/", "persons/")):
                handoff_key = f"tables/{manifest_rel}"
                if handoff_key not in handoff:
                    raise ValueError(
                        f"{label}: {handoff_key} is missing from run_facts.json hand-off hashes"
                    )
                if handoff[handoff_key] != manifest_sha:
                    raise ValueError(
                        f"{label}: {handoff_key} in hand-off hashes ({handoff[handoff_key]}) "
                        f"differs from {manifest_rel} in {MANIFEST} ({manifest_sha})"
                    )
        for rel, sha in handoff.items():
            for prefix in ("tables/households/", "tables/persons/"):
                if rel.startswith(prefix):
                    manifest_rel = rel[len("tables/") :]
                    if manifest.get(manifest_rel) != sha:
                        raise ValueError(
                            f"{label}: {rel} in hand-off hashes ({sha}) differs from "
                            f"{manifest_rel} in {MANIFEST} ({manifest.get(manifest_rel)})"
                        )
    return manifest, facts


def _require_handoff_parts(
    label: str, handoff: dict[str, str], manifest: dict[str, str], run_number: int
) -> None:
    """The hand-off map holds every step 1-3 part: the activities and daysin files of every municipality in
    the release's days/ table, the population file of every municipality in persons/, and the three facts
    and counts files. (The release's MANIFEST.sha256 holds no step 1-3 file, so only this map can show it.)"""
    required: list[str] = [
        "facts/population_facts.json",
        "facts/person_facts.json",
        f"days/{run_number}/activity_counts.json",
    ]
    day_cities = sorted(
        m.group(1) for m in (_DAYS_REL_RE.fullmatch(rel) for rel in manifest) if m is not None
    )
    if not day_cities:
        raise ValueError(f"{label} {MANIFEST} has no days/ entries")
    for city in day_cities:
        act_dir = f"days/{run_number}/activities/{city[:2]}"
        required += [f"{act_dir}/activities_{city}.csv", f"{act_dir}/daysin_{city}.csv"]
    for city in sorted(_persons_cities(manifest)):
        required.append(f"population/{city[:2]}/population_{city}.csv")
    missing = [rel for rel in required if rel not in handoff]
    if missing:
        raise ValueError(
            f"{label}: run_facts.json hand-off hashes lack {', '.join(missing)}, so the step 1-3 "
            f"hand-off cannot be shown identical for both runs"
        )


def _verify_same_people_and_handoff(
    before: Path,
    after: Path,
    b_manifest: dict[str, str],
    a_manifest: dict[str, str],
    b_facts: dict,
    a_facts: dict,
) -> None:
    for prefix in ("households/", "persons/"):
        b_entries = {k: v for k, v in b_manifest.items() if k.startswith(prefix)}
        a_entries = {k: v for k, v in a_manifest.items() if k.startswith(prefix)}
        if not b_entries:
            raise ValueError(f"before ({before}) {MANIFEST} has no {prefix} entries")
        if not a_entries:
            raise ValueError(f"after ({after}) {MANIFEST} has no {prefix} entries")
        if b_entries != a_entries:
            diffs = [
                rel
                for rel in sorted(set(b_entries) | set(a_entries))
                if b_entries.get(rel) != a_entries.get(rel)
            ]
            raise ValueError(
                f"Runs do not hold the same people: {prefix} manifest entries differ at "
                f"{', '.join(diffs)}"
            )

    b_seed, a_seed = b_facts.get("population_seed"), a_facts.get("population_seed")
    if (
        isinstance(b_seed, bool)
        or isinstance(a_seed, bool)
        or not isinstance(b_seed, int)
        or not isinstance(a_seed, int)
        or b_seed != a_seed
    ):
        raise ValueError(f"population_seed differs: before={b_seed!r}, after={a_seed!r}")

    b_rn, a_rn = b_facts.get("run_number"), a_facts.get("run_number")
    if (
        isinstance(b_rn, bool)
        or isinstance(a_rn, bool)
        or not isinstance(b_rn, int)
        or not isinstance(a_rn, int)
        or b_rn != a_rn
    ):
        raise ValueError(f"run_number differs: before={b_rn!r}, after={a_rn!r}")

    b_frac, a_frac = b_facts.get("sampling_fraction"), a_facts.get("sampling_fraction")
    if (
        isinstance(b_frac, bool)
        or isinstance(a_frac, bool)
        or not isinstance(b_frac, (int, float))
        or not isinstance(a_frac, (int, float))
        or not math.isfinite(float(b_frac))
        or not math.isfinite(float(a_frac))
        or abs(float(b_frac) - float(a_frac)) > 1e-12
    ):
        raise ValueError(f"sampling_fraction differs: before={b_frac!r}, after={a_frac!r}")

    b_handoff = _extract_handoff_map(b_facts, "before")
    a_handoff = _extract_handoff_map(a_facts, "after")
    if b_handoff is None and a_handoff is None:
        raise ValueError(
            "Neither release records its step 1-3 hand-off hashes (handoff_sha256 / reused.files) in "
            "run_facts.json, so the activities hand-off cannot be shown identical for both runs"
        )
    if (b_handoff is None) != (a_handoff is None):
        raise ValueError(
            "Hand-off hashes (handoff_sha256 / reused.files) are present in only one release"
        )
    for label, handoff, manifest in (("before", b_handoff, b_manifest), ("after", a_handoff, a_manifest)):
        _require_handoff_parts(label, handoff, manifest, b_rn)
    if b_handoff is not None and a_handoff is not None and b_handoff != a_handoff:
        diffs = [
            rel
            for rel in sorted(set(b_handoff) | set(a_handoff))
            if b_handoff.get(rel) != a_handoff.get(rel)
        ]
        raise ValueError(
            f"Runs do not share an identical hand-off: hashes differ at {', '.join(diffs)}"
        )


def _is_count(value: object) -> bool:
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0


def _persons_cities(manifest: dict[str, str]) -> set[str]:
    cities: set[str] = set()
    for rel in manifest:
        m = _PERSONS_REL_RE.fullmatch(rel)
        if m is not None:
            cities.add(m.group(1))
    return cities


def _aggregate_failures(
    facts: dict, label: str, cities: set[str]
) -> tuple[dict[str, int], dict[str, dict[str, int]]]:
    """Sum run_facts.json counts over municipalities. A missing or malformed counts field is an error
    naming the run and the field; only a reason absent from a well-formed map counts as 0."""

    def bad(field: str, problem: str) -> ValueError:
        return ValueError(f"{label}: run_facts.json field {field} {problem}")

    by_reason: dict[str, int] = {}
    by_car: dict[str, dict[str, int]] = {}
    counts = facts.get("counts")
    if not isinstance(counts, dict):
        raise bad("counts", "is missing or not a JSON object of municipalities")
    missing = sorted(cities - set(counts))
    if missing:
        raise bad("counts", f"has no entry for municipality {', '.join(missing)} of persons/")
    for city in sorted(counts):
        entry = counts[city]
        field = f"counts.{city}"
        if not isinstance(entry, dict):
            raise bad(field, "is not a JSON object")
        failures = entry.get("failures")
        if not isinstance(failures, dict):
            raise bad(f"{field}.failures", "is missing or not a JSON object")
        car_split = entry.get("failures_by_car_access")
        if not isinstance(car_split, dict):
            raise bad(f"{field}.failures_by_car_access", "is missing or not a JSON object")
        if set(car_split) != set(failures):
            raise bad(
                f"{field}.failures_by_car_access",
                f"has reasons {sorted(car_split)}, but {field}.failures has {sorted(failures)}",
            )
        for reason, n in failures.items():
            if not _is_count(n):
                raise bad(f"{field}.failures.{reason}", f"is {n!r}, not a whole number >= 0")
            by_reason[reason] = by_reason.get(reason, 0) + n
        for reason, split in car_split.items():
            if (
                not isinstance(split, dict)
                or set(split) != {"0", "1"}
                or not all(_is_count(v) for v in split.values())
            ):
                raise bad(
                    f"{field}.failures_by_car_access.{reason}",
                    f"is {split!r}, not {{'0': n, '1': n}} with whole numbers >= 0",
                )
            cur = by_car.setdefault(reason, {"0": 0, "1": 0})
            cur["0"] += split["0"]
            cur["1"] += split["1"]
    return by_reason, by_car


def _canonical_sha256(value: object) -> str:
    return hashlib.sha256(
        json.dumps(value, sort_keys=True, separators=(",", ":")).encode("utf-8")
    ).hexdigest()


def _run_provenance(facts: dict) -> dict:
    """generating_code.commit, classes_sha256, a hash of inputs, and the settings.resolved that are not
    trip-step-only (run_tables_pipeline.is_trip_step_only_setting); None where the release lacks one."""
    gen = facts.get("generating_code")
    commit = gen.get("commit") if isinstance(gen, dict) else None
    classes = facts.get("classes_sha256")
    inputs = facts.get("inputs")
    settings = facts.get("settings")
    resolved = settings.get("resolved") if isinstance(settings, dict) else None
    non_trip = (
        {k: v for k, v in sorted(resolved.items()) if not is_trip_step_only_setting(k)}
        if isinstance(resolved, dict)
        else None
    )
    return {
        "commit": commit if isinstance(commit, str) and commit else None,
        "classes_sha256": classes if isinstance(classes, str) and classes else None,
        "inputs_sha256": _canonical_sha256(inputs) if isinstance(inputs, dict) else None,
        "non_trip_settings": non_trip,
        "non_trip_settings_sha256": _canonical_sha256(non_trip) if non_trip is not None else None,
    }


def _compare_provenance(b_facts: dict, a_facts: dict) -> dict:
    """Each run's provenance and what differs; a value missing from either run is never 'same'."""
    b_prov, a_prov = _run_provenance(b_facts), _run_provenance(a_facts)
    out: dict = {}
    for name in ("commit", "classes_sha256", "inputs_sha256", "non_trip_settings_sha256"):
        b_val, a_val = b_prov[name], a_prov[name]
        out[name] = {"before": b_val, "after": a_val, "same": b_val is not None and b_val == a_val}
    b_set, a_set = b_prov["non_trip_settings"], a_prov["non_trip_settings"]
    out["non_trip_settings"] = {"before": b_set, "after": a_set}
    differ: dict[str, dict] = {}
    if b_set is not None and a_set is not None:
        for key in sorted(set(b_set) | set(a_set)):
            if b_set.get(key) != a_set.get(key):
                differ[key] = {"before": b_set.get(key), "after": a_set.get(key)}
    out["non_trip_settings_differ"] = differ
    return out


def _metric_entry(
    before_val: float | None,
    after_val: float | None,
    reference: float | None = None,
) -> dict:
    if before_val is None or after_val is None:
        diff = None
    elif isinstance(before_val, int) and isinstance(after_val, int):
        diff = after_val - before_val
    else:
        diff = float(after_val) - float(before_val)
    out = {
        "before": before_val,
        "after": after_val,
        "diff": diff,
    }
    if reference is not None:
        out["reference"] = reference
    return out


def compare(before: Path, after: Path) -> dict:
    """Compare two ppflow_tables_v1 engine releases or report-only folders on the same people."""
    before = Path(before)
    after = Path(after)
    if before.resolve() == after.resolve() or (
        before.is_dir() and after.is_dir() and os.path.samefile(before, after)
    ):
        raise ValueError(
            f"before ({before}) and after ({after}) are the same folder; "
            f"a run compared with itself shows no difference by construction"
        )
    b_manifest, b_facts = _verify_and_load_release(before, "before")
    a_manifest, a_facts = _verify_and_load_release(after, "after")
    _verify_same_people_and_handoff(before, after, b_manifest, a_manifest, b_facts, a_facts)
    b_fail_reason, b_fail_car = _aggregate_failures(b_facts, "before", _persons_cities(b_manifest))
    a_fail_reason, a_fail_car = _aggregate_failures(a_facts, "after", _persons_cities(a_manifest))
    provenance = _compare_provenance(b_facts, a_facts)

    b_rep = tables_report.report(before)
    a_rep = tables_report.report(after)

    b_findings = chk.check_release(before, "engine", same_people_as=before)
    a_findings = chk.check_release(after, "engine", same_people_as=before)
    b_find_counts = Counter(f.check for f in b_findings)
    a_find_counts = Counter(f.check for f in a_findings)

    rows: list[dict] = []

    def add_row(
        metric: str,
        b_val: float | None,
        a_val: float | None,
        kind: str,
        reference: float | None = None,
    ) -> dict:
        entry = _metric_entry(b_val, a_val, reference=reference)
        rows.append(
            {
                "metric": metric,
                "kind": kind,
                "before": entry["before"],
                "after": entry["after"],
                "diff": entry["diff"],
                "reference": reference,
            }
        )
        return entry

    car_overall = add_row(
        "Car share of trips (overall)",
        b_rep["main_mode_share"]["car"],
        a_rep["main_mode_share"]["car"],
        "share",
        reference=CAR_SHARE_REFERENCE,
    )

    car_by_age: dict[str, dict] = {}
    for band in tables_report.AGE_BANDS:
        car_by_age[band] = add_row(
            f"Car share (age {band})",
            b_rep["car_share_by_age_band"][band],
            a_rep["car_share_by_age_band"][band],
            "share",
        )

    car_by_dist: dict[str, dict] = {}
    for d_cls in tables_report.DISTANCE_CLASSES:
        car_by_dist[d_cls] = add_row(
            f"Car share (distance {d_cls})",
            b_rep["car_share_by_distance_class"][d_cls],
            a_rep["car_share_by_distance_class"][d_cls],
            "share",
        )

    car_days = add_row(
        "Share of days with a car trip",
        b_rep["share_of_days_with_car_trip"],
        a_rep["share_of_days_with_car_trip"],
        "share",
    )

    main_modes: dict[str, dict] = {}
    for _, mode_name in tables_report.MAIN_MODE_ORDER:
        ref = CAR_SHARE_REFERENCE if mode_name == "car" else None
        main_modes[mode_name] = add_row(
            f"Main mode share: {mode_name}",
            b_rep["main_mode_share"][mode_name],
            a_rep["main_mode_share"][mode_name],
            "share",
            reference=ref,
        )

    trips_per_out = add_row(
        "Trips per person who goes out",
        b_rep["trips_per_person_who_goes_out"],
        a_rep["trips_per_person_who_goes_out"],
        "rate",
    )

    home_all_day = add_row(
        "Share at home all day",
        b_rep["share_at_home_all_day"],
        a_rep["share_at_home_all_day"],
        "share",
    )

    failures_total = add_row(
        "Failures (total)",
        sum(b_fail_reason.values()),
        sum(a_fail_reason.values()),
        "count",
    )
    failures_total_by_car_access = {
        ca: add_row(
            f"Failures (total, car_access={ca})",
            sum(split.get(ca, 0) for split in b_fail_car.values()),
            sum(split.get(ca, 0) for split in a_fail_car.values()),
            "count",
        )
        for ca in ("0", "1")
    }

    all_reasons = sorted(
        set(b_fail_reason) | set(a_fail_reason) | set(b_fail_car) | set(a_fail_car)
    )
    failures_by_reason: dict[str, dict] = {}
    failures_by_car_access: dict[str, dict[str, dict]] = {}
    for reason in all_reasons:
        failures_by_reason[reason] = add_row(
            f"Failure: {reason}",
            b_fail_reason.get(reason, 0),
            a_fail_reason.get(reason, 0),
            "count",
        )
        failures_by_car_access[reason] = {}
        for ca in ("0", "1"):
            failures_by_car_access[reason][ca] = add_row(
                f"Failure: {reason} (car_access={ca})",
                b_fail_car.get(reason, {}).get(ca, 0),
                a_fail_car.get(reason, {}).get(ca, 0),
                "count",
            )

    checker_by_check: dict[str, dict] = {}
    for chk_num in CHECK_NUMBERS:
        checker_by_check[chk_num] = add_row(
            f"Checker findings: check {chk_num}",
            int(b_find_counts.get(chk_num, 0)),
            int(a_find_counts.get(chk_num, 0)),
            "count",
        )
    checker_by_check["total"] = add_row(
        "Checker findings: total",
        len(b_findings),
        len(a_findings),
        "count",
    )

    return {
        "before": str(before),
        "after": str(after),
        "provenance": provenance,
        "car_share_overall": car_overall,
        "car_share_by_age_band": car_by_age,
        "car_share_by_distance_class": car_by_dist,
        "share_of_days_with_car_trip": car_days,
        "main_mode_share": main_modes,
        "trips_per_person_who_goes_out": trips_per_out,
        "share_at_home_all_day": home_all_day,
        "failures_total": failures_total,
        "failures_total_by_car_access": failures_total_by_car_access,
        "failures_by_reason": failures_by_reason,
        "failures_by_car_access": failures_by_car_access,
        "checker_findings_by_check": checker_by_check,
        "rows": rows,
    }


def _fmt_val(val: float | None, kind: str) -> str:
    if val is None:
        return "—"
    if kind == "share":
        return f"{float(val) * 100.0:.2f}%"
    if kind == "rate":
        return f"{float(val):.4f}"
    return f"{int(val):d}"


def _fmt_diff(val: float | None, kind: str) -> str:
    if val is None:
        return "—"
    if kind == "share":
        pp = float(val) * 100.0
        if abs(pp) < 1e-12:
            pp = 0.0
        return f"{pp:+.2f} pp"
    if kind == "rate":
        d = float(val)
        if abs(d) < 1e-12:
            d = 0.0
        return f"{d:+.4f}"
    n = int(val)
    return "0" if n == 0 else f"{n:+d}"


def _format_provenance(prov: dict) -> list[str]:
    def shown(val: object) -> str:
        return "missing" if val is None else str(val)

    lines = [
        "| Provenance | Before | After | Same |",
        "|---|---|---|---|",
    ]
    for name, label in (
        ("commit", "generating_code.commit"),
        ("classes_sha256", "classes_sha256"),
        ("inputs_sha256", "inputs (sha256 of the inputs map)"),
        ("non_trip_settings_sha256", "non-trip settings (sha256)"),
    ):
        row = prov[name]
        same = "yes" if row["same"] else "no"
        lines.append(f"| {label} | {shown(row['before'])} | {shown(row['after'])} | {same} |")
    differ = prov["non_trip_settings_differ"]
    if differ:
        listed = "; ".join(
            f"{key} ({shown(vals['before'])} -> {shown(vals['after'])})" for key, vals in differ.items()
        )
        lines += ["", f"Non-trip settings that differ: {listed}"]
    elif prov["non_trip_settings"]["before"] is None or prov["non_trip_settings"]["after"] is None:
        lines += ["", "Non-trip settings that differ: unknown (settings.resolved is missing)"]
    else:
        lines += ["", "Non-trip settings that differ: none"]
    return lines + [""]


def format_markdown(result: dict) -> str:
    lines = _format_provenance(result["provenance"]) + [
        "| Metric | Before | After | Diff | Reference |",
        "|---|---:|---:|---:|---:|",
    ]
    for row in result["rows"]:
        kind = row["kind"]
        ref_str = _fmt_val(row["reference"], "share") if row["reference"] is not None else "—"
        lines.append(
            f"| {row['metric']} "
            f"| {_fmt_val(row['before'], kind)} "
            f"| {_fmt_val(row['after'], kind)} "
            f"| {_fmt_diff(row['diff'], kind)} "
            f"| {ref_str} |"
        )
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Compare two ppflow_tables_v1 engine releases on the same people and hand-off."
    )
    parser.add_argument("before", type=Path, help="path to the 'before' release/report folder")
    parser.add_argument("after", type=Path, help="path to the 'after' release/report folder")
    parser.add_argument("--json", action="store_true", help="print JSON instead of Markdown table")
    args = parser.parse_args(argv)

    try:
        res = compare(args.before, args.after)
    except (ValueError, OSError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    if args.json:
        print(json.dumps(res, indent=2, sort_keys=True))
    else:
        sys.stdout.write(format_markdown(res))
    return 0


if __name__ == "__main__":
    sys.exit(main())
