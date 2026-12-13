"""Tests for tables_report.py (S2 Task 14)."""
from __future__ import annotations

import json
from pathlib import Path

import pytest
import tables_report
from make_tables_example import write_example
from tables_helpers import mutate


def test_report_on_the_example(tmp_path):
    release = write_example(tmp_path)
    rep = tables_report.report(release)

    # Five persons, weights 2.0 each -> total weight 10.0; 9 trips total (weighted 18.0).
    # Modes: train 2/9, car 3/9, bicycle 3/9, walk 1/9, bus 0, mix 0, community_bus 0.
    shares = rep["main_mode_share"]
    assert shares["train"] == pytest.approx(2.0 / 9.0)
    assert shares["car"] == pytest.approx(3.0 / 9.0)
    assert shares["bicycle"] == pytest.approx(3.0 / 9.0)
    assert shares["walk"] == pytest.approx(1.0 / 9.0)
    assert shares["bus"] == pytest.approx(0.0)
    assert shares["mix"] == pytest.approx(0.0)
    assert shares["community_bus"] == pytest.approx(0.0)
    assert sum(shares.values()) == pytest.approx(1.0)

    # At home all day: 1 of 5 (person A).
    assert rep["share_at_home_all_day"] == pytest.approx(1.0 / 5.0)

    # Trips per person who goes out: 9 / 4.
    assert rep["trips_per_person_who_goes_out"] == pytest.approx(9.0 / 4.0)

    # Workers (labor 21) with a stay of place_kind 'work': B and C -> 2 / 2 = 1.0.
    assert rep["worker_work_stay_share"] == pytest.approx(1.0)

    # Share of days with a car trip: C and E -> 2 / 5.
    assert rep["share_of_days_with_car_trip"] == pytest.approx(2.0 / 5.0)

    # Car share by age band:
    # 0-17: person E (age 9) has 2 trips (walk, car) -> 1/2
    # 18-39: B (age 35, 2 train) + D (age 20, 3 bike) -> 0/5
    # 40-64: C (age 42, 2 car) -> 2/2 = 1.0
    # 65+: A (age 70, 0 trips) -> None
    by_age = rep["car_share_by_age_band"]
    assert by_age["0-17"] == pytest.approx(0.5)
    assert by_age["18-39"] == pytest.approx(0.0)
    assert by_age["40-64"] == pytest.approx(1.0)
    assert by_age["65+"] is None

    # Departures by hour sum to 1.0 over 9 trips.
    dep_hours = rep["departures_by_hour"]
    assert sum(dep_hours.values()) == pytest.approx(1.0)
    assert dep_hours["7"] == pytest.approx(1.0 / 9.0)   # B trip 1 at 27000
    assert dep_hours["8"] == pytest.approx(2.0 / 9.0)   # C trip 1 (30600), E trip 1 (28800)
    assert dep_hours["17"] == pytest.approx(2.0 / 9.0)  # C trip 2 (61200), D trip 2 (61200)

    # Mean travel time and stay length are populated overall and by purpose.
    assert rep["mean_travel_time_s"]["overall"] == pytest.approx(
        (2400 + 2400 + 1800 + 1800 + 900 + 900 + 1500 + 900 + 600) / 9.0
    )
    assert "office" in rep["mean_travel_time_s"]["by_purpose"]
    assert rep["mean_stay_length_s"]["overall"] > 0.0
    assert "home" in rep["mean_stay_length_s"]["by_purpose"]

    # Car share by distance class keys are all present.
    by_dist = rep["car_share_by_distance_class"]
    assert set(by_dist.keys()) == {"<1km", "1-3km", "3-10km", "10km+"}


