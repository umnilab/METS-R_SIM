package mets_r.mobility;

import java.io.IOException;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import mets_r.ContextCreator;
import mets_r.data.output.AggregatedLogger;
import mets_r.data.output.AggregatedLogger.RequestStatus;
import mets_r.GlobalVariables;
import mets_r.behavior.Behaviors;
import mets_r.behavior.ChargingVehicleBehavior;
import mets_r.facility.ChargingStation;
import mets_r.facility.Road;
import mets_r.facility.Zone;
import mets_r.routing.RouteContext;
import mets_r.communication.SimulationEventJournal;

/** Handles taxi assignments, passenger trips and the return to available service. */
public class ElectricTaxi extends ElectricVehicle {
	// --- Constants ---

	private static final int MAX_PASSENGERS = 4;
	private static final int RESERVED_ZONE_PARKING = -2;

	// --- Private fields ---

	private int passNum; // no of people inside the vehicle
	private double avgPersonMass_; // average mass of a person in lbs

	private int cruisingTime_;

	private Queue<Request> toBoardRequests;
	private Queue<Request> onBoardRequests;
	private int currentZone;

	// A single request may account for several passengers.
	private int matchedRequests = 0;
	private int matchedPassengers = 0;
	private int pickupRequests = 0;
	private int pickupPassengers = 0;
	private int dropoffRequests = 0;
	private int dropoffPassengers = 0;

	// --- Public fields ---

	// Selected route for eco-routing.
	public int routeChoice = -1;

	// --- Construction, location and occupancy ---

	public ElectricTaxi() {
		this(GlobalVariables.DEFAULT_VEHICLE_LENGTH);
	}

	public ElectricTaxi(double length) {
		super(Vehicle.ETAXI, Vehicle.NONE_OF_THE_ABOVE, length);
		initializeEVFields(GlobalVariables.TAXI_BATTERY, GlobalVariables.TAXI_MASS,
				GlobalVariables.TAXI_METERS_PER_KWH, GlobalVariables.TAXI_RECHARGE_LEVEL_LOW,
				GlobalVariables.TAXI_RECHARGE_LEVEL_HIGH);
		this.passNum = 0;
		this.cruisingTime_ = 0;
		this.avgPersonMass_ = 60; // kg
		this.toBoardRequests = new LinkedList<Request>();
		this.onBoardRequests = new LinkedList<Request>();
	}

	public int getCurrentZone() {
		return this.currentZone;
	}

	public void setCurrentZone(int currentZone) {
		this.currentZone = currentZone;
	}

	public int getPassNum() {
		return passNum;
	}

	public int remainingCapacity() {
		return Math.max(0, MAX_PASSENGERS - this.passNum);
	}

	@Override
	public double getMass() {
		return mass + passNum * avgPersonMass_;
	}

	@Override
	protected boolean endsAtRoadEntry() {
		return this.getState() == Vehicle.PICKUP_TRIP && !this.onChargingRoute_;
	}

	// --- Arrival and next activity ---
	// The current trip state determines whether to board, drop off, park or continue to a charger.

