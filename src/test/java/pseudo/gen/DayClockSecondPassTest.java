package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pseudo.acs.ActivityHandoffAccessor.ActivityRow;
import pseudo.acs.ActivityHandoffAccessor.PersonDayInput;
import pseudo.acs.ModeAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.core.DayClock;
import pseudo.core.FailureCounts;
import pseudo.core.PersonDay;
import pseudo.core.Stay;
import pseudo.core.TripRow;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;

/**
 * S3 fix round, job C item 5: the plain trip generator applies the clock rules itself, so DayClock.settle on a
 * day the generator has built must change nothing. The generator also checks this on every day it builds.
 */
public class DayClockSecondPassTest {

	private static final String GCODE = "13101";
	private static final long PID_CAR = 13101000000101L;
	private static final long PID_RAIL = 13101000000201L;
	private static final long MAX_TIME_S = 108000L;

	private static Properties plainProps() {
		return plainProps(0);
	}

	/** Task 14: fixtures of other rules use min.stay 0, so their times stay as they were. */
	private static Properties plainProps(long minStayS) {
		Properties p = new Properties();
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
		p.setProperty("min.stay", Long.toString(minStayS));
		return p;
	}

	/** Shares in ModeOption order: WALK, BICYCLE, CAR_DRIVER, CAR_PASSENGER, MOTORBIKE, BUS, RAIL. */
	private static ModeAccessor modeTable(Path csvPath, boolean driverOnly) throws IOException {
		StringBuilder sb = new StringBuilder(
				"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n");
		for (int city : new int[]{1, 2}) {
			for (int gender : new int[]{1, 2}) {
				for (int age = 1; age <= 4; age++) {
					for (int dist = 2; dist <= 13; dist++) {
						for (int purp : new int[]{1, 2, 5}) {
							// Driver only, or walk for short moves and rail for long ones.
							double driver = driverOnly ? 1.0 : 0.0;
							double walk = !driverOnly && dist <= 7 ? 1.0 : 0.0;
							double rail = !driverOnly && dist > 7 ? 1.0 : 0.0;
							sb.append(String.format(
									"1,%d,%d,%d,%d,%d,0,0,0,0,0,0,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f\n",
									city, gender, age, dist, purp, rail, driver, 0.0, driver, 0.0, 0.0, 0.0, walk));
						}
					}
				}
			}
		}
		Files.writeString(csvPath, sb.toString(), StandardCharsets.UTF_8);
		return new ModeAccessor(csvPath.toString());
	}

