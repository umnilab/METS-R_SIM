package mets_r.behavior.lanechanging;

import mets_r.GlobalVariables;
import mets_r.behavior.LaneChangingBehavior;
import mets_r.behavior.carfollowing.FollowingMath;
import mets_r.behavior.carfollowing.KraussCarFollowing;
import mets_r.facility.Lane;
import mets_r.facility.Road;
import mets_r.mobility.Vehicle;

/**
 * Lane changing in the style of SUMO's LC2013. Reaching the next road, gaining
 * speed and keeping right compete as motives; the winner is carried out if the
 * gaps are safe. Otherwise the vehicles involved are advised to slow down.
 */
public final class Lc2013LaneChanging implements LaneChangingBehavior {
	// --- Tick decisions and acceleration advice ---
	// Clear advice once per road so later vehicles retain limits suggested by earlier decisions.

	@Override
	public String name() {
		return "LC2013";
	}

	@Override
	public void prepare(Road road) {
		for (Vehicle vehicle = road.firstVehicle(); vehicle != null; vehicle = vehicle.macroTrailing()) {
			vehicle.laneChange.clearAdvice();
		}
	}

	@Override
	public void decide(Vehicle ego) {
		LaneChangeState state = ego.laneChange;
		Intent intent = chooseIntent(ego);
		if (intent == null) {
			state.speedGainLeft = updatedMotivation(state.speedGainLeft, -1.0);
			state.speedGainRight = updatedMotivation(state.speedGainRight, -1.0);
			state.keepRight = updatedMotivation(state.keepRight, -1.0);
		} else if (isSafe(ego, intent) && ego.changeLane(intent.target)) {
			state.blockedTicks = 0;
		} else {
			state.blockedTicks++;
		}
	}

	@Override
	public double limit(Vehicle ego, double acceleration) {
		double advice = ego.laneChange.accelerationAdvice;
		return advice < acceleration ? advice : acceleration;
	}

	private static void advise(Vehicle vehicle, double acceleration) {
		if (acceleration < vehicle.laneChange.accelerationAdvice) {
			vehicle.laneChange.accelerationAdvice = acceleration;
		}
	}

	// --- Intent selection and route urgency ---

	/** routeRequired: the vehicle needs the change to reach its next road. */
	private record Intent(Lane target, boolean routeRequired, double score, boolean urgent) {
	}

	private static Intent chooseIntent(Vehicle ego) {
		Intent best = null;
		Lane nextLane = ego.getNextLane();
		if (nextLane != null) {
			if (GlobalVariables.LC2013_REGULATORY_PARAM > 0 && !ego.getLane().isConnectToLane(nextLane)) {
				best = better(best, routeIntent(ego, GlobalVariables.LC2013_REGULATORY_PARAM));
			}
			if (GlobalVariables.LC2013_STRATEGIC_PARAM >= 0 && !ego.isInCorrectLane()) {
				best = better(best, routeIntent(ego, GlobalVariables.LC2013_STRATEGIC_PARAM));
			}
		}
		Lane left = ego.leftLane();
		Lane right = ego.rightLane();
		best = better(best, speedGainIntent(ego, left, false));
		best = better(best, speedGainIntent(ego, right, true));
		return better(best, keepRightIntent(ego, right));
	}

	private static Intent better(Intent current, Intent candidate) {
		if (candidate == null) return current;
		return current == null || candidate.urgent && !current.urgent || candidate.score > current.score
				? candidate : current;
	}

	private static Intent routeIntent(Vehicle ego, double weight) {
		Lane target = ego.tempLane();
		if (target == null) return null;
		double lookahead = strategicLookahead(ego, target);
		if (ego.getDistanceToNextJunction() > lookahead) return null;
		double urgency = lookahead <= 0.0 ? 1.0
				: Math.max(0.0, Math.min(1.0, 1.0 - ego.getDistanceToNextJunction() / lookahead));
		return new Intent(target, true, weight * (1.0 + urgency), urgency >= 1.0);
	}