	@Override
	public void reachDest() {
		// Check if the vehicle was on a charging route
		if (this.onChargingRoute_ || this.getDestID() < 0) {
			String formated_msg = ContextCreator.getCurrentTick() + "," + this.getID() + ",4,"
					+ this.getOriginID() + "," + this.getDestID() + "," + this.getOriginRoad() + ","
					+ this.getDestRoad() + "," + this.getAccummulatedDistance() + ","
					+ this.getDepTime() + "," + this.getTripConsume() + ",-1" + "," + this.getPassNum() + ","
					+ this.getMatchedRequests() + "," + this.getMatchedPassengers() + ","
					+ this.getPickupRequests() + "," + this.getPickupPassengers() + ","
					+ this.getDropoffRequests() + "," + this.getDropoffPassengers() + "\r\n";
			if (ContextCreator.agg_logger != null) {
				try {
					ContextCreator.agg_logger.ev_logger.write(formated_msg);
				} catch (IOException e) {
					e.printStackTrace();
				}
			}
			super.reachDestButNotLeave();
			super.leaveNetwork(); // remove from the network
			// Add to the charging station
			ChargingStation cs = ContextCreator.getChargingStationContext().get(this.getDestID());
			cs.receiveEV(this);
			this.tripConsume = 0;
		} else {
			// Log the trip consume here
			if(this.getAccummulatedDistance() > 0) {
				String formated_msg = ContextCreator.getCurrentTick() + "," + this.getID() + "," + this.getState()
				+ "," + this.getOriginID() + "," + this.getDestID() + "," + this.getOriginRoad() + "," + this.getDestRoad() + "," + this.getAccummulatedDistance() + ","
				+ this.getDepTime() + "," + this.getTripConsume() + "," + this.routeChoice + ","
				+ this.getPassNum() + "," + this.getMatchedRequests() + "," + this.getMatchedPassengers() + ","
				+ this.getPickupRequests() + "," + this.getPickupPassengers() + ","
				+ this.getDropoffRequests() + "," + this.getDropoffPassengers() + "\r\n";
				if (ContextCreator.agg_logger != null) {
					try {
						ContextCreator.agg_logger.ev_logger.write(formated_msg);
					} catch (IOException e) {
						e.printStackTrace();
					}
				}
				this.tripConsume = 0;
			}

			Zone z = ContextCreator.getZoneContext().get(this.getDestID()); // get destination zone info
			this.setCurrentZone(z.getID());

			super.reachDestButNotLeave(); // Update the vehicle status

			// Decide the next step
			if (this.getState() == Vehicle.OCCUPIED_TRIP) {
				Request arrived_request = this.onBoardRequests.poll();
				ContextCreator.getVehicleContext().removeOccupiedTaxiRequest(arrived_request);
				this.passNum = this.passNum - arrived_request.getNumPeople(); // passenger arrived
				this.recordPassengerDropoff(arrived_request);
				SimulationEventJournal.record("dropoff", this.getID(), arrived_request, z.getID());
				z.taxiServedRequest += 1;
				z.taxiServedPassengers += arrived_request.getNumPeople();
				// if pass need to take the bus to complete his or her trip
				if(arrived_request.lenOfActivity() >= 2){
					// generate a pass and add it to the corresponding zone
					arrived_request.moveToNextActivity();
					if (ContextCreator.bus_schedule.isValid(arrived_request.getBusRoute())) {
						z.insertBusPass(arrived_request); // if bus can reach the destination
					} else {
						z.insertTaxiPass(arrived_request); // this is placed in case one would like to dynamically update bus schedules
					}
				} else {
					arrived_request.arriveTIme = ContextCreator.getCurrentTick();
					AggregatedLogger.recordRequest(arrived_request, getID(), getVehicleClass(), RequestStatus.ARRIVED);
				}

				z.removeFutureSupply();
				if (this.onBoardRequests.size() > 0) { // keep serving more passengers
					if(this.getPlan().size()<2) {
						this.addPlan(this.onBoardRequests.peek().getDestZone(), this.onBoardRequests.peek().getDestRoad(), ContextCreator.getNextTick());
					}
					this.setNextPlan();
					ContextCreator.getZoneContext().get(this.getDestID()).addFutureSupply();
					this.continueFromArrivalOrDepart();
				}
				else if (this.startQueuedPickupTrip(true)) {
					// The newly queued request becomes active after the current drop-off.
				}
				else { // charging or join the current zone
					// Built-in charging trigger is bypassed when CHARGING is
					// controlled by an external Control API.
					if (this.goChargingIfNeeded(() -> z.hasEnoughTaxi(1))) {
						// On the way to a charger.
					}
					else if (this.shouldWaitForExternalDispatchControl()) {
						this.becomeAvailableForExternalControl(z);
					}
					else {
						// join the current zone
						if(z.tryAddParkingVehicle()) { // Reserve parking
							this.getParked(z);
					    }
		                else {
							// Select a neighboring link and cruise to there
							this.goCruising(z);
						}
						ContextCreator.getVehicleContext().addAvailableTaxi(this, z.getID());
					}
				}
			}
			else if(this.getState() == Vehicle.PICKUP_TRIP){
				// Consecutive riders at this same entrance board on the same tick.
				do {
					this.boardAtPickup();
				} while (this.endsAtRoadEntry() && this.getRoad() != null
						&& this.getDestRoad() == this.getRoad().getID());
				this.continueFromArrivalOrDepart();
			}
			else if (this.getState() == Vehicle.CRUISING_TRIP) {
				// Built-in charging trigger is bypassed when CHARGING is
				// controlled by an external Control API. Parking/cruising at
				// the end of a sim-initiated cruise remains sim-controlled.
				if (this.startQueuedPickupTrip(true)) {
					// Continue with the queued assignment after the current cruise leg.
				}
				else if (this.goChargingIfNeeded(() -> z.hasEnoughTaxi(1))) {
					ContextCreator.getVehicleContext().removeAvailableTaxi(this, z.getID());
				}
				else if (this.shouldWaitForExternalRepositioningControl()) {
					this.becomeAvailableForExternalControl(z);
				}
				else {
					if(this.cruisingTime_ <= GlobalVariables.SIMULATION_RH_MAX_CRUISING_TIME) {
						if(z.tryAddParkingVehicle()) { // Reserve parking
							this.cruisingTime_ = 0;
							this.getParked(z);
					    }
		                else {
							this.cruisingTime_ += ContextCreator.getCurrentTick() - this.getDepTime();
							// Keep cruising
							this.goCruising(z);
		                }
					}
					else {
						if (!this.goParking()) {
							ContextCreator.logger.warn("Taxi " + this.getID()
									+ " cannot reserve parking near zone " + z.getID() + "; continuing to cruise.");
							this.goCruising(z);
						}
					}
				}

			}
			else if (this.getState() == Vehicle.INACCESSIBLE_RELOCATION_TRIP) {
				SimulationEventJournal.record("relocationCompletion", this.getID(), null, z.getID());
				z.removeFutureSupply();
				if (this.hasReservedParkingAtDestination()) {
					if (this.toBoardRequests.peek() != null) {
						this.releaseParkingSpot(z);
						if (!this.startQueuedPickupTrip(true)) this.becomeAvailableForExternalControl(z);
					} else {
						if (!this.completeReservedParking(z)) {
							ContextCreator.logger.warn("Taxi " + this.getID()
									+ " could not complete reserved parking at destination zone " + z.getID());
							this.setCurrentParkingRoad(-1);
							this.goCruising(z);
						}
					}
					return;
				}
				if (this.startQueuedPickupTrip(true)) {
					return;
				}
				// Built-in charging trigger is bypassed when CHARGING is
				// controlled by an external Control API. Parking/cruising at
				// the end of a sim-initiated relocation trip remains sim-controlled.
				if (this.goChargingIfNeeded(() -> z.hasEnoughTaxi(5))) {
					// On the way to a charger.
				}
				else if (this.shouldWaitForExternalRepositioningControl()) {
					this.becomeAvailableForExternalControl(z);
				}
				else { // join the current zone
					if(z.tryAddParkingVehicle()) { // Reserve parking
						this.getParked(z);
				    }
	                else {
						this.cruisingTime_ = 0;
						this.goCruising(z); // Select a neighboring link and cruise to there
	                }
					ContextCreator.getVehicleContext().addAvailableTaxi(this, z.getID());
				}
			}
			else {
				ContextCreator.logger.error("Vehicle does not belong to any of given states!");
			}
		}
	}

