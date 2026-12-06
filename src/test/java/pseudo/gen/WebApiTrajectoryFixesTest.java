package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
import network.DrmLoader;
import network.RailLoader;
import pseudo.res.Activity;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EPurpose;
import pseudo.res.ETransport;
import pseudo.res.GLonLat;
import pseudo.res.Person;
import pseudo.res.SPoint;
import pseudo.res.Trip;

/**
 * Regression tests for upstream b95ed89 (PangYanbo/Pseudo-PFLOW), ported in this branch:
 * (1) a walk/bicycle/car trajectory ran one travelTime behind its own trip;
 * (2) bus runs in a WebAPI mixed route were routed on the railway network and labelled
 *     TRAIN (or dropped), never BUS.
 *
 * Everything runs offline: the generator is built without a WebAPI session, the road and
 * rail networks are three-node lines loaded through the production loaders, and the
 * mixed-route response is a hand-built JSON tree.
 */
public class WebApiTrajectoryFixesTest {

	private static final long DAY_MS = 24L * 3600L * 1000L;
	private static final long JST_OFFSET_MS = 9L * 3600L * 1000L;
	private static final ObjectMapper JSON = new ObjectMapper();

	// Road line A - M - B along lat 35.680 (about 270 m per link).
	private static final double LAT_ROAD = 35.680;
	private static final double LON_A = 139.700, LON_M = 139.703, LON_B = 139.706;
	// Rail line R1 - R2 - R3, 1.1 km north of the road.
	private static final double LAT_RAIL = 35.690;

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

	// ---------------------------------------------------------------- fixtures

	private Network roadLine() throws IOException {
		return roadLine(270);
	}

	/** The routing cost follows the length column, so a longer length gives a slower walk
	 *  while the straight-line distance stays below min.transit.distance (no WebAPI call). */
	private Network roadLine(int linkLength) throws IOException {
		// DrmLoader columns: gid src tgt length rdwdcd lanecd regcd rdclasscd x0 y0 x1 y1 WKT
		String rows = drmRow("L1", "A", "M", LON_A, LON_M, linkLength) + drmRow("L2", "M", "B", LON_M, LON_B, linkLength);
		Path f = tmp.resolve("drm_" + linkLength + ".tsv");
		Files.write(f, rows.getBytes(StandardCharsets.UTF_8));
		return DrmLoader.load(f.toString());
	}

	private static String drmRow(String gid, String src, String tgt, double lon0, double lon1, int length) {
		return String.format("%s\t%s\t%s\t%d\t3\t1\t1\t5\t%s\t%s\t%s\t%s\tLINESTRING(%s %s,%s %s)%n",
				gid, src, tgt, length, lon0, LAT_ROAD, lon1, LAT_ROAD, lon0, LAT_ROAD, lon1, LAT_ROAD);
	}

	private Network railLine() throws IOException {
		// RailLoader columns: gid src tgt length x0 y0 x1 y1 WKT
		String rows = railRow("E1", "R1", "R2", LON_A, LON_M) + railRow("E2", "R2", "R3", LON_M, LON_B);
		Path f = tmp.resolve("rail.tsv");
		Files.write(f, rows.getBytes(StandardCharsets.UTF_8));
		return RailLoader.load(f.toString());
	}

	private static String railRow(String gid, String src, String tgt, double lon0, double lon1) {
		return String.format("%s\t%s\t%s\t270\t%s\t%s\t%s\t%s\tLINESTRING(%s %s,%s %s)%n",
				gid, src, tgt, lon0, LAT_RAIL, lon1, LAT_RAIL, lon0, LAT_RAIL, lon1, LAT_RAIL);
	}

	/** Offline generator whose random draw never grants a car. */
	private static TripGenerator_WebAPI_refactor generator(Network drm, Network railway) throws Exception {
		return new TripGenerator_WebAPI_refactor(null, drm, railway, null, false) {
			@Override
			protected double getRandom() {
				return 1.0;
			}
		};
	}

	/** Trajectory instant of a signed time of day (seconds): 2020-10-01 00:00 JST plus that offset. */
	private static long trajectoryMs(long secondsOfDay) {
		return TripGenerator_WebAPI_refactor.trajectoryEpochMs(2020) + secondsOfDay * 1000L;
	}

