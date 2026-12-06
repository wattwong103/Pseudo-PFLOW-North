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
import java.util.Set;

import pseudo.core.PointFormat;
import pseudo.res.ELabor;
import pseudo.res.EPurpose;

/**
 * Reader and writer for the V3.3 hand-off between {@code ActivityGenerator} and the trip steps:
 * {@code days/<runNumber>/activities/<pref>/activities_<gcode>.csv} and {@code daysin_<gcode>.csv}.
 */
public final class ActivityHandoffAccessor {

	public static final String ACTIVITIES_HEADER =
			"person_id,seq,transition_s,purpose,lon,lat,place_kind,place_fallback";
	public static final String DAYSIN_HEADER =
			"person_id,labor_today,dropped_activities";

	private static final Set<String> VALID_PLACE_KINDS = Set.of(
			"home", "work", "school", "shop", "restaurant", "hospital", "building");
	private static final Set<String> FALLBACK_CAPABLE_PLACE_KINDS = Set.of(
			"shop", "restaurant", "hospital", "building");

	private ActivityHandoffAccessor() {
	}

	public static final class ActivityRow {
		public final long personId;
		public final int seq;
		public final long transitionS;
		public final int purpose;
		public final double lon;
		public final double lat;
		public final String placeKind;
		public final int placeFallback;

		public ActivityRow(
				long personId,
				int seq,
				long transitionS,
				int purpose,
				double lon,
				double lat,
				String placeKind,
				int placeFallback) {
			if (personId <= 0L) {
				throw new IllegalArgumentException("personId must be positive: " + personId);
			}
			if (seq < 1) {
				throw new IllegalArgumentException("seq must be >= 1: " + seq);
			}
			if (transitionS < 0L) {
				throw new IllegalArgumentException("transition_s must be >= 0: " + transitionS);
			}
			if (EPurpose.getType(purpose) == null) {
				throw new IllegalArgumentException("Invalid purpose code: " + purpose);
			}
			if (!Double.isFinite(lon) || !Double.isFinite(lat)) {
				throw new IllegalArgumentException("Non-finite activity coordinates: " + lon + "," + lat);
			}
			if (placeKind == null || !VALID_PLACE_KINDS.contains(placeKind)) {
				throw new IllegalArgumentException("Invalid place_kind: " + placeKind);
			}
			if (placeFallback != 0 && placeFallback != 1) {
				throw new IllegalArgumentException("place_fallback must be 0 or 1: " + placeFallback);
			}
			if (placeFallback == 1 && !FALLBACK_CAPABLE_PLACE_KINDS.contains(placeKind)) {
				throw new IllegalArgumentException(
						"place_fallback=1 is not allowed on place_kind=" + placeKind);
			}
			this.personId = personId;
			this.seq = seq;
			this.transitionS = transitionS;
			this.purpose = purpose;
			this.lon = Double.parseDouble(PointFormat.lonLat(lon));
			this.lat = Double.parseDouble(PointFormat.lonLat(lat));
			this.placeKind = placeKind;
			this.placeFallback = placeFallback;
		}

