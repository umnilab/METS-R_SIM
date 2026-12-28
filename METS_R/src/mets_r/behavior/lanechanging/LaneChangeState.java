package mets_r.behavior.lanechanging;

/** What the lane-changing models remember about one vehicle. Not part of save files. */
public final class LaneChangeState {
	/** Ahmed: a required change found no gap, so the vehicle forces its way in. */
	public boolean nosing;
	/** Ahmed: the vehicle slows down for a nosing vehicle. */
	public boolean yielding;

	/** LC2013: highest acceleration (m/s2) that helps a lane change in this tick. */
	public double accelerationAdvice = Double.POSITIVE_INFINITY;
	/** LC2013: motivation built up over time, from 0 to 1. */
	public double speedGainLeft;
	public double speedGainRight;
	public double keepRight;
	/** LC2013: decisions in a row that wanted a change but could not start one. */
	public int blockedTicks;

	/** Clear road-specific flags and advice while retaining accumulated motivation. */
	public void leaveRoad() {
		nosing = false;
		yielding = false;
		clearAdvice();
	}

	/** Positive infinity leaves the car-following decision unconstrained. */
	public void clearAdvice() {
		accelerationAdvice = Double.POSITIVE_INFINITY;
	}
}
