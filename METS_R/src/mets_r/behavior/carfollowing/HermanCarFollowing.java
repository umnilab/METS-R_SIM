package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.behavior.CarFollowingBehavior;
import mets_r.mobility.Vehicle;
import mets_r.mobility.Vehicle.FollowingLeader;

/** MITSIM headway regimes with a METS-R stopping constraint applied in every regime. */
public final class HermanCarFollowing implements CarFollowingBehavior {
	@Override
	public String name() {
		return "HERMAN";
	}

	@Override
	public double acceleration(Vehicle ego, FollowingLeader front) {
		if (front == null) return ego.calcFreeFlowRate();
		double request = clampAcceleration(ego, headwayResponse(ego, front));
		return limitForStopping(ego, front, request);
	}

	private static double headwayResponse(Vehicle ego, FollowingLeader front) {
		double acc;
		double space = Math.max(0, front.gap());
		double headway = space / Math.max(0.000005, ego.currentSpeed());
		double hupper, hlower;

		double AlphaDec = GlobalVariables.ALPHA_DEC;
		double BetaDec = GlobalVariables.BETA_DEC;
		double GammaDec = GlobalVariables.GAMMA_DEC;

		double AlphaAcc = GlobalVariables.ALPHA_ACC;
		double BetaAcc = GlobalVariables.BETA_ACC;
		double GammaAcc = GlobalVariables.GAMMA_ACC;

		hupper = GlobalVariables.H_UPPER;
		hlower = GlobalVariables.H_LOWER;

		double effNormalDec = ego.effectiveNormalDeceleration();
		
		// Emergency regime
		if (headway < hlower) {
			double dv = ego.currentSpeed() - front.speed();
			if (dv < 0.0f) { // the leader is moving faster
				acc = front.acceleration() + 0.25f * effNormalDec;
			} else {
				if(space <= 0) {
					space = 0.01f;
				}
				acc = front.acceleration() - 0.5f * dv * dv / space;
			}
			acc = Math.min(effNormalDec, acc);
		}
		// Free-flow regime
		else if (headway > hupper) { // desired speed model will do
			acc = ego.calcFreeFlowRate();
		}
		// Intermediate headway uses separate acceleration and braking parameters.
		else {
			double dv = front.speed() - ego.currentSpeed();
			if (dv < 0) {
				acc = dv * AlphaDec *  Math.pow(ego.currentSpeed(), BetaDec) /  (Math.pow(space, GammaDec));
			} else if (dv > 0) {
				acc = dv * AlphaAcc * Math.pow(Math.max(1e-5, ego.currentSpeed()), BetaAcc)
						/ Math.pow(space, GammaAcc);
			} else { // uniform speed
				acc = 0.0f;
			}
		}
		return acc;
	}

	/**
	 * H_UPPER can put a stationary queue in free flow well inside the braking distance.
	 * Keep the requested acceleration only if we can still stop after taking this step.
	 */
	private double limitForStopping(Vehicle ego, FollowingLeader front, double request) {
		double dt = GlobalVariables.SIMULATION_STEP_SIZE;
		double v = ego.currentSpeed();
		double next = v + request * dt;
		if (next <= 0) return request;

		// Never count on the leader braking less strongly than the follower. A leader
		// with better brakes can stop sooner, even if its usual deceleration is small.
		double brake = -maxDeceleration(ego);
		if (brake <= 0) return -brake;
		double leaderBrake = Math.max(brake, Math.max(front.maxDeceleration(), -front.acceleration()));
		double space = front.gap() - Math.max(0, GlobalVariables.HERMAN_MIN_GAP)
				+ front.speed() * front.speed() / (2 * leaderBrake);

		// Vehicle.move integrates the average of the two endpoint speeds, including
		// the last step to zero. After paying v*dt/2, the remaining distance divided
		// by dt must cover w + (w - dv) + ... for all positive terms, starting at
		// the chosen next speed w. The integral plus the first term bounds this sum.
		double budget = space / dt - v / 2;
		double dv = brake * dt;
		if (budget >= next * (1 + next / (2 * dv))) return request;
		if (budget <= 0) return Math.max(-brake, -v / dt);

		// Invert the arithmetic sum. With n positive terms, the largest budget
		// before adding another term is dv * n * (n + 1) / 2.
		double n = Math.max(1, Math.ceil(Math.sqrt(0.25 + 2 * budget / dv) - 0.5));
		double safeSpeed = budget / n + (n - 1) * dv / 2;
		return Math.max(-brake, Math.min(request, (safeSpeed - v) / dt));
	}
}
