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
	void repeatedApportionmentSingleCityRunMixedZeroCapacityAndInvalidInputsBehaveDeterministically()
			throws Exception {
		Mesh mShared2 = MeshUtils.createMesh("53394632");
		ILonLat c2 = mShared2.getCenter();
		Mesh mMixedZero = MeshUtils.createMesh("53394636");
		ILonLat cMixed = mMixedZero.getCenter();

		Path ecensus = tmp.resolve("mesh_ecensus_edge.csv");
		Files.writeString(
				ecensus,
				String.join(
						"\n",
						"mesh_code,city_code,e0,e1",
						"53394632,13101,1000,333",
						"53394632,13102,1000,333",
						// Mixed 0 vs positive building capacity: 13101 has 0, 13102 has 500 -> weights 0.0 and 1.0
						"53394636,13101,800,200",
						"53394636,13102,800,200")
						+ "\n",
				StandardCharsets.UTF_8);

		Path tatemono = tmp.resolve("city_tatemono_edge.csv");
		Files.writeString(
				tatemono,
				String.join(
						"\n",
						"gcode,lon,lat,capacity",
						"13101," + c2.getLon() + "," + c2.getLat() + ",300.0",
						"13102," + c2.getLon() + "," + c2.getLat() + ",700.0",
						"13102," + cMixed.getLon() + "," + cMixed.getLat() + ",500.0")
						+ "\n",
				StandardCharsets.UTF_8);

		// 1. Single-city positive-capacity run: only 13101 loaded in Country; must still receive 0.3 share (300, 99.9)
		Country singleCity = new Country();
		City only13101 = addCity(singleCity, "13101");
		DataAccessor.loadEconomicCensus(ecensus.toString(), singleCity);
		DataAccessor.loadZenrinTatemono(tatemono.toString(), singleCity, 1);
		assertEquals(2, DataAccessor.apportionSharedMeshEconomics(ecensus.toString(), tatemono.toString(), singleCity, 1));
		assertEquals(300.0, only13101.getMesh("53394632").getEconomics(0), 1e-9);
		assertEquals(99.9, only13101.getMesh("53394632").getEconomics(1), 1e-9);
		assertEquals(0.0, only13101.getMesh("53394636").getEconomics(0), 1e-9);

		// 2. Two-city run: fractional conservation + idempotence under repeated apportionment & reload
		Country both = new Country();
		City b1 = addCity(both, "13101");
		City b2 = addCity(both, "13102");
		DataAccessor.loadEconomicCensus(ecensus.toString(), both);
		DataAccessor.loadZenrinTatemono(tatemono.toString(), both, 1);
		DataAccessor.apportionSharedMeshEconomics(ecensus.toString(), tatemono.toString(), both, 1);
		// Second apportionment call and reload+apportion must NOT square weights or destroy mass
		DataAccessor.apportionSharedMeshEconomics(ecensus.toString(), tatemono.toString(), both, 1);
		DataAccessor.loadEconomicCensus(ecensus.toString(), both);
		DataAccessor.apportionSharedMeshEconomics(ecensus.toString(), tatemono.toString(), both, 1);

		assertEquals(300.0, b1.getMesh("53394632").getEconomics(0), 1e-9);
		assertEquals(700.0, b2.getMesh("53394632").getEconomics(0), 1e-9);
		assertEquals(
				333.0,
				b1.getMesh("53394632").getEconomics(1) + b2.getMesh("53394632").getEconomics(1),
				1e-9);
		// Mixed 0/positive: 13101 gets 0, 13102 gets 100%
		assertEquals(0.0, b1.getMesh("53394636").getEconomics(0), 1e-9);
		assertEquals(800.0, b2.getMesh("53394636").getEconomics(0), 1e-9);

		// 3. Negative or NaN economic census values fail loudly
		for (String badVal : new String[]{"-10", "NaN"}) {
			Path badEcensus = tmp.resolve("bad_" + badVal + ".csv");
			Files.writeString(
					badEcensus,
					"mesh_code,city_code,e0\n53394632,13101," + badVal + "\n53394632,13102," + badVal + "\n",
					StandardCharsets.UTF_8);
			assertThrows(
					IllegalArgumentException.class,
					() -> DataAccessor.apportionSharedMeshEconomics(
							badEcensus.toString(), tatemono.toString(), both, 1));
		}
	}

	@Test
	void parseSplitSharedMeshesValidatesBooleanSettingStrictly() {
		Properties unset = new Properties();
		assertFalse(PersonFactsGenerator.parseSplitSharedMeshes(unset));

		for (String rawTrue : new String[]{"true", " true "}) {
			Properties pTrue = new Properties();
			pTrue.setProperty("ecensus.split.shared.meshes", rawTrue);
			assertTrue(PersonFactsGenerator.parseSplitSharedMeshes(pTrue));
		}

		for (String rawFalse : new String[]{"false", " false "}) {
			Properties pFalse = new Properties();
			pFalse.setProperty("ecensus.split.shared.meshes", rawFalse);
			assertFalse(PersonFactsGenerator.parseSplitSharedMeshes(pFalse));
		}

		for (String bad : new String[]{"", "   ", "yes", "1", "TRUE"}) {
			Properties pBad = new Properties();
			pBad.setProperty("ecensus.split.shared.meshes", bad);
			assertThrows(
					IllegalArgumentException.class,
					() -> PersonFactsGenerator.parseSplitSharedMeshes(pBad),
					"Expected '" + bad + "' to be rejected");
		}
	}
}
