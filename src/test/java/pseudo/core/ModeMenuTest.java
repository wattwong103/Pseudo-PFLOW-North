package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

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
import utils.Roulette;

public class ModeMenuTest {

	private static PersonRow person(int age, int carAccess, int bicycle) {
		return new PersonRow(
				13121000000101L, "13121_1", "13121",
				age, 1, (age / 5) * 5, "head", 21,
				carAccess, bicycle,
				"work", 139.80, 35.77, "13121", 1.0);
	}

	private static HouseholdRow household(int members, int carMembers) {
		return new HouseholdRow("13121_1", "13121", 139.80, 35.77, 16, members, carMembers);
	}

	/**
	 * Explicit limits for the C2/C3 tests (S3 fix round, job C item 3c): driving.age 18 is the C2 rule under
	 * test; motorbike.age and cycling.age 0, a walking cap no test reaches and rail open at any hour do not bind.
	 * The old four-argument ModeMenu.allowed applied hidden default ages instead.
	 */
	private static final ModeMenu.Limits C2_C3_ONLY = new ModeMenu.Limits(18, 0, 0, 1.0e9, 1.0e9, 1.0e9, 0L);

	private static List<Double> allowed(List<Double> raw, PersonRow p, HouseholdRow h, Set<ModeOption> closed) {
		return ModeMenu.allowed(raw, p, h, closed, C2_C3_ONLY, 0.0);
	}

	@Test
	public void driver_needs_the_flag_and_the_age() {
		// Order: WALK, BICYCLE, CAR_DRIVER, CAR_PASSENGER, MOTORBIKE, BUS, RAIL
		List<Double> raw = Arrays.asList(0.20, 0.10, 0.40, 0.10, 0.05, 0.05, 0.10);
		HouseholdRow hh = household(2, 2);

		// Flag 0 at age 40 -> CAR_DRIVER share becomes 0
		List<Double> noFlagAt40 = allowed(raw, person(40, 0, 0), hh, Collections.emptySet());
		assertEquals(0.0, noFlagAt40.get(ModeOption.CAR_DRIVER.ordinal()), 1e-12);

		// Flag 1 at age 17 -> CAR_DRIVER share becomes 0
		List<Double> underAgeAt17 = allowed(raw, person(17, 1, 0), hh, Collections.emptySet());
		assertEquals(0.0, underAgeAt17.get(ModeOption.CAR_DRIVER.ordinal()), 1e-12);

		// Flag 1 at age 18 -> CAR_DRIVER share is kept (0.40 of 1.00 = 0.40)
		List<Double> eligibleAt18 = allowed(raw, person(18, 1, 0), hh, Collections.emptySet());
		assertEquals(0.40, eligibleAt18.get(ModeOption.CAR_DRIVER.ordinal()), 1e-12);
	}

	@Test
	public void passenger_needs_another_member_with_a_car() {
		// Order: WALK, BICYCLE, CAR_DRIVER, CAR_PASSENGER, MOTORBIKE, BUS, RAIL
		List<Double> raw = Arrays.asList(0.20, 0.10, 0.30, 0.25, 0.05, 0.05, 0.05);

		// Household of 1 car member who IS the person (carMembers - carAccess = 1 - 1 = 0) -> passenger share 0
		List<Double> soleCarOwner = allowed(raw, person(40, 1, 0), household(2, 1), Collections.emptySet());
		assertEquals(0.0, soleCarOwner.get(ModeOption.CAR_PASSENGER.ordinal()), 1e-12);
		assertTrue(soleCarOwner.get(ModeOption.CAR_DRIVER.ordinal()) > 0.0);

		// Household with 0 car members and non-owner (0 - 0 = 0) -> passenger share 0
		List<Double> zeroCarHousehold = allowed(raw, person(12, 0, 0), household(3, 0), Collections.emptySet());
		assertEquals(0.0, zeroCarHousehold.get(ModeOption.CAR_PASSENGER.ordinal()), 1e-12);

		// Non-owner age 12 in household with 1 car member (1 - 0 = 1) -> passenger share kept, CAR_DRIVER (0.30) closed.
		// Restored to the pre-#43 0.25 / 0.70: #43 changed it to 0.25 / 0.65 only because the old overload closed
		// MOTORBIKE (0.05) by a hidden default motorbike.age of 16; C2_C3_ONLY sets motorbike.age 0, so it does not bind.
		List<Double> nonOwnerWithCarMember = allowed(raw, person(12, 0, 0), household(3, 1), Collections.emptySet());
		assertEquals(0.25 / 0.70, nonOwnerWithCarMember.get(ModeOption.CAR_PASSENGER.ordinal()), 1e-12);

		// Car owner in household with 2 car members (2 - 1 = 1) -> both driver and passenger kept
		List<Double> twoCarHousehold = allowed(raw, person(40, 1, 0), household(3, 2), Collections.emptySet());
		assertEquals(0.30, twoCarHousehold.get(ModeOption.CAR_DRIVER.ordinal()), 1e-12);
		assertEquals(0.25, twoCarHousehold.get(ModeOption.CAR_PASSENGER.ordinal()), 1e-12);
	}

