#!/usr/bin/env python3
"""
run_tables_pipeline.py -- initialise a V3.3 run folder and print (or with --run execute)
the four engine steps in order:
  1. pseudo.pre.PopulationGenerator
  2. pseudo.pre.PersonFactsGenerator
  3. pseudo.gen.ActivityGenerator
  4. pseudo.gen.TripGenerator (plain) or pseudo.gen.TripGenerator_WebAPI_refactor (routed)

Refuses any run directory at, inside or containing data/census/person or 10_people/releases
(including symlinked ancestors and case-insensitive path segments); checks path settings from
every config layer against those protected trees (write keys at, inside or containing; read
keys at or inside); and refuses a run directory that already holds run_facts.start.json.
Pure stdlib.
"""
from __future__ import annotations

import argparse
from collections import deque
import hashlib
import json
import math
import os
import platform
import re
import shlex
import shutil
import subprocess
import sys
from pathlib import Path
from urllib.parse import unquote, unquote_plus

from merge_activity import WINDOWS_DEFAULT_PFLOW_HOME

START_FILE = "run_facts.start.json"
PIPELINE_PROPS_FILE = "pipeline.properties"
ALLOWED_TRIP_STEPS = ("plain", "routed")
CENSUS_PERSON_TREE = ("data", "census", "person")
RELEASES_TREE = ("10_people", "releases")
PROTECTED_TREES = (CENSUS_PERSON_TREE, RELEASES_TREE)
CREDENTIAL_SUBSTRINGS = (
    "pass",
    "user",
    "token",
    "secret",
    "cookie",
    "key",
    "session",
    "auth",
    "credential",
    "pwd",
    "jdbc",
)
WRITE_PATH_SETTING_KEYS = (
    "root",
    "outputDir",
    "v33.run.dir",
)
READ_PATH_SETTING_KEYS = (
    "inputDir",
    "legacy.stat.root",
    "v33.census.root",
)
PATH_SETTING_KEYS = WRITE_PATH_SETTING_KEYS + READ_PATH_SETTING_KEYS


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
    *,
    check_contains: bool = True,
) -> None:
    """Refuse paths that are, lie inside, or (when check_contains) contain any protected tree."""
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

    if check_contains and real.is_dir():
        contained = _contains_protected_tree(real, trees)
        if contained is not None:
            tree_str = "/".join(contained)
            raise ValueError(
                f"{label} ({path}) must not contain protected tree {tree_str}"
            )


def get_pflow_home() -> str:
    """Resolve ${PFLOW_HOME} the same way Java's util.PathResolver.getPflowHome() does."""
    home = os.environ.get("PFLOW_HOME")
    if home:
        if home.endswith("/") or home.endswith("\\"):
            return home[:-1]
        return home
    sys_name = platform.system().lower()
    if (
        sys_name == "darwin"
        or "mac" in sys_name
        or "linux" in sys_name
        or "nix" in sys_name
        or "nux" in sys_name
    ):
        return f"{os.path.expanduser('~')}/Dropbox/PFLOW"
    return WINDOWS_DEFAULT_PFLOW_HOME


def expand_pflow_home(raw: str) -> str:
    """Expand ${PFLOW_HOME} in a property value using Java PathResolver rules."""
    value = raw.strip()
    if "${PFLOW_HOME}" in value:
        value = value.replace("${PFLOW_HOME}", get_pflow_home())
    return value


def _resolve_prop_path(raw: str, repo: Path | None = None) -> Path:
    expanded = expand_pflow_home(raw)
    if not os.path.isabs(expanded) and repo is not None:
        return Path(repo).resolve() / expanded
    return Path(expanded)


