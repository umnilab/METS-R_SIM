package mets_r.behavior.charging;

import java.util.function.BooleanSupplier;

import mets_r.ContextCreator;
import mets_r.behavior.ChargingVehicleBehavior;
import mets_r.facility.ChargingStation;
import mets_r.facility.CityContext;
import mets_r.mobility.ElectricVehicle;

/**
 * Private EVs charge once the battery is low or too weak for the trip. They
 * weigh L2 against fast charging and prefer the cheapest station in range.
 */
public final class PrivateCharging implements ChargingVehicleBehavior {
	@Override
	public String name() {
		return "PRIVATE";
	}

	@Override
	public boolean needsCharging(ElectricVehicle ev, BooleanSupplier canBeSpared) {
		return !ev.hasEnoughBattery();
	}

	@Override
	public boolean needsChargingEnRoute(ElectricVehicle ev) {
		return !ev.hasEnoughBattery(ev.getDistToTravel()) && ev.getBatteryLevel() < ev.getHigherRechargeLevel();
	}

	@Override
	public int chargerType(ElectricVehicle ev) {
		return ev.getRandom().nextDouble() < ChargerLogit.shareOfL2(ev, 0.0, 0.0)
				? ChargingStation.L2 : ChargingStation.L3;
	}

	@Override
	public ChargingStation selectStation(ElectricVehicle ev, int chargerType) {
		ChargingStation station = cheapestThenNearest(ev, chargerType);
		return station == null && chargerType == ChargingStation.L3
				? cheapestThenNearest(ev, ChargingStation.L2) : station;
	}

	private static ChargingStation cheapestThenNearest(ElectricVehicle ev, int chargerType) {
		CityContext city = ContextCreator.getCityContext();
		ChargingStation station = city.findCheapestChargingStation(ev.getCurrentCoord(), chargerType);
		return station != null ? station : city.findNearestChargingStation(ev.getCurrentCoord(), chargerType);
	}
}
