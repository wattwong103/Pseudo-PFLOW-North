package pseudo.res;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import jp.ac.ut.csis.pflow.geom2.LonLat;

public class CityMeshOrderTest {

	@Test
	public void meshes_come_back_sorted_whatever_the_insert_order() {
		Country c1 = new Country();
		City cityA = new City(c1, "13101", EPTCity.BIG3, ECity.UPPER10,
				12.0, 1000.0, 2000.0, new LonLat(139.75, 35.68));
		cityA.addMesh(new GMesh("53394632", new LonLat(139.78125, 35.69583)));
		cityA.addMesh(new GMesh("53394528", new LonLat(139.73125, 35.68750)));
		cityA.addMesh(new GMesh("53394610", new LonLat(139.75625, 35.67917)));

		Country c2 = new Country();
		City cityB = new City(c2, "13101", EPTCity.BIG3, ECity.UPPER10,
				12.0, 1000.0, 2000.0, new LonLat(139.75, 35.68));
		cityB.addMesh(new GMesh("53394528", new LonLat(139.73125, 35.68750)));
		cityB.addMesh(new GMesh("53394610", new LonLat(139.75625, 35.67917)));
		cityB.addMesh(new GMesh("53394632", new LonLat(139.78125, 35.69583)));

		List<String> idsA = cityA.getMeshes().stream().map(GMesh::getId).collect(Collectors.toList());
		List<String> idsB = cityB.getMeshes().stream().map(GMesh::getId).collect(Collectors.toList());

		assertEquals(Arrays.asList("53394528", "53394610", "53394632"), idsA);
		assertEquals(idsA, idsB);
	}

	@Test
	public void equal_meshes_have_equal_hash_codes() {
		GMesh m1 = new GMesh("53394610", new LonLat(139.75625, 35.67917));
		GMesh m2 = new GMesh("53394610", new LonLat(139.75625, 35.67917));
		assertEquals(m1, m2);
		assertEquals(m1.hashCode(), m2.hashCode());
		assertFalse(m1.equals(null));
		assertFalse(m1.equals("53394610"));
		assertThrows(NullPointerException.class, () -> new GMesh(null, new LonLat(139.75, 35.68)));
	}
}