def _check_path_settings(
    props: dict[str, str],
    repo: Path | None = None,
    layer: str | None = None,
) -> None:
    """Apply check_not_forbidden_tree to every path-valued setting in props.

    Write keys refuse paths at, inside, or containing a protected tree; read keys refuse
    paths at or inside a protected tree only.
    """
    for key_group, check_contains in (
        (WRITE_PATH_SETTING_KEYS, True),
        (READ_PATH_SETTING_KEYS, False),
    ):
        for key in key_group:
            raw = props.get(key)
            if raw is None or not raw.strip():
                continue
            label = f"{key} in {layer}" if layer else key
            val = expand_pflow_home(raw)
            if "${" in val:
                raise ValueError(
                    f"Path setting {label} ({raw}) contains an unexpanded placeholder"
                )
            target = _resolve_prop_path(raw, repo)
            check_not_forbidden_tree(target, label=label, check_contains=check_contains)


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


def is_credential_key(name: str) -> bool:
    lower = name.lower()
    return any(sub in lower for sub in CREDENTIAL_SUBSTRINGS)


_URL_PART_RE = re.compile(r"(?:\A//|(?<![A-Za-z0-9+.-])[A-Za-z][A-Za-z0-9+.-]*://)[^\s]*")
_USERINFO_AFTER_SLASHES_RE = re.compile(r"^[^/?#@\s]*@")
_PARAM_START_RE = re.compile(r"[?;#]")
_PARAM_SPLIT_RE = re.compile(r"([&;#?])")


def _redact_url_params(tail: str) -> str:
    if not tail:
        return tail
    tokens = _PARAM_SPLIT_RE.split(tail)
    for i in range(0, len(tokens), 2):
        seg = tokens[i]
        if "=" in seg:
            k, _ = seg.split("=", 1)
            if (
                is_credential_key(k)
                or is_credential_key(unquote(k))
                or is_credential_key(unquote_plus(k))
            ):
                tokens[i] = f"{k}=WITHHELD"
    return "".join(tokens)


def _clean_url_part(part: str) -> str | None:
    prefix, sep, after = part.partition("//")
    after = _USERINFO_AFTER_SLASHES_RE.sub("", after, count=1)
    cleaned = f"{prefix}{sep}{after}"
    m = _PARAM_START_RE.search(cleaned)
    if m is not None:
        head = cleaned[: m.start() + 1]
        tail = cleaned[m.start() + 1 :]
        cleaned = f"{head}{_redact_url_params(tail)}"
    if "@" in cleaned or "@" in unquote(cleaned):
        return None
    return cleaned


def strip_url_userinfo(url: str, *, allow_schemeless: bool = False) -> str | None:
    """Remove embedded userinfo and credential parameters from URL parts, or return None to withhold."""
    matches = list(_URL_PART_RE.finditer(url))
    if matches:
        out: list[str] = []
        last = 0
        for m in matches:
            out.append(url[last : m.start()])
            cleaned_part = _clean_url_part(m.group(0))
            if cleaned_part is None:
                return None
            out.append(cleaned_part)
            last = m.end()
        out.append(url[last:])
        return "".join(out)
    if allow_schemeless:
        stripped = url.strip()
        if "@" in stripped:
            userinfo, rest = stripped.split("@", 1)
            if ":" in userinfo:
                return rest
    return url


def _sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def collect_input_hashes(
    repo_props: dict[str, str], repo: Path | None = None
) -> dict[str, str]:
    """Hash input tables and household files from repo/run layered config (with ${PFLOW_HOME} expanded)."""
    hashes: dict[str, str] = {}
    census_raw = repo_props.get("v33.census.root") or repo_props.get("legacy.stat.root")
    if census_raw and census_raw.strip():
        census_dir = _resolve_prop_path(census_raw, repo)
        if census_dir.is_dir():
            for rate_name in (
                "pre_labor_rate.csv",
                "pre_holiday_rate.csv",
                "pre_enrollment_rate.csv",
            ):
                p = census_dir / rate_name
                if p.is_file():
                    hashes[f"census/{rate_name}"] = _sha256_file(p)
            kaj = census_dir / "kajiwara"
            if kaj.is_dir():
                for p in sorted(kaj.iterdir()):
                    if p.is_file() and p.name.endswith(".csv"):
                        hashes[f"census/kajiwara/{p.name}"] = _sha256_file(p)

    input_raw = repo_props.get("inputDir")
    input_dir: Path | None = None
    if input_raw and input_raw.strip():
        input_dir = _resolve_prop_path(input_raw, repo)
    else:
        root_raw = repo_props.get("root")
        if root_raw and root_raw.strip():
            input_dir = _resolve_prop_path(root_raw, repo) / "processing"

    if input_dir is not None and input_dir.is_dir():
        for p in sorted(input_dir.rglob("*")):
            if p.is_file():
                rel = p.relative_to(input_dir).as_posix()
                hashes[f"input/{rel}"] = _sha256_file(p)
    return dict(sorted(hashes.items()))


