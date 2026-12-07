"""Tests for run_tables_pipeline.py (S2 Task 14)."""
from __future__ import annotations

import hashlib
import json
import os
import stat
import subprocess
from pathlib import Path

import pytest

import merge_activity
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
    assert strip("jdbc:postgresql://u:p@host/db") == "jdbc:postgresql://host/db"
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
