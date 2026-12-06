package pseudo.acs;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
	public void absent_school_reference_is_an_empty_table(@TempDir Path tmp) {
		Path missing = tmp.resolve("does_not_exist_primary_99.csv");
		SchoolRefAccessor acs = new SchoolRefAccessor();
		acs.load(missing.toString(), ELabor.PRIMARY_SCHOOL);
		assertNull(acs.getId(ELabor.PRIMARY_SCHOOL, "13101_1"));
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

		MkChainAccessor mk = new MkChainAccessor(proc.resolve("markov/fixture_trip_labor_male_prob.csv").toString());
		assertEquals9(mk.getProbs(8 * 3600, EPurpose.HOME));
	}

	private static void assertEquals9(List<Double> probs) {
		assertNotNull(probs);
		assertTrue(probs.size() == 9, "expected 9 transition probabilities, got " + probs.size());
	}
}
