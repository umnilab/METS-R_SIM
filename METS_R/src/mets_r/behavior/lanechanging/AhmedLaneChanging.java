package mets_r.behavior.lanechanging;

import mets_r.GlobalVariables;
import mets_r.behavior.LaneChangingBehavior;
import mets_r.facility.Lane;
import mets_r.facility.Road;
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
	public double standstillLagGap() {
		return Math.max(0, GlobalVariables.MIN_LAG);
	}

	@Override
	public boolean looksPastShortRoads() {
		return true;
	}

	@Override
	public void prepare(Road road) {
		LaneExchange.reserve(road, standstillLagGap());
	}

	@Override
	public void decide(Vehicle ego) {
		double remaining = ego.distFraction();
		// On short approaches start looking for a gap one maneuver duration
		// before the mandatory hold. Longer roads retain the halfway trigger.
		// Vehicles already in the required lane leave less road to merge.
		// If the next road is too short to make up for a missed change, use all of this one.
		boolean aligned = ego.isInCorrectLane();
		if (remaining < 0.5 || (!aligned && !ego.canChangeLaneLater())
				|| ego.getDistanceToNextJunction() - (aligned ? 0 : ego.queueLength(ego.targetLane()))
				<= (aligned ? 1 : 2) * ego.mandatoryLaneChangePreparationDistance()) {
			Lane target = aligned ? null : ego.tempLane();
			if (target != null) {
				mandatoryChange(ego, target);
			}
		} else if (remaining < 1.0) {
			double draw = ego.getRandomCarFollow().nextDouble();
			Lane target = findBetterLane(ego, aligned, remaining > 0.75);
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
		double limit = Math.min(LaneExchange.limit(ego, acceleration), state.accelerationAdvice);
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
		Vehicle.GapTest leadTest = (other, gap) -> gap >= mandatoryLeadGap(ego, other, newDistance);
		Vehicle.GapTest lagTest = (other, gap) -> gap >= mandatoryLagGap(ego, other, newDistance);
		if ((lead == null ? ego.hasRoomBehindLeaving(target, newDistance, leadTest)
						: leadTest.accepts(lead, ego.leadGap(lead, newDistance)))
				&& (lag == null ? ego.hasRoomBeforeEntering(target, newDistance, lagTest)
						: lagTest.accepts(lag, ego.lagGap(lag, newDistance)))) {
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
		Vehicle.GapTest leadTest = (other, gap) -> gap > discretionaryLeadGap(ego, other);
		Vehicle.GapTest lagTest = (other, gap) -> gap > discretionaryLagGap(ego, other);
		if (leadTest.accepts(lead, ego.leadGap(lead, newDistance))
				&& lagTest.accepts(lag, ego.lagGap(lag, newDistance))
				&& (lead != null || ego.hasRoomBehindLeaving(target, newDistance, leadTest))
				&& (lag != null || ego.hasRoomBeforeEntering(target, newDistance, lagTest))) {
			ego.changeLane(target);
		}
	}

	/**
	 * The least occupied of this lane and its neighbors. Ties draw from the lanes' generators.
	 * A vehicle in the required lane leaves it only for a lane with fewer other vehicles.
	 */
	private static Lane findBetterLane(Vehicle ego, boolean aligned, boolean allowTemporary) {
		Lane current = ego.getLane();
		if (ego == current.firstVehicle()) return null; // nobody to overtake
		Lane left = ego.leftLane();
		Lane right = ego.rightLane();
		if (!ego.canChangeLaneVoluntarily(left, allowTemporary)) left = null;
		if (!ego.canChangeLaneVoluntarily(right, allowTemporary)) right = null;
		if (left == null && right == null) return null;
		// Keep the lower index first so Ahmed's tie-breaking random stream is unchanged.
		Lane neighbor = left == null ? right : right == null ? left : right.betterLane(left);
		// The lane counts include this vehicle. Leaving it in would make the neighbor of two equal
		// lanes look better before the change and again after it, so the vehicle would swing back and forth.
		// Vehicles count in the lane they are entering. Otherwise several would move for the same advantage.
		if (aligned) {
			return neighbor.nVehiclesAfterLaneChanges() < current.nVehiclesAfterLaneChanges() - 1 ? neighbor : null;
		}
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
		// A reservation can also let the vehicle behind go first.
		if (lead != null && lead.laneChange.waitsFor() == ego) lead = null;
		if (lag != null && ego.laneChange.waitsFor() == lag) lag = null;
		// Nosing is feasible if the follower can still stop behind the farthest point that this vehicle
		// may move up to. Otherwise the follower has to pass first. If both waited side by side, neither
		// could move. The gap to leave can be larger than the one that the follower keeps by itself.
		double gap = Math.max(0, GlobalVariables.MIN_LAG);
		if (lag != null && LaneExchange.fits(ego, lag, gap)) {
			lag.laneChange.accelerationAdvice = Math.min(lag.laneChange.accelerationAdvice, Math.min(
					followAcrossLanes(lag, ego, ego.lagGap(lag, newDistance)),
					LaneExchange.stopAt(lag, LaneExchange.waitingDistance(ego, lag, gap))));
		}
		return lead == null ? Double.POSITIVE_INFINITY
				: followAcrossLanes(ego, lead, ego.leadGap(lead, newDistance));
	}

	/** Rounding can put a level vehicle on either side, so it may be found as leader or follower. */
	private static boolean isLevelSwap(Vehicle ego, Vehicle other, double newDistance) {
		return other != null && Math.abs(other.getDistanceToNextJunction() - newDistance) < LaneExchange.LEVEL
				&& other.tempLane() == ego.getLane();
	}

	/** Car following behind a vehicle in the adjacent lane, with no more than normal braking. */
	private static double followAcrossLanes(Vehicle ego, Vehicle front, double gap) {
		return Math.max(-LaneExchange.normalBraking(ego), ego.calcCarFollowingRate(front, gap));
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
