package pseudo.aggr;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.geom2.MeshUtils;

/**
 * Regression tests for upstream 8798072 and de106a1 (PangYanbo/Pseudo-PFLOW), ported in this
 * branch. Trajectory timestamps are absolute unix epoch milliseconds: the generator stamps each
 * point at its JST wall-clock time on the base date (configureCalendar, 2020-10-01). The mesh and
 * link calculators divided the raw value by the bin width, so the "bin" was counted from 1970
 * and never fell in the day's range: every mesh agent stayed frozen in its first mesh, and every
 * link was written as 24 zeros. Bins must be JST time of day.
 *
 * Fixture times include ones before 09:00 JST, whose UTC date is the day before.
 */
public class TimeOfDayBinningTest {

	private static final ZoneId JST = ZoneId.of("Asia/Tokyo");

	@TempDir
	Path tmp;

	private static final long BASE = BaseDay.startMs("2020-10-01");

	private static long jstMs(int hour, int minute) {
		return jstMs(1, hour, minute);
	}

	/** JST wall time in October 2020 (day 0 = 30 September). */
	private static long jstMs(int day, int hour, int minute) {
		return ZonedDateTime.of(2020, 10, 1, 0, 0, 0, 0, JST).plusDays(day - 1).plusHours(hour).plusMinutes(minute)
				.toInstant().toEpochMilli();
	}

	/** One row in the trajectory layout PersonAccessor.writeTrajectory emits (no header):
	 *  pid, unixMs, date, lon, lat, transport, purpose, labor, link, tripId. */
	private static String row(int pid, long ms, double lon, double lat, int transport, String link) {
		return String.format("%d,%d,2020-10-01 00:00:00,%f,%f,%d,2,WORKER,%s,1%n", pid, ms, lon, lat, transport, link);
	}

	private Path writeFile(String name, String... rows) throws IOException {
		Path dir = tmp.resolve("in");
		Files.createDirectories(dir);
		Path f = dir.resolve(name);
		Files.write(f, String.join("", rows).getBytes(StandardCharsets.UTF_8));
		return f;
	}

	private static Map<String, int[]> readVolumes(Path out) throws IOException {
		Map<String, int[]> rows = new HashMap<>();
		for (String line : Files.readAllLines(out, StandardCharsets.UTF_8)) {
			String[] items = line.split(",");
			int[] vals = new int[items.length - 1];
			for (int i = 1; i < items.length; i++) {
				vals[i - 1] = Integer.parseInt(items[i]);
			}
			rows.put(items[0], vals);
		}
		return rows;
	}

	// ---------------------------------------------------------------- mesh (8798072)

	@Test
	public void meshVolumeBinsOnJstSixMinuteStepOfDay() throws Exception {
		double lonA = 139.700, latA = 35.680; // three 500 m meshes well apart
		double lonB = 139.800, latB = 35.700;
		double lonC = 139.600, latC = 35.600;
		// Person 1: mesh A at 07:00 JST (step 70; 22:00 UTC the day before), mesh B at 07:30 (step 75).
		// Person 2: mesh C at 12:00 JST (step 120); its first row closes person 1's day.
		writeFile("trajectory_13101.csv",
				row(1, jstMs(7, 0), lonA, latA, 1, ""),
				row(1, jstMs(7, 30), lonB, latB, 1, ""),
				row(2, jstMs(12, 0), lonC, latC, 1, ""));
		Path out = tmp.resolve("out/mesh_volume.csv");

		MeshVolumeCalculator.main(new String[] {tmp.resolve("in").toString(), out.toString()});

		Map<String, int[]> vols = readVolumes(out);
		int[] a = vols.get(MeshUtils.createMesh(4, lonA, latA).getCode());
		int[] b = vols.get(MeshUtils.createMesh(4, lonB, latB).getCode());
		int[] c = vols.get(MeshUtils.createMesh(4, lonC, latC).getCode());
		assertEquals(240, a.length, "240 six-minute bins per day");

		assertEquals(1, a[0], "person 1 is in mesh A from midnight");
		assertEquals(1, a[70], "... up to 07:00 JST");
		assertEquals(0, a[71], "and has left mesh A after 07:00 JST (unfixed: frozen there all day)");
		assertEquals(1, b[72], "person 1 is in mesh B at 07:12 JST");
		assertEquals(1, b[239], "and stays there to the end of the day");
		assertEquals(0, b[70], "but not before 07:00 JST");
		assertEquals(1, b[75], "person 1's last step is counted once (was twice: by its row and by the close-out)");
		assertEquals(1, c[120], "person 2 is in mesh C at 12:00 JST");
		assertEquals(1, c[239], "the file's last person is closed to the end of the day (was never closed)");
	}

