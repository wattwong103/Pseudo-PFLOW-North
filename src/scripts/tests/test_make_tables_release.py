"""Tests for make_tables_release.py (S2 Task 14)."""
from __future__ import annotations

import json
import shutil
import subprocess
from pathlib import Path

import pytest

import check_tables_release as chk
from make_tables_example import CITY, RUN_FACTS, write_example
import make_tables_release
import run_tables_pipeline


def _init_git_repo(path: Path) -> Path:
    path.mkdir(parents=True, exist_ok=True)
    subprocess.run(["git", "init", "-b", "main"], cwd=path, check=True, capture_output=True)
    subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=path, check=True)
    subprocess.run(["git", "config", "user.name", "Test User"], cwd=path, check=True)
    (path / ".gitignore").write_text(
        "target/\nsrc/main/resources/config.local.properties\n", encoding="utf-8"
    )
    (path / "README.md").write_text("fixture repo\n", encoding="utf-8")
    res_dir = path / "src" / "main" / "resources"
    res_dir.mkdir(parents=True, exist_ok=True)
    (res_dir / "config.properties").write_text(
        "\n".join([
            "max.time=108000",
            "driving.age=18",
            "motorbike.age=16",
            "cycling.age=6",
            "max.walk.distance=3000.0",
            "train.service.start=18000",
            "road.time=false",
        ]) + "\n",
        encoding="utf-8",
    )
    (res_dir / "v33_disclosures.json").write_text(
        json.dumps([{"id": "X1", "what": "fixture disclosure", "pr": "S2a"}], indent=2) + "\n",
        encoding="utf-8",
    )
    subprocess.run(["git", "add", "."], cwd=path, check=True)
    subprocess.run(["git", "commit", "-m", "initial"], cwd=path, check=True, capture_output=True)
    cls_dir = path / "target" / "classes"
    cls_dir.mkdir(parents=True, exist_ok=True)
    (cls_dir / "Dummy.class").write_bytes(b"dummy-bytecode")
    return path


def _assemble_run_folder_from_example(
    tmp_path: Path,
    repo: Path,
    run_name: str = "run1",
    population_seed: int = 1,
    run_number: int = 1,
    sampling_fraction: float = 0.5,
    extra_props: dict[str, str] | None = None,
    *,
    activity_counts: dict | None = None,
    write_activity_counts: bool = True,
    prefecture: int | None = None,
) -> Path:
    ex_root = tmp_path / f"_ex_{run_name}"
    ex_root.mkdir(parents=True, exist_ok=True)
    ex = write_example(ex_root)

    run_dir = tmp_path / run_name
    run_tables_pipeline.start(
        run_dir,
        repo,
        population_seed,
        run_number,
        sampling_fraction,
        "plain",
        prefecture=prefecture,
        overrides=extra_props,
    )

    for table in ("households", "persons"):
        shutil.copytree(ex / table, run_dir / "tables" / table)
    plain_tables = run_dir / "days" / str(run_number) / "plain" / "tables"
    for table in ("days", "stays", "trips", "legs"):
        shutil.copytree(ex / table, plain_tables / table)

    facts_dir = run_dir / "facts"
    facts_dir.mkdir(parents=True, exist_ok=True)
    person_facts = {
        "anchors": {CITY: {}},
        "bicycle_rate_missing": [],
        "population": RUN_FACTS["population"],
        "population_seed": population_seed,
        "rows_without_home_point": {CITY: 0},
        "sampling_fraction": sampling_fraction,
        "schools_beyond_search_limit": {CITY: 0},
    }
    (facts_dir / "person_facts.json").write_text(
        json.dumps(person_facts, indent=2) + "\n", encoding="utf-8"
    )

    if write_activity_counts:
        act_data = (
            activity_counts
            if activity_counts is not None
            else {CITY: {"failures": {}, "failures_by_car_access": {}, "notes": {}}}
        )
        (run_dir / "days" / str(run_number) / "activity_counts.json").write_text(
            json.dumps(act_data, indent=2) + "\n", encoding="utf-8"
        )

    trip_counts = {
        "cities": {
            CITY: {
                "largest_time_s": 87300,
                "legs_by_mode": {"1": 5, "2": 3, "3": 3, "4": 2},
                "persons_ending_away_from_home": 0,
                "persons_home_all_day": 1,
                "trips_by_mode": {"1": 1, "2": 3, "3": 3, "4": 2},
            }
        },
        "counts": {
            CITY: {
                "failures": {},
                "failures_by_car_access": {},
                "notes": {},
            }
        },
        "largest_time_s": 87300,
        "legs_by_mode": {"1": 5, "2": 3, "3": 3, "4": 2},
        "persons_ending_away_from_home": 0,
        "persons_home_all_day": 1,
        "trips_by_mode": {"1": 1, "2": 3, "3": 3, "4": 2},
    }
    (run_dir / "days" / str(run_number) / "plain" / "trip_counts.json").write_text(
        json.dumps(trip_counts, indent=2) + "\n", encoding="utf-8"
    )
    return run_dir


def test_release_is_refused_from_a_dirty_tree(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    (repo / "dirty.txt").write_text("uncommitted\n", encoding="utf-8")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "dirty_run")

    dest = tmp_path / "releases_out"
    with pytest.raises(ValueError, match="clean"):
        make_tables_release.build(
            run_dir, 1, "plain", dest, "v3.3-plain-20261207-ex-s50", repo=repo
        )
    assert not (dest / "v3.3-plain-20261207-ex-s50").exists()


