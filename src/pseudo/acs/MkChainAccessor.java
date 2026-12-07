package pseudo.acs;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import pseudo.res.EPurpose;
import pseudo.res.ETransition;

public class MkChainAccessor {

	private List<Map<EPurpose,Map<ETransition, Double>>> data;
	public static final int REQUIRED_TIME_INTERVAL = 15 * 60;
	public static final String TIME_INTERVAL_KEY = "activity.time.interval";
	private static final int TIME_INTERVAL = REQUIRED_TIME_INTERVAL;
	
	public MkChainAccessor(String filename) {
		this(filename, REQUIRED_TIME_INTERVAL);
	}

	public MkChainAccessor(String filename, Properties prop) {
		this(filename, parseTimeInterval(prop));
	}

	public MkChainAccessor(String filename, int timeInterval) {
		validateTimeInterval(timeInterval);
		load(filename);
	}

	public static int parseTimeInterval(Properties prop) {
		if (prop == null) {
			return REQUIRED_TIME_INTERVAL;
		}
		String raw = prop.getProperty(TIME_INTERVAL_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			return REQUIRED_TIME_INTERVAL;
		}
		int parsed;
		try {
			parsed = Integer.parseInt(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(
					"Invalid " + TIME_INTERVAL_KEY + ": " + raw, e);
		}
		validateTimeInterval(parsed);
		return parsed;
	}

	public static void validateTimeInterval(int timeInterval) {
		if (timeInterval != REQUIRED_TIME_INTERVAL) {
			throw new IllegalArgumentException(
					TIME_INTERVAL_KEY + " must be " + REQUIRED_TIME_INTERVAL
							+ " seconds (Markov tables are binned at 15 minutes), got " + timeInterval);
		}
	}
	
	public ETransition getTransition(int index) {
		return ETransition.values()[index];
	}
		
	public List<Double> getProbs(Map<ETransition, Double> data) {
		List<Double> res = new ArrayList<>();
		for (ETransition e : ETransition.values()) {
			res.add(data.get(e));
		}
		return res;
	}
	
	public List<Double> getProbs(int seconds, EPurpose purpose) {
		int idx = (int) (seconds / TIME_INTERVAL);
		Map<EPurpose,Map<ETransition, Double>> tdata = data.get(idx);
		return getProbs(tdata.get(purpose));
	}
	
	public int getInterval() {
		return TIME_INTERVAL;
	}
	
	private int load(String filename){
		data = new ArrayList<>();
		try (BufferedReader br = new BufferedReader(new FileReader(filename));){
            String line;
            while ((line = br.readLine()) != null) {
            	String[] items = line.split(",");
            	Map<EPurpose,Map<ETransition, Double>> mapTime = new HashMap<>();
            	for (int i = 1; i < items.length; i++) {
            		String[] es = items[i].trim().split("\\s+");
            		EPurpose purpose = EPurpose.getType(Integer.valueOf(es[0]));
            		Map<ETransition, Double> mapState = new HashMap<>();
            		for (int j = 1; j < es.length; j+=2) {
            			ETransition transition = ETransition.getType(Integer.valueOf(es[j]));
            			double prob = Double.valueOf(es[j+1]);
            			mapState.put(transition, prob);
            		}
            		mapTime.put(purpose, mapState);
            	}
            	data.add(mapTime);
            }
            } catch (Exception e) {
            throw new RuntimeException("Failed to load Markov chain file: " + filename, e);
        }
		return 1;
	}
}
