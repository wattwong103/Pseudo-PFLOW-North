package pseudo.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import utils.Roulette;

public final class ModeMenu {

	public static final String DRIVING_AGE_KEY = "driving.age";

	public static final String MOTORBIKE_AGE_KEY = "motorbike.age";

	public static final String CYCLING_AGE_KEY = "cycling.age";

	public static final String MAX_WALK_DISTANCE_KEY = "max.walk.distance";

	public static final String MAX_BICYCLE_DISTANCE_KEY = "max.bicycle.distance";

	public static final String MAX_MOTORBIKE_DISTANCE_KEY = "max.motorbike.distance";

	public static final String TRAIN_SERVICE_START_KEY = "train.service.start";

	private ModeMenu() {
	}

	public static final class Limits {
		private final int drivingAge;
		private final int motorbikeAge;
		private final int cyclingAge;
		private final double maxWalkDistanceM;
		private final double maxBicycleDistanceM;
		private final double maxMotorbikeDistanceM;
		private final long trainServiceStartS;

		public Limits(
				int drivingAge,
				int motorbikeAge,
				int cyclingAge,
				double maxWalkDistanceM,
				double maxBicycleDistanceM,
				double maxMotorbikeDistanceM,
				long trainServiceStartS) {
			if (drivingAge < 0) {
				throw new IllegalArgumentException(DRIVING_AGE_KEY + " must be >= 0, got: " + drivingAge);
			}
			if (motorbikeAge < 0) {
				throw new IllegalArgumentException(MOTORBIKE_AGE_KEY + " must be >= 0, got: " + motorbikeAge);
			}
			if (cyclingAge < 0) {
				throw new IllegalArgumentException(CYCLING_AGE_KEY + " must be >= 0, got: " + cyclingAge);
			}
			if (!Double.isFinite(maxWalkDistanceM) || maxWalkDistanceM <= 0.0) {
				throw new IllegalArgumentException(
						MAX_WALK_DISTANCE_KEY + " must be finite and > 0, got: " + maxWalkDistanceM);
			}
			if (!Double.isFinite(maxBicycleDistanceM) || maxBicycleDistanceM <= 0.0) {
				throw new IllegalArgumentException(
						MAX_BICYCLE_DISTANCE_KEY + " must be finite and > 0, got: " + maxBicycleDistanceM);
			}
			if (!Double.isFinite(maxMotorbikeDistanceM) || maxMotorbikeDistanceM <= 0.0) {
				throw new IllegalArgumentException(
						MAX_MOTORBIKE_DISTANCE_KEY + " must be finite and > 0, got: " + maxMotorbikeDistanceM);
			}
			if (trainServiceStartS < 0L || trainServiceStartS > DayClock.DAY_END_S) {
				throw new IllegalArgumentException(
						TRAIN_SERVICE_START_KEY + " must be in 0.." + DayClock.DAY_END_S
								+ ", got: " + trainServiceStartS);
			}
			this.drivingAge = drivingAge;
			this.motorbikeAge = motorbikeAge;
			this.cyclingAge = cyclingAge;
			this.maxWalkDistanceM = maxWalkDistanceM;
			this.maxBicycleDistanceM = maxBicycleDistanceM;
			this.maxMotorbikeDistanceM = maxMotorbikeDistanceM;
			this.trainServiceStartS = trainServiceStartS;
		}

		public int drivingAge() {
			return drivingAge;
		}

		public int motorbikeAge() {
			return motorbikeAge;
		}

		public int cyclingAge() {
			return cyclingAge;
		}

		public double maxWalkDistanceM() {
			return maxWalkDistanceM;
		}

		public double maxBicycleDistanceM() {
			return maxBicycleDistanceM;
		}

		public double maxMotorbikeDistanceM() {
			return maxMotorbikeDistanceM;
		}

		public long trainServiceStartS() {
			return trainServiceStartS;
		}
	}

	public static Limits resolveLimits(Properties prop) {
		if (prop == null) {
			throw new IllegalStateException("Missing required mode-limit settings (properties is null)");
		}
		int drivingAge = requireNonNegativeInt(prop, DRIVING_AGE_KEY);
		int motorbikeAge = requireNonNegativeInt(prop, MOTORBIKE_AGE_KEY);
		int cyclingAge = requireNonNegativeInt(prop, CYCLING_AGE_KEY);
		double maxWalkM = requirePositiveDouble(prop, MAX_WALK_DISTANCE_KEY);
		double maxBicycleM = requirePositiveDouble(prop, MAX_BICYCLE_DISTANCE_KEY);
		double maxMotorbikeM = requirePositiveDouble(prop, MAX_MOTORBIKE_DISTANCE_KEY);
		long trainStartS = requireRangeLong(prop, TRAIN_SERVICE_START_KEY, 0L, DayClock.DAY_END_S);
		return new Limits(drivingAge, motorbikeAge, cyclingAge, maxWalkM, maxBicycleM, maxMotorbikeM, trainStartS);
	}

	private static String requireRaw(Properties prop, String key) {
		String raw = prop.getProperty(key);
		if (raw == null || raw.trim().isEmpty()) {
			throw new IllegalStateException("Missing required setting " + key);
		}
		return raw.trim();
	}

