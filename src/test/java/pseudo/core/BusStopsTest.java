package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import pseudo.acs.ActivityHandoffAccessor;
import pseudo.acs.ActivityHandoffAccessor.ActivityRow;
import pseudo.acs.ActivityHandoffAccessor.PersonDayInput;
import pseudo.acs.PersonsTableAccessor;
import pseudo.acs.PersonsTableAccessor.HouseholdRow;
import pseudo.acs.PersonsTableAccessor.PersonRow;
import pseudo.gen.TripGenerator;
import pseudo.res.GLonLat;

public class BusStopsTest {

	private static Path writeBusStopZip(Path zipFile, String entryName, List<double[]> latLonPairs)
			throws IOException {
		Files.createDirectories(zipFile.getParent());
		StringBuilder xml = new StringBuilder();
		xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
		xml.append("<ksj:Dataset xmlns:ksj=\"http://nlftp.mlit.go.jp/ksj/schemas/ksj-app\" ")
				.append("xmlns:gml=\"http://www.opengis.net/gml/3.2\">\n");
		int idx = 1;
		for (double[] pair : latLonPairs) {
			xml.append(String.format("  <gml:Point gml:id=\"n%d\"><gml:pos>%.7f %.7f</gml:pos></gml:Point>\n",
					idx++, pair[0], pair[1]));
		}
		xml.append("</ksj:Dataset>\n");

		try (OutputStream os = Files.newOutputStream(zipFile);
				ZipOutputStream zos = new ZipOutputStream(os, StandardCharsets.UTF_8)) {
			ZipEntry meta = new ZipEntry("KS-META-P11-22_13.xml");
			zos.putNextEntry(meta);
			zos.write("<meta/>".getBytes(StandardCharsets.UTF_8));
			zos.closeEntry();

			ZipEntry mainXml = new ZipEntry(entryName);
			zos.putNextEntry(mainXml);
			zos.write(xml.toString().getBytes(StandardCharsets.UTF_8));
			zos.closeEntry();
		}
		return zipFile;
	}

	@Test
	public void nearest_stop_within_reach(@TempDir Path tmp) throws IOException {
		Path busDir = tmp.resolve("bus_stop");
		// Three stops:
		//   S1 at (139.7400, 35.6800)
		//   S2 at (139.7420, 35.6800) (~181 m east of S1)
		//   duplicate of S1 (should be deduplicated)
		//   S3 symmetrical to S1 across lon=139.7390: at (139.7380, 35.6800) for tie-break test
		writeBusStopZip(busDir.resolve("P11-22_13_GML.zip"), "P11-22_13_GML/P11-22_13.xml", List.of(
				new double[]{35.6800000, 139.7400000},
				new double[]{35.6800000, 139.7420000},
				new double[]{35.6800000, 139.7400000},
				new double[]{35.6800000, 139.7380000}));

		BusStops stops = BusStops.load(busDir, List.of("13"));
		assertEquals(3, stops.size());

		// Query ~90 m from S2 -> picks S2 within 500 m
		GLonLat nearS2 = stops.nearest(new GLonLat(139.7415000, 35.6800000, "13101"), 500.0);
		assertNotNull(nearS2);
		assertEquals(139.7420000, nearS2.getLon(), 1e-7);
		assertEquals(35.6800000, nearS2.getLat(), 1e-7);

		// Query > 500 m away (~900 m north) -> null
		GLonLat tooFar = stops.nearest(new GLonLat(139.7400000, 35.6885000, "13101"), 500.0);
		assertNull(tooFar);

		// Exact equal-distance midpoint between S1 (loaded first, lon 139.7400) and S3 (loaded third, lon 139.7380)
		GLonLat tie = stops.nearest(new GLonLat(139.7390000, 35.6800000, "13101"), 500.0);
		assertNotNull(tie);
		assertEquals(139.7400000, tie.getLon(), 1e-7);

		// Setting validation for max.busstop.search.distance
		Properties valid = new Properties();
		valid.setProperty("max.busstop.search.distance", "500.0");
		assertEquals(500.0, BusStops.resolveMaxSearchDistanceM(valid), 1e-9);

		assertThrows(IllegalArgumentException.class, () -> BusStops.resolveMaxSearchDistanceM(new Properties()));
		for (String bad : new String[]{"", "0", "-10", "NaN", "abc"}) {
			Properties p = new Properties();
			p.setProperty("max.busstop.search.distance", bad);
			assertThrows(IllegalArgumentException.class, () -> BusStops.resolveMaxSearchDistanceM(p));
		}
	}

