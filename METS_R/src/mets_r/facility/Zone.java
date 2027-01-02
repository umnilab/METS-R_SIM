package mets_r.facility;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Queue;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.locationtech.jts.geom.Coordinate;

import mets_r.ContextCreator;
import mets_r.data.output.AggregatedLogger;
import mets_r.data.output.AggregatedLogger.RequestStatus;
import mets_r.GlobalVariables;
import mets_r.behavior.Behaviors;
import mets_r.communication.SimulationEventJournal;
import mets_r.mobility.ElectricBus;
import mets_r.mobility.ElectricTaxi;
import mets_r.mobility.ElectricVehicle;
import mets_r.mobility.PassengerQueue;
import mets_r.mobility.Request;
import mets_r.mobility.Vehicle;
import mets_r.routing.RouteContext;

/**
 * A demand zone or bus stop that generates trips and tracks waiting passengers and vehicle supply.
 * Shared taxi requests are grouped by destination for dispatch.
 */
public class Zone {
	// --- Constants ---

	public static final int ZONE = 0;
	public static final int HUB = 1;

	// --- Private fields ---

	private int zoneType; // 0 for normal zone, 1 for hub
	private int capacity; // total parking spaces; -1 means unlimited
	private int cachedCapacity; // snapshot for deterministic parallel reads
	private int nRequestForTaxi; // number of requests for Taxi
	private int nRequestForBus; // number of requests for Bus
	private AtomicInteger parkingVehicleStock; // number of parking vehicles at this zone

	private int publicTripTimeIndex = -1;
	private int privateTripTimeIndex = 0;

	// Current and pending hourly mode choices
	private int modeSplitCacheHour = -1;
	private long modeSplitAccessEpoch = Long.MIN_VALUE;
	private Map<Integer, ModeSplitChoice> modeSplitCache;
	private int pendingModeSplitCacheHour = -1;
	private Map<Integer, ModeSplitChoice> pendingModeSplitCache;
	private ModeSplitRouteCostCache activeModeSplitRouteCostCache;

	// Supply and demand for repositioning
	private int lastDemandUpdateHour = -1; // the last time for updating the demand generation rate
	private double futureDemand; // demand in the near future
	private AtomicInteger futureSupply; // supply in the near future
	private double vehicleSurplus;
	private double vehicleDeficiency;

	// Cross-thread transfers waiting for the zone to drain them.
	private ConcurrentLinkedQueue<Request> toAddRequestForTaxi; // demand from integrated services
	private ConcurrentLinkedQueue<Request> toAddRequestForBus; // demand from integrated services

	// --- Protected fields ---

	protected int ID;
	protected Coordinate coord;

	// Independent random streams for demand, mode choice, sharing and relocation
	protected Random rand;
	protected Random rand_demand_only;
	protected Random rand_diffusion_only;
	protected Random rand_mode_only;
	protected Random rand_share_only;
	protected Random rand_relocate_only;

	protected Queue<Request> requestInQueueForTaxi; // Nonsharable passenger queue for taxis
	protected Map<Integer, Queue<Request>> sharableRequestForTaxi; // Shareable passenger for taxis
	protected Queue<Request> requestInQueueForBus; // Passenger queue for bus

	protected List<Integer> neighboringZones; // Sorted neighboring Zone from the closest to the farthest
	protected Integer closestDepartureRoad; // Exit of the facility
	protected Integer closestArrivalRoad; // Entrance of the facility
	protected List<Integer> neighboringDepartureLinks; // Surrounding links for vehicle to choose within the origin zone
	protected List<Integer> neighboringArrivalLinks; // Surrounding links for vehicle to choose within the destination zone
	protected double distToDepartureRoad;
	protected double distToArrivalRoad;

	// --- Public fields ---

	// Bus routes available for mode choice
	public ConcurrentHashMap<Integer, List<Integer>> traversingBusRoutes;

	// Generated requests and private trips
	public int numberOfGeneratedTaxiRequest;
	public int numberOfGeneratedBusRequest;
	public int numberOfGeneratedPrivateEVTrip;
	public int numberOfGeneratedPrivateGVTrip;
	public int arrivedPrivateEVTrip;
	public int arrivedPrivateGVTrip;

	// Legacy "pickup" counters are updated when requests are matched/assigned.
	public int taxiPickupRequest;
	public int busPickupRequest;
	public int taxiPickupPassengers;
	public int busPickupPassengers;

	// Actual pickup counters are updated when passengers board a taxi or bus.
	public int taxiPickedUpRequest;
	public int busPickedUpRequest;
	public int taxiPickedUpPassengers;
	public int busPickedUpPassengers;

	// Completed service
	public int taxiServedRequest;
	public int busServedRequest;
	public int taxiServedPassengers;
	public int busServedPassengers;

	// Abandoned requests and passengers
	public int numberOfLeavedTaxiRequest;
	public int numberOfLeavedBusRequest;

	/** Sum of {@link Request#getNumPeople()} for taxi requests that abandoned queues (shareable + main). */
	public int numberOfLeavedTaxiPassengers;

	/** Sum of {@link Request#getNumPeople()} for bus requests that abandoned queues. */
	public int numberOfLeavedBusPassengers;

	public int numberOfRelocatedVehicles;

	// Waiting time by service outcome
	public int taxiServedPassWaitingTime;
	public int busServedPassWaitingTime;
	public int taxiLeavedPassWaitingTime;
	public int busLeavedPassWaitingTime;

	public int taxiParkingTime;
	public int taxiCruisingTime;

	// --- Construction and location ---

