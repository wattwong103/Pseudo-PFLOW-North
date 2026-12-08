package pseudo.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import jp.ac.ut.csis.pflow.routing4.res.Link;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;

/**
 * Immutable, thread-safe spatial node index and exact admissible-A* road shortest-path engine
 * for V3.3 Stage S3 Task 11 ({@code road.time = true}).
 *
 * <p>Stores the road graph in compact primitive CSR arrays without retaining or mutating
 * {@code routing4} {@link Node}s, breaks equal-distance nearest-node ties deterministically by
 * sorted node ID, derives a provably consistent lower-bound planar heuristic scale across all
 * edges at construction time so A* shortest-path lengths are exact, reuses thread-local
 * generation-stamped workspaces with zero per-query heap allocation, and caches pairwise
 * network distances across threads.
 */
public final class RoadRouteIndex {

	public static final String ROAD_TIME_KEY = "road.time";
	public static final String ROAD_SEARCH_DISTANCE_KEY = "road.search.distance";
	public static final double DEFAULT_SEARCH_DISTANCE_M = 3000.0;

	/** Note for a trip kept on straight-line timing because an end has no road node within the search distance. */
	public static final String NOTE_BEYOND_SNAP = "road_beyond_snap";
	/** Note for a trip kept on straight-line timing because its two road nodes lie in different road pieces. */
	public static final String NOTE_ISLAND = "road_island";
	/** Note for a trip kept on straight-line timing because no directed road path joins its two road nodes. */
	public static final String NOTE_NO_ROUTE = "road_no_route";

	private static final double CELL_DEG = 0.01; // ~1 km grid cells
	private static final double MIN_M_PER_DEG_LAT = 110_500.0;
	private static final int MAX_CACHE_ENTRIES = 2_000_000;
	private static final Double UNREACHABLE = Double.valueOf(-1.0);
	// Below this scale A* searches almost as widely as Dijkstra; the link that set it is named in a warning.
	static final double HEURISTIC_SCALE_WARN_BELOW = 0.5;

	private final int nodeCount;
	private final double[] nodeLons;
	private final double[] nodeLats;
	private final Map<Long, int[]> grid;

	// Immutable CSR directed graph
	private final int[] head;
	private final int[] to;
	private final int[] next;
	private final double[] edgeLen;
	// Weakly connected road piece of each node (link direction ignored), labelled by its smallest node index
	private final int[] component;

	// Exact consistent planar heuristic parameters
	private final double mPerDegLonMin;
	private final double heuristicScale;
	private final String heuristicScaleWarning;

	private final ThreadLocal<SearchWorkspace> workspaces;
	private final ConcurrentHashMap<Long, Double> pairCache = new ConcurrentHashMap<>(65_536);

	/**
	 * Result of one road routing: {@code routeM} when a route was found, otherwise the note
	 * ({@link #NOTE_BEYOND_SNAP}, {@link #NOTE_ISLAND} or {@link #NOTE_NO_ROUTE}) that says why not.
	 */
	public static final class Outcome {
		private static final Outcome BEYOND_SNAP = new Outcome(null, NOTE_BEYOND_SNAP);
		private static final Outcome ISLAND = new Outcome(null, NOTE_ISLAND);
		private static final Outcome NO_ROUTE = new Outcome(null, NOTE_NO_ROUTE);

		private final Double routeM;
		private final String fallbackNote;

		private Outcome(Double routeM, String fallbackNote) {
			this.routeM = routeM;
			this.fallbackNote = fallbackNote;
		}

		/** {@code route_m} in metres, or {@code null} when the trip keeps straight-line timing. */
		public Double routeM() {
			return routeM;
		}

		/** The note naming why no route was found, or {@code null} when {@link #routeM()} is set. */
		public String fallbackNote() {
			return fallbackNote;
		}
	}

	private static final class SearchWorkspace {
		final double[] gCost;
		final int[] stamp;
		int generation;
		int[] heapNodes;
		double[] heapF;
		double[] heapG;

		SearchWorkspace(int nodeCount) {
			this.gCost = new double[nodeCount];
			this.stamp = new int[nodeCount];
			this.generation = 0;
			int initHeap = Math.min(Math.max(256, nodeCount), 4096);
			this.heapNodes = new int[initHeap];
			this.heapF = new double[initHeap];
			this.heapG = new double[initHeap];
		}

		int nextGeneration() {
			int g = ++generation;
			if (g <= 0) {
				Arrays.fill(stamp, 0);
				generation = 1;
				return 1;
			}
			return g;
		}