	@Test
	public void settle_on_a_day_the_generator_built_changes_nothing(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		Network stations = new Network(true, false);
		stations.addNode(new Node("ST_HOME", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_WORK", 139.7890000, 35.6800000));
		country.setStation(stations);
		TripGenerator genCar = new TripGenerator(country, modeTable(tmp.resolve("car.csv"), true), plainProps());
		TripGenerator genRail = new TripGenerator(country, modeTable(tmp.resolve("rail.csv"), false), plainProps());

		HouseholdRow hhCar = new HouseholdRow("13101_1", GCODE, 139.7400000, 35.6800000, 16, 1, 1);
		HouseholdRow hhRail = new HouseholdRow("13101_2", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow driver = new PersonRow(PID_CAR, "13101_1", GCODE, 35, 1, 35, "head", 21, 1, 0,
				"work", 139.7800000, 35.6800000, GCODE, 1.0);
		PersonRow railUser = new PersonRow(PID_RAIL, "13101_2", GCODE, 35, 1, 35, "head", 21, 0, 0,
				"work", 139.7900000, 35.6800000, GCODE, 1.0);

		// A day with the cases the clock rules act on: a trip the previous arrival pushes later (A -> B), a stay
		// at B's point with no trip whose start is pushed too, a trip that would arrive after midnight and is
		// dropped (Work -> far Shop), and a trip home pushed later (it departs at the arrival at Work, after its
		// transition) that keeps its arrival after midnight.
		PersonDayInput carDay = new PersonDayInput(PID_CAR, 21, 0, List.of(
				new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 2, 30000L, 100, 139.7500000, 35.6800000, "shop", 0),
				new ActivityRow(PID_CAR, 3, 30100L, 200, 139.7600000, 35.6800000, "restaurant", 0),
				new ActivityRow(PID_CAR, 4, 30120L, 100, 139.7600000, 35.6800000, "shop", 0),
				new ActivityRow(PID_CAR, 5, 85900L, 2, 139.7800000, 35.6800000, "work", 0),
				new ActivityRow(PID_CAR, 6, 85950L, 100, 139.8500000, 35.7200000, "shop", 0),
				new ActivityRow(PID_CAR, 7, 86000L, 1, 139.7400000, 35.6800000, "home", 0)));
		// A rail commuter: three-leg trips through two stations.
		PersonDayInput railDay = new PersonDayInput(PID_RAIL, 21, 0, List.of(
				new ActivityRow(PID_RAIL, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_RAIL, 2, 32400L, 2, 139.7900000, 35.6800000, "work", 0),
				new ActivityRow(PID_RAIL, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)));

		FailureCounts counts = new FailureCounts();
		List<PersonDay> days = new ArrayList<>();
		days.add(genCar.buildPlainPersonDay(carDay, driver, hhCar, GCODE, EPTCity.BIG3, 1L, counts));
		days.add(genRail.buildPlainPersonDay(railDay, railUser, hhRail, GCODE, EPTCity.BIG3, 1L, counts));

		// The day is not trivial: the generator moved trips later and dropped an activity.
		assertTrue(counts.noteCount(GCODE, "moved_later") >= 2, "moved_later=" + counts.noteCount(GCODE, "moved_later"));
		assertEquals(1L, counts.failureCount(GCODE, "not_in_time"));
		assertTrue(days.get(0).trips().get(days.get(0).trips().size() - 1).arrS() > DayClock.DAY_END_S,
				"the car day's trip home arrives after midnight");
		assertEquals(3, days.get(1).trips().get(0).legs().size(), "the rail day's first trip has three legs");

		for (PersonDay day : days) {
			List<Stay> stays = day.stays();
			List<TripRow> trips = day.trips();
			int dropped = day.droppedActivities();
			DayClock.ClockResult again = DayClock.settle(day, MAX_TIME_S);
			assertEquals(0, again.movedLater(), "person " + day.personId());
			assertEquals(0, again.droppedActivities(), "person " + day.personId());
			assertFalse(again.endsAwayFromHome(), "person " + day.personId());
			assertEquals(stays, day.stays(), "stays of person " + day.personId());
			assertEquals(trips, day.trips(), "trips of person " + day.personId());
			assertEquals(dropped, day.droppedActivities(), "dropped_activities of person " + day.personId());
		}
	}

	/** Task 10: the walk table sends a 2.4 km move on foot (about 30 minutes). */
	private TripGenerator walkGenerator(Path tmp) throws IOException {
		return walkGenerator(tmp, 0);
	}

	private TripGenerator walkGenerator(Path tmp, long minStayS) throws IOException {
		Country country = new Country();
		new City(country, GCODE, EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(new Network(true, false));
		return new TripGenerator(country, modeTable(tmp.resolve("walk.csv"), false), plainProps(minStayS));
	}

	private static PersonDay walkerDay(TripGenerator gen, PersonDayInput in, FailureCounts counts) {
		HouseholdRow hh = new HouseholdRow("13101_3", GCODE, 139.7400000, 35.6800000, 16, 1, 0);
		PersonRow p = new PersonRow(in.personId(), "13101_3", GCODE, 35, 1, 35, "head", 21, 0, 0,
				"work", 139.7666000, 35.6800000, GCODE, 1.0);
		return gen.buildPlainPersonDay(in, p, hh, GCODE, EPTCity.BIG3, 1L, counts);
	}

	@Test
	public void a_trip_departs_at_the_transition_and_arrives_one_travel_time_later(@TempDir Path tmp)
			throws IOException {
		TripGenerator gen = walkGenerator(tmp);
		PersonDayInput in = new PersonDayInput(PID_CAR, 21, 0, List.of(
				new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 2, 28800L, 2, 139.7666000, 35.6800000, "work", 0),
				new ActivityRow(PID_CAR, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)));
		FailureCounts counts = new FailureCounts();
		PersonDay day = walkerDay(gen, in, counts);

		TripRow out = day.trips().get(0);
		long travel = out.arrS() - out.depS();
		assertEquals(28800L, out.depS());
		assertTrue(travel >= 1700L && travel <= 1900L, "about 30 minutes of walking, got " + travel + " s");
		assertEquals(28800L + travel, out.arrS());
		assertEquals(0L, counts.noteCount(GCODE, "moved_later"));
		// The stay at home ends at the transition; the stay at work starts at the arrival.
		assertEquals(28800L, day.stays().get(0).endS());
		assertEquals(out.arrS(), day.stays().get(1).startS());
		TripRow back = day.trips().get(1);
		assertEquals(64800L, back.depS());
	}

	@Test
	public void a_trip_that_arrives_after_the_next_transition_pushes_the_next_departure(@TempDir Path tmp)
			throws IOException {
		TripGenerator gen = walkGenerator(tmp);
		// Shop A at 30000 (30 min walk away), restaurant B only 10 minutes later and another 2.4 km on.
		PersonDayInput in = new PersonDayInput(PID_CAR, 21, 0, List.of(
				new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 2, 30000L, 100, 139.7666000, 35.6800000, "shop", 0),
				new ActivityRow(PID_CAR, 3, 30600L, 200, 139.7932000, 35.6800000, "restaurant", 0),
				new ActivityRow(PID_CAR, 4, 64800L, 1, 139.7400000, 35.6800000, "home", 0)));
		FailureCounts counts = new FailureCounts();
		PersonDay day = walkerDay(gen, in, counts);

		TripRow first = day.trips().get(0);
		TripRow second = day.trips().get(1);
		assertEquals(30000L, first.depS());
		assertTrue(first.arrS() > 30600L, "the first trip arrives after the next transition");
		assertEquals(first.arrS(), second.depS());
		assertEquals(1L, counts.noteCount(GCODE, "moved_later"));
	}

	// ---- Task 14: a stay lasts at least min.stay (decision D6, 15 Dec 2026) ----

	private static final long MIN_STAY_S = 300L;

	/** Home, shop A (30 min walk), restaurant B 10 minutes of transition later and 2.4 km on, home. */
	private static PersonDayInput pushedDay() {
		return new PersonDayInput(PID_CAR, 21, 0, List.of(
				new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 2, 30000L, 100, 139.7666000, 35.6800000, "shop", 0),
				new ActivityRow(PID_CAR, 3, 30600L, 200, 139.7932000, 35.6800000, "restaurant", 0),
				new ActivityRow(PID_CAR, 4, 64800L, 1, 139.7400000, 35.6800000, "home", 0)));
	}

