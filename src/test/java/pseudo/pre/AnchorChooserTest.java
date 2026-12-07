package pseudo.pre;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import pseudo.acs.CensusODAccessor;
import pseudo.acs.DataAccessor;
import pseudo.acs.SchoolRefAccessor;
import pseudo.acs.PopulationAccessor.PopulationRow;
import pseudo.core.Draw;
import pseudo.core.PersonId;
import pseudo.core.Stream;
import pseudo.core.Streams;
import pseudo.pre.AnchorChooser.Anchor;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.ELabor;
import pseudo.res.EPTCity;
import pseudo.res.Facility;
import pseudo.res.GLonLat;

public class AnchorChooserTest {

	private static final Path FIXTURE_PROC = Paths.get("src", "test", "resources", "fixture_v33", "processing");

	private static Country loadFixtureCountry() throws FactoryException {
		Country country = new Country();
		Network stations = DataAccessor.loadLocationData(FIXTURE_PROC.resolve("base_station.csv").toString());
		country.setStation(stations);
		DataAccessor.loadCityData(FIXTURE_PROC.resolve("city_boundary.csv").toString(), country);
		DataAccessor.loadHospitalData(FIXTURE_PROC.resolve("city_hospital.csv").toString(), country);
		DataAccessor.loadRestaurantData(FIXTURE_PROC.resolve("city_restaurant.csv").toString(), country);
		DataAccessor.loadRetailData(FIXTURE_PROC.resolve("city_retail.csv").toString(), country);
		DataAccessor.loadPreSchoolData(FIXTURE_PROC.resolve("city_pre_school.csv").toString(), country);
		DataAccessor.loadSchoolData(FIXTURE_PROC.resolve("city_school.csv").toString(), country);
		DataAccessor.loadEconomicCensus(FIXTURE_PROC.resolve("mesh_ecensus.csv").toString(), country);
		DataAccessor.loadZenrinTatemono(FIXTURE_PROC.resolve("city_tatemono.csv").toString(), country, 1);
		return country;
	}

	private static CensusODAccessor loadFixtureOd(Country country) {
		return new CensusODAccessor(FIXTURE_PROC.resolve("city_census_od.csv").toString(), country);
	}

	private static SchoolRefAccessor loadFixtureSchoolRef() {
		SchoolRefAccessor sch = new SchoolRefAccessor();
		sch.load(FIXTURE_PROC.resolve("school/primary_13.csv").toString(), ELabor.PRIMARY_SCHOOL);
		sch.load(FIXTURE_PROC.resolve("school/secondary_13.csv").toString(), ELabor.SECONDARY_SCHOOL);
		return sch;
	}

	private static PopulationRow makePerson(
			String gcode, long hhNum, int slot, int age, int gender, int labor, double lon, double lat) {
		long pid = PersonId.of(gcode, hhNum, slot);
		int ageClass = Math.min(age - (age % 5), 85);
		return new PopulationRow(
				pid,
				gcode + "_" + hhNum,
				gcode,
				slot,
				slot == 1 ? "head" : "child",
				ageClass,
				age,
				gender,
				labor,
				lon,
				lat,
				3);
	}

	@Test
	public void worker_gets_a_work_anchor() throws FactoryException {
		Country country = loadFixtureCountry();
		AnchorChooser chooser = new AnchorChooser(country, loadFixtureOd(country), loadFixtureSchoolRef(), 5000.0);

		boolean sawNonHomeWork = false;
		for (int hh = 1; hh <= 20; hh++) {
			PopulationRow worker = makePerson("13101", hh, 1, 35, 1, 21, 139.7280000, 35.6852000);
			GLonLat home = new GLonLat(worker.homeLon, worker.homeLat, worker.gcode);
			Anchor a = chooser.choose(worker, home, Streams.of(1L, Draw.FACT_ANCHOR, worker.personId));
			assertEquals("work", a.type());
			assertNotNull(a.point());
			assertNull(a.reason());
			assertFalse(a.beyondSearchLimit());
			assertTrue(a.point().getLon() >= 139.70 && a.point().getLon() <= 139.80);
			assertTrue(a.point().getLat() >= 35.65 && a.point().getLat() <= 35.72);
			if (Double.compare(a.point().getLon(), home.getLon()) != 0
					|| Double.compare(a.point().getLat(), home.getLat()) != 0) {
				sawNonHomeWork = true;
			}
		}
		assertTrue(sawNonHomeWork, "expected at least one worker to commute outside home point");
	}

