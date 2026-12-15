package pseudo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import pseudo.acs.EducationAccessor;
import pseudo.acs.HolydayAccessor;
import pseudo.acs.LaborAccessor;
import pseudo.core.RunFolder;
import pseudo.gen.ActivityGenerator;
import pseudo.gen.TripGenerator;
import pseudo.pre.PersonFactsGenerator;
import pseudo.pre.PopulationGenerator;

/**
 * End-to-end repeatability checks across all four V3.3 engine steps on {@code fixture_v33}
 * (design 4.4, S2 Task 15).
 */
public class RepeatabilityTest {

	private static final Path FIXTURE_ROOT = Paths.get("src", "test", "resources", "fixture_v33");
	private static final Path FIXTURE_CENSUS = FIXTURE_ROOT.resolve("census");
	private static final Path FIXTURE_PROC = FIXTURE_ROOT.resolve("processing");

	private String savedNumThreads;

	@BeforeEach
	void clearNumThreadsProperty() {
		savedNumThreads = System.getProperty("numThreads");
		System.clearProperty("numThreads");
	}

	@AfterEach
	void restoreNumThreadsProperty() {
		if (savedNumThreads == null) {
			System.clearProperty("numThreads");
		} else {
			System.setProperty("numThreads", savedNumThreads);
		}
	}

	private static Properties makeProps(
			Path runDir,
			long populationSeed,
			long runNumber,
			double samplingFraction,
			int numThreads) {
		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		prop.setProperty("v33.census.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		prop.setProperty("legacy.stat.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		prop.setProperty("inputDir", FIXTURE_PROC.toAbsolutePath().toString() + "/");
		prop.setProperty("population.seed", Long.toString(populationSeed));
		prop.setProperty("sampling.fraction", Double.toString(samplingFraction));
		prop.setProperty("car.13", "0.220");
		prop.setProperty("bike.13", "0.194");
		prop.setProperty("school.max.distance", "5000");
		prop.setProperty("pref.13", "markov/fixture");
		prop.setProperty("student1.includes.high_school.markov/fixture", "false");
		prop.setProperty("run.number", Long.toString(runNumber));
		prop.setProperty("numThreads", Integer.toString(numThreads));
		prop.setProperty("max.walk.distance", "3000");
		prop.setProperty("max.bicycle.distance", "15000");
		prop.setProperty("max.motorbike.distance", "30000");
		prop.setProperty("max.station.search.distance", "5000");
		prop.setProperty("max.busstop.search.distance", "500.0");
		prop.setProperty("driving.age", "18");
		prop.setProperty("motorbike.age", "16");
		prop.setProperty("cycling.age", "6");
		prop.setProperty("train.service.start", "18000");
		prop.setProperty("speed.bus", "11.0");
		prop.setProperty("max.time", "108000");
		prop.setProperty("min.stay", "0");
		return prop;
	}

	private static RunFolder runFullFourSteps(
			Path parent,
			String folderName,
			long populationSeed,
			long runNumber,
			double samplingFraction,
			int numThreads) throws IOException, FactoryException {
		Path runDir = parent.resolve(folderName);
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);

		Properties prop = makeProps(runDir, populationSeed, runNumber, samplingFraction, numThreads);
		RunFolder rf = RunFolder.open(prop);

		LaborAccessor labor = new LaborAccessor(FIXTURE_CENSUS.resolve("pre_labor_rate.csv").toString());
		EducationAccessor edu = new EducationAccessor(FIXTURE_CENSUS.resolve("pre_enrollment_rate.csv").toString());
		PopulationGenerator.generateDetailed(FIXTURE_CENSUS.resolve("kajiwara"), rf, populationSeed, labor, edu);

		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, prop, populationSeed, samplingFraction, ref);

		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		ActivityGenerator.generate(rf, prop, runNumber, holyday, ref, FIXTURE_PROC, -1);

