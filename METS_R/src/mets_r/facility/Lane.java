package mets_r.facility;

import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.locationtech.jts.geom.Coordinate;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.mobility.Vehicle;

/** Maintains lane geometry, connections and vehicle order. Adapted from A-RESCUE. */
public class Lane {
	// --- Constants ---

	private static final AtomicLong ARC_GEOMETRY_EPOCH = new AtomicLong();
	private static final AtomicLong CONNECTIVITY_EPOCH = new AtomicLong();

	// --- Private fields ---

	private int ID; // From shape file
	private String origID;
	private int index;
	private LaneRef reference;
	private int road; // ID of the road who contains this lane

	private ArrayList<Coordinate> coords;
	private volatile ArcGeometry arcGeometry;
	private double length; // Logical longitudinal length used by traffic dynamics.
	private double declaredLength;
	private double geometricLength;

	// False only when the lane has no usable physical direction/shape for safely
	// inserting a vehicle. A declared-vs-drawn length difference is not by itself
	// unusable: SUMO permits a logical length that differs from the centerline.
	private boolean departureGeometryUsable;
	private double[] segmentSlopes; // slope[i] = dz/horizontal for segment coords[i]→coords[i+1]

	// Connected lanes and geometry for each outgoing turn
	private ArrayList<Integer> upStreamLanes;// Upstream lanes that connect to this
	private ArrayList<Integer> downStreamLanes;// Down stream lanes that connect to

	private HashMap<Integer, ArrayList<Coordinate>> turningCoords;
	private HashMap<Integer, Double> turningDists;
	private HashSet<Integer> explicitTurningTargets;

	// Vehicle order and free-flow speed
	private AtomicInteger nVehicles_;
	private Vehicle firstVehicle_;
	private Vehicle lastVehicle_;
	private Random rand;
	private double freeSpeed_; // Target speed for vehicles on this lane

	// The owning worker publishes once at the end of part 1. The existing
	// part 1/2 handoff makes this visible until every worker finishes moving.
	private Vehicle.FollowingLeader entrance;
	private int entranceTick;
	private long entranceEpoch;

	// First and last vehicle at the start of the tick, see Road.publishLaneEnds().
	private Vehicle startFirst;
	private Vehicle startLast;
	private Road startFirstNextRoad;
	private Lane startFirstNextLane;

	// --- Construction, identity and road membership ---

	public Lane(int id) {
		this.ID = id;
		this.origID = "";
		this.rand = new Random(GlobalVariables.RandomGenerator.nextInt());
		this.nVehicles_ = new AtomicInteger(0);
		this.lastVehicle_ = null;
		this.upStreamLanes = new ArrayList<Integer>();
		this.downStreamLanes = new ArrayList<Integer>();
		this.turningCoords = new HashMap<Integer, ArrayList<Coordinate>>();
		this.turningDists = new HashMap<Integer, Double>();
		this.explicitTurningTargets = new HashSet<Integer>();
		this.departureGeometryUsable = true;
		this.declaredLength = Double.NaN;
		this.geometricLength = Double.NaN;
	}

	/** Transfer a lane's identity and state at a scheduler barrier, without drawing a new random seed. */
	protected Lane(Lane source) {
		this.ID = source.ID;
		this.origID = source.origID;
		this.index = source.index;
		this.reference = source.reference;
		this.coords = source.coords;
		this.length = source.length;
		this.declaredLength = source.declaredLength;
		this.geometricLength = source.geometricLength;
		this.departureGeometryUsable = source.departureGeometryUsable;
		this.segmentSlopes = source.segmentSlopes;
		this.upStreamLanes = source.upStreamLanes;
		this.downStreamLanes = source.downStreamLanes;
		this.turningCoords = source.turningCoords;
		this.turningDists = source.turningDists;
		this.explicitTurningTargets = source.explicitTurningTargets;
		this.road = source.road;
		this.nVehicles_ = source.nVehicles_;
		this.firstVehicle_ = source.firstVehicle_;
		this.lastVehicle_ = source.lastVehicle_;
		this.rand = source.rand;
		this.freeSpeed_ = source.freeSpeed_;
		this.arcGeometry = source.arcGeometry;
	}

