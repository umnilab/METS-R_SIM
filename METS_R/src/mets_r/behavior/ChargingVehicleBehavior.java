package mets_r.behavior;

import java.util.function.BooleanSupplier;

import mets_r.facility.ChargingStation;
import mets_r.mobility.ElectricVehicle;

/** When, where and with which charger an electric vehicle charges. */
public interface ChargingVehicleBehavior extends Behavior {
	/** Check the battery between trips. Fleet policies can consult {@code canBeSpared} before charging early. */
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
