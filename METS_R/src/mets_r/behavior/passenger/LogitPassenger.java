package mets_r.behavior.passenger;

import java.util.Random;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.behavior.PassengerBehavior;

/** Binary logit between bus and taxi. Taxi riders give up after a while, bus riders never do. */
public final class LogitPassenger implements PassengerBehavior {
	private static final double METERS_PER_MILE = 1609;

	@Override
	public String name() {
		return "LOGIT";
	}

	/** Convert the travel times to minutes and taxi distance to miles for the fare calculation. */
	@Override
	public double busShare(double taxiTime, double taxiDistance, double busTime, double busDistance) {
		if (!isFinitePositive(taxiTime) || !isFinitePositive(busTime)
				|| !isFinitePositive(taxiDistance) || !isFinitePositive(busDistance)) {
			return 0.0;
		}
		double taxiUtility = GlobalVariables.MS_ALPHA * (GlobalVariables.INITIAL_PRICE_TAXI
				+ GlobalVariables.BASE_PRICE_TAXI * taxiDistance / METERS_PER_MILE)
				+ GlobalVariables.MS_BETA * (taxiTime / 60) + GlobalVariables.TAXI_BASE;
		double busUtility = GlobalVariables.MS_ALPHA * GlobalVariables.BUS_TICKET_PRICE
				+ GlobalVariables.MS_BETA * (busTime / 60) + GlobalVariables.BUS_BASE;
		return logistic((busUtility + 1.0) - taxiUtility);
	}

	@Override
	public boolean sharesRide(double sharableRate, Random random) {
		return random.nextDouble() < sharableRate;
	}

	@Override
	public int maxTaxiWait(int hour) {
		return (int) (ContextCreator.travel_demand.getWaitingThreshold(hour) / GlobalVariables.SIMULATION_STEP_SIZE);
	}

	@Override
	public int maxBusWait() {
		return GlobalVariables.SIMULATION_STOP_TIME;
	}

	private static boolean isFinitePositive(double value) {
		return Double.isFinite(value) && value > 0;
	}

	private static double logistic(double value) {
		if (value >= 0) return 1.0 / (1.0 + Math.exp(-value));
		double exp = Math.exp(value); // avoids overflow for large negative values
		return exp / (1.0 + exp);
	}
}
