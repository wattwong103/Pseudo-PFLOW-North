package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

public class FailureCountsTest {

	@Test
	public void a_person_is_counted_once_per_reason() throws Exception {
		FailureCounts fc = new FailureCounts();
		long pid1 = PersonId.of("13101", 1, 1);
		long pid2 = PersonId.of("13101", 2, 1);

		fc.add("13101", "no_destination", pid1, false);
		fc.add("13101", "no_destination", pid1, false);
		fc.add("13101", "no_destination", pid1, true);
		assertEquals(1L, fc.failureCount("13101", "no_destination"));

		// Same person under a different reason in the same city IS counted once for that reason.
		fc.add("13101", "zero_weights", pid1, false);
		assertEquals(1L, fc.failureCount("13101", "zero_weights"));

		// Second distinct person under no_destination brings count to 2.
		fc.add("13101", "no_destination", pid2, true);
		assertEquals(2L, fc.failureCount("13101", "no_destination"));

		// Concurrent deduplication stress test across 8 threads.
		ExecutorService pool = Executors.newFixedThreadPool(8);
		try {
			List<Callable<Void>> tasks = new ArrayList<>();
			for (int t = 0; t < 8; t++) {
				tasks.add(() -> {
					for (int personIdx = 1; personIdx <= 25; personIdx++) {
						long pid = PersonId.of("13102", personIdx, 1);
						fc.add("13102", "no_anchor", pid, (personIdx % 2) == 0);
						fc.note("13102", "dropped_activities", 1L);
					}
					return null;
				});
			}
			for (Future<Void> f : pool.invokeAll(tasks)) {
				f.get();
			}
		} finally {
			pool.shutdown();
		}

		assertEquals(25L, fc.failureCount("13102", "no_anchor"));
		assertEquals(13L, fc.failureCountByCarAccess("13102", "no_anchor", false));
		assertEquals(12L, fc.failureCountByCarAccess("13102", "no_anchor", true));
		assertEquals(200L, fc.noteCount("13102", "dropped_activities"));
	}

	@Test
	public void counts_are_split_by_car_access() {
		FailureCounts fc = new FailureCounts();
		fc.add("13101", "zero_weights", PersonId.of("13101", 1, 1), false);
		fc.add("13101", "zero_weights", PersonId.of("13101", 2, 1), false);
		fc.add("13101", "zero_weights", PersonId.of("13101", 3, 1), true);

		assertEquals(3L, fc.failureCount("13101", "zero_weights"));
		assertEquals(2L, fc.failureCountByCarAccess("13101", "zero_weights", false));
		assertEquals(1L, fc.failureCountByCarAccess("13101", "zero_weights", true));

		String json = fc.toJson();
		assertTrue(json.contains("\"0\": 2"));
		assertTrue(json.contains("\"1\": 1"));
	}

	@Test
	public void json_keys_are_sorted_and_stable() {
		FailureCounts fcA = new FailureCounts();
		fcA.add("13102", "zero_weights", PersonId.of("13102", 2, 1), true);
		fcA.add("13102", "no_anchor", PersonId.of("13102", 1, 1), false);
		fcA.note("13102", "place_fallback", 4L);
		fcA.note("13102", "dropped_activities", 2L);
		fcA.ensureCity("13101");

		FailureCounts fcB = new FailureCounts();
		fcB.ensureCity("13101");
		fcB.note("13102", "dropped_activities", 2L);
		fcB.note("13102", "place_fallback", 4L);
		fcB.add("13102", "no_anchor", PersonId.of("13102", 1, 1), false);
		fcB.add("13102", "zero_weights", PersonId.of("13102", 2, 1), true);

		String jsonA = fcA.toJson();
		String jsonB = fcB.toJson();
		assertEquals(jsonA, jsonB);
		assertFalse(jsonA.contains("\r"));
		assertTrue(jsonA.endsWith("\n"));

		int idx13101 = jsonA.indexOf("\"13101\"");
		int idx13102 = jsonA.indexOf("\"13102\"");
		assertTrue(idx13101 >= 0 && idx13101 < idx13102, "city keys must be sorted");

		int idxNoAnchor = jsonA.indexOf("\"no_anchor\"");
		int idxZeroWeights = jsonA.indexOf("\"zero_weights\"");
		assertTrue(idxNoAnchor > idx13102 && idxNoAnchor < idxZeroWeights, "failure reasons must be sorted");

		int idxDropped = jsonA.indexOf("\"dropped_activities\"");
		int idxFallback = jsonA.indexOf("\"place_fallback\"");
		assertTrue(idxDropped > 0 && idxDropped < idxFallback, "note names must be sorted");

		assertThrows(IllegalArgumentException.class, () -> fcA.note("13101", "bad", -1L));
		assertThrows(IllegalArgumentException.class, () -> fcA.add("", "no_anchor", 1L, false));
		assertThrows(IllegalArgumentException.class, () -> fcA.add("13101", "", 1L, false));
	}
}
