package pseudo.gen;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.DoubleSupplier;

import jp.ac.ut.csis.pflow.geom.DistanceUtils;
import jp.ac.ut.csis.pflow.geom2.ILonLat;
import jp.ac.ut.csis.pflow.routing4.logic.Dijkstra;
import pseudo.acs.MNLParamAccessor;
import pseudo.acs.MkChainAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.core.Draw;
import pseudo.core.FailureCounts;
import pseudo.core.PointFormat;
import pseudo.core.Stream;
import pseudo.core.Streams;
import pseudo.gen.ActivityGenerator.PersonDayPlan;
import pseudo.res.Activity;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EMarkov;
import pseudo.res.EPurpose;
import pseudo.res.ETransition;
import pseudo.res.Facility;
import pseudo.res.GLonLat;
import pseudo.res.GMesh;
import pseudo.res.HouseHold;
import pseudo.res.Person;
import pt.MotifAnalyzer;
import utils.Roulette;

public abstract class AbstractActivityGenerator {

	public static final String MIN_DISTANCE_KEY = "destination.min.distance";
	/** Same-city mesh-choice distance floor in metres (DistanceUtils.distance returns metres). */
	public static final double DEFAULT_MIN_DISTANCE = 250.0;

	public Map<Integer, Integer> mapMotif = new HashMap<>();
	protected Country japan;
	protected MNLParamAccessor mnlAcs;
	protected Map<EMarkov, Map<EGender, MkChainAccessor>> mrkAcsMap;
	protected Properties prop;

	protected static final Dijkstra routing = new Dijkstra();

	protected final long TRAIN_SERVICE_START_TIME;
	protected final int timeInterval;
	protected final int MAX_SEARCH_DISTANDE;
	protected final double minDistance;
	protected final long runNumber;

	public static final class V33PersonInput {
		private final PersonRow person;
		private final HouseholdRow household;
		private final int laborToday;

		public V33PersonInput(PersonRow person, HouseholdRow household, int laborToday) {
			this.person = Objects.requireNonNull(person, "person");
			this.household = Objects.requireNonNull(household, "household");
			this.laborToday = laborToday;
		}

		public PersonRow person() { return person; }
		public HouseholdRow household() { return household; }
		public int laborToday() { return laborToday; }
	}

	public static final class ChosenDestination {
		private final GLonLat point;
		private final String placeKind;
		private final int placeFallback;

		public ChosenDestination(GLonLat point, String placeKind, int placeFallback) {
			this.point = Objects.requireNonNull(point, "point");
			this.placeKind = Objects.requireNonNull(placeKind, "placeKind");
			this.placeFallback = placeFallback;
		}

		public GLonLat point() { return point; }
		public String placeKind() { return placeKind; }
		public int placeFallback() { return placeFallback; }
	}

	public AbstractActivityGenerator(
			Country japan,
			MNLParamAccessor mnlAcs,
			Map<EMarkov, Map<EGender, MkChainAccessor>> mrkAcsMap) {
		this(japan, mnlAcs, mrkAcsMap, null);
	}

	public AbstractActivityGenerator(
			Country japan,
			MNLParamAccessor mnlAcs,
			Map<EMarkov, Map<EGender, MkChainAccessor>> mrkAcsMap,
			Properties prop) {
		this.japan = japan;
		this.mnlAcs = mnlAcs;
		this.mrkAcsMap = mrkAcsMap;
		this.prop = prop;
		this.TRAIN_SERVICE_START_TIME = prop != null
				? Long.parseLong(prop.getProperty("train.service.start", "18000")) : 18000L;
		this.timeInterval = MkChainAccessor.parseTimeInterval(prop);
		this.MAX_SEARCH_DISTANDE = prop != null
				? Integer.parseInt(prop.getProperty("max.destination.search.distance", "20000")) : 20000;
		this.minDistance = parseMinDistance(prop);
		this.runNumber = parseRunNumber(prop);
	}

