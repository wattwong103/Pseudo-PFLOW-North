package pseudo.pre;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.function.DoubleSupplier;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.geom2.Mesh;
import jp.ac.ut.csis.pflow.geom2.MeshUtils;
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
import pseudo.core.Streams;
import pseudo.pre.AnchorChooser.Anchor;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EPTCity;
import pseudo.res.Facility;
import pseudo.res.GLonLat;
import pseudo.res.GMesh;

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
			assertNotNull(a.gcode());
			assertTrue("13101".equals(a.gcode()) || "13102".equals(a.gcode()),
					"unexpected work anchor gcode: " + a.gcode());
			assertEquals(a.gcode(), a.point().getGcode());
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
		assertEquals("13101", found.gcode());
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
		assertNull(missing.gcode());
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
		Country countryAlone = loadFixtureCountry();
		AnchorChooser chooserAlone = new AnchorChooser(
				countryAlone, loadFixtureOd(countryAlone), loadFixtureSchoolRef(), 5000.0);

		Country countryCrowd = loadFixtureCountry();
		AnchorChooser chooserCrowd = new AnchorChooser(
				countryCrowd, loadFixtureOd(countryCrowd), loadFixtureSchoolRef(), 5000.0);

		PopulationRow targetWorker = makePerson("13101", 50, 1, 40, 2, 21, 139.7515000, 35.6765000);
		PopulationRow targetCollege = makePerson("13101", 51, 5, 20, 1, 15, 139.7515000, 35.6765000);

		Anchor aloneWorker = chooserAlone.choose(targetWorker, 9L);
		Anchor aloneCollege = chooserAlone.choose(targetCollege, 9L);
		assertTrue(aloneWorker.hasAnchor(), "target worker must have an anchor");
		assertTrue(aloneCollege.hasAnchor(), "target college student must have an anchor");

		List<PopulationRow> hundred = new ArrayList<>();
		for (int i = 1; i <= 100; i++) {
			int labor = (i % 3 == 0) ? 14 : 21;
			hundred.add(makePerson("13101", 100 + i, 1, 25, (i % 2) + 1, labor, 139.7300000, 35.6850000));
		}
		hundred.set(37, targetWorker);
		hundred.set(82, targetCollege);

		List<Anchor> results = new ArrayList<>(hundred.size());
		for (PopulationRow p : hundred) {
			results.add(chooserCrowd.choose(p, 9L));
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
		assertNull(a13102.gcode());
		assertEquals("no_preschool_in_city", a13102.reason());
		assertFalse(a13102.beyondSearchLimit());

		PopulationRow child13101 = makePerson("13101", 1, 7, 4, 1, 11, 139.7265000, 35.6845000);
		Anchor a13101 = chooser.choose(
				child13101,
				new GLonLat(child13101.homeLon, child13101.homeLat, child13101.gcode),
				Streams.of(1L, Draw.FACT_ANCHOR, child13101.personId));
		assertEquals("school", a13101.type());
		assertNotNull(a13101.point());
		assertEquals("13101", a13101.gcode());
		assertNull(a13101.reason());

		// High school student in a city with no STUDENT OD row gets "no_student_row".
		new City(country, "13998", EPTCity.NO_BIG3, ECity.UNDER10, 5.0, 1000.0, 1000.0,
				new LonLat(139.7400000, 35.6800000));
		PopulationRow hsMissing = makePerson("13998", 1, 5, 16, 1, 14, 139.7400000, 35.6800000);
		Anchor aHsMissing = chooser.choose(hsMissing, 1L);
		assertNull(aHsMissing.type());
		assertNull(aHsMissing.point());
		assertEquals("no_student_row", aHsMissing.reason());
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
		assertEquals("13102", farAnchor.gcode());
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
		assertEquals("13101", nearAnchor.gcode());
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
			assertNull(a.gcode());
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

	private static CensusODAccessor loadSyntheticOd(Path file, Country country, String... rows) throws IOException {
		StringBuilder sb = new StringBuilder("origin,dest,is_worker,is_male,is_home,volume\n");
		for (String r : rows) {
			sb.append(r).append('\n');
		}
		Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
		return new CensusODAccessor(file.toString(), country);
	}

	private static List<Double> constantEcon(double value) {
		List<Double> econ = new ArrayList<>(16);
		for (int i = 0; i < 16; i++) {
			econ.add(value);
		}
		return econ;
	}

	private static DoubleSupplier fixedSequence(double... values) {
		int[] idx = {0};
		return () -> {
			int i = idx[0];
			if (i < values.length) {
				idx[0] = i + 1;
				return values[i];
			}
			return 0.0;
		};
	}

	@Test
	public void reason_home_city_not_loaded(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		CensusODAccessor od = loadSyntheticOd(tmp.resolve("od.csv"), country,
				"13901,13901,true,true,false,100");
		AnchorChooser chooser = new AnchorChooser(country, od, new SchoolRefAccessor(), 5000.0);

		for (int labor : new int[]{21, 11, 12, 13, 14, 15, 16}) {
			PopulationRow p = makePerson("13999", 1, 1, 25, 1, labor, 139.750, 35.680);
			Anchor a = chooser.choose(p, 1L);
			assertNull(a.type());
			assertNull(a.point());
			assertEquals("home_city_not_loaded", a.reason(), "labor=" + labor);
		}
	}

	@Test
	public void reason_no_commuting_row(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		City city = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		Mesh mesh = MeshUtils.createMesh(3, 139.750, 35.680);
		GMesh gmesh = new GMesh(mesh);
		gmesh.setEconomics(constantEcon(100.0));
		gmesh.addFacility(new Facility(1, 139.750, 35.680, "13901", 200.0));
		city.addMesh(gmesh);

		// Only a STUDENT row exists; no COMMUTER row for 13901.
		CensusODAccessor od = loadSyntheticOd(tmp.resolve("od_student_only.csv"), country,
				"13901,13901,false,true,false,100");
		AnchorChooser chooser = new AnchorChooser(country, od, new SchoolRefAccessor(), 5000.0);

		PopulationRow worker = makePerson("13901", 1, 1, 35, 1, 21, 139.750, 35.680);
		Anchor a = chooser.choose(worker, 1L);
		assertNull(a.type());
		assertNull(a.point());
		assertEquals("no_commuting_row", a.reason());
	}

	@Test
	public void reason_destination_city_not_loaded(@TempDir Path tmp) throws IOException {
		Country fullCountry = new Country();
		new City(fullCountry, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		new City(fullCountry, "13902", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.760, 35.680));
		CensusODAccessor od = loadSyntheticOd(tmp.resolve("od_dest_missing.csv"), fullCountry,
				"13901,13902,true,true,false,100");

		// Home city 13901 is loaded, but drawn destination city 13902 is absent from this Country.
		Country partialCountry = new Country();
		new City(partialCountry, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		AnchorChooser chooser = new AnchorChooser(partialCountry, od, new SchoolRefAccessor(), 5000.0);

		PopulationRow worker = makePerson("13901", 1, 1, 35, 1, 21, 139.750, 35.680);
		Anchor a = chooser.choose(worker, 1L);
		assertNull(a.type());
		assertNull(a.point());
		assertEquals("destination_city_not_loaded", a.reason());
	}

	@Test
	public void reason_zero_weights(@TempDir Path tmp) throws IOException {
		// 1) Worker commuting capacities all zero.
		Country c1 = new Country();
		City city1 = new City(c1, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		GMesh gm1 = new GMesh(MeshUtils.createMesh(3, 139.750, 35.680));
		gm1.setEconomics(constantEcon(100.0));
		gm1.addFacility(new Facility(1, 139.750, 35.680, "13901", 200.0));
		city1.addMesh(gm1);
		CensusODAccessor odZeroCommute = loadSyntheticOd(tmp.resolve("od_zero_commute.csv"), c1,
				"13901,13901,true,true,false,0");
		Anchor aCommuteZero = new AnchorChooser(c1, odZeroCommute, new SchoolRefAccessor(), 5000.0)
				.choose(makePerson("13901", 1, 1, 35, 1, 21, 139.750, 35.680), 1L);
		assertEquals("zero_weights", aCommuteZero.reason());

		// 2) Worker workplace draw throws Roulette.NoWeight after building fallback (econ=0 and building cap=0).
		Country c2 = new Country();
		City city2 = new City(c2, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		GMesh gm2 = new GMesh(MeshUtils.createMesh(3, 139.750, 35.680));
		gm2.setEconomics(constantEcon(0.0));
		gm2.addFacility(new Facility(1, 139.750, 35.680, "13901", 0.0));
		city2.addMesh(gm2);
		CensusODAccessor odPosCommute = loadSyntheticOd(tmp.resolve("od_pos_commute.csv"), c2,
				"13901,13901,true,true,false,100");
		Anchor aWorkplaceZero = new AnchorChooser(c2, odPosCommute, new SchoolRefAccessor(), 5000.0)
				.choose(makePerson("13901", 1, 1, 35, 1, 21, 139.750, 35.680), 1L);
		assertEquals("zero_weights", aWorkplaceZero.reason());

		// 3) Worker workplace draw returns null (loaded destination city has no meshes / no buildings).
		Country c3 = new Country();
		new City(c3, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		Anchor aWorkplaceNull = new AnchorChooser(c3, odPosCommute, new SchoolRefAccessor(), 5000.0)
				.choose(makePerson("13901", 1, 1, 35, 1, 21, 139.750, 35.680), 1L);
		assertEquals("zero_weights", aWorkplaceNull.reason());

		// 4) Higher school student OD capacities all zero (school exists in destination city).
		Country c4 = new Country();
		City city4 = new City(c4, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		city4.addSchools(ELabor.HIGH_SCHOOL, new Facility(10, 139.750, 35.680, "13901", 0));
		CensusODAccessor odZeroStudent = loadSyntheticOd(tmp.resolve("od_zero_student.csv"), c4,
				"13901,13901,false,true,false,0");
		Anchor aStudentZero = new AnchorChooser(c4, odZeroStudent, new SchoolRefAccessor(), 5000.0)
				.choose(makePerson("13901", 1, 5, 16, 1, 14, 139.750, 35.680), 1L);
		assertEquals("zero_weights", aStudentZero.reason());
	}

	@Test
	public void reason_no_preschool_in_city(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		City city = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		city.addSchools(ELabor.PRIMARY_SCHOOL, new Facility(10, 139.750, 35.680, "13901", 0));
		CensusODAccessor od = loadSyntheticOd(tmp.resolve("od_preschool.csv"), country,
				"13901,13901,false,true,false,100");
		AnchorChooser chooser = new AnchorChooser(country, od, new SchoolRefAccessor(), 5000.0);

		Anchor a = chooser.choose(makePerson("13901", 1, 5, 4, 1, 11, 139.750, 35.680), 1L);
		assertNull(a.type());
		assertNull(a.point());
		assertEquals("no_preschool_in_city", a.reason());
	}

	@Test
	public void reason_no_student_row(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		City city = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		city.addSchools(ELabor.HIGH_SCHOOL, new Facility(10, 139.750, 35.680, "13901", 0));

		// No STUDENT row at all (only COMMUTER row).
		CensusODAccessor odNoStudent = loadSyntheticOd(tmp.resolve("od_no_student.csv"), country,
				"13901,13901,true,true,false,100");
		Anchor aNoRow = new AnchorChooser(country, odNoStudent, new SchoolRefAccessor(), 5000.0)
				.choose(makePerson("13901", 1, 5, 16, 1, 14, 139.750, 35.680), 1L);
		assertEquals("no_student_row", aNoRow.reason());

		// STUDENT row exists for MALE only; FEMALE has no destination names.
		CensusODAccessor odMaleOnly = loadSyntheticOd(tmp.resolve("od_male_student.csv"), country,
				"13901,13901,false,true,false,100");
		Anchor aNoNames = new AnchorChooser(country, odMaleOnly, new SchoolRefAccessor(), 5000.0)
				.choose(makePerson("13901", 2, 5, 16, 2, 14, 139.750, 35.680), 1L);
		assertEquals("no_student_row", aNoNames.reason());
	}

	@Test
	public void reason_no_school_of_level_in_destinations(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		City destCity = new City(country, "13902", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.760, 35.680));
		destCity.addSchools(ELabor.COLLEGE, new Facility(20, 139.760, 35.680, "13902", 0));

		CensusODAccessor od = loadSyntheticOd(tmp.resolve("od_dest_no_hs.csv"), country,
				"13901,13902,false,true,false,100");
		AnchorChooser chooser = new AnchorChooser(country, od, new SchoolRefAccessor(), 5000.0);

		Anchor a = chooser.choose(makePerson("13901", 1, 5, 16, 1, 14, 139.750, 35.680), 1L);
		assertNull(a.type());
		assertNull(a.point());
		assertEquals("no_school_of_level_in_destinations", a.reason());
	}

	@Test
	public void reason_no_school_of_level_in_city(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		City city = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		city.addSchools(ELabor.HIGH_SCHOOL, new Facility(10, 139.750, 35.680, "13901", 0));
		CensusODAccessor od = loadSyntheticOd(tmp.resolve("od_compulsory.csv"), country,
				"13901,13901,true,true,false,100");
		AnchorChooser chooser = new AnchorChooser(country, od, new SchoolRefAccessor(), 5000.0);

		Anchor primary = chooser.choose(makePerson("13901", 1, 5, 8, 1, 12, 139.750, 35.680), 1L);
		assertEquals("no_school_of_level_in_city", primary.reason());
		Anchor secondary = chooser.choose(makePerson("13901", 2, 5, 13, 2, 13, 139.750, 35.680), 1L);
		assertEquals("no_school_of_level_in_city", secondary.reason());
	}

	@Test
	public void work_anchor_falls_back_to_building_when_office_econ_is_zero(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		City homeCity = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		GMesh homeMesh = new GMesh(MeshUtils.createMesh(3, 139.750, 35.680));
		// No economics loaded at all, only a building with positive capacity.
		homeMesh.addFacility(new Facility(1, 139.7510, 35.6810, "13901", 300.0));
		homeCity.addMesh(homeMesh);

		City otherCity = new City(country, "13902", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.760, 35.680));
		GMesh otherMesh = new GMesh(MeshUtils.createMesh(3, 139.760, 35.680));
		otherMesh.setEconomics(constantEcon(0.0));
		otherMesh.addFacility(new Facility(2, 139.7610, 35.6810, "13902", 400.0));
		otherCity.addMesh(otherMesh);

		CensusODAccessor odSame = loadSyntheticOd(tmp.resolve("od_fb_same.csv"), country,
				"13901,13901,true,true,false,100");
		Anchor sameCity = new AnchorChooser(country, odSame, new SchoolRefAccessor(), 5000.0)
				.choose(makePerson("13901", 1, 1, 35, 1, 21, 139.750, 35.680), 1L);
		assertEquals("work", sameCity.type());
		assertEquals("13901", sameCity.gcode());
		assertNull(sameCity.reason());
		assertEquals(139.7510, sameCity.point().getLon(), 1e-9);
		assertEquals(35.6810, sameCity.point().getLat(), 1e-9);

		CensusODAccessor odInter = loadSyntheticOd(tmp.resolve("od_fb_inter.csv"), country,
				"13901,13902,true,true,false,100");
		Anchor interCity = new AnchorChooser(country, odInter, new SchoolRefAccessor(), 5000.0)
				.choose(makePerson("13901", 1, 1, 35, 1, 21, 139.750, 35.680), 1L);
		assertEquals("work", interCity.type());
		assertEquals("13902", interCity.gcode());
		assertNull(interCity.reason());
		assertEquals(139.7610, interCity.point().getLon(), 1e-9);
		assertEquals(35.6810, interCity.point().getLat(), 1e-9);
	}

	@Test
	public void distance_floor_changes_same_city_work_anchor_weights(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		City city = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.755, 35.680));

		Mesh meshA = MeshUtils.createMesh(3, 139.755, 35.680);
		Mesh meshB = MeshUtils.createMesh(3, 139.768, 35.680);
		assertTrue(meshA.getCode().compareTo(meshB.getCode()) < 0,
				"expected meshA (" + meshA.getCode() + ") < meshB (" + meshB.getCode() + ")");

		GMesh gA = new GMesh(meshA);
		gA.setEconomics(constantEcon(100.0));
		gA.addFacility(new Facility(1, meshA.getCenter().getLon(), meshA.getCenter().getLat(), "13901", 100.0));
		city.addMesh(gA);

		GMesh gB = new GMesh(meshB);
		gB.setEconomics(constantEcon(1000.0));
		gB.addFacility(new Facility(2, meshB.getCenter().getLon(), meshB.getCenter().getLat(), "13901", 100.0));
		city.addMesh(gB);

		CensusODAccessor od = loadSyntheticOd(tmp.resolve("od_floor.csv"), country,
				"13901,13901,true,true,false,100");

		// Place home ~9 m from meshA's centre (well below the 250 m floor) and ~900 m from meshB's centre.
		double homeLon = meshA.getCenter().getLon() + 0.0001;
		double homeLat = meshA.getCenter().getLat();
		GLonLat home = new GLonLat(homeLon, homeLat, "13901");

		double dA = jp.ac.ut.csis.pflow.geom.DistanceUtils.distance(
				homeLon, homeLat, meshA.getCenter().getLon(), meshA.getCenter().getLat());
		double dB = jp.ac.ut.csis.pflow.geom.DistanceUtils.distance(
				homeLon, homeLat, meshB.getCenter().getLon(), meshB.getCenter().getLat());
		assertTrue(dA > 1.0 && dA < 50.0, "expected home within 50 m of meshA centre, got " + dA);
		assertTrue(dB > 500.0, "expected home > 500 m from meshB centre, got " + dB);

		double wA250 = 100.0 / (250.0 * 250.0);
		double wB250 = 1000.0 / (dB * dB);
		double pA250 = wA250 / (wA250 + wB250);

		double wA1 = 100.0 / (dA * dA);
		double wB1 = 1000.0 / (dB * dB);
		double pA1 = wA1 / (wA1 + wB1);
		assertTrue(pA250 < pA1, "250 m floor must lower meshA's share relative to raw 1/d^2");

		double uMid = (pA250 + pA1) / 2.0;
		Anchor floored = AnchorChooser.chooseWorkAnchor(
				country, od, home, EGender.MALE, 250.0, fixedSequence(0.0, uMid, 0.0));
		Anchor unfloored = AnchorChooser.chooseWorkAnchor(
				country, od, home, EGender.MALE, 1.0, fixedSequence(0.0, uMid, 0.0));

		assertEquals(meshB.getCenter().getLon(), floored.point().getLon(), 1e-9,
				"with 250 m floor, uMid must draw meshB");
		assertEquals(meshA.getCenter().getLon(), unfloored.point().getLon(), 1e-9,
				"with 1 m floor (unfloored here), uMid must draw meshA");

		// Also verify AnchorChooser configured via Properties honours destination.min.distance on choose().
		Properties prop250 = new Properties();
		prop250.setProperty("destination.min.distance", "250.0");
		Properties prop1 = new Properties();
		prop1.setProperty("destination.min.distance", "1.0");
		AnchorChooser chooser250 = new AnchorChooser(country, od, new SchoolRefAccessor(), prop250);
		AnchorChooser chooser1 = new AnchorChooser(country, od, new SchoolRefAccessor(), prop1);

		PopulationRow worker = makePerson("13901", 1, 1, 35, 1, 21, homeLon, homeLat);
		boolean sawDifference = false;
		for (long seed = 1L; seed <= 100L; seed++) {
			if (!chooser250.choose(worker, seed).equals(chooser1.choose(worker, seed))) {
				sawDifference = true;
				break;
			}
		}
		assertTrue(sawDifference, "250 m floor must change chosen work anchor for at least one seed");
	}

	@Test
	public void anchor_carries_chosen_municipality_for_commuter_work_at_home_pupil_and_empty(@TempDir Path tmp)
			throws IOException {
		Country country = new Country();
		City homeCity = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		GMesh homeMesh = new GMesh(MeshUtils.createMesh(3, 139.750, 35.680));
		homeMesh.setEconomics(constantEcon(100.0));
		homeMesh.addFacility(new Facility(1, 139.751, 35.681, "13901", 200.0));
		homeCity.addMesh(homeMesh);

		City destCity = new City(country, "13902", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.760, 35.680));
		GMesh destMesh = new GMesh(MeshUtils.createMesh(3, 139.760, 35.680));
		destMesh.setEconomics(constantEcon(100.0));
		destMesh.addFacility(new Facility(2, 139.761, 35.681, "13902", 200.0));
		destCity.addMesh(destMesh);
		destCity.addSchools(ELabor.HIGH_SCHOOL, new Facility(20, 139.762, 35.682, "13902", 0));

		Path primaryRefFile = tmp.resolve("primary_ref.csv");
		Files.writeString(primaryRefFile,
				"household_id,gcode,lon,lat\n13901_4,13902,139.763,35.683\n", StandardCharsets.UTF_8);
		SchoolRefAccessor schRef = new SchoolRefAccessor();
		schRef.load(primaryRefFile.toString(), ELabor.PRIMARY_SCHOOL);

		CensusODAccessor odOut = loadSyntheticOd(tmp.resolve("od_out.csv"), country,
				"13901,13902,true,true,false,100",
				"13901,13902,false,true,false,100");
		AnchorChooser chooserOut = new AnchorChooser(country, odOut, schRef, 5000.0);

		// 1) Commuter whose OD draw picks destination city 13902.
		Anchor commuter = chooserOut.choose(makePerson("13901", 1, 1, 35, 1, 21, 139.750, 35.680), 1L);
		assertEquals("work", commuter.type());
		assertEquals("13902", commuter.gcode());
		assertEquals("13902", commuter.point().getGcode());

		// 2) Work-at-home worker gets home gcode 13901.
		CensusODAccessor odHome = loadSyntheticOd(tmp.resolve("od_home.csv"), country,
				"13901,13901,true,true,true,100");
		Anchor wfh = new AnchorChooser(country, odHome, schRef, 5000.0)
				.choose(makePerson("13901", 2, 1, 35, 1, 21, 139.750, 35.680), 1L);
		assertEquals("work", wfh.type());
		assertEquals("13901", wfh.gcode());
		assertEquals(139.750, wfh.point().getLon(), 0.0);
		assertEquals(35.680, wfh.point().getLat(), 0.0);

		// 3) High school pupil attending school in 13902.
		Anchor hs = chooserOut.choose(makePerson("13901", 3, 5, 16, 1, 14, 139.750, 35.680), 1L);
		assertEquals("school", hs.type());
		assertEquals("13902", hs.gcode());
		assertEquals("13902", hs.point().getGcode());

		// 4) Primary pupil whose school_ref points to 13902.
		Anchor primary = chooserOut.choose(makePerson("13901", 4, 5, 8, 1, 12, 139.750, 35.680), 1L);
		assertEquals("school", primary.type());
		assertEquals("13902", primary.gcode());
		assertEquals("13902", primary.point().getGcode());

		// 5) Person without an anchor (no-labor and empty failure) has null gcode.
		Anchor noLabor = chooserOut.choose(makePerson("13901", 5, 1, 70, 2, 23, 139.750, 35.680), 1L);
		assertNull(noLabor.type());
		assertNull(noLabor.point());
		assertNull(noLabor.gcode());
		assertNull(noLabor.reason());

		Anchor failed = chooserOut.choose(makePerson("13901", 6, 5, 4, 1, 11, 139.750, 35.680), 1L);
		assertNull(failed.type());
		assertNull(failed.point());
		assertNull(failed.gcode());
		assertEquals("no_preschool_in_city", failed.reason());
	}

	@Test
	public void work_anchor_skips_mesh_with_only_zero_capacity_buildings(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		Mesh meshZero = MeshUtils.createMesh(3, 139.755, 35.680);
		Mesh meshPos = MeshUtils.createMesh(3, 139.768, 35.680);
		assertFalse(meshZero.getCode().equals(meshPos.getCode()),
				"expected two distinct meshes, got " + meshZero.getCode());

		// Same-city work anchor: meshZero has largest primary weight (and is at home) but only 0-capacity building.
		City homeCity = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.755, 35.680));
		GMesh homeZero = new GMesh(meshZero);
		homeZero.setEconomics(constantEcon(10000.0));
		homeZero.addFacility(new Facility(1, 139.7551, 35.6801, "13901", 0.0));
		homeCity.addMesh(homeZero);
		GMesh homePos = new GMesh(meshPos);
		homePos.setEconomics(constantEcon(10.0));
		homePos.addFacility(new Facility(2, 139.7681, 35.6801, "13901", 250.0));
		homeCity.addMesh(homePos);

		// Inter-city work anchor: meshZero has largest primary weight with 0-cap building, meshPos has positive econ.
		City destPosEcon = new City(country, "13902", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.755, 35.680));
		GMesh destZero2 = new GMesh(meshZero);
		destZero2.setEconomics(constantEcon(10000.0));
		destZero2.addFacility(new Facility(3, 139.7552, 35.6802, "13902", 0.0));
		destPosEcon.addMesh(destZero2);
		GMesh destPos2 = new GMesh(meshPos);
		destPos2.setEconomics(constantEcon(10.0));
		destPos2.addFacility(new Facility(4, 139.7682, 35.6802, "13902", 300.0));
		destPosEcon.addMesh(destPos2);

		// Inter-city work anchor hitting building fallback: meshPos has 0 primary weight and positive building cap.
		City destZeroEcon = new City(country, "13903", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.755, 35.680));
		GMesh destZero3 = new GMesh(meshZero);
		destZero3.setEconomics(constantEcon(10000.0));
		destZero3.addFacility(new Facility(5, 139.7553, 35.6803, "13903", 0.0));
		destZeroEcon.addMesh(destZero3);
		GMesh destPos3 = new GMesh(meshPos);
		destPos3.setEconomics(constantEcon(0.0));
		destPos3.addFacility(new Facility(6, 139.7683, 35.6803, "13903", 350.0));
		destZeroEcon.addMesh(destPos3);

		GLonLat home = new GLonLat(139.755, 35.680, "13901");
		PopulationRow worker = makePerson("13901", 1, 1, 35, 1, 21, 139.755, 35.680);

		CensusODAccessor odSame = loadSyntheticOd(tmp.resolve("od_zcap_same.csv"), country,
				"13901,13901,true,true,false,100");
		Anchor sameDirect = AnchorChooser.chooseWorkAnchor(
				country, odSame, home, EGender.MALE, 250.0, fixedSequence(0.0, 0.0, 0.0, 0.0));
		assertEquals("work", sameDirect.type());
		assertEquals("13901", sameDirect.gcode());
		assertNull(sameDirect.reason());
		assertEquals(139.7681, sameDirect.point().getLon(), 1e-9);
		assertEquals(35.6801, sameDirect.point().getLat(), 1e-9);

		CensusODAccessor odInterPos = loadSyntheticOd(tmp.resolve("od_zcap_inter_pos.csv"), country,
				"13901,13902,true,true,false,100");
		Anchor interPosDirect = AnchorChooser.chooseWorkAnchor(
				country, odInterPos, home, EGender.MALE, 250.0, fixedSequence(0.0, 0.0, 0.0, 0.0));
		assertEquals("work", interPosDirect.type());
		assertEquals("13902", interPosDirect.gcode());
		assertNull(interPosDirect.reason());
		assertEquals(139.7682, interPosDirect.point().getLon(), 1e-9);
		assertEquals(35.6802, interPosDirect.point().getLat(), 1e-9);

		CensusODAccessor odInterFb = loadSyntheticOd(tmp.resolve("od_zcap_inter_fb.csv"), country,
				"13901,13903,true,true,false,100");
		AnchorChooser fbChooser = new AnchorChooser(country, odInterFb, new SchoolRefAccessor(), 5000.0);
		for (long seed = 1L; seed <= 20L; seed++) {
			Anchor interFb = fbChooser.choose(worker, seed);
			assertEquals("work", interFb.type());
			assertEquals("13903", interFb.gcode());
			assertNull(interFb.reason(), "work anchor must never record zero_weights when another mesh has capacity");
			assertEquals(139.7683, interFb.point().getLon(), 1e-9);
			assertEquals(35.6803, interFb.point().getLat(), 1e-9);
		}
	}
}