def test_main_mode_shares_cover_every_mode_including_mix(tmp_path):
    assert (6, "mix") in tables_report.MAIN_MODE_ORDER
    release = write_example(tmp_path)
    trips_csv = release / "trips" / "13" / "trips_13101.csv"
    lines = trips_csv.read_text(encoding="utf-8").splitlines()
    # Change the first trip's mode (column 6) to 6 (mix).
    cols = lines[1].split(",")
    cols[6] = "6"
    lines[1] = ",".join(cols)
    trips_csv.write_text("\n".join(lines) + "\n", encoding="utf-8")

    rep = tables_report.report(release)
    shares = rep["main_mode_share"]
    assert shares["mix"] == pytest.approx(1.0 / 9.0)
    assert sum(shares.values()) == pytest.approx(1.0)


def test_report_respects_unequal_person_weights(tmp_path):
    release = write_example(tmp_path)
    persons_csv = release / "persons" / "13" / "persons_13101.csv"
    lines = persons_csv.read_text(encoding="utf-8").splitlines()
    # Distinct weights for A (0 trips), B (2 train: 2400s, 2400s), C (2 car: 1800s, 1800s),
    # D (3 bicycle: 900s, 900s, 1500s), E (1 walk: 900s, 1 car: 600s).
    # Total person weight = 10 + 5 + 3 + 4 + 1 = 23.0; going-out weight = 13.0.
    # Weighted trips = 2*5 + 2*3 + 3*4 + 2*1 = 30.0.
    # Weighted mode trips: train=10, car=7, bicycle=12, walk=1.
    # Weighted travel time = 5*4800 + 3*3600 + 4*3300 + 1*1500 = 49500.0 -> mean = 1650.0 s.
    weights = ("10.000000", "5.000000", "3.000000", "4.000000", "1.000000")
    updated = [lines[0]]
    for idx, row in enumerate(lines[1:]):
        cols = row.split(",")
        cols[-1] = weights[idx]
        updated.append(",".join(cols))
    persons_csv.write_text("\n".join(updated) + "\n", encoding="utf-8")

    rep = tables_report.report(release)
    assert rep["share_at_home_all_day"] == pytest.approx(10.0 / 23.0)
    assert rep["trips_per_person_who_goes_out"] == pytest.approx(30.0 / 13.0)

    shares = rep["main_mode_share"]
    assert shares["train"] == pytest.approx(10.0 / 30.0)
    assert shares["car"] == pytest.approx(7.0 / 30.0)
    assert shares["bicycle"] == pytest.approx(12.0 / 30.0)
    assert shares["walk"] == pytest.approx(1.0 / 30.0)
    assert shares["bus"] == pytest.approx(0.0)
    assert shares["mix"] == pytest.approx(0.0)
    assert shares["community_bus"] == pytest.approx(0.0)
    assert sum(shares.values()) == pytest.approx(1.0)

    assert rep["mean_travel_time_s"]["overall"] == pytest.approx(49500.0 / 30.0)