	public int getID() {
		return ID;
	}

	public String getOrigID() {
		return this.origID;
	}

	public void setOrigID(String newID) {
		this.origID = newID;
	}

	public Road getRoad() {
		return ContextCreator.getRoadContext().get(road);
	}

	public void setRoad(int roadID) {
		this.road = roadID;
	}

	public void setIndex() {
		Road owner = getRoad();
		bindReference(owner, owner.getLaneIndex(this));
	}

	/** Road owns lane slots; consumers share this address, never the Lane object. */
	void bindReference(Road owner, int laneIndex) {
		if (owner == null || laneIndex < 0) throw new IllegalArgumentException("Lane must belong to a road");
		this.index = laneIndex;
		if (reference == null || reference.getRoad() != owner) reference = new LaneRef(owner, laneIndex);
		else reference.setIndex(laneIndex);
	}

	LaneRef getReference() {
		if (reference == null) {
			Road owner = getRoad();
			bindReference(owner, owner == null ? -1 : owner.getLaneIndex(this));
		}
		return reference;
	}

	void inheritReference(Lane previous) { this.reference = previous.getReference(); }

	// --- Entry permissions and departure geometry ---

	/** Ordinary lanes retain unrestricted admission. Geometry and space are checked separately. */
	public boolean isAccessAllowed(int category) { return true; }
	public int getAllowedAccessMask() { return LaneAccessControl.ALL; }
	public int nextAllowedTick(int category, int notBefore) { return notBefore; }

	public boolean isDepartureGeometryUsable() {
		return this.departureGeometryUsable;
	}

	public void setDepartureGeometryUsable(boolean usable) {
		this.departureGeometryUsable = usable;
	}

	// --- Centerline and cached geometry ---

	public synchronized void setCoords(Coordinate[] coordinates) {
		this.coords = new ArrayList<Coordinate>(Arrays.asList(coordinates));
		this.arcGeometry = null;
		this.geometricLength = Double.NaN;
		ARC_GEOMETRY_EPOCH.incrementAndGet();
	}

	public synchronized void setCoords(ArrayList<Coordinate> coords) {
		this.coords = new ArrayList<Coordinate>(coords);
		this.arcGeometry = null;
		this.geometricLength = Double.NaN;
		ARC_GEOMETRY_EPOCH.incrementAndGet();
	}

	public ArrayList<Coordinate> getCoords() {
		// Deep copy to avoid being modified somewhere
		ArrayList<Coordinate> res = new ArrayList<Coordinate>();
		for(Coordinate coord: this.coords) {
			Coordinate coord2 = new Coordinate();
			coord2.x = coord.x;
			coord2.y = coord.y;
			coord2.z = coord.z;
			res.add(coord2);
		}
		return res;
	}

	public Coordinate getStartCoord() {
		Coordinate coord = new Coordinate();
		Coordinate first_coord = this.coords.get(0);
		coord.x = first_coord.x;
		coord.y = first_coord.y;
		coord.z = first_coord.z;
		return coord;
	}

	public Coordinate getEndCoord() {
		Coordinate coord = new Coordinate();
		Coordinate first_coord = this.coords.get(this.coords.size()-1);
		coord.x = first_coord.x;
		coord.y = first_coord.y;
		coord.z = first_coord.z;
		return coord;
	}

