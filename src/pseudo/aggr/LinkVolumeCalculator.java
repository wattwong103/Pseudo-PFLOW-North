package pseudo.aggr;

import java.io.*;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import pseudo.res.ETransport;
import util.PathResolver;

/** Writes link_volume.csv: per road link, the number of trajectory rows on it in each hour of the
 *  base day. Every row with a link counts except walking (WALK) and rail (TRAIN), so this is people
 *  travelling by bicycle, car or bus, not vehicles: a car with two people counts twice. */
public class LinkVolumeCalculator {

	private static final long TIME_INTERVAL_MS = 3600L * 1000L;   // 1-hour bins
	private static final long DAY_MS = 24L * 3600L * 1000L;

	/** Hour (0..23) of the base day from a unix epoch millisecond timestamp,
	 *  counted from the base day's 00:00 JST and clamped to the day (see BaseDay).
	 *  Dividing the raw timestamp gave hours since 1970, which never matched the
	 *  0..23 keys write() looks up, so every link came out as 24 zeros; wrapping
	 *  onto a 24-hour clock put 23:55 on 30 September in hour 23 of 1 October.
	 *
	 *  For trajectories whose column layout differs (business traffic, taxi),
	 *  use LinkVolumeCalculatorGeneric, which takes the column indices as
	 *  arguments and applies the same rule. */
	static long hourOfBaseDay(long unixMs, long baseStartMs) {
		return BaseDay.bin(unixMs, baseStartMs, TIME_INTERVAL_MS, (int) (DAY_MS / TIME_INTERVAL_MS));
	}

	static void calcurate(String filename, Map<String, Map<Long,Integer>> data, long baseStartMs) { // package-private for tests
		System.out.println(filename);
		long outside = 0, total = 0;
		try (BufferedReader br = new BufferedReader(new FileReader(filename));){
            String line;
            while ((line = br.readLine()) != null) {	
            	String[] items = line.split(",", -1);
            	long ms = Long.valueOf(items[1]);
            	total++;
            	if (BaseDay.outside(ms, baseStartMs)) outside++;
            	long time = hourOfBaseDay(ms, baseStartMs);
            	ETransport transport = ETransport.getType(Integer.valueOf(items[5]));
            	String link = String.valueOf(items[8]);
            	// People on a road link: rail and people walking are left out (upstream 1a653bf)
            	if (link.equals("") !=true && transport != ETransport.TRAIN && transport != ETransport.WALK) {
            		Map<Long,Integer> vols = data.containsKey(link) ? data.get(link) : new HashMap<>();
            		int volume = vols.containsKey(time) ? vols.get(time) : 0;
            		vols.put(time, volume+1);
            		data.put(link, vols);
            	}
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        BaseDay.report(filename, outside, total, baseStartMs);
	}

	public static void write(String filename, Map<String, Map<Long,Integer>> data) {
		long numSteps = DAY_MS / TIME_INTERVAL_MS;
		try(BufferedWriter bw = new BufferedWriter(new FileWriter(filename));){
			for (Map.Entry<String, Map<Long,Integer>> e : data.entrySet()) {
				Map<Long,Integer> vols = e.getValue();
				String line = String.format("%s", e.getKey());
				for (long i = 0; i < numSteps; i++) {
					int vol = vols.containsKey(i) ? vols.get(i) : 0;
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
        String dir;
        InputStream inputStream = LinkVolumeCalculator.class.getClassLoader().getResourceAsStream("config.properties");
        if (inputStream == null) {
            throw new FileNotFoundException("config.properties file not found in the classpath");
        }
        Properties prop = new Properties();
        prop.load(inputStream);

        dir = PathResolver.resolve(prop.getProperty("root"));
        // the day the generator wrote: trajectory.baseYear-10-01 (configureCalendar)
        int baseYear = Integer.parseInt(prop.getProperty("trajectory.baseYear", "2020"));
        long baseStartMs = BaseDay.startMsForYear(baseYear);
        System.out.printf("base day %d-10-01 JST%n", baseYear);
        String inputDir = String.format("%s/trajectory/", dir);
        String outputDir = String.format("%s/link_volume/", dir);
        int start = 13;
        int end = 13;

        for (int i = start; i <= end; i++) {
            // create directory
            File prefDir = new File(outputDir, String.valueOf(i));
            System.out.println("Start prefecture:" + i + prefDir.mkdirs());
            File[] files = (new File(inputDir, String.valueOf(i))).listFiles();

            Map<String, Map<Long,Integer>> data = new HashMap<>();
            int count = 0;
            assert files != null;
            for (File file : files){
                System.out.printf("%d %d%n", count++, files.length);
                calcurate(file.getAbsolutePath(), data, baseStartMs);
            }
            write(String.format("%s/link_volume.csv", prefDir.getAbsolutePath()), data);
        }
		

		System.out.println("end");
	}
}
