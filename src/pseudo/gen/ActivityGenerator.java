package pseudo.gen;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.TreeMap;

import org.opengis.referencing.FactoryException;

import pseudo.acs.ActivityHandoffAccessor;
import pseudo.acs.ActivityHandoffAccessor.ActivityRow;
import pseudo.acs.ActivityHandoffAccessor.PersonDayInput;
import pseudo.acs.HolydayAccessor;
import pseudo.acs.MNLParamAccessor;
import pseudo.acs.MkChainAccessor;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.acs.SchoolRefAccessor;
import pseudo.core.Draw;
import pseudo.core.FailureCounts;
import pseudo.core.RunFolder;
import pseudo.core.Streams;
import pseudo.gen.AbstractActivityGenerator.V33PersonInput;
import pseudo.pre.PersonFactsGenerator;
import pseudo.pre.PersonFactsGenerator.ReferenceData;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EMarkov;
import util.PathResolver;
import utils.ConfigLoader;

/**
 * V3.3 mainline activity generator.
 * Reads kept persons and household coordinates from {@code tables/persons} and {@code tables/households},
 * draws each worker's daily working status from {@code Streams.of(runNumber, DAY_OFF, personId)},
 * generates daily activity chains using {@code Streams.of(runNumber, ACTIVITY, personId)},
 * and writes {@code activities_<gcode>.csv}, {@code daysin_<gcode>.csv}, and {@code activity_counts.json}.
 */
public class ActivityGenerator {

	public static final class GeneratedActivity {
		private final int seq;
		private final long transitionS;
		private final int purpose;
		private final double lon;
		private final double lat;
		private final String placeKind;
		private final int placeFallback;

		public GeneratedActivity(
				int seq,
				long transitionS,
				int purpose,
				double lon,
				double lat,
				String placeKind,
				int placeFallback) {
			this.seq = seq;
			this.transitionS = transitionS;
			this.purpose = purpose;
			this.lon = lon;
			this.lat = lat;
			this.placeKind = placeKind;
			this.placeFallback = placeFallback;
		}

		public int seq() { return seq; }
		public long transitionS() { return transitionS; }
		public int purpose() { return purpose; }
		public double lon() { return lon; }
		public double lat() { return lat; }
		public String placeKind() { return placeKind; }
		public int placeFallback() { return placeFallback; }
	}

	public static final class PersonDayPlan {
		private final long personId;
		private final int laborToday;
		private final int droppedActivities;
		private final List<GeneratedActivity> activities;

		public PersonDayPlan(
				long personId,
				int laborToday,
				int droppedActivities,
				List<GeneratedActivity> activities) {
			this.personId = personId;
			this.laborToday = laborToday;
			this.droppedActivities = droppedActivities;
			this.activities = Collections.unmodifiableList(new ArrayList<>(activities));
		}

		public long personId() { return personId; }
		public int laborToday() { return laborToday; }
		public int droppedActivities() { return droppedActivities; }
		public List<GeneratedActivity> activities() { return activities; }
	}

	public static final class RunResult {
		private final long runNumber;
		private final Map<String, List<PersonDayPlan>> plansByCity;
		private final FailureCounts failureCounts;

		RunResult(
				long runNumber,
				Map<String, List<PersonDayPlan>> plansByCity,
				FailureCounts failureCounts) {
			this.runNumber = runNumber;
			Map<String, List<PersonDayPlan>> copy = new TreeMap<>();
			for (Map.Entry<String, List<PersonDayPlan>> e : plansByCity.entrySet()) {
				copy.put(e.getKey(), Collections.unmodifiableList(new ArrayList<>(e.getValue())));
			}
			this.plansByCity = Collections.unmodifiableMap(copy);
			this.failureCounts = Objects.requireNonNull(failureCounts, "failureCounts");
		}

		public long runNumber() { return runNumber; }
		public Map<String, List<PersonDayPlan>> plansByCity() { return plansByCity; }
		public FailureCounts failureCounts() { return failureCounts; }
	}

