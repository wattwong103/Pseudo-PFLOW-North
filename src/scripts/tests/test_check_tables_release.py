import check_tables_release as chk
from tables_helpers import A, B, C, build_example, mutate


def checks(release, profile="engine", **kw):
    return sorted({f.check for f in chk.check_release(release, profile, **kw)})

def without_no_bound_findings(release):
    """The engine findings except check 4's "no speed bound" on a mode (community bus) the plain step has no bound for."""
    return [f for f in chk.check_release(release, "engine") if "no speed bound" not in f.message]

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
import types

import make_tables_example as ex
import pytest
from tables_helpers import make_routed


def check_1(release, table=None, city=None, key=None):
    """The check-1 findings, narrowed to a table, city or key where given."""
    return [f for f in chk.check_release(release, "engine") if f.check == "1"
            and (table is None or f.table == table) and (city is None or f.city == city)
            and (key is None or f.key == key)]


@pytest.fixture(scope="session")
def modes_lock_reads(tmp_path_factory):
    """Whether taking away a file's permission bits stops this process reading it. They do not on Windows,
    where os.chmod sets only the read-only flag, nor for root on POSIX."""
    probe = tmp_path_factory.mktemp("mode-probe") / "probe.txt"
    probe.write_text("x")
    os.chmod(probe, 0)
    try:
        probe.read_text()
    except PermissionError:
        return True
    finally:
        os.chmod(probe, stat.S_IRWXU)
    return False


@pytest.fixture
def restore_modes(modes_lock_reads):
    """Give back read permission to every path a test locks, so tmp_path can be cleaned up. A test that locks
    paths is skipped where permission bits do not stop reads, since its lock would not hold there."""
    if not modes_lock_reads:
        pytest.skip("permission bits do not stop reads here (Windows, or running as root)")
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


# ---- check 4: stays, trips, times, legs, offers, distances -------------------------------------------------

from tables_helpers import D, E, drop_persons, edit_facts

CITY = ex.CITY


def where(pid, change, **match):
    """An edit for mutate: apply change to the rows of person pid whose columns equal match."""
    def hit(x):
        return x["person_id"] == str(pid) and all(x[k] == str(v) for k, v in match.items())
    return lambda rows: [dict(x, **change) if hit(x) else x for x in rows]


def drop(pid, **match):
    """An edit for mutate: remove the rows of person pid whose columns equal match."""
    return lambda rows: [x for x in rows if not (x["person_id"] == str(pid)
                                                 and all(x[k] == str(v) for k, v in match.items()))]


def test_trip_with_wrong_to_seq_is_check_4(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(B, {"to_seq": "3"}, seq=1))
    assert checks(r) == ["4"]


def test_trip_between_two_stays_at_one_point_is_check_4(tmp_path):
    # Person C's stays 2 and 3 share a point; a car trip of no length is added between them, C's later trip
    # moving to seq 3. Mode car, as driver, so that only the stay rule breaks and not the vehicle rule.
    r = build_example(tmp_path)

    def add_trip(rows):
        out = []
        for x in rows:
            if x["person_id"] == str(C) and x["seq"] == "2":
                out.append(dict(x, seq="2", from_seq="2", to_seq="3", dep_s="46800", arr_s="46800", mode="3",
                                car_role="driver", straight_m="0.0", route_m="", fallback="0", n_legs="1"))
                x = dict(x, seq="3")
            out.append(x)
        return out

    def add_leg(rows):
        out = []
        for x in rows:
            if x["person_id"] == str(C) and x["trip_seq"] == "2":
                out.append(dict(x, trip_seq="2", leg_seq="1", mode="3", car_role="driver",
                                to_lon=x["from_lon"], to_lat=x["from_lat"], dep_s="46800", arr_s="46800"))
                x = dict(x, trip_seq="3")
            out.append(x)
        return out

    mutate(r, "trips", CITY, add_trip)
    mutate(r, "legs", CITY, add_leg)
    assert checks(r) == ["4"]


def test_missing_trip_between_two_places_is_check_4(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, drop(B, seq=2))
    mutate(r, "legs", CITY, drop(B, trip_seq=2))
    assert checks(r) == ["4"]


def test_departure_not_equal_to_stay_end_is_check_4(tmp_path):
    r = build_example(tmp_path)
    later = lambda x: dict(x, dep_s=str(int(x["dep_s"]) + 60), arr_s=str(int(x["arr_s"]) + 60))
    mutate(r, "trips", CITY, lambda rows: [later(x) if (x["person_id"], x["seq"]) == (str(B), "1") else x
                                           for x in rows])
    mutate(r, "legs", CITY, lambda rows: [later(x) if (x["person_id"], x["trip_seq"]) == (str(B), "1") else x
                                          for x in rows])
    assert checks(r) == ["4"]


def test_zero_second_trip_is_check_4(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(E, {"arr_s": "28800"}, seq=1))
    mutate(r, "legs", CITY, where(E, {"arr_s": "28800"}, trip_seq=1))
    mutate(r, "stays", CITY, where(E, {"start_s": "28800"}, seq=2))
    assert checks(r) == ["4"]


def test_only_the_last_trip_may_pass_midnight(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(B, {"arr_s": "90000"}, seq=1))
    mutate(r, "legs", CITY, where(B, {"arr_s": "90000"}, trip_seq=1, leg_seq=3))
    mutate(r, "stays", CITY, where(B, {"start_s": "90000", "end_s": "90000"}, seq=2))
    assert checks(r) == ["4"]


def test_time_above_max_time_s_is_check_4(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts["settings"].update(max_time_s=87000))  # person D arrives at 87300
    assert checks(r) == ["4"]


def test_n_legs_must_match_the_legs_table(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(B, {"n_legs": "2"}, seq=1))
    assert checks(r) == ["4"]


def test_legs_must_start_at_the_stay(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "legs", CITY, where(B, {"from_lon": "139.7000000"}, trip_seq=1, leg_seq=1))
    assert checks(r) == ["4"]


def test_a_leg_may_take_no_time_when_its_points_coincide(tmp_path):
    r = build_example(tmp_path)

    def add_leg(rows):
        out = []
        for x in rows:
            if (x["person_id"], x["trip_seq"]) == (str(B), "1"):
                if x["leg_seq"] == "1":
                    out.append(dict(x, leg_seq="1", mode="1", car_role="", to_lon=x["from_lon"],
                                    to_lat=x["from_lat"], dep_s="27000", arr_s="27000"))
                x = dict(x, leg_seq=str(int(x["leg_seq"]) + 1))
            out.append(x)
        return out

    mutate(r, "legs", CITY, add_leg)
    mutate(r, "trips", CITY, where(B, {"n_legs": "4"}, seq=1))
    assert checks(r) == []


def test_walk_trip_with_two_legs_is_check_4(tmp_path):
    r = build_example(tmp_path)

    def split(rows):
        out = []
        for x in rows:
            if (x["person_id"], x["trip_seq"]) == (str(E), "1"):
                mid_lon = f"{(float(x['from_lon']) + float(x['to_lon'])) / 2:.7f}"
                mid_lat = f"{(float(x['from_lat']) + float(x['to_lat'])) / 2:.7f}"
                mid_s = str((int(x["dep_s"]) + int(x["arr_s"])) // 2)
                out.append(dict(x, leg_seq="1", to_lon=mid_lon, to_lat=mid_lat, arr_s=mid_s))
                x = dict(x, leg_seq="2", from_lon=mid_lon, from_lat=mid_lat, dep_s=mid_s)
            out.append(x)
        return out

    mutate(r, "legs", CITY, split)
    mutate(r, "trips", CITY, where(E, {"n_legs": "2"}, seq=1))
    assert checks(r) == ["4"]


def test_rail_trip_without_a_rail_leg_is_check_4(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "legs", CITY, where(B, {"mode": "1"}, trip_seq=1, leg_seq=2))
    assert checks(r) == ["4"]


def test_straight_m_off_by_more_than_a_metre_is_check_4(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, lambda rows: [dict(x, straight_m=f"{float(x['straight_m']) + 5:.1f}")
                                           if (x["person_id"], x["seq"]) == (str(C), "1") else x for x in rows])
    assert checks(r) == ["4"]


def test_route_m_on_a_rail_trip_is_check_4(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(B, {"route_m": "3000.0"}, seq=1))
    assert checks(r) == ["4"]


def test_merged_stays_rule(tmp_path):
    # Two home stays in a row at one point: the engine would have merged them into one.
    r = build_example(tmp_path)

    def split(rows):
        out = []
        for x in rows:
            if x["person_id"] == str(A):
                out.append(dict(x, seq="1", start_s="0", end_s="40000"))
                x = dict(x, seq="2", start_s="40000", end_s="86400")
            out.append(x)
        return out

    mutate(r, "stays", CITY, split)
    assert checks(r) == ["4"]


def test_work_stay_away_from_the_anchor_is_check_4(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "persons", CITY, only(B, anchor_lon="139.7000000"))
    assert checks(r) == ["4"]


def test_place_fallback_on_a_home_stay_is_check_4(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "stays", CITY, where(A, {"place_fallback": "1"}, seq=1))
    assert checks(r) == ["4"]


def test_header_only_trips_and_legs_are_valid(tmp_path):
    r = build_example(tmp_path)
    drop_persons(r, [B, C, D, E])
    assert checks(r) == []


def offers_of_c(chosen_car="1", chosen_walk="0"):
    """Two offers rows for person C's trip 1: option 1 car as driver, option 2 walk."""
    common = {"person_id": str(C), "trip_seq": "1", "fare": "", "n_stations": ""}
    return [dict(common, option="1", mode="3", car_role="driver", cost="500.0", time_s="1800", chosen=chosen_car),
            dict(common, option="2", mode="1", car_role="", cost="900.0", time_s="3600", chosen=chosen_walk)]


def test_routed_example_with_offers_passes(tmp_path):
    r = build_example(tmp_path)
    make_routed(r, offers_of_c())
    assert checks(r) == []


def test_offers_need_exactly_one_chosen_row(tmp_path):
    r = build_example(tmp_path)
    make_routed(r, offers_of_c(chosen_car="0", chosen_walk="0"))
    assert checks(r) == ["4"]


def test_chosen_offer_must_match_the_trip(tmp_path):
    r = build_example(tmp_path)
    make_routed(r, offers_of_c(chosen_car="0", chosen_walk="1"))
    assert checks(r) == ["4"]


def test_fallback_trip_has_no_offers(tmp_path):
    r = build_example(tmp_path)
    make_routed(r, offers_of_c())
    mutate(r, "trips", CITY, where(C, {"fallback": "1"}, seq=1))
    assert checks(r) == ["4"]


# Added beyond the brief: the global constraints make a missing setting a finding, not a skipped rule.
def test_missing_max_time_s_is_check_4(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts["settings"].pop("max_time_s"))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("4", "run_facts.json")] and "max_time_s" in found[0].message


