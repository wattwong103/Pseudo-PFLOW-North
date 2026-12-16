package pseudo.pre;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import jp.ac.ut.csis.pflow.routing4.res.Network;

import org.opengis.referencing.FactoryException;

import pseudo.acs.CensusODAccessor;
import pseudo.acs.DataAccessor;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.acs.PopulationAccessor;
import pseudo.acs.PopulationAccessor.PopulationRow;
import pseudo.acs.SchoolRefAccessor;
import pseudo.core.RunFolder;
import pseudo.pre.AnchorChooser.Anchor;
import pseudo.pre.Sampler.Group;
import pseudo.pre.Sampler.SampleResult;
import pseudo.pre.VehicleFlags.Flags;
import pseudo.pre.VehicleFlags.HouseholdFacts;
import pseudo.res.Country;
import pseudo.res.ELabor;
import util.PathResolver;
import utils.ConfigLoader;

/**
 * V3.3 person-facts step (design 5.1, 5.3, 6.3 C1).
 * Samples simulated persons per (municipality, labor), draws vehicle flags and household counts
 * across the full population, fixes per-person work/school anchors, and writes
 * {@code tables/households}, {@code tables/persons}, and {@code facts/person_facts.json}.
 */
public final class PersonFactsGenerator {

	private PersonFactsGenerator() {
	}

	public static final class ReferenceData {
		private final Country country;
		private final CensusODAccessor odAcs;
		private final Path inputDir;
		private final SchoolRefAccessor fixedSchoolRef;
		private final Map<String, SchoolRefAccessor> schoolRefByPref = new HashMap<>();

		public ReferenceData(
				Country country,
				CensusODAccessor odAcs,
				Path inputDir) {
			this.country = Objects.requireNonNull(country, "country");
			this.odAcs = Objects.requireNonNull(odAcs, "odAcs");
			this.inputDir = Objects.requireNonNull(inputDir, "inputDir");
			this.fixedSchoolRef = null;
		}

		public ReferenceData(
				Country country,
				CensusODAccessor odAcs,
				SchoolRefAccessor fixedSchoolRef) {
			this.country = Objects.requireNonNull(country, "country");
			this.odAcs = Objects.requireNonNull(odAcs, "odAcs");
			this.inputDir = null;
			this.fixedSchoolRef = Objects.requireNonNull(fixedSchoolRef, "fixedSchoolRef");
		}

		public Country country() { return country; }
		public CensusODAccessor odAccessor() { return odAcs; }

		public SchoolRefAccessor schoolRefForPrefecture(String twoDigitPref) {
			if (fixedSchoolRef != null) {
				return fixedSchoolRef;
			}
			SchoolRefAccessor cached = schoolRefByPref.get(twoDigitPref);
			if (cached != null) {
				return cached;
			}
			SchoolRefAccessor loaded = new SchoolRefAccessor();
			Path schoolDir = inputDir.resolve("school");
			loaded.load(schoolDir.resolve("primary_" + twoDigitPref + ".csv").toString(), ELabor.PRIMARY_SCHOOL);
			loaded.load(schoolDir.resolve("secondary_" + twoDigitPref + ".csv").toString(), ELabor.SECONDARY_SCHOOL);
			schoolRefByPref.put(twoDigitPref, loaded);
			return loaded;
		}
	}

	public static final class Result {
		private final long populationSeed;
		private final double samplingFraction;
		private final List<Group> population;
		private final Map<String, Map<String, Integer>> anchors;
		private final Map<String, Integer> schoolsBeyondSearchLimit;
		private final List<Integer> bicycleRateMissing;
		private final Map<String, Integer> rowsWithoutHomePoint;