def _sample_references_doc() -> dict:
    return {
        "sources": {
            "tokyo_pt_living": {
                "publisher": "Tokyo PT Commission",
                "title": "6th Tokyo PT Survey (2018), living tab",
                "terms_of_use": "PDL 1.0; credit Tokyo PT Commission",
                "public": True,
            },
            "tokyo_pt_traffic": {
                "publisher": "Tokyo PT Commission",
                "title": "6th Tokyo PT Survey (2018), traffic tab",
                "terms_of_use": "PDL 1.0; credit Tokyo PT Commission",
                "public": True,
            },
            "mlit_npt_2021_basic": {
                "publisher": "MLIT City Bureau",
                "title": "2021 National Urban Traffic Survey basic tables",
                "terms_of_use": "Credit MLIT City Bureau",
                "public": True,
            },
            "gufm_2026_08_31_record": {
                "publisher": "Internal restricted master extraction",
                "title": "31 Aug 2026 internal record",
                "terms_of_use": "Internal only; restricted master data",
                "public": False,
            },
        },
        "entries": [
            {
                "id": "pt2018.residents.mode.rail.pct",
                "value": 42.53,
                "unit": "% of trips (trips with unknown mode are in the total)",
                "definition": "One main mode per trip (representative mode).",
                "geography": "Residents of Tokyo's 23 wards aged 5 and over",
                "year": 2018,
                "source": "Tokyo PT Commission: 6th Tokyo PT Survey (2018), living tab",
                "source_id": "tokyo_pt_living",
                "terms_of_use": "PDL 1.0; credit Tokyo PT Commission",
                "public": True,
            },
            {
                "id": "pt2018.residents.mode.car.pct",
                "value": 9.26,
                "unit": "% of trips (trips with unknown mode are in the total)",
                "definition": "One main mode per trip; four-wheel cars, trucks and taxis.",
                "geography": "Residents of Tokyo's 23 wards aged 5 and over",
                "year": 2018,
                "source": "Tokyo PT Commission: 6th Tokyo PT Survey (2018), living tab",
                "source_id": "tokyo_pt_living",
                "terms_of_use": "PDL 1.0; credit Tokyo PT Commission",
                "public": True,
            },
            {
                "id": "pt2018.residents.home_all_day_pct",
                "value": 21.16,
                "unit": "% of residents",
                "definition": "100 minus the share of residents who went out.",
                "geography": "Residents of Tokyo's 23 wards aged 5 and over",
                "year": 2018,
                "source": "Tokyo PT Commission: 6th Tokyo PT Survey (2018), living tab",
                "source_id": "tokyo_pt_living",
                "terms_of_use": "PDL 1.0; credit Tokyo PT Commission",
                "public": True,
            },
            {
                "id": "pt2018.residents.trips_per_person_who_went_out",
                "value": 2.668,
                "unit": "trips per person per day",
                "definition": "Trips divided by residents who made at least one trip.",
                "geography": "Residents of Tokyo's 23 wards aged 5 and over",
                "year": 2018,
                "source": "Tokyo PT Commission: 6th Tokyo PT Survey (2018), living tab",
                "source_id": "tokyo_pt_living",
                "terms_of_use": "PDL 1.0; credit Tokyo PT Commission",
                "public": True,
            },
            {
                "id": "pt2018.start_in_wards.hour.07.pct",
                "value": 9.01,
                "unit": "% of trips with a known start hour",
                "definition": "Hour in which the trip starts (07:00 to 07:59), all purposes.",
                "geography": "Trips that start in Tokyo's 23 wards, made by anyone in the survey area",
                "year": 2018,
                "source": "Tokyo PT Commission: 6th Tokyo PT Survey (2018), traffic tab",
                "source_id": "tokyo_pt_traffic",
                "terms_of_use": "PDL 1.0; credit Tokyo PT Commission",
                "public": True,
            },
            {
                "id": "npt2021.central_cities.weekday.distance.0-1km.mode.car.pct",
                "value": 4.12,
                "unit": "% of trips in distance band",
                "definition": "Main mode share in 0-1 km band on weekdays.",
                "geography": "Residents aged 5+ of the nine central cities of the three big metro areas",
                "year": 2021,
                "source": "MLIT City Bureau: 2021 National Urban Traffic Survey",
                "source_id": "mlit_npt_2021_basic",
                "terms_of_use": "Credit MLIT City Bureau",
                "public": True,
            },
            {
                "id": "aug31.residents.five_groups.walk.pct",
                "value": 26.46,
                "unit": "% of trips",
                "definition": "Restricted master walk share.",
                "geography": "Residents of Tokyo's 23 wards",
                "year": 2018,
                "source": "GUFM 31 Aug internal record",
                "source_id": "gufm_2026_08_31_record",
                "terms_of_use": "Internal only",
                "public": False,
            },
            {
                "id": "pt2018.residents.mode.walk.pct",
                "value": 26.46,
                "unit": "% of trips",
                "definition": "Entry mistakenly marked public=True under a public=False source_id.",
                "geography": "Residents of Tokyo's 23 wards",
                "year": 2018,
                "source": "GUFM 31 Aug internal record",
                "source_id": "gufm_2026_08_31_record",
                "terms_of_use": "Internal only",
                "public": True,
            },
            {
                "id": "aug31.residents.travel_minutes.overall",
                "value": 34.5,
                "unit": "minutes",
                "definition": "Restricted travel time.",
                "geography": "Residents of Tokyo's 23 wards",
                "year": 2018,
                "source": "GUFM 31 Aug internal record",
                "source_id": "gufm_2026_08_31_record",
                "terms_of_use": "Internal only",
                "public": False,
            },
        ],
    }