def test_release_is_refused_when_the_commit_moved(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "moved_run")

    # Advance HEAD in repo after start.
    (repo / "README.md").write_text("updated\n", encoding="utf-8")
    subprocess.run(["git", "add", "README.md"], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "second"], cwd=repo, check=True, capture_output=True)

    dest = tmp_path / "releases_out"
    with pytest.raises(ValueError, match="commit"):
        make_tables_release.build(
            run_dir, 1, "plain", dest, "v3.3-plain-20261207-ex-s50", repo=repo
        )
    assert not (dest / "v3.3-plain-20261207-ex-s50").exists()


def test_a_good_run_folder_becomes_a_release_that_passes(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "good_run")
    dest = tmp_path / "out"

    rel = make_tables_release.build(
        run_dir, 1, "plain", dest, "v3.3-plain-20261207-ex-s50", repo=repo
    )
    assert rel == dest / "v3.3-plain-20261207-ex-s50"
    assert not (dest / "v3.3-plain-20261207-ex-s50.partial").exists()
    assert chk.check_release(rel, "engine") == []

    facts = json.loads((rel / "run_facts.json").read_text(encoding="utf-8"))
    assert facts["layout"] == "ppflow_tables_v1"
    assert facts["trip_step"] == "plain"
    assert facts["settings"]["road_routes_used"] is False
    assert facts["settings"]["max_time_s"] == 108000
    assert isinstance(facts["disclosures"], list) and len(facts["disclosures"]) > 0
    assert facts["report"]["share_at_home_all_day"] == pytest.approx(0.2)
    assert facts["counts"][CITY]["count_unit"] == "kept_persons_unweighted"

    # Building into an existing target name is refused.
    with pytest.raises(FileExistsError):
        make_tables_release.build(
            run_dir, 1, "plain", dest, "v3.3-plain-20261207-ex-s50", repo=repo
        )


def test_a_failing_release_leaves_no_folder(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "bad_run")

    # Corrupt first trip's arr_s before dep_s (and matching leg + next stay start_s -> still fails arr_s < dep_s).
    trips_csv = run_dir / "days" / "1" / "plain" / "tables" / "trips" / "13" / "trips_13101.csv"
    lines = trips_csv.read_text(encoding="utf-8").splitlines()
    cols = lines[1].split(",")
    cols[5] = str(int(cols[4]) - 100)  # arr_s < dep_s
    lines[1] = ",".join(cols)
    trips_csv.write_text("\n".join(lines) + "\n", encoding="utf-8")

    dest = tmp_path / "out"
    dest.mkdir(parents=True, exist_ok=True)
    with pytest.raises(make_tables_release.ReleaseCheckError):
        make_tables_release.build(
            run_dir, 1, "plain", dest, "v3.3-plain-20261207-bad-s50", repo=repo
        )
    assert list(dest.iterdir()) == []

    # CLI exits 1 and leaves neither final nor .partial folder.
    rc = make_tables_release.main([
        "--run-dir", str(run_dir),
        "--run-number", "1",
        "--trip-step", "plain",
        "--dest-root", str(dest),
        "--name", "v3.3-plain-20261207-bad-s50",
        "--repo", str(repo),
    ])
    assert rc == 1
    assert list(dest.iterdir()) == []


def test_report_only_marks_the_folder_counts_findings_and_refuses_releases_dir(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "baseline_run")

    # Introduce a check-5 finding (empty car_role on mode 3 trip & leg, like S2 plain step).
    trips_csv = run_dir / "days" / "1" / "plain" / "tables" / "trips" / "13" / "trips_13101.csv"
    t_lines = trips_csv.read_text(encoding="utf-8").splitlines()
    for i in range(1, len(t_lines)):
        c = t_lines[i].split(",")
        if c[6] == "3":
            c[7] = ""
            t_lines[i] = ",".join(c)
            break
    trips_csv.write_text("\n".join(t_lines) + "\n", encoding="utf-8")

    # Refuse report_only inside 10_people/releases.
    forbidden_dest = tmp_path / "10_people" / "releases"
    with pytest.raises(ValueError, match=r"10_people/releases"):
        make_tables_release.build(
            run_dir, 1, "plain", forbidden_dest, "v3.3-plain-20261207-ex-s50", report_only=True, repo=repo
        )

    dest = tmp_path / "scratch_out"
    out_dir = make_tables_release.build(
        run_dir, 1, "plain", dest, "v3.3-plain-20261207-ex-s50", report_only=True, repo=repo
    )
    assert out_dir == dest / "v3.3-plain-20261207-ex-s50-BASELINE-NOT-A-RELEASE"
    assert out_dir.is_dir()
    assert not (dest / "v3.3-plain-20261207-ex-s50-BASELINE-NOT-A-RELEASE.partial").exists()

    facts = json.loads((out_dir / "run_facts.json").read_text(encoding="utf-8"))
    assert "baseline_findings" in facts
    assert facts["baseline_findings"].get("5", 0) >= 1

    # MANIFEST.sha256 must match the updated run_facts.json so check 1 gives 0 findings!
    findings = chk.check_release(out_dir, "engine")
    assert [f for f in findings if f.check == "1"] == []


