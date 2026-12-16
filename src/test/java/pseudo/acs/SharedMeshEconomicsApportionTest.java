package pseudo.acs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import jp.ac.ut.csis.pflow.geom2.ILonLat;
import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.geom2.Mesh;
import jp.ac.ut.csis.pflow.geom2.MeshUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pseudo.pre.PersonFactsGenerator;
import pseudo.res.City;
import pseudo.res.Country;
import pseudo.res.ECity;
import pseudo.res.EPTCity;

class SharedMeshEconomicsApportionTest {

	@TempDir
	Path tmp;

	private static City addCity(Country country, String gcode) {
		return new City(country, gcode, EPTCity.BIG3, ECity.UPPER50, 10.0, 1.0, 1.0, new LonLat(139.75, 35.68));
	}

	@Test
	void buildingWeightedTwoAndThreeCitySplitConserves100PercentAndHandlesSingleWardAndZeroBuildingFallback()
			throws Exception {
		Mesh mShared2 = MeshUtils.createMesh("53394632");
		ILonLat c2 = mShared2.getCenter();
		Mesh mZeroBldg3 = MeshUtils.createMesh("53394633");
		Mesh mAlreadySplit = MeshUtils.createMesh("53394634");
		ILonLat cSplit = mAlreadySplit.getCenter();
		Mesh mUnique = MeshUtils.createMesh("53394635");
		ILonLat cUnique = mUnique.getCenter();

		Path ecensus = tmp.resolve("mesh_ecensus.csv");
		Files.writeString(
				ecensus,
				String.join(
						"\n",
						"mesh_code,city_code,e0,e1",
						// 2-ward duplicated border mesh (total 1000, 400)
						"53394632,13101,1000,400",
						"53394632,13102,1000,400",
						// 3-ward duplicated border mesh with 0 buildings -> 1/3 each (13103 not even loaded in japan!)
						"53394633,13101,900,300",
						"53394633,13102,900,300",
						"53394633,13103,900,300",
						// Already pre-split border mesh (rows differ: 250 vs 750) -> left untouched
						"53394634,13101,250,100",
						"53394634,13102,750,300",
						// Single-city interior mesh -> untouched
						"53394635,13101,500,200")
						+ "\n",
				StandardCharsets.UTF_8);

		Path tatemono = tmp.resolve("city_tatemono.csv");
		Files.writeString(
				tatemono,
				String.join(
						"\n",
						"gcode,lon,lat,capacity",
						// 53394632: 13101 has 300 (100+200), 13102 has 700 -> weights 0.3 and 0.7
						"13101," + c2.getLon() + "," + c2.getLat() + ",100.0",
						"13101," + c2.getLon() + "," + c2.getLat() + ",200.0",
						"13102," + c2.getLon() + "," + c2.getLat() + ",700.0",
						// 53394634: buildings present, but ecensus rows already differ -> must not re-split
						"13101," + cSplit.getLon() + "," + cSplit.getLat() + ",500.0",
						"13102," + cSplit.getLon() + "," + cSplit.getLat() + ",500.0",
						// 53394635: unique mesh
						"13101," + cUnique.getLon() + "," + cUnique.getLat() + ",100.0")
						+ "\n",
				StandardCharsets.UTF_8);

		// Load only 13101 and 13102 (13103 omitted to verify cross-boundary unloaded neighbour conservation too)
		Country japan = new Country();
		City c13101 = addCity(japan, "13101");
		City c13102 = addCity(japan, "13102");

		DataAccessor.loadEconomicCensus(ecensus.toString(), japan);
		DataAccessor.loadZenrinTatemono(tatemono.toString(), japan, 1);
		int count = DataAccessor.apportionSharedMeshEconomics(ecensus.toString(), tatemono.toString(), japan, 1);
		assertEquals(4, count); // 2 loaded cities on 53394632 + 2 loaded cities on 53394633

		// 53394632: 0.3 * (1000, 400) = (300, 120) and 0.7 * (1000, 400) = (700, 280); sum == (1000, 400)
		assertEquals(300.0, c13101.getMesh("53394632").getEconomics(0), 1e-9);
		assertEquals(120.0, c13101.getMesh("53394632").getEconomics(1), 1e-9);
		assertEquals(700.0, c13102.getMesh("53394632").getEconomics(0), 1e-9);
		assertEquals(280.0, c13102.getMesh("53394632").getEconomics(1), 1e-9);
		assertEquals(
				1000.0,
				c13101.getMesh("53394632").getEconomics(0) + c13102.getMesh("53394632").getEconomics(0),
				1e-9);

		// 53394633: 0 buildings across 3 touching cities (13101, 13102, 13103) -> 1/3 each = (300, 100)
		assertEquals(300.0, c13101.getMesh("53394633").getEconomics(0), 1e-9);
		assertEquals(100.0, c13101.getMesh("53394633").getEconomics(1), 1e-9);
		assertEquals(300.0, c13102.getMesh("53394633").getEconomics(0), 1e-9);

		// 53394634: already pre-split -> untouched (250 and 750)
		assertEquals(250.0, c13101.getMesh("53394634").getEconomics(0), 1e-9);
		assertEquals(750.0, c13102.getMesh("53394634").getEconomics(0), 1e-9);

		// 53394635: single-city interior mesh -> untouched (500, 200)
		assertEquals(500.0, c13101.getMesh("53394635").getEconomics(0), 1e-9);
		assertEquals(200.0, c13101.getMesh("53394635").getEconomics(1), 1e-9);
	}

	@Test
	void parseSplitSharedMeshesValidatesBooleanSettingStrictly() {
		Properties unset = new Properties();
		assertFalse(PersonFactsGenerator.parseSplitSharedMeshes(unset));

		Properties pTrue = new Properties();
		pTrue.setProperty("ecensus.split.shared.meshes", "true");
		assertTrue(PersonFactsGenerator.parseSplitSharedMeshes(pTrue));

		Properties pFalse = new Properties();
		pFalse.setProperty("ecensus.split.shared.meshes", "false");
		assertFalse(PersonFactsGenerator.parseSplitSharedMeshes(pFalse));

		Properties pBad = new Properties();
		pBad.setProperty("ecensus.split.shared.meshes", "yes");
		assertThrows(IllegalArgumentException.class, () -> PersonFactsGenerator.parseSplitSharedMeshes(pBad));
	}
}