def test_public_references_are_copied_with_source_and_year(tmp_path: Path):
    release = write_example(tmp_path)
    ref_file = tmp_path / "references.json"
    ref_file.write_text(json.dumps(_sample_references_doc(), indent=2), encoding="utf-8")

    rep = tables_report.report(release, references=ref_file)
    refs = rep["references"]

    rail_slot = refs["main_mode_share"]["train"]
    assert rail_slot["value"] == pytest.approx(2.0 / 9.0)
    rail_ref = rail_slot["reference"]
    assert rail_ref is not None
    assert rail_ref["id"] == "pt2018.residents.mode.rail.pct"
    assert rail_ref["value"] == pytest.approx(42.53)
    assert rail_ref["value_in_report_unit"] == pytest.approx(0.4253)
    assert rail_ref["year"] == 2018
    assert "Tokyo PT Commission" in rail_ref["source"]
    assert "One main mode per trip" in rail_ref["definition"]
    assert "PDL 1.0" in rail_ref["terms_of_use"]

    tpo_slot = refs["trips_per_person_who_goes_out"]
    assert tpo_slot["value"] == pytest.approx(9.0 / 4.0)
    assert tpo_slot["reference"]["id"] == "pt2018.residents.trips_per_person_who_went_out"
    assert tpo_slot["reference"]["year"] == 2018
    assert tpo_slot["reference"]["value"] == pytest.approx(2.668)

    home_slot = refs["share_at_home_all_day"]
    assert home_slot["value"] == pytest.approx(1.0 / 5.0)
    assert home_slot["reference"]["id"] == "pt2018.residents.home_all_day_pct"
    assert home_slot["reference"]["value_in_report_unit"] == pytest.approx(0.2116)


def test_restricted_references_are_not_copied(tmp_path: Path):
    release = write_example(tmp_path)
    ref_file = tmp_path / "references.json"
    ref_file.write_text(json.dumps(_sample_references_doc(), indent=2), encoding="utf-8")

    rep = tables_report.report(release, references=ref_file)
    serialized = json.dumps(rep)

    # Neither an entry with public=False nor an entry whose source_id has public=False may appear.
    assert "aug31." not in serialized
    assert "gufm_2026_08_31_record" not in serialized
    assert "Internal only" not in serialized
    assert rep["references"]["main_mode_share"]["walk"]["reference"] is None
    assert rep["references"]["mean_travel_time_s"]["overall"]["reference"] is None