def test_credentials_are_withheld(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    subprocess.run(
        ["git", "remote", "add", "origin", "https://u:p#x@host/org/repo.git"],
        cwd=repo,
        check=True,
    )
    secret_props = {
        "api.password": "p1",
        "route.user": "u1",
        "API_TOKEN": "t1",
        "clientSecret": "s1",
        "sessionCookie": "c1",
        "signingKey": "k1",
        "api.sessionId": "x",
        "api.authHeader": "a1",
        "api.credentialFile": "cred_val",
        "db.pwd": "p2",
        "db.jdbcUrl": "jdbc_val",
        "db.url": "jdbc:postgresql://u:p@host/db",
        "db.semi.url": "jdbc:postgresql://h/db;password=x",
        "api.url": "https://u:p@host/x",
        "api.query": "https://h/x?access_token=x&a=1",
        "api.frag.url": "https://h/x#access_token=x",
        "api.semi.url": "https://h/x?a=1;token=x",
        "api.slash.url": "https://u:pa/ss@host/x",
        "api.hash.url": "https://u:p#x@host/x",
        "api.encoded.url": "https://h/x?a=https%3A%2F%2Fu%3Ap%40h",
        "nonurl.slashes": "C:/data//snap@2020",
        "colon.setting": "a:b@c",
        "harmless.setting": "kept_value",
    }
    run_dir = _assemble_run_folder_from_example(
        tmp_path, repo, "cred_run", extra_props=secret_props
    )
    dest = tmp_path / "out"
    rel = make_tables_release.build(
        run_dir, 1, "plain", dest, "v3.3-plain-20261207-cred-s50", repo=repo
    )

    raw_text = (rel / "run_facts.json").read_text(encoding="utf-8")
    for leaked in (
        "cred_val",
        "jdbc_val",
        "u:p@",
        "pa/ss",
        "p#x",
        "u%3Ap%40h",
        "access_token=x",
        "token=x",
        "password=x",
    ):
        assert leaked not in raw_text

    facts = json.loads(raw_text)
    assert facts["generating_code"]["repository"] == "repo"
    withheld = facts["settings"]["withheld"]
    for key_name in (
        "api.password",
        "route.user",
        "API_TOKEN",
        "clientSecret",
        "sessionCookie",
        "signingKey",
        "api.sessionId",
        "api.authHeader",
        "api.credentialFile",
        "db.pwd",
        "db.jdbcUrl",
        "api.slash.url",
        "api.hash.url",
        "api.encoded.url",
    ):
        assert key_name in withheld
        assert key_name not in facts["settings"]["resolved"]
    assert withheld == sorted(withheld)
    assert facts["settings"]["resolved"]["db.url"] == "jdbc:postgresql://host/db"
    assert facts["settings"]["resolved"]["db.semi.url"] == "jdbc:postgresql://h/db;password=WITHHELD"
    assert facts["settings"]["resolved"]["api.url"] == "https://host/x"
    assert facts["settings"]["resolved"]["api.query"] == "https://h/x?access_token=WITHHELD&a=1"
    assert facts["settings"]["resolved"]["api.frag.url"] == "https://h/x#access_token=WITHHELD"
    assert facts["settings"]["resolved"]["api.semi.url"] == "https://h/x?a=1;token=WITHHELD"
    assert facts["settings"]["resolved"]["nonurl.slashes"] == "C:/data//snap@2020"
    assert facts["settings"]["resolved"]["colon.setting"] == "a:b@c"
    assert facts["settings"]["resolved"]["harmless.setting"] == "kept_value"
    assert "pipeline_properties_sha256" not in facts
    assert len(facts["settings"]["sha256"]) == 64


def test_same_people_as_is_passed_to_the_checker(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    run1 = _assemble_run_folder_from_example(tmp_path, repo, "run_day1", run_number=1)
    run2 = _assemble_run_folder_from_example(tmp_path, repo, "run_day2", run_number=2)

    dest = tmp_path / "out"
    rel1 = make_tables_release.build(
        run1, 1, "plain", dest, "v3.3-plain-20261207-d1-s50", repo=repo
    )
    rel2 = make_tables_release.build(
        run2, 2, "plain", dest, "v3.3-plain-20261207-d2-s50", same_people_as=rel1, repo=repo
    )
    assert chk.check_release(rel2, "engine", same_people_as=rel1) == []

    # Mutate a person's age (preserving age_class=70) in run3 -> check 8 fails and leaves no folder.
    run3 = _assemble_run_folder_from_example(tmp_path, repo, "run_day3", run_number=3)
    p_csv = run3 / "tables" / "persons" / "13" / "persons_13101.csv"
    p_lines = p_csv.read_text(encoding="utf-8").splitlines()
    cols = p_lines[1].split(",")
    cols[3] = "71"  # was 70, still age_class 70, so checks 1-7 pass while check 8 fails!
    p_lines[1] = ",".join(cols)
    p_csv.write_text("\n".join(p_lines) + "\n", encoding="utf-8")

    with pytest.raises(make_tables_release.ReleaseCheckError) as exc_info:
        make_tables_release.build(
            run3, 3, "plain", dest, "v3.3-plain-20261207-d3-s50", same_people_as=rel1, repo=repo
        )
    assert any(f.check == "8" for f in exc_info.value.findings)
    assert not (dest / "v3.3-plain-20261207-d3-s50").exists()
    assert not (dest / "v3.3-plain-20261207-d3-s50.partial").exists()


def test_config_local_and_pflow_home_and_root_fallback_populate_input_hashes(tmp_path, monkeypatch):
    repo = _init_git_repo(tmp_path / "repo_inputs")
    fake_pflow_home = tmp_path / "pflow_home"
    census_dir = fake_pflow_home / "data" / "census"
    (census_dir / "kajiwara").mkdir(parents=True)
    (census_dir / "pre_labor_rate.csv").write_text("col1,col2\n1,2\n", encoding="utf-8")
    (census_dir / "kajiwara" / "13101_households.csv").write_text("h1,h2\n1,2\n", encoding="utf-8")

    proc_dir = fake_pflow_home / "data_root" / "processing"
    proc_dir.mkdir(parents=True)
    (proc_dir / "city_boundary.csv").write_text("gcode\n13101\n", encoding="utf-8")

    res_dir = repo / "src" / "main" / "resources"
    (res_dir / "config.properties").write_text(
        "max.time=108000\n"
        "driving.age=18\n"
        "motorbike.age=16\n"
        "cycling.age=6\n"
        "max.walk.distance=3000.0\n"
        "train.service.start=18000\n"
        "road.time=false\n"
        "legacy.stat.root=${PFLOW_HOME}/data/census/\n"
        "api.tls.trustStore=${PFLOW_HOME}/certs/relay.p12\n",
        encoding="utf-8",
    )
    subprocess.run(["git", "add", "."], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "add base config"], cwd=repo, check=True, capture_output=True)

    (res_dir / "config.local.properties").write_text(
        "root=${PFLOW_HOME}/data_root\n",
        encoding="utf-8",
    )

    monkeypatch.setenv("PFLOW_HOME", fake_pflow_home.as_posix())
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "run_local_inputs")
    dest = tmp_path / "out"
    rel = make_tables_release.build(
        run_dir, 1, "plain", dest, "v3.3-plain-20261207-inp-s50", repo=repo
    )

    facts = json.loads((rel / "run_facts.json").read_text(encoding="utf-8"))
    assert "census/pre_labor_rate.csv" in facts["inputs"]
    assert "census/kajiwara/13101_households.csv" in facts["inputs"]
    assert "input/city_boundary.csv" in facts["inputs"]
    assert "api.tls.trustStore" not in facts["settings"]["resolved"]


