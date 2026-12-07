package pseudo.gen;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import jp.ac.ut.csis.pflow.routing4.logic.Dijkstra;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
import pseudo.acs.ActivityHandoffAccessor;
import pseudo.acs.ActivityHandoffAccessor.ActivityRow;
import pseudo.acs.ActivityHandoffAccessor.PersonDayInput;
import pseudo.acs.DataAccessor;
import pseudo.acs.ModeAccessor;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.core.BusStops;
import pseudo.core.DayClock;
import pseudo.core.DayType;
import pseudo.core.Draw;
import pseudo.core.FailureCounts;
import pseudo.core.LegRow;
import pseudo.core.ModeMenu;
import pseudo.core.ModeOption;
import pseudo.core.PersonDay;
import pseudo.core.PointFormat;
import pseudo.core.RailNetwork;
import pseudo.core.RoadNetworks;
import pseudo.core.RoadRouteIndex;
import pseudo.core.RunFolder;
import pseudo.core.Stay;
import pseudo.core.Stream;
import pseudo.core.Streams;
import pseudo.core.TablesWriter;
import pseudo.core.TripHomeFallback;
import pseudo.core.TripRow;
import pseudo.core.VehicleRule;
import pseudo.res.Activity;
import pseudo.res.City;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EPTCity;
import pseudo.res.EPurpose;
import pseudo.res.ETransport;
import pseudo.res.GLonLat;
import pseudo.res.Country;
import pseudo.res.Person;
import pseudo.res.Speed;
import pseudo.res.Trip;
import util.PathResolver;
import utils.ConfigLoader;
import utils.Roulette;

public class TripGenerator {

	/** An activity file name: any prefix, then _<5-digit city code>.csv (ActivityGenerator writes person_<city>.csv). */
	private static final Pattern CITY_FILE = Pattern.compile(".*_(\\d{5})\\.csv");

	private ModeAccessor modeAcs;
	private Country japan;
	private final Properties prop;

	private final double MAX_WALK_DISTANCE;
	private final double MAX_SEARCH_STATAION_DISTANCE;
	private final ModeMenu.Limits limits;
	private final long maxTimeS;
	private final BusStops busStops;
	private final double maxBusStopSearchDistance;
	private final RailNetwork railNetwork;
	private final RoadRouteIndex roadRoutes;
	private final double roadSearchDistanceM;


	public TripGenerator(Country japan, ModeAccessor modeAcs) {
		this(japan, modeAcs, null);
	}

	public TripGenerator(Country japan, ModeAccessor modeAcs, Properties prop) {
		this(japan, modeAcs, prop, null, null, null);
	}

	public TripGenerator(
			Country japan,
			ModeAccessor modeAcs,
			Properties prop,
			BusStops busStops,
			RailNetwork railNetwork) {
		this(japan, modeAcs, prop, busStops, railNetwork, null);
	}

	public TripGenerator(
			Country japan,
			ModeAccessor modeAcs,
			Properties prop,
			BusStops busStops,
			RailNetwork railNetwork,
			RoadRouteIndex roadRoutes) {
		super();
		this.japan = japan;
		this.modeAcs = modeAcs;
		this.prop = prop;
		this.MAX_WALK_DISTANCE = prop != null
				? Double.parseDouble(prop.getProperty("max.walk.distance", "3000")) : 3000;
		this.MAX_SEARCH_STATAION_DISTANCE = prop != null
				? Double.parseDouble(prop.getProperty("max.station.search.distance", "5000")) : 5000;
		this.limits = prop != null ? ModeMenu.resolveLimits(prop) : ModeMenu.Limits.defaults();
		this.maxTimeS = prop != null ? DayClock.resolveMaxTimeS(prop) : DayClock.DEFAULT_MAX_TIME_S;
		this.busStops = busStops;
		if (busStops != null || (prop != null && prop.getProperty(BusStops.MAX_SEARCH_DISTANCE_KEY) != null)) {
			this.maxBusStopSearchDistance = BusStops.resolveMaxSearchDistanceM(prop);
		} else {
			this.maxBusStopSearchDistance = BusStops.DEFAULT_MAX_SEARCH_DISTANCE_M;
		}
		this.railNetwork = railNetwork;
		if (prop != null) {
			RoadRouteIndex.resolveRoadTimeEnabled(prop);
		}
		this.roadRoutes = roadRoutes;
		this.roadSearchDistanceM = RoadRouteIndex.resolveSearchDistanceM(prop);
	}	
	
	protected double getRandom() {
		return ThreadLocalRandom.current().nextDouble();
	}
	
	private class TripTask implements Callable<Integer> {
		private int id;
		private List<Person> listAgents;
		private int error;
		private int total;
		private int tripCounter;
		private final Dijkstra routing = new Dijkstra();

		public TripTask(int id, List<Person> listAgents){
			this.id = id;
			this.listAgents = listAgents;
			this.total = error = 0;
			this.tripCounter = 0;
		}	
		
