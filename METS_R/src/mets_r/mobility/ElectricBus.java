package mets_r.mobility;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.data.input.OneBusSchedule;
import mets_r.facility.ChargingStation;
import mets_r.facility.Road;
import mets_r.facility.Zone;

/**
 * Electric buses
 * Can be used to represent microtransit if controlled via METS-R HPC
 * 
 * @author Zengxiang Lei, Jiawei Xue
 */

public class ElectricBus extends ElectricVehicle {
	public enum ServiceType { FIXED_ROUTE, MICROTRANSIT }
	private ServiceType serviceType = ServiceType.FIXED_ROUTE;
	public ServiceType getServiceType() { return serviceType; }
	public void setServiceType(ServiceType value) {
		if (value == null) throw new IllegalArgumentException("serviceType is required");
		serviceType = value;
	}
	@Override
	public int getAccessCategory() {
		return serviceType == ServiceType.MICROTRANSIT
				? mets_r.facility.LaneAccessControl.MICROTRANSIT : mets_r.facility.LaneAccessControl.BUS;
	}
	@Override
	public boolean isNonDrivingBusActivity() {
		// Starting the next run at this terminal only advances its stop activity.
		// Keep any pending recovery for admission toward the first actual destination.
		return super.isNonDrivingBusActivity() || (!this.isOnRoad()
				&& this.getState() == Vehicle.BUS_TRIP && this.nextStop == 0
				&& this.getOriginID() == this.getDestID());
	}
	/* Local variables */
	private int routeID;
	private int passNum;
	private int numSeat; // Capacity of the bus.
	private int nextStop; // nextStop =i means the i-th entry of ArrayList<Integer> toVisitZone.
	
	private ArrayList<Integer> stopZones;
	private ArrayList<Road> stopRoads;
	private ArrayList<List<Road>> roadsBwStops;
	// Each entry represents a bus stop (zone) along the bus route.
	// For instance, it is [0,1,2,3,4,5,6,7,8,9,0];
	private HashMap<Integer, Integer> zoneStops; // Reverse table for track the zone in the busStop;
	
	// Timetable variable here, and the next departure time
	private ArrayList<Integer> departureTime;
	
	
	private ArrayList<Queue<Request>> toBoardRequests; // The pickup stop array
	private ArrayList<Queue<Request>> onBoardRequests; // The drop-off stop array
	
	// [x0,x1,x2,x3,x4,x5,x6,x7,x8,x9]. xi means that there are xi passengers having
	// the destination of zone i.
	private double avgPersonMass_; // average mass of a person in kg
	
	/* Public variables */
	// Service metrics are cumulative for the vehicle.
	private int matchedRequests = 0;
	private int matchedPassengers = 0;
	private int pickupRequests = 0;
	private int pickupPassengers = 0;
	private int dropoffRequests = 0;
	private int dropoffPassengers = 0;
	
	// Parameter to show which route has been chosen in eco-routing.
	private int routeChoice = -1;
	

	// Constructor
	public ElectricBus(int routeID, ArrayList<Integer> route, ArrayList<Integer> departureTime) {
		this(routeID, route, departureTime, GlobalVariables.DEFAULT_VEHICLE_LENGTH);
	}

	public ElectricBus(int routeID, ArrayList<Integer> route,
			ArrayList<Integer> departureTime, double length) {
		super(1.2, -2.0, Vehicle.EBUS, Vehicle.NONE_OF_THE_ABOVE, length); // max acc, min dc, and vehicle class
		initializeEVFields(GlobalVariables.BUS_BATTERY, GlobalVariables.BUS_MASS,
				GlobalVariables.BUS_METERS_PER_KWH, GlobalVariables.BUS_RECHARGE_LEVEL_LOW,
				GlobalVariables.BUS_RECHARGE_LEVEL_HIGH);
		this.routeID = routeID;
		this.stopZones = new ArrayList<Integer>(route);
		// Add stop Roads
		this.stopRoads = new ArrayList<Road>();
		for(int zid: this.stopZones) {
			Zone z = ContextCreator.getZoneContext().get(zid);
			Integer closestRoadID = z.getClosestRoad(false);
			if (closestRoadID == null) {
				ContextCreator.logger.error("ElectricBus constructor: zone " + zid + " has no reachable destination road.");
				this.stopRoads.add(null);
				continue;
			}
			this.stopRoads.add(ContextCreator.getRoadContext().get(closestRoadID));
		}
		this.zoneStops = new HashMap<Integer, Integer>();
		for (int i = 0; i < this.stopZones.size(); i++) {
			zoneStops.put(this.stopZones.get(i), i);
		}
		this.departureTime = departureTime == null
				? new ArrayList<Integer>()
				: new ArrayList<Integer>(departureTime);
		this.toBoardRequests = new ArrayList<Queue<Request>>();
		for (int i = 0; i < this.stopZones.size(); i++) {
			this.toBoardRequests.add(new LinkedList<Request>());
		}
		this.onBoardRequests = new ArrayList<Queue<Request>>();
		for (int i = 0; i < this.stopZones.size(); i++) {
			this.onBoardRequests.add(new LinkedList<Request>());
		}
		this.passNum = 0;
		this.nextStop = 0;
		this.numSeat = 40;
		this.avgPersonMass_ = 60.0;
		if (this.routeID >= 0) {
			this.setState(Vehicle.BUS_TRIP);
		}
	}

