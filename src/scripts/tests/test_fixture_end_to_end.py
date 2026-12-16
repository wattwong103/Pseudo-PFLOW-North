"""End-to-end test running all four Java steps via run_tables_pipeline.py on fixture_v33 (S2 Task 15)."""
from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
from collections import Counter
from pathlib import Path

import check_tables_release as chk
import make_tables_release
import pytest
import run_tables_pipeline

REPO_ROOT = Path(__file__).resolve().parents[3]
BASELINE_EXPECTED_PATH = (
    REPO_ROOT
    / "src"
    / "test"
    / "resources"
    / "fixture_v33_expected"
    / "baseline_findings_by_kind.json"
)

# Every check-4, check-5, and check-6 finding allowed on the un-repaired S2 plain baseline.
# Each pattern matches one full checker message from check_tables_release.py and cannot match another.
EXPECTED_S2_CHECK_4_KINDS: dict[str, re.Pattern[str]] = {
    # Task 13 (times out of order); repaired by S3 DayClock.
    "stay_end_before_start": re.compile(
        r"^end_s -?\d+ is before start_s -?\d+$"
    ),
    # Task 13 (zero-second trips between different points); repaired by S3 1-second floor.
    "zero_second_trip": re.compile(
        r"^arr_s -?\d+ is less than a second after dep_s -?\d+; "
        r"a move between two places takes at least one second$"
    ),
    # Task 13 (zero-second legs between different points); repaired by S3 1-second floor.
    "zero_second_leg": re.compile(
        r"^the leg takes no time \(dep_s = arr_s = -?\d+\) between two points, "
        r"\(-?[0-9.]+, -?[0-9.]+\) and \(-?[0-9.]+, -?[0-9.]+\); "
        r"a leg may take no time only where its two points are the same$"
    ),
    # Task 13 (times out of order: negative departure before midnight only; never an arrival above max_time_s);
    # repaired by S3 DayClock.
    "negative_departure_time": re.compile(
        r"^dep_s -\d+ is outside 0 \.\. settings\.max_time_s \(\d+\)$"
    ),
    # Task 13 (times out of order: stay ending at a negative departure before midnight, never above max_time_s);
    # repaired by S3 DayClock.
    "negative_stay_end_time": re.compile(
        r"^end_s -\d+ is outside 0 \.\. settings\.max_time_s \(\d+\)$"
    ),
    # Task 13 (times out of order: intermediate rail leg arriving before midnight on a negative departure,
    # never an arrival above max_time_s); repaired by S3 DayClock.
    "negative_leg_arrival_time": re.compile(
        r"^arr_s -\d+ is outside 0 \.\. settings\.max_time_s \(\d+\)$"
    ),
}

EXPECTED_S2_CHECK_5_KINDS: dict[str, re.Pattern[str]] = {
    # Task 13 (empty car_role on car trips); repaired to 0 by S3 Task 3 (C5).
    "empty_car_role_on_trip": re.compile(
        r"^car_role None on a trip of mode 3; car_role is filled exactly when the mode is 3 \(car\)$"
    ),
    # Task 13 (empty car_role on car legs); repaired to 0 by S3 Task 3 (C5).
    "empty_car_role_on_leg": re.compile(
        r"^car_role None on a leg of mode 3; car_role is filled exactly when the mode is 3 \(car\)$"
    ),
    # Surfaced once car_role is populated in S3 Task 3 (C5); repaired to 0 by S3 Task 4a (C2).
    "driver_without_car_access": re.compile(
        r"^car as driver, but the person's car_access is \d+$"
    ),
    "driver_below_driving_age": re.compile(
        r"^car as driver at age \d+, below settings\.driving_age \d+$"
    ),
    # Surfaced once car_role is populated in S3 Task 3 (C5); repaired to 0 by S3 Task 4b (C3).
    "passenger_without_household_car": re.compile(
        r"^car as passenger, but no other member of household \S+ has a car "
        r"\(car_members \d+, the person's own car_access \d+\)$"
    ),
    # Surfaced once car_role is populated in S3 Task 3 (C5); repaired by S3 Task 8 (motorbike age limit).
    "motorbike_below_motorbike_age": re.compile(
        r"^motorbike at age \d+, below settings\.motorbike_age \d+$"
    ),
    # Repaired by S3 Task 8 (cycling age limit).
    "bicycle_below_cycling_age": re.compile(
        r"^bicycle at age \d+, below settings\.cycling_age \d+$"
    ),
    # Repaired by S3 Task 8 (outbound walk distance cap).
    "walk_over_max_walk_m": re.compile(
        r"^a walk of straight_m [0-9]+(?:\.[0-9]+)?, over settings\.max_walk_m [0-9]+(?:\.[0-9]+)?$"
    ),
    # Repaired by S3 Task 8 (rail service hours gate).
    "rail_before_service_start": re.compile(
        r"^rail departing at -?\d+, before settings\.train_service_start_s \d+, on the plain step$"
    ),
    # Repaired to 0 by S3 Task 5 (VehicleRule).
    "round_own_vehicle_not_on_every_trip": re.compile(
        r"^the round of trips \d+(?:, \d+)* uses (?:bicycle|driver|motorbike)"
        r"(?:, (?:bicycle|driver|motorbike))* on some trips only; "
        r"an own vehicle taken from home is used on every trip of the round$"
    ),
    # Repaired to 0 by S3 Task 5 (FAR_END_OPTIONS).
    "far_end_own_vehicle": re.compile(
        r"^own vehicle \((?:bicycle|driver|motorbike)\) at the far end of a trip of mode (?:4|5|7); "
        r"a person's own vehicle is on the home side only$"
    ),
    # Repaired to 0 by S3 Task 5 (home-station vehicle pairing).
    "round_home_station_vehicle_mismatch": re.compile(
        r"^the round of trips \d+(?:, \d+)* takes (?:\[[^\]]+\]|no own vehicle) to "
        r"the home station and brings (?:\[[^\]]+\]|no own vehicle) back from it; "
        r"a vehicle left there is the one that brings the person home$"
    ),
}

