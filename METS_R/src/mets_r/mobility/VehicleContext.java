package mets_r.mobility;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.behavior.Behaviors;
import mets_r.facility.*;
import mets_r.runtime.ModelContext;
import mets_r.spatial.Geography;

/** Registers vehicles, indexes requests and coordinates transfers between roads. */
public class VehicleContext extends ModelContext<Vehicle> {
	// --- Constants ---

	private static final Comparator<ElectricTaxi> TAXI_ID_ORDER =
			Comparator.comparingInt(ElectricTaxi::getID);
	private static final Comparator<Vehicle> VEHICLE_ID_ORDER =
			Comparator.comparingInt(Vehicle::getID);
	private static final int RECOVERY_PATH_CACHE_MAX_ENTRIES = 16384;

	// --- Private fields ---

	// Fleet registries keyed by agent ID
	private Map<Integer, ElectricTaxi> taxiMap; 
	private Map<Integer, ElectricBus> busMap;

	// Private vehicle maps use the identifiers supplied by the demand files.
	private Map<Integer, ElectricVehicle> privateEVMap;
	private Map<Integer, Vehicle> privateGVMap;
	private Map<Integer, Integer> privateVIDMap; // key is the agentID, value is the ID in the TravelDemand JSON
	private Map<Integer, Integer> vidToAgentMap; // reverse of privateVIDMap: key is vid, value is agentID

	// Taxi availability and assignment indexes
	private Map<Integer, TreeSet<ElectricTaxi>> availableTaxiMap;
	private Map<Integer, Integer> availableTaxiZoneByID;
	private Map<Integer, Vehicle> pickupTaxiRequestMap;
	private Map<Integer, Vehicle> occupiedTaxiRequestMap;
	private Map<Integer, PendingTaxiRequestEntry> pendingTaxiRequestMap;

	// Work deferred until road workers finish
	private ConcurrentLinkedQueue<Vehicle> deferredRoadRecoveryVehicles;
	private final TransferBatch<Vehicle> transfers = new TransferBatch<>(VehicleContext::transferPriority, VEHICLE_ID_ORDER);
	private ArrayList<Vehicle> arrivingVehicleBuffer;
	private ArrayList<Vehicle> deferredRoadRecoveryBuffer;

	// Recovery searches share paths only while their routing and access assumptions match.
	private Map<Long, List<Road>> recoveryPathCache;
	private int recoveryPathCacheEpoch;
	private int recoveryPathCacheCategory = Integer.MIN_VALUE;
	private long recoveryAccessEpoch = Long.MIN_VALUE;

	// --- Package-private fields ---

	ConcurrentLinkedQueue<Vehicle> allTransferringVehicles;
	ConcurrentLinkedQueue<Vehicle> allArrivingVehicles;

	// --- Fleet creation ---

	public VehicleContext() {
		super("VehicleContext");
		ContextCreator.logger.info("VehicleContext creation");
		Geography<Zone> zoneGeography;
		zoneGeography = ContextCreator.getZoneGeography();

		initMaps();
		
		createTaxiContextFromZone(zoneGeography, GlobalVariables.NUM_OF_EV);
		createBusContextFromZone(zoneGeography, GlobalVariables.NUM_OF_BUS);
	}

	/**
	 * Constructor for load mode: creates empty maps without auto-generating vehicles.
	 * @param emptyMode ignored, just used to distinguish from the default constructor
	 */
	public VehicleContext(boolean emptyMode) {
		super("VehicleContext");
		ContextCreator.logger.info("VehicleContext creation (empty for load)");
		initMaps();
	}

