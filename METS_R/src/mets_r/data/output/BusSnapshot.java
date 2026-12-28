package mets_r.data.output;

import java.util.ArrayList;
import java.util.List;

/** Bus position, assigned route and cumulative service totals for one tick. Adapted from A-RESCUE. */
public class BusSnapshot {
	// --- Public fields ---

	public final int id;
	public final int routeID;
	public final String routeName;
	public final ArrayList<Integer> stopZones;
	public final int roadID;

	// Previous and current positions, motion and energy
	public final double prev_x;
	public final double prev_y;
	public final double x;
	public final double y;
	public final double bearing;
	public final double speed;
	public final double acc;
	public final double batteryLevel;
	public final double totalConsumption;

	// Cumulative request and passenger counts
	public final int matchedRequests;
	public final int matchedPassengers;
	public final int pickupRequests;
	public final int pickupPassengers;
	public final int dropoffRequests;
	public final int dropoffPassengers;

	// --- Construction ---

	/** Compatibility constructor for callers that supply only the number of matched passengers. */
	public BusSnapshot(int id, int route_id, double prev_x, double prev_y, double x, double y, double bearing, double speed, double acc,
			double batteryLevel, double energyConsumption, int roadID, int matchedPassengers) throws Throwable {
		this(id, route_id, prev_x, prev_y, x, y, bearing, speed, acc, batteryLevel,
				energyConsumption, roadID, 0, matchedPassengers, 0, 0, 0, 0, null, null);
	}

	/** Copy the stop sequence so later route edits cannot change this tick. */
	public BusSnapshot(int id, int route_id, double prev_x, double prev_y, double x, double y, double bearing, double speed, double acc,
			double batteryLevel, double energyConsumption, int roadID, int matchedRequests, int matchedPassengers,
			int pickupRequests, int pickupPassengers, int dropoffRequests, int dropoffPassengers,
			String routeName, List<Integer> stopZones) throws Throwable {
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

		if (Double.isNaN(acc) || Double.isInfinite(acc)) {
			throw new NumberFormatException("Acc value is invalid.");
		}

		// store the values in the object
		this.id = id;
		this.routeID = route_id;
		this.routeName = routeName;
		this.stopZones = stopZones == null ? new ArrayList<Integer>() : new ArrayList<Integer>(stopZones);
		this.prev_x = prev_x;
		this.prev_y = prev_y;
		this.x = x;
		this.y = y;
		this.bearing = bearing;
		this.acc = acc;
		this.speed = speed;
		this.batteryLevel = batteryLevel;
		this.totalConsumption = energyConsumption;
		this.matchedRequests = matchedRequests;
		this.matchedPassengers = matchedPassengers;
		this.roadID = roadID;
		this.pickupRequests = pickupRequests;
		this.pickupPassengers = pickupPassengers;
		this.dropoffRequests = dropoffRequests;
		this.dropoffPassengers = dropoffPassengers;
	}

	// --- Vehicle and route ---

	public int getId() {
		return this.id;
	}

	public String getRouteID() {
		return Integer.toString(this.routeID);
	}

	public String getRouteName() {
		return this.routeName;
	}

	public ArrayList<Integer> getStopZones() {
		return new ArrayList<Integer>(this.stopZones);
	}

	public int getRoadID() {
		return this.roadID;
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
