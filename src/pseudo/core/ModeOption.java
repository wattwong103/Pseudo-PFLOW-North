package pseudo.core;

import pseudo.res.ETransport;

public enum ModeOption {
	WALK(1, null),
	BICYCLE(2, null),
	CAR_DRIVER(3, "driver"),
	CAR_PASSENGER(3, "passenger"),
	MOTORBIKE(3, "motorbike"),
	BUS(5, null),
	RAIL(4, null);

	private final int mainMode;
	private final String carRole;

	ModeOption(int mainMode, String carRole) {
		this.mainMode = mainMode;
		this.carRole = carRole;
	}

	public int mainMode() {
		return mainMode;
	}

	public String carRole() {
		return carRole;
	}

	public ETransport transport() {
		return ETransport.getType(mainMode);
	}
}