	private void boardAtPickup() {
		Request request = this.toBoardRequests.remove();
		ContextCreator.getVehicleContext().removePickupTaxiRequest(request);
		request.pickupTime = ContextCreator.getCurrentTick();
		SimulationEventJournal.record("pickup", this.getID(), request, request.getOriginZone());
		this.recordPassengerPickup(request);
		Zone pickupZone = ContextCreator.getZoneContext().get(request.getOriginZone());
		if (pickupZone != null) {
			pickupZone.taxiPickedUpRequest++;
			pickupZone.taxiPickedUpPassengers += request.getNumPeople();
		}
		this.onBoardRequests.add(request);
		ContextCreator.getVehicleContext().registerOccupiedTaxiRequest(request, this);

		if (this.toBoardRequests.isEmpty()) {
			this.setState(Vehicle.OCCUPIED_TRIP);
			Request dropoff = this.onBoardRequests.peek();
			this.addPlan(dropoff.getDestZone(), dropoff.getDestRoad(), ContextCreator.getNextTick());
		} else if (this.getPlan().size() < 2) {
			Request pickup = this.toBoardRequests.peek();
			this.addPlan(pickup.getOriginZone(), pickup.getOriginRoad(), ContextCreator.getNextTick());
		}
		this.setNextPlan();
	}

	// --- Passenger assignment and pickup plans ---

	/** For a queued assignment the approach starts only when the preceding leg finishes. */
	public boolean canServe(Request request, boolean checkApproach) {
		if (!request.hasTaxiEndpoints()) return false;
		Road pickup = ContextCreator.getRoadContext().get(request.getOriginRoad());
		Road destination = ContextCreator.getRoadContext().get(request.getDestRoad());
		return (!checkApproach || canReachPickup(pickup))
				&& RouteContext.canReach(pickup, destination, getAccessCategory(), false);
	}

	private void removeUnservablePickup() {
		Request failed = toBoardRequests.remove();
		ContextCreator.getVehicleContext().removePickupTaxiRequest(failed);
		passNum -= failed.getNumPeople();
		failed.markNotServable(getID());
	}

