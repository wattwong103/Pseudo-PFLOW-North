package pseudo.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import pseudo.res.EPurpose;
import pseudo.res.GLonLat;

/**
 * Time-order, one-second floor, and end-of-day settlement rules for {@code ppflow_tables_v1}
 * (V3.3 design 4.2, 6.2; S3 Task 6).
 */
public final class DayClock {

	public static final String MAX_TIME_KEY = "max.time";
	public static final String MIN_STAY_KEY = "min.stay";
	public static final long MIN_STAY_MAX_S = 3600L;
	public static final long DAY_END_S = 86400L;

	private DayClock() {
	}

	public static final class ClockResult {
		private final int movedLater;
		private final int droppedActivities;
		private final boolean endsAwayFromHome;
		private final PersonDay day;

		ClockResult(int movedLater, int droppedActivities, boolean endsAwayFromHome, PersonDay day) {
			this.movedLater = movedLater;
			this.droppedActivities = droppedActivities;
			this.endsAwayFromHome = endsAwayFromHome;
			this.day = Objects.requireNonNull(day, "day");
		}

		public int movedLater() {
			return movedLater;
		}

		public int droppedActivities() {
			return droppedActivities;
		}

		public boolean endsAwayFromHome() {
			return endsAwayFromHome;
		}

		public PersonDay day() {
			return day;
		}
	}

