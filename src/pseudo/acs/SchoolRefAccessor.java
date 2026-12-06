package pseudo.acs;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

import pseudo.res.ELabor;
import pseudo.res.GLonLat;

public class SchoolRefAccessor {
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
		File file = new File(filename);
		if (!file.exists()) {
			return;
		}
		int lineNo = 0;
		try (BufferedReader br = new BufferedReader(new FileReader(file))) {
			String line = br.readLine();
			lineNo = 1;
			if (line == null) {
				throw new IllegalArgumentException("Empty file: " + filename);
			}
			while ((line = br.readLine()) != null) {
				lineNo++;
				String[] items = line.split(",");
				if (items.length < 4) {
					throw new IllegalArgumentException("Expected at least 4 columns, got " + items.length);
				}
				String household = String.valueOf(items[0]);
				String gcode = String.valueOf(items[1]);
				double lon = Double.valueOf(items[2]);
				double lat = Double.valueOf(items[3]);
				map.put(household, new GLonLat(lon, lat, gcode));
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + filename + " at line " + lineNo, e);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("Malformed row in " + filename + " at line " + lineNo + ": " + e.getMessage(), e);
		}
	}
}
