package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.behavior.CarFollowingBehavior;
import mets_r.mobility.Vehicle;
import mets_r.mobility.Vehicle.FollowingLeader;

/** Shared physical and road limits applied after the Wiedemann regime decision. */
abstract class WiedemannCarFollowing implements CarFollowingBehavior {
	double finish(Vehicle ego, FollowingLeader front, double request, double standstill, double reaction) {
		double dt = GlobalVariables.SIMULATION_STEP_SIZE;
		double v = ego.currentSpeed();
		double limit = Math.min(ego.roadAccelerationLimit(), (ego.getDesiredSpeed() - v) / dt);
		double acceleration = request - Vehicle.GRAVITY * ego.getBodySlope();
		double jerk = GlobalVariables.WIEDEMANN_JERK_LIMIT;
		if (jerk > 0) {
			double change = jerk * dt;
			acceleration = Math.max(ego.currentAcc() - change, Math.min(ego.currentAcc() + change, acceleration));
		}
		if (front != null) {
			// Leave enough space to stop if the leader brakes. This only prevents
			// collisions. A longer reaction time would replace the gap the model keeps.
			double brake = wiedemannEmergencyDecelMagnitude(ego);
			double space = front.gap() - standstill;
			double leader = Math.max(0, front.speed());
			double leaderBrake = Math.max(brake, front.deceleration());
			double safe = KraussCarFollowing.safeAcceleration(v, space, leader, leaderBrake,
					brake, brake, Math.max(dt, reaction), 0);
			// Vehicle.move() travels half a step at the present speed even when it stops
			// early. Slow down enough to come to rest at the standstill distance.
			double arrival = (space + leader * leader / (2 * leaderBrake)) / dt - v / 2;
			limit = Math.min(limit, Math.min(safe, (Math.max(0, arrival) - v) / dt));
		}
		return clampAcceleration(ego, Math.min(limit, acceleration));
	}

	static double wiedemannEmergencyDecelMagnitude(Vehicle ego) {
		return Math.max(0.1, -ego.effectiveMaxDeceleration());
	}
}
