package pseudo.gen;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.concurrent.Callable;

import org.opengis.referencing.FactoryException;

import jp.ac.ut.csis.pflow.geom2.MeshUtils;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
import pseudo.acs.CensusODAccessor;
import pseudo.acs.DataAccessor;
import pseudo.acs.MNLParamAccessor;
import pseudo.acs.MkChainAccessor;
import pseudo.acs.PersonAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.acs.SchoolRefAccessor;
import pseudo.core.FailureCounts;
import pseudo.core.PointFormat;
import pseudo.core.Stream;
import pseudo.gen.ActivityGenerator.GeneratedActivity;
import pseudo.gen.ActivityGenerator.PersonDayPlan;
import pseudo.pre.AnchorChooser;
import pseudo.res.Activity;
import pseudo.res.CensusOD;
import pseudo.res.City;
import pseudo.res.EGender;
import pseudo.res.ELabor;
import pseudo.res.EMarkov;
import pseudo.res.EPurpose;
import pseudo.res.ETransition;
import pseudo.res.Facility;
import pseudo.res.GMesh;
import pseudo.res.HouseHold;
import pseudo.res.Country;
import pseudo.res.GLonLat;
import pseudo.res.Person;
import utils.ConfigLoader;
import utils.Roulette;

public class StudentActivityGenerator extends AbstractActivityGenerator {

	private CensusODAccessor odAcs;
	private SchoolRefAccessor schRefAcs;
	private final double SCHOOL_MAX_DISTANCE;
	private final Map<ELabor, Map<String, List<String>>> schoolCitiesByLaborAndCoord;
	private final Map<String, List<String>> meshCityIds;

	public StudentActivityGenerator(Country japan,
				   Map<EMarkov,Map<EGender,MkChainAccessor>> mrkAcsMap,
				   MNLParamAccessor mnlAcs,
				   CensusODAccessor odAcs,
				   SchoolRefAccessor schRefAcs) {
		this(japan, mrkAcsMap, mnlAcs, odAcs, schRefAcs, null);
	}

	public StudentActivityGenerator(Country japan,
				   Map<EMarkov,Map<EGender,MkChainAccessor>> mrkAcsMap,
				   MNLParamAccessor mnlAcs,
				   CensusODAccessor odAcs,
				   SchoolRefAccessor schRefAcs,
				   Properties prop) {
		super(japan, mnlAcs, mrkAcsMap, prop);
		this.odAcs = odAcs;
		this.schRefAcs = schRefAcs;
		this.SCHOOL_MAX_DISTANCE = prop != null
				? Double.parseDouble(prop.getProperty("school.max.distance", "5000")) : 5000;
		this.schoolCitiesByLaborAndCoord = indexSchoolsByLaborAndCoord(japan);
		this.meshCityIds = indexMeshCityIds(japan);
	}

	private static Map<ELabor, Map<String, List<String>>> indexSchoolsByLaborAndCoord(Country japan) {
		if (japan == null) {
			return Collections.emptyMap();
		}
		List<City> sortedCities = new ArrayList<>();
		for (Node n : japan.getCities()) {
			if (n instanceof City) {
				sortedCities.add((City) n);
			}
		}
		sortedCities.sort(Comparator.comparing(City::getId));
		ELabor[] schoolLabors = {
				ELabor.PRE_SCHOOL, ELabor.PRIMARY_SCHOOL, ELabor.SECONDARY_SCHOOL,
				ELabor.HIGH_SCHOOL, ELabor.JUNIOR_COLLEGE, ELabor.COLLEGE
		};
		Map<ELabor, Map<String, List<String>>> byLabor = new EnumMap<>(ELabor.class);
		for (ELabor labor : schoolLabors) {
			Map<String, List<String>> byCoord = new HashMap<>();
			for (City city : sortedCities) {
				List<Facility> schools = city.getSchools(labor);
				if (schools == null) {
					continue;
				}
				for (Facility s : schools) {
					String key = PointFormat.lonLat(s.getLon()) + "," + PointFormat.lonLat(s.getLat());
					List<String> gcodes = byCoord.computeIfAbsent(key, k -> new ArrayList<>());
					if (!gcodes.contains(city.getId())) {
						gcodes.add(city.getId());
					}
				}
			}
			byLabor.put(labor, byCoord);
		}
		return byLabor;
	}