	private static double strategicLookahead(Vehicle ego, Lane target) {
		double dynamic = Math.max(0.0, ego.currentSpeed())
				* Math.max(GlobalVariables.SIMULATION_STEP_SIZE, GlobalVariables.LC2013_LOOKAHEAD_TIME)
				* Math.max(0.0, GlobalVariables.LC2013_STRATEGIC_PARAM);
		double configured = Math.max(0.0, GlobalVariables.LC2013_STRATEGIC_LOOKAHEAD);
		double leftFactor = target == ego.leftLane() ? Math.max(0.0, GlobalVariables.LC2013_LOOKAHEAD_LEFT) : 1.0;
		return Math.max(ego.mandatoryLaneChangePreparationDistance(), Math.max(dynamic, configured) * leftFactor);
	}

	// --- Speed gain and keeping right ---

	private static Intent speedGainIntent(Vehicle ego, Lane candidate, boolean right) {
		if (candidate == null || GlobalVariables.LC2013_SPEED_GAIN_PARAM <= 0) return null;
		double newDistance = ego.distanceInNewLane(candidate);
		double candidateSpeed = expectedSpeed(ego, candidate, newDistance, ego.leadVehicle(candidate, newDistance));
		double remainingTime = Math.max(0.0, newDistance) / Math.max(0.1, candidateSpeed);
		if (remainingTime < GlobalVariables.LC2013_SPEED_GAIN_REMAIN_TIME) return null;

		double currentSpeed = expectedSpeed(ego, ego.getLane(), ego.getDistanceToNextJunction(), ego.leading());
		double relativeGain = (candidateSpeed - currentSpeed) / Math.max(1.0, ego.getDesiredSpeed());
		double asymmetry = right ? Math.max(0.01, GlobalVariables.LC2013_SPEED_GAIN_RIGHT) : 1.0;
		double score = GlobalVariables.LC2013_SPEED_GAIN_PARAM * relativeGain * asymmetry;
		LaneChangeState state = ego.laneChange;
		if (right) {
			state.speedGainRight = updatedMotivation(state.speedGainRight, score);
			score += state.speedGainRight;
		} else {
			state.speedGainLeft = updatedMotivation(state.speedGainLeft, score);
			score += state.speedGainLeft;
		}
		if (score <= GlobalVariables.LC2013_SPEED_GAIN_THRESHOLD) return null;
		return new Intent(candidate, false, score, score >= GlobalVariables.LC2013_SPEED_GAIN_URGENCY);
	}

	private static Intent keepRightIntent(Vehicle ego, Lane right) {
		if (right == null || GlobalVariables.LC2013_KEEP_RIGHT_PARAM <= 0) return null;
		double newDistance = ego.distanceInNewLane(right);
		double currentSpeed = expectedSpeed(ego, ego.getLane(), ego.getDistanceToNextJunction(), ego.leading());
		double rightSpeed = expectedSpeed(ego, right, newDistance, ego.leadVehicle(right, newDistance));
		double unobstructedTime = rightSpeed <= 0.1 ? 0.0
				: Math.max(0.0, ego.getDistanceToNextJunction()) / rightSpeed;
		double acceptanceTime = Math.max(0.0, GlobalVariables.LC2013_KEEP_RIGHT_ACCEPTANCE_TIME);
		LaneChangeState state = ego.laneChange;
		if (rightSpeed + 0.1 < currentSpeed || unobstructedTime < acceptanceTime) {
			state.keepRight = updatedMotivation(state.keepRight, -1.0);
			return null;
		}
		double score = GlobalVariables.LC2013_KEEP_RIGHT_PARAM
				* (1.0 + Math.min(1.0, unobstructedTime / Math.max(1.0, acceptanceTime + 1.0)));
		state.keepRight = updatedMotivation(state.keepRight, score);
		return new Intent(right, false, score + state.keepRight, false);
	}