	/**
	 * Scheduled paths must survive the off-road queue between bus stops.
	 * Vehicle invokes this hook after road admission, when updateRoute can
	 * safely use the current road and lane again.
	 */
	@Override
	public void rerouteAndSetNextRoad() {
		if (!this.applyScheduledRoute()) {
			super.rerouteAndSetNextRoad();
		}
	}

	private boolean applyScheduledRoute() {
		int segmentIndex = this.nextStop - 1;
		if (this.onChargingRoute_ || this.getState() != Vehicle.BUS_TRIP
				|| this.roadsBwStops == null || segmentIndex < 0
				|| segmentIndex >= this.roadsBwStops.size() || this.getRoad() == null) {
			return false;
		}
		List<Road> scheduled = this.roadsBwStops.get(segmentIndex);
		if (scheduled == null || scheduled.isEmpty()
				|| scheduled.get(scheduled.size() - 1) == null
				|| scheduled.get(scheduled.size() - 1).getID() != this.getDestRoad()) {
			return false;
		}
		int start = scheduled.indexOf(this.getRoad());
		if (start < 0) {
			// For example, a bus returning from a charger may need dynamic
			// routing before it rejoins its scheduled corridor.
			return false;
		}
		// Traversal consumes roadPath. Never give it the schedule's list or
		// its subList view: later departures must retain the complete segment.
		return this.updateRoute(new ArrayList<Road>(scheduled.subList(start, scheduled.size())));
	}

	// UpdateBatteryLevel
	@Override
	public void updateBatteryLevel() {
		if (this.routeID >= 0) {
			double tickEnergy = calculateEnergy(); // the energy consumption(kWh) for this tick
			applyTickEnergy(tickEnergy);
		} else {
			this.tickConsume = 0.0;
		}
	}
	
	@Override
	public int decideChargerType() {
		return ChargingStation.BUS;
	}

	private int scheduledDepartureTime(int stopIndex) {
		if (this.departureTime == null || this.departureTime.isEmpty()) {
			return (int) ContextCreator.getNextTick();
		}
		int safeIndex = Math.max(0, Math.min(stopIndex, this.departureTime.size() - 1));
		return this.departureTime.get(safeIndex);
	}
	
	@Override
	// Find the closest charging station with specific charger type and update the activity plan
	public void goCharging(int chargerType) {
		// Sanity check
		int current_dest_zone = this.getDestID();
		int current_dest_road = this.getDestRoad();
		if(current_dest_zone < 0) { // vehicle is heading to the charging station already
			ContextCreator.logger.warn("Vehicle " + this.getID() + " is already on route to charging.");
			return;
		}
		
		// Add a charging activity
		ChargingStation cs = ContextCreator.getCityContext().findNearestChargingStation(this.getCurrentCoord(),
				chargerType);
		if(cs == null && chargerType == ChargingStation.L3) {
			cs = ContextCreator.getCityContext().findNearestChargingStation(this.getCurrentCoord(),
						ChargingStation.L2);
		}
		
		if(cs != null) {
			this.onChargingRoute_ = true;
			this.setState(Vehicle.CHARGING_TRIP);
			this.addPlan(cs.getID(), cs.getClosestRoad(true), ContextCreator.getNextTick());
			this.setNextPlan();
			this.addPlan(current_dest_zone, current_dest_road, ContextCreator.getNextTick());
			this.departure();
			ContextCreator.logger.debug("Vehicle " + this.getID() + " is on route to charging.");
		}
		
		else {
			ContextCreator.logger.warn("Vehicle " + this.getID() + " cannot find charging station at coordinate: " + this.getCurrentCoord());
		}
	}
	
