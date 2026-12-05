package pseudo.aggr;

import java.io.*;
import java.util.HashMap;
import java.util.Map;

/**
 * Generic variant of LinkVolumeCalculator that accepts arbitrary column
 * indices and a header-skip flag. Use this for trajectory files whose
 * column layout differs from the standard pseudo-PFLOW format (e.g. truck,
 * taxi exports).
 *
 * Usage:
 *   mvn exec:java -Dexec.mainClass=pseudo.aggr.LinkVolumeCalculatorGeneric \
 *     -Dexec.args="&lt;inputDir&gt; &lt;outputFile&gt; [linkCol=10] [timeCol=2] [skipHeader=true]
 *                  [transportCol=-1] [excludeTransport=-1] [pidCol=-1] [dedupConsecutive=false]
 *                  [baseDate=2020-10-01]"
 *
 * Examples:
 *   # Truck (link in col 10, time in col 2, header present)
 *   mvn exec:java -Dexec.mainClass=pseudo.aggr.LinkVolumeCalculatorGeneric \
 *     -Dexec.args="&lt;trajectoryDir&gt;/truck \
 *                  &lt;outputDir&gt;/truck/link_volume.csv 10"
 *
 *   # Taxi (link in col 11)
 *   mvn exec:java -Dexec.mainClass=pseudo.aggr.LinkVolumeCalculatorGeneric \
 *     -Dexec.args="&lt;trajectoryDir&gt;/taxi/tokyo \
 *                  &lt;outputDir&gt;/taxi/tokyo/link_volume.csv 11"
 *
 * Output format: one row per link_id, columns are
 *   link_id, vol_hour_00, vol_hour_01, ..., vol_hour_23
 *
 * Hours are counted from baseDate 00:00 JST and clamped to that day (see BaseDay):
 * a point before midnight counts in hour 0, one after 24:00 in hour 23. Pass the
 * trajectories' own date; the default is the generator's (trajectory.baseYear-10-01).
 */
public class LinkVolumeCalculatorGeneric {

	private static final long HOUR_MS = 3600L * 1000L;

	/** Hour (0-23) of the base day from a unix epoch millisecond timestamp, clamped to the day. */
	static long hourOfBaseDay(long unixMs, long baseStartMs) {
		return BaseDay.bin(unixMs, baseStartMs, HOUR_MS, 24);
	}

	static void calculate(String filename, Map<String, Map<Long, Integer>> data,
								  int timeCol, int linkCol, boolean skipHeader,
								  int transportCol, java.util.Set<Integer> excludeTransport,
								  int pidCol, boolean dedupConsecutive, long baseStartMs) {
		System.out.println(filename);
		// Vehicle-pass mode: collapse a contiguous run of rows with the same
		// (pid, link) to a single count, so a slow/dwelling agent that deposits
		// several trajectory points on one link is counted once (like a real
		// cross-section vehicle count) rather than once per point. Trajectory
		// rows are contiguous per pid, so a non-contiguous return to the same
		// link (e.g. a round trip) starts a new run and is counted again. A row
		// that is off every counted link (empty link, excluded mode, malformed)
		// ends the run; a row with an unreadable time is skipped and leaves it.
		String prevPid = null, prevLink = null;
		long outside = 0, total = 0;
		try (BufferedReader br = new BufferedReader(new FileReader(filename))) {
			String line;
			if (skipHeader) {
				br.readLine();
			}
			while ((line = br.readLine()) != null) {
				String[] items = line.split(",", -1);
				if (items.length <= Math.max(timeCol, linkCol)) {
					prevPid = null; prevLink = null;
					continue;
				}
				String link = items[linkCol];
				if (link.isEmpty()) {
					prevPid = null; prevLink = null;
					continue;
				}
				if (!excludeTransport.isEmpty() && transportCol >= 0 && items.length > transportCol) {
					try {
						if (excludeTransport.contains(Integer.parseInt(items[transportCol]))) {
							prevPid = null; prevLink = null;
							continue;
						}
					} catch (NumberFormatException ignored) { }
				}
				long time;
				try {
					long ms = Long.parseLong(items[timeCol]);
					total++;
					if (BaseDay.outside(ms, baseStartMs)) outside++;
					time = hourOfBaseDay(ms, baseStartMs);
				} catch (NumberFormatException e) {
					continue;
				}
				if (dedupConsecutive && pidCol >= 0 && items.length <= pidCol) {
					prevPid = null; prevLink = null;   // no pid: cannot continue a run
				} else if (dedupConsecutive && pidCol >= 0) {
					String pid = items[pidCol];
					if (link.equals(prevLink) && pid.equals(prevPid)) {
						continue;   // same (pid,link) as previous kept row -> same pass
					}
					prevPid = pid; prevLink = link;
				}
				Map<Long, Integer> vols = data.computeIfAbsent(link, k -> new HashMap<>());
				vols.merge(time, 1, Integer::sum);
			}
		} catch (Exception e) {
			throw new RuntimeException("Failed reading " + filename, e);
		}
		BaseDay.report(filename, outside, total, baseStartMs);
	}

