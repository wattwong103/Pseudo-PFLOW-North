package pseudo.pre;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.function.DoubleSupplier;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;

import pseudo.acs.CensusODAccessor;
import pseudo.acs.CensusODAccessor.EType;
import pseudo.acs.MNLParamAccessor;
import pseudo.acs.PopulationAccessor.PopulationRow;
import pseudo.acs.SchoolRefAccessor;
import pseudo.core.Draw;
import pseudo.core.Stream;
import pseudo.core.Streams;
import pseudo.gen.AbstractActivityGenerator;
import pseudo.res.CensusOD;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.ETransition;
import pseudo.res.Facility;
import pseudo.res.GLonLat;
import utils.Roulette;

/**
 * Deterministic work and school anchor selector fixed per person (V3.3 design 5.1).
 * Draws exclusively from {@code Streams.of(seed, FACT_ANCHOR, personId)}.
 */
public final class AnchorChooser {

	public static final double DEFAULT_SCHOOL_MAX_DISTANCE = 5000.0;
	public static final String SCHOOL_MAX_DISTANCE_KEY = "school.max.distance";

	private final Country japan;
	private final CensusODAccessor odAcs;
	private final MNLParamAccessor mnlAcs;
	private final SchoolRefAccessor schRefAcs;
	private final double schoolMaxDistance;
	private final double minDistance;

	public AnchorChooser(Country japan, CensusODAccessor odAcs, SchoolRefAccessor schRefAcs) {
		this(japan, odAcs, null, schRefAcs, DEFAULT_SCHOOL_MAX_DISTANCE);
	}

	public AnchorChooser(
			Country japan,
			CensusODAccessor odAcs,
			SchoolRefAccessor schRefAcs,
			double schoolMaxDistance) {
		this(japan, odAcs, null, schRefAcs, schoolMaxDistance);
	}

	public AnchorChooser(
			Country japan,
			CensusODAccessor odAcs,
			SchoolRefAccessor schRefAcs,
			Properties prop) {
		this(japan, odAcs, null, schRefAcs, parseSchoolMaxDistance(prop));
	}

	public AnchorChooser(
			Country japan,
			CensusODAccessor odAcs,
			MNLParamAccessor mnlAcs,
			SchoolRefAccessor schRefAcs,
			Properties prop) {
		this(japan, odAcs, mnlAcs, schRefAcs,
				parseSchoolMaxDistance(prop), AbstractActivityGenerator.parseMinDistance(prop));
	}

	public AnchorChooser(
			Country japan,
			CensusODAccessor odAcs,
			MNLParamAccessor mnlAcs,
			SchoolRefAccessor schRefAcs,
			double schoolMaxDistance) {
		this(japan, odAcs, mnlAcs, schRefAcs,
				schoolMaxDistance, AbstractActivityGenerator.DEFAULT_MIN_DISTANCE);
	}

	public AnchorChooser(
			Country japan,
			CensusODAccessor odAcs,
			MNLParamAccessor mnlAcs,
			SchoolRefAccessor schRefAcs,
			double schoolMaxDistance,
			double minDistance) {
		this.japan = Objects.requireNonNull(japan, "japan");
		this.odAcs = Objects.requireNonNull(odAcs, "odAcs");
		this.mnlAcs = mnlAcs;
		this.schRefAcs = schRefAcs;
		if (!Double.isFinite(schoolMaxDistance) || schoolMaxDistance < 0.0) {
			throw new IllegalArgumentException(
					SCHOOL_MAX_DISTANCE_KEY + " must be finite and >= 0, got " + schoolMaxDistance);
		}
		if (!Double.isFinite(minDistance) || minDistance <= 0.0) {
			throw new IllegalArgumentException(
					AbstractActivityGenerator.MIN_DISTANCE_KEY + " must be finite and > 0, got " + minDistance);
		}
		this.schoolMaxDistance = schoolMaxDistance;
		this.minDistance = minDistance;
	}

	public MNLParamAccessor mnlAccessor() {
		return mnlAcs;
	}

	public double schoolMaxDistance() {
		return schoolMaxDistance;
	}

	public static final class Anchor {
		public final String type;
		public final GLonLat point;
		public final String reason;
		public final boolean beyondSearchLimit;

