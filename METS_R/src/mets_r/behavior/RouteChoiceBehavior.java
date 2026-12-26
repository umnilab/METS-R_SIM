package mets_r.behavior;

import java.util.Random;

/** Which of the shortest paths a driver takes. */
public interface RouteChoiceBehavior extends Behavior {
	/** How many paths to compare. With 1, every driver takes the shortest path, which can be cached. */
	int paths();

	/** Index of the path to take. The travel times (s) run from shortest to longest. */
	int choose(double[] travelTimes, Random random);
}