	public static void write(String filename, Map<String, Map<Long, Integer>> data) {
		long numSteps = 24;
		File parent = new File(filename).getParentFile();
		if (parent != null) parent.mkdirs();
		try (BufferedWriter bw = new BufferedWriter(new FileWriter(filename))) {
			for (Map.Entry<String, Map<Long, Integer>> e : data.entrySet()) {
				Map<Long, Integer> vols = e.getValue();
				StringBuilder sb = new StringBuilder(e.getKey());
				for (long i = 0; i < numSteps; i++) {
					sb.append(',').append(vols.getOrDefault(i, 0));
				}
				bw.write(sb.toString());
				bw.newLine();
			}
		} catch (Exception e) {
			throw new RuntimeException("Failed writing " + filename, e);
		}
	}

	public static void main(String[] args) throws IOException {
		if (args.length < 2) {
			System.err.println("Usage: LinkVolumeCalculatorGeneric <inputDir> <outputFile> "
					+ "[linkCol=10] [timeCol=2] [skipHeader=true] "
					+ "[transportCol=-1] [excludeTransport=-1] [pidCol=-1] [dedupConsecutive=false] "
					+ "[baseDate=" + BaseDay.DEFAULT_DATE + "]");
			System.err.println("  excludeTransport accepts a comma-separated list, e.g. \"1,4\" "
					+ "to exclude both WALK(1) and TRAIN(4). -1 disables filtering.");
			System.err.println("  dedupConsecutive=true with pidCol counts a run of rows with the same "
					+ "(pid, link) once, as one vehicle pass.");
			System.err.println("  baseDate (yyyy-MM-dd, JST) is the trajectories' day; hours are clamped to it.");
			System.exit(1);
		}
		String inputDir = args[0];
		String outputFile = args[1];
		int linkCol = args.length > 2 ? Integer.parseInt(args[2]) : 10;
		int timeCol = args.length > 3 ? Integer.parseInt(args[3]) : 2;
		boolean skipHeader = args.length > 4 ? Boolean.parseBoolean(args[4]) : true;
		int transportCol = args.length > 5 ? Integer.parseInt(args[5]) : -1;
		java.util.Set<Integer> excludeTransport = new java.util.HashSet<>();
		if (args.length > 6) {
			for (String tok : args[6].split(",")) {
				tok = tok.trim();
				if (tok.isEmpty()) continue;
				int v = Integer.parseInt(tok);
				if (v >= 0) excludeTransport.add(v);
			}
		}
		int pidCol = args.length > 7 ? Integer.parseInt(args[7]) : -1;
		boolean dedupConsecutive = args.length > 8 && Boolean.parseBoolean(args[8]);
		String baseDate = args.length > 9 ? args[9] : BaseDay.DEFAULT_DATE;
		long baseStartMs = BaseDay.startMs(baseDate);
		if (linkCol < 0 || timeCol < 0) {
			System.err.printf("linkCol and timeCol must be >= 0 (got linkCol=%d, timeCol=%d)%n", linkCol, timeCol);
			System.exit(1);
		}
		if (dedupConsecutive && pidCol < 0) {
			System.err.println("WARNING: dedupConsecutive=true needs pidCol >= 0; counting every row.");
		}

		File inDir = new File(inputDir);
		File[] files = inDir.listFiles((d, name) -> name.endsWith(".csv"));
		if (files == null || files.length == 0) {
			System.err.println("No CSV files found in: " + inputDir);
			System.exit(2);
		}
		System.out.printf("Input dir: %s (%d files)%n", inputDir, files.length);
		System.out.printf("Output file: %s%n", outputFile);
		System.out.printf("Columns: time=%d, link=%d, skipHeader=%s, transportCol=%d, excludeTransport=%s, pidCol=%d, dedupConsecutive=%s, baseDate=%s JST%n",
				timeCol, linkCol, skipHeader, transportCol, excludeTransport, pidCol, dedupConsecutive, baseDate);

		Map<String, Map<Long, Integer>> data = new HashMap<>();
		int count = 0;
		for (File file : files) {
			System.out.printf("[%d/%d] ", ++count, files.length);
			calculate(file.getAbsolutePath(), data, timeCol, linkCol, skipHeader,
					transportCol, excludeTransport, pidCol, dedupConsecutive, baseStartMs);
		}
		write(outputFile, data);
		System.out.printf("Done. %d unique links written to %s%n", data.size(), outputFile);
	}
}
