package mets_r.data.output;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.locationtech.jts.geom.Coordinate;

import mets_r.mobility.ElectricBus;
import mets_r.mobility.ElectricTaxi;
import mets_r.mobility.ElectricVehicle;
import mets_r.mobility.Vehicle;

/**
 * Inherent from A-RESCUE
 * 
 * The tick "snapshot" is the basic bundle of data for the METS_R output data
 * buffer. All pieces of data collected about the simulation during one model
 * tick will be packaged into one of these objects and placed into the
 * simulation data buffer as one single item.
 * 
 * Each piece of code within the program which wishes to act upon the simulation
 * output data will read one tick snapshot from the buffer, process it, and then
 * read the next tick snapshot from the buffer.
 * 
 * 
 * @author Christopher Thompson
 **/

public class TickSnapshot {

	/** The number of the time step of this snapshot of the simulation. */
	private final int tickNumber;
	BinaryTrajectoryOutputWriter.FacilityDelta facilities;

	/** The collection of vehicle data gathered during this time tick. */
	/** Consider two classes of vehicles: EV and Bus */
	private TreeMap<Integer, VehicleSnapshot> vehicles;
	private TreeMap<Integer, EVSnapshot> evs_private;
	private TreeMap<Integer, ETaxiSnapshot> evs_occupied;
	private TreeMap<Integer, ETaxiSnapshot> evs_relocation;
	private TreeMap<Integer, ETaxiSnapshot> evs_charging;
	private TreeMap<Integer, ETaxiSnapshot> evs_attack;
	private TreeMap<Integer, BusSnapshot> buses;
	private volatile VehicleSummary vehicleSummary;
	private int matchedRequests;
	private int matchedPassengers;
	private int pickupRequests;
	private int pickupPassengers;
	private int dropoffRequests;
	private int dropoffPassengers;
	private int leftRequests;
	private int leftPassengers;
	private int vehicleCount;
	private int roadVehicleCount;
	private ArrayList<LinkSnapshot> links;

	// Link energy consumptions for UCB
//	private Map<Integer, ArrayList<Double>> link_UCB; // the link energy consumption for taxis
//	private Map<Integer, ArrayList<Double>> link_UCB_BUS; // the link energy consumption for bus.
//	private Map<Integer, ArrayList<Double>> speed_vehicle; // used for shadow bus construction.

	// Placeholders for future operation algorithms that may use data
	// from zones and charging stations
	// private HashMap<Integer, ZoneSnapshot> zones;
	// private HashMap<Integer, ChargingStationSnapshot> chargers;

	/**
	 * Creates the tick snapshot with the given simulation tick number and
	 * initializes all the data structures for holding the data gathered during the
	 * tick.
	 * 
	 * @param tickNumber the tick number within the simulation.
	 * @throws IllegalArgumentException if the tick number given is invalid.
	 */
	public TickSnapshot(int tickNumber) {
		// Verify the given tick number is valid and set it
		if (tickNumber < 0) {
			throw new IllegalArgumentException("Invalid tick number");
		}
		this.tickNumber = tickNumber;

		// Setup the map for holding the vehicle data
		this.vehicles = new TreeMap<Integer, VehicleSnapshot>();
		this.buses = new TreeMap<Integer, BusSnapshot>();
		this.evs_private = new TreeMap<Integer, EVSnapshot>();
		this.evs_occupied = new TreeMap<Integer, ETaxiSnapshot>();
		this.evs_relocation = new TreeMap<Integer, ETaxiSnapshot>();
		this.evs_charging = new TreeMap<Integer, ETaxiSnapshot>();
		this.evs_attack = new TreeMap<Integer, ETaxiSnapshot>();
		this.roadVehicleCount = 0;
		this.links = new ArrayList<LinkSnapshot>();

		// Setup the map for holding the link energy consumption, which is a map of
		// linkid: link of passed vehicles, we store this for each tick
	}

