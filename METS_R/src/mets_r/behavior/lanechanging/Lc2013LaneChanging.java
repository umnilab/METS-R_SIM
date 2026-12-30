package mets_r.behavior.lanechanging;

import mets_r.GlobalVariables;
import mets_r.behavior.LaneChangingBehavior;
import mets_r.behavior.carfollowing.FollowingMath;
import mets_r.behavior.carfollowing.KraussCarFollowing;
import mets_r.facility.Lane;
import mets_r.facility.Road;
import mets_r.mobility.Vehicle;

/**
 * METS-R implementation of the LC2013 decision hierarchy (Erdmann, 2015).
 * Lane reach, approaching speed and incentives follow SUMO's LC2013 model.
 * Road-local reservations and acceleration advice handle physical maneuvers.
 */
public final class Lc2013LaneChanging implements LaneChangingBehavior {
	private static final double KEEP_RIGHT_SECONDS = 5;
	private static final double MIN_GAIN_SPEED = 10;
	private enum Motive { STRATEGIC, COOPERATIVE, SPEED_GAIN, KEEP_RIGHT }

	private record Intent(Lane target, Motive motive, boolean urgent) {}
	private record Option(Lane lane, double speed, double available, Vehicle leader) {}

	@Override
	public String name() {
		return "LC2013";
	}

	@Override
	public double standstillLagGap() {
		return minGap() / assertiveness();
	}

	@Override
	public void prepare(Road road) {
		// Front-to-back decisions may request a gap from a driver yet to decide.
		for (Vehicle vehicle = road.firstVehicle(); vehicle != null; vehicle = vehicle.macroTrailing()) {
			vehicle.laneChange.clearAdvice();
		}
		LaneExchange.reserve(road, standstillLagGap());
	}

	@Override
	public void decide(Vehicle ego) {
		LaneChangeState state = ego.laneChange;
		Intent intent = chooseIntent(ego);
		if (intent == null) {
			state.blockedTicks = 0;
		} else if (isSafe(ego, intent) && ego.changeLane(intent.target)) {
			state.blockedTicks = 0;
		} else {
			state.blockedTicks++;
		}
	}

	@Override
	public double limit(Vehicle ego, double acceleration) {
		return Math.min(ego.laneChange.accelerationAdvice, LaneExchange.limit(ego, acceleration));
	}

	private static void advise(Vehicle vehicle, double acceleration) {
		vehicle.laneChange.accelerationAdvice = Math.min(vehicle.laneChange.accelerationAdvice, acceleration);
	}