		private EPurpose convertHomeMode(ELabor labor) {
			switch(labor) {
			case WORKER:
				return EPurpose.OFFICE;
			case JOBLESS:
			case NO_LABOR:
			case UNDEFINED:
			case INFANT:
				return EPurpose.FREE;
			case PRE_SCHOOL:
			case PRIMARY_SCHOOL:
			case SECONDARY_SCHOOL:
			case HIGH_SCHOOL:
			case COLLEGE:
			case JUNIOR_COLLEGE:
			default:
				return EPurpose.SCHOOL;
			}
		}
		
		
		private int process(Person person) {
			List<Activity> activities = person.getActivities();
			Activity pre = activities.get(0);
			EGender gender = person.getGender();
			ELabor labor = person.getLabor();
			int age = person.getAge();
			Network station = japan.getStation();

			City city = japan.getCity(pre.getGcode());
			if(pre.getGcode().length()<5){
				city = japan.getCity("0" + pre.getGcode());
			}

			EPTCity type = city.getPTType();
			ETransport primaryMode = null;
			tripCounter = 0;
			if (activities.size() <= 1) {
				Trip t0 = new Trip(ETransport.NOT_DEFINED, EPurpose.HOME, 0, pre.getLocation(), pre.getLocation());
				t0.setTripId(++tripCounter);
				t0.setSubtripId(0);
				t0.setArrTime(0);
				person.addTrip(t0);
			}else {
				for (int i = 1; i < activities.size(); i++) {
					Activity next = activities.get(i);
					GLonLat oll = pre.getLocation();
					GLonLat dll = next.getLocation();
					
					EPurpose purpose = next.getPurpose();
					
					double distance = DistanceUtils.distance(oll, dll);
					if (distance > 0) {
						// choice mode
						Node station1 = routing.getNearestNode(station, oll.getLon(), oll.getLat(), MAX_SEARCH_STATAION_DISTANCE);
						Node station2 = routing.getNearestNode(station, dll.getLon(), dll.getLat(), MAX_SEARCH_STATAION_DISTANCE);
						ETransport nextMode = null;
						
						if (purpose != EPurpose.HOME) {
							List<Double> modeProbs = modeAcs.get(type, gender, purpose, age, distance);
							if (station1 == null || station2 == null || station1.getNodeID().equals(station2.getNodeID())){
								modeProbs = modeProbs.subList(0, modeProbs.size() - 1);
							}
							int tindex = Roulette.choiceOrFirst(modeProbs, getRandom());
							nextMode = modeAcs.getCode(tindex);
						}else {
							nextMode = primaryMode;
							if(nextMode == ETransport.TRAIN && !(station1 != null && station2 != null)) {
								nextMode = ETransport.CAR;
							}else if (nextMode == ETransport.WALK && distance > MAX_WALK_DISTANCE) {
								nextMode = ETransport.CAR;
							}
						}
							
						// store primary mode
						if (purpose == EPurpose.OFFICE || purpose == EPurpose.SCHOOL) {
							primaryMode = nextMode;
						}else {
							primaryMode = nextMode;
						}
						
						// create trip or sub trips
						int currentTripId = ++tripCounter;
						if (nextMode != ETransport.TRAIN) {
							// single mode
							long travelTime = (long)(distance/Speed.get(nextMode));
							long depTime = next.getStartTime() - travelTime;
							Trip trip = new Trip(nextMode, purpose, depTime, oll, dll);
							trip.setTripId(currentTripId);
							trip.setSubtripId(0);
							trip.setArrTime(depTime + travelTime);
							person.addTrip(trip);
						}else {
							long travelTime = 0;
							long time1 = 0;
							long time2 = 0;
							ETransport accMode, egrMode;
							// access time
							{
								EPurpose t_purpose = purpose != EPurpose.HOME ? purpose : convertHomeMode(labor);
								distance = DistanceUtils.distance(oll, station1);
								List<Double> probs = modeAcs.get(type, gender, t_purpose, age, distance);
								probs = probs.subList(0, probs.size()-1);
								int tindex = Roulette.choiceOrFirst(probs, getRandom());
								accMode = modeAcs.getCode(tindex);

								travelTime += (long)(distance / Speed.get(accMode));
								time1 = travelTime;
							}
							// trip time
							{
								distance = DistanceUtils.distance(station1, station2);
								travelTime += (long)(distance / Speed.get(nextMode));
								time2 = travelTime;
							}
							// egress time
							{
								EPurpose t_purpose = purpose != EPurpose.HOME ? purpose : convertHomeMode(labor);
								distance = DistanceUtils.distance(station2, dll);
								List<Double> probs = modeAcs.get(type, gender, t_purpose, age, distance);
								probs = probs.subList(0, probs.size()-1);
								int tindex = Roulette.choiceOrFirst(probs, getRandom());
								egrMode = modeAcs.getCode(tindex);
								travelTime += (long)(distance / Speed.get(egrMode));
							}
							// create sub trips — repMode = TRAIN (highest priority segment)
							long depTime = next.getStartTime()-travelTime;
							ETransport repMode = Trip.computeRepMode(
								Trip.computeRepMode(accMode, nextMode), egrMode);

							Trip t1 = new Trip(accMode, purpose, depTime, oll, station1);
							t1.setTripId(currentTripId); t1.setSubtripId(0); t1.setRepMode(repMode);
							Trip t2 = new Trip(nextMode, purpose, depTime+time1, station1, station2);
							t2.setTripId(currentTripId); t2.setSubtripId(1); t2.setRepMode(repMode);
							Trip t3 = new Trip(egrMode, purpose, depTime+time2, station2, dll);
							t3.setTripId(currentTripId); t3.setSubtripId(2); t3.setRepMode(repMode);
							t3.setArrTime(depTime + travelTime);
							person.addTrip(t1);
							person.addTrip(t2);
							person.addTrip(t3);
						}
					}
					pre = next;
				}
			}
			return 0;
		}

		@Override
		public Integer call() throws Exception {
			try {
			for (Person p : listAgents) {
				int res = process(p);
				if (res < 0) {
					this.error++;
				}
				this.total++;
			}
			} catch (Throwable t) {
				System.err.println("[TripGenerator task " + id + "] failed: " + t);
				t.printStackTrace();
				if (t instanceof Exception) throw (Exception) t;
				throw new RuntimeException(t);
			}
			// System.out.println(String.format("[%d]-%d-%d",id, error, total));
			return 0;
		}
	}

	
	public void generate(List<Person> agents) {
		// prepare thread processing
		int numThreads = Runtime.getRuntime().availableProcessors();
		System.out.println("NumOfThreads:" + numThreads);
		
		List<Callable<Integer> > listTasks = new ArrayList<>();
		int listSize = agents.size();
		int taskNum = numThreads * 10;
		int stepSize = listSize / taskNum + (listSize % taskNum != 0 ? 1 : 0);
		for (int i = 0; i < listSize; i+= stepSize){
			int end = i + stepSize;
			end = (listSize < end) ? listSize : end;
			List<Person> subList = agents.subList(i, end);
			listTasks.add(new TripTask(i, subList));
		}
		System.out.println("NumOfTasks:" + listTasks.size());
		
		// execute thread processing
		ExecutorService es = Executors.newFixedThreadPool(numThreads);
		List<Future<Integer>> futures;
		try {
			futures = es.invokeAll(listTasks);
			es.shutdown();
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new RuntimeException("Trip generation tasks interrupted", ex);
		}
		for (Future<Integer> f : futures) {
			try {
				f.get();
			} catch (ExecutionException ex) {
				throw new RuntimeException("Trip generation task failed", ex.getCause());
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new RuntimeException("Trip generation task interrupted", ex);
			}
		}
	}
	

	/**
	 * The trip file for an activity file: {@code person_13101.csv} (what ActivityGenerator writes)
	 * and {@code activity_13101.csv} both give {@code trip_13101.csv}.
	 *
	 * @throws IllegalArgumentException when the name does not end in {@code _<5-digit city code>.csv}
	 */
	static String tripFileName(String activityFileName) {
		Matcher m = CITY_FILE.matcher(activityFileName);
		if (!m.matches()) {
			throw new IllegalArgumentException("activity file " + activityFileName
					+ " does not end in _<5-digit city code>.csv, so its trip file cannot be named");
		}
		return "trip_" + m.group(1) + ".csv";
	}

	public static final class CityTripSummary {
		private final long personsHomeAllDay;
		private final long personsEndingAwayFromHome;
		private final Map<Integer, Long> tripsByMode;
		private final Map<Integer, Long> legsByMode;
		private final long largestTimeS;

		CityTripSummary(
				long personsHomeAllDay,
				long personsEndingAwayFromHome,
				Map<Integer, Long> tripsByMode,
				Map<Integer, Long> legsByMode,
				long largestTimeS) {
			this.personsHomeAllDay = personsHomeAllDay;
			this.personsEndingAwayFromHome = personsEndingAwayFromHome;
			this.tripsByMode = Collections.unmodifiableMap(new TreeMap<>(tripsByMode));
			this.legsByMode = Collections.unmodifiableMap(new TreeMap<>(legsByMode));
			this.largestTimeS = largestTimeS;
		}

		public long personsHomeAllDay() { return personsHomeAllDay; }
		public long personsEndingAwayFromHome() { return personsEndingAwayFromHome; }
		public Map<Integer, Long> tripsByMode() { return tripsByMode; }
		public Map<Integer, Long> legsByMode() { return legsByMode; }
		public long largestTimeS() { return largestTimeS; }
	}

	public static final class PlainRunResult {
		private final long runNumber;
		private final Map<String, CityTripSummary> cities;
		private final FailureCounts failureCounts;
		private final long largestTimeS;

		PlainRunResult(
				long runNumber,
				Map<String, CityTripSummary> cities,
				FailureCounts failureCounts,
				long largestTimeS) {
			this.runNumber = runNumber;
			this.cities = Collections.unmodifiableMap(new TreeMap<>(cities));
			this.failureCounts = Objects.requireNonNull(failureCounts, "failureCounts");
			this.largestTimeS = largestTimeS;
		}

		public long runNumber() { return runNumber; }
		public Map<String, CityTripSummary> cities() { return cities; }
		public FailureCounts failureCounts() { return failureCounts; }
		public long largestTimeS() { return largestTimeS; }
	}