def _is_link(path: Path) -> bool:
    if path.is_symlink():
        return True
    isjunction = getattr(os.path, "isjunction", None)
    if isjunction is not None:
        return bool(isjunction(path))
    return False


def fingerprint_classes(repo: Path) -> str:
    """Compute a sha256 fingerprint over target/classes (sorted relative paths and file bytes)."""
    classes_dir = Path(repo) / "target" / "classes"
    if _is_link(classes_dir):
        raise ValueError(f"Refusing symlink at {classes_dir}")
    if not classes_dir.is_dir():
        raise FileNotFoundError(
            f"Compiled classes directory not found at {classes_dir}; run 'mvn -o compile' first"
        )
    def _raise_walk_error(err: OSError) -> None:
        raise err

    found: list[tuple[str, Path]] = []
    for root_str, dirnames, filenames in os.walk(
        classes_dir, followlinks=False, onerror=_raise_walk_error
    ):
        root_path = Path(root_str)
        dirnames.sort()
        for dname in dirnames:
            dpath = root_path / dname
            if _is_link(dpath):
                raise ValueError(f"Refusing symlink directory under target/classes: {dpath}")
        for fname in sorted(filenames):
            fpath = root_path / fname
            if _is_link(fpath):
                raise ValueError(f"Refusing symlink file under target/classes: {fpath}")
            if fpath.is_file():
                found.append((fpath.relative_to(classes_dir).as_posix(), fpath))
    found.sort(key=lambda item: item[0])

    digest = hashlib.sha256()
    for rel, path in found:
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


def fingerprint_classpath_jars(classpath: str) -> list[dict]:
    """Hash every classpath entry after the first (target/classes) in order."""
    entries = [entry for entry in classpath.split(os.pathsep) if entry]
    jars: list[dict] = []
    for entry in entries[1:]:
        real = os.path.realpath(entry)
        if not os.path.isfile(real):
            raise ValueError(f"Classpath entry is not a regular file: {entry}")
        jars.append(
            {
                "name": Path(real).name,
                "sha256": _sha256_file(Path(real)),
            }
        )
    return jars


def _describe_classpath_jars_diff(expected: list[dict], current: list[dict]) -> str:
    for exp, cur in zip(expected, current):
        if cur != exp:
            if cur.get("name") != exp.get("name"):
                return (
                    f"{cur.get('name')} ({cur.get('sha256')}) "
                    f"differs from start ({exp.get('name')}, {exp.get('sha256')})"
                )
            return (
                f"{cur['name']} sha256 ({cur['sha256']}) "
                f"differs from start ({exp['sha256']})"
            )
    if len(current) != len(expected):
        return f"jar count ({len(current)}) differs from start ({len(expected)})"
    return "classpath jars differ from start"


