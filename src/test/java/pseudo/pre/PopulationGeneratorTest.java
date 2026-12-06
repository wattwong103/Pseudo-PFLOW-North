package pseudo.pre;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pseudo.acs.EducationAccessor;
import pseudo.acs.LaborAccessor;
import pseudo.acs.PopulationAccessor;
import pseudo.acs.PopulationAccessor.PopulationRow;
import pseudo.core.RunFolder;

public class PopulationGeneratorTest {

	private static final Path FIXTURE_CENSUS = Paths.get("src", "test", "resources", "fixture_v33", "census");

	private static RunFolder newRunFolder(Path tmp, String name) throws IOException {
		Path dir = tmp.resolve(name);
		Files.createDirectories(dir);
		Files.writeString(dir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", dir.toString());
		return RunFolder.open(prop);
	}

	private static LaborAccessor fixtureLabor() {
		return new LaborAccessor(FIXTURE_CENSUS.resolve("pre_labor_rate.csv").toString());
	}

	private static EducationAccessor fixtureEducation() {
		return new EducationAccessor(FIXTURE_CENSUS.resolve("pre_enrollment_rate.csv").toString());
	}

	private static Path writeModifiedHouseholdDir(Path tmp, String dirName, int targetLineIndex,
			java.util.function.Consumer<String[]> mutator) throws IOException {
		Path hhDir = tmp.resolve(dirName);
		Files.createDirectories(hhDir);
		List<String> lines = Files.readAllLines(
				FIXTURE_CENSUS.resolve("kajiwara/13101_households.csv"), StandardCharsets.UTF_8);
		String[] cols = lines.get(targetLineIndex).split(",", -1);
		mutator.accept(cols);
		lines.set(targetLineIndex, String.join(",", cols));
		Path out = hhDir.resolve("13101_modified.csv");
		Files.writeString(out, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
		return hhDir;
	}

	@Test
	public void ids_follow_the_rule(@TempDir Path tmp) throws IOException {
		RunFolder rf = newRunFolder(tmp, "run_ids");
		Map<String, Integer> counts = PopulationGenerator.generate(
				FIXTURE_CENSUS.resolve("kajiwara"), rf, 1L, fixtureLabor(), fixtureEducation());
		assertTrue(counts.get("13101") > 0);
		assertTrue(counts.get("13102") > 0);

		List<PopulationRow> rows = PopulationAccessor.read(rf.populationFile("13101"));
		List<PopulationRow> hh1 = rows.stream()
				.filter(r -> "13101_1".equals(r.householdId))
				.collect(Collectors.toList());
		assertEquals(5, hh1.size());
		assertEquals(13101000000101L, hh1.get(0).personId);
		assertEquals(1, hh1.get(0).slot);
		assertEquals("head", hh1.get(0).role);

		PopulationRow thirdChild = hh1.get(4);
		assertEquals(7, thirdChild.slot);
		assertEquals(13101000000107L, thirdChild.personId);
		assertEquals("child", thirdChild.role);
	}

	@Test
	public void fixture_seed_1_covers_all_ten_labor_codes(@TempDir Path tmp) throws IOException {
		RunFolder rf = newRunFolder(tmp, "run_all_labors");
		PopulationGenerator.generate(FIXTURE_CENSUS.resolve("kajiwara"), rf, 1L, fixtureLabor(), fixtureEducation());

		Set<Integer> labors = new HashSet<>();
		for (String gcode : new String[]{"13101", "13102"}) {
			for (PopulationRow r : PopulationAccessor.read(rf.populationFile(gcode))) {
				labors.add(r.labor);
			}
		}
		Set<Integer> expected = new HashSet<>(Arrays.asList(10, 11, 12, 13, 14, 15, 16, 21, 22, 23));
		assertEquals(expected, labors, "fixture at seed 1 must produce every ELabor status");
	}

	@Test
	public void one_city_alone_equals_the_same_city_in_a_two_city_run(@TempDir Path tmp) throws IOException {
		Path singleHhDir = tmp.resolve("only_13101");
		Files.createDirectories(singleHhDir);
		Files.copy(
				FIXTURE_CENSUS.resolve("kajiwara/13101_households.csv"),
				singleHhDir.resolve("13101_households.csv"));

		RunFolder rfAlone = newRunFolder(tmp, "run_alone");
		PopulationGenerator.generate(singleHhDir, rfAlone, 42L, fixtureLabor(), fixtureEducation());

		RunFolder rfBoth = newRunFolder(tmp, "run_both");
		PopulationGenerator.generate(FIXTURE_CENSUS.resolve("kajiwara"), rfBoth, 42L, fixtureLabor(), fixtureEducation());

		byte[] bytesAlone = Files.readAllBytes(rfAlone.populationFile("13101"));
		byte[] bytesBoth = Files.readAllBytes(rfBoth.populationFile("13101"));
		assertArrayEquals(bytesAlone, bytesBoth);
	}

	@Test
	public void file_order_does_not_matter(@TempDir Path tmp) throws IOException {
		Path orderA = tmp.resolve("order_a");
		Files.createDirectories(orderA);
		Files.copy(FIXTURE_CENSUS.resolve("kajiwara/13101_households.csv"), orderA.resolve("aa_first.csv"));
		Files.copy(FIXTURE_CENSUS.resolve("kajiwara/13102_households.csv"), orderA.resolve("zz_second.csv"));

		Path orderB = tmp.resolve("order_b");
		Files.createDirectories(orderB);
		Files.copy(FIXTURE_CENSUS.resolve("kajiwara/13101_households.csv"), orderB.resolve("zz_last.csv"));
		Files.copy(FIXTURE_CENSUS.resolve("kajiwara/13102_households.csv"), orderB.resolve("aa_early.csv"));

		RunFolder rfA = newRunFolder(tmp, "run_order_a");
		PopulationGenerator.generate(orderA, rfA, 7L, fixtureLabor(), fixtureEducation());

		RunFolder rfB = newRunFolder(tmp, "run_order_b");
		PopulationGenerator.generate(orderB, rfB, 7L, fixtureLabor(), fixtureEducation());

		assertArrayEquals(
				Files.readAllBytes(rfA.populationFile("13101")),
				Files.readAllBytes(rfB.populationFile("13101")));
		assertArrayEquals(
				Files.readAllBytes(rfA.populationFile("13102")),
				Files.readAllBytes(rfB.populationFile("13102")));
	}

	@Test
	public void seed_changes_ages_not_ids(@TempDir Path tmp) throws IOException {
		RunFolder rf1 = newRunFolder(tmp, "run_seed_1");
		PopulationGenerator.generate(FIXTURE_CENSUS.resolve("kajiwara"), rf1, 1L, fixtureLabor(), fixtureEducation());

		RunFolder rf2 = newRunFolder(tmp, "run_seed_2");
		PopulationGenerator.generate(FIXTURE_CENSUS.resolve("kajiwara"), rf2, 2L, fixtureLabor(), fixtureEducation());

		List<PopulationRow> r1 = PopulationAccessor.read(rf1.populationFile("13101"));
		List<PopulationRow> r2 = PopulationAccessor.read(rf2.populationFile("13101"));
		assertEquals(r1.size(), r2.size());

		boolean anyAgeDiff = false;
		for (int i = 0; i < r1.size(); i++) {
			assertEquals(r1.get(i).personId, r2.get(i).personId);
			assertEquals(r1.get(i).role, r2.get(i).role);
			if (r1.get(i).age != r2.get(i).age) {
				anyAgeDiff = true;
			}
		}
		assertTrue(anyAgeDiff, "expected at least one age to differ across seeds");
	}

	@Test
	public void age_is_inside_its_class(@TempDir Path tmp) throws IOException {
		RunFolder rf = newRunFolder(tmp, "run_age_class");
		PopulationGenerator.generate(FIXTURE_CENSUS.resolve("kajiwara"), rf, 9L, fixtureLabor(), fixtureEducation());

		for (String gcode : new String[]{"13101", "13102"}) {
			for (PopulationRow r : PopulationAccessor.read(rf.populationFile(gcode))) {
				assertEquals(0, r.ageClass % 5);
				assertTrue(r.ageClass >= 0 && r.ageClass <= 85);
				assertTrue(r.age >= r.ageClass && r.age <= r.ageClass + 4,
						"age " + r.age + " outside class " + r.ageClass);
			}
		}
	}

	@Test
	public void no_day_off_draw(@TempDir Path tmp) throws IOException {
		RunFolder rf = newRunFolder(tmp, "run_no_dayoff");
		PopulationGenerator.generate(FIXTURE_CENSUS.resolve("kajiwara"), rf, 1L, fixtureLabor(), fixtureEducation());

		int checked = 0;
		for (String gcode : new String[]{"13101", "13102"}) {
			for (PopulationRow r : PopulationAccessor.read(rf.populationFile(gcode))) {
				if (r.age >= 30 && r.age <= 59) {
					assertEquals(21, r.labor, "worker aged 30..59 must remain 21 without day-off draw");
					checked++;
				}
			}
		}
		assertTrue(checked >= 20, "expected at least 20 fixture adults aged 30..59");
	}

	@Test
	public void family_type_reads_one_column(@TempDir Path tmp) throws IOException {
		Path hhDir = writeModifiedHouseholdDir(tmp, "hh_col9_empty", 1, cols -> {
			cols[8] = "1";
			cols[9] = "";
		});
		RunFolder rf = newRunFolder(tmp, "run_col9_empty");
		IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDir, rf, 1L, fixtureLabor(), fixtureEducation()));
		assertTrue(ex.getMessage().contains("13101_modified.csv"));
		assertTrue(ex.getMessage().contains("2"));
	}