	public Zone(int ID, int capacity, int type) {
		rand = new Random(GlobalVariables.RandomGenerator.nextInt());
		rand_demand_only = new Random(rand.nextInt());
		rand_mode_only = new Random(rand.nextInt());
		rand_share_only = new Random(rand.nextInt());
		rand_diffusion_only = new Random(rand.nextInt());
		rand_relocate_only = new Random(rand.nextInt());
		this.ID = ID;
		// Unlimited parking must also support taxis added after initialization.
		this.capacity = capacity < 0 ? -1 : capacity;
		this.cachedCapacity = this.capacity;
		this.sharableRequestForTaxi = new TreeMap<Integer, Queue<Request>>();
		this.requestInQueueForBus = new PassengerQueue();
		this.requestInQueueForTaxi = new PassengerQueue();
		this.nRequestForBus = 0;
		this.nRequestForTaxi = 0;
		this.modeSplitCache = new HashMap<Integer, ModeSplitChoice>();
		this.zoneType = type;
		this.neighboringZones = new ArrayList<Integer>();
		this.closestArrivalRoad = null;
		this.closestDepartureRoad = null;
		this.distToArrivalRoad = Double.MAX_VALUE;
		this.distToDepartureRoad = Double.MAX_VALUE;
		this.neighboringDepartureLinks = new ArrayList<Integer>();
		this.neighboringArrivalLinks = new ArrayList<Integer>();
		this.toAddRequestForTaxi = new ConcurrentLinkedQueue<Request>();
		this.toAddRequestForBus = new ConcurrentLinkedQueue<Request>();
		this.parkingVehicleStock = new AtomicInteger(0); 
		this.futureDemand = 0.0;
		this.futureSupply = new AtomicInteger(0);
		this.vehicleSurplus = 0.0;
		this.vehicleDeficiency = 0.0;
		this.traversingBusRoutes = new ConcurrentHashMap<Integer, List<Integer>>();
	}

	public int getID() {
		return ID;
	}

	public int getZoneType() {
		return this.zoneType;
	}

	public Coordinate getCoord() {
		return this.coord;
	}

	public void setCoord(Coordinate coord) {
		this.coord = coord;
	}

	// --- Simulation tick ---
	// Part 1 admits transfers, serves requests and generates trips. Part 2 ages queues and updates supply.

	public void stepPart1() {
		try {
			stepPart1Unsafe();
		} catch (Throwable ex) {
			ContextCreator.logger.error("Zone.stepPart1 failed; zone=" + this.ID
					+ ", tick=" + ContextCreator.getCurrentTick(), ex);
			if (ex instanceof Error) throw (Error) ex;
			throw ex instanceof RuntimeException ? (RuntimeException) ex
					: new IllegalStateException(ex);
		}
	}

	private void stepPart1Unsafe() {
		// Guard against a stale scheduled action firing after this zone was removed
		// (e.g. after the meta zone is removed when real zones are added at runtime).
		if (ContextCreator.getZoneContext().get(this.getID()) == null) return;
		// Happens at time step t
		this.processToAddPassengers();
		// Built-in dispatching is bypassed when an external Control API owns it.
		if (!GlobalVariables.DISPATCHING_CONTROLLED_BY_CONTROL_APIS) {
			Behaviors.taxi.dispatch(this);
		}
		// Built-in repositioning is bypassed when an external Control API owns it.
		if (!GlobalVariables.REPOSITIONING_CONTROLLED_BY_CONTROL_APIS) {
			Behaviors.taxi.relocate(this);
		}
		
		if (ContextCreator.getCurrentTick() == GlobalVariables.SIMULATION_STOP_TIME) return;
		// Handle private vehicle first
		if (ContextCreator.travel_demand.hasPrivateDemandAtTime(privateTripTimeIndex)) {
			this.generatePrivateEVTrip();
			this.generatePrivateGVTrip();
		}
		privateTripTimeIndex += 1;
		
		// Handle public vehicle requests
		this.generatePassenger();
	}

	public void stepPart2() {
		try {
			stepPart2Unsafe();
		} catch (Throwable ex) {
			ContextCreator.logger.error("Zone.stepPart2 failed; zone=" + this.ID
					+ ", tick=" + ContextCreator.getCurrentTick(), ex);
			if (ex instanceof Error) throw (Error) ex;
			throw ex instanceof RuntimeException ? (RuntimeException) ex
					: new IllegalStateException(ex);
		}
	}

	private void stepPart2Unsafe() {
		if (ContextCreator.getZoneContext().get(this.getID()) == null) return;
		if (ContextCreator.getCurrentTick() == GlobalVariables.SIMULATION_STOP_TIME) return;
		// Happens between t and t + 1
		this.passengerWaitTaxi();
		this.passengerWaitBus();
		this.taxiWaitPassenger();
		
		// Happens at time step t + 1 when other things are settled
		this.updateSupplyStates();
	}

	// --- Private vehicle trips ---

	protected void generatePrivateEVTrip() {
		// Loop over private trip demand
		for (Entry<Integer, Integer> oneTrip: ContextCreator.travel_demand.getPrivateEVTravelDemand(privateTripTimeIndex, ID).entrySet()) {
			ElectricVehicle v = ContextCreator.getVehicleContext().getPrivateEV(oneTrip.getKey());
			Zone destZone =  ContextCreator.getZoneContext().get(oneTrip.getValue());
			if (destZone == null) {
				ContextCreator.logger.warn("generatePrivateEVTrip: destination zone " + oneTrip.getValue() + " not found, skipping trip");
				continue;
			}
			if(v != null) { // If vehicle exists
				if (v.getState() == Vehicle.NONE_OF_THE_ABOVE) {
					// If vehicle is not on road
					int originRoad = this.sampleRoad(false);
					int destRoad =  destZone.sampleRoad(true);
					double tripDistance = this.getPrivateEVRouteDistance(originRoad, destRoad);
					if (!Double.isFinite(tripDistance)) {
						ContextCreator.logger.warn("generatePrivateEVTrip: no route from road "
								+ originRoad + " to " + destRoad + ", skipping trip");
						continue;
					}
					v.initializePlan(this.getID(), originRoad, (int) ContextCreator.getCurrentTick());
					v.addPlan(oneTrip.getValue(), destRoad, (int) ContextCreator.getNextTick());
					v.setNextPlan();
					v.setState(Vehicle.PRIVATE_TRIP);
					if (v.hasEnoughBattery(tripDistance) || !v.goCharging()) {
						v.departure();
					}
					this.numberOfGeneratedPrivateEVTrip += 1;
				}
				else { // If vehicle is on road
					ContextCreator.logger.warn("The private EV: " + oneTrip.getKey() + " is not available at time index "+ privateTripTimeIndex +" , added destination to its to-be-visited queue");
					int destRoad =  destZone.sampleRoad(true);
					v.addPlan(oneTrip.getValue(), destRoad , (int) ContextCreator.getNextTick());
					this.numberOfGeneratedPrivateEVTrip += 1;
				}
			}
			else { // If vehicle does not exists
				// Create vehicle
				v = new ElectricVehicle(Vehicle.EV, Vehicle.NONE_OF_THE_ABOVE);
				// Update its state via configuration
				ArrayList<Double> vehConfig = ContextCreator.travel_demand.getPrivateEVProfile(oneTrip.getKey());
				if(vehConfig!= null) {
					v.setBatteryCapacity(vehConfig.get(0));
					v.setBatteryLevel(vehConfig.get(1));
					v.setLowerBatteryRechargeLevel(vehConfig.get(2));
					v.setHigherBatteryRechargeLevel(vehConfig.get(3));
				}
				
				// Assign trips
				int originRoad = this.sampleRoad(false);
				int destRoad =  destZone.sampleRoad(true);
				double tripDistance = this.getPrivateEVRouteDistance(originRoad, destRoad);
				if (!Double.isFinite(tripDistance)) {
					ContextCreator.logger.warn("generatePrivateEVTrip: no route from road "
							+ originRoad + " to " + destRoad + ", skipping trip");
					continue;
				}
				v.initializePlan(this.getID(), originRoad, (int) ContextCreator.getCurrentTick());
				v.addPlan(oneTrip.getValue(), destRoad, (int) ContextCreator.getNextTick());
				v.setNextPlan();
				v.setState(Vehicle.PRIVATE_TRIP);
				
				if (v.hasEnoughBattery(tripDistance) || !v.goCharging()) {
					v.departure();
				}
				
				this.numberOfGeneratedPrivateEVTrip += 1;
				ContextCreator.getVehicleContext().registerPrivateEV(oneTrip.getKey(), v);
			}
		}
	}

