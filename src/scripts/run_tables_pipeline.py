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
# The scripts here keep a shebang without the executable bit (EXE001), as check_tables_release.py does.
# ruff: noqa: EXE001
from __future__ import annotations

import argparse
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
from collections import deque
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
    "busStopDir",
    "networkDir",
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
            if len(lowered) >= k and tuple(lowered[-k:]) == tree[:k] and _has_relative_ci(real_dir, tree[k:]):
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
        if home.endswith(("/", "\\")):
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
        lines = [line.strip() for line in combined.splitlines() if line.strip()]
        # `java -version` prints a "Picked up JAVA_TOOL_OPTIONS" banner first when that variable is set; the
        # version is the line that holds 'version "'.
        for line in lines:
            if 'version "' in line:
                return line
        if lines:
            return lines[0]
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


_ROAD_PREFS_PREFIX = "road.prefs."
_RAIL_FILE_NAME = "railnetwork.tsv"


def _engine_dir(
    props: dict[str, str], key: str, default_name: str, input_dir: Path, repo: Path | None
) -> tuple[Path, bool]:
    """The folder TripGenerator.resolveBusStopDir / resolveNetworkDir picks: the setting, else
    <inputDir>/<default_name> when that is a folder, else <inputDir>/../<default_name> when that is, else
    <inputDir>/<default_name>. Returns (folder, configured)."""
    raw = props.get(key)
    if raw and raw.strip():
        return _resolve_prop_path(raw.strip(), repo), True
    under_input = input_dir / default_name
    if under_input.is_dir():
        return under_input, False
    beside = input_dir.parent / default_name
    if input_dir.parent != input_dir and beside.is_dir():
        return beside, False
    return under_input, False


def _pref_code(raw: str, context: str) -> str:
    """Two-digit prefecture code as RoadNetworks.parsePrefCode / formatPref read it (1..47)."""
    try:
        code = int(raw.strip())
    except ValueError:
        raise ValueError(f"Invalid prefecture code {raw!r} in {context} (expected 1..47)") from None
    if not 1 <= code <= 47:
        raise ValueError(f"Prefecture code out of range 1..47 in {context}: {code}")
    return f"{code:02d}"


def _road_neighbours(home: str, props: dict[str, str]) -> list[str]:
    """RoadNetworks.neighbours: the codes in road.prefs.<home>, or [home] when no such setting exists."""
    code = int(home)
    raw = None
    for key in (f"{_ROAD_PREFS_PREFIX}{home}", f"{_ROAD_PREFS_PREFIX}{code}"):
        if key in props:
            raw = props[key]
            break
    if raw is None:
        return [home]
    if not raw.strip():
        raise ValueError(f"Setting {_ROAD_PREFS_PREFIX}{home} must not be empty")
    seen: dict[str, None] = {}
    for tok in raw.split(","):
        seen[_pref_code(tok, f"{_ROAD_PREFS_PREFIX}{home}")] = None
    return list(seen)


def _census_home_prefectures(census_dir: Path | None) -> list[str]:
    """The prefectures of the municipalities in the census household files, read as PopulationGenerator reads them:
    every regular census/kajiwara/*.csv file, its first line a header, the municipality code in the third column of
    each row. A row without a usable code stops the run, naming the file and line."""
    if census_dir is None:
        return []
    kaj = census_dir / "kajiwara"
    if not kaj.is_dir():
        return []
    prefs: dict[str, None] = {}
    for p in sorted(kaj.iterdir()):
        if not (p.is_file() and p.name.endswith(".csv")):
            continue
        with p.open(encoding="utf-8", newline="") as fh:
            next(fh, None)
            for line_no, line in enumerate(fh, start=2):
                items = line.rstrip("\r\n").split(",")
                context = f"census/kajiwara/{p.name} line {line_no}"
                try:
                    code = int(items[2].strip()) if len(items) > 2 else None
                except ValueError:
                    code = None
                if code is None or not 1 <= code <= 99999:
                    raise ValueError(f"No usable municipality code in {context}")
                prefs[_pref_code(f"{code:05d}"[:2], context)] = None
    return sorted(prefs)


def _run_home_prefectures(
    props: dict[str, str], prefecture: int | None, census_dir: Path | None = None
) -> list[str]:
    """The prefectures whose cities the trip step runs: the run's prefecture, else those of the municipalities in
    the census household files (the activities files, which name the cities, do not exist when a run starts). A
    road.prefs.<pref> setting names that prefecture's neighbours, not a prefecture the run covers (agy review of
    17 Dec 2026: config.properties ships road.prefs.13, which made every run without --prefecture a Tokyo run)."""
    if prefecture is not None:
        return [f"{int(prefecture):02d}"]
    return _census_home_prefectures(census_dir)


def _road_time_enabled(props: dict[str, str]) -> bool:
    raw = props.get("road.time")
    if raw is None or not raw.strip():
        return False
    lower = raw.strip().lower()
    if lower not in ("true", "false"):
        raise ValueError(f"Setting road.time must be 'true' or 'false', got {raw!r}")
    return lower == "true"


def collect_input_hashes(
    repo_props: dict[str, str], repo: Path | None = None, prefecture: int | None = None
) -> dict[str, str]:
    """Hash the files the run reads, from repo/run layered config (with ${PFLOW_HOME} expanded): the census
    rate and household tables, every non-dot file under inputDir, the rail network file, the bus-stop archives
    of the run's prefectures (and of their neighbours when present) and, when road.time is true, the drm road
    files. A configured census or input folder that is not a folder stops the run, as does a file the trip step
    would stop on."""
    hashes: dict[str, str] = {}
    census_dir: Path | None = None
    census_raw = repo_props.get("v33.census.root") or repo_props.get("legacy.stat.root")
    if census_raw and census_raw.strip():
        census_dir = _resolve_prop_path(census_raw, repo)
        if not census_dir.is_dir():
            raise ValueError(f"Census directory does not exist: {census_dir}")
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

    if input_dir is not None:
        if not input_dir.is_dir():
            raise ValueError(f"Input directory does not exist: {input_dir}")
        # The trip step's network and bus-stop folders are hashed under their own keys (_hash_trip_step_files), only
        # the files it reads; inside inputDir (the default layout) they are left out here, or they would be hashed
        # twice and their input/... keys would hold back --reuse-from (agy review of 17 Dec 2026).
        trip_dirs = [
            d for d in (
                _engine_dir(repo_props, "networkDir", "network", input_dir, repo)[0],
                _engine_dir(repo_props, "busStopDir", "bus_stop", input_dir, repo)[0],
            )
            if d != input_dir
        ]
        for p in sorted(input_dir.rglob("*")):
            if p.is_file() and not p.name.startswith(".") and not any(p.is_relative_to(d) for d in trip_dirs):
                rel = p.relative_to(input_dir).as_posix()
                hashes[f"input/{rel}"] = _sha256_file(p)
        _hash_trip_step_files(repo_props, repo, input_dir, prefecture, hashes, census_dir)
    return dict(sorted(hashes.items()))