	private void initMaps() {
		this.availableTaxiMap = new HashMap<Integer, TreeSet<ElectricTaxi>>();
		this.availableTaxiZoneByID = new HashMap<Integer, Integer>();
		this.pickupTaxiRequestMap = new HashMap<Integer, Vehicle>();
		this.occupiedTaxiRequestMap = new HashMap<Integer, Vehicle>();
		this.pendingTaxiRequestMap = new HashMap<Integer, PendingTaxiRequestEntry>();
		this.taxiMap = new HashMap<Integer, ElectricTaxi>();
		this.busMap = new HashMap<Integer, ElectricBus>();
		this.privateEVMap = new HashMap<Integer, ElectricVehicle>();
		this.privateGVMap = new HashMap<Integer, Vehicle>();
		this.privateVIDMap = new HashMap<Integer, Integer>();
		this.vidToAgentMap = new HashMap<Integer, Integer>();
		
		// Ensure zone-based maps are initialized for all zones
		for (Zone z : ContextCreator.getZoneContext().getAll()) {
			if (!this.availableTaxiMap.containsKey(z.getID())) {
				this.availableTaxiMap.put(z.getID(), new TreeSet<ElectricTaxi>(TAXI_ID_ORDER));
			}
		}
		
		allTransferringVehicles = new ConcurrentLinkedQueue<Vehicle>();
		allArrivingVehicles = new ConcurrentLinkedQueue<Vehicle>();
		deferredRoadRecoveryVehicles = new ConcurrentLinkedQueue<Vehicle>();
		arrivingVehicleBuffer = new ArrayList<Vehicle>();
		deferredRoadRecoveryBuffer = new ArrayList<Vehicle>();
		recoveryPathCache = new LinkedHashMap<Long, List<Road>>(256, 0.75f, true) {
			private static final long serialVersionUID = 1L;

			@Override
			protected boolean removeEldestEntry(Map.Entry<Long, List<Road>> eldest) {
				return size() > RECOVERY_PATH_CACHE_MAX_ENTRIES;
			}
		};
		recoveryPathCacheEpoch = Integer.MIN_VALUE;
	}

	public void createTaxiContextFromZone(Geography<Zone> zoneGeography, int vehicle_num) {
		int total_vehicles = 0;
		// Generate the vehicles in other zones
		int num_total = vehicle_num;
		// Distribute by the capacity of the Zone
		long park_total = 0;
		for (Zone z : ContextCreator.getZoneContext().getAll()) {
			park_total += initialTaxiParkingCapacity(z, vehicle_num);
		}
		for (Zone z : ContextCreator.getZoneContext().getAll()) {
			TreeSet<ElectricTaxi> tmpQueue = new TreeSet<ElectricTaxi>(TAXI_ID_ORDER);
			int parkingCapacity = initialTaxiParkingCapacity(z, vehicle_num);
			if(parkingCapacity > 0) {
				int vehicle_num_to_generate = (int) Math.ceil(num_total * (double) parkingCapacity/(park_total + 0.001));
				vehicle_num_to_generate = Math.min(num_total, Math.min(vehicle_num_to_generate, parkingCapacity));
				num_total -= vehicle_num_to_generate;
				for (int i = 0; i < vehicle_num_to_generate; i++) {
					ElectricTaxi v = new ElectricTaxi();																	
					// initialize a plan to get the origin info recorded
					v.initializePlan(z.getID(), z.getClosestRoad(false), (int) ContextCreator.getCurrentTick());
					v.setCurrentZone(z.getID());
					total_vehicles += 1;
					this.taxiMap.put(v.getID(), v);
					tmpQueue.add(v);
				}
				z.addParkingVehicleStock(vehicle_num_to_generate);
			}
			this.availableTaxiMap.put(z.getID(), tmpQueue);
		}
		
		if(num_total > 0) { //assign the rest vehicle to zones with additional space
			for (Zone z : ContextCreator.getZoneContext().getAll()) {
				int parkingCapacity = initialTaxiParkingCapacity(z, vehicle_num);
				if(parkingCapacity > 0) {
					int vehicle_num_to_generate = Math.min(num_total, parkingCapacity);
					num_total -= vehicle_num_to_generate;
					for (int i = 0; i < vehicle_num_to_generate; i++) {
						// GeometryFactory fac = new GeometryFactory();
						ElectricTaxi v = new ElectricTaxi();
						v.initializePlan(z.getID(), z.getClosestRoad(false), (int) ContextCreator.getCurrentTick());
						v.setCurrentZone(z.getID());
						total_vehicles += 1;
						this.taxiMap.put(v.getID(), v);
						this.availableTaxiMap.get(z.getID()).add(v);
					}
					z.addParkingVehicleStock(vehicle_num_to_generate);
					
					if(num_total <= 0) break;
				}
			}
		}
		rebuildTaxiPoolIndexes();

	    if(num_total > 0) {
	    	ContextCreator.logger.info("There are still vehicles to generate, but no space for them, to generate number " + num_total);
	    }

		ContextCreator.logger.info("Total EV taxis generated " + total_vehicles);
	}

