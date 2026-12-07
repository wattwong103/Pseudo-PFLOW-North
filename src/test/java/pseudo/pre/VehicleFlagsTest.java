package pseudo.pre;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import pseudo.acs.PopulationAccessor.PopulationRow;
import pseudo.core.PersonId;
import pseudo.pre.VehicleFlags.Flags;
import pseudo.pre.VehicleFlags.HouseholdFacts;

public class VehicleFlagsTest {

	private static PopulationRow makePerson(String gcode, long hhNum, int slot, int age) {
		long pid = PersonId.of(gcode, hhNum, slot);
		int ageClass = Math.min(age - (age % 5), 85);
		return new PopulationRow(
				pid,
				gcode + "_" + hhNum,
				gcode,
				slot,
				slot == 1 ? "head" : (slot == 2 ? "spouse" : "child"),
				ageClass,
				age,
				slot % 2 == 1 ? 1 : 2,
				age >= 20 ? 21 : 12,
				139.7500000,
				35.6800000,
				3);
	}

	private static Properties props(String... kv) {
		Properties p = new Properties();
		for (int i = 0; i + 1 < kv.length; i += 2) {
			p.setProperty(kv[i], kv[i + 1]);
		}
		return p;
	}

	@Test
	public void nobody_under_20_has_car_access() {
		List<PopulationRow> rows = Arrays.asList(
				makePerson("13101", 1, 5, 0),
				makePerson("13101", 1, 6, 5),
				makePerson("13101", 1, 7, 18),
				makePerson("13101", 1, 8, 19),
				makePerson("13101", 1, 1, 20));
		Properties prop = props("car.13", "1.0", "bike.13", "0.0");

		Map<Long, Flags> flags = VehicleFlags.draw(rows, prop, 1L);
		assertFalse(flags.get(rows.get(0).personId).carAccess());
		assertFalse(flags.get(rows.get(1).personId).carAccess());
		assertFalse(flags.get(rows.get(2).personId).carAccess());
		assertFalse(flags.get(rows.get(3).personId).carAccess());
		assertTrue(flags.get(rows.get(4).personId).carAccess());
	}

	@Test
	public void rate_zero_gives_none_and_rate_one_gives_every_adult() {
		List<PopulationRow> rows = new ArrayList<>();
		for (int i = 1; i <= 30; i++) {
			rows.add(makePerson("13101", i, 1, 35));
		}
		rows.add(makePerson("13101", 1, 5, 15));

		Map<Long, Flags> zeroFlags = VehicleFlags.draw(rows, props("car.13", "0.0", "bike.13", "0.0"), 7L);
		for (PopulationRow r : rows) {
			assertFalse(zeroFlags.get(r.personId).carAccess());
		}

		Map<Long, Flags> oneFlags = VehicleFlags.draw(rows, props("car.13", "1.0", "bike.13", "0.0"), 7L);
		for (PopulationRow r : rows) {
			assertEquals(r.age >= 20, oneFlags.get(r.personId).carAccess());
		}
	}

	@Test
	public void bicycle_has_no_age_rule() {
		PopulationRow fiveYearOld = makePerson("13101", 1, 5, 5);
		PopulationRow infant = makePerson("13101", 1, 6, 1);
		List<PopulationRow> rows = Arrays.asList(fiveYearOld, infant);

		Map<Long, Flags> allBike = VehicleFlags.draw(rows, props("car.13", "0.0", "bike.13", "1.0"), 3L);
		assertTrue(allBike.get(fiveYearOld.personId).bicycle());
		assertTrue(allBike.get(infant.personId).bicycle());

		Map<Long, Flags> noBike = VehicleFlags.draw(rows, props("car.13", "0.0", "bike.13", "0.0"), 3L);
		assertFalse(noBike.get(fiveYearOld.personId).bicycle());
		assertFalse(noBike.get(infant.personId).bicycle());
	}

	@Test
	public void car_draw_does_not_move_the_bicycle_draw() {
		List<PopulationRow> rows = new ArrayList<>();
		for (int i = 1; i <= 40; i++) {
			rows.add(makePerson("13101", i, 1, 40));
		}

		Map<Long, Flags> lowCar = VehicleFlags.draw(rows, props("car.13", "0.1", "bike.13", "0.5"), 11L);
		Map<Long, Flags> highCar = VehicleFlags.draw(rows, props("car.13", "0.9", "bike.13", "0.5"), 11L);

		for (PopulationRow r : rows) {
			assertEquals(lowCar.get(r.personId).bicycle(), highCar.get(r.personId).bicycle());
		}
	}