	private static EPurpose convertHomeModeStatic(ELabor labor) {
		switch (labor) {
		case WORKER:
			return EPurpose.OFFICE;
		case JOBLESS:
		case NO_LABOR:
		case UNDEFINED:
		case INFANT:
			return EPurpose.FREE;
		case PRE_SCHOOL:
		case PRIMARY_SCHOOL:
		case SECONDARY_SCHOOL:
		case HIGH_SCHOOL:
		case COLLEGE:
		case JUNIOR_COLLEGE:
		default:
			return EPurpose.SCHOOL;
		}
	}

	/**
	 * Nearest-station lookup within {@code maxDist} metres.
	 * Uses the same search envelope and strict {@code d < bestDist} rule as
	 * {@code ARoutingLogic.getNearestNode} (the first candidate found stays on a distance tie).
	 */
	public static Node nearestStation(Network station, double lon, double lat, double maxDist) {
		if (station == null) {
			return null;
		}
		double w = maxDist * 1.2E-5;
		double h = maxDist * 1.2E-5;
		List<Node> candidates = station.queryNode(lon - w, lat - h, lon + w, lat + h);
		Node best = null;
		double bestDist = maxDist;
		for (Node n : candidates) {
			double d = DistanceUtils.distance(lon, lat, n.getLon(), n.getLat());
			if (d < bestDist) {
				best = n;
				bestDist = d;
			}
		}
		return best;
	}

	private List<Double> lookupModeShares(
			EPTCity cityType,
			EGender gender,
			EPurpose purpose,
			int age,
			double distance,
			String gcode,
			FailureCounts failureCounts) {
		ModeAccessor.LookupResult res = modeAcs.lookup(cityType, gender, purpose, age, distance);
		if (res.borrowed()) {
			failureCounts.note(gcode, "mode_cell_borrowed", 1L);
		}
		return res.shares();
	}

	private static final class LegSpec {
		final int mode;
		final String carRole;
		final GLonLat from;
		final GLonLat to;
		final long durS;

		LegSpec(int mode, String carRole, GLonLat from, GLonLat to, long durS) {
			this.mode = mode;
			this.carRole = carRole;
			this.from = from;
			this.to = to;
			this.durS = durS;
		}
	}

	private static TripRow buildTripHomeFallback(
			List<Stay> keptStays,
			List<TripRow> keptTrips,
			int curPurpose,
			GLonLat curPoint,
			String curPlaceKind,
			int curPlaceFallback,
			long curStartS,
			ActivityRow next,
			GLonLat dll,
			Properties prop) {
		Stay fromStay = new Stay(curPurpose, curPoint, curPlaceKind, curPlaceFallback, curStartS, curStartS);
		Stay homeStay = new Stay(
				next.purpose(), dll, next.placeKind(), next.placeFallback(),
				next.transitionS(), next.transitionS());
		List<Stay> staysThroughFrom = new ArrayList<>(keptStays.size() + 1);
		staysThroughFrom.addAll(keptStays);
		staysThroughFrom.add(fromStay);
		return TripHomeFallback.make(staysThroughFrom, keptTrips, fromStay, homeStay, next.transitionS(), prop);
	}

	PersonDay buildPlainPersonDay(
			PersonDayInput dayIn,
			PersonRow person,
			String gcode,
			EPTCity cityType,
			long runNumber,
			FailureCounts failureCounts) {
		return buildPlainPersonDay(dayIn, person, null, gcode, cityType, runNumber, failureCounts);
	}

