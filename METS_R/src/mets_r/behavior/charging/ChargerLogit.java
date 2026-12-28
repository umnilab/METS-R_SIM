package mets_r.behavior.charging;

import mets_r.GlobalVariables;
import mets_r.mobility.ElectricVehicle;

/** Binary logit between Level 2 and DC fast charging. */
final class ChargerLogit {
	private ChargerLogit() {
	}

	/** Probability of choosing L2, given the expected waits in hours. */
	static double shareOfL2(ElectricVehicle ev, double waitL2, double waitL3) {
		double hoursL2 = hoursToTarget(ev, GlobalVariables.CHARGING_SPEED_L2);
		double hoursL3 = hoursToTarget(ev, GlobalVariables.CHARGING_SPEED_DCFC);
		double utilityL2 = GlobalVariables.CHARGING_UTILITY_C0 + GlobalVariables.CHARGING_UTILITY_ALPHA * waitL2
				+ GlobalVariables.CHARGING_UTILITY_BETA * hoursL2 * GlobalVariables.CHARGING_FEE_L2
				+ GlobalVariables.CHARGING_UTILITY_C1 * (ev.getSoC() > GlobalVariables.CHARGING_TAPER_START_SOC ? 1 : 0);
		double utilityL3 = GlobalVariables.CHARGING_UTILITY_ALPHA * waitL3
				+ GlobalVariables.CHARGING_UTILITY_BETA * hoursL3 * GlobalVariables.CHARGING_FEE_DCFC
				+ GlobalVariables.CHARGING_UTILITY_GAMMA * hoursL3;
		return Math.exp(utilityL2) / (Math.exp(utilityL2) + Math.exp(utilityL3));
	}

	/** Estimate hours to the target at rated power for the charger choice calculation. */
	private static double hoursToTarget(ElectricVehicle ev, double powerKW) {
		return Math.max(0.0, (ev.getBatteryCapacity() * GlobalVariables.CHARGING_TARGET_SOC
				- ev.getBatteryLevel()) / powerKW);
	}
}
