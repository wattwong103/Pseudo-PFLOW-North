package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
import network.DrmLoader;
import network.RailLoader;
import pseudo.acs.DataAccessor;
import pseudo.acs.PersonAccessor;
import pseudo.res.Country;
import pseudo.res.Person;

/**
 * End-to-end offline test of the routed trip step, {@link TripGenerator_WebAPI_refactor#generate}:
 * a tiny hand-made city (fixture_webapi_generate, described in its README.md), a loopback stub of
 * the route service ({@link LoopbackRouteServiceStub}), and the written trip and trajectory files
 * compared with golden files.
 *
 * <p>The harness repeats {@code main()}'s steps for one prefecture, one city and one batch: the same
 * loaders and file names under one input folder, the stations as the precheck's stop network,
 * {@code car.13} and {@code bike.13} handed to {@code PersonAccessor.loadActivity}, then
 * {@code generate}, {@code writeTrips} and {@code writeTrajectory}. It does not run {@code main()}
 * itself, whose constructor call opens a session with the login read from the real environment.
 * Not covered: activity-file discovery and ordering, parameter groups, batching, resume markers,
 * bus-stop zips, the diagnostics print, more than one thread, and closing the generator (it has
 * no close method).
 *
 * <p>The session is opened the way the other WebAPI tests do it: the offline constructor (no
 * session), a fake login injected through {@code env}, then {@code createSession()}, which sets the
 * cookie every route request carries. The generator's own session-id field stays empty, which
 * changes only the fingerprint in its log lines. The first field of the CreateSession reply is 0 in
 * most runs and 1 in the tour run: the engine must not depend on it.
 *
 * <p>Determinism comes from settings, not from seeding: one thread; {@code car.13=1} (adults own a
 * car, under-20s do not) and {@code bike.13=0}, so the unseeded ownership draws in loadActivity
 * cannot vary; {@code car.availability=0}, so the per-leg or per-day draw never grants a car. The
 * default time zone and locale are pinned to Asia/Tokyo and Locale.ROOT for the run, because the
 * trajectory writer formats dates in the default zone and the trip writer formats numbers in the
 * default locale. The pin hides that dependence: under another zone or a locale with a decimal
 * comma the engine writes different files, which this test does not report.
 *
 * <p>The golden files pin today's behaviour, known flaws included (for example a cached answer
 * carries the first asker's end points into a later person's trip row, and a walk transfer after a
 * bus run is written as bus). A change that moves them is a behaviour change to review, not noise.
 * Next to the golden files, every completed run is checked against properties that should hold
 * whatever the engine decides ({@link #assertTrajectoryInvariants}). The comparison is byte for
 * byte, except that the golden files are kept with LF line ends (their folder is {@code -text} in
 * git) and the writers end lines with the platform separator.
 *
 * <p>To rewrite the golden files after an intended change, run
 * <pre>
 *   mvn -o -q test -Dtest=WebApiGenerateOfflineTest -Dwebapi.generate.updateGolden=true
 * </pre>
 * Each golden folder has one owner test, which writes it straight after its run (only the harness
 * checks and {@link #assertTrajectoryInvariants} come first), before its own checks, and then fails,
 * so that the run never passes while rewriting. Tests that compare with another test's golden
 * folder skip that comparison while rewriting. Review the diff, then run again without the property.
 */
class WebApiGenerateOfflineTest {

	static final String UPDATE_GOLDEN = "webapi.generate.updateGolden";

	private static final Path FIXTURE = Paths.get(System.getProperty("basedir", "."),
			"src", "test", "resources", "fixture_webapi_generate");
	private static final String CITY = "13101";
	private static final String FAKE_USER = "stub-user-not-a-real-login";
	private static final String FAKE_PASS = "stub-pass-not-a-real-login";
	/** 2020-10-01 00:00 in Asia/Tokyo, the day the writers stamp the seconds of the day onto. */
	private static final long DAY_START_MS = 1601478000000L;

