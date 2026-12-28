package mets_r.data.input;

import java.util.ArrayList;
import java.util.List;

import mets_r.facility.Road;

/** One departure with its own copies of the stop and path lists. Roads refer to the live network. */
public class OneBusSchedule {
	public Integer routeID;
	public ArrayList<Integer> stopZones; // List of zone ID
	
	public ArrayList<Integer> departureTime;
	public ArrayList<Road> stopRoads; // List of road
	public ArrayList<List<Road>> pathBetweenStops; // A null path list selects routing at departure.
	
	public OneBusSchedule(int routeID, ArrayList<Integer> stopZones, ArrayList<Integer> departureTime, ArrayList<Road> stopRoads) {
		this(routeID, stopZones, departureTime, stopRoads, null);
	}
	
	public OneBusSchedule(int routeID, ArrayList<Integer> stopZones, ArrayList<Integer> departureTime, ArrayList<Road> stopRoads, ArrayList<List<Road>> routesBetweenStops) {
		this.routeID = routeID;
		this.stopZones = new ArrayList<>(stopZones);
		this.departureTime = new ArrayList<>(departureTime);

		this.stopRoads = new ArrayList<>();
		for (Road road : stopRoads) {
			this.stopRoads.add(road);
		}

		if (routesBetweenStops != null) {
			this.pathBetweenStops = new ArrayList<>();
			for (List<Road> segment : routesBetweenStops) {
				List<Road> copiedSegment = new ArrayList<>();
				for (Road road : segment) {
					copiedSegment.add(road);
				}
				this.pathBetweenStops.add(copiedSegment);
			}
		} else {
			this.pathBetweenStops = null;
		}
	}
}