	/**
	 * Immutable, lazily built lane geometry for normalized-arc interpolation.
	 * The defensive coordinate copy and geodetic segment lengths are computed
	 * once per installed lane polyline and invalidated by either setCoords method.
	 */
	public ArcGeometry getArcGeometry() {
		ArcGeometry cached = this.arcGeometry;
		if (cached != null) return cached;
		synchronized (this) {
			cached = this.arcGeometry;
			if (cached != null) return cached;
			if (this.coords == null || this.coords.size() < 2) return null;

			ArrayList<Coordinate> coordinates = new ArrayList<Coordinate>(this.coords.size());
			for (Coordinate coordinate : this.coords) {
				coordinates.add(new Coordinate(coordinate));
			}
			double[] cumulative = new double[coordinates.size()];
			double total = 0.0;
			// Use the same 3D distances as vehicle motion, including on changing grades.
			CityContext city = ContextCreator.getCityContext();
			for (int i = 1; i < coordinates.size(); i++) {
				Coordinate start = coordinates.get(i - 1);
				Coordinate end = coordinates.get(i);
				double segmentLength = city.getDistance(start, end);
				if (!Double.isFinite(segmentLength) || segmentLength < 0.0) segmentLength = 0.0;
				total += segmentLength;
				cumulative[i] = total;
			}
			if (!Double.isFinite(total) || total <= 0.001) return null;
			cached = new ArcGeometry(this, coordinates, cumulative, total);
			this.arcGeometry = cached;
			return cached;
		}
	}

	public static long getArcGeometryEpoch() {
		return ARC_GEOMETRY_EPOCH.get();
	}

	public static final class ArcGeometry {
		private final LaneRef lane;
		private final List<Coordinate> coordinates;
		private final double[] cumulative;
		private final double geometricLength;

		private ArcGeometry(Lane lane, ArrayList<Coordinate> coordinates,
				double[] cumulative, double geometricLength) {
			this.lane = LaneRef.of(lane);
			this.coordinates = Collections.unmodifiableList(coordinates);
			this.cumulative = cumulative;
			this.geometricLength = geometricLength;
		}

		public Lane getLane() {
			return this.lane.get();
		}

		public int size() {
			return this.coordinates.size();
		}

		public Coordinate coordinateAt(int index) {
			return this.coordinates.get(index);
		}

		public double cumulativeAt(int index) {
			return this.cumulative[index];
		}

		public double getGeometricLength() {
			return this.geometricLength;
		}
	}

	// --- Logical distance, geometric distance and slope ---

	public void setLength(double length) {
		this.length = length;
		ARC_GEOMETRY_EPOCH.incrementAndGet();
	}

	public double getLength() {
		return length;
	}

	public void setDeclaredLength(double declaredLength) {
		this.declaredLength = Double.isFinite(declaredLength) && declaredLength > 0.0
				? declaredLength : Double.NaN;
	}

	public double getDeclaredLength() {
		return this.declaredLength;
	}

	public void setGeometricLength(double geometricLength) {
		this.geometricLength = Double.isFinite(geometricLength) && geometricLength >= 0.0
				? geometricLength : Double.NaN;
	}

	public double getGeometricLength() {
		double cachedLength = this.geometricLength;
		if (Double.isFinite(cachedLength)) return cachedLength;
		ArcGeometry geometry = this.getArcGeometry();
		if (geometry == null) return Double.NaN;
		cachedLength = geometry.getGeometricLength();
		this.geometricLength = cachedLength;
		return cachedLength;
	}

	/** Convert a distance measured on the centerline to this lane's logical scale. */
	public double toLogicalDistance(double geometricDistance) {
		if (!Double.isFinite(geometricDistance)) return geometricDistance;
		double centerlineLength = this.getGeometricLength();
		if (!Double.isFinite(centerlineLength) || centerlineLength <= 0.0
				|| !Double.isFinite(this.length) || this.length < 0.0) {
			return geometricDistance;
		}
		return geometricDistance * this.length / centerlineLength;
	}

	/** Convert a logical longitudinal distance to a centerline distance. */
	public double toGeometricDistance(double logicalDistance) {
		if (!Double.isFinite(logicalDistance)) return logicalDistance;
		double centerlineLength = this.getGeometricLength();
		if (!Double.isFinite(this.length) || this.length <= 0.0
				|| !Double.isFinite(centerlineLength) || centerlineLength < 0.0) {
			return logicalDistance;
		}
		return logicalDistance * centerlineLength / this.length;
	}

	public void setSegmentSlopes(double[] slopes) {
		this.segmentSlopes = slopes;
	}

