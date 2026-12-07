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
	public static final int DEFAULT_DRIVING_AGE = 18;

	public static final String MOTORBIKE_AGE_KEY = "motorbike.age";
	public static final int DEFAULT_MOTORBIKE_AGE = 16;

	public static final String CYCLING_AGE_KEY = "cycling.age";
	public static final int DEFAULT_CYCLING_AGE = 6;

	public static final String MAX_WALK_DISTANCE_KEY = "max.walk.distance";
	public static final double DEFAULT_MAX_WALK_DISTANCE_M = 3000.0;

	public static final String TRAIN_SERVICE_START_KEY = "train.service.start";
	public static final long DEFAULT_TRAIN_SERVICE_START_S = 18000L;

	private ModeMenu() {
	}

	public static final class Limits {
		private final int drivingAge;
		private final int motorbikeAge;
		private final int cyclingAge;
		private final double maxWalkDistanceM;
		private final long trainServiceStartS;

		public Limits(
				int drivingAge,
				int motorbikeAge,
				int cyclingAge,
				double maxWalkDistanceM,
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
			if (trainServiceStartS < 0L || trainServiceStartS > DayClock.DAY_END_S) {
				throw new IllegalArgumentException(
						TRAIN_SERVICE_START_KEY + " must be in 0.." + DayClock.DAY_END_S
								+ ", got: " + trainServiceStartS);
			}
			this.drivingAge = drivingAge;
			this.motorbikeAge = motorbikeAge;
			this.cyclingAge = cyclingAge;
			this.maxWalkDistanceM = maxWalkDistanceM;
			this.trainServiceStartS = trainServiceStartS;
		}

		public static Limits defaults() {
			return new Limits(
					DEFAULT_DRIVING_AGE,
					DEFAULT_MOTORBIKE_AGE,
					DEFAULT_CYCLING_AGE,
					DEFAULT_MAX_WALK_DISTANCE_M,
					DEFAULT_TRAIN_SERVICE_START_S);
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

		public long trainServiceStartS() {
			return trainServiceStartS;
		}
	}

	public static int resolveDrivingAge(Properties prop) {
		if (prop == null) {
			return DEFAULT_DRIVING_AGE;
		}
		String raw = prop.getProperty(DRIVING_AGE_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			return DEFAULT_DRIVING_AGE;
		}
		final int age;
		try {
			age = Integer.parseInt(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid " + DRIVING_AGE_KEY + ": " + raw, e);
		}
		if (age < 0) {
			throw new IllegalArgumentException(DRIVING_AGE_KEY + " must be >= 0, got: " + age);
		}
		return age;
	}

	public static Limits resolveLimits(Properties prop) {
		if (prop == null) {
			throw new IllegalStateException("Missing required mode-limit settings (properties is null)");
		}
		int drivingAge = resolveDrivingAge(prop);
		int motorbikeAge = requireNonNegativeInt(prop, MOTORBIKE_AGE_KEY);
		int cyclingAge = requireNonNegativeInt(prop, CYCLING_AGE_KEY);
		double maxWalkM = requirePositiveDouble(prop, MAX_WALK_DISTANCE_KEY);
		long trainStartS = requireRangeLong(prop, TRAIN_SERVICE_START_KEY, 0L, DayClock.DAY_END_S);
		return new Limits(drivingAge, motorbikeAge, cyclingAge, maxWalkM, trainStartS);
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

	public static List<Double> allowed(
			List<Double> shares,
			PersonRow p,
			HouseholdRow h,
			Set<ModeOption> closed) {
		return allowed(shares, p, h, closed, Limits.defaults(), 0.0, null);
	}

	public static List<Double> allowed(
			List<Double> shares,
			PersonRow p,
			HouseholdRow h,
			Set<ModeOption> closed,
			int drivingAge) {
		Limits lim = new Limits(
				drivingAge,
				DEFAULT_MOTORBIKE_AGE,
				DEFAULT_CYCLING_AGE,
				DEFAULT_MAX_WALK_DISTANCE_M,
				DEFAULT_TRAIN_SERVICE_START_S);
		return allowed(shares, p, h, closed, lim, 0.0, null);
	}

	public static List<Double> allowed(
			List<Double> shares,
			PersonRow p,
			HouseholdRow h,
			Set<ModeOption> closed,
			Limits limits,
			double straightDistanceM,
			Long candidateDepS) {
		Objects.requireNonNull(shares, "shares");
		Objects.requireNonNull(p, "person");
		Objects.requireNonNull(h, "household");
		Objects.requireNonNull(limits, "limits");
		if (!Double.isFinite(straightDistanceM) || straightDistanceM < 0.0) {
			throw new IllegalArgumentException("Invalid straightDistanceM: " + straightDistanceM);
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

		// Task 8: RAIL closed when the trip's final departure is before train.service.start
		if (candidateDepS != null && candidateDepS.longValue() < limits.trainServiceStartS()) {
			weights[ModeOption.RAIL.ordinal()] = 0.0;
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
