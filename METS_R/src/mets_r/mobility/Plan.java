package mets_r.mobility;

/** One scheduled trip with a destination zone, destination road and departure time. */
public class Plan { 
	private Integer destZoneID; // ID of the destination zone
	private int destRoadID; // ID of the destination road
	private double departure_time; // Departure time

	public Plan(int dest_id, int road_id, double d) {
		this.destZoneID = dest_id;
		this.destRoadID = road_id;
		this.departure_time = d;
	}

	public int getDestZoneID() {
		return destZoneID;
	}

	public int getDestRoadID() {
		return destRoadID;
	}

	public double getDepartureTime() {
		return departure_time;
	}
}