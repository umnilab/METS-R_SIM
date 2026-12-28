package mets_r.data.output;

import mets_r.mobility.Vehicle;

/** Vehicle pose and trip endpoints for trajectory playback. Adapted from A-RESCUE. */
public class VehicleSnapshot {
	// --- Public fields ---

	public final int id;
	public final double prev_x; //The X-axis (longitude) position of the vehicle in the previous epoch
	public final double prev_y; //The Y-axis (latitude) position of the vehicle in the previous epoch
	public final double x;
	public final double y;
	public final double bearing;
	public final double speed;
	public final double originX;
	public final double originY;
	public final double destX;
	public final double destY;
	public final int vehicleClass;
	public final int roadID;

	public VehicleSnapshot(int id, double prev_x, double prev_y, double x, double y, double bearing, double speed, double originX,
			double originY, double destX, double destY, int vehicleClass, int roadID)
			throws Throwable {
		if (Double.isNaN(originX) || Double.isInfinite(originX)) throw new NumberFormatException("Original X-axis value is invalid.");
		if (Double.isNaN(originY) || Double.isInfinite(originY)) throw new NumberFormatException("Original Y-axis value is invalid.");
		if (Double.isNaN(destX) || Double.isInfinite(destX)) throw new NumberFormatException("Dest X-axis value is invalid.");
		if (Double.isNaN(destY) || Double.isInfinite(destY)) throw new NumberFormatException("Dest Y-axis value is invalid.");
		if (id < 0) throw new Exception("Vehicle ID cannot be negative.");
		if (Double.isNaN(x) || Double.isInfinite(x)) throw new NumberFormatException("X-axis value is invalid.");
		if (Double.isNaN(y) || Double.isInfinite(y)) throw new NumberFormatException("Y-axis value is invalid.");
		if (Double.isNaN(speed) || Double.isInfinite(speed)) throw new NumberFormatException("Speed value is invalid.");
		// Store the values in the object
		this.id = id;
		this.prev_x = prev_x;
		this.prev_y = prev_y;
		this.x = x;
		this.y = y;
		this.bearing = bearing;
		this.speed = speed;
		this.originX = originX;
		this.originY = originY;
		this.destX = destX;
		this.destY = destY;
		this.vehicleClass = vehicleClass;
		this.roadID = roadID;
	}

	// --- Vehicle and road identifiers ---

	public int getId() {
		return this.id;
	}

	public int getvehicleClass() {
		return this.vehicleClass;
	}

	public int getRoadID() {
		return this.roadID;
	}

	// --- Previous and current pose ---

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

	// --- Trip endpoints ---

	public double getOriginX() {
		return this.originX;
	}

	public double getOriginY() {
		return this.originY;
	}

	public double getDestX() {
		return this.destX;
	}

	public double getDestY() {
		return this.destY;
	}
}
