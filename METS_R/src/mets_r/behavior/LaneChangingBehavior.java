package mets_r.behavior;

import mets_r.facility.Road;
import mets_r.mobility.Vehicle;

/** When to change lanes, and how a pending change affects speed. */
public interface LaneChangingBehavior extends Behavior {
	/** Runs once per road and tick, before its vehicles decide. */
	default void prepare(Road road) {
	}

	/** Smallest gap (m) to the follower in the new lane that a required change accepts at a standstill. */
	double standstillLagGap();

	/** Whether the choice of a lane on the next road also counts the lane changes after short or full roads. */
	default boolean looksPastShortRoads() {
		return false;
	}

	/** Start a safe maneuver or record advice for the acceleration phase. */
	void decide(Vehicle ego);

	/** Lowers the car-following acceleration (m/s2) if a lane change calls for it. */
	default double limit(Vehicle ego, double acceleration) {
		return acceleration;
	}
}
