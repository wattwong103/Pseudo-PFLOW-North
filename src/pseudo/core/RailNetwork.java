package pseudo.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import jp.ac.ut.csis.pflow.routing4.loader.CsvRailwayLoader;
import jp.ac.ut.csis.pflow.routing4.loader.ICsvNetworkLoader;
import jp.ac.ut.csis.pflow.routing4.loader.NetworkLoadingException;
import jp.ac.ut.csis.pflow.routing4.res.Link;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;

/**
 * Thread-safe, deterministic rail network shortest-path distance index (V3.3 Stage S3 Task 10).
 *
 * <p>Resolves station {@link Node}s either by matching node ID at identical coordinates or by
 * snapping within {@link #STATION_SNAP_MAX_M} metres (handling {@code base_station.csv} sequential
 * station IDs that differ from {@code railnetwork.tsv} node IDs), computes exact shortest-path
 * track length on an immutable CSR graph without mutating {@code routing4} {@link Node}s, and
 * caches pairwise distances across threads.
 */
public final class RailNetwork {

	public static final double STATION_SNAP_MAX_M = 3000.0;
	private static final double ID_COORD_MATCH_TOL_M = 1.0;
	private static final double CELL_DEG = 0.02; // ~2 km grid cells
	private static final int MAX_CACHE_ENTRIES = 2_000_000;
	private static final Double UNREACHABLE = Double.valueOf(-1.0);

	private final int nodeCount;
	private final String[] nodeIds;
	private final double[] nodeLons;
	private final double[] nodeLats;
	private final Map<String, Integer> idToIdx;
	private final Map<Long, int[]> grid;

	// Immutable CSR adjacency list
	private final int[] head;
	private final int[] to;
	private final int[] next;
	private final double[] edgeLen;

	private final ConcurrentHashMap<Long, Double> pairCache = new ConcurrentHashMap<>();
	private final int maxCacheEntries;

	private RailNetwork(
			int maxCacheEntries,
			String[] nodeIds,
			double[] nodeLons,
			double[] nodeLats,
			int[] edgeFrom,
			int[] edgeTo,
			double[] edgeWeight,
			int edgeCount) {
		this.maxCacheEntries = maxCacheEntries;
		this.nodeCount = nodeIds.length;
		this.nodeIds = nodeIds;
		this.nodeLons = nodeLons;
		this.nodeLats = nodeLats;

		Map<String, Integer> idMap = new HashMap<>(Math.max(16, nodeCount * 2));
		Map<Long, List<Integer>> buckets = new HashMap<>(Math.max(16, nodeCount));
		for (int i = 0; i < nodeCount; i++) {
			idMap.put(nodeIds[i], Integer.valueOf(i));
			long cell = packCell(cellCoord(nodeLons[i]), cellCoord(nodeLats[i]));
			buckets.computeIfAbsent(cell, k -> new ArrayList<>()).add(Integer.valueOf(i));
		}
		this.idToIdx = Collections.unmodifiableMap(idMap);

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

		this.head = new int[nodeCount];
		Arrays.fill(this.head, -1);
		this.to = new int[edgeCount];
		this.next = new int[edgeCount];
		this.edgeLen = new double[edgeCount];
		for (int e = 0; e < edgeCount; e++) {
			int u = edgeFrom[e];
			this.to[e] = edgeTo[e];
			this.edgeLen[e] = edgeWeight[e];
			this.next[e] = this.head[u];
			this.head[u] = e;
		}
	}

	private static int cellCoord(double deg) {
		return (int) Math.floor(deg / CELL_DEG);
	}

	private static long packCell(int gx, int gy) {
		return (((long) gx) << 32) | (gy & 0xffffffffL);
	}

	/**
	 * Wrap an already-loaded {@link Network} into an immutable thread-safe {@link RailNetwork}.
	 */
	public static RailNetwork of(Network network) {
		return of(network, MAX_CACHE_ENTRIES);
	}

	/**
	 * As {@link #of(Network)}, storing at most about {@code maxCacheEntries} station pairs; pairs past the cap are
	 * computed on every call and not stored, so results do not depend on the cap.
	 */
	static RailNetwork of(Network network, int maxCacheEntries) {
		Objects.requireNonNull(network, "network");
		List<Node> nodes = new ArrayList<>(network.listNodes());
		nodes.sort(Comparator.comparing(Node::getNodeID));

		int n = nodes.size();
		String[] ids = new String[n];
		double[] lons = new double[n];
		double[] lats = new double[n];
		Map<String, Integer> idxMap = new HashMap<>(Math.max(16, n * 2));
		for (int i = 0; i < n; i++) {
			Node nd = nodes.get(i);
			ids[i] = nd.getNodeID();
			lons[i] = nd.getLon();
			lats[i] = nd.getLat();
			idxMap.put(ids[i], Integer.valueOf(i));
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
						"Invalid rail link length " + len + " on link " + link.getLinkID());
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
		return new RailNetwork(maxCacheEntries, ids, lons, lats, fromArr, toArr, wArr, eCount);
	}