	public void logFrameSummary(int matchedRequests, int matchedPassengers,
			int pickupRequests, int pickupPassengers, int dropoffRequests,
			int dropoffPassengers, int leftRequests, int leftPassengers,
			float privateEVEnergy, float eTaxiEnergy, float eBusEnergy,
			int vehicleCount, float meanSpeed, ArrayList<LinkSnapshot> links) {
		this.matchedRequests = matchedRequests;
		this.matchedPassengers = matchedPassengers;
		this.pickupRequests = pickupRequests;
		this.pickupPassengers = pickupPassengers;
		this.dropoffRequests = dropoffRequests;
		this.dropoffPassengers = dropoffPassengers;
		this.leftRequests = leftRequests;
		this.leftPassengers = leftPassengers;
		synchronized (this.links) {
			this.vehicleCount = vehicleCount > 0 ? vehicleCount : this.roadVehicleCount;
			if (links != null) {
				this.links.clear();
				this.links.addAll(links);
			}
		}
		this.vehicleSummary = summarizeVehicles(meanSpeed, privateEVEnergy, eTaxiEnergy, eBusEnergy);
	}

	// The tick barrier has joined all workers. Fold the final records in fixed
	// group and vehicle-ID order so overwrites and worker timing cannot affect
	// the totals. Round only once when storing the output fields.
	private record VehicleSummary(float meanSpeed, float privateEV, float taxi, float bus, float total) {}

	private VehicleSummary summarizeVehicles(float fallbackSpeed, float privateOverride,
			float taxiOverride, float busOverride) {
		double speedSum = 0, privateEnergy = 0, taxiEnergy = 0, busEnergy = 0;
		int speedCount = 0;
		synchronized (this.vehicles) {
			for (VehicleSnapshot snapshot : this.vehicles.values()) {
				speedSum += snapshot.getSpeed();
				speedCount++;
			}
		}
		synchronized (this.evs_private) {
			for (EVSnapshot snapshot : this.evs_private.values()) {
				speedSum += snapshot.getSpeed();
				speedCount++;
				privateEnergy += snapshot.getTotalEnergyConsumption();
			}
		}
		for (var group : List.of(evs_occupied, evs_relocation, evs_charging, evs_attack)) {
			synchronized (group) {
				for (ETaxiSnapshot snapshot : group.values()) {
					speedSum += snapshot.getSpeed();
					speedCount++;
					// Charging private EVs share a record group with taxis.
					if (snapshot.getVehicleClass() == Vehicle.EV) {
						privateEnergy += snapshot.getTotalEnergyConsumption();
					} else {
						taxiEnergy += snapshot.getTotalEnergyConsumption();
					}
				}
			}
		}
		synchronized (this.buses) {
			for (BusSnapshot snapshot : this.buses.values()) {
				speedSum += snapshot.getSpeed();
				speedCount++;
				busEnergy += snapshot.getTotalEnergyConsumption();
			}
		}
		// DataCollector passes three zeros to request derived energy values.
		if (privateOverride != 0 || taxiOverride != 0 || busOverride != 0) {
			privateEnergy = privateOverride;
			taxiEnergy = taxiOverride;
			busEnergy = busOverride;
		}
		return new VehicleSummary(speedCount == 0 ? fallbackSpeed : (float) (speedSum / speedCount),
				(float) privateEnergy, (float) taxiEnergy, (float) busEnergy,
				(float) (privateEnergy + taxiEnergy + busEnergy));
	}

	private VehicleSummary energySummary() {
		// Preserve reads during collection without caching a partial summary.
		VehicleSummary summary = vehicleSummary;
		return summary != null ? summary : summarizeVehicles(0, 0, 0, 0);
	}

	public void logRoadSummary(int nVehicles, double speed) {
		if (nVehicles <= 0) {
			return;
		}
		synchronized (this.links) {
			this.roadVehicleCount += nVehicles;
		}
	}

	public void logLinkSnapshot(LinkSnapshot link) {
		if (link != null) {
			synchronized (this.links) {
				this.links.add(link);
			}
		}
	}

