package pseudo.pre;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import pseudo.acs.PopulationAccessor.PopulationRow;
import pseudo.core.PersonId;
import pseudo.pre.Sampler.Group;
import pseudo.pre.Sampler.SampleResult;

public class SamplerTest {

	private static PopulationRow makePerson(String gcode, long hhNum, int slot, int labor) {
		long pid = PersonId.of(gcode, hhNum, slot);
		return new PopulationRow(
				pid,
				gcode + "_" + hhNum,
				gcode,
				slot,
				slot == 1 ? "head" : "child",
				30,
				32,
				1,
				labor,
				139.7500000,
				35.6800000,
				3);
	}

	@Test
	public void kept_count_is_rounded_and_never_zero() {
		List<PopulationRow> five = new ArrayList<>();
		for (int i = 1; i <= 5; i++) {
			five.add(makePerson("13101", i, 1, 21));
		}
		SampleResult rFive = Sampler.sample(five, 0.5, 1L, Sampler.DEFAULT_SIMULATED_LABORS);
		assertEquals(3, rFive.kept().size());
		assertEquals(1, rFive.groups().size());
		assertEquals(5, rFive.groups().get(0).population());
		assertEquals(3, rFive.groups().get(0).kept());
		assertTrue(rFive.groups().get(0).simulated());

		List<PopulationRow> single = Collections.singletonList(makePerson("13101", 1, 1, 21));
		SampleResult rOne = Sampler.sample(single, 0.01, 1L, Sampler.DEFAULT_SIMULATED_LABORS);
		assertEquals(1, rOne.kept().size());
		assertEquals(1, rOne.groups().get(0).kept());
		assertEquals(1.0, rOne.weight().get(single.get(0).personId), 1e-12);

		List<PopulationRow> four = new ArrayList<>();
		for (int i = 1; i <= 4; i++) {
			four.add(makePerson("13101", i, 1, 21));
		}
		SampleResult rFour = Sampler.sample(four, 1.0, 1L, Sampler.DEFAULT_SIMULATED_LABORS);
		assertEquals(4, rFour.kept().size());
		assertEquals(4, rFour.groups().get(0).kept());
	}

	@Test
	public void weight_is_population_over_kept() {
		List<PopulationRow> rows = new ArrayList<>();
		for (int i = 1; i <= 7; i++) {
			rows.add(makePerson("13101", i, 1, 21));
		}
		for (int i = 1; i <= 5; i++) {
			rows.add(makePerson("13101", 10 + i, 1, 23));
		}
		SampleResult res = Sampler.sample(rows, 0.3, 42L, Sampler.DEFAULT_SIMULATED_LABORS);
		assertEquals(res.kept().size(), res.weight().size());

		for (Group g : res.groups()) {
			double expectedWeight = (double) g.population() / g.kept();
			assertEquals(g.population(), g.kept() * expectedWeight, 1e-9);
			for (PopulationRow p : res.kept()) {
				if (p.gcode.equals(g.gcode()) && p.labor == g.labor()) {
					assertEquals(expectedWeight, res.weight().get(p.personId), 1e-12);
				}
			}
		}
	}

	@Test
	public void smaller_fraction_keeps_a_subset() {
		List<PopulationRow> rows = new ArrayList<>();
		for (int i = 1; i <= 24; i++) {
			rows.add(makePerson("13101", i, 1, 21));
		}
		for (int i = 1; i <= 12; i++) {
			rows.add(makePerson("13101", 30 + i, 1, 15));
		}
		SampleResult quarter = Sampler.sample(rows, 0.25, 7L, Sampler.DEFAULT_SIMULATED_LABORS);
		SampleResult half = Sampler.sample(rows, 0.5, 7L, Sampler.DEFAULT_SIMULATED_LABORS);

		Set<Long> halfIds = half.kept().stream().map(r -> r.personId).collect(Collectors.toSet());
		for (PopulationRow r : quarter.kept()) {
			assertTrue(halfIds.contains(r.personId),
					"person " + r.personId + " kept at 0.25 must also be kept at 0.5");
		}
	}

	@Test
	public void result_does_not_depend_on_input_order() {
		List<PopulationRow> rows = new ArrayList<>();
		for (int i = 1; i <= 15; i++) {
			rows.add(makePerson("13102", i, 1, 21));
			rows.add(makePerson("13101", i, 1, 21));
			rows.add(makePerson("13101", i, 2, 12));
		}
		rows.add(makePerson("13101", 20, 1, 22));

		SampleResult baseline = Sampler.sample(rows, 0.4, 99L, Sampler.DEFAULT_SIMULATED_LABORS);
		List<Long> baseIds = baseline.kept().stream().map(r -> r.personId).collect(Collectors.toList());

		for (int k = 1; k < baseIds.size(); k++) {
			assertTrue(baseIds.get(k - 1) < baseIds.get(k), "kept rows must be sorted ascending by personId");
		}

		List<PopulationRow> shuffled = new ArrayList<>(rows);
		Collections.shuffle(shuffled, new Random(12345L));
		SampleResult reordered = Sampler.sample(shuffled, 0.4, 99L, Sampler.DEFAULT_SIMULATED_LABORS);

		assertEquals(baseline.kept(), reordered.kept());
		assertEquals(baseline.weight(), reordered.weight());
		assertEquals(baseline.groups(), reordered.groups());
	}

