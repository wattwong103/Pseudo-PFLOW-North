package pseudo.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import pseudo.res.GLonLat;

/**
 * Immutable, thread-safe spatial index of bus-stop points loaded from MLIT National Land
 * Numerical Information ({@code P11-22_<pref>_GML.zip}) archives (V3.3 Stage S3 Task 10).
 */
public final class BusStops {

	public static final String MAX_SEARCH_DISTANCE_KEY = "max.busstop.search.distance";
	public static final double DEFAULT_MAX_SEARCH_DISTANCE_M = 500.0;

	private static final double CELL_DEG = 0.005; // ~500 m grid cells
	private static final Pattern POS_PATTERN =
			Pattern.compile("<gml:pos>\\s*([-+]?\\d+(?:\\.\\d+)?)\\s+([-+]?\\d+(?:\\.\\d+)?)\\s*</gml:pos>");

	private final GLonLat[] stops;
	private final double[] stopLons;
	private final double[] stopLats;
	private final Map<Long, int[]> grid;
	/** Prefectures whose stop file was loaded, sorted; null for an index built in memory ({@link #of}). */
	private final List<String> loadedPrefs;
	/** Neighbour prefectures whose stop file was absent, sorted; null for an index built in memory. */
	private final List<String> missingPrefs;

	private BusStops(List<GLonLat> deduplicated) {
		this(deduplicated, null, null);
	}

	private BusStops(List<GLonLat> deduplicated, List<String> loadedPrefs, List<String> missingPrefs) {
		this.loadedPrefs = loadedPrefs == null ? null : List.copyOf(loadedPrefs);
		this.missingPrefs = missingPrefs == null ? null : List.copyOf(missingPrefs);
		int n = deduplicated.size();
		this.stops = deduplicated.toArray(new GLonLat[0]);
		this.stopLons = new double[n];
		this.stopLats = new double[n];
		Map<Long, List<Integer>> buckets = new HashMap<>(Math.max(16, n));
		for (int i = 0; i < n; i++) {
			GLonLat p = this.stops[i];
			double lon = p.getLon();
			double lat = p.getLat();
			this.stopLons[i] = lon;
			this.stopLats[i] = lat;
			long key = packCell(cellCoord(lon), cellCoord(lat));
			buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(Integer.valueOf(i));
		}
		Map<Long, int[]> built = new HashMap<>(buckets.size() * 2);
		for (Map.Entry<Long, List<Integer>> e : buckets.entrySet()) {
			List<Integer> list = e.getValue();
			int[] arr = new int[list.size()];
			for (int i = 0; i < list.size(); i++) {
				arr[i] = list.get(i).intValue();
			}
			built.put(e.getKey(), arr);
		}
		this.grid = Collections.unmodifiableMap(built);
	}

	private static int cellCoord(double deg) {
		return (int) Math.floor(deg / CELL_DEG);
	}

	private static long packCell(int gx, int gy) {
		return (((long) gx) << 32) | (gy & 0xffffffffL);
	}