	PersonDay buildPlainPersonDay(
			PersonDayInput dayIn,
			PersonRow person,
			HouseholdRow household,
			String gcode,
			EPTCity cityType,
			long runNumber,
			FailureCounts failureCounts) {
		EGender gender = EGender.getType(person.gender);
		if (gender == null) {
			throw new IllegalArgumentException("Invalid gender code for person " + person.personId + ": " + person.gender);
		}
		ELabor laborToday = ELabor.getType(dayIn.laborToday());
		if (laborToday == null) {
			throw new IllegalArgumentException(
					"Invalid labor_today for person " + person.personId + ": " + dayIn.laborToday());
		}
		int age = person.age;
		Stream stream = Streams.of(runNumber, Draw.TRIP_PLAIN, person.personId);
		Network station = japan.getStation();

		List<ActivityRow> acts = dayIn.activities();
		int n = acts.size();
		ActivityRow first = acts.get(0);
		int curPurpose = first.purpose();
		GLonLat curPoint = new GLonLat(first.lon(), first.lat(), gcode);
		String curPlaceKind = first.placeKind();
		int curPlaceFallback = first.placeFallback();
		long curStartS = 0L;
		long minTimeS = 0L;

		List<Stay> keptStays = new ArrayList<>(n);
		List<TripRow> keptTrips = new ArrayList<>();
		int droppedCount = dayIn.droppedActivities();
		int movedLaterCount = 0;
		boolean dayEndsAway = false;

		if (n > 1) {
			VehicleRule vehicleRule = new VehicleRule();
			boolean inRound = false;
			for (int i = 1; i < n; i++) {
				ActivityRow next = acts.get(i);
				GLonLat oll = curPoint;
				GLonLat dll = new GLonLat(next.lon(), next.lat(), gcode);
				EPurpose purpose = EPurpose.getType(next.purpose());
				if (purpose == null) {
					throw new IllegalArgumentException("Invalid purpose code: " + next.purpose());
				}

				if (DayClock.sameFormattedPoint(oll, dll)) {
					if (curPurpose == next.purpose()) {
						continue;
					}
					long startS = Math.max(minTimeS, Math.max(0L, next.transitionS()));
					boolean isHomeStay = DayClock.isTripHomeStay(next.purpose(), next.placeKind());
					if (!isHomeStay && startS > DayClock.DAY_END_S) {
						droppedCount++;
						failureCounts.add(gcode, "not_in_time", person.personId, person.carAccess == 1);
						continue;
					}
					if (startS > maxTimeS) {
						throw new IllegalStateException(
								"Stay time " + startS + " exceeds max.time " + maxTimeS
										+ " for person " + person.personId);
					}
					keptStays.add(new Stay(
							curPurpose, curPoint, curPlaceKind, curPlaceFallback, curStartS, startS));
					curPurpose = next.purpose();
					curPoint = dll;
					curPlaceKind = next.placeKind();
					curPlaceFallback = next.placeFallback();
					curStartS = startS;
					minTimeS = startS;
					if ("home".equals(next.placeKind())) {
						inRound = false;
						vehicleRule.leaveHome();
					}
					continue;
				}

				boolean isTripHome = DayClock.isTripHomeStay(next.purpose(), next.placeKind());
				if (minTimeS >= DayClock.DAY_END_S) {
					if (!isTripHome) {
						droppedCount++;
						failureCounts.add(gcode, "not_in_time", person.personId, person.carAccess == 1);
					} else if (!"home".equals(curPlaceKind)) {
						dayEndsAway = true;
					}
					continue;
				}

				double distance = DistanceUtils.distance(oll, dll);
				boolean leavesHome = "home".equals(curPlaceKind);
				boolean reachesHome = "home".equals(next.placeKind());
				boolean startsRound = !inRound || leavesHome;
				ModeOption fixedOpt = startsRound ? null : vehicleRule.fixed();
				ModeOption parkedOpt = startsRound ? null : vehicleRule.parkedAtStation();
				Node parkedStation = startsRound ? null : vehicleRule.parkedStation();
				Set<ModeOption> vehicleClosed = startsRound ? Collections.emptySet() : vehicleRule.closed();
				EPurpose tPurpose = purpose != EPurpose.HOME ? purpose : convertHomeModeStatic(laborToday);

				final int chosenMode;
				final String chosenCarRole;
				final int chosenFallback;
				final long travelTime;
				final List<LegSpec> legSpecs;
				Double chosenRouteM = null;
				ModeOption roundMainTook = null;
				ModeOption roundRailAccTook = null;
				Node roundRailStation = null;
				boolean noteTripHomeFallback = false;
				boolean noteRailNoNetworkRoute = false;
				boolean noteBusClosed = false;
				boolean noteRoadNoRoute = false;

				if (fixedOpt != null) {
					double effectiveDist = distance;
					if (roadRoutes != null) {
						Double routed = roadRoutes.routeDistanceM(
								oll.getLon(), oll.getLat(), dll.getLon(), dll.getLat(), roadSearchDistanceM);
						if (routed != null) {
							chosenRouteM = routed;
							effectiveDist = routed.doubleValue();
						} else {
							noteRoadNoRoute = true;
						}
					}
					long dur = DayClock.legDuration(
							oll, dll, (long) (effectiveDist / Speed.get(fixedOpt.transport(), prop)));
					chosenMode = fixedOpt.mainMode();
					chosenCarRole = fixedOpt.carRole();
					chosenFallback = 0;
					travelTime = dur;
					legSpecs = List.of(new LegSpec(chosenMode, chosenCarRole, oll, dll, dur));
				} else if (reachesHome && parkedOpt != null) {
					Node homeStation = parkedStation;
					Node station1 = nearestStation(station, oll.getLon(), oll.getLat(), MAX_SEARCH_STATAION_DISTANCE);
					boolean sameStation = station1 != null && station1.getNodeID().equals(homeStation.getNodeID());

					boolean accOnStation = false;
					double accDist = 0.0;
					List<Double> accAllowed = null;
					GLonLat st1 = null;
					GLonLat st2 = null;
					long dur2 = 0L;
					long dur3 = 0L;
					boolean parkedRailNoNetworkRoute = false;
					boolean railAvailable = station1 != null && !sameStation;
					if (railAvailable) {
						st1 = new GLonLat(station1.getLon(), station1.getLat(), gcode);
						st2 = new GLonLat(homeStation.getLon(), homeStation.getLat(), gcode);
						accOnStation = DayClock.sameFormattedPoint(oll, st1);
						final double railDist;
						if (railNetwork != null) {
							Double netDist = railNetwork.distance(station1, homeStation);
							if (netDist != null) {
								railDist = netDist.doubleValue();
							} else {
								railDist = DistanceUtils.distance(station1, homeStation);
								parkedRailNoNetworkRoute = true;
							}
						} else {
							railDist = DistanceUtils.distance(station1, homeStation);
						}
						dur2 = DayClock.legDuration(
								st1, st2, (long) (railDist / Speed.get(ModeOption.RAIL.transport(), prop)));
						boolean egrOnStation = DayClock.sameFormattedPoint(st2, dll);
						double egrDist = egrOnStation ? 0.0 : DistanceUtils.distance(homeStation, dll);
						dur3 = DayClock.legDuration(
								st2, dll, egrOnStation ? 0L : (long) (egrDist / Speed.get(parkedOpt.transport(), prop)));
						long minRailDur = (accOnStation ? 0L : 1L) + dur2 + dur3;
						long maxPossibleDepS = Math.max(minTimeS, Math.max(0L, next.transitionS() - minRailDur));
						if (maxPossibleDepS < limits.trainServiceStartS()) {
							railAvailable = false;
						} else if (!accOnStation) {
							accDist = DistanceUtils.distance(oll, station1);
							List<Double> accRaw = lookupModeShares(
									cityType, gender, tPurpose, age, accDist, gcode, failureCounts);
							Set<ModeOption> farClosed = VehicleRule.closedForEnd(
									VehicleRule.FAR_END_OPTIONS, Collections.emptySet());
							try {
								accAllowed = ModeMenu.allowed(
										accRaw, person, household, farClosed, limits, accDist, null);
							} catch (Roulette.NoWeight noFarAccess) {
								railAvailable = false;
							}
						}
					}

					ModeOption chosenAccOpt = null;
					long dur1 = 0L;
					if (railAvailable) {
						chosenAccOpt = accOnStation
								? ModeOption.WALK
								: modeAcs.getOption(Roulette.choice(accAllowed, stream.nextDouble()));
						dur1 = DayClock.legDuration(
								oll, st1, accOnStation ? 0L : (long) (accDist / Speed.get(chosenAccOpt.transport(), prop)));
						long candidateRailDur = dur1 + dur2 + dur3;
						long finalRailDepS = Math.max(minTimeS, Math.max(0L, next.transitionS() - candidateRailDur));
						if (finalRailDepS < limits.trainServiceStartS()) {
							railAvailable = false;
						}
					}

					if (railAvailable) {
						noteRailNoNetworkRoute = parkedRailNoNetworkRoute;
						chosenMode = ETransport.TRAIN.getId();
						chosenCarRole = null;
						chosenFallback = 0;
						travelTime = dur1 + dur2 + dur3;
						legSpecs = List.of(
								new LegSpec(chosenAccOpt.mainMode(), chosenAccOpt.carRole(), oll, st1, dur1),
								new LegSpec(ETransport.TRAIN.getId(), null, st1, st2, dur2),
								new LegSpec(parkedOpt.mainMode(), parkedOpt.carRole(), st2, dll, dur3));
					} else {
						TripRow fb = buildTripHomeFallback(
								keptStays, keptTrips, curPurpose, curPoint, curPlaceKind, curPlaceFallback,
								curStartS, next, dll, prop);
						long fbDur = fb.arrS() - fb.depS();
						noteTripHomeFallback = true;
						chosenMode = fb.mode();
						chosenCarRole = fb.carRole();
						chosenFallback = 1;
						travelTime = fbDur;
						legSpecs = List.of(new LegSpec(fb.mode(), fb.carRole(), oll, dll, fbDur));
					}
				} else {
					Node station1 = nearestStation(station, oll.getLon(), oll.getLat(), MAX_SEARCH_STATAION_DISTANCE);
					Node station2 = nearestStation(station, dll.getLon(), dll.getLat(), MAX_SEARCH_STATAION_DISTANCE);
					List<Double> mainRawShares = lookupModeShares(
							cityType, gender, tPurpose, age, distance, gcode, failureCounts);
					Set<ModeOption> mainClosed = EnumSet.noneOf(ModeOption.class);
					mainClosed.addAll(vehicleClosed);

					GLonLat busStop1 = null;
					GLonLat busStop2 = null;
					if (busStops != null) {
						GLonLat rawStop1 = busStops.nearest(oll, maxBusStopSearchDistance);
						GLonLat rawStop2 = busStops.nearest(dll, maxBusStopSearchDistance);
						boolean busReachable = rawStop1 != null
								&& rawStop2 != null
								&& !DayClock.sameFormattedPoint(rawStop1, rawStop2)
								&& DistanceUtils.distance(oll, rawStop1) <= limits.maxWalkDistanceM()
								&& DistanceUtils.distance(rawStop2, dll) <= limits.maxWalkDistanceM();
						if (busReachable) {
							busStop1 = new GLonLat(rawStop1.getLon(), rawStop1.getLat(), gcode);
							busStop2 = new GLonLat(rawStop2.getLon(), rawStop2.getLat(), gcode);
						} else {
							mainClosed.add(ModeOption.BUS);
							noteBusClosed = true;
						}
					}

					boolean stationsDiffer = station1 != null
							&& station2 != null
							&& !station1.getNodeID().equals(station2.getNodeID());
					GLonLat st1 = null;
					GLonLat st2 = null;
					boolean accOnStation = false;
					boolean egrOnStation = false;
					long dur2 = 0L;
					Long railDepHint = null;
					boolean regularRailNoNetworkRoute = false;
					if (!stationsDiffer) {
						mainClosed.add(ModeOption.RAIL);
					} else {
						st1 = new GLonLat(station1.getLon(), station1.getLat(), gcode);
						st2 = new GLonLat(station2.getLon(), station2.getLat(), gcode);
						accOnStation = DayClock.sameFormattedPoint(oll, st1);
						egrOnStation = DayClock.sameFormattedPoint(st2, dll);
						final double railDist;
						if (railNetwork != null) {
							Double netDist = railNetwork.distance(station1, station2);
							if (netDist != null) {
								railDist = netDist.doubleValue();
							} else {
								railDist = DistanceUtils.distance(station1, station2);
								regularRailNoNetworkRoute = true;
							}
						} else {
							railDist = DistanceUtils.distance(station1, station2);
						}
						dur2 = DayClock.legDuration(
								st1, st2, (long) (railDist / Speed.get(ModeOption.RAIL.transport(), prop)));
						long minRailDur = (accOnStation ? 0L : 1L) + dur2 + (egrOnStation ? 0L : 1L);
						railDepHint = Long.valueOf(
								Math.max(minTimeS, Math.max(0L, next.transitionS() - minRailDur)));
					}

					ModeOption nextOption = null;
					ModeOption chosenAccOpt = null;
					ModeOption chosenEgrOpt = null;
					long dur1 = 0L;
					long dur3 = 0L;
					boolean emptyMenu = false;

					try {
						List<Double> mainAllowed = ModeMenu.allowed(
								mainRawShares, person, household, mainClosed, limits, distance, railDepHint);
						nextOption = modeAcs.getOption(Roulette.choice(mainAllowed, stream.nextDouble()));
					} catch (Roulette.NoWeight noMainOption) {
						emptyMenu = true;
					}

					if (!emptyMenu && nextOption == ModeOption.RAIL) {
						Set<ModeOption> accEndOptions = leavesHome
								? VehicleRule.HOME_END_OPTIONS
								: VehicleRule.FAR_END_OPTIONS;
						Set<ModeOption> egrEndOptions = reachesHome
								? VehicleRule.HOME_END_OPTIONS
								: VehicleRule.FAR_END_OPTIONS;
						Set<ModeOption> accClosed = VehicleRule.closedForEnd(accEndOptions, vehicleClosed);
						Set<ModeOption> egrClosed = VehicleRule.closedForEnd(egrEndOptions, vehicleClosed);

						double accDist = accOnStation ? 0.0 : DistanceUtils.distance(oll, station1);
						double egrDist = egrOnStation ? 0.0 : DistanceUtils.distance(station2, dll);
						List<Double> accRaw = accOnStation
								? null
								: lookupModeShares(cityType, gender, tPurpose, age, accDist, gcode, failureCounts);
						List<Double> egrRaw = egrOnStation
								? null
								: lookupModeShares(cityType, gender, tPurpose, age, egrDist, gcode, failureCounts);
						try {
							List<Double> accAllowed = accOnStation
									? null
									: ModeMenu.allowed(accRaw, person, household, accClosed, limits, accDist, null);
							List<Double> egrAllowed = egrOnStation
									? null
									: ModeMenu.allowed(egrRaw, person, household, egrClosed, limits, egrDist, null);

							chosenAccOpt = accOnStation
									? ModeOption.WALK
									: modeAcs.getOption(Roulette.choice(accAllowed, stream.nextDouble()));
							dur1 = DayClock.legDuration(
									oll, st1, accOnStation
											? 0L
											: (long) (accDist / Speed.get(chosenAccOpt.transport(), prop)));

							chosenEgrOpt = egrOnStation
									? ModeOption.WALK
									: modeAcs.getOption(Roulette.choice(egrAllowed, stream.nextDouble()));
							dur3 = DayClock.legDuration(
									st2, dll, egrOnStation
											? 0L
											: (long) (egrDist / Speed.get(chosenEgrOpt.transport(), prop)));

							long candidateRailDur = dur1 + dur2 + dur3;
							long finalRailDepS = Math.max(
									minTimeS, Math.max(0L, next.transitionS() - candidateRailDur));
							if (finalRailDepS < limits.trainServiceStartS()) {
								throw new Roulette.NoWeight("Rail final departure before train.service.start");
							}
						} catch (Roulette.NoWeight railUnavailable) {
							mainClosed.add(ModeOption.RAIL);
							try {
								List<Double> fallbackMainAllowed = ModeMenu.allowed(
										mainRawShares, person, household, mainClosed, limits, distance, null);
								nextOption = modeAcs.getOption(
										Roulette.choice(fallbackMainAllowed, stream.nextDouble()));
							} catch (Roulette.NoWeight noRemainingOption) {
								emptyMenu = true;
							}
						}
					}

					if (emptyMenu) {
						if (!reachesHome) {
							droppedCount++;
							failureCounts.add(gcode, "no_usable_mode", person.personId, person.carAccess == 1);
							continue;
						}
						TripRow fb = buildTripHomeFallback(
								keptStays, keptTrips, curPurpose, curPoint, curPlaceKind, curPlaceFallback,
								curStartS, next, dll, prop);
						long fbDur = fb.arrS() - fb.depS();
						noteTripHomeFallback = true;
						chosenMode = fb.mode();
						chosenCarRole = fb.carRole();
						chosenFallback = 1;
						travelTime = fbDur;
						legSpecs = List.of(new LegSpec(fb.mode(), fb.carRole(), oll, dll, fbDur));
					} else if (nextOption == ModeOption.BUS && busStops != null) {
						roundMainTook = nextOption;
						boolean walk1OnStop = DayClock.sameFormattedPoint(oll, busStop1);
						boolean walk2OnStop = DayClock.sameFormattedPoint(busStop2, dll);
						long durWalk1 = DayClock.legDuration(
								oll, busStop1,
								walk1OnStop ? 0L : (long) (DistanceUtils.distance(oll, busStop1)
										/ Speed.get(ETransport.WALK, prop)));
						long durBus = DayClock.legDuration(
								busStop1, busStop2,
								(long) (DistanceUtils.distance(busStop1, busStop2)
										/ Speed.get(ETransport.BUS, prop)));
						long durWalk2 = DayClock.legDuration(
								busStop2, dll,
								walk2OnStop ? 0L : (long) (DistanceUtils.distance(busStop2, dll)
										/ Speed.get(ETransport.WALK, prop)));
						chosenMode = ETransport.BUS.getId();
						chosenCarRole = null;
						chosenFallback = 0;
						travelTime = durWalk1 + durBus + durWalk2;
						legSpecs = List.of(
								new LegSpec(ETransport.WALK.getId(), null, oll, busStop1, durWalk1),
								new LegSpec(ETransport.BUS.getId(), null, busStop1, busStop2, durBus),
								new LegSpec(ETransport.WALK.getId(), null, busStop2, dll, durWalk2));
					} else if (nextOption != ModeOption.RAIL) {
						roundMainTook = nextOption;
						double effectiveDist = distance;
						boolean isRoadMode = nextOption != ModeOption.BUS;
						if (roadRoutes != null && isRoadMode) {
							Double routed = roadRoutes.routeDistanceM(
									oll.getLon(), oll.getLat(), dll.getLon(), dll.getLat(), roadSearchDistanceM);
							if (routed != null) {
								chosenRouteM = routed;
								effectiveDist = routed.doubleValue();
							} else {
								noteRoadNoRoute = true;
							}
						}
						long dur = DayClock.legDuration(
								oll, dll, (long) (effectiveDist / Speed.get(nextOption.transport(), prop)));
						chosenMode = nextOption.mainMode();
						chosenCarRole = nextOption.carRole();
						chosenFallback = 0;
						travelTime = dur;
						legSpecs = List.of(new LegSpec(chosenMode, chosenCarRole, oll, dll, dur));
					} else {
						noteRailNoNetworkRoute = regularRailNoNetworkRoute;
						if (leavesHome) {
							roundRailAccTook = chosenAccOpt;
							roundRailStation = station1;
						} else {
							roundMainTook = ModeOption.RAIL;
						}
						chosenMode = ETransport.TRAIN.getId();
						chosenCarRole = null;
						chosenFallback = 0;
						travelTime = dur1 + dur2 + dur3;
						legSpecs = List.of(
								new LegSpec(chosenAccOpt.mainMode(), chosenAccOpt.carRole(), oll, st1, dur1),
								new LegSpec(ETransport.TRAIN.getId(), null, st1, st2, dur2),
								new LegSpec(chosenEgrOpt.mainMode(), chosenEgrOpt.carRole(), st2, dll, dur3));
					}
				}

				long plannedDep = next.transitionS() - travelTime;
				long depS = Math.max(minTimeS, Math.max(0L, plannedDep));
				long arrS = depS + travelTime;

				if (!isTripHome) {
					if (depS >= DayClock.DAY_END_S || arrS > DayClock.DAY_END_S) {
						droppedCount++;
						failureCounts.add(gcode, "not_in_time", person.personId, person.carAccess == 1);
						continue;
					}
				} else {
					if (depS >= DayClock.DAY_END_S) {
						if (!"home".equals(curPlaceKind)) {
							dayEndsAway = true;
						}
						continue;
					}
					if (arrS > maxTimeS) {
						throw new IllegalStateException(
								"Trip arrival " + arrS + " exceeds max.time " + maxTimeS
										+ " for person " + person.personId);
					}
				}

				if (depS > plannedDep) {
					movedLaterCount++;
				}
				if (noteTripHomeFallback) {
					failureCounts.note(gcode, "trip_home_fallback", 1L);
				}
				if (noteRailNoNetworkRoute) {
					failureCounts.note(gcode, "rail_no_network_route", 1L);
				}
				if (noteBusClosed) {
					failureCounts.note(gcode, "bus_closed", 1L);
				}
				if (noteRoadNoRoute) {
					failureCounts.note(gcode, "road_no_route", 1L);
				}
				if (startsRound) {
					vehicleRule.leaveHome();
					inRound = true;
					if (roundRailAccTook != null) {
						vehicleRule.tookRailFromHome(roundRailAccTook, roundRailStation);
					} else if (roundMainTook != null) {
						vehicleRule.took(roundMainTook);
					}
				}
				if (reachesHome) {
					inRound = false;
				}

				List<LegRow> stampedLegs = new ArrayList<>(legSpecs.size());
				long cursor = depS;
				for (int k = 0; k < legSpecs.size(); k++) {
					LegSpec spec = legSpecs.get(k);
					long nextCursor = (k == legSpecs.size() - 1) ? arrS : (cursor + spec.durS);
					stampedLegs.add(new LegRow(
							spec.mode, spec.carRole, spec.from, spec.to, cursor, nextCursor));
					cursor = nextCursor;
				}

				keptStays.add(new Stay(
						curPurpose, curPoint, curPlaceKind, curPlaceFallback, curStartS, depS));
				int fromSeq = keptStays.size();
				int toSeq = fromSeq + 1;
				keptTrips.add(new TripRow(
						fromSeq, toSeq, depS, arrS, chosenMode, chosenCarRole,
						distance, chosenRouteM, chosenFallback, stampedLegs));

				curPurpose = next.purpose();
				curPoint = dll;
				curPlaceKind = next.placeKind();
				curPlaceFallback = next.placeFallback();
				curStartS = arrS;
				minTimeS = arrS;
			}
		}

		long lastEndS = Math.max(curStartS, DayClock.DAY_END_S);
		keptStays.add(new Stay(
				curPurpose, curPoint, curPlaceKind, curPlaceFallback, curStartS, lastEndS));

		if (movedLaterCount > 0) {
			failureCounts.note(gcode, "moved_later", movedLaterCount);
		}
		if (dayEndsAway) {
			failureCounts.note(gcode, "day_ends_away", 1L);
		}

		PersonDay day = new PersonDay(
				person.personId,
				dayIn.laborToday(),
				droppedCount,
				keptStays,
				keptTrips);
		DayClock.settle(day, maxTimeS);
		return day;
	}