def test_prefecture_layer_and_multiday_run_number_sync_and_name_guards(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_pref")
    res_dir = repo / "src" / "main" / "resources"
    (res_dir / "config.pref.13.properties").write_text("max.walk.distance=2500.0\n", encoding="utf-8")
    subprocess.run(["git", "add", "."], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "add pref config"], cwd=repo, check=True, capture_output=True)

    run_dir = _assemble_run_folder_from_example(
        tmp_path, repo, "run_pref_multiday", run_number=1, prefecture=13
    )
    shutil.copytree(run_dir / "days" / "1", run_dir / "days" / "2")

    dest = tmp_path / "out"
    rel2 = make_tables_release.build(
        run_dir, 2, "plain", dest, "v3.3-plain-20261207-d2pref-s50", repo=repo
    )
    facts = json.loads((rel2 / "run_facts.json").read_text(encoding="utf-8"))
    assert facts["run_number"] == 2
    assert facts["settings"]["resolved"]["run.number"] == "2"
    assert facts["settings"]["max_walk_m"] == pytest.approx(2500.0)

    # Destination guards:
    with pytest.raises(ValueError, match=r"data/census/person"):
        make_tables_release.build(
            run_dir,
            2,
            "plain",
            tmp_path / "data" / "census" / "person",
            "v3.3-plain-20261207-d2pref-s50",
            repo=repo,
        )
    with pytest.raises(ValueError, match=r"10_people/releases"):
        make_tables_release.build(
            run_dir,
            2,
            "plain",
            tmp_path / "10_people" / "releases",
            "v3.3-plain-20261207-d2pref-s50",
            report_only=True,
            repo=repo,
        )


def test_partial_cleanup_on_copy_error_and_keyboard_interrupt_and_existing_partial(
    tmp_path, monkeypatch, capsys
):
    repo = _init_git_repo(tmp_path / "repo_partial")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "partial_run")
    dest = tmp_path / "out"
    dest.mkdir(parents=True, exist_ok=True)
    name = "v3.3-plain-20261207-part-s50"

    # 1) RuntimeError injected during copy leaves neither target nor .partial.
    real_copy = make_tables_release._copy_table_tree
    calls = {"n": 0}

    def fail_on_second_copy(src, dst, rdir=None):
        calls["n"] += 1
        if calls["n"] == 2:
            raise RuntimeError("injected copy failure")
        return real_copy(src, dst, rdir)

    monkeypatch.setattr(make_tables_release, "_copy_table_tree", fail_on_second_copy)
    with pytest.raises(RuntimeError, match="injected copy failure"):
        make_tables_release.build(run_dir, 1, "plain", dest, name, repo=repo)
    assert list(dest.iterdir()) == []

    # 2) KeyboardInterrupt (BaseException) during copy also removes .partial.
    def interrupt_copy(src, dst, rdir=None):
        raise KeyboardInterrupt("simulated Ctrl-C")

    monkeypatch.setattr(make_tables_release, "_copy_table_tree", interrupt_copy)
    with pytest.raises(KeyboardInterrupt):
        make_tables_release.build(run_dir, 1, "plain", dest, name, repo=repo)
    assert list(dest.iterdir()) == []
    monkeypatch.setattr(make_tables_release, "_copy_table_tree", real_copy)

    # 3) Existing .partial folder is refused and left intact.
    stale_partial = dest / f"{name}.partial"
    stale_partial.mkdir()
    (stale_partial / "marker.txt").write_text("keep\n", encoding="utf-8")
    with pytest.raises(FileExistsError, match=r"\.partial"):
        make_tables_release.build(run_dir, 1, "plain", dest, name, repo=repo)
    assert (stale_partial / "marker.txt").is_file()
    assert not (dest / name).exists()

    # 4) Failed removal in _remove_partial warns on stderr instead of silently ignoring.
    def fail_rmtree(path, **kwargs):
        raise OSError("locked handle")

    monkeypatch.setattr(shutil, "rmtree", fail_rmtree)
    make_tables_release._remove_partial(stale_partial)
    assert "could not remove" in capsys.readouterr().err


