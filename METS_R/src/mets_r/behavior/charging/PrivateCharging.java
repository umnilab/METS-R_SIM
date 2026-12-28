package mets_r.behavior.charging;

import java.util.function.BooleanSupplier;

import mets_r.ContextCreator;
import mets_r.behavior.ChargingVehicleBehavior;
import mets_r.facility.ChargingStation;
import mets_r.facility.CityContext;
import mets_r.mobility.ElectricVehicle;

/**
 * Private EVs charge once the battery is low or too weak for the trip. They
 * prefer the cheapest station in range, then the nearest, and weigh L2 against
 * fast charging by cost, time and the queues at the stations they would use.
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
		double shareOfL2 = ChargerLogit.shareOfL2(ev,
				expectedWait(ev, ChargingStation.L2), expectedWait(ev, ChargingStation.L3));
		return ev.getRandom().nextDouble() < shareOfL2 ? ChargingStation.L2 : ChargingStation.L3;
	}

	/** Prefer the selected charger type and allow L2 as a fallback for a fast charging request. */
	@Override
	public ChargingStation selectStation(ElectricVehicle ev, int chargerType) {
		ChargingStation station = cheapestThenNearest(ev, chargerType);
		return station == null && chargerType == ChargingStation.L3
				? cheapestThenNearest(ev, ChargingStation.L2) : station;
	}

	/** Hours. Zero if no station has this type of charger. */
	private static double expectedWait(ElectricVehicle ev, int chargerType) {
		ChargingStation station = cheapestThenNearest(ev, chargerType);
		if (station == null) return 0.0;
		return Math.max(0.0, chargerType == ChargingStation.L2 ? station.waitingTimeL2() : station.waitingTimeL3());
	}

	private static ChargingStation cheapestThenNearest(ElectricVehicle ev, int chargerType) {
		CityContext city = ContextCreator.getCityContext();
		ChargingStation station = city.findCheapestChargingStation(ev.getCurrentCoord(), chargerType);
		return station != null ? station : city.findNearestChargingStation(ev.getCurrentCoord(), chargerType);
	}
}
