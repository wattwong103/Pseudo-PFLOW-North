package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import pseudo.res.GLonLat;

public class TablesWriterTest {

	private static final Path SCHEMA_ENGINE = Paths.get(
			"src", "scripts", "ppflow_tables_v1", "schema.engine.json");

	private static final GLonLat HOME = new GLonLat(139.7415420, 35.6824790, "13101");
	private static final GLonLat OFFICE = new GLonLat(139.7752860, 35.6874920, "13101");
	private static final GLonLat SHOP = new GLonLat(139.7601234, 35.6909876, "13101");
	private static final GLonLat STATION_1 = new GLonLat(139.7480000, 35.6860000, "13101");
	private static final GLonLat STATION_2 = new GLonLat(139.7740000, 35.6880000, "13101");

	private static List<String> schemaColumnNames(String tableName) throws IOException {
		String json = Files.readString(SCHEMA_ENGINE, StandardCharsets.UTF_8);
		int tableIdx = json.indexOf("\"" + tableName + "\"");
		assertTrue(tableIdx >= 0, "table not found in schema.engine.json: " + tableName);
		int colsIdx = json.indexOf("\"columns\"", tableIdx);
		int openArr = json.indexOf('[', colsIdx);
		int closeArr = json.indexOf(']', openArr);
		String block = json.substring(openArr, closeArr);
		Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(block);
		List<String> cols = new ArrayList<>();
		while (m.find()) {
			cols.add(m.group(1));
		}
		return cols;
	}

	@Test
	public void two_equal_stays_in_a_row_become_one() {
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 36000L);
		Stay s2 = new Stay(1, new GLonLat(139.74154204, 35.68247904, "13101"), "home", 0, 36000L, 86400L);
		PersonDay day = new PersonDay(13101000000101L, 23, 0, List.of(s1, s2), List.of());
		day.normalise();

