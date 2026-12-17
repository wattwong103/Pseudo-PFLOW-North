"""Tests for run_tables_pipeline.py (S2 Task 14)."""
from __future__ import annotations

import hashlib
import json
import os
import re
import stat
import subprocess
from pathlib import Path

import merge_activity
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
        "--classpath", str(repo / "target" / "classes"),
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
            "https://alice:p@github.com/example/Pseudo-PFLOW.git",
        ],
        cwd=repo,
        check=True,
    )
    run_dir = tmp_path / "run_pref"
    facts = run_tables_pipeline.start(run_dir, repo, 1, 1, 0.5, "plain", prefecture=13)
    raw = (run_dir / "run_facts.start.json").read_text(encoding="utf-8")
    assert "alice:p@" not in raw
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


def test_explicit_classpath_refuses_other_class_dir_and_allows_target_classes_plus_jar(
    tmp_path, capsys
):
    repo = _init_git_repo(tmp_path / "repo_cp")
    other_classes = tmp_path / "elsewhere_classes"
    other_classes.mkdir()
    jar_file = tmp_path / "dep.jar"
    jar_file.write_bytes(b"")
    (repo / "target" / "deps-classpath.txt").write_text(f"{jar_file}\n", encoding="utf-8")

    run_bad = tmp_path / "run_bad_cp"
    rc_bad = run_tables_pipeline.main([
        "--run-dir", str(run_bad),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", os.pathsep.join([str(other_classes), str(jar_file)]),
    ])
    assert rc_bad == 1
    assert str(other_classes) in capsys.readouterr().err
    assert not (run_bad / run_tables_pipeline.START_FILE).exists()
    assert not (run_bad / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # Valid classpath: <repo>/target/classes + listed jar (+ bin entry which is dropped).
    run_ok = tmp_path / "run_ok_cp"
    cp_ok = os.pathsep.join([str(repo / "target" / "classes"), str(jar_file), str(repo / "bin")])
    rc_ok = run_tables_pipeline.main([
        "--run-dir", str(run_ok),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", cp_ok,
    ])
    assert rc_ok == 0
    out = capsys.readouterr().out
    assert os.path.realpath(jar_file) in out
    assert (run_ok / run_tables_pipeline.START_FILE).is_file()


def test_explicit_classpath_pins_target_classes_deps_realpaths_and_repo_relative(
    tmp_path, monkeypatch, capsys
):
    work = tmp_path / "work"
    repo = _init_git_repo(work / "repo")
    listed_jar = tmp_path / "listed.jar"
    listed_jar.write_bytes(b"")
    unlisted_jar = tmp_path / "unlisted.jar"
    unlisted_jar.write_bytes(b"")
    (repo / "target" / "deps-classpath.txt").write_text(f"{listed_jar}\n", encoding="utf-8")
    classes_dir = repo / "target" / "classes"

    # Unlisted jar alone is refused.
    run_unlisted_alone = tmp_path / "run_unlisted_alone"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_unlisted_alone),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", str(unlisted_jar),
    ])
    assert rc == 1
    assert str(unlisted_jar) in capsys.readouterr().err
    assert not (run_unlisted_alone / run_tables_pipeline.START_FILE).exists()

    # Unlisted jar after target/classes is refused.
    run_unlisted_after = tmp_path / "run_unlisted_after"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_unlisted_after),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", os.pathsep.join([str(classes_dir), str(unlisted_jar)]),
    ])
    assert rc == 1
    assert str(unlisted_jar) in capsys.readouterr().err
    assert not (run_unlisted_after / run_tables_pipeline.START_FILE).exists()

    # Listed jar placed before target/classes is refused.
    run_jar_first = tmp_path / "run_jar_first"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_jar_first),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", os.pathsep.join([str(listed_jar), str(classes_dir)]),
    ])
    assert rc == 1
    assert str(listed_jar) in capsys.readouterr().err
    assert not (run_jar_first / run_tables_pipeline.START_FILE).exists()

    # target/classes reached through a symlink is accepted; printed commands use the real path.
    classes_link = tmp_path / "classes_symlink"
    classes_link.symlink_to(classes_dir, target_is_directory=True)
    run_sym_cp = tmp_path / "run_sym_cp"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_sym_cp),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", os.pathsep.join([str(classes_link), str(listed_jar)]),
    ])
    assert rc == 0
    out_sym = capsys.readouterr().out
    assert os.path.realpath(classes_dir) in out_sym
    assert "classes_symlink" not in out_sym

    # Relative target/classes is accepted when the launcher's working directory is elsewhere.
    other_cwd = tmp_path / "elsewhere_cwd"
    other_cwd.mkdir()
    monkeypatch.chdir(other_cwd)
    run_rel_ok = tmp_path / "run_rel_ok"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_rel_ok),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", os.path.join("target", "classes"),
    ])
    assert rc == 0
    assert os.path.realpath(classes_dir) in capsys.readouterr().out

    # Relative entry that reaches target/classes only from launcher cwd (not repo) is refused.
    monkeypatch.chdir(work)
    cwd_only_rel = os.path.join("repo", "target", "classes")
    assert Path(cwd_only_rel).resolve() == classes_dir.resolve()
    run_rel_bad = tmp_path / "run_rel_bad"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_rel_bad),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", cwd_only_rel,
    ])
    assert rc == 1
    assert cwd_only_rel in capsys.readouterr().err
    assert not (run_rel_bad / run_tables_pipeline.START_FILE).exists()


def test_run_stops_when_classes_change_between_steps(tmp_path, monkeypatch, capsys):
    repo = _init_git_repo(tmp_path / "repo_run_cls")
    run_dir = tmp_path / "run_cls_drift"
    executed: list[str] = []

    def fake_run_step(cmd: list[str], cwd: Path) -> subprocess.CompletedProcess:
        executed.append(cmd[4])
        if len(executed) == 1:
            (repo / "target" / "classes" / "Dummy.class").write_bytes(b"tampered-bytecode")
        return subprocess.CompletedProcess(cmd, 0)

    monkeypatch.setattr(run_tables_pipeline, "_run_java_step", fake_run_step)
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", str(repo / "target" / "classes"),
        "--run",
    ])
    assert rc == 1
    assert executed == ["pseudo.pre.PopulationGenerator"]
    err = capsys.readouterr().err
    assert "pseudo.pre.PersonFactsGenerator" in err


def test_symlinked_dir_under_target_classes_stops_start_and_run(tmp_path, monkeypatch, capsys):
    ext_dir = tmp_path / "external_classes"
    ext_dir.mkdir()
    (ext_dir / "Extra.class").write_bytes(b"extra-bytecode")

    # 1) Symlinked directory present at start stops start without writing start or properties files.
    repo_start = _init_git_repo(tmp_path / "repo_sym_start")
    (repo_start / "target" / "classes" / "pseudo2").symlink_to(ext_dir, target_is_directory=True)
    run_bad = tmp_path / "run_sym_start"
    rc_start = run_tables_pipeline.main([
        "--run-dir", str(run_bad),
        "--repo", str(repo_start),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", str(repo_start / "target" / "classes"),
    ])
    assert rc_start == 1
    assert "pseudo2" in capsys.readouterr().err
    assert not (run_bad / run_tables_pipeline.START_FILE).exists()
    assert not (run_bad / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 2) Symlinked directory created between steps stops --run before the next step.
    repo_run = _init_git_repo(tmp_path / "repo_sym_run")
    run_dir = tmp_path / "run_sym_between"
    executed: list[str] = []

    def fake_run_step(cmd: list[str], cwd: Path) -> subprocess.CompletedProcess:
        executed.append(cmd[4])
        if len(executed) == 1:
            (repo_run / "target" / "classes" / "pseudo2").symlink_to(
                ext_dir, target_is_directory=True
            )
        return subprocess.CompletedProcess(cmd, 0)

    monkeypatch.setattr(run_tables_pipeline, "_run_java_step", fake_run_step)
    rc_run = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo_run),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", str(repo_run / "target" / "classes"),
        "--run",
    ])
    assert rc_run == 1
    assert executed == ["pseudo.pre.PopulationGenerator"]
    err_run = capsys.readouterr().err
    assert "pseudo.pre.PersonFactsGenerator" in err_run
    assert "pseudo2" in err_run


def test_run_stops_when_pipeline_properties_edited_or_symlinked_between_steps(
    tmp_path, monkeypatch, capsys
):
    repo = _init_git_repo(tmp_path / "repo_props_drift")

    # 1) Edit to pipeline.properties between steps stops --run before the next step.
    run_edit = tmp_path / "run_props_edit"
    executed_edit: list[str] = []

    def fake_edit_step(cmd: list[str], cwd: Path) -> subprocess.CompletedProcess:
        executed_edit.append(cmd[4])
        if len(executed_edit) == 1:
            props = run_edit / run_tables_pipeline.PIPELINE_PROPS_FILE
            props.write_text(
                props.read_text(encoding="utf-8") + "tampered.after.step1=1\n",
                encoding="utf-8",
            )
        return subprocess.CompletedProcess(cmd, 0)

    monkeypatch.setattr(run_tables_pipeline, "_run_java_step", fake_edit_step)
    rc_edit = run_tables_pipeline.main([
        "--run-dir", str(run_edit),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", str(repo / "target" / "classes"),
        "--run",
    ])
    assert rc_edit == 1
    assert executed_edit == ["pseudo.pre.PopulationGenerator"]
    err_edit = capsys.readouterr().err
    assert "pseudo.pre.PersonFactsGenerator" in err_edit
    assert "pipeline.properties" in err_edit

    # 2) Replacement of pipeline.properties by a symlink (even with identical content) stops --run.
    run_sym = tmp_path / "run_props_sym"
    executed_sym: list[str] = []
    outside_props = tmp_path / "outside.properties"

    def fake_sym_step(cmd: list[str], cwd: Path) -> subprocess.CompletedProcess:
        executed_sym.append(cmd[4])
        if len(executed_sym) == 1:
            props = run_sym / run_tables_pipeline.PIPELINE_PROPS_FILE
            outside_props.write_bytes(props.read_bytes())
            props.unlink()
            props.symlink_to(outside_props)
        return subprocess.CompletedProcess(cmd, 0)

    monkeypatch.setattr(run_tables_pipeline, "_run_java_step", fake_sym_step)
    rc_sym = run_tables_pipeline.main([
        "--run-dir", str(run_sym),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", str(repo / "target" / "classes"),
        "--run",
    ])
    assert rc_sym == 1
    assert executed_sym == ["pseudo.pre.PopulationGenerator"]
    err_sym = capsys.readouterr().err
    assert "pseudo.pre.PersonFactsGenerator" in err_sym
    assert "symlink" in err_sym.lower()


@pytest.mark.skipif(os.name == "nt", reason="POSIX file permission bits")
def test_pipeline_properties_mode_is_0600(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_mode")
    run_dir = tmp_path / "run_mode"
    facts = run_tables_pipeline.start(run_dir, repo, 1, 1, 0.5, "plain")
    props_path = run_dir / run_tables_pipeline.PIPELINE_PROPS_FILE
    assert stat.S_IMODE(props_path.stat().st_mode) == 0o600
    assert len(facts["pipeline_properties_sha256"]) == 64

    direct_dir = tmp_path / "run_mode_direct"
    direct_path = run_tables_pipeline.write_pipeline_properties(direct_dir, 1, 1, 0.5)
    assert stat.S_IMODE(direct_path.stat().st_mode) == 0o600


def test_strip_url_userinfo_handles_jdbc_query_tokens_and_preserves_non_urls(tmp_path):
    strip = run_tables_pipeline.strip_url_userinfo
    assert strip("jdbc:postgresql://" + "u:p@host/db") == "jdbc:postgresql://host/db"  # fake credential, split
    assert strip("jdbc:postgresql://h/db;password=x") == "jdbc:postgresql://h/db;password=WITHHELD"
    assert strip("https://u:p@host/x") == "https://host/x"
    assert strip("//u:p@host/x") == "//host/x"
    assert strip("https://h/x?access_token=x&a=1") == "https://h/x?access_token=WITHHELD&a=1"
    assert strip("https://h/x#access_token=x") == "https://h/x#access_token=WITHHELD"
    assert strip("https://h/x?a=1;token=x") == "https://h/x?a=1;token=WITHHELD"
    assert strip("https://h/x?%74%6f%6b%65%6e=x&a=1") == "https://h/x?%74%6f%6b%65%6e=WITHHELD&a=1"
    assert strip("https://u:pa/ss@host/x") is None
    assert strip("https://u:p#x@host/x") is None
    assert strip("https://h/x?a=https%3A%2F%2Fu%3Ap%40h") is None
    assert strip("C:/data//snap@2020") == "C:/data//snap@2020"
    assert strip("a:b@c") == "a:b@c"
    assert strip("plain_setting_value") == "plain_setting_value"

    # Git remote keeps schemeless user:pass@host:path stripping and also redacts query tokens.
    assert strip("u:p@host:org/repo.git", allow_schemeless=True) == "host:org/repo.git"
    assert strip("git@host:org/repo.git", allow_schemeless=True) == "git@host:org/repo.git"
    assert (
        strip("https://u:p@host/org/repo.git?access_token=x&a=1", allow_schemeless=True)
        == "https://host/org/repo.git?access_token=WITHHELD&a=1"
    )
    assert strip("https://u:pa/ss@host/org/repo.git", allow_schemeless=True) is None

    repo = _init_git_repo(tmp_path / "repo_remote_q")
    subprocess.run(
        [
            "git",
            "remote",
            "add",
            "origin",
            "https://u:p@host/org/repo.git?access_token=x&a=1",
        ],
        cwd=repo,
        check=True,
    )
    facts = run_tables_pipeline.start(tmp_path / "run_remote_q", repo, 1, 1, 0.5, "plain")
    assert (
        facts["generating_code"]["repository"]
        == "https://host/org/repo.git?access_token=WITHHELD&a=1"
    )

    # A git remote that must be withheld whole falls back to the repo folder name.
    repo_wh = _init_git_repo(tmp_path / "repo_remote_withheld")
    subprocess.run(
        [
            "git",
            "remote",
            "add",
            "origin",
            "https://u:pa/ss@host/org/repo.git",
        ],
        cwd=repo_wh,
        check=True,
    )
    facts_wh = run_tables_pipeline.start(tmp_path / "run_remote_wh", repo_wh, 1, 1, 0.5, "plain")
    assert facts_wh["generating_code"]["repository"] == "repo_remote_withheld"
    raw_wh = (tmp_path / "run_remote_wh" / run_tables_pipeline.START_FILE).read_text(
        encoding="utf-8"
    )
    assert "pa/ss" not in raw_wh


def test_path_settings_expand_default_pflow_home_refuse_unknown_var_and_resolve_against_repo(
    tmp_path, monkeypatch, capsys
):
    work = tmp_path / "work"
    repo = _init_git_repo(work / "repo")
    monkeypatch.delenv("PFLOW_HOME", raising=False)
    fake_home = tmp_path / "fake_home"
    fake_home.mkdir()
    monkeypatch.setenv("HOME", str(fake_home))
    monkeypatch.setenv("USERPROFILE", str(fake_home))

    # 1) Unset PFLOW_HOME expands via Java PathResolver default; protected path is refused.
    run1 = tmp_path / "run_pflow_default"
    rc1 = run_tables_pipeline.main([
        "--run-dir", str(run1),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", "outputDir=${PFLOW_HOME}/data/census/person/x",
    ])
    assert rc1 == 1
    assert not (run1 / run_tables_pipeline.START_FILE).exists()
    err1 = capsys.readouterr().err
    assert "outputDir" in err1 and "data/census/person" in err1

    # On POSIX, verify ${PFLOW_HOME} itself expanded to <fake_home>/Dropbox/PFLOW.
    if os.name != "nt":
        (fake_home / "Dropbox" / "PFLOW" / "data" / "census" / "person").mkdir(parents=True)
        run1b = tmp_path / "run_pflow_default_root"
        rc1b = run_tables_pipeline.main([
            "--run-dir", str(run1b),
            "--repo", str(repo),
            "--population-seed", "1",
            "--run-number", "1",
            "--sampling-fraction", "0.5",
            "--trip-step", "plain",
            "--set", "outputDir=${PFLOW_HOME}",
        ])
        assert rc1b == 1
        assert not (run1b / run_tables_pipeline.START_FILE).exists()
        err1b = capsys.readouterr().err
        assert "outputDir" in err1b and "data/census/person" in err1b

    # 2) Unknown ${OTHER} placeholder is refused naming the key.
    run2 = tmp_path / "run_other_var"
    rc2 = run_tables_pipeline.main([
        "--run-dir", str(run2),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", "outputDir=${OTHER}/x",
    ])
    assert rc2 == 1
    assert "outputDir" in capsys.readouterr().err
    assert not (run2 / run_tables_pipeline.START_FILE).exists()

    # 3) Relative outputDir that reaches a protected tree from repo, but not from cwd, is refused.
    (work / "data" / "census" / "person").mkdir(parents=True)
    safe_cwd = tmp_path / "unrelated" / "deep" / "cwd"
    safe_cwd.mkdir(parents=True)
    monkeypatch.chdir(safe_cwd)
    # Sanity: '..' from safe_cwd is safe.
    run_tables_pipeline.check_not_forbidden_tree(Path(".."), "outputDir")

    run3 = tmp_path / "run_rel_from_repo"
    rc3 = run_tables_pipeline.main([
        "--run-dir", str(run3),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", "outputDir=..",
    ])
    assert rc3 == 1
    assert not (run3 / run_tables_pipeline.START_FILE).exists()
    err3 = capsys.readouterr().err
    assert "outputDir" in err3 and "data/census/person" in err3


def test_resolve_prop_path_does_not_expand_tilde(tmp_path, monkeypatch, capsys):
    repo = _init_git_repo(tmp_path / "repo_tilde")
    fake_home = tmp_path / "fake_home"
    (fake_home / "data" / "census" / "person").mkdir(parents=True)
    monkeypatch.setenv("HOME", str(fake_home))
    monkeypatch.setenv("USERPROFILE", str(fake_home))

    assert run_tables_pipeline._resolve_prop_path("~/x", repo) == repo.resolve() / "~" / "x"
    # '~' is relative to repo (matching Java PathResolver), not $HOME.
    run_tables_pipeline._check_path_settings({"outputDir": "~"}, repo=repo)

    (repo / "~" / "data" / "census" / "person").mkdir(parents=True)
    run_bad = tmp_path / "run_tilde_protected"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_bad),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", "outputDir=~",
    ])
    assert rc == 1
    err = capsys.readouterr().err
    assert "outputDir" in err and "data/census/person" in err
    assert not (run_bad / run_tables_pipeline.START_FILE).exists()


