package pseudo.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import util.PathResolver;

/**
 * Validated V3.3 run directory ({@code v33.run.dir}).
 * Enforces census/release directory isolation (including symlinked ancestors on non-existent leaves),
 * start-file presence, and atomic one-shot step claims.
 */
public final class RunFolder {

	public static final String RUN_DIR_KEY = "v33.run.dir";
	public static final String LEGACY_STAT_ROOT_KEY = "legacy.stat.root";
	public static final String V33_CENSUS_ROOT_KEY = "v33.census.root";
	public static final String START_FILE = "run_facts.start.json";

	private static final Pattern PREF_DIR_PATTERN = Pattern.compile("[0-9]{2}");
	private static final Pattern POP_FILE_PATTERN = Pattern.compile("population_([0-9]{5})\\.csv");
	private static final Pattern PERSONS_FILE_PATTERN = Pattern.compile("persons_([0-9]{5})\\.csv");
	private static final Pattern ACTIVITIES_FILE_PATTERN = Pattern.compile("activities_([0-9]{5})\\.csv");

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
		Path realRunDir = resolveRealAncestors(runDir);

		// Refuse forbidden trees before touching or inspecting files inside runDir.
		checkDisjointFromRootSetting(prop, LEGACY_STAT_ROOT_KEY, runDir, realRunDir);
		checkDisjointFromRootSetting(prop, V33_CENSUS_ROOT_KEY, runDir, realRunDir);
		checkNotInProtectedSubtree(runDir);
		checkNotInProtectedSubtree(realRunDir);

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

	public Path populationFactsFile() {
		return dir.resolve("facts").resolve("population_facts.json");
	}

	public Path householdsFile(String gcode) {
		PersonId.of(gcode, 0L, 1);
		String pref = gcode.substring(0, 2);
		return dir.resolve("tables").resolve("households").resolve(pref)
				.resolve("households_" + gcode + ".csv");
	}

	public Path personsFile(String gcode) {
		PersonId.of(gcode, 0L, 1);
		String pref = gcode.substring(0, 2);
		return dir.resolve("tables").resolve("persons").resolve(pref)
				.resolve("persons_" + gcode + ".csv");
	}

	public Path personFactsFile() {
		return dir.resolve("facts").resolve("person_facts.json");
	}

	public Path claimActivities(long runNumber) {
		requireNonNegativeRunNumber(runNumber);
		return claim("activities_" + runNumber);
	}

	public Path activitiesFile(long runNumber, String gcode) {
		requireNonNegativeRunNumber(runNumber);
		PersonId.of(gcode, 0L, 1);
		String pref = gcode.substring(0, 2);
		return dir.resolve("days")
				.resolve(Long.toString(runNumber))
				.resolve("activities")
				.resolve(pref)
				.resolve("activities_" + gcode + ".csv");
	}

	public Path daysInFile(long runNumber, String gcode) {
		requireNonNegativeRunNumber(runNumber);
		PersonId.of(gcode, 0L, 1);
		String pref = gcode.substring(0, 2);
		return dir.resolve("days")
				.resolve(Long.toString(runNumber))
				.resolve("activities")
				.resolve(pref)
				.resolve("daysin_" + gcode + ".csv");
	}

	public Path activityCountsFile(long runNumber) {
		requireNonNegativeRunNumber(runNumber);
		return dir.resolve("days")
				.resolve(Long.toString(runNumber))
				.resolve("activity_counts.json");
	}

	public Path claimPlain(long runNumber) {
		requireNonNegativeRunNumber(runNumber);
		return claim("plain_" + runNumber);
	}

	public Path plainTablesDir(long runNumber) {
		requireNonNegativeRunNumber(runNumber);
		return dir.resolve("days")
				.resolve(Long.toString(runNumber))
				.resolve("plain")
				.resolve("tables");
	}

	public Path plainTripCountsFile(long runNumber) {
		requireNonNegativeRunNumber(runNumber);
		return dir.resolve("days")
				.resolve(Long.toString(runNumber))
				.resolve("plain")
				.resolve("trip_counts.json");
	}

