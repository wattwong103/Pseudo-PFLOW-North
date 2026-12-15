package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import pseudo.acs.CensusODAccessor;
import pseudo.acs.MNLParamAccessor;
import pseudo.acs.MkChainAccessor;
import pseudo.acs.SchoolRefAccessor;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;
import pseudo.res.GMesh;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EMarkov;

/**
 * The standalone StudentActivityGenerator.main loaded hospitals but not restaurants or retail,
 * which ActivityGenerator and the commuter and non-commuter mains load, so a standalone student
 * run had no eating or shopping destinations. main now loads them through loadShopData.
 */
public class StudentActivityGeneratorDataTest {

	@TempDir
	Path tmp;

	/** One Telepoint row: admin code in column 7, lon in 20 and lat in 21 (22 columns). */
	private static String telepointRow(String gcode, double lon, double lat) {
		String[] c = new String[22];
		java.util.Arrays.fill(c, "x");
		c[7] = gcode;
		c[20] = String.valueOf(lon);
		c[21] = String.valueOf(lat);
		return String.join(",", c) + "\n";
	}

	@Test
	public void studentMainLoadsRestaurantsAndRetailLikeTheOtherGenerators() throws Exception {
		String header = "h\n";
		Files.write(tmp.resolve("city_restaurant.csv"),
				(header + telepointRow("13101", 139.70, 35.68) + telepointRow("13101", 139.71, 35.69))
						.getBytes(StandardCharsets.UTF_8));
		Files.write(tmp.resolve("city_retail.csv"),
				(header + telepointRow("13101", 139.72, 35.67)).getBytes(StandardCharsets.UTF_8));
		Country country = new Country();
		City city = new City(country, "13101", EPTCity.BIG3, ECity.UPPER10, 10.0, 1.0, 1.0, new LonLat(139.70, 35.68));

		StudentActivityGenerator.loadShopData(tmp.toString() + "/", country);

		int restaurants = 0;
		int retail = 0;
		for (GMesh m : city.getMeshes()) {
			restaurants += m.getRestaurants().size();
			retail += m.getRetails().size();
		}
		assertEquals(2, restaurants, "city_restaurant.csv rows in the city");
		assertEquals(1, retail, "city_retail.csv rows in the city");
	}

	@Test
	public void high_school_reads_student1_when_the_setting_is_true() {
		assertEquals(EMarkov.STUDENT1, StudentActivityGenerator.typeMarkovFor(ELabor.HIGH_SCHOOL, true));
	}

	@Test
	public void high_school_reads_student2_when_the_setting_is_false() {
		assertEquals(EMarkov.STUDENT2, StudentActivityGenerator.typeMarkovFor(ELabor.HIGH_SCHOOL, false));
	}

	@Test
	public void college_and_junior_college_read_student2_either_way() {
		for (boolean flag : new boolean[] {true, false}) {
			assertEquals(EMarkov.STUDENT2, StudentActivityGenerator.typeMarkovFor(ELabor.COLLEGE, flag));
			assertEquals(EMarkov.STUDENT2, StudentActivityGenerator.typeMarkovFor(ELabor.JUNIOR_COLLEGE, flag));
			assertEquals(EMarkov.STUDENT1, StudentActivityGenerator.typeMarkovFor(ELabor.PRIMARY_SCHOOL, flag));
			assertEquals(EMarkov.STUDENT1, StudentActivityGenerator.typeMarkovFor(ELabor.SECONDARY_SCHOOL, flag));
		}
	}

	@Test
	public void a_table_set_without_the_setting_stops_the_run_naming_the_key() {
		Properties prop = new Properties();
		prop.setProperty("student1.includes.high_school.markov/other", "true");
		IllegalStateException e = assertThrows(IllegalStateException.class,
				() -> ActivityGenerator.student1IncludesHighSchool(prop, "markov/tokyo2018"));
		assertTrue(e.getMessage().contains("student1.includes.high_school.markov/tokyo2018"), e.getMessage());
	}

	@Test
	public void any_value_but_true_or_false_stops_the_run() {
		for (String bad : new String[] {"", "yes", "1", "TRUE", "True", "maybe"}) {
			Properties prop = new Properties();
			prop.setProperty("student1.includes.high_school.markov/x", bad);
			IllegalStateException e = assertThrows(IllegalStateException.class,
					() -> ActivityGenerator.student1IncludesHighSchool(prop, "markov/x"), "value '" + bad + "'");
			assertTrue(e.getMessage().contains("student1.includes.high_school.markov/x"), e.getMessage());
		}
		Properties ok = new Properties();
		ok.setProperty("student1.includes.high_school.markov/x", " true ");
		ok.setProperty("student1.includes.high_school.markov/y", "false");
		assertTrue(ActivityGenerator.student1IncludesHighSchool(ok, "markov/x"));
		assertEquals(false, ActivityGenerator.student1IncludesHighSchool(ok, "markov/y"));
	}

	@Test
	public void the_legacy_path_keeps_high_school_on_student2() {
		Properties prop = new Properties();
		prop.setProperty("student1.includes.high_school.markov/tokyo2018", "true");
		Map<EMarkov, Map<EGender, MkChainAccessor>> tables = new HashMap<>();
		StudentActivityGenerator legacy = new StudentActivityGenerator(
				new Country(), tables, new MNLParamAccessor(), (CensusODAccessor) null,
				new SchoolRefAccessor(), prop);
		assertEquals(EMarkov.STUDENT2, legacy.markovFor(ELabor.HIGH_SCHOOL),
				"the constructors without the flag never read the setting");
		StudentActivityGenerator flagged = new StudentActivityGenerator(
				new Country(), tables, new MNLParamAccessor(), (CensusODAccessor) null,
				new SchoolRefAccessor(), prop, true);
		assertEquals(EMarkov.STUDENT1, flagged.markovFor(ELabor.HIGH_SCHOOL));
		assertEquals(EMarkov.STUDENT2, flagged.markovFor(ELabor.COLLEGE));
	}

	@Test
	public void every_table_set_in_the_shipped_config_has_the_setting() throws Exception {
		Properties prop = new Properties();
		try (java.io.InputStream in = StudentActivityGeneratorDataTest.class.getClassLoader()
				.getResourceAsStream("config.properties")) {
			assertNotNull(in, "config.properties must be on the classpath");
			prop.load(in);
		}
		String prefix = "student1.includes.high_school.";
		Set<String> sets = new HashSet<>();
		for (int n = 1; n <= 47; n++) {
			String v = prop.getProperty("pref." + n);
			assertNotNull(v, "pref." + n);
			sets.add(v.trim());
		}
		for (String set : sets) {
			String v = prop.getProperty(prefix + set);
			assertNotNull(v, "missing " + prefix + set);
			assertTrue(v.trim().equals("true") || v.trim().equals("false"), prefix + set + "=" + v);
		}
		for (String name : prop.stringPropertyNames()) {
			if (name.startsWith(prefix)) {
				assertTrue(sets.contains(name.substring(prefix.length())), name + " names a set no prefecture uses");
			}
		}
		assertEquals(sets.size(), prop.stringPropertyNames().stream().filter(k -> k.startsWith(prefix)).count());
	}
}
