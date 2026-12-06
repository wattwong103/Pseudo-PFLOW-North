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
    (path / "README.md").write_text("fixture repo\n", encoding="utf-8")
    subprocess.run(["git", "add", "README.md"], cwd=path, check=True)
    subprocess.run(["git", "commit", "-m", "initial"], cwd=path, check=True, capture_output=True)
    return path


def _assemble_run_folder_from_example(
    tmp_path: Path,
    repo: Path,
    run_name: str = "run1",
    population_seed: int = 1,
    run_number: int = 1,
    sampling_fraction: float = 0.5,
    extra_props: dict[str, str] | None = None,
) -> Path:
    ex_root = tmp_path / f"_ex_{run_name}"
    ex_root.mkdir(parents=True, exist_ok=True)
    ex = write_example(ex_root)

    run_dir = tmp_path / run_name
    run_tables_pipeline.start(
        run_dir, repo, population_seed, run_number, sampling_fraction, "plain"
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

    props = {
        "v33.run.dir": str(run_dir),
        "population.seed": str(population_seed),
        "run.number": str(run_number),
        "sampling.fraction": str(sampling_fraction),
        "max.time": "108000",
        "driving.age": "18",
        "motorbike.age": "16",
        "cycling.age": "6",
        "max.walk.distance": "3000.0",
        "train.service.start": "18000",
        "road.time": "false",
    }
    if extra_props:
        props.update(extra_props)
    prop_lines = [f"{k}={v}" for k, v in props.items()]
    (run_dir / "pipeline.properties").write_text("\n".join(prop_lines) + "\n", encoding="utf-8")
    return run_dir


def test_release_is_refused_from_a_dirty_tree(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    (repo / "dirty.txt").write_text("uncommitted\n", encoding="utf-8")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "dirty_run")

    dest = tmp_path / "releases_out"
    with pytest.raises(ValueError, match="clean"):
        make_tables_release.build(run_dir, 1, "plain", dest, "v3.3-plain-20261207-ex-s50")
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
        make_tables_release.build(run_dir, 1, "plain", dest, "v3.3-plain-20261207-ex-s50")
    assert not (dest / "v3.3-plain-20261207-ex-s50").exists()


def test_a_good_run_folder_becomes_a_release_that_passes(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "good_run")
    dest = tmp_path / "out"

    rel = make_tables_release.build(run_dir, 1, "plain", dest, "v3.3-plain-20261207-ex-s50")
    assert rel == dest / "v3.3-plain-20261207-ex-s50"
    assert chk.check_release(rel, "engine") == []

    facts = json.loads((rel / "run_facts.json").read_text(encoding="utf-8"))
    assert facts["layout"] == "ppflow_tables_v1"
    assert facts["trip_step"] == "plain"
    assert facts["settings"]["road_routes_used"] is False
    assert facts["settings"]["max_time_s"] == 108000
    assert isinstance(facts["disclosures"], list) and len(facts["disclosures"]) > 0
    assert facts["report"]["share_at_home_all_day"] == pytest.approx(0.2)

    # Building into an existing target name is refused.
    with pytest.raises(FileExistsError):
        make_tables_release.build(run_dir, 1, "plain", dest, "v3.3-plain-20261207-ex-s50")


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
        make_tables_release.build(run_dir, 1, "plain", dest, "v3.3-plain-20261207-bad-s50")
    assert list(dest.iterdir()) == []

    # CLI exits 1 and leaves no folder.
    rc = make_tables_release.main([
        "--run-dir", str(run_dir),
        "--run-number", "1",
        "--trip-step", "plain",
        "--dest-root", str(dest),
        "--name", "v3.3-plain-20261207-bad-s50",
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
            run_dir, 1, "plain", forbidden_dest, "v3.3-plain-20261207-ex-s50", report_only=True
        )

    dest = tmp_path / "scratch_out"
    out_dir = make_tables_release.build(
        run_dir, 1, "plain", dest, "v3.3-plain-20261207-ex-s50", report_only=True
    )
    assert out_dir == dest / "v3.3-plain-20261207-ex-s50-BASELINE-NOT-A-RELEASE"
    assert out_dir.is_dir()

    facts = json.loads((out_dir / "run_facts.json").read_text(encoding="utf-8"))
    assert "baseline_findings" in facts
    assert facts["baseline_findings"].get("5", 0) >= 1

    # MANIFEST.sha256 must match the updated run_facts.json so check 1 gives 0 findings!
    findings = chk.check_release(out_dir, "engine")
    assert [f for f in findings if f.check == "1"] == []


def test_credentials_are_withheld(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    secret_props = {
        "api.password": "hunter2_secret_pw",
        "route.user": "alice_account",
        "API_TOKEN": "tok_xyz_999",
        "clientSecret": "sec_abc_888",
        "sessionCookie": "JSESSIONID=12345",
        "signingKey": "priv_key_777",
        "harmless.setting": "kept_value",
    }
    run_dir = _assemble_run_folder_from_example(
        tmp_path, repo, "cred_run", extra_props=secret_props
    )
    dest = tmp_path / "out"
    rel = make_tables_release.build(run_dir, 1, "plain", dest, "v3.3-plain-20261207-cred-s50")

    raw_text = (rel / "run_facts.json").read_text(encoding="utf-8")
    for leaked in (
        "hunter2_secret_pw",
        "alice_account",
        "tok_xyz_999",
        "sec_abc_888",
        "JSESSIONID=12345",
        "priv_key_777",
    ):
        assert leaked not in raw_text

    facts = json.loads(raw_text)
    withheld = facts["settings"]["withheld"]
    for key_name in (
        "api.password",
        "route.user",
        "API_TOKEN",
        "clientSecret",
        "sessionCookie",
        "signingKey",
    ):
        assert key_name in withheld
        assert key_name not in facts["settings"]["resolved"]
    assert withheld == sorted(withheld)
    assert facts["settings"]["resolved"]["harmless.setting"] == "kept_value"
    assert len(facts["settings"]["sha256"]) == 64


def test_same_people_as_is_passed_to_the_checker(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    run1 = _assemble_run_folder_from_example(tmp_path, repo, "run_day1", run_number=1)
    run2 = _assemble_run_folder_from_example(tmp_path, repo, "run_day2", run_number=2)

    dest = tmp_path / "out"
    rel1 = make_tables_release.build(run1, 1, "plain", dest, "v3.3-plain-20261207-d1-s50")
    rel2 = make_tables_release.build(
        run2, 2, "plain", dest, "v3.3-plain-20261207-d2-s50", same_people_as=rel1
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
            run3, 3, "plain", dest, "v3.3-plain-20261207-d3-s50", same_people_as=rel1
        )
    assert any(f.check == "8" for f in exc_info.value.findings)
    assert not (dest / "v3.3-plain-20261207-d3-s50").exists()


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
    res_dir.mkdir(parents=True)
    (res_dir / "config.properties").write_text(
        "legacy.stat.root=${PFLOW_HOME}/data/census/\n"
        "api.tls.trustStore=${PFLOW_HOME}/certs/relay.p12\n",
        encoding="utf-8",
    )
    subprocess.run(["git", "add", "."], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "add base config"], cwd=repo, check=True, capture_output=True)

    # gitignore config.local.properties as in real repo so repo stays clean.
    (repo / ".gitignore").write_text("src/main/resources/config.local.properties\n", encoding="utf-8")
    subprocess.run(["git", "add", ".gitignore"], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "ignore local config"], cwd=repo, check=True, capture_output=True)

    (res_dir / "config.local.properties").write_text(
        "root=${PFLOW_HOME}/data_root\n",
        encoding="utf-8",
    )

    monkeypatch.setenv("PFLOW_HOME", fake_pflow_home.as_posix())
    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "run_local_inputs")
    dest = tmp_path / "out"
    rel = make_tables_release.build(run_dir, 1, "plain", dest, "v3.3-plain-20261207-inp-s50")

    facts = json.loads((rel / "run_facts.json").read_text(encoding="utf-8"))
    assert "census/pre_labor_rate.csv" in facts["inputs"]
    assert "census/kajiwara/13101_households.csv" in facts["inputs"]
    assert "input/city_boundary.csv" in facts["inputs"]
    assert "api.tls.trustStore" not in facts["settings"]["resolved"]


def test_prefecture_layer_and_multiday_run_number_sync_and_name_guards(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_pref")
    res_dir = repo / "src" / "main" / "resources"
    res_dir.mkdir(parents=True)
    (res_dir / "config.properties").write_text("max.walk.distance=3000.0\n", encoding="utf-8")
    (res_dir / "config.pref.13.properties").write_text("max.walk.distance=2500.0\n", encoding="utf-8")
    subprocess.run(["git", "add", "."], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "add pref config"], cwd=repo, check=True, capture_output=True)

    run_dir = _assemble_run_folder_from_example(tmp_path, repo, "run_pref_multiday", run_number=1)
    # Record prefecture=13 in start file (as run_tables_pipeline --prefecture 13 writes).
    start_path = run_dir / "run_facts.start.json"
    sf = json.loads(start_path.read_text(encoding="utf-8"))
    sf["prefecture"] = 13
    start_path.write_text(json.dumps(sf, indent=2) + "\n", encoding="utf-8")

    # Remove pipeline.properties override of max.walk.distance so config.pref.13.properties takes effect,
    # while leaving run.number=1 in pipeline.properties and copying day 1 outputs to days/2/.
    pipe_path = run_dir / "pipeline.properties"
    filtered = [
        ln for ln in pipe_path.read_text(encoding="utf-8").splitlines()
        if not ln.startswith("max.walk.distance=")
    ]
    pipe_path.write_text("\n".join(filtered) + "\n", encoding="utf-8")
    shutil.copytree(run_dir / "days" / "1", run_dir / "days" / "2")

    dest = tmp_path / "out"
    rel2 = make_tables_release.build(run_dir, 2, "plain", dest, "v3.3-plain-20261207-d2pref-s50")
    facts = json.loads((rel2 / "run_facts.json").read_text(encoding="utf-8"))
    assert facts["run_number"] == 2
    assert facts["settings"]["resolved"]["run.number"] == "2"
    assert facts["settings"]["max_walk_m"] == pytest.approx(2500.0)

    # Destination and name edge-case guards:
    # 1) dest_root=.../data/census with name="person" must be refused!
    with pytest.raises(ValueError, match=r"data/census/person"):
        make_tables_release.build(run_dir, 2, "plain", tmp_path / "data" / "census", "person")
    # 2) report_only with dest_root=.../10_people and name="releases" must be refused!
    with pytest.raises(ValueError, match=r"10_people/releases"):
        make_tables_release.build(
            run_dir, 2, "plain", tmp_path / "10_people", "releases", report_only=True
        )
    # 3) Whitespace-padded or dot names must be refused!
    for bad_name in (" bad", "bad ", ".", ".."):
        with pytest.raises(ValueError):
            make_tables_release.build(run_dir, 2, "plain", dest, bad_name)
