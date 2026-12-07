"""Tests for compare_tables_runs.py (S3 Task 1)."""
from __future__ import annotations

import json
import os
import shutil
from pathlib import Path

import pytest

import check_tables_release as chk
import compare_tables_runs
from make_tables_example import E, write_example, write_manifest, write_run_facts
import make_tables_release
import run_tables_pipeline
from test_fixture_end_to_end import REPO_ROOT, _prepare_clean_metadata_repo


def _clone_release(src: Path, dst: Path) -> Path:
    shutil.copytree(src, dst)
    return dst


def test_compare_refuses_runs_with_different_people(tmp_path, capsys):
    before = write_example(tmp_path / "b")

    # 1) Changed person age (with updated MANIFEST.sha256) -> refused.
    after_person = _clone_release(before, tmp_path / "a_person")
    persons_csv = after_person / "persons" / "13" / "persons_13101.csv"
    lines = persons_csv.read_text(encoding="utf-8").splitlines()
    cols = lines[1].split(",")
    cols[3] = "71"  # was 70
    lines[1] = ",".join(cols)
    persons_csv.write_text("\n".join(lines) + "\n", encoding="utf-8")
    write_manifest(after_person)

    with pytest.raises(ValueError, match=r"persons/13/persons_13101\.csv"):
        compare_tables_runs.compare(before, after_person)
    assert compare_tables_runs.main([str(before), str(after_person)]) == 1
    assert "persons_13101.csv" in capsys.readouterr().err

    # 2) Changed household file (with updated MANIFEST.sha256) -> refused.
    after_hh = _clone_release(before, tmp_path / "a_hh")
    hh_csv = after_hh / "households" / "13" / "households_13101.csv"
    h_lines = hh_csv.read_text(encoding="utf-8").splitlines()
    h_cols = h_lines[1].split(",")
    h_cols[5] = "2"  # members was 1
    h_lines[1] = ",".join(h_cols)
    hh_csv.write_text("\n".join(h_lines) + "\n", encoding="utf-8")
    write_manifest(after_hh)

    with pytest.raises(ValueError, match=r"households/13/households_13101\.csv"):
        compare_tables_runs.compare(before, after_hh)

    # 3) On-disk tampering WITHOUT updating MANIFEST.sha256 (stale manifest lines match) -> refused!
    after_stale = _clone_release(before, tmp_path / "a_stale")
    p_stale = after_stale / "persons" / "13" / "persons_13101.csv"
    p_stale.write_text(persons_csv.read_text(encoding="utf-8"), encoding="utf-8")
    with pytest.raises(ValueError, match=r"MANIFEST\.sha256|sha256"):
        compare_tables_runs.compare(before, after_stale)

    # 4) Mismatched handoff_sha256 / reused hashes in run_facts.json -> refused!
    hh_sha = compare_tables_runs._sha256(before / "households" / "13" / "households_13101.csv")
    p_sha = compare_tables_runs._sha256(before / "persons" / "13" / "persons_13101.csv")
    b_handoff = _clone_release(before, tmp_path / "b_handoff")
    a_handoff = _clone_release(before, tmp_path / "a_handoff")
    b_facts = json.loads((b_handoff / "run_facts.json").read_text(encoding="utf-8"))
    a_facts = json.loads((a_handoff / "run_facts.json").read_text(encoding="utf-8"))
    b_facts["handoff_sha256"] = {
        "days/1/activities/13/activities_13101.csv": "a" * 64,
        "tables/households/13/households_13101.csv": hh_sha,
        "tables/persons/13/persons_13101.csv": p_sha,
    }
    a_facts["handoff_sha256"] = {
        "days/1/activities/13/activities_13101.csv": "b" * 64,
        "tables/households/13/households_13101.csv": hh_sha,
        "tables/persons/13/persons_13101.csv": p_sha,
    }
    write_run_facts(b_handoff, b_facts)
    write_manifest(b_handoff)
    write_run_facts(a_handoff, a_facts)
    write_manifest(a_handoff)
    with pytest.raises(ValueError, match=r"activities_13101\.csv"):
        compare_tables_runs.compare(b_handoff, a_handoff)

    # Stripping handoff_sha256 from only one release is also refused.
    del a_facts["handoff_sha256"]
    write_run_facts(a_handoff, a_facts)
    write_manifest(a_handoff)
    with pytest.raises(ValueError, match="handoff_sha256"):
        compare_tables_runs.compare(b_handoff, a_handoff)

    # 5) Symlink inside release folder -> refused!
    after_sym = _clone_release(before, tmp_path / "a_sym")
    outside = tmp_path / "outside_trips.csv"
    trips_file = after_sym / "trips" / "13" / "trips_13101.csv"
    outside.write_bytes(trips_file.read_bytes())
    trips_file.unlink()
    trips_file.symlink_to(outside)
    with pytest.raises(ValueError, match="symlink|link"):
        compare_tables_runs.compare(before, after_sym)

    # 6) Empty or partial handoff_sha256 (missing tables/persons/...) in run_facts.json -> refused!
    b_empty_ho = _clone_release(before, tmp_path / "b_empty_ho")
    a_empty_ho = _clone_release(before, tmp_path / "a_empty_ho")
    for folder in (b_empty_ho, a_empty_ho):
        f_data = json.loads((folder / "run_facts.json").read_text(encoding="utf-8"))
        f_data["handoff_sha256"] = {}
        write_run_facts(folder, f_data)
        write_manifest(folder)
    with pytest.raises(ValueError, match="handoff_sha256"):
        compare_tables_runs.compare(b_empty_ho, a_empty_ho)

    # Partial handoff_sha256 omitting tables/persons/13/persons_13101.csv -> refused!
    hh_sha = compare_tables_runs._sha256(before / "households" / "13" / "households_13101.csv")
    b_part_ho = _clone_release(before, tmp_path / "b_part_ho")
    a_part_ho = _clone_release(before, tmp_path / "a_part_ho")
    for folder in (b_part_ho, a_part_ho):
        f_data = json.loads((folder / "run_facts.json").read_text(encoding="utf-8"))
        f_data["handoff_sha256"] = {"tables/households/13/households_13101.csv": hh_sha}
        write_run_facts(folder, f_data)
        write_manifest(folder)
    with pytest.raises(ValueError, match=r"tables/persons/13/persons_13101\.csv"):
        compare_tables_runs.compare(b_part_ho, a_part_ho)

    # 7) Unlistable (0o111) release root folder is refused via _refuse_links before reading MANIFEST by name.
    if os.name != "nt" and not (hasattr(os, "geteuid") and os.geteuid() == 0):
        after_unlistable = _clone_release(before, tmp_path / "a_unlistable")
        after_unlistable.chmod(0o111)
        try:
            with pytest.raises(ValueError, match="cannot be listed"):
                compare_tables_runs.compare(before, after_unlistable)
        finally:
            after_unlistable.chmod(0o755)


def test_compare_of_a_run_with_itself_is_all_zero(tmp_path, capsys):
    rel = write_example(tmp_path)
    res = compare_tables_runs.compare(rel, rel)

    assert res["car_share_overall"]["before"] == pytest.approx(3.0 / 9.0)
    assert res["car_share_overall"]["after"] == pytest.approx(3.0 / 9.0)
    assert res["car_share_overall"]["diff"] == pytest.approx(0.0)
    assert res["car_share_overall"]["reference"] == pytest.approx(0.086)

    assert set(res["car_share_by_age_band"].keys()) == {"0-17", "18-39", "40-64", "65+"}
    assert set(res["car_share_by_distance_class"].keys()) == {"<1km", "1-3km", "3-10km", "10km+"}
    assert set(res["main_mode_share"].keys()) == {
        "walk",
        "bicycle",
        "car",
        "train",
        "bus",
        "mix",
        "community_bus",
    }
    assert res["share_of_days_with_car_trip"]["diff"] == pytest.approx(0.0)
    assert res["trips_per_person_who_goes_out"]["diff"] == pytest.approx(0.0)
    assert res["share_at_home_all_day"]["diff"] == pytest.approx(0.0)
    assert set(res["checker_findings_by_check"].keys()) == {
        "1", "2", "3", "4", "5", "6", "7", "8", "total"
    }
    for chk_num, entry in res["checker_findings_by_check"].items():
        assert entry["before"] == 0
        assert entry["after"] == 0
        assert entry["diff"] == 0

    assert len(res["rows"]) > 0
    for row in res["rows"]:
        assert row["before"] == row["after"]
        if row["before"] is not None:
            assert row["diff"] == 0

    rc = compare_tables_runs.main([str(rel), str(rel)])
    assert rc == 0
    md = capsys.readouterr().out
    assert "| Metric |" in md
    assert "8.60%" in md
    assert "33.33%" in md


def test_compare_shows_a_changed_mode(tmp_path, capsys):
    before = write_example(tmp_path / "before")
    after = _clone_release(before, tmp_path / "after" / before.name)

    # Change person E's second trip (seq 2) from car (passenger) to walk (mode 1, empty car_role)
    # and update its single leg to match, keeping households/ and persons/ untouched.
    trips_csv = after / "trips" / "13" / "trips_13101.csv"
    t_lines = trips_csv.read_text(encoding="utf-8").splitlines()
    changed_trip = False
    for idx in range(1, len(t_lines)):
        cols = t_lines[idx].split(",")
        if int(cols[0]) == E and int(cols[1]) == 2:
            assert cols[6] == "3" and cols[7] == "passenger"
            cols[6] = "1"
            cols[7] = ""
            t_lines[idx] = ",".join(cols)
            changed_trip = True
    assert changed_trip
    trips_csv.write_text("\n".join(t_lines) + "\n", encoding="utf-8")

    legs_csv = after / "legs" / "13" / "legs_13101.csv"
    l_lines = legs_csv.read_text(encoding="utf-8").splitlines()
    changed_leg = False
    for idx in range(1, len(l_lines)):
        cols = l_lines[idx].split(",")
        if int(cols[0]) == E and int(cols[1]) == 2 and int(cols[2]) == 1:
            assert cols[3] == "3" and cols[4] == "passenger"
            cols[3] = "1"
            cols[4] = ""
            l_lines[idx] = ",".join(cols)
            changed_leg = True
    assert changed_leg
    legs_csv.write_text("\n".join(l_lines) + "\n", encoding="utf-8")
    write_manifest(after)

    assert chk.check_release(after, "engine", same_people_as=before) == []

    res = compare_tables_runs.compare(before, after)
    assert res["car_share_overall"]["before"] == pytest.approx(3.0 / 9.0)
    assert res["car_share_overall"]["after"] == pytest.approx(2.0 / 9.0)
    assert res["car_share_overall"]["diff"] == pytest.approx(-1.0 / 9.0)
    assert res["car_share_overall"]["reference"] == pytest.approx(0.086)

    assert res["main_mode_share"]["car"]["before"] == pytest.approx(3.0 / 9.0)
    assert res["main_mode_share"]["car"]["after"] == pytest.approx(2.0 / 9.0)
    assert res["main_mode_share"]["car"]["diff"] == pytest.approx(-1.0 / 9.0)

    assert res["main_mode_share"]["walk"]["before"] == pytest.approx(1.0 / 9.0)
    assert res["main_mode_share"]["walk"]["after"] == pytest.approx(2.0 / 9.0)
    assert res["main_mode_share"]["walk"]["diff"] == pytest.approx(1.0 / 9.0)

    assert res["car_share_by_age_band"]["0-17"]["before"] == pytest.approx(0.5)
    assert res["car_share_by_age_band"]["0-17"]["after"] == pytest.approx(0.0)
    assert res["car_share_by_age_band"]["0-17"]["diff"] == pytest.approx(-0.5)

    assert res["car_share_by_distance_class"]["<1km"]["before"] == pytest.approx(0.25)
    assert res["car_share_by_distance_class"]["<1km"]["after"] == pytest.approx(0.0)
    assert res["car_share_by_distance_class"]["<1km"]["diff"] == pytest.approx(-0.25)

    assert res["share_of_days_with_car_trip"]["before"] == pytest.approx(2.0 / 5.0)
    assert res["share_of_days_with_car_trip"]["after"] == pytest.approx(1.0 / 5.0)
    assert res["share_of_days_with_car_trip"]["diff"] == pytest.approx(-1.0 / 5.0)

    assert res["trips_per_person_who_goes_out"]["diff"] == pytest.approx(0.0)
    assert res["share_at_home_all_day"]["diff"] == pytest.approx(0.0)

    rc = compare_tables_runs.main([str(before), str(after)])
    assert rc == 0
    md = capsys.readouterr().out
    assert "33.33%" in md and "22.22%" in md and "-11.11 pp" in md


def test_compare_reports_failure_and_checker_finding_diffs(tmp_path):
    before = write_example(tmp_path / "b_fail")
    after = _clone_release(before, tmp_path / "a_fail")

    # Give 'before' a failure reason split by car_access and an empty car_role check-5 finding.
    b_facts = json.loads((before / "run_facts.json").read_text(encoding="utf-8"))
    b_facts["counts"]["13101"]["failures"] = {"no_usable_mode": 3}
    b_facts["counts"]["13101"]["failures_by_car_access"] = {
        "no_usable_mode": {"0": 2, "1": 1}
    }
    b_facts["limits"] = {"no_usable_mode": 10}
    write_run_facts(before, b_facts)

    b_trips = before / "trips" / "13" / "trips_13101.csv"
    bt_lines = b_trips.read_text(encoding="utf-8").splitlines()
    for i in range(1, len(bt_lines)):
        c = bt_lines[i].split(",")
        if c[6] == "3":
            c[7] = ""  # triggers 1 check-5 finding on trip
            bt_lines[i] = ",".join(c)
            break
    b_trips.write_text("\n".join(bt_lines) + "\n", encoding="utf-8")
    write_manifest(before)

    res = compare_tables_runs.compare(before, after)
    assert res["failures_by_reason"]["no_usable_mode"] == {
        "before": 3,
        "after": 0,
        "diff": -3,
    }
    assert res["failures_by_car_access"]["no_usable_mode"]["0"] == {
        "before": 2,
        "after": 0,
        "diff": -2,
    }
    assert res["failures_by_car_access"]["no_usable_mode"]["1"] == {
        "before": 1,
        "after": 0,
        "diff": -1,
    }
    assert res["checker_findings_by_check"]["5"]["before"] >= 1
    assert res["checker_findings_by_check"]["5"]["after"] == 0
    assert res["checker_findings_by_check"]["5"]["diff"] <= -1


def test_fixture_v33_reuse_from_and_compare_end_to_end(tmp_path):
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
    common_args = [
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
    ]

    baseline_run = tmp_path / "fixture_baseline_run"
    assert run_tables_pipeline.main(["--run-dir", str(baseline_run), *common_args]) == 0

    reused_run = tmp_path / "fixture_reused_run"
    assert (
        run_tables_pipeline.main([
            "--run-dir", str(reused_run),
            "--reuse-from", str(baseline_run),
            *common_args,
        ])
        == 0
    )

    dest_root = tmp_path / "reports_out"
    before_rel = make_tables_release.build(
        baseline_run,
        1,
        "plain",
        dest_root,
        "v3.3-plain-20261207-fixbase-s50",
        report_only=True,
        repo=clean_repo,
    )
    after_rel = make_tables_release.build(
        reused_run,
        1,
        "plain",
        dest_root,
        "v3.3-plain-20261207-fixreuse-s50",
        same_people_as=before_rel,
        report_only=True,
        repo=clean_repo,
    )

    res = compare_tables_runs.compare(before_rel, after_rel)
    for row in res["rows"]:
        assert row["before"] == row["after"], f"Row drifted on reuse: {row}"
        if row["before"] is not None:
            assert row["diff"] == 0, f"Non-zero diff on reuse: {row}"
