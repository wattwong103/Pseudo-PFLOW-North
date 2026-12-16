package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import pseudo.acs.ActivityHandoffAccessor;
import pseudo.acs.ActivityHandoffAccessor.ActivityRow;
import pseudo.acs.ActivityHandoffAccessor.PersonDayInput;
import pseudo.acs.EducationAccessor;
import pseudo.acs.HolydayAccessor;
import pseudo.acs.LaborAccessor;
import pseudo.acs.ModeAccessor;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.core.BusStops;
import pseudo.core.PointFormat;
import pseudo.core.RailNetwork;
import pseudo.core.RoadNetworks;
import pseudo.core.RoadRouteIndex;
import pseudo.core.RunFolder;
import pseudo.pre.PersonFactsGenerator;
import pseudo.pre.PopulationGenerator;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;
import pseudo.res.ETransport;
import pseudo.res.Speed;

public class RoadTimeTest {

	private static final Path FIXTURE_ROOT = Paths.get("src", "test", "resources", "fixture_v33");
	private static final Path FIXTURE_CENSUS = FIXTURE_ROOT.resolve("census");
	private static final Path FIXTURE_PROC = FIXTURE_ROOT.resolve("processing");

	private static String drmRow(String gid, String src, String tgt, int length,
			double x0, double y0, double x1, double y1) {
		return drmRow(gid, src, tgt, length, 1, x0, y0, x1, y1);
	}

	/** {@code regcd} 1 is two-way; 4 is one-way from src to tgt (DrmLink.ROAD_ONEWAY). */
	private static String drmRow(String gid, String src, String tgt, int length, int regcd,
			double x0, double y0, double x1, double y1) {
		return String.format(
				"%s\t%s\t%s\t%d\t2\t2\t%d\t4\t0\t0\t0\t0\tLINESTRING (%.7f %.7f, %.7f %.7f)\n",
				gid, src, tgt, length, regcd, x0, y0, x1, y1);
	}

	private static Path writeModeTable(
			Path file, double walk, double bike, double driver, double passenger, double motorbike)
			throws IOException {
		double carTot = driver + passenger + motorbike;
		StringBuilder sb = new StringBuilder(
				"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n");
		for (int c : new int[]{1, 2}) {
			for (int g : new int[]{1, 2}) {
				for (int a = 1; a <= 4; a++) {
					for (int d = 2; d <= 13; d++) {
						for (int p : new int[]{1, 2, 5}) {
							sb.append(String.format(
									"1,%d,%d,%d,%d,%d,0,0,0,0,0,0,0,%.6f,0,%.6f,%.6f,%.6f,%.6f,%.6f\n",
									c, g, a, d, p, carTot, driver, passenger, motorbike, bike, walk));
						}
					}
				}
			}
		}
		Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
		return file;
	}

	private static Properties baseProps(Path runDir, boolean roadTime) {
		Properties p = new Properties();
		p.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		p.setProperty("run.number", "1");
		p.setProperty("numThreads", "1");
		p.setProperty("max.walk.distance", "3000");
		p.setProperty("max.bicycle.distance", "15000");
		p.setProperty("max.motorbike.distance", "30000");
		p.setProperty("max.station.search.distance", "5000");
		p.setProperty("max.busstop.search.distance", "500.0");
		p.setProperty("driving.age", "18");
		p.setProperty("motorbike.age", "16");
		p.setProperty("cycling.age", "6");
		p.setProperty("train.service.start", "18000");
		p.setProperty("speed.bus", "11.0");
		p.setProperty("max.time", "108000");
		p.setProperty("min.stay", "0");
		p.setProperty("road.time", Boolean.toString(roadTime));
		p.setProperty("road.search.distance", "3000.0");
		return p;
	}