def _hash_trip_step_files(
    props: dict[str, str],
    repo: Path | None,
    input_dir: Path,
    prefecture: int | None,
    hashes: dict[str, str],
    census_dir: Path | None = None,
) -> None:
    """Add the network/ and bus_stop/ keys the trip step (TripGenerator.runFullPlain) reads for this run."""
    road_time = _road_time_enabled(props)
    net_dir, net_configured = _engine_dir(props, "networkDir", "network", input_dir, repo)
    bus_dir, bus_configured = _engine_dir(props, "busStopDir", "bus_stop", input_dir, repo)
    # The census is read for the run's prefectures only when a road or bus-stop file has to be pinned.
    homes = _run_home_prefectures(props, prefecture, census_dir) if (road_time or bus_dir.is_dir()) else []
    if not homes and (road_time or bus_dir.is_dir()):
        what = "road and bus-stop inputs" if road_time else "bus-stop inputs"
        raise ValueError(
            f"The {what} cannot be pinned: the run's prefectures are unknown. Give the run's prefecture "
            f"(--prefecture) or a census folder whose household files name the run's municipalities"
        )

    if net_dir.is_dir():
        rail = net_dir / _RAIL_FILE_NAME
        if not rail.is_file():
            raise ValueError(f"Missing rail network file: {rail}")
        hashes[f"network/{_RAIL_FILE_NAME}"] = _sha256_file(rail)
        if road_time:
            road_prefs: dict[str, None] = {}
            for home in homes:
                for code in _road_neighbours(home, props):
                    road_prefs[code] = None
            for code in sorted(road_prefs):
                drm = net_dir / f"drm_{code}.tsv"
                if not drm.is_file():
                    raise ValueError(f"Missing road network file: {drm}")
                hashes[f"network/drm_{code}.tsv"] = _sha256_file(drm)
    elif net_configured or road_time:
        raise ValueError(f"Network directory does not exist: {net_dir}")

    if bus_dir.is_dir():
        for home in homes:
            zip_path = bus_dir / f"P11-22_{home}_GML.zip"
            if not zip_path.is_file():
                raise ValueError(f"Missing bus-stop file: {zip_path}")
            hashes[f"bus_stop/{zip_path.name}"] = _sha256_file(zip_path)
        for home in homes:
            for code in _road_neighbours(home, props):
                zip_path = bus_dir / f"P11-22_{code}_GML.zip"
                if code not in homes and zip_path.is_file():
                    hashes[f"bus_stop/{zip_path.name}"] = _sha256_file(zip_path)
    elif bus_configured:
        raise ValueError(f"Bus-stop directory does not exist: {bus_dir}")


_IO_REPARSE_TAG_MOUNT_POINT = 0xA0000003
_PREF_DIR_RE = re.compile(r"[0-9]{2}")
_POP_CSV_RE = re.compile(r"population_([0-9]{5})\.csv")
_HH_CSV_RE = re.compile(r"households_([0-9]{5})\.csv")
_PERSONS_CSV_RE = re.compile(r"persons_([0-9]{5})\.csv")
_ACT_CSV_RE = re.compile(r"activities_([0-9]{5})\.csv")
_DAYSIN_CSV_RE = re.compile(r"daysin_([0-9]{5})\.csv")

EARLY_STEPS = ("population", "person_facts", "activities")
EARLY_STEP_CLASSES = (
    "pseudo.pre.PopulationGenerator",
    "pseudo.pre.PersonFactsGenerator",
    "pseudo.gen.ActivityGenerator",
)
# A --reuse-from source and the new run may differ only in the settings no step 1-3 class reads: the trip-step
# settings and the release-only settings below (and the run folder, RUN_FOLDER_SETTING_KEYS). Every other
# setting must match.
#
# Settings that only the plain trip step reads. Differences are listed under reused.trip_settings_changed.
# Readers:
#   TripGenerator: busStopDir, networkDir, max.station.search.distance, max.walk.distance;
#   ModeMenu: driving.age, motorbike.age, cycling.age, max.walk.distance, max.bicycle.distance,
#   max.motorbike.distance; DayClock: max.time, min.stay;
#   BusStops: max.busstop.search.distance; RoadRouteIndex: road.time, road.search.distance;
#   RoadNetworks: road.prefs.<pref>; Speed: speed.bus. RailNetwork reads no setting.
# Not listed although the trip step reads them, because steps 1-3 read them too: inputDir, root, run.number,
# numThreads (AbstractActivityGenerator.resolveNumThreads), train.service.start (AbstractActivityGenerator).
TRIP_STEP_ONLY_SETTING_KEYS = frozenset({
    "busStopDir",
    "cycling.age",
    "driving.age",
    "max.bicycle.distance",
    "max.busstop.search.distance",
    "max.motorbike.distance",
    "max.station.search.distance",
    "max.time",
    "max.walk.distance",
    "min.stay",
    "motorbike.age",
    "networkDir",
    "road.search.distance",
    "road.time",
    "speed.bus",
})
TRIP_STEP_ONLY_SETTING_PREFIXES = ("road.prefs.",)
# Settings no engine step acts on, only the release: limit.<reason> and limit_rate.<reason> are read by
# make_tables_release._build_settings into run_facts.limits and run_facts.limit_rates_per_100k, which check 6 of
# check_tables_release holds each municipality's failure counts to;
# zero.transit.reason.<city> is read there into run_facts.zero_transit_reasons, which check 6 holds a city with
# no rail or bus trips to; bound.max_age and bound.max_speed_mps.<mode> are read there into settings.max_age and
# settings.max_speed_mps, which the checker holds a plain release's persons and legs to.
# (ActivityGenerator copies every setting into runProp, but reads runProp only by name, never a limit.* key.) A
# release refused by check 6 can then be redone from a --reuse-from start with other limits (gate 14f9aac,
# finding 1). Differences are not listed under reused: the release records the new run's own limits. Every key of
# the new run is one SETTING_KEY_RE allows (_prepare_pipeline_properties refuses any other first), so a key this
# exempts cannot write any other setting into the new run's pipeline.properties; and the source's file must read
# back as the settings it holds (_validate_and_collect_reuse_from).
RELEASE_ONLY_SETTING_PREFIXES = ("limit.", "limit_rate.", "zero.transit.reason.", "bound.")
# Set by this launcher for each run folder, so it always differs between two run folders.
RUN_FOLDER_SETTING_KEYS = frozenset({"v33.run.dir"})


def _has_setting_prefix(key: str, prefixes: tuple[str, ...]) -> bool:
    return any(key.startswith(prefix) and len(key) > len(prefix) for prefix in prefixes)


def is_trip_step_only_setting(key: str) -> bool:
    """True for a setting only the plain trip step reads (see TRIP_STEP_ONLY_SETTING_KEYS)."""
    return key in TRIP_STEP_ONLY_SETTING_KEYS or _has_setting_prefix(key, TRIP_STEP_ONLY_SETTING_PREFIXES)


def is_release_only_setting(key: str) -> bool:
    """True for a setting no engine step acts on, only the release (see RELEASE_ONLY_SETTING_PREFIXES)."""
    return _has_setting_prefix(key, RELEASE_ONLY_SETTING_PREFIXES)


def _shown_setting_value(key: str, value: str | None) -> str:
    if value is None:
        return "unset"
    if is_credential_key(key):
        return "value withheld"
    cleaned = strip_url_userinfo(value)
    return repr(cleaned) if cleaned is not None else "value withheld"


