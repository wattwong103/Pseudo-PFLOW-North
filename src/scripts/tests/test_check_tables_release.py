import check_tables_release as chk
from tables_helpers import build_example, mutate, A, B, C

def checks(release, profile="engine", **kw):
    return sorted({f.check for f in chk.check_release(release, profile, **kw)})

def only(pid, **change):
    return lambda rows: [dict(x, **change) if x["person_id"] == str(pid) else x for x in rows]

def test_the_example_passes(tmp_path):
    assert chk.check_release(build_example(tmp_path), "engine") == []

def test_edited_schema_in_the_release_is_check_1(tmp_path):
    r = build_example(tmp_path)
    p = r / "schema.json"; p.write_text(p.read_text().replace('"nullable": false', '"nullable": true', 1))
    assert "1" in checks(r)

def test_crlf_is_check_1_and_says_so(tmp_path):
    r = build_example(tmp_path)
    f = r / "stays" / "13" / "stays_13101.csv"; f.write_bytes(f.read_bytes().replace(b"\n", b"\r\n"))
    found = [x for x in chk.check_release(r, "engine") if x.check == "1" and x.table == "stays"]
    assert found and "line end" in found[0].message

def test_byte_order_mark_is_check_1_and_says_so(tmp_path):
    r = build_example(tmp_path)
    f = r / "days" / "13" / "days_13101.csv"; f.write_bytes(b"\xef\xbb\xbf" + f.read_bytes())
    found = [x for x in chk.check_release(r, "engine") if x.check == "1" and x.table == "days"]
    assert found and "byte-order mark" in found[0].message

def test_unknown_purpose_code_is_check_1(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "stays", "13101", lambda rows: [dict(x, purpose="999") if x["purpose"] == "500" else x for x in rows])
    assert "1" in checks(r)

def test_float_in_an_int_column_is_check_1(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", "13101", lambda rows: [dict(x, dep_s=x["dep_s"] + ".0") for x in rows])
    assert "1" in checks(r)

def test_file_missing_from_manifest_is_check_1(tmp_path):
    r = build_example(tmp_path)
    (r / "stays" / "13" / "stays_13102.csv").write_text("person_id,seq,purpose,lon,lat,place_kind,place_fallback,start_s,end_s\n")
    assert "1" in checks(r)

def test_rows_out_of_key_order_are_check_1(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "days", "13101", lambda rows: rows[::-1])
    assert checks(r) == ["1"]

def test_person_id_at_or_above_2_to_53_is_check_1(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "days", "13101", lambda rows: rows[:-1] + [dict(rows[-1], person_id=str(2 ** 53))])
    assert "1" in checks(r)

def test_person_without_a_days_row_is_check_2(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "days", "13101", lambda rows: rows[1:])
    assert checks(r) == ["2"]

def test_leg_of_a_missing_trip_is_check_2(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "legs", "13101", lambda rows: [
        dict(x, trip_seq="9") if x["person_id"] == str(B) and x["trip_seq"] == "2" else x for x in rows])
    assert "2" in checks(r)

def test_household_without_a_listed_person_is_check_2(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "households", "13101", lambda rows: rows + [dict(rows[-1], household_id="13101_6")])
    assert checks(r) == ["2"]

def test_more_car_holders_listed_than_car_members_is_check_2(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "households", "13101", lambda rows: [dict(x, car_members="0") if x["household_id"] == "13101_3" else x for x in rows])
    assert checks(r) == ["2"]

def test_age_class_must_be_the_class_of_the_age(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "persons", "13101", only(C, age_class="35"))
    assert "1" in checks(r)

def test_first_stay_away_from_home_is_check_3(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "stays", "13101", only(A, lon="139.7000000"))
    assert "3" in checks(r)


# ---- fix round 1 (review of 666659c): added tests; the brief's tests above stay as they are ----------------

import os
import stat

import pytest

import make_tables_example as ex
from tables_helpers import make_routed


def check_1(release, table=None, city=None, key=None):
    """The check-1 findings, narrowed to a table, city or key where given."""
    return [f for f in chk.check_release(release, "engine") if f.check == "1"
            and (table is None or f.table == table) and (city is None or f.city == city)
            and (key is None or f.key == key)]


@pytest.fixture
def restore_modes():
    """Give back read permission to every path a test locks, so tmp_path can be cleaned up."""
    locked = []
    yield locked
    for path in reversed(locked):
        os.chmod(path, stat.S_IRWXU)


@pytest.mark.parametrize("name", ["schema.json", "codes.json"])
def test_edited_bundled_copy_with_a_true_manifest_is_check_1(tmp_path, name):
    # Review focus 1 without the help of a stale manifest: only the copy differs from the checker's own.
    r = build_example(tmp_path)
    p = r / name
    edited = p.read_text().replace('"nullable": false', '"nullable": true', 1) if name == "schema.json" \
        else p.read_text().replace('"1"', '"one"', 1)
    assert edited != p.read_text()
    p.write_text(edited)
    ex.write_manifest(r)
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("1", name)] and name in found[0].message


