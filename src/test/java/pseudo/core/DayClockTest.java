package pseudo.core;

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
import java.util.stream.Collectors;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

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
import pseudo.gen.ActivityGenerator;
import pseudo.gen.TripGenerator;
import pseudo.pre.PersonFactsGenerator;
import pseudo.pre.PopulationGenerator;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;
import pseudo.res.GLonLat;

public class DayClockTest {

	private static final String GCODE = "13101";
	private static final long PID = 13101000000101L;
	private static final long PID_CAR = 13101000000201L;
	private static final long MAX_TIME_S = 108000L;

	private static final GLonLat HOME = new GLonLat(139.7400000, 35.6800000, GCODE);
	private static final GLonLat NEAR_10M = new GLonLat(139.7401100, 35.6800000, GCODE);
	private static final GLonLat WORK = new GLonLat(139.7800000, 35.6800000, GCODE);
	private static final GLonLat SHOP = new GLonLat(139.8100000, 35.7100000, GCODE);
	private static final GLonLat FAR = new GLonLat(140.0000000, 35.6800000, GCODE);
	private static final GLonLat ST_HOME = new GLonLat(139.7400000, 35.6800000, GCODE);
	private static final GLonLat ST_NEAR_HOME = new GLonLat(139.7400500, 35.6800000, GCODE);
	private static final GLonLat ST_WORK = new GLonLat(139.7799500, 35.6800000, GCODE);

	private static final Path FIXTURE_ROOT = Paths.get("src", "test", "resources", "fixture_v33");
	private static final Path FIXTURE_CENSUS = FIXTURE_ROOT.resolve("census");
	private static final Path FIXTURE_PROC = FIXTURE_ROOT.resolve("processing");

	private static ModeAccessor writeUniformModeTable(
			Path file,
			double walk, double bike, double driver, double passenger, double motorbike, double bus, double rail)
			throws IOException {
		double carTot = bus + driver + passenger + motorbike;
		StringBuilder sb = new StringBuilder(
				"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n");
		for (int city : new int[]{1, 2}) {
			for (int gender : new int[]{1, 2}) {
				for (int age = 1; age <= 4; age++) {
					for (int dist = 2; dist <= 13; dist++) {
						for (int purp : new int[]{1, 2, 5}) {
							sb.append(String.format(
									"1,%d,%d,%d,%d,%d,0,0,0,0,0,0,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f\n",
									city, gender, age, dist, purp,
									rail, carTot, bus, driver, passenger, motorbike, bike, walk));
						}
					}
				}
			}
		}
		Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
		return new ModeAccessor(file.toString());
	}

	private static Properties plainProps(Path runDir) {
		Properties p = new Properties();
		p.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		p.setProperty("run.number", "1");
		p.setProperty("numThreads", "1");
		p.setProperty("speed.bus", "11.0");
		p.setProperty("max.walk.distance", "3000.0");
		p.setProperty("max.bicycle.distance", "15000");
		p.setProperty("max.motorbike.distance", "30000");
		p.setProperty("max.station.search.distance", "5000.0");
		p.setProperty("max.busstop.search.distance", "500.0");
		p.setProperty("driving.age", "18");
		p.setProperty("motorbike.age", "16");
		p.setProperty("cycling.age", "6");
		p.setProperty("train.service.start", "18000");
		p.setProperty("max.time", "108000");
		p.setProperty("min.stay", "0");
		return p;
	}

	private static List<String[]> readCsvRows(Path csv) throws IOException {
		List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
		return lines.subList(1, lines.size()).stream()
				.map(line -> line.split(",", -1))
				.collect(Collectors.toList());
	}

	@Test
	public void a_ten_metre_move_takes_one_second(@TempDir Path tmp) throws IOException {
		// 1. Direct DayClock.settle on a 0-second ~10 m TripRow
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 36000L);
		Stay s2 = new Stay(100, NEAR_10M, "shop", 0, 36000L, 86400L);
		LegRow leg = new LegRow(3, "driver", HOME, NEAR_10M, 36000L, 36000L);
		TripRow trip = new TripRow(1, 2, 36000L, 36000L, 3, "driver", 10.0, null, 0, List.of(leg));

		PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2), List.of(trip));
		DayClock.ClockResult res = DayClock.settle(day, MAX_TIME_S);

		assertEquals(0, res.movedLater());
		assertEquals(0, res.droppedActivities());
		assertFalse(res.endsAwayFromHome());
		assertEquals(1, day.trips().size());
		TripRow settled = day.trips().get(0);
		assertEquals(36000L, settled.depS());
		assertEquals(36001L, settled.arrS());
		assertEquals(1L, settled.arrS() - settled.depS());
		assertEquals(36000L, settled.legs().get(0).depS());
		assertEquals(36001L, settled.legs().get(0).arrS());
		assertEquals(36001L, day.stays().get(1).startS());

		// 2. End-to-end through TripGenerator on a ~10 m car move (10 m / 5.56 m/s truncates to 0 without floor)
		ModeAccessor driverOnly = writeUniformModeTable(tmp.resolve("driver.csv"), 0, 0, 1.0, 0, 0, 0, 0);
		Path runDir = tmp.resolve("run_10m");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 0,
						"work", 139.7800000, 35.6800000, GCODE, 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 21, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 36000L, 100, 139.7400200, 35.6800000, "shop", 0),
						new ActivityRow(PID, 3, 60000L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.generatePlain(rf, p, 1L, country, driverOnly, -1);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(2, trips.size());
		for (String[] row : trips) {
			long dep = Long.parseLong(row[4]);
			long arr = Long.parseLong(row[5]);
			assertEquals(1L, arr - dep);
		}
	}

	@Test
	public void a_leg_between_different_points_takes_at_least_one_second() {
		// 3-leg rail trip where ~4.5 m access and egress legs had 0s duration between distinct points
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 30000L);
		Stay s2 = new Stay(2, WORK, "work", 0, 30400L, 86400L);
		LegRow l1 = new LegRow(2, null, HOME, ST_NEAR_HOME, 30000L, 30000L); // distinct points, 0s -> must become 1s
		LegRow l2 = new LegRow(4, null, ST_NEAR_HOME, ST_WORK, 30000L, 30400L); // 400s
		LegRow l3 = new LegRow(1, null, ST_WORK, WORK, 30400L, 30400L); // distinct points, 0s -> must become 1s
		TripRow trip = new TripRow(1, 2, 30000L, 30400L, 4, null, 3600.0, null, 0, List.of(l1, l2, l3));

		PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2), List.of(trip));
		DayClock.settle(day, MAX_TIME_S);

		TripRow settled = day.trips().get(0);
		assertEquals(30000L, settled.depS());
		assertEquals(30402L, settled.arrS());
		List<LegRow> legs = settled.legs();
		assertEquals(30000L, legs.get(0).depS());
		assertEquals(30001L, legs.get(0).arrS());
		assertEquals(30001L, legs.get(1).depS());
		assertEquals(30401L, legs.get(1).arrS());
		assertEquals(30401L, legs.get(2).depS());
		assertEquals(30402L, legs.get(2).arrS());
		assertEquals(30402L, day.stays().get(1).startS());
	}

	@Test
	public void a_zero_length_access_leg_takes_zero_seconds() {
		// Home is at the exact same formatted point as ST_HOME -> access leg takes 0 seconds!
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 30000L);
		Stay s2 = new Stay(2, WORK, "work", 0, 30410L, 86400L);
		LegRow l1 = new LegRow(1, null, HOME, ST_HOME, 30000L, 30000L); // equal formatted point -> 0s
		LegRow l2 = new LegRow(4, null, ST_HOME, ST_WORK, 30000L, 30400L); // 400s
		LegRow l3 = new LegRow(1, null, ST_WORK, WORK, 30400L, 30410L); // 10s
		TripRow trip = new TripRow(1, 2, 30000L, 30410L, 4, null, 3600.0, null, 0, List.of(l1, l2, l3));

		PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2), List.of(trip));
		DayClock.settle(day, MAX_TIME_S);

		TripRow settled = day.trips().get(0);
		assertEquals(30000L, settled.depS());
		assertEquals(30410L, settled.arrS());
		assertEquals(30000L, settled.legs().get(0).depS());
		assertEquals(30000L, settled.legs().get(0).arrS()); // 0 seconds preserved!
		assertEquals(30000L, settled.legs().get(1).depS());
		assertEquals(30400L, settled.legs().get(1).arrS());
	}

	@Test
	public void a_trip_that_would_start_before_the_last_arrival_moves_later() {
		// Trip 1 arrives at 32000; Trip 2 planned for [31000, 32500] -> shifts to [32000, 33500],
		// shrinking intermediate stay 2 to zero [32000, 32000] and counting movedLater = 1.
		// Also test negative departure [-500, 500] on Trip 1 -> shifts to [0, 1000], shrinking stay 1 to [0, 0].
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, -500L);
		Stay s2 = new Stay(2, WORK, "work", 0, 500L, 800L);
		Stay s3 = new Stay(100, SHOP, "shop", 0, 2000L, 86400L);

		TripRow t1 = new TripRow(1, 2, -500L, 500L, 3, "driver", 3600.0, null, 0,
				List.of(new LegRow(3, "driver", HOME, WORK, -500L, 500L)));
		TripRow t2 = new TripRow(2, 3, 800L, 2000L, 3, "driver", 3600.0, null, 0,
				List.of(new LegRow(3, "driver", WORK, SHOP, 800L, 2000L)));

		PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2, s3), List.of(t1, t2));
		DayClock.ClockResult res = DayClock.settle(day, MAX_TIME_S);

		// t2 moved 800 -> 1000 by t1's arrival: counted. t1 -500 -> 0 is the dep_s >= 0 rule, not a move
		// (design 6.2 counts the moves made where a trip would overrun; S3 fix round, job C item 6; was 2).
		assertEquals(1, res.movedLater());
		assertEquals(0L, day.stays().get(0).startS());
		assertEquals(0L, day.stays().get(0).endS());
		assertEquals(0L, day.trips().get(0).depS());
		assertEquals(1000L, day.trips().get(0).arrS());

		// Stay 2 shrank to zero: [1000, 1000]
		assertEquals(1000L, day.stays().get(1).startS());
		assertEquals(1000L, day.stays().get(1).endS());

		// Trip 2 moved later to [1000, 2200] preserving its 1200s duration
		assertEquals(1000L, day.trips().get(1).depS());
		assertEquals(2200L, day.trips().get(1).arrS());
		assertEquals(2200L, day.stays().get(2).startS());
		assertEquals(86400L, day.stays().get(2).endS());
	}

	@Test
	public void nothing_ever_moves_earlier() {
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 25000L);
		Stay s2 = new Stay(2, WORK, "work", 0, 26000L, 50000L);
		Stay s3 = new Stay(100, SHOP, "shop", 0, 51000L, 70000L);
		Stay s4 = new Stay(1, HOME, "home", 0, 72000L, 86400L);

		TripRow t1 = new TripRow(1, 2, 25000L, 25000L, 1, null, 10.0, null, 0,
				List.of(new LegRow(1, null, HOME, WORK, 25000L, 25000L)));
		TripRow t2 = new TripRow(2, 3, 24000L, 24600L, 1, null, 800.0, null, 0,
				List.of(new LegRow(1, null, WORK, SHOP, 24000L, 24600L)));
		TripRow t3 = new TripRow(3, 4, 70000L, 72000L, 1, null, 2000.0, null, 0,
				List.of(new LegRow(1, null, SHOP, HOME, 70000L, 72000L)));

		long[] origDeps = new long[]{t1.depS(), t2.depS(), t3.depS()};
		long[] origArrs = new long[]{t1.arrS(), t2.arrS(), t3.arrS()};

		PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2, s3, s4), List.of(t1, t2, t3));
		DayClock.settle(day, MAX_TIME_S);

		assertEquals(3, day.trips().size());
		for (int i = 0; i < 3; i++) {
			assertTrue(day.trips().get(i).depS() >= origDeps[i],
					"Trip " + i + " moved earlier from " + origDeps[i] + " to " + day.trips().get(i).depS());
			assertTrue(day.trips().get(i).arrS() >= origArrs[i],
					"Trip " + i + " arrival moved earlier from " + origArrs[i] + " to " + day.trips().get(i).arrS());
		}
		assertEquals(70000L, day.trips().get(2).depS()); // Non-overlapping later trip stays untouched
	}

	@Test
	public void a_late_shopping_trip_is_dropped_and_counted(@TempDir Path tmp) throws IOException {
		// Verify through TripGenerator: Home -> Work -> Late Shopping (pushed past 86400) -> Home!
		// Late Shopping is dropped (dropped_activities = 1, not_in_time counted by car_access),
		// Work stay runs on, and the final trip home is generated directly from Work -> Home!
		ModeAccessor walkOnly = writeUniformModeTable(tmp.resolve("walk.csv"), 1.0, 0, 0, 0, 0, 0, 0);
		Path runDir = tmp.resolve("run_late_shop");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		// Home (139.7400, 35.6800) -> Work (139.7500, 35.6800, ~907 m => ~680s walk)
		// Suppose person 1 (car_access=0) arrives at Work at 85200 (23:40), then has Late Shopping at
		// (139.7800, 35.7000, ~3.48 km => ~2610s walk) with transition_s = 85800:
		// planned dep = 85800 - 2610 = 83190 < 85200 => shifted to dep = 85200, arr = 87810 > 86400 -> DROPPED!
		// Then next activity is Home (139.7400, 35.6800) with transition_s = 86300:
		// built from WORK (139.7500, 35.6800) -> HOME (139.7400, 35.6800, ~907 m => ~680s walk)!
		// planned dep = 86300 - 680 = 85620 >= 85200 (< 86400), arr = 86300 <= 86400 -> KEPT!
		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0),
				new HouseholdRow("13101_2", GCODE, 139.7400000, 35.6800000, 16, 1, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(PID, "13101_1", GCODE, 30, 1, 30, "head", 21, 0, 0,
						"work", 139.7500000, 35.6800000, GCODE, 1.0),
				new PersonRow(PID_CAR, "13101_2", GCODE, 40, 1, 40, "head", 21, 1, 0,
						"work", 139.7500000, 35.6800000, GCODE, 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(
						new PersonDayInput(PID, 21, 0, List.of(
								new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(PID, 2, 85200L, 2, 139.7500000, 35.6800000, "work", 0),
								new ActivityRow(PID, 3, 85800L, 100, 139.7720000, 35.6800000, "shop", 0),
								new ActivityRow(PID, 4, 86000L, 100, 139.7750000, 35.6800000, "shop", 0),
								new ActivityRow(PID, 5, 86300L, 1, 139.7400000, 35.6800000, "home", 0))),
						new PersonDayInput(PID_CAR, 21, 2, List.of(
								new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(PID_CAR, 2, 85200L, 2, 139.7500000, 35.6800000, "work", 0),
								new ActivityRow(PID_CAR, 3, 85800L, 100, 139.7720000, 35.6800000, "shop", 0)))));

		TripGenerator.PlainRunResult runRes =
				TripGenerator.generatePlain(rf, p, 1L, country, walkOnly, -1);

		// FailureCounts: 2 persons had not_in_time (PID had 2 dropped shops -> deduplicated to 1 person, car_access=0;
		// PID_CAR had 1 dropped shop -> 1 person, car_access=1).
		assertEquals(2L, runRes.failureCounts().failureCount(GCODE, "not_in_time"));
		assertEquals(1L, runRes.failureCounts().failureCountByCarAccess(GCODE, "not_in_time", false));
		assertEquals(1L, runRes.failureCounts().failureCountByCarAccess(GCODE, "not_in_time", true));

		List<String[]> days = readCsvRows(rf.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
		assertEquals("2", days.get(0)[3]); // PID: 0 + 2 dropped shopping activities = 2
		assertEquals("3", days.get(1)[3]); // PID_CAR: 2 initial + 1 dropped shopping activity = 3

		// Verify PID's trip 2 departs from WORK (139.7500000, 35.6800000) directly to HOME (139.7400000, 35.6800000)!
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"))
				.stream().filter(r -> r[0].equals(Long.toString(PID))).collect(Collectors.toList());
		assertEquals(2, legs.size());
		assertEquals("139.7500000", legs.get(1)[5]);
		assertEquals("35.6800000", legs.get(1)[6]);
		assertEquals("139.7400000", legs.get(1)[7]);
		assertEquals("35.6800000", legs.get(1)[8]);
	}

	@Test
	public void the_trip_home_arriving_at_0040_is_kept_with_arr_88800() {
		// Review Focus #3: trip home departing at 23:50 (85800) and arriving at 00:40 (88800 <= 108000)
		// is kept with true arrival 88800, and final stay has start_s = end_s = 88800.
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 70000L);
		Stay s2 = new Stay(2, WORK, "work", 0, 72000L, 85800L);
		Stay s3 = new Stay(1, HOME, "home", 0, 88800L, 86400L);

		TripRow t1 = new TripRow(1, 2, 70000L, 72000L, 3, "driver", 3600.0, null, 0,
				List.of(new LegRow(3, "driver", HOME, WORK, 70000L, 72000L)));
		TripRow t2 = new TripRow(2, 3, 85800L, 88800L, 3, "driver", 3600.0, null, 0,
				List.of(new LegRow(3, "driver", WORK, HOME, 85800L, 88800L)));

		PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2, s3), List.of(t1, t2));
		DayClock.ClockResult res = DayClock.settle(day, MAX_TIME_S);

		assertEquals(0, res.droppedActivities());
		assertFalse(res.endsAwayFromHome());
		assertEquals(2, day.trips().size());
		assertEquals(85800L, day.trips().get(1).depS());
		assertEquals(88800L, day.trips().get(1).arrS());
		assertEquals(3, day.stays().size());
		assertEquals(88800L, day.stays().get(2).startS());
		assertEquals(88800L, day.stays().get(2).endS());
	}

	@Test
	public void only_the_last_trip_may_pass_midnight(@TempDir Path tmp) throws IOException {
		// Case A, through TripGenerator (S3 fix round, job C item 5; replaces a direct DayClock.settle case whose
		// expected 88800 came from the dropped stay's stale Shop -> Home duration). Home -> Work departs at its
		// transition 85500 and arrives inside the day; Work -> Shop is pushed to depart at that arrival and would
		// arrive after 86400, so Shop is dropped; the trip home is built from Work, pushed to depart at the arrival
		// at Work (its transition 86000 is earlier), and keeps its true arrival after midnight.
		ModeAccessor driverOnly = writeUniformModeTable(tmp.resolve("drv_midnight.csv"), 0, 0, 1.0, 0, 0, 0, 0);
		Path runDir = tmp.resolve("run_last_trip_midnight");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));
		GLonLat shopFar = new GLonLat(139.8500000, 35.7200000, GCODE);
		double carMps = pseudo.res.Speed.get(pseudo.res.ETransport.CAR, p);
		long tWorkShop = (long) (jp.ac.ut.csis.pflow.geom2.DistanceUtils.distance(WORK, shopFar) / carMps);
		long tWorkHome = (long) (jp.ac.ut.csis.pflow.geom2.DistanceUtils.distance(WORK, HOME) / carMps);
		long arrWork = 85500L + tWorkHome; // Home -> Work has the same length as Work -> Home
		assertTrue(arrWork < 86400L, "Home -> Work must arrive inside the day");
		assertTrue(arrWork + tWorkShop > 86400L, "Work -> Shop must miss midnight");
		assertTrue(86000L < arrWork && arrWork + tWorkHome > 86400L,
				"the trip home must be pushed to the arrival at Work and pass midnight");

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 0,
						"work", 139.7800000, 35.6800000, GCODE, 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 21, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 85500L, 2, 139.7800000, 35.6800000, "work", 0),
						new ActivityRow(PID, 3, 85800L, 100, 139.8500000, 35.7200000, "shop", 0),
						new ActivityRow(PID, 4, 86000L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult runRes = TripGenerator.generatePlain(rf, p, 1L, country, driverOnly, -1);
		assertEquals(1L, runRes.failureCounts().failureCount(GCODE, "not_in_time"));
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(2, trips.size());
		assertEquals("85500", trips.get(0)[4]); // Home -> Work departs at its transition
		assertEquals(Long.toString(arrWork), trips.get(0)[5]); // and arrives inside the day
		assertEquals(Long.toString(arrWork), trips.get(1)[4]); // Work -> Home departs at the arrival at Work
		assertEquals(Long.toString(arrWork + tWorkHome), trips.get(1)[5]); // its own Work -> Home time
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals("139.7800000", legs.get(1)[5]); // the trip home leaves from Work
		List<String[]> days = readCsvRows(rf.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
		assertEquals("1", days.get(0)[3]); // Shop dropped

		// Case B: If an earlier return home already arrived after midnight (87000), any later outing + return home
		// is dropped / merged so NO stay or trip before the final one passes 86400!
		Stay b1 = new Stay(1, HOME, "home", 0, 0L, 85000L);
		Stay b2 = new Stay(2, WORK, "work", 0, 85500L, 85800L);
		Stay b3 = new Stay(1, HOME, "home", 0, 87000L, 87100L);
		Stay b4 = new Stay(100, SHOP, "shop", 0, 87500L, 87600L);
		Stay b5 = new Stay(1, HOME, "home", 0, 88000L, 88000L);
		TripRow bt1 = new TripRow(1, 2, 85000L, 85500L, 3, "driver", 1000.0, null, 0,
				List.of(new LegRow(3, "driver", HOME, WORK, 85000L, 85500L)));
		TripRow bt2 = new TripRow(2, 3, 85800L, 87000L, 3, "driver", 1000.0, null, 0,
				List.of(new LegRow(3, "driver", WORK, HOME, 85800L, 87000L)));
		TripRow bt3 = new TripRow(3, 4, 87100L, 87500L, 3, "driver", 1000.0, null, 0,
				List.of(new LegRow(3, "driver", HOME, SHOP, 87100L, 87500L)));
		TripRow bt4 = new TripRow(4, 5, 87600L, 88000L, 3, "driver", 1000.0, null, 0,
				List.of(new LegRow(3, "driver", SHOP, HOME, 87600L, 88000L)));

		PersonDay dayB = new PersonDay(PID, 21, 0, List.of(b1, b2, b3, b4, b5), List.of(bt1, bt2, bt3, bt4));
		DayClock.ClockResult resB = DayClock.settle(dayB, MAX_TIME_S);
		assertEquals(1, resB.droppedActivities()); // Shop dropped
		assertFalse(resB.endsAwayFromHome()); // Already home!
		assertEquals(2, dayB.trips().size());
		assertEquals(3, dayB.stays().size());
		assertTrue(dayB.stays().get(0).endS() <= 86400L);
		assertTrue(dayB.stays().get(1).endS() <= 86400L);
		assertEquals(87000L, dayB.stays().get(2).startS());
		assertEquals(87000L, dayB.stays().get(2).endS());
	}

	/**
	 * S3 fix round, job C item 5: after DayClock drops a stay, the next trip's legs and duration belong to the
	 * dropped stay (Shop -> Home here), so settle refuses to re-time it from Work instead of using them.
	 * The plain trip generator builds that trip afresh from the last kept stay and never hands settle such a day.
	 */
	@Test
	public void settle_refuses_to_re_time_a_trip_from_a_stay_it_dropped() {
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 70000L);
		Stay s2 = new Stay(2, WORK, "work", 0, 72000L, 85500L);
		Stay s3 = new Stay(100, SHOP, "shop", 0, 87000L, 87000L);
		Stay s4 = new Stay(1, HOME, "home", 0, 88800L, 88800L);
		TripRow t1 = new TripRow(1, 2, 70000L, 72000L, 3, "driver", 3600.0, null, 0,
				List.of(new LegRow(3, "driver", HOME, WORK, 70000L, 72000L)));
		TripRow t2 = new TripRow(2, 3, 85500L, 87000L, 3, "driver", 3000.0, null, 0,
				List.of(new LegRow(3, "driver", WORK, SHOP, 85500L, 87000L)));
		TripRow t3 = new TripRow(3, 4, 85800L, 88800L, 3, "driver", 3600.0, null, 0,
				List.of(new LegRow(3, "driver", SHOP, HOME, 85800L, 88800L)));

		PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2, s3, s4), List.of(t1, t2, t3));
		IllegalStateException ex = assertThrows(IllegalStateException.class, () -> DayClock.settle(day, MAX_TIME_S));
		assertTrue(ex.getMessage().contains(Long.toString(PID)) && ex.getMessage().contains("dropped"),
				"Expected the refusal to name the person and the dropped stay, got: " + ex.getMessage());
	}

	@Test
	public void a_trip_home_departing_after_midnight_is_not_made_and_the_day_ends_away(
			@TempDir Path tmp) throws IOException {
		// 1. Direct DayClock.settle: trip home departing at 86400 (and 86700) is omitted, endsAwayFromHome = true,
		// droppedActivities = 0 (not counted as not_in_time).
		for (long lateDep : new long[]{86400L, 86700L}) {
			Stay s1 = new Stay(1, HOME, "home", 0, 0L, 85000L);
			Stay s2 = new Stay(2, WORK, "work", 0, 86400L, lateDep);
			Stay s3 = new Stay(1, HOME, "home", 0, lateDep + 1200L, lateDep + 1200L);
			TripRow t1 = new TripRow(1, 2, 85000L, 86400L, 3, "driver", 3600.0, null, 0,
					List.of(new LegRow(3, "driver", HOME, WORK, 85000L, 86400L)));
			TripRow t2 = new TripRow(2, 3, lateDep, lateDep + 1200L, 3, "driver", 3600.0, null, 0,
					List.of(new LegRow(3, "driver", WORK, HOME, lateDep, lateDep + 1200L)));

			PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2, s3), List.of(t1, t2));
			DayClock.ClockResult res = DayClock.settle(day, MAX_TIME_S);

			assertTrue(res.endsAwayFromHome());
			assertEquals(0, res.droppedActivities());
			assertEquals(1, day.trips().size());
			assertEquals(2, day.stays().size());
			assertEquals(86400L, day.stays().get(1).endS());
			assertEquals(-1, day.dayType());
		}

		// 2. End-to-end through TripGenerator: note day_ends_away == 1, not_in_time == 0, dropped_activities == 0!
		// A trip departs at its transition: the trip home has transition_s = 86400, so it would depart at 24:00 and
		// is not made. Home -> Work (transition 85000) arrives inside the day, Work -> Shop2 (10 m) is pushed to the
		// arrival at Work and arrives inside the day too, so the day ends away at Shop2 with nothing dropped.
		ModeAccessor driverOnly = writeUniformModeTable(tmp.resolve("drv.csv"), 0, 0, 1.0, 0, 0, 0, 0);
		Path runDir = tmp.resolve("run_ends_away");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 0,
						"work", 139.7500000, 35.6800000, GCODE, 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 21, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 85000L, 2, 139.7500000, 35.6800000, "work", 0),
						new ActivityRow(PID, 3, 85100L, 100, 139.7500200, 35.6800000, "shop", 0),
						new ActivityRow(PID, 4, 86400L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult runRes =
				TripGenerator.generatePlain(rf, p, 1L, country, driverOnly, -1);
		assertEquals(1L, runRes.failureCounts().noteCount(GCODE, "day_ends_away"));
		assertEquals(0L, runRes.failureCounts().failureCount(GCODE, "not_in_time"));
		assertEquals(1L, runRes.cities().get(GCODE).personsEndingAwayFromHome());
		List<String[]> days = readCsvRows(rf.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
		assertEquals("-1", days.get(0)[2]);
		assertEquals("0", days.get(0)[3]);
	}

	@Test
	public void min_stay_must_be_a_whole_number_of_seconds_from_0_to_3600() {
		for (String bad : new String[]{null, "", "-1", "3601", "abc", "1.5"}) {
			Properties p = new Properties();
			if (bad != null) {
				p.setProperty("min.stay", bad);
			}
			RuntimeException ex = assertThrows(RuntimeException.class, () -> DayClock.resolveMinStayS(p));
			assertTrue(ex.getMessage() != null && ex.getMessage().contains("min.stay"),
					"Expected error naming min.stay for value " + bad + ", got: " + ex.getMessage());
		}
		assertThrows(RuntimeException.class, () -> DayClock.resolveMinStayS(null));
		for (String good : new String[]{"0", "300", " 3600 "}) {
			Properties p = new Properties();
			p.setProperty("min.stay", good);
			assertEquals(Long.parseLong(good.trim()), DayClock.resolveMinStayS(p));
		}
	}

	@Test
	public void a_run_without_min_stay_stops_naming_the_key() {
		Properties p = plainProps(Paths.get("unused"));
		p.remove("min.stay");
		RuntimeException ex = assertThrows(RuntimeException.class,
				() -> new TripGenerator(new Country(), null, p));
		assertTrue(ex.getMessage() != null && ex.getMessage().contains("min.stay"), ex.getMessage());
	}

	@Test
	public void a_time_above_max_time_stops_the_run(@TempDir Path tmp) throws IOException {
		// 1. Trip home arriving at 108001 > maxTimeS (108000) throws naming person_id
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 85000L);
		Stay s2 = new Stay(2, FAR, "work", 0, 85500L, 85800L);
		Stay s3 = new Stay(1, HOME, "home", 0, 108001L, 108001L);
		TripRow t1 = new TripRow(1, 2, 85000L, 85500L, 1, null, 20000.0, null, 0,
				List.of(new LegRow(1, null, HOME, FAR, 85000L, 85500L)));
		TripRow t2 = new TripRow(2, 3, 85800L, 108001L, 1, null, 20000.0, null, 0,
				List.of(new LegRow(1, null, FAR, HOME, 85800L, 108001L)));

		PersonDay overMax = new PersonDay(PID, 21, 0, List.of(s1, s2, s3), List.of(t1, t2));
		RuntimeException ex = assertThrows(RuntimeException.class, () -> DayClock.settle(overMax, MAX_TIME_S));
		assertTrue(ex.getMessage().contains(Long.toString(PID)),
				"Expected exception message to name person_id " + PID + ", got: " + ex.getMessage());

		// 2. Missing or <= 86400 max.time stops TripGenerator.generatePlain
		ModeAccessor walkOnly = writeUniformModeTable(tmp.resolve("walk_max.csv"), 1.0, 0, 0, 0, 0, 0, 0);
		Path runDir = tmp.resolve("run_bad_max_time");
		Files.createDirectories(runDir.resolve("days/1/activities/13"));
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Files.writeString(runDir.resolve("days/1/activities/13/activities_13101.csv"),
				"person_id,seq,transition_s,purpose,lon,lat,place_kind,place_fallback\n", StandardCharsets.UTF_8);
		Files.writeString(runDir.resolve("days/1/activities/13/daysin_13101.csv"),
				"person_id,labor_today,dropped_activities\n", StandardCharsets.UTF_8);

		for (String badVal : new String[]{null, "", "86400", "50000", "abc"}) {
			Properties badProps = plainProps(runDir);
			if (badVal == null) {
				badProps.remove("max.time");
			} else {
				badProps.setProperty("max.time", badVal);
			}
			RunFolder rf = RunFolder.open(badProps);
			RuntimeException badEx = assertThrows(RuntimeException.class,
					() -> TripGenerator.generatePlain(rf, badProps, 1L, new Country(), walkOnly, -1));
			assertTrue(badEx.getMessage() != null && badEx.getMessage().contains("max.time"),
					"Expected error naming max.time for value " + badVal + ", got: " + badEx.getMessage());
		}
	}

	@Test
	public void departures_never_decrease_within_a_person(@TempDir Path tmp) throws IOException, FactoryException {
		Path runDir = tmp.resolve("fixture_clock");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties prop = plainProps(runDir);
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
		prop.setProperty("numThreads", "2");

		RunFolder rf = RunFolder.open(prop);
		PopulationGenerator.generate(
				FIXTURE_CENSUS.resolve("kajiwara"), rf, 1L,
				new LaborAccessor(FIXTURE_CENSUS.resolve("pre_labor_rate.csv").toString()),
				new EducationAccessor(FIXTURE_CENSUS.resolve("pre_enrollment_rate.csv").toString()));
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, prop, 1L, 0.5, ref);
		ActivityGenerator.generate(
				rf, prop, 1L,
				new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString()),
				ref, FIXTURE_PROC, -1);
		TripGenerator.generatePlain(rf, prop, 1L);

		int totalTrips = 0;
		for (String gcode : new String[]{"13101", "13102"}) {
			List<String[]> stays = readCsvRows(rf.plainTablesDir(1L).resolve("stays/13/stays_" + gcode + ".csv"));
			for (String[] s : stays) {
				long startS = Long.parseLong(s[7]);
				long endS = Long.parseLong(s[8]);
				assertTrue(startS >= 0L && startS <= MAX_TIME_S, "stay start_s out of range: " + startS);
				assertTrue(endS >= startS && endS <= MAX_TIME_S, "stay end_s < start_s: " + startS + ".." + endS);
			}

			List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_" + gcode + ".csv"));
			long prevPid = -1L;
			long prevArr = -1L;
			for (String[] t : trips) {
				totalTrips++;
				long pid = Long.parseLong(t[0]);
				long depS = Long.parseLong(t[4]);
				long arrS = Long.parseLong(t[5]);
				assertTrue(depS >= 0L && depS < 86400L, "trip dep_s out of [0, 86400): " + depS);
				assertTrue(arrS >= depS + 1L && arrS <= MAX_TIME_S, "trip arr_s invalid: " + depS + ".." + arrS);
				if (pid == prevPid) {
					assertTrue(depS >= prevArr,
							"Trip departure " + depS + " < previous arrival " + prevArr + " for person " + pid);
				}
				prevPid = pid;
				prevArr = arrS;
			}
		}
		assertTrue(totalTrips > 0);
	}

	/**
	 * S3 fix round, job C item 6. moved_later follows design 6.2: "Where a trip would overrun the next departure,
	 * times are only ever moved later, never earlier; a stay may shrink to zero; how many were moved is counted."
	 * It counts written trips whose departure the previous arrival pushed later. The separate rule dep_s >= 0
	 * (a first trip whose planned departure is negative starts at 0) is not a move, and a stay at the same point
	 * with no trip of its own has no departure to move.
	 */
	@Test
	public void moved_later_counts_trips_pushed_by_the_previous_arrival_not_a_clamp_to_zero(@TempDir Path tmp)
			throws IOException {
		ModeAccessor driverOnly = writeUniformModeTable(tmp.resolve("drv_moved.csv"), 0, 0, 1.0, 0, 0, 0, 0);
		Path runDir = tmp.resolve("run_moved_later");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		GLonLat home = new GLonLat(139.7400000, 35.6800000, GCODE);
		GLonLat a = new GLonLat(139.7500000, 35.6800000, GCODE);
		GLonLat b = new GLonLat(139.7600000, 35.6800000, GCODE);
		double carMps = pseudo.res.Speed.get(pseudo.res.ETransport.CAR, p);
		long tHA = (long) (jp.ac.ut.csis.pflow.geom2.DistanceUtils.distance(home, a) / carMps);
		long tAB = (long) (jp.ac.ut.csis.pflow.geom2.DistanceUtils.distance(a, b) / carMps);
		assertTrue(tHA > 100L && tAB > 120L, "the moves below need car times above 100 s and 120 s");

		long pClamp = PID;
		long pOverrun = PID_CAR;
		long pSamePoint = 13101000000301L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1),
				new HouseholdRow("13101_2", GCODE, 139.7400000, 35.6800000, 16, 1, 1),
				new HouseholdRow("13101_3", GCODE, 139.7400000, 35.6800000, 16, 1, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(pClamp, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 0,
						"work", 139.7500000, 35.6800000, GCODE, 1.0),
				new PersonRow(pOverrun, "13101_2", GCODE, 35, 1, 35, "head", 21, 1, 0,
						"work", 139.7500000, 35.6800000, GCODE, 1.0),
				new PersonRow(pSamePoint, "13101_3", GCODE, 35, 1, 35, "head", 21, 1, 0,
						"work", 139.7500000, 35.6800000, GCODE, 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(
						// The trip departs at its transition 100, after the day's start: not a move.
						new PersonDayInput(pClamp, 21, 0, List.of(
								new ActivityRow(pClamp, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(pClamp, 2, 100L, 100, 139.7500000, 35.6800000, "shop", 0),
								new ActivityRow(pClamp, 3, 60000L, 1, 139.7400000, 35.6800000, "home", 0))),
						// H -> A departs at 30000 and arrives at 30000 + tHA, after the transition of B (30100):
						// A -> B is pushed to that arrival, moved later, counted.
						new PersonDayInput(pOverrun, 21, 0, List.of(
								new ActivityRow(pOverrun, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(pOverrun, 2, 30000L, 100, 139.7500000, 35.6800000, "shop", 0),
								new ActivityRow(pOverrun, 3, 30100L, 200, 139.7600000, 35.6800000, "restaurant", 0),
								new ActivityRow(pOverrun, 4, 60000L, 1, 139.7400000, 35.6800000, "home", 0))),
						// As above, then a stay at B's point with another purpose (no trip) whose start 30120 is
						// pushed to the arrival at B: the trip is counted once, the stay shift is not a departure.
						new PersonDayInput(pSamePoint, 21, 0, List.of(
								new ActivityRow(pSamePoint, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(pSamePoint, 2, 30000L, 100, 139.7500000, 35.6800000, "shop", 0),
								new ActivityRow(pSamePoint, 3, 30100L, 200, 139.7600000, 35.6800000, "restaurant", 0),
								new ActivityRow(pSamePoint, 4, 30120L, 100, 139.7600000, 35.6800000, "shop", 0),
								new ActivityRow(pSamePoint, 5, 60000L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, driverOnly, -1);
		assertEquals(2L, res.failureCounts().noteCount(GCODE, "moved_later"),
				"one moved trip each for the overrun and the same-point person; none for the clamp to 0");

		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String[]> clamp = trips.stream().filter(r -> r[0].equals(Long.toString(pClamp)))
				.collect(Collectors.toList());
		assertEquals("100", clamp.get(0)[4]);
		assertEquals(Long.toString(100L + tHA), clamp.get(0)[5]);
		for (long pid : new long[]{pOverrun, pSamePoint}) {
			List<String[]> rows = trips.stream().filter(r -> r[0].equals(Long.toString(pid)))
					.collect(Collectors.toList());
			assertEquals("30000", rows.get(0)[4]);
			assertEquals(Long.toString(30000L + tHA), rows.get(0)[5]);
			assertEquals(Long.toString(30000L + tHA), rows.get(1)[4], "A -> B departs at the arrival at A, not at 30100");
			assertEquals(Long.toString(30000L + tHA + tAB), rows.get(1)[5]);
		}
		List<String[]> stays = readCsvRows(rf.plainTablesDir(1L).resolve("stays/13/stays_13101.csv"));
		List<String[]> samePointStays = stays.stream().filter(r -> r[0].equals(Long.toString(pSamePoint)))
				.collect(Collectors.toList());
		assertEquals(Long.toString(30000L + tHA + tAB), samePointStays.get(2)[8], "the restaurant stay shrinks to zero");
		assertEquals(Long.toString(30000L + tHA + tAB), samePointStays.get(3)[7], "the shop stay at B starts at the arrival");
	}
}
