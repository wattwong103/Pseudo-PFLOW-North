package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.Test;

/**
 * The legacy WebAPI generators (TripGenerator_WebAPI, _refactor2, _GTFS,
 * _GTFS_OpenTripPlanner, STInterpolatedPoints) read the login from properties only, and wrote
 * to a hard-coded /large/PseudoPFLOW/ (or D:/large/PseudoPFLOW/). LegacyWebApiConfig takes the
 * login from PFLOW_API_USER / PFLOW_API_PASS first, then api.userID / api.password, and never
 * fails fast, so a properties-only setup keeps working; the output folder follows
 * outputDir, then root, as the main generator does, then ./output/.
 */
public class LegacyWebApiConfigTest {

	private static Properties props(String... kv) {
		Properties p = new Properties();
		for (int i = 0; i < kv.length; i += 2) {
			p.setProperty(kv[i], kv[i + 1]);
		}
		return p;
	}

	private static Map<String, String> env(String... kv) {
		Map<String, String> m = new HashMap<>();
		for (int i = 0; i < kv.length; i += 2) {
			m.put(kv[i], kv[i + 1]);
		}
		return m;
	}

	@Test
	public void loginComesFromTheEnvironmentFirst() {
		Properties p = props("api.userID", "propUser", "api.password", "propPass");
		Map<String, String> e = env("PFLOW_API_USER", "envUser", "PFLOW_API_PASS", "envPass");

		assertEquals("envUser", LegacyWebApiConfig.apiUser(p, e::get));
		assertEquals("envPass", LegacyWebApiConfig.apiPassword(p, e::get));
	}

	@Test
	public void loginFallsBackToPropertiesWhenTheEnvironmentIsUnsetOrBlank() {
		Properties p = props("api.userID", "propUser", "api.password", "propPass");

		assertEquals("propUser", LegacyWebApiConfig.apiUser(p, env()::get));
		assertEquals("propPass", LegacyWebApiConfig.apiPassword(p, env("PFLOW_API_PASS", "  ")::get));
	}

	@Test
	public void missingLoginIsNullNotAnError() {
		// The legacy readers passed prop.getProperty(...) straight on; a run without a login
		// still starts (and the WebAPI refuses it), unlike the refactor's fail-fast check.
		assertNull(LegacyWebApiConfig.apiUser(props(), env()::get));
		assertNull(LegacyWebApiConfig.apiPassword(null, env()::get));
	}

	@Test
	public void outputDirFollowsOutputDirThenRootThenDotOutput() {
		assertEquals("/data/out/", LegacyWebApiConfig.outputDir(props("outputDir", "/data/out/", "root", "/data/root/")));
		assertEquals("/data/root/", LegacyWebApiConfig.outputDir(props("root", "/data/root/")));
		assertEquals("./output/", LegacyWebApiConfig.outputDir(props()));
		assertEquals("./output/", LegacyWebApiConfig.outputDir(props("root", " ")));
		assertEquals("./output/", LegacyWebApiConfig.outputDir(null));
	}
}