# Added beyond the brief: one case for each check-4 rule that the brief's tests above do not reach. Each
# asserts that a check-4 finding says what it should, not the exact set of checks, so later checks may add
# their own findings without editing this test.
OTHER_CHECK_4_RULES = {
    "first stay starts at 0": (lambda r: mutate(r, "stays", CITY, where(A, {"start_s": "1"}, seq=1)),
                               "the first stay starts at 1"),
    "last stay ends at 86400": (lambda r: mutate(r, "stays", CITY, where(A, {"end_s": "80000"}, seq=1)),
                                "the last stay ends at 80000"),
    "stay ends before it starts": (lambda r: mutate(r, "stays", CITY, where(C, {"end_s": "32000"}, seq=2)),
                                   "end_s 32000 is before start_s 32400"),
    "no time below 0": (lambda r: mutate(r, "stays", CITY, where(A, {"start_s": "-1"}, seq=1)),
                        "start_s -1 is outside 0"),
    "no departure at 86400": (lambda r: (mutate(r, "stays", CITY, where(D, {"end_s": "86400"}, seq=3)),
                                         mutate(r, "trips", CITY, where(D, {"dep_s": "86400"}, seq=3)),
                                         mutate(r, "legs", CITY, where(D, {"dep_s": "86400"}, trip_seq=3))),
                              "dep_s 86400 is at or after 86400"),
    "purpose home has place_kind home": (
        lambda r: mutate(r, "stays", CITY, where(A, {"place_kind": "building"}, seq=1)),
        "purpose 1 (home) with place_kind 'building'"),
    "place_kind home is at the home point": (
        lambda r: mutate(r, "stays", CITY, where(D, {"place_kind": "home"}, seq=3)),
        "not at the household's home point"),
    "place_kind work needs anchor_type work": (
        lambda r: mutate(r, "stays", CITY, where(D, {"place_kind": "work"}, seq=2)),
        "the person's anchor_type is 'school'"),
    "place_fallback is 0 or 1": (lambda r: mutate(r, "stays", CITY, where(D, {"place_fallback": "2"}, seq=3)),
                                 "place_fallback 2 is not 0 or 1"),
    "trip seq has no gap": (lambda r: (mutate(r, "trips", CITY, where(D, {"seq": "4"}, seq=3)),
                                       mutate(r, "legs", CITY, where(D, {"trip_seq": "4"}, trip_seq=3))),
                            "trip seq does not run 1..3"),
    "one trip per from_seq": (lambda r: mutate(r, "trips", CITY, where(D, {"from_seq": "1", "to_seq": "2"}, seq=2)),
                              "2 trips have from_seq 1"),
    "to_seq names a stay": (lambda r: mutate(r, "trips", CITY, where(D, {"to_seq": "5"}, seq=3)),
                            "to_seq 5 is not a stay of this person"),
    "every trip has a leg": (lambda r: mutate(r, "legs", CITY, drop(E, trip_seq=1)), "the trip has no leg"),
    "leg_seq has no gap": (lambda r: mutate(r, "legs", CITY, where(B, {"leg_seq": "4"}, trip_seq=1, leg_seq=3)),
                           "leg_seq does not run 1..3"),
    "first leg departs with the trip": (
        lambda r: mutate(r, "legs", CITY, where(B, {"dep_s": "26990"}, trip_seq=1, leg_seq=1)),
        "the first leg departs at 26990"),
    "last leg arrives with the trip": (
        lambda r: mutate(r, "legs", CITY, where(B, {"arr_s": "29410"}, trip_seq=1, leg_seq=3)),
        "the last leg arrives at 29410"),
    "a leg does not end before it starts": (
        lambda r: mutate(r, "legs", CITY, where(B, {"arr_s": "27500"}, trip_seq=1, leg_seq=2)),
        "arr_s 27500 is before dep_s 27600"),
    "legs chain in time": (lambda r: mutate(r, "legs", CITY, where(B, {"dep_s": "27700"}, trip_seq=1, leg_seq=2)),
                           "dep_s 27700 is not the previous leg's arr_s 27600"),
    "legs chain in space": (
        lambda r: mutate(r, "legs", CITY, where(B, {"from_lon": "139.7000000"}, trip_seq=1, leg_seq=2)),
        "not where the previous leg ended"),
    "route_m is empty on a fallback trip": (
        lambda r: mutate(r, "trips", CITY, where(C, {"route_m": "2000.0", "fallback": "1"}, seq=1)),
        "route_m 2000.0 on a fallback trip"),
    "offers option has no gap": (lambda r: make_routed(r, [dict(row, option="3") if row["option"] == "2" else row
                                                          for row in offers_of_c()]),
                                 "option does not run 1..2"),
    "max_time_s is a whole number": (lambda r: edit_facts(r, lambda facts: facts["settings"].update(max_time_s="x")),
                                     "settings.max_time_s is 'x'; expected a whole number"),
}


@pytest.mark.parametrize("rule", sorted(OTHER_CHECK_4_RULES))
def test_other_check_4_rules(tmp_path, rule):
    edit, says = OTHER_CHECK_4_RULES[rule]
    r = build_example(tmp_path)
    edit(r)
    assert [f for f in chk.check_release(r, "engine") if f.check == "4" and says in f.message]


# Added beyond the brief: a bad release never raises, even where straight_m cannot be computed.
def test_straight_m_of_points_out_of_range_is_check_4_not_an_exception(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "stays", CITY, where(B, {"lat": "1e308"}, seq=1))
    mutate(r, "stays", CITY, where(B, {"lat": "1e308"}, seq=2))  # the latitudes' sum overflows
    found = chk.check_release(r, "engine")
    assert [f for f in found if f.check == "4" and f.key == f"{B}/1" and "cannot be computed" in f.message]


# ---- check 4, fix round 1 (controller rulings on the Task 5 review) ------------------------------------

import shutil

import tables_schema


def as_converted(r):
    """Make the engine example look converted only as far as check 4 needs: the converted schema.json,
    trip_step "converted" and converted_from (as Task 7's brief writes it). Task 7 writes a true converted
    example."""
    shutil.copyfile(tables_schema._DIR / "schema.converted.json", r / "schema.json")
    edit_facts(r, lambda facts: facts.update(trip_step="converted",
                                             converted_from={"era": "example", "adapter_sha256": "0" * 64}))


def test_converted_profile_runs_only_the_spec_7_3_part_of_check_4_and_never_raises(tmp_path):
    # A blank start_s on a stay after the first is allowed by the converted schema; under the converted
    # profile check 4 applies none of the time, merge, place, leg-point or max_time_s rules, so it neither
    # raises on the blank nor asks for settings.max_time_s.
    r = build_example(tmp_path)
    as_converted(r)
    mutate(r, "stays", CITY, where(C, {"start_s": ""}, seq=3))
    edit_facts(r, lambda facts: facts["settings"].pop("max_time_s"))
    found = chk.check_release(r, "converted")
    # Of the spec 7.3 subset, only "each trip has one leg" breaks: person B's trips have three legs each.
    # Only check 4 is asserted, so later checks may add their own findings without editing this test.
    assert sorted({f.key for f in found if f.check == "4"}) == [f"{B}/1", f"{B}/2"]


def test_converted_profile_keeps_the_trip_join_rules(tmp_path):
    r = build_example(tmp_path)
    as_converted(r)
    mutate(r, "trips", CITY, where(D, {"from_seq": "1", "to_seq": "2"}, seq=2))
    found = chk.check_release(r, "converted")
    assert [f for f in found if f.check == "4" and "2 trips have from_seq 1" in f.message]


def test_converted_profile_keeps_the_straight_m_rule(tmp_path):
    r = build_example(tmp_path)
    as_converted(r)
    mutate(r, "trips", CITY, lambda rows: [dict(x, straight_m=f"{float(x['straight_m']) + 5:.1f}")
                                           if (x["person_id"], x["seq"]) == (str(C), "1") else x for x in rows])
    found = chk.check_release(r, "converted")
    assert [f for f in found if (f.check, f.key) == ("4", f"{C}/1") and "within 1.0 m" in f.message]


def renumber_b_trips_against_day_order(rows, column, *sort_by):
    """Swap person B's trip numbers 1 and 2 in column, then re-sort the rows by their key."""
    swap = {"1": "2", "2": "1"}
    out = [dict(x, **{column: swap[x[column]]}) if x["person_id"] == str(B) else x for x in rows]
    return sorted(out, key=lambda x: tuple(int(x[k]) for k in ("person_id", column) + sort_by))


def test_trips_numbered_against_day_order_are_check_4(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, lambda rows: renumber_b_trips_against_day_order(rows, "seq"))
    mutate(r, "legs", CITY, lambda rows: renumber_b_trips_against_day_order(rows, "trip_seq", "leg_seq"))
    assert checks(r) == ["4"]


def test_offer_chosen_other_than_0_or_1_is_check_4(tmp_path):
    r = build_example(tmp_path)
    make_routed(r, offers_of_c(chosen_walk="2"))
    assert checks(r) == ["4"]


def test_trip_fallback_other_than_0_or_1_is_check_4(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(C, {"fallback": "2"}, seq=1))
    assert checks(r) == ["4"]


def test_trip_fallback_other_than_0_or_1_is_check_4_under_converted_too(tmp_path):
    r = build_example(tmp_path)
    as_converted(r)
    mutate(r, "trips", CITY, where(C, {"fallback": "2"}, seq=1))
    found = chk.check_release(r, "converted")
    assert [f for f in found if (f.check, f.key) == ("4", f"{C}/1") and "fallback 2 is not 0 or 1" in f.message]


def test_only_the_last_trip_may_pass_midnight_says_so(tmp_path):
    # The edit of test_only_the_last_trip_may_pass_midnight; this one pins the midnight rule's own finding.
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(B, {"arr_s": "90000"}, seq=1))
    mutate(r, "legs", CITY, where(B, {"arr_s": "90000"}, trip_seq=1, leg_seq=3))
    mutate(r, "stays", CITY, where(B, {"start_s": "90000", "end_s": "90000"}, seq=2))
    found = chk.check_release(r, "engine")
    assert [f for f in found if (f.check, f.table, f.key) == ("4", "trips", f"{B}/1")
            and "arr_s 90000 is after 86400; only the last trip" in f.message]


# ---- checks 5 to 8 -----------------------------------------------------------------------------------------

def household(hid, **change):
    """An edit for mutate on households: apply change to household hid."""
    return lambda rows: [dict(x, **change) if x["household_id"] == hid else x for x in rows]


def set_settings(**values):
    return lambda r: edit_facts(r, lambda facts: facts["settings"].update(values))


def give_b_a_car(r):
    """Person B gets car_access 1, and household 13101_2 one car member, so that B may drive."""
    mutate(r, "persons", CITY, only(B, car_access="1"))
    mutate(r, "households", CITY, household("13101_2", car_members="1"))


def b_leg(r, trip_seq, leg_seq, **change):
    mutate(r, "legs", CITY, where(B, change, trip_seq=trip_seq, leg_seq=leg_seq))


def test_mode_zero_is_refused_as_an_unknown_code(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(B, {"mode": "0"}, seq=1))
    assert "1" in checks(r)


def test_mode_six_is_check_5_in_an_engine_release(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(B, {"mode": "6"}, seq=1))
    assert "5" in checks(r)


def test_car_role_must_be_filled_exactly_for_car(tmp_path):
    r = build_example(tmp_path / "a")
    mutate(r, "trips", CITY, where(B, {"car_role": "driver"}, seq=1))
    assert checks(r) == ["5"]
    r = build_example(tmp_path / "b")
    mutate(r, "trips", CITY, where(C, {"car_role": ""}, seq=1))
    assert checks(r) == ["5"]


def test_driver_without_car_access_is_check_5(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "persons", CITY, only(C, car_access="0"))
    assert checks(r) == ["5"]


def test_driver_under_18_is_check_5(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "persons", CITY, only(C, age="17", age_class="15"))
    assert checks(r) == ["5"]


def test_passenger_needs_another_member_with_a_car(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "households", CITY, household("13101_5", car_members="0"))
    assert checks(r) == ["5"]


def test_cycling_under_the_cycling_age_is_check_5(tmp_path):
    r = build_example(tmp_path)
    set_settings(cycling_age=21)(r)  # person D is 20
    assert checks(r) == ["5"]


def test_walk_over_the_cap_is_check_5(tmp_path):
    r = build_example(tmp_path)
    set_settings(max_walk_m=10.0)(r)
    assert checks(r) == ["5"]


def test_fallback_trip_is_exempt_from_the_walking_cap(tmp_path):
    # B1 (plan owner's ruling after the S0 review): fallback 1 only on a trip home, so the exempt trip is one that
    # reaches home. Person D's trip 3 (shop -> home, 1428.3 m) becomes a walk; max_walk_m 1000 keeps E's walk
    # (637.0 m) within the cap while D's breaks it.
    r = build_example(tmp_path)
    set_settings(max_walk_m=1000.0)(r)
    mutate(r, "trips", CITY, where(D, {"mode": "1"}, seq=3))
    mutate(r, "legs", CITY, where(D, {"mode": "1"}, trip_seq=3))
    found = chk.check_release(r, "engine")
    assert {f.check for f in found} == {"5"}  # without the flag: the cap (and D's bicycle round) speak
    assert [f for f in found if (f.table, f.key) == ("trips", f"{D}/3") and "max_walk_m 1000.0" in f.message]
    mutate(r, "trips", CITY, where(D, {"fallback": "1"}, seq=3))
    assert checks(r) == []