	public double getSegmentSlope(int i) {
		if (segmentSlopes == null || i < 0 || i >= segmentSlopes.length) return 0.0;
		return segmentSlopes[i];
	}

	// --- Connected lanes and turn geometry ---

	public static long getConnectivityEpoch() {
		return CONNECTIVITY_EPOCH.get();
	}

	static void invalidateConnectivity() {
		CONNECTIVITY_EPOCH.incrementAndGet();
	}

	public ArrayList<Integer> getDownStreamLanes() {
		return this.downStreamLanes;
	}

	public void addDownStreamLane(int l) {
		if (l > 0) {
			if (!this.downStreamLanes.contains(l)) {
				this.downStreamLanes.add(l);
				invalidateConnectivity();
			} else {
				ContextCreator.logger.error("Cannot register the down stream lane since it is already added");
			}
		}
	}

	public ArrayList<Integer> getUpStreamLanes() {
		return upStreamLanes;
	}

	public void addUpStreamLane(int l) {
		if(!this.upStreamLanes.contains(l))
			this.upStreamLanes.add(l);
		else
			ContextCreator.logger.error("Cannot register the up stream lane since it is already added");
	}

	/** Whether the target lists this lane as a direct upstream connection. */
	public boolean isConnectToLane(Lane pl) {
		boolean connectFlag = false;
		if (pl != null) {
			for (int ul : pl.getUpStreamLanes()) {
				if (ul == this.getID())
					connectFlag = true;
			}
		}
		return connectFlag;
	}

	/** Prefer the lane with fewer vehicles after the current lane changes. Break ties with this lane’s random stream. */
	public Lane betterLane(Lane plane) {
		if (this != null && plane != null) {
			int here = this.nVehiclesAfterLaneChanges();
			int there = plane.nVehiclesAfterLaneChanges();
			if (here < there) {
				return this;
			} else if (here > there) {
				return plane;
			} else {
				if (rand.nextDouble() > 0.5)
					return this;
				else
					return plane;
			}
		} else {
			return this;
		}
	}

	public ArrayList<Coordinate> getTurningCoords(int targetLaneID){
		ArrayList<Coordinate> res = new ArrayList<Coordinate>();
		if(this.turningCoords.containsKey(targetLaneID)) {
			int i = 0;
			for(Coordinate coord: this.turningCoords.get(targetLaneID)) {
				if(i > 0) { // Skip the first coordinate
					Coordinate coord2 = new Coordinate();
					coord2.x = coord.x;
					coord2.y = coord.y;
					coord2.z = coord.z;
					res.add(coord2);
				}
				i += 1;
			}
		}
		return res;
	}

	public void setTurningCoords(int targetLaneID, ArrayList<Coordinate> turningCoords) {
		this.turningCoords.put(targetLaneID, turningCoords);
		this.explicitTurningTargets.remove(targetLaneID);
	}

	/** Store connector geometry loaded directly from the network source. */
	public void setExplicitTurningCoords(int targetLaneID,
			ArrayList<Coordinate> turningCoords) {
		this.turningCoords.put(targetLaneID, turningCoords);
		this.explicitTurningTargets.add(targetLaneID);
	}

	public boolean hasExplicitTurningCoords(int targetLaneID) {
		return this.explicitTurningTargets.contains(targetLaneID);
	}

	public void setTurningDist(int targetLaneID, double dist) {
		this.turningDists.put(targetLaneID, dist);
	}

	// --- Free-flow speed ---

	public double getSpeed() {
		return this.freeSpeed_;
	}

	public void setSpeed(double speed) {
		this.freeSpeed_ = speed;
	}

	// Assume the car-following speed is normally distributed based on
	// Wagner, P. (2012). Analyzing fluctuations in car-following. Transportation research part B: methodological, 46(10), 1384-1392.
	// From Figure 2 and 4, it can be seen that when speed is less than 30 m/s the speed distribution follows a normal pdf with std around 0.5
	// DESIRED_SPEED_STD holds that value. At zero the draw is still made, so the other random draws stay the same.
	public double getRandomFreeSpeed(double coef) {
		// On slow roads the noise can exceed the mean. A near-zero draw would
		// persist across the entire connector, where the driver does not resample.
		double speed = Math.max(this.freeSpeed_ + coef * GlobalVariables.DESIRED_SPEED_STD,
				Math.max(0.0, 0.5 * this.freeSpeed_));
		Road owner = this.getRoad();
		return owner == null ? speed : Math.min(speed, owner.getRoundaboutSpeedCap());
	}

