package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import pseudo.acs.ActivityHandoffAccessor;
import pseudo.acs.ActivityHandoffAccessor.ActivityRow;
import pseudo.acs.ActivityHandoffAccessor.PersonDayInput;
import pseudo.acs.EducationAccessor;
import pseudo.acs.HolydayAccessor;
import pseudo.acs.LaborAccessor;
import pseudo.gen.ActivityGenerator;
import pseudo.pre.PersonFactsGenerator;
import pseudo.pre.PopulationGenerator;
import pseudo.res.GLonLat;

public class DayTypeTest {

	private static final Path CODES_JSON = Paths.get(
			"src", "scripts", "ppflow_tables_v1", "codes.json");
	private static final Path FIXTURE_ROOT = Paths.get("src", "test", "resources", "fixture_v33");
	private static final Path FIXTURE_CENSUS = FIXTURE_ROOT.resolve("census");
	private static final Path FIXTURE_PROC = FIXTURE_ROOT.resolve("processing");

	private static final GLonLat HOME = new GLonLat(139.7400000, 35.6800000, "13101");
	private static final GLonLat PLACE_A = new GLonLat(139.7500000, 35.6850000, "13101");
	private static final GLonLat PLACE_B = new GLonLat(139.7600000, 35.6900000, "13101");
	private static final GLonLat PLACE_C = new GLonLat(139.7700000, 35.6950000, "13101");

	private static Stay stay(int purpose, GLonLat point, String kind) {
		return new Stay(purpose, point, kind, 0, 0L, 3600L);
	}

	private static Set<Integer> allowedDayTypeCodes() throws IOException {
		String json = Files.readString(CODES_JSON, StandardCharsets.UTF_8);
		int idx = json.indexOf("\"day_type\"");
		assertTrue(idx >= 0, "day_type block missing in codes.json");
		int open = json.indexOf('{', idx);
		int close = json.indexOf('}', open);
		String block = json.substring(open + 1, close);
		Matcher m = Pattern.compile("\"(-?[0-9]+)\"\\s*:").matcher(block);
		Set<Integer> codes = new HashSet<>();
		while (m.find()) {
			codes.add(Integer.parseInt(m.group(1)));
		}
		return codes;
	}

	@Test
	public void day_type_of_home_work_home_is_2() {
		List<Stay> stays = List.of(
				stay(1, HOME, "home"),
				stay(2, PLACE_A, "work"),
				stay(1, HOME, "home"));
		assertEquals(2, DayType.of(stays));
	}

	@Test
	public void day_type_uses_points_not_purposes() {
		List<Stay> stays = List.of(
				stay(1, HOME, "home"),
				stay(2, PLACE_A, "work"),
				stay(500, PLACE_A, "work"),
				stay(1, HOME, "home"));
		assertEquals(2, DayType.of(stays));
	}

	@Test
	public void stays_in_a_row_at_one_place_count_once() {
		List<Stay> stays = List.of(
				stay(1, HOME, "home"),
				stay(100, PLACE_A, "shop"),
				stay(200, new GLonLat(139.75000004, 35.68500004, "13101"), "restaurant"),
				stay(1, HOME, "home"));
		assertEquals(2, DayType.of(stays));
	}

	@Test
	public void a_six_stay_day_with_four_places_is_6() {
		// home, A, B, home, C, home -> 1, 2, 3, 1, 4, 1 -> 6 (engine compress would give 1, 2, 3, 1, 5, 1 -> 11)
		List<Stay> stays = List.of(
				stay(1, HOME, "home"),
				stay(2, PLACE_A, "work"),
				stay(500, PLACE_B, "building"),
				stay(1, HOME, "home"),
				stay(100, PLACE_C, "shop"),
				stay(1, HOME, "home"));
		assertEquals(6, DayType.of(stays));
	}

