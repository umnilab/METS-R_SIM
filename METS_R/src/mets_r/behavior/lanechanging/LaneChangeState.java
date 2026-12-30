package mets_r.behavior.lanechanging;

import java.util.Map;

import mets_r.mobility.Vehicle;

/** Per-driver lane change memory. Only persistent decisions belong in snapshots. */
public final class LaneChangeState {
	public boolean nosing;
	public double accelerationAdvice = Double.POSITIVE_INFINITY;
	public int blockedTicks;
	public double speedGainLeft;
	public double speedGainRight;
	public double keepRight;
	double approachSpeed;
	boolean askedToYield;
	LaneContinuations route;

	// Reservation for the current tick, see LaneExchange. It is settled again in every tick
	// from the positions alone, so a snapshot does not need it.
	private Vehicle waitsFor;
	private double waitingDistance;
	private Vehicle impassable;

	/** Leave room for this vehicle to merge first. With several, keep the position farthest back. */
	void waitFor(Vehicle first, double distance) {
		if (waitsFor != null && waitingDistance >= distance) return;
		waitsFor = first;
		waitingDistance = distance;
	}

	/** This vehicle and the other one need each other's lane, but no longer have the road for that. */
	void cannotPass(Vehicle other) {
		impassable = other;
	}

	/** The vehicle with which lanes can no longer be exchanged, or null. */
	public Vehicle impassable() {
		return impassable;
	}

	void stopWaiting() {
		waitsFor = impassable = null;
		waitingDistance = 0;
	}

	Vehicle waitsFor() {
		return waitsFor;
	}

	/** Distance to the junction that this vehicle may not pass yet. Zero without a reservation. */
	public double waitingDistance() {
		return waitingDistance;
	}

	public void invalidateRoute() {
		route = null;
	}

	public void completed() {
		speedGainLeft = speedGainRight = keepRight = approachSpeed = 0;
		blockedTicks = 0;
		invalidateRoute();
	}

	public void leaveRoad() {
		nosing = false;
		stopWaiting();
		completed();
		clearAdvice();
	}

	public void clearAdvice() {
		accelerationAdvice = Double.POSITIVE_INFINITY;
		askedToYield = false;
	}

	public void saveMotivation(Map<String, Object> state) {
		state.put("lcGainLeft", speedGainLeft);
		state.put("lcGainRight", speedGainRight);
		state.put("lcKeepRight", keepRight);
		state.put("lcApproachSpeed", approachSpeed);
		state.put("lcBlockedTicks", blockedTicks);
	}

	public void restoreMotivation(Map<String, Object> state) {
		clearAdvice();
		invalidateRoute();
		speedGainLeft = value(state.get("lcGainLeft"));
		speedGainRight = value(state.get("lcGainRight"));
		keepRight = value(state.get("lcKeepRight"));
		approachSpeed = value(state.get("lcApproachSpeed"));
		blockedTicks = (int) value(state.get("lcBlockedTicks"));
	}

	private static double value(Object raw) {
		return raw instanceof Number n && Double.isFinite(n.doubleValue()) ? Math.max(0, n.doubleValue()) : 0;
	}
}