	public static int drawLaborToday(PersonRow person, HolydayAccessor holydayAcs, long runNumber) {
		Objects.requireNonNull(person, "person");
		if (person.labor != ELabor.WORKER.getId()) {
			return person.labor;
		}
		Objects.requireNonNull(holydayAcs, "holydayAcs");
		int pref = Integer.parseInt(person.gcode.substring(0, 2));
		EGender gender = EGender.getType(person.gender);
		if (gender == null) {
			throw new IllegalArgumentException("Invalid gender code: " + person.gender);
		}
		Map<EGender, List<Double>> byGender = holydayAcs.get(pref);
		if (byGender == null || byGender.get(gender) == null) {
			throw new IllegalArgumentException(
					"Missing holiday rate table for prefecture " + pref + " gender " + gender);
		}
		List<Double> probsHoliday = byGender.get(gender);
		int index = Math.min(12, (person.age - 15) / 5);
		if (index < 0 || index >= probsHoliday.size()) {
			throw new IllegalArgumentException(
					"Holiday rate index out of range for age " + person.age + ": " + index);
		}
		double probHoliday = probsHoliday.get(index);
		double r = Streams.of(runNumber, Draw.DAY_OFF, person.personId).nextDouble();
		return (probHoliday <= r) ? ELabor.NO_LABOR.getId() : ELabor.WORKER.getId();
	}

	private static List<Path> validateTargetPersonsFiles(RunFolder run, int prefFilter) {
		List<Path> allPersonsFiles = run.listPersonsFiles();
		if (allPersonsFiles.isEmpty()) {
			throw new IllegalStateException("No persons files found in " + run.dir());
		}
		List<Path> targetFiles = new ArrayList<>();
		for (Path pf : allPersonsFiles) {
			String gcode = extractGcode(pf);
			int pref = Integer.parseInt(gcode.substring(0, 2));
			if (prefFilter <= 0 || pref == prefFilter) {
				targetFiles.add(pf);
			}
		}
		if (targetFiles.isEmpty()) {
			throw new IllegalStateException(
					"No persons files found for prefecture " + prefFilter + " in " + run.dir());
		}
		return targetFiles;
	}

	private static void preflightValidate(RunFolder run, Properties prop, long runNumber, int prefFilter) {
		if (runNumber < 0L) {
			throw new IllegalArgumentException("run.number must be >= 0, got " + runNumber);
		}
		if (Files.exists(run.dir().resolve(".activities_" + runNumber + ".started"))) {
			run.claimActivities(runNumber);
		}
		MkChainAccessor.parseTimeInterval(prop);
		AbstractActivityGenerator.parseMinDistance(prop);
		validateTargetPersonsFiles(run, prefFilter);
	}

	public static RunResult generate(
			RunFolder run,
			Properties prop,
			long runNumber,
			HolydayAccessor holydayAcs) throws FactoryException {
		Objects.requireNonNull(run, "run");
		Objects.requireNonNull(prop, "prop");
		preflightValidate(run, prop, runNumber, -1);
		Path inputDir = resolveInputDir(prop);
		ReferenceData ref = PersonFactsGenerator.loadReferenceData(
				inputDir, PersonFactsGenerator.parseSplitSharedMeshes(prop));
		return generate(run, prop, runNumber, holydayAcs, ref, inputDir, -1);
	}