	/** A route can disappear after the dispatch check. Keep all other riders and the return checkpoint. */
	@Override
	protected boolean discardUnreachablePickup() {
		if (!endsAtRoadEntry() || toBoardRequests.isEmpty()) return false;
		Zone zone = ContextCreator.getZoneContext().get(getCurrentZone());
		if (zone == null) zone = ContextCreator.getZoneContext().get(getOriginID());
		if (zone == null) return false;
		if (onBoardRequests.isEmpty()) {
			Zone destination = ContextCreator.getZoneContext().get(toBoardRequests.peek().getDestZone());
			if (destination != null) destination.removeFutureSupply();
		}
		finishCancelledPickup(zone.getID());
		removeUnservablePickup();
		ContextCreator.getRoadContext().removeVehicleFromEnteringQueues(this);
		if (!toBoardRequests.isEmpty() && startQueuedPickupTrip(onBoardRequests.isEmpty())) return true;
		if (!onBoardRequests.isEmpty()) {
			Request next = onBoardRequests.peek();
			setState(Vehicle.OCCUPIED_TRIP);
			addPlan(next.getDestZone(), next.getDestRoad(), ContextCreator.getNextTick());
			setNextPlan();
			continueFromArrivalOrDepart();
		} else {
			becomeAvailableForExternalControl(zone);
		}
		return true;
	}

	// Serve passengers in an order specified by a list
	public void servePassenger(List<Request> plist) {
		if (!plist.isEmpty()) {
			if(this.getState() == Vehicle.CRUISING_TRIP) {
				this.stopCruising();
			}
			this.ensureCurrentPlanAnchor(plist.get(0));
			// Dispatch the vehicle to serve the request
			for (Request p: plist) {
				this.toBoardRequests.add(p);
				ContextCreator.getVehicleContext().registerPickupTaxiRequest(p, this);
				this.addPlan(p.getOriginZone(),
						p.getOriginRoad(),
						ContextCreator.getNextTick());
				this.recordPassengerMatch(p);
				this.passNum = this.getPassNum() + p.getNumPeople();
			}
			
			this.setState(Vehicle.PICKUP_TRIP);
			this.setNextPlan();
			this.continueFromArrivalOrDepart();
		}
	}

	public boolean hasPassengerAssignments() {
		return !this.toBoardRequests.isEmpty() || !this.onBoardRequests.isEmpty();
	}

	public void queuePassengerAfterCurrentTrip(Request request) {
		if (request == null) {
			return;
		}
		if (this.getState() == Vehicle.PICKUP_TRIP && !this.toBoardRequests.isEmpty()) {
			insertToBoardRequest(request, 1);
			int insertIndex = Math.min(1, this.getPlan().size());
			this.getPlan().add(insertIndex, new Plan(request.getOriginZone(), request.getOriginRoad(),
					ContextCreator.getNextTick()));
		} else {
			this.toBoardRequests.add(request);
		}
		ContextCreator.getVehicleContext().registerPickupTaxiRequest(request, this);
		this.recordPassengerMatch(request);
		this.passNum += request.getNumPeople();
	}

	public boolean startQueuedPickupTrip(boolean addFutureSupply) {
		while (!toBoardRequests.isEmpty() && !canServe(toBoardRequests.peek(), true)) {
			if (getPlan().size() > 1) getPlan().remove(1);
			removeUnservablePickup();
		}
		Request nextPickup = this.toBoardRequests.peek();
		if (nextPickup == null) {
			return false;
		}
		if (addFutureSupply) {
			Zone destZone = ContextCreator.getZoneContext().get(nextPickup.getDestZone());
			if (destZone != null) {
				destZone.addFutureSupply();
			}
		}
		if (this.getPlan().size() < 2) {
			this.addPlan(nextPickup.getOriginZone(), nextPickup.getOriginRoad(),
					ContextCreator.getNextTick());
		}
		this.setState(Vehicle.PICKUP_TRIP);
		this.setNextPlan();
		this.continueFromArrivalOrDepart();
		return true;
	}

	private void insertToBoardRequest(Request request, int index) {
		LinkedList<Request> updatedRequests = new LinkedList<Request>();
		int position = 0;
		boolean inserted = false;
		while (!this.toBoardRequests.isEmpty()) {
			if (!inserted && position == index) {
				updatedRequests.add(request);
				inserted = true;
			}
			updatedRequests.add(this.toBoardRequests.poll());
			position++;
		}
		if (!inserted) {
			updatedRequests.add(request);
		}
		this.toBoardRequests = updatedRequests;
	}

	private void ensureCurrentPlanAnchor(Request request) {
		int fallbackZoneID = request == null ? -1 : request.getOriginZone();
		int fallbackRoadID = request == null ? -1 : request.getOriginRoad();
		this.ensureCurrentPlanAnchor(fallbackZoneID, fallbackRoadID);
	}