	private void removeETaxiSnapshot(Map<Integer, ETaxiSnapshot> snapshots, int id) {
		synchronized (snapshots) {
			snapshots.remove(id);
		}
	}

	private ETaxiSnapshot getAnyETaxiSnapshot(int id, int vehState) {
		ETaxiSnapshot snapshot = this.getAttackVehicleSnapshot(id);
		return snapshot != null ? snapshot : this.getETaxiSnapshot(id, vehState);
	}


	/**
	 * Stores the current state of the given vehicle to the tick snapshot. If this
	 * vehicle has already been logged in the current snapshot, its values will be
	 * overwritten. Each vehicle can only report one snapshot of current values per
	 * simulation tick.
	 * 
	 * @param vehicle    the vehicle from which data values are being recorded.
	 * @param coordinate the current vehicle position in the simulation.
	 * @throws Throwable if there is an error getting data from the vehicle.
	 */
	public void logVehicle(Vehicle vehicle, Coordinate coordinate) throws Throwable {
		if (vehicle == null) {
			return;
		}
		if (coordinate == null) {
			return;
		}

		// Pull out values from the vehicle & coord we need to capture
		int id = vehicle.getID();
		double prev_x = vehicle.getpreviousEpochCoord().x;
		double prev_y = vehicle.getpreviousEpochCoord().y;
		double x = coordinate.x;
		double y = coordinate.y;
		double speed = vehicle.currentSpeed();
		double originalX = vehicle.getOriginCoord().x;
		double originalY = vehicle.getOriginCoord().y;
		double destX = vehicle.getDestCoord().x;
		double destY = vehicle.getDestCoord().y;
		int vehicleClass = vehicle.getVehicleClass();

		// Check if there is already a vehicleSnapshot in this tick due to visualization
		// If so, then use the previous coordinates from the recorded snapshot 
		if (this.getVehicleSnapshot(id) != null) {
			prev_x = this.getVehicleSnapshot(id).prev_x;
			prev_y = this.getVehicleSnapshot(id).prev_y;
		}
		double bearing = vehicle.getSnapshotBearing(prev_x, prev_y, coordinate);

		VehicleSnapshot snapshot = new VehicleSnapshot(id, prev_x, prev_y, x, y, bearing, speed, originalX, originalY, destX,
				destY, vehicleClass, vehicle.getRoad() == null ? -1 : vehicle.getRoad().getID());
		synchronized(this.vehicles) {
			this.vehicles.put(id, snapshot);
		}
	}
	
	// Store the current state of the given EV to the tick snapshot.
	public void logPrivateEV(ElectricVehicle vehicle, Coordinate coordinate, int vehState) throws Throwable {
		if (vehicle == null) {
			return;
		}
		if (coordinate == null) {
			return;
		}
		// Pull out values from the vehicle & coord we need to capture
		int id = vehicle.getID();
		double prev_x = vehicle.getpreviousEpochCoord().x;
		double prev_y = vehicle.getpreviousEpochCoord().y;
		double x = coordinate.x;
		double y = coordinate.y;
		double speed = vehicle.currentSpeed();
		int originID = vehicle.getOriginID();
		int destID = vehicle.getDestID();
		int nearlyArrived = vehicle.nearlyArrived();
		int vehicleClass = vehicle.getVehicleClass();
		int roadID = vehicle.getRoad().getID();
		double batteryLevel = vehicle.getBatteryLevel();
		double energyConsumption = vehicle.getTotalConsume();
		int numTrip = vehicle.getNumTrips();

		if (this.getPrivateEVSnapshot(id) != null) {
			prev_x = this.getPrivateEVSnapshot(id).prev_x;
			prev_y = this.getPrivateEVSnapshot(id).prev_y;
		}
		double bearing = vehicle.getSnapshotBearing(prev_x, prev_y, coordinate);

		// Create a snapshot for the vehicle and store it in the map
		if(vehState == Vehicle.CHARGING_TRIP) {
			ETaxiSnapshot snapshot = new ETaxiSnapshot(id, prev_x, prev_y, x, y, bearing, speed, originID, destID, nearlyArrived,
					vehicleClass, batteryLevel, energyConsumption, roadID, numTrip);
			logETaxi(snapshot, vehState, false);
		} else {
			logPrivateEV(new EVSnapshot(id, prev_x, prev_y, x, y, bearing, speed, originID, destID, nearlyArrived,
					vehicleClass, batteryLevel, energyConsumption, roadID, numTrip));
		}
	}

