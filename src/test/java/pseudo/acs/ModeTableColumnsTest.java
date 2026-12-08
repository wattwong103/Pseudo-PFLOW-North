package pseudo.acs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pseudo.core.ModeOption;
import pseudo.core.RunFolder;
import pseudo.gen.TripGenerator;
import pseudo.res.Country;
import pseudo.res.EGender;
import pseudo.res.EPTCity;
import pseudo.res.EPurpose;
import pseudo.res.ETransport;
import pseudo.res.Speed;

public class ModeTableColumnsTest {

	private static final String HEADER =
			"h0,city,gender,age,dist,purpose,c6,c7,c8,c9,c10,c11,rail,car_total,bus,driver,passenger,motorbike,bicycle,walk\n";

	@Test
	public void seven_shares_in_the_declared_order(@TempDir Path tmp) throws IOException {
		ModeOption[] opts = ModeOption.values();
		assertEquals(7, opts.length);
		assertEquals(ModeOption.WALK, opts[0]);
		assertEquals(1, opts[0].mainMode());
		assertNull(opts[0].carRole());

		assertEquals(ModeOption.BICYCLE, opts[1]);
		assertEquals(2, opts[1].mainMode());
		assertNull(opts[1].carRole());

		assertEquals(ModeOption.CAR_DRIVER, opts[2]);
		assertEquals(3, opts[2].mainMode());
		assertEquals("driver", opts[2].carRole());

		assertEquals(ModeOption.CAR_PASSENGER, opts[3]);
		assertEquals(3, opts[3].mainMode());
		assertEquals("passenger", opts[3].carRole());

		assertEquals(ModeOption.MOTORBIKE, opts[4]);
		assertEquals(3, opts[4].mainMode());
		assertEquals("motorbike", opts[4].carRole());

		assertEquals(ModeOption.BUS, opts[5]);
		assertEquals(5, opts[5].mainMode());
		assertNull(opts[5].carRole());

		assertEquals(ModeOption.RAIL, opts[6]);
		assertEquals(4, opts[6].mainMode());
		assertNull(opts[6].carRole());

		// Columns: 12=rail(0.11), 13=car_total(0.39), 14=bus(0.04), 15=driver(0.17),
		//          16=passenger(0.13), 17=motorbike(0.05), 18=bicycle(0.22), 19=walk(0.28)
		Path csv = tmp.resolve("seven_cols.csv");
		Files.writeString(
				csv,
				HEADER + "1,1,1,2,6,1,0,0,0,0,0,0,0.11,0.39,0.04,0.17,0.13,0.05,0.22,0.28\n",
				StandardCharsets.UTF_8);

		ModeAccessor acc = new ModeAccessor(csv.toString());
		List<Double> shares = acc.get(EPTCity.BIG3, EGender.MALE, EPurpose.OFFICE, 35, 1800.0);
		assertEquals(Arrays.asList(0.28, 0.22, 0.17, 0.13, 0.05, 0.04, 0.11), shares);
	}

	@Test
	public void car_total_must_equal_its_parts(@TempDir Path tmp) throws IOException {
		// Difference 0.01 > 1e-6 must fail at load time naming line 2
		Path bad = tmp.resolve("bad_car_sum.csv");
		Files.writeString(
				bad,
				HEADER + "1,1,1,2,6,1,0,0,0,0,0,0,0.11,0.40,0.04,0.17,0.13,0.05,0.22,0.28\n",
				StandardCharsets.UTF_8);
		IllegalArgumentException ex = assertThrows(
				IllegalArgumentException.class,
				() -> new ModeAccessor(bad.toString()));
		assertTrue(ex.getMessage().contains("line 2"),
				"Expected load failure to name line 2, got: " + ex.getMessage());

		// Difference 5e-7 <= 1e-6 (survey rounding) must load cleanly
		Path rounded = tmp.resolve("rounded_car_sum.csv");
		Files.writeString(
				rounded,
				HEADER + "1,1,1,2,6,1,0,0,0,0,0,0,0.11,0.3900005,0.04,0.17,0.13,0.05,0.22,0.28\n",
				StandardCharsets.UTF_8);
		ModeAccessor ok = new ModeAccessor(rounded.toString());
		assertEquals(7, ok.get(EPTCity.BIG3, EGender.MALE, EPurpose.OFFICE, 35, 1800.0).size());
	}

