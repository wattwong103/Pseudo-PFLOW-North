#!/usr/bin/env python3
"""
run_tables_pipeline.py -- initialise a V3.3 run folder and print (or with --run execute)
the four engine steps in order:
  1. pseudo.pre.PopulationGenerator
  2. pseudo.pre.PersonFactsGenerator
  3. pseudo.gen.ActivityGenerator
  4. pseudo.gen.TripGenerator (plain) or pseudo.gen.TripGenerator_WebAPI_refactor (routed)

Refuses any run directory at or inside data/census/person or 10_people/releases (including
symlinked ancestors and case-insensitive path segments), and refuses a run directory that
already holds run_facts.start.json. Pure stdlib.
"""
from __future__ import annotations

import argparse
from collections import deque
import hashlib
import json
import math
import os
import platform
import shlex
import shutil
import subprocess
import sys
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit

START_FILE = "run_facts.start.json"
PIPELINE_PROPS_FILE = "pipeline.properties"
ALLOWED_TRIP_STEPS = ("plain", "routed")
CENSUS_PERSON_TREE = ("data", "census", "person")
RELEASES_TREE = ("10_people", "releases")
PROTECTED_TREES = (CENSUS_PERSON_TREE, RELEASES_TREE)
PATH_SETTING_KEYS = (
    "root",
    "outputDir",
    "inputDir",
    "legacy.stat.root",
    "v33.census.root",
    "v33.run.dir",
)


def resolve_real_ancestors(path: Path) -> Path:
    """Resolve the longest existing prefix with os.path.realpath, then append the rest.

    Refuses '..' in the non-existent tail so parent traversal cannot hide a protected tree
    behind a symlink or missing directory.
    """
    raw = os.path.expanduser(str(path))
    if not os.path.isabs(raw):
        raw = os.path.join(os.getcwd(), raw)
    parts = Path(raw).parts
    if not parts:
        return Path(os.path.realpath(raw))

    prefix_end = 0
    for i in range(1, len(parts) + 1):
        candidate = os.path.join(*parts[:i])
        if os.path.lexists(candidate):
            prefix_end = i
        else:
            break

    tail = parts[prefix_end:]
    if ".." in tail:
        raise ValueError(
            f"Path ({path}) must not contain '..' in a non-existent segment"
        )

    if prefix_end == 0:
        return Path(os.path.join(*parts))

    base = Path(os.path.realpath(os.path.join(*parts[:prefix_end])))
    for segment in tail:
        base = base / segment
    return base


def _has_relative_ci(base: Path, segments: tuple[str, ...]) -> bool:
    """Return True if segments exist case-insensitively beneath base."""
    if not segments:
        return True
    target = segments[0]
    try:
        with os.scandir(base) as it:
            entries = list(it)
    except OSError:
        return False
    for entry in entries:
        if entry.name.lower() == target:
            if len(segments) == 1:
                return True
            try:
                if entry.is_dir(follow_symlinks=True) and _has_relative_ci(
                    Path(entry.path), segments[1:]
                ):
                    return True
            except OSError:
                pass
    return False


def _contains_protected_tree(real_dir: Path, trees: tuple[tuple[str, ...], ...]) -> tuple[str, ...] | None:
    """Return the first protected tree found beneath real_dir (straddling or wholly contained)."""
    lowered = [p.lower() for p in real_dir.parts]
    for tree in trees:
        for k in range(1, len(tree)):
            if len(lowered) >= k and tuple(lowered[-k:]) == tree[:k]:
                if _has_relative_ci(real_dir, tree[k:]):
                    return tree

    queue: deque[Path] = deque([real_dir])
    while queue:
        cur = queue.popleft()
        try:
            with os.scandir(cur) as it:
                entries = list(it)
        except OSError:
            continue
        for entry in entries:
            name_low = entry.name.lower()
            for tree in trees:
                if name_low == tree[0]:
                    if len(tree) == 1:
                        return tree
                    try:
                        if entry.is_dir(follow_symlinks=True) and _has_relative_ci(
                            Path(entry.path), tree[1:]
                        ):
                            return tree
                    except OSError:
                        pass
            try:
                if entry.is_dir(follow_symlinks=False):
                    queue.append(Path(entry.path))
            except OSError:
                pass
    return None


