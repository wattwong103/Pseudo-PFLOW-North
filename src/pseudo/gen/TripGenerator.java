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
import pseudo.core.DayType;
import pseudo.core.Draw;
import pseudo.core.FailureCounts;
import pseudo.core.LegRow;
import pseudo.core.ModeMenu;
import pseudo.core.ModeOption;
import pseudo.core.PersonDay;
import pseudo.core.PointFormat;
import pseudo.core.RunFolder;
import pseudo.core.Stay;
import pseudo.core.Stream;
import pseudo.core.Streams;
import pseudo.core.TablesWriter;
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
	private final int drivingAge;


	public TripGenerator(Country japan, ModeAccessor modeAcs) {
		this(japan, modeAcs, null);
	}

	public TripGenerator(Country japan, ModeAccessor modeAcs, Properties prop) {
		super();
		this.japan = japan;
		this.modeAcs = modeAcs;
		this.prop = prop;
		this.MAX_WALK_DISTANCE = prop != null
				? Double.parseDouble(prop.getProperty("max.walk.distance", "3000")) : 3000;
		this.MAX_SEARCH_STATAION_DISTANCE = prop != null
				? Double.parseDouble(prop.getProperty("max.station.search.distance", "5000")) : 5000;
		this.drivingAge = ModeMenu.resolveDrivingAge(prop);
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

	private static boolean sameFormattedPoint(double lon1, double lat1, double lon2, double lat2) {
		return PointFormat.lonLat(lon1).equals(PointFormat.lonLat(lon2))
				&& PointFormat.lonLat(lat1).equals(PointFormat.lonLat(lat2));
	}

	private ModeOption pickMenuOrEmptyWalk(
			List<Double> rawShares,
			PersonRow person,
			HouseholdRow household,
			Set<ModeOption> closed,
			Stream stream,
			String gcode,
			FailureCounts failureCounts) {
		final List<Double> allowed;
		try {
			allowed = ModeMenu.allowed(rawShares, person, household, closed, drivingAge);
		} catch (Roulette.NoWeight empty) {
			failureCounts.note(gcode, "menu_empty_walk", 1L);
			return ModeOption.WALK;
		}
		return modeAcs.getOption(Roulette.choice(allowed, stream.nextDouble()));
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
		long[] stayStart = new long[n];
		long[] stayEnd = new long[n];
		stayStart[0] = 0L;

		List<TripRow> trips = new ArrayList<>();
		if (n <= 1) {
			stayEnd[0] = 86400L;
		} else {
			VehicleRule vehicleRule = new VehicleRule();
			boolean inRound = false;
			for (int i = 1; i < n; i++) {
				ActivityRow pre = acts.get(i - 1);
				ActivityRow next = acts.get(i);
				GLonLat oll = new GLonLat(pre.lon(), pre.lat(), gcode);
				GLonLat dll = new GLonLat(next.lon(), next.lat(), gcode);
				EPurpose purpose = EPurpose.getType(next.purpose());
				if (purpose == null) {
					throw new IllegalArgumentException("Invalid purpose code: " + next.purpose());
				}

				double distance = DistanceUtils.distance(oll, dll);
				if (distance > 0.0) {
					boolean leavesHome = "home".equals(pre.placeKind());
					boolean reachesHome = "home".equals(next.placeKind());
					boolean startsRound = !inRound || leavesHome;
					if (startsRound) {
						vehicleRule.leaveHome();
						inRound = true;
					}
					EPurpose tPurpose = purpose != EPurpose.HOME ? purpose : convertHomeModeStatic(laborToday);

					if (vehicleRule.fixed() != null) {
						ModeOption fixedOpt = vehicleRule.fixed();
						long travelTime = (long) (distance / Speed.get(fixedOpt.transport(), prop));
						long depTime = next.transitionS() - travelTime;
						long arrTime = depTime + travelTime;
						LegRow leg = new LegRow(
								fixedOpt.mainMode(), fixedOpt.carRole(), oll, dll, depTime, arrTime);
						trips.add(new TripRow(
								i, i + 1, depTime, arrTime,
								fixedOpt.mainMode(), fixedOpt.carRole(),
								distance, null, 0, List.of(leg)));
						stayEnd[i - 1] = depTime;
						stayStart[i] = arrTime;
					} else if (reachesHome && vehicleRule.parkedAtStation() != null) {
						ModeOption parkedOpt = vehicleRule.parkedAtStation();
						Node homeStation = vehicleRule.parkedStation();
						Node station1 = nearestStation(station, oll.getLon(), oll.getLat(), MAX_SEARCH_STATAION_DISTANCE);
						boolean sameStation = station1 != null && station1.getNodeID().equals(homeStation.getNodeID());

						boolean accOnStation = false;
						double accDist = 0.0;
						List<Double> accAllowed = null;
						boolean railAvailable = station1 != null && !sameStation;
						if (railAvailable) {
							accOnStation = sameFormattedPoint(
									oll.getLon(), oll.getLat(), station1.getLon(), station1.getLat());
							if (!accOnStation) {
								accDist = DistanceUtils.distance(oll, station1);
								List<Double> accRaw = lookupModeShares(
										cityType, gender, tPurpose, age, accDist, gcode, failureCounts);
								Set<ModeOption> farClosed = VehicleRule.closedForEnd(
										VehicleRule.FAR_END_OPTIONS, Collections.emptySet());
								try {
									accAllowed = ModeMenu.allowed(accRaw, person, household, farClosed, drivingAge);
								} catch (Roulette.NoWeight noFarAccess) {
									railAvailable = false;
								}
							}
						}

						if (railAvailable) {
							ModeOption accOpt = accOnStation
									? ModeOption.WALK
									: modeAcs.getOption(Roulette.choice(accAllowed, stream.nextDouble()));
							long time1 = accOnStation ? 0L : (long) (accDist / Speed.get(accOpt.transport(), prop));

							double railDist = DistanceUtils.distance(station1, homeStation);
							long time2 = time1 + (long) (railDist / Speed.get(ModeOption.RAIL.transport(), prop));

							boolean egrOnStation = sameFormattedPoint(
									homeStation.getLon(), homeStation.getLat(), dll.getLon(), dll.getLat());
							double egrDist = egrOnStation ? 0.0 : DistanceUtils.distance(homeStation, dll);
							long travelTime = time2 + (egrOnStation
									? 0L
									: (long) (egrDist / Speed.get(parkedOpt.transport(), prop)));

							long depTime = next.transitionS() - travelTime;
							long arrTime = depTime + travelTime;
							GLonLat st1 = new GLonLat(station1.getLon(), station1.getLat(), gcode);
							GLonLat st2 = new GLonLat(homeStation.getLon(), homeStation.getLat(), gcode);
							LegRow l1 = new LegRow(
									accOpt.mainMode(), accOpt.carRole(), oll, st1, depTime, depTime + time1);
							LegRow l2 = new LegRow(
									ETransport.TRAIN.getId(), null, st1, st2, depTime + time1, depTime + time2);
							LegRow l3 = new LegRow(
									parkedOpt.mainMode(), parkedOpt.carRole(), st2, dll, depTime + time2, arrTime);
							trips.add(new TripRow(
									i, i + 1, depTime, arrTime, ETransport.TRAIN.getId(), null, distance, null, 0,
									List.of(l1, l2, l3)));
							stayEnd[i - 1] = depTime;
							stayStart[i] = arrTime;
						} else {
							failureCounts.note(gcode, "parked_vehicle_no_rail", 1L);
							if (sameStation) {
								failureCounts.note(gcode, "parked_vehicle_no_rail_same_station", 1L);
							}
							long travelTime = (long) (distance / Speed.get(ModeOption.RAIL.transport(), prop));
							long depTime = next.transitionS() - travelTime;
							long arrTime = depTime + travelTime;
							LegRow leg = new LegRow(ETransport.TRAIN.getId(), null, oll, dll, depTime, arrTime);
							trips.add(new TripRow(
									i, i + 1, depTime, arrTime, ETransport.TRAIN.getId(), null, distance, null, 1,
									List.of(leg)));
							stayEnd[i - 1] = depTime;
							stayStart[i] = arrTime;
						}
					} else {
						Node station1 = nearestStation(station, oll.getLon(), oll.getLat(), MAX_SEARCH_STATAION_DISTANCE);
						Node station2 = nearestStation(station, dll.getLon(), dll.getLat(), MAX_SEARCH_STATAION_DISTANCE);
						List<Double> mainRawShares = lookupModeShares(
								cityType, gender, tPurpose, age, distance, gcode, failureCounts);
						Set<ModeOption> mainClosed = EnumSet.noneOf(ModeOption.class);
						mainClosed.addAll(vehicleRule.closed());
						if (station1 == null || station2 == null || station1.getNodeID().equals(station2.getNodeID())) {
							mainClosed.add(ModeOption.RAIL);
						}
						ModeOption nextOption = pickMenuOrEmptyWalk(
								mainRawShares, person, household, mainClosed, stream, gcode, failureCounts);

						boolean accOnStation = false;
						boolean egrOnStation = false;
						List<Double> accAllowed = null;
						List<Double> egrAllowed = null;
						double accDist = 0.0;
						double egrDist = 0.0;
						if (nextOption == ModeOption.RAIL) {
							Set<ModeOption> accEndOptions = leavesHome
									? VehicleRule.HOME_END_OPTIONS
									: VehicleRule.FAR_END_OPTIONS;
							Set<ModeOption> egrEndOptions = reachesHome
									? VehicleRule.HOME_END_OPTIONS
									: VehicleRule.FAR_END_OPTIONS;
							Set<ModeOption> accClosed = VehicleRule.closedForEnd(accEndOptions, vehicleRule.closed());
							Set<ModeOption> egrClosed = VehicleRule.closedForEnd(egrEndOptions, vehicleRule.closed());

							accOnStation = sameFormattedPoint(
									oll.getLon(), oll.getLat(), station1.getLon(), station1.getLat());
							egrOnStation = sameFormattedPoint(
									station2.getLon(), station2.getLat(), dll.getLon(), dll.getLat());
							if (!accOnStation) {
								accDist = DistanceUtils.distance(oll, station1);
							}
							if (!egrOnStation) {
								egrDist = DistanceUtils.distance(station2, dll);
							}
							List<Double> accRaw = accOnStation
									? null
									: lookupModeShares(cityType, gender, tPurpose, age, accDist, gcode, failureCounts);
							List<Double> egrRaw = egrOnStation
									? null
									: lookupModeShares(cityType, gender, tPurpose, age, egrDist, gcode, failureCounts);
							try {
								if (!accOnStation) {
									accAllowed = ModeMenu.allowed(accRaw, person, household, accClosed, drivingAge);
								}
								if (!egrOnStation) {
									egrAllowed = ModeMenu.allowed(egrRaw, person, household, egrClosed, drivingAge);
								}
							} catch (Roulette.NoWeight noStationLeg) {
								mainClosed.add(ModeOption.RAIL);
								nextOption = pickMenuOrEmptyWalk(
										mainRawShares, person, household, mainClosed, stream, gcode, failureCounts);
							}
						}

						if (nextOption != ModeOption.RAIL) {
							if (startsRound) {
								vehicleRule.took(nextOption);
							}
							long travelTime = (long) (distance / Speed.get(nextOption.transport(), prop));
							long depTime = next.transitionS() - travelTime;
							long arrTime = depTime + travelTime;
							LegRow leg = new LegRow(
									nextOption.mainMode(), nextOption.carRole(), oll, dll, depTime, arrTime);
							trips.add(new TripRow(
									i, i + 1, depTime, arrTime,
									nextOption.mainMode(), nextOption.carRole(),
									distance, null, 0, List.of(leg)));
							stayEnd[i - 1] = depTime;
							stayStart[i] = arrTime;
						} else {
							ModeOption accOpt = accOnStation
									? ModeOption.WALK
									: modeAcs.getOption(Roulette.choice(accAllowed, stream.nextDouble()));
							if (startsRound) {
								if (leavesHome) {
									vehicleRule.tookRailFromHome(accOpt, station1);
								} else {
									vehicleRule.took(ModeOption.RAIL);
								}
							}
							long time1 = accOnStation ? 0L : (long) (accDist / Speed.get(accOpt.transport(), prop));

							double railDist = DistanceUtils.distance(station1, station2);
							long time2 = time1 + (long) (railDist / Speed.get(ModeOption.RAIL.transport(), prop));

							ModeOption egrOpt = egrOnStation
									? ModeOption.WALK
									: modeAcs.getOption(Roulette.choice(egrAllowed, stream.nextDouble()));
							long travelTime = time2 + (egrOnStation
									? 0L
									: (long) (egrDist / Speed.get(egrOpt.transport(), prop)));

							long depTime = next.transitionS() - travelTime;
							long arrTime = depTime + travelTime;
							GLonLat st1 = new GLonLat(station1.getLon(), station1.getLat(), gcode);
							GLonLat st2 = new GLonLat(station2.getLon(), station2.getLat(), gcode);
							LegRow l1 = new LegRow(
									accOpt.mainMode(), accOpt.carRole(), oll, st1, depTime, depTime + time1);
							LegRow l2 = new LegRow(
									ETransport.TRAIN.getId(), null, st1, st2, depTime + time1, depTime + time2);
							LegRow l3 = new LegRow(
									egrOpt.mainMode(), egrOpt.carRole(), st2, dll, depTime + time2, arrTime);
							trips.add(new TripRow(
									i, i + 1, depTime, arrTime, ETransport.TRAIN.getId(), null, distance, null, 0,
									List.of(l1, l2, l3)));
							stayEnd[i - 1] = depTime;
							stayStart[i] = arrTime;
						}
					}
				} else {
					stayEnd[i - 1] = next.transitionS();
					stayStart[i] = next.transitionS();
				}
			}
			stayEnd[n - 1] = Math.max(stayStart[n - 1], 86400L);
		}

		List<Stay> stays = new ArrayList<>(n);
		for (int i = 0; i < n; i++) {
			ActivityRow a = acts.get(i);
			stays.add(new Stay(
					a.purpose(),
					new GLonLat(a.lon(), a.lat(), gcode),
					a.placeKind(),
					a.placeFallback(),
					stayStart[i],
					stayEnd[i]));
		}

		PersonDay day = new PersonDay(
				person.personId,
				dayIn.laborToday(),
				dayIn.droppedActivities(),
				stays,
				trips);
		return day.normalise();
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

	public static PlainRunResult generatePlain(RunFolder run, Properties prop, long runNumber) {
		Objects.requireNonNull(run, "run");
		Objects.requireNonNull(prop, "prop");
		if (runNumber < 0L) {
			throw new IllegalArgumentException("run.number must be >= 0, got " + runNumber);
		}
		Speed.get(ETransport.BUS, prop);
		ModeMenu.resolveDrivingAge(prop);
		validateTargetActivitiesFiles(run, runNumber, -1);
		if (Files.exists(run.dir().resolve(".plain_" + runNumber + ".started"))) {
			run.claimPlain(runNumber);
		}
		Path inputDir = resolveInputDir(prop);
		Country country = new Country();
		DataAccessor.loadCityData(inputDir.resolve("city_boundary.csv").toString(), country);
		Network station = DataAccessor.loadLocationData(inputDir.resolve("base_station.csv").toString());
		country.setStation(station);
		ModeAccessor modeAccessor = new ModeAccessor(inputDir.resolve("act_transport.csv").toString());
		return generatePlain(run, prop, runNumber, country, modeAccessor, -1);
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
		return generatePlain(
				run, prop, runNumber, japan, modeAcs, prefFilter,
				new TripGenerator(japan, modeAcs, prop));
	}

	static PlainRunResult generatePlain(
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
		ModeMenu.resolveDrivingAge(prop);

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
		Speed.get(ETransport.BUS, prop);
		ModeMenu.resolveDrivingAge(prop);
		validateTargetActivitiesFiles(run, runNumber, prefFilter);
		if (Files.exists(run.dir().resolve(".plain_" + runNumber + ".started"))) {
			run.claimPlain(runNumber);
		}

		Path inputDir = resolveInputDir(prop);
		Country country = new Country();
		DataAccessor.loadCityData(inputDir.resolve("city_boundary.csv").toString(), country);
		Network station = DataAccessor.loadLocationData(inputDir.resolve("base_station.csv").toString());
		country.setStation(station);
		ModeAccessor modeAccessor = new ModeAccessor(inputDir.resolve("act_transport.csv").toString());
		return generatePlain(run, prop, runNumber, country, modeAccessor, prefFilter);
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
