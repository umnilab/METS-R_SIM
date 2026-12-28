package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.behavior.CarFollowingBehavior;
import mets_r.mobility.Vehicle;
import mets_r.mobility.Vehicle.FollowingLeader;

/** Bounds the next speed by braking distance, then applies a random reduction for driver imperfection. */
public final class KraussCarFollowing implements CarFollowingBehavior {
	@Override
	public String name() {
		return "KRAUSS";
	}

	@Override
	public double acceleration(Vehicle ego, FollowingLeader front) {
		if (front == null) {
			return ego.calcFreeFlowRate();
		}

		double step = GlobalVariables.SIMULATION_STEP_SIZE;
		double tau = kraussHeadwayTime();
		double decel = kraussDecelMagnitude(ego);
		double emergencyDecel = kraussEmergencyDecelMagnitude(ego);
		double rawGap = front.gap();
		double leaderSpeed = Math.max(0.0, front.speed());
		double leaderApparentDecel = FollowingMath.positiveOr(GlobalVariables.KRAUSS_APPARENT_DECEL, front.deceleration());
		double safeSpeed = FollowingMath.safeFollowSpeed(ego.getDesiredSpeed(), rawGap, leaderSpeed, leaderApparentDecel,
				decel, tau, GlobalVariables.KRAUSS_MIN_GAP);

		double freeFlowSpeed = Math.max(0.0, ego.currentSpeed() + ego.calcFreeFlowRate() * step);
		double maxNextSpeed = Math.max(0.0, ego.currentSpeed() + ego.maxAcceleration() * step);
		double minNextSpeed = Math.max(0.0, ego.currentSpeed() - emergencyDecel * step);
		double targetSpeed = Math.min(Math.min(Math.min(freeFlowSpeed, maxNextSpeed), safeSpeed),
				Math.max(0.0, ego.getDesiredSpeed()));
		if (GlobalVariables.KRAUSS_SIGMA > 0) {
			double imperfection = GlobalVariables.KRAUSS_SIGMA * ego.baseMaxAcceleration() * ego.getRandomCarFollow().nextDouble() * step;
			targetSpeed = Math.max(0.0, targetSpeed - imperfection);
		}
		targetSpeed = Math.max(minNextSpeed, targetSpeed);

		double acc = (targetSpeed - ego.currentSpeed()) / step;
		return clampAcceleration(ego, acc);
	}

	@Override
	public double maxDeceleration(Vehicle ego) {
		return -kraussEmergencyDecelMagnitude(ego);
	}

	/** Keep the reaction horizon at least as long as one action step. */
	public static double kraussHeadwayTime() {
		double actionStep = Math.max(GlobalVariables.SIMULATION_STEP_SIZE,
				FollowingMath.positiveOr(GlobalVariables.KRAUSS_ACTION_STEP_LENGTH, GlobalVariables.SIMULATION_STEP_SIZE));
		return Math.max(actionStep, FollowingMath.positiveOr(GlobalVariables.KRAUSS_TAU, actionStep));
	}

	public static double kraussDecelMagnitude(Vehicle ego) {
		return FollowingMath.positiveOr(GlobalVariables.KRAUSS_DECEL, Math.max(0.1, -ego.effectiveNormalDeceleration()));
	}

	private static double kraussEmergencyDecelMagnitude(Vehicle ego) {
		return FollowingMath.positiveOr(GlobalVariables.KRAUSS_EMERGENCY_DECEL,
				Math.max(kraussDecelMagnitude(ego), Math.max(0.1, -ego.effectiveMaxDeceleration())));
	}
}
