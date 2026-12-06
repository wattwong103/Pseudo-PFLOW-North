package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Random;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.routing4.res.Network;
import network.DrmLoader;
import pseudo.acs.PersonAccessor;
import pseudo.res.Activity;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EPurpose;
import pseudo.res.ETransport;
import pseudo.res.GLonLat;
import pseudo.res.Person;
import pseudo.res.Trip;

/**
 * Mode-choice upgrade (PPFLOW-1206, plan v2): tour mode choice with vehicle tracking (C1) and
 * value-of-time scaling (C2). Every switch is off by default; the all-off output is pinned in
 * WebApiTrajectoryFixesTest (validCoordinates..., carAvailabilityIsDrawnPerLeg...).
 *
 * The tour solver and the cost formulas are tested as pure functions. The offline generator has
 * no WebAPI session, so MIX (transit) is reached only by seeding the route cache. The rest runs
 * offline through TripTask.process on a three-node road line.
 */
public class ModeChoiceTest {

	private static final ETransport CAR = ETransport.CAR, WALK = ETransport.WALK,
			BIKE = ETransport.BICYCLE, MIX = ETransport.MIX;

	// Road line A - M - B along lat 35.680; each link's length (the routing cost) is set per test.
	private static final double LAT = 35.680;
	private static final double LON_A = 139.700, LON_M = 139.703, LON_B = 139.706;

	@TempDir
	Path tmp;

	private Properties savedProp;

	@BeforeEach
	void setProperties() {
		savedProp = TripGenerator_WebAPI_refactor.prop;
		TripGenerator_WebAPI_refactor.prop = new Properties();
	}

	@AfterEach
	void restoreProperties() {
		TripGenerator_WebAPI_refactor.prop = savedProp;
	}

	private static void set(String... kv) {
		for (int i = 0; i < kv.length; i += 2) {
			TripGenerator_WebAPI_refactor.prop.setProperty(kv[i], kv[i + 1]);
		}
	}

	// ---------------------------------------------------------------- fixtures

	/** Links of the given length: 600 m links give 1.2 km of road between A and B (540 m apart,
	 *  below min.transit.distance), where a granted car (about 242 yen) beats walking (about 362). */
	private Network roadLine(int linkLength) throws IOException {
		String rows = drmRow("L1", "A", "M", LON_A, LON_M, linkLength) + drmRow("L2", "M", "B", LON_M, LON_B, linkLength);
		Path f = tmp.resolve("drm_" + linkLength + ".tsv");
		Files.write(f, rows.getBytes(StandardCharsets.UTF_8));
		return DrmLoader.load(f.toString());
	}

	private static String drmRow(String gid, String src, String tgt, double lon0, double lon1, int length) {
		return String.format("%s\t%s\t%s\t%d\t3\t1\t1\t5\t%s\t%s\t%s\t%s\tLINESTRING(%s %s,%s %s)%n",
				gid, src, tgt, length, lon0, LAT, lon1, LAT, lon0, LAT, lon1, LAT);
	}

	/** Offline generator whose random draws come from a script; draws past its end are 1.0 (no car). */
	private static TripGenerator_WebAPI_refactor generator(Network drm, List<Double> draws, int[] calls) throws Exception {
		return new TripGenerator_WebAPI_refactor(null, drm, new Network(), null, false) {
			@Override
			protected double getRandom() {
				int i = calls[0]++;
				return i < draws.size() ? draws.get(i) : 1.0;
			}
		};
	}

	private static GLonLat at(double lon, String gcode) {
		return new GLonLat(lon, LAT, gcode);
	}

	/** home(A) -> office(B) -> home(A), no car owned, no bike. */
	private static Person commuter(long id, String gcode) {
		Person p = new Person(null, id, 40, EGender.MALE, ELabor.WORKER);
		p.getActivities().add(new Activity(at(LON_A, gcode), 0L, 8L * 3600L, EPurpose.HOME));
		p.getActivities().add(new Activity(at(LON_B, gcode), 8L * 3600L, 10L * 3600L, EPurpose.OFFICE));
		p.getActivities().add(new Activity(at(LON_A, gcode), 18L * 3600L, 6L * 3600L, EPurpose.HOME));
		return p;
	}

	private static List<ETransport> modes(Person p) {
		List<ETransport> m = new ArrayList<>();
		for (Trip t : p.listTrips()) {
			m.add(t.getTransport());
		}
		return m;
	}

	private static void process(TripGenerator_WebAPI_refactor gen, Person p) {
		gen.new TripTask(0, Collections.singletonList(p)).process(p);
	}

	@SafeVarargs
	private static List<Map<ETransport, Double>> legs(Map<ETransport, Double>... m) {
		return Arrays.asList(m);
	}

	private static Map<ETransport, Double> c(Object... kv) {
		Map<ETransport, Double> m = new LinkedHashMap<>();
		for (int i = 0; i < kv.length; i += 2) {
			m.put((ETransport) kv[i], ((Number) kv[i + 1]).doubleValue());
		}
		return m;
	}

	// ---------------------------------------------------------------- C1: tour solver (pure)

	@Test
	public void walkOutAndTransitBackWhenThatIsCheapest() {
		// Leg by leg, the cheapest choice is walk out (5) and car back (1), but the car is at
		// home: it can never be used from the office. Car both ways costs 61; walk + transit 55.
		ETransport[] m = TripGenerator_WebAPI_refactor.solveTour(
				legs(c(CAR, 60, WALK, 5), c(CAR, 1, WALK, 100, MIX, 50)), new int[] {0, 1}, new int[] {1, 0}, true);
		assertArrayEquals(new ETransport[] {WALK, MIX}, m);
	}

	@Test
	public void carOutForcesCarBackOnATourThatReturnsHome() {
		// Car out (1) then walk back (5) is the cheapest per leg but strands the car at the office.
		ETransport[] m = TripGenerator_WebAPI_refactor.solveTour(
				legs(c(CAR, 1, WALK, 30), c(CAR, 20, WALK, 5)), new int[] {0, 1}, new int[] {1, 0}, true);
		assertArrayEquals(new ETransport[] {CAR, CAR}, m);
	}

