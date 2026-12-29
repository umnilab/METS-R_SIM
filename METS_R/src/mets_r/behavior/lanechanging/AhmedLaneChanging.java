package mets_r.behavior.lanechanging;

import mets_r.GlobalVariables;
import mets_r.behavior.LaneChangingBehavior;
import mets_r.facility.Lane;
import mets_r.mobility.Vehicle;

/**
 * Gap acceptance, nosing and yielding from MITSIM (Yang 1997, section 3.9.4).
 * The name is historical: Ahmed (1999) describes a different, probabilistic model.
 * Required changes accept smaller gaps near the end of the road; a vehicle that
 * finds none noses in while the follower yields. METS-R itself decides when to
 * look for a change. Passing is limited to the first half of the road. Only the
 * first quarter allows a temporary detour into a lane serving a different turn.
 */
public final class AhmedLaneChanging implements LaneChangingBehavior {
	// --- Lane change and speed decisions ---

	@Override
	public String name() {
		return "AHMED";
	}

	@Override
	public void decide(Vehicle ego) {
		double remaining = ego.distFraction();
		// On short approaches start looking for a gap one maneuver duration
		// before the mandatory hold. Longer roads retain the halfway trigger.
		boolean aligned = ego.isInCorrectLane();
		if (remaining < 0.5 || ego.getDistanceToNextJunction()
				<= (aligned ? 1 : 2) * ego.mandatoryLaneChangePreparationDistance()) {
			Lane target = aligned ? null : ego.tempLane();
			if (target != null) {
				mandatoryChange(ego, target);
			}
		} else if (remaining < 1.0) {
			double draw = ego.getRandomCarFollow().nextDouble();
			Lane target = findBetterLane(ego, remaining > 0.75);
			if (target != null && draw < (remaining > 0.75 ? GlobalVariables.LANE_CHANGING_PROB_PART1
					: GlobalVariables.LANE_CHANGING_PROB_PART2)) {
				discretionaryChange(ego, target);
			}
		}
	}

	/** Nosing and yielding only add to the braking for the vehicle's own leader. */
	@Override
	public double limit(Vehicle ego, double acceleration) {
		LaneChangeState state = ego.laneChange;
		double limit = Math.min(acceleration, state.accelerationAdvice);
		// The nosing vehicle repeats its request in every tick.
		state.accelerationAdvice = Double.POSITIVE_INFINITY;
		if (state.nosing) {
			state.nosing = false;
			limit = Math.min(limit, nosing(ego));
		}
		return limit;
	}

	// --- Required and discretionary moves ---

	private static void mandatoryChange(Vehicle ego, Lane target) {
		double newDistance = ego.distanceInNewLane(target);
		Vehicle lead = ego.leadVehicle(target, newDistance);
		Vehicle lag = ego.lagVehicle(target, newDistance);
		if ((lead == null || ego.leadGap(lead, newDistance) >= mandatoryLeadGap(ego, lead, newDistance))
				&& (lag == null || ego.lagGap(lag, newDistance) >= mandatoryLagGap(ego, lag, newDistance))) {
			if (ego.changeLane(target)) {
				ego.laneChange.nosing = false;
			}
		} else if (ego.distFraction() < GlobalVariables.critDisFraction
				|| ego.getDistanceToNextJunction() < ego.laneChangeRoom()) {
			ego.laneChange.nosing = true;
		}
	}

	private static void discretionaryChange(Vehicle ego, Lane target) {
		double newDistance = ego.distanceInNewLane(target);
		Vehicle lead = ego.leadVehicle(target, newDistance);
		Vehicle lag = ego.lagVehicle(target, newDistance);
		if (ego.leadGap(lead, newDistance) > discretionaryLeadGap(ego, lead)
				&& ego.lagGap(lag, newDistance) > discretionaryLagGap(ego, lag)) {
			ego.changeLane(target);
		}
	}

	/** The least occupied of this lane and its neighbors. Ties draw from the lanes' generators. */
	private static Lane findBetterLane(Vehicle ego, boolean allowTemporary) {
		Lane current = ego.getLane();
		if (ego == current.firstVehicle()) return null; // nobody to overtake
		Lane left = ego.leftLane();
		Lane right = ego.rightLane();
		if (!ego.canChangeLaneVoluntarily(left, allowTemporary)) left = null;
		if (!ego.canChangeLaneVoluntarily(right, allowTemporary)) right = null;
		if (left == null && right == null) return null;
		// Keep the lower index first so Ahmed's tie-breaking random stream is unchanged.
		Lane neighbor = left == null ? right : right == null ? left : right.betterLane(left);
		return current.betterLane(neighbor);
	}

	// --- Nosing and yielding ---

