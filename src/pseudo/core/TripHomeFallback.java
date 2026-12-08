package pseudo.core;

import java.util.List;
import java.util.Objects;
import java.util.Properties;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import pseudo.res.ETransport;
import pseudo.res.Speed;
import pseudo.res.Trip;

/**
 * Trip-home fallback when all normal options are closed on a return-home trip (V3.3 design 6.1, S3 Task 8).
 *
 * <p>Selects the main mode used earlier in the current round with the highest rank in
 * {@link Trip#computeRepMode(ETransport, ETransport)} ({@code RAIL 5 > BUS 4 > CAR 3 > BICYCLE 2 > WALK 1}),
 * preserves the round's {@code car_role} when that mode is {@code CAR} (3), times the trip as
 * straight-line distance over {@link Speed#get(ETransport, Properties)} with the 1-second floor,
 * and emits a single-leg {@link TripRow} with {@code fallback = 1} and empty {@code route_m}.
 */
public final class TripHomeFallback {

	private TripHomeFallback() {
	}

	public static TripRow make(PersonDay day, Stay from, Stay home) {
		return make(day, from, home, home != null ? home.startS() : 0L, null);
	}

	public static TripRow make(PersonDay day, Stay from, Stay home, Properties prop) {
		return make(day, from, home, home != null ? home.startS() : 0L, prop);
	}

	public static TripRow make(PersonDay day, Stay from, Stay home, long transitionS, Properties prop) {
		Objects.requireNonNull(day, "day");
		return make(day.stays(), day.trips(), from, home, transitionS, prop);
	}

	/**
	 * Whether {@link #make} has a round to take a mode from: {@code from} is not a home stay, and the last
	 * trip so far did not reach a home stay. When this is false, {@code make} throws.
	 */
	public static boolean hasEarlierTripInRound(List<Stay> staysThroughFrom, List<TripRow> priorTrips, Stay from) {
		Objects.requireNonNull(staysThroughFrom, "staysThroughFrom");
		Objects.requireNonNull(priorTrips, "priorTrips");
		Objects.requireNonNull(from, "from");
		if ("home".equals(from.placeKind()) || priorTrips.isEmpty()) {
			return false;
		}
		TripRow lastPrior = priorTrips.get(priorTrips.size() - 1);
		if (lastPrior.toSeq() < 1 || lastPrior.toSeq() > staysThroughFrom.size()) {
			throw new IllegalArgumentException(
					"Last trip toSeq " + lastPrior.toSeq()
							+ " out of stay bounds 1.." + staysThroughFrom.size());
		}
		return !"home".equals(staysThroughFrom.get(lastPrior.toSeq() - 1).placeKind());
	}

	public static TripRow make(
			List<Stay> staysThroughFrom,
			List<TripRow> priorTrips,
			Stay from,
			Stay home,
			long transitionS,
			Properties prop) {
		Objects.requireNonNull(staysThroughFrom, "staysThroughFrom");
		Objects.requireNonNull(priorTrips, "priorTrips");
		Objects.requireNonNull(from, "from");
		Objects.requireNonNull(home, "home");

		if (!"home".equals(home.placeKind())) {
			throw new IllegalArgumentException(
					"TripHomeFallback is only allowed to a home stay (place_kind == 'home'), got: "
							+ home.placeKind());
		}
		if ("home".equals(from.placeKind())) {
			throw new IllegalArgumentException(
					"TripHomeFallback cannot start from a home stay (already at place_kind == 'home')");
		}
		if (DayClock.sameFormattedPoint(from.point(), home.point())) {
			throw new IllegalArgumentException(
					"TripHomeFallback requires distinct origin and home points");
		}
		if (priorTrips.isEmpty()) {
			throw new IllegalStateException(
					"TripHomeFallback requires at least one earlier trip in the current round");
		}

		TripRow lastPrior = priorTrips.get(priorTrips.size() - 1);
		if (lastPrior.toSeq() < 1 || lastPrior.toSeq() > staysThroughFrom.size()) {
			throw new IllegalArgumentException(
					"Last trip toSeq " + lastPrior.toSeq()
							+ " out of stay bounds 1.." + staysThroughFrom.size());
		}
		if ("home".equals(staysThroughFrom.get(lastPrior.toSeq() - 1).placeKind())) {
			throw new IllegalStateException(
					"Previous round already returned home; no active round for TripHomeFallback");
		}

		int roundStartIdx = 0;
		for (int idx = priorTrips.size() - 1; idx >= 0; idx--) {
			TripRow t = priorTrips.get(idx);
			if (t.fromSeq() < 1 || t.fromSeq() > staysThroughFrom.size()) {
				throw new IllegalArgumentException(
						"Trip fromSeq " + t.fromSeq()
								+ " out of stay bounds 1.." + staysThroughFrom.size());
			}
			if ("home".equals(staysThroughFrom.get(t.fromSeq() - 1).placeKind())) {
				roundStartIdx = idx;
				break;
			}
		}

		ETransport bestTransport = ETransport.NOT_DEFINED;
		String roundCarRole = null;
		for (int idx = roundStartIdx; idx < priorTrips.size(); idx++) {
			TripRow t = priorTrips.get(idx);
			ETransport cand = ETransport.getType(t.mode());
			if (cand == null) {
				throw new IllegalStateException("Unsupported trip mode in round: " + t.mode());
			}
			bestTransport = Trip.computeRepMode(bestTransport, cand);
			if (t.mode() == LegRow.CAR_MODE && t.carRole() != null) {
				roundCarRole = t.carRole();
			}
		}
		if (bestTransport == ETransport.NOT_DEFINED) {
			throw new IllegalStateException("No ranked transport mode found in current round");
		}

		int winMode = bestTransport.getId();
		String winCarRole = null;
		if (winMode == LegRow.CAR_MODE) {
			if (roundCarRole == null) {
				throw new IllegalStateException("CAR trip in round is missing car_role");
			}
			winCarRole = roundCarRole;
		}

		double straightM = DistanceUtils.distance(from.point(), home.point());
		double speedMps = Speed.get(bestTransport, prop);
		long durS = DayClock.legDuration(from.point(), home.point(), (long) (straightM / speedMps));
		long depS = transitionS - durS;
		long arrS = depS + durS;

		int fromSeq = staysThroughFrom.size();
		int toSeq = fromSeq + 1;
		LegRow leg = new LegRow(winMode, winCarRole, from.point(), home.point(), depS, arrS);
		return new TripRow(
				fromSeq,
				toSeq,
				depS,
				arrS,
				winMode,
				winCarRole,
				straightM,
				null,
				1,
				List.of(leg));
	}
}