	@Test
	public void work_at_home_gives_the_home_point() throws FactoryException {
		Country country = loadFixtureCountry();
		AnchorChooser chooser = new AnchorChooser(country, loadFixtureOd(country), loadFixtureSchoolRef(), 5000.0);

		// In fixture city_census_od.csv, 13101 male commuter volumes are [60 (home), 320 (13101), 120 (13102)],
		// so share of work-at-home is 60 / 500 = 0.12. Search seeds until firstDouble < 0.12.
		PopulationRow worker = makePerson("13101", 2, 1, 35, 1, 21, 139.7280000, 35.6852000);
		GLonLat home = new GLonLat(worker.homeLon, worker.homeLat, worker.gcode);

		Anchor found = null;
		for (long seed = 1L; seed <= 200L; seed++) {
			double first = Streams.of(seed, Draw.FACT_ANCHOR, worker.personId).nextDouble();
			if (first < 0.10) {
				found = chooser.choose(worker, home, Streams.of(seed, Draw.FACT_ANCHOR, worker.personId));
				break;
			}
		}
		assertNotNull(found, "expected a seed with first draw < 0.10");
		assertEquals("work", found.type());
		assertEquals(home.getLon(), found.point().getLon(), 0.0);
		assertEquals(home.getLat(), found.point().getLat(), 0.0);
		assertNull(found.reason());
		assertFalse(found.beyondSearchLimit());

		// A municipality with no commuting row gets empty anchor with reason "no_commuting_row".
		new City(country, "13999", EPTCity.NO_BIG3, ECity.UNDER10, 5.0, 1000.0, 1000.0,
				new LonLat(139.7400000, 35.6800000));
		PopulationRow isolatedWorker = makePerson("13999", 1, 1, 35, 1, 21, 139.7400000, 35.6800000);
		GLonLat isolatedHome = new GLonLat(isolatedWorker.homeLon, isolatedWorker.homeLat, isolatedWorker.gcode);
		Anchor missing = chooser.choose(
				isolatedWorker, isolatedHome, Streams.of(1L, Draw.FACT_ANCHOR, isolatedWorker.personId));
		assertNull(missing.type());
		assertNull(missing.point());
		assertEquals("no_commuting_row", missing.reason());
		assertFalse(missing.beyondSearchLimit());
	}

	@Test
	public void same_person_same_anchor_in_two_runs() throws FactoryException {
		Country c1 = loadFixtureCountry();
		AnchorChooser chooser1 = new AnchorChooser(c1, loadFixtureOd(c1), loadFixtureSchoolRef(), 5000.0);

		Country c2 = loadFixtureCountry();
		AnchorChooser chooser2 = new AnchorChooser(c2, loadFixtureOd(c2), loadFixtureSchoolRef(), 5000.0);

		int[] labors = {11, 12, 13, 14, 15, 16, 21, 23};
		for (int idx = 0; idx < labors.length; idx++) {
			PopulationRow p = makePerson("13101", idx + 1L, 1, 30, (idx % 2) + 1, labors[idx],
					139.7340000, 35.6895000);
			GLonLat home = new GLonLat(p.homeLon, p.homeLat, p.gcode);
			Anchor a1 = chooser1.choose(p, home, Streams.of(77L, Draw.FACT_ANCHOR, p.personId));
			Anchor a2 = chooser2.choose(p, home, Streams.of(77L, Draw.FACT_ANCHOR, p.personId));
			assertEquals(a1, a2);
		}
	}

