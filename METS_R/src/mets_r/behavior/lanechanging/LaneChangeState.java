package mets_r.behavior.lanechanging;

import java.util.Map;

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
