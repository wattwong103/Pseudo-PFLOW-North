package pseudo.acs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import pseudo.res.EGender;
import pseudo.res.ELabor;

public class LaborAccessor {
	private Map<String, Map<EGender, List<Double[]>>> data;

	public LaborAccessor(String filename) {
		super();
		this.load(filename);
	}

	public int size() {
		return data.size();
	}

	public ELabor getLabor(int index) {
		switch (index) {
		case 0: return ELabor.WORKER;
		case 1: return ELabor.JOBLESS;
		default: return ELabor.NO_LABOR;
		}
	}

	public Map<EGender, List<Double[]>> get(String gcode) {
		if (data.containsKey(gcode)) {
			return data.get(gcode);
		}
		return null;
	}

	private int load(String filename) {
		this.data = new HashMap<>();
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
				if (line.trim().isEmpty()) {
					throw new IllegalArgumentException("Blank row");
				}
				String[] items = line.split(",", -1);
				if (items.length < 7) {
					throw new IllegalArgumentException("Expected at least 7 columns, got " + items.length);
				}
				String gcode = items[0].trim();
				if (gcode.isEmpty()) {
					throw new IllegalArgumentException("Empty gcode");
				}
				EGender gender = EGender.getType(Integer.parseInt(items[2].trim()));
				if (gender == null) {
					throw new IllegalArgumentException("Invalid gender code: " + items[2]);
				}

				double job = parseNonNegativeFinite(items[4], "worker_rate");
				double nojob = parseNonNegativeFinite(items[5], "jobless_rate");
				double hijob = parseNonNegativeFinite(items[6], "nolabor_rate");
				Double[] labor = {job, nojob, hijob};

				Map<EGender, List<Double[]>> gyouseMap = data.containsKey(gcode) ? data.get(gcode) : new HashMap<>();
				data.put(gcode, gyouseMap);

				List<Double[]> genders = gyouseMap.containsKey(gender) ? gyouseMap.get(gender) : new ArrayList<>();
				gyouseMap.put(gender, genders);
				genders.add(labor);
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
		return 1;
	}

	private static double parseNonNegativeFinite(String raw, String name) {
		double v = Double.parseDouble(raw.trim());
		if (!Double.isFinite(v) || v < 0.0) {
			throw new IllegalArgumentException("Invalid " + name + ": " + raw);
		}
		return v;
	}
}
