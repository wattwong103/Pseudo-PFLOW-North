package pseudo.gen;

import java.util.Properties;
import java.util.function.Function;

import util.PathResolver;

/**
 * WebAPI login and output folder for the legacy generators (TripGenerator_WebAPI, _refactor2,
 * _GTFS, _GTFS_OpenTripPlanner, STInterpolatedPoints; outside the Maven build).
 *
 * The login comes from PFLOW_API_USER / PFLOW_API_PASS, then api.userID / api.password. Unlike
 * TripGenerator_WebAPI_refactor.createSession, a missing login is not an error: the legacy
 * readers passed the property value straight on, so a properties-only setup keeps working.
 */
final class LegacyWebApiConfig {

	static final String DEFAULT_OUTPUT_DIR = "./output/";

	private LegacyWebApiConfig() {
	}

	static String apiUser(Properties prop) {
		return apiUser(prop, System::getenv);
	}

	static String apiPassword(Properties prop) {
		return apiPassword(prop, System::getenv);
	}

	static String apiUser(Properties prop, Function<String, String> env) {
		return envOrProperty(env.apply("PFLOW_API_USER"), prop, "api.userID");
	}

	static String apiPassword(Properties prop, Function<String, String> env) {
		return envOrProperty(env.apply("PFLOW_API_PASS"), prop, "api.password");
	}

	private static String envOrProperty(String envValue, Properties prop, String key) {
		if (envValue != null && !envValue.isBlank()) {
			return envValue;
		}
		return prop == null ? null : prop.getProperty(key);
	}

	/**
	 * outputDir, else root (a blank value counts as unset), else ./output/; always ends in a
	 * separator, because the legacy callers append "trip/" etc. as they did to the old
	 * hard-coded "/large/PseudoPFLOW/".
	 */
	static String outputDir(Properties prop) {
		String dir = prop == null ? null : PathResolver.resolve(prop.getProperty("outputDir"));
		if (isBlank(dir)) {
			dir = prop == null ? null : PathResolver.resolve(prop.getProperty("root"));
		}
		if (isBlank(dir)) {
			return DEFAULT_OUTPUT_DIR;
		}
		return (dir.endsWith("/") || dir.endsWith("\\")) ? dir : dir + "/";
	}

	private static boolean isBlank(String s) {
		return s == null || s.isBlank();
	}
}
