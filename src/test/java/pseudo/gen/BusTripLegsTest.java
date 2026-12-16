package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiFunction;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
import pseudo.acs.ActivityHandoffAccessor;
import pseudo.acs.ActivityHandoffAccessor.ActivityRow;
import pseudo.acs.ActivityHandoffAccessor.PersonDayInput;
import pseudo.acs.ModeAccessor;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.core.BusStops;
import pseudo.core.PointFormat;
import pseudo.core.RailNetwork;
import pseudo.core.RunFolder;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;
import pseudo.res.ETransport;
import pseudo.res.GLonLat;
import pseudo.res.Speed;

public class BusTripLegsTest {

	private static Path writeModeTable(Path file, double walk, double bus, double driver) throws IOException {
		double carTot = bus + driver;
		StringBuilder sb = new StringBuilder(
				"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n");
		for (int c : new int[]{1, 2}) {
			for (int g : new int[]{1, 2}) {
				for (int a = 1; a <= 4; a++) {
					for (int d = 2; d <= 13; d++) {
						for (int p : new int[]{1, 2, 5}) {
							sb.append(String.format(
									"1,%d,%d,%d,%d,%d,0,0,0,0,0,0,0,%.6f,%.6f,%.6f,0,0,0,%.6f\n",
									c, g, a, d, p, carTot, bus, driver, walk));
						}
					}
				}
			}
		}
		Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
		return file;
	}

	private static Properties props(Path runDir) {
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
		return p;
	}

