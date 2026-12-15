package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import pseudo.acs.ActivityHandoffAccessor;
import pseudo.acs.ActivityHandoffAccessor.ActivityRow;
import pseudo.acs.ActivityHandoffAccessor.PersonDayInput;
import pseudo.acs.DataAccessor;
import pseudo.acs.EducationAccessor;
import pseudo.acs.HolydayAccessor;
import pseudo.acs.LaborAccessor;
import pseudo.acs.ModeAccessor;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.core.RunFolder;
import pseudo.pre.PersonFactsGenerator;
import pseudo.pre.PopulationGenerator;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;

public class CarSplitTest {

	private static final String HEADER =
			"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n";

	private static final Path FIXTURE_ROOT = Paths.get("src", "test", "resources", "fixture_v33");
	private static final Path FIXTURE_CENSUS = FIXTURE_ROOT.resolve("census");
	private static final Path FIXTURE_PROC = FIXTURE_ROOT.resolve("processing");

	private static Properties props(Path runDir) {
		Properties p = new Properties();
		p.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		p.setProperty("run.number", "1");
		p.setProperty("numThreads", "1");
		p.setProperty("max.walk.distance", "3000");
		p.setProperty("max.bicycle.distance", "15000");
		p.setProperty("max.motorbike.distance", "30000");
		p.setProperty("max.station.search.distance", "5000");
		p.setProperty("max.busstop.search.distance", "500.0");
		p.setProperty("driving.age", "18");
		p.setProperty("motorbike.age", "16");
		p.setProperty("cycling.age", "6");
		p.setProperty("train.service.start", "18000");
		p.setProperty("speed.bus", "11.0");
		p.setProperty("max.time", "108000");
		p.setProperty("min.stay", "0");
		return p;
	}

	private static Path writeUniformModeTable(
			Path file,
			double walk, double bike, double driver, double passenger, double motorbike, double bus, double rail)
			throws IOException {
		double carTot = bus + driver + passenger + motorbike;
		StringBuilder sb = new StringBuilder(HEADER);
		for (int city : new int[]{1, 2}) {
			for (int gender : new int[]{1, 2}) {
				for (int age = 1; age <= 4; age++) {
					for (int dist = 2; dist <= 13; dist++) {
						for (int purp : new int[]{1, 2, 5}) {
							sb.append(String.format(
									"1,%d,%d,%d,%d,%d,0,0,0,0,0,0,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f\n",
									city, gender, age, dist, purp,
									rail, carTot, bus, driver, passenger, motorbike, bike, walk));
						}
					}
				}
			}
		}
		Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
		return file;
	}

