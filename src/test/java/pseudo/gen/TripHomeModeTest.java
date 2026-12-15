package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
import pseudo.core.RunFolder;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;

public class TripHomeModeTest {

	private static final String GCODE = "13101";
	private static final long PID = 13101000000101L;

	/**
	 * Shares array in ModeOption order:
	 * [0]=WALK, [1]=BICYCLE, [2]=CAR_DRIVER, [3]=CAR_PASSENGER, [4]=MOTORBIKE, [5]=BUS, [6]=RAIL.
	 */
	private static ModeAccessor buildModeTable(
			Path csvPath,
			BiFunction<Integer, Integer, double[]> byDistAndPurpose) throws IOException {
		StringBuilder sb = new StringBuilder();
		sb.append("h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n");
		for (int city : new int[]{1, 2}) {
			for (int gender : new int[]{1, 2}) {
				for (int age : new int[]{1, 2, 3, 4}) {
					for (int dist = 2; dist <= 13; dist++) {
						for (int purp : new int[]{1, 2, 5}) {
							double[] w = byDistAndPurpose.apply(dist, purp);
							double walk = w[0];
							double bike = w[1];
							double driver = w[2];
							double pass = w[3];
							double moto = w[4];
							double bus = w[5];
							double rail = w[6];
							double carTot = bus + driver + pass + moto;
							sb.append("1,").append(city).append(',').append(gender).append(',').append(age)
									.append(',').append(dist).append(',').append(purp)
									.append(",0,0,0,0,0,0,")
									.append(rail).append(',').append(carTot).append(',').append(bus).append(',')
									.append(driver).append(',').append(pass).append(',').append(moto).append(',')
									.append(bike).append(',').append(walk).append('\n');
						}
					}
				}
			}
		}
		Files.writeString(csvPath, sb.toString(), StandardCharsets.UTF_8);
		return new ModeAccessor(csvPath.toString());
	}

	private static Properties plainProps(Path runDir) {
		Properties p = new Properties();
		p.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		p.setProperty("run.number", "1");
		p.setProperty("numThreads", "1");
		p.setProperty("speed.walk", "1.33");
		p.setProperty("speed.bicycle", "4.17");
		p.setProperty("speed.car", "5.56");
		p.setProperty("speed.bus", "11.0");
		p.setProperty("speed.train", "11.11");
		p.setProperty("max.station.search.distance", "5000.0");
		p.setProperty("max.walk.distance", "3000.0");
		p.setProperty("max.bicycle.distance", "15000");
		p.setProperty("max.motorbike.distance", "30000");
		p.setProperty("driving.age", "18");
		p.setProperty("motorbike.age", "16");
		p.setProperty("cycling.age", "6");
		p.setProperty("train.service.start", "18000");
		p.setProperty("max.time", "108000");
		p.setProperty("min.stay", "0");
		return p;
	}