def test_own_vehicle_is_used_on_the_whole_round(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(D, {"mode": "1"}, seq=2))
    mutate(r, "legs", CITY, where(D, {"mode": "1"}, trip_seq=2))
    assert checks(r) == ["5"]


def test_own_vehicle_at_the_far_station_is_check_5(tmp_path):
    r = build_example(tmp_path)
    b_leg(r, 1, 3, mode="2")
    assert checks(r) == ["5"]


def test_bicycle_ridden_to_the_station_is_ridden_home_from_it(tmp_path):
    r = build_example(tmp_path)
    b_leg(r, 1, 1, mode="2")
    assert checks(r) == ["5"]
    b_leg(r, 2, 3, mode="2")
    assert checks(r) == []


def test_bicycle_from_the_station_needs_one_ridden_to_it(tmp_path):
    r = build_example(tmp_path)
    b_leg(r, 2, 3, mode="2")
    assert checks(r) == ["5"]


def round_findings(stays, trips, legs=None):
    """Check 5's round rule alone, on one person: stays as (seq, place_kind); trips as (seq, from_seq, to_seq,
    mode, car_role[, fallback]), fallback 0 when left out; legs as {trip_seq: [(mode, car_role), ...]}. Returns
    the messages."""
    found = []
    stay_at = {seq: types.SimpleNamespace(seq=seq, place_kind=kind) for seq, kind in stays}
    rows = [types.SimpleNamespace(seq=seq, from_seq=from_seq, to_seq=to_seq, mode=mode, car_role=role,
                                  fallback=fallback[0] if fallback else 0)
            for seq, from_seq, to_seq, mode, role, *fallback in trips]
    leg_rows = {seq: [types.SimpleNamespace(mode=mode, car_role=role) for mode, role in items]
                for seq, items in (legs or {}).items()}
    chk._check_rounds(D, rows, leg_rows, stay_at, lambda table, key, message: found.append(message))
    return found


BIKE, WALK, DRIVE = (2, None), (1, None), (3, "driver")


@pytest.mark.parametrize("first, second, last_kind", [
    (BIKE, WALK, "home"),       # H-bike-o-bike-H=o-walk-o-walk-H: the shape of the 23-ward findings
    (WALK, BIKE, "home"),       # its reverse
    (BIKE, WALK, "building"),   # the day ends away from home after the second round
    (BIKE, DRIVE, "home"),      # another own vehicle in the second round
])
def test_a_home_stay_followed_by_a_stay_at_its_point_ends_the_round(first, second, last_kind):
    # Stay 3 is home; stay 4 is another purpose at the same point, so no trip joins them. The engine ends the
    # round at stay 3 (a stay with place_kind home ends it, whatever comes next), so trips 3 and 4 make a new
    # round, which may go by another mode than trips 1 and 2.
    stays = [(1, "home"), (2, "school"), (3, "home"), (4, "building"), (5, "shop"), (6, last_kind)]
    trips = [(1, 1, 2, *first), (2, 2, 3, *first), (3, 4, 5, *second), (4, 5, 6, *second)]
    assert round_findings(stays, trips) == []


def test_a_stay_at_one_point_with_no_home_stay_keeps_the_round():
    # Stays 2 and 3 are at one point and neither is home: the round runs on, so bicycle then car is check 5.
    stays = [(1, "home"), (2, "school"), (3, "building"), (4, "home")]
    trips = [(1, 1, 2, 2, None), (2, 3, 4, 3, "driver")]
    found = round_findings(stays, trips)
    assert len(found) == 1 and "the round of trips 1, 2 uses bicycle, driver on some trips only" in found[0]


def test_a_round_from_a_stay_beside_home_brings_back_no_vehicle_it_did_not_take():
    # The round of trips 3 and 4 starts at stay 4, which is not a home stay: walking to the station takes no
    # vehicle there, so a bicycle ridden home from the station on trip 4 is check 5.
    stays = [(1, "home"), (2, "school"), (3, "home"), (4, "building"), (5, "shop"), (6, "home")]
    trips = [(1, 1, 2, 1, None), (2, 2, 3, 1, None), (3, 4, 5, 4, None), (4, 5, 6, 4, None)]
    legs = {3: [(1, None), (4, None), (1, None)], 4: [(1, None), (4, None), (2, None)]}
    found = round_findings(stays, trips, legs)
    assert len(found) == 1
    assert "the round of trips 3, 4 takes no own vehicle to the home station and brings ['bicycle'] back" in found[0]


# Trip 1 rides to the home station and takes the train; trip 2 comes back by train and walks to stay 3, a stay of
# another purpose at the home point; stay 4 is home, at that point, with no trip between. The engine brings a
# parked vehicle back only on a trip that reaches home, so the bicycle stays at the station: the round ends at
# home (stay 4 ends it) without it.
STATION_ROUND = [(1, 1, 2, 4, None), (2, 2, 3, 4, None)]
WALK_ON = [(3, 5, 6, 1, None), (4, 6, 7, 1, None)]  # a second round on foot, from stay 5
STATION_DAYS = {
    "next round from a stay beside home": ([(1, "home"), (2, "work"), (3, "building"), (4, "home"),
                                            (5, "building"), (6, "shop"), (7, "home")], STATION_ROUND + WALK_ON),
    "next round from the home stay": ([(1, "home"), (2, "work"), (3, "building"), (4, "home"), (5, "shop"),
                                       (6, "home")], STATION_ROUND + [(3, 4, 5, 1, None), (4, 5, 6, 1, None)]),
    "the day ends at the home stay": ([(1, "home"), (2, "work"), (3, "building"), (4, "home")], STATION_ROUND),
}


def station_legs(access):
    return {1: [access, (4, None), (1, None)], 2: [(1, None), (4, None), (1, None)]}


@pytest.mark.parametrize("day", sorted(STATION_DAYS))
def test_a_vehicle_left_at_the_station_when_a_home_stay_ends_the_round_is_check_5(day):
    stays, trips = STATION_DAYS[day]
    found = round_findings(stays, trips, station_legs((2, None)))
    assert found == [("the round of trips 1, 2 takes ['bicycle'] to the home station and brings no own vehicle "
                      "back from it; a vehicle left there is the one that brings the person home")]


@pytest.mark.parametrize("day", sorted(STATION_DAYS))
def test_walking_to_the_station_when_a_home_stay_ends_the_round_passes(day):
    stays, trips = STATION_DAYS[day]
    assert round_findings(stays, trips, station_legs((1, None))) == []


def test_a_round_that_ends_away_from_home_is_not_held_to_the_station_rule():
    stays = [(1, "home"), (2, "work"), (3, "building")]
    assert round_findings(stays, STATION_ROUND, station_legs((2, None))) == []


def test_a_round_whose_trip_home_is_a_fallback_is_not_held_to_the_station_rule():
    # Trip 3 is a fallback trip home, left out of the round: the round of trips 1 and 2 is not tested.
    stays = [(1, "home"), (2, "work"), (3, "shop"), (4, "home")]
    trips = [(1, 1, 2, 4, None), (2, 2, 3, 1, None), (3, 3, 4, 1, None, 1)]
    assert round_findings(stays, trips, {1: [(2, None), (4, None), (1, None)]}) == []


def test_a_trip_leaving_a_stay_far_past_the_last_is_read_without_counting_up_to_it():
    # A from_seq that names no stay is check 4; check 5 must not look up every number below it.
    class Stays(dict):
        gets = 0

        def get(self, *args):
            Stays.gets += 1
            return super().get(*args)

    stay_at = Stays({seq: types.SimpleNamespace(seq=seq, place_kind=kind) for seq, kind in [(1, "home"), (2, "work")]})
    trips = [types.SimpleNamespace(seq=1, from_seq=1, to_seq=2, mode=1, car_role=None, fallback=0),
             types.SimpleNamespace(seq=2, from_seq=1_000_000, to_seq=1_000_001, mode=1, car_role=None, fallback=0)]
    chk._check_rounds(D, trips, {}, stay_at, lambda *finding: None)
    assert Stays.gets < 50


def test_leg_car_role_must_be_filled_exactly_for_car_legs(tmp_path):
    r = build_example(tmp_path / "a")
    mutate(r, "legs", CITY, where(C, {"car_role": ""}, trip_seq=1))
    assert checks(r) == ["5"]
    r = build_example(tmp_path / "b")
    b_leg(r, 1, 1, car_role="driver")  # its mode stays 1
    assert checks(r) == ["5"]


def test_the_leg_of_a_car_trip_carries_the_trips_role(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "legs", CITY, where(C, {"car_role": "passenger"}, trip_seq=1))
    assert checks(r) == ["5"]


def test_driver_leg_to_the_station_needs_car_access(tmp_path):
    r = build_example(tmp_path)
    b_leg(r, 1, 1, mode="3", car_role="driver")
    b_leg(r, 2, 3, mode="3", car_role="driver")
    assert checks(r) == ["5"]
    give_b_a_car(r)
    assert checks(r) == []


def test_car_driven_to_the_station_is_driven_home_from_it(tmp_path):
    r = build_example(tmp_path)
    give_b_a_car(r)
    b_leg(r, 1, 1, mode="3", car_role="driver")
    assert checks(r) == ["5"]


def test_passenger_leg_to_the_station_needs_another_members_car(tmp_path):
    r = build_example(tmp_path)
    b_leg(r, 1, 1, mode="3", car_role="passenger")
    assert checks(r) == ["5"]


def test_motorbike_legs_need_only_the_motorbike_age(tmp_path):
    r = build_example(tmp_path)
    b_leg(r, 1, 1, mode="3", car_role="motorbike")
    b_leg(r, 2, 3, mode="3", car_role="motorbike")
    assert checks(r) == []
    set_settings(motorbike_age=40)(r)
    assert checks(r) == ["5"]


def test_driver_leg_at_the_far_station_is_check_5(tmp_path):
    r = build_example(tmp_path)
    give_b_a_car(r)
    b_leg(r, 1, 3, mode="3", car_role="driver")
    assert checks(r) == ["5"]


def test_passenger_leg_at_the_far_station_needs_another_members_car(tmp_path):
    # B3 (plan owner's ruling after the S0 review; spec 4.4 item 5, "the same limits hold for a leg"): the
    # far-end exemption is withdrawn. Household 13101_2 has no car member, so B's ride from the far station
    # is check 5; with one car member (B keeps car_access 0) another member has the car and it passes.
    r = build_example(tmp_path)
    b_leg(r, 1, 3, mode="3", car_role="passenger")
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("5", "legs", f"{B}/1/3")]
    assert "no other member of household 13101_2 has a car" in found[0].message
    mutate(r, "households", CITY, household("13101_2", car_members="1"))
    assert checks(r) == []


def test_rail_before_the_first_train_is_check_5_on_the_plain_step_only(tmp_path):
    r = build_example(tmp_path)
    set_settings(train_service_start_s=30000)(r)  # person B departs at 27000
    assert checks(r) == ["5"]
    make_routed(r)
    assert checks(r) == []


def test_rail_departing_exactly_at_the_first_train_passes_check_5(tmp_path):
    # rail_first_train trips depart at exactly train.service.start; the check is a strict "before".
    r = build_example(tmp_path)
    set_settings(train_service_start_s=27000)(r)  # person B departs at exactly 27000
    assert checks(r) == []
    set_settings(train_service_start_s=27001)(r)  # one second earlier than the first train
    assert checks(r) == ["5"]


def test_missing_limit_setting_is_check_5(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts["settings"].pop("max_walk_m"))
    assert checks(r) == ["5"]


def test_failure_count_over_its_limit_is_check_6(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts.update(counts={CITY: {"failures": {"no_destination": 3}}},
                                             limits={"no_destination": 2}))
    assert checks(r) == ["6"]


