package pseudo.core;

import java.util.Locale;

/**
 * Canonical locale-independent number formatter for V3.3 tables v1.
 * Rejects non-finite numbers and normalizes negative zero so "-0.0..." never appears.
 */
public final class PointFormat {

	private PointFormat() {
	}

	public static String lonLat(double value) {
		requireFinite("coordinate", value);
		String formatted = String.format(Locale.ROOT, "%.7f", value == 0.0 ? 0.0 : value);
		return "-0.0000000".equals(formatted) ? "0.0000000" : formatted;
	}

	public static String metres(double value) {
		requireFinite("metres", value);
		String formatted = String.format(Locale.ROOT, "%.1f", value == 0.0 ? 0.0 : value);
		return "-0.0".equals(formatted) ? "0.0" : formatted;
	}

	public static String weight(double value) {
		requireFinite("weight", value);
		String formatted = String.format(Locale.ROOT, "%.6f", value == 0.0 ? 0.0 : value);
		return "-0.000000".equals(formatted) ? "0.000000" : formatted;
	}

	private static void requireFinite(String kind, double value) {
		if (!Double.isFinite(value)) {
			throw new IllegalArgumentException("Non-finite " + kind + ": " + value);
		}
	}
}
