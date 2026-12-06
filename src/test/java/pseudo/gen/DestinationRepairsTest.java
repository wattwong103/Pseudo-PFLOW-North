package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import jp.ac.ut.csis.pflow.geom.DistanceUtils;
import jp.ac.ut.csis.pflow.geom2.ILonLat;
import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.geom2.Mesh;
import jp.ac.ut.csis.pflow.geom2.MeshUtils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import pseudo.acs.DataAccessor;
import pseudo.acs.HolydayAccessor;
import pseudo.acs.MNLParamAccessor;
import pseudo.acs.MkChainAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.core.Draw;
import pseudo.core.FailureCounts;
import pseudo.core.PersonId;
import pseudo.core.PointFormat;
import pseudo.core.RunFolder;
import pseudo.core.Stream;
import pseudo.core.Streams;
import pseudo.gen.AbstractActivityGenerator.ChosenDestination;
import pseudo.gen.ActivityGenerator.GeneratedActivity;
import pseudo.gen.ActivityGenerator.PersonDayPlan;
import pseudo.pre.PersonFactsGenerator;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EMarkov;
import pseudo.res.EPTCity;
import pseudo.res.ETransition;
import pseudo.res.Facility;
import pseudo.res.GLonLat;
import pseudo.res.GMesh;

public class DestinationRepairsTest {

	private static final Path FIXTURE_ROOT = Paths.get("src", "test", "resources", "fixture_v33");
	private static final Path FIXTURE_CENSUS = FIXTURE_ROOT.resolve("census");
	private static final Path FIXTURE_PROC = FIXTURE_ROOT.resolve("processing");

	@Test
	public void fallback_takes_different_meshes_for_different_persons() throws FactoryException {
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		City city13102 = ref.country().getCity("13102");
		assertNotNull(city13102);

		// 13102 has meshes 53393586 and 53394632 with positive EATING econ weights [180.0, 320.0] and 0 restaurants.
		Set<String> chosenFallbackMeshes = new HashSet<>();
		Set<String> chosenSameCityFallbackMeshes = new HashSet<>();
		GLonLat origin = new GLonLat(139.7450000, 35.6760000, "13102");

		for (int i = 1; i <= 40; i++) {
			long pid = PersonId.of("13102", i, 1);
			Stream s1 = Streams.of(1L, Draw.ACTIVITY, pid);
			ChosenDestination d1 = AbstractActivityGenerator.chooseDestinationDetailed(
					city13102, ETransition.EATING, EGender.MALE, s1::nextDouble);
			assertNotNull(d1);
			assertEquals("building", d1.placeKind());
			assertEquals(1, d1.placeFallback());
			chosenFallbackMeshes.add(MeshUtils.createMesh(3, d1.point().getLon(), d1.point().getLat()).getCode());

			Stream s2 = Streams.of(2L, Draw.ACTIVITY, pid);
			ChosenDestination d2 = AbstractActivityGenerator.chooseDestination2Detailed(
					origin, city13102, ETransition.EATING, EGender.FEMALE, 250.0, s2::nextDouble);
			assertNotNull(d2);
			assertEquals("building", d2.placeKind());
			assertEquals(1, d2.placeFallback());
			chosenSameCityFallbackMeshes.add(MeshUtils.createMesh(3, d2.point().getLon(), d2.point().getLat()).getCode());
		}

		assertEquals(Set.of("53393586", "53394632"), chosenFallbackMeshes,
				"inter-city weighted building fallback must draw across both 13102 meshes");
		assertEquals(Set.of("53393586", "53394632"), chosenSameCityFallbackMeshes,
				"same-city weighted building fallback must draw across both 13102 meshes");
	}

