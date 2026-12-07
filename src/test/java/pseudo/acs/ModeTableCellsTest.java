package pseudo.acs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opentest4j.TestAbortedException;

import pseudo.res.EGender;
import pseudo.res.EPTCity;
import pseudo.res.EPurpose;
import util.PathResolver;
import utils.Roulette;

public class ModeTableCellsTest {

	private static final String HEADER =
			"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car,bus,driver,pass,moto,bike,walk\n";

	private static String row(
			int city, int gender, int ageBand, int distCode, int purposeCode,
			double walk, double bike, double carTotal, double rail) {
		return String.format(
				"1,%d,%d,%d,%d,%d,0,0,0,0,0,0,%.6f,%.6f,0,%.6f,0,0,%.6f,%.6f\n",
				city, gender, ageBand, distCode, purposeCode,
				rail, carTotal, carTotal, bike, walk);
	}

	@Test
	public void an_all_zero_cell_takes_the_nearest_band(@TempDir Path tmp) throws IOException {
		Path csv = tmp.resolve("nearest.csv");
		StringBuilder sb = new StringBuilder(HEADER);
		sb.append(row(1, 1, 1, 5, 1, 0.0, 0.0, 0.0, 0.0));
		sb.append(row(1, 1, 2, 5, 1, 0.2, 0.3, 0.4, 0.1));
		sb.append(row(1, 1, 3, 5, 1, 0.8, 0.1, 0.1, 0.0));
		sb.append(row(1, 1, 4, 5, 1, 0.0, 0.0, 0.0, 0.0));
		Files.writeString(csv, sb.toString(), StandardCharsets.UTF_8);

		ModeAccessor acc = new ModeAccessor(csv.toString());

		// Band 1 (age 10) borrows band 2
		ModeAccessor.LookupResult r1 = acc.lookup(EPTCity.BIG3, EGender.MALE, EPurpose.OFFICE, 10, 1200.0);
		assertTrue(r1.borrowed());
		assertEquals(Arrays.asList(0.2, 0.3, 0.4, 0.0, 0.0, 0.0, 0.1), r1.shares());
		assertEquals(Arrays.asList(0.2, 0.3, 0.4, 0.0, 0.0, 0.0, 0.1),
				acc.get(EPTCity.BIG3, EGender.MALE, EPurpose.OFFICE, 10, 1200.0));

		// Band 4 (age 80) borrows band 3
		ModeAccessor.LookupResult r4 = acc.lookup(EPTCity.BIG3, EGender.MALE, EPurpose.OFFICE, 80, 1200.0);
		assertTrue(r4.borrowed());
		assertEquals(Arrays.asList(0.8, 0.1, 0.1, 0.0, 0.0, 0.0, 0.0), r4.shares());

		// Band 2 (age 30) uses its own non-zero cell without borrowing
		ModeAccessor.LookupResult r2 = acc.lookup(EPTCity.BIG3, EGender.MALE, EPurpose.OFFICE, 30, 1200.0);
		assertFalse(r2.borrowed());
		assertEquals(Arrays.asList(0.2, 0.3, 0.4, 0.0, 0.0, 0.0, 0.1), r2.shares());
	}

	@Test
	public void a_tie_takes_the_younger_band(@TempDir Path tmp) throws IOException {
		// Tie around band 2: bands 1 and 3 are both distance 1 away -> must pick younger band 1
		Path csvA = tmp.resolve("tie_band2.csv");
		StringBuilder sbA = new StringBuilder(HEADER);
		sbA.append(row(1, 1, 1, 5, 1, 0.7, 0.3, 0.0, 0.0));
		sbA.append(row(1, 1, 2, 5, 1, 0.0, 0.0, 0.0, 0.0));
		sbA.append(row(1, 1, 3, 5, 1, 0.1, 0.2, 0.7, 0.0));
		sbA.append(row(1, 1, 4, 5, 1, 0.0, 0.0, 1.0, 0.0));
		Files.writeString(csvA, sbA.toString(), StandardCharsets.UTF_8);

		ModeAccessor accA = new ModeAccessor(csvA.toString());
		ModeAccessor.LookupResult resA = accA.lookup(EPTCity.BIG3, EGender.MALE, EPurpose.OFFICE, 35, 1200.0);
		assertTrue(resA.borrowed());
		assertEquals(Arrays.asList(0.7, 0.3, 0.0, 0.0, 0.0, 0.0, 0.0), resA.shares());

		// Tie around band 3: bands 2 and 4 are both distance 1 away -> must pick younger band 2
		Path csvB = tmp.resolve("tie_band3.csv");
		StringBuilder sbB = new StringBuilder(HEADER);
		sbB.append(row(1, 2, 1, 5, 2, 1.0, 0.0, 0.0, 0.0));
		sbB.append(row(1, 2, 2, 5, 2, 0.6, 0.2, 0.1, 0.1));
		sbB.append(row(1, 2, 3, 5, 2, 0.0, 0.0, 0.0, 0.0));
		sbB.append(row(1, 2, 4, 5, 2, 0.0, 0.1, 0.9, 0.0));
		Files.writeString(csvB, sbB.toString(), StandardCharsets.UTF_8);

		ModeAccessor accB = new ModeAccessor(csvB.toString());
		ModeAccessor.LookupResult resB = accB.lookup(EPTCity.BIG3, EGender.FEMALE, EPurpose.SCHOOL, 70, 1200.0);
		assertTrue(resB.borrowed());
		assertEquals(Arrays.asList(0.6, 0.2, 0.1, 0.0, 0.0, 0.0, 0.1), resB.shares());
	}