	public static long resolveMaxTimeS(Properties prop) {
		if (prop == null) {
			throw new IllegalStateException("Missing required setting " + MAX_TIME_KEY + " (properties is null)");
		}
		String raw = prop.getProperty(MAX_TIME_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			throw new IllegalStateException("Missing required setting " + MAX_TIME_KEY);
		}
		final long val;
		try {
			val = Long.parseLong(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid " + MAX_TIME_KEY + ": " + raw, e);
		}
		if (val <= DAY_END_S) {
			throw new IllegalArgumentException(
					MAX_TIME_KEY + " must be > " + DAY_END_S + ", got: " + val);
		}
		return val;
	}

	/**
	 * A stay other than the day's last lasts at least this many seconds (decision D6, 15 Dec 2026). Whole seconds,
	 * 0 to 3600; 0 means no minimum. A missing or invalid value stops the run naming the key.
	 */
	public static long resolveMinStayS(Properties prop) {
		if (prop == null) {
			throw new IllegalStateException("Missing required setting " + MIN_STAY_KEY + " (properties is null)");
		}
		String raw = prop.getProperty(MIN_STAY_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			throw new IllegalStateException("Missing required setting " + MIN_STAY_KEY);
		}
		final long val;
		try {
			val = Long.parseLong(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid " + MIN_STAY_KEY + ": " + raw, e);
		}
		if (val < 0L || val > MIN_STAY_MAX_S) {
			throw new IllegalArgumentException(
					MIN_STAY_KEY + " must be between 0 and " + MIN_STAY_MAX_S + ", got: " + val);
		}
		return val;
	}

	public static boolean sameFormattedPoint(GLonLat a, GLonLat b) {
		return sameFormattedPoint(a.getLon(), a.getLat(), b.getLon(), b.getLat());
	}

	public static boolean sameFormattedPoint(double lon1, double lat1, double lon2, double lat2) {
		return PointFormat.lonLat(lon1).equals(PointFormat.lonLat(lon2))
				&& PointFormat.lonLat(lat1).equals(PointFormat.lonLat(lat2));
	}

	/**
	 * Enforces S0 rules A1 and B2: a leg takes 0 seconds when its two formatted points are equal,
	 * and at least 1 second whenever its two formatted points differ.
	 */
	public static long legDuration(GLonLat from, GLonLat to, long rawSeconds) {
		Objects.requireNonNull(from, "from");
		Objects.requireNonNull(to, "to");
		if (sameFormattedPoint(from, to)) {
			return 0L;
		}
		return Math.max(1L, rawSeconds);
	}

	/**
	 * A return-home stay eligible for post-midnight arrival under design 4.2 / 6.2 and checker check 4:
	 * {@code purpose == HOME (1)} and {@code place_kind == "home"}.
	 */
	public static boolean isTripHomeStay(int purpose, String placeKind) {
		return purpose == EPurpose.HOME.getId() && "home".equals(placeKind);
	}

	/**
	 * Applies monotonic non-negative timing, the 1-second move/leg floor, and end-of-day rules
	 * sequentially across {@code day}, updating and normalising {@code day} in place.
	 */
	public static ClockResult settle(PersonDay day, long maxTimeS) {
		Objects.requireNonNull(day, "day");
		if (maxTimeS <= DAY_END_S) {
			throw new IllegalArgumentException("maxTimeS must be > " + DAY_END_S + ", got: " + maxTimeS);
		}

		List<Stay> rawStays = day.stays();
		List<TripRow> rawTrips = day.trips();
		int stayCount = rawStays.size();

		Map<Integer, TripRow> tripByToSeq = new HashMap<>(rawTrips.size() * 2);
		int prevFrom = 0;
		for (TripRow t : rawTrips) {
			if (t.fromSeq() < 1 || t.toSeq() > stayCount || t.toSeq() != t.fromSeq() + 1) {
				throw new IllegalArgumentException(
						"Expected trip joining consecutive stays k -> k+1 within 1.." + stayCount
								+ ", got " + t.fromSeq() + " -> " + t.toSeq()
								+ " for person " + day.personId());
			}
			if (t.fromSeq() <= prevFrom) {
				throw new IllegalArgumentException(
						"Trips must be ordered by ascending fromSeq for person " + day.personId());
			}
			prevFrom = t.fromSeq();
			tripByToSeq.put(t.toSeq(), t);
		}

		Stay first = rawStays.get(0);
		int curPurpose = first.purpose();
		GLonLat curPoint = first.point();
		String curPlaceKind = first.placeKind();
		int curPlaceFallback = first.placeFallback();
		long curStartS = 0L;
		long minTimeS = 0L;

		List<Stay> keptStays = new ArrayList<>(stayCount);
		List<TripRow> keptTrips = new ArrayList<>(rawTrips.size());
		int movedLater = 0;
		int dropped = 0;
		boolean endsAway = false;
		// True after a stay is dropped (or a trip home not made): the next trip's legs and duration then start
		// at a stay the person never reached, so they cannot be re-timed from the running stay.
		boolean lastStayGone = false;

		for (int idx = 1; idx < stayCount; idx++) {
			Stay nextStay = rawStays.get(idx);
			TripRow incoming = tripByToSeq.get(idx + 1);

			if (sameFormattedPoint(curPoint, nextStay.point())) {
				if (curPurpose == nextStay.purpose()) {
					// Consecutive equal-point equal-purpose stays merge into the running stay.
					lastStayGone = false;
					continue;
				}
				if (lastStayGone && incoming != null) {
					throw refuseStaleTrip(day, incoming);
				}
				long plannedTransition = incoming != null ? incoming.arrS() : nextStay.startS();
				long startS = Math.max(minTimeS, Math.max(0L, plannedTransition));
				boolean isHomeStay = isTripHomeStay(nextStay.purpose(), nextStay.placeKind());
				if (!isHomeStay && startS > DAY_END_S) {
					dropped++;
					lastStayGone = true;
					continue;
				}
				if (startS > maxTimeS) {
					throw new IllegalStateException(
							"Stay time " + startS + " exceeds max.time " + maxTimeS
									+ " for person " + day.personId());
				}
				keptStays.add(new Stay(
						curPurpose, curPoint, curPlaceKind, curPlaceFallback, curStartS, startS));
				curPurpose = nextStay.purpose();
				curPoint = nextStay.point();
				curPlaceKind = nextStay.placeKind();
				curPlaceFallback = nextStay.placeFallback();
				curStartS = startS;
				minTimeS = startS;
				lastStayGone = false;
				continue;
			}

			if (incoming == null) {
				throw new IllegalArgumentException(
						"Missing trip joining distinct stay points ending at stay " + (idx + 1)
								+ " for person " + day.personId());
			}
			if (lastStayGone) {
				throw refuseStaleTrip(day, incoming);
			}

			List<LegRow> origLegs = incoming.legs();
			int legCount = origLegs.size();
			GLonLat[] legFrom = new GLonLat[legCount];
			GLonLat[] legTo = new GLonLat[legCount];
			long[] legDurs = new long[legCount];
			long totalDur = 0L;

			for (int k = 0; k < legCount; k++) {
				LegRow orig = origLegs.get(k);
				GLonLat fromPt = (k == 0) ? curPoint : orig.from();
				GLonLat toPt = (k == legCount - 1) ? nextStay.point() : orig.to();
				long rawDur = orig.arrS() - orig.depS();
				long dur = legDuration(fromPt, toPt, rawDur);
				legFrom[k] = fromPt;
				legTo[k] = toPt;
				legDurs[k] = dur;
				totalDur += dur;
			}
			totalDur = Math.max(1L, totalDur);

			long plannedDep = incoming.depS();
			long depS = Math.max(minTimeS, Math.max(0L, plannedDep));
			long arrS = depS + totalDur;
			boolean isTripHome = isTripHomeStay(nextStay.purpose(), nextStay.placeKind());

			if (!isTripHome) {
				if (depS >= DAY_END_S || arrS > DAY_END_S) {
					dropped++;
					lastStayGone = true;
					continue;
				}
			} else {
				if (depS >= DAY_END_S) {
					if (!"home".equals(curPlaceKind)) {
						endsAway = true;
					}
					lastStayGone = true;
					continue;
				}
				if (arrS > maxTimeS) {
					throw new IllegalStateException(
							"Trip arrival " + arrS + " exceeds max.time " + maxTimeS
									+ " for person " + day.personId());
				}
			}

			// movedLater (design 6.2): a departure the previous arrival pushed later; starting at 0 under
			// dep_s >= 0 is not a move.
			if (depS > Math.max(0L, plannedDep)) {
				movedLater++;
			}

			List<LegRow> settledLegs = new ArrayList<>(legCount);
			long cursor = depS;
			for (int k = 0; k < legCount; k++) {
				LegRow orig = origLegs.get(k);
				long nextCursor = (k == legCount - 1) ? arrS : (cursor + legDurs[k]);
				settledLegs.add(new LegRow(
						orig.mode(),
						orig.carRole(),
						legFrom[k],
						legTo[k],
						cursor,
						nextCursor));
				cursor = nextCursor;
			}

			keptStays.add(new Stay(
					curPurpose, curPoint, curPlaceKind, curPlaceFallback, curStartS, depS));
			int fromSeq = keptStays.size();
			int toSeq = fromSeq + 1;
			double distM = DistanceUtils.distance(curPoint, nextStay.point());
			keptTrips.add(new TripRow(
					fromSeq,
					toSeq,
					depS,
					arrS,
					incoming.mode(),
					incoming.carRole(),
					distM,
					incoming.routeM(),
					incoming.fallback(),
					settledLegs));

			curPurpose = nextStay.purpose();
			curPoint = nextStay.point();
			curPlaceKind = nextStay.placeKind();
			curPlaceFallback = nextStay.placeFallback();
			curStartS = arrS;
			minTimeS = arrS;
			lastStayGone = false;
		}

		long finalEndS = Math.max(curStartS, DAY_END_S);
		if (finalEndS > maxTimeS) {
			throw new IllegalStateException(
					"Final stay end " + finalEndS + " exceeds max.time " + maxTimeS
							+ " for person " + day.personId());
		}
		keptStays.add(new Stay(
				curPurpose, curPoint, curPlaceKind, curPlaceFallback, curStartS, finalEndS));

		day.replaceSettled(day.droppedActivities() + dropped, keptStays, keptTrips);
		day.normalise();
		return new ClockResult(movedLater, dropped, endsAway, day);
	}

	private static IllegalStateException refuseStaleTrip(PersonDay day, TripRow incoming) {
		return new IllegalStateException(
				"DayClock cannot re-time the trip from stay " + incoming.fromSeq() + " to stay " + incoming.toSeq()
						+ " for person " + day.personId() + ": stay " + incoming.fromSeq()
						+ " was dropped (or not reached) in this pass, and the trip's legs and duration start there."
						+ " The trip must be rebuilt from the last kept stay, as the plain trip generator does");
	}
}
