package pseudo.aggr;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * The base day of a trajectory file and the time bins counted from it.
 *
 * The generator stamps every point at baseYear-10-01 00:00 JST plus the point's signed time of
 * day (TripGenerator_WebAPI_refactor.configureCalendar; trajectory.baseYear, default 2020). A leg
 * that leaves before midnight therefore has points on 30 September, and a day that runs past
 * 24:00 has points on 2 October. Bins are counted from the base day's 00:00 JST and clamped to
 * the day: a person already travelling at midnight counts from the first bin, one still out after
 * 24:00 stays in the last. Wrapping onto a 24-hour clock instead put 23:55 on 30 September in the
 * day's last bin and counted that person twice.
 */
final class BaseDay {

	static final String DEFAULT_DATE = "2020-10-01";
	static final ZoneId JST = ZoneId.of("Asia/Tokyo");

	private BaseDay() {
	}

	/** 00:00 JST of the given date, yyyy-MM-dd, as epoch ms. */
	static long startMs(String isoDate) {
		return LocalDate.parse(isoDate).atStartOfDay(JST).toInstant().toEpochMilli();
	}

	/** 00:00 JST of baseYear-10-01, the day configureCalendar writes, as epoch ms. */
	static long startMsForYear(int baseYear) {
		return LocalDate.of(baseYear, 10, 1).atStartOfDay(JST).toInstant().toEpochMilli();
	}

	/** Bin of unixMs on the base day: floor((unixMs - baseStartMs) / binMs), clamped to [0, nBins - 1]. */
	static int bin(long unixMs, long baseStartMs, long binMs, int nBins) {
		long b = Math.floorDiv(unixMs - baseStartMs, binMs);
		return (int) Math.max(0L, Math.min(nBins - 1L, b));
	}

	/** True when unixMs falls outside the base day (it will be clamped). */
	static boolean outside(long unixMs, long baseStartMs) {
		return unixMs < baseStartMs || unixMs >= baseStartMs + 24L * 3600L * 1000L;
	}

	/** One line on how many points fell outside the base day; louder when all of them did,
	 *  which usually means the wrong base date was given. */
	static void report(String what, long outside, long total, long baseStartMs) {
		String day = java.time.Instant.ofEpochMilli(baseStartMs).atZone(JST).toLocalDate().toString();
		if (total > 0 && outside == total) {
			System.err.printf("WARNING %s: all %d points are outside the base day %s (JST); is the base date right?%n",
					what, total, day);
		} else if (outside > 0) {
			System.out.printf("%s: %d of %d points outside the base day %s (JST), clamped to its first or last bin%n",
					what, outside, total, day);
		}
	}
}