	private static final String Q1 = "139.711,35.66->139.755,35.68@0900";    // person 1 to work: bus then rail wins
	private static final String Q2 = "139.755,35.68->139.711,35.66@1800";    // person 1 home: answer 11024, no route
	private static final String Q3 = "139.735,35.672->139.755,35.68@0800";   // person 6 to school: rail
	private static final String Q4 = "139.755,35.68->139.735,35.672@1600";   // person 6 home: rail
	/** The four queries every completed run with the route cache on sends, in order (one thread). */
	private static final List<String> EXPECTED_QUERIES = Arrays.asList(Q1, Q2, Q3, Q4);
	// Not asked: person 3's two legs share person 1's cache keys (cache hits, the second one an
	// empty answer); person 2's long legs and person 5's legs fail the stop precheck; person 2's
	// first leg is under 1 km; person 4 stays home; person 7's legs have a NaN end point.

	private Properties savedProp;
	private int savedMixedRouteCallCount;
	private TimeZone savedZone;
	private Locale savedLocale;
	private Locale savedFormatLocale;
	private Locale savedDisplayLocale;
	private final Map<String, String> savedSystemProps = new LinkedHashMap<>();
	private final List<Path> rewrittenGolden = new ArrayList<>();

	@TempDir
	Path out;

	@BeforeEach
	void pinGlobals() {
		savedProp = TripGenerator_WebAPI_refactor.prop;
		savedMixedRouteCallCount = TripGenerator_WebAPI_refactor.mixedRouteCallCount.getAndSet(0);
		savedZone = TimeZone.getDefault();
		savedLocale = Locale.getDefault();
		savedFormatLocale = Locale.getDefault(Locale.Category.FORMAT);
		savedDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY);
		TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"));
		Locale.setDefault(Locale.ROOT);
		// System properties win over the config in generate() and the constructor: clear them.
		for (String key : Arrays.asList("numThreads", "routeCache.maxEntries")) {
			savedSystemProps.put(key, System.getProperty(key));
			System.clearProperty(key);
		}
	}

	@AfterEach
	void restoreGlobals() {
		TripGenerator_WebAPI_refactor.prop = savedProp;
		TripGenerator_WebAPI_refactor.mixedRouteCallCount.set(savedMixedRouteCallCount);
		TimeZone.setDefault(savedZone);
		Locale.setDefault(savedLocale);
		Locale.setDefault(Locale.Category.FORMAT, savedFormatLocale);
		Locale.setDefault(Locale.Category.DISPLAY, savedDisplayLocale);
		for (Map.Entry<String, String> e : savedSystemProps.entrySet()) {
			if (e.getValue() == null) {
				System.clearProperty(e.getKey());
			} else {
				System.setProperty(e.getKey(), e.getValue());
			}
		}
		if (!rewrittenGolden.isEmpty()) {
			fail("rewrote the golden files " + rewrittenGolden + " (-D" + UPDATE_GOLDEN
					+ "=true); review the diff, then run again without the property");
		}
	}

	// ------------------------------------------------------------------ tests

	/** Every mode-choice switch at its default (off): the trip-by-trip choice. */
	@Test
	void switchesOffRunMatchesGoldenFiles() throws Exception {
		Run run = runTripStep(new Properties());
		run.assertCompleted();
		writeOrCompareGolden(run, "switches_off");

		assertQueries(run, EXPECTED_QUERIES);
		assertEquals(4, run.gen.routeCache.size(), "route cache: four keys, the empty 11024 answer among them");
		Map<Long, List<Integer>> modes = new TreeMap<>();
		modes.put(1L, Arrays.asList(4, 3));        // rail (bus then rail, written as rail), car home
		modes.put(2L, Arrays.asList(1, 0, 1, 1));  // walk; no move (same place); walk; walk
		modes.put(3L, Arrays.asList(4, 3));        // as person 1, from the cache
		modes.put(4L, Collections.singletonList(0)); // stays home
		modes.put(5L, Arrays.asList(0, 0));        // no road route, no stop near home: no mode
		modes.put(6L, Arrays.asList(4, 4));        // rail both ways
		modes.put(7L, Arrays.asList(0, 0));        // NaN work place: no query, no mode
		assertEquals(modes, tripModes(run.tripFile));

		// Persons 1 and 3 leave the car at home and need it at work: trip mode strands it.
		assertEquals(6, run.gen.toursCheckedForVehicles());
		assertEquals(2, run.gen.toursWithStrandedVehicle());
		assertEquals(0, run.gen.tourFallbacks());
		assertEquals(2, run.gen.nonFiniteCoordinateSkips(), "person 7's two legs");

		Map<Long, TreeSet<Integer>> pointModes = trajectoryModes(run.trajectoryFile);
		assertEquals(new TreeSet<>(Arrays.asList(1, 3, 4, 5)), pointModes.get(1L),
				"person 1's points: walk, bus and rail to work, car home");
		assertEquals(new TreeSet<>(Arrays.asList(1, 4)), pointModes.get(6L), "person 6's points: walk and rail");

		// Today's behaviour, pinned on purpose (route-service trace, register R7): person 3's
		// rail trip is written from the cached answer, so it starts at person 1's home.
		List<String[]> person3 = tripRows(run.tripFile, 3L);
		assertEquals("139.711000", person3.get(0)[2]);
		assertEquals("35.660000", person3.get(0)[3]);
	}

	/** tour.enabled=true (PR #31): the tour's modes are chosen together, keeping the car where it is. */
	@Test
	void tourRunMatchesGoldenFiles() throws Exception {
		Properties overrides = new Properties();
		overrides.setProperty("tour.enabled", "true");
		Run run = runTripStep(overrides, "1", 0);
		run.assertCompleted();
		writeOrCompareGolden(run, "tour");

		// Every leg is costed whatever the decision, so the service sees the same queries.
		assertQueries(run, EXPECTED_QUERIES);
		Map<Long, List<Integer>> modes = new TreeMap<>();
		modes.put(1L, Arrays.asList(3, 3));        // car both ways: 749.8 yen beats rail + walk, 1855.5
		modes.put(2L, Arrays.asList(1, 0, 1, 1));
		modes.put(3L, Arrays.asList(3, 3));
		modes.put(4L, Collections.singletonList(0));
		modes.put(5L, Arrays.asList(0, 0));
		modes.put(6L, Arrays.asList(4, 4));
		modes.put(7L, Arrays.asList(0, 0));
		assertEquals(modes, tripModes(run.tripFile));

		assertEquals(6, run.gen.toursCheckedForVehicles());
		assertEquals(0, run.gen.toursWithStrandedVehicle());
		// Persons 5 and 7 have no mode on any leg: no feasible sequence, decided leg by leg.
		assertEquals(2, run.gen.tourFallbacks());

		Map<Long, TreeSet<Integer>> pointModes = trajectoryModes(run.trajectoryFile);
		assertEquals(new TreeSet<>(Collections.singletonList(3)), pointModes.get(1L), "person 1 drives both ways");
	}

	/**
	 * vot.scaling=true with a worker factor of 2 and a school factor of 0.2: each tour is costed at
	 * the person's labour factor times its main purpose's factor, which flips persons 1 and 6.
	 */
	@Test
	void votScalingRunMatchesGoldenFiles() throws Exception {
		Properties overrides = new Properties();
		overrides.setProperty("vot.scaling", "true");
		overrides.setProperty("vot.labor.WORKER", "2.0");
		overrides.setProperty("vot.purpose.SCHOOL", "0.2");
		overrides.setProperty("debug.costLog", "true");
		Run run = runTripStep(overrides);
		run.assertCompleted();
		writeOrCompareGolden(run, "vot_scaling");

		assertQueries(run, EXPECTED_QUERIES);
		Map<Long, List<Integer>> modes = new TreeMap<>();
		modes.put(1L, Arrays.asList(3, 3));        // 2000 yen/h: car 499.8 beats bus then rail 513.3
		modes.put(2L, Arrays.asList(1, 0, 1, 1));
		modes.put(3L, Arrays.asList(4, 3));        // no factor for NO_LABOR or FREE: as switches off
		modes.put(4L, Collections.singletonList(0));
		modes.put(5L, Arrays.asList(0, 0));
		modes.put(6L, Arrays.asList(1, 1));        // 200 yen/h: walk 136.3 beats rail 180 and 183.3
		modes.put(7L, Arrays.asList(0, 0));
		assertEquals(modes, tripModes(run.tripFile));
		assertEquals(6, run.gen.toursCheckedForVehicles());
		assertEquals(1, run.gen.toursWithStrandedVehicle(), "only person 3 leaves the car at home");
		assertEquals(0, run.gen.tourFallbacks());
		Map<Long, TreeSet<Integer>> pointModes = trajectoryModes(run.trajectoryFile);
		assertEquals(new TreeSet<>(Collections.singletonList(3)), pointModes.get(1L), "person 1 drives");
		assertEquals(new TreeSet<>(Collections.singletonList(1)), pointModes.get(6L), "person 6 walks");

		// The cost log: value of time and the purpose each leg was costed at.
		Map<String, String[]> log = costLog(run, "vot_scaling");
		for (String trip : Arrays.asList("1001", "1002")) {
			assertEquals("2000.0", log.get(trip)[8], "vot of " + trip);
			assertEquals("2", log.get(trip)[5], "cost purpose of " + trip + ": OFFICE");
		}
		for (String trip : Arrays.asList("6001", "6002")) {
			assertEquals("200.0", log.get(trip)[8], "vot of " + trip);
			assertEquals("3", log.get(trip)[5], "cost purpose of " + trip + ": SCHOOL");
		}
		// Person 2's tour has SCHOOL (0.2), FREE and SHOPPING (1.0): the first highest factor wins,
		// so the pupil's walk to school is costed at FREE and 1000 yen/h.
		for (String trip : Arrays.asList("2001", "2003", "2004")) {
			assertEquals("1000.0", log.get(trip)[8], "vot of " + trip);
			assertEquals("400", log.get(trip)[5], "cost purpose of " + trip + ": FREE");
		}
		assertNull(log.get("2002"), "the non-moving leg has no cost-log row");
	}

	/**
	 * One HTTP 500 from GetMixedRoute: the engine asks for a session refresh, skips it because the
	 * session is younger than half of {@code api.sessionRefreshMinutes}, retries the same query once
	 * with the same cookie, and the run goes on. (A real refresh, with a second session, is not covered.)
	 */
	@Test
	void oneFailedQueryIsRetriedAndTheRunCompletes() throws Exception {
		Run run = runTripStep(new Properties(), "0", 1);
		run.assertCompleted();
		assertQueries(run, Arrays.asList(Q1, Q1, Q2, Q3, Q4));
		assertEquals(1, run.stub.createSessionCalls(), "no new session: the session is younger than half the interval");
		compareWithGolden(run, "switches_off");
	}

	/** Two HTTP 500s in a row on the same query: the retry fails too, and the run stops. */
	@Test
	void twoFailedQueriesStopTheRun() throws Exception {
		Run run = runTripStep(new Properties(), "0", 2);
		assertNotNull(run.failure, "generate() should have thrown");
		assertTrue(causeChain(run.failure).contains(
				"[API FAILURE] GetMixedRoute returned non-200 even after session refresh"), causeChain(run.failure));
		assertQueries(run, Arrays.asList(Q1, Q1));
		assertEquals(1, run.stub.createSessionCalls());
	}

	/** api.transit.selection and api.transit.transferPenalty pick among person 1's two transit candidates. */
	@Test
	void transitSelectionRulesPickTheExpectedCandidate() throws Exception {
		// rule, transfer penalty, person 1's transit cost to work in the cost log, mode of trip 1001.
		// Bus then rail: fare 180, 10 min, 4 stations. Rail only: fare 160, 15 min, 3 stations.
		// The logged cost is fare plus time at 1000 yen/h (the penalty only ranks), against car 374.9.
		String[][] cases = {
			{"generalized_cost", "0", "346.7", "4"},    // bus then rail; beats the car
			{"min_time", "0", "346.7", "4"},            // bus then rail is quicker
			{"min_fare", "0", "410.0", "3"},            // rail only is cheaper; the car wins
			{"min_transfers", "0", "410.0", "3"},       // rail only has fewer stations; the car wins
			{"generalized_cost", "100", "410.0", "3"},  // 546.7 against 510: rail only; the car wins
		};
		for (String[] c : cases) {
			String label = c[0] + ", transferPenalty=" + c[1];
			Properties overrides = new Properties();
			overrides.setProperty("api.transit.selection", c[0]);
			overrides.setProperty("api.transit.transferPenalty", c[1]);
			overrides.setProperty("debug.costLog", "true");
			Run run = runTripStep(overrides);
			run.assertCompleted();
			assertQueries(run, EXPECTED_QUERIES);
			Map<String, String[]> log = costLog(run, c[0] + "_" + c[1]);
			assertEquals(c[2], log.get("1001")[13], "cost_mix of trip 1001, " + label);
			assertEquals("374.9", log.get("1001")[9], "cost_car of trip 1001, " + label);
			assertEquals(Integer.valueOf(c[3]), tripModes(run.tripFile).get(1L).get(0), "mode of trip 1001, " + label);
		}
	}

	/** routeCache.maxEntries=0: every leg is asked, and the canned answers give the same files. */
	@Test
	void routeCacheOffAsksEveryLeg() throws Exception {
		Properties overrides = new Properties();
		overrides.setProperty("routeCache.maxEntries", "0");
		Run run = runTripStep(overrides);
		run.assertCompleted();
		assertQueries(run, Arrays.asList(Q1, Q2,
				"139.712,35.6605->139.755,35.68@0930",   // person 3 to work: the H_A answer, by index row
				"139.755,35.68->139.712,35.6605@1900",   // person 3 home: 11024
				Q3, Q4));
		assertEquals(0, run.gen.routeCache.size(), "route cache entries");
		// The stub answers person 3's queries with person 1's files, whose geometry starts at person 1's
		// home, so the files match the cached run. Against the real service person 3 would get an
		// answer of its own; this run checks the queries and cannot show R7.
		compareWithGolden(run, "switches_off");
	}

	// ------------------------------------------------------------------ harness

	private static final class Run {
		final TripGenerator_WebAPI_refactor gen;
		final LoopbackRouteServiceStub stub;
		final Throwable failure;
		final Path tripFile;
		final Path trajectoryFile;

		Run(TripGenerator_WebAPI_refactor gen, LoopbackRouteServiceStub stub, Throwable failure,
				Path tripFile, Path trajectoryFile) {
			this.gen = gen;
			this.stub = stub;
			this.failure = failure;
			this.tripFile = tripFile;
			this.trajectoryFile = trajectoryFile;
		}

		/** generate() returned, and the written files hold the invariants. */
		void assertCompleted() throws IOException {
			if (failure != null) {
				throw new AssertionError("generate() failed: " + causeChain(failure), failure);
			}
			assertTrajectoryInvariants(tripFile, trajectoryFile);
		}
	}

	private Run runTripStep(Properties overrides) throws Exception {
		return runTripStep(overrides, "0", 0);
	}

	/**
	 * main()'s per-city steps for prefecture 13, city 13101, one batch, against the stub.
	 *
	 * @param createSessionCode the first field of the stub's CreateSession reply
	 * @param failNext          how many GetMixedRoute queries the stub answers 500 first
	 * @return the run; {@code failure} holds what generate() threw, and the files are written only
	 *         when it returned
	 */
	private Run runTripStep(Properties overrides, String createSessionCode, int failNext) throws Exception {
		try (LoopbackRouteServiceStub stub = new LoopbackRouteServiceStub(FIXTURE.resolve("routes"), createSessionCode)) {
			stub.failNext(failNext);
			Properties prop = new Properties();
			prop.setProperty("api.createSessionURL", stub.baseUrl() + "CreateSession");
			prop.setProperty("api.getMixedRouteURL", stub.baseUrl() + "GetMixedRoute");
			prop.setProperty("api.getRoadRouteURL", stub.baseUrl() + "GetRoadRoute");
			prop.setProperty("numThreads", "1");
			// The engine's default, set here because the retry tests rely on it: a session younger than
			// half of it (7.5 min from construction) is not refreshed, so no run makes a second session.
			prop.setProperty("api.sessionRefreshMinutes", "15");
			prop.setProperty("car.availability", "0");
			prop.setProperty("car.13", "1");
			prop.setProperty("bike.13", "0");
			prop.putAll(overrides);
			TripGenerator_WebAPI_refactor.prop = prop;

			// The input layout main() reads: inputDir/{city_boundary,base_station}.csv and
			// inputDir/network/{railnetwork.tsv,drm_13.tsv}; the activity file of city 13101.
			Network railway = RailLoader.load(FIXTURE.resolve("network").resolve("railnetwork.tsv").toString());
			Country japan = new Country();
			DataAccessor.loadCityData(FIXTURE.resolve("city_boundary.csv").toString(), japan);
			Network station = DataAccessor.loadLocationData(FIXTURE.resolve("base_station.csv").toString());
			japan.setStation(station);
			Network transitStops = new Network(true, false);
			for (Node n : station.listNodes()) {
				transitStops.addNode(n);
			}
			Network road = DrmLoader.load(FIXTURE.resolve("network").resolve("drm_13.tsv").toString());
			// The loaders print and swallow a parse error, leaving an empty network: check the sizes.
			assertEquals(4, railway.nodeCount(), "rail nodes");
			assertEquals(3, railway.linkCount(), "rail links");
			assertEquals(11, road.nodeCount(), "road nodes");
			assertEquals(13, road.linkCount(), "road links");
			assertEquals(4, transitStops.nodeCount(), "stations");
			assertNotNull(japan.getCity(CITY), "city row");

			List<Person> agents = PersonAccessor.loadActivity(
					FIXTURE.resolve("activity").resolve("13").resolve("person_" + CITY + ".csv").toString(), 1,
					Double.parseDouble(prop.getProperty("car.13")), Double.parseDouble(prop.getProperty("bike.13")));
			assertEquals(7, agents.size(), "persons");
			for (Person p : agents) {
				assertEquals(p.getAge() >= 20, p.hasCar(), "car ownership of person " + p.getId());
				assertFalse(p.hasBike(), "bike ownership of person " + p.getId());
			}

			TripGenerator_WebAPI_refactor gen =
					new TripGenerator_WebAPI_refactor(japan, road, railway, transitStops, false);
			Map<String, String> login = new LinkedHashMap<>();
			login.put("PFLOW_API_USER", FAKE_USER);
			login.put("PFLOW_API_PASS", FAKE_PASS);
			gen.env = login::get;
			gen.createSession();
			Throwable failure = null;
			try {
				gen.generate(agents);
			} catch (RuntimeException e) {
				failure = e;
			}

			String context = failure == null ? "generate() returned" : "generate() failed: " + causeChain(failure);
			assertEquals(Collections.emptyList(), stub.errors(), "stub handler errors; " + context);
			assertEquals(Collections.emptyList(), stub.unexpected(), "queries with no canned answer; " + context);
			assertEquals(1, stub.createSessionCalls(), "CreateSession calls; " + context);
			assertEquals(Collections.singletonList(FAKE_USER), stub.loginUsers(), "the injected login, not the real one");
			assertEquals(0, stub.roadRouteCalls(), "GetRoadRoute has no caller");

			Path tripFile = out.resolve("trip_" + CITY + ".csv");
			Path trajectoryFile = out.resolve("trajectory_" + CITY + ".csv");
			if (failure == null) {
				PersonAccessor.writeTrips(tripFile.toString(), agents, false);
				PersonAccessor.writeTrajectory(trajectoryFile.toString(), agents, false);
			}
			return new Run(gen, stub, failure, tripFile, trajectoryFile);
		}
	}

	private static void assertQueries(Run run, List<String> expected) {
		List<String> asked = new ArrayList<>();
		for (LoopbackRouteServiceStub.Query q : run.stub.queries()) {
			asked.add(q.od());
			assertEquals(LoopbackRouteServiceStub.SESSION_COOKIE, q.cookie, "session cookie on " + q.od());
			assertEquals("2", q.params.get("UnitTypeCode"), q.od());
			assertEquals("3", q.params.get("TransportCode"), q.od());
			assertEquals("20240401", q.params.get("AppDate"), q.od());
			assertEquals("1000", q.params.get("MaxRadius"), q.od());
			assertEquals("6", q.params.get("MaxRoutes"), q.od());
			// All ten fields, so that a new field (which the real service may reject) shows here.
			assertEquals(10, q.params.size(), "form fields of " + q.od() + ": " + q.params.keySet());
		}
		assertEquals(expected, asked, "GetMixedRoute queries");
	}

	static String causeChain(Throwable t) {
		StringBuilder sb = new StringBuilder();
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (sb.length() > 0) {
				sb.append(" <- caused by ");
			}
			sb.append(c);
		}
		return sb.toString();
	}

	// ------------------------------------------------------------------ output readers

	/** person id -> mode code of each written trip, in file order. */
	private static Map<Long, List<Integer>> tripModes(Path tripFile) throws IOException {
		Map<Long, List<Integer>> modes = new TreeMap<>();
		for (String[] f : tripRows(tripFile)) {
			modes.computeIfAbsent(Long.parseLong(f[0]), k -> new ArrayList<>()).add(Integer.parseInt(f[6]));
		}
		return modes;
	}

	/** Every trip row, split into its 12 fields. */
	private static List<String[]> tripRows(Path tripFile) throws IOException {
		List<String[]> rows = new ArrayList<>();
		for (String line : Files.readAllLines(tripFile, StandardCharsets.UTF_8)) {
			String[] f = line.split(",", -1);
			assertEquals(12, f.length, "trip row: " + line);
			rows.add(f);
		}
		return rows;
	}

	private static List<String[]> tripRows(Path tripFile, long personId) throws IOException {
		List<String[]> rows = new ArrayList<>();
		for (String[] f : tripRows(tripFile)) {
			if (Long.parseLong(f[0]) == personId) {
				rows.add(f);
			}
		}
		return rows;
	}

	/** Every trajectory row, split into its 10 fields. */
	private static List<String[]> trajectoryRows(Path trajectoryFile) throws IOException {
		List<String[]> rows = new ArrayList<>();
		for (String line : Files.readAllLines(trajectoryFile, StandardCharsets.UTF_8)) {
			String[] f = line.split(",", -1);
			assertEquals(10, f.length, "trajectory row: " + line);
			rows.add(f);
		}
		return rows;
	}

	/** person id -> the mode codes found on that person's trajectory points. */
	private static Map<Long, TreeSet<Integer>> trajectoryModes(Path trajectoryFile) throws IOException {
		Map<Long, TreeSet<Integer>> modes = new TreeMap<>();
		for (String[] f : trajectoryRows(trajectoryFile)) {
			modes.computeIfAbsent(Long.parseLong(f[0]), k -> new TreeSet<>()).add(Integer.parseInt(f[5]));
		}
		return modes;
	}

	/** Flush the run's cost log to a file and read it back: trip id -> fields of that leg's row. */
	private Map<String, String[]> costLog(Run run, String name) throws IOException {
		Path file = out.resolve("cost_" + name + ".csv");
		run.gen.flushCostLog(file.toString(), false);
		List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
		assertTrue(lines.get(0).startsWith("person_id,trip_id,"), "cost-log header: " + lines.get(0));
		Map<String, String[]> rows = new LinkedHashMap<>();
		for (String line : lines.subList(1, lines.size())) {
			String[] f = line.split(",", -1);
			assertEquals(17, f.length, "cost-log row: " + line);
			assertNull(rows.put(f[1], f), "one cost-log row per trip: " + f[1]);
		}
		return rows;
	}

	/**
	 * Properties of the written files that should hold whatever the engine decides: every point
	 * belongs to a written trip of its person, and every trip has a point; the points of a trip
	 * that moves are in time order and end at its arrival; a walk or car trip's points start at its
	 * departure. (A transit trip's first point may come before the departure written in its row:
	 * register R10, pinned by the golden files.)
	 */
	static void assertTrajectoryInvariants(Path tripFile, Path trajectoryFile) throws IOException {
		Map<String, String[]> trips = new LinkedHashMap<>();
		for (String[] f : tripRows(tripFile)) {
			assertNull(trips.put(f[0] + "/" + f[9], f), "duplicate trip id " + f[9] + " of person " + f[0]);
		}
		Map<String, List<Long>> times = new LinkedHashMap<>();
		for (String[] p : trajectoryRows(trajectoryFile)) {
			String key = p[0] + "/" + p[9];
			assertFalse(p[9].isEmpty() || "0".equals(p[9]), "point without a trip id: " + String.join(",", p));
			assertTrue(trips.containsKey(key), "point of trip " + p[9] + ", which person " + p[0] + " does not have");
			times.computeIfAbsent(key, k -> new ArrayList<>()).add(Long.parseLong(p[1]));
		}
		for (Map.Entry<String, String[]> e : trips.entrySet()) {
			String[] t = e.getValue();
			List<Long> ts = times.get(e.getKey());
			assertNotNull(ts, "trip " + e.getKey() + " has no trajectory point");
			int mode = Integer.parseInt(t[6]);
			if (mode == 0) {
				continue;
			}
			for (int i = 1; i < ts.size(); i++) {
				assertTrue(ts.get(i - 1) <= ts.get(i), "trip " + e.getKey() + ": points out of time order " + ts);
			}
			assertEquals(DAY_START_MS + Long.parseLong(t[10]) * 1000, (long) ts.get(ts.size() - 1),
					"trip " + e.getKey() + ": the last point is at the arrival");
			if (mode == 1 || mode == 3) {
				assertEquals(DAY_START_MS + Long.parseLong(t[1]) * 1000, (long) ts.get(0),
						"trip " + e.getKey() + ": the first point is at the departure");
			}
		}
	}

	// ------------------------------------------------------------------ golden files

	/**
	 * The owner test of golden folder {@code name}: compare with it or, under -D{@value #UPDATE_GOLDEN}=true,
	 * write it (the test then fails in {@link #restoreGlobals}).
	 */
	private void writeOrCompareGolden(Run run, String name) throws IOException {
		if (!Boolean.getBoolean(UPDATE_GOLDEN)) {
			compareWithGolden(run, name);
			return;
		}
		Path dir = FIXTURE.resolve("golden").resolve(name);
		Files.createDirectories(dir);
		for (Path a : Arrays.asList(run.tripFile, run.trajectoryFile)) {
			String text = new String(Files.readAllBytes(a), StandardCharsets.UTF_8)
					.replace(System.lineSeparator(), "\n");
			Files.write(dir.resolve(a.getFileName()), text.getBytes(StandardCharsets.UTF_8));
			rewrittenGolden.add(dir.resolve(a.getFileName()));
		}
	}

	/** Compare with golden folder {@code name}; skipped while the golden files are being rewritten. */
	private static void compareWithGolden(Run run, String name) throws IOException {
		if (Boolean.getBoolean(UPDATE_GOLDEN)) {
			return; // its owner test rewrites it, perhaps after this test ran
		}
		Path dir = FIXTURE.resolve("golden").resolve(name);
		for (Path a : Arrays.asList(run.tripFile, run.trajectoryFile)) {
			Path golden = dir.resolve(a.getFileName());
			assertTrue(Files.isRegularFile(golden), "missing golden file " + golden + "; see the class comment");
			// LF in the repository; a CRLF checkout (despite -text) is read as LF too.
			byte[] expected = new String(Files.readAllBytes(golden), StandardCharsets.UTF_8)
					.replace("\r\n", "\n").replace("\n", System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
			byte[] got = Files.readAllBytes(a);
			if (!Arrays.equals(expected, got)) {
				fail(firstDifference(golden, new String(expected, StandardCharsets.UTF_8),
						new String(got, StandardCharsets.UTF_8)));
			}
		}
	}

	private static String firstDifference(Path golden, String expected, String got) {
		String[] e = expected.split(System.lineSeparator(), -1);
		String[] g = got.split(System.lineSeparator(), -1);
		for (int i = 0; i < Math.max(e.length, g.length); i++) {
			String el = i < e.length ? e[i] : "<end of file>";
			String gl = i < g.length ? g[i] : "<end of file>";
			if (!el.equals(gl)) {
				return golden.getFileName() + " differs from " + golden + " at line " + (i + 1)
						+ "\n  golden: " + el + "\n  output: " + gl
						+ "\n(" + e.length + " golden lines, " + g.length + " output lines; to accept an"
						+ " intended change, see the class comment)";
			}
		}
		return golden.getFileName() + " differs from " + golden + " (no line differs: a byte inside a line end?)";
	}
}
