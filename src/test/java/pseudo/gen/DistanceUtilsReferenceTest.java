package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Pins five straight-line distances from the engine's own function, so the tables checker's Python
 * port (src/scripts/tables_distance.py) can be held to the same values. The trip steps import
 * geom2.DistanceUtils and the activity step imports geom.DistanceUtils; both must give the same metres.
 */
public class DistanceUtilsReferenceTest {

	/** lon0, lat0, lon1, lat1, expected metres. */
	private static final double[][] CASES = {
			{139.741542, 35.682479, 139.775286, 35.687492, 3104.765035},
			{139.741542, 35.682479, 139.741542, 35.682479, 0.0},
			{139.0, 35.0, 140.0, 35.0, 91288.169646},
			{139.0, 35.0, 139.0, 36.0, 110949.759268},
			{141.35, 43.06, 130.40, 33.59, 1421909.816961},
	};

	@Test
	public void geomAndGeom2DistanceGiveThePinnedMetres() {
		for (double[] c : CASES) {
			String pair = "(" + c[0] + ", " + c[1] + ") -> (" + c[2] + ", " + c[3] + ")";
			assertEquals(c[4], jp.ac.ut.csis.pflow.geom2.DistanceUtils.distance(c[0], c[1], c[2], c[3]), 0.001,
					"geom2 " + pair);
			assertEquals(c[4], jp.ac.ut.csis.pflow.geom.DistanceUtils.distance(c[0], c[1], c[2], c[3]), 0.001,
					"geom " + pair);
		}
	}
}