def check_not_forbidden_tree(
    path: Path,
    label: str = "run_dir",
    trees: tuple[tuple[str, ...], ...] = PROTECTED_TREES,
) -> None:
    """Refuse paths that are, lie inside, or contain any protected tree (case-insensitively)."""
    real = resolve_real_ancestors(path)
    candidates: list[Path] = [real]
    raw = os.path.expanduser(str(path))
    raw_path = Path(raw if os.path.isabs(raw) else os.path.join(os.getcwd(), raw))
    if ".." not in raw_path.parts:
        candidates.append(raw_path)

    for candidate in candidates:
        lowered = [p.lower() for p in candidate.parts]
        for tree in trees:
            n = len(tree)
            for i in range(len(lowered) - n + 1):
                if tuple(lowered[i : i + n]) == tree:
                    tree_str = "/".join(tree)
                    raise ValueError(
                        f"{label} ({path}) must not be at or inside {tree_str}"
                    )

    if real.is_dir():
        contained = _contains_protected_tree(real, trees)
        if contained is not None:
            tree_str = "/".join(contained)
            raise ValueError(
                f"{label} ({path}) must not contain protected tree {tree_str}"
            )


def _check_path_settings(props: dict[str, str]) -> None:
    """Apply check_not_forbidden_tree to every path-valued setting in props."""
    pflow_home = os.environ.get("PFLOW_HOME")
    for key in PATH_SETTING_KEYS:
        raw = props.get(key)
        if raw is None or not raw.strip():
            continue
        val = raw.strip()
        if "${PFLOW_HOME}" in val and pflow_home:
            val = val.replace("${PFLOW_HOME}", pflow_home)
        check_not_forbidden_tree(Path(val), label=key)


def _resolve_java_bin() -> str:
    java_home = os.environ.get("JAVA_HOME", "").strip()
    if java_home:
        candidate = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if candidate.is_file():
            return str(candidate)
    if sys.platform == "darwin" and Path("/usr/libexec/java_home").is_file():
        res = subprocess.run(
            ["/usr/libexec/java_home", "-v", "21"],
            capture_output=True,
            text=True,
            check=False,
        )
        if res.returncode == 0 and res.stdout.strip():
            cand = Path(res.stdout.strip()) / "bin" / "java"
            if cand.is_file():
                return str(cand)
    found = shutil.which("java")
    return found or "java"


def _detect_java_version(java_bin: str) -> str:
    try:
        res = subprocess.run(
            [java_bin, "-version"],
            capture_output=True,
            text=True,
            check=False,
        )
        combined = (res.stderr or "") + "\n" + (res.stdout or "")
        for line in combined.splitlines():
            if line.strip():
                return line.strip()
    except OSError:
        pass
    return "unknown"


def _git_output(repo: Path, *args: str) -> str:
    res = subprocess.run(
        ["git", *args],
        cwd=repo,
        capture_output=True,
        text=True,
        check=True,
    )
    return res.stdout.strip()


def strip_url_userinfo(url: str) -> str:
    """Remove any embedded user or token credentials from a URL."""
    stripped = url.strip()
    if "://" in stripped:
        parts = urlsplit(stripped)
        if "@" in parts.netloc:
            netloc = parts.netloc.rsplit("@", 1)[1]
            return urlunsplit((parts.scheme, netloc, parts.path, parts.query, parts.fragment))
        return url
    elif "@" in stripped:
        userinfo, rest = stripped.split("@", 1)
        if ":" in userinfo:
            return rest
    return url