	void logPrivateEV(EVSnapshot snapshot) {
		synchronized (evs_private) {
			evs_private.put(snapshot.getId(), snapshot);
		}
	}

	// Store the current state of the given EV to the tick snapshot.
	public void logETaxi(ElectricTaxi vehicle, Coordinate coordinate, int vehState) throws Throwable {
		if (vehicle == null) {
			return;
		}
		if (coordinate == null) {
			return;
		}
		// Pull out values from the vehicle & coord we need to capture
		int id = vehicle.getID();
		double prev_x = vehicle.getpreviousEpochCoord().x;
		double prev_y = vehicle.getpreviousEpochCoord().y;
		double x = coordinate.x;
		double y = coordinate.y;
		double speed = vehicle.currentSpeed();
		int originID = vehicle.getOriginID();
		int destID = vehicle.getDestID();
		int nearlyArrived = vehicle.nearlyArrived();
		int vehicleClass = vehicle.getVehicleClass();
		int roadID = vehicle.getRoad().getID();
		double batteryLevel = vehicle.getBatteryLevel();
		double energyConsumption = vehicle.getTotalConsume();
		int matchedRequests = vehicle.getMatchedRequests();
		int matchedPassengers = vehicle.getMatchedPassengers();
		int pickupRequests = vehicle.getPickupRequests();
		int pickupPassengers = vehicle.getPickupPassengers();
		int dropoffRequests = vehicle.getDropoffRequests();
		int dropoffPassengers = vehicle.getDropoffPassengers();

		ETaxiSnapshot previousSnapshot = this.getAnyETaxiSnapshot(id, vehicle.getState());
		if (previousSnapshot != null) {
			prev_x = previousSnapshot.prev_x;
			prev_y = previousSnapshot.prev_y;
		}
		double bearing = vehicle.getSnapshotBearing(prev_x, prev_y, coordinate);

		// Create a snapshot for the vehicle and store it in the map
		ETaxiSnapshot snapshot = new ETaxiSnapshot(id, prev_x, prev_y, x, y, bearing, speed, originID, destID, nearlyArrived,
				vehicleClass, batteryLevel, energyConsumption, roadID, matchedRequests, matchedPassengers,
				pickupRequests, pickupPassengers, dropoffRequests, dropoffPassengers
		);

		logETaxi(snapshot, vehState, vehicle.isAttackVehicle());
	}

	void logETaxi(ETaxiSnapshot snapshot, int vehState, boolean attack) {
		int id = snapshot.getId();
		Map<Integer, ETaxiSnapshot> destination;
		if (attack) {
			removeETaxiSnapshot(evs_occupied, id);
			removeETaxiSnapshot(evs_relocation, id);
			removeETaxiSnapshot(evs_charging, id);
			destination = evs_attack;
		} else {
			if (snapshot.getVehicleClass() != Vehicle.EV) removeETaxiSnapshot(evs_attack, id);
			destination = switch (vehState) {
				case Vehicle.OCCUPIED_TRIP -> evs_occupied;
				case Vehicle.INACCESSIBLE_RELOCATION_TRIP, Vehicle.CRUISING_TRIP, Vehicle.PICKUP_TRIP -> evs_relocation;
				case Vehicle.CHARGING_TRIP -> evs_charging;
				default -> null;
			};
		}
		if (destination != null) {
			synchronized (destination) {
				destination.put(id, snapshot);
			}
		}
	}

