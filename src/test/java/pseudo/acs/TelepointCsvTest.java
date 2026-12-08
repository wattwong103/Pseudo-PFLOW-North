package pseudo.acs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;
import pseudo.res.Facility;
import pseudo.res.GMesh;

/**
 * Telepoint files ({@code city_retail.csv}, {@code city_restaurant.csv}) are CSV with 22 fields, and a quoted field
 * may hold commas: {@code city_retail.csv} has 666 such rows, all with the comma in {@code DNKN} (column 2). The
 * loaders split each line on every comma, so in such a row the city code moved out of column 7, no city matched,
 * and the shop was dropped without a word. A row with too many fields was read shifted, and one with too few was
 * skipped. The loaders now parse CSV, and a row that does not have the 22 Telepoint fields stops the load.
 * (Record 19, {@code 10_people/analysis/v33-plain-steps/19-loader-comma-split.md}.)
 */
public class TelepointCsvTest {

	@TempDir
	Path tmp;

	private interface Loader {
		void load(String file, Country country) throws Exception;
	}

	private static final String LON = "139.7345000";
	private static final String LAT = "35.6855000";

	/** A 22-field Telepoint row: admin code in column 7, lon in 20, lat in 21. */
	private static String[] row(String gcode, String lon, String lat) {
		String[] c = new String[22];
		Arrays.fill(c, "1");
		c[0] = "shop";
		c[2] = "ｼｮｯﾌﾟ";
		c[7] = gcode;
		c[20] = lon;
		c[21] = lat;
		return c;
	}

	/** The same row with DNKN (column 2) quoted and holding a comma, as the 666 rows of city_retail.csv are. */
	private static String withQuotedComma(String[] c) {
		String[] q = c.clone();
		q[2] = "\"(ｶ),ｼｮｯﾌﾟ\"";
		return String.join(",", q);
	}

	private Path write(String name, String... rows) throws Exception {
		Path p = tmp.resolve(name);
		Files.write(p, ("h\n" + String.join("\n", rows) + "\n").getBytes(StandardCharsets.UTF_8));
		return p;
	}

	private static City tokyo13101(Country country) {
		return new City(country, "13101", EPTCity.BIG3, ECity.UPPER10, 10.0, 1.0, 1.0, new LonLat(139.70, 35.68));
	}

	private static List<String> placed(City city, Function<GMesh, List<Facility>> kind) {
		List<String> out = new ArrayList<>();
		for (GMesh m : city.getMeshes()) {
			for (Facility f : kind.apply(m)) {
				out.add(m.getId() + "|" + f.getGcode() + "|" + f.getLon() + "|" + f.getLat());
			}
		}
		return out;
	}

	/** Loads one row into a fresh country holding only 13101 and says where its shops landed. */
	private List<String> loadOne(Loader loader, Function<GMesh, List<Facility>> kind, String name, String line)
			throws Exception {
		Country country = new Country();
		City city = tokyo13101(country);
		loader.load(write(name, line).toString(), country);
		return placed(city, kind);
	}

	private void quotedRowLandsLikeItsPlainTwin(Loader loader, Function<GMesh, List<Facility>> kind) throws Exception {
		List<String> plain = loadOne(loader, kind, "plain.csv", String.join(",", row("13101", LON, LAT)));
		assertEquals(1, plain.size(), "the plain row is loaded");
		String[] p = plain.get(0).split("\\|");
		assertEquals("13101", p[1], "city code of the plain row");
		// Tokyo datum to WGS84 moves a point in Tokyo by about 0.003 degrees; the input is the independent reference.
		assertEquals(Double.parseDouble(LON), Double.parseDouble(p[2]), 0.01, "lon near the input");
		assertEquals(Double.parseDouble(LAT), Double.parseDouble(p[3]), 0.01, "lat near the input");

		List<String> quoted = loadOne(loader, kind, "quoted.csv", withQuotedComma(row("13101", LON, LAT)));
		assertEquals(plain, quoted, "a quoted comma in DNKN must not move or drop the shop");
	}

	@Test
	public void retailRowWithAQuotedCommaIsLoadedLikeItsPlainTwin() throws Exception {
		quotedRowLandsLikeItsPlainTwin(DataAccessor::loadRetailData, GMesh::getRetails);
	}

	@Test
	public void restaurantRowWithAQuotedCommaIsLoadedLikeItsPlainTwin() throws Exception {
		quotedRowLandsLikeItsPlainTwin(DataAccessor::loadRestaurantData, GMesh::getRestaurants);
	}

	private void wrongFieldCountStopsTheLoad(Loader loader, String line, String got) throws Exception {
		Country country = new Country();
		tokyo13101(country);
		Path file = write("bad.csv", String.join(",", row("13101", LON, LAT)), line);
		RuntimeException e = assertThrows(RuntimeException.class, () -> loader.load(file.toString(), country));
		String all = e.getMessage() + " / " + (e.getCause() == null ? "" : e.getCause().getMessage());
		assertTrue(all.contains(file.toString()), "names the file: " + all);
		assertTrue(all.contains("expected 22 fields, got " + got), "says the field count: " + all);
	}

	@Test
	public void retailRowWithTooManyFieldsStopsTheLoad() throws Exception {
		wrongFieldCountStopsTheLoad(DataAccessor::loadRetailData,
				String.join(",", row("13101", LON, LAT)) + ",extra", "23");
	}

	@Test
	public void retailRowWithTooFewFieldsStopsTheLoad() throws Exception {
		String[] c = row("13101", LON, LAT);
		wrongFieldCountStopsTheLoad(DataAccessor::loadRetailData,
				String.join(",", Arrays.copyOf(c, 21)), "21");
	}

	@Test
	public void restaurantRowWithTooManyFieldsStopsTheLoad() throws Exception {
		wrongFieldCountStopsTheLoad(DataAccessor::loadRestaurantData,
				String.join(",", row("13101", LON, LAT)) + ",extra", "23");
	}

	@Test
	public void restaurantRowWithTooFewFieldsStopsTheLoad() throws Exception {
		String[] c = row("13101", LON, LAT);
		wrongFieldCountStopsTheLoad(DataAccessor::loadRestaurantData,
				String.join(",", Arrays.copyOf(c, 21)), "21");
	}
}
