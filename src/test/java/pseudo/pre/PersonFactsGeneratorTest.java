package pseudo.pre;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import pseudo.acs.EducationAccessor;
import pseudo.acs.LaborAccessor;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.acs.PopulationAccessor;
import pseudo.acs.PopulationAccessor.PopulationRow;
import pseudo.core.PointFormat;
import pseudo.core.RunFolder;
import pseudo.pre.Sampler.Group;

public class PersonFactsGeneratorTest {

	private static final Path FIXTURE_ROOT = Paths.get("src", "test", "resources", "fixture_v33");
	private static final Path FIXTURE_CENSUS = FIXTURE_ROOT.resolve("census");
	private static final Path FIXTURE_PROC = FIXTURE_ROOT.resolve("processing");
	private static final Path EXPECTED_DIR = Paths.get("src", "test", "resources", "fixture_v33_expected");
	private static final Path SCHEMA_ENGINE = Paths.get(
			"src", "scripts", "ppflow_tables_v1", "schema.engine.json");

	private static Properties baseFixtureProps(Path runDir) {
		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", runDir.toString());
		prop.setProperty("inputDir", FIXTURE_PROC.toString() + "/");
		prop.setProperty("population.seed", "1");
		prop.setProperty("sampling.fraction", "0.5");
		prop.setProperty("car.13", "0.220");
		prop.setProperty("bike.13", "0.194");
		prop.setProperty("school.max.distance", "5000");
		return prop;
	}

	private static RunFolder initAndRunPopulation(Path tmp, String name, Path hhDir, long seed) throws IOException {
		Path runDir = tmp.resolve(name);
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties prop = baseFixtureProps(runDir);
		RunFolder rf = RunFolder.open(prop);
		LaborAccessor labor = new LaborAccessor(FIXTURE_CENSUS.resolve("pre_labor_rate.csv").toString());
		EducationAccessor edu = new EducationAccessor(FIXTURE_CENSUS.resolve("pre_enrollment_rate.csv").toString());
		PopulationGenerator.generate(hhDir, rf, seed, labor, edu);
		return rf;
	}

	private static List<String> schemaColumnNames(String tableName) throws IOException {
		String json = Files.readString(SCHEMA_ENGINE, StandardCharsets.UTF_8);
		int tableIdx = json.indexOf("\"" + tableName + "\"");
		assertTrue(tableIdx >= 0, "table not found in schema.engine.json: " + tableName);
		int colsIdx = json.indexOf("\"columns\"", tableIdx);
		int openArr = json.indexOf('[', colsIdx);
		int closeArr = json.indexOf(']', openArr);
		String block = json.substring(openArr, closeArr);
		Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(block);
		List<String> cols = new ArrayList<>();
		while (m.find()) {
			cols.add(m.group(1));
		}
		return cols;
	}

	@Test
	public void point_format_rejects_non_finite_and_normalizes_negative_zero() {
		Locale prev = Locale.getDefault();
		try {
			Locale.setDefault(Locale.FRANCE);
			assertEquals("139.7415420", PointFormat.lonLat(139.741542));
			assertEquals("0.0000000", PointFormat.lonLat(-0.0));
			assertEquals("0.0000000", PointFormat.lonLat(-1e-12));
			assertEquals("0.0", PointFormat.metres(-0.0));
			assertEquals("0.0", PointFormat.metres(-1e-9));
			assertEquals("123.4", PointFormat.metres(123.44));
			assertEquals("0.000000", PointFormat.weight(-0.0));
			assertEquals("2.000000", PointFormat.weight(2.0));
		} finally {
			Locale.setDefault(prev);
		}

		assertThrows(IllegalArgumentException.class, () -> PointFormat.lonLat(Double.NaN));
		assertThrows(IllegalArgumentException.class, () -> PointFormat.lonLat(Double.POSITIVE_INFINITY));
		assertThrows(IllegalArgumentException.class, () -> PointFormat.metres(Double.NaN));
		assertThrows(IllegalArgumentException.class, () -> PointFormat.weight(Double.NEGATIVE_INFINITY));
	}

