package mets_r.mobility;

import java.util.LinkedList;
import java.util.Queue;

import mets_r.ContextCreator;
import mets_r.data.output.AggregatedLogger;
import mets_r.data.output.AggregatedLogger.RequestStatus;
import mets_r.GlobalVariables;
import mets_r.communication.SimulationEventJournal;
import mets_r.facility.Road;

/** Represents one party traveling together through one or more activities. */
public class Request {
	// --- Private fields ---

	private int ID;
	private int origin;
	private int destination;
	private int originRoad;
	private int destRoad;
	private int numPeople;

	private Boolean willingToShare = false; 
	private int busRouteID = -1; // transit route ID, default value: -1 not using transit

	private Queue<Plan> activityPlan;

	private int maxWaitingTime;
	private boolean maxWaitingTimeExplicit;
	// Accumulated wait when detached, relative to the queue clock while active.
	private long waitingTimeOffset;
	private PassengerQueue waitingQueue;

	// --- Public fields ---

	// Simulation ticks recorded at each service milestone.
	public int generationTime;
	public int matchedTime;
	public int pickupTime;
	public int arriveTIme;

	// --- Identity, party size and endpoints ---

	public Request(int origin, int destination, int originRoad, int destRoad, int numPeople){
		this.ID = ContextCreator.generateAgentID();
		this.activityPlan = new LinkedList<Plan>();
		this.origin = origin;
		this.destination = destination;
		this.originRoad = originRoad;
		this.destRoad = destRoad;
		this.maxWaitingTime = GlobalVariables.SIMULATION_STOP_TIME; // The passenger will not leave by default
		this.maxWaitingTimeExplicit = false;
		this.numPeople = numPeople;
		
		this.generationTime = ContextCreator.getCurrentTick();
	}

	public int getID() {
		return ID;
	}

	public void setID(int id) {
		this.ID = id;
	}

	public int getNumPeople() {
		return numPeople;
	}

	public int getOriginZone(){
		return this.origin;
	}

	public int getDestZone(){
		return this.destination;
	}

	public int getOriginRoad(){
		return this.originRoad;
	}

	public int getDestRoad(){
		return this.destRoad;
	}

	public boolean hasTaxiEndpoints() {
		Road pickup = ContextCreator.getRoadContext().get(originRoad);
		Road dropoff = ContextCreator.getRoadContext().get(destRoad);
		return pickup != null && pickup.canBeTaxiPickup() && dropoff != null && dropoff.canBeTripDestination();
	}

	/** The caller has removed this party from its pending or assigned queue. */
	public void markNotServable(int taxiId) {
		SimulationEventJournal.record("notServable", taxiId, this, getOriginZone());
		AggregatedLogger.recordRequest(this, taxiId, Vehicle.ETAXI, RequestStatus.NOT_SERVABLE);
	}

	// --- Waiting time and abandonment ---

	void startWaiting(PassengerQueue queue) {
		if (waitingQueue != null) throw new IllegalStateException("Request already queued: " + ID);
		waitingQueue = queue;
		waitingTimeOffset -= queue.elapsedTicks();
	}

	void stopWaiting() {
		waitingTimeOffset = getCurrentWaitingTime();
		waitingQueue = null;
	}

	/** Queue clock value at which offset + elapsed ticks reaches the limit. */
	long deadline() {
		return maxWaitingTime - waitingTimeOffset;
	}

	public void waitNextTime(int waitingTime){
		setCurrentWaitingTime((int) Math.min(Integer.MAX_VALUE, (long) getCurrentWaitingTime() + waitingTime));
	}

	/** A party leaves the queue when its wait reaches the configured limit. */
	public boolean check(){
		return getCurrentWaitingTime() >= maxWaitingTime;
	}

	public int getCurrentWaitingTime(){
		long wait = waitingTimeOffset + (waitingQueue == null ? 0 : waitingQueue.elapsedTicks());
		return (int) Math.min(Integer.MAX_VALUE, wait);
	}

	public void setCurrentWaitingTime(int waiting_time) {
		waitingTimeOffset = waiting_time;
		if (waitingQueue != null) {
			waitingTimeOffset -= waitingQueue.elapsedTicks();
			waitingQueue.noteDeadline(this);
		}
	}

	public int getMaxWaitingTime() {
		return this.maxWaitingTime;
	}

	public void setMaxWaitingTime(int waiting_time) {
		setGeneratedMaxWaitingTime(waiting_time);
		this.maxWaitingTimeExplicit = true;
	}

	/** Apply the generated limit without marking it as an explicit passenger override. */
	public void setGeneratedMaxWaitingTime(int waiting_time) {
		this.maxWaitingTime = waiting_time;
		if (waitingQueue != null) waitingQueue.noteDeadline(this);
	}

	public boolean hasExplicitMaxWaitingTime() {
		return this.maxWaitingTimeExplicit;
	}

	// --- Activity plan, sharing and bus assignment ---

	public Queue<Plan> getActivityPlan(){
		return this.activityPlan;
	}

	public void moveToNextActivity() {
		setCurrentWaitingTime(0);
		Plan prevPlan = this.activityPlan.poll();
		this.origin = prevPlan.getDestZoneID();
		this.originRoad = prevPlan.getDestRoadID();
		Plan currPlan = this.activityPlan.peek();
		this.destination = currPlan.getDestZoneID();
		this.destRoad = currPlan.getDestRoadID();
	}

	public int lenOfActivity(){
		if(this.activityPlan!=null){
			return this.activityPlan.size();
		}
		else {
			return 0;
		}
	}

	public void clearActivityPlan() {
		this.activityPlan.clear();
	}

	public void setWillingToShare(boolean wts) {
		this.willingToShare = wts;
	}

	public boolean isShareable(){
		return this.willingToShare;
	}

	public void setBusRoute(int routeID) {
		this.busRouteID = routeID;
	}

	public int getBusRoute() {
		return this.busRouteID;
	}
}
