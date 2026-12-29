package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.behavior.CarFollowingBehavior;
import mets_r.mobility.Vehicle;
import mets_r.mobility.Vehicle.FollowingLeader;

/** Krauss with ballistic integration, matching the position update used by Vehicle.move(). */
public final class KraussCarFollowing implements CarFollowingBehavior {
	// SUMO reserves one millimetre when evaluating a ballistic stopping point.
	private static final double STOPPING_MARGIN = 0.001;

	@Override
	public String name() {
		return "KRAUSS";
	}

	@Override
	public double acceleration(Vehicle ego, FollowingLeader front) {
		double dt = GlobalVariables.SIMULATION_STEP_SIZE;
		double v = ego.currentSpeed();
		double decel = kraussDecelMagnitude(ego);
		double emergency = -maxDeceleration(ego);
		double upper = Math.min(ego.baseMaxAcceleration() - Vehicle.GRAVITY * ego.getBodySlope(),
				Math.min(ego.roadAccelerationLimit(), (ego.getDesiredSpeed() - v) / dt));
		if (front != null) {
			double apparent = FollowingMath.positiveOr(GlobalVariables.KRAUSS_APPARENT_DECEL, front.deceleration());
			double gap = front.gap() - Math.max(0, GlobalVariables.KRAUSS_MIN_GAP);
			double following = safeAcceleration(v, gap, Math.max(0, front.speed()), Math.max(0.1, apparent),
					decel, emergency, kraussHeadwayTime(), STOPPING_MARGIN);
			upper = Math.min(upper, following);
		}
		// Driver imperfection may consume comfortable braking reserve. It must
		// never increase an already necessary emergency deceleration.
		double minimum = Math.max(-emergency, Math.min(-decel, upper));
		int ticks = Math.max(1, (int) Math.round(GlobalVariables.KRAUSS_ACTION_STEP_LENGTH / dt));
		return ego.kraussAction(minimum, Math.max(minimum, upper),
				Math.max(0, Math.min(1, GlobalVariables.KRAUSS_SIGMA)), ticks);
	}

	/** Distance available to ego includes the leader's stopping distance.
	 * Solve for a constant acceleration over tau, followed by normal braking. */
	static double safeAcceleration(double v, double gap, double leader, double apparent, double brake,
			double emergency, double tau, double margin) {
		if (gap < 0) return -emergency;
		double space = gap + leader * leader / (2 * Math.max(brake, apparent)) - margin;
		if (space <= 0) return v > 0 ? -emergency : 0;
		double a;
		if (v * tau >= 2 * space) {
			a = -v * v / (2 * space);
		} else {
			double half = brake * tau / 2;
			double endSpeed = Math.sqrt(half * half + brake * (2 * space - tau * v)) - half;
			a = (endSpeed - v) / tau;
		}
		if (a >= -brake || gap == 0) return Math.max(-emergency, a);
		// If nominal braking no longer suffices, limit the excess braking to
		// 120% of what is needed to avoid reaching the leader's stopping point.
		double needed = v * v / (2 * gap + leader * leader / apparent);
		if (needed > apparent) needed = (v * v - leader * leader) / (2 * gap);
		return Math.max(-emergency, Math.max(a, -Math.max(brake, 1.2 * needed)));
	}

	@Override
	public double maxDeceleration(Vehicle ego) {
		return -Math.max(kraussDecelMagnitude(ego), FollowingMath.positiveOr(
				GlobalVariables.KRAUSS_EMERGENCY_DECEL, -ego.effectiveMaxDeceleration()));
	}

	public static double kraussHeadwayTime() {
		double actionStep = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, GlobalVariables.KRAUSS_ACTION_STEP_LENGTH);
		return Math.max(actionStep, GlobalVariables.KRAUSS_TAU);
	}

	public static double kraussDecelMagnitude(Vehicle ego) {
		return FollowingMath.positiveOr(GlobalVariables.KRAUSS_DECEL, Math.max(0.1, -ego.effectiveNormalDeceleration()));
	}
}