EXPECTED_S2_CHECK_6_KINDS: dict[str, re.Pattern[str]] = {
    # No limit set yet: S2 sets no limit.* setting, so every failure reason triggers check 6's "no limit" finding.
    "failure_reason_without_limit": re.compile(
        r"^\d+ failures of reason '[^']+', which has no limit in limits$"
    ),
}

EXPECTED_S2_KINDS_BY_CHECK: dict[str, dict[str, re.Pattern[str]]] = {
    "4": EXPECTED_S2_CHECK_4_KINDS,
    "5": EXPECTED_S2_CHECK_5_KINDS,
    "6": EXPECTED_S2_CHECK_6_KINDS,
}


def _prepare_clean_metadata_repo(dest: Path) -> Path:
    """Use REPO_ROOT directly when clean; otherwise snapshot resources into a clean temp git repo."""
    status = subprocess.run(
        ["git", "status", "--porcelain"],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    if status.returncode == 0 and status.stdout.strip() == "":
        return REPO_ROOT

    dest.mkdir(parents=True, exist_ok=True)
    (dest / ".gitignore").write_text(
        "target/\nsrc/main/resources/config.local.properties\n", encoding="utf-8"
    )
    res_dst = dest / "src" / "main" / "resources"
    res_dst.mkdir(parents=True, exist_ok=True)
    for name in ("config.properties", "v33_disclosures.json"):
        shutil.copyfile(REPO_ROOT / "src" / "main" / "resources" / name, res_dst / name)

    subprocess.run(["git", "init", "-b", "task/ppflow-v33-s2d"], cwd=dest, check=True, capture_output=True)
    subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=dest, check=True)
    subprocess.run(["git", "config", "user.name", "Test User"], cwd=dest, check=True)
    subprocess.run(["git", "add", "."], cwd=dest, check=True)
    subprocess.run(["git", "commit", "-m", "fixture snapshot"], cwd=dest, check=True, capture_output=True)
    shutil.copytree(REPO_ROOT / "target" / "classes", dest / "target" / "classes")
    return dest


