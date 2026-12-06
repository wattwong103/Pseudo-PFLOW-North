package utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

public class RouletteTest {

	@Test
	public void all_zero_weights_throw() {
		List<Double> zeros = Arrays.asList(0.0, 0.0, 0.0);
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choice(zeros, 0.5));
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choice(new double[]{0.0, 0.0}, 0.5));
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choice(new Double[]{0.0, 0.0}, 0.5));
	}

	@Test
	public void nan_weight_throws() {
		List<Double> withNan = Arrays.asList(1.0, Double.NaN, 2.0);
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choice(withNan, 0.2));

		List<Double> withInf = Arrays.asList(1.0, Double.POSITIVE_INFINITY);
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choice(withInf, 0.2));

		List<Double> withNegative = Arrays.asList(2.0, -0.5);
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choice(withNegative, 0.2));
	}

	@Test
	public void empty_list_throws() {
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choice(Collections.emptyList(), 0.5));
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choice((List<Double>) null, 0.5));
	}

	@Test
	public void choice_or_first_returns_zero_for_all_zero() {
		assertEquals(0, Roulette.choiceOrFirst(Arrays.asList(0.0, 0.0, 0.0), 0.75));
		assertEquals(0, Roulette.choiceOrFirst(Collections.emptyList(), 0.5));
	}

	@Test
	public void choice_or_first_rejects_null_negative_and_nan_weights() {
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choiceOrFirst(null, 0.5));
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choiceOrFirst(Arrays.asList(1.0, null), 0.5));
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choiceOrFirst(Arrays.asList(-0.5, 1.5), 0.8));
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choiceOrFirst(Arrays.asList(Double.NaN, 1.0), 0.2));
		assertThrows(Roulette.NoWeight.class, () -> Roulette.choiceOrFirst(Arrays.asList(Double.POSITIVE_INFINITY, 1.0), 0.2));
	}

	@Test
	public void invalid_random_throws_illegal_argument_not_no_weight() {
		List<Double> valid = Arrays.asList(1.0, 2.0);
		List<Double> zeros = Arrays.asList(0.0, 0.0);
		for (double bad : new double[]{-0.01, 1.0, 1.5, Double.NaN, Double.POSITIVE_INFINITY}) {
			assertThrows(IllegalArgumentException.class, () -> Roulette.choice(valid, bad));
			assertThrows(IllegalArgumentException.class, () -> Roulette.choiceOrFirst(zeros, bad));
		}
	}

	@Test
	public void ordinary_weights_pick_by_cumulative_share() {
		List<Double> weights = Arrays.asList(1.0, 3.0);
		assertEquals(0, Roulette.choice(weights, 0.2));
		assertEquals(1, Roulette.choice(weights, 0.3));
		assertEquals(0, Roulette.choiceOrFirst(weights, 0.2));
		assertEquals(1, Roulette.choiceOrFirst(weights, 0.3));

		// Leading and trailing zero-weight entries are never picked.
		assertEquals(2, Roulette.choice(Arrays.asList(0.0, 0.0, 1.0), 0.0));
		assertEquals(1, Roulette.choice(Arrays.asList(0.3, 0.7, 0.0), 1.0 - 0x1.0p-53));
	}
}
