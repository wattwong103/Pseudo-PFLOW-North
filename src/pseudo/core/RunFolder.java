package pseudo.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

import util.PathResolver;

/**
 * Validated V3.3 run directory ({@code v33.run.dir}).
 * Enforces census/release directory isolation, start-file presence, and one-shot step claims.
 */
public final class RunFolder {

	public static final String RUN_DIR_KEY = "v33.run.dir";
	public static final String LEGACY_STAT_ROOT_KEY = "legacy.stat.root";
	public static final String START_FILE = "run_facts.start.json";

	private final Path dir;

	private RunFolder(Path dir) {
		this.dir = dir;
	}

	public static RunFolder open(Properties prop) {
		if (prop == null) {
			throw new IllegalStateException(RUN_DIR_KEY + " is not set");
		}
		String raw = prop.getProperty(RUN_DIR_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			throw new IllegalStateException(RUN_DIR_KEY + " is not set");
		}
		Path runDir = Paths.get(PathResolver.resolve(raw.trim())).toAbsolutePath().normalize();

		// Refuse forbidden trees before touching or inspecting files inside runDir.
		String rawStatRoot = prop.getProperty(LEGACY_STAT_ROOT_KEY);
		if (rawStatRoot != null && !rawStatRoot.trim().isEmpty()) {
			Path statRoot = Paths.get(PathResolver.resolve(rawStatRoot.trim())).toAbsolutePath().normalize();
			if (runDir.startsWith(statRoot)) {
				throw new IllegalStateException(
						RUN_DIR_KEY + " (" + runDir + ") must not be at or inside "
								+ LEGACY_STAT_ROOT_KEY + " (" + statRoot + ")");
			}
			if (Files.exists(runDir) && Files.exists(statRoot)) {
				try {
					Path realRun = runDir.toRealPath();
					Path realStat = statRoot.toRealPath();
					if (realRun.startsWith(realStat)) {
						throw new IllegalStateException(
								RUN_DIR_KEY + " (" + realRun + ") resolves inside "
										+ LEGACY_STAT_ROOT_KEY + " (" + realStat + ")");
					}
				} catch (IOException e) {
					throw new UncheckedIOException("Failed to resolve real paths for " + RUN_DIR_KEY, e);
				}
			}
		}

		checkNotInProtectedSubtree(runDir);
		if (Files.exists(runDir)) {
			try {
				checkNotInProtectedSubtree(runDir.toRealPath());
			} catch (IOException e) {
				throw new UncheckedIOException("Failed to resolve real path for " + RUN_DIR_KEY, e);
			}
		}

		if (!Files.isDirectory(runDir)) {
			throw new IllegalStateException(RUN_DIR_KEY + " is not an existing directory: " + runDir);
		}
		Path startFile = runDir.resolve(START_FILE);
		if (!Files.isRegularFile(startFile)) {
			throw new IllegalStateException(RUN_DIR_KEY + " lacks " + START_FILE + ": " + runDir);
		}
		return new RunFolder(runDir);
	}

	public Path dir() {
		return dir;
	}

	public Path populationFile(String gcode) {
		PersonId.of(gcode, 0L, 1);
		String pref = gcode.substring(0, 2);
		return dir.resolve("population").resolve(pref).resolve("population_" + gcode + ".csv");
	}

	public Path claim(String stepName) {
		if (stepName == null || stepName.trim().isEmpty()
				|| stepName.contains("/") || stepName.contains("\\")) {
			throw new IllegalArgumentException("Invalid step name: " + stepName);
		}
		Path marker = dir.resolve("." + stepName.trim() + ".started");
		try {
			return Files.createFile(marker);
		} catch (FileAlreadyExistsException e) {
			throw new IllegalStateException(
					RUN_DIR_KEY + " already has ." + stepName.trim() + ".started; refusing second start in " + dir, e);
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to create step marker " + marker, e);
		}
	}

	private static void checkNotInProtectedSubtree(Path path) {
		int n = path.getNameCount();
		for (int i = 0; i + 2 < n; i++) {
			String a = path.getName(i).toString();
			String b = path.getName(i + 1).toString();
			String c = path.getName(i + 2).toString();
			if ("data".equals(a) && "census".equals(b) && "person".equals(c)) {
				throw new IllegalStateException(
						RUN_DIR_KEY + " (" + path + ") must not be at or inside data/census/person");
			}
		}
		for (int i = 0; i + 1 < n; i++) {
			String a = path.getName(i).toString();
			String b = path.getName(i + 1).toString();
			if ("10_people".equals(a) && "releases".equals(b)) {
				throw new IllegalStateException(
						RUN_DIR_KEY + " (" + path + ") must not be at or inside 10_people/releases");
			}
		}
	}
}
