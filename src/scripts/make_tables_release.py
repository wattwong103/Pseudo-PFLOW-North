#!/usr/bin/env python3
"""
make_tables_release.py -- assemble and verify an immutable ppflow_tables_v1 release
(or a -BASELINE-NOT-A-RELEASE report folder when report_only=True) from a V3.3 run folder.

Pure stdlib.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
from collections import Counter
from pathlib import Path

_SCRIPTS_DIR = str(Path(__file__).resolve().parent)
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

from check_tables_release import Finding, _finding_line, check_release  # noqa: E402
import merge_activity  # noqa: E402
from run_tables_pipeline import (  # noqa: E402
    PIPELINE_PROPS_FILE,
    START_FILE,
    check_not_forbidden_tree,
    parse_properties_file,
    resolve_real_ancestors,
    strip_url_userinfo,
)
import tables_report  # noqa: E402
from tables_schema import LAYOUT  # noqa: E402

MANIFEST = "MANIFEST.sha256"
RUN_FACTS = "run_facts.json"
BASELINE_SUFFIX = "-BASELINE-NOT-A-RELEASE"
CREDENTIAL_SUBSTRINGS = ("pass", "user", "token", "secret", "cookie", "key")
BUNDLED_DIR = Path(__file__).resolve().parent / LAYOUT
FALLBACK_REPO_ROOT = Path(__file__).resolve().parents[2]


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
    lower = name.lower()
    return any(sub in lower for sub in CREDENTIAL_SUBSTRINGS)


def _check_not_in_releases(path: Path) -> None:
    norm = Path(os.path.abspath(os.path.expanduser(str(path))))
    real = resolve_real_ancestors(norm)
    for candidate in (norm, real):
        lowered = [p.lower() for p in candidate.parts]
        for i in range(len(lowered) - 1):
            if lowered[i : i + 2] == ["10_people", "releases"]:
                raise ValueError(
                    f"report_only destination ({path}) must not be at or inside 10_people/releases"
                )


def _check_not_in_census_person(path: Path) -> None:
    norm = Path(os.path.abspath(os.path.expanduser(str(path))))
    real = resolve_real_ancestors(norm)
    for candidate in (norm, real):
        lowered = [p.lower() for p in candidate.parts]
        for i in range(len(lowered) - 2):
            if lowered[i : i + 3] == ["data", "census", "person"]:
                raise ValueError(
                    f"dest_root ({path}) must not be at or inside data/census/person"
                )


def _copy_table_tree(src_table_dir: Path, dst_table_dir: Path) -> set[str]:
    cities: set[str] = set()
    if not src_table_dir.is_dir():
        raise FileNotFoundError(f"Missing required table directory: {src_table_dir}")
    table_name = src_table_dir.name
    prefix = f"{table_name}_"
    for pref_dir in sorted(src_table_dir.iterdir()):
        if not pref_dir.is_dir():
            continue
        for src_file in sorted(pref_dir.iterdir()):
            if not src_file.is_file() or not src_file.name.endswith(".csv"):
                continue
            if src_file.name.startswith(prefix):
                cities.add(src_file.name[len(prefix) : -len(".csv")])
            dst_file = dst_table_dir / pref_dir.name / src_file.name
            dst_file.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src_file, dst_file)
    return cities


def _load_layered_properties(
    repo: Path, run_dir: Path, prefecture: int | None = None
) -> tuple[dict[str, str], dict[str, str]]:
    """Return (all_layered_props, repo_owned_layered_props).

    all_layered_props falls back to FALLBACK_REPO_ROOT/src/main/resources/config.properties
    for model setting defaults when a synthetic test repo has no config.properties of its own.
    repo_owned_layered_props reads ONLY config files inside repo and run_dir so synthetic test
    repos never inherit real workspace paths from FALLBACK_REPO_ROOT.
    """
    layered: dict[str, str] = {}
    repo_owned: dict[str, str] = {}

    repo_base = repo / "src" / "main" / "resources" / "config.properties"
    fallback_base = FALLBACK_REPO_ROOT / "src" / "main" / "resources" / "config.properties"
    if repo_base.is_file():
        parsed = parse_properties_file(repo_base)
        layered.update(parsed)
        repo_owned.update(parsed)
    elif fallback_base.is_file():
        layered.update(parse_properties_file(fallback_base))

    if prefecture is not None and int(prefecture) > 0:
        pref_name = f"config.pref.{int(prefecture)}.properties"
        repo_pref = repo / "src" / "main" / "resources" / pref_name
        fallback_pref = FALLBACK_REPO_ROOT / "src" / "main" / "resources" / pref_name
        if repo_pref.is_file():
            parsed = parse_properties_file(repo_pref)
            layered.update(parsed)
            repo_owned.update(parsed)
        elif fallback_pref.is_file():
            layered.update(parse_properties_file(fallback_pref))

    local_cfg = repo / "src" / "main" / "resources" / "config.local.properties"
    if local_cfg.is_file():
        parsed = parse_properties_file(local_cfg)
        layered.update(parsed)
        repo_owned.update(parsed)

    pipe_cfg = run_dir / PIPELINE_PROPS_FILE
    if pipe_cfg.is_file():
        parsed = parse_properties_file(pipe_cfg)
        layered.update(parsed)
        repo_owned.update(parsed)
    return layered, repo_owned


def _build_settings(layered_props: dict[str, str]) -> tuple[dict, dict[str, int], dict[str, str]]:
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
    }

    resolved: dict[str, str] = {}
    withheld: list[str] = []
    limits: dict[str, int] = {}
    zero_transit_reasons: dict[str, str] = {}

    for key in sorted(layered_props):
        val = layered_props[key]
        if _is_credential_key(key):
            withheld.append(key)
            continue
        if key.startswith("limit.") and len(key) > len("limit."):
            limits[key[len("limit.") :]] = int(val.strip())
        if key.startswith("zero.transit.reason.") and len(key) > len("zero.transit.reason."):
            zero_transit_reasons[key[len("zero.transit.reason.") :]] = val.strip()
        if key in path_keys:
            continue
        resolved[key] = val

    canonical_resolved = json.dumps(resolved, sort_keys=True, separators=(",", ":")).encode("utf-8")
    settings = {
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
    return settings, limits, zero_transit_reasons


def _expand_pflow_home(raw: str) -> str:
    value = raw.strip()
    if "${PFLOW_HOME}" in value:
        value = value.replace("${PFLOW_HOME}", merge_activity.default_pflow_home())
    return value


def _collect_input_hashes(repo_props: dict[str, str]) -> dict[str, str]:
    """Hash input tables and household files from repo/run layered config (with ${PFLOW_HOME} expanded)."""
    hashes: dict[str, str] = {}
    census_raw = repo_props.get("v33.census.root") or repo_props.get("legacy.stat.root")
    if census_raw and census_raw.strip():
        census_dir = Path(_expand_pflow_home(census_raw))
        if census_dir.is_dir():
            for rate_name in (
                "pre_labor_rate.csv",
                "pre_holiday_rate.csv",
                "pre_enrollment_rate.csv",
            ):
                p = census_dir / rate_name
                if p.is_file():
                    hashes[f"census/{rate_name}"] = _sha256(p)
            kaj = census_dir / "kajiwara"
            if kaj.is_dir():
                for p in sorted(kaj.iterdir()):
                    if p.is_file() and p.name.endswith(".csv"):
                        hashes[f"census/kajiwara/{p.name}"] = _sha256(p)

    input_raw = repo_props.get("inputDir")
    input_dir: Path | None = None
    if input_raw and input_raw.strip():
        input_dir = Path(_expand_pflow_home(input_raw))
    else:
        root_raw = repo_props.get("root")
        if root_raw and root_raw.strip():
            input_dir = Path(_expand_pflow_home(root_raw)) / "processing"

    if input_dir is not None and input_dir.is_dir():
        for p in sorted(input_dir.rglob("*")):
            if p.is_file():
                rel = p.relative_to(input_dir).as_posix()
                hashes[f"input/{rel}"] = _sha256(p)
    return dict(sorted(hashes.items()))


def _load_disclosures(repo: Path) -> list[dict]:
    for cand in (
        repo / "src" / "main" / "resources" / "v33_disclosures.json",
        FALLBACK_REPO_ROOT / "src" / "main" / "resources" / "v33_disclosures.json",
    ):
        if cand.is_file():
            return json.loads(cand.read_text(encoding="utf-8"))
    return []


def _merge_city_counts(
    cities: list[str],
    person_facts: dict,
    activity_counts: dict,
    trip_counts: dict,
) -> dict[str, dict]:
    merged: dict[str, dict] = {}
    trip_cities = trip_counts.get("cities", {}) if isinstance(trip_counts, dict) else {}
    trip_failure_counts = trip_counts.get("counts", {}) if isinstance(trip_counts, dict) else {}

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

        t_city = trip_cities.get(city, {}) if isinstance(trip_cities, dict) else {}
        merged[city] = {
            "anchors_unresolved": dict(sorted(anchors_map.get(city, {}).items())),
            "failures": dict(sorted(failures.items())),
            "failures_by_car_access": dict(sorted(by_car.items())),
            "largest_time_s": int(t_city.get("largest_time_s", 0)),
            "legs_by_mode": dict(sorted(t_city.get("legs_by_mode", {}).items())),
            "notes": dict(sorted(notes.items())),
            "persons_ending_away_from_home": int(t_city.get("persons_ending_away_from_home", 0)),
            "persons_home_all_day": int(t_city.get("persons_home_all_day", 0)),
            "trips_by_mode": dict(sorted(t_city.get("trips_by_mode", {}).items())),
        }
    return merged


def _verify_git_provenance(start_facts: dict, repo_override: Path | None) -> Path:
    gen_code = start_facts.get("generating_code")
    if not isinstance(gen_code, dict):
        raise ValueError("run_facts.start.json is missing generating_code")
    if gen_code.get("clean") is not True:
        raise ValueError(
            "Refusing release: generating_code.clean is false in run_facts.start.json (dirty working tree)"
        )

    repo = (
        Path(repo_override)
        if repo_override is not None
        else Path(start_facts["repo_dir"])
        if "repo_dir" in start_facts
        else FALLBACK_REPO_ROOT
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
) -> Path:
    """Assemble a ppflow_tables_v1 release (or baseline report folder) and run check_release."""
    run_dir = Path(run_dir)
    dest_root = Path(dest_root)
    check_not_forbidden_tree(run_dir, "run_dir")
    _check_not_in_census_person(dest_root)
    if report_only:
        _check_not_in_releases(dest_root)

    if trip_step not in ("plain", "routed"):
        raise ValueError(f"trip_step must be 'plain' or 'routed', got {trip_step!r}")
    if (
        not name
        or name.strip() != name
        or name in (".", "..")
        or "/" in name
        or "\\" in name
    ):
        raise ValueError(f"Invalid release name: {name!r}")

    target_name = f"{name}{BASELINE_SUFFIX}" if report_only else name
    release_dir = dest_root / target_name
    _check_not_in_census_person(dest_root / name)
    _check_not_in_census_person(release_dir)
    if report_only:
        _check_not_in_releases(dest_root / name)
        _check_not_in_releases(release_dir)

    start_file = run_dir / START_FILE
    if not start_file.is_file():
        raise FileNotFoundError(f"Missing {START_FILE} in {run_dir}")
    start_facts = json.loads(start_file.read_text(encoding="utf-8"))
    resolved_repo = _verify_git_provenance(start_facts, repo)

    if release_dir.exists() or (dest_root / name).exists():
        raise FileExistsError(f"Target release folder already exists under {dest_root}: {target_name}")

    person_facts_path = run_dir / "facts" / "person_facts.json"
    if not person_facts_path.is_file():
        raise FileNotFoundError(f"Missing {person_facts_path}")
    person_facts = json.loads(person_facts_path.read_text(encoding="utf-8"))

    day_dir = run_dir / "days" / str(run_number)
    act_counts_path = day_dir / "activity_counts.json"
    activity_counts = (
        json.loads(act_counts_path.read_text(encoding="utf-8"))
        if act_counts_path.is_file()
        else {}
    )
    trip_counts_path = day_dir / trip_step / "trip_counts.json"
    if not trip_counts_path.is_file():
        raise FileNotFoundError(f"Missing {trip_counts_path}")
    trip_counts = json.loads(trip_counts_path.read_text(encoding="utf-8"))

    population_seed = int(start_facts["population_seed"])
    sampling_fraction = float(start_facts["sampling_fraction"])
    if int(person_facts["population_seed"]) != population_seed:
        raise ValueError("population_seed mismatch between start file and person_facts.json")
    if abs(float(person_facts["sampling_fraction"]) - sampling_fraction) > 1e-12:
        raise ValueError("sampling_fraction mismatch between start file and person_facts.json")

    prefecture = start_facts.get("prefecture")
    layered_props, repo_props = _load_layered_properties(
        resolved_repo, run_dir, int(prefecture) if prefecture is not None else None
    )
    layered_props["run.number"] = str(int(run_number))
    settings, limits, zero_transit_reasons = _build_settings(layered_props)
    inputs = _collect_input_hashes(repo_props)
    disclosures = _load_disclosures(resolved_repo)

    release_dir.mkdir(parents=True, exist_ok=False)
    try:
        hh_cities = _copy_table_tree(run_dir / "tables" / "households", release_dir / "households")
        p_cities = _copy_table_tree(run_dir / "tables" / "persons", release_dir / "persons")
        step_tables_dir = day_dir / trip_step / "tables"
        for tbl in ("days", "stays", "trips", "legs"):
            _copy_table_tree(step_tables_dir / tbl, release_dir / tbl)
        if trip_step == "routed":
            _copy_table_tree(step_tables_dir / "offers", release_dir / "offers")

        shutil.copyfile(BUNDLED_DIR / "schema.engine.json", release_dir / "schema.json")
        shutil.copyfile(BUNDLED_DIR / "codes.json", release_dir / "codes.json")

        cities = sorted(hh_cities | p_cities)
        merged_counts = _merge_city_counts(cities, person_facts, activity_counts, trip_counts)
        rep = tables_report.report(release_dir)

        check_nums = [str(i) for i in range(1, 9 if same_people_as is not None else 8)]
        gen_code_clean = {
            "branch": start_facts["generating_code"]["branch"],
            "clean": start_facts["generating_code"]["clean"],
            "commit": start_facts["generating_code"]["commit"],
            "repository": strip_url_userinfo(str(start_facts["generating_code"]["repository"])),
        }

        facts: dict = {
            "checks": {n: "PASS" for n in check_nums},
            "counts": merged_counts,
            "disclosures": disclosures,
            "generating_code": gen_code_clean,
            "inputs": inputs,
            "java_version": start_facts.get("java_version", "unknown"),
            "layout": LAYOUT,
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

        _write_json(release_dir / RUN_FACTS, facts)
        _write_manifest(release_dir)

        findings = check_release(release_dir, "engine", same_people_as)
        if not report_only:
            if findings:
                shutil.rmtree(release_dir)
                raise ReleaseCheckError(findings)
            return release_dir

        by_check = Counter(f.check for f in findings)
        facts["baseline_findings"] = {k: by_check[k] for k in sorted(by_check)}
        facts["checks"] = {
            n: (f"FAIL ({by_check[n]})" if n in by_check else "PASS") for n in check_nums
        }
        _write_json(release_dir / RUN_FACTS, facts)
        _write_manifest(release_dir)
        return release_dir
    except Exception:
        if release_dir.exists():
            shutil.rmtree(release_dir, ignore_errors=True)
        raise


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
    parser.add_argument("--report-only", action="store_true")
    parser.add_argument("--repo", type=Path, default=None)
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
