package pseudo.acs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.geom2.MeshUtils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;
import pseudo.res.Facility;
import pseudo.res.GMesh;

public class DataAccessorTest {

	@Test
	public void load_zenrin_tatemono_creates_missing_city_mesh_with_per_city_isolation(@TempDir Path tmp)
			throws IOException {
		Country country = new Country();
		City cityA = new City(country, "13901", EPTCity.BIG3, ECity.UPPER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.750, 35.680));
		City cityB = new City(country, "13902", EPTCity.NO_BIG3, ECity.UNDER10, 10.0, 1000.0, 1000.0,
				new LonLat(139.751, 35.680));

		double lonA = 139.7501000;
		double latA = 35.6801000;
		double lonB = 139.7502000;
		double latB = 35.6802000;
		String mcode = MeshUtils.createMesh(3, lonA, latA).getCode();
		assertEquals(mcode, MeshUtils.createMesh(3, lonB, latB).getCode(),
				"test points must fall in the same 3rd-order mesh");

		// Neither city has any facility or economic census mesh loaded beforehand.
		assertTrue(cityA.getMeshes().isEmpty());
		assertTrue(cityB.getMeshes().isEmpty());

		Path tatemonoCsv = tmp.resolve("city_tatemono.csv");
		Files.writeString(tatemonoCsv,
				"gcode,lon,lat,capacity\n"
						+ "13901," + lonA + "," + latA + ",420.0\n"
						+ "13902," + lonB + "," + latB + ",250.0\n",
				StandardCharsets.UTF_8);

		DataAccessor.loadZenrinTatemono(tatemonoCsv.toString(), country, 1);

		assertTrue(cityA.hasMesh(mcode), "building must create missing mesh for city 13901");
		assertTrue(cityB.hasMesh(mcode), "building must create missing mesh for city 13902");

		GMesh meshA = cityA.getMesh(mcode);
		GMesh meshB = cityB.getMesh(mcode);
		assertNotNull(meshA);
		assertNotNull(meshB);
		assertNotSame(meshA, meshB, "(mcode, gcode) isolation must keep separate GMesh instances per city");

		assertEquals(1, meshA.getFacilities().size());
		Facility facA = meshA.getFacilities().get(0);
		assertEquals("13901", facA.getGcode());
		assertEquals(lonA, facA.getLon(), 1e-9);
		assertEquals(latA, facA.getLat(), 1e-9);
		assertEquals(420.0, facA.getCapacity(), 1e-9);

		assertEquals(1, meshB.getFacilities().size());
		Facility facB = meshB.getFacilities().get(0);
		assertEquals("13902", facB.getGcode());
		assertEquals(lonB, facB.getLon(), 1e-9);
		assertEquals(latB, facB.getLat(), 1e-9);
		assertEquals(250.0, facB.getCapacity(), 1e-9);
	}
}