	/**
	 * Load {@code railnetwork.tsv} from disk, supporting both the 9-column WKT format used by
	 * {@code data/network/railnetwork.tsv} and the 15-column WKB format of {@link CsvRailwayLoader}.
	 * Stops loudly if the file is missing, malformed or has no links.
	 */
	public static RailNetwork load(Path railFile) {
		Objects.requireNonNull(railFile, "railFile");
		if (!Files.isRegularFile(railFile)) {
			throw new IllegalStateException("Missing rail network file: " + railFile);
		}

		String firstDataLine = null;
		try (BufferedReader br = Files.newBufferedReader(railFile, StandardCharsets.UTF_8)) {
			String line;
			while ((line = br.readLine()) != null) {
				if (!line.trim().isEmpty()) {
					firstDataLine = line;
					break;
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed reading rail network file " + railFile, e);
		}

		if (firstDataLine == null) {
			throw new IllegalStateException("Empty rail network file (no links): " + railFile);
		}

		String[] probe = firstDataLine.split("\t", -1);
		if (probe.length >= 15) {
			try {
				Network net = new CsvRailwayLoader(
						railFile.toFile(), false, ICsvNetworkLoader.Delimiter.TSV).load();
				return requireLinks(of(net), railFile);
			} catch (NetworkLoadingException e) {
				throw new IllegalStateException("Failed loading 15-column rail network " + railFile, e);
			}
		}

		return requireLinks(loadNineColumnWktTsv(railFile), railFile);
	}

	private static RailNetwork requireLinks(RailNetwork rail, Path railFile) {
		if (rail.nodeCount() == 0 || rail.to.length == 0) {
			throw new IllegalStateException("Empty rail network file (no links): " + railFile);
		}
		return rail;
	}

	private static RailNetwork loadNineColumnWktTsv(Path railFile) {
		Network net = new Network(false, false);
		long lineNo = 0L;
		try (BufferedReader br = Files.newBufferedReader(railFile, StandardCharsets.UTF_8)) {
			String line;
			while ((line = br.readLine()) != null) {
				lineNo++;
				if (line.trim().isEmpty()) {
					continue;
				}
				String[] items = line.split("\t", -1);
				if (items.length != 9) {
					throw new IllegalArgumentException(
							"Expected 9 tab-separated columns in " + railFile + " at line " + lineNo
									+ ", got " + items.length);
				}
				String gid = items[0].trim();
				String src = items[1].trim();
				String tgt = items[2].trim();
				String wkt = items[8].trim();
				if (gid.isEmpty() || src.isEmpty() || tgt.isEmpty()) {
					throw new IllegalArgumentException(
							"Empty link/node ID in " + railFile + " at line " + lineNo);
				}
				if (!(wkt.startsWith("LINESTRING") || wkt.startsWith("MULTILINESTRING"))) {
					throw new IllegalArgumentException(
							"Invalid WKT geometry in " + railFile + " at line " + lineNo);
				}
				final double length;
				final double x0;
				final double y0;
				final double x1;
				final double y1;
				try {
					length = Double.parseDouble(items[3].trim());
					x0 = Double.parseDouble(items[4].trim());
					y0 = Double.parseDouble(items[5].trim());
					x1 = Double.parseDouble(items[6].trim());
					y1 = Double.parseDouble(items[7].trim());
				} catch (NumberFormatException e) {
					throw new IllegalArgumentException(
							"Invalid numeric field in " + railFile + " at line " + lineNo + ": " + e.getMessage(), e);
				}
				if (!Double.isFinite(length) || length < 0.0
						|| !Double.isFinite(x0) || !Double.isFinite(y0)
						|| !Double.isFinite(x1) || !Double.isFinite(y1)) {
					throw new IllegalArgumentException(
							"Non-finite or negative value in " + railFile + " at line " + lineNo);
				}
				if (net.getLink(gid) != null) {
					continue;
				}
				Node n0 = net.hasNode(src) ? net.getNode(src) : new Node(src, x0, y0);
				Node n1 = net.hasNode(tgt) ? net.getNode(tgt) : new Node(tgt, x1, y1);
				net.addLink(new Link(gid, n0, n1, length, length, length, false));
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed reading rail network file " + railFile + " at line " + lineNo, e);
		}
		return of(net);
	}

	public int nodeCount() {
		return nodeCount;
	}

	int cachedPairCount() {
		return pairCache.size();
	}

	private int resolveStation(Node station) {
		if (nodeCount == 0 || station == null) {
			return -1;
		}
		String id = station.getNodeID();
		double lon = station.getLon();
		double lat = station.getLat();
		if (id != null) {
			Integer exact = idToIdx.get(id);
			if (exact != null) {
				int idx = exact.intValue();
				if (DistanceUtils.distance(lon, lat, nodeLons[idx], nodeLats[idx]) <= ID_COORD_MATCH_TOL_M) {
					return idx;
				}
			}
		}

		double dLat = STATION_SNAP_MAX_M / 110_000.0 + 1e-6;
		double cosLat = Math.cos(Math.toRadians(Math.min(89.9, Math.abs(lat) + dLat)));
		double dLon = STATION_SNAP_MAX_M / Math.max(1000.0, 111_000.0 * cosLat) + 1e-6;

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
					if (d <= STATION_SNAP_MAX_M) {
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
	 * Shortest-path distance (metres) along the rail network between {@code station1} and {@code station2},
	 * or {@code null} when either station cannot be matched to the rail network or no rail route connects them.
	 */
	public Double distance(Node station1, Node station2) {
		if (station1 == null || station2 == null || nodeCount == 0) {
			return null;
		}
		boolean sameStationId = station1.getNodeID() != null
				&& station1.getNodeID().equals(station2.getNodeID())
				&& DistanceUtils.distance(station1, station2) <= ID_COORD_MATCH_TOL_M;
		int u = resolveStation(station1);
		if (u < 0) {
			return null;
		}
		if (sameStationId) {
			return Double.valueOf(0.0);
		}
		int v = resolveStation(station2);
		if (v < 0 || u == v) {
			return null;
		}

		long key = (((long) u) << 32) | (v & 0xffffffffL);
		Double cached = pairCache.get(key);
		if (cached == null) {
			double computed = runDijkstra(u, v);
			cached = computed < 0.0 ? UNREACHABLE : Double.valueOf(computed);
			if (pairCache.size() < maxCacheEntries) {
				pairCache.putIfAbsent(key, cached);
			}
		}
		return cached.doubleValue() < 0.0 ? null : cached;
	}

	private double runDijkstra(int src, int dst) {
		double[] dist = new double[nodeCount];
		Arrays.fill(dist, Double.POSITIVE_INFINITY);
		dist[src] = 0.0;

		// Primitive binary min-heap of (cost, node)
		int[] heapNodes = new int[Math.min(nodeCount + 4, 256)];
		double[] heapCosts = new double[heapNodes.length];
		int heapSize = 0;

		heapNodes[0] = src;
		heapCosts[0] = 0.0;
		heapSize = 1;

		while (heapSize > 0) {
			int u = heapNodes[0];
			double d = heapCosts[0];
			heapSize--;
			if (heapSize > 0) {
				int lastNode = heapNodes[heapSize];
				double lastCost = heapCosts[heapSize];
				int idx = 0;
				int half = heapSize >>> 1;
				while (idx < half) {
					int left = (idx << 1) + 1;
					int right = left + 1;
					int child = left;
					if (right < heapSize && (heapCosts[right] < heapCosts[left]
							|| (heapCosts[right] == heapCosts[left] && heapNodes[right] < heapNodes[left]))) {
						child = right;
					}
					if (lastCost < heapCosts[child]
							|| (lastCost == heapCosts[child] && lastNode <= heapNodes[child])) {
						break;
					}
					heapNodes[idx] = heapNodes[child];
					heapCosts[idx] = heapCosts[child];
					idx = child;
				}
				heapNodes[idx] = lastNode;
				heapCosts[idx] = lastCost;
			}

			if (d > dist[u]) {
				continue;
			}
			if (u == dst) {
				return d;
			}

			for (int e = head[u]; e != -1; e = next[e]) {
				int w = to[e];
				double nd = d + edgeLen[e];
				if (nd < dist[w]) {
					dist[w] = nd;
					if (heapSize == heapNodes.length) {
						int nextCap = heapNodes.length * 2;
						heapNodes = Arrays.copyOf(heapNodes, nextCap);
						heapCosts = Arrays.copyOf(heapCosts, nextCap);
					}
					int idx = heapSize++;
					while (idx > 0) {
						int parent = (idx - 1) >>> 1;
						if (heapCosts[parent] < nd || (heapCosts[parent] == nd && heapNodes[parent] <= w)) {
							break;
						}
						heapNodes[idx] = heapNodes[parent];
						heapCosts[idx] = heapCosts[parent];
						idx = parent;
					}
					heapNodes[idx] = w;
					heapCosts[idx] = nd;
				}
			}
		}
		return -1.0;
	}
}