	public static RunResult generate(
			RunFolder run,
			Properties prop,
			long runNumber,
			HolydayAccessor holydayAcs,
			ReferenceData ref,
			Path inputDir,
			int prefFilter) {
		Objects.requireNonNull(run, "run");
		Objects.requireNonNull(prop, "prop");
		Objects.requireNonNull(holydayAcs, "holydayAcs");
		Objects.requireNonNull(ref, "ref");
		Objects.requireNonNull(inputDir, "inputDir");
		preflightValidate(run, prop, runNumber, prefFilter);
		List<Path> targetFiles = validateTargetPersonsFiles(run, prefFilter);

		run.claimActivities(runNumber);

		Properties runProp = new Properties();
		for (String name : prop.stringPropertyNames()) {
			runProp.setProperty(name, prop.getProperty(name));
		}
		runProp.setProperty("run.number", Long.toString(runNumber));

		MNLParamAccessor mnlCommuter = new MNLParamAccessor();
		mnlCommuter.add(inputDir.resolve("mnl").resolve("labor_params.csv").toString(), ELabor.WORKER);

		MNLParamAccessor mnlNonCommuter = new MNLParamAccessor();
		mnlNonCommuter.add(inputDir.resolve("mnl").resolve("nolabor_params.csv").toString(), ELabor.NO_LABOR);

		MNLParamAccessor mnlStudent = new MNLParamAccessor();
		String mnlFile1 = inputDir.resolve("mnl").resolve("student1_params.csv").toString();
		mnlStudent.add(mnlFile1, ELabor.PRE_SCHOOL);
		mnlStudent.add(mnlFile1, ELabor.PRIMARY_SCHOOL);
		mnlStudent.add(mnlFile1, ELabor.SECONDARY_SCHOOL);
		String mnlFile2 = inputDir.resolve("mnl").resolve("student2_params.csv").toString();
		mnlStudent.add(mnlFile2, ELabor.HIGH_SCHOOL);
		mnlStudent.add(mnlFile2, ELabor.JUNIOR_COLLEGE);
		mnlStudent.add(mnlFile2, ELabor.COLLEGE);

		// Group sorted persons files by prefecture while preserving deterministic gcode order.
		Map<Integer, List<Path>> filesByPref = new LinkedHashMap<>();
		for (Path pf : targetFiles) {
			String gcode = extractGcode(pf);
			int pref = Integer.parseInt(gcode.substring(0, 2));
			filesByPref.computeIfAbsent(pref, k -> new ArrayList<>()).add(pf);
		}

		Map<String, List<PersonDayPlan>> plansByCity = new TreeMap<>();
		FailureCounts failureCounts = new FailureCounts();

		for (Map.Entry<Integer, List<Path>> prefEntry : filesByPref.entrySet()) {
			int prefInt = prefEntry.getKey();
			String prefKey = "pref." + prefInt;
			String prefRelPath = runProp.getProperty(prefKey);
			if (prefRelPath == null || prefRelPath.trim().isEmpty()) {
				throw new IllegalStateException("Missing config key: " + prefKey);
			}
			String relPrefix = prefRelPath.trim();
			boolean student1HighSchool = student1IncludesHighSchool(runProp, relPrefix);
			String twoDigitPref = String.format(java.util.Locale.ROOT, "%02d", prefInt);

			Map<EMarkov, Map<EGender, MkChainAccessor>> mrkCommuter = loadCommuterMarkov(inputDir, relPrefix, runProp);
			Map<EMarkov, Map<EGender, MkChainAccessor>> mrkNonCommuter = loadNonCommuterMarkov(inputDir, relPrefix, runProp);
			Map<EMarkov, Map<EGender, MkChainAccessor>> mrkStudent = loadStudentMarkov(inputDir, relPrefix, runProp);
			SchoolRefAccessor schRef = ref.schoolRefForPrefecture(twoDigitPref);

			CommuterActivityGenerator commuter = new CommuterActivityGenerator(
					ref.country(), mrkCommuter, mnlCommuter, ref.odAccessor(), runProp);
			NonCommuterActivityGenerator nonCommuter = new NonCommuterActivityGenerator(
					ref.country(), mrkNonCommuter, mnlNonCommuter, runProp);
			StudentActivityGenerator student = new StudentActivityGenerator(
					ref.country(), mrkStudent, mnlStudent, ref.odAccessor(), schRef, runProp, student1HighSchool);

			for (Path personsFile : prefEntry.getValue()) {
				String gcode = extractGcode(personsFile);
				failureCounts.ensureCity(gcode);

				Map<String, HouseholdRow> households = PersonsTableAccessor.readHouseholds(
						run.householdsFile(gcode));
				List<PersonRow> persons = PersonsTableAccessor.readPersons(personsFile);

				List<V33PersonInput> workerInputs = new ArrayList<>();
				List<V33PersonInput> nolaborInputs = new ArrayList<>();
				List<V33PersonInput> studentInputs = new ArrayList<>();

				for (PersonRow pr : persons) {
					HouseholdRow hhRow = households.get(pr.householdId);
					if (hhRow == null) {
						throw new IllegalArgumentException(
								"Missing household " + pr.householdId + " for person " + pr.personId);
					}
					if (EGender.getType(pr.gender) == null) {
						throw new IllegalArgumentException("Invalid gender: " + pr.gender);
					}

					int laborToday = drawLaborToday(pr, holydayAcs, runNumber);
					ELabor effectiveLabor = ELabor.getType(laborToday);
					if (effectiveLabor == null) {
						throw new IllegalArgumentException("Unsupported labor_today: " + laborToday);
					}

					V33PersonInput input = new V33PersonInput(pr, hhRow, laborToday);
					if (effectiveLabor == ELabor.WORKER) {
						workerInputs.add(input);
					} else if (effectiveLabor == ELabor.NO_LABOR) {
						nolaborInputs.add(input);
					} else if (isStudentLabor(effectiveLabor)) {
						studentInputs.add(input);
					} else {
						throw new IllegalArgumentException(
								"Unsimulated labor code in persons table: " + pr.labor);
					}
				}

				List<PersonDayPlan> cityPlans = new ArrayList<>(persons.size());
				cityPlans.addAll(commuter.assignV33(workerInputs, failureCounts));
				cityPlans.addAll(nonCommuter.assignV33(nolaborInputs, failureCounts));
				cityPlans.addAll(student.assignV33(studentInputs, failureCounts));
				cityPlans.sort(Comparator.comparingLong(PersonDayPlan::personId));

				List<PersonDayInput> handoffRows = toHandoffInputs(cityPlans);
				ActivityHandoffAccessor.write(
						run.activitiesFile(runNumber, gcode),
						run.daysInFile(runNumber, gcode),
						handoffRows);

				plansByCity.put(gcode, cityPlans);
			}
		}

		writeActivityCounts(run.activityCountsFile(runNumber), failureCounts);
		return new RunResult(runNumber, plansByCity, failureCounts);
	}

