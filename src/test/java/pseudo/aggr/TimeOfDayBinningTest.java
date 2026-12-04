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

	private static long jstMs(int hour, int minute) {
		return ZonedDateTime.of(2020, 10, 1, hour, minute, 0, 0, JST).toInstant().toEpochMilli();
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
		assertEquals(1, c[120], "person 2 is in mesh C at 12:00 JST");
		assertEquals(0, c[121], "person 2's day is not closed (last person in the file)");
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

		LinkVolumeCalculator.calcurate(f.toString(), data);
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

	private static Integer[] boxed(int[] v) {
		Integer[] r = new Integer[v.length];
		for (int i = 0; i < v.length; i++) {
			r[i] = v[i];
		}
		return r;
	}
}