def test_failure_reason_without_a_limit_is_check_6(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts.update(counts={CITY: {"failures": {"no_destination": 3}}}, limits={}))
    assert checks(r) == ["6"]


def test_routed_city_with_no_rail_or_bus_is_check_6_unless_a_reason_is_given(tmp_path):
    r = build_example(tmp_path)
    make_routed(r)
    drop_persons(r, [B])
    assert checks(r) == ["6"]
    edit_facts(r, lambda facts: facts.update(zero_transit_reasons={CITY: "no rail in this test city"}))
    assert checks(r) == []


def test_plain_release_city_with_no_transit_is_a_check_6_finding(tmp_path):
    r = build_example(tmp_path)  # the example is a plain-step release
    drop_persons(r, [B])
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.city) for f in found if f.check == "6"] == [("6", "trips", CITY)]


def test_plain_release_city_with_no_transit_and_a_reason_passes(tmp_path):
    r = build_example(tmp_path)
    drop_persons(r, [B])
    edit_facts(r, lambda facts: facts.update(zero_transit_reasons={CITY: "no station in the ward"}))
    assert "6" not in checks(r)


def test_weight_must_be_population_over_kept(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "persons", CITY, only(A, weight="3.000000"))
    assert checks(r) == ["7"]


def test_kept_count_must_equal_rows(tmp_path):
    r = build_example(tmp_path)

    def one_more_kept(facts):
        facts["population"][0]["kept"] += 1

    edit_facts(r, one_more_kept)
    assert checks(r) == ["7"]


def test_person_of_an_unsimulated_group_is_check_7(tmp_path):
    r = build_example(tmp_path)

    def unsimulate_labor_23(facts):
        for entry in facts["population"]:
            if entry["labor"] == 23:
                entry["simulated"] = False

    edit_facts(r, unsimulate_labor_23)
    assert checks(r) == ["7"]


# Added in review (I1): spec 4.4 item 7 defines a simulated group as one with at least one person in the
# population, so a group of population 0 is not simulated whatever its flag says, and a person of it is a finding.
def test_person_of_a_group_with_population_0_is_check_7(tmp_path):
    r = build_example(tmp_path)

    def empty_labor_23(facts):
        for entry in facts["population"]:
            if entry["labor"] == 23:
                entry.update(population=0, kept=0, simulated=True)

    edit_facts(r, empty_labor_23)
    assert checks(r) == ["7"]
    found = chk.check_release(r, "engine")
    assert "population 0" in found[0].message


def test_same_people_passes_for_two_copies(tmp_path):
    r1, r2 = build_example(tmp_path / "a"), build_example(tmp_path / "b")
    assert checks(r1, same_people_as=r2) == []


def test_same_people_fails_when_a_person_file_differs(tmp_path):
    r1, r2 = build_example(tmp_path / "a"), build_example(tmp_path / "b")
    mutate(r2, "persons", CITY, only(B, age="36"))
    assert "8" in checks(r1, same_people_as=r2)


def test_same_people_says_so_when_the_fraction_differs(tmp_path):
    r1, r2 = build_example(tmp_path / "a"), build_example(tmp_path / "b")
    edit_facts(r2, lambda facts: facts.update(sampling_fraction=0.25))
    found = chk.check_release(r1, "engine", same_people_as=r2)
    assert len(found) == 1 and found[0].check == "8" and "does not apply" in found[0].message


# Added beyond the brief: the finding paths of checks 5 to 8 for a malformed run_facts.json or an
# unreadable earlier release, each a finding of its check and never an exception.
def _first_group(change):
    return lambda facts: facts["population"][0].update(change)


MALFORMED_FACTS = {
    "a setting that is not a number": ("5", lambda facts: facts["settings"].update(max_walk_m="far"),
                                       "settings.max_walk_m is 'far'; expected a number"),
    "counts not an object": ("6", lambda facts: facts.update(counts=[1]), "both must be JSON objects"),
    "failures not an object": ("6", lambda facts: facts.update(counts={CITY: 3}),
                               f"counts.{CITY}.failures is None"),
    "a limit that is not a whole number": (
        "6", lambda facts: facts.update(counts={CITY: {"failures": {"x": 1}}}, limits={"x": "2"}),
        "is not a whole number"),
    "population not a list": ("7", lambda facts: facts.update(population=5), "population is 5"),
    "a population entry that is not a group": ("7", lambda facts: facts["population"].append({"gcode": 13101}),
                                               "is not a group"),
    "a population too large to divide": ("7", _first_group({"population": 10 ** 400}), "is not a group"),
    "a group listed twice": ("7", lambda facts: facts["population"].append(dict(facts["population"][0])),
                             "is listed twice"),
    "a simulated group of a city with no file": (
        "7", lambda facts: facts["population"].append(
            {"gcode": "13102", "labor": 21, "population": 3, "kept": 1, "simulated": True}),
        "has no file of city 13102"),
}


@pytest.mark.parametrize("case", sorted(MALFORMED_FACTS))
def test_malformed_run_facts_is_a_finding_of_its_check(tmp_path, case):
    check, edit, says = MALFORMED_FACTS[case]
    r = build_example(tmp_path)
    edit_facts(r, edit)
    assert [f for f in chk.check_release(r, "engine") if f.check == check and says in f.message]


@pytest.mark.parametrize("damage", ["no folder", "no run_facts.json", "no manifest"])
def test_unreadable_earlier_release_is_check_8_not_an_exception(tmp_path, damage):
    r1 = build_example(tmp_path / "a")
    r2 = tmp_path / "missing" if damage == "no folder" else build_example(tmp_path / "b")
    if damage != "no folder":
        (r2 / ("run_facts.json" if damage == "no run_facts.json" else "MANIFEST.sha256")).unlink()
    found = chk.check_release(r1, "engine", same_people_as=r2)
    assert len(found) == 1 and found[0].check == "8" and "cannot" in found[0].message


# ---- Task 7: the converted profile and the command line ----------------------------------------------------

import csv
import json

import make_tables_example as ex


def test_converted_example_passes_its_profile(tmp_path):
    assert chk.check_release(ex.write_converted_example(tmp_path), "converted") == []

def test_converted_ids_are_sorted_as_numbers(tmp_path):
    r = ex.write_converted_example(tmp_path)
    with open(r / "persons" / "13" / "persons_13101.csv", newline="", encoding="utf-8") as f:
        assert [row["person_id"] for row in csv.DictReader(f)] == ["7", "10", "241234"]

def test_converted_example_fails_the_engine_profile_on_check_1(tmp_path):
    r = ex.write_converted_example(tmp_path)
    assert "1" in {f.check for f in chk.check_release(r, "engine")}

def test_engine_example_is_refused_under_the_converted_profile(tmp_path):
    r = ex.write_example(tmp_path)
    assert "1" in {f.check for f in chk.check_release(r, "converted")}

def test_time_oddities_are_counted_not_failed(tmp_path):
    r = ex.write_converted_example(tmp_path)
    assert chk.count_time_oddities(r) == {"negative_departures": 1, "out_of_order_departures": 1}

def test_mode_six_is_allowed_in_a_converted_release(tmp_path):
    r = ex.write_converted_example(tmp_path)
    mutate(r, "trips", "13101", lambda rows: [dict(rows[0], mode="6")] + rows[1:])
    assert chk.check_release(r, "converted") == []

def test_two_trips_from_one_stay_are_check_4_in_a_converted_release(tmp_path):
    r = ex.write_converted_example(tmp_path)
    mutate(r, "trips", "13101", lambda rows: [dict(x, from_seq="1", to_seq="2") if x["person_id"] == "7" else x for x in rows])
    assert "4" in {f.check for f in chk.check_release(r, "converted")}

def test_main_exit_codes_and_json(tmp_path, capsys):
    r = ex.write_example(tmp_path)
    assert chk.main([str(r), "--profile", "engine"]) == 0
    assert "PASS" in capsys.readouterr().out
    assert chk.main([str(r), "--profile", "engine", "--json"]) == 0
    assert json.loads(capsys.readouterr().out)["findings"] == []
    assert chk.main([str(tmp_path / "nope"), "--profile", "engine"]) == 2


# ---- Task 7, added tests: the brief's tests above stay as they are ------------------------------------------

def test_converted_example_leaves_every_nullable_cell_empty_but_the_first_start_s(tmp_path):
    # Spec 7.3 "What is empty", as the brief writes it: only stays.start_s of each first stay (0) is filled.
    r = ex.write_converted_example(tmp_path)
    schema = tables_schema.load_schema("converted")["tables"]
    filled = []
    for table in ("households", "persons", "days", "stays", "trips", "legs"):
        nullable = [c["name"] for c in schema[table]["columns"] if c["nullable"]]
        with open(r / table / "13" / f"{table}_13101.csv", newline="", encoding="utf-8") as f:
            for row in csv.DictReader(f):
                filled += [(table, row["person_id"] if "person_id" in row else row["household_id"], name, row[name])
                           for name in nullable if row[name] != ""]
    assert sorted(filled) == [("stays", pid, "start_s", "0") for pid in ("10", "241234", "7")]
    with open(r / "stays" / "13" / "stays_13101.csv", newline="", encoding="utf-8") as f:
        assert {row["start_s"] for row in csv.DictReader(f) if row["seq"] == "1"} == {"0"}
    assert not (r / "offers").exists()
    assert json.loads((r / "run_facts.json").read_text()) == {
        "layout": "ppflow_tables_v1", "trip_step": "converted",
        "converted_from": {"era": "example", "adapter_sha256": "0" * 64}}
    assert r.name == "v3joras-example-converted-s100"


def test_engine_profile_on_a_release_with_converted_from_is_check_1(tmp_path):
    # The schema copy matches the engine's, so only the profile rule speaks.
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts.update(converted_from={"era": "example", "adapter_sha256": "0" * 64}))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("1", "run_facts.json")] and "converted_from" in found[0].message


def test_converted_profile_on_a_release_without_converted_from_is_check_1(tmp_path):
    # The schema copy matches the converted one, so only the profile rule speaks under check 1.
    r = build_example(tmp_path)
    as_converted(r)
    edit_facts(r, lambda facts: facts.pop("converted_from"))
    found = [f for f in chk.check_release(r, "converted") if f.check == "1"]
    assert [f.key for f in found] == ["run_facts.json"] and "converted_from" in found[0].message


def test_mode_six_on_a_leg_is_check_5_in_a_converted_release(tmp_path):
    # Spec 7.3 and the brief allow 6 as a main mode; a leg's mode keeps the engine's set.
    r = ex.write_converted_example(tmp_path)
    mutate(r, "legs", CITY, lambda rows: [dict(rows[0], mode="6")] + rows[1:])
    found = chk.check_release(r, "converted")
    assert [(f.check, f.table, f.key) for f in found] == [("5", "legs", "7/1/1")]


def test_converted_profile_reads_no_settings_and_applies_no_limit(tmp_path):
    # Person 241234 drives (mode 3) with car_role empty and its household's car_members empty, and
    # run_facts.json holds no settings: no car_role, limit, round or settings rule speaks.
    r = ex.write_converted_example(tmp_path)
    mutate(r, "persons", CITY, lambda rows: [dict(x, age="10", car_access="0") for x in rows])
    assert chk.check_release(r, "converted") == []


def test_main_prints_findings_and_the_time_oddities_of_a_converted_release(tmp_path, capsys):
    r = ex.write_converted_example(tmp_path)
    assert chk.main([str(r), "--profile", "converted"]) == 0
    out = capsys.readouterr().out.splitlines()
    assert out == ["PASS", "negative departures: 1", "out-of-order departures: 1"]
    assert chk.main([str(r), "--profile", "converted", "--json"]) == 0
    assert json.loads(capsys.readouterr().out) == {
        "findings": [], "time_oddities": {"negative_departures": 1, "out_of_order_departures": 1}}
    mutate(r, "trips", CITY, lambda rows: [dict(x, from_seq="1", to_seq="2") if x["person_id"] == "7" else x
                                           for x in rows])
    assert chk.main([str(r), "--profile", "converted"]) == 1
    out = capsys.readouterr().out.splitlines()
    assert out[0].startswith("check 4 trips 13101 7: 2 trips have from_seq 1")
    assert out[-3:] == ["FAIL (1 findings)", "negative departures: 1", "out-of-order departures: 1"]


