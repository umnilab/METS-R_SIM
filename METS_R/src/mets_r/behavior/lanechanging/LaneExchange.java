package mets_r.behavior.lanechanging;

import mets_r.GlobalVariables;
import mets_r.facility.ConnectorRoad;
import mets_r.facility.Lane;
import mets_r.facility.Road;
import mets_r.mobility.Vehicle;

/**
 * Rules for two neighbors that each have to move into the other one's lane. One goes first.
 * The other waits far enough back for the first to reach the last point where it can merge
 * and still find the gap that its lane-changing model accepts. If neither order fits into the
 * road that is left, even with full braking, one of them gives up its lane change at once
 * (Vehicle.mustGiveUpLaneExchange).
 *
 * <p>Vehicles only move forward, so an exchange that no longer fits can never fit again. A queue,
 * a red light or a full road ahead delays the exchange without changing whether it fits.
 */
public final class LaneExchange {
	/** Two vehicles are level if their distances to the junction differ by less than this, in meters. */
	static final double LEVEL = 1e-6;
	private static final double MARGIN = 0.1; // meters left free on top of the accepted gap

	private LaneExchange() {
	}

	// --- Reservations ---

	/** Settle who waits for whom on this road. Runs in every tick, before the lane change decisions. */
	static void reserve(Road road, double acceptedGap) {
		boolean hasNeighbors = road.getNumberOfLanes() > 1 && !(road instanceof ConnectorRoad);
		long needLeft = 0, needRight = 0; // bit i stands for the vehicles in lane i
		// This has to finish before the first new reservation, which can be for a vehicle farther back.
		for (Vehicle vehicle = road.firstVehicle(); vehicle != null; vehicle = vehicle.macroTrailing()) {
			vehicle.laneChange.stopWaiting();
			Lane target = hasNeighbors ? requiredLane(vehicle) : null;
			if (target == null) continue;
			long lane = 1L << road.getLaneIndex(vehicle.getLane());
			if (target == vehicle.leftLane()) needLeft |= lane;
			else needRight |= lane;
		}
		// Bit i: lanes i and i + 1 both hold a vehicle that needs the other lane. The search for a partner
		// can walk along the whole road, and on most roads there is no such pair of lanes.
		long exchanges = needLeft & (needRight >>> 1);
		if (exchanges == 0) return;
		for (Vehicle ego = road.firstVehicle(); ego != null; ego = ego.macroTrailing()) {
			Lane target = requiredLane(ego);
			if (target == null) continue;
			int lower = Math.min(road.getLaneIndex(ego.getLane()), road.getLaneIndex(target));
			if ((exchanges >>> lower & 1) == 0) continue;
			Vehicle other = partner(ego, target);
			if (other == null) continue;
			Vehicle first = firstToChange(ego, other, acceptedGap);
			if (first == null) {
				ego.laneChange.cannotPass(other);
				other.laneChange.cannotPass(ego);
				continue;
			}
			Vehicle second = first == ego ? other : ego;
			second.laneChange.waitFor(first, waitingDistance(first, second, acceptedGap));
		}
	}

	/**
	 * The vehicle that has to go first, or null if neither order fits into the road that is left. The one
	 * behind goes first only if the usual order does not fit, as for a car behind a bus. Braking harder
	 * than normal is the last resort.
	 */
	private static Vehicle firstToChange(Vehicle one, Vehicle other, double acceptedGap) {
		Vehicle ahead = goesFirst(one, other) ? one : other;
		Vehicle behind = ahead == one ? other : one;
		if (fits(ahead, behind, acceptedGap)) return ahead;
		if (fits(behind, ahead, acceptedGap)) return behind;
		if (fits(ahead, behind, acceptedGap, fullBraking(behind))) return ahead;
		return fits(behind, ahead, acceptedGap, fullBraking(ahead)) ? behind : null;
	}

	/** The vehicle beside or next behind in the required lane, if it needs this vehicle's lane in return. */
	private static Vehicle partner(Vehicle ego, Lane target) {
		double position = ego.distFraction() * target.getLength();
		Vehicle lead = ego.leadVehicle(target, position);
		if (lead != null && position - lead.getDistanceToNextJunction() < LEVEL
				&& requiredLane(lead) == ego.getLane()) return lead;
		Vehicle lag = ego.lagVehicle(target, position);
		return lag != null && requiredLane(lag) == ego.getLane() ? lag : null;
	}