	@Test
	public void anchor_does_not_depend_on_other_persons() throws FactoryException {
		Country country = loadFixtureCountry();
		AnchorChooser chooser = new AnchorChooser(country, loadFixtureOd(country), loadFixtureSchoolRef(), 5000.0);

		PopulationRow targetWorker = makePerson("13101", 50, 1, 40, 2, 21, 139.7515000, 35.6765000);
		PopulationRow targetCollege = makePerson("13101", 51, 5, 20, 1, 15, 139.7515000, 35.6765000);

		Anchor aloneWorker = chooser.choose(
				targetWorker,
				new GLonLat(targetWorker.homeLon, targetWorker.homeLat, targetWorker.gcode),
				Streams.of(9L, Draw.FACT_ANCHOR, targetWorker.personId));
		Anchor aloneCollege = chooser.choose(
				targetCollege,
				new GLonLat(targetCollege.homeLon, targetCollege.homeLat, targetCollege.gcode),
				Streams.of(9L, Draw.FACT_ANCHOR, targetCollege.personId));

		List<PopulationRow> hundred = new ArrayList<>();
		for (int i = 1; i <= 100; i++) {
			int labor = (i % 3 == 0) ? 14 : 21;
			hundred.add(makePerson("13101", 100 + i, 1, 25, (i % 2) + 1, labor, 139.7300000, 35.6850000));
		}
		hundred.set(37, targetWorker);
		hundred.set(82, targetCollege);

		List<Anchor> results = new ArrayList<>(hundred.size());
		for (PopulationRow p : hundred) {
			Stream s = Streams.of(9L, Draw.FACT_ANCHOR, p.personId);
			results.add(chooser.choose(p, new GLonLat(p.homeLon, p.homeLat, p.gcode), s));
		}

		assertEquals(aloneWorker, results.get(37));
		assertEquals(aloneCollege, results.get(82));
	}

	@Test
	public void preschool_child_in_a_city_without_one_has_no_anchor_and_a_reason() throws FactoryException {
		Country country = loadFixtureCountry();
		AnchorChooser chooser = new AnchorChooser(country, loadFixtureOd(country), loadFixtureSchoolRef(), 5000.0);

		PopulationRow child13102 = makePerson("13102", 1, 5, 4, 1, 11, 139.7040000, 35.6530000);
		Anchor a13102 = chooser.choose(
				child13102,
				new GLonLat(child13102.homeLon, child13102.homeLat, child13102.gcode),
				Streams.of(1L, Draw.FACT_ANCHOR, child13102.personId));
		assertNull(a13102.type());
		assertNull(a13102.point());
		assertEquals("no_preschool_in_city", a13102.reason());
		assertFalse(a13102.beyondSearchLimit());

		PopulationRow child13101 = makePerson("13101", 1, 7, 4, 1, 11, 139.7265000, 35.6845000);
		Anchor a13101 = chooser.choose(
				child13101,
				new GLonLat(child13101.homeLon, child13101.homeLat, child13101.gcode),
				Streams.of(1L, Draw.FACT_ANCHOR, child13101.personId));
		assertEquals("school", a13101.type());
		assertNotNull(a13101.point());
		assertNull(a13101.reason());

		// High school / college student in a city with no student OD or school gets "no_school_of_level_in_city".
		new City(country, "13998", EPTCity.NO_BIG3, ECity.UNDER10, 5.0, 1000.0, 1000.0,
				new LonLat(139.7400000, 35.6800000));
		PopulationRow hsMissing = makePerson("13998", 1, 5, 16, 1, 14, 139.7400000, 35.6800000);
		Anchor aHsMissing = chooser.choose(
				hsMissing,
				new GLonLat(hsMissing.homeLon, hsMissing.homeLat, hsMissing.gcode),
				Streams.of(1L, Draw.FACT_ANCHOR, hsMissing.personId));
		assertNull(aHsMissing.type());
		assertNull(aHsMissing.point());
		assertEquals("no_school_of_level_in_city", aHsMissing.reason());
	}