	/** Follows the leader in the target lane, and asks the follower there to make room if it can. */
	private static double nosing(Vehicle ego) {
		Lane target = ego.tempLane();
		if (target == null) return Double.POSITIVE_INFINITY;
		double newDistance = ego.distanceInNewLane(target);
		Vehicle lead = ego.leadVehicle(target, newDistance);
		Vehicle lag = ego.lagVehicle(target, newDistance);
		// Two level vehicles that need each other's lane would both follow the other.
		// The one with the lower ID goes first, as in LC2013.
		Vehicle level = isLevelSwap(ego, lead, newDistance) ? lead : isLevelSwap(ego, lag, newDistance) ? lag : null;
		if (level != null) {
			boolean first = ego.getID() < level.getID();
			lead = first ? null : level;
			lag = first ? level : null;
		}
		if (lag != null && canStopBehind(ego, lag, newDistance)) {
			lag.laneChange.accelerationAdvice = Math.min(lag.laneChange.accelerationAdvice,
					followAcrossLanes(lag, ego, ego.lagGap(lag, newDistance)));
		}
		return lead == null ? Double.POSITIVE_INFINITY
				: followAcrossLanes(ego, lead, ego.leadGap(lead, newDistance));
	}

	/** Rounding can put a level vehicle on either side, so it may be found as leader or follower. */
	private static boolean isLevelSwap(Vehicle ego, Vehicle other, double newDistance) {
		return other != null && Math.abs(other.getDistanceToNextJunction() - newDistance) < 1e-6
				&& other.tempLane() == ego.getLane();
	}

	/**
	 * Whether nosing is feasible: with normal braking the follower ends up behind this vehicle,
	 * which may still move up to the junction. Otherwise the follower has to pass first. If both
	 * waited side by side, neither could move.
	 */
	private static boolean canStopBehind(Vehicle ego, Vehicle lag, double remaining) {
		double room = Math.max(0.0, remaining - GlobalVariables.NO_LANECHANGING_LENGTH);
		double speed = lag.currentSpeed();
		return ego.lagGap(lag, remaining) + room - 0.5 * speed * speed / normalBraking(lag) >= GlobalVariables.MIN_LAG;
	}

	/** Car following behind a vehicle in the adjacent lane, with no more than normal braking. */
	private static double followAcrossLanes(Vehicle ego, Vehicle front, double gap) {
		return Math.max(-normalBraking(ego), ego.calcCarFollowingRate(front, gap));
	}

	/** MITSIM's normal braking for the current speed (Table C.4). */
	private static double normalBraking(Vehicle ego) {
		double speed = ego.currentSpeed();
		return speed > 12.2 ? 1.46 : speed > 6.1 ? 2.04 : 2.38;
	}

	// --- Minimum lead and lag gaps in meters (equations 3.19 and 3.20, Table C.10) ---

	private static double mandatoryLeadGap(Vehicle ego, Vehicle lead, double remaining) {
		return Math.max(GlobalVariables.MIN_LEAD, GlobalVariables.MIN_LEAD
				+ (GlobalVariables.betaLeadMLC01 * ego.currentSpeed()
						+ GlobalVariables.betaLeadMLC02 * (ego.currentSpeed() - lead.currentSpeed()))
						* (1 - Math.exp(-GlobalVariables.MLCgamma * remaining * remaining)));
	}

	private static double mandatoryLagGap(Vehicle ego, Vehicle lag, double remaining) {
		return Math.max(GlobalVariables.MIN_LAG, GlobalVariables.MIN_LAG
				+ (GlobalVariables.betaLagMLC01 * lag.currentSpeed()
						+ GlobalVariables.betaLagMLC02 * (lag.currentSpeed() - ego.currentSpeed()))
						* (1 - Math.exp(-GlobalVariables.MLCgamma * remaining * remaining)));
	}

	private static double discretionaryLeadGap(Vehicle ego, Vehicle lead) {
		return lead == null ? Math.max(GlobalVariables.minLeadDLC, 0)
				: Math.max(GlobalVariables.minLeadDLC, GlobalVariables.minLeadDLC
						+ GlobalVariables.betaLeadDLC01 * ego.currentSpeed()
						+ GlobalVariables.betaLeadDLC02 * (ego.currentSpeed() - lead.currentSpeed()));
	}

	private static double discretionaryLagGap(Vehicle ego, Vehicle lag) {
		return lag == null ? Math.max(GlobalVariables.minLagDLC, 0)
				: Math.max(GlobalVariables.minLagDLC, GlobalVariables.minLagDLC
						+ GlobalVariables.betaLagDLC01 * lag.currentSpeed()
						+ GlobalVariables.betaLagDLC02 * (lag.currentSpeed() - ego.currentSpeed()));
	}
}
