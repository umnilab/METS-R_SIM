package mets_r.behavior;

import java.util.function.BooleanSupplier;

import mets_r.facility.ChargingStation;
import mets_r.mobility.ElectricVehicle;

/** When, where and with which charger an electric vehicle charges. */
public interface ChargingVehicleBehavior extends Behavior {
	/** Whether to charge between trips. canBeSpared tells whether the fleet can do without the vehicle. */
	boolean needsCharging(ElectricVehicle ev, BooleanSupplier canBeSpared);

	/** Whether to interrupt a private trip to charge. Checked each time the vehicle enters a road. */
	default boolean needsChargingEnRoute(ElectricVehicle ev) {
		return false;
	}

	/** ChargingStation.L2, L3 or BUS, or NONE_OF_THE_ABOVE to take what the station assigns. */
	int chargerType(ElectricVehicle ev);

	/** Station to charge at, or null if none fits. The type comes from chargerType or the control API. */
	ChargingStation selectStation(ElectricVehicle ev, int chargerType);
}