def test_a_reference_of_another_cut_names_its_cut(tmp_path: Path):
    release = write_example(tmp_path)
    ref_file = tmp_path / "references.json"
    ref_file.write_text(json.dumps(_sample_references_doc(), indent=2), encoding="utf-8")

    rep = tables_report.report(release, references=ref_file)
    refs = rep["references"]

    # 1. Hour 7 departure comes from start_in_wards (trips starting in 23 wards), not residents' own trips.
    h7_ref = refs["departures_by_hour"]["7"]["reference"]
    assert h7_ref is not None
    assert h7_ref["id"] == "pt2018.start_in_wards.hour.07.pct"
    assert h7_ref["cut_matches"] is False
    assert "start_in_wards" in h7_ref["cut"] or "starting in" in h7_ref["cut"].lower()
    assert h7_ref["cut_note"] and "resident" in h7_ref["cut_note"].lower()

    # 2. <1km car share comes from 2021 nine central cities (four-wheel car), not 2018 Tokyo residents / mode 3.
    d0_ref = refs["car_share_by_distance_class"]["<1km"]["reference"]
    assert d0_ref is not None
    assert d0_ref["id"] == "npt2021.central_cities.weekday.distance.0-1km.mode.car.pct"
    assert d0_ref["cut_matches"] is False
    assert "2021" in d0_ref["cut"] and "central" in d0_ref["cut"].lower()
    assert d0_ref["cut_note"] and "motorbike" in d0_ref["cut_note"].lower()

    # 3. Single-ward release (13101 alone) against 23-ward resident reference names the geography cut difference.
    rail_ref = refs["main_mode_share"]["train"]["reference"]
    assert rail_ref["cut_matches"] is False
    assert rail_ref["cut_note"] and "13101" in rail_ref["cut_note"] and "23" in rail_ref["cut_note"]

    # 4. Even when all 23 wards are present (geography matches), start_in_wards still names its population cut.
    all_wards = [f"131{i:02d}" for i in range(1, 24)]
    public_map = tables_report.load_public_references(ref_file)
    wards23_refs = tables_report._attach_references(rep, all_wards, public_map)
    # Geography matches here, so the cut matches; population, year and day type are still named in
    # cut_note (see test_every_reference_names_the_population_and_year_it_does_not_compare).
    assert wards23_refs["share_at_home_all_day"]["reference"]["cut_matches"] is True
    assert "geography" not in wards23_refs["share_at_home_all_day"]["reference"]["cut_note"]
    assert wards23_refs["departures_by_hour"]["7"]["reference"]["cut_matches"] is False
    assert "start_in_wards" in wards23_refs["departures_by_hour"]["7"]["reference"]["cut_note"]


def test_a_number_without_a_reference_says_null(tmp_path: Path):
    release = write_example(tmp_path)
    ref_file = tmp_path / "references.json"
    ref_file.write_text(json.dumps(_sample_references_doc(), indent=2), encoding="utf-8")

    rep = tables_report.report(release, references=ref_file)
    refs = rep["references"]

    assert refs["worker_work_stay_share"]["reference"] is None
    assert refs["share_of_days_with_car_trip"]["reference"] is None
    assert refs["main_mode_share"]["mix"]["reference"] is None
    assert refs["main_mode_share"]["community_bus"]["reference"] is None
    assert refs["departures_by_hour"]["0"]["reference"] is None
    for band in tables_report.AGE_BANDS:
        assert refs["car_share_by_age_band"][band]["reference"] is None
    for d_cls in ("1-3km", "3-10km", "10km+"):
        assert refs["car_share_by_distance_class"][d_cls]["reference"] is None
    assert refs["mean_travel_time_s"]["overall"]["reference"] is None
    assert refs["mean_stay_length_s"]["overall"]["reference"] is None

    # When references=None (default), every slot still carries {"value": ..., "reference": None}.
    rep_no_refs = tables_report.report(release)
    assert rep_no_refs["references"]["main_mode_share"]["train"]["reference"] is None
    assert rep_no_refs["references"]["share_at_home_all_day"]["reference"] is None


# --- S3 fix round (2026-12-08): the public filter fails closed; units, ids and cuts are checked ---


def _write_refs(tmp_path: Path, doc: dict) -> Path:
    ref_file = tmp_path / "references.json"
    ref_file.write_text(json.dumps(doc, indent=2), encoding="utf-8")
    return ref_file


def _public_car_entry(**overrides) -> dict:
    entry = dict(_sample_references_doc()["entries"][1])  # pt2018.residents.mode.car.pct, tokyo_pt_living
    entry.update(overrides)
    return entry


@pytest.mark.parametrize(
    "source_id",
    [None, 7, "", "tokyo_pt_livng"],
    ids=["missing", "not-a-string", "empty", "unknown-typo"],
)
def test_a_public_entry_whose_source_cannot_be_verified_is_refused(tmp_path: Path, source_id):
    doc = _sample_references_doc()
    entry = _public_car_entry(source_id=source_id)
    if source_id is None:
        del entry["source_id"]
    doc["entries"] = [entry]
    with pytest.raises(ValueError, match=r"pt2018\.residents\.mode\.car\.pct"):
        tables_report.load_public_references(_write_refs(tmp_path, doc))