def fingerprint_classes(repo: Path) -> str:
    """Compute a sha256 fingerprint over target/classes (sorted relative paths and file bytes)."""
    classes_dir = Path(repo) / "target" / "classes"
    if not classes_dir.is_dir():
        raise FileNotFoundError(
            f"Compiled classes directory not found at {classes_dir}; run 'mvn -o compile' first"
        )
    digest = hashlib.sha256()
    files = sorted(
        (p.relative_to(classes_dir).as_posix(), p)
        for p in classes_dir.rglob("*")
        if p.is_file()
    )
    for rel, path in files:
        rel_bytes = rel.encode("utf-8")
        digest.update(f"{len(rel_bytes)}:".encode("ascii"))
        digest.update(rel_bytes)
        digest.update(b"\0")
        size = path.stat().st_size
        digest.update(f"{size}:".encode("ascii"))
        with open(path, "rb") as f:
            for chunk in iter(lambda: f.read(1 << 20), b""):
                digest.update(chunk)
        digest.update(b"\0")
    return digest.hexdigest()


def _detect_repository(repo: Path) -> str:
    res = subprocess.run(
        ["git", "config", "--get", "remote.origin.url"],
        cwd=repo,
        capture_output=True,
        text=True,
        check=False,
    )
    url = res.stdout.strip()
    return strip_url_userinfo(url) if res.returncode == 0 and url else repo.resolve().name


def _validate_start_args(
    population_seed: int,
    run_number: int,
    sampling_fraction: float,
    trip_step: str,
    prefecture: int | None = None,
) -> None:
    if isinstance(population_seed, bool) or not isinstance(population_seed, int):
        raise ValueError(f"population_seed must be an int, got {population_seed!r}")
    if isinstance(run_number, bool) or not isinstance(run_number, int) or run_number < 0:
        raise ValueError(f"run_number must be an int >= 0, got {run_number!r}")
    if (
        isinstance(sampling_fraction, bool)
        or not isinstance(sampling_fraction, (int, float))
        or not math.isfinite(float(sampling_fraction))
        or not (0.0 < float(sampling_fraction) <= 1.0)
    ):
        raise ValueError(f"sampling_fraction must be in (0, 1], got {sampling_fraction!r}")
    if trip_step not in ALLOWED_TRIP_STEPS:
        raise ValueError(f"trip_step must be one of {ALLOWED_TRIP_STEPS}, got {trip_step!r}")
    if prefecture is not None and (
        isinstance(prefecture, bool) or not isinstance(prefecture, int) or prefecture <= 0
    ):
        raise ValueError(f"prefecture must be a positive int or None, got {prefecture!r}")


def _build_start_facts(
    repo: Path,
    population_seed: int,
    run_number: int,
    sampling_fraction: float,
    trip_step: str,
    prefecture: int | None = None,
    java_bin: str | None = None,
) -> dict:
    classes_sha256 = fingerprint_classes(repo)
    commit = _git_output(repo, "rev-parse", "HEAD")
    branch = _git_output(repo, "rev-parse", "--abbrev-ref", "HEAD")
    status = subprocess.run(
        ["git", "status", "--porcelain"],
        cwd=repo,
        capture_output=True,
        text=True,
        check=True,
    ).stdout
    clean = status.strip() == ""
    repository = _detect_repository(repo)
    jbin = java_bin if java_bin is not None else _resolve_java_bin()

    facts: dict = {
        "classes_sha256": classes_sha256,
        "generating_code": {
            "branch": branch,
            "clean": clean,
            "commit": commit,
            "repository": repository,
        },
        "java_version": _detect_java_version(jbin),
        "machine": f"{platform.system()} {platform.release()} ({platform.machine()})",
        "population_seed": population_seed,
        "repo_dir": str(repo.resolve()),
        "run_number": run_number,
        "sampling_fraction": float(sampling_fraction),
        "trip_step": trip_step,
    }
    if prefecture is not None:
        facts["prefecture"] = int(prefecture)
    return facts