	@Test
	public void meshCountsAPersonCrossingEitherMidnightOnceInEveryStep() throws Exception {
		double lonA = 139.700, latA = 35.680, lonB = 139.800, latB = 35.700, lonC = 139.600, latC = 35.600;
		writeFile("trajectory_13101.csv",
				// person 1 leaves at 23:55 on 30 September, works, and is still out at 00:10 on 2 October
				row(1, jstMs(0, 23, 55), lonA, latA, 1, ""),
				row(1, jstMs(1, 0, 5), lonB, latB, 1, ""),
				row(1, jstMs(1, 18, 0), lonB, latB, 1, ""),
				row(1, jstMs(2, 0, 10), lonC, latC, 1, ""),
				// person 2, last in the file: a day inside the base day
				row(2, jstMs(1, 7, 0), lonA, latA, 1, ""),
				row(2, jstMs(1, 19, 0), lonC, latC, 1, ""));
		Path out = tmp.resolve("out-midnight/mesh_volume.csv");

		MeshVolumeCalculator.main(new String[] {tmp.resolve("in").toString(), out.toString(), "2020-10-01"});

		Map<String, int[]> vols = readVolumes(out);
		for (int i = 0; i < 240; i++) {
			int sum = 0;
			for (int[] v : vols.values()) {
				sum += v[i];
			}
			assertEquals(2, sum, "two persons in step " + i + " (wrapped: person 1 counted twice)");
		}
	}

	@Test
	public void meshCountsEachStepOnceWhenAPersonsRowsGoBackInTime() throws Exception {
		double lonA = 139.700, latA = 35.680, lonB = 139.800, latB = 35.700, lonC = 139.600, latC = 35.600;
		writeFile("trajectory_13101.csv",
				// overlapping legs: the 07:30 row comes after the 08:00 row
				row(1, jstMs(7, 0), lonA, latA, 1, ""),
				row(1, jstMs(8, 0), lonB, latB, 1, ""),
				row(1, jstMs(7, 30), lonA, latA, 1, ""),
				row(1, jstMs(9, 0), lonC, latC, 1, ""),
				row(2, jstMs(7, 0), lonA, latA, 1, ""));
		Path out = tmp.resolve("out-rewind/mesh_volume.csv");

		MeshVolumeCalculator.main(new String[] {tmp.resolve("in").toString(), out.toString(), "2020-10-01"});

		Map<String, int[]> vols = readVolumes(out);
		for (int i = 0; i < 240; i++) {
			int sum = 0;
			for (int[] v : vols.values()) {
				sum += v[i];
			}
			assertEquals(2, sum, "two persons in step " + i + " (rewound: steps 76..80 counted twice)");
		}
	}

	@Test
	public void meshClosesAPersonInTheMeshReachedLastNotInALaterEarlierRow() throws Exception {
		double lon1 = 139.700, lat1 = 35.680, lon2 = 139.800, lat2 = 35.700, lon3 = 139.600, lat3 = 35.600;
		writeFile("trajectory_13101.csv",
				// person 1: M1 at 07:00, M2 at 08:00, then an out-of-order M3 row at 07:30 as the last
				// row; person 2 starts next, so person 1 is closed in the "next person" branch
				row(1, jstMs(7, 0), lon1, lat1, 1, ""),
				row(1, jstMs(8, 0), lon2, lat2, 1, ""),
				row(1, jstMs(7, 30), lon3, lat3, 1, ""),
				// person 2: the same rows, last in the file, so closed by the end-of-file loop
				row(2, jstMs(7, 0), lon1, lat1, 1, ""),
				row(2, jstMs(8, 0), lon2, lat2, 1, ""),
				row(2, jstMs(7, 30), lon3, lat3, 1, ""));
		Path out = tmp.resolve("out-closeout/mesh_volume.csv");

		MeshVolumeCalculator.main(new String[] {tmp.resolve("in").toString(), out.toString(), "2020-10-01"});

		Map<String, int[]> vols = readVolumes(out);
		int[] m1 = vols.get(MeshUtils.createMesh(4, lon1, lat1).getCode());
		int[] m2 = vols.get(MeshUtils.createMesh(4, lon2, lat2).getCode());
		int[] m3 = vols.get(MeshUtils.createMesh(4, lon3, lat3).getCode());
		for (int i = 0; i < 240; i++) {
			assertEquals(i <= 70 ? 2 : 0, m1[i], "M1 step " + i);
			assertEquals(i > 70 ? 2 : 0, m2[i], "M2 step " + i + " (both persons end the day in M2)");
			assertEquals(0, m3[i], "M3 step " + i + " (the 07:30 row is behind the step reached; it adds nothing)");
		}
	}

	// ---------------------------------------------------------------- link (de106a1)