	@Test
	public void fallback_is_flagged_and_counted(@TempDir Path tmp) throws IOException, FactoryException {
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		MNLParamAccessor mnl = new MNLParamAccessor();
		mnl.add(FIXTURE_PROC.resolve("mnl/nolabor_params.csv").toString(), ELabor.NO_LABOR);

		// Force EATING (200) at slot 48 and SHOPPING (100) at slot 60 in a single-city Country (13102 only)
		// so all free destinations stay in 13102: EATING falls back to building (fallback=1), SHOPPING finds shop (fallback=0).
		Country only13102 = new Country();
		DataAccessor.loadLocationData(FIXTURE_PROC.resolve("base_station.csv").toString());
		new City(only13102, "13102", EPTCity.NO_BIG3, ECity.UNDER10,
				10.2, 8333.3, 15000.0, new LonLat(139.7450000, 35.6760000));
		DataAccessor.loadRetailData(FIXTURE_PROC.resolve("city_retail.csv").toString(), only13102);
		DataAccessor.loadEconomicCensus(FIXTURE_PROC.resolve("mesh_ecensus.csv").toString(), only13102);
		DataAccessor.loadZenrinTatemono(FIXTURE_PROC.resolve("city_tatemono.csv").toString(), only13102, 1);

		StringBuilder sb = new StringBuilder();
		int[] purposes = {1, 2, 3, 4, 100, 200, 300, 400, 500};
		int[] transitions = {0, 1, 2, 3, 100, 200, 300, 400, 500};
		for (int slot = 0; slot < 96; slot++) {
			sb.append(String.format(java.util.Locale.ROOT, "%02d:%02d", (slot * 15) / 60, (slot * 15) % 60));
			int forced = (slot == 48) ? 200 : (slot == 60 ? 100 : (slot == 72 ? 1 : 0));
			for (int p : purposes) {
				sb.append(',').append(p);
				for (int t : transitions) {
					sb.append(' ').append(t).append(' ').append(t == forced ? "1.0000" : "0.0000");
				}
			}
			sb.append('\n');
		}
		Path mkFile = tmp.resolve("mk_eat_shop.csv");
		Files.writeString(mkFile, sb.toString(), StandardCharsets.UTF_8);

		NonCommuterActivityGenerator gen = new NonCommuterActivityGenerator(
				only13102,
				Map.of(EMarkov.NOLABOR_JUNIOR, Map.of(EGender.FEMALE, new MkChainAccessor(mkFile.toString()))),
				mnl);

		HouseholdRow hh = new HouseholdRow("13102_1", "13102", 139.7040000, 35.6530000, 3, 2, 0);
		List<AbstractActivityGenerator.V33PersonInput> inputs = new ArrayList<>();
		for (int i = 1; i <= 10; i++) {
			PersonRow pr = new PersonRow(
					PersonId.of("13102", i, 1), "13102_1", "13102", 35, 2, 35, "head", 23, 0, 0,
					null, null, null, 1.0);
			inputs.add(new AbstractActivityGenerator.V33PersonInput(pr, hh, 23));
		}

		FailureCounts counts = new FailureCounts();
		List<PersonDayPlan> plans = gen.assignV33(inputs, counts);
		assertEquals(10, plans.size());
		for (PersonDayPlan p : plans) {
			assertEquals(4, p.activities().size());
			GeneratedActivity eatAct = p.activities().get(1);
			assertEquals(200, eatAct.purpose());
			assertEquals("building", eatAct.placeKind());
			assertEquals(1, eatAct.placeFallback());

			GeneratedActivity shopAct = p.activities().get(2);
			assertEquals(100, shopAct.purpose());
			assertEquals("shop", shopAct.placeKind());
			assertEquals(0, shopAct.placeFallback());
		}
		assertEquals(10L, counts.noteCount("13102", "place_fallback"));

		// Also check direct non-fallback place kinds in 13101 (hospital, restaurant, shop, building).
		City city13101 = ref.country().getCity("13101");
		Stream s = Streams.of(1L, Draw.ACTIVITY, PersonId.of("13101", 1, 1));
		ChosenDestination hosp = AbstractActivityGenerator.chooseDestinationDetailed(
				city13101, ETransition.HOSPITAL, EGender.MALE, s::nextDouble);
		assertEquals("hospital", hosp.placeKind());
		assertEquals(0, hosp.placeFallback());

		ChosenDestination rest = AbstractActivityGenerator.chooseDestinationDetailed(
				city13101, ETransition.EATING, EGender.MALE, s::nextDouble);
		assertEquals("restaurant", rest.placeKind());
		assertEquals(0, rest.placeFallback());

		ChosenDestination free = AbstractActivityGenerator.chooseDestinationDetailed(
				city13101, ETransition.FREE, EGender.MALE, s::nextDouble);
		assertEquals("building", free.placeKind());
		assertEquals(0, free.placeFallback());
	}

