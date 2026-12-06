package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

public class PersonIdTest {

	@Test
	public void id_of_the_design_example() {
		long id1 = PersonId.of("13101", 1L, 1);
		assertEquals(13101000000101L, id1);

		long id2 = PersonId.of("47382", 463351L, 31);
		assertEquals(47382046335131L, id2);
		assertTrue(id2 < (1L << 53), "must stay strictly below 2^53");
	}

	@Test
	public void id_splits_back() {
		long id1 = PersonId.of("13101", 1L, 1);
		assertEquals("13101", PersonId.gcode(id1));
		assertEquals(1L, PersonId.householdNumber(id1));
		assertEquals(1, PersonId.slot(id1));

		long id2 = PersonId.of("47382", 463351L, 31);
		assertEquals("47382", PersonId.gcode(id2));
		assertEquals(463351L, PersonId.householdNumber(id2));
		assertEquals(31, PersonId.slot(id2));

		long idHokkaido = PersonId.of("01101", 5L, 2);
		assertEquals("01101", PersonId.gcode(idHokkaido));
		assertEquals(5L, PersonId.householdNumber(idHokkaido));
		assertEquals(2, PersonId.slot(idHokkaido));
	}

	@Test
	public void bad_parts_are_refused() {
		assertThrows(IllegalArgumentException.class, () -> PersonId.of("13101", -1L, 1));
		assertThrows(IllegalArgumentException.class, () -> PersonId.of("13101", 10_000_000L, 1));
		assertThrows(IllegalArgumentException.class, () -> PersonId.of("13101", 1L, 0));
		assertThrows(IllegalArgumentException.class, () -> PersonId.of("13101", 1L, 32));
		assertThrows(IllegalArgumentException.class, () -> PersonId.of("1310", 1L, 1));
		assertThrows(IllegalArgumentException.class, () -> PersonId.of("131010", 1L, 1));
		assertThrows(IllegalArgumentException.class, () -> PersonId.of("1310a", 1L, 1));
		assertThrows(IllegalArgumentException.class, () -> PersonId.of("00000", 1L, 1));
		assertThrows(IllegalArgumentException.class, () -> PersonId.of(null, 1L, 1));

		assertThrows(IllegalArgumentException.class, () -> PersonId.gcode(0L));
		assertThrows(IllegalArgumentException.class, () -> PersonId.slot(13101000000100L));
		assertThrows(IllegalArgumentException.class, () -> PersonId.slot(13101000000132L));
	}
}
