package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.ac.ut.csis.pflow.routing4.logic.Dijkstra;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
import jp.ac.ut.csis.pflow.routing4.res.Route;

public class RoadNetworksTest {

	private static String drmRow(
			String gid,
			String src,
			String tgt,
			int lengthM,
			int regcd,
			int rdclasscd,
			double x0,
			double y0,
			double x1,
			double y1) {
		return String.join("\t",
				gid,
				src,
				tgt,
				String.format(Locale.ROOT, "%05d", lengthM),
				"2",
				"2",
				Integer.toString(regcd),
				Integer.toString(rdclasscd),
				String.format(Locale.ROOT, "%.7f", x0),
				String.format(Locale.ROOT, "%.7f", y0),
				String.format(Locale.ROOT, "%.7f", x1),
				String.format(Locale.ROOT, "%.7f", y1),
				String.format(Locale.ROOT, "LINESTRING(%.7f %.7f,%.7f %.7f)", x0, y0, x1, y1))
				+ "\n";
	}

	private static void writeTwoPrefecturesWithBorderNode(Path dir) throws IOException {
		// N_TOKYO (139.7500, 35.7500) --2200m--> N_BORDER (139.7500, 35.7700) in drm_13.tsv
		// N_BORDER (139.7500, 35.7700) --4400m--> N_SAITAMA (139.7500, 35.8100) in drm_11.tsv
		// Also include duplicate border link L_DUP in both files to verify GID deduplication.
		String linkTokyoToBorder = drmRow(
				"L_13_1", "N_TOKYO", "N_BORDER", 2200, 1, 3,
				139.7500000, 35.7500000, 139.7500000, 35.7700000);
		String sharedBorderStub = drmRow(
				"L_SHARED", "N_BORDER", "N_BORDER_EAST", 500, 1, 5,
				139.7500000, 35.7700000, 139.7550000, 35.7700000);
		String linkBorderToSaitama = drmRow(
				"L_11_1", "N_BORDER", "N_SAITAMA", 4400, 1, 3,
				139.7500000, 35.7700000, 139.7500000, 35.8100000);

		Files.writeString(
				dir.resolve("drm_13.tsv"),
				linkTokyoToBorder + sharedBorderStub,
				StandardCharsets.UTF_8);
		Files.writeString(
				dir.resolve("drm_11.tsv"),
				sharedBorderStub + linkBorderToSaitama,
				StandardCharsets.UTF_8);
	}

	@Test
	public void a_route_crosses_the_border(@TempDir Path tmp) throws IOException {
		writeTwoPrefecturesWithBorderNode(tmp);

		Network combined = RoadNetworks.load(tmp, List.of("13", "11"));
		assertEquals(4, combined.nodeCount());
		assertEquals(3, combined.linkCount());

		Node border = combined.getNode("N_BORDER");
		assertNotNull(border);
		assertEquals(3, border.listOutLinks().size(),
				"Border node must join links from both files without duplicating shared GIDs");
		assertSame(border, combined.getLink("L_13_1").getHeadNode());
		assertSame(border, combined.getLink("L_11_1").getTailNode());

		Dijkstra dijkstra = new Dijkstra();
		Route route = dijkstra.getRoute(combined, 139.7501000, 35.7501000, 139.7501000, 35.8099000);
		assertNotNull(route);
		assertEquals(
				List.of("N_TOKYO", "N_BORDER", "N_SAITAMA"),
				route.listNodes().stream().map(Node::getNodeID).collect(Collectors.toList()));
		assertEquals(6600.0, route.getLength(), 1e-6);
	}

	@Test
	public void one_prefecture_alone_finds_no_route_across(@TempDir Path tmp) throws IOException {
		writeTwoPrefecturesWithBorderNode(tmp);

		Network tokyoOnly = RoadNetworks.load(tmp, List.of("13"));
		assertNull(tokyoOnly.getNode("N_SAITAMA"));

		Dijkstra dijkstra = new Dijkstra();
		assertNull(dijkstra.getRoute(tokyoOnly, "N_TOKYO", "N_SAITAMA"));
		// N_SAITAMA at 35.8100 is ~4.4 km north of N_BORDER (35.7700), outside Dijkstra's 3000 m snap radius.
		assertNull(dijkstra.getRoute(tokyoOnly, 139.7501000, 35.7501000, 139.7501000, 35.8099000));
	}

