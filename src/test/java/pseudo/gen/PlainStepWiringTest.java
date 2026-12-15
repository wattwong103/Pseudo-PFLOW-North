package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opengis.referencing.FactoryException;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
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
import pseudo.core.FailureCounts;
import pseudo.core.PersonDay;
import pseudo.core.PointFormat;
import pseudo.core.RunFolder;
import pseudo.pre.PersonFactsGenerator;
import pseudo.pre.PopulationGenerator;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;

public class PlainStepWiringTest {

	private static final Path FIXTURE_ROOT = Paths.get("src", "test", "resources", "fixture_v33");
	private static final Path FIXTURE_CENSUS = FIXTURE_ROOT.resolve("census");
	private static final Path FIXTURE_PROC = FIXTURE_ROOT.resolve("processing");

	private static Properties plainProps(Path runDir, long runNumber, int numThreads) {
		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		prop.setProperty("v33.census.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		prop.setProperty("legacy.stat.root", FIXTURE_CENSUS.toAbsolutePath().toString());
		prop.setProperty("inputDir", FIXTURE_PROC.toAbsolutePath().toString() + "/");
		prop.setProperty("population.seed", "1");
		prop.setProperty("sampling.fraction", "0.5");
		prop.setProperty("car.13", "0.220");
		prop.setProperty("bike.13", "0.194");
		prop.setProperty("school.max.distance", "5000");
		prop.setProperty("pref.13", "markov/fixture");
		prop.setProperty("student1.includes.high_school.markov/fixture", "false");
		prop.setProperty("run.number", Long.toString(runNumber));
		prop.setProperty("numThreads", Integer.toString(numThreads));
		prop.setProperty("max.walk.distance", "3000");
		prop.setProperty("max.bicycle.distance", "15000");
		prop.setProperty("max.motorbike.distance", "30000");
		prop.setProperty("max.station.search.distance", "5000");
		prop.setProperty("max.busstop.search.distance", "500.0");
		prop.setProperty("driving.age", "18");
		prop.setProperty("motorbike.age", "16");
		prop.setProperty("cycling.age", "6");
		prop.setProperty("train.service.start", "18000");
		prop.setProperty("speed.bus", "11.0");
		prop.setProperty("max.time", "108000");
		prop.setProperty("min.stay", "0");
		return prop;
	}

	private static RunFolder prepareThroughActivities(Path tmp, String name, long runNumber)
			throws IOException, FactoryException {
		Path runDir = tmp.resolve(name);
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties prop = plainProps(runDir, runNumber, 2);
		RunFolder rf = RunFolder.open(prop);

		LaborAccessor labor = new LaborAccessor(FIXTURE_CENSUS.resolve("pre_labor_rate.csv").toString());
		EducationAccessor edu = new EducationAccessor(FIXTURE_CENSUS.resolve("pre_enrollment_rate.csv").toString());
		PopulationGenerator.generate(FIXTURE_CENSUS.resolve("kajiwara"), rf, 1L, labor, edu);

		PersonFactsGenerator.ReferenceData ref = PersonFactsGenerator.loadReferenceData(FIXTURE_PROC);
		PersonFactsGenerator.generate(rf, prop, 1L, 0.5, ref);

		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		ActivityGenerator.generate(rf, prop, runNumber, holyday, ref, FIXTURE_PROC, -1);
		return rf;
	}

	@Test
	public void every_person_of_the_handoff_gets_a_day(@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf = prepareThroughActivities(tmp, "run_every_person", 1L);
		Properties prop = plainProps(rf.dir(), 1L, 2);
		TripGenerator.generatePlain(rf, prop, 1L);

		Path tablesDir = rf.plainTablesDir(1L);
		for (String gcode : new String[]{"13101", "13102"}) {
			List<PersonRow> persons = PersonsTableAccessor.readPersons(rf.personsFile(gcode));
			List<String> dayLines = Files.readAllLines(
					tablesDir.resolve("days/13/days_" + gcode + ".csv"), StandardCharsets.UTF_8);
			assertEquals(persons.size() + 1, dayLines.size());
			for (int i = 0; i < persons.size(); i++) {
				long pid = Long.parseLong(dayLines.get(i + 1).split(",", -1)[0]);
				assertEquals(persons.get(i).personId, pid);
			}
		}
		assertTrue(Files.isRegularFile(rf.plainTripCountsFile(1L)));
		String countsJson = Files.readString(rf.plainTripCountsFile(1L), StandardCharsets.UTF_8);
		assertFalse(countsJson.contains("\r"));
		assertTrue(countsJson.contains("\"persons_home_all_day\""));
		assertTrue(countsJson.contains("\"trips_by_mode\""));
		assertTrue(countsJson.contains("\"legs_by_mode\""));
		assertTrue(countsJson.contains("\"largest_time_s\""));
		assertTrue(countsJson.contains("\"counts\""));

		// Second start into the same runNumber is refused, while runNumber 2 is allowed.
		IllegalStateException secondStart = assertThrows(
				IllegalStateException.class, () -> TripGenerator.generatePlain(rf, prop, 1L));
		assertTrue(secondStart.getMessage().contains("new run folder"),
				"Expected second-start error to say a new run folder is needed, got: " + secondStart.getMessage());

		HolydayAccessor holyday = new HolydayAccessor(FIXTURE_CENSUS.resolve("pre_holiday_rate.csv").toString());
		ActivityGenerator.generate(rf, plainProps(rf.dir(), 2L, 2), 2L, holyday);
		TripGenerator.generatePlain(rf, plainProps(rf.dir(), 2L, 2), 2L);
		assertTrue(Files.isRegularFile(rf.plainTripCountsFile(2L)));
	}

	@Test
	public void home_all_day_writes_one_stay_and_no_mode_zero(@TempDir Path tmp)
			throws IOException, FactoryException {
		Path runDir = tmp.resolve("run_home_and_same_point");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Properties prop = plainProps(runDir, 1L, 1);
		RunFolder rf = RunFolder.open(prop);

		long pHome = 13101000000101L;
		long pSamePointDiffPurpose = 13101000000201L;

		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.7400000, 35.6800000, 16, 1, 0),
				new HouseholdRow("13101_2", "13101", 139.7450000, 35.6850000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pHome, "13101_1", "13101", 70, 2, 70, "head", 23, 0, 0, null, null, null, null, 1.0),
				new PersonRow(pSamePointDiffPurpose, "13101_2", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7450000, 35.6850000, "13101", 1.0)));

		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(
						new PersonDayInput(pHome, 23, 0, List.of(
								new ActivityRow(pHome, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0))),
						new PersonDayInput(pSamePointDiffPurpose, 21, 0, List.of(
								new ActivityRow(pSamePointDiffPurpose, 1, 0L, 1, 139.7450000, 35.6850000, "home", 0),
								new ActivityRow(pSamePointDiffPurpose, 2, 32400L, 2, 139.7450000, 35.6850000, "home", 0)))));

		TripGenerator.generatePlain(rf, prop, 1L);

		Path tablesDir = rf.plainTablesDir(1L);
		List<String> stayLines = Files.readAllLines(
				tablesDir.resolve("stays/13/stays_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(4, stayLines.size()); // header + 1 stay for pHome + 2 stays for pSamePointDiffPurpose
		assertEquals(pHome + ",1,1,139.7400000,35.6800000,home,0,0,86400", stayLines.get(1));
		assertEquals(pSamePointDiffPurpose + ",1,1,139.7450000,35.6850000,home,0,0,32400", stayLines.get(2));
		assertEquals(pSamePointDiffPurpose + ",2,2,139.7450000,35.6850000,home,0,32400,86400", stayLines.get(3));

		List<String> tripLines = Files.readAllLines(
				tablesDir.resolve("trips/13/trips_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(1, tripLines.size());
		List<String> legLines = Files.readAllLines(
				tablesDir.resolve("legs/13/legs_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(1, legLines.size());

		// Also verify across full fixture that no trip or leg ever has mode 0.
		RunFolder rfFull = prepareThroughActivities(tmp, "run_no_mode_zero_full", 1L);
		TripGenerator.generatePlain(rfFull, plainProps(rfFull.dir(), 1L, 2), 1L);
		for (String gcode : new String[]{"13101", "13102"}) {
			for (String line : Files.readAllLines(
					rfFull.plainTablesDir(1L).resolve("trips/13/trips_" + gcode + ".csv"), StandardCharsets.UTF_8)
					.subList(1, Files.readAllLines(
							rfFull.plainTablesDir(1L).resolve("trips/13/trips_" + gcode + ".csv"),
							StandardCharsets.UTF_8).size())) {
				assertFalse("0".equals(line.split(",", -1)[6]), "mode 0 trip found: " + line);
			}
			for (String line : Files.readAllLines(
					rfFull.plainTablesDir(1L).resolve("legs/13/legs_" + gcode + ".csv"), StandardCharsets.UTF_8)
					.subList(1, Files.readAllLines(
							rfFull.plainTablesDir(1L).resolve("legs/13/legs_" + gcode + ".csv"),
							StandardCharsets.UTF_8).size())) {
				assertFalse("0".equals(line.split(",", -1)[3]), "mode 0 leg found: " + line);
			}
		}
	}

	@Test
	public void rail_trip_has_three_legs_through_two_stations_and_counts_all_zero_rows(
			@TempDir Path tmp) throws IOException {
		Path runDir = tmp.resolve("run_rail_and_zero_mode");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);

		// Build a custom mode table where age band 2 OFFICE has rail=1.0 for longer trips and all-zero for short access/egress (<500m),
		// borrowing walk=1.0 from neighbouring age band 1 and recording mode_cell_borrowed.
		Path modeCsv = tmp.resolve("custom_mode.csv");
		StringBuilder mb = new StringBuilder();
		mb.append("h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car,c14,c15,c16,c17,bike,walk\n");
		for (int dist = 2; dist <= 13; dist++) {
			if (dist <= 4) {
				mb.append("0,1,1,1,").append(dist).append(",1,0,0,0,0,0,0,0.0,0.0,0,0,0,0,0.0,1.0\n");
				mb.append("0,1,1,2,").append(dist).append(",1,0,0,0,0,0,0,0.0,0.0,0,0,0,0,0.0,0.0\n");
			} else {
				mb.append("0,1,1,1,").append(dist).append(",1,0,0,0,0,0,0,1.0,0.0,0,0,0,0,0.0,0.0\n");
				mb.append("0,1,1,2,").append(dist).append(",1,0,0,0,0,0,0,1.0,0.0,0,0,0,0,0.0,0.0\n");
			}
		}
		Files.writeString(modeCsv, mb.toString(), StandardCharsets.UTF_8);
		ModeAccessor customModes = new ModeAccessor(modeCsv.toString());

		Country country = new Country();
		new City(country, "13101", EPTCity.BIG3, ECity.UPPER50, 10.0, 0.5, 0.5, new LonLat(139.74, 35.68));
		Network stations = new Network(true, false);
		Node stNearHome = new Node("ST_HOME", 139.7420000, 35.6800000);
		Node stNearWork = new Node("ST_WORK", 139.7740000, 35.6880000);
		stations.addNode(stNearHome);
		stations.addNode(stNearWork);
		country.setStation(stations);

		Properties prop = plainProps(runDir, 1L, 1);
		RunFolder rf = RunFolder.open(prop);
		long pid = 13101000000101L;

		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.7400000, 35.6800000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7750000, 35.6880000, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, 139.7750000, 35.6880000, "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)))));

		TripGenerator.generatePlain(rf, prop, 1L, country, customModes, -1);

		Path tablesDir = rf.plainTablesDir(1L);
		List<String> tripLines = Files.readAllLines(
				tablesDir.resolve("trips/13/trips_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(3, tripLines.size()); // header + outbound rail + return rail
		String[] t1 = tripLines.get(1).split(",", -1);
		assertEquals("4", t1[6]); // mode 4 (train)
		assertEquals("", t1[7]);  // car_role empty
		assertEquals("", t1[9]);  // route_m empty
		assertEquals("0", t1[10]); // fallback 0
		assertEquals("3", t1[11]); // n_legs 3

		List<String> legLines = Files.readAllLines(
				tablesDir.resolve("legs/13/legs_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(7, legLines.size()); // header + 3 outbound legs + 3 return legs

		String[] l1 = legLines.get(1).split(",", -1);
		String[] l2 = legLines.get(2).split(",", -1);
		String[] l3 = legLines.get(3).split(",", -1);
		assertEquals("1", l1[3]); // walk (from choiceOrFirst on all-zero access row)
		assertEquals("4", l2[3]); // train
		assertEquals("1", l3[3]); // walk (from choiceOrFirst on all-zero egress row)
		assertEquals(PointFormat.lonLat(139.7400000), l1[5]);
		assertEquals(PointFormat.lonLat(139.7420000), l1[7]);
		assertEquals(PointFormat.lonLat(139.7420000), l2[5]);
		assertEquals(PointFormat.lonLat(139.7740000), l2[7]);
		assertEquals(PointFormat.lonLat(139.7740000), l3[5]);
		assertEquals(PointFormat.lonLat(139.7750000), l3[7]);

		String countsJson = Files.readString(rf.plainTripCountsFile(1L), StandardCharsets.UTF_8);
		assertTrue(countsJson.contains("\"mode_cell_borrowed\": 4"),
				"Expected 4 borrowed access/egress draws recorded in trip_counts.json, got:\n" + countsJson);
		assertFalse(countsJson.contains("mode_row_all_zero"));
	}

	@Test
	public void two_runs_and_one_vs_eight_threads_give_byte_identical_tables(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rf1 = prepareThroughActivities(tmp, "run_ident_a", 1L);
		RunFolder rf2 = prepareThroughActivities(tmp, "run_ident_b", 1L);
		RunFolder rf8 = prepareThroughActivities(tmp, "run_threads_8", 1L);

		TripGenerator.generatePlain(rf1, plainProps(rf1.dir(), 1L, 1), 1L);
		TripGenerator.generatePlain(rf2, plainProps(rf2.dir(), 1L, 1), 1L);
		TripGenerator.generatePlain(rf8, plainProps(rf8.dir(), 1L, 8), 1L);

		for (String gcode : new String[]{"13101", "13102"}) {
			for (String table : new String[]{"days", "stays", "trips", "legs"}) {
				String rel = table + "/13/" + table + "_" + gcode + ".csv";
				byte[] b1 = Files.readAllBytes(rf1.plainTablesDir(1L).resolve(rel));
				byte[] b2 = Files.readAllBytes(rf2.plainTablesDir(1L).resolve(rel));
				byte[] b8 = Files.readAllBytes(rf8.plainTablesDir(1L).resolve(rel));
				assertArrayEquals(b1, b2, "Mismatch between two runs on " + rel);
				assertArrayEquals(b1, b8, "Mismatch between 1 thread and 8 threads on " + rel);
			}
		}
		assertArrayEquals(
				Files.readAllBytes(rf1.plainTripCountsFile(1L)),
				Files.readAllBytes(rf2.plainTripCountsFile(1L)));
		assertArrayEquals(
				Files.readAllBytes(rf1.plainTripCountsFile(1L)),
				Files.readAllBytes(rf8.plainTripCountsFile(1L)));
	}

	@Test
	public void no_second_sampling_and_never_reads_a_car_rate(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rfWithCar = prepareThroughActivities(tmp, "run_with_car", 1L);
		RunFolder rfNoCarViaMain = prepareThroughActivities(tmp, "run_no_car_main", 1L);

		TripGenerator.generatePlain(rfWithCar, plainProps(rfWithCar.dir(), 1L, 2), 1L);

		Properties noCarProps = plainProps(rfNoCarViaMain.dir(), 1L, 2);
		noCarProps.remove("car.13");
		noCarProps.remove("bike.13");
		Path cfgFile = tmp.resolve("nocar.properties");
		try (OutputStream out = Files.newOutputStream(cfgFile)) {
			noCarProps.store(out, null);
		}

		String prevCfg = System.getProperty("config.file");
		PrintStream prevErr = System.err;
		ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
		try {
			System.setProperty("config.file", cfgFile.toAbsolutePath().toString());
			System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
			// Note: ConfigLoader loads base config.properties (which has car.13) first, then overrides with config.file.
			// Also call generatePlain directly on noCarProps (which has NO car.* or bike.* keys at all!)
			// after verifying main() ignores any legacy second-sampling mfactor argument ("5") with a stderr warning.
			TripGenerator.main(new String[]{"13", "5"});
		} finally {
			System.setErr(prevErr);
			if (prevCfg == null) {
				System.clearProperty("config.file");
			} else {
				System.setProperty("config.file", prevCfg);
			}
		}
		String errText = errBuf.toString(StandardCharsets.UTF_8);
		assertTrue(errText.contains("ignoring extra command-line argument"),
				"Expected stderr warning about ignored extra arguments, got: " + errText);
		assertTrue(errText.contains("every person of the hand-off"),
				"Expected stderr warning to mention taking every person of the hand-off, got: " + errText);
		assertTrue(errText.contains("v3.2-last-12col") && errText.contains("da4116d"),
				"Expected stderr warning to name tag v3.2-last-12col and commit da4116d, got: " + errText);
		assertEquals(1, errText.split("v3\\.2-last-12col", -1).length - 1,
				"Warning must be printed once, got: " + errText);

		RunFolder rfPureNoCar = prepareThroughActivities(tmp, "run_pure_no_car", 1L);
		Properties pureNoCar = plainProps(rfPureNoCar.dir(), 1L, 2);
		pureNoCar.remove("car.13");
		pureNoCar.remove("bike.13");
		assertFalse(pureNoCar.containsKey("car.13"));
		TripGenerator.generatePlain(rfPureNoCar, pureNoCar, 1L);

		for (String gcode : new String[]{"13101", "13102"}) {
			int handoffCount = ActivityHandoffAccessor.read(
					rfNoCarViaMain.activitiesFile(1L, gcode),
					rfNoCarViaMain.daysInFile(1L, gcode)).size();
			List<String> mainDays = Files.readAllLines(
					rfNoCarViaMain.plainTablesDir(1L).resolve("days/13/days_" + gcode + ".csv"),
					StandardCharsets.UTF_8);
			assertEquals(handoffCount + 1, mainDays.size(),
					"main(13, 5) must keep every person in handoff without mfactor resampling");

			for (String table : new String[]{"days", "stays", "trips", "legs"}) {
				String rel = table + "/13/" + table + "_" + gcode + ".csv";
				assertArrayEquals(
						Files.readAllBytes(rfWithCar.plainTablesDir(1L).resolve(rel)),
						Files.readAllBytes(rfNoCarViaMain.plainTablesDir(1L).resolve(rel)));
				assertArrayEquals(
						Files.readAllBytes(rfWithCar.plainTablesDir(1L).resolve(rel)),
						Files.readAllBytes(rfPureNoCar.plainTablesDir(1L).resolve(rel)));
			}
		}
	}

	@Test
	public void nearest_station_keeps_first_listed_in_csv_on_tie(@TempDir Path tmp) throws IOException {
		Path stationCsv = tmp.resolve("tied_stations.csv");
		Files.writeString(
				stationCsv,
				"station_id,lon,lat\n"
						+ "ST_B,139.7420000,35.6800000\n"
						+ "ST_A,139.7420000,35.6800000\n",
				StandardCharsets.UTF_8);

		Network firstLoad = DataAccessor.loadLocationData(stationCsv.toString());
		Network secondLoad = DataAccessor.loadLocationData(stationCsv.toString());

		assertEquals("ST_B",
				TripGenerator.nearestStation(firstLoad, 139.7400000, 35.6800000, 5000.0).getNodeID());
		assertEquals("ST_B",
				TripGenerator.nearestStation(secondLoad, 139.7400000, 35.6800000, 5000.0).getNodeID());
	}

	@Test
	public void person_day_failure_leaves_no_table_files_and_keeps_started_marker(@TempDir Path tmp)
			throws IOException, FactoryException {
		RunFolder rf = prepareThroughActivities(tmp, "run_person_failure", 1L);
		Properties prop = plainProps(rf.dir(), 1L, 2);

		List<PersonRow> persons13101 = PersonsTableAccessor.readPersons(rf.personsFile("13101"));
		assertTrue(persons13101.size() >= 2, "Expected at least 2 persons in 13101");
		long failingPersonId = persons13101.get(persons13101.size() - 1).personId;

		Country country = new Country();
		DataAccessor.loadCityData(FIXTURE_PROC.resolve("city_boundary.csv").toString(), country);
		country.setStation(DataAccessor.loadLocationData(FIXTURE_PROC.resolve("base_station.csv").toString()));
		ModeAccessor modeAcs = new ModeAccessor(FIXTURE_PROC.resolve("act_transport.csv").toString());

		TripGenerator failingGen = new TripGenerator(country, modeAcs, prop) {
			@Override
			PersonDay buildPlainPersonDay(
					PersonDayInput dayIn,
					PersonRow person,
					HouseholdRow household,
					String gcode,
					EPTCity cityType,
					long runNumber,
					FailureCounts failureCounts) {
				if (person.personId == failingPersonId) {
					throw new IllegalStateException("injected person day failure for " + failingPersonId);
				}
				return super.buildPlainPersonDay(dayIn, person, household, gcode, cityType, runNumber, failureCounts);
			}
		};

		IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
				TripGenerator.generatePlain(rf, prop, 1L, country, modeAcs, -1, failingGen));
		assertTrue(thrown.getMessage().contains("injected person day failure"),
				"Unexpected exception message: " + thrown.getMessage());

		Path tablesDir = rf.plainTablesDir(1L);
		if (Files.exists(tablesDir)) {
			try (Stream<Path> walk = Files.walk(tablesDir)) {
				List<Path> cityFiles = walk.filter(Files::isRegularFile)
						.filter(p -> p.getFileName().toString().contains("13101"))
						.collect(Collectors.toList());
				assertTrue(cityFiles.isEmpty(),
						"Expected no temporary or final table files for 13101 after failure, found: " + cityFiles);
			}
		}
		assertFalse(Files.exists(rf.plainTripCountsFile(1L)),
				"trip_counts.json must not be written after a failure");

		// The .plain_1.started marker remains and a second start is refused with a new-run-folder message.
		assertTrue(Files.isRegularFile(rf.dir().resolve(".plain_1.started")));
		IllegalStateException secondStart = assertThrows(IllegalStateException.class, () ->
				TripGenerator.generatePlain(rf, prop, 1L));
		assertTrue(secondStart.getMessage().contains("new run folder"),
				"Expected second-start error to say a new run folder is needed, got: " + secondStart.getMessage());
	}

	@Test
	public void no_trip_departs_before_the_days_first_slot_and_the_generator_and_dayclock_still_agree(
			@TempDir Path tmp) throws IOException, FactoryException {
		RunFolder rf = prepareThroughActivities(tmp, "run_first_slot", 1L);
		// generatePlain builds every day and throws IllegalStateException when DayClock.settle would change it.
		TripGenerator.generatePlain(rf, plainProps(rf.dir(), 1L, 2), 1L);
		long trips = 0;
		for (String gcode : new String[]{"13101", "13102"}) {
			List<String> lines = Files.readAllLines(
					rf.plainTablesDir(1L).resolve("trips/13/trips_" + gcode + ".csv"), StandardCharsets.UTF_8);
			for (String line : lines.subList(1, lines.size())) {
				long depS = Long.parseLong(line.split(",", -1)[4]);
				assertTrue(depS >= 10800L, "trip departs before 03:00: dep_s=" + depS);
				trips++;
			}
		}
		assertTrue(trips > 0, "the fixture day set holds trips");
	}
}
