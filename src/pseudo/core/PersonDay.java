package pseudo.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import pseudo.res.ELabor;

/**
 * One person's day as held for {@code ppflow_tables_v1}.
 */
public final class PersonDay {

	private static final long PERSON_ID_LIMIT = 1L << 53;

	private final long personId;
	private final int laborToday;
	private int droppedActivities;
	private List<Stay> stays;
	private List<TripRow> trips;

	public PersonDay(
			long personId,
			int laborToday,
			int droppedActivities,
			List<Stay> stays,
			List<TripRow> trips) {
		if (personId <= 0L || personId >= PERSON_ID_LIMIT) {
			throw new IllegalArgumentException("personId out of range (1 .. 2^53 - 1): " + personId);
		}
		if (ELabor.getType(laborToday) == null) {
			throw new IllegalArgumentException("Invalid laborToday: " + laborToday);
		}
		if (droppedActivities < 0) {
			throw new IllegalArgumentException("droppedActivities must be >= 0: " + droppedActivities);
		}
		Objects.requireNonNull(stays, "stays");
		if (stays.isEmpty()) {
			throw new IllegalArgumentException("stays must not be empty for person " + personId);
		}
		Objects.requireNonNull(trips, "trips");

		List<Stay> staysCopy = new ArrayList<>(stays.size());
		for (Stay s : stays) {
			staysCopy.add(Objects.requireNonNull(s, "stay"));
		}
		List<TripRow> tripsCopy = new ArrayList<>(trips.size());
		for (TripRow t : trips) {
			tripsCopy.add(Objects.requireNonNull(t, "trip"));
		}

		this.personId = personId;
		this.laborToday = laborToday;
		this.droppedActivities = droppedActivities;
		this.stays = Collections.unmodifiableList(staysCopy);
		this.trips = Collections.unmodifiableList(tripsCopy);
	}

	public long personId() {
		return personId;
	}

	public int laborToday() {
		return laborToday;
	}

	public int droppedActivities() {
		return droppedActivities;
	}

	public List<Stay> stays() {
		return stays;
	}

	public List<TripRow> trips() {
		return trips;
	}

	public int dayType() {
		return DayType.of(stays);
	}

	void replaceSettled(int droppedActivities, List<Stay> stays, List<TripRow> trips) {
		if (droppedActivities < 0) {
			throw new IllegalArgumentException("droppedActivities must be >= 0: " + droppedActivities);
		}
		Objects.requireNonNull(stays, "stays");
		if (stays.isEmpty()) {
			throw new IllegalArgumentException("stays must not be empty for person " + personId);
		}
		Objects.requireNonNull(trips, "trips");
		this.droppedActivities = droppedActivities;
		this.stays = Collections.unmodifiableList(new ArrayList<>(stays));
		this.trips = Collections.unmodifiableList(new ArrayList<>(trips));
	}

	/**
	 * Merges consecutive stays with equal formatted {@code (lon, lat)} and {@code purpose}
	 * (keeping the earlier stay's {@code startS} and the later stay's {@code endS}),
	 * removes any trip whose endpoints merged into one stay, renumbers stays {@code 1..K}
	 * and trips {@code 1..M}, and sets {@code straightM} via {@link DistanceUtils#distance}.
	 */
	public PersonDay normalise() {
		int oldCount = stays.size();
		List<Stay> merged = new ArrayList<>(oldCount);
		int[] oldToNewSeq = new int[oldCount + 1];

		for (int i = 0; i < oldCount; i++) {
			Stay cur = stays.get(i);
			if (!merged.isEmpty() && samePointAndPurpose(merged.get(merged.size() - 1), cur)) {
				int lastIdx = merged.size() - 1;
				Stay prev = merged.get(lastIdx);
				merged.set(lastIdx, new Stay(
						prev.purpose(),
						prev.point(),
						prev.placeKind(),
						prev.placeFallback(),
						prev.startS(),
						cur.endS()));
			} else {
				merged.add(cur);
			}
			oldToNewSeq[i + 1] = merged.size();
		}

		List<TripRow> renumberedTrips = new ArrayList<>(trips.size());
		for (TripRow t : trips) {
			if (t.fromSeq() < 1 || t.fromSeq() > oldCount || t.toSeq() < 1 || t.toSeq() > oldCount) {
				throw new IllegalArgumentException(
						"Trip stay reference (" + t.fromSeq() + " -> " + t.toSeq()
								+ ") out of stay bounds 1.." + oldCount + " for person " + personId);
			}
			int newFrom = oldToNewSeq[t.fromSeq()];
			int newTo = oldToNewSeq[t.toSeq()];
			if (newFrom == newTo) {
				continue;
			}
			Stay fromStay = merged.get(newFrom - 1);
			Stay toStay = merged.get(newTo - 1);
			double distM = DistanceUtils.distance(fromStay.point(), toStay.point());
			renumberedTrips.add(new TripRow(
					newFrom,
					newTo,
					t.depS(),
					t.arrS(),
					t.mode(),
					t.carRole(),
					distM,
					t.routeM(),
					t.fallback(),
					t.legs()));
		}

		this.stays = Collections.unmodifiableList(merged);
		this.trips = Collections.unmodifiableList(renumberedTrips);
		return this;
	}

	private static boolean samePointAndPurpose(Stay a, Stay b) {
		return a.purpose() == b.purpose()
				&& PointFormat.lonLat(a.point().getLon()).equals(PointFormat.lonLat(b.point().getLon()))
				&& PointFormat.lonLat(a.point().getLat()).equals(PointFormat.lonLat(b.point().getLat()));
	}
}
