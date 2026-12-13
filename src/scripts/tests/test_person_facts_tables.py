from __future__ import annotations

import csv
import json
import re
import shutil
from pathlib import Path

import check_tables_release as chk
import make_tables_example as ex
from tables_schema import LAYOUT, load_schema

REPO_ROOT = Path(__file__).resolve().parents[3]
EXPECTED_DIR = REPO_ROOT / "src" / "test" / "resources" / "fixture_v33_expected"
BUNDLED_DIR = REPO_ROOT / "src" / "scripts" / LAYOUT
DISCLOSURES_FILE = REPO_ROOT / "src" / "main" / "resources" / "v33_disclosures.json"


def _write_header_only(release_dir: Path, table: str, city: str, columns: list[dict]) -> None:
    out = release_dir / table / city[:2] / f"{table}_{city}.csv"
    out.parent.mkdir(parents=True, exist_ok=True)
    header = ",".join(col["name"] for col in columns) + "\n"
    out.write_bytes(header.encode("utf-8"))


def test_person_facts_tables_pass_checks_1_2_7(tmp_path: Path) -> None:
    tables_src = EXPECTED_DIR / "tables"
    person_facts_src = EXPECTED_DIR / "person_facts.json"
    assert tables_src.is_dir(), f"missing committed expected tables folder: {tables_src}"
    assert person_facts_src.is_file(), f"missing committed person_facts.json: {person_facts_src}"

    person_facts = json.loads(person_facts_src.read_text(encoding="utf-8"))
    disclosures = json.loads(DISCLOSURES_FILE.read_text(encoding="utf-8"))
    assert isinstance(disclosures, list) and any(d.get("pr") == "S2b" for d in disclosures)

    release_dir = tmp_path / "v3.3-plain-20261207-fixture-s50"
    release_dir.mkdir(parents=True)

    for table in ("households", "persons"):
        shutil.copytree(tables_src / table, release_dir / table)

    schema_tables = load_schema("engine")["tables"]
    cities = sorted({entry["gcode"] for entry in person_facts["population"]})
    assert cities == ["13101", "13102"]

    for city in cities:
        for empty_table in ("days", "stays", "trips", "legs"):
            _write_header_only(release_dir, empty_table, city, schema_tables[empty_table]["columns"])

    run_facts = {
        "layout": LAYOUT,
        "cities_expected": cities,
        "trip_step": "plain",
        "population_seed": person_facts["population_seed"],
        "run_number": 1,
        "sampling_fraction": person_facts["sampling_fraction"],
        "settings": {
            "max_time_s": 108000,
            "driving_age": 18,
            "motorbike_age": 16,
            "cycling_age": 6,
            "max_walk_m": 3000.0,
            "train_service_start_s": 18000,
            "road_routes_used": False,
        },
        "population": person_facts["population"],
        "limits": {},
        "counts": {city: {"failures": {}} for city in cities},
        "zero_transit_reasons": {},
        "disclosures": disclosures,
    }
    ex.write_run_facts(release_dir, run_facts)
    shutil.copyfile(BUNDLED_DIR / "schema.engine.json", release_dir / "schema.json")
    shutil.copyfile(BUNDLED_DIR / "codes.json", release_dir / "codes.json")
    ex.write_manifest(release_dir)

    findings = chk.check_release(release_dir, "engine")

    check_1_findings = [f for f in findings if f.check == "1"]
    check_7_findings = [f for f in findings if f.check == "7"]
    check_2_hh_person_findings = [
        f for f in findings if f.check == "2" and f.table in ("households", "persons")
    ]

    assert check_1_findings == []
    assert check_7_findings == []
    assert check_2_hh_person_findings == []


def test_person_facts_persons_anchor_gcode_column() -> None:
    tables_src = EXPECTED_DIR / "tables"
    person_facts = json.loads((EXPECTED_DIR / "person_facts.json").read_text(encoding="utf-8"))
    cities = sorted({entry["gcode"] for entry in person_facts["population"]})
    assert cities == ["13101", "13102"]

    disclosures = json.loads(DISCLOSURES_FILE.read_text(encoding="utf-8"))
    assert any(d.get("pr") == "S2-fix" and "anchor_gcode" in d.get("what", "") for d in disclosures)

    saw_out_of_home_work = False
    saw_work_at_home = False
    saw_school = False
    saw_empty = False

    for city in cities:
        hh_path = tables_src / "households" / city[:2] / f"households_{city}.csv"
        with open(hh_path, newline="", encoding="utf-8") as hf:
            homes = {row["household_id"]: (row["home_lon"], row["home_lat"]) for row in csv.DictReader(hf)}

        persons_path = tables_src / "persons" / city[:2] / f"persons_{city}.csv"
        with open(persons_path, newline="", encoding="utf-8") as pf:
            reader = csv.DictReader(pf)
            header = reader.fieldnames
            assert header is not None
            idx = header.index("anchor_gcode")
            assert header[idx - 1] == "anchor_lat"
            assert header[idx + 1] == "weight"

            for row in reader:
                anchor_type = row["anchor_type"]
                anchor_gcode = row["anchor_gcode"]
                if anchor_type == "":
                    assert anchor_gcode == ""
                    assert row["anchor_lon"] == "" and row["anchor_lat"] == ""
                    saw_empty = True
                else:
                    assert re.fullmatch(r"[0-9]{5}", anchor_gcode)
                    assert anchor_gcode in set(cities)
                    if anchor_type == "work":
                        if (row["anchor_lon"], row["anchor_lat"]) == homes[row["household_id"]]:
                            assert anchor_gcode == row["gcode"]
                            saw_work_at_home = True
                        else:
                            saw_out_of_home_work = True
                    elif anchor_type == "school":
                        saw_school = True

    assert saw_out_of_home_work
    assert saw_work_at_home
    assert saw_school
    assert saw_empty