	private static Map<String, List<String>> indexMeshCityIds(Country japan) {
		if (japan == null) {
			return Collections.emptyMap();
		}
		List<City> sortedCities = new ArrayList<>();
		for (Node n : japan.getCities()) {
			if (n instanceof City) {
				sortedCities.add((City) n);
			}
		}
		sortedCities.sort(Comparator.comparing(City::getId));
		Map<String, List<String>> index = new HashMap<>();
		for (City city : sortedCities) {
			for (GMesh mesh : city.getMeshes()) {
				index.computeIfAbsent(mesh.getId(), k -> new ArrayList<>()).add(city.getId());
			}
		}
		return index;
	}

	private String resolveSchoolAnchorGcode(PersonRow pr, ELabor labor, EGender gender) {
		if ((labor == ELabor.PRIMARY_SCHOOL || labor == ELabor.SECONDARY_SCHOOL) && schRefAcs != null) {
			GLonLat ref = schRefAcs.getId(labor, pr.householdId);
			if (ref != null
					&& sameFormattedPoint(pr.anchorLon, pr.anchorLat, ref.getLon(), ref.getLat())
					&& japan != null
					&& japan.getCity(ref.getGcode()) != null) {
				return ref.getGcode();
			}
		}
		String coordKey = PointFormat.lonLat(pr.anchorLon) + "," + PointFormat.lonLat(pr.anchorLat);
		Map<String, List<String>> byCoord = schoolCitiesByLaborAndCoord.get(labor);
		List<String> candidates = (byCoord != null) ? byCoord.get(coordKey) : null;
		if (candidates != null && !candidates.isEmpty()) {
			if (candidates.size() == 1) {
				return candidates.get(0);
			}
			if (labor == ELabor.PRE_SCHOOL
					|| labor == ELabor.PRIMARY_SCHOOL
					|| labor == ELabor.SECONDARY_SCHOOL) {
				if (candidates.contains(pr.gcode)) {
					return pr.gcode;
				}
			} else if (odAcs != null && gender != null) {
				CensusOD od = odAcs.get(CensusODAccessor.EType.STUDENT, pr.gcode);
				if (od != null) {
					Set<String> dests = od.getDestinationNames(gender);
					if (dests != null) {
						for (String g : candidates) {
							if (dests.contains(g)) {
								return g;
							}
						}
					}
				}
			}
			return candidates.get(0);
		}
		String mcode = MeshUtils.createMesh(3, pr.anchorLon, pr.anchorLat).getCode();
		List<String> meshOwners = meshCityIds.get(mcode);
		if (meshOwners != null && !meshOwners.isEmpty()) {
			if (meshOwners.contains(pr.gcode)) {
				return pr.gcode;
			}
			return meshOwners.get(0);
		}
		return pr.gcode;
	}
	
	private static EMarkov typeMarkovFor(ELabor labor) {
		switch (labor) {
		case PRE_SCHOOL:
		case PRIMARY_SCHOOL:
		case SECONDARY_SCHOOL:
			return EMarkov.STUDENT1;
		case HIGH_SCHOOL:
		case JUNIOR_COLLEGE:
		case COLLEGE:
		default:
			return EMarkov.STUDENT2;
		}
	}

	private static ETransition filterFreeTransition(ETransition transition) {
		if (transition != ETransition.STAY
				&& transition != ETransition.HOME
				&& transition != ETransition.SHOPPING
				&& transition != ETransition.EATING
				&& transition != ETransition.HOSPITAL
				&& transition != ETransition.FREE) {
			return ETransition.FREE;
		}
		return transition;
	}