	private static Country singleCityCountry() {
		Country country = new Country();
		new City(country, "13101", EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));
		return country;
	}

	@Test
	public void no_stop_within_reach_closes_bus(@TempDir Path tmp) throws IOException {
		// Bus-only mode table: origin has a stop at 100 m, destination at (139.7600, 35.6800) has NO stop within 500 m
		// (closest stop at destination side is at 139.7680, ~725 m away).
		// Outbound non-home trip has empty menu -> dropped under no_usable_mode.
		Path runDir = tmp.resolve("run_no_stop");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = props(runDir);
		RunFolder rf = RunFolder.open(p);

		Country country = singleCityCountry();
		ModeAccessor busOnly = new ModeAccessor(writeModeTable(tmp.resolve("bus_only.csv"), 0.0, 1.0, 0.0).toString());
		BusStops stops = BusStops.of(List.of(
				new GLonLat(139.7405000, 35.6800000, "13101"),
				new GLonLat(139.7680000, 35.6800000, "13101")));
		RailNetwork emptyRail = RailNetwork.of(new Network(true, false));

		long pid = 13101000000101L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.7400000, 35.6800000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7600000, 35.6800000, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, 139.7600000, 35.6800000, "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator gen = new TripGenerator(country, busOnly, p, stops, emptyRail);
		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, busOnly, -1, gen);

		assertEquals(1L, res.failureCounts().failureCount("13101", "no_usable_mode"));
		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(1, trips.size()); // header only; person stayed home
	}

	@Test
	public void both_ends_on_one_stop_closes_bus(@TempDir Path tmp) throws IOException {
		// Origin (139.7400, 35.6800) and destination (139.7420, 35.6800) (~181 m apart) both snap to the single
		// stop at (139.7410, 35.6800) (~90 m from each). BUS (weight 0.99) must be closed so WALK (weight 0.01) wins.
		Path runDir = tmp.resolve("run_same_stop");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = props(runDir);
		RunFolder rf = RunFolder.open(p);

		Country country = singleCityCountry();
		ModeAccessor busOrWalk = new ModeAccessor(
				writeModeTable(tmp.resolve("bus_or_walk.csv"), 0.01, 0.99, 0.0).toString());
		BusStops oneStop = BusStops.of(List.of(new GLonLat(139.7410000, 35.6800000, "13101")));
		RailNetwork emptyRail = RailNetwork.of(new Network(true, false));

		long pid = 13101000000101L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.7400000, 35.6800000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7420000, 35.6800000, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, 139.7420000, 35.6800000, "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator gen = new TripGenerator(country, busOrWalk, p, oneStop, emptyRail);
		TripGenerator.generatePlain(rf, p, 1L, country, busOrWalk, -1, gen);

		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(3, trips.size());
		for (int i = 1; i <= 2; i++) {
			String[] t = trips.get(i).split(",", -1);
			assertEquals("1", t[6], "Expected WALK (1) when both ends share one bus stop");
			assertEquals("1", t[11]);
		}
	}

	@Test
	public void bus_trip_has_walk_bus_walk_legs_that_chain_in_space_and_time(@TempDir Path tmp) throws IOException {
		// Outbound trip:
		//   origin = (139.7400000, 35.6800000), stop1 = (139.7415000, 35.6800000) (~136 m walk)
		//   dest   = (139.7600000, 35.6800000), stop2 = (139.7600000, 35.6800000) (exact point on stop2 -> 0 s walk!)
		// Return trip:
		//   from dest (on stop2, 0 s walk leg 1) -> bus stop2..stop1 -> walk stop1..origin.
		Path runDir = tmp.resolve("run_bus_3legs");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = props(runDir);
		RunFolder rf = RunFolder.open(p);

		Country country = singleCityCountry();
		ModeAccessor busOnly = new ModeAccessor(writeModeTable(tmp.resolve("bus_3legs.csv"), 0.0, 1.0, 0.0).toString());
		GLonLat origin = new GLonLat(139.7400000, 35.6800000, "13101");
		GLonLat stop1 = new GLonLat(139.7415000, 35.6800000, "13101");
		GLonLat stop2 = new GLonLat(139.7600000, 35.6800000, "13101");
		GLonLat dest = new GLonLat(139.7600000, 35.6800000, "13101");
		BusStops stops = BusStops.of(List.of(stop1, stop2));
		RailNetwork emptyRail = RailNetwork.of(new Network(true, false));

		long pid = 13101000000101L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", origin.getLon(), origin.getLat(), 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", dest.getLon(), dest.getLat(), "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, origin.getLon(), origin.getLat(), "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, dest.getLon(), dest.getLat(), "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, origin.getLon(), origin.getLat(), "home", 0)))));

		TripGenerator gen = new TripGenerator(country, busOnly, p, stops, emptyRail);
		TripGenerator.generatePlain(rf, p, 1L, country, busOnly, -1, gen);

		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String> legs = Files.readAllLines(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals(3, trips.size()); // header + 2 trips
		assertEquals(7, legs.size());  // header + 6 legs

		String[] t1 = trips.get(1).split(",", -1);
		assertEquals("5", t1[6]);
		assertEquals("", t1[7]);
		assertEquals("0", t1[10]); // fallback == 0
		assertEquals("3", t1[11]); // n_legs == 3
		long t1Dep = Long.parseLong(t1[4]);
		long t1Arr = Long.parseLong(t1[5]);

		String[] l1 = legs.get(1).split(",", -1);
		String[] l2 = legs.get(2).split(",", -1);
		String[] l3 = legs.get(3).split(",", -1);

		// Modes: WALK (1) -> BUS (5) -> WALK (1)
		assertEquals("1", l1[3]);
		assertEquals("5", l2[3]);
		assertEquals("1", l3[3]);

		// Spatial chain: origin -> stop1 -> stop2 -> dest
		assertEquals(PointFormat.lonLat(origin.getLon()), l1[5]);
		assertEquals(PointFormat.lonLat(origin.getLat()), l1[6]);
		assertEquals(PointFormat.lonLat(stop1.getLon()), l1[7]);
		assertEquals(PointFormat.lonLat(stop1.getLat()), l1[8]);

		assertEquals(l1[7], l2[5]);
		assertEquals(l1[8], l2[6]);
		assertEquals(PointFormat.lonLat(stop2.getLon()), l2[7]);
		assertEquals(PointFormat.lonLat(stop2.getLat()), l2[8]);

		assertEquals(l2[7], l3[5]);
		assertEquals(l2[8], l3[6]);
		assertEquals(PointFormat.lonLat(dest.getLon()), l3[7]);
		assertEquals(PointFormat.lonLat(dest.getLat()), l3[8]);

		// Temporal chain & durations
		long expectedWalk1 = Math.max(1L, (long) (DistanceUtils.distance(origin, stop1) / Speed.get(ETransport.WALK, p)));
		long expectedBus = Math.max(1L, (long) (DistanceUtils.distance(stop1, stop2) / Speed.get(ETransport.BUS, p)));
		long expectedWalk2 = 0L; // stop2 and dest have identical formatted coordinates!

		long l1Dep = Long.parseLong(l1[9]);
		long l1Arr = Long.parseLong(l1[10]);
		long l2Dep = Long.parseLong(l2[9]);
		long l2Arr = Long.parseLong(l2[10]);
		long l3Dep = Long.parseLong(l3[9]);
		long l3Arr = Long.parseLong(l3[10]);

		assertEquals(t1Dep, l1Dep);
		assertEquals(expectedWalk1, l1Arr - l1Dep);
		assertEquals(l1Arr, l2Dep);
		assertEquals(expectedBus, l2Arr - l2Dep);
		assertEquals(l2Arr, l3Dep);
		assertEquals(expectedWalk2, l3Arr - l3Dep);
		assertEquals(t1Arr, l3Arr);
		assertTrue(l1Arr > l1Dep);
	}

	// ---- Task 6: rail closures are counted; a bus leg to a station needs a bus stop ----

	private static final String G = "13101";
	private static final long PID6 = 13101000000101L;
	private static final double HOME_LON = 139.7400;
	private static final double SHOP_LON = 139.7800; // 3.6 km east of home

	/** Weights in order [walk, bicycle, driver, passenger, motorbike, bus, rail]; the function sees (dist code, purpose). */
	private static ModeAccessor table(Path file, BiFunction<Integer, Integer, double[]> w) throws IOException {
		StringBuilder sb = new StringBuilder(
				"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n");
		for (int c : new int[]{1, 2}) {
			for (int g : new int[]{1, 2}) {
				for (int a = 1; a <= 4; a++) {
					for (int d = 2; d <= 13; d++) {
						for (int p : new int[]{1, 2, 5}) {
							double[] x = w.apply(d, p);
							sb.append(String.format("1,%d,%d,%d,%d,%d,0,0,0,0,0,0,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f\n",
									c, g, a, d, p, x[6], x[2] + x[3] + x[4] + x[5], x[5], x[2], x[3], x[4], x[1], x[0]));
						}
					}
				}
			}
		}
		Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
		return new ModeAccessor(file.toString());
	}

	private static Network stations(Object... idLon) {
		Network n = new Network(true, false);
		for (int i = 0; i < idLon.length; i += 2) {
			n.addNode(new Node((String) idLon[i], ((Double) idLon[i + 1]).doubleValue(), 35.68));
		}
		return n;
	}

	private static ActivityRow act(int seq, long startS, int purpose, double lon, String kind) {
		return new ActivityRow(PID6, seq, startS, purpose, lon, 35.68, kind, 0);
	}

	private static final class Ran6 {
		RunFolder rf;
		TripGenerator.PlainRunResult res;

		long note(String name) {
			return res.failureCounts().noteCount(G, name);
		}

		List<String[]> rows(String kind) throws IOException {
			List<String> lines = Files.readAllLines(
					rf.plainTablesDir(1L).resolve(kind + "/13/" + kind + "_13101.csv"));
			return lines.subList(1, lines.size()).stream().map(l -> l.split(",", -1)).toList();
		}
	}

	private static Ran6 run6(Path tmp, String name, ModeAccessor modes, Network stations, BusStops stops,
			List<ActivityRow> acts, double destLon, int carAccess, Properties override) throws IOException {
		Path runDir = tmp.resolve(name);
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = props(runDir);
		p.setProperty("speed.walk", "1.33");
		p.setProperty("speed.bicycle", "4.17");
		p.setProperty("speed.car", "5.56");
		p.setProperty("speed.train", "11.11");
		if (override != null) {
			p.putAll(override);
		}
		RunFolder rf = RunFolder.open(p);
		Country country = singleCityCountry();
		country.setStation(stations);
		PersonsTableAccessor.writeHouseholds(rf.householdsFile(G), List.of(
				new HouseholdRow("13101_1", G, HOME_LON, 35.68, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile(G), List.of(
				new PersonRow(PID6, "13101_1", G, 35, 1, 35, "head", 21, 0, carAccess,
						"work", destLon, 35.68, G, 1.0)));
		ActivityHandoffAccessor.write(rf.activitiesFile(1L, G), rf.daysInFile(1L, G),
				List.of(new PersonDayInput(PID6, 21, 0, acts)));
		TripGenerator gen = new TripGenerator(country, modes, p, stops, RailNetwork.of(new Network(true, false)));
		Ran6 r = new Ran6();
		r.rf = rf;
		r.res = TripGenerator.generatePlain(rf, p, 1L, country, modes, -1, gen);
		return r;
	}

	private static List<ActivityRow> there_and_back(double farLon, long farStartS) {
		return List.of(act(1, 0L, 1, HOME_LON, "home"), act(2, farStartS, 100, farLon, "shop"),
				act(3, 64800L, 1, HOME_LON, "home"));
	}

	/** Near (up to 2 km): walk only. Far: rail or bus. */
	private static ModeAccessor railOrBus(Path f) throws IOException {
		return table(f, (d, p) -> d <= 6 ? new double[]{1, 0, 0, 0, 0, 0, 0} : new double[]{0, 0, 0, 0, 0, 0.5, 0.5});
	}

	private static final String[] RAIL_NOTES = {
			"rail_closed_no_station", "rail_closed_same_station", "rail_closed_no_station_leg", "rail_open"};

	@Test
	public void a_trip_with_no_station_in_range_counts_rail_closed_no_station(@TempDir Path tmp) throws IOException {
		Ran6 r = run6(tmp, "no_station", railOrBus(tmp.resolve("t.csv")),
				stations("FAR", 139.9500), null, there_and_back(SHOP_LON, 32400L), SHOP_LON, 0, null);
		assertEquals(2, r.rows("trips").size());
		assertEquals(2L, r.note("rail_closed_no_station"));
		assertEquals(0L, r.note("rail_closed_same_station") + r.note("rail_closed_no_station_leg") + r.note("rail_open"));
	}

	@Test
	public void a_trip_whose_ends_share_a_station_counts_rail_closed_same_station(@TempDir Path tmp) throws IOException {
		Ran6 r = run6(tmp, "same_station", railOrBus(tmp.resolve("t.csv")),
				stations("MID", 139.7600), null, there_and_back(SHOP_LON, 32400L), SHOP_LON, 0, null);
		assertEquals(2, r.rows("trips").size());
		assertEquals(2L, r.note("rail_closed_same_station"));
		assertEquals(0L, r.note("rail_closed_no_station") + r.note("rail_closed_no_station_leg") + r.note("rail_open"));
	}

	@Test
	public void a_rail_trip_with_no_station_leg_option_counts_rail_closed_no_station_leg(@TempDir Path tmp)
			throws IOException {
		// The station legs (about 450 m) offer only CAR_DRIVER and the person has no car: the leg menu is empty.
		ModeAccessor m = table(tmp.resolve("t.csv"), (d, p) ->
				d <= 6 ? new double[]{0, 0, 1, 0, 0, 0, 0} : new double[]{0, 0, 0, 0, 0, 0.5, 0.5});
		Ran6 r = run6(tmp, "no_leg", m, stations("A", 139.7450, "B", 139.7750), null,
				there_and_back(SHOP_LON, 32400L), SHOP_LON, 0, null);
		assertEquals(2, r.rows("trips").size());
		assertEquals(2L, r.note("rail_closed_no_station_leg"));
		assertEquals(0L, r.note("rail_closed_no_station") + r.note("rail_closed_same_station") + r.note("rail_open"));
	}

	@Test
	public void every_kept_regular_trip_with_rail_weight_counts_exactly_one_rail_note(@TempDir Path tmp)
			throws IOException {
		// Trip 1 (3.6 km) and trip 3 (4.5 km) have rail weight; trip 2 (about 450 m) has none.
		List<ActivityRow> acts = List.of(act(1, 0L, 1, HOME_LON, "home"), act(2, 30000L, 100, SHOP_LON, "shop"),
				act(3, 40000L, 200, 139.7850, "restaurant"), act(4, 64800L, 1, HOME_LON, "home"));
		Ran6 r = run6(tmp, "exactly_one", railOrBus(tmp.resolve("t.csv")),
				stations("A", 139.7450, "B", 139.7750), null, acts, SHOP_LON, 0, null);
		assertEquals(3, r.rows("trips").size());
		long sum = 0;
		for (String n : RAIL_NOTES) {
			sum += r.note(n);
		}
		assertEquals(2L, sum);
		assertEquals(2L, r.note("rail_open"));
	}

	@Test
	public void a_trip_whose_table_row_has_no_rail_weight_counts_no_rail_note(@TempDir Path tmp) throws IOException {
		Ran6 r = run6(tmp, "no_rail_weight", table(tmp.resolve("t.csv"), (d, p) -> d <= 6
						? new double[]{1, 0, 0, 0, 0, 0, 0} : new double[]{0, 0, 0, 0, 0, 1, 0}),
				stations("A", 139.7450, "B", 139.7750), null, there_and_back(SHOP_LON, 32400L), SHOP_LON, 0, null);
		assertEquals(2, r.rows("trips").size());
		for (String n : RAIL_NOTES) {
			assertEquals(0L, r.note(n), n);
		}
	}

	@Test
	public void a_dropped_trip_counts_no_rail_note(@TempDir Path tmp) throws IOException {
		// The only trip arrives after 24:00: dropped as not_in_time after its mode draw.
		List<ActivityRow> acts = List.of(act(1, 0L, 1, HOME_LON, "home"), act(2, 86500L, 100, SHOP_LON, "shop"));
		Ran6 r = run6(tmp, "dropped", railOrBus(tmp.resolve("t.csv")),
				stations("A", 139.7450, "B", 139.7750), null, acts, SHOP_LON, 0, null);
		assertEquals(1L, r.res.failureCounts().failureCount(G, "not_in_time"));
		for (String n : RAIL_NOTES) {
			assertEquals(0L, r.note(n), n);
		}
	}

	@Test
	public void a_parked_vehicle_trip_home_without_rail_counts_rail_closed_parked_vehicle(@TempDir Path tmp)
			throws IOException {
		// Out by rail with a bicycle to ST_HOME; the trip home starts next to ST_HOME, so no rail leg is
		// available and the fallback gets the person home.
		ModeAccessor modes = table(tmp.resolve("t.csv"), (d, p) -> {
			if (p == 1) {
				if (d == 2) return new double[]{0, 1, 0, 0, 0, 0, 0};
				if (d <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0};
				return new double[]{0, 0, 0, 0, 0, 0, 1};
			}
			return new double[]{0, 0, 0, 0, 0, 1, 0};
		});
		List<ActivityRow> acts = List.of(
				act(1, 0L, 1, HOME_LON, "home"),
				act(2, 32400L, 2, 139.7900, "work"),
				new ActivityRow(PID6, 3, 61200L, 200, 139.7420, 35.681, "restaurant", 0),
				act(4, 72000L, 1, HOME_LON, "home"));
		Properties o = new Properties();
		o.setProperty("max.walk.distance", "3000.0");
		Ran6 r = run6(tmp, "parked", modes, stations("ST_HOME", 139.7410, "ST_WORK", 139.7865), null,
				acts, 139.7900, 1, o);
		assertEquals(3, r.rows("trips").size());
		assertEquals(1L, r.note("trip_home_fallback"));
		assertEquals(1L, r.note("rail_closed_parked_vehicle"));
	}

	private static List<GLonLat> twoStopsAtTheHomeEnd() {
		return List.of(new GLonLat(139.7402, 35.68, G), new GLonLat(139.7409, 35.68, G));
	}

	/** Near and mid (up to 5 km): walk or bus. Beyond: rail only. */
	private static ModeAccessor walkOrBusUpTo5km(Path f, double bus) throws IOException {
		return table(f, (d, p) -> d <= 9 ? new double[]{1 - bus, 0, 0, 0, 0, bus, 0}
				: new double[]{0, 0, 0, 0, 0, 0, 1});
	}

	@Test
	public void a_bus_leg_to_a_station_with_no_stop_at_the_trip_end_is_closed(@TempDir Path tmp) throws IOException {
		// Home 139.7400, station A at 139.7410 (stops at both ends of that leg), far end 139.8200, station B at
		// 139.7810, so the far leg is about 3.5 km with no stop near the far end. Bus is the only access/egress
		// choice that matters: walk stays open (walk cap 4000 m here), so a closed bus leaves walk.
		double far = 139.8200;
		BusStops stops = BusStops.of(twoStopsAtTheHomeEnd());
		Properties o = new Properties();
		o.setProperty("max.walk.distance", "4000");
		Ran6 r = run6(tmp, "bus_leg", walkOrBusUpTo5km(tmp.resolve("t.csv"), 0.5),
				stations("A", 139.7410, "B", 139.7810), stops, there_and_back(far, 32400L), far, 0, o);
		List<String[]> trips = r.rows("trips");
		List<String[]> legs = r.rows("legs");
		assertEquals(2, trips.size());
		assertEquals("4", trips.get(0)[6]);
		assertEquals("4", trips.get(1)[6]);
		assertEquals(6, legs.size());
		assertEquals("1", legs.get(2)[3]); // outbound egress at the far end: never bus
		assertEquals("1", legs.get(3)[3]); // trip home, access at the far end: never bus
		assertEquals(2L, r.note("bus_station_leg_closed")); // one far end on each of the two trips
	}

	@Test
	public void with_no_bus_stops_loaded_station_legs_are_unchanged(@TempDir Path tmp) throws IOException {
		double far = 139.8200;
		Properties o = new Properties();
		o.setProperty("max.walk.distance", "4000");
		Ran6 r = run6(tmp, "no_stops", walkOrBusUpTo5km(tmp.resolve("t.csv"), 1.0),
				stations("A", 139.7410, "B", 139.7810), null, there_and_back(far, 32400L), far, 0, o);
		List<String[]> legs = r.rows("legs");
		assertEquals(6, legs.size());
		assertEquals("5", legs.get(2)[3]); // the far-end bus leg stays
		assertEquals("5", legs.get(3)[3]);
		assertEquals(0L, r.note("bus_station_leg_closed"));
	}
}
