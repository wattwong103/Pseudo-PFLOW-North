package pseudo.pre;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import pseudo.acs.EducationAccessor;
import pseudo.acs.LaborAccessor;
import pseudo.acs.PopulationAccessor;
import pseudo.acs.PopulationAccessor.PopulationRow;
import pseudo.core.Draw;
import pseudo.core.PersonId;
import pseudo.core.RunFolder;
import pseudo.core.Streams;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import util.PathResolver;
import utils.Roulette;

/**
 * V3.3 population generation step.
 * Produces deterministic, order-independent 64-bit person rows without a day-off draw,
 * and persists {@code facts/population_facts.json} for Part B ({@code PersonFactsGenerator}).
 */
public final class PopulationGenerator {

	private PopulationGenerator() {
	}

	public static final class Result {
		private final Map<String, Integer> personsPerCity;
		private final Map<String, Integer> rowsWithoutHomePoint;

		Result(Map<String, Integer> personsPerCity, Map<String, Integer> rowsWithoutHomePoint) {
			this.personsPerCity = Collections.unmodifiableMap(new TreeMap<>(personsPerCity));
			this.rowsWithoutHomePoint = Collections.unmodifiableMap(new TreeMap<>(rowsWithoutHomePoint));
		}

		public Map<String, Integer> personsPerCity() {
			return personsPerCity;
		}

		public Map<String, Integer> rowsWithoutHomePoint() {
			return rowsWithoutHomePoint;
		}
	}

	public static Map<String, Integer> generate(
			Path householdDir,
			RunFolder run,
			long populationSeed,
			LaborAccessor laborAcs,
			EducationAccessor educationAcs) {
		return generateDetailed(householdDir, run, populationSeed, laborAcs, educationAcs).personsPerCity();
	}

	public static Result generateDetailed(
			Path householdDir,
			RunFolder run,
			long populationSeed,
			LaborAccessor laborAcs,
			EducationAccessor educationAcs) {
		Objects.requireNonNull(householdDir, "householdDir");
		Objects.requireNonNull(run, "run");
		Objects.requireNonNull(laborAcs, "laborAcs");
		Objects.requireNonNull(educationAcs, "educationAcs");

		if (!Files.isDirectory(householdDir)) {
			throw new IllegalArgumentException("Household directory does not exist: " + householdDir);
		}
		List<Path> files;
		try (java.util.stream.Stream<Path> s = Files.list(householdDir)) {
			files = s.filter(Files::isRegularFile)
					.filter(p -> p.getFileName().toString().endsWith(".csv"))
					.sorted(Comparator.comparing(p -> p.getFileName().toString()))
					.collect(Collectors.toList());
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to list household directory " + householdDir, e);
		}
		if (files.isEmpty()) {
			throw new IllegalArgumentException("No household CSV files found in " + householdDir);
		}

		run.claim("population");

		Map<String, List<PopulationRow>> rowsByCity = new TreeMap<>();
		Map<String, Integer> skippedByCity = new TreeMap<>();
		Set<String> seenHouseholdIds = new HashSet<>();
		Set<Long> seenPersonIds = new HashSet<>();

		for (Path file : files) {
			readHouseholdFile(file, populationSeed, laborAcs, educationAcs,
					rowsByCity, skippedByCity, seenHouseholdIds, seenPersonIds);
		}

		Map<String, Integer> counts = new TreeMap<>();
		for (Map.Entry<String, List<PopulationRow>> entry : rowsByCity.entrySet()) {
			String gcode = entry.getKey();
			List<PopulationRow> cityRows = entry.getValue();
			if (cityRows.isEmpty()) {
				throw new IllegalArgumentException("Municipality " + gcode + " produced 0 persons");
			}
			PopulationAccessor.write(run.populationFile(gcode), cityRows);
			counts.put(gcode, cityRows.size());
		}
		PopulationAccessor.writePopulationFacts(run.populationFactsFile(), populationSeed, skippedByCity);
		return new Result(counts, skippedByCity);
	}

