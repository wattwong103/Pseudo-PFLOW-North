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
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import pseudo.core.PointFormat;

/**
 * Reader and writer for {@code tables/households/<pref>/households_<gcode>.csv}
 * and {@code tables/persons/<pref>/persons_<gcode>.csv} of layout {@code ppflow_tables_v1}.
 */
public final class PersonsTableAccessor {

	public static final String HOUSEHOLDS_HEADER =
			"household_id,gcode,home_lon,home_lat,family_type,members,car_members";
	public static final String PERSONS_HEADER =
			"person_id,household_id,gcode,age,gender,age_class,role,labor,car_access,bicycle,anchor_type,anchor_lon,anchor_lat,anchor_gcode,weight";

	private PersonsTableAccessor() {
	}

	public static final class HouseholdRow {
		public final String householdId;
		public final String gcode;
		public final double homeLon;
		public final double homeLat;
		public final int familyType;
		public final int members;
		public final int carMembers;

		public HouseholdRow(
				String householdId,
				String gcode,
				double homeLon,
				double homeLat,
				int familyType,
				int members,
				int carMembers) {
			if (householdId == null || householdId.isEmpty()) {
				throw new IllegalArgumentException("householdId must be non-empty");
			}
			if (gcode == null || gcode.isEmpty()) {
				throw new IllegalArgumentException("gcode must be non-empty");
			}
			if (!Double.isFinite(homeLon) || !Double.isFinite(homeLat)) {
				throw new IllegalArgumentException("Non-finite household coordinates");
			}
			if (members < 1 || carMembers < 0 || carMembers > members) {
				throw new IllegalArgumentException(
						"Invalid household member counts: members=" + members + ", carMembers=" + carMembers);
			}
			this.householdId = householdId;
			this.gcode = gcode;
			this.homeLon = homeLon;
			this.homeLat = homeLat;
			this.familyType = familyType;
			this.members = members;
			this.carMembers = carMembers;
		}

