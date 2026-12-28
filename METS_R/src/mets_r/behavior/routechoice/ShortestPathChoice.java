package mets_r.behavior.routechoice;

import java.util.Random;

import mets_r.behavior.RouteChoiceBehavior;

/** Always select the first path in travel-time order without drawing a random number. */
public final class ShortestPathChoice implements RouteChoiceBehavior {
	@Override
	public String name() {
		return "SHORTEST_PATH";
	}

	@Override
	public int paths() {
		return 1;
	}

	@Override
	public int choose(double[] travelTimes, Random random) {
		return 0;
	}
}