	@Test
	public void a_missing_listed_file_stops_the_run(@TempDir Path tmp) throws IOException {
		writeTwoPrefecturesWithBorderNode(tmp);

		RuntimeException ex = assertThrows(
				RuntimeException.class,
				() -> RoadNetworks.load(tmp, List.of("13", "14")));
		assertTrue(ex.getMessage().contains("drm_14.tsv"),
				"Expected missing file name in error, got: " + ex.getMessage());
	}

	@Test
	public void neighbours_come_from_the_setting() throws IOException {
		Properties prop = new Properties();
		prop.setProperty("road.prefs.13", "11, 12, 13, 14");
		assertEquals(List.of("11", "12", "13", "14"), RoadNetworks.neighbours("13", prop));

		// Unset prefecture defaults to the prefecture itself (two-digit formatted).
		assertEquals(List.of("27"), RoadNetworks.neighbours("27", prop));
		assertEquals(List.of("08"), RoadNetworks.neighbours("8", prop));

		// Bundled config.properties carries road.prefs.13 = 11,12,13,14.
		Properties bundled = new Properties();
		try (InputStream in = RoadNetworksTest.class.getClassLoader().getResourceAsStream("config.properties")) {
			assertNotNull(in, "config.properties must be on classpath");
			bundled.load(in);
		}
		assertEquals(List.of("11", "12", "13", "14"), RoadNetworks.neighbours("13", bundled));

		// Empty or malformed codes in road.prefs.<pref> fail loudly.
		Properties emptyProp = new Properties();
		emptyProp.setProperty("road.prefs.13", "   ");
		assertThrows(IllegalArgumentException.class, () -> RoadNetworks.neighbours("13", emptyProp));

		Properties badCode = new Properties();
		badCode.setProperty("road.prefs.13", "13,99");
		assertThrows(IllegalArgumentException.class, () -> RoadNetworks.neighbours("13", badCode));

		Properties trailingComma = new Properties();
		trailingComma.setProperty("road.prefs.13", "13,");
		assertThrows(IllegalArgumentException.class, () -> RoadNetworks.neighbours("13", trailingComma));
	}

	@Test
	public void oneway_reverse_and_malformed_rows_follow_drm_rules(@TempDir Path tmp) throws IOException {
		// regcd=5 -> oneway in reverse direction (tgt -> src)
		Files.writeString(
				tmp.resolve("drm_13.tsv"),
				drmRow("L_REV", "N_A", "N_B", 800, 5, 3,
						139.7500000, 35.7500000, 139.7500000, 35.7580000),
				StandardCharsets.UTF_8);
		Network net = RoadNetworks.load(tmp, List.of("13"));
		Dijkstra dijkstra = new Dijkstra();
		assertNull(dijkstra.getRoute(net, "N_A", "N_B"), "regcd=5 must forbid N_A -> N_B");
		Route rev = dijkstra.getRoute(net, "N_B", "N_A");
		assertNotNull(rev, "regcd=5 must allow N_B -> N_A");
		assertEquals(800.0, rev.getLength(), 1e-6);

		// Malformed row stops load naming file and line.
		Path badDir = tmp.resolve("bad");
		Files.createDirectories(badDir);
		Files.writeString(
				badDir.resolve("drm_13.tsv"),
				"L_BAD\tN_A\tN_B\tnot_an_int\t2\t2\t1\t3\t139.75\t35.75\t139.76\t35.76\tLINESTRING(139.75 35.75,139.76 35.76)\n",
				StandardCharsets.UTF_8);
		IllegalArgumentException bad = assertThrows(
				IllegalArgumentException.class,
				() -> RoadNetworks.load(badDir, List.of("13")));
		assertTrue(bad.getMessage().contains("drm_13.tsv") && bad.getMessage().contains("line 1"),
				"Expected file and line in parse failure, got: " + bad.getMessage());
	}

	private static void assertLoadStops(Path dir, List<String> prefs, String... expectedInMessage) {
		RuntimeException ex = assertThrows(RuntimeException.class, () -> RoadNetworks.load(dir, prefs));
		for (String part : expectedInMessage) {
			assertTrue(ex.getMessage().contains(part), "Expected '" + part + "' in: " + ex.getMessage());
		}
	}