	private static int resolveNumThreads(Properties prop) {
		String sys = System.getProperty("numThreads");
		if (sys != null && !sys.trim().isEmpty()) {
			int parsed = Integer.parseInt(sys.trim());
			if (parsed < 1) {
				throw new IllegalArgumentException("numThreads must be >= 1, got " + sys);
			}
			return parsed;
		}
		if (prop != null) {
			String cfg = prop.getProperty("numThreads");
			if (cfg != null && !cfg.trim().isEmpty()) {
				int parsed = Integer.parseInt(cfg.trim());
				if (parsed < 1) {
					throw new IllegalArgumentException("numThreads must be >= 1, got " + cfg);
				}
				return parsed;
			}
		}
		return Math.max(1, Runtime.getRuntime().availableProcessors());
	}

	private static String extractActivitiesGcode(Path activitiesFile) {
		String name = activitiesFile.getFileName().toString();
		return name.substring("activities_".length(), name.length() - ".csv".length());
	}

	private static List<Path> validateTargetActivitiesFiles(RunFolder run, long runNumber, int prefFilter) {
		List<Path> all = run.listActivitiesFiles(runNumber);
		if (all.isEmpty()) {
			throw new IllegalStateException(
					"No activity hand-off files found for run.number=" + runNumber + " in " + run.dir());
		}
		List<Path> target = new ArrayList<>();
		for (Path p : all) {
			String gcode = extractActivitiesGcode(p);
			int pref = Integer.parseInt(gcode.substring(0, 2));
			if (prefFilter <= 0 || pref == prefFilter) {
				target.add(p);
			}
		}
		if (target.isEmpty()) {
			throw new IllegalStateException(
					"No activity hand-off files found for prefecture " + prefFilter
							+ " (run.number=" + runNumber + ") in " + run.dir());
		}
		return target;
	}