	private static int initialTaxiParkingCapacity(Zone zone, int fleetSize) {
		int remaining = zone.getRemainingParkingCapacity();
		// A finite allocation weight for an unlimited zone, independent of NUM_OF_EV.
		return remaining == -1 ? fleetSize : remaining;
	}

	// Initialize buses for each route, if station is assigned to specified
	// location, replace zoneGeography to stationGeography
	public void createBusContextFromZone(Geography<Zone> zoneGeography, int bus_num) {
		// Go through all routes, generate vehicle_num[i] buses in the beginning of the
		// routes
		int total_buses = 0;
		int hubCount = ContextCreator.getZoneContext().HUB_INDEXES.size() > 0
				? ContextCreator.getZoneContext().HUB_INDEXES.size()
				: 1;
		int num_per_hub = bus_num / hubCount + 1;
		int to_be_generated = bus_num;
		try {
			for (int startZone :  ContextCreator.getZoneContext().HUB_INDEXES) {
				ArrayList<Integer> route = new ArrayList<Integer>(Arrays.asList(startZone));
				// GeometryFactory fac = new GeometryFactory();
				// Decide the next departure time 
				ArrayList<Integer> departure_time = new ArrayList<Integer>(Arrays.asList((int) (ContextCreator.getCurrentTick() + 60/GlobalVariables.SIMULATION_STEP_SIZE)));
				// Generate vehicle_num buses for the corresponding route
				Zone z = ContextCreator.getZoneContext().get(route.get(0));
				
				for (int j = 0; j < Math.min(num_per_hub, to_be_generated); j++) {
					ElectricBus b;
					b = new ElectricBus(-1, route,  departure_time);
					b.addPlan(z.getID(), z.getClosestRoad(false), ContextCreator.getCurrentTick());
					b.setCurrentCoord(z.getCoord());
					b.addPlan(z.getID(), z.getClosestRoad(false), ContextCreator.getCurrentTick());
					b.setNextPlan();
					b.addPlan(z.getID(), z.getClosestRoad(false), ContextCreator.getCurrentTick()); // Initialize the first plan
					b.setNextPlan();
					b.departure();
					this.busMap.put(b.getID(), b);
					total_buses += 1;
				}
				
				to_be_generated -= Math.min(num_per_hub, to_be_generated);
			}
			
			ContextCreator.logger.info("Total EV buses generated " + total_buses);
		} catch (Exception e) {
			ContextCreator.logger.error(e.toString());
		}
	}

	// --- Public fleet registration and lookup ---

	public void registerTaxi(ElectricTaxi v) {
		this.taxiMap.put(v.getID(), v);
		registerTaxiRequests(v);
	}

	public void registerBus(ElectricBus v) {
		this.busMap.put(v.getID(), v);
	}

	public Collection<ElectricTaxi> getTaxis() {
		return this.taxiMap.values();
	}

	public Collection<ElectricBus> getBuses() {
		return this.busMap.values();
	}

	public ElectricTaxi getTaxi(int vid) {
		return this.taxiMap.get(vid);
	}

	public ElectricBus getBus(int vid) {
		return this.busMap.get(vid);
	}

	public Vehicle getPublicVehicle(int vid) {
		Vehicle vehicle = (Vehicle) this.getTaxi(vid);
		if(vehicle == null) {
			vehicle = (Vehicle) this.getBus(vid);
		}
		return vehicle;
	}

	public List<Integer> getTaxiIDList(){
		List<Integer> vehicleIDList = new ArrayList<Integer>(this.taxiMap.keySet());
	    return vehicleIDList;
	}

