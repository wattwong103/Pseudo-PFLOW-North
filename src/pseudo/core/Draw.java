package pseudo.core;

/**
 * Named random-draw domains with fixed numeric identifiers (never renumbered).
 */
public enum Draw {
	POP_AGE(1),
	POP_ENROLMENT(2),
	POP_LABOR(3),
	FACT_SAMPLE(10),
	FACT_CAR(11),
	FACT_BICYCLE(12),
	FACT_ANCHOR(13),
	DAY_OFF(20),
	ACTIVITY(21),
	TRIP_PLAIN(30),
	TRIP_ROUTED(31);

	public final int id;

	Draw(int id) {
		this.id = id;
	}

	public int id() {
		return id;
	}
}