def test_a_public_entry_with_no_sources_block_is_refused(tmp_path: Path):
    doc = _sample_references_doc()
    del doc["sources"]
    with pytest.raises(ValueError, match=r"source"):
        tables_report.load_public_references(_write_refs(tmp_path, doc))


@pytest.mark.parametrize("flag", [None, "true", 1, False], ids=["missing", "string", "one", "false"])
def test_a_source_that_is_not_strictly_public_keeps_its_entries_out(tmp_path: Path, flag):
    doc = _sample_references_doc()
    if flag is None:
        del doc["sources"]["tokyo_pt_living"]["public"]
    else:
        doc["sources"]["tokyo_pt_living"]["public"] = flag
    kept = tables_report.load_public_references(_write_refs(tmp_path, doc))
    assert "pt2018.residents.mode.car.pct" not in kept
    assert "pt2018.start_in_wards.hour.07.pct" in kept  # tokyo_pt_traffic stays public


def test_a_source_entry_that_is_not_an_object_is_refused(tmp_path: Path):
    doc = _sample_references_doc()
    doc["sources"]["tokyo_pt_living"] = "public"
    with pytest.raises(ValueError, match=r"tokyo_pt_living"):
        tables_report.load_public_references(_write_refs(tmp_path, doc))


def test_a_duplicate_entry_id_is_refused(tmp_path: Path):
    doc = _sample_references_doc()
    doc["entries"].append(_public_car_entry(value=99.0))
    with pytest.raises(ValueError, match=r"pt2018\.residents\.mode\.car\.pct"):
        tables_report.load_public_references(_write_refs(tmp_path, doc))


def test_a_duplicate_id_is_refused_even_when_one_copy_is_restricted(tmp_path: Path):
    doc = _sample_references_doc()
    doc["entries"].append(_public_car_entry(public=False))
    with pytest.raises(ValueError, match=r"duplicate"):
        tables_report.load_public_references(_write_refs(tmp_path, doc))


def test_a_share_reference_whose_unit_is_not_a_percentage_is_refused(tmp_path: Path):
    release = write_example(tmp_path)
    doc = _sample_references_doc()
    for e in doc["entries"]:
        if e["id"] == "pt2018.residents.home_all_day_pct":
            e["value"] = 0.2116
            e["unit"] = "fraction of residents"
    with pytest.raises(ValueError, match=r"home_all_day_pct.*unit"):
        tables_report.report(release, references=_write_refs(tmp_path, doc))


def test_a_count_reference_whose_unit_is_a_percentage_is_refused(tmp_path: Path):
    release = write_example(tmp_path)
    doc = _sample_references_doc()
    for e in doc["entries"]:
        if e["id"] == "pt2018.residents.trips_per_person_who_went_out":
            e["unit"] = "% of residents"
    with pytest.raises(ValueError, match=r"trips_per_person_who_went_out.*unit"):
        tables_report.report(release, references=_write_refs(tmp_path, doc))


def test_every_reference_names_the_population_and_year_it_does_not_compare(tmp_path: Path):
    release = write_example(tmp_path)
    ref_file = _write_refs(tmp_path, _sample_references_doc())
    rep = tables_report.report(release, references=ref_file)
    refs = rep["references"]
    for slot in (
        refs["share_at_home_all_day"],
        refs["trips_per_person_who_goes_out"],
        refs["main_mode_share"]["train"],
        refs["car_share_by_distance_class"]["<1km"],
    ):
        ref = slot["reference"]
        assert ref["cut_matches"] is False
        # The example release has no jobless person (labour 22): the engine does not simulate that group.
        assert "jobless" in ref["cut_note"]
        assert "year and day type not compared" in ref["cut_note"]
        assert str(ref["year"]) in ref["cut_note"]

    # With all 23 wards the geography matches, but the population and year are still named.
    all_wards = [f"131{i:02d}" for i in range(1, 24)]
    wards23 = tables_report._attach_references(rep, all_wards, tables_report.load_public_references(ref_file))
    home_ref = wards23["share_at_home_all_day"]["reference"]
    assert home_ref["cut_matches"] is True
    assert "geography" not in home_ref["cut_note"]
    assert "population not compared" in home_ref["cut_note"]
    assert "year and day type not compared" in home_ref["cut_note"]


