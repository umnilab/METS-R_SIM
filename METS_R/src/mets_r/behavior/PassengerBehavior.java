package mets_r.behavior;

import java.util.Random;

/** Mode choice, ride sharing and patience of travelers without a car. */
public interface PassengerBehavior extends Behavior {
	/** Share (0 to 1) of travelers taking the bus instead of a taxi. Times in s, distances in m. */
	double busShare(double taxiTime, double taxiDistance, double busTime, double busDistance);

	/** Whether one traveler shares a taxi, given the share (0 to 1) who would. */
	boolean sharesRide(double sharableRate, Random random);

	/** Maximum taxi wait in simulation ticks for requests generated in the given demand hour. */
	int maxTaxiWait(int hour);

	/** Longest wait (ticks) for a bus. */
	int maxBusWait();
}
