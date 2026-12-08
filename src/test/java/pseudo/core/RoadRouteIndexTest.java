package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import jp.ac.ut.csis.pflow.routing4.res.Link;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;

public class RoadRouteIndexTest {

	private static final int SIDE = 4;

	/** A 4 x 4 grid, 0.01 degree apart, with integer link lengths at or above the true distance; two links one-way. */
	private static Network grid(List<Link> extra) {
		Network net = new Network(true, false);
		Node[][] n = new Node[SIDE][SIDE];
		for (int i = 0; i < SIDE; i++) {
			for (int j = 0; j < SIDE; j++) {
				n[i][j] = new Node(String.format("N%d%d", i, j), 139.7000000 + 0.01 * i, 35.6600000 + 0.01 * j);
			}
		}
		int k = 0;
		for (int i = 0; i < SIDE; i++) {
			for (int j = 0; j < SIDE; j++) {
				if (i + 1 < SIDE) {
					addLink(net, "H" + i + j, n[i][j], n[i + 1][j], 37 * (k++ % 5), k % 7 == 0);
				}
				if (j + 1 < SIDE) {
					addLink(net, "V" + i + j, n[i][j], n[i][j + 1], 41 * (k++ % 4), k % 9 == 0);
				}
			}
		}
		for (Link l : extra) {
			net.addLink(l);
		}
		return net;
	}

	private static void addLink(Network net, String id, Node a, Node b, int detourM, boolean oneway) {
		double len = Math.ceil(DistanceUtils.distance(a, b)) + detourM;
		net.addLink(new Link(id, a, b, len, len, len, oneway));
	}

	/** Independent all-pairs shortest lengths (Floyd-Warshall) on the directed graph of {@code net}. */
	private static double[][] allPairs(List<Node> nodes, Network net) {
		int n = nodes.size();
		Map<String, Integer> idx = new HashMap<>();
		for (int i = 0; i < n; i++) {
			idx.put(nodes.get(i).getNodeID(), Integer.valueOf(i));
		}
		double[][] d = new double[n][n];
		for (double[] row : d) {
			Arrays.fill(row, Double.POSITIVE_INFINITY);
		}
		for (int i = 0; i < n; i++) {
			d[i][i] = 0.0;
		}
		for (Link l : net.listLinks()) {
			int u = idx.get(l.getTailNode().getNodeID()).intValue();
			int v = idx.get(l.getHeadNode().getNodeID()).intValue();
			d[u][v] = Math.min(d[u][v], l.getLength());
			if (!l.isOneWay()) {
				d[v][u] = Math.min(d[v][u], l.getLength());
			}
		}
		for (int m = 0; m < n; m++) {
			for (int i = 0; i < n; i++) {
				for (int j = 0; j < n; j++) {
					if (d[i][m] + d[m][j] < d[i][j]) {
						d[i][j] = d[i][m] + d[m][j];
					}
				}
			}
		}
		return d;
	}

	private static int assertRoutesExact(Network net, RoadRouteIndex index) {
		List<Node> nodes = new ArrayList<>(net.listNodes());
		double[][] expected = allPairs(nodes, net);
		int routed = 0;
		for (int i = 0; i < nodes.size(); i++) {
			for (int j = 0; j < nodes.size(); j++) {
				Node a = nodes.get(i);
				Node b = nodes.get(j);
				Double got = index.routeDistanceM(a.getLon(), a.getLat(), b.getLon(), b.getLat(), 50.0);
				if (Double.isInfinite(expected[i][j])) {
					assertNull(got, "Expected no route " + a.getNodeID() + " -> " + b.getNodeID());
				} else {
					assertNotNull(got, "Expected a route " + a.getNodeID() + " -> " + b.getNodeID());
					assertEquals(expected[i][j], got.doubleValue(), 1e-6,
							"Route length " + a.getNodeID() + " -> " + b.getNodeID());
					routed++;
				}
			}
		}
		return routed;
	}

	@Test
	public void the_heuristic_scale_stays_near_one_on_a_normal_grid() {
		Network net = grid(List.of());
		RoadRouteIndex index = RoadRouteIndex.of(net);

		assertTrue(index.heuristicScale() > 0.99, "Scale " + index.heuristicScale());
		assertNull(index.heuristicScaleWarning());
		assertTrue(assertRoutesExact(net, index) > 200);
	}