		void ensureHeapCapacity(int needed) {
			if (needed > heapNodes.length) {
				int nextCap = heapNodes.length * 2;
				heapNodes = Arrays.copyOf(heapNodes, nextCap);
				heapF = Arrays.copyOf(heapF, nextCap);
				heapG = Arrays.copyOf(heapG, nextCap);
			}
		}
	}

	/** Names a directed edge for a warning (link ID and node IDs), looked up only when a warning is written. */
	private interface EdgeNamer {
		String name(int from, int to, double length);
	}

	private RoadRouteIndex(
			double[] nodeLons,
			double[] nodeLats,
			int[] edgeFrom,
			int[] edgeTo,
			double[] edgeWeight,
			int edgeCount,
			EdgeNamer edgeNamer) {
		this.nodeCount = nodeLons.length;
		this.nodeLons = nodeLons;
		this.nodeLats = nodeLats;

		double maxAbsLat = 0.0;
		Map<Long, List<Integer>> buckets = new HashMap<>(Math.max(16, nodeCount / 32));
		for (int i = 0; i < nodeCount; i++) {
			double absLat = Math.abs(nodeLats[i]);
			if (absLat > maxAbsLat) {
				maxAbsLat = absLat;
			}
			long cell = packCell(cellCoord(nodeLons[i]), cellCoord(nodeLats[i]));
			buckets.computeIfAbsent(cell, k -> new ArrayList<>()).add(Integer.valueOf(i));
		}

		Map<Long, int[]> builtGrid = new HashMap<>(buckets.size() * 2);
		for (Map.Entry<Long, List<Integer>> e : buckets.entrySet()) {
			List<Integer> list = e.getValue();
			int[] arr = new int[list.size()];
			for (int i = 0; i < list.size(); i++) {
				arr[i] = list.get(i).intValue();
			}
			builtGrid.put(e.getKey(), arr);
		}
		this.grid = Collections.unmodifiableMap(builtGrid);

		this.mPerDegLonMin = Math.max(
				1000.0,
				111_100.0 * Math.cos(Math.toRadians(Math.min(89.9, maxAbsLat))));

		this.head = new int[nodeCount];
		Arrays.fill(this.head, -1);
		this.to = new int[edgeCount];
		this.next = new int[edgeCount];
		this.edgeLen = new double[edgeCount];

		double minRatio = 1.0;
		int worstEdge = -1;
		double worstPlanar = 0.0;
		for (int e = 0; e < edgeCount; e++) {
			int u = edgeFrom[e];
			int v = edgeTo[e];
			double len = edgeWeight[e];
			this.to[e] = v;
			this.edgeLen[e] = len;
			this.next[e] = this.head[u];
			this.head[u] = e;

			double dx = (nodeLons[u] - nodeLons[v]) * this.mPerDegLonMin;
			double dy = (nodeLats[u] - nodeLats[v]) * MIN_M_PER_DEG_LAT;
			double planar = Math.hypot(dx, dy);
			if (planar > 1e-6) {
				double ratio = len / planar;
				if (ratio < minRatio) {
					minRatio = ratio;
					worstEdge = e;
					worstPlanar = planar;
				}
			}
		}
		this.heuristicScale = Math.max(0.0, Math.min(1.0, minRatio * 0.999999));
		if (this.heuristicScale < HEURISTIC_SCALE_WARN_BELOW && worstEdge >= 0) {
			double worstLen = edgeWeight[worstEdge];
			this.heuristicScaleWarning = String.format(Locale.ROOT,
					"RoadRouteIndex: A* heuristic scale %.6f (below %.1f) set by road link %s: length %.1f m"
							+ " over a planar chord of %.1f m. Routes stay exact, but each uncached search"
							+ " visits nearly as many nodes as Dijkstra.",
					this.heuristicScale, HEURISTIC_SCALE_WARN_BELOW,
					edgeNamer.name(edgeFrom[worstEdge], edgeTo[worstEdge], worstLen), worstLen, worstPlanar);
			System.err.println("WARNING " + this.heuristicScaleWarning);
		} else {
			this.heuristicScaleWarning = null;
		}
		this.component = weakComponents(nodeCount, edgeFrom, edgeTo, edgeCount);
		final int nNodes = this.nodeCount;
		this.workspaces = ThreadLocal.withInitial(() -> new SearchWorkspace(nNodes));
	}

