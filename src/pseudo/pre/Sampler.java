package pseudo.pre;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongToDoubleFunction;

import pseudo.acs.PopulationAccessor.PopulationRow;
import pseudo.core.Draw;
import pseudo.core.Streams;
import pseudo.res.ELabor;

/**
 * Deterministic stratified population sampler (V3.3 design 5.3).
 * Groups population rows by (gcode, labor), keeps {@code max(1, round(N * fraction))}
 * simulated persons ranked by (FACT_SAMPLE draw, personId), and computes group weights N / n.
 */
public final class Sampler {

	public static final Set<Integer> DEFAULT_SIMULATED_LABORS = Collections.unmodifiableSet(
			new LinkedHashSet<>(Arrays.asList(
					ELabor.PRE_SCHOOL.getId(),
					ELabor.PRIMARY_SCHOOL.getId(),
					ELabor.SECONDARY_SCHOOL.getId(),
					ELabor.HIGH_SCHOOL.getId(),
					ELabor.COLLEGE.getId(),
					ELabor.JUNIOR_COLLEGE.getId(),
					ELabor.WORKER.getId(),
					ELabor.NO_LABOR.getId())));

	private Sampler() {
	}

	public static final class Group {
		public final String gcode;
		public final int labor;
		public final int population;
		public final int kept;
		public final boolean simulated;

		public Group(String gcode, int labor, int population, int kept, boolean simulated) {
			this.gcode = Objects.requireNonNull(gcode, "gcode");
			this.labor = labor;
			this.population = population;
			this.kept = kept;
			this.simulated = simulated;
		}

		public String gcode() { return gcode; }
		public int labor() { return labor; }
		public int population() { return population; }
		public int kept() { return kept; }
		public boolean simulated() { return simulated; }

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof Group)) return false;
			Group that = (Group) o;
			return labor == that.labor
					&& population == that.population
					&& kept == that.kept
					&& simulated == that.simulated
					&& gcode.equals(that.gcode);
		}

		@Override
		public int hashCode() {
			return Objects.hash(gcode, labor, population, kept, simulated);
		}

		@Override
		public String toString() {
			return "Group{gcode='" + gcode + "', labor=" + labor
					+ ", population=" + population + ", kept=" + kept
					+ ", simulated=" + simulated + '}';
		}
	}

	public static final class SampleResult {
		public final List<PopulationRow> kept;
		public final Map<Long, Double> weight;
		public final List<Group> groups;

		SampleResult(List<PopulationRow> kept, Map<Long, Double> weight, List<Group> groups) {
			this.kept = Collections.unmodifiableList(kept);
			this.weight = Collections.unmodifiableMap(weight);
			this.groups = Collections.unmodifiableList(groups);
		}

		public List<PopulationRow> kept() { return kept; }
		public Map<Long, Double> weight() { return weight; }
		public List<Group> groups() { return groups; }
	}

	private static final class GroupKey implements Comparable<GroupKey> {
		final String gcode;
		final int labor;

		GroupKey(String gcode, int labor) {
			this.gcode = gcode;
			this.labor = labor;
		}

		@Override
		public int compareTo(GroupKey o) {
			int cmp = this.gcode.compareTo(o.gcode);
			return cmp != 0 ? cmp : Integer.compare(this.labor, o.labor);
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof GroupKey)) return false;
			GroupKey that = (GroupKey) o;
			return labor == that.labor && gcode.equals(that.gcode);
		}

		@Override
		public int hashCode() {
			return Objects.hash(gcode, labor);
		}
	}

	private static final class RankedPerson implements Comparable<RankedPerson> {
		final PopulationRow row;
		final double draw;

		RankedPerson(PopulationRow row, double draw) {
			this.row = row;
			this.draw = draw;
		}

		@Override
		public int compareTo(RankedPerson o) {
			int cmp = Double.compare(this.draw, o.draw);
			return cmp != 0 ? cmp : Long.compare(this.row.personId, o.row.personId);
		}
	}

	public static SampleResult sample(List<PopulationRow> city, double fraction, long populationSeed) {
		return sample(city, fraction, populationSeed, DEFAULT_SIMULATED_LABORS);
	}

	public static SampleResult sample(
			List<PopulationRow> city,
			double fraction,
			long populationSeed,
			Set<Integer> simulatedLabors) {
		return sample(
				city,
				fraction,
				simulatedLabors,
				id -> Streams.of(populationSeed, Draw.FACT_SAMPLE, id).nextDouble());
	}

	static SampleResult sample(
			List<PopulationRow> city,
			double fraction,
			Set<Integer> simulatedLabors,
			LongToDoubleFunction drawFn) {
		Objects.requireNonNull(city, "city");
		Objects.requireNonNull(simulatedLabors, "simulatedLabors");
		Objects.requireNonNull(drawFn, "drawFn");
		if (!Double.isFinite(fraction) || !(fraction > 0.0 && fraction <= 1.0)) {
			throw new IllegalArgumentException("sampling fraction must be in (0.0, 1.0], got " + fraction);
		}

		Map<GroupKey, List<PopulationRow>> byGroup = new TreeMap<>();
		Set<Long> seenIds = new HashSet<>(city.size() * 2);
		for (PopulationRow row : city) {
			Objects.requireNonNull(row, "population row must not be null");
			if (!seenIds.add(row.personId)) {
				throw new IllegalArgumentException("Duplicate person_id in sample input: " + row.personId);
			}
			byGroup.computeIfAbsent(new GroupKey(row.gcode, row.labor), k -> new ArrayList<>()).add(row);
		}

		List<PopulationRow> kept = new ArrayList<>();
		Map<Long, Double> weights = new TreeMap<>();
		List<Group> groups = new ArrayList<>(byGroup.size());

		for (Map.Entry<GroupKey, List<PopulationRow>> entry : byGroup.entrySet()) {
			GroupKey key = entry.getKey();
			List<PopulationRow> members = entry.getValue();
			int population = members.size();
			boolean simulated = simulatedLabors.contains(key.labor);
			if (!simulated) {
				groups.add(new Group(key.gcode, key.labor, population, 0, false));
				continue;
			}

			int n = (int) Math.min((long) population, Math.max(1L, Math.round(population * fraction)));
			List<RankedPerson> ranked = new ArrayList<>(population);
			for (PopulationRow member : members) {
				double u = drawFn.applyAsDouble(member.personId);
				if (!Double.isFinite(u)) {
					throw new IllegalArgumentException("Non-finite draw value for person_id " + member.personId);
				}
				ranked.add(new RankedPerson(member, u));
			}
			Collections.sort(ranked);

			double groupWeight = (double) population / (double) n;
			for (int i = 0; i < n; i++) {
				PopulationRow chosen = ranked.get(i).row;
				kept.add(chosen);
				weights.put(chosen.personId, groupWeight);
			}
			groups.add(new Group(key.gcode, key.labor, population, n, true));
		}

		kept.sort(Comparator.comparingLong(r -> r.personId));
		return new SampleResult(kept, weights, groups);
	}
}
