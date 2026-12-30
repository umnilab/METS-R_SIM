package mets_r.behavior.lanechanging;

import mets_r.GlobalVariables;

/**
 * Speed limits for a vehicle that still needs another lane on this road. Every lane change takes
 * time, so the speed has to fall with the road that is left. The vehicle brakes early enough to
 * reach that speed smoothly, and stops at the last merging point if it finds no gap before.
 *
 * <p>With the duration T of all changes still needed, the distance to the last merging point must be
 * at least v * T. Above the speed BRAKING * T, following that line would take harder braking,
 * so the profile continues with constant braking: BRAKING * T^2 / 2 + v^2 / (2 * BRAKING).
 */
public final class MergeApproach {
	/** MITSIM's normal braking between 6.1 and 12.2 m/s (Yang 1997, Table C.4), in m/s^2. */
	static final double BRAKING = 2.04;

	private MergeApproach() {
	}

	/**
	 * Highest acceleration that keeps to the profile until the end of the step.
	 *
	 * @param room distance to the last merging point
	 * @param seconds duration of all lane changes still needed
	 * @param creepSpeed speed that still fits when the change starts at the last merging point
	 */
	public static double acceleration(double speed, double room, double seconds, double creepSpeed) {
		double step = GlobalVariables.SIMULATION_STEP_SIZE;
		double half = 0.5 * step;
		// Half of the step is driven at the current speed, the other half at the next one.
		double left = room - half * speed;
		if (left <= 0.0) return room > 0.0 ? -0.5 * speed * speed / room : -speed / step;
		double next = left / (seconds + half);
		if (next > BRAKING * seconds) {
			next = LaneExchange.speedToStopWithin(left - 0.5 * BRAKING * seconds * seconds, BRAKING);
		}
		next = Math.max(next, Math.min(creepSpeed, LaneExchange.speedToStopWithin(left, BRAKING)));
		return (next - speed) / step;
	}

	/** Highest speed of the profile at this distance from the last merging point. */
	public static double speedAt(double room, double seconds, double creepSpeed) {
		double speed = room / seconds;
		if (speed > BRAKING * seconds) speed = Math.sqrt(2.0 * BRAKING * room - BRAKING * BRAKING * seconds * seconds);
		return Math.max(speed, creepSpeed);
	}

	/** Whether a vehicle this far from the end of its road may have to brake for the next one. */
	public static boolean canMatter(double speed, double distance) {
		return speed * (0.5 * speed / BRAKING + GlobalVariables.SIMULATION_STEP_SIZE) >= distance;
	}

	/** Whether normal braking is enough to stop within this distance. */
	public static boolean canStopNormally(double speed, double distance) {
		return canStop(speed, distance, BRAKING);
	}

	/** Whether this braking is enough to stop within this distance. It remains so for a vehicle that brakes like that. */
	public static boolean canStop(double speed, double distance, double braking) {
		return 0.5 * speed * speed <= 1.01 * braking * distance;
	}

	/** Time to the stop line for the last vehicle that cannot stop normally when the light turns yellow. */
	public static double secondsToPassAtYellow(double speed) {
		return 0.5 * speed / BRAKING;
	}

	/** Highest acceleration with which the vehicle can still stop within this distance. */
	public static double accelerationToStop(double speed, double distance) {
		return accelerationToStop(speed, distance, BRAKING);
	}

	/** Brakes harder than the given rate only if that is no longer enough. */
	static double accelerationToStop(double speed, double distance, double braking) {
		double step = GlobalVariables.SIMULATION_STEP_SIZE;
		if (distance <= 0.0) return -speed / step;
		double needed = 0.5 * speed * speed / distance;
		if (needed > braking) return -needed;
		double next = LaneExchange.speedToStopWithin(Math.max(0.0, distance - 0.5 * speed * step), braking);
		return (next - speed) / step;
	}

	/** Highest acceleration that still lets normal braking reach the entry speed within this distance. */
	public static double accelerationToEnter(double speed, double distance, double entrySpeed) {
		double step = GlobalVariables.SIMULATION_STEP_SIZE;
		double half = 0.5 * step;
		double next = LaneExchange.speedToStopWithin(Math.max(0.0, distance - half * speed)
				+ entrySpeed * (0.5 * entrySpeed / BRAKING + half), BRAKING);
		return (next - speed) / step;
	}

	/**
	 * Highest acceleration with which the changes still needed end before the last merging point.
	 * A change that starts close to that point may use the road behind it, but not to speed up.
	 *
	 * @param room distance to the last merging point, negative behind it
	 * @param distance distance to the junction
	 * @param seconds duration of these changes, without the part done so far
	 * @param progress part of it that this step completes
	 */
	public static double accelerationWhileChanging(double speed, double room, double distance,
			double seconds, double progress, double creepSpeed) {
		double step = GlobalVariables.SIMULATION_STEP_SIZE;
		double after = seconds - progress;
		if (after <= 1e-9) return Double.POSITIVE_INFINITY;
		double next = Math.max(speedToFit(speed, room, after),
				Math.min(speedToFit(speed, distance, after), Math.max(speed, creepSpeed)));
		return (next - speed) / step;
	}

	/** Speed at the end of the step that can then be kept for this time within this distance. */
	private static double speedToFit(double speed, double distance, double seconds) {
		double half = 0.5 * GlobalVariables.SIMULATION_STEP_SIZE;
		return Math.max(0.0, distance - half * speed) / (seconds + half);
	}
}
