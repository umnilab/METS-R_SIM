package mets_r.behavior.routechoice;

import java.util.Random;

import mets_r.GlobalVariables;
import mets_r.behavior.RouteChoiceBehavior;

/** Multinomial logit choice among the K_VALUE shortest paths. */
public final class LogitPathChoice implements RouteChoiceBehavior {
	@Override
	public String name() {
		return "K_SHORTEST_PATH";
	}

	@Override
	public int paths() {
		return GlobalVariables.K_VALUE;
	}

	/** Use one random draw for the whole choice so the number of paths does not change the draw count. */
	@Override
	public int choose(double[] travelTimes, Random random) {
		double total = 0.0;
		for (double travelTime : travelTimes) {
			total += Math.exp(-GlobalVariables.THETA_LOGIT * travelTime);
		}
		double draw = random.nextDouble();
		double cumulative = 0.0;
		for (int i = 0; i < travelTimes.length; i++) {
			cumulative += Math.exp(-GlobalVariables.THETA_LOGIT * travelTimes[i]) / total;
			if (draw < cumulative) return i;
		}
		return 0; // rounding, or routes so long that every weight is zero
	}
}