def test_get_pflow_home_windows_default_and_trailing_slash(monkeypatch):
    monkeypatch.delenv("PFLOW_HOME", raising=False)
    monkeypatch.setattr(run_tables_pipeline.platform, "system", lambda: "Windows")
    assert run_tables_pipeline.get_pflow_home() == merge_activity.WINDOWS_DEFAULT_PFLOW_HOME

    monkeypatch.setenv("PFLOW_HOME", "/custom/pflow/")
    assert run_tables_pipeline.get_pflow_home() == "/custom/pflow"


def test_main_records_classpath_jars_in_start_facts(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_jar_facts")
    jar_file = tmp_path / "dep-1.0.jar"
    jar_bytes = b"fake-jar-bytes-v1"
    jar_file.write_bytes(jar_bytes)
    (repo / "target" / "deps-classpath.txt").write_text(f"{jar_file}\n", encoding="utf-8")

    run_dir = tmp_path / "run_jar_facts"
    cp = os.pathsep.join([str(repo / "target" / "classes"), str(jar_file)])
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", cp,
    ])
    assert rc == 0
    saved = json.loads((run_dir / run_tables_pipeline.START_FILE).read_text(encoding="utf-8"))
    assert saved["classpath_jars"] == [
        {
            "name": "dep-1.0.jar",
            "sha256": hashlib.sha256(jar_bytes).hexdigest(),
        }
    ]


def test_run_stops_when_classpath_jar_changes_between_steps(tmp_path, monkeypatch, capsys):
    repo = _init_git_repo(tmp_path / "repo_jar_drift")
    jar_file = tmp_path / "dep-drift.jar"
    jar_file.write_bytes(b"original-jar-bytes")
    (repo / "target" / "deps-classpath.txt").write_text(f"{jar_file}\n", encoding="utf-8")

    run_dir = tmp_path / "run_jar_drift"
    executed: list[str] = []

    def fake_run_step(cmd: list[str], cwd: Path) -> subprocess.CompletedProcess:
        executed.append(cmd[4])
        if len(executed) == 1:
            jar_file.write_bytes(b"tampered-jar-bytes")
        return subprocess.CompletedProcess(cmd, 0)

    monkeypatch.setattr(run_tables_pipeline, "_run_java_step", fake_run_step)
    cp = os.pathsep.join([str(repo / "target" / "classes"), str(jar_file)])
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", cp,
        "--run",
    ])
    assert rc == 1
    assert executed == ["pseudo.pre.PopulationGenerator"]
    err = capsys.readouterr().err
    assert "classpath jars changed" in err
    assert "pseudo.pre.PersonFactsGenerator" in err
    assert "dep-drift.jar" in err