	/**
	 * Resolve required positive finite setting {@code max.busstop.search.distance} (metres).
	 */
	public static double resolveMaxSearchDistanceM(Properties prop) {
		if (prop == null) {
			throw new IllegalArgumentException("Required setting " + MAX_SEARCH_DISTANCE_KEY + " is missing (null properties)");
		}
		String raw = prop.getProperty(MAX_SEARCH_DISTANCE_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			throw new IllegalArgumentException("Required setting " + MAX_SEARCH_DISTANCE_KEY + " is missing or blank");
		}
		final double val;
		try {
			val = Double.parseDouble(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(
					"Setting " + MAX_SEARCH_DISTANCE_KEY + " must be a positive finite number, got '" + raw + "'", e);
		}
		if (!Double.isFinite(val) || val <= 0.0) {
			throw new IllegalArgumentException(
					"Setting " + MAX_SEARCH_DISTANCE_KEY + " must be > 0 and finite, got " + val);
		}
		return val;
	}

	private static String normalizePref(String raw) {
		if (raw == null || raw.trim().isEmpty()) {
			throw new IllegalArgumentException("Prefecture code must not be empty");
		}
		final int code;
		try {
			code = Integer.parseInt(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid prefecture code '" + raw + "' (expected 1..47)", e);
		}
		if (code < 1 || code > 47) {
			throw new IllegalArgumentException("Prefecture code out of range 1..47: " + code);
		}
		return String.format(Locale.ROOT, "%02d", code);
	}

	private static String pointKey(double lon, double lat) {
		return PointFormat.lonLat(lon) + "," + PointFormat.lonLat(lat);
	}

	/**
	 * Build a {@link BusStops} index from an in-memory list of stops, deduplicated by formatted
	 * 6-decimal coordinate in list order.
	 */
	public static BusStops of(List<GLonLat> rawStops) {
		Objects.requireNonNull(rawStops, "rawStops");
		Map<String, GLonLat> unique = new LinkedHashMap<>(rawStops.size() * 2);
		for (GLonLat p : rawStops) {
			Objects.requireNonNull(p, "stop point");
			double lon = p.getLon();
			double lat = p.getLat();
			if (!Double.isFinite(lon) || !Double.isFinite(lat) || lon < -180.0 || lon > 180.0 || lat < -90.0 || lat > 90.0) {
				throw new IllegalArgumentException("Invalid bus stop coordinate: (" + lon + ", " + lat + ")");
			}
			unique.putIfAbsent(pointKey(lon, lat), new GLonLat(lon, lat, null));
		}
		return new BusStops(new ArrayList<>(unique.values()));
	}

	/**
	 * Load {@code P11-22_<pref>_GML.zip} for every listed prefecture from {@code busStopDir}.
	 * Stops loudly if any required archive is missing, unreadable, lacks its {@code P11-22_<pref>.xml} entry, or
	 * holds no {@code <gml:pos>} stop (register R9).
	 */
	public static BusStops load(Path busStopDir, List<String> prefs) {
		return load(busStopDir, prefs, List.of());
	}

	/**
	 * Load the stop files of the run's own prefectures ({@code requiredPrefs}, each required as in
	 * {@link #load(Path, List)}) and of the neighbour prefectures ({@code optionalPrefs}) whose file is present
	 * (North, 8 Dec 2026: stops across the border are loaded when present, and each missing file is recorded; no
	 * run stops for one). A neighbour file that is present but unreadable, without its entry or without a stop
	 * stops the run like a required one. A neighbour also listed as required is required.
	 *
	 * <p>Stops are read in the order: required prefectures as given, then the present neighbours by code, so a run
	 * whose neighbour files are all absent reads exactly the stops it read before.
	 */
	public static BusStops load(Path busStopDir, List<String> requiredPrefs, List<String> optionalPrefs) {
		Objects.requireNonNull(busStopDir, "busStopDir");
		Objects.requireNonNull(requiredPrefs, "requiredPrefs");
		Objects.requireNonNull(optionalPrefs, "optionalPrefs");
		if (requiredPrefs.isEmpty()) {
			throw new IllegalArgumentException("prefs must not be empty");
		}

		Set<String> required = new LinkedHashSet<>(requiredPrefs.size() * 2);
		for (String pref : requiredPrefs) {
			required.add(normalizePref(pref));
		}
		Set<String> optional = new TreeSet<>();
		for (String pref : optionalPrefs) {
			String code = normalizePref(pref);
			if (!required.contains(code)) {
				optional.add(code);
			}
		}

		Map<String, Path> zipFiles = new LinkedHashMap<>((required.size() + optional.size()) * 2);
		for (String pref : required) {
			Path zipPath = zipPathOf(busStopDir, pref);
			if (!Files.isRegularFile(zipPath)) {
				throw new IllegalStateException("Missing bus-stop file: " + zipPath);
			}
			zipFiles.put(pref, zipPath);
		}
		List<String> missing = new ArrayList<>();
		for (String pref : optional) {
			Path zipPath = zipPathOf(busStopDir, pref);
			if (Files.isRegularFile(zipPath)) {
				zipFiles.put(pref, zipPath);
			} else {
				missing.add(pref);
				System.err.println("NOTE bus stops: no " + zipPath.getFileName() + " in " + busStopDir
						+ "; stops in prefecture " + pref + " across the border are not loaded (recorded in"
						+ " trip_counts.json bus_stop_prefs.missing)");
			}
		}

		Map<String, GLonLat> unique = new LinkedHashMap<>();
		for (Map.Entry<String, Path> e : zipFiles.entrySet()) {
			loadZipInto(e.getValue(), e.getKey(), unique);
		}
		List<String> loaded = new ArrayList<>(new TreeSet<>(zipFiles.keySet()));
		return new BusStops(new ArrayList<>(unique.values()), loaded, missing);
	}

	private static Path zipPathOf(Path busStopDir, String pref) {
		return busStopDir.resolve("P11-22_" + pref + "_GML.zip");
	}

	/**
	 * Prefectures whose stop file was loaded, sorted by code; null when this index was built in memory
	 * ({@link #of}), so no file was read.
	 */
	public List<String> loadedPrefs() {
		return loadedPrefs;
	}

	/**
	 * Neighbour prefectures whose stop file was absent, sorted by code; null when this index was built in memory.
	 */
	public List<String> missingPrefs() {
		return missingPrefs;
	}

	private static void loadZipInto(Path zipPath, String pref, Map<String, GLonLat> unique) {
		String prefEntry = "P11-22_" + pref + ".xml";
		long stopCount = 0L;
		try (ZipFile zf = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8)) {
			List<ZipEntry> xmlEntries = new ArrayList<>();
			boolean hasPrefEntry = false;
			for (ZipEntry entry : Collections.list(zf.entries())) {
				String name = entry.getName();
				if (!entry.isDirectory() && name.toLowerCase(Locale.ROOT).endsWith(".xml") && !name.contains("KS-META")) {
					xmlEntries.add(entry);
					hasPrefEntry |= name.substring(name.lastIndexOf('/') + 1).equalsIgnoreCase(prefEntry);
				}
			}
			if (xmlEntries.isEmpty()) {
				throw new IllegalStateException("No GML XML entry found in bus-stop archive: " + zipPath);
			}
			if (!hasPrefEntry) {
				throw new IllegalStateException("Bus-stop archive " + zipPath + " has no " + prefEntry + " entry");
			}
			xmlEntries.sort(Comparator.comparing(ZipEntry::getName));

			for (ZipEntry xmlEntry : xmlEntries) {
				try (BufferedReader br = new BufferedReader(
						new InputStreamReader(zf.getInputStream(xmlEntry), StandardCharsets.UTF_8))) {
					String line;
					long lineNo = 0L;
					while ((line = br.readLine()) != null) {
						lineNo++;
						if (!line.contains("gml:pos")) {
							continue;
						}
						Matcher m = POS_PATTERN.matcher(line);
						boolean matched = false;
						while (m.find()) {
							matched = true;
							double lat = Double.parseDouble(m.group(1));
							double lon = Double.parseDouble(m.group(2));
							if (!Double.isFinite(lon) || !Double.isFinite(lat)
									|| lon < -180.0 || lon > 180.0 || lat < -90.0 || lat > 90.0) {
								throw new IllegalArgumentException(
										"Out-of-range bus stop coordinate (" + lon + ", " + lat + ") in "
												+ zipPath + "!" + xmlEntry.getName() + ":" + lineNo);
							}
							unique.putIfAbsent(pointKey(lon, lat), new GLonLat(lon, lat, null));
							stopCount++;
						}
						if (!matched && line.contains("<gml:pos>")) {
							throw new IllegalArgumentException(
									"Malformed <gml:pos> in " + zipPath + "!" + xmlEntry.getName() + ":" + lineNo);
						}
					}
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed reading bus-stop archive " + zipPath, e);
		}
		if (stopCount == 0L) {
			throw new IllegalStateException("No bus stop (<gml:pos>) found in bus-stop archive: " + zipPath);
		}
	}

	public int size() {
		return stops.length;
	}

	/**
	 * Nearest bus stop within {@code maxM} metres (inclusive), or {@code null} if none lies within reach.
	 * Ties in exact Hubeny distance are broken deterministically by load index.
	 */
	public GLonLat nearest(GLonLat p, double maxM) {
		Objects.requireNonNull(p, "p");
		return nearest(p.getLon(), p.getLat(), maxM);
	}

	public GLonLat nearest(double lon, double lat, double maxM) {
		if (!Double.isFinite(maxM) || maxM < 0.0) {
			throw new IllegalArgumentException("maxM must be non-negative and finite, got " + maxM);
		}
		if (stops.length == 0) {
			return null;
		}
		// Conservative degree envelope strictly bounding any Hubeny distance <= maxM.
		double dLat = maxM / 110_000.0 + 1e-6;
		double cosLat = Math.cos(Math.toRadians(Math.min(89.9, Math.abs(lat) + dLat)));
		double dLon = maxM / Math.max(1000.0, 111_000.0 * cosLat) + 1e-6;

		int gxMin = cellCoord(lon - dLon);
		int gxMax = cellCoord(lon + dLon);
		int gyMin = cellCoord(lat - dLat);
		int gyMax = cellCoord(lat + dLat);

		int bestIdx = -1;
		double bestDist = Double.POSITIVE_INFINITY;
		for (int gx = gxMin; gx <= gxMax; gx++) {
			for (int gy = gyMin; gy <= gyMax; gy++) {
				int[] bucket = grid.get(packCell(gx, gy));
				if (bucket == null) {
					continue;
				}
				for (int idx : bucket) {
					double d = DistanceUtils.distance(lon, lat, stopLons[idx], stopLats[idx]);
					if (d <= maxM) {
						if (bestIdx < 0 || d < bestDist || (d == bestDist && idx < bestIdx)) {
							bestDist = d;
							bestIdx = idx;
						}
					}
				}
			}
		}
		return bestIdx >= 0 ? stops[bestIdx] : null;
	}

	@Override
	public String toString() {
		return "BusStops[count=" + stops.length + ", Sample=" + Arrays.toString(
				Arrays.copyOf(stops, Math.min(3, stops.length))) + "]";
	}
}
