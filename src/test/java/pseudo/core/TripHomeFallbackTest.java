package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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

public class TripHomeFallbackTest {

	private static final String GCODE = "13101";
	private static final long PID = 13101000000101L;

	private static final GLonLat HOME_PT = new GLonLat(139.7400000, 35.6800000, GCODE);
	private static final GLonLat WORK_PT = new GLonLat(139.7900000, 35.6800000, GCODE);
	private static final GLonLat LUNCH_PT = new GLonLat(139.7950000, 35.6800000, GCODE);

	private static Properties fallbackProps(Path runDir) {
		Properties p = new Properties();
		if (runDir != null) {
			p.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		}
		p.setProperty("run.number", "1");
		p.setProperty("numThreads", "1");
		p.setProperty("speed.bus", "11.0");
		p.setProperty("max.station.search.distance", "5000.0");
		p.setProperty("driving.age", "18");
		p.setProperty("motorbike.age", "16");
		p.setProperty("cycling.age", "6");
		p.setProperty("max.walk.distance", "3000.0");
		p.setProperty("max.bicycle.distance", "15000");
		p.setProperty("max.motorbike.distance", "30000");
		p.setProperty("train.service.start", "18000");
		p.setProperty("max.time", "108000");
		p.setProperty("min.stay", "0");
		return p;
	}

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
							double walk = w[0], bike = w[1], driver = w[2], pass = w[3],
									moto = w[4], bus = w[5], rail = w[6];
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

	private static List<String[]> readCsvRows(Path csv) throws IOException {
		List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
		return lines.subList(1, lines.size()).stream()
				.map(line -> line.split(",", -1))
				.collect(Collectors.toList());
	}

