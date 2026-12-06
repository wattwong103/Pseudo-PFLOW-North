package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
 * bus-stop zips and the diagnostics print.
 *
 * <p>The session is opened the way the other WebAPI tests do it: the offline constructor (no
 * session), a fake login injected through {@code env}, then {@code createSession()}, which sets the
 * cookie every route request carries. The generator's own session-id field stays empty, which
 * changes only the fingerprint in its log lines.
 *
 * <p>Determinism comes from settings, not from seeding: one thread; {@code car.13=1} (adults own a
 * car, under-20s do not) and {@code bike.13=0}, so the unseeded ownership draws in loadActivity
 * cannot vary; {@code car.availability=0}, so the per-leg or per-day draw never grants a car. The
 * default time zone and locale are pinned to Asia/Tokyo and Locale.ROOT for the run, because the
 * trajectory writer formats dates in the default zone and numbers in the default locale.
 *
 * <p>The golden files pin today's behaviour, known flaws included (for example a cached answer
 * carries the first asker's end points into a later person's trip row, and a walk transfer after a
 * bus run is written as bus). A change that moves them is a behaviour change to review, not noise.
 * The comparison is byte for byte, except that the golden files are kept with LF line ends (their
 * folder is {@code -text} in git) and the writers end lines with the platform separator.
 *
 * <p>To rewrite the golden files after an intended change, run
 * <pre>
 *   mvn -o -q test -Dtest=WebApiGenerateOfflineTest -Dwebapi.generate.updateGolden=true
 * </pre>
 * The run writes them under src/test/resources and then fails, so that it never passes while
 * rewriting; review the diff, then run again without the property.
 */
class WebApiGenerateOfflineTest {

	static final String UPDATE_GOLDEN = "webapi.generate.updateGolden";

	private static final Path FIXTURE = Paths.get(System.getProperty("basedir", "."),
			"src", "test", "resources", "fixture_webapi_generate");
	private static final String CITY = "13101";
	private static final String FAKE_USER = "stub-user-not-a-real-login";
	private static final String FAKE_PASS = "stub-pass-not-a-real-login";

	/** The four queries both runs must send, in order (one thread; a person's legs are costed first). */
	private static final List<String> EXPECTED_QUERIES = Arrays.asList(
			"139.711,35.66->139.755,35.68@0900",    // person 1 to work: bus then rail wins
			"139.755,35.68->139.711,35.66@1800",    // person 1 home: answer 11024, no route
			"139.735,35.672->139.755,35.68@0800",   // person 6 to school: rail
			"139.755,35.68->139.735,35.672@1600");  // person 6 home: rail
	// Not asked: person 3's two legs share person 1's cache keys (cache hits, the second one an
	// empty answer); person 2's long legs and person 5's legs fail the stop precheck; person 2's
	// first leg is under 1 km; person 4 stays home.

