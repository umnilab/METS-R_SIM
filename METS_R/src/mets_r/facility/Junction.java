package mets_r.facility;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.locationtech.jts.geom.Coordinate;

import mets_r.ContextCreator;

/** Connects roads and stores the delay, stop requirement and signal for each movement. */
public class Junction {
	// --- Constants ---

	public static final int NoControl = 0;
	public static final int Yield = 1;
	public static final int StopSign = 2;
	public static final int StaticSignal = 3;
	public static final int DynamicSignal = 4; // Placeholder for intelligent signal control
	public static final int Priority = 5;

	// --- Private fields ---

	private int ID;
	private Coordinate coord;
	private ArrayList<Integer> upStreamRoads;
	private ArrayList<Integer> downStreamRoads;
	private int controlType;

	// A routing cost can penalize a turn without requiring the vehicle to stop.
	private Map<Integer, Map<Integer, Integer>> delay;

	// Minimum stationary time in ticks before entry, indexed by incoming and outgoing road ID.
	private Map<Integer, Map<Integer, Integer>> mandatoryStopDelay;
	private Map<Integer, Map<Integer, Signal>> signals;

	// Rebinding a signal or editing a stop requirement changes the movement.
	// Ordinary phase changes leave the same live Signal in place.
	private static final AtomicLong STOP_CONTROL_EPOCH = new AtomicLong();

	public static long getStopControlEpoch() {
		return STOP_CONTROL_EPOCH.get();
	}

	// --- Identity, location and control type ---

	public Junction(int id) {
		this.ID = id;
		this.upStreamRoads = new ArrayList<Integer>();
		this.downStreamRoads = new ArrayList<Integer>();
		this.delay = new HashMap<Integer, Map<Integer, Integer>>();
		this.mandatoryStopDelay = new HashMap<Integer, Map<Integer, Integer>>();
		this.signals = new HashMap<Integer, Map<Integer, Signal>>();
		this.controlType = Junction.NoControl; // no control by default
	}

	@Override
	public String toString() {
		return "Junction " + this.ID + " at: " + this.coord.toString();
	}

	public int getID() {
		return ID;
	}

	public Coordinate getCoord() {
		return this.coord;
	}

	public void setCoord(Coordinate coord) {
		this.coord = coord;
	}

	public int getControlType() {
		return this.controlType;
	}

	public void setControlType(int control) {
		this.controlType = control;
		STOP_CONTROL_EPOCH.incrementAndGet();
	}

	// --- Approaching and departing roads ---

	public ArrayList<Integer> getUpStreamRoads() {
		return this.upStreamRoads;
	}

	public ArrayList<Integer> getDownStreamRoads() {
		return this.downStreamRoads;
	}

	public void addUpStreamRoad(int road) {
		if(!ContextCreator.getRoadContext().contains(road)) ContextCreator.logger.error("The to-add upstream road does not exist.");
		if(!this.upStreamRoads.contains(road)) {
			this.upStreamRoads.add(road);
		}
	}

	public void addDownStreamRoad(int road) {
		if(!ContextCreator.getRoadContext().contains(road)) ContextCreator.logger.error("The to-add downstream road does not exist.");
		if(!this.downStreamRoads.contains(road)) {
			this.downStreamRoads.add(road);
		}
	}

	// --- Routing delay and required dwell time ---

	public int getDelay(int upStreamRoadID, int downStreamRoadID) {
		Map<Integer, Integer> downstreamDelays = this.delay.get(upStreamRoadID);
		Integer delayValue = downstreamDelays == null
				? null : downstreamDelays.get(downStreamRoadID);
		if (delayValue != null) return delayValue.intValue();
//    	ContextCreator.logger.warn("No link found in junction: "+ this.getID() +
//    			" between road: "+ upStreamRoadID + "," + downStreamRoadID);
    	return 0;
	}

	public Map<Integer, Map<Integer, Integer>> getDelay(){
		return this.delay;
	}

	public void setDelay(int upStreamRoadID, int downStreamRoadID, int delay) {
		Map<Integer, Integer> downstreamDelays = this.delay.get(upStreamRoadID);
		if (downstreamDelays == null) {
			downstreamDelays = new HashMap<Integer,Integer>();
			this.delay.put(upStreamRoadID, downstreamDelays);
		}
		downstreamDelays.put(downStreamRoadID, delay);
	}

	public int getMandatoryStopDelay(int upStreamRoadID, int downStreamRoadID) {
		Map<Integer, Integer> downstreamDelays =
				this.mandatoryStopDelay.get(upStreamRoadID);
		Integer delayValue = downstreamDelays == null
				? null : downstreamDelays.get(downStreamRoadID);
		return delayValue == null ? 0 : delayValue.intValue();
	}

	public void setMandatoryStopDelay(int upStreamRoadID, int downStreamRoadID,
			int delayTicks) {
		int normalizedDelay = Math.max(0, delayTicks);
		if (this.mandatoryStopDelay.containsKey(upStreamRoadID)) {
			this.mandatoryStopDelay.get(upStreamRoadID)
					.put(downStreamRoadID, normalizedDelay);
		} else {
			Map<Integer, Integer> downstreamDelays = new HashMap<Integer, Integer>();
			downstreamDelays.put(downStreamRoadID, normalizedDelay);
			this.mandatoryStopDelay.put(upStreamRoadID, downstreamDelays);
		}
		STOP_CONTROL_EPOCH.incrementAndGet();
	}

	// --- Signals by road pair ---

	public int getSignalState(int upStreamRoadID, int downStreamRoadID) {
		Signal signal = getSignal(upStreamRoadID, downStreamRoadID);
		return signal == null ? 0 : signal.getState();
	}

	public Signal getSignal(int upStreamRoadID, int downStreamRoadID) {
		Map<Integer, Signal> downstreamSignals = this.signals.get(upStreamRoadID);
		return downstreamSignals == null ? null
				: downstreamSignals.get(downStreamRoadID);
	}

	public void setSignal(int upStreamRoadID, int downStreamRoadID, Signal signal) {
		if(this.signals.containsKey(upStreamRoadID)) {
	    	this.signals.get(upStreamRoadID).put(downStreamRoadID, signal);
	    }
		else {
			Map<Integer, Signal> tmpSignal = new HashMap<Integer,Signal>();
			tmpSignal.put(downStreamRoadID, signal);
			this.signals.put(upStreamRoadID, tmpSignal);
		}
		STOP_CONTROL_EPOCH.incrementAndGet();
	}
}