	@Test
	public void linkVolumeBinsOnJstHourOfDay() throws Exception {
		Path f = writeFile("trajectory_13101.csv",
				row(1, jstMs(0, 0), 139.70, 35.68, 1, "L1"),   // 00:00 JST = 15:00 UTC the day before
				row(1, jstMs(8, 59), 139.70, 35.68, 1, "L1"),  // 08:59 JST = 23:59 UTC the day before
				row(1, jstMs(9, 0), 139.70, 35.68, 1, "L1"),   // 09:00 JST = 00:00 UTC
				row(2, jstMs(23, 59), 139.70, 35.68, 1, "L1"),
				row(2, jstMs(8, 30), 139.70, 35.68, 4, "L1"),  // TRAIN: not counted
				row(2, jstMs(8, 30), 139.70, 35.68, 1, ""));   // no link: not counted
		Map<String, Map<Long, Integer>> data = new HashMap<>();

		LinkVolumeCalculator.calcurate(f.toString(), data, BASE);
		Path out = tmp.resolve("link_volume.csv");
		LinkVolumeCalculator.write(out.toString(), data);

		int[] l1 = readVolumes(out).get("L1");
		assertEquals(24, l1.length, "24 hourly bins");
		int[] expected = new int[24];
		expected[0] = 1;
		expected[8] = 1;
		expected[9] = 1;
		expected[23] = 1;
		assertEquals(List.of(boxed(expected)), List.of(boxed(l1)),
				"passages land in their JST hour (unfixed: all 24 zeros)");
	}

	@Test
	public void genericLinkVolumeBinsOnJstHourOfDay() throws Exception {
		writeFile("trajectory_13101.csv",
				row(1, jstMs(7, 15), 139.70, 35.68, 1, "L1"),
				row(1, jstMs(18, 45), 139.70, 35.68, 1, "L1"));
		Path out = tmp.resolve("generic/link_volume.csv");

		// linkCol=8, timeCol=1, no header: the standard layout
		LinkVolumeCalculatorGeneric.main(new String[] {tmp.resolve("in").toString(), out.toString(), "8", "1", "false"});

		int[] l1 = readVolumes(out).get("L1");
		int[] expected = new int[24];
		expected[7] = 1;
		expected[18] = 1;
		assertEquals(List.of(boxed(expected)), List.of(boxed(l1)));
	}

	@Test
	public void genericSkipsTheFirstLineByDefault() throws Exception {
		writeFile("trajectory_13101.csv",
				row(9, jstMs(3, 0), 139.70, 35.68, 1, "L9"),   // taken as the header
				row(1, jstMs(7, 15), 139.70, 35.68, 1, "L1"));
		Path out = tmp.resolve("generic-default/link_volume.csv");

		LinkVolumeCalculatorGeneric.main(new String[] {tmp.resolve("in").toString(), out.toString(), "8", "1"});

		Map<String, int[]> vols = readVolumes(out);
		assertEquals(null, vols.get("L9"), "skipHeader defaults to true: the first line is not counted");
		assertEquals(1, vols.get("L1")[7]);
	}

	@Test
	public void genericExcludesListedTransportModes() throws Exception {
		writeFile("trajectory_13101.csv",
				row(1, jstMs(8, 0), 139.70, 35.68, 1, "L1"),   // WALK: excluded
				row(1, jstMs(8, 5), 139.70, 35.68, 4, "L1"),   // TRAIN: excluded
				row(1, jstMs(8, 10), 139.70, 35.68, 5, "L1"),  // BUS: counted
				row(1, jstMs(8, 15), 139.70, 35.68, 3, "L1")); // CAR: counted
		Path out = tmp.resolve("generic-exclude/link_volume.csv");

		LinkVolumeCalculatorGeneric.main(new String[] {
				tmp.resolve("in").toString(), out.toString(), "8", "1", "false", "5", "1,4"});

		assertEquals(2, readVolumes(out).get("L1")[8]);
	}

