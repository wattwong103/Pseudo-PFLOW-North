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

import pseudo.res.EGender;
import pseudo.res.ELabor;

public class EducationAccessor {

	private Map<Integer, Map<EGender, Double[]>> data;

	public EducationAccessor(String filename) {
		this.load(filename);
	}

	public int size() {
		return data.size();
	}

	public Map<EGender, Double[]> get(int preCode) {
		if (data.containsKey(preCode)) {
			return data.get(preCode);
		}
		return null;
	}

	public ELabor getEducationCode(int index, int age) {
		if (age < 20) {
			switch (index) {
			case 1: return ELabor.COLLEGE;
			case 2: return ELabor.JUNIOR_COLLEGE;
			default: return ELabor.UNDEFINED;
			}
		} else {
			switch (index) {
			case 1: return ELabor.COLLEGE;
			default: return ELabor.UNDEFINED;
			}
		}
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
				String[] items = line.split(",", -1);
				if (items.length < 6) {
					throw new IllegalArgumentException("Expected at least 6 columns, got " + items.length);
				}
				int pref = Integer.parseInt(items[0].trim());
				double male4 = parseRate(items[2], "male4");
				double female4 = parseRate(items[3], "female4");
				double male2 = parseRate(items[4], "male2");
				double female2 = parseRate(items[5], "female2");
				if (male4 + male2 > 1.0 + 1e-9 || female4 + female2 > 1.0 + 1e-9) {
					throw new IllegalArgumentException("Enrolment shares exceed 1.0");
				}

				Double[] male = {Math.max(0.0, 1.0 - (male4 + male2)), male4, male2};
				Double[] female = {Math.max(0.0, 1.0 - (female4 + female2)), female4, female2};

				Map<EGender, Double[]> sub = new HashMap<>();
				sub.put(EGender.MALE, male);
				sub.put(EGender.FEMALE, female);
				data.put(pref, sub);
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

	private static double parseRate(String raw, String name) {
		double v = Double.parseDouble(raw.trim());
		if (!Double.isFinite(v) || v < 0.0 || v > 1.0) {
			throw new IllegalArgumentException("Invalid " + name + ": " + raw);
		}
		return v;
	}
}