	private static void readHouseholdFile(
			Path file,
			long populationSeed,
			LaborAccessor laborAcs,
			EducationAccessor educationAcs,
			Map<String, List<PopulationRow>> rowsByCity,
			Map<String, Integer> skippedByCity,
			Set<String> seenHouseholdIds,
			Set<Long> seenPersonIds) {
		String fileName = file.getFileName().toString();
		int lineNo = 0;
		int dataRows = 0;
		try (BufferedReader br = new BufferedReader(
				new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
			String header = br.readLine();
			lineNo = 1;
			if (header == null) {
				throw new IllegalArgumentException("Empty household file: " + fileName);
			}
			String line;
			while ((line = br.readLine()) != null) {
				lineNo++;
				dataRows++;
				parseHouseholdRow(line, fileName, lineNo, populationSeed,
						laborAcs, educationAcs, rowsByCity, skippedByCity, seenHouseholdIds, seenPersonIds);
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + fileName + " at line " + lineNo, e);
		}
		if (dataRows == 0) {
			throw new IllegalArgumentException(fileName + " has header only (0 household rows)");
		}
	}

	private static void parseHouseholdRow(
			String line,
			String fileName,
			int lineNo,
			long populationSeed,
			LaborAccessor laborAcs,
			EducationAccessor educationAcs,
			Map<String, List<PopulationRow>> rowsByCity,
			Map<String, Integer> skippedByCity,
			Set<String> seenHouseholdIds,
			Set<Long> seenPersonIds) {
		try {
			String[] items = line.split(",", -1);
			if (items.length < 77) {
				throw new IllegalArgumentException(
						"Expected at least 77 columns, got " + items.length);
			}

			int gcodeInt = parseStrictInt(items[2].trim(), "gcode");
			if (gcodeInt < 1 || gcodeInt > 99999) {
				throw new IllegalArgumentException("gcode out of range: " + items[2]);
			}
			String gcode = String.format(Locale.ROOT, "%05d", gcodeInt);
			int pref = Integer.parseInt(gcode.substring(0, 2));

			Map<EGender, List<Double[]>> laborMap = laborAcs.get(gcode);
			if (laborMap == null
					|| laborMap.get(EGender.MALE) == null
					|| laborMap.get(EGender.FEMALE) == null) {
				throw new IllegalArgumentException(
						"Missing labour rate table for municipality " + gcode);
			}
			Map<EGender, Double[]> educationMap = educationAcs.get(pref);
			if (educationMap == null
					|| educationMap.get(EGender.MALE) == null
					|| educationMap.get(EGender.FEMALE) == null) {
				throw new IllegalArgumentException(
						"Missing enrolment rate table for prefecture " + pref + " (municipality " + gcode + ")");
			}

			// Validate household_number and uniqueness BEFORE skipping empty-coordinate rows.
			long householdNumber = parseStrictLong(items[0].trim(), "household_number");
			PersonId.of(gcode, householdNumber, 1);
			String householdId = gcode + "_" + householdNumber;
			if (!seenHouseholdIds.add(householdId)) {
				throw new IllegalArgumentException("Duplicate household_id " + householdId);
			}

			List<PopulationRow> cityRows = rowsByCity.computeIfAbsent(gcode, k -> new ArrayList<>());
			skippedByCity.putIfAbsent(gcode, 0);

			if (items[75].trim().isEmpty()) {
				skippedByCity.merge(gcode, 1, Integer::sum);
				return;
			}
			if (items[76].trim().isEmpty()) {
				throw new IllegalArgumentException("home_lat (column 76) is empty while home_lon is set");
			}
			double homeLon = Double.parseDouble(items[75].trim());
			double homeLat = Double.parseDouble(items[76].trim());
			if (!Double.isFinite(homeLon) || !Double.isFinite(homeLat)) {
				throw new IllegalArgumentException("Non-finite home coordinates: " + items[75] + "," + items[76]);
			}

			String rawFamilyType = items[9].trim();
			if (rawFamilyType.isEmpty()) {
				throw new IllegalArgumentException("family_type (column 9) is empty");
			}
			int familyType = parseStrictInt(rawFamilyType, "family_type");
			if (familyType < 1 || familyType > 16) {
				throw new IllegalArgumentException("family_type must be in 1..16, got " + familyType);
			}

			for (int slot = 1; slot <= 31; slot++) {
				int ageCol = ageColumnForSlot(slot);
				String rawAgeCode = items[ageCol].trim();
				if (rawAgeCode.isEmpty()) {
					continue;
				}
				int ageCode = parseStrictInt(rawAgeCode, "age_class_code(slot=" + slot + ")");
				if (ageCode < 0) {
					continue;
				}

				int genderCode;
				if (slot == 3) {
					genderCode = 1;
				} else if (slot == 4) {
					genderCode = 2;
				} else {
					int genderCol = genderColumnForSlot(slot);
					genderCode = parseStrictInt(items[genderCol].trim(), "gender(slot=" + slot + ")");
					if (genderCode != 1 && genderCode != 2) {
						throw new IllegalArgumentException(
								"gender must be 1 or 2 on slot " + slot + ", got " + genderCode);
					}
				}
				EGender gender = EGender.getType(genderCode);

				long personId = PersonId.of(gcode, householdNumber, slot);
				if (!seenPersonIds.add(personId)) {
					throw new IllegalArgumentException("Duplicate person_id " + personId);
				}

				int ageClass = getAge5(ageCode);
				int age = ageClass + Streams.of(populationSeed, Draw.POP_AGE, personId).nextInt(5);
				ELabor labor = assignLabor(
						personId, age, gender, populationSeed,
						laborMap, educationMap, laborAcs, educationAcs);

				cityRows.add(new PopulationRow(
						personId,
						householdId,
						gcode,
						slot,
						roleForSlot(slot),
						ageClass,
						age,
						genderCode,
						labor.getId(),
						homeLon,
						homeLat,
						familyType));
			}
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(
					fileName + " row " + lineNo + ": " + e.getMessage(), e);
		}
	}

	private static ELabor assignLabor(
			long personId,
			int age,
			EGender gender,
			long populationSeed,
			Map<EGender, List<Double[]>> laborMap,
			Map<EGender, Double[]> educationMap,
			LaborAccessor laborAcs,
			EducationAccessor educationAcs) {
		ELabor assigned = ELabor.UNDEFINED;
		if (age < 3) {
			assigned = ELabor.INFANT;
		} else if (age < 6) {
			assigned = ELabor.PRE_SCHOOL;
		} else if (age < 12) {
			assigned = ELabor.PRIMARY_SCHOOL;
		} else if (age < 15) {
			assigned = ELabor.SECONDARY_SCHOOL;
		} else if (age < 18) {
			assigned = ELabor.HIGH_SCHOOL;
		} else if (age < 22) {
			Double[] prob = educationMap.get(gender);
			double r = Streams.of(populationSeed, Draw.POP_ENROLMENT, personId).nextDouble();
			int choice = Roulette.choice(prob, r);
			assigned = educationAcs.getEducationCode(choice, age);
		}

		if (assigned == ELabor.UNDEFINED) {
			int index = (age - 15) / 5;
			List<Double[]> ages = laborMap.get(gender);
			if (index < 0 || index >= ages.size()) {
				throw new IllegalArgumentException(
						"Labour table has no entry for age " + age + " (index " + index + ")");
			}
			Double[] values = ages.get(index);
			double r = Streams.of(populationSeed, Draw.POP_LABOR, personId).nextDouble();
			int choice = Roulette.choice(values, r);
			assigned = laborAcs.getLabor(choice);
		}
		return assigned;
	}

	static int getAge5(int code) {
		switch (code) {
		case 200: return 0;
		case 201: return 5;
		case 202: return 10;
		case 203: return 15;
		case 204: return 20;
		case 205: return 25;
		case 206: return 30;
		case 207: return 35;
		case 208: return 40;
		case 209: return 45;
		case 210: return 50;
		case 211: return 55;
		case 212: return 60;
		case 213: return 65;
		case 214: return 70;
		case 215: return 75;
		case 216: return 80;
		default: return 85;
		}
	}

	private static String roleForSlot(int slot) {
		if (slot == 1) return "head";
		if (slot == 2) return "spouse";
		if (slot == 3) return "father";
		if (slot == 4) return "mother";
		if (slot <= 13) return "child";
		if (slot <= 22) return "grandchild";
		return "other";
	}

	private static int ageColumnForSlot(int slot) {
		if (slot == 1) return 14;
		if (slot == 2) return 16;
		if (slot == 3) return 18;
		if (slot == 4) return 20;
		if (slot <= 13) return 22 + (slot - 5) * 2;
		if (slot <= 22) return 40 + (slot - 14) * 2;
		return 58 + (slot - 23) * 2;
	}

	private static int genderColumnForSlot(int slot) {
		return ageColumnForSlot(slot) - 1;
	}

	private static int parseStrictInt(String raw, String field) {
		validateSignedDigits(raw, field);
		return Integer.parseInt(raw);
	}

	private static long parseStrictLong(String raw, String field) {
		validateSignedDigits(raw, field);
		return Long.parseLong(raw);
	}

	private static void validateSignedDigits(String raw, String field) {
		if (raw.isEmpty()) {
			throw new IllegalArgumentException(field + " is empty");
		}
		if ("-0".equals(raw)) {
			throw new IllegalArgumentException("Negative zero is invalid for " + field);
		}
		for (int i = 0; i < raw.length(); i++) {
			char c = raw.charAt(i);
			if (i == 0 && c == '-') {
				if (raw.length() == 1) {
					throw new IllegalArgumentException("Invalid integer for " + field + ": " + raw);
				}
				continue;
			}
			if (c < '0' || c > '9') {
				throw new IllegalArgumentException("Invalid integer for " + field + ": " + raw);
			}
		}
	}

	public static void main(String[] args) {
		Properties prop = PersonGenerator.loadConfig(PopulationGenerator.class.getClassLoader());
		RunFolder run = RunFolder.open(prop);

		String rawSeed = prop.getProperty("population.seed");
		if (rawSeed == null || rawSeed.trim().isEmpty()) {
			throw new IllegalStateException("population.seed is not set");
		}
		long seed;
		try {
			seed = Long.parseLong(rawSeed.trim());
		} catch (NumberFormatException e) {
			throw new IllegalStateException("population.seed must be an integer: " + rawSeed, e);
		}

		String rawCensusRoot = prop.getProperty("v33.census.root", prop.getProperty("legacy.stat.root"));
		if (rawCensusRoot == null || rawCensusRoot.trim().isEmpty()) {
			throw new IllegalStateException("legacy.stat.root (or v33.census.root) is not set");
		}
		Path censusRoot = Paths.get(PathResolver.resolve(rawCensusRoot.trim()));
		LaborAccessor laborAcs = new LaborAccessor(censusRoot.resolve("pre_labor_rate.csv").toString());
		EducationAccessor educationAcs = new EducationAccessor(censusRoot.resolve("pre_enrollment_rate.csv").toString());

		Result res = generateDetailed(
				censusRoot.resolve("kajiwara"), run, seed, laborAcs, educationAcs);
		int total = res.personsPerCity().values().stream().mapToInt(Integer::intValue).sum();
		int skipped = res.rowsWithoutHomePoint().values().stream().mapToInt(Integer::intValue).sum();
		System.out.println("PopulationGenerator: wrote " + total + " persons across "
				+ res.personsPerCity().size() + " municipalities (skipped " + skipped
				+ " rows without home point) into " + run.dir());
	}
}
