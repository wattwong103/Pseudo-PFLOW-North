package pseudo.core;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe per-municipality failure and note accumulator (V3.3 design 6.1, S2 Task 9).
 * Deduplicates failure counts per {@code (gcode, reason, personId)} and splits by {@code car_access}.
 */
public final class FailureCounts {

	private static final class CityBucket {
		private final Map<String, Set<Long>> seenPersonsByReason = new HashMap<>();
		private final Map<String, Long> failures = new TreeMap<>();
		private final Map<String, long[]> failuresByCarAccess = new TreeMap<>();
		private final Map<String, Long> notes = new TreeMap<>();

		synchronized void addFailure(String reason, long personId, boolean carAccess) {
			Set<Long> seen = seenPersonsByReason.computeIfAbsent(reason, k -> new HashSet<>());
			if (seen.add(personId)) {
				failures.merge(reason, 1L, Long::sum);
				long[] byCar = failuresByCarAccess.computeIfAbsent(reason, k -> new long[2]);
				byCar[carAccess ? 1 : 0]++;
			}
		}

		synchronized void addNote(String name, long n) {
			notes.merge(name, n, Long::sum);
		}

		synchronized long failureCount(String reason) {
			return failures.getOrDefault(reason, 0L);
		}

		synchronized long failureCountByCarAccess(String reason, boolean carAccess) {
			long[] byCar = failuresByCarAccess.get(reason);
			if (byCar == null) {
				return 0L;
			}
			return byCar[carAccess ? 1 : 0];
		}

		synchronized long noteCount(String name) {
			return notes.getOrDefault(name, 0L);
		}

		synchronized Snapshot snapshot() {
			Map<String, Long> fCopy = new TreeMap<>(failures);
			Map<String, long[]> carCopy = new TreeMap<>();
			for (Map.Entry<String, long[]> e : failuresByCarAccess.entrySet()) {
				long[] v = e.getValue();
				carCopy.put(e.getKey(), new long[]{v[0], v[1]});
			}
			Map<String, Long> nCopy = new TreeMap<>(notes);
			return new Snapshot(fCopy, carCopy, nCopy);
		}
	}

	private static final class Snapshot {
		final Map<String, Long> failures;
		final Map<String, long[]> failuresByCarAccess;
		final Map<String, Long> notes;

		Snapshot(
				Map<String, Long> failures,
				Map<String, long[]> failuresByCarAccess,
				Map<String, Long> notes) {
			this.failures = failures;
			this.failuresByCarAccess = failuresByCarAccess;
			this.notes = notes;
		}
	}

	private final ConcurrentHashMap<String, CityBucket> buckets = new ConcurrentHashMap<>();

	public void ensureCity(String gcode) {
		requireNonEmpty("gcode", gcode);
		buckets.computeIfAbsent(gcode, k -> new CityBucket());
	}

	public void add(String gcode, String reason, long personId, boolean carAccess) {
		requireNonEmpty("gcode", gcode);
		requireNonEmpty("reason", reason);
		buckets.computeIfAbsent(gcode, k -> new CityBucket())
				.addFailure(reason, personId, carAccess);
	}

	public void note(String gcode, String name, long n) {
		requireNonEmpty("gcode", gcode);
		requireNonEmpty("name", name);
		if (n < 0L) {
			throw new IllegalArgumentException("note increment must be >= 0, got " + n);
		}
		buckets.computeIfAbsent(gcode, k -> new CityBucket())
				.addNote(name, n);
	}

	public long failureCount(String gcode, String reason) {
		requireNonEmpty("gcode", gcode);
		requireNonEmpty("reason", reason);
		CityBucket b = buckets.get(gcode);
		return b == null ? 0L : b.failureCount(reason);
	}

	public long failureCountByCarAccess(String gcode, String reason, boolean carAccess) {
		requireNonEmpty("gcode", gcode);
		requireNonEmpty("reason", reason);
		CityBucket b = buckets.get(gcode);
		return b == null ? 0L : b.failureCountByCarAccess(reason, carAccess);
	}