	@Test
	public void pupil_outside_the_reference_file_gets_the_nearest_school_and_is_flagged_beyond_5km()
			throws FactoryException {
		Country country = loadFixtureCountry();
		AnchorChooser chooser = new AnchorChooser(country, loadFixtureOd(country), loadFixtureSchoolRef(), 5000.0);

		// 13102_3 is absent from primary_13.csv and > 10 km from 13102's primary school (139.7950, 35.7150).
		PopulationRow farPupil = makePerson("13102", 3, 5, 8, 1, 12, 139.7050000, 35.6550000);
		Anchor farAnchor = chooser.choose(
				farPupil,
				new GLonLat(farPupil.homeLon, farPupil.homeLat, farPupil.gcode),
				Streams.of(1L, Draw.FACT_ANCHOR, farPupil.personId));
		assertEquals("school", farAnchor.type());
		assertNotNull(farAnchor.point());
		assertEquals(139.7950000, farAnchor.point().getLon(), 1e-9);
		assertEquals(35.7150000, farAnchor.point().getLat(), 1e-9);
		assertNull(farAnchor.reason());
		assertTrue(farAnchor.beyondSearchLimit());

		// 13101_5 is absent from primary_13.csv and ~340 m from 13101's primary school (139.7315, 35.6872).
		PopulationRow nearPupil = makePerson("13101", 5, 5, 8, 2, 12, 139.7340000, 35.6895000);
		Anchor nearAnchor = chooser.choose(
				nearPupil,
				new GLonLat(nearPupil.homeLon, nearPupil.homeLat, nearPupil.gcode),
				Streams.of(1L, Draw.FACT_ANCHOR, nearPupil.personId));
		assertEquals("school", nearAnchor.type());
		assertEquals(139.7315000, nearAnchor.point().getLon(), 1e-9);
		assertEquals(35.6872000, nearAnchor.point().getLat(), 1e-9);
		assertNull(nearAnchor.reason());
		assertFalse(nearAnchor.beyondSearchLimit());

		// Equidistant nearest schools break ties deterministically by smaller school.getId().
		Country tieCountry = new Country();
		City tieCity = new City(tieCountry, "13888", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.7500000, 35.6800000));
		tieCity.addSchools(ELabor.PRIMARY_SCHOOL, new Facility(200, 139.7550000, 35.6800000, "13888", 0));
		tieCity.addSchools(ELabor.PRIMARY_SCHOOL, new Facility(100, 139.7450000, 35.6800000, "13888", 0));
		AnchorChooser tieChooser = new AnchorChooser(
				tieCountry, loadFixtureOd(country), new SchoolRefAccessor(), 5000.0);
		PopulationRow tiePupil = makePerson("13888", 1, 5, 9, 1, 12, 139.7500000, 35.6800000);
		Anchor tieAnchor = tieChooser.choose(
				tiePupil,
				new GLonLat(tiePupil.homeLon, tiePupil.homeLat, tiePupil.gcode),
				Streams.of(1L, Draw.FACT_ANCHOR, tiePupil.personId));
		assertEquals(139.7450000, tieAnchor.point().getLon(), 1e-9, "smaller school id 100 must win tie");
	}

	@Test
	public void two_pupils_of_one_household_share_a_school() throws FactoryException {
		Country country = loadFixtureCountry();
		AnchorChooser chooser = new AnchorChooser(country, loadFixtureOd(country), loadFixtureSchoolRef(), 5000.0);

		// Household in reference file (13101_4)
		PopulationRow refSib1 = makePerson("13101", 4, 5, 7, 1, 12, 139.7320000, 35.6885000);
		PopulationRow refSib2 = makePerson("13101", 4, 6, 10, 2, 12, 139.7320000, 35.6885000);
		GLonLat home4 = new GLonLat(refSib1.homeLon, refSib1.homeLat, refSib1.gcode);
		Anchor aRef1 = chooser.choose(refSib1, home4, Streams.of(1L, Draw.FACT_ANCHOR, refSib1.personId));
		Anchor aRef2 = chooser.choose(refSib2, home4, Streams.of(1L, Draw.FACT_ANCHOR, refSib2.personId));
		assertEquals(aRef1, aRef2);

		// Household absent from reference file (13102_3, secondary school = 13)
		PopulationRow fbSib1 = makePerson("13102", 3, 6, 13, 2, 13, 139.7050000, 35.6550000);
		PopulationRow fbSib2 = makePerson("13102", 3, 7, 14, 1, 13, 139.7050000, 35.6550000);
		GLonLat home3 = new GLonLat(fbSib1.homeLon, fbSib1.homeLat, fbSib1.gcode);
		Anchor aFb1 = chooser.choose(fbSib1, home3, Streams.of(1L, Draw.FACT_ANCHOR, fbSib1.personId));
		Anchor aFb2 = chooser.choose(fbSib2, home3, Streams.of(1L, Draw.FACT_ANCHOR, fbSib2.personId));
		assertEquals(aFb1, aFb2);
		assertTrue(aFb1.beyondSearchLimit());
	}

	@Test
	public void no_labour_person_has_no_anchor_and_no_reason() throws FactoryException {
		Country country = loadFixtureCountry();
		AnchorChooser chooser = new AnchorChooser(country, loadFixtureOd(country), loadFixtureSchoolRef(), 5000.0);

		for (int labor : new int[]{4, 10, 22, 23}) {
			PopulationRow p = makePerson("13101", 10, 1, 70, 2, labor, 139.7585000, 35.6815000);
			Anchor a = chooser.choose(
					p,
					new GLonLat(p.homeLon, p.homeLat, p.gcode),
					Streams.of(1L, Draw.FACT_ANCHOR, p.personId));
			assertNull(a.type());
			assertNull(a.point());
			assertNull(a.reason());
			assertFalse(a.beyondSearchLimit());
		}
	}

	@Test
	public void absent_reference_file_uses_the_nearest_school_rule(@TempDir Path tmp) throws FactoryException {
		Country country = loadFixtureCountry();
		SchoolRefAccessor emptyRef = new SchoolRefAccessor();
		emptyRef.load(tmp.resolve("nonexistent_primary.csv").toString(), ELabor.PRIMARY_SCHOOL);
		emptyRef.load(tmp.resolve("nonexistent_secondary.csv").toString(), ELabor.SECONDARY_SCHOOL);

		AnchorChooser chooser = new AnchorChooser(country, loadFixtureOd(country), emptyRef, 5000.0);

		PopulationRow pupil = makePerson("13101", 1, 5, 11, 1, 12, 139.7265000, 35.6845000);
		Anchor a = chooser.choose(
				pupil,
				new GLonLat(pupil.homeLon, pupil.homeLat, pupil.gcode),
				Streams.of(1L, Draw.FACT_ANCHOR, pupil.personId));
		assertEquals("school", a.type());
		assertEquals(139.7315000, a.point().getLon(), 1e-9);
		assertEquals(35.6872000, a.point().getLat(), 1e-9);
		assertNull(a.reason());
		assertFalse(a.beyondSearchLimit());

		// City without any primary school returns no_school_of_level_in_city.
		new City(country, "13777", EPTCity.NO_BIG3, ECity.UNDER10, 5.0, 1000.0, 1000.0,
				new LonLat(139.7400000, 35.6800000));
		PopulationRow noSchoolPupil = makePerson("13777", 1, 5, 10, 1, 12, 139.7400000, 35.6800000);
		Anchor missing = chooser.choose(
				noSchoolPupil,
				new GLonLat(noSchoolPupil.homeLon, noSchoolPupil.homeLat, noSchoolPupil.gcode),
				Streams.of(1L, Draw.FACT_ANCHOR, noSchoolPupil.personId));
		assertNull(missing.type());
		assertNull(missing.point());
		assertEquals("no_school_of_level_in_city", missing.reason());
		assertFalse(missing.beyondSearchLimit());
	}
}