	private double getPrivateEVRouteDistance(int originRoadID, int destinationRoadID) {
		Road originRoad = ContextCreator.getRoadContext().get(originRoadID);
		Road destinationRoad = ContextCreator.getRoadContext().get(destinationRoadID);
		if (originRoad == null || destinationRoad == null) {
			return Double.POSITIVE_INFINITY;
		}
		List<Road> path = RouteContext.shortestPathRoute(originRoad, destinationRoad, this.rand, LaneAccessControl.PRIVATE_EV);
		if (path == null || path.isEmpty()) {
			return Double.POSITIVE_INFINITY;
		}
		double distance = 0.0;
		for (Road road : path) {
			if (road != null) distance += road.getLength();
		}
		return Double.isFinite(distance) ? distance : Double.POSITIVE_INFINITY;
	}

	protected void generatePrivateGVTrip() {
		for (Entry<Integer, Integer> oneTrip: ContextCreator.travel_demand.getPrivateGVTravelDemand(privateTripTimeIndex, ID).entrySet()) {
			Vehicle v = ContextCreator.getVehicleContext().getPrivateGV(oneTrip.getKey());
			Zone destZone =  ContextCreator.getZoneContext().get(oneTrip.getValue());
			if (destZone == null) {
				ContextCreator.logger.warn("generatePrivateGVTrip: destination zone " + oneTrip.getValue() + " not found, skipping trip");
				continue;
			}
			if(v != null) { // If vehicle exists
				if (v.getState() == Vehicle.NONE_OF_THE_ABOVE) {
					// If vehicle is not on road
					v.initializePlan(this.getID(), this.sampleRoad(false), (int) ContextCreator.getCurrentTick());
					v.addPlan(oneTrip.getValue(), destZone.sampleRoad(true), (int) ContextCreator.getNextTick());
					v.setNextPlan();
					v.setState(Vehicle.PRIVATE_TRIP);
					v.departure();
					this.numberOfGeneratedPrivateGVTrip += 1;
				}
				else { // If vehicle is on road
					ContextCreator.logger.warn("The private GV: " + oneTrip.getKey() + " is not available at time index "+ privateTripTimeIndex +" , added destination to its to-be-visited queue");
					v.addPlan(oneTrip.getValue(), destZone.sampleRoad(true), (int) ContextCreator.getNextTick());
					this.numberOfGeneratedPrivateGVTrip += 1;
				}
			}
			else { // If vehicle does not exists
				// Create vehicle
				v = new Vehicle(Vehicle.GV, Vehicle.NONE_OF_THE_ABOVE);
				// Assign trips
				v.initializePlan(this.getID(), this.sampleRoad(false), (int) ContextCreator.getCurrentTick());
				v.addPlan(oneTrip.getValue(), destZone.sampleRoad(true), (int) ContextCreator.getNextTick());
				v.setNextPlan();
				v.setState(Vehicle.PRIVATE_TRIP);
				v.departure();
				this.numberOfGeneratedPrivateGVTrip += 1;
				ContextCreator.getVehicleContext().registerPrivateGV(oneTrip.getKey(), v);
			}
		}
	}

	// --- Passenger generation and mode selection ---

	protected void generatePassenger() {
		this.publicTripTimeIndex = currentModeSplitHour();
		if (this.lastDemandUpdateHour != this.publicTripTimeIndex) {
			this.futureDemand = 0.0;
		}
		boolean updateFutureDemand = this.lastDemandUpdateHour != this.publicTripTimeIndex;
		this.refreshModeSplitCacheIfNeeded();
		for (Zone destZone : ContextCreator.getZoneContext().getAll()) {
			int destination = destZone.getID();
			double baseDemand = ContextCreator.travel_demand.getPublicTravelDemand(this.getID(), destination, this.publicTripTimeIndex);
			double passRate = baseDemand
					* (GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL
							/ (3600 / GlobalVariables.SIMULATION_STEP_SIZE));
		    
			if (passRate > 0) {
				passRate *= GlobalVariables.RH_DEMAND_FACTOR;
				int basePassengers = (int) passRate;
				int numToGenerate = basePassengers
						+ (rand_demand_only.nextDouble() < (passRate - basePassengers) ? 1 : 0);
				if (numToGenerate <= 0 && !updateFutureDemand) {
					continue;
				}
				double sharableRate = numToGenerate > 0 && GlobalVariables.RH_DEMAND_SHARABLE
						? ContextCreator.travel_demand.getSharableRate(
								this.getID(), destination, this.publicTripTimeIndex)
						: 0.0;

				ModeSplitChoice modeSplit = this.getModeSplitChoice(destZone, destination);
				if (modeSplit.hasBusChoice()) {
					for (int i = 0; i < numToGenerate; i++) {
						if (rand_mode_only.nextDouble() >= modeSplit.busShare
								|| !this.generateBusRequest(destZone, destination, modeSplit.busRouteID)) {
							this.generateTaxiRequest(destZone, destination, sharableRate);
						}
					}
					if (updateFutureDemand) {
						this.futureDemand += passRate * modeSplit.taxiShare;
					}
				} else {
					for (int i = 0; i < numToGenerate; i++) {
						this.generateTaxiRequest(destZone, destination, sharableRate);
					}
					if (updateFutureDemand) {
						this.futureDemand += passRate;
					}
				}
			}
		}
	}

