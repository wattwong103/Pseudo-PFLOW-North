import csv
import make_tables_example as ex
from tables_helpers import build_example, A, B, C, D

def rows(release, table, pid=None):
    with open(release / table / "13" / f"{table}_13101.csv", newline="", encoding="utf-8") as f:
        return [r for r in csv.DictReader(f) if pid is None or r["person_id"] == str(pid)]

def test_example_has_five_persons_and_every_one_has_a_day(tmp_path):
    r = build_example(tmp_path)
    assert len(rows(r, "persons")) == 5 and len(rows(r, "days")) == 5

def test_person_a_has_one_stay_and_no_trip(tmp_path):
    r = build_example(tmp_path)
    assert rows(r, "stays", A) == [
        {"person_id": str(A), "seq": "1", "purpose": "1", "lon": "139.7415420", "lat": "35.6824790",
         "place_kind": "home", "place_fallback": "0", "start_s": "0", "end_s": "86400"}]
    assert rows(r, "trips", A) == []

def test_person_b_has_two_rail_trips_of_three_legs(tmp_path):
    r = build_example(tmp_path)
    assert [(t["mode"], t["n_legs"], t["dep_s"], t["arr_s"]) for t in rows(r, "trips", B)] == [
        ("4", "3", "27000", "29400"), ("4", "3", "64800", "67200")]
    assert [l["mode"] for l in rows(r, "legs", B)] == ["1", "4", "1", "1", "4", "1"]
    assert {l["car_role"] for l in rows(r, "legs", B)} == {""}

def test_person_c_has_two_stays_at_one_point_with_no_trip_between(tmp_path):
    r = build_example(tmp_path)
    stays, trips = rows(r, "stays", C), rows(r, "trips", C)
    assert [(s["seq"], s["purpose"]) for s in stays] == [("1", "1"), ("2", "2"), ("3", "500"), ("4", "1")]
    assert (stays[1]["lon"], stays[1]["lat"]) == (stays[2]["lon"], stays[2]["lat"])
    assert [(t["seq"], t["from_seq"], t["to_seq"], t["car_role"]) for t in trips] == [
        ("1", "1", "2", "driver"), ("2", "3", "4", "driver")]
    assert [l["car_role"] for l in rows(r, "legs", C)] == ["driver", "driver"]

def test_person_d_arrives_after_midnight(tmp_path):
    r = build_example(tmp_path)
    assert [(t["mode"], t["dep_s"], t["arr_s"]) for t in rows(r, "trips", D)][-1] == ("2", "85800", "87300")
    assert (rows(r, "stays", D)[-1]["start_s"], rows(r, "stays", D)[-1]["end_s"]) == ("87300", "87300")

def test_plain_example_has_no_offers_folder(tmp_path):
    assert not (build_example(tmp_path) / "offers").exists()

def test_two_builds_have_the_same_manifest(tmp_path):
    a = ex.write_example(tmp_path / "a"); b = ex.write_example(tmp_path / "b")
    assert (a / "MANIFEST.sha256").read_bytes() == (b / "MANIFEST.sha256").read_bytes()

def test_files_use_lf_and_no_bom(tmp_path):
    data = (build_example(tmp_path) / "persons" / "13" / "persons_13101.csv").read_bytes()
    assert b"\r" not in data and not data.startswith(b"\xef\xbb\xbf")


# ---- final review, Important 1: the command line writes both examples ----------------------------------------

def test_main_writes_both_examples_and_prints_both_paths(tmp_path, capsys):
    assert ex.main([str(tmp_path)]) == 0
    plain, converted = tmp_path / ex.EXAMPLE_NAME, tmp_path / ex.CONVERTED_NAME
    assert (plain / "MANIFEST.sha256").is_file() and (converted / "MANIFEST.sha256").is_file()
    assert capsys.readouterr().out.splitlines() == [str(plain), str(converted)]


def test_main_refuses_when_either_example_exists_and_writes_neither(tmp_path, capsys):
    for name, other in ((ex.EXAMPLE_NAME, ex.CONVERTED_NAME), (ex.CONVERTED_NAME, ex.EXAMPLE_NAME)):
        dest = tmp_path / name
        (dest / name).mkdir(parents=True)
        assert ex.main([str(dest)]) == 1
        captured = capsys.readouterr()
        assert captured.out == "" and "error:" in captured.err and name in captured.err
        assert not (dest / other).exists() and list((dest / name).iterdir()) == []
    assert ex.main([str(tmp_path / "again")]) == 0
    capsys.readouterr()
    assert ex.main([str(tmp_path / "again")]) == 1
    assert "error:" in capsys.readouterr().err
