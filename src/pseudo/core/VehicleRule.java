package pseudo.core;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

import jp.ac.ut.csis.pflow.routing4.res.Node;

/**
 * Per-round own-vehicle and station-parking state for V3.3 plain trip generation (C4, T2, T5, T6).
 *
 * <p>A round runs from a trip leaving a home stay ({@code place_kind == "home"}) until a stay
 * with {@code place_kind == "home"} is reached. Own vehicles are {@link ModeOption#BICYCLE},
 * {@link ModeOption#CAR_DRIVER}, and {@link ModeOption#MOTORBIKE}; {@link ModeOption#CAR_PASSENGER}
 * is not an own vehicle and neither binds the round nor parks at a station.
 */
public final class VehicleRule {

	public static final Set<ModeOption> OWN_VEHICLES = Collections.unmodifiableSet(
			EnumSet.of(ModeOption.BICYCLE, ModeOption.CAR_DRIVER, ModeOption.MOTORBIKE));

	public static final Set<ModeOption> HOME_END_OPTIONS = Collections.unmodifiableSet(
			EnumSet.of(
					ModeOption.WALK,
					ModeOption.BICYCLE,
					ModeOption.CAR_DRIVER,
					ModeOption.CAR_PASSENGER,
					ModeOption.MOTORBIKE,
					ModeOption.BUS));

	public static final Set<ModeOption> FAR_END_OPTIONS = Collections.unmodifiableSet(
			EnumSet.of(ModeOption.WALK, ModeOption.BUS));

	private boolean started;
	private ModeOption fixed;
	private ModeOption parkedAtStation;
	private Node parkedStation;
	private Set<ModeOption> closed = Collections.emptySet();

	public static boolean isOwnVehicle(ModeOption option) {
		return option != null && OWN_VEHICLES.contains(option);
	}

	/**
	 * Builds the closed-options set for a station-access or station-egress pick:
	 * every {@link ModeOption} absent from {@code allowedEndOptions}, plus {@code extraClosed}.
	 */
	public static Set<ModeOption> closedForEnd(
			Set<ModeOption> allowedEndOptions,
			Set<ModeOption> extraClosed) {
		Objects.requireNonNull(allowedEndOptions, "allowedEndOptions");
		EnumSet<ModeOption> out = EnumSet.allOf(ModeOption.class);
		out.removeAll(allowedEndOptions);
		if (extraClosed != null && !extraClosed.isEmpty()) {
			out.addAll(extraClosed);
		}
		return out;
	}

	/**
	 * Resets state at the start of a new round leaving home.
	 */
	public void leaveHome() {
		this.started = false;
		this.fixed = null;
		this.parkedAtStation = null;
		this.parkedStation = null;
		this.closed = Collections.emptySet();
	}

	/**
	 * Records the main mode chosen on the first trip of a round when not parking a vehicle at
	 * a home rail station. Ignored if called again before {@link #leaveHome()}.
	 */
	public void took(ModeOption firstTripOption) {
		Objects.requireNonNull(firstTripOption, "firstTripOption");
		if (started) {
			return;
		}
		started = true;
		if (OWN_VEHICLES.contains(firstTripOption)) {
			this.fixed = firstTripOption;
			this.parkedAtStation = null;
			this.parkedStation = null;
			this.closed = Collections.emptySet();
		} else {
			this.fixed = null;
			this.parkedAtStation = null;
			this.parkedStation = null;
			this.closed = OWN_VEHICLES;
		}
	}

	/**
	 * Records a first trip of a round that left a home stay by {@link ModeOption#RAIL} using
	 * {@code homeAccessLeg} to reach {@code homeStation}. Only {@link #OWN_VEHICLES} park at
	 * {@code homeStation}; {@link ModeOption#CAR_PASSENGER}, {@link ModeOption#WALK}, and
	 * {@link ModeOption#BUS} park nothing. Own vehicles remain closed for intermediate trips
	 * until home.
	 */
	public void tookRailFromHome(ModeOption homeAccessLeg, Node homeStation) {
		Objects.requireNonNull(homeAccessLeg, "homeAccessLeg");
		Objects.requireNonNull(homeStation, "homeStation");
		if (started) {
			return;
		}
		started = true;
		this.fixed = null;
		if (OWN_VEHICLES.contains(homeAccessLeg)) {
			this.parkedAtStation = homeAccessLeg;
			this.parkedStation = homeStation;
		} else {
			this.parkedAtStation = null;
			this.parkedStation = null;
		}
		this.closed = OWN_VEHICLES;
	}

	public ModeOption fixed() {
		return fixed;
	}

	public ModeOption parkedAtStation() {
		return parkedAtStation;
	}

	public Node parkedStation() {
		return parkedStation;
	}

	public Set<ModeOption> closed() {
		return closed;
	}
}