	private void ensureCurrentPlanAnchor(int fallbackZoneID, int fallbackRoadID) {
		if (!this.getPlan().isEmpty()) {
			return;
		}
		int zoneID = this.getCurrentZone() >= 0 ? this.getCurrentZone() : this.getDestID();
		if (zoneID < 0) {
			zoneID = fallbackZoneID;
		}
		int roadID = this.getDestRoad();
		if (roadID < 0 && this.getRoad() != null) {
			roadID = this.getRoad().getID();
		}
		if (roadID < 0 && this.getCurrentParkingRoad() >= 0) {
			roadID = this.getCurrentParkingRoad();
		}
		if (roadID < 0) {
			roadID = fallbackRoadID;
		}
		this.setOriginID(zoneID);
		this.setDestID(zoneID);
		if (roadID >= 0) {
			Road road = ContextCreator.getRoadContext().get(roadID);
			this.setOriginRoad(road);
			this.setDestRoad(road);
			this.addPlan(zoneID, roadID, ContextCreator.getNextTick());
		}
	}

	/**
	 * Close an interrupted pickup at its actual endpoint without simulating an
	 * arrival (which would detach the taxi from its lane or board the passenger).
	 * EVLog retains the partial pickup distance/energy; the rematch journal event
	 * distinguishes it from a successful pickup. CSV columns remain unchanged.
	 */
	public void finishCancelledPickup(int zoneID) {
		Road currentRoad = this.getRoad();
		if (currentRoad == null) {
			currentRoad = ContextCreator.getRoadContext().get(this.getOriginRoad());
		}
		int roadID = currentRoad == null ? this.getOriginRoad() : currentRoad.getID();
		if (this.getAccummulatedDistance() > 0 || this.getTripConsume() != 0) {
			String record = ContextCreator.getCurrentTick() + "," + this.getID() + "," + this.getState()
					+ "," + this.getOriginID() + "," + zoneID + "," + this.getOriginRoad() + "," + roadID
					+ "," + this.getAccummulatedDistance() + "," + this.getDepTime() + "," + this.getTripConsume()
					+ "," + this.routeChoice + "," + this.getPassNum() + "," + this.getMatchedRequests()
					+ "," + this.getMatchedPassengers() + "," + this.getPickupRequests() + ","
					+ this.getPickupPassengers() + "," + this.getDropoffRequests() + ","
					+ this.getDropoffPassengers() + "\r\n";
			if (ContextCreator.agg_logger != null) {
				try {
					ContextCreator.agg_logger.ev_logger.write(record);
				} catch (IOException e) {
					e.printStackTrace();
				}
			}
		}
		this.setAccumulatedDistance(0);
		this.tripConsume = 0;
		this.routeChoice = -1;
		this.setDistToTravel(0);
		this.setCurrentZone(zoneID);
		this.setDestID(zoneID);
		this.setDestRoad(currentRoad);
		Plan anchor = new Plan(zoneID, roadID, ContextCreator.getNextTick());
		if (this.getPlan().isEmpty()) this.getPlan().add(anchor);
		else this.getPlan().set(0, anchor);
	}

	// --- Availability, relocation and cruising ---

	private boolean shouldWaitForExternalDispatchControl() {
		return GlobalVariables.DISPATCHING_CONTROLLED_BY_CONTROL_APIS
				|| GlobalVariables.REPOSITIONING_CONTROLLED_BY_CONTROL_APIS;
	}

	private boolean shouldWaitForExternalRepositioningControl() {
		return GlobalVariables.REPOSITIONING_CONTROLLED_BY_CONTROL_APIS;
	}

	public void becomeAvailableForExternalControl(Zone z) {
		if (z == null) {
			return;
		}
		int idleRoadID = this.resolveIdleRoadID(z);
		Road idleRoad = idleRoadID >= 0 ? ContextCreator.getRoadContext().get(idleRoadID) : null;
		// A terminal lane has no exit. Clear it for following drop-offs even if
		// the next assignment is rejected. Keep the return delay until dispatch.
		if (isOnRoad() && needsDeadEndReturn()) leaveNetwork();

		ContextCreator.getVehicleContext().removeAvailableTaxiFromAllZones(this);
		this.setCurrentZone(z.getID());
		this.setCurrentParkingRoad(-1);
		this.cruisingTime_ = 0;
		this.setState(Vehicle.NONE_OF_THE_ABOVE);
		this.setOriginID(z.getID());
		this.setDestID(z.getID());
		this.getPlan().clear();
		if (idleRoad != null) {
			this.setOriginRoad(idleRoad);
			this.setDestRoad(idleRoad);
			this.addPlan(z.getID(), idleRoad.getID(), ContextCreator.getNextTick());
		}
		this.pauseOnRoadWithoutMovement();
		ContextCreator.getVehicleContext().addAvailableTaxi(this, z.getID());
	}

