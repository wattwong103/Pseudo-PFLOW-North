import pytest
import tables_schema as ts

def test_tables_are_the_seven_of_the_spec():
    assert ts.TABLES == ("households", "persons", "days", "stays", "trips", "legs", "offers")
    assert set(ts.load_schema("engine")["tables"]) == set(ts.TABLES)

def test_trips_columns_are_in_spec_order_and_have_no_trip_id():
    cols = [c["name"] for c in ts.load_schema("engine")["tables"]["trips"]["columns"]]
    assert cols == ["person_id", "seq", "from_seq", "to_seq", "dep_s", "arr_s", "mode", "car_role",
                    "straight_m", "route_m", "fallback", "n_legs"]

def test_legs_carry_the_car_role_after_the_mode():
    cols = [c["name"] for c in ts.load_schema("engine")["tables"]["legs"]["columns"]]
    assert cols == ["person_id", "trip_seq", "leg_seq", "mode", "car_role", "from_lon", "from_lat",
                    "to_lon", "to_lat", "dep_s", "arr_s"]

def test_persons_carries_anchor_gcode_after_anchor_lat():
    cols = ts.load_schema("engine")["tables"]["persons"]["columns"]
    names = [c["name"] for c in cols]
    idx = names.index("anchor_gcode")
    assert names[idx - 1] == "anchor_lat" and names[idx + 1] == "weight"
    assert cols[idx] == {"name": "anchor_gcode", "type": "str", "unit": "", "nullable": True}

def test_engine_nullable_columns():
    schema = ts.load_schema("engine")
    nullable = {(t, c["name"]) for t, d in schema["tables"].items() for c in d["columns"] if c["nullable"]}
    assert nullable == {("persons", "anchor_type"), ("persons", "anchor_lon"), ("persons", "anchor_lat"),
                        ("persons", "anchor_gcode"),
                        ("trips", "car_role"), ("trips", "route_m"), ("legs", "car_role"), ("offers", "car_role"),
                        ("offers", "fare"), ("offers", "n_stations")}

def test_converted_schema_differs_from_engine_only_in_nullable_flags():
    e, c = ts.load_schema("engine"), ts.load_schema("converted")
    for table in ts.TABLES:
        assert [x["name"] for x in e["tables"][table]["columns"]] == [x["name"] for x in c["tables"][table]["columns"]]
        assert e["tables"][table]["key"] == c["tables"][table]["key"]
    extra = {(t, x["name"]) for t, d in c["tables"].items() for x in d["columns"] if x["nullable"]} - \
            {(t, x["name"]) for t, d in e["tables"].items() for x in d["columns"] if x["nullable"]}
    assert extra == {("households", "car_members"), ("persons", "labor"), ("persons", "role"),
                     ("persons", "age_class"), ("persons", "bicycle"), ("persons", "weight"),
                     ("days", "day_type"), ("days", "dropped_activities"), ("stays", "place_kind"),
                     ("stays", "place_fallback"), ("stays", "start_s"), ("trips", "arr_s"), ("legs", "arr_s")}

def test_parse_cell_reads_a_14_digit_id_as_an_int():
    col = {"name": "person_id", "type": "int", "unit": "", "nullable": False}
    assert ts.parse_cell("13101000019001", col) == 13101000019001

@pytest.mark.parametrize("text", ["", "1.0", "nan", "1e3", "007", "+7", " 7"])
def test_parse_cell_refuses_bad_ints(text):
    with pytest.raises(ValueError):
        ts.parse_cell(text, {"name": "seq", "type": "int", "unit": "", "nullable": False})

def test_parse_cell_gives_none_for_empty_nullable():
    assert ts.parse_cell("", {"name": "route_m", "type": "float", "unit": "m", "nullable": True}) is None

def test_day_type_codes_are_exactly_what_the_engine_returns():
    assert {int(k) for k in ts.load_codes()["day_type"]} == {-1, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 99}

def test_unknown_profile_is_refused():
    with pytest.raises(ValueError):
        ts.load_schema("routed")