	public List<Integer> getBusIDList(){
		List<Integer> vehicleIDList = new ArrayList<Integer>(this.busMap.keySet());
	    return vehicleIDList;
	}

	public List<Integer> getPublicVehicleIDList(){
		List<Integer> vehicleIDList = new ArrayList<Integer>(this.taxiMap.keySet());
	    vehicleIDList.addAll(this.busMap.keySet());
	    return vehicleIDList;
	}

	// --- Private vehicles and external demand IDs ---

	public synchronized void registerPrivateEV(int vid, ElectricVehicle ev) {
		if(!this.vidToAgentMap.containsKey(vid)) {
			this.privateEVMap.put(vid, ev);
			this.privateVIDMap.put(ev.getID(), vid);
			this.vidToAgentMap.put(vid, ev.getID());
		}
		else {
			ContextCreator.logger.warn("Vehicle with vid " + vid + " already exists");
		}
	}

	public synchronized void registerPrivateGV(int vid, Vehicle gv) {
		if(!this.vidToAgentMap.containsKey(vid)) {
			this.privateGVMap.put(vid, gv);
			this.privateVIDMap.put(gv.getID(), vid);
			this.vidToAgentMap.put(vid, gv.getID());
		}
		else {
			ContextCreator.logger.warn("Vehicle with vid " + vid + " already exists");
		}
	}

	public synchronized Vehicle getPrivateVehicle(int vid){
		Vehicle	vehicle = (Vehicle) this.getPrivateEV(vid);
		if(vehicle == null) {
			vehicle = (Vehicle) this.getPrivateGV(vid);
		}
		return vehicle;
	}

	public synchronized ElectricVehicle getPrivateEV(int vid) {
		return this.privateEVMap.get(vid);
	}

	public synchronized Vehicle getPrivateGV(int vid) {
		return this.privateGVMap.get(vid);
	}

	public Collection<ElectricVehicle> getPrivateEVs() {
		return this.privateEVMap.values();
	}

	public Collection<Vehicle> getPrivateGVs() {
		return this.privateGVMap.values();
	}

	public synchronized List<Integer> getPrivateVehicleIDList(){
		return new ArrayList<Integer>(this.vidToAgentMap.keySet());
	}

	public synchronized int getPrivateVID(int agentID) {
		Integer vid = privateVIDMap.get(agentID);
		return vid == null ? -1 : vid.intValue();
	}

	// --- Available taxis by zone ---

	/**
	 * Ensures the available-taxi map contains an entry for the given zone. Must be called before adding taxis to a newly created zone.
	 */
	public synchronized void initializeZoneMaps(int zoneID) {
		if (!this.availableTaxiMap.containsKey(zoneID)) {
			this.availableTaxiMap.put(zoneID, new TreeSet<ElectricTaxi>(TAXI_ID_ORDER));
		}
	}

	public synchronized void removeZoneMaps(int zoneID) {
		TreeSet<ElectricTaxi> available = this.availableTaxiMap.remove(zoneID);
		if (available != null) {
			for (ElectricTaxi taxi : available) {
				this.availableTaxiZoneByID.remove(taxi.getID(), zoneID);
			}
		}
	}

	public synchronized void addAvailableTaxi(ElectricTaxi v, int z) {
		if (v == null) return;
		initializeZoneMaps(z);
		Integer oldZone = this.availableTaxiZoneByID.put(v.getID(), z);
		if (oldZone != null && oldZone.intValue() != z) {
			TreeSet<ElectricTaxi> oldSet = this.availableTaxiMap.get(oldZone);
			if (oldSet != null) oldSet.remove(v);
		}
		this.availableTaxiMap.get(z).add(v);
	}

	public synchronized void removeAvailableTaxi(ElectricTaxi v, int z) {
		if (v == null) return;
		TreeSet<ElectricTaxi> set = this.availableTaxiMap.get(z);
		if (set != null) set.remove(v);
		this.availableTaxiZoneByID.remove(v.getID(), z);
	}

