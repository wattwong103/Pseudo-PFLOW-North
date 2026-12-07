package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import jp.ac.ut.csis.pflow.routing4.res.Node;

public class VehicleRuleTest {

	@Test
	public void car_out_means_car_on_every_trip_until_home() {
		VehicleRule rule = new VehicleRule();
		rule.leaveHome();
		rule.took(ModeOption.CAR_DRIVER);

		assertEquals(ModeOption.CAR_DRIVER, rule.fixed());
		assertNull(rule.parkedAtStation());
		assertNull(rule.parkedStation());

		// A later call within the same round cannot overwrite the fixed vehicle
		rule.took(ModeOption.WALK);
		assertEquals(ModeOption.CAR_DRIVER, rule.fixed());

		// Bicycle and motorbike also bind every trip of the round
		rule.leaveHome();
		rule.took(ModeOption.BICYCLE);
		assertEquals(ModeOption.BICYCLE, rule.fixed());

		rule.leaveHome();
		rule.took(ModeOption.MOTORBIKE);
		assertEquals(ModeOption.MOTORBIKE, rule.fixed());
	}

	@Test
	public void left_without_a_vehicle_cannot_drive_or_cycle_later_in_the_round() {
		VehicleRule rule = new VehicleRule();
		rule.leaveHome();
		rule.took(ModeOption.WALK);

		assertNull(rule.fixed());
		assertNull(rule.parkedAtStation());
		assertEquals(
				EnumSet.of(ModeOption.BICYCLE, ModeOption.CAR_DRIVER, ModeOption.MOTORBIKE),
				rule.closed());
	}

	@Test
	public void a_new_round_from_home_may_take_the_car() {
		VehicleRule rule = new VehicleRule();
		rule.leaveHome();
		rule.took(ModeOption.WALK);
		assertTrue(rule.closed().contains(ModeOption.CAR_DRIVER));

		rule.leaveHome();
		assertNull(rule.fixed());
		assertNull(rule.parkedAtStation());
		assertTrue(rule.closed().isEmpty());

		rule.took(ModeOption.CAR_DRIVER);
		assertEquals(ModeOption.CAR_DRIVER, rule.fixed());
	}

	@Test
	public void passenger_and_bus_do_not_bind_the_round() {
		VehicleRule rule = new VehicleRule();
		rule.leaveHome();
		rule.took(ModeOption.CAR_PASSENGER);
		assertNull(rule.fixed());
		assertNull(rule.parkedAtStation());
		assertEquals(
				EnumSet.of(ModeOption.BICYCLE, ModeOption.CAR_DRIVER, ModeOption.MOTORBIKE),
				rule.closed());

		rule.leaveHome();
		rule.took(ModeOption.BUS);
		assertNull(rule.fixed());
		assertNull(rule.parkedAtStation());
		assertEquals(
				EnumSet.of(ModeOption.BICYCLE, ModeOption.CAR_DRIVER, ModeOption.MOTORBIKE),
				rule.closed());
	}

	@Test
	public void a_parked_bicycle_closes_cycling_for_the_trips_in_between() {
		VehicleRule rule = new VehicleRule();
		Node homeStation = new Node("ST_HOME", 139.7410000, 35.6800000);

		rule.leaveHome();
		rule.tookRailFromHome(ModeOption.BICYCLE, homeStation);

		assertNull(rule.fixed());
		assertEquals(ModeOption.BICYCLE, rule.parkedAtStation());
		assertSame(homeStation, rule.parkedStation());
		assertEquals(
				EnumSet.of(ModeOption.BICYCLE, ModeOption.CAR_DRIVER, ModeOption.MOTORBIKE),
				rule.closed());
	}

	@Test
	public void a_ride_to_the_station_is_not_paired_and_parks_nothing() {
		VehicleRule rule = new VehicleRule();
		Node homeStation = new Node("ST_HOME", 139.7410000, 35.6800000);

		rule.leaveHome();
		rule.tookRailFromHome(ModeOption.CAR_PASSENGER, homeStation);

		assertNull(rule.fixed());
		assertNull(rule.parkedAtStation());
		assertNull(rule.parkedStation());
		assertEquals(
				EnumSet.of(ModeOption.BICYCLE, ModeOption.CAR_DRIVER, ModeOption.MOTORBIKE),
				rule.closed());

		assertEquals(
				Set.of(
						ModeOption.WALK,
						ModeOption.BICYCLE,
						ModeOption.CAR_DRIVER,
						ModeOption.CAR_PASSENGER,
						ModeOption.MOTORBIKE,
						ModeOption.BUS),
				VehicleRule.HOME_END_OPTIONS);
		assertEquals(
				Set.of(ModeOption.WALK, ModeOption.BUS),
				VehicleRule.FAR_END_OPTIONS);
	}
}
