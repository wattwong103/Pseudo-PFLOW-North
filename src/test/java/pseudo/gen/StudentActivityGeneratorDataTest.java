package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;
import pseudo.res.GMesh;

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
}