	@Override
	protected PersonDayPlan generateV33PersonDay(
			V33PersonInput in, Stream s, FailureCounts counts) {
		PersonRow pr = in.person();
		HouseholdRow hh = in.household();
		String gcode = pr.gcode;
		boolean carAccess = pr.carAccessBool();
		GLonLat home = new GLonLat(hh.homeLon, hh.homeLat, gcode);
		EGender gender = EGender.getType(pr.gender);
		ELabor labor = ELabor.getType(in.laborToday());
		EMarkov type = typeMarkovFor(labor);
		MkChainAccessor mkAcs = mrkAcsMap.get(type).get(EGender.MALE);

		List<GeneratedActivity> acts = new ArrayList<>();
		acts.add(new GeneratedActivity(
				1, 0L, EPurpose.HOME.getId(), home.getLon(), home.getLat(), "home", 0));

		EPurpose prePurpose = EPurpose.HOME;
		GLonLat curloc = home;
		int dropped = 0;

		for (int i = 3 * 3600; i < 24 * 3600; i += timeInterval) {
			List<Double> probs = mkAcs.getProbs(i, prePurpose);
			int choice = Roulette.choiceOrFirst(probs, s.nextDouble());
			ETransition transition = mkAcs.getTransition(choice);
			if (transition == ETransition.STAY) {
				continue;
			}

			ChosenDestination dest;
			EPurpose purpose;
			if (transition == ETransition.HOME) {
				purpose = EPurpose.HOME;
				dest = new ChosenDestination(home, "home", 0);
			} else if (transition == ETransition.SCHOOL) {
				purpose = EPurpose.SCHOOL;
				if ("school".equals(pr.anchorType) && pr.anchorLon != null && pr.anchorLat != null) {
					if (sameFormattedPoint(pr.anchorLon, pr.anchorLat, hh.homeLon, hh.homeLat)) {
						dest = new ChosenDestination(
								new GLonLat(pr.anchorLon, pr.anchorLat, gcode), "home", 0);
					} else {
						String anchorGcode = resolveSchoolAnchorGcode(pr, labor, gender);
						dest = new ChosenDestination(
								new GLonLat(pr.anchorLon, pr.anchorLat, anchorGcode), "school", 0);
					}
				} else {
					dropped++;
					counts.add(gcode, "no_anchor", pr.personId, carAccess);
					counts.note(gcode, "dropped_activities", 1L);
					continue;
				}
			} else {
				transition = filterFreeTransition(transition);
				purpose = transition.getPurpose();
				try {
					dest = chooseFreeDestinationDetailed(
							curloc, transition, true, gender, labor, s::nextDouble);
				} catch (Roulette.NoWeight e) {
					dropped++;
					counts.add(gcode, "zero_weights", pr.personId, carAccess);
					counts.note(gcode, "dropped_activities", 1L);
					continue;
				}
				if (dest == null) {
					dropped++;
					counts.add(gcode, "no_destination", pr.personId, carAccess);
					counts.note(gcode, "dropped_activities", 1L);
					continue;
				}
			}

			if (dest.placeFallback() == 1) {
				counts.note(gcode, "place_fallback", 1L);
			}
			int transitionS = i + s.nextInt(timeInterval);
			curloc = dest.point();
			acts.add(new GeneratedActivity(
					acts.size() + 1,
					transitionS,
					purpose.getId(),
					curloc.getLon(),
					curloc.getLat(),
					dest.placeKind(),
					dest.placeFallback()));
			prePurpose = purpose;
		}

		return new PersonDayPlan(pr.personId, in.laborToday(), dropped, acts);
	}

	private class ActivityTask implements Callable<Integer> {
		private int id;
		private List<HouseHold> households;
		private Map<Integer, Integer> mapMotif;
		private int error;
		private int total;

		public ActivityTask(int id, List<HouseHold> households,
				Map<Integer, Integer> mapMotif){
			this.id = id;
			this.households = households;
			this.mapMotif = mapMotif;
			this.total = error = 0;
		}	
		
		
		private EMarkov getTypeMarkov(ELabor labor) {
			return typeMarkovFor(labor);
		}
		