	@Test
	public void a_late_arrival_leaves_a_stay_of_min_stay_before_the_next_departure(@TempDir Path tmp)
			throws IOException {
		FailureCounts counts = new FailureCounts();
		PersonDay day = walkerDay(walkGenerator(tmp, MIN_STAY_S), pushedDay(), counts);

		TripRow first = day.trips().get(0);
		TripRow second = day.trips().get(1);
		assertTrue(first.arrS() > 30600L, "the first trip arrives after the next transition");
		assertEquals(first.arrS() + MIN_STAY_S, second.depS());
		Stay atShop = day.stays().get(1);
		assertEquals(first.arrS(), atShop.startS());
		assertEquals(MIN_STAY_S, atShop.endS() - atShop.startS());
		assertEquals(1L, counts.noteCount(GCODE, "moved_later"));
	}

	@Test
	public void a_stay_already_longer_than_min_stay_is_untouched(@TempDir Path tmp) throws IOException {
		PersonDayInput in = new PersonDayInput(PID_CAR, 21, 0, List.of(
				new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 2, 28800L, 2, 139.7666000, 35.6800000, "work", 0),
				new ActivityRow(PID_CAR, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)));
		FailureCounts counts = new FailureCounts();
		PersonDay day = walkerDay(walkGenerator(tmp, MIN_STAY_S), in, counts);