	@Test
	public void flags_do_not_depend_on_who_else_is_in_the_city() {
		PopulationRow target = makePerson("01101", 5, 2, 28);
		Properties prop = props("car.1", "0.55", "bike.1", "0.40", "car.13", "0.22", "bike.13", "0.194");

		Map<Long, Flags> alone = VehicleFlags.draw(Collections.singletonList(target), prop, 99L);

		List<PopulationRow> crowd = new ArrayList<>();
		for (int i = 1; i <= 25; i++) {
			crowd.add(makePerson("13101", i, 1, 30));
			crowd.add(makePerson("01101", 10 + i, 1, 45));
		}
		crowd.add(17, target);

		Map<Long, Flags> inCrowd = VehicleFlags.draw(crowd, prop, 99L);
		assertEquals(alone.get(target.personId), inCrowd.get(target.personId));
	}

	@Test
	public void car_members_counts_the_whole_household() {
		PopulationRow head = makePerson("13101", 1, 1, 42);
		PopulationRow spouse = makePerson("13101", 1, 2, 40);
		PopulationRow child = makePerson("13101", 1, 5, 10);
		List<PopulationRow> city = Arrays.asList(head, spouse, child);

		// With car.13 = 1.0, both adults (head & spouse) get carAccess = true, child gets false -> 2 carMembers of 3.
		Map<Long, Flags> flags = VehicleFlags.draw(city, props("car.13", "1.0", "bike.13", "0.5"), 1L);
		Map<String, HouseholdFacts> hh = VehicleFlags.householdFacts(city, flags);

		HouseholdFacts facts = hh.get("13101_1");
		assertEquals(3, facts.members());
		assertEquals(2, facts.carMembers());
	}

	@Test
	public void missing_car_rate_stops_the_run() {
		List<PopulationRow> rows = Collections.singletonList(makePerson("13101", 1, 1, 30));

		assertThrows(IllegalStateException.class,
				() -> VehicleFlags.draw(rows, props("bike.13", "0.2"), 1L));
		assertThrows(IllegalStateException.class,
				() -> VehicleFlags.draw(rows, props("car.13", "   ", "bike.13", "0.2"), 1L));
		assertThrows(IllegalArgumentException.class,
				() -> VehicleFlags.draw(rows, props("car.13", "abc", "bike.13", "0.2"), 1L));
		assertThrows(IllegalArgumentException.class,
				() -> VehicleFlags.draw(rows, props("car.13", "-0.01", "bike.13", "0.2"), 1L));
		assertThrows(IllegalArgumentException.class,
				() -> VehicleFlags.draw(rows, props("car.13", "1.01", "bike.13", "0.2"), 1L));
		assertThrows(IllegalArgumentException.class,
				() -> VehicleFlags.draw(rows, props("car.13", "NaN", "bike.13", "0.2"), 1L));
	}

	@Test
	public void missing_bicycle_rate_is_zero() {
		List<PopulationRow> rows = Arrays.asList(
				makePerson("13101", 1, 1, 30),
				makePerson("01101", 2, 1, 25));
		Set<Integer> missingBikePrefs = new TreeSet<>();
		Map<Long, Flags> flags = VehicleFlags.draw(
				rows, props("car.13", "0.5", "car.1", "0.5"), 1L, missingBikePrefs);

		for (PopulationRow r : rows) {
			assertFalse(flags.get(r.personId).bicycle());
		}
		assertEquals(Arrays.asList(1, 13), new ArrayList<>(missingBikePrefs));

		// Present but invalid bike.<pref> throws instead of silently becoming 0.
		assertThrows(IllegalArgumentException.class,
				() -> VehicleFlags.draw(rows, props("car.13", "0.5", "car.1", "0.5", "bike.13", ""), 1L));
		assertThrows(IllegalArgumentException.class,
				() -> VehicleFlags.draw(rows, props("car.13", "0.5", "car.1", "0.5", "bike.13", "-0.1"), 1L));
		assertThrows(IllegalArgumentException.class,
				() -> VehicleFlags.draw(rows, props("car.13", "0.5", "car.1", "0.5", "bike.13", "1.5"), 1L));
		assertThrows(IllegalArgumentException.class,
				() -> VehicleFlags.draw(rows, props("car.13", "0.5", "car.1", "0.5", "bike.13", "NaN"), 1L));
	}
}