		public String householdId() { return householdId; }
		public String gcode() { return gcode; }
		public double homeLon() { return homeLon; }
		public double homeLat() { return homeLat; }
		public int familyType() { return familyType; }
		public int members() { return members; }
		public int carMembers() { return carMembers; }

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof HouseholdRow)) return false;
			HouseholdRow that = (HouseholdRow) o;
			return Double.compare(that.homeLon, homeLon) == 0
					&& Double.compare(that.homeLat, homeLat) == 0
					&& familyType == that.familyType
					&& members == that.members
					&& carMembers == that.carMembers
					&& householdId.equals(that.householdId)
					&& gcode.equals(that.gcode);
		}

		@Override
		public int hashCode() {
			return Objects.hash(householdId, gcode, homeLon, homeLat, familyType, members, carMembers);
		}
	}

	public static final class PersonRow {
		public final long personId;
		public final String householdId;
		public final String gcode;
		public final int age;
		public final int gender;
		public final int ageClass;
		public final String role;
		public final int labor;
		public final int carAccess;
		public final int bicycle;
		public final String anchorType;
		public final Double anchorLon;
		public final Double anchorLat;
		public final String anchorGcode;
		public final double weight;

		public PersonRow(
				long personId,
				String householdId,
				String gcode,
				int age,
				int gender,
				int ageClass,
				String role,
				int labor,
				int carAccess,
				int bicycle,
				String anchorType,
				Double anchorLon,
				Double anchorLat,
				double weight) {
			this(personId, householdId, gcode, age, gender, ageClass, role, labor, carAccess, bicycle,
					anchorType, anchorLon, anchorLat, null, weight);
		}

		public PersonRow(
				long personId,
				String householdId,
				String gcode,
				int age,
				int gender,
				int ageClass,
				String role,
				int labor,
				int carAccess,
				int bicycle,
				String anchorType,
				Double anchorLon,
				Double anchorLat,
				String anchorGcode,
				double weight) {
			if (personId <= 0L) {
				throw new IllegalArgumentException("personId must be positive: " + personId);
			}
			if (householdId == null || householdId.isEmpty()) {
				throw new IllegalArgumentException("householdId must be non-empty");
			}
			if (gcode == null || gcode.isEmpty()) {
				throw new IllegalArgumentException("gcode must be non-empty");
			}
			if (role == null || role.isEmpty()) {
				throw new IllegalArgumentException("role must be non-empty");
			}
			if (carAccess != 0 && carAccess != 1) {
				throw new IllegalArgumentException("car_access must be 0 or 1: " + carAccess);
			}
			if (bicycle != 0 && bicycle != 1) {
				throw new IllegalArgumentException("bicycle must be 0 or 1: " + bicycle);
			}
			boolean hasType = anchorType != null;
			boolean hasLon = anchorLon != null;
			boolean hasLat = anchorLat != null;
			boolean hasGcode = anchorGcode != null;
			if (hasType != hasLon || hasType != hasLat || hasType != hasGcode) {
				throw new IllegalArgumentException(
						"anchor_type, anchor_lon, anchor_lat and anchor_gcode must all be filled or all be null");
			}
			if (hasType) {
				if (!"work".equals(anchorType) && !"school".equals(anchorType)) {
					throw new IllegalArgumentException("Invalid anchor_type: " + anchorType);
				}
				if (!Double.isFinite(anchorLon) || !Double.isFinite(anchorLat)) {
					throw new IllegalArgumentException("Non-finite anchor coordinates");
				}
				if (!isFiveDigitCode(anchorGcode)) {
					throw new IllegalArgumentException(
							"anchor_gcode must be a 5-digit municipality code: " + anchorGcode);
				}
			}
			if (!Double.isFinite(weight) || weight <= 0.0) {
				throw new IllegalArgumentException("weight must be finite and positive: " + weight);
			}
			this.personId = personId;
			this.householdId = householdId;
			this.gcode = gcode;
			this.age = age;
			this.gender = gender;
			this.ageClass = ageClass;
			this.role = role;
			this.labor = labor;
			this.carAccess = carAccess;
			this.bicycle = bicycle;
			this.anchorType = anchorType;
			this.anchorLon = anchorLon;
			this.anchorLat = anchorLat;
			this.anchorGcode = anchorGcode;
			this.weight = weight;
		}

		public long personId() { return personId; }
		public String householdId() { return householdId; }
		public String gcode() { return gcode; }
		public int age() { return age; }
		public int gender() { return gender; }
		public int ageClass() { return ageClass; }
		public String role() { return role; }
		public int labor() { return labor; }
		public int carAccess() { return carAccess; }
		public boolean carAccessBool() { return carAccess == 1; }
		public int bicycle() { return bicycle; }
		public boolean bicycleBool() { return bicycle == 1; }
		public String anchorType() { return anchorType; }
		public Double anchorLon() { return anchorLon; }
		public Double anchorLat() { return anchorLat; }
		public String anchorGcode() { return anchorGcode; }
		public boolean hasAnchor() { return anchorType != null; }
		public double weight() { return weight; }

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof PersonRow)) return false;
			PersonRow that = (PersonRow) o;
			return personId == that.personId
					&& age == that.age
					&& gender == that.gender
					&& ageClass == that.ageClass
					&& labor == that.labor
					&& carAccess == that.carAccess
					&& bicycle == that.bicycle
					&& Double.compare(that.weight, weight) == 0
					&& householdId.equals(that.householdId)
					&& gcode.equals(that.gcode)
					&& role.equals(that.role)
					&& Objects.equals(anchorType, that.anchorType)
					&& Objects.equals(anchorLon, that.anchorLon)
					&& Objects.equals(anchorLat, that.anchorLat)
					&& Objects.equals(anchorGcode, that.anchorGcode);
		}

		@Override
		public int hashCode() {
			return Objects.hash(personId, householdId, gcode, age, gender, ageClass, role,
					labor, carAccess, bicycle, anchorType, anchorLon, anchorLat, anchorGcode, weight);
		}
	}

	private static boolean isFiveDigitCode(String s) {
		if (s == null || s.length() != 5) {
			return false;
		}
		for (int i = 0; i < 5; i++) {
			char ch = s.charAt(i);
			if (ch < '0' || ch > '9') {
				return false;
			}
		}
		return true;
	}

	public static int compareCodePoints(String a, String b) {
		int i = 0;
		int j = 0;
		int lenA = a.length();
		int lenB = b.length();
		while (i < lenA && j < lenB) {
			int cpA = a.codePointAt(i);
			int cpB = b.codePointAt(j);
			if (cpA != cpB) {
				return Integer.compare(cpA, cpB);
			}
			i += Character.charCount(cpA);
			j += Character.charCount(cpB);
		}
		return Integer.compare(lenA - i, lenB - j);
	}

	public static void writeHouseholds(Path path, Collection<HouseholdRow> rows) {
		Objects.requireNonNull(path, "path");
		Objects.requireNonNull(rows, "rows");

		List<HouseholdRow> sorted = new ArrayList<>(rows);
		sorted.sort((a, b) -> compareCodePoints(a.householdId, b.householdId));
		for (int i = 1; i < sorted.size(); i++) {
			if (sorted.get(i).householdId.equals(sorted.get(i - 1).householdId)) {
				throw new IllegalArgumentException(
						"Duplicate household_id " + sorted.get(i).householdId + " when writing " + path);
			}
		}

		try {
			Path parent = path.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			try (BufferedWriter bw = Files.newBufferedWriter(
					path, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
				bw.write(HOUSEHOLDS_HEADER);
				bw.write('\n');
				for (HouseholdRow r : sorted) {
					StringBuilder sb = new StringBuilder(64);
					sb.append(r.householdId).append(',')
							.append(r.gcode).append(',')
							.append(PointFormat.lonLat(r.homeLon)).append(',')
							.append(PointFormat.lonLat(r.homeLat)).append(',')
							.append(r.familyType).append(',')
							.append(r.members).append(',')
							.append(r.carMembers).append('\n');
					bw.write(sb.toString());
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to write households table " + path, e);
		}
	}

	public static void writePersons(Path path, Collection<PersonRow> rows) {
		Objects.requireNonNull(path, "path");
		Objects.requireNonNull(rows, "rows");

		List<PersonRow> sorted = new ArrayList<>(rows);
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
				bw.write(PERSONS_HEADER);
				bw.write('\n');
				for (PersonRow r : sorted) {
					StringBuilder sb = new StringBuilder(96);
					sb.append(r.personId).append(',')
							.append(r.householdId).append(',')
							.append(r.gcode).append(',')
							.append(r.age).append(',')
							.append(r.gender).append(',')
							.append(r.ageClass).append(',')
							.append(r.role).append(',')
							.append(r.labor).append(',')
							.append(r.carAccess).append(',')
							.append(r.bicycle).append(',')
							.append(r.anchorType != null ? r.anchorType : "").append(',')
							.append(r.anchorLon != null ? PointFormat.lonLat(r.anchorLon) : "").append(',')
							.append(r.anchorLat != null ? PointFormat.lonLat(r.anchorLat) : "").append(',')
							.append(r.anchorGcode != null ? r.anchorGcode : "").append(',')
							.append(PointFormat.weight(r.weight)).append('\n');
					bw.write(sb.toString());
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to write persons table " + path, e);
		}
	}

	public static Map<String, HouseholdRow> readHouseholds(Path path) {
		Objects.requireNonNull(path, "path");
		Map<String, HouseholdRow> out = new LinkedHashMap<>();
		int lineNo = 0;
		try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
			String header = br.readLine();
			lineNo = 1;
			if (!HOUSEHOLDS_HEADER.equals(header)) {
				throw new IllegalArgumentException("Unexpected households header in " + path + ": " + header);
			}
			String prevKey = null;
			String line;
			while ((line = br.readLine()) != null) {
				lineNo++;
				String[] c = line.split(",", -1);
				if (c.length != 7) {
					throw new IllegalArgumentException("Expected 7 columns, got " + c.length);
				}
				HouseholdRow row = new HouseholdRow(
						c[0],
						c[1],
						Double.parseDouble(c[2]),
						Double.parseDouble(c[3]),
						Integer.parseInt(c[4]),
						Integer.parseInt(c[5]),
						Integer.parseInt(c[6]));
				if (prevKey != null && compareCodePoints(prevKey, row.householdId) >= 0) {
					throw new IllegalArgumentException(
							"Unsorted or duplicate household_id: " + row.householdId + " after " + prevKey);
				}
				prevKey = row.householdId;
				out.put(row.householdId, row);
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read households table " + path + " at line " + lineNo, e);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(
					"Malformed row in " + path + " at line " + lineNo + ": " + e.getMessage(), e);
		}
		return Collections.unmodifiableMap(out);
	}

	public static List<PersonRow> readPersons(Path path) {
		Objects.requireNonNull(path, "path");
		List<PersonRow> out = new ArrayList<>();
		int lineNo = 0;
		try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
			String header = br.readLine();
			lineNo = 1;
			if (!PERSONS_HEADER.equals(header)) {
				throw new IllegalArgumentException("Unexpected persons header in " + path + ": " + header);
			}
			long prevId = 0L;
			String line;
			while ((line = br.readLine()) != null) {
				lineNo++;
				String[] c = line.split(",", -1);
				if (c.length != 15) {
					throw new IllegalArgumentException("Expected 15 columns, got " + c.length);
				}
				String anchorType = c[10].isEmpty() ? null : c[10];
				Double anchorLon = c[11].isEmpty() ? null : Double.parseDouble(c[11]);
				Double anchorLat = c[12].isEmpty() ? null : Double.parseDouble(c[12]);
				String anchorGcode = c[13].isEmpty() ? null : c[13];
				PersonRow row = new PersonRow(
						Long.parseLong(c[0]),
						c[1],
						c[2],
						Integer.parseInt(c[3]),
						Integer.parseInt(c[4]),
						Integer.parseInt(c[5]),
						c[6],
						Integer.parseInt(c[7]),
						Integer.parseInt(c[8]),
						Integer.parseInt(c[9]),
						anchorType,
						anchorLon,
						anchorLat,
						anchorGcode,
						Double.parseDouble(c[14]));
				if (prevId != 0L && row.personId <= prevId) {
					throw new IllegalArgumentException(
							"Unsorted or duplicate person_id: " + row.personId + " after " + prevId);
				}
				prevId = row.personId;
				out.add(row);
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read persons table " + path + " at line " + lineNo, e);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(
					"Malformed row in " + path + " at line " + lineNo + ": " + e.getMessage(), e);
		}
		return Collections.unmodifiableList(out);
	}
}