def _detect_repository(repo: Path) -> str:
    res = subprocess.run(
        ["git", "config", "--get", "remote.origin.url"],
        cwd=repo,
        capture_output=True,
        text=True,
        check=False,
    )
    url = res.stdout.strip()
    if res.returncode == 0 and url:
        cleaned = strip_url_userinfo(url, allow_schemeless=True)
        if cleaned is not None:
            return cleaned
    return repo.resolve().name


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
    *,
    base_config: Path | None = None,
    overrides: dict[str, str] | None = None,
) -> dict:
    """Validate run_dir and repo, write pipeline.properties and run_facts.start.json, and return its dict."""
    _validate_start_args(population_seed, run_number, sampling_fraction, trip_step, prefecture)

    run_dir = Path(run_dir)
    repo = Path(repo)
    check_not_forbidden_tree(run_dir, "run_dir")

    start_path = run_dir / START_FILE
    props_path = run_dir / PIPELINE_PROPS_FILE
    if start_path.exists() or start_path.is_symlink():
        raise FileExistsError(f"{start_path} already exists; refusing second start in {run_dir}")
    if props_path.exists() or props_path.is_symlink():
        raise FileExistsError(f"{props_path} already exists; refusing second start in {run_dir}")

    merged_props = _prepare_pipeline_properties(
        run_dir,
        population_seed,
        run_number,
        sampling_fraction,
        base_config=base_config,
        overrides=overrides,
        repo=repo,
        prefecture=prefecture,
    )
    facts = _build_start_facts(
        repo, population_seed, run_number, sampling_fraction, trip_step, prefecture
    )
    props_bytes = _serialize_properties(merged_props)
    input_sha256 = collect_input_hashes(merged_props, repo=repo)

    run_dir.mkdir(parents=True, exist_ok=True)
    facts["pipeline_properties_sha256"] = _write_private_exclusive(props_path, props_bytes)
    facts["input_sha256"] = input_sha256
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


def load_property_layers(
    repo: Path,
    prefecture: int | None = None,
    base_config: Path | None = None,
    overrides: dict[str, str] | None = None,
) -> list[tuple[str, dict[str, str]]]:
    """Load each active config layer in precedence order as (label, props) pairs.

    Order: config.properties -> config.pref.<N>.properties -> config.local.properties
    -> --config -> --set. Requires repo/src/main/resources/config.properties to exist.
    """
    repo = Path(repo)
    layers: list[tuple[str, dict[str, str]]] = []

    repo_base = repo / "src" / "main" / "resources" / "config.properties"
    if not repo_base.is_file():
        raise FileNotFoundError(f"Missing required base config: {repo_base}")
    layers.append(("config.properties", parse_properties_file(repo_base)))

    if prefecture is not None and int(prefecture) > 0:
        pref_name = f"config.pref.{int(prefecture)}.properties"
        repo_pref = repo / "src" / "main" / "resources" / pref_name
        if repo_pref.is_file():
            layers.append((pref_name, parse_properties_file(repo_pref)))

    local_cfg = repo / "src" / "main" / "resources" / "config.local.properties"
    if local_cfg.is_file():
        layers.append(("config.local.properties", parse_properties_file(local_cfg)))

    if base_config is not None:
        base_path = Path(base_config)
        layers.append((f"--config {base_path.name}", parse_properties_file(base_path)))

    if overrides:
        layers.append(("--set", dict(overrides)))
    return layers


def _merge_layers(layers: list[tuple[str, dict[str, str]]]) -> dict[str, str]:
    """Merge (label, props) layers in list order (later wins) into a new dict."""
    merged: dict[str, str] = {}
    for _, layer_props in layers:
        merged.update(layer_props)
    return merged


def load_layered_properties(
    repo: Path,
    prefecture: int | None = None,
    base_config: Path | None = None,
    overrides: dict[str, str] | None = None,
) -> dict[str, str]:
    """Load the full layered properties (base -> pref -> local -> --config -> --set).

    Requires repo/src/main/resources/config.properties to exist.
    """
    return _merge_layers(
        load_property_layers(
            repo, prefecture=prefecture, base_config=base_config, overrides=overrides
        )
    )


def _serialize_properties(props: dict[str, str]) -> bytes:
    lines = [f"{k}={_escape_prop_val(v)}" for k, v in props.items()]
    return ("\n".join(lines) + "\n").encode("utf-8")


def _write_private_exclusive(path: Path, content: bytes) -> str:
    """Atomically create path with mode 0o600 (refusing if it exists) and return its sha256."""
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        f = os.fdopen(fd, "wb")
    except BaseException:
        os.close(fd)
        raise
    with f:
        f.write(content)
    return hashlib.sha256(content).hexdigest()


