package pseudo.acs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

import jp.ac.ut.csis.pflow.geom2.DistanceUtils;
import pseudo.res.City;
import pseudo.res.CensusOD;
import pseudo.res.EGender;
import pseudo.res.Country;

public class CensusODAccessor {
	private Map<EType, Map<String, CensusOD>> data = new HashMap<>();
	private static final double MAX_COMMUTE_DISTANCE = 100000;

	public enum EType {
		COMMUTER(1),
		STUDENT(2);

		private final int id;

		private EType(int id) {
			this.id = id;
		}

		public int getId() {
			return id;
		}

		public static EType getType(final int id) {
			EType[] types = EType.values();
			for (EType e : types) {
				if (e.getId() == id) {
					return e;
				}
			}
			return null;
		}
	}

	public CensusODAccessor(String filename, Country japan) {
		super();
		this.load(filename, japan);
	}

	public CensusOD get(EType type, String gcode) {
		Map<String, CensusOD> map = data.get(type);
		if (map != null && map.containsKey(gcode)) {
			return map.get(gcode);
		}
		return null;
	}

	private void load(String filename, Country japan) {
		int lineNo = 0;
		int dataRows = 0;
		try (BufferedReader br = new BufferedReader(
				new InputStreamReader(Files.newInputStream(Paths.get(filename)), StandardCharsets.UTF_8))) {
			String line = br.readLine();
			lineNo = 1;
			if (line == null) {
				throw new IllegalArgumentException("Empty file: " + filename);
			}
			while ((line = br.readLine()) != null) {
				lineNo++;
				String[] items = line.split(",", -1);
				if (items.length < 6) {
					throw new IllegalArgumentException("Expected at least 6 columns, got " + items.length);
				}
				String o = items[0].trim();
				String d = items[1].trim();
				if (o.isEmpty() || d.isEmpty()) {
					throw new IllegalArgumentException("Empty origin or destination gcode");
				}
				boolean isWorker = parseStrictBoolean(items[2].trim());
				EGender gender = parseStrictBoolean(items[3].trim()) ? EGender.MALE : EGender.FEMALE;
				boolean isHome = parseStrictBoolean(items[4].trim());
				int volume = Integer.parseInt(items[5].trim());
				if (volume < 0) {
					throw new IllegalArgumentException("Negative OD volume: " + volume);
				}

				City c1 = japan.getCity(o);
				City c2 = japan.getCity(d);

				EType type = isWorker ? EType.COMMUTER : EType.STUDENT;

				if (c1 != null && c2 != null && DistanceUtils.distance(c1, c2) <= MAX_COMMUTE_DISTANCE) {
					Map<String, CensusOD> map = data.containsKey(type) ? data.get(type) : new HashMap<>();
					data.put(type, map);

					CensusOD od = map.containsKey(o) ? map.get(o) : new CensusOD(o);
					map.put(o, od);

					if (isHome) {
						od.addHome(gender, volume);
					} else {
						od.addCities(gender, d, volume);
					}
				}
				dataRows++;
			}
			if (dataRows == 0) {
				throw new IllegalArgumentException("Header-only file (0 data rows)");
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + filename + " at line " + lineNo, e);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(
					"Malformed row in " + filename + " at line " + lineNo + ": " + e.getMessage(), e);
		}
	}

	private static boolean parseStrictBoolean(String raw) {
		if ("true".equalsIgnoreCase(raw) || "t".equalsIgnoreCase(raw) || "1".equals(raw)) {
			return true;
		}
		if ("false".equalsIgnoreCase(raw) || "f".equalsIgnoreCase(raw) || "0".equals(raw)) {
			return false;
		}
		throw new IllegalArgumentException("Invalid boolean token: " + raw);
	}
}