def _is_link(path: Path) -> bool:
    if os.path.islink(path):
        return True
    isjunction = getattr(os.path, "isjunction", None)
    if isjunction is not None:
        return bool(isjunction(path))
    try:
        return getattr(os.lstat(path), "st_reparse_tag", 0) == _IO_REPARSE_TAG_MOUNT_POINT
    except OSError:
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
        raise ValueError(f"population_seed must be an int, got {population_seed!r}")  # noqa: TRY004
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


def _require_inside_dir(path: Path, root_real: Path, label: str = "run_dir") -> None:
    if _is_link(path):
        raise ValueError(f"Refusing symlink in {label}: {path}")
    resolved = path.resolve()
    try:
        resolved.relative_to(root_real)
    except ValueError:
        raise ValueError(
            f"Refusing path resolving outside {label} ({root_real}): {path} -> {resolved}"
        ) from None


def _check_path_chain_inside_dir(path: Path, root_dir: Path, label: str = "run_dir") -> None:
    root_real = root_dir.resolve()
    rel = path.relative_to(root_dir)
    cur = root_dir
    for part in rel.parts:
        cur = cur / part
        if not cur.exists() and not _is_link(cur):
            return
        _require_inside_dir(cur, root_real, label=label)


def _scan_pref_csv_tree(
    base_dir: Path,
    tree_dir: Path,
    patterns: dict[str, re.Pattern[str]],
    label: str,
) -> tuple[dict[str, set[str]], list[tuple[str, Path]]]:
    _check_path_chain_inside_dir(tree_dir, base_dir, label=label)
    if not tree_dir.exists():
        raise FileNotFoundError(f"Missing expected directory in {label}: {tree_dir}")
    if not tree_dir.is_dir():
        raise ValueError(f"Expected directory in {label}: {tree_dir}")
    base_real = base_dir.resolve()
    _require_inside_dir(tree_dir, base_real, label=label)

    cities_by_kind: dict[str, set[str]] = {k: set() for k in patterns}
    found_files: list[tuple[str, Path]] = []

    for pref_dir in sorted(tree_dir.iterdir(), key=lambda p: p.name):
        _require_inside_dir(pref_dir, base_real, label=label)
        if not pref_dir.is_dir() or not _PREF_DIR_RE.fullmatch(pref_dir.name):
            raise ValueError(f"Unexpected entry in {tree_dir}: {pref_dir}")
        for entry in sorted(pref_dir.iterdir(), key=lambda p: p.name):
            _require_inside_dir(entry, base_real, label=label)
            if not entry.is_file():
                raise ValueError(f"Unexpected non-file entry in {pref_dir}: {entry}")
            matched_kind: str | None = None
            matched_gcode: str | None = None
            for kind, pat in patterns.items():
                m = pat.fullmatch(entry.name)
                if m is not None:
                    matched_kind = kind
                    matched_gcode = m.group(1)
                    break
            if (
                matched_kind is None
                or matched_gcode is None
                or matched_gcode[:2] != pref_dir.name
            ):
                raise ValueError(f"Unexpected file in {pref_dir}: {entry}")
            cities_by_kind[matched_kind].add(matched_gcode)
            found_files.append((entry.relative_to(base_dir).as_posix(), entry))

    found_files.sort(key=lambda item: item[0])
    return cities_by_kind, found_files


_COMMIT_RE = re.compile(r"[0-9a-f]{40}|[0-9a-f]{64}")
CODE_CHANGE_EXCLUDED_PREFIXES = ("src/test/", "src/scripts/")


def _changed_src_files(repo: Path, src_commit: str, cur_commit: str, label: str) -> list[str]:
    """Files under src/ (not src/test/ or src/scripts/) that differ between src_commit and cur_commit.

    Refuses a src_commit that is not a full commit id this repository can resolve.
    """
    resolvable = _COMMIT_RE.fullmatch(src_commit) is not None and subprocess.run(
        ["git", "rev-parse", "--verify", "--quiet", f"{src_commit}^{{commit}}"],
        cwd=repo,
        capture_output=True,
        text=True,
        check=False,
    ).returncode == 0
    if not resolvable:
        raise ValueError(
            f"Refusing --reuse-from: the commit that made the step 1-3 files ({src_commit!r}, "
            f"recorded in {label}) cannot be resolved in this repository ({repo}); "
            f"the current commit is {cur_commit}"
        )
    out = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", "-z", src_commit, cur_commit, "--", "src"],
        cwd=repo,
        capture_output=True,
        text=True,
        check=True,
    ).stdout
    return sorted(
        rel for rel in out.split("\0") if rel and not rel.startswith(CODE_CHANGE_EXCLUDED_PREFIXES)
    )


def _reuse_ignores_input_key(key: str) -> bool:
    return key.startswith(("network/", "bus_stop/")) or key.rsplit("/", 1)[-1].startswith(".")