def start(
    run_dir: Path,
    repo: Path,
    population_seed: int,
    run_number: int,
    sampling_fraction: float,
    trip_step: str,
    prefecture: int | None = None,
) -> dict:
    """Validate run_dir and repo, write run_facts.start.json, and return its dict."""
    _validate_start_args(population_seed, run_number, sampling_fraction, trip_step, prefecture)

    run_dir = Path(run_dir)
    repo = Path(repo)
    check_not_forbidden_tree(run_dir, "run_dir")

    start_path = run_dir / START_FILE
    if start_path.exists() or start_path.is_symlink():
        raise FileExistsError(f"{start_path} already exists; refusing second start in {run_dir}")

    facts = _build_start_facts(
        repo, population_seed, run_number, sampling_fraction, trip_step, prefecture
    )

    run_dir.mkdir(parents=True, exist_ok=True)
    with open(start_path, "x", encoding="utf-8", newline="") as f:
        f.write(json.dumps(facts, indent=2, sort_keys=True) + "\n")
    return facts


def parse_properties_file(path: Path) -> dict[str, str]:
    """Read a Java .properties file (UTF-8) into an ordered dict of key -> value."""
    props: dict[str, str] = {}
    text = path.read_text(encoding="utf-8")
    logical_lines: list[str] = []
    buf = ""
    for raw in text.splitlines():
        stripped = raw.lstrip()
        if not buf and (not stripped or stripped.startswith("#") or stripped.startswith("!")):
            continue
        cont = buf + (stripped if buf else raw)
        # Odd number of trailing backslashes means line continuation.
        bs = len(cont) - len(cont.rstrip("\\"))
        if bs % 2 == 1:
            buf = cont[:-1]
        else:
            logical_lines.append(cont)
            buf = ""
    if buf:
        logical_lines.append(buf)

    for entry in logical_lines:
        s = entry.lstrip()
        if not s or s.startswith("#") or s.startswith("!"):
            continue
        sep_idx = -1
        for i, ch in enumerate(s):
            if ch in ("=", ":") and (i == 0 or s[i - 1] != "\\"):
                sep_idx = i
                break
        if sep_idx < 0:
            key, val = s.strip(), ""
        else:
            key = s[:sep_idx].strip()
            val = s[sep_idx + 1 :].lstrip()
        props[_unescape_prop(key)] = _unescape_prop(val)
    return props


def _unescape_prop(text: str) -> str:
    out: list[str] = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        if ch == "\\" and i + 1 < n:
            nxt = text[i + 1]
            if nxt == "t":
                out.append("\t")
                i += 2
            elif nxt == "n":
                out.append("\n")
                i += 2
            elif nxt == "r":
                out.append("\r")
                i += 2
            elif nxt == "u" and i + 5 < n:
                out.append(chr(int(text[i + 2 : i + 6], 16)))
                i += 6
            else:
                out.append(nxt)
                i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def _escape_prop_val(val: str) -> str:
    return (
        val.replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
    )


def load_layered_properties(
    repo: Path,
    prefecture: int | None = None,
    base_config: Path | None = None,
    overrides: dict[str, str] | None = None,
) -> dict[str, str]:
    """Load the full layered properties (base -> pref -> local -> --config -> --set).

    Requires repo/src/main/resources/config.properties to exist.
    """
    repo = Path(repo)
    merged: dict[str, str] = {}

    repo_base = repo / "src" / "main" / "resources" / "config.properties"
    if not repo_base.is_file():
        raise FileNotFoundError(f"Missing required base config: {repo_base}")
    merged.update(parse_properties_file(repo_base))

    if prefecture is not None and int(prefecture) > 0:
        repo_pref = repo / "src" / "main" / "resources" / f"config.pref.{int(prefecture)}.properties"
        if repo_pref.is_file():
            merged.update(parse_properties_file(repo_pref))

    local_cfg = repo / "src" / "main" / "resources" / "config.local.properties"
    if local_cfg.is_file():
        merged.update(parse_properties_file(local_cfg))

    if base_config is not None:
        merged.update(parse_properties_file(Path(base_config)))

    if overrides:
        merged.update(overrides)
    return merged


