package pseudo.aggr;

import java.io.*;
import java.util.*;

import jp.ac.ut.csis.pflow.geom2.Mesh;
import jp.ac.ut.csis.pflow.geom2.MeshUtils;

public class MeshVolumeCalculator {

	private static final long TIME_INTERVAL_MS = 360 * 1000;   // 6-minute bins
	private static final long DAY_MS = 24L * 3600L * 1000L;
	private static final int MAX_STEPS = (int) (DAY_MS / TIME_INTERVAL_MS);

	/** 6-min step (0..239) of the base day, from a unix epoch millisecond timestamp.
	 *  Counted from the base day's 00:00 JST and clamped to the day (see BaseDay):
	 *  dividing the raw epoch ms froze every agent in its first mesh, and wrapping
	 *  onto a 24-hour clock counted a person crossing midnight twice. */
	static int stepOfBaseDay(long unixMs, long baseStartMs) {
		return BaseDay.bin(unixMs, baseStartMs, TIME_INTERVAL_MS, MAX_STEPS);
	}

	/** Each person is counted once in every step: in the mesh of the point that
	 *  opens the step range, from midnight to the first point, between points, and
	 *  from the last point to the end of the day (also for the file's last person). */
	static void calcurate(String filename, Map<String, List<Integer>> data, long baseStartMs) {
		System.out.println(filename);
		long outside = 0, total = 0;
		try (BufferedReader br = new BufferedReader(new FileReader(filename));){
            String line;
            int preid = 0, prestep = 0;
            int maxSteps = MAX_STEPS;
            List<Integer> vals = null, prevals = null;
            while ((line = br.readLine()) != null) {
            	String[] items = line.split(",");
            	int id = Integer.valueOf(items[0]);
            	long ms = Long.valueOf(items[1]);
            	total++;
            	if (BaseDay.outside(ms, baseStartMs)) outside++;
            	int step = stepOfBaseDay(ms, baseStartMs);
            	double lon = Double.valueOf(items[3]);
            	double lat = Double.valueOf(items[4]);
            	
            	// create a list
            	Mesh mesh = MeshUtils.createMesh(4, lon, lat);
            	String code = mesh.getCode();
            	if (data.containsKey(code)){
            		vals = data.get(code);
            	}else {
            		vals = new ArrayList<>();
            		for (int i = 0; i < maxSteps; i++) {
            			vals.add(0);
            		}
            		data.put(code, vals);
            	}
            
            	// set value to list
            	if (preid != id) {
            		// 0 ~ time
                	for (int i = 0; i <= step && i < maxSteps; i++) {
                		vals.set(i, vals.get(i)+1);
                	}
                	// time ~ max: the previous person's last step is already counted
                	if (prevals != null) {
                		for (int i = prestep + 1; i < maxSteps; i++) {
                			prevals.set(i, prevals.get(i)+1);
	                	}
                	}
            	}else {
            		for (int i = prestep+1; i <= step && i < maxSteps; i++) {
                		vals.set(i, vals.get(i)+1);
                	}
            	}
           
            	// Never rewind: a row earlier than the last step reached (overlapping legs)
            	// adds nothing, and must not make later rows count those steps again, nor
            	// move the person: the close-out counts the rest of the day in the mesh where
            	// prestep was reached. Decided before prestep and preid change.
            	if (preid != id || step >= prestep) {
            		prevals = vals;
            	}
            	prestep = (preid == id) ? Math.max(prestep, step) : step;
            	preid = id;
            }
            // the file's last person: to the end of the day
            if (prevals != null) {
            	for (int i = prestep + 1; i < maxSteps; i++) {
            		prevals.set(i, prevals.get(i)+1);
            	}
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        BaseDay.report(filename, outside, total, baseStartMs);
	}
	
	
	public static void write(String filename, Map<String, List<Integer>> data) {
		try(BufferedWriter bw = new BufferedWriter(new FileWriter(filename));){
			for (Map.Entry<String, List<Integer>> e : data.entrySet()) {
				List<Integer> vols = e.getValue();
				String line = String.format("%s", e.getKey());
				for (int i = 0; i < vols.size(); i++) {
					int vol = vols.get(i);
					line = String.format("%s,%d", line, vol);
				}
				bw.write(line);
				bw.newLine();
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
	}

	public static void main(String[] args) throws IOException {
		// CLI mode:  MeshVolumeCalculator <inputDir> <outputFile> [baseDate=2020-10-01]
		//   <inputDir>  = directory of trajectory_*.csv (all treated as one set)
		//   <outputFile>= mesh_volume.csv (area, 240 six-min bins, 500m mesh)
		//   [baseDate]  = the trajectories' day (yyyy-MM-dd, JST): trajectory.baseYear-10-01
		// Trajectory layout assumed: pid,timeMs,dt,lon,lat,...  (v2/v3 standard).
		// No arguments: the legacy config-driven mode below.
		if (args.length == 1) {
			System.err.println("Usage: MeshVolumeCalculator <inputDir> <outputFile> [baseDate=" + BaseDay.DEFAULT_DATE + "]");
			System.err.println("  (no arguments: config.properties mode)");
			System.exit(1);
		}
		if (args.length >= 2) {
			String inputDir = args[0];
			String outputFile = args[1];
			String baseDate = args.length > 2 ? args[2] : BaseDay.DEFAULT_DATE;
			long baseStartMs = BaseDay.startMs(baseDate);
			File inDir = new File(inputDir);
			File[] files = inDir.listFiles((d, n) -> n.endsWith(".csv"));
			if (files == null || files.length == 0) {
				System.err.println("No CSV files in: " + inputDir);
				System.exit(2);
			}
			Arrays.sort(files);
			System.out.printf("Input dir: %s (%d files) -> %s, base day %s JST%n", inputDir, files.length, outputFile, baseDate);
			Map<String, List<Integer>> data = new HashMap<>();
			int count = 0;
			for (File file : files) {
				System.out.printf("[%d/%d] ", ++count, files.length);
				calcurate(file.getAbsolutePath(), data, baseStartMs);
			}
			File parent = new File(outputFile).getParentFile();
			if (parent != null) parent.mkdirs();
			write(outputFile, data);
			System.out.printf("Done. %d meshes written to %s%n", data.size(), outputFile);
			return;
		}

		// Legacy config-driven mode (root/trajectory/<pref>/ -> root/mesh_volume/<pref>/)
        InputStream inputStream = MeshVolumeCalculator.class.getClassLoader().getResourceAsStream("config.properties");
        if (inputStream == null) {
            throw new FileNotFoundException("config.properties file not found in the classpath");
        }
        Properties prop = new Properties();
        prop.load(inputStream);

        String dir = prop.getProperty("root");
        // the day the generator wrote: trajectory.baseYear-10-01 (configureCalendar)
        int baseYear = Integer.parseInt(prop.getProperty("trajectory.baseYear", "2020"));
        long baseStartMs = BaseDay.startMsForYear(baseYear);
        System.out.printf("base day %d-10-01 JST%n", baseYear);
        String inputDir = String.format("%s/trajectory/", dir);
        String outputDir = String.format("%s/mesh_volume/", dir);
        int start = 22;
        int end = 22;

        for (int i = start; i <=end; i++) {
            File prefDir = new File(outputDir, String.valueOf(i));
            System.out.println("Start prefecture:" + i + prefDir.mkdirs());
            File[] files = (new File(inputDir, String.valueOf(i))).listFiles();

            assert files != null;
            Arrays.sort(files);
            Map<String, List<Integer>> data = new HashMap<>();

            int count = 0;
            for (File file : files) {
                System.out.printf("%d %d%n", count++, files.length);
                calcurate(file.getAbsolutePath(), data, baseStartMs);
            }
            write(String.format("%s/mesh_volume.csv", prefDir.getAbsolutePath()), data);
        }
		System.out.println("end");
	}
}