		private List<String> choiceCityWithSchools(ELabor labor, Set<String> names){
			return AnchorChooser.citiesWithSchools(japan, labor, names);
		}
		
		private ETransition freeTransitionFilter(ETransition transition) {
			return filterFreeTransition(transition);
		}
		
		private GLonLat choiceSchool(GLonLat gloc, Person person, Stream s) {
			ELabor labor = person.getLabor();
			if (labor == ELabor.PRIMARY_SCHOOL) {
				HouseHold household = person.getParent();
				return household.getPrimarySchool();
			} else if (labor == ELabor.SECONDARY_SCHOOL) {
				HouseHold household = person.getParent();
				return household.getSecondarySchool();
			}
			return AnchorChooser.choiceStudentDrawnSchool(
					japan, odAcs, gloc, person.getGender(), labor, s::nextDouble).point();
		}
			
		private int createActivity(HouseHold household, Person person, Stream s) {
			GLonLat home = new GLonLat(household.getHome(), household.getGcode());
			EGender fixedGender = EGender.MALE;	// Fixed value
			EGender gender = person.getGender();

			// Markov Accessor
			ELabor labor = person.getLabor();
			EMarkov type = getTypeMarkov(labor);
			MkChainAccessor mkAcs = mrkAcsMap.get(type).get(fixedGender);
			
			// first activity
			EPurpose prePurpose = EPurpose.HOME;
			Activity homeAct = new Activity(home, 0, 24*3600, EPurpose.HOME);
			person.addAcitivity(homeAct);
			
			// second... activity
			GLonLat curloc = home;
			Activity preAct = homeAct;
			for (int i = 3*3600; i < 3600*24; i += timeInterval) {
				List<Double> probs = mkAcs.getProbs(i, prePurpose);

				double randomValue = s.nextDouble();
				int choice = Roulette.choiceOrFirst(probs, randomValue);
				ETransition transition = mkAcs.getTransition(choice);
				
				if (transition != ETransition.STAY) {
					EPurpose purpose;
					GLonLat nextLoc;
					try {
						if (transition == ETransition.HOME) {
							purpose = EPurpose.HOME;
							nextLoc = home;
						}else if (transition == ETransition.SCHOOL) {
							purpose = EPurpose.SCHOOL;
							nextLoc = person.hasOffice() ? person.getOffice() : choiceSchool(curloc, person, s); 
							person.setOffice(nextLoc);
						}else {
							transition = freeTransitionFilter(transition);
							purpose = transition.getPurpose();
							nextLoc = choiceFreeDestination(curloc, transition, true, gender, person.getLabor(), s::nextDouble);
						}
					} catch (Roulette.NoWeight e) {
						nextLoc = null;
						purpose = null;
					}
					
					if (nextLoc == null) {
						continue;
					}
					
					int transitionS = i + s.nextInt(timeInterval);
					curloc = nextLoc;
					preAct = StudentActivityGenerator.createActivity(preAct, curloc, transitionS, 3600*24, purpose);
					person.getActivities().add(preAct);
					
					prePurpose = purpose;
				}
			}
			finalizeActivityDurations(person.getActivities(), 24 * 3600);
			return 0;
		}
		
		private void process(HouseHold household) {
			for (Person person : household.getListPersons()) {
				Stream s = activityStream(person.getId());
				int res = createActivity(household, person, s);
				if (res == 0) {
					int motif = setMotif(person);
					synchronized(mapMotif) {
						int vol = mapMotif.containsKey(motif) ? mapMotif.get(motif) : 0;
						mapMotif.put(motif, vol + 1);
					}
				}else {
					this.error++;
				}
				this.total++;
			}
		}

