package utils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class Roulette {

	public static final class NoWeight extends RuntimeException {
		private static final long serialVersionUID = 1L;

		public NoWeight(String message) {
			super(message);
		}
	}

	private static void validateRandom(double random) {
		if (!Double.isFinite(random) || random < 0.0 || random >= 1.0) {
			throw new IllegalArgumentException("random must be in [0.0, 1.0): " + random);
		}
	}

	private static double sumValidatedElements(List<Double> probabilities) {
		if (probabilities == null) {
			throw new NoWeight("weights list is null");
		}
		double res = 0.0;
		for (Double e : probabilities) {
			if (e == null || !Double.isFinite(e) || e < 0.0) {
				throw new NoWeight("invalid weight: " + e);
			}
			res += e;
		}
		if (!Double.isFinite(res)) {
			throw new NoWeight("total weight overflowed: " + res);
		}
		return res;
	}

	public static int choice(List<Double> probabilities, double random) {
		validateRandom(random);
		if (probabilities == null || probabilities.isEmpty()) {
			throw new NoWeight("weights list is empty");
		}
		double totalWeight = sumValidatedElements(probabilities);
		if (totalWeight <= 0.0) {
			throw new NoWeight("total weight must be positive and finite: " + totalWeight);
		}
		return pickFromValidated(probabilities, totalWeight, random);
	}

	/**
	 * Weighted pick that preserves legacy "index 0" fallback ONLY when the list is empty
	 * or all weights are zero (Markov transition tables and S2 plain mode picks).
	 * Null lists, null/negative/non-finite weights, and invalid random draws still fail loudly.
	 */
	public static int choiceOrFirst(List<Double> probabilities, double random) {
		validateRandom(random);
		double totalWeight = sumValidatedElements(probabilities);
		if (probabilities.isEmpty() || totalWeight == 0.0) {
			return 0;
		}
		return pickFromValidated(probabilities, totalWeight, random);
	}

	private static int pickFromValidated(List<Double> probabilities, double totalWeight, double random) {
		double target = random * totalWeight;
		double sum = 0.0;
		int lastPositive = 0;
		for (int i = 0; i < probabilities.size(); i++) {
			double w = probabilities.get(i);
			if (w > 0.0) {
				lastPositive = i;
			}
			sum += w;
			if (target <= sum && w > 0.0) {
				return i;
			}
		}
		return lastPositive;
	}

	public static int choice(Double[] probabilities, double random) {
		validateRandom(random);
		if (probabilities == null) {
			throw new NoWeight("weights array is null");
		}
		return choice(Arrays.asList(probabilities), random);
	}

	public static int choice(double[] probabilities, double random) {
		validateRandom(random);
		if (probabilities == null) {
			throw new NoWeight("weights array is null");
		}
		List<Double> list = new ArrayList<>(probabilities.length);
		for (double e : probabilities) {
			list.add(e);
		}
		return choice(list, random);
	}
}