	private Properties savedProp;
	private int savedMixedRouteCallCount;
	private TimeZone savedZone;
	private Locale savedLocale;
	private Locale savedFormatLocale;
	private Locale savedDisplayLocale;
	private final Map<String, String> savedSystemProps = new LinkedHashMap<>();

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
	}

	// ------------------------------------------------------------------ tests

	/** Every mode-choice switch at its default (off): the trip-by-trip choice. */
	@Test
	void switchesOffRunMatchesGoldenFiles() throws Exception {
		Run run = runTripStep(new Properties());

		assertQueries(run);
		Map<Long, List<Integer>> modes = new TreeMap<>();
		modes.put(1L, Arrays.asList(4, 3));        // rail (bus then rail, written as rail), car home
		modes.put(2L, Arrays.asList(1, 0, 1, 1));  // walk; no move (same place); walk; walk
		modes.put(3L, Arrays.asList(4, 3));        // as person 1, from the cache
		modes.put(4L, Collections.singletonList(0)); // stays home
		modes.put(5L, Arrays.asList(0, 0));        // no road route, no stop near home: no mode
		modes.put(6L, Arrays.asList(4, 4));        // rail both ways
		assertEquals(modes, tripModes(run.tripFile));

		// Persons 1 and 3 leave the car at home and need it at work: trip mode strands it.
		assertEquals(5, run.gen.toursCheckedForVehicles());
		assertEquals(2, run.gen.toursWithStrandedVehicle());
		assertEquals(0, run.gen.tourFallbacks());

		Map<Long, TreeSet<Integer>> pointModes = trajectoryModes(run.trajectoryFile);
		assertEquals(new TreeSet<>(Arrays.asList(1, 3, 4, 5)), pointModes.get(1L),
				"person 1's points: walk, bus and rail to work, car home");
		assertEquals(new TreeSet<>(Arrays.asList(1, 4)), pointModes.get(6L), "person 6's points: walk and rail");

		// Today's behaviour, pinned on purpose (route-service trace, register R7): person 3's
		// rail trip is written from the cached answer, so it starts at person 1's home.
		List<String[]> person3 = tripRows(run.tripFile, 3L);
		assertEquals("139.711000", person3.get(0)[2]);
		assertEquals("35.660000", person3.get(0)[3]);

		assertMatchesGolden(run, "switches_off");
	}

	/** tour.enabled=true (PR #31): the tour's modes are chosen together, keeping the car where it is. */
	@Test
	void tourRunMatchesGoldenFiles() throws Exception {
		Properties overrides = new Properties();
		overrides.setProperty("tour.enabled", "true");
		Run run = runTripStep(overrides);

		// Every leg is costed whatever the decision, so the service sees the same queries.
		assertQueries(run);
		Map<Long, List<Integer>> modes = new TreeMap<>();
		modes.put(1L, Arrays.asList(3, 3));        // car both ways: 749.8 yen beats rail + walk, 1855.5
		modes.put(2L, Arrays.asList(1, 0, 1, 1));
		modes.put(3L, Arrays.asList(3, 3));
		modes.put(4L, Collections.singletonList(0));
		modes.put(5L, Arrays.asList(0, 0));
		modes.put(6L, Arrays.asList(4, 4));
		assertEquals(modes, tripModes(run.tripFile));

		assertEquals(5, run.gen.toursCheckedForVehicles());
		assertEquals(0, run.gen.toursWithStrandedVehicle());
		// Person 5's tour has no mode on any leg: no feasible sequence, decided leg by leg.
		assertEquals(1, run.gen.tourFallbacks());

		Map<Long, TreeSet<Integer>> pointModes = trajectoryModes(run.trajectoryFile);
		assertEquals(new TreeSet<>(Collections.singletonList(3)), pointModes.get(1L), "person 1 drives both ways");

		assertMatchesGolden(run, "tour");
	}

	// ------------------------------------------------------------------ harness

	private static final class Run {
		final TripGenerator_WebAPI_refactor gen;
		final LoopbackRouteServiceStub stub;
		final Path tripFile;
		final Path trajectoryFile;

		Run(TripGenerator_WebAPI_refactor gen, LoopbackRouteServiceStub stub, Path tripFile, Path trajectoryFile) {
			this.gen = gen;
			this.stub = stub;
			this.tripFile = tripFile;
			this.trajectoryFile = trajectoryFile;
		}
	}

	/** main()'s per-city steps for prefecture 13, city 13101, one batch, against the stub. */
	private Run runTripStep(Properties overrides) throws Exception {
		try (LoopbackRouteServiceStub stub = new LoopbackRouteServiceStub(FIXTURE.resolve("routes"))) {
			Properties prop = new Properties();
			prop.setProperty("api.createSessionURL", stub.baseUrl() + "CreateSession");
			prop.setProperty("api.getMixedRouteURL", stub.baseUrl() + "GetMixedRoute");
			prop.setProperty("api.getRoadRouteURL", stub.baseUrl() + "GetRoadRoute");
			prop.setProperty("numThreads", "1");
			prop.setProperty("car.availability", "0");
			prop.setProperty("car.13", "1");
			prop.setProperty("bike.13", "0");
			prop.putAll(overrides);
			TripGenerator_WebAPI_refactor.prop = prop;

			// The input layout main() reads: inputDir/{city_boundary,base_station}.csv and
			// inputDir/network/{railnetwork.tsv,drm_13.tsv}; the activity file of city 13101.
			String inputDir = FIXTURE.toString() + "/";
			Network railway = RailLoader.load(inputDir + "network/railnetwork.tsv");
			Country japan = new Country();
			DataAccessor.loadCityData(inputDir + "city_boundary.csv", japan);
			Network station = DataAccessor.loadLocationData(inputDir + "base_station.csv");
			japan.setStation(station);
			Network transitStops = new Network(true, false);
			for (Node n : station.listNodes()) {
				transitStops.addNode(n);
			}
			Network road = DrmLoader.load(inputDir + "network/drm_13.tsv");
			// The loaders print and swallow a parse error, leaving an empty network: check the sizes.
			assertEquals(4, railway.nodeCount(), "rail nodes");
			assertEquals(3, railway.linkCount(), "rail links");
			assertEquals(11, road.nodeCount(), "road nodes");
			assertEquals(13, road.linkCount(), "road links");
			assertEquals(4, transitStops.nodeCount(), "stations");
			assertNotNull(japan.getCity(CITY), "city row");

			List<Person> agents = PersonAccessor.loadActivity(
					FIXTURE.resolve("activity/13/person_" + CITY + ".csv").toString(), 1,
					Double.parseDouble(prop.getProperty("car.13")), Double.parseDouble(prop.getProperty("bike.13")));
			assertEquals(6, agents.size(), "persons");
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
			try {
				gen.generate(agents);
			} catch (RuntimeException e) {
				throw new AssertionError("generate() failed; queries with no canned answer: " + stub.unexpected(), e);
			}

			Path tripFile = out.resolve("trip_" + CITY + ".csv");
			Path trajectoryFile = out.resolve("trajectory_" + CITY + ".csv");
			PersonAccessor.writeTrips(tripFile.toString(), agents, false);
			PersonAccessor.writeTrajectory(trajectoryFile.toString(), agents, false);

			assertEquals(1, stub.createSessionCalls(), "CreateSession calls");
			assertEquals(Collections.singletonList(FAKE_USER), stub.loginUsers(), "the injected login, not the real one");
			assertEquals(0, stub.roadRouteCalls(), "GetRoadRoute has no caller");
			assertEquals(Collections.emptyList(), stub.unexpected(), "queries with no canned answer");
			// Four distinct keys, the empty 11024 answer among them; person 3 hit two of them.
			assertEquals(4, gen.routeCache.size(), "route cache entries");
			return new Run(gen, stub, tripFile, trajectoryFile);
		}
	}

	private static void assertQueries(Run run) {
		List<String> asked = new ArrayList<>();
		for (LoopbackRouteServiceStub.Query q : run.stub.queries()) {
			asked.add(q.od());
			assertEquals(LoopbackRouteServiceStub.SESSION_COOKIE, q.cookie, "session cookie on " + q.od());
			assertEquals("2", q.params.get("UnitTypeCode"), q.od());
			assertEquals("3", q.params.get("TransportCode"), q.od());
			assertEquals("20240401", q.params.get("AppDate"), q.od());
			assertEquals("1000", q.params.get("MaxRadius"), q.od());
			assertEquals("6", q.params.get("MaxRoutes"), q.od());
			assertEquals(10, q.params.size(), "form fields of " + q.od() + ": " + q.params.keySet());
		}
		assertEquals(EXPECTED_QUERIES, asked, "GetMixedRoute queries");
	}

	// ------------------------------------------------------------------ output readers

	/** person id -> mode code of each written trip, in file order. */
	private static Map<Long, List<Integer>> tripModes(Path tripFile) throws IOException {
		Map<Long, List<Integer>> modes = new TreeMap<>();
		for (String line : Files.readAllLines(tripFile, StandardCharsets.UTF_8)) {
			String[] f = line.split(",");
			assertEquals(12, f.length, "trip row: " + line);
			modes.computeIfAbsent(Long.parseLong(f[0]), k -> new ArrayList<>()).add(Integer.parseInt(f[6]));
		}
		return modes;
	}

	private static List<String[]> tripRows(Path tripFile, long personId) throws IOException {
		List<String[]> rows = new ArrayList<>();
		for (String line : Files.readAllLines(tripFile, StandardCharsets.UTF_8)) {
			String[] f = line.split(",");
			if (Long.parseLong(f[0]) == personId) {
				rows.add(f);
			}
		}
		return rows;
	}

	/** person id -> the mode codes found on that person's trajectory points. */
	private static Map<Long, TreeSet<Integer>> trajectoryModes(Path trajectoryFile) throws IOException {
		Map<Long, TreeSet<Integer>> modes = new TreeMap<>();
		for (String line : Files.readAllLines(trajectoryFile, StandardCharsets.UTF_8)) {
			String[] f = line.split(",", -1);
			assertEquals(10, f.length, "trajectory row: " + line);
			modes.computeIfAbsent(Long.parseLong(f[0]), k -> new TreeSet<>()).add(Integer.parseInt(f[5]));
		}
		return modes;
	}

	// ------------------------------------------------------------------ golden files

	private static void assertMatchesGolden(Run run, String name) throws IOException {
		Path dir = FIXTURE.resolve("golden").resolve(name);
		List<Path> actual = Arrays.asList(run.tripFile, run.trajectoryFile);
		if (Boolean.getBoolean(UPDATE_GOLDEN)) {
			Files.createDirectories(dir);
			for (Path a : actual) {
				String text = new String(Files.readAllBytes(a), StandardCharsets.UTF_8)
						.replace(System.lineSeparator(), "\n");
				Files.write(dir.resolve(a.getFileName()), text.getBytes(StandardCharsets.UTF_8));
			}
			fail("rewrote the golden files in " + dir + " (-D" + UPDATE_GOLDEN
					+ "=true); review the diff, then run again without the property");
		}
		for (Path a : actual) {
			Path golden = dir.resolve(a.getFileName());
			assertTrue(Files.isRegularFile(golden), "missing golden file " + golden + "; see the class comment");
			byte[] expected = new String(Files.readAllBytes(golden), StandardCharsets.UTF_8)
					.replace("\n", System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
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
