package mets_r.behavior.lanechanging;

import mets_r.GlobalVariables;
import mets_r.behavior.LaneChangingBehavior;
import mets_r.facility.Lane;
import mets_r.mobility.Vehicle;

/**
 * Lane changing after Ahmed (1999). Required changes accept smaller gaps near
 * the end of the road; a vehicle that finds none noses in while the follower
 * yields. Other changes happen only on the first half of the road.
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
		if (remaining < 0.5
				|| ego.getDistanceToNextJunction() <= ego.mandatoryLaneChangePreparationDistance()) {
			Lane target = ego.isInCorrectLane() ? null : ego.tempLane();
			if (target != null) {
				mandatoryChange(ego, target);
			}
		} else if (remaining < 1.0) {
			// First quarter of the road: any lane. Second quarter: lanes that lead to the next road.
			boolean anyLane = remaining > 0.75;
			double draw = ego.getRandomCarFollow().nextDouble();
			Lane target = findBetterLane(ego, !anyLane);
			if (target != null && draw < (anyLane ? GlobalVariables.LANE_CHANGING_PROB_PART1
					: GlobalVariables.LANE_CHANGING_PROB_PART2)) {
				discretionaryChange(ego, target);
			}
		}
	}

	@Override
	public boolean controlsSpeed(Vehicle ego) {
		return ego.laneChange.nosing || ego.laneChange.yielding;
	}

	@Override
	public double acceleration(Vehicle ego) {
		return ego.laneChange.nosing ? nosing(ego) : yielding(ego);
	}

	// --- Required and discretionary moves ---

	private static void mandatoryChange(Vehicle ego, Lane target) {
		if (ego.isWithinNoLaneChangingArea()) {
			ego.laneChange.nosing = false;
			if (ego.isLaneClear(target)) {
				ego.changeLane(target);
			}
			return;
		}
		double newDistance = ego.distanceInNewLane(target);
		Vehicle lead = ego.leadVehicle(target, newDistance);
		Vehicle lag = ego.lagVehicle(target, newDistance);
		if ((lead == null || ego.leadGap(lead, newDistance) >= mandatoryLeadGap(ego, lead, target))
				&& (lag == null || ego.lagGap(lag, newDistance) >= mandatoryLagGap(ego, lag, target))) {
			if (ego.changeLane(target)) {
				ego.laneChange.nosing = false;
			}
		} else if (ego.distFraction() < GlobalVariables.critDisFraction) {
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
	private static Lane findBetterLane(Vehicle ego, boolean mustReachNextRoad) {
		Lane current = ego.getLane();
		if (ego == current.firstVehicle()) return null; // nobody to overtake
		Lane left = ego.leftLane();
		Lane right = ego.rightLane();
		if (mustReachNextRoad) {
			if (left != null && !left.isConnectToLane(ego.getNextLane())) left = null;
			if (right != null && !right.isConnectToLane(ego.getNextLane())) right = null;
		}
		if (left == null && right == null) return null;
		Lane neighbor = left == null ? right : right == null ? left : left.betterLane(right);
		return current.betterLane(neighbor);
	}

	// --- Nosing and yielding ---

	/** Slows down for a gap in the target lane, and asks a close follower there to yield. */
	private static double nosing(Vehicle ego) {
		double acc = 0;
		Lane target = ego.tempLane();
		if (target != null) {
			double newDistance = ego.distanceInNewLane(target);
			Vehicle lead = ego.leadVehicle(target, newDistance);
			Vehicle lag = ego.lagVehicle(target, newDistance);
			if (lag != null && ego.lagGap(lag, newDistance) < GlobalVariables.MIN_LAG) {
				lag.laneChange.yielding = true;
			}
			if (lead != null && ego.leadGap(lead, newDistance) < mandatoryLeadGap(ego, lead, target)) {
				if (ego.currentSpeed() > 12.2f) acc = -1.47f;
				else if (ego.currentSpeed() > 6.1f) acc = -2.04f;
				else acc = -2.4f;
			} else {
				Vehicle front = ego.leading();
				acc = front != null ? ego.calcCarFollowingRate(front) : ego.calcFreeFlowRate();
			}
		}
		ego.laneChange.nosing = false;
		return acc;
	}

	private static double yielding(Vehicle ego) {
		ego.laneChange.yielding = false;
		if (ego.currentSpeed() > 24.3f) return -2.44f;
		if (ego.currentSpeed() > 18.3f) return -2.6f;
		if (ego.currentSpeed() > 12.2f) return -2.74f;
		if (ego.currentSpeed() > 6.1f) return -2.9f;
		return -3.05f;
	}

	// --- Minimum lead and lag gaps in meters ---

	private static double mandatoryLeadGap(Vehicle ego, Vehicle lead, Lane target) {
		return Math.max(GlobalVariables.MIN_LEAD, GlobalVariables.MIN_LEAD
				+ (GlobalVariables.betaLeadMLC01 * ego.currentSpeed()
						+ GlobalVariables.betaLeadMLC02 * (ego.currentSpeed() - lead.currentSpeed()))
						* (1 - Math.exp(-GlobalVariables.MLCgamma * ego.distFraction() * target.getLength())));
	}

	private static double mandatoryLagGap(Vehicle ego, Vehicle lag, Lane target) {
		return Math.max(GlobalVariables.MIN_LAG, GlobalVariables.MIN_LAG
				+ (GlobalVariables.betaLagMLC01 * ego.currentSpeed()
						+ GlobalVariables.betaLagMLC02 * (ego.currentSpeed() - lag.currentSpeed()))
						* (1 - Math.exp(-GlobalVariables.MLCgamma * ego.distFraction() * target.getLength())));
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
						+ GlobalVariables.betaLagDLC01 * ego.currentSpeed()
						+ GlobalVariables.betaLagDLC02 * (ego.currentSpeed() - lag.currentSpeed()));
	}
}
