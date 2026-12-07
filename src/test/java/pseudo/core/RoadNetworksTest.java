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
}
