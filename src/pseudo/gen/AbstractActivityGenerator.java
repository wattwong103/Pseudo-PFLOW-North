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
import pseudo.core.Draw;
import pseudo.core.Stream;
import pseudo.core.Streams;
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
	public Map<Integer, Integer> mapMotif = new HashMap<>();
	protected Country japan;
	protected MNLParamAccessor mnlAcs;
	protected Map<EMarkov, Map<EGender, MkChainAccessor>> mrkAcsMap;
	protected Properties prop;

	protected static final Dijkstra routing = new Dijkstra();

	protected final long TRAIN_SERVICE_START_TIME;
	protected final int timeInterval;
	protected final int MAX_SEARCH_DISTANDE;
	protected final long runNumber;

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
		this.timeInterval = prop != null
				? Integer.parseInt(prop.getProperty("activity.time.interval", "900")) : 900;
		this.MAX_SEARCH_DISTANDE = prop != null
				? Integer.parseInt(prop.getProperty("max.destination.search.distance", "20000")) : 20000;
		this.runNumber = parseRunNumber(prop);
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

	protected static Activity createActivity(
			Activity preActivity,
			GLonLat dest,
			int startTime,
			int endTime,
			EPurpose purpose) {
		long preDuration = startTime - preActivity.getStartTime();
		preActivity.setDuration(preDuration);

		int duration = endTime - startTime;
		return new Activity(dest, startTime, duration, purpose);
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

	protected List<Facility> getFacilities(ETransition transition, GMesh mesh) {
		return facilitiesFor(transition, mesh);
	}

	public static GLonLat choiceDestination(
			City city, ETransition transition, EGender gender, DoubleSupplier rng) {
		Objects.requireNonNull(rng, "rng");
		List<GMesh> meshes = city.getMeshes();
		List<Double> meshCapacities = meshCapacities(transition, meshes, gender);

		Set<Integer> excludedMeshes = new HashSet<>();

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
				return null;
			}

			int choice = Roulette.choice(filteredCapacities, rng.getAsDouble());
			GMesh mesh = filteredMeshes.get(choice);

			if (mesh != null) {
				List<Facility> facilities = facilitiesFor(transition, mesh);
				if (!facilities.isEmpty()) {
					List<Double> facilityCapacities = new ArrayList<>();
					for (Facility f : facilities) {
						facilityCapacities.add(f.getCapacity());
					}
					int facilityChoice = Roulette.choice(facilityCapacities, rng.getAsDouble());
					Facility fac = facilities.get(facilityChoice);
					return new GLonLat(fac, city.getId());
				} else {
					excludedMeshes.add(filteredIndices.get(choice));
				}
			}
		}

		for (GMesh mesh : meshes) {
			List<Facility> allFacilities = mesh.getFacilities();
			if (!allFacilities.isEmpty()) {
				List<Double> facilityCapacities = new ArrayList<>();
				for (Facility f : allFacilities) {
					facilityCapacities.add(f.getCapacity());
				}
				int facilityChoice = Roulette.choice(facilityCapacities, rng.getAsDouble());
				Facility fac = allFacilities.get(facilityChoice);
				return new GLonLat(fac, city.getId());
			}
		}

		return null;
	}

	// Only for commute / same-city
	public static GLonLat choiceDestination2(
			GLonLat origin, City city, ETransition transition, EGender gender, DoubleSupplier rng) {
		Objects.requireNonNull(rng, "rng");
		List<GMesh> meshes = city.getMeshes();
		List<Double> capacities = meshCapacities(transition, meshes, gender);
		Set<Integer> excludedMeshes = new HashSet<>();

		while (excludedMeshes.size() < meshes.size()) {
			List<Double> probs = new ArrayList<>();
			List<GMesh> filteredMeshes = new ArrayList<>();
			List<Integer> filteredIndices = new ArrayList<>();
			for (int i = 0; i < meshes.size(); i++) {
				if (!excludedMeshes.contains(i)) {
					GMesh tmesh = meshes.get(i);
					ILonLat center = tmesh.getCenter();
					double distance = DistanceUtils.distance(
							origin.getLon(), origin.getLat(), center.getLon(), center.getLat());
					probs.add(capacities.get(i) / Math.pow(distance, 2));
					filteredMeshes.add(tmesh);
					filteredIndices.add(i);
				}
			}

			if (filteredMeshes.isEmpty()) {
				return null;
			}

			int choice = Roulette.choice(probs, rng.getAsDouble());
			GMesh mesh = filteredMeshes.get(choice);

			if (mesh != null) {
				List<Facility> facilities = facilitiesFor(transition, mesh);
				if (!facilities.isEmpty()) {
					List<Double> facilityCapacities = new ArrayList<>();
					for (Facility f : facilities) {
						facilityCapacities.add(f.getCapacity());
					}
					int facilityChoice = Roulette.choice(facilityCapacities, rng.getAsDouble());
					Facility fac = facilities.get(facilityChoice);
					return new GLonLat(fac, city.getId());
				} else {
					excludedMeshes.add(filteredIndices.get(choice));
				}
			}
		}

		for (GMesh mesh : meshes) {
			List<Facility> allFacilities = mesh.getFacilities();
			if (!allFacilities.isEmpty()) {
				List<Double> facilityCapacities = new ArrayList<>();
				for (Facility f : allFacilities) {
					facilityCapacities.add(f.getCapacity());
				}
				int facilityChoice = Roulette.choice(facilityCapacities, rng.getAsDouble());
				Facility fac = allFacilities.get(facilityChoice);
				return new GLonLat(fac, city.getId());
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
				return choiceDestination(dcity, transition, gender, rng);
			} else {
				return choiceDestination2(origin, dcity, transition, gender, rng);
			}
		}
		return null;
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
		List<GMesh> meshes = new ArrayList<>();

		for (City ecity : cities) {
			meshes.addAll(ecity.getMeshes());
		}
		List<Double> meshCapacities = getMeshCapacity(transition, meshes, gender);

		Set<Integer> excludedMeshes = new HashSet<>();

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
				return null;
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
					int facilityChoice = Roulette.choice(facilityCapacities, rng.getAsDouble());
					Facility fac = facilities.get(facilityChoice);
					return new GLonLat(fac, fac.getGcode());
				} else {
					excludedMeshes.add(filteredIndices.get(choice));
				}
			}
		}

		for (GMesh mesh : meshes) {
			List<Facility> allFacilities = mesh.getFacilities();
			if (!allFacilities.isEmpty()) {
				List<Double> facilityCapacities = new ArrayList<>();
				for (Facility f : allFacilities) {
					facilityCapacities.add(f.getCapacity());
				}
				int facilityChoice = Roulette.choice(facilityCapacities, rng.getAsDouble());
				Facility fac = allFacilities.get(facilityChoice);
				return new GLonLat(fac, fac.getGcode());
			}
		}

		return null;
	}

	protected abstract Callable<Integer> createTask(
			Map<Integer, Integer> mapMotif, int id, List<HouseHold> households);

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