	@Test
	public void a_repeated_gid_that_disagrees_stops_the_load(@TempDir Path tmp) throws IOException {
		String tokyoLink = drmRow("L_13_1", "N_TOKYO", "N_BORDER", 2200, 1, 3,
				139.7500000, 35.7500000, 139.7500000, 35.7700000);
		String shared = drmRow("L_SHARED", "N_BORDER", "N_BORDER_EAST", 500, 1, 5,
				139.7500000, 35.7700000, 139.7550000, 35.7700000);

		// Other endpoints under the same GID.
		Path otherEnds = tmp.resolve("other_ends");
		Files.createDirectories(otherEnds);
		Files.writeString(otherEnds.resolve("drm_13.tsv"), tokyoLink + shared, StandardCharsets.UTF_8);
		Files.writeString(otherEnds.resolve("drm_11.tsv"),
				drmRow("L_SHARED", "N_BORDER", "N_ELSEWHERE", 500, 1, 5,
						139.7500000, 35.7700000, 139.7550000, 35.7700000),
				StandardCharsets.UTF_8);
		assertLoadStops(otherEnds, List.of("13", "11"),
				"L_SHARED", "N_ELSEWHERE", "drm_13.tsv at line 2", "drm_11.tsv at line 1");

		// Same endpoints, another length.
		Path otherLength = tmp.resolve("other_length");
		Files.createDirectories(otherLength);
		Files.writeString(otherLength.resolve("drm_13.tsv"), tokyoLink + shared, StandardCharsets.UTF_8);
		Files.writeString(otherLength.resolve("drm_11.tsv"),
				drmRow("L_SHARED", "N_BORDER", "N_BORDER_EAST", 650, 1, 5,
						139.7500000, 35.7700000, 139.7550000, 35.7700000),
				StandardCharsets.UTF_8);
		assertLoadStops(otherLength, List.of("13", "11"),
				"L_SHARED", "650", "500", "drm_13.tsv at line 2", "drm_11.tsv at line 1");
	}

	@Test
	public void a_repeated_node_id_at_another_place_stops_the_load(@TempDir Path tmp) throws IOException {
		String tokyoLink = drmRow("L_13_1", "N_TOKYO", "N_BORDER", 2200, 1, 3,
				139.7500000, 35.7500000, 139.7500000, 35.7700000);

		// Across files: N_BORDER put ~900 m east in drm_11.tsv.
		Path across = tmp.resolve("across");
		Files.createDirectories(across);
		Files.writeString(across.resolve("drm_13.tsv"), tokyoLink, StandardCharsets.UTF_8);
		Files.writeString(across.resolve("drm_11.tsv"),
				drmRow("L_11_1", "N_BORDER", "N_SAITAMA", 4400, 1, 3,
						139.7600000, 35.7700000, 139.7600000, 35.8100000),
				StandardCharsets.UTF_8);
		assertLoadStops(across, List.of("13", "11"),
				"N_BORDER", "drm_13.tsv at line 1", "drm_11.tsv at line 1");

		// Within one file.
		Path within = tmp.resolve("within");
		Files.createDirectories(within);
		Files.writeString(within.resolve("drm_13.tsv"), tokyoLink
				+ drmRow("L_13_2", "N_SHINJUKU", "N_TOKYO", 3000, 1, 3,
						139.7000000, 35.6900000, 139.7400000, 35.7500000),
				StandardCharsets.UTF_8);
		assertLoadStops(within, List.of("13"), "N_TOKYO", "drm_13.tsv at line 1", "drm_13.tsv at line 2");

		// A copy 0.0000001 degree (~1 cm) off, the last printed digit, still joins.
		Path close = tmp.resolve("close");
		Files.createDirectories(close);
		Files.writeString(close.resolve("drm_13.tsv"), tokyoLink, StandardCharsets.UTF_8);
		Files.writeString(close.resolve("drm_11.tsv"),
				drmRow("L_11_1", "N_BORDER", "N_SAITAMA", 4400, 1, 3,
						139.7500001, 35.7700001, 139.7500000, 35.8100000),
				StandardCharsets.UTF_8);
		Network joined = RoadNetworks.load(close, List.of("13", "11"));
		assertEquals(3, joined.nodeCount());
		assertSame(joined.getLink("L_13_1").getHeadNode(), joined.getLink("L_11_1").getTailNode());
	}
}