def test_main_on_a_broken_converted_release_exits_1_without_raising(tmp_path, capsys):
    r = ex.write_converted_example(tmp_path)
    (r / "stays" / "13" / "stays_13101.csv").write_bytes(b"not,a,stays,file\n")
    assert chk.main([str(r), "--profile", "converted", "--json"]) == 1
    result = json.loads(capsys.readouterr().out)
    assert result["findings"] and result["time_oddities"] == {"negative_departures": 0,
                                                              "out_of_order_departures": 0}


def test_main_renders_an_empty_field_as_a_dash(tmp_path, capsys):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts.update(layout="other"))
    assert chk.main([str(r), "--profile", "engine"]) == 1
    assert capsys.readouterr().out.splitlines()[0].startswith("check 1 - - run_facts.json: layout is 'other'")


@pytest.mark.parametrize("argv", [[], ["{r}"], ["{r}", "--profile", "other"],
                                  ["{r}", "--profile", "converted", "--same-people-as", "{r}"]])
def test_main_usage_errors_exit_2(tmp_path, capsys, argv):
    # --same-people-as under converted is a usage error: check 8 does not run there, so a PASS would claim it.
    r = ex.write_converted_example(tmp_path)
    assert chk.main([a.format(r=r) for a in argv]) == 2
    assert capsys.readouterr().out == ""


# ---- final whole-branch review fixes (Important 2, Medium 3-7, the same_people_as ruling) ----------------

import subprocess
import sys
from pathlib import Path


def test_mode_six_on_a_trip_and_its_one_leg_passes_in_a_converted_release(tmp_path):
    # Spec 7.3: a converted trip's one leg holds the old row, so a mix row gives trip mode 6 and leg mode 6.
    r = ex.write_converted_example(tmp_path)
    mutate(r, "trips", CITY, lambda rows: [dict(x, mode="6") if (x["person_id"], x["seq"]) == ("7", "1") else x
                                           for x in rows])
    mutate(r, "legs", CITY, lambda rows: [dict(x, mode="6") if (x["person_id"], x["trip_seq"]) == ("7", "1") else x
                                          for x in rows])
    assert chk.check_release(r, "converted") == []


def test_mode_six_on_a_trip_and_its_leg_is_still_check_5_in_an_engine_release(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(E, {"mode": "6"}, seq=1))
    mutate(r, "legs", CITY, where(E, {"mode": "6"}, trip_seq=1))
    found = chk.check_release(r, "engine")
    assert {(f.table, f.key) for f in found if f.check == "5"} >= {("trips", f"{E}/1"), ("legs", f"{E}/1/1")}


@pytest.mark.parametrize("step", ["converted", "other"])
def test_engine_profile_takes_trip_step_plain_or_routed_only(tmp_path, step):
    # An engine release relabelled "converted" (no converted_from) would otherwise pass and drop the
    # plain-step rail-hours rule without a word.
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts.update(trip_step=step))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("1", "run_facts.json")] and "trip_step" in found[0].message


@pytest.mark.parametrize("step", ["plain", "routed"])
def test_converted_profile_takes_trip_step_converted_only(tmp_path, step):
    r = ex.write_converted_example(tmp_path)
    edit_facts(r, lambda facts: facts.update(trip_step=step))
    found = [f for f in chk.check_release(r, "converted") if (f.check, f.key) == ("1", "run_facts.json")]
    assert len(found) == 1 and "trip_step" in found[0].message and "converted profile" in found[0].message


def test_converted_ids_in_text_order_are_check_1(tmp_path):
    # Review focus 3 on the checker side: "10" < "241234" < "7" as text, but ids sort as numbers.
    r = ex.write_converted_example(tmp_path)
    mutate(r, "persons", CITY, lambda rows: sorted(rows, key=lambda x: x["person_id"]))
    found = chk.check_release(r, "converted")
    assert [(f.check, f.table) for f in found] == [("1", "persons")] and "not sorted" in found[0].message


def test_a_14_digit_id_beside_short_ids_sorted_as_numbers_passes(tmp_path):
    # The converted example with person 241234 renamed to a 14-digit id in every table that names it: one
    # persons file then holds 7, 10 and 13101000000301, sorted as numbers (as text, "10" < "131..." < "7").
    r = ex.write_converted_example(tmp_path)
    big = "13101000000301"
    for table in ("persons", "days", "stays", "trips", "legs"):
        mutate(r, table, CITY, lambda rows: [dict(x, person_id=big) if x["person_id"] == "241234" else x
                                             for x in rows])
    with open(r / "persons" / "13" / "persons_13101.csv", newline="", encoding="utf-8") as f:
        assert [row["person_id"] for row in csv.DictReader(f)] == ["7", "10", big]
    assert chk.check_release(r, "converted") == []


def offer_of_b(**change):
    """An unchosen rail offer for person B's trip 1 (mode 4), option 1, beside the chosen one as option 2."""
    common = {"person_id": str(B), "trip_seq": "1", "car_role": "", "cost": "700.0", "time_s": "2400"}
    return [dict(dict(common, option="1", mode="4", fare="200.0", n_stations="3", chosen="0"), **change),
            dict(common, option="2", mode="4", fare="180.0", n_stations="3", chosen="1")]


def test_rail_offers_with_fare_and_n_stations_pass(tmp_path):
    r = build_example(tmp_path)
    make_routed(r, offer_of_b() + offers_of_c())
    assert checks(r) == []


def test_offer_of_mode_6_is_check_4(tmp_path):
    r = build_example(tmp_path)
    make_routed(r, offer_of_b(mode="6") + offers_of_c())
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "offers", f"{B}/1/1")]
    assert "mode 6" in found[0].message


def test_offer_car_role_is_filled_exactly_on_car(tmp_path):
    r = build_example(tmp_path / "a")
    make_routed(r, [dict(x, car_role="driver") if x["option"] == "2" else x for x in offers_of_c()])
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("4", f"{C}/1/2")] and "car_role" in found[0].message
    r = build_example(tmp_path / "b")
    make_routed(r, offers_of_c() + [dict(offers_of_c()[0], option="3", car_role="", chosen="0")])
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("4", f"{C}/1/3")] and "car_role" in found[0].message


def test_offer_fare_and_n_stations_are_filled_exactly_on_rail_and_bus(tmp_path):
    for name, change in (("walk-fare", None), ("rail-no-fare", {"fare": ""}), ("rail-no-stations", {"n_stations": ""})):
        r = build_example(tmp_path / name)
        if change is None:  # a walk offer with fare and n_stations filled
            offers = offer_of_b() + [dict(x, fare="100.0", n_stations="2") if x["option"] == "2" else x
                                     for x in offers_of_c()]
            key = f"{C}/1/2"
        else:
            offers = offer_of_b(**change) + offers_of_c()
            key = f"{B}/1/1"
        make_routed(r, offers)
        found = chk.check_release(r, "engine")
        assert [(f.check, f.key) for f in found] == [("4", key)], name
        assert "fare" in found[0].message and "n_stations" in found[0].message, name


@pytest.mark.parametrize("column", ["car_access", "bicycle"])
def test_person_flag_other_than_0_or_1_is_check_1(tmp_path, column):
    r = build_example(tmp_path)
    mutate(r, "persons", CITY, only(A, **{column: "2"}))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("1", "persons", str(A))]
    assert f"{column} 2 is not 0 or 1" in found[0].message


def test_empty_bicycle_in_a_converted_release_is_not_a_finding(tmp_path):
    # The converted example leaves bicycle empty everywhere (nullable there); car_access 0/1 is filled.
    r = ex.write_converted_example(tmp_path)
    assert chk.check_release(r, "converted") == []
    mutate(r, "persons", CITY, lambda rows: [dict(x, car_access="3") if x["person_id"] == "7" else x for x in rows])
    found = chk.check_release(r, "converted")
    assert [(f.check, f.key) for f in found] == [("1", "7")] and "car_access 3" in found[0].message


@pytest.mark.parametrize("profile", ["engine", "converted"])
def test_checker_runs_by_path_from_another_folder(tmp_path, profile):
    # The way gufm runs it: by path, from its own working folder, without -I (sibling modules are imported
    # from the script's folder).
    write = ex.write_example if profile == "engine" else ex.write_converted_example
    release = write(tmp_path / "releases")
    script = Path(chk.__file__).resolve()
    elsewhere = tmp_path / "elsewhere"
    elsewhere.mkdir()
    done = subprocess.run([sys.executable, "-B", str(script), str(release), "--profile", profile],
                          cwd=elsewhere, capture_output=True, text=True, timeout=120, check=False)
    assert done.returncode == 0, done.stderr
    assert "PASS" in done.stdout.splitlines()


def test_same_people_as_under_the_converted_profile_is_a_value_error(tmp_path):
    # A bad argument, not a bad release: check 8 does not apply to converted releases, and silence would
    # read as a pass.
    r = ex.write_converted_example(tmp_path)
    with pytest.raises(ValueError, match="same_people_as"):
        chk.check_release(r, "converted", same_people_as=r)


def test_unknown_profile_is_a_value_error(tmp_path):
    with pytest.raises(ValueError):
        chk.check_release(build_example(tmp_path), "routed")


# ---- cross-harness review (Codex) fixes: C1a, C2, C3, C4, C5, C6, C10 -------------------------------------

def test_fallback_1_is_check_4_in_a_converted_release(tmp_path):
    # C1a, spec 7.3: a converted release has fallback 0 on every trip.
    r = ex.write_converted_example(tmp_path)
    mutate(r, "trips", CITY, lambda rows: [dict(x, fallback="1") if (x["person_id"], x["seq"]) == ("7", "1") else x
                                           for x in rows])
    found = chk.check_release(r, "converted")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "trips", "7/1")]
    assert "fallback 1" in found[0].message and "converted" in found[0].message


def test_a_trip_after_midnight_must_reach_home(tmp_path):
    # C2, spec 6.2: only the trip home may arrive after midnight. Person D's last trip (shop -> home, arriving
    # at 87300) is sent to D's school instead: stay 4 becomes purpose 3, place_kind school at D's anchor; the
    # trip's leg ends there and its straight_m is the shop-to-school distance (732.5 m, as D's trip 2). The
    # round then no longer ends at home, so no rule of check 5 reads it, and only the new rule speaks.
    r = build_example(tmp_path)
    school = {"lon": "139.7620000", "lat": "35.7000000"}
    mutate(r, "stays", CITY, where(D, dict(school, purpose="3", place_kind="school"), seq=4))
    mutate(r, "legs", CITY, where(D, {"to_lon": school["lon"], "to_lat": school["lat"]}, trip_seq=3))
    mutate(r, "trips", CITY, where(D, {"straight_m": "732.5"}, seq=3))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "trips", f"{D}/3")]
    assert "arr_s 87300" in found[0].message and "home" in found[0].message


def test_no_failure_counts_is_check_6(tmp_path):
    # C3: every city with a persons file has its failure counts.
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts.update(counts={}))
    assert checks(r) == ["6"]


def test_negative_failure_count_is_check_6(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts.update(counts={CITY: {"failures": {"no_destination": -1}}},
                                             limits={"no_destination": 2}))
    assert checks(r) == ["6"]


def test_negative_limit_is_check_6(tmp_path):
    # A limit with no count of its reason: every limit is a whole number of 0 or more on its own.
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts.update(limits={"no_destination": -1}))
    assert checks(r) == ["6"]


def test_release_folder_that_cannot_be_stat_is_check_1_not_an_exception(tmp_path, monkeypatch):
    # C4: a folder whose stat is refused (an unreadable parent, say) is a check-1 finding; FileNotFoundError
    # is kept for a path that does not exist.
    r = build_example(tmp_path)
    real_stat, real_is_dir = Path.stat, Path.is_dir

    def refused(name, real):
        def patched(self, *args, **kwargs):
            if self == r:
                raise PermissionError(13, "Permission denied", str(self))
            return real(self, *args, **kwargs)
        return patched

    monkeypatch.setattr(Path, "stat", refused("stat", real_stat))
    monkeypatch.setattr(Path, "is_dir", refused("is_dir", real_is_dir))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("1", "")] and "Permission denied" in found[0].message
    with pytest.raises(FileNotFoundError):
        chk.check_release(tmp_path / "nope", "engine")


