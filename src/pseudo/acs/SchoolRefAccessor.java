package pseudo.acs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import pseudo.res.ELabor;
import pseudo.res.GLonLat;

public class SchoolRefAccessor {
	private static final Pattern GCODE_PATTERN = Pattern.compile("^[0-9]{5}$");
	private Map<ELabor, Map<String, GLonLat>> data;

	public SchoolRefAccessor() {
		this.data = new HashMap<>();
	}

	public GLonLat getId(ELabor labor, String householdId) {
		if (data.containsKey(labor)) {
			Map<String, GLonLat> map = data.get(labor);
			if (map.containsKey(householdId)) {
				return map.get(householdId);
			}
		}
		return null;
	}

	public void load(String filename, ELabor labor) {
		Map<String, GLonLat> map = new HashMap<>();
		this.data.put(labor, map);
		int lineNo = 0;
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
				if (items.length < 4) {
					throw new IllegalArgumentException("Expected at least 4 columns, got " + items.length);
				}
				String household = items[0].trim();
				String gcode = items[1].trim();
				if (household.isEmpty() || gcode.isEmpty()) {
					throw new IllegalArgumentException("Empty household or gcode");
				}
				if (!GCODE_PATTERN.matcher(gcode).matches()) {
					throw new IllegalArgumentException("Invalid gcode (expected 5 digits): " + gcode);
				}
				double lon = Double.parseDouble(items[2].trim());
				double lat = Double.parseDouble(items[3].trim());
				if (!Double.isFinite(lon) || !Double.isFinite(lat)) {
					throw new IllegalArgumentException("Non-finite school coordinates");
				}
				map.put(household, new GLonLat(lon, lat, gcode));
			}
		} catch (NoSuchFileException e) {
			// An absent school reference file is valid and leaves an empty table.
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + filename + " at line " + lineNo, e);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(
					"Malformed row in " + filename + " at line " + lineNo + ": " + e.getMessage(), e);
		}
	}
}
