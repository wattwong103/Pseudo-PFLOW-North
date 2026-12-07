package pseudo.pre;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

import pseudo.acs.PopulationAccessor.PopulationRow;
import pseudo.core.Draw;
import pseudo.core.PersonId;
import pseudo.core.Streams;

/**
 * Deterministic car and bicycle ownership flags and whole-household counts (V3.3 design 6.3, C1).
 */
public final class VehicleFlags {

	public static final int CAR_ACCESS_MIN_AGE = 20;

	private VehicleFlags() {
	}

	public static final class Flags {
		public final boolean carAccess;
		public final boolean bicycle;

		public Flags(boolean carAccess, boolean bicycle) {
			this.carAccess = carAccess;
			this.bicycle = bicycle;
		}

		public boolean carAccess() { return carAccess; }
		public boolean bicycle() { return bicycle; }
		public int carAccessInt() { return carAccess ? 1 : 0; }
		public int bicycleInt() { return bicycle ? 1 : 0; }

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof Flags)) return false;
			Flags that = (Flags) o;
			return carAccess == that.carAccess && bicycle == that.bicycle;
		}

		@Override
		public int hashCode() {
			return Objects.hash(carAccess, bicycle);
		}

		@Override
		public String toString() {
			return "Flags{carAccess=" + carAccess + ", bicycle=" + bicycle + '}';
		}
	}

	public static final class HouseholdFacts {
		public final int members;
		public final int carMembers;

		public HouseholdFacts(int members, int carMembers) {
			if (members < 1 || carMembers < 0 || carMembers > members) {
				throw new IllegalArgumentException(
						"Invalid household counts: members=" + members + ", carMembers=" + carMembers);
			}
			this.members = members;
			this.carMembers = carMembers;
		}

		public int members() { return members; }
		public int carMembers() { return carMembers; }

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof HouseholdFacts)) return false;
			HouseholdFacts that = (HouseholdFacts) o;
			return members == that.members && carMembers == that.carMembers;
		}

		@Override
		public int hashCode() {
			return Objects.hash(members, carMembers);
		}

		@Override
		public String toString() {
			return "HouseholdFacts{members=" + members + ", carMembers=" + carMembers + '}';
		}
	}

	public static Map<Long, Flags> draw(List<PopulationRow> city, Properties prop, long populationSeed) {
		return draw(city, prop, populationSeed, null);
	}

	public static Map<Long, Flags> draw(
			List<PopulationRow> city,
			Properties prop,
			long populationSeed,
			Set<Integer> bicycleRateMissingPrefs) {
		Objects.requireNonNull(city, "city");
		Objects.requireNonNull(prop, "prop");

		Map<Integer, Double> carRateCache = new HashMap<>();
		Map<Integer, Double> bikeRateCache = new HashMap<>();
		Map<Long, Flags> out = new TreeMap<>();
		Set<Long> seenIds = new HashSet<>(city.size() * 2);

		for (PopulationRow row : city) {
			Objects.requireNonNull(row, "population row must not be null");
			if (!seenIds.add(row.personId)) {
				throw new IllegalArgumentException("Duplicate person_id in vehicle draw: " + row.personId);
			}
			int pref = prefectureOf(row.gcode);

			Double carRate = carRateCache.get(pref);
			if (carRate == null) {
				carRate = resolveCarRate(prop, pref);
				carRateCache.put(pref, carRate);
			}
			Double bikeRate = bikeRateCache.get(pref);
			if (bikeRate == null) {
				bikeRate = resolveBikeRate(prop, pref, bicycleRateMissingPrefs);
				bikeRateCache.put(pref, bikeRate);
			}

			boolean carAccess = row.age >= CAR_ACCESS_MIN_AGE
					&& Streams.of(populationSeed, Draw.FACT_CAR, row.personId).nextDouble() < carRate;
			boolean bicycle = Streams.of(populationSeed, Draw.FACT_BICYCLE, row.personId).nextDouble() < bikeRate;
			out.put(row.personId, new Flags(carAccess, bicycle));
		}

		return Collections.unmodifiableMap(out);
	}

	public static Map<String, HouseholdFacts> householdFacts(
			List<PopulationRow> city,
			Map<Long, Flags> flags) {
		Objects.requireNonNull(city, "city");
		Objects.requireNonNull(flags, "flags");

		Map<String, int[]> counts = new TreeMap<>();
		Set<Long> seenIds = new HashSet<>(city.size() * 2);
		for (PopulationRow row : city) {
			Objects.requireNonNull(row, "population row must not be null");
			if (!seenIds.add(row.personId)) {
				throw new IllegalArgumentException("Duplicate person_id in householdFacts: " + row.personId);
			}
			Flags f = flags.get(row.personId);
			if (f == null) {
				throw new IllegalArgumentException("Missing vehicle flags for person_id " + row.personId);
			}
			int[] tally = counts.computeIfAbsent(row.householdId, k -> new int[2]);
			tally[0]++;
			if (f.carAccess) {
				tally[1]++;
			}
		}

		Map<String, HouseholdFacts> out = new TreeMap<>();
		for (Map.Entry<String, int[]> entry : counts.entrySet()) {
			int[] t = entry.getValue();
			out.put(entry.getKey(), new HouseholdFacts(t[0], t[1]));
		}
		return Collections.unmodifiableMap(out);
	}

	private static int prefectureOf(String gcode) {
		PersonId.of(gcode, 0L, 1);
		int pref = Integer.parseInt(gcode.substring(0, 2));
		if (pref < 1) {
			throw new IllegalArgumentException("Invalid prefecture code in gcode: " + gcode);
		}
		return pref;
	}

	private static double resolveCarRate(Properties prop, int pref) {
		String key = "car." + pref;
		String raw = prop.getProperty(key);
		if (raw == null || raw.trim().isEmpty()) {
			throw new IllegalStateException("Missing required car ownership rate: " + key);
		}
		return parseUnitRate(key, raw);
	}

	private static double resolveBikeRate(Properties prop, int pref, Set<Integer> missingPrefsOut) {
		String key = "bike." + pref;
		String raw = prop.getProperty(key);
		if (raw == null) {
			if (missingPrefsOut != null) {
				missingPrefsOut.add(pref);
			}
			return 0.0;
		}
		if (raw.trim().isEmpty()) {
			throw new IllegalArgumentException("Blank bicycle ownership rate: " + key);
		}
		return parseUnitRate(key, raw);
	}

	private static double parseUnitRate(String key, String raw) {
		double rate;
		try {
			rate = Double.parseDouble(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid numeric rate for " + key + ": " + raw, e);
		}
		if (!Double.isFinite(rate) || rate < 0.0 || rate > 1.0) {
			throw new IllegalArgumentException("Rate for " + key + " must be in [0.0, 1.0], got " + raw);
		}
		return rate;
	}
}