	public void relocation(int destID, int destRoadID) {
		if(this.getState() == Vehicle.CRUISING_TRIP) {
			this.stopCruising();
		}
		this.addPlan(destID, destRoadID,
				ContextCreator.getNextTick());
		this.setNextPlan();
		this.setState(Vehicle.INACCESSIBLE_RELOCATION_TRIP);
		// Add vehicle to newqueue of corresponding road
		this.departure();
	}

	// Randomly select a neighboring link and update the activity plan
	public void goCruising(Zone z) {
		int dest = z.getNeighboringLink(rand_relocate_only.nextInt(z.getNeighboringLinkSize(true)), true);

	    // Add a cruising activity
		this.addPlan(z.getID(), dest, ContextCreator.getNextTick());
		this.setNextPlan();
		this.setState(Vehicle.CRUISING_TRIP);
		this.departure();
	}

	public void stopCruising() {
		// Log the cruising trip here
		String formated_msg = ContextCreator.getCurrentTick() + "," + this.getID() + "," + this.getState()
		+ "," + this.getOriginID() + "," + this.getDestID() + "," + this.getOriginRoad() + "," + this.getDestRoad() + "," + this.getAccummulatedDistance() + ","
		+ this.getDepTime() + "," + this.getTripConsume() + "," + this.routeChoice + ","
		+ this.getPassNum() + "," + this.getMatchedRequests() + "," + this.getMatchedPassengers() + ","
		+ this.getPickupRequests() + "," + this.getPickupPassengers() + ","
		+ this.getDropoffRequests() + "," + this.getDropoffPassengers() + "\r\n";
		if (ContextCreator.agg_logger != null) {
			try {
				ContextCreator.agg_logger.ev_logger.write(formated_msg);
			} catch (IOException e) {
				e.printStackTrace();
			}
		}
		this.setState(Vehicle.NONE_OF_THE_ABOVE);
		this.tripConsume = 0;
		this.cruisingTime_ = 0;

	}

	private int resolveIdleRoadID(Zone z) {
		if (this.needsDeadEndReturn() && !this.isOnRoad() && !this.hasPendingRecovery()) {
			return this.getLastDeparturableRoad();
		}
		if (this.hasPendingRecovery()) return this.getRecoveryRoad().getID();
		if (this.getRoad() != null) {
			return this.getRoad().getID();
		}
		if (this.getCurrentParkingRoad() >= 0) {
			return this.getCurrentParkingRoad();
		}
		Integer arrivalRoad = z.getClosestRoad(true);
		if (arrivalRoad != null) {
			return arrivalRoad;
		}
		Integer departureRoad = z.getClosestRoad(false);
		if (departureRoad != null) {
			return departureRoad;
		}
		return this.getDestRoad();
	}

	// --- Parking reservations and release ---

	// Dispatch to the closest parkable zone and reserve a zone parking spot.
	public boolean goParking() {
		Zone parkingZone = this.closestParkableZone();
		if (parkingZone == null) {
			ContextCreator.logger.warn("Taxi " + this.getID()
					+ " cannot find an available parking zone.");
			return false;
		}
		return this.goParking(parkingZone);
	}

	public boolean goParking(int roadID) {
		Road road = ContextCreator.getRoadContext().get(roadID);
		return this.goParking(road);
	}

	public boolean goParking(Road road) {
		return this.goParking(this.resolveParkingZoneForRoad(road), road);
	}

	public boolean goParking(Zone targetZone) {
		if (targetZone == null || targetZone.getClosestRoad(true) == null) {
			return false;
		}
		if (this.getState() == Vehicle.PARKING && this.getCurrentZone() == targetZone.getID()
				&& this.getCurrentParkingRoad() < 0) {
			return true;
		}
		if (!targetZone.hasParkingSpace()) {
			return false;
		}
		Road targetRoad = ContextCreator.getRoadContext().get(targetZone.getClosestRoad(true));
		if (targetRoad == null || !targetRoad.canBeTripDestination()) {
			return false;
		}
		if (!targetZone.tryAddParkingVehicle()) return false;
		if (!this.dispatchToReservedParking(targetZone, targetRoad, RESERVED_ZONE_PARKING)) {
			targetZone.removeOneParkingVehicle();
			return false;
		}
		return true;
	}

	public boolean goParking(Zone targetZone, Road targetRoad) {
		if (targetZone == null || targetRoad == null || !targetRoad.canBeTripDestination()) {
			return false;
		}
		if (this.getState() == Vehicle.PARKING && this.getCurrentParkingRoad() == targetRoad.getID()) {
			this.setCurrentZone(targetZone.getID());
			return true;
		}
		if (!targetRoad.tryAddParkedVehicle()) {
			return false;
		}
		if (!this.dispatchToReservedParking(targetZone, targetRoad, targetRoad.getID())) {
			targetRoad.removeOneParkedVehicle();
			return false;
		}
		return true;
	}

