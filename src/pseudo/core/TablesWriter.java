package pseudo.core;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Thread-safe writer for {@code days}, {@code stays}, {@code trips}, and {@code legs} of one municipality
 * in layout {@code ppflow_tables_v1}.
 *
 * <p>Normalises each {@link PersonDay} on {@link #add(PersonDay)}, sorts rows by schema key on
 * {@link #close()}, and writes UTF-8 CSV files with LF line endings, no byte-order mark, and
 * {@link StandardOpenOption#CREATE_NEW}.
 */
public final class TablesWriter implements AutoCloseable {

	public static final String DAYS_HEADER =
			"person_id,labor_today,day_type,dropped_activities";
	public static final String STAYS_HEADER =
			"person_id,seq,purpose,lon,lat,place_kind,place_fallback,start_s,end_s";
	public static final String TRIPS_HEADER =
			"person_id,seq,from_seq,to_seq,dep_s,arr_s,mode,car_role,straight_m,route_m,fallback,n_legs";
	public static final String LEGS_HEADER =
			"person_id,trip_seq,leg_seq,mode,car_role,from_lon,from_lat,to_lon,to_lat,dep_s,arr_s";

	private final Path tablesDir;
	private final String gcode;
	private final String pref;
	private final List<PersonDay> days = new ArrayList<>();
	private boolean hasTime = false;
	private long largestTime = 0L;
	private boolean closed = false;

	public TablesWriter(Path tablesDir, String gcode) {
		this.tablesDir = Objects.requireNonNull(tablesDir, "tablesDir");
		PersonId.of(gcode, 0L, 1);
		this.gcode = gcode;
		this.pref = gcode.substring(0, 2);
	}

	public synchronized void add(PersonDay day) {
		if (closed) {
			throw new IllegalStateException("TablesWriter for " + gcode + " is already closed");
		}
		Objects.requireNonNull(day, "day");
		day.normalise();

		PersonDay snapshot = new PersonDay(
				day.personId(),
				day.laborToday(),
				day.droppedActivities(),
				day.stays(),
				day.trips());
		days.add(snapshot);

		for (Stay s : snapshot.stays()) {
			noteTime(s.startS());
			noteTime(s.endS());
		}
		for (TripRow t : snapshot.trips()) {
			noteTime(t.depS());
			noteTime(t.arrS());
			for (LegRow l : t.legs()) {
				noteTime(l.depS());
				noteTime(l.arrS());
			}
		}
	}

	public synchronized long largestTimeValue() {
		return hasTime ? largestTime : 0L;
	}

	private void noteTime(long t) {
		if (!hasTime || t > largestTime) {
			largestTime = t;
			hasTime = true;
		}
	}

	@Override
	public synchronized void close() {
		if (closed) {
			return;
		}
		closed = true;

		List<PersonDay> sorted = new ArrayList<>(days);
		sorted.sort(Comparator.comparingLong(PersonDay::personId));
		for (int i = 1; i < sorted.size(); i++) {
			if (sorted.get(i).personId() == sorted.get(i - 1).personId()) {
				throw new IllegalArgumentException(
						"Duplicate person_id " + sorted.get(i).personId() + " in TablesWriter for " + gcode);
			}
		}

		Path daysFile = tableFile("days");
		Path staysFile = tableFile("stays");
		Path tripsFile = tableFile("trips");
		Path legsFile = tableFile("legs");

		try {
			createParentDir(daysFile);
			createParentDir(staysFile);
			createParentDir(tripsFile);
			createParentDir(legsFile);

			try (BufferedWriter daysOut = newWriter(daysFile);
				 BufferedWriter staysOut = newWriter(staysFile);
				 BufferedWriter tripsOut = newWriter(tripsFile);
				 BufferedWriter legsOut = newWriter(legsFile)) {

				daysOut.write(DAYS_HEADER);
				daysOut.write('\n');
				staysOut.write(STAYS_HEADER);
				staysOut.write('\n');
				tripsOut.write(TRIPS_HEADER);
				tripsOut.write('\n');
				legsOut.write(LEGS_HEADER);
				legsOut.write('\n');

				StringBuilder sb = new StringBuilder(128);
				for (PersonDay d : sorted) {
					long pid = d.personId();
					List<Stay> stays = d.stays();
					List<TripRow> trips = d.trips();

					sb.setLength(0);
					sb.append(pid).append(',')
							.append(d.laborToday()).append(',')
							.append(DayType.of(stays)).append(',')
							.append(d.droppedActivities()).append('\n');
					daysOut.write(sb.toString());

					for (int i = 0; i < stays.size(); i++) {
						Stay s = stays.get(i);
						sb.setLength(0);
						sb.append(pid).append(',')
								.append(i + 1).append(',')
								.append(s.purpose()).append(',')
								.append(PointFormat.lonLat(s.point().getLon())).append(',')
								.append(PointFormat.lonLat(s.point().getLat())).append(',')
								.append(s.placeKind()).append(',')
								.append(s.placeFallback()).append(',')
								.append(s.startS()).append(',')
								.append(s.endS()).append('\n');
						staysOut.write(sb.toString());
					}

					for (int j = 0; j < trips.size(); j++) {
						TripRow t = trips.get(j);
						int tripSeq = j + 1;
						List<LegRow> legs = t.legs();

						sb.setLength(0);
						sb.append(pid).append(',')
								.append(tripSeq).append(',')
								.append(t.fromSeq()).append(',')
								.append(t.toSeq()).append(',')
								.append(t.depS()).append(',')
								.append(t.arrS()).append(',')
								.append(t.mode()).append(',')
								.append(t.carRole() != null ? t.carRole() : "").append(',')
								.append(PointFormat.metres(t.straightM())).append(',')
								.append(t.routeM() != null ? PointFormat.metres(t.routeM()) : "").append(',')
								.append(t.fallback()).append(',')
								.append(legs.size()).append('\n');
						tripsOut.write(sb.toString());

						for (int k = 0; k < legs.size(); k++) {
							LegRow l = legs.get(k);
							sb.setLength(0);
							sb.append(pid).append(',')
									.append(tripSeq).append(',')
									.append(k + 1).append(',')
									.append(l.mode()).append(',')
									.append(l.carRole() != null ? l.carRole() : "").append(',')
									.append(PointFormat.lonLat(l.from().getLon())).append(',')
									.append(PointFormat.lonLat(l.from().getLat())).append(',')
									.append(PointFormat.lonLat(l.to().getLon())).append(',')
									.append(PointFormat.lonLat(l.to().getLat())).append(',')
									.append(l.depS()).append(',')
									.append(l.arrS()).append('\n');
							legsOut.write(sb.toString());
						}
					}
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to write tables v1 for municipality " + gcode, e);
		}
	}

	private Path tableFile(String table) {
		return tablesDir.resolve(table).resolve(pref).resolve(table + "_" + gcode + ".csv");
	}

	private static void createParentDir(Path file) throws IOException {
		Path parent = file.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
	}

	private static BufferedWriter newWriter(Path file) throws IOException {
		return Files.newBufferedWriter(
				file,
				StandardCharsets.UTF_8,
				StandardOpenOption.CREATE_NEW,
				StandardOpenOption.WRITE);
	}
}