	@Test
	public void one_link_of_about_zero_length_is_warned_about_and_routes_stay_exact() {
		// BAD joins two distinct nodes ~900 m apart with a length of 0.5 m.
		Node a = new Node("N00", 139.7000000, 35.6600000);
		Node b = new Node("N10", 139.7100000, 35.6600000);
		Network net = grid(List.of(new Link("BAD", a, b, 0.5, 0.5, 0.5, false)));
		RoadRouteIndex index = RoadRouteIndex.of(net);

		assertTrue(index.heuristicScale() < 0.001, "Scale " + index.heuristicScale());
		String warning = index.heuristicScaleWarning();
		assertNotNull(warning, "Expected a warning naming the link that set the scale");
		assertTrue(warning.contains("BAD"), warning);
		assertTrue(warning.contains("N00") && warning.contains("N10"), warning);
		assertTrue(warning.contains("0.5 m"), warning);
		assertTrue(warning.contains(String.format(java.util.Locale.ROOT, "%.6f", index.heuristicScale())), warning);
		assertTrue(assertRoutesExact(net, index) > 200);
	}

	@Test
	public void a_trip_kept_on_straight_line_timing_says_why() {
		// Island I1-I2 ~2.7 km east of the grid, joined to nothing else.
		// Spur S1 hangs below N00 on a one-way link N00 -> S1: same road piece, but S1 cannot get back.
		Node i1 = new Node("I1", 139.7600000, 35.6600000);
		Node i2 = new Node("I2", 139.7650000, 35.6600000);
		Node n00 = new Node("N00", 139.7000000, 35.6600000);
		Node s1 = new Node("S1", 139.7000000, 35.6500000);
		Network net = grid(List.of(
				new Link("ISLAND", i1, i2, 460.0, 460.0, 460.0, false),
				new Link("SPUR", n00, s1, 1200.0, 1200.0, 1200.0, true)));
		RoadRouteIndex index = RoadRouteIndex.of(net);

		// Routed: grid corner to grid corner, and grid to spur along the one-way link.
		RoadRouteIndex.Outcome ok = index.route(139.7000000, 35.6600000, 139.7300000, 35.6900000, 50.0);
		assertNotNull(ok.routeM());
		assertNull(ok.fallbackNote());
		RoadRouteIndex.Outcome down = index.route(139.7000000, 35.6600000, 139.7000000, 35.6500000, 50.0);
		assertEquals(1200.0, down.routeM().doubleValue(), 1e-9);
		assertNull(down.fallbackNote());

		// An end with no road node within the search distance.
		RoadRouteIndex.Outcome beyond = index.route(139.7000000, 35.6600000, 139.8000000, 35.8000000, 50.0);
		assertNull(beyond.routeM());
		assertEquals(RoadRouteIndex.NOTE_BEYOND_SNAP, beyond.fallbackNote());
		assertEquals(RoadRouteIndex.NOTE_BEYOND_SNAP,
				index.route(139.8000000, 35.8000000, 139.7000000, 35.6600000, 50.0).fallbackNote());

		// Both ends snapped, but onto different road pieces (either direction).
		RoadRouteIndex.Outcome island = index.route(139.7100000, 35.6700000, 139.7600000, 35.6600000, 50.0);
		assertNull(island.routeM());
		assertEquals(RoadRouteIndex.NOTE_ISLAND, island.fallbackNote());
		assertEquals(RoadRouteIndex.NOTE_ISLAND,
				index.route(139.7650000, 35.6600000, 139.7000000, 35.6600000, 50.0).fallbackNote());

		// Same road piece, no directed path: back up the one-way spur.
		RoadRouteIndex.Outcome up = index.route(139.7000000, 35.6500000, 139.7000000, 35.6600000, 50.0);
		assertNull(up.routeM());
		assertEquals(RoadRouteIndex.NOTE_NO_ROUTE, up.fallbackNote());

		// routeDistanceM agrees with route().routeM().
		assertNull(index.routeDistanceM(139.7650000, 35.6600000, 139.7000000, 35.6600000, 50.0));
		assertEquals(1200.0,
				index.routeDistanceM(139.7000000, 35.6600000, 139.7000000, 35.6500000, 50.0).doubleValue(), 1e-9);
	}
}