	private static Intent chooseIntent(Vehicle ego) {
		LaneChangeState state = ego.laneChange;
		double dt = GlobalVariables.SIMULATION_STEP_SIZE;
		double speed = Math.max(0, ego.currentSpeed());
		// Retain recent approach speed when a queue slows the vehicle.
		state.approachSpeed = Math.max(speed, state.approachSpeed
				+ Math.min(1, 0.1 * dt) * (speed - state.approachSpeed));
		LaneContinuations plan = LaneContinuations.forVehicle(ego);
		Lane current = ego.getLane();
		Lane left = ego.leftLane();
		Lane right = ego.rightLane();
		boolean aligned = ego.isInCorrectLane();
		boolean strategic = GlobalVariables.LC2013_STRATEGIC_PARAM >= 0;
		Lane best = aligned ? plan.best(ego) : ego.targetLane();
		int offset = best == null ? 0 : ego.getRoad().getLaneIndex(best) - ego.getRoad().getLaneIndex(current);
		if (strategic && offset != 0) {
			Lane step = offset > 0 ? left : right;
			double remaining = ego.getDistanceToNextJunction() + (aligned ? plan.beyond(current) : 0);
			double usable = remaining - best.nVehicles() * lengthWithGap(ego);
			double trigger = Math.abs(offset) * preparation(ego, offset > 0, state.approachSpeed);
			// A future preference must not replace a controller's selected movement.
			if (step != null && step.isAccessAllowed(ego.getAccessCategory())
					&& (!aligned || ego.canChangeLaneVoluntarily(step, false))
					&& (usable < trigger || (!aligned && remaining <= ego.mandatoryLaneChangePreparationDistance()))) {
				return new Intent(step, Motive.STRATEGIC, true);
			}
		}

		Option l = option(ego, plan, left, true, best, offset);
		Option r = option(ego, plan, right, false, best, offset);
		double here = expectedSpeed(ego, current, ego.getDistanceToNextJunction(), ego.leading());
		if (state.askedToYield && GlobalVariables.LC2013_COOPERATIVE_PARAM > 0) {
			Option clear = faster(l, r);
			if (clear != null && clear.speed >= here * (1 - Math.min(1, GlobalVariables.LC2013_COOPERATIVE_PARAM))) {
				return new Intent(clear.lane, Motive.COOPERATIVE, false);
			}
		}

		double gain = GlobalVariables.LC2013_SPEED_GAIN_PARAM;
		if (gain > 0) {
			state.speedGainLeft = accumulate(state.speedGainLeft, l, here, false, dt);
			state.speedGainRight = accumulate(state.speedGainRight, r, here, true, dt);
			double threshold = GlobalVariables.LC2013_SPEED_GAIN_THRESHOLD / gain;
			double rightFactor = GlobalVariables.LC2013_SPEED_GAIN_RIGHT;
			boolean goLeft = qualifies(l, ego, here, state.speedGainLeft, threshold);
			boolean goRight = rightFactor > 0 && qualifies(r, ego, here, state.speedGainRight, threshold / rightFactor);
			if (goLeft || goRight) {
				boolean toLeft = goLeft && (!goRight || l.speed >= r.speed);
				double motivation = toLeft ? state.speedGainLeft : state.speedGainRight;
				return new Intent(toLeft ? left : right, Motive.SPEED_GAIN,
						motivation > GlobalVariables.LC2013_SPEED_GAIN_URGENCY);
			}
		}
		return keepRight(ego, r, here, dt);
	}

	private static double lengthWithGap(Vehicle ego) {
		return ego.length() + Math.max(0, GlobalVariables.KRAUSS_MIN_GAP);
	}

	/** Per-lane maneuver distance. The route search horizon is independent. */
	private static double preparation(Vehicle ego, boolean left, double speed) {
		double seconds = Math.max(0, GlobalVariables.LC2013_LOOKAHEAD_TIME);
		double factor = left ? Math.max(0, GlobalVariables.LC2013_LOOKAHEAD_LEFT) : 1;
		return speed * seconds * factor * GlobalVariables.LC2013_STRATEGIC_PARAM
				+ 2 * lengthWithGap(ego);
	}

	private static Option option(Vehicle ego, LaneContinuations plan, Lane lane, boolean left, Lane best, int offset) {
		if (lane == null || ego.isWithinNoLaneChangingArea()) return null;
		double remaining = ego.distanceInNewLane(lane);
		double available = remaining + plan.beyond(lane);
		boolean strategic = GlobalVariables.LC2013_STRATEGIC_PARAM >= 0;
		boolean away = left ? offset <= 0 : offset >= 0;
		// Compare with the best route, even when both adjacent lanes run out
		// at the same turn. Moving away adds an outward and a return maneuver.
		// Allow for acceleration into a gap during the physical lane change.
		double returnSpeed = Math.max(ego.laneChange.approachSpeed, ego.getDesiredSpeed());
		double budget = (Math.abs(offset) + 2) * preparation(ego, !left, returnSpeed);
		int queue = Math.max(0, ego.getLane().nVehicles() - 1);
		if (best != null && best != ego.getLane()) queue = Math.max(queue, best.nVehicles());
		boolean room = !strategic || available - queue * lengthWithGap(ego) > budget;
		if (away && !room && best != null && plan.beyond(lane) < plan.beyond(best)) return null;
		if (!ego.canChangeLaneVoluntarily(lane, room)) return null;
		Vehicle front = ego.leadVehicle(lane, remaining);
		return new Option(lane, expectedSpeed(ego, lane, remaining, front), available, front);
	}

	private static Option faster(Option left, Option right) {
		if (left == null) return right;
		return right == null || left.speed >= right.speed ? left : right;
	}

