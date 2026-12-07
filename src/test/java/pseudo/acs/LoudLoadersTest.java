package pseudo.acs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EPTCity;
import pseudo.res.EPurpose;
import pseudo.res.ETransition;

public class LoudLoadersTest {

	private static final Path FIXTURE = Paths.get("src", "test", "resources", "fixture_v33");

	private static Path writeTruncatedCopy(Path source, Path dest) throws IOException {
		List<String> lines = Files.readAllLines(source, StandardCharsets.UTF_8);
		assertTrue(lines.size() >= 2, "expected header + data row in " + source);
		String broken = lines.get(1).split(",")[0];
		String content = lines.get(0) + "\n" + broken + "\n";
		Files.writeString(dest, content, StandardCharsets.UTF_8);
		return dest;
	}

	private static void assertNamesFile(RuntimeException ex, Path file) {
		String fileName = file.getFileName().toString();
		String msg = ex.getMessage() == null ? "" : ex.getMessage();
		assertTrue(msg.contains(fileName),
				"expected exception message to name " + fileName + ", got: " + msg);
	}

	@Test
	public void labor_loader_throws_on_truncated_row(@TempDir Path tmp) throws IOException {
		Path broken = writeTruncatedCopy(
				FIXTURE.resolve("census/pre_labor_rate.csv"),
				tmp.resolve("broken_pre_labor_rate.csv"));
		RuntimeException ex = assertThrows(RuntimeException.class,
				() -> new LaborAccessor(broken.toString()));
		assertNamesFile(ex, broken);
	}

	@Test
	public void holiday_loader_throws_on_truncated_row(@TempDir Path tmp) throws IOException {
		Path broken = writeTruncatedCopy(
				FIXTURE.resolve("census/pre_holiday_rate.csv"),
				tmp.resolve("broken_pre_holiday_rate.csv"));
		RuntimeException ex = assertThrows(RuntimeException.class,
				() -> new HolydayAccessor(broken.toString()));
		assertNamesFile(ex, broken);
	}

	@Test
	public void education_loader_throws_on_truncated_row(@TempDir Path tmp) throws IOException {
		Path broken = writeTruncatedCopy(
				FIXTURE.resolve("census/pre_enrollment_rate.csv"),
				tmp.resolve("broken_pre_enrollment_rate.csv"));
		RuntimeException ex = assertThrows(RuntimeException.class,
				() -> new EducationAccessor(broken.toString()));
		assertNamesFile(ex, broken);
	}

	@Test
	public void school_ref_loader_throws_on_truncated_row(@TempDir Path tmp) throws IOException {
		Path broken = writeTruncatedCopy(
				FIXTURE.resolve("processing/school/primary_13.csv"),
				tmp.resolve("broken_primary_13.csv"));
		SchoolRefAccessor acs = new SchoolRefAccessor();
		RuntimeException ex = assertThrows(RuntimeException.class,
				() -> acs.load(broken.toString(), ELabor.PRIMARY_SCHOOL));
		assertNamesFile(ex, broken);
	}

	@Test
	public void school_ref_loader_refuses_non_five_digit_gcodes(@TempDir Path tmp) throws IOException {
		Path shortGcode = tmp.resolve("short_gcode_primary_01.csv");
		Files.writeString(shortGcode,
				"household_id,gcode,lon,lat\n"
						+ "13101_1,13101,139.7315000,35.6872000\n"
						+ "01101_1,1101,141.3545000,43.0618000\n",
				StandardCharsets.UTF_8);
		SchoolRefAccessor acs = new SchoolRefAccessor();
		IllegalArgumentException exShort = assertThrows(IllegalArgumentException.class,
				() -> acs.load(shortGcode.toString(), ELabor.PRIMARY_SCHOOL));
		assertNamesFile(exShort, shortGcode);
		assertTrue(exShort.getMessage().contains("line 3"),
				"expected exception message to name line 3, got: " + exShort.getMessage());

		Path floatGcode = tmp.resolve("float_gcode_secondary_13.csv");
		Files.writeString(floatGcode,
				"household_id,gcode,lon,lat\n"
						+ "13101_1,13101.0,139.7315000,35.6872000\n",
				StandardCharsets.UTF_8);
		IllegalArgumentException exFloat = assertThrows(IllegalArgumentException.class,
				() -> acs.load(floatGcode.toString(), ELabor.SECONDARY_SCHOOL));
		assertNamesFile(exFloat, floatGcode);
		assertTrue(exFloat.getMessage().contains("line 2"),
				"expected exception message to name line 2, got: " + exFloat.getMessage());

		Path leadingZero = tmp.resolve("leading_zero_primary_01.csv");
		Files.writeString(leadingZero,
				"household_id,gcode,lon,lat\n"
						+ "01101_1,01101,141.3545000,43.0618000\n",
				StandardCharsets.UTF_8);
		acs.load(leadingZero.toString(), ELabor.PRIMARY_SCHOOL);
		assertNotNull(acs.getId(ELabor.PRIMARY_SCHOOL, "01101_1"));
		assertEquals("01101", acs.getId(ELabor.PRIMARY_SCHOOL, "01101_1").getGcode());
	}