def write_pipeline_properties(
    run_dir: Path,
    population_seed: int,
    run_number: int,
    sampling_fraction: float,
    base_config: Path | None = None,
    overrides: dict[str, str] | None = None,
    *,
    repo: Path | None = None,
    prefecture: int | None = None,
    layered_props: dict[str, str] | None = None,
) -> Path:
    run_dir = Path(run_dir)
    check_not_forbidden_tree(run_dir, "run_dir")

    user_props: dict[str, str] = {}
    if base_config is not None:
        user_props.update(parse_properties_file(Path(base_config)))
    if overrides:
        user_props.update(overrides)
    _check_path_settings(user_props)

    if layered_props is not None:
        merged = dict(layered_props)
    elif repo is not None:
        merged = load_layered_properties(
            repo, prefecture=prefecture, base_config=base_config, overrides=overrides
        )
    else:
        merged = dict(user_props)

    merged["v33.run.dir"] = run_dir.resolve().as_posix()
    merged["population.seed"] = str(population_seed)
    merged["run.number"] = str(run_number)
    merged["sampling.fraction"] = str(float(sampling_fraction))

    out_path = run_dir / PIPELINE_PROPS_FILE
    run_dir.mkdir(parents=True, exist_ok=True)
    lines = [f"{k}={_escape_prop_val(v)}" for k, v in merged.items()]
    with open(out_path, "x", encoding="utf-8", newline="") as f:
        f.write("\n".join(lines) + "\n")
    return out_path


def resolve_classpath(repo: Path, explicit_classpath: str | None = None) -> str:
    if explicit_classpath:
        parts = [
            p
            for p in explicit_classpath.split(os.pathsep)
            if p and Path(p).name != "bin"
        ]
        return os.pathsep.join(parts)

    repo = Path(repo).resolve()
    classes_dir = repo / "target" / "classes"
    if not classes_dir.is_dir():
        raise FileNotFoundError(
            f"Compiled classes directory not found at {classes_dir}; run 'mvn -o compile' first"
        )
    deps_file = repo / "target" / "deps-classpath.txt"
    if not deps_file.is_file() and (repo / "pom.xml").is_file():
        mvn_bin = shutil.which("mvn") or "mvn"
        subprocess.run(
            [
                mvn_bin,
                "-o",
                "-q",
                "dependency:build-classpath",
                f"-Dmdep.outputFile={deps_file}",
            ],
            cwd=repo,
            check=True,
        )
    cp_entries = [str(classes_dir)]
    if deps_file.is_file():
        deps_raw = deps_file.read_text(encoding="utf-8").strip()
        if deps_raw:
            for item in deps_raw.split(os.pathsep):
                if item and Path(item).name != "bin":
                    cp_entries.append(item)
    return os.pathsep.join(cp_entries)


def build_commands(
    java_bin: str,
    classpath: str,
    config_file: Path,
    trip_step: str,
    prefecture: int | None = None,
) -> list[list[str]]:
    cfg_arg = f"-Dconfig.file={Path(config_file).resolve().as_posix()}"
    pref_args = [str(prefecture)] if prefecture is not None else []
    trip_class = (
        "pseudo.gen.TripGenerator"
        if trip_step == "plain"
        else "pseudo.gen.TripGenerator_WebAPI_refactor"
    )
    return [
        [java_bin, cfg_arg, "-cp", classpath, "pseudo.pre.PopulationGenerator"],
        [java_bin, cfg_arg, "-cp", classpath, "pseudo.pre.PersonFactsGenerator", *pref_args],
        [java_bin, cfg_arg, "-cp", classpath, "pseudo.gen.ActivityGenerator", *pref_args],
        [java_bin, cfg_arg, "-cp", classpath, trip_class, *pref_args],
    ]


