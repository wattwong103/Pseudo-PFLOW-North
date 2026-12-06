package pseudo.acs;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import pseudo.res.EGender;

public class HolydayAccessor {
	private Map<Integer, Map<EGender, List<Double>>> data;
	
	public HolydayAccessor(String filename) {
		this.load(filename);
	}
	
	public Map<EGender, List<Double>> get(int preCode){
		if (data.containsKey(preCode)) {
			return data.get(preCode);
		}
		return null;
	}
	
	private int load(String filename){
		this.data = new HashMap<>();
		int lineNo = 0;
		try (BufferedReader br = new BufferedReader(new FileReader(filename))) {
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
				int gcode = Integer.valueOf(items[0]);
				EGender gender = EGender.getType(Integer.valueOf(items[1]));
				if (gender == null) {
					throw new IllegalArgumentException("Invalid gender code: " + items[1]);
				}
				double job = Double.valueOf(items[3]) / 100;

				Map<EGender, List<Double>> l1 = data.containsKey(gcode) ? data.get(gcode) : new HashMap<>();
				data.put(gcode, l1);

				List<Double> probs = l1.containsKey(gender) ? l1.get(gender) : new ArrayList<>();
				l1.put(gender, probs);

				probs.add(job);
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + filename + " at line " + lineNo, e);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("Malformed row in " + filename + " at line " + lineNo + ": " + e.getMessage(), e);
		}
		return 1;
	}
	
}