def test_main_refuses_directory_or_missing_file_as_second_classpath_entry(tmp_path, capsys):
    repo = _init_git_repo(tmp_path / "repo_bad_jar_entry")
    jar_dir = tmp_path / "not_a_file.jar"
    jar_dir.mkdir()
    missing_jar = tmp_path / "missing.jar"

    # 1) Second entry via deps-classpath.txt is a directory -> refused by fingerprint_classpath_jars.
    (repo / "target" / "deps-classpath.txt").write_text(f"{jar_dir}\n", encoding="utf-8")
    run_dir_entry = tmp_path / "run_dir_entry"
    rc_dir = run_tables_pipeline.main([
        "--run-dir", str(run_dir_entry),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc_dir == 1
    assert str(jar_dir) in capsys.readouterr().err
    assert not (run_dir_entry / run_tables_pipeline.START_FILE).exists()
    assert not (run_dir_entry / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 2) Second entry via deps-classpath.txt is a missing file -> refused by fingerprint_classpath_jars.
    (repo / "target" / "deps-classpath.txt").write_text(f"{missing_jar}\n", encoding="utf-8")
    run_missing_entry = tmp_path / "run_missing_entry"
    rc_missing = run_tables_pipeline.main([
        "--run-dir", str(run_missing_entry),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc_missing == 1
    assert str(missing_jar) in capsys.readouterr().err
    assert not (run_missing_entry / run_tables_pipeline.START_FILE).exists()
    assert not (run_missing_entry / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 3) Explicit --classpath with a directory or missing second entry is also refused.
    for label, bad_entry in (("exp_dir", jar_dir), ("exp_missing", missing_jar)):
        run_exp = tmp_path / f"run_{label}"
        cp = os.pathsep.join([str(repo / "target" / "classes"), str(bad_entry)])
        rc_exp = run_tables_pipeline.main([
            "--run-dir", str(run_exp),
            "--repo", str(repo),
            "--population-seed", "1",
            "--run-number", "1",
            "--sampling-fraction", "0.5",
            "--trip-step", "plain",
            "--classpath", cp,
        ])
        assert rc_exp == 1
        assert str(bad_entry) in capsys.readouterr().err
        assert not (run_exp / run_tables_pipeline.START_FILE).exists()
        assert not (run_exp / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()


def test_fingerprint_classpath_jars_preserves_order_and_resolves_symlinks(tmp_path):
    classes_dir = tmp_path / "classes"
    classes_dir.mkdir()
    jar_z = tmp_path / "z-first.jar"
    jar_z_bytes = b"jar-z-content"
    jar_z.write_bytes(jar_z_bytes)

    real_target = tmp_path / "real-target.jar"
    real_target_bytes = b"real-target-jar-content"
    real_target.write_bytes(real_target_bytes)

    jar_link = tmp_path / "a-alias.jar"
    jar_link.symlink_to(real_target)

    cp = os.pathsep.join([str(classes_dir), "", str(jar_z), str(jar_link)])
    result = run_tables_pipeline.fingerprint_classpath_jars(cp)
    assert result == [
        {"name": "z-first.jar", "sha256": hashlib.sha256(jar_z_bytes).hexdigest()},
        {"name": "real-target.jar", "sha256": hashlib.sha256(real_target_bytes).hexdigest()},
    ]

    bad_dir = tmp_path / "subdir"
    bad_dir.mkdir()
    with pytest.raises(ValueError, match="subdir"):
        run_tables_pipeline.fingerprint_classpath_jars(
            os.pathsep.join([str(classes_dir), str(bad_dir)])
        )
    with pytest.raises(ValueError, match="no_such.jar"):
        run_tables_pipeline.fingerprint_classpath_jars(
            os.pathsep.join([str(classes_dir), str(tmp_path / "no_such.jar")])
        )


@pytest.mark.skipif(
    os.name == "nt" or (hasattr(os, "geteuid") and os.geteuid() == 0),
    reason="POSIX non-root directory permission check",
)
def test_fingerprint_classes_raises_on_unreadable_subdir(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_unreadable")
    locked = repo / "target" / "classes" / "locked"
    locked.mkdir()
    (locked / "Hidden.class").write_bytes(b"hidden-class-bytes")
    locked.chmod(0o000)
    try:
        with pytest.raises(OSError):
            run_tables_pipeline.fingerprint_classes(repo)
    finally:
        locked.chmod(0o700)


def test_default_classpath_resolves_relative_deps_against_repo_not_cwd(tmp_path, monkeypatch):
    repo = _init_git_repo(tmp_path / "repo_rel_dep")
    repo_jar = repo / "lib" / "dep-rel.jar"
    repo_jar.parent.mkdir(parents=True, exist_ok=True)
    repo_jar_bytes = b"repo-relative-dep-bytes"
    repo_jar.write_bytes(repo_jar_bytes)
    (repo / "target" / "deps-classpath.txt").write_text("lib/dep-rel.jar\n", encoding="utf-8")

    decoy_cwd = tmp_path / "decoy_cwd"
    decoy_jar = decoy_cwd / "lib" / "dep-rel.jar"
    decoy_jar.parent.mkdir(parents=True, exist_ok=True)
    decoy_jar_bytes = b"decoy-cwd-dep-bytes"
    decoy_jar.write_bytes(decoy_jar_bytes)

    monkeypatch.chdir(decoy_cwd)

    cp = run_tables_pipeline.resolve_classpath(repo)
    parts = cp.split(os.pathsep)
    assert len(parts) == 2
    assert os.path.realpath(parts[0]) == os.path.realpath(repo / "target" / "classes")
    assert parts[1] == os.path.realpath(repo_jar)
    assert os.path.realpath(parts[1]) == os.path.realpath(repo_jar)
    assert os.path.realpath(parts[1]) != os.path.realpath(decoy_jar)

    run_dir = tmp_path / "run_rel_dep"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc == 0
    saved = json.loads((run_dir / run_tables_pipeline.START_FILE).read_text(encoding="utf-8"))
    expected_sha = hashlib.sha256(repo_jar_bytes).hexdigest()
    decoy_sha = hashlib.sha256(decoy_jar_bytes).hexdigest()
    assert expected_sha != decoy_sha
    assert saved["classpath_jars"] == [
        {
            "name": "dep-rel.jar",
            "sha256": expected_sha,
        }
    ]


def test_default_classpath_resolves_symlinked_absolute_deps_entry_to_realpath(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_sym_dep")
    real_jar = tmp_path / "real-store" / "actual-dep.jar"
    real_jar.parent.mkdir(parents=True, exist_ok=True)
    real_jar.write_bytes(b"symlinked-dep-bytes")

    link_jar = tmp_path / "alias-dep.jar"
    link_jar.symlink_to(real_jar)

    deps_text = os.pathsep.join(["", "bin", str(link_jar)]) + "\n"
    (repo / "target" / "deps-classpath.txt").write_text(deps_text, encoding="utf-8")

    cp = run_tables_pipeline.resolve_classpath(repo)
    parts = cp.split(os.pathsep)
    assert len(parts) == 2
    assert os.path.realpath(parts[0]) == os.path.realpath(repo / "target" / "classes")
    assert parts[1] == os.path.realpath(real_jar)
    assert os.path.realpath(parts[1]) == os.path.realpath(real_jar)
    assert "alias-dep.jar" not in parts[1]


def test_guard_refuses_protected_write_keys_in_repo_layers(tmp_path, capsys):
    # 1) config.local.properties with outputDir under data/census/person
    repo_local = _init_git_repo(tmp_path / "repo_local_bad")
    bad_local_out = tmp_path / "data" / "census" / "person" / "out"
    (repo_local / "src" / "main" / "resources" / "config.local.properties").write_text(
        f"outputDir={bad_local_out.as_posix()}\n", encoding="utf-8"
    )
    run_local = tmp_path / "run_local_bad"
    rc_local = run_tables_pipeline.main([
        "--run-dir", str(run_local),
        "--repo", str(repo_local),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc_local == 1
    err_local = capsys.readouterr().err
    assert "outputDir in config.local.properties" in err_local
    assert "data/census/person" in err_local
    assert "Missing required base config" not in err_local
    assert not (run_local / run_tables_pipeline.START_FILE).exists()
    assert not (run_local / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 2) Base config.properties (committed) with root under data/census/person
    repo_base = _init_git_repo(tmp_path / "repo_base_bad")
    bad_base_root = tmp_path / "data" / "census" / "person" / "root"
    (repo_base / "src" / "main" / "resources" / "config.properties").write_text(
        f"max.walk.distance=3000.0\nroot={bad_base_root.as_posix()}\n", encoding="utf-8"
    )
    subprocess.run(["git", "add", "."], cwd=repo_base, check=True)
    subprocess.run(
        ["git", "commit", "-m", "set forbidden root in base config"],
        cwd=repo_base,
        check=True,
        capture_output=True,
    )
    run_base = tmp_path / "run_base_bad"
    rc_base = run_tables_pipeline.main([
        "--run-dir", str(run_base),
        "--repo", str(repo_base),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc_base == 1
    err_base = capsys.readouterr().err
    assert "root in config.properties" in err_base
    assert "data/census/person" in err_base
    assert "Missing required base config" not in err_base
    assert not (run_base / run_tables_pipeline.START_FILE).exists()
    assert not (run_base / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 3) config.pref.13.properties (committed) with outputDir under data/census/person
    repo_pref = _init_git_repo(tmp_path / "repo_pref_bad")
    bad_pref_out = tmp_path / "data" / "census" / "person" / "pref_out"
    (repo_pref / "src" / "main" / "resources" / "config.pref.13.properties").write_text(
        f"outputDir={bad_pref_out.as_posix()}\n", encoding="utf-8"
    )
    subprocess.run(["git", "add", "."], cwd=repo_pref, check=True)
    subprocess.run(
        ["git", "commit", "-m", "set forbidden outputDir in pref 13 config"],
        cwd=repo_pref,
        check=True,
        capture_output=True,
    )
    run_pref = tmp_path / "run_pref_bad"
    rc_pref = run_tables_pipeline.main([
        "--run-dir", str(run_pref),
        "--repo", str(repo_pref),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--prefecture", "13",
    ])
    assert rc_pref == 1
    err_pref = capsys.readouterr().err
    assert "outputDir in config.pref.13.properties" in err_pref
    assert "data/census/person" in err_pref
    assert "Missing required base config" not in err_pref
    assert not (run_pref / run_tables_pipeline.START_FILE).exists()
    assert not (run_pref / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()


def test_guard_refuses_write_key_containing_protected_tree(tmp_path, capsys):
    pf = tmp_path / "pf"
    (pf / "data" / "census" / "person").mkdir(parents=True)

    # 1) Refused from config.local.properties
    repo_local = _init_git_repo(tmp_path / "repo_local_contains")
    (repo_local / "src" / "main" / "resources" / "config.local.properties").write_text(
        f"outputDir={pf.as_posix()}\n", encoding="utf-8"
    )
    run_local = tmp_path / "run_local_contains"
    rc_local = run_tables_pipeline.main([
        "--run-dir", str(run_local),
        "--repo", str(repo_local),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc_local == 1
    err_local = capsys.readouterr().err
    assert "outputDir in config.local.properties" in err_local
    assert "data/census/person" in err_local
    assert "Missing required base config" not in err_local
    assert not (run_local / run_tables_pipeline.START_FILE).exists()
    assert not (run_local / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 2) Refused from --set
    repo_set = _init_git_repo(tmp_path / "repo_set_contains")
    run_set = tmp_path / "run_set_contains"
    rc_set = run_tables_pipeline.main([
        "--run-dir", str(run_set),
        "--repo", str(repo_set),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", f"outputDir={pf.as_posix()}",
    ])
    assert rc_set == 1
    err_set = capsys.readouterr().err
    assert "outputDir in --set" in err_set
    assert "data/census/person" in err_set
    assert "Missing required base config" not in err_set
    assert not (run_set / run_tables_pipeline.START_FILE).exists()
    assert not (run_set / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()


def test_guard_accepts_read_keys_containing_protected_tree(tmp_path):
    pf = tmp_path / "pf"
    (pf / "data" / "census" / "person").mkdir(parents=True)
    census_dir = pf / "data" / "census"

    # 1) legacy.stat.root=<tmp>/pf/data/census/ in base config.properties
    repo_base = _init_git_repo(tmp_path / "repo_read_base")
    (repo_base / "src" / "main" / "resources" / "config.properties").write_text(
        f"max.walk.distance=3000.0\nlegacy.stat.root={census_dir.as_posix()}/\n",
        encoding="utf-8",
    )
    subprocess.run(["git", "add", "."], cwd=repo_base, check=True)
    subprocess.run(
        ["git", "commit", "-m", "add legacy.stat.root containing person"],
        cwd=repo_base,
        check=True,
        capture_output=True,
    )
    run_base = tmp_path / "run_read_base"
    rc_base = run_tables_pipeline.main([
        "--run-dir", str(run_base),
        "--repo", str(repo_base),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc_base == 0
    assert (run_base / run_tables_pipeline.START_FILE).is_file()

    # 2) inputDir=<tmp>/pf in config.local.properties
    repo_local = _init_git_repo(tmp_path / "repo_read_local")
    (repo_local / "src" / "main" / "resources" / "config.local.properties").write_text(
        f"inputDir={pf.as_posix()}\n", encoding="utf-8"
    )
    run_local = tmp_path / "run_read_local"
    rc_local = run_tables_pipeline.main([
        "--run-dir", str(run_local),
        "--repo", str(repo_local),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc_local == 0
    assert (run_local / run_tables_pipeline.START_FILE).is_file()

    # 3) v33.census.root=<tmp>/pf/data/census via --set
    repo_set = _init_git_repo(tmp_path / "repo_read_set")
    run_set = tmp_path / "run_read_set"
    rc_set = run_tables_pipeline.main([
        "--run-dir", str(run_set),
        "--repo", str(repo_set),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", f"v33.census.root={census_dir.as_posix()}",
    ])
    assert rc_set == 0
    assert (run_set / run_tables_pipeline.START_FILE).is_file()


def test_guard_refuses_read_keys_inside_protected_tree_from_every_layer(tmp_path, capsys):
    pf = tmp_path / "pf"
    (pf / "data" / "census" / "person").mkdir(parents=True)
    person_x = pf / "data" / "census" / "person" / "x"
    releases_r = tmp_path / "10_people" / "releases" / "r"

    # 1) legacy.stat.root inside data/census/person in config.local.properties
    repo_local = _init_git_repo(tmp_path / "repo_read_in_local")
    (repo_local / "src" / "main" / "resources" / "config.local.properties").write_text(
        f"legacy.stat.root={person_x.as_posix()}\n", encoding="utf-8"
    )
    run_local = tmp_path / "run_read_in_local"
    rc_local = run_tables_pipeline.main([
        "--run-dir", str(run_local),
        "--repo", str(repo_local),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc_local == 1
    err_local = capsys.readouterr().err
    assert "legacy.stat.root in config.local.properties" in err_local
    assert "data/census/person" in err_local
    assert "Missing required base config" not in err_local
    assert not (run_local / run_tables_pipeline.START_FILE).exists()
    assert not (run_local / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 2) v33.census.root inside 10_people/releases via --set
    repo_set = _init_git_repo(tmp_path / "repo_read_in_set")
    run_set = tmp_path / "run_read_in_set"
    rc_set = run_tables_pipeline.main([
        "--run-dir", str(run_set),
        "--repo", str(repo_set),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", f"v33.census.root={releases_r.as_posix()}",
    ])
    assert rc_set == 1
    err_set = capsys.readouterr().err
    assert "v33.census.root in --set" in err_set
    assert "10_people/releases" in err_set
    assert "Missing required base config" not in err_set
    assert not (run_set / run_tables_pipeline.START_FILE).exists()
    assert not (run_set / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 3) inputDir inside data/census/person in base config.properties
    repo_base = _init_git_repo(tmp_path / "repo_read_in_base")
    (repo_base / "src" / "main" / "resources" / "config.properties").write_text(
        f"max.walk.distance=3000.0\ninputDir={person_x.as_posix()}\n", encoding="utf-8"
    )
    subprocess.run(["git", "add", "."], cwd=repo_base, check=True)
    subprocess.run(
        ["git", "commit", "-m", "set forbidden inputDir in base config"],
        cwd=repo_base,
        check=True,
        capture_output=True,
    )
    run_base = tmp_path / "run_read_in_base"
    rc_base = run_tables_pipeline.main([
        "--run-dir", str(run_base),
        "--repo", str(repo_base),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc_base == 1
    err_base = capsys.readouterr().err
    assert "inputDir in config.properties" in err_base
    assert "data/census/person" in err_base
    assert "Missing required base config" not in err_base
    assert not (run_base / run_tables_pipeline.START_FILE).exists()
    assert not (run_base / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 4) v33.census.root inside 10_people/releases in config.pref.13.properties
    repo_pref = _init_git_repo(tmp_path / "repo_read_in_pref")
    (repo_pref / "src" / "main" / "resources" / "config.pref.13.properties").write_text(
        f"v33.census.root={releases_r.as_posix()}\n", encoding="utf-8"
    )
    subprocess.run(["git", "add", "."], cwd=repo_pref, check=True)
    subprocess.run(
        ["git", "commit", "-m", "set forbidden v33.census.root in pref 13 config"],
        cwd=repo_pref,
        check=True,
        capture_output=True,
    )
    run_pref = tmp_path / "run_read_in_pref"
    rc_pref = run_tables_pipeline.main([
        "--run-dir", str(run_pref),
        "--repo", str(repo_pref),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--prefecture", "13",
    ])
    assert rc_pref == 1
    err_pref = capsys.readouterr().err
    assert "v33.census.root in config.pref.13.properties" in err_pref
    assert "10_people/releases" in err_pref
    assert "Missing required base config" not in err_pref
    assert not (run_pref / run_tables_pipeline.START_FILE).exists()
    assert not (run_pref / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 5) Read key reaching a protected tree through a symlinked ancestor is still refused
    sym_person = tmp_path / "innocent_census_link"
    sym_person.symlink_to(pf / "data" / "census" / "person", target_is_directory=True)
    run_sym = tmp_path / "run_read_in_sym"
    rc_sym = run_tables_pipeline.main([
        "--run-dir", str(run_sym),
        "--repo", str(repo_set),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", f"legacy.stat.root={(sym_person / 'x').as_posix()}",
    ])
    assert rc_sym == 1
    err_sym = capsys.readouterr().err
    assert "legacy.stat.root in --set" in err_sym
    assert "data/census/person" in err_sym
    assert "Missing required base config" not in err_sym
    assert not (run_sym / run_tables_pipeline.START_FILE).exists()
    assert not (run_sym / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()


def test_guard_checks_overridden_lower_layer_and_layered_props(tmp_path, capsys):
    # 1) Base config.properties with forbidden outputDir is refused even when --set overrides it
    repo = _init_git_repo(tmp_path / "repo_overridden_base")
    bad_out = tmp_path / "data" / "census" / "person" / "o"
    safe_out = tmp_path / "safe_out"
    (repo / "src" / "main" / "resources" / "config.properties").write_text(
        f"max.walk.distance=3000.0\noutputDir={bad_out.as_posix()}\n", encoding="utf-8"
    )
    subprocess.run(["git", "add", "."], cwd=repo, check=True)
    subprocess.run(
        ["git", "commit", "-m", "set forbidden outputDir in base config"],
        cwd=repo,
        check=True,
        capture_output=True,
    )
    run_dir = tmp_path / "run_overridden_base"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", f"outputDir={safe_out.as_posix()}",
    ])
    assert rc == 1
    err = capsys.readouterr().err
    assert "outputDir in config.properties" in err
    assert "data/census/person" in err
    assert "Missing required base config" not in err
    assert not (run_dir / run_tables_pipeline.START_FILE).exists()
    assert not (run_dir / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 2) --config/--set errors still come before a missing-base-config error
    repo_nobase = _init_git_repo(tmp_path / "repo_nobase_set_first", with_config=False)
    run_nobase = tmp_path / "run_nobase_set_first"
    rc_nobase = run_tables_pipeline.main([
        "--run-dir", str(run_nobase),
        "--repo", str(repo_nobase),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", f"outputDir={bad_out.as_posix()}",
    ])
    assert rc_nobase == 1
    err_nobase = capsys.readouterr().err
    assert "outputDir in --set" in err_nobase
    assert "data/census/person" in err_nobase
    assert "Missing required base config" not in err_nobase
    assert not (run_nobase / run_tables_pipeline.START_FILE).exists()
    assert not (run_nobase / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # 3) Explicit layered_props passed to _prepare_pipeline_properties is checked as 'layered properties'
    with pytest.raises(ValueError, match=r"outputDir in layered properties.*data/census/person"):
        run_tables_pipeline._prepare_pipeline_properties(
            tmp_path / "run_layered_bad",
            1,
            1,
            0.5,
            layered_props={"outputDir": bad_out.as_posix()},
        )


def test_check_not_forbidden_tree_check_contains_flag(tmp_path):
    pf = tmp_path / "pf"
    (pf / "data" / "census" / "person").mkdir(parents=True)

    # check_contains=False allows a folder that merely contains a protected tree...
    run_tables_pipeline.check_not_forbidden_tree(pf, "x", check_contains=False)

    # ...while the default (check_contains=True) refuses it.
    with pytest.raises(ValueError, match=r"data/census/person"):
        run_tables_pipeline.check_not_forbidden_tree(pf, "x")

    # At or inside a protected tree is still refused with check_contains=False.
    with pytest.raises(ValueError, match=r"data/census/person"):
        run_tables_pipeline.check_not_forbidden_tree(
            pf / "data" / "census" / "person" / "sub", "x", check_contains=False
        )

    assert run_tables_pipeline.WRITE_PATH_SETTING_KEYS == ("root", "outputDir", "v33.run.dir")
    assert run_tables_pipeline.READ_PATH_SETTING_KEYS == (
        "inputDir",
        "legacy.stat.root",
        "v33.census.root",
        "busStopDir",
        "networkDir",
    )
    assert set(run_tables_pipeline.PATH_SETTING_KEYS) == (
        set(run_tables_pipeline.WRITE_PATH_SETTING_KEYS)
        | set(run_tables_pipeline.READ_PATH_SETTING_KEYS)
    )
    assert len(run_tables_pipeline.PATH_SETTING_KEYS) == 8


def test_load_property_layers_and_load_layered_properties_precedence(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_layers")
    res_dir = repo / "src" / "main" / "resources"
    (res_dir / "config.properties").write_text(
        "a=base\nb=base\nc=base\nd=base\ne=base\n", encoding="utf-8"
    )
    (res_dir / "config.pref.13.properties").write_text(
        "b=pref\nc=pref\nd=pref\ne=pref\n", encoding="utf-8"
    )
    (res_dir / "config.local.properties").write_text(
        "c=local\nd=local\ne=local\n", encoding="utf-8"
    )
    extra_cfg = tmp_path / "extra.properties"
    extra_cfg.write_text("d=cfg\ne=cfg\n", encoding="utf-8")
    overrides = {"e": "set"}

    # Base + local + --config + --set (without prefecture)
    layers_no_pref = run_tables_pipeline.load_property_layers(
        repo, base_config=extra_cfg, overrides=overrides
    )
    assert layers_no_pref == [
        ("config.properties", {"a": "base", "b": "base", "c": "base", "d": "base", "e": "base"}),
        ("config.local.properties", {"c": "local", "d": "local", "e": "local"}),
        ("--config extra.properties", {"d": "cfg", "e": "cfg"}),
        ("--set", {"e": "set"}),
    ]
    merged_no_pref = run_tables_pipeline.load_layered_properties(
        repo, base_config=extra_cfg, overrides=overrides
    )
    assert merged_no_pref == {"a": "base", "b": "base", "c": "local", "d": "cfg", "e": "set"}

    # With prefecture layer included
    layers_with_pref = run_tables_pipeline.load_property_layers(
        repo, prefecture=13, base_config=extra_cfg, overrides=overrides
    )
    assert layers_with_pref == [
        ("config.properties", {"a": "base", "b": "base", "c": "base", "d": "base", "e": "base"}),
        ("config.pref.13.properties", {"b": "pref", "c": "pref", "d": "pref", "e": "pref"}),
        ("config.local.properties", {"c": "local", "d": "local", "e": "local"}),
        ("--config extra.properties", {"d": "cfg", "e": "cfg"}),
        ("--set", {"e": "set"}),
    ]
    merged_with_pref = run_tables_pipeline.load_layered_properties(
        repo, prefecture=13, base_config=extra_cfg, overrides=overrides
    )
    assert merged_with_pref == {"a": "base", "b": "pref", "c": "local", "d": "cfg", "e": "set"}

    # Missing base config still raises FileNotFoundError
    repo_nobase = _init_git_repo(tmp_path / "repo_layers_nobase", with_config=False)
    with pytest.raises(FileNotFoundError, match=r"Missing required base config"):
        run_tables_pipeline.load_property_layers(repo_nobase)
    with pytest.raises(FileNotFoundError, match=r"Missing required base config"):
        run_tables_pipeline.load_layered_properties(repo_nobase)


def test_guard_refuses_config_file_with_config_layer_label(tmp_path, capsys):
    repo = _init_git_repo(tmp_path / "repo_cfg_label")
    bad_out = tmp_path / "data" / "census" / "person" / "c"
    bad_cfg = tmp_path / "bad.properties"
    bad_cfg.write_text(f"outputDir={bad_out.as_posix()}\n", encoding="utf-8")

    run_dir = tmp_path / "run_cfg_label"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--config", str(bad_cfg),
    ])
    assert rc == 1
    err = capsys.readouterr().err
    assert "outputDir in --config bad.properties" in err
    assert "data/census/person" in err
    assert "Missing required base config" not in err
    assert not (run_dir / run_tables_pipeline.START_FILE).exists()
    assert not (run_dir / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()


def test_guard_checks_config_file_before_missing_base_config(tmp_path, capsys):
    repo = _init_git_repo(tmp_path / "repo_cfg_nobase", with_config=False)
    bad_out = tmp_path / "data" / "census" / "person" / "c"
    bad_cfg = tmp_path / "bad.properties"
    bad_cfg.write_text(f"outputDir={bad_out.as_posix()}\n", encoding="utf-8")

    run_dir = tmp_path / "run_cfg_nobase"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--config", str(bad_cfg),
    ])
    assert rc == 1
    err = capsys.readouterr().err
    assert "outputDir in --config bad.properties" in err
    assert "data/census/person" in err
    assert "Missing required base config" not in err
    assert not (run_dir / run_tables_pipeline.START_FILE).exists()
    assert not (run_dir / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()


def test_guard_refuses_unexpanded_placeholder_in_repo_layer(tmp_path, capsys):
    repo = _init_git_repo(tmp_path / "repo_placeholder_local")
    (repo / "src" / "main" / "resources" / "config.local.properties").write_text(
        "outputDir=${NOT_A_REAL_VAR}/out\n", encoding="utf-8"
    )

    run_dir = tmp_path / "run_placeholder_local"
    rc = run_tables_pipeline.main([
        "--run-dir", str(run_dir),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
    ])
    assert rc == 1
    err = capsys.readouterr().err
    assert "outputDir in config.local.properties" in err
    assert "unexpanded placeholder" in err
    assert "Missing required base config" not in err
    assert not (run_dir / run_tables_pipeline.START_FILE).exists()
    assert not (run_dir / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()
    assert not run_dir.exists()


def test_prepare_pipeline_properties_matches_layered_merge(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_merge_agree")
    res_dir = repo / "src" / "main" / "resources"
    safe_base = tmp_path / "safe_base_out"
    safe_local = tmp_path / "safe_local_out"
    safe_cfg = tmp_path / "safe_cfg_out"

    (res_dir / "config.properties").write_text(
        f"k1=base\nk2=base\nk3=base\nk4=base\nk5=base\noutputDir={safe_base.as_posix()}\n",
        encoding="utf-8",
    )
    (res_dir / "config.pref.13.properties").write_text(
        "k2=pref\nk3=pref\nk4=pref\nk5=pref\n", encoding="utf-8"
    )
    (res_dir / "config.local.properties").write_text(
        f"k3=local\nk4=local\nk5=local\noutputDir={safe_local.as_posix()}\n",
        encoding="utf-8",
    )
    cfg_file = tmp_path / "override.properties"
    cfg_file.write_text(
        f"k4=cfg\nk5=cfg\noutputDir={safe_cfg.as_posix()}\n", encoding="utf-8"
    )
    overrides = {"k5": "set"}
    run_dir = tmp_path / "run_merge_agree"

    four_keys = {
        "v33.run.dir": run_dir.resolve().as_posix(),
        "population.seed": "1",
        "run.number": "2",
        "sampling.fraction": "0.5",
    }

    prepared = run_tables_pipeline._prepare_pipeline_properties(
        run_dir,
        1,
        2,
        0.5,
        base_config=cfg_file,
        overrides=overrides,
        repo=repo,
        prefecture=13,
    )
    expected = run_tables_pipeline.load_layered_properties(
        repo,
        prefecture=13,
        base_config=cfg_file,
        overrides=overrides,
    )
    expected.update(four_keys)
    assert prepared == expected
    assert prepared["k1"] == "base"
    assert prepared["k2"] == "pref"
    assert prepared["k3"] == "local"
    assert prepared["k4"] == "cfg"
    assert prepared["k5"] == "set"
    assert prepared["outputDir"] == safe_cfg.as_posix()

    # With repo=None (only --config and --set), matches _merge_layers plus the four keys.
    prepared_no_repo = run_tables_pipeline._prepare_pipeline_properties(
        run_dir,
        1,
        2,
        0.5,
        base_config=cfg_file,
        overrides=overrides,
        repo=None,
    )
    cfg_props = run_tables_pipeline.parse_properties_file(cfg_file)
    expected_no_repo = run_tables_pipeline._merge_layers([
        (f"--config {cfg_file.name}", cfg_props),
        ("--set", overrides),
    ])
    expected_no_repo.update(four_keys)
    assert prepared_no_repo == expected_no_repo
    assert prepared_no_repo["k4"] == "cfg"
    assert prepared_no_repo["k5"] == "set"
    assert prepared_no_repo["outputDir"] == safe_cfg.as_posix()


def _populate_step1to3_run_folder(
    run_dir: Path,
    repo: Path,
    *,
    population_seed: int = 1,
    run_number: int = 1,
    sampling_fraction: float = 0.5,
    prefecture: int | None = None,
    overrides: dict[str, str] | None = None,
    cities: tuple[str, ...] = ("13101",),
) -> Path:
    """Create a complete step 1-3 baseline run folder (plus a dummy step-4 file that reuse must not copy)."""
    run_tables_pipeline.start(
        run_dir,
        repo,
        population_seed,
        run_number,
        sampling_fraction,
        "plain",
        prefecture=prefecture,
        overrides=overrides,
    )
    rows_no_home = {}
    anchors = {}
    beyond = {}
    act_counts = {}
    pop_groups = []
    for city in cities:
        pref = city[:2]
        pop_csv = run_dir / "population" / pref / f"population_{city}.csv"
        pop_csv.parent.mkdir(parents=True, exist_ok=True)
        pop_csv.write_text(
            "person_id,household_id,gcode,slot,role,age_class,age,gender,labor,family_type,home_lon,home_lat\n"
            f"{city}000000101,{city}_1,{city},1,head,35,35,1,21,16,139.7450000,35.6850000\n",
            encoding="utf-8",
        )
        hh_csv = run_dir / "tables" / "households" / pref / f"households_{city}.csv"
        hh_csv.parent.mkdir(parents=True, exist_ok=True)
        hh_csv.write_text(
            "household_id,gcode,home_lon,home_lat,family_type,members,car_members\n"
            f"{city}_1,{city},139.7450000,35.6850000,16,1,0\n",
            encoding="utf-8",
        )
        persons_csv = run_dir / "tables" / "persons" / pref / f"persons_{city}.csv"
        persons_csv.parent.mkdir(parents=True, exist_ok=True)
        persons_csv.write_text(
            "person_id,household_id,gcode,age,gender,age_class,role,labor,car_access,bicycle,"
            "anchor_type,anchor_lon,anchor_lat,anchor_gcode,weight\n"
            f"{city}000000101,{city}_1,{city},35,1,35,head,21,0,1,work,139.7752860,35.6874920,{city},2.000000\n",
            encoding="utf-8",
        )
        rows_no_home[city] = 0
        anchors[city] = {}
        beyond[city] = 0
        pop_groups.append(
            {"gcode": city, "kept": 1, "labor": 21, "population": 2, "simulated": True}
        )
        if prefecture is None or int(pref) == prefecture:
            act_dir = run_dir / "days" / str(run_number) / "activities" / pref
            act_dir.mkdir(parents=True, exist_ok=True)
            (act_dir / f"activities_{city}.csv").write_text(
                "person_id,seq,transition_s,purpose,lon,lat,place_kind,place_fallback\n"
                f"{city}000000101,1,0,1,139.7450000,35.6850000,home,0\n",
                encoding="utf-8",
            )
            (act_dir / f"daysin_{city}.csv").write_text(
                "person_id,labor_today,dropped_activities\n"
                f"{city}000000101,21,0\n",
                encoding="utf-8",
            )
            act_counts[city] = {"failures": {}, "failures_by_car_access": {}, "notes": {}}

    facts_dir = run_dir / "facts"
    facts_dir.mkdir(parents=True, exist_ok=True)
    (facts_dir / "population_facts.json").write_text(
        json.dumps({"population_seed": population_seed, "rows_without_home_point": rows_no_home}, indent=2)
        + "\n",
        encoding="utf-8",
    )
    (facts_dir / "person_facts.json").write_text(
        json.dumps(
            {
                "anchors": anchors,
                "bicycle_rate_missing": [],
                "population": pop_groups,
                "population_seed": population_seed,
                "rows_without_home_point": rows_no_home,
                "sampling_fraction": sampling_fraction,
                "schools_beyond_search_limit": beyond,
            },
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )
    day_dir = run_dir / "days" / str(run_number)
    day_dir.mkdir(parents=True, exist_ok=True)
    (day_dir / "activity_counts.json").write_text(
        json.dumps(act_counts, indent=2) + "\n", encoding="utf-8"
    )
    # The claim markers the engine's steps 1-3 write (RunFolder.claim) when they start.
    for marker_name in (".population.started", ".person_facts.started", f".activities_{run_number}.started"):
        (run_dir / marker_name).write_bytes(b"")
    # Step-4 output in baseline that must NOT be copied by --reuse-from:
    plain_dir = day_dir / "plain"
    plain_dir.mkdir(parents=True, exist_ok=True)
    (plain_dir / "trip_counts.json").write_text('{"cities": {}, "counts": {}}\n', encoding="utf-8")
    return run_dir


def test_reuse_refuses_another_seed(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_seed")
    src = _populate_step1to3_run_folder(tmp_path / "src_run", repo, population_seed=1)

    dst = tmp_path / "reused_bad_seed"
    with pytest.raises(ValueError, match="population_seed"):
        run_tables_pipeline.start(dst, repo, 2, 1, 0.5, "plain", reuse_from=src)
    assert not dst.exists()

    # Tampered population_seed inside facts/person_facts.json is also refused.
    src_tampered = _populate_step1to3_run_folder(tmp_path / "src_pf_seed", repo, population_seed=1)
    pf_path = src_tampered / "facts" / "person_facts.json"
    pf = json.loads(pf_path.read_text(encoding="utf-8"))
    pf["population_seed"] = 99
    pf_path.write_text(json.dumps(pf) + "\n", encoding="utf-8")
    dst2 = tmp_path / "reused_bad_pf_seed"
    with pytest.raises(ValueError, match="population_seed"):
        run_tables_pipeline.start(dst2, repo, 1, 1, 0.5, "plain", reuse_from=src_tampered)
    assert not dst2.exists()


def test_reuse_refuses_another_fraction(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_frac")
    src = _populate_step1to3_run_folder(tmp_path / "src_run", repo, sampling_fraction=0.5)

    dst = tmp_path / "reused_bad_frac"
    with pytest.raises(ValueError, match="sampling_fraction"):
        run_tables_pipeline.start(dst, repo, 1, 1, 0.25, "plain", reuse_from=src)
    assert not dst.exists()

    # Tampered sampling_fraction inside facts/person_facts.json is also refused.
    src_tampered = _populate_step1to3_run_folder(tmp_path / "src_pf_frac", repo, sampling_fraction=0.5)
    pf_path = src_tampered / "facts" / "person_facts.json"
    pf = json.loads(pf_path.read_text(encoding="utf-8"))
    pf["sampling_fraction"] = 0.1
    pf_path.write_text(json.dumps(pf) + "\n", encoding="utf-8")
    dst2 = tmp_path / "reused_bad_pf_frac"
    with pytest.raises(ValueError, match="sampling_fraction"):
        run_tables_pipeline.start(dst2, repo, 1, 1, 0.5, "plain", reuse_from=src_tampered)
    assert not dst2.exists()


def test_reuse_refuses_another_run_number(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_rn")
    src = _populate_step1to3_run_folder(tmp_path / "src_run", repo, run_number=1)

    dst = tmp_path / "reused_bad_rn"
    with pytest.raises(ValueError, match="run_number"):
        run_tables_pipeline.start(dst, repo, 1, 2, 0.5, "plain", reuse_from=src)
    assert not dst.exists()


def test_reuse_refuses_a_dirty_tree(tmp_path, monkeypatch, capsys):
    # 1) Source run folder is clean, but current git tree is dirty -> refused before any Java step.
    repo = _init_git_repo(tmp_path / "repo_dirty_cur")
    src = _populate_step1to3_run_folder(tmp_path / "src_clean", repo)
    (repo / "uncommitted.txt").write_text("dirty\n", encoding="utf-8")

    dst_cur = tmp_path / "reused_dirty_cur"
    with pytest.raises(ValueError, match="clean|dirty"):
        run_tables_pipeline.start(dst_cur, repo, 1, 1, 0.5, "plain", reuse_from=src)
    assert not dst_cur.exists()

    executed: list[str] = []
    monkeypatch.setattr(
        run_tables_pipeline,
        "_run_java_step",
        lambda cmd, cwd: (executed.append(cmd[4]), subprocess.CompletedProcess(cmd, 0))[1],
    )
    rc = run_tables_pipeline.main([
        "--run-dir", str(dst_cur),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", str(repo / "target" / "classes"),
        "--reuse-from", str(src),
        "--run",
    ])
    assert rc == 1
    assert executed == []
    assert not dst_cur.exists()
    capsys.readouterr()

    # 2) Source run folder was created from a dirty git tree, even though current git tree is now clean -> refused.
    repo2 = _init_git_repo(tmp_path / "repo_dirty_src")
    (repo2 / "uncommitted.txt").write_text("dirty at baseline\n", encoding="utf-8")
    src_dirty = _populate_step1to3_run_folder(tmp_path / "src_was_dirty", repo2)
    (repo2 / "uncommitted.txt").unlink()

    dst_src = tmp_path / "reused_from_dirty_src"
    with pytest.raises(ValueError, match="clean|dirty"):
        run_tables_pipeline.start(dst_src, repo2, 1, 1, 0.5, "plain", reuse_from=src_dirty)
    assert not dst_src.exists()


def test_reuse_refuses_mismatched_prefecture_municipalities_and_inputs(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_pref_inp")
    census_dir = tmp_path / "inputs" / "census"
    (census_dir / "kajiwara").mkdir(parents=True)
    labor_csv = census_dir / "pre_labor_rate.csv"
    labor_csv.write_text("c1,c2\n1,2\n", encoding="utf-8")
    kaj_csv = census_dir / "kajiwara" / "13101.csv"
    kaj_csv.write_text("h1,h2\n1,2\n", encoding="utf-8")
    proc_dir = tmp_path / "inputs" / "facilities"
    proc_dir.mkdir(parents=True)
    city_csv = proc_dir / "city_boundary.csv"
    city_csv.write_text("gcode,metro\n13101,t\n", encoding="utf-8")

    base_overrides = {
        "v33.census.root": census_dir.as_posix(),
        "inputDir": proc_dir.as_posix(),
    }
    src = _populate_step1to3_run_folder(
        tmp_path / "src_13", repo, prefecture=13, overrides=base_overrides
    )

    # 1) Prefecture mismatch (13 vs None and 13 vs 14).
    with pytest.raises(ValueError, match="prefecture"):
        run_tables_pipeline.start(
            tmp_path / "dst_nopref", repo, 1, 1, 0.5, "plain",
            prefecture=None, overrides=base_overrides, reuse_from=src,
        )
    with pytest.raises(ValueError, match="prefecture"):
        run_tables_pipeline.start(
            tmp_path / "dst_pref14", repo, 1, 1, 0.5, "plain",
            prefecture=14, overrides=base_overrides, reuse_from=src,
        )

    # 2) Changed census/facility input hash.
    city_csv.write_text("gcode,metro\n13101,f\n", encoding="utf-8")
    with pytest.raises(ValueError, match=r"input/city_boundary\.csv"):
        run_tables_pipeline.start(
            tmp_path / "dst_chg_inp", repo, 1, 1, 0.5, "plain",
            prefecture=13, overrides=base_overrides, reuse_from=src,
        )
    city_csv.write_text("gcode,metro\n13101,t\n", encoding="utf-8")

    # Added household CSV (different ward selection) is refused.
    extra_kaj = census_dir / "kajiwara" / "13102.csv"
    extra_kaj.write_text("h1,h2\n3,4\n", encoding="utf-8")
    with pytest.raises(ValueError, match=r"census/kajiwara/13102\.csv"):
        run_tables_pipeline.start(
            tmp_path / "dst_add_ward", repo, 1, 1, 0.5, "plain",
            prefecture=13, overrides=base_overrides, reuse_from=src,
        )
    extra_kaj.unlink()

    # 3) Tampered source pipeline.properties is refused.
    src_tampered_props = _populate_step1to3_run_folder(
        tmp_path / "src_bad_props", repo, prefecture=13, overrides=base_overrides
    )
    (src_tampered_props / run_tables_pipeline.PIPELINE_PROPS_FILE).write_text(
        "tampered=true\n", encoding="utf-8"
    )
    with pytest.raises(ValueError, match=r"pipeline\.properties"):
        run_tables_pipeline.start(
            tmp_path / "dst_bad_src_props", repo, 1, 1, 0.5, "plain",
            prefecture=13, overrides=base_overrides, reuse_from=src_tampered_props,
        )

    # 4) Missing municipality in activity_counts.json vs activities_*.csv is refused.
    src_bad_muni = _populate_step1to3_run_folder(
        tmp_path / "src_bad_muni", repo, prefecture=13, overrides=base_overrides
    )
    (src_bad_muni / "days" / "1" / "activity_counts.json").write_text("{}\n", encoding="utf-8")
    with pytest.raises(ValueError, match="13101"):
        run_tables_pipeline.start(
            tmp_path / "dst_bad_muni", repo, 1, 1, 0.5, "plain",
            prefecture=13, overrides=base_overrides, reuse_from=src_bad_muni,
        )


def test_reuse_refuses_symlinks_overlap_missing_outputs_and_protected_layers(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_sec")
    src = _populate_step1to3_run_folder(tmp_path / "src_ok", repo)

    # 1) Identical or overlapping run_dir and reuse_from.
    with pytest.raises((ValueError, FileExistsError)):
        run_tables_pipeline.start(src, repo, 1, 1, 0.5, "plain", reuse_from=src)
    with pytest.raises(ValueError, match="overlap|inside|equal"):
        run_tables_pipeline.start(src / "nested_run", repo, 1, 1, 0.5, "plain", reuse_from=src)
    parent_run = tmp_path / "parent_of_src"
    nested_src = _populate_step1to3_run_folder(parent_run / "child_src", repo)
    with pytest.raises(ValueError, match="overlap|inside|equal"):
        run_tables_pipeline.start(parent_run, repo, 1, 1, 0.5, "plain", reuse_from=nested_src)

    # 2) reuse_from inside a protected tree is refused.
    prot_src = tmp_path / "10_people" / "releases" / "fake_src"
    prot_src.mkdir(parents=True)
    with pytest.raises(ValueError, match=r"10_people/releases"):
        run_tables_pipeline.start(
            tmp_path / "dst_from_prot", repo, 1, 1, 0.5, "plain", reuse_from=prot_src
        )

    # 3) Config layer guard still blocks forbidden paths on --reuse-from runs.
    bad_out = tmp_path / "data" / "census" / "person" / "out"
    with pytest.raises(ValueError, match=r"outputDir in --set.*data/census/person"):
        run_tables_pipeline.start(
            tmp_path / "dst_bad_layer",
            repo,
            1,
            1,
            0.5,
            "plain",
            overrides={"outputDir": bad_out.as_posix()},
            reuse_from=src,
        )
    assert not (tmp_path / "dst_bad_layer").exists()

    # 4) Symlinked reuse_from root and symlinked file inside reuse_from are refused.
    src_link = tmp_path / "src_symlink"
    src_link.symlink_to(src, target_is_directory=True)
    with pytest.raises(ValueError, match="symlink"):
        run_tables_pipeline.start(
            tmp_path / "dst_sym_root", repo, 1, 1, 0.5, "plain", reuse_from=src_link
        )

    src_with_sym = _populate_step1to3_run_folder(tmp_path / "src_file_sym", repo)
    outside = tmp_path / "outside.csv"
    persons_file = src_with_sym / "tables" / "persons" / "13" / "persons_13101.csv"
    outside.write_bytes(persons_file.read_bytes())
    persons_file.unlink()
    persons_file.symlink_to(outside)
    dst_sym_file = tmp_path / "dst_sym_file"
    with pytest.raises(ValueError, match="symlink"):
        run_tables_pipeline.start(dst_sym_file, repo, 1, 1, 0.5, "plain", reuse_from=src_with_sym)
    assert not dst_sym_file.exists()

    # 5) Missing any expected step 1-3 output is refused.
    for idx, rel_missing in enumerate((
        "population/13/population_13101.csv",
        "facts/population_facts.json",
        "facts/person_facts.json",
        "tables/households/13/households_13101.csv",
        "tables/persons/13/persons_13101.csv",
        "days/1/activities/13/activities_13101.csv",
        "days/1/activities/13/daysin_13101.csv",
        "days/1/activity_counts.json",
    )):
        src_miss = _populate_step1to3_run_folder(tmp_path / f"src_miss_{idx}", repo)
        (src_miss / rel_missing).unlink()
        dst_miss = tmp_path / f"dst_miss_{idx}"
        with pytest.raises((FileNotFoundError, ValueError)):
            run_tables_pipeline.start(dst_miss, repo, 1, 1, 0.5, "plain", reuse_from=src_miss)
        assert not dst_miss.exists()


def test_reuse_records_hashes_of_what_it_copied(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_reuse_hashes")
    subprocess.run(
        ["git", "remote", "add", "origin", "https://bob:secret@github.com/example/Pseudo-PFLOW.git"],
        cwd=repo,
        check=True,
    )
    commit1 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()
    src = _populate_step1to3_run_folder(tmp_path / "src_baseline", repo)

    # Advance repo to a second clean commit representing a new S3 trip-step rule.
    (repo / "README.md").write_text("s3 task change\n", encoding="utf-8")
    subprocess.run(["git", "add", "README.md"], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "s3 rule"], cwd=repo, check=True, capture_output=True)
    commit2 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()
    assert commit1 != commit2

    dst = tmp_path / "reused_run"
    facts = run_tables_pipeline.start(
        dst, repo, 1, 1, 0.5, "plain", overrides={"speed.bus": "10.7"}, reuse_from=src,
        allow_code_change=True,
    )

    assert facts["generating_code"]["commit"] == commit2
    assert facts["generating_code"]["clean"] is True
    assert "reused" in facts
    reused = facts["reused"]
    assert reused["generating_code"]["commit"] == commit1
    assert reused["generating_code"]["clean"] is True
    assert reused["generating_code"]["repository"] == "https://github.com/example/Pseudo-PFLOW.git"
    assert "secret" not in (dst / run_tables_pipeline.START_FILE).read_text(encoding="utf-8")

    expected_rels = [
        "days/1/activities/13/activities_13101.csv",
        "days/1/activities/13/daysin_13101.csv",
        "days/1/activity_counts.json",
        "facts/person_facts.json",
        "facts/population_facts.json",
        "population/13/population_13101.csv",
        "tables/households/13/households_13101.csv",
        "tables/persons/13/persons_13101.csv",
    ]
    assert list(reused["files"].keys()) == expected_rels
    for rel in expected_rels:
        copied = dst / rel
        orig = src / rel
        assert copied.is_file()
        assert copied.read_bytes() == orig.read_bytes()
        assert reused["files"][rel] == hashlib.sha256(orig.read_bytes()).hexdigest()

    # Step 4 output from baseline must NOT have been copied, and steps 1-3 claim markers exist.
    assert not (dst / "days" / "1" / "plain").exists()
    assert (dst / ".population.started").is_file()
    assert (dst / ".person_facts.started").is_file()
    assert (dst / ".activities_1.started").is_file()


def test_reuse_cli_runs_only_trip_step_refuses_early_steps_and_rechecks_reused_hashes(
    tmp_path, monkeypatch, capsys
):
    repo = _init_git_repo(tmp_path / "repo_reuse_cli")
    src = _populate_step1to3_run_folder(tmp_path / "src_cli", repo)
    cp = str(repo / "target" / "classes")

    # 1) CLI dry-run with --reuse-from prints ONLY the trip step command.
    dst_dry = tmp_path / "dst_dry"
    rc_dry = run_tables_pipeline.main([
        "--run-dir", str(dst_dry),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", cp,
        "--reuse-from", str(src),
    ])
    assert rc_dry == 0
    lines = [ln.strip() for ln in capsys.readouterr().out.splitlines() if ln.strip()]
    assert len(lines) == 1
    assert "pseudo.gen.TripGenerator" in lines[0]

    # 2) Asking --steps to run population/person_facts/activities with --reuse-from is refused.
    for forbidden_step in ("population", "person_facts", "activities", "population,plain"):
        dst_bad_step = tmp_path / f"dst_step_{forbidden_step.replace(',', '_')}"
        rc_step = run_tables_pipeline.main([
            "--run-dir", str(dst_bad_step),
            "--repo", str(repo),
            "--population-seed", "1",
            "--run-number", "1",
            "--sampling-fraction", "0.5",
            "--trip-step", "plain",
            "--classpath", cp,
            "--reuse-from", str(src),
            "--steps", forbidden_step,
        ])
        assert rc_step == 1
        assert not dst_bad_step.exists()
        capsys.readouterr()

    # 3) CLI --run with --reuse-from executes ONLY pseudo.gen.TripGenerator.
    executed: list[str] = []

    def fake_run_step(cmd: list[str], cwd: Path) -> subprocess.CompletedProcess:
        executed.append(cmd[4])
        return subprocess.CompletedProcess(cmd, 0)

    monkeypatch.setattr(run_tables_pipeline, "_run_java_step", fake_run_step)
    dst_run = tmp_path / "dst_run_ok"
    rc_run = run_tables_pipeline.main([
        "--run-dir", str(dst_run),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", cp,
        "--reuse-from", str(src),
        "--run",
    ])
    assert rc_run == 0
    assert executed == ["pseudo.gen.TripGenerator"]
    capsys.readouterr()

    # 4) Tampering with a copied reused file after start is refused before plain executes!
    dst_tamper = tmp_path / "dst_tamper"
    facts_tamper = run_tables_pipeline.start(
        dst_tamper, repo, 1, 1, 0.5, "plain", reuse_from=src
    )
    (dst_tamper / "tables" / "persons" / "13" / "persons_13101.csv").write_text(
        "corrupted\n", encoding="utf-8"
    )
    cmds_tamper = run_tables_pipeline.build_commands(
        "java", cp, dst_tamper / run_tables_pipeline.PIPELINE_PROPS_FILE, "plain", reuse=True
    )
    executed.clear()
    with pytest.raises(ValueError, match=r"persons_13101\.csv"):
        run_tables_pipeline.run_steps(
            dst_tamper, repo, cmds_tamper, classpath=cp, start_facts=facts_tamper
        )
    assert executed == []

    # Programmatic attempt to run PopulationGenerator over a reused run folder is also refused.
    dst_early = tmp_path / "dst_early"
    facts_early = run_tables_pipeline.start(
        dst_early, repo, 1, 1, 0.5, "plain", reuse_from=src
    )
    all_cmds = run_tables_pipeline.build_commands(
        "java", cp, dst_early / run_tables_pipeline.PIPELINE_PROPS_FILE, "plain", reuse=False
    )
    with pytest.raises(ValueError, match="reused|PopulationGenerator"):
        run_tables_pipeline.run_steps(
            dst_early, repo, all_cmds, classpath=cp, start_facts=facts_early
        )
    assert executed == []

    # Unrecorded extra file slipped into reused days/1/activities/13/ after start is also refused.
    dst_extra = tmp_path / "dst_extra"
    facts_extra = run_tables_pipeline.start(
        dst_extra, repo, 1, 1, 0.5, "plain", reuse_from=src
    )
    (dst_extra / "days" / "1" / "activities" / "13" / "activities_13102.csv").write_text(
        "person_id,seq,transition_s,purpose,lon,lat,place_kind,place_fallback\n",
        encoding="utf-8",
    )
    cmds_extra = run_tables_pipeline.build_commands(
        "java", cp, dst_extra / run_tables_pipeline.PIPELINE_PROPS_FILE, "plain", reuse=True
    )
    with pytest.raises(ValueError, match=r"activities_13102\.csv"):
        run_tables_pipeline.run_steps(
            dst_extra, repo, cmds_extra, classpath=cp, start_facts=facts_extra
        )
    assert executed == []


def test_start_records_classpath_jars_and_run_steps_enforces_jars_and_jvm_flag_shift(
    tmp_path, monkeypatch
):
    repo = _init_git_repo(tmp_path / "repo_f1")
    jar_file = tmp_path / "dep-f1.jar"
    jar_bytes = b"jar-f1-v1"
    jar_file.write_bytes(jar_bytes)
    (repo / "target" / "deps-classpath.txt").write_text(f"{jar_file}\n", encoding="utf-8")

    src = _populate_step1to3_run_folder(tmp_path / "src_f1", repo)
    dst = tmp_path / "dst_f1"
    facts = run_tables_pipeline.start(dst, repo, 1, 1, 0.5, "plain", reuse_from=src)

    expected_jar_entry = {
        "name": "dep-f1.jar",
        "sha256": hashlib.sha256(jar_bytes).hexdigest(),
    }
    assert facts["classpath_jars"] == [expected_jar_entry]
    saved = json.loads((dst / run_tables_pipeline.START_FILE).read_text(encoding="utf-8"))
    assert saved["classpath_jars"] == [expected_jar_entry]

    cp = run_tables_pipeline.resolve_classpath(repo)
    cmds = run_tables_pipeline.build_commands(
        "java", cp, dst / run_tables_pipeline.PIPELINE_PROPS_FILE, "plain", reuse=True
    )
    executed: list[list[str]] = []
    monkeypatch.setattr(
        run_tables_pipeline,
        "_run_java_step",
        lambda cmd, cwd: (executed.append(cmd), subprocess.CompletedProcess(cmd, 0))[1],
    )

    # 1) Missing/stripped classpath_jars in start_facts fails closed before plain runs.
    stripped_facts = dict(facts)
    stripped_facts.pop("classpath_jars", None)
    with pytest.raises(ValueError, match="classpath_jars"):
        run_tables_pipeline.run_steps(
            dst, repo, cmds, classpath=cp, start_facts=stripped_facts
        )
    assert executed == []

    # 2) Mutating the jar after start() is caught and refused by run_steps() before plain runs.
    jar_file.write_bytes(b"jar-f1-tampered")
    with pytest.raises(ValueError, match=r"classpath jars changed.*dep-f1\.jar"):
        run_tables_pipeline.run_steps(dst, repo, cmds, classpath=cp, start_facts=facts)
    assert executed == []
    jar_file.write_bytes(jar_bytes)

    # 3) Prepended JVM flags (e.g. -Xmx1G shifting main class past index 4) cannot bypass EARLY_STEP_CLASSES guard.
    shifted_early_cmd = [
        "java",
        "-Xmx1G",
        f"-Dconfig.file={(dst / run_tables_pipeline.PIPELINE_PROPS_FILE).resolve().as_posix()}",
        "-cp",
        cp,
        "pseudo.pre.PopulationGenerator",
    ]
    with pytest.raises(ValueError, match="PopulationGenerator"):
        run_tables_pipeline.run_steps(
            dst, repo, [shifted_early_cmd], classpath=cp, start_facts=facts
        )
    assert executed == []


def test_reuse_refuses_step1to3_settings_drift_supports_chained_reuse_and_checks_muni_equality(
    tmp_path,
):
    repo = _init_git_repo(tmp_path / "repo_f2")
    res_dir = repo / "src" / "main" / "resources"
    (res_dir / "config.properties").write_text(
        "car.13=0.220\nbike.13=0.194\npref.13=markov/tokyo2018\nschool.max.distance=5000\ndestination.min.distance=250.0\nmax.destination.search.distance=20000\nsenior.age.threshold=65\nactivity.time.interval=900\nmax.walk.distance=3000.0"
        + "\n",
        encoding="utf-8",
    )
    subprocess.run(["git", "add", "."], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "step1to3 settings"], cwd=repo, check=True, capture_output=True)
    commit1 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()

    run1 = _populate_step1to3_run_folder(tmp_path / "run1", repo)

    # (a) Step 1-3 behavioural settings drift is refused, while trip-step settings are allowed.
    for key, bad_val in (
        ("bike.13", "0.394"),
        ("car.13", "0.300"),
        ("pref.13", "markov/other"),
        ("school.max.distance", "3000"),
        ("destination.min.distance", "500.0"),
        ("max.destination.search.distance", "10000"),
        ("senior.age.threshold", "70"),
        ("activity.time.interval", "600"),
    ):
        dst_drift = tmp_path / f"dst_drift_{key.replace('.', '_')}"
        with pytest.raises(ValueError, match=re.escape(key)):
            run_tables_pipeline.start(
                dst_drift,
                repo,
                1,
                1,
                0.5,
                "plain",
                overrides={key: bad_val},
                reuse_from=run1,
            )
        assert not dst_drift.exists()

    # Settings only the trip step reads (e.g. speed.bus, driving.age, max.walk.distance) are allowed;
    # numThreads is not (step 3 reads it too): see test_reuse_compares_every_setting_except_those_only_the_trip_step_reads.
    (repo / "README.md").write_text("commit 2\n", encoding="utf-8")
    subprocess.run(["git", "add", "README.md"], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "c2"], cwd=repo, check=True, capture_output=True)
    commit2 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()

    run2 = tmp_path / "run2"
    facts2 = run_tables_pipeline.start(
        run2,
        repo,
        1,
        1,
        0.5,
        "plain",
        overrides={"speed.bus": "10.7", "max.walk.distance": "2500.0"},
        reuse_from=run1,
        allow_code_change=True,
    )
    assert facts2["generating_code"]["commit"] == commit2
    assert facts2["reused"]["generating_code"]["commit"] == commit1

    # (b) Chained --reuse-from (run1 -> run2 -> run3) preserves run1's generating_code.commit
    # and refuses tampered copied files in run2.
    (repo / "README.md").write_text("commit 3\n", encoding="utf-8")
    subprocess.run(["git", "add", "README.md"], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", "c3"], cwd=repo, check=True, capture_output=True)
    commit3 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()

    run3 = tmp_path / "run3"
    facts3 = run_tables_pipeline.start(
        run3,
        repo,
        1,
        1,
        0.5,
        "plain",
        overrides={"speed.bus": "10.7", "driving.age": "18"},
        reuse_from=run2,
        allow_code_change=True,
    )
    assert facts3["generating_code"]["commit"] == commit3
    assert facts3["reused"]["generating_code"]["commit"] == commit1
    assert facts3["reused"]["files"] == facts2["reused"]["files"]

    # Tamper a copied file in run2 -> run1 -> run2 -> run3_bad refuses!
    (run2 / "tables" / "persons" / "13" / "persons_13101.csv").write_text(
        "tampered-in-run2\n", encoding="utf-8"
    )
    run3_bad = tmp_path / "run3_bad"
    with pytest.raises(ValueError, match=r"persons_13101\.csv"):
        run_tables_pipeline.start(
            run3_bad, repo, 1, 1, 0.5, "plain", reuse_from=run2, allow_code_change=True
        )
    assert not run3_bad.exists()

    # (c) Extra municipality in population/ (or person_facts.json) missing from tables/persons/ is refused.
    src_trunc = _populate_step1to3_run_folder(
        tmp_path / "src_two_cities", repo, cities=("13101", "13102")
    )
    (src_trunc / "tables" / "persons" / "13" / "persons_13102.csv").unlink()
    (src_trunc / "tables" / "households" / "13" / "households_13102.csv").unlink()
    (src_trunc / "days" / "1" / "activities" / "13" / "activities_13102.csv").unlink()
    (src_trunc / "days" / "1" / "activities" / "13" / "daysin_13102.csv").unlink()
    dst_trunc = tmp_path / "dst_trunc"
    with pytest.raises(ValueError, match="13102"):
        run_tables_pipeline.start(dst_trunc, repo, 1, 1, 0.5, "plain", reuse_from=src_trunc)
    assert not dst_trunc.exists()

    # Extra municipality in person_facts.json['population'] missing from tables/persons/ is also refused.
    src_pf_extra = _populate_step1to3_run_folder(tmp_path / "src_pf_extra", repo, cities=("13101",))
    pf_path = src_pf_extra / "facts" / "person_facts.json"
    pf_data = json.loads(pf_path.read_text(encoding="utf-8"))
    pf_data["population"].append(
        {"gcode": "13199", "kept": 1, "labor": 21, "population": 2, "simulated": True}
    )
    pf_path.write_text(json.dumps(pf_data) + "\n", encoding="utf-8")
    dst_pf_extra = tmp_path / "dst_pf_extra"
    with pytest.raises(ValueError, match="13199"):
        run_tables_pipeline.start(dst_pf_extra, repo, 1, 1, 0.5, "plain", reuse_from=src_pf_extra)
    assert not dst_pf_extra.exists()



def test_guard_refuses_bus_stop_and_network_dirs_inside_protected_trees(tmp_path, capsys):
    """busStopDir and networkDir are read-path settings (TripGenerator.resolveBusStopDir/resolveNetworkDir)."""
    repo = _init_git_repo(tmp_path / "repo_trip_read_keys")
    person_x = tmp_path / "pf" / "data" / "census" / "person" / "x"
    releases_r = tmp_path / "10_people" / "releases" / "r"
    for key in ("busStopDir", "networkDir"):
        for protected, tree in ((person_x, "data/census/person"), (releases_r, "10_people/releases")):
            run_dir = tmp_path / f"run_{key}_{tree.split('/')[0]}"
            rc = run_tables_pipeline.main([
                "--run-dir", str(run_dir),
                "--repo", str(repo),
                "--population-seed", "1",
                "--run-number", "1",
                "--sampling-fraction", "0.5",
                "--trip-step", "plain",
                "--set", f"{key}={protected.as_posix()}",
            ])
            assert rc == 1, (key, tree)
            err = capsys.readouterr().err
            assert f"{key} in --set" in err
            assert tree in err
            assert not (run_dir / run_tables_pipeline.START_FILE).exists()
            assert not (run_dir / run_tables_pipeline.PIPELINE_PROPS_FILE).exists()

    # A read key may contain a protected tree (only at or inside is refused), like inputDir.
    run_ok = tmp_path / "run_bus_stop_ok"
    rc_ok = run_tables_pipeline.main([
        "--run-dir", str(run_ok),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", f"busStopDir={(tmp_path / 'pf').as_posix()}",
        "--set", f"networkDir={(tmp_path / 'net').as_posix()}",
    ])
    assert rc_ok == 0
    capsys.readouterr()


def _commit_files(repo: Path, files: dict[str, str], message: str) -> str:
    for rel, text in files.items():
        path = repo / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
    subprocess.run(["git", "add", "."], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-m", message], cwd=repo, check=True, capture_output=True)
    return subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()


def test_reuse_across_commits_needs_allow_code_change_and_records_changed_src_files(tmp_path, capsys):
    repo = _init_git_repo(tmp_path / "repo_code_change")
    commit1 = _commit_files(
        repo,
        {"src/pseudo/pre/Step2.java": "class Step2 {}\n", "src/pseudo/gen/Trip.java": "class Trip {}\n"},
        "step code",
    )
    src = _populate_step1to3_run_folder(tmp_path / "src_c1", repo)

    # 1) Same commit: no flag needed; the (empty) list of changed files is recorded.
    same = run_tables_pipeline.start(tmp_path / "dst_same", repo, 1, 1, 0.5, "plain", reuse_from=src)
    assert same["reused"]["generating_code"]["commit"] == commit1
    assert same["reused"]["changed_src_files"] == []

    commit2 = _commit_files(
        repo,
        {
            "src/pseudo/pre/Step2.java": "class Step2 { int changed; }\n",
            "src/pseudo/gen/Trip.java": "class Trip { int changed; }\n",
            "src/test/java/StepTest.java": "class StepTest {}\n",
            "src/scripts/helper.py": "x = 1\n",
            "README.md": "changed outside src\n",
        },
        "change step code",
    )

    # 2) Different commit without the flag: refused, naming both commits; nothing is written.
    dst_no_flag = tmp_path / "dst_no_flag"
    with pytest.raises(ValueError, match=rf"(?=.*{commit1})(?=.*{commit2})(?=.*--allow-code-change)"):
        run_tables_pipeline.start(dst_no_flag, repo, 1, 1, 0.5, "plain", reuse_from=src)
    assert not dst_no_flag.exists()

    # 3) With the flag: the files under src/ (not src/test/ or src/scripts/) that differ are recorded.
    facts = run_tables_pipeline.start(
        tmp_path / "dst_flag", repo, 1, 1, 0.5, "plain", reuse_from=src, allow_code_change=True
    )
    assert facts["generating_code"]["commit"] == commit2
    assert facts["reused"]["generating_code"]["commit"] == commit1
    assert facts["reused"]["changed_src_files"] == [
        "src/pseudo/gen/Trip.java",
        "src/pseudo/pre/Step2.java",
    ]
    saved = json.loads((tmp_path / "dst_flag" / run_tables_pipeline.START_FILE).read_text(encoding="utf-8"))
    assert saved["reused"]["changed_src_files"] == facts["reused"]["changed_src_files"]

    # The CLI takes --allow-code-change and prints the list on stderr (stdout holds only the commands).
    capsys.readouterr()
    rc = run_tables_pipeline.main([
        "--run-dir", str(tmp_path / "dst_cli"),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--classpath", str(repo / "target" / "classes"),
        "--reuse-from", str(src),
        "--allow-code-change",
    ])
    assert rc == 0
    out, err = capsys.readouterr()
    assert len([ln for ln in out.splitlines() if ln.strip()]) == 1
    assert commit1 in err and commit2 in err
    assert "src/pseudo/gen/Trip.java" in err and "src/pseudo/pre/Step2.java" in err
    assert "src/test/java/StepTest.java" not in err and "README.md" not in err

    # 4) A source commit this repository cannot resolve is refused, with or without the flag.
    for idx, bad_commit in enumerate(("0" * 40, "--output=/tmp/x", "HEAD")):
        src_bad = _populate_step1to3_run_folder(tmp_path / f"src_bad_commit_{idx}", repo)
        start_path = src_bad / run_tables_pipeline.START_FILE
        data = json.loads(start_path.read_text(encoding="utf-8"))
        data["generating_code"]["commit"] = bad_commit
        start_path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
        for allow in (False, True):
            dst_bad = tmp_path / f"dst_bad_commit_{idx}_{allow}"
            with pytest.raises(ValueError, match="cannot be resolved"):
                run_tables_pipeline.start(
                    dst_bad, repo, 1, 1, 0.5, "plain", reuse_from=src_bad, allow_code_change=allow
                )
            assert not dst_bad.exists()


def test_reuse_compares_every_setting_except_those_only_the_trip_step_reads(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_settings_rule")
    src = _populate_step1to3_run_folder(tmp_path / "src_settings", repo)

    # 1) Settings outside the trip-step-only and release-only lists that differ are refused, whatever they
    # are: an unlisted key, a key step 3 also reads (numThreads, AbstractActivityGenerator), and keys that
    # only look like limit.<reason> (limit.* itself may differ: see
    # test_reuse_accepts_a_source_whose_limits_differ_because_only_the_release_reads_them).
    for idx, (key, val) in enumerate((
        ("some.unlisted.setting", "1"),
        ("numThreads", "4"),
        ("limit.", "5"),
        ("limits.no_destination", "5"),
        ("max.walk.distance.typo", "1"),
    )):
        dst = tmp_path / f"dst_unlisted_{idx}"
        with pytest.raises(ValueError, match=rf"setting {re.escape(key)} differs"):
            run_tables_pipeline.start(
                dst, repo, 1, 1, 0.5, "plain", overrides={key: val}, reuse_from=src
            )
        assert not dst.exists()

    # A credential-like setting that differs is refused without printing its value.
    with pytest.raises(ValueError, match=r"api\.password") as exc_info:
        run_tables_pipeline.start(
            tmp_path / "dst_cred", repo, 1, 1, 0.5, "plain",
            overrides={"api.password": "topsecret123"}, reuse_from=src,
        )
    assert "topsecret123" not in str(exc_info.value)

    # 2) Settings only the trip step reads may differ; their names are recorded under reused.
    trip_overrides = {
        "speed.bus": "10.7",
        "max.walk.distance": "2500.0",
        "max.bicycle.distance": "12000",
        "max.motorbike.distance": "25000",
        "driving.age": "18",
        "min.stay": "240",
        "road.prefs.13": "11,12,13,14",
        "road.time": "true",
        "busStopDir": (tmp_path / "bus_stop").as_posix(),
    }
    facts = run_tables_pipeline.start(
        tmp_path / "dst_trip_keys", repo, 1, 1, 0.5, "plain", overrides=trip_overrides, reuse_from=src
    )
    assert facts["reused"]["trip_settings_changed"] == sorted(trip_overrides)
    same = run_tables_pipeline.start(tmp_path / "dst_same_keys", repo, 1, 1, 0.5, "plain", reuse_from=src)
    assert same["reused"]["trip_settings_changed"] == []


def test_reuse_accepts_a_source_whose_limits_differ_because_only_the_release_reads_them(tmp_path):
    """limit.<reason> is read only by make_tables_release (run_facts.limits) and check 6 of
    check_tables_release; no engine step reads it. A source whose limits differ is accepted, so a release
    refused by check 6 needs a reuse start and a trip-step run, not steps 1-3 again (gate 14f9aac, finding 1).
    The new run's own limits are what its pipeline.properties holds; they are not listed under reused."""
    repo = _init_git_repo(tmp_path / "repo_limits")
    src_limits = {"limit.no_destination": "25", "limit.no_route": "25"}
    src = _populate_step1to3_run_folder(tmp_path / "src_limits", repo, overrides=src_limits)

    for name, new_limits in (
        ("value_differs", {"limit.no_destination": "50", "limit.no_route": "25"}),
        ("key_only_in_new_run", {**src_limits, "limit.no_usable_mode": "1000", "limit.not_in_time": "25"}),
        ("key_only_in_source", {"limit.no_destination": "25"}),
        ("no_limits_in_new_run", {}),
    ):
        dst = tmp_path / f"dst_{name}"
        facts = run_tables_pipeline.start(
            dst, repo, 1, 1, 0.5, "plain", overrides=new_limits, reuse_from=src
        )
        assert facts["reused"]["trip_settings_changed"] == []
        dst_props = run_tables_pipeline.parse_properties_file(dst / run_tables_pipeline.PIPELINE_PROPS_FILE)
        assert {k: v for k, v in dst_props.items() if k.startswith("limit.")} == new_limits

    # Trip-step settings that differ beside a limit are still listed, and only they are.
    facts = run_tables_pipeline.start(
        tmp_path / "dst_limit_and_trip", repo, 1, 1, 0.5, "plain",
        overrides={"limit.no_destination": "50", "speed.bus": "10.7"}, reuse_from=src,
    )
    assert facts["reused"]["trip_settings_changed"] == ["speed.bus"]


def test_reuse_from_accepts_a_changed_zero_transit_reason(tmp_path):
    """zero.transit.reason.<city> is read only by make_tables_release (run_facts.zero_transit_reasons) and
    check 6 of check_tables_release; no engine step reads it, so a source whose reason differs is accepted."""
    repo = _init_git_repo(tmp_path / "repo_reasons")
    src = _populate_step1to3_run_folder(
        tmp_path / "src_reasons", repo, overrides={"zero.transit.reason.13121": "no station in the ward"}
    )
    new_reason = {"zero.transit.reason.13121": "the ward has no rail or bus service"}
    for name, overrides in (("value_differs", new_reason), ("no_reason_in_new_run", {})):
        dst = tmp_path / f"dst_reason_{name}"
        facts = run_tables_pipeline.start(dst, repo, 1, 1, 0.5, "plain", overrides=overrides, reuse_from=src)
        assert facts["reused"]["trip_settings_changed"] == []
        dst_props = run_tables_pipeline.parse_properties_file(dst / run_tables_pipeline.PIPELINE_PROPS_FILE)
        assert {k: v for k, v in dst_props.items() if k.startswith("zero.transit.reason.")} == overrides


def test_reuse_from_accepts_a_changed_bound(tmp_path):
    """bound.* is read only by make_tables_release (run_facts.settings.max_age and max_speed_mps) and the checker;
    no engine step reads it, so a source whose bound differs, or that has none, is accepted."""
    repo = _init_git_repo(tmp_path / "repo_bounds")
    src = _populate_step1to3_run_folder(
        tmp_path / "src_bounds", repo,
        overrides={"bound.max_age": "105", "bound.max_speed_mps.1": "1.36"},
    )
    for name, overrides in (
        ("value_differs", {"bound.max_age": "110", "bound.max_speed_mps.1": "1.5"}),
        ("key_only_in_new_run", {"bound.max_age": "105", "bound.max_speed_mps.1": "1.36", "bound.max_speed_mps.2": "4.25"}),
        ("no_bounds_in_new_run", {}),
    ):
        dst = tmp_path / f"dst_bound_{name}"
        facts = run_tables_pipeline.start(dst, repo, 1, 1, 0.5, "plain", overrides=overrides, reuse_from=src)
        assert facts["reused"]["trip_settings_changed"] == []
        dst_props = run_tables_pipeline.parse_properties_file(dst / run_tables_pipeline.PIPELINE_PROPS_FILE)
        assert {k: v for k, v in dst_props.items() if k.startswith("bound.")} == overrides


def test_reuse_still_refuses_a_step_1_to_3_setting_that_differs_beside_a_limit(tmp_path):
    """A differing limit does not open the door to the settings steps 1-3 read, whichever side of
    limit.* they sort on (bike.13 before it, numThreads and school.max.distance after it)."""
    repo = _init_git_repo(tmp_path / "repo_limit_drift")
    src = _populate_step1to3_run_folder(
        tmp_path / "src_limit_drift", repo, overrides={"limit.no_destination": "25"}
    )
    for idx, (key, val) in enumerate((
        ("bike.13", "0.394"),
        ("numThreads", "4"),
        ("school.max.distance", "3000"),
    )):
        dst = tmp_path / f"dst_limit_drift_{idx}"
        with pytest.raises(ValueError, match=rf"setting {re.escape(key)} differs"):
            run_tables_pipeline.start(
                dst, repo, 1, 1, 0.5, "plain",
                overrides={"limit.no_destination": "50", key: val}, reuse_from=src,
            )
        assert not dst.exists()


def test_a_setting_key_that_would_not_read_back_as_itself_is_refused_before_any_folder_is_made(tmp_path):
    """pipeline.properties holds each key as it is. A key that decodes to a line break (or any other character
    Java's Properties.load or parse_properties_file treat specially) would be written as other settings than the
    ones a --reuse-from start compared: limit.no_destination\\=5\\nschool.max.distance=3000 is one exempt
    limit.* key when compared, and two lines, school.max.distance=3000 among them, when Java and the release read
    the file (Codex review of PR #46, HIGH). Every key must be letters, digits, '.', '_' or '-', as every key in
    config.properties is, and a run with any other key stops before its folder is made."""
    repo = _init_git_repo(tmp_path / "repo_key_rule")
    src = _populate_step1to3_run_folder(
        tmp_path / "src_key_rule", repo,
        overrides={"school.max.distance": "5000", "limit.no_destination": "25"},
    )

    # 1) Codex's payload through --config, after school.max.distance so that its second line would win; and the
    # same payload under the road.prefs. prefix, which the trip-step rule exempts in the same way.
    for idx, payload in enumerate((
        "limit.no_destination\\=5\\nschool.max.distance=3000",
        "road.prefs.13\\=11\\nschool.max.distance=3000",
    )):
        cfg = tmp_path / f"injected_{idx}.properties"
        cfg.write_text(f"school.max.distance=5000\n{payload}\n", encoding="utf-8")
        dst = tmp_path / f"dst_injected_cfg_{idx}"
        with pytest.raises(ValueError, match=r"Refusing setting key .*school\.max\.distance.* from --config"):
            run_tables_pipeline.start(dst, repo, 1, 1, 0.5, "plain", base_config=cfg, reuse_from=src)
        assert not dst.exists()

        # A start without --reuse-from is refused too: its pipeline.properties would not hold what it records.
        plain_dst = tmp_path / f"dst_injected_plain_{idx}"
        with pytest.raises(ValueError, match=r"Refusing setting key"):
            run_tables_pipeline.start(plain_dst, repo, 1, 1, 0.5, "plain", base_config=cfg)
        assert not plain_dst.exists()

    # 2) The same key through --set, and other keys that would not read back as themselves.
    for idx, key in enumerate((
        "limit.no_destination=5\nschool.max.distance",
        "limit.no_destination\n",
        "limit.no_destination\r",
        "limit.no_destination\u2028",
        "limit.no destination",
        "limit.no_destination:5",
        "limit.no\tdestination",
        "limit.#no_destination",
        "limit.no\\destination",
        "limit.n\u00f6_destination",
        "",
    )):
        dst = tmp_path / f"dst_bad_key_{idx}"
        with pytest.raises(ValueError, match=r"Refusing setting key .* from --set"):
            run_tables_pipeline.start(
                dst, repo, 1, 1, 0.5, "plain",
                overrides={"school.max.distance": "5000", key: "3000"}, reuse_from=src,
            )
        assert not dst.exists()

    # 3) The CLI stops on it before writing anything.
    cli_dst = tmp_path / "dst_bad_key_cli"
    rc = run_tables_pipeline.main([
        "--run-dir", str(cli_dst),
        "--repo", str(repo),
        "--population-seed", "1",
        "--run-number", "1",
        "--sampling-fraction", "0.5",
        "--trip-step", "plain",
        "--set", "limit.no_destination\nschool.max.distance=3000",
    ])
    assert rc == 1
    assert not cli_dst.exists()

    # 4) A repository layer is held to the same rule, and the message names it.
    local_cfg = repo / "src" / "main" / "resources" / "config.local.properties"
    local_cfg.write_text("limit.no\\ destination=5\n", encoding="utf-8")
    try:
        dst = tmp_path / "dst_bad_key_local"
        with pytest.raises(ValueError, match=r"Refusing setting key .* from config\.local\.properties"):
            run_tables_pipeline.start(dst, repo, 1, 1, 0.5, "plain")
        assert not dst.exists()
    finally:
        local_cfg.unlink()

    # 5) So is the layered_props path into write_pipeline_properties.
    layered_dst = tmp_path / "dst_bad_key_layered"
    with pytest.raises(ValueError, match=r"Refusing setting key 'limit\.no destination' from layered properties"):
        run_tables_pipeline.write_pipeline_properties(layered_dst, 1, 1, 0.5, layered_props={"limit.no destination": "5"})
    assert not layered_dst.exists()

    # Ordinary keys are unchanged: a plain limit and a road.prefs.<N> still start from the same source.
    facts = run_tables_pipeline.start(
        tmp_path / "dst_plain_keys", repo, 1, 1, 0.5, "plain",
        overrides={"school.max.distance": "5000", "limit.no_destination": "50", "road.prefs.13": "11,12,13,14"},
        reuse_from=src,
    )
    assert facts["reused"]["trip_settings_changed"] == ["road.prefs.13"]


# Every character str.splitlines() ends a line at (parse_properties_file splits the file with it), computed
# here rather than listed, so the test does not rest on the list in run_tables_pipeline being complete.
_LINE_BOUNDARIES = [chr(c) for c in range(0x110000) if len(f"a{chr(c)}b".splitlines()) > 1] + ["\r\n"]


@pytest.mark.parametrize("boundary", _LINE_BOUNDARIES, ids=lambda b: "+".join(f"U{ord(c):04X}" for c in b))
def test_pipeline_properties_reads_back_as_the_settings_it_was_written_from(tmp_path, boundary):
    """A value is written so that the file reads back as exactly the dict that was compared and recorded,
    whatever line break it holds: an unescaped U+2028 in a limit value would otherwise end the line for
    parse_properties_file (which the release reads the file with) and start a school.max.distance line."""
    overrides = {"school.max.distance": "5000", "limit.no_destination": f"5{boundary}school.max.distance=3000"}
    run_dir = tmp_path / "run_value"
    expected = run_tables_pipeline._prepare_pipeline_properties(run_dir, 1, 1, 0.5, overrides=overrides)
    path = run_tables_pipeline.write_pipeline_properties(run_dir, 1, 1, 0.5, overrides=overrides)
    assert run_tables_pipeline.parse_properties_file(path) == expected


def test_reuse_with_a_line_break_in_a_limit_value_keeps_the_source_settings(tmp_path):
    """The value side of the PR #46 review finding: a limit value may differ from the source's, so a line break
    in it must not let the written file carry a step 1-3 setting the comparison did not see."""
    repo = _init_git_repo(tmp_path / "repo_value_rule")
    src = _populate_step1to3_run_folder(
        tmp_path / "src_value_rule", repo,
        overrides={"school.max.distance": "5000", "limit.no_destination": "25"},
    )
    dst = tmp_path / "dst_value_rule"
    run_tables_pipeline.start(
        dst, repo, 1, 1, 0.5, "plain",
        overrides={"school.max.distance": "5000", "limit.no_destination": "5\u2028school.max.distance=3000"},
        reuse_from=src,
    )
    dst_props = run_tables_pipeline.parse_properties_file(dst / run_tables_pipeline.PIPELINE_PROPS_FILE)
    assert dst_props["school.max.distance"] == "5000"
    assert dst_props["limit.no_destination"] == "5\u2028school.max.distance=3000"


@pytest.mark.parametrize("value", [" 5", "  5", " ", "\t5", "5 ", " \u2028 "])
def test_a_value_with_leading_whitespace_reads_back_as_written(tmp_path, value):
    """Java and parse_properties_file skip whitespace before a value, so a leading space is written as "\\ "."""
    overrides = {"limit.no_destination": value}
    run_dir = tmp_path / "run_lead"
    expected = run_tables_pipeline._prepare_pipeline_properties(run_dir, 1, 1, 0.5, overrides=overrides)
    path = run_tables_pipeline.write_pipeline_properties(run_dir, 1, 1, 0.5, overrides=overrides)
    assert run_tables_pipeline.parse_properties_file(path) == expected


def test_reuse_refuses_a_source_whose_pipeline_properties_does_not_read_back_as_its_settings(tmp_path):
    """The source side of the PR #46 review finding: a source an older launcher wrote may hold a raw line break
    in a value, a key with whitespace or a key twice. Its file then parses here as other settings than Java read
    when it made the step 1-3 files, and its sha256 still matches. Such a source is refused."""
    repo = _init_git_repo(tmp_path / "repo_src_rule")
    base = {"school.max.distance": "5000", "limit.no_destination": "25"}
    for idx, (old, new, current, match) in enumerate((
        # Java read limit.no_destination as one long value and never saw school.max.distance=3000.
        ("limit.no_destination=25\n", "limit.no_destination=25\u2028school.max.distance=3000\n",
         {"school.max.distance": "3000", "limit.no_destination": "25"}, r"does not read back"),
        # The same with U+000B, Codex's case.
        ("limit.no_destination=25\n", "limit.no_destination=25\x0bschool.max.distance=3000\n",
         {"school.max.distance": "3000", "limit.no_destination": "25"}, r"does not read back"),
        # Java read the key as limit.no, with the value "destination=5".
        ("limit.no_destination=25\n", "limit.no_destination=25\nlimit.no destination=5\n",
         base, r"Refusing setting key 'limit\.no destination' from reuse_from pipeline\.properties"),
        # A key given twice: the file holds two lines for one setting.
        ("limit.no_destination=25\n", "limit.no_destination=25\nschool.max.distance=5000\n",
         base, r"does not read back"),
    )):
        src = _populate_step1to3_run_folder(tmp_path / f"src_unreadable_{idx}", repo, overrides=base)
        props_path = src / run_tables_pipeline.PIPELINE_PROPS_FILE
        text = props_path.read_text(encoding="utf-8")
        assert text.count(old) == 1
        props_path.write_text(text.replace(old, new), encoding="utf-8")
        start_path = src / run_tables_pipeline.START_FILE
        data = json.loads(start_path.read_text(encoding="utf-8"))
        data["pipeline_properties_sha256"] = hashlib.sha256(props_path.read_bytes()).hexdigest()
        start_path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")

        dst = tmp_path / f"dst_unreadable_{idx}"
        with pytest.raises(ValueError, match=match):
            run_tables_pipeline.start(dst, repo, 1, 1, 0.5, "plain", overrides=current, reuse_from=src)
        assert not dst.exists()

    # A source written by this launcher reads back as itself and is accepted.
    src_ok = _populate_step1to3_run_folder(tmp_path / "src_readable", repo, overrides=base)
    run_tables_pipeline.start(tmp_path / "dst_readable", repo, 1, 1, 0.5, "plain", overrides=base, reuse_from=src_ok)


def test_reuse_refuses_a_source_whose_steps_1_to_3_did_not_finish(tmp_path):
    """Each engine step writes .<step>.started when it starts (RunFolder.claim) and its facts or counts
    file last (PopulationGenerator:123, PersonFactsGenerator:312, ActivityGenerator:340)."""
    repo = _init_git_repo(tmp_path / "repo_finished")
    for idx, rel_missing in enumerate((
        ".population.started",
        ".person_facts.started",
        ".activities_1.started",
        "facts/population_facts.json",
        "facts/person_facts.json",
        "days/1/activity_counts.json",
    )):
        src = _populate_step1to3_run_folder(tmp_path / f"src_unfinished_{idx}", repo)
        (src / rel_missing).unlink()
        dst = tmp_path / f"dst_unfinished_{idx}"
        with pytest.raises((FileNotFoundError, ValueError), match=re.escape(rel_missing.split("/")[-1])):
            run_tables_pipeline.start(dst, repo, 1, 1, 0.5, "plain", reuse_from=src)
        assert not dst.exists()

    # A start marker that is a directory (or a link) is not a finished step either.
    src_dir_marker = _populate_step1to3_run_folder(tmp_path / "src_dir_marker", repo)
    (src_dir_marker / ".person_facts.started").unlink()
    (src_dir_marker / ".person_facts.started").mkdir()
    with pytest.raises(ValueError, match=r"\.person_facts\.started"):
        run_tables_pipeline.start(
            tmp_path / "dst_dir_marker", repo, 1, 1, 0.5, "plain", reuse_from=src_dir_marker
        )


def test_reuse_validates_hashes_and_copies_each_source_file_from_one_read(tmp_path, monkeypatch):
    repo = _init_git_repo(tmp_path / "repo_one_read")
    src = _populate_step1to3_run_folder(tmp_path / "src_one_read", repo)
    pf_path = src / "facts" / "person_facts.json"
    validated = pf_path.read_bytes()
    tampered = json.loads(validated)
    tampered["population_seed"] = 99  # a value the seed check refuses
    tampered_bytes = (json.dumps(tampered) + "\n").encode("utf-8")

    # The source file changes on disk right after the tool first reads it.
    state = {"tampered": False}
    real_read_text = Path.read_text
    real_read_bytes = Path.read_bytes

    def _after_read(path: Path) -> None:
        if not state["tampered"] and Path(path) == pf_path:
            state["tampered"] = True
            pf_path.write_bytes(tampered_bytes)

    def read_text(self, *args, **kwargs):
        out = real_read_text(self, *args, **kwargs)
        _after_read(self)
        return out

    def read_bytes(self):
        out = real_read_bytes(self)
        _after_read(self)
        return out

    monkeypatch.setattr(Path, "read_text", read_text)
    monkeypatch.setattr(Path, "read_bytes", read_bytes)
    dst = tmp_path / "dst_one_read"
    facts = run_tables_pipeline.start(dst, repo, 1, 1, 0.5, "plain", reuse_from=src)
    monkeypatch.undo()

    assert state["tampered"]
    copied = (dst / "facts" / "person_facts.json").read_bytes()
    assert copied == validated  # the bytes validated are the bytes written ...
    assert facts["reused"]["files"]["facts/person_facts.json"] == hashlib.sha256(copied).hexdigest()  # ... and hashed


def test_chained_reuse_checks_the_copied_bytes_against_the_recorded_hashes(tmp_path, monkeypatch):
    repo = _init_git_repo(tmp_path / "repo_chain_bytes")
    run1 = _populate_step1to3_run_folder(tmp_path / "run1", repo)
    run2 = tmp_path / "run2"
    run_tables_pipeline.start(run2, repo, 1, 1, 0.5, "plain", reuse_from=run1)

    # run2's persons file changes after verify_reused_files read it and before the copy reads it.
    persons = run2 / "tables" / "persons" / "13" / "persons_13101.csv"
    real_verify = run_tables_pipeline.verify_reused_files

    def verify_then_change(run_dir, start_facts=None):
        real_verify(run_dir, start_facts)
        if Path(run_dir) == run2:
            persons.write_text("changed after verification\n", encoding="utf-8")

    monkeypatch.setattr(run_tables_pipeline, "verify_reused_files", verify_then_change)
    run3 = tmp_path / "run3"
    with pytest.raises(ValueError, match=r"persons_13101\.csv"):
        run_tables_pipeline.start(run3, repo, 1, 1, 0.5, "plain", reuse_from=run2)
    assert not run3.exists()


def test_failed_start_removes_what_it_wrote_from_a_pre_existing_run_dir(tmp_path, monkeypatch):
    import builtins

    repo = _init_git_repo(tmp_path / "repo_cleanup")
    src = _populate_step1to3_run_folder(tmp_path / "src_cleanup", repo)
    dst = tmp_path / "dst_pre_existing"
    dst.mkdir()

    # 1) A failure while copying the hand-off files (after some were written) leaves dst empty ...
    real_open = builtins.open

    class _WriteFailsPartWay:
        def __init__(self, f):
            self._f = f

        def __enter__(self):
            return self

        def __exit__(self, *exc):
            self._f.close()
            return False

        def write(self, data):
            self._f.write(data[:5])
            raise OSError("injected failure while copying persons_13101.csv")

    def failing_open(file, mode="r", *args, **kwargs):
        if "x" in mode and Path(file).name == "persons_13101.csv":
            return _WriteFailsPartWay(real_open(file, mode, *args, **kwargs))
        return real_open(file, mode, *args, **kwargs)

    monkeypatch.setattr(builtins, "open", failing_open)
    with pytest.raises(OSError, match="injected failure"):
        run_tables_pipeline.start(dst, repo, 1, 1, 0.5, "plain", reuse_from=src)
    monkeypatch.undo()
    assert dst.is_dir()
    assert list(dst.iterdir()) == []

    # ... so a retry is not refused as "not empty".
    facts = run_tables_pipeline.start(dst, repo, 1, 1, 0.5, "plain", reuse_from=src)
    assert (dst / run_tables_pipeline.START_FILE).is_file()
    assert sorted(facts["reused"]["files"]) == sorted(
        p.relative_to(dst).as_posix()
        for p in dst.rglob("*")
        if p.is_file() and not p.name.startswith(".") and p.parent != dst
    )

    # 2) A failed plain start into a pre-existing folder removes only what it wrote, not what was there.
    plain_dir = tmp_path / "plain_pre_existing"
    plain_dir.mkdir()
    (plain_dir / "keep.txt").write_text("not ours\n", encoding="utf-8")

    def failing_start_write(file, mode="r", *args, **kwargs):
        if "x" in mode and Path(file).name == run_tables_pipeline.START_FILE:
            raise OSError("injected failure writing the start file")
        return real_open(file, mode, *args, **kwargs)

    monkeypatch.setattr(builtins, "open", failing_start_write)
    with pytest.raises(OSError, match="injected failure"):
        run_tables_pipeline.start(plain_dir, repo, 1, 1, 0.5, "plain")
    monkeypatch.undo()
    assert sorted(p.name for p in plain_dir.iterdir()) == ["keep.txt"]
    run_tables_pipeline.start(plain_dir, repo, 1, 1, 0.5, "plain")
    assert (plain_dir / run_tables_pipeline.START_FILE).is_file()


# ---------------------------------------------------------------------------
# Task 3: the run record pins what the run read
# ---------------------------------------------------------------------------


def _sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


class _JavaVersionStub:
    def __init__(self, stderr: str, stdout: str = ""):
        self.stderr = stderr
        self.stdout = stdout
        self.returncode = 0


def test_java_version_skips_the_tool_options_banner(monkeypatch):
    banner = 'Picked up JAVA_TOOL_OPTIONS: -Xmx32G\nopenjdk version "21.0.11" 2026-04-21\n'
    monkeypatch.setattr(
        run_tables_pipeline.subprocess, "run", lambda *a, **k: _JavaVersionStub(banner)
    )
    assert run_tables_pipeline._detect_java_version("java") == 'openjdk version "21.0.11" 2026-04-21'

    # Without a line holding version " the first non-empty line is kept; with no output at all, "unknown".
    monkeypatch.setattr(
        run_tables_pipeline.subprocess, "run", lambda *a, **k: _JavaVersionStub("\nsome odd banner\n")
    )
    assert run_tables_pipeline._detect_java_version("java") == "some odd banner"
    monkeypatch.setattr(
        run_tables_pipeline.subprocess, "run", lambda *a, **k: _JavaVersionStub("")
    )
    assert run_tables_pipeline._detect_java_version("java") == "unknown"


def _engine_inputs_layout(tmp_path: Path, *, prefs=("13",)) -> dict[str, str]:
    """inputDir, networkDir (drm files + railnetwork.tsv) and busStopDir under tmp_path; returns the props."""
    input_dir = tmp_path / "processing"
    network_dir = tmp_path / "net"
    bus_dir = tmp_path / "bus"
    for d in (input_dir, network_dir, bus_dir):
        d.mkdir(parents=True)
    (input_dir / "city_boundary.csv").write_bytes(b"gcode\n13101\n")
    (network_dir / "railnetwork.tsv").write_bytes(b"rail-bytes")
    for pref in prefs:
        (network_dir / f"drm_{pref}.tsv").write_bytes(f"drm-{pref}".encode())
        (bus_dir / f"P11-22_{pref}_GML.zip").write_bytes(f"bus-{pref}".encode())
    return {
        "inputDir": input_dir.as_posix(),
        "networkDir": network_dir.as_posix(),
        "busStopDir": bus_dir.as_posix(),
    }


def test_input_hashes_include_network_and_bus_stop_files(tmp_path):
    props = _engine_inputs_layout(tmp_path, prefs=("13", "14"))
    props["road.time"] = "true"
    props["road.prefs.13"] = "13,14"
    # 12 is a neighbour whose bus archive is optional and absent; its road file is not.
    (tmp_path / "net" / "drm_12.tsv").write_bytes(b"drm-12")
    props["road.prefs.13"] = "12,13,14"
    hashes = run_tables_pipeline.collect_input_hashes(props, prefecture=13)
    assert hashes["network/drm_13.tsv"] == _sha(b"drm-13")
    assert hashes["network/drm_14.tsv"] == _sha(b"drm-14")
    assert hashes["network/drm_12.tsv"] == _sha(b"drm-12")
    assert hashes["network/railnetwork.tsv"] == _sha(b"rail-bytes")
    assert hashes["bus_stop/P11-22_13_GML.zip"] == _sha(b"bus-13")
    assert hashes["bus_stop/P11-22_14_GML.zip"] == _sha(b"bus-14")
    assert "bus_stop/P11-22_12_GML.zip" not in hashes

    # Without road.time no drm file is hashed; the rail file and the bus archives still are.
    props["road.time"] = "false"
    hashes = run_tables_pipeline.collect_input_hashes(props, prefecture=13)
    assert not [k for k in hashes if k.startswith("network/drm_")]
    assert "network/railnetwork.tsv" in hashes
    assert "bus_stop/P11-22_13_GML.zip" in hashes


def test_input_hashes_fail_closed_on_what_the_run_needs(tmp_path):
    props = _engine_inputs_layout(tmp_path)
    (tmp_path / "bus" / "P11-22_13_GML.zip").unlink()
    with pytest.raises(ValueError, match=r"P11-22_13_GML\.zip"):
        run_tables_pipeline.collect_input_hashes(props, prefecture=13)

    props = _engine_inputs_layout(tmp_path / "b")
    props["road.time"] = "true"
    props["road.prefs.13"] = "13,14"
    with pytest.raises(ValueError, match=r"drm_14\.tsv"):
        run_tables_pipeline.collect_input_hashes(props, prefecture=13)

    props = _engine_inputs_layout(tmp_path / "c")
    missing_net = (tmp_path / "c" / "no_net").as_posix()
    with pytest.raises(ValueError, match="no_net"):
        run_tables_pipeline.collect_input_hashes({**props, "networkDir": missing_net}, prefecture=13)
    missing_bus = (tmp_path / "c" / "no_bus").as_posix()
    with pytest.raises(ValueError, match="no_bus"):
        run_tables_pipeline.collect_input_hashes({**props, "busStopDir": missing_bus}, prefecture=13)
    (tmp_path / "c" / "net" / "railnetwork.tsv").unlink()
    with pytest.raises(ValueError, match="railnetwork"):
        run_tables_pipeline.collect_input_hashes(props, prefecture=13)


def test_input_hashes_find_network_and_bus_stop_beside_the_input_dir_like_the_engine(tmp_path):
    base = tmp_path / "data"
    (base / "processing").mkdir(parents=True)
    (base / "network").mkdir()
    (base / "bus_stop").mkdir()
    (base / "network" / "railnetwork.tsv").write_bytes(b"r")
    (base / "bus_stop" / "P11-22_13_GML.zip").write_bytes(b"b")
    hashes = run_tables_pipeline.collect_input_hashes(
        {"inputDir": (base / "processing").as_posix()}, prefecture=13
    )
    assert hashes["network/railnetwork.tsv"] == _sha(b"r")
    assert hashes["bus_stop/P11-22_13_GML.zip"] == _sha(b"b")


def test_road_time_without_a_known_prefecture_stops_the_run(tmp_path):
    props = _engine_inputs_layout(tmp_path)
    props["road.time"] = "true"
    with pytest.raises(ValueError, match=r"cannot be pinned.*--prefecture.*census folder"):
        run_tables_pipeline.collect_input_hashes(props)
    # The bus-stop archives of a run with no known prefecture cannot be pinned either.
    props["road.time"] = "false"
    with pytest.raises(ValueError, match="bus-stop inputs cannot be pinned"):
        run_tables_pipeline.collect_input_hashes(props)
    # A road.prefs.<pref> setting names neighbours, not the run's prefectures: it is no remedy.
    props.update({"road.time": "true", "road.prefs.13": "13"})
    with pytest.raises(ValueError, match="cannot be pinned"):
        run_tables_pipeline.collect_input_hashes(props)
    # Either remedy makes it work: the run's prefecture, or census household files naming its municipalities.
    assert "network/drm_13.tsv" in run_tables_pipeline.collect_input_hashes(props, prefecture=13)
    _write_household_files(tmp_path / "census", {"13101.csv": ["13101"]})
    props["v33.census.root"] = (tmp_path / "census").as_posix()
    assert "network/drm_13.tsv" in run_tables_pipeline.collect_input_hashes(props)


def _write_household_files(census_dir: Path, files: dict[str, list[str]]) -> None:
    """census/kajiwara/<name> with a header and one row per municipality code, the code in column 3 as
    PopulationGenerator reads it."""
    kaj = census_dir / "kajiwara"
    kaj.mkdir(parents=True, exist_ok=True)
    for name, codes in files.items():
        rows = ["hh_no,pattern,gcode,rest"] + [f"{i},1,{code},x" for i, code in enumerate(codes, start=1)]
        (kaj / name).write_text("\n".join(rows) + "\n", encoding="utf-8")


def test_without_a_prefecture_the_census_names_the_run_prefectures_not_road_prefs(tmp_path):
    """agy review of 17 Dec 2026 (HIGH): config.properties ships road.prefs.13 only, so a run elsewhere that omitted
    --prefecture pinned Tokyo's road and bus-stop files. The run's prefectures come from the household files the
    population step reads; road.prefs.<pref> only adds that prefecture's neighbours."""
    props = _engine_inputs_layout(tmp_path, prefs=("13", "27", "28"))
    props.update({"road.time": "true", "road.prefs.13": "11,12,13,14", "road.prefs.27": "27,28"})
    _write_household_files(tmp_path / "census", {"27100_a.csv": ["27102", "27103"], "28100_b.csv": ["28101"]})
    props["v33.census.root"] = (tmp_path / "census").as_posix()
    hashes = run_tables_pipeline.collect_input_hashes(props)
    assert "bus_stop/P11-22_27_GML.zip" in hashes and "bus_stop/P11-22_28_GML.zip" in hashes
    assert "network/drm_27.tsv" in hashes and "network/drm_28.tsv" in hashes
    assert "bus_stop/P11-22_13_GML.zip" not in hashes
    assert not [k for k in hashes if k.startswith("network/drm_1")]


def test_census_rows_without_a_usable_municipality_code_stop_the_run(tmp_path):
    props = _engine_inputs_layout(tmp_path)
    props["v33.census.root"] = (tmp_path / "census").as_posix()
    _write_household_files(tmp_path / "census", {"bad.csv": ["abc"]})
    with pytest.raises(ValueError, match=r"bad\.csv.*line 2"):
        run_tables_pipeline.collect_input_hashes(props)
    _write_household_files(tmp_path / "census", {"bad.csv": ["99001"]})
    with pytest.raises(ValueError, match=r"bad\.csv"):
        run_tables_pipeline.collect_input_hashes(props)


def test_network_and_bus_stop_under_the_input_dir_are_hashed_once_under_their_own_keys(tmp_path):
    """agy review of 17 Dec 2026 (MEDIUM): in the default layout (network/ and bus_stop/ inside inputDir) the files
    were hashed twice, and the input/network/... and input/bus_stop/... copies broke --reuse-from."""
    base = tmp_path / "processing"
    (base / "network").mkdir(parents=True)
    (base / "bus_stop").mkdir()
    (base / "city_boundary.csv").write_bytes(b"gcode\n13101\n")
    (base / "network" / "railnetwork.tsv").write_bytes(b"r")
    (base / "network" / "drm_13.tsv").write_bytes(b"d")
    (base / "network" / "drm_40.tsv").write_bytes(b"unused")
    (base / "bus_stop" / "P11-22_13_GML.zip").write_bytes(b"b")
    hashes = run_tables_pipeline.collect_input_hashes(
        {"inputDir": base.as_posix(), "road.time": "true"}, prefecture=13
    )
    assert hashes["input/city_boundary.csv"] == _sha(b"gcode\n13101\n")
    assert hashes["network/railnetwork.tsv"] == _sha(b"r")
    assert hashes["network/drm_13.tsv"] == _sha(b"d")
    assert hashes["bus_stop/P11-22_13_GML.zip"] == _sha(b"b")
    assert not [k for k in hashes if k.startswith(("input/network/", "input/bus_stop/"))]
    assert "network/drm_40.tsv" not in hashes


def test_missing_input_dir_stops_the_run(tmp_path):
    gone = tmp_path / "no_such_input"
    with pytest.raises(ValueError, match="no_such_input"):
        run_tables_pipeline.collect_input_hashes({"inputDir": gone.as_posix()})
    gone_census = tmp_path / "no_such_census"
    with pytest.raises(ValueError, match="no_such_census"):
        run_tables_pipeline.collect_input_hashes({"legacy.stat.root": gone_census.as_posix()})


def test_dot_files_are_not_hashed(tmp_path):
    props = _engine_inputs_layout(tmp_path)
    (tmp_path / "processing" / ".DS_Store").write_bytes(b"junk")
    (tmp_path / "processing" / "sub").mkdir()
    (tmp_path / "processing" / "sub" / ".hidden").write_bytes(b"junk")
    hashes = run_tables_pipeline.collect_input_hashes(props, prefecture=13)
    assert "input/city_boundary.csv" in hashes
    assert not [k for k in hashes if k.rsplit("/", 1)[-1].startswith(".")]


def test_reuse_from_ignores_network_and_bus_stop_hashes(tmp_path):
    """Steps 1-3 never read the network or bus-stop files, so a source made against other copies is reusable."""
    repo = _init_git_repo(tmp_path / "repo_net")
    src_layout = _engine_inputs_layout(tmp_path / "src_in")
    src = _populate_step1to3_run_folder(
        tmp_path / "src_run", repo, prefecture=13,
        overrides={k: src_layout[k] for k in ("inputDir", "networkDir", "busStopDir")},
    )
    new_layout = _engine_inputs_layout(tmp_path / "new_in")
    (tmp_path / "new_in" / "net" / "railnetwork.tsv").write_bytes(b"another rail file")
    (tmp_path / "new_in" / "bus" / "P11-22_13_GML.zip").write_bytes(b"another bus file")
    new_overrides = {
        "inputDir": src_layout["inputDir"],
        "networkDir": new_layout["networkDir"],
        "busStopDir": new_layout["busStopDir"],
    }
    facts = run_tables_pipeline.start(
        tmp_path / "dst_net", repo, 1, 1, 0.5, "plain", prefecture=13, overrides=new_overrides, reuse_from=src
    )
    assert facts["input_sha256"]["network/railnetwork.tsv"] == _sha(b"another rail file")
    assert facts["reused"]["trip_settings_changed"] == ["busStopDir", "networkDir"]

    # A source that recorded no network or bus-stop key at all (older record) is reusable too.
    start_path = src / run_tables_pipeline.START_FILE
    start = json.loads(start_path.read_text(encoding="utf-8"))
    start["input_sha256"] = {
        k: v for k, v in start["input_sha256"].items() if not k.startswith(("network/", "bus_stop/"))
    }
    start_path.write_text(json.dumps(start, indent=2) + "\n", encoding="utf-8")
    run_tables_pipeline.start(
        tmp_path / "dst_net_old", repo, 1, 1, 0.5, "plain", prefecture=13, overrides=new_overrides,
        reuse_from=src,
    )


def test_reuse_from_still_refuses_an_input_file_that_differs(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_in_diff")
    layout = _engine_inputs_layout(tmp_path / "in")
    overrides = {k: layout[k] for k in ("inputDir", "networkDir", "busStopDir")}
    src = _populate_step1to3_run_folder(tmp_path / "src_run", repo, prefecture=13, overrides=overrides)
    (tmp_path / "in" / "processing" / "city_boundary.csv").write_bytes(b"gcode\n13102\n")
    with pytest.raises(ValueError, match=r"input/city_boundary\.csv"):
        run_tables_pipeline.start(
            tmp_path / "dst_in_diff", repo, 1, 1, 0.5, "plain", prefecture=13, overrides=overrides,
            reuse_from=src,
        )


def test_reuse_from_ignores_dot_file_hashes_of_an_older_source(tmp_path):
    repo = _init_git_repo(tmp_path / "repo_dot")
    src = _populate_step1to3_run_folder(tmp_path / "src_run", repo)
    start_path = src / run_tables_pipeline.START_FILE
    start = json.loads(start_path.read_text(encoding="utf-8"))
    start["input_sha256"]["input/.DS_Store"] = "0" * 64
    start_path.write_text(json.dumps(start, indent=2) + "\n", encoding="utf-8")
    facts = run_tables_pipeline.start(tmp_path / "dst_dot", repo, 1, 1, 0.5, "plain", reuse_from=src)
    assert not [k for k in facts["input_sha256"] if k.rsplit("/", 1)[-1].startswith(".")]


def test_a_setting_key_ending_in_a_table_set_name_with_slashes_is_accepted():
    run_tables_pipeline._check_setting_keys(
        {"student1.includes.high_school.markov/v2/chukyo2011": "false"}, "--set"
    )
    with pytest.raises(ValueError, match="Refusing setting key"):
        run_tables_pipeline._check_setting_keys({"a b": "1"}, "--set")


def test_limit_rate_is_a_release_only_setting_beside_limit(tmp_path):
    """Task 15: a reuse run may differ in limit_rate.<reason>, as it may in limit.<reason>."""
    assert run_tables_pipeline.is_release_only_setting("limit_rate.not_in_time")
    assert not run_tables_pipeline.is_release_only_setting("limit_rate.")
    repo = _init_git_repo(tmp_path / "repo_rates")
    src = _populate_step1to3_run_folder(tmp_path / "src_rates", repo,
                                        overrides={"limit.not_in_time": "25", "limit_rate.not_in_time": "30"})
    facts = run_tables_pipeline.start(
        tmp_path / "dst_rates", repo, 1, 1, 0.5, "plain",
        overrides={"limit.not_in_time": "25", "limit_rate.not_in_time": "40"}, reuse_from=src,
    )
    assert facts["reused"]["trip_settings_changed"] == []
