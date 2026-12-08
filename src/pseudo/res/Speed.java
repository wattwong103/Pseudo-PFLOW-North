package pseudo.res;

import java.util.Properties;

public class Speed {
	public static final String BUS_SPEED_KEY = "speed.bus";

	public static final double WALK = 4.8*1000/3600;
	public static final double BYCYCLE = 15.0*1000/3600;
	public static final double CAR = 20.0*1000/3600;
	public static final double TRAIN = 32.0*1000/3600;
	
	public static double get(ETransport mode) {
		switch(mode) {
		case WALK:return WALK;
		case BICYCLE:return BYCYCLE;
		case CAR:return CAR;
		case TRAIN:return TRAIN;
		default:return -1;
		}
	}

	public static double get(ETransport mode, Properties prop) {
		if (mode == null) {
			throw new IllegalArgumentException("mode must not be null");
		}
		switch(mode) {
		case WALK:return WALK;
		case BICYCLE:return BYCYCLE;
		case CAR:return CAR;
		case TRAIN:return TRAIN;
		case BUS:return parseBusSpeedMps(prop);
		default:
			throw new IllegalArgumentException("Unsupported transport mode: " + mode);
		}
	}

	private static double parseBusSpeedMps(Properties prop) {
		if (prop == null) {
			throw new IllegalStateException("Missing required setting " + BUS_SPEED_KEY + " (properties is null)");
		}
		String raw = prop.getProperty(BUS_SPEED_KEY);
		if (raw == null || raw.trim().isEmpty()) {
			throw new IllegalStateException("Missing required setting " + BUS_SPEED_KEY);
		}
		final double kmh;
		try {
			kmh = Double.parseDouble(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid " + BUS_SPEED_KEY + ": " + raw, e);
		}
		if (!Double.isFinite(kmh) || kmh <= 0.0) {
			throw new IllegalArgumentException(BUS_SPEED_KEY + " must be finite and > 0 km/h, got: " + raw);
		}
		return kmh * 1000.0 / 3600.0;
	}
}
