package pseudo.acs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import pseudo.core.ModeOption;
import pseudo.res.EPTCity;
import pseudo.res.EGender;
import pseudo.res.EPurpose;
import pseudo.res.ETransport;
import utils.Roulette;

public class ModeAccessor {

	public static final class LookupResult {
		private final List<Double> shares;
		private final boolean borrowed;

		public LookupResult(List<Double> shares, boolean borrowed) {
			this.shares = shares;
			this.borrowed = borrowed;
		}

		public List<Double> shares() {
			return shares;
		}

		public boolean borrowed() {
			return borrowed;
		}
	}

	private static final int[][] BORROW_ORDER = {
		{},
		{2, 3, 4},
		{1, 3, 4},
		{2, 4, 1},
		{3, 2, 1}
	};

	private Map<EPTCity, Map<EGender, Map<EPurpose, Map<Integer, Map<Integer, List<Double>>>>>> data;

	public ModeOption getOption(int index) {
		ModeOption[] opts = ModeOption.values();
		if (index < 0 || index >= opts.length) {
			throw new IllegalArgumentException("Invalid mode option index: " + index);
		}
		return opts[index];
	}

	public ETransport getCode(int index) {
		return getOption(index).transport();
	}

	public ModeAccessor(String filename) {
		super();
		this.load(filename);
	}

	public int size() {
		return data.size();
	}

	public List<Double> get(EPTCity type, EGender gender, EPurpose purpose, int age, double distance) {
		return lookup(type, gender, purpose, age, distance).shares();
	}

	public LookupResult lookup(EPTCity type, EGender gender, EPurpose purpose, int age, double distance) {
		int ageCode = toAgeBand(age);
		int distanceCode = toDistanceCode(distance);

		Map<EGender, Map<EPurpose, Map<Integer, Map<Integer, List<Double>>>>> byGender =
				type == null ? null : data.get(type);
		Map<EPurpose, Map<Integer, Map<Integer, List<Double>>>> byPurpose =
				(byGender == null || gender == null) ? null : byGender.get(gender);
		Map<Integer, Map<Integer, List<Double>>> byAge =
				(byPurpose == null || purpose == null) ? null : byPurpose.get(purpose);
		Map<Integer, List<Double>> byDist =
				byAge == null ? null : byAge.get(ageCode);
		List<Double> primary =
				byDist == null ? null : byDist.get(distanceCode);

		if (primary == null) {
			throw new IllegalArgumentException(
					"Missing mode-table cell for key (type=" + type
							+ ", gender=" + gender
							+ ", purpose=" + purpose
							+ ", ageCode=" + ageCode
							+ ", distanceCode=" + distanceCode + ")");
		}

		if (sumWeights(primary) > 0.0) {
			return new LookupResult(Collections.unmodifiableList(new ArrayList<>(primary)), false);
		}

		for (int candBand : BORROW_ORDER[ageCode]) {
			Map<Integer, List<Double>> candByDist = byAge.get(candBand);
			List<Double> cand = candByDist == null ? null : candByDist.get(distanceCode);
			if (cand != null && sumWeights(cand) > 0.0) {
				return new LookupResult(Collections.unmodifiableList(new ArrayList<>(cand)), true);
			}
		}

		throw new Roulette.NoWeight(
				"All age bands have zero mode share for key (type=" + type
						+ ", gender=" + gender
						+ ", purpose=" + purpose
						+ ", ageCode=" + ageCode
						+ ", distanceCode=" + distanceCode + ")");
	}

	private static int toAgeBand(int age) {
		if (age <= 14) {
			return 1;
		} else if (age <= 64) {
			return 2;
		} else if (age <= 74) {
			return 3;
		} else {
			return 4;
		}
	}

	private static int toDistanceCode(double distance) {
		if (distance <= 200) {
			return 2;
		} else if (distance <= 500) {
			return 3;
		} else if (distance <= 1000) {
			return 4;
		} else if (distance <= 1500) {
			return 5;
		} else if (distance <= 2000) {
			return 6;
		} else if (distance <= 3000) {
			return 7;
		} else if (distance <= 4000) {
			return 8;
		} else if (distance <= 5000) {
			return 9;
		} else if (distance <= 10000) {
			return 10;
		} else if (distance <= 15000) {
			return 11;
		} else if (distance <= 20000) {
			return 12;
		} else {
			return 13;
		}
	}

