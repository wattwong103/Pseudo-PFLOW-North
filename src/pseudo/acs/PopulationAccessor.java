package pseudo.acs;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reader and writer for {@code population/<pref>/population_<gcode>.csv}
 * and {@code facts/population_facts.json}.
 */
public final class PopulationAccessor {

	public static final String HEADER =
			"person_id,household_id,gcode,slot,role,age_class,age,gender,labor,home_lon,home_lat,family_type";

	private static final Pattern ENTRY_PATTERN =
			Pattern.compile("\"(\\d{5})\"\\s*:\\s*(\\d+)");

	private PopulationAccessor() {
	}

	public static final class PopulationRow {
		public final long personId;
		public final String householdId;
		public final String gcode;
		public final int slot;
		public final String role;
		public final int ageClass;
		public final int age;
		public final int gender;
		public final int labor;
		public final double homeLon;
		public final double homeLat;
		public final int familyType;

		public PopulationRow(
				long personId,
				String householdId,
				String gcode,
				int slot,
				String role,
				int ageClass,
				int age,
				int gender,
				int labor,
				double homeLon,
				double homeLat,
				int familyType) {
			this.personId = personId;
			this.householdId = Objects.requireNonNull(householdId, "householdId");
			this.gcode = Objects.requireNonNull(gcode, "gcode");
			this.slot = slot;
			this.role = Objects.requireNonNull(role, "role");
			this.ageClass = ageClass;
			this.age = age;
			this.gender = gender;
			this.labor = labor;
			this.homeLon = homeLon;
			this.homeLat = homeLat;
			this.familyType = familyType;
		}

		public long personId() { return personId; }
		public String householdId() { return householdId; }
		public String gcode() { return gcode; }
		public int slot() { return slot; }
		public String role() { return role; }
		public int ageClass() { return ageClass; }
		public int age() { return age; }
		public int gender() { return gender; }
		public int labor() { return labor; }
		public double homeLon() { return homeLon; }
		public double homeLat() { return homeLat; }
		public int familyType() { return familyType; }

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof PopulationRow)) return false;
			PopulationRow that = (PopulationRow) o;
			return personId == that.personId
					&& slot == that.slot
					&& ageClass == that.ageClass
					&& age == that.age
					&& gender == that.gender
					&& labor == that.labor
					&& Double.compare(that.homeLon, homeLon) == 0
					&& Double.compare(that.homeLat, homeLat) == 0
					&& familyType == that.familyType
					&& householdId.equals(that.householdId)
					&& gcode.equals(that.gcode)
					&& role.equals(that.role);
		}

		@Override
		public int hashCode() {
			return Objects.hash(personId, householdId, gcode, slot, role,
					ageClass, age, gender, labor, homeLon, homeLat, familyType);
		}
	}

	public static void write(Path path, List<PopulationRow> rows) {
		Objects.requireNonNull(path, "path");
		Objects.requireNonNull(rows, "rows");
		List<PopulationRow> sorted = new ArrayList<>(rows);
		sorted.sort(Comparator.comparingLong(r -> r.personId));
		for (int i = 1; i < sorted.size(); i++) {
			if (sorted.get(i).personId == sorted.get(i - 1).personId) {
				throw new IllegalArgumentException(
						"Duplicate person_id " + sorted.get(i).personId + " when writing " + path);
			}
		}
		try {
			Path parent = path.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			try (BufferedWriter bw = Files.newBufferedWriter(
					path, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
				bw.write(HEADER);
				bw.write('\n');
				for (PopulationRow r : sorted) {
					bw.write(String.format(
							Locale.ROOT,
							"%d,%s,%s,%d,%s,%d,%d,%d,%d,%.7f,%.7f,%d\n",
							r.personId,
							r.householdId,
							r.gcode,
							r.slot,
							r.role,
							r.ageClass,
							r.age,
							r.gender,
							r.labor,
							r.homeLon,
							r.homeLat,
							r.familyType));
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to write population file " + path, e);
		}
	}

	public static List<PopulationRow> read(Path path) {
		Objects.requireNonNull(path, "path");
		List<PopulationRow> rows = new ArrayList<>();
		int lineNo = 0;
		try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
			String header = br.readLine();
			lineNo = 1;
			if (!HEADER.equals(header)) {
				throw new IllegalArgumentException(
						"Unexpected header in " + path + ": " + header);
			}
			String line;
			while ((line = br.readLine()) != null) {
				lineNo++;
				String[] c = line.split(",", -1);
				if (c.length != 12) {
					throw new IllegalArgumentException(
							"Expected 12 columns, got " + c.length);
				}
				rows.add(new PopulationRow(
						Long.parseLong(c[0]),
						c[1],
						c[2],
						Integer.parseInt(c[3]),
						c[4],
						Integer.parseInt(c[5]),
						Integer.parseInt(c[6]),
						Integer.parseInt(c[7]),
						Integer.parseInt(c[8]),
						Double.parseDouble(c[9]),
						Double.parseDouble(c[10]),
						Integer.parseInt(c[11])));
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + path + " at line " + lineNo, e);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(
					"Malformed population row in " + path + " at line " + lineNo + ": " + e.getMessage(), e);
		}
		return rows;
	}

	public static void writePopulationFacts(
			Path path, long populationSeed, Map<String, Integer> rowsWithoutHomePoint) {
		Objects.requireNonNull(path, "path");
		Objects.requireNonNull(rowsWithoutHomePoint, "rowsWithoutHomePoint");
		Map<String, Integer> sorted = new TreeMap<>(rowsWithoutHomePoint);
		StringBuilder sb = new StringBuilder();
		sb.append("{\n");
		sb.append("  \"population_seed\": ").append(populationSeed).append(",\n");
		sb.append("  \"rows_without_home_point\": {");
		int idx = 0;
		for (Map.Entry<String, Integer> entry : sorted.entrySet()) {
			if (idx++ > 0) {
				sb.append(",");
			}
			sb.append("\n    \"").append(entry.getKey()).append("\": ").append(entry.getValue());
		}
		if (!sorted.isEmpty()) {
			sb.append("\n  ");
		}
		sb.append("}\n}\n");
		try {
			Path parent = path.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Files.writeString(
					path, sb.toString(), StandardCharsets.UTF_8,
					StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to write population facts " + path, e);
		}
	}

	public static Map<String, Integer> readRowsWithoutHomePoint(Path path) {
		Objects.requireNonNull(path, "path");
		try {
			String text = Files.readString(path, StandardCharsets.UTF_8);
			int blockIdx = text.indexOf("\"rows_without_home_point\"");
			if (blockIdx < 0) {
				throw new IllegalArgumentException("Missing rows_without_home_point in " + path);
			}
			int openBrace = text.indexOf('{', blockIdx);
			int closeBrace = text.indexOf('}', openBrace);
			if (openBrace < 0 || closeBrace < 0) {
				throw new IllegalArgumentException("Malformed rows_without_home_point object in " + path);
			}
			String body = text.substring(openBrace + 1, closeBrace);
			Map<String, Integer> out = new TreeMap<>();
			Matcher m = ENTRY_PATTERN.matcher(body);
			while (m.find()) {
				out.put(m.group(1), Integer.parseInt(m.group(2)));
			}
			return Collections.unmodifiableMap(out);
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read population facts " + path, e);
		}
	}
}
