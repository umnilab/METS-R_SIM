package mets_r.behavior.taxi;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.behavior.TaxiBehavior;
import mets_r.facility.Zone;
import mets_r.mobility.ElectricTaxi;
import mets_r.mobility.Request;

/**
 * Serves requests with taxis from the same zone, first come, first served.
 * Zones with taxis to spare send some to neighboring zones with a shortage.
 */
public final class ZoneBasedTaxi implements TaxiBehavior {
	/** Sends somewhat more taxis than the expected number, as some will not arrive in time. */
	private static final double RELOCATION_FACTOR = 1.25;

	@Override
	public String name() {
		return "ZONE_BASED";
	}

	// --- Dispatch ---
	// Group shared requests by destination before serving the individual taxi queue.

	@Override
	public void dispatch(Zone zone) {
		Queue<ElectricTaxi> taxis = new ArrayDeque<ElectricTaxi>();
		for (ElectricTaxi taxi : ContextCreator.getVehicleContext().getAvailableTaxisSorted(zone.getID())) {
			if (taxi.hasEnoughBattery()) taxis.add(taxi);
		}
		// Riders with the same destination zone share taxis.
		for (Queue<Request> requests : zone.getSharableRequestForTaxi().values()) {
			while (!requests.isEmpty() && !taxis.isEmpty()) {
				ElectricTaxi taxi = taxis.peek();
				List<Request> riders = takeRiders(requests, taxi.remainingCapacity());
				if (riders.isEmpty()) break;
				if (zone.assignTaxi(taxi, riders)) taxis.poll();
			}
		}
		Queue<Request> requests = zone.getTaxiRequestQueue();
		while (!requests.isEmpty() && !taxis.isEmpty()) {
			if (zone.assignTaxi(taxis.peek(), List.of(requests.poll()))) taxis.poll();
		}
	}

	/** Keep parties together. Stop at the first party that cannot fit in the remaining seats. */
	private static List<Request> takeRiders(Queue<Request> requests, int seats) {
		List<Request> riders = new ArrayList<Request>();
		while (!requests.isEmpty() && requests.peek().getNumPeople() <= seats) {
			seats -= requests.peek().getNumPeople();
			riders.add(requests.poll());
		}
		return riders;
	}

	// --- Relocation and projected supply ---

	@Override
	public void relocate(Zone zone) {
		int horizon = horizon();
		if (!zone.hasEnoughTaxi(horizon)) {
			// Zones with a shortage also draw, so results match runs of earlier versions.
			zone.getRandomRelocate().nextDouble();
			return;
		}
		List<Zone> shortages = new ArrayList<Zone>();
		double totalDemand = 0;
		for (int id : zone.getNeighboringZones()) {
			Zone neighbor = ContextCreator.getZoneContext().get(id);
			if (!neighbor.hasEnoughTaxi(horizon)) {
				totalDemand += neighbor.getVehicleDeficiency();
				shortages.add(neighbor);
			}
		}
		if (totalDemand <= 0) return;

		List<ElectricTaxi> taxis = ContextCreator.getVehicleContext().getAvailableTaxisSorted(zone.getID());
		int next = 0;
		double surplus = surplus(zone, horizon);
		for (Zone neighbor : shortages) {
			if (next >= taxis.size()) return;
			double supply = 0; // from all zones around this neighbor
			for (int id : neighbor.getNeighboringZones()) {
				Zone source = ContextCreator.getZoneContext().get(id);
				if (source.hasEnoughTaxi(horizon)) supply += surplus(source, horizon);
			}
			double expected = supply <= 0 ? 0 : RELOCATION_FACTOR * Math.min(1.0, supply / totalDemand)
					* neighbor.getVehicleDeficiency() * surplus / supply;
			int count = (int) expected;
			if (zone.getRandomRelocate().nextDouble() < expected - count) count++;
			for (; count > 0 && next < taxis.size(); count--) {
				zone.relocateTaxi(taxis.get(next++), neighbor);
			}
		}
	}

	private static double surplus(Zone zone, int horizon) {
		return zone.getVehicleSurplus() - horizon * zone.getFutureDemand();
	}

	/** How many zone refreshes to look ahead. */
	private static int horizon() {
		return GlobalVariables.PROACTIVE_RELOCATION ? GlobalVariables.SIMULATION_RH_MAX_CRUISING_TIME
				/ GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL : 0;
	}
}