	public synchronized void removeAvailableTaxiFromAllZones(ElectricTaxi v) {
		if (v == null) return;
		Integer zone = this.availableTaxiZoneByID.remove(v.getID());
		if (zone != null) {
			TreeSet<ElectricTaxi> set = this.availableTaxiMap.get(zone);
			if (set != null && set.remove(v)) return;
		}
		for (Map.Entry<Integer, TreeSet<ElectricTaxi>> entry : this.availableTaxiMap.entrySet()) {
			if (entry.getValue().remove(v)) break;
		}
	}

	private synchronized void rebuildTaxiPoolIndexes() {
		this.availableTaxiZoneByID.clear();
		for (Map.Entry<Integer, TreeSet<ElectricTaxi>> entry : this.availableTaxiMap.entrySet()) {
			for (ElectricTaxi taxi : entry.getValue()) {
				this.availableTaxiZoneByID.put(taxi.getID(), entry.getKey());
			}
		}
	}

	public synchronized List<ElectricTaxi> getAvailableTaxisSorted(int zoneID) {
		TreeSet<ElectricTaxi> set = this.availableTaxiMap.get(zoneID);
		if (set == null || set.isEmpty()) return new ArrayList<>();

		return new ArrayList<>(set);
	}

	public synchronized Map<Integer, Integer> getAvailableTaxiCounts() {
		TreeMap<Integer, Integer> counts = new TreeMap<Integer, Integer>();
		for (Map.Entry<Integer, TreeSet<ElectricTaxi>> entry : this.availableTaxiMap.entrySet()) {
			counts.put(entry.getKey(), entry.getValue().size());
		}
		return counts;
	}

	/**
	 * Return the exact zone whose available-taxi pool contains this taxi, or
	 * {@code null} when it is not currently available. Snapshot persistence uses
	 * indexed membership instead of inferring availability from trip state.
	 */
	public synchronized Integer getAvailableTaxiZone(int taxiID) {
		return this.availableTaxiZoneByID.get(taxiID);
	}

	// --- Pending requests by ID ---

	public static class PendingTaxiRequestEntry {
		public final Request request;
		public final int zoneID;
		public final String queueKind;

		PendingTaxiRequestEntry(Request request, int zoneID, String queueKind) {
			this.request = request;
			this.zoneID = zoneID;
			this.queueKind = queueKind;
		}
	}

	public synchronized void registerPendingTaxiRequest(Request request, int zoneID, String queueKind) {
		if (request == null) return;
		this.pendingTaxiRequestMap.put(request.getID(), new PendingTaxiRequestEntry(request, zoneID, queueKind));
	}

	public synchronized PendingTaxiRequestEntry getPendingTaxiRequest(int requestID) {
		return this.pendingTaxiRequestMap.get(requestID);
	}

	public synchronized void unregisterPendingTaxiRequest(int requestID) {
		this.pendingTaxiRequestMap.remove(requestID);
	}

	public synchronized void rebuildPendingTaxiRequestIndex() {
		this.pendingTaxiRequestMap.clear();
		if (ContextCreator.getZoneContext() == null) return;
		for (Zone zone : ContextCreator.getZoneContext().getAll()) {
			for (Request request : zone.getTaxiRequestQueue()) {
				registerPendingTaxiRequest(request, zone.getID(), "queue");
			}
			for (Queue<Request> requests : zone.getSharableRequestForTaxi().values()) {
				for (Request request : requests) registerPendingTaxiRequest(request, zone.getID(), "sharable");
			}
			for (Request request : zone.getToAddTaxiRequestQueue()) {
				registerPendingTaxiRequest(request, zone.getID(), "toAdd");
			}
		}
	}

	// --- Assigned and occupied taxi requests ---

	public synchronized void registerPickupTaxiRequest(Request request, Vehicle taxi) {
		if (request != null && taxi != null) {
			this.pickupTaxiRequestMap.put(request.getID(), taxi);
		}
	}

	public synchronized void registerOccupiedTaxiRequest(Request request, Vehicle taxi) {
		if (request != null && taxi != null) {
			this.occupiedTaxiRequestMap.put(request.getID(), taxi);
		}
	}