	@Test
	public void the_rest_is_renormalised_to_one() {
		List<Double> raw = Arrays.asList(0.20, 0.10, 0.50, 0.05, 0.05, 0.04, 0.06);
		List<Double> allowed = allowed(raw, person(40, 0, 0), household(2, 1), Collections.emptySet());

		double sum = 0.0;
		for (double v : allowed) {
			sum += v;
		}
		assertEquals(1.0, sum, 1e-12);
		assertEquals(0.0, allowed.get(ModeOption.CAR_DRIVER.ordinal()), 1e-12);
		// Remaining raw sum is 0.50, so each allowed share doubles
		assertEquals(0.40, allowed.get(ModeOption.WALK.ordinal()), 1e-12);
		assertEquals(0.20, allowed.get(ModeOption.BICYCLE.ordinal()), 1e-12);
		assertEquals(0.12, allowed.get(ModeOption.RAIL.ordinal()), 1e-12);
	}

	@Test
	public void closed_options_are_removed_too() {
		List<Double> raw = Arrays.asList(0.20, 0.20, 0.20, 0.10, 0.05, 0.05, 0.20);
		Set<ModeOption> closed = EnumSet.of(ModeOption.RAIL, ModeOption.BICYCLE);
		List<Double> allowed = allowed(raw, person(30, 0, 0), household(2, 1), closed);

		assertEquals(0.0, allowed.get(ModeOption.CAR_DRIVER.ordinal()), 1e-12);
		assertEquals(0.0, allowed.get(ModeOption.RAIL.ordinal()), 1e-12);
		assertEquals(0.0, allowed.get(ModeOption.BICYCLE.ordinal()), 1e-12);

		double sum = 0.0;
		for (double v : allowed) {
			sum += v;
		}
		assertEquals(1.0, sum, 1e-12);
		// Remaining raw sum = 0.20 (walk) + 0.10 (pass) + 0.05 (moto) + 0.05 (bus) = 0.40
		assertEquals(0.50, allowed.get(ModeOption.WALK.ordinal()), 1e-12);
	}

	@Test
	public void nothing_left_throws() {
		// Only CAR_DRIVER and RAIL have positive shares; person has carAccess=0 and RAIL is closed
		List<Double> raw = Arrays.asList(0.0, 0.0, 0.60, 0.0, 0.0, 0.0, 0.40);
		assertThrows(
				Roulette.NoWeight.class,
				() -> allowed(raw, person(40, 0, 0), household(1, 0), EnumSet.of(ModeOption.RAIL)));
	}

	@Test
	public void shares_of_allowed_options_keep_their_ratios() {
		List<Double> raw = Arrays.asList(0.15, 0.30, 0.25, 0.06, 0.03, 0.09, 0.12);
		List<Double> allowed = allowed(
				raw, person(25, 0, 0), household(2, 1), EnumSet.of(ModeOption.RAIL));

		// Check pairwise ratios of allowed options (WALK=0.15, BICYCLE=0.30, PASS=0.06, MOTO=0.03, BUS=0.09)
		double walk = allowed.get(ModeOption.WALK.ordinal());
		assertEquals(0.30 / 0.15, allowed.get(ModeOption.BICYCLE.ordinal()) / walk, 1e-12);
		assertEquals(0.06 / 0.15, allowed.get(ModeOption.CAR_PASSENGER.ordinal()) / walk, 1e-12);
		assertEquals(0.03 / 0.15, allowed.get(ModeOption.MOTORBIKE.ordinal()) / walk, 1e-12);
		assertEquals(0.09 / 0.15, allowed.get(ModeOption.BUS.ordinal()) / walk, 1e-12);
	}