def _validate_and_collect_reuse_from(
    reuse_from: Path,
    run_dir: Path,
    population_seed: int,
    run_number: int,
    sampling_fraction: float,
    prefecture: int | None,
    current_facts: dict,
    current_inputs: dict[str, str],
    current_props: dict[str, str],
    *,
    repo: Path,
    allow_code_change: bool = False,
) -> tuple[dict, list[tuple[str, bytes, str]], dict]:
    """Validate reuse_from and return (sanitized_source_generating_code, [(rel, bytes, sha256), ...],
    extra 'reused' fields: changed_src_files and trip_settings_changed)."""
    reuse_from = Path(reuse_from)
    if _is_link(reuse_from):
        raise ValueError(f"Refusing symlink at reuse_from: {reuse_from}")
    if _is_link(run_dir):
        raise ValueError(f"Refusing symlink at run_dir: {run_dir}")
    check_not_forbidden_tree(reuse_from, "reuse_from")

    real_run = resolve_real_ancestors(run_dir)
    real_src = resolve_real_ancestors(reuse_from)
    if real_run == real_src or real_src in real_run.parents or real_run in real_src.parents:
        raise ValueError(
            f"reuse_from ({reuse_from}) and run_dir ({run_dir}) must not be equal or overlap"
        )
    if not reuse_from.is_dir():
        raise FileNotFoundError(f"reuse_from directory does not exist: {reuse_from}")
    if run_dir.is_dir() and any(run_dir.iterdir()):
        raise FileExistsError(
            f"{run_dir} is not empty; refusing --reuse-from into a non-empty run directory"
        )

    if current_facts.get("generating_code", {}).get("clean") is not True:
        raise ValueError(
            "Refusing --reuse-from on a dirty working tree; commit or stash changes first"
        )

    src_start_path = reuse_from / START_FILE
    _check_path_chain_inside_dir(src_start_path, reuse_from, label="reuse_from")
    if not src_start_path.is_file():
        raise FileNotFoundError(f"Missing {START_FILE} in reuse_from ({reuse_from})")
    src_facts = json.loads(src_start_path.read_text(encoding="utf-8"))
    if not isinstance(src_facts, dict):
        raise ValueError(f"{src_start_path} must contain a JSON object")  # noqa: TRY004

    src_gen = src_facts.get("generating_code")
    if not isinstance(src_gen, dict):
        raise ValueError(f"{src_start_path} is missing generating_code")  # noqa: TRY004
    if src_gen.get("clean") is not True:
        raise ValueError(
            f"Refusing --reuse-from: {src_start_path} has generating_code.clean != true (dirty source tree)"
        )
    for req_key in ("branch", "commit", "repository"):
        if not isinstance(src_gen.get(req_key), str) or not src_gen[req_key].strip():
            raise ValueError(f"{src_start_path} generating_code is missing {req_key}")

    origin_gen = src_gen
    if "reused" in src_facts:
        verify_reused_files(reuse_from, src_facts)
        chained_gen = src_facts["reused"].get("generating_code")
        if not isinstance(chained_gen, dict) or chained_gen.get("clean") is not True:
            raise ValueError(
                f"Refusing --reuse-from: {src_start_path} reused.generating_code is missing or not clean"
            )
        for req_key in ("branch", "commit", "repository"):
            if not isinstance(chained_gen.get(req_key), str) or not chained_gen[req_key].strip():
                raise ValueError(f"{src_start_path} reused.generating_code is missing {req_key}")
        origin_gen = chained_gen

    src_commit = origin_gen["commit"].strip()
    cur_commit = str(current_facts["generating_code"]["commit"])
    if src_commit == cur_commit:
        changed_src_files: list[str] = []
    else:
        changed_src_files = _changed_src_files(Path(repo), src_commit, cur_commit, str(src_start_path))
        if not allow_code_change:
            listed = ", ".join(changed_src_files) if changed_src_files else "none"
            raise ValueError(
                f"Refusing --reuse-from: the step 1-3 files were made at commit {src_commit} "
                f"but the current commit is {cur_commit} (files under src/ that differ: {listed}); "
                f"pass --allow-code-change to reuse them across the code change"
            )

    src_props_path = reuse_from / PIPELINE_PROPS_FILE
    _check_path_chain_inside_dir(src_props_path, reuse_from, label="reuse_from")
    if not src_props_path.is_file():
        raise FileNotFoundError(f"Missing {PIPELINE_PROPS_FILE} in reuse_from ({reuse_from})")
    rec_props_sha = src_facts.get("pipeline_properties_sha256")
    if not isinstance(rec_props_sha, str) or not rec_props_sha:
        raise ValueError(f"{src_start_path} is missing pipeline_properties_sha256")
    act_props_sha = _sha256_file(src_props_path)
    if act_props_sha != rec_props_sha:
        raise ValueError(
            f"Refusing --reuse-from: {src_props_path} sha256 ({act_props_sha}) "
            f"differs from recorded pipeline_properties_sha256 ({rec_props_sha})"
        )
    src_props = parse_properties_file(src_props_path)
    # The source's file must be exactly what this launcher writes for the settings it parses to, with keys
    # SETTING_KEY_RE allows. A file an older launcher wrote with a raw U+2028 in a value, or a key holding
    # whitespace, parses here as other settings than Java read when it made the step 1-3 files.
    _check_setting_keys(src_props, f"reuse_from {PIPELINE_PROPS_FILE}")
    if _serialize_properties(src_props) != src_props_path.read_bytes():
        raise ValueError(
            f"Refusing --reuse-from: {src_props_path} does not read back as the settings it holds (an unescaped "
            f"line break or character, or a key given twice), so Java may have read other settings from it"
        )

    src_seed = src_facts.get("population_seed")
    if isinstance(src_seed, bool) or not isinstance(src_seed, int) or src_seed != population_seed:
        raise ValueError(
            f"population_seed mismatch: current ({population_seed}) != reuse_from ({src_seed!r})"
        )
    src_rn = src_facts.get("run_number")
    if isinstance(src_rn, bool) or not isinstance(src_rn, int) or src_rn != run_number:
        raise ValueError(
            f"run_number mismatch: current ({run_number}) != reuse_from ({src_rn!r})"
        )
    src_frac = src_facts.get("sampling_fraction")
    if (
        isinstance(src_frac, bool)
        or not isinstance(src_frac, (int, float))
        or not math.isfinite(float(src_frac))
        or abs(float(src_frac) - float(sampling_fraction)) > 1e-12
    ):
        raise ValueError(
            f"sampling_fraction mismatch: current ({sampling_fraction}) != reuse_from ({src_frac!r})"
        )
    src_pref = src_facts.get("prefecture")
    if src_pref != prefecture:
        raise ValueError(
            f"prefecture mismatch: current ({prefecture!r}) != reuse_from ({src_pref!r})"
        )
    if src_facts.get("trip_step") not in ALLOWED_TRIP_STEPS:
        raise ValueError(
            f"Invalid trip_step in {src_start_path}: {src_facts.get('trip_step')!r}"
        )

    trip_settings_changed: list[str] = []
    for key in sorted(set(src_props) | set(current_props)):
        if key in RUN_FOLDER_SETTING_KEYS:
            continue
        s_raw = src_props.get(key)
        c_raw = current_props.get(key)
        s_norm = s_raw.strip() if s_raw is not None else None
        c_norm = c_raw.strip() if c_raw is not None else None
        if s_norm == c_norm:
            continue
        if is_trip_step_only_setting(key):
            trip_settings_changed.append(key)
            continue
        if is_release_only_setting(key):
            continue
        raise ValueError(
            f"Refusing --reuse-from: setting {key} differs between reuse_from "
            f"({_shown_setting_value(key, s_norm)}) and current run ({_shown_setting_value(key, c_norm)}); "
            f"only settings the trip step alone reads and the release-only limit.<reason>, limit_rate.<reason>, "
            f"zero.transit.reason.<city> and bound.* may differ"
        )

    src_inputs = src_facts.get("input_sha256")
    if not isinstance(src_inputs, dict) or not all(
        isinstance(k, str) and isinstance(v, str) for k, v in src_inputs.items()
    ):
        raise ValueError(f"{src_start_path} is missing a valid input_sha256 mapping")
    # Only the trip step reads the network and bus-stop files, and no step reads a dot file (an older record
    # may hold one, such as input/.DS_Store), so a difference in those keys does not make a source unusable.
    cmp_src = {k: v for k, v in src_inputs.items() if not _reuse_ignores_input_key(k)}
    cmp_cur = {k: v for k, v in current_inputs.items() if not _reuse_ignores_input_key(k)}
    if cmp_cur != cmp_src:
        for key in sorted(set(cmp_src) | set(cmp_cur)):
            s_val = cmp_src.get(key)
            c_val = cmp_cur.get(key)
            if s_val != c_val:
                raise ValueError(
                    f"Refusing --reuse-from: input file {key} differs between reuse_from "
                    f"({s_val}) and current run ({c_val})"
                )

    # Steps 1-3 finished in the source: each engine step claims .<step>.started when it starts
    # (RunFolder.claim) and writes its facts or counts file last (checked below). The source records no
    # hashes of its own files unless it was itself made with --reuse-from (reused.files, checked below).
    for step_name, marker_name in (
        ("population", ".population.started"),
        ("person_facts", ".person_facts.started"),
        ("activities", f".activities_{run_number}.started"),
    ):
        marker = reuse_from / marker_name
        _check_path_chain_inside_dir(marker, reuse_from, label="reuse_from")
        if not marker.is_file():
            raise ValueError(
                f"Refusing --reuse-from: {reuse_from} has no {marker_name} file, so step {step_name} "
                f"was not run there by the engine and its files are not taken as that step's output"
            )

    # Each source file is read once: the bytes validated are the bytes hashed and copied.
    read_once: dict[str, bytes] = {}

    def _source_bytes(rel: str, path: Path) -> bytes:
        if rel not in read_once:
            read_once[rel] = path.read_bytes()
        return read_once[rel]

    src_real = reuse_from.resolve()
    pop_map, pop_files = _scan_pref_csv_tree(
        reuse_from, reuse_from / "population", {"pop": _POP_CSV_RE}, "reuse_from"
    )
    pop_cities = pop_map["pop"]
    if not pop_cities:
        raise ValueError(f"No population CSV files found in {reuse_from / 'population'}")

    facts_dir = reuse_from / "facts"
    _check_path_chain_inside_dir(facts_dir, reuse_from, label="reuse_from")
    if not facts_dir.exists():
        raise FileNotFoundError(f"Missing facts directory in reuse_from: {facts_dir}")
    if not facts_dir.is_dir():
        raise ValueError(f"Expected directory at {facts_dir}")
    _require_inside_dir(facts_dir, src_real, label="reuse_from")

    fact_entries: dict[str, Path] = {}
    for entry in sorted(facts_dir.iterdir(), key=lambda p: p.name):
        _require_inside_dir(entry, src_real, label="reuse_from")
        if not entry.is_file():
            raise ValueError(f"Unexpected non-file entry in {facts_dir}: {entry}")
        fact_entries[entry.name] = entry
    for req_fact in ("population_facts.json", "person_facts.json"):
        if req_fact not in fact_entries:
            raise FileNotFoundError(f"Missing facts/{req_fact} in reuse_from ({reuse_from})")
    extra_facts = set(fact_entries) - {"population_facts.json", "person_facts.json"}
    if extra_facts:
        raise ValueError(f"Unexpected file(s) in {facts_dir}: {sorted(extra_facts)}")

    pop_facts = json.loads(
        _source_bytes("facts/population_facts.json", fact_entries["population_facts.json"]).decode("utf-8")
    )
    if not isinstance(pop_facts, dict):
        raise ValueError("facts/population_facts.json must contain a JSON object")  # noqa: TRY004
    pf_pop_seed = pop_facts.get("population_seed")
    if isinstance(pf_pop_seed, bool) or not isinstance(pf_pop_seed, int) or pf_pop_seed != population_seed:
        raise ValueError(
            f"population_seed mismatch in facts/population_facts.json ({pf_pop_seed!r} != {population_seed})"
        )

    person_facts = json.loads(
        _source_bytes("facts/person_facts.json", fact_entries["person_facts.json"]).decode("utf-8")
    )
    if not isinstance(person_facts, dict):
        raise ValueError("facts/person_facts.json must contain a JSON object")  # noqa: TRY004
    pf_seed = person_facts.get("population_seed")
    if isinstance(pf_seed, bool) or not isinstance(pf_seed, int) or pf_seed != population_seed:
        raise ValueError(
            f"population_seed mismatch in facts/person_facts.json ({pf_seed!r} != {population_seed})"
        )
    pf_frac = person_facts.get("sampling_fraction")
    if (
        isinstance(pf_frac, bool)
        or not isinstance(pf_frac, (int, float))
        or abs(float(pf_frac) - float(sampling_fraction)) > 1e-12
    ):
        raise ValueError(
            f"sampling_fraction mismatch in facts/person_facts.json ({pf_frac!r} != {sampling_fraction})"
        )

    hh_map, hh_files = _scan_pref_csv_tree(
        reuse_from, reuse_from / "tables" / "households", {"hh": _HH_CSV_RE}, "reuse_from"
    )
    p_map, p_files = _scan_pref_csv_tree(
        reuse_from, reuse_from / "tables" / "persons", {"persons": _PERSONS_CSV_RE}, "reuse_from"
    )
    hh_cities = hh_map["hh"]
    p_cities = p_map["persons"]
    if not p_cities:
        raise ValueError(f"No persons CSV files found in {reuse_from / 'tables' / 'persons'}")
    if hh_cities != p_cities:
        raise ValueError(
            f"Municipality mismatch between tables/households ({sorted(hh_cities)}) "
            f"and tables/persons ({sorted(p_cities)}) in reuse_from"
        )
    if p_cities != pop_cities:
        raise ValueError(
            f"Municipality mismatch between tables/persons ({sorted(p_cities)}) "
            f"and population/ ({sorted(pop_cities)}) in reuse_from"
        )
    pf_pop_groups = person_facts.get("population")
    if not isinstance(pf_pop_groups, list):
        raise ValueError("facts/person_facts.json field 'population' must be a JSON list")  # noqa: TRY004
    pf_gcodes: set[str] = set()
    for grp in pf_pop_groups:
        if not isinstance(grp, dict) or not isinstance(grp.get("gcode"), str):
            raise ValueError("Invalid group entry in facts/person_facts.json 'population'")  # noqa: TRY004
        pf_gcodes.add(grp["gcode"])
    if not pf_gcodes.issubset(p_cities):
        raise ValueError(
            f"Municipality in facts/person_facts.json missing from tables/persons in reuse_from: "
            f"{sorted(pf_gcodes - p_cities)}"
        )

    target_cities = {
        c for c in p_cities if prefecture is None or int(c[:2]) == prefecture
    }
    if not target_cities:
        raise ValueError(
            f"No persons files in reuse_from match prefecture {prefecture!r}"
        )

    day_dir = reuse_from / "days" / str(run_number)
    act_map, act_files = _scan_pref_csv_tree(
        reuse_from,
        day_dir / "activities",
        {"act": _ACT_CSV_RE, "daysin": _DAYSIN_CSV_RE},
        "reuse_from",
    )
    if act_map["act"] != target_cities or act_map["daysin"] != target_cities:
        raise ValueError(
            f"Activity hand-off municipalities (activities={sorted(act_map['act'])}, "
            f"daysin={sorted(act_map['daysin'])}) do not match target municipalities "
            f"({sorted(target_cities)}) in reuse_from"
        )

    act_counts_path = day_dir / "activity_counts.json"
    _check_path_chain_inside_dir(act_counts_path, reuse_from, label="reuse_from")
    if not act_counts_path.is_file():
        raise FileNotFoundError(f"Missing {act_counts_path} in reuse_from")
    act_counts = json.loads(
        _source_bytes(act_counts_path.relative_to(reuse_from).as_posix(), act_counts_path).decode("utf-8")
    )
    if not isinstance(act_counts, dict):
        raise ValueError(f"{act_counts_path} must contain a JSON object")  # noqa: TRY004
    for city in sorted(target_cities):
        if city not in act_counts or not isinstance(act_counts[city], dict):
            raise ValueError(
                f"Municipality {city} missing or invalid in {act_counts_path}"
            )

    all_paths: list[tuple[str, Path]] = [
        *pop_files,
        ("facts/person_facts.json", fact_entries["person_facts.json"]),
        ("facts/population_facts.json", fact_entries["population_facts.json"]),
        *hh_files,
        *p_files,
        *act_files,
        (act_counts_path.relative_to(reuse_from).as_posix(), act_counts_path),
    ]
    all_paths.sort(key=lambda item: item[0])

    payloads: list[tuple[str, bytes, str]] = []
    for rel, src_file in all_paths:
        data = _source_bytes(rel, src_file)
        sha = hashlib.sha256(data).hexdigest()
        payloads.append((rel, data, sha))

    if "reused" in src_facts:
        # A source made with --reuse-from recorded the hashes of what it copied: the bytes copied now must
        # match them (verify_reused_files above read the files separately).
        recorded = src_facts["reused"]["files"]
        copied = {rel: sha for rel, _, sha in payloads}
        for rel in sorted(set(recorded) | set(copied)):
            if recorded.get(rel) != copied.get(rel):
                raise ValueError(
                    f"Refusing --reuse-from: {rel} in reuse_from ({reuse_from}) has sha256 "
                    f"{copied.get(rel)}, but {src_start_path} recorded {recorded.get(rel)}"
                )

    cleaned_src_repo = strip_url_userinfo(
        str(origin_gen["repository"]),
        allow_schemeless=True,
    )
    src_gen_clean = {
        "branch": origin_gen["branch"],
        "clean": True,
        "commit": origin_gen["commit"],
        "repository": cleaned_src_repo if cleaned_src_repo is not None else src_real.name,
    }
    return src_gen_clean, payloads, {
        "changed_src_files": changed_src_files,
        "trip_settings_changed": trip_settings_changed,
    }