		assertEquals(1, day.stays().size());
		assertEquals(0L, day.stays().get(0).startS());
		assertEquals(86400L, day.stays().get(0).endS());
		assertEquals(1, day.stays().get(0).purpose());
		assertTrue(day.trips().isEmpty());
	}

	@Test
	public void stays_at_one_point_with_two_purposes_stay_two_and_have_no_trip(@TempDir Path tmp) throws IOException {
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 30600L);
		Stay s2 = new Stay(2, OFFICE, "work", 0, 32400L, 46800L);
		Stay s3 = new Stay(500, OFFICE, "work", 0, 46800L, 61200L);
		Stay s4 = new Stay(1, HOME, "home", 0, 63000L, 86400L);

		TripRow t1 = new TripRow(1, 2, 30600L, 32400L, 3, "driver", 0.0, null, 0,
				List.of(new LegRow(3, "driver", HOME, OFFICE, 30600L, 32400L)));
		TripRow t2 = new TripRow(3, 4, 61200L, 63000L, 3, "driver", 0.0, null, 0,
				List.of(new LegRow(3, "driver", OFFICE, HOME, 61200L, 63000L)));

		PersonDay day = new PersonDay(13101000000301L, 21, 0, List.of(s1, s2, s3, s4), List.of(t1, t2));
		try (TablesWriter writer = new TablesWriter(tmp, "13101")) {
			writer.add(day);
			writer.commit();
		}

		List<String> stayLines = Files.readAllLines(tmp.resolve("stays/13/stays_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(5, stayLines.size()); // header + 4 stays
		assertTrue(stayLines.get(2).startsWith("13101000000301,2,2,"));
		assertTrue(stayLines.get(3).startsWith("13101000000301,3,500,"));

		List<String> tripLines = Files.readAllLines(tmp.resolve("trips/13/trips_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(3, tripLines.size()); // header + 2 trips (none between stay 2 and stay 3)
		assertTrue(tripLines.get(1).startsWith("13101000000301,1,1,2,"));
		assertTrue(tripLines.get(2).startsWith("13101000000301,2,3,4,"));
	}

	@Test
	public void trip_numbers_have_no_gap_after_a_merge(@TempDir Path tmp) throws IOException {
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 30000L);
		Stay s2 = new Stay(100, SHOP, "shop", 0, 31000L, 35000L);
		Stay s3 = new Stay(100, SHOP, "shop", 0, 35500L, 45000L);
		Stay s4 = new Stay(1, HOME, "home", 0, 46000L, 86400L);

		TripRow t1 = new TripRow(1, 2, 30000L, 31000L, 1, null, 0.0, null, 0,
				List.of(new LegRow(1, null, HOME, SHOP, 30000L, 31000L)));
		TripRow tMerged = new TripRow(2, 3, 35000L, 35500L, 1, null, 0.0, null, 0,
				List.of(new LegRow(1, null, SHOP, SHOP, 35000L, 35500L)));
		TripRow t3 = new TripRow(3, 4, 45000L, 46000L, 1, null, 0.0, null, 0,
				List.of(new LegRow(1, null, SHOP, HOME, 45000L, 46000L)));

		PersonDay day = new PersonDay(13101000000101L, 21, 1,
				List.of(s1, s2, s3, s4), List.of(t1, tMerged, t3));
		try (TablesWriter writer = new TablesWriter(tmp, "13101")) {
			writer.add(day);
			writer.commit();
		}

		List<String> stayLines = Files.readAllLines(tmp.resolve("stays/13/stays_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(4, stayLines.size()); // header + stays 1, 2, 3
		assertEquals("31000", stayLines.get(2).split(",", -1)[7]);
		assertEquals("45000", stayLines.get(2).split(",", -1)[8]);

		List<String> tripLines = Files.readAllLines(tmp.resolve("trips/13/trips_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(3, tripLines.size()); // header + trips 1, 2
		assertTrue(tripLines.get(1).startsWith("13101000000101,1,1,2,"));
		assertTrue(tripLines.get(2).startsWith("13101000000101,2,2,3,"));

		List<String> legLines = Files.readAllLines(tmp.resolve("legs/13/legs_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(3, legLines.size()); // header + leg of trip 1 and leg of trip 2
		assertTrue(legLines.get(1).startsWith("13101000000101,1,1,"));
		assertTrue(legLines.get(2).startsWith("13101000000101,2,1,"));
	}

	@Test
	public void straight_m_matches_the_distance_class(@TempDir Path tmp) throws IOException {
		Stay s1 = new Stay(1, HOME, "home", 0, 0L, 27000L);
		Stay s2 = new Stay(2, OFFICE, "work", 0, 29400L, 86400L);
		TripRow t1 = new TripRow(1, 2, 27000L, 29400L, 2, null, 999999.0, null, 0,
				List.of(new LegRow(2, null, HOME, OFFICE, 27000L, 29400L)));

		PersonDay day = new PersonDay(13101000000201L, 21, 0, List.of(s1, s2), List.of(t1));
		day.normalise();

		double expected = DistanceUtils.distance(HOME, OFFICE);
		assertEquals(expected, day.trips().get(0).straightM(), 1e-9);

		try (TablesWriter writer = new TablesWriter(tmp, "13101")) {
			writer.add(day);
			writer.commit();
		}
		List<String> tripLines = Files.readAllLines(tmp.resolve("trips/13/trips_13101.csv"), StandardCharsets.UTF_8);
		String[] cols = tripLines.get(1).split(",", -1);
		assertEquals(PointFormat.metres(expected), cols[8]);
		assertEquals("", cols[9]); // route_m empty when null
	}

	@Test
	public void home_all_day_is_one_stay_and_no_trip(@TempDir Path tmp) throws IOException {
		Stay home = new Stay(1, HOME, "home", 0, 0L, 86400L);
		PersonDay day = new PersonDay(13101000000101L, 23, 0, List.of(home), List.of());

		try (TablesWriter writer = new TablesWriter(tmp, "13101")) {
			writer.add(day);
			assertEquals(86400L, writer.largestTimeValue());
			writer.commit();
		}

		List<String> dayLines = Files.readAllLines(tmp.resolve("days/13/days_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(2, dayLines.size());
		assertEquals("13101000000101,23,1,0", dayLines.get(1));

		List<String> stayLines = Files.readAllLines(tmp.resolve("stays/13/stays_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(2, stayLines.size());
		assertEquals("13101000000101,1,1,139.7415420,35.6824790,home,0,0,86400", stayLines.get(1));

		List<String> tripLines = Files.readAllLines(tmp.resolve("trips/13/trips_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(1, tripLines.size()); // header only

		List<String> legLines = Files.readAllLines(tmp.resolve("legs/13/legs_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(1, legLines.size()); // header only
	}

	@Test
	public void rows_are_sorted_whatever_the_add_order(@TempDir Path tmp) throws Exception {
		PersonDay p3 = new PersonDay(13101000000301L, 21, 0,
				List.of(new Stay(1, HOME, "home", 0, 0L, 30000L), new Stay(2, OFFICE, "work", 0, 31000L, 86400L)),
				List.of(new TripRow(1, 2, 30000L, 31000L, 1, null, 0.0, null, 0,
						List.of(new LegRow(1, null, HOME, OFFICE, 30000L, 31000L)))));
		PersonDay p1 = new PersonDay(13101000000101L, 23, 0,
				List.of(new Stay(1, HOME, "home", 0, 0L, 86400L)),
				List.of());
		PersonDay p2 = new PersonDay(13101000000201L, 21, 0,
				List.of(new Stay(1, HOME, "home", 0, 0L, 27000L), new Stay(2, OFFICE, "work", 0, 29400L, 86400L)),
				List.of(new TripRow(1, 2, 27000L, 29400L, 4, null, 0.0, null, 0, List.of(
						new LegRow(1, null, HOME, STATION_1, 27000L, 27600L),
						new LegRow(4, null, STATION_1, STATION_2, 27600L, 28800L),
						new LegRow(1, null, STATION_2, OFFICE, 28800L, 29400L)))));

		Path dirA = tmp.resolve("order_a");
		try (TablesWriter w = new TablesWriter(dirA, "13101")) {
			w.add(p3);
			w.add(p1);
			w.add(p2);
			w.commit();
		}

		Path dirB = tmp.resolve("order_b");
		ExecutorService pool = Executors.newFixedThreadPool(3);
		try (TablesWriter w = new TablesWriter(dirB, "13101")) {
			List<Callable<Void>> tasks = List.of(
					() -> { w.add(p2); return null; },
					() -> { w.add(p3); return null; },
					() -> { w.add(p1); return null; });
			for (Future<Void> f : pool.invokeAll(tasks)) {
				f.get();
			}
			w.commit();
		} finally {
			pool.shutdown();
		}

		for (String table : new String[]{"days", "stays", "trips", "legs"}) {
			Path fileA = dirA.resolve(table).resolve("13").resolve(table + "_13101.csv");
			Path fileB = dirB.resolve(table).resolve("13").resolve(table + "_13101.csv");
			assertEquals(
					Files.readString(fileA, StandardCharsets.UTF_8),
					Files.readString(fileB, StandardCharsets.UTF_8));
		}

		List<String> dayLines = Files.readAllLines(dirA.resolve("days/13/days_13101.csv"), StandardCharsets.UTF_8);
		assertTrue(dayLines.get(1).startsWith("13101000000101,"));
		assertTrue(dayLines.get(2).startsWith("13101000000201,"));
		assertTrue(dayLines.get(3).startsWith("13101000000301,"));
	}

	@Test
	public void files_use_lf_and_no_bom(@TempDir Path tmp) throws IOException {
		PersonDay day = new PersonDay(13101000000101L, 23, 0,
				List.of(new Stay(1, HOME, "home", 0, 0L, 86400L)), List.of());
		try (TablesWriter w = new TablesWriter(tmp, "13101")) {
			w.add(day);
			w.commit();
		}

		for (String table : new String[]{"days", "stays", "trips", "legs"}) {
			Path p = tmp.resolve(table).resolve("13").resolve(table + "_13101.csv");
			byte[] raw = Files.readAllBytes(p);
			assertFalse(raw.length >= 3
					&& raw[0] == (byte) 0xEF
					&& raw[1] == (byte) 0xBB
					&& raw[2] == (byte) 0xBF, "BOM found in " + p);
			String text = new String(raw, StandardCharsets.UTF_8);
			assertFalse(text.contains("\r"), "CR found in " + p);
			assertTrue(text.endsWith("\n"), "Missing trailing LF in " + p);
		}
	}

	@Test
	public void headers_equal_the_schema(@TempDir Path tmp) throws IOException {
		try (TablesWriter w = new TablesWriter(tmp, "13101")) {
			w.add(new PersonDay(13101000000101L, 23, 0,
					List.of(new Stay(1, HOME, "home", 0, 0L, 86400L)), List.of()));
			w.commit();
		}

		for (String table : new String[]{"days", "stays", "trips", "legs"}) {
			Path p = tmp.resolve(table).resolve("13").resolve(table + "_13101.csv");
			String header = Files.readAllLines(p, StandardCharsets.UTF_8).get(0);
			String expected = String.join(",", schemaColumnNames(table));
			assertEquals(expected, header, "Header mismatch for table " + table);
		}

		List<String> legCols = schemaColumnNames("legs");
		int modeIdx = legCols.indexOf("mode");
		assertEquals("car_role", legCols.get(modeIdx + 1));
	}

	@Test
	public void a_leg_role_is_written_as_given_and_empty_when_null(@TempDir Path tmp) throws IOException {
		PersonDay dDriver = new PersonDay(13101000000101L, 21, 0,
				List.of(new Stay(1, HOME, "home", 0, 0L, 30000L), new Stay(2, OFFICE, "work", 0, 31000L, 86400L)),
				List.of(new TripRow(1, 2, 30000L, 31000L, 3, "driver", 0.0, 1234.5, 0,
						List.of(new LegRow(3, "driver", HOME, OFFICE, 30000L, 31000L)))));
		PersonDay dNullCar = new PersonDay(13101000000201L, 21, 0,
				List.of(new Stay(1, HOME, "home", 0, 0L, 30000L), new Stay(2, OFFICE, "work", 0, 31000L, 87300L)),
				List.of(new TripRow(1, 2, 30000L, 87300L, 3, null, 0.0, null, 0,
						List.of(new LegRow(3, null, HOME, OFFICE, 30000L, 87300L)))));

		try (TablesWriter w = new TablesWriter(tmp, "13101")) {
			w.add(dDriver);
			w.add(dNullCar);
			assertEquals(87300L, w.largestTimeValue());
			w.commit();
		}

		List<String> legLines = Files.readAllLines(tmp.resolve("legs/13/legs_13101.csv"), StandardCharsets.UTF_8);
		assertEquals(3, legLines.size());
		assertEquals("driver", legLines.get(1).split(",", -1)[4]);
		assertEquals("", legLines.get(2).split(",", -1)[4]);

		List<String> tripLines = Files.readAllLines(tmp.resolve("trips/13/trips_13101.csv"), StandardCharsets.UTF_8);
		assertEquals("driver", tripLines.get(1).split(",", -1)[7]);
		assertEquals("1234.5", tripLines.get(1).split(",", -1)[9]);
		assertEquals("", tripLines.get(2).split(",", -1)[7]);
		assertEquals("", tripLines.get(2).split(",", -1)[9]);

		assertThrows(UncheckedIOException.class, () -> {
			try (TablesWriter w2 = new TablesWriter(tmp, "13101")) {
				w2.add(dDriver);
				w2.commit();
			}
		});
	}

	@Test
	public void a_leg_not_of_mode_3_refuses_a_role() {
		assertThrows(IllegalArgumentException.class,
				() -> new LegRow(1, "driver", HOME, OFFICE, 30000L, 31000L));
		assertThrows(IllegalArgumentException.class,
				() -> new LegRow(4, "passenger", HOME, OFFICE, 30000L, 31000L));
		assertThrows(IllegalArgumentException.class,
				() -> new LegRow(3, "invalid_role", HOME, OFFICE, 30000L, 31000L));
		assertThrows(IllegalArgumentException.class,
				() -> new TripRow(1, 2, 30000L, 31000L, 1, "driver", 0.0, null, 0,
						List.of(new LegRow(1, null, HOME, OFFICE, 30000L, 31000L))));
	}

	@Test
	public void points_are_written_with_seven_decimals_everywhere(@TempDir Path tmp) throws IOException {
		GLonLat precise = new GLonLat(139.7, 35.68, "13101");
		PersonDay day = new PersonDay(13101000000101L, 21, 0,
				List.of(new Stay(1, HOME, "home", 0, 0L, 30000L), new Stay(2, precise, "work", 0, 31000L, 86400L)),
				List.of(new TripRow(1, 2, 30000L, 31000L, 1, null, 0.0, null, 0,
						List.of(new LegRow(1, null, HOME, precise, 30000L, 31000L)))));

		try (TablesWriter w = new TablesWriter(tmp, "13101")) {
			w.add(day);
			w.commit();
		}

		String[] stay2 = Files.readAllLines(tmp.resolve("stays/13/stays_13101.csv"), StandardCharsets.UTF_8)
				.get(2).split(",", -1);
		String[] leg1 = Files.readAllLines(tmp.resolve("legs/13/legs_13101.csv"), StandardCharsets.UTF_8)
				.get(1).split(",", -1);

		assertEquals("139.7000000", stay2[3]);
		assertEquals("35.6800000", stay2[4]);
		assertEquals(stay2[3], leg1[7]);
		assertEquals(stay2[4], leg1[8]);
	}

	@Test
	public void close_without_commit_writes_nothing(@TempDir Path tmp) throws IOException {
		PersonDay day = new PersonDay(13101000000101L, 23, 0,
				List.of(new Stay(1, HOME, "home", 0, 0L, 86400L)), List.of());
		try (TablesWriter w = new TablesWriter(tmp, "13101")) {
			w.add(day);
		}
		try (Stream<Path> walk = Files.walk(tmp)) {
			assertEquals(0L, walk.filter(Files::isRegularFile).count(),
					"close() without commit() must not leave any file");
		}
	}

	@Test
	public void failed_commit_leaves_no_partial_or_temp_files(@TempDir Path tmp) throws IOException {
		PersonDay d1 = new PersonDay(13101000000101L, 23, 0,
				List.of(new Stay(1, HOME, "home", 0, 0L, 86400L)), List.of());

		Path dupDir = tmp.resolve("dup");
		assertThrows(IllegalArgumentException.class, () -> {
			try (TablesWriter w = new TablesWriter(dupDir, "13101")) {
				w.add(d1);
				w.add(d1);
				w.commit();
			}
		});
		assertFalse(Files.exists(dupDir), "Duplicate-person failure must write nothing");

		// Pre-existing stays file must prevent days/trips/legs from being created and leave no temp files.
		Path conflictDir = tmp.resolve("conflict");
		Path existingStays = conflictDir.resolve("stays/13/stays_13101.csv");
		Files.createDirectories(existingStays.getParent());
		Files.writeString(existingStays, "existing\n", StandardCharsets.UTF_8);

		assertThrows(UncheckedIOException.class, () -> {
			try (TablesWriter w = new TablesWriter(conflictDir, "13101")) {
				w.add(d1);
				w.commit();
			}
		});
		assertEquals("existing\n", Files.readString(existingStays, StandardCharsets.UTF_8));
		try (Stream<Path> walk = Files.walk(conflictDir)) {
			List<Path> remaining = walk.filter(Files::isRegularFile).collect(Collectors.toList());
			assertEquals(List.of(existingStays), remaining,
					"Failed commit must leave no partial final or temporary files");
		}
	}

	@Test
	public void table_files_keep_default_file_permissions(@TempDir Path tmp) throws IOException {
		assumeTrue(tmp.getFileSystem().supportedFileAttributeViews().contains("posix"),
				"POSIX file attribute view not supported on this file system");

		PersonDay day = new PersonDay(13101000000101L, 23, 0,
				List.of(new Stay(1, HOME, "home", 0, 0L, 86400L)), List.of());
		try (TablesWriter w = new TablesWriter(tmp, "13101")) {
			w.add(day);
			w.commit();
		}

		for (String table : new String[]{"days", "stays", "trips", "legs"}) {
			Path tablePath = tmp.resolve(table).resolve("13").resolve(table + "_13101.csv");
			Path refFile = Files.createFile(tablePath.getParent().resolve("mode_ref.tmp"));
			Set<PosixFilePermission> expected = Files.getPosixFilePermissions(refFile);
			Set<PosixFilePermission> actual = Files.getPosixFilePermissions(tablePath);
			assertEquals(expected, actual, "Permissions mismatch for " + tablePath);
		}
	}
}
