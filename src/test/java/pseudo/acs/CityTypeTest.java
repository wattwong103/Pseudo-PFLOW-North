package pseudo.acs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pseudo.res.Country;
import pseudo.res.EPTCity;

public class CityTypeTest {

	@Test
	public void t_is_metro_and_f_is_not(@TempDir Path tmp) throws IOException {
		Path csv = tmp.resolve("city_boundary.csv");
		Files.writeString(
				csv,
				"gcode,daitoshi,pop,area,pop_ratio,office_ratio,lon,lat\n"
						+ "13121,t,690000,53.25,12957.7,18000.0,139.8044,35.7750\n"
						+ "01202,f,250000,677.8,368.8,500.0,140.7288,41.7687\n",
				StandardCharsets.UTF_8);

		Country country = new Country();
		DataAccessor.loadCityData(csv.toString(), country);

		assertNotNull(country.getCity("13121"));
		assertNotNull(country.getCity("01202"));
		assertEquals(EPTCity.BIG3, country.getCity("13121").getPTType());
		assertEquals(EPTCity.NO_BIG3, country.getCity("01202").getPTType());
	}

	@Test
	public void other_flag_values_stop_the_load(@TempDir Path tmp) throws IOException {
		String[] badFlags = {"true", "false", "1", "0", "", "T", "F", " t"};
		for (String bad : badFlags) {
			Path csv = tmp.resolve("city_boundary_" + bad.hashCode() + ".csv");
			Files.writeString(
					csv,
					"gcode,daitoshi,pop,area,pop_ratio,office_ratio,lon,lat\n"
							+ "13121,t,690000,53.25,12957.7,18000.0,139.8044,35.7750\n"
							+ "13122," + bad + ",600000,34.60,17341.0,15000.0,139.8684,35.7434\n",
					StandardCharsets.UTF_8);

			Country country = new Country();
			RuntimeException ex = assertThrows(
					RuntimeException.class,
					() -> DataAccessor.loadCityData(csv.toString(), country),
					"Expected loadCityData to reject metro flag '" + bad + "'");
			assertTrue(
					ex.getMessage() != null && ex.getMessage().contains("3"),
					"Expected exception message to name row 3 for flag '" + bad + "', got: " + ex.getMessage());
		}
	}
}