	@Test
	public void a_zip_with_no_stops_stops_the_run(@TempDir Path tmp) throws IOException {
		// The prefecture XML is there but carries no <gml:pos>: every bus trip would be closed.
		Path busDir = tmp.resolve("bus_stop_empty");
		writeBusStopZip(busDir.resolve("P11-22_13_GML.zip"), "P11-22_13_GML/P11-22_13.xml", List.of());

		IllegalStateException ex = assertThrows(
				IllegalStateException.class,
				() -> BusStops.load(busDir, List.of("13")));
		assertTrue(ex.getMessage().contains("P11-22_13_GML.zip"),
				"Expected the archive name in the message, got: " + ex.getMessage());
	}

	@Test
	public void a_zip_without_the_prefecture_xml_stops_the_run(@TempDir Path tmp) throws IOException {
		// P11-22_13_GML.zip holding only another prefecture's XML must not load that prefecture's stops as 13's.
		Path busDir = tmp.resolve("bus_stop_wrong_entry");
		writeBusStopZip(busDir.resolve("P11-22_13_GML.zip"), "P11-22_14_GML/P11-22_14.xml", List.of(
				new double[]{35.4500000, 139.6300000}));

		IllegalStateException ex = assertThrows(
				IllegalStateException.class,
				() -> BusStops.load(busDir, List.of("13")));
		assertTrue(ex.getMessage().contains("P11-22_13_GML.zip") && ex.getMessage().contains("P11-22_13.xml"),
				"Expected the archive and the missing entry name in the message, got: " + ex.getMessage());

		// The entry may sit at the archive root (as in the engine fixture) or in a folder (as in the MLIT download).
		Path rootDir = tmp.resolve("bus_stop_root_entry");
		writeBusStopZip(rootDir.resolve("P11-22_13_GML.zip"), "P11-22_13.xml", List.of(
				new double[]{35.6800000, 139.7400000}));
		assertEquals(1, BusStops.load(rootDir, List.of("13")).size());
	}

	@Test
	public void missing_bus_stop_file_stops_the_run(@TempDir Path tmp) throws IOException {
		Path emptyBusDir = tmp.resolve("missing_bus_dir");
		Files.createDirectories(emptyBusDir);

		IllegalStateException directEx = assertThrows(
				IllegalStateException.class,
				() -> BusStops.load(emptyBusDir, List.of("13")));
		assertTrue(directEx.getMessage().contains("P11-22_13_GML.zip"),
				"Expected missing file name in message, got: " + directEx.getMessage());

		// Also verify full TripGenerator.generatePlain(rf, prop, 1L) stops loudly when bus-stop file is absent (R9).
		Path procDir = tmp.resolve("proc");
		Files.createDirectories(procDir.resolve("bus_stop"));
		Files.createDirectories(procDir.resolve("network"));
		Files.writeString(procDir.resolve("city_boundary.csv"),
				"gcode,daitoshi,pop,area,pop_ratio,office_ratio,lon,lat\n"
						+ "13101,t,100000,10.0,10000.0,10000.0,139.7400000,35.6800000\n",
				StandardCharsets.UTF_8);
		Files.writeString(procDir.resolve("base_station.csv"),
				"station_id,lon,lat\nST1,139.7400000,35.6800000\n",
				StandardCharsets.UTF_8);
		Files.writeString(procDir.resolve("network/railnetwork.tsv"),
				"1\t101\t102\t1200.0\t139.7400000\t35.6800000\t139.7500000\t35.6800000\t"
						+ "LINESTRING (139.7400000 35.6800000, 139.7500000 35.6800000)\n",
				StandardCharsets.UTF_8);

		StringBuilder modeCsv = new StringBuilder(
				"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n");
		for (int c : new int[]{1, 2}) {
			for (int g : new int[]{1, 2}) {
				for (int a = 1; a <= 4; a++) {
					for (int d = 2; d <= 13; d++) {
						for (int p : new int[]{1, 2, 5}) {
							modeCsv.append(String.format(
									"1,%d,%d,%d,%d,%d,0,0,0,0,0,0,0,0,0,0,0,0,0,1.0\n", c, g, a, d, p));
						}
					}
				}
			}
		}
		Files.writeString(procDir.resolve("act_transport.csv"), modeCsv.toString(), StandardCharsets.UTF_8);

		Path runDir = tmp.resolve("run_missing_bus");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);

		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		prop.setProperty("inputDir", procDir.toAbsolutePath().toString());
		prop.setProperty("busStopDir", emptyBusDir.toAbsolutePath().toString());
		prop.setProperty("run.number", "1");
		prop.setProperty("numThreads", "1");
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