def _prepare_pipeline_properties(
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
) -> dict[str, str]:
    """Return the merged pipeline properties dict with the four run-specific keys set.

    Layer order (later wins): config.properties -> config.pref.<N>.properties ->
    config.local.properties (when repo is given) -> --config -> --set, or a copy of
    layered_props alone when provided. Every layer's path settings are checked before
    the merge.
    """
    run_dir = Path(run_dir)
    check_not_forbidden_tree(run_dir, "run_dir")

    config_layer: tuple[str, dict[str, str]] | None = None
    if base_config is not None:
        base_path = Path(base_config)
        config_label = f"--config {base_path.name}"
        config_props = parse_properties_file(base_path)
        _check_path_settings(config_props, repo=repo, layer=config_label)
        config_layer = (config_label, config_props)
    if overrides:
        _check_path_settings(overrides, repo=repo, layer="--set")

    if layered_props is not None:
        _check_path_settings(layered_props, repo=repo, layer="layered properties")
        merged = dict(layered_props)
    else:
        layers: list[tuple[str, dict[str, str]]] = []
        if repo is not None:
            repo_layers = load_property_layers(repo, prefecture=prefecture)
            for layer_label, layer_props in repo_layers:
                _check_path_settings(layer_props, repo=repo, layer=layer_label)
            layers.extend(repo_layers)
        if config_layer is not None:
            layers.append(config_layer)
        if overrides:
            layers.append(("--set", overrides))
        merged = _merge_layers(layers)

    merged["v33.run.dir"] = run_dir.resolve().as_posix()
    merged["population.seed"] = str(population_seed)
    merged["run.number"] = str(run_number)
    merged["sampling.fraction"] = str(float(sampling_fraction))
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
    merged = _prepare_pipeline_properties(
        run_dir,
        population_seed,
        run_number,
        sampling_fraction,
        base_config=base_config,
        overrides=overrides,
        repo=repo,
        prefecture=prefecture,
        layered_props=layered_props,
    )
    out_path = run_dir / PIPELINE_PROPS_FILE
    run_dir.mkdir(parents=True, exist_ok=True)
    _write_private_exclusive(out_path, _serialize_properties(merged))
    return out_path


def _ensure_deps_classpath_file(repo: Path) -> Path:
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
    return deps_file


def resolve_classpath(repo: Path, explicit_classpath: str | None = None) -> str:
    repo = Path(repo).resolve()
    classes_dir = repo / "target" / "classes"
    if explicit_classpath is not None:
        if not classes_dir.is_dir():
            raise FileNotFoundError(
                f"Compiled classes directory not found at {classes_dir}; run 'mvn -o compile' first"
            )
        expected_classes = os.path.realpath(classes_dir)
        raw_entries = [
            p
            for p in explicit_classpath.split(os.pathsep)
            if p and Path(p).name != "bin"
        ]
        if not raw_entries:
            raise ValueError(
                f"Refusing classpath ({explicit_classpath!r}): "
                f"first entry must resolve to {classes_dir}"
            )

        first_raw = raw_entries[0]
        first_cand = Path(first_raw) if os.path.isabs(first_raw) else repo / first_raw
        first_real = os.path.realpath(first_cand)
        if first_real != expected_classes:
            raise ValueError(
                f"Refusing classpath entry ({first_raw}): "
                f"first entry must resolve to {classes_dir}"
            )

        resolved_parts: list[str] = [first_real]
        if len(raw_entries) > 1:
            deps_file = _ensure_deps_classpath_file(repo)
            allowed_deps: set[str] = set()
            if deps_file.is_file():
                deps_raw = deps_file.read_text(encoding="utf-8").strip()
                if deps_raw:
                    for item in deps_raw.split(os.pathsep):
                        if not item or Path(item).name == "bin":
                            continue
                        dep_cand = Path(item) if os.path.isabs(item) else repo / item
                        allowed_deps.add(os.path.realpath(dep_cand))

            for raw_entry in raw_entries[1:]:
                cand = Path(raw_entry) if os.path.isabs(raw_entry) else repo / raw_entry
                real_entry = os.path.realpath(cand)
                if (
                    not real_entry.lower().endswith(".jar")
                    or not os.path.isfile(real_entry)
                    or real_entry not in allowed_deps
                ):
                    raise ValueError(
                        f"Refusing classpath entry ({raw_entry}): "
                        f"must be a regular .jar file listed in {deps_file}"
                    )
                resolved_parts.append(real_entry)
        return os.pathsep.join(resolved_parts)

    if not classes_dir.is_dir():
        raise FileNotFoundError(
            f"Compiled classes directory not found at {classes_dir}; run 'mvn -o compile' first"
        )
    deps_file = _ensure_deps_classpath_file(repo)
    cp_entries = [str(classes_dir)]
    if deps_file.is_file():
        deps_raw = deps_file.read_text(encoding="utf-8").strip()
        if deps_raw:
            for item in deps_raw.split(os.pathsep):
                if item and Path(item).name != "bin":
                    dep_cand = Path(item) if os.path.isabs(item) else repo / item
                    cp_entries.append(os.path.realpath(dep_cand))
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


