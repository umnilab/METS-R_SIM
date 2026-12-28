package mets_r.behavior.carfollowing;

/** Safe-speed and braking formulas shared by car following and LC2013. */
public final class FollowingMath {
	private FollowingMath() {
	}

	/** Speed that leaves the minimum gap after both vehicles brake, allowing the follower a reaction time of tau. */
	public static double safeFollowSpeed(double openRoadSpeed, double gap, double leaderSpeed,
			double leaderApparentDecel, double followerDecel, double tau, double minGap) {
		if (Double.isInfinite(gap) || gap == Double.MAX_VALUE) {
			return Math.max(0.0, openRoadSpeed);
		}
		double availableGap = Math.max(0.0, gap - Math.max(0.0, minGap));
		double leaderStoppingDistance = leaderSpeed * leaderSpeed
				/ (2.0 * Math.max(0.1, leaderApparentDecel));
		double brakeTerm = Math.max(0.1, followerDecel) * tau;
		double radicand = brakeTerm * brakeTerm
				+ 2.0 * Math.max(0.1, followerDecel) * (availableGap + leaderStoppingDistance);
		return Math.max(0.0, -brakeTerm + Math.sqrt(Math.max(0.0, radicand)));
	}

	/** Minimum spacing in meters for the given reaction time and positive braking magnitudes. */
	public static double secureGap(double followerSpeed, double leaderSpeed, double followerDecel,
			double leaderApparentDecel, double tau, double minGap) {
		double followerStoppingDistance = followerSpeed * tau
				+ followerSpeed * followerSpeed / (2.0 * Math.max(0.1, followerDecel));
		double leaderStoppingDistance = leaderSpeed * leaderSpeed
				/ (2.0 * Math.max(0.1, leaderApparentDecel));
		return Math.max(minGap, minGap + followerStoppingDistance - leaderStoppingDistance);
	}

	/** Return positive infinity if the follower has no usable braking distance after reacting. */
	public static double requiredFollowerDecel(double gap, double followerSpeed, double leaderSpeed,
			double leaderApparentDecel, double tau, double minGap) {
		double usable = gap - Math.max(0.0, minGap) - followerSpeed * tau
				+ leaderSpeed * leaderSpeed / (2.0 * Math.max(0.1, leaderApparentDecel));
		if (usable <= 0.0) {
			return Double.POSITIVE_INFINITY;
		}
		return followerSpeed * followerSpeed / (2.0 * usable);
	}

	public static double positiveOr(double value, double fallback) {
		return value > 0.0 ? value : fallback;
	}
}