	@Test
	public void no_band_with_a_share_throws(@TempDir Path tmp) throws IOException {
		Path csv = tmp.resolve("all_zero.csv");
		StringBuilder sb = new StringBuilder(HEADER);
		for (int band = 1; band <= 4; band++) {
			sb.append(row(1, 1, band, 5, 1, 0.0, 0.0, 0.0, 0.0));
		}
		Files.writeString(csv, sb.toString(), StandardCharsets.UTF_8);

		ModeAccessor acc = new ModeAccessor(csv.toString());
		assertThrows(
				Roulette.NoWeight.class,
				() -> acc.get(EPTCity.BIG3, EGender.MALE, EPurpose.OFFICE, 40, 1200.0));
	}

	@Test
	public void age_101_uses_the_oldest_band(@TempDir Path tmp) throws IOException {
		Path csv = tmp.resolve("age_101.csv");
		StringBuilder sb = new StringBuilder(HEADER);
		sb.append(row(1, 2, 1, 4, 5, 1.0, 0.0, 0.0, 0.0));
		sb.append(row(1, 2, 2, 4, 5, 0.5, 0.5, 0.0, 0.0));
		sb.append(row(1, 2, 3, 4, 5, 0.4, 0.4, 0.2, 0.0));
		sb.append(row(1, 2, 4, 4, 5, 0.65, 0.15, 0.15, 0.05));
		Files.writeString(csv, sb.toString(), StandardCharsets.UTF_8);

		ModeAccessor acc = new ModeAccessor(csv.toString());
		ModeAccessor.LookupResult r101 = acc.lookup(EPTCity.BIG3, EGender.FEMALE, EPurpose.SHOPPING, 101, 800.0);
		assertFalse(r101.borrowed());
		assertEquals(Arrays.asList(0.65, 0.15, 0.15, 0.0, 0.0, 0.0, 0.05), r101.shares());
	}

	@Test
	public void a_missing_cell_names_its_key(@TempDir Path tmp) throws IOException {
		Path csv = tmp.resolve("sparse.csv");
		StringBuilder sb = new StringBuilder(HEADER);
		sb.append(row(1, 1, 2, 5, 1, 0.5, 0.5, 0.0, 0.0));
		Files.writeString(csv, sb.toString(), StandardCharsets.UTF_8);

		ModeAccessor acc = new ModeAccessor(csv.toString());
		PrintStream prevErr = System.err;
		ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
		RuntimeException ex;
		try {
			System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
			ex = assertThrows(
					RuntimeException.class,
					() -> acc.get(EPTCity.BIG3, EGender.FEMALE, EPurpose.OFFICE, 30, 2500.0));
		} finally {
			System.setErr(prevErr);
		}
		assertEquals("", errBuf.toString(StandardCharsets.UTF_8),
				"Missing cell lookup must not print a stack trace to stderr");
		String msg = ex.getMessage();
		assertNotNull(msg);
		assertTrue(msg.contains("BIG3") && msg.contains("FEMALE") && msg.contains("OFFICE")
						&& msg.contains("2") && msg.contains("7"),
				"Missing cell message must name (BIG3, FEMALE, OFFICE, ageCode=2, distanceCode=7), got: " + msg);
	}