def _verify_pipeline_properties_unchanged(props_path: Path, expected_sha: str) -> None:
    if _is_link(props_path):
        raise ValueError(f"Refusing symlink at {props_path}")
    if not props_path.is_file():
        raise FileNotFoundError(f"Missing {props_path}")
    actual_sha = _sha256_file(props_path)
    if actual_sha != expected_sha:
        raise ValueError(
            f"{props_path} changed: sha256 ({actual_sha}) differs from start ({expected_sha})"
        )


def _run_java_step(cmd: list[str], cwd: Path) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, cwd=cwd, check=False)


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

        merged_props = _prepare_pipeline_properties(
            run_dir,
            args.population_seed,
            args.run_number,
            args.sampling_fraction,
            base_config=args.config,
            overrides=overrides,
            repo=repo,
            prefecture=args.prefecture,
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
        facts["classpath_jars"] = fingerprint_classpath_jars(classpath)
        props_bytes = _serialize_properties(merged_props)
        input_sha256 = collect_input_hashes(merged_props, repo=repo)

        # Validation succeeded: write pipeline.properties (full layered set) and start file last.
        run_dir.mkdir(parents=True, exist_ok=True)
        facts["pipeline_properties_sha256"] = _write_private_exclusive(props_path, props_bytes)
        facts["input_sha256"] = input_sha256
        with open(start_path, "x", encoding="utf-8", newline="") as f:
            f.write(json.dumps(facts, indent=2, sort_keys=True) + "\n")

        cmds = build_commands(java_bin, classpath, props_path, args.trip_step, args.prefecture)
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    for cmd in cmds:
        print(shlex.join(cmd))

    if args.run:
        expected_classes = facts["classes_sha256"]
        expected_props_sha = facts["pipeline_properties_sha256"]
        expected_jars = facts["classpath_jars"]
        for cmd in cmds:
            step_name = cmd[4] if len(cmd) > 4 else shlex.join(cmd)
            try:
                current_classes = fingerprint_classes(repo)
            except (ValueError, OSError) as exc:
                print(f"error: before step {step_name}: {exc}", file=sys.stderr)
                return 1
            if current_classes != expected_classes:
                print(
                    f"error: target/classes changed before step {step_name}: "
                    f"fingerprint ({current_classes}) differs from start ({expected_classes})",
                    file=sys.stderr,
                )
                return 1
            try:
                _verify_pipeline_properties_unchanged(props_path, expected_props_sha)
            except (ValueError, OSError) as exc:
                print(f"error: before step {step_name}: {exc}", file=sys.stderr)
                return 1
            try:
                current_jars = fingerprint_classpath_jars(classpath)
            except (ValueError, OSError) as exc:
                print(f"error: before step {step_name}: {exc}", file=sys.stderr)
                return 1
            if current_jars != expected_jars:
                detail = _describe_classpath_jars_diff(expected_jars, current_jars)
                print(
                    f"error: classpath jars changed before step {step_name}: {detail}",
                    file=sys.stderr,
                )
                return 1
            res = _run_java_step(cmd, repo)
            if res.returncode != 0:
                return res.returncode
    return 0


if __name__ == "__main__":
    sys.exit(main())