def verify_reused_files(run_dir: Path, start_facts: dict | None = None) -> None:
    """Verify every file recorded in start_facts['reused']['files'] is intact and link-free."""
    run_dir = Path(run_dir)
    if _is_link(run_dir):
        raise ValueError(f"Refusing symlink at run_dir: {run_dir}")
    if start_facts is None:
        start_path = run_dir / START_FILE
        _check_path_chain_inside_dir(start_path, run_dir, label="run_dir")
        start_facts = json.loads(start_path.read_text(encoding="utf-8"))
    if not isinstance(start_facts, dict) or "reused" not in start_facts:
        return

    reused = start_facts["reused"]
    if not isinstance(reused, dict):
        raise ValueError(f"{START_FILE} field 'reused' must be a JSON object")  # noqa: TRY004
    src_gen = reused.get("generating_code")
    if not isinstance(src_gen, dict) or src_gen.get("clean") is not True:
        raise ValueError(f"{START_FILE} field 'reused.generating_code' is missing or not clean")
    recorded_files = reused.get("files")
    if (
        not isinstance(recorded_files, dict)
        or not recorded_files
        or not all(isinstance(k, str) and isinstance(v, str) for k, v in recorded_files.items())
    ):
        raise ValueError(f"{START_FILE} field 'reused.files' must be a non-empty string map")

    for rel, expected_sha in sorted(recorded_files.items()):
        p = Path(rel)
        if p.is_absolute() or ".." in p.parts:
            raise ValueError(f"Invalid relative path in reused.files: {rel!r}")
        target = run_dir / p
        _check_path_chain_inside_dir(target, run_dir, label="run_dir")
        if not target.is_file():
            raise FileNotFoundError(f"Reused file missing in {run_dir}: {rel}")
        actual_sha = _sha256_file(target)
        if actual_sha != expected_sha:
            raise ValueError(
                f"Reused file {rel} changed after start: "
                f"sha256 ({actual_sha}) differs from start ({expected_sha})"
            )

    run_number = int(start_facts["run_number"])
    _, pop_files = _scan_pref_csv_tree(
        run_dir, run_dir / "population", {"pop": _POP_CSV_RE}, "run_dir"
    )
    _, hh_files = _scan_pref_csv_tree(
        run_dir, run_dir / "tables" / "households", {"hh": _HH_CSV_RE}, "run_dir"
    )
    _, p_files = _scan_pref_csv_tree(
        run_dir, run_dir / "tables" / "persons", {"persons": _PERSONS_CSV_RE}, "run_dir"
    )
    _, act_files = _scan_pref_csv_tree(
        run_dir,
        run_dir / "days" / str(run_number) / "activities",
        {"act": _ACT_CSV_RE, "daysin": _DAYSIN_CSV_RE},
        "run_dir",
    )
    facts_dir = run_dir / "facts"
    _check_path_chain_inside_dir(facts_dir, run_dir, label="run_dir")
    run_real = run_dir.resolve()
    on_disk_rels = {
        rel
        for rel, _ in (*pop_files, *hh_files, *p_files, *act_files)
    }
    for entry in sorted(facts_dir.iterdir(), key=lambda item: item.name):
        _require_inside_dir(entry, run_real, label="run_dir")
        on_disk_rels.add(entry.relative_to(run_dir).as_posix())
    act_counts_rel = f"days/{run_number}/activity_counts.json"
    if (run_dir / act_counts_rel).exists() or _is_link(run_dir / act_counts_rel):
        _check_path_chain_inside_dir(run_dir / act_counts_rel, run_dir, label="run_dir")
        on_disk_rels.add(act_counts_rel)

    unexpected = sorted(on_disk_rels - set(recorded_files))
    if unexpected:
        raise ValueError(
            f"Unexpected unrecorded file(s) in reused step 1-3 directories: {unexpected}"
        )