	@Test
	public void exactly_six_metro_cells_are_all_zero() throws IOException {
		String raw = System.getProperty("v33.mode.table");
		assertNotNull(raw,
				"System property v33.mode.table must be set (must fail, not skip, when unset)");
		assertFalse(raw.trim().isEmpty(),
				"System property v33.mode.table must not be blank");

		Path path = Paths.get(PathResolver.resolve(raw.trim()));
		Assumptions.assumeTrue(
				Files.isRegularFile(path),
				"Skipping real mode-table check because " + path + " is absent");

		int metroRows = 0;
		int rawMetroAllZero = 0;
		int childOfficeZero = 0;
		int seniorSchoolZero = 0;
		int reachableMetroZero = 0;
		Set<Integer> reachableDistCodes = new HashSet<>();

		try (BufferedReader br = new BufferedReader(
				new InputStreamReader(Files.newInputStream(path), StandardCharsets.UTF_8))) {
			String line = br.readLine();
			assertNotNull(line, "act_transport.csv must not be empty");
			while ((line = br.readLine()) != null) {
				String[] items = line.split(",", -1);
				int cityType = Integer.parseInt(items[1].trim());
				if (cityType != 1) {
					continue;
				}
				metroRows++;
				int gender = Integer.parseInt(items[2].trim());
				int ageBand = Integer.parseInt(items[3].trim());
				int distCode = Integer.parseInt(items[4].trim());
				int purpCode = Integer.parseInt(items[5].trim());

				double rail = Double.parseDouble(items[12].trim());
				double carTot = Double.parseDouble(items[13].trim());
				double bike = Double.parseDouble(items[18].trim());
				double walk = Double.parseDouble(items[19].trim());
				if (walk + bike + carTot + rail == 0.0) {
					rawMetroAllZero++;
					if (ageBand == 1 && purpCode == 1) {
						childOfficeZero++;
					} else if (ageBand >= 3 && purpCode == 2) {
						seniorSchoolZero++;
					} else {
						reachableMetroZero++;
						assertEquals(2, gender, "Expected reachable zero metro cell to be FEMALE (2)");
						assertEquals(4, ageBand, "Expected reachable zero metro cell to be age band 4 (75+)");
						assertEquals(1, purpCode, "Expected reachable zero metro cell to be OFFICE (1)");
						reachableDistCodes.add(distCode);
					}
				}
			}
		}

		assertEquals(288, metroRows, "Expected 288 BIG3 rows in act_transport.csv");
		assertEquals(76, rawMetroAllZero, "Expected 76 total raw all-zero BIG3 rows in act_transport.csv");
		assertEquals(24, childOfficeZero, "Expected 24 unreachable child OFFICE zero rows in BIG3");
		assertEquals(46, seniorSchoolZero, "Expected 46 unreachable senior SCHOOL zero rows in BIG3");
		assertEquals(6, reachableMetroZero,
				"Expected exactly 6 reachable BIG3 all-zero cells brought into use (design 6.3)");
		assertEquals(new HashSet<>(Arrays.asList(2, 3, 8, 10, 12, 13)), reachableDistCodes);

		// Verify ModeAccessor resolves every all-zero BIG3 cell (all 76, including all 6 reachable) to positive shares.
		ModeAccessor real = new ModeAccessor(path.toString());
		int[] sampleAges = {10, 35, 70, 80};
		double[] sampleDists = {150, 350, 750, 1250, 1750, 2500, 3500, 4500, 7500, 12500, 17500, 25000};
		EPurpose[] samplePurposes = {EPurpose.OFFICE, EPurpose.SCHOOL, EPurpose.FREE};
		int borrowedCount = 0;
		for (EGender g : new EGender[]{EGender.MALE, EGender.FEMALE}) {
			for (int age : sampleAges) {
				for (double d : sampleDists) {
					for (EPurpose p : samplePurposes) {
						ModeAccessor.LookupResult lr = real.lookup(EPTCity.BIG3, g, p, age, d);
						double sum = 0.0;
						for (double w : lr.shares()) {
							sum += w;
						}
						assertTrue(sum > 0.0, "Resolved shares must have positive sum");
						if (lr.borrowed()) {
							borrowedCount++;
						}
					}
				}
			}
		}
		assertEquals(76, borrowedCount,
				"Every one of the 76 raw all-zero BIG3 cells must resolve via nearest-age-band borrowing");
	}

	@Test
	public void unset_or_missing_mode_table_property_honors_fail_vs_skip_contract(@TempDir Path tmp) {
		String prev = System.getProperty("v33.mode.table");
		try {
			System.clearProperty("v33.mode.table");
			assertThrows(
					AssertionError.class,
					this::exactly_six_metro_cells_are_all_zero,
					"Unset v33.mode.table must fail with AssertionError, never skip");

			System.setProperty("v33.mode.table", tmp.resolve("does_not_exist.csv").toString());
			assertThrows(
					TestAbortedException.class,
					this::exactly_six_metro_cells_are_all_zero,
					"Absent mode-table file must skip via JUnit Assumption");
		} finally {
			if (prev == null) {
				System.clearProperty("v33.mode.table");
			} else {
				System.setProperty("v33.mode.table", prev);
			}
		}
	}
}
