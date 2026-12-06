package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import jp.ac.ut.csis.pflow.geom2.LonLat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import pseudo.acs.EducationAccessor;
import pseudo.acs.HolydayAccessor;
import pseudo.acs.LaborAccessor;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.core.PointFormat;
import pseudo.core.RunFolder;
import pseudo.gen.ActivityGenerator.GeneratedActivity;
import pseudo.gen.ActivityGenerator.PersonDayPlan;
import pseudo.gen.ActivityGenerator.RunResult;
import pseudo.pre.PersonFactsGenerator;
import pseudo.pre.PopulationGenerator;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;

public class ActivityStreamsTest {

	private static final Path FIXTURE_ROOT = Paths.get("src", "test", "resources", "fixture_v33");
	private static final Path FIXTURE_CENSUS = FIXTURE_ROOT.resolve("census");
	private static final Path FIXTURE_PROC = FIXTURE_ROOT.resolve("processing");

	static Properties fixtureProps(Path runDir, long runNumber, int numThreads) {
		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		prop.setProperty("v33.census.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		prop.setProperty("legacy.stat.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		prop.setProperty("inputDir", FIXTURE_PROC.toAbsolutePath().toString() + "/");
		prop.setProperty("population.seed", "1");
		prop.setProperty("sampling.fraction", "0.5");
		prop.setProperty("car.13", "0.220");
		prop.setProperty("bike.13", "0.194");
		prop.setProperty("school.max.distance", "5000");
		prop.setProperty("pref.13", "markov/fixture");
		prop.setProperty("run.number", Long.toString(runNumber));
		prop.setProperty("numThreads", Integer.toString(numThreads));
		return prop;
	}

	static RunFolder prepareRunThroughPersonFacts(Path tmp, String name) throws IOException, FactoryException {
		Path runDir = tmp.resolve(name);
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties prop = fixtureProps(runDir, 1L, 2);
		RunFolder rf = RunFolder.open(prop);

		LaborAccessor labor = new LaborAccessor(FIXTURE_CENSUS.resolve("pre_labor_rate.csv").toString());
		EducationAccessor edu = new EducationAccessor(FIXTURE_CENSUS.resolve("pre_enrollment_rate.csv").toString());
		PopulationGenerator.generate(FIXTURE_CENSUS.resolve("kajiwara"), rf, 1L, labor, edu);

		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, prop, 1L, 0.5, ref);
		return rf;
	}

	private static List<String> renderDayPlans(Map<String, List<PersonDayPlan>> byCity) {
		List<String> out = new ArrayList<>();
		List<String> cities = new ArrayList<>(byCity.keySet());
		cities.sort(String::compareTo);
		for (String gcode : cities) {
			List<PersonDayPlan> plans = new ArrayList<>(byCity.get(gcode));
			plans.sort((a, b) -> Long.compare(a.personId(), b.personId()));
			for (PersonDayPlan p : plans) {
				StringBuilder sb = new StringBuilder();
				sb.append(gcode).append('|')
						.append(p.personId()).append('|')
						.append(p.laborToday()).append('|')
						.append(p.droppedActivities());
				for (GeneratedActivity a : p.activities()) {
					sb.append(";").append(a.seq())
							.append('@').append(a.transitionS())
							.append(':').append(a.purpose())
							.append(':').append(PointFormat.lonLat(a.lon()))
							.append(',').append(PointFormat.lonLat(a.lat()));
				}
				out.add(sb.toString());
			}
		}
		return out;
	}

	@Test
	public void get_random_is_removed_from_abstract_activity_generator() {
		List<String> methodNames = Arrays.stream(AbstractActivityGenerator.class.getDeclaredMethods())
				.map(Method::getName)
				.collect(Collectors.toList());
		assertFalse(methodNames.contains("getRandom"),
				"AbstractActivityGenerator.getRandom() must be removed so unseeded draws fail to compile");
	}

	@Test
	public void search_cities_order_is_deterministic_by_city_id() {
		Country c1 = new Country();
		City c1a = new City(c1, "13102", EPTCity.NO_BIG3, ECity.UNDER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.745, 35.676));
		new City(c1, "13101", EPTCity.BIG3, ECity.UPPER10, 11.6, 2000.0, 3000.0,
				new LonLat(139.753, 35.684));
		new City(c1, "13103", EPTCity.BIG3, ECity.UPPER10, 9.0, 1500.0, 2500.0,
				new LonLat(139.748, 35.680));

