package mets_r.behavior;

import mets_r.mobility.Vehicle;

/** Longitudinal control behind a leader. */
public interface CarFollowingBehavior extends Behavior {
	/** Acceleration (m/s2) of ego; front is null when nothing is ahead. */
	double acceleration(Vehicle ego, Vehicle.FollowingLeader front);

	/** Strongest braking the model may request (m/s2, negative). */
	default double maxDeceleration(Vehicle ego) {
		return ego.effectiveMaxDeceleration();
	}

	/** Bound the request by the model braking limit and vehicle acceleration limit. Treat NaN as zero. */
	default double clampAcceleration(Vehicle ego, double acc) {
		if (Double.isNaN(acc)) return 0.0;
		return Math.max(maxDeceleration(ego), Math.min(ego.baseMaxAcceleration(), acc));
	}
}