	private static Lane requiredLane(Vehicle vehicle) {
		return vehicle.isInCorrectLane() || vehicle.isLaneChanging() || vehicle.isDormantOnRoad()
				? null : vehicle.tempLane();
	}

	/**
	 * The vehicle in front goes first, or the one with the lower ID if they are level. The order lasts
	 * because the other vehicle has to stay behind the space it leaves.
	 */
	public static boolean goesFirst(Vehicle ego, Vehicle other) {
		double ahead = other.getDistanceToNextJunction() - ego.distFraction() * other.getLane().getLength();
		return Math.abs(ahead) < LEVEL ? ego.getID() < other.getID() : ahead > 0;
	}

	// --- Space ---

	/** Whether both still need each other's lane without having the road for it. */
	public static boolean isImpossible(Vehicle one, Vehicle other, double acceptedGap) {
		return requiredLane(one) != null && requiredLane(one) == other.getLane()
				&& requiredLane(other) == one.getLane() && firstToChange(one, other, acceptedGap) == null;
	}

	/** Whether the second vehicle can still stop, with normal braking, far enough back for the first one. */
	static boolean fits(Vehicle first, Vehicle second, double acceptedGap) {
		return fits(first, second, acceptedGap, normalBraking(second));
	}

	private static boolean fits(Vehicle first, Vehicle second, double acceptedGap, double braking) {
		double speed = second.currentSpeed();
		// Half of the margin has to remain, or rounding could turn the reserved gap down later.
		return first.hasRoadToSteerAcross() && second.getDistanceToNextJunction()
				- 0.5 * speed * speed / braking >= waitingDistance(first, second, acceptedGap) - MARGIN / 2;
	}

	/**
	 * Distance to the junction at which the second vehicle has to wait, measured on its own lane. The first one
	 * may have to drive up to its last merging point. It needs its own length and the accepted gap behind that.
	 */
	static double waitingDistance(Vehicle first, Vehicle second, double acceptedGap) {
		double lastMergePoint = Math.min(first.getDistanceToNextJunction(), Vehicle.laneChangeEndBuffer());
		return lastMergePoint * second.getLane().getLength() / first.getLane().getLength()
				+ first.length() + acceptedGap + MARGIN;
	}

	// --- Speed ---

	/** Slows a waiting vehicle down in time for its reserved position. */
	static double limit(Vehicle ego, double acceleration) {
		return ego.laneChange.waitsFor() == null ? acceleration
				: Math.min(acceleration, stopAt(ego, ego.laneChange.waitingDistance()));
	}

	/** Highest acceleration after which the vehicle can still stop at this distance to the junction. */
	static double stopAt(Vehicle ego, double distance) {
		double speed = ego.currentSpeed();
		double room = ego.getDistanceToNextJunction() - distance;
		double acceleration = MergeApproach.accelerationToStop(speed, room, normalBraking(speed));
		if (acceleration <= 0.0) return acceleration;
		// Normal braking is weaker at higher speeds.
		double next = speed + acceleration * GlobalVariables.SIMULATION_STEP_SIZE;
		return Math.min(acceleration, MergeApproach.accelerationToStop(speed, room, normalBraking(next)));
	}

	/** Speed at the end of a step that covers its half of the step and the braking distance within this space. */
	static double speedToStopWithin(double space, double braking) {
		double half = 0.5 * GlobalVariables.SIMULATION_STEP_SIZE;
		return braking * (Math.sqrt(half * half + 2 * space / braking) - half);
	}

	private static double fullBraking(Vehicle ego) {
		return Math.max(0.1, -ego.effectiveMaxDeceleration());
	}

	static double normalBraking(Vehicle ego) {
		return normalBraking(ego.currentSpeed());
	}

	/** MITSIM's normal braking for a speed (Yang 1997, Table C.4). */
	private static double normalBraking(double speed) {
		return speed > 12.2 ? 1.46 : speed > 6.1 ? MergeApproach.BRAKING : 2.38;
	}
}