@pytest.mark.parametrize("name", ["run_facts.json", "schema.json", "codes.json"])
def test_deeply_nested_json_is_check_1_not_an_exception(tmp_path, name):
    r = build_example(tmp_path)
    (r / name).write_text("[" * 200_000)
    ex.write_manifest(r)
    assert check_1(r, key=name)


def test_unreadable_table_file_is_check_1_and_skips_the_city(tmp_path, restore_modes):
    r = build_example(tmp_path)
    f = r / "stays" / "13" / "stays_13101.csv"
    os.chmod(f, 0)
    restore_modes.append(f)
    found = chk.check_release(r, "engine")
    assert {x.check for x in found} == {"1"}
    assert [x for x in found if x.table == "stays" and x.city == "13101" and "cannot be read" in x.message]
    assert [x for x in found if x.city == "13101" and "skipped" in x.message]


def test_unreadable_prefecture_folder_is_check_1(tmp_path, restore_modes):
    r = build_example(tmp_path)
    d = r / "stays" / "13"
    os.chmod(d, 0)
    restore_modes.append(d)
    found = chk.check_release(r, "engine")
    assert {x.check for x in found} == {"1"}
    assert [x for x in found if x.table == "stays" and "cannot be read" in x.message]
    # The manifest's walk of the release says so too, rather than passing over the folder.
    assert [x for x in found if x.table == "" and x.key == "stays/13" and "cannot be read" in x.message]


@pytest.mark.parametrize("name", ["run_facts.json", "schema.json", "codes.json", "MANIFEST.sha256"])
def test_unreadable_release_file_is_check_1_keyed_by_its_name(tmp_path, restore_modes, name):
    r = build_example(tmp_path)
    os.chmod(r / name, 0)
    restore_modes.append(r / name)
    assert [x for x in check_1(r, key=name) if "cannot be read" in x.message]


def test_unreadable_table_folder_is_check_1(tmp_path, restore_modes):
    r = build_example(tmp_path)
    os.chmod(r / "stays", 0)
    restore_modes.append(r / "stays")
    assert [x for x in check_1(r, table="stays", key="stays") if "cannot be read" in x.message]


def test_unreadable_release_folder_is_check_1_not_an_exception(tmp_path, restore_modes):
    r = build_example(tmp_path)
    os.chmod(r, 0)
    restore_modes.append(r)
    found = chk.check_release(r, "engine")
    assert found and {x.check for x in found} == {"1"}


@pytest.mark.parametrize("table", ["trips", "legs"])
def test_missing_trips_or_legs_file_is_check_1(tmp_path, table):
    r = build_example(tmp_path)
    (r / table / "13" / f"{table}_13101.csv").unlink()
    ex.write_manifest(r)
    assert check_1(r, table=table, city="13101")


def test_routed_release_without_its_offers_file_is_check_1(tmp_path):
    r = build_example(tmp_path)
    make_routed(r)
    assert chk.check_release(r, "engine") == []
    (r / "offers" / "13" / "offers_13101.csv").unlink()
    ex.write_manifest(r)
    assert check_1(r, table="offers", city="13101")