	@Test
	public void empty_menu_in_plain_step_drops_non_home_activity_with_no_usable_mode_and_rail_redraws_when_station_leg_closed(
			@TempDir Path tmp) throws IOException {
		String header = "h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,pass,moto,bike,walk\n";
		// Case 1: Only CAR_DRIVER has weight (1.0), person has carAccess=0 -> non-home activity dropped (no_usable_mode)
		Path driverOnlyCsv = tmp.resolve("driver_only.csv");
		StringBuilder sb1 = new StringBuilder(header);
		for (int dist = 2; dist <= 13; dist++) {
			sb1.append("1,1,1,2,").append(dist).append(",5,0,0,0,0,0,0,0.0,1.0,0.0,1.0,0.0,0.0,0.0,0.0\n");
			sb1.append("1,1,1,2,").append(dist).append(",1,0,0,0,0,0,0,0.0,0.0,0.0,0.0,0.0,0.0,0.0,1.0\n");
		}
		Files.writeString(driverOnlyCsv, sb1.toString(), StandardCharsets.UTF_8);

		Path run1 = tmp.resolve("run_empty_menu");
		Files.createDirectories(run1);
		Files.writeString(run1.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p1 = new Properties();
		p1.setProperty("v33.run.dir", run1.toAbsolutePath().toString());
		p1.setProperty("run.number", "1");
		p1.setProperty("numThreads", "1");
		p1.setProperty("speed.bus", "11.0");
		p1.setProperty("driving.age", "18");
		p1.setProperty("motorbike.age", "16");
		p1.setProperty("cycling.age", "6");
		p1.setProperty("max.walk.distance", "3000.0");
		p1.setProperty("max.bicycle.distance", "15000");
		p1.setProperty("max.motorbike.distance", "30000");
		p1.setProperty("train.service.start", "18000");
		p1.setProperty("max.time", "108000");
		p1.setProperty("min.stay", "0");
		RunFolder rf1 = RunFolder.open(p1);
		long pid = 13101000000101L;

		Country c1 = new Country();
		new City(c1, "13101", EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		c1.setStation(new Network(true, false));

		PersonsTableAccessor.writeHouseholds(rf1.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.74, 35.68, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf1.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.75, 35.68, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf1.activitiesFile(1L, "13101"),
				rf1.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(pid, 2, 32400L, 400, 139.7500000, 35.6800000, "building", 0),
						new ActivityRow(pid, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.PlainRunResult res1 =
				TripGenerator.generatePlain(rf1, p1, 1L, c1, new ModeAccessor(driverOnlyCsv.toString()), -1);
		List<String> trips1 = Files.readAllLines(rf1.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals(1, trips1.size()); // header only; building dropped and home merged
		List<String> days1 = Files.readAllLines(rf1.plainTablesDir(1L).resolve("days/13/days_13101.csv"));
		assertEquals("1", days1.get(1).split(",", -1)[3]); // dropped_activities == 1
		assertEquals(1L, res1.failureCounts().failureCount("13101", "no_usable_mode"));
		String counts1 = Files.readString(rf1.plainTripCountsFile(1L), StandardCharsets.UTF_8);
		assertTrue(!counts1.contains("menu_empty_walk"), "menu_empty_walk must be removed, got:\n" + counts1);

		// Case 2: Main trip (~3.5km, dist>=8) has rail=0.9, bus=0.1; access (<200m, dist=2) has only driver=1.0.
		// Non-driver cannot reach station -> RAIL closes and main mode redraws BUS (mode 5)!
		Path railBlockedCsv = tmp.resolve("rail_blocked.csv");
		StringBuilder sb2 = new StringBuilder(header);
		for (int dist = 2; dist <= 13; dist++) {
			if (dist <= 3) {
				sb2.append("1,1,1,2,").append(dist).append(",5,0,0,0,0,0,0,0.0,1.0,0.0,1.0,0.0,0.0,0.0,0.0\n");
			} else {
				sb2.append("1,1,1,2,").append(dist).append(",5,0,0,0,0,0,0,0.9,0.1,0.1,0.0,0.0,0.0,0.0,0.0\n");
			}
		}
		Files.writeString(railBlockedCsv, sb2.toString(), StandardCharsets.UTF_8);

		Path run2 = tmp.resolve("run_rail_redraw");
		Files.createDirectories(run2);
		Files.writeString(run2.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p2 = new Properties();
		p2.setProperty("v33.run.dir", run2.toAbsolutePath().toString());
		p2.setProperty("run.number", "1");
		p2.setProperty("numThreads", "1");
		p2.setProperty("speed.bus", "11.0");
		p2.setProperty("driving.age", "18");
		p2.setProperty("motorbike.age", "16");
		p2.setProperty("cycling.age", "6");
		p2.setProperty("max.walk.distance", "3000.0");
		p2.setProperty("max.bicycle.distance", "15000");
		p2.setProperty("max.motorbike.distance", "30000");
		p2.setProperty("train.service.start", "18000");
		p2.setProperty("max.time", "108000");
		p2.setProperty("min.stay", "0");
		RunFolder rf2 = RunFolder.open(p2);

		Country c2 = new Country();
		new City(c2, "13101", EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		Network st = new Network(true, false);
		st.addNode(new Node("S1", 139.7405000, 35.6800000));
		st.addNode(new Node("S2", 139.7795000, 35.6800000));
		c2.setStation(st);

		PersonsTableAccessor.writeHouseholds(rf2.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.74, 35.68, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf2.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 23, 0, 0,
						null, null, null, null, 1.0)));
		ActivityHandoffAccessor.write(
				rf2.activitiesFile(1L, "13101"),
				rf2.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 23, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(pid, 2, 32400L, 400, 139.7800000, 35.6800000, "building", 0),
						new ActivityRow(pid, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.generatePlain(rf2, p2, 1L, c2, new ModeAccessor(railBlockedCsv.toString()), -1);
		List<String> trips2 = Files.readAllLines(rf2.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		assertEquals("5", trips2.get(1).split(",", -1)[6]); // redrawn to BUS (mode 5)
	}
}
