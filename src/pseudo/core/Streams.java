package pseudo.core;

import java.util.Objects;

/**
 * Factory for independent deterministic streams keyed by (seed, draw, personId).
 */
public final class Streams {

	private Streams() {
	}

	public static Stream of(long seed, Draw draw, long personId) {
		Objects.requireNonNull(draw, "draw must not be null");
		long mixed = Stream.mix(Stream.mix(Stream.mix(seed) ^ draw.id) ^ personId);
		return new Stream(mixed);
	}
}