@pytest.mark.parametrize("time_s", ["-1", "108001"])  # max_time_s is 108000 in the example
def test_offer_time_s_outside_0_to_max_time_s_is_check_4(tmp_path, time_s):
    # C5: the time bound applies to every row, offers' time_s included.
    r = build_example(tmp_path)
    make_routed(r, [dict(x, time_s=time_s) if x["option"] == "2" else x for x in offers_of_c()])
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "offers", f"{C}/1/2")]
    assert f"time_s {time_s}" in found[0].message


def test_a_leg_between_two_points_takes_time(tmp_path):
    # C6, spec 4.2: a leg may take no time only where its two points are the same.
    r = build_example(tmp_path)
    b_leg(r, 1, 1, arr_s="27000")
    b_leg(r, 1, 2, dep_s="27000")
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "legs", f"{B}/1/1")]
    assert "no time" in found[0].message


def test_the_leg_of_a_car_trip_carries_the_trips_role_says_so(tmp_path):
    # C10 (a): only the trip/leg car_role equality rule speaks. Person C (42, car_access 1) drives; the leg
    # says motorbike, which C may ride (motorbike_age 16), so no limit or round rule fires.
    r = build_example(tmp_path)
    mutate(r, "legs", CITY, where(C, {"car_role": "motorbike"}, trip_seq=1))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("5", "legs", f"{C}/1/1")]
    assert "the leg carries the trip's" in found[0].message


def test_same_people_fails_when_a_household_file_differs(tmp_path):
    # C10 (b), review focus 5: check 8 compares the households files too.
    r1, r2 = build_example(tmp_path / "a"), build_example(tmp_path / "b")
    mutate(r2, "households", CITY, household("13101_1", family_type="3"))
    assert "8" in checks(r1, same_people_as=r2)


def test_a_path_the_os_cannot_take_is_not_a_folder(tmp_path):
    # C4 follow-up: is_dir() read such a path as "not a folder"; the one stat must keep that, not raise ValueError.
    with pytest.raises(FileNotFoundError):
        chk.check_release(Path(str(tmp_path / "a") + "\0b"), "engine")


# ---- after the S0 review: rules B1 to B4 of the plan owner's ruling (4 Dec) --------------------------------

def test_fallback_on_an_outbound_trip_is_check_4(tmp_path):
    # B1, spec 4.2 trips.fallback and 6.1: the fallback is the trip home's. E's trip 1 goes to school.
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(E, {"fallback": "1"}, seq=1))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "trips", f"{E}/1")]
    assert "fallback 1" in found[0].message and "'school'" in found[0].message


def test_offers_on_a_fallback_trip_home_are_still_check_4(tmp_path):
    # B1 keeps the offers rule: C's trip 2 reaches home, so only the offers rule speaks.
    r = build_example(tmp_path)
    make_routed(r, [dict(x, trip_seq="2") for x in offers_of_c()])
    mutate(r, "trips", CITY, where(C, {"fallback": "1"}, seq=2))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "offers", f"{C}/2")]
    assert "offers rows for a fallback trip" in found[0].message


def b_trip_1_legs(r, trip_mode, *legs):
    """Give person B's trip 1 (home -> office, 27000 -> 29400) the main mode trip_mode and these legs, each
    (mode, from point, to point, dep_s, arr_s); stays and straight_m are left as they are."""
    def deg(point):
        return {"lon": f"{point[0]:.7f}", "lat": f"{point[1]:.7f}"}

    rows = [{"person_id": str(B), "trip_seq": "1", "leg_seq": str(i), "mode": str(mode), "car_role": "",
             "from_lon": deg(start)["lon"], "from_lat": deg(start)["lat"], "to_lon": deg(end)["lon"],
             "to_lat": deg(end)["lat"], "dep_s": str(dep), "arr_s": str(arr)}
            for i, (mode, start, end, dep, arr) in enumerate(legs, 1)]

    def replace(old):
        kept = [x for x in old if (x["person_id"], x["trip_seq"]) != (str(B), "1")]
        return sorted(kept + rows, key=lambda x: (int(x["person_id"]), int(x["trip_seq"]), int(x["leg_seq"])))

    mutate(r, "legs", CITY, replace)
    mutate(r, "trips", CITY, where(B, {"mode": str(trip_mode), "n_legs": str(len(legs))}, seq=1))


ONE_LEG = ((ex.HOME_2, ex.OFFICE_B, 27000, 29400),)
TWO_LEGS = ((ex.HOME_2, ex.STATION_NEAR_HOME_B, 27000, 27600), (ex.STATION_NEAR_HOME_B, ex.OFFICE_B, 27600, 29400))


def b_shape_findings(r):
    found = without_no_bound_findings(r)
    assert [(f.check, f.table, f.key) for f in found] == [("4", "trips", f"{B}/1")], found
    return found[0].message


def test_one_leg_train_trip_is_check_4(tmp_path):
    # B2, spec 4.2 Legs: a rail trip has access, rail and egress legs.
    r = build_example(tmp_path)
    b_trip_1_legs(r, 4, (4,) + ONE_LEG[0])
    assert "[4]" in b_shape_findings(r)


def test_two_leg_train_trip_is_check_4(tmp_path):
    r = build_example(tmp_path)
    b_trip_1_legs(r, 4, (1,) + TWO_LEGS[0], (4,) + TWO_LEGS[1])
    assert "[1, 4]" in b_shape_findings(r)


def test_train_trip_whose_first_leg_is_rail_is_check_4(tmp_path):
    r = build_example(tmp_path)
    b_leg(r, 1, 1, mode="4")
    assert "[4, 4, 1]" in b_shape_findings(r)


def test_car_leg_to_the_station_is_a_first_or_last_leg(tmp_path):
    r = build_example(tmp_path)
    give_b_a_car(r)
    b_leg(r, 1, 1, mode="3", car_role="driver")
    b_leg(r, 2, 3, mode="3", car_role="driver")
    assert checks(r) == []


def test_one_leg_bus_trip_passes_in_a_plain_release_only(tmp_path):
    # Spec 4.2: a plain-step bus trip has one leg until enhancement 7; a routed bus trip has stops.
    r = build_example(tmp_path)
    b_trip_1_legs(r, 5, (5,) + ONE_LEG[0])
    assert checks(r) == []
    make_routed(r)
    assert "[5]" in b_shape_findings(r)


def test_plain_bus_trip_of_access_bus_and_egress_passes(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(B, {"mode": "5"}, seq=1))
    b_leg(r, 1, 2, mode="5")
    assert checks(r) == []


def test_plain_two_leg_bus_trip_is_check_4(tmp_path):
    r = build_example(tmp_path)
    b_trip_1_legs(r, 5, (1,) + TWO_LEGS[0], (5,) + TWO_LEGS[1])
    assert "[1, 5]" in b_shape_findings(r)


def test_train_trip_whose_last_leg_is_rail_is_check_4(tmp_path):
    r = build_example(tmp_path)
    b_leg(r, 1, 3, mode="4")
    assert "[1, 4, 4]" in b_shape_findings(r)


def test_community_bus_trip_takes_the_bus_shape(tmp_path):
    # B2 names mode 7 with mode 5: one leg on the plain step, or access, community bus and egress.
    r = build_example(tmp_path / "a")
    b_trip_1_legs(r, 7, (7,) + ONE_LEG[0])
    assert without_no_bound_findings(r) == []  # a mode 7 leg has no speed bound: its own finding, tested below
    r = build_example(tmp_path / "b")
    b_trip_1_legs(r, 7, (1,) + TWO_LEGS[0], (7,) + TWO_LEGS[1])
    assert "[1, 7]" in b_shape_findings(r)


def test_one_leg_rail_fallback_trip_home_passes(tmp_path):
    # Spec 6.1 (binding where the ruling is silent): a fallback trip has one leg, of the round's main mode, so a
    # rail fallback home has no access or egress leg. B's trip 2 (office -> home) becomes one rail leg.
    r = build_example(tmp_path)

    def one_rail_leg(rows):
        kept = [x for x in rows if (x["person_id"], x["trip_seq"]) != (str(B), "2")]
        legs = [x for x in rows if (x["person_id"], x["trip_seq"]) == (str(B), "2")]
        merged = dict(legs[0], mode="4", to_lon=legs[-1]["to_lon"], to_lat=legs[-1]["to_lat"],
                      arr_s=legs[-1]["arr_s"])
        return sorted(kept + [merged], key=lambda x: (int(x["person_id"]), int(x["trip_seq"]), int(x["leg_seq"])))

    mutate(r, "legs", CITY, one_rail_leg)
    mutate(r, "trips", CITY, where(B, {"n_legs": "1"}, seq=2))
    found = chk.check_release(r, "engine")  # not a fallback: the three-leg shape applies
    assert [(f.check, f.table, f.key) for f in found] == [("4", "trips", f"{B}/2")] and "[4]" in found[0].message
    mutate(r, "trips", CITY, where(B, {"fallback": "1"}, seq=2))
    assert checks(r) == []


@pytest.mark.parametrize("mode", [4, 5, 7])
def test_fallback_rail_or_bus_trip_with_three_legs_is_check_4(tmp_path, mode):
    # Codex C-B1, spec 6.1: a fallback trip has one leg. B's trip 2 (office -> home) keeps its access, main and
    # egress legs (valid when not a fallback, the plain step's bus allowance included) and becomes a fallback.
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(B, {"mode": str(mode)}, seq=2))
    b_leg(r, 2, 2, mode=str(mode))
    assert without_no_bound_findings(r) == []  # mode 7 has no speed bound: its own finding, tested below
    mutate(r, "trips", CITY, where(B, {"fallback": "1"}, seq=2))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "trips", f"{B}/2")], found
    assert "exactly one leg" in found[0].message and f"[1, {mode}, 1]" in found[0].message


def test_fallback_trip_whose_one_leg_is_not_of_its_mode_is_check_4(tmp_path):
    # Codex C-B1, spec 6.1: the one leg of a fallback trip is of the trip's own mode. B's trip 2 (rail, office ->
    # home, 64800 -> 67200) becomes one walk leg from the office to home.
    r = build_example(tmp_path)

    def one_walk_leg(rows):
        kept = [x for x in rows if (x["person_id"], x["trip_seq"]) != (str(B), "2")]
        legs = [x for x in rows if (x["person_id"], x["trip_seq"]) == (str(B), "2")]
        merged = dict(legs[0], mode="1", to_lon=legs[-1]["to_lon"], to_lat=legs[-1]["to_lat"],
                      arr_s=legs[-1]["arr_s"])
        return sorted(kept + [merged], key=lambda x: (int(x["person_id"]), int(x["trip_seq"]), int(x["leg_seq"])))

    mutate(r, "legs", CITY, one_walk_leg)
    mutate(r, "trips", CITY, where(B, {"n_legs": "1", "fallback": "1"}, seq=2))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "trips", f"{B}/2")], found
    assert "exactly one leg" in found[0].message and "mode 4" in found[0].message and "[1]" in found[0].message


def test_missing_road_routes_used_is_check_5(tmp_path):
    # B4: read on the plain step, as train_service_start_s; a missing setting is a finding, and the route_m rule
    # that reads it is then not applied.
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts["settings"].pop("road_routes_used"))
    mutate(r, "trips", CITY, where(C, {"route_m": "2100.0"}, seq=1))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("5", "run_facts.json")] and "road_routes_used" in found[0].message


@pytest.mark.parametrize("value", ["false", 0, 1, None])
def test_road_routes_used_that_is_not_true_or_false_is_check_5(tmp_path, value):
    r = build_example(tmp_path)
    set_settings(road_routes_used=value)(r)
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("5", "run_facts.json")]
    assert f"settings.road_routes_used is {value!r}; expected true or false" in found[0].message