	private static Path resolveInputDir(Properties prop) {
		String rawInputDir = prop.getProperty("inputDir");
		if (rawInputDir != null && !rawInputDir.trim().isEmpty()) {
			return Paths.get(PathResolver.resolve(rawInputDir.trim()));
		}
		String rawRoot = prop.getProperty("root");
		if (rawRoot != null && !rawRoot.trim().isEmpty()) {
			return Paths.get(PathResolver.resolve(rawRoot.trim())).resolve("processing");
		}
		throw new IllegalStateException("inputDir is not set");
	}

	static Path resolveBusStopDir(Properties prop, Path inputDir) {
		String raw = prop.getProperty("busStopDir");
		if (raw != null && !raw.trim().isEmpty()) {
			return Paths.get(PathResolver.resolve(raw.trim()));
		}
		Path underInput = inputDir.resolve("bus_stop");
		if (Files.isDirectory(underInput)) {
			return underInput;
		}
		Path parent = inputDir.getParent();
		if (parent != null && Files.isDirectory(parent.resolve("bus_stop"))) {
			return parent.resolve("bus_stop");
		}
		return underInput;
	}

	static Path resolveNetworkDir(Properties prop, Path inputDir) {
		String raw = prop.getProperty("networkDir");
		if (raw != null && !raw.trim().isEmpty()) {
			return Paths.get(PathResolver.resolve(raw.trim()));
		}
		Path underInput = inputDir.resolve("network");
		if (Files.isDirectory(underInput)) {
			return underInput;
		}
		Path parent = inputDir.getParent();
		if (parent != null && Files.isDirectory(parent.resolve("network"))) {
			return parent.resolve("network");
		}
		return underInput;
	}