def _mkdirs_recorded(root: Path, target: Path, written: list[Path]) -> None:
    """Create target and its missing parents below root, appending each folder created to written."""
    cur = root
    for part in target.relative_to(root).parts:
        cur = cur / part
        if not cur.is_dir():
            cur.mkdir()
            written.append(cur)


def _remove_written(written: list[Path]) -> None:
    """Remove, newest first, the files and folders a failed start created; warn about any left behind."""
    for path in reversed(written):
        try:
            if path.is_dir() and not path.is_symlink():
                path.rmdir()
            elif os.path.lexists(path):
                path.unlink()
        except OSError as exc:
            print(
                f"warning: could not remove {path} after a failed start: {exc}; "
                f"delete it by hand before re-running",
                file=sys.stderr,
            )


def _start_impl(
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
    reuse_from: Path | None = None,
    classpath: str | None = None,
    java_bin: str | None = None,
    allow_code_change: bool = False,
) -> dict:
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
    resolved_cp = resolve_classpath(repo, classpath)
    facts = _build_start_facts(
        repo,
        population_seed,
        run_number,
        sampling_fraction,
        trip_step,
        prefecture,
        java_bin=java_bin,
    )
    facts["classpath_jars"] = fingerprint_classpath_jars(resolved_cp)
    props_bytes = _serialize_properties(merged_props)
    input_sha256 = collect_input_hashes(merged_props, repo=repo, prefecture=prefecture)

    reuse_payloads: list[tuple[str, bytes, str]] = []
    if reuse_from is not None:
        src_gen_clean, reuse_payloads, reuse_extra = _validate_and_collect_reuse_from(
            reuse_from,
            run_dir,
            population_seed,
            run_number,
            sampling_fraction,
            prefecture,
            facts,
            input_sha256,
            merged_props,
            repo=repo,
            allow_code_change=allow_code_change,
        )
        facts["reused"] = {
            "files": {rel: sha for rel, _, sha in reuse_payloads},
            "generating_code": src_gen_clean,
            **reuse_extra,
        }

    created_run_dir = not run_dir.exists()
    completed = False
    # Files and folders this attempt creates inside run_dir, in creation order, so that a failure
    # removes them (and only them) when run_dir existed before.
    written: list[Path] = []
    run_dir.mkdir(parents=True, exist_ok=True)
    try:
        for rel, content, _ in reuse_payloads:
            dst_file = run_dir / Path(rel)
            _mkdirs_recorded(run_dir, dst_file.parent, written)
            with open(dst_file, "xb") as out_f:
                written.append(dst_file)
                out_f.write(content)
        if reuse_from is not None:
            for marker_name in (
                ".population.started",
                ".person_facts.started",
                f".activities_{run_number}.started",
            ):
                with open(run_dir / marker_name, "xb"):
                    written.append(run_dir / marker_name)
        try:
            facts["pipeline_properties_sha256"] = _write_private_exclusive(props_path, props_bytes)
        except FileExistsError:
            raise
        except BaseException:
            written.append(props_path)  # created by O_EXCL before the write failed (if it exists)
            raise
        written.append(props_path)
        facts["input_sha256"] = input_sha256
        with open(start_path, "x", encoding="utf-8", newline="") as f:
            written.append(start_path)
            f.write(json.dumps(facts, indent=2, sort_keys=True) + "\n")
        completed = True
        if reuse_from is not None and facts["reused"]["generating_code"]["commit"] != facts[
            "generating_code"
        ]["commit"]:
            changed = facts["reused"]["changed_src_files"]
            print(
                f"note: --allow-code-change: reusing step 1-3 files made at commit "
                f"{facts['reused']['generating_code']['commit']} at commit "
                f"{facts['generating_code']['commit']}; files under src/ that differ "
                f"({len(changed)}): {', '.join(changed) if changed else 'none'}",
                file=sys.stderr,
            )
        return facts
    finally:
        if not completed and created_run_dir and run_dir.exists():
            shutil.rmtree(run_dir, ignore_errors=True)
        elif not completed:
            _remove_written(written)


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
    reuse_from: Path | None = None,
    classpath: str | None = None,
    allow_code_change: bool = False,
) -> dict:
    """Validate run_dir and repo, write pipeline.properties and run_facts.start.json, and return its dict."""
    return _start_impl(
        run_dir,
        repo,
        population_seed,
        run_number,
        sampling_fraction,
        trip_step,
        prefecture,
        base_config=base_config,
        overrides=overrides,
        reuse_from=reuse_from,
        classpath=classpath,
        allow_code_change=allow_code_change,
    )


