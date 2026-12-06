package pseudo.core;

import java.util.Locale;

/**
 * Builds and splits 64-bit V3.3 person identifiers:
 * {@code gcode * 1_000_000_000L + householdNumber * 100L + slot}.
 */
public final class PersonId {

	private static final long GCODE_SCALE = 1_000_000_000L;
	private static final long HOUSEHOLD_SCALE = 100L;
	private static final long MAX_HOUSEHOLD_EXCLUSIVE = 10_000_000L;
	private static final int MIN_SLOT = 1;
	private static final int MAX_SLOT = 31;

	private PersonId() {
	}

	public static long of(String gcode, long householdNumber, int slot) {
		int gcodeNum = parseGcode(gcode);
		if (householdNumber < 0L || householdNumber >= MAX_HOUSEHOLD_EXCLUSIVE) {
			throw new IllegalArgumentException(
					"householdNumber must be in [0, 10_000_000): " + householdNumber);
		}
		if (slot < MIN_SLOT || slot > MAX_SLOT) {
			throw new IllegalArgumentException(
					"slot must be in [1, 31]: " + slot);
		}
		return gcodeNum * GCODE_SCALE + householdNumber * HOUSEHOLD_SCALE + slot;
	}

	public static String gcode(long id) {
		validateId(id);
		return String.format(Locale.ROOT, "%05d", id / GCODE_SCALE);
	}

	public static long householdNumber(long id) {
		validateId(id);
		return (id % GCODE_SCALE) / HOUSEHOLD_SCALE;
	}

	public static int slot(long id) {
		validateId(id);
		return (int) (id % HOUSEHOLD_SCALE);
	}

	private static int parseGcode(String gcode) {
		if (gcode == null || gcode.length() != 5) {
			throw new IllegalArgumentException("gcode must be 5 ASCII digits: " + gcode);
		}
		int value = 0;
		for (int i = 0; i < 5; i++) {
			char c = gcode.charAt(i);
			if (c < '0' || c > '9') {
				throw new IllegalArgumentException("gcode must be 5 ASCII digits: " + gcode);
			}
			value = value * 10 + (c - '0');
		}
		if (value == 0) {
			throw new IllegalArgumentException("gcode must not be 00000");
		}
		return value;
	}

	private static void validateId(long id) {
		if (id < GCODE_SCALE || id >= 100_000L * GCODE_SCALE) {
			throw new IllegalArgumentException("invalid personId: " + id);
		}
		int slot = (int) (id % HOUSEHOLD_SCALE);
		if (slot < MIN_SLOT || slot > MAX_SLOT) {
			throw new IllegalArgumentException("invalid slot in personId: " + id);
		}
	}
}
