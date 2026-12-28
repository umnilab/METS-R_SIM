package mets_r.data.output;

/** Taxi movement, energy and passenger service counts captured at one tick. */
public class ETaxiSnapshot {
	// --- Public fields ---

	public final int id;
	public final double prev_x; // The X-axis (longitude) position of the vehicle in the previous epoch
	public final double prev_y; // The Y-axis (latitude) position of the vehicle in the previous epoch
	public final double x;
	public final double y;
	public final double bearing;
	public final double speed;
	public final int origin_id;
	public final int dest_id;
	public final double batteryLevel;
	public final double totalConsumption;
	public final int roadID;
	public final int vehicleClass;

	// Requests and passengers are counted separately for shared trips.
	public final int matchedRequests;
	public final int matchedPassengers;
	public final int pickupRequests;
	public final int pickupPassengers;
	public final int dropoffRequests;
	public final int dropoffPassengers;

	public ETaxiSnapshot(int id, double prev_x, double prev_y, double x, double y, double bearing, double speed, int origin_id, int dest_id,
			int nearlyArrived, int vehicleClass, double batteryLevel, double energyConsumption, int roadID,
			int matchedPassengers) throws Throwable {
		this(id, prev_x, prev_y, x, y, bearing, speed, origin_id, dest_id,
				nearlyArrived, vehicleClass, batteryLevel, energyConsumption, roadID,
				0, matchedPassengers, 0, 0, 0, 0);
	}

	public ETaxiSnapshot(int id, double prev_x, double prev_y, double x, double y, double bearing, double speed, int origin_id, int dest_id,
			int nearlyArrived, int vehicleClass, double batteryLevel, double energyConsumption, int roadID,
			int matchedRequests, int matchedPassengers, int pickupRequests, int pickupPassengers,
			int dropoffRequests, int dropoffPassengers) throws Throwable {
		if (id < 0) {
			throw new Exception("Vehicle ID cannot be negative.");
		}
		if (Double.isNaN(x) || Double.isInfinite(x)) {
			throw new NumberFormatException("X-axis value is invalid.");
		}
		if (Double.isNaN(y) || Double.isInfinite(y)) {
			throw new NumberFormatException("Y-axis value is invalid.");
		}
		if (Double.isNaN(speed) || Double.isInfinite(speed)) {
			throw new NumberFormatException("Speed value is invalid.");
		}

		// Store the values in the object
		this.id = id;
		this.prev_x =  prev_x;
		this.prev_y =  prev_y;
		this.x =  x;
		this.y =  y;
		this.bearing = bearing;
		this.speed = speed;
		this.origin_id = origin_id;
		this.dest_id = dest_id;
		this.batteryLevel =  batteryLevel;
		this.totalConsumption =  energyConsumption;
		this.roadID = roadID;
		this.vehicleClass = vehicleClass;
		this.matchedRequests = matchedRequests;
		this.matchedPassengers = matchedPassengers;
		this.pickupRequests = pickupRequests;
		this.pickupPassengers = pickupPassengers;
		this.dropoffRequests = dropoffRequests;
		this.dropoffPassengers = dropoffPassengers;
	}

	// --- Identity, road and trip endpoints ---

	public int getId() {
		return this.id;
	}

	public int getVehicleClass() {
		return this.vehicleClass;
	}

	public int getRoadID() {
		return this.roadID;
	}

	public int getOriginID() {
		return this.origin_id;
	}

	public int getDestID() {
		return this.dest_id;
	}

	// --- Position, speed and energy ---

	public double getPrevX() {
		return this.prev_x;
	}

	public double getPrevY() {
		return this.prev_y;
	}

	public double getX() {
		return this.x;
	}

	public double getY() {
		return this.y;
	}

	public double getBearing() {
		return this.bearing;
	}

	public double getSpeed() {
		return this.speed;
	}

	public double getBatteryLevel() {
		return this.batteryLevel;
	}

	public double getTotalEnergyConsumption() {
		return this.totalConsumption;
	}

	// --- Service totals ---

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
}
