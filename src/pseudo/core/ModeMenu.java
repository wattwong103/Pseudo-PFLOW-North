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

	private ModeMenu() {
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

	public static List<Double> allowed(
			List<Double> shares,
			PersonRow p,
			HouseholdRow h,
			Set<ModeOption> closed) {
		return allowed(shares, p, h, closed, DEFAULT_DRIVING_AGE);
	}

	public static List<Double> allowed(
			List<Double> shares,
			PersonRow p,
			HouseholdRow h,
			Set<ModeOption> closed,
			int drivingAge) {
		Objects.requireNonNull(shares, "shares");
		Objects.requireNonNull(p, "person");
		Objects.requireNonNull(h, "household");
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
		if (p.carAccess != 1 || p.age < drivingAge) {
			weights[ModeOption.CAR_DRIVER.ordinal()] = 0.0;
		}

		// C3: only a person with another household member holding car_access == 1 may choose CAR_PASSENGER
		if (h.carMembers - p.carAccess < 1) {
			weights[ModeOption.CAR_PASSENGER.ordinal()] = 0.0;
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