def test_fixture_end_to_end(tmp_path):
    classes_dir = REPO_ROOT / "target" / "classes"
    if not classes_dir.is_dir():
        pytest.skip(f"{classes_dir} is absent; run 'mvn -o test-compile' before end-to-end test")

    clean_repo = _prepare_clean_metadata_repo(tmp_path / "clean_repo")
    repo_cp_entries = run_tables_pipeline.resolve_classpath(REPO_ROOT).split(os.pathsep)
    jar_entries = [p for p in repo_cp_entries if p.lower().endswith(".jar")]
    if clean_repo != REPO_ROOT or not (clean_repo / "target" / "deps-classpath.txt").is_file():
        (clean_repo / "target" / "deps-classpath.txt").write_text(
            os.pathsep.join(jar_entries) + "\n", encoding="utf-8"
        )
    classpath = os.pathsep.join([str(clean_repo / "target" / "classes"), *jar_entries])

    fixture_root = REPO_ROOT / "src" / "test" / "resources" / "fixture_v33"
    census_dir = (fixture_root / "census").resolve().as_posix() + "/"
    proc_dir = (fixture_root / "processing").resolve().as_posix() + "/"

    run_dir = tmp_path / "v33_e2e_run"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(clean_repo),
        "--classpath", classpath,
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", f"v33.census.root={census_dir}",
        "--set", f"legacy.stat.root={census_dir}",
        "--set", f"inputDir={proc_dir}",
        "--set", "car.13=0.220",
        "--set", "bike.13=0.194",
        "--set", "school.max.distance=5000",
        "--set", "pref.13=markov/fixture",
        "--set", "student1.includes.high_school.markov/fixture=false",
        "--set", "numThreads=2",
        "--set", "max.walk.distance=3000",
        "--set", "max.station.search.distance=5000",
        "--set", "bound.max_age=105",
        "--set", "bound.max_speed_mps.1=1.36",
        "--set", "bound.max_speed_mps.2=4.25",
        "--set", "bound.max_speed_mps.3=5.6667",
        "--set", "bound.max_speed_mps.4=9.0667",
        "--set", "bound.max_speed_mps.5=3.0317",
        "--run",
    ])
    assert rc == 0

    dest_root = tmp_path / "baseline_out"
    out_dir = make_tables_release.build(
        run_dir,
        1,
        "plain",
        dest_root,
        "v3.3-plain-20261207-fixture-s50",
        report_only=True,
        repo=clean_repo,
    )
    assert out_dir == dest_root / "v3.3-plain-20261207-fixture-s50-BASELINE-NOT-A-RELEASE"

    # North, 8 Dec 2026: the shipped road.prefs.13 lists Saitama, Chiba, Tokyo and Kanagawa; the fixture has only
    # Tokyo's bus-stop file, so the three neighbour files are recorded as missing and the run goes on.
    e2e_facts = json.loads((out_dir / "run_facts.json").read_text(encoding="utf-8"))
    assert e2e_facts["bus_stop_prefs"] == {"loaded": ["13"], "missing": ["11", "12", "14"]}

    findings = chk.check_release(out_dir, "engine")

    # Zero findings on checks 1, 2, 3, 4, 5, 7, and 8
    # (Check 4 repaired to 0 by S3 Task 6 DayClock; Check 5 repaired to 0 by S3 Tasks 3-5 & 8).
    for must_pass in ("1", "2", "3", "4", "5", "7", "8"):
        unexpected = [f for f in findings if f.check == must_pass]
        assert unexpected == [], f"Unexpected check-{must_pass} findings: {unexpected}"

    # Every finding of checks 4, 5, and 6 matches exactly one named S2 baseline kind.
    by_check: Counter[str] = Counter()
    by_kind: Counter[str] = Counter()
    for f in findings:
        by_check[f.check] += 1
        kinds = EXPECTED_S2_KINDS_BY_CHECK.get(f.check)
        assert kinds is not None, f"Unexpected finding on check {f.check}: {f}"
        matched = [kind for kind, pat in kinds.items() if pat.fullmatch(f.message)]
        assert len(matched) == 1, (
            f"Check-{f.check} finding matched {len(matched)} kinds ({matched}): {f}"
        )
        by_kind[f"{f.check}:{matched[0]}"] += 1

    actual_baseline = {
        "by_check": {k: by_check[k] for k in sorted(by_check)},
        "by_kind": {k: by_kind[k] for k in sorted(by_kind)},
    }

    if os.environ.get("PPFLOW_UPDATE_BASELINE") == "1":
        BASELINE_EXPECTED_PATH.parent.mkdir(parents=True, exist_ok=True)
        BASELINE_EXPECTED_PATH.write_text(
            json.dumps(actual_baseline, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        pytest.fail(
            f"Wrote {BASELINE_EXPECTED_PATH}; review and commit it, "
            f"then re-run without PPFLOW_UPDATE_BASELINE=1"
        )

    assert BASELINE_EXPECTED_PATH.is_file(), (
        f"Missing pinned baseline file {BASELINE_EXPECTED_PATH}; "
        f"run with PPFLOW_UPDATE_BASELINE=1 to generate it and commit the file"
    )
    expected_baseline = json.loads(BASELINE_EXPECTED_PATH.read_text(encoding="utf-8"))
    assert actual_baseline == expected_baseline, (
        f"Baseline findings drifted from {BASELINE_EXPECTED_PATH}.\n"
        f"Expected: {expected_baseline}\n"
        f"Actual:   {actual_baseline}\n"
        f"If intentional, re-run with PPFLOW_UPDATE_BASELINE=1 and commit the updated file."
    )

    facts = json.loads((out_dir / "run_facts.json").read_text(encoding="utf-8"))
    assert facts["baseline_findings"] == expected_baseline["by_check"]
    assert len(facts["inputs"]) > 0

    # Verify Part D and S2-fix disclosures are present in run_facts.json.
    disclosure_ids = {d["id"] for d in facts["disclosures"]}
    required_disclosures = {
        "X6",
        "X7",
        "X8",
        "S2-no-trip-resampling",
        "E3-tables-v1-daytype-by-point",
        "S2-12col-retired",
        "S2-trip-counts-ending-away",
        "S2-missing-mode-row",
        "S2-stay-trip-boundaries",
        "S3-time-order",
        "S3-timing-convention-open",
        "S3-hard-limits-and-fallback",
        "S3-trip-home-past-max-time",
        "S3-rail-waits-for-first-train",
    }
    assert required_disclosures.issubset(disclosure_ids), (
        f"Missing S2d/S2-fix disclosures: {required_disclosures - disclosure_ids}"
    )
