package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
import pseudo.gen.TripGenerator;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;
import pseudo.res.ETransport;
import pseudo.res.GLonLat;
import pseudo.res.Speed;

public class RailNetworkTest {

	private static Path writeUniformModeTable(Path file, double walk, double rail) throws IOException {
		StringBuilder sb = new StringBuilder(
				"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n");
		for (int c : new int[]{1, 2}) {
			for (int g : new int[]{1, 2}) {
				for (int a = 1; a <= 4; a++) {
					for (int d = 2; d <= 13; d++) {
						for (int p : new int[]{1, 2, 5}) {
							sb.append(String.format(
									"1,%d,%d,%d,%d,%d,0,0,0,0,0,0,%.6f,0,0,0,0,0,0,%.6f\n",
									c, g, a, d, p, rail, walk));
						}
					}
				}
			}
		}
		Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
		return file;
	}

	private static Properties baseProps(Path runDir) {
		Properties p = new Properties();
		p.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		p.setProperty("run.number", "1");
		p.setProperty("numThreads", "2");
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

	@Test
	public void rail_distance_follows_the_line_not_the_chord(@TempDir Path tmp) throws Exception {
		// Three stations on a right-angle bend:
		//   A: (139.7200, 35.6600)
		//   B: (139.7200, 35.6900)  (leg 1 = 3500.0 m)
		//   C: (139.7600, 35.6900)  (leg 2 = 3800.0 m)
		// Total rail distance = 7300.0 m, strictly longer than straight-line chord A..C (~4915 m).
		Path railTsv = tmp.resolve("railnetwork.tsv");
		Files.writeString(railTsv,
				"1\t9001\t9002\t3500.0\t139.7200000\t35.6600000\t139.7200000\t35.6900000\t"
						+ "LINESTRING (139.7200000 35.6600000, 139.7200000 35.6900000)\n"
						+ "2\t9002\t9003\t3800.0\t139.7200000\t35.6900000\t139.7600000\t35.6900000\t"
						+ "LINESTRING (139.7200000 35.6900000, 139.7600000 35.6900000)\n",
				StandardCharsets.UTF_8);

		RailNetwork rail = RailNetwork.load(railTsv);

		// Station nodes from base_station.csv have sequential IDs ("1", "3") distinct from rail node IDs ("9001", "9003")
		Node stA = new Node("1", 139.7200000, 35.6600000);
		Node stC = new Node("3", 139.7600000, 35.6900000);
		double chord = DistanceUtils.distance(stA, stC);
		Double netDist = rail.distance(stA, stC);
		assertNotNull(netDist);
		assertEquals(7300.0, netDist.doubleValue(), 1e-6);
		assertTrue(netDist > chord + 2000.0,
				"Expected rail line distance " + netDist + " > chord " + chord);

		// Thread-safe concurrent calls return identical value
		ExecutorService pool = Executors.newFixedThreadPool(8);
		try {
			List<Callable<Double>> tasks = new ArrayList<>();
			for (int i = 0; i < 64; i++) {
				final boolean reverse = (i % 2 == 1);
				tasks.add(() -> reverse ? rail.distance(stC, stA) : rail.distance(stA, stC));
			}
			for (Future<Double> f : pool.invokeAll(tasks)) {
				assertEquals(7300.0, f.get().doubleValue(), 1e-6);
			}
		} finally {
			pool.shutdown();
		}

		// Verify TripGenerator times the rail leg by 7300.0 / Speed.get(TRAIN, prop), not chord / Speed
		Path runDir = tmp.resolve("run_bent_rail");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties prop = baseProps(runDir);
		RunFolder rf = RunFolder.open(prop);

		Country country = new Country();
		new City(country, "13101", EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		Network stations = new Network(true, false);
		stations.addNode(stA);
		stations.addNode(stC);
		country.setStation(stations);

		// Mode table: main mode can pick RAIL (1.0 when open) or WALK (0.001 for short access/egress legs)
		ModeAccessor modes = new ModeAccessor(
				writeUniformModeTable(tmp.resolve("rail_modes.csv"), 0.0001, 0.9999).toString());
		BusStops emptyBus = BusStops.of(List.of());

		long pid = 13101000000101L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.7200000, 35.6600000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7600000, 35.6900000, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, 139.7200000, 35.6600000, "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, 139.7600000, 35.6900000, "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, 139.7200000, 35.6600000, "home", 0)))));

		TripGenerator gen = new TripGenerator(country, modes, prop, emptyBus, rail);
		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, prop, 1L, country, modes, -1, gen);
		assertEquals(0L, res.failureCounts().noteCount("13101", "rail_no_network_route"));

		List<String> legs = Files.readAllLines(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		// 2 rail trips * 3 legs = 6 leg rows + header = 7 lines
		assertEquals(7, legs.size());
		String[] railLeg1 = legs.get(2).split(",", -1);
		assertEquals("4", railLeg1[3]);
		long durS = Long.parseLong(railLeg1[10]) - Long.parseLong(railLeg1[9]);
		long expectedNetDur = (long) (7300.0 / Speed.get(ETransport.TRAIN, prop));
		long chordDur = (long) (chord / Speed.get(ETransport.TRAIN, prop));
		assertEquals(expectedNetDur, durS);
		assertTrue(durS > chordDur);
	}

	@Test
	public void no_rail_route_keeps_straight_line_timing_and_is_counted(@TempDir Path tmp) throws IOException {
		// Disconnected rail network: link 1 (9001-9002) in SW and link 2 (9003-9004) in NE with no connecting link.
		Path railTsv = tmp.resolve("disconnected_rail.tsv");
		Files.writeString(railTsv,
				"1\t9001\t9002\t1000.0\t139.7100000\t35.6600000\t139.7150000\t35.6600000\t"
						+ "LINESTRING (139.7100000 35.6600000, 139.7150000 35.6600000)\n"
						+ "2\t9003\t9004\t1000.0\t139.7800000\t35.7000000\t139.7850000\t35.7000000\t"
						+ "LINESTRING (139.7800000 35.7000000, 139.7850000 35.7000000)\n",
				StandardCharsets.UTF_8);

		RailNetwork rail = RailNetwork.load(railTsv);
		Node st1 = new Node("ST_SW", 139.7100000, 35.6600000);
		Node st2 = new Node("ST_NE", 139.7800000, 35.7000000);
		assertNull(rail.distance(st1, st2));

		Path runDir = tmp.resolve("run_no_rail_route");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties prop = baseProps(runDir);
		RunFolder rf = RunFolder.open(prop);

		Country country = new Country();
		new City(country, "13101", EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		Network stations = new Network(true, false);
		stations.addNode(st1);
		stations.addNode(st2);
		country.setStation(stations);

		ModeAccessor modes = new ModeAccessor(
				writeUniformModeTable(tmp.resolve("rail_modes2.csv"), 0.0001, 0.9999).toString());
		BusStops emptyBus = BusStops.of(List.of());

		long pidRail = 13101000000101L;
		long pidWalk = 13101000000201L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.7100000, 35.6600000, 16, 1, 0),
				new HouseholdRow("13101_2", "13101", 139.7100000, 35.6600000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pidRail, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7800000, 35.7000000, "13101", 1.0),
				new PersonRow(pidWalk, "13101_2", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7120000, 35.6600000, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(
						new PersonDayInput(pidRail, 21, 0, List.of(
								new ActivityRow(pidRail, 1, 0L, 1, 139.7100000, 35.6600000, "home", 0),
								new ActivityRow(pidRail, 2, 32400L, 2, 139.7800000, 35.7000000, "work", 0),
								new ActivityRow(pidRail, 3, 64800L, 1, 139.7100000, 35.6600000, "home", 0))),
						// pidWalk has same nearest station st1 on both ends -> walks; must NOT increment rail_no_network_route
						new PersonDayInput(pidWalk, 21, 0, List.of(
								new ActivityRow(pidWalk, 1, 0L, 1, 139.7100000, 35.6600000, "home", 0),
								new ActivityRow(pidWalk, 2, 32400L, 2, 139.7120000, 35.6600000, "work", 0),
								new ActivityRow(pidWalk, 3, 64800L, 1, 139.7100000, 35.6600000, "home", 0)))));

		TripGenerator gen = new TripGenerator(country, modes, prop, emptyBus, rail);
		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, prop, 1L, country, modes, -1, gen);

		// Exactly 2 rail trips (outbound + return of pidRail) fell back to straight-line rail distance
		assertEquals(2L, res.failureCounts().noteCount("13101", "rail_no_network_route"));

		List<String> legs = Files.readAllLines(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		String[] railLeg = legs.get(2).split(",", -1);
		assertEquals("4", railLeg[3]);
		long durS = Long.parseLong(railLeg[10]) - Long.parseLong(railLeg[9]);
		long expectedChordDur = (long) (DistanceUtils.distance(st1, st2) / Speed.get(ETransport.TRAIN, prop));
		assertEquals(expectedChordDur, durS);
	}
}
