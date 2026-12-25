package mets_r.behavior;

import mets_r.facility.Road;
import mets_r.mobility.Vehicle;

/** When to change lanes, and how a pending change affects speed. */
public interface LaneChangingBehavior extends Behavior {
	/** Runs once per road and tick, before its vehicles decide. */
	default void prepare(Road road) {
	}

	/** Starts a maneuver with ego.changeLane(...) if a change is wanted and safe. */
	void decide(Vehicle ego);

	/** Whether acceleration(ego) replaces car following in this tick. */
	default boolean controlsSpeed(Vehicle ego) {
		return false;
	}

	/** Acceleration (m/s2) while controlsSpeed(ego) is true. */
	default double acceleration(Vehicle ego) {
		throw new UnsupportedOperationException(name() + " does not control speed");
	}

	/** Lowers the chosen acceleration (m/s2) if a lane change calls for it. */
	default double limit(Vehicle ego, double acceleration) {
		return acceleration;
	}
}
