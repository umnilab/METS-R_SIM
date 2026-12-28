package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.behavior.CarFollowingBehavior;
import mets_r.mobility.Vehicle;

/** Speed control shared by both Wiedemann models. */
abstract class WiedemannCarFollowing implements CarFollowingBehavior {
	double accelerationToSpeed(Vehicle ego, double targetSpeed, double horizon) {
		double dt = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, horizon);
		return clampAcceleration(ego, (Math.max(0.0, targetSpeed) - ego.currentSpeed()) / dt);
	}

	/** Limit the change from the last acceleration before applying the vehicle limits. */
	double applyWiedemannJerkLimit(Vehicle ego, double acc) {
		if (GlobalVariables.WIEDEMANN_JERK_LIMIT <= 0.0 || Double.isNaN(acc)) {
			return clampAcceleration(ego, acc);
		}
		double maxDelta = GlobalVariables.WIEDEMANN_JERK_LIMIT
				* Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 0.1);
		double limited = Math.max(ego.currentAcc() - maxDelta, Math.min(ego.currentAcc() + maxDelta, acc));
		return clampAcceleration(ego, limited);
	}

	static double wiedemannEmergencyDecelMagnitude(Vehicle ego) {
		return Math.max(0.1, -ego.effectiveMaxDeceleration());
	}
}