	// The setReachDest() function applies for three cases:
	// Case 1: arrive at the charging station.
	// Case 2: arrive at the start bus stop, and then go the charging station
	// Case 3: (arrive at the other bus stop), or (arrive at the start bus stop and
	// continue to move)
	@Override
	public void reachDest() {
		if (onChargingRoute_) {
			String formated_msg = ContextCreator.getCurrentTick() + "," + this.getID() + "," + this.getRouteID()
					+ ",4," + this.getOriginID() + "," + this.getDestID() + "," + this.getAccummulatedDistance() + ","
					+ this.getDepTime() + "," + this.getTripConsume() + ",-1" + "," + this.getPassNum() + ","
					+ this.getMatchedRequests() + "," + this.getMatchedPassengers() + ","
					+ this.getPickupRequests() + "," + this.getPickupPassengers() + ","
					+ this.getDropoffRequests() + "," + this.getDropoffPassengers() + "\r\n";
			if (ContextCreator.agg_logger != null) {
				try {
					ContextCreator.agg_logger.bus_logger.write(formated_msg);
				} catch (IOException e) {
					e.printStackTrace();
				}
			}
			super.reachDestButNotLeave(); 
			super.leaveNetwork(); // remove the bus from the network
			ContextCreator.logger.debug("Bus arriving at charging station:" + this.getID());
			ChargingStation cs = ContextCreator.getChargingStationContext().get(this.getDestID());
			cs.receiveBus(this);
			this.tripConsume = 0;
		} else {
			// drop off passengers at the stop
			if (this.getRouteID() >= 0) {
				String formated_msg = ContextCreator.getCurrentTick() + "," + this.getID() + ","
						+ this.getRouteID() + ",3," + this.getOriginID() + "," + this.getDestID() + ","
						+ this.getAccummulatedDistance() + "," + this.getDepTime() + "," + this.getTripConsume() + ","
						+ this.routeChoice + "," + this.getPassNum() + ","
						+ this.getMatchedRequests() + "," + this.getMatchedPassengers() + ","
						+ this.getPickupRequests() + "," + this.getPickupPassengers() + ","
						+ this.getDropoffRequests() + "," + this.getDropoffPassengers() + "\r\n";
				if (ContextCreator.agg_logger != null) {
					try {
						ContextCreator.agg_logger.bus_logger.write(formated_msg);
					} catch (IOException e) {
						e.printStackTrace();
					}
				}
			}
			this.tripConsume = 0;
			ContextCreator.logger.debug("Bus arriving at bus stop: " + nextStop);
	
			// Passenger drop off
			int delay = this.dropOffPassenger(nextStop % this.stopZones.size());
			super.reachDestButNotLeave(); // Update the vehicle status
			// Decide the next step
			if (nextStop == stopZones.size() || this.routeID == -1) { // arrive at the last stop
				if(this.routeID != -1) ContextCreator.bus_schedule.finishSchedule(this.routeID);
				this.routeID = -1; // Clear the previous route ID
				for(Queue<Request> ps: this.toBoardRequests) {
					for(Request unserved_pass: ps) {
						String formated_msg = ContextCreator.getCurrentTick() + "," + unserved_pass.getID() + ","
								+ unserved_pass.getOriginZone() + "," + unserved_pass.getDestZone() + ","
								+ unserved_pass.getNumPeople() + "," + unserved_pass.generationTime + ","
								+ unserved_pass.matchedTime + "," + -1 + ","
								+ -1 + "," + this.getID() + "," + this.getVehicleClass() + "\r\n";
						if (ContextCreator.agg_logger != null) {
							try {
								ContextCreator.agg_logger.request_logger.write(formated_msg);
							} catch (IOException e) {
								e.printStackTrace();
							}
						}
					}
				}
				
				if (batteryLevel <= lowerBatteryRechargeLevel_) {
					this.goCharging(ChargingStation.BUS);
				} else if (GlobalVariables.PROACTIVE_CHARGING && batteryLevel <= higherBatteryRechargeLevel_
						&& !ContextCreator.bus_schedule.hasSchedule(this.stopZones.get(0))) {
					this.goCharging(ChargingStation.BUS);
			} else {
				// Capture the return delay while the completed road is still attached.
				// A timetable layover consumes this fixed delay even if no run is ready yet.
				this.prepareRecoveryAtArrival();
				ContextCreator.bus_schedule.popSchedule(this.stopZones.get(0), this);
				super.leaveNetwork();
				// stopRoads is null when popSchedule found no pending schedule and called
				// updateSchedule(null); in that case the bus stays idle rather than departing.
				if (stopRoads != null) {
					int departTick = Math.max((int) ContextCreator.getNextTick() + delay,
							this.scheduledDepartureTime(nextStop));
					this.addPlan(stopZones.get(nextStop),
							stopRoads.get(nextStop).getID(),
							departTick);
					this.setNextPlan();
					this.setState(Vehicle.BUS_TRIP);
					this.departure(stopRoads.get(nextStop));
				}
			}
			} else {
				// Passengers get on board
				Zone arrivedZone = ContextCreator.getZoneContext().get(this.stopZones.get(this.nextStop));
				if (arrivedZone != null) {
					delay = Math.max(arrivedZone.servePassengerByBus(this), delay);
				} else {
					ContextCreator.logger.warn("Bus " + this.ID + " arrived at missing zone "
							+ this.stopZones.get(this.nextStop) + "; continuing without boarding.");
				}
				Queue<Request> boardingRequests = this.toBoardRequests.get(this.nextStop);
				for(Request p: boardingRequests) {
					this.pickUpMatchedPassenger(p);
				}
				boardingRequests.clear();
				
				this.nextStop ++;
				
				// Head to the next Stop
				int destZoneID = stopZones.get(nextStop % stopZones.size());
				Road destRoad = stopRoads.get(nextStop % stopZones.size());
				if (destRoad == null) {
					ContextCreator.logger.warn("Bus " + this.ID + " cannot depart to zone " + destZoneID
							+ " because the destination road is null.");
					return;
				}
				int departTick = Math.max((int) ContextCreator.getNextTick() + delay,
						this.scheduledDepartureTime(nextStop - 1));
				this.addPlan(destZoneID, destRoad.getID(),
						departTick);
				this.setNextPlan();
				this.setState(Vehicle.BUS_TRIP);
				// Depart on the scheduled origin road, including when currently queued.
				// The routing hook applies the path after native road admission.
				this.departure(stopRoads.get(nextStop - 1));
				
			}
			ContextCreator.logger.debug("Bus " + this.ID + " has arrive the next station: " + nextStop);
		}
	}
	
	
	// To add delay in boarding or taking off the bus, modify the following functions
	public int pickUpPassenger(Request p) {
		return this.pickUpPassenger(p, false);
	}

	public int pickUpMatchedPassenger(Request p) {
		return this.pickUpPassenger(p, true);
	}

	private int pickUpPassenger(Request p, boolean alreadyMatched) {
		if (p == null) {
			return 0;
		}
		this.onBoardRequests.get(this.zoneStops.get(p.getDestZone())).add(p);
		p.pickupTime = ContextCreator.getCurrentTick();
		if (!alreadyMatched) {
			this.recordPassengerMatch(p);
		}
		this.pickupRequests += 1;
		this.pickupPassengers += p.getNumPeople();
		Zone pickupZone = ContextCreator.getZoneContext().get(p.getOriginZone());
		if (pickupZone != null) {
			pickupZone.busPickedUpRequest += 1;
			pickupZone.busPickedUpPassengers += p.getNumPeople();
		}
		this.passNum = this.getPassNum() + p.getNumPeople();
		if(this.passNum > this.numSeat) {
			ContextCreator.logger.error("Bus " + this.getID() + " has " + this.passNum + " passengers which exceed its capacity " + this.numSeat);
		}
		return 0;
	}
	
	public int dropOffPassenger(int stopIndex) {
		Queue<Request> arrivingRequests = this.onBoardRequests.get(stopIndex);
		Zone arrivedZone = ContextCreator.getZoneContext().get(this.stopZones.get(stopIndex));
		for(Request arrived_request: arrivingRequests) {
			this.passNum = this.passNum - arrived_request.getNumPeople();
			this.recordPassengerDropoff(arrived_request);
			if (arrivedZone != null) {
				arrivedZone.busServedRequest += 1;
				arrivedZone.busServedPassengers += arrived_request.getNumPeople();
			}
			if(arrived_request.lenOfActivity() >= 2){
				// generate a pass and add it to the corresponding zone
				arrived_request.moveToNextActivity();
				if (arrivedZone != null) {
					arrivedZone.insertTaxiPass(arrived_request);
				}
			}
			else {
				arrived_request.arriveTIme = ContextCreator.getCurrentTick();
				// Log the request information here
				String formated_msg = ContextCreator.getCurrentTick() + "," + arrived_request.getID() + ","
						+ arrived_request.getOriginZone() + "," + arrived_request.getDestZone() + ","
						+ arrived_request.getNumPeople() + "," + arrived_request.generationTime + ","
						+ arrived_request.matchedTime + "," + arrived_request.pickupTime + ","
						+ arrived_request.arriveTIme + "," + this.getID() + "," + this.getVehicleClass() + "\r\n";
				if (ContextCreator.agg_logger != null) {
					try {
						ContextCreator.agg_logger.request_logger.write(formated_msg);
					} catch (IOException e) {
						e.printStackTrace();
					}
				}
			}
		}
		arrivingRequests.clear();
		return 0;
	}
	