	@Test
	public void genericDedupCountsOnePassPerRunAndARunEndsOffTheLink() throws Exception {
		Path f = writeFile("trajectory_13101.csv",
				// person 1: three points on L1 are one pass; a TRAIN row (excluded) ends the run,
				// so coming back to L1 is a second pass
				row(1, jstMs(8, 0), 139.70, 35.68, 3, "L1"),
				row(1, jstMs(8, 10), 139.70, 35.68, 3, "L1"),
				row(1, jstMs(8, 20), 139.70, 35.68, 3, "L1"),
				row(1, jstMs(8, 40), 139.70, 35.68, 4, "L1"),
				row(1, jstMs(9, 0), 139.70, 35.68, 3, "L1"),
				// person 2: a row with an unreadable time does not start a run
				"2,not-a-time,2020-10-01 00:00:00,139.70,35.68,3,2,WORKER,L2,1\n",
				row(2, jstMs(10, 0), 139.70, 35.68, 3, "L2"),
				// person 3: a row with no link ends the run
				row(3, jstMs(11, 0), 139.70, 35.68, 3, "L3"),
				row(3, jstMs(11, 30), 139.70, 35.68, 3, ""),
				row(3, jstMs(12, 0), 139.70, 35.68, 3, "L3"));
		Map<String, Map<Long, Integer>> data = new HashMap<>();

		LinkVolumeCalculatorGeneric.calculate(f.toString(), data, 1, 8, false, 5, java.util.Set.of(4), 0, true, BASE);

		assertEquals(Map.of(8L, 1, 9L, 1), data.get("L1"), "one pass at 08, the return at 09");
		assertEquals(Map.of(10L, 1), data.get("L2"), "the 10:00 row is counted");
		assertEquals(Map.of(11L, 1, 12L, 1), data.get("L3"), "two passes either side of the gap");
	}

	@Test
	public void binsAreClampedToTheBaseDay() {
		assertEquals(0, LinkVolumeCalculatorGeneric.hourOfBaseDay(jstMs(0, 23, 55), BASE), "30 Sep 23:55 is hour 0, not 23");
		assertEquals(23, LinkVolumeCalculatorGeneric.hourOfBaseDay(jstMs(2, 0, 10), BASE), "2 Oct 00:10 stays in hour 23");
		assertEquals(9, LinkVolumeCalculatorGeneric.hourOfBaseDay(jstMs(9, 30), BASE));
		assertEquals(0, LinkVolumeCalculator.hourOfBaseDay(jstMs(0, 23, 55), BASE));
		assertEquals(23, LinkVolumeCalculator.hourOfBaseDay(jstMs(2, 0, 10), BASE));
		assertEquals(0, MeshVolumeCalculator.stepOfBaseDay(jstMs(0, 23, 55), BASE));
		assertEquals(239, MeshVolumeCalculator.stepOfBaseDay(jstMs(2, 0, 10), BASE));
		assertEquals(95, MeshVolumeCalculator.stepOfBaseDay(jstMs(9, 30), BASE));
		assertEquals(0, LinkVolumeCalculatorGeneric.hourOfBaseDay(-1L, BASE), "before 1970: clamped, not negative");
	}

	@Test
	public void linkVolumeCountsPointsOutsideTheBaseDayInItsFirstAndLastHour() throws Exception {
		Path f = writeFile("trajectory_13101.csv",
				row(1, jstMs(0, 22, 30), 139.70, 35.68, 1, "L1"),   // 30 Sep 22:30
				row(1, jstMs(0, 23, 55), 139.70, 35.68, 1, "L1"),   // 30 Sep 23:55
				row(1, jstMs(1, 23, 30), 139.70, 35.68, 1, "L1"),
				row(1, jstMs(2, 0, 10), 139.70, 35.68, 1, "L1"));   // 2 Oct 00:10
		Map<String, Map<Long, Integer>> data = new HashMap<>();
		LinkVolumeCalculator.calcurate(f.toString(), data, BASE);
		assertEquals(Map.of(0L, 2, 23L, 2), data.get("L1"),
				"clamped to the base day (wrapped: {22=1, 23=2, 0=1})");

		Path out = tmp.resolve("generic-midnight/link_volume.csv");
		LinkVolumeCalculatorGeneric.main(new String[] {
				tmp.resolve("in").toString(), out.toString(), "8", "1", "false", "-1", "-1", "-1", "false", "2020-10-01"});
		int[] l1 = readVolumes(out).get("L1");
		assertEquals(2, l1[0]);
		assertEquals(0, l1[22]);
		assertEquals(2, l1[23]);
	}

	@Test
	public void genericDedupEndsTheRunAtARowWithoutAPid() throws Exception {
		Path f = writeFile("trajectory_13101.csv",
				row(1, jstMs(8, 0), 139.70, 35.68, 3, "L1").trim() + ",7\n",   // pid 7 in column 10
				row(1, jstMs(8, 10), 139.70, 35.68, 3, "L1"),                // no column 10
				row(1, jstMs(8, 20), 139.70, 35.68, 3, "L1").trim() + ",7\n");
		Map<String, Map<Long, Integer>> data = new HashMap<>();
		LinkVolumeCalculatorGeneric.calculate(f.toString(), data, 1, 8, false, -1, java.util.Set.of(), 10, true, BASE);
		assertEquals(Map.of(8L, 3), data.get("L1"), "the row without a pid ends the run, so 08:20 is a new pass");
	}

	private static Integer[] boxed(int[] v) {
		Integer[] r = new Integer[v.length];
		for (int i = 0; i < v.length; i++) {
			r[i] = v[i];
		}
		return r;
	}
}