def parse_properties_file(path: Path) -> dict[str, str]:
    """Read a Java .properties file (UTF-8) into an ordered dict of key -> value."""
    props: dict[str, str] = {}
    text = path.read_text(encoding="utf-8")
    logical_lines: list[str] = []
    buf = ""
    for raw in text.splitlines():
        stripped = raw.lstrip()
        if not buf and (not stripped or stripped.startswith(("#", "!"))):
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
        if not s or s.startswith(("#", "!")):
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


# Characters str.splitlines() ends a line at besides \n and \r. parse_properties_file (which the release reads
# pipeline.properties with) splits the file at them and Java does not, so a value holding one is written as
# \uXXXX, which both read back as the character. A leading space is written as "\ ", as Java's Properties.store
# writes it: both readers skip whitespace before a value, so " 5" would otherwise read back as "5".
_OTHER_LINE_BOUNDARIES = "\x0b\x0c\x1c\x1d\x1e\x85\u2028\u2029"


def _escape_prop_val(val: str) -> str:
    out = (
        val.replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
    )
    for ch in _OTHER_LINE_BOUNDARIES:
        out = out.replace(ch, f"\\u{ord(ch):04x}")
    if out.startswith(" "):
        out = "\\" + out
    return out


# A key is written to pipeline.properties as it is, so it must read back as itself in Java's Properties.load and
# in parse_properties_file: letters, digits, '.', '_', '-' and '/' only, as every key in config.properties is
# ('/' because a per-table-set key ends in the table set's name, such as markov/tokyo2018). A key
# that decodes to a line break, a separator, whitespace or a backslash would be written as other settings than
# the ones compared and recorded: limit.no_destination\=5\nschool.max.distance=3000 is one exempt limit.* key
# to the --reuse-from comparison and two lines in the file (Codex review of PR #46).
SETTING_KEY_RE = re.compile(r"[A-Za-z0-9._/-]+")


