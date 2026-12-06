package pseudo.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * One trip joining two stays in {@code ppflow_tables_v1}.
 */
public final class TripRow {

	private final int fromSeq;
	private final int toSeq;
	private final long depS;
	private final long arrS;
	private final int mode;
	private final String carRole;
	private final double straightM;
	private final Double routeM;
	private final int fallback;
	private final List<LegRow> legs;

	public TripRow(
			int fromSeq,
			int toSeq,
			long depS,
			long arrS,
			int mode,
			String carRole,
			double straightM,
			Double routeM,
			int fallback,
			List<LegRow> legs) {
		if (fromSeq < 1 || toSeq < 1) {
			throw new IllegalArgumentException(
					"fromSeq and toSeq must be >= 1: fromSeq=" + fromSeq + ", toSeq=" + toSeq);
		}
		if (!LegRow.ALLOWED_MODES.contains(mode)) {
			throw new IllegalArgumentException("Invalid trip mode: " + mode);
		}
		if (carRole != null) {
			if (mode != LegRow.CAR_MODE) {
				throw new IllegalArgumentException(
						"carRole is only allowed on mode " + LegRow.CAR_MODE
								+ ", got mode=" + mode + ", carRole=" + carRole);
			}
			if (!LegRow.VALID_CAR_ROLES.contains(carRole)) {
				throw new IllegalArgumentException("Invalid carRole: " + carRole);
			}
		}
		PointFormat.metres(straightM);
		if (straightM < 0.0) {
			throw new IllegalArgumentException("straightM must be >= 0: " + straightM);
		}
		if (routeM != null) {
			PointFormat.metres(routeM);
			if (routeM < 0.0) {
				throw new IllegalArgumentException("routeM must be >= 0: " + routeM);
			}
		}
		if (fallback != 0 && fallback != 1) {
			throw new IllegalArgumentException("fallback must be 0 or 1: " + fallback);
		}
		Objects.requireNonNull(legs, "legs");
		if (legs.isEmpty()) {
			throw new IllegalArgumentException("legs must not be empty");
		}
		List<LegRow> copy = new ArrayList<>(legs.size());
		for (LegRow leg : legs) {
			copy.add(Objects.requireNonNull(leg, "leg"));
		}

		this.fromSeq = fromSeq;
		this.toSeq = toSeq;
		this.depS = depS;
		this.arrS = arrS;
		this.mode = mode;
		this.carRole = carRole;
		this.straightM = straightM;
		this.routeM = routeM;
		this.fallback = fallback;
		this.legs = Collections.unmodifiableList(copy);
	}

	public int fromSeq() {
		return fromSeq;
	}

	public int toSeq() {
		return toSeq;
	}

	public long depS() {
		return depS;
	}

	public long arrS() {
		return arrS;
	}

	public int mode() {
		return mode;
	}

	public String carRole() {
		return carRole;
	}

	public double straightM() {
		return straightM;
	}

	public Double routeM() {
		return routeM;
	}

	public int fallback() {
		return fallback;
	}

	public List<LegRow> legs() {
		return legs;
	}

	public int nLegs() {
		return legs.size();
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof TripRow)) return false;
		TripRow that = (TripRow) o;
		return fromSeq == that.fromSeq
				&& toSeq == that.toSeq
				&& depS == that.depS
				&& arrS == that.arrS
				&& mode == that.mode
				&& Double.compare(that.straightM, straightM) == 0
				&& fallback == that.fallback
				&& Objects.equals(carRole, that.carRole)
				&& Objects.equals(routeM, that.routeM)
				&& legs.equals(that.legs);
	}

	@Override
	public int hashCode() {
		return Objects.hash(fromSeq, toSeq, depS, arrS, mode, carRole, straightM, routeM, fallback, legs);
	}
}