	private void generateTaxiRequest(Zone destZone, int destination, double sharableRate) {
		boolean shared = Behaviors.passenger.sharesRide(sharableRate, rand_share_only);
		Request request = newTaxiRequest(destZone, 1, shared);
		this.numberOfGeneratedTaxiRequest++;
		if (!request.hasTaxiEndpoints()) {
			request.markNotServable(-1);
		} else if (shared) {
			request.setWillingToShare(true);
			this.addSharableTaxiPass(request, destination);
		} else {
			this.addTaxiPass(request);
		}
	}

	/** Shared demand and the zone Control API use the same pickup eligibility as individual riders. */
	public Request newTaxiRequest(Zone destination, int passengers, boolean shared) {
		int pickup = sampleTaxiPickup(shared);
		Integer dropoff = destination.sampleTripRoad(true);
		return new Request(getID(), destination.getID(), pickup, dropoff == null ? -1 : dropoff, passengers);
	}

	private int sampleTaxiPickup(boolean shared) {
		boolean diffuse = !shared && zoneType != Zone.HUB && GlobalVariables.DEMAND_DIFFUSION;
		List<Integer> candidates = getNeighboringLinks(false);
		Integer preferred = diffuse && !candidates.isEmpty()
				? candidates.get(rand_diffusion_only.nextInt(candidates.size())) : getClosestRoad(false);
		if (validPickup(preferred)) return preferred;
		// Cached zone links can include source-only roads. Only scan on a miss.
		List<Integer> eligible = new ArrayList<>();
		for (int id : candidates) {
			if (!validPickup(id)) continue;
			if (!diffuse) return id;
			eligible.add(id);
		}
		if (eligible.isEmpty()) return validPickup(getClosestRoad(false)) ? getClosestRoad(false) : -1;
		return eligible.get(rand_diffusion_only.nextInt(eligible.size()));
	}

	private boolean validPickup(Integer id) {
		Road road = id == null ? null : ContextCreator.getRoadContext().get(id);
		return road != null && road.canBeTaxiPickup();
	}

	private boolean generateBusRequest(Zone destZone, int destination, int routeID) {
		Integer originRoadID = this.getClosestRoad(false);
		Integer destRoadID = destZone.getClosestRoad(true);
		if (originRoadID == null || destRoadID == null) return false;

		Request newPass = new Request(this.ID, destination, originRoadID, destRoadID, 1);
		newPass.setBusRoute(routeID);
		this.addBusPass(newPass);
		this.numberOfGeneratedBusRequest += 1;
		return true;
	}

	// --- Hourly mode choices ---
	// Workers prepare choices separately so the scheduler can publish or discard the entire batch.

	public static int currentModeSplitHour() {
		if (GlobalVariables.HOUR_OF_DEMAND <= 0) return 0;
		return (ContextCreator.getCurrentTick() / GlobalVariables.SIMULATION_DEMAND_REFRESH_INTERVAL)
				% GlobalVariables.HOUR_OF_DEMAND;
	}

	private void refreshModeSplitCacheIfNeeded() {
		long epoch = LaneAccessControl.getEpoch();
		if (this.modeSplitCacheHour == this.publicTripTimeIndex && this.modeSplitAccessEpoch == epoch) return;
		this.modeSplitCache.clear();
		this.modeSplitCacheHour = this.publicTripTimeIndex;
		this.modeSplitAccessEpoch = epoch;
	}

	private ModeSplitChoice getModeSplitChoice(Zone destZone, int destination) {
		refreshModeSplitCacheIfNeeded();
		ModeSplitChoice cachedChoice = this.modeSplitCache.get(destination);
		if (cachedChoice != null) {
			return cachedChoice;
		}

		ModeSplitChoice choice = this.computeModeSplitChoice(destZone, destination);
		this.modeSplitCache.put(destination, choice);
		return choice;
	}

	private ModeSplitChoice computeModeSplitChoice(Zone destZone, int destination) {
		BusModeChoice busChoice = this.findBestBusModeChoice(destination);
		if (busChoice == null) {
			return ModeSplitChoice.taxiOnly();
		}

		TravelCost taxiCost = this.getTaxiTravelCost(destZone);
		if (taxiCost == null) {
			return ModeSplitChoice.taxiOnly();
		}

		double busShare = Behaviors.passenger.busShare(taxiCost.time, taxiCost.distance,
				busChoice.time, busChoice.distance);
		return new ModeSplitChoice(busChoice.routeID, busShare);
	}

	/**
	 * Compute this zone's hourly mode choices without publishing them. The scheduler
	 * runs this method on its existing partition workers, then publishes every zone
	 * together only if the routing weights stayed unchanged for the whole batch.
	 */
	public void prepareModeSplitCache(int hour, List<Zone> destinations,
			ModeSplitRouteCostCache routeCostCache) {
		this.discardPreparedModeSplitCache();
		if ((this.modeSplitCacheHour == hour && this.modeSplitAccessEpoch == LaneAccessControl.getEpoch())
				|| destinations == null || routeCostCache == null) return;

		HashMap<Integer, ModeSplitChoice> prepared = new HashMap<Integer, ModeSplitChoice>();
		this.activeModeSplitRouteCostCache = routeCostCache;
		try {
			for (Zone destZone : destinations) {
				if (destZone == null) continue;
				int destination = destZone.getID();
				double baseDemand = ContextCreator.travel_demand.getPublicTravelDemand(
						this.getID(), destination, hour);
				if (baseDemand > 0.0) {
					prepared.put(destination, this.computeModeSplitChoice(destZone, destination));
				}
			}
		} finally {
			this.activeModeSplitRouteCostCache = null;
		}
		this.pendingModeSplitCache = prepared;
		this.pendingModeSplitCacheHour = hour;
	}

	public void publishPreparedModeSplitCache(int hour) {
		if (this.pendingModeSplitCacheHour != hour || this.pendingModeSplitCache == null) return;
		this.modeSplitCache = this.pendingModeSplitCache;
		this.modeSplitCacheHour = hour;
		this.modeSplitAccessEpoch = LaneAccessControl.getEpoch();
		this.pendingModeSplitCache = null;
		this.pendingModeSplitCacheHour = -1;
	}

	public void discardPreparedModeSplitCache() {
		this.pendingModeSplitCache = null;
		this.pendingModeSplitCacheHour = -1;
		this.activeModeSplitRouteCostCache = null;
	}