def test_release_name_rule(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_name")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "name_run")
    dest = tmp_path / "out"

    valid = "v3.3-plain-20261207-13121-s50"
    rel = make_tables_release.build(run_dir, 1, "plain", dest, valid, repo=repo)
    assert rel == dest / valid

    baseline = make_tables_release.build(
        run_dir, 1, "plain", tmp_path / "base_out", valid, report_only=True, repo=repo
    )
    assert baseline == tmp_path / "base_out" / f"{valid}-BASELINE-NOT-A-RELEASE"

    for bad_name in (
        "foo",
        "V3.3-plain-20261207-13121-s50",
        "v3.3-Plain-20261207-13121-s50",
        "v3.3-plain-20261207-Tokyo-s50",
        " bad",
        "bad ",
        ".",
        "..",
    ):
        with pytest.raises(ValueError, match="Invalid release name"):
            make_tables_release.build(run_dir, 1, "plain", dest, bad_name, repo=repo)


def test_missing_activity_counts_refused_and_written_failures_reach_run_facts(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_act")
    run_missing = _assemble_run_folder_from_example(
        tmp_path, repo, "run_no_act", write_activity_counts=False
    )
    dest = tmp_path / "out"
    with pytest.raises(FileNotFoundError, match=r"activity_counts\.json"):
        make_tables_release.build(
            run_missing, 1, "plain", dest, "v3.3-plain-20261207-noact-s50", repo=repo
        )
    assert not dest.exists() or list(dest.iterdir()) == []

    act_counts = {
        CITY: {
            "failures": {"no_destination": 2},
            "failures_by_car_access": {"no_destination": {"0": 1, "1": 1}},
            "notes": {"dropped_activities": 2, "place_fallback": 1},
        }
    }
    run_with_act = _assemble_run_folder_from_example(
        tmp_path,
        repo,
        "run_with_act",
        activity_counts=act_counts,
        extra_props={"limit.no_destination": "5"},
    )
    rel = make_tables_release.build(
        run_with_act, 1, "plain", dest, "v3.3-plain-20261207-act-s50", repo=repo
    )
    assert chk.check_release(rel, "engine") == []
    facts = json.loads((rel / "run_facts.json").read_text(encoding="utf-8"))
    city_counts = facts["counts"][CITY]
    assert city_counts["count_unit"] == "kept_persons_unweighted"
    assert city_counts["failures"] == {"no_destination": 2}
    assert city_counts["failures_by_car_access"] == {"no_destination": {"0": 1, "1": 1}}
    assert city_counts["notes"] == {"dropped_activities": 2, "place_fallback": 1}


def test_repo_required_and_must_match_recorded_repo_dir(tmp_path, monkeypatch):
    repo = _init_git_repo(tmp_path / "repo_a")
    other_repo = _init_git_repo(tmp_path / "repo_b")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "run_repo_check")
    dest = tmp_path / "out"

    with pytest.raises(ValueError, match="--repo"):
        make_tables_release.build(
            run_dir, 1, "plain", dest, "v3.3-plain-20261207-norepo-s50"
        )

    with pytest.raises(SystemExit) as exc_info:
        make_tables_release.main([
            "--run-dir", str(run_dir),
            "--run-number", "1",
            "--trip-step", "plain",
            "--dest-root", str(dest),
            "--name", "v3.3-plain-20261207-norepo-s50",
        ])
    assert exc_info.value.code == 2

    # When --repo differs from recorded repo_dir, refuse before running git.
    def fail_if_git_runs(*args, **kwargs):
        raise AssertionError("git must not run when --repo differs from recorded repo_dir")

    monkeypatch.setattr(subprocess, "check_output", fail_if_git_runs)
    with pytest.raises(ValueError, match="recorded repository"):
        make_tables_release.build(
            run_dir, 1, "plain", dest, "v3.3-plain-20261207-diffrepo-s50", repo=other_repo
        )


def test_settings_come_from_run_folder_not_working_tree(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_settings")
    local_cfg = repo / "src" / "main" / "resources" / "config.local.properties"
    local_cfg.write_text("max.walk.distance=2500.0\n", encoding="utf-8")

    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "run_frozen_cfg")

    # Mutate working tree config.local.properties after start; build must ignore it.
    local_cfg.write_text(
        "max.walk.distance=9999.0\nmutated.after.start=yes\n", encoding="utf-8"
    )
    dest = tmp_path / "out"
    rel = make_tables_release.build(
        run_dir, 1, "plain", dest, "v3.3-plain-20261207-cfg-s50", repo=repo
    )
    facts = json.loads((rel / "run_facts.json").read_text(encoding="utf-8"))
    assert facts["settings"]["max_walk_m"] == pytest.approx(2500.0)
    assert "mutated.after.start" not in facts["settings"]["resolved"]

    # Missing pipeline.properties in the run folder is an error.
    (run_dir / run_tables_pipeline.PIPELINE_PROPS_FILE).unlink()
    with pytest.raises(FileNotFoundError, match=r"pipeline\.properties"):
        make_tables_release.build(
            run_dir, 1, "plain", dest, "v3.3-plain-20261207-nocfg-s50", repo=repo
        )


def test_classes_fingerprint_mismatch_refuses_build(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_cls")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "run_cls_check")
    dest = tmp_path / "out"

    (repo / "target" / "classes" / "Dummy.class").write_bytes(b"recompiled-different-bytes")
    with pytest.raises(ValueError, match="classes_sha256"):
        make_tables_release.build(
            run_dir, 1, "plain", dest, "v3.3-plain-20261207-cls-s50", repo=repo
        )
    assert not (dest / "v3.3-plain-20261207-cls-s50").exists()


def test_symlinked_csv_in_run_folder_is_refused(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_sym")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "run_sym_csv")
    persons_csv = run_dir / "tables" / "persons" / "13" / "persons_13101.csv"
    outside_csv = tmp_path / "outside_persons.csv"
    outside_csv.write_text(persons_csv.read_text(encoding="utf-8"), encoding="utf-8")
    persons_csv.unlink()
    persons_csv.symlink_to(outside_csv)

    dest = tmp_path / "out"
    dest.mkdir(parents=True, exist_ok=True)
    with pytest.raises(ValueError, match="symlink"):
        make_tables_release.build(
            run_dir, 1, "plain", dest, "v3.3-plain-20261207-sym-s50", repo=repo
        )
    assert list(dest.iterdir()) == []


def test_edited_or_unbound_pipeline_properties_is_refused(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_props_sha")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "run_edit_props")
    props_path = run_dir / run_tables_pipeline.PIPELINE_PROPS_FILE
    props_path.write_text(
        props_path.read_text(encoding="utf-8") + "tampered.key=1\n", encoding="utf-8"
    )
    dest = tmp_path / "out"
    dest.mkdir(parents=True, exist_ok=True)
    with pytest.raises(ValueError, match=r"pipeline\.properties"):
        make_tables_release.build(
            run_dir, 1, "plain", dest, "v3.3-plain-20261207-edit-s50", repo=repo
        )
    assert list(dest.iterdir()) == []

    # Missing pipeline_properties_sha256 key in start file is also refused.
    run_missing_key = _assemble_run_folder_from_example(tmp_path, repo, "run_missing_props_sha")
    start_path = run_missing_key / run_tables_pipeline.START_FILE
    start_data = json.loads(start_path.read_text(encoding="utf-8"))
    del start_data["pipeline_properties_sha256"]
    start_path.write_text(json.dumps(start_data, indent=2) + "\n", encoding="utf-8")
    with pytest.raises(ValueError, match=r"pipeline\.properties"):
        make_tables_release.build(
            run_missing_key, 1, "plain", dest, "v3.3-plain-20261207-nokey-s50", repo=repo
        )
    assert list(dest.iterdir()) == []


def test_missing_municipality_or_bad_type_in_count_files_is_refused(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_counts")
    dest = tmp_path / "out"
    dest.mkdir(parents=True, exist_ok=True)

    # 1) Missing municipality in activity_counts.json.
    run_miss_act = _assemble_run_folder_from_example(
        tmp_path, repo, "run_miss_act", activity_counts={}
    )
    with pytest.raises(ValueError, match=rf"(?=.*activity_counts\.json)(?=.*{CITY})"):
        make_tables_release.build(
            run_miss_act, 1, "plain", dest, "v3.3-plain-20261207-mact-s50", repo=repo
        )
    assert list(dest.iterdir()) == []

    # 2) Missing municipality in trip_counts.json -> cities.
    run_miss_tcities = _assemble_run_folder_from_example(tmp_path, repo, "run_miss_tcities")
    tc_path = run_miss_tcities / "days" / "1" / "plain" / "trip_counts.json"
    tc = json.loads(tc_path.read_text(encoding="utf-8"))
    del tc["cities"][CITY]
    tc_path.write_text(json.dumps(tc, indent=2) + "\n", encoding="utf-8")
    with pytest.raises(ValueError, match=rf"(?=.*trip_counts\.json)(?=.*{CITY})"):
        make_tables_release.build(
            run_miss_tcities, 1, "plain", dest, "v3.3-plain-20261207-mtcit-s50", repo=repo
        )
    assert list(dest.iterdir()) == []

    # 3) Missing municipality in trip_counts.json -> counts.
    run_miss_tcounts = _assemble_run_folder_from_example(tmp_path, repo, "run_miss_tcounts")
    tc_path2 = run_miss_tcounts / "days" / "1" / "plain" / "trip_counts.json"
    tc2 = json.loads(tc_path2.read_text(encoding="utf-8"))
    del tc2["counts"][CITY]
    tc_path2.write_text(json.dumps(tc2, indent=2) + "\n", encoding="utf-8")
    with pytest.raises(ValueError, match=rf"(?=.*trip_counts\.json)(?=.*{CITY})"):
        make_tables_release.build(
            run_miss_tcounts, 1, "plain", dest, "v3.3-plain-20261207-mtcnt-s50", repo=repo
        )
    assert list(dest.iterdir()) == []

    # 4) Wrong-type trip_counts.json and wrong-type sections.
    for tag, bad_payload in (
        ("root", []),
        ("cities", {"cities": [], "counts": {CITY: {}}}),
        ("counts", {"cities": {CITY: {}}, "counts": []}),
    ):
        run_bad_type = _assemble_run_folder_from_example(tmp_path, repo, f"run_bad_{tag}")
        bad_tc_path = run_bad_type / "days" / "1" / "plain" / "trip_counts.json"
        bad_tc_path.write_text(json.dumps(bad_payload) + "\n", encoding="utf-8")
        with pytest.raises(ValueError, match=r"trip_counts\.json"):
            make_tables_release.build(
                run_bad_type, 1, "plain", dest, f"v3.3-plain-20261207-b{tag}-s50", repo=repo
            )
        assert list(dest.iterdir()) == []


def test_input_hashes_bound_to_start_refuse_post_start_changes(tmp_path, monkeypatch):
    repo = _init_git_repo(tmp_path / "repo_inp_bind")
    fake_pflow_home = tmp_path / "pflow_home"
    census_dir = fake_pflow_home / "data" / "census"
    census_dir.mkdir(parents=True)
    labor_csv = census_dir / "pre_labor_rate.csv"
    labor_csv.write_text("col1,col2\n1,2\n", encoding="utf-8")

    res_dir = repo / "src" / "main" / "resources"
    (res_dir / "config.properties").write_text(
        "max.time=108000\n"
        "driving.age=18\n"
        "motorbike.age=16\n"
        "cycling.age=6\n"
        "max.walk.distance=3000.0\n"
        "train.service.start=18000\n"
        "road.time=false\n"
        "legacy.stat.root=${PFLOW_HOME}/data/census/\n",
        encoding="utf-8",
    )
    subprocess.run(["git", "add", "."], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "add census path"], cwd=repo, check=True, capture_output=True)

    monkeypatch.setenv("PFLOW_HOME", fake_pflow_home.as_posix())
    run_ok = _assemble_run_folder_from_example(tmp_path, repo, "run_inp_ok")
    start_facts = json.loads((run_ok / run_tables_pipeline.START_FILE).read_text(encoding="utf-8"))
    assert "census/pre_labor_rate.csv" in start_facts["input_sha256"]

    dest = tmp_path / "out"
    rel = make_tables_release.build(
        run_ok, 1, "plain", dest, "v3.3-plain-20261207-inpok-s50", repo=repo
    )
    facts = json.loads((rel / "run_facts.json").read_text(encoding="utf-8"))
    assert facts["inputs"] == start_facts["input_sha256"]

    # Mutate input file after start -> build refuses naming the changed file.
    run_changed = _assemble_run_folder_from_example(tmp_path, repo, "run_inp_changed")
    labor_csv.write_text("col1,col2\n9,9\n", encoding="utf-8")
    with pytest.raises(ValueError, match=r"census/pre_labor_rate\.csv"):
        make_tables_release.build(
            run_changed, 1, "plain", dest, "v3.3-plain-20261207-inpchg-s50", repo=repo
        )
    assert not (dest / "v3.3-plain-20261207-inpchg-s50").exists()

    # Missing input_sha256 key in start file is refused.
    run_no_key = _assemble_run_folder_from_example(tmp_path, repo, "run_inp_nokey")
    start_path = run_no_key / run_tables_pipeline.START_FILE
    data = json.loads(start_path.read_text(encoding="utf-8"))
    del data["input_sha256"]
    start_path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    with pytest.raises(ValueError, match="input_sha256"):
        make_tables_release.build(
            run_no_key, 1, "plain", dest, "v3.3-plain-20261207-inpnok-s50", repo=repo
        )
    assert not (dest / "v3.3-plain-20261207-inpnok-s50").exists()


def test_release_and_report_only_preserve_and_verify_reused_provenance(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_reused_rel")
    commit1 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()
    src_run = _assemble_run_folder_from_example(tmp_path, repo, "src_full_run")

    # Add the step 1 and step 3 hand-off files expected by --reuse-from:
    pop_csv = src_run / "population" / "13" / f"population_{CITY}.csv"
    pop_csv.parent.mkdir(parents=True, exist_ok=True)
    pop_csv.write_text(
        "person_id,household_id,gcode,slot,role,age_class,age,gender,labor,family_type,home_lon,home_lat\n"
        f"{CITY}000000101,{CITY}_1,{CITY},1,head,70,70,2,23,16,139.7415420,35.6824790\n",
        encoding="utf-8",
    )
    (src_run / "facts" / "population_facts.json").write_text(
        json.dumps({"population_seed": 1, "rows_without_home_point": {CITY: 0}}, indent=2) + "\n",
        encoding="utf-8",
    )
    act_dir = src_run / "days" / "1" / "activities" / "13"
    act_dir.mkdir(parents=True, exist_ok=True)
    (act_dir / f"activities_{CITY}.csv").write_text(
        "person_id,seq,transition_s,purpose,lon,lat,place_kind,place_fallback\n"
        f"{CITY}000000101,1,0,1,139.7415420,35.6824790,home,0\n",
        encoding="utf-8",
    )
    (act_dir / f"daysin_{CITY}.csv").write_text(
        "person_id,labor_today,dropped_activities\n"
        f"{CITY}000000101,23,0\n",
        encoding="utf-8",
    )

    # Advance repo to a second clean commit for the reused run.
    (repo / "README.md").write_text("s3 task commit\n", encoding="utf-8")
    subprocess.run(["git", "add", "README.md"], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "s3 task"], cwd=repo, check=True, capture_output=True)
    commit2 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()

    reused_run = tmp_path / "reused_run"
    run_tables_pipeline.start(reused_run, repo, 1, 1, 0.5, "plain", reuse_from=src_run)
    shutil.copytree(src_run / "days" / "1" / "plain", reused_run / "days" / "1" / "plain")

    dest = tmp_path / "out_reused"
    report_dir = make_tables_release.build(
        reused_run, 1, "plain", dest, "v3.3-plain-20261207-reuse-s50", report_only=True, repo=repo
    )
    assert chk.check_release(report_dir, "engine") == []
    rep_facts = json.loads((report_dir / "run_facts.json").read_text(encoding="utf-8"))
    assert rep_facts["generating_code"]["commit"] == commit2
    assert rep_facts["reused"]["generating_code"]["commit"] == commit1
    assert rep_facts["handoff_sha256"] == rep_facts["reused"]["files"]

    rel_dir = make_tables_release.build(
        reused_run, 1, "plain", dest, "v3.3-plain-20261207-reuserel-s50", report_only=False, repo=repo
    )
    assert chk.check_release(rel_dir, "engine", same_people_as=report_dir) == []

    # Tampering a reused file in reused_run before build is caught and refused.
    (reused_run / "days" / "1" / "activities" / "13" / f"activities_{CITY}.csv").write_text(
        "tampered\n", encoding="utf-8"
    )
    with pytest.raises(ValueError, match=rf"activities_{CITY}\.csv"):
        make_tables_release.build(
            reused_run, 1, "plain", dest, "v3.3-plain-20261207-tampered-s50", report_only=True, repo=repo
        )


def test_build_and_cli_attach_public_references_and_pass_checker(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_refs")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "run_with_refs")
    ref_file = tmp_path / "refs.json"
    ref_file.write_text(
        json.dumps(
            {
                "sources": {
                    "tokyo_pt_living": {
                        "publisher": "Tokyo PT Commission",
                        "title": "6th Tokyo PT Survey (2018)",
                        "terms_of_use": "PDL 1.0",
                        "public": True,
                    },
                    "internal": {
                        "publisher": "Internal",
                        "title": "Restricted",
                        "terms_of_use": "Internal",
                        "public": False,
                    },
                },
                "entries": [
                    {
                        "id": "pt2018.residents.home_all_day_pct",
                        "value": 21.16,
                        "unit": "% of residents",
                        "definition": "At home all day.",
                        "geography": "Residents of Tokyo's 23 wards aged 5 and over",
                        "year": 2018,
                        "source": "Tokyo PT Survey 2018",
                        "source_id": "tokyo_pt_living",
                        "terms_of_use": "PDL 1.0",
                        "public": True,
                    },
                    {
                        "id": "aug31.residents.five_groups.car.pct",
                        "value": 8.60,
                        "unit": "% of trips",
                        "definition": "Restricted car share.",
                        "geography": "Tokyo 23 wards",
                        "year": 2018,
                        "source": "Internal",
                        "source_id": "internal",
                        "terms_of_use": "Internal",
                        "public": False,
                    },
                ],
            },
            indent=2,
        ),
        encoding="utf-8",
    )

    dest = tmp_path / "out_refs"
    rel_dir = make_tables_release.build(
        run_dir,
        1,
        "plain",
        dest,
        "v3.3-plain-20261207-withrefs-s50",
        repo=repo,
        references=ref_file,
    )
    assert chk.check_release(rel_dir, "engine") == []
    facts = json.loads((rel_dir / "run_facts.json").read_text(encoding="utf-8"))
    home_ref = facts["report"]["references"]["share_at_home_all_day"]["reference"]
    assert home_ref is not None
    assert home_ref["id"] == "pt2018.residents.home_all_day_pct"
    assert home_ref["year"] == 2018
    assert facts["report"]["references"]["main_mode_share"]["car"]["reference"] is None
    assert "aug31." not in json.dumps(facts)

    # CLI --references flag works end-to-end as well.
    rc = make_tables_release.main(
        [
            "--run-dir",
            str(run_dir),
            "--run-number",
            "1",
            "--trip-step",
            "plain",
            "--dest-root",
            str(dest),
            "--name",
            "v3.3-plain-20261207-clirefs-s50",
            "--repo",
            str(repo),
            "--references",
            str(ref_file),
        ]
    )
    assert rc == 0
    cli_facts = json.loads(
        (dest / "v3.3-plain-20261207-clirefs-s50" / "run_facts.json").read_text(encoding="utf-8")
    )
    assert (
        cli_facts["report"]["references"]["share_at_home_all_day"]["reference"]["id"]
        == "pt2018.residents.home_all_day_pct"
    )