	private int servableBoardStopIndex(Request p) {
		if (p == null || this.routeID < 0 || this.stopZones == null || this.toBoardRequests == null) {
			return -1;
		}
		int startIndex = Math.max(0, this.getNextStopIndex() - 1);
		for (int originIndex = startIndex; originIndex < this.stopZones.size(); originIndex++) {
			if (!this.stopZones.get(originIndex).equals(p.getOriginZone())) continue;
			for (int destIndex = originIndex + 1; destIndex < this.stopZones.size(); destIndex++) {
				if (this.stopZones.get(destIndex).equals(p.getDestZone())) {
					return originIndex;
				}
			}
		}
		return -1;
	}

	public boolean servable(Request p) {
		return servableBoardStopIndex(p) >= 0;
	}

	public boolean addToBoardPass(Request p) {
		int originStopIndex = servableBoardStopIndex(p);
		if (originStopIndex >= 0) {
			this.toBoardRequests.get(originStopIndex).add(p);
			this.recordPassengerMatch(p);
			return true;
		}
		return false;
	}

	private void recordPassengerMatch(Request request) {
		if (request == null) {
			return;
		}
		this.matchedRequests += 1;
		this.matchedPassengers += request.getNumPeople();
	}

	private void recordPassengerDropoff(Request request) {
		if (request == null) {
			return;
		}
		this.dropoffRequests += 1;
		this.dropoffPassengers += request.getNumPeople();
	}

	public int getPassNum() {
		return this.passNum;
	}

	public int getNextStopIndex() {
		return this.nextStop;
	}
	
	public int getCurrentStop() {
		return this.nextStop - 1;
	}

	public int getRouteID() {
		return this.routeID;
	}

	public String getRouteName() {
		if (ContextCreator.bus_schedule == null) {
			return null;
		}
		return ContextCreator.bus_schedule.getRouteName(this.routeID);
	}

	@Override
	public double getMass() {
		return mass + passNum * avgPersonMass_;
	}

	@Override
	protected double defaultEnergyFrontalArea() {
		return GlobalVariables.BUS_ENERGY_FRONTAL_AREA;
	}

	@Override
	protected double defaultEnergyDragCoefficient() {
		return GlobalVariables.BUS_ENERGY_DRAG_COEFFICIENT;
	}

	@Override
	protected double defaultEnergyAuxiliaryPower() {
		return GlobalVariables.BUS_ENERGY_AUXILIARY_POWER;
	}

	@Override
	public void finishCharging(Integer chargerID, String chargerType) {
		String formated_msg = ContextCreator.getCurrentTick() + "," + chargerID + "," + this.getID() + ","
				+ this.getVehicleClass() + "," + chargerType + "," + this.chargingWaitingTime + ","
				+ this.chargingTime + "," + this.initialChargingState + "\r\n";
		if (ContextCreator.agg_logger != null) {
			try {
				ContextCreator.agg_logger.charger_logger.write(formated_msg);
			} catch (IOException e) {
				e.printStackTrace();
			}
		}
		this.chargingWaitingTime = 0;
		this.chargingTime = 0;

		this.onChargingRoute_ = false;
		this.setNextPlan();
		this.setState(Vehicle.BUS_TRIP);
		this.departure(ContextCreator.getChargingStationContext().get(chargerID).getClosestRoad(false));
	}
	
	public int remainingCapacity() {
		return this.numSeat - this.passNum;
	}
	
