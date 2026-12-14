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
		// dropped (Work -> far Shop), and a trip home pushed later that keeps its arrival after midnight.
		PersonDayInput carDay = new PersonDayInput(PID_CAR, 21, 0, List.of(
				new ActivityRow(PID_CAR, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
				new ActivityRow(PID_CAR, 2, 30000L, 100, 139.7500000, 35.6800000, "shop", 0),
				new ActivityRow(PID_CAR, 3, 30100L, 200, 139.7600000, 35.6800000, "restaurant", 0),
				new ActivityRow(PID_CAR, 4, 30120L, 100, 139.7600000, 35.6800000, "shop", 0),
				new ActivityRow(PID_CAR, 5, 85900L, 2, 139.7800000, 35.6800000, "work", 0),
				new ActivityRow(PID_CAR, 6, 86000L, 100, 139.8500000, 35.7200000, "shop", 0),
				new ActivityRow(PID_CAR, 7, 86300L, 1, 139.7400000, 35.6800000, "home", 0)));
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
}