	private boolean dispatchToReservedParking(Zone targetZone, Road targetRoad, int parkingReservation) {
		int previousState = this.getState();
		Zone currentZone = ContextCreator.getZoneContext().get(this.getCurrentZone());
		int anchorZoneID = currentZone == null ? this.getCurrentZone() : currentZone.getID();
		int anchorRoadID = this.currentRoadAnchorID(currentZone, targetRoad);
		if (previousState == Vehicle.PARKING) {
			this.releaseParkingSpot(currentZone);
		} else {
			this.releaseRoadParkingSpot();
		}
		if (previousState == Vehicle.CRUISING_TRIP) {
			this.stopCruising();
		}

		ContextCreator.getVehicleContext().removeAvailableTaxiFromAllZones(this);
		this.ensureCurrentPlanAnchor(anchorZoneID, anchorRoadID);
		this.setCurrentZone(targetZone.getID());
		this.setCurrentParkingRoad(parkingReservation);
		this.addPlan(targetZone.getID(), targetRoad.getID(), ContextCreator.getNextTick());
		this.setNextPlan();
		this.setState(Vehicle.INACCESSIBLE_RELOCATION_TRIP);
		targetZone.addFutureSupply();
		this.departure();
		return true;
	}

	private Zone closestParkableZone() {
		Zone bestZone = null;
		double bestDistance = Double.MAX_VALUE;
		for (Zone zone : ContextCreator.getZoneContext().getAll()) {
			if (zone == null || !zone.hasParkingSpace() || zone.getClosestRoad(true) == null
					|| zone.getCoord() == null || this.getCurrentCoord() == null) {
				continue;
			}
			Road parkingRoad = ContextCreator.getRoadContext().get(zone.getClosestRoad(true));
			if (parkingRoad == null || !parkingRoad.canBeTripDestination()) {
				continue;
			}
			double distance = ContextCreator.getCityContext().getDistance(this.getCurrentCoord(), zone.getCoord());
			if (distance < bestDistance || (distance == bestDistance && bestZone != null
					&& zone.getID() < bestZone.getID())) {
				bestZone = zone;
				bestDistance = distance;
			}
		}
		return bestZone;
	}

	private int currentRoadAnchorID(Zone currentZone, Road fallbackRoad) {
		if (this.getDestRoad() >= 0) {
			return this.getDestRoad();
		}
		if (this.getRoad() != null) {
			return this.getRoad().getID();
		}
		if (this.getCurrentParkingRoad() >= 0) {
			return this.getCurrentParkingRoad();
		}
		if (currentZone != null && currentZone.getClosestRoad(false) != null) {
			return currentZone.getClosestRoad(false);
		}
		return fallbackRoad == null ? -1 : fallbackRoad.getID();
	}

	private Zone resolveParkingZoneForRoad(Road road) {
		if (road == null) {
			return null;
		}
		Zone zone = ContextCreator.getZoneContext().get(road.getNeighboringZone(true));
		if (zone != null) {
			return zone;
		}
		return ContextCreator.getZoneContext().get(road.getNeighboringZone(false));
	}

	private boolean hasReservedParkingAtDestination() {
		int parkingRoadID = this.getCurrentParkingRoad();
		if (parkingRoadID == RESERVED_ZONE_PARKING) {
			return this.getCurrentZone() == this.getDestID();
		}
		return parkingRoadID >= 0 && parkingRoadID == this.getDestRoad();
	}

	public boolean isGoingToReservedParking() {
		return this.getState() == Vehicle.INACCESSIBLE_RELOCATION_TRIP
				&& this.hasReservedParkingAtDestination();
	}

	private boolean completeReservedParking(Zone fallbackZone) {
		if (this.getCurrentParkingRoad() == RESERVED_ZONE_PARKING) {
			Zone parkingZone = ContextCreator.getZoneContext().get(this.getCurrentZone());
			if (parkingZone == null) {
				parkingZone = fallbackZone;
			}
			if (parkingZone == null) {
				return false;
			}
			this.getParked(parkingZone);
			ContextCreator.getVehicleContext().addAvailableTaxi(this, parkingZone.getID());
			return true;
		}
		Road parkingRoad = ContextCreator.getRoadContext().get(this.getCurrentParkingRoad());
		if (parkingRoad == null) {
			return false;
		}
		this.onParkedOnRoad(parkingRoad, fallbackZone == null ? -1 : fallbackZone.getID());
		this.leaveNetwork();
		this.setState(Vehicle.PARKING);
		Zone parkingZone = ContextCreator.getZoneContext().get(this.getCurrentZone());
		if (parkingZone == null) {
			parkingZone = fallbackZone;
		}
		if (parkingZone != null) {
			ContextCreator.getVehicleContext().addAvailableTaxi(this, parkingZone.getID());
		}
		return true;
	}