	@Test
	public void tie_goes_to_the_smaller_id() {
		PopulationRow largerId = makePerson("13101", 2, 1, 21);
		PopulationRow smallerId = makePerson("13101", 1, 1, 21);

		List<PopulationRow> descOrder = Arrays.asList(largerId, smallerId);
		SampleResult resDesc = Sampler.sample(
				descOrder, 0.25, Sampler.DEFAULT_SIMULATED_LABORS, id -> 0.42);
		assertEquals(1, resDesc.kept().size());
		assertEquals(smallerId.personId, resDesc.kept().get(0).personId);

		List<PopulationRow> ascOrder = Arrays.asList(smallerId, largerId);
		SampleResult resAsc = Sampler.sample(
				ascOrder, 0.25, Sampler.DEFAULT_SIMULATED_LABORS, id -> 0.42);
		assertEquals(1, resAsc.kept().size());
		assertEquals(smallerId.personId, resAsc.kept().get(0).personId);
	}

	@Test
	public void keeps_the_n_smallest_draws() {
		PopulationRow p1 = makePerson("13101", 1, 1, 21);
		PopulationRow p2 = makePerson("13101", 2, 1, 21);
		PopulationRow p3 = makePerson("13101", 3, 1, 21);
		PopulationRow p4 = makePerson("13101", 4, 1, 21);
		PopulationRow p5 = makePerson("13101", 5, 1, 21);

		java.util.Map<Long, Double> draws = new java.util.HashMap<>();
		draws.put(p1.personId, 0.80);
		draws.put(p2.personId, 0.20);
		draws.put(p3.personId, 0.90);
		draws.put(p4.personId, 0.10);
		draws.put(p5.personId, 0.50);

		// round(5 * 0.4) = 2 kept -> must keep p4 (0.10) and p2 (0.20), NOT p3 (0.90) and p1 (0.80).
		SampleResult res = Sampler.sample(
				Arrays.asList(p1, p2, p3, p4, p5),
				0.4,
				Sampler.DEFAULT_SIMULATED_LABORS,
				draws::get);

		List<Long> keptIds = res.kept().stream().map(r -> r.personId).collect(Collectors.toList());
		assertEquals(Arrays.asList(p2.personId, p4.personId), keptIds);
	}

	@Test
	public void unsimulated_groups_are_listed_and_keep_nobody() {
		List<PopulationRow> rows = Arrays.asList(
				makePerson("13102", 1, 1, 21),
				makePerson("13101", 1, 1, 22), // jobless -> unsimulated
				makePerson("13101", 2, 1, 10), // infant -> unsimulated
				makePerson("13101", 3, 1, 4),  // undefined -> unsimulated
				makePerson("13101", 4, 1, 11),
				makePerson("13101", 5, 1, 12),
				makePerson("13101", 6, 1, 13),
				makePerson("13101", 7, 1, 14),
				makePerson("13101", 8, 1, 15),
				makePerson("13101", 9, 1, 16),
				makePerson("13101", 10, 1, 21),
				makePerson("13101", 11, 1, 23));

		SampleResult res = Sampler.sample(rows, 0.5, 1L);
		Set<Integer> keptLabors = res.kept().stream().map(r -> r.labor).collect(Collectors.toSet());
		assertEquals(Sampler.DEFAULT_SIMULATED_LABORS, keptLabors);
		assertFalse(keptLabors.contains(4));
		assertFalse(keptLabors.contains(10));
		assertFalse(keptLabors.contains(22));

		// Groups are sorted deterministically by (gcode, labor).
		List<String> groupKeys = res.groups().stream()
				.map(g -> g.gcode() + ":" + g.labor())
				.collect(Collectors.toList());
		assertEquals(Arrays.asList(
				"13101:4", "13101:10", "13101:11", "13101:12", "13101:13",
				"13101:14", "13101:15", "13101:16", "13101:21", "13101:22",
				"13101:23", "13102:21"), groupKeys);

		for (Group g : res.groups()) {
			if (g.labor() == 4 || g.labor() == 10 || g.labor() == 22) {
				assertFalse(g.simulated());
				assertEquals(0, g.kept());
			} else {
				assertTrue(g.simulated());
				assertEquals(1, g.kept());
			}
		}
	}

	@Test
	public void fraction_out_of_range_is_refused() {
		List<PopulationRow> rows = Collections.singletonList(makePerson("13101", 1, 1, 21));
		Set<Integer> sim = new HashSet<>(Sampler.DEFAULT_SIMULATED_LABORS);

		assertThrows(IllegalArgumentException.class, () -> Sampler.sample(rows, 0.0, 1L, sim));
		assertThrows(IllegalArgumentException.class, () -> Sampler.sample(rows, -0.0, 1L, sim));
		assertThrows(IllegalArgumentException.class, () -> Sampler.sample(rows, -0.1, 1L, sim));
		assertThrows(IllegalArgumentException.class, () -> Sampler.sample(rows, 1.5, 1L, sim));
		assertThrows(IllegalArgumentException.class, () -> Sampler.sample(rows, Double.NaN, 1L, sim));
		assertThrows(IllegalArgumentException.class, () -> Sampler.sample(rows, Double.POSITIVE_INFINITY, 1L, sim));

		// Duplicate person_id is also refused.
		List<PopulationRow> dup = Arrays.asList(rows.get(0), rows.get(0));
		assertThrows(IllegalArgumentException.class, () -> Sampler.sample(dup, 0.5, 1L, sim));
	}
}