	public void invalidateModeSplitCache() {
		this.modeSplitCacheHour = -1;
		if (this.modeSplitCache != null) {
			this.modeSplitCache.clear();
		}
	}

	// --- Bus and taxi travel costs ---

	private BusModeChoice findBestBusModeChoice(int destination) {
		if (ContextCreator.bus_schedule == null) return null;
		List<Integer> routeIDs = this.traversingBusRoutes.get(destination);
		if (routeIDs == null || routeIDs.isEmpty()) return null;

		BusModeChoice bestChoice = null;
		for (int routeID : routeIDs) {
			List<Integer> stops = ContextCreator.bus_schedule.getStopZones(routeID);
			if (stops == null || stops.size() < 2) continue;

			for (int originIndex = 0; originIndex < stops.size(); originIndex++) {
				if (!stops.get(originIndex).equals(this.ID)) continue;
				for (int destIndex = originIndex + 1; destIndex < stops.size(); destIndex++) {
					if (!stops.get(destIndex).equals(destination)) continue;

					TravelCost busCost = this.getBusTravelCost(routeID, originIndex, destIndex);
					if (busCost == null) continue;
					if (bestChoice == null || busCost.time < bestChoice.time) {
						bestChoice = new BusModeChoice(routeID, busCost.time, busCost.distance);
					}
				}
			}
		}
		return bestChoice;
	}

	private TravelCost getBusTravelCost(int routeID, int originStopIndex, int destStopIndex) {
		double busTime = 0;
		double busDistance = 0;
		for (int stopIndex = originStopIndex; stopIndex < destStopIndex; stopIndex++) {
			Road fromRoad = ContextCreator.bus_schedule.getStopRoad(routeID, stopIndex);
			Road toRoad = ContextCreator.bus_schedule.getStopRoad(routeID, stopIndex + 1);
			TravelCost segmentCost = this.getRouteTravelCost(fromRoad, toRoad, LaneAccessControl.BUS);
			if (segmentCost == null) return null;
			busTime += segmentCost.time;
			busDistance += segmentCost.distance;
		}
		return new TravelCost(busTime, busDistance);
	}

	private TravelCost getTaxiTravelCost(Zone destZone) {
		Integer originRoadID = this.getClosestRoad(false);
		Integer destRoadID = destZone.getClosestRoad(true);
		if (originRoadID == null || destRoadID == null) return null;

		Road originRoad = ContextCreator.getRoadContext().get(originRoadID);
		Road destRoad = ContextCreator.getRoadContext().get(destRoadID);
		return this.getRouteTravelCost(originRoad, destRoad, LaneAccessControl.TAXI);
	}

	private TravelCost getRouteTravelCost(Road originRoad, Road destRoad, int category) {
		if (originRoad == null || destRoad == null) return null;
		ModeSplitRouteCostCache routeCostCache = this.activeModeSplitRouteCostCache;
		if (routeCostCache != null) {
			return routeCostCache.get(originRoad, destRoad, category);
		}
		return computeRouteTravelCost(originRoad, destRoad, this.rand, category);
	}

	private static TravelCost computeRouteTravelCost(Road originRoad, Road destRoad,
			Random routeRandom, int category) {
		List<Road> path;
		try {
			path = RouteContext.shortestPathRoute(originRoad, destRoad, routeRandom, category);
		} catch (RuntimeException ex) {
			return null;
		}
		if (path == null) return null;

		return computeTravelCost(path);
	}

	private static TravelCost computeTravelCost(List<Road> path) {
		if (path == null) return null;
		double time = 0.0;
		double distance = 0.0;
		for (Road road : path) {
			if (road == null) continue;
			time += road.getTravelTime();
			distance += road.getLength();
		}
		if (Double.isNaN(time) || Double.isInfinite(time)
				|| Double.isNaN(distance) || Double.isInfinite(distance)) {
			return null;
		}
		return new TravelCost(time, distance);
	}

	/** Deduplicates identical road-pair searches within one hourly precompute. */
	public static final class ModeSplitRouteCostCache {
		private final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, FutureTask<TravelCost>>> categoryCosts =
				new ConcurrentHashMap<>();

		private TravelCost get(final Road originRoad, final Road destRoad, final int category) {
			ConcurrentHashMap<Long, FutureTask<TravelCost>> costs = categoryCosts.computeIfAbsent(category, ignored -> new ConcurrentHashMap<>());
			long key = (((long) originRoad.getID()) << 32)
					+ Integer.toUnsignedLong(destRoad.getID());
			FutureTask<TravelCost> newTask = new FutureTask<TravelCost>(
					() -> computeRouteTravelCost(originRoad, destRoad, null, category));
			FutureTask<TravelCost> task = costs.putIfAbsent(key, newTask);
			if (task == null) {
				task = newTask;
				task.run();
			}
			try {
				return task.get();
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new RuntimeException(ex);
			} catch (ExecutionException ex) {
				Throwable cause = ex.getCause();
				if (cause instanceof RuntimeException) throw (RuntimeException) cause;
				if (cause instanceof Error) throw (Error) cause;
				throw new RuntimeException(cause);
			}
		}

		public void clear() {
			this.categoryCosts.clear();
		}
	}

	private static double clamp01(double value) {
		return Math.max(0.0, Math.min(1.0, value));
	}

	private static class TravelCost {
		final double time;
		final double distance;

		TravelCost(double time, double distance) {
			this.time = time;
			this.distance = distance;
		}
	}

	private static class BusModeChoice extends TravelCost {
		final int routeID;

		BusModeChoice(int routeID, double time, double distance) {
			super(time, distance);
			this.routeID = routeID;
		}
	}

	private static class ModeSplitChoice {
		final int busRouteID;
		final double busShare;
		final double taxiShare;

		ModeSplitChoice(int busRouteID, double busShare) {
			this.busRouteID = busRouteID;
			this.busShare = clamp01(busShare);
			this.taxiShare = 1.0 - this.busShare;
		}

		static ModeSplitChoice taxiOnly() {
			return new ModeSplitChoice(-1, 0.0);
		}

		boolean hasBusChoice() {
			return this.busRouteID >= 0 && this.busShare > 0.0;
		}
	}

	// --- Incoming transfers and waiting queues ---
	// Incoming requests remain visible to control queries until the next drain.