	// Parking at Zone z
	public void getParked(Zone z) {
		if (z != null) {
			this.setCurrentZone(z.getID());
		}
		this.setCurrentParkingRoad(-1);
		super.leaveNetwork();
		this.setState(Vehicle.PARKING);
	}

	@Override
	protected void onParkedOnRoad(Road road, int zoneID) {
		if (ContextCreator.getZoneContext().get(zoneID) != null) {
			this.setCurrentZone(zoneID);
		}
	}

	public boolean releaseParkingSpot(Zone fallbackZone) {
		if (this.getCurrentParkingRoad() == RESERVED_ZONE_PARKING) {
			Zone reservedZone = ContextCreator.getZoneContext().get(this.getCurrentZone());
			if (reservedZone == null) {
				reservedZone = fallbackZone;
			}
			if (reservedZone != null) {
				reservedZone.removeOneParkingVehicle();
			}
			this.setCurrentParkingRoad(-1);
			return reservedZone != null;
		} else if (this.releaseRoadParkingSpot()) {
			return true;
		} else if (fallbackZone != null) {
			fallbackZone.removeOneParkingVehicle();
			return true;
		}
		return false;
	}

	// --- Charging and return to service ---

	@Override
	public ChargingVehicleBehavior charging() {
		return Behaviors.taxiCharging;
	}

	@Override
	public void finishCharging(Integer chargerID, String chargerType) {
		this.logCharging(chargerID, chargerType);

		this.onChargingRoute_ = false;
		if(this.getPlan().size() < 2) { // No where to go, head to the current Zone
			this.addPlan(this.getCurrentZone(), ContextCreator.getZoneContext().get(this.getCurrentZone()).getClosestRoad(true), ContextCreator.getNextTick());
		}
		
		this.setNextPlan(); // Return to where it was before goCharging
		
		int before = this.getStateBeforeCharging();
		boolean resumesPassengerTrip = before == Vehicle.OCCUPIED_TRIP && !this.onBoardRequests.isEmpty()
				|| before == Vehicle.PICKUP_TRIP && !this.toBoardRequests.isEmpty();
		this.setState(resumesPassengerTrip ? before : Vehicle.INACCESSIBLE_RELOCATION_TRIP);
		this.departure(ContextCreator.getChargingStationContext().get(chargerID).getClosestRoad(false)); 
		if (!resumesPassengerTrip) { // A passenger trip already counts as future supply.
			ContextCreator.getZoneContext().get(this.getDestID()).addFutureSupply();
		}
	}

	// --- Cumulative service counts ---

	private void recordPassengerMatch(Request request) {
		if (request == null) {
			return;
		}
		this.matchedRequests += 1;
		this.matchedPassengers += request.getNumPeople();
	}

	private void recordPassengerPickup(Request request) {
		if (request == null) {
			return;
		}
		this.pickupRequests += 1;
		this.pickupPassengers += request.getNumPeople();
	}

	private void recordPassengerDropoff(Request request) {
		if (request == null) {
			return;
		}
		this.dropoffRequests += 1;
		this.dropoffPassengers += request.getNumPeople();
	}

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

	// --- Restoring passenger queues and cruising state ---

	public int getCruisingTime() { return this.cruisingTime_; }
	public void setCruisingTime(int v) { this.cruisingTime_ = v; }
	public void setPassNum(int v) { this.passNum = v; }
	public Queue<Request> getToBoardRequests() { return this.toBoardRequests; }
	public Queue<Request> getOnBoardRequests() { return this.onBoardRequests; }

	public void setToBoardRequests(Queue<Request> q) {
		for (Request request : this.toBoardRequests) {
			ContextCreator.getVehicleContext().removePickupTaxiRequest(request);
		}
		this.toBoardRequests = q == null ? new LinkedList<Request>() : q;
		for (Request request : this.toBoardRequests) {
			ContextCreator.getVehicleContext().registerPickupTaxiRequest(request, this);
		}
	}

	public void setOnBoardRequests(Queue<Request> q) {
		for (Request request : this.onBoardRequests) {
			ContextCreator.getVehicleContext().removeOccupiedTaxiRequest(request);
		}
		this.onBoardRequests = q == null ? new LinkedList<Request>() : q;
		for (Request request : this.onBoardRequests) {
			ContextCreator.getVehicleContext().registerOccupiedTaxiRequest(request, this);
		}
	}
}
