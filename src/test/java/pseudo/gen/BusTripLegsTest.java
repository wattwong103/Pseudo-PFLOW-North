package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;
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
		p.setProperty("max.station.search.distance", "5000");
		p.setProperty("max.busstop.search.distance", "500.0");
		p.setProperty("driving.age", "18");
		p.setProperty("motorbike.age", "16");
		p.setProperty("cycling.age", "6");
		p.setProperty("train.service.start", "18000");
		p.setProperty("speed.bus", "11.0");
		p.setProperty("max.time", "108000");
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
}