	@Test
	public void tables_have_the_schema_columns_in_order(@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf = initAndRunPopulation(tmp, "run_schema", FIXTURE_CENSUS.resolve("kajiwara"), 1L);
		Properties prop = baseFixtureProps(rf.dir());
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, prop, 1L, 0.5, ref);

		String expectedHhHeader = String.join(",", schemaColumnNames("households"));
		String expectedPersonsHeader = String.join(",", schemaColumnNames("persons"));

		for (String gcode : new String[]{"13101", "13102"}) {
			byte[] hhBytes = Files.readAllBytes(rf.householdsFile(gcode));
			byte[] pBytes = Files.readAllBytes(rf.personsFile(gcode));
			assertFalse(new String(hhBytes, StandardCharsets.UTF_8).contains("\r"));
			assertFalse(new String(pBytes, StandardCharsets.UTF_8).contains("\r"));
			assertFalse(hhBytes.length >= 3 && hhBytes[0] == (byte) 0xEF);
			assertFalse(pBytes.length >= 3 && pBytes[0] == (byte) 0xEF);

			String hhHeader = Files.readAllLines(rf.householdsFile(gcode), StandardCharsets.UTF_8).get(0);
			String pHeader = Files.readAllLines(rf.personsFile(gcode), StandardCharsets.UTF_8).get(0);
			assertEquals(expectedHhHeader, hhHeader);
			assertEquals(expectedPersonsHeader, pHeader);

			// Verify households key sort order is code-point order ("13101_1", "13101_10", ..., "13101_2").
			List<String> hhKeys = new ArrayList<>(PersonsTableAccessor.readHouseholds(rf.householdsFile(gcode)).keySet());
			for (int i = 1; i < hhKeys.size(); i++) {
				assertTrue(hhKeys.get(i - 1).compareTo(hhKeys.get(i)) < 0,
						"households must be sorted by household_id code point: " + hhKeys.get(i - 1) + " vs " + hhKeys.get(i));
			}

			// Verify persons key sort order is numeric person_id ascending.
			List<PersonRow> pRows = PersonsTableAccessor.readPersons(rf.personsFile(gcode));
			for (int i = 1; i < pRows.size(); i++) {
				assertTrue(pRows.get(i - 1).personId < pRows.get(i).personId);
			}
		}
	}

	@Test
	public void persons_holds_only_kept_persons_of_simulated_groups(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rf = initAndRunPopulation(tmp, "run_sim_only", FIXTURE_CENSUS.resolve("kajiwara"), 1L);
		Properties prop = baseFixtureProps(rf.dir());
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, prop, 1L, 0.5, ref);

		for (String gcode : new String[]{"13101", "13102"}) {
			Set<Long> fullPopIds = PopulationAccessor.read(rf.populationFile(gcode)).stream()
					.map(r -> r.personId)
					.collect(Collectors.toSet());
			List<PersonRow> persons = PersonsTableAccessor.readPersons(rf.personsFile(gcode));
			assertFalse(persons.isEmpty());
			for (PersonRow p : persons) {
				assertTrue(fullPopIds.contains(p.personId));
				assertTrue(Sampler.DEFAULT_SIMULATED_LABORS.contains(p.labor),
						"unsimulated labor leaked into persons: " + p.labor);
			}
		}
	}

	@Test
	public void every_household_listed_has_a_kept_person(@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf = initAndRunPopulation(tmp, "run_hh_join", FIXTURE_CENSUS.resolve("kajiwara"), 1L);
		Properties prop = baseFixtureProps(rf.dir());
		// With car.13 = 1.0, every adult (age >= 20) holds car access, so whole-household car_members
		// is independently equal to the full household's adult count even when some adults are not kept.
		prop.setProperty("car.13", "1.0");
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, prop, 1L, 0.25, ref);

		boolean sawHouseholdWithUnkeptCarHolder = false;
		for (String gcode : new String[]{"13101", "13102"}) {
			List<PopulationRow> pop = PopulationAccessor.read(rf.populationFile(gcode));
			Map<String, Long> fullMembersByHh = pop.stream()
					.collect(Collectors.groupingBy(r -> r.householdId, Collectors.counting()));
			Map<String, Long> fullAdultsByHh = pop.stream()
					.filter(r -> r.age >= 20)
					.collect(Collectors.groupingBy(r -> r.householdId, Collectors.counting()));

			Map<String, HouseholdRow> households = PersonsTableAccessor.readHouseholds(rf.householdsFile(gcode));
			List<PersonRow> persons = PersonsTableAccessor.readPersons(rf.personsFile(gcode));
			Set<String> personHhs = persons.stream().map(p -> p.householdId).collect(Collectors.toSet());

			assertEquals(personHhs, households.keySet());
			for (HouseholdRow hh : households.values()) {
				assertEquals(fullMembersByHh.get(hh.householdId).intValue(), hh.members,
						"households.members must count the full population household");
				int expectedCarMembers = fullAdultsByHh.getOrDefault(hh.householdId, 0L).intValue();
				assertEquals(expectedCarMembers, hh.carMembers,
						"households.car_members must equal the exact whole-household car holder count");
				long keptCarHolders = persons.stream()
						.filter(p -> p.householdId.equals(hh.householdId) && p.carAccess == 1)
						.count();
				if (hh.carMembers > keptCarHolders) {
					sawHouseholdWithUnkeptCarHolder = true;
				}
			}
		}
		assertTrue(sawHouseholdWithUnkeptCarHolder,
				"expected at least one kept household whose car holder was not kept");
	}

	@Test
	public void two_runs_give_byte_identical_tables(@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf1 = initAndRunPopulation(tmp, "run_ident_1", FIXTURE_CENSUS.resolve("kajiwara"), 1L);
		RunFolder rf2 = initAndRunPopulation(tmp, "run_ident_2", FIXTURE_CENSUS.resolve("kajiwara"), 1L);

		PersonFactsGenerator.generate(
				rf1, baseFixtureProps(rf1.dir()), 1L, 0.5, PersonFactsGenerator.loadReferenceData(FIXTURE_PROC));
		PersonFactsGenerator.generate(
				rf2, baseFixtureProps(rf2.dir()), 1L, 0.5, PersonFactsGenerator.loadReferenceData(FIXTURE_PROC));

		for (String gcode : new String[]{"13101", "13102"}) {
			assertArrayEquals(
					Files.readAllBytes(rf1.householdsFile(gcode)),
					Files.readAllBytes(rf2.householdsFile(gcode)));
			assertArrayEquals(
					Files.readAllBytes(rf1.personsFile(gcode)),
					Files.readAllBytes(rf2.personsFile(gcode)));
		}
		assertArrayEquals(
				Files.readAllBytes(rf1.personFactsFile()),
				Files.readAllBytes(rf2.personFactsFile()));
	}

	@Test
	public void one_city_alone_equals_the_same_city_in_a_two_city_run(@TempDir Path tmp)
			throws IOException, FactoryException {
		Path singleHhDir = tmp.resolve("single_13101_hh");
		Files.createDirectories(singleHhDir);
		Files.copy(
				FIXTURE_CENSUS.resolve("kajiwara/13101_households.csv"),
				singleHhDir.resolve("13101_households.csv"));

		RunFolder rfAlone = initAndRunPopulation(tmp, "run_city_alone", singleHhDir, 1L);
		RunFolder rfBoth = initAndRunPopulation(tmp, "run_city_both", FIXTURE_CENSUS.resolve("kajiwara"), 1L);

		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rfAlone, baseFixtureProps(rfAlone.dir()), 1L, 0.5, ref);
		PersonFactsGenerator.generate(rfBoth, baseFixtureProps(rfBoth.dir()), 1L, 0.5, ref);

		assertArrayEquals(
				Files.readAllBytes(rfAlone.householdsFile("13101")),
				Files.readAllBytes(rfBoth.householdsFile("13101")));
		assertArrayEquals(
				Files.readAllBytes(rfAlone.personsFile("13101")),
				Files.readAllBytes(rfBoth.personsFile("13101")));
	}

	@Test
	public void kept_at_a_quarter_is_a_subset_of_kept_at_a_half(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rfQuarter = initAndRunPopulation(tmp, "run_q25", FIXTURE_CENSUS.resolve("kajiwara"), 1L);
		RunFolder rfHalf = initAndRunPopulation(tmp, "run_q50", FIXTURE_CENSUS.resolve("kajiwara"), 1L);

		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rfQuarter, baseFixtureProps(rfQuarter.dir()), 1L, 0.25, ref);
		PersonFactsGenerator.generate(rfHalf, baseFixtureProps(rfHalf.dir()), 1L, 0.5, ref);

		for (String gcode : new String[]{"13101", "13102"}) {
			Map<Long, PersonRow> halfById = PersonsTableAccessor.readPersons(rfHalf.personsFile(gcode)).stream()
					.collect(Collectors.toMap(p -> p.personId, p -> p));
			List<PersonRow> quarterRows = PersonsTableAccessor.readPersons(rfQuarter.personsFile(gcode));
			assertFalse(quarterRows.isEmpty());
			for (PersonRow q : quarterRows) {
				PersonRow h = halfById.get(q.personId);
				assertNotNull(h, "person kept at 0.25 must be kept at 0.50: " + q.personId);
				assertEquals(h.carAccess, q.carAccess);
				assertEquals(h.bicycle, q.bicycle);
				assertEquals(h.anchorType, q.anchorType);
				assertEquals(h.anchorLon, q.anchorLon);
				assertEquals(h.anchorLat, q.anchorLat);
				assertEquals(h.anchorGcode, q.anchorGcode);
			}
		}
	}

	@Test
	public void anchor_columns_are_empty_together(@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf = initAndRunPopulation(tmp, "run_anchors", FIXTURE_CENSUS.resolve("kajiwara"), 1L);
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, baseFixtureProps(rf.dir()), 1L, 1.0, ref);

		boolean sawFilled = false;
		boolean sawEmpty = false;
		for (String gcode : new String[]{"13101", "13102"}) {
			List<String> lines = Files.readAllLines(rf.personsFile(gcode), StandardCharsets.UTF_8);
			for (int i = 1; i < lines.size(); i++) {
				String[] c = lines.get(i).split(",", -1);
				assertEquals(15, c.length);
				boolean tEmpty = c[10].isEmpty();
				boolean lonEmpty = c[11].isEmpty();
				boolean latEmpty = c[12].isEmpty();
				boolean gcodeEmpty = c[13].isEmpty();
				assertEquals(tEmpty, lonEmpty, "anchor_type and anchor_lon emptiness mismatch on row " + lines.get(i));
				assertEquals(tEmpty, latEmpty, "anchor_type and anchor_lat emptiness mismatch on row " + lines.get(i));
				assertEquals(tEmpty, gcodeEmpty,
						"anchor_type and anchor_gcode emptiness mismatch on row " + lines.get(i));
				if (tEmpty) {
					sawEmpty = true;
				} else {
					assertTrue(c[13].matches("[0-9]{5}"),
							"anchor_gcode must be a 5-digit municipality code on row " + lines.get(i));
					sawFilled = true;
				}
			}
		}
		assertTrue(sawFilled && sawEmpty, "expected both filled and empty anchors across fixture population");
	}

	@Test
	public void facts_file_counts_add_up_and_second_start_is_refused(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rf = initAndRunPopulation(tmp, "run_facts_check", FIXTURE_CENSUS.resolve("kajiwara"), 1L);
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.Result res = PersonFactsGenerator.generate(
				rf, baseFixtureProps(rf.dir()), 1L, 0.5, ref);

		int keptFromGroups = res.population().stream().mapToInt(Group::kept).sum();
		int totalPersonRows = PersonsTableAccessor.readPersons(rf.personsFile("13101")).size()
				+ PersonsTableAccessor.readPersons(rf.personsFile("13102")).size();
		assertEquals(keptFromGroups, totalPersonRows);

		String factsJson = Files.readString(rf.personFactsFile(), StandardCharsets.UTF_8);
		assertFalse(factsJson.contains("\r"));
		assertTrue(factsJson.contains("\"count_unit\": \"kept_persons_unweighted\""));
		assertTrue(factsJson.contains("\"population_seed\": 1"));
		assertTrue(factsJson.contains("\"sampling_fraction\": 0.5"));
		assertTrue(factsJson.contains("\"no_preschool_in_city\""));
		assertTrue(res.schoolsBeyondSearchLimit().get("13102") >= 1);
		assertEquals(0, res.rowsWithoutHomePoint().get("13101"));
		assertEquals(0, res.rowsWithoutHomePoint().get("13102"));

		// Review Focus #5: second run into same run folder is refused via claim("person_facts").
		assertThrows(IllegalStateException.class,
				() -> PersonFactsGenerator.generate(rf, baseFixtureProps(rf.dir()), 1L, 0.5, ref));

		// CREATE_NEW also refuses overwriting an existing persons or households file directly.
		List<PersonRow> existingPersons = PersonsTableAccessor.readPersons(rf.personsFile("13101"));
		assertThrows(UncheckedIOException.class,
				() -> PersonsTableAccessor.writePersons(rf.personsFile("13101"), existingPersons));
		Map<String, HouseholdRow> existingHhs = PersonsTableAccessor.readHouseholds(rf.householdsFile("13101"));
		assertThrows(UncheckedIOException.class,
				() -> PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), existingHhs.values()));

		if (Boolean.parseBoolean(System.getProperty("v33.updateExpected", "false"))) {
			for (String gcode : new String[]{"13101", "13102"}) {
				Path expectedHh = EXPECTED_DIR.resolve("tables/households/13/households_" + gcode + ".csv");
				Path expectedPersons = EXPECTED_DIR.resolve("tables/persons/13/persons_" + gcode + ".csv");
				Files.createDirectories(expectedHh.getParent());
				Files.createDirectories(expectedPersons.getParent());
				Files.copy(rf.householdsFile(gcode), expectedHh, StandardCopyOption.REPLACE_EXISTING);
				Files.copy(rf.personsFile(gcode), expectedPersons, StandardCopyOption.REPLACE_EXISTING);
			}
			Path expectedFacts = EXPECTED_DIR.resolve("person_facts.json");
			Files.createDirectories(expectedFacts.getParent());
			Files.copy(rf.personFactsFile(), expectedFacts, StandardCopyOption.REPLACE_EXISTING);
			fail("Updated expected fixture files under " + EXPECTED_DIR
					+ "; review and commit them, then re-run without -Dv33.updateExpected=true");
		}

		// Also verify committed fixture_v33_expected matches this exact seed=1, fraction=0.5 run byte-for-byte.
		for (String gcode : new String[]{"13101", "13102"}) {
			assertArrayEquals(
					Files.readAllBytes(EXPECTED_DIR.resolve("tables/households/13/households_" + gcode + ".csv")),
					Files.readAllBytes(rf.householdsFile(gcode)));
			assertArrayEquals(
					Files.readAllBytes(EXPECTED_DIR.resolve("tables/persons/13/persons_" + gcode + ".csv")),
					Files.readAllBytes(rf.personsFile(gcode)));
		}
		assertArrayEquals(
				Files.readAllBytes(EXPECTED_DIR.resolve("person_facts.json")),
				Files.readAllBytes(rf.personFactsFile()));
	}

	@Test
	public void missing_population_facts_stops_the_step_and_seed_mismatch_is_refused(@TempDir Path tmp)
			throws IOException, FactoryException {
		Path runDir = tmp.resolve("run_missing_pop_facts");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties prop = baseFixtureProps(runDir);
		prop.remove("bike.13");
		RunFolder rf = RunFolder.open(prop);

		List<PopulationRow> directRows = List.of(
				new PopulationRow(13101000000101L, "13101_1", "13101", 1, "head", 35, 36, 1, 21,
						139.7280000, 35.6852000, 16));
		PopulationAccessor.write(rf.populationFile("13101"), directRows);
		assertFalse(Files.exists(rf.populationFactsFile()));

		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		IllegalStateException missingEx = assertThrows(IllegalStateException.class,
				() -> PersonFactsGenerator.generate(rf, prop, 1L, 0.5, ref));
		assertTrue(missingEx.getMessage().contains(rf.populationFactsFile().toString()),
				"error message must name the missing population_facts.json path: " + missingEx.getMessage());
		assertFalse(Files.exists(rf.dir().resolve(".person_facts.started")),
				"missing population_facts.json must stop before claiming the step");

		// Once population_facts.json is present with matching seed, the step succeeds and records missing bike.<pref>.
		PopulationAccessor.writePopulationFacts(rf.populationFactsFile(), 1L, Map.of("13101", 0));
		PersonFactsGenerator.Result res = PersonFactsGenerator.generate(rf, prop, 1L, 0.5, ref);
		assertEquals(Map.of("13101", 0), res.rowsWithoutHomePoint());
		assertEquals(List.of(13), res.bicycleRateMissing());
		List<PersonRow> pRows = PersonsTableAccessor.readPersons(rf.personsFile("13101"));
		assertEquals(1, pRows.size());
		assertEquals(0, pRows.get(0).bicycle);
		assertEquals("work", pRows.get(0).anchorType);
		assertNotNull(pRows.get(0).anchorLon);
		assertNotNull(pRows.get(0).anchorLat);
		assertNotNull(pRows.get(0).anchorGcode);
		assertTrue(pRows.get(0).anchorGcode.matches("[0-9]{5}"));

		RunFolder rfMismatch = initAndRunPopulation(tmp, "run_seed_mismatch", FIXTURE_CENSUS.resolve("kajiwara"), 1L);
		assertThrows(IllegalStateException.class,
				() -> PersonFactsGenerator.generate(rfMismatch, baseFixtureProps(rfMismatch.dir()), 2L, 0.5, ref));
	}

	@Test
	public void load_reference_data_does_not_require_mnl_files(@TempDir Path tmp) throws IOException, FactoryException {
		Path procNoMnl = tmp.resolve("proc_no_mnl");
		Files.createDirectories(procNoMnl);
		for (String name : new String[]{
				"base_station.csv", "city_boundary.csv", "city_census_od.csv",
				"city_hospital.csv", "city_restaurant.csv", "city_retail.csv",
				"city_pre_school.csv", "city_school.csv", "mesh_ecensus.csv",
				"city_tatemono.csv"}) {
			Files.copy(FIXTURE_PROC.resolve(name), procNoMnl.resolve(name));
		}
		assertFalse(Files.exists(procNoMnl.resolve("mnl")));

		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(procNoMnl);
		assertNotNull(ref.country().getCity("13101"));
		assertNotNull(ref.odAccessor());
	}

	@Test
	public void anchor_gcode_written_for_worker_work_at_home_pupil_and_person_without_anchor(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rf = initAndRunPopulation(tmp, "run_anchor_gcode", FIXTURE_CENSUS.resolve("kajiwara"), 1L);
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, baseFixtureProps(rf.dir()), 1L, 1.0, ref);

		boolean sawOutOfHomeWorker = false;
		boolean sawWorkAtHomeWorker = false;
		boolean sawPupil = false;
		boolean sawNoAnchor = false;

		for (String gcode : new String[]{"13101", "13102"}) {
			Map<String, HouseholdRow> households = PersonsTableAccessor.readHouseholds(rf.householdsFile(gcode));
			List<PersonRow> persons = PersonsTableAccessor.readPersons(rf.personsFile(gcode));
			List<String> lines = Files.readAllLines(rf.personsFile(gcode), StandardCharsets.UTF_8);
			assertEquals(persons.size() + 1, lines.size());
			String[] header = lines.get(0).split(",", -1);
			assertEquals("anchor_lat", header[12]);
			assertEquals("anchor_gcode", header[13]);
			assertEquals("weight", header[14]);

			for (int i = 0; i < persons.size(); i++) {
				PersonRow p = persons.get(i);
				String[] c = lines.get(i + 1).split(",", -1);
				assertEquals(15, c.length);
				if (p.anchorType == null) {
					assertNull(p.anchorLon);
					assertNull(p.anchorLat);
					assertNull(p.anchorGcode);
					assertEquals("", c[10]);
					assertEquals("", c[11]);
					assertEquals("", c[12]);
					assertEquals("", c[13]);
					sawNoAnchor = true;
				} else {
					assertNotNull(p.anchorGcode);
					assertTrue("13101".equals(p.anchorGcode) || "13102".equals(p.anchorGcode),
							"unexpected anchor_gcode: " + p.anchorGcode);
					assertEquals(p.anchorGcode, c[13]);
					if ("work".equals(p.anchorType)) {
						HouseholdRow hh = households.get(p.householdId);
						boolean atHome = PointFormat.lonLat(p.anchorLon).equals(PointFormat.lonLat(hh.homeLon))
								&& PointFormat.lonLat(p.anchorLat).equals(PointFormat.lonLat(hh.homeLat));
						if (atHome) {
							assertEquals(p.gcode, p.anchorGcode,
									"work-at-home worker must record home gcode in anchor_gcode");
							sawWorkAtHomeWorker = true;
						} else {
							sawOutOfHomeWorker = true;
						}
					} else if ("school".equals(p.anchorType)) {
						sawPupil = true;
					}
				}
			}
		}

		assertTrue(sawOutOfHomeWorker, "expected an out-of-home worker with anchor_gcode");
		assertTrue(sawWorkAtHomeWorker, "expected a work-at-home worker with home gcode in anchor_gcode");
		assertTrue(sawPupil, "expected a pupil with school municipality in anchor_gcode");
		assertTrue(sawNoAnchor, "expected a person without an anchor with empty anchor_gcode");

		// PersonRow rejects mismatched nullness and non-5-digit anchor_gcode values.
		assertThrows(IllegalArgumentException.class, () -> new PersonRow(
				13101000000101L, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
				"work", 139.75, 35.68, null, 1.0));
		assertThrows(IllegalArgumentException.class, () -> new PersonRow(
				13101000000101L, "13101_1", "13101", 35, 1, 35, "head", 23, 0, 0,
				null, null, null, "13101", 1.0));
		for (String bad : new String[]{"1310", "131010", "1310a"}) {
			assertThrows(IllegalArgumentException.class, () -> new PersonRow(
					13101000000101L, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
					"work", 139.75, 35.68, bad, 1.0));
		}
	}

	@Test
	public void missing_rows_without_home_point_entry_stops_before_writing_or_claiming(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rf = initAndRunPopulation(tmp, "run_missing_muni_facts", FIXTURE_CENSUS.resolve("kajiwara"), 1L);
		// Fixture contains 13101 and 13102; rewrite population_facts.json omitting 13102.
		Files.delete(rf.populationFactsFile());
		PopulationAccessor.writePopulationFacts(rf.populationFactsFile(), 1L, Map.of("13101", 0));

		Properties prop = baseFixtureProps(rf.dir());
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		IllegalStateException ex = assertThrows(IllegalStateException.class,
				() -> PersonFactsGenerator.generate(rf, prop, 1L, 0.5, ref));
		assertTrue(ex.getMessage().contains("13102"),
				"error message must name missing municipality 13102: " + ex.getMessage());
		assertFalse(Files.exists(rf.dir().resolve(".person_facts.started")),
				"missing municipality entry must stop before creating person_facts marker");
		assertFalse(Files.exists(rf.dir().resolve("tables").resolve("households")),
				"must not create tables/households before input validation succeeds");
		assertFalse(Files.exists(rf.dir().resolve("tables").resolve("persons")),
				"must not create tables/persons before input validation succeeds");
		assertFalse(Files.exists(rf.householdsFile("13101")));
		assertFalse(Files.exists(rf.householdsFile("13102")));
		assertFalse(Files.exists(rf.personsFile("13101")));
		assertFalse(Files.exists(rf.personsFile("13102")));
		assertFalse(Files.exists(rf.personFactsFile()));

		// Once population_facts.json includes both municipalities, the same run folder can run cleanly.
		Files.delete(rf.populationFactsFile());
		PopulationAccessor.writePopulationFacts(rf.populationFactsFile(), 1L, Map.of("13101", 0, "13102", 0));
		PersonFactsGenerator.Result res = PersonFactsGenerator.generate(rf, prop, 1L, 0.5, ref);
		assertEquals(Map.of("13101", 0, "13102", 0), res.rowsWithoutHomePoint());
		assertTrue(Files.exists(rf.householdsFile("13101")));
		assertTrue(Files.exists(rf.personsFile("13102")));
	}
}