		public Anchor(String type, GLonLat point, String reason, boolean beyondSearchLimit) {
			if ((type == null) != (point == null)) {
				throw new IllegalArgumentException("Anchor type and point must both be present or both null");
			}
			if (type != null && !"work".equals(type) && !"school".equals(type)) {
				throw new IllegalArgumentException("Invalid anchor type: " + type);
			}
			if (point != null) {
				if (!Double.isFinite(point.getLon()) || !Double.isFinite(point.getLat())) {
					throw new IllegalArgumentException("Non-finite anchor coordinates");
				}
				if (reason != null) {
					throw new IllegalArgumentException("Present anchor must have null reason");
				}
			} else if (beyondSearchLimit) {
				throw new IllegalArgumentException("Empty anchor cannot have beyondSearchLimit=true");
			}
			if (beyondSearchLimit && !"school".equals(type)) {
				throw new IllegalArgumentException("beyondSearchLimit applies to school anchors only");
			}
			this.type = type;
			this.point = point;
			this.reason = reason;
			this.beyondSearchLimit = beyondSearchLimit;
		}

		public static Anchor work(GLonLat point) {
			return new Anchor("work", Objects.requireNonNull(point, "point"), null, false);
		}

		public static Anchor school(GLonLat point, boolean beyondSearchLimit) {
			return new Anchor("school", Objects.requireNonNull(point, "point"), null, beyondSearchLimit);
		}

		public static Anchor empty(String reason) {
			if (reason == null || reason.trim().isEmpty()) {
				throw new IllegalArgumentException("reason must be non-empty for failed anchor");
			}
			return new Anchor(null, null, reason, false);
		}

		public static Anchor none() {
			return new Anchor(null, null, null, false);
		}

