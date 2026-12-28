package mets_r.behavior.charging;

import java.util.function.BooleanSupplier;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.behavior.ChargingVehicleBehavior;
import mets_r.facility.ChargingStation;
import mets_r.facility.CityContext;
import mets_r.mobility.ElectricVehicle;

/**
 * Taxis and buses go to the nearest station with one type of charger and take
 * the charger it assigns. With PROACTIVE_CHARGING they also charge earlier
 * while the fleet can spare them.
 */
public final class FleetCharging implements ChargingVehicleBehavior {
	private final int stationType;

	/** @param stationType type of charger a station must have, ChargingStation.L3 or BUS */
	public FleetCharging(int stationType) {
		this.stationType = stationType;
	}

	@Override
	public String name() {
		return "FLEET";
	}

	@Override
	public boolean needsCharging(ElectricVehicle ev, BooleanSupplier canBeSpared) {
		return !ev.hasEnoughBattery() || GlobalVariables.PROACTIVE_CHARGING
				&& ev.getBatteryLevel() <= ev.getHigherRechargeLevel() && canBeSpared.getAsBoolean();
	}

	/** Leave plug assignment to the station. The fleet type still determines the station search. */
	@Override
	public int chargerType(ElectricVehicle ev) {
		return ChargingStation.NONE_OF_THE_ABOVE;
	}

	@Override
	public ChargingStation selectStation(ElectricVehicle ev, int chargerType) {
		if (chargerType == ChargingStation.NONE_OF_THE_ABOVE) chargerType = this.stationType;
		CityContext city = ContextCreator.getCityContext();
		ChargingStation station = city.findNearestChargingStation(ev.getCurrentCoord(), chargerType);
		return station == null && chargerType == ChargingStation.L3
				? city.findNearestChargingStation(ev.getCurrentCoord(), ChargingStation.L2) : station;
	}
}