	// return the list of stops (Zones) to be visited by this bus
	public List<Integer> getBusStops(){
		return new ArrayList<Integer>(this.stopZones);
	}
	
	// Change the entire route
	public void updateSchedule(OneBusSchedule obs) {
		if (obs == null) {
			this.routeID = -1;
			this.stopZones = new ArrayList<Integer>(Arrays.asList(this.stopZones.get(this.stopZones.size()-1)));
			this.departureTime = new ArrayList<Integer>(Arrays.asList((int) (ContextCreator.getCurrentTick() + 60/GlobalVariables.SIMULATION_STEP_SIZE)));
			this.stopRoads = null;
			this.roadsBwStops = null;
			this.setState(Vehicle.PARKING);
		} else {
			this.routeID = obs.routeID;
			this.stopZones = obs.stopZones; 
			this.stopRoads = obs.stopRoads;
			this.roadsBwStops = obs.pathBetweenStops;
			this.zoneStops = new HashMap<Integer, Integer>();
			for (int i = 0; i < this.stopZones.size(); i++) {
				this.zoneStops.put(this.stopZones.get(i), i);
			}
			this.departureTime = obs.departureTime;
			this.setState(Vehicle.BUS_TRIP);
		}
		this.nextStop = 0;

		this.toBoardRequests = new ArrayList<Queue<Request>>();
		for (int i = 0; i < this.stopZones.size(); i++) {
			this.toBoardRequests.add(new LinkedList<Request>());
		}
		this.onBoardRequests = new ArrayList<Queue<Request>>();
		for (int i = 0; i < this.stopZones.size(); i++) {
			this.onBoardRequests.add(new LinkedList<Request>());
		}
		
		this.passNum = 0;
	}
	
	public boolean insertStop(int zoneID, Road r, int stopInd) {
		if(stopInd == 0 || stopInd + 1 == this.stopRoads.size() || stopInd < this.getCurrentStop()) {
			ContextCreator.logger.warn("Invalid stop index for inserting new stops!");
			return false;
		}
		else {
			this.stopZones.add(stopInd, zoneID);
			this.stopRoads.add(stopInd, r);
			if(this.roadsBwStops != null) {
				this.roadsBwStops.remove(stopInd);
				this.roadsBwStops.add(stopInd, null);
				this.roadsBwStops.add(stopInd, null);
			}
			return true;
		}
	}
	
	public boolean removeStop(int stopInd) {
		if(stopInd == 0 || stopInd + 1 == this.stopRoads.size() || stopInd < this.getCurrentStop()) {
			ContextCreator.logger.warn("Invalid stop index for removing stops!");
			return false;
		}
		else {
			this.stopZones.remove(stopInd);
			this.stopRoads.remove(stopInd);
			if(this.roadsBwStops != null) {
				this.roadsBwStops.remove(stopInd);
				this.roadsBwStops.remove(stopInd);
				this.roadsBwStops.add(stopInd, null);
			}
			return true;
		}
	}
	
	/* Getters and setters for save/load support */
	public ArrayList<Integer> getStopZones() { return this.stopZones; }
	public ArrayList<Integer> getDepartureTimes() { return this.departureTime; }
	public int getNextStop() { return this.nextStop; }
	public void setNextStop(int v) { this.nextStop = v; }
	public void setPassNum(int v) { this.passNum = v; }
	public int getMatchedRequests() { return this.matchedRequests; }
	public void setMatchedRequests(int v) { this.matchedRequests = v; }
	public int getMatchedPassengers() { return this.matchedPassengers; }
	public void setMatchedPassengers(int v) { this.matchedPassengers = v; }
	public int getPickupRequests() { return this.pickupRequests; }
	public void setPickupRequests(int v) { this.pickupRequests = v; }
	public int getPickupPassengers() { return this.pickupPassengers; }
	public void setPickupPassengers(int v) { this.pickupPassengers = v; }
	public int getDropoffRequests() { return this.dropoffRequests; }
	public void setDropoffRequests(int v) { this.dropoffRequests = v; }
	public int getDropoffPassengers() { return this.dropoffPassengers; }
	public void setDropoffPassengers(int v) { this.dropoffPassengers = v; }
	public ArrayList<Queue<Request>> getToBoardRequests() { return this.toBoardRequests; }
	public ArrayList<Queue<Request>> getOnBoardRequests() { return this.onBoardRequests; }
}