	public synchronized void removePickupTaxiRequest(Request request) {
		if (request != null) {
			this.pickupTaxiRequestMap.remove(request.getID());
		}
	}

	public synchronized void removePickupTaxiRequest(int reqID) {
		this.pickupTaxiRequestMap.remove(reqID);
	}

	public synchronized void removeOccupiedTaxiRequest(Request request) {
		if (request != null) {
			this.occupiedTaxiRequestMap.remove(request.getID());
		}
	}

	public synchronized void removeOccupiedTaxiRequest(int reqID) {
		this.occupiedTaxiRequestMap.remove(reqID);
	}

	public synchronized Vehicle getPickupTaxiForRequest(int reqID) {
		return this.pickupTaxiRequestMap.get(reqID);
	}

	public synchronized Vehicle getOccupiedTaxiForRequest(int reqID) {
		return this.occupiedTaxiRequestMap.get(reqID);
	}

	public synchronized Map<Integer, Vehicle> getPickupTaxiRequestMap() {
		return new HashMap<Integer, Vehicle>(this.pickupTaxiRequestMap);
	}

	public synchronized Map<Integer, Vehicle> getOccupiedTaxiRequestMap() {
		return new HashMap<Integer, Vehicle>(this.occupiedTaxiRequestMap);
	}

	public synchronized void rebuildTaxiRequestMaps() {
		this.pickupTaxiRequestMap.clear();
		this.occupiedTaxiRequestMap.clear();
		for (ElectricTaxi taxi : this.taxiMap.values()) {
			registerTaxiRequests(taxi);
		}
		rebuildPendingTaxiRequestIndex();
	}

	private void registerTaxiRequests(ElectricTaxi taxi) {
		if (taxi == null) {
			return;
		}
		for (Request request : taxi.getToBoardRequests()) {
			registerPickupTaxiRequest(request, taxi);
		}
		for (Request request : taxi.getOnBoardRequests()) {
			registerOccupiedTaxiRequest(request, taxi);
		}
	}

	// --- End-of-tick queues ---
	// Resolve deferred recovery before transferring vehicles, then process arrivals in ID order.

	public void addArrivalVehicles(Vehicle v) {
		if (v != null && v.claimArrivalQueueForTick(ContextCreator.getCurrentTick())) {
			this.allArrivingVehicles.add(v);
		}
	}

	public void addTransferringVehicles(Vehicle v) {
		if (v != null && v.isDormantOnRoad()) {
			return;
		}
		if (v != null && v.claimTransferringQueueForTick(ContextCreator.getCurrentTick())) {
			this.allTransferringVehicles.add(v);
		}
	}

	public void addDeferredRoadRecovery(Vehicle vehicle) {
		if (vehicle != null) this.deferredRoadRecoveryVehicles.add(vehicle);
	}

	public void executeGlobalTransfers() {
		ArrayList<Vehicle> sortedArrivals = this.arrivingVehicleBuffer;
		ArrayList<Vehicle> sortedRecoveries = this.deferredRoadRecoveryBuffer;
		try {
			drainVehicleQueue(this.deferredRoadRecoveryVehicles, sortedRecoveries);
			sortedRecoveries.sort(VEHICLE_ID_ORDER);
			this.refreshRecoveryPathCacheForTick(ContextCreator.getCurrentTick());
			for (Vehicle vehicle : sortedRecoveries) {
				if (this.recoveryPathCacheCategory != vehicle.getAccessCategory()) {
					this.recoveryPathCache.clear();
					this.recoveryPathCacheCategory = vehicle.getAccessCategory();
				}
				vehicle.performDeferredRoadRecovery(this.recoveryPathCache);
			}

			// A step can cross several short segments. Every vehicle makes its first crossing before
			// any makes a second one, so nobody gets ahead of a vehicle with the right of way.
			do {
				transfers.process(allTransferringVehicles, this::transfer);
			} while (!allTransferringVehicles.isEmpty());

			drainVehicleQueue(this.allArrivingVehicles, sortedArrivals);
			sortedArrivals.sort(VEHICLE_ID_ORDER);
			for (Vehicle currentVehicle : sortedArrivals) currentVehicle.reachDest();
		} finally {
			sortedRecoveries.clear();
			sortedArrivals.clear();
		}
	}

