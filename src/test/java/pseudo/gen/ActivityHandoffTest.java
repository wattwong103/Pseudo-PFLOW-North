package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import pseudo.acs.ActivityHandoffAccessor;
import pseudo.acs.ActivityHandoffAccessor.ActivityRow;
import pseudo.acs.ActivityHandoffAccessor.PersonDayInput;
import pseudo.acs.HolydayAccessor;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.core.PointFormat;
import pseudo.core.RunFolder;

public class ActivityHandoffTest {

	private static final Path FIXTURE_CENSUS = Paths.get("src", "test", "resources", "fixture_v33", "census");
	private static final Set<String> VALID_PLACE_KINDS = Set.of(
			"home", "work", "school", "shop", "restaurant", "hospital", "building");

	@Test
	public void times_stay_inside_their_slot_and_in_order_and_are_not_all_on_quarter_hours(
			@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_slot_jitter");
		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		ActivityGenerator.generate(rf, ActivityStreamsTest.fixtureProps(rf.dir(), 1L, 4), 1L, holyday);

		boolean sawOffQuarterHour = false;
		int totalMovedRows = 0;

		for (String gcode : new String[]{"13101", "13102"}) {
			List<PersonDayInput> days = ActivityHandoffAccessor.read(
					rf.activitiesFile(1L, gcode), rf.daysInFile(1L, gcode));
			assertFalse(days.isEmpty());
			for (PersonDayInput day : days) {
				List<ActivityRow> rows = day.activities();
				assertFalse(rows.isEmpty());
				assertEquals(1, rows.get(0).seq());
				assertEquals(0L, rows.get(0).transitionS());
				assertEquals(1, rows.get(0).purpose());
				assertEquals("home", rows.get(0).placeKind());
				assertEquals(0, rows.get(0).placeFallback());

				long prevTime = 0L;
				for (int i = 1; i < rows.size(); i++) {
					ActivityRow r = rows.get(i);
					assertEquals(i + 1, r.seq());
					long t = r.transitionS();
					assertTrue(t >= 10800L && t < 86400L,
							"transition_s after home must lie in [10800, 86400), got " + t);
					assertTrue(t > prevTime,
							"transition_s must strictly rise within a person: " + prevTime + " -> " + t);
					assertTrue(VALID_PLACE_KINDS.contains(r.placeKind()),
							"unexpected place_kind: " + r.placeKind());
					if (t % 900L != 0L) {
						sawOffQuarterHour = true;
					}
					prevTime = t;
					totalMovedRows++;
				}
			}
		}

		assertTrue(totalMovedRows > 0, "expected non-home activities in fixture");
		assertTrue(sawOffQuarterHour, "slot-interior jitter must produce times not all on quarter-hour boundaries");
	}

	@Test
	public void every_kept_person_has_a_days_row_and_a_home_row(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rf = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_every_person");
		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		ActivityGenerator.generate(rf, ActivityStreamsTest.fixtureProps(rf.dir(), 1L, 2), 1L, holyday);

		for (String gcode : new String[]{"13101", "13102"}) {
			Path actFile = rf.activitiesFile(1L, gcode);
			Path daysInFile = rf.daysInFile(1L, gcode);
			assertNoCrOrBom(actFile);
			assertNoCrOrBom(daysInFile);

			List<String> actLines = Files.readAllLines(actFile, StandardCharsets.UTF_8);
			List<String> daysLines = Files.readAllLines(daysInFile, StandardCharsets.UTF_8);
			assertEquals("person_id,seq,transition_s,purpose,lon,lat,place_kind,place_fallback", actLines.get(0));
			assertEquals("person_id,labor_today,dropped_activities", daysLines.get(0));

			Map<String, HouseholdRow> households = PersonsTableAccessor.readHouseholds(rf.householdsFile(gcode));
			List<PersonRow> persons = PersonsTableAccessor.readPersons(rf.personsFile(gcode));
			List<PersonDayInput> dayInputs = ActivityHandoffAccessor.read(actFile, daysInFile);

			assertEquals(persons.size(), dayInputs.size());
			assertEquals(persons.size() + 1, daysLines.size());

			for (int idx = 0; idx < persons.size(); idx++) {
				PersonRow p = persons.get(idx);
				PersonDayInput d = dayInputs.get(idx);
				HouseholdRow hh = households.get(p.householdId);
				assertEquals(p.personId, d.personId());
				ActivityRow first = d.activities().get(0);
				assertEquals(1, first.seq());
				assertEquals(0L, first.transitionS());
				assertEquals(1, first.purpose());
				assertEquals(PointFormat.lonLat(hh.homeLon), PointFormat.lonLat(first.lon()));
				assertEquals(PointFormat.lonLat(hh.homeLat), PointFormat.lonLat(first.lat()));
				assertEquals("home", first.placeKind());
				assertEquals(0, first.placeFallback());
			}
		}

		Path countsFile = rf.activityCountsFile(1L);
		assertTrue(Files.isRegularFile(countsFile));
		assertNoCrOrBom(countsFile);
		String countsJson = Files.readString(countsFile, StandardCharsets.UTF_8);
		assertTrue(countsJson.contains("\"13101\""));
		assertTrue(countsJson.contains("\"13102\""));
		assertTrue(countsJson.contains("\"failures\""));
		assertTrue(countsJson.contains("\"failures_by_car_access\""));
		assertTrue(countsJson.contains("\"notes\""));
	}