def test_route_m_in_a_plain_release_needs_road_routes_used(tmp_path):
    # B4, spec 4.2 Distances: route_m is empty in plain releases until enhancement 8 is in.
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(C, {"route_m": "2100.0"}, seq=1))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "trips", f"{C}/1")]
    assert "route_m 2100.0" in found[0].message and "settings.road_routes_used" in found[0].message
    set_settings(road_routes_used=True)(r)
    assert checks(r) == []


def test_road_routes_used_true_keeps_the_rail_and_fallback_rules(tmp_path):
    r = build_example(tmp_path)
    set_settings(road_routes_used=True)(r)
    mutate(r, "trips", CITY, where(B, {"route_m": "3000.0"}, seq=1))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("4", f"{B}/1")] and "uses no road route" in found[0].message


def test_road_routes_used_true_keeps_the_fallback_rule_on_a_car_trip_home(tmp_path):
    # Codex C-B2: the fallback route_m rule, on a trip that is not rail or bus. C's trip 2 (work -> home, car as
    # driver, one car leg) becomes a fallback with a filled route_m.
    r = build_example(tmp_path)
    set_settings(road_routes_used=True)(r)
    mutate(r, "trips", CITY, where(C, {"fallback": "1"}, seq=2))
    assert checks(r) == []
    mutate(r, "trips", CITY, where(C, {"route_m": "2100.0"}, seq=2))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("4", "trips", f"{C}/2")], found
    assert "route_m 2100.0 on a fallback trip" in found[0].message


def test_routed_release_reads_no_road_routes_used(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts["settings"].pop("road_routes_used"))
    make_routed(r)
    mutate(r, "trips", CITY, where(C, {"route_m": "2100.0"}, seq=1))
    assert checks(r) == []


# ---- symbolic links: a release holds none (gufm S1 reader review, 2026-12-05) ------------------------------
# A linked folder escaped the manifest's walk (os.walk does not enter it) while the table reads followed it,
# so a table from outside the release, left out of MANIFEST.sha256, passed. Now any link inside the release is
# a check-1 finding and the later checks are skipped, so nothing outside the release is read.

def _drop_from_manifest(release_dir, prefix):
    m = release_dir / chk.MANIFEST
    m.write_text("".join(line + "\n" for line in m.read_text().splitlines() if not line[66:].startswith(prefix)))


def test_linked_prefecture_folder_outside_the_manifest_is_check_1(tmp_path):
    r = build_example(tmp_path / "release")
    outside = tmp_path / "outside"
    outside.mkdir()
    (r / "stays" / "13").rename(outside / "13")
    (r / "stays" / "13").symlink_to(outside / "13", target_is_directory=True)
    _drop_from_manifest(r, "stays/")
    (outside / "13" / "stays_13101.csv").write_text("garbage\n")  # read through the link, it would be a finding
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("1", "stays/13")], found
    assert "symbolic link" in found[0].message


@pytest.mark.parametrize("rel", ["stays/13/stays_13101.csv", "run_facts.json", "MANIFEST.sha256"])
def test_linked_file_is_check_1_even_with_a_true_manifest(tmp_path, rel):
    r = build_example(tmp_path / "release")
    outside = tmp_path / "outside"
    outside.mkdir()
    (r / rel).rename(outside / "copy")
    (r / rel).symlink_to(outside / "copy")
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("1", rel)], found
    assert "symbolic link" in found[0].message


def test_linked_table_folder_and_dangling_link_are_each_check_1(tmp_path):
    r = build_example(tmp_path / "release")
    outside = tmp_path / "outside"
    outside.mkdir()
    (r / "stays").rename(outside / "stays")
    (r / "stays").symlink_to(outside / "stays", target_is_directory=True)
    (r / "trips" / "13" / "trips_13102.csv").symlink_to(tmp_path / "nowhere.csv")
    found = chk.check_release(r, "engine")
    assert sorted((f.check, f.key) for f in found) == [("1", "stays"), ("1", "trips/13/trips_13102.csv")], found


def test_release_folder_given_through_a_link_is_checked_as_usual(tmp_path):
    # Only links inside the release are refused; the path the caller passes may itself be a link.
    r = build_example(tmp_path / "release")
    alias = tmp_path / "current"
    alias.symlink_to(r, target_is_directory=True)
    assert chk.check_release(alias, "engine") == []


def test_converted_release_with_a_link_is_refused_and_its_departures_not_counted(tmp_path, capsys):
    r = ex.write_converted_example(tmp_path / "release")
    outside = tmp_path / "outside"
    outside.mkdir()
    (r / "stays" / "13").rename(outside / "13")
    (r / "stays" / "13").symlink_to(outside / "13", target_is_directory=True)
    assert [(f.check, f.key) for f in chk.check_release(r, "converted")] == [("1", "stays/13")]
    assert chk.count_time_oddities(r) is None  # counted through the link, these would be 1 and 1
    assert chk.main([str(r), "--profile", "converted", "--json"]) == 1
    assert json.loads(capsys.readouterr().out)["time_oddities"] is None


def test_junction_is_check_1_and_not_walked_into(tmp_path, monkeypatch):
    # A Windows junction is not a symbolic link to os.path.islink; it is faked here, as macOS and Linux have none.
    r = build_example(tmp_path / "release")
    junction = r / "stays" / "13"
    inside = junction / "stays_13101.csv"  # faked as a junction too: seen only if the scan walks into stays/13
    real_isjunction = getattr(chk.os.path, "isjunction", lambda _: False)
    monkeypatch.setattr(chk.os.path, "isjunction", lambda p: Path(p) in (junction, inside) or real_isjunction(p),
                        raising=False)
    found = chk.check_release(r, "engine")
    assert [(f.check, f.key) for f in found] == [("1", "stays/13")], found
    assert "junction" in found[0].message


def test_junction_is_found_without_isjunction_by_its_reparse_tag(tmp_path, monkeypatch):
    # Python before 3.12 on Windows: no os.path.isjunction; a junction's lstat carries the mount-point tag.
    r = build_example(tmp_path / "release")
    junction = r / "stays" / "13"
    monkeypatch.delattr(chk.os.path, "isjunction", raising=False)
    real_lstat = chk.os.lstat

    def lstat(p, *args, **kw):
        if Path(p) == junction:
            return types.SimpleNamespace(st_mode=stat.S_IFDIR | 0o755, st_reparse_tag=0xA0000003)
        return real_lstat(p, *args, **kw)

    monkeypatch.setattr(chk.os, "lstat", lstat)
    assert [(f.check, f.key) for f in chk.check_release(r, "engine")] == [("1", "stays/13")]


def test_release_folder_that_cannot_be_listed_is_refused_before_any_read(tmp_path, restore_modes):
    # Agy review of a32c700: a release folder one may enter but not list hid its links from the scan, while the
    # reads open run_facts.json, the table folders and the manifest by name.
    r = build_example(tmp_path / "release")
    (r / "run_facts.json").rename(tmp_path / "outside.json")
    (r / "run_facts.json").symlink_to(tmp_path / "outside.json")
    os.chmod(r, stat.S_IXUSR)
    restore_modes.append(r)
    found = chk.check_release(r, "engine")
    assert len(found) == 1 and found[0].check == "1" and "cannot be listed" in found[0].message, found
    assert chk.count_time_oddities(r) is None


def test_converted_release_with_a_link_prints_no_counts(tmp_path, capsys):
    r = ex.write_converted_example(tmp_path / "release")
    (r / "stays" / "13" / "stays_13101.csv").rename(tmp_path / "outside.csv")
    (r / "stays" / "13" / "stays_13101.csv").symlink_to(tmp_path / "outside.csv")
    assert chk.main([str(r), "--profile", "converted"]) == 1
    out = capsys.readouterr().out
    assert "FAIL (1 findings)" in out and "departures" not in out


# ---- S2-fix: persons.anchor_gcode (North, 7 Dec 2026) ------------------------------------------------------

def test_anchor_gcode_filled_without_anchor_type_is_check_1(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "persons", CITY, only(A, anchor_gcode="13101"))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("1", "persons", str(A))]
    assert "anchor_gcode '13101'" in found[0].message and "anchor_type is empty" in found[0].message


def test_anchor_gcode_empty_with_anchor_type_is_check_1(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "persons", CITY, only(B, anchor_gcode=""))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("1", "persons", str(B))]
    assert "anchor_gcode is empty" in found[0].message and "'work'" in found[0].message


@pytest.mark.parametrize("bad_gcode", ["1310", "131010", "1310a", " 13101"])
def test_anchor_gcode_not_five_digits_is_check_1(tmp_path, bad_gcode):
    r = build_example(tmp_path)
    mutate(r, "persons", CITY, only(B, anchor_gcode=bad_gcode))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("1", "persons", str(B))]
    assert "5-digit municipality code" in found[0].message


def test_anchor_gcode_in_another_municipality_passes(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "persons", CITY, only(B, anchor_gcode="13102"))
    assert chk.check_release(r, "engine") == []


def test_converted_anchor_gcode_filled_without_anchor_type_is_check_1(tmp_path):
    r = ex.write_converted_example(tmp_path)
    mutate(r, "persons", CITY, lambda rows: [dict(x, anchor_gcode="13101") if x["person_id"] == "7" else x
                                             for x in rows])
    found = chk.check_release(r, "converted")
    assert [(f.check, f.table, f.key) for f in found] == [("1", "persons", "7")]
    assert "anchor_gcode '13101'" in found[0].message


def _check_1_messages(release, profile="engine"):
    return [x for x in chk.check_release(release, profile) if x.check == "1"]

def test_a_release_missing_an_expected_city_is_a_check_1_finding(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda f: f.update(cities_expected=["13101", "13102"]))
    found = _check_1_messages(r)
    assert [x.city for x in found] == ["13102"]
    assert "13102" in found[0].message and "persons" in found[0].message

def test_a_city_in_the_files_but_not_expected_is_a_check_1_finding(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda f: f.update(cities_expected=["13102"]))
    found = _check_1_messages(r)
    assert sorted(x.city for x in found) == ["13101", "13102"]

@pytest.mark.parametrize("value", [None, [], "13101", ["13101", 13102], ["1310"]])
def test_cities_expected_that_is_missing_or_malformed_is_a_check_1_finding(tmp_path, value):
    r = build_example(tmp_path)
    if value is None:
        edit_facts(r, lambda f: f.pop("cities_expected"))
    else:
        edit_facts(r, lambda f: f.update(cities_expected=value))
    found = [x for x in _check_1_messages(r) if "cities_expected" in x.message]
    assert found and found[0].key == "run_facts.json"


# ---- Task 2: speed and age bounds on a plain release (owner's decision D1) ---------------------------------

def _leg_speed(release, person, trip_seq, leg_seq=1):
    """Straight metres per second of one legs row of the example, as the rule computes it."""
    import tables_distance
    from tables_helpers import _read, _table_file
    for row in _read(_table_file(release, "legs", CITY))[1]:
        if (row["person_id"], row["trip_seq"], row["leg_seq"]) == (str(person), str(trip_seq), str(leg_seq)):
            metres = tables_distance.straight_m(float(row["from_lon"]), float(row["from_lat"]),
                                                float(row["to_lon"]), float(row["to_lat"]))
            return metres / (int(row["arr_s"]) - int(row["dep_s"]) + 1), metres, int(row["arr_s"]) - int(row["dep_s"]) + 1
    raise AssertionError("no such leg")


def _set_bound(release, mode, value):
    edit_facts(release, lambda facts: facts["settings"]["max_speed_mps"].update({str(mode): value}))


def _bus_trip_for_e(r):
    mutate(r, "trips", CITY, where(E, {"mode": "5"}, seq=1))
    mutate(r, "legs", CITY, where(E, {"mode": "5"}, trip_seq=1, leg_seq=1))


