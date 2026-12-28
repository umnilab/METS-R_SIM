package mets_r;

import static mets_r.ContextCreator.*;
import static mets_r.GlobalVariables.*;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

import mets_r.facility.ChargingStation;
import mets_r.facility.LaneAccessControl;
import mets_r.facility.Road;
import mets_r.facility.Signal;
import mets_r.facility.SignalContext;
import mets_r.facility.Zone;

/**
 * One deterministic sequence of simulation phases. The clock is logical, so
 * restoring tick N resumes at N+1 with the original phase of every interval.
 * The parallel scheduler retains its barriers between road movement phases.
 */
final class TickSchedule {
	private final int privateDemandInterval = Math.max(1, (int) (3600 / SIMULATION_STEP_SIZE));
	private final boolean privateDemand = travel_demand != null && travel_demand.hasAnyPrivateDemand();
	private List<Road> roads;
	private boolean roadsChanged;
	private final SerialBatch<Zone> zones;
	private final SerialBatch<ChargingStation> stations;

	// --- Schedule membership and demand restoration ---

	TickSchedule() {
		// getAllSteppableRoads includes connectors and sorts by ID. Cache the
		// result until the road or connector membership changes.
		roads = MULTI_THREADING ? List.of() : getRoadContext().getAllSteppableRoads();
		zones = new SerialBatch<>(MULTI_THREADING ? List.of() : getZoneContext().getAll());
		stations = new SerialBatch<>(MULTI_THREADING ? List.of() : getChargingStationContext().getAll());
	}

	void roadTopologyChanged() { roadsChanged = true; }
	void addZone(Zone zone) { zones.add(zone); }
	void removeZone(Zone zone) { zones.remove(zone); }
	void addStation(ChargingStation station) { stations.add(station); }
	void removeStation(ChargingStation station) { stations.remove(station); }

	// The snapshot contains vehicle queues but not the input stream position.
	void restoreDemand(int savedTick) {
		for (int hour = 0; hour <= savedTick / privateDemandInterval && travel_demand.hasAnyPrivateDemand(); hour++) {
			travel_demand.loadPrivateDemandChunk();
		}
	}

	// --- Tick execution ---
	// Tick zero initializes facilities before vehicles start moving.

	void execute(int tick) {
		if (roadsChanged) {
			// A batch of physical road edits can replace multiple connector
			// instances, even when the total number of roads does not change.
			roadsChanged = false;
			roads = getRoadContext().getAllSteppableRoads();
		}
		if (dataContext != null) dataContext.startTick();
		if (tick > 0) LaneAccessControl.updateAtTick(tick);
		if (due(tick, SIMULATION_SPEED_REFRESH_INTERVAL)) refreshFreeFlowSpeeds();
		if (due(tick, SIMULATION_NETWORK_REFRESH_INTERVAL)) refreshRoadNetwork();
		if (privateDemand && due(tick, privateDemandInterval)) {
			travel_demand.loadPrivateDemandChunk();
		}
		if (due(tick, SIMULATION_ZONE_REFRESH_INTERVAL)) {
			if (MULTI_THREADING) tscheduler.paraZoneStep();
			else zones.step(tick, Zone::stepPart1, Zone::stepPart2);
		}
		if (due(tick, SIMULATION_SIGNAL_REFRESH_INTERVAL)) {
			if (MULTI_THREADING) tscheduler.paraSignalStep();
			else if (SignalContext.USE_CALENDAR) getSignalContext().stepDueSignals();
			else for (Signal signal : getSignalContext().getAll()) signal.step();
		}
		if (due(tick, SIMULATION_CHARGING_STATION_REFRESH_INTERVAL)) {
			if (MULTI_THREADING) tscheduler.paraChargingStationStep();
			else stations.step(tick, ChargingStation::stepPart1, ChargingStation::stepPart2);
		}
		if (tick > 0) {
			if (MULTI_THREADING) {
				tscheduler.paraRoadStep();
				if (ENABLE_SCHEDULER_PROFILING && due(tick - 1, SIMULATION_PARTITION_REFRESH_INTERVAL)) {
					tscheduler.reportTime();
				}
			} else {
				stepRoads();
			}
		}
		if ((ENABLE_AGGREGATE_WRITE || ENABLE_METRICS_DISPLAY) && due(tick, METRICS_DISPLAY_INTERVAL)) {
			metricsReporter.report();
		}
		if (dataContext != null) dataContext.stopTick();
	}

	private static boolean due(int tick, int interval) {
		return tick % Math.max(1, interval) == 0;
	}

	private void stepRoads() {
		for (Road road : roads) road.stepPart1();
		for (Road road : roads) road.stepPart2();
		getVehicleContext().executeGlobalTransfers();
		if (ENABLE_INTERSECTION_SWEPT_COLLISION_CHECK) getRoadContext().stepIntersections();
	}

	// --- Serial facility updates ---

	/** Membership changes at tick boundaries. Added agents run after the original two passes. */
	static final class SerialBatch<T> {
		private record Addition<T>(int firstTick, T agent) {}
		private final List<T> initial;
		private final List<Addition<T>> added = new ArrayList<>();

		SerialBatch(Collection<T> initial) {
			this.initial = new ArrayList<>(initial);
		}

		void add(T agent) {
			added.add(new Addition<>(getNextTick(), agent));
		}

		void remove(T agent) {
			initial.remove(agent);
			added.removeIf(addition -> addition.agent() == agent);
		}

		void step(int tick, Consumer<T> first, Consumer<T> second) {
			initial.forEach(first);
			initial.forEach(second);
			for (var addition : added) {
				if (tick < addition.firstTick()) continue;
				first.accept(addition.agent());
				second.accept(addition.agent());
			}
		}
	}
}
