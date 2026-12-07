package pseudo.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.MultiLineString;
import org.locationtech.jts.io.WKTReader;

import jp.ac.ut.csis.pflow.routing4.res.DrmLink;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;

/**
 * Multi-prefecture DRM road network loader joining shared border nodes by node ID
 * and deduplicating shared boundary link GIDs (V3.3 Stage S3 Task 9).
 */
public final class RoadNetworks {

	public static final String PREFS_KEY_PREFIX = "road.prefs.";

	private RoadNetworks() {
	}

	private static int parsePrefCode(String raw, String context) {
		if (raw == null || raw.trim().isEmpty()) {
			throw new IllegalArgumentException("Empty prefecture code in " + context);
		}
		final int code;
		try {
			code = Integer.parseInt(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(
					"Invalid prefecture code '" + raw + "' in " + context + " (expected 1..47)", e);
		}
		if (code < 1 || code > 47) {
			throw new IllegalArgumentException(
					"Prefecture code out of range 1..47 in " + context + ": " + code);
		}
		return code;
	}

	private static String formatPref(int code) {
		return String.format(Locale.ROOT, "%02d", code);
	}

	/**
	 * Resolve the ordered list of two-digit prefecture codes to load for {@code pref}
	 * from {@code road.prefs.<pref>}, defaulting to {@code List.of("<2-digit pref>")}
	 * when the setting is absent.
	 */
	public static List<String> neighbours(String pref, Properties prop) {
		int homeCode = parsePrefCode(pref, "pref");
		String homeFormatted = formatPref(homeCode);
		if (prop == null) {
			return List.of(homeFormatted);
		}

		String trimmed = pref.trim();
		String rawKey = PREFS_KEY_PREFIX + trimmed;
		String raw = prop.getProperty(rawKey);
		if (raw == null) {
			String unpaddedKey = PREFS_KEY_PREFIX + homeCode;
			raw = prop.getProperty(unpaddedKey);
			if (raw != null) {
				rawKey = unpaddedKey;
			}
		}
		if (raw == null) {
			String paddedKey = PREFS_KEY_PREFIX + homeFormatted;
			raw = prop.getProperty(paddedKey);
			if (raw != null) {
				rawKey = paddedKey;
			}
		}
		if (raw == null) {
			return List.of(homeFormatted);
		}
		if (raw.trim().isEmpty()) {
			throw new IllegalArgumentException("Setting " + rawKey + " must not be empty");
		}

		String[] tokens = raw.split(",", -1);
		Set<String> seen = new LinkedHashSet<>(tokens.length * 2);
		for (String tok : tokens) {
			int code = parsePrefCode(tok, rawKey);
			seen.add(formatPref(code));
		}
		return Collections.unmodifiableList(new ArrayList<>(seen));
	}

	/**
	 * Load and join {@code drm_<pref>.tsv} files for all listed prefectures into one {@link Network}.
	 * Stops loudly if any listed file is absent or malformed.
	 */
	public static Network load(Path networkDir, List<String> prefs) {
		Objects.requireNonNull(networkDir, "networkDir");
		Objects.requireNonNull(prefs, "prefs");
		if (prefs.isEmpty()) {
			throw new IllegalArgumentException("prefs must not be empty");
		}

		Set<String> normalized = new LinkedHashSet<>(prefs.size() * 2);
		for (String pref : prefs) {
			normalized.add(formatPref(parsePrefCode(pref, "prefs")));
		}

		List<Path> files = new ArrayList<>(normalized.size());
		for (String pref : normalized) {
			Path file = networkDir.resolve("drm_" + pref + ".tsv");
			if (!Files.isRegularFile(file)) {
				throw new IllegalStateException("Missing road network file: " + file);
			}
			files.add(file);
		}

		Network network = new Network(true, false);
		WKTReader wktReader = new WKTReader();
		double[] endpoints = new double[4];

		for (Path file : files) {
			loadFileInto(file, network, wktReader, endpoints);
		}
		if (!network.isEmpty()) {
			// Eagerly build the JTS STRtree spatial index before any multi-threaded queryNode calls.
			network.queryNode(0.0, 0.0, 0.0, 0.0);
		}
		return network;
	}

	private static void loadFileInto(
			Path file,
			Network network,
			WKTReader wktReader,
			double[] endpoints) {
		long lineNo = 0L;
		try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			String record;
			while ((record = br.readLine()) != null) {
				lineNo++;
				if (record.isEmpty()) {
					continue;
				}
				int tab0 = record.indexOf('\t');
				if (tab0 <= 0) {
					throw new IllegalArgumentException(
							"Malformed DRM row (missing tab separator) in " + file + " at line " + lineNo);
				}
				String gid = record.substring(0, tab0);
				// Deduplicate shared boundary links before parsing WKT or mutating node adjacency lists.
				if (network.getLink(gid) != null) {
					continue;
				}

				String[] items = record.split("\t", -1);
				if (items.length < 13) {
					throw new IllegalArgumentException(
							"Expected at least 13 columns in " + file + " at line " + lineNo
									+ ", got " + items.length);
				}
				String src = items[1];
				String tgt = items[2];
				if (src.isEmpty() || tgt.isEmpty()) {
					throw new IllegalArgumentException(
							"Empty node ID in " + file + " at line " + lineNo);
				}

				final int length;
				final int rdwdcd;
				final int lanecd;
				final int regcd;
				final int rdclasscd;
				try {
					length = Integer.parseInt(items[3].trim());
					rdwdcd = Integer.parseInt(items[4].trim());
					lanecd = Integer.parseInt(items[5].trim());
					regcd = Integer.parseInt(items[6].trim());
					rdclasscd = Integer.parseInt(items[7].trim());
				} catch (NumberFormatException e) {
					throw new IllegalArgumentException(
							"Invalid integer column in " + file + " at line " + lineNo + ": " + e.getMessage(), e);
				}
				if (length < 0) {
					throw new IllegalArgumentException(
							"Negative link length " + length + " in " + file + " at line " + lineNo);
				}

				parseWktEndpoints(items[12].trim(), wktReader, endpoints, file, lineNo);
				double p0x = endpoints[0];
				double p0y = endpoints[1];
				double p1x = endpoints[2];
				double p1y = endpoints[3];

				boolean oneway = DrmLink.isOneway(regcd);
				Node n0;
				Node n1;
				if (DrmLink.isOnewayAndReverse(regcd)) {
					n0 = network.hasNode(tgt) ? network.getNode(tgt) : new Node(tgt, p1x, p1y);
					n1 = network.hasNode(src) ? network.getNode(src) : new Node(src, p0x, p0y);
				} else {
					n0 = network.hasNode(src) ? network.getNode(src) : new Node(src, p0x, p0y);
					n1 = network.hasNode(tgt) ? network.getNode(tgt) : new Node(tgt, p1x, p1y);
				}

				DrmLink link = new DrmLink(
						gid, n0, n1, length, length, length, oneway, rdclasscd, rdwdcd, lanecd);
				network.addLink(link);
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed reading road network file " + file + " at line " + lineNo, e);
		}
	}

	private static void parseWktEndpoints(
			String wkt,
			WKTReader wktReader,
			double[] out,
			Path file,
			long lineNo) {
		if (tryFastLinestringEndpoints(wkt, out)) {
			return;
		}
		try {
			Geometry geom = wktReader.read(wkt);
			LineString line = null;
			if (geom instanceof LineString) {
				line = (LineString) geom;
			} else if (geom instanceof MultiLineString && geom.getNumGeometries() > 0) {
				Geometry first = ((MultiLineString) geom).getGeometryN(0);
				if (first instanceof LineString) {
					line = (LineString) first;
				}
			}
			if (line == null || line.isEmpty() || line.getNumPoints() < 2) {
				throw new IllegalArgumentException(
						"Unsupported or empty WKT geometry in " + file + " at line " + lineNo);
			}
			Coordinate c0 = line.getCoordinateN(0);
			Coordinate cN = line.getCoordinateN(line.getNumPoints() - 1);
			if (!Double.isFinite(c0.x) || !Double.isFinite(c0.y)
					|| !Double.isFinite(cN.x) || !Double.isFinite(cN.y)) {
				throw new IllegalArgumentException(
						"Non-finite WKT coordinates in " + file + " at line " + lineNo);
			}
			out[0] = c0.x;
			out[1] = c0.y;
			out[2] = cN.x;
			out[3] = cN.y;
		} catch (IllegalArgumentException e) {
			throw e;
		} catch (Exception e) {
			throw new IllegalArgumentException(
					"Failed to parse WKT geometry in " + file + " at line " + lineNo + ": " + e.getMessage(), e);
		}
	}

	private static boolean tryFastLinestringEndpoints(String wkt, double[] out) {
		if (!wkt.startsWith("LINESTRING(") || wkt.charAt(wkt.length() - 1) != ')') {
			return false;
		}
		int bodyStart = "LINESTRING(".length();
		int bodyEnd = wkt.length() - 1;
		if (wkt.indexOf('(', bodyStart) >= 0 || wkt.indexOf(')', bodyStart) != bodyEnd) {
			return false;
		}
		int firstComma = wkt.indexOf(',', bodyStart);
		if (firstComma < 0 || firstComma >= bodyEnd) {
			return false;
		}
		int lastComma = wkt.lastIndexOf(',', bodyEnd - 1);
		if (lastComma < bodyStart) {
			return false;
		}
		for (int k = firstComma + 1; k < lastComma; k++) {
			char c = wkt.charAt(k);
			if (!((c >= '0' && c <= '9') || c == '.' || c == ',' || c == ' '
					|| c == '-' || c == '+' || c == 'e' || c == 'E')) {
				return false;
			}
		}
		if (!parseCoordPair(wkt, bodyStart, firstComma, out, 0)) {
			return false;
		}
		return parseCoordPair(wkt, lastComma + 1, bodyEnd, out, 2);
	}

	private static boolean parseCoordPair(String s, int start, int end, double[] out, int offset) {
		int i = start;
		while (i < end && s.charAt(i) == ' ') {
			i++;
		}
		int j = end;
		while (j > i && s.charAt(j - 1) == ' ') {
			j--;
		}
		int space = s.indexOf(' ', i);
		if (space <= i || space >= j) {
			return false;
		}
		int yStart = space + 1;
		while (yStart < j && s.charAt(yStart) == ' ') {
			yStart++;
		}
		if (yStart >= j || s.indexOf(' ', yStart) >= 0 && s.indexOf(' ', yStart) < j) {
			return false;
		}
		try {
			double x = Double.parseDouble(s.substring(i, space));
			double y = Double.parseDouble(s.substring(yStart, j));
			if (!Double.isFinite(x) || !Double.isFinite(y)) {
				return false;
			}
			out[offset] = x;
			out[offset + 1] = y;
			return true;
		} catch (NumberFormatException e) {
			return false;
		}
	}
}