	public void insertTaxiPass(Request new_pass) {
		this.toAddRequestForTaxi.add(new_pass);
		registerPendingTaxiRequest(new_pass, "toAdd");
	}

	public void insertBusPass(Request new_pass) {
		this.toAddRequestForBus.add(new_pass);
	}

	protected void processToAddPassengers() {
		for (Request q : Inbox.drain(this.toAddRequestForTaxi, Request::getID)) {
			this.addTaxiPass(q);
		}
		for (Request q : Inbox.drain(this.toAddRequestForBus, Request::getID)) {
			this.addBusPass(q);
		}
	}

	protected void addTaxiPass(Request request) {
		enqueueTaxiRequest(request, requestInQueueForTaxi, "queue");
	}

	protected void addSharableTaxiPass(Request request, int destination) {
		enqueueTaxiRequest(request, getOrCreateSharableTaxiQueue(destination), "sharable");
	}

	public Queue<Request> getOrCreateSharableTaxiQueue(int destination) {
		return sharableRequestForTaxi.computeIfAbsent(destination, ignored -> new PassengerQueue());
	}

	private void enqueueTaxiRequest(Request request, Queue<Request> queue, String kind) {
		nRequestForTaxi++;
		if (!request.hasExplicitMaxWaitingTime()) {
			request.setGeneratedMaxWaitingTime(Behaviors.passenger.maxTaxiWait(currentModeSplitHour()));
		}
		queue.add(request);
		registerPendingTaxiRequest(request, kind);
	}

	protected void addBusPass(Request new_pass) {
		this.nRequestForBus += 1;
		if (!new_pass.hasExplicitMaxWaitingTime()) {
			new_pass.setGeneratedMaxWaitingTime(Behaviors.passenger.maxBusWait());
		}
		this.requestInQueueForBus.add(new_pass);
	}

	private void registerPendingTaxiRequest(Request request, String queueKind) {
		if (ContextCreator.vehicleContext != null) {
			ContextCreator.vehicleContext.registerPendingTaxiRequest(request, this.ID, queueKind);
		}
	}

	private void unregisterPendingTaxiRequest(Request request) {
		if (request != null && ContextCreator.vehicleContext != null) {
			ContextCreator.vehicleContext.unregisterPendingTaxiRequest(request.getID());
		}
	}

	public int getTaxiRequestNum() {
		return nRequestForTaxi;
	}

	public int getBusRequestNum() {
		return nRequestForBus;
	}

	public Queue<Request> getTaxiRequestQueue() { return this.requestInQueueForTaxi; }
	public Queue<Request> getBusRequestQueue() { return this.requestInQueueForBus; }
	public Map<Integer, Queue<Request>> getSharableRequestForTaxi() { return this.sharableRequestForTaxi; }

	// Requests inserted via insertTaxiPass/insertBusPass that haven't been
	// drained by processToAddPassengers yet. Exposed so the Control API can
	// look up / cancel requests in the same tick they were inserted.
	public Queue<Request> getToAddTaxiRequestQueue() { return this.toAddRequestForTaxi; }
	public Queue<Request> getToAddBusRequestQueue() { return this.toAddRequestForBus; }

	// --- Taxi dispatch, relocation and bus boarding ---

	/** Match requests, already taken off this zone's queues, to one of its available taxis. */
	public boolean assignTaxi(ElectricTaxi taxi, List<Request> requests) {
		var vehicles = ContextCreator.getVehicleContext();
		List<Request> accepted = new ArrayList<>(requests.size());
		for (Request request : requests) {
			vehicles.unregisterPendingTaxiRequest(request.getID());
			this.nRequestForTaxi--;
			if (!taxi.canServe(request, accepted.isEmpty())) {
				request.markNotServable(taxi.getID());
				continue;
			}
			accepted.add(request);
			request.matchedTime = ContextCreator.getCurrentTick();
			SimulationEventJournal.record("match", taxi.getID(), request, this.ID);
			this.taxiPickupRequest += 1;
			this.taxiPickupPassengers += request.getNumPeople();
			this.taxiServedPassWaitingTime += request.getCurrentWaitingTime();
		}
		if (accepted.isEmpty()) return false;
		vehicles.removeAvailableTaxi(taxi, this.ID);
		if (taxi.getState() == Vehicle.PARKING) {
			taxi.releaseParkingSpot(this);
		} else if (taxi.getState() != Vehicle.CRUISING_TRIP && taxi.getState() != Vehicle.NONE_OF_THE_ABOVE) {
			ContextCreator.logger.error("Something went wrong, the vehicle is not cruising or parking but still in the zone!");
		}
		Zone destination = ContextCreator.getZoneContext().get(accepted.get(0).getDestZone());
		if (destination != null) destination.addFutureSupply();
		taxi.servePassenger(accepted);
		return true;
	}

	/** Send one of this zone's available taxis to another zone. */
	public void relocateTaxi(ElectricTaxi taxi, Zone target) {
		this.numberOfRelocatedVehicles += 1;
		if (taxi.getState() == Vehicle.PARKING) taxi.releaseParkingSpot(this);
		ContextCreator.vehicleContext.removeAvailableTaxi(taxi, this.ID);
		taxi.relocation(target.getID(), target.sampleRoad(true));
		target.addFutureSupply();
	}

	public int servePassengerByBus(ElectricBus b) {
		int maxPassNum = b.remainingCapacity();
		ArrayList<Request> passToServe = new ArrayList<Request>();
		int numPeople = 0;
		
		for (Request p : this.requestInQueueForBus) { // If there are passengers
			if (p.getBusRoute() >= 0 && p.getBusRoute() != b.getRouteID()) {
				continue;
			}
			if (!b.servable(p)) {
				continue;
			}
			if (numPeople + p.getNumPeople() > maxPassNum) {
				break;
			}
			passToServe.add(p);
			numPeople = numPeople + p.getNumPeople();
			p.matchedTime = ContextCreator.getCurrentTick();
			b.pickUpPassenger(p);
			this.busServedPassWaitingTime += p.getCurrentWaitingTime();
			this.busPickupRequest += 1;
			this.busPickupPassengers += p.getNumPeople();
		}
		this.nRequestForBus -= passToServe.size();
		this.requestInQueueForBus.removeAll(passToServe);
		return 0;
	}

	// --- Waiting times and abandonment ---

	protected void passengerWaitTaxi() {
		for (Queue<Request> queue : this.sharableRequestForTaxi.values()) this.ageRequests(queue, this::abandonTaxi);
		this.ageRequests(this.requestInQueueForTaxi, this::abandonTaxi);
	}

