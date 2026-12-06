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


def resolve_real_ancestors(path: Path) -> Path:
    """Resolve symlinks on the deepest existing ancestor while keeping non-existent leaf segments."""
    norm = Path(os.path.abspath(os.path.expanduser(str(path))))
    tail: list[str] = []
    cur = norm
    while not cur.exists() and cur.parent != cur:
        tail.append(cur.name)
        cur = cur.parent
    real = cur.resolve() if cur.exists() else cur
    for part in reversed(tail):
        real = real / part
    return Path(os.path.normpath(str(real)))


def check_not_forbidden_tree(path: Path, label: str = "run_dir") -> None:
    """Refuse paths at or inside data/census/person or 10_people/releases."""
    norm = Path(os.path.abspath(os.path.expanduser(str(path))))
    real = resolve_real_ancestors(norm)
    for candidate in (norm, real):
        lowered = [p.lower() for p in candidate.parts]
        for i in range(len(lowered) - 2):
            if lowered[i : i + 3] == ["data", "census", "person"]:
                raise ValueError(
                    f"{label} ({path}) must not be at or inside data/census/person"
                )
        for i in range(len(lowered) - 1):
            if lowered[i : i + 2] == ["10_people", "releases"]:
                raise ValueError(
                    f"{label} ({path}) must not be at or inside 10_people/releases"
                )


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
    """Remove any embedded user or token credentials from a git remote URL."""
    if "://" in url:
        parts = urlsplit(url)
        if parts.hostname:
            host = f"[{parts.hostname}]" if ":" in parts.hostname else parts.hostname
            netloc = f"{host}:{parts.port}" if parts.port is not None else host
            return urlunsplit((parts.scheme, netloc, parts.path, parts.query, parts.fragment))
    elif "@" in url:
        userinfo, rest = url.split("@", 1)
        if ":" in userinfo:
            return rest
    return url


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

    run_dir = Path(run_dir)
    repo = Path(repo)
    check_not_forbidden_tree(run_dir, "run_dir")

    start_path = run_dir / START_FILE
    if start_path.exists():
        raise FileExistsError(f"{start_path} already exists; refusing second start in {run_dir}")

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
    java_bin = _resolve_java_bin()

    facts: dict = {
        "generating_code": {
            "branch": branch,
            "clean": clean,
            "commit": commit,
            "repository": repository,
        },
        "java_version": _detect_java_version(java_bin),
        "machine": f"{platform.system()} {platform.release()} ({platform.machine()})",
        "population_seed": population_seed,
        "repo_dir": str(repo.resolve()),
        "run_number": run_number,
        "sampling_fraction": float(sampling_fraction),
        "trip_step": trip_step,
    }
    if prefecture is not None:
        facts["prefecture"] = int(prefecture)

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


def write_pipeline_properties(
    run_dir: Path,
    population_seed: int,
    run_number: int,
    sampling_fraction: float,
    base_config: Path | None = None,
    overrides: dict[str, str] | None = None,
) -> Path:
    merged: dict[str, str] = {}
    if base_config is not None:
        merged.update(parse_properties_file(Path(base_config)))
    if overrides:
        merged.update(overrides)
    merged["v33.run.dir"] = Path(run_dir).resolve().as_posix()
    merged["population.seed"] = str(population_seed)
    merged["run.number"] = str(run_number)
    merged["sampling.fraction"] = str(float(sampling_fraction))

    out_path = Path(run_dir) / PIPELINE_PROPS_FILE
    lines = [f"{k}={_escape_prop_val(v)}" for k, v in merged.items()]
    with open(out_path, "w", encoding="utf-8", newline="") as f:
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
        start(
            args.run_dir,
            args.repo,
            args.population_seed,
            args.run_number,
            args.sampling_fraction,
            args.trip_step,
            prefecture=args.prefecture,
        )
        cfg_file = write_pipeline_properties(
            args.run_dir,
            args.population_seed,
            args.run_number,
            args.sampling_fraction,
            base_config=args.config,
            overrides=overrides,
        )
        java_bin = _resolve_java_bin()
        if args.classpath is not None or args.run or (Path(args.repo) / "target" / "classes").is_dir():
            classpath = resolve_classpath(args.repo, args.classpath)
        else:
            classpath = str((Path(args.repo).resolve() / "target" / "classes"))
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