	@Test
	public void absent_school_reference_is_an_empty_table(@TempDir Path tmp) {
		Path missing = tmp.resolve("does_not_exist_primary_99.csv");
		SchoolRefAccessor acs = new SchoolRefAccessor();
		acs.load(missing.toString(), ELabor.PRIMARY_SCHOOL);
		assertNull(acs.getId(ELabor.PRIMARY_SCHOOL, "13101_1"));
	}

	@Test
	public void unreadable_school_reference_parent_throws(@TempDir Path tmp) throws IOException {
		assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
		assumeTrue(!"root".equals(System.getProperty("user.name")));

		Path lockedDir = tmp.resolve("locked_school_dir");
		Files.createDirectories(lockedDir);
		Path target = lockedDir.resolve("primary_13.csv");
		Files.copy(FIXTURE.resolve("processing/school/primary_13.csv"), target);

		Files.setPosixFilePermissions(lockedDir, Collections.emptySet());
		try {
			SchoolRefAccessor acs = new SchoolRefAccessor();
			UncheckedIOException ex = assertThrows(UncheckedIOException.class,
					() -> acs.load(target.toString(), ELabor.PRIMARY_SCHOOL));
			assertNamesFile(ex, target);
		} finally {
			Files.setPosixFilePermissions(lockedDir, PosixFilePermissions.fromString("rwxr-xr-x"));
		}
	}

	@Test
	public void mnl_param_loader_throws_on_truncated_row(@TempDir Path tmp) throws IOException {
		Path broken = writeTruncatedCopy(
				FIXTURE.resolve("processing/mnl/labor_params.csv"),
				tmp.resolve("broken_labor_params.csv"));
		MNLParamAccessor acs = new MNLParamAccessor();
		RuntimeException ex = assertThrows(RuntimeException.class,
				() -> acs.add(broken.toString(), ELabor.WORKER));
		assertNamesFile(ex, broken);
	}

	@Test
	public void mode_loader_throws_on_truncated_row(@TempDir Path tmp) throws IOException {
		Path broken = writeTruncatedCopy(
				FIXTURE.resolve("processing/act_transport.csv"),
				tmp.resolve("broken_act_transport.csv"));
		RuntimeException ex = assertThrows(RuntimeException.class,
				() -> new ModeAccessor(broken.toString()));
		assertNamesFile(ex, broken);
	}

	@Test
	public void census_od_loader_throws_on_truncated_row(@TempDir Path tmp) throws IOException {
		Country country = new Country();
		DataAccessor.loadCityData(FIXTURE.resolve("processing/city_boundary.csv").toString(), country);
		Path broken = writeTruncatedCopy(
				FIXTURE.resolve("processing/city_census_od.csv"),
				tmp.resolve("broken_city_census_od.csv"));
		RuntimeException ex = assertThrows(RuntimeException.class,
				() -> new CensusODAccessor(broken.toString(), country));
		assertNamesFile(ex, broken);
	}

	@Test
	public void trailing_empty_nan_and_header_only_inputs_throw(@TempDir Path tmp) throws IOException {
		// Trailing empty column in MNL params must not be silently dropped by split.
		Path mnlTrailing = tmp.resolve("trailing_mnl.csv");
		Files.writeString(mnlTrailing,
				"c,t,b0,b1,b2,b3,b4,b5,b6,b7\n1,100,-2.5,0.05,0.40,-0.10,0.02,0.15,0.20,\n",
				StandardCharsets.UTF_8);
		MNLParamAccessor mnl = new MNLParamAccessor();
		assertNamesFile(assertThrows(IllegalArgumentException.class,
				() -> mnl.add(mnlTrailing.toString(), ELabor.WORKER)), mnlTrailing);

		// NaN rate in HolydayAccessor must throw.
		Path nanHoliday = tmp.resolve("nan_holiday.csv");
		Files.writeString(nanHoliday, "pref,gender,idx,pct\n13,1,0,NaN\n", StandardCharsets.UTF_8);
		assertNamesFile(assertThrows(IllegalArgumentException.class,
				() -> new HolydayAccessor(nanHoliday.toString())), nanHoliday);

		// Enrolment shares summing above 1.0 must throw.
		Path badEdu = tmp.resolve("bad_edu.csv");
		Files.writeString(badEdu, "pref,name,m4,f4,m2,f2\n13,x,0.7,0.3,0.5,0.2\n", StandardCharsets.UTF_8);
		assertNamesFile(assertThrows(IllegalArgumentException.class,
				() -> new EducationAccessor(badEdu.toString())), badEdu);

		// Header-only required CSV must throw.
		Path headerOnlyLabor = tmp.resolve("header_only_labor.csv");
		Files.writeString(headerOnlyLabor, "gcode,pref,gender,band,w,j,n\n", StandardCharsets.UTF_8);
		assertNamesFile(assertThrows(IllegalArgumentException.class,
				() -> new LaborAccessor(headerOnlyLabor.toString())), headerOnlyLabor);

		// Non-UTF8 (Shift-JIS) bytes in unused label column of EducationAccessor stay readable.
		Path sjisEdu = tmp.resolve("sjis_edu.csv");
		byte[] rawBytes = new byte[]{
				'p', ',', 'n', ',', 'a', ',', 'b', ',', 'c', ',', 'd', '\n',
				'1', '3', ',', (byte) 0x93, (byte) 0x8C, ',', '0', '.', '4', ',', '0', '.', '4', ',', '0', '.', '2', ',', '0', '.', '2', '\n'
		};
		Files.write(sjisEdu, rawBytes);
		EducationAccessor eduOk = new EducationAccessor(sjisEdu.toString());
		assertNotNull(eduOk.get(13));
	}