	private static int requireNonNegativeInt(Properties prop, String key) {
		String raw = requireRaw(prop, key);
		final int val;
		try {
			val = Integer.parseInt(raw);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid " + key + ": " + raw, e);
		}
		if (val < 0) {
			throw new IllegalArgumentException(key + " must be >= 0, got: " + val);
		}
		return val;
	}

	private static double requirePositiveDouble(Properties prop, String key) {
		String raw = requireRaw(prop, key);
		final double val;
		try {
			val = Double.parseDouble(raw);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid " + key + ": " + raw, e);
		}
		if (!Double.isFinite(val) || val <= 0.0) {
			throw new IllegalArgumentException(key + " must be finite and > 0, got: " + raw);
		}
		return val;
	}

	private static long requireRangeLong(Properties prop, String key, long min, long max) {
		String raw = requireRaw(prop, key);
		final long val;
		try {
			val = Long.parseLong(raw);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid " + key + ": " + raw, e);
		}
		if (val < min || val > max) {
			throw new IllegalArgumentException(key + " must be in " + min + ".." + max + ", got: " + val);
		}
		return val;
	}

	/**
	 * The six-argument form for a station leg or any trip that stands alone: the trip's own distance also
	 * stands for the round's longest trip.
	 */
	public static List<Double> allowed(
			List<Double> shares,
			PersonRow p,
			HouseholdRow h,
			Set<ModeOption> closed,
			Limits limits,
			double straightDistanceM) {
		return allowed(shares, p, h, closed, limits, straightDistanceM, straightDistanceM);
	}

	/**
	 * The options a person may take on one trip or leg, renormalised to sum to 1.
	 *
	 * <p>Rail is on offer at any hour: the menu has no rail-hour gate. The plain trip generator floors the
	 * departure instead: a rail trip that would leave before {@code train.service.start} leaves at it and
	 * arrives late (design 6.2, as amended on 2026-12-09).
	 */
	public static List<Double> allowed(
			List<Double> shares,
			PersonRow p,
			HouseholdRow h,
			Set<ModeOption> closed,
			Limits limits,
			double straightDistanceM,
			double roundMaxDistanceM) {
		Objects.requireNonNull(shares, "shares");
		Objects.requireNonNull(p, "person");
		Objects.requireNonNull(h, "household");
		Objects.requireNonNull(limits, "limits");
		if (!Double.isFinite(straightDistanceM) || straightDistanceM < 0.0) {
			throw new IllegalArgumentException("Invalid straightDistanceM: " + straightDistanceM);
		}
		if (!Double.isFinite(roundMaxDistanceM) || roundMaxDistanceM < 0.0) {
			throw new IllegalArgumentException("Invalid roundMaxDistanceM: " + roundMaxDistanceM);
		}
		ModeOption[] options = ModeOption.values();
		if (shares.size() != options.length) {
			throw new IllegalArgumentException(
					"Expected " + options.length + " mode shares, got " + shares.size());
		}

		double[] weights = new double[options.length];
		for (int i = 0; i < options.length; i++) {
			Double val = shares.get(i);
			if (val == null || !Double.isFinite(val.doubleValue()) || val.doubleValue() < 0.0) {
				throw new Roulette.NoWeight("Invalid mode share at index " + i + ": " + val);
			}
			weights[i] = val.doubleValue();
		}

		// C2: only a person with car_access == 1 aged >= driving.age may choose CAR_DRIVER
		if (p.carAccess != 1 || p.age < limits.drivingAge()) {
			weights[ModeOption.CAR_DRIVER.ordinal()] = 0.0;
		}

		// C3: only a person with another household member holding car_access == 1 may choose CAR_PASSENGER
		if (h.carMembers - p.carAccess < 1) {
			weights[ModeOption.CAR_PASSENGER.ordinal()] = 0.0;
		}

		// Task 8: MOTORBIKE requires age >= motorbike.age
		if (p.age < limits.motorbikeAge()) {
			weights[ModeOption.MOTORBIKE.ordinal()] = 0.0;
		}

		// Task 8: BICYCLE requires age >= cycling.age (gating choice, not persons.bicycle)
		if (p.age < limits.cyclingAge()) {
			weights[ModeOption.BICYCLE.ordinal()] = 0.0;
		}

		// Task 8: WALK requires straight-line distance <= max.walk.distance
		if (straightDistanceM > limits.maxWalkDistanceM()) {
			weights[ModeOption.WALK.ordinal()] = 0.0;
		}

		// The round's own vehicle is tested against the round's longest trip (rule A, North 2026-12-15)
		if (roundMaxDistanceM > limits.maxBicycleDistanceM()) {
			weights[ModeOption.BICYCLE.ordinal()] = 0.0;
		}
		if (roundMaxDistanceM > limits.maxMotorbikeDistanceM()) {
			weights[ModeOption.MOTORBIKE.ordinal()] = 0.0;
		}

		if (closed != null && !closed.isEmpty()) {
			for (ModeOption opt : closed) {
				if (opt != null) {
					weights[opt.ordinal()] = 0.0;
				}
			}
		}

		double sum = 0.0;
		for (double w : weights) {
			sum += w;
		}
		if (!Double.isFinite(sum) || sum <= 0.0) {
			throw new Roulette.NoWeight("No allowed mode option has positive share");
		}

		List<Double> out = new ArrayList<>(options.length);
		for (double w : weights) {
			out.add(w / sum);
		}
		return Collections.unmodifiableList(out);
	}
}