	@Test
	public void theCarStaysParkedDuringTheLunchLoop() {
		// home(0) -> work(1) -> lunch(2) -> work(1) -> home(0). Driving to lunch is dearer than
		// walking, so the car waits at work: car, walk, walk, car.
		ETransport[] m = TripGenerator_WebAPI_refactor.solveTour(
				legs(c(CAR, 10, WALK, 50), c(CAR, 8, WALK, 3), c(CAR, 8, WALK, 3), c(CAR, 10, WALK, 50)),
				new int[] {0, 1, 2, 1}, new int[] {1, 2, 1, 0}, true);
		assertArrayEquals(new ETransport[] {CAR, WALK, WALK, CAR}, m);
	}

	@Test
	public void theCarIsNeverUsedFromAPlaceItIsNot() {
		// Walked to work, so the car is still at home: the lunch loop cannot use it even though it
		// is the cheapest there.
		ETransport[] m = TripGenerator_WebAPI_refactor.solveTour(
				legs(c(CAR, 100, WALK, 1), c(CAR, 1, WALK, 50), c(CAR, 1, WALK, 50), c(CAR, 100, WALK, 1)),
				new int[] {0, 1, 2, 1}, new int[] {1, 2, 1, 0}, true);
		assertArrayEquals(new ETransport[] {WALK, WALK, WALK, WALK}, m);
	}

	@Test
	public void theBikeFollowsTheSameRules() {
		assertArrayEquals(new ETransport[] {BIKE, BIKE}, TripGenerator_WebAPI_refactor.solveTour(
				legs(c(WALK, 30, BIKE, 1), c(WALK, 5, BIKE, 20)), new int[] {0, 1}, new int[] {1, 0}, true));
		assertArrayEquals(new ETransport[] {WALK, MIX}, TripGenerator_WebAPI_refactor.solveTour(
				legs(c(WALK, 5, BIKE, 60), c(WALK, 100, BIKE, 1, MIX, 50)), new int[] {0, 1}, new int[] {1, 0}, true));
		// Car out and bike back is impossible: the bike is at home.
		assertArrayEquals(new ETransport[] {CAR, CAR}, TripGenerator_WebAPI_refactor.solveTour(
				legs(c(CAR, 1, WALK, 30, BIKE, 30), c(CAR, 20, WALK, 30, BIKE, 1)), new int[] {0, 1}, new int[] {1, 0}, true));
	}

	@Test
	public void anOpenLastTourHasNoReturnConstraint() {
		assertArrayEquals(new ETransport[] {CAR, WALK}, TripGenerator_WebAPI_refactor.solveTour(
				legs(c(CAR, 1, WALK, 30), c(CAR, 20, WALK, 5)), new int[] {0, 1}, new int[] {1, 2}, false));
	}

	@Test
	public void noFeasibleSequenceReturnsNull() {
		// The only way back is the car, which is at home.
		assertNull(TripGenerator_WebAPI_refactor.solveTour(
				legs(c(WALK, 1), c(CAR, 1)), new int[] {0, 1}, new int[] {1, 0}, true));
		// A moving leg with no mode at all (no road route, no transit).
		assertNull(TripGenerator_WebAPI_refactor.solveTour(
				legs(c(WALK, 1), c()), new int[] {0, 1}, new int[] {1, 0}, true));
	}

	@Test
	public void aNonFiniteCostIsAnUnavailableMode() {
		// A NaN car cost (e.g. a NaN route time) must not reach the solver's min: the car cannot
		// go out, so it cannot come back either.
		assertArrayEquals(new ETransport[] {WALK, WALK}, TripGenerator_WebAPI_refactor.solveTour(
				legs(c(CAR, Double.NaN, WALK, 5), c(CAR, 1, WALK, 5)), new int[] {0, 1}, new int[] {1, 0}, true));
		assertNull(TripGenerator_WebAPI_refactor.solveTour(
				legs(c(CAR, Double.POSITIVE_INFINITY)), new int[] {0}, new int[] {1}, false));
		// Only a NaN-cost mode: infeasible (null), never an array holding a null mode.
		assertNull(TripGenerator_WebAPI_refactor.solveTour(
				legs(c(WALK, Double.NaN)), new int[] {0}, new int[] {1}, false));
	}

	@Test
	public void tiesGoToTheEarlierModeInCarWalkBikeMixOrder() {
		assertArrayEquals(new ETransport[] {CAR, CAR}, TripGenerator_WebAPI_refactor.solveTour(
				legs(c(CAR, 5, WALK, 5), c(CAR, 5, WALK, 5)), new int[] {0, 1}, new int[] {1, 0}, true));
		assertArrayEquals(new ETransport[] {WALK}, TripGenerator_WebAPI_refactor.solveTour(
				legs(c(MIX, 5, BIKE, 5, WALK, 5)), new int[] {0}, new int[] {1}, false));
	}

	@Test
	public void theSolverMatchesBruteForceOnRandomSmallTours() {
		Random rnd = new Random(20261206L);
		ETransport[] all = TripGenerator_WebAPI_refactor.TOUR_MODES;
		for (int trial = 0; trial < 3000; trial++) {
			int n = 1 + rnd.nextInt(5);
			boolean closed = rnd.nextBoolean();
			int[] from = new int[n], to = new int[n];
			for (int k = 0; k < n; k++) {
				from[k] = k == 0 ? 0 : to[k - 1];
				int dest;
				do {
					dest = rnd.nextInt(4);
				} while (dest == from[k]);
				to[k] = dest;
			}
			if (closed && to[n - 1] != 0) {
				if (from[n - 1] == 0) {
					closed = false;
				} else {
					to[n - 1] = 0;
				}
			}
			List<Map<ETransport, Double>> costs = new ArrayList<>();
			for (int k = 0; k < n; k++) {
				Map<ETransport, Double> m = new LinkedHashMap<>();
				for (ETransport mode : all) {
					if (rnd.nextInt(4) > 0) {
						m.put(mode, (double) rnd.nextInt(20));
					}
				}
				costs.add(m);
			}
			ETransport[] got = TripGenerator_WebAPI_refactor.solveTour(costs, from, to, closed);
			double best = bruteForce(costs, from, to, closed, all);
			String what = "trial " + trial + " " + costs + " " + Arrays.toString(from) + Arrays.toString(to) + " closed=" + closed;
			if (best == Double.POSITIVE_INFINITY) {
				assertNull(got, what);
			} else {
				assertTrue(got != null, what);
				assertTrue(feasible(got, from, to, closed, costs), what + " -> " + Arrays.toString(got));
				assertEquals(best, total(got, costs), 1e-9, what);
			}
		}
	}