	private static List<PersonDayInput> toHandoffInputs(List<PersonDayPlan> plans) {
		List<PersonDayInput> out = new ArrayList<>(plans.size());
		for (PersonDayPlan plan : plans) {
			List<ActivityRow> rows = new ArrayList<>(plan.activities().size());
			for (GeneratedActivity a : plan.activities()) {
				rows.add(new ActivityRow(
						plan.personId(),
						a.seq(),
						a.transitionS(),
						a.purpose(),
						a.lon(),
						a.lat(),
						a.placeKind(),
						a.placeFallback()));
			}
			out.add(new PersonDayInput(
					plan.personId(),
					plan.laborToday(),
					plan.droppedActivities(),
					rows));
		}
		return out;
	}

	private static void writeActivityCounts(Path path, FailureCounts counts) {
		try {
			Path parent = path.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Files.writeString(
					path,
					counts.toJson(),
					StandardCharsets.UTF_8,
					StandardOpenOption.CREATE_NEW,
					StandardOpenOption.WRITE);
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to write activity_counts.json to " + path, e);
		}
	}

	private static boolean isStudentLabor(ELabor labor) {
		return labor == ELabor.PRE_SCHOOL
				|| labor == ELabor.PRIMARY_SCHOOL
				|| labor == ELabor.SECONDARY_SCHOOL
				|| labor == ELabor.HIGH_SCHOOL
				|| labor == ELabor.JUNIOR_COLLEGE
				|| labor == ELabor.COLLEGE;
	}

	private static Map<EMarkov, Map<EGender, MkChainAccessor>> loadCommuterMarkov(
			Path inputDir, String relPrefix, Properties prop) {
		Map<EMarkov, Map<EGender, MkChainAccessor>> mrkMap = new HashMap<>();
		Map<EGender, MkChainAccessor> map = new HashMap<>();
		map.put(EGender.MALE, new MkChainAccessor(
				inputDir.resolve(relPrefix + "_trip_labor_male_prob.csv").toString(), prop));
		map.put(EGender.FEMALE, new MkChainAccessor(
				inputDir.resolve(relPrefix + "_trip_labor_female_prob.csv").toString(), prop));
		mrkMap.put(EMarkov.LABOR, map);
		return mrkMap;
	}

	private static Map<EMarkov, Map<EGender, MkChainAccessor>> loadNonCommuterMarkov(
			Path inputDir, String relPrefix, Properties prop) {
		Map<EMarkov, Map<EGender, MkChainAccessor>> mrkMap = new HashMap<>();
		Map<EGender, MkChainAccessor> junior = new HashMap<>();
		junior.put(EGender.MALE, new MkChainAccessor(
				inputDir.resolve(relPrefix + "_trip_nolabor_male_prob.csv").toString(), prop));
		junior.put(EGender.FEMALE, new MkChainAccessor(
				inputDir.resolve(relPrefix + "_trip_nolabor_female_prob.csv").toString(), prop));
		mrkMap.put(EMarkov.NOLABOR_JUNIOR, junior);

		Map<EGender, MkChainAccessor> senior = new HashMap<>();
		senior.put(EGender.MALE, new MkChainAccessor(
				inputDir.resolve(relPrefix + "_trip_nolabor_male_senior_prob.csv").toString(), prop));
		senior.put(EGender.FEMALE, new MkChainAccessor(
				inputDir.resolve(relPrefix + "_trip_nolabor_female_senior_prob.csv").toString(), prop));
		mrkMap.put(EMarkov.NOLABOR_SENIOR, senior);
		return mrkMap;
	}