	private static List<String> targetPrefectures(List<Path> targetFiles) {
		Set<String> prefs = new LinkedHashSet<>();
		for (Path p : targetFiles) {
			String gcode = extractActivitiesGcode(p);
			prefs.add(gcode.substring(0, 2));
		}
		List<String> sorted = new ArrayList<>(prefs);
		Collections.sort(sorted);
		return sorted;
	}

	private static PlainRunResult runFullPlain(RunFolder run, Properties prop, long runNumber, int prefFilter) {
		Objects.requireNonNull(run, "run");
		Objects.requireNonNull(prop, "prop");
		if (runNumber < 0L) {
			throw new IllegalArgumentException("run.number must be >= 0, got " + runNumber);
		}
		Speed.get(ETransport.BUS, prop);
		ModeMenu.resolveLimits(prop);
		DayClock.resolveMaxTimeS(prop);
		BusStops.resolveMaxSearchDistanceM(prop);
		boolean roadTimeEnabled = RoadRouteIndex.resolveRoadTimeEnabled(prop);
		RoadRouteIndex.resolveSearchDistanceM(prop);
		List<Path> targetFiles = validateTargetActivitiesFiles(run, runNumber, prefFilter);
		if (Files.exists(run.dir().resolve(".plain_" + runNumber + ".started"))) {
			run.claimPlain(runNumber);
		}

		Path inputDir = resolveInputDir(prop);
		Path busStopDir = resolveBusStopDir(prop, inputDir);
		Path networkDir = resolveNetworkDir(prop, inputDir);

		List<String> targetPrefs = targetPrefectures(targetFiles);
		BusStops busStops = BusStops.load(busStopDir, targetPrefs);
		RailNetwork railNetwork = RailNetwork.load(networkDir.resolve("railnetwork.tsv"));
		RoadRouteIndex roadRoutes = null;
		if (roadTimeEnabled) {
			Set<String> roadPrefs = new LinkedHashSet<>();
			for (String pref : targetPrefs) {
				roadPrefs.addAll(RoadNetworks.neighbours(pref, prop));
			}
			roadRoutes = RoadRouteIndex.of(RoadNetworks.load(networkDir, new ArrayList<>(roadPrefs)));
		}

		Country country = new Country();
		DataAccessor.loadCityData(inputDir.resolve("city_boundary.csv").toString(), country);
		Network station = DataAccessor.loadLocationData(inputDir.resolve("base_station.csv").toString());
		country.setStation(station);
		ModeAccessor modeAccessor = new ModeAccessor(inputDir.resolve("act_transport.csv").toString());
		TripGenerator generator = new TripGenerator(
				country, modeAccessor, prop, busStops, railNetwork, roadRoutes);
		return generatePlain(run, prop, runNumber, country, modeAccessor, prefFilter, generator);
	}

	public static PlainRunResult generatePlain(RunFolder run, Properties prop, long runNumber) {
		return runFullPlain(run, prop, runNumber, -1);
	}

	public static PlainRunResult generatePlain(
			RunFolder run,
			Properties prop,
			long runNumber,
			Country japan,
			ModeAccessor modeAcs,
			int prefFilter) {
		Objects.requireNonNull(run, "run");
		Objects.requireNonNull(prop, "prop");
		Objects.requireNonNull(japan, "japan");
		Objects.requireNonNull(modeAcs, "modeAcs");
		Speed.get(ETransport.BUS, prop);
		ModeMenu.resolveLimits(prop);
		DayClock.resolveMaxTimeS(prop);
		return generatePlain(
				run, prop, runNumber, japan, modeAcs, prefFilter,
				new TripGenerator(japan, modeAcs, prop));
	}

