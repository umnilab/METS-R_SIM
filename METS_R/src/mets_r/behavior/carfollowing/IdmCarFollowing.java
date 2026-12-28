package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.behavior.CarFollowingBehavior;
import mets_r.mobility.Vehicle;
import mets_r.mobility.Vehicle.FollowingLeader;

/** Integrates the Intelligent Driver Model over one tick, bounded by the vehicle’s free-flow speed. */
public final class IdmCarFollowing implements CarFollowingBehavior {
	@Override
	public String name() {
		return "IDM";
	}

	@Override
	public double acceleration(Vehicle ego, FollowingLeader front) {
		double step = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 1e-6);
		double desiredSpeed = Math.max(0.0, ego.getDesiredSpeed());
		if (desiredSpeed <= 1e-6) {
			return clampAcceleration(ego, -idmDecelMagnitude(ego));
		}

		double leaderSpeed = front == null ? desiredSpeed : Math.max(0.0, front.speed());
		double gap = front == null ? 1.0e6 : front.gap();
		double idmSpeed = idmNextSpeed(ego, gap, ego.currentSpeed(), leaderSpeed, desiredSpeed, front != null);
		double freeFlowSpeed = Math.max(0.0, ego.currentSpeed() + ego.calcFreeFlowRate() * step);
		double targetSpeed = Math.min(Math.min(idmSpeed, freeFlowSpeed), desiredSpeed);
		double acc = (Math.max(0.0, targetSpeed) - ego.currentSpeed()) / step;

		return clampAcceleration(ego, acc);
	}

	/** Split the tick into substeps and shrink the remaining gap only while closing on the leader. */
	private static double idmNextSpeed(Vehicle ego, double gap, double egoSpeed, double leaderSpeed,
			double desiredSpeed, boolean hasLeader) {
		double step = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 1e-6);
		int iterations = Math.max(1, (int) (step / FollowingMath.positiveOr(GlobalVariables.IDM_STEPPING, 0.25) + 0.5));
		double dt = step / iterations;
		double newSpeed = Math.max(0.0, egoSpeed);
		double remainingGap = hasLeader ? Math.max(0.0, gap) : 1.0e6;

		for (int i = 0; i < iterations; i++) {
			double acc = idmAcceleration(ego, newSpeed, leaderSpeed, remainingGap, desiredSpeed, hasLeader);
			newSpeed = Math.max(0.0, newSpeed + acc * dt);
			if (hasLeader) {
				remainingGap -= Math.max(0.0, (newSpeed - leaderSpeed) * dt);
			}
		}
		return newSpeed;
	}

	private static double idmAcceleration(Vehicle ego, double speed, double leaderSpeed, double gap,
			double desiredSpeed, boolean hasLeader) {
		double speedRatio = Math.max(0.0, speed) / Math.max(1e-6, desiredSpeed);
		double delta = Math.max(0.0, GlobalVariables.IDM_DELTA);
		double interaction = 0.0;
		if (hasLeader) {
			double desiredGap = idmDesiredGap(ego, speed, leaderSpeed);
			double effectiveGap = Math.max(1e-6, gap);
			interaction = desiredGap * desiredGap / (effectiveGap * effectiveGap);
		}
		return ego.baseMaxAcceleration() * (1.0 - Math.pow(speedRatio, delta) - interaction)
				- Vehicle.GRAVITY * ego.getBodySlope();
	}

	private static double idmDesiredGap(Vehicle ego, double speed, double leaderSpeed) {
		double twoSqrtAccelDecel = 2.0 * Math.sqrt(Math.max(0.1, ego.baseMaxAcceleration())
				* idmDecelMagnitude(ego));
		double closingSpeed = Math.max(0.0, speed) - Math.max(0.0, leaderSpeed);
		double dynamicGap = speed * Math.max(0.0, GlobalVariables.IDM_TAU)
				+ speed * closingSpeed / twoSqrtAccelDecel;
		return Math.max(0.0, GlobalVariables.IDM_MIN_GAP) + Math.max(0.0, dynamicGap);
	}

	private static double idmDecelMagnitude(Vehicle ego) {
		return FollowingMath.positiveOr(GlobalVariables.IDM_DECEL, Math.max(0.1, -ego.effectiveNormalDeceleration()));
	}
}