		public String type() { return type; }
		public GLonLat point() { return point; }
		public String reason() { return reason; }
		public boolean beyondSearchLimit() { return beyondSearchLimit; }
		public boolean hasAnchor() { return point != null; }

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof Anchor)) return false;
			Anchor that = (Anchor) o;
			boolean samePoint = (this.point == null && that.point == null)
					|| (this.point != null && that.point != null
					&& Double.compare(this.point.getLon(), that.point.getLon()) == 0
					&& Double.compare(this.point.getLat(), that.point.getLat()) == 0
					&& Objects.equals(this.point.getGcode(), that.point.getGcode()));
			return beyondSearchLimit == that.beyondSearchLimit
					&& Objects.equals(type, that.type)
					&& samePoint
					&& Objects.equals(reason, that.reason);
		}

		@Override
		public int hashCode() {
			Double lon = point != null ? point.getLon() : null;
			Double lat = point != null ? point.getLat() : null;
			String gcode = point != null ? point.getGcode() : null;
			return Objects.hash(type, lon, lat, gcode, reason, beyondSearchLimit);
		}

		@Override
		public String toString() {
			return "Anchor{type=" + type
					+ ", point=" + (point == null ? "null" : "(" + point.getLon() + "," + point.getLat() + ")")
					+ ", reason=" + reason
					+ ", beyondSearchLimit=" + beyondSearchLimit + '}';
		}
	}

	public Anchor choose(PopulationRow person, long populationSeed) {
		Objects.requireNonNull(person, "person");
		GLonLat home = new GLonLat(person.homeLon, person.homeLat, person.gcode);
		Stream s = Streams.of(populationSeed, Draw.FACT_ANCHOR, person.personId);
		return choose(person, home, s);
	}

	public Anchor choose(PopulationRow person, GLonLat home, Stream s) {
		Objects.requireNonNull(person, "person");
		Objects.requireNonNull(home, "home");
		Objects.requireNonNull(s, "stream");

		ELabor labor = ELabor.getType(person.labor);
		if (labor == null) {
			throw new IllegalArgumentException("Unknown labor code: " + person.labor);
		}
		EGender gender = EGender.getType(person.gender);
		if (gender == null) {
			throw new IllegalArgumentException("Unknown gender code: " + person.gender);
		}

		switch (labor) {
		case WORKER:
			return chooseWorkAnchor(japan, odAcs, home, gender, minDistance, s::nextDouble);
		case PRE_SCHOOL:
			return choosePreSchoolAnchor(japan, home, s::nextDouble);
		case PRIMARY_SCHOOL:
		case SECONDARY_SCHOOL:
			return chooseCompulsorySchoolAnchor(japan, schRefAcs, person.householdId, home, labor, schoolMaxDistance);
		case HIGH_SCHOOL:
		case COLLEGE:
		case JUNIOR_COLLEGE:
			return chooseHigherSchoolAnchor(japan, odAcs, home, gender, labor, s::nextDouble);
		default:
			return Anchor.none();
		}
	}

	/**
	 * Shared workplace draw used by {@link #choose} (catching {@link Roulette.NoWeight} into structured reasons)
	 * and exposed via {@link #choiceOffice} for legacy {@code CommuterActivityGenerator}.
	 */
	public static GLonLat choiceOffice(
			Country japan,
			CensusODAccessor odAcs,
			GLonLat home,
			EGender gender,
			DoubleSupplier rng) {
		City city = japan.getCity(home.getGcode());
		if (city == null) {
			return null;
		}
		CensusOD censusOD = odAcs.get(EType.COMMUTER, city.getId());
		if (censusOD == null) {
			return null;
		}
		List<Double> capacities = censusOD.getCapacities(gender);
		if (capacities == null || capacities.isEmpty()) {
			return null;
		}
		int choice = Roulette.choice(capacities, rng.getAsDouble());
		if (censusOD.isHome(choice)) {
			return home;
		}
		String cityName = censusOD.getDestination(gender, choice);
		City dcity = japan.getCity(cityName);
		if (dcity == null) {
			return null;
		}
		if (!city.getId().equals(dcity.getId())) {
			return AbstractActivityGenerator.choiceDestination(dcity, ETransition.OFFICE, gender, rng);
		}
		return AbstractActivityGenerator.choiceDestination2(home, dcity, ETransition.OFFICE, gender, rng);
	}

	static Anchor chooseWorkAnchor(
			Country japan,
			CensusODAccessor odAcs,
			GLonLat home,
			EGender gender,
			DoubleSupplier rng) {
		return chooseWorkAnchor(japan, odAcs, home, gender, AbstractActivityGenerator.DEFAULT_MIN_DISTANCE, rng);
	}

	static Anchor chooseWorkAnchor(
			Country japan,
			CensusODAccessor odAcs,
			GLonLat home,
			EGender gender,
			double minDistance,
			DoubleSupplier rng) {
		City city = japan.getCity(home.getGcode());
		if (city == null) {
			return Anchor.empty("no_commuting_row");
		}
		CensusOD censusOD = odAcs.get(EType.COMMUTER, city.getId());
		if (censusOD == null) {
			return Anchor.empty("no_commuting_row");
		}
		List<Double> capacities = censusOD.getCapacities(gender);
		if (capacities == null || capacities.isEmpty()) {
			return Anchor.empty("no_commuting_row");
		}
		int choice;
		try {
			choice = Roulette.choice(capacities, rng.getAsDouble());
		} catch (Roulette.NoWeight e) {
			return Anchor.empty("no_commuting_row");
		}
		if (censusOD.isHome(choice)) {
			return Anchor.work(new GLonLat(home.getLon(), home.getLat(), home.getGcode()));
		}
		String cityName = censusOD.getDestination(gender, choice);
		City dcity = japan.getCity(cityName);
		if (dcity == null) {
			return Anchor.empty("no_work_destination");
		}
		GLonLat office;
		try {
			if (!city.getId().equals(dcity.getId())) {
				office = AbstractActivityGenerator.choiceDestination(dcity, ETransition.OFFICE, gender, rng);
			} else {
				office = AbstractActivityGenerator.choiceDestination2(
						home, dcity, ETransition.OFFICE, gender, minDistance, rng);
			}
		} catch (Roulette.NoWeight e) {
			return Anchor.empty("no_work_destination");
		}
		if (office == null) {
			return Anchor.empty("no_work_destination");
		}
		return Anchor.work(office);
	}

	/**
	 * Shared school draw for pre-school and post-secondary students, called by both
	 * {@link #choose} (with {@code origin = home}, register A11) and {@code StudentActivityGenerator}.
	 */
	public static GLonLat choiceStudentDrawnSchool(
			Country japan,
			CensusODAccessor odAcs,
			GLonLat origin,
			EGender gender,
			ELabor labor,
			DoubleSupplier rng) {
		City city = japan.getCity(origin.getGcode());
		if (city == null) {
			return null;
		}
		if (labor == ELabor.PRE_SCHOOL) {
			List<Facility> schools = sortedSchools(city, ELabor.PRE_SCHOOL);
			if (schools.isEmpty()) {
				return null;
			}
			int idx = drawBoundedIndex(rng.getAsDouble(), schools.size());
			Facility chosen = schools.get(idx);
			return new GLonLat(chosen.getLon(), chosen.getLat(), chosen.getGcode());
		}
		CensusOD censusOD = odAcs.get(EType.STUDENT, city.getId());
		if (censusOD == null) {
			return null;
		}
		Set<String> names = censusOD.getDestinationNames(gender);
		if (names == null || names.isEmpty()) {
			return null;
		}
		List<String> selectedNames = citiesWithSchools(japan, labor, names);
		if (selectedNames.isEmpty()) {
			return null;
		}
		List<Double> capacities = censusOD.getCapacities(gender, selectedNames);
		if (capacities == null || capacities.isEmpty()) {
			return null;
		}
		int cityIdx = Roulette.choice(capacities, rng.getAsDouble());
		City dcity = japan.getCity(selectedNames.get(cityIdx));
		List<Facility> schools = sortedSchools(dcity, labor);
		if (schools.isEmpty()) {
			return null;
		}
		int schoolIdx = drawBoundedIndex(rng.getAsDouble(), schools.size());
		Facility chosen = schools.get(schoolIdx);
		return new GLonLat(chosen.getLon(), chosen.getLat(), chosen.getGcode());
	}

	public static List<String> citiesWithSchools(Country japan, ELabor labor, Set<String> names) {
		if (names == null || names.isEmpty()) {
			return Collections.emptyList();
		}
		List<String> res = new ArrayList<>();
		for (String code : names) {
			City city = japan.getCity(code);
			if (city != null) {
				List<Facility> schools = city.getSchools(labor);
				if (schools != null && !schools.isEmpty()) {
					res.add(code);
				}
			}
		}
		return res;
	}

	private static Anchor choosePreSchoolAnchor(Country japan, GLonLat home, DoubleSupplier rng) {
		GLonLat school = choiceStudentDrawnSchool(japan, null, home, EGender.MALE, ELabor.PRE_SCHOOL, rng);
		if (school == null) {
			return Anchor.empty("no_preschool_in_city");
		}
		return Anchor.school(school, false);
	}

	private static Anchor chooseHigherSchoolAnchor(
			Country japan,
			CensusODAccessor odAcs,
			GLonLat home,
			EGender gender,
			ELabor labor,
			DoubleSupplier rng) {
		GLonLat school;
		try {
			school = choiceStudentDrawnSchool(japan, odAcs, home, gender, labor, rng);
		} catch (Roulette.NoWeight e) {
			return Anchor.empty("no_school_of_level_in_city");
		}
		if (school == null) {
			return Anchor.empty("no_school_of_level_in_city");
		}
		return Anchor.school(school, false);
	}

	private static Anchor chooseCompulsorySchoolAnchor(
			Country japan,
			SchoolRefAccessor schRefAcs,
			String householdId,
			GLonLat home,
			ELabor labor,
			double schoolMaxDistance) {
		GLonLat refSchool = schRefAcs != null ? schRefAcs.getId(labor, householdId) : null;
		if (refSchool != null) {
			return Anchor.school(new GLonLat(refSchool.getLon(), refSchool.getLat(), refSchool.getGcode()), false);
		}
		City city = japan.getCity(home.getGcode());
		List<Facility> schools = sortedSchools(city, labor);
		if (schools.isEmpty()) {
			return Anchor.empty("no_school_of_level_in_city");
		}
		Facility best = null;
		double bestDist = Double.POSITIVE_INFINITY;
		for (Facility f : schools) {
			double d = DistanceUtils.distance(home.getLon(), home.getLat(), f.getLon(), f.getLat());
			int cmp = Double.compare(d, bestDist);
			if (best == null || cmp < 0 || (cmp == 0 && f.getId() < best.getId())) {
				best = f;
				bestDist = d;
			}
		}
		GLonLat point = new GLonLat(best.getLon(), best.getLat(), home.getGcode());
		return Anchor.school(point, bestDist > schoolMaxDistance);
	}

	static List<Facility> sortedSchools(City city, ELabor labor) {
		if (city == null) {
			return Collections.emptyList();
		}
		List<Facility> raw = city.getSchools(labor);
		if (raw == null || raw.isEmpty()) {
			return Collections.emptyList();
		}
		List<Facility> sorted = new ArrayList<>(raw);
		sorted.sort(Comparator.comparingInt(Facility::getId));
		return sorted;
	}

	private static int drawBoundedIndex(double u, int size) {
		if (!Double.isFinite(u) || u < 0.0 || u >= 1.0) {
			throw new IllegalArgumentException("Random draw must be in [0.0, 1.0), got " + u);
		}
		return (int) (u * size);
	}

	private static double parseSchoolMaxDistance(Properties prop) {
		if (prop == null) {
			return DEFAULT_SCHOOL_MAX_DISTANCE;
		}
		String raw = prop.getProperty(SCHOOL_MAX_DISTANCE_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			return DEFAULT_SCHOOL_MAX_DISTANCE;
		}
		double d;
		try {
			d = Double.parseDouble(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid " + SCHOOL_MAX_DISTANCE_KEY + ": " + raw, e);
		}
		if (!Double.isFinite(d) || d < 0.0) {
			throw new IllegalArgumentException(SCHOOL_MAX_DISTANCE_KEY + " must be >= 0, got " + raw);
		}
		return d;
	}
}