	private static int[] weakComponents(int nodeCount, int[] edgeFrom, int[] edgeTo, int edgeCount) {
		int[] parent = new int[nodeCount];
		for (int i = 0; i < nodeCount; i++) {
			parent[i] = i;
		}
		for (int e = 0; e < edgeCount; e++) {
			int a = findRoot(parent, edgeFrom[e]);
			int b = findRoot(parent, edgeTo[e]);
			if (a != b) {
				parent[Math.max(a, b)] = Math.min(a, b);
			}
		}
		for (int i = 0; i < nodeCount; i++) {
			parent[i] = findRoot(parent, i);
		}
		return parent;
	}

	private static int findRoot(int[] parent, int x) {
		int root = x;
		while (parent[root] != root) {
			root = parent[root];
		}
		while (parent[x] != root) {
			int next = parent[x];
			parent[x] = root;
			x = next;
		}
		return root;
	}

	private static int cellCoord(double deg) {
		return (int) Math.floor(deg / CELL_DEG);
	}

	private static long packCell(int gx, int gy) {
		return (((long) gx) << 32) | (gy & 0xffffffffL);
	}

	/**
	 * Resolve boolean setting {@code road.time} (default {@code false}).
	 * Rejects any non-empty value other than {@code true} or {@code false}.
	 */
	public static boolean resolveRoadTimeEnabled(Properties prop) {
		if (prop == null) {
			return false;
		}
		String raw = prop.getProperty(ROAD_TIME_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			return false;
		}
		String lower = raw.trim().toLowerCase(Locale.ROOT);
		if ("true".equals(lower)) {
			return true;
		}
		if ("false".equals(lower)) {
			return false;
		}
		throw new IllegalArgumentException(
				"Setting " + ROAD_TIME_KEY + " must be 'true' or 'false', got '" + raw + "'");
	}