	@Test
	public void fallback_is_only_ever_on_a_trip_home() {
		Properties prop = fallbackProps(null);
		Stay s1 = new Stay(1, HOME_PT, "home", 0, 0L, 30000L);
		Stay s2 = new Stay(2, WORK_PT, "work", 0, 31500L, 45000L);
		Stay notHome = new Stay(100, LUNCH_PT, "shop", 0, 46000L, 86400L);
		TripRow t1 = new TripRow(1, 2, 30000L, 31500L, 5, null, 4500.0, null, 0,
				List.of(new LegRow(5, null, HOME_PT, WORK_PT, 30000L, 31500L)));

		PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2), List.of(t1));
		// Calling TripHomeFallback.make toward a non-home stay must be rejected!
		assertThrows(IllegalArgumentException.class,
				() -> TripHomeFallback.make(day, s2, notHome, 46000L, prop));

		// Calling TripHomeFallback.make with no earlier trip in a round must also be rejected!
		PersonDay noTripsDay = new PersonDay(PID, 21, 0, List.of(s1), List.of());
		Stay homeEnd = new Stay(1, HOME_PT, "home", 0, 60000L, 86400L);
		assertThrows(RuntimeException.class,
				() -> TripHomeFallback.make(noTripsDay, s2, homeEnd, 60000L, prop));
	}

	@Test
	public void fallback_takes_the_highest_ranked_mode_of_the_round(@TempDir Path tmp) throws IOException {
		Properties prop = fallbackProps(null);
		Stay sHome0 = new Stay(1, HOME_PT, "home", 0, 0L, 30000L);
		Stay sWork = new Stay(2, WORK_PT, "work", 0, 31500L, 45000L);
		Stay sLunch = new Stay(200, LUNCH_PT, "restaurant", 0, 45400L, 65000L);
		Stay sHomeEnd = new Stay(1, HOME_PT, "home", 0, 66600L, 86400L);

		// Case 1: BUS out (mode 5, rank 4), WALK at lunch (mode 1, rank 1) -> BUS home (mode 5)!
		TripRow busOut = new TripRow(1, 2, 30000L, 31500L, 5, null, 4500.0, null, 0,
				List.of(new LegRow(5, null, HOME_PT, WORK_PT, 30000L, 31500L)));
		TripRow walkLunch = new TripRow(2, 3, 45000L, 45400L, 1, null, 450.0, null, 0,
				List.of(new LegRow(1, null, WORK_PT, LUNCH_PT, 45000L, 45400L)));
		PersonDay dayBusWalk = new PersonDay(PID, 21, 0, List.of(sHome0, sWork, sLunch), List.of(busOut, walkLunch));
		TripRow fbBus = TripHomeFallback.make(dayBusWalk, sLunch, sHomeEnd, 66600L, prop);
		assertEquals(5, fbBus.mode());
		assertNull(fbBus.carRole());

		// Case 2: WALK out (mode 1, rank 1) to nearby shop, BUS mid-round (mode 5, rank 4) to far place ->
		// proves it picks the highest-ranked mode of the round (BUS, 5), NOT the first trip's mode (WALK, 1)!
		TripRow walkOut = new TripRow(1, 2, 30000L, 30400L, 1, null, 450.0, null, 0,
				List.of(new LegRow(1, null, HOME_PT, LUNCH_PT, 30000L, 30400L)));
		TripRow busMid = new TripRow(2, 3, 45000L, 46500L, 5, null, 4500.0, null, 0,
				List.of(new LegRow(5, null, LUNCH_PT, WORK_PT, 45000L, 46500L)));
		PersonDay dayWalkBus = new PersonDay(PID, 21, 0, List.of(sHome0, sLunch, sWork), List.of(walkOut, busMid));
		TripRow fbBus2 = TripHomeFallback.make(dayWalkBus, sWork, sHomeEnd, 66600L, prop);
		assertEquals(5, fbBus2.mode());

		// Case 3: Previous round used RAIL (rank 5) and returned home; Round 2 went out by BUS (rank 4) ->
		// Round 2 fallback must only inspect Round 2 (BUS, 5), never Round 1 (RAIL, 4)!
		Stay r1Home = new Stay(1, HOME_PT, "home", 0, 40000L, 50000L);
		TripRow r1RailOut = new TripRow(1, 2, 20000L, 21000L, 4, null, 4500.0, null, 0,
				List.of(
						new LegRow(1, null, HOME_PT, HOME_PT, 20000L, 20000L),
						new LegRow(4, null, HOME_PT, WORK_PT, 20000L, 21000L),
						new LegRow(1, null, WORK_PT, WORK_PT, 21000L, 21000L)));
		TripRow r1RailBack = new TripRow(2, 3, 39000L, 40000L, 4, null, 4500.0, null, 0,
				List.of(
						new LegRow(1, null, WORK_PT, WORK_PT, 39000L, 39000L),
						new LegRow(4, null, WORK_PT, HOME_PT, 39000L, 40000L),
						new LegRow(1, null, HOME_PT, HOME_PT, 40000L, 40000L)));
		TripRow r2BusOut = new TripRow(3, 4, 50000L, 51500L, 5, null, 4500.0, null, 0,
				List.of(new LegRow(5, null, HOME_PT, WORK_PT, 50000L, 51500L)));
		PersonDay twoRounds = new PersonDay(PID, 21, 0,
				List.of(sHome0, sWork, r1Home, sWork),
				List.of(r1RailOut, r1RailBack, r2BusOut));
		TripRow fbRound2 = TripHomeFallback.make(twoRounds, sWork, sHomeEnd, 70000L, prop);
		assertEquals(5, fbRound2.mode());

		// Also verify end-to-end through TripGenerator:
		// Outbound SHOP (purp 5, ~4.53 km): BUS=1.0 -> BUS out.
		// Lunch EAT (purp 5, ~450 m, dist<=4): WALK=1.0 -> WALK at lunch.
		// Return HOME (worker -> purp 1 OFFICE, ~4.98 km > 3000 m, no stations): purp 1 offers ONLY WALK=0.5, RAIL=0.5 ->
		// WALK closed (>3000 m), RAIL closed (no stations) -> empty menu on trip home -> TripHomeFallback picks BUS (5)!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_fb_e2e.csv"), (dist, purp) -> {
			if (purp == 5) {
				return dist <= 4
						? new double[]{1, 0, 0, 0, 0, 0, 0} // WALK at lunch
						: new double[]{0, 0, 0, 0, 0, 1, 0}; // BUS out
			}
			return new double[]{0.5, 0, 0, 0, 0, 0, 0.5}; // purp 1 OFFICE: WALK + RAIL (both closed on return!)
		});
		Path runDir = tmp.resolve("run_fb_e2e");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = fallbackProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7900000, 35.6800000, GCODE, 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 21, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 36000L, 100, 139.7900000, 35.6800000, "shop", 0),
						new ActivityRow(PID, 3, 45000L, 200, 139.7950000, 35.6800000, "restaurant", 0),
						new ActivityRow(PID, 4, 68400L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		assertEquals(1L, res.failureCounts().noteCount(GCODE, "trip_home_fallback"));
		// A bus fallback breaks no hard limit of 6.2 (no bus stop is needed on the plain step without stops).
		assertEquals(0L, res.failureCounts().noteCount(GCODE, "trip_home_fallback_over_walk_cap"));
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(3, trips.size());
		assertEquals("5", trips.get(0)[6]); // BUS out
		assertEquals("1", trips.get(1)[6]); // WALK at lunch
		assertEquals("5", trips.get(2)[6]); // BUS fallback home!
		assertEquals("1", trips.get(2)[10]); // fallback == 1
	}

	@Test
	public void the_trip_home_fallback_departs_at_the_transition() {
		Properties prop = fallbackProps(null);
		Stay s1 = new Stay(1, HOME_PT, "home", 0, 0L, 30000L);
		Stay s2 = new Stay(2, WORK_PT, "work", 0, 31000L, 65000L);
		Stay sHome = new Stay(1, HOME_PT, "home", 0, 66000L, 86400L);
		// Even when the round's highest mode is RAIL (mode 4, which normally has 3 legs),
		// its fallback row MUST have 1 leg of mode 4, fallback == 1, empty route_m, and straight-line timing!
		TripRow railOut = new TripRow(1, 2, 30000L, 31000L, 4, null, 4500.0, null, 0,
				List.of(
						new LegRow(1, null, HOME_PT, HOME_PT, 30000L, 30000L),
						new LegRow(4, null, HOME_PT, WORK_PT, 30000L, 31000L),
						new LegRow(1, null, WORK_PT, WORK_PT, 31000L, 31000L)));
		PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2), List.of(railOut));

		TripRow fb = TripHomeFallback.make(day, s2, sHome, 66000L, prop);
		assertEquals(4, fb.mode());
		assertNull(fb.carRole());
		assertEquals(1, fb.fallback());
		assertNull(fb.routeM());
		assertEquals(1, fb.nLegs());
		assertEquals(1, fb.legs().size());

		double dist = DistanceUtils.distance(WORK_PT, HOME_PT);
		long expectedDur = Math.max(1L, (long) (dist / Speed.get(ETransport.TRAIN, prop)));
		assertEquals(66000L, fb.depS());
		assertEquals(66000L + expectedDur, fb.arrS());

		LegRow leg = fb.legs().get(0);
		assertEquals(4, leg.mode());
		assertNull(leg.carRole());
		assertEquals(fb.depS(), leg.depS());
		assertEquals(fb.arrS(), leg.arrS());
		assertEquals(PointFormat.lonLat(WORK_PT.getLon()), PointFormat.lonLat(leg.from().getLon()));
		assertEquals(PointFormat.lonLat(HOME_PT.getLon()), PointFormat.lonLat(leg.to().getLon()));
	}

	@Test
	public void fallback_by_car_keeps_the_rounds_role(@TempDir Path tmp) throws IOException {
		Properties prop = fallbackProps(null);
		Stay s1 = new Stay(1, HOME_PT, "home", 0, 0L, 30000L);
		Stay s2 = new Stay(2, WORK_PT, "work", 0, 31000L, 45000L);
		Stay s3 = new Stay(200, LUNCH_PT, "restaurant", 0, 45400L, 65000L);
		Stay sHome = new Stay(1, HOME_PT, "home", 0, 66000L, 86400L);

		for (String role : new String[]{"passenger", "driver", "motorbike"}) {
			TripRow carOut = new TripRow(1, 2, 30000L, 31000L, 3, role, 4500.0, null, 0,
					List.of(new LegRow(3, role, HOME_PT, WORK_PT, 30000L, 31000L)));
			TripRow walkMid = new TripRow(2, 3, 45000L, 45400L, 1, null, 450.0, null, 0,
					List.of(new LegRow(1, null, WORK_PT, LUNCH_PT, 45000L, 45400L)));
			PersonDay day = new PersonDay(PID, 21, 0, List.of(s1, s2, s3), List.of(carOut, walkMid));

			TripRow fb = TripHomeFallback.make(day, s3, sHome, 66000L, prop);
			assertEquals(3, fb.mode());
			assertEquals(role, fb.carRole());
			assertEquals(1, fb.fallback());
			assertEquals(1, fb.legs().size());
			assertEquals(3, fb.legs().get(0).mode());
			assertEquals(role, fb.legs().get(0).carRole());
		}

		// End-to-end through TripGenerator for CAR_PASSENGER round:
		// Outbound SHOP (purp 5, ~4.53 km): CAR_PASSENGER=1.0 (household has car_members=1, person car_access=0).
		// Return HOME (worker -> purp 1 OFFICE, ~4.53 km, no stations): purp 1 offers ONLY WALK=0.5, RAIL=0.5 (both closed!) ->
		// TripHomeFallback emits mode=3, car_role="passenger" on both trip and leg, fallback=1!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_car_pass_fb.csv"), (dist, purp) -> {
			if (purp == 5) return new double[]{0, 0, 0, 1, 0, 0, 0}; // CAR_PASSENGER
			return new double[]{0.5, 0, 0, 0, 0, 0, 0.5}; // WALK + RAIL (both closed)
		});
		Path runDir = tmp.resolve("run_car_pass_fb");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = fallbackProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 2, 2, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(PID, "13101_1", GCODE, 30, 2, 30, "spouse", 21, 0, 0,
						"work", 139.7900000, 35.6800000, GCODE, 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 21, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 36000L, 100, 139.7900000, 35.6800000, "shop", 0),
						new ActivityRow(PID, 3, 60000L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		assertEquals(1L, res.failureCounts().noteCount(GCODE, "trip_home_fallback"));
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals("3", trips.get(1)[6]);
		assertEquals("passenger", trips.get(1)[7]);
		assertEquals("1", trips.get(1)[10]);
		assertEquals("3", legs.get(1)[3]);
		assertEquals("passenger", legs.get(1)[4]);
	}

	/**
	 * S3 fix round, job C item 4. A day cannot start away from home: the hand-off reader rejects a first row
	 * that is not home at 0 (ActivityHandoffAccessor.PersonDayInput), so that trigger cannot reach the fallback.
	 */
	@Test
	public void a_day_cannot_start_away_from_home() {
		IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
				() -> new PersonDayInput(PID, 21, 0, List.of(
						new ActivityRow(PID, 1, 0L, 100, 139.7900000, 35.6800000, "shop", 0),
						new ActivityRow(PID, 2, 60000L, 1, 139.7400000, 35.6800000, "home", 0))));
		assertTrue(ex.getMessage().contains("must be home"), ex.getMessage());
	}

	/**
	 * S3 fix round, job C item 4. A trip home whose round has no earlier trip has no round mode to fall back on.
	 * It is reachable only through a hand-off with home-kind stays at distinct points, which the reader accepts
	 * (ActivityHandoffAccessor checks only the first row) and the activity step never writes. Design 6.1 says
	 * nothing of this case: the trip home is not made, the stay before runs on, the day counts once under the note
	 * trip_home_no_round_mode, and under day_ends_away when its last stay is not home-kind (the rule the two
	 * existing day_ends_away sites use). Nothing else changes; the run does not stop.
	 *
	 * <p>Only WALK has a share, nobody has car_access, and max.walk.distance is 3000 m: a trip home of about
	 * 900 m is made on foot, one of 3.6 km or more has an empty menu.
	 */
	@Test
	public void a_trip_home_with_no_earlier_trip_in_its_round_is_not_made_and_counted(@TempDir Path tmp)
			throws IOException {
		ModeAccessor modes = buildModeTable(tmp.resolve("m_no_round.csv"),
				(dist, purp) -> new double[]{1, 0, 0, 0, 0, 0, 0});
		Path runDir = tmp.resolve("run_no_round");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = fallbackProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		long pidTwoHomes = PID;
		long pidShopAtHome = 13101000000201L;
		long pidAway = 13101000000301L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0),
				new HouseholdRow("13101_2", GCODE, 139.7400000, 35.6800000, 16, 1, 0),
				new HouseholdRow("13101_3", GCODE, 139.7400000, 35.6800000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(pidTwoHomes, "13101_1", GCODE, 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7900000, 35.6800000, GCODE, 1.0),
				new PersonRow(pidShopAtHome, "13101_2", GCODE, 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7900000, 35.6800000, GCODE, 1.0),
				new PersonRow(pidAway, "13101_3", GCODE, 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7900000, 35.6800000, GCODE, 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(
						// Home, then home 4.5 km away: the origin is itself a home stay (TripHomeFallback's IAE).
						new PersonDayInput(pidTwoHomes, 21, 0, List.of(
								new ActivityRow(pidTwoHomes, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(pidTwoHomes, 2, 60000L, 1, 139.7900000, 35.6800000, "home", 0))),
						// Home, a shop at the home point (no trip), then two trips home 4.5 and 5.4 km away: no trip
						// at all before them (TripHomeFallback's ISE). Both are skipped; the day still counts once.
						new PersonDayInput(pidShopAtHome, 21, 0, List.of(
								new ActivityRow(pidShopAtHome, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(pidShopAtHome, 2, 36000L, 100, 139.7400000, 35.6800000, "shop", 0),
								new ActivityRow(pidShopAtHome, 3, 50000L, 1, 139.7900000, 35.6800000, "home", 0),
								new ActivityRow(pidShopAtHome, 4, 60000L, 1, 139.8000000, 35.6800000, "home", 0))),
						// Home, a walk to home 900 m away, a shop on that point (no trip), then home 3.6 km away: the
						// round's earlier trip ended at a home stay, so the shop's round has no trip either.
						new PersonDayInput(pidAway, 21, 0, List.of(
								new ActivityRow(pidAway, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(pidAway, 2, 30000L, 1, 139.7500000, 35.6800000, "home", 0),
								new ActivityRow(pidAway, 3, 36000L, 100, 139.7500000, 35.6800000, "shop", 0),
								new ActivityRow(pidAway, 4, 60000L, 1, 139.7900000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		// One count per day, whatever the number of trips home skipped that day.
		assertEquals(3L, res.failureCounts().noteCount(GCODE, "trip_home_no_round_mode"));
		// The shop person and the away person end on a shop stay; the two-homes person ends on a home stay.
		assertEquals(2L, res.failureCounts().noteCount(GCODE, "day_ends_away"));
		assertEquals(0L, res.failureCounts().noteCount(GCODE, "trip_home_fallback"));
		// persons_ending_away_from_home is day_type == -1, decided by point: only the away person ends off the
		// first stay's point. The shop person's shop sits on the home point, so that day is type 1 although
		// day_ends_away (decided by place kind) counts it; with no trip made, this trigger can never give -1.
		assertEquals(1L, res.cities().get(GCODE).personsEndingAwayFromHome());

		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(1, trips.size()); // the away person's walk between the two home points
		assertEquals(Long.toString(pidAway), trips.get(0)[0]);
		assertEquals("1", trips.get(0)[1]);

		List<String[]> days = readCsvRows(rf.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
		assertEquals(3, days.size());
		for (String[] d : days) {
			assertEquals("0", d[3], "dropped_activities unchanged for " + d[0]);
		}
		assertEquals("1", dayRow(days, pidTwoHomes)[2]);
		assertEquals("1", dayRow(days, pidShopAtHome)[2]);
		assertEquals("-1", dayRow(days, pidAway)[2]);

		List<String[]> stays = readCsvRows(rf.plainTablesDir(1L).resolve("stays/13/stays_13101.csv"));
		List<String[]> twoHomes = staysOf(stays, pidTwoHomes);
		assertEquals(1, twoHomes.size());
		assertEquals("home", twoHomes.get(0)[5]);
		assertEquals("86400", twoHomes.get(0)[8]);
		List<String[]> shopAtHome = staysOf(stays, pidShopAtHome);
		assertEquals(2, shopAtHome.size());
		assertEquals("shop", shopAtHome.get(1)[5]);
		assertEquals("86400", shopAtHome.get(1)[8]);
		List<String[]> away = staysOf(stays, pidAway);
		assertEquals(3, away.size());
		assertEquals("home", away.get(1)[5]);
		assertEquals("shop", away.get(2)[5]);
		assertEquals("86400", away.get(2)[8]);
	}

	/**
	 * Design 6.1 (North, 8 Dec 2026: spec 6.1 stands): a trip-home fallback gets the person home even where it
	 * breaks a hard limit of 6.2, and each breach is counted under a note naming the limit.
	 */
	@Test
	public void a_fallback_that_breaks_a_hard_limit_names_the_limit() {
		ModeMenu.Limits limits = new ModeMenu.Limits(18, 16, 6, 3000.0, 15000.0, 30000.0, 18000L);
		int walk = ETransport.WALK.getId();
		int train = ETransport.TRAIN.getId();
		int bus = ETransport.BUS.getId();
		int bicycle = ETransport.BICYCLE.getId();

		// Walking: a walk longer than max.walk.distance.
		assertEquals(List.of("trip_home_fallback_over_walk_cap"),
				TripHomeFallback.limitBreaches(walk, 3000.5, 60000L, limits, false));
		assertEquals(List.of(), TripHomeFallback.limitBreaches(walk, 3000.0, 60000L, limits, false));

		// Rail hours: a rail trip departing before train.service.start.
		assertEquals(List.of("trip_home_fallback_before_first_train"),
				TripHomeFallback.limitBreaches(train, 9000.0, 17999L, limits, false));
		assertEquals(List.of(), TripHomeFallback.limitBreaches(train, 9000.0, 18000L, limits, false));

		// A vehicle stays with its person: a vehicle left at the home station is not brought home.
		assertEquals(List.of("trip_home_fallback_vehicle_left"),
				TripHomeFallback.limitBreaches(train, 9000.0, 60000L, limits, true));
		assertEquals(List.of("trip_home_fallback_before_first_train", "trip_home_fallback_vehicle_left"),
				TripHomeFallback.limitBreaches(train, 9000.0, 17000L, limits, true));

		// No limit of 6.2 is broken by a long bus or bicycle fallback, nor by a short walk.
		assertEquals(List.of(), TripHomeFallback.limitBreaches(bus, 9000.0, 60000L, limits, false));
		assertEquals(List.of(), TripHomeFallback.limitBreaches(bicycle, 9000.0, 60000L, limits, false));
		assertEquals(List.of(), TripHomeFallback.limitBreaches(walk, 450.0, 1000L, limits, false));
	}

	/**
	 * A round made on foot whose trip home is beyond the walking cap with no other mode open: the fallback walks
	 * the person home (getting home wins) and the breach of max.walk.distance is counted.
	 */
	@Test
	public void a_walk_fallback_over_the_walk_cap_is_counted(@TempDir Path tmp) throws IOException {
		// purp 5 (shop, restaurant): WALK only. purp 1 (trip home of a worker): WALK 0.5 + RAIL 0.5, and with no
		// station RAIL is closed, so a trip home over 3000 m has an empty menu.
		ModeAccessor modes = buildModeTable(tmp.resolve("m_walk_cap.csv"), (dist, purp) -> purp == 5
				? new double[]{1, 0, 0, 0, 0, 0, 0}
				: new double[]{0.5, 0, 0, 0, 0, 0, 0.5});
		Path runDir = tmp.resolve("run_walk_cap");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = fallbackProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(PID, "13101_1", GCODE, 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7900000, 35.6800000, GCODE, 1.0)));
		// Home -> shop 2.26 km -> restaurant 2.26 km further: both walks are under the cap; home is 4.52 km away.
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 21, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 36000L, 100, 139.7650000, 35.6800000, "shop", 0),
						new ActivityRow(PID, 3, 45000L, 200, 139.7900000, 35.6800000, "restaurant", 0),
						new ActivityRow(PID, 4, 68400L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(3, trips.size());
		assertEquals("1", trips.get(0)[6]);
		assertEquals("1", trips.get(1)[6]);
		assertEquals("1", trips.get(2)[6]); // walked home
		assertEquals("1", trips.get(2)[10]); // as a fallback
		assertTrue(Double.parseDouble(trips.get(2)[8]) > 3000.0, "the walk home is over the cap"); // straight_m
		assertEquals(1L, res.failureCounts().noteCount(GCODE, "trip_home_fallback"));
		assertEquals(1L, res.failureCounts().noteCount(GCODE, "trip_home_fallback_over_walk_cap"));
		assertEquals(0L, res.failureCounts().noteCount(GCODE, "trip_home_fallback_before_first_train"));
		assertEquals(0L, res.failureCounts().noteCount(GCODE, "trip_home_fallback_vehicle_left"));
		// The breach is a note, not a failure reason: nobody failed, the person got home.
		assertEquals(0L, res.failureCounts().failureCount(GCODE, "trip_home_fallback_over_walk_cap"));
	}

	private static String[] dayRow(List<String[]> days, long pid) {
		return days.stream().filter(r -> r[0].equals(Long.toString(pid))).findFirst()
				.orElseThrow(() -> new AssertionError("no day row for " + pid));
	}

	private static List<String[]> staysOf(List<String[]> stays, long pid) {
		return stays.stream().filter(r -> r[0].equals(Long.toString(pid))).collect(Collectors.toList());
	}
}
