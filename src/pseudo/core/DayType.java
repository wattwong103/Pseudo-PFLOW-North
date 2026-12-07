package pseudo.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import pt.MotifAnalyzer;

/**
 * Computes the {@code day_type} shape code for a person's stays as written (design 4.2, 10.1 point 3).
 *
 * <p>Two stays are treated as the same place when their formatted coordinates ({@link PointFormat#lonLat})
 * are equal, regardless of purpose. Distinct places are numbered {@code 1, 2, 3, ...} in order of first
 * appearance (without gaps), consecutive stays at the same place are collapsed using primitive {@code int}
 * comparisons (never calling {@link MotifAnalyzer#compress}), and the collapsed sequence is classified by
 * {@link MotifAnalyzer#getType(int, List)}.
 */
public final class DayType {

	private DayType() {
	}

	public static int of(List<Stay> stays) {
		Objects.requireNonNull(stays, "stays");
		if (stays.isEmpty()) {
			return -1;
		}

		Map<String, Integer> placeByPoint = new HashMap<>();
		List<Integer> collapsed = new ArrayList<>(stays.size());
		int prevPlace = -1;

		for (Stay stay : stays) {
			Objects.requireNonNull(stay, "stay");
			String key = PointFormat.lonLat(stay.point().getLon())
					+ ","
					+ PointFormat.lonLat(stay.point().getLat());
			Integer existing = placeByPoint.get(key);
			int place;
			if (existing == null) {
				place = placeByPoint.size() + 1;
				placeByPoint.put(key, place);
			} else {
				place = existing.intValue();
			}
			if (place != prevPlace) {
				// MotifAnalyzer.getType compares Integer elements with == at lines 46, 54, and 57.
				// That is safe here because Java caches Integer.valueOf(n) up to 127 (JLS 5.1.7),
				// covering every simulated day (at most 85 stays: 1 initial home stay + 84 quarter-hour slots),
				// and place 1 (the initial stay) is always within the cache regardless of list length.
				collapsed.add(Integer.valueOf(place));
				prevPlace = place;
			}
		}

		return MotifAnalyzer.getType(0, collapsed);
	}
}