	/**
	 * Resolve {@code road.search.distance} in metres (default {@code 3000.0}).
	 */
	public static double resolveSearchDistanceM(Properties prop) {
		if (prop == null) {
			return DEFAULT_SEARCH_DISTANCE_M;
		}
		String raw = prop.getProperty(ROAD_SEARCH_DISTANCE_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			return DEFAULT_SEARCH_DISTANCE_M;
		}
		final double val;
		try {
			val = Double.parseDouble(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(
					"Setting " + ROAD_SEARCH_DISTANCE_KEY + " must be a positive finite number, got '" + raw + "'", e);
		}
		if (!Double.isFinite(val) || val <= 0.0) {
			throw new IllegalArgumentException(
					"Setting " + ROAD_SEARCH_DISTANCE_KEY + " must be > 0 and finite, got " + val);
		}
		return val;
	}

	/**
	 * Build an immutable {@link RoadRouteIndex} from a loaded {@link Network}.
	 */
	public static RoadRouteIndex of(Network network) {
		Objects.requireNonNull(network, "network");
		List<Node> nodes = new ArrayList<>(network.listNodes());
		nodes.sort(Comparator.comparing(Node::getNodeID));

		int n = nodes.size();
		double[] lons = new double[n];
		double[] lats = new double[n];
		Map<String, Integer> idxMap = new HashMap<>(Math.max(16, (int) (n / 0.75f) + 1));
		for (int i = 0; i < n; i++) {
			Node nd = nodes.get(i);
			lons[i] = nd.getLon();
			lats[i] = nd.getLat();
			idxMap.put(nd.getNodeID(), Integer.valueOf(i));
		}

		List<Link> links = new ArrayList<>(network.listLinks());
		links.sort(Comparator.comparing(Link::getLinkID));

		int cap = Math.max(16, links.size() * 2);
		int[] fromArr = new int[cap];
		int[] toArr = new int[cap];
		double[] wArr = new double[cap];
		int eCount = 0;

		for (Link link : links) {
			Integer uObj = idxMap.get(link.getTailNode().getNodeID());
			Integer vObj = idxMap.get(link.getHeadNode().getNodeID());
			if (uObj == null || vObj == null) {
				continue;
			}
			double len = link.getLength();
			if (!Double.isFinite(len) || len < 0.0) {
				throw new IllegalArgumentException(
						"Invalid road link length " + len + " on link " + link.getLinkID());
			}
			if (eCount + 2 > fromArr.length) {
				int nextCap = fromArr.length * 2;
				fromArr = Arrays.copyOf(fromArr, nextCap);
				toArr = Arrays.copyOf(toArr, nextCap);
				wArr = Arrays.copyOf(wArr, nextCap);
			}
			int u = uObj.intValue();
			int v = vObj.intValue();
			fromArr[eCount] = u;
			toArr[eCount] = v;
			wArr[eCount] = len;
			eCount++;

			if (!link.isOneWay()) {
				fromArr[eCount] = v;
				toArr[eCount] = u;
				wArr[eCount] = len;
				eCount++;
			}
		}

		return new RoadRouteIndex(lons, lats, fromArr, toArr, wArr, eCount, (from, to, length) -> {
			String fromId = nodes.get(from).getNodeID();
			String toId = nodes.get(to).getNodeID();
			for (Link link : links) {
				String tail = link.getTailNode().getNodeID();
				String head = link.getHeadNode().getNodeID();
				boolean forward = tail.equals(fromId) && head.equals(toId);
				boolean backward = !link.isOneWay() && tail.equals(toId) && head.equals(fromId);
				if ((forward || backward) && link.getLength() == length) {
					return link.getLinkID() + " (node " + fromId + " -> node " + toId + ")";
				}
			}
			return "(node " + fromId + " -> node " + toId + ")";
		});
	}

	public int nodeCount() {
		return nodeCount;
	}

	double heuristicScale() {
		return heuristicScale;
	}

	String heuristicScaleWarning() {
		return heuristicScaleWarning;
	}

	/**
	 * Exact nearest road node index within {@code maxSnapM} metres (inclusive), breaking exact
	 * distance ties deterministically by sorted node ID index, or {@code -1} if none lies within reach.
	 */
	public int nearestNodeIndex(double lon, double lat, double maxSnapM) {
		if (!Double.isFinite(maxSnapM) || maxSnapM < 0.0) {
			throw new IllegalArgumentException("maxSnapM must be non-negative and finite, got " + maxSnapM);
		}
		if (nodeCount == 0) {
			return -1;
		}
		double dLat = maxSnapM / 110_000.0 + 1e-6;
		double cosLat = Math.cos(Math.toRadians(Math.min(89.9, Math.abs(lat) + dLat)));
		double dLon = maxSnapM / Math.max(1000.0, 111_000.0 * cosLat) + 1e-6;

		int gxMin = cellCoord(lon - dLon);
		int gxMax = cellCoord(lon + dLon);
		int gyMin = cellCoord(lat - dLat);
		int gyMax = cellCoord(lat + dLat);

		int bestIdx = -1;
		double bestDist = Double.POSITIVE_INFINITY;
		for (int gx = gxMin; gx <= gxMax; gx++) {
			for (int gy = gyMin; gy <= gyMax; gy++) {
				int[] bucket = grid.get(packCell(gx, gy));
				if (bucket == null) {
					continue;
				}
				for (int idx : bucket) {
					double d = DistanceUtils.distance(lon, lat, nodeLons[idx], nodeLats[idx]);
					if (d <= maxSnapM) {
						if (bestIdx < 0 || d < bestDist || (d == bestDist && idx < bestIdx)) {
							bestDist = d;
							bestIdx = idx;
						}
					}
				}
			}
		}
		return bestIdx;
	}

	/**
	 * Compute {@code route_m} = straight-line stretch from origin to nearest road node
	 * + shortest network route length + straight-line stretch from destination's road node
	 * to destination, or {@code null} when either endpoint has no road node within
	 * {@code maxSnapM} metres or no directed road path connects the two nodes.
	 */
	public Double routeDistanceM(
			double origLon,
			double origLat,
			double destLon,
			double destLat,
			double maxSnapM) {
		return route(origLon, origLat, destLon, destLat, maxSnapM).routeM();
	}

	/**
	 * As {@link #routeDistanceM}, also naming why no route was found: {@link #NOTE_BEYOND_SNAP} when either end has
	 * no road node within {@code maxSnapM}, {@link #NOTE_ISLAND} when the two road nodes lie in different weakly
	 * connected road pieces, and {@link #NOTE_NO_ROUTE} when they share a piece but no directed path joins them.
	 */
	public Outcome route(
			double origLon,
			double origLat,
			double destLon,
			double destLat,
			double maxSnapM) {
		int u = nearestNodeIndex(origLon, origLat, maxSnapM);
		if (u < 0) {
			return Outcome.BEYOND_SNAP;
		}
		int v = nearestNodeIndex(destLon, destLat, maxSnapM);
		if (v < 0) {
			return Outcome.BEYOND_SNAP;
		}
		double stretch1 = DistanceUtils.distance(origLon, origLat, nodeLons[u], nodeLats[u]);
		double stretch2 = DistanceUtils.distance(nodeLons[v], nodeLats[v], destLon, destLat);
		if (u == v) {
			return new Outcome(Double.valueOf(stretch1 + stretch2), null);
		}
		if (component[u] != component[v]) {
			return Outcome.ISLAND;
		}
		Double netLen = shortestNetworkLength(u, v);
		if (netLen == null) {
			return Outcome.NO_ROUTE;
		}
		return new Outcome(Double.valueOf(stretch1 + netLen.doubleValue() + stretch2), null);
	}

	private Double shortestNetworkLength(int src, int dst) {
		if (src == dst) {
			return Double.valueOf(0.0);
		}
		long key = (((long) src) << 32) | (dst & 0xffffffffL);
		Double cached = pairCache.get(key);
		if (cached == null) {
			double computed = runAStar(src, dst);
			cached = computed < 0.0 ? UNREACHABLE : Double.valueOf(computed);
			if (pairCache.size() < MAX_CACHE_ENTRIES) {
				pairCache.putIfAbsent(key, cached);
			}
		}
		return cached.doubleValue() < 0.0 ? null : cached;
	}

	private double heuristic(int u, double dstLon, double dstLat) {
		if (heuristicScale <= 0.0) {
			return 0.0;
		}
		double dx = (nodeLons[u] - dstLon) * mPerDegLonMin;
		double dy = (nodeLats[u] - dstLat) * MIN_M_PER_DEG_LAT;
		return heuristicScale * Math.hypot(dx, dy);
	}

	private double runAStar(int src, int dst) {
		SearchWorkspace ws = workspaces.get();
		int gen = ws.nextGeneration();
		double[] gCost = ws.gCost;
		int[] stamp = ws.stamp;

		double dstLon = nodeLons[dst];
		double dstLat = nodeLats[dst];

		stamp[src] = gen;
		gCost[src] = 0.0;

		ws.heapNodes[0] = src;
		ws.heapG[0] = 0.0;
		ws.heapF[0] = heuristic(src, dstLon, dstLat);
		int heapSize = 1;

		while (heapSize > 0) {
			int u = ws.heapNodes[0];
			double g = ws.heapG[0];
			heapSize--;
			if (heapSize > 0) {
				int lastNode = ws.heapNodes[heapSize];
				double lastF = ws.heapF[heapSize];
				double lastG = ws.heapG[heapSize];
				int idx = 0;
				int half = heapSize >>> 1;
				while (idx < half) {
					int left = (idx << 1) + 1;
					int right = left + 1;
					int child = left;
					if (right < heapSize && (ws.heapF[right] < ws.heapF[left]
							|| (ws.heapF[right] == ws.heapF[left] && ws.heapNodes[right] < ws.heapNodes[left]))) {
						child = right;
					}
					if (lastF < ws.heapF[child]
							|| (lastF == ws.heapF[child] && lastNode <= ws.heapNodes[child])) {
						break;
					}
					ws.heapNodes[idx] = ws.heapNodes[child];
					ws.heapF[idx] = ws.heapF[child];
					ws.heapG[idx] = ws.heapG[child];
					idx = child;
				}
				ws.heapNodes[idx] = lastNode;
				ws.heapF[idx] = lastF;
				ws.heapG[idx] = lastG;
			}

			if (g > gCost[u]) {
				continue;
			}
			if (u == dst) {
				return g;
			}

			for (int e = head[u]; e != -1; e = next[e]) {
				int w = to[e];
				double ng = g + edgeLen[e];
				if (stamp[w] != gen || ng < gCost[w]) {
					stamp[w] = gen;
					gCost[w] = ng;
					double nf = ng + heuristic(w, dstLon, dstLat);
					ws.ensureHeapCapacity(heapSize + 1);
					int idx = heapSize++;
					while (idx > 0) {
						int parent = (idx - 1) >>> 1;
						if (ws.heapF[parent] < nf
								|| (ws.heapF[parent] == nf && ws.heapNodes[parent] <= w)) {
							break;
						}
						ws.heapNodes[idx] = ws.heapNodes[parent];
						ws.heapF[idx] = ws.heapF[parent];
						ws.heapG[idx] = ws.heapG[parent];
						idx = parent;
					}
					ws.heapNodes[idx] = w;
					ws.heapF[idx] = nf;
					ws.heapG[idx] = ng;
				}
			}
		}
		return -1.0;
	}
}
