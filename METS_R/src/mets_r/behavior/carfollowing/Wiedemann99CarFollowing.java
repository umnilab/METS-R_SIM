package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.mobility.Vehicle;
import mets_r.mobility.Vehicle.FollowingLeader;

/** Tracks the acceleration and braking phases of following around the desired safety distance. */
public final class Wiedemann99CarFollowing extends WiedemannCarFollowing {
	@Override
	public String name() {
		return "WIEDEMANN99";
	}

	@Override
	public double acceleration(Vehicle ego, FollowingLeader front) {
		if (front == null) {
			return applyWiedemannJerkLimit(ego, wiedemann99FreeAcceleration(ego));
		}

		double gap = front.gap();
		double leaderSpeed = Math.max(0.0, front.speed());
		double relativeSpeed = leaderSpeed - ego.currentSpeed();
		double closingSpeed = Math.max(0.0, -relativeSpeed);
		double tau = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, GlobalVariables.WIEDEMANN99_CC1);
		double desiredGap = wiedemann99DesiredSafetyDistance(ego);
		double upperFollowingGap = desiredGap + GlobalVariables.WIEDEMANN99_CC2;
		double leaderApparentDecel = front.deceleration();
		double normalDecel = Math.max(0.1, -ego.effectiveNormalDeceleration());
		double emergencyDecel = wiedemannEmergencyDecelMagnitude(ego);
		double safeSpeed = FollowingMath.safeFollowSpeed(ego.getDesiredSpeed(), gap, leaderSpeed, leaderApparentDecel,
				normalDecel, tau, GlobalVariables.WIEDEMANN99_CC0);
		double requiredDecel = FollowingMath.requiredFollowerDecel(gap, ego.currentSpeed(), leaderSpeed,
				leaderApparentDecel, tau, GlobalVariables.WIEDEMANN99_CC0);

		if (gap <= Math.max(0.1, GlobalVariables.WIEDEMANN99_CC0) || requiredDecel > emergencyDecel) {
			return clampAcceleration(ego, -Math.min(requiredDecel, emergencyDecel));
		}

		double oscillation = Math.max(0.0, GlobalVariables.WIEDEMANN99_CC7);
		double responseTime = Math.max(1.0, 1.0 / Math.max(0.01, GlobalVariables.WIEDEMANN99_CC6));
		// In the braking half-cycle the steady speed would be vLeader - CC7 * responseTime.
		// Restrict this exception to low speeds even for long response times (small CC6).
		boolean slowLeader = leaderSpeed <= Math.min(oscillation * responseTime,
				Math.max(0.0, GlobalVariables.WIEDEMANN99_CC5));
		double brakeEntryTime = Math.max(0.0, -GlobalVariables.WIEDEMANN99_CC3);
		if (closingSpeed > 0.0 && gap > upperFollowingGap
				&& (gap - upperFollowingGap) / Math.max(0.1, closingSpeed) <= brakeEntryTime) {
			// At low speeds, targeting the outer edge can leave the follower stopped
			// just outside the oscillation band. Approach at most at the safe speed.
			double approachGap = slowLeader ? desiredGap : upperFollowingGap;
			double targetSpeed = leaderSpeed + (gap - approachGap) / Math.max(tau, 0.1);
			double acc = accelerationToSpeed(ego, Math.min(safeSpeed, targetSpeed), tau);
			return applyWiedemannJerkLimit(ego, slowLeader ? Math.min(acc, wiedemann99FreeAcceleration(ego)) : acc);
		}

		if (gap <= desiredGap || requiredDecel > normalDecel) {
			return applyWiedemannJerkLimit(ego, accelerationToSpeed(ego, Math.min(leaderSpeed, safeSpeed), tau));
		}

		if (gap <= upperFollowingGap) {
			double gapOffset = Math.max(0.0, gap - desiredGap);
			double distanceImpact = GlobalVariables.WIEDEMANN99_CC6 * gapOffset * gapOffset;
			double lowerSpeedThreshold = GlobalVariables.WIEDEMANN99_CC4 - distanceImpact;
			double upperSpeedThreshold = GlobalVariables.WIEDEMANN99_CC5 + distanceImpact;
			double acc;
			if (slowLeader) {
				// A stopped queue needs a stable approach to the desired gap.
				// Match the leader speed and close the excess spacing over one headway.
				ego.setWiedemannOscillationSign(1.0);
				acc = relativeSpeed / tau + gapOffset / (tau * tau);
				acc = Math.min(acc, wiedemann99FreeAcceleration(ego));
			} else if (relativeSpeed < lowerSpeedThreshold) {
				acc = accelerationToSpeed(ego, Math.min(leaderSpeed, safeSpeed), tau);
				ego.setWiedemannOscillationSign(-1.0);
			} else if (relativeSpeed > upperSpeedThreshold) {
				acc = Math.min(wiedemann99FreeAcceleration(ego), oscillation);
				ego.setWiedemannOscillationSign(1.0);
			} else {
				if (gap <= desiredGap + 0.1 * Math.max(0.1, GlobalVariables.WIEDEMANN99_CC2)) {
					ego.setWiedemannOscillationSign(-1.0);
				} else if (gap >= desiredGap + 0.9 * Math.max(0.1, GlobalVariables.WIEDEMANN99_CC2)) {
					ego.setWiedemannOscillationSign(1.0);
				}
				acc = ego.wiedemannOscillationSign() * oscillation;
				acc += relativeSpeed / responseTime;
			}
			return applyWiedemannJerkLimit(ego, Math.min(acc, accelerationToSpeed(ego, safeSpeed, tau)));
		}

		return applyWiedemannJerkLimit(ego, Math.min(wiedemann99FreeAcceleration(ego),
				accelerationToSpeed(ego, safeSpeed, tau)));
	}

	/** CC0 gives the standstill gap in meters and CC1 the additional headway in seconds. */
	private static double wiedemann99DesiredSafetyDistance(Vehicle ego) {
		return Math.max(0.1, GlobalVariables.WIEDEMANN99_CC0
				+ GlobalVariables.WIEDEMANN99_CC1 * Math.max(0.0, ego.currentSpeed()));
	}

	/** Interpolate the free acceleration parameters between standstill and 80 km/h. */
	private double wiedemann99FreeAcceleration(Vehicle ego) {
		double step = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 0.1);
		if (ego.currentSpeed() >= ego.getDesiredSpeed()) {
			return ego.calcFreeFlowRate();
		}
		double v80 = 80.0 / 3.6;
		double ratio = Math.min(1.0, Math.max(0.0, ego.currentSpeed()) / v80);
		double acc = GlobalVariables.WIEDEMANN99_CC8
				+ (GlobalVariables.WIEDEMANN99_CC9 - GlobalVariables.WIEDEMANN99_CC8) * ratio
				+ ego.wiedemann99Z();
		double desiredBound = (ego.getDesiredSpeed() - ego.currentSpeed()) / step;
		return clampAcceleration(ego, Math.min(Math.min(acc, ego.maxAcceleration()), desiredBound));
	}
}