		Result(
				long populationSeed,
				double samplingFraction,
				List<Group> population,
				Map<String, Map<String, Integer>> anchors,
				Map<String, Integer> schoolsBeyondSearchLimit,
				List<Integer> bicycleRateMissing,
				Map<String, Integer> rowsWithoutHomePoint) {
			this.populationSeed = populationSeed;
			this.samplingFraction = samplingFraction;
			this.population = Collections.unmodifiableList(new ArrayList<>(population));
			Map<String, Map<String, Integer>> anchorsCopy = new TreeMap<>();
			for (Map.Entry<String, Map<String, Integer>> e : anchors.entrySet()) {
				anchorsCopy.put(e.getKey(), Collections.unmodifiableMap(new TreeMap<>(e.getValue())));
			}
			this.anchors = Collections.unmodifiableMap(anchorsCopy);
			this.schoolsBeyondSearchLimit = Collections.unmodifiableMap(new TreeMap<>(schoolsBeyondSearchLimit));
			this.bicycleRateMissing = Collections.unmodifiableList(new ArrayList<>(bicycleRateMissing));
			this.rowsWithoutHomePoint = Collections.unmodifiableMap(new TreeMap<>(rowsWithoutHomePoint));
		}

		public long populationSeed() { return populationSeed; }
		public double samplingFraction() { return samplingFraction; }
		public List<Group> population() { return population; }
		public Map<String, Map<String, Integer>> anchors() { return anchors; }
		public Map<String, Integer> schoolsBeyondSearchLimit() { return schoolsBeyondSearchLimit; }
		public List<Integer> bicycleRateMissing() { return bicycleRateMissing; }
		public Map<String, Integer> rowsWithoutHomePoint() { return rowsWithoutHomePoint; }
	}

	public static boolean parseSplitSharedMeshes(Properties prop) {
		Objects.requireNonNull(prop, "prop");
		String raw = prop.getProperty("ecensus.split.shared.meshes");
		if (raw == null || raw.trim().isEmpty()) {
			return false;
		}
		String trimmed = raw.trim();
		if ("true".equals(trimmed)) {
			return true;
		}
		if ("false".equals(trimmed)) {
			return false;
		}
		throw new IllegalArgumentException(
				"ecensus.split.shared.meshes must be 'true' or 'false', got: " + raw);
	}

	public static ReferenceData loadReferenceData(Path inputDir) throws FactoryException {
		return loadReferenceData(inputDir, false);
	}

	public static ReferenceData loadReferenceData(Path inputDir, boolean splitSharedMeshEconomics) throws FactoryException {
		Objects.requireNonNull(inputDir, "inputDir");
		if (!Files.isDirectory(inputDir)) {
			throw new IllegalArgumentException("inputDir does not exist: " + inputDir);
		}
		Country country = new Country();
		Network station = DataAccessor.loadLocationData(inputDir.resolve("base_station.csv").toString());
		country.setStation(station);

		DataAccessor.loadCityData(inputDir.resolve("city_boundary.csv").toString(), country);
		CensusODAccessor odAcs = new CensusODAccessor(inputDir.resolve("city_census_od.csv").toString(), country);

		DataAccessor.loadHospitalData(inputDir.resolve("city_hospital.csv").toString(), country);
		DataAccessor.loadRestaurantData(inputDir.resolve("city_restaurant.csv").toString(), country);
		DataAccessor.loadRetailData(inputDir.resolve("city_retail.csv").toString(), country);
		DataAccessor.loadPreSchoolData(inputDir.resolve("city_pre_school.csv").toString(), country);
		DataAccessor.loadSchoolData(inputDir.resolve("city_school.csv").toString(), country);
		String ecensusPath = inputDir.resolve("mesh_ecensus.csv").toString();
		String tatemonoPath = inputDir.resolve("city_tatemono.csv").toString();
		DataAccessor.loadEconomicCensus(ecensusPath, country);
		DataAccessor.loadZenrinTatemono(tatemonoPath, country, 1);
		if (splitSharedMeshEconomics) {
			DataAccessor.apportionSharedMeshEconomics(ecensusPath, tatemonoPath, country, 1);
		}

		return new ReferenceData(country, odAcs, inputDir);
	}