	protected void passengerWaitBus() {
		this.ageRequests(this.requestInQueueForBus, gone -> {
			AggregatedLogger.recordRequest(gone, -1, Vehicle.EBUS, RequestStatus.LEFT);
			busLeavedPassWaitingTime += gone.getCurrentWaitingTime();
			this.numberOfLeavedBusRequest += 1;
			nRequestForBus -= 1;
			numberOfLeavedBusPassengers += gone.getNumPeople();
		});
	}

	private void ageRequests(Queue<Request> queue, Consumer<Request> onLeave) {
		if (queue instanceof PassengerQueue passengers) {
			passengers.advance(GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL, onLeave);
			return;
		}
		// Extensions can supply ordinary queues through the mutable destination map.
		for (var it = queue.iterator(); it.hasNext();) {
			Request request = it.next();
			request.waitNextTime(GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL);
			if (request.check()) {
				it.remove();
				onLeave.accept(request);
			}
		}
	}

	private void abandonTaxi(Request gone) {
		AggregatedLogger.recordRequest(gone, -1, Vehicle.ETAXI, RequestStatus.LEFT);
		unregisterPendingTaxiRequest(gone);
		SimulationEventJournal.record("cancellation", -1, gone, this.ID);
		taxiLeavedPassWaitingTime += gone.getCurrentWaitingTime();
		numberOfLeavedTaxiRequest += 1;
		nRequestForTaxi -= 1;
		numberOfLeavedTaxiPassengers += gone.getNumPeople();
	}

	protected void taxiWaitPassenger() {
		this.taxiParkingTime += this.parkingVehicleStock.get() * GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL;
	}

	// --- Vehicle supply and future demand ---

	protected void updateSupplyStates() {
		this.vehicleSurplus = this.getVehicleStock() - this.nRequestForTaxi + 0.8 * this.futureSupply.get();
		this.vehicleSurplus = this.vehicleSurplus>0?this.vehicleSurplus:0;
		this.vehicleDeficiency = this.nRequestForTaxi - this.getVehicleStock();
		this.vehicleDeficiency = this.vehicleDeficiency>0?this.vehicleDeficiency:0;

		ContextCreator.logger.debug("current buss pass is" + this.numberOfGeneratedBusRequest);
		ContextCreator.logger.debug("current taxi pass is" + this.numberOfGeneratedTaxiRequest);

		if (this.lastDemandUpdateHour != this.publicTripTimeIndex) {
			this.lastDemandUpdateHour = this.publicTripTimeIndex;
		}

		this.cachedCapacity = this.getRemainingParkingCapacity();
	}

	public double getVehicleSurplus() {
		return this.vehicleSurplus;
	}

	public double getVehicleDeficiency() {
		return this.vehicleDeficiency;
	}

	public boolean hasEnoughTaxi(double H) { // H represents future steps (horizon) to consider
		return (this.vehicleSurplus - H * this.futureDemand) > 0 && this.vehicleDeficiency < 0.0001;
	}

	public void addFutureSupply() {
		this.futureSupply.addAndGet(1);
	}

	public void removeFutureSupply() {
		this.futureSupply.addAndGet(-1);
	}

	public double getFutureDemand() {
		return this.futureDemand;
	}

	public int getFutureSupply() {
		return this.futureSupply.get();
	}

	// --- Parking stock and capacity ---

	public void addParkingVehicleStock(int vehicle_num) {
		this.parkingVehicleStock.addAndGet(vehicle_num);
	}

	/** Reserve against live occupancy, including other reservations in this tick. */
	public boolean tryAddParkingVehicle() {
		while (true) {
			int parked = this.parkingVehicleStock.get();
			if (this.capacity != -1 && parked >= this.capacity) return false;
			if (this.parkingVehicleStock.compareAndSet(parked, parked + 1)) return true;
		}
	}

	public void removeOneParkingVehicle() {
		while (true) {
			int parked = this.parkingVehicleStock.get();
			if (parked <= 0) {
				ContextCreator.logger.error(this.ID + " out of stock, vehicle_num: " + parked);
				return;
			}
			if (this.parkingVehicleStock.compareAndSet(parked, parked - 1)) return;
		}
	}

	public int getVehicleStock() {
		return this.parkingVehicleStock.get();
	}

	/** Remaining spaces at the last supply refresh; -1 means unlimited. */
	public int getCapacity() {
		return this.cachedCapacity;
	}

	/** Live remaining spaces for parking admission and API responses. */
	public int getRemainingParkingCapacity() {
		return this.capacity == -1 ? -1 : Math.max(0, this.capacity - this.parkingVehicleStock.get());
	}

	public boolean hasParkingSpace() {
		return this.capacity == -1 || this.parkingVehicleStock.get() < this.capacity;
	}

	public int getParkingVehicleStock() { return this.parkingVehicleStock.get(); }

	public void setParkingVehicleStock(int v) {
		this.parkingVehicleStock.set(Math.max(0, v));
		this.cachedCapacity = this.getRemainingParkingCapacity();
	}

	// --- Trip endpoints and neighboring roads ---

	public int sampleRoad(boolean goDest) {
		Integer road = sampleTripRoad(goDest);
		if (road != null) return road;
		throw new IllegalStateException("Zone " + this.ID
				+ " has no eligible " + (goDest ? "destination" : "origin") + " road");
	}

	private Integer sampleTripRoad(boolean goDest) {
		Integer sampledRoad;
		if(this.zoneType == Zone.HUB || !GlobalVariables.DEMAND_DIFFUSION){
			sampledRoad = this.getClosestRoad(goDest);
		}else {
			int candidateCount = this.getNeighboringLinkSize(goDest);
			sampledRoad = candidateCount == 0 ? null
					: this.getNeighboringLink(rand_diffusion_only.nextInt(candidateCount), goDest);
		}
		if (isTripEndpoint(sampledRoad, goDest)) {
			return sampledRoad;
		}
		// A cache produced under older road-eligibility rules may still contain an
		// invalid entry. Keep the fallback deterministic and directional.
		for (Integer roadID : this.getNeighboringLinks(goDest)) {
			if (isTripEndpoint(roadID, goDest)) return roadID;
		}
		return null;
	}

	private boolean isTripEndpoint(Integer roadID, boolean goDest) {
		Road road = roadID == null ? null : ContextCreator.getRoadContext().get(roadID);
		return road != null && (goDest ? road.canBeTripDestination() : road.canBeTripOrigin());
	}

