package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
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

public class ModeMenuLimitsTest {

	private static final String GCODE = "13101";
	private static final long PID = 13101000000101L;
	private static final long PID_CAR = 13101000000201L;
	private static final long PID3 = 13101000000301L;

	private static PersonRow person(long pid, String hhId, int age, int carAccess, int bicycle) {
		return new PersonRow(
				pid, hhId, GCODE,
				age, 1, (age / 5) * 5, "head", 21,
				carAccess, bicycle,
				"work", 139.8000000, 35.6800000, GCODE, 1.0);
	}

	private static HouseholdRow household(String hhId, int members, int carMembers) {
		return new HouseholdRow(hhId, GCODE, 139.7400000, 35.6800000, 16, members, carMembers);
	}

	private static ModeMenu.Limits defaultLimits() {
		return new ModeMenu.Limits(18, 16, 6, 3000.0, 15000.0, 30000.0, 18000L);
	}

	private static Properties plainProps(Path runDir) {
		Properties p = new Properties();
		p.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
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
	public void a_fifteen_year_old_has_no_motorbike(@TempDir Path tmp) throws IOException {
		// Order: WALK, BICYCLE, CAR_DRIVER, CAR_PASSENGER, MOTORBIKE, BUS, RAIL
		List<Double> raw = Arrays.asList(0.20, 0.20, 0.0, 0.0, 0.40, 0.10, 0.10);
		HouseholdRow hh = household("13101_1", 2, 0);
		ModeMenu.Limits lim = defaultLimits();

		List<Double> age15 = ModeMenu.allowed(
				raw, person(PID, "13101_1", 15, 0, 1), hh, Collections.emptySet(), lim, 1000.0);
		assertEquals(0.0, age15.get(ModeOption.MOTORBIKE.ordinal()), 1e-12);

		List<Double> age16 = ModeMenu.allowed(
				raw, person(PID, "13101_1", 16, 0, 1), hh, Collections.emptySet(), lim, 1000.0);
		assertTrue(age16.get(ModeOption.MOTORBIKE.ordinal()) > 0.0);

		// Also verify missing/invalid Task 8 limit settings stop TripGenerator.generatePlain
		ModeAccessor walkOnly = buildModeTable(tmp.resolve("w.csv"), (d, p) -> new double[]{1, 0, 0, 0, 0, 0, 0});
		Path runDir = tmp.resolve("run_missing_limits");
		Files.createDirectories(runDir.resolve("days/1/activities/13"));
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Files.writeString(runDir.resolve("days/1/activities/13/activities_13101.csv"),
				"person_id,seq,transition_s,purpose,lon,lat,place_kind,place_fallback\n", StandardCharsets.UTF_8);
		Files.writeString(runDir.resolve("days/1/activities/13/daysin_13101.csv"),
				"person_id,labor_today,dropped_activities\n", StandardCharsets.UTF_8);

		for (String requiredKey : new String[]{"motorbike.age", "cycling.age", "max.walk.distance",
				"max.bicycle.distance", "max.motorbike.distance", "train.service.start"}) {
			Properties missing = plainProps(runDir);
			missing.remove(requiredKey);
			RunFolder rf = RunFolder.open(missing);
			RuntimeException ex = assertThrows(RuntimeException.class,
					() -> TripGenerator.generatePlain(rf, missing, 1L, new Country(), walkOnly, -1));
			assertTrue(ex.getMessage() != null && ex.getMessage().contains(requiredKey),
					"Expected missing " + requiredKey + " error to name key, got: " + ex.getMessage());
		}
	}

	@Test
	public void cycling_below_the_cycling_age_is_closed_even_with_the_flag(@TempDir Path tmp) throws IOException {
		List<Double> raw = Arrays.asList(0.25, 0.50, 0.0, 0.0, 0.0, 0.25, 0.0);
		HouseholdRow hh = household("13101_1", 3, 0);
		ModeMenu.Limits lim = defaultLimits();

		// Age 5 WITH bicycle flag 1 -> BICYCLE closed!
		List<Double> age5WithFlag = ModeMenu.allowed(
				raw, person(PID, "13101_1", 5, 0, 1), hh, Collections.emptySet(), lim, 800.0);
		assertEquals(0.0, age5WithFlag.get(ModeOption.BICYCLE.ordinal()), 1e-12);

		// Age 6 (even with bicycle flag 0, since Task 8 limits choice by age, not persons.bicycle) -> BICYCLE open!
		List<Double> age6NoFlag = ModeMenu.allowed(
				raw, person(PID, "13101_1", 6, 0, 0), hh, Collections.emptySet(), lim, 800.0);
		assertEquals(0.50, age6NoFlag.get(ModeOption.BICYCLE.ordinal()), 1e-12);

		// Verify station leg enforcement for age 5 on rail trip: BICYCLE=0.9, WALK=0.1 at home station -> must WALK!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_age5_leg.csv"), (dist, purp) -> {
			if (dist <= 4) return new double[]{0.1, 0.9, 0, 0, 0, 0, 0};
			return new double[]{0, 0, 0, 0, 0, 0, 1};
		});
		Path runDir = tmp.resolve("run_age5");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		Network st = new Network(true, false);
		st.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		st.addNode(new Node("ST_DEST", 139.7890000, 35.6800000));
		country.setStation(st);

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(hh));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(PID, "13101_1", GCODE, 5, 1, 0, "child", 11, 0, 1,
						"school", 139.7900000, 35.6800000, GCODE, 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 11, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 32400L, 3, 139.7900000, 35.6800000, "school", 0),
						new ActivityRow(PID, 3, 54000L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals(6, legs.size());
		for (String[] leg : legs) {
			assertFalse("2".equals(leg[3]), "5-year-old must not ride a bicycle on any leg");
		}
	}

	@Test
	public void a_walk_over_the_cap_is_closed_on_any_trip(@TempDir Path tmp) throws IOException {
		List<Double> raw = Arrays.asList(0.80, 0.0, 0.0, 0.0, 0.0, 0.20, 0.0);
		HouseholdRow hh = household("13101_1", 1, 0);
		ModeMenu.Limits lim = defaultLimits();

		// At 3000.0 m -> WALK open
		List<Double> atCap = ModeMenu.allowed(
				raw, person(PID, "13101_1", 30, 0, 0), hh, Collections.emptySet(), lim, 3000.0);
		assertEquals(0.80, atCap.get(ModeOption.WALK.ordinal()), 1e-12);

		// Over 3000.0 m (3000.1 m) -> WALK closed, BUS gets 1.0
		List<Double> overCap = ModeMenu.allowed(
				raw, person(PID, "13101_1", 30, 0, 0), hh, Collections.emptySet(), lim, 3000.1);
		assertEquals(0.0, overCap.get(ModeOption.WALK.ordinal()), 1e-12);
		assertEquals(1.0, overCap.get(ModeOption.BUS.ordinal()), 1e-12);

		// End-to-end: outbound, intermediate, and return-home trips > 3 km (~4.5 km) with WALK=0.9, BUS=0.1
		// all choose BUS (mode 5), never WALK!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_walk_cap.csv"),
				(dist, purp) -> new double[]{0.9, 0, 0, 0, 0, 0.1, 0});
		Path runDir = tmp.resolve("run_walk_cap");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(hh));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				person(PID, "13101_1", 30, 0, 0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 21, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 32400L, 2, 139.7900000, 35.6800000, "work", 0),
						new ActivityRow(PID, 3, 50000L, 100, 139.7900000, 35.7200000, "shop", 0),
						new ActivityRow(PID, 4, 68400L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(3, trips.size());
		for (String[] t : trips) {
			assertEquals("5", t[6], "Every >3 km trip must pick BUS (5), never WALK (1)");
		}
	}

	// Design 6.2, as amended on 2026-12-09 (North): rail is on offer at any hour. A rail trip whose departure would
	// fall before train.service.start leaves at it and arrives late, counted under note rail_first_train.
	@Test
	public void rail_stays_open_before_the_first_train_and_the_trip_waits_for_it(@TempDir Path tmp) throws IOException {
		List<Double> raw = Arrays.asList(0.0, 0.0, 0.0, 0.0, 0.0, 0.20, 0.80);
		HouseholdRow hh = household("13101_1", 1, 0);
		ModeMenu.Limits lim = defaultLimits();

		// The menu has no rail-hour gate: rail keeps its share at any hour.
		List<Double> before = ModeMenu.allowed(
				raw, person(PID, "13101_1", 30, 0, 0), hh, Collections.emptySet(), lim, 4500.0);
		assertEquals(0.80, before.get(ModeOption.RAIL.ordinal()), 1e-12);

		// End to end in TripGenerator: ST_HOME at home (0 s access), ST_WORK at work (0 s egress), about 4.5 km of
		// rail at 32 km/h. The long-distance cell is rail 1.0, so the draw cannot pick bus.
		// A trip departs at its transition. PID: home -> work at transition 17791 (before the first train), so the
		// trip leaves at 18000 and arrives one rail time (509 s) after that: rail_first_train, not moved_later.
		// PID_CAR: walks to ST_MID leaving at 18000, rail to work at transition 18030: the previous arrival (a
		// walk later) pushes the departure past 18000 (moved_later), already after the first train (no
		// rail_first_train).
		// PID3: walks to ST_MID leaving at 17800, rail to work at transition 17850: the previous arrival pushes the
		// departure to just before 18000 (moved_later), and the first train to 18000 (rail_first_train).
		ModeAccessor modes = buildModeTable(tmp.resolve("m_rail_hr.csv"), (dist, purp) -> {
			if (dist <= 4) return new double[]{1, 0, 0, 0, 0, 0, 0}; // WALK for the short trip
			return new double[]{0, 0, 0, 0, 0, 0, 1.0}; // RAIL only
		});
		Path runDir = tmp.resolve("run_rail_hr");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		Network st = new Network(true, false);
		st.addNode(new Node("ST_HOME", 139.7400000, 35.6800000));
		st.addNode(new Node("ST_MID", 139.7410000, 35.6800000));
		st.addNode(new Node("ST_WORK", 139.7900000, 35.6800000));
		country.setStation(st);

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				household("13101_1", 1, 0),
				household("13101_2", 1, 0),
				household("13101_3", 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				person(PID, "13101_1", 30, 0, 0),
				person(PID_CAR, "13101_2", 30, 0, 0),
				person(PID3, "13101_3", 30, 0, 0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(
						new PersonDayInput(PID, 21, 0, List.of(
								new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(PID, 2, 17791L, 2, 139.7900000, 35.6800000, "work", 0))),
						new PersonDayInput(PID_CAR, 21, 0, List.of(
								new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(PID_CAR, 2, 18000L, 100, 139.7410000, 35.6800000, "shop", 0),
								new ActivityRow(PID_CAR, 3, 18030L, 2, 139.7900000, 35.6800000, "work", 0))),
						new PersonDayInput(PID3, 21, 0, List.of(
								new ActivityRow(PID3, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(PID3, 2, 17800L, 100, 139.7410000, 35.6800000, "shop", 0),
								new ActivityRow(PID3, 3, 17850L, 2, 139.7900000, 35.6800000, "work", 0)))));

		// The run completing shows that DayClock.settle, the second pass, found nothing to do.
		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);

		Path tripsCsv = rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv");
		List<String> header = Arrays.asList(Files.readAllLines(tripsCsv, StandardCharsets.UTF_8).get(0).split(",", -1));
		int tPid = header.indexOf("person_id");
		int tDep = header.indexOf("dep_s");
		int tArr = header.indexOf("arr_s");
		int tMode = header.indexOf("mode");
		assertTrue(tPid >= 0 && tDep >= 0 && tArr >= 0 && tMode >= 0, "expected columns in the trips table");
		List<String[]> trips = readCsvRows(tripsCsv);
		java.util.function.LongFunction<List<String[]>> tripsOf = pid -> trips.stream()
				.filter(t -> t[tPid].equals(Long.toString(pid)))
				.collect(Collectors.toList());

		// PID: transition 17791 -> TRAIN, dep_s 18000 (the first train), arr_s 18000 + 509
		assertEquals(1, tripsOf.apply(PID).size());
		assertEquals("4", tripsOf.apply(PID).get(0)[tMode]);
		assertEquals("18000", tripsOf.apply(PID).get(0)[tDep]);
		assertEquals(18000L + 509L, Long.parseLong(tripsOf.apply(PID).get(0)[tArr]));
		// PID_CAR: WALK to the shop leaving at 18000, then TRAIN at the walk's arrival (after 18030); moved_later only
		assertEquals(2, tripsOf.apply(PID_CAR).size());
		assertEquals("1", tripsOf.apply(PID_CAR).get(0)[tMode]);
		assertEquals("18000", tripsOf.apply(PID_CAR).get(0)[tDep]);
		long carWalkArr = Long.parseLong(tripsOf.apply(PID_CAR).get(0)[tArr]);
		assertTrue(carWalkArr > 18030L, "the walk arrives after the rail transition");
		assertEquals("4", tripsOf.apply(PID_CAR).get(1)[tMode]);
		assertEquals(Long.toString(carWalkArr), tripsOf.apply(PID_CAR).get(1)[tDep]);
		// PID3: previous arrival (after 17850, before 18000) > transition (moved_later), 18000 > arrival (rail_first_train)
		assertEquals(2, tripsOf.apply(PID3).size());
		assertEquals("17800", tripsOf.apply(PID3).get(0)[tDep]);
		long walk3Arr = Long.parseLong(tripsOf.apply(PID3).get(0)[tArr]);
		assertTrue(walk3Arr > 17850L && walk3Arr < 18000L, "the walk arrives after the transition, before the first train");
		assertEquals("4", tripsOf.apply(PID3).get(1)[tMode]);
		assertEquals("18000", tripsOf.apply(PID3).get(1)[tDep]);
		for (String[] t : trips) {
			if ("4".equals(t[tMode])) {
				assertTrue(Long.parseLong(t[tDep]) >= 18000L, "a rail trip left before the first train: "
						+ String.join(",", t));
			}
		}
		assertEquals(2L, res.failureCounts().noteCount(GCODE, "rail_first_train"));   // PID, PID3
		assertEquals(2L, res.failureCounts().noteCount(GCODE, "moved_later"));        // PID_CAR, PID3
	}

	@Test
	public void an_empty_menu_drops_the_activity_and_counts_by_car_access(@TempDir Path tmp) throws IOException {
		// Cell offers ONLY WALK, BICYCLE, CAR_PASSENGER, RAIL (0 BUS, 0 CAR_DRIVER, 0 MOTORBIKE).
		// PID (age 4 < cycling.age 6, car_access 0, car_members 0): destination 4.5 km (> 3000 m), no stations.
		// PID_CAR (age 4? No, adult age 35 with car_access 1, sole household member so car_members=1 -> passenger closed,
		// and cell has 0 CAR_DRIVER, 0 BICYCLE, 0 MOTORBIKE, 0 BUS, WALK=0.5, CAR_PASSENGER=0.5):
		// Both PID (car_access=0) and PID_CAR (car_access=1) hit empty menu on 2 non-home activities ->
		// dropped_activities = 2 each, no_usable_mode deduplicated to 1 person each split by car_access (1 / 1),
		// and menu_empty_walk is completely absent!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_empty.csv"),
				(dist, purp) -> new double[]{0.5, 0.0, 0.0, 0.5, 0.0, 0.0, 0.0});
		Path runDir = tmp.resolve("run_empty_drop");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				household("13101_1", 1, 0),
				household("13101_2", 1, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(PID, "13101_1", GCODE, 4, 1, 0, "child", 11, 0, 0,
						"school", 139.7900000, 35.6800000, GCODE, 1.0),
				person(PID_CAR, "13101_2", 35, 1, 0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(
						new PersonDayInput(PID, 11, 0, List.of(
								new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(PID, 2, 32400L, 100, 139.7900000, 35.6800000, "shop", 0),
								new ActivityRow(PID, 3, 45000L, 200, 139.8000000, 35.6900000, "restaurant", 0),
								new ActivityRow(PID, 4, 60000L, 1, 139.7400000, 35.6800000, "home", 0))),
						new PersonDayInput(PID_CAR, 21, 1, List.of(
								new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(PID_CAR, 2, 32400L, 100, 139.7900000, 35.6800000, "shop", 0),
								new ActivityRow(PID_CAR, 3, 45000L, 200, 139.8000000, 35.6900000, "restaurant", 0),
								new ActivityRow(PID_CAR, 4, 60000L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		assertEquals(2L, res.failureCounts().failureCount(GCODE, "no_usable_mode"));
		assertEquals(1L, res.failureCounts().failureCountByCarAccess(GCODE, "no_usable_mode", false));
		assertEquals(1L, res.failureCounts().failureCountByCarAccess(GCODE, "no_usable_mode", true));
		assertEquals(0L, res.failureCounts().noteCount(GCODE, "menu_empty_walk"));

		String countsJson = Files.readString(rf.plainTripCountsFile(1L), StandardCharsets.UTF_8);
		assertFalse(countsJson.contains("menu_empty_walk"));

		List<String[]> days = readCsvRows(rf.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
		assertEquals("2", days.get(0)[3]); // 0 + 2 dropped
		assertEquals("3", days.get(1)[3]); // 1 + 2 dropped
		assertTrue(readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv")).isEmpty());
	}

	@Test
	public void the_person_still_gets_home_after_a_dropped_activity(@TempDir Path tmp) throws IOException {
		// Review Focus #1: A 4-year-old with no car, no bicycle, under cycling age (4 < 6):
		// 1. Walks from Home (139.7400, 35.6800) to Nearby Park (139.7500, 35.6800, ~907 m <= 3000 m).
		// 2. Next activity is Far Destination (139.8000, 35.6800, ~4.53 km > 3000 m, no station within reach,
		//    mode table offers WALK=0.4, BICYCLE=0.3, CAR_DRIVER=0.2, RAIL=0.1, BUS=0.0):
		//    Every mode is closed! Activity is dropped and counted under no_usable_mode with car_access=0.
		// 3. Next activity is Home (139.7400, 35.6800): chained directly from Nearby Park (~907 m <= 3000 m),
		//    so the person walks home cleanly with no trip to nowhere!
		ModeAccessor modes = buildModeTable(tmp.resolve("m_focus1.csv"),
				(dist, purp) -> new double[]{0.4, 0.3, 0.2, 0.0, 0.0, 0.0, 0.1});
		Path runDir = tmp.resolve("run_focus1");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));

		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(household("13101_1", 2, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				new PersonRow(PID, "13101_1", GCODE, 4, 2, 0, "child", 11, 0, 0,
						"school", 139.7500000, 35.6800000, GCODE, 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 11, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 32400L, 3, 139.7500000, 35.6800000, "school", 0),
						new ActivityRow(PID, 3, 46800L, 100, 139.8000000, 35.6800000, "shop", 0),
						new ActivityRow(PID, 4, 57600L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		assertEquals(1L, res.failureCounts().failureCount(GCODE, "no_usable_mode"));
		assertEquals(1L, res.failureCounts().failureCountByCarAccess(GCODE, "no_usable_mode", false));
		assertEquals(0L, res.failureCounts().failureCountByCarAccess(GCODE, "no_usable_mode", true));
		assertEquals(0L, res.cities().get(GCODE).personsEndingAwayFromHome());

		List<String[]> stays = readCsvRows(rf.plainTablesDir(1L).resolve("stays/13/stays_13101.csv"));
		assertEquals(3, stays.size());
		assertEquals("home", stays.get(0)[5]);
		assertEquals("school", stays.get(1)[5]);
		assertEquals("home", stays.get(2)[5]);
		assertEquals("86400", stays.get(2)[8]);

		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(2, trips.size());
		assertEquals("1", trips.get(0)[6]); // WALK out
		assertEquals("1", trips.get(1)[6]); // WALK home
		assertEquals("0", trips.get(1)[10]); // fallback == 0 (normal walk home!)

		List<String[]> legs = readCsvRows(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals(2, legs.size());
		assertEquals("139.7500000", legs.get(1)[5]);
		assertEquals("139.7400000", legs.get(1)[7]);
	}

	// Task 7 (rule A, North 2026-12-15): the round's own vehicle is tested against the round's longest trip.
	@Test
	public void bicycle_is_closed_when_the_round_is_longer_than_its_bound() {
		// Order: WALK, BICYCLE, CAR_DRIVER, CAR_PASSENGER, MOTORBIKE, BUS, RAIL
		List<Double> raw = Arrays.asList(0.20, 0.30, 0.0, 0.0, 0.0, 0.25, 0.25);
		HouseholdRow hh = household("13101_1", 2, 0);
		PersonRow adult = person(PID, "13101_1", 30, 0, 1);
		ModeMenu.Limits lim = defaultLimits();

		// The trip itself is short, the round holds a 15,001 m trip: bicycle is closed, the rest renormalised.
		List<Double> over = ModeMenu.allowed(raw, adult, hh, Collections.emptySet(), lim, 1000.0, 15001.0);
		assertEquals(0.0, over.get(ModeOption.BICYCLE.ordinal()), 1e-12);
		assertEquals(0.20 / 0.70, over.get(ModeOption.WALK.ordinal()), 1e-12);

		// A round of exactly the bound keeps bicycle.
		List<Double> at = ModeMenu.allowed(raw, adult, hh, Collections.emptySet(), lim, 1000.0, 15000.0);
		assertTrue(at.get(ModeOption.BICYCLE.ordinal()) > 0.0);

		// The six-argument form (a station leg) stands the trip's own distance in for the round's.
		List<Double> own = ModeMenu.allowed(raw, adult, hh, Collections.emptySet(), lim, 15001.0);
		assertEquals(0.0, own.get(ModeOption.BICYCLE.ordinal()), 1e-12);
	}

	@Test
	public void motorbike_is_closed_when_the_round_is_longer_than_its_bound() {
		List<Double> raw = Arrays.asList(0.20, 0.0, 0.0, 0.0, 0.30, 0.25, 0.25);
		HouseholdRow hh = household("13101_1", 2, 0);
		PersonRow adult = person(PID, "13101_1", 30, 0, 1);
		ModeMenu.Limits lim = defaultLimits();

		List<Double> over = ModeMenu.allowed(raw, adult, hh, Collections.emptySet(), lim, 1000.0, 30001.0);
		assertEquals(0.0, over.get(ModeOption.MOTORBIKE.ordinal()), 1e-12);

		List<Double> at = ModeMenu.allowed(raw, adult, hh, Collections.emptySet(), lim, 1000.0, 30000.0);
		assertTrue(at.get(ModeOption.MOTORBIKE.ordinal()) > 0.0);

		// A round over the bicycle bound but under the motorbike bound keeps the motorbike.
		List<Double> mid = ModeMenu.allowed(raw, adult, hh, Collections.emptySet(), lim, 1000.0, 20000.0);
		assertTrue(mid.get(ModeOption.MOTORBIKE.ordinal()) > 0.0);
	}

	@Test
	public void walk_still_reads_the_trips_own_distance() {
		List<Double> raw = Arrays.asList(0.40, 0.30, 0.0, 0.0, 0.0, 0.15, 0.15);
		HouseholdRow hh = household("13101_1", 2, 0);
		PersonRow adult = person(PID, "13101_1", 30, 0, 1);

		List<Double> menu = ModeMenu.allowed(
				raw, adult, hh, Collections.emptySet(), defaultLimits(), 500.0, 20000.0);
		assertTrue(menu.get(ModeOption.WALK.ordinal()) > 0.0);
		assertEquals(0.0, menu.get(ModeOption.BICYCLE.ordinal()), 1e-12);
	}

	@Test
	public void a_round_distance_that_is_negative_or_not_finite_is_refused() {
		List<Double> raw = Arrays.asList(0.50, 0.50, 0.0, 0.0, 0.0, 0.0, 0.0);
		HouseholdRow hh = household("13101_1", 2, 0);
		PersonRow adult = person(PID, "13101_1", 30, 0, 1);
		for (double bad : new double[]{-1.0, Double.NaN, Double.POSITIVE_INFINITY}) {
			assertThrows(IllegalArgumentException.class, () -> ModeMenu.allowed(
					raw, adult, hh, Collections.emptySet(), defaultLimits(), 1000.0, bad));
		}
	}

	@Test
	public void a_missing_max_bicycle_distance_stops_the_run_naming_the_key(@TempDir Path tmp) {
		for (String key : new String[]{"max.bicycle.distance", "max.motorbike.distance"}) {
			for (String bad : new String[]{null, "", "   ", "0", "-5", "abc", "NaN"}) {
				Properties p = plainProps(tmp.resolve("unused"));
				if (bad == null) {
					p.remove(key);
				} else {
					p.setProperty(key, bad);
				}
				RuntimeException ex = assertThrows(RuntimeException.class, () -> ModeMenu.resolveLimits(p),
						key + "=" + bad + " must stop the run");
				assertTrue(ex.getMessage() != null && ex.getMessage().contains(key),
						"Expected the error for " + key + "=" + bad + " to name the key, got: " + ex.getMessage());
			}
		}
		ModeMenu.Limits lim = ModeMenu.resolveLimits(plainProps(tmp.resolve("unused")));
		assertEquals(15000.0, lim.maxBicycleDistanceM(), 0.0);
		assertEquals(30000.0, lim.maxMotorbikeDistanceM(), 0.0);
	}

	// S3 fix round, job C item 2: driving.age is a required setting like motorbike.age and the others.
	@Test
	public void driving_age_is_required_and_a_bad_value_stops_the_run(@TempDir Path tmp) throws IOException {
		for (String bad : new String[]{null, "", "   ", "-1", "abc"}) {
			Properties p = plainProps(tmp.resolve("unused"));
			if (bad == null) {
				p.remove("driving.age");
			} else {
				p.setProperty("driving.age", bad);
			}
			RuntimeException ex = assertThrows(RuntimeException.class, () -> ModeMenu.resolveLimits(p),
					"driving.age=" + bad + " must stop the run");
			assertTrue(ex.getMessage() != null && ex.getMessage().contains("driving.age"),
					"Expected the error for driving.age=" + bad + " to name the key, got: " + ex.getMessage());
		}

		// A missing driving.age also stops TripGenerator.generatePlain before any day is built.
		ModeAccessor walkOnly = buildModeTable(tmp.resolve("w.csv"), (d, p) -> new double[]{1, 0, 0, 0, 0, 0, 0});
		Path runDir = tmp.resolve("run_missing_driving_age");
		Files.createDirectories(runDir.resolve("days/1/activities/13"));
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Files.writeString(runDir.resolve("days/1/activities/13/activities_13101.csv"),
				"person_id,seq,transition_s,purpose,lon,lat,place_kind,place_fallback\n", StandardCharsets.UTF_8);
		Files.writeString(runDir.resolve("days/1/activities/13/daysin_13101.csv"),
				"person_id,labor_today,dropped_activities\n", StandardCharsets.UTF_8);
		Properties missing = plainProps(runDir);
		missing.remove("driving.age");
		RunFolder rf = RunFolder.open(missing);
		RuntimeException ex = assertThrows(RuntimeException.class,
				() -> TripGenerator.generatePlain(rf, missing, 1L, new Country(), walkOnly, -1));
		assertTrue(ex.getMessage() != null && ex.getMessage().contains("driving.age"),
				"Expected missing driving.age to be named, got: " + ex.getMessage());
	}

	// S3 fix round, job C item 2: a driving.age other than 18 is read and applied.
	@Test
	public void a_driving_age_of_20_closes_driving_for_a_19_year_old(@TempDir Path tmp) throws IOException {
		Properties p20 = plainProps(tmp.resolve("unused"));
		p20.setProperty("driving.age", "20");
		ModeMenu.Limits lim20 = ModeMenu.resolveLimits(p20);
		assertEquals(20, lim20.drivingAge());
		// Order: WALK, BICYCLE, CAR_DRIVER, CAR_PASSENGER, MOTORBIKE, BUS, RAIL
		List<Double> raw = Arrays.asList(0.5, 0.0, 0.5, 0.0, 0.0, 0.0, 0.0);
		HouseholdRow hh = household("13101_1", 1, 1);
		List<Double> age19 = ModeMenu.allowed(
				raw, person(PID, "13101_1", 19, 1, 0), hh, Collections.emptySet(), lim20, 1000.0);
		assertEquals(0.0, age19.get(ModeOption.CAR_DRIVER.ordinal()), 1e-12);
		List<Double> age20 = ModeMenu.allowed(
				raw, person(PID, "13101_1", 20, 1, 0), hh, Collections.emptySet(), lim20, 1000.0);
		assertEquals(0.5, age20.get(ModeOption.CAR_DRIVER.ordinal()), 1e-12);

		// Through the generator: a 19-year-old with car_access 1 under driving.age 20 never drives.
		ModeAccessor modes = buildModeTable(tmp.resolve("m_drv20.csv"),
				(dist, purp) -> new double[]{0.5, 0.0, 0.5, 0.0, 0.0, 0.0, 0.0});
		Path runDir = tmp.resolve("run_driving_age_20");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		p.setProperty("driving.age", "20");
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));
		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(household("13101_1", 1, 1)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(person(PID, "13101_1", 19, 1, 0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 21, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 32400L, 100, 139.7500000, 35.6800000, "shop", 0),
						new ActivityRow(PID, 3, 45000L, 200, 139.7600000, 35.6800000, "restaurant", 0),
						new ActivityRow(PID, 4, 60000L, 1, 139.7400000, 35.6800000, "home", 0)))));
		TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(3, trips.size());
		for (String[] t : trips) {
			assertEquals("1", t[6], "a 19-year-old under driving.age 20 walks");
		}
	}

	// S3 fix round, job C item 3a: the plain trip step has no default settings; a null Properties stops it.
	@Test
	public void the_plain_trip_generator_refuses_null_properties() {
		RuntimeException ex = assertThrows(RuntimeException.class,
				() -> new TripGenerator(new Country(), null, null));
		assertTrue(ex.getMessage() != null && ex.getMessage().contains("properties is null"),
				"Expected the error to say the settings are missing, got: " + ex.getMessage());
	}

	// S3 fix round, job C item 3b, as amended on 2026-12-09 (North): the menu takes no departure time, since rail
	// is on offer at any hour; rail is closed only through the closed set (a station leg, or a redraw).
	@Test
	public void a_menu_takes_no_departure_time_and_rail_closes_only_through_the_closed_set() {
		// Order: WALK, BICYCLE, CAR_DRIVER, CAR_PASSENGER, MOTORBIKE, BUS, RAIL
		List<Double> raw = Arrays.asList(0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.5);
		HouseholdRow hh = household("13101_1", 1, 0);
		PersonRow p = person(PID, "13101_1", 30, 0, 0);
		ModeMenu.Limits lim = defaultLimits();

		List<Double> railOpen = ModeMenu.allowed(raw, p, hh, Collections.emptySet(), lim, 1000.0);
		assertEquals(0.5, railOpen.get(ModeOption.RAIL.ordinal()), 1e-12);
		assertEquals(0.5, railOpen.get(ModeOption.WALK.ordinal()), 1e-12);

		// A station-leg menu or a redraw after rail closed: rail stays closed.
		List<Double> railClosed = ModeMenu.allowed(
				raw, p, hh, java.util.EnumSet.of(ModeOption.RAIL), lim, 1000.0);
		assertEquals(0.0, railClosed.get(ModeOption.RAIL.ordinal()), 1e-12);
		assertEquals(1.0, railClosed.get(ModeOption.WALK.ordinal()), 1e-12);
	}

	// Design 6.2, as amended on 2026-12-09 (North): a trip home that would arrive above max.time is not made, like a
	// trip home that would depart at or after 24:00. The stay before it runs on; the run does not stop.
	@Test
	public void a_trip_home_past_max_time_is_not_made_and_the_run_goes_on(@TempDir Path tmp) throws IOException {
		// Bus only, 1.0 at every distance. speed.bus 0.18 km/h = 0.05 m/s, so 2 km takes about 40000 s.
		ModeAccessor modes = buildModeTable(tmp.resolve("m_past_max.csv"),
				(dist, purp) -> new double[]{0, 0, 0, 0, 0, 1.0, 0});
		Path runDir = tmp.resolve("run_past_max");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		p.setProperty("speed.bus", "0.18");
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));
		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(
				household("13101_1", 1, 0), household("13101_2", 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(
				person(PID, "13101_1", 30, 0, 0), person(PID_CAR, "13101_2", 30, 0, 0)));
		// PID: home, work about 2 km away (leaves at 40000, arrives about 80000), home at 80100 (the trip home
		// leaves at 80100 and would arrive at about 120100 > 108000: not made), then a shop 0.3 km from work at
		// 80300 (leaves at 80300, arrives about 86300: made).
		// PID_CAR: a normal day, home, shop 0.5 km away at 36000 (arrives about 46000), home at 40000.
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(
						new PersonDayInput(PID, 21, 0, List.of(
								new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(PID, 2, 40000L, 2, 139.7621000, 35.6800000, "work", 0),
								new ActivityRow(PID, 3, 80100L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(PID, 4, 80300L, 100, 139.7654000, 35.6800000, "shop", 0))),
						new PersonDayInput(PID_CAR, 21, 0, List.of(
								new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
								new ActivityRow(PID_CAR, 2, 36000L, 100, 139.7455000, 35.6800000, "shop", 0),
								new ActivityRow(PID_CAR, 3, 40000L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, modes, -1); // no throw
		assertEquals(1L, res.failureCounts().noteCount(GCODE, "trip_home_past_max_time"));
		assertEquals(1L, res.failureCounts().noteCount(GCODE, "day_ends_away"));
		assertEquals(0L, res.failureCounts().failureCount(GCODE, "not_in_time"));
		assertEquals(0L, res.failureCounts().noteCount(GCODE, "trip_home_fallback"));
		// moved_later = 1: only PID_CAR's trip home (transition 40000, pushed to its arrival at the shop, about
		// 46000). PID's skipped trip home is not counted, and PID's shop trip leaves at 80300, after its previous
		// arrival at about 80000.
		assertEquals(1L, res.failureCounts().noteCount(GCODE, "moved_later"));

		List<String> tripHeader = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"))
				.get(0).lines().map(String::trim).collect(Collectors.toList());
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String> stayHeader = Arrays.asList(
				Files.readAllLines(rf.plainTablesDir(1L).resolve("stays/13/stays_13101.csv")).get(0).split(",", -1));
		List<String[]> stays = readCsvRows(rf.plainTablesDir(1L).resolve("stays/13/stays_13101.csv"));
		int tPid = Arrays.asList(tripHeader.get(0).split(",", -1)).indexOf("person_id");
		int tArr = Arrays.asList(tripHeader.get(0).split(",", -1)).indexOf("arr_s");
		int sStart = stayHeader.indexOf("start_s");
		int sEnd = stayHeader.indexOf("end_s");
		assertTrue(tPid >= 0 && tArr >= 0 && sStart >= 0 && sEnd >= 0, "expected columns in the tables");

		long pidTrips = trips.stream().filter(t -> t[tPid].equals(Long.toString(PID))).count();
		long carTrips = trips.stream().filter(t -> t[tPid].equals(Long.toString(PID_CAR))).count();
		assertEquals(2L, pidTrips, "PID: to work and to the shop, none home");
		assertEquals(2L, carTrips, "PID_CAR: both trips written");
		for (String[] t : trips) {
			assertTrue(Long.parseLong(t[tArr]) <= 108000L, "trip arr_s above max.time: " + String.join(",", t));
		}
		for (String[] s : stays) {
			assertTrue(Long.parseLong(s[sStart]) <= 108000L, "stay start_s above max.time");
			assertTrue(Long.parseLong(s[sEnd]) <= 108000L, "stay end_s above max.time");
		}
	}

	// day_ends_away is judged at the end of the day: a trip home past max.time is skipped, but a later trip home
	// that is made brings the person home, so the day does not end away.
	@Test
	public void a_later_trip_home_after_one_past_max_time_ends_the_day_at_home(@TempDir Path tmp) throws IOException {
		// Distance codes 4 (<= 1000 m) and 5 (<= 1500 m) are walk, all others bus (speed.bus 0.18 km/h).
		ModeAccessor modes = buildModeTable(tmp.resolve("m_later_home.csv"),
				(dist, purp) -> (dist == 4 || dist == 5)
						? new double[]{1.0, 0, 0, 0, 0, 0, 0}
						: new double[]{0, 0, 0, 0, 0, 1.0, 0});
		Path runDir = tmp.resolve("run_later_home");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = plainProps(runDir);
		p.setProperty("speed.bus", "0.18");
		RunFolder rf = RunFolder.open(p);
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));
		PersonsTableAccessor.writeHouseholds(rf.householdsFile(GCODE), List.of(household("13101_1", 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile(GCODE), List.of(person(PID, "13101_1", 30, 0, 0)));
		// Home H, work about 2 km east by bus (leaves at 40000, arrives about 80000), the trip home at 80100 would
		// arrive at about 120100 and is not made, the shop 0.9 km east of H at 85000 (about 1.1 km from work, walk),
		// home at 86390 (about 0.9 km, walk): made, so the day ends at home.
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, GCODE),
				rf.daysInFile(1L, GCODE),
				List.of(new PersonDayInput(PID, 21, 0, List.of(
						new ActivityRow(PID, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 2, 40000L, 2, 139.7621000, 35.6800000, "work", 0),
						new ActivityRow(PID, 3, 80100L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(PID, 4, 85000L, 100, 139.7500000, 35.6800000, "shop", 0),
						new ActivityRow(PID, 5, 86390L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult res = TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		assertEquals(1L, res.failureCounts().noteCount(GCODE, "trip_home_past_max_time"));
		assertEquals(0L, res.failureCounts().noteCount(GCODE, "day_ends_away"));

		List<String> tripHeader = Arrays.asList(Files.readAllLines(
				rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv")).get(0).split(",", -1));
		List<String[]> trips = readCsvRows(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String> stayHeader = Arrays.asList(
				Files.readAllLines(rf.plainTablesDir(1L).resolve("stays/13/stays_13101.csv")).get(0).split(",", -1));
		List<String[]> stays = readCsvRows(rf.plainTablesDir(1L).resolve("stays/13/stays_13101.csv"));
		int tArr = tripHeader.indexOf("arr_s");
		int sStart = stayHeader.indexOf("start_s");
		int sEnd = stayHeader.indexOf("end_s");
		int sKind = stayHeader.indexOf("place_kind");
		assertTrue(tArr >= 0 && sStart >= 0 && sEnd >= 0 && sKind >= 0, "expected columns in the tables");
		assertEquals(3, trips.size(), "to work, to the shop, home from the shop");
		assertEquals("home", stays.get(stays.size() - 1)[sKind].trim(), "the last stay is home-kind");
		for (String[] t : trips) {
			assertTrue(Long.parseLong(t[tArr]) <= 108000L, "trip arr_s above max.time");
		}
		for (String[] s : stays) {
			assertTrue(Long.parseLong(s[sStart]) <= 108000L, "stay start_s above max.time");
			assertTrue(Long.parseLong(s[sEnd]) <= 108000L, "stay end_s above max.time");
		}
	}
}