	public static Result generate(
			RunFolder run,
			Properties prop,
			long populationSeed,
			double samplingFraction,
			ReferenceData ref) {
		Objects.requireNonNull(run, "run");
		Objects.requireNonNull(prop, "prop");
		Objects.requireNonNull(ref, "ref");
		if (!Double.isFinite(samplingFraction) || !(samplingFraction > 0.0 && samplingFraction <= 1.0)) {
			throw new IllegalArgumentException(
					"sampling.fraction must be in (0.0, 1.0], got " + samplingFraction);
		}

		// Refuse a second start immediately; validate population inputs before creating the marker on a fresh run.
		if (Files.exists(run.dir().resolve(".person_facts.started"))) {
			run.claim("person_facts");
		}

		List<Path> popFiles = run.listPopulationFiles();
		if (popFiles.isEmpty()) {
			throw new IllegalStateException("No population files found in " + run.dir());
		}

		Path popFactsFile = run.populationFactsFile();
		if (!Files.isRegularFile(popFactsFile)) {
			throw new IllegalStateException("Missing required population facts file: " + popFactsFile);
		}
		verifyPersistedPopulationSeed(popFactsFile, populationSeed);
		Map<String, Integer> persistedSkipped = PopulationAccessor.readRowsWithoutHomePoint(popFactsFile);
		for (Path popFile : popFiles) {
			String gcode = populationGcode(popFile);
			if (!persistedSkipped.containsKey(gcode)) {
				throw new IllegalStateException(
						"Missing rows_without_home_point entry for municipality " + gcode + " in " + popFactsFile);
			}
		}

		run.claim("person_facts");

		List<Group> allGroups = new ArrayList<>();
		Map<String, Map<String, Integer>> anchorsByCity = new TreeMap<>();
		Map<String, Integer> schoolsBeyondByCity = new TreeMap<>();
		Set<Integer> missingBikePrefs = new TreeSet<>();
		Map<String, Integer> rowsWithoutHome = new TreeMap<>(persistedSkipped);

		for (Path popFile : popFiles) {
			String gcode = populationGcode(popFile);
			String pref = gcode.substring(0, 2);

			List<PopulationRow> cityRows = PopulationAccessor.read(popFile);
			if (cityRows.isEmpty()) {
				throw new IllegalArgumentException("Empty population file: " + popFile);
			}

			Map<String, PopulationRow> hhTemplates = new HashMap<>();
			for (PopulationRow r : cityRows) {
				if (!gcode.equals(r.gcode)) {
					throw new IllegalArgumentException(
							"Row gcode " + r.gcode + " does not match file city " + gcode + " in " + popFile);
				}
				PopulationRow existing = hhTemplates.putIfAbsent(r.householdId, r);
				if (existing != null && (Double.compare(existing.homeLon, r.homeLon) != 0
						|| Double.compare(existing.homeLat, r.homeLat) != 0
						|| existing.familyType != r.familyType)) {
					throw new IllegalArgumentException(
							"Inconsistent household attributes for " + r.householdId + " in " + popFile);
				}
			}

			SampleResult sample = Sampler.sample(cityRows, samplingFraction, populationSeed);
			allGroups.addAll(sample.groups());

			Map<Long, Flags> flags = VehicleFlags.draw(cityRows, prop, populationSeed, missingBikePrefs);
			Map<String, HouseholdFacts> hhFacts = VehicleFlags.householdFacts(cityRows, flags);

			SchoolRefAccessor schRef = ref.schoolRefForPrefecture(pref);
			AnchorChooser chooser = new AnchorChooser(
					ref.country(), ref.odAccessor(), schRef, prop);

			Map<String, Integer> cityAnchorReasons = new TreeMap<>();
			int beyondCount = 0;
			Set<String> keptHouseholdIds = new TreeSet<>(PersonsTableAccessor::compareCodePoints);
			List<PersonRow> personRows = new ArrayList<>(sample.kept().size());

			for (PopulationRow p : sample.kept()) {
				keptHouseholdIds.add(p.householdId);
				Flags pf = flags.get(p.personId);
				Anchor anchor = chooser.choose(p, populationSeed);
				if (anchor.reason() != null) {
					cityAnchorReasons.merge(anchor.reason(), 1, Integer::sum);
				}
				if (anchor.beyondSearchLimit()) {
					beyondCount++;
				}
				Double aLon = anchor.point() != null ? anchor.point().getLon() : null;
				Double aLat = anchor.point() != null ? anchor.point().getLat() : null;
				double w = sample.weight().get(p.personId);
				personRows.add(new PersonRow(
						p.personId,
						p.householdId,
						p.gcode,
						p.age,
						p.gender,
						p.ageClass,
						p.role,
						p.labor,
						pf.carAccessInt(),
						pf.bicycleInt(),
						anchor.type(),
						aLon,
						aLat,
						anchor.gcode(),
						w));
			}

			List<HouseholdRow> householdRows = new ArrayList<>(keptHouseholdIds.size());
			for (String hid : keptHouseholdIds) {
				PopulationRow tpl = hhTemplates.get(hid);
				HouseholdFacts hf = hhFacts.get(hid);
				householdRows.add(new HouseholdRow(
						hid,
						gcode,
						tpl.homeLon,
						tpl.homeLat,
						tpl.familyType,
						hf.members(),
						hf.carMembers()));
			}

			PersonsTableAccessor.writeHouseholds(run.householdsFile(gcode), householdRows);
			PersonsTableAccessor.writePersons(run.personsFile(gcode), personRows);

			anchorsByCity.put(gcode, cityAnchorReasons);
			schoolsBeyondByCity.put(gcode, beyondCount);
		}

		allGroups.sort(Comparator.comparing(Group::gcode).thenComparingInt(Group::labor));
		List<Integer> missingBikeList = new ArrayList<>(missingBikePrefs);
		Result result = new Result(
				populationSeed,
				samplingFraction,
				allGroups,
				anchorsByCity,
				schoolsBeyondByCity,
				missingBikeList,
				rowsWithoutHome);
		writePersonFacts(run.personFactsFile(), result);
		return result;
	}