	@Test
	public void bad_row_stops_the_run(@TempDir Path tmp) throws IOException {
		Path hhDir = writeModifiedHouseholdDir(tmp, "hh_bad_age", 2, cols -> cols[14] = "not_a_number");
		RunFolder rf = newRunFolder(tmp, "run_bad_age");
		IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDir, rf, 1L, fixtureLabor(), fixtureEducation()));
		assertTrue(ex.getMessage().contains("13101_modified.csv"));
		assertTrue(ex.getMessage().contains("3"));
	}

	@Test
	public void household_number_out_of_range_stops_the_run(@TempDir Path tmp) throws IOException {
		Path hhDirHigh = writeModifiedHouseholdDir(tmp, "hh_high_id", 1, cols -> cols[0] = "10000000");
		RunFolder rfHigh = newRunFolder(tmp, "run_high_id");
		IllegalArgumentException exHigh = assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDirHigh, rfHigh, 1L, fixtureLabor(), fixtureEducation()));
		assertTrue(exHigh.getMessage().contains("13101_modified.csv"));
		assertTrue(exHigh.getMessage().contains("2"));

		Path hhDirNeg = writeModifiedHouseholdDir(tmp, "hh_neg_id", 1, cols -> cols[0] = "-1");
		RunFolder rfNeg = newRunFolder(tmp, "run_neg_id");
		IllegalArgumentException exNeg = assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDirNeg, rfNeg, 1L, fixtureLabor(), fixtureEducation()));
		assertTrue(exNeg.getMessage().contains("13101_modified.csv"));

		// Bad household_number on an empty-home row must still fail loudly, as must "+5" and "-0".
		Path hhDirSkipBadId = writeModifiedHouseholdDir(tmp, "hh_skip_bad_id", 1, cols -> {
			cols[0] = "10000000";
			cols[75] = "";
		});
		RunFolder rfSkipBadId = newRunFolder(tmp, "run_skip_bad_id");
		assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDirSkipBadId, rfSkipBadId, 1L, fixtureLabor(), fixtureEducation()));

		Path hhDirPlus = writeModifiedHouseholdDir(tmp, "hh_plus_id", 1, cols -> cols[0] = "+55");
		RunFolder rfPlus = newRunFolder(tmp, "run_plus_id");
		assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDirPlus, rfPlus, 1L, fixtureLabor(), fixtureEducation()));

		Path hhDirNegZero = writeModifiedHouseholdDir(tmp, "hh_neg_zero", 1, cols -> cols[0] = "-0");
		RunFolder rfNegZero = newRunFolder(tmp, "run_neg_zero");
		assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDirNegZero, rfNegZero, 1L, fixtureLabor(), fixtureEducation()));
	}

	@Test
	public void duplicate_household_id_with_disjoint_slots_stops_the_run(@TempDir Path tmp) throws IOException {
		// Row 3 gets the same household number (2) as Row 2, but moves its member from slot 1 to slot 2.
		Path hhDir = writeModifiedHouseholdDir(tmp, "hh_dup_disjoint", 3, cols -> {
			cols[0] = "2";
			cols[15] = cols[13];
			cols[16] = cols[14];
			cols[13] = "";
			cols[14] = "";
		});
		RunFolder rf = newRunFolder(tmp, "run_dup_disjoint");
		IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDir, rf, 1L, fixtureLabor(), fixtureEducation()));
		assertTrue(ex.getMessage().contains("13101_2"));
	}

	@Test
	public void household_type_outside_1_to_16_stops_the_run(@TempDir Path tmp) throws IOException {
		Path hhDirZero = writeModifiedHouseholdDir(tmp, "hh_ft_0", 1, cols -> cols[9] = "0");
		RunFolder rfZero = newRunFolder(tmp, "run_ft_0");
		IllegalArgumentException exZero = assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDirZero, rfZero, 1L, fixtureLabor(), fixtureEducation()));
		assertTrue(exZero.getMessage().contains("2"));

		Path hhDir17 = writeModifiedHouseholdDir(tmp, "hh_ft_17", 3, cols -> cols[9] = "17");
		RunFolder rf17 = newRunFolder(tmp, "run_ft_17");
		IllegalArgumentException ex17 = assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDir17, rf17, 1L, fixtureLabor(), fixtureEducation()));
		assertTrue(ex17.getMessage().contains("4"));
	}

	@Test
	public void gender_code_outside_1_and_2_stops_the_run(@TempDir Path tmp) throws IOException {
		Path hhDir = writeModifiedHouseholdDir(tmp, "hh_gender_3", 4, cols -> cols[13] = "3");
		RunFolder rf = newRunFolder(tmp, "run_gender_3");
		IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhDir, rf, 1L, fixtureLabor(), fixtureEducation()));
		assertTrue(ex.getMessage().contains("13101_modified.csv"));
		assertTrue(ex.getMessage().contains("5"));
	}

	@Test
	public void the_header_row_is_not_a_household(@TempDir Path tmp) throws IOException {
		// Put a valid household-looking row on line 1 (header) and one real household on line 2.
		List<String> srcLines = Files.readAllLines(
				FIXTURE_CENSUS.resolve("kajiwara/13102_households.csv"), StandardCharsets.UTF_8);
		Path hhDir = tmp.resolve("hh_header_check");
		Files.createDirectories(hhDir);
		String content = srcLines.get(1) + "\n" + srcLines.get(2) + "\n";
		Files.writeString(hhDir.resolve("13102_two_lines.csv"), content, StandardCharsets.UTF_8);

		RunFolder rf = newRunFolder(tmp, "run_header_check");
		PopulationGenerator.generate(hhDir, rf, 1L, fixtureLabor(), fixtureEducation());
		List<PopulationRow> rows = PopulationAccessor.read(rf.populationFile("13102"));
		assertFalse(rows.isEmpty());
		for (PopulationRow r : rows) {
			assertEquals("13102_2", r.householdId, "line 1 header must not be parsed as household 1");
		}

		// Header-only (0 data rows) household file stops the run.
		Path headerOnlyDir = tmp.resolve("hh_header_only");
		Files.createDirectories(headerOnlyDir);
		Files.writeString(headerOnlyDir.resolve("13102_empty.csv"), srcLines.get(0) + "\n", StandardCharsets.UTF_8);
		RunFolder rfEmpty = newRunFolder(tmp, "run_header_only");
		assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(headerOnlyDir, rfEmpty, 1L, fixtureLabor(), fixtureEducation()));
	}

	@Test
	public void missing_rate_table_stops_the_run_and_empty_home_is_persisted(@TempDir Path tmp) throws IOException {
		// Unknown municipality 13999 has no labor table -> stops the run (P5).
		Path hhUnknown = writeModifiedHouseholdDir(tmp, "hh_unknown_city", 1, cols -> cols[2] = "13999");
		RunFolder rfUnknown = newRunFolder(tmp, "run_unknown_city");
		assertThrows(IllegalArgumentException.class,
				() -> PopulationGenerator.generate(hhUnknown, rfUnknown, 1L, fixtureLabor(), fixtureEducation()));

		// Empty column 75 is skipped, persisted in facts/population_facts.json, and second start is refused.
		Path hhSkip = writeModifiedHouseholdDir(tmp, "hh_skip_home", 1, cols -> cols[75] = "");
		RunFolder rfSkip = newRunFolder(tmp, "run_skip_home");
		PopulationGenerator.Result res = PopulationGenerator.generateDetailed(
				hhSkip, rfSkip, 1L, fixtureLabor(), fixtureEducation());
		assertEquals(1, res.rowsWithoutHomePoint().get("13101"));
		Map<String, Integer> persisted = PopulationAccessor.readRowsWithoutHomePoint(rfSkip.populationFactsFile());
		assertEquals(1, persisted.get("13101"));

		// PopulationAccessor.write refuses overwriting an existing population file.
		List<PopulationRow> writtenRows = PopulationAccessor.read(rfSkip.populationFile("13101"));
		assertThrows(UncheckedIOException.class,
				() -> PopulationAccessor.write(rfSkip.populationFile("13101"), writtenRows));

		assertThrows(IllegalStateException.class,
				() -> PopulationGenerator.generate(hhSkip, rfSkip, 1L, fixtureLabor(), fixtureEducation()));
	}
}
