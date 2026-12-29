package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.behavior.CarFollowingBehavior;
import mets_r.mobility.Vehicle;
import mets_r.mobility.Vehicle.FollowingLeader;

/** Uses time headway to select emergency braking, free flow or a response to relative speed. */
public final class HermanCarFollowing implements CarFollowingBehavior {
	@Override
	public String name() {
		return "HERMAN";
	}

	@Override
	public double acceleration(Vehicle ego, FollowingLeader front) {
		if (front == null) return ego.calcFreeFlowRate();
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
}
