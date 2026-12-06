package pseudo.aggr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Which rows LinkVolumeCalculator counts. The output is people on a road link per hour, compared
 * with road counts, so people walking (ETransport.WALK, code 1) and rail (TRAIN, code 4) are left
 * out; bicycle (2), car (3) and bus (5) are counted, one per row. Upstream: sekilab hms-server2
 * 1a653bf (PangYanbo, 2024-12-16). Same trajectory layout and entry point as TimeOfDayBinningTest.
 */
public class LinkVolumeModeFilterTest {

	@TempDir
	Path tmp;

	private static final long BASE = BaseDay.startMs("2020-10-01");

	/** 08:mm JST on the base day, 1 October 2020. */
	private static long at8(int minute) {
		return ZonedDateTime.of(2020, 10, 1, 8, minute, 0, 0, ZoneId.of("Asia/Tokyo")).toInstant().toEpochMilli();
	}

	/** One row in the trajectory layout PersonAccessor.writeTrajectory emits (no header):
	 *  pid, unixMs, date, lon, lat, transport, purpose, labor, link, tripId. */
	private static String row(int pid, long ms, int transport, String link) {
		return String.format("%d,%d,2020-10-01 08:00:00,139.700000,35.680000,%d,2,WORKER,%s,1%n", pid, ms, transport, link);
	}

	private Map<String, Map<Long, Integer>> count(String... rows) throws IOException {
		Path f = tmp.resolve("trajectory_13101.csv");
		Files.write(f, String.join("", rows).getBytes(StandardCharsets.UTF_8));
		Map<String, Map<Long, Integer>> data = new HashMap<>();
		LinkVolumeCalculator.calcurate(f.toString(), data, BASE);
		return data;
	}

	@Test
	public void oneLinkOneHourCountsBicycleCarAndBusButNotWalkOrTrain() throws Exception {
		Map<String, Map<Long, Integer>> data = count(
				row(1, at8(0), 1, "L1"),    // WALK: not counted
				row(2, at8(5), 4, "L1"),    // TRAIN: not counted
				row(3, at8(10), 2, "L1"),   // BICYCLE: counted
				row(4, at8(15), 3, "L1"),   // CAR: counted
				row(5, at8(20), 5, "L1"),   // BUS: counted
				row(6, at8(25), 3, ""));    // no link: not counted
		assertEquals(Map.of(8L, 3), data.get("L1"),
				"bicycle, car and bus once each at 08 (counting walk too gave 4)");
		assertFalse(data.containsKey(""), "a row without a link is not counted");
	}

	@Test
	public void eachModeOnItsOwnLink() throws Exception {
		Map<String, Map<Long, Integer>> data = count(
				row(1, at8(0), 1, "WALK"),
				row(2, at8(0), 4, "TRAIN"),
				row(3, at8(0), 2, "BICYCLE"),
				row(4, at8(0), 3, "CAR"),
				row(5, at8(0), 5, "BUS"));
		assertNull(data.get("WALK"), "people walking are not a road link volume");
		assertNull(data.get("TRAIN"), "rail is not a road link volume");
		assertEquals(Map.of(8L, 1), data.get("BICYCLE"));
		assertEquals(Map.of(8L, 1), data.get("CAR"));
		assertEquals(Map.of(8L, 1), data.get("BUS"));
	}
}
