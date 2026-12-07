package pseudo.core;

import java.util.Objects;
import java.util.Set;

import pseudo.res.EPurpose;
import pseudo.res.GLonLat;

/**
 * One stay in a person's simulated day for {@code ppflow_tables_v1}.
 */
public final class Stay {

	private static final Set<String> VALID_PLACE_KINDS = Set.of(
			"home", "work", "school", "shop", "restaurant", "hospital", "building");
	private static final Set<String> FALLBACK_CAPABLE_PLACE_KINDS = Set.of(
			"shop", "restaurant", "hospital", "building");

	private final int purpose;
	private final GLonLat point;
	private final String placeKind;
	private final int placeFallback;
	private final long startS;
	private final long endS;

	public Stay(
			int purpose,
			GLonLat point,
			String placeKind,
			int placeFallback,
			long startS,
			long endS) {
		if (EPurpose.getType(purpose) == null) {
			throw new IllegalArgumentException("Invalid purpose code: " + purpose);
		}
		Objects.requireNonNull(point, "point");
		PointFormat.lonLat(point.getLon());
		PointFormat.lonLat(point.getLat());
		if (placeKind == null || !VALID_PLACE_KINDS.contains(placeKind)) {
			throw new IllegalArgumentException("Invalid placeKind: " + placeKind);
		}
		if (placeFallback != 0 && placeFallback != 1) {
			throw new IllegalArgumentException("placeFallback must be 0 or 1: " + placeFallback);
		}
		if (placeFallback == 1 && !FALLBACK_CAPABLE_PLACE_KINDS.contains(placeKind)) {
			throw new IllegalArgumentException(
					"placeFallback=1 is not allowed on placeKind=" + placeKind);
		}
		this.purpose = purpose;
		this.point = point;
		this.placeKind = placeKind;
		this.placeFallback = placeFallback;
		this.startS = startS;
		this.endS = endS;
	}

	public int purpose() {
		return purpose;
	}

	public GLonLat point() {
		return point;
	}

	public String placeKind() {
		return placeKind;
	}

	public int placeFallback() {
		return placeFallback;
	}

	public long startS() {
		return startS;
	}

	public long endS() {
		return endS;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof Stay)) return false;
		Stay that = (Stay) o;
		return purpose == that.purpose
				&& placeFallback == that.placeFallback
				&& startS == that.startS
				&& endS == that.endS
				&& PointFormat.lonLat(point.getLon()).equals(PointFormat.lonLat(that.point.getLon()))
				&& PointFormat.lonLat(point.getLat()).equals(PointFormat.lonLat(that.point.getLat()))
				&& placeKind.equals(that.placeKind);
	}

	@Override
	public int hashCode() {
		return Objects.hash(
				purpose,
				PointFormat.lonLat(point.getLon()),
				PointFormat.lonLat(point.getLat()),
				placeKind,
				placeFallback,
				startS,
				endS);
	}
}
