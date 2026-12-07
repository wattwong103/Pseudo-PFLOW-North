"""End-to-end test running all four Java steps via run_tables_pipeline.py on fixture_v33 (S2 Task 15)."""
from __future__ import annotations

from collections import Counter
import json
import shutil
import subprocess
from pathlib import Path

import pytest

import check_tables_release as chk
import make_tables_release
import run_tables_pipeline

REPO_ROOT = Path(__file__).resolve().parents[3]

# Every check-4 or check-5 finding allowed on the un-repaired S2 plain baseline (Task 13, line 371;
# repaired one rule at a time in Stage S3 Tasks 3-8).
EXPECTED_S2_CHECK_4_SUBSTRINGS = (
    "is before start_s",                       # stay times out of order before S3 DayClock
    "is less than a second after dep_s",       # zero-second trip before S3 1-second floor
    "takes no time (dep_s = arr_s",            # zero-second leg between two points
    "is outside 0 .. settings.max_time_s",     # negative departure before midnight
)

EXPECTED_S2_CHECK_5_SUBSTRINGS = (
    "car_role None on a trip of mode 3",       # empty car_role before S3 C5
    "car_role None on a leg of mode 3",        # empty car_role on car leg before S3 C5
    "below settings.cycling_age",              # cycling age gate added in S3 Task 8
    "over settings.max_walk_m",                # outbound walk cap added in S3 Task 8
    "before settings.train_service_start_s",   # rail hours gate added in S3 Task 8
    "an own vehicle taken from home is used on every trip of the round",  # S3 Task 4 VehicleRule
    "own vehicle (",                           # far-end station vehicle rule added in S3 Task 5
    "brings",                                  # home-station vehicle pairing added in S3 Task 5
)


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
    classpath = run_tables_pipeline.resolve_classpath(REPO_ROOT)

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
        "--set", "numThreads=2",
        "--set", "max.walk.distance=3000",
        "--set", "max.station.search.distance=5000",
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

    findings = chk.check_release(out_dir, "engine")
    by_check = Counter(f.check for f in findings)

    # Zero findings on checks 1, 2, 3, and 7 (including MANIFEST.sha256 verification under check 1!).
    for must_pass in ("1", "2", "3", "7"):
        unexpected = [f for f in findings if f.check == must_pass]
        assert unexpected == [], f"Unexpected check-{must_pass} findings: {unexpected}"

    # Every finding of checks 4 and 5 is one of the expected S2 baseline kinds.
    for f in findings:
        if f.check == "4":
            assert any(sub in f.message for sub in EXPECTED_S2_CHECK_4_SUBSTRINGS), (
                f"Unexpected check-4 finding: {f}"
            )
        elif f.check == "5":
            assert any(sub in f.message for sub in EXPECTED_S2_CHECK_5_SUBSTRINGS), (
                f"Unexpected check-5 finding: {f}"
            )

    facts = json.loads((out_dir / "run_facts.json").read_text(encoding="utf-8"))
    expected_counts = {k: by_check[k] for k in sorted(by_check)}
    assert facts["baseline_findings"] == expected_counts
    assert len(facts["inputs"]) > 0

    # Verify Part D disclosures are present in run_facts.json.
    disclosure_ids = {d["id"] for d in facts["disclosures"]}
    required_s2d = {
        "X6",
        "X7",
        "X8",
        "S2-no-trip-resampling",
        "E3-tables-v1-daytype-by-point",
    }
    assert required_s2d.issubset(disclosure_ids), (
        f"Missing S2d disclosures: {required_s2d - disclosure_ids}"
    )
