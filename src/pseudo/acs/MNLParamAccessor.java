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

import pseudo.res.ECity;
import pseudo.res.ELabor;
import pseudo.res.ETransition;

public class MNLParamAccessor {

	private Map<ELabor, Map<ECity, Map<ETransition, List<Double>>>> dataset;

	public MNLParamAccessor() {
		dataset = new HashMap<>();
	}

	public List<Double> get(ELabor labor, ECity city, ETransition transition) {
		return dataset.get(labor).get(city).get(transition);
	}

	public int getSize() {
		return dataset.values().size();
	}

	public int add(String filename, ELabor labar) {
		Map<ECity, Map<ETransition, List<Double>>> data = new HashMap<>();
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
				if (items.length < 9) {
					throw new IllegalArgumentException("Expected at least 9 columns, got " + items.length);
				}
				ECity city = ECity.getType(Integer.parseInt(items[0].trim()));
				ETransition transition = ETransition.getType(Integer.parseInt(items[1].trim()));
				if (city == null || transition == null) {
					throw new IllegalArgumentException("Invalid city or transition code");
				}
				List<Double> params = new ArrayList<>();
				for (int i = 2; i < items.length; i++) {
					double v = Double.parseDouble(items[i].trim());
					if (!Double.isFinite(v)) {
						throw new IllegalArgumentException("Non-finite MNL parameter at col " + i);
					}
					params.add(v);
				}
				Map<ETransition, List<Double>> map = data.containsKey(city) ? data.get(city) : new HashMap<>();
				map.put(transition, params);
				data.put(city, map);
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
		this.dataset.put(labar, data);
		return 1;
	}
}