	public static double parseMinDistance(Properties prop) {
		if (prop == null) {
			return DEFAULT_MIN_DISTANCE;
		}
		String raw = prop.getProperty(MIN_DISTANCE_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			return DEFAULT_MIN_DISTANCE;
		}
		double d;
		try {
			d = Double.parseDouble(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid " + MIN_DISTANCE_KEY + ": " + raw, e);
		}
		if (!Double.isFinite(d) || d <= 0.0) {
			throw new IllegalArgumentException(MIN_DISTANCE_KEY + " must be finite and > 0, got " + raw);
		}
		return d;
	}

	public static double sameCityMeshWeight(double capacity, double distanceMetres, double minDistanceMetres) {
		if (!Double.isFinite(minDistanceMetres) || minDistanceMetres <= 0.0) {
			throw new IllegalArgumentException(
					MIN_DISTANCE_KEY + " must be finite and > 0, got " + minDistanceMetres);
		}
		if (!Double.isFinite(distanceMetres) || distanceMetres < 0.0) {
			throw new IllegalArgumentException("Invalid distanceMetres: " + distanceMetres);
		}
		double effective = Math.max(distanceMetres, minDistanceMetres);
		return capacity / (effective * effective);
	}

	public static boolean sameFormattedPoint(double lonA, double latA, double lonB, double latB) {
		return PointFormat.lonLat(lonA).equals(PointFormat.lonLat(lonB))
				&& PointFormat.lonLat(latA).equals(PointFormat.lonLat(latB));
	}

	private static long parseRunNumber(Properties prop) {
		if (prop == null) {
			return 1L;
		}
		String raw = prop.getProperty("run.number");
		if (raw == null || raw.trim().isEmpty()) {
			return 1L;
		}
		return Long.parseLong(raw.trim());
	}

	protected Stream activityStream(long personId) {
		return Streams.of(this.runNumber, Draw.ACTIVITY, personId);
	}

	protected int formatTime(int time, int interval) {
		return (time / interval) * interval;
	}

	/**
	 * Creates the next activity without mutating {@code preActivity} in place (register A2);
	 * consecutive stay durations are finalized once via {@link #finalizeActivityDurations}.
	 */
	protected static Activity createActivity(
			Activity preActivity,
			GLonLat dest,
			int startTime,
			int endTime,
			EPurpose purpose) {
		int duration = endTime - startTime;
		return new Activity(dest, startTime, duration, purpose);
	}

	protected static void finalizeActivityDurations(List<Activity> acts, int endOfDay) {
		if (acts == null || acts.isEmpty()) {
			return;
		}
		for (int idx = 0; idx + 1 < acts.size(); idx++) {
			Activity cur = acts.get(idx);
			Activity next = acts.get(idx + 1);
			cur.setDuration(next.getStartTime() - cur.getStartTime());
		}
		Activity last = acts.get(acts.size() - 1);
		last.setDuration(endOfDay - last.getStartTime());
	}

	protected int setMotif(Person person) {
		List<Activity> acts = person.getActivities();
		if (acts.size() > 0) {
			List<Integer> list = new ArrayList<>();
			int counter = 100;
			for (Activity a : acts) {
				EPurpose purpose = a.getPurpose();
				int loc;
				if (purpose == EPurpose.HOME
						|| purpose == EPurpose.OFFICE
						|| purpose == EPurpose.SCHOOL) {
					loc = purpose.getId();
				} else {
					loc = counter++;
				}
				list.add(loc);
			}
			list = MotifAnalyzer.compress(list);
			return MotifAnalyzer.getType(1, list);
		}
		return -1;
	}

	public static double meshCapacity(ETransition transition, GMesh mesh, EGender gender) {
		List<Double> values = mesh.getEconomics();
		if (values.size() > 0) {
			switch (transition) {
			case OFFICE:
				return gender != EGender.FEMALE ? mesh.getEconomics(14) : mesh.getEconomics(15);
			case SHOPPING:
				return mesh.getEconomics(4);
			case EATING:
				return mesh.getEconomics(new int[]{8, 9});
			case FREE:
				return mesh.getEconomics(new int[]{5, 7, 10, 12});
			case BUSINESS:
				return mesh.getEconomics(0);
			default:
				return mesh.getEconomics(0);
			}
		} else {
			return 0;
		}
	}

	protected double getMeshCapacity(ETransition transition, GMesh mesh, EGender gender) {
		return meshCapacity(transition, mesh, gender);
	}

	public static List<Double> meshCapacities(ETransition transition, List<GMesh> meshes, EGender gender) {
		List<Double> res = new ArrayList<>();
		for (GMesh mesh : meshes) {
			double capacity = (transition != ETransition.HOSPITAL)
					? meshCapacity(transition, mesh, gender)
					: mesh.getHospitalCapacity();
			res.add(capacity);
		}
		return res;
	}

	protected List<Double> getMeshCapacity(ETransition transition, List<GMesh> meshes, EGender gender) {
		return meshCapacities(transition, meshes, gender);
	}

	public static List<Facility> facilitiesFor(ETransition transition, GMesh mesh) {
		if (transition == ETransition.HOSPITAL) {
			return mesh.getHospitals();
		} else if (transition == ETransition.SHOPPING) {
			return mesh.getRetails();
		} else if (transition == ETransition.EATING) {
			return mesh.getRestaurants();
		} else {
			return mesh.getFacilities();
		}
	}

	public static String wantedPlaceKind(ETransition transition) {
		if (transition == ETransition.HOSPITAL) {
			return "hospital";
		} else if (transition == ETransition.SHOPPING) {
			return "shop";
		} else if (transition == ETransition.EATING) {
			return "restaurant";
		} else {
			return "building";
		}
	}

	protected List<Facility> getFacilities(ETransition transition, GMesh mesh) {
		return facilitiesFor(transition, mesh);
	}

	private static boolean hasPositiveFiniteTotal(List<Double> weights) {
		double sum = 0.0;
		for (Double w : weights) {
			if (w == null || !Double.isFinite(w) || w < 0.0) {
				throw new Roulette.NoWeight("invalid weight: " + w);
			}
			sum += w;
		}
		if (!Double.isFinite(sum)) {
			throw new Roulette.NoWeight("total weight overflowed: " + sum);
		}
		return sum > 0.0;
	}

	private static double positiveFiniteBuildingTotal(List<Facility> buildings) {
		double total = 0.0;
		for (Facility f : buildings) {
			double cap = f.getCapacity();
			if (!Double.isFinite(cap) || cap < 0.0) {
				return 0.0;
			}
			total += cap;
			if (!Double.isFinite(total)) {
				return 0.0;
			}
		}
		return total;
	}

	private static Facility pickBuildingFallback(
			List<GMesh> meshes, List<Double> primaryMeshWeights, DoubleSupplier rng) {
		boolean sawAnyBuilding = false;
		List<GMesh> candidateMeshes = new ArrayList<>();
		List<Double> candidatePrimaryWeights = new ArrayList<>();
		List<Double> candidateBuildingTotals = new ArrayList<>();
		for (int i = 0; i < meshes.size(); i++) {
			GMesh m = meshes.get(i);
			if (m != null && !m.getFacilities().isEmpty()) {
				sawAnyBuilding = true;
				double totalBuildingCap = positiveFiniteBuildingTotal(m.getFacilities());
				if (totalBuildingCap > 0.0) {
					candidateMeshes.add(m);
					candidatePrimaryWeights.add(primaryMeshWeights.get(i));
					candidateBuildingTotals.add(totalBuildingCap);
				}
			}
		}
		if (candidateMeshes.isEmpty()) {
			if (sawAnyBuilding) {
				throw new Roulette.NoWeight("all fallback buildings have zero or non-positive capacity");
			}
			return null;
		}

		List<Double> fallbackWeights = hasPositiveFiniteTotal(candidatePrimaryWeights)
				? candidatePrimaryWeights
				: candidateBuildingTotals;

		int meshIdx = Roulette.choice(fallbackWeights, rng.getAsDouble());
		List<Facility> buildings = candidateMeshes.get(meshIdx).getFacilities();
		List<Double> buildingCaps = new ArrayList<>(buildings.size());
		for (Facility f : buildings) {
			buildingCaps.add(f.getCapacity());
		}
		int facIdx = Roulette.choice(buildingCaps, rng.getAsDouble());
		return buildings.get(facIdx);
	}

	public static GLonLat choiceDestination(
			City city, ETransition transition, EGender gender, DoubleSupplier rng) {
		ChosenDestination chosen = chooseDestinationDetailed(city, transition, gender, rng);
		return chosen != null ? chosen.point() : null;
	}

	public static ChosenDestination chooseDestinationDetailed(
			City city, ETransition transition, EGender gender, DoubleSupplier rng) {
		Objects.requireNonNull(rng, "rng");
		if (city == null) {
			return null;
		}
		List<GMesh> meshes = city.getMeshes();
		if (meshes.isEmpty()) {
			return null;
		}
		List<Double> meshCapacities = meshCapacities(transition, meshes, gender);

		Set<Integer> excludedMeshes = new HashSet<>();
		boolean sawZeroWeightWanted = false;

		while (excludedMeshes.size() < meshes.size()) {
			List<Double> filteredCapacities = new ArrayList<>();
			List<GMesh> filteredMeshes = new ArrayList<>();
			List<Integer> filteredIndices = new ArrayList<>();

			for (int i = 0; i < meshes.size(); i++) {
				if (!excludedMeshes.contains(i)) {
					filteredCapacities.add(meshCapacities.get(i));
					filteredMeshes.add(meshes.get(i));
					filteredIndices.add(i);
				}
			}

			if (filteredMeshes.isEmpty()) {
				break;
			}
			if (!hasPositiveFiniteTotal(filteredCapacities)) {
				break;
			}

			int choice = Roulette.choice(filteredCapacities, rng.getAsDouble());
			GMesh mesh = filteredMeshes.get(choice);

			if (mesh != null) {
				List<Facility> facilities = facilitiesFor(transition, mesh);
				if (!facilities.isEmpty()) {
					List<Double> facilityCapacities = new ArrayList<>(facilities.size());
					for (Facility f : facilities) {
						facilityCapacities.add(f.getCapacity());
					}
					if (hasPositiveFiniteTotal(facilityCapacities)) {
						int facilityChoice = Roulette.choice(facilityCapacities, rng.getAsDouble());
						Facility fac = facilities.get(facilityChoice);
						return new ChosenDestination(
								new GLonLat(fac, city.getId()), wantedPlaceKind(transition), 0);
					}
					sawZeroWeightWanted = true;
				}
				excludedMeshes.add(filteredIndices.get(choice));
			}
		}

		Facility fallbackFac = pickBuildingFallback(meshes, meshCapacities, rng);
		if (fallbackFac != null) {
			return new ChosenDestination(
					new GLonLat(fallbackFac, city.getId()), "building", 1);
		}
		if (sawZeroWeightWanted) {
			throw new Roulette.NoWeight("all matching facilities have zero capacity");
		}
		return null;
	}

	// Only for commute / same-city
	public static GLonLat choiceDestination2(
			GLonLat origin, City city, ETransition transition, EGender gender, DoubleSupplier rng) {
		return choiceDestination2(origin, city, transition, gender, DEFAULT_MIN_DISTANCE, rng);
	}

	public static GLonLat choiceDestination2(
			GLonLat origin,
			City city,
			ETransition transition,
			EGender gender,
			double minDistanceMetres,
			DoubleSupplier rng) {
		ChosenDestination chosen = chooseDestination2Detailed(
				origin, city, transition, gender, minDistanceMetres, rng);
		return chosen != null ? chosen.point() : null;
	}

	public static ChosenDestination chooseDestination2Detailed(
			GLonLat origin, City city, ETransition transition, EGender gender, DoubleSupplier rng) {
		return chooseDestination2Detailed(origin, city, transition, gender, DEFAULT_MIN_DISTANCE, rng);
	}

	public static ChosenDestination chooseDestination2Detailed(
			GLonLat origin,
			City city,
			ETransition transition,
			EGender gender,
			double minDistanceMetres,
			DoubleSupplier rng) {
		Objects.requireNonNull(origin, "origin");
		Objects.requireNonNull(rng, "rng");
		if (!Double.isFinite(minDistanceMetres) || minDistanceMetres <= 0.0) {
			throw new IllegalArgumentException(
					MIN_DISTANCE_KEY + " must be finite and > 0, got " + minDistanceMetres);
		}
		if (city == null) {
			return null;
		}
		List<GMesh> meshes = city.getMeshes();
		if (meshes.isEmpty()) {
			return null;
		}
		List<Double> capacities = meshCapacities(transition, meshes, gender);
		List<Double> allWeights = new ArrayList<>(meshes.size());
		for (int i = 0; i < meshes.size(); i++) {
			ILonLat center = meshes.get(i).getCenter();
			double distance = DistanceUtils.distance(
					origin.getLon(), origin.getLat(), center.getLon(), center.getLat());
			allWeights.add(sameCityMeshWeight(capacities.get(i), distance, minDistanceMetres));
		}

		Set<Integer> excludedMeshes = new HashSet<>();
		boolean sawZeroWeightWanted = false;

		while (excludedMeshes.size() < meshes.size()) {
			List<Double> probs = new ArrayList<>();
			List<GMesh> filteredMeshes = new ArrayList<>();
			List<Integer> filteredIndices = new ArrayList<>();
			for (int i = 0; i < meshes.size(); i++) {
				if (!excludedMeshes.contains(i)) {
					probs.add(allWeights.get(i));
					filteredMeshes.add(meshes.get(i));
					filteredIndices.add(i);
				}
			}

			if (filteredMeshes.isEmpty()) {
				break;
			}
			if (!hasPositiveFiniteTotal(probs)) {
				break;
			}

			int choice = Roulette.choice(probs, rng.getAsDouble());
			GMesh mesh = filteredMeshes.get(choice);

			if (mesh != null) {
				List<Facility> facilities = facilitiesFor(transition, mesh);
				if (!facilities.isEmpty()) {
					List<Double> facilityCapacities = new ArrayList<>(facilities.size());
					for (Facility f : facilities) {
						facilityCapacities.add(f.getCapacity());
					}
					if (hasPositiveFiniteTotal(facilityCapacities)) {
						int facilityChoice = Roulette.choice(facilityCapacities, rng.getAsDouble());
						Facility fac = facilities.get(facilityChoice);
						return new ChosenDestination(
								new GLonLat(fac, city.getId()), wantedPlaceKind(transition), 0);
					}
					sawZeroWeightWanted = true;
				}
				excludedMeshes.add(filteredIndices.get(choice));
			}
		}

		Facility fallbackFac = pickBuildingFallback(meshes, allWeights, rng);
		if (fallbackFac != null) {
			return new ChosenDestination(
					new GLonLat(fallbackFac, city.getId()), "building", 1);
		}
		if (sawZeroWeightWanted) {
			throw new Roulette.NoWeight("all matching facilities have zero capacity");
		}
		return null;
	}

	protected ChosenDestination chooseFreeDestinationDetailed(
			GLonLat origin,
			ETransition transition,
			boolean senior,
			EGender gender,
			ELabor labor,
			DoubleSupplier rng) {
		Objects.requireNonNull(rng, "rng");
		City city = japan.getCity(origin.getGcode());
		if (city == null) {
			return null;
		}
		ECity cityType = city.getType();
		List<Double> params = mnlAcs.get(labor, cityType, transition);
		if (params == null) {
			return null;
		}

		List<City> cities = new ArrayList<>(japan.searchCities(MAX_SEARCH_DISTANDE, city));
		cities.sort(Comparator.comparing(City::getId));
		if (cities.isEmpty()) {
			return null;
		}

		City dcity;
		{
			List<Double> capcities = new ArrayList<>();
			double deno = 0;
			for (City ecity : cities) {
				double dx = ecity.getLon() - city.getLon();
				double dy = ecity.getLat() - city.getLat();
				double distance = Math.sqrt(dx * dx + dy * dy);
				double prob = Math.exp(
						params.get(0) * distance
								+ params.get(1) * (gender != EGender.MALE ? 1 : 0)
								+ params.get(2) * (city.getId().equals(ecity.getId()) ? 1 : 0)
								+ params.get(3) * (senior ? 1 : 0)
								+ params.get(4) * ecity.getArea()
								+ params.get(5) * ecity.getPopRatio() / 1000
								+ params.get(6) * ecity.getOfficeRatio() / 1000);
				capcities.add(prob);
				deno += prob;
			}
			for (int i = 0; i < capcities.size(); i++) {
				capcities.set(i, capcities.get(i) / deno);
			}

			int choice = Roulette.choice(capcities, rng.getAsDouble());
			dcity = cities.get(choice);
		}

		if (dcity != null) {
			if (!city.getId().equals(dcity.getId())) {
				return chooseDestinationDetailed(dcity, transition, gender, rng);
			} else {
				return chooseDestination2Detailed(origin, dcity, transition, gender, this.minDistance, rng);
			}
		}
		return null;
	}

	protected GLonLat choiceFreeDestination(
			GLonLat origin,
			ETransition transition,
			boolean senior,
			EGender gender,
			ELabor labor,
			DoubleSupplier rng) {
		ChosenDestination chosen = chooseFreeDestinationDetailed(origin, transition, senior, gender, labor, rng);
		return chosen != null ? chosen.point() : null;
	}

	protected GLonLat choiceFreeDestination(
			GLonLat origin,
			ETransition transition,
			EGender gender,
			Integer threshold,
			DoubleSupplier rng) {
		Objects.requireNonNull(rng, "rng");
		City city = japan.getCity(origin.getGcode());
		if (city == null) {
			return null;
		}

		List<City> cities = new ArrayList<>(japan.searchCities(threshold, city));
		cities.sort(Comparator.comparing(City::getId));
		if (cities.isEmpty()) {
			return null;
		}
		List<GMesh> meshes = new ArrayList<>();

		for (City ecity : cities) {
			meshes.addAll(ecity.getMeshes());
		}
		if (meshes.isEmpty()) {
			return null;
		}
		List<Double> meshCapacities = getMeshCapacity(transition, meshes, gender);

		Set<Integer> excludedMeshes = new HashSet<>();
		boolean sawZeroWeightWanted = false;

		while (excludedMeshes.size() < meshes.size()) {
			List<Double> filteredCapacities = new ArrayList<>();
			List<GMesh> filteredMeshes = new ArrayList<>();
			List<Integer> filteredIndices = new ArrayList<>();

			for (int i = 0; i < meshes.size(); i++) {
				if (!excludedMeshes.contains(i)) {
					filteredCapacities.add(meshCapacities.get(i));
					filteredMeshes.add(meshes.get(i));
					filteredIndices.add(i);
				}
			}

			if (filteredMeshes.isEmpty()) {
				break;
			}
			if (!hasPositiveFiniteTotal(filteredCapacities)) {
				break;
			}

			int choice = Roulette.choice(filteredCapacities, rng.getAsDouble());
			GMesh mesh = filteredMeshes.get(choice);

			if (mesh != null) {
				List<Facility> facilities = getFacilities(transition, mesh);
				if (!facilities.isEmpty()) {
					List<Double> facilityCapacities = new ArrayList<>();
					for (Facility f : facilities) {
						facilityCapacities.add(f.getCapacity());
					}
					if (hasPositiveFiniteTotal(facilityCapacities)) {
						int facilityChoice = Roulette.choice(facilityCapacities, rng.getAsDouble());
						Facility fac = facilities.get(facilityChoice);
						return new GLonLat(fac, city.getId());
					}
					sawZeroWeightWanted = true;
				}
				excludedMeshes.add(filteredIndices.get(choice));
			}
		}

		Facility fallbackFac = pickBuildingFallback(meshes, meshCapacities, rng);
		if (fallbackFac != null) {
			return new GLonLat(fallbackFac, city.getId());
		}
		if (sawZeroWeightWanted) {
			throw new Roulette.NoWeight("all matching facilities have zero capacity");
		}
		return null;
	}

	protected abstract Callable<Integer> createTask(
			Map<Integer, Integer> mapMotif, int id, List<HouseHold> households);

	protected PersonDayPlan generateV33PersonDay(
			V33PersonInput input, Stream s, FailureCounts failureCounts) {
		throw new UnsupportedOperationException(
				getClass().getSimpleName() + " does not implement generateV33PersonDay");
	}

	public List<PersonDayPlan> assignV33(List<V33PersonInput> inputs, FailureCounts failureCounts) {
		Objects.requireNonNull(inputs, "inputs");
		Objects.requireNonNull(failureCounts, "failureCounts");
		if (inputs.isEmpty()) {
			return Collections.emptyList();
		}

		int numThreads = resolveNumThreads();
		int listSize = inputs.size();
		int taskNum = numThreads * 10;
		int stepSize = listSize / taskNum + (listSize % taskNum != 0 ? 1 : 0);

		List<Callable<List<PersonDayPlan>>> tasks = new ArrayList<>();
		for (int i = 0; i < listSize; i += stepSize) {
			int end = Math.min(listSize, i + stepSize);
			List<V33PersonInput> slice = inputs.subList(i, end);
			tasks.add(() -> {
				List<PersonDayPlan> out = new ArrayList<>(slice.size());
				for (V33PersonInput in : slice) {
					Stream s = activityStream(in.person().personId);
					out.add(generateV33PersonDay(in, s, failureCounts));
				}
				return out;
			});
		}

		ExecutorService es = Executors.newFixedThreadPool(numThreads);
		List<Future<List<PersonDayPlan>>> futures;
		try {
			futures = es.invokeAll(tasks);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new RuntimeException("Activity generation tasks interrupted", ex);
		} finally {
			es.shutdown();
		}

		List<PersonDayPlan> combined = new ArrayList<>(listSize);
		for (Future<List<PersonDayPlan>> f : futures) {
			try {
				combined.addAll(f.get());
			} catch (ExecutionException ex) {
				Throwable cause = ex.getCause();
				if (cause instanceof RuntimeException) {
					throw (RuntimeException) cause;
				}
				throw new RuntimeException("Activity generation task failed", cause);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new RuntimeException("Activity generation task interrupted", ex);
			}
		}
		combined.sort(Comparator.comparingLong(PersonDayPlan::personId));
		return combined;
	}

	protected int resolveNumThreads() {
		int availableCores = Runtime.getRuntime().availableProcessors();
		String defaultVal = (prop != null)
				? prop.getProperty("numThreads", String.valueOf(availableCores))
				: String.valueOf(availableCores);
		int numThreads = Integer.parseInt(System.getProperty("numThreads", defaultVal));
		if (numThreads < 1) {
			throw new IllegalArgumentException("numThreads must be >= 1, got " + numThreads);
		}
		return numThreads;
	}

	public int assign(List<HouseHold> household) {
		if (household == null || household.isEmpty()) {
			return 0;
		}
		int numThreads = resolveNumThreads();
		int listSize = household.size();
		int taskNum = numThreads * 10;
		int stepSize = listSize / taskNum + (listSize % taskNum != 0 ? 1 : 0);
		List<Callable<Integer>> listTasks = new ArrayList<>();
		for (int i = 0; i < listSize; i += stepSize) {
			int end = Math.min(listSize, i + stepSize);
			List<HouseHold> subList = household.subList(i, end);
			listTasks.add(createTask(mapMotif, i / stepSize, subList));
		}

		ExecutorService es = Executors.newFixedThreadPool(numThreads);
		List<Future<Integer>> futures;
		try {
			futures = es.invokeAll(listTasks);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new RuntimeException("Activity generation tasks interrupted", ex);
		} finally {
			es.shutdown();
		}
		for (Future<Integer> f : futures) {
			try {
				f.get();
			} catch (ExecutionException ex) {
				throw new RuntimeException("Activity generation task failed", ex.getCause());
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new RuntimeException("Activity generation task interrupted", ex);
			}
		}
		return 0;
	}
}