	private static double bruteForce(List<Map<ETransport, Double>> costs, int[] from, int[] to, boolean closed, ETransport[] all) {
		int n = costs.size();
		double best = Double.POSITIVE_INFINITY;
		int[] idx = new int[n];
		while (true) {
			ETransport[] seq = new ETransport[n];
			for (int k = 0; k < n; k++) {
				seq[k] = all[idx[k]];
			}
			if (feasible(seq, from, to, closed, costs)) {
				best = Math.min(best, total(seq, costs));
			}
			int k = 0;
			while (k < n && ++idx[k] == all.length) {
				idx[k++] = 0;
			}
			if (k == n) {
				return best;
			}
		}
	}

	private static boolean feasible(ETransport[] seq, int[] from, int[] to, boolean closed, List<Map<ETransport, Double>> costs) {
		int car = from[0], bike = from[0];
		for (int k = 0; k < seq.length; k++) {
			if (!costs.get(k).containsKey(seq[k])) return false;
			if (seq[k] == CAR) {
				if (car != from[k]) return false;
				car = to[k];
			}
			if (seq[k] == BIKE) {
				if (bike != from[k]) return false;
				bike = to[k];
			}
		}
		return !closed || (car == from[0] && bike == from[0]);
	}

	private static double total(ETransport[] seq, List<Map<ETransport, Double>> costs) {
		double t = 0;
		for (int k = 0; k < seq.length; k++) {
			t += costs.get(k).get(seq[k]);
		}
		return t;
	}

	// ---------------------------------------------------------------- C1: tour mode through process()

	@Test
	public void tourModeDrivesHomeWhenItDroveOut() throws Exception {
		// Same day as the pinned trip-mode golden, where the car went out and the person walked
		// home. In tour mode availability is drawn once for the day, and the car comes back.
		set("tour.enabled", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0, 1.0), calls);
		Person p = commuter(20L, "13101");

		process(gen, p);

