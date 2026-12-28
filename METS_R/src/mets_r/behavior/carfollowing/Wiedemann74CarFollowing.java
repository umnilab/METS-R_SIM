package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.mobility.Vehicle;
import mets_r.mobility.Vehicle.FollowingLeader;

/** Uses each driver’s sampled standstill gap and a speed-dependent distance to select a following response. */
public final class Wiedemann74CarFollowing extends WiedemannCarFollowing {
	@Override
	public String name() {
		return "WIEDEMANN74";
	}

	@Override
	public double acceleration(Vehicle ego, FollowingLeader front) {
		if (front == null) {
			return applyWiedemannJerkLimit(ego, ego.calcFreeFlowRate());
		}

		double gap = front.gap();
		double closingSpeed = ego.currentSpeed() - front.speed();
		double tau = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, GlobalVariables.WIEDEMANN74_TAU);
		double desiredGap = wiedemann74DesiredDistance(ego);
		double upperFollowingGap = desiredGap * Math.max(1.0,
				GlobalVariables.WIEDEMANN74_FOLLOWING_DISTANCE_FACTOR);
		double leaderSpeed = Math.max(0.0, front.speed());
		double leaderApparentDecel = front.deceleration();
		double normalDecel = Math.max(0.1, -ego.effectiveNormalDeceleration());
		double emergencyDecel = wiedemannEmergencyDecelMagnitude(ego);
		double safeSpeed = FollowingMath.safeFollowSpeed(ego.getDesiredSpeed(), gap, leaderSpeed, leaderApparentDecel,
				normalDecel, tau, ego.wiedemann74Ax());
		double requiredDecel = FollowingMath.requiredFollowerDecel(gap, ego.currentSpeed(), leaderSpeed,
				leaderApparentDecel, tau, ego.wiedemann74Ax());

		if (gap <= Math.max(0.1, ego.wiedemann74Ax()) || requiredDecel > emergencyDecel) {
			return clampAcceleration(ego, -Math.min(requiredDecel, emergencyDecel));
		}

		if (closingSpeed > 0.0) {
			double timeToDesiredGap = (gap - desiredGap) / Math.max(0.1, closingSpeed);
			if (gap <= desiredGap || timeToDesiredGap <= tau) {
				double targetSpeed = Math.min(leaderSpeed, safeSpeed);
				return applyWiedemannJerkLimit(ego, accelerationToSpeed(ego, targetSpeed, tau));
			}
		}

		if (gap <= upperFollowingGap) {
			double ratio = (gap - desiredGap) / Math.max(0.1, upperFollowingGap - desiredGap);
			ratio = Math.max(0.0, Math.min(1.0, ratio));
			double targetSpeed = leaderSpeed + ratio * (Math.min(ego.getDesiredSpeed(), ego.getRoad().getSpeedLimit()) - leaderSpeed);
			targetSpeed = Math.min(targetSpeed, safeSpeed);
			return applyWiedemannJerkLimit(ego, accelerationToSpeed(ego, targetSpeed, tau));
		}

		if (closingSpeed > 0.0 && gap <= upperFollowingGap + closingSpeed * tau) {
			double targetSpeed = Math.min(safeSpeed, leaderSpeed + (gap - upperFollowingGap) / tau);
			return applyWiedemannJerkLimit(ego, accelerationToSpeed(ego, targetSpeed, tau));
		}

		if (ego.currentSpeed() < ego.getDesiredSpeed()) {
			return applyWiedemannJerkLimit(ego, ego.calcFreeFlowRate());
		}
		return applyWiedemannJerkLimit(ego, accelerationToSpeed(ego, Math.min(ego.getDesiredSpeed(), safeSpeed), tau));
	}

	private static double wiedemann74DesiredDistance(Vehicle ego) {
		double speed = Math.sqrt(Math.max(0.1, ego.currentSpeed()));
		double bx = GlobalVariables.WIEDEMANN74_BX_ADD
				+ GlobalVariables.WIEDEMANN74_BX_MULT * ego.wiedemann74Z();
		return Math.max(0.1, ego.wiedemann74Ax() + bx * speed);
	}
}