		RunFolder rf = RunFolder.open(prop);
		long pid = 13101000000101L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.7400000, 35.6800000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7500000, 35.6800000, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, 139.7500000, 35.6800000, "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)))));

		IllegalStateException runEx = assertThrows(
				IllegalStateException.class,
				() -> TripGenerator.generatePlain(rf, prop, 1L));
		assertTrue(runEx.getMessage().contains("P11-22_13_GML.zip"),
				"Expected missing P11-22_13_GML.zip in error, got: " + runEx.getMessage());
	}

	/** A one-person plain run folder whose inputs need no data; bus stops are read from {@code busDir}. */
	private static Properties plainRunSettings(Path tmp, String name, Path busDir) throws IOException {
		Path procDir = tmp.resolve(name + "_proc");
		Files.createDirectories(procDir.resolve("network"));
		Files.writeString(procDir.resolve("city_boundary.csv"),
				"gcode,daitoshi,pop,area,pop_ratio,office_ratio,lon,lat\n"
						+ "13101,t,100000,10.0,10000.0,10000.0,139.7400000,35.6800000\n",
				StandardCharsets.UTF_8);
		Files.writeString(procDir.resolve("base_station.csv"),
				"station_id,lon,lat\nST1,139.7400000,35.6800000\n",
				StandardCharsets.UTF_8);
		Files.writeString(procDir.resolve("network/railnetwork.tsv"),
				"1\t101\t102\t1200.0\t139.7400000\t35.6800000\t139.7500000\t35.6800000\t"
						+ "LINESTRING (139.7400000 35.6800000, 139.7500000 35.6800000)\n",
				StandardCharsets.UTF_8);
		StringBuilder modeCsv = new StringBuilder(
				"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n");
		for (int c : new int[]{1, 2}) {
			for (int g : new int[]{1, 2}) {
				for (int a = 1; a <= 4; a++) {
					for (int d = 2; d <= 13; d++) {
						for (int p : new int[]{1, 2, 5}) {
							modeCsv.append(String.format(
									"1,%d,%d,%d,%d,%d,0,0,0,0,0,0,0,0,0,0,0,0,0,1.0\n", c, g, a, d, p));
						}
					}
				}
			}
		}
		Files.writeString(procDir.resolve("act_transport.csv"), modeCsv.toString(), StandardCharsets.UTF_8);

		Path runDir = tmp.resolve(name + "_run");
		Files.createDirectories(runDir);
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);

		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		prop.setProperty("inputDir", procDir.toAbsolutePath().toString());
		prop.setProperty("busStopDir", busDir.toAbsolutePath().toString());
		prop.setProperty("run.number", "1");
		prop.setProperty("numThreads", "1");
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
		prop.setProperty("road.prefs.13", "11,12,13,14");

		RunFolder rf = RunFolder.open(prop);
		long pid = 13101000000101L;
		PersonsTableAccessor.writeHouseholds(rf.householdsFile("13101"), List.of(
				new HouseholdRow("13101_1", "13101", 139.7400000, 35.6800000, 16, 1, 0)));
		PersonsTableAccessor.writePersons(rf.personsFile("13101"), List.of(
				new PersonRow(pid, "13101_1", "13101", 35, 1, 35, "head", 21, 0, 0,
						"work", 139.7500000, 35.6800000, "13101", 1.0)));
		ActivityHandoffAccessor.write(
				rf.activitiesFile(1L, "13101"),
				rf.daysInFile(1L, "13101"),
				List.of(new PersonDayInput(pid, 21, 0, List.of(
						new ActivityRow(pid, 1, 0L, 1, 139.7400000, 35.6800000, "home", 0),
						new ActivityRow(pid, 2, 32400L, 2, 139.7500000, 35.6800000, "work", 0),
						new ActivityRow(pid, 3, 64800L, 1, 139.7400000, 35.6800000, "home", 0)))));
		return prop;
	}

	/**
	 * North, 8 Dec 2026: stops across the prefecture border are loaded when their file is present; a missing
	 * neighbour file is recorded and the run goes on. The neighbours are road.prefs.&lt;pref&gt;; the run's own
	 * prefectures stay required.
	 */
	@Test
	public void neighbour_bus_stop_files_are_loaded_when_present_and_recorded_when_missing(@TempDir Path tmp)
			throws IOException {
		Path busDir = tmp.resolve("bus_13_14");
		writeBusStopZip(busDir.resolve("P11-22_13_GML.zip"), "P11-22_13.xml",
				List.of(new double[]{35.6800000, 139.7400000}));
		writeBusStopZip(busDir.resolve("P11-22_14_GML.zip"), "P11-22_14.xml",
				List.of(new double[]{35.4500000, 139.6300000}));

		BusStops direct = BusStops.load(busDir, List.of("13"), List.of("11", "12", "14"));
		assertEquals(2, direct.size());
		assertEquals(List.of("13", "14"), direct.loadedPrefs());
		assertEquals(List.of("11", "12"), direct.missingPrefs());
		assertNotNull(direct.nearest(139.6300000, 35.4500000, 50.0), "a stop from the neighbour file is used");

		Properties prop = plainRunSettings(tmp, "neighbours", busDir);
		RunFolder rf = RunFolder.open(prop);
		TripGenerator.generatePlain(rf, prop, 1L);
		String tripCounts = Files.readString(rf.plainTripCountsFile(1L), StandardCharsets.UTF_8);
		assertTrue(tripCounts.contains(
				"\"bus_stop_prefs\": {\n    \"loaded\": [\"13\", \"14\"],\n    \"missing\": [\"11\", \"12\"]\n  }"),
				"trip_counts.json records the loaded and missing bus-stop prefectures, got:\n" + tripCounts);
	}

	@Test
	public void the_runs_own_prefecture_file_stays_required_and_a_broken_neighbour_file_stops_the_run(
			@TempDir Path tmp) throws IOException {
		Path onlyNeighbour = tmp.resolve("bus_14_only");
		writeBusStopZip(onlyNeighbour.resolve("P11-22_14_GML.zip"), "P11-22_14.xml",
				List.of(new double[]{35.4500000, 139.6300000}));
		IllegalStateException own = assertThrows(IllegalStateException.class,
				() -> BusStops.load(onlyNeighbour, List.of("13"), List.of("14")));
		assertTrue(own.getMessage().contains("P11-22_13_GML.zip"), own.getMessage());

		Path brokenNeighbour = tmp.resolve("bus_14_broken");
		writeBusStopZip(brokenNeighbour.resolve("P11-22_13_GML.zip"), "P11-22_13.xml",
				List.of(new double[]{35.6800000, 139.7400000}));
		writeBusStopZip(brokenNeighbour.resolve("P11-22_14_GML.zip"), "P11-22_14.xml", List.of());
		IllegalStateException broken = assertThrows(IllegalStateException.class,
				() -> BusStops.load(brokenNeighbour, List.of("13"), List.of("14")));
		assertTrue(broken.getMessage().contains("P11-22_14_GML.zip"), broken.getMessage());

		Properties prop = plainRunSettings(tmp, "broken_neighbour", brokenNeighbour);
		RunFolder rf = RunFolder.open(prop);
		IllegalStateException run = assertThrows(IllegalStateException.class,
				() -> TripGenerator.generatePlain(rf, prop, 1L));
		assertTrue(run.getMessage().contains("P11-22_14_GML.zip"), run.getMessage());
	}
}
