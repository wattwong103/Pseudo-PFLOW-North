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

	private static double validatedTotal(List<Double> probabilities) {
		if (probabilities == null || probabilities.isEmpty()) {
			throw new NoWeight("weights list is empty");
		}
		double res = 0.0;
		for (Double e : probabilities) {
			if (e == null || !Double.isFinite(e) || e < 0.0) {
				throw new NoWeight("invalid weight: " + e);
			}
			res += e;
		}
		if (!Double.isFinite(res) || res <= 0.0) {
			throw new NoWeight("total weight must be positive and finite: " + res);
		}
		return res;
	}

	public static int choice(List<Double> probabilities, double random) {
		double totalWeight = validatedTotal(probabilities);
		if (!Double.isFinite(random) || random < 0.0) {
			throw new NoWeight("invalid random draw: " + random);
		}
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

	/**
	 * Weighted pick that preserves legacy "index 0" fallback when the list is empty
	 * or its total weight is not positive and finite (transition tables and S2 plain mode picks).
	 */
	public static int choiceOrFirst(List<Double> probabilities, double random) {
		if (probabilities == null || probabilities.isEmpty()) {
			return 0;
		}
		double res = 0.0;
		for (Double e : probabilities) {
			if (e == null || !Double.isFinite(e) || e < 0.0) {
				return 0;
			}
			res += e;
		}
		if (!Double.isFinite(res) || res <= 0.0) {
			return 0;
		}
		return choice(probabilities, random);
	}

	public static int choice(Double[] probabilities, double random) {
		if (probabilities == null) {
			throw new NoWeight("weights array is null");
		}
		return choice(Arrays.asList(probabilities), random);
	}

	public static int choice(double[] probabilities, double random) {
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