	private static RunFolder runOnePerson(
			Path tmp,
			String name,
			ModeAccessor modes,
			Network stations,
			HouseholdRow hh,
			PersonRow person,
			int laborToday,
			List<ActivityRow> activities) throws IOException {
		Path runDir = tmp.resolve(name);
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);

		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(stations);

		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(hh));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(person));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(person.personId, laborToday, 0, activities)));

		TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		return rf;
	}

	private static final class Ran {
		private final RunFolder rf;
		private final TripGenerator.PlainRunResult res;

		Ran(RunFolder rf, TripGenerator.PlainRunResult res) {
			this.rf = rf;
			this.res = res;
		}

		RunFolder rf() {
			return rf;
		}

		TripGenerator.PlainRunResult res() {
			return res;
		}
	}

	private static Ran runOnePersonWithCounts(
			Path tmp,
			String name,
			ModeAccessor modes,
			Network stations,
			HouseholdRow hh,
			PersonRow person,
			int laborToday,
			List<ActivityRow> activities) throws IOException {
		Path runDir = tmp.resolve(name);
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);

		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(stations);

		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(hh));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(person));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(person.personId, laborToday, 0, activities)));

		return new Ran(rf, TripGenerator.generatePlain(rf, p, 1L, country, modes, -1));
	}

	/**
	 * Design 6.1 and 6.2: a bicycle ridden to the home station must bring the person home from it. When the trip
	 * home starts next to the home station there is no train to take, the trip-home fallback gets the person home
	 * (getting home wins) and the bicycle left at the station is counted as a breach.
	 */
	@Test
	public void a_fallback_that_leaves_the_parked_bicycle_at_the_home_station_is_counted(@TempDir Path tmp)
			throws IOException {
		// purp 1 (outbound and trip home): BICYCLE to ST_HOME (dist 2), WALK at the far station (dist 3/4), RAIL far.
		// purp 5 (work -> restaurant next to ST_HOME, ~4.3 km): BUS only.
		ModeAccessor modes = buildModeTable(tmp.resolve("m_left_bike.csv"), (dist, purp) -> {
			if (purp == 1) {
				if (dist == 2) return new double[]{0, 1, 0, 0, 0, 0, 0};
				if (dist <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0};
				return new double[]{0, 0, 0, 0, 0, 0, 1};
			}
			return new double[]{0, 0, 0, 0, 0, 1, 0};
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 30, 1, 30, "head", 21, 0, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 32400L, 2, 139.7900000, 35.6800000, "work", 0),
				new ActivityRow(PID, 3, 61200L, 200, 139.7420000, 35.6810000, "restaurant", 0),
				new ActivityRow(PID, 4, 72000L, 1, 139.7400000, 35.6800000, "home", 0));

		Ran ran = runOnePersonWithCounts(tmp, "left_bike", modes, stations, hh, person, 21, acts);
		List<String[]> trips = readCsvRows(ran.rf().plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String[]> legs = readCsvRows(ran.rf().plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals(3, trips.size());
		assertEquals("4", trips.get(0)[6]); // train out
		assertEquals("2", legs.get(0)[3]); // with the bicycle to ST_HOME
		assertEquals("5", trips.get(1)[6]); // bus to the restaurant next to ST_HOME
		assertEquals("4", trips.get(2)[6]); // the fallback takes the round's best mode, rail
		assertEquals("1", trips.get(2)[10]); // fallback
		assertEquals("1", trips.get(2)[11]); // one leg: the bicycle is not ridden home
		assertEquals(1L, ran.res().failureCounts().noteCount(GCODE, "trip_home_fallback"));
		assertEquals(1L, ran.res().failureCounts().noteCount(GCODE, "trip_home_fallback_vehicle_left"));
		assertEquals(0L, ran.res().failureCounts().noteCount(GCODE, "trip_home_fallback_over_walk_cap"));
		assertEquals(0L, ran.res().failureCounts().noteCount(GCODE, "trip_home_fallback_before_first_train"));
	}

	/**
	 * Task 7 (rule A, North 2026-12-15): the round's longest trip gates the vehicle at the round's first trip.
	 * Home -> A (1.5 km) -> B (1.5 km) -> C (18 km, over the 15 km bicycle bound) -> home. Bicycle and walk only:
	 * the 18 km trip has no mode (walk is over 3 km, bicycle is closed by the round), so that stay is dropped, and
	 * the round starts on foot, not by bicycle. B is 2.1 km from home, so the trip home is a walk.
	 */
	@Test
	public void a_round_with_a_long_third_trip_does_not_start_by_bicycle(@TempDir Path tmp) throws IOException {
		// WALK 0.01, BICYCLE 0.99 at every distance: without the rule the first trip rides.
		ModeAccessor modes = buildModeTable(tmp.resolve("m_long_third.csv"),
				(dist, purp) -> new double[]{0.01, 0.99, 0, 0, 0, 0, 0});
		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 30, 1, 30, "head", 21, 0, 1,
				"work", 139.7400000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 28000L, 100, 139.7566000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 32000L, 100, 139.7566000, 35.6935000, "shop", 0),
				new ActivityRow(PID, 4, 40000L, 100, 139.9554000, 35.6935000, "shop", 0),
				new ActivityRow(PID, 5, 70000L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "long_third", modes, new Network(true, false), hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(3, trips.size());
		for (String[] trip : trips) {
			assertEquals("1", trip[6], "the round starts on foot, no trip of it is by bicycle");
		}
		List<String[]> days = readCsvRows(rf.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
		assertEquals("1", days.get(0)[3]); // dropped_activities: the 18 km stay
		assertTrue(readCounts(rf).contains("\"no_usable_mode\": 1"), readCounts(rf));
	}

	/** The longest trip is counted to the day's last stay when the round never returns home. */
	@Test
	public void a_round_that_never_returns_home_is_measured_to_the_last_stay(@TempDir Path tmp)
			throws IOException {
		ModeAccessor modes = buildModeTable(tmp.resolve("m_never_home.csv"),
				(dist, purp) -> new double[]{0.01, 0.99, 0, 0, 0, 0, 0});
		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 30, 1, 30, "head", 21, 0, 1,
				"work", 139.7400000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 28000L, 100, 139.7566000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 32000L, 100, 139.7566000, 35.6935000, "shop", 0),
				new ActivityRow(PID, 4, 40000L, 100, 139.9554000, 35.6935000, "shop", 0));

		RunFolder rf = runOnePerson(tmp, "never_home", modes, new Network(true, false), hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(2, trips.size());
		for (String[] trip : trips) {
			assertEquals("1", trip[6], "the round's last stay is 18 km on: bicycle is closed from the start");
		}
		assertTrue(readCounts(rf).contains("\"no_usable_mode\": 1"), readCounts(rf));
	}

	/** A long later round does not gate an earlier round that returned home: the round ends at home. */
	@Test
	public void a_later_long_round_does_not_gate_an_earlier_short_one(@TempDir Path tmp) throws IOException {
		ModeAccessor modes = buildModeTable(tmp.resolve("m_two_rounds.csv"),
				(dist, purp) -> new double[]{0, 1, 0, 0, 0, 0, 0});
		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 30, 1, 30, "head", 21, 0, 1,
				"work", 139.7400000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 28000L, 100, 139.7566000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 36000L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 4, 50000L, 100, 139.9554000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 5, 70000L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "two_rounds", modes, new Network(true, false), hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertTrue(trips.size() >= 2, "the short round is kept");
		assertEquals("2", trips.get(0)[6]); // home -> shop by bicycle
		assertEquals("2", trips.get(1)[6]); // shop -> home by bicycle
	}

	private static List<String[]> readCsvRows(Path csv) throws IOException {
		List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
		return lines.subList(1, lines.size()).stream()
				.map(line -> line.split(",", -1))
				.collect(Collectors.toList());
	}

	@Test
	public void working_at_home_ends_the_round(@TempDir Path tmp) throws IOException {
		// purp 5 (SHOP/FREE) at ~1 km (dist<=5): WALK=1.0; at ~3 km (dist>=6): CAR_DRIVER=1.0
		// purp 1 (OFFICE): CAR_DRIVER=0.0, WALK=1.0
		ModeAccessor modes = buildModeTable(tmp.resolve("m_wah.csv"), (dist, purp) -> {
			if (purp == 5 && dist <= 5) {
				return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK
			}
			if (purp == 5) {
				return new double[]{0, 0, 1, 0, 0, 0, 0}; // CAR_DRIVER
			}
			return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK
		});

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 1,
				"work", 139.7400000, 35.6800000, GCODE, 1.0);

		// Round 1: home -> shop1 (~800 m, WALK) -> shop2 (~3.6 km, CAR_DRIVER=0.9 + WALK=0.1 -> CAR_DRIVER closed -> WALK)
		//          -> work-at-home (purpose 2, place_kind "home", WALK).
		// Round 2: work-at-home -> far shop (~3.6 km, CAR_DRIVER=0.9 + WALK=0.1 -> CAR_DRIVER unlocked -> CAR_DRIVER)
		//          -> home (CAR_DRIVER).
		ModeAccessor modes2 = buildModeTable(tmp.resolve("m_wah2.csv"), (dist, purp) -> {
			if (purp == 5 && dist <= 5) {
				return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK
			}
			if (purp == 5) {
				return new double[]{0.0001, 0, 0.9999, 0, 0, 0, 0}; // CAR_DRIVER unless closed
			}
			return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK
		});
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 28000L, 100, 139.7480000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 32000L, 100, 139.7700000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 4, 38000L, 2, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 5, 60000L, 100, 139.7800000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 6, 70000L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "wah", modes2, new Network(true, false), hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(5, trips.size());
		assertEquals("1", trips.get(0)[6]); // Round 1 trip 1: WALK
		assertEquals("1", trips.get(1)[6]); // Round 1 trip 2 (~3.6 km): CAR_DRIVER closed -> WALK
		assertEquals("1", trips.get(2)[6]); // Round 1 trip 3 to work-at-home: WALK
		assertEquals("3", trips.get(3)[6]); // Round 2 trip 1 from work-at-home: CAR_DRIVER unlocked!
		assertEquals("driver", trips.get(3)[7]);
		assertEquals("3", trips.get(4)[6]); // Round 2 trip 2 home: CAR_DRIVER
		assertEquals("driver", trips.get(4)[7]);

		// Symmetric check: Round 1 drives out (~3.6 km, CAR_DRIVER), returns to work-at-home (forced CAR_DRIVER
		// even though purp 1 offers WALK=1.0), then Round 2 leaves work-at-home (~800 m, WALK) without the car!
		List<ActivityRow> actsSym = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 30000L, 100, 139.7800000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 36000L, 2, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 4, 60000L, 100, 139.7480000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 5, 70000L, 1, 139.7400000, 35.6800000, "home", 0));
		RunFolder rfSym = runOnePerson(tmp, "wah_sym", modes, new Network(true, false), hh, person, 21, actsSym);
		List<String[]> symTrips = readCsvRows(rfSym.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(4, symTrips.size());
		assertEquals("3", symTrips.get(0)[6]); // Round 1 out: CAR_DRIVER
		assertEquals("3", symTrips.get(1)[6]); // Round 1 back to work-at-home: forced CAR_DRIVER
		assertEquals("1", symTrips.get(2)[6]); // Round 2 out from work-at-home: freed to WALK!
		assertEquals("1", symTrips.get(3)[6]); // Round 2 back home: WALK
	}

	@Test
	public void trip_home_after_train_out_and_walk_at_lunch_is_not_car(@TempDir Path tmp) throws IOException {
		// Outbound home -> work (~4.5 km, distCode 9: 4..5 km): RAIL=1.0 so Trip 1 goes out by train.
		// Lunch work -> restaurant (~7.2 km away, >5 km from any station): purp 5 WALK=1.0.
		// Return restaurant -> home (~9.8 km, distCode 10: 5..10 km, >3 km AND station1 == null):
		// WALK=0.5, CAR_DRIVER=0.5, RAIL=0.5 -> CAR_DRIVER closed by VehicleRule, RAIL closed by missing station -> WALK!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_t2.csv"), (dist, purp) -> {
			if (purp == 1 && dist >= 10) {
				return new double[]{0.5, 0, 0.5, 0, 0, 0, 0.5};
			}
			if (purp == 1 && dist >= 8) {
				return new double[]{0, 0, 0, 0, 0, 0, 1.0}; // RAIL out to work (~4.5 km, dist 9)
			}
			return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK for <= 3 km station legs and lunch
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7580000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);

		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 32400L, 2, 139.7900000, 35.6800000, "work", 0),
				new ActivityRow(PID, 3, 45000L, 200, 139.8180000, 35.6800000, "restaurant", 0),
				new ActivityRow(PID, 4, 68400L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "t2_no_car", modes, stations, hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(3, trips.size());
		assertNotEquals("3", trips.get(0)[6]);
		assertEquals("1", trips.get(1)[6]); // walk at lunch (<= 3000 m)
		assertNotEquals("3", trips.get(2)[6]); // trip home is NOT car!
		assertEquals("4", trips.get(2)[6]); // TripHomeFallback picks highest-ranked mode of round (RAIL > WALK)
		assertEquals("1", trips.get(2)[10]); // fallback = 1
	}

	@Test
	public void trip_home_uses_the_commute_row_for_a_worker(@TempDir Path tmp) throws IOException {
		// purp 1 (OFFICE): BUS=1.0
		// purp 2 (SCHOOL): RAIL=1.0 (for dist>=6), WALK=1.0 (for dist<6)
		// purp 5 (FREE/SHOP): WALK=1.0
		ModeAccessor modes = buildModeTable(tmp.resolve("m_commute_row.csv"), (dist, purp) -> {
			if (purp == 1) {
				return new double[]{0, 0, 0, 0, 0, 1, 0}; // BUS
			}
			if (purp == 2) {
				return dist >= 6
						? new double[]{0, 0, 0, 0, 0, 0, 1} // RAIL
						: new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK
			}
			return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_DEST", 139.7640000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow worker = new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 0, 0,
				"work", 139.7650000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 36000L, 100, 139.7650000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 60000L, 1, 139.7400000, 35.6800000, "home", 0));

		// Worker (laborToday=21): SHOP out uses purp 5 (WALK), trip HOME uses purp 1 OFFICE (BUS)
		RunFolder rfWorker = runOnePerson(tmp, "home_worker", modes, stations, hh, worker, 21, acts);
		List<String[]> workerTrips = readCsvRows(rfWorker.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals("1", workerTrips.get(0)[6]);
		assertEquals("5", workerTrips.get(1)[6]);

		// Student (laborToday=14): SHOP out uses purp 5 (WALK), trip HOME uses purp 2 SCHOOL (RAIL)
		PersonRow student = new PersonRow(PID, "13101_1", GCODE, 16, 1, 16, "child", 14, 0, 0,
				"school", 139.7900000, 35.6800000, GCODE, 1.0);
		RunFolder rfStudent = runOnePerson(tmp, "home_student", modes, stations, hh, student, 14, acts);
		List<String[]> studentTrips = readCsvRows(rfStudent.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals("1", studentTrips.get(0)[6]);
		assertEquals("4", studentTrips.get(1)[6]);

		// Worker on day off (laborToday=23): trip HOME uses purp 5 FREE (WALK)
		RunFolder rfDayOff = runOnePerson(tmp, "home_dayoff", modes, stations, hh, worker, 23, acts);
		List<String[]> dayOffTrips = readCsvRows(rfDayOff.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals("1", dayOffTrips.get(0)[6]);
		assertEquals("1", dayOffTrips.get(1)[6]);
	}

	@Test
	public void no_own_vehicle_leg_at_the_far_station(@TempDir Path tmp) throws IOException {
		// dist 2 (~90 m, home -> ST_HOME): WALK=1.0
		// dist 3 (~317 m, ST_WORK -> work, far end!): BICYCLE=0.3, CAR_DRIVER=0.3, MOTORBIKE=0.3, BUS=0.1
		// dist >= 6: RAIL=1.0
		ModeAccessor modes = buildModeTable(tmp.resolve("m_far_own.csv"), (dist, purp) -> {
			if (dist == 2) {
				return new double[]{1, 0, 0, 0, 0, 0, 0};
			}
			if (dist == 3) {
				return new double[]{0, 0.3, 0.3, 0, 0.3, 0.1, 0};
			}
			return new double[]{0, 0, 0, 0, 0, 0, 1};
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 32400L, 2, 139.7900000, 35.6800000, "work", 0),
				new ActivityRow(PID, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "far_own", modes, stations, hh, person, 21, acts);
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals(6, legs.size());
		assertEquals("1", legs.get(0)[3]); // home -> ST_HOME: WALK
		assertEquals("4", legs.get(1)[3]); // rail
		assertEquals("5", legs.get(2)[3]); // ST_WORK -> work (far end): BUS (bicycle/driver/motorbike closed!)
		assertEquals("5", legs.get(3)[3]); // work -> ST_WORK (far end): BUS
		assertEquals("4", legs.get(4)[3]); // rail
		assertEquals("1", legs.get(5)[3]); // ST_HOME -> home: WALK
	}

	@Test
	public void no_passenger_leg_at_the_far_station_as_the_constant_stands(@TempDir Path tmp) throws IOException {
		ModeAccessor modes = buildModeTable(tmp.resolve("m_far_pass.csv"), (dist, purp) -> {
			if (dist == 2) {
				return new double[]{1, 0, 0, 0, 0, 0, 0};
			}
			if (dist == 3) {
				return new double[]{0.1, 0, 0, 0.9, 0, 0, 0}; // CAR_PASSENGER=0.9, WALK=0.1 at far end
			}
			return new double[]{0, 0, 0, 0, 0, 0, 1};
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 2, 2, 2);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 32400L, 2, 139.7900000, 35.6800000, "work", 0),
				new ActivityRow(PID, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "far_pass", modes, stations, hh, person, 21, acts);
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals("1", legs.get(2)[3]); // ST_WORK -> work: WALK, not CAR_PASSENGER
		assertEquals("1", legs.get(3)[3]); // work -> ST_WORK: WALK, not CAR_PASSENGER
	}

	@Test
	public void a_motorbike_leg_is_offered_on_the_home_side_without_a_household_car(@TempDir Path tmp) throws IOException {
		ModeAccessor modes = buildModeTable(tmp.resolve("m_home_moto.csv"), (dist, purp) -> {
			if (dist == 2) {
				return new double[]{0, 0, 0, 0, 1, 0, 0}; // MOTORBIKE at home end
			}
			if (dist == 3) {
				return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK at far end
			}
			return new double[]{0, 0, 0, 0, 0, 0, 1};
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 30, 1, 30, "head", 21, 0, 0,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 32400L, 2, 139.7900000, 35.6800000, "work", 0));

		RunFolder rf = runOnePerson(tmp, "home_moto", modes, stations, hh, person, 21, acts);
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals(3, legs.size());
		assertEquals("3", legs.get(0)[3]);
		assertEquals("motorbike", legs.get(0)[4]);
	}

	@Test
	public void car_driven_to_the_station_is_driven_back_from_it(@TempDir Path tmp) throws IOException {
		// Outbound OFFICE (purp 1): RAIL=1.0 at dist>=6; CAR_DRIVER=1.0 at dist 2 (home->ST_HOME); WALK=1.0 at dist 3
		// Return (worker day off = NO, let's make student/worker return or make dist 2 on return have WALK=1.0?
		// Better: outbound goes to SHOP (purp 5: RAIL=1.0, dist 2 CAR_DRIVER=1.0), return HOME uses worker OFFICE (purp 1: BUS=1.0, dist 2 WALK=1.0)!
		// Even though OFFICE offers BUS=1.0 and WALK=1.0 at dist 2, parked CAR_DRIVER forces RAIL + CAR_DRIVER home!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_parked_car.csv"), (dist, purp) -> {
			if (purp == 5) {
				if (dist == 2) return new double[]{0, 0, 1, 0, 0, 0, 0}; // CAR_DRIVER to ST_HOME
				if (dist == 3) return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK at far station
				return new double[]{0, 0, 0, 0, 0, 0, 1}; // RAIL
			}
			// purp 1 (OFFICE, used on trip home): wants BUS=1.0 and WALK=1.0
			if (dist <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0};
			return new double[]{0, 0, 0, 0, 0, 1, 0};
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_SHOP", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 40, 1, 40, "head", 21, 1, 0,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 36000L, 100, 139.7900000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 60000L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "parked_car", modes, stations, hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals("4", trips.get(0)[6]);
		assertEquals("4", trips.get(1)[6]); // forced to RAIL back to ST_HOME!
		assertEquals("3", legs.get(0)[3]);
		assertEquals("driver", legs.get(0)[4]);
		assertEquals("3", legs.get(5)[3]); // last leg driven back from ST_HOME!
		assertEquals("driver", legs.get(5)[4]);
	}

	@Test
	public void motorbike_ridden_to_the_station_is_ridden_back_from_it(@TempDir Path tmp) throws IOException {
		ModeAccessor modes = buildModeTable(tmp.resolve("m_parked_moto.csv"), (dist, purp) -> {
			if (purp == 5) {
				if (dist == 2) return new double[]{0, 0, 0, 0, 1, 0, 0}; // MOTORBIKE to ST_HOME
				if (dist == 3) return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK at far station
				return new double[]{0, 0, 0, 0, 0, 0, 1}; // RAIL
			}
			if (dist <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0};
			return new double[]{0, 0, 0, 0, 0, 1, 0};
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_SHOP", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 30, 1, 30, "head", 21, 0, 0,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 36000L, 100, 139.7900000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 60000L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "parked_moto", modes, stations, hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals("4", trips.get(1)[6]);
		assertEquals("3", legs.get(0)[3]);
		assertEquals("motorbike", legs.get(0)[4]);
		assertEquals("3", legs.get(5)[3]);
		assertEquals("motorbike", legs.get(5)[4]);
	}

	@Test
	public void a_driver_leg_needs_car_access_and_a_passenger_leg_needs_a_household_car(@TempDir Path tmp)
			throws IOException {
		// dist 2 (home -> ST_HOME): CAR_DRIVER=0.45, CAR_PASSENGER=0.45, BUS=0.10
		// dist 3 (ST_WORK -> work): WALK=1.0
		// dist >= 6: RAIL=1.0
		ModeAccessor modes = buildModeTable(tmp.resolve("m_leg_gates.csv"), (dist, purp) -> {
			if (dist == 2) return new double[]{0, 0, 0.45, 0.45, 0, 0.10, 0};
			if (dist == 3) return new double[]{1, 0, 0, 0, 0, 0, 0};
			return new double[]{0, 0, 0, 0, 0, 0, 1};
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7865000, 35.6800000));
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 32400L, 2, 139.7900000, 35.6800000, "work", 0));

		// No car in household -> neither driver nor passenger allowed -> BUS
		RunFolder rfNoCar = runOnePerson(
				tmp, "leg_nocar", modes, stations,
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0),
				new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7900000, 35.6800000, GCODE, 1.0),
				21, acts);
		assertEquals("5", readCsvRows(rfNoCar.plainTablesDir(1L).resolve("legs/13/legs_13101.csv")).get(0)[3]);

		// Now remove BUS so only CAR_DRIVER=0.5 and CAR_PASSENGER=0.5 remain at dist 2
		ModeAccessor onlyCarLegModes = buildModeTable(tmp.resolve("m_leg_caronly.csv"), (dist, purp) -> {
			if (dist == 2) return new double[]{0, 0, 0.5, 0.5, 0, 0, 0};
			if (dist == 3) return new double[]{1, 0, 0, 0, 0, 0, 0};
			return new double[]{0, 0, 0, 0, 0, 0, 1};
		});

		// Person without car in household where another member has car -> passenger
		RunFolder rfPass = runOnePerson(
				tmp, "leg_pass", onlyCarLegModes, stations,
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 2, 2, 1),
				new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "spouse", 21, 0, 0,
						"work", 139.7900000, 35.6800000, GCODE, 1.0),
				21, acts);
		String[] passLeg = readCsvRows(rfPass.plainTablesDir(1L).resolve("legs/13/legs_13101.csv")).get(0);
		assertEquals("3", passLeg[3]);
		assertEquals("passenger", passLeg[4]);

		// Person with car alone in household -> driver (passenger closed)
		RunFolder rfDriver = runOnePerson(
				tmp, "leg_driver", onlyCarLegModes, stations,
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1),
				new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 0,
						"work", 139.7900000, 35.6800000, GCODE, 1.0),
				21, acts);
		String[] drvLeg = readCsvRows(rfDriver.plainTablesDir(1L).resolve("legs/13/legs_13101.csv")).get(0);
		assertEquals("3", drvLeg[3]);
		assertEquals("driver", drvLeg[4]);
	}

	@Test
	public void bicycle_ridden_to_the_station_is_ridden_back_from_it(@TempDir Path tmp) throws IOException {
		// purp 5 (SHOP): RAIL=1.0 at dist>=6, BICYCLE=0.9 + WALK=0.1 at dist 2/3/4/5
		// Wait: on outbound (purp 1 OFFICE): dist 2 BICYCLE=1.0, dist 3 WALK=1.0, dist>=6 RAIL=1.0
		// At lunch (work -> lunch, purp 5, ~500m dist 4): BICYCLE=0.9, WALK=0.1 -> parked bicycle closes BICYCLE -> WALK!
		// On return (lunch -> home, purp 1): forced to RAIL to ST_HOME and BICYCLE back to home!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_parked_bike.csv"), (dist, purp) -> {
			if (purp == 1) {
				if (dist == 2) return new double[]{0, 1, 0, 0, 0, 0, 0}; // BICYCLE to ST_HOME
				if (dist <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK at far station
				return new double[]{0, 0, 0, 0, 0, 0, 1}; // RAIL
			}
			// purp 5 (lunch): wants BICYCLE=0.9, WALK=0.1
			return new double[]{0.1, 0.9, 0, 0, 0, 0, 0};
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 30, 1, 30, "head", 21, 0, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 32400L, 2, 139.7900000, 35.6800000, "work", 0),
				new ActivityRow(PID, 3, 45000L, 200, 139.7880000, 35.6820000, "restaurant", 0),
				new ActivityRow(PID, 4, 68400L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "parked_bike", modes, stations, hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals(3, trips.size());
		assertEquals("4", trips.get(0)[6]); // train out
		assertEquals("1", trips.get(1)[6]); // lunch trip cannot cycle (WALK)
		assertEquals("4", trips.get(2)[6]); // train home
		assertEquals("2", legs.get(0)[3]); // outbound leg 1: BICYCLE to ST_HOME
		assertEquals("2", legs.get(legs.size() - 1)[3]); // return last leg: BICYCLE from ST_HOME
	}

	@Test
	public void walked_to_the_station_cannot_cycle_back_from_it(@TempDir Path tmp) throws IOException {
		// Outbound goes to SHOP (purp 5): RAIL=1.0 at dist>=6, WALK=1.0 at dist 2 & 3
		// Return HOME uses worker OFFICE (purp 1): RAIL=1.0 at dist>=6, BICYCLE=0.9 + BUS=0.1 at dist 2 (ST_HOME->home), WALK=1.0 at dist 3
		ModeAccessor modes = buildModeTable(tmp.resolve("m_walked_st.csv"), (dist, purp) -> {
			if (purp == 5) {
				if (dist <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK to/from stations
				return new double[]{0, 0, 0, 0, 0, 0, 1}; // RAIL
			}
			if (dist == 2) return new double[]{0, 0.9, 0, 0, 0, 0.1, 0}; // BICYCLE=0.9, BUS=0.1 at ST_HOME
			if (dist == 3) return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK at far station
			return new double[]{0, 0, 0, 0, 0, 0, 1}; // RAIL
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_SHOP", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 30, 1, 30, "head", 21, 0, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 36000L, 100, 139.7900000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 60000L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "walked_st", modes, stations, hh, person, 21, acts);
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals("1", legs.get(0)[3]); // walked to ST_HOME
		assertEquals("5", legs.get(5)[3]); // cannot cycle back from ST_HOME -> BUS!
	}

	@Test
	public void a_round_begun_on_foot_has_no_bicycle_leg_on_a_rail_trip_home(@TempDir Path tmp) throws IOException {
		// Trip 1 (home -> shop1, purp 5, ~1.5 km dist 5): WALK=1.0
		// Trip 2 (shop1 -> work, purp 1, ~4 km dist 7): BUS=1.0
		// Trip 3 (work -> home, purp 1, ~4.5 km dist 7): let's make purp 5=WALK, purp 1 at dist>=6 RAIL=1.0,
		// and at dist 2 (ST_HOME -> home) BICYCLE=0.9, WALK=0.1!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_foot_round.csv"), (dist, purp) -> {
			if (purp == 5) {
				return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK on Trip 1
			}
			if (dist == 2) return new double[]{0.1, 0.9, 0, 0, 0, 0, 0}; // BICYCLE=0.9, WALK=0.1 at ST_HOME
			if (dist == 3) return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK at ST_WORK
			return new double[]{0, 0, 0, 0, 0, 0, 1}; // RAIL
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 30, 1, 30, "head", 21, 0, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 30000L, 100, 139.7420000, 35.6810000, "shop", 0),
				new ActivityRow(PID, 3, 36000L, 2, 139.7900000, 35.6800000, "work", 0),
				new ActivityRow(PID, 4, 68400L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "foot_round", modes, stations, hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals("1", trips.get(0)[6]); // Trip 1 on foot
		assertEquals("4", trips.get(2)[6]); // Trip 3 by rail home
		assertEquals("1", legs.get(legs.size() - 1)[3]); // Last leg ST_HOME -> home is WALK, NOT BICYCLE!
	}

	@Test
	public void a_later_rail_trip_of_a_round_has_walk_or_bus_at_both_ends(@TempDir Path tmp) throws IOException {
		// Household has carMembers=2 so CAR_PASSENGER is allowed on home ends.
		// Trip 1 (home -> shop near ST_HOME, purp 5): WALK=1.0
		// Trip 2 (shop near ST_HOME -> work near ST_WORK, purp 1): RAIL=1.0; station legs have CAR_PASSENGER=0.9, BUS=0.1.
		// Even though Trip 2 boards at ST_HOME (the station nearest home!), Trip 2 neither leaves nor reaches a
		// "home" stay, so BOTH ends are far ends (FAR_END_OPTIONS = {WALK, BUS}) -> BUS at both ends!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_mid_rail.csv"), (dist, purp) -> {
			if (purp == 5) return new double[]{1, 0, 0, 0, 0, 0, 0};
			if (dist <= 4) return new double[]{0, 0, 0, 0.9, 0, 0.1, 0}; // CAR_PASSENGER=0.9, BUS=0.1
			return new double[]{0, 0, 0, 0, 0, 0, 1}; // RAIL
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 2, 2, 2);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 30000L, 100, 139.7405000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 36000L, 2, 139.7900000, 35.6800000, "work", 0));

		RunFolder rf = runOnePerson(tmp, "mid_rail", modes, stations, hh, person, 21, acts);
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		// Leg 0 is Trip 1 (WALK); Legs 1, 2, 3 are Trip 2 (access, rail, egress)
		assertEquals(4, legs.size());
		assertEquals("5", legs.get(1)[3]); // BUS at ST_HOME (far end of intermediate trip!)
		assertEquals("4", legs.get(2)[3]); // RAIL
		assertEquals("5", legs.get(3)[3]); // BUS at ST_WORK (far end!)
	}

	@Test
	public void the_trip_home_goes_by_rail_to_the_station_where_the_bicycle_is(@TempDir Path tmp) throws IOException {
		// Outbound to SHOP (purp 5): RAIL=1.0 at dist>=6, BICYCLE=1.0 at dist 2 (~90 m to ST_HOME), WALK=1.0 at dist 3.
		// Return HOME (worker -> purp 1 OFFICE): mode table offers only BUS=1.0 at dist>=6 and WALK=1.0 at dist<=5!
		// Because the bicycle is parked at ST_HOME (139.7410000, 35.6800000), the trip home MUST go by RAIL to ST_HOME
		// and ride BICYCLE from ST_HOME to home!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_bike_station.csv"), (dist, purp) -> {
			if (purp == 5) {
				if (dist == 2) return new double[]{0, 1, 0, 0, 0, 0, 0}; // BICYCLE to ST_HOME
				if (dist <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK at far station
				return new double[]{0, 0, 0, 0, 0, 0, 1}; // RAIL
			}
			// purp 1 (OFFICE): offers NO rail at all, only BUS/WALK
			if (dist <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0};
			return new double[]{0, 0, 0, 0, 0, 1, 0};
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_OTHER_NEAR_HOME", 139.7360000, 35.6800000));
		stations.addNode(new Node("ST_SHOP", 139.7865000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 28, 1, 28, "head", 21, 0, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 36000L, 100, 139.7900000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 60000L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "bike_station", modes, stations, hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals("4", trips.get(1)[6]); // return trip by RAIL
		assertEquals("139.7410000", legs.get(4)[7]); // rail leg arrives at ST_HOME (where the bicycle is)
		assertEquals("139.7410000", legs.get(5)[5]); // last leg departs ST_HOME
		assertEquals("2", legs.get(5)[3]); // BICYCLE

		// Also verify trip_home_fallback when the last away stop shares ST_HOME (~227 m from ST_HOME, dist 3):
		List<ActivityRow> sameStActs = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 36000L, 100, 139.7900000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 50000L, 200, 139.7435000, 35.6800000, "restaurant", 0),
				new ActivityRow(PID, 4, 60000L, 1, 139.7400000, 35.6800000, "home", 0));
		RunFolder rfNoRail = runOnePerson(tmp, "bike_same_st_fallback", modes, stations, hh, person, 21, sameStActs);
		List<String[]> noRailTrips = readCsvRows(rfNoRail.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals("4", noRailTrips.get(2)[6]); // straight-line rail fallback
		assertEquals("1", noRailTrips.get(2)[10]); // fallback = 1
		assertEquals("1", noRailTrips.get(2)[11]); // n_legs = 1
		String counts = Files.readString(rfNoRail.plainTripCountsFile(1L), StandardCharsets.UTF_8);
		assertTrue(counts.contains("\"trip_home_fallback\": 1"), counts);
		assertTrue(!counts.contains("parked_vehicle_no_rail"), counts);
	}

	@Test
	public void rail_is_closed_when_both_ends_share_a_station_on_the_way_home(@TempDir Path tmp) throws IOException {
		// Both home (139.7400) and shop (139.7480, ~730 m away) have nearest station ST_HOME (139.7440).
		// Outbound (purp 5): WALK=1.0. Return HOME (worker -> purp 1 OFFICE): RAIL=0.9, BUS=0.1.
		// Because both ends share ST_HOME on the way home, RAIL is closed and return trip chooses BUS (mode 5)!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_same_station_home.csv"), (dist, purp) -> {
			if (purp == 5) return new double[]{1, 0, 0, 0, 0, 0, 0};
			return new double[]{0, 0, 0, 0, 0, 0.1, 0.9}; // RAIL=0.9, BUS=0.1
		});

		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7440000, 35.6800000));
		stations.addNode(new Node("ST_FAR", 139.8000000, 35.6800000));

		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 0, 0,
				"work", 139.8000000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 36000L, 100, 139.7480000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 60000L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "same_station_home", modes, stations, hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(2, trips.size());
		assertEquals("1", trips.get(0)[6]); // outbound WALK
		assertEquals("5", trips.get(1)[6]); // return BUS (RAIL closed because both ends share ST_HOME!)
	}

	// ---- S3 fix round, job C item 7 ----
	// The four scenarios below use the original inputs that #43 (cd35541) moved so that walks stay under 3 km.
	// Each pins what the Task 8 limits give today; none is a ruling on what they should give. The fallback's
	// behaviour against the limits waits on North's ruling and is not changed here.

	private static String readCounts(RunFolder rf) throws IOException {
		return Files.readString(rf.plainTripCountsFile(1L), StandardCharsets.UTF_8);
	}

	@Test
	public void limit_walk_cap_drops_the_far_shop_on_the_original_working_at_home_day(@TempDir Path tmp)
			throws IOException {
		// Limit: max.walk.distance (3000 m). Shop 1 -> shop 2 at 139.7880 is about 3.6 km. WALK is over the cap
		// and CAR_DRIVER is closed by the vehicle rule (the round began on foot), so the menu is empty and the
		// non-home activity is dropped (no_usable_mode). Before #43 this day had 5 trips with a 3.6 km walk.
		ModeAccessor modes2 = buildModeTable(tmp.resolve("m_wah2.csv"), (dist, purp) -> {
			if (purp == 5 && dist <= 5) {
				return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK
			}
			if (purp == 5) {
				return new double[]{0.0001, 0, 0.9999, 0, 0, 0, 0}; // CAR_DRIVER unless closed
			}
			return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK
		});
		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 1,
				"work", 139.7400000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 28000L, 100, 139.7480000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 32000L, 100, 139.7880000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 4, 38000L, 2, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 5, 60000L, 100, 139.7800000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 6, 70000L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "wah_original", modes2, new Network(true, false), hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(4, trips.size());
		assertEquals("1", trips.get(0)[6]); // home -> shop 1: WALK
		assertEquals("2", trips.get(1)[2]); // shop 1 ...
		assertEquals("3", trips.get(1)[3]); // ... -> work-at-home: shop 2 is gone
		assertEquals("1", trips.get(1)[6]); // WALK
		assertEquals("3", trips.get(2)[6]); // round 2 from work-at-home: CAR_DRIVER
		assertEquals("driver", trips.get(2)[7]);
		assertEquals("3", trips.get(3)[6]);
		List<String[]> days = readCsvRows(rf.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
		assertEquals("1", days.get(0)[3]); // dropped_activities
		assertTrue(readCounts(rf).contains("\"no_usable_mode\": 1"), readCounts(rf));
	}

	@Test
	public void limit_walk_cap_drops_the_far_lunch_on_the_original_t2_day(@TempDir Path tmp) throws IOException {
		// Limit: max.walk.distance (3000 m). The lunch place at (139.8200, 35.7400) is about 7.2 km from work and
		// the purpose-5 row offers only WALK, so the lunch is dropped (no_usable_mode). The trip home then leaves
		// from work (about 4.5 km, purpose-1 row RAIL=1.0) by rail through ST_WORK and ST_HOME. Before #43 the
		// day walked 7.2 km to lunch and walked about 9.8 km home.
		ModeAccessor modes = buildModeTable(tmp.resolve("m_t2.csv"), (dist, purp) -> {
			if (purp == 1 && dist >= 10) {
				return new double[]{0.5, 0, 0.5, 0, 0, 0, 0.5};
			}
			if (purp == 1 && dist >= 6) {
				return new double[]{0, 0, 0, 0, 0, 0, 1.0}; // RAIL out to work
			}
			return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK for station legs and lunch
		});
		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7890000, 35.6800000));
		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 32400L, 2, 139.7900000, 35.6800000, "work", 0),
				new ActivityRow(PID, 3, 45000L, 200, 139.8200000, 35.7400000, "restaurant", 0),
				new ActivityRow(PID, 4, 68400L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "t2_original", modes, stations, hh, person, 21, acts);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(2, trips.size());
		assertEquals("4", trips.get(0)[6]); // out to work by RAIL
		assertEquals("2", trips.get(1)[2]); // the trip home leaves from work
		assertEquals("4", trips.get(1)[6]); // by RAIL, not CAR and not a fallback
		assertEquals("0", trips.get(1)[10]);
		assertEquals("3", trips.get(1)[11]);
		List<String[]> days = readCsvRows(rf.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
		assertEquals("1", days.get(0)[3]); // dropped_activities
		assertTrue(readCounts(rf).contains("\"no_usable_mode\": 1"), readCounts(rf));
	}

	@Test
	public void limit_walk_cap_drops_the_far_shop_on_the_original_commute_row_day(@TempDir Path tmp)
			throws IOException {
		// Limit: max.walk.distance (3000 m). The shop at 139.7900 is about 4.5 km from home and the purpose-5 row
		// offers only WALK, so the shop is dropped (no_usable_mode) and the person stays home all day. With these
		// inputs the commute-row rule for the trip home is never reached; the moved-coordinate test
		// trip_home_uses_the_commute_row_for_a_worker covers it. Before #43 the worker went home by BUS, the
		// student by RAIL and the worker on a day off by WALK.
		ModeAccessor modes = buildModeTable(tmp.resolve("m_commute_row.csv"), (dist, purp) -> {
			if (purp == 1) {
				return new double[]{0, 0, 0, 0, 0, 1, 0}; // BUS
			}
			if (purp == 2) {
				return dist >= 6
						? new double[]{0, 0, 0, 0, 0, 0, 1} // RAIL
						: new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK
			}
			return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK
		});
		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_DEST", 139.7890000, 35.6800000));
		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow worker = new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 0, 0,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		PersonRow student = new PersonRow(PID, "13101_1", GCODE, 16, 1, 16, "child", 14, 0, 0,
				"school", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> acts = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 36000L, 100, 139.7900000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 60000L, 1, 139.7400000, 35.6800000, "home", 0));

		List<RunFolder> runs = List.of(
				runOnePerson(tmp, "home_worker_original", modes, stations, hh, worker, 21, acts),
				runOnePerson(tmp, "home_student_original", modes, stations, hh, student, 14, acts),
				runOnePerson(tmp, "home_dayoff_original", modes, stations, hh, worker, 23, acts));
		for (RunFolder rf : runs) {
			assertTrue(readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv")).isEmpty());
			List<String[]> days = readCsvRows(rf.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
			assertEquals("1", days.get(0)[2]); // day_type 1: home all day
			assertEquals("1", days.get(0)[3]); // dropped_activities
			String counts = readCounts(rf);
			assertTrue(counts.contains("\"no_usable_mode\": 1"), counts);
			assertTrue(counts.contains("\"persons_home_all_day\": 1"), counts);
		}
	}

	@Test
	public void limit_empty_far_end_leg_drops_the_restaurant_on_the_original_bike_same_station_day(
			@TempDir Path tmp) throws IOException {
		// Limit: an empty menu on a non-home trip drops the activity (no_usable_mode), which replaced the
		// menu_empty_walk stopgap in #43. The restaurant at 139.7415 is about 45 m from ST_HOME (distance class
		// 2), where the purpose-5 row offers only BICYCLE; BICYCLE is closed at a far end
		// (VehicleRule.FAR_END_OPTIONS), so the rail trip's egress leg has no mode, RAIL closes, nothing else is
		// open and the restaurant is dropped. The trip home then leaves from the shop by rail to ST_HOME and rides
		// the parked bicycle home: no fallback. Before #43 the egress leg walked (menu_empty_walk) and the trip
		// home was a straight-line rail fallback counted under parked_vehicle_no_rail(_same_station).
		ModeAccessor modes = buildModeTable(tmp.resolve("m_bike_station.csv"), (dist, purp) -> {
			if (purp == 5) {
				if (dist == 2) return new double[]{0, 1, 0, 0, 0, 0, 0}; // BICYCLE to ST_HOME
				if (dist <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK at far station
				return new double[]{0, 0, 0, 0, 0, 0, 1}; // RAIL
			}
			if (dist <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0};
			return new double[]{0, 0, 0, 0, 0, 1, 0};
		});
		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_OTHER_NEAR_HOME", 139.7360000, 35.6800000));
		stations.addNode(new Node("ST_SHOP", 139.7865000, 35.6800000));
		HouseholdRow hh = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow person = new PersonRow(PID, "13101_1", GCODE, 28, 1, 28, "head", 21, 0, 1,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);
		List<ActivityRow> sameStActs = List.of(
				new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID, 2, 36000L, 100, 139.7900000, 35.6800000, "shop", 0),
				new ActivityRow(PID, 3, 50000L, 200, 139.7415000, 35.6800000, "restaurant", 0),
				new ActivityRow(PID, 4, 60000L, 1, 139.7400000, 35.6800000, "home", 0));

		RunFolder rf = runOnePerson(tmp, "bike_same_st_original", modes, stations, hh, person, 21, sameStActs);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(2, trips.size());
		assertEquals("2", trips.get(1)[2]); // the trip home leaves from the shop
		assertEquals("4", trips.get(1)[6]); // by RAIL
		assertEquals("0", trips.get(1)[10]); // not a fallback
		assertEquals("3", trips.get(1)[11]);
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals(6, legs.size());
		assertEquals("139.7410000", legs.get(5)[5]); // last leg departs ST_HOME
		assertEquals("2", legs.get(5)[3]); // on the parked BICYCLE
		List<String[]> days = readCsvRows(rf.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
		assertEquals("1", days.get(0)[3]); // dropped_activities
		String counts = readCounts(rf);
		assertTrue(counts.contains("\"no_usable_mode\": 1"), counts);
		assertTrue(!counts.contains("trip_home_fallback"), counts);
		assertTrue(!counts.contains("parked_vehicle_no_rail"), counts);
	}
}