def _check_setting_keys(props: dict[str, str], layer: str) -> None:
    for key in props:
        if not SETTING_KEY_RE.fullmatch(key):
            raise ValueError(
                f"Refusing setting key {key!r} from {layer}: a key may hold only letters, digits, '.', '_', '-' and '/'"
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
        _check_setting_keys(config_props, config_label)
        _check_path_settings(config_props, repo=repo, layer=config_label)
        config_layer = (config_label, config_props)
    if overrides:
        _check_setting_keys(overrides, "--set")
        _check_path_settings(overrides, repo=repo, layer="--set")

    if layered_props is not None:
        _check_setting_keys(layered_props, "layered properties")
        _check_path_settings(layered_props, repo=repo, layer="layered properties")
        merged = dict(layered_props)
    else:
        layers: list[tuple[str, dict[str, str]]] = []
        if repo is not None:
            repo_layers = load_property_layers(repo, prefecture=prefecture)
            for layer_label, layer_props in repo_layers:
                _check_setting_keys(layer_props, layer_label)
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


def parse_steps(
    raw_steps: str | None,
    trip_step: str,
    *,
    reuse: bool = False,
) -> tuple[str, ...]:
    if trip_step not in ALLOWED_TRIP_STEPS:
        raise ValueError(f"trip_step must be one of {ALLOWED_TRIP_STEPS}, got {trip_step!r}")
    if raw_steps is None:
        return (trip_step,) if reuse else (*EARLY_STEPS, trip_step)

    tokens = [tok.strip() for tok in raw_steps.split(",")]
    if not tokens or any(not tok for tok in tokens):
        raise ValueError(f"--steps expects comma-separated step names, got {raw_steps!r}")

    allowed = {*EARLY_STEPS, *ALLOWED_TRIP_STEPS, "trip"}
    normalized: list[str] = []
    for tok in tokens:
        if tok not in allowed:
            raise ValueError(f"Unknown step {tok!r} in --steps; expected {sorted(allowed)}")
        step = trip_step if tok == "trip" else tok
        if step in ALLOWED_TRIP_STEPS and step != trip_step:
            raise ValueError(
                f"Step {step!r} in --steps conflicts with --trip-step {trip_step!r}"
            )
        if step in normalized:
            raise ValueError(f"Duplicate step {step!r} in --steps")
        normalized.append(step)

    if reuse:
        forbidden = [s for s in normalized if s in EARLY_STEPS]
        if forbidden:
            raise ValueError(
                f"--reuse-from cannot run step(s) {forbidden}: "
                f"steps 1-3 are reused from the source run folder"
            )
    return tuple(normalized)


def build_commands(
    java_bin: str,
    classpath: str,
    config_file: Path,
    trip_step: str,
    prefecture: int | None = None,
    *,
    reuse: bool = False,
    steps: tuple[str, ...] | list[str] | None = None,
) -> list[list[str]]:
    cfg_arg = f"-Dconfig.file={Path(config_file).resolve().as_posix()}"
    pref_args = [str(prefecture)] if prefecture is not None else []
    trip_class = (
        "pseudo.gen.TripGenerator"
        if trip_step == "plain"
        else "pseudo.gen.TripGenerator_WebAPI_refactor"
    )
    active_steps = (
        tuple(steps)
        if steps is not None
        else ((trip_step,) if reuse else (*EARLY_STEPS, trip_step))
    )
    if reuse:
        forbidden = [s for s in active_steps if s in EARLY_STEPS]
        if forbidden:
            raise ValueError(
                f"reuse cannot build command(s) for step(s) {forbidden}: "
                f"steps 1-3 are reused from the source run folder"
            )
    step_cmd_map: dict[str, list[str]] = {
        "population": [java_bin, cfg_arg, "-cp", classpath, "pseudo.pre.PopulationGenerator"],
        "person_facts": [
            java_bin,
            cfg_arg,
            "-cp",
            classpath,
            "pseudo.pre.PersonFactsGenerator",
            *pref_args,
        ],
        "activities": [
            java_bin,
            cfg_arg,
            "-cp",
            classpath,
            "pseudo.gen.ActivityGenerator",
            *pref_args,
        ],
        trip_step: [java_bin, cfg_arg, "-cp", classpath, trip_class, *pref_args],
    }
    cmds: list[list[str]] = []
    for step in active_steps:
        if step not in step_cmd_map:
            raise ValueError(f"Invalid step {step!r} for trip_step={trip_step!r}")
        cmds.append(step_cmd_map[step])
    return cmds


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


def run_steps(
    run_dir: Path,
    repo: Path,
    cmds: list[list[str]],
    *,
    classpath: str,
    start_facts: dict | None = None,
) -> int:
    """Execute Java step commands in order, verifying provenance and reused files before each step."""
    run_dir = Path(run_dir)
    repo = Path(repo)
    props_path = run_dir / PIPELINE_PROPS_FILE
    if start_facts is None:
        start_path = run_dir / START_FILE
        _check_path_chain_inside_dir(start_path, run_dir, label="run_dir")
        start_facts = json.loads(start_path.read_text(encoding="utf-8"))

    if "reused" in start_facts:
        for cmd in cmds:
            early_cls = next((arg for arg in cmd if arg in EARLY_STEP_CLASSES), None)
            if early_cls is not None:
                raise ValueError(
                    f"Refusing to run {early_cls} on a reused run folder ({run_dir}); "
                    f"steps 1-3 would overwrite copied hand-off files"
                )

    expected_classes = start_facts["classes_sha256"]
    expected_props_sha = start_facts["pipeline_properties_sha256"]
    expected_jars = start_facts.get("classpath_jars")
    if not isinstance(expected_jars, list) or not all(
        isinstance(item, dict)
        and isinstance(item.get("name"), str)
        and isinstance(item.get("sha256"), str)
        for item in expected_jars
    ):
        raise ValueError(f"{START_FILE} is missing a valid classpath_jars list")

    for cmd in cmds:
        step_name = next(
            (arg for arg in cmd if arg.startswith("pseudo.")),
            cmd[4] if len(cmd) > 4 else shlex.join(cmd),
        )
        try:
            current_classes = fingerprint_classes(repo)
        except (ValueError, OSError) as exc:
            raise ValueError(f"before step {step_name}: {exc}") from exc
        if current_classes != expected_classes:
            raise ValueError(
                f"target/classes changed before step {step_name}: "
                f"fingerprint ({current_classes}) differs from start ({expected_classes})"
            )
        try:
            _verify_pipeline_properties_unchanged(props_path, expected_props_sha)
        except (ValueError, OSError) as exc:
            raise ValueError(f"before step {step_name}: {exc}") from exc
        try:
            current_jars = fingerprint_classpath_jars(classpath)
        except (ValueError, OSError) as exc:
            raise ValueError(f"before step {step_name}: {exc}") from exc
        if current_jars != expected_jars:
            detail = _describe_classpath_jars_diff(expected_jars, current_jars)
            raise ValueError(
                f"classpath jars changed before step {step_name}: {detail}"
            )
        if "reused" in start_facts:
            try:
                verify_reused_files(run_dir, start_facts)
            except (ValueError, OSError) as exc:
                raise ValueError(f"before step {step_name}: {exc}") from exc
        res = _run_java_step(cmd, repo)
        if res.returncode != 0:
            return res.returncode
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Start a PPFLOW V3.3 run folder and print (or --run execute) the steps."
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
        "--reuse-from",
        type=Path,
        default=None,
        help=(
            "existing V3.3 run folder whose step 1-3 outputs are copied and reused; its settings must match "
            "this run's, except those only the trip step reads and the release-only limit.<reason>, "
            "limit_rate.<reason>, zero.transit.reason.<city> and bound.*"
        ),
    )
    parser.add_argument(
        "--allow-code-change",
        action="store_true",
        help=(
            "with --reuse-from, allow the step 1-3 files to come from another commit; "
            "the files under src/ that differ are recorded under reused.changed_src_files"
        ),
    )
    parser.add_argument(
        "--steps",
        type=str,
        default=None,
        help="optional comma-separated steps (defaults to trip_step alone with --reuse-from, else all 4)",
    )
    parser.add_argument(
        "--run",
        action="store_true",
        help="execute the selected Java steps in order after writing run_facts.start.json",
    )
    args = parser.parse_args(argv)

    try:
        overrides = _parse_set_pairs(args.overrides)
        reuse = args.reuse_from is not None
        active_steps = parse_steps(args.steps, args.trip_step, reuse=reuse)
        run_dir = Path(args.run_dir)
        repo = Path(args.repo)
        props_path = run_dir / PIPELINE_PROPS_FILE

        # Validate --config / --set / repo config layers and run_dir before resolving classpath.
        _validate_start_args(
            args.population_seed,
            args.run_number,
            args.sampling_fraction,
            args.trip_step,
            args.prefecture,
        )
        check_not_forbidden_tree(run_dir, "run_dir")
        _prepare_pipeline_properties(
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
        facts = _start_impl(
            run_dir,
            repo,
            args.population_seed,
            args.run_number,
            args.sampling_fraction,
            args.trip_step,
            args.prefecture,
            base_config=args.config,
            overrides=overrides,
            reuse_from=args.reuse_from,
            classpath=classpath,
            java_bin=java_bin,
            allow_code_change=args.allow_code_change,
        )
        cmds = build_commands(
            java_bin,
            classpath,
            props_path,
            args.trip_step,
            args.prefecture,
            reuse=reuse,
            steps=active_steps,
        )
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    for cmd in cmds:
        print(shlex.join(cmd))

    if args.run:
        try:
            return run_steps(
                run_dir,
                repo,
                cmds,
                classpath=classpath,
                start_facts=facts,
            )
        except (ValueError, OSError) as exc:
            print(f"error: {exc}", file=sys.stderr)
            return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