	private static Country singleCityCountry() {
		Country country = new Country();
		new City(country, "13101", EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));
		return country;
	}

	@Test
	public void route_m_includes_both_stretches_to_the_network(@TempDir Path tmp) throws IOException {
		// Hand-made two-prefecture road files meeting at border node N2:
		//   drm_13.tsv: N1 (139.7400, 35.6800) --(1200 m)--> N2 (139.7500, 35.6800)
		//   drm_11.tsv: N2 (139.7500, 35.6800) --(1500 m)--> N3 (139.7600, 35.6800)
		// Origin O (139.7390, 35.6800) snaps to N1; Dest D (139.7615, 35.6800) snaps to N3.
		Path netDir = tmp.resolve("network");
		Files.createDirectories(netDir);
		Files.writeString(netDir.resolve("drm_13.tsv"),
				drmRow("L1", "N1", "N2", 1200, 139.7400000, 35.6800000, 139.7500000, 35.6800000),
				StandardCharsets.UTF_8);
		Files.writeString(netDir.resolve("drm_11.tsv"),
				drmRow("L2", "N2", "N3", 1500, 139.7500000, 35.6800000, 139.7600000, 35.6800000),
				StandardCharsets.UTF_8);

		RoadRouteIndex road = RoadRouteIndex.of(RoadNetworks.load(netDir, List.of("13", "11")));

		Path runDir = tmp.resolve("run_both_stretches");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = baseProps(runDir, true);
		RunFolder rf = RunFolder.open(p);

		Country country = singleCityCountry();
		ModeAccessor driverOnly = new ModeAccessor(
				writeModeTable(tmp.resolve("driver.csv"), 0, 0, 1.0, 0, 0).toString());

		double oLon = 139.7390000, oLat = 35.6800000;
		double dLon = 139.7615000, dLat = 35.6800000;
		long pid = 13101000000101L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", oLon, oLat, 16, 1, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 1, 0,
						"work", dLon, dLat, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, oLon, oLat, "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, dLon, dLat, "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, oLon, oLat, "home", 0)))));

		TripGenerator gen = new TripGenerator(
				country, driverOnly, p, BusStops.of(List.of()), RailNetwork.of(new Network(true, false)), road);
		TripGenerator.generatePlain(rf, p, 1L, country, driverOnly, -1, gen);

		double stretch1 = DistanceUtils.distance(oLon, oLat, 139.7400000, 35.6800000);
		double stretch2 = DistanceUtils.distance(139.7600000, 35.6800000, dLon, dLat);
		double expectedRouteM = stretch1 + 1200.0 + 1500.0 + stretch2;

		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(3, trips.size());
		for (int i = 1; i <= 2; i++) {
			String[] cols = trips.get(i).split(",", -1);
			assertEquals(PointFormat.metres(expectedRouteM), cols[9]);
		}
	}

	@Test
	public void two_points_on_one_node_get_the_two_stretches_not_zero(@TempDir Path tmp) throws IOException {
		// Single road link N1 (139.7400, 35.6800) -- N2 (139.7800, 35.6800).
		// Both origin (139.7385, 35.6800) and dest (139.7412, 35.6800) snap to N1!
		// route_m MUST equal stretch(origin, N1) + stretch(N1, dest), never 0.0.
		Path netDir = tmp.resolve("network_same_node");
		Files.createDirectories(netDir);
		Files.writeString(netDir.resolve("drm_13.tsv"),
				drmRow("L1", "N1", "N2", 4000, 139.7400000, 35.6800000, 139.7800000, 35.6800000),
				StandardCharsets.UTF_8);
		RoadRouteIndex road = RoadRouteIndex.of(RoadNetworks.load(netDir, List.of("13")));

		Path runDir = tmp.resolve("run_same_node");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = baseProps(runDir, true);
		RunFolder rf = RunFolder.open(p);

		Country country = singleCityCountry();
		ModeAccessor walkOnly = new ModeAccessor(
				writeModeTable(tmp.resolve("walk.csv"), 1.0, 0, 0, 0, 0).toString());

		double oLon = 139.7385000, oLat = 35.6800000;
		double dLon = 139.7412000, dLat = 35.6800000;
		long pid = 13101000000101L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", oLon, oLat, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", dLon, dLat, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, oLon, oLat, "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, dLon, dLat, "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, oLon, oLat, "home", 0)))));

		TripGenerator gen = new TripGenerator(
				country, walkOnly, p, BusStops.of(List.of()), RailNetwork.of(new Network(true, false)), road);
		TripGenerator.generatePlain(rf, p, 1L, country, walkOnly, -1, gen);

		double expected = DistanceUtils.distance(oLon, oLat, 139.7400000, 35.6800000)
				+ DistanceUtils.distance(139.7400000, 35.6800000, dLon, dLat);
		double straight = DistanceUtils.distance(oLon, oLat, dLon, dLat);
		assertTrue(expected > 200.0);

		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		String[] cols = trips.get(1).split(",", -1);
		double actualRouteM = Double.parseDouble(cols[9]);
		assertEquals(Double.parseDouble(PointFormat.metres(expected)), actualRouteM, 1e-6);
		assertTrue(actualRouteM >= Double.parseDouble(PointFormat.metres(straight)) - 0.1);
	}

	@Test
	public void route_m_is_never_below_straight_m_on_the_fixture(@TempDir Path tmp)
			throws IOException, FactoryException {
		// Full fixture_v33 run with road.time=true on 1 thread and 8 threads:
		//   1) Every non-fallback road trip (mode 1, 2, 3) has route_m filled and route_m >= straight_m.
		//   2) Every transit trip (mode 4, 5) and fallback trip (fallback == 1) has empty route_m.
		//   3) 1-thread and 8-thread outputs are byte-identical.
		RunFolder rf1 = runFixture(tmp, "fixture_road_t1", true, 1);
		RunFolder rf8 = runFixture(tmp, "fixture_road_t8", true, 8);

		int roadTripsChecked = 0;
		for (String gcode : new String[]{"13101", "13102"}) {
			for (String table : new String[]{"days", "stays", "trips", "legs"}) {
				String rel = table + "/13/" + table + "_" + gcode + ".csv";
				assertArrayEquals(
						Files.readAllBytes(rf1.plainTablesDir(1L).resolve(rel)),
						Files.readAllBytes(rf8.plainTablesDir(1L).resolve(rel)),
						"1-thread and 8-thread outputs must match byte-for-byte on " + rel);
			}
			List<String> trips = Files.readAllLines(
					rf1.plainTablesDir(1L).resolve("trips/13/trips_" + gcode + ".csv"),
					StandardCharsets.UTF_8);
			for (int i = 1; i < trips.size(); i++) {
				String[] t = trips.get(i).split(",", -1);
				int mode = Integer.parseInt(t[6]);
				double straightM = Double.parseDouble(t[8]);
				String routeCell = t[9];
				int fallback = Integer.parseInt(t[10]);

				if (fallback == 1 || mode == 4 || mode == 5 || mode == 7) {
					assertEquals("", routeCell, "Expected empty route_m on transit/fallback row: " + trips.get(i));
				} else {
					assertFalse(routeCell.isEmpty(), "Expected filled route_m on road trip: " + trips.get(i));
					double routeM = Double.parseDouble(routeCell);
					assertTrue(routeM + 0.1 >= straightM,
							"Expected route_m " + routeM + " >= straight_m " + straightM + " on row: " + trips.get(i));
					roadTripsChecked++;
				}
			}
		}
		assertTrue(roadTripsChecked > 10, "Expected at least 10 road trips on fixture, got " + roadTripsChecked);
	}

	@Test
	public void a_point_far_from_any_node_keeps_straight_line_timing_and_an_empty_route_m(@TempDir Path tmp)
			throws IOException {
		// Road link at (139.7000, 35.6500)..(139.7050, 35.6500); dest at (139.7600, 35.6900) (> 6.5 km away > 3000 m).
		Path netDir = tmp.resolve("network_far");
		Files.createDirectories(netDir);
		Files.writeString(netDir.resolve("drm_13.tsv"),
				drmRow("L1", "N1", "N2", 500, 139.7000000, 35.6500000, 139.7050000, 35.6500000),
				StandardCharsets.UTF_8);
		RoadRouteIndex road = RoadRouteIndex.of(RoadNetworks.load(netDir, List.of("13")));

		Path runDir = tmp.resolve("run_far_node");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = baseProps(runDir, true);
		RunFolder rf = RunFolder.open(p);

		Country country = singleCityCountry();
		ModeAccessor driverOnly = new ModeAccessor(
				writeModeTable(tmp.resolve("driver_far.csv"), 0, 0, 1.0, 0, 0).toString());

		double oLon = 139.7005000, oLat = 35.6500000;
		double dLon = 139.7600000, dLat = 35.6900000;
		long pid = 13101000000101L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", oLon, oLat, 16, 1, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 1, 0,
						"work", dLon, dLat, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, oLon, oLat, "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, dLon, dLat, "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, oLon, oLat, "home", 0)))));

		TripGenerator gen = new TripGenerator(
				country, driverOnly, p, BusStops.of(List.of()), RailNetwork.of(new Network(true, false)), road);
		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, driverOnly, -1, gen);

		assertEquals(2L, res.failureCounts().noteCount("13101", "road_beyond_snap"));
		assertEquals(0L, res.failureCounts().noteCount("13101", "road_island"));
		assertEquals(0L, res.failureCounts().noteCount("13101", "road_no_route"));

		double straight = DistanceUtils.distance(oLon, oLat, dLon, dLat);
		long expectedDur = (long) (straight / Speed.get(ETransport.CAR, p));

		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		for (int i = 1; i <= 2; i++) {
			String[] cols = trips.get(i).split(",", -1);
			assertEquals("", cols[9], "route_m must remain empty when no road route is found");
			long dur = Long.parseLong(cols[5]) - Long.parseLong(cols[4]);
			assertEquals(expectedDur, dur);
		}
	}

	@Test
	public void an_end_snapped_to_a_road_island_is_counted_apart_from_no_route(@TempDir Path tmp)
			throws IOException {
		// Main link N1 (139.7000, 35.6500) -- N2 (139.7050, 35.6500); island link N3 (139.7300, 35.6500) --
		// N4 (139.7350, 35.6500), joined to nothing. Home snaps to N1 and work to N3 (both within 3000 m).
		Path netDir = tmp.resolve("network_island");
		Files.createDirectories(netDir);
		Files.writeString(netDir.resolve("drm_13.tsv"),
				drmRow("L1", "N1", "N2", 500, 139.7000000, 35.6500000, 139.7050000, 35.6500000)
						+ drmRow("L2", "N3", "N4", 500, 139.7300000, 35.6500000, 139.7350000, 35.6500000),
				StandardCharsets.UTF_8);
		RoadRouteIndex road = RoadRouteIndex.of(RoadNetworks.load(netDir, List.of("13")));

		RoundTrip rt = runDriverRoundTrip(tmp, "island", road,
				139.7005000, 35.6500000, 139.7305000, 35.6500000);

		assertEquals(2L, rt.res.failureCounts().noteCount("13101", "road_island"));
		assertEquals(0L, rt.res.failureCounts().noteCount("13101", "road_beyond_snap"));
		assertEquals(0L, rt.res.failureCounts().noteCount("13101", "road_no_route"));
		assertEquals(3, rt.trips.size());
		for (int i = 1; i <= 2; i++) {
			assertEquals("", rt.trips.get(i).split(",", -1)[9], "route_m must stay empty on an island trip");
		}
	}

	@Test
	public void a_one_way_link_without_a_way_back_is_counted_as_no_route(@TempDir Path tmp) throws IOException {
		// One-way link N1 (139.7400, 35.6800) -> N2 (139.7600, 35.6800), 2400 m: the way out is routed,
		// the way back (same road piece, no directed path) keeps straight-line timing under road_no_route.
		Path netDir = tmp.resolve("network_one_way");
		Files.createDirectories(netDir);
		Files.writeString(netDir.resolve("drm_13.tsv"),
				drmRow("L1", "N1", "N2", 2400, 4, 139.7400000, 35.6800000, 139.7600000, 35.6800000),
				StandardCharsets.UTF_8);
		RoadRouteIndex road = RoadRouteIndex.of(RoadNetworks.load(netDir, List.of("13")));

		RoundTrip rt = runDriverRoundTrip(tmp, "one_way", road,
				139.7400000, 35.6800000, 139.7600000, 35.6800000);

		assertEquals(1L, rt.res.failureCounts().noteCount("13101", "road_no_route"));
		assertEquals(0L, rt.res.failureCounts().noteCount("13101", "road_island"));
		assertEquals(0L, rt.res.failureCounts().noteCount("13101", "road_beyond_snap"));
		assertEquals(3, rt.trips.size());
		assertEquals("2400.0", rt.trips.get(1).split(",", -1)[9]);
		assertEquals("", rt.trips.get(2).split(",", -1)[9]);
	}

	private static final class RoundTrip {
		final TripGenerator.PlainRunResult res;
		final List<String> trips;

		RoundTrip(TripGenerator.PlainRunResult res, List<String> trips) {
			this.res = res;
			this.trips = trips;
		}
	}

	/** One driver, home -> work -> home, on a driver-only mode table, timed on {@code road}. */
	private static RoundTrip runDriverRoundTrip(Path tmp, String tag, RoadRouteIndex road,
			double oLon, double oLat, double dLon, double dLat) throws IOException {
		Path runDir = tmp.resolve("run_" + tag);
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = baseProps(runDir, true);
		RunFolder rf = RunFolder.open(p);

		Country country = singleCityCountry();
		ModeAccessor driverOnly = new ModeAccessor(
				writeModeTable(tmp.resolve("driver_" + tag + ".csv"), 0, 0, 1.0, 0, 0).toString());
		long pid = 13101000000101L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", oLon, oLat, 16, 1, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 1, 0,
						"work", dLon, dLat, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, oLon, oLat, "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, dLon, dLat, "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, oLon, oLat, "home", 0)))));

		TripGenerator gen = new TripGenerator(
				country, driverOnly, p, BusStops.of(List.of()), RailNetwork.of(new Network(true, false)), road);
		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, driverOnly, -1, gen);
		return new RoundTrip(res, Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv")));
	}

	@Test
	public void travel_time_is_route_length_over_the_plain_speed(@TempDir Path tmp) throws IOException {
		// Exact endpoints ON road nodes N1 (139.7400, 35.6800) and N2 (139.7600, 35.6800) with bent link length 2400 m.
		// Verify WALK (4.8 km/h), BICYCLE (15.0 km/h), and CAR (20.0 km/h) each time by 2400.0 / Speed.get(mode, prop).
		Path netDir = tmp.resolve("network_speed");
		Files.createDirectories(netDir);
		Files.writeString(netDir.resolve("drm_13.tsv"),
				drmRow("L1", "N1", "N2", 2400, 139.7400000, 35.6800000, 139.7600000, 35.6800000),
				StandardCharsets.UTF_8);
		RoadRouteIndex road = RoadRouteIndex.of(RoadNetworks.load(netDir, List.of("13")));

		Object[][] cases = new Object[][]{
				{"walk", ETransport.WALK, new double[]{1.0, 0.0, 0.0}},
				{"bike", ETransport.BICYCLE, new double[]{0.0, 1.0, 0.0}},
				{"car", ETransport.CAR, new double[]{0.0, 0.0, 1.0}},
		};
		for (Object[] c : cases) {
			String tag = (String) c[0];
			ETransport transport = (ETransport) c[1];
			double[] weights = (double[]) c[2];

			Path runDir = tmp.resolve("run_speed_" + tag);
			Files.createDirectories(runDir);
			Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
			Properties p = baseProps(runDir, true);
			RunFolder rf = RunFolder.open(p);

			Country country = singleCityCountry();
			ModeAccessor modes = new ModeAccessor(
					writeModeTable(tmp.resolve("modes_" + tag + ".csv"),
							weights[0], weights[1], weights[2], 0, 0).toString());

			long pid = 13101000000101L;
			PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
					new HouseholdRow("13101_1", "13101", 139.7400000, 35.6800000, 16, 1, 1)));
			PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
					new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 1, 1,
							"work", 139.7600000, 35.6800000, "13101", 1.0)));
			ActivityHandoffAccessor.write(
					rf.activitiesFile(1L, "13101"),
					rf.daysInFile(1L, "13101"),
					List.of(new PersonDayInput(pid, 21, 0, List.of(
							new ActivityRow(pid, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
							new ActivityRow(pid, 2, 32400L, 2, 139.7600000, 35.6800000, "work", 0),
							new ActivityRow(pid, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)))));

			TripGenerator gen = new TripGenerator(
					country, modes, p, BusStops.of(List.of()), RailNetwork.of(new Network(true, false)), road);
			TripGenerator.generatePlain(rf, p, 1L, country, modes, -1, gen);

			long expectedDur = (long) (2400.0 / Speed.get(transport, p));
			List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
			for (int i = 1; i <= 2; i++) {
				String[] cols = trips.get(i).split(",", -1);
				assertEquals("2400.0", cols[9]);
				assertEquals(expectedDur, Long.parseLong(cols[5]) - Long.parseLong(cols[4]),
						"Mismatch on mode " + tag + " trip " + i);
			}
		}
	}

	@Test
	public void the_walking_cap_still_uses_the_straight_line(@TempDir Path tmp) throws IOException {
		// Origin (139.7200, 35.6800), Dest1 (139.7500, 35.6800) -> straight_m ~ 2716 m (<= 3000 m cap),
		// but road link has detour length 4200 m (> 3000 m) -> WALK MUST STAY OPEN and time on 4200 m!
		// Dest2 (139.7600, 35.6800) -> straight_m ~ 3622 m (> 3000 m cap) -> WALK MUST BE CLOSED!
		Path netDir = tmp.resolve("network_walk_cap");
		Files.createDirectories(netDir);
		Files.writeString(netDir.resolve("drm_13.tsv"),
				drmRow("L1", "N1", "N2", 4200, 139.7200000, 35.6800000, 139.7500000, 35.6800000)
						+ drmRow("L2", "N1", "N3", 4500, 139.7200000, 35.6800000, 139.7600000, 35.6800000),
				StandardCharsets.UTF_8);
		RoadRouteIndex road = RoadRouteIndex.of(RoadNetworks.load(netDir, List.of("13")));

		Path runDir = tmp.resolve("run_walk_cap");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = baseProps(runDir, true);
		RunFolder rf = RunFolder.open(p);

		Country country = singleCityCountry();
		ModeAccessor walkOnly = new ModeAccessor(
				writeModeTable(tmp.resolve("walk_cap.csv"), 1.0, 0, 0, 0, 0).toString());

		long pidOk = 13101000000101L;
		long pidTooFar = 13101000000201L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.7200000, 35.6800000, 16, 1, 0),
				new HouseholdRow("13101_2", "13101", 139.7200000, 35.6800000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pidOk, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7500000, 35.6800000, "13101", 1.0),
				new PersonRow(pidTooFar, "13101_2", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7600000, 35.6800000, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(
						new PersonDayInput(pidOk, 21, 0, List.of(
								new ActivityRow(pidOk, 1, 0L, 1, 139.7200000, 35.6800000, "home", 0),
								new ActivityRow(pidOk, 2, 32400L, 2, 139.7500000, 35.6800000, "work", 0),
								new ActivityRow(pidOk, 3, 64800L, 1, 139.7200000, 35.6800000, "home", 0))),
						new PersonDayInput(pidTooFar, 21, 0, List.of(
								new ActivityRow(pidTooFar, 1, 0L, 1, 139.7200000, 35.6800000, "home", 0),
								new ActivityRow(pidTooFar, 2, 32400L, 2, 139.7600000, 35.6800000, "work", 0),
								new ActivityRow(pidTooFar, 3, 64800L, 1, 139.7200000, 35.6800000, "home", 0)))));

		TripGenerator gen = new TripGenerator(
				country, walkOnly, p, BusStops.of(List.of()), RailNetwork.of(new Network(true, false)), road);
		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, walkOnly, -1, gen);

		// pidTooFar's outbound walk > 3000 m straight-line was dropped as no_usable_mode
		assertEquals(1L, res.failureCounts().failureCount("13101", "no_usable_mode"));

		// pidOk walked both trips with route_m = 4200.0 (> 3000 m!) because straight_m <= 3000 m
		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(3, trips.size());
		String[] t1 = trips.get(1).split(",", -1);
		assertEquals(Long.toString(pidOk), t1[0]);
		assertEquals("1", t1[6]);
		assertEquals("4200.0", t1[9]);
		assertEquals((long) (4200.0 / Speed.get(ETransport.WALK, p)),
				Long.parseLong(t1[5]) - Long.parseLong(t1[4]));
	}

	@Test
	public void with_road_time_off_route_m_is_empty_and_the_run_facts_say_false(@TempDir Path tmp)
			throws IOException, FactoryException {
		// Default (road.time unset -> false from config.properties / default false): every route_m is empty.
		RunFolder rfOff = runFixture(tmp, "fixture_road_off", false, 2);
		int totalTrips = 0;
		for (String gcode : new String[]{"13101", "13102"}) {
			List<String> trips = Files.readAllLines(
					rfOff.plainTablesDir(1L).resolve("trips/13/trips_" + gcode + ".csv"),
					StandardCharsets.UTF_8);
			for (int i = 1; i < trips.size(); i++) {
				String[] t = trips.get(i).split(",", -1);
				assertEquals("", t[9], "Expected empty route_m when road.time=false: " + trips.get(i));
				totalTrips++;
			}
		}
		assertTrue(totalTrips > 20);

		// Verify bundled config.properties defaults road.time=false
		Properties bundled = new Properties();
		try (java.io.InputStream in = Files.newInputStream(
				Paths.get("src", "main", "resources", "config.properties"))) {
			bundled.load(in);
		}
		assertEquals("false", bundled.getProperty("road.time"));
		assertFalse(RoadRouteIndex.resolveRoadTimeEnabled(bundled));

		// Malformed road.time value stops the run loudly
		Properties bad = baseProps(tmp.resolve("bad_bool"), false);
		bad.setProperty("road.time", "not_a_boolean");
		assertThrows(IllegalArgumentException.class, () -> RoadRouteIndex.resolveRoadTimeEnabled(bad));
	}

	private static RunFolder runFixture(Path tmp, String dirName, boolean roadTime, int numThreads)
			throws IOException, FactoryException {
		Path runDir = tmp.resolve(dirName);
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);

		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		prop.setProperty("v33.census.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		prop.setProperty("legacy.stat.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		prop.setProperty("inputDir", FIXTURE_PROC.toAbsolutePath().toString() + "/");
		prop.setProperty("population.seed", "1");
		prop.setProperty("sampling.fraction", "0.5");
		prop.setProperty("car.13", "0.220");
		prop.setProperty("bike.13", "0.194");
		prop.setProperty("school.max.distance", "5000");
		prop.setProperty("pref.13", "markov/fixture");
		prop.setProperty("student1.includes.high_school.markov/fixture", "false");
		prop.setProperty("run.number", "1");
		prop.setProperty("numThreads", Integer.toString(numThreads));
		prop.setProperty("max.walk.distance", "3000");
		prop.setProperty("max.bicycle.distance", "15000");
		prop.setProperty("max.motorbike.distance", "30000");
		prop.setProperty("max.station.search.distance", "5000");
		prop.setProperty("max.busstop.search.distance", "500.0");
		prop.setProperty("driving.age", "18");
		prop.setProperty("motorbike.age", "16");
		prop.setProperty("cycling.age", "6");
		prop.setProperty("train.service.start", "18000");
		prop.setProperty("speed.bus", "11.0");
		prop.setProperty("max.time", "108000");
		prop.setProperty("min.stay", "0");
		prop.setProperty("road.prefs.13", "11,12,13,14");
		if (roadTime) {
			prop.setProperty("road.time", "true");
		}

		RunFolder rf = RunFolder.open(prop);
		LaborAccessor labor = new LaborAccessor(FIXTURE_CENSUS.resolve("pre_labor_rate.csv").toString());
		EducationAccessor edu = new EducationAccessor(FIXTURE_CENSUS.resolve("pre_enrollment_rate.csv").toString());
		PopulationGenerator.generate(FIXTURE_CENSUS.resolve("kajiwara"), rf, 1L, labor, edu);

		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, prop, 1L, 0.5, ref);

		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		ActivityGenerator.generate(rf, prop, 1L, holyday, ref, FIXTURE_PROC, -1);
		TripGenerator.generatePlain(rf, prop, 1L);
		return rf;
	}
}