		assertEquals(Arrays.asList(CAR, CAR), modes(p));
		assertEquals(1, calls[0], "car availability is drawn once per person-day");
		assertEquals(0, gen.tourFallbacks());
	}

	@Test
	public void aTourThatReturnsHomeClosesAtTheTourOriginEvenIfHomeCoordinatesDifferInTheLastBit() throws Exception {
		set("tour.enabled", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0), calls);
		Person p = new Person(null, 25L, 40, EGender.MALE, ELabor.WORKER);
		p.getActivities().add(new Activity(at(LON_A, "13101"), 0L, 8L * 3600L, EPurpose.HOME));
		p.getActivities().add(new Activity(at(LON_B, "13101"), 8L * 3600L, 10L * 3600L, EPurpose.OFFICE));
		p.getActivities().add(new Activity(at(Math.nextUp(LON_A), "13101"), 18L * 3600L, 6L * 3600L, EPurpose.HOME));

		process(gen, p);

		assertEquals(Arrays.asList(CAR, CAR), modes(p));
		assertEquals(0, gen.tourFallbacks(), "decided by the solver, not by the leg-by-leg fallback");
	}

	@Test
	public void aDayThatStartsAwayFromHomeHasNoReturnConstraintOnItsFirstTour() throws Exception {
		// The activity generators always start at HOME; if a day did not, the vehicles are taken
		// to be where the person is, and the first tour is open (its origin is not home).
		// office(B) -> shop(M) over a 2 km link: car 269 beats walk 604; shop(M) -> home(A) over
		// 300 m: walk 91 beats car 210. Open: car then walk, leaving the car at the shop. Were the
		// tour closed at the office, car-then-walk would strand the car: car both ways instead.
		set("tour.enabled", "true");
		String rows = drmRow("L1", "A", "M", LON_A, LON_M, 300) + drmRow("L2", "M", "B", LON_M, LON_B, 2000);
		Path f = tmp.resolve("drm_300_2000.tsv");
		Files.write(f, rows.getBytes(StandardCharsets.UTF_8));
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(DrmLoader.load(f.toString()), Arrays.asList(0.0), calls);
		Person p = new Person(null, 26L, 40, EGender.MALE, ELabor.WORKER);
		p.getActivities().add(new Activity(at(LON_B, "13101"), 0L, 17L * 3600L, EPurpose.OFFICE));
		p.getActivities().add(new Activity(at(LON_M, "13101"), 17L * 3600L, 1L * 3600L, EPurpose.SHOPPING));
		p.getActivities().add(new Activity(at(LON_A, "13101"), 18L * 3600L, 6L * 3600L, EPurpose.HOME));

		process(gen, p);

		assertEquals(Arrays.asList(CAR, WALK), modes(p));
		assertEquals(0, gen.tourFallbacks(), "decided by the solver, not by the leg-by-leg fallback");
	}

	@Test
	public void aNonNumericTargetPrefectureNamesTheKey() {
		set("car.extraCost.targetPrefs", "13,tokyo");
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> generator(new Network(), Collections.emptyList(), new int[1]));
		assertTrue(e.getMessage().contains("car.extraCost.targetPrefs"), e.getMessage());
	}

	@Test
	public void aTargetPrefectureOutsideOneToFortySevenFailsNamingTheKeyAndTheEntry() throws Exception {
		// A municipality code (13101) would be stored as "13101" and never match the two-digit
		// prefix check: the surcharge would silently do nothing.
		for (String bad : Arrays.asList("13101", "0", "-1", "48")) {
			TripGenerator_WebAPI_refactor.prop = new Properties();
			set("car.extraCost.targetPrefs", "13," + bad);
			IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
					() -> generator(new Network(), Collections.emptyList(), new int[1]), bad);
			assertTrue(e.getMessage().contains("car.extraCost.targetPrefs") && e.getMessage().contains(bad),
					bad + ": " + e.getMessage());
		}
		for (String good : Arrays.asList("1", "13", "47", "1,13,47", "", " ")) {
			TripGenerator_WebAPI_refactor.prop = new Properties();
			set("car.extraCost.targetPrefs", good);
			generator(new Network(), Collections.emptyList(), new int[1]);
		}
	}

	@Test
	public void aZeroPaddedAndABareTargetPrefectureMeanTheSamePrefecture() throws Exception {
		for (String pref : Arrays.asList("07", "7")) {
			TripGenerator_WebAPI_refactor.prop = new Properties();
			set("car.extraCost.targetPrefs", pref, "car.extraCost.parking", "1000");
			TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0, 0.0), new int[1]);
			Person p = commuter(34L, "07201");

			process(gen, p);

			assertEquals(Arrays.asList(WALK, CAR), modes(p), "targetPrefs=" + pref);
		}
	}

	@Test
	public void carAvailabilityPerPersonAppliesInTripMode() throws Exception {
		set("car.availability.perPerson", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0, 1.0), calls);
		Person p = commuter(21L, "13101");

		process(gen, p);

		assertEquals(Arrays.asList(CAR, CAR), modes(p));
		assertEquals(1, calls[0]);
	}

	@Test
	public void anOwnedCarDrawsNothingInTourMode() throws Exception {
		set("tour.enabled", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Collections.emptyList(), calls);
		Person p = commuter(22L, "13101");
		p.setCarOwner(true);

		process(gen, p);

		assertEquals(Arrays.asList(CAR, CAR), modes(p));
		assertEquals(0, calls[0], "hasCar() short-circuits the draw, as in trip mode");
	}

	@Test
	public void aTourWithAnUnroutableLegFallsBackLegByLegAndIsCounted() throws Exception {
		set("tour.enabled", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0), calls);
		Person p = new Person(null, 23L, 40, EGender.MALE, ELabor.WORKER);
		p.getActivities().add(new Activity(at(LON_A, "13101"), 0L, 8L * 3600L, EPurpose.HOME));
		p.getActivities().add(new Activity(at(LON_B, "13101"), 8L * 3600L, 2L * 3600L, EPurpose.OFFICE));
		p.getActivities().add(new Activity(new GLonLat(Double.NaN, LAT, "13101"), 12L * 3600L, 1L * 3600L, EPurpose.EATING));
		p.getActivities().add(new Activity(at(LON_A, "13101"), 18L * 3600L, 6L * 3600L, EPurpose.HOME));

		process(gen, p);

		assertEquals(1, gen.tourFallbacks());
		assertEquals(2, gen.nonFiniteCoordinateSkips(), "the C3 guard still applies to both legs");
		assertEquals(Arrays.asList(CAR, ETransport.NOT_DEFINED, ETransport.NOT_DEFINED), modes(p));
	}

	@Test
	public void tourModeWithoutACarOrBikeIsTripModeOnThisDay() throws Exception {
		set("tour.enabled", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(270), Collections.emptyList(), calls);
		Person p = commuter(24L, "13101");

		process(gen, p);

		assertEquals(Arrays.asList(WALK, WALK), modes(p));
	}

	@Test
	public void vehicleUseIsCheckedAgainstWhereTheVehicleIs() {
		int[] from = {0, 1}, to = {1, 0};
		assertTrue(TripGenerator_WebAPI_refactor.vehiclesConsistent(new ETransport[] {CAR, CAR}, from, to, true));
		assertTrue(TripGenerator_WebAPI_refactor.vehiclesConsistent(new ETransport[] {WALK, MIX}, from, to, true));
		assertTrue(!TripGenerator_WebAPI_refactor.vehiclesConsistent(new ETransport[] {CAR, WALK}, from, to, true),
				"car left at the office");
		assertTrue(TripGenerator_WebAPI_refactor.vehiclesConsistent(new ETransport[] {CAR, WALK}, from, new int[] {1, 2}, false),
				"an open tour may end anywhere");
		assertTrue(!TripGenerator_WebAPI_refactor.vehiclesConsistent(new ETransport[] {WALK, BIKE}, from, to, true),
				"the bike used from a place it is not");
		assertTrue(TripGenerator_WebAPI_refactor.vehiclesConsistent(
				new ETransport[] {ETransport.NOT_DEFINED, WALK}, from, to, true), "a leg with no mode moves no vehicle");
	}

	@Test
	public void strandedVehicleToursAreCountedInTripAndTourMode() throws Exception {
		// The pinned trip-mode day: car out, walk home, so the car is left at the office.
		int[] calls = {0};
		TripGenerator_WebAPI_refactor trip = generator(roadLine(600), Arrays.asList(0.0, 1.0), calls);
		process(trip, commuter(27L, "13101"));
		assertEquals(1, trip.toursCheckedForVehicles());
		assertEquals(1, trip.toursWithStrandedVehicle());

		set("tour.enabled", "true");
		calls[0] = 0;
		TripGenerator_WebAPI_refactor tour = generator(roadLine(600), Arrays.asList(0.0, 1.0), calls);
		process(tour, commuter(28L, "13101"));
		assertEquals(1, tour.toursCheckedForVehicles());
		assertEquals(0, tour.toursWithStrandedVehicle());
	}

	// ---------------------------------------------------------------- C1: car extra cost

	@Test
	public void targetPrefectureMatchesTheFirstTwoDigitsOfTheCode() {
		java.util.Set<String> tokyo = new HashSet<>(Collections.singletonList("13"));
		assertTrue(TripGenerator_WebAPI_refactor.inTargetPref("13101", tokyo));
		assertTrue(!TripGenerator_WebAPI_refactor.inTargetPref("14101", tokyo));
		assertTrue(TripGenerator_WebAPI_refactor.inTargetPref("1101", new HashSet<>(Collections.singletonList("01"))),
				"a four-digit code is a prefecture below 10");
		assertTrue(!TripGenerator_WebAPI_refactor.inTargetPref(null, tokyo));
		assertTrue(!TripGenerator_WebAPI_refactor.inTargetPref("13101", Collections.emptySet()));
	}

	@Test
	public void parkingIsChargedPerNonHomeArrivalAndDelayPerTargetLeg() {
		// carExtraCost(origTarget, destTarget, destIsHome, parking, delay)
		assertEquals(500 + 30, TripGenerator_WebAPI_refactor.carExtraCost(false, true, false, 500, 30), 0);
		assertEquals(30, TripGenerator_WebAPI_refactor.carExtraCost(true, true, true, 500, 30), 0, "no parking at home");
		assertEquals(30, TripGenerator_WebAPI_refactor.carExtraCost(true, false, false, 500, 30), 0, "leaving the target");
		assertEquals(0, TripGenerator_WebAPI_refactor.carExtraCost(false, false, false, 500, 30), 0);
	}

	@Test
	public void parkingInATargetPrefectureTurnsTheCarDownAtWorkButNotAtHome() throws Exception {
		set("car.extraCost.targetPrefs", "13", "car.extraCost.parking", "1000");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0, 0.0), calls);
		Person p = commuter(30L, "13101");

		process(gen, p);

		assertEquals(Arrays.asList(WALK, CAR), modes(p));
	}

	@Test
	public void delayIsChargedOnEveryCarLegTouchingATargetPrefecture() throws Exception {
		set("car.extraCost.targetPrefs", "13", "car.extraCost.delayPerTrip", "200");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0, 0.0), calls);
		Person p = commuter(31L, "13101");

		process(gen, p);

		assertEquals(Arrays.asList(WALK, WALK), modes(p));
	}

	@Test
	public void anEmptyTargetListLeavesCarCostsUnchanged() throws Exception {
		set("car.extraCost.parking", "1000", "car.extraCost.delayPerTrip", "1000");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0, 0.0), calls);
		Person p = commuter(32L, "13101");

		process(gen, p);

		assertEquals(Arrays.asList(CAR, CAR), modes(p));
	}

	@Test
	public void theCostLogHasEveryModesCostAndTheChosenMode() throws Exception {
		set("debug.costLog", "true", "tour.enabled", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0), calls);
		Person p = commuter(33L, "13101");
		process(gen, p);
		Path log = tmp.resolve("costlog/13/costlog_13101.csv");

		gen.flushCostLog(log.toString(), false);

		List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
		assertEquals(3, lines.size(), String.join("\n", lines));
		assertTrue(lines.get(0).startsWith("person_id,trip_id,"), lines.get(0));
		assertTrue(lines.get(0).endsWith(",mode_baseline,mode_final,decision"), lines.get(0));
		assertTrue(lines.get(1).startsWith("33,33001,13101,13101,2,"), lines.get(1));
		assertTrue(lines.get(1).endsWith(",CAR,CAR,tour"), lines.get(1));
		assertTrue(lines.get(2).endsWith(",CAR,CAR,tour"), lines.get(2));
	}

	// ---------------------------------------------------------------- C2: VOT

	@Test
	public void votIsFarePerHourTimesLaborTimesPurpose() throws Exception {
		set("vot.scaling", "true", "fare.per.hour", "1000",
				"vot.labor.WORKER", "1.2", "vot.labor.JOBLESS", "0.8",
				"vot.purpose.OFFICE", "1.5", "vot.purpose.SHOPPING", "0.75");
		TripGenerator_WebAPI_refactor gen = generator(new Network(), Collections.emptyList(), new int[1]);

		assertEquals(1800.0, gen.vot(ELabor.WORKER, EPurpose.OFFICE), 1e-9);
		assertEquals(600.0, gen.vot(ELabor.JOBLESS, EPurpose.SHOPPING), 1e-9);
		assertEquals(1200.0, gen.vot(ELabor.WORKER, EPurpose.EATING), 1e-9, "an unset factor is 1.0");
		assertEquals(1500.0, gen.vot(null, EPurpose.OFFICE), 1e-9, "a person without a labor class");
	}

	@Test
	public void votIsFarePerHourWhenScalingIsOff() throws Exception {
		set("fare.per.hour", "1000", "vot.labor.WORKER", "1.2", "vot.purpose.OFFICE", "1.5");
		TripGenerator_WebAPI_refactor gen = generator(new Network(), Collections.emptyList(), new int[1]);

		assertEquals(1000.0, gen.vot(ELabor.WORKER, EPurpose.OFFICE), 0);
	}

	@Test
	public void scalingWithEveryFactorAtOneGivesTodaysTrips() throws Exception {
		// The pinned trip-mode golden's day, with vot.scaling on and no factor set.
		set("vot.scaling", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0, 1.0), calls);
		Person p = commuter(40L, "13101");

		process(gen, p);

		assertEquals(Arrays.asList(CAR, WALK), modes(p));
		assertEquals(28692L, p.listTrips().get(0).getDepTime());
	}

	@Test
	public void theTourMainPurposeIsTheHighestFactorNonHomeActivityTiesToTheFirst() throws Exception {
		set("vot.scaling", "true", "vot.purpose.OFFICE", "1.5", "vot.purpose.SHOPPING", "0.75",
				"vot.purpose.FREE", "0.75", "vot.purpose.HOME", "5");
		TripGenerator_WebAPI_refactor gen = generator(new Network(), Collections.emptyList(), new int[1]);

		assertEquals(EPurpose.OFFICE, gen.tourMainPurpose(Arrays.asList(EPurpose.SHOPPING, EPurpose.OFFICE, EPurpose.HOME)));
		assertEquals(EPurpose.SHOPPING, gen.tourMainPurpose(Arrays.asList(EPurpose.SHOPPING, EPurpose.FREE, EPurpose.HOME)));
		assertEquals(EPurpose.EATING, gen.tourMainPurpose(Arrays.asList(EPurpose.EATING, EPurpose.BUSINESS)),
				"EATING and BUSINESS are both 1.0: the first wins");
		assertEquals(EPurpose.HOME, gen.tourMainPurpose(Arrays.asList(EPurpose.HOME)),
				"a tour with no non-HOME activity keeps HOME");
	}

	@Test
	public void theTripHomeIsCostedAtTheToursMainPurpose() throws Exception {
		// A low OFFICE VOT makes walking (362 x 0.2 = 72) beat the car (212 + 30 x 0.2 = 218).
		// HOME alone (1.0) would take the car home; at the tour's OFFICE VOT the person walks.
		// The trips keep their own purposes.
		set("vot.scaling", "true", "vot.purpose.OFFICE", "0.2");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0, 0.0), calls);
		Person p = commuter(41L, "13101");

		process(gen, p);

		assertEquals(Arrays.asList(WALK, WALK), modes(p));
		assertEquals(EPurpose.OFFICE, p.listTrips().get(0).getPurpose());
		assertEquals(EPurpose.HOME, p.listTrips().get(1).getPurpose());
	}

	@Test
	public void theElderlyWalkFactorAppliesOnlyAboveTheAge() throws Exception {
		set("walk.elderlyFactor", "1.3", "walk.elderlyAge", "65", "fatigue.walk", "1.5");
		TripGenerator_WebAPI_refactor gen = generator(new Network(), Collections.emptyList(), new int[1]);
		double base = 1380.0 / 1.38 / 3600.0 * 1000.0 * 1.5;

		assertEquals(base, gen.walkCost(1380.0, 65, 1000.0), 1e-9);
		assertEquals(base * 1.3, gen.walkCost(1380.0, 66, 1000.0), 1e-9);
	}

	@Test
	public void aMistypedFactorKeyFailsFast() {
		set("vot.purpose.OFICE", "1.5");
		assertThrows(IllegalArgumentException.class, () -> generator(new Network(), Collections.emptyList(), new int[1]));
		TripGenerator_WebAPI_refactor.prop = new Properties();
		set("vot.labor.WORKER", "-1");
		assertThrows(IllegalArgumentException.class, () -> generator(new Network(), Collections.emptyList(), new int[1]));
	}

	// ---------------------------------------------------------------- presets

	private static Properties preset(String name) throws IOException {
		Properties p = new Properties();
		try (InputStream in = Files.newInputStream(Paths.get("config", name))) {
			p.load(in);
		}
		return p;
	}

	@Test
	public void pangsKobePresetHasPangsFactors() throws Exception {
		Properties p = preset("vot_preset_pang_kobe.properties");
		Map<String, String> want = new LinkedHashMap<>();
		want.put("vot.scaling", "true");
		want.put("vot.labor.WORKER", "1.2");
		want.put("vot.labor.JOBLESS", "0.8");
		want.put("vot.labor.NO_LABOR", "0.8");
		want.put("vot.purpose.OFFICE", "1.5");
		want.put("vot.purpose.SCHOOL", "1.5");
		want.put("vot.purpose.BUSINESS", "2.0");
		want.put("vot.purpose.HOSPITAL", "1.1");
		want.put("vot.purpose.HOME", "0.75");
		want.put("vot.purpose.SHOPPING", "0.75");
		want.put("vot.purpose.FREE", "0.75");
		want.put("vot.purpose.EATING", "0.85");
		want.put("walk.elderlyFactor", "1.3");
		want.put("walk.elderlyAge", "65");
		for (Map.Entry<String, String> e : want.entrySet()) {
			assertEquals(e.getValue(), p.getProperty(e.getKey()), e.getKey());
		}
		TripGenerator_WebAPI_refactor.prop = p;
		generator(new Network(), Collections.emptyList(), new int[1]); // every key is valid
	}

	@Test
	public void theSourcedPresetHasTheCheckedFactors() throws Exception {
		// Kato, Tanishita & Matsuzaki (2010) purpose values over private (17.6 yen/min); labor 1.0;
		// NILIM 2016 elderly walking-time ratio midpoint 1.14.
		Properties p = preset("vot_preset_sourced.properties");
		Map<String, String> want = new LinkedHashMap<>();
		want.put("vot.scaling", "true");
		want.put("vot.purpose.BUSINESS", "1.94");
		want.put("vot.purpose.OFFICE", "1.81");
		want.put("vot.purpose.RETURN_OFFICE", "1.81");
		want.put("vot.purpose.SCHOOL", "0.59");
		want.put("vot.purpose.FREE", "0.97");
		want.put("vot.purpose.SHOPPING", "1.0");
		want.put("vot.purpose.HOME", "1.0");
		want.put("vot.purpose.EATING", "1.0");
		want.put("vot.purpose.HOSPITAL", "1.0");
		want.put("walk.elderlyFactor", "1.14");
		want.put("walk.elderlyAge", "65");
		for (Map.Entry<String, String> e : want.entrySet()) {
			assertEquals(e.getValue(), p.getProperty(e.getKey()), e.getKey());
		}
		for (EPurpose pu : EPurpose.values()) {
			assertTrue(p.getProperty("vot.purpose." + pu.name()) != null, "every purpose is set: " + pu);
		}
		for (ELabor l : ELabor.values()) {
			assertEquals("1.0", p.getProperty("vot.labor." + l.name()), "vot.labor." + l.name());
		}
		TripGenerator_WebAPI_refactor.prop = p;
		generator(new Network(), Collections.emptyList(), new int[1]); // every key is valid
	}

	// ---------------------------------------------------------------- agy review of PR #31

	private static JsonNode transitCandidate(int fare, double minutes) throws IOException {
		return new ObjectMapper().readTree(String.format(Locale.ROOT,
				"{\"num_station\":2,\"fare\":%d,\"total_time\":%s,\"features\":[]}", fare, minutes));
	}

	@Test
	public void theTransitCandidateIsPickedAtTheLegsValueOfTime() throws Exception {
		// Fast and dear (500 yen, 20 min) against slow and cheap (200 yen, 50 min): the fast one
		// wins above 600 yen/h. BUSINESS (2000 yen/h) must pick it, SCHOOL (500 yen/h) the slow one,
		// and the MIX cost must be the picked candidate's at the leg's own VOT.
		set("vot.scaling", "true", "fare.per.hour", "1000",
				"vot.purpose.BUSINESS", "2.0", "vot.purpose.SCHOOL", "0.5", "min.transit.distance", "1000");
		TripGenerator_WebAPI_refactor gen = generator(new Network(), Collections.emptyList(), new int[1]);
		Person p = commuter(50L, "13101");
		TripGenerator_WebAPI_refactor.TripTask task = gen.new TripTask(0, Collections.singletonList(p));
		Map<String, String> params = new LinkedHashMap<>();
		params.put("StartLongitude", "139.700");
		params.put("StartLatitude", "35.680");
		params.put("GoalLongitude", "139.760");
		params.put("GoalLatitude", "35.680");
		params.put("AppTime", "0800");
		params.put("TransportCode", "3");
		gen.routeCache.put(task.buildCacheKey(params),
				Arrays.asList(transitCandidate(500, 20), transitCandidate(200, 50)));

		double high = gen.vot(ELabor.WORKER, EPurpose.BUSINESS);
		double low = gen.vot(ELabor.WORKER, EPurpose.SCHOOL);
		assertEquals(2000.0, high, 1e-9);
		assertEquals(500.0, low, 1e-9);

		JsonNode[] picked = new JsonNode[1];
		Map<ETransport, Double> c = task.evaluateOptions(p, Boolean.FALSE, high, 5000, null, params, picked);
		assertEquals(500, picked[0].get("fare").asInt(), "high VOT takes the fast candidate");
		assertEquals(500 + 20 / 60.0 * 2000, c.get(MIX), 1e-6);

		picked[0] = null;
		c = task.evaluateOptions(p, Boolean.FALSE, low, 5000, null, params, picked);
		assertEquals(200, picked[0].get("fare").asInt(), "low VOT takes the slow, cheap candidate");
		assertEquals(200 + 50 / 60.0 * 500, c.get(MIX), 1e-6);
	}

	@Test
	public void aBadParkingOrDelayChargeFailsFastNamingTheKey() throws Exception {
		for (String key : Arrays.asList("car.extraCost.parking", "car.extraCost.delayPerTrip")) {
			for (String bad : Arrays.asList("-1", "NaN", "Infinity", "-Infinity", "abc")) {
				TripGenerator_WebAPI_refactor.prop = new Properties();
				set(key, bad);
				IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
						() -> generator(new Network(), Collections.emptyList(), new int[1]), key + "=" + bad);
				assertTrue(e.getMessage() != null && e.getMessage().contains(key), key + "=" + bad + ": " + e.getMessage());
			}
			TripGenerator_WebAPI_refactor.prop = new Properties();
			set(key, "0");
			generator(new Network(), Collections.emptyList(), new int[1]);
		}
	}

	/** home(A) -> office(B) -> home(A) -> shopping(B) -> home(A): two tours, no car owned. */
	private static Person twoTourDay(long id, String gcode) {
		Person p = new Person(null, id, 40, EGender.MALE, ELabor.WORKER);
		p.getActivities().add(new Activity(at(LON_A, gcode), 0L, 8L * 3600L, EPurpose.HOME));
		p.getActivities().add(new Activity(at(LON_B, gcode), 8L * 3600L, 4L * 3600L, EPurpose.OFFICE));
		p.getActivities().add(new Activity(at(LON_A, gcode), 12L * 3600L, 2L * 3600L, EPurpose.HOME));
		p.getActivities().add(new Activity(at(LON_B, gcode), 14L * 3600L, 2L * 3600L, EPurpose.SHOPPING));
		p.getActivities().add(new Activity(at(LON_A, gcode), 16L * 3600L, 8L * 3600L, EPurpose.HOME));
		return p;
	}

	@Test
	public void aTwoTourDayIsCostedPerTourWithParkingDelayAndItsOwnVot() throws Exception {
		// 1.2 km of road: car fare 212 yen + about 107 s; walking 870 s x fatigue 1.5.
		// Office tour at 1500 yen/h: car 2 x 257 + parking 300 + delay 2 x 10 = 834, walk 2 x 543.
		// Shopping tour at 500 yen/h: car 2 x 227 + 320 = 774, walk 2 x 181. One car draw a day.
		set("tour.enabled", "true", "debug.costLog", "true", "vot.scaling", "true", "fare.per.hour", "1000",
				"vot.purpose.OFFICE", "1.5", "vot.purpose.SHOPPING", "0.5",
				"car.extraCost.targetPrefs", "13", "car.extraCost.parking", "300", "car.extraCost.delayPerTrip", "10");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0), calls);
		Person p = twoTourDay(51L, "13101");

		process(gen, p);

		assertEquals(Arrays.asList(CAR, CAR, WALK, WALK), modes(p));
		assertEquals(1, calls[0], "car availability is drawn once for the day");
		assertEquals(0, gen.tourFallbacks());
		Path log = tmp.resolve("costlog_two_tours.csv");
		gen.flushCostLog(log.toString(), false);
		List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
		assertEquals(5, lines.size(), String.join("\n", lines));
		List<String> header = Arrays.asList(lines.get(0).split(","));
		int purpose = header.indexOf("cost_purpose"), vot = header.indexOf("vot"),
				extra = header.indexOf("car_extra"), fin = header.indexOf("mode_final");
		String[][] expected = {
				{String.valueOf(EPurpose.OFFICE.getId()), "1500.0", "310.0", "CAR"},
				{String.valueOf(EPurpose.OFFICE.getId()), "1500.0", "10.0", "CAR"},
				{String.valueOf(EPurpose.SHOPPING.getId()), "500.0", "310.0", "WALK"},
				{String.valueOf(EPurpose.SHOPPING.getId()), "500.0", "10.0", "WALK"}};
		for (int i = 0; i < expected.length; i++) {
			String[] row = lines.get(i + 1).split(",", -1);
			assertArrayEquals(expected[i], new String[] {row[purpose], row[vot], row[extra], row[fin]}, lines.get(i + 1));
		}
	}

	@Test
	public void theCostLogAppendedAcrossBatchesHasOneHeader() throws Exception {
		set("debug.costLog", "true", "vot.scaling", "true", "vot.purpose.OFFICE", "1.5",
				"car.extraCost.targetPrefs", "13", "car.extraCost.parking", "300");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0, 0.0, 0.0, 0.0), calls);
		Path log = tmp.resolve("costlog/0/costlog_13101.csv");

		process(gen, commuter(60L, "13101"));
		gen.flushCostLog(log.toString(), false);
		process(gen, commuter(61L, "13101"));
		gen.flushCostLog(log.toString(), true);

		List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
		assertEquals(5, lines.size(), String.join("\n", lines));
		assertEquals("person_id,trip_id,orig_gcode,dest_gcode,purpose,cost_purpose,distance_m,car_avail,vot,"
				+ "cost_car,car_extra,cost_walk,cost_bicycle,cost_mix,mode_baseline,mode_final,decision", lines.get(0));
		for (int i = 1; i < lines.size(); i++) {
			assertTrue(!lines.get(i).startsWith("person_id"), "header repeated at line " + i);
		}
		assertTrue(lines.get(1).startsWith("60,") && lines.get(2).startsWith("60,"), lines.get(1));
		assertTrue(lines.get(3).startsWith("61,") && lines.get(4).startsWith("61,"), lines.get(3));
		List<String> header = Arrays.asList(lines.get(0).split(","));
		String[] out = lines.get(3).split(",", -1), back = lines.get(4).split(",", -1);
		assertEquals(String.valueOf(EPurpose.OFFICE.getId()), out[header.indexOf("cost_purpose")]);
		assertEquals("1500.0", out[header.indexOf("vot")]);
		assertEquals("300.0", out[header.indexOf("car_extra")], "parking on the office arrival");
		assertEquals("0.0", back[header.indexOf("car_extra")], "no parking at home");
		assertEquals(String.valueOf(EPurpose.OFFICE.getId()), back[header.indexOf("cost_purpose")],
				"the way home is costed at the tour's main purpose");
		assertEquals("1500.0", back[header.indexOf("vot")]);
	}

	@Test
	public void aTargetPrefectureOutside1To47FailsFastNamingTheKey() throws Exception {
		for (String bad : Arrays.asList("0", "48", "13101", "-1", "abc")) {
			TripGenerator_WebAPI_refactor.prop = new Properties();
			set("car.extraCost.targetPrefs", bad);
			IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
					() -> generator(new Network(), Collections.emptyList(), new int[1]), bad);
			assertTrue(e.getMessage() != null && e.getMessage().contains("car.extraCost.targetPrefs"), e.getMessage());
			assertTrue(e.getMessage().contains(bad), e.getMessage());
		}
		TripGenerator_WebAPI_refactor.prop = new Properties();
		set("car.extraCost.targetPrefs", "01,47");
		generator(new Network(), Collections.emptyList(), new int[1]);
	}

	@Test
	public void aClosedTourEndingOnAZeroDistanceHomeStillReturnsTheCarHome() throws Exception {
		// home(A) -> office(B) -> shop(A+1ulp) -> home(A+1ulp). The last leg does not move, so the
		// return home is the previous leg. The car must still come back; a walk/walk day means the
		// shop was treated as a new place and the closed tour could not end at home.
		set("tour.enabled", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0), calls);
		double home = Math.nextUp(LON_A);
		Person p = new Person(null, 80L, 40, EGender.MALE, ELabor.WORKER);
		p.getActivities().add(new Activity(at(LON_A, "13101"), 0L, 8L * 3600L, EPurpose.HOME));
		p.getActivities().add(new Activity(at(LON_B, "13101"), 8L * 3600L, 4L * 3600L, EPurpose.OFFICE));
		p.getActivities().add(new Activity(at(home, "13101"), 14L * 3600L, 2L * 3600L, EPurpose.SHOPPING));
		p.getActivities().add(new Activity(at(home, "13101"), 18L * 3600L, 6L * 3600L, EPurpose.HOME));

		process(gen, p);

		assertEquals(Arrays.asList(CAR, CAR, ETransport.NOT_DEFINED), modes(p));
		assertEquals(0, gen.tourFallbacks(), "decided by the solver, not by the leg-by-leg fallback");
	}

	@Test
	public void theCostLogTripIdIsTheTripFileId() throws Exception {
		// Two people in one task, each with a zero-distance stay between the two moving legs.
		// The file id is person_id * 1000 + seq over every leg, including the stay the log skips.
		set("debug.costLog", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = generator(roadLine(600), Arrays.asList(0.0, 1.0, 0.0, 1.0), calls);
		Person a = stayBetween(70L);
		Person b = stayBetween(71L);
		TripGenerator_WebAPI_refactor.TripTask task = gen.new TripTask(0, Arrays.asList(a, b));
		task.process(a);
		task.process(b);

		Path trips = tmp.resolve("trip.csv");
		Path log = tmp.resolve("costlog.csv");
		PersonAccessor.writeTrips(trips.toString(), Arrays.asList(a, b));
		gen.flushCostLog(log.toString(), false);

		Map<String, Set<String>> fileIds = new HashMap<>();
		for (String line : Files.readAllLines(trips, StandardCharsets.UTF_8)) {
			String[] c = line.split(",", -1);
			fileIds.computeIfAbsent(c[0], k -> new HashSet<>()).add(c[9]);
		}
		List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
		assertEquals(5, lines.size(), String.join("\n", lines));
		int tripCol = Arrays.asList(lines.get(0).split(",")).indexOf("trip_id");
		Map<String, List<String>> logged = new HashMap<>();
		for (int i = 1; i < lines.size(); i++) {
			String[] c = lines.get(i).split(",", -1);
			assertTrue(fileIds.get(c[0]).contains(c[tripCol]), lines.get(i));
			logged.computeIfAbsent(c[0], k -> new ArrayList<>()).add(c[tripCol]);
		}
		assertEquals(Arrays.asList("70001", "70003"), logged.get("70"));
		assertEquals(Arrays.asList("71001", "71003"), logged.get("71"));
	}

	/** home -> office -> stay at the office -> home. The stay is a trip the cost log does not row. */
	private static Person stayBetween(long id) {
		Person p = new Person(null, id, 40, EGender.MALE, ELabor.WORKER);
		p.getActivities().add(new Activity(at(LON_A, "13101"), 0L, 8L * 3600L, EPurpose.HOME));
		p.getActivities().add(new Activity(at(LON_B, "13101"), 8L * 3600L, 4L * 3600L, EPurpose.OFFICE));
		p.getActivities().add(new Activity(at(LON_B, "13101"), 12L * 3600L, 1L * 3600L, EPurpose.EATING));
		p.getActivities().add(new Activity(at(LON_A, "13101"), 18L * 3600L, 6L * 3600L, EPurpose.HOME));
		return p;
	}

	@Test
	public void aNonNumericElderlyFactorOrAgeNamesTheKey() throws Exception {
		for (String key : Arrays.asList("walk.elderlyFactor", "walk.elderlyAge")) {
			TripGenerator_WebAPI_refactor.prop = new Properties();
			set(key, "abc");
			IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
					() -> generator(new Network(), Collections.emptyList(), new int[1]), key);
			assertTrue(e.getMessage() != null && e.getMessage().contains(key), key + ": " + e.getMessage());
		}
	}
}
