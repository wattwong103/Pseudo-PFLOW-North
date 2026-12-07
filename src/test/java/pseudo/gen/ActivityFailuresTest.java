package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.geom2.Mesh;
import jp.ac.ut.csis.pflow.geom2.MeshUtils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import pseudo.acs.CensusODAccessor;
import pseudo.acs.DataAccessor;
import pseudo.acs.HolydayAccessor;
import pseudo.acs.MNLParamAccessor;
import pseudo.acs.MkChainAccessor;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.acs.SchoolRefAccessor;
import pseudo.core.FailureCounts;
import pseudo.core.PersonId;
import pseudo.core.PointFormat;
import pseudo.core.RunFolder;
import pseudo.gen.ActivityGenerator.GeneratedActivity;
import pseudo.gen.ActivityGenerator.PersonDayPlan;
import pseudo.gen.ActivityGenerator.RunResult;
import pseudo.res.Activity;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EMarkov;
import pseudo.res.EPTCity;
import pseudo.res.EPurpose;
import pseudo.res.ETransition;
import pseudo.res.Facility;
import pseudo.res.GLonLat;
import pseudo.res.GMesh;
import pseudo.res.HouseHold;
import pseudo.res.Person;

public class ActivityFailuresTest {

	private static final Path FIXTURE_ROOT = Paths.get("src", "test", "resources", "fixture_v33");
	private static final Path FIXTURE_CENSUS = FIXTURE_ROOT.resolve("census");
	private static final Path FIXTURE_PROC = FIXTURE_ROOT.resolve("processing");
	private static final int[] ALL_PURPOSES = {1, 2, 3, 4, 100, 200, 300, 400, 500};
	private static final int[] ALL_TRANSITIONS = {0, 1, 2, 3, 100, 200, 300, 400, 500};

	private static Path writeDeterministicMarkov(Path file, Map<Integer, Integer> slotToTransition)
			throws IOException {
		StringBuilder sb = new StringBuilder();
		for (int slot = 0; slot < 96; slot++) {
			int hh = (slot * 15) / 60;
			int mm = (slot * 15) % 60;
			sb.append(String.format(java.util.Locale.ROOT, "%02d:%02d", hh, mm));
			int forcedTrans = slotToTransition.getOrDefault(slot, 0);
			for (int p : ALL_PURPOSES) {
				sb.append(',').append(p);
				for (int t : ALL_TRANSITIONS) {
					sb.append(' ').append(t).append(' ')
							.append(t == forcedTrans ? "1.0000" : "0.0000");
				}
			}
			sb.append('\n');
		}
		Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
		return file;
	}

	private static MNLParamAccessor loadFixtureMnl() {
		MNLParamAccessor mnl = new MNLParamAccessor();
		mnl.add(FIXTURE_PROC.resolve("mnl/labor_params.csv").toString(), ELabor.WORKER);
		mnl.add(FIXTURE_PROC.resolve("mnl/nolabor_params.csv").toString(), ELabor.NO_LABOR);
		String s1 = FIXTURE_PROC.resolve("mnl/student1_params.csv").toString();
		mnl.add(s1, ELabor.PRE_SCHOOL);
		mnl.add(s1, ELabor.PRIMARY_SCHOOL);
		mnl.add(s1, ELabor.SECONDARY_SCHOOL);
		String s2 = FIXTURE_PROC.resolve("mnl/student2_params.csv").toString();
		mnl.add(s2, ELabor.HIGH_SCHOOL);
		mnl.add(s2, ELabor.JUNIOR_COLLEGE);
		mnl.add(s2, ELabor.COLLEGE);
		return mnl;
	}

	@Test
	public void a_failed_destination_keeps_the_rest_of_the_day(@TempDir Path tmp) throws IOException {
		// Build a city with positive SHOPPING and EATING econ weights and a shop,
		// where EATING has NO restaurants and NO buildings -> unfound destination ("no_destination")!
		Country country = new Country();
		City city = new City(country, "13101", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.7500000, 35.6800000));
		Mesh mesh = MeshUtils.createMesh(3, 139.7500000, 35.6800000);
		GMesh gmesh = new GMesh(mesh);
		List<Double> econ = new ArrayList<>();
		for (int i = 0; i < 16; i++) {
			econ.add(100.0);
		}
		gmesh.setEconomics(econ);
		gmesh.addRetail(new Facility(1, 139.7520000, 35.6810000, "13101", 100.0));
		// Note: 0 restaurants and 0 buildings (gmesh.getFacilities() is empty) -> EATING fails with null!
		city.addMesh(gmesh);

		// Slot 36 (09:00) -> SHOPPING (100), Slot 48 (12:00) -> EATING (200, fails!), Slot 68 (17:00) -> HOME (1)
		Map<Integer, Integer> schedule = new HashMap<>();
		schedule.put(36, 100);
		schedule.put(48, 200);
		schedule.put(68, 1);
		Path mkFile = writeDeterministicMarkov(tmp.resolve("mk_fail_mid.csv"), schedule);

		Map<EMarkov, Map<EGender, MkChainAccessor>> mrkMap = new HashMap<>();
		Map<EGender, MkChainAccessor> byGender = new HashMap<>();
		byGender.put(EGender.MALE, new MkChainAccessor(mkFile.toString()));
		mrkMap.put(EMarkov.NOLABOR_JUNIOR, byGender);

		Properties prop = new Properties();
		prop.setProperty("run.number", "1");
		prop.setProperty("numThreads", "1");
		NonCommuterActivityGenerator gen = new NonCommuterActivityGenerator(
				country, mrkMap, loadFixtureMnl(), prop);

