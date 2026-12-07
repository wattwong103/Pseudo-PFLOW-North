"""Tests for run_tables_pipeline.py (S2 Task 14)."""
from __future__ import annotations

import json
import subprocess
from pathlib import Path

import pytest

import run_tables_pipeline


def _init_git_repo(path: Path, *, with_classes: bool = True, with_config: bool = True) -> Path:
    path.mkdir(parents=True, exist_ok=True)
    subprocess.run(["git", "init", "-b", "main"], cwd=path, check=True, capture_output=True)
    subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=path, check=True)
    subprocess.run(["git", "config", "user.name", "Test User"], cwd=path, check=True)
    (path / ".gitignore").write_text(
        "target/\nsrc/main/resources/config.local.properties\n", encoding="utf-8"
    )
    (path / "README.md").write_text("fixture repo\n", encoding="utf-8")
    if with_config:
        res_dir = path / "src" / "main" / "resources"
        res_dir.mkdir(parents=True, exist_ok=True)
        (res_dir / "config.properties").write_text("max.walk.distance=3000.0\n", encoding="utf-8")
    subprocess.run(["git", "add", "."], cwd=path, check=True)
    subprocess.run(["git", "commit", "-m", "initial"], cwd=path, check=True, capture_output=True)
    if with_classes:
        cls_dir = path / "target" / "classes"
        cls_dir.mkdir(parents=True, exist_ok=True)
        (cls_dir / "Dummy.class").write_bytes(b"dummy-class-bytes")
    return path


def test_start_refuses_a_run_folder_under_the_census_person_tree(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    forbidden_direct = tmp_path / "data" / "census" / "person" / "run1"
    with pytest.raises(ValueError, match=r"data/census/person"):
        run_tables_pipeline.start(forbidden_direct, repo, 1, 1, 0.5, "plain")
    assert not forbidden_direct.exists()

    # Case-insensitive and symlinked ancestor must also be refused before creating anything.
    real_person = tmp_path / "Data" / "Census" / "Person"
    real_person.mkdir(parents=True)
    sym = tmp_path / "innocent_link"
    sym.symlink_to(real_person)
    with pytest.raises(ValueError, match=r"data/census/person"):
        run_tables_pipeline.start(sym / "subrun", repo, 1, 1, 0.5, "plain")


def test_start_refuses_a_run_folder_under_releases(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    forbidden = tmp_path / "10_people" / "releases" / "v3.3-plain-20261207-test-s50"
    with pytest.raises(ValueError, match=r"10_people/releases"):
        run_tables_pipeline.start(forbidden, repo, 1, 1, 0.5, "plain")
    assert not forbidden.exists()


def test_start_records_clean_and_dirty_trees_and_refuses_a_second_start(tmp_path):
    repo = _init_git_repo(tmp_path / "repo")
    head_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()

    clean_run = tmp_path / "clean_run"
    facts_clean = run_tables_pipeline.start(clean_run, repo, 7, 2, 0.25, "plain")
    assert facts_clean["generating_code"]["commit"] == head_sha
    assert facts_clean["generating_code"]["branch"] == "main"
    assert facts_clean["generating_code"]["clean"] is True
    assert facts_clean["population_seed"] == 7
    assert facts_clean["run_number"] == 2
    assert facts_clean["sampling_fraction"] == 0.25
    assert facts_clean["trip_step"] == "plain"
    assert len(facts_clean["classes_sha256"]) == 64
    assert (clean_run / "run_facts.start.json").is_file()

    # Second start into the same folder is refused.
    with pytest.raises(FileExistsError):
        run_tables_pipeline.start(clean_run, repo, 7, 2, 0.25, "plain")

    # Dirty tree gives clean: False.
    (repo / "uncommitted.txt").write_text("dirty\n", encoding="utf-8")
    dirty_run = tmp_path / "dirty_run"
    facts_dirty = run_tables_pipeline.start(dirty_run, repo, 1, 1, 0.5, "plain")
    assert facts_dirty["generating_code"]["clean"] is False
    saved = json.loads((dirty_run / "run_facts.start.json").read_text(encoding="utf-8"))
    assert saved["generating_code"]["clean"] is False


def test_main_prints_four_commands_in_order_without_running_by_default(tmp_path, capsys):
    repo = _init_git_repo(tmp_path / "repo")
    run_dir = tmp_path / "dry_run"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", "dummy_classes",
        "--set", "api.password=topsecret123",
    ])
    assert rc == 0
    out = capsys.readouterr().out
    assert "topsecret123" not in out
    lines = [line.strip() for line in out.splitlines() if line.strip()]
    assert len(lines) == 4
    assert "pseudo.pre.PopulationGenerator" in lines[0]
    assert "pseudo.pre.PersonFactsGenerator" in lines[1]
    assert "pseudo.gen.ActivityGenerator" in lines[2]
    assert "pseudo.gen.TripGenerator" in lines[3]


