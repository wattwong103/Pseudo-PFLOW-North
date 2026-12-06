package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

public class StreamsTest {

	@Test
	public void stream_values_are_pinned() {
		Stream s = new Stream(1L);
		assertEquals(-7995527694508729151L, s.nextLong());
		assertEquals(-4689498862643123097L, s.nextLong());
		assertEquals(-534904783426661026L, s.nextLong());
	}

	@Test
	public void draw_ids_are_fixed() {
		assertEquals(1, Draw.POP_AGE.id());
		assertEquals(2, Draw.POP_ENROLMENT.id());
		assertEquals(3, Draw.POP_LABOR.id());
		assertEquals(10, Draw.FACT_SAMPLE.id());
		assertEquals(11, Draw.FACT_CAR.id());
		assertEquals(12, Draw.FACT_BICYCLE.id());
		assertEquals(13, Draw.FACT_ANCHOR.id());
		assertEquals(20, Draw.DAY_OFF.id());
		assertEquals(21, Draw.ACTIVITY.id());
		assertEquals(30, Draw.TRIP_PLAIN.id());
		assertEquals(31, Draw.TRIP_ROUTED.id());
	}

	@Test
	public void same_key_same_stream() {
		Stream a = Streams.of(7L, Draw.ACTIVITY, 13101000000101L);
		Stream b = Streams.of(7L, Draw.ACTIVITY, 13101000000101L);
		for (int i = 0; i < 10; i++) {
			assertEquals(a.nextDouble(), b.nextDouble(), 0.0);
		}
	}

	@Test
	public void each_part_of_the_key_changes_the_stream() {
		double base = Streams.of(7L, Draw.ACTIVITY, 13101000000101L).nextDouble();
		assertNotEquals(base, Streams.of(8L, Draw.ACTIVITY, 13101000000101L).nextDouble());
		assertNotEquals(base, Streams.of(7L, Draw.DAY_OFF, 13101000000101L).nextDouble());
		assertNotEquals(base, Streams.of(7L, Draw.ACTIVITY, 13101000000102L).nextDouble());
	}

	@Test
	public void next_double_is_in_unit_interval() {
		Stream s = new Stream(42L);
		for (int i = 0; i < 100_000; i++) {
			double d = s.nextDouble();
			assertTrue(d >= 0.0 && d < 1.0, "out of [0, 1): " + d);
		}
	}

	@Test
	public void next_int_stays_below_bound() {
		Stream s = new Stream(99L);
		for (int i = 0; i < 100_000; i++) {
			int v = s.nextInt(17);
			assertTrue(v >= 0 && v < 17, "out of [0, 17): " + v);
		}
		assertThrows(IllegalArgumentException.class, () -> s.nextInt(0));
		assertThrows(IllegalArgumentException.class, () -> s.nextInt(-3));
	}
}