	// --- Vehicle order and occupancy ---

	public Vehicle firstVehicle() {
		return firstVehicle_;
	}

	public void firstVehicle(Vehicle v) {
		if (v != null) {
			this.firstVehicle_ = v;
			v.leading(null);
		} else
			this.firstVehicle_ = null;
	}

	public Vehicle lastVehicle() {
		return lastVehicle_;
	}

	public void lastVehicle(Vehicle v) {
		if (v != null) {
			this.lastVehicle_ = v;
			v.trailing(null);
		} else
			this.lastVehicle_ = null;

	}

	// Return number of vehicles
	public int nVehicles() {
		return nVehicles_.get();
	}

	/** Like {@link #nVehicles()}, but vehicles that are changing lanes count in the lane they are entering. */
	public int nVehiclesAfterLaneChanges() {
		return this.getRoad().vehiclesAfterLaneChanges(this);
	}

	// This add only the number of vehicle to lane, while addVehicle in road and a
	// vehicle to arrayList.
	public void addOneVehicle() {
		nVehicles_.addAndGet(1);
	}

	public void removeOneVehicle() {
		this.nVehicles_.addAndGet(-1);
	}

	// --- Lane entrance snapshots ---
	// Receiving roads publish the nearest rear bumper before movement starts.

	void publishEntrance(Iterable<Vehicle> reservations, int tick, long epoch) {
		Vehicle occupant = lastVehicle_;
		double rear = occupant == null ? Double.NEGATIVE_INFINITY : occupant.getRearDistanceToNextJunction();
		if (reservations != null) {
			for (Vehicle candidate : reservations) {
				double reservedRear = candidate.getLaneChangeReservedDistance(this) + candidate.length();
				if (reservedRear > rear) {
					occupant = candidate;
					rear = reservedRear;
				}
			}
		}
		entrance = occupant == null ? null : occupant.followingLeader(length - rear);
		entranceTick = tick;
		entranceEpoch = epoch;
	}

	public Vehicle.FollowingLeader publishedEntrance() {
		// Inactive roads can skip entire ticks. Loads and resets can reuse a tick number.
		return entranceTick == ContextCreator.getCurrentTick() && entranceEpoch == ContextCreator.getRunEpoch()
				? entrance : null;
	}

	// --- Snapshots of the start of a tick ---
	// Lane changes next to a junction need the nearest vehicles on the other roads there.

	void publishEnds() {
		startFirst = firstVehicle_;
		startLast = lastVehicle_;
		startFirstNextRoad = startFirst == null ? null : startFirst.getNextRoad();
		startFirstNextLane = startFirst == null ? null : startFirst.getNextLane();
	}

	public Vehicle firstAtTickStart() {
		getRoad().publishLaneEnds();
		return startFirst;
	}

	public Vehicle lastAtTickStart() {
		getRoad().publishLaneEnds();
		return startLast;
	}

	/** The first vehicle if it was going to leave this lane on the given path. */
	Vehicle firstAtTickStart(ConnectorRoad connector, ConnectorRoad.ConnectorPath path) {
		Vehicle first = firstAtTickStart();
		return startFirstNextRoad == connector.getTargetRoad()
				&& connector.selectPath(this, startFirstNextLane) == path ? first : null;
	}

	// --- Runtime restoration ---

	public void restoreRuntimeState(double speed, Random restoredRandom) {
		this.nVehicles_.set(0);
		this.firstVehicle_ = null;
		this.lastVehicle_ = null;
		this.freeSpeed_ = speed;
		if (restoredRandom != null) {
			this.rand = restoredRandom;
		}
	}

	public Random getRandom() {
		return this.rand;
	}
}