def test_start_strips_git_remote_userinfo_and_records_prefecture(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_remote")
    subprocess.run(
        [
            "git",
            "remote",
            "add",
            "origin",
            "https://alice:ghp_supersecret_token_999@github.com/example/Pseudo-PFLOW.git",
        ],
        cwd=repo,
        check=True,
    )
    run_dir = tmp_path / "run_pref"
    facts = run_tables_pipeline.start(run_dir, repo, 1, 1, 0.5, "plain", prefecture=13)
    raw = (run_dir / "run_facts.start.json").read_text(encoding="utf-8")
    assert "ghp_supersecret_token_999" not in raw
    assert "alice" not in raw
    assert facts["generating_code"]["repository"] == "https://github.com/example/Pseudo-PFLOW.git"
    assert facts["prefecture"] == 13


def test_missing_target_classes_and_missing_config_leave_no_start_file(tmp_path):
    repo_noclass = _init_git_repo(tmp_path / "repo_noclass", with_classes=False)
    run_dir = tmp_path / "run_noclass"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo_noclass),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc == 1
    assert not (run_dir / run_tables_pipeline.START_FILE).exists()
    assert not (run_dir / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    repo_ok = _init_git_repo(tmp_path / "repo_ok")
    run_bad_cfg = tmp_path / "run_bad_cfg"
    rc_cfg = run_tables_pipeline.main([
        "--run-dir", str(run_bad_cfg),
        "--repo", str(repo_ok),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--config", str(tmp_path / "nonexistent.properties"),
    ])
    assert rc_cfg == 1
    assert not (run_bad_cfg / run_tables_pipeline.START_FILE).exists()
    assert not (run_bad_cfg / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    repo_no_base_cfg = _init_git_repo(tmp_path / "repo_nobase", with_config=False)
    run_no_base = tmp_path / "run_nobase"
    rc_nobase = run_tables_pipeline.main([
        "--run-dir", str(run_no_base),
        "--repo", str(repo_no_base_cfg),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc_nobase == 1
    assert not (run_no_base / run_tables_pipeline.START_FILE).exists()


def test_write_pipeline_properties_refuses_overwrite(tmp_path):
    run_dir = tmp_path / "run_excl"
    run_tables_pipeline.write_pipeline_properties(run_dir, 1, 1, 0.5)
    with pytest.raises(FileExistsError):
        run_tables_pipeline.write_pipeline_properties(run_dir, 1, 1, 0.5)


def test_guard_refuses_dotdot_through_symlink_and_nonexistent_dotdot(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_sym")
    real_sub = tmp_path / "data" / "census" / "person" / "sub"
    real_sub.mkdir(parents=True)
    sym = tmp_path / "link_to_sub"
    sym.symlink_to(real_sub)

    with pytest.raises(ValueError, match=r"data/census/person"):
        run_tables_pipeline.start(sym / ".." / "x", repo, 1, 1, 0.5, "plain")
    assert not (real_sub.parent / "x").exists()

    with pytest.raises(ValueError, match=r"\.\."):
        run_tables_pipeline.check_not_forbidden_tree(sym / "no_such_dir" / ".." / "x", "run_dir")


def test_guard_refuses_ancestor_run_folder(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_anc")
    pflow = tmp_path / "PFLOW"
    (pflow / "data" / "census" / "person").mkdir(parents=True)

    for ancestor in (pflow, pflow / "data", pflow / "data" / "census"):
        with pytest.raises(ValueError, match=r"data/census/person"):
            run_tables_pipeline.start(ancestor, repo, 1, 1, 0.5, "plain")
        assert not (ancestor / run_tables_pipeline.START_FILE).exists()

    rel_root = tmp_path / "workspace"
    (rel_root / "10_people" / "releases").mkdir(parents=True)
    for ancestor in (rel_root, rel_root / "10_people"):
        with pytest.raises(ValueError, match=r"10_people/releases"):
            run_tables_pipeline.start(ancestor, repo, 1, 1, 0.5, "plain")
        assert not (ancestor / run_tables_pipeline.START_FILE).exists()


def test_guard_refuses_forbidden_path_settings_via_set_and_config(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_paths")
    protected_out = tmp_path / "data" / "census" / "person" / "out"
    run_dir = tmp_path / "safe_run_1"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", f"outputDir={protected_out}",
    ])
    assert rc == 1
    assert not (run_dir / run_tables_pipeline.START_FILE).exists()
    assert not (run_dir / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # Check each of the guarded path-valued settings via --config as well.
    bad_cfg = tmp_path / "bad_cfg.properties"
    bad_rel = tmp_path / "10_people" / "releases" / "sub"
    for key in ("root", "outputDir", "inputDir", "legacy.stat.root", "v33.census.root", "v33.run.dir"):
        bad_cfg.write_text(f"{key}={bad_rel.as_posix()}\n", encoding="utf-8")
        rdir = tmp_path / f"safe_run_{key.replace('.', '_')}"
        rc_cfg = run_tables_pipeline.main([
            "--run-dir", str(rdir),
            "--repo", str(repo),
            "--population-seed", "1",
            "--run-number", "1",
            "--sampling-fraction", "0.5",
            "--trip-step", "plain",
            "--config", str(bad_cfg),
        ])
        assert rc_cfg == 1
        assert not (rdir / run_tables_pipeline.START_FILE).exists()
        assert not (rdir / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()