	private static Map<EMarkov, Map<EGender, MkChainAccessor>> loadStudentMarkov(
			Path inputDir, String relPrefix, Properties prop) {
		Map<EMarkov, Map<EGender, MkChainAccessor>> mrkMap = new HashMap<>();
		Map<EGender, MkChainAccessor> s1 = new HashMap<>();
		s1.put(EGender.MALE, new MkChainAccessor(
				inputDir.resolve(relPrefix + "_trip_student1_prob.csv").toString(), prop));
		mrkMap.put(EMarkov.STUDENT1, s1);

		Map<EGender, MkChainAccessor> s2 = new HashMap<>();
		s2.put(EGender.MALE, new MkChainAccessor(
				inputDir.resolve(relPrefix + "_trip_student2_prob.csv").toString(), prop));
		mrkMap.put(EMarkov.STUDENT2, s2);
		return mrkMap;
	}

	/**
	 * Whether the table set built its student1 table to include high school (split by age) or not
	 * (split by the survey's two student codes). One required true/false setting per table set, keyed
	 * by the set's own name; there is no default.
	 */
	static boolean student1IncludesHighSchool(Properties prop, String tableSet) {
		String key = "student1.includes.high_school." + tableSet;
		String value = prop.getProperty(key);
		if (value != null) {
			String v = value.trim();
			if (v.equals("true")) {
				return true;
			}
			if (v.equals("false")) {
				return false;
			}
		}
		throw new IllegalStateException(
				"Config key " + key + " must be true or false, found: "
						+ (value == null ? "(missing)" : "'" + value + "'"));
	}

	private static String extractGcode(Path personsFile) {
		String name = personsFile.getFileName().toString();
		return name.substring("persons_".length(), name.length() - ".csv".length());
	}

	private static Path resolveInputDir(Properties prop) {
		String rawInputDir = prop.getProperty("inputDir");
		if (rawInputDir == null || rawInputDir.trim().isEmpty()) {
			throw new IllegalStateException("inputDir is not set");
		}
		return Paths.get(PathResolver.resolve(rawInputDir.trim()));
	}

	static RunResult runFromProperties(Properties prop, int prefFilter) throws FactoryException {
		// Validate RunFolder FIRST before opening any input files.
		RunFolder run = RunFolder.open(prop);

		String rawRunNum = prop.getProperty("run.number");
		if (rawRunNum == null || rawRunNum.trim().isEmpty()) {
			throw new IllegalStateException("run.number is not set");
		}
		long runNumber;
		try {
			runNumber = Long.parseLong(rawRunNum.trim());
		} catch (NumberFormatException e) {
			throw new IllegalStateException("run.number must be an integer: " + rawRunNum, e);
		}
		if (runNumber < 0L) {
			throw new IllegalStateException("run.number must be >= 0: " + runNumber);
		}
		preflightValidate(run, prop, runNumber, prefFilter);

		String rawCensusRoot = prop.getProperty("v33.census.root", prop.getProperty("legacy.stat.root"));
		if (rawCensusRoot == null || rawCensusRoot.trim().isEmpty()) {
			throw new IllegalStateException("legacy.stat.root (or v33.census.root) is not set");
		}
		Path censusRoot = Paths.get(PathResolver.resolve(rawCensusRoot.trim()));
		HolydayAccessor holydayAcs = new HolydayAccessor(
				censusRoot.resolve("pre_holiday_rate.csv").toString());

		Path inputDir = resolveInputDir(prop);
		ReferenceData ref = PersonFactsGenerator.loadReferenceData(
				inputDir, PersonFactsGenerator.parseSplitSharedMeshes(prop));
		return generate(run, prop, runNumber, holydayAcs, ref, inputDir, prefFilter);
	}

	static void warnExtraArgsIfAny(String[] args, PrintStream err) {
		if (args != null && args.length > 1) {
			err.println("ActivityGenerator: ignoring extra command-line argument(s) "
					+ Arrays.toString(Arrays.copyOfRange(args, 1, args.length))
					+ "; the V3.3 activity step takes every person from tables/persons. "
					+ "The 12-column output is reproducible from tag v3.2-last-12col (commit da4116d).");
		}
	}

	public static void main(String[] args) throws IOException, FactoryException {
		long starttime = System.currentTimeMillis();
		int prefFilter = (args != null && args.length >= 1) ? Integer.parseInt(args[0]) : -1;
		warnExtraArgsIfAny(args, System.err);
		Properties prop = ConfigLoader.load(ActivityGenerator.class, prefFilter);
		RunResult result = runFromProperties(prop, prefFilter);
		int totalPersons = result.plansByCity().values().stream().mapToInt(List::size).sum();
		long elapsed = System.currentTimeMillis() - starttime;
		System.out.println("ActivityGenerator: generated days for " + totalPersons + " persons across "
				+ result.plansByCity().size() + " municipalities (run.number=" + result.runNumber()
				+ ") in " + elapsed + " ms");
	}
}