		public long personId() { return personId; }
		public int seq() { return seq; }
		public long transitionS() { return transitionS; }
		public int purpose() { return purpose; }
		public double lon() { return lon; }
		public double lat() { return lat; }
		public String placeKind() { return placeKind; }
		public int placeFallback() { return placeFallback; }

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof ActivityRow)) return false;
			ActivityRow that = (ActivityRow) o;
			return personId == that.personId
					&& seq == that.seq
					&& transitionS == that.transitionS
					&& purpose == that.purpose
					&& Double.compare(that.lon, lon) == 0
					&& Double.compare(that.lat, lat) == 0
					&& placeFallback == that.placeFallback
					&& placeKind.equals(that.placeKind);
		}

		@Override
		public int hashCode() {
			return Objects.hash(personId, seq, transitionS, purpose, lon, lat, placeKind, placeFallback);
		}
	}

	public static final class PersonDayInput {
		public final long personId;
		public final int laborToday;
		public final int droppedActivities;
		public final List<ActivityRow> activities;

		public PersonDayInput(
				long personId,
				int laborToday,
				int droppedActivities,
				List<ActivityRow> activities) {
			if (personId <= 0L) {
				throw new IllegalArgumentException("personId must be positive: " + personId);
			}
			if (ELabor.getType(laborToday) == null) {
				throw new IllegalArgumentException("Invalid labor_today: " + laborToday);
			}
			if (droppedActivities < 0) {
				throw new IllegalArgumentException(
						"dropped_activities must be >= 0: " + droppedActivities);
			}
			Objects.requireNonNull(activities, "activities");
			if (activities.isEmpty()) {
				throw new IllegalArgumentException("activities must not be empty for person " + personId);
			}
			List<ActivityRow> copy = new ArrayList<>(activities.size());
			for (int i = 0; i < activities.size(); i++) {
				ActivityRow row = Objects.requireNonNull(activities.get(i), "activity row");
				if (row.personId != personId) {
					throw new IllegalArgumentException(
							"Activity row person_id " + row.personId + " != " + personId);
				}
				if (row.seq != i + 1) {
					throw new IllegalArgumentException(
							"Expected seq=" + (i + 1) + ", got " + row.seq + " for person " + personId);
				}
				if (i == 0) {
					if (row.transitionS != 0L || row.purpose != 1
							|| !"home".equals(row.placeKind) || row.placeFallback != 0) {
						throw new IllegalArgumentException(
								"First activity for person " + personId
										+ " must be home at transition_s=0 with purpose=1 and place_fallback=0");
					}
				} else if (row.transitionS < copy.get(i - 1).transitionS) {
					throw new IllegalArgumentException(
							"Out-of-order transition_s for person " + personId + ": "
									+ copy.get(i - 1).transitionS + " -> " + row.transitionS);
				}
				copy.add(row);
			}
			this.personId = personId;
			this.laborToday = laborToday;
			this.droppedActivities = droppedActivities;
			this.activities = Collections.unmodifiableList(copy);
		}

		public long personId() { return personId; }
		public int laborToday() { return laborToday; }
		public int droppedActivities() { return droppedActivities; }
		public List<ActivityRow> activities() { return activities; }

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof PersonDayInput)) return false;
			PersonDayInput that = (PersonDayInput) o;
			return personId == that.personId
					&& laborToday == that.laborToday
					&& droppedActivities == that.droppedActivities
					&& activities.equals(that.activities);
		}

		@Override
		public int hashCode() {
			return Objects.hash(personId, laborToday, droppedActivities, activities);
		}
	}

	public static void write(
			Path activitiesPath,
			Path daysInPath,
			Collection<PersonDayInput> days) {
		Objects.requireNonNull(activitiesPath, "activitiesPath");
		Objects.requireNonNull(daysInPath, "daysInPath");
		Objects.requireNonNull(days, "days");

		List<PersonDayInput> sorted = new ArrayList<>(days);
		sorted.sort(Comparator.comparingLong(d -> d.personId));
		for (int i = 1; i < sorted.size(); i++) {
			if (sorted.get(i).personId == sorted.get(i - 1).personId) {
				throw new IllegalArgumentException(
						"Duplicate person_id " + sorted.get(i).personId + " in activity hand-off");
			}
		}

		try {
			Path actParent = activitiesPath.getParent();
			if (actParent != null) {
				Files.createDirectories(actParent);
			}
			Path daysParent = daysInPath.getParent();
			if (daysParent != null) {
				Files.createDirectories(daysParent);
			}

			try (BufferedWriter actWriter = Files.newBufferedWriter(
					activitiesPath, StandardCharsets.UTF_8,
					StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
				 BufferedWriter daysWriter = Files.newBufferedWriter(
					daysInPath, StandardCharsets.UTF_8,
					StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {

				actWriter.write(ACTIVITIES_HEADER);
				actWriter.write('\n');

				daysWriter.write(DAYSIN_HEADER);
				daysWriter.write('\n');

				StringBuilder sb = new StringBuilder(96);
				for (PersonDayInput d : sorted) {
					sb.setLength(0);
					sb.append(d.personId).append(',')
							.append(d.laborToday).append(',')
							.append(d.droppedActivities).append('\n');
					daysWriter.write(sb.toString());

					for (ActivityRow a : d.activities) {
						sb.setLength(0);
						sb.append(a.personId).append(',')
								.append(a.seq).append(',')
								.append(a.transitionS).append(',')
								.append(a.purpose).append(',')
								.append(PointFormat.lonLat(a.lon)).append(',')
								.append(PointFormat.lonLat(a.lat)).append(',')
								.append(a.placeKind).append(',')
								.append(a.placeFallback).append('\n');
						actWriter.write(sb.toString());
					}
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException(
					"Failed to write activity hand-off files (" + activitiesPath + ", " + daysInPath + ")", e);
		}
	}

	public static List<PersonDayInput> read(Path activitiesPath, Path daysInPath) {
		Objects.requireNonNull(activitiesPath, "activitiesPath");
		Objects.requireNonNull(daysInPath, "daysInPath");

		Map<Long, int[]> daysMeta = readDaysInMeta(daysInPath);
		Map<Long, List<ActivityRow>> actsByPerson = readActivitiesGrouped(activitiesPath);

		if (!daysMeta.keySet().equals(actsByPerson.keySet())) {
			throw new IllegalArgumentException(
					"person_id mismatch between " + daysInPath + " and " + activitiesPath);
		}

		List<PersonDayInput> result = new ArrayList<>(daysMeta.size());
		for (Map.Entry<Long, int[]> entry : daysMeta.entrySet()) {
			long pid = entry.getKey();
			int[] meta = entry.getValue();
			result.add(new PersonDayInput(pid, meta[0], meta[1], actsByPerson.get(pid)));
		}
		return Collections.unmodifiableList(result);
	}

	private static Map<Long, int[]> readDaysInMeta(Path daysInPath) {
		Map<Long, int[]> out = new LinkedHashMap<>();
		int lineNo = 0;
		try (BufferedReader br = Files.newBufferedReader(daysInPath, StandardCharsets.UTF_8)) {
			String header = br.readLine();
			lineNo = 1;
			if (!DAYSIN_HEADER.equals(header)) {
				throw new IllegalArgumentException("Unexpected daysin header in " + daysInPath + ": " + header);
			}
			long prevPid = 0L;
			String line;
			while ((line = br.readLine()) != null) {
				lineNo++;
				String[] c = line.split(",", -1);
				if (c.length != 3) {
					throw new IllegalArgumentException("Expected 3 columns, got " + c.length);
				}
				long pid = Long.parseLong(c[0]);
				int laborToday = Integer.parseInt(c[1]);
				int dropped = Integer.parseInt(c[2]);
				if (pid <= 0L || (prevPid != 0L && pid <= prevPid)) {
					throw new IllegalArgumentException(
							"Unsorted, non-positive or duplicate person_id " + pid + " after " + prevPid);
				}
				prevPid = pid;
				out.put(pid, new int[]{laborToday, dropped});
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + daysInPath + " at line " + lineNo, e);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(
					"Malformed row in " + daysInPath + " at line " + lineNo + ": " + e.getMessage(), e);
		}
		return out;
	}

	private static Map<Long, List<ActivityRow>> readActivitiesGrouped(Path activitiesPath) {
		Map<Long, List<ActivityRow>> out = new LinkedHashMap<>();
		int lineNo = 0;
		try (BufferedReader br = Files.newBufferedReader(activitiesPath, StandardCharsets.UTF_8)) {
			String header = br.readLine();
			lineNo = 1;
			if (!ACTIVITIES_HEADER.equals(header)) {
				throw new IllegalArgumentException(
						"Unexpected activities header in " + activitiesPath + ": " + header);
			}
			long prevPid = 0L;
			int prevSeq = 0;
			String line;
			while ((line = br.readLine()) != null) {
				lineNo++;
				String[] c = line.split(",", -1);
				if (c.length != 8) {
					throw new IllegalArgumentException("Expected 8 columns, got " + c.length);
				}
				ActivityRow row = new ActivityRow(
						Long.parseLong(c[0]),
						Integer.parseInt(c[1]),
						Long.parseLong(c[2]),
						Integer.parseInt(c[3]),
						Double.parseDouble(c[4]),
						Double.parseDouble(c[5]),
						c[6],
						Integer.parseInt(c[7]));
				if (prevPid != 0L) {
					if (row.personId < prevPid) {
						throw new IllegalArgumentException(
								"Unsorted person_id " + row.personId + " after " + prevPid);
					}
					if (row.personId == prevPid && row.seq != prevSeq + 1) {
						throw new IllegalArgumentException(
								"Expected seq=" + (prevSeq + 1) + " after " + prevSeq + ", got " + row.seq);
					}
					if (row.personId > prevPid && row.seq != 1) {
						throw new IllegalArgumentException(
								"First row of person " + row.personId + " must have seq=1, got " + row.seq);
					}
				} else if (row.seq != 1) {
					throw new IllegalArgumentException(
							"First row of person " + row.personId + " must have seq=1, got " + row.seq);
				}
				prevPid = row.personId;
				prevSeq = row.seq;
				out.computeIfAbsent(row.personId, k -> new ArrayList<>()).add(row);
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + activitiesPath + " at line " + lineNo, e);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(
					"Malformed row in " + activitiesPath + " at line " + lineNo + ": " + e.getMessage(), e);
		}
		return out;
	}
}
