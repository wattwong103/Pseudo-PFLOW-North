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
}