	// Store the current state of the given Bus to the tick snapshot.
	public void logBus(ElectricBus vehicle, Coordinate coordinate) throws Throwable {
		if (vehicle == null) {
			return;
		}
		if (coordinate == null) {
			return;
		}

		// Pull out values from the vehicle & coord we need to capture
		int id = vehicle.getID();
		int routeID = vehicle.getRouteID();
		double prev_x = vehicle.getpreviousEpochCoord().x;
		double prev_y = vehicle.getpreviousEpochCoord().y;
		double x = coordinate.x;
		double y = coordinate.y;
		double speed = vehicle.currentSpeed();
		double acc = vehicle.currentAcc();
		double batteryLevel = vehicle.getBatteryLevel();
		double energyConsumption = vehicle.getTotalConsume();
		int matchedRequests = vehicle.getMatchedRequests();
		int matchedPassengers = vehicle.getMatchedPassengers();
		int pickupRequests = vehicle.getPickupRequests();
		int pickupPassengers = vehicle.getPickupPassengers();
		int dropoffRequests = vehicle.getDropoffRequests();
		int dropoffPassengers = vehicle.getDropoffPassengers();
		int roadID = vehicle.getRoad().getID();

		if (this.getBusSnapshot(id) != null) {
			prev_x = this.getBusSnapshot(id).prev_x;
			prev_y = this.getBusSnapshot(id).prev_y;
		}
		double bearing = vehicle.getSnapshotBearing(prev_x, prev_y, coordinate);

		BusSnapshot snapshot = new BusSnapshot(id, routeID, prev_x, prev_y, x, y, bearing, speed, acc, batteryLevel,
				energyConsumption, roadID, matchedRequests, matchedPassengers,
				pickupRequests, pickupPassengers, dropoffRequests, dropoffPassengers,
				vehicle.getRouteName(), vehicle.getBusStops());
		logBus(snapshot);
	}

	void logBus(BusSnapshot snapshot) {
		synchronized (buses) {
			buses.put(snapshot.getId(), snapshot);
		}
	}

	public Collection<Integer> getVehicleList() {
		if (this.vehicles == null || this.vehicles.isEmpty()) {
			return null;
		}

		return this.vehicles.keySet();
	}
	
	public Collection<Integer> getPrivateEVList(){
		if (this.evs_private == null || this.evs_private.isEmpty()) {
			return null;
		}
		return this.evs_private.keySet();
	}

	public Collection<Integer> getETaxiList(int vehState) {
		if (vehState == Vehicle.OCCUPIED_TRIP) {
			if (this.evs_occupied == null || this.evs_occupied.isEmpty()) {
				return null;
			}

			return this.evs_occupied.keySet();
		}
		if (vehState == Vehicle.INACCESSIBLE_RELOCATION_TRIP) {
			if (this.evs_relocation == null || this.evs_relocation.isEmpty()) {
				return null;
			}

			return this.evs_relocation.keySet();
		}
		if (vehState == Vehicle.CHARGING_TRIP) {
			if (this.evs_charging == null || this.evs_charging.isEmpty()) {
				return null;
			}

			return this.evs_charging.keySet();
		}
		return null;

	}

	public Collection<Integer> getAttackVehicleList() {
		if (this.evs_attack == null || this.evs_attack.isEmpty()) {
			return null;
		}
		return this.evs_attack.keySet();
	}

	public Collection<Integer> getBusList() {
		if (this.buses == null || this.buses.isEmpty()) {
			return null;
		}

		return this.buses.keySet();
	}

	public VehicleSnapshot getVehicleSnapshot(int id) {
		// Check the map exists and is not empty
		if (this.vehicles == null || this.vehicles.isEmpty()) {
			return null;
		}

		// Attempt to pull out the vehicle from the map with the given id
		VehicleSnapshot snapshot = this.vehicles.get(id);

		// Return the found vehicle snapshot or null if nothing found
		return snapshot;
	}
	
	public EVSnapshot getPrivateEVSnapshot(int id) {
		// check the map exists and is not empty
		if (this.evs_private == null || this.evs_private.isEmpty()) {
			return null;
		}

		// attempt to pull out the vehicle from the map with the given id
		EVSnapshot snapshot = this.evs_private.get(id);

		// return the found vehicle snapshot or null if nothing found
		return snapshot;
	}

