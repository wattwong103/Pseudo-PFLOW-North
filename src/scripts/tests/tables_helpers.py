"""Helpers for tests of ppflow_tables_v1 releases: build the example, change it, keep its manifest true.

Every helper that changes a release rewrites MANIFEST.sha256 afterwards, so a test sees only the change
it made and not a stale manifest.
"""
import csv
import json
from pathlib import Path

import make_tables_example as ex
from tables_schema import TABLES, load_schema

# The five persons of the example (city 13101): see make_tables_example.py.
A = 13101000000101  # at home all day
B = 13101000000201  # train to the office and back, three legs each way
C = 13101000000301  # car as driver; office and business at one point
D = 13101000000401  # bicycle; last trip arrives after midnight
E = 13101000000501  # child: walk to school, car passenger home

_RUN_FACTS = "run_facts.json"


def build_example(tmp_path) -> Path:
    """Write the plain-step example release under tmp_path and return its folder."""
    return ex.write_example(Path(tmp_path))


def _table_file(release_dir: Path, table: str, city: str) -> Path:
    return Path(release_dir) / table / city[:2] / f"{table}_{city}.csv"


def _read(path: Path):
    with open(path, newline="", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        return reader.fieldnames, list(reader)


def _write(path: Path, header: list, rows: list) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=header, lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def _read_facts(release_dir: Path) -> dict:
    with open(Path(release_dir) / _RUN_FACTS, encoding="utf-8") as f:
        return json.load(f)


def mutate(release_dir: Path, table: str, city: str, edit) -> None:
    """Rewrite one table file with edit(rows), rows being dicts of text in file order."""
    path = _table_file(release_dir, table, city)
    header, rows = _read(path)
    _write(path, header, edit(rows))
    ex.write_manifest(release_dir)


def edit_facts(release_dir: Path, edit) -> None:
    """Change run_facts.json in place with edit(facts)."""
    facts = _read_facts(release_dir)
    edit(facts)
    ex.write_run_facts(Path(release_dir), facts)
    ex.write_manifest(release_dir)


def drop_persons(release_dir: Path, ids) -> None:
    """Remove these persons and all their rows; remove households left with no person; lower their
    groups in run_facts.json's population by 2 persons and 1 kept each (a group left with none is removed)."""
    release_dir = Path(release_dir)
    dropped = {str(pid) for pid in ids}
    groups, emptied = [], set()
    for path in sorted((release_dir / "persons").glob("*/persons_*.csv")):
        for row in _read(path)[1]:
            if row["person_id"] in dropped:
                groups.append((row["gcode"], int(row["labor"])))
                emptied.add(row["household_id"])
    for table in TABLES:
        if table == "households":
            continue
        for path in sorted((release_dir / table).glob(f"*/{table}_*.csv")):
            header, rows = _read(path)
            _write(path, header, [row for row in rows if row["person_id"] not in dropped])
    for path in sorted((release_dir / "households").glob("*/households_*.csv")):
        city = path.stem.split("_", 1)[1]
        persons = _table_file(release_dir, "persons", city)
        listed = {row["household_id"] for row in _read(persons)[1]} if persons.exists() else set()
        header, rows = _read(path)
        emptied_here = emptied - listed
        _write(path, header, [row for row in rows if row["household_id"] not in emptied_here])
    facts = _read_facts(release_dir)
    for gcode, labor in groups:
        for entry in facts["population"]:
            if entry["gcode"] == gcode and entry["labor"] == labor:
                entry["population"] -= 2
                entry["kept"] -= 1
    facts["population"] = [entry for entry in facts["population"] if entry["kept"] > 0]
    ex.write_run_facts(release_dir, facts)
    ex.write_manifest(release_dir)


def make_routed(release_dir: Path, offers_rows=()) -> None:
    """Make the release a routed-step one: trip_step "routed" and offers/13/offers_13101.csv holding
    offers_rows (dicts by column name), or a header alone if none."""
    release_dir = Path(release_dir)
    facts = _read_facts(release_dir)
    facts["trip_step"] = "routed"
    ex.write_run_facts(release_dir, facts)
    header = [c["name"] for c in load_schema("engine")["tables"]["offers"]["columns"]]
    _write(_table_file(release_dir, "offers", ex.CITY), header, list(offers_rows))
    ex.write_manifest(release_dir)