	@Test
	public void a_seven_stay_day_home_a_home_b_home_c_home_is_8() {
		// home, A, home, B, home, C, home -> 1, 2, 1, 3, 1, 4, 1 -> 8 (engine compress would give 15)
		List<Stay> stays = List.of(
				stay(1, HOME, "home"),
				stay(2, PLACE_A, "work"),
				stay(1, HOME, "home"),
				stay(100, PLACE_B, "shop"),
				stay(1, HOME, "home"),
				stay(200, PLACE_C, "restaurant"),
				stay(1, HOME, "home"));
		assertEquals(8, DayType.of(stays));
	}

	@Test
	public void work_at_the_home_point_and_nothing_else_is_1() {
		List<Stay> stays = List.of(
				stay(1, HOME, "home"),
				stay(2, new GLonLat(HOME.getLon(), HOME.getLat(), "13101"), "home"),
				stay(1, HOME, "home"));
		assertEquals(1, DayType.of(stays));
	}

	@Test
	public void day_type_is_minus_1_when_the_day_ends_elsewhere() {
		List<Stay> stays = List.of(
				stay(1, HOME, "home"),
				stay(2, PLACE_A, "work"));
		assertEquals(-1, DayType.of(stays));
		assertEquals(-1, DayType.of(List.of()));
	}

	@Test
	public void every_day_type_the_fixture_gives_is_a_code_of_codes_json(@TempDir Path tmp)
			throws IOException, FactoryException {
		Set<Integer> allowed = allowedDayTypeCodes();
		assertEquals(Set.of(-1, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 99), allowed);

		Path runDir = tmp.resolve("run_day_types");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);

		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		prop.setProperty("v33.census.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		prop.setProperty("legacy.stat.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		prop.setProperty("inputDir", FIXTURE_PROC.toAbsolutePath().toString() + "/");
		prop.setProperty("population.seed", "1");
		prop.setProperty("sampling.fraction", "1.0");
		prop.setProperty("car.13", "0.220");
		prop.setProperty("bike.13", "0.194");
		prop.setProperty("school.max.distance", "5000");
		prop.setProperty("pref.13", "markov/fixture");
		prop.setProperty("student1.includes.high_school.markov/fixture", "false");
		prop.setProperty("numThreads", "2");

		RunFolder rf = RunFolder.open(prop);
		LaborAccessor labor = new LaborAccessor(FIXTURE_CENSUS.resolve("pre_labor_rate.csv").toString());
		EducationAccessor edu = new EducationAccessor(FIXTURE_CENSUS.resolve("pre_enrollment_rate.csv").toString());
		PopulationGenerator.generate(FIXTURE_CENSUS.resolve("kajiwara"), rf, 1L, labor, edu);

		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, prop, 1L, 1.0, ref);

		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		int checkedDays = 0;
		for (long runNum = 1L; runNum <= 3L; runNum++) {
			ActivityGenerator.generate(rf, prop, runNum, holyday, ref, FIXTURE_PROC, -1);
			for (String gcode : new String[]{"13101", "13102"}) {
				List<PersonDayInput> days = ActivityHandoffAccessor.read(
						rf.activitiesFile(runNum, gcode), rf.daysInFile(runNum, gcode));
				assertFalse(days.isEmpty());
				for (PersonDayInput d : days) {
					List<Stay> stays = new ArrayList<>();
					for (ActivityRow a : d.activities()) {
						stays.add(new Stay(
								a.purpose(),
								new GLonLat(a.lon(), a.lat(), gcode),
								a.placeKind(),
								a.placeFallback(),
								a.transitionS(),
								86400L));
					}
					PersonDay pd = new PersonDay(d.personId(), d.laborToday(), d.droppedActivities(), stays, List.of());
					pd.normalise();
					int dt = DayType.of(pd.stays());
					assertTrue(allowed.contains(dt),
							"day_type " + dt + " is not in codes.json for person " + d.personId());
					checkedDays++;
				}
			}
		}
		assertTrue(checkedDays > 0);
	}
}
