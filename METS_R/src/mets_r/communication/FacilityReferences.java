package mets_r.communication;

import java.util.Queue;
import java.util.function.Predicate;

import mets_r.ContextCreator;
import mets_r.facility.Road;
import mets_r.facility.Zone;
import mets_r.mobility.ElectricBus;
import mets_r.mobility.ElectricTaxi;
import mets_r.mobility.ElectricVehicle;
import mets_r.mobility.Plan;
import mets_r.mobility.Request;
import mets_r.mobility.Vehicle;
import mets_r.mobility.VehicleContext;

/** Checks live references before the control API removes a facility at a tick boundary. */
final class FacilityReferences {
	// --- Vehicle positions and planned visits ---

	private FacilityReferences() {
	}

	static boolean vehiclesReferenceZone(int id) {
		return anyVehicle(v -> v.getOriginID() == id || v.getDestID() == id
				|| v instanceof ElectricTaxi taxi && taxi.getCurrentZone() == id
				|| v instanceof ElectricBus bus && bus.getBusStops().contains(id)
				|| plansVisitZone(v, id));
	}

	static boolean vehiclesReferenceChargingStation(int id) {
		return anyVehicle(v -> (v instanceof ElectricVehicle ev && ev.isOnChargingRoute() && ev.getDestID() == id)
				|| plansVisitZone(v, id));
	}

	static boolean vehiclesReferenceRoad(int id) {
		return anyVehicle(v -> {
			if (v.getCurrentParkingRoad() == id || onRoad(v.getRoad(), id) || onRoad(v.getNextRoad(), id)) return true;
			var path = v.getRoadPath();
			if (path != null) {
				for (Road road : path) if (onRoad(road, id)) return true;
			}
			for (Plan plan : v.getPlan()) if (plan.getDestRoadID() == id) return true;
			return false;
		});
	}

	private static boolean plansVisitZone(Vehicle vehicle, int id) {
		for (Plan plan : vehicle.getPlan()) {
			if (plan.getDestZoneID() == id) return true;
		}
		return false;
	}

	private static boolean onRoad(Road road, int id) {
		return road != null && road.getID() == id;
	}

	private static boolean anyVehicle(Predicate<Vehicle> matches) {
		VehicleContext vehicles = ContextCreator.getVehicleContext();
		return any(vehicles.getPrivateEVs(), matches) || any(vehicles.getPrivateGVs(), matches)
				|| any(vehicles.getTaxis(), matches) || any(vehicles.getBuses(), matches);
	}

	// --- Pending, assigned and onboard requests ---

	static boolean requestsReferenceZone(Zone zone) {
		// A transfer can be queued here even when both trip endpoints are elsewhere.
		int id = zone.getID();
		return anyPending(zone, request -> true)
				|| anyRequest(r -> r.getOriginZone() == id || r.getDestZone() == id);
	}

	static boolean requestsReferenceRoad(int id) {
		return anyRequest(r -> r.getOriginRoad() == id || r.getDestRoad() == id);
	}

	private static boolean anyRequest(Predicate<Request> matches) {
		for (Zone zone : ContextCreator.getZoneContext().getAll()) {
			if (anyPending(zone, matches)) return true;
		}
		VehicleContext vehicles = ContextCreator.getVehicleContext();
		for (ElectricTaxi taxi : vehicles.getTaxis()) {
			if (any(taxi.getToBoardRequests(), matches) || any(taxi.getOnBoardRequests(), matches)) return true;
		}
		for (ElectricBus bus : vehicles.getBuses()) {
			for (Queue<Request> queue : bus.getToBoardRequests()) if (any(queue, matches)) return true;
			for (Queue<Request> queue : bus.getOnBoardRequests()) if (any(queue, matches)) return true;
		}
		return false;
	}

	private static boolean anyPending(Zone zone, Predicate<Request> matches) {
		if (any(zone.getTaxiRequestQueue(), matches) || any(zone.getBusRequestQueue(), matches)
				|| any(zone.getToAddTaxiRequestQueue(), matches) || any(zone.getToAddBusRequestQueue(), matches)) {
			return true;
		}
		for (Queue<Request> queue : zone.getSharableRequestForTaxi().values()) {
			if (any(queue, matches)) return true;
		}
		return false;
	}

	private static <T> boolean any(Iterable<? extends T> items, Predicate<T> matches) {
		for (T item : items) if (matches.test(item)) return true;
		return false;
	}
}