	/** Integrate once per decision, even when the threshold has not yet been reached. */
	private static double accumulate(double previous, Option option, double speed, boolean right, double dt) {
		if (option == null) return 0;
		double difference = option.speed - speed;
		if (difference < (right ? -5.0 / 3.6 : 0)) return previous * Math.pow(0.5, dt);
		if (!right && difference == 0) return previous * Math.pow(0.8, dt);
		return Math.max(0, previous + dt * difference / Math.max(MIN_GAIN_SPEED, option.speed));
	}

	private static boolean qualifies(Option option, Vehicle ego, double speed, double motivation, double threshold) {
		return option != null && motivation > threshold && option.speed > speed
				&& option.available > Math.max(0.1, ego.currentSpeed()) * GlobalVariables.LC2013_SPEED_GAIN_REMAIN_TIME;
	}

	private static Intent keepRight(Vehicle ego, Option right, double speed, double dt) {
		LaneChangeState state = ego.laneChange;
		double eagerness = GlobalVariables.LC2013_KEEP_RIGHT_PARAM * GlobalVariables.LC2013_REGULATORY_PARAM;
		if (right == null || eagerness <= 0 || right.speed + 5.0 / 3.6 < speed) {
			state.keepRight = 0;
			return null;
		}
		double vmax = Math.max(0.1, ego.getDesiredSpeed());
		double factor = vmax / Math.max(0.1, ego.getRoad().getSpeedLimit());
		double acceptance = GlobalVariables.LC2013_KEEP_RIGHT_ACCEPTANCE_TIME;
		acceptance = factor * (acceptance < 0 ? 7 * Math.max(1, ego.currentSpeed()) : acceptance);
		// Only count time actually available at full speed. Reserve the
		// stopping distance at the end of the available lane.
		double brake = KraussCarFollowing.kraussDecelMagnitude(ego);
		double headway = KraussCarFollowing.kraussHeadwayTime();
		double free = Math.max(0, right.available - vmax * (headway + 0.5 * vmax / brake));
		double time = free / vmax;
		if (right.leader != null && right.leader.currentSpeed() < vmax) {
			double position = ego.distanceInNewLane(right.lane);
			double safe = FollowingMath.secureGap(vmax, right.leader.currentSpeed(), brake,
					apparentDecel(right.leader), headway, GlobalVariables.KRAUSS_MIN_GAP);
			double gap = Math.max(0, ego.leadGap(right.leader, position) - safe);
			time = Math.min(time, gap / (vmax - right.leader.currentSpeed()));
		}
		state.keepRight += dt * (acceptance == 0 ? 1 : Math.min(1, time / acceptance));
		return state.keepRight * eagerness > KEEP_RIGHT_SECONDS + 1e-6
				? new Intent(right.lane, Motive.KEEP_RIGHT, false) : null;
	}

	private static double expectedSpeed(Vehicle ego, Lane lane, double distance, Vehicle leader) {
		double limit = Math.min(ego.getDesiredSpeed(), lane.getRoad().getSpeedLimit());
		if (leader == null) return limit;
		double ahead = leader.getDistanceOnLaneForSafety(lane);
		if (!Double.isFinite(ahead)) ahead = leader.getDistanceToNextJunction();
		double gap = Math.max(0, distance - ahead - leader.length());
		double tau = Math.max(KraussCarFollowing.kraussHeadwayTime(), GlobalVariables.LC2013_SPEED_GAIN_LOOKAHEAD);
		return Math.min(limit, FollowingMath.safeFollowSpeed(limit, gap, leader.currentSpeed(),
				apparentDecel(leader), KraussCarFollowing.kraussDecelMagnitude(ego), tau, GlobalVariables.KRAUSS_MIN_GAP));
	}

	private static double minGap() {
		return Math.max(GlobalVariables.KRAUSS_MIN_GAP, GlobalVariables.LC2013_MIN_GAP_LAT);
	}

	private static double assertiveness() {
		double impatience = Math.max(-0.5, Math.min(0.5, GlobalVariables.LC2013_IMPATIENCE));
		return Math.max(0.1, GlobalVariables.LC2013_ASSERTIVE * (1 + impatience));
	}