		long pid = PersonId.of("13101", 1, 1);
		HouseholdRow hh = new HouseholdRow("13101_1", "13101", 139.7500000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 23, 0, 0,
				null, null, null, null, 1.0);

		FailureCounts counts = new FailureCounts();
		List<PersonDayPlan> plans = gen.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(person, hh, 23)), counts);

		assertEquals(1, plans.size());
		PersonDayPlan plan = plans.get(0);
		assertEquals(1, plan.droppedActivities(), "only the failed EATING move is dropped");
		assertEquals(3, plan.activities().size(), "HOME -> SHOPPING -> HOME stays intact");
		assertEquals(1, plan.activities().get(0).purpose());
		assertEquals(100, plan.activities().get(1).purpose());
		assertEquals(1, plan.activities().get(2).purpose());
		assertEquals(1L, counts.failureCount("13101", "no_destination"));
		assertEquals(1L, counts.noteCount("13101", "dropped_activities"));
	}

	@Test
	public void a_cleared_day_no_longer_happens(@TempDir Path tmp) throws IOException, FactoryException {
		// Check both V3.3 plans across fixture runs AND legacy Activity durations when a later move fails.
		RunFolder rf = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_no_clear");
		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());

		for (long runNum = 1L; runNum <= 5L; runNum++) {
			RunResult res = ActivityGenerator.generate(
					rf, ActivityStreamsTest.fixtureProps(rf.dir(), runNum, 2), runNum, holyday);
			for (List<PersonDayPlan> plans : res.plansByCity().values()) {
				for (PersonDayPlan p : plans) {
					assertFalse(p.activities().isEmpty());
					assertEquals(0L, p.activities().get(0).transitionS());
					assertEquals(1, p.activities().get(0).purpose());
				}
			}
		}

		// Also verify on legacy assign(List<HouseHold>) that if every destination fails,
		// the single HOME Activity retains duration 86400 (never shortened in place).
		Country country = new Country();
		new City(country, "13101", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.7500000, 35.6800000));
		Map<Integer, Integer> schedule = Map.of(36, 100, 48, 200);
		Path mkFile = writeDeterministicMarkov(tmp.resolve("mk_all_fail.csv"), schedule);
		Map<EMarkov, Map<EGender, MkChainAccessor>> mrkMap = Map.of(
				EMarkov.NOLABOR_JUNIOR, Map.of(EGender.MALE, new MkChainAccessor(mkFile.toString())));
		NonCommuterActivityGenerator gen = new NonCommuterActivityGenerator(country, mrkMap, loadFixtureMnl());

		HouseHold hh = new HouseHold("13101_1", 16, "13101", new GLonLat(139.7500000, 35.6800000, "13101"));
		Person p = new Person(hh, PersonId.of("13101", 1, 1), 35, EGender.MALE, ELabor.NO_LABOR);
		gen.assign(List.of(hh));

		assertEquals(1, p.getActivities().size());
		Activity only = p.getActivities().get(0);
		assertEquals(EPurpose.HOME, only.getPurpose());
		assertEquals(0L, only.getStartTime());
		assertEquals(86400L, only.getDuration(), "home activity duration must never be shortened below 86400");
	}

	@Test
	public void a_worker_without_an_anchor_drops_the_work_move_and_is_counted(@TempDir Path tmp)
			throws IOException {
		Country country = new Country();
		City city = new City(country, "13101", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.7500000, 35.6800000));
		Mesh mesh = MeshUtils.createMesh(3, 139.7500000, 35.6800000);
		GMesh gmesh = new GMesh(mesh);
		List<Double> econ = new ArrayList<>();
		for (int i = 0; i < 16; i++) {
			econ.add(100.0);
		}
		gmesh.setEconomics(econ);
		gmesh.addRetail(new Facility(1, 139.7520000, 35.6810000, "13101", 100.0));
		city.addMesh(gmesh);

		// Slot 32 -> OFFICE (2, no anchor -> dropped), Slot 40 -> OFFICE (2, no anchor -> dropped again),
		// Slot 52 -> SHOPPING (100, succeeds!), Slot 68 -> HOME (1, succeeds!)
		Map<Integer, Integer> schedule = new HashMap<>();
		schedule.put(32, 2);
		schedule.put(40, 2);
		schedule.put(52, 100);
		schedule.put(68, 1);
		Path mkFile = writeDeterministicMarkov(tmp.resolve("mk_no_anchor.csv"), schedule);

		Map<EMarkov, Map<EGender, MkChainAccessor>> mrkMap = Map.of(
				EMarkov.LABOR, Map.of(EGender.MALE, new MkChainAccessor(mkFile.toString())));
		CensusODAccessor odAcs = new CensusODAccessor(
				FIXTURE_PROC.resolve("city_census_od.csv").toString(), country);
		CommuterActivityGenerator gen = new CommuterActivityGenerator(
				country, mrkMap, loadFixtureMnl(), odAcs);

		long pid = PersonId.of("13101", 7, 1);
		HouseholdRow hh = new HouseholdRow("13101_7", "13101", 139.7500000, 35.6800000, 16, 1, 1);
		PersonRow workerNoAnchor = new PersonRow(
				pid, "13101_7", "13101", 40, 1, 40, "head", 21, 1, 0, null, null, null, null, 1.0);

		FailureCounts counts = new FailureCounts();
		List<PersonDayPlan> plans = gen.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(workerNoAnchor, hh, 21)), counts);

		PersonDayPlan plan = plans.get(0);
		assertEquals(2, plan.droppedActivities(), "both OFFICE moves without anchor must be dropped");
		assertEquals(3, plan.activities().size(), "HOME -> SHOPPING -> HOME stays remain");
		assertEquals(1, plan.activities().get(0).purpose());
		assertEquals(100, plan.activities().get(1).purpose());
		assertEquals(1, plan.activities().get(2).purpose());

		// Person counted once under no_anchor even though 2 OFFICE moves failed; carAccess=1 split recorded.
		assertEquals(1L, counts.failureCount("13101", "no_anchor"));
		assertEquals(0L, counts.failureCountByCarAccess("13101", "no_anchor", false));
		assertEquals(1L, counts.failureCountByCarAccess("13101", "no_anchor", true));
		assertEquals(2L, counts.noteCount("13101", "dropped_activities"));
	}

	@Test
	public void all_zero_destination_weights_drop_the_activity_with_reason_zero_weights(@TempDir Path tmp)
			throws IOException, FactoryException {
		// Direct test: HOSPITAL (300) in a city with 0 hospitals and building capacity 0 -> zero_weights.
		Country country = new Country();
		City city = new City(country, "13102", EPTCity.NO_BIG3, ECity.UNDER10,
				10.0, 1000.0, 1000.0, new LonLat(139.7450000, 35.6760000));
		Mesh mesh = MeshUtils.createMesh(3, 139.7450000, 35.6760000);
		GMesh gmesh = new GMesh(mesh);
		List<Double> econ = new ArrayList<>();
		for (int i = 0; i < 16; i++) {
			econ.add(100.0);
		}
		gmesh.setEconomics(econ);
		gmesh.addRetail(new Facility(1, 139.7460000, 35.6770000, "13102", 100.0));
		gmesh.addFacility(new Facility(2, 139.7465000, 35.6775000, "13102", 0.0));
		city.addMesh(gmesh);

		Map<Integer, Integer> schedule = Map.of(34, 300, 50, 100, 68, 1);
		Path mkFile = writeDeterministicMarkov(tmp.resolve("mk_zero_w.csv"), schedule);
		Map<EMarkov, Map<EGender, MkChainAccessor>> mrkMap = Map.of(
				EMarkov.NOLABOR_JUNIOR, Map.of(EGender.FEMALE, new MkChainAccessor(mkFile.toString())));
		NonCommuterActivityGenerator gen = new NonCommuterActivityGenerator(
				country, mrkMap, loadFixtureMnl());

		long pid = PersonId.of("13102", 1, 2);
		HouseholdRow hh = new HouseholdRow("13102_1", "13102", 139.7450000, 35.6760000, 3, 2, 0);
		PersonRow person = new PersonRow(
				pid, "13102_1", "13102", 35, 2, 35, "spouse", 23, 0, 0, null, null, null, null, 1.0);

		FailureCounts counts = new FailureCounts();
		PersonDayPlan plan = gen.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(person, hh, 23)), counts).get(0);

		assertEquals(1, plan.droppedActivities());
		assertEquals(3, plan.activities().size(), "HOSPITAL dropped by zero_weights; SHOPPING and HOME kept");
		assertEquals(100, plan.activities().get(1).purpose());
		assertEquals(1L, counts.failureCount("13102", "zero_weights"));

		// Also verify over fixture runs 1..5 that 13102 records structured failure counts (no_anchor) without crashing
		// and does not drop hospital activities as zero_weights now that building fallback runs on the first pick.
		RunFolder rf = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_fixture_zw");
		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		long totalZeroWeights = 0L;
		long totalNoAnchor = 0L;
		for (long runNum = 1L; runNum <= 5L; runNum++) {
			RunResult res = ActivityGenerator.generate(
					rf, ActivityStreamsTest.fixtureProps(rf.dir(), runNum, 2), runNum, holyday);
			assertNotNull(res.failureCounts());
			totalZeroWeights += res.failureCounts().failureCount("13102", "zero_weights");
			totalNoAnchor += res.failureCounts().failureCount("13102", "no_anchor");
		}
		assertEquals(0L, totalZeroWeights,
				"fixture 13102 must fall back to buildings for hospitals rather than recording zero_weights");
		assertTrue(totalNoAnchor >= 1L,
				"fixture 13102 must record no_anchor for preschool children across 5 simulated days");
	}

	@Test
	public void city_without_hospital_falls_back_to_building_with_place_fallback_and_no_zero_weights(
			@TempDir Path tmp) throws IOException, FactoryException {
		// Fixture city 13102 has zero hospitals and positive-capacity buildings in city_tatemono.csv.
		Country country = new Country();
		DataAccessor.loadCityData(FIXTURE_PROC.resolve("city_boundary.csv").toString(), country);
		DataAccessor.loadHospitalData(FIXTURE_PROC.resolve("city_hospital.csv").toString(), country);
		DataAccessor.loadEconomicCensus(FIXTURE_PROC.resolve("mesh_ecensus.csv").toString(), country);
		DataAccessor.loadZenrinTatemono(FIXTURE_PROC.resolve("city_tatemono.csv").toString(), country, 1);

		// Keep only city 13102 in a single-city Country so the MNL city choice always picks 13102.
		Country only13102 = new Country();
		City orig13102 = country.getCity("13102");
		City copy13102 = new City(only13102, "13102", orig13102.getPTType(), orig13102.getType(),
				orig13102.getArea(), orig13102.getPopRatio(), orig13102.getOfficeRatio(),
				new LonLat(orig13102.getLon(), orig13102.getLat()));
		for (GMesh m : orig13102.getMeshes()) {
			assertTrue(m.getHospitals().isEmpty(), "fixture 13102 must have no hospitals");
			copy13102.addMesh(m);
		}

		Path mkFile = writeDeterministicMarkov(tmp.resolve("mk_hosp_fb.csv"), Map.of(34, 300, 68, 1));
		Map<EMarkov, Map<EGender, MkChainAccessor>> mrkMap = Map.of(
				EMarkov.NOLABOR_JUNIOR, Map.of(EGender.FEMALE, new MkChainAccessor(mkFile.toString())));
		NonCommuterActivityGenerator gen = new NonCommuterActivityGenerator(
				only13102, mrkMap, loadFixtureMnl());

		long pid = PersonId.of("13102", 1, 2);
		HouseholdRow hh = new HouseholdRow("13102_1", "13102", 139.7068000, 35.6548000, 3, 2, 0);
		PersonRow person = new PersonRow(
				pid, "13102_1", "13102", 35, 2, 35, "spouse", 23, 0, 0, null, null, null, null, 1.0);

		FailureCounts counts = new FailureCounts();
		PersonDayPlan plan = gen.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(person, hh, 23)), counts).get(0);

		assertEquals(0, plan.droppedActivities(), "hospital activity must fall back to a building, not drop");
		assertEquals(3, plan.activities().size());
		GeneratedActivity hosp = plan.activities().get(1);
		assertEquals(300, hosp.purpose());
		assertEquals("building", hosp.placeKind());
		assertEquals(1, hosp.placeFallback());
		assertEquals(1L, counts.noteCount("13102", "place_fallback"));
		assertEquals(0L, counts.failureCount("13102", "zero_weights"));
	}

	@Test
	public void same_city_home_on_mesh_centre_uses_distance_floor_and_never_gives_infinite_weight() {
		double wZero = AbstractActivityGenerator.sameCityMeshWeight(100.0, 0.0, 250.0);
		assertTrue(Double.isFinite(wZero));
		assertEquals(100.0 / (250.0 * 250.0), wZero, 1e-15);

		Country country = new Country();
		City city = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.755, 35.680));

		Mesh meshA = MeshUtils.createMesh(3, 139.755, 35.680);
		Mesh meshB = MeshUtils.createMesh(3, 139.768, 35.680);
		assertTrue(meshA.getCode().compareTo(meshB.getCode()) < 0,
				"expected meshA (" + meshA.getCode() + ") < meshB (" + meshB.getCode() + ")");

		List<Double> econA = new ArrayList<>(16);
		List<Double> econB = new ArrayList<>(16);
		for (int i = 0; i < 16; i++) {
			econA.add(100.0);
			econB.add(1000.0);
		}
		GMesh gA = new GMesh(meshA);
		gA.setEconomics(econA);
		gA.addFacility(new Facility(1, meshA.getCenter().getLon(), meshA.getCenter().getLat(), "13901", 100.0));
		city.addMesh(gA);

		GMesh gB = new GMesh(meshB);
		gB.setEconomics(econB);
		gB.addFacility(new Facility(2, meshB.getCenter().getLon(), meshB.getCenter().getLat(), "13901", 100.0));
		city.addMesh(gB);

		// Place origin EXACTLY on meshA's centre so Hubeny distance to meshA is 0.0 m.
		GLonLat onCenter = new GLonLat(meshA.getCenter().getLon(), meshA.getCenter().getLat(), "13901");

		// A draw near 1.0 must still reach meshB, proving meshA did not get infinite weight.
		AbstractActivityGenerator.ChosenDestination pickedB = AbstractActivityGenerator.chooseDestination2Detailed(
				onCenter, city, ETransition.OFFICE, EGender.MALE, 250.0, () -> 0.99);
		assertNotNull(pickedB);
		assertEquals(meshB.getCenter().getLon(), pickedB.point().getLon(), 1e-9);
		assertEquals(meshB.getCenter().getLat(), pickedB.point().getLat(), 1e-9);

		// And a draw near 0.0 picks meshA.
		AbstractActivityGenerator.ChosenDestination pickedA = AbstractActivityGenerator.chooseDestination2Detailed(
				onCenter, city, ETransition.OFFICE, EGender.MALE, 250.0, () -> 0.01);
		assertNotNull(pickedA);
		assertEquals(meshA.getCenter().getLon(), pickedA.point().getLon(), 1e-9);
	}

	@Test
	public void five_arg_choice_free_destination_returns_origin_city_gcode() {
		Country country = new Country();
		new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		City neighbor = new City(country, "13902", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.755, 35.680));

		GMesh gm = new GMesh(MeshUtils.createMesh(3, 139.755, 35.680));
		List<Double> econ = new ArrayList<>(16);
		for (int i = 0; i < 16; i++) {
			econ.add(100.0);
		}
		gm.setEconomics(econ);
		gm.addRetail(new Facility(1, 139.755, 35.680, "13902", 100.0));
		gm.addFacility(new Facility(2, 139.756, 35.681, "13902", 200.0));
		neighbor.addMesh(gm);

		NonCommuterActivityGenerator gen = new NonCommuterActivityGenerator(country, Map.of(), null);
		GLonLat origin = new GLonLat(139.750, 35.680, "13901");

		// Direct retail match in neighbor city 13902 must return origin city's gcode "13901".
		GLonLat shopLoc = gen.choiceFreeDestination(origin, ETransition.SHOPPING, EGender.MALE, 5000, () -> 0.0);
		assertNotNull(shopLoc);
		assertEquals("13901", shopLoc.getGcode());
		assertEquals(139.755, shopLoc.getLon(), 1e-9);

		// Building fallback path (HOSPITAL with no hospitals) must also return origin city's gcode "13901".
		GLonLat fallbackLoc = gen.choiceFreeDestination(origin, ETransition.HOSPITAL, EGender.MALE, 5000, () -> 0.0);
		assertNotNull(fallbackLoc);
		assertEquals("13901", fallbackLoc.getGcode());
		assertEquals(139.756, fallbackLoc.getLon(), 1e-9);
	}

	@Test
	public void work_moves_go_to_the_anchor_point(@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_anchor_pts");
		Map<Long, PersonRow> personById = new HashMap<>();
		Map<String, HouseholdRow> hhById = new HashMap<>();
		for (String gcode : new String[]{"13101", "13102"}) {
			hhById.putAll(PersonsTableAccessor.readHouseholds(rf.householdsFile(gcode)));
			for (PersonRow p : PersonsTableAccessor.readPersons(rf.personsFile(gcode))) {
				personById.put(p.personId, p);
			}
		}

		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		int checkedOutOfHomeWorkMoves = 0;
		int checkedWorkAtHomeMoves = 0;
		int checkedSchoolMoves = 0;

		for (long runNum = 1L; runNum <= 10L; runNum++) {
			RunResult res = ActivityGenerator.generate(
					rf, ActivityStreamsTest.fixtureProps(rf.dir(), runNum, 4), runNum, holyday);
			for (List<PersonDayPlan> cityPlans : res.plansByCity().values()) {
				for (PersonDayPlan plan : cityPlans) {
					PersonRow pr = personById.get(plan.personId());
					HouseholdRow hh = hhById.get(pr.householdId);
					for (GeneratedActivity act : plan.activities()) {
						if (act.purpose() == ETransition.OFFICE.getId()) {
							assertEquals("work", pr.anchorType);
							boolean atHome = PointFormat.lonLat(pr.anchorLon).equals(PointFormat.lonLat(hh.homeLon))
									&& PointFormat.lonLat(pr.anchorLat).equals(PointFormat.lonLat(hh.homeLat));
							assertEquals(atHome ? "home" : "work", act.placeKind(),
									"work-at-home stays must have place_kind='home' (design 4.2)");
							assertEquals(0, act.placeFallback());
							assertEquals(PointFormat.lonLat(pr.anchorLon), PointFormat.lonLat(act.lon()),
									"work move must land on person's anchor_lon");
							assertEquals(PointFormat.lonLat(pr.anchorLat), PointFormat.lonLat(act.lat()),
									"work move must land on person's anchor_lat");
							if (atHome) {
								checkedWorkAtHomeMoves++;
							} else {
								checkedOutOfHomeWorkMoves++;
							}
						} else if (act.purpose() == ETransition.SCHOOL.getId()) {
							assertEquals("school", pr.anchorType);
							boolean atHome = PointFormat.lonLat(pr.anchorLon).equals(PointFormat.lonLat(hh.homeLon))
									&& PointFormat.lonLat(pr.anchorLat).equals(PointFormat.lonLat(hh.homeLat));
							assertEquals(atHome ? "home" : "school", act.placeKind());
							assertEquals(0, act.placeFallback());
							assertEquals(PointFormat.lonLat(pr.anchorLon), PointFormat.lonLat(act.lon()),
									"school move must land on person's anchor_lon");
							assertEquals(PointFormat.lonLat(pr.anchorLat), PointFormat.lonLat(act.lat()),
									"school move must land on person's anchor_lat");
							checkedSchoolMoves++;
						}
					}
				}
			}
		}

		assertTrue(checkedOutOfHomeWorkMoves > 0, "expected out-of-home work moves in fixture");
		assertTrue(checkedWorkAtHomeMoves > 0, "expected work-at-home moves in fixture with place_kind='home'");
		assertTrue(checkedSchoolMoves > 0, "expected school moves in fixture");
	}

	@Test
	public void work_at_home_and_school_at_home_emit_place_kind_home(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		City city = new City(country, "13101", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.7500000, 35.6800000));
		Mesh mesh = MeshUtils.createMesh(3, 139.7500000, 35.6800000);
		GMesh gmesh = new GMesh(mesh);
		List<Double> econ = new ArrayList<>();
		for (int i = 0; i < 16; i++) {
			econ.add(100.0);
		}
		gmesh.setEconomics(econ);
		gmesh.addRetail(new Facility(1, 139.7520000, 35.6810000, "13101", 100.0));
		city.addMesh(gmesh);

		Path workerMk = writeDeterministicMarkov(
				tmp.resolve("mk_wfh.csv"), Map.of(32, 2, 52, 100, 68, 1));
		CensusODAccessor odAcs = new CensusODAccessor(
				FIXTURE_PROC.resolve("city_census_od.csv").toString(), country);
		CommuterActivityGenerator commuter = new CommuterActivityGenerator(
				country,
				Map.of(EMarkov.LABOR, Map.of(EGender.MALE, new MkChainAccessor(workerMk.toString()))),
				loadFixtureMnl(),
				odAcs);

		HouseholdRow hh = new HouseholdRow("13101_1", "13101", 139.7500000, 35.6800000, 16, 1, 1);
		PersonRow wfhWorker = new PersonRow(
				PersonId.of("13101", 1, 1), "13101_1", "13101", 35, 1, 35, "head", 21, 1, 0,
				"work", 139.7500000, 35.6800000, "13101", 1.0);
		PersonDayPlan wfhPlan = commuter.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(wfhWorker, hh, 21)),
				new FailureCounts()).get(0);
		assertEquals(4, wfhPlan.activities().size());
		assertEquals(2, wfhPlan.activities().get(1).purpose());
		assertEquals("home", wfhPlan.activities().get(1).placeKind(),
				"OFFICE transition at household home point must carry place_kind='home'");
		assertEquals(0, wfhPlan.activities().get(1).placeFallback());

		Path studentMk = writeDeterministicMarkov(
				tmp.resolve("mk_sfh.csv"), Map.of(32, 3, 68, 1));
		StudentActivityGenerator studentGen = new StudentActivityGenerator(
				country,
				Map.of(EMarkov.STUDENT2, Map.of(EGender.MALE, new MkChainAccessor(studentMk.toString()))),
				loadFixtureMnl(),
				odAcs,
				new SchoolRefAccessor());
		PersonRow homeStudent = new PersonRow(
				PersonId.of("13101", 2, 5), "13101_1", "13101", 19, 1, 15, "child", 15, 0, 0,
				"school", 139.7500000, 35.6800000, "13101", 1.0);
		PersonDayPlan sfhPlan = studentGen.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(homeStudent, hh, 15)),
				new FailureCounts()).get(0);
		assertEquals(3, sfhPlan.activities().get(1).purpose());
		assertEquals("home", sfhPlan.activities().get(1).placeKind(),
				"SCHOOL transition at household home point must carry place_kind='home'");
		assertEquals(0, sfhPlan.activities().get(1).placeFallback());
	}

	@Test
	public void no_stay_has_purpose_school_for_a_worker(@TempDir Path tmp) throws IOException, FactoryException {
		// Direct test of register claim 5:
		// 1) Worker Markov chain forces SCHOOL (3) at slot 32 -> must be filtered to FREE (400).
		// 2) Student Markov chain forces OFFICE (2) at slot 32 and BUSINESS (500) at slot 40 -> both become FREE (400).
		Country country = new Country();
		City city = new City(country, "13101", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.7500000, 35.6800000));
		Mesh mesh = MeshUtils.createMesh(3, 139.7500000, 35.6800000);
		GMesh gmesh = new GMesh(mesh);
		List<Double> econ = new ArrayList<>();
		for (int i = 0; i < 16; i++) {
			econ.add(100.0);
		}
		gmesh.setEconomics(econ);
		gmesh.addFacility(new Facility(1, 139.7520000, 35.6810000, "13101", 250.0));
		city.addMesh(gmesh);

		Path workerMk = writeDeterministicMarkov(tmp.resolve("mk_worker_school.csv"), Map.of(32, 3, 68, 1));
		CensusODAccessor odAcs = new CensusODAccessor(
				FIXTURE_PROC.resolve("city_census_od.csv").toString(), country);
		CommuterActivityGenerator commuter = new CommuterActivityGenerator(
				country,
				Map.of(EMarkov.LABOR, Map.of(EGender.MALE, new MkChainAccessor(workerMk.toString()))),
				loadFixtureMnl(),
				odAcs);

		HouseholdRow hh = new HouseholdRow("13101_1", "13101", 139.7500000, 35.6800000, 16, 1, 0);
		PersonRow worker = new PersonRow(
				PersonId.of("13101", 1, 1), "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
				"work", 139.7520000, 35.6810000, "13101", 1.0);
		PersonDayPlan workerPlan = commuter.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(worker, hh, 21)),
				new FailureCounts()).get(0);
		assertEquals(400, workerPlan.activities().get(1).purpose(),
				"worker SCHOOL transition must be filtered to FREE (400) before reading purpose");

		Path studentMk = writeDeterministicMarkov(
				tmp.resolve("mk_student_office_biz.csv"), Map.of(32, 2, 40, 500, 68, 1));
		StudentActivityGenerator studentGen = new StudentActivityGenerator(
				country,
				Map.of(EMarkov.STUDENT2, Map.of(EGender.MALE, new MkChainAccessor(studentMk.toString()))),
				loadFixtureMnl(),
				odAcs,
				new SchoolRefAccessor());
		PersonRow student = new PersonRow(
				PersonId.of("13101", 2, 5), "13101_1", "13101", 19, 1, 15, "child", 15, 0, 0,
				"school", 139.7520000, 35.6810000, "13101", 1.0);
		PersonDayPlan studentPlan = studentGen.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(student, hh, 15)),
				new FailureCounts()).get(0);
		assertEquals(400, studentPlan.activities().get(1).purpose(),
				"student OFFICE transition must become FREE (400)");
		assertEquals(400, studentPlan.activities().get(2).purpose(),
				"student BUSINESS transition must become FREE (400)");

		// Also verify across 10 full fixture runs: no worker ever has purpose 3, and no student has 2 or 500.
		RunFolder rf = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_claim5_fixture");
		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		for (long runNum = 1L; runNum <= 10L; runNum++) {
			RunResult res = ActivityGenerator.generate(
					rf, ActivityStreamsTest.fixtureProps(rf.dir(), runNum, 4), runNum, holyday);
			for (List<PersonDayPlan> plans : res.plansByCity().values()) {
				for (PersonDayPlan p : plans) {
					if (p.laborToday() == 21) {
						for (GeneratedActivity a : p.activities()) {
							assertTrue(a.purpose() != 3, "worker must never get SCHOOL purpose 3");
						}
					} else if (p.laborToday() >= 11 && p.laborToday() <= 16) {
						for (GeneratedActivity a : p.activities()) {
							assertTrue(a.purpose() != 2 && a.purpose() != 500,
									"student must never get OFFICE (2) or BUSINESS (500) purpose");
						}
					}
				}
			}
		}
	}

	@Test
	public void out_of_home_anchor_stays_in_anchor_gcode_municipality(@TempDir Path tmp) throws IOException {
		for (java.lang.reflect.Method m : CommuterActivityGenerator.class.getDeclaredMethods()) {
			assertFalse("resolveWorkAnchorGcode".equals(m.getName()),
					"CommuterActivityGenerator.resolveWorkAnchorGcode heuristic must be removed");
		}
		for (java.lang.reflect.Method m : StudentActivityGenerator.class.getDeclaredMethods()) {
			assertFalse("resolveSchoolAnchorGcode".equals(m.getName()),
					"StudentActivityGenerator.resolveSchoolAnchorGcode heuristic must be removed");
		}

		// Two municipalities ~55 km apart; max.destination.search.distance = 1000 m keeps free searches
		// strictly inside the current stay's municipality. The anchor point lies inside city 13901's mesh
		// (with a decoy building and decoy college there), while persons.anchor_gcode names 13902.
		Country country = new Country();
		City cityHome = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.7000000, 35.6000000));
		City cityAnchor = new City(country, "13902", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.7000000, 36.1000000));

		List<Double> econ = new ArrayList<>(16);
		for (int i = 0; i < 16; i++) {
			econ.add(100.0);
		}

		double anchorLon = 139.7020000;
		double anchorLat = 35.6020000;
		GMesh homeMesh = new GMesh(MeshUtils.createMesh(3, anchorLon, anchorLat));
		homeMesh.setEconomics(econ);
		homeMesh.addFacility(new Facility(1, anchorLon, anchorLat, "13901", 200.0));
		homeMesh.addRetail(new Facility(2, 139.7010000, 35.6010000, "13901", 100.0));
		cityHome.addMesh(homeMesh);
		cityHome.addSchools(ELabor.COLLEGE, new Facility(3, anchorLon, anchorLat, "13901", 0));

		double anchorCityShopLon = 139.7010000;
		double anchorCityShopLat = 36.1010000;
		GMesh anchorMesh = new GMesh(MeshUtils.createMesh(3, anchorCityShopLon, anchorCityShopLat));
		anchorMesh.setEconomics(econ);
		anchorMesh.addRetail(new Facility(4, anchorCityShopLon, anchorCityShopLat, "13902", 100.0));
		cityAnchor.addMesh(anchorMesh);

		Properties prop = new Properties();
		prop.setProperty("run.number", "1");
		prop.setProperty("numThreads", "1");
		prop.setProperty("max.destination.search.distance", "1000");

		HouseholdRow hh = new HouseholdRow("13901_1", "13901", 139.7000000, 35.6000000, 16, 2, 0);

		// Worker: OFFICE -> SHOPPING -> HOME; SHOPPING must search inside anchor_gcode (13902).
		Path workerMk = writeDeterministicMarkov(tmp.resolve("mk_anchor_work.csv"), Map.of(32, 2, 52, 100, 68, 1));
		CommuterActivityGenerator commuter = new CommuterActivityGenerator(
				country,
				Map.of(EMarkov.LABOR, Map.of(EGender.MALE, new MkChainAccessor(workerMk.toString()))),
				loadFixtureMnl(),
				null,
				prop);
		PersonRow worker = new PersonRow(
				PersonId.of("13901", 1, 1), "13901_1", "13901", 35, 1, 35, "head", 21, 0, 0,
				"work", anchorLon, anchorLat, "13902", 1.0);
		PersonDayPlan workerPlan = commuter.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(worker, hh, 21)),
				new FailureCounts()).get(0);
		assertEquals(4, workerPlan.activities().size());
		assertEquals("work", workerPlan.activities().get(1).placeKind());
		assertEquals(100, workerPlan.activities().get(2).purpose());
		assertEquals(anchorCityShopLon, workerPlan.activities().get(2).lon(), 1e-9);
		assertEquals(anchorCityShopLat, workerPlan.activities().get(2).lat(), 1e-9,
				"shopping after OFFICE must stay in persons.anchor_gcode (13902)");

		// Student: SCHOOL -> SHOPPING -> HOME; SHOPPING must search inside anchor_gcode (13902).
		Path studentMk = writeDeterministicMarkov(tmp.resolve("mk_anchor_school.csv"), Map.of(32, 3, 52, 100, 68, 1));
		StudentActivityGenerator studentGen = new StudentActivityGenerator(
				country,
				Map.of(EMarkov.STUDENT2, Map.of(EGender.MALE, new MkChainAccessor(studentMk.toString()))),
				loadFixtureMnl(),
				null,
				new SchoolRefAccessor(),
				prop);
		PersonRow student = new PersonRow(
				PersonId.of("13901", 1, 2), "13901_1", "13901", 19, 1, 15, "child", 15, 0, 0,
				"school", anchorLon, anchorLat, "13902", 1.0);
		PersonDayPlan studentPlan = studentGen.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(student, hh, 15)),
				new FailureCounts()).get(0);
		assertEquals(4, studentPlan.activities().size());
		assertEquals("school", studentPlan.activities().get(1).placeKind());
		assertEquals(100, studentPlan.activities().get(2).purpose());
		assertEquals(anchorCityShopLon, studentPlan.activities().get(2).lon(), 1e-9);
		assertEquals(anchorCityShopLat, studentPlan.activities().get(2).lat(), 1e-9,
				"shopping after SCHOOL must stay in persons.anchor_gcode (13902)");
	}

	@Test
	public void building_fallback_skips_mesh_with_only_zero_capacity_buildings(@TempDir Path tmp)
			throws IOException {
		Country country = new Country();
		City city = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.755, 35.680));

		Mesh meshZero = MeshUtils.createMesh(3, 139.755, 35.680);
		Mesh meshPos = MeshUtils.createMesh(3, 139.768, 35.680);
		assertFalse(meshZero.getCode().equals(meshPos.getCode()),
				"expected two distinct meshes, got " + meshZero.getCode());

		List<Double> bigEcon = new ArrayList<>(16);
		List<Double> smallEcon = new ArrayList<>(16);
		List<Double> zeroEcon = new ArrayList<>(16);
		for (int i = 0; i < 16; i++) {
			bigEcon.add(10000.0);
			smallEcon.add(10.0);
			zeroEcon.add(0.0);
		}

		GMesh gZero = new GMesh(meshZero);
		gZero.setEconomics(bigEcon);
		gZero.addFacility(new Facility(1, 139.7551, 35.6801, "13901", 0.0));
		city.addMesh(gZero);

		GMesh gPos = new GMesh(meshPos);
		gPos.setEconomics(smallEcon);
		gPos.addFacility(new Facility(2, 139.7681, 35.6801, "13901", 250.0));
		city.addMesh(gPos);

		GLonLat origin = new GLonLat(139.755, 35.680, "13901");
		for (double u : new double[]{0.0, 0.01, 0.5, 0.99}) {
			AbstractActivityGenerator.ChosenDestination inter =
					AbstractActivityGenerator.chooseDestinationDetailed(
							city, ETransition.SHOPPING, EGender.MALE, () -> u);
			assertNotNull(inter);
			assertEquals("building", inter.placeKind());
			assertEquals(1, inter.placeFallback());
			assertEquals(139.7681, inter.point().getLon(), 1e-9);
			assertEquals(35.6801, inter.point().getLat(), 1e-9);

			AbstractActivityGenerator.ChosenDestination same =
					AbstractActivityGenerator.chooseDestination2Detailed(
							origin, city, ETransition.SHOPPING, EGender.MALE, 250.0, () -> u);
			assertNotNull(same);
			assertEquals("building", same.placeKind());
			assertEquals(1, same.placeFallback());
			assertEquals(139.7681, same.point().getLon(), 1e-9);
			assertEquals(35.6801, same.point().getLat(), 1e-9);
		}

		// Also verify full V3.3 activity generation records place_fallback=1 and never zero_weights.
		Path mkFile = writeDeterministicMarkov(tmp.resolve("mk_zero_cap_fb.csv"), Map.of(36, 100, 68, 1));
		Map<EMarkov, Map<EGender, MkChainAccessor>> mrkMap = Map.of(
				EMarkov.NOLABOR_JUNIOR, Map.of(EGender.MALE, new MkChainAccessor(mkFile.toString())));
		Properties prop = new Properties();
		prop.setProperty("run.number", "1");
		prop.setProperty("numThreads", "1");
		NonCommuterActivityGenerator gen = new NonCommuterActivityGenerator(
				country, mrkMap, loadFixtureMnl(), prop);

		long pid = PersonId.of("13901", 1, 1);
		HouseholdRow hh = new HouseholdRow("13901_1", "13901", 139.755, 35.680, 16, 1, 0);
		PersonRow person = new PersonRow(
				pid, "13901_1", "13901", 35, 1, 35, "head", 23, 0, 0, null, null, null, null, 1.0);

		FailureCounts counts = new FailureCounts();
		PersonDayPlan plan = gen.assignV33(
				List.of(new AbstractActivityGenerator.V33PersonInput(person, hh, 23)), counts).get(0);
		assertEquals(0, plan.droppedActivities(), "activity must fall back to mesh with positive building capacity");
		assertEquals(0L, counts.failureCount("13901", "zero_weights"));
		assertEquals(1L, counts.noteCount("13901", "place_fallback"));
		assertEquals(3, plan.activities().size());
		GeneratedActivity shop = plan.activities().get(1);
		assertEquals(100, shop.purpose());
		assertEquals("building", shop.placeKind());
		assertEquals(1, shop.placeFallback());
		assertEquals(139.7681, shop.lon(), 1e-9);
		assertEquals(35.6801, shop.lat(), 1e-9);

		// When the only positive-capacity building mesh has primary weight 0, building totals decide.
		Country c2 = new Country();
		City cityZeroPrimary = new City(c2, "13902", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.755, 35.680));
		GMesh gZero2 = new GMesh(meshZero);
		gZero2.setEconomics(bigEcon);
		gZero2.addFacility(new Facility(3, 139.7552, 35.6802, "13902", 0.0));
		cityZeroPrimary.addMesh(gZero2);

		GMesh gPos2 = new GMesh(meshPos);
		gPos2.setEconomics(zeroEcon);
		gPos2.addFacility(new Facility(4, 139.7682, 35.6802, "13902", 250.0));
		cityZeroPrimary.addMesh(gPos2);

		AbstractActivityGenerator.ChosenDestination fallbackZeroPrimary =
				AbstractActivityGenerator.chooseDestinationDetailed(
						cityZeroPrimary, ETransition.SHOPPING, EGender.MALE, () -> 0.0);
		assertNotNull(fallbackZeroPrimary);
		assertEquals("building", fallbackZeroPrimary.placeKind());
		assertEquals(1, fallbackZeroPrimary.placeFallback());
		assertEquals(139.7682, fallbackZeroPrimary.point().getLon(), 1e-9);
		assertEquals(35.6802, fallbackZeroPrimary.point().getLat(), 1e-9);
	}
}
