package mets_r.mobility;


/**
 * Trip plan 
 * 
 * @author: Zengxiang Lei
 **/

public class Plan { 
	private Integer destZoneID; // ID of the destination zone
	private int destRoadID; // ID of the destination road
	private double departure_time; // Departure time

	public Plan(int dest_id, int road_id, double d) {
		this.destZoneID = dest_id;
		this.destRoadID = road_id;
		this.departure_time = d;
	}
	
	public double getDepartureTime() {
		return departure_time;
	}

	public int getDestZoneID() {
		return destZoneID;
	}
	
	public int getDestRoadID() {
		return destRoadID;
	}
}