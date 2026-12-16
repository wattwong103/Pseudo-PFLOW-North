"""Tests for compare_tables_runs.py (S3 Task 1)."""
from __future__ import annotations

import json
import os
import re
import shutil
from pathlib import Path

import check_tables_release as chk
import compare_tables_runs
import make_tables_release
import pytest
import run_tables_pipeline
from make_tables_example import CITY, E, write_example, write_manifest, write_run_facts
from test_fixture_end_to_end import REPO_ROOT, _prepare_clean_metadata_repo


def _clone_release(src: Path, dst: Path) -> Path:
    shutil.copytree(src, dst)
    return dst


def _full_handoff(release: Path, activities_sha: str = "a" * 64) -> dict[str, str]:
    """A complete step 1-3 hand-off map, as make_tables_release writes it, for the example release."""
    pref = CITY[:2]
    return {
        f"days/1/activities/{pref}/activities_{CITY}.csv": activities_sha,
        f"days/1/activities/{pref}/daysin_{CITY}.csv": "b" * 64,
        "days/1/activity_counts.json": "c" * 64,
        "facts/person_facts.json": "d" * 64,
        "facts/population_facts.json": "e" * 64,
        f"population/{pref}/population_{CITY}.csv": "f" * 64,
        f"tables/households/{pref}/households_{CITY}.csv": compare_tables_runs._sha256(
            release / "households" / pref / f"households_{CITY}.csv"
        ),
        f"tables/persons/{pref}/persons_{CITY}.csv": compare_tables_runs._sha256(
            release / "persons" / pref / f"persons_{CITY}.csv"
        ),
    }


def _engine_example(dest: Path) -> Path:
    """write_example plus what make_tables_release writes into an engine release's run_facts.json:
    the hand-off map, the car-access split of every count entry, and the provenance."""
    rel = write_example(dest)
    facts = json.loads((rel / "run_facts.json").read_text(encoding="utf-8"))
    for entry in facts["counts"].values():
        entry.setdefault("failures_by_car_access", {})
    facts["handoff_sha256"] = _full_handoff(rel)
    facts["generating_code"] = {
        "branch": "main",
        "clean": True,
        "commit": "1" * 40,
        "repository": "example",
    }
    facts["classes_sha256"] = "2" * 64
    facts["inputs"] = {"census/pre_labor_rate.csv": "3" * 64}
    facts["settings"]["resolved"] = {
        "car.13": "0.220",
        "max.walk.distance": "3000.0",
        "population.seed": "1",
    }
    write_run_facts(rel, facts)
    write_manifest(rel)
    return rel


def test_compare_refuses_runs_with_different_people(tmp_path, capsys):
    before = _engine_example(tmp_path / "b")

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
    b_handoff = _clone_release(before, tmp_path / "b_handoff")
    a_handoff = _clone_release(before, tmp_path / "a_handoff")
    b_facts = json.loads((b_handoff / "run_facts.json").read_text(encoding="utf-8"))
    a_facts = json.loads((a_handoff / "run_facts.json").read_text(encoding="utf-8"))
    b_facts["handoff_sha256"] = _full_handoff(before, activities_sha="a" * 64)
    a_facts["handoff_sha256"] = _full_handoff(before, activities_sha="9" * 64)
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


def test_compare_of_a_run_with_an_identical_copy_is_all_zero(tmp_path, capsys):
    # (The same folder on both sides is refused: test_compare_shows_provenance_and_refuses_a_run_compared_with_itself.)
    rel = _engine_example(tmp_path / "b")
    copy = _clone_release(rel, tmp_path / "copy")
    res = compare_tables_runs.compare(rel, copy)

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
    for entry in res["checker_findings_by_check"].values():
        assert entry["before"] == 0
        assert entry["after"] == 0
        assert entry["diff"] == 0

    assert len(res["rows"]) > 0
    for row in res["rows"]:
        assert row["before"] == row["after"]
        if row["before"] is not None:
            assert row["diff"] == 0

    assert all(row["same"] for name, row in res["provenance"].items() if "same" in row)
    rc = compare_tables_runs.main([str(rel), str(copy)])
    assert rc == 0
    md = capsys.readouterr().out
    assert "| Metric |" in md
    assert "Non-trip settings that differ: none" in md
    assert "8.60%" in md
    assert "33.33%" in md


def test_compare_shows_a_changed_mode(tmp_path, capsys):
    before = _engine_example(tmp_path / "before")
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
    before = _engine_example(tmp_path / "b_fail")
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


def test_compare_refuses_missing_or_malformed_failure_counts(tmp_path, capsys):
    before = _engine_example(tmp_path / "b_counts")

    def _counts_variant(tag: str, mutate) -> Path:
        after = _clone_release(before, tmp_path / f"a_counts_{tag}")
        facts = json.loads((after / "run_facts.json").read_text(encoding="utf-8"))
        mutate(facts)
        write_run_facts(after, facts)
        write_manifest(after)
        return after

    def _drop_counts(f):
        del f["counts"]

    def _counts_list(f):
        f["counts"] = []

    def _drop_city(f):
        f["counts"] = {}

    def _drop_failures(f):
        del f["counts"][CITY]["failures"]

    def _text_count(f):
        f["counts"][CITY]["failures"] = {"no_usable_mode": "3"}
        f["counts"][CITY]["failures_by_car_access"] = {"no_usable_mode": {"0": 2, "1": 1}}

    def _drop_car_split(f):
        del f["counts"][CITY]["failures_by_car_access"]

    def _reason_without_split(f):
        f["counts"][CITY]["failures"] = {"no_usable_mode": 3}
        f["counts"][CITY]["failures_by_car_access"] = {}

    def _half_split(f):
        f["counts"][CITY]["failures"] = {"no_usable_mode": 3}
        f["counts"][CITY]["failures_by_car_access"] = {"no_usable_mode": {"0": 3}}

    for tag, mutate, field in (
        ("no_counts", _drop_counts, "counts"),
        ("counts_list", _counts_list, "counts"),
        ("no_city", _drop_city, CITY),
        ("no_failures", _drop_failures, f"counts.{CITY}.failures"),
        ("text_count", _text_count, f"counts.{CITY}.failures.no_usable_mode"),
        ("no_car_split", _drop_car_split, f"counts.{CITY}.failures_by_car_access"),
        ("reason_without_split", _reason_without_split, f"counts.{CITY}.failures_by_car_access"),
        ("half_split", _half_split, f"counts.{CITY}.failures_by_car_access.no_usable_mode"),
    ):
        after = _counts_variant(tag, mutate)
        with pytest.raises(ValueError, match=rf"(?=.*after)(?=.*{re.escape(field)})"):
            compare_tables_runs.compare(before, after)
        assert compare_tables_runs.main([str(before), str(after)]) == 1
        err = capsys.readouterr().err
        assert field in err, (tag, err)


def test_compare_refuses_unless_the_activities_hand_off_is_shown_identical(tmp_path):
    before = _engine_example(tmp_path / "b_ho")

    def _variant(tag: str, mutate) -> Path:
        out = _clone_release(before, tmp_path / tag)
        facts = json.loads((out / "run_facts.json").read_text(encoding="utf-8"))
        mutate(facts)
        write_run_facts(out, facts)
        write_manifest(out)
        return out

    # 1) Neither run records a hand-off map: households/persons alone do not show the same activities.
    def _no_map(f):
        del f["handoff_sha256"]

    b_none, a_none = _variant("b_none", _no_map), _variant("a_none", _no_map)
    with pytest.raises(ValueError, match="hand-off"):
        compare_tables_runs.compare(b_none, a_none)

    # 2) Equal maps that leave out a part of the hand-off are not enough either.
    pref = CITY[:2]
    for part in (
        f"days/1/activities/{pref}/activities_{CITY}.csv",
        f"days/1/activities/{pref}/daysin_{CITY}.csv",
        "days/1/activity_counts.json",
        "facts/person_facts.json",
        "facts/population_facts.json",
        f"population/{pref}/population_{CITY}.csv",
    ):
        def _drop_part(f, part=part):
            del f["handoff_sha256"][part]

        tag = part.replace("/", "_")
        b_part, a_part = _variant(f"b_{tag}", _drop_part), _variant(f"a_{tag}", _drop_part)
        with pytest.raises(ValueError, match=re.escape(part)):
            compare_tables_runs.compare(b_part, a_part)


def test_compare_shows_provenance_and_refuses_a_run_compared_with_itself(tmp_path, capsys):
    before = _engine_example(tmp_path / "b_prov")

    # 1) The same folder (also through another spelling of its path) is refused.
    with pytest.raises(ValueError, match="itself"):
        compare_tables_runs.compare(before, before)
    with pytest.raises(ValueError, match="itself"):
        compare_tables_runs.compare(before, before.parent / ".." / before.parent.name / before.name)
    assert compare_tables_runs.main([str(before), str(before)]) == 1
    assert "itself" in capsys.readouterr().err

    # 2) Provenance is shown for both runs, with what differs.
    after = _clone_release(before, tmp_path / "a_prov")
    facts = json.loads((after / "run_facts.json").read_text(encoding="utf-8"))
    facts["generating_code"]["commit"] = "4" * 40
    facts["classes_sha256"] = "5" * 64
    facts["settings"]["resolved"]["car.13"] = "0.300"  # a setting steps 1-3 read
    facts["settings"]["resolved"]["speed.bus"] = "10.7"  # only the trip step reads it: not shown
    write_run_facts(after, facts)
    write_manifest(after)

    res = compare_tables_runs.compare(before, after)
    prov = res["provenance"]
    assert prov["commit"] == {"before": "1" * 40, "after": "4" * 40, "same": False}
    assert prov["classes_sha256"] == {"before": "2" * 64, "after": "5" * 64, "same": False}
    assert prov["inputs_sha256"]["same"] is True
    assert prov["inputs_sha256"]["before"] is not None
    assert prov["non_trip_settings_differ"] == {"car.13": {"before": "0.220", "after": "0.300"}}
    assert "speed.bus" not in prov["non_trip_settings"]["after"]
    assert prov["non_trip_settings"]["before"]["car.13"] == "0.220"

    assert compare_tables_runs.main([str(before), str(after)]) == 0
    md = capsys.readouterr().out
    assert "1" * 40 in md and "4" * 40 in md
    assert "2" * 64 in md and "5" * 64 in md
    assert "car.13" in md and "0.300" in md
    assert "| Metric |" in md

    # 3) A release without provenance shows it as missing, never as equal.
    bare = _clone_release(before, tmp_path / "a_bare")
    bare_facts = json.loads((bare / "run_facts.json").read_text(encoding="utf-8"))
    del bare_facts["classes_sha256"]
    write_run_facts(bare, bare_facts)
    write_manifest(bare)
    res_bare = compare_tables_runs.compare(before, bare)
    assert res_bare["provenance"]["classes_sha256"] == {"before": "2" * 64, "after": None, "same": False}