	private static RunFolder runSinglePersonTwoTrips(
			Path tmp, String tag, ModeAccessor modes, int age, int labor, int carAccess, int carMembers,
			Network stations, double destLon)
			throws IOException {
		Path runDir = tmp.resolve(tag);
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties p = props(runDir);
		RunFolder rf = RunFolder.open(p);
		long pid = 13101000000101L;

		Country country = new Country();
		new City(country, "13101", EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		country.setStation(stations != null ? stations : new Network(true, false));

		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.7400000, 35.6800000, 16, Math.max(1, carMembers), carMembers)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", age, 1, (age / 5) * 5, "head", labor, carAccess, 0,
						"work", destLon, 35.6800000, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, labor, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(pid, 2, 32400L, 400, destLon, 35.6800000, "building", 0),
						new ActivityRow(pid, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.generatePlain(rf, p, 1L, country, modes, -1);
		return rf;
	}

	@Test
	public void a_bus_draw_gives_main_mode_5_and_one_bus_leg(@TempDir Path tmp) throws IOException {
		ModeAccessor modes = new ModeAccessor(
				writeUniformModeTable(tmp.resolve("bus.csv"), 0, 0, 0, 0, 0, 1.0, 0).toString());
		RunFolder rf = runSinglePersonTwoTrips(tmp, "run_bus", modes, 35, 21, 0, 0, null, 139.7550000);

		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String> legs = Files.readAllLines(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals(3, trips.size());
		assertEquals(3, legs.size());

		for (int i = 1; i <= 2; i++) {
			String[] t = trips.get(i).split(",", -1);
			assertEquals("5", t[6]);   // main mode 5 (bus)
			assertEquals("", t[7]);    // car_role empty
			assertEquals("1", t[11]);  // n_legs == 1

			String[] l = legs.get(i).split(",", -1);
			assertEquals("5", l[3]);   // leg mode 5 (bus)
			assertEquals("", l[4]);    // leg car_role empty
		}
	}

	@Test
	public void a_driver_draw_gives_mode_3_and_role_driver(@TempDir Path tmp) throws IOException {
		// Eligible driver (age 35, carAccess=1)
		ModeAccessor modes = new ModeAccessor(
				writeUniformModeTable(tmp.resolve("driver.csv"), 0, 0, 1.0, 0, 0, 0, 0).toString());
		RunFolder rf = runSinglePersonTwoTrips(tmp, "run_driver", modes, 35, 21, 1, 1, null, 139.7550000);

		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		for (int i = 1; i <= 2; i++) {
			String[] t = trips.get(i).split(",", -1);
			assertEquals("3", t[6]);
			assertEquals("driver", t[7]);
		}
	}

	@Test
	public void a_passenger_draw_gives_mode_3_and_role_passenger(@TempDir Path tmp) throws IOException {
		ModeAccessor modes = new ModeAccessor(
				writeUniformModeTable(tmp.resolve("passenger.csv"), 0, 0, 0, 1.0, 0, 0, 0).toString());
		RunFolder rf = runSinglePersonTwoTrips(tmp, "run_passenger", modes, 9, 12, 0, 1, null, 139.7550000);

		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		for (int i = 1; i <= 2; i++) {
			String[] t = trips.get(i).split(",", -1);
			assertEquals("3", t[6]);
			assertEquals("passenger", t[7]);
		}
	}

	@Test
	public void a_motorbike_draw_gives_mode_3_and_role_motorbike(@TempDir Path tmp) throws IOException {
		ModeAccessor modes = new ModeAccessor(
				writeUniformModeTable(tmp.resolve("motorbike.csv"), 0, 0, 0, 0, 1.0, 0, 0).toString());
		RunFolder rf = runSinglePersonTwoTrips(tmp, "run_motorbike", modes, 22, 21, 0, 0, null, 139.7550000);

		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		for (int i = 1; i <= 2; i++) {
			String[] t = trips.get(i).split(",", -1);
			assertEquals("3", t[6]);
			assertEquals("motorbike", t[7]);
		}
	}

	@Test
	public void the_leg_of_a_car_trip_has_the_trips_role(@TempDir Path tmp) throws IOException {
		String[] roles = {"driver", "passenger", "motorbike"};
		double[][] weights = {
			{0, 0, 1.0, 0, 0, 0, 0},
			{0, 0, 0, 1.0, 0, 0, 0},
			{0, 0, 0, 0, 1.0, 0, 0}
		};
		for (int r = 0; r < roles.length; r++) {
			double[] w = weights[r];
			ModeAccessor modes = new ModeAccessor(
					writeUniformModeTable(tmp.resolve("role_" + roles[r] + ".csv"),
							w[0], w[1], w[2], w[3], w[4], w[5], w[6]).toString());
			RunFolder rf = runSinglePersonTwoTrips(tmp, "run_leg_" + roles[r], modes, 35, 21, 1, 2, null, 139.7550000);
			List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
			List<String> legs = Files.readAllLines(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
			for (int i = 1; i <= 2; i++) {
				String[] t = trips.get(i).split(",", -1);
				String[] l = legs.get(i).split(",", -1);
				assertEquals("3", t[6]);
				assertEquals(roles[r], t[7]);
				assertEquals("3", l[3]);
				assertEquals(t[7], l[4]);
			}
		}
	}

	@Test
	public void a_car_leg_to_a_station_has_the_role_that_was_drawn(@TempDir Path tmp) throws IOException {
		// Short access (<200m, dist=2) -> passenger=1.0; medium egress (~300m, dist=3) -> motorbike=1.0;
		// longer main trip (~3.5km, dist>=8) -> rail=1.0
		Path csv = tmp.resolve("station_roles.csv");
		StringBuilder sb = new StringBuilder(HEADER);
		for (int dist = 2; dist <= 13; dist++) {
			for (int purp : new int[]{1, 2, 5}) {
				if (dist == 2) {
					sb.append("1,1,1,2,").append(dist).append(",").append(purp)
							.append(",0,0,0,0,0,0,0.0,1.0,0.0,0.0,1.0,0.0,0.0,0.0\n");
				} else if (dist == 3) {
					sb.append("1,1,1,2,").append(dist).append(",").append(purp)
							.append(",0,0,0,0,0,0,0.0,0.0,0.0,0.0,0.0,0.0,0.0,1.0\n");
				} else {
					sb.append("1,1,1,2,").append(dist).append(",").append(purp)
							.append(",0,0,0,0,0,0,1.0,0.0,0.0,0.0,0.0,0.0,0.0,0.0\n");
				}
			}
		}
		Files.writeString(csv, sb.toString(), StandardCharsets.UTF_8);
		ModeAccessor modes = new ModeAccessor(csv.toString());

		Network stations = new Network(true, false);
		// Home at 139.7400, 35.6800 -> ST_1 at 139.7410 (~90m, distCode 2 -> passenger on home side)
		// Dest at 139.7800, 35.6800 -> ST_2 at 139.7765 (~317m, distCode 3 -> walk on far side)
		stations.addNode(new Node("ST_1", 139.7410000, 35.6800000));
		stations.addNode(new Node("ST_2", 139.7765000, 35.6800000));

		RunFolder rf = runSinglePersonTwoTrips(tmp, "run_st_roles", modes, 35, 21, 0, 1, stations, 139.7800000);
		List<String> legs = Files.readAllLines(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals(7, legs.size()); // header + 3 outbound + 3 return

		String[] outAcc = legs.get(1).split(",", -1);
		String[] outRail = legs.get(2).split(",", -1);
		String[] outEgr = legs.get(3).split(",", -1);
		String[] retEgr = legs.get(6).split(",", -1);
		assertEquals("3", outAcc[3]);
		assertEquals("passenger", outAcc[4]);
		assertEquals("4", outRail[3]);
		assertEquals("", outRail[4]);
		assertEquals("1", outEgr[3]);
		assertEquals("", outEgr[4]);
		assertEquals("3", retEgr[3]);
		assertEquals("passenger", retEgr[4]);

		// Also verify motorbike role on the home-side station leg (paired on return)
		Path motoCsv = tmp.resolve("station_moto_roles.csv");
		String motoContent = sb.toString().replace(",0.0,1.0,0.0,0.0,1.0,0.0,0.0,0.0\n", ",0.0,1.0,0.0,0.0,0.0,1.0,0.0,0.0\n");
		Files.writeString(motoCsv, motoContent, StandardCharsets.UTF_8);
		RunFolder rfMoto = runSinglePersonTwoTrips(
				tmp, "run_st_moto", new ModeAccessor(motoCsv.toString()), 35, 21, 0, 0, stations, 139.7800000);
		List<String> motoLegs = Files.readAllLines(rfMoto.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		assertEquals("3", motoLegs.get(1).split(",", -1)[3]);
		assertEquals("motorbike", motoLegs.get(1).split(",", -1)[4]);
		assertEquals("3", motoLegs.get(6).split(",", -1)[3]);
		assertEquals("motorbike", motoLegs.get(6).split(",", -1)[4]);
	}

	@Test
	public void no_trip_has_mode_3_and_an_empty_role(@TempDir Path tmp) throws IOException, FactoryException {
		Path runDir = tmp.resolve("fixture_full_roles");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);

		Properties p = props(runDir);
		p.setProperty("v33.census.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		p.setProperty("legacy.stat.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		p.setProperty("inputDir", FIXTURE_PROC.toAbsolutePath().toString() + "/");
		p.setProperty("population.seed", "1");
		p.setProperty("sampling.fraction", "0.5");
		p.setProperty("car.13", "0.220");
		p.setProperty("bike.13", "0.194");
		p.setProperty("school.max.distance", "5000");
		p.setProperty("pref.13", "markov/fixture");
		p.setProperty("student1.includes.high_school.markov/fixture", "false");

		RunFolder rf = RunFolder.open(p);
		PopulationGenerator.generate(
				FIXTURE_CENSUS.resolve("kajiwara"), rf, 1L,
				new LaborAccessor(FIXTURE_CENSUS.resolve("pre_labor_rate.csv").toString()),
				new EducationAccessor(FIXTURE_CENSUS.resolve("pre_enrollment_rate.csv").toString()));
		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, p, 1L, 0.5, ref);
		ActivityGenerator.generate(
				rf, p, 1L,
				new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString()),
				ref, FIXTURE_PROC, -1);
		TripGenerator.generatePlain(rf, p, 1L);

		Set<String> validRoles = new HashSet<>(Arrays.asList("driver", "passenger", "motorbike"));
		int sawCarTrip = 0;
		int sawCarLeg = 0;
		for (String gcode : new String[]{"13101", "13102"}) {
			List<String> trips = Files.readAllLines(
					rf.plainTablesDir(1L).resolve("trips/13/trips_" + gcode + ".csv"));
			for (int i = 1; i < trips.size(); i++) {
				String[] t = trips.get(i).split(",", -1);
				if ("3".equals(t[6])) {
					sawCarTrip++;
					assertTrue(validRoles.contains(t[7]),
							"Mode 3 trip must have a valid car_role, got: " + trips.get(i));
				} else {
					assertEquals("", t[7], "Non-car trip must have empty car_role, got: " + trips.get(i));
				}
			}

			List<String> legs = Files.readAllLines(
					rf.plainTablesDir(1L).resolve("legs/13/legs_" + gcode + ".csv"));
			for (int i = 1; i < legs.size(); i++) {
				String[] l = legs.get(i).split(",", -1);
				if ("3".equals(l[3])) {
					sawCarLeg++;
					assertTrue(validRoles.contains(l[4]),
							"Mode 3 leg must have a valid car_role, got: " + legs.get(i));
				} else {
					assertEquals("", l[4], "Non-car leg must have empty car_role, got: " + legs.get(i));
				}
			}
		}
		assertTrue(sawCarTrip > 0 && sawCarLeg > 0, "Expected fixture_v33 to emit mode 3 trips and legs");
	}

	@Test
	public void bus_trip_time_is_positive(@TempDir Path tmp) throws IOException {
		ModeAccessor modes = new ModeAccessor(
				writeUniformModeTable(tmp.resolve("bus_time.csv"), 0, 0, 0, 0, 0, 1.0, 0).toString());
		// ~1.36 km move at 11.0 km/h (~3.0556 m/s) -> ~445 seconds > 0
		RunFolder rf = runSinglePersonTwoTrips(tmp, "run_bus_time", modes, 35, 21, 0, 0, null, 139.7550000);

		List<String> trips = Files.readAllLines(rf.plainTablesDir(1L).resolve("trips/13/trips_13101.csv"));
		List<String> legs = Files.readAllLines(rf.plainTablesDir(1L).resolve("legs/13/legs_13101.csv"));
		for (int i = 1; i <= 2; i++) {
			String[] t = trips.get(i).split(",", -1);
			long dep = Long.parseLong(t[4]);
			long arr = Long.parseLong(t[5]);
			double straightM = Double.parseDouble(t[8]);
			long expectedS = (long) (straightM / (11.0 * 1000.0 / 3600.0));
			assertTrue(arr - dep > 0L, "Bus trip travel time must be positive, got dep=" + dep + " arr=" + arr);
			assertEquals(expectedS, arr - dep);

			String[] l = legs.get(i).split(",", -1);
			long lDep = Long.parseLong(l[9]);
			long lArr = Long.parseLong(l[10]);
			assertEquals(dep, lDep);
			assertEquals(arr, lArr);
			assertFalse(lArr <= lDep);
		}
	}
}