	@Test
	public void a_shared_mesh_gives_each_city_its_own_shops(@TempDir Path tmp)
			throws IOException, FactoryException {
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		City city13101 = ref.country().getCity("13101");
		City city13102 = ref.country().getCity("13102");

		GMesh shared13101 = city13101.getMeshes().stream()
				.filter(m -> "53394632".equals(m.getId())).findFirst().orElseThrow();
		GMesh shared13102 = city13102.getMeshes().stream()
				.filter(m -> "53394632".equals(m.getId())).findFirst().orElseThrow();

		// The two cities hold distinct GMesh instances for shared mesh 53394632!
		assertTrue(shared13101 != shared13102, "shared mesh must not be the same GMesh object across cities");
		assertEquals(1, shared13101.getRetails().size());
		assertEquals("13101", shared13101.getRetails().get(0).getGcode());
		assertEquals(1, shared13102.getRetails().size());
		assertEquals("13102", shared13102.getRetails().get(0).getGcode());

		assertEquals(1, shared13101.getFacilities().size());
		assertEquals("13101", shared13101.getFacilities().get(0).getGcode());
		assertEquals(1, shared13102.getFacilities().size());
		assertEquals("13102", shared13102.getFacilities().get(0).getGcode());

		String shop13102Lon = PointFormat.lonLat(shared13102.getRetails().get(0).getLon());
		String shop13102Lat = PointFormat.lonLat(shared13102.getRetails().get(0).getLat());
		String shop13101Lon = PointFormat.lonLat(shared13101.getRetails().get(0).getLon());
		String shop13101Lat = PointFormat.lonLat(shared13101.getRetails().get(0).getLat());
		assertNotEquals(shop13101Lon + "," + shop13101Lat, shop13102Lon + "," + shop13102Lat);

		// Draw 100 shopping destinations in 13101 and 100 in 13102: neither ever draws the other's shop!
		for (int i = 1; i <= 100; i++) {
			ChosenDestination d1 = AbstractActivityGenerator.chooseDestinationDetailed(
					city13101, ETransition.SHOPPING, EGender.FEMALE,
					Streams.of(i, Draw.ACTIVITY, PersonId.of("13101", i, 1))::nextDouble);
			String c1 = PointFormat.lonLat(d1.point().getLon()) + "," + PointFormat.lonLat(d1.point().getLat());
			assertNotEquals(shop13102Lon + "," + shop13102Lat, c1,
					"13101 must never draw 13102's shop in shared mesh 53394632");

			ChosenDestination d2 = AbstractActivityGenerator.chooseDestinationDetailed(
					city13102, ETransition.SHOPPING, EGender.FEMALE,
					Streams.of(i, Draw.ACTIVITY, PersonId.of("13102", i, 1))::nextDouble);
			String c2 = PointFormat.lonLat(d2.point().getLon()) + "," + PointFormat.lonLat(d2.point().getLat());
			assertNotEquals(shop13101Lon + "," + shop13101Lat, c2,
					"13102 must never draw 13101's shop in shared mesh 53394632");
		}

		// Also verify per-city economic census isolation on a shared mesh with distinct values!
		Country econCountry = new Country();
		City ecA = new City(econCountry, "13101", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.78, 35.69));
		City ecB = new City(econCountry, "13102", EPTCity.NO_BIG3, ECity.UNDER10,
				10.0, 1000.0, 1000.0, new LonLat(139.78, 35.69));
		Path customEc = tmp.resolve("shared_ecensus.csv");
		Files.writeString(customEc,
				"mcode,gcode,e0,e1,e2,e3,e4\n"
						+ "53394632,13101,10,10,10,10,100\n"
						+ "53394632,13102,90,90,90,90,900\n",
				StandardCharsets.UTF_8);
		DataAccessor.loadEconomicCensus(customEc.toString(), econCountry);
		assertEquals(100.0, ecA.getMeshes().get(0).getEconomics(4), 1e-9);
		assertEquals(900.0, ecB.getMeshes().get(0).getEconomics(4), 1e-9,
				"second city's economic census row on shared mesh must not be dropped");
	}

	@Test
	public void weight_at_zero_distance_is_finite_and_flat_inside_the_floor() {
		// Verify DistanceUtils.distance returns metres (~85-111 m per 0.001 degree near Tokyo).
		double dMetres = DistanceUtils.distance(139.7500000, 35.6800000, 139.7500000, 35.6810000);
		assertTrue(dMetres > 100.0 && dMetres < 120.0,
				"expected DistanceUtils.distance in metres (~111 m), got " + dMetres);

		double w0 = AbstractActivityGenerator.sameCityMeshWeight(500.0, 0.0, 250.0);
		double w5 = AbstractActivityGenerator.sameCityMeshWeight(500.0, 5.0, 250.0);
		double w200 = AbstractActivityGenerator.sameCityMeshWeight(500.0, 200.0, 250.0);
		double w250 = AbstractActivityGenerator.sameCityMeshWeight(500.0, 250.0, 250.0);
		double w500 = AbstractActivityGenerator.sameCityMeshWeight(500.0, 500.0, 250.0);

		assertTrue(Double.isFinite(w0) && w0 > 0.0);
		assertEquals(500.0 / (250.0 * 250.0), w0, 1e-12);
		assertEquals(w0, w5, 0.0);
		assertEquals(w0, w200, 0.0);
		assertEquals(w0, w250, 0.0);
		assertEquals(w0 / 4.0, w500, 1e-12);

		assertThrows(IllegalArgumentException.class,
				() -> AbstractActivityGenerator.sameCityMeshWeight(100.0, 10.0, 0.0));
		assertThrows(IllegalArgumentException.class,
				() -> AbstractActivityGenerator.sameCityMeshWeight(100.0, 10.0, -50.0));

		// End-to-end check at exact zero distance (origin == mesh1.getCenter()):
		// Without the floor, 1 / 0^2 = Infinity -> Roulette.choice throws NoWeight!
		// With the 250 m floor, both meshes have finite positive weights and both can be drawn.
		Country country = new Country();
		City city = new City(country, "13101", EPTCity.BIG3, ECity.UPPER10,
				10.0, 1000.0, 1000.0, new LonLat(139.75, 35.68));
		Mesh m1 = MeshUtils.createMesh("53394528");
		Mesh m2 = MeshUtils.createMesh("53394610");
		GMesh gm1 = new GMesh(m1);
		GMesh gm2 = new GMesh(m2);
		List<Double> econ = new ArrayList<>();
		for (int i = 0; i < 16; i++) {
			econ.add(200.0);
		}
		gm1.setEconomics(econ);
		gm2.setEconomics(econ);
		ILonLat c1 = gm1.getCenter();
		ILonLat c2 = gm2.getCenter();
		gm1.addRetail(new Facility(1, c1.getLon(), c1.getLat(), "13101", 100.0));
		gm2.addRetail(new Facility(2, c2.getLon(), c2.getLat(), "13101", 100.0));
		city.addMesh(gm1);
		city.addMesh(gm2);

		GLonLat exactCenterOrigin = new GLonLat(c1.getLon(), c1.getLat(), "13101");
		ChosenDestination nearPick = AbstractActivityGenerator.chooseDestination2Detailed(
				exactCenterOrigin, city, ETransition.SHOPPING, EGender.MALE, 250.0, () -> 0.01);
		ChosenDestination farPick = AbstractActivityGenerator.chooseDestination2Detailed(
				exactCenterOrigin, city, ETransition.SHOPPING, EGender.MALE, 250.0, () -> 0.999);
		assertEquals(c1.getLon(), nearPick.point().getLon(), 1e-9);
		assertEquals(c2.getLon(), farPick.point().getLon(), 1e-9);
	}

	@Test
	public void time_step_other_than_900_is_refused(@TempDir Path tmp) throws IOException, FactoryException {
		String mkPath = FIXTURE_PROC.resolve("markov/fixture_trip_labor_male_prob.csv").toString();

		// 900 succeeds via all constructors.
		MkChainAccessor okDefault = new MkChainAccessor(mkPath);
		assertEquals(900, okDefault.getInterval());
		MkChainAccessor okExplicit = new MkChainAccessor(mkPath, 900);
		assertEquals(900, okExplicit.getInterval());

		Properties okProps = new Properties();
		okProps.setProperty("activity.time.interval", "900");
		assertEquals(900, new MkChainAccessor(mkPath, okProps).getInterval());

		// Non-900 intervals throw IllegalArgumentException naming activity.time.interval.
		IllegalArgumentException ex600 = assertThrows(
				IllegalArgumentException.class, () -> new MkChainAccessor(mkPath, 600));
		assertTrue(ex600.getMessage().contains("activity.time.interval"));

		IllegalArgumentException ex1800 = assertThrows(
				IllegalArgumentException.class, () -> new MkChainAccessor(mkPath, 1800));
		assertTrue(ex1800.getMessage().contains("activity.time.interval"));

		Properties badProps = new Properties();
		badProps.setProperty("activity.time.interval", "300");
		IllegalArgumentException exProp = assertThrows(
				IllegalArgumentException.class, () -> new MkChainAccessor(mkPath, badProps));
		assertTrue(exProp.getMessage().contains("activity.time.interval"));

		// ActivityGenerator also refuses non-900 activity.time.interval.
		RunFolder rf = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_bad_interval");
		Properties genBadProps = ActivityStreamsTest.fixtureProps(rf.dir(), 1L, 1);
		genBadProps.setProperty("activity.time.interval", "600");
		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		IllegalArgumentException exGen = assertThrows(IllegalArgumentException.class,
				() -> ActivityGenerator.generate(rf, genBadProps, 1L, holyday));
		assertTrue(exGen.getMessage().contains("activity.time.interval"));
	}
}