	@Test
	public void handoff_round_trips(@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_rt");
		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		ActivityGenerator.generate(rf, ActivityStreamsTest.fixtureProps(rf.dir(), 1L, 2), 1L, holyday);

		for (String gcode : new String[]{"13101", "13102"}) {
			Path origAct = rf.activitiesFile(1L, gcode);
			Path origDays = rf.daysInFile(1L, gcode);
			List<PersonDayInput> readOnce = ActivityHandoffAccessor.read(origAct, origDays);

			Path copyAct = tmp.resolve("rt_activities_" + gcode + ".csv");
			Path copyDays = tmp.resolve("rt_daysin_" + gcode + ".csv");
			ActivityHandoffAccessor.write(copyAct, copyDays, readOnce);

			List<PersonDayInput> readTwice = ActivityHandoffAccessor.read(copyAct, copyDays);
			assertEquals(readOnce, readTwice);
			assertArrayEquals(Files.readAllBytes(origAct), Files.readAllBytes(copyAct));
			assertArrayEquals(Files.readAllBytes(origDays), Files.readAllBytes(copyDays));
		}
	}

	@Test
	public void two_runs_and_one_vs_eight_threads_give_byte_identical_handoff_files(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rfA = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_a_t1");
		RunFolder rfB = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_b_t1");
		RunFolder rfC = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_c_t8");

		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		ActivityGenerator.generate(rfA, ActivityStreamsTest.fixtureProps(rfA.dir(), 1L, 1), 1L, holyday);
		ActivityGenerator.generate(rfB, ActivityStreamsTest.fixtureProps(rfB.dir(), 1L, 1), 1L, holyday);
		ActivityGenerator.generate(rfC, ActivityStreamsTest.fixtureProps(rfC.dir(), 1L, 8), 1L, holyday);

		for (String gcode : new String[]{"13101", "13102"}) {
			assertArrayEquals(
					Files.readAllBytes(rfA.activitiesFile(1L, gcode)),
					Files.readAllBytes(rfB.activitiesFile(1L, gcode)));
			assertArrayEquals(
					Files.readAllBytes(rfA.activitiesFile(1L, gcode)),
					Files.readAllBytes(rfC.activitiesFile(1L, gcode)));

			assertArrayEquals(
					Files.readAllBytes(rfA.daysInFile(1L, gcode)),
					Files.readAllBytes(rfB.daysInFile(1L, gcode)));
			assertArrayEquals(
					Files.readAllBytes(rfA.daysInFile(1L, gcode)),
					Files.readAllBytes(rfC.daysInFile(1L, gcode)));
		}

		assertArrayEquals(
				Files.readAllBytes(rfA.activityCountsFile(1L)),
				Files.readAllBytes(rfB.activityCountsFile(1L)));
		assertArrayEquals(
				Files.readAllBytes(rfA.activityCountsFile(1L)),
				Files.readAllBytes(rfC.activityCountsFile(1L)));
	}

	@Test
	public void a_second_start_into_the_same_run_number_is_refused_and_second_day_succeeds(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rf = ActivityStreamsTest.prepareRunThroughPersonFacts(tmp, "run_refusal");
		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());

		byte[] hhBefore = Files.readAllBytes(rf.householdsFile("13101"));
		byte[] pBefore = Files.readAllBytes(rf.personsFile("13101"));

		ActivityGenerator.generate(rf, ActivityStreamsTest.fixtureProps(rf.dir(), 1L, 2), 1L, holyday);
		byte[] day1ActBefore = Files.readAllBytes(rf.activitiesFile(1L, "13101"));

		// Second start into runNumber = 1 is refused via claim marker.
		assertThrows(IllegalStateException.class, () ->
				ActivityGenerator.generate(rf, ActivityStreamsTest.fixtureProps(rf.dir(), 1L, 2), 1L, holyday));