		Country c2 = new Country();
		new City(c2, "13103", EPTCity.BIG3, ECity.UPPER10, 9.0, 1500.0, 2500.0,
				new LonLat(139.748, 35.680));
		new City(c2, "13101", EPTCity.BIG3, ECity.UPPER10, 11.6, 2000.0, 3000.0,
				new LonLat(139.753, 35.684));
		City c2a = new City(c2, "13102", EPTCity.NO_BIG3, ECity.UNDER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.745, 35.676));

		List<String> ids1 = c1.searchCities(20000, c1a).stream().map(City::getId).collect(Collectors.toList());
		List<String> ids2 = c2.searchCities(20000, c2a).stream().map(City::getId).collect(Collectors.toList());
		assertEquals(Arrays.asList("13101", "13102", "13103"), ids1);
		assertEquals(ids1, ids2);
	}

	@Test
	public void one_thread_and_eight_threads_give_the_same_days(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rf1 = prepareRunThroughPersonFacts(tmp, "run_t1");
		RunFolder rf8 = prepareRunThroughPersonFacts(tmp, "run_t8");

		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		RunResult res1 = ActivityGenerator.generate(rf1, fixtureProps(rf1.dir(), 1L, 1), 1L, holyday);
		RunResult res8 = ActivityGenerator.generate(rf8, fixtureProps(rf8.dir(), 1L, 8), 1L, holyday);

		List<String> rendered1 = renderDayPlans(res1.plansByCity());
		List<String> rendered8 = renderDayPlans(res8.plansByCity());
		assertFalse(rendered1.isEmpty());
		assertEquals(rendered1, rendered8);
	}

	@Test
	public void run_number_changes_the_day_not_the_person(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rf = prepareRunThroughPersonFacts(tmp, "run_multi_days");
		byte[] p13101Before = Files.readAllBytes(rf.personsFile("13101"));
		byte[] p13102Before = Files.readAllBytes(rf.personsFile("13102"));

		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		RunResult day1 = ActivityGenerator.generate(rf, fixtureProps(rf.dir(), 1L, 4), 1L, holyday);
		RunResult day2 = ActivityGenerator.generate(rf, fixtureProps(rf.dir(), 2L, 4), 2L, holyday);

		assertEquals(day1.plansByCity().keySet(), day2.plansByCity().keySet());
		for (String gcode : new String[]{"13101", "13102"}) {
			List<Long> ids1 = day1.plansByCity().get(gcode).stream()
					.map(PersonDayPlan::personId).collect(Collectors.toList());
			List<Long> ids2 = day2.plansByCity().get(gcode).stream()
					.map(PersonDayPlan::personId).collect(Collectors.toList());
			assertEquals(ids1, ids2, "kept person ids must be identical across run numbers");
		}
		assertNotEquals(renderDayPlans(day1.plansByCity()), renderDayPlans(day2.plansByCity()),
				"different run numbers must change at least one person's day");

		assertArrayEquals(p13101Before, Files.readAllBytes(rf.personsFile("13101")));
		assertArrayEquals(p13102Before, Files.readAllBytes(rf.personsFile("13102")));
	}

	@Test
	public void a_worker_can_have_a_day_off_on_one_day_and_work_on_another_and_non_workers_keep_their_status(
			@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf = prepareRunThroughPersonFacts(tmp, "run_dayoff_scan");
		Map<Long, Integer> baseLaborById = new HashMap<>();
		for (String gcode : new String[]{"13101", "13102"}) {
			for (PersonRow p : PersonsTableAccessor.readPersons(rf.personsFile(gcode))) {
				baseLaborById.put(p.personId, p.labor);
			}
		}

		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		Map<Long, Set<Integer>> seenLaborTodayByWorker = new HashMap<>();

		for (long runNum = 1L; runNum <= 20L; runNum++) {
			RunResult res = ActivityGenerator.generate(rf, fixtureProps(rf.dir(), runNum, 4), runNum, holyday);
			int seenPersons = 0;
			for (List<PersonDayPlan> cityPlans : res.plansByCity().values()) {
				for (PersonDayPlan plan : cityPlans) {
					seenPersons++;
					int baseLabor = baseLaborById.get(plan.personId());
					if (baseLabor == 21) {
						assertTrue(plan.laborToday() == 21 || plan.laborToday() == 23,
								"worker labor_today must be 21 or 23, got " + plan.laborToday());
						seenLaborTodayByWorker
								.computeIfAbsent(plan.personId(), k -> new HashSet<>())
								.add(plan.laborToday());
					} else {
						assertEquals(baseLabor, plan.laborToday(),
								"non-worker must keep base labor status on every day");
					}
				}
			}
			assertEquals(baseLaborById.size(), seenPersons, "every kept person must receive a day");
		}

		boolean foundBothWorkingAndDayOff = seenLaborTodayByWorker.values().stream()
				.anyMatch(s -> s.contains(21) && s.contains(23));
		assertTrue(foundBothWorkingAndDayOff,
				"over run numbers 1..20 at least one worker must have both a working day (21) and a day off (23)");
	}

	@Test
	public void same_run_number_same_days_in_two_jvm_forks(@TempDir Path tmp) throws Exception {
		RunFolder rfA = prepareRunThroughPersonFacts(tmp, "fork_a");
		RunFolder rfB = prepareRunThroughPersonFacts(tmp, "fork_b");

		Path cfgA = writePropsFile(tmp.resolve("fork_a.properties"), fixtureProps(rfA.dir(), 1L, 1));
		Path cfgB = writePropsFile(tmp.resolve("fork_b.properties"), fixtureProps(rfB.dir(), 1L, 8));

		runActivityGeneratorFork(cfgA);
		runActivityGeneratorFork(cfgB);

		Path daysDirA = rfA.dir().resolve("days").resolve("1");
		Path daysDirB = rfB.dir().resolve("days").resolve("1");
		assertTrue(Files.isDirectory(daysDirA), "expected days/1 output folder in fork A");
		assertTrue(Files.isDirectory(daysDirB), "expected days/1 output folder in fork B");

		List<Path> relFilesA = listRelativeFiles(daysDirA);
		List<Path> relFilesB = listRelativeFiles(daysDirB);
		assertEquals(
				Arrays.asList(
						Paths.get("activities/13/activities_13101.csv"),
						Paths.get("activities/13/activities_13102.csv"),
						Paths.get("activities/13/daysin_13101.csv"),
						Paths.get("activities/13/daysin_13102.csv"),
						Paths.get("activity_counts.json")),
				relFilesA);
		assertEquals(relFilesA, relFilesB);
		for (Path rel : relFilesA) {
			assertArrayEquals(
					Files.readAllBytes(daysDirA.resolve(rel)),
					Files.readAllBytes(daysDirB.resolve(rel)),
					"mismatch between JVM forks on " + rel);
		}
		for (String gcode : new String[]{"13101", "13102"}) {
			assertEquals(
					pseudo.acs.ActivityHandoffAccessor.read(
							rfA.activitiesFile(1L, gcode), rfA.daysInFile(1L, gcode)),
					pseudo.acs.ActivityHandoffAccessor.read(
							rfB.activitiesFile(1L, gcode), rfB.daysInFile(1L, gcode)));
		}

		// Also verify ActivityGenerator.main validates RunFolder before opening missing input paths.
		Path badRunDir = tmp.resolve("missing_start_file");
		Files.createDirectories(badRunDir);
		Properties badProps = new Properties();
		badProps.setProperty("v33.run.dir", badRunDir.toAbsolutePath().toString());
		badProps.setProperty("inputDir", tmp.resolve("nonexistent_input").toAbsolutePath().toString());
		badProps.setProperty("v33.census.root", tmp.resolve("nonexistent_census").toAbsolutePath().toString());
		badProps.setProperty("run.number", "1");
		IllegalStateException ex = assertThrows(IllegalStateException.class,
				() -> ActivityGenerator.runFromProperties(badProps, -1));
		assertTrue(ex.getMessage().contains("run_facts.start.json"));
	}

	private static Path writePropsFile(Path file, Properties props) throws IOException {
		try (OutputStream os = Files.newOutputStream(file)) {
			props.store(os, null);
		}
		return file;
	}

	private static void runActivityGeneratorFork(Path configFile) throws IOException, InterruptedException {
		String javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
		String cp = System.getProperty("java.class.path");
		ProcessBuilder pb = new ProcessBuilder(
				javaBin,
				"-Dconfig.file=" + configFile.toAbsolutePath(),
				"-cp",
				cp,
				"pseudo.gen.ActivityGenerator",
				"13");
		pb.redirectErrorStream(true);
		Process proc = pb.start();
		String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		int code = proc.waitFor();
		assertEquals(0, code, "ActivityGenerator fork failed (exit " + code + "):\n" + output);
	}

	private static List<Path> listRelativeFiles(Path root) throws IOException {
		try (java.util.stream.Stream<Path> s = Files.walk(root)) {
			return s.filter(Files::isRegularFile)
					.map(root::relativize)
					.sorted()
					.collect(Collectors.toList());
		}
	}
}
