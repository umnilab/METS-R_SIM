package mets_r.behavior;

import java.util.Random;

import mets_r.facility.ChargingStation;
import mets_r.mobility.ElectricVehicle;

/** How a station assigns chargers and how fast it charges. */
public interface ChargingStationBehavior extends Behavior {
	/** Choose L2 or L3 when both exist and the arriving car has no preference. */
	int assignCharger(ChargingStation station, ElectricVehicle ev, Random random);

	/** State of charge (0 to 1) after charging for the given number of hours. */
	double chargedSoc(double soc, double capacityKWh, double powerKW, double hours);
}