		// runFromProperties (used by main) must ALSO fail fast on duplicate runNumber and bad settings
		// BEFORE attempting to load HolydayAccessor or ReferenceData from nonexistent paths.
		java.util.Properties dupRunProps = new java.util.Properties();
		dupRunProps.setProperty("v33.run.dir", rf.dir().toAbsolutePath().toString());
		dupRunProps.setProperty("v33.census.root", tmp.resolve("missing_census").toAbsolutePath().toString());
		dupRunProps.setProperty("inputDir", tmp.resolve("missing_input").toAbsolutePath().toString());
		dupRunProps.setProperty("run.number", "1");
		IllegalStateException dupEx = assertThrows(IllegalStateException.class, () ->
				ActivityGenerator.runFromProperties(dupRunProps, -1));
		assertTrue(dupEx.getMessage().contains("activities_1"));

		dupRunProps.setProperty("run.number", "99");
		dupRunProps.setProperty("activity.time.interval", "600");
		IllegalArgumentException badIntervalEx = assertThrows(IllegalArgumentException.class, () ->
				ActivityGenerator.runFromProperties(dupRunProps, -1));
		assertTrue(badIntervalEx.getMessage().contains("activity.time.interval"));

		Path emptyRunDir = tmp.resolve("empty_run");
		Files.createDirectories(emptyRunDir);
		Files.writeString(emptyRunDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		java.util.Properties emptyPersonsProps = new java.util.Properties();
		emptyPersonsProps.setProperty("v33.run.dir", emptyRunDir.toAbsolutePath().toString());
		emptyPersonsProps.setProperty("v33.census.root", tmp.resolve("missing_census").toAbsolutePath().toString());
		emptyPersonsProps.setProperty("inputDir", tmp.resolve("missing_input").toAbsolutePath().toString());
		emptyPersonsProps.setProperty("run.number", "1");
		IllegalStateException noPersonsEx = assertThrows(IllegalStateException.class, () ->
				ActivityGenerator.runFromProperties(emptyPersonsProps, -1));
		assertTrue(noPersonsEx.getMessage().contains("No persons files found"));

		// Direct write into existing files is also refused by CREATE_NEW.
		List<PersonDayInput> existing = ActivityHandoffAccessor.read(
				rf.activitiesFile(1L, "13101"), rf.daysInFile(1L, "13101"));
		assertThrows(UncheckedIOException.class, () ->
				ActivityHandoffAccessor.write(
						rf.activitiesFile(1L, "13101"), rf.daysInFile(1L, "13101"), existing));

		// Run number 2 on the SAME RunFolder succeeds cleanly without touching persons/households or day 1!
		ActivityGenerator.generate(rf, ActivityStreamsTest.fixtureProps(rf.dir(), 2L, 2), 2L, holyday);
		assertTrue(Files.isRegularFile(rf.activitiesFile(2L, "13101")));
		assertTrue(Files.isRegularFile(rf.daysInFile(2L, "13101")));
		assertTrue(Files.isRegularFile(rf.activityCountsFile(2L)));

		assertArrayEquals(hhBefore, Files.readAllBytes(rf.householdsFile("13101")));
		assertArrayEquals(pBefore, Files.readAllBytes(rf.personsFile("13101")));
		assertArrayEquals(day1ActBefore, Files.readAllBytes(rf.activitiesFile(1L, "13101")));
		assertNotEquals(
				Files.readString(rf.activitiesFile(1L, "13101"), StandardCharsets.UTF_8),
				Files.readString(rf.activitiesFile(2L, "13101"), StandardCharsets.UTF_8));
	}

	@Test
	public void disclosures_include_part_c_items() throws IOException {
		Path disclosuresPath = Paths.get("src", "main", "resources", "v33_disclosures.json");
		assertNoCrOrBom(disclosuresPath);
		String raw = Files.readString(disclosuresPath, StandardCharsets.UTF_8);
		assertTrue(raw.contains("\"pr\": \"S2c\""));
		for (String id : List.of("X2", "X4", "A2", "A3", "A4", "A7", "A8", "S7", "S9",
				"claim-5", "E1-dayoff", "E2-slot-jitter")) {
			assertTrue(raw.contains("\"id\": \"" + id + "\""),
					"missing Part C disclosure id in v33_disclosures.json: " + id);
		}
		List<String> badPaths = List.of("/" + "Users/", "H:" + "/Dropbox", "C:" + "/Users");
		for (String forbidden : badPaths) {
			assertFalse(raw.contains(forbidden), "machine path in disclosures: " + forbidden);
		}
	}

	private static void assertNoCrOrBom(Path file) throws IOException {
		byte[] bytes = Files.readAllBytes(file);
		assertFalse(bytes.length >= 3
				&& bytes[0] == (byte) 0xEF
				&& bytes[1] == (byte) 0xBB
				&& bytes[2] == (byte) 0xBF,
				"BOM present in " + file);
		String s = new String(bytes, StandardCharsets.UTF_8);
		assertFalse(s.contains("\r"), "CR present in " + file);
	}
}