	public long noteCount(String gcode, String name) {
		requireNonEmpty("gcode", gcode);
		requireNonEmpty("name", name);
		CityBucket b = buckets.get(gcode);
		return b == null ? 0L : b.noteCount(name);
	}

	public Set<String> cities() {
		return Collections.unmodifiableSet(new TreeSet<>(buckets.keySet()));
	}

	public String toJson() {
		Map<String, Snapshot> sortedCities = new TreeMap<>();
		for (Map.Entry<String, CityBucket> e : buckets.entrySet()) {
			sortedCities.put(e.getKey(), e.getValue().snapshot());
		}

		StringBuilder sb = new StringBuilder(512);
		sb.append('{');
		int cityIdx = 0;
		for (Map.Entry<String, Snapshot> entry : sortedCities.entrySet()) {
			if (cityIdx++ > 0) {
				sb.append(',');
			}
			String gcode = entry.getKey();
			Snapshot snap = entry.getValue();

			sb.append("\n  \"").append(jsonEscape(gcode)).append("\": {\n");

			// 1. failures
			sb.append("    \"failures\": {");
			int fIdx = 0;
			for (Map.Entry<String, Long> fe : snap.failures.entrySet()) {
				if (fIdx++ > 0) {
					sb.append(',');
				}
				sb.append("\n      \"").append(jsonEscape(fe.getKey())).append("\": ").append(fe.getValue());
			}
			if (!snap.failures.isEmpty()) {
				sb.append("\n    ");
			}
			sb.append("},\n");

			// 2. failures_by_car_access
			sb.append("    \"failures_by_car_access\": {");
			int cIdx = 0;
			for (Map.Entry<String, long[]> ce : snap.failuresByCarAccess.entrySet()) {
				if (cIdx++ > 0) {
					sb.append(',');
				}
				long[] counts = ce.getValue();
				sb.append("\n      \"").append(jsonEscape(ce.getKey())).append("\": {\n")
						.append("        \"0\": ").append(counts[0]).append(",\n")
						.append("        \"1\": ").append(counts[1]).append("\n")
						.append("      }");
			}
			if (!snap.failuresByCarAccess.isEmpty()) {
				sb.append("\n    ");
			}
			sb.append("},\n");

			// 3. notes
			sb.append("    \"notes\": {");
			int nIdx = 0;
			for (Map.Entry<String, Long> ne : snap.notes.entrySet()) {
				if (nIdx++ > 0) {
					sb.append(',');
				}
				sb.append("\n      \"").append(jsonEscape(ne.getKey())).append("\": ").append(ne.getValue());
			}
			if (!snap.notes.isEmpty()) {
				sb.append("\n    ");
			}
			sb.append("}\n");

			sb.append("  }");
		}
		if (!sortedCities.isEmpty()) {
			sb.append('\n');
		}
		sb.append("}\n");
		return sb.toString();
	}

	private static void requireNonEmpty(String field, String value) {
		if (value == null || value.trim().isEmpty()) {
			throw new IllegalArgumentException(field + " must be non-empty");
		}
	}

	private static String jsonEscape(String s) {
		StringBuilder out = new StringBuilder(s.length());
		for (int i = 0; i < s.length(); i++) {
			char ch = s.charAt(i);
			switch (ch) {
			case '"': out.append("\\\""); break;
			case '\\': out.append("\\\\"); break;
			case '\b': out.append("\\b"); break;
			case '\f': out.append("\\f"); break;
			case '\n': out.append("\\n"); break;
			case '\r': out.append("\\r"); break;
			case '\t': out.append("\\t"); break;
			default:
				if (ch < 0x20) {
					out.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
				} else {
					out.append(ch);
				}
			}
		}
		return out.toString();
	}
}