	public static PlainRunResult generatePlain(
			RunFolder run,
			Properties prop,
			long runNumber,
			Country japan,
			ModeAccessor modeAcs,
			int prefFilter,
			TripGenerator generator) {
		Objects.requireNonNull(run, "run");
		Objects.requireNonNull(prop, "prop");
		Objects.requireNonNull(japan, "japan");
		Objects.requireNonNull(modeAcs, "modeAcs");
		Objects.requireNonNull(generator, "generator");
		if (runNumber < 0L) {
			throw new IllegalArgumentException("run.number must be >= 0, got " + runNumber);
		}
		Speed.get(ETransport.BUS, prop);
		ModeMenu.resolveLimits(prop);
		DayClock.resolveMaxTimeS(prop);

		List<Path> targetFiles = validateTargetActivitiesFiles(run, runNumber, prefFilter);
		run.claimPlain(runNumber);

		// Build JTS STRtree spatial index once on the calling thread before parallel queries.
		if (japan.getStation() != null) {
			japan.getStation().queryNode(0.0, 0.0, 0.0, 0.0);
		}

		int numThreads = resolveNumThreads(prop);
		Path tablesDir = run.plainTablesDir(runNumber);
		FailureCounts failureCounts = new FailureCounts();
		Map<String, CityTripSummary> citySummaries = new TreeMap<>();
		long overallLargestTime = 0L;
		boolean hasAnyTime = false;

		ExecutorService pool = Executors.newFixedThreadPool(numThreads);
		try {
			for (Path actFile : targetFiles) {
				String gcode = extractActivitiesGcode(actFile);
				failureCounts.ensureCity(gcode);

				City city = japan.getCity(gcode);
				if (city == null && gcode.startsWith("0")) {
					city = japan.getCity(gcode.substring(1));
				}
				if (city == null) {
					throw new IllegalStateException("City not found in city_boundary.csv: " + gcode);
				}
				EPTCity cityType = city.getPTType();

				List<PersonDayInput> handoffDays = ActivityHandoffAccessor.read(
						actFile, run.daysInFile(runNumber, gcode));
				Map<String, HouseholdRow> householdsById =
						PersonsTableAccessor.readHouseholds(run.householdsFile(gcode));
				List<PersonRow> personRows = PersonsTableAccessor.readPersons(run.personsFile(gcode));
				Map<Long, PersonRow> personsById = new LinkedHashMap<>(personRows.size() * 2);
				for (PersonRow pr : personRows) {
					if (!householdsById.containsKey(pr.householdId)) {
						throw new IllegalStateException(
								"Household " + pr.householdId + " of person " + pr.personId
										+ " missing from households_" + gcode + ".csv");
					}
					personsById.put(pr.personId, pr);
				}
				if (personsById.size() != handoffDays.size()) {
					throw new IllegalStateException("Person count mismatch in " + gcode
							+ ": persons=" + personsById.size() + ", activities=" + handoffDays.size());
				}
				for (PersonDayInput d : handoffDays) {
					if (!personsById.containsKey(d.personId())) {
						throw new IllegalStateException(
								"Person " + d.personId() + " in handoff missing from persons_" + gcode + ".csv");
					}
				}

				long cityLargestTime;
				long homeAllDay = 0L;
				long endingAway = 0L;
				Map<Integer, Long> tripsByMode = new TreeMap<>();
				Map<Integer, Long> legsByMode = new TreeMap<>();

				try (TablesWriter writer = new TablesWriter(tablesDir, gcode)) {
					int listSize = handoffDays.size();
					int taskNum = Math.max(1, numThreads * 10);
					int stepSize = Math.max(1, listSize / taskNum + (listSize % taskNum != 0 ? 1 : 0));
					List<Callable<List<PersonDay>>> tasks = new ArrayList<>();
					for (int i = 0; i < listSize; i += stepSize) {
						int end = Math.min(listSize, i + stepSize);
						List<PersonDayInput> slice = handoffDays.subList(i, end);
						tasks.add(() -> {
							List<PersonDay> built = new ArrayList<>(slice.size());
							for (PersonDayInput d : slice) {
								PersonRow pr = personsById.get(d.personId());
								HouseholdRow hh = householdsById.get(pr.householdId);
								PersonDay pd = generator.buildPlainPersonDay(
										d, pr, hh, gcode, cityType, runNumber, failureCounts);
								writer.add(pd);
								built.add(pd);
							}
							return built;
						});
					}

					List<Future<List<PersonDay>>> futures = pool.invokeAll(tasks);
					for (Future<List<PersonDay>> f : futures) {
						for (PersonDay pd : f.get()) {
							if (pd.trips().isEmpty()) {
								homeAllDay++;
							}
							if (DayType.of(pd.stays()) == -1) {
								endingAway++;
							}
							for (TripRow t : pd.trips()) {
								tripsByMode.merge(t.mode(), 1L, Long::sum);
								for (LegRow l : t.legs()) {
									legsByMode.merge(l.mode(), 1L, Long::sum);
								}
							}
						}
					}
					cityLargestTime = writer.largestTimeValue();
					writer.commit();
				}

				citySummaries.put(gcode, new CityTripSummary(
						homeAllDay, endingAway, tripsByMode, legsByMode, cityLargestTime));
				if (!hasAnyTime || cityLargestTime > overallLargestTime) {
					overallLargestTime = cityLargestTime;
					hasAnyTime = true;
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new RuntimeException("Plain trip generation interrupted", e);
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof RuntimeException) {
				throw (RuntimeException) cause;
			}
			throw new RuntimeException("Plain trip generation task failed", cause);
		} finally {
			pool.shutdown();
		}

		PlainRunResult result = new PlainRunResult(
				runNumber, citySummaries, failureCounts, hasAnyTime ? overallLargestTime : 0L);
		writeTripCountsJson(run.plainTripCountsFile(runNumber), result);
		return result;
	}

	private static void writeTripCountsJson(Path path, PlainRunResult result) {
		long totalHomeAllDay = 0L;
		long totalEndingAway = 0L;
		Map<Integer, Long> totalTripsByMode = new TreeMap<>();
		Map<Integer, Long> totalLegsByMode = new TreeMap<>();

		for (CityTripSummary cs : result.cities().values()) {
			totalHomeAllDay += cs.personsHomeAllDay();
			totalEndingAway += cs.personsEndingAwayFromHome();
			for (Map.Entry<Integer, Long> e : cs.tripsByMode().entrySet()) {
				totalTripsByMode.merge(e.getKey(), e.getValue(), Long::sum);
			}
			for (Map.Entry<Integer, Long> e : cs.legsByMode().entrySet()) {
				totalLegsByMode.merge(e.getKey(), e.getValue(), Long::sum);
			}
		}

		String failureCountsJson = result.failureCounts().toJson().trim();
		String indentedCounts = failureCountsJson.replace("\n", "\n  ");

		StringBuilder sb = new StringBuilder(1024);
		sb.append("{\n");
		sb.append("  \"cities\": {");
		int cityIdx = 0;
		for (Map.Entry<String, CityTripSummary> entry : result.cities().entrySet()) {
			if (cityIdx++ > 0) {
				sb.append(',');
			}
			String gcode = entry.getKey();
			CityTripSummary cs = entry.getValue();
			sb.append("\n    \"").append(gcode).append("\": {\n");
			sb.append("      \"largest_time_s\": ").append(cs.largestTimeS()).append(",\n");
			sb.append("      \"legs_by_mode\": ");
			appendModeMap(sb, cs.legsByMode(), "      ");
			sb.append(",\n");
			sb.append("      \"persons_ending_away_from_home\": ").append(cs.personsEndingAwayFromHome()).append(",\n");
			sb.append("      \"persons_home_all_day\": ").append(cs.personsHomeAllDay()).append(",\n");
			sb.append("      \"trips_by_mode\": ");
			appendModeMap(sb, cs.tripsByMode(), "      ");
			sb.append("\n    }");
		}
		if (!result.cities().isEmpty()) {
			sb.append("\n  ");
		}
		sb.append("},\n");
		sb.append("  \"counts\": ").append(indentedCounts).append(",\n");
		sb.append("  \"largest_time_s\": ").append(result.largestTimeS()).append(",\n");
		sb.append("  \"legs_by_mode\": ");
		appendModeMap(sb, totalLegsByMode, "  ");
		sb.append(",\n");
		sb.append("  \"persons_ending_away_from_home\": ").append(totalEndingAway).append(",\n");
		sb.append("  \"persons_home_all_day\": ").append(totalHomeAllDay).append(",\n");
		sb.append("  \"trips_by_mode\": ");
		appendModeMap(sb, totalTripsByMode, "  ");
		sb.append("\n}\n");

		try {
			Path parent = path.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Files.writeString(
					path,
					sb.toString(),
					StandardCharsets.UTF_8,
					StandardOpenOption.CREATE_NEW,
					StandardOpenOption.WRITE);
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to write " + path, e);
		}
	}

	private static void appendModeMap(StringBuilder sb, Map<Integer, Long> map, String baseIndent) {
		sb.append('{');
		int idx = 0;
		for (Map.Entry<Integer, Long> e : map.entrySet()) {
			if (idx++ > 0) {
				sb.append(',');
			}
			sb.append('\n').append(baseIndent).append("  \"")
					.append(String.format(Locale.ROOT, "%d", e.getKey()))
					.append("\": ").append(e.getValue());
		}
		if (!map.isEmpty()) {
			sb.append('\n').append(baseIndent);
		}
		sb.append('}');
	}

	static PlainRunResult runFromProperties(Properties prop, int prefFilter) {
		RunFolder run = RunFolder.open(prop);
		String rawRunNum = prop.getProperty("run.number");
		if (rawRunNum == null || rawRunNum.trim().isEmpty()) {
			throw new IllegalStateException("run.number is not set");
		}
		long runNumber;
		try {
			runNumber = Long.parseLong(rawRunNum.trim());
		} catch (NumberFormatException e) {
			throw new IllegalStateException("run.number must be an integer: " + rawRunNum, e);
		}
		if (runNumber < 0L) {
			throw new IllegalStateException("run.number must be >= 0: " + runNumber);
		}
		return runFullPlain(run, prop, runNumber, prefFilter);
	}

	public static void main(String[] args) throws IOException {
		long starttime = System.currentTimeMillis();
		int prefFilter = (args != null && args.length >= 1) ? Integer.parseInt(args[0]) : -1;
		if (args != null && args.length > 1) {
			System.err.println("TripGenerator: ignoring extra command-line argument(s) "
					+ Arrays.toString(Arrays.copyOfRange(args, 1, args.length))
					+ "; the V3.3 plain step takes every person of the hand-off. "
					+ "The 12-column trip output is reproducible from tag v3.2-last-12col (commit da4116d).");
		}
		Properties prop = ConfigLoader.load(TripGenerator.class, prefFilter);
		PlainRunResult result = runFromProperties(prop, prefFilter);
		long elapsed = System.currentTimeMillis() - starttime;
		System.out.println("TripGenerator: wrote plain tables v1 across "
				+ result.cities().size() + " municipalities (run.number=" + result.runNumber()
				+ ") in " + elapsed + " ms");
	}
}
