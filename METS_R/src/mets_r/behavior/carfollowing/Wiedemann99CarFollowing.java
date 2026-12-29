package mets_r.behavior.carfollowing;

import mets_r.GlobalVariables;
import mets_r.mobility.Vehicle;
import mets_r.mobility.Vehicle.FollowingLeader;

/** Wiedemann 99 in physical bumper-gap coordinates. The CC parameters retain
 * METS-R's driver calibration and acceleration endpoints at 0 and 80 km/h. */
public final class Wiedemann99CarFollowing extends WiedemannCarFollowing {
	@Override
	public String name() {
		return "WIEDEMANN99";
	}

	@Override
	public double acceleration(Vehicle ego, FollowingLeader front) {
		double v = ego.currentSpeed();
		double stop = Math.max(0, GlobalVariables.WIEDEMANN99_CC0);
		double headway = Math.max(0, GlobalVariables.WIEDEMANN99_CC1);
		double free = freeAcceleration(ego);
		if (front == null) return finish(ego, null, free, stop, 0);

		double gap = front.gap();
		double dv = front.speed() - v;
		double followingSpeed = v;
		if (front.speed() <= 0) {
			followingSpeed = 0;
		} else if (dv < 0 && front.acceleration() >= 1) {
			followingSpeed = Math.max(0, front.speed() + dv * (ego.wiedemann99Z() - 0.5));
		}
		double lower = stop + headway * followingSpeed;
		double upper = lower + Math.max(0, GlobalVariables.WIEDEMANN99_CC2);
		double approach = upper + GlobalVariables.WIEDEMANN99_CC3 * (dv - GlobalVariables.WIEDEMANN99_CC4);
		double sensitivity = distanceSensitivity(gap);
		double closing = v > 0 ? GlobalVariables.WIEDEMANN99_CC4 - sensitivity : 0;
		double opening = sensitivity + (front.speed() > GlobalVariables.WIEDEMANN99_CC5
				? GlobalVariables.WIEDEMANN99_CC5 : 0);
		double oscillation = Math.max(0, GlobalVariables.WIEDEMANN99_CC7);
		boolean approaching = dv < closing && gap < approach;
		double request;
		if (dv < opening && gap <= lower) {
			// Inside the minimum following distance, use the leader's acceleration
			// and the rate of closure, avoiding a singularity at standstill.
			request = 0;
			if (dv < 0) {
				request = front.acceleration() - (gap > stop ? dv * dv / (gap - stop) : 0.5 * (opening - dv));
			}
			request = Math.max(-10 + 0.5 * Math.sqrt(v), Math.min(-oscillation, request));
		} else if (front.speed() <= GlobalVariables.WIEDEMANN99_CC5 && gap <= upper
				&& (!approaching || ego.currentAcc() >= 0)) {
			// Wiedemann 99 may come to rest anywhere in the following band. Close up
			// to CC0 behind a stopped queue, unless already braking to arrive there.
			double tau = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, headway);
			request = Math.min(free, (dv + (gap - stop - v * headway) / tau) / tau);
		} else if (approaching) {
			request = -0.5 * dv * dv / Math.max(0.1, gap - lower + 0.1);
		} else if (dv < opening && gap < upper) {
			// Persist in the current phase until a threshold is crossed. Start
			// a neutral driver toward the interior of the following band.
			boolean openingGap = ego.currentAcc() < 0
					|| (ego.currentAcc() == 0 && gap <= (lower + upper) * 0.5);
			request = openingGap ? Math.min(ego.currentAcc(), -oscillation)
					: Math.max(ego.currentAcc(), oscillation);
		} else {
			request = gap < upper ? Math.min(free, dv * dv / (upper - gap)) : free;
		}
		ego.setWiedemannOscillationSign(request > 0 ? 1 : -1);
		return finish(ego, front, request, stop, 0);
	}

	static double distanceSensitivity(double gap) {
		return GlobalVariables.WIEDEMANN99_CC6 * gap * gap / 10000;
	}

	private static double freeAcceleration(Vehicle ego) {
		double fraction = Math.min(1, ego.currentSpeed() / (80 / 3.6));
		return GlobalVariables.WIEDEMANN99_CC8 * (1 - fraction)
				+ GlobalVariables.WIEDEMANN99_CC9 * fraction + ego.wiedemann99Z();
	}
}