		TripGenerator.generatePlain(rf, prop, runNumber);
		return rf;
	}

	private static Map<String, String> hashSubtree(Path runDir, String sub) throws IOException {
		Map<String, String> hashes = new TreeMap<>();
		Path subRoot = runDir.resolve(sub);
		assertTrue(Files.isDirectory(subRoot), "Expected directory: " + subRoot);
		try (Stream<Path> walk = Files.walk(subRoot)) {
			walk.filter(Files::isRegularFile).forEach(file -> {
				String rel = runDir.relativize(file).toString().replace('\\', '/');
				hashes.put(rel, sha256Hex(file));
			});
		}
		assertFalse(hashes.isEmpty(), "Expected at least one file under " + subRoot);
		return hashes;
	}

	private static Map<String, String> hashRunOutputs(Path runDir, long runNumber) throws IOException {
		Map<String, String> hashes = new TreeMap<>();
		for (String sub : new String[]{"population", "tables", "facts", "days/" + runNumber}) {
			hashes.putAll(hashSubtree(runDir, sub));
		}
		assertFalse(hashes.isEmpty());
		return hashes;
	}

	private static void assertNonEmptyPlainTables(RunFolder rf, long runNumber) throws IOException {
		Path tablesDir = rf.plainTablesDir(runNumber);
		for (String gcode : new String[]{"13101", "13102"}) {
			for (String table : new String[]{"stays", "trips", "legs"}) {
				Path file = tablesDir.resolve(table + "/13/" + table + "_" + gcode + ".csv");
				List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
				assertTrue(lines.size() >= 2,
						"Expected at least one data row in " + file + ", found " + lines.size() + " line(s)");
			}
		}
	}

	private static String sha256Hex(Path file) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] digest = md.digest(Files.readAllBytes(file));
			StringBuilder sb = new StringBuilder(digest.length * 2);
			for (byte b : digest) {
				sb.append(String.format("%02x", b));
			}
			return sb.toString();
		} catch (IOException | NoSuchAlgorithmException e) {
			throw new RuntimeException(e);
		}
	}

	@Test
	public void three_runs_three_identical_manifests(@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder run1 = runFullFourSteps(tmp, "run_1_t1", 1L, 1L, 0.5, 1);
		RunFolder run2 = runFullFourSteps(tmp, "run_2_t1", 1L, 1L, 0.5, 1);
		RunFolder run3 = runFullFourSteps(tmp, "run_3_t8", 1L, 1L, 0.5, 8);

		assertNonEmptyPlainTables(run1, 1L);

		Map<String, String> m1 = hashRunOutputs(run1.dir(), 1L);
		Map<String, String> m2 = hashRunOutputs(run2.dir(), 1L);
		Map<String, String> m3 = hashRunOutputs(run3.dir(), 1L);

		assertEquals(m1, m2, "Two runs with identical seed, runNumber and thread count must be byte-identical");
		assertEquals(m1, m3, "Changing numThreads from 1 to 8 must produce byte-identical outputs");
	}

	@Test
	public void a_second_day_keeps_the_people(@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf = runFullFourSteps(tmp, "run_multi_day", 1L, 1L, 0.5, 2);
		assertNonEmptyPlainTables(rf, 1L);

		byte[] hh13101Before = Files.readAllBytes(rf.householdsFile("13101"));
		byte[] hh13102Before = Files.readAllBytes(rf.householdsFile("13102"));
		byte[] p13101Before = Files.readAllBytes(rf.personsFile("13101"));
		byte[] p13102Before = Files.readAllBytes(rf.personsFile("13102"));
		Map<String, String> day1Before = hashSubtree(rf.dir(), "days/1");

		Properties propDay2 = makeProps(rf.dir(), 1L, 2L, 0.5, 2);
		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		ActivityGenerator.generate(rf, propDay2, 2L, holyday);
		TripGenerator.generatePlain(rf, propDay2, 2L);
		assertNonEmptyPlainTables(rf, 2L);

		assertArrayEquals(hh13101Before, Files.readAllBytes(rf.householdsFile("13101")));
		assertArrayEquals(hh13102Before, Files.readAllBytes(rf.householdsFile("13102")));
		assertArrayEquals(p13101Before, Files.readAllBytes(rf.personsFile("13101")));
		assertArrayEquals(p13102Before, Files.readAllBytes(rf.personsFile("13102")));
		assertEquals(day1Before, hashSubtree(rf.dir(), "days/1"),
				"Day 1 files must remain unchanged after running Day 2");

		boolean staysDiffer = false;
		for (String gcode : new String[]{"13101", "13102"}) {
			byte[] staysDay1 = Files.readAllBytes(
					rf.plainTablesDir(1L).resolve("stays/13/stays_" + gcode + ".csv"));
			byte[] staysDay2 = Files.readAllBytes(
					rf.plainTablesDir(2L).resolve("stays/13/stays_" + gcode + ".csv"));
			if (!Arrays.equals(staysDay1, staysDay2)) {
				staysDiffer = true;
			}
		}
		assertTrue(staysDiffer, "Day 2 must produce different stays than Day 1 on the same people");
	}
}