@pytest.mark.parametrize("mode,person,trip_seq,leg_seq,prepare", [
    (1, B, 1, 1, None),          # walk
    (2, D, 1, 1, None),          # bicycle
    (3, C, 1, 1, None),          # car
    (4, B, 1, 2, None),          # rail leg: the mode-4 bound is the rail check
    (5, E, 1, 1, _bus_trip_for_e),  # bus (plain step: one leg of its mode)
])
def test_a_leg_faster_than_its_mode_bound_is_a_check_4_finding(tmp_path, mode, person, trip_seq, leg_seq, prepare):
    r = build_example(tmp_path)
    if prepare:
        prepare(r)
    assert checks(r) == []
    speed, _metres, _seconds = _leg_speed(r, person, trip_seq, leg_seq)
    _set_bound(r, mode, speed * 0.999)  # the leg is just over its bound
    found = chk.check_release(r, "engine")
    hits = [f for f in found if f.table == "legs" and f.key == f"{person}/{trip_seq}/{leg_seq}"]
    assert [f.check for f in found] == ["4"] * len(found), found
    assert len(hits) == 1 and f"mode {mode}" in hits[0].message and "bound" in hits[0].message, found
    _set_bound(r, mode, speed * 1.001)
    assert not [f for f in chk.check_release(r, "engine") if f.table == "legs"
                and f.key == f"{person}/{trip_seq}/{leg_seq}"]


def test_a_leg_at_exactly_the_bound_passes(tmp_path):
    import math
    r = build_example(tmp_path)
    _speed, metres, seconds = _leg_speed(r, B, 1, 1)
    bound = metres / seconds
    if bound * seconds < metres:  # the rule multiplies; nudge by one ulp if the division rounded down
        bound = math.nextafter(bound, math.inf)
    assert bound * seconds >= metres
    _set_bound(r, 1, bound)
    assert not [f for f in chk.check_release(r, "engine") if f.key == f"{B}/1/1"]


def test_a_fallback_trip_is_exempt_from_the_speed_bound(tmp_path):
    r = build_example(tmp_path)
    _set_bound(r, 4, 0.001)
    key = f"{B}/2/"
    assert [f for f in chk.check_release(r, "engine") if f.check == "4" and f.table == "legs"
            and f.key.startswith(key)]  # control: the same bound flags trip 2 while it is not a fallback
    mutate(r, "trips", CITY, where(B, {"n_legs": "1", "fallback": "1"}, seq=2))
    mutate(r, "legs", CITY, lambda rows: [x for x in rows if not (x["person_id"] == str(B)
                                                                   and x["trip_seq"] == "2" and x["leg_seq"] != "1")])
    mutate(r, "legs", CITY, where(B, {"mode": "4", "from_lon": "139.7752860", "from_lat": "35.6874920",
                                      "to_lon": "139.7450000", "to_lat": "35.6850000"}, trip_seq=2, leg_seq=1))
    assert not [f for f in chk.check_release(r, "engine") if f.table == "legs" and f.key.startswith(key)
                and "bound" in f.message]


def test_a_leg_of_a_mode_with_no_bound_is_a_check_4_finding(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "trips", CITY, where(E, {"mode": "7"}, seq=1))
    mutate(r, "legs", CITY, where(E, {"mode": "7"}, trip_seq=1, leg_seq=1))
    found = [f for f in chk.check_release(r, "engine") if f.check == "4" and "no speed bound" in f.message]
    assert [(f.table, f.key) for f in found] == [("legs", f"{E}/1/1")], found


def test_an_age_over_the_bound_is_a_check_1_finding(tmp_path):
    r = build_example(tmp_path)
    mutate(r, "persons", CITY, only(A, age="106", age_class="85"))
    found = chk.check_release(r, "engine")
    assert [(f.check, f.table, f.key) for f in found] == [("1", "persons", str(A))], found
    assert "106" in found[0].message and "max_age 105" in found[0].message
    mutate(r, "persons", CITY, only(A, age="105", age_class="85"))
    assert checks(r) == []


def test_the_bounds_are_not_applied_to_a_routed_release(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: [facts["settings"].pop("max_age"), facts["settings"].pop("max_speed_mps")])
    from tables_helpers import make_routed
    make_routed(r)
    assert not [f for f in chk.check_release(r, "engine") if "max_age" in f.message or "max_speed" in f.message]


@pytest.mark.parametrize("name", ["max_age", "max_speed_mps"])
def test_a_plain_release_without_a_bound_key_is_a_check_5_finding(tmp_path, name):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts["settings"].pop(name))
    mutate(r, "persons", CITY, only(A, age="106", age_class="85"))  # the rule that reads it is not applied
    found = chk.check_release(r, "engine")
    five = [f for f in found if f.check == "5"]
    assert len(five) == 1 and f"settings.{name}" in five[0].message, found
    if name == "max_age":
        assert [f for f in found if f.check == "1"] == []


@pytest.mark.parametrize("bad", [0, -1.0, "4.25", None, True, float("inf")])
def test_a_malformed_speed_bound_is_one_check_5_finding(tmp_path, bad):
    r = build_example(tmp_path)
    _set_bound(r, 2, bad)
    found = chk.check_release(r, "engine")
    five = [f for f in found if f.check == "5"]
    assert len(five) == 1 and "max_speed_mps" in five[0].message and "2" in five[0].message, found


def test_a_speed_bound_object_missing_a_mode_is_a_check_5_finding_for_that_mode(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts["settings"]["max_speed_mps"].pop("3"))
    five = [f for f in chk.check_release(r, "engine") if f.check == "5"]
    assert len(five) == 1 and "max_speed_mps" in five[0].message and "3" in five[0].message


# ---- check 6: a failure limit that scales with the city's persons (Task 15) ------------------------------

def _rate_facts(count, kept_persons, floor=25, rate=30, **extra):
    """A run_facts.json dict for check 6 alone: one city, one reason with its floor and its rate."""
    facts = {"counts": {CITY: {"failures": {"not_in_time": count}, "kept_persons": kept_persons}},
             "limits": {"not_in_time": floor}, "limit_rates_per_100k": {"not_in_time": rate}}
    facts.update(extra)
    return facts


def _check_6(facts):
    findings = []
    chk._check_failure_counts(facts, {CITY: "persons.csv"}, findings)
    return findings


@pytest.mark.parametrize("count,kept_persons,passes", [
    (25, 100000, True), (30, 100000, True), (31, 100000, False),      # the rate rules: 30 per 100000 = 30
    (25, 10000, True), (26, 10000, False),                            # the floor rules: 3 < 25
    (94, 315369, True), (95, 315369, False),                          # 30 x 315369 / 100000 = 94.6
])
def test_a_rate_raises_the_limit_to_a_share_of_the_citys_persons(count, kept_persons, passes):
    found = _check_6(_rate_facts(count, kept_persons))
    assert (found == []) is passes
    if not passes:
        assert [(f.check, f.city, f.key) for f in found] == [("6", CITY, "not_in_time")]
        message = found[0].message
        for part in (str(count), "25", "30", str(kept_persons), "effective limit"):
            assert part in message


@pytest.mark.parametrize("rate", [-1, 1.5, "30", True, None])
def test_a_rate_that_is_not_a_whole_number_of_0_or_more_is_check_6(rate):
    found = _check_6(_rate_facts(1, 100000, rate=rate))
    assert [f.check for f in found] == ["6"] and "rate" in found[0].message


def test_a_rate_of_zero_leaves_the_floor_alone():
    assert _check_6(_rate_facts(25, 100000, rate=0)) == []
    assert len(_check_6(_rate_facts(26, 100000, rate=0))) == 1


def test_a_rate_for_a_reason_with_no_limit_is_check_6():
    facts = _rate_facts(0, 100000, limits={})
    facts["counts"][CITY]["failures"] = {}
    found = _check_6(facts)
    assert [f.check for f in found] == ["6"] and "floor" in found[0].message


@pytest.mark.parametrize("rates", [[], 30, "x", None])
def test_limit_rates_that_are_not_a_json_object_are_check_6(rates):
    found = _check_6(_rate_facts(0, 100000, limit_rates_per_100k=rates))
    assert [f.check for f in found] == ["6"] and "limit_rates_per_100k" in found[0].message


def test_a_release_without_limit_rates_is_checked_as_before(tmp_path):
    facts = {"counts": {CITY: {"failures": {"not_in_time": 26}}}, "limits": {"not_in_time": 25}}
    assert len(_check_6(facts)) == 1  # over its floor, as ever
    facts["counts"][CITY]["failures"]["not_in_time"] = 25
    assert _check_6(facts) == []      # no limit_rates_per_100k and no kept_persons: no finding
    r = build_example(tmp_path)
    assert "limit_rates_per_100k" not in json.loads((r / "run_facts.json").read_text(encoding="utf-8"))
    assert checks(r) == []


def _with_rate(kept_persons="omit"):
    def edit(facts):
        entry = {"failures": {"not_in_time": 1}}
        if kept_persons != "omit":
            entry["kept_persons"] = kept_persons
        facts.update(counts={CITY: entry}, limits={"not_in_time": 25}, limit_rates_per_100k={"not_in_time": 30})
    return edit


def test_kept_persons_equal_to_the_persons_rows_passes_when_a_rate_applies(tmp_path):
    r = build_example(tmp_path)
    rows = len(next(iter(r.glob("persons/*/persons_*.csv"))).read_text(encoding="utf-8").splitlines()) - 1
    edit_facts(r, _with_rate(rows))
    assert checks(r) == []


@pytest.mark.parametrize("kept_persons", ["omit", 0, 1000, -1, 2.0, "3", True])
def test_kept_persons_that_is_not_the_persons_rows_is_check_6_when_a_rate_applies(tmp_path, kept_persons):
    r = build_example(tmp_path)
    edit_facts(r, _with_rate(kept_persons))
    found = chk.check_release(r, "engine")
    assert [f.check for f in found] == ["6"] and "kept_persons" in found[0].message


def test_a_missing_kept_persons_is_no_finding_when_no_rate_is_in_the_release(tmp_path):
    r = build_example(tmp_path)
    edit_facts(r, lambda facts: facts.update(counts={CITY: {"failures": {"not_in_time": 1}}},
                                             limits={"not_in_time": 25}))
    assert checks(r) == []


# ---- Task 15 fix round 1: check 6 fails closed on an unusable rate ---------------------------------------

@pytest.mark.parametrize("rate,kept_persons", [(-1, 100000), ("30", 100000), (30, None), (30, -5), (30, "x")])
def test_a_count_over_its_floor_is_judged_even_when_the_rate_or_kept_persons_is_unusable(rate, kept_persons):
    found = _check_6(_rate_facts(26, kept_persons, rate=rate))
    assert any("over its limit 25" in f.message for f in found)


def test_a_count_over_its_floor_in_a_city_with_no_persons_file_is_judged_against_the_floor_alone():
    facts = _rate_facts(50, 10000000)  # under the rate times a forged kept_persons: 30 x 10000000 / 100000
    findings = []
    chk._check_failure_counts(facts, {}, findings)  # no city has a persons file
    assert any(f.key == "kept_persons" and "persons file" in f.message for f in findings)
    assert any("over its limit 25" in f.message for f in findings)
    facts["counts"][CITY]["failures"]["not_in_time"] = 25
    findings = []
    chk._check_failure_counts(facts, {}, findings)
    assert [f.key for f in findings] == ["kept_persons"]


def test_a_rate_end_to_end_through_check_release(tmp_path):
    r = build_example(tmp_path)
    rows = len(next(iter(r.glob("persons/*/persons_*.csv"))).read_text(encoding="utf-8").splitlines()) - 1

    def set_count(count):
        edit_facts(r, lambda facts: facts.update(
            counts={CITY: {"failures": {"not_in_time": count}, "kept_persons": rows}},
            limits={"not_in_time": 1}, limit_rates_per_100k={"not_in_time": 100000 * 5 // rows + 100000}))
    # rate x rows / 100000 = 5 + rows, floor 1: effective limit is rows + 5
    set_count(rows + 5)
    assert checks(r) == []
    set_count(rows + 6)
    assert checks(r) == ["6"]
    set_count(2)  # over the floor, under the effective limit
    assert checks(r) == []