		assertEquals(28800L, day.trips().get(0).depS());
		assertEquals(64800L, day.trips().get(1).depS());
		assertEquals(0L, counts.noteCount(GCODE, "moved_later"));
	}

	@Test
	public void min_stay_zero_reproduces_the_times_without_a_minimum(@TempDir Path tmp) throws IOException {
		FailureCounts counts = new FailureCounts();
		PersonDay day = walkerDay(walkGenerator(tmp, 0L), pushedDay(), counts);

		assertEquals(day.trips().get(0).arrS(), day.trips().get(1).depS());
		assertEquals(day.stays().get(1).startS(), day.stays().get(1).endS());
		assertEquals(1L, counts.noteCount(GCODE, "moved_later"));
	}

	@Test
	public void a_purpose_change_at_the_same_point_after_a_late_arrival_starts_min_stay_after_it(@TempDir Path tmp)
			throws IOException {
		PersonDayInput in = new PersonDayInput(PID_CAR, 21, 0, List.of(
				new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 2, 30000L, 100, 139.7666000, 35.6800000, "shop", 0),
				new ActivityRow(PID_CAR, 3, 30600L, 200, 139.7666000, 35.6800000, "restaurant", 0),
				new ActivityRow(PID_CAR, 4, 64800L, 1, 139.7400000, 35.6800000, "home", 0)));
		FailureCounts counts = new FailureCounts();
		PersonDay day = walkerDay(walkGenerator(tmp, MIN_STAY_S), in, counts);

		long arr = day.trips().get(0).arrS();
		assertTrue(arr > 30600L, "the trip arrives after the purpose change's transition");
		assertEquals(arr, day.stays().get(1).startS());
		assertEquals(arr + MIN_STAY_S, day.stays().get(1).endS());
		assertEquals(arr + MIN_STAY_S, day.stays().get(2).startS());
	}

	@Test
	public void an_arrival_at_2358_gets_no_floor_past_midnight_and_the_activity_is_dropped(@TempDir Path tmp)
			throws IOException {
		// Leaves at 23:28 on a 30 minute walk and arrives about 23:58; the next shop is far away.
		PersonDayInput in = new PersonDayInput(PID_CAR, 21, 0, List.of(
				new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 2, 84480L, 100, 139.7666000, 35.6800000, "shop", 0),
				new ActivityRow(PID_CAR, 3, 84500L, 200, 139.7932000, 35.6800000, "restaurant", 0),
				new ActivityRow(PID_CAR, 4, 85000L, 1, 139.7400000, 35.6800000, "home", 0)));
		FailureCounts withMin = new FailureCounts();
		PersonDay day = walkerDay(walkGenerator(tmp, MIN_STAY_S), in, withMin);
		FailureCounts noMin = new FailureCounts();
		PersonDay base = walkerDay(walkGenerator(tmp, 0L), in, noMin);

		long arr = day.trips().get(0).arrS();
		assertTrue(arr <= DayClock.DAY_END_S && arr + MIN_STAY_S > DayClock.DAY_END_S,
				"the arrival is within 5 minutes of midnight: " + arr);
		assertEquals(1L, withMin.failureCount(GCODE, "not_in_time"));
		assertEquals(noMin.failureCount(GCODE, "not_in_time"), withMin.failureCount(GCODE, "not_in_time"));
		assertEquals(base.trips(), day.trips());
		assertEquals(base.stays(), day.stays());
	}

	@Test
	public void a_trip_home_after_midnight_then_a_same_point_change_does_not_stop_the_run(@TempDir Path tmp)
			throws IOException {
		// Work is a 30 minute walk away; the trip home leaves at 23:50 and arrives after 24:00.
		PersonDayInput in = new PersonDayInput(PID_CAR, 21, 0, List.of(
				new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 2, 28800L, 2, 139.7666000, 35.6800000, "work", 0),
				new ActivityRow(PID_CAR, 3, 85800L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 4, 85900L, 100, 139.7400000, 35.6800000, "home", 0)));
		FailureCounts counts = new FailureCounts();
		PersonDay day = walkerDay(walkGenerator(tmp, MIN_STAY_S), in, counts);

		TripRow home = day.trips().get(day.trips().size() - 1);
		assertTrue(home.arrS() > DayClock.DAY_END_S, "the trip home arrives after 24:00");
		Stay last = day.stays().get(day.stays().size() - 1);
		assertTrue(last.startS() >= home.arrS());
	}

	@Test
	public void a_stay_starting_min_stay_before_midnight_gets_no_floor_at_midnight(@TempDir Path tmp)
			throws IOException {
		// agy review of 17 Dec 2026: the floor of a stay starting at 23:55:00 fell on 24:00 exactly and pushed the
		// trip home to 24:00, where no trip departs; a stay starting one second later got no floor and went home.
		for (long stayStart : new long[] {DayClock.DAY_END_S - MIN_STAY_S, DayClock.DAY_END_S - MIN_STAY_S + 1}) {
			PersonDayInput in = new PersonDayInput(PID_CAR, 21, 0, List.of(
					new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
					new ActivityRow(PID_CAR, 2, 28800L, 2, 139.7666000, 35.6800000, "work", 0),
					new ActivityRow(PID_CAR, 3, stayStart - MIN_STAY_S, 100, 139.7666000, 35.6800000, "shop", 0),
					new ActivityRow(PID_CAR, 4, stayStart, 200, 139.7666000, 35.6800000, "restaurant", 0),
					new ActivityRow(PID_CAR, 5, 86200L, 1, 139.7400000, 35.6800000, "home", 0)));
			FailureCounts counts = new FailureCounts();
			PersonDay day = walkerDay(walkGenerator(tmp, MIN_STAY_S), in, counts);

			assertEquals(stayStart, day.stays().get(3).startS(), "the late stay starts at " + stayStart);
			TripRow home = day.trips().get(day.trips().size() - 1);
			assertEquals(86200L, home.depS(), "the trip home departs at its transition, stay from " + stayStart);
			assertEquals(0L, counts.noteCount(GCODE, "day_ends_away"), "stay from " + stayStart);
		}
	}

	@Test
	public void the_first_stay_of_the_day_is_floored_too(@TempDir Path tmp) throws IOException {
		PersonDayInput in = new PersonDayInput(PID_CAR, 21, 0, List.of(
				new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 2, 0L, 2, 139.7666000, 35.6800000, "work", 0),
				new ActivityRow(PID_CAR, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)));
		FailureCounts counts = new FailureCounts();
		PersonDay day = walkerDay(walkGenerator(tmp, MIN_STAY_S), in, counts);

		assertEquals(MIN_STAY_S, day.trips().get(0).depS());
		assertEquals(1L, counts.noteCount(GCODE, "moved_later"));
	}

	@Test
	public void settle_on_a_day_with_pushed_stays_changes_nothing(@TempDir Path tmp) throws IOException {
		FailureCounts counts = new FailureCounts();
		PersonDay day = walkerDay(walkGenerator(tmp, MIN_STAY_S), pushedDay(), counts);

		List<Stay> stays = day.stays();
		List<TripRow> trips = day.trips();
		DayClock.ClockResult again = DayClock.settle(day, MAX_TIME_S);
		assertEquals(0, again.movedLater());
		assertEquals(0, again.droppedActivities());
		assertFalse(again.endsAwayFromHome());
		assertEquals(stays, day.stays());
		assertEquals(trips, day.trips());
	}
}