		private void assignSchool(HouseHold household) {
			String householdid = household.getId();
			ELabor[] types = {ELabor.PRIMARY_SCHOOL, ELabor.SECONDARY_SCHOOL};
			GLonLat home = household.getHome();
			String gcode = household.getGcode();
			City city = japan.getCity(gcode);
			for (ELabor labor : types) {
				GLonLat school = schRefAcs.getId(labor, householdid);
				if (school != null) {
					household.setSchool(labor, school);
				}else {
					List<Facility> facs = city.getSchools(labor);
					if (facs != null) {
						Network network = new Network();
						for (Facility f : facs) {
							network.addNode(new Node(String.valueOf(f.getId()), f.getLon(), f.getLat()));
						}
						Node node = routing.getNearestNode(network, home.getLon(), home.getLat(), SCHOOL_MAX_DISTANCE);
						if (node != null) {
							school = new GLonLat(node.getLon(), node.getLat(), gcode);
							household.setSchool(labor, school);
						}
					}
				}
			}
		}
		
		@Override
		public Integer call() throws Exception {
			try {
				for (HouseHold household : households) {
					if (household.getListPersons().size() > 0) {
						assignSchool(household);
						process(household);		
					}
				}
			} catch (Throwable t) {
				System.err.println("[Student task " + id + "] failed: " + t);
				t.printStackTrace();
				if (t instanceof Exception) throw (Exception) t;
				throw new RuntimeException(t);
			}
			System.out.println(String.format("[%d] error:%d total:%d",id, error, total));
			return 0;
		}
	}
		
	protected Callable<Integer> createTask(Map<Integer, Integer> mapMotif, int id, List<HouseHold> households){
		return new ActivityTask(id, households, mapMotif);
	}
	
	/** Restaurants and retail (Telepoint), the destinations of eating and shopping activities,
	 *  loaded as ActivityGenerator and the commuter and non-commuter mains load them. */
	static void loadShopData(String inputDir, Country country) throws FactoryException {
		String restaurantFile = String.format("%scity_restaurant.csv", inputDir);
		DataAccessor.loadRestaurantData(restaurantFile, country);

		String retailFile = String.format("%scity_retail.csv", inputDir);
		DataAccessor.loadRetailData(retailFile, country);
	}