def test_population_notes_name_ages_under_five_and_missing_labour_groups():
    notes = tables_report._population_notes(min_age=3, labors={11, 12, 21, 23})
    joined = "; ".join(notes)
    assert "aged 5 and over" in joined and "aged 3" in joined
    assert "jobless" in joined and "undefined" in joined
    assert tables_report._population_notes(min_age=5, labors={4, 21, 22}) == []
    assert tables_report._population_notes(min_age=None, labors=set()) == [
        "population not compared: this release has no persons"
    ]


def test_cut_matches_is_true_when_no_cut_note_applies(tmp_path: Path):
    release = write_example(tmp_path)
    ref_file = _write_refs(tmp_path, _sample_references_doc())
    rep = tables_report.report(release, references=ref_file)
    all_wards = [f"131{i:02d}" for i in range(1, 24)]
    refs = tables_report._attach_references(rep, all_wards, tables_report.load_public_references(ref_file))

    home = refs["share_at_home_all_day"]["reference"]
    assert home["cut_matches"] is True
    # The population and year notes are still said, so a reader sees what was not compared.
    assert "population not compared" in home["cut_note"]
    assert "year and day type not compared" in home["cut_note"]
    assert refs["main_mode_share"]["train"]["reference"]["cut_matches"] is True
    # A cut note that applies still makes it false.
    assert refs["main_mode_share"]["car"]["reference"]["cut_matches"] is False
    assert refs["departures_by_hour"]["7"]["reference"]["cut_matches"] is False


def test_report_splits_mode_3_by_car_role(tmp_path: Path):
    release = write_example(tmp_path)

    def add_motorbike_trip(rows):
        extra = dict(next(r for r in rows if r["mode"] == "3" and r["car_role"] == "passenger"))
        extra.update(seq="3", car_role="motorbike")
        return [*rows, extra]

    mutate(release, "trips", "13101", add_motorbike_trip)
    rep = tables_report.report(release)

    # 10 trips of equal weight: C has 2 as driver, E 1 as passenger, and one motorbike trip was added.
    assert rep["car_role_share"] == pytest.approx({"driver": 0.2, "passenger": 0.1, "motorbike": 0.1})
    assert sum(rep["car_role_share"].values()) == pytest.approx(rep["main_mode_share"]["car"])


def test_a_car_trip_with_an_unknown_car_role_is_refused(tmp_path: Path):
    release = write_example(tmp_path)
    mutate(
        release, "trips", "13101",
        lambda rows: [dict(r, car_role="sidecar") if r["car_role"] == "passenger" else r for r in rows],
    )
    with pytest.raises(ValueError, match="sidecar"):
        tables_report.report(release)


def test_a_car_trip_with_no_car_role_is_left_out_of_the_split_not_refused(tmp_path: Path):
    # An empty car_role is the checker's finding (check 5); a report-only baseline still needs the report.
    release = write_example(tmp_path)
    mutate(
        release, "trips", "13101",
        lambda rows: [dict(r, car_role="") if r["car_role"] == "passenger" else r for r in rows],
    )
    rep = tables_report.report(release)
    assert rep["car_role_share"] == pytest.approx({"driver": 2 / 9, "passenger": 0.0, "motorbike": 0.0})
    assert rep["main_mode_share"]["car"] == pytest.approx(3 / 9)
