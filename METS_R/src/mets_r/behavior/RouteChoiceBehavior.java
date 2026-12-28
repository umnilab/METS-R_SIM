package mets_r.behavior;

import java.util.Random;

/** Which of the shortest paths a driver takes. */
public interface RouteChoiceBehavior extends Behavior {
	/** How many paths to compare. With 1, every driver takes the shortest path, which can be cached. */
	int paths();

	/** Return a zero-based index into the travel times, sorted from shortest to longest in seconds. */
	int choose(double[] travelTimes, Random random);
}