	private static long jstSecondOfDay(SPoint p) {
		long ms = p.getTimeStamp().getTime();
		return (((ms + JST_OFFSET_MS) % DAY_MS) + DAY_MS) % DAY_MS / 1000L;
	}

	/** One mixed-route feature: a point, its station name (null = not a stop) and WebAPI mode code. */
	private static String feature(String id, double lon, double lat, String station, int transportation) {
		String st = station == null ? "null" : "\"" + station + "\"";
		return String.format(
				"{\"geometry\":{\"coordinates\":[%s,%s]},\"properties\":{\"id\":\"%s\",\"station\":%s,\"transportation\":%d}}",
				lon, lat, id, st, transportation);
	}

	private static JsonNode[] route(String... features) throws IOException {
		return new JsonNode[] {JSON.readTree("{\"features\":[" + String.join(",", features) + "]}")};
	}

	private static List<String> idsWithMode(List<Node> nodes, List<ETransport> modes, ETransport mode) {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < nodes.size(); i++) {
			if (modes.get(i) == mode) {
				ids.add(nodes.get(i).getNodeID());
			}
		}
		return ids;
	}

	// ---------------------------------------------------------------- fix 1: timing

	@Test
	public void walkTrajectoryStartsAtTripDepartureAndEndsAtActivityStart() throws Exception {
		Network drm = roadLine();
		TripGenerator_WebAPI_refactor gen = generator(drm, new Network());

		long officeStart = 8L * 3600L; // 08:00, seconds of day
		Person person = new Person(null, 1L, 40, EGender.MALE, ELabor.WORKER); // no car, no bike
		person.getActivities().add(new Activity(new GLonLat(LON_A, LAT_ROAD, "13101"), 0L, officeStart, EPurpose.HOME));
		person.getActivities().add(new Activity(new GLonLat(LON_B, LAT_ROAD, "13101"), officeStart, 9L * 3600L, EPurpose.OFFICE));

		gen.new TripTask(0, Collections.singletonList(person)).process(person);

		List<Trip> walks = person.listTrips().stream()
				.filter(t -> t.getTransport() == ETransport.WALK).collect(Collectors.toList());
		assertEquals(1, walks.size(), "one walk leg A -> B (540 m, below min.transit.distance)");
		Trip trip = walks.get(0);
		assertTrue(trip.getDepTime() < officeStart, "the traveller leaves before the activity starts");
		assertEquals(officeStart, trip.getArrTime(), "the walk arrives when the activity starts");

		List<SPoint> leg = person.getTrajectory().stream()
				.filter(p -> p.getTripId() == trip.getTripId()).collect(Collectors.toList());
		assertFalse(leg.isEmpty(), "the leg's trajectory points carry its trip id");
		long first = leg.stream().mapToLong(WebApiTrajectoryFixesTest::jstSecondOfDay).min().getAsLong();
		long last = leg.stream().mapToLong(WebApiTrajectoryFixesTest::jstSecondOfDay).max().getAsLong();
		assertEquals(trip.getDepTime(), first, "trajectory start == trip departure (b95ed89 fix 1)");
		assertEquals(trip.getArrTime(), last, "trajectory end == trip arrival");
		long firstMs = leg.stream().mapToLong(p -> p.getTimeStamp().getTime()).min().getAsLong();
		assertEquals(trajectoryMs(trip.getDepTime()), firstMs, "on 2020-10-01 JST, the base date");
	}

	// ---------------------------------------------------------------- departures before midnight

	@Test
	public void walkThatDepartsBeforeMidnightIsStampedOnThePreviousDay() throws Exception {
		Network drm = roadLine(600); // about a 10-minute walk
		TripGenerator_WebAPI_refactor gen = generator(drm, new Network());

		long activityStart = 5L * 60L; // 00:05
		Person person = new Person(null, 2L, 40, EGender.MALE, ELabor.WORKER);
		person.getActivities().add(new Activity(new GLonLat(LON_A, LAT_ROAD, "13101"), 0L, activityStart, EPurpose.HOME));
		person.getActivities().add(new Activity(new GLonLat(LON_B, LAT_ROAD, "13101"), activityStart, 9L * 3600L, EPurpose.OFFICE));

		gen.new TripTask(0, Collections.singletonList(person)).process(person);

		Trip trip = person.listTrips().stream()
				.filter(t -> t.getTransport() == ETransport.WALK).findFirst().orElseThrow();
		assertTrue(trip.getDepTime() < 0, "the walk departs before midnight: dep=" + trip.getDepTime());

		List<Long> ms = person.getTrajectory().stream()
				.filter(p -> p.getTripId() == trip.getTripId())
				.map(p -> p.getTimeStamp().getTime()).sorted().collect(Collectors.toList());
		assertEquals(trajectoryMs(trip.getDepTime()), (long) ms.get(0),
				"the first point is on 2020-09-30 JST, not 2020-10-31 (a 30-day jump)");
		assertEquals(trajectoryMs(activityStart), (long) ms.get(ms.size() - 1),
				"the last point is 2020-10-01 00:05 JST");
	}

	// ---------------------------------------------------------------- mixed (transit) legs

	@Test
	public void mixedTrajectoryStartsAtDepartureAndEndsAtActivityStart() throws Exception {
		TripGenerator_WebAPI_refactor gen = generator(roadLine(), railLine());
		JsonNode[] holder = route(
				feature("w0", LON_A - 0.002, LAT_RAIL, null, 4),
				feature("stR1", LON_A, LAT_RAIL, "Station 1", 2),
				feature("stR3", LON_B, LAT_RAIL, "Station 3", 2),
				feature("w1", LON_B + 0.002, LAT_RAIL, null, 4));
		((com.fasterxml.jackson.databind.node.ObjectNode) holder[0]).put("total_time", 20).put("num_station", 2);

		long activityStart = 8L * 3600L;
		Activity next = new Activity(new GLonLat(LON_B + 0.002, LAT_RAIL, "13101"), activityStart, 9L * 3600L, EPurpose.OFFICE);
		List<SPoint> subpoints = new ArrayList<>();
		List<Trip> trips = gen.new TripTask(0, Collections.emptyList()).handleMixedTransport(
				ETransport.MIX, EPurpose.OFFICE, holder, subpoints, new ArrayList<>(), next, null,
				activityStart, activityStart, next.getLocation(), next.getLocation());

		assertFalse(trips.isEmpty());
		long dep = activityStart - 20L * 60L;
		// processMixedTransportFeatures counts each sub-trip's time from dep (it adds the
		// segment's own time before writing the row: pre-existing, not changed here), so the
		// rows sit inside [dep, activityStart]; the trajectory must cover that same window.
		for (Trip t : trips) {
			assertTrue(t.getDepTime() >= dep && t.getDepTime() <= activityStart, "sub-trip row inside the leg's window: " + t.getDepTime());
		}
		long first = subpoints.stream().mapToLong(p -> p.getTimeStamp().getTime()).min().getAsLong();
		long last = subpoints.stream().mapToLong(p -> p.getTimeStamp().getTime()).max().getAsLong();
		assertEquals(trajectoryMs(dep), first, "transit trajectory starts at the trip departure (unfixed: at the activity start)");
		assertEquals(trajectoryMs(activityStart), last, "and ends when the activity starts (unfixed: total_time later)");
	}

	// ---------------------------------------------------------------- fix 2: bus runs

	@Test
	public void busRunIsRoutedOnRoadsAndLabelledBus() throws Exception {
		TripGenerator_WebAPI_refactor gen = generator(roadLine(), railLine());
		JsonNode[] holder = route(
				feature("w0", LON_A - 0.001, LAT_ROAD, null, 4),
				feature("stopA", LON_A, LAT_ROAD, "Stop A", 3),
				feature("stopB", LON_B, LAT_ROAD, "Stop B", 3),
				feature("w1", LON_B + 0.001, LAT_ROAD, null, 4));

		List<ETransport> modes = new ArrayList<>();
		List<Node> nodes = gen.new TripTask(0, Collections.emptyList()).extractNodesFromMixedResults(holder, modes);

		assertEquals(nodes.size(), modes.size());
		List<String> bus = idsWithMode(nodes, modes, ETransport.BUS);
		assertTrue(bus.contains("M"), "the bus run follows the road through M, not just its two stops: " + bus);
		assertTrue(idsWithMode(nodes, modes, ETransport.TRAIN).isEmpty(), "a bus run is never TRAIN");
		assertFalse(nodes.stream().anyMatch(n -> n.getNodeID().startsWith("R")), "a bus run never uses the railway");
	}

	@Test
	public void unroutableBusRunStillEmitsItsTwoStops() throws Exception {
		TripGenerator_WebAPI_refactor gen = generator(new Network(), new Network());
		JsonNode[] holder = route(
				feature("stopA", LON_A, LAT_ROAD, "Stop A", 3),
				feature("stopB", LON_B, LAT_ROAD, "Stop B", 3));

		List<ETransport> modes = new ArrayList<>();
		List<Node> nodes = gen.new TripTask(0, Collections.emptyList()).extractNodesFromMixedResults(holder, modes);

		assertEquals(List.of("stopA", "stopB"), idsWithMode(nodes, modes, ETransport.BUS),
				"no road route: the stop pair is emitted instead of nothing");
	}

	@Test
	public void busStopsOnOneRoadNodeEmitBothStops() throws Exception {
		TripGenerator_WebAPI_refactor gen = generator(roadLine(), railLine());
		JsonNode[] holder = route(
				feature("stopX", LON_M - 0.0002, LAT_ROAD, "Stop X", 3),   // both nearest to road node M
				feature("stopY", LON_M + 0.0002, LAT_ROAD, "Stop Y", 3));

		List<ETransport> modes = new ArrayList<>();
		List<Node> nodes = gen.new TripTask(0, Collections.emptyList()).extractNodesFromMixedResults(holder, modes);

		assertEquals(List.of("stopX", "stopY"), idsWithMode(nodes, modes, ETransport.BUS),
				"a 1-node route is a point, not a run: the two stops are written");
	}

	@Test
	public void busThenRailInOneRouteKeepsEachRunsNetworkAndMode() throws Exception {
		TripGenerator_WebAPI_refactor gen = generator(roadLine(), railLine());
		JsonNode[] holder = route(
				feature("stopA", LON_A, LAT_ROAD, "Stop A", 3),
				feature("stopB", LON_B, LAT_ROAD, "Stop B", 3),
				feature("stR1", LON_A, LAT_RAIL, "Station 1", 2),   // bus straight onto rail
				feature("stR3", LON_B, LAT_RAIL, "Station 3", 2));

		List<ETransport> modes = new ArrayList<>();
		List<Node> nodes = gen.new TripTask(0, Collections.emptyList()).extractNodesFromMixedResults(holder, modes);

		List<String> bus = idsWithMode(nodes, modes, ETransport.BUS);
		List<String> train = idsWithMode(nodes, modes, ETransport.TRAIN);
		assertTrue(bus.contains("M") && bus.stream().noneMatch(id -> id.startsWith("R")), "bus run on the road: " + bus);
		assertTrue(train.contains("R2") && !train.contains("M"), "rail run on the railway: " + train);
		assertTrue(nodes.indexOf(new Node("M", 0, 0)) < nodes.indexOf(new Node("R2", 0, 0)), "in route order");
	}

	@Test
	public void aStationRunOfAnotherModeIsNotRail() throws Exception {
		TripGenerator_WebAPI_refactor gen = generator(roadLine(), railLine());
		JsonNode[] holder = route(   // a walk transfer whose features carry station names
				feature("stA", LON_A, LAT_ROAD, "Station A exit", 4),
				feature("stB", LON_B, LAT_ROAD, "Station B exit", 4));

		List<ETransport> modes = new ArrayList<>();
		List<Node> nodes = gen.new TripTask(0, Collections.emptyList()).extractNodesFromMixedResults(holder, modes);

		assertTrue(idsWithMode(nodes, modes, ETransport.TRAIN).isEmpty(), "only code 2 is rail");
		assertTrue(idsWithMode(nodes, modes, ETransport.WALK).contains("M"), "walked on the road, labelled WALK");
	}

	@Test
	public void railRunIsStillRoutedOnTheRailwayAndLabelledTrain() throws Exception {
		TripGenerator_WebAPI_refactor gen = generator(roadLine(), railLine());
		JsonNode[] holder = route(
				feature("stR1", LON_A, LAT_RAIL, "Station 1", 2),
				feature("stR3", LON_B, LAT_RAIL, "Station 3", 2));

		List<ETransport> modes = new ArrayList<>();
		List<Node> nodes = gen.new TripTask(0, Collections.emptyList()).extractNodesFromMixedResults(holder, modes);

		List<String> train = idsWithMode(nodes, modes, ETransport.TRAIN);
		assertNotNull(train);
		assertTrue(train.contains("R2"), "the rail run follows the railway through R2: " + train);
		assertTrue(idsWithMode(nodes, modes, ETransport.BUS).isEmpty(), "a rail run is never BUS");
	}

	// ---------------------------------------------------------------- non-finite coordinates (C3)

	/** Every trip and trajectory point of a person, one per line, as the writers would see them. */
	private static String dump(Person person) {
		StringBuilder sb = new StringBuilder();
		for (Trip t : person.listTrips()) {
			sb.append(String.format("T %d.%d %s %s %s dep=%d arr=%d %s,%s -> %s,%s\n", t.getTripId(), t.getSubtripId(),
					t.getTransport(), t.getRepMode(), t.getPurpose(), t.getDepTime(), t.getArrTime(),
					t.getOrigin().getLon(), t.getOrigin().getLat(), t.getDestination().getLon(), t.getDestination().getLat()));
		}
		for (SPoint p : person.getTrajectory()) {
			sb.append(String.format("P %d %s,%s %d %s %s %s\n", p.getTripId(), p.getLon(), p.getLat(),
					p.getTimeStamp().getTime(), p.getTransport(), p.getPurpose(), p.getLink()));
		}
		return sb.toString();
	}

	/** A Dijkstra that counts the road-route requests it is given. */
	private static final class CountingDijkstra extends jp.ac.ut.csis.pflow.routing4.logic.Dijkstra {
		int calls;

		CountingDijkstra() {
			super(new jp.ac.ut.csis.pflow.routing4.logic.linkcost.LinkCost());
		}

		@Override
		public jp.ac.ut.csis.pflow.routing4.res.Route getRoute(Network network, double depx, double depy, double arrx, double arry) {
			calls++;
			return super.getRoute(network, depx, depy, arrx, arry);
		}
	}

	@Test
	public void validCoordinatesGiveTheSameTripsAndTrajectoryAsBefore() throws Exception {
		// Recorded at ebcf933, before the coordinate guard: a walk leg, a zero-distance leg and a
		// leg back home, for a person with no car and no bike.
		TripGenerator_WebAPI_refactor gen = generator(roadLine(), new Network());
		Person person = new Person(null, 7L, 40, EGender.MALE, ELabor.WORKER);
		GLonLat home = new GLonLat(LON_A, LAT_ROAD, "13101");
		GLonLat office = new GLonLat(LON_B, LAT_ROAD, "13101");
		person.getActivities().add(new Activity(home, 0L, 8L * 3600L, EPurpose.HOME));
		person.getActivities().add(new Activity(office, 8L * 3600L, 12L * 3600L, EPurpose.OFFICE));
		person.getActivities().add(new Activity(office, 12L * 3600L, 13L * 3600L, EPurpose.EATING));
		person.getActivities().add(new Activity(home, 18L * 3600L, 24L * 3600L, EPurpose.HOME));

		gen.new TripTask(0, Collections.singletonList(person)).process(person);

		assertEquals(GOLDEN_VALID, dump(person));
	}

	// The zero-distance leg's point uses next.getStartTime() (seconds) as ms: pre-existing, kept.
	private static final String GOLDEN_VALID = ""
			+ "T 1.0 WALK WALK OFFICE dep=28512 arr=28800 139.7,35.68 -> 139.706,35.68\n"
			+ "T 2.0 NOT_DEFINED NOT_DEFINED EATING dep=43200 arr=43200 139.706,35.68 -> 139.706,35.68\n"
			+ "T 3.0 WALK WALK HOME dep=64512 arr=64800 139.706,35.68 -> 139.7,35.68\n"
			+ "P 1 139.7,35.68 1601506512000 WALK OFFICE null\n"
			+ "P 1 139.703,35.68 1601506656000 WALK OFFICE L1\n"
			+ "P 1 139.706,35.68 1601506800000 WALK OFFICE L2\n"
			+ "P 2 139.706,35.68 1601478043200 NOT_DEFINED EATING null\n"
			+ "P 3 139.706,35.68 1601542512000 WALK HOME null\n"
			+ "P 3 139.703,35.68 1601542655999 WALK HOME L2\n"
			+ "P 3 139.7,35.68 1601542800000 WALK HOME L1\n";

	/** Offline generator whose random draws come from a script; draws past its end are 1.0 (no car). */
	private static TripGenerator_WebAPI_refactor scriptedGenerator(Network drm, List<Double> draws, int[] calls) throws Exception {
		return new TripGenerator_WebAPI_refactor(null, drm, new Network(), null, false) {
			@Override
			protected double getRandom() {
				int i = calls[0]++;
				return i < draws.size() ? draws.get(i) : 1.0;
			}
		};
	}

	@Test
	public void carAvailabilityIsDrawnPerLegInTheSameOrderAsBefore() throws Exception {
		// Recorded at af998a4, before the evaluate/decide/build split, with every mode-choice
		// switch off. Links 600 m long (1.2 km of road, 540 m straight line, so no WebAPI query):
		// the car (about 242 yen) beats walking (about 362) whenever the draw grants it. The draws
		// are taken per routed leg, in leg order, and not for the zero-distance leg: draw 0.0
		// grants the car out, draw 1.0 refuses it home, and only two draws are made.
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = scriptedGenerator(roadLine(600), java.util.Arrays.asList(0.0, 1.0), calls);
		Person person = new Person(null, 9L, 40, EGender.MALE, ELabor.WORKER); // no car, no bike
		GLonLat home = new GLonLat(LON_A, LAT_ROAD, "13101");
		GLonLat office = new GLonLat(LON_B, LAT_ROAD, "13101");
		person.getActivities().add(new Activity(home, 0L, 8L * 3600L, EPurpose.HOME));
		person.getActivities().add(new Activity(office, 8L * 3600L, 12L * 3600L, EPurpose.OFFICE));
		person.getActivities().add(new Activity(office, 12L * 3600L, 13L * 3600L, EPurpose.EATING));
		person.getActivities().add(new Activity(home, 18L * 3600L, 24L * 3600L, EPurpose.HOME));

		gen.new TripTask(0, Collections.singletonList(person)).process(person);

		assertEquals(2, calls[0], "one draw per routed leg");
		assertEquals(GOLDEN_CAR_DRAWS, dump(person));
	}

	@Test
	public void votScalingWithEveryFactorAtOneGivesTheSameOutputAsAllOff() throws Exception {
		// vot.scaling on with no factor set, an empty target list with surcharges set, and the
		// cost log on: every cost equals today's, so the full dump equals the all-off golden.
		TripGenerator_WebAPI_refactor.prop.setProperty("vot.scaling", "true");
		TripGenerator_WebAPI_refactor.prop.setProperty("car.extraCost.parking", "1000");
		TripGenerator_WebAPI_refactor.prop.setProperty("car.extraCost.delayPerTrip", "1000");
		TripGenerator_WebAPI_refactor.prop.setProperty("debug.costLog", "true");
		int[] calls = {0};
		TripGenerator_WebAPI_refactor gen = scriptedGenerator(roadLine(600), java.util.Arrays.asList(0.0, 1.0), calls);
		Person person = new Person(null, 9L, 40, EGender.MALE, ELabor.WORKER);
		GLonLat home = new GLonLat(LON_A, LAT_ROAD, "13101");
		GLonLat office = new GLonLat(LON_B, LAT_ROAD, "13101");
		person.getActivities().add(new Activity(home, 0L, 8L * 3600L, EPurpose.HOME));
		person.getActivities().add(new Activity(office, 8L * 3600L, 12L * 3600L, EPurpose.OFFICE));
		person.getActivities().add(new Activity(office, 12L * 3600L, 13L * 3600L, EPurpose.EATING));
		person.getActivities().add(new Activity(home, 18L * 3600L, 24L * 3600L, EPurpose.HOME));

		gen.new TripTask(0, Collections.singletonList(person)).process(person);

		assertEquals(2, calls[0]);
		assertEquals(GOLDEN_CAR_DRAWS, dump(person));
	}

	// Trip mode leaves the car at the office and walks home: the stranded car tour mode prevents.
	private static final String GOLDEN_CAR_DRAWS = ""
			+ "T 1.0 CAR CAR OFFICE dep=28692 arr=28800 139.7,35.68 -> 139.706,35.68\n"
			+ "T 2.0 NOT_DEFINED NOT_DEFINED EATING dep=43200 arr=43200 139.706,35.68 -> 139.706,35.68\n"
			+ "T 3.0 WALK WALK HOME dep=64152 arr=64800 139.706,35.68 -> 139.7,35.68\n"
			+ "P 1 139.7,35.68 1601506692000 CAR OFFICE null\n"
			+ "P 1 139.703,35.68 1601506746000 CAR OFFICE L1\n"
			+ "P 1 139.706,35.68 1601506800000 CAR OFFICE L2\n"
			+ "P 2 139.706,35.68 1601478043200 NOT_DEFINED EATING null\n"
			+ "P 3 139.706,35.68 1601542152000 WALK HOME null\n"
			+ "P 3 139.703,35.68 1601542475999 WALK HOME L2\n"
			+ "P 3 139.7,35.68 1601542800000 WALK HOME L1\n";

	@Test
	public void aLegWithANonFiniteCoordinateMakesNoRouteRequestAndTakesTheNoRoutePath() throws Exception {
		double[][] bad = {
				{LON_A, LAT_ROAD, Double.POSITIVE_INFINITY, LAT_ROAD},          // destination lon +Inf: distance +Inf, so BASE routed it
				{Double.NaN, LAT_ROAD, LON_B, LAT_ROAD},                       // origin lon NaN: distance NaN, BASE wrote a stay point
				{LON_A, Double.NEGATIVE_INFINITY, LON_B, LAT_ROAD},             // origin lat -Inf
				{LON_A, LAT_ROAD, LON_B, Double.NaN}};                          // destination lat NaN
		for (double[] c : bad) {
			// min.transit.distance 0: a finite leg of any length would query the WebAPI, and the
			// generator has no session, so a request would throw.
			TripGenerator_WebAPI_refactor.prop.setProperty("min.transit.distance", "0");
			TripGenerator_WebAPI_refactor gen = generator(roadLine(), new Network());
			Person person = new Person(null, 8L, 40, EGender.MALE, ELabor.WORKER);
			long start = 8L * 3600L;
			person.getActivities().add(new Activity(new GLonLat(c[0], c[1], "13101"), 0L, start, EPurpose.HOME));
			person.getActivities().add(new Activity(new GLonLat(c[2], c[3], "13101"), start, 9L * 3600L, EPurpose.OFFICE));
			TripGenerator_WebAPI_refactor.TripTask task = gen.new TripTask(0, Collections.singletonList(person));
			CountingDijkstra routing = new CountingDijkstra();
			task.routing = routing;
			String which = java.util.Arrays.toString(c);

			task.process(person);

			assertEquals(0, routing.calls, "no road-route request for " + which);
			assertEquals(1, gen.nonFiniteCoordinateSkips(), "the skip is counted for " + which);
			assertEquals(1, person.listTrips().size(), "the person keeps the leg: " + which);
			Trip trip = person.listTrips().get(0);
			assertEquals(ETransport.NOT_DEFINED, trip.getTransport(), "no-route leg for " + which);
			assertEquals(start, trip.getDepTime());
			assertEquals(start, trip.getArrTime());
			// The no-route path writes two points at the origin, at the activity start and 300 ms later.
			List<SPoint> pts = person.getTrajectory();
			assertEquals(2, pts.size(), "two no-route points for " + which);
			assertEquals(trip.getTripId(), pts.get(0).getTripId());
			assertEquals(ETransport.NOT_DEFINED, pts.get(0).getTransport());
		}
	}
}
