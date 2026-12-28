package mets_r.behavior.charging;

import java.util.Random;

import mets_r.GlobalVariables;
import mets_r.behavior.ChargingStationBehavior;
import mets_r.facility.ChargingStation;
import mets_r.mobility.ElectricVehicle;

/**
 * Cars pick a charger by cost, charging time and the current queues. Power is
 * constant up to CHARGING_TAPER_START_SOC and then falls towards zero at 100%.
 */
public final class TaperedCharging implements ChargingStationBehavior {
	@Override
	public String name() {
		return "TAPERED";
	}

	@Override
	public int assignCharger(ChargingStation station, ElectricVehicle ev, Random random) {
		double shareOfL2 = ChargerLogit.shareOfL2(ev, station.waitingTimeL2(), station.waitingTimeL3());
		return random.nextDouble() < shareOfL2 ? ChargingStation.L2 : ChargingStation.L3;
	}

	/** Split an interval that crosses the taper threshold into constant-power and declining-power portions. */
	@Override
	public double chargedSoc(double initialSoc, double capacityKWh, double powerKW, double hours) {
		double soc = Math.max(0.0, Math.min(1.0, initialSoc));
		if (!Double.isFinite(capacityKWh) || !Double.isFinite(powerKW) || !Double.isFinite(hours)
				|| capacityKWh <= 0.0 || powerKW <= 0.0 || hours <= 0.0 || soc >= 1.0) {
			return soc;
		}
		double rate = powerKW / capacityKWh; // share of the capacity charged per hour at full power
		double taperStart = GlobalVariables.CHARGING_TAPER_START_SOC;
		if (taperStart == 1.0) {
			return Math.min(1.0, soc + rate * hours);
		}
		if (soc < taperStart) {
			double hoursToTaper = (taperStart - soc) / rate;
			if (hours <= hoursToTaper) {
				return Math.min(1.0, soc + rate * hours);
			}
			soc = taperStart;
			hours -= hoursToTaper;
		}
		// d(soc)/dt = factor * rate * (1 - soc). The factor keeps the power continuous
		// at taperStart, so it never exceeds the charger's rated power.
		double factor = 1.0 / (1.0 - taperStart);
		return Math.min(1.0, 1.0 - (1.0 - soc) * Math.exp(-factor * rate * hours));
	}
}
