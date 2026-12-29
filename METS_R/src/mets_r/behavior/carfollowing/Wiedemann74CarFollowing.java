package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.mobility.Vehicle;
import mets_r.mobility.Vehicle.FollowingLeader;

/** Wiedemann 74 perception thresholds in bumper-gap coordinates.
 * Retains the calibrated METS-R AX/BX driver samples and following band.
 */
public final class Wiedemann74CarFollowing extends WiedemannCarFollowing {
	@Override
	public String name() {
		return "WIEDEMANN74";
	}

	@Override
	public double acceleration(Vehicle ego, FollowingLeader front) {
		double speed = ego.currentSpeed();
		double free = 0.2 + 0.8 * ego.baseMaxAcceleration() * (7 - Math.sqrt(speed));
		double standstill = ego.wiedemann74Ax();
		double tau = GlobalVariables.WIEDEMANN74_TAU;
		if (front == null) return finish(ego, null, free, standstill, tau);

		double gap = front.gap();
		double closing = speed - front.speed();
		double bx = Math.max(0, GlobalVariables.WIEDEMANN74_BX_ADD
				+ GlobalVariables.WIEDEMANN74_BX_MULT * ego.wiedemann74Z()) * Math.sqrt(speed);
		double desired = standstill + bx;
		double spread = Math.max(1, GlobalVariables.WIEDEMANN74_FOLLOWING_DISTANCE_FACTOR);
		double upper = standstill + spread * bx;
		// Perceived speed differences increase quadratically with distance.
		double perception = (gap - standstill) / 50.0;
		double approach = perception * perception;
		double closingThreshold = approach * spread * spread;
		double openingThreshold = -closingThreshold * (1 + 2 * ego.wiedemann74Z());
		double range = Math.max(150, speed * speed / (2 * Math.max(0.1, -ego.effectiveNormalDeceleration())));
		double oscillation = 0.2 * ego.baseMaxAcceleration();
		double request;
		if (gap <= desired) {
			if (gap <= standstill) return clampAcceleration(ego, -wiedemannEmergencyDecelMagnitude(ego));
			double intrusion = (desired - gap) / Math.max(0.01, bx);
			request = 0.55 * front.acceleration() - intrusion - closing * closing / (2 * (gap - standstill));
		} else if (gap < range && closing > (gap < upper ? closingThreshold : approach)) {
			double brake = 0.5 * (-ego.effectiveNormalDeceleration() + wiedemannEmergencyDecelMagnitude(ego));
			request = Math.max(-brake, 0.5 * front.acceleration() - closing * closing / (2 * (gap - desired)));
		} else if (gap < upper && closing > openingThreshold) {
			request = ego.currentAcc() > 0 ? oscillation : -oscillation;
		} else {
			request = gap <= 2 * desired ? Math.min(oscillation, free * (gap - desired) / desired) : free;
		}
		return finish(ego, front, request, standstill, tau);
	}
}
