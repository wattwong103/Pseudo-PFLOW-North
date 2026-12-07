package pseudo.core;

import java.util.Objects;
import java.util.Set;

import pseudo.res.GLonLat;

/**
 * One leg of a trip in {@code ppflow_tables_v1}.
 * Column {@code car_role} sits immediately after {@code mode} and may only be non-null when {@code mode == 3}.
 */
public final class LegRow {

	public static final int CAR_MODE = 3;
	static final Set<Integer> ALLOWED_MODES = Set.of(1, 2, 3, 4, 5, 7);
	static final Set<String> VALID_CAR_ROLES = Set.of("driver", "passenger", "motorbike");

	private final int mode;
	private final String carRole;
	private final GLonLat from;
	private final GLonLat to;
	private final long depS;
	private final long arrS;

	public LegRow(
			int mode,
			String carRole,
			GLonLat from,
			GLonLat to,
			long depS,
			long arrS) {
		if (!ALLOWED_MODES.contains(mode)) {
			throw new IllegalArgumentException("Invalid leg mode: " + mode);
		}
		if (carRole != null) {
			if (mode != CAR_MODE) {
				throw new IllegalArgumentException(
						"carRole is only allowed on mode " + CAR_MODE + ", got mode=" + mode + ", carRole=" + carRole);
			}
			if (!VALID_CAR_ROLES.contains(carRole)) {
				throw new IllegalArgumentException("Invalid carRole: " + carRole);
			}
		}
		Objects.requireNonNull(from, "from");
		Objects.requireNonNull(to, "to");
		PointFormat.lonLat(from.getLon());
		PointFormat.lonLat(from.getLat());
		PointFormat.lonLat(to.getLon());
		PointFormat.lonLat(to.getLat());

		this.mode = mode;
		this.carRole = carRole;
		this.from = from;
		this.to = to;
		this.depS = depS;
		this.arrS = arrS;
	}

	public int mode() {
		return mode;
	}

	public String carRole() {
		return carRole;
	}

	public GLonLat from() {
		return from;
	}

	public GLonLat to() {
		return to;
	}

	public long depS() {
		return depS;
	}

	public long arrS() {
		return arrS;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof LegRow)) return false;
		LegRow that = (LegRow) o;
		return mode == that.mode
				&& depS == that.depS
				&& arrS == that.arrS
				&& Objects.equals(carRole, that.carRole)
				&& PointFormat.lonLat(from.getLon()).equals(PointFormat.lonLat(that.from.getLon()))
				&& PointFormat.lonLat(from.getLat()).equals(PointFormat.lonLat(that.from.getLat()))
				&& PointFormat.lonLat(to.getLon()).equals(PointFormat.lonLat(that.to.getLon()))
				&& PointFormat.lonLat(to.getLat()).equals(PointFormat.lonLat(that.to.getLat()));
	}

	@Override
	public int hashCode() {
		return Objects.hash(
				mode,
				carRole,
				PointFormat.lonLat(from.getLon()),
				PointFormat.lonLat(from.getLat()),
				PointFormat.lonLat(to.getLon()),
				PointFormat.lonLat(to.getLat()),
				depS,
				arrS);
	}
}