	@Test
	public void bus_speed_comes_from_the_setting() {
		Properties prop11 = new Properties();
		prop11.setProperty("speed.bus", "11.0");
		assertEquals(11.0 * 1000.0 / 3600.0, Speed.get(ETransport.BUS, prop11), 1e-12);

		Properties prop107 = new Properties();
		prop107.setProperty("speed.bus", "10.7");
		assertEquals(10.7 * 1000.0 / 3600.0, Speed.get(ETransport.BUS, prop107), 1e-12);
	}

	/**
	 * North, 8 Dec 2026: the shipped bus speed is 10.7 km/h, Toei Bus's commercial speed for FY2018-21, the period
	 * of the 2018 person-trip survey (plain-step records 03 to 11, from the car split on, were made with 11.0).
	 */
	@Test
	public void the_shipped_bus_speed_is_10_7_kmh() throws IOException {
		Properties shipped = new Properties();
		try (java.io.InputStream in = ModeTableColumnsTest.class.getClassLoader()
				.getResourceAsStream("config.properties")) {
			assertTrue(in != null, "config.properties must be on the classpath");
			shipped.load(in);
		}
		assertEquals("10.7", shipped.getProperty("speed.bus"));
		assertEquals(10.7 * 1000.0 / 3600.0, Speed.get(ETransport.BUS, shipped), 1e-12);
	}

	@Test
	public void missing_bus_speed_stops_the_run(@TempDir Path tmp) throws IOException {
		assertThrows(RuntimeException.class, () -> Speed.get(ETransport.BUS, new Properties()));
		assertThrows(RuntimeException.class, () -> Speed.get(ETransport.BUS, null));

		for (String invalid : new String[]{"", "   ", "0", "-11.0", "NaN", "abc"}) {
			Properties p = new Properties();
			p.setProperty("speed.bus", invalid);
			assertThrows(RuntimeException.class, () -> Speed.get(ETransport.BUS, p),
					"Expected invalid speed.bus '" + invalid + "' to throw");
		}

		// Also verify TripGenerator.generatePlain stops immediately when speed.bus is absent
		Path runDir = tmp.resolve("missing_bus_run");
		Files.createDirectories(runDir.resolve("days/1/activities/13"));
		Files.writeString(runDir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		Files.writeString(runDir.resolve("days/1/activities/13/activities_13101.csv"),
				"person_id,seq,transition_s,purpose,lon,lat,place_kind,place_fallback\n", StandardCharsets.UTF_8);
		Files.writeString(runDir.resolve("days/1/activities/13/daysin_13101.csv"),
				"person_id,labor_today,dropped_activities\n", StandardCharsets.UTF_8);

		Path modeCsv = tmp.resolve("ok_mode.csv");
		Files.writeString(
				modeCsv,
				HEADER + "1,1,1,2,6,1,0,0,0,0,0,0,0.0,0.0,0.0,0.0,0.0,0.0,0.0,1.0\n",
				StandardCharsets.UTF_8);

		Properties noBusProp = new Properties();
		noBusProp.setProperty("v33.run.dir", runDir.toAbsolutePath().toString());
		noBusProp.setProperty("run.number", "1");
		RunFolder rf = RunFolder.open(noBusProp);
		ModeAccessor modeAcs = new ModeAccessor(modeCsv.toString());

		RuntimeException ex = assertThrows(
				RuntimeException.class,
				() -> TripGenerator.generatePlain(rf, noBusProp, 1L, new Country(), modeAcs, -1));
		assertTrue(ex.getMessage() != null && ex.getMessage().contains("speed.bus"),
				"Expected missing speed.bus error to name speed.bus, got: " + ex.getMessage());
	}
}