	public ETaxiSnapshot getETaxiSnapshot(int id, int vehState) {
		if (vehState == Vehicle.OCCUPIED_TRIP) {
			// Check the map exists and is not empty
			if (this.evs_occupied == null || this.evs_occupied.isEmpty()) {
				return null;
			}

			// Attempt to pull out the vehicle from the map with the given id
			ETaxiSnapshot snapshot = this.evs_occupied.get(id);

			// Return the found vehicle snapshot or null if nothing found
			return snapshot;
		}
		if (vehState == Vehicle.INACCESSIBLE_RELOCATION_TRIP) {
			// Check the map exists and is not empty
			if (this.evs_relocation == null || this.evs_relocation.isEmpty()) {
				return null;
			}

			// Attempt to pull out the vehicle from the map with the given id
			ETaxiSnapshot snapshot = this.evs_relocation.get(id);

			// Return the found vehicle snapshot or null if nothing found
			return snapshot;
		}
		if (vehState == Vehicle.CHARGING_TRIP) {
			// Check the map exists and is not empty
			if (this.evs_charging == null || this.evs_charging.isEmpty()) {
				return null;
			}

			// Attempt to pull out the vehicle from the map with the given id
			ETaxiSnapshot snapshot = this.evs_charging.get(id);

			// Return the found vehicle snapshot or null if nothing found
			return snapshot;
		}

		return null;
	}

	public ETaxiSnapshot getAttackVehicleSnapshot(int id) {
		if (this.evs_attack == null || this.evs_attack.isEmpty()) {
			return null;
		}
		return this.evs_attack.get(id);
	}

	public BusSnapshot getBusSnapshot(int id) {
		// check the map exists and is not empty
		if (this.buses == null || this.buses.isEmpty()) {
			return null;
		}

		// attempt to pull out the vehicle from the map with the given id
		BusSnapshot snapshot = this.buses.get(id);

		// return the found vehicle snapshot or null if nothing found
		return snapshot;
	}

	public boolean hasFrameSummary() {
		return this.vehicleSummary != null;
	}

	public int getMatchedRequests() {
		return this.matchedRequests;
	}

	public int getMatchedPassengers() {
		return this.matchedPassengers;
	}

	public int getPickupRequests() {
		return this.pickupRequests;
	}

	public int getPickupPassengers() {
		return this.pickupPassengers;
	}

	public int getDropoffRequests() {
		return this.dropoffRequests;
	}

	public int getDropoffPassengers() {
		return this.dropoffPassengers;
	}

	public int getLeftRequests() {
		return this.leftRequests;
	}

	public int getLeftPassengers() {
		return this.leftPassengers;
	}

	public float getEnergyConsumption() {
		return energySummary().total();
	}

	public float getPrivateEVEnergy() {
		return energySummary().privateEV();
	}

	public float getETaxiEnergy() {
		return energySummary().taxi();
	}

	public float getEBusEnergy() {
		return energySummary().bus();
	}

	public int getVehicleCount() {
		return this.vehicleCount;
	}

	public float getMeanSpeed() {
		VehicleSummary summary = vehicleSummary;
		return summary == null ? 0 : summary.meanSpeed();
	}

	public ArrayList<LinkSnapshot> getLinkSnapshots() {
		synchronized (this.links) {
			return new ArrayList<LinkSnapshot>(this.links);
		}
	}

	public boolean isEmpty() {
		boolean linksEmpty;
		synchronized (this.links) {
			linksEmpty = this.links.isEmpty();
		}
		return (this.vehicles.isEmpty() && this.evs_occupied.isEmpty() && this.evs_relocation.isEmpty()
				&& this.evs_charging.isEmpty() && this.evs_attack.isEmpty()
				&& this.evs_private.isEmpty() && this.buses.isEmpty()
				&& linksEmpty);
	}

	public int getTickNumber() {
		return this.tickNumber;
	}
}
