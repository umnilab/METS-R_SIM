package mets_r.mobility;

import org.locationtech.jts.geom.Coordinate;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.data.input.SumoXML;
import mets_r.facility.ConnectorRoad;
import mets_r.facility.Junction;
import mets_r.facility.Lane;
import mets_r.facility.LaneRef;
import mets_r.facility.Road;
import mets_r.facility.RoadContext;
import mets_r.facility.Signal;
import mets_r.routing.RouteContext;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.DoubleAccumulator;

import org.geotools.geometry.jts.JTS;
import org.geotools.referencing.GeodeticCalculator;
import org.geotools.api.referencing.operation.MathTransform;
import org.geotools.api.referencing.operation.TransformException;

/**
 * Inherit from A-RESCUE
 * 
 * General vehicle
 *
 * Driver behavior models are selected with {@code CAR_FOLLOWING_MODEL} and
 * {@code LANE_CHANGING_MODEL} in Data.properties.
 *
 * Car-following models:
 * - {@code HERMAN}: the original METS-R car-following formulation. It uses
 *   power-law acceleration/deceleration terms based on speed difference,
 *   spacing, and the locally calibrated alpha/beta/gamma parameters. This is
 *   the most compact model and preserves historical METS-R behavior.
 * - {@code KRAUSS}: a SUMO-style collision-avoidance model. It selects a
 *   next-step speed from free-flow desire, acceleration limits, safe velocity,
 *   tau, minGap, driver imperfection sigma, and normal/apparent/emergency
 *   braking constraints. Compared with HERMAN, it is explicitly safety-speed
 *   driven and more directly tied to leader braking assumptions.
 * - {@code IDM}: SUMO's Intelligent Driver Model. It integrates a next-step
 *   speed from desired speed, tau, minGap, delta, acceleration, comfortable
 *   deceleration, and leader closing speed, then converts that speed back to a
 *   METS-R acceleration command.
 * - {@code WIEDEMANN74}: a VISSIM-style psycho-physical model for urban
 *   following. It uses driver-specific standstill distance, oscillation, and
 *   threshold regimes such as free, approaching, following, braking, and
 *   collision response. Compared with Krauss, it is regime/threshold based
 *   rather than safe-speed-only.
 * - {@code WIEDEMANN99}: a VISSIM-style psycho-physical model intended for
 *   freeway and higher-speed operation. It extends Wiedemann74 with the CC0-CC9
 *   parameter family, explicit speed-difference thresholds, oscillation inside
 *   the following regime, and separate acceleration behavior above/below high
 *   speed. It is more parameter-rich than Wiedemann74.
 *
 * Lane-changing models:
 * - {@code AHMED}: the original METS-R lane-changing model, named after Ahmed
 *   (1999). It separates mandatory lane changes for route/connectivity needs
 *   from discretionary changes for speed advantage, then applies critical lead
 *   and lag gap acceptance with nosing/yielding behavior.
 * - {@code LC2013}: a SUMO-style lane-changing model. It combines strategic,
 *   cooperative, speed-gain, keep-right, and regulatory motivations with
 *   secure-gap checks and acceleration advice for the ego vehicle and blocking
 *   followers. Compared with AHMED, it has richer motivation scoring and
 *   explicit cooperative speed adjustment.
 * 
 * @author Xianyuan Zhan, Xinwu Qian, Hemant Gehlot, Zengxiang Lei
 **/

public class Vehicle {
	/**
	 * Result of processing a vehicle that has left its current lane geometry.
	 * A completed source-road traversal is deliberately distinct from an already
	 * handled arrival so callers cannot count the same arrival once per tick.
	 */
	public enum RoadTransitionOutcome {
		BLOCKED(false),
		ROAD_CHANGED(true),
		ARRIVED(true),
		ALREADY_ARRIVED(false);

		private final boolean completesSourceTraversal;

		RoadTransitionOutcome(boolean completesSourceTraversal) {
			this.completesSourceTraversal = completesSourceTraversal;
		}

		public boolean completesSourceTraversal() {
			return this.completesSourceTraversal;
		}

		public boolean transitioned() {
			return this == ROAD_CHANGED;
		}
	}

	/* Constants */
	// VehicleType
	public final static int GV = 0; // Private gasoline vehicle
	public final static int ETAXI = 1;
	public final static int EBUS = 2;
	public final static int EV = 3; // Private electric vehicle
	
	//SensorType
	public final static int DSRC = 0;
	public final static int CV2X = 1;
	public final static int MOBILEDEVICE = 2;
	
	//TripType
	public final static int PARKING = 0;
	public final static int OCCUPIED_TRIP = 1;
	public final static int INACCESSIBLE_RELOCATION_TRIP = 2; // For designated relocation tasks, vehicles will not be															
	                                                          // available until it reaches the relocation destination
	public final static int BUS_TRIP = 3;
	public final static int CHARGING_TRIP = 4;
	public final static int CRUISING_TRIP = 5;
	public final static int PICKUP_TRIP = 6;
	public final static int ACCESSIBLE_RELOCATION_TRIP = 7; // Vehicles are available to the zone that they travel through
	public final static int PRIVATE_TRIP = 8;
	
	public final static int NONE_OF_THE_ABOVE = -1;
	private static final int LC_REASON_STRATEGIC = 1;
	private static final int LC_REASON_COOPERATIVE = 2;
	private static final int LC_REASON_SPEED_GAIN = 3;
	private static final int LC_REASON_KEEP_RIGHT = 4;
	private static final int LC_REASON_REGULATORY = 5;
	private static final double COINCIDENT_WAYPOINT_TOLERANCE_METERS = 0.001;
	private static final double AUTHORITATIVE_LANE_ENDPOINT_TOLERANCE_METERS = 0.05;
	private static final double COSIM_LANE_OBSERVATION_DOWNSTREAM_TOLERANCE_METERS = 5.0;
	// OpenDRIVE and SUMO lane centerlines are generated independently and may
	// differ slightly even when their lane mapping is topologically exact.
	private static final double COSIM_LANE_OBSERVATION_MAP_SLACK_METERS = 0.75;
	private static final double MANDATORY_LANE_CHANGE_THRESHOLD_BUFFER_METERS = 0.1;
	private static final int RECOVERY_LOOP_LOOKAHEAD_ROADS = 4;
	private static final double STOP_LINE_WAIT_DISTANCE_METERS = 1.0;
	/* Constants */
	private static final double GRAVITY = 9.81; // m/sÂ², used for grade resistance
	
	/* Private variables that are not visible to descendant classes */
	private Road destRoad_;
	private Road originRoad_;
	private Road lastDeparturableRoad_;
	// Return to the start of the last actually visited origin-capable road.
	// The delay is the excursion time (excluding off-road idle time) plus that
	// road's estimated traversal time. Admission uses the normal entry path.
	// It belongs to the vehicle, independently of its activity/assignment.
	private Road recoveryRoad_;
	private int recoveryReadyTick = -1;
	private int lastDeparturableRoadExitTick = -1;
	private int departurableExcursionTicks = 0;
	private int departurableExcursionStartTick = -1;
	private Coordinate currentCoord_; // front bumper midpoint while driving
	private Coordinate originCoord_;
	// Upper bound for short-segment lookahead only, never a required headway.
	private static final DoubleAccumulator LONGEST_VEHICLE = new DoubleAccumulator(Math::max, 0.0);
	private final double length; // vehicle length, fixed at construction
	private double distance_; // logical lane meters from front bumper to downstream end
	private double nextDistance_; // distance to the next control point in the current lane's line segments
	private double distToTravel_; // route-distance estimate captured at the current within-road reference point
	private double distToTravelReferenceDistance_; // distance_ when distToTravel_ was last rebased
	
	private double currentSpeed_;
	private double accRate_;
	private double plannedAcceleration_;
	private boolean hasAccelerationPlan_;
	private boolean accDecided_;
	private double bearing_;
	private double desiredSpeed_; // in meter/sec
	private int regime_;
	private double maxAcceleration_; // in meter/sec2
	private double normalDeceleration_; // in meter/sec2
	private double maxDeceleration_; // in meter/sec2
	private double currentLaneSlope_; // grade (rise/run) of the current segment, positive = uphill
	private int currentSegmentIdx_;   // index into lane.segmentSlopes[] for the segment being travelled
	private int deptime;
	private int endTime;
	private int originID = -1;
	private int destinationID = -1;
	private Coordinate previousEpochCoord;// This variable stores the coordinates of the vehicle when last time
										  // vehicle snapshot was recorded for visualization interpolation
	private double previousEpochBearing, previousEpochSlope;
	private boolean laneChangedSinceSnapshot_;
	private boolean isReachDest;
	private boolean onLane; // On a lane, false when the vehicle is in an intersection or not on road
	private boolean onRoad; // On a road, false when the vehicle is parking/charging
	private int currentParkingRoad; // Road-backed parking spot, or -1 when not parked on a road
	private Road road;
	private LaneRef lane;
	/* Connector occupancy exists only while the vehicle is on that segment. */
	private volatile ConnectorRoad currentConnector;
	private volatile ConnectorRoad.ConnectorPath currentConnectorPath;
	/* Used only when rebinding a vehicle within the same connector segment. */
	private boolean preserveConnectorMembershipOnLaneDetach;
	
	private double prevDistance;
	private double prevSpeed;
	private Road prevRoad_;
	private Road prevNextRoad_;
	
	// Speed snapshot taken at the start of each move() tick, used to keep
	// the speed unchanged within the tick a vehicle transitions onto a
	// CoSim road (so CARLA reads the entering speed rather than an
	// in-tick clamped value).
	private double tickStartSpeed_;
	
	// Vehicle class, status, and sensorType
	protected int vehicleState; 
	protected int vehicleClass; 
	protected int vehicleSensorType;
	private boolean attackVehicle = false;
	
	// For vehicle based routing
	private List<Coordinate> coordMap;
	private Vehicle leading_; // leading vehicle in the lane
	private Vehicle trailing_; // Trailing vehicle in the lane
	private Vehicle macroLeading_; // Leading vehicle on the road (with all lanes combined)
	private Vehicle macroTrailing_; // Trailing vehicle on the road (with all lanes combined)
	
	// Variables for lane changing model
	private boolean nosingFlag;// If a vehicle in MLC and it can't find gap acceptance then nosing is true.
	private boolean yieldingFlag; // The vehicle need to yield if true
	private double lcAccelerationAdvice_;
	private double lcSpeedGainProbabilityLeft_;
	private double lcSpeedGainProbabilityRight_;
	private double lcKeepRightProbability_;
	private int lcBlockedTicks_;
	private double wiedemann74Ax_;
	private double wiedemann74Z_;
	private double wiedemann99Z_;
	private double wiedemannOscillationSign_;
	// Cache for lane projection (valid within a single calcState call)
	private LaneRef cachedProjectionLane_ = null;
	private double cachedProjectionDistance_ = 0;
	private LaneRef laneChangeSourceLane_;
	private LaneRef laneChangeTargetLane_;
	private double laneChangeElapsedSeconds_;
	private double laneChangeDurationSeconds_;
	private double laneChangeLateralDistanceMeters_;
	private Lane.ArcGeometry laneChangeSourceGeometry_;
	private Lane.ArcGeometry laneChangeTargetGeometry_;
	private final LanePosition lanePositionScratchA_ = new LanePosition();
	private final LanePosition lanePositionScratchB_ = new LanePosition();
	private final double[] laneChangeSeparationScratch_ = new double[2];
	private final double[] laneChangeTangentScratch_ = new double[2];
	private final double[] laneChangeDistanceAngleScratch_ = new double[2];
	private final Coordinate laneChangePreviousCoordScratch_ = new Coordinate();
	private LaneRef mandatoryPreparationSourceLane_;
	private LaneRef mandatoryPreparationTargetLane_;
	private double mandatoryPreparationDistance_ = Double.NaN;
	private double mandatoryRemainingManeuverDurationSeconds_ = Double.NaN;
	private long mandatoryPreparationGeometryEpoch_ = Long.MIN_VALUE;
	
	// For adaptive network partitioning
	private int Nshadow; // Number of current shadow roads in the path
	private ArrayList<Road> futureRoutingRoad;
	protected ArrayList<Plan> activityPlan; // A set of zone for the vehicle to visit
	
	// For calculating vehicle coordinates
	GeodeticCalculator calculator = new GeodeticCalculator(ContextCreator.getLaneGeography().getCRS());
	
	// Consecutive stopped time on the current road segment. Any real movement
	// clears the timer, matching the original stuck-vehicle semantics.
	private int stuckTime;
	// Once the consecutive timer reaches the patience threshold, keep recovery
	// enabled for the rest of this road segment even if the vehicle creeps forward.
	private boolean stuckFlag;
	// Stop-control dwell is deliberately separate: upstream congestion must not
	// satisfy a stop sign before the vehicle reaches the stop line.
	private int stopLineWaitTicks;
	private int roadPatienceLastRecoveryTick = -1;
	private boolean roadPatienceRecoveryResolved;
	private boolean deferredRoadRecoveryQueued;
	private final AtomicInteger transferringQueueTick_ = new AtomicInteger(Integer.MIN_VALUE);
	private final AtomicInteger arrivalQueueTick_ = new AtomicInteger(Integer.MIN_VALUE);
	private boolean deferredMissedLaneRecoveryRequested;
	private boolean deferredRoadPatienceRecoveryRequested;
	private int missedLaneRecoveryRoadID = -1;
	private LaneRef missedLaneRecoverySelectedLane;
	private List<Road> missedLaneRecoverySelectedPath;
	private boolean missedLaneRecoveryInitialAttempted;
	private boolean missedLaneRecoveryFinalAttempted;
	private boolean missedLaneRecoveryFallbackHandled;
	private boolean missedLaneRecoveryQuarantined;
	
	/* Protected variables that can be accessed through descendant classes */
	protected int ID;
	protected Random rand; // Random seeds for making lane changing, cruising decisions
	protected Random rand_route_only; // Random seeds for making lane changing, cruising decisions
	protected Random rand_relocate_only; // Random seeds for making lane changing, cruising decisions
	protected Random rand_car_follow_only; // Random seeds for making lane changing, cruising decisions
	protected double accummulatedDistance_; // Accumulated travel distance in the current trip
	protected boolean movingFlag = false; // Whether this vehicle is moving
	protected boolean atOrigin;
	protected List<Road> roadPath; // The route is always started with the current road, whenever entering the next
	                               // road, the current road will be popped out
	protected Road nextRoad_;
	protected LaneRef nextLane_;
	// Only ordinary routing decisions may be reconsidered after a lateral move.
	private boolean nextLaneFromRoute_;
	protected double linkTravelTime;
	// Monotonic road-entry identity used to make traversal completion one-shot.
	private long roadTraversalEpoch;
	private long lastCompletedRoadTraversalEpoch;
	
	protected int numTrips; // Number of trips initialized
	
	/**
	 * Constructor of Vehicle Class
	 * @param vClass Vehicle type, 0 for gasoline (private vehicle), 1 for EV taxi, 2 for EV bus, 3 for EV (private vehicle) 
	 * @param sType Vehicle sensor type, 0 for no sensor, 1 for connected vehicle sensor
	 */
	public Vehicle(int vClass, int vSensor) {
		this(vClass, vSensor, GlobalVariables.DEFAULT_VEHICLE_LENGTH);
	}

	public Vehicle(int vClass, int vSensor, double length) {
		if (!Double.isFinite(length) || length <= 0.0) {
			throw new IllegalArgumentException(
					"Vehicle length must be a finite positive value in meters");
		}
		this.ID = ContextCreator.generateAgentID();
		this.rand = new Random(GlobalVariables.RandomGenerator.nextInt());
		this.rand_route_only = new Random(rand.nextInt());
		this.rand_relocate_only = new Random(rand.nextInt());
		this.rand_car_follow_only = new Random(rand.nextInt());
		this.currentCoord_ = new Coordinate(0, 0, 0.0);
		this.activityPlan = new ArrayList<Plan>(); // Empty plan

		this.length = length;
		LONGEST_VEHICLE.accumulate(length);
		this.maxAcceleration_ = 3.0;
		this.maxDeceleration_ = -4.0;
		this.normalDeceleration_ = -0.5;
		this.currentLaneSlope_ = 0;
		this.currentSegmentIdx_ = 0;
		this.plannedAcceleration_ = 0.0;
		this.hasAccelerationPlan_ = false;
		this.accDecided_ = false;

		this.previousEpochCoord = new Coordinate(0, 0, 0.0);
		this.endTime = 0;
		this.atOrigin = true;
		this.isReachDest = false;
		this.onLane = false;
		this.onRoad = false;
		this.currentParkingRoad = -1;
		this.accRate_ = 0;
		this.lane = null;
		this.setNextLaneTarget(null);
		this.nosingFlag = false;
		this.yieldingFlag = false;
		this.clearLaneChangeManeuverFields();
		this.resetLaneChangeRuntimeState();
		this.lcSpeedGainProbabilityLeft_ = 0;
		this.lcSpeedGainProbabilityRight_ = 0;
		this.lcKeepRightProbability_ = 0;
		this.lcBlockedTicks_ = 0;
		this.initializeWiedemannDriverState();
		this.macroLeading_ = null;
		this.macroTrailing_ = null;
		this.leading_ = null;
		this.trailing_ = null;
		this.road = null;
		this.nextRoad_ = null;
		this.currentConnector = null;
		this.currentConnectorPath = null;
		this.coordMap = new LinkedList<Coordinate>();
		this.originCoord_ = null;
		this.originRoad_ = null;
		this.destRoad_ = null;
		this.lastDeparturableRoad_ = null;
		this.accummulatedDistance_ = 0;
		this.roadPath = null;
		this.linkTravelTime = 0;
		this.roadTraversalEpoch = 0L;
		this.lastCompletedRoadTraversalEpoch = -1L;

		// For adaptive network partitioning
		this.Nshadow = 0;
		this.futureRoutingRoad = new ArrayList<Road>();
		this.vehicleClass = vClass;
		this.vehicleSensorType = vSensor;
		
		// Start with parking
		this.setState(Vehicle.PARKING);
	}

	/**
	 * This is a constructor of the Vehicle class with customized parameters, used for define special vehicles like bus
	 * @param maximumAcceleration maximum acceleration of this vehicle
	 * @param maximumDeceleration minimum deceleration of this vehicle
	 * @param vClass Vehicle type
	 */
	public Vehicle(double maximumAcceleration, double maximumDeceleration, int vClass, int vSensor) {
		this(maximumAcceleration, maximumDeceleration, vClass, vSensor,
				GlobalVariables.DEFAULT_VEHICLE_LENGTH);
	}

	public Vehicle(double maximumAcceleration, double maximumDeceleration,
			int vClass, int vSensor, double length) {
		this(vClass, vSensor, length);
		this.maxAcceleration_ = maximumAcceleration;
		this.maxDeceleration_ = maximumDeceleration;
	}

	/**
	 * Initialize a new one-shot trip directly at an externally authoritative
	 * position. This bypasses departure queues and never constructs a temporary
	 * zone-origin trip.
	 */
	public synchronized void initializeCoSimTripAt(Road startRoad, Lane startLane,
			double downstreamDistance, Coordinate authoritativePose,
			double authoritativeBearing, double authoritativeSpeed,
			Road destinationRoad, Road requiredNextRoad, Lane requiredNextLane) {
		this.requireNoPendingRecoveryForPositioning();
		if (this.onRoad || this.onLane || this.road != null || this.getLane() != null) {
			throw new IllegalStateException("Direct COSIM initialization requires a new, detached vehicle");
		}
		if (startRoad == null || startLane == null || startLane.getRoad() != startRoad
				|| destinationRoad == null || authoritativePose == null
				|| !Double.isFinite(authoritativePose.x)
				|| !Double.isFinite(authoritativePose.y)
				|| !Double.isFinite(authoritativePose.z)
				|| !Double.isFinite(authoritativeBearing)
				|| !Double.isFinite(authoritativeSpeed) || authoritativeSpeed < 0.0
				|| !Double.isFinite(downstreamDistance)
				|| downstreamDistance < 0.0
				|| downstreamDistance > startLane.getLength()) {
			throw new IllegalArgumentException("Invalid direct COSIM initialization state");
		}

		ArrayList<Road> initialPath;
		if (requiredNextRoad == null) {
			List<Road> route = RouteContext.shortestPathRouteIgnoringAccess(
					startRoad, destinationRoad, this.rand_route_only);
			if (route == null || route.isEmpty() || route.get(0) != startRoad) {
				throw new IllegalArgumentException("No route from the matched road to the destination");
			}
			initialPath = new ArrayList<Road>(route);
		} else {
			if (!startRoad.getDownStreamRoads().contains(requiredNextRoad.getID())
					|| requiredNextLane == null
					|| requiredNextLane.getRoad() != requiredNextRoad
					|| !startLane.getDownStreamLanes().contains(requiredNextLane.getID())) {
				throw new IllegalArgumentException("Matched connector is not a legal lane transition");
			}
			List<Road> suffix = RouteContext.shortestPathRouteIgnoringAccess(
					requiredNextRoad, destinationRoad, this.rand_route_only);
			if (suffix == null || suffix.isEmpty() || suffix.get(0) != requiredNextRoad) {
				throw new IllegalArgumentException("No route from the matched connector to the destination");
			}
			initialPath = new ArrayList<Road>(suffix.size() + 1);
			initialPath.add(startRoad);
			initialPath.addAll(suffix);
		}

		this.originRoad_ = startRoad;
		this.destRoad_ = destinationRoad;
		this.originID = startRoad.getNeighboringZone(false);
		this.destinationID = destinationRoad.getNeighboringZone(true);
		this.deptime = ContextCreator.getCurrentTick();
		this.originCoord_ = new Coordinate(authoritativePose);
		this.activityPlan.clear();
		this.activityPlan.add(new Plan(this.destinationID,
				destinationRoad.getID(), ContextCreator.getNextTick()));
		this.roadPath = initialPath;
		this.nextRoad_ = initialPath.size() > 1 ? initialPath.get(1) : null;
		this.setNextLaneTarget(null);
		this.atOrigin = false;
		this.isReachDest = false;
		this.numTrips++;
		this.setState(Vehicle.PRIVATE_TRIP);

		try {
			startRoad.teleportVehicle(this, startLane, downstreamDistance);
			this.setCurrentCoord(authoritativePose);
			this.setBearing(authoritativeBearing);
			this.currentLaneSlope_ = 0.0;
			this.setPreviousEpochCoord(authoritativePose);
			this.setSpeed(authoritativeSpeed);
			if (this.nextRoad_ != null) {
				if (requiredNextRoad != null) {
					if (!this.assertNextLaneForCoSimInitialization(
							requiredNextRoad, requiredNextLane)) {
						throw new IllegalArgumentException(
								"Matched connector lane is inconsistent with the initialized route");
					}
				} else {
					this.assignNextLane();
					if (this.getNextLane() == null) {
						throw new IllegalArgumentException(
								"Initialized route has no reachable next lane");
					}
				}
			}
			this.setDistToTravelEstimate(this.routeDistanceFromCurrentPosition(this.roadPath));
			this.setShadowImpact();
		} catch (RuntimeException ex) {
			if (this.onRoad || this.onLane) this.leaveNetwork();
			throw ex;
		}
	}

	/**
	 * Update the destination of the vehicle according to its plan, a plan is a triplet as (target zone, target location, departure time)
	 */
	public void setNextPlan() {
		Plan next = this.activityPlan.get(1);
		this.originID = this.destinationID;
		this.destinationID = next.getDestZoneID();
		this.deptime = (int) next.getDepartureTime();
		this.destRoad_ = ContextCreator.getRoadContext().get(next.getDestRoadID());
		this.atOrigin = true; // The vehicle will be rerouted to the new target when enters a new link.
		this.activityPlan.remove(0); // Remove current schedule
	}
	
	public void setNextPlan(int delay) { // departure time is right away after a specific delay 
		Plan next = this.activityPlan.get(1);
		this.originID = this.destinationID;
		this.destinationID = next.getDestZoneID();
		this.deptime = Math.max((int) next.getDepartureTime(), ContextCreator.getCurrentTick() + delay);
		this.destRoad_ = ContextCreator.getRoadContext().get(next.getDestRoadID());
		this.atOrigin = true; // The vehicle will be rerouted to the new target when enters a new link.
		this.activityPlan.remove(0); // Remove current schedule
	}
	
	/**
	 * Initialize the vehicle state 
	 */
	public void initializePlan(int loc_id, int road_id, double d) {
		Road road = ContextCreator.getRoadContext().get(road_id);
		// Clear the old plans
		this.activityPlan.clear();
		this.setCurrentCoord(road.getStartCoord());
		this.addPlan(loc_id, road_id, d); 
		this.addPlan(loc_id, road_id, d); 
		this.setNextPlan(); // This will set the origin to 0 and dest to loc_id
		this.addPlan(loc_id, road_id, d);
		this.setNextPlan(); // This will set the origin to the loc_id
	}
	
	/**
	 * Modify the current destination zone and location of the vehicle
	 * @param dest_id Target zone ID
	 * @param dest_road Target road
	 * @return
	 */
	public boolean modifyPlan(int dest_id, Road road) {
		if(this.isOnRoad()) {
			if(this.activityPlan.size() > 1) {
				ContextCreator.logger.error("Something went wrong, cannot modify the vehicle with multiple plans");
			}
			this.activityPlan.clear();
			this.addPlan(dest_id, road.getID(), ContextCreator.getNextTick());
			this.destinationID = dest_id;
			this.destRoad_ = road;
			// Reroute it
			this.rerouteAndSetNextRoad();
			return true;
		}
		else {
			return false;
		}
	}

	/** 
	 * Vehicle enters the road, success when any lane on the road has enough space
	 * @param The road that the vehicle enter
	 * @return Whether the road successfully enter the road 
	 */
	public boolean enterNetwork(Road road) {
		Lane preferred = selectAccessibleDepartureLane(road);
		if (enterNetwork(road, preferred, false)) return true;
		if (road == null || this.isOnRoad()) return false;
		// A queue belongs to the road. A full preferred lane must not hide an
		// available lane; each alternative still passes all normal entry checks.
		for (Lane candidate : road.getLanes()) {
			if (candidate != preferred && enterNetwork(road, candidate, false)) return true;
		}
		return false;
	}
	
	/**
	 * Vehicle enters the road, success when the road has enough space in the specified lane
	 * @param The road and the lane that the vehicle enter
	 * @return Whether the road successfully enter the road 
	 */
	public boolean enterNetwork(Road road, Lane lane) {
		return enterNetwork(road, lane, false);
	}

	/**
	 * Vehicle enters a co-simulation road after the external simulator has
	 * explicitly released it from the road's entering queue.
	 */
	public boolean enterNetworkByControl(Road road) {
		return enterNetwork(road, selectAccessibleDepartureLane(road), true);
	}

	public boolean enterNetworkByControl(Road road, Lane lane) {
		return enterNetwork(road, lane, true);
	}

	private synchronized boolean enterNetwork(Road road, Lane lane, boolean allowCoSimEntry) {
		if (this.hasPendingRecovery() && (road != this.recoveryRoad_
				|| ContextCreator.getCurrentTick() < this.getEarliestEntryTick())) return false;
		// Sanity check
		if (road == null || lane == null) return false;
		if(lane.getRoad() != road) return false;
		if (!isViableDepartureLane(road, lane)) return false;
		if (!lane.isAccessAllowed(getAccessCategory())
				|| ContextCreator.getCurrentTick() < getEarliestEntryTick()) return false;
		if (road.getControlType() == Road.COSIM && !allowCoSimEntry) return false;
		if (!allowCoSimEntry
				&& ContextCreator.getRoadContext().hasEnteringVehicleRegistration(this)
				&& !ContextCreator.getRoadContext().isEnteringVehicleRegistered(road, this)) {
			// Another road owns this vehicle's pending admission. The caller will
			// discard its stale local queue entry.
			return false;
		}
		
		// A stale queue entry must never increment road membership twice.
		if (this.isOnRoad()) {
			ContextCreator.getRoadContext().removeVehicleFromEnteringQueues(this);
			return false;
		}
		
		boolean canEnter;

	    if (road instanceof ConnectorRoad) {
	        canEnter = true; // Connector admission is validated atomically below.
	    } else if (road.getControlType() != Road.COSIM) {
	        double gap = entranceGap(lane);
	        // A changing vehicle still belongs to its source lane's list.
	        Vehicle reserved = road.findLaneChangeReservedLeader(lane, this, lane.getLength());
	        if (reserved != null) {
	            gap = Math.min(gap, lane.getLength() - reserved.getLaneChangeReservedDistance(lane)
	                    - reserved.length());
	        }
	        canEnter = gap >= 1.2 * this.length();
	    } else {
	        canEnter = true;

	        Vehicle lastVeh1 = lane.lastVehicle();
	        Vehicle lastVeh2 = road.lastVehicle();

	        if (lastVeh1 != null) {
	            Coordinate c1 = lastVeh1.getCurrentCoord();
	            Coordinate c2 = lane.getStartCoord();

	            // COSIM may have only an authoritative pose and a stale lane distance.
	            if (ContextCreator.getCityContext().getDistance(c1, c2) - lastVeh1.length()
	                    < 1.2 * this.length()) {
	                canEnter = false;
	            }
	        }

	        if ((lastVeh2 != null) && (lastVeh2 != lastVeh1)) {
	            Coordinate c1 = lastVeh2.getCurrentCoord();
	            Coordinate c2 = lane.getStartCoord();

	            if (ContextCreator.getCityContext().getDistance(c1, c2) < 1.2 * this.length()) {
	                canEnter = false;
	            }
	        }
	    }
	    
	    if (canEnter) {
	    	// Check the upStream road
	    	for (int lid : lane.getUpStreamLanes()) {
	            Lane l = ContextCreator.getLaneContext().get(lid);
	            if (l == null) continue;
				// SUMO's upstream list names physical lanes. A committed vehicle
				// can already be closer, inside their connector to this entry lane.
				if (!(road instanceof ConnectorRoad) && road.getControlType() != Road.COSIM) {
					ConnectorRoad incoming = ContextCreator.getRoadContext().getConnector(l.getRoad(), road);
					if (incoming != null) for (ConnectorRoad.ConnectorPath path : incoming.getPaths()) {
						if (path.getSourceLane() != l || path.getTargetLane() != lane) continue;
						Vehicle approaching = incoming.getLane(path).firstVehicle();
						if (approaching == null) continue;
						double distance = incoming.getControlType() == Road.COSIM
								? ContextCreator.getCityContext().getDistance(approaching.getCurrentCoord(), lane.getStartCoord())
								: approaching.getDistanceToNextJunction();
						if (distance < 1.2 * this.length()
								+ stoppingDistanceMeters(approaching.currentSpeed(), approaching.maxDeceleration_)) {
							canEnter = false;
							break;
						}
					}
					if (!canEnter) break;
				}
	            
	            if(l.getRoad().getControlType() != Road.COSIM) {
	            	Vehicle v = l.firstVehicle();
	                if (v != null) {
					// Only traffic approaching this road can conflict with its
					// departure. Keep unknown routes and connector entry conservative.
					if (!(road instanceof ConnectorRoad) && v.getNextRoad() != null
							&& !sameRoad(v.getNextRoad(), road)) continue;
	                    if (v.getDistanceToNextJunction()
								< stoppingDistanceMeters(v.currentSpeed(), v.maxDeceleration_)) {
	                        canEnter = false;
	                        break;
	                    }
	                }
	            }
	            else {
	            	Vehicle v = l.firstVehicle();
		            if (v != null) {
		                Coordinate c1 = v.getCurrentCoord();
		                Coordinate c2 = lane.getStartCoord();

		                if (ContextCreator.getCityContext().getDistance(c1, c2)
								< stoppingDistanceMeters(v.currentSpeed(), v.maxDeceleration_)) {
		                    canEnter = false;
		                    break;
		                }
		            }
	            }
	            
	        }
	    }

	    if (!canEnter) return false;

		ConnectorRoad enteringConnector = road instanceof ConnectorRoad
				? (ConnectorRoad) road : null;
		// Prepare the complete pose before consuming the queue entry. A new
		// departure starts with its rear at the entrance. A segment crossing
		// instead starts with its front there, even on a very short connector.
		Lane.ArcGeometry geometry = null;
		LanePosition departure = null;
		if (enteringConnector == null) {
			geometry = this.buildLaneGeometry(lane);
			double remaining = lane.getLength() - this.length();
			departure = this.lanePositionAtRoadFraction(geometry,
					this.logicalRoadFraction(lane, remaining), this.lanePositionScratchA_);
			if (departure == null) return false;
			departure.logicalDistance = remaining;
		}
		ConnectorRoad.ConnectorPath enteringConnectorPath = enteringConnector == null
				? null : enteringConnector.getPath(lane);
		double connectorRequiredGap = 1.2 * this.length();
		boolean requireClearConnectorPath = enteringConnector != null
				&& enteringConnector.requiresClearPathAdmission(
						enteringConnectorPath, connectorRequiredGap);
		if (enteringConnector != null && (enteringConnectorPath == null
				|| !ContextCreator.getRoadContext().tryEnterConnector(enteringConnector,
						enteringConnectorPath, this, requireClearConnectorPath))) {
			return false;
		}

	    // Admission is committed while holding this vehicle's monitor. Remove the
	    // winning entry and any stale duplicates before publishing road membership.
	    ContextCreator.getRoadContext().removeVehicleFromEnteringQueues(this);
		// All ordinary admission checks passed. Commit recovery through the same
		// lane/road insertion and route initialization used by any other departure.
		this.recoveryRoad_ = null;
		this.recoveryReadyTick = -1;
		this.waitingForLaneAccess = false;
		this.currentSpeed_ = 0.0;
		if (enteringConnector != null) {
			this.distance_ = 0.0;
			this.setCurrentCoord(lane.getStartCoord());
			this.currentConnector = enteringConnector;
			this.currentConnectorPath = enteringConnectorPath;
			this.appendToLane(lane);
		} else {
			this.installLanePosition(lane, geometry, departure);
			this.insertToLane(lane);
			this.setNextLaneTarget(null);
		}
		this.syncPreviousEpochCoord();
		this.appendToRoad(road);
		this.advanceInMacroList();
		if (enteringConnector != null) {
			ContextCreator.getRoadContext().updateConnectorVehicleState(enteringConnector, this);
		}

	    return true;
	}
	
	
	/**
	 * Append vehicle to the pending list to a specific road
	 * If this vehicle is on road, ignore the road variable and reroute it
	 */
	public synchronized void departure(Road road) {
		// A new assignment can replace the destination, never an outstanding return.
		if (!this.isOnRoad() && !this.hasPendingRecovery()
				&& this.lastDeparturableRoadExitTick >= 0
				&& this.getDeparturableExcursionTicks() > 0
				&& isDeparturableRoad(this.lastDeparturableRoad_)) {
			this.scheduleRecovery(this.lastDeparturableRoad_);
		}
		Road departureRoad = this.isOnRoad()
				? resolveOnRoadDepartureRoad(road)
				: this.hasPendingRecovery() ? this.recoveryRoad_ : resolveQueuedDepartureRoad(road);
		if (departureRoad == null) {
			ContextCreator.logger.warn("departure skipped for vehicle " + this.getID() + " because departure road is null.");
			return;
		}
		if (!this.isOnRoad() && ContextCreator.getRoadContext()
				.isOnlyEnteringVehicleRegistered(departureRoad, this)) {
			// A repeated request for the same pending departure is an idempotent
			// refresh. Road will retain its queue position, or re-key it if the
			// departure time changed, without counting another trip.
			departureRoad.addVehicleToPendingQueue(this);
			return;
		}
		this.resetMissedLaneRecoveryState();
		this.numTrips ++;
		this.originRoad_ = departureRoad;
		this.isReachDest = false;
		if(!this.isOnRoad()) { // If the vehicle not in the network, we add it to a pending list to the closest link
			this.originCoord_ = departureRoad.getStartCoord();
			if (this.hasPendingRecovery()) this.setCurrentCoord(this.originCoord_);
			departureRoad.addVehicleToPendingQueue(this);
		}
		else if (!sameRoad(this.road, departureRoad)) {
			queueDepartureFromRoad(departureRoad);
		}
		else { // The vehicle is on the requested road.
			if (!this.onLane || this.getLane() == null) {
				// Arrival leaves the vehicle at the downstream boundary. A new trip on
				// the same road must start a fresh road-entry episode instead of leaving
				// the off-lane vehicle in the transfer queue indefinitely.
				queueDepartureFromRoad(departureRoad);
			}
			else {
				ContextCreator.getRoadContext().markRoadActive(this.road);
				this.rerouteAndSetNextRoad(); // refresh the CoordMap
			}
		}
	}

	private Road resolveOnRoadDepartureRoad(Road requestedRoad) {
		if (isDeparturableRoad(this.road)) {
			return this.road;
		}
		if (isDeparturableRoad(this.lastDeparturableRoad_)) {
//			ContextCreator.logger.warn("Vehicle " + this.getID() + " is on non-departurable road "
//					+ roadLabel(this.road) + "; departing from last departurable road "
//					+ roadLabel(this.lastDeparturableRoad_) + ".");
			return this.lastDeparturableRoad_;
		}
		if (isDeparturableRoad(requestedRoad)) {
//			ContextCreator.logger.warn("Vehicle " + this.getID() + " is on non-departurable road "
//					+ roadLabel(this.road) + " and has no cached departurable road; using requested road "
//					+ roadLabel(requestedRoad) + ".");
			return requestedRoad;
		}
		Road fallbackRoad = this.departurableFallbackRoad(this.road);
		if (fallbackRoad != null) {
//			ContextCreator.logger.warn("Vehicle " + this.getID() + " is on non-departurable road "
//					+ roadLabel(this.road) + "; using nearby departurable road "
//					+ roadLabel(fallbackRoad) + ".");
			return fallbackRoad;
		}
		ContextCreator.logger.warn("Vehicle " + this.getID() + " is departing from non-departurable road "
				+ roadLabel(this.road) + " and has no viable fallback road.");
		return null;
	}

	private Road resolveQueuedDepartureRoad(Road requestedRoad) {
		if (isDeparturableRoad(requestedRoad)) {
			return requestedRoad;
		}
		if (isDeparturableRoad(this.lastDeparturableRoad_)) {
			ContextCreator.logger.warn("Vehicle " + this.getID() + " requested departure road "
					+ roadLabel(requestedRoad) + " is not departurable; using last departurable road "
					+ roadLabel(this.lastDeparturableRoad_) + ".");
			return this.lastDeparturableRoad_;
		}
		Road fallbackRoad = this.departurableFallbackRoad(requestedRoad);
		if (fallbackRoad != null) {
			ContextCreator.logger.warn("Vehicle " + this.getID() + " requested departure road "
					+ roadLabel(requestedRoad) + " is not departurable; using nearby departurable road "
					+ roadLabel(fallbackRoad) + ".");
			return fallbackRoad;
		}
		if (requestedRoad != null) {
			ContextCreator.logger.warn("Vehicle " + this.getID() + " requested departure road "
					+ roadLabel(requestedRoad) + " is not departurable and no viable fallback road is available.");
		}
		return null;
	}

	private boolean isDeparturableRoad(Road road) {
		// Connector roads are traversal-only. Treating one as a trip origin lets it
		// overwrite lastDeparturableRoad_, but connectors are not ordinary routing-
		// graph origins and therefore cannot safely host a queued departure.
		return road != null && road.canBeTripOrigin() && hasViableDepartureLane(road);
	}

	/** Permanent geometry and length checks, independent of occupancy and access times. */
	public boolean hasViableDepartureLane(Road road) {
		return selectDepartureLane(road) != null;
	}

	private Lane selectDepartureLane(Road road) {
		if (road == null) return null;
		Lane firstViable = null;
		for (Lane candidate : road.getLanes()) {
			if (!isViableDepartureLane(road, candidate)) continue;
			if (firstViable == null) firstViable = candidate;
			if (this.nextRoad_ != null && laneConnectsToRoad(candidate, this.nextRoad_)) {
				return candidate;
			}
		}
		return firstViable;
	}

	/** Timed permissions are intentionally separate from recovery checkpoint eligibility. */
	private Lane selectAccessibleDepartureLane(Road road) {
		if (road == null) return null;
		Lane first = null;
		for (Lane candidate : road.getLanes()) {
			if (!isViableDepartureLane(road, candidate)
					|| !candidate.isAccessAllowed(getAccessCategory())) continue;
			if (first == null) first = candidate;
			if (this.nextRoad_ != null && laneConnectsToRoad(candidate, this.nextRoad_)) return candidate;
		}
		return first;
	}

	private boolean isViableDepartureLane(Road road, Lane lane) {
		if (road == null || lane == null || lane.getRoad() != road
				|| !lane.isDepartureGeometryUsable()) {
			return false;
		}
		if (!(road instanceof ConnectorRoad)) {
			double requiredLength = road.getControlType() == Road.COSIM ? this.length() : 1.2 * this.length();
			if (!Double.isFinite(lane.getLength()) || lane.getLength() < requiredLength) {
				return false;
			}
		}
		return road.getControlType() == Road.COSIM || !lane.getDownStreamLanes().isEmpty();
	}


	private void updateLastDeparturableRoad(Road road) {
		if (isDeparturableRoad(road)) {
			this.lastDeparturableRoad_ = road;
			this.lastDeparturableRoadExitTick = -1;
			this.departurableExcursionTicks = 0;
			this.departurableExcursionStartTick = -1;
		} else if (this.lastDeparturableRoad_ != null
				&& this.departurableExcursionStartTick < 0) {
			this.departurableExcursionStartTick = ContextCreator.getCurrentTick();
		}
	}

	public boolean hasPendingRecovery() { return this.recoveryRoad_ != null; }
	public Road getRecoveryRoad() { return this.recoveryRoad_; }
	public int getRecoveryReadyTick() { return this.recoveryReadyTick; }
	private transient volatile AccessEntryCache accessEntryCache;
	private transient long accessRouteEpoch = Long.MIN_VALUE;
	private boolean waitingForLaneAccess;
	public boolean isWaitingForLaneAccess() { return waitingForLaneAccess; }
	public void restoreWaitingForLaneAccess(boolean waiting) { waitingForLaneAccess = waiting; accessRouteEpoch = Long.MIN_VALUE; }
	/** Publish the complete key and deadline together to query and road-worker threads. */
	private static final class AccessEntryCache {
		final long epoch;
		final Road road;
		final int base, category, tick;
		AccessEntryCache(long epoch, Road road, int base, int category, int tick) {
			this.epoch = epoch;
			this.road = road;
			this.base = base;
			this.category = category;
			this.tick = tick;
		}
	}

	/** Bus activities at the same zone may complete without occupying a road. */
	public boolean isNonDrivingBusActivity() {
		return this.vehicleClass == EBUS && this.originID == this.destinationID && !this.hasPendingRecovery();
	}

	/** One admission deadline for queues, restoration, queries, and dispatch estimates. */
	public int getEarliestEntryTick() {
		int base = Math.max(this.deptime, this.recoveryReadyTick);
		// Road.stepPart1 completes this bus activity without road admission.
		if (this.isNonDrivingBusActivity()) return base;
		if (this.onRoad || !mets_r.facility.LaneAccessControl.hasRestrictions()) return base;
		Road entryRoad = this.hasPendingRecovery() ? this.recoveryRoad_ : this.originRoad_;
		if (ContextCreator.getRoadContext() != null) {
			Road queued = ContextCreator.getRoadContext().getEnteringRoadForVehicle(this);
			if (queued != null) entryRoad = queued;
		}
		if (entryRoad == null) return base;
		long epoch = mets_r.facility.LaneAccessControl.getEpoch();
		int category = getAccessCategory();
		AccessEntryCache cached = this.accessEntryCache;
		if (cached == null || cached.epoch != epoch || cached.road != entryRoad
				|| cached.base != base || cached.category != category) {
			int ready = Integer.MAX_VALUE;
			int from = Math.max(base, ContextCreator.getCurrentTick());
			for (Lane candidate : entryRoad.getLanes()) {
				if (isViableDepartureLane(entryRoad, candidate)) {
					ready = Math.min(ready, candidate.nextAllowedTick(category, from));
				}
			}
			cached = new AccessEntryCache(epoch, entryRoad, base, category, ready == from ? base : ready);
			this.accessEntryCache = cached;
		}
		return cached.tick;
	}
	public int getLastDeparturableRoadExitTick() { return this.lastDeparturableRoadExitTick; }
	public int getDeparturableExcursionStartTick() { return this.departurableExcursionStartTick; }
	public int getAccumulatedDeparturableExcursionTicks() { return this.departurableExcursionTicks; }
	/** Preserve the return delay before a completed arrival is detached for a layover. */
	protected void prepareRecoveryAtArrival() {
		if (!this.onRoad || this.onLane || this.road == null || this.hasPendingRecovery()) return;
		Road departureRoad = resolveOnRoadDepartureRoad(this.road);
		if (departureRoad != null) this.scheduleRecovery(departureRoad);
	}
	/** Establish the same return checkpoint even when cancellation leaves us idle. */
	public synchronized void prepareRecoveryForDeparture() {
		if (this.hasPendingRecovery()) return;
		if (this.onRoad && this.road != null && !isDeparturableRoad(this.road)) {
			Road fallback = this.departurableFallbackRoad();
			if (fallback != null) this.queueDepartureFromRoad(fallback);
		} else if (!this.onRoad && this.lastDeparturableRoadExitTick >= 0
				&& this.getDeparturableExcursionTicks() > 0
				&& isDeparturableRoad(this.lastDeparturableRoad_)) {
			this.scheduleRecovery(this.lastDeparturableRoad_);
			this.originRoad_ = this.recoveryRoad_;
			this.originCoord_ = this.recoveryRoad_.getStartCoord();
			this.setCurrentCoord(this.originCoord_);
			this.syncPreviousEpochCoord();
		}
	}

	/** Routing queries must use the preserved entry point, not a previous trip's origin. */
	public Road getRoutingOriginRoad() {
		if (this.hasPendingRecovery()) return this.recoveryRoad_;
		if (this.onRoad && this.road != null) return this.road;
		Road queued = ContextCreator.getRoadContext().getEnteringRoadForVehicle(this);
		if (queued != null) return queued;
		return ContextCreator.getCityContext().findRoadAtCoordinates(this.getCurrentCoord(), false);
	}
	public double getRoutingOriginFraction(Road origin) {
		if (!this.onRoad || origin != this.road) return 1.0;
		double length = origin.getLength();
		double remaining = origin instanceof ConnectorRoad
				? this.getEstimatedConnectorDistanceRemaining() : this.distance_;
		return length > 0.0 ? Math.max(0.0, Math.min(1.0, remaining / length)) : 0.0;
	}
	public double getEntryWaitSeconds() {
		if (!this.onRoad && getEarliestEntryTick() == Integer.MAX_VALUE) return Double.POSITIVE_INFINITY;
		return this.onRoad ? 0.0 : Math.max(0.0,
				(double) this.getEarliestEntryTick() - ContextCreator.getCurrentTick())
				* GlobalVariables.SIMULATION_STEP_SIZE;
	}
	public int getDeparturableExcursionTicks() {
		long ticks = this.departurableExcursionTicks;
		if (this.departurableExcursionStartTick >= 0) {
			ticks += Math.max(0L, (long) ContextCreator.getCurrentTick()
					- this.departurableExcursionStartTick);
		}
		return (int) Math.min(Integer.MAX_VALUE, ticks);
	}
	private void pauseDeparturableExcursion() {
		this.departurableExcursionTicks = this.getDeparturableExcursionTicks();
		this.departurableExcursionStartTick = -1;
	}
	private void scheduleRecovery(Road road) {
		if (this.hasPendingRecovery()) return;
		int now = ContextCreator.getCurrentTick();
		long delay = sameRoad(road, this.lastDeparturableRoad_)
				? this.getDeparturableExcursionTicks() : 0;
		// getTravelTime() is in seconds; ceil so rounding never shortens recovery.
		delay += (int) Math.ceil(road.getTravelTime() / GlobalVariables.SIMULATION_STEP_SIZE);
		this.recoveryRoad_ = road;
		this.recoveryReadyTick = (int) Math.min(Integer.MAX_VALUE, (long) now + delay);
		this.pauseDeparturableExcursion();
	}

	/** Explicit observations must not silently cancel a queued recovery. */
	public void requireNoPendingRecoveryForPositioning() {
		if (this.hasPendingRecovery()) {
			throw new IllegalStateException("Vehicle has pending recovery; admit it through its road entry queue first");
		}
	}

	public void restoreRecoveryState(Road recoveryRoad, int readyTick,
			int exitTick, int excursionTicks, int excursionStartTick) {
		this.recoveryRoad_ = recoveryRoad;
		this.recoveryReadyTick = recoveryRoad == null ? -1 : readyTick;
		this.lastDeparturableRoadExitTick = exitTick;
		this.departurableExcursionTicks = Math.max(0, excursionTicks);
		// Saved ticks are logical simulation ticks. Fast restore adjusts the global
		// clock after attachment, so never start this clock at the loader's tick.
		this.departurableExcursionStartTick = excursionStartTick;
	}

	private boolean sameRoad(Road first, Road second) {
		return first == second || (first != null && second != null && first.getID() == second.getID());
	}

	private String roadLabel(Road road) {
		if (road == null) return "null";
		return road.getOrigID() + "(" + road.getID() + ")";
	}

	private String laneLabel(Lane lane) {
		if (lane == null) return "null";
		return lane.getOrigID() + "(" + lane.getID() + ")";
	}

	private String formatDebugDouble(double value) {
		if (Double.isNaN(value)) return "NaN";
		if (Double.isInfinite(value)) return value > 0 ? "Inf" : "-Inf";
		return String.format(java.util.Locale.US, "%.3f", value);
	}

	private boolean shouldLogStuckTransferFailure() {
		if (!GlobalVariables.DEBUG_STUCK_VEHICLE) return false;
		if (this.stuckTime < GlobalVariables.DEBUG_STUCK_VEHICLE_MIN_TIME) return false;
		int interval = Math.max(1, GlobalVariables.DEBUG_STUCK_VEHICLE_LOG_INTERVAL);
		int firstLogTick = Math.max(0, GlobalVariables.DEBUG_STUCK_VEHICLE_MIN_TIME);
		return this.stuckTime == firstLogTick
				|| (this.stuckTime > firstLogTick
						&& (this.stuckTime - firstLogTick) % interval == 0);
	}


	private String signalDebugLabel(Signal signal) {
		if (signal == null) return "null";
		return signal.getID() + ":state=" + signal.getState()
				+ ":nextState=" + signal.getNextState()
				+ ":nextUpdateTick=" + signal.getNextUpdateTick()
				+ ":phaseTicks=" + signal.getPhaseTick();
	}

	private String vehicleDebugLabel(Vehicle vehicle) {
		if (vehicle == null) return "null";
		return vehicle.getID()
				+ ":class=" + vehicle.getVehicleClass()
				+ ":state=" + vehicle.getState()
				+ ":road=" + roadLabel(vehicle.getRoad())
				+ ":lane=" + laneLabel(vehicle.getLane())
				+ ":dist=" + formatDebugDouble(vehicle.getDistanceToNextJunction())
				+ ":speed=" + formatDebugDouble(vehicle.currentSpeed_)
				+ ":stuck=" + vehicle.getStuckTime();
	}

	private void logStuckTransferFailure(String reason, Junction junction, Signal signal,
			boolean movable, boolean conflictFree, Lane targetLane, double entranceGap,
			double requiredGap, Vehicle conflictBlocker) {
		if (!shouldLogStuckTransferFailure()) return;
		Vehicle targetLeader = targetLane == null ? null : targetLane.lastVehicle();
		StringBuilder msg = new StringBuilder();
		msg.append("STUCK_TRANSFER_FAIL")
				.append(" tick=").append(ContextCreator.getCurrentTick())
				.append(" veh=").append(this.getID())
				.append(" class=").append(this.vehicleClass)
				.append(" state=").append(this.vehicleState)
				.append(" stuckTicks=").append(this.stuckTime)
				.append(" stuckSeconds=").append(formatDebugDouble(
						this.stuckTime * GlobalVariables.SIMULATION_STEP_SIZE))
				.append(" reason=").append(reason)
				.append(" originZone=").append(this.originID)
				.append(" destZone=").append(this.destinationID)
				.append(" currentRoad=").append(roadLabel(this.road))
				.append(" currentLane=").append(laneLabel(this.getLane()))
				.append(" distToJunction=").append(formatDebugDouble(this.distance_))
				.append(" speed=").append(formatDebugDouble(this.currentSpeed_))
				.append(" nextRoad=").append(roadLabel(this.nextRoad_))
				.append(" nextLane=").append(laneLabel(targetLane))
				.append(" destRoad=").append(roadLabel(this.destRoad_))
				.append(" pathSize=").append(this.roadPath == null ? -1 : this.roadPath.size())
				.append(" junction=").append(junction == null ? "null" : junction.getID())
				.append(" controlType=").append(junction == null ? "null" : junction.getControlType())
				.append(" signal=").append(signalDebugLabel(signal))
				.append(" ticksToSignalUpdate=").append(signal == null
						? "null" : signal.getNextUpdateTick() - ContextCreator.getCurrentTick())
				.append(" delay=").append(junction == null || this.road == null || this.nextRoad_ == null
						? "null" : junction.getDelay(this.road.getID(), this.nextRoad_.getID()))
				.append(" movable=").append(movable)
				.append(" conflictFree=").append(conflictFree)
				.append(" conflictBlocker=").append(vehicleDebugLabel(conflictBlocker))
				.append(" entranceGap=").append(formatDebugDouble(entranceGap))
				.append(" requiredGap=").append(formatDebugDouble(requiredGap))
				.append(" targetLeader=").append(vehicleDebugLabel(targetLeader))
				.append(" targetRoadVeh=").append(this.nextRoad_ == null ? "null" : this.nextRoad_.getVehicleNum())
				.append(" targetLaneVeh=").append(targetLane == null ? "null" : targetLane.nVehicles())
				.append(" onLane=").append(this.onLane)
				.append(" onRoad=").append(this.onRoad);
		ContextCreator.logger.info(msg.toString());
	}

	private synchronized void queueDepartureFromRoad(Road departureRoad) {
		this.scheduleRecovery(departureRoad);
		departureRoad = this.recoveryRoad_;
		this.clearShadowImpact();
		this.removeFromCurrentLane();
		this.removeFromCurrentRoad();
		this.resetStuckStateForSegment();
		this.onLane = false;
		this.onRoad = false;
		this.pauseDeparturableExcursion();
		this.accRate_ = 0;
		this.accDecided_ = false;
		this.hasAccelerationPlan_ = false;
		this.setNextLaneTarget(null);
		this.nextRoad_ = null;
		this.macroLeading_ = null;
		this.macroTrailing_ = null;
		this.leading_ = null;
		this.trailing_ = null;
		// Discard the previous road's waypoints while waiting for admission.
		if (this.coordMap == null) {
			this.coordMap = new LinkedList<Coordinate>();
		} else {
			this.coordMap.clear();
		}
		this.distance_ = 0.0;
		this.nextDistance_ = 0.0;
		this.currentSegmentIdx_ = 0;
		this.currentLaneSlope_ = 0.0;
		this.cachedProjectionLane_ = null;
		this.cachedProjectionDistance_ = 0.0;
		this.currentSpeed_ = 0.0;
		this.roadPath = null;
		this.Nshadow = 0;
		this.futureRoutingRoad = new ArrayList<Road>();
		this.originRoad_ = departureRoad;
		this.originCoord_ = departureRoad.getStartCoord();
		this.setCurrentCoord(this.originCoord_);
		this.setPreviousEpochCoord(this.originCoord_);
		departureRoad.addVehicleToPendingQueue(this);
	}

	private Road departurableFallbackRoad() {
		return departurableFallbackRoad(this.road);
	}

	private Road departurableFallbackRoad(Road excludedRoad) {
		if (!sameRoad(this.lastDeparturableRoad_, excludedRoad)
				&& isDeparturableRoad(this.lastDeparturableRoad_)) {
			return this.lastDeparturableRoad_;
		}
		// A restored or externally positioned connector vehicle may not yet have a
		// checkpoint. Its source is the only topologically valid physical road in
		// the vehicle's past; never choose a merely nearby road from connector space.
		if (excludedRoad instanceof ConnectorRoad) {
			Road connectorSource = ((ConnectorRoad) excludedRoad).getSourceRoad();
			return isDeparturableRoad(connectorSource) ? connectorSource : null;
		}
		Coordinate fallbackCoord = this.getCurrentCoord();
		if (fallbackCoord == null && excludedRoad != null) {
			fallbackCoord = excludedRoad.getStartCoord();
		}
		if (fallbackCoord == null) return null;
		Road nearbyRoad = ContextCreator.getCityContext().findRoadAtCoordinates(
				fallbackCoord, false, excludedRoad);
		return isDeparturableRoad(nearbyRoad) ? nearbyRoad : null;
	}

	private boolean requeueFromDeparturableRoadForReroute(String source) {
		if (isDeparturableRoad(this.road)) {
			return false;
		}
		Road fallbackRoad = departurableFallbackRoad();
		if (fallbackRoad == null) {
			ContextCreator.logger.warn(source + ": vehicle " + this.getID()
					+ " is on non-departurable road " + roadLabel(this.road)
					+ " and has no departurable fallback road; skipping reroute.");
			this.roadPath = null;
			this.nextRoad_ = null;
			return true;
		}
		ContextCreator.logger.warn(source + ": vehicle " + this.getID()
				+ " is on non-departurable road " + roadLabel(this.road)
				+ "; requeueing departure from " + roadLabel(fallbackRoad) + ".");
		this.originRoad_ = fallbackRoad;
		queueDepartureFromRoad(fallbackRoad);
		return true;
	}
	
	public void departure(int roadID) {
		Road road = ContextCreator.getRoadContext().get(roadID);
		departure(road);
	}
	
	/**
	 * Append vehicle to the pending list to the closest road
	 */
	public void departure() {
		if (this.hasPendingRecovery()) {
			departure(this.recoveryRoad_);
		} else if(this.road!=null) {
			departure(this.road);
		}
		else{
			Road road = ContextCreator.getCityContext().findRoadAtCoordinates(this.getCurrentCoord(), false);
			departure(road);
		}
	}


	/**
	 *  A place holder for updating battery status for EVs
	 */
	public void updateBatteryLevel() {
		// Do nothing
	}
	
	/**
	 * A place holder for reporting vehicle status
	 */
	public void reportStatus() {
		// Do nothing
	}

	/**
	 *  Clear the legacy impact from the shadow vehicles and future routing vehicles. Performed before next routing computation.
	 */
	public void clearShadowImpact() {
		if (this.roadPath != null) {
			if (this.Nshadow > this.roadPath.size())
				this.Nshadow = this.roadPath.size();
			if (this.Nshadow > 0) {
				for (int i = 0; i < this.Nshadow; i++) {
					Road r = this.roadPath.get(i);
					r.decreaseShadowVehicleNum();
				}
			}
			this.Nshadow = 0;
			// Clear future routing road impact
			for (Road r : this.futureRoutingRoad) {
				r.decreaseFutureRoutingVehNum();
			}
			this.futureRoutingRoad.clear();
		}
	}

	/**
	 * Remove shadow vehicle count after the vehicle leaves the road
	 * @param r Road that this vehicle left
	 */
	public void removeShadowCount(Road r) {
		if (this.Nshadow > 0) {
			r.decreaseShadowVehicleNum();
			this.Nshadow--;
		}

		// Remove the future routing road impact
		if (this.futureRoutingRoad.contains(r)) {
			r.decreaseFutureRoutingVehNum();
			this.futureRoutingRoad.remove(r);
		}
	}

	/**
	 *  Set shadow vehicles and future routing road
	 */
	public void setShadowImpact() {
		this.Nshadow = GlobalVariables.N_SHADOW;
		if (this.roadPath == null) {
			this.Nshadow = 0;
			return;
		}
		if (this.roadPath.size() < this.Nshadow)
			this.Nshadow = this.roadPath.size();
		if (this.Nshadow > 0) {

			int shadowCount = 1; // Count actual number of Nshadow vehicles added
			double cumlativeTT_Nshadow = 0.0; // Cumulative TT for Nshadow allocation
			double cumulativeTT = 0.0;
			int foundFutureRoutingRoad = 0; // Future routing road count: number of road found in shadow roads
			for (int i = 0; i < this.Nshadow; i++) {
				Road r = this.roadPath.get(i);
				// Increase the shadow vehicle count: include current road
				if (i < 1) {
					// Current vehicle will always be added by default
					// Set the shadow vehicle count
					r.incrementShadowVehicleNum();
				} else {
					if (cumlativeTT_Nshadow <= GlobalVariables.SIMULATION_PARTITION_REFRESH_INTERVAL
							* GlobalVariables.SIMULATION_STEP_SIZE) {
						// Set the shadow vehicle count
						r.incrementShadowVehicleNum();
						cumlativeTT_Nshadow += r.getTravelTime();
						shadowCount += 1;
					}
				}

				cumulativeTT += r.getTravelTime();
				// Found the road with cumulative TT greater than than network refresh interval,
				// use it as the future routing road
				if (foundFutureRoutingRoad < GlobalVariables.PART_REFRESH_MULTIPLIER) {
					if (cumulativeTT >= GlobalVariables.SIMULATION_NETWORK_REFRESH_INTERVAL
							* GlobalVariables.SIMULATION_STEP_SIZE) {
						this.futureRoutingRoad.add(r);
						r.incrementFutureRoutingVehNum();
						// Update the future routing road count
						foundFutureRoutingRoad += 1;
						// Reset the cumulative TT
						cumulativeTT = 0.0;
					}
				}
			}

			// Reset the Nshadow count
			this.Nshadow = shadowCount;

		} else {
			this.Nshadow = 0;
		}
	}
	
	/**
	 * Set the next to-visit road of this vehicle
	 */
	public void setNextRoad() {
		// Special case, the roadPath is null which means the origin
		// and destination are at the same link
		if (this.roadPath == null) {
			this.nextRoad_ = null;
			return;
		}
		this.removeShadowCount(this.roadPath.get(0));
		double nextRouteDistance = this.distToTravel_ - this.distToTravelReferenceDistance_;
		this.roadPath.remove(0);
		double currentRoadDistance = this.currentRoadDistanceToTravel();
		if (!this.roadPath.isEmpty()) {
			// The route estimate used the road-level length for this newly entered
			// road. Replace it with the vehicle's actual within-road distance.
			nextRouteDistance += currentRoadDistance - this.roadPath.get(0).getLength();
		}
		this.distToTravel_ = Math.max(0.0, nextRouteDistance);
		this.distToTravelReferenceDistance_ = currentRoadDistance;
		if (this.road.getID() == this.getDestRoad() || this.roadPath.size() <= 1) {
			this.nextRoad_ = null;
		} else {
			this.nextRoad_ = this.roadPath.get(1);
			this.assignNextLane();
		}
	}
	
	/**
	 * Get the next to-visit road of this vehicle
	 */
	public Road getNextRoad() {
		return this.nextRoad_;
	}

	private double currentRoadDistanceToTravel() {
		return Math.max(0.0, this.distance_);
	}

	private double routeDistanceFromCurrentPosition(List<Road> path) {
		double remainingDistance = this.currentRoadDistanceToTravel();
		if (path == null) return remainingDistance;
		for (int i = 1; i < path.size(); i++) {
			remainingDistance += path.get(i).getLength();
		}
		return remainingDistance;
	}

	private void setDistToTravelEstimate(double remainingDistance) {
		this.distToTravel_ = Math.max(0.0, remainingDistance);
		this.distToTravelReferenceDistance_ = this.currentRoadDistanceToTravel();
	}

	/**
	 * Get the next target lane of this vehicle
	 */
	public Lane getNextLane() {
		return resolveLane(this.nextLane_);
	}

	/** Clear the target or install a specific connector, external or recovery assignment. */
	private void setNextLaneTarget(Lane target) {
		this.setNextLaneTarget(target, false);
	}

	private void setNextLaneTarget(Lane target, boolean fromRoute) {
		this.nextLane_ = LaneRef.of(target);
		this.nextLaneFromRoute_ = fromRoute && target != null;
	}

	/**
	 * Replace an unreachable route-prepared next lane with a lane on the same
	 * planned road which is directly reachable from the vehicle's actual lane.
	 * This method never changes {@code nextRoad_}, {@code roadPath}, or the
	 * destination.
	 *
	 * @return the retained or adjusted next lane, or {@code null} when no direct
	 *         successor exists on the planned target road
	 */
	public synchronized Lane adjustNextLaneToDirectSuccessor(Road plannedTargetRoad) {
		if (this.road == null || this.getLane() == null
				|| plannedTargetRoad == null || this.nextRoad_ == null
				|| this.nextRoad_.getID() != plannedTargetRoad.getID()) {
			return null;
		}
		if (this.getNextLane() != null && this.getNextLane().getRoad() == plannedTargetRoad
				&& this.getLane().getDownStreamLanes().contains(this.getNextLane().getID())) {
			return this.getNextLane();
		}

		ArrayList<Lane> directSuccessors = new ArrayList<Lane>();
		for (Integer laneID : this.getLane().getDownStreamLanes()) {
			if (laneID == null) continue;
			Lane candidate = ContextCreator.getLaneContext().get(laneID);
			if (candidate != null && candidate.getRoad() == plannedTargetRoad
					&& !directSuccessors.contains(candidate)) {
				directSuccessors.add(candidate);
			}
		}

		// Reuse the normal route-aware tie breakers, but only across lanes which
		// are legal from the actual source lane. This preserves the planned road
		// and makes selection independent of loader insertion order.
		Lane adjustedLane = this.selectRoutePreparedNextLane(directSuccessors);
		if (adjustedLane == null) {
			return null;
		}
		this.setNextLaneTarget(adjustedLane);
		return adjustedLane;
	}

	/**
	 * Select an externally asserted lane on the already-planned next road.
	 * Validation is completed before {@code nextLane_} is changed. This method
	 * never changes {@code nextRoad_}, {@code roadPath}, the destination, or lane
	 * membership.
	 *
	 * @return {@code true} only when the exact lane is a direct successor of the
	 *         vehicle's actual current lane on the planned target road
	 */
	public synchronized boolean assertNextLaneForCoSimInitialization(
			Road plannedTargetRoad, Lane assertedLane) {
		if (this.road == null || this.getLane() == null
				|| plannedTargetRoad == null || assertedLane == null
				|| this.nextRoad_ == null
				|| this.nextRoad_.getID() != plannedTargetRoad.getID()
				|| assertedLane.getRoad() != plannedTargetRoad
				|| plannedTargetRoad.getLaneIndex(assertedLane) < 0
				|| !this.isDirectLaneTransition(this.getLane(), assertedLane)) {
			return false;
		}
		this.setNextLaneTarget(assertedLane);
		return true;
	}

	/** Place this vehicle on a native segment after an external observation. */
	public synchronized boolean synchronizeNativeObservation(
			Road observedSegment, Lane observedLane,
			ConnectorRoad.ConnectorPath observedConnectorPath,
			double projectedDownstreamDistance,
			Double authoritativeBearing, Double authoritativeSpeed) {
		return synchronizeNativeObservation(observedSegment, observedLane, observedConnectorPath,
				projectedDownstreamDistance, authoritativeBearing, authoritativeSpeed, false);
	}

	public synchronized boolean synchronizeNativeObservation(
			Road observedSegment, Lane observedLane,
			ConnectorRoad.ConnectorPath observedConnectorPath,
			double projectedDownstreamDistance,
			Double authoritativeBearing, Double authoritativeSpeed, boolean followAssignedRoute) {
		this.requireNoPendingRecoveryForPositioning();
		if (observedSegment == null || observedSegment.getControlType() == Road.COSIM) {
			throw new IllegalArgumentException("Native target required");
		}
		if (!Double.isFinite(projectedDownstreamDistance)) {
			throw new IllegalArgumentException(
					"Native observation requires a finite target distance");
		}
		if (authoritativeBearing != null
				&& !Double.isFinite(authoritativeBearing.doubleValue())) {
			throw new IllegalArgumentException("Native observation bearing must be finite");
		}
		if (authoritativeSpeed != null
				&& (!Double.isFinite(authoritativeSpeed.doubleValue())
						|| authoritativeSpeed.doubleValue() < 0.0)) {
			throw new IllegalArgumentException(
					"Native observation speed must be finite and non-negative");
		}
		ConnectorRoad targetConnector = observedSegment instanceof ConnectorRoad
				? (ConnectorRoad) observedSegment : null;
		Lane targetLane = observedLane;
		if (targetConnector == null) {
			if (targetLane == null || targetLane.getRoad() != observedSegment) {
				throw new IllegalArgumentException(
						"Native physical-road observation requires a lane on that road");
			}
			if (observedConnectorPath != null) {
				throw new IllegalArgumentException(
						"A physical-road observation cannot specify a connector path");
			}
		} else {
			if (observedConnectorPath == null
					|| !targetConnector.getPaths().contains(observedConnectorPath)) {
				throw new IllegalArgumentException(
						"Native connector observation requires a valid connector path");
			}
			targetLane = targetConnector.getLane(observedConnectorPath);
			if (targetLane == null || targetLane.getRoad() != targetConnector) {
				throw new IllegalArgumentException(
						"Native connector observation has no connector lane");
			}
		}
		double laneLength = targetLane.getLength();
		if (!Double.isFinite(laneLength) || laneLength < 0.0
				|| targetLane.getCoords() == null || targetLane.getCoords().size() < 2) {
			throw new IllegalArgumentException(
					"Native observation target has no usable lane geometry");
		}
		double targetDistance = Math.max(0.0,
				Math.min(laneLength, projectedDownstreamDistance));

		ArrayList<Road> nativeRoute = followAssignedRoute ? routeFromObservation(observedSegment) : null;
		if (nativeRoute == null && this.destRoad_ != null) {
			List<Road> route = RouteContext.shortestPathRouteIgnoringAccess(
					observedSegment, this.destRoad_, this.rand_route_only);
			if (route == null || route.isEmpty() || route.get(0) != observedSegment) {
				throw new IllegalArgumentException("No native route from segment "
						+ observedSegment.getOrigID() + " to vehicle destination");
			}
			nativeRoute = new ArrayList<Road>(route);
		}

		boolean releasedFromCoSim = this.road != null
				&& this.road.getControlType() == Road.COSIM;
		if (!releasedFromCoSim && this.currentConnector != null) {
			releasedFromCoSim = this.currentConnector.getControlType() == Road.COSIM;
		}
		ConnectorRoad previousConnector = this.currentConnector;
		boolean preservePreviousConnector = previousConnector != null
				&& observedSegment == previousConnector;
		this.clearShadowImpact();
		if (previousConnector != null && !preservePreviousConnector) {
			this.clearNativeConnectorMembership();
		}
		this.preserveConnectorMembershipOnLaneDetach = preservePreviousConnector;
		try {
			this.removeFromCurrentLane();
			if (this.road != observedSegment) this.removeFromCurrentRoad();
			ContextCreator.getRoadContext().removeVehicleFromEnteringQueues(this);
			observedSegment.teleportVehicle(this, targetLane, targetDistance);
		} finally {
			this.preserveConnectorMembershipOnLaneDetach = false;
		}

		this.roadPath = nativeRoute;
		this.nextRoad_ = null;
		this.setNextLaneTarget(null);
		this.Nshadow = 0;
		this.futureRoutingRoad = new ArrayList<Road>();
		this.distToTravel_ = 0.0;
		this.distToTravelReferenceDistance_ = 0.0;
		this.atOrigin = false;
		this.isReachDest = false;
		this.resetStuckStateForSegment();
		this.accRate_ = 0.0;
		this.accDecided_ = false;
		this.hasAccelerationPlan_ = false;
		this.resetLaneChangeRuntimeState();
		if (authoritativeBearing != null) {
			this.bearing_ = authoritativeBearing.doubleValue();
		}
		if (authoritativeSpeed != null) {
			this.currentSpeed_ = authoritativeSpeed.doubleValue();
		}
		this.syncPreviousEpochCoord();

		if (targetConnector != null) {
			this.currentConnector = targetConnector;
			this.currentConnectorPath = observedConnectorPath;
			ContextCreator.getRoadContext()
					.mirrorAuthoritativeConnectorVehicle(targetConnector, this);
			ContextCreator.getRoadContext()
					.updateConnectorVehicleState(targetConnector, this);
		}
		if (nativeRoute != null) {
			this.setShadowImpact();
			this.setDistToTravelEstimate(this.routeDistanceFromCurrentPosition(nativeRoute));
			if (nativeRoute.size() >= 2) {
				this.nextRoad_ = nativeRoute.get(1);
				if (targetConnector != null
						&& this.nextRoad_ == targetConnector.getTargetRoad()) {
					this.setNextLaneTarget(observedConnectorPath.getTargetLane());
				} else {
					this.assignNextLane();
				}
			}
		}
		return releasedFromCoSim;
	}

	/**
	 * Reroute the vehicle in the middle of the road
	 */
	public void rerouteAndSetNextRoad() {
		// Vehicle departed
		this.atOrigin = false;
		// Clear legacy impact
		this.clearShadowImpact();
		this.setDistToTravelEstimate(0.0);
		if (this.road == null || this.destRoad_ == null) {
			ContextCreator.logger.warn("Cannot reroute vehicle " + this.getID()
					+ " because current road or destination road is null.");
			this.roadPath = null;
			this.nextRoad_ = null;
			return;
		}
		if (requeueFromDeparturableRoadForReroute("rerouteAndSetNextRoad")) {
			return;
		}
		this.roadPath = RouteContext.shortestPathRoute(this.road, this.destRoad_, this.rand_route_only, this.getAccessCategory(), canLeaveRestrictedOrigin()); // K-shortest path or shortest path
		if (this.roadPath == null && mets_r.facility.LaneAccessControl.hasRestrictions()) {
			// A closure must not trigger a dead-end fallback that changes the destination or position.
			this.nextRoad_ = null;
			this.setNextLaneTarget(null);
			this.accessRouteEpoch = mets_r.facility.LaneAccessControl.getEpoch();
			this.waitingForLaneAccess = true;
			return;
		}
		if (this.roadPath == null) {
			// Cannot find route between this.road and this.destRoad_, meaning this.road or this.destRoad_ is at a deadend
			// Fallback to use valid roads,  this fallback would fail when the r2 or the new departure road are not properly connnected. How to fix this?
			Road r2 = ContextCreator.getCityContext().findRoadAtCoordinates(this.destRoad_.getEndCoord(), true, this.destRoad_);
			
			if (r2 != null) {
				this.roadPath = RouteContext.shortestPathRoute(this.road, r2, this.rand_route_only, this.getAccessCategory(), canLeaveRestrictedOrigin()); // K-shortest path or shortest path
			}
			
			if(this.roadPath == null) {
				Road r1 = ContextCreator.getCityContext().findRoadAtCoordinates(this.getCurrentCoord(), false, this.road);
				
				if (isDeparturableRoad(r1) && r2 != null) {
					this.roadPath = RouteContext.shortestPathRoute(r1, r2, this.rand_route_only, this.getAccessCategory());
				}
				
				if(this.roadPath == null) {
					ContextCreator.logger.warn("Cannot find path from road " + this.road.getOrigID()
							+ " to destination road " + this.destRoad_.getOrigID()
							+ " for vehicle " + this.getID()
							+ "; holding at the road boundary for traversal recovery.");
					this.nextRoad_ = null;
					this.setNextLaneTarget(null);
					return;
				}
				else {
					if (this.road.getDownStreamRoads().contains(r1.getID())) {
						this.roadPath.add(0, this.road);
					} else {
						ContextCreator.logger.warn("rerouteAndSetNextRoad: fallback origin " + roadLabel(r1)
								+ " is not connected from current road " + roadLabel(this.road)
								+ "; requeueing departure from fallback road.");
						this.originRoad_ = r1;
						this.isReachDest = false;
						queueDepartureFromRoad(r1);
						return;
					}
				}
				
			}
			else{
				this.destRoad_ = r2;
			}
		}

		if (this.roadPath.isEmpty()) {
			ContextCreator.logger.warn("Routing returned an empty path for vehicle " + this.getID()
					+ "; holding at the road boundary for traversal recovery.");
			this.roadPath = null;
			this.nextRoad_ = null;
			this.setNextLaneTarget(null);
			return;
		}
		
		this.setShadowImpact();
		this.setDistToTravelEstimate(this.routeDistanceFromCurrentPosition(this.roadPath));
		
	    if (this.roadPath.size() < 2) { // The origin and destination road is the same so this vehicle has arrived
			this.nextRoad_ = null;
		} else {
			this.nextRoad_ = roadPath.get(1);
			this.assignNextLane();
		}
	}
	
	/**
	 * Reroute the vehicle in the middle of the road with a specified next road.
	 * In co-sim scenarios the external simulator is authoritative about which road
	 * the vehicle crosses into, so the path is updated even when nextRoad is not
	 * a direct downstream neighbor of the vehicle's currently stored road.
	 */
	public void rerouteWithSpecifiedNextRoad(Road nextRoad) {
		if (nextRoad == null) {
			ContextCreator.logger.warn("rerouteWithSpecifiedNextRoad: vehicle " + this.getID()
					+ " has null requested next road.");
			this.nextRoad_ = null;
			return;
		}
		if (this.road == null) {
			ContextCreator.logger.warn("rerouteWithSpecifiedNextRoad: vehicle " + this.getID()
					+ " has null current road, cannot reroute to " + nextRoad.getOrigID());
			return;
		}
		if (this.destRoad_ == null) {
			ContextCreator.logger.warn("rerouteWithSpecifiedNextRoad: vehicle " + this.getID()
					+ " has null destination road, cannot reroute to " + nextRoad.getOrigID());
			this.nextRoad_ = null;
			return;
		}
		if (this.nextRoad_ == nextRoad) {
			return; // Already heading to the specified road, nothing to do
		}
		if (!this.road.getDownStreamRoads().contains(nextRoad.getID())) {
			ContextCreator.logger.warn("rerouteWithSpecifiedNextRoad: vehicle " + this.getID()
					+ " current road " + this.road.getOrigID() + " is not directly connected to next road "
					+ nextRoad.getOrigID() + " â€” updating path anyway for co-sim tracking.");
		}
		// A connected successor is traversed front first, even when it could
		// never contain a newly spawned vehicle. Only recovery needs an origin.
		if (!this.road.getDownStreamRoads().contains(nextRoad.getID()) && !isDeparturableRoad(nextRoad)) {
			Road fallbackRoad = departurableFallbackRoad();
			if (fallbackRoad == null) {
				ContextCreator.logger.warn("rerouteWithSpecifiedNextRoad: requested next road " + roadLabel(nextRoad)
						+ " is not departurable and vehicle " + this.getID()
						+ " has no departurable fallback road; skipping reroute.");
				this.nextRoad_ = null;
				return;
			}
			ContextCreator.logger.warn("rerouteWithSpecifiedNextRoad: requested next road " + roadLabel(nextRoad)
					+ " is not departurable; requeueing vehicle " + this.getID()
					+ " from " + roadLabel(fallbackRoad) + ".");
			this.originRoad_ = fallbackRoad;
			this.isReachDest = false;
			queueDepartureFromRoad(fallbackRoad);
			return;
		}

		// Vehicle departed
		this.atOrigin = false;
		// Clear legacy impact
		this.clearShadowImpact();
		this.roadPath = RouteContext.shortestPathRoute(nextRoad, this.destRoad_, this.rand_route_only, this.getAccessCategory());
		if (this.roadPath == null && mets_r.facility.LaneAccessControl.hasRestrictions()) {
			this.waitingForLaneAccess = true;
			this.accessRouteEpoch = mets_r.facility.LaneAccessControl.getEpoch();
			// Keep the observed/explicit next segment; restrictions only affect subsequent native choices.
			this.roadPath = RouteContext.shortestPathRouteIgnoringAccess(nextRoad, this.destRoad_, this.rand_route_only);
			if (this.roadPath == null) { this.nextRoad_ = null; return; }
		}

		if (this.roadPath == null) {
			// Fallback: destination road may be a dead-end; try nearest valid road
			Road r2 = ContextCreator.getCityContext().findRoadAtCoordinates(this.destRoad_.getEndCoord(), true, this.destRoad_);
			if (r2 != null) {
				this.roadPath = RouteContext.shortestPathRoute(nextRoad, r2, this.rand_route_only, this.getAccessCategory());
			}
			if (this.roadPath == null) {
				ContextCreator.logger.warn("Cannot find path from " + nextRoad.getOrigID() + " to the vehicle destination, gracefully removing this trip.");
				this.nextRoad_ = null;
				return;
			} else {
				this.destRoad_ = r2;
			}
		}
		if (this.roadPath.isEmpty()) {
			ContextCreator.logger.warn("Routing returned an empty path from " + nextRoad.getOrigID()
					+ " to the vehicle destination, gracefully removing this trip.");
			this.nextRoad_ = null;
			return;
		}

		this.roadPath.add(0, this.road); // Prepend the current road
		this.setShadowImpact();
		this.setDistToTravelEstimate(this.routeDistanceFromCurrentPosition(this.roadPath));
		if (this.roadPath.size() < 2) {
			this.nextRoad_ = null;
		} else {
			this.nextRoad_ = roadPath.get(1);
			this.assignNextLane();
		}
	}
	
	
	/**
	 * Update route based on list of roadIDs, return false if the route start and end links are inconsistent 
	 */
	public boolean updateRouteByRoadName(List<String> route) {
		List<Road> newPath = new ArrayList<Road>();
		for(String rid: route) {
			Road r = ContextCreator.getCityContext().findRoadWithOrigID(rid);
			if(r != null) {
				newPath.add(r);
			}
			else {
				return false;
			}
		}
	    return updateRoute(newPath);
	}
	
	/**
	 * Update route based on list of roads. The route must start from the
	 * vehicle's current road; its terminal road becomes the current trip
	 * destination so trace-replay callers can replace the remaining route.
	 */
	public boolean updateRoute(List<Road> newPath) {
		if (newPath == null || newPath.isEmpty()) {
			ContextCreator.logger.warn("updateRoute skipped for vehicle " + this.getID() + " because the route is empty.");
			return false;
		}
		if (!RouteContext.isRouteAccessible(newPath, getAccessCategory(), canLeaveRestrictedOrigin())) return false;
		if (this.road == null) {
			ContextCreator.logger.warn("updateRoute skipped for vehicle " + this.getID()
					+ " because current road is null.");
			return false;
		}
		for(Road r: newPath) {
			if (r == null) {
				ContextCreator.logger.warn("updateRoute skipped for vehicle " + this.getID()
						+ " because the route contains a null road.");
				return false;
			}
		}
		if(this.road != newPath.get(0)) {
			ContextCreator.logger.warn("updateRoute skipped for vehicle " + this.getID()
					+ " because route starts from " + roadLabel(newPath.get(0))
					+ " but current road is " + roadLabel(this.road) + ".");
			return false;
		}
		Road terminalRoad = newPath.get(newPath.size() - 1);
		if (this.destRoad_ != terminalRoad) {
			ContextCreator.logger.info("updateRoute: vehicle " + this.getID()
					+ " destination road changed from " + roadLabel(this.destRoad_)
					+ " to " + roadLabel(terminalRoad) + ".");
			this.destRoad_ = terminalRoad;
			int terminalZone = terminalRoad.getNeighboringZone(true);
			if (terminalZone >= 0 && ContextCreator.getZoneContext().get(terminalZone) != null) {
				this.destinationID = terminalZone;
				if (!this.activityPlan.isEmpty()) {
					double departureTime = this.activityPlan.get(0).getDepartureTime();
					this.activityPlan.set(0, new Plan(terminalZone, terminalRoad.getID(), departureTime));
				}
			} else {
				ContextCreator.logger.warn("updateRoute: terminal road " + roadLabel(terminalRoad)
						+ " has no valid arrival zone; destination zone remains " + this.destinationID + ".");
			}
		}
		// Vehicle departured
		this.atOrigin = false;
		this.clearShadowImpact();
		this.roadPath = newPath;
		this.waitingForLaneAccess = false;
		this.setDistToTravelEstimate(this.routeDistanceFromCurrentPosition(this.roadPath));
		if (newPath.size() < 2) {
			// Intentional same-road / one-road route: arrive immediately instead of rerouting forever.
			this.nextRoad_ = null;
			this.setShadowImpact();
			return true;
		}
		this.nextRoad_ = newPath.get(1);
		this.setShadowImpact();
		this.assignNextLane();
		return true;
	}
	
	/**
	 * Map the front bumper's logical downstream distance to another lane on the same road.
	 * Lane control points are used only to interpolate geometry; their spacing does
	 * not determine longitudinal progress.
	 */
	public double distanceInNewLane(Lane plane) {
		if (plane == null || this.getLane() == null) return Double.NaN;
		if (this.getLane() == plane) return this.distance_;
		if (plane == resolveLane(this.cachedProjectionLane_)) return this.cachedProjectionDistance_;

		Lane.ArcGeometry geometry = this.buildLaneGeometry(plane);
		double fraction = this.logicalRoadFraction(this.getLane(), this.distance_);
		LanePosition position = this.lanePositionAtRoadFraction(
				geometry, fraction, this.lanePositionScratchA_);
		this.cachedProjectionLane_ = LaneRef.of(plane);
		this.cachedProjectionDistance_ = position == null ? Double.NaN : position.logicalDistance;
		return this.cachedProjectionDistance_;
	}

	private double logicalRoadFraction(Lane referenceLane, double distanceToJunction) {
		if (referenceLane == null || !Double.isFinite(distanceToJunction)) return Double.NaN;
		double logicalLength = referenceLane.getLength();
		if (!Double.isFinite(logicalLength) || logicalLength <= 0.0) return Double.NaN;
		return Math.max(0.0, Math.min(1.0, distanceToJunction / logicalLength));
	}

	private Lane.ArcGeometry buildLaneGeometry(Lane geometryLane) {
		return geometryLane == null ? null : geometryLane.getArcGeometry();
	}

	private LanePosition lanePositionAtRoadFraction(Lane.ArcGeometry geometry,
			double downstreamFraction, LanePosition result) {
		if (geometry == null || !Double.isFinite(downstreamFraction)) return null;
		double logicalLength = geometry.getLane().getLength();
		if (!Double.isFinite(logicalLength) || logicalLength <= 0.0) return null;
		double fraction = Math.max(0.0, Math.min(1.0, downstreamFraction));
		double fromUpstream = (1.0 - fraction) * geometry.getGeometricLength();
		int segmentIndex = -1;
		for (int i = 0; i < geometry.size() - 1; i++) {
			double segmentLength = geometry.cumulativeAt(i + 1) - geometry.cumulativeAt(i);
			if (segmentLength <= COINCIDENT_WAYPOINT_TOLERANCE_METERS) continue;
			if (fromUpstream <= geometry.cumulativeAt(i + 1) + 1e-9) {
				segmentIndex = i;
				break;
			}
		}
		if (segmentIndex < 0) {
			for (int i = geometry.size() - 2; i >= 0; i--) {
				if (geometry.cumulativeAt(i + 1) - geometry.cumulativeAt(i)
						> COINCIDENT_WAYPOINT_TOLERANCE_METERS) {
					segmentIndex = i;
					break;
				}
			}
		}
		if (segmentIndex < 0) return null;
		double segmentLength = geometry.cumulativeAt(segmentIndex + 1)
				- geometry.cumulativeAt(segmentIndex);
		double param = Math.max(0.0, Math.min(1.0,
				(fromUpstream - geometry.cumulativeAt(segmentIndex)) / segmentLength));
		Coordinate upstream = geometry.coordinateAt(segmentIndex);
		Coordinate downstream = geometry.coordinateAt(segmentIndex + 1);
		double upstreamZ = Double.isFinite(upstream.z) ? upstream.z : 0.0;
		double downstreamZ = Double.isFinite(downstream.z) ? downstream.z : upstreamZ;
		result.logicalDistance = fraction * logicalLength;
		result.coordinate.x = upstream.x + param * (downstream.x - upstream.x);
		result.coordinate.y = upstream.y + param * (downstream.y - upstream.y);
		result.coordinate.z = upstreamZ + param * (downstreamZ - upstreamZ);
		result.segmentIndex = segmentIndex;
		return result;
	}

	static NormalizedArcPosition interpolateNormalizedArc(ArrayList<Coordinate> coordinates,
			double[] cumulative, double geometricLength, double downstreamFraction) {
		if (coordinates == null || cumulative == null || coordinates.size() < 2
				|| cumulative.length != coordinates.size() || !Double.isFinite(geometricLength)
				|| geometricLength <= COINCIDENT_WAYPOINT_TOLERANCE_METERS
				|| !Double.isFinite(downstreamFraction)) return null;
		double fraction = Math.max(0.0, Math.min(1.0, downstreamFraction));
		double fromUpstream = (1.0 - fraction) * geometricLength;
		int segmentIndex = -1;
		for (int i = 0; i < coordinates.size() - 1; i++) {
			double segmentLength = cumulative[i + 1] - cumulative[i];
			if (segmentLength <= COINCIDENT_WAYPOINT_TOLERANCE_METERS) continue;
			if (fromUpstream <= cumulative[i + 1] + 1e-9) {
				segmentIndex = i;
				break;
			}
		}
		if (segmentIndex < 0) {
			for (int i = coordinates.size() - 2; i >= 0; i--) {
				if (cumulative[i + 1] - cumulative[i]
						> COINCIDENT_WAYPOINT_TOLERANCE_METERS) {
					segmentIndex = i;
					break;
				}
			}
		}
		if (segmentIndex < 0) return null;
		double segmentLength = cumulative[segmentIndex + 1] - cumulative[segmentIndex];
		double param = Math.max(0.0, Math.min(1.0,
				(fromUpstream - cumulative[segmentIndex]) / segmentLength));
		Coordinate upstream = coordinates.get(segmentIndex);
		Coordinate downstream = coordinates.get(segmentIndex + 1);
		double upstreamZ = Double.isFinite(upstream.z) ? upstream.z : 0.0;
		double downstreamZ = Double.isFinite(downstream.z) ? downstream.z : upstreamZ;
		return new NormalizedArcPosition(new Coordinate(
				upstream.x + param * (downstream.x - upstream.x),
				upstream.y + param * (downstream.y - upstream.y),
				upstreamZ + param * (downstreamZ - upstreamZ)), segmentIndex);
	}

	private double laneChangeDurationSeconds(double lateralDistanceMeters) {
		double lateralSpeed = GlobalVariables.LANE_CHANGE_LATERAL_SPEED;
		if (!Double.isFinite(lateralSpeed) || lateralSpeed <= 0.0) lateralSpeed = 1.0;
		double minDuration = GlobalVariables.LANE_CHANGE_MIN_DURATION;
		if (!Double.isFinite(minDuration) || minDuration <= 0.0) {
			minDuration = Math.max(0.001, GlobalVariables.SIMULATION_STEP_SIZE);
		}
		return Math.max(minDuration, Math.max(0.0, lateralDistanceMeters) / lateralSpeed);
	}

	private double lateralDistanceAtFraction(Lane first, Lane second, double fraction) {
		Lane.ArcGeometry firstGeometry = this.buildLaneGeometry(first);
		Lane.ArcGeometry secondGeometry = this.buildLaneGeometry(second);
		LanePosition firstPosition = this.lanePositionAtRoadFraction(
				firstGeometry, fraction, this.lanePositionScratchA_);
		LanePosition secondPosition = this.lanePositionAtRoadFraction(
				secondGeometry, fraction, this.lanePositionScratchB_);
		return this.lateralSeparationMeters(firstGeometry, firstPosition, secondPosition);
	}

	private double lateralSeparationMeters(Lane.ArcGeometry sourceGeometry,
			LanePosition sourcePosition, LanePosition targetPosition) {
		if (sourceGeometry == null || sourcePosition == null || targetPosition == null) {
			return Double.NaN;
		}
		double totalSeparation = this.distance2(
				sourcePosition.coordinate, targetPosition.coordinate,
				this.laneChangeSeparationScratch_);
		if (!Double.isFinite(totalSeparation) || totalSeparation <= 0.0) return Double.NaN;
		Coordinate segmentStart = sourceGeometry.coordinateAt(sourcePosition.segmentIndex);
		Coordinate segmentEnd = sourceGeometry.coordinateAt(sourcePosition.segmentIndex + 1);
		double tangentLength = this.distance2(
				segmentStart, segmentEnd, this.laneChangeTangentScratch_);
		if (!Double.isFinite(tangentLength) || tangentLength <= 0.0
				|| !Double.isFinite(this.laneChangeTangentScratch_[1])
				|| !Double.isFinite(this.laneChangeSeparationScratch_[1])) {
			return totalSeparation;
		}
		double bearingDifference = Math.toRadians(
				this.laneChangeSeparationScratch_[1] - this.laneChangeTangentScratch_[1]);
		double lateralDistance = Math.abs(totalSeparation * Math.sin(bearingDifference));
		return Double.isFinite(lateralDistance) && lateralDistance > 0.05
				? lateralDistance : Double.NaN;
	}

	/**
	 * Exact preparation boundary requested for mandatory multi-lane maneuvers:
	 * exclusion threshold + 0.1 m + speed times every remaining maneuver duration.
	 */
	private double mandatoryLaneChangePreparationDistance() {
		double preparation = GlobalVariables.NO_LANECHANGING_LENGTH
				+ MANDATORY_LANE_CHANGE_THRESHOLD_BUFFER_METERS;
		if (this.road == null || this.getLane() == null) return preparation;
		Lane routeLane = this.targetLane();
		if (routeLane == null || routeLane == this.getLane()) return preparation;
		int currentIndex = this.road.getLaneIndex(this.getLane());
		int targetIndex = this.road.getLaneIndex(routeLane);
		if (currentIndex < 0 || targetIndex < 0) return preparation;
		double fraction = this.logicalRoadFraction(this.getLane(), this.distance_);
		if (!Double.isFinite(fraction)) return preparation;
		long geometryEpoch = Lane.getArcGeometryEpoch();
		double remainingDuration = this.mandatoryRemainingManeuverDurationSeconds_;
		boolean cached = resolveLane(this.mandatoryPreparationSourceLane_) == this.getLane()
				&& resolveLane(this.mandatoryPreparationTargetLane_) == routeLane
				&& this.mandatoryPreparationGeometryEpoch_ == geometryEpoch
				&& Double.doubleToLongBits(this.mandatoryPreparationDistance_)
						== Double.doubleToLongBits(this.distance_)
				&& Double.isFinite(remainingDuration);
		if (!cached) {
			remainingDuration = 0.0;
			int direction = targetIndex > currentIndex ? 1 : -1;
			for (int index = currentIndex; index != targetIndex; index += direction) {
				Lane from = this.road.getLane(index);
				Lane to = this.road.getLane(index + direction);
				double lateralDistance = this.lateralDistanceAtFraction(from, to, fraction);
				if (!Double.isFinite(lateralDistance) || lateralDistance <= 0.0) {
					lateralDistance = Math.max(0.1, GlobalVariables.LANE_WIDTH);
				}
				remainingDuration += this.laneChangeDurationSeconds(lateralDistance);
			}
			this.mandatoryPreparationSourceLane_ = this.lane;
			this.mandatoryPreparationTargetLane_ = LaneRef.of(routeLane);
			this.mandatoryPreparationDistance_ = this.distance_;
			this.mandatoryRemainingManeuverDurationSeconds_ = remainingDuration;
			this.mandatoryPreparationGeometryEpoch_ = geometryEpoch;
		}
		double longitudinalSpeed = Math.max(0.0, this.currentSpeed_);
		return preparation + longitudinalSpeed * remainingDuration;
	}

	/**
	 * The normal route-required lane-changing boundary already includes the
	 * configured endpoint buffer and the distance needed for the remaining
	 * physical lateral maneuvers.
	 */
	private boolean isWithinNoLaneChangingArea() {
		return this.getLane() != null && Double.isFinite(this.distance_)
				&& this.distance_ <= this.mandatoryLaneChangePreparationDistance();
	}

	/**
	 * A lane is clear only when it has no physical occupant.
	 * Active lane changes count as occupants even though their vehicles remain in
	 * their source-lane lists until the physical maneuver completes.
	 */
	private boolean isLaneClear(Lane targetLane) {
		Road targetRoad = targetLane == null ? null : targetLane.getRoad();
		return targetRoad != null
				&& targetLane.nVehicles() == 0
				&& targetLane.firstVehicle() == null
				&& targetLane.lastVehicle() == null
				&& targetRoad.getLaneChangeReservationBlocker(targetLane, this) == null;
	}

	/** Begin a physical lane-change maneuver; lane-list membership swaps at completion. */
	public boolean changeLane(Lane plane) {
		if (plane == null || this.getLane() == null || this.road == null || plane == this.getLane()
				|| !plane.isAccessAllowed(getAccessCategory())
				|| this.isLaneChanging() || !this.onLane || !this.onRoad
				|| this.road instanceof ConnectorRoad || this.road.getControlType() == Road.COSIM
				|| plane.getRoad() != this.road
				|| Math.abs(this.road.getLaneIndex(plane) - this.road.getLaneIndex(this.getLane())) != 1) {
			return false;
		}
		double fraction = this.logicalRoadFraction(this.getLane(), this.distance_);
		Lane.ArcGeometry sourceGeometry = this.buildLaneGeometry(this.getLane());
		Lane.ArcGeometry targetGeometry = this.buildLaneGeometry(plane);
		LanePosition sourcePosition = this.lanePositionAtRoadFraction(
				sourceGeometry, fraction, this.lanePositionScratchA_);
		LanePosition targetPosition = this.lanePositionAtRoadFraction(
				targetGeometry, fraction, this.lanePositionScratchB_);
		if (sourcePosition == null || targetPosition == null) return false;
		double lateralDistance = this.lateralSeparationMeters(
				sourceGeometry, sourcePosition, targetPosition);
		if (!Double.isFinite(lateralDistance) || lateralDistance <= 0.0) {
			lateralDistance = Math.max(0.1, GlobalVariables.LANE_WIDTH);
		}
		this.laneChangeSourceLane_ = this.lane;
		this.laneChangeTargetLane_ = LaneRef.of(plane);
		this.laneChangeElapsedSeconds_ = 0.0;
		this.laneChangeLateralDistanceMeters_ = lateralDistance;
		this.laneChangeDurationSeconds_ = this.laneChangeDurationSeconds(lateralDistance);
		this.laneChangeSourceGeometry_ = sourceGeometry;
		this.laneChangeTargetGeometry_ = targetGeometry;
		if (!this.road.registerLaneChangeReservation(plane, this)) {
			this.clearLaneChangeManeuverFields();
			return false;
		}
		return true;
	}

	public boolean isLaneChanging() {
		return resolveLane(this.laneChangeSourceLane_) != null && resolveLane(this.laneChangeTargetLane_) != null;
	}

	public Lane getLaneChangeTargetLane() {
		return resolveLane(this.laneChangeTargetLane_);
	}

	public double getLaneChangeElapsedSeconds() {
		return this.laneChangeElapsedSeconds_;
	}

	public double getLaneChangeDurationSeconds() {
		return this.laneChangeDurationSeconds_;
	}

	public double getLaneChangeLateralDistanceMeters() {
		return this.laneChangeLateralDistanceMeters_;
	}

	/** Logical distance from the projected front bumper to the target lane's end. */
	public double getLaneChangeReservedDistance(Lane requestedLane) {
		if (!this.isLaneChanging() || requestedLane != resolveLane(this.laneChangeTargetLane_)) return Double.NaN;
		double fraction = this.logicalRoadFraction(resolveLane(this.laneChangeSourceLane_), this.distance_);
		return Double.isFinite(fraction) ? fraction * requestedLane.getLength() : Double.NaN;
	}

	/** Distance occupied by this vehicle on a physical or reserved lane. */
	public double getDistanceOnLaneForSafety(Lane requestedLane) {
		if (requestedLane == null) return Double.NaN;
		if (requestedLane == this.getLane()) return this.distance_;
		return this.getLaneChangeReservedDistance(requestedLane);
	}

	public boolean restoreLaneChangeManeuver(Lane targetLane, double elapsedSeconds,
			double durationSeconds, double lateralDistanceMeters) {
		if (this.isLaneChanging() || targetLane == null || this.getLane() == null || this.road == null
				|| targetLane.getRoad() != this.road
				|| Math.abs(this.road.getLaneIndex(targetLane) - this.road.getLaneIndex(this.getLane())) != 1
				|| this.road instanceof ConnectorRoad || this.road.getControlType() == Road.COSIM) {
			return false;
		}
		double fraction = this.logicalRoadFraction(this.getLane(), this.distance_);
		Lane.ArcGeometry sourceGeometry = this.buildLaneGeometry(this.getLane());
		Lane.ArcGeometry targetGeometry = this.buildLaneGeometry(targetLane);
		LanePosition sourcePosition = this.lanePositionAtRoadFraction(
				sourceGeometry, fraction, this.lanePositionScratchA_);
		LanePosition targetPosition = this.lanePositionAtRoadFraction(
				targetGeometry, fraction, this.lanePositionScratchB_);
		if (sourcePosition == null || targetPosition == null) return false;
		double actualLateralDistance = this.lateralSeparationMeters(
				sourceGeometry, sourcePosition, targetPosition);
		if (!Double.isFinite(lateralDistanceMeters) || lateralDistanceMeters <= 0.0) {
			lateralDistanceMeters = Double.isFinite(actualLateralDistance) && actualLateralDistance > 0.0
					? actualLateralDistance : Math.max(0.1, GlobalVariables.LANE_WIDTH);
		}
		if (!Double.isFinite(durationSeconds) || durationSeconds <= 0.0) {
			durationSeconds = this.laneChangeDurationSeconds(lateralDistanceMeters);
		}
		this.laneChangeSourceLane_ = this.lane;
		this.laneChangeTargetLane_ = LaneRef.of(targetLane);
		this.laneChangeElapsedSeconds_ = Math.max(0.0, Math.min(durationSeconds, elapsedSeconds));
		this.laneChangeDurationSeconds_ = durationSeconds;
		this.laneChangeLateralDistanceMeters_ = lateralDistanceMeters;
		this.laneChangeSourceGeometry_ = sourceGeometry;
		this.laneChangeTargetGeometry_ = targetGeometry;
		if (!this.road.registerLaneChangeReservation(targetLane, this)) {
			this.clearLaneChangeManeuverFields();
			return false;
		}
		this.refreshActiveLaneChangePose(0.0);
		return true;
	}

	private void refreshActiveLaneChangePose(double forwardDx) {
		if (!this.isLaneChanging()) return;
		double fraction = this.logicalRoadFraction(resolveLane(this.laneChangeSourceLane_), this.distance_);
		LanePosition sourcePosition = this.lanePositionAtRoadFraction(
				this.laneChangeSourceGeometry_, fraction, this.lanePositionScratchA_);
		LanePosition targetPosition = this.lanePositionAtRoadFraction(
				this.laneChangeTargetGeometry_, fraction, this.lanePositionScratchB_);
		if (sourcePosition == null || targetPosition == null) {
			this.cancelLaneChangeManeuver();
			return;
		}
		double linearProgress = this.laneChangeDurationSeconds_ <= 0.0 ? 1.0
				: Math.max(0.0, Math.min(1.0,
						this.laneChangeElapsedSeconds_ / this.laneChangeDurationSeconds_));
		double progress = linearProgress * linearProgress * (3.0 - 2.0 * linearProgress);
		this.laneChangePreviousCoordScratch_.x = this.currentCoord_.x;
		this.laneChangePreviousCoordScratch_.y = this.currentCoord_.y;
		this.laneChangePreviousCoordScratch_.z = this.currentCoord_.z;
		this.setCurrentCoordInternal(
				sourcePosition.coordinate.x + progress
						* (targetPosition.coordinate.x - sourcePosition.coordinate.x),
				sourcePosition.coordinate.y + progress
						* (targetPosition.coordinate.y - sourcePosition.coordinate.y),
				sourcePosition.coordinate.z + progress
						* (targetPosition.coordinate.z - sourcePosition.coordinate.z));
		this.laneChangedSinceSnapshot_ = true;
		this.bearing_ = laneChangeBearing(sourcePosition, targetPosition, progress, forwardDx);
		this.currentSegmentIdx_ = sourcePosition.segmentIndex;
		this.currentLaneSlope_ = resolveLane(this.laneChangeSourceLane_).getSegmentSlope(sourcePosition.segmentIndex);
	}

	private double laneChangeBearing(LanePosition source, LanePosition target,
			double progress, double forwardDx) {
		// The maneuver clock can advance even at a standstill. As lateral motion
		// dominates, fade the travel direction back to the local lane tangent.
		double moved = this.distance2(this.laneChangePreviousCoordScratch_,
				this.currentCoord_, this.laneChangeDistanceAngleScratch_);
		double travel = this.laneChangeDistanceAngleScratch_[1];
		double forward = this.laneChangeSourceGeometry_.getLane().toGeometricDistance(forwardDx);
		double share = moved > COINCIDENT_WAYPOINT_TOLERANCE_METERS && Double.isFinite(travel)
				? forward / moved : 0.0;
		double weight = 2.0 * share * share; // full travel bearing when forward >= lateral
		if (weight >= 1.0) return travel;
		double from = segmentBearing(this.laneChangeSourceGeometry_, source.segmentIndex);
		double to = segmentBearing(this.laneChangeTargetGeometry_, target.segmentIndex);
		double tangent = interpolateBearing(from, to, progress);
		return weight > 0.0 ? interpolateBearing(tangent, travel, weight) : tangent;
	}

	private double segmentBearing(Lane.ArcGeometry geometry, int segment) {
		double distance = this.distance2(geometry.coordinateAt(segment), geometry.coordinateAt(segment + 1),
				this.laneChangeTangentScratch_);
		double bearing = this.laneChangeTangentScratch_[1];
		return distance > COINCIDENT_WAYPOINT_TOLERANCE_METERS && Double.isFinite(bearing)
				? bearing : this.bearing_;
	}

	private static double interpolateBearing(double from, double to, double fraction) {
		double turn = Math.IEEEremainder(to - from, 360.0);
		return Math.IEEEremainder(from + fraction * turn, 360.0);
	}

	private double updateActiveLaneChangeByDx(double requestedDx) {
		if (!this.isLaneChanging()) return this.updateCoordByDx(requestedDx);
		double oldSpeed = this.currentSpeed_;
		double step = Math.max(0.001, GlobalVariables.SIMULATION_STEP_SIZE);
		double actualDx = Math.max(0.0, Math.min(Math.max(0.0, requestedDx), this.distance_));
		this.accRate_ = Math.max(this.maxDeceleration_,
				2.0 * (actualDx - oldSpeed * step) / (step * step));
		this.currentSpeed_ = Math.max(0.0, oldSpeed + this.accRate_ * step);
		this.distance_ = Math.max(0.0, this.distance_ - actualDx);
		this.laneChangeElapsedSeconds_ = Math.min(this.laneChangeDurationSeconds_,
				this.laneChangeElapsedSeconds_ + step);
		this.refreshActiveLaneChangePose(actualDx);
		if (this.isLaneChanging()
				&& this.laneChangeElapsedSeconds_ + 1e-9 >= this.laneChangeDurationSeconds_) {
			this.completeLaneChangeManeuver();
		}
		return actualDx;
	}

	private void completeLaneChangeManeuver() {
		if (!this.isLaneChanging() || this.road == null) return;
		Lane targetLane = resolveLane(this.laneChangeTargetLane_);
		Lane.ArcGeometry targetGeometry = this.laneChangeTargetGeometry_;
		double fraction = this.logicalRoadFraction(resolveLane(this.laneChangeSourceLane_), this.distance_);
		LanePosition targetPosition = this.lanePositionAtRoadFraction(
				targetGeometry, fraction, this.lanePositionScratchA_);
		if (targetPosition == null) {
			this.cancelLaneChangeManeuver();
			return;
		}
		Road currentRoad = this.road;
		currentRoad.unregisterLaneChangeReservation(this);
		this.clearLaneChangeManeuverFields();
		this.removeFromCurrentLane();
		this.installLanePosition(targetLane, targetGeometry, targetPosition);
		this.insertToLane(targetLane);
		this.recheckNextLaneAfterManeuver();
		this.nosingFlag = false;
		this.lcBlockedTicks_ = 0;
	}

	/**
	 * A route refresh during a maneuver still sees the source lane. Once the
	 * new lane is registered, a stale target can force an unnecessary return
	 * maneuver and leave two queues waiting for each other at the junction.
	 */
	private void recheckNextLaneAfterManeuver() {
		if (!this.nextLaneFromRoute_ || !this.hasIncompleteMandatoryLaneChange()
				|| !this.nextRoadMatchesPath() || this.roadPath.get(0) != this.road
				|| this.road.getControlType() == Road.COSIM) return;

		// Rank all candidates as in assignNextLane(), including the next turn
		// and lane access. Never reroute or start recovery from inside move().
		Lane candidate = this.selectRoutePreparedNextLane(this.nextRoad_.getLanes());
		if (this.isDirectLaneTransition(this.getLane(), candidate)) {
			this.setNextLaneTarget(candidate, true);
		}
	}

	private void installLanePosition(Lane targetLane, Lane.ArcGeometry geometry,
			LanePosition position) {
		this.distance_ = position.logicalDistance;
		this.setCurrentCoordInternal(position.coordinate);
		this.coordMap.clear();
		for (int i = position.segmentIndex + 1; i < geometry.size(); i++) {
			this.coordMap.add(new Coordinate(geometry.coordinateAt(i)));
		}
		if (this.coordMap.isEmpty()) this.coordMap.add(targetLane.getEndCoord());
		this.currentSegmentIdx_ = position.segmentIndex;
		this.currentLaneSlope_ = targetLane.getSegmentSlope(position.segmentIndex);
		// At the endpoint there may be no distinct forward waypoint to aim at.
		this.bearing_ = segmentBearing(geometry, position.segmentIndex);
		this.updateBearingAndNextDistanceToCoordMap(targetLane);
	}

	/** Cancel native lateral state before an external-control or road lifecycle change. */
	public void cancelLaneChangeForRoadLifecycle() {
		this.cancelLaneChangeManeuver();
	}
	private void cancelLaneChangeManeuver() {
		Road currentRoad = this.road;
		if (currentRoad != null) currentRoad.unregisterLaneChangeReservation(this);
		this.clearLaneChangeManeuverFields();
	}

	private void clearLaneChangeManeuverFields() {
		this.laneChangeSourceLane_ = null;
		this.laneChangeTargetLane_ = null;
		this.laneChangeElapsedSeconds_ = 0.0;
		this.laneChangeDurationSeconds_ = 0.0;
		this.laneChangeLateralDistanceMeters_ = 0.0;
		this.laneChangeSourceGeometry_ = null;
		this.laneChangeTargetGeometry_ = null;
	}

	static final class NormalizedArcPosition {
		final Coordinate coordinate;
		final int segmentIndex;

		NormalizedArcPosition(Coordinate coordinate, int segmentIndex) {
			this.coordinate = coordinate;
			this.segmentIndex = segmentIndex;
		}
	}
	private static final class LanePosition {
		double logicalDistance;
		final Coordinate coordinate = new Coordinate();
		int segmentIndex;
	}
	private void updateBearingAndNextDistanceToCoordMap() {
		this.updateBearingAndNextDistanceToCoordMap(this.onLane ? this.getLane() : null);
	}

	private void updateBearingAndNextDistanceToCoordMap(Lane distanceLane) {
		double previousBearing = Double.isFinite(this.bearing_) ? this.bearing_ : 0.0;
		this.bearing_ = previousBearing;
		this.nextDistance_ = 0.0;
		Coordinate current = this.currentCoord_;
		if (current == null || this.coordMap.isEmpty()) {
			return;
		}

		double[] distanceAndAngle = new double[2];
		double distanceToFirst =
				ContextCreator.getCityContext().getDistance(current, this.coordMap.get(0));
		if (Double.isFinite(distanceToFirst) && distanceToFirst >= 0.0) {
			this.nextDistance_ = distanceLane == null
					? distanceToFirst : distanceLane.toLogicalDistance(distanceToFirst);
		}

		// Keep nextDistance_ tied to the first waypoint, but look past every
		// coincident leading point when choosing a heading.
		for (Coordinate target : this.coordMap) {
			double distance = this.distance2(current, target, distanceAndAngle);
			if (!Double.isFinite(distance)
					|| distance <= COINCIDENT_WAYPOINT_TOLERANCE_METERS) {
				continue;
			}
			if (Double.isFinite(distanceAndAngle[1])) {
				this.bearing_ = distanceAndAngle[1];
			}
			return;
		}
		this.bearing_ = previousBearing;
	}

	/**
	 * Continue an existing traversal onto a new segment at its upstream boundary.
	 * Fresh physical-road departures use an interior front position in enterNetwork().
	 * @param plane Target lane
	 */
	public void appendToLane(Lane plane) {
		if (plane != null) {
			this.distance_ = this.distance_ + plane.getLength();
			
			ArrayList<Coordinate> coords = plane.getCoords();
			double accDist = plane.getLength();
			for (int i = 0; i < coords.size() - 1; i++) {
				accDist -= plane.toLogicalDistance(distance(coords.get(i), coords.get(i+1)));
				if (this.distance_ + 1e-4 >= accDist) { // Find the first pt in CoordMap that has smaller distance_
					for (int j = i + 1; j < coords.size(); j++) { // Add the rest coords into the CoordMap
						coordMap.add(coords.get(j));
					}
					currentSegmentIdx_ = i;
					currentLaneSlope_ = plane.getSegmentSlope(i);
					break;
				}
			}
			if (coordMap.size() == 0) {
				ContextCreator.logger.error("Lane changing error, could not find coordMap for the target lane:" + getLane().getID() + ", accDist: " + accDist+ ", distance: "+ this.distance_);
			}
			this.updateBearingAndNextDistanceToCoordMap(plane);
			this.insertToLane(plane);
			this.setNextLaneTarget(null);
		} else {
			ContextCreator.logger.error("There is no target lane to set!");
		}
		if (Double.isNaN(distance_)) {
			ContextCreator.logger.error("distance_ is NaN in append for " + this);
		}
	}

	/**
	 * Insert vehicle into plane at the location between the leadVehicle and
	 * @param plane Target lane
	 * @param leadVehicle The in front vehicle
	 * @param lagVehicle The behind vehicle
	 */
	public void insertToLane(Lane plane) {
		Vehicle leadVehicle = null;
		Vehicle lagVehicle = null;
		
		Vehicle toCheckVeh = plane.firstVehicle();
		while (toCheckVeh != null) { // find where to insert the veh
			 if(toCheckVeh.getDistanceToNextJunction() < this.distance_) {
				 leadVehicle = toCheckVeh;
				 toCheckVeh = toCheckVeh.trailing();
			 }
			 else {
				 lagVehicle = toCheckVeh;
				 break;
			 }
		}
		if (leadVehicle != null) {
			this.leading(leadVehicle);
			if(this.leading_!=null) this.leading_.trailing(this);
			else plane.firstVehicle(this);
			if (lagVehicle != null) {
				this.trailing(lagVehicle);
				if(this.trailing_!=null) this.trailing_.leading(this);
				else plane.lastVehicle(this);
			} else {
				plane.lastVehicle(this);
			}
		} else if (lagVehicle != null) {
			plane.firstVehicle(this);
			this.trailing(lagVehicle);
			if(this.trailing_!=null) this.trailing_.leading(this);
			else {
				plane.lastVehicle(this);
			}
		} else {
			plane.firstVehicle(this);
			plane.lastVehicle(this);
		}

		this.lane = LaneRef.of(plane);
		this.getLane().addOneVehicle();
		this.onLane = true;
	}
	
	/**
	 * Update coordinates of vehicles given the lane and distance
	 */
	public void teleportToLane(Lane lane, double distance) {
		this.requireNoPendingRecoveryForPositioning();
		if(distance <= lane.getLength()) {
			this.distance_ = distance;
			Vehicle leadVehicle = null;
			Vehicle lagVehicle = null;
			
			Vehicle toCheckVeh = lane.firstVehicle();
			while (toCheckVeh != null) { // find where to insert the veh
				 if(toCheckVeh.getDistanceToNextJunction() < distance) {
					 leadVehicle = toCheckVeh;
					 toCheckVeh = toCheckVeh.trailing();
				 }
				 else {
					 lagVehicle = toCheckVeh;
					 break;
				 }
			}
			if (leadVehicle != null) {
				this.leading(leadVehicle);
				if(this.leading_!=null) this.leading_.trailing(this);
				else lane.firstVehicle(this);
				if (lagVehicle != null) {
					this.trailing(lagVehicle);
					if(this.trailing_!=null) this.trailing_.leading(this);
					else lane.lastVehicle(this);
				} else {
					lane.lastVehicle(this);
				}
			} else if (lagVehicle != null) {
				lane.firstVehicle(this);
				this.trailing(lagVehicle);
				if(this.trailing_!=null) this.trailing_.leading(this);
				else {
					lane.lastVehicle(this);
				}
			} else {
				lane.firstVehicle(this);
				lane.lastVehicle(this);
			}
			
			ArrayList<Coordinate> coords = lane.getCoords();
			coordMap.clear();
			double accDist = lane.getLength();
			boolean positioned = false;
			for (int i = 0; i < coords.size() - 1; i++) {
				Coordinate upstream = coords.get(i);
				Coordinate downstream = coords.get(i + 1);
				double geometricSegmentDistance =
						ContextCreator.getCityContext().getDistance(upstream, downstream);
				double segmentDistance = lane.toLogicalDistance(geometricSegmentDistance);
				if (!Double.isFinite(segmentDistance) || segmentDistance <= 1e-9) {
					continue;
				}
				accDist -= segmentDistance;
				if (this.distance_ + 1e-4 >= accDist) { // Find the first pt in CoordMap that has smaller distance_, add noise to avoid numerical issue
					double distanceToDownstream = Math.max(0.0,
							Math.min(segmentDistance, this.distance_ - accDist));
					double distanceFromUpstream = segmentDistance - distanceToDownstream;
					double fraction = Math.max(0.0, Math.min(1.0,
							distanceFromUpstream / segmentDistance));
					this.setCurrentCoord(new Coordinate(
							upstream.x + fraction * (downstream.x - upstream.x),
							upstream.y + fraction * (downstream.y - upstream.y),
							upstream.z + fraction * (downstream.z - upstream.z)));
					double[] distAndAngle = new double[2];
					double horizontalDistance = this.distance2(upstream, downstream, distAndAngle);
					if (horizontalDistance > COINCIDENT_WAYPOINT_TOLERANCE_METERS
							&& Double.isFinite(distAndAngle[1])) {
						this.bearing_ = distAndAngle[1];
					}
					
					for (int j = i + 1; j < coords.size(); j++) { // Add the rest coords into the CoordMap
						coordMap.add(coords.get(j));
					}
					currentSegmentIdx_ = i;
					currentLaneSlope_ = lane.getSegmentSlope(i);
					this.updateBearingAndNextDistanceToCoordMap(lane);
					positioned = true;
					break;
				}
			}
			if (!positioned) {
				// A zero-length connector has no heading of its own. Keep the
				// incoming bearing and install the normal end-of-lane sentinel.
				Coordinate endpoint = lane.getEndCoord();
				this.setCurrentCoord(endpoint);
				this.coordMap.add(endpoint);
				this.updateBearingAndNextDistanceToCoordMap(lane);
				this.currentSegmentIdx_ = 0;
				this.currentLaneSlope_ = 0.0;
			}
			this.lane = LaneRef.of(lane);
			this.getLane().addOneVehicle();
			this.onLane = true;
		} else {
			ContextCreator.logger.error("Teleport to lane error, the specified distance" + distance + "is greater than the length of lane " + lane.getID());
		}
	}
	
	public void resetLaneChangeRuntimeState() {
		this.lcAccelerationAdvice_ = Double.POSITIVE_INFINITY;
	}

	private void addLaneChangeAccelerationAdvice(double acc, int reason, boolean ownAdvice) {
		if (Double.isNaN(acc)) {
			return;
		}
		if (acc < this.lcAccelerationAdvice_) {
			this.lcAccelerationAdvice_ = acc;
		}
	}

	/**
	 * Phase 1: evaluate and execute lane-changing decisions.
	 * Must run for ALL vehicles on the road before acceleration decisions,
	 * so that the acceleration is computed against the correct (post-lane-change) leading vehicle.
	 */
	public void calcLaneChangingState(int tickcount) {
		if (this.getLane() == null) return;
		boolean invalidDesiredSpeed = !Double.isFinite(this.desiredSpeed_)
				|| this.desiredSpeed_ <= 0.0;
		if (this.road instanceof ConnectorRoad || this.isLaneChanging()) {
			// Connector occupancy and an already active physical maneuver suppress new
			// lane-changing decisions, but every vehicle still needs a valid target speed.
			if (invalidDesiredSpeed) {
				this.desiredSpeed_ = this.getLane().getRandomFreeSpeed(
						rand_car_follow_only.nextGaussian());
			}
			return;
		}
		if (!this.prepareLaneChangeTarget()) return;
		if (this.getLane() == null || this.road == null || !this.isOnLane()) return;
		this.cachedProjectionLane_ = null;
		if (tickcount % 10 == 0 || invalidDesiredSpeed) {
			this.desiredSpeed_ = this.getLane().getRandomFreeSpeed(rand_car_follow_only.nextGaussian());
		}
		if (this.road.getNumberOfLanes() > 1 && this.isOnLane()) {
			this.makeLaneChangingDecision();
		}
	}

	/**
	 * Phase 2: compute acceleration based on the current (possibly new) leading vehicle.
	 * Called after all lane changes on the road are finalized and the macro list is repaired.
	 */
	public void calcAccState() {
		if (this.road != null && this.road.getControlType() != Road.COSIM) {
			this.desiredSpeed_ = Math.min(this.desiredSpeed_, this.road.getRoundaboutSpeedCap());
		}
		if (!this.accDecided_) {
			this.makeAcceleratingDecision();
		} else {
			this.accDecided_ = false;
			this.ensureAccelerationPlan(this.accRate_);
		}
	}

	/**
	 * The Car-Following model calculates the acceleration rate based on interaction
	 * with other vehicles (car following or lane changing). 
	 * 
	 * This function updates accRate_ at the end.
	 */
	public void makeAcceleratingDecision() {
		if (this.road != null && this.road.getControlType() != Road.COSIM) {
			this.desiredSpeed_ = Math.min(this.desiredSpeed_, this.road.getRoundaboutSpeedCap());
		}
		double aZ = this.accRate_; /* car-following */
		double acc = this.maxAcceleration_; /* returned rate */
		if (this.isOnLane()) {
			/*
			 * Vehicle will have acceleration rate based on car following if it is not
			 * in yielding or nosing state
			 */
			if (!this.nosingFlag && !this.yieldingFlag) {
				aZ = this.road != null && this.road.isRealizingMovement()
						? followingRate(stepLeader()) : calcCarFollowingRate(vehicleAhead());
			} else if (this.nosingFlag) {
				aZ = this.nosing();
			} else if (this.yieldingFlag) {
				aZ = this.yielding();
			}

		if ("LC2013".equals(GlobalVariables.LANE_CHANGING_MODEL) && this.lcAccelerationAdvice_ < aZ) {
			aZ = this.lcAccelerationAdvice_;
		}

		if (aZ < acc)
			acc = aZ; // car-following rate

		double effMaxDec = effectiveModelMaxDeceleration();
		if (acc < effMaxDec) {
			acc = effMaxDec;
		}
	} else {
			// Vehicle is at an intersection, handle it with a different (here simplified)
			// process
			acc = 0;
		}
		
		if (!Double.isFinite(acc)) {
			ContextCreator.logger.error("Invalid planned acceleration " + acc + " for " + this);
			acc = 0.0;
		}
		this.plannedAcceleration_ = constrainRoundaboutAcceleration(acc);
		this.hasAccelerationPlan_ = true;
	}

	private transient Road curveLookaheadRoad, curveLookaheadNext;
	private transient List<Road> curveLookaheadRoute;
	private transient int curveLookaheadRouteSize = -1;
	private transient double curveLookaheadBraking, curveEnvelopeAtRoadEnd = Double.POSITIVE_INFINITY;

	/** Cache bounded route lookahead when a segment, route, or grade changes, not every movement tick. */
	private double roundaboutEnvelopeAtRoadEnd(double braking) {
		int size = this.roadPath == null ? 0 : this.roadPath.size();
		if (this.curveLookaheadRoad == this.road && this.curveLookaheadNext == this.nextRoad_
				&& this.curveLookaheadRoute == this.roadPath && this.curveLookaheadRouteSize == size
				&& this.curveLookaheadBraking == braking) return this.curveEnvelopeAtRoadEnd;
		this.curveLookaheadRoad = this.road;
		this.curveLookaheadNext = this.nextRoad_;
		this.curveLookaheadRoute = this.roadPath;
		this.curveLookaheadRouteSize = size;
		this.curveLookaheadBraking = braking;
		double nextCap = this.nextRoad_ == null ? Double.POSITIVE_INFINITY : this.nextRoad_.getRoundaboutSpeedCap();
		double envelope = nextCap * nextCap;
		int start = this.roadPath == null || this.nextRoad_ == null ? -1 : this.roadPath.indexOf(this.nextRoad_);
		double offset = 0.0;
		for (int index = start; start >= 0 && index < size && index < start + 16 && offset <= 500.0; index++) {
			Road upcoming = this.roadPath.get(index);
			if (upcoming == null) break;
			double cap = upcoming.getRoundaboutSpeedCap();
			envelope = Math.min(envelope, cap * cap + 2.0 * braking * offset);
			// Minimum lane length and omitted connector distance brake conservatively early.
			double distance = upcoming.getLength();
			for (Lane candidate : upcoming.getLanes()) distance = Math.min(distance, candidate.getLength());
			if (!Double.isFinite(distance) || distance < 0.0) break;
			offset += distance;
		}
		this.curveEnvelopeAtRoadEnd = envelope;
		return envelope;
	}

	/** The curvature speed envelope applies even when a car-following leader controls acceleration. */
	private double constrainRoundaboutAcceleration(double requested) {
		if (this.road == null || this.road.getControlType() == Road.COSIM) return requested;
		double limit = this.road.getRoundaboutSpeedCap();
		double braking = Math.max(0.1, -effectiveNormalDeceleration());
		double envelope = roundaboutEnvelopeAtRoadEnd(braking);
		if (Double.isFinite(envelope)) {
			double remaining = Math.max(0.0, this.distance_ - this.length());
			limit = Math.min(limit, Math.sqrt(envelope + 2.0 * braking * remaining));
		}
		if (!Double.isFinite(limit)) return requested;
		double bound = (limit - this.currentSpeed_) / GlobalVariables.SIMULATION_STEP_SIZE;
		return Math.min(requested, Math.max(effectiveModelMaxDeceleration(), bound));
	}
	
	/**
	 * Calculate the vehicle acceleration when it is free flow (not doing car following)
	 * 
	 * @return acc Vehicle acceleration
	 */
	public double calcFreeFlowRate() {
		double effNormalDec = effectiveNormalDeceleration();
		double effMaxDec    = effectiveMaxDeceleration();
		double comfortableDec = Math.max(0.1, -effNormalDec);
		
		// road ends
		if (this.nextRoad_ != null && this.road != null && this.road.getID() != this.nextRoad_.getID()) {
			Junction nextJunction = this.nextJunction();
			
			if (!(this.road instanceof ConnectorRoad)
					&& requiresPhysicalStop(nextJunction)) { // brake before entering a connector
				double decTime = this.currentSpeed_ / comfortableDec;
				if (this.distance_ <= 0.5 * this.currentSpeed_ * decTime) {
					return  (Math.max(effMaxDec, - 0.5 * (this.currentSpeed_ * this.currentSpeed_ / this.distance_)));
				}
			}
			
			if (this.nextRoad_.getSpeedLimit() < this.currentSpeed_) { // edge case 2: brake to prepare for entering the next road
				double decTime = (this.currentSpeed_ - this.nextRoad_.getSpeedLimit()) / comfortableDec;
				if (this.distance_ <= 0.5 * (this.currentSpeed_ + this.nextRoad_.getSpeedLimit()) * decTime) {
					return  (Math.max(effMaxDec, - 0.5 * (this.currentSpeed_ * this.currentSpeed_
							- this.nextRoad_.getSpeedLimit() * this.nextRoad_.getSpeedLimit()) / this.distance_));
				}
			}
		}
		
		// free flow
		if (this.currentSpeed_ < this.desiredSpeed_) { // accelerate to reach the desired speed
			return Math.min(this.maxAcceleration(), (this.desiredSpeed_ - this.currentSpeed_) / GlobalVariables.SIMULATION_STEP_SIZE);
		} else { // decelerate if it exceeds the desired speed
			return Math.max(effNormalDec, (this.desiredSpeed_ - this.currentSpeed_) / GlobalVariables.SIMULATION_STEP_SIZE);
		}
	}

	private boolean requiresPhysicalStop(Junction junction) {
		if (junction == null || this.road == null || this.nextRoad_ == null) return false;
		int fromRoadID = this.road.getID();
		int toRoadID = this.nextRoad_.getID();
		if (junction.getMandatoryStopDelay(fromRoadID, toRoadID) > this.stopLineWaitTicks) {
			return true;
		}
		if (junction.getControlType() == Junction.StaticSignal
				|| junction.getControlType() == Junction.DynamicSignal) {
			return junction.getSignalState(fromRoadID, toRoadID) > Signal.Yellow;
		}
		return false;
	}
	
	/**
	 * Calculate the vehicle acceleration based on its distance to front vehicle
	 * 
	 * @param front Front vehicle, can be null which means there is no front vehicle
	 * @return acc Vehicle acceleration
	 */
	public double calcCarFollowingRate(Vehicle front) {
		return followingRate(front == null ? null : front.followingLeader(gapDistance(front)));
	}

	/** Kinematics by value so a worker never dereferences another road's moving vehicle.
	 * Gap is signed at a lane entrance and nonnegative at a following vehicle. */
	public record FollowingLeader(double gap, double speed, double acceleration, double deceleration) {
		private FollowingLeader aheadBy(double distance) {
			return new FollowingLeader(Math.max(0.0, distance + gap), speed, acceleration, deceleration);
		}
	}

	public FollowingLeader followingLeader(double gap) {
		return new FollowingLeader(gap, currentSpeed_, accRate_, Math.max(0.1, -effectiveNormalDeceleration()));
	}

	private double followingRate(FollowingLeader front) {
		String model = GlobalVariables.CAR_FOLLOWING_MODEL;
		if ("KRAUSS".equals(model)) {
			return calcKraussCarFollowingRate(front);
		}
		if ("IDM".equals(model)) {
			return calcIdmCarFollowingRate(front);
		}
		if ("WIEDEMANN74".equals(model) || "WIEDEMANN_74".equals(model) || "W74".equals(model)) {
			return calcWiedemann74CarFollowingRate(front);
		}
		if ("WIEDEMANN99".equals(model) || "WIEDEMANN_99".equals(model) || "W99".equals(model)) {
			return calcWiedemann99CarFollowingRate(front);
		}
		return calcHermanCarFollowingRate(front);
	}

	private double calcHermanCarFollowingRate(FollowingLeader front) {
		// If there is no front vehicle the car will be in free flow regime and have max
		// acceleration if not reaching the
		// desired speed
		double acc;
		double space = front == null ? Double.MAX_VALUE : front.gap();
		double speed = currentSpeed_ == 0f ? 0.00001f : currentSpeed_;
		double headway = 2.0f * space / (speed + currentSpeed_); // time headway
		double hupper, hlower;

		double AlphaDec = GlobalVariables.ALPHA_DEC;
		double BetaDec = GlobalVariables.BETA_DEC;
		double GammaDec = GlobalVariables.GAMMA_DEC;

		double AlphaAcc = GlobalVariables.ALPHA_ACC;
		double BetaAcc = GlobalVariables.BETA_ACC;
		double GammaAcc = GlobalVariables.GAMMA_ACC;

		hupper = GlobalVariables.H_UPPER;
		hlower = GlobalVariables.H_LOWER;

		double effNormalDec = effectiveNormalDeceleration();
		
		// There will be three regimes emergency/free-flow/car-following regime
		// depending on headway
		// Emergency regime
		if (headway < hlower) {
			double dv = currentSpeed_ - front.speed();
			if (dv < 0.0f) { // the leader is decelerating
				acc = front.acceleration() + 0.25f * effNormalDec;
			} else {
				if(space <= 0) {
					space = 0.01f;
				}
				acc = front.acceleration() - 0.5f * dv * dv / space;
			}
			acc = Math.min(effNormalDec, acc);
			regime_ = GlobalVariables.STATUS_REGIME_EMERGENCY;
		}
		// Free-flow regime
		else if (headway > hupper) { // desired speed model will do
			acc = calcFreeFlowRate();
			regime_ = GlobalVariables.STATUS_REGIME_FREEFLOWING;
		}
		// We are using Herman model
		else {
			double dv = front.speed() - currentSpeed_;
			if (dv < 0) {
				acc = dv * AlphaDec *  Math.pow(currentSpeed_, BetaDec) /  (Math.pow(space, GammaDec));
			} else if (dv > 0) {
				acc = dv * AlphaAcc *  Math.pow(currentSpeed_, BetaAcc) /  (Math.pow(space, GammaAcc));
			} else { // uniform speed
				acc = 0.0f;
			}
			regime_ = GlobalVariables.STATUS_REGIME_CARFOLLOWING;
		}
		return acc;
	}

	private double calcKraussCarFollowingRate(FollowingLeader front) {
		if (front == null) {
			regime_ = GlobalVariables.STATUS_REGIME_FREEFLOWING;
			return calcFreeFlowRate();
		}

		double step = GlobalVariables.SIMULATION_STEP_SIZE;
		double tau = kraussHeadwayTime();
		double decel = kraussDecelMagnitude();
		double emergencyDecel = kraussEmergencyDecelMagnitude();
		double rawGap = front.gap();
		double leaderSpeed = Math.max(0.0, front.speed());
		double leaderApparentDecel = positiveOr(GlobalVariables.KRAUSS_APPARENT_DECEL, front.deceleration());
		double safeSpeed = safeFollowSpeed(rawGap, leaderSpeed, leaderApparentDecel,
				decel, tau, GlobalVariables.KRAUSS_MIN_GAP);

		double freeFlowSpeed = Math.max(0.0, currentSpeed_ + calcFreeFlowRate() * step);
		double maxNextSpeed = Math.max(0.0, currentSpeed_ + this.maxAcceleration() * step);
		double minNextSpeed = Math.max(0.0, currentSpeed_ - emergencyDecel * step);
		double targetSpeed = Math.min(Math.min(Math.min(freeFlowSpeed, maxNextSpeed), safeSpeed),
				Math.max(0.0, desiredSpeed_));
		if (GlobalVariables.KRAUSS_SIGMA > 0) {
			double imperfection = GlobalVariables.KRAUSS_SIGMA * maxAcceleration_ * rand_car_follow_only.nextDouble() * step;
			targetSpeed = Math.max(0.0, targetSpeed - imperfection);
		}
		targetSpeed = Math.max(minNextSpeed, targetSpeed);

		double acc = (targetSpeed - currentSpeed_) / step;
		regime_ = (rawGap <= secureGap(currentSpeed_, leaderSpeed, decel, leaderApparentDecel,
				tau, GlobalVariables.KRAUSS_MIN_GAP))
				? GlobalVariables.STATUS_REGIME_EMERGENCY
				: GlobalVariables.STATUS_REGIME_CARFOLLOWING;
		if (acc < -decel) {
			regime_ = GlobalVariables.STATUS_REGIME_EMERGENCY;
		}
		return clampAcceleration(acc);
	}

	private double calcIdmCarFollowingRate(FollowingLeader front) {
		double step = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 1e-6);
		double desiredSpeed = Math.max(0.0, desiredSpeed_);
		if (desiredSpeed <= 1e-6) {
			regime_ = front == null ? GlobalVariables.STATUS_REGIME_FREEFLOWING
					: GlobalVariables.STATUS_REGIME_CARFOLLOWING;
			return clampAcceleration(-idmDecelMagnitude());
		}

		double leaderSpeed = front == null ? desiredSpeed : Math.max(0.0, front.speed());
		double gap = front == null ? 1.0e6 : front.gap();
		double idmSpeed = idmNextSpeed(gap, currentSpeed_, leaderSpeed, desiredSpeed, front != null);
		double freeFlowSpeed = Math.max(0.0, currentSpeed_ + calcFreeFlowRate() * step);
		double targetSpeed = Math.min(Math.min(idmSpeed, freeFlowSpeed), desiredSpeed);
		double acc = (Math.max(0.0, targetSpeed) - currentSpeed_) / step;

		if (front == null) {
			regime_ = GlobalVariables.STATUS_REGIME_FREEFLOWING;
		} else if (gap <= Math.max(0.1, GlobalVariables.IDM_MIN_GAP) || acc < -idmDecelMagnitude()) {
			regime_ = GlobalVariables.STATUS_REGIME_EMERGENCY;
		} else {
			regime_ = GlobalVariables.STATUS_REGIME_CARFOLLOWING;
		}
		return clampAcceleration(acc);
	}

	private double idmNextSpeed(double gap, double egoSpeed, double leaderSpeed,
			double desiredSpeed, boolean hasLeader) {
		double step = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 1e-6);
		int iterations = Math.max(1, (int) (step / positiveOr(GlobalVariables.IDM_STEPPING, 0.25) + 0.5));
		double dt = step / iterations;
		double newSpeed = Math.max(0.0, egoSpeed);
		double remainingGap = hasLeader ? Math.max(0.0, gap) : 1.0e6;

		for (int i = 0; i < iterations; i++) {
			double acc = idmAcceleration(newSpeed, leaderSpeed, remainingGap, desiredSpeed, hasLeader);
			newSpeed = Math.max(0.0, newSpeed + acc * dt);
			if (hasLeader) {
				remainingGap -= Math.max(0.0, (newSpeed - leaderSpeed) * dt);
			}
		}
		return newSpeed;
	}

	private double idmAcceleration(double speed, double leaderSpeed, double gap,
			double desiredSpeed, boolean hasLeader) {
		double speedRatio = Math.max(0.0, speed) / Math.max(1e-6, desiredSpeed);
		double delta = Math.max(0.0, GlobalVariables.IDM_DELTA);
		double interaction = 0.0;
		if (hasLeader) {
			double desiredGap = idmDesiredGap(speed, leaderSpeed);
			double effectiveGap = Math.max(1e-6, gap);
			interaction = desiredGap * desiredGap / (effectiveGap * effectiveGap);
		}
		return maxAcceleration_ * (1.0 - Math.pow(speedRatio, delta) - interaction)
				- GRAVITY * currentLaneSlope_;
	}

	private double idmDesiredGap(double speed, double leaderSpeed) {
		double twoSqrtAccelDecel = 2.0 * Math.sqrt(Math.max(0.1, maxAcceleration_)
				* idmDecelMagnitude());
		double closingSpeed = Math.max(0.0, speed) - Math.max(0.0, leaderSpeed);
		double dynamicGap = speed * Math.max(0.0, GlobalVariables.IDM_TAU)
				+ speed * closingSpeed / twoSqrtAccelDecel;
		return Math.max(0.0, GlobalVariables.IDM_MIN_GAP) + Math.max(0.0, dynamicGap);
	}

	private double idmDecelMagnitude() {
		return positiveOr(GlobalVariables.IDM_DECEL, Math.max(0.1, -effectiveNormalDeceleration()));
	}

	private double calcWiedemann74CarFollowingRate(FollowingLeader front) {
		if (front == null) {
			regime_ = GlobalVariables.STATUS_REGIME_FREEFLOWING;
			return applyWiedemannJerkLimit(calcFreeFlowRate());
		}

		double gap = front.gap();
		double closingSpeed = currentSpeed_ - front.speed();
		double tau = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, GlobalVariables.WIEDEMANN74_TAU);
		double desiredGap = wiedemann74DesiredDistance();
		double upperFollowingGap = desiredGap * Math.max(1.0,
				GlobalVariables.WIEDEMANN74_FOLLOWING_DISTANCE_FACTOR);
		double leaderSpeed = Math.max(0.0, front.speed());
		double leaderApparentDecel = front.deceleration();
		double normalDecel = Math.max(0.1, -effectiveNormalDeceleration());
		double emergencyDecel = wiedemannEmergencyDecelMagnitude();
		double safeSpeed = safeFollowSpeed(gap, leaderSpeed, leaderApparentDecel,
				normalDecel, tau, wiedemann74Ax_);
		double requiredDecel = requiredFollowerDecel(gap, currentSpeed_, leaderSpeed,
				leaderApparentDecel, tau, wiedemann74Ax_);

		if (gap <= Math.max(0.1, wiedemann74Ax_) || requiredDecel > emergencyDecel) {
			regime_ = GlobalVariables.STATUS_REGIME_EMERGENCY;
			return clampAcceleration(-Math.min(requiredDecel, emergencyDecel));
		}

		if (closingSpeed > 0.0) {
			double timeToDesiredGap = (gap - desiredGap) / Math.max(0.1, closingSpeed);
			if (gap <= desiredGap || timeToDesiredGap <= tau) {
				regime_ = GlobalVariables.STATUS_REGIME_CARFOLLOWING;
				double targetSpeed = Math.min(leaderSpeed, safeSpeed);
				return applyWiedemannJerkLimit(accelerationToSpeed(targetSpeed, tau));
			}
		}

		if (gap <= upperFollowingGap) {
			regime_ = GlobalVariables.STATUS_REGIME_CARFOLLOWING;
			double ratio = (gap - desiredGap) / Math.max(0.1, upperFollowingGap - desiredGap);
			ratio = Math.max(0.0, Math.min(1.0, ratio));
			double targetSpeed = leaderSpeed + ratio * (Math.min(desiredSpeed_, this.road.getSpeedLimit()) - leaderSpeed);
			targetSpeed = Math.min(targetSpeed, safeSpeed);
			return applyWiedemannJerkLimit(accelerationToSpeed(targetSpeed, tau));
		}

		if (closingSpeed > 0.0 && gap <= upperFollowingGap + closingSpeed * tau) {
			regime_ = GlobalVariables.STATUS_REGIME_CARFOLLOWING;
			double targetSpeed = Math.min(safeSpeed, leaderSpeed + (gap - upperFollowingGap) / tau);
			return applyWiedemannJerkLimit(accelerationToSpeed(targetSpeed, tau));
		}

		if (currentSpeed_ < desiredSpeed_) {
			regime_ = GlobalVariables.STATUS_REGIME_FREEFLOWING;
			return applyWiedemannJerkLimit(calcFreeFlowRate());
		}
		regime_ = GlobalVariables.STATUS_REGIME_CARFOLLOWING;
		return applyWiedemannJerkLimit(accelerationToSpeed(Math.min(desiredSpeed_, safeSpeed), tau));
	}

	private double calcWiedemann99CarFollowingRate(FollowingLeader front) {
		if (front == null) {
			regime_ = GlobalVariables.STATUS_REGIME_FREEFLOWING;
			return applyWiedemannJerkLimit(wiedemann99FreeAcceleration());
		}

		double gap = front.gap();
		double leaderSpeed = Math.max(0.0, front.speed());
		double relativeSpeed = leaderSpeed - currentSpeed_;
		double closingSpeed = Math.max(0.0, -relativeSpeed);
		double tau = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, GlobalVariables.WIEDEMANN99_CC1);
		double desiredGap = wiedemann99DesiredSafetyDistance();
		double upperFollowingGap = desiredGap + GlobalVariables.WIEDEMANN99_CC2;
		double leaderApparentDecel = front.deceleration();
		double normalDecel = Math.max(0.1, -effectiveNormalDeceleration());
		double emergencyDecel = wiedemannEmergencyDecelMagnitude();
		double safeSpeed = safeFollowSpeed(gap, leaderSpeed, leaderApparentDecel,
				normalDecel, tau, GlobalVariables.WIEDEMANN99_CC0);
		double requiredDecel = requiredFollowerDecel(gap, currentSpeed_, leaderSpeed,
				leaderApparentDecel, tau, GlobalVariables.WIEDEMANN99_CC0);

		if (gap <= Math.max(0.1, GlobalVariables.WIEDEMANN99_CC0) || requiredDecel > emergencyDecel) {
			regime_ = GlobalVariables.STATUS_REGIME_EMERGENCY;
			return clampAcceleration(-Math.min(requiredDecel, emergencyDecel));
		}

		double oscillation = Math.max(0.0, GlobalVariables.WIEDEMANN99_CC7);
		double responseTime = Math.max(1.0, 1.0 / Math.max(0.01, GlobalVariables.WIEDEMANN99_CC6));
		// In the braking half-cycle the steady speed would be vLeader - CC7 * responseTime.
		// Restrict this exception to low speeds even for long response times (small CC6).
		boolean slowLeader = leaderSpeed <= Math.min(oscillation * responseTime,
				Math.max(0.0, GlobalVariables.WIEDEMANN99_CC5));
		double brakeEntryTime = Math.max(0.0, -GlobalVariables.WIEDEMANN99_CC3);
		if (closingSpeed > 0.0 && gap > upperFollowingGap
				&& (gap - upperFollowingGap) / Math.max(0.1, closingSpeed) <= brakeEntryTime) {
			regime_ = GlobalVariables.STATUS_REGIME_CARFOLLOWING;
			// At low speeds, targeting the outer edge can leave the follower stopped
			// just outside the oscillation band. Approach at most at the safe speed.
			double approachGap = slowLeader ? desiredGap : upperFollowingGap;
			double targetSpeed = leaderSpeed + (gap - approachGap) / Math.max(tau, 0.1);
			double acc = accelerationToSpeed(Math.min(safeSpeed, targetSpeed), tau);
			return applyWiedemannJerkLimit(slowLeader ? Math.min(acc, wiedemann99FreeAcceleration()) : acc);
		}

		if (gap <= desiredGap || requiredDecel > normalDecel) {
			regime_ = GlobalVariables.STATUS_REGIME_CARFOLLOWING;
			return applyWiedemannJerkLimit(accelerationToSpeed(Math.min(leaderSpeed, safeSpeed), tau));
		}

		if (gap <= upperFollowingGap) {
			regime_ = GlobalVariables.STATUS_REGIME_CARFOLLOWING;
			double gapOffset = Math.max(0.0, gap - desiredGap);
			double distanceImpact = GlobalVariables.WIEDEMANN99_CC6 * gapOffset * gapOffset;
			double lowerSpeedThreshold = GlobalVariables.WIEDEMANN99_CC4 - distanceImpact;
			double upperSpeedThreshold = GlobalVariables.WIEDEMANN99_CC5 + distanceImpact;
			double acc;
			if (slowLeader) {
				// A stopped queue needs a stable approach to the desired gap.
				// Match the leader speed and close the excess spacing over one headway.
				wiedemannOscillationSign_ = 1.0;
				acc = relativeSpeed / tau + gapOffset / (tau * tau);
				acc = Math.min(acc, wiedemann99FreeAcceleration());
			} else if (relativeSpeed < lowerSpeedThreshold) {
				acc = accelerationToSpeed(Math.min(leaderSpeed, safeSpeed), tau);
				wiedemannOscillationSign_ = -1.0;
			} else if (relativeSpeed > upperSpeedThreshold) {
				acc = Math.min(wiedemann99FreeAcceleration(), oscillation);
				wiedemannOscillationSign_ = 1.0;
			} else {
				if (gap <= desiredGap + 0.1 * Math.max(0.1, GlobalVariables.WIEDEMANN99_CC2)) {
					wiedemannOscillationSign_ = -1.0;
				} else if (gap >= desiredGap + 0.9 * Math.max(0.1, GlobalVariables.WIEDEMANN99_CC2)) {
					wiedemannOscillationSign_ = 1.0;
				}
				acc = wiedemannOscillationSign_ * oscillation;
				acc += relativeSpeed / responseTime;
			}
			return applyWiedemannJerkLimit(Math.min(acc, accelerationToSpeed(safeSpeed, tau)));
		}

		regime_ = GlobalVariables.STATUS_REGIME_FREEFLOWING;
		return applyWiedemannJerkLimit(Math.min(wiedemann99FreeAcceleration(),
				accelerationToSpeed(safeSpeed, tau)));
	}

	/** Preserve sampled driver parameters as well as choices already made at a paused tick. */
	public void saveDrivingState(Map<String, Object> state) {
		state.put("wiedemann74Ax", wiedemann74Ax_);
		state.put("wiedemann74Z", wiedemann74Z_);
		state.put("wiedemann99Z", wiedemann99Z_);
		state.put("wiedemannOscillationSign", wiedemannOscillationSign_);
		state.put("plannedAcceleration", plannedAcceleration_);
		state.put("hasAccelerationPlan", hasAccelerationPlan_);
		state.put("accDecided", accDecided_);
		state.put("nextLaneIndex", nextLane_ == null ? -1 : nextLane_.getIndex());
		state.put("nextLaneRoadID", nextLane_ == null ? -1 : nextLane_.getRoad().getID());
		state.put("nextLaneID", nextLane_ == null ? -1 : nextLane_.get().getID());
		state.put("nextLaneFromRoute", nextLaneFromRoute_);
	}

	/** Apply after the route, active maneuver and connector have been reconstructed.
	 * Older files keep the constructor's driver values and the reconstructed target. */
	public void restoreDrivingState(Map<String, Object> state) {
		if (state.get("wiedemann74Ax") instanceof Number ax) wiedemann74Ax_ = ax.doubleValue();
		if (state.get("wiedemann74Z") instanceof Number z) wiedemann74Z_ = z.doubleValue();
		if (state.get("wiedemann99Z") instanceof Number z) wiedemann99Z_ = z.doubleValue();
		if (state.get("wiedemannOscillationSign") instanceof Number sign) wiedemannOscillationSign_ = sign.doubleValue();
		if (state.get("plannedAcceleration") instanceof Number plan && Double.isFinite(plan.doubleValue())) {
			plannedAcceleration_ = plan.doubleValue();
			hasAccelerationPlan_ = Boolean.TRUE.equals(state.get("hasAccelerationPlan"));
			accDecided_ = hasAccelerationPlan_ && Boolean.TRUE.equals(state.get("accDecided"));
		}
		if (!(state.get("nextLaneIndex") instanceof Number index)) return;
		int slot = index.intValue();
		if (slot == -1) {
			setNextLaneTarget(null);
		} else if (nextRoad_ != null && state.get("nextLaneRoadID") instanceof Number owner
				&& owner.intValue() == nextRoad_.getID() && slot >= 0 && slot < nextRoad_.getNumberOfLanes()
				&& state.get("nextLaneID") instanceof Number id && id.intValue() == nextRoad_.getLane(slot).getID()) {
			setNextLaneTarget(nextRoad_.getLane(slot), Boolean.TRUE.equals(state.get("nextLaneFromRoute")));
		}
	}

	private void initializeWiedemannDriverState() {
		double axOffset = clippedGaussian(0.0, GlobalVariables.WIEDEMANN74_AX_STD,
				-GlobalVariables.WIEDEMANN74_AX_RANGE, GlobalVariables.WIEDEMANN74_AX_RANGE);
		this.wiedemann74Ax_ = Math.max(0.1, GlobalVariables.WIEDEMANN74_AX + axOffset);
		this.wiedemann74Z_ = clippedGaussian(GlobalVariables.WIEDEMANN74_Z_MEAN,
				GlobalVariables.WIEDEMANN74_Z_STD, 0.0, 1.0);
		this.wiedemann99Z_ = clippedGaussian(GlobalVariables.WIEDEMANN99_Z_MEAN,
				GlobalVariables.WIEDEMANN99_Z_STD, 0.0, 1.0);
		this.wiedemannOscillationSign_ = rand_car_follow_only.nextBoolean() ? 1.0 : -1.0;
	}

	private double wiedemann74DesiredDistance() {
		double speed = Math.sqrt(Math.max(0.1, currentSpeed_));
		double bx = GlobalVariables.WIEDEMANN74_BX_ADD
				+ GlobalVariables.WIEDEMANN74_BX_MULT * this.wiedemann74Z_;
		return Math.max(0.1, this.wiedemann74Ax_ + bx * speed);
	}

	private double wiedemann99DesiredSafetyDistance() {
		return Math.max(0.1, GlobalVariables.WIEDEMANN99_CC0
				+ GlobalVariables.WIEDEMANN99_CC1 * Math.max(0.0, currentSpeed_));
	}

	private double wiedemann99FreeAcceleration() {
		double step = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 0.1);
		if (currentSpeed_ >= desiredSpeed_) {
			return calcFreeFlowRate();
		}
		double v80 = 80.0 / 3.6;
		double ratio = Math.min(1.0, Math.max(0.0, currentSpeed_) / v80);
		double acc = GlobalVariables.WIEDEMANN99_CC8
				+ (GlobalVariables.WIEDEMANN99_CC9 - GlobalVariables.WIEDEMANN99_CC8) * ratio
				+ this.wiedemann99Z_;
		double desiredBound = (desiredSpeed_ - currentSpeed_) / step;
		return clampAcceleration(Math.min(Math.min(acc, maxAcceleration()), desiredBound));
	}

	private double wiedemannEmergencyDecelMagnitude() {
		return Math.max(0.1, -effectiveMaxDeceleration());
	}

	private double accelerationToSpeed(double targetSpeed, double horizon) {
		double dt = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, horizon);
		return clampAcceleration((Math.max(0.0, targetSpeed) - currentSpeed_) / dt);
	}

	private double applyWiedemannJerkLimit(double acc) {
		if (GlobalVariables.WIEDEMANN_JERK_LIMIT <= 0.0 || Double.isNaN(acc)) {
			return clampAcceleration(acc);
		}
		double maxDelta = GlobalVariables.WIEDEMANN_JERK_LIMIT
				* Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 0.1);
		double limited = Math.max(accRate_ - maxDelta, Math.min(accRate_ + maxDelta, acc));
		return clampAcceleration(limited);
	}

	private double clippedGaussian(double mean, double std, double min, double max) {
		if (std <= 0.0) {
			return Math.max(min, Math.min(max, mean));
		}
		double value = mean + std * rand_car_follow_only.nextGaussian();
		return Math.max(min, Math.min(max, value));
	}

	private double kraussHeadwayTime() {
		double actionStep = Math.max(GlobalVariables.SIMULATION_STEP_SIZE,
				positiveOr(GlobalVariables.KRAUSS_ACTION_STEP_LENGTH, GlobalVariables.SIMULATION_STEP_SIZE));
		return Math.max(actionStep, positiveOr(GlobalVariables.KRAUSS_TAU, actionStep));
	}

	private double kraussDecelMagnitude() {
		return positiveOr(GlobalVariables.KRAUSS_DECEL, Math.max(0.1, -effectiveNormalDeceleration()));
	}

	private double kraussEmergencyDecelMagnitude() {
		return positiveOr(GlobalVariables.KRAUSS_EMERGENCY_DECEL,
				Math.max(kraussDecelMagnitude(), Math.max(0.1, -effectiveMaxDeceleration())));
	}

	private double apparentDecelMagnitude(Vehicle veh) {
		if (veh == null) {
			return positiveOr(GlobalVariables.KRAUSS_APPARENT_DECEL, kraussDecelMagnitude());
		}
		return positiveOr(GlobalVariables.KRAUSS_APPARENT_DECEL,
				Math.max(0.1, -veh.effectiveNormalDeceleration()));
	}

	private double safeFollowSpeed(double gap, double leaderSpeed, double leaderApparentDecel,
			double followerDecel, double tau, double minGap) {
		if (Double.isInfinite(gap) || gap == Double.MAX_VALUE) {
			return Math.max(0.0, desiredSpeed_);
		}
		double availableGap = Math.max(0.0, gap - Math.max(0.0, minGap));
		double leaderStoppingDistance = leaderSpeed * leaderSpeed
				/ (2.0 * Math.max(0.1, leaderApparentDecel));
		double brakeTerm = Math.max(0.1, followerDecel) * tau;
		double radicand = brakeTerm * brakeTerm
				+ 2.0 * Math.max(0.1, followerDecel) * (availableGap + leaderStoppingDistance);
		return Math.max(0.0, -brakeTerm + Math.sqrt(Math.max(0.0, radicand)));
	}

	private double secureGap(double followerSpeed, double leaderSpeed, double followerDecel,
			double leaderApparentDecel, double tau, double minGap) {
		double followerStoppingDistance = followerSpeed * tau
				+ followerSpeed * followerSpeed / (2.0 * Math.max(0.1, followerDecel));
		double leaderStoppingDistance = leaderSpeed * leaderSpeed
				/ (2.0 * Math.max(0.1, leaderApparentDecel));
		return Math.max(minGap, minGap + followerStoppingDistance - leaderStoppingDistance);
	}

	private double requiredFollowerDecel(double gap, double followerSpeed, double leaderSpeed,
			double leaderApparentDecel, double tau, double minGap) {
		double usable = gap - Math.max(0.0, minGap) - followerSpeed * tau
				+ leaderSpeed * leaderSpeed / (2.0 * Math.max(0.1, leaderApparentDecel));
		if (usable <= 0.0) {
			return Double.POSITIVE_INFINITY;
		}
		return followerSpeed * followerSpeed / (2.0 * usable);
	}

	private double clampAcceleration(double acc) {
		if (Double.isNaN(acc)) return 0.0;
		return Math.max(effectiveModelMaxDeceleration(), Math.min(maxAcceleration_, acc));
	}

	private double effectiveModelMaxDeceleration() {
		if ("KRAUSS".equals(GlobalVariables.CAR_FOLLOWING_MODEL)) {
			return -kraussEmergencyDecelMagnitude();
		}
		return effectiveMaxDeceleration();
	}

	private double positiveOr(double value, double fallback) {
		return value > 0.0 ? value : fallback;
	}
	
	/**
	 * Follow the first occupant on the actual lane, or along its continuation if
	 * the lane is empty ahead. During a lane change consider both occupied lanes.
	 * Crossing permission is still decided by changeRoadInternal().
	 */
	public Vehicle vehicleAhead() {
		Lane source = this.getLane();
		Vehicle best = localLeader(source);
		if (best == null && road != null && source != null) best = downstreamLeader(source);
		if (this.isLaneChanging()) {
			Lane target = this.getLaneChangeTargetLane();
			Vehicle other = this.leadVehicle(target, this.getLaneChangeReservedDistance(target));
			if (other == null) other = this.downstreamLeader(target);
			if (this.followingGap(other, target) < this.followingGap(best, source)) best = other;
		}
		return best;
	}

	private Vehicle localLeader(Lane source) {
		if (road == null || source == null) return leading_;
		Vehicle reserved = road.findLaneChangeReservedLeader(source, this, distance_);
		return laneOccupancyGap(reserved, source) < laneOccupancyGap(leading_, source) ? reserved : leading_;
	}

	private FollowingLeader stepLeader() {
		Lane source = getLane();
		FollowingLeader best = stepLeader(source, localLeader(source));
		if (isLaneChanging()) {
			Lane target = getLaneChangeTargetLane();
			FollowingLeader other = stepLeader(target, leadVehicle(target, getLaneChangeReservedDistance(target)));
			if (other != null && (best == null || other.gap() < best.gap())) best = other;
		}
		return best;
	}

	private FollowingLeader stepLeader(Lane source, Vehicle local) {
		if (local != null) return local.followingLeader(Math.max(0.0, laneOccupancyGap(local, source)));
		FollowingPath path = followingPath(source);
		if (path == null) return null;
		double distance = getDistanceOnLaneForSafety(source);
		if (path.via() != null) {
			FollowingLeader via = path.via().publishedEntrance();
			if (via != null) return via.aheadBy(distance);
			distance += path.via().getLength();
		}
		FollowingLeader receiving = path.receiving().publishedEntrance();
		return receiving == null ? null : receiving.aheadBy(distance);
	}

	/** One route transition. A vehicle already on its connector has only the receiving lane left. */
	private record FollowingPath(Lane via, Lane receiving) {}

	private FollowingPath followingPath(Lane source) {
		if (source == null || this.road == null || this.nextRoad_ == null
				|| source.getRoad() != this.road || this.nextRoad_ == this.road) return null;
		if (this.road instanceof ConnectorRoad connector) {
			ConnectorRoad.ConnectorPath path = connector.getPath(source);
			if (path == null || path != this.currentConnectorPath || connector != this.currentConnector
					|| connector.getTargetRoad() != this.nextRoad_) return null;
			return new FollowingPath(null, path.getTargetLane());
		}
		if (!this.nextRoadMatchesPath()) return null;
		ConnectorRoad connector = ContextCreator.getRoadContext().getConnector(this.road, this.nextRoad_);
		if (connector == null) return null;
		ConnectorRoad.ConnectorPath path = this.accessiblePath(connector, source,
				connector.selectPath(source, this.getNextLane()), false);
		Lane via = connector.getLane(path);
		return via == null ? null : new FollowingPath(via, path.getTargetLane());
	}

	/** Use the same access fallback for preview and transfer, without changing lane or route state. */
	private ConnectorRoad.ConnectorPath accessiblePath(ConnectorRoad connector, Lane source,
			ConnectorRoad.ConnectorPath selected, boolean exactTargetLane) {
		if (selected == null || this.road.getControlType() == Road.COSIM
				|| selected.getTargetLane().isAccessAllowed(getAccessCategory())) return selected;
		if (!exactTargetLane) {
			for (ConnectorRoad.ConnectorPath path : connector.getPaths()) {
				if (path.getSourceLane() == source && path.getTargetLane().isAccessAllowed(getAccessCategory())) {
					return path;
				}
			}
		}
		return null;
	}

	private Vehicle downstreamLeader(Lane source) {
		FollowingPath path = this.followingPath(source);
		if (path == null) return null;
		// lastVehicle is nearest the lane entrance. Other paths through this
		// junction may carry crossing traffic and are not longitudinal leaders.
		Vehicle onConnector = path.via() == null ? null : path.via().lastVehicle();
		if (onConnector != null && onConnector != this) return onConnector;
		Lane receiving = path.receiving();
		Vehicle physical = receiving.lastVehicle();
		if (physical == this) physical = null;
		Vehicle reserved = this.nextRoad_.findLaneChangeReservedLeader(receiving, this, receiving.getLength());
		return this.closerLaneLeader(physical, reserved, receiving, receiving.getLength());
	}

	/** Front-to-rear gap, accounting for the actual connector and projected lane reservations. */
	private double followingGap(Vehicle front, Lane source) {
		if (front == null || source == null) return Double.POSITIVE_INFINITY;
		double local = this.laneOccupancyGap(front, source);
		if (Double.isFinite(local)) return local;
		FollowingPath path = this.followingPath(source);
		if (path == null) return Double.POSITIVE_INFINITY;
		double distance = this.getDistanceOnLaneForSafety(source);
		if (path.via() != null) {
			distance += path.via().getLength();
			if (front.getLane() == path.via()) return distance - front.getRearDistanceToNextJunction();
		}
		double remaining = front.getDistanceOnLaneForSafety(path.receiving());
		if (!Double.isFinite(remaining)) return Double.POSITIVE_INFINITY;
		return distance + path.receiving().getLength() - remaining - front.length();
	}

	private double laneOccupancyGap(Vehicle front, Lane occupiedLane) {
		if (front == null || occupiedLane == null) return Double.POSITIVE_INFINITY;
		double ownDistance = this.getDistanceOnLaneForSafety(occupiedLane);
		double frontDistance = front.getDistanceOnLaneForSafety(occupiedLane);
		if (!Double.isFinite(ownDistance) || !Double.isFinite(frontDistance)) {
			return Double.POSITIVE_INFINITY;
		}
		return ownDistance - frontDistance - front.length();
	}

	/**
	 * Get the upcoming intersection
	 */
	public Junction nextJunction() {
		if (this.road == null) {
			return null;
		}
		return ContextCreator.getJunctionContext().get(this.road.getDownStreamJunction());
	}

	/**
	 * Get the headway distance
	 * @param front Front vehicle
	 * @return headwayDistance
	 */
	public double gapDistance(Vehicle front) {
		if (front == null) return Double.MAX_VALUE;
		double headwayDistance = this.followingGap(front, this.getLane());
		if (this.isLaneChanging()) {
			headwayDistance = Math.min(headwayDistance,
					this.followingGap(front, this.getLaneChangeTargetLane()));
		}
		if (Double.isFinite(headwayDistance)) return Math.max(0.0, headwayDistance);

		if (front.getLane() != null && this.getLane() != null) {
			if (this.getLane().getRoad() == front.getLane().getRoad()) {
				headwayDistance = this.distance_ - front.getRearDistanceToNextJunction();
			} else {
				headwayDistance = this.distance_ + front.getLane().getLength()
						- front.getRearDistanceToNextJunction();
			}
			return Math.max(0.0, headwayDistance);
		}
		return Double.MAX_VALUE;
	}
	/**
	 * The Lane-Changing model for calculating the lane changing decisions
	 */
	public boolean makeLaneChangingDecision() {
		if ("LC2013".equals(GlobalVariables.LANE_CHANGING_MODEL)) {
			return makeLC2013LaneChangingDecision();
		}
		return makeAhmedLaneChangingDecision();
	}

	// Ahmed (1999) lane changing model.
	private boolean makeAhmedLaneChangingDecision() {
		double distanceFraction = this.distFraction();
		if (distanceFraction < 0.5
				|| this.distance_ <= this.mandatoryLaneChangePreparationDistance()) {
			// Halfway to the downstream intersection, only mantatory LC allowed, check the
			// correct lane.
			if (!this.isInCorrectLane()) { // change lane if not in correct
				// lane
				Lane tarLane = this.tempLane();
				if (tarLane != null) {
					return this.mandatoryLC(tarLane);
				}
			}
			// Do not make a discretionary change away from a route-correct lane in the
			// mandatory lane-changing portion of the approach.
			return false;
		} else if(distanceFraction < 1.0){
			if (distanceFraction > 0.75) {
				// First 25% in the road, do discretionary LC
				double laneChangeProb1 = rand_car_follow_only.nextDouble();
				// The vehicle is at beginning of the lane, it is free to change lane
				Lane tarLane = this.findBetterLane();
				if (tarLane != null) {
					if (laneChangeProb1 < GlobalVariables.LANE_CHANGING_PROB_PART1) {
						return this.discretionaryLC(tarLane);
					}
				}
			} else {
				// First 25%-50% in the road, we do discretionary LC but only to correct lanes
				double laneChangeProb2 = rand_car_follow_only.nextDouble();
				// The vehicle is at beginning of the lane, it is free to change lane
				Lane tarLane = this.findBetterCorrectLane();
				if (tarLane != null) {
					if (laneChangeProb2 < GlobalVariables.LANE_CHANGING_PROB_PART2) {
						return this.discretionaryLC(tarLane);
					}
				}

			}
		}
		return false;
	}

	private boolean makeLC2013LaneChangingDecision() {
		LaneChangeIntent intent = lc2013ChooseIntent();
		if (intent == null || intent.targetLane == null) {
			lc2013DecayPersistentMotivation();
			return false;
		}

		LaneChangeSafety safety = lc2013EvaluateSafety(intent);
		if (safety.accepted) {
			lc2013ApplySafetyAdvice(safety, intent.reason);
			boolean changedLane = this.changeLane(intent.targetLane);
			if (changedLane) {
				this.nosingFlag = false;
				this.lcBlockedTicks_ = 0;
				return true;
			}
		}

		this.lcBlockedTicks_++;
		if (safety.egoAdvice < Double.POSITIVE_INFINITY) {
			addLaneChangeAccelerationAdvice(safety.egoAdvice, intent.reason, true);
		}
		return false;
	}

	private LaneChangeIntent lc2013ChooseIntent() {
		LaneChangeIntent best = null;

		LaneChangeIntent regulatory = lc2013RegulatoryIntent();
		best = lc2013BetterIntent(best, regulatory);

		LaneChangeIntent strategic = lc2013StrategicIntent();
		best = lc2013BetterIntent(best, strategic);

		Lane leftLane = this.leftLane();
		Lane rightLane = this.rightLane();
		best = lc2013BetterIntent(best, lc2013SpeedGainIntent(leftLane, false));
		best = lc2013BetterIntent(best, lc2013SpeedGainIntent(rightLane, true));
		best = lc2013BetterIntent(best, lc2013KeepRightIntent(rightLane));

		return best;
	}

	private LaneChangeIntent lc2013BetterIntent(LaneChangeIntent current, LaneChangeIntent candidate) {
		if (candidate == null || candidate.targetLane == null) {
			return current;
		}
		if (current == null || candidate.urgent && !current.urgent || candidate.score > current.score) {
			return candidate;
		}
		return current;
	}

	private LaneChangeIntent lc2013RegulatoryIntent() {
		if (GlobalVariables.LC2013_REGULATORY_PARAM <= 0 || this.getNextLane() == null
				|| this.getLane() == null || this.getLane().isConnectToLane(this.getNextLane())) {
			return null;
		}
		Lane targetLane = lc2013RouteLaneTowardTarget();
		if (targetLane == null) {
			return null;
		}
		double lookahead = lc2013StrategicLookaheadDistance(targetLane);
		if (this.distance_ > lookahead) {
			return null;
		}
		double urgency = lc2013Urgency(lookahead);
		return new LaneChangeIntent(targetLane, LC_REASON_REGULATORY,
				GlobalVariables.LC2013_REGULATORY_PARAM * (1.0 + urgency), urgency >= 1.0);
	}

	private LaneChangeIntent lc2013StrategicIntent() {
		if (GlobalVariables.LC2013_STRATEGIC_PARAM < 0 || this.getNextLane() == null || this.isInCorrectLane()) {
			return null;
		}
		Lane targetLane = lc2013RouteLaneTowardTarget();
		if (targetLane == null) {
			return null;
		}
		double lookahead = lc2013StrategicLookaheadDistance(targetLane);
		if (this.distance_ > lookahead) {
			return null;
		}
		double urgency = lc2013Urgency(lookahead);
		return new LaneChangeIntent(targetLane, LC_REASON_STRATEGIC,
				GlobalVariables.LC2013_STRATEGIC_PARAM * (1.0 + urgency), urgency >= 1.0);
	}

	private Lane lc2013RouteLaneTowardTarget() {
		Lane targetLane = this.targetLane();
		if (targetLane == null || targetLane == this.getLane()) {
			return null;
		}
		int targetIndex = this.road.getLaneIndex(targetLane);
		int currentIndex = this.road.getLaneIndex(this.getLane());
		if (targetIndex < 0 || currentIndex < 0) {
			return null;
		}
		if (targetIndex < currentIndex) {
			return this.leftLane();
		}
		if (targetIndex > currentIndex) {
			return this.rightLane();
		}
		return null;
	}

	private LaneChangeIntent lc2013SpeedGainIntent(Lane candidateLane, boolean right) {
		if (candidateLane == null || GlobalVariables.LC2013_SPEED_GAIN_PARAM <= 0) {
			return null;
		}
		double newDistance = this.distanceInNewLane(candidateLane);
		Vehicle leadVehicle = this.leadVehicle(candidateLane, newDistance);
		double candidateLaneSpeed = lc2013ExpectedLaneSpeed(candidateLane, newDistance, leadVehicle);
		if (lc2013RemainingTime(newDistance, candidateLaneSpeed) < GlobalVariables.LC2013_SPEED_GAIN_REMAIN_TIME) {
			return null;
		}
		double currentLaneSpeed = lc2013ExpectedLaneSpeed(this.getLane(), this.distance_, this.leading_);
		double relativeGain = (candidateLaneSpeed - currentLaneSpeed) / Math.max(1.0, desiredSpeed_);
		double asymmetry = right ? Math.max(0.01, GlobalVariables.LC2013_SPEED_GAIN_RIGHT) : 1.0;
		double score = GlobalVariables.LC2013_SPEED_GAIN_PARAM * relativeGain * asymmetry;
		double threshold = GlobalVariables.LC2013_SPEED_GAIN_THRESHOLD;

		if (right) {
			this.lcSpeedGainProbabilityRight_ = lc2013UpdatedProbability(this.lcSpeedGainProbabilityRight_, score);
			score += this.lcSpeedGainProbabilityRight_;
		} else {
			this.lcSpeedGainProbabilityLeft_ = lc2013UpdatedProbability(this.lcSpeedGainProbabilityLeft_, score);
			score += this.lcSpeedGainProbabilityLeft_;
		}

		if (score <= threshold) {
			return null;
		}
		boolean urgent = score >= GlobalVariables.LC2013_SPEED_GAIN_URGENCY;
		return new LaneChangeIntent(candidateLane, LC_REASON_SPEED_GAIN, score, urgent);
	}

	private LaneChangeIntent lc2013KeepRightIntent(Lane rightLane) {
		if (rightLane == null || GlobalVariables.LC2013_KEEP_RIGHT_PARAM <= 0) {
			return null;
		}
		double newDistance = this.distanceInNewLane(rightLane);
		double currentLaneSpeed = lc2013ExpectedLaneSpeed(this.getLane(), this.distance_, this.leading_);
		Vehicle leadVehicle = this.leadVehicle(rightLane, newDistance);
		double rightLaneSpeed = lc2013ExpectedLaneSpeed(rightLane, newDistance, leadVehicle);
		double unobstructedTime = rightLaneSpeed <= 0.1 ? 0.0
				: Math.max(0.0, this.distance_) / rightLaneSpeed;
		double acceptanceTime = Math.max(0.0, GlobalVariables.LC2013_KEEP_RIGHT_ACCEPTANCE_TIME);
		if (rightLaneSpeed + 0.1 < currentLaneSpeed || unobstructedTime < acceptanceTime) {
			this.lcKeepRightProbability_ = lc2013UpdatedProbability(this.lcKeepRightProbability_, -1.0);
			return null;
		}
		double score = GlobalVariables.LC2013_KEEP_RIGHT_PARAM
				* (1.0 + Math.min(1.0, unobstructedTime / Math.max(1.0, acceptanceTime + 1.0)));
		this.lcKeepRightProbability_ = lc2013UpdatedProbability(this.lcKeepRightProbability_, score);
		return new LaneChangeIntent(rightLane, LC_REASON_KEEP_RIGHT, score + this.lcKeepRightProbability_, false);
	}

	private double lc2013UpdatedProbability(double previous, double score) {
		double step = Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 0.1);
		if (score > 0.0) {
			return Math.min(1.0, previous + score * step);
		}
		return Math.max(0.0, previous - 0.5 * step);
	}

	private void lc2013DecayPersistentMotivation() {
		this.lcSpeedGainProbabilityLeft_ = lc2013UpdatedProbability(this.lcSpeedGainProbabilityLeft_, -1.0);
		this.lcSpeedGainProbabilityRight_ = lc2013UpdatedProbability(this.lcSpeedGainProbabilityRight_, -1.0);
		this.lcKeepRightProbability_ = lc2013UpdatedProbability(this.lcKeepRightProbability_, -1.0);
	}

	private LaneChangeSafety lc2013EvaluateSafety(LaneChangeIntent intent) {
		LaneChangeSafety safety = new LaneChangeSafety();
		boolean routeRequired = intent.reason == LC_REASON_STRATEGIC
				|| intent.reason == LC_REASON_REGULATORY;
		if (routeRequired && this.isWithinNoLaneChangingArea()) {
			safety.accepted = this.isLaneClear(intent.targetLane);
			return safety;
		}
		double newDistance = this.distanceInNewLane(intent.targetLane);
		Vehicle leadVehicle = this.leadVehicle(intent.targetLane, newDistance);
		Vehicle lagVehicle = this.lagVehicle(intent.targetLane, newDistance);
		double leadGap = this.leadGap(leadVehicle, newDistance);
		double lagGap = this.lagGap(lagVehicle, newDistance);
		double assertive = Math.max(0.1, GlobalVariables.LC2013_ASSERTIVE
				* (1.0 + Math.max(-0.5, Math.min(0.5, GlobalVariables.LC2013_IMPATIENCE))));
		if (this.lcBlockedTicks_ > 0) {
			assertive *= 1.0 + Math.min(0.5, 0.05 * this.lcBlockedTicks_);
		}
		double tau = Math.max(kraussHeadwayTime(), GlobalVariables.LC2013_HEADWAY_TIME);
		double minGap = Math.max(GlobalVariables.KRAUSS_MIN_GAP, GlobalVariables.LC2013_MIN_GAP_LAT);
		double egoDecel = kraussDecelMagnitude();

		if (leadVehicle != null) {
			double leaderApparentDecel = apparentDecelMagnitude(leadVehicle);
			double requiredLeadGap = secureGap(currentSpeed_, leadVehicle.currentSpeed_, egoDecel,
					leaderApparentDecel, tau, minGap) / assertive;
			if (leadGap < requiredLeadGap) {
				double safeSpeed = safeFollowSpeed(leadGap, leadVehicle.currentSpeed_,
						leaderApparentDecel, egoDecel, tau, minGap);
				safety.egoAdvice = (safeSpeed - currentSpeed_) / Math.max(GlobalVariables.SIMULATION_STEP_SIZE, 0.1);
				safety.accepted = false;
				return safety;
			}
		}

		if (lagVehicle != null) {
			double lagDecel = lagVehicle.kraussDecelMagnitude();
			double egoApparentDecel = apparentDecelMagnitude(this);
			double requiredLagGap = secureGap(lagVehicle.currentSpeed_, currentSpeed_, lagDecel,
					egoApparentDecel, tau, minGap) / assertive;
			if (lagGap < requiredLagGap) {
				double requiredLagDecel = requiredFollowerDecel(lagGap, lagVehicle.currentSpeed_,
						currentSpeed_, egoApparentDecel, tau, minGap);
				double cooperativeDecel = Math.max(0.0, GlobalVariables.LC2013_COOPERATIVE_PARAM)
						* Math.max(GlobalVariables.LC2013_SAFE_DECEL, lagDecel);
				boolean cooperative = requiredLagDecel <= cooperativeDecel
						&& (intent.urgent || intent.reason == LC_REASON_STRATEGIC
								|| intent.reason == LC_REASON_REGULATORY
								|| rand_car_follow_only.nextDouble() < Math.min(1.0,
										GlobalVariables.LC2013_COOPERATIVE_PARAM));
				if (!cooperative) {
					safety.accepted = false;
					return safety;
				}
				safety.blockingFollower = lagVehicle;
				safety.followerAdvice = -requiredLagDecel * Math.max(0.0,
						Math.min(1.0, GlobalVariables.LC2013_COOPERATIVE_SPEED));
			}
		}

		safety.accepted = true;
		return safety;
	}

	private void lc2013ApplySafetyAdvice(LaneChangeSafety safety, int reason) {
		if (safety.egoAdvice < Double.POSITIVE_INFINITY) {
			addLaneChangeAccelerationAdvice(safety.egoAdvice, reason, true);
		}
		if (safety.blockingFollower != null && safety.followerAdvice < Double.POSITIVE_INFINITY) {
			safety.blockingFollower.addLaneChangeAccelerationAdvice(safety.followerAdvice,
					LC_REASON_COOPERATIVE, false);
		}
	}

	private double lc2013ExpectedLaneSpeed(Lane laneToCheck, double projectedDistance, Vehicle leadVehicle) {
		if (laneToCheck == null) return 0.0;
		double laneDesiredSpeed = Math.min(desiredSpeed_, laneToCheck.getRoad().getSpeedLimit());
		if (leadVehicle == null) {
			return laneDesiredSpeed;
		}
		double leaderDistance = leadVehicle.getDistanceOnLaneForSafety(laneToCheck);
		if (!Double.isFinite(leaderDistance)) leaderDistance = leadVehicle.distance_;
		double gap = Math.max(0.0, projectedDistance - leaderDistance - leadVehicle.length());
		double lookaheadTime = Math.max(GlobalVariables.SIMULATION_STEP_SIZE,
				GlobalVariables.LC2013_SPEED_GAIN_LOOKAHEAD);
		double safeSpeed = safeFollowSpeed(gap, leadVehicle.currentSpeed_, apparentDecelMagnitude(leadVehicle),
				kraussDecelMagnitude(), Math.max(kraussHeadwayTime(), lookaheadTime),
				GlobalVariables.KRAUSS_MIN_GAP);
		return Math.min(laneDesiredSpeed, safeSpeed);
	}

	private double lc2013RemainingTime(double projectedDistance, double expectedSpeed) {
		double speed = Math.max(0.1, expectedSpeed);
		return Math.max(0.0, projectedDistance) / speed;
	}

	private double lc2013LookaheadDistance() {
		return Math.max(0.0, currentSpeed_)
				* Math.max(GlobalVariables.SIMULATION_STEP_SIZE,
						GlobalVariables.LC2013_LOOKAHEAD_TIME);
	}

	private double lc2013StrategicLookaheadDistance(Lane targetLane) {
		double configured = Math.max(0.0, GlobalVariables.LC2013_STRATEGIC_LOOKAHEAD);
		double dynamic = lc2013LookaheadDistance() * Math.max(0.0, GlobalVariables.LC2013_STRATEGIC_PARAM);
		double leftFactor = targetLane == this.leftLane() ? Math.max(0.0, GlobalVariables.LC2013_LOOKAHEAD_LEFT) : 1.0;
		return Math.max(this.mandatoryLaneChangePreparationDistance(),
				Math.max(dynamic, configured) * leftFactor);
	}

	private double lc2013Urgency(double lookaheadDistance) {
		if (lookaheadDistance <= 0.0) {
			return 1.0;
		}
		return Math.max(0.0, Math.min(1.0, 1.0 - this.distance_ / lookaheadDistance));
	}

	private static class LaneChangeIntent {
		final Lane targetLane;
		final int reason;
		final double score;
		final boolean urgent;

		LaneChangeIntent(Lane targetLane, int reason, double score, boolean urgent) {
			this.targetLane = targetLane;
			this.reason = reason;
			this.score = score;
			this.urgent = urgent;
		}
	}

	private static class LaneChangeSafety {
		boolean accepted = false;
		double egoAdvice = Double.POSITIVE_INFINITY;
		Vehicle blockingFollower = null;
		double followerAdvice = Double.POSITIVE_INFINITY;
	}

	/**
	 * Record the vehicle snapshot for visualization. 
	 * 
	 * Note that this is recording
	 * is independent of snapshots of vehicles whether they move or not in the
	 * current tick. (So when vehicles do not move in a tick but we need to record
	 * positions for viz interpolation then recVehSnaphotForVisInterp is useful).
	 * 
	 * Also, we update the coordinates of the previous epoch in the end of the
	 * function.
	 */
	public void recVehSnaphotForVisInterp() {
		Coordinate currentCoord = this.getCurrentCoord();
		if (ContextCreator.dataCollector == null) {
			setPreviousEpochCoord(currentCoord);
			return;
		}
		try {
			ContextCreator.dataCollector.recordSnapshot(this, currentCoord);
		} catch (Throwable t) {
			// Could not log the vehicle's new position in data buffer!
			ContextCreator.logger.debug("ERR" + t.getMessage());
		}
		finally {
			setPreviousEpochCoord(currentCoord);// update the previous coordinate as the current coordinate
		}
	}
	
	public Coordinate getpreviousEpochCoord() {
		return this.previousEpochCoord;
	}

	/**
	 * Prevent visualization interpolation across a discontinuous position change by
	 * resetting the previous snapshot coordinate to the vehicle's current location.
	 */
	public void syncPreviousEpochCoord() {
		setPreviousEpochCoord(this.currentCoord_);
	}
	
	/**
	 * For visualization purpose, record the previous coordinates of the vehicle
	 * @param newCoord New cooridnates of the vehicle
	 */
	protected void setPreviousEpochCoord(Coordinate newCoord) {
		if (newCoord == null) {
			return;
		}
		this.previousEpochCoord.x = newCoord.x;
		this.previousEpochCoord.y = newCoord.y;
		this.previousEpochCoord.z = newCoord.z;
		this.previousEpochBearing = this.bearing_;
		this.previousEpochSlope = this.currentLaneSlope_;
		this.laneChangedSinceSnapshot_ = false;
	}

	/**
	 * Calculate new location and speed after an iteration based on its current
	 * location, speed and acceleration. 
	 * 
	 * Also, the vehicle will be removed from the network if it arrives its destination.
	 */
	public void move() {
		if (this.isDormantOnRoad()) {
			this.currentSpeed_ = 0.0;
			this.accRate_ = 0.0;
			this.accDecided_ = false;
			this.hasAccelerationPlan_ = false;
			this.movingFlag = false;
			return;
		}

		/* Load the acc decision */
		if (!this.hasAccelerationPlan_) {
			ContextCreator.logger.debug("Vehicle.move missing acceleration plan; using zero acceleration. tick="
					+ ContextCreator.getCurrentTick() + " vehicle=" + this.getID()
					+ " road=" + (this.road == null ? -1 : this.road.getID())
					+ " lane=" + (this.getLane() == null ? -1 : this.getLane().getID())
					+ " onLane=" + this.onLane + " state=" + this.vehicleState);
			accRate_ = 0.0;
			this.accDecided_ = false;
		} else {
			accRate_ = this.plannedAcceleration_;
			this.hasAccelerationPlan_ = false;
		}
		
		// Snapshot the speed at the start of this tick. If this tick ends
		// with the vehicle transitioning onto a CoSim road,
		// executeRoadTransition() will restore this value so the speed
		// reported to CARLA matches the speed the vehicle had when it
		// entered the tick (in-tick braking / collision clamping is not
		// applied to the entering speed seen by CARLA).
		this.tickStartSpeed_ = this.currentSpeed_;
		
		/* Sanity check */
		if (distance_ < -0.001 || Double.isNaN(distance_))
			ContextCreator.logger.error("Vehicle.move(): distance_=" + distance_ + " " + this);
		if (currentSpeed_ < 0 || Double.isNaN(currentSpeed_))
			ContextCreator.logger.error("Vehicle.move(): currentSpeed_=" + currentSpeed_ + " " + this);
		if (Double.isNaN(accRate_))
			ContextCreator.logger.error("Vehicle.move(): accRate_=" + accRate_ + " " + this);
		
		this.endTime++;
		this.linkTravelTime++;
		
		double lastStepMove_ = 0;
		
		if (this.isOnLane()) { 
			double dx = 0; // Travel distance calculated by physics
			// Calculate the actual speed and acceleration
			double step = GlobalVariables.SIMULATION_STEP_SIZE;
			
			double dv = Math.max(accRate_ * step, -currentSpeed_); // Change of speed, no back up allowed
			if (dv + currentSpeed_ > 0) { // Still moving at the end of the cycle
				dx = currentSpeed_ * step + 0.5f * dv * step;
			} else { // Stops before the cycle end
				dx = 0.5f * currentSpeed_ * step;
			}
			if (Double.isNaN(dx)) {
				ContextCreator.logger.error("dx is NaN in move() for " + this);
			}

			double limited = collisionLimitedDx(dx);
			boolean collisionLimited = limited < Math.min(dx, this.distance_);
			dx = limited;

			// A planned downstream lane is a lane-changing objective, not permission
			// to leave the actual source lane diagonally. Preserve a usable mandatory
			// lane-changing zone and let the normal lane-changing model keep trying.
			dx = this.applyMandatoryLaneChangeJunctionHold(dx);
			if (!this.isOnLane() || this.getLane() == null || this.road == null) {
				// Bounded missed-turn recovery may have safely detached and requeued
				// the vehicle. Do not continue this already-started move against the
				// old lane geometry.
				this.movingFlag = false;
				return;
			}

			// Update longitudinal and lateral position. Active maneuvers progress even
			// when congestion reduces longitudinal movement to zero.
			lastStepMove_ = this.isLaneChanging()
					? this.updateActiveLaneChangeByDx(dx) : this.updateCoordByDx(dx, collisionLimited);
			if (collisionLimited) {
				// A hard stop can require more braking than the behavioral model
				// requests. Do not carry speed through a stationary bumper.
				double endSpeed = Math.max(0.0, 2.0 * lastStepMove_ / step - this.tickStartSpeed_);
				if (endSpeed < this.currentSpeed_) {
					this.currentSpeed_ = endSpeed;
					this.accRate_ = (endSpeed - this.tickStartSpeed_) / step;
				}
			}
		}
		if (!this.isOnLane()) {
			ContextCreator.getVehicleContext().addTransferringVehicles(this);
		}
		
		// Update the position of vehicles, 0<=distance_<=lane.length()
		if (this.distance_ < 0) {
			this.distance_ = 0;
		}
		this.stuckTime = nextStuckTime(this.stuckTime, lastStepMove_);
		this.stuckFlag = nextStuckFlag(this.stuckFlag, this.stuckTime,
				GlobalVariables.MAX_ROAD_TRAVERSAL_PATIENCE);
		if (lastStepMove_ > 0.001) {
			this.accummulatedDistance_ += lastStepMove_; // Record the moved distance
			this.movingFlag = true;
			this.stopLineWaitTicks = 0;
		} else {
			this.movingFlag = false;
			this.updateStopLineWaitTicks();
		}
		this.requestRoadPatienceRecoveryIfNeeded();
		
		if (this.isOnLane()) { 
			this.advanceInMacroList();
			this.advanceInLaneList();
		}
		this.updateNativeConnectorMembership();
	}

	static int nextStuckTime(int currentStuckTime, double lastStepMove) {
		if (lastStepMove > 0.001) return 0;
		int nonNegativeTime = Math.max(0, currentStuckTime);
		return nonNegativeTime == Integer.MAX_VALUE
				? Integer.MAX_VALUE : nonNegativeTime + 1;
	}

	static boolean nextStuckFlag(boolean currentStuckFlag, int currentStuckTime,
			int threshold) {
		return currentStuckFlag || currentStuckTime >= threshold;
	}

	private boolean prepareLaneChangeTarget() {
		if (this.nextRoad_ == null) {
			return true;
		}
		if (this.getNextLane() != null && this.getNextLane().getRoad() == this.nextRoad_) {
			return true;
		}

		// Route changes and external observations can leave nextLane_ unset or
		// attached to an older next road. Refresh it before any lane-changing model
		// is allowed to use that target.
		this.assignNextLane();
		if (this.nextRoad_ == null) {
			return true;
		}
		if (this.getNextLane() != null && this.getNextLane().getRoad() == this.nextRoad_) {
			return true;
		}

		this.requestMissedLaneTransitionRecovery();
		return this.nextRoad_ == null || (this.getNextLane() != null
				&& this.getNextLane().getRoad() == this.nextRoad_);
	}

	private void updateStopLineWaitTicks() {
		if (this.road == null || this.nextRoad_ == null
				|| this.road instanceof ConnectorRoad
				|| this.distance_ > STOP_LINE_WAIT_DISTANCE_METERS) {
			this.stopLineWaitTicks = 0;
			return;
		}
		Junction junction = this.nextJunction();
		if (junction == null || junction.getMandatoryStopDelay(
				this.road.getID(), this.nextRoad_.getID()) <= 0) {
			this.stopLineWaitTicks = 0;
			return;
		}
		this.stopLineWaitTicks += 1;
	}

	/**
	 * Road-traversal patience may change the route only after patience is depleted
	 * and the vehicle is frontmost on its lane. Rechecking this predicate when deferred recovery
	 * executes prevents a queued request from acting after the vehicle moves away
	 * or changes control state.
	 */
	private boolean isRoadTraversalPatienceDepletedAtLaneFront() {
		return this.stuckFlag && this.road != null
				&& (!(this.road instanceof ConnectorRoad)
						|| (this.currentConnector == this.road
								&& this.currentConnectorPath != null))
				&& this.getLane() != null && this.getLane().getRoad() == this.road
				&& this.getLane().firstVehicle() == this
				&& this.road.getControlType() != Road.COSIM;
	}

	private void requestRoadPatienceRecoveryIfNeeded() {
		if (!this.isRoadTraversalPatienceDepletedAtLaneFront()
				|| this.roadPatienceRecoveryResolved || this.destRoad_ == null) {
			return;
		}
		int currentTick = ContextCreator.getCurrentTick();
		int retryInterval = Math.max(1, GlobalVariables.SIMULATION_NETWORK_REFRESH_INTERVAL);
		if (this.roadPatienceLastRecoveryTick >= 0
				&& currentTick - this.roadPatienceLastRecoveryTick < retryInterval) {
			return;
		}
		this.deferredRoadPatienceRecoveryRequested = true;
		this.enqueueDeferredRoadRecovery();
	}

	private void requestMissedLaneTransitionRecovery() {
		if (this.restoreLatchedRoadTraversalRecovery()) {
			return;
		}
		boolean finalAttemptEligible =
				this.isRoadTraversalPatienceDepletedAtLaneFront();
		if (this.missedLaneRecoveryInitialAttempted
				&& (!finalAttemptEligible || this.missedLaneRecoveryFinalAttempted)) {
			return;
		}
		this.deferredMissedLaneRecoveryRequested = true;
		this.enqueueDeferredRoadRecovery();
	}

	private void enqueueDeferredRoadRecovery() {
		if (this.deferredRoadRecoveryQueued) return;
		VehicleContext vehicleContext = ContextCreator.getVehicleContext();
		if (vehicleContext == null) return;
		this.deferredRoadRecoveryQueued = true;
		vehicleContext.addDeferredRoadRecovery(this);
	}

	boolean claimTransferringQueueForTick(int tick) {
		return claimQueueForTick(this.transferringQueueTick_, tick);
	}

	boolean claimArrivalQueueForTick(int tick) {
		return claimQueueForTick(this.arrivalQueueTick_, tick);
	}

	private static boolean claimQueueForTick(AtomicInteger marker, int tick) {
		int observed = marker.get();
		while (observed != tick) {
			if (marker.compareAndSet(observed, tick)) return true;
			observed = marker.get();
		}
		return false;
	}

	/** Limit movement against the source lane and any lane occupied during a maneuver. */
	private double collisionLimitedDx(double requestedDx) {
		Lane source = getLane();
		double dx = Math.max(0.0, requestedDx);
		if (source == null || this.road == null || dx == 0.0) return dx;
		Vehicle physical = leading_ != null && leading_.getLane() == source ? leading_ : null;
		dx = clampOnPath(dx, source, this.distance_, physical);
		if (!isLaneChanging() || dx == 0.0) return dx;

		Lane target = getLaneChangeTargetLane();
		double remaining = getLaneChangeReservedDistance(target);
		if (!Double.isFinite(remaining)) return 0.0;
		// Lane-change progress is a fraction of the source lane's length.
		double scale = target.getLength() / source.getLength();
		if (!Double.isFinite(scale) || scale <= 0.0) return 0.0;
		double limited = clampOnPath(dx * scale, target, remaining, leadVehicle(target, remaining));
		return limited < dx * scale ? limited / scale : dx;
	}

	private double clampOnPath(double dx, Lane lane, double remaining, Vehicle leader) {
		Vehicle reserved = this.road.findLaneChangeReservedLeader(lane, this, remaining);
		if (leader != null || reserved != null) {
			double gap = Math.min(laneOccupancyGap(leader, lane), laneOccupancyGap(reserved, lane));
			return Math.min(dx, Math.max(0.0, gap));
		}
		// A leader already assigned to another segment may still have its
		// rear here. Only scan the route if this step could reach that rear.
		if (remaining >= dx + LONGEST_VEHICLE.get()) return dx;
		FollowingPath path = followingPath(lane);
		if (path == null) return dx;
		double gap = remaining + signedPathGap(path.via(), path.receiving(), dx - remaining, road.isRealizingMovement());
		return Math.min(dx, Math.max(0.0, gap));
	}

	private double applyMandatoryLaneChangeJunctionHold(double requestedDx) {
		if (this.isLaneChanging() || !this.hasIncompleteMandatoryLaneChange()) {
			return requestedDx;
		}

		double laneLength = this.getLane().getLength();
		double holdDistance = this.mandatoryLaneChangePreparationDistance();
		boolean noUsableLaneChangingZone = !Double.isFinite(laneLength)
				|| !Double.isFinite(holdDistance)
				|| this.road == null || this.road.getNumberOfLanes() <= 1
				|| !this.currentRoadHasLaneConnectingTo(this.getNextLane());
		if (noUsableLaneChangingZone
				|| this.isRoadTraversalPatienceDepletedAtLaneFront()) {
			this.requestMissedLaneTransitionRecovery();
			if (!this.hasIncompleteMandatoryLaneChange()) {
				return requestedDx;
			}
		}

		// The preparation boundary is also the only hold point. It includes the
		// configured endpoint buffer plus the longitudinal distance needed to
		// finish every remaining lateral maneuver at the current speed.
		if (noUsableLaneChangingZone) {
			return 0.0;
		}
		double distanceUntilHold = Math.max(0.0, this.distance_ - holdDistance);
		return Math.min(Math.max(0.0, requestedDx), distanceUntilHold);
	}

	private boolean hasIncompleteMandatoryLaneChange() {
		return this.onLane && this.road != null && this.getLane() != null
				&& this.nextRoad_ != null
				&& (this.getNextLane() == null || this.getNextLane().getRoad() != this.nextRoad_
						|| !this.isDirectLaneTransition(this.getLane(), this.getNextLane()));
	}

	private boolean currentRoadHasLaneConnectingTo(Lane targetLane) {
		if (this.road == null || targetLane == null) {
			return false;
		}
		for (Lane sourceLane : this.road.getLanes()) {
			if (this.isDirectLaneTransition(sourceLane, targetLane)) {
				return true;
			}
		}
		return false;
	}
	
	public double updateCoordByDx(double dx) {
		return updateCoordByDx(dx, false);
	}

	private double updateCoordByDx(double dx, boolean collisionLimited) {
		double lastStepMove = 0;
		boolean travelledMaxDist = false; // True when traveled with maximum distance (=dx).
		double distTravelled = 0; // The distance traveled so far.
		double oldv = currentSpeed_; // Speed at the beginning
		double step = GlobalVariables.SIMULATION_STEP_SIZE;
		accRate_ =  Math.max(this.maxDeceleration_, 2.0f * (dx - oldv * step) / (step * step));
		currentSpeed_ =  Math.max(currentSpeed_ + accRate_ * step, 0);
		while (!travelledMaxDist) {
			// If we can get all the way to the next coords on the route then, just go there
			// Do not round a collision-limited step up to a waypoint beyond the leader.
			if (distTravelled + nextDistance_ <= dx + (collisionLimited ? 0.0 : 1e-3)) {
				distTravelled += nextDistance_;
				this.setCurrentCoordInternal(this.coordMap.get(0));
				this.coordMap.remove(0);
				if (this.coordMap.isEmpty()) {
					this.distance_ = 0;
					this.setCurrentCoordInternal(this.getLane().getEndCoord());
					this.nextDistance_ = 0;
					lastStepMove = distTravelled;
					this.coordMap.add(this.currentCoord_);
					this.onLane = false; // add to junction
					break;
			} else {
				this.distance_ -= this.nextDistance_;
				this.updateBearingAndNextDistanceToCoordMap();
				if (this.onLane && this.getLane() != null) {
					currentSegmentIdx_++;
					currentLaneSlope_ = this.getLane().getSegmentSlope(currentSegmentIdx_);
				}
			}
			}
			// Otherwise move as far as we can 
			else {
				double distToMove = dx - distTravelled;
				if(distToMove > 0) {
					this.distance_ -=  distToMove;
					this.move2(this.coordMap.get(0), nextDistance_, distToMove);
					this.nextDistance_ -= distToMove;
				}
				lastStepMove =  dx;
				travelledMaxDist = true;
			}
		}
		return lastStepMove;
	}
	
	
	/**
	 * This function makes the vehicle follow the turning curve to get to the next lane.
	 */
	public void enterNextLane(Lane plane) {
		this.coordMap.clear();
		Lane currlane = this.getLane();
		double turningDistance = currlane == null ? 0.0 : currlane.getTurningDist(plane.getID());
		ArrayList<Coordinate> turningCoordinates = currlane == null
				? new ArrayList<Coordinate>() : currlane.getTurningCoords(plane.getID());
		if (turningDistance > 0.0 && !turningCoordinates.isEmpty()) {
			this.distance_ = turningDistance;
			this.coordMap.addAll(turningCoordinates);
			this.updateBearingAndNextDistanceToCoordMap(null);
		}
		else {
			Coordinate targetCoord = plane.getStartCoord();
			this.nextDistance_ = ContextCreator.getCityContext().getDistance(this.getCurrentCoord(), targetCoord);
			this.distance_ = this.nextDistance_;
			this.coordMap.add(targetCoord);
		}
	}

	/**
	 * This function changes the vehicle from its current road to the next road.
	 * 
	 * @return 0-fail , 1-success to change the road
	 */
	public synchronized boolean changeRoad() {
		return this.changeRoadWithOutcome(false).completesSourceTraversal();
	}

	/**
	 * Change road while optionally preserving an externally asserted exact lane.
	 * Exact mode keeps all normal gates but disables reroute and alternate-lane
	 * gridlock recovery.
	 */
	public synchronized boolean changeRoad(boolean exactTargetLane) {
		return this.changeRoadWithOutcome(exactTargetLane).completesSourceTraversal();
	}

	public synchronized RoadTransitionOutcome changeRoadWithOutcome() {
		return this.changeRoadWithOutcome(false);
	}

	private RoadTransitionOutcome changeRoadWithOutcome(boolean exactTargetLane) {
		if (this.isReachDest) {
			this.onLane = false;
			return RoadTransitionOutcome.ALREADY_ARRIVED;
		}
		Road sourceRoad = this.road;
		if (!this.changeRoadInternal(exactTargetLane)) {
			return RoadTransitionOutcome.BLOCKED;
		}
		// A permission reopening can install a route during changeRoadInternal().
		// Classify the completed movement, not the route that existed before retry.
		return this.road != null && this.road != sourceRoad ? RoadTransitionOutcome.ROAD_CHANGED
				: RoadTransitionOutcome.ARRIVED;
	}

	private boolean changeRoadInternal(boolean exactTargetLane) {
		if (this.isLaneChanging()) return false;
		if ((this.waitingForLaneAccess || this.nextRoad_ == null
				&& mets_r.facility.LaneAccessControl.hasRestrictions())
				&& this.road != null && this.destRoad_ != null
				&& this.road != this.destRoad_ && !(this.road instanceof ConnectorRoad)
				&& this.accessRouteEpoch != mets_r.facility.LaneAccessControl.getEpoch()) {
			rerouteForLaneAccess();
		}
		// Check if the vehicle has reached the destination or not
		if (this.isReachDest) {
			this.clearShadowImpact(); // Clear shadow impact if already reaches destination
			this.onLane = false;
			return true; // Only reach destination once
		} 
		else if (this.nextRoad_ != null) {
			if (this.road == null) {
				logStuckTransferFailure("NO_CURRENT_ROAD", null, null, false, true,
						this.getNextLane(), Double.NaN, 1.2 * this.length(), null);
				return false;
			}
			if (this.road instanceof ConnectorRoad) {
				ConnectorRoad connector = (ConnectorRoad) this.road;
				Lane targetLane = this.currentConnectorPath == null ? null
						: this.currentConnectorPath.getTargetLane();
				if (this.currentConnector != connector || targetLane == null
						|| connector.getTargetRoad() != this.nextRoad_
						|| this.getLane() != connector.getLane(this.currentConnectorPath)
						|| !this.isDirectLaneTransition(this.getLane(), targetLane)) {
					return false;
				}
				return this.executeRoadTransitionInternal(targetLane, this.nextRoad_, null, null);
			}
			if (!this.nextRoadMatchesPath()) {
				logStuckTransferFailure("ROUTE_MISMATCH", null, null, false, true,
						this.getNextLane(), Double.NaN, 1.2 * this.length(), null);
				if (exactTargetLane) return false;
				ContextCreator.logger.warn("changeRoad: route mismatch for vehicle " + this.getID()
						+ " current road " + this.road.getOrigID()
						+ " next road " + this.nextRoad_.getOrigID() + "; rerouting.");
				this.rerouteAndSetNextRoad();
				return false;
			}
			ConnectorRoad plannedConnector = ContextCreator.getRoadContext()
					.getConnector(this.road, this.nextRoad_);
			if (this.getNextLane() == null && (plannedConnector == null || exactTargetLane)) {
				this.assignNextLane();
			}
			ConnectorRoad.ConnectorPath plannedConnectorPath = plannedConnector == null
					? null : exactTargetLane
							? plannedConnector.getPath(this.getLane(), this.getNextLane())
							: plannedConnector.selectPath(this.getLane(), this.getNextLane());
			if (plannedConnectorPath != null) {
				ConnectorRoad.ConnectorPath allowed = this.accessiblePath(
						plannedConnector, this.getLane(), plannedConnectorPath, exactTargetLane);
				if (allowed == null) {
					this.waitingForLaneAccess = true;
					logStuckTransferFailure("LANE_ACCESS", this.nextJunction(), null, false, true,
							this.getNextLane(), Double.NaN, 1.2 * this.length(), null);
					long epoch = mets_r.facility.LaneAccessControl.getEpoch();
					if (!exactTargetLane && this.accessRouteEpoch != epoch) {
						this.rerouteForLaneAccess();
					}
					return false;
				}
				plannedConnectorPath = allowed;
			}
			if (plannedConnectorPath == null) {
				if (exactTargetLane) return false;
				Lane missedTargetLane = this.getNextLane();
				this.requestMissedLaneTransitionRecovery();
				logStuckTransferFailure("MISSED_LANE_RECOVERY_QUEUED",
						this.nextJunction(), null, false, true, missedTargetLane, Double.NaN,
						1.2 * this.length(), null);
				// Route recovery only chooses the new legal successor. Retrying on the
				// next tick makes the repaired movement pass through the junction-control
				// and selected ConnectorPath headway gates below.
				return false;
			}
			this.setNextLaneTarget(plannedConnectorPath.getTargetLane());
			this.waitingForLaneAccess = false;
			ConnectorRoad.MovementPriority movementPriority =
					ConnectorRoad.movementPriorityForState(plannedConnectorPath.getState());
			Junction nextJunction = this.nextJunction();
			Signal signal = null;
			boolean movable = false;
			if (nextJunction == null) {
				movable = true;
			} else { // nextRoad data is consistent
				switch(nextJunction.getControlType()) {
					case Junction.NoControl:
					case Junction.Yield:
						movable = true;
						break;
					case Junction.Priority:
						movable = movementPriority
								!= ConnectorRoad.MovementPriority.BLOCKED;
						break;
					case Junction.DynamicSignal:
						signal = nextJunction.getSignal(this.road.getID(), this.nextRoad_.getID());
						if(nextJunction.getSignalState(this.road.getID(), this.nextRoad_.getID())<= Signal.Yellow)
							movable = true;
						break;
					case Junction.StaticSignal:
						signal = nextJunction.getSignal(this.road.getID(), this.nextRoad_.getID());
						if(nextJunction.getSignalState(this.road.getID(), this.nextRoad_.getID())<= Signal.Yellow)
							movable = true;
						break;
					case Junction.StopSign:
						if(nextJunction.getMandatoryStopDelay(this.road.getID(),
								this.nextRoad_.getID()) <= this.stopLineWaitTicks)
							movable = true;
						break;
					default:
						movable = true;
						break;
				}
			}

			double requiredGap = 1.2 * this.length();
			double targetGapForDebug = Double.NaN;
			boolean sourceRoadControlledByCosim = this.road.getControlType() == Road.COSIM;
			if(!sourceRoadControlledByCosim && !movable) {
				logStuckTransferFailure("CONTROL_GATE", nextJunction, signal, movable, true,
						this.getNextLane(), targetGapForDebug, requiredGap, null);
				return false;
			}
			if (!sourceRoadControlledByCosim
					&& !plannedConnector.canEnterByPriority(this, plannedConnectorPath)) {
				logStuckTransferFailure("YIELD_TO_PRIORITY", nextJunction, signal, false, true,
						this.getNextLane(), targetGapForDebug, requiredGap, null);
				return false;
			}

			return this.executeRoadTransitionInternal(this.getNextLane(), this.nextRoad_,
					plannedConnector, plannedConnectorPath);
		}
		else{
			// A missing route is not an arrival. Keep the vehicle at the boundary so
			// road-traversal patience can select a feasible successor if routing cannot
			// be restored. Same-road trips still arrive normally.
			if (this.destRoad_ != null && (this.road == null
					|| this.road.getID() != this.destRoad_.getID())) {
				return false;
			}
			this.reachDest();
			return true;
		}
	}
	
	/**
	 * Move across exactly one segment boundary. Physical-road entry selects and
	 * reserves the connector; connector exit enters the already-selected target
	 * lane. Recheck signed bumper space here for both transfer entry points.
	 *
	 * @return true when the transition was accepted; false when its target-lane
	 *         or connector-path admission could not be accepted
	 */
	public synchronized boolean executeRoadTransition(Lane targetLane, Road targetRoad) {
		return this.executeRoadTransitionInternal(targetLane, targetRoad, null, null);
	}

	private boolean executeRoadTransitionInternal(Lane targetLane, Road targetRoad,
			ConnectorRoad selectedConnector, ConnectorRoad.ConnectorPath selectedConnectorPath) {
		if (targetLane == null || targetRoad == null || targetLane.getRoad() != targetRoad) {
			return false;
		}
		Road sourceRoad = this.road;
		Lane sourceLane = this.getLane();
		if (sourceRoad == null || sourceLane == null || sourceLane.getRoad() != sourceRoad
				|| this.nextRoad_ == null || this.nextRoad_.getID() != targetRoad.getID()) {
			return false;
		}
		if (sourceRoad instanceof ConnectorRoad) {
			ConnectorRoad connector = (ConnectorRoad) sourceRoad;
			ConnectorRoad.ConnectorPath connectorPath = connector.getPath(sourceLane);
			if (connector != this.currentConnector || connectorPath == null
					|| connectorPath != this.currentConnectorPath
					|| connector.getTargetRoad() != targetRoad
					|| connectorPath.getTargetLane() != targetLane
					|| !this.isDirectLaneTransition(sourceLane, targetLane)) {
				return false;
			}
			double gap = signedPathGap(null, targetLane, 0.0);
			if (gap < 0.0) {
				logStuckTransferFailure("CONNECTOR_EXIT_HEADWAY", null, null,
						true, true, targetLane, gap, 0.0, null);
				return false;
			}
			this.coordMap.clear();
			// Segment exit releases connector occupancy immediately. Rear overlap
			// must not prevent lane changes on the receiving road.
			this.removeFromCurrentLane();
			this.removeFromCurrentRoad();
			this.distance_ = 0.0;
			this.nextDistance_ = 0.0;
			this.appendToLane(targetLane);
			this.appendToRoad(targetRoad);
			return true;
		}

		ConnectorRoad connector = selectedConnector;
		ConnectorRoad.ConnectorPath connectorPath = selectedConnectorPath;
		if (connector == null || connectorPath == null) {
			connector = ContextCreator.getRoadContext().getConnector(sourceRoad, targetRoad);
			connectorPath = connector == null ? null : connector.getPath(sourceLane, targetLane);
		}
		if (connector == null || connector.getSourceRoad() != sourceRoad
				|| connector.getTargetRoad() != targetRoad || connectorPath == null
				|| connectorPath.getSourceLane() != sourceLane
				|| connectorPath.getTargetLane() != targetLane) {
			return false;
		}
		Lane connectorLane = connector == null || connectorPath == null ? null
				: connector.getLane(connectorPath);
		if (connector == null || connectorPath == null || connectorLane == null) {
			return false;
		}
		// Keep the existing short-path occupancy classification. A front
		// crossing either boundary needs no additional length of free space.
		boolean requireClearConnectorPath = connector.requiresClearPathAdmission(
				connectorPath, 1.2 * this.length());
		double gap = signedPathGap(connectorLane, targetLane, 0.0);
		if (gap < 0.0) {
			logStuckTransferFailure("CONNECTOR_PATH_HEADWAY", this.nextJunction(), null,
					true, true, connectorLane, gap, 0.0, null);
			return false;
		}
		if (!ContextCreator.getRoadContext().tryEnterConnector(connector,
				connectorPath, this, requireClearConnectorPath)) {
			return false;
		}
		boolean transitioned = false;
		try {
			double handoffSpeed = this.currentSpeed_;
			if (connector.getControlType() == Road.COSIM
					&& sourceRoad.getControlType() != Road.COSIM
					&& Double.isFinite(this.tickStartSpeed_)) {
				handoffSpeed = Math.max(handoffSpeed, this.tickStartSpeed_);
			}
			this.coordMap.clear();
			this.removeFromCurrentLane();
			this.removeFromCurrentRoad();
			this.distance_ = 0.0;
			this.nextDistance_ = 0.0;
			this.appendToLane(connectorLane);
			this.appendToRoad(connector);
			this.setNextLaneTarget(targetLane);
			this.currentConnector = connector;
			this.currentConnectorPath = connectorPath;
			this.currentSpeed_ = Math.max(0.0, handoffSpeed);
			ContextCreator.getRoadContext().updateConnectorVehicleState(connector, this);
			transitioned = true;
			return true;
		} finally {
			if (!transitioned) releaseUnusedConnectorAdmission(connector);
		}
	}

	/** A temporary prohibition can change the path, never the trip endpoint or recovery position. */
	private void rerouteForLaneAccess() {
		this.accessRouteEpoch = mets_r.facility.LaneAccessControl.getEpoch();
		if (this.road == null || this.destRoad_ == null) return;
		List<Road> allowed = RouteContext.shortestPathRoute(this.road, this.destRoad_,
				this.rand_route_only, getAccessCategory(), canLeaveRestrictedOrigin());
		if (allowed != null && !allowed.isEmpty()) {
			this.waitingForLaneAccess = !this.updateRoute(new ArrayList<Road>(allowed));
		} else this.waitingForLaneAccess = true;
	}

	private boolean accessBlocksRecovery() {
		return !(this.road instanceof ConnectorRoad) && (this.waitingForLaneAccess
				|| this.roadPath != null && mets_r.facility.LaneAccessControl.hasRestrictions()
				&& !RouteContext.isRouteAccessible(this.roadPath, getAccessCategory(), canLeaveRestrictedOrigin()));
	}

	private void releaseUnusedConnectorAdmission(ConnectorRoad connector) {
		if (connector == null) return;
		if (this.currentConnector == connector) {
			this.clearNativeConnectorMembership();
			return;
		}
		ContextCreator.getRoadContext().leaveConnector(connector, this);
	}

	private void updateNativeConnectorMembership() {
		ConnectorRoad connector = this.currentConnector;
		if (connector == null) return;
		if (!this.onRoad || this.road != connector
				|| this.currentConnectorPath == null
				|| this.getLane() != connector.getLane(this.currentConnectorPath)
				|| !Double.isFinite(this.distance_)) {
			this.clearNativeConnectorMembership();
			return;
		}
		ContextCreator.getRoadContext().updateConnectorVehicleState(connector, this);
	}

	private void clearNativeConnectorMembership() {
		ConnectorRoad connector = this.currentConnector;
		if (connector == null) {
			this.currentConnectorPath = null;
			return;
		}
		ContextCreator.getRoadContext().leaveConnector(connector, this);
		this.currentConnector = null;
		this.currentConnectorPath = null;
	}

	public ConnectorRoad getCurrentConnector() {
		return this.currentConnector;
	}

	public ConnectorRoad.ConnectorPath getCurrentConnectorPath() {
		return this.currentConnectorPath;
	}

	/** True only while the vehicle is attached to its connector segment. */
	public boolean isOnConnector() {
		return this.onRoad && this.currentConnector != null
				&& this.road == this.currentConnector;
	}

	public double getConnectorDistanceRemaining() {
		if (!this.isOnConnector() || this.getLane() == null) return Double.NaN;
		return Double.isFinite(this.distance_) ? Math.max(0.0, this.distance_) : Double.NaN;
	}

	/** Prefer exact connector-lane distance, with a geometry fallback for malformed state. */
	public synchronized double getEstimatedConnectorDistanceRemaining() {
		if (!this.isOnConnector() || this.currentConnector == null) return 0.0;
		double nativeRemaining = this.getConnectorDistanceRemaining();
		if (Double.isFinite(nativeRemaining)) return nativeRemaining;
		double estimated = this.currentConnector.estimateRemainingDistance(this.currentCoord_);
		return Double.isFinite(estimated) ? Math.max(0.0, estimated) : Double.NaN;
	}

	public synchronized double getEstimatedConnectorTravelTimeRemaining() {
		if (this.currentConnector == null || !this.isOnConnector()) return 0.0;
		double remainingDistance = this.getEstimatedConnectorDistanceRemaining();
		double selectedPathLength = this.currentConnector
				.getPathLength(this.currentConnectorPath);
		double connectorLength = Double.isFinite(selectedPathLength)
				? Math.max(0.0, selectedPathLength)
				: Math.max(0.0, this.currentConnector.getLength());
		double connectorTravelTime = Math.max(0.0, this.currentConnector.getTravelTime());
		if (!Double.isFinite(remainingDistance)) return Double.NaN;
		if (connectorLength <= 0.0) return 0.0;
		return connectorTravelTime * Math.min(1.0, remainingDistance / connectorLength);
	}

	/** Remaining trip distance including current and future connector movements. */
	public synchronized double getDistToTravelIncludingConnectors() {
		double remaining = Math.max(0.0, this.getDistToTravel());
		return remaining + this.futureConnectorMetric(false);
	}

	/** Connector-only component of the remaining trip distance. */
	public synchronized double getRemainingConnectorDistance() {
		double remaining = this.isOnConnector()
				? this.getEstimatedConnectorDistanceRemaining() : 0.0;
		if (!Double.isFinite(remaining)) remaining = 0.0;
		return remaining + this.futureConnectorMetric(false);
	}

	/** Connector-only component of the remaining trip travel-time estimate. */
	public synchronized double getRemainingConnectorTravelTime() {
		double remaining = this.isOnConnector()
				? this.getEstimatedConnectorTravelTimeRemaining() : 0.0;
		if (!Double.isFinite(remaining)) remaining = 0.0;
		return remaining + this.futureConnectorMetric(true);
	}

	private double futureConnectorMetric(boolean travelTime) {
		if (this.roadPath == null || this.roadPath.size() < 2
				|| ContextCreator.getRoadContext() == null) return 0.0;
		double total = 0.0;
		boolean skippedOccupiedConnector = false;
		for (int i = 0; i < this.roadPath.size() - 1; i++) {
			Road source = this.roadPath.get(i);
			Road target = this.roadPath.get(i + 1);
			ConnectorRoad connector = ContextCreator.getRoadContext()
					.getConnector(source, target);
			if (connector == null) continue;
			// A native connector entry deliberately keeps roadPath at [source, target, ...].
			// Its remaining geometry was already included above, so do not add the full
			// source-to-target connector a second time.
			if (!skippedOccupiedConnector && this.road == this.currentConnector
					&& connector == this.currentConnector
					&& source == connector.getSourceRoad()
					&& target == connector.getTargetRoad()) {
				skippedOccupiedConnector = true;
				continue;
			}
			double value;
			if (travelTime) {
				value = connector.getTravelTime();
			}
			else {
				ConnectorRoad.ConnectorPath selectedPath = null;
				if (source == this.road && target == this.nextRoad_
						&& this.getLane() != null) {
					selectedPath = connector.selectPath(this.getLane(), this.getNextLane());
				}
				double selectedLength = connector.getPathLength(selectedPath);
				value = Double.isFinite(selectedLength)
						? selectedLength : connector.getLength();
			}
			if (Double.isFinite(value) && value > 0.0) total += value;
		}
		return total;
	}

	/** Immutable vehicle-local state required to restore an active connector. */
	public static final class ConnectorPersistenceSnapshot {
		private final ConnectorRoad connector;
		private final ConnectorRoad.ConnectorPath connectorPath;
		private final ArrayList<Coordinate> remainingCoordinates;
		private final double distance;
		private final double nextDistance;
		private final int segmentIndex;
		private final double laneSlope;

		private ConnectorPersistenceSnapshot(ConnectorRoad connector,
				ConnectorRoad.ConnectorPath connectorPath,
				ArrayList<Coordinate> remainingCoordinates, double distance,
				double nextDistance, int segmentIndex, double laneSlope) {
			this.connector = connector;
			this.connectorPath = connectorPath;
			this.remainingCoordinates = remainingCoordinates;
			this.distance = distance;
			this.nextDistance = nextDistance;
			this.segmentIndex = segmentIndex;
			this.laneSlope = laneSlope;
		}

		public ConnectorRoad getConnector() { return this.connector; }
		public ConnectorRoad.ConnectorPath getConnectorPath() { return this.connectorPath; }
		public List<Coordinate> getRemainingCoordinates() {
			return Collections.unmodifiableList(this.remainingCoordinates);
		}
		public double getDistance() { return this.distance; }
		public double getNextDistance() { return this.nextDistance; }
		public int getSegmentIndex() { return this.segmentIndex; }
		public double getLaneSlope() { return this.laneSlope; }
	}

	/** Capture connector fields atomically with respect to road transitions. */
	public synchronized ConnectorPersistenceSnapshot getConnectorPersistenceSnapshot() {
		ConnectorRoad connector = this.currentConnector;
		if (!this.isOnConnector()) return null;
		ConnectorRoad.ConnectorPath connectorPath = this.currentConnectorPath;
		if (connectorPath == null || !connector.getPaths().contains(connectorPath)) {
			throw new IllegalStateException("Vehicle " + this.getID()
					+ " has incomplete connector-path state");
		}
		Lane targetLane = connectorPath.getTargetLane();
		if (targetLane == null || targetLane.getRoad() != connector.getTargetRoad()
				|| connectorPath.getTargetLane() != targetLane) {
			throw new IllegalStateException("Vehicle " + this.getID()
					+ " has incomplete connector target-lane state");
		}
		ArrayList<Coordinate> remaining = new ArrayList<Coordinate>();
		for (Coordinate coordinate : this.coordMap) {
			if (coordinate != null) remaining.add(new Coordinate(coordinate));
		}
		return new ConnectorPersistenceSnapshot(connector, connectorPath,
				remaining, this.distance_, this.nextDistance_,
				this.currentSegmentIdx_, this.currentLaneSlope_);
	}

	/**
	 * Restore the physical path and occupancy on the saved connector lane.
	 * Normal admission checks are bypassed because all occupants share one snapshot.
	 */
	public synchronized void restoreConnectorPersistenceState(
			ConnectorRoad connector, ConnectorRoad.ConnectorPath connectorPath,
			List<Coordinate> remainingCoordinates, double restoredDistance,
			double restoredNextDistance, int restoredSegmentIndex,
			double restoredLaneSlope, Coordinate restoredPose,
			double restoredBearing) {
		boolean validAttachment = connector != null && connectorPath != null
				&& isValidConnectorPersistenceAttachment(this.road, this.getLane(),
						connector, connector.getLane(connectorPath));
		if (connector == null || connectorPath == null || restoredPose == null
				|| !validAttachment
				|| !connector.getPaths().contains(connectorPath)
				|| connectorPath.getTargetLane() == null
				|| connectorPath.getTargetLane().getRoad() != connector.getTargetRoad()
				|| this.currentConnector != null
				|| !Double.isFinite(restoredDistance) || restoredDistance < 0.0
				|| !Double.isFinite(restoredNextDistance) || restoredNextDistance < 0.0) {
			throw new IllegalArgumentException("Invalid saved connector state for vehicle "
					+ this.getID());
		}
		this.currentCoord_ = new Coordinate(restoredPose);
		this.bearing_ = restoredBearing;
		this.distance_ = restoredDistance;
		this.nextDistance_ = restoredNextDistance;
		this.currentSegmentIdx_ = Math.max(0, restoredSegmentIndex);
		this.currentLaneSlope_ = restoredLaneSlope;
		this.coordMap.clear();
		if (remainingCoordinates != null) {
			for (Coordinate coordinate : remainingCoordinates) {
				if (coordinate != null) this.coordMap.add(new Coordinate(coordinate));
			}
		}
		if (this.coordMap.isEmpty()) this.coordMap.add(new Coordinate(restoredPose));
		this.currentConnector = connector;
		this.currentConnectorPath = connectorPath;
		this.nextRoad_ = connector.getTargetRoad();
		this.setNextLaneTarget(connectorPath.getTargetLane());
		this.onRoad = true;
		this.onLane = true;

		try {
			ContextCreator.getRoadContext().restoreConnectorVehicle(connector, this);
		} catch (RuntimeException ex) {
			this.currentConnector = null;
			this.currentConnectorPath = null;
			throw ex;
		}
		this.syncPreviousEpochCoord();
		if (this.getLane() != null) {
			this.advanceInLaneList();
			this.retreatInLaneList();
		}
		this.advanceInMacroList();
		this.retreatInMacroList();
	}

	/**
	 * Return why this macro-road member cannot safely be handed from native
	 * stepping to external control, or {@code null} when its representation is
	 * safe. Connector occupants and vehicles with unfinished route preparation are
	 * also
	 * accepted: connector motion and any required lane changing transfer to the
	 * external simulator with the controlled segment.
	 */
	public synchronized String coSimTakeoverBlockReason(Road takeoverRoad) {
		if (takeoverRoad == null) return "Requested takeover road is null";
		if (!this.onRoad) return "Vehicle " + this.ID + " is not marked on-road";
		if (this.road != takeoverRoad) {
			return "Vehicle " + this.ID + " macro membership disagrees with its current road";
		}
		Coordinate pose = this.currentCoord_;
		if (pose == null || !Double.isFinite(pose.x) || !Double.isFinite(pose.y)
				|| !Double.isFinite(pose.z)) {
			return "Vehicle " + this.ID + " has no finite current pose";
		}
		if (this.getLane() == null) {
			return "Vehicle " + this.ID + " has no current lane";
		}
		if (this.getLane().getRoad() != takeoverRoad) {
			return "Vehicle " + this.ID + " current lane belongs to a different road";
		}
		if (this.currentConnector == null && this.currentConnectorPath != null) {
			return "Vehicle " + this.ID + " has a connector path without connector membership";
		}
		if (this.currentConnector != null
				&& (this.currentConnector != takeoverRoad
						|| this.currentConnectorPath == null
						|| !this.currentConnector.getPaths().contains(this.currentConnectorPath)
						|| this.currentConnector.getLane(this.currentConnectorPath) != this.getLane())) {
			return "Vehicle " + this.ID + " has malformed native connector membership";
		}
		if (!this.onLane) {
			double endpointError = ContextCreator.getCityContext().getDistance(
					pose, this.getLane().getEndCoord());
			boolean recoverableLaneEnd = !this.isDormantOnRoad() && this.nextRoad_ != null
					&& Double.isFinite(this.distance_)
					&& Math.abs(this.distance_) <= COINCIDENT_WAYPOINT_TOLERANCE_METERS
					&& Double.isFinite(endpointError)
					&& endpointError <= AUTHORITATIVE_LANE_ENDPOINT_TOLERANCE_METERS;
			if (recoverableLaneEnd) return null;
			return "Vehicle " + this.ID + " has inconsistent off-lane state: distance="
					+ this.distance_ + ", endpointErrorMeters=" + endpointError;
		}
		double laneLength = this.getLane().getLength();
		if (!Double.isFinite(laneLength) || laneLength < 0.0
				|| !Double.isFinite(this.distance_)
				|| this.distance_ < -COINCIDENT_WAYPOINT_TOLERANCE_METERS) {
			return "Vehicle " + this.ID + " has distance " + this.distance_
					+ " outside current lane length " + laneLength
					+ " (unfinished native connector or corrupt lane state)";
		}
		if (this.distance_ > laneLength + COINCIDENT_WAYPOINT_TOLERANCE_METERS) {
			return "Vehicle " + this.ID + " has distance " + this.distance_
					+ " outside current lane length " + laneLength
					+ " (corrupt lane state)";
		}
		return null;
	}

	/**
	 * Rebind METS-R's mirrored membership to an externally authoritative COSIM
	 * observation without projecting or validating its geometry. A null segment
	 * retains current membership. Explicit lane/path selections are bookkeeping;
	 * native lane distance and geometry are rebuilt only at handoff. The supplied
	 * pose, bearing, and speed are retained exactly.
	 *
	 * @return true after the observation has been mirrored
	 */
	public synchronized boolean synchronizeAuthoritativeCoSimObservation(
			Road observedSegment, Lane observedLane,
			ConnectorRoad.ConnectorPath observedConnectorPath,
			Coordinate authoritativePose,
			double authoritativeBearing, double authoritativeSpeed) {
		return synchronizeCoSimObservation(observedSegment, observedLane, observedConnectorPath,
				authoritativePose, authoritativeBearing, authoritativeSpeed, false, 0.0);
	}

	/** Preserve the assigned route on projected observations, including a
	 * temporary miss (null segment). Only the lane distance is projected. */
	public synchronized boolean synchronizeProjectedCoSimObservation(
			Road segment, Lane lane, ConnectorRoad.ConnectorPath path, Coordinate pose,
			double bearing, double speed, double downstreamDistance) {
		if (segment != null && !Double.isFinite(downstreamDistance)) {
			throw new IllegalArgumentException("Projected distance must be finite");
		}
		return synchronizeCoSimObservation(segment, lane, path, pose, bearing, speed,
				true, downstreamDistance);
	}

	private ArrayList<Road> routeFromObservation(Road segment) {
		List<Road> route = this.roadPath;
		if (route == null || route.isEmpty()) return null;
		boolean connector = segment instanceof ConnectorRoad;
		Road physical = connector ? ((ConnectorRoad) segment).getSourceRoad() : segment;
		int start = route.indexOf(physical);
		if (start < 0) return null;
		ArrayList<Road> suffix = new ArrayList<>(route.subList(start, route.size()));
		if (connector) suffix.set(0, segment);
		return suffix;
	}

	private boolean synchronizeCoSimObservation(Road observedSegment, Lane observedLane,
			ConnectorRoad.ConnectorPath observedConnectorPath, Coordinate authoritativePose,
			double authoritativeBearing, double authoritativeSpeed,
			boolean projected, double downstreamDistance) {
		this.requireNoPendingRecoveryForPositioning();
		Road targetSegment = observedSegment == null ? this.road : observedSegment;
		if (targetSegment == null || targetSegment.getControlType() != Road.COSIM) {
			throw new IllegalArgumentException(
					"Authoritative observation requires a controlled COSIM segment");
		}
		if (authoritativePose == null || !Double.isFinite(authoritativePose.x)
				|| !Double.isFinite(authoritativePose.y)
				|| !Double.isFinite(authoritativePose.z)
				|| !Double.isFinite(authoritativeBearing)
				|| !Double.isFinite(authoritativeSpeed)
				|| authoritativeSpeed < 0.0) {
			throw new IllegalArgumentException(
					"Authoritative observation requires a finite pose, bearing, and non-negative speed");
		}
		if (observedSegment == null) {
			this.applyAuthoritativeCoSimPose(authoritativePose, authoritativeBearing,
					authoritativeSpeed, projected);
			return true;
		}

		ConnectorRoad connector = observedSegment instanceof ConnectorRoad
				? (ConnectorRoad) observedSegment : null;
		Lane mirroredLane;
		if (connector == null) {
			if (observedLane == null || observedLane.getRoad() != observedSegment) {
				throw new IllegalArgumentException(
						"Authoritative physical-road observation requires a lane on that road");
			}
			mirroredLane = observedLane;
		} else {
			if (observedConnectorPath == null
					|| !connector.getPaths().contains(observedConnectorPath)
					|| observedConnectorPath.getSourceLane() == null
					|| observedConnectorPath.getTargetLane() == null
					|| observedConnectorPath.getSourceLane().getRoad()
							!= connector.getSourceRoad()
					|| observedConnectorPath.getTargetLane().getRoad()
							!= connector.getTargetRoad()) {
				throw new IllegalArgumentException(
						"Authoritative connector observation requires a valid connector path");
			}
			mirroredLane = connector.getLane(observedConnectorPath);
			if (mirroredLane == null || mirroredLane.getRoad() != connector) {
				throw new IllegalArgumentException(
						"Authoritative connector observation has no connector lane");
			}
		}

		boolean membershipChanged = this.road != observedSegment || this.getLane() != mirroredLane
				|| !this.onRoad || !this.onLane || this.currentConnector != connector
				|| this.currentConnectorPath != observedConnectorPath;
		boolean advanceRoute = projected && this.road != observedSegment;
		ArrayList<Road> suffix = advanceRoute ? routeFromObservation(observedSegment) : null;
		if (membershipChanged) {
			if (advanceRoute || !projected) this.clearShadowImpact();
			if (this.currentConnector != null) this.clearNativeConnectorMembership();
			this.removeFromCurrentLane();
			this.removeFromCurrentRoad();
			ContextCreator.getRoadContext().removeVehicleFromEnteringQueues(this);
			this.distance_ = 0.0;
			this.appendToRoadForTeleport(observedSegment);
			this.insertToLane(mirroredLane);
			this.currentConnector = connector;
			this.currentConnectorPath = observedConnectorPath;
		}
		if (projected) {
			this.distance_ = Math.max(0.0, Math.min(mirroredLane.getLength(), downstreamDistance));
			this.advanceInLaneList();
			this.retreatInLaneList();
			if (advanceRoute) {
				this.roadPath = suffix;
				this.setShadowImpact();
				this.setDistToTravelEstimate(this.routeDistanceFromCurrentPosition(suffix));
				this.nextRoad_ = connector != null ? connector.getTargetRoad()
						: suffix != null && suffix.size() > 1 ? suffix.get(1) : null;
			}
			if (membershipChanged) {
				this.setNextLaneTarget(observedConnectorPath == null
						? null : observedConnectorPath.getTargetLane());
				if (connector == null && this.nextRoad_ != null) this.assignNextLane();
			}
		}
		if (membershipChanged || projected) {
			this.advanceInMacroList();
			this.retreatInMacroList();
		}
		this.applyAuthoritativeCoSimPose(authoritativePose, authoritativeBearing,
				authoritativeSpeed, projected);
		if (connector != null) {
			if (membershipChanged) ContextCreator.getRoadContext().mirrorAuthoritativeConnectorVehicle(connector, this);
			ContextCreator.getRoadContext().updateConnectorVehicleState(connector, this);
		}
		return true;
	}

	private void applyAuthoritativeCoSimPose(Coordinate pose, double bearing, double speed, boolean projected) {
		if (!projected) {
			this.clearShadowImpact();
			this.roadPath = null;
			this.nextRoad_ = this.currentConnector == null ? null : this.currentConnector.getTargetRoad();
			this.setNextLaneTarget(this.currentConnectorPath == null ? null : this.currentConnectorPath.getTargetLane());
			this.Nshadow = 0;
			this.futureRoutingRoad.clear();
			this.distToTravel_ = 0.0;
			this.distToTravelReferenceDistance_ = 0.0;
		}
		this.atOrigin = false;
		this.isReachDest = false;
		this.resetStuckStateForSegment();
		this.accRate_ = 0.0;
		this.accDecided_ = false;
		this.hasAccelerationPlan_ = false;
		this.resetLaneChangeRuntimeState();
		this.coordMap.clear();
		this.coordMap.add(new Coordinate(pose));
		this.nextDistance_ = 0.0;
		this.currentSegmentIdx_ = 0;
		this.currentLaneSlope_ = 0.0;
		this.bearing_ = bearing;
		this.currentSpeed_ = speed;
		this.setPreviousEpochCoord(pose);
		this.setCurrentCoord(pose);
	}

	/**
	 * Position a newly initialized vehicle on its already-admitted connector lane
	 * without discarding the trip route prepared on the source road.
	 */
	public synchronized void positionInitializedCoSimConnectorVehicle(
			double projectedDownstreamDistance, Coordinate authoritativePose,
			double authoritativeBearing, double authoritativeSpeed) {
		this.requireNoPendingRecoveryForPositioning();
		ConnectorRoad connector = this.currentConnector;
		ConnectorRoad.ConnectorPath connectorPath = this.currentConnectorPath;
		Lane connectorLane = connector == null || connectorPath == null
				? null : connector.getLane(connectorPath);
		if (connector == null || connectorPath == null || connectorLane == null
				|| this.road != connector || this.getLane() != connectorLane || !this.onRoad
				|| !Double.isFinite(projectedDownstreamDistance)
				|| authoritativePose == null || !Double.isFinite(authoritativePose.x)
				|| !Double.isFinite(authoritativePose.y)
				|| !Double.isFinite(authoritativePose.z)
				|| !Double.isFinite(authoritativeBearing)
				|| !Double.isFinite(authoritativeSpeed) || authoritativeSpeed < 0.0) {
			throw new IllegalArgumentException(
					"Initialized COSIM connector position is inconsistent");
		}
		double laneLength = connectorLane.getLength();
		if (!Double.isFinite(laneLength) || laneLength < 0.0) {
			throw new IllegalArgumentException("Initialized COSIM connector has no usable length");
		}
		double distance = Math.max(0.0,
				Math.min(laneLength, projectedDownstreamDistance));
		this.preserveConnectorMembershipOnLaneDetach = true;
		try {
			this.removeFromCurrentLane();
			connector.teleportVehicle(this, connectorLane, distance);
			this.setCurrentCoord(new Coordinate(authoritativePose));
			this.bearing_ = authoritativeBearing;
			this.currentLaneSlope_ = 0.0;
			this.setPreviousEpochCoord(authoritativePose);
			this.currentSpeed_ = authoritativeSpeed;
			this.updateNativeConnectorMembership();
		} finally {
			this.preserveConnectorMembershipOnLaneDetach = false;
		}
	}

	/** Connector state can only be restored on the connector's own lane. */
	static boolean isValidConnectorPersistenceAttachment(
			Road restoredRoad, Lane restoredLane, Road connectorRoad,
			Lane connectorLane) {
		return connectorRoad != null && connectorLane != null
				&& restoredRoad == connectorRoad && restoredLane == connectorLane;
	}

	/**
	 * Synchronize the lane-list representation of a vehicle on a
	 * COSIM road with an authoritative external pose. Validation is completed
	 * before the vehicle is detached, so a rejected observation leaves position,
	 * lane membership, distance, speed, bearing, and route state unchanged.
	 *
	 * @return projected distance from the observed lane's downstream endpoint
	 * @throws IllegalArgumentException when the observation is inconsistent with
	 *         the current co-simulation state or is too far from the asserted lane
	 */
	public synchronized double synchronizeCoSimLaneObservation(Road observedRoad,
			Lane observedLane, Coordinate authoritativePose, double authoritativeBearing,
			double authoritativeSpeed) {
		if (this.road == null) {
			throw new IllegalArgumentException("Vehicle has no current road");
		}
		if (this.getLane() == null) {
			throw new IllegalArgumentException("Vehicle has no retained current lane");
		}
		boolean reattachingFromJunction = !this.onLane;
		if (reattachingFromJunction) {
			if (!this.onRoad || this.isDormantOnRoad() || this.nextRoad_ == null
					|| this.getLane().getRoad() != this.road) {
				throw new IllegalArgumentException(
						"Vehicle is not in a recoverable active lane-end handoff state");
			}
			if (this.currentCoord_ == null) {
				throw new IllegalArgumentException(
						"Off-lane vehicle has no retained lane-end pose");
			}
			double laneEndDistance = ContextCreator.getCityContext().getDistance(
					this.currentCoord_, this.getLane().getEndCoord());
			if (!Double.isFinite(this.distance_)
					|| Math.abs(this.distance_) > COINCIDENT_WAYPOINT_TOLERANCE_METERS
					|| !Double.isFinite(laneEndDistance)
					|| laneEndDistance > AUTHORITATIVE_LANE_ENDPOINT_TOLERANCE_METERS) {
				throw new IllegalArgumentException(
						"Off-lane vehicle is not at its retained lane endpoint: distance="
								+ this.distance_ + ", endpointErrorMeters=" + laneEndDistance);
			}
		}
		if (observedRoad == null || observedRoad.getID() != this.road.getID()) {
			throw new IllegalArgumentException("Observed road does not match the vehicle's current road");
		}
		if (this.road.getControlType() != Road.COSIM) {
			throw new IllegalArgumentException("Observed lane synchronization requires a COSIM road");
		}
		if (observedLane == null || observedLane.getRoad() != observedRoad) {
			throw new IllegalArgumentException("Observed lane does not belong to the current road");
		}
		if (authoritativePose == null || !Double.isFinite(authoritativePose.x)
				|| !Double.isFinite(authoritativePose.y)
				|| !Double.isFinite(authoritativePose.z)) {
			throw new IllegalArgumentException("Observed lane synchronization requires a finite pose");
		}
		if (!Double.isFinite(authoritativeBearing) || !Double.isFinite(authoritativeSpeed)) {
			throw new IllegalArgumentException(
					"Observed lane synchronization requires finite bearing and speed");
		}

		Lane previousLane = this.getLane();
		boolean laneChanged = observedLane != previousLane;
		if (reattachingFromJunction && laneChanged) {
			throw new IllegalArgumentException(
					"A lane-end handoff may only reattach to its retained source lane");
		}
		int previousLaneIndex = observedRoad.getLaneIndex(previousLane);
		int observedLaneIndex = observedRoad.getLaneIndex(observedLane);
		if (previousLaneIndex < 0 || observedLaneIndex < 0) {
			throw new IllegalArgumentException(
					"Current or observed lane is missing from the asserted road");
		}
		if (laneChanged && Math.abs(observedLaneIndex - previousLaneIndex) != 1) {
			throw new IllegalArgumentException(
					"Observed lane rebind must be adjacent on the same road: currentLaneIndex="
							+ previousLaneIndex + ", observedLaneIndex=" + observedLaneIndex);
		}

		LaneProjection projection = this.projectPoseToLane(authoritativePose, observedLane);
		double configuredLaneWidth = Math.max(0.0, GlobalVariables.LANE_WIDTH);
		// Near trimmed road ends Town06's topologically matching OpenDRIVE and
		// SUMO centerlines diverge by nearly one lane width. The external adapter
		// has already asserted the exact current mapped lane; retain the strict
		// same-road/adjacent-lane topology checks above and bound only geometry here.
		double lateralTolerance = Math.max(COINCIDENT_WAYPOINT_TOLERANCE_METERS,
				configuredLaneWidth + COSIM_LANE_OBSERVATION_MAP_SLACK_METERS);
		double lateralDistance = projection == null
				? Double.NaN : projection.lateralDistanceMeters;
		double upstreamOvershoot = projection == null
				? Double.NaN : projection.upstreamOvershootMeters;
		double downstreamOvershoot = projection == null
				? Double.NaN : projection.downstreamOvershootMeters;
		double downstreamDistance = projection == null
				? Double.NaN : projection.downstreamDistance;
		if (projection == null || !Double.isFinite(projection.lateralDistanceMeters)
				|| projection.lateralDistanceMeters > lateralTolerance
				|| !Double.isFinite(projection.upstreamOvershootMeters)
				|| projection.upstreamOvershootMeters
						> AUTHORITATIVE_LANE_ENDPOINT_TOLERANCE_METERS
				|| !Double.isFinite(projection.downstreamOvershootMeters)
				|| projection.downstreamOvershootMeters
						> COSIM_LANE_OBSERVATION_DOWNSTREAM_TOLERANCE_METERS
				|| !Double.isFinite(projection.downstreamDistance)) {
			throw new IllegalArgumentException(
					"Authoritative pose is not within the asserted current lane: road="
							+ observedRoad.getOrigID() + ", currentLaneIndex=" + previousLaneIndex
							+ ", observedLaneIndex=" + observedLaneIndex + ", laneChanged="
							+ laneChanged + ", pose=(" + authoritativePose.x + ","
							+ authoritativePose.y + "," + authoritativePose.z + ")"
							+ ", lateralDistanceMeters=" + lateralDistance
							+ ", lateralToleranceMeters=" + lateralTolerance
							+ ", configuredLaneWidthMeters=" + configuredLaneWidth
							+ ", mapSlackMeters=" + COSIM_LANE_OBSERVATION_MAP_SLACK_METERS
							+ ", upstreamOvershootMeters=" + upstreamOvershoot
							+ ", upstreamToleranceMeters="
							+ AUTHORITATIVE_LANE_ENDPOINT_TOLERANCE_METERS
							+ ", downstreamOvershootMeters=" + downstreamOvershoot
							+ ", downstreamToleranceMeters="
							+ COSIM_LANE_OBSERVATION_DOWNSTREAM_TOLERANCE_METERS
							+ ", downstreamDistanceMeters=" + downstreamDistance);
		}

		// Road.teleportVehicle rebuilds both lane-level and road-level ordering.
		// The road never changes here, so road counts and the route are preserved.
		double previousDistance = this.distance_;
		boolean previousOnLane = this.onLane;
		Coordinate previousPose = new Coordinate(this.currentCoord_);
		Coordinate previousEpochPose = new Coordinate(this.previousEpochCoord);
		double snapshotBearing = this.previousEpochBearing;
		double snapshotSlope = this.previousEpochSlope;
		double previousBearing = this.bearing_;
		double previousSpeed = this.currentSpeed_;
		Lane previousNextLane = this.getNextLane();
		boolean previousNextLaneFromRoute = this.nextLaneFromRoute_;
		double previousNextDistance = this.nextDistance_;
		int previousSegmentIndex = this.currentSegmentIdx_;
		double previousLaneSlope = this.currentLaneSlope_;
		ArrayList<Coordinate> previousCoordMap = new ArrayList<Coordinate>();
		for (Coordinate coordinate : this.coordMap) {
			previousCoordMap.add(new Coordinate(coordinate));
		}
		try {
			this.removeFromCurrentLane();
			observedRoad.teleportVehicle(this, observedLane, projection.downstreamDistance);
			this.setCurrentCoord(new Coordinate(authoritativePose));
			this.bearing_ = authoritativeBearing;
			this.currentSpeed_ = authoritativeSpeed;
			// Road.teleportVehicle snapshots the projected centerline pose. Replace
			// that snapshot only after restoring the externally authoritative pose.
			this.syncPreviousEpochCoord();
			// Only a real lane rebind can change the legal route-prepared target.
			// Same-lane pose updates must not mutate route state.
			if (laneChanged) this.assignNextLane();
			this.updateNativeConnectorMembership();
			return projection.downstreamDistance;
		} catch (RuntimeException ex) {
			// Every expected rejection occurs above. Still make an unexpected
			// insertion failure best-effort atomic before propagating it.
			try {
				if (this.getLane() != null) this.removeFromCurrentLane();
				double rollbackDistance = Math.max(0.0,
						Math.min(previousLane.getLength(), previousDistance));
				observedRoad.teleportVehicle(this, previousLane, rollbackDistance);
				this.setCurrentCoord(previousPose);
				this.previousEpochCoord = previousEpochPose;
				this.previousEpochBearing = snapshotBearing;
				this.previousEpochSlope = snapshotSlope;
				this.bearing_ = previousBearing;
				this.currentSpeed_ = previousSpeed;
				this.setNextLaneTarget(previousNextLane, previousNextLaneFromRoute);
				this.nextDistance_ = previousNextDistance;
				this.currentSegmentIdx_ = previousSegmentIndex;
				this.currentLaneSlope_ = previousLaneSlope;
				this.coordMap.clear();
				for (Coordinate coordinate : previousCoordMap) {
					this.coordMap.add(new Coordinate(coordinate));
				}
				this.onLane = previousOnLane;
			} catch (RuntimeException rollbackFailure) {
				ex.addSuppressed(rollbackFailure);
			}
			throw ex;
		}
	}

	private LaneProjection projectPoseToLane(Coordinate pose, Lane targetLane) {
		if (targetLane == null || pose == null) return null;
		ArrayList<Coordinate> coordinates = targetLane.getCoords();
		if (coordinates == null || coordinates.size() < 2) return null;

		// Select against the finite polyline first. Testing only perpendicular
		// projections leaves gaps around interior vertices: the nearest point can
		// be a shared endpoint while both adjacent raw parameters are out of range.
		double bestClampedDistanceMeters = Double.POSITIVE_INFINITY;
		double bestRawParam = Double.NaN;
		double bestClampedParam = Double.NaN;
		double bestSegmentDistance = Double.NaN;
		double bestAccumulatedDownstreamDistance = Double.NaN;
		double bestDx = Double.NaN;
		double bestDy = Double.NaN;
		Coordinate bestSegmentUpstream = null;
		int bestCoordinateIndex = -1;
		int firstUsableCoordinateIndex = -1;
		int lastUsableCoordinateIndex = -1;
		double accumulatedDownstreamDistance = 0.0;
		for (int i = coordinates.size() - 1; i > 0; i--) {
			Coordinate upstream = coordinates.get(i - 1);
			Coordinate downstream = coordinates.get(i);
			double dx = downstream.x - upstream.x;
			double dy = downstream.y - upstream.y;
			double squaredLength = dx * dx + dy * dy;
			double segmentDistance = ContextCreator.getCityContext().getDistance(upstream, downstream);
			if (!Double.isFinite(squaredLength) || squaredLength <= 0.0
					|| !Double.isFinite(segmentDistance) || segmentDistance <= 0.0) {
				continue;
			}

			if (lastUsableCoordinateIndex < 0) lastUsableCoordinateIndex = i;
			firstUsableCoordinateIndex = i;
			double rawParam = ((pose.x - upstream.x) * dx
					+ (pose.y - upstream.y) * dy) / squaredLength;
			if (!Double.isFinite(rawParam)) {
				accumulatedDownstreamDistance += segmentDistance;
				continue;
			}
			double clampedParam = Math.max(0.0, Math.min(1.0, rawParam));
			double nearestX = upstream.x + clampedParam * dx;
			double nearestY = upstream.y + clampedParam * dy;
			// Vehicle coordinates are stored in the lane geography CRS, which can
			// be geographic (degrees). Convert every candidate projection to meters
			// before ranking it or comparing it with meter-valued lane tolerances.
			// Use the authoritative pose elevation so this remains a horizontal
			// lateral distance, matching the terminal-extension calculation below.
			Coordinate clampedProjection = new Coordinate(nearestX, nearestY, pose.z);
			double clampedDistanceMeters = this.distance(pose, clampedProjection);
			if (Double.isFinite(clampedDistanceMeters)
					&& clampedDistanceMeters < bestClampedDistanceMeters) {
				bestClampedDistanceMeters = clampedDistanceMeters;
				bestRawParam = rawParam;
				bestClampedParam = clampedParam;
				bestSegmentDistance = segmentDistance;
				bestAccumulatedDownstreamDistance = accumulatedDownstreamDistance;
				bestDx = dx;
				bestDy = dy;
				bestSegmentUpstream = upstream;
				bestCoordinateIndex = i;
			}
			accumulatedDownstreamDistance += segmentDistance;
		}

		if (bestCoordinateIndex < 0 || bestSegmentUpstream == null
				|| firstUsableCoordinateIndex < 0 || lastUsableCoordinateIndex < 0) return null;

		double bestLateralDistance = bestClampedDistanceMeters;
		double bestUpstreamOvershoot = 0.0;
		double bestDownstreamOvershoot = 0.0;
		boolean beyondUpstream = bestCoordinateIndex == firstUsableCoordinateIndex
				&& bestRawParam < 0.0;
		boolean beyondDownstream = bestCoordinateIndex == lastUsableCoordinateIndex
				&& bestRawParam > 1.0;
		if (beyondUpstream || beyondDownstream) {
			// For true terminal extensions, keep lateral and longitudinal error
			// independent. Pending connector callers rely on this decomposition.
			Coordinate lineProjection = new Coordinate(
					bestSegmentUpstream.x + bestRawParam * bestDx,
					bestSegmentUpstream.y + bestRawParam * bestDy, pose.z);
			bestLateralDistance = this.distance(pose, lineProjection);
			if (beyondUpstream) {
				bestUpstreamOvershoot = -bestRawParam * bestSegmentDistance;
			} else {
				bestDownstreamOvershoot = (bestRawParam - 1.0) * bestSegmentDistance;
			}
		}
		double bestDownstreamDistance = bestAccumulatedDownstreamDistance
				+ (1.0 - bestClampedParam) * bestSegmentDistance;
		if (!Double.isFinite(bestLateralDistance)
				|| !Double.isFinite(bestDownstreamDistance)) return null;

		double laneLength = Math.max(0.0, targetLane.getLength());
		bestDownstreamDistance = targetLane.toLogicalDistance(bestDownstreamDistance);
		bestDownstreamDistance = Math.max(0.0, Math.min(laneLength, bestDownstreamDistance));
		return new LaneProjection(bestDownstreamDistance, bestLateralDistance,
				bestUpstreamOvershoot, bestDownstreamOvershoot);
	}

	private static final class LaneProjection {
		final double downstreamDistance;
		final double lateralDistanceMeters;
		final double upstreamOvershootMeters;
		final double downstreamOvershootMeters;

		LaneProjection(double downstreamDistance, double lateralDistanceMeters,
				double upstreamOvershootMeters, double downstreamOvershootMeters) {
			this.downstreamDistance = downstreamDistance;
			this.lateralDistanceMeters = lateralDistanceMeters;
			this.upstreamOvershootMeters = upstreamOvershootMeters;
			this.downstreamOvershootMeters = downstreamOvershootMeters;
		}
	}
	/**
	 * Check if the vehicle is close to a road, used when the vehicle attempts to depart from its closest road
	 * 
	 * @param road The closest road to the vehicle
	 * @return 0-not close enough to the road , 1-close enough to the road
	 */
	public boolean closeToRoad(Road road) {
		Coordinate currentCoord = this.getCurrentCoord();
		Coordinate nextCoord = road.getStartCoord();
		if (distance(currentCoord, nextCoord) < GlobalVariables.TRAVEL_PER_TURN) {
			return true;
		} else
			return false;
	}
	
	/**
	 * Max acceleration based on IDM model, adjusted for road grade.
	 * Uphill (positive slope) reduces available acceleration; downhill increases it.
	 * @return effective maximum acceleration in m/sÂ²
	 */
	public double maxAcceleration() {
		double gradeComponent = GRAVITY * currentLaneSlope_;
		double speedRatio = this.currentSpeed_ / this.desiredSpeed_;
		double speedRatioSquared = speedRatio * speedRatio;
		return maxAcceleration_ * (1 - speedRatioSquared * speedRatioSquared) - gradeComponent;
	}
	
	/**
	 * Effective normal (comfortable) deceleration adjusted for road grade.
	 * More negative uphill (gravity assists braking); less negative downhill (gravity opposes braking).
	 * @return effective normal deceleration in m/sÂ² (negative value)
	 */
	private double effectiveNormalDeceleration() {
		return normalDeceleration_ - GRAVITY * currentLaneSlope_;
	}
	
	/**
	 * Effective maximum (emergency) deceleration adjusted for road grade.
	 * More negative uphill; less negative downhill.
	 * @return effective maximum deceleration in m/sÂ² (negative value)
	 */
	private double effectiveMaxDeceleration() {
		return maxDeceleration_ - GRAVITY * currentLaneSlope_;
	}
	
	/**
	 * Register the vehicle to the target road
	 * @param road Target road
	 */
	public void appendToRoad(Road road) {
		attachToRoad(road);
		if (road instanceof ConnectorRoad) {
			// A normal physical-road crossing already carries nextRoad_ into the
			// connector. An explicitly queued connector departure has no route yet,
			// so initialize its connector-prefixed route after admission.
			if (this.nextRoad_ == null && this.destRoad_ != null) {
				this.rerouteAndSetNextRoad();
			}
			return;
		}
		
		// Set next road
		if ((this.nextRoad_!=null) && (this.nextRoad_.getID() == road.getID())) // Veh enter the next road in its planned route
		{
			this.setNextRoad();
		}
		else { // Veh enter the road not in its planned route
			if(this.destRoad_ != null)
				this.rerouteAndSetNextRoad();
		}
	}

	/**
	 * Register this vehicle on a road for trace replay or snapshot restoration
	 * without changing its route. A normal {@link #appendToRoad(Road)} may reroute
	 * or queue the vehicle before the replay position has been applied.
	 */
	public void appendToRoadForTeleport(Road road) {
		if (this.road != null) {
			throw new IllegalStateException("Vehicle must be detached before teleport road attachment");
		}
		attachToRoad(road);
	}

	private void attachToRoad(Road road) {
		this.requireNoPendingRecoveryForPositioning();
		if (road == null) {
			throw new IllegalArgumentException("Target road must not be null");
		}
		this.resetMissedLaneRecoveryEpisode();
		this.missedLaneRecoveryQuarantined = false;
		this.resetStuckStateForSegment();
		this.road = road;
		this.roadTraversalEpoch++;
		this.linkTravelTime = 0.0;
		updateLastDeparturableRoad(road);

		// Append first, then let advance/retreat place the vehicle by distance.
		Vehicle oldLast = road.lastVehicle();
		this.macroLeading_ = oldLast;
		this.macroTrailing_ = null;
		if (oldLast != null) {
			oldLast.macroTrailing_ = this;
		} else {
			road.firstVehicle(this);
		}
		road.lastVehicle(this);

		road.changeNumberOfVehicles(1);
		ContextCreator.getRoadContext().markRoadActive(road);
		this.onRoad = true;
	}
	
	/**
	 * Get front vehicle in the same road
	 */
	public Vehicle macroLeading() {
		return macroLeading_;
	}
	
	/**
	 * Set front vehicle in the same road
	 * @param v New front vehicle
	 */
	public void macroLeading(Vehicle v) {
		if(v == null) this.macroLeading_ = null;
		else this.macroLeading_ = v;
	}
	
	/**
	 * Get behind vehicle in the same road
	 */
	public Vehicle macroTrailing() {
		return macroTrailing_;
	}
	
	/**
	 * Set behind vehicle in the same road
	 * @param v New behind vehicle
	 */
	public void macroTrailing(Vehicle v) {
		if(v == null) this.macroTrailing_ = null;
		else this.macroTrailing_ = v;
	}
	
	/**
	 * Get front vehicle in the same lane
	 */
	public Vehicle leading() {
		return leading_;
	}
	
	/**
	 * Set front vehicle in the same lane
	 * @param v New front vehicle
	 */
	public void leading(Vehicle v) {
		if(v == null) this.leading_ = null;
		else if(v == this) {
			ContextCreator.logger.warn("Attempt to insert a vehicle itself as the leading with distance " + this.distance_);
			this.leading_ = null;
		}
		else if(v.getDistanceToNextJunction() > this.distance_) {
			ContextCreator.logger.warn("Attempt to insert a behind vehicle (id=" + v.getID() + " dist=" + v.getDistanceToNextJunction()
				+ " lane=" + (v.getLane() != null ? v.getLane().getID() : "null") + ") to the leading of vehicle (id=" + this.getID()
				+ " dist=" + this.distance_ + " lane=" + (this.getLane() != null ? this.getLane().getID() : "null") + ")",
				new Throwable("stack trace"));
			this.leading_ = v;
		}
		else this.leading_ = v;
	}
	
	/**
	 * Get behind vehicle in the same lane
	 */
	public Vehicle trailing() {
		return trailing_;
	}
	
	/**
	 * Set behind vehicle in the same lane
	 * @param v New behind vehicle
	 */
	public void trailing(Vehicle v) {
		if(v == null) this.trailing_ = null;
		else if(v == this) {
			ContextCreator.logger.warn("Attempt to insert a vehicle itself as the trailing with distance " + this.distance_);
			this.trailing_ = null;
		}
		else if(v.getDistanceToNextJunction() < this.distance_) {
			ContextCreator.logger.warn("Attempt to insert a front vehicle (id=" + v.getID() + " dist=" + v.getDistanceToNextJunction()
				+ " lane=" + (v.getLane() != null ? v.getLane().getID() : "null") + ") to the trailing of vehicle (id=" + this.getID()
				+ " dist=" + this.distance_ + " lane=" + (this.getLane() != null ? this.getLane().getID() : "null") + ")",
				new Throwable("stack trace"));
			this.trailing_ = v;
		}
		else this.trailing_ = v;
	}
	
	/**
	 * Get the departure time of the current trip (or the last trip when parking)
	 */
	public int getDepTime() {
		return this.deptime;
	}
	
	/**
	 * Get the finished time of the last trip
	 */
	public int getEndTime() {
		return this.endTime;
	}
	
	public Road getRoad() {
		return road;
	}
	
	/**
	 * Logical meters from the front bumper to the downstream end of the native lane.
	 */
	public double getDistanceToNextJunction() {
		return distance_;
	}

	/** Logical meters from the vehicle center to the downstream end of the lane. */
	public double getCenterDistanceToNextJunction() {
		return getDistanceToNextJunction() + 0.5 * length();
	}

	/** May exceed the lane length while the rear is still on the previous segment. */
	public double getRearDistanceToNextJunction() {
		return getDistanceToNextJunction() + length();
	}
	
	/**
	 * Get distance fraction to go in the current link
	 */
	public double distFraction() {
		if (distance_ > 0 && this.getLane() != null)
			return distance_ /  this.getLane().getLength();
		else
			return 0;
	}
	
	/**
	 * Get the length of the vehicle
	 */
	public double length() {
		return length;
	}

	private static Lane resolveLane(LaneRef reference) {
		return reference == null ? null : reference.get();
	}

	public Lane getLane() {
		return resolveLane(this.lane);
	}

	public int getID() {
		return this.ID;
	}
	
	/**
	 * Set vehicle ID
	 * @param id
	 */
	public void setID(int id) {
		this.ID = id;
	}
	
	/**
	 * Get origin zone ID
	 */
	public int getOriginID() {
		return this.originID;
	}
	
	/**
	 * Get destination zone ID
	 */
	public int getDestID() {
		return this.destinationID;
	}
	
	/**
	 * Get the current trip plans of the vehicle
	 */
	public ArrayList<Plan> getPlan() {
		return this.activityPlan;
	}
	
	/**
	 * Remove a specific plan in the current trip plans
	 */
	public void removePlan(Plan p) {
		this.activityPlan.remove(p);
	}
	
	/**
	 * Add a new plan to the end of the plan list
	 * @param dest_id Destination zone ID
	 * @param  road_id Destination road ID
	 * @param d Departure time
	 */
	public void addPlan(int dest_id, int road_id, double d) {
		Plan p = new Plan(dest_id, road_id, d);
		this.activityPlan.add(p);
	}
	
	
	/**
	 * Add multiple plans to the end of the plan list
	 * @param activityPlan to-add plans
	 */
	public void addPlan(List<Plan> activityPlan) {
		this.activityPlan.addAll(activityPlan);
	}
	
	/**
	 * Get origin location
	 */
	public Coordinate getOriginCoord() {
		Coordinate coord = new Coordinate();
		coord.x = this.originCoord_.x;
		coord.y = this.originCoord_.y;
		coord.z = this.originCoord_.z;
		return coord;
	}
	
	/**
	 * Get destination location
	 */
	public Coordinate getDestCoord() {
		if(destRoad_ != null)
			return this.destRoad_.getEndCoord();
		return this.getCurrentCoord();
	}
	
	/**
	 * Get origin road
	 */
	public int getOriginRoad() {
		if (this.originRoad_ == null) return -1;
		return this.originRoad_.getID();
	}

	/**
	 * Get the last road visited by this vehicle that can be used as a route origin.
	 */
	public int getLastDeparturableRoad() {
		if (this.lastDeparturableRoad_ == null) return -1;
		return this.lastDeparturableRoad_.getID();
	}
	
	/**
	 * Get destination road
	 */
	public int getDestRoad() {
		if (this.destRoad_ == null) return -1;
		return this.destRoad_.getID();
	}
	
	/** Copy of the front bumper midpoint when driving, or the off-road location. */
	public synchronized Coordinate getCurrentCoord() {
		return new Coordinate(this.currentCoord_);
	}

	/** Explicit front bumper reference for consumers of a vehicle pose. */
	public Coordinate getFrontCoord() {
		return getCurrentCoord();
	}

	/** Center of the rigid vehicle body along its current heading and grade. */
	public synchronized Coordinate getCenterCoord() {
		return coordinateBehindFront(0.5 * length());
	}

	/** Rear bumper midpoint, including when the body spans two segments. */
	public synchronized Coordinate getRearCoord() {
		return coordinateBehindFront(length());
	}

	private Coordinate coordinateBehindFront(double meters) {
		return offsetAlongBody(this.currentCoord_, this.bearing_, this.currentLaneSlope_, -meters);
	}

	public synchronized Coordinate previousCoordBehindFront(double meters) {
		return offsetAlongBody(previousEpochCoord, previousEpochBearing, previousEpochSlope, -meters);
	}

	public double getBodySlope() {
		return this.currentLaneSlope_;
	}

	/** Positive distances point forward. Offsets are metres in 3D, never degrees. */
	public static Coordinate offsetAlongBody(Coordinate origin, double bearing, double slope, double meters) {
		if (meters == 0.0) return new Coordinate(origin);
		if (!Double.isFinite(slope)) slope = 0.0;
		double horizontal = meters / Math.hypot(1.0, slope);
		Coordinate point = ContextCreator.getCityContext().offsetCoordinate(
				origin, bearing + (meters < 0 ? 180.0 : 0.0), Math.abs(horizontal));
		point.z += horizontal * slope;
		return point;
	}
	
	/**
	 * Copy of the same front bumper reference in the original coordinate system.
	 */
	public synchronized Coordinate getCurrentCoord(MathTransform transform) {
		Coordinate coord = getCurrentCoord();
		try {
			JTS.transform(coord, coord, transform.inverse());
		} catch (TransformException e) {
			e.printStackTrace();
		}
		return coord;
	}
	
	/**
	 * Set the front bumper midpoint when driving, or the off-road location.
	 * @param coord New location
	 */
	public synchronized void setCurrentCoord(Coordinate coord) {
		if (this.hasPendingRecovery()) {
			coord = this.recoveryRoad_.getStartCoord();
		}
		if (coord == null) {
			ContextCreator.logger.error("New coord is null!");
		} else {
			this.setCurrentCoordInternal(coord);
		}
	}
	
	private void setCurrentCoordInternal(Coordinate coord) {
		this.setCurrentCoordInternal(coord.x, coord.y, coord.z);
	}

	private void setCurrentCoordInternal(double x, double y, double z) {
		this.currentCoord_.x = x;
		this.currentCoord_.y = y;
		this.currentCoord_.z = z;
		this.refreshConnectorPoseState();
	}

	/**
	 * Set the vehicle location using coordinates from the original coordinate system
	 * @param coord New location
	 */
	public synchronized void setCurrentCoord(Coordinate coord, MathTransform transform) {
		try {
			JTS.transform(coord, coord, transform);
		} catch (TransformException e) {
			e.printStackTrace();
		}
		this.setCurrentCoord(coord);
	}

	private void refreshConnectorPoseState() {
		ConnectorRoad connector = this.currentConnector;
		if (connector != null && ContextCreator.getRoadContext() != null) {
			ContextCreator.getRoadContext().updateConnectorVehicleState(connector, this);
		}
	}
	
	/**
	 * Check whether the vehicle is almost arrived 
	 */
	public int nearlyArrived() { // If nearly arrived then return 1 else 0
		if (this.nextRoad_ == null && (this.destRoad_ == null || this.road == null
				|| this.road.getID() == this.destRoad_.getID())) {
			return 1;
		} else {
			return 0;
		}
	}

	/**
	 * Vehicles controlled by external APIs may intentionally stay visible on the
	 * last road after completing a dispatch or repositioning leg. They should not
	 * keep cycling through the intersection transfer queue or consuming traction
	 * energy until a new command assigns an active trip.
	 */
	public boolean isDormantOnRoad() {
		if (!this.onRoad) return false;
		if (this.missedLaneRecoveryQuarantined) return true;
		if (this.vehicleState != Vehicle.NONE_OF_THE_ABOVE && this.vehicleState != Vehicle.PARKING) return false;
		if (this.nextRoad_ != null) return false;
		return true;
	}

	protected void pauseOnRoadWithoutMovement() {
		this.pauseDeparturableExcursion();
		this.clearShadowImpact();
		this.currentSpeed_ = 0.0;
		this.accRate_ = 0.0;
		this.accDecided_ = false;
		this.hasAccelerationPlan_ = false;
		this.nextRoad_ = null;
		this.setNextLaneTarget(null);
		this.roadPath = null;
		this.movingFlag = false;
		this.resetStuckStateForSegment();
		this.resetLaneChangeRuntimeState();
	}
	
	/**
	 *  Call when arriving the destination
	 */
	public void reachDest() {
		this.reachDestButNotLeave();
		if(this.getState() == Vehicle.PRIVATE_TRIP) {
			ContextCreator.getZoneContext().get(this.getDestID()).arrivedPrivateGVTrip += 1;
		}
		if(this.activityPlan.size() >= 2) {
	    	this.vehicleState = Vehicle.PRIVATE_TRIP;
	    	this.setNextPlan();
	    	this.departure();
	    }
		else {
			this.vehicleState = Vehicle.NONE_OF_THE_ABOVE;
			this.leaveNetwork();
		}
	}
	
	/**
	 *  Call when arriving the destination but not leave the network
	 */
	public void reachDestButNotLeave() {
		this.attackVehicle = false;
		this.onLane = false; // Trigger change road if next trip is scheduled
		// Reach destination
		this.isReachDest = true;
		this.accummulatedDistance_ = 0;
		// Vehicle arrive
		this.endTime = ContextCreator.getCurrentTick();
		this.originCoord_ = this.getCurrentCoord();
	}
	
	/**
	 *  Call when leave the network (entered to parking space)
	 */
	public void leaveNetwork() {
		this.clearShadowImpact();
		this.removeFromCurrentLane();
		this.removeFromCurrentRoad();
		this.pauseDeparturableExcursion();
		this.resetStuckStateForSegment();
		this.onLane = false;
		this.onRoad = false;
		this.isReachDest = false; // Reset so a recycled vehicle enters roads normally
		this.endTime = 0;
		this.atOrigin = true;
		this.accRate_ = 0;
		this.setNextLaneTarget(null);
		this.nosingFlag = false;
		this.yieldingFlag = false;
		this.clearLaneChangeManeuverFields();
		this.resetLaneChangeRuntimeState();
		this.macroLeading_ = null;
		this.macroTrailing_ = null;
		this.leading_ = null;
		this.trailing_ = null;
		this.nextRoad_ = null;
		this.originCoord_ = null;
		this.originRoad_ = null;
		this.destRoad_ = null;
		// Update the vehicle into the queue of the corresponding link
		this.accummulatedDistance_ = 0;
		this.roadPath = null;
		// For adaptive network partitioning
		this.Nshadow = 0;
		this.futureRoutingRoad = new ArrayList<Road>();
	}

	public boolean getParked(Road road) {
		if (road == null || !road.tryAddParkedVehicle()) {
			return false;
		}
		int zoneID = road.getNeighboringZone(true);
		if (ContextCreator.getZoneContext().get(zoneID) == null) {
			zoneID = road.getNeighboringZone(false);
		}
		this.onParkedOnRoad(road, zoneID);
		this.currentParkingRoad = road.getID();
		this.leaveNetwork();
		this.setState(Vehicle.PARKING);
		return true;
	}

	protected void onParkedOnRoad(Road road, int zoneID) {
	}

	public boolean releaseRoadParkingSpot() {
		if (this.currentParkingRoad < 0) {
			return false;
		}
		Road parkedRoad = ContextCreator.getRoadContext().get(this.currentParkingRoad);
		if (parkedRoad != null) {
			parkedRoad.removeOneParkedVehicle();
		}
		this.currentParkingRoad = -1;
		return true;
	}

	public int getCurrentParkingRoad() {
		return this.currentParkingRoad;
	}

	public void setCurrentParkingRoad(int currentParkingRoad) {
		this.currentParkingRoad = currentParkingRoad;
	}

	public double currentSpeed() {
		return currentSpeed_;
	}

	public double getDesiredSpeed() {
		return this.desiredSpeed_;
	}

	public void setDesiredSpeed(double desiredSpeed) {
		if (!Double.isFinite(desiredSpeed) || desiredSpeed < 0.0) {
			throw new IllegalArgumentException("Desired speed must be finite and non-negative");
		}
		this.desiredSpeed_ = desiredSpeed;
	}

	/**
	 * Initialize desired speed when loading a legacy snapshot that predates the
	 * persisted field. This does not consume the car-following random stream.
	 */
	public void initializeDesiredSpeedAfterLegacyRestore() {
		double fallback = Math.max(0.0, this.currentSpeed_);
		Road speedRoad = this.getLane() != null ? this.getLane().getRoad() : this.road;
		if (speedRoad != null && Double.isFinite(speedRoad.getSpeedLimit())
				&& speedRoad.getSpeedLimit() > 0.0) {
			fallback = Math.max(fallback, speedRoad.getSpeedLimit());
		}
		this.desiredSpeed_ = fallback;
	}
	
	/**
	 * Remove vehicle from a lane
	 */
	public void removeFromCurrentLane() {
		if (this.isLaneChanging()) this.cancelLaneChangeManeuver();
		if (this.currentConnector != null
				&& !this.preserveConnectorMembershipOnLaneDetach) {
			this.clearNativeConnectorMembership();
		}
		if (this.getLane() != null) {
			Vehicle curLeading = this.leading();
			Vehicle curTrailing = this.trailing();
			if (curTrailing != null) {
				if (curLeading != null) {
					curLeading.trailing(curTrailing);
					curTrailing.leading(curLeading);
				} else {
					curTrailing.leading(null);
					this.getLane().firstVehicle(curTrailing);
				}
			} else if (curLeading != null) {
				curLeading.trailing(null);
				this.getLane().lastVehicle(curLeading);
			} else {
				this.getLane().firstVehicle(null);
				this.getLane().lastVehicle(null);
			}
			this.leading(null);
			this.trailing(null);
			this.getLane().removeOneVehicle();
			this.lane = null;
		}
	}
	
	/**
	 *  Remove a vehicle from the macro vehicle list in the current road segment.
	 */
	public void removeFromCurrentRoad() {
		if (this.road != null) {
			if (this.road == this.lastDeparturableRoad_ && !this.hasPendingRecovery()) {
				this.lastDeparturableRoadExitTick = ContextCreator.getCurrentTick();
				this.departurableExcursionTicks = 0;
				this.departurableExcursionStartTick = this.lastDeparturableRoadExitTick;
			}
			// Current road of this vehicle
			Road pr = this.getRoad();
			pr.changeNumberOfVehicles(-1);
			// If this is not the first vehicle on the road
			if (this.macroLeading_ != null) {
				this.macroLeading_.macroTrailing_ = this.macroTrailing_;
			} else { // this is the first vehicle on the road
				pr.firstVehicle(this.macroTrailing_);
			}
			if (macroTrailing_ != null) {
				macroTrailing_.macroLeading_ = macroLeading_;
			} else {
				pr.lastVehicle(macroLeading_);
			}
			this.road = null;
			ContextCreator.getRoadContext().markRoadActive(pr);
		}
	}

	/**
	 * Reorder this vehicle forward in the lane-level linked list when its
	 * distance has become smaller than its leading vehicle's distance.
	 * Mirrors advanceInMacroList but operates on leading_/trailing_ pointers.
	 */
	public void advanceInLaneList() {
		if (leading_ == null || this.distance_ >= leading_.distance_) {
			return;
		}
		Vehicle front = leading_;
		while (front != null && this.distance_ < front.distance_) {
			front = front.leading_;
		}
		Lane pl = this.getLane();
		this.leading_.trailing_ = this.trailing_;
		if (this.trailing_ != null) {
			this.trailing_.leading_ = this.leading_;
		} else {
			pl.lastVehicle(this.leading_);
		}
		this.leading_ = front;
		if (this.leading_ != null) {
			this.trailing_ = this.leading_.trailing_;
			this.leading_.trailing_ = this;
		} else {
			this.trailing_ = pl.firstVehicle();
			pl.firstVehicle(this);
		}
		if (this.trailing_ != null) {
			this.trailing_.leading_ = this;
		} else {
			pl.lastVehicle(this);
		}
	}

	/** Move a vehicle backward after its distance increases during restoration. */
	public void retreatInLaneList() {
		if (trailing_ == null || this.distance_ <= trailing_.distance_) return;
		Vehicle behind = trailing_;
		while (behind != null && this.distance_ > behind.distance_) {
			behind = behind.trailing_;
		}
		Lane pl = this.getLane();
		this.trailing_.leading_ = this.leading_;
		if (this.leading_ != null) {
			this.leading_.trailing_ = this.trailing_;
		} else {
			pl.firstVehicle(this.trailing_);
		}
		this.trailing_ = behind;
		if (this.trailing_ != null) {
			this.leading_ = this.trailing_.leading_;
			this.trailing_.leading_ = this;
		} else {
			this.leading_ = pl.lastVehicle();
			pl.lastVehicle(this);
		}
		if (this.leading_ != null) {
			this.leading_.trailing_ = this;
		} else {
			pl.firstVehicle(this);
		}
	}

	/**
	 * Advance a vehicle to the position in macro vehicle list that corresponding to
	 * its current distance. This function is invoked whenever a vehicle is moved
	 * (including moved into a downstream segment), so that the vehicles in macro
	 * vehicle list is always sorted by their position. 
	 */
	public void advanceInMacroList() {
		// (0) Check if vehicle should be advanced in the list
		if (macroLeading_ == null || this.distance_ >= macroLeading_.distance_) {
			// No macroLeading or the distance to downstream node is greater
			// than marcroLeading. No need to advance this vehicle in list
			return;
		}
		// (1) Find vehicle's position in the list
		// Now this vehicle has a macroLeading that has the higher distance to
		// downstream node which should not be the vehicle marcroLeading anymore.
		// Need to find new marcroLeading.
		Vehicle front = macroLeading_;
		while (front != null && this.distance_ < front.distance_) {
			front = front.macroLeading_;
		}
		// (2) Take this vehicle out from the list
		// this macroLeading now will be assigned to be macroLeading of this
		// vehicle marcroTrailing
		Road pr = this.road;
		this.macroLeading_.macroTrailing_ = this.macroTrailing_;
		if (this.macroTrailing_ != null) {
			macroTrailing_.macroLeading_ = this.macroLeading_;
		} else {
			pr.lastVehicle(this.macroLeading_);
		}
		// (3) Insert this vehicle after the front
		// (3.1) Point to the front
		this.macroLeading_ = front;
		if (this.macroLeading_ != null) {
			this.macroTrailing_ = this.macroLeading_.macroTrailing_;
			this.macroLeading_.macroTrailing_ = this;
		} else {
			this.macroTrailing_ = pr.firstVehicle();
			pr.firstVehicle(this);
		}
		// (3.2) Point to the trailing vehicle
		if (this.macroTrailing_ != null) {
			this.macroTrailing_.macroLeading_ = this;
		} else {
			pr.lastVehicle(this);
		}
	}

	/**
	 * Mirror of advanceInMacroList: handles the case where this vehicle's distance
	 * increased (e.g., after a lane change to a longer lane), so it needs to move
	 * backward (toward lastVehicle) in the macro list.
	 */
	public void retreatInMacroList() {
		if (macroTrailing_ == null || this.distance_ <= macroTrailing_.distance_) {
			return;
		}
		Vehicle behind = macroTrailing_;
		while (behind != null && this.distance_ > behind.distance_) {
			behind = behind.macroTrailing_;
		}
		Road pr = this.road;
		this.macroTrailing_.macroLeading_ = this.macroLeading_;
		if (this.macroLeading_ != null) {
			macroLeading_.macroTrailing_ = this.macroTrailing_;
		} else {
			pr.firstVehicle(this.macroTrailing_);
		}
		this.macroTrailing_ = behind;
		if (this.macroTrailing_ != null) {
			this.macroLeading_ = this.macroTrailing_.macroLeading_;
			this.macroTrailing_.macroLeading_ = this;
		} else {
			this.macroLeading_ = pr.lastVehicle();
			pr.lastVehicle(this);
		}
		if (this.macroLeading_ != null) {
			this.macroLeading_.macroTrailing_ = this;
		} else {
			pr.firstVehicle(this);
		}
	}

	/**
	 * This function will check if the current lane
	 * connect to a lane in the next road if yes then it gives the checkLaneFlag
	 * true value if not then the checkLaneFlag has false value the function will be
	 * called after the vehicle updates its route i.e. the routeUpdateFlag has true
	 * value
	 */
	public boolean isInCorrectLane() {
		if (nextRoad_ == null || this.getNextLane() == null || this.getLane() == null) {
			return true;
		}
		return this.getNextLane().getRoad() == this.nextRoad_
				&& this.isDirectLaneTransition(this.getLane(), this.getNextLane());
	}

	/**
	 * Find if the potential next road and current lane are connected
	 * @param nextRoad
	 * @return Boolean connected
	 */
	public boolean checkNextLaneConnected(Road nextRoad) {
		boolean connected = false;
		Lane curLane = this.getLane();

		if (nextRoad != null && curLane != null) {
			for (int dl : curLane.getDownStreamLanes()) {
				Lane downStreamLane = ContextCreator.getLaneContext().get(dl);
				if (downStreamLane != null && downStreamLane.getRoad() == nextRoad) {
					// if this lane already connects to downstream road then
					// assign to the connected lane
					connected = true;
					break;
				}
			}
		}

		return connected;
	}

	/**
	 * Prefer an entry lane which is already aligned with the road after
	 * {@code nextRoad_}. This is only a preference among topologically legal
	 * candidates; it never creates a lane connection or bypasses lane changing.
	 */
	private Lane selectRoutePreparedNextLane(List<Lane> candidates) {
		if (candidates == null || candidates.isEmpty()) {
			return null;
		}
		Lane bestCandidate = null;
		boolean bestCanReachFollowingRoad = false;
		long bestTotalLaneChanges = Long.MAX_VALUE;
		int bestFollowingRoadLaneChanges = Integer.MAX_VALUE;
		int bestCurrentRoadLaneChanges = Integer.MAX_VALUE;
		int bestLaneIndex = Integer.MAX_VALUE;
		Road followingRoad = this.plannedRoadAfterNextRoad();
		for (Lane candidate : candidates) {
			if (candidate == null || candidate.getRoad() != this.nextRoad_
					|| !candidate.isAccessAllowed(getAccessCategory())) {
				continue;
			}
			int currentRoadLaneChanges = this.laneChangesNeededOnCurrentRoad(candidate);
			if (currentRoadLaneChanges == Integer.MAX_VALUE) {
				continue;
			}
			int followingRoadLaneChanges = this.laneChangesNeededForFollowingRoad(candidate, followingRoad);
			boolean canReachFollowingRoad = followingRoad == null
					|| followingRoadLaneChanges != Integer.MAX_VALUE;
			int effectiveFollowingChanges = followingRoad == null ? 0 : followingRoadLaneChanges;
			long totalLaneChanges = canReachFollowingRoad
					? (long) currentRoadLaneChanges + effectiveFollowingChanges
					: Long.MAX_VALUE;
			int laneIndex = this.nextRoad_.getLaneIndex(candidate);
			if (laneIndex < 0) {
				laneIndex = Integer.MAX_VALUE;
			}

			boolean better;
			if (bestCandidate == null) {
				better = true;
			} else if (canReachFollowingRoad != bestCanReachFollowingRoad) {
				better = canReachFollowingRoad;
			} else if (totalLaneChanges != bestTotalLaneChanges) {
				better = totalLaneChanges < bestTotalLaneChanges;
			} else if (effectiveFollowingChanges != bestFollowingRoadLaneChanges) {
				// On equal total cost, make the lane change earlier on the current road.
				better = effectiveFollowingChanges < bestFollowingRoadLaneChanges;
			} else if (currentRoadLaneChanges != bestCurrentRoadLaneChanges) {
				better = currentRoadLaneChanges < bestCurrentRoadLaneChanges;
			} else if (laneIndex != bestLaneIndex) {
				better = laneIndex < bestLaneIndex;
			} else {
				better = candidate.getID() < bestCandidate.getID();
			}
			if (better) {
				bestCandidate = candidate;
				bestCanReachFollowingRoad = canReachFollowingRoad;
				bestTotalLaneChanges = totalLaneChanges;
				bestFollowingRoadLaneChanges = effectiveFollowingChanges;
				bestCurrentRoadLaneChanges = currentRoadLaneChanges;
				bestLaneIndex = laneIndex;
			}
		}
		return bestCandidate;
	}

	private int laneChangesNeededOnCurrentRoad(Lane nextRoadLane) {
		Lane sourceLane = this.getLane();
		if (sourceLane == null || this.road == null || nextRoadLane == null) {
			return Integer.MAX_VALUE;
		}
		int sourceIndex = this.road.getLaneIndex(sourceLane);
		if (sourceIndex < 0) {
			return Integer.MAX_VALUE;
		}
		int bestLaneChanges = Integer.MAX_VALUE;
		for (Lane feederLane : this.road.getLanes()) {
			if (!this.isDirectLaneTransition(feederLane, nextRoadLane)) {
				continue;
			}
			int feederIndex = this.road.getLaneIndex(feederLane);
			if (feederIndex >= 0) {
				bestLaneChanges = Math.min(bestLaneChanges, Math.abs(sourceIndex - feederIndex));
			}
		}
		return bestLaneChanges;
	}

	private Road plannedRoadAfterNextRoad() {
		if (this.roadPath == null || this.roadPath.size() < 3 || this.nextRoad_ == null
				|| this.roadPath.get(1) == null
				|| this.roadPath.get(1).getID() != this.nextRoad_.getID()) {
			return null;
		}
		return this.roadPath.get(2);
	}

	private int laneChangesNeededForFollowingRoad(Lane entryLane, Road followingRoad) {
		if (entryLane == null || followingRoad == null || this.nextRoad_ == null) {
			return Integer.MAX_VALUE;
		}
		int entryIndex = this.nextRoad_.getLaneIndex(entryLane);
		if (entryIndex < 0) {
			return Integer.MAX_VALUE;
		}
		int bestLaneChanges = Integer.MAX_VALUE;
		for (Lane exitLane : this.nextRoad_.getLanes()) {
			if (!this.laneConnectsToRoad(exitLane, followingRoad)) {
				continue;
			}
			int exitIndex = this.nextRoad_.getLaneIndex(exitLane);
			if (exitIndex >= 0) {
				bestLaneChanges = Math.min(bestLaneChanges, Math.abs(entryIndex - exitIndex));
			}
		}
		return bestLaneChanges;
	}

	private boolean laneConnectsToRoad(Lane sourceLane, Road targetRoad) {
		if (sourceLane == null || targetRoad == null) {
			return false;
		}
		for (Lane targetLane : targetRoad.getLanes()) {
			if (sourceLane.getDownStreamLanes().contains(targetLane.getID())) {
				return true;
			}
		}
		return false;
	}
	
	/**
	 * Assign the next lane to the vehicle
	 */
	public void assignNextLane() {
		Lane curLane = this.getLane();
		if (this.nextRoad_ == null) {
			this.setNextLaneTarget(null);
			return;
		} else {
			if (curLane == null) {
				// A downstream lane cannot be selected safely until the vehicle's
				// actual source lane is known. Normal admission and trace teleport
				// both install that lane before preparing the route.
				this.setNextLaneTarget(null);
				return;
			}
			else {
				// Also consider targets reachable from another lane on this road. If one
				// is better aligned with the road after nextRoad_, choose it as the
				// mandatory-LC objective now instead of waiting for the shorter road.
				ArrayList<Lane> mandatoryLaneChangeTargets = new ArrayList<Lane>();
				for (Lane candidate : this.nextRoad_.getLanes()) {
					if (this.currentRoadHasLaneConnectingTo(candidate)) {
						mandatoryLaneChangeTargets.add(candidate);
					}
				}
				Lane routePreparedLane = this.selectRoutePreparedNextLane(mandatoryLaneChangeTargets);
				if (routePreparedLane != null) {
					this.setNextLaneTarget(routePreparedLane, true);
					return;
				}
				// A temporary closure is not a broken physical connection or a recovery event.
				if (!mandatoryLaneChangeTargets.isEmpty()) {
					this.setNextLaneTarget(mandatoryLaneChangeTargets.get(0), true);
					return;
				}
				
				if (this.patchDisconnectedNextRoad()) {
					return;
				}
				if (this.nextRoad_ == null) {
					return;
				}
				if (!isDeparturableRoad(this.road)) {
					if (requeueFromDeparturableRoadForReroute("assignNextLane")) {
						return;
					}
				}
				this.setNextLaneTarget(null);
				return;
			}
		}
	}

	private boolean isDirectLaneTransition(Lane sourceLane, Lane targetLane) {
		return sourceLane != null && targetLane != null && targetLane.getRoad() != null
				&& sourceLane.getDownStreamLanes().contains(targetLane.getID());
	}

	/**
	 * Repair a missed mandatory lane change without moving the vehicle. The actual
	 * lane's declared successors are the only admissible targets. When possible a
	 * stale target-lane choice is corrected on the existing route immediately;
	 * otherwise a legal missed turn is installed only after lane changing has no
	 * remaining useful opportunity.
	 */
	public synchronized boolean performDeferredRoadRecovery(
			Map<Long, List<Road>> recoveryPathCache) {
		this.deferredRoadRecoveryQueued = false;
		boolean roadPatienceRequested = this.deferredRoadPatienceRecoveryRequested;
		boolean missedLaneRequested = this.deferredMissedLaneRecoveryRequested;
		this.deferredRoadPatienceRecoveryRequested = false;
		this.deferredMissedLaneRecoveryRequested = false;
		if (accessBlocksRecovery()) {
			this.waitingForLaneAccess = true;
			if (this.accessRouteEpoch != mets_r.facility.LaneAccessControl.getEpoch()) rerouteForLaneAccess();
			return false;
		}

		boolean recovered = false;
		boolean roadPatienceAttempted = false;
		if (roadPatienceRequested
				&& this.isRoadTraversalPatienceDepletedAtLaneFront()
				&& this.destRoad_ != null
				&& !this.roadPatienceRecoveryResolved) {
			roadPatienceAttempted = true;
			this.roadPatienceLastRecoveryTick = ContextCreator.getCurrentTick();
			recovered = this.installBestReroutedSuccessor(this.legalSuccessorLanes(),
					this.nextRoad_, true, 1.2 * this.length(), recoveryPathCache);
			if (recovered) {
				this.roadPatienceRecoveryResolved = true;
				this.latchRoadTraversalRecovery();
			}
		}
		if (missedLaneRequested && !recovered) {
			recovered = this.performMissedLaneTransitionRecovery(recoveryPathCache);
		}
		if (roadPatienceAttempted && !recovered
				&& this.isRoadTraversalPatienceDepletedAtLaneFront()
				&& this.isRoadPatienceLivenessFallbackEligible()) {
			// The ordinary patience reroute can fail even on a normal departurable
			// road. Reuse the bounded fallback so such a vehicle cannot remain the
			// permanent downstream blocker for otherwise healthy upstream lanes.
			this.handleMissedLaneRecoveryLivenessFallback();
		}
		return recovered;
	}

	private boolean performMissedLaneTransitionRecovery(
			Map<Long, List<Road>> recoveryPathCache) {
		if (this.road == null || this.getLane() == null
				|| this.getLane().getRoad() != this.road
				|| this.road.getControlType() == Road.COSIM) {
			return false;
		}
		if (this.getNextLane() != null && this.getNextLane().getRoad() == this.nextRoad_
				&& this.isDirectLaneTransition(this.getLane(), this.getNextLane())) {
			return false;
		}

		Road plannedRoad = this.plannedNextRoadForRecovery();
		this.refreshMissedLaneRecoveryEpisode();
		ArrayList<Lane> successors = this.legalSuccessorLanes();
		Lane plannedSuccessor = null;
		for (Lane successor : successors) {
			if (successor.getRoad() != plannedRoad) {
				continue;
			}
			if (this.pathStartsWithCurrentAnd(plannedRoad)) {
				this.nextRoad_ = plannedRoad;
				this.setNextLaneTarget(successor);
				this.latchRoadTraversalRecovery();
				return true;
			}
			if (plannedSuccessor == null) plannedSuccessor = successor;
		}

		double laneLength = this.getLane().getLength();
		double laneChangeThreshold = this.mandatoryLaneChangePreparationDistance();
		boolean noRemainingLaneChangeOpportunity = !Double.isFinite(laneLength)
				|| !Double.isFinite(laneChangeThreshold)
				|| laneLength <= laneChangeThreshold
				|| this.distance_ <= laneChangeThreshold
				|| this.road.getNumberOfLanes() <= 1
				|| this.getNextLane() == null
				|| this.getNextLane().getRoad() != this.nextRoad_
				|| !this.currentRoadHasLaneConnectingTo(this.getNextLane());
		boolean finalAttempt = this.isRoadTraversalPatienceDepletedAtLaneFront();
		if (!noRemainingLaneChangeOpportunity && !finalAttempt) {
			return false;
		}

		if (finalAttempt) {
			if (this.missedLaneRecoveryFinalAttempted) {
				return false;
			}
			this.missedLaneRecoveryFinalAttempted = true;
			this.missedLaneRecoveryInitialAttempted = true;
		} else {
			if (this.missedLaneRecoveryInitialAttempted) {
				return false;
			}
			this.missedLaneRecoveryInitialAttempted = true;
		}
		
		if (plannedSuccessor != null
				&& this.installLegalSuccessorRoute(plannedSuccessor, recoveryPathCache)) {
			this.latchRoadTraversalRecovery();
			return true;
		}
		if (this.installBestReroutedSuccessor(successors, plannedRoad, false, 0.0,
				recoveryPathCache)) {
			this.latchRoadTraversalRecovery();
			return true;
		}
		if (finalAttempt && this.isRoadPatienceLivenessFallbackEligible()) {
			this.handleMissedLaneRecoveryLivenessFallback();
		}
		return false;
	}

	private void refreshMissedLaneRecoveryEpisode() {
		int sourceRoadID = this.road == null ? -1 : this.road.getID();
		if (this.missedLaneRecoveryRoadID != sourceRoadID) {
			this.resetMissedLaneRecoveryEpisode();
			this.missedLaneRecoveryRoadID = sourceRoadID;
		}
	}

	private void resetMissedLaneRecoveryEpisode() {
		this.missedLaneRecoveryRoadID = -1;
		this.missedLaneRecoverySelectedLane = null;
		this.missedLaneRecoverySelectedPath = null;
		this.missedLaneRecoveryInitialAttempted = false;
		this.missedLaneRecoveryFinalAttempted = false;
		this.missedLaneRecoveryFallbackHandled = false;
	}

	private void resetMissedLaneRecoveryState() {
		this.resetMissedLaneRecoveryEpisode();
		this.missedLaneRecoveryQuarantined = false;
	}

	private void latchRoadTraversalRecovery() {
		if (this.road == null || this.getNextLane() == null || this.nextRoad_ == null
				|| this.getNextLane().getRoad() != this.nextRoad_
				|| !this.isFeasibleRecoveryTransition(this.getNextLane())
				|| !this.pathStartsWithCurrentAnd(this.nextRoad_)) {
			return;
		}
		this.missedLaneRecoveryRoadID = this.road.getID();
		this.missedLaneRecoverySelectedLane = this.nextLane_;
		this.missedLaneRecoverySelectedPath = Collections.unmodifiableList(
				new ArrayList<Road>(this.roadPath));
	}

	private boolean restoreLatchedRoadTraversalRecovery() {
		if (this.road == null || this.missedLaneRecoveryRoadID != this.road.getID()
				|| resolveLane(this.missedLaneRecoverySelectedLane) == null
				|| this.missedLaneRecoverySelectedPath == null) {
			return false;
		}
		Road selectedRoad = resolveLane(this.missedLaneRecoverySelectedLane).getRoad();
		if (selectedRoad == null
				|| !this.isFeasibleRecoveryTransition(resolveLane(this.missedLaneRecoverySelectedLane))) {
			return false;
		}
		if (this.nextRoad_ == selectedRoad
				&& this.getNextLane() == resolveLane(this.missedLaneRecoverySelectedLane)
				&& this.pathStartsWithCurrentAnd(selectedRoad)) {
			return true;
		}
		return this.installLegalSuccessorRoute(resolveLane(this.missedLaneRecoverySelectedLane),
				this.missedLaneRecoverySelectedPath);
	}

	private boolean isRoadPatienceLivenessFallbackEligible() {
		if (this.road instanceof ConnectorRoad) {
			// A validated native connector occupant has no safe place to wait: it
			// physically blocks the intersection until it moves or is recovered.
			return true;
		}
		// On normal roads, limit detach/requeue to the downstream transfer zone.
		// This avoids treating an isolated vehicle stopped far upstream as a
		// junction liveness failure merely because its patience timer elapsed.
		double recoveryDistance = Math.max(STOP_LINE_WAIT_DISTANCE_METERS,
				1.2 * this.length());
		return Double.isFinite(this.distance_) && this.distance_ >= 0.0
				&& this.distance_ <= recoveryDistance;
	}

	private void handleMissedLaneRecoveryLivenessFallback() {
		if (accessBlocksRecovery()) return;
		if (this.missedLaneRecoveryFallbackHandled) {
			return;
		}
		this.missedLaneRecoveryFallbackHandled = true;
		// Never restart from the same road/lane that just exhausted its patience;
		// doing so resets the traversal timer and recreates the identical failure.
		Road fallbackRoad = this.departurableFallbackRoad(this.road);
		if (fallbackRoad != null) {
			this.originRoad_ = fallbackRoad;
			this.isReachDest = false;
			this.queueDepartureFromRoad(fallbackRoad);
			return;
		}

		// No safe road exists from which to retry. Preserve the trip and last pose,
		// but detach the quarantined vehicle so it cannot remain a permanent
		// physical blocker. A later explicit departure can safely requeue it.
		this.missedLaneRecoveryQuarantined = true;
		this.clearShadowImpact();
		this.removeFromCurrentLane();
		this.removeFromCurrentRoad();
		this.pauseDeparturableExcursion();
		this.onLane = false;
		this.onRoad = false;
		this.currentSpeed_ = 0.0;
		this.accRate_ = 0.0;
		this.accDecided_ = false;
		this.hasAccelerationPlan_ = false;
		this.movingFlag = false;
		this.macroLeading_ = null;
		this.macroTrailing_ = null;
		this.leading_ = null;
		this.trailing_ = null;
		this.nosingFlag = false;
		this.yieldingFlag = false;
		this.clearLaneChangeManeuverFields();
		this.resetLaneChangeRuntimeState();
	}

	/**
	 * Return the actual lane's valid successors in a stable order. The planned
	 * road is considered first, followed by road ID and lane ID, so recovery is
	 * reproducible even when loader insertion order varies.
	 */
	private ArrayList<Lane> legalSuccessorLanes() {
		ArrayList<Lane> successors = new ArrayList<Lane>();
		if (this.getLane() == null || ContextCreator.getLaneContext() == null) {
			return successors;
		}
		for (Integer laneID : this.getLane().getDownStreamLanes()) {
			if (laneID == null) continue;
			Lane successor = ContextCreator.getLaneContext().get(laneID);
			if (!this.isFeasibleRecoveryTransition(successor)) continue;
			boolean duplicate = false;
			for (Lane existing : successors) {
				if (existing.getID() == successor.getID()) {
					duplicate = true;
					break;
				}
			}
			if (!duplicate) successors.add(successor);
		}
		final Road plannedRoad = this.plannedNextRoadForRecovery();
		successors.sort((first, second) -> {
			boolean firstPlanned = first.getRoad() == plannedRoad;
			boolean secondPlanned = second.getRoad() == plannedRoad;
			if (firstPlanned != secondPlanned) return firstPlanned ? -1 : 1;
			int roadOrder = Integer.compare(first.getRoad().getID(), second.getRoad().getID());
			return roadOrder != 0 ? roadOrder : Integer.compare(first.getID(), second.getID());
		});
		return successors;
	}

	private boolean isFeasibleRecoveryTransition(Lane successorLane) {
		if (!this.isDirectLaneTransition(this.getLane(), successorLane)
				|| this.road == null || successorLane.getRoad() == null) {
			return false;
		}
		if (this.road instanceof ConnectorRoad) {
			ConnectorRoad connector = (ConnectorRoad) this.road;
			ConnectorRoad.ConnectorPath connectorPath = connector.getPath(this.getLane());
			return connectorPath != null
					&& connectorPath.getTargetLane() == successorLane;
		}
		if (!successorLane.isAccessAllowed(getAccessCategory())) return false;
		RoadContext roadContext = ContextCreator.getRoadContext();
		if (roadContext == null) return false;
		ConnectorRoad connector = roadContext.getConnector(
				this.road, successorLane.getRoad());
		return connector != null
				&& connector.getPath(this.getLane(), successorLane) != null;
	}

	private Road plannedNextRoadForRecovery() {
		if (this.nextRoad_ != null) {
			return this.nextRoad_;
		}
		if (this.roadPath != null && this.roadPath.size() > 1) {
			return this.roadPath.get(1);
		}
		return null;
	}

	private boolean installLegalSuccessorRoute(Lane successorLane,
			Map<Long, List<Road>> recoveryPathCache) {
		if (!this.isFeasibleRecoveryTransition(successorLane)) {
			return false;
		}
		Road successorRoad = successorLane.getRoad();
		if (successorRoad == null || successorRoad == this.road) {
			return false;
		}

		if (this.pathStartsWithCurrentAnd(successorRoad)) {
			this.nextRoad_ = successorRoad;
			this.setNextLaneTarget(successorLane);
			return true;
		}

		List<Road> successorPath = this.buildRecoveryPath(successorRoad,
				recoveryPathCache);
		if (successorPath == null) {
			return false;
		}
		return this.installLegalSuccessorRoute(successorLane, successorPath);
	}

	private boolean installLegalSuccessorRoute(Lane successorLane, List<Road> successorPath) {
		if (!this.isFeasibleRecoveryTransition(successorLane)
				|| successorLane.getRoad() == null
				|| !this.isConnectedRecoveryPath(successorPath, successorLane.getRoad())
				|| this.recoveryPathRevisitsCurrentRoad(successorPath)) {
			return false;
		}
		this.clearShadowImpact();
		this.roadPath = new ArrayList<Road>(successorPath);
		this.nextRoad_ = successorLane.getRoad();
		this.setNextLaneTarget(successorLane);
		this.atOrigin = false;
		this.setDistToTravelEstimate(this.routeDistanceFromCurrentPosition(this.roadPath));
		this.setShadowImpact();
		return true;
	}

	private boolean installBestReroutedSuccessor(List<Lane> successors, Road excludedRoad,
			boolean requireEntranceGap, double requiredGap,
			Map<Long, List<Road>> recoveryPathCache) {
		Lane bestLane = null;
		List<Road> bestPath = null;
		double bestTravelTime = Double.POSITIVE_INFINITY;
		LinkedHashMap<Integer, Lane> bestLaneBySuccessorRoad = new LinkedHashMap<Integer, Lane>();
		for (Lane successor : successors) {
			Road successorRoad = successor == null ? null : successor.getRoad();
			if (successorRoad == null || successorRoad == excludedRoad) {
				continue;
			}
			if (requireEntranceGap && this.entranceGap(successor) < requiredGap) {
				continue;
			}
			Lane current = bestLaneBySuccessorRoad.get(successorRoad.getID());
			if (current == null || this.compareRecoveryTargets(successor, current) < 0) {
				bestLaneBySuccessorRoad.put(successorRoad.getID(), successor);
			}
		}
		boolean hasNonUTurnCandidate = false;
		for (Lane successor : bestLaneBySuccessorRoad.values()) {
			if (!this.isUTurnSuccessor(successor.getRoad())) {
				hasNonUTurnCandidate = true;
				break;
			}
		}
		int candidatePasses = hasNonUTurnCandidate ? 2 : 1;
		for (int candidatePass = 0; candidatePass < candidatePasses; candidatePass++) {
			boolean evaluateUTurns = !hasNonUTurnCandidate || candidatePass == 1;
			if (evaluateUTurns && bestLane != null) {
				break;
			}
			for (Lane successor : bestLaneBySuccessorRoad.values()) {
				Road successorRoad = successor.getRoad();
				if (this.isUTurnSuccessor(successorRoad) != evaluateUTurns) {
					continue;
				}
				List<Road> candidatePath = this.buildRecoveryPath(successorRoad,
						recoveryPathCache);
				if (candidatePath == null) {
					continue;
				}
				double candidateTravelTime = this.recoveryPathTravelTime(candidatePath);
				if (bestLane == null
						|| Double.compare(candidateTravelTime, bestTravelTime) < 0
						|| (Double.compare(candidateTravelTime, bestTravelTime) == 0
								&& this.compareRecoveryTargets(successor, bestLane) < 0)) {
					bestLane = successor;
					bestPath = candidatePath;
					bestTravelTime = candidateTravelTime;
				}
			}
		}
		return bestLane != null && this.installLegalSuccessorRoute(bestLane, bestPath);
	}

	private double recoveryPathTravelTime(List<Road> candidatePath) {
		double totalTravelTime = 0.0;
		for (Road pathRoad : candidatePath) {
			if (pathRoad == null) return Double.POSITIVE_INFINITY;
			double roadTravelTime = pathRoad.getTravelTime();
			if (!Double.isFinite(roadTravelTime) || roadTravelTime < 0.0) {
				return Double.POSITIVE_INFINITY;
			}
			totalTravelTime += roadTravelTime;
		}
		return Double.isFinite(totalTravelTime)
				? totalTravelTime : Double.POSITIVE_INFINITY;
	}

	private int compareRecoveryTargets(Lane first, Lane second) {
		int roadOrder = Integer.compare(first.getRoad().getID(), second.getRoad().getID());
		return roadOrder != 0 ? roadOrder : Integer.compare(first.getID(), second.getID());
	}

	private List<Road> buildRecoveryPath(Road successorRoad,
			Map<Long, List<Road>> recoveryPathCache) {
		if (successorRoad == null || this.road == null || this.destRoad_ == null) {
			return null;
		}
		long cacheKey = ((long) successorRoad.getID() << 32)
				^ (this.destRoad_.getID() & 0xffffffffL);
		List<Road> suffix = null;
		if (recoveryPathCache != null && recoveryPathCache.containsKey(cacheKey)) {
			List<Road> cached = recoveryPathCache.get(cacheKey);
			if (cached == null || cached.isEmpty()) return null;
			suffix = cached;
		} else {
			suffix = RouteContext.shortestPathRoute(
					successorRoad, this.destRoad_, this.rand_route_only, this.getAccessCategory());
			if (recoveryPathCache != null) {
				recoveryPathCache.put(cacheKey, suffix == null || suffix.isEmpty()
						? Collections.<Road>emptyList()
						: Collections.unmodifiableList(new ArrayList<Road>(suffix)));
			}
		}
		if (suffix == null || suffix.isEmpty() || suffix.get(0) == null
				|| suffix.get(0).getID() != successorRoad.getID()) {
			return null;
		}
		ArrayList<Road> recoveredPath = new ArrayList<Road>(suffix.size() + 1);
		recoveredPath.add(this.road);
		recoveredPath.addAll(suffix);
		if (this.recoveryPathRevisitsCurrentRoad(recoveredPath)) {
			return null;
		}
		return this.isConnectedRecoveryPath(recoveredPath, successorRoad)
				? recoveredPath : null;
	}

	private boolean pathStartsWithCurrentAnd(Road successorRoad) {
		return this.roadPath != null && this.roadPath.size() > 1
				&& this.roadPath.get(0) != null && this.roadPath.get(1) != null
				&& this.roadPath.get(0).getID() == this.road.getID()
				&& this.roadPath.get(1).getID() == successorRoad.getID()
				&& !this.recoveryPathRevisitsCurrentRoad(this.roadPath)
				&& this.isConnectedRecoveryPath(this.roadPath, successorRoad);
	}

	private boolean recoveryPathRevisitsCurrentRoad(List<Road> candidatePath) {
		if (candidatePath == null || this.road == null) return false;
		int lastIndex = Math.min(candidatePath.size() - 1, RECOVERY_LOOP_LOOKAHEAD_ROADS);
		for (int i = 2; i <= lastIndex; i++) {
			Road pathRoad = candidatePath.get(i);
			if (pathRoad != null && pathRoad.getID() == this.road.getID()) {
				return true;
			}
		}
		return false;
	}

	private boolean isUTurnSuccessor(Road successorRoad) {
		if (this.road == null || successorRoad == null) return false;
		int currentUpstream = this.road.getUpStreamJunction();
		int currentDownstream = this.road.getDownStreamJunction();
		return currentUpstream >= 0 && currentDownstream >= 0
				&& successorRoad.getUpStreamJunction() == currentDownstream
				&& successorRoad.getDownStreamJunction() == currentUpstream;
	}

	private boolean isConnectedRecoveryPath(List<Road> candidatePath, Road successorRoad) {
		if (candidatePath == null || candidatePath.size() < 2
				|| candidatePath.get(0) == null || candidatePath.get(1) == null
				|| candidatePath.get(0).getID() != this.road.getID()
				|| candidatePath.get(1).getID() != successorRoad.getID()) {
			return false;
		}
		// The exact source-lane -> successor-lane connection is authoritative for
		// the first edge and is checked by installLegalSuccessorRoute(). Validate
		// every later road edge in the newly computed suffix here.
		for (int i = 2; i < candidatePath.size(); i++) {
			Road upstreamRoad = candidatePath.get(i - 1);
			Road downstreamRoad = candidatePath.get(i);
			if (upstreamRoad == null || downstreamRoad == null
					|| !upstreamRoad.getDownStreamRoads().contains(downstreamRoad.getID())) {
				return false;
			}
		}
		return true;
	}

	private boolean nextRoadMatchesPath() {
		return this.roadPath != null && this.roadPath.size() > 1 && this.roadPath.get(1) != null
				&& this.nextRoad_ != null && this.nextRoad_.getID() == this.roadPath.get(1).getID();
	}

	private boolean patchDisconnectedNextRoad() {
		if (this.road == null || this.nextRoad_ == null || this.roadPath == null) {
			return false;
		}
		List<Road> patchPath = RouteContext.shortestPathRoute(this.road, this.nextRoad_, this.rand_route_only, this.getAccessCategory(), canLeaveRestrictedOrigin());
		if (patchPath == null || patchPath.size() <= 2) {
			return false;
		}
		this.clearShadowImpact();
		this.roadPath.addAll(1, new ArrayList<Road>(patchPath.subList(1, patchPath.size() - 1)));
		this.nextRoad_ = this.roadPath.get(1);
		this.setShadowImpact();
		this.assignNextLane();
		return this.getNextLane() != null;
	}

	/**
	 * Return the target lane (the lane that connect to the downstream Road)
	 */
	public Lane targetLane() {
		if (this.nextRoad_ == null || this.getNextLane() == null
				|| this.getNextLane().getRoad() != this.nextRoad_
				|| this.road == null || this.getLane() == null) {
			return null;
		}
		Lane closestConnectedLane = null;
		int currentLaneIndex = this.road.getLaneIndex(this.getLane());
		int closestLaneChanges = Integer.MAX_VALUE;
		for (Lane candidate : this.road.getLanes()) {
			if (!this.isDirectLaneTransition(candidate, this.getNextLane())
					|| (candidate != this.getLane() && !candidate.isAccessAllowed(getAccessCategory()))) {
				continue;
			}
			int candidateIndex = this.road.getLaneIndex(candidate);
			int laneChanges = currentLaneIndex < 0 || candidateIndex < 0
					? Integer.MAX_VALUE : Math.abs(candidateIndex - currentLaneIndex);
			if (closestConnectedLane == null || laneChanges < closestLaneChanges) {
				closestConnectedLane = candidate;
				closestLaneChanges = laneChanges;
			}
		}
		return closestConnectedLane;
	}

	/**
	 * Return the next lane that the vehicle need to change to in order to reach the
	 * target lane
	 */
	public Lane tempLane() {
		Lane plane = this.targetLane();
		if (plane == null || this.road == null || this.getLane() == null) {
			return null;
		}
		Lane tempLane_ = null;
		if (this.road.getLaneIndex(plane) > this.road.getLaneIndex(this.getLane())) {
			tempLane_ = this.rightLane();
		}
		if (this.road.getLaneIndex(plane) < this.road.getLaneIndex(this.getLane())) {
			tempLane_ = this.leftLane();
		}
		return tempLane_;
	}

	/**
	 * Get left lane
	 * @return Lane leftLane
	 */
	public Lane leftLane() {
		Lane leftLane = null;
		if (this.road.getLaneIndex(this.getLane()) > 0) {
			leftLane = this.road.getLane(this.road.getLaneIndex(this.getLane()) - 1);
		}
		return leftLane;
	}

	/**
	 * Get right lane
	 * @return Lane rightLane
	 */
	public Lane rightLane() {
		Lane rightLane = null;
		if (this.road.getLaneIndex(this.getLane()) < this.road.getNumberOfLanes() - 1) {
			rightLane = this.road.getLane(this.road.getLaneIndex(this.getLane()) + 1);
		}
		return rightLane;
	}

	/**
	 * Mandatory lane changing. The input parameter is the
	 * temporary lane.
	 */
	public boolean mandatoryLC(Lane plane) {
		if (plane == null) {
			return false;
		}
		if (this.isWithinNoLaneChangingArea()) {
			this.nosingFlag = false;
			return this.isLaneClear(plane) && this.changeLane(plane);
		}
		double newDistance = this.distanceInNewLane(plane);
		Vehicle leadVehicle = this.leadVehicle(plane, newDistance);
		Vehicle lagVehicle = this.lagVehicle(plane, newDistance);
		/*
		 * Consider the condition to change the lane as follow: If there are leading and
		 * trailing vehicle then the vehicle will check for gap acceptance as usual.
		 * However, if there is no leading or no trailing, the leadGap or the lagGap
		 * should be neglected. In the case the vehicle cannot change the lane and the
		 * distance to downstream is less than some threshold then the vehicle starts
		 * nosing.
		 */
		if (leadVehicle != null) {
			if (lagVehicle != null) {
				if (this.leadGap(leadVehicle, newDistance) >= this.critLeadGapMLC(leadVehicle, plane)
						&& this.lagGap(lagVehicle, newDistance) >= this.critLagGapMLC(lagVehicle, plane)) {
					boolean changedLane = this.changeLane(plane);
					if (changedLane) {
						this.nosingFlag = false;
					}
					return changedLane;
				} else if (this.distFraction() < GlobalVariables.critDisFraction) {
					this.nosingFlag = true;
				}
			} else {
				if (this.leadGap(leadVehicle, newDistance) >= this.critLeadGapMLC(leadVehicle, plane)) {
					boolean changedLane = this.changeLane(plane);
					if (changedLane) {
						this.nosingFlag = false;
					}
					return changedLane;
				} else if (this.distFraction() < GlobalVariables.critDisFraction) {
					this.nosingFlag = true;
				}

			}
		} else {
			if (lagVehicle != null) {
				if (this.lagGap(lagVehicle, newDistance) >= this.critLagGapMLC(lagVehicle, plane)) {
					boolean changedLane = this.changeLane(plane);
					if (changedLane) {
						this.nosingFlag = false;
					}
					return changedLane;
				} else if (this.distFraction() < GlobalVariables.critDisFraction) {
					this.nosingFlag = true;
				}
			} else {
				boolean changedLane = this.changeLane(plane);
				if (changedLane) {
					this.nosingFlag = false;
				}
				return changedLane;
			}
		}
		return false;
	}

	/**
	 * If the vehicle with MLC state can't change the lane after some distance. The
	 * vehicle need to nose and yield the lag Vehicle of the target lane in order to
	 * have enough gap to change the lane This function is called only when
	 * nosingFlag is true and must be recalled until nosingFlag receive false value
	 * after the vehicle nosed, tag the lag vehicle in target lane to yielding
	 * status. This function will be called in makeAccelerationDecision
	 */
	public double nosing() {
		double acc = 0;
		double lagGap;
		Lane tarLane = this.tempLane();
		if(tarLane != null) {
			double newDistance = this.distanceInNewLane(tarLane);
			Vehicle leadVehicle = this.leadVehicle(tarLane, newDistance);
			Vehicle lagVehicle = this.lagVehicle(tarLane, newDistance);
			/*
			 * 0. If there is a lag vehicle in the target lane, the vehicle will yield that
			 * lag vehicle however, the yielding is only true if the distance is less than
			 * some threshold
			 */
			lagGap = this.lagGap(lagVehicle, newDistance);
			if (lagVehicle != null  && lagGap < GlobalVariables.MIN_LAG) {
				lagVehicle.yieldingFlag = true;
			}
			Vehicle front = this.leading();
			/*
			 * 1. If there is a lead and a lag vehicle in the target lane. the vehicle will
			 * check the lead gap before decide to decelerate. if the lead gap is large,
			 * then the subject vehicle will be assigned with the accelerate rate as in car
			 * following. 2. if there is no lead vehicle in the target lane. the subject
			 * vehicle will max accelerate.
			 */
			if (leadVehicle != null) {
				if (this.leadGap(leadVehicle, newDistance) < this.critLeadGapMLC(leadVehicle, tarLane)) {
					if (this.currentSpeed_ > 12.2f) {
						acc = -1.47f;// meters/sec^2
					} else if (this.currentSpeed_ > 6.1f)
						acc = -2.04f;
					else
						acc = -2.4f;
				} else {
					if (front != null)
						acc = this.calcCarFollowingRate(front);
					else
						acc = this.calcFreeFlowRate();
				}
			} else {
				if (front != null)
					acc = this.calcCarFollowingRate(front);
				else
					acc = this.calcFreeFlowRate();
			}
		}
		this.nosingFlag = false;

		return acc;
	}

	/**
	 * While moving, the vehicle will checks if the vehicles in adjection lanes are
	 * nosing to its lane or not after some distance to the downstream node If the
	 * nosing is true then it will be tagged in yielding state to slow down.
	 */
	public double yielding() {
		double acc = 0;
		if (this.currentSpeed_ > 24.3f)
			acc = -2.44f;
		else if (this.currentSpeed_ > 18.3f)
			acc = -2.6f;
		else if (this.currentSpeed_ > 12.2f)
			acc = -2.74f;
		else if (this.currentSpeed_ > 6.1f)
			acc = -2.9f;
		else
			acc = -3.05f;
		this.yieldingFlag = false;
		return acc;
	}
	
	/**
	 * Calculate critical lead gap of the vehicle with the lead vehicle in the target lane.
	 * @param leadVehicle Lead vehicle
	 * @param plane Target lane
	 * @return double critLead
	 */
	public double critLeadGapMLC(Vehicle leadVehicle, Lane plane) {
		double critLead = 0;
		double minLead_ = GlobalVariables.MIN_LEAD;
		double betaLead01 = GlobalVariables.betaLeadMLC01;
		double betaLead02 = GlobalVariables.betaLeadMLC02;
		double gama = GlobalVariables.MLCgamma;
		if (leadVehicle != null)
			critLead = minLead_ + (betaLead01 * this.currentSpeed()
					+ betaLead02 * (this.currentSpeed() - leadVehicle.currentSpeed()))
					* (1 - Math.exp(-gama * this.distFraction() * plane.getLength()));
		if (critLead < minLead_)
			critLead = minLead_;
		return critLead;
	}

	/**
	 * Calculate lead gap of the vehicle with the lead vehicle in the target lane
	 * @param leadVehicle Lead vehicle
	 * @param plane Target lane
	 * @return double leadGap
	 */
	public double leadGap(Vehicle leadVehicle, double newDistance) {
		if (leadVehicle == null) return newDistance;
		Lane projectedLane = resolveLane(this.cachedProjectionLane_);
		double leadDistance = projectedLane == null ? Double.NaN
				: leadVehicle.getDistanceOnLaneForSafety(projectedLane);
		if (!Double.isFinite(leadDistance)) leadDistance = leadVehicle.distance_;
		return newDistance - leadDistance - leadVehicle.length();
	}

	/** 
	 * Calculate critical lag gap of the vehicle with the lag vehicle in the target lane.
	 * @param lagVehicle
	 * @param plane
	 * @return double critLag
	 */
	public double critLagGapMLC(Vehicle lagVehicle, Lane plane) {
		double critLag = 0;
		double betaLag01 = GlobalVariables.betaLagMLC01;
		double betaLag02 = GlobalVariables.betaLagMLC02;
		double gama = GlobalVariables.MLCgamma;
		double minLag_ = GlobalVariables.MIN_LAG;
		if (lagVehicle != null) {
			critLag = minLag_
					+ (betaLag01 * this.currentSpeed() + betaLag02 * (this.currentSpeed() - lagVehicle.currentSpeed()))
							* (1 - Math.exp(-gama * this.distFraction() * plane.getLength()));
		}
		if (critLag < minLag_)
			critLag = minLag_;
		return critLag;
	}

	/** 
	 * Calculate lag gap of the vehicle with the lag vehicle in the target lane.
	 * @param lagVehicle
	 * @param plane
	 * @return double lagGap
	 */
	public double lagGap(Vehicle lagVehicle, double newDistance) {
		Lane projectedLane = resolveLane(this.cachedProjectionLane_);
		if (lagVehicle != null) {
			double lagDistance = projectedLane == null ? Double.NaN
					: lagVehicle.getDistanceOnLaneForSafety(projectedLane);
			if (!Double.isFinite(lagDistance)) lagDistance = lagVehicle.distance_;
			return lagDistance - newDistance - this.length();
		}
		double laneLength = projectedLane == null || !Double.isFinite(projectedLane.getLength())
				? this.getLane().getLength() : projectedLane.getLength();
		// Without a follower the boundary is the upstream end of the target lane.
		return laneLength - newDistance - this.length();
	}
	
	/** Find the nearest physical or reserved vehicle ahead in a target lane. */
	public Vehicle leadVehicle(Lane plane, double dist) {
		if (plane == null || !Double.isFinite(dist)) return null;
		Vehicle physical = null;
		Vehicle candidate = this.macroTrailing_;
		while (candidate != null) {
			if (candidate.getLane() == plane) {
				if (candidate.getDistanceToNextJunction() <= dist) physical = candidate;
				break;
			}
			if (candidate.getDistanceToNextJunction() > dist + 31.459) break;
			candidate = candidate.macroTrailing_;
		}
		if (physical == null) {
			candidate = this.macroLeading_;
			while (candidate != null) {
				if (candidate.getLane() == plane
						&& candidate.getDistanceToNextJunction() <= dist) {
					physical = candidate;
					break;
				}
				candidate = candidate.macroLeading_;
			}
		}
		Vehicle reserved = this.road == null ? null
				: this.road.findLaneChangeReservedLeader(plane, this, dist);
		return this.closerLaneLeader(physical, reserved, plane, dist);
	}

	private Vehicle closerLaneLeader(Vehicle first, Vehicle second, Lane plane, double egoDistance) {
		if (first == null) return second;
		if (second == null) return first;
		double firstDistance = first.getDistanceOnLaneForSafety(plane);
		double secondDistance = second.getDistanceOnLaneForSafety(plane);
		if (!Double.isFinite(firstDistance)) return second;
		if (!Double.isFinite(secondDistance)) return first;
		boolean firstAhead = firstDistance <= egoDistance;
		boolean secondAhead = secondDistance <= egoDistance;
		if (!firstAhead) return secondAhead ? second : null;
		if (!secondAhead) return first;
		return secondDistance > firstDistance ? second : first;
	}

	/** Find the nearest physical or reserved vehicle behind in a target lane. */
	public Vehicle lagVehicle(Lane plane, double dist) {
		if (plane == null || !Double.isFinite(dist)) return null;
		Vehicle physical = null;
		Vehicle candidate = this.macroLeading_;
		while (candidate != null) {
			if (candidate.getLane() == plane) {
				if (candidate.getDistanceToNextJunction() > dist) physical = candidate;
				break;
			}
			if (candidate.getDistanceToNextJunction() <= dist - 31.459) break;
			candidate = candidate.macroLeading_;
		}
		if (physical == null) {
			candidate = this.macroTrailing_;
			while (candidate != null) {
				if (candidate.getLane() == plane
						&& candidate.getDistanceToNextJunction() > dist) {
					physical = candidate;
					break;
				}
				candidate = candidate.macroTrailing_;
			}
		}
		Vehicle reserved = this.road == null ? null
				: this.road.findLaneChangeReservedLag(plane, this, dist);
		return this.closerLaneLag(physical, reserved, plane, dist);
	}

	private Vehicle closerLaneLag(Vehicle first, Vehicle second, Lane plane, double egoDistance) {
		if (first == null) return second;
		if (second == null) return first;
		double firstDistance = first.getDistanceOnLaneForSafety(plane);
		double secondDistance = second.getDistanceOnLaneForSafety(plane);
		if (!Double.isFinite(firstDistance)) return second;
		if (!Double.isFinite(secondDistance)) return first;
		boolean firstBehind = firstDistance > egoDistance;
		boolean secondBehind = secondDistance > egoDistance;
		if (!firstBehind) return secondBehind ? second : null;
		if (!secondBehind) return first;
		return secondDistance < firstDistance ? second : first;
	}
	/**
	 * Discretionary LC model at current stage.
	 * The DLC is implementing as follow: 1. If the vehicle is not close to downstream node
	 * 2. and it finds a correct lane with better traffic condition -> then it will
	 * change lane. If the vehicle is in correct lane then we find a better lane that is also
	 * connected to downstream line this function is called at the
	 * makeLaneChangingDecision
	 */
	public Lane findBetterLane() {
		Lane curLane = this.getLane();
		Lane targetLane = null;
		Lane rightLane = this.rightLane();
		Lane leftLane = this.leftLane();
		// If left and right lane exist then check if they are both connect to
		// next lane or not
		if (this.equals(curLane.firstVehicle())) {
			return null;
		} else {
			if (leftLane != null && rightLane != null) {
				Lane tempLane = leftLane.betterLane(rightLane);
				targetLane = curLane.betterLane(tempLane); // Get the lane that
				// has best traffic condition
			} else if (leftLane != null)
				targetLane = curLane.betterLane(leftLane);
			else if (rightLane != null) {
				targetLane = curLane.betterLane(rightLane);
			}
			return targetLane;
		}
	}
	
	/**
	 * Find either the correct lane for connecting to the downstream road or a faster lane based on vehicles' current loc
	 * @return Lane targetLane
	 */
	public Lane findBetterCorrectLane() {
		Lane curLane = this.getLane();
		Lane targetLane = null;
		Lane rightLane = this.rightLane();
		Lane leftLane = this.leftLane();
		// If left and right lane exist then check if they are both connect to
		// next lane or not
		if (this.equals(curLane.firstVehicle())) { // This is the first veh, no need to change lane
			return null;
		} else {
			if (leftLane != null && rightLane != null) {
				// if both left and right lanes are connected to downstream lane
				if (leftLane.isConnectToLane(this.getNextLane()) && rightLane.isConnectToLane(this.getNextLane())) {
					Lane tempLane = leftLane.betterLane(rightLane);
					targetLane = curLane.betterLane(tempLane); // get the lane that
					// has best traffic condition
				}
				// if only left lane connects to downstream lane
				else if (leftLane.isConnectToLane(this.getNextLane())) {
					targetLane = curLane.betterLane(leftLane);
				}
				// if only right lane connects to downstream lane
				else if (rightLane.isConnectToLane(this.getNextLane())) {
					targetLane = curLane.betterLane(rightLane);
				}
			} else if (leftLane != null && leftLane.isConnectToLane(this.getNextLane()))
				targetLane = curLane.betterLane(leftLane);
			else if (rightLane != null && rightLane.isConnectToLane(this.getNextLane())) {
				targetLane = curLane.betterLane(rightLane);
			}
			return targetLane;
		}

	}

	/**
	 * Given a target lane, ask vehicle to change to that lane discretionarily.
	 * @param plane Target lane
	 */
	public boolean discretionaryLC(Lane plane) {
		if (plane == null) {
			return false;
		}
		double newDistance = this.distanceInNewLane(plane);
		Vehicle leadVehicle = this.leadVehicle(plane, newDistance);
		Vehicle lagVehicle = this.lagVehicle(plane, newDistance);
		double leadGap = this.leadGap(leadVehicle, newDistance);
		double lagGap = this.lagGap(lagVehicle, newDistance);
		double critLead = this.criticalLeadDLC(leadVehicle);
		double critLag = this.criticalLagDLC(lagVehicle);
		if (leadGap > critLead && lagGap > critLag) { // there exists enough space for lane changing
			return this.changeLane(plane);
		}
		return false;
	}
	
	/**
	 * Get critical lead gap for DLC (discretional lane changing)
	 * @param pv
	 * @return double critLead
	 */
	public double criticalLeadDLC(Vehicle pv) {
		double critLead = 0;
		double minLead = GlobalVariables.minLeadDLC;
		if (pv != null) {
			critLead = minLead + GlobalVariables.betaLeadDLC01 * this.currentSpeed_
					+ GlobalVariables.betaLeadDLC02 * (this.currentSpeed_ - pv.currentSpeed_);
		}
		critLead = Math.max(minLead, critLead);
		return critLead;
	}
	
	/**
	 * Get critical lag gap for DLC (discretional lane changing)
	 * @param pv
	 * @return double critLag
	 */
	public double criticalLagDLC(Vehicle pv) {
		double critLag = 0;
		double minLag = GlobalVariables.minLagDLC;
		if (pv != null) {
			critLag = minLag + GlobalVariables.betaLagDLC01 * this.currentSpeed_
					+ GlobalVariables.betaLagDLC02 * (this.currentSpeed_ - pv.currentSpeed_);
		}
		critLag = Math.max(minLag, critLag);
		return critLag;
	}
	
	/**
	 * Whether the vehicle is on a lane
	 * @return boolean onLane
	 */
	public boolean isOnLane() {
		return onLane;
	}
	
	/**
	 * Whether the vehicle is in a link (include the intersection)
	 * @return boolean onRoad
	 */
	public boolean isOnRoad() {
		return onRoad;
	}
	
	/**
	 * Distance of the target lane for accepting a newly entered vehicle
	 * @param nextlane target Lane
	 * @return double gap
	 */
	public double entranceGap(Lane nextlane) {
		double gap = 0;
		if (nextlane != null) {
			Vehicle newleader = nextlane.lastVehicle();
			if (newleader != null) {
				gap = nextlane.getLength() - newleader.getRearDistanceToNextJunction();
			} else
				gap = nextlane.getLength();
		}
		return gap;
	}

	/**
	 * Signed front-to-rear space from the entrance of the selected continuation.
	 * The first connector is absent when exiting it. Keep the sign even if
	 * a leader's rear spans several short segments. Only follow the known route.
	 * Reach is the proposed front position relative to this entrance.
	 */
	private double signedPathGap(Lane via, Lane receiving, double reach) {
		// Global transfers are serialized. They must see vehicles admitted earlier in this pass.
		return signedPathGap(via, receiving, reach, false);
	}

	private double signedPathGap(Lane via, Lane receiving, double reach, boolean published) {
		double offset = 0.0;
		double horizon = reach + LONGEST_VEHICLE.get();
		for (int index = 1; receiving != null; index++) {
			if (via != null) {
				double gap = entranceClearance(via, published);
				if (Double.isFinite(gap)) return offset + gap;
				offset += via.getLength();
				if (offset >= horizon) break;
			}

			Road owner = receiving.getRoad();
			double gap = entranceClearance(receiving, published);
			if (Double.isFinite(gap)) return offset + gap;
			offset += receiving.getLength();
			if (offset >= horizon || this.roadPath == null || index + 1 >= this.roadPath.size()
					|| this.roadPath.get(index) != owner) break;

			Road next = this.roadPath.get(index + 1);
			ConnectorRoad connector = next == null ? null : ContextCreator.getRoadContext().getConnector(owner, next);
			ConnectorRoad.ConnectorPath path = connector == null ? null : connector.selectPath(receiving, null);
			if (path == null || path.getTargetLane() == null || path.getTargetLane().getRoad() != next) break;
			via = connector.getLane(path);
			if (via == null) break;
			receiving = path.getTargetLane();
		}
		return Double.POSITIVE_INFINITY;
	}

	private double entranceClearance(Lane lane, boolean published) {
		if (published) {
			FollowingLeader occupant = lane.publishedEntrance();
			return occupant == null ? Double.POSITIVE_INFINITY : occupant.gap();
		}
		Vehicle physical = lane.lastVehicle();
		double gap = physical == null || physical == this ? Double.POSITIVE_INFINITY
				: lane.getLength() - physical.getRearDistanceToNextJunction();
		Vehicle reserved = lane.getRoad().findLaneChangeReservedLeader(lane, this, lane.getLength());
		if (reserved != null) {
			gap = Math.min(gap, lane.getLength() - reserved.getLaneChangeReservedDistance(lane) - reserved.length());
		}
		return gap;
	}

	/**
	 * Distance between two locations
	 * @param c1
	 * @param c2
	 * @return double distance
	 */
	private double distance(Coordinate c1, Coordinate c2) {
		calculator.setStartingGeographicPoint(c1.x, c1.y);
		calculator.setDestinationGeographicPoint(c2.x, c2.y);
		double distance = calculator.getOrthodromicDistance();
		return distance;
	}
	
	
	/**
	 * Distance between two locations
	 * @param c1
	 * @param c2
	 * @param returnVals data structure for saving the distance and angle
	 * @return double distance
	 */
	private double distance2(Coordinate c1, Coordinate c2, double[] returnVals) {
		double distance;
		double radius;
		calculator.setStartingGeographicPoint(c1.x, c1.y);
		calculator.setDestinationGeographicPoint(c2.x, c2.y);
		distance = calculator.getOrthodromicDistance();
		radius = calculator.getAzimuth(); // the azimuth in degree, value from -180-180
		if (returnVals != null && returnVals.length == 2) {
			returnVals[0] = distance;
			returnVals[1] = radius;
		}
		if (Double.isNaN(distance)) {
			ContextCreator.logger.error("Geodetic distance is NaN for " + this);
			distance = 0.0;
			radius = 0.0;
		}
		return distance;
	}	
	
	/**
	 * Move vehicle toward a target location for certain amount of distance
	 * @param target
	 * @param distanceToTarget
	 * @param distanceTravelled
	 */
	private void move2(Coordinate target, double distanceToTarget, double distanceTravelled) {
		double p = distanceTravelled / distanceToTarget;
		if (p < 0) p = 0;
		if (p > 1) p = 1;
		double originX = this.currentCoord_.x;
		double originY = this.currentCoord_.y;
		double originZ = this.currentCoord_.z;
		this.setCurrentCoordInternal(
			(1 - p) * originX + p * target.x,
			(1 - p) * originY + p * target.y,
			(1 - p) * originZ + p * target.z);
	}
	
	/**
	 * Manually specify the acceleration
	 * @param acc
	 */
	public boolean controlVehicleAcc(double acc) {
		if(!accDecided_) {
			this.plannedAcceleration_ = acc;
			this.hasAccelerationPlan_ = true;
			this.accDecided_ = true;
			return true;
		}
		return false;
	}

	public void ensureAccelerationPlan(double fallbackAcc) {
		if (!this.hasAccelerationPlan_) {
			this.plannedAcceleration_ = Double.isNaN(fallbackAcc) ? 0.0 : fallbackAcc;
			this.hasAccelerationPlan_ = true;
		}
		this.accDecided_ = false;
	}
	
	public int getVehicleClass() {
		return this.vehicleClass;
	}

	public int getAccessCategory() {
		switch (this.vehicleClass) {
		case EV: return mets_r.facility.LaneAccessControl.PRIVATE_EV;
		case ETAXI: return mets_r.facility.LaneAccessControl.TAXI;
		case EBUS: return mets_r.facility.LaneAccessControl.BUS;
		default: return mets_r.facility.LaneAccessControl.PRIVATE_GV;
		}
	}

	/** An occupant may leave a lane that closed after it entered; new departures use permitted lanes. */
	public boolean canLeaveRestrictedOrigin() {
		return this.onRoad && this.getLane() != null && !this.getLane().isAccessAllowed(getAccessCategory());
	}


	public int getVehicleSensorType() {
		return this.vehicleSensorType;
	}
	
	public void setVehicleSensorType(int sensorType) {
		this.vehicleSensorType = sensorType;
	}

	public boolean isAttackVehicle() {
		return this.attackVehicle;
	}

	public void setAttackVehicle(boolean attackVehicle) {
		this.attackVehicle = attackVehicle;
	}
	
	/**
	 * Get vehicle acceleration
	 */
	public double currentAcc() {
		return this.accRate_;
	}
	
	/**
	 * Get vehicle bearing
	 */
	public double getBearing() {
		return this.bearing_;
	}

	public double getSnapshotBearing(double prevX, double prevY, Coordinate currentCoord) {
		// The snapshot interval can include the final lateral step of a maneuver.
		if (this.laneChangedSinceSnapshot_) return this.bearing_;
		if (currentCoord == null || Double.isNaN(prevX) || Double.isNaN(prevY)
				|| Double.isInfinite(prevX) || Double.isInfinite(prevY)
				|| Double.isNaN(currentCoord.x) || Double.isNaN(currentCoord.y)
				|| Double.isInfinite(currentCoord.x) || Double.isInfinite(currentCoord.y)) {
			return this.bearing_;
		}
		this.calculator.setStartingGeographicPoint(prevX, prevY);
		this.calculator.setDestinationGeographicPoint(currentCoord.x, currentCoord.y);
		double distance = this.calculator.getOrthodromicDistance();
		double azimuth = this.calculator.getAzimuth();
		if (distance > 0.1 && Double.isFinite(azimuth)) {
			return azimuth;
		}
		return this.bearing_;
	}

	static double stoppingDistanceMeters(double speed, double maxDeceleration) {
		if (!Double.isFinite(speed) || speed <= 0.0) return 0.0;
		double deceleration = Math.abs(maxDeceleration);
		if (!Double.isFinite(deceleration) || deceleration <= 1.0e-9) {
			return Double.POSITIVE_INFINITY;
		}
		return speed * speed / (2.0 * deceleration);
	}
	
	public void setBearing(double bearing) {
		this.bearing_ = bearing;
		this.refreshConnectorPoseState();
	}

	/**
	 * Get vehicle state (parking, doing certain type of trip, charging, etc.)
	 */
	public int getState() {
		return this.vehicleState;
	}

	public void setState(int newState) {
		this.vehicleState = newState;
	}
	
	/**
	 * Cumulative travel distance for the current trip
	 */
	public double getAccummulatedDistance() {
		return this.accummulatedDistance_;
	}
	
	/**
	 * Travel time on the current link
	 */
	public double getLinkTravelTime() {
		return linkTravelTime;
	}

	/** Identity of the current road-entry episode. */
	public synchronized long getRoadTraversalEpoch() {
		return this.roadTraversalEpoch;
	}

	/**
	 * Mark a captured road-entry episode complete exactly once. If the vehicle has
	 * already entered its next road, its new timer is left untouched.
	 */
	public synchronized boolean completeRoadTraversal(long completedEpoch) {
		if (completedEpoch <= 0L || completedEpoch > this.roadTraversalEpoch
				|| completedEpoch <= this.lastCompletedRoadTraversalEpoch) {
			return false;
		}
		this.lastCompletedRoadTraversalEpoch = completedEpoch;
		if (completedEpoch == this.roadTraversalEpoch) {
			this.linkTravelTime = 0.0;
		}
		return true;
	}

	/**
	 * Whether this vehicle is a genuine active observation for the supplied road.
	 * Off-lane arrivals, queued departures, and dormant vehicles
	 * remain in some linked lists temporarily but are not road traffic.
	 */
	public boolean isTravelTimeObservationEligible(Road observedRoad) {
		return observedRoad != null && this.road == observedRoad
				&& this.onRoad && this.onLane && !this.isReachDest
				&& this.getLane() != null
				&& this.getLane().getRoad() == observedRoad
				&& !this.isDormantOnRoad();
	}

	/**
	 *  Reset link travel time once a vehicle has passed a link
	 */
	public void resetLinkTravelTime() {
		this.linkTravelTime = 0;
	}
	
	/**
	 * Get car following regime of the vehicle
	 */
	public int getRegime() {
		return regime_;
	}
	
	/**
	 * Get current route
	 */
	public List<String> getRoute(){
		List<String> res = new ArrayList<String>();
		for(Road r: this.getRoadPathSnapshot()) {
			res.add(r.getOrigID());
		}
		return res;
	}

	/** Return a detached snapshot of the currently assigned remaining route. */
	public List<Road> getRoadPathSnapshot() {
		List<Road> path = this.roadPath;
		return path == null ? new ArrayList<Road>() : new ArrayList<Road>(path);
	}
	
	/**
	 * Get number of started trips.
	 */
	public int getNumTrips() {
		return this.numTrips;
	}
	
	/**
	 * Get the vehicle's estimated remaining route distance. The route-level
	 * estimate is adjusted by the already-maintained within-road distance so the
	 * result changes with vehicle movement without recomputing the route.
	 */
	public double getDistToTravel() {
		if (this.roadPath == null || this.roadPath.isEmpty()) {
			return Math.max(0.0, this.distToTravel_);
		}
		return Math.max(0.0, this.distToTravel_ - this.distToTravelReferenceDistance_
				+ this.currentRoadDistanceToTravel());
	}
	
	/**
	 * Extend the coordMap by attaching a coordinate to its starting place
	 */
	public void extendCoordMap(Coordinate newCoord) {
		double newdist =  this.distance(newCoord, this.currentCoord_); 
		if(newdist > 0.0) {
			this.coordMap.add(0, this.currentCoord_);
			this.currentCoord_ = newCoord;
			this.distance_ += newdist;
			this.nextDistance_ = newdist;
		}
	}
	
	
	/**
	 * Print the coordMap (subroute within a road) of the vehicle
	 */
	public void printCoordMap() {
		for(Coordinate coord: this.coordMap) {
			ContextCreator.logger.info(coord);
		}
	}
	
	/**
	 * Return the list of the most recent (up to numPt) to be visited coordinates
	 */
	public ArrayList<ArrayList<Double>> getRecentCoordMap(int numPt, boolean transformCoord) {
		return getRecentCoordMap(numPt, transformCoord, 0.0);
	}

	/** Trail waypoints have no individual headings, so use the current body attitude. */
	public ArrayList<ArrayList<Double>> getRecentCoordMap(int numPt, boolean transformCoord, double behindFront) {
		ArrayList<ArrayList<Double>> res = new ArrayList<ArrayList<Double>>();
		if(transformCoord) {
			for(Coordinate coord: this.coordMap) {
				if(coord != null) {
					Coordinate coord2 = offsetAlongBody(coord, bearing_, currentLaneSlope_, -behindFront);
					ArrayList<Double> xy = new ArrayList<Double>();
					try {
						JTS.transform(coord2, coord2,
								SumoXML.getData(GlobalVariables.NETWORK_FILE).transform.inverse());
						xy.add(coord2.x);
						xy.add(coord2.y);
					} catch (TransformException e) {
						ContextCreator.logger
								.error("Coordinates transformation failed, input x: " + coord.x + " y:" + coord.y);
						e.printStackTrace();
					}
					res.add(xy);
				}
				if(res.size() >= numPt) break;
			}
		}
		else {
			for(Coordinate coord: this.coordMap) {
				ArrayList<Double> xy = new ArrayList<Double>();
				Coordinate point = offsetAlongBody(coord, bearing_, currentLaneSlope_, -behindFront);
				xy.add(point.x);
				xy.add(point.y);
				res.add(xy);
				if(res.size() >= numPt) break;
			}
		}
		return res;
	}
	
	/**
	 * Check if the current vehicle is about to enter a next Road
	 */
	public boolean aboutToEnterRoad(Road dsRoad) {
		if(isSameRoad(this.prevNextRoad_, dsRoad)) {
			if(this.prevDistance < (this.prevSpeed + 0.5 * this.maxAcceleration_) * GlobalVariables.SIMULATION_STEP_SIZE) return true;
		}
		return false;
	}

	public boolean wasPreviouslyOnRoad(Road road) {
		return isSameRoad(this.prevRoad_, road);
	}

	private boolean isSameRoad(Road r1, Road r2) {
		if(r1 == r2) return true;
		if(r1 == null || r2 == null) return false;
		return r1.getID() == r2.getID();
	}
	
	/**
	 * Record the prevState for thread safe check of aboutToEnterRoad
	 */
	public void recordPrevState() {
		this.prevDistance = this.distance_;
		this.prevSpeed = this.currentSpeed_;
		this.prevRoad_ = this.road;
		this.prevNextRoad_ = this.nextRoad_;
	}
	
	public int getStuckTime() {
		return this.stuckTime;
	}

	public boolean getStuckFlag() {
		return this.stuckFlag;
	}

	public int getStopLineWaitTicks() {
		return this.stopLineWaitTicks;
	}

	public void restoreStuckState(int restoredStuckTime, boolean restoredStuckFlag,
			int restoredStopLineWaitTicks) {
		this.stuckTime = Math.max(0, restoredStuckTime);
		this.stuckFlag = restoredStuckFlag
				|| this.stuckTime >= GlobalVariables.MAX_ROAD_TRAVERSAL_PATIENCE;
		this.stopLineWaitTicks = Math.max(0, restoredStopLineWaitTicks);
		this.roadPatienceLastRecoveryTick = -1;
		this.roadPatienceRecoveryResolved = false;
		this.deferredRoadRecoveryQueued = false;
		this.deferredMissedLaneRecoveryRequested = false;
		this.deferredRoadPatienceRecoveryRequested = false;
	}

	private void resetStuckStateForSegment() {
		this.restoreStuckState(0, false, 0);
	}
	
	/* Getters and setters for save/load support */
	public Random getRandom() { return this.rand; }
	public Random getRandomRoute() { return this.rand_route_only; }
	public Random getRandomRelocate() { return this.rand_relocate_only; }
	public Random getRandomCarFollow() { return this.rand_car_follow_only; }
	
	public void setRandom(Random r) { this.rand = r; }
	public void setRandomRoute(Random r) { this.rand_route_only = r; }
	public void setRandomRelocate(Random r) { this.rand_relocate_only = r; }
	public void setRandomCarFollow(Random r) { this.rand_car_follow_only = r; }
	
	public void setSpeed(double speed) {
		this.currentSpeed_ = speed;
		this.refreshConnectorPoseState();
	}
	public void setAccRate(double acc) { this.accRate_ = acc; }
	public void setDistance(double dist) { this.distance_ = dist; }
	public void setMovingFlag(boolean flag) { this.movingFlag = flag; }
	public void setOnRoad(boolean flag) { this.onRoad = flag; }
	public void setOnLane(boolean flag) { this.onLane = flag; }
	public void setOriginID(int id) { this.originID = id; }
	public void setDestID(int id) { this.destinationID = id; }
	public void setDepTime(int t) { this.deptime = t; }
	public void setEndTime(int t) { this.endTime = t; }
	public void setAccumulatedDistance(double d) { this.accummulatedDistance_ = d; }
	public void setNumTrips(int n) { this.numTrips = n; }
	public void setLinkTravelTime(double t) { this.linkTravelTime = t; }
	public void setDestRoad(Road r) { this.destRoad_ = r; }
	public void setOriginRoad(Road r) { this.originRoad_ = r; if (r != null && this.originCoord_ == null) this.originCoord_ = r.getStartCoord(); }
	public void setLastDeparturableRoad(Road r) {
		// Migrate snapshots written while connectors were incorrectly cached by
		// restoring their physical source checkpoint.
		Road checkpoint = r instanceof ConnectorRoad
				? ((ConnectorRoad) r).getSourceRoad() : r;
		this.lastDeparturableRoad_ = isDeparturableRoad(checkpoint) ? checkpoint : null;
	}
	public void setActivityPlan(ArrayList<Plan> plan) { this.activityPlan = plan; }
	public boolean getMovingFlag() { return this.movingFlag; }

	public List<Road> getRoadPath() { return this.roadPath; }
	public void setRoadPath(List<Road> path) { this.roadPath = path; }
	public void setDistToTravel(double d) {
		this.distToTravel_ = d;
		this.distToTravelReferenceDistance_ = this.currentRoadDistanceToTravel();
	}
	public boolean isAtOrigin() { return this.atOrigin; }
	public void setAtOrigin(boolean v) { this.atOrigin = v; }
	public boolean isReachDest() { return this.isReachDest; }
	public void setReachDest(boolean v) { this.isReachDest = v; }
	public void setNextRoadDirectly(Road r) { this.nextRoad_ = r; }
}