	public List<Path> listActivitiesFiles(long runNumber) {
		requireNonNegativeRunNumber(runNumber);
		Path actRoot = dir.resolve("days").resolve(Long.toString(runNumber)).resolve("activities");
		if (!Files.exists(actRoot)) {
			return Collections.emptyList();
		}
		if (!Files.isDirectory(actRoot)) {
			throw new IllegalStateException("Expected directory at " + actRoot);
		}
		List<Path> found = new ArrayList<>();
		try {
			List<Path> prefDirs;
			try (java.util.stream.Stream<Path> s = Files.list(actRoot)) {
				prefDirs = s.sorted(Comparator.comparing(p -> p.getFileName().toString()))
						.collect(Collectors.toList());
			}
			for (Path prefDir : prefDirs) {
				String prefName = prefDir.getFileName().toString();
				if (!Files.isDirectory(prefDir) || !PREF_DIR_PATTERN.matcher(prefName).matches()) {
					throw new IllegalStateException("Unexpected entry in activities folder: " + prefDir);
				}
				List<Path> files;
				try (java.util.stream.Stream<Path> s = Files.list(prefDir)) {
					files = s.sorted(Comparator.comparing(p -> p.getFileName().toString()))
							.filter(p -> p.getFileName().toString().startsWith("activities_"))
							.collect(Collectors.toList());
				}
				for (Path file : files) {
					String fileName = file.getFileName().toString();
					Matcher m = ACTIVITIES_FILE_PATTERN.matcher(fileName);
					if (!Files.isRegularFile(file) || !m.matches()
							|| !m.group(1).substring(0, 2).equals(prefName)) {
						throw new IllegalStateException(
								"Unexpected file in activities prefecture folder: " + file);
					}
					found.add(file);
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to list activities files in " + actRoot, e);
		}
		found.sort(Comparator.comparing(p -> p.getFileName().toString()));
		return Collections.unmodifiableList(found);
	}

	private static void requireNonNegativeRunNumber(long runNumber) {
		if (runNumber < 0L) {
			throw new IllegalArgumentException("run.number must be >= 0, got " + runNumber);
		}
	}

	public List<Path> listPopulationFiles() {
		Path popRoot = dir.resolve("population");
		if (!Files.exists(popRoot)) {
			return Collections.emptyList();
		}
		if (!Files.isDirectory(popRoot)) {
			throw new IllegalStateException("Expected directory at " + popRoot);
		}
		List<Path> found = new ArrayList<>();
		try {
			List<Path> prefDirs;
			try (java.util.stream.Stream<Path> s = Files.list(popRoot)) {
				prefDirs = s.sorted(Comparator.comparing(p -> p.getFileName().toString()))
						.collect(Collectors.toList());
			}
			for (Path prefDir : prefDirs) {
				String prefName = prefDir.getFileName().toString();
				if (!Files.isDirectory(prefDir) || !PREF_DIR_PATTERN.matcher(prefName).matches()) {
					throw new IllegalStateException("Unexpected entry in population folder: " + prefDir);
				}
				List<Path> files;
				try (java.util.stream.Stream<Path> s = Files.list(prefDir)) {
					files = s.sorted(Comparator.comparing(p -> p.getFileName().toString()))
							.collect(Collectors.toList());
				}
				for (Path file : files) {
					String fileName = file.getFileName().toString();
					Matcher m = POP_FILE_PATTERN.matcher(fileName);
					if (!Files.isRegularFile(file) || !m.matches()
							|| !m.group(1).substring(0, 2).equals(prefName)) {
						throw new IllegalStateException(
								"Unexpected file in population prefecture folder: " + file);
					}
					found.add(file);
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to list population files in " + popRoot, e);
		}
		found.sort(Comparator.comparing(p -> p.getFileName().toString()));
		return Collections.unmodifiableList(found);
	}

	public List<Path> listPersonsFiles() {
		Path personsRoot = dir.resolve("tables").resolve("persons");
		if (!Files.exists(personsRoot)) {
			return Collections.emptyList();
		}
		if (!Files.isDirectory(personsRoot)) {
			throw new IllegalStateException("Expected directory at " + personsRoot);
		}
		List<Path> found = new ArrayList<>();
		try {
			List<Path> prefDirs;
			try (java.util.stream.Stream<Path> s = Files.list(personsRoot)) {
				prefDirs = s.sorted(Comparator.comparing(p -> p.getFileName().toString()))
						.collect(Collectors.toList());
			}
			for (Path prefDir : prefDirs) {
				String prefName = prefDir.getFileName().toString();
				if (!Files.isDirectory(prefDir) || !PREF_DIR_PATTERN.matcher(prefName).matches()) {
					throw new IllegalStateException("Unexpected entry in persons folder: " + prefDir);
				}
				List<Path> files;
				try (java.util.stream.Stream<Path> s = Files.list(prefDir)) {
					files = s.sorted(Comparator.comparing(p -> p.getFileName().toString()))
							.collect(Collectors.toList());
				}
				for (Path file : files) {
					String fileName = file.getFileName().toString();
					Matcher m = PERSONS_FILE_PATTERN.matcher(fileName);
					if (!Files.isRegularFile(file) || !m.matches()
							|| !m.group(1).substring(0, 2).equals(prefName)) {
						throw new IllegalStateException(
								"Unexpected file in persons prefecture folder: " + file);
					}
					found.add(file);
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to list persons files in " + personsRoot, e);
		}
		found.sort(Comparator.comparing(p -> p.getFileName().toString()));
		return Collections.unmodifiableList(found);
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
					RUN_DIR_KEY + " already has ." + stepName.trim() + ".started; refusing second start in " + dir
							+ "; a new run folder is needed", e);
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to create step marker " + marker, e);
		}
	}

	private static void checkDisjointFromRootSetting(
			Properties prop, String settingKey, Path runDir, Path realRunDir) {
		String rawRoot = prop.getProperty(settingKey);
		if (rawRoot == null || rawRoot.trim().isEmpty()) {
			return;
		}
		Path root = Paths.get(PathResolver.resolve(rawRoot.trim())).toAbsolutePath().normalize();
		Path realRoot = resolveRealAncestors(root);
		if (runDir.startsWith(root) || root.startsWith(runDir)
				|| realRunDir.startsWith(realRoot) || realRoot.startsWith(realRunDir)) {
			throw new IllegalStateException(
					RUN_DIR_KEY + " (" + runDir + ") must not overlap " + settingKey + " (" + root + ")");
		}
	}

	private static Path resolveRealAncestors(Path normalizedAbsPath) {
		Path cur = normalizedAbsPath;
		while (cur != null && !Files.exists(cur)) {
			cur = cur.getParent();
		}
		if (cur == null) {
			return normalizedAbsPath;
		}
		try {
			Path realBase = cur.toRealPath();
			Path rel = cur.relativize(normalizedAbsPath);
			return realBase.resolve(rel).normalize();
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to resolve real path for " + normalizedAbsPath, e);
		}
	}

	private static void checkNotInProtectedSubtree(Path path) {
		int n = path.getNameCount();
		for (int i = 0; i + 2 < n; i++) {
			String a = path.getName(i).toString();
			String b = path.getName(i + 1).toString();
			String c = path.getName(i + 2).toString();
			if ("data".equalsIgnoreCase(a) && "census".equalsIgnoreCase(b) && "person".equalsIgnoreCase(c)) {
				throw new IllegalStateException(
						RUN_DIR_KEY + " (" + path + ") must not be at or inside data/census/person");
			}
		}
		for (int i = 0; i + 1 < n; i++) {
			String a = path.getName(i).toString();
			String b = path.getName(i + 1).toString();
			if ("10_people".equalsIgnoreCase(a) && "releases".equalsIgnoreCase(b)) {
				throw new IllegalStateException(
						RUN_DIR_KEY + " (" + path + ") must not be at or inside 10_people/releases");
			}
		}
	}
}