def _parse_set_pairs(pairs: list[str] | None) -> dict[str, str]:
    out: dict[str, str] = {}
    for item in pairs or []:
        if "=" not in item:
            raise ValueError(f"--set expects KEY=VALUE, got {item!r}")
        k, v = item.split("=", 1)
        k = k.strip()
        if not k:
            raise ValueError(f"--set expects non-empty KEY, got {item!r}")
        out[k] = v
    return out


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Start a PPFLOW V3.3 run folder and print (or --run execute) the 4 steps."
    )
    parser.add_argument("--run-dir", required=True, type=Path, help="target V3.3 run directory")
    parser.add_argument(
        "--repo",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="git repository root for provenance check and classpath",
    )
    parser.add_argument("--population-seed", required=True, type=int)
    parser.add_argument("--run-number", required=True, type=int)
    parser.add_argument("--sampling-fraction", required=True, type=float)
    parser.add_argument("--trip-step", required=True, choices=ALLOWED_TRIP_STEPS)
    parser.add_argument("--prefecture", type=int, default=None, help="optional prefecture code")
    parser.add_argument("--config", type=Path, default=None, help="optional base properties file")
    parser.add_argument(
        "--set",
        dest="overrides",
        action="append",
        default=[],
        metavar="KEY=VALUE",
        help="property override written to pipeline.properties",
    )
    parser.add_argument("--classpath", type=str, default=None, help="explicit Java classpath")
    parser.add_argument(
        "--run",
        action="store_true",
        help="execute the four Java steps in order after writing run_facts.start.json",
    )
    args = parser.parse_args(argv)

    try:
        overrides = _parse_set_pairs(args.overrides)
        _validate_start_args(
            args.population_seed,
            args.run_number,
            args.sampling_fraction,
            args.trip_step,
            args.prefecture,
        )
        run_dir = Path(args.run_dir)
        repo = Path(args.repo)
        check_not_forbidden_tree(run_dir, "run_dir")

        start_path = run_dir / START_FILE
        props_path = run_dir / PIPELINE_PROPS_FILE
        if start_path.exists() or start_path.is_symlink():
            raise FileExistsError(f"{start_path} already exists; refusing second start in {run_dir}")
        if props_path.exists() or props_path.is_symlink():
            raise FileExistsError(f"{props_path} already exists; refusing second start in {run_dir}")

        user_props: dict[str, str] = {}
        if args.config is not None:
            user_props.update(parse_properties_file(Path(args.config)))
        user_props.update(overrides)
        _check_path_settings(user_props)

        layered_props = load_layered_properties(
            repo,
            prefecture=args.prefecture,
            base_config=args.config,
            overrides=overrides,
        )
        classpath = resolve_classpath(repo, args.classpath)
        java_bin = _resolve_java_bin()
        facts = _build_start_facts(
            repo,
            args.population_seed,
            args.run_number,
            args.sampling_fraction,
            args.trip_step,
            args.prefecture,
            java_bin=java_bin,
        )

        # Validation succeeded: write pipeline.properties (full layered set) and start file last.
        cfg_file = write_pipeline_properties(
            run_dir,
            args.population_seed,
            args.run_number,
            args.sampling_fraction,
            base_config=args.config,
            overrides=overrides,
            layered_props=layered_props,
        )
        with open(start_path, "x", encoding="utf-8", newline="") as f:
            f.write(json.dumps(facts, indent=2, sort_keys=True) + "\n")

        cmds = build_commands(java_bin, classpath, cfg_file, args.trip_step, args.prefecture)
    except (ValueError, FileExistsError, FileNotFoundError, subprocess.CalledProcessError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    for cmd in cmds:
        print(shlex.join(cmd))

    if args.run:
        for cmd in cmds:
            res = subprocess.run(cmd, cwd=args.repo, check=False)
            if res.returncode != 0:
                return res.returncode
    return 0


if __name__ == "__main__":
    sys.exit(main())