	@Test
	public void fixture_loads_cleanly_through_all_accessors() throws Exception {
		LaborAccessor labor = new LaborAccessor(FIXTURE.resolve("census/pre_labor_rate.csv").toString());
		assertNotNull(labor.get("13101"));
		assertNotNull(labor.get("13102"));

		HolydayAccessor holiday = new HolydayAccessor(FIXTURE.resolve("census/pre_holiday_rate.csv").toString());
		assertNotNull(holiday.get(13));

		EducationAccessor education = new EducationAccessor(FIXTURE.resolve("census/pre_enrollment_rate.csv").toString());
		assertNotNull(education.get(13));

		Path proc = FIXTURE.resolve("processing");
		Country country = new Country();
		country.setStation(DataAccessor.loadLocationData(proc.resolve("base_station.csv").toString()));
		DataAccessor.loadCityData(proc.resolve("city_boundary.csv").toString(), country);
		CensusODAccessor od = new CensusODAccessor(proc.resolve("city_census_od.csv").toString(), country);
		assertNotNull(od.get(CensusODAccessor.EType.COMMUTER, "13101"));
		assertNotNull(od.get(CensusODAccessor.EType.STUDENT, "13101"));

		DataAccessor.loadHospitalData(proc.resolve("city_hospital.csv").toString(), country);
		DataAccessor.loadRestaurantData(proc.resolve("city_restaurant.csv").toString(), country);
		DataAccessor.loadRetailData(proc.resolve("city_retail.csv").toString(), country);
		DataAccessor.loadPreSchoolData(proc.resolve("city_pre_school.csv").toString(), country);
		DataAccessor.loadSchoolData(proc.resolve("city_school.csv").toString(), country);
		DataAccessor.loadEconomicCensus(proc.resolve("mesh_ecensus.csv").toString(), country);
		DataAccessor.loadZenrinTatemono(proc.resolve("city_tatemono.csv").toString(), country, 1);

		MNLParamAccessor mnl = new MNLParamAccessor();
		mnl.add(proc.resolve("mnl/labor_params.csv").toString(), ELabor.WORKER);
		mnl.add(proc.resolve("mnl/nolabor_params.csv").toString(), ELabor.NO_LABOR);
		mnl.add(proc.resolve("mnl/student1_params.csv").toString(), ELabor.PRIMARY_SCHOOL);
		mnl.add(proc.resolve("mnl/student2_params.csv").toString(), ELabor.HIGH_SCHOOL);
		assertNotNull(mnl.get(ELabor.WORKER, ECity.UPPER10, ETransition.SHOPPING));

		SchoolRefAccessor schoolRef = new SchoolRefAccessor();
		schoolRef.load(proc.resolve("school/primary_13.csv").toString(), ELabor.PRIMARY_SCHOOL);
		schoolRef.load(proc.resolve("school/secondary_13.csv").toString(), ELabor.SECONDARY_SCHOOL);
		assertNotNull(schoolRef.getId(ELabor.PRIMARY_SCHOOL, "13101_1"));

		ModeAccessor mode = new ModeAccessor(proc.resolve("act_transport.csv").toString());
		assertNotNull(mode.get(EPTCity.BIG3, EGender.MALE, EPurpose.OFFICE, 35, 2500.0));
		assertNotNull(mode.get(EPTCity.NO_BIG3, EGender.FEMALE, EPurpose.SHOPPING, 42, 1200.0));

		MkChainAccessor mk = new MkChainAccessor(proc.resolve("markov/fixture_trip_labor_male_prob.csv").toString());
		assertEquals9(mk.getProbs(8 * 3600, EPurpose.HOME));
	}

	private static void assertEquals9(List<Double> probs) {
		assertNotNull(probs);
		assertTrue(probs.size() == 9, "expected 9 transition probabilities, got " + probs.size());
	}
}