	public static void main(String[] args) throws IOException, FactoryException {
		
		Country japan = new Country();
		
		System.out.println("start");

		String inputDir = null;
		String output = null;
		String root = null;

		int start = 1;
		int end = 47;
		if (args.length >= 1) {
			start = end = Integer.parseInt(args[0]);
		}

		Properties prop = ConfigLoader.load(start);

		root = prop.getProperty("root");
		output = prop.getProperty("outputDir", root);
		inputDir = prop.getProperty("inputDir");
		System.out.println("Root Directory: " + root);
		System.out.println("Input Directory: " + inputDir);
		
		// load data
		String stationFile = String.format("%sbase_station.csv", inputDir);
		Network station = DataAccessor.loadLocationData(stationFile);
		japan.setStation(station);
		
		String cityFile = String.format("%scity_boundary.csv", inputDir);
		DataAccessor.loadCityData(cityFile, japan);
		
		String censusFile = String.format("%scity_census_od.csv", inputDir);
		CensusODAccessor odAcs = new CensusODAccessor(censusFile, japan);
		
		String hospitalFile = String.format("%scity_hospital.csv", inputDir);
		DataAccessor.loadHospitalData(hospitalFile, japan);

		loadShopData(inputDir, japan);
				
		String preschoolFile = String.format("%scity_pre_school.csv", inputDir);
		DataAccessor.loadPreSchoolData(preschoolFile, japan);
		
		String schoolFile = String.format("%scity_school.csv", inputDir);
		DataAccessor.loadSchoolData(schoolFile, japan);
				
		String meshFile = String.format("%smesh_ecensus.csv", inputDir);
		DataAccessor.loadEconomicCensus(meshFile, japan);

		// load data after ecensus
		String tatemonFile = String.format("%scity_tatemono.csv", inputDir);
		DataAccessor.loadZenrinTatemono(tatemonFile, japan, 1);

		
		// load MNL parmaeters
		MNLParamAccessor mnlAcs = new MNLParamAccessor();
		String mnlFile1 = String.format("%s/mnl/student1_params.csv", inputDir);
		mnlAcs.add(mnlFile1, ELabor.PRE_SCHOOL);
		mnlAcs.add(mnlFile1, ELabor.PRIMARY_SCHOOL); 
		mnlAcs.add(mnlFile1, ELabor.SECONDARY_SCHOOL);
		
		String mnlFile2 = String.format("%s/mnl/student2_params.csv", inputDir);
		mnlAcs.add(mnlFile2, ELabor.HIGH_SCHOOL);
		mnlAcs.add(mnlFile2, ELabor.JUNIOR_COLLEGE);
		mnlAcs.add(mnlFile2, ELabor.COLLEGE);
								
		
		// prepare an accessor for school
		SchoolRefAccessor schAcs = new SchoolRefAccessor();
		
		int mfactor = 1;
		String prePref = "";
		
		// create activities

		String outputDir = String.format("%s/activity_student/", output);

		for (int i = start; i <= end; i++) {
			// create directory
			File prefDir = new File(outputDir, String.valueOf(i));
			System.out.println("Start prefecture:" + i + prefDir.mkdirs());
			File householdDir = new File(String.format("%s/agent/", root), String.valueOf(i));
			// String householdDir = String.format("%s/agent/", root);

			// load markov data
			String prefKey = "pref." + i;
			String prefRelPath = prop.getProperty(prefKey);
			if (prefRelPath == null) {
				System.err.println("Missing config key: " + prefKey + " -- skipping prefecture " + i);
				continue;
			}
			Map<EMarkov,Map<EGender,MkChainAccessor>> mrkMap = new HashMap<>();
			{
				String relativePath = prefRelPath;
				String maleFile = inputDir+ relativePath + "_trip_student1_prob.csv";
				Map<EGender, MkChainAccessor> map = new HashMap<>();
				map.put(EGender.MALE, new MkChainAccessor(maleFile));
				mrkMap.put(EMarkov.STUDENT1, map);
			}
			{
				String relativePath = prefRelPath;
				String maleFile = inputDir+ relativePath + "_trip_student2_prob.csv";
				Map<EGender, MkChainAccessor> map = new HashMap<>();
				map.put(EGender.MALE, new MkChainAccessor(maleFile));
				mrkMap.put(EMarkov.STUDENT2, map);
			}
			StudentActivityGenerator worker = new StudentActivityGenerator(japan, mrkMap, mnlAcs, odAcs, schAcs, prop);

			File[] houseFiles = householdDir.listFiles();
			if (houseFiles == null) {
				System.err.println("Household directory not found: " + householdDir.getAbsolutePath());
				continue;
			}
			Arrays.sort(houseFiles, Comparator.comparing(File::getName));
			for (File file : houseFiles) {
				if (file.getName().contains(".csv")) {
					String name = file.getName();
					String pref = name.substring(7, 9);

					//　load school data
					if (!prePref.equals(pref)) {
						schAcs.load(String.format("%sschool/primary_%s.csv", inputDir, pref), ELabor.PRIMARY_SCHOOL);
						schAcs.load(String.format("%sschool/secondary_%s.csv", inputDir, pref), ELabor.SECONDARY_SCHOOL);
					}

					if (file.getName().contains(".csv")) {

						// load household
						List<HouseHold> households = PersonAccessor.load(file.getAbsolutePath(), new ELabor[]{
								ELabor.PRE_SCHOOL,
								ELabor.PRIMARY_SCHOOL,
								ELabor.SECONDARY_SCHOOL,
								ELabor.HIGH_SCHOOL,
								ELabor.JUNIOR_COLLEGE, ELabor.COLLEGE}, mfactor);
						System.out.println(file.getName() + " " + households.size());
						worker.assign(households);
						String resultName = String.format("%s%s/%s", outputDir, i, file.getName());
						PersonAccessor.writeActivities(resultName, households);
					}
				}
			}
			System.out.println("end");
			long endtime = System.currentTimeMillis();
			System.out.println(worker.mapMotif);
		}
	}
}