	private static double sumWeights(List<Double> weights) {
		double sum = 0.0;
		for (Double w : weights) {
			sum += w.doubleValue();
		}
		return sum;
	}

	private int load(String filename) {
		data = new HashMap<>();
		int lineNo = 0;
		int dataRows = 0;
		try (BufferedReader br = new BufferedReader(
				new InputStreamReader(Files.newInputStream(Paths.get(filename)), StandardCharsets.UTF_8))) {
			String line = br.readLine();
			lineNo = 1;
			if (line == null) {
				throw new IllegalArgumentException("Empty file: " + filename);
			}

			while ((line = br.readLine()) != null) {
				lineNo++;
				String[] items = line.split(",", -1);
				if (items.length < 20) {
					throw new IllegalArgumentException("Expected at least 20 columns, got " + items.length);
				}
				EPTCity type = EPTCity.getType(Integer.parseInt(items[1].trim()));
				EGender gender = EGender.getType(Integer.parseInt(items[2].trim()));
				if (type == null || gender == null) {
					throw new IllegalArgumentException("Invalid city or gender code");
				}
				int age = Integer.parseInt(items[3].trim());
				int distance = Integer.parseInt(items[4].trim());
				List<EPurpose> purposes = new ArrayList<>();
				switch (Integer.parseInt(items[5].trim())) {
				case 1:
					purposes.add(EPurpose.OFFICE);
					break;
				case 2:
					purposes.add(EPurpose.SCHOOL);
					break;
				case 5:
					purposes.add(EPurpose.SHOPPING);
					purposes.add(EPurpose.EATING);
					purposes.add(EPurpose.HOSPITAL);
					purposes.add(EPurpose.FREE);
					purposes.add(EPurpose.BUSINESS);
					break;
				default:
					throw new IllegalArgumentException("Invalid purpose code: " + items[5]);
				}

				double rail = parseNonNegativeFinite(items[12], "rail");
				double carTotal = parseNonNegativeFinite(items[13], "car_total");
				double bus = parseNonNegativeFinite(items[14], "bus");
				double driver = parseNonNegativeFinite(items[15], "driver");
				double passenger = parseNonNegativeFinite(items[16], "passenger");
				double motorbike = parseNonNegativeFinite(items[17], "motorbike");
				double bicycle = parseNonNegativeFinite(items[18], "bicycle");
				double walk = parseNonNegativeFinite(items[19], "walk");
				double partsSum = bus + driver + passenger + motorbike;
				if (Math.abs(carTotal - partsSum) > 1e-6) {
					throw new IllegalArgumentException(
							"car_total (" + carTotal + ") differs from bus+driver+passenger+motorbike ("
									+ partsSum + ") by more than 1e-6");
				}

				List<Double> probs = new ArrayList<>(7);
				probs.add(walk);
				probs.add(bicycle);
				probs.add(driver);
				probs.add(passenger);
				probs.add(motorbike);
				probs.add(bus);
				probs.add(rail);

				Map<EGender, Map<EPurpose, Map<Integer, Map<Integer, List<Double>>>>> l1 =
						data.containsKey(type) ? data.get(type) : new HashMap<>();
				data.put(type, l1);

				Map<EPurpose, Map<Integer, Map<Integer, List<Double>>>> l2 =
						l1.containsKey(gender) ? l1.get(gender) : new HashMap<>();
				l1.put(gender, l2);

				for (EPurpose e : purposes) {
					Map<Integer, Map<Integer, List<Double>>> l3 =
							l2.containsKey(e) ? l2.get(e) : new HashMap<>();
					l2.put(e, l3);

					Map<Integer, List<Double>> l4 =
							l3.containsKey(age) ? l3.get(age) : new HashMap<>();
					l3.put(age, l4);

					l4.put(distance, probs);
				}
				dataRows++;
			}
			if (dataRows == 0) {
				throw new IllegalArgumentException("Header-only file (0 data rows)");
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + filename + " at line " + lineNo, e);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(
					"Malformed row in " + filename + " at line " + lineNo + ": " + e.getMessage(), e);
		}
		return 1;
	}

	private static double parseNonNegativeFinite(String raw, String name) {
		double v = Double.parseDouble(raw.trim());
		if (!Double.isFinite(v) || v < 0.0) {
			throw new IllegalArgumentException("Invalid " + name + ": " + raw);
		}
		return v;
	}
}