	private static String populationGcode(Path popFile) {
		String fileName = popFile.getFileName().toString();
		return fileName.substring("population_".length(), fileName.length() - ".csv".length());
	}

	static void writePersonFacts(Path path, Result res) {
		StringBuilder sb = new StringBuilder(1024);
		sb.append("{\n");

		// 1. anchors (sorted keys)
		sb.append("  \"anchors\": {");
		int cityIdx = 0;
		for (Map.Entry<String, Map<String, Integer>> cityEntry : res.anchors().entrySet()) {
			if (cityIdx++ > 0) {
				sb.append(',');
			}
			sb.append("\n    \"").append(jsonEscape(cityEntry.getKey())).append("\": {");
			Map<String, Integer> reasons = cityEntry.getValue();
			int rIdx = 0;
			for (Map.Entry<String, Integer> rEntry : reasons.entrySet()) {
				if (rIdx++ > 0) {
					sb.append(',');
				}
				sb.append("\n      \"").append(jsonEscape(rEntry.getKey())).append("\": ")
						.append(rEntry.getValue());
			}
			if (!reasons.isEmpty()) {
				sb.append("\n    ");
			}
			sb.append('}');
		}
		if (!res.anchors().isEmpty()) {
			sb.append("\n  ");
		}
		sb.append("},\n");

		// 2. bicycle_rate_missing
		sb.append("  \"bicycle_rate_missing\": [");
		for (int i = 0; i < res.bicycleRateMissing().size(); i++) {
			if (i > 0) {
				sb.append(", ");
			}
			sb.append(res.bicycleRateMissing().get(i));
		}
		sb.append("],\n");

		// 3. count_unit
		sb.append("  \"count_unit\": \"kept_persons_unweighted\",\n");

		// 4. population
		sb.append("  \"population\": [");
		List<Group> groups = res.population();
		for (int i = 0; i < groups.size(); i++) {
			Group g = groups.get(i);
			if (i > 0) {
				sb.append(',');
			}
			sb.append("\n    {\n")
					.append("      \"gcode\": \"").append(jsonEscape(g.gcode())).append("\",\n")
					.append("      \"kept\": ").append(g.kept()).append(",\n")
					.append("      \"labor\": ").append(g.labor()).append(",\n")
					.append("      \"population\": ").append(g.population()).append(",\n")
					.append("      \"simulated\": ").append(g.simulated()).append("\n")
					.append("    }");
		}
		if (!groups.isEmpty()) {
			sb.append("\n  ");
		}
		sb.append("],\n");

		// 4. population_seed
		sb.append("  \"population_seed\": ").append(res.populationSeed()).append(",\n");

		// 5. rows_without_home_point
		sb.append("  \"rows_without_home_point\": ");
		appendStringIntMap(sb, res.rowsWithoutHomePoint(), "  ");
		sb.append(",\n");

		// 6. sampling_fraction
		sb.append("  \"sampling_fraction\": ").append(Double.toString(res.samplingFraction())).append(",\n");

		// 7. schools_beyond_search_limit
		sb.append("  \"schools_beyond_search_limit\": ");
		appendStringIntMap(sb, res.schoolsBeyondSearchLimit(), "  ");
		sb.append("\n}\n");

		try {
			Path parent = path.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Files.writeString(
					path, sb.toString(), StandardCharsets.UTF_8,
					StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to write person_facts.json to " + path, e);
		}
	}

	private static void verifyPersistedPopulationSeed(Path popFactsFile, long expectedSeed) {
		try {
			String text = Files.readString(popFactsFile, StandardCharsets.UTF_8);
			java.util.regex.Matcher m = java.util.regex.Pattern
					.compile("\"population_seed\"\\s*:\\s*(-?\\d+)")
					.matcher(text);
			if (!m.find()) {
				throw new IllegalArgumentException("Missing population_seed in " + popFactsFile);
			}
			long recordedSeed = Long.parseLong(m.group(1));
			if (recordedSeed != expectedSeed) {
				throw new IllegalStateException("population.seed (" + expectedSeed
						+ ") does not match population_facts.json (" + recordedSeed + ") in " + popFactsFile);
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + popFactsFile, e);
		}
	}

	private static void appendStringIntMap(StringBuilder sb, Map<String, Integer> map, String indent) {
		sb.append('{');
		int idx = 0;
		for (Map.Entry<String, Integer> e : map.entrySet()) {
			if (idx++ > 0) {
				sb.append(',');
			}
			sb.append('\n').append(indent).append("  \"")
					.append(jsonEscape(e.getKey())).append("\": ").append(e.getValue());
		}
		if (!map.isEmpty()) {
			sb.append('\n').append(indent);
		}
		sb.append('}');
	}

	private static String jsonEscape(String s) {
		StringBuilder out = new StringBuilder(s.length());
		for (int i = 0; i < s.length(); i++) {
			char ch = s.charAt(i);
			switch (ch) {
			case '"': out.append("\\\""); break;
			case '\\': out.append("\\\\"); break;
			case '\b': out.append("\\b"); break;
			case '\f': out.append("\\f"); break;
			case '\n': out.append("\\n"); break;
			case '\r': out.append("\\r"); break;
			case '\t': out.append("\\t"); break;
			default:
				if (ch < 0x20) {
					out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) ch));
				} else {
					out.append(ch);
				}
			}
		}
		return out.toString();
	}

	public static void main(String[] args) throws FactoryException {
		int prefArg = (args != null && args.length >= 1) ? Integer.parseInt(args[0]) : -1;
		Properties prop = ConfigLoader.load(PersonFactsGenerator.class, prefArg);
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

		String rawFraction = prop.getProperty("sampling.fraction");
		if (rawFraction == null || rawFraction.trim().isEmpty()) {
			throw new IllegalStateException("sampling.fraction is not set");
		}
		double fraction;
		try {
			fraction = Double.parseDouble(rawFraction.trim());
		} catch (NumberFormatException e) {
			throw new IllegalStateException("sampling.fraction must be a number: " + rawFraction, e);
		}

		String rawInputDir = prop.getProperty("inputDir");
		if (rawInputDir == null || rawInputDir.trim().isEmpty()) {
			throw new IllegalStateException("inputDir is not set");
		}
		Path inputDir = Paths.get(PathResolver.resolve(rawInputDir.trim()));
		ReferenceData ref = loadReferenceData(inputDir, parseSplitSharedMeshes(prop));

		Result res = generate(run, prop, seed, fraction, ref);
		int keptTotal = res.population().stream().mapToInt(Group::kept).sum();
		System.out.println("PersonFactsGenerator: wrote " + keptTotal + " kept persons across "
				+ res.anchors().size() + " municipalities into " + run.dir());
	}
}