	/** Ask for a safe gap. A willingness to yield is not itself a gap. */
	private static boolean isSafe(Vehicle ego, Intent intent) {
		Lane target = intent.target;
		double distance = ego.distanceInNewLane(target);
		Vehicle lead = ego.leadVehicle(target, distance);
		Vehicle lag = ego.lagVehicle(target, distance);
		double assertive = assertiveness();
		double tau = Math.max(KraussCarFollowing.kraussHeadwayTime(), GlobalVariables.LC2013_HEADWAY_TIME);
		double minGap = minGap();
		if (lead != null) {
			double gap = ego.leadGap(lead, distance);
			double brake = KraussCarFollowing.kraussDecelMagnitude(ego);
			if (gap < requiredGap(ego, lead, tau, minGap) / assertive) {
				// In a reciprocal merge, the trailing driver opens a gap while
				// the front driver advances. Equal longitudinal positions appear
				// as a leader to both drivers, so break that tie consistently.
				// A front driver with a reservation for us waits until we have passed.
				boolean ahead = lead.laneChange.waitsFor() != ego
						&& (lead.getDistanceToNextJunction() < distance - LaneExchange.LEVEL || lead.getID() < ego.getID());
				if (intent.urgent && !ego.isInCorrectLane() && (lead.isInCorrectLane() || ahead)) {
					double safe = FollowingMath.safeFollowSpeed(ego.getDesiredSpeed(), gap, lead.currentSpeed(),
							apparentDecel(lead), brake, tau, minGap);
					advise(ego, (safe - ego.currentSpeed()) / GlobalVariables.SIMULATION_STEP_SIZE);
				}
				return false;
			}
		}
		if (lag != null) {
			double gap = ego.lagGap(lag, distance);
			double required = requiredGap(lag, ego, tau, minGap) / assertive;
			if (gap < required) {
				// A follower alongside our rear bumper cannot create a gap by
				// braking if we are already at the mandatory hold point. Let it
				// pass. Only negotiate when its reachable position is behind us.
				double seconds = Math.max(tau, distance / Math.max(1, ego.currentSpeed()));
				double speed = lag.currentSpeed();
				double braking = Math.max(0.1, GlobalVariables.LC2013_SAFE_DECEL);
				double timeBraking = Math.min(seconds, speed / braking);
				double stoppingTravel = timeBraking * (speed - 0.5 * braking * timeBraking);
				double advance = Math.min(ego.currentSpeed() * seconds,
						Math.max(0, distance - ego.mandatoryLaneChangePreparationDistance()));
				if (intent.urgent && gap + advance - stoppingTravel >= minGap / assertive
						&& ego.laneChange.waitsFor() != lag && GlobalVariables.LC2013_COOPERATIVE_PARAM > 0) {
					lag.laneChange.askedToYield = true;
					double cooperation = Math.min(1, GlobalVariables.LC2013_COOPERATIVE_PARAM)
							* Math.max(0, Math.min(1, GlobalVariables.LC2013_COOPERATIVE_SPEED));
					double decel = Math.max(0, 2 * (required - gap + speed * seconds - advance)
							/ (seconds * seconds));
					advise(lag, -cooperation * Math.min(decel, Math.max(0, GlobalVariables.LC2013_SAFE_DECEL)));
				}
				return false;
			}
		}
		// Cars that have just left the road or not reached it yet are not asked to make room.
		return (lead != null || ego.hasRoomBehindLeaving(target, distance,
						(other, gap) -> gap >= requiredGap(ego, other, tau, minGap) / assertive))
				&& (lag != null || ego.hasRoomBeforeEntering(target, distance,
						(other, gap) -> gap >= requiredGap(other, ego, tau, minGap) / assertive));
	}

	private static double requiredGap(Vehicle follower, Vehicle front, double tau, double minGap) {
		return FollowingMath.secureGap(follower.currentSpeed(), front.currentSpeed(),
				KraussCarFollowing.kraussDecelMagnitude(follower), apparentDecel(front), tau, minGap);
	}

	private static double apparentDecel(Vehicle vehicle) {
		return FollowingMath.positiveOr(GlobalVariables.KRAUSS_APPARENT_DECEL,
				Math.max(0.1, -vehicle.effectiveNormalDeceleration()));
	}
}
