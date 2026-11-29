"""Tests for .gitignore alignment, retired scaffolding/dead assets, and portable PFLOW_HOME defaults."""

from __future__ import annotations

import importlib.util
import os
import re
import subprocess
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parents[3]

RETIRED_PREFIXES = (
    ".ai-sdlc/",
    "backlog/",
    "src/truck/2024JPN_v25.04_100m/",
    "src/scripts/japan_shapefile/",
    "src/scripts/prefectures.geojson",
    "src/shared/gm-jp/coastl_jpn.",
    "src/shared/gm-jp/ferryl_jpn.",
    "src/shared/gm-jp/miscl_jpn.",
    "src/shared/gm-jp/miscp_jpn.",
    "src/shared/gm-jp/polbndl_jpn.",
    "src/scripts/Kobe/increased_results",
    "src/scripts/Kobe/origin_result",
    "src/scripts/Kobe/processed_",
    "src/scripts/feed_kobecity_",
    "config/archive/",
    "src/otp/",
    "src/archive/experimental/sim/",
    "src/archive/experimental/dcity/gtfs/",
)

ALLOWED_FALLBACK_OWNERS = {
    "src/util/PathResolver.java",
    "src/scripts/merge_activity.py",
}
HARDCODED_PATH_RE = re.compile(
    r"(?:[CDH]:[/\\]+Users[/\\]+|[CDH]:[/\\]+Dropbox[/\\]+|"
    r"/Users/(?!you\b|example\b|<)[A-Za-z0-9._-]+|"
    r"/home/(?:ubuntu|owner)/|"
    r"[CD]:[/\\]+Data[/\\]+)",
    re.IGNORECASE,
)


def _git_lines(*args: str) -> list[str]:
    out = subprocess.check_output(
        ["git", "-c", f"core.excludesFile={os.devnull}", *args],
        cwd=REPO_ROOT,
        text=True,
        encoding="utf-8",
    )
    return [line for line in out.splitlines() if line]


def _load_merge_activity():
    spec = importlib.util.spec_from_file_location(
        "merge_activity", REPO_ROOT / "src" / "scripts" / "merge_activity.py"
    )
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_no_tracked_configs_or_scripts_collide_with_gitignore() -> None:
    ignored_tracked = [
        p
        for p in _git_lines("ls-files", "-i", "-c", "--exclude-standard")
        if not p.endswith(".log")
    ]
    assert ignored_tracked == [], (
        f"Tracked files collide with .gitignore ({len(ignored_tracked)} files): {ignored_tracked[:10]}"
    )


def test_retired_scaffolding_and_dead_assets_untracked() -> None:
    tracked = _git_lines("ls-files")
    lingering = [p for p in tracked if p.startswith(RETIRED_PREFIXES)]
    assert lingering == [], f"Retired scaffolding or dead assets still tracked: {lingering[:15]}"


def test_ai_sdlc_backlog_and_jar_exception_rules() -> None:
    for probe in (".ai-sdlc/review-policy.md", "backlog/config.yml", "stray.jar"):
        proc = subprocess.run(
            ["git", "-c", f"core.excludesFile={os.devnull}", "check-ignore", "-q", "--no-index", probe],
            cwd=REPO_ROOT,
            check=False,
        )
        assert proc.returncode == 0, f"{probe} should be matched by .gitignore"

    allow_proc = subprocess.run(
        ["git", "-c", f"core.excludesFile={os.devnull}", "check-ignore", "-q", "--no-index", "lib/osmpbf-1.3.3.jar"],
        cwd=REPO_ROOT,
        check=False,
    )
    assert allow_proc.returncode == 1, "lib/osmpbf-1.3.3.jar negation must not be overridden"


def test_merge_activity_default_pflow_home_is_portable(tmp_path: Path) -> None:
    mod = _load_merge_activity()

    with pytest.MonkeyPatch.context() as mp:
        mp.setenv("PFLOW_HOME", str(tmp_path / "custom_pflow"))
        assert mod.default_pflow_home() == str(tmp_path / "custom_pflow")

    with pytest.MonkeyPatch.context() as mp:
        mp.delenv("PFLOW_HOME", raising=False)
        mp.setattr(mod, "__file__", str(tmp_path / "a" / "b" / "c" / "merge_activity.py"))
        mp.setattr(mod.os, "name", "posix", raising=False)
        posix_default = mod.default_pflow_home()
        assert "D:/Dropbox" not in posix_default
        assert posix_default.endswith("/Dropbox/PFLOW")

    with pytest.MonkeyPatch.context() as mp:
        mp.delenv("PFLOW_HOME", raising=False)
        mp.setattr(mod, "__file__", str(tmp_path / "a" / "b" / "c" / "merge_activity.py"))
        mp.setattr(mod.os, "name", "nt", raising=False)
        assert mod.default_pflow_home() == "H:/Dropbox/PFLOW"


def test_hardcoded_path_regex_catches_synthetic_violations() -> None:
    assert HARDCODED_PATH_RE.search("/home/ubuntu/Data/pseudo/trajectory")
    assert HARDCODED_PATH_RE.search("C:/Data/PseudoPFLOW/processing/")
    assert HARDCODED_PATH_RE.search(r"C:\Data\output")
    assert HARDCODED_PATH_RE.search("/Users/devbox/Downloads/stops.txt")
    assert not HARDCODED_PATH_RE.search("/Users/you/project")


def test_no_hardcoded_desktop_or_drive_paths_in_active_code() -> None:
    tracked = [
        p
        for p in _git_lines("ls-files")
        if p.endswith((".java", ".py", ".sh", ".bat", ".ps1"))
    ]
    offenders: list[str] = []
    for rel in tracked:
        if rel in ALLOWED_FALLBACK_OWNERS or rel.startswith("src/scripts/tests/test_"):
            continue
        text = (REPO_ROOT / rel).read_text(encoding="utf-8", errors="replace")
        for lineno, line in enumerate(text.splitlines(), 1):
            if HARDCODED_PATH_RE.search(line):
                offenders.append(f"{rel}:{lineno}")
    assert offenders == [], f"Hardcoded personal/server/Data paths in code/scripts: {offenders}"