	public void addNeighboringZone(int z) {
		if(!this.neighboringZones.contains(z)) {
			this.neighboringZones.add(z);
		}
	}

	public void setClosestRoad(int r, boolean goDest) {
		if(goDest) this.closestArrivalRoad = r;
		else this.closestDepartureRoad = r;
	}

	public Integer getClosestRoad(boolean goDest) {
		if(goDest) return this.closestArrivalRoad;
		return this.closestDepartureRoad;
	}

	public double getDistToRoad(boolean goDest) {
		if (goDest) return distToArrivalRoad;
		else return distToDepartureRoad;
	}

	public void setDistToRoad(double distToRoad, boolean goDest) {
		if (goDest) this.distToArrivalRoad = distToRoad; 
		else this.distToDepartureRoad = distToRoad;
	}

	public void addNeighboringLink(int r, boolean goDest) {
		if(goDest) {
			if(!this.neighboringArrivalLinks.contains(r)) {
				this.neighboringArrivalLinks.add(r);
			}
		}
		else {
			if(!this.neighboringDepartureLinks.contains(r)) {
				this.neighboringDepartureLinks.add(r);
			}
		}
	}

	public int getNeighboringLinkSize(boolean goDest) {
		if(goDest) {
			return this.neighboringArrivalLinks.size();
		}
		else {
			return this.neighboringDepartureLinks.size();
		}
	}

	public List<Integer> getNeighboringLinks(boolean goDest){
		if(goDest){
			return this.neighboringArrivalLinks;
		}
		else{
			return this.neighboringDepartureLinks;
		}
	}

	public Integer getNeighboringLink(int index, boolean goDest) {
		if(goDest) {
			return this.neighboringArrivalLinks.get(index);
		}
		else {
			return this.neighboringDepartureLinks.get(index);
		}
	}

	public List<Integer> getNeighboringZones(){
		return this.neighboringZones;
	}

	public int getNeighboringZoneSize() {
		return this.neighboringZones.size();
	}

	// --- Runtime reset and snapshot state ---

	public void clearRuntimeState() {
		for (Request request : this.requestInQueueForTaxi) unregisterPendingTaxiRequest(request);
		for (Queue<Request> requests : this.sharableRequestForTaxi.values()) {
			for (Request request : requests) unregisterPendingTaxiRequest(request);
			requests.clear();
		}
		for (Request request : this.toAddRequestForTaxi) unregisterPendingTaxiRequest(request);
		this.nRequestForTaxi = 0;
		this.nRequestForBus = 0;
		this.setParkingVehicleStock(0);
		this.publicTripTimeIndex = -1;
		this.privateTripTimeIndex = 0;
		this.invalidateModeSplitCache();
		this.lastDemandUpdateHour = -1;
		this.futureDemand = 0.0;
		this.futureSupply.set(0);
		this.vehicleSurplus = 0.0;
		this.vehicleDeficiency = 0.0;
		this.numberOfGeneratedTaxiRequest = 0;
		this.numberOfGeneratedBusRequest = 0;
		this.numberOfGeneratedPrivateEVTrip = 0;
		this.numberOfGeneratedPrivateGVTrip = 0;
		this.arrivedPrivateEVTrip = 0;
		this.arrivedPrivateGVTrip = 0;
		this.taxiPickupRequest = 0;
		this.busPickupRequest = 0;
		this.taxiPickupPassengers = 0;
		this.busPickupPassengers = 0;
		this.taxiPickedUpRequest = 0;
		this.busPickedUpRequest = 0;
		this.taxiPickedUpPassengers = 0;
		this.busPickedUpPassengers = 0;
		this.taxiServedRequest = 0;
		this.busServedRequest = 0;
		this.taxiServedPassengers = 0;
		this.busServedPassengers = 0;
		this.numberOfLeavedTaxiRequest = 0;
		this.numberOfLeavedBusRequest = 0;
		this.numberOfLeavedTaxiPassengers = 0;
		this.numberOfLeavedBusPassengers = 0;
		this.numberOfRelocatedVehicles = 0;
		this.taxiServedPassWaitingTime = 0;
		this.busServedPassWaitingTime = 0;
		this.taxiLeavedPassWaitingTime = 0;
		this.busLeavedPassWaitingTime = 0;
		this.taxiParkingTime = 0;
		this.taxiCruisingTime = 0;
		this.requestInQueueForTaxi.clear();
		this.requestInQueueForBus.clear();
		this.sharableRequestForTaxi.clear();
		this.toAddRequestForTaxi.clear();
		this.toAddRequestForBus.clear();
	}

	public Random getRandom() { return this.rand; }
	public Random getRandomDemand() { return this.rand_demand_only; }
	public Random getRandomDiffusion() { return this.rand_diffusion_only; }
	public Random getRandomMode() { return this.rand_mode_only; }
	public Random getRandomShare() { return this.rand_share_only; }
	public Random getRandomRelocate() { return this.rand_relocate_only; }

	public void setRandom(Random r) { this.rand = r; }
	public void setRandomDemand(Random r) { this.rand_demand_only = r; }
	public void setRandomDiffusion(Random r) { this.rand_diffusion_only = r; }
	public void setRandomMode(Random r) { this.rand_mode_only = r; }
	public void setRandomShare(Random r) { this.rand_share_only = r; }
	public void setRandomRelocate(Random r) { this.rand_relocate_only = r; }

	public int getPublicTripTimeIndex() { return this.publicTripTimeIndex; }
	public int getPrivateTripTimeIndex() { return this.privateTripTimeIndex; }
	public int getLastDemandUpdateHour() { return this.lastDemandUpdateHour; }

	public void setPublicTripTimeIndex(int v) {
		this.publicTripTimeIndex = v;
		this.invalidateModeSplitCache();
	}

	public void setPrivateTripTimeIndex(int v) { this.privateTripTimeIndex = v; }
	public void setLastDemandUpdateHour(int v) { this.lastDemandUpdateHour = v; }

	public void setFutureDemand(double v) { this.futureDemand = v; }
	public void setFutureSupply(int v) { this.futureSupply.set(v); }
	public void setVehicleSurplus(double v) { this.vehicleSurplus = v; }
	public void setVehicleDeficiency(double v) { this.vehicleDeficiency = v; }
	public void setNRequestForTaxi(int v) { this.nRequestForTaxi = v; }
	public void setNRequestForBus(int v) { this.nRequestForBus = v; }
}