	private void drainVehicleQueue(ConcurrentLinkedQueue<Vehicle> queue,
			ArrayList<Vehicle> vehicles) {
		vehicles.clear();
		for (Vehicle v = queue.poll(); v != null; v = queue.poll()) {
			vehicles.add(v);
		}
	}

	// --- Transfer priority and recovery path caching ---

	/** Resolve connector priority once per vehicle, before the first vehicle moves.
	 * Stable ID sorts within the four ranks preserve priority, ID and queue order. */
	static final class TransferBatch<T> {
		private final List<ArrayList<T>> ranks = List.of(
				new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
		private final ToIntFunction<T> priority;
		private final Comparator<T> byID;

		TransferBatch(ToIntFunction<T> priority, Comparator<T> byID) {
			this.priority = priority;
			this.byID = byID;
		}

		void process(Queue<T> queue, Consumer<T> move) {
			try {
				for (T vehicle; (vehicle = queue.poll()) != null;) {
					ranks.get(priority.applyAsInt(vehicle)).add(vehicle);
				}
				for (var group : ranks) {
					if (group.size() > 1) group.sort(byID);
					group.forEach(move);
				}
			} finally {
				for (var group : ranks) group.clear();
			}
		}
	}

	private void transfer(Vehicle vehicle) {
		if (!vehicle.isDormantOnRoad()) {
			Road source = vehicle.getRoad();
			long epoch = vehicle.getRoadTraversalEpoch();
			double ticks = vehicle.segmentTravelTicks();
			Vehicle.RoadTransitionOutcome outcome = vehicle.changeRoadWithOutcome();
			if (outcome.completesSourceTraversal()) {
				if (source != null && source.recordTravelTime(vehicle, epoch, ticks)) {
					source.recordEnergyConsumption(vehicle);
				}
				// Vehicle.move() already records the physical distance traveled.
				vehicle.setMovingFlag(outcome.transitioned());
				if (outcome.transitioned() && vehicle.continueStepAfterTransition()) {
					this.allTransferringVehicles.add(vehicle);
				}
				return;
			}
		}
		vehicle.setSpeed(0.0f);
		vehicle.setAccRate(0.0f);
		vehicle.setMovingFlag(false);
	}

	private static int transferPriority(Vehicle vehicle) {
		Road current = vehicle.getRoad();
		if (current instanceof ConnectorRoad) return 0; // Release occupied intersections first.
		RoadContext roads = ContextCreator.getRoadContext();
		ConnectorRoad connector = roads == null ? null : roads.getConnector(current, vehicle.getNextRoad());
		if (connector == null) return 1;
		ConnectorRoad.MovementPriority priority = connector.getMovementPriority(vehicle.getLane(), vehicle.getNextLane());
		if (priority == ConnectorRoad.MovementPriority.MINOR) return 2;
		if (priority == ConnectorRoad.MovementPriority.BLOCKED) return 3;
		return 1;
	}

	private void refreshRecoveryPathCacheForTick(int tick) {
		long accessEpoch = LaneAccessControl.getEpoch();
		if (this.recoveryAccessEpoch != accessEpoch) {
			this.recoveryPathCache.clear();
			this.recoveryAccessEpoch = accessEpoch;
		}
		if (Behaviors.routeChoice.paths() > 1) {
			if (!this.recoveryPathCache.isEmpty()) {
				this.recoveryPathCache.clear();
			}
			return;
		}
		int refreshInterval = Math.max(1,
				GlobalVariables.SIMULATION_NETWORK_REFRESH_INTERVAL);
		int epoch = Math.floorDiv(Math.max(0, tick), refreshInterval);
		if (epoch != this.recoveryPathCacheEpoch) {
			this.recoveryPathCache.clear();
			this.recoveryPathCacheEpoch = epoch;
		}
	}
}
