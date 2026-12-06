package pseudo.core;

/**
 * Deterministic SplitMix64 pseudo-random stream.
 * Implemented directly so values never vary across JDK versions.
 */
public final class Stream {

	private long state;

	public Stream(long seed) {
		this.state = seed;
	}

	static long mix(long z) {
		z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
		z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
		return z ^ (z >>> 31);
	}

	public long nextLong() {
		state += 0x9E3779B97F4A7C15L;
		return mix(state);
	}

	public double nextDouble() {
		return (nextLong() >>> 11) * 0x1.0p-53;
	}

	public int nextInt(int bound) {
		if (bound <= 0) {
			throw new IllegalArgumentException("bound must be positive: " + bound);
		}
		return (int) (nextDouble() * bound);
	}
}