	private static double updatedMotivation(double previous, double score) {
		double step = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 0.1);
		return score > 0.0 ? Math.min(1.0, previous + score * step) : Math.max(0.0, previous - 0.5 * step);
	}

	/** Speed (m/s) ego expects to reach in a lane behind the given leader, which may be null. */
	private static double expectedSpeed(Vehicle ego, Lane lane, double distance, Vehicle leader) {
		double laneSpeed = Math.min(ego.getDesiredSpeed(), lane.getRoad().getSpeedLimit());
		if (leader == null) return laneSpeed;
		double leaderDistance = leader.getDistanceOnLaneForSafety(lane);
		if (!Double.isFinite(leaderDistance)) leaderDistance = leader.getDistanceToNextJunction();
		double gap = Math.max(0.0, distance - leaderDistance - leader.length());
		double lookahead = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, GlobalVariables.LC2013_SPEED_GAIN_LOOKAHEAD);
		return Math.min(laneSpeed, FollowingMath.safeFollowSpeed(ego.getDesiredSpeed(), gap, leader.currentSpeed(),
				apparentDecel(leader), KraussCarFollowing.kraussDecelMagnitude(ego),
				Math.max(KraussCarFollowing.kraussHeadwayTime(), lookahead), GlobalVariables.KRAUSS_MIN_GAP));
	}

	// --- Gap acceptance and braking limits ---

	/** Checks the gaps in the target lane. Advises ego, or the new follower, to slow down where that helps. */
	private static boolean isSafe(Vehicle ego, Intent intent) {
		Lane target = intent.target;
		if (intent.routeRequired && ego.isWithinNoLaneChangingArea()) return ego.isLaneClear(target);

		double newDistance = ego.distanceInNewLane(target);
		Vehicle lead = ego.leadVehicle(target, newDistance);
		Vehicle lag = ego.lagVehicle(target, newDistance);
		double assertive = Math.max(0.1, GlobalVariables.LC2013_ASSERTIVE
				* (1.0 + Math.max(-0.5, Math.min(0.5, GlobalVariables.LC2013_IMPATIENCE))));
		if (ego.laneChange.blockedTicks > 0) {
			assertive *= 1.0 + Math.min(0.5, 0.05 * ego.laneChange.blockedTicks);
		}
		double tau = Math.max(KraussCarFollowing.kraussHeadwayTime(), GlobalVariables.LC2013_HEADWAY_TIME);
		double minGap = Math.max(GlobalVariables.KRAUSS_MIN_GAP, GlobalVariables.LC2013_MIN_GAP_LAT);

		if (lead != null) {
			double leadGap = ego.leadGap(lead, newDistance);
			double egoDecel = KraussCarFollowing.kraussDecelMagnitude(ego);
			double leadDecel = apparentDecel(lead);
			if (leadGap < FollowingMath.secureGap(ego.currentSpeed(), lead.currentSpeed(), egoDecel,
					leadDecel, tau, minGap) / assertive) {
				double safeSpeed = FollowingMath.safeFollowSpeed(ego.getDesiredSpeed(), leadGap, lead.currentSpeed(),
						leadDecel, egoDecel, tau, minGap);
				advise(ego, (safeSpeed - ego.currentSpeed()) / Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 0.1));
				return false;
			}
		}

		if (lag != null) {
			double lagGap = ego.lagGap(lag, newDistance);
			double lagDecel = KraussCarFollowing.kraussDecelMagnitude(lag);
			double egoDecel = apparentDecel(ego);
			if (lagGap < FollowingMath.secureGap(lag.currentSpeed(), ego.currentSpeed(), lagDecel,
					egoDecel, tau, minGap) / assertive) {
				double requiredDecel = FollowingMath.requiredFollowerDecel(lagGap, lag.currentSpeed(),
						ego.currentSpeed(), egoDecel, tau, minGap);
				double acceptedDecel = Math.max(0.0, GlobalVariables.LC2013_COOPERATIVE_PARAM)
						* Math.max(GlobalVariables.LC2013_SAFE_DECEL, lagDecel);
				boolean cooperative = requiredDecel <= acceptedDecel && (intent.urgent || intent.routeRequired
						|| ego.getRandomCarFollow().nextDouble() < Math.min(1.0, GlobalVariables.LC2013_COOPERATIVE_PARAM));
				if (!cooperative) return false;
				advise(lag, -requiredDecel * Math.max(0.0, Math.min(1.0, GlobalVariables.LC2013_COOPERATIVE_SPEED)));
			}
		}
		return true;
	}

	private static double apparentDecel(Vehicle vehicle) {
		return FollowingMath.positiveOr(GlobalVariables.KRAUSS_APPARENT_DECEL,
				Math.max(0.1, -vehicle.effectiveNormalDeceleration()));
	}
}
