package mets_r.mobility;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;
import org.json.simple.JSONObject;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mets_r.communication.ControlMessageHandler;
import mets_r.communication.QueryMessageHandler;
import mets_r.facility.ZoneContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.SnapshotUtil;
import mets_r.behavior.Behaviors;
import mets_r.behavior.CarFollowingBehavior;
import mets_r.behavior.ChargingVehicleBehavior;
import mets_r.behavior.LaneChangingBehavior;
import mets_r.behavior.charging.PrivateCharging;
import mets_r.behavior.lanechanging.AhmedLaneChanging;
import mets_r.behavior.lanechanging.Lc2013LaneChanging;
import mets_r.communication.BSMDataStream;
import mets_r.facility.ChargingStation;
import mets_r.facility.ChargingStationContext;
import mets_r.facility.Signal;
import mets_r.facility.SignalContext;
import mets_r.data.input.BusSchedule;
import mets_r.data.output.AggregatedLogger;
import mets_r.data.input.OneBusSchedule;
import mets_r.data.input.SumoXML;
import mets_r.facility.CityContext;
import mets_r.facility.ConnectorRoad;
import mets_r.facility.Junction;
import mets_r.facility.JunctionContext;
import mets_r.facility.Lane;
import mets_r.facility.LaneAccessControl;
import mets_r.facility.LaneContext;
import mets_r.facility.NodeContext;
import mets_r.facility.Road;
import mets_r.facility.RoadContext;
import mets_r.facility.Zone;
import mets_r.routing.RouteContext;
import mets_r.routing.VehicleRouting;
import mets_r.runtime.ModelContext;

/** Exercises the real lane geometry and linked lists on a small offline network. */
@Isolated
class VehiclePositionTest {
	private static final double METERS_PER_DEGREE = 111319.49079327358; // equator
	private static final double EPS = 1e-5;
	private final Random random = GlobalVariables.RandomGenerator;
	private final String network = GlobalVariables.NETWORK_FILE;
	private final SumoXML sumo = SumoXML.data;
	private final CityContext city = ContextCreator.cityContext;
	private final int initTick = ContextCreator.initTick;
	private final boolean controlledCharging = GlobalVariables.CHARGING_CONTROLLED_BY_CONTROL_APIS;
	private final float passingProbability = GlobalVariables.LANE_CHANGING_PROB_PART1;
	private final float step = GlobalVariables.SIMULATION_STEP_SIZE;
	private Field contextField, agentField;
	private Object previousContext;
	private int previousAgent;
	private Road road;
	private Lane lane;

	@BeforeEach
	void setup(@TempDir Path dir) throws Exception {
		contextField = ContextCreator.class.getDeclaredField("mainContext");
		agentField = ContextCreator.class.getDeclaredField("agentID");
		contextField.setAccessible(true);
		agentField.setAccessible(true);
		previousContext = contextField.get(null);
		previousAgent = agentField.getInt(null);
		GlobalVariables.RandomGenerator = new Random(42);
		GlobalVariables.SIMULATION_STEP_SIZE = 0.5f;
		GlobalVariables.NETWORK_FILE = Files.writeString(dir.resolve("empty.net.xml"), "<net/>").toString();
		SumoXML.data = null;
		ContextCreator.initTick += ContextCreator.getCurrentTick();
		var root = new ModelContext<>();
		contextField.set(null, root);
		ContextCreator.cityContext = new CityContext();
		root.addSubContext(ContextCreator.cityContext);
		root.addSubContext(new RoadContext());
		root.addSubContext(new LaneContext());
		root.addSubContext(new JunctionContext());
		road = new Road(10, 100);
		ContextCreator.getRoadContext().put(road.getID(), road);
		lane = addLane(road, 101, 0, 0, 100);
		road.setCoords(lane.getCoords());
	}

	@AfterEach
	void restore() throws Exception {
		contextField.set(null, previousContext);
		agentField.setInt(null, previousAgent);
		ContextCreator.initTick = initTick;
		GlobalVariables.CHARGING_CONTROLLED_BY_CONTROL_APIS = controlledCharging;
		GlobalVariables.LANE_CHANGING_PROB_PART1 = passingProbability;
		GlobalVariables.SIMULATION_STEP_SIZE = step;
		GlobalVariables.RandomGenerator = random;
		GlobalVariables.NETWORK_FILE = network;
		SumoXML.data = sumo;
		ContextCreator.cityContext = city;
	}

	private static Coordinate at(double x, double y) {
		return new Coordinate(x / METERS_PER_DEGREE, y / METERS_PER_DEGREE, 0);
	}

	private static Lane addLane(Road owner, int id, double start, double y, double length) {
		Lane result = new Lane(id);
		result.setRoad(owner.getID());
		// The first waypoint is closer to the entrance than a vehicle length.
		result.setCoords(new Coordinate[] { at(start, y), at(start + Math.min(length / 2, 2), y), at(start + length, y) });
		result.setLength(length);
		result.addDownStreamLane(201);
		owner.addLane(result);
		ContextCreator.getLaneContext().put(id, result);
		return result;
	}

	private static void assertX(double meters, Coordinate point) {
		assertEquals(meters, point.x * METERS_PER_DEGREE, EPS);
	}

	@Test
	void departureInstallsFrontPoseAndOnlyForwardWaypoints() {
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		assertTrue(car.enterNetwork(road, lane));
		assertEquals(95, car.getDistanceToNextJunction());
		assertEquals(97.5, car.getCenterDistanceToNextJunction());
		assertEquals(100, car.getRearDistanceToNextJunction());
		assertX(5, car.getFrontCoord());
		assertX(2.5, car.getCenterCoord());
		assertX(0, car.getRearCoord());
		assertEquals(90, car.getBearing(), EPS);
		assertTrue(car.getCurrentCoord().equals3D(car.getpreviousEpochCoord()));
		assertEquals(0, car.getAccummulatedDistance());
		assertSame(car, lane.firstVehicle());
		assertSame(car, road.lastVehicle());
		car.getFrontCoord().x = 1;
		assertX(5, car.getCurrentCoord());
		car.updateCoordByDx(3);
		assertX(8, car.getCurrentCoord());
		assertEquals(92, car.getDistanceToNextJunction(), EPS);
		assertEquals(92, car.updateCoordByDx(100), EPS);
		assertX(100, car.getCurrentCoord());
		assertEquals(0, car.getDistanceToNextJunction());
	}

	@Test
	void departureRespectsVehicleLengthAndEntranceClearance() {
		Vehicle bus = new Vehicle(Vehicle.EBUS, 0, 12);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		assertTrue(bus.enterNetwork(road, lane));
		assertX(12, bus.getCurrentCoord());
		assertEquals(0, car.entranceGap(lane));
		assertFalse(car.enterNetwork(road, lane));
		bus.updateCoordByDx(6);
		assertTrue(car.enterNetwork(road, lane));
		assertSame(bus, car.leading());
		assertEquals(1, car.gapDistance(bus), EPS);
		assertEquals(2, road.getVehicleNum());
	}

	@Test
	void departureUsesLogicalProgressOnScaledGeometryAndRejectsShortLanes() {
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		lane.setLength(4);
		assertFalse(car.enterNetwork(road, lane));
		assertNull(lane.firstVehicle());
		lane.setLength(50);
		assertTrue(car.enterNetwork(road, lane));
		assertEquals(45, car.getDistanceToNextJunction());
		assertX(10, car.getFrontCoord());
		car.updateCoordByDx(2);
		assertX(14, car.getFrontCoord());
		assertEquals(43, car.getDistanceToNextJunction(), EPS);
	}

	@Test
	void gradeChangesUseTheSameArcLengthForPlacementAndMotion() {
		// 2 m level, a 5 m ramp (4 m horizontal, 3 m vertical), then 93 m level.
		lane.setCoords(new Coordinate[] { at(0, 0), at(2, 0),
				new Coordinate(at(6, 0).x, 0, 3), new Coordinate(at(99, 0).x, 0, 3) });
		lane.setGeometricLength(100);
		lane.setSegmentSlopes(new double[] { 0, 0.75, 0 });
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		assertTrue(car.enterNetwork(road, lane));
		assertX(4.4, car.getFrontCoord());
		assertEquals(1.8, car.getFrontCoord().z, EPS);
		assertTrue(car.getFrontCoord().equals3D(car.getpreviousEpochCoord()));
		assertEquals(0.3, car.getCenterCoord().z, EPS);
		assertEquals(5, ContextCreator.getCityContext().getDistance(car.getFrontCoord(), car.getRearCoord()), EPS);
		car.updateCoordByDx(3);
		assertX(7, car.getFrontCoord());
		assertEquals(3, car.getFrontCoord().z, EPS);
		assertEquals(92, car.getDistanceToNextJunction(), EPS);
	}

	@Test
	void recoveryCommitsOnlyAfterTheDeparturePoseIsValid() {
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		car.restoreRecoveryState(road, 0, -1, 0, -1);
		car.setCurrentCoord(road.getStartCoord());
		road.addVehicleToPendingQueue(car);
		var coords = lane.getCoords();
		lane.setCoords(new Coordinate[] { at(0, 0), at(0, 0) });
		assertFalse(car.enterNetwork(road, lane));
		assertFalse(car.isOnRoad());
		assertTrue(car.hasPendingRecovery());
		assertTrue(ContextCreator.getRoadContext().isEnteringVehicleRegistered(road, car));
		assertX(0, car.getCurrentCoord());
		lane.setCoords(coords);
		assertTrue(car.enterNetwork(road, lane));
		assertFalse(car.hasPendingRecovery());
		assertFalse(ContextCreator.getRoadContext().hasEnteringVehicleRegistration(car));
		assertX(5, car.getCurrentCoord());
	}

	@Test
	void controlledDepartureUsesReportedFrontAndLeaderLength() {
		road.setControlType(Road.COSIM);
		Vehicle bus = new Vehicle(Vehicle.EBUS, 0, 12);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		assertTrue(bus.enterNetworkByControl(road, lane));
		assertX(12, bus.getFrontCoord());
		assertFalse(car.enterNetworkByControl(road, lane));
		bus.synchronizeAuthoritativeCoSimObservation(null, null, null, at(20, 0), 90, 1);
		assertX(20, bus.getFrontCoord());
		assertTrue(car.enterNetworkByControl(road, lane));
		assertX(5, car.getFrontCoord());
	}

	/** A 9.9 m lane with two exits, each behind a 2 m connector. */
	private void shortenLaneWithTwoExits() {
		lane.setCoords(new Coordinate[] { at(90.1, 0), at(95, 0), at(100, 0) });
		lane.setLength(9.9);
		makeDownstreamRoad(100);
		Road turn = new Road(30, 100);
		ContextCreator.getRoadContext().put(turn.getID(), turn);
		turn.setCoords(addLane(turn, 301, 102, 0, 100).getCoords());
		turn.setUpStreamJunction(1);
		ContextCreator.getJunctionContext().get(1).addDownStreamRoad(turn.getID());
		road.addDownStreamRoad(turn.getID());
		lane.addDownStreamLane(301);
		ContextCreator.getRoadContext().rebuildConnectorTopology();
	}

	@ParameterizedTest
	@CsvSource({"201, false", "301, true"})
	void queuedCarWaitsWhileALeavingCarsRearIsStillOnTheLane(int exit, boolean controlled) {
		shortenLaneWithTwoExits();
		Lane receiving = ContextCreator.getLaneContext().get(exit);
		Vehicle leaving = approaching(new Vehicle(Vehicle.GV, 0, 5.5), lane, receiving.getRoad(), 0);
		assertTrue(leaving.executeRoadTransition(receiving, receiving.getRoad()));
		double connector = leaving.getLane().getLength();
		assertNull(lane.lastVehicle());
		if (controlled) road.setControlType(Road.COSIM);
		Vehicle queued = new Vehicle(Vehicle.GV, 0, 5.5);
		BooleanSupplier enter = () -> controlled ? queued.enterNetworkByControl(road, lane)
				: queued.enterNetwork(road, lane);
		assertEquals(4.4, queued.entranceGap(lane), EPS);
		assertFalse(enter.getAsBoolean(), "the leaving car is on the connector");
		leaving.updateCoordByDx(10);
		assertTrue(leaving.changeRoad());
		assertSame(receiving, leaving.getLane());
		assertEquals(4.4 + connector, queued.entranceGap(lane), EPS);
		assertFalse(enter.getAsBoolean(), "its rear reaches back over the connector");
		leaving.updateCoordByDx(0.3);
		assertTrue(enter.getAsBoolean(), "1.2 vehicle lengths are free");
		assertEquals(1.2, ContextCreator.getCityContext().getDistance(
				queued.getFrontCoord(), leaving.getRearCoord()), 1e-2);
	}

	@Test
	void queuedCarUsesTheReportedPoseOfALeavingCoSimCar() {
		shortenLaneWithTwoExits();
		Lane receiving = ContextCreator.getLaneContext().get(201);
		Vehicle leaving = approaching(new Vehicle(Vehicle.GV, 0, 5.5), lane, receiving.getRoad(), 0);
		assertTrue(leaving.executeRoadTransition(receiving, receiving.getRoad()));
		leaving.getRoad().setControlType(Road.COSIM);
		Vehicle queued = new Vehicle(Vehicle.GV, 0, 5.5);
		leaving.synchronizeAuthoritativeCoSimObservation(null, null, null, at(101.5, 0), 90, 1);
		assertFalse(queued.enterNetwork(road, lane));
		leaving.synchronizeAuthoritativeCoSimObservation(null, null, null, at(102.5, 0), 90, 1);
		assertTrue(queued.enterNetwork(road, lane));
	}

	// Before, a car starting from rest faced 29 degrees off its lane after one step.
	@ParameterizedTest
	@CsvSource({"0, 3", "1, 0", "15, 0"})
	void changingCarKeepsItsRearBetweenTheLaneCenters(double speed, double acceleration) {
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		Lane target = addLane(road, 102, 0, 3.5, 100);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5.5);
		car.setState(Vehicle.PRIVATE_TRIP);
		assertTrue(car.enterNetwork(road, lane));
		car.setSpeed(speed);
		assertTrue(car.changeLane(target));
		double largestTurn = 0;
		for (int step = 1; car.isLaneChanging(); step++) {
			car.controlVehicleAcc(acceleration);
			car.calcAccState();
			car.move();
			double turn = 90 - car.getBearing();
			if (step == 1) assertEquals(0, turn, 1, "first step");
			double rear = car.getRearCoord().y * METERS_PER_DEGREE;
			assertTrue(rear > -0.01 && rear < 3.51, "rear at " + rear + " m in step " + step);
			largestTurn = Math.max(largestTurn, turn);
		}
		assertTrue(largestTurn > 5, "the car still turns toward the target lane");
		assertEquals(90, car.getBearing(), EPS);
	}

	@Test
	void gapsUseBumpersOnTheProjectedLaneAndTeleportKeepsExplicitDistance() {
		Lane target = addLane(road, 102, 0, 3.5, 80);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		road.teleportVehicle(car, lane, 60);
		assertX(40, car.getFrontCoord());
		double projected = car.distanceInNewLane(target);
		assertEquals(48, projected, EPS);
		assertEquals(27, car.lagGap(null, projected), EPS);
		Vehicle leader = new Vehicle(Vehicle.EBUS, 0, 12);
		Vehicle follower = new Vehicle(Vehicle.GV, 0, 4);
		road.teleportVehicle(leader, target, 28);
		road.teleportVehicle(follower, target, 58);
		assertEquals(8, car.leadGap(leader, projected), EPS);
		assertEquals(5, car.lagGap(follower, projected), EPS);
		assertTrue(car.changeLane(target));
		assertEquals(projected, car.getLaneChangeReservedDistance(target), EPS);
		assertEquals(8, car.gapDistance(leader), EPS);
	}

	// Before, a standing car slid 3.5 m sideways into the next lane.
	@Test
	void standingCarStaysInItsLaneUntilItDrives() {
		Lane target = addLane(road, 102, 0, 3.5, 100);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		car.setState(Vehicle.PRIVATE_TRIP);
		assertTrue(car.enterNetwork(road, lane));
		assertTrue(car.changeLane(target));
		assertFalse(new Vehicle(Vehicle.GV, 0, 5).enterNetwork(road, target));
		Coordinate start = car.getCurrentCoord();
		for (int i = 0; i < 100; i++) {
			car.move();
			assertTrue(start.equals3D(car.getCurrentCoord()));
			assertEquals(90, car.getBearing(), EPS);
			assertEquals(90, car.getSnapshotBearing(start.x, start.y, car.getCurrentCoord()), EPS);
		}
		finishManeuver(car, target);
		assertEquals(3.5, car.getFrontCoord().y * METERS_PER_DEGREE, EPS);
		assertEquals(90, car.getBearing(), EPS);
	}

	@Test
	void stoppedLaneChangeKeepsItsPoseAndReservationAcrossReload() throws Exception {
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		installVehicleContext();
		Lane target = addLane(road, 102, 0, 3.5, 100);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5.5);
		car.setState(Vehicle.PRIVATE_TRIP);
		road.teleportVehicle(car, lane, 60);
		assertTrue(car.changeLane(target));
		car.setSpeed(2);
		for (int i = 0; i < 10; i++) car.move();
		Coordinate stop = car.getCurrentCoord();
		double bearing = car.getBearing();
		assertEquals(1.75, stop.y * METERS_PER_DEGREE, 0.1);
		assertTrue(bearing > 70 && bearing < 80, "bearing " + bearing);
		car.setSpeed(0);
		for (int i = 0; i < 100; i++) {
			car.move();
			assertTrue(stop.equals3D(car.getCurrentCoord()));
			assertEquals(bearing, car.getBearing(), EPS);
		}

		assertTrue(car.isLaneChanging());
		var saved = SnapshotUtil.snapshotVehicle(car);
		double remaining = car.getDistanceToNextJunction();
		car.leaveNetwork();
		assertEquals(0, lane.nVehiclesAfterLaneChanges());
		assertEquals(0, target.nVehiclesAfterLaneChanges());

		// Loading first places the car straight in its source lane, without a reservation.
		Vehicle loaded = new Vehicle(Vehicle.GV, 0, 5.5);
		loaded.setState(Vehicle.PRIVATE_TRIP);
		road.teleportVehicle(loaded, lane, remaining);
		assertEquals(90, loaded.getBearing(), EPS);
		assertEquals(1, lane.nVehiclesAfterLaneChanges());
		var load = SnapshotUtil.class.getDeclaredMethod("restoreLaneChangeStates", ArrayList.class, HashMap.class);
		load.setAccessible(true);
		load.invoke(null, new ArrayList<>(List.of(saved)), new HashMap<>(java.util.Map.of(car.getID(), loaded)));
		assertEquals(0, ContextCreator.getCityContext().getDistance(stop, loaded.getCurrentCoord()), 1e-3);
		assertEquals(bearing, loaded.getBearing(), EPS);
		assertEquals(1, lane.nVehicles());
		assertEquals(0, lane.nVehiclesAfterLaneChanges());
		assertEquals(1, target.nVehiclesAfterLaneChanges());
		finishManeuver(loaded, target);
		assertEquals(0, lane.nVehiclesAfterLaneChanges());
		assertEquals(1, target.nVehiclesAfterLaneChanges());
	}

	@ParameterizedTest
	@CsvSource({"0.6", "15"})
	void laneChangeTakesBothRoadAndTime(double speed) {
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		Lane target = addLane(road, 102, 0, 3.5, 100);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5.5);
		car.setState(Vehicle.PRIVATE_TRIP);
		road.teleportVehicle(car, lane, 90);
		assertTrue(car.changeLane(target));
		while (car.isLaneChanging()) {
			car.setSpeed(speed);
			moveWithoutSliding(car);
		}
		double curve = Math.sqrt(3.5 * (4 * 5.5 - 3.5)); // turning radius of one car length
		assertEquals(Math.max(curve, 3.5 * speed), 90 - car.getDistanceToNextJunction(), speed * 0.2 + EPS);
	}

	@Test
	void requiredChangesShareTheRoadThatIsLeft() {
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		ParallelLanes pair = parallelLanes();
		Lane outer = addLane(road, 103, 0, 7, 100);
		outer.getDownStreamLanes().clear();
		pair.adjacent().getDownStreamLanes().clear();
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		Vehicle car = approaching(outer, pair.straight().getRoad(), 14);
		car.assignNextLane();
		installVehicleContext();
		car.setDesiredSpeed(11);
		car.setSpeed(2);
		assertTrue(car.changeLane(pair.adjacent()));
		while (car.isLaneChanging()) {
			car.makeAcceleratingDecision();
			moveWithoutSliding(car);
		}
		assertSame(pair.adjacent(), car.getLane());
		assertEquals(7, car.getDistanceToNextJunction(), 0.5, "half of the road is left for the second change");
		assertTrue(car.changeLane(lane));
		finishManeuver(car, lane);
		assertTrue(car.isInCorrectLane());
	}

	@Test
	void carAtTheStopLineUsesItsOwnLaneInsteadOfSliding() {
		installVehicleContext();
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Road turn = turnAfterStraightLane(pair);
		Vehicle car = approaching(pair.adjacent(), next, 0.5);
		car.setRoadPath(new ArrayList<>(List.of(road, next, turn)));
		car.assignNextLane();
		assertSame(pair.straight(), car.getNextLane(), "only this lane feeds the following turn directly");
		assertFalse(car.changeLane(lane), "no road left to steer across");
		car.move();
		assertTrue(car.performDeferredRoadRecovery(new java.util.HashMap<>()));
		assertSame(pair.otherStraight(), car.getNextLane());
		assertTrue(car.isInCorrectLane());
	}

	@Test
	void olderCheckpointAtTheStopLineFinishesItsLaneChange() {
		Lane target = addLane(road, 102, 0, 3.5, 100);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		car.setState(Vehicle.PRIVATE_TRIP);
		road.teleportVehicle(car, lane, 0);
		assertTrue(car.restoreLaneChangeManeuver(target, 1.5, 4, 3.5));
		car.move();
		assertFalse(car.isLaneChanging());
		assertSame(target, car.getLane());
	}

	@Test
	void restoredLaneChangeFollowsItsMotionAtAnySpeed() {
		Lane target = addLane(road, 102, 0, 3.5, 100);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		car.setState(Vehicle.PRIVATE_TRIP);
		road.teleportVehicle(car, lane, 60);
		assertTrue(car.restoreLaneChangeManeuver(target, 1.5, 4, 3.5));
		assertEquals(90, car.getBearing(), EPS);
		car.setSpeed(0.05);
		car.move();
		assertTrue(car.getBearing() > 75 && car.getBearing() < 90);
		assertX(40.025, car.getFrontCoord());
		Coordinate previous = car.getFrontCoord();
		car.setSpeed(10);
		car.move();
		Coordinate front = car.getFrontCoord();
		assertX(45.025, front);
		assertTrue(front.y > previous.y);
		assertTrue(car.getBearing() > 75 && car.getBearing() < 90);
	}

	private Lane connectTo(int length) {
		Lane receiving = makeDownstreamRoad(length);
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		return receiving;
	}

	// Finish adding every source/target lane pair before the connector is cached.
	private Lane makeDownstreamRoad(int length) {
		Road target = new Road(20, length);
		ContextCreator.getRoadContext().put(target.getID(), target);
		Lane receiving = addLane(target, 201, 102, 0, length);
		target.setCoords(receiving.getCoords());
		Junction junction = new Junction(1);
		junction.setCoord(at(101, 0));
		junction.addUpStreamRoad(road.getID());
		junction.addDownStreamRoad(target.getID());
		ContextCreator.getJunctionContext().put(junction.getID(), junction);
		road.setDownStreamJunction(junction.getID());
		target.setUpStreamJunction(junction.getID());
		road.addDownStreamRoad(target.getID());
		return receiving;
	}

	private Vehicle approaching(Lane source, Road target, double remaining) {
		return approaching(new Vehicle(Vehicle.GV, 0, 5), source, target, remaining);
	}

	private Vehicle approaching(Vehicle car, Lane source, Road target, double remaining) {
		road.teleportVehicle(car, source, remaining);
		car.setRoadPath(new ArrayList<>(List.of(road, target)));
		car.setNextRoadDirectly(target);
		return car;
	}

	@Test
	void connectorLookupPreservesDirectionAndIdentityAcrossRebuilds() {
		var roads = ContextCreator.getRoadContext();
		Road next = connectTo(100).getRoad();
		ConnectorRoad connector = roads.getConnector(road, next);
		assertNotNull(connector);
		assertEquals(RoadContext.movementKey(road.getID(), next.getID()), connector.getMovementKey());
		assertNull(roads.getConnector(next, road));
		roads.rebuildConnectorTopology();
		assertSame(connector, roads.getConnector(road.getID(), next.getID()));
		assertSame(connector, roads.getConnector(connector.getID()));
	}

	@Test
	void sameModelReceivesLiveLeadersOutsideMovementAndPublishedLeadersDuringMovement() {
		installVehicleContext();
		Lane receiving = connectTo(100);
		Road next = receiving.getRoad();
		var seen = new ArrayList<Vehicle.FollowingLeader>();
		var model = new CarFollowingBehavior() {
			@Override public String name() { return "RECORDER"; }
			@Override public double acceleration(Vehicle ego, Vehicle.FollowingLeader leader) {
				seen.add(leader);
				return 0;
			}
		};
		Vehicle car = approaching(new Vehicle(Vehicle.GV, 0, 5) {
			@Override protected CarFollowingBehavior carFollowing() { return model; }
		}, lane, next, 12);
		car.setState(Vehicle.PRIVATE_TRIP);
		car.makeAcceleratingDecision();
		Vehicle front = new Vehicle(Vehicle.GV, 0, 5);
		next.teleportVehicle(front, receiving, 80);
		front.setSpeed(3);
		road.stepPart1();
		next.stepPart1();
		double gap = car.gapDistance(front);
		front.setSpeed(8);
		car.makeAcceleratingDecision();
		road.stepPart2();

		assertEquals(3, seen.size());
		assertNull(seen.get(0));
		assertEquals(8, seen.get(1).speed(), EPS);
		assertEquals(3, seen.get(2).speed(), EPS);
		assertEquals(gap, seen.get(1).gap(), EPS);
		assertEquals(gap, seen.get(2).gap(), EPS);
	}

	@Test
	void followsConnectorOccupantBeforeReceivingLaneAndAcrossTheHandoff() {
		Lane receiving = connectTo(100);
		Road next = receiving.getRoad();
		Vehicle first = new Vehicle(Vehicle.GV, 0, 5);
		next.teleportVehicle(first, receiving, 75);
		Vehicle middle = approaching(lane, next, 0);
		assertTrue(middle.executeRoadTransition(receiving, next));
		Vehicle car = approaching(lane, next, 15);
		assertSame(middle, car.vehicleAhead());
		assertEquals(10, car.gapDistance(middle), EPS);
		assertSame(first, middle.vehicleAhead());
		double length = middle.getLane().getLength();
		assertEquals(length + 20, middle.gapDistance(first), EPS);
		middle.updateCoordByDx(10);
		assertTrue(middle.changeRoad());
		assertSame(middle, car.vehicleAhead());
		assertEquals(10 + length, car.gapDistance(middle), EPS);
	}

	@Test
	void previewsOnlyTheSelectedLaneAndHonorsItsReservations() {
		Lane receiving = connectTo(100);
		Road next = receiving.getRoad();
		Lane parallel = addLane(next, 202, 102, 3.5, 100);
		Vehicle car = approaching(lane, next, 12);
		Vehicle adjacent = new Vehicle(Vehicle.GV, 0, 5);
		next.teleportVehicle(adjacent, parallel, 87);
		assertNull(car.vehicleAhead());
		assertTrue(adjacent.changeLane(receiving));
		assertSame(adjacent, car.vehicleAhead());
		ConnectorRoad via = ContextCreator.getRoadContext().getConnector(road, next);
		assertEquals(12 + via.getPathLength(via.getPath(lane, receiving)) + 13 - 5,
				car.gapDistance(adjacent), EPS);
	}

	@Test
	void emptyOrStaleRouteDoesNotFollowAnUnrelatedSuccessor() {
		Lane receiving = connectTo(100);
		Road next = receiving.getRoad();
		Vehicle lead = new Vehicle(Vehicle.GV, 0, 5);
		next.teleportVehicle(lead, receiving, 85);
		Vehicle car = approaching(lane, next, 7);
		car.setNextRoadDirectly(null);
		assertNull(car.vehicleAhead());
		car.setNextRoadDirectly(next);
		car.setRoadPath(new ArrayList<>(List.of(road, new Road(30, 100))));
		assertNull(car.vehicleAhead());
	}

	private record ParallelLanes(Lane adjacent, Lane straight, Lane otherStraight) {}

	private ParallelLanes parallelLanes() {
		Lane straight = makeDownstreamRoad(100);
		Lane adjacent = addLane(road, 102, 0, 3.5, 100);
		Lane otherStraight = addLane(straight.getRoad(), 202, 102, 3.5, 100);
		adjacent.getDownStreamLanes().clear();
		adjacent.addDownStreamLane(otherStraight.getID());
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		return new ParallelLanes(adjacent, straight, otherStraight);
	}

	private void finishManeuver(Vehicle car, Lane expected) {
		assertTrue(car.isLaneChanging());
		for (int i = 0; i < 100 && car.isLaneChanging(); i++) {
			car.setSpeed(3);
			car.move();
		}
		assertFalse(car.isLaneChanging());
		assertSame(expected, car.getLane());
	}

	// The normal S-curve of a car crosses the lanes at up to 33 degrees.
	private void moveWithoutSliding(Vehicle car) {
		Coordinate before = car.getCurrentCoord();
		car.move();
		double forward = (car.getCurrentCoord().x - before.x) * METERS_PER_DEGREE;
		double sideways = (car.getCurrentCoord().y - before.y) * METERS_PER_DEGREE;
		assertTrue(forward > 0 && sideways <= 0.7 * forward, sideways + " m sideways in " + forward + " m");
	}

	// As in a real departure, the first turn becomes known only during admission.
	private Vehicle departingFor(Road destination) {
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5) {
			@Override public void rerouteAndSetNextRoad() {
				assertTrue(updateRoute(new ArrayList<>(List.of(getRoad(), destination))));
			}
		};
		car.setDestRoad(destination);
		return car;
	}

	private Lane addTurnLane(int length) {
		Road turn = new Road(30, 100);
		ContextCreator.getRoadContext().put(turn.getID(), turn);
		Lane exit = addLane(turn, 301, 102, 3.5, 100);
		road.addDownStreamRoad(turn.getID());
		Lane adjacent = addLane(road, 102, 0, 3.5, length);
		adjacent.getDownStreamLanes().clear();
		adjacent.addDownStreamLane(exit.getID());
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		return adjacent;
	}

	@Test
	void simultaneousDeparturesTakeTheirOwnTurnsWithoutSwappingLanes() {
		Road straight = makeDownstreamRoad(100).getRoad();
		Lane adjacent = addTurnLane(36);
		Vehicle turning = departingFor(ContextCreator.getRoadContext().get(30));
		Vehicle through = departingFor(straight);
		assertTrue(turning.enterNetwork(road));
		assertSame(adjacent, turning.getLane());
		assertTrue(turning.isInCorrectLane());
		assertEquals(31, turning.getDistanceToNextJunction(), EPS);
		assertEquals(131, turning.getDistToTravel(), EPS);
		assertEquals(3.5, turning.getFrontCoord().y * METERS_PER_DEGREE, EPS);
		assertTrue(turning.getCurrentCoord().equals3D(turning.getpreviousEpochCoord()));
		assertTrue(through.enterNetwork(road));
		assertSame(lane, through.getLane());
		assertTrue(through.isInCorrectLane());
		assertSame(through, lane.firstVehicle());
		assertSame(turning, adjacent.firstVehicle());
		assertSame(turning, road.firstVehicle());
		assertSame(through, road.lastVehicle());
		assertEquals(1, lane.nVehicles());
		assertEquals(1, adjacent.nVehicles());
	}

	@Test
	void turnPreferenceDoesNotOverrideAnOccupiedEntranceOrAnExplicitLane() {
		makeDownstreamRoad(100);
		Lane adjacent = addTurnLane(36);
		Road turn = ContextCreator.getRoadContext().get(30);
		Vehicle controlled = departingFor(turn);
		assertTrue(controlled.enterNetworkByControl(road, lane));
		assertSame(lane, controlled.getLane());
		controlled.leaveNetwork();
		Vehicle explicit = departingFor(turn);
		assertTrue(explicit.enterNetwork(road, lane));
		assertSame(lane, explicit.getLane());
		explicit.leaveNetwork();
		Vehicle blocker = new Vehicle(Vehicle.GV, 0, 5);
		assertTrue(blocker.enterNetwork(road, adjacent));
		Vehicle car = departingFor(turn);
		assertTrue(car.enterNetwork(road));
		assertSame(lane, car.getLane());
		assertSame(blocker, adjacent.firstVehicle());
		assertFalse(car.isInCorrectLane());
		new AhmedLaneChanging().decide(car);
		assertFalse(car.isLaneChanging(), "the two vehicles overlap at the entrance");
	}

	// Next to each other on the short road, the two cars could not exchange lanes.
	@ParameterizedTest
	@CsvSource({"12, false", "100, true"})
	void departureOnAShortRoadLeavesALaneToTheCarThatHasToChangeIntoIt(int length, boolean entersBesideIt) {
		Road next = makeDownstreamRoad(100).getRoad();
		Lane adjacent = addTurnLane(length);
		lane.setLength(length);
		Vehicle blocker = new Vehicle(Vehicle.GV, 0, 5);
		assertTrue(blocker.enterNetwork(road, adjacent));
		Vehicle turning = departingFor(ContextCreator.getRoadContext().get(30));
		assertTrue(turning.enterNetwork(road));
		assertSame(lane, turning.getLane(), "the turn lane is occupied");
		blocker.leaveNetwork();
		Vehicle straight = departingFor(next);
		assertEquals(entersBesideIt, straight.enterNetwork(road));
		if (!entersBesideIt) {
			turning.leaveNetwork();
			assertTrue(straight.enterNetwork(road));
			assertSame(lane, straight.getLane());
		}
	}

	@Test
	void firstQuarterPassingRequiresAnAccessibleExit() {
		ParallelLanes pair = parallelLanes();
		road.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), lane, 65);
		Vehicle car = approaching(lane, pair.straight().getRoad(), 85);
		car.assignNextLane();
		Lane passing = pair.adjacent();
		passing.getDownStreamLanes().clear();
		AhmedLaneChanging model = new AhmedLaneChanging();
		try {
			GlobalVariables.LANE_CHANGING_PROB_PART1 = 1;
			model.decide(car);
			assertFalse(car.isLaneChanging(), "the empty lane has no exit");
			passing.addDownStreamLane(pair.straight().getID());
			ContextCreator.getRoadContext().rebuildConnectorTopology();
			LaneAccessControl.configure(pair.straight().getID(), LaneAccessControl.BUS, List.of(), 0);
			model.decide(car);
			assertFalse(car.isLaneChanging(), "the exit is restricted");
			LaneAccessControl.configure(pair.straight().getID(), LaneAccessControl.ALL, List.of(), 0);
			model.decide(car);
			finishManeuver(car, passing);
			assertTrue(car.isInCorrectLane());
		} finally {
			LaneAccessControl.reset();
		}
	}

	@Test
	void keepingRightPreservesThePreparedTurn() {
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Vehicle car = approaching(pair.adjacent(), next, 85);
		car.setRoadPath(new ArrayList<>(List.of(road, next, turnAfterStraightLane(pair))));
		pair.straight().getDownStreamLanes().remove(Integer.valueOf(301));
		pair.otherStraight().addDownStreamLane(301);
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		car.assignNextLane();
		car.setDesiredSpeed(10);
		Lc2013LaneChanging model = new Lc2013LaneChanging();
		double keepRight = GlobalVariables.LC2013_KEEP_RIGHT_PARAM;
		double acceptance = GlobalVariables.LC2013_KEEP_RIGHT_ACCEPTANCE_TIME;
		try {
			GlobalVariables.LC2013_KEEP_RIGHT_PARAM = 1;
			GlobalVariables.LC2013_KEEP_RIGHT_ACCEPTANCE_TIME = 0;
			for (int i = 0; i < 12; i++) model.decide(car);
			assertFalse(car.isLaneChanging(), "only the selected downstream lane feeds the turn");
			lane.addDownStreamLane(pair.otherStraight().getID());
			ContextCreator.getRoadContext().rebuildConnectorTopology();
			for (int i = 0; i < 12 && !car.isLaneChanging(); i++) model.decide(car);
			finishManeuver(car, lane);
			assertSame(pair.otherStraight(), car.getNextLane());
		} finally {
			GlobalVariables.LC2013_KEEP_RIGHT_PARAM = keepRight;
			GlobalVariables.LC2013_KEEP_RIGHT_ACCEPTANCE_TIME = acceptance;
		}
	}

	@Test
	void requiredChangesCanStartEarlyAndCrossAnIntermediateLane() {
		ParallelLanes pair = parallelLanes();
		Lane outer = addLane(road, 103, 0, 7, 100);
		outer.getDownStreamLanes().clear();
		pair.adjacent().getDownStreamLanes().clear();
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		Vehicle car = approaching(outer, pair.straight().getRoad(), 85);
		car.getNextRoad().setSpeedLimit(6); // slow enough to find a gap there as well
		car.assignNextLane();
		AhmedLaneChanging model = new AhmedLaneChanging();
		car.setSpeed(2);
		model.decide(car);
		assertFalse(car.isLaneChanging(), "the turn is still far away at this speed");
		car.setSpeed(10);
		model.decide(car);
		finishManeuver(car, pair.adjacent());
		assertFalse(car.isInCorrectLane());
		car.setSpeed(15);
		model.decide(car);
		finishManeuver(car, lane);
		assertTrue(car.isInCorrectLane());
	}

	@Test
	void temporaryPassingNeedsTimeToReturnAndAnAccessibleExit() {
		Road next = makeDownstreamRoad(100).getRoad();
		Lane passing = addTurnLane(36);
		Vehicle car = approaching(lane, next, 85);
		car.assignNextLane();
		passing.setSpeed(10);
		assertFalse(car.canChangeLaneVoluntarily(passing, true), "a stopped car could accelerate");
		passing.setSpeed(2);
		assertTrue(car.canChangeLaneVoluntarily(passing, true));
		assertFalse(car.canChangeLaneVoluntarily(passing, false));
		car.setSpeed(10);
		assertFalse(car.canChangeLaneVoluntarily(passing, true));
		car.setSpeed(0);
		try {
			LaneAccessControl.configure(301, LaneAccessControl.BUS, List.of(), 0);
			assertFalse(car.canChangeLaneVoluntarily(passing, true));
		} finally {
			LaneAccessControl.reset();
		}
	}

	@Test
	void ahmedCanPassInATurnLaneAndReturnBeforeTheJunction() {
		Road straight = makeDownstreamRoad(100).getRoad();
		Lane passing = addTurnLane(100);
		passing.setSpeed(10);
		road.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), lane, 65);
		Vehicle car = approaching(lane, straight, 85);
		car.assignNextLane();
		AhmedLaneChanging model = new AhmedLaneChanging();
		GlobalVariables.LANE_CHANGING_PROB_PART1 = 1;
		model.decide(car);
		finishManeuver(car, passing);
		assertFalse(car.isInCorrectLane());
		assertSame(straight, car.getNextRoad());
		car.updateCoordByDx(45);
		car.setSpeed(0);
		model.decide(car);
		finishManeuver(car, lane);
		assertTrue(car.isInCorrectLane());
		assertEquals(List.of(road, straight), car.getRoadPath());
	}

	private void queueAhead(Lane target, int vehicles) {
		for (int i = 0; i < vehicles; i++) road.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), target, 65 - 10 * i);
	}

	// The counts leave out the deciding car, which would otherwise swing between two equal lanes.
	@ParameterizedTest
	@CsvSource({"2, 1, true", "3, 3, false", "1, 2, false"})
	void ahmedLeavesTheRequiredLaneOnlyForFewerVehicles(int here, int there, boolean changes) {
		ParallelLanes pair = parallelLanes();
		queueAhead(lane, here);
		queueAhead(pair.adjacent(), there);
		Vehicle car = approaching(lane, pair.straight().getRoad(), 85);
		car.assignNextLane();
		assertTrue(car.isInCorrectLane());
		AhmedLaneChanging model = new AhmedLaneChanging();
		GlobalVariables.LANE_CHANGING_PROB_PART1 = 1;
		for (int i = 0; i < 20 && !car.isLaneChanging(); i++) model.decide(car);
		assertEquals(changes, car.isLaneChanging());
		if (!changes) return;
		finishManeuver(car, pair.adjacent());
		assertTrue(car.isInCorrectLane());
		for (int i = 0; i < 20; i++) model.decide(car);
		assertFalse(car.isLaneChanging(), "the car must not swing back");
	}

	// Three cars here and one there: the first change makes the lanes equal, so no other car may follow.
	@Test
	void ahmedCountsChangingVehiclesInTheLaneTheyEnter() {
		ParallelLanes pair = parallelLanes();
		Lane other = pair.adjacent();
		queueAhead(lane, 2);
		queueAhead(other, 1);
		Vehicle second = lane.firstVehicle();
		second.setRoadPath(new ArrayList<>(List.of(road, pair.straight().getRoad())));
		second.setNextRoadDirectly(pair.straight().getRoad());
		second.assignNextLane();
		Vehicle car = approaching(lane, pair.straight().getRoad(), 85);
		car.assignNextLane();
		assertTrue(second.changeLane(other));
		assertEquals(3, lane.nVehicles());
		assertEquals(2, lane.nVehiclesAfterLaneChanges());
		assertEquals(1, other.nVehicles());
		assertEquals(2, other.nVehiclesAfterLaneChanges());
		AhmedLaneChanging model = new AhmedLaneChanging();
		GlobalVariables.LANE_CHANGING_PROB_PART1 = 1;
		for (int i = 0; i < 20; i++) model.decide(car);
		assertFalse(car.isLaneChanging(), "the lanes are about to be equal");
		finishManeuver(second, other);
		assertEquals(2, lane.nVehiclesAfterLaneChanges());
		assertEquals(2, other.nVehiclesAfterLaneChanges());
	}

	@Test
	void ahmedStillReturnsToTheRequiredLaneBetweenEqualLanes() {
		Road straight = makeDownstreamRoad(100).getRoad();
		Lane passing = addTurnLane(100);
		queueAhead(lane, 1);
		queueAhead(passing, 1);
		Vehicle car = approaching(passing, straight, 85);
		car.getNextRoad().setSpeedLimit(6); // slow enough to find a gap there as well
		car.assignNextLane();
		assertFalse(car.isInCorrectLane());
		AhmedLaneChanging model = new AhmedLaneChanging();
		GlobalVariables.LANE_CHANGING_PROB_PART1 = 0;
		model.decide(car);
		assertFalse(car.isLaneChanging(), "the change is not required yet");
		GlobalVariables.LANE_CHANGING_PROB_PART1 = 1;
		model.decide(car);
		finishManeuver(car, lane);
		assertTrue(car.isInCorrectLane());
	}

	// Critical gaps from Yang (1997), equations 3.19 and 3.20 with Table C.10, in meters.
	@ParameterizedTest
	@CsvSource({
		"lag,   5, 1.524", "lag,  15, 5.774",
		"lead,  5, 2.164", "lead, 15, 0.914"
	})
	void ahmedOptionalChangesUseThePublishedGaps(String side, double otherSpeed, double critical) {
		ParallelLanes pair = parallelLanes();
		queueAhead(lane, 2);
		Vehicle car = approaching(lane, pair.straight().getRoad(), 85);
		car.assignNextLane();
		car.setSpeed(10);
		GlobalVariables.LANE_CHANGING_PROB_PART1 = 1;
		checkCriticalGap(car, pair.adjacent(), side, otherSpeed, critical);
	}

	// The speed terms fade toward the junction: 42% remain at 45 m and 22% at 30 m.
	// A car that found no gap waits 2.6 m before the junction.
	@ParameterizedTest
	@CsvSource({
		"45, 10, lag,  5, 1.524", "45, 10, lag, 20, 4.465", "45, 10, lead, 5, 1.440",
		"30,  5, lag, 15, 2.868",
		"2.6, 0, lag, 10, 1.534"
	})
	void ahmedRequiredChangesUseThePublishedGaps(double remaining, double speed, String side,
			double otherSpeed, double critical) {
		makeDownstreamRoad(100);
		Lane turnLane = addTurnLane(100);
		Vehicle car = approaching(lane, ContextCreator.getRoadContext().get(30), remaining);
		car.assignNextLane();
		car.setSpeed(speed);
		checkCriticalGap(car, turnLane, side, otherSpeed, critical);
	}

	private void checkCriticalGap(Vehicle car, Lane target, String side, double otherSpeed, double critical) {
		AhmedLaneChanging model = new AhmedLaneChanging();
		int direction = side.equals("lag") ? 1 : -1;
		for (double gap : new double[] {critical - 0.01, critical + 0.01}) {
			Vehicle other = new Vehicle(Vehicle.GV, 0, 5);
			road.teleportVehicle(other, target, car.getDistanceToNextJunction() + direction * (5 + gap));
			other.setSpeed(otherSpeed);
			model.decide(car);
			assertEquals(gap > critical, car.isLaneChanging(), side + " gap of " + gap + " m");
			if (!car.isLaneChanging()) other.leaveNetwork();
		}
	}

	@Test
	void ahmedNosingAddsToTheBrakingForTheVehiclesOwnLeader() {
		makeDownstreamRoad(100);
		Lane turnLane = addTurnLane(100);
		Vehicle car = approaching(lane, ContextCreator.getRoadContext().get(30), 45);
		car.assignNextLane();
		Vehicle lead = new Vehicle(Vehicle.GV, 0, 5);
		Vehicle lag = new Vehicle(Vehicle.GV, 0, 5);
		road.teleportVehicle(lead, turnLane, 39); // each bumper is one meter from the car's
		road.teleportVehicle(lag, turnLane, 51);
		for (Vehicle v : List.of(car, lead, lag)) v.setSpeed(10);
		AhmedLaneChanging model = new AhmedLaneChanging();
		model.decide(car);
		assertFalse(car.isLaneChanging());
		assertTrue(car.laneChange.nosing);
		// Normal braking is 2.04 m/s^2 between 6.1 and 12.2 m/s (Table C.4).
		assertEquals(-2.04, model.limit(car, 1), EPS);
		assertEquals(-2.04, model.limit(lag, 1), EPS);
		assertEquals(1, model.limit(lag, 1), "a request to yield lasts one step");
		model.decide(car);
		assertEquals(-4, model.limit(car, -4), "the car ahead in the current lane still counts");
		assertEquals(-4, model.limit(lag, -4), "the follower still brakes for its own leader");
	}

	// The follower yields only while nosing is feasible (Yang 1997, pages 72 to 75).
	@ParameterizedTest
	@CsvSource({
		"2.6, -2,  0, false", // the car cannot move up, so neither could leave
		"2.6,  3,  5, false", // needs 5.3 m to stop
		"2.6, 10,  5, true",
		"20,  -2,  0, true", // the car can still move up 17.5 m
		"20,   1, 10, false" // needs 24.5 m to stop
	})
	void ahmedFollowerYieldsIfItCanStopBehind(double remaining, double gap, double speed, boolean yields) {
		makeDownstreamRoad(100);
		Lane turnLane = addTurnLane(100);
		Vehicle car = approaching(lane, ContextCreator.getRoadContext().get(30), remaining);
		car.assignNextLane();
		Vehicle lag = new Vehicle(Vehicle.GV, 0, 5);
		road.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), turnLane, remaining - 2.1); // beside the car
		road.teleportVehicle(lag, turnLane, remaining + 5 + gap);
		lag.setSpeed(speed);
		AhmedLaneChanging model = new AhmedLaneChanging();
		model.decide(car);
		assertFalse(car.isLaneChanging());
		model.limit(car, 1);
		assertEquals(yields, model.limit(lag, 1) < 1);
	}

	@Test
	void keepRightCountsAllLanesNeededToReachALaterTurn() {
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Road third = turnAfterStraightLane(pair);
		Road last = new Road(40, 100);
		ContextCreator.getRoadContext().put(last.getID(), last);
		Lane exit = addLane(last, 401, 306, 7, 100);
		Lane outer = addLane(road, 103, 0, 7, 100);
		outer.getDownStreamLanes().clear();
		outer.addDownStreamLane(203);
		Lane receiving = addLane(next, 203, 102, 7, 100);
		receiving.addDownStreamLane(303);
		pair.otherStraight().addDownStreamLane(302);
		addLane(third, 302, 204, 3.5, 100);
		addLane(third, 303, 204, 7, 100).addDownStreamLane(exit.getID());
		third.addDownStreamRoad(last.getID());
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		road.setSpeedLimit(6);
		Vehicle car = approaching(pair.adjacent(), next, 54);
		car.setRoadPath(new ArrayList<>(List.of(road, next, third, last)));
		car.getNextRoad().setSpeedLimit(6); // slow enough to find a gap there as well
		car.assignNextLane();
		car.setSpeed(6);
		car.setDesiredSpeed(6);
		assertTrue(car.canChangeLaneVoluntarily(lane, false));
		// Each of the two right lanes continues 254 m. The left lane reaches
		// the turn. One left change needs 135 m, two would already need 270 m.
		Lc2013LaneChanging model = new Lc2013LaneChanging();
		for (int i = 0; i < 15; i++) model.decide(car);
		assertFalse(car.isLaneChanging());
		// Once the rightmost path reaches the same turn, keeping right is valid.
		ContextCreator.getLaneContext().get(301).addDownStreamLane(exit.getID());
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		for (int i = 0; i < 15 && !car.isLaneChanging(); i++) model.decide(car);
		assertSame(lane, car.getLaneChangeTargetLane());
	}

	@Test
	void lc2013StartsTheRequiredMergeAtTheReferenceDistance() {
		// SUMO 1.18.0, 0.2 s, lane 1 ends at 996 m. A 5 m car with
		// a 2.5 m minimum gap reaches the first urgent step at 113 m.
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		road = new Road(40, 996);
		ContextCreator.getRoadContext().put(road.getID(), road);
		lane = addLane(road, 401, 0, 0, 996);
		road.setCoords(lane.getCoords());
		Lane left = addLane(road, 402, 0, 3.2, 996);
		left.getDownStreamLanes().clear();
		Road next = makeDownstreamRoad(1000).getRoad();
		next.getLane(0).setCoords(new Coordinate[]{at(1000, 0), at(2000, 0)});
		next.setCoords(next.getLane(0).getCoords());
		ContextCreator.getJunctionContext().get(1).setCoord(at(998, 0));
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		road.setSpeedLimit(10);
		Vehicle car = approaching(left, next, 981);
		car.assignNextLane();
		car.setSpeed(10);
		car.setDesiredSpeed(10);
		var model = new Lc2013LaneChanging();
		// The SUMO merge fixture disables the independent keep-right motive.
		double keepRight = GlobalVariables.LC2013_KEEP_RIGHT_PARAM;
		try {
			GlobalVariables.LC2013_KEEP_RIGHT_PARAM = 0;
			for (int i = 0; i < 434; i++) {
				model.decide(car);
				assertFalse(car.isLaneChanging());
				car.updateCoordByDx(2);
				car.setSpeed(10);
			}
			model.decide(car);
			assertEquals(113, car.getDistanceToNextJunction(), EPS);
			assertSame(lane, car.getLaneChangeTargetLane());
		} finally {
			GlobalVariables.LC2013_KEEP_RIGHT_PARAM = keepRight;
		}
	}

	@Test
	void lc2013UsesPhysicalDirectionAndApproachSpeedForStrategicChanges() {
		Road next = makeDownstreamRoad(100).getRoad();
		Lane left = addTurnLane(100);
		Vehicle car = approaching(left, next, 85);
		car.assignNextLane();
		assertSame(lane, car.rightLane());
		assertNull(car.leftLane());
		assertSame(lane, car.tempLane());
		Lc2013LaneChanging model = new Lc2013LaneChanging();
		car.setSpeed(5);
		car.setDesiredSpeed(10);
		model.decide(car);
		assertFalse(car.isLaneChanging(), "85 m exceeds 5 m/s times 10 s plus two vehicle spaces");
		car.setSpeed(8);
		model.decide(car);
		assertSame(lane, car.getLaneChangeTargetLane());
	}

	@Test
	void lc2013GivesOneDriverSpaceWhenTwoVehiclesNeedToExchangeLanes() {
		Road next = makeDownstreamRoad(100).getRoad();
		Lane left = addTurnLane(100);
		Vehicle first = approaching(left, next, 14);
		Vehicle second = approaching(lane, ContextCreator.getRoadContext().get(30), 14);
		first.assignNextLane();
		second.assignNextLane();
		first.setDesiredSpeed(10);
		second.setDesiredSpeed(10);
		assertSame(lane, first.tempLane());
		assertSame(left, second.tempLane());
		Lc2013LaneChanging model = new Lc2013LaneChanging();
		model.prepare(road);
		model.decide(first);
		model.decide(second);
		assertFalse(first.isLaneChanging());
		assertFalse(second.isLaneChanging());
		assertEquals(1, model.limit(first, 1));
		assertEquals(0, model.limit(second, 1));
		first.updateCoordByDx(8);
		first.setSpeed(0);
		model.prepare(road);
		model.decide(first);
		assertSame(lane, first.getLaneChangeTargetLane());
	}

	// With lanes of different lengths, rounding can put each of the two just ahead of or behind the other.
	@ParameterizedTest
	@CsvSource({
		"100, 100, 14, false",
		"100, 99, 14, false", "100, 93, 11.7, true",
		"15, 15, 14.9, false" // no room for the exchange later on this road
	})
	void ahmedLowerIdGoesFirstWhenLevelVehiclesNeedToExchangeLanes(double length, int otherLength,
			double remaining, boolean lowerIdTurns) {
		Road next = makeDownstreamRoad(100).getRoad();
		Lane turnLane = addTurnLane(otherLength);
		lane.setLength(length);
		Road turn = ContextCreator.getRoadContext().get(30);
		Vehicle first = new Vehicle(Vehicle.GV, 0, 5);
		Vehicle second = new Vehicle(Vehicle.GV, 0, 5);
		Vehicle turning = approaching(lowerIdTurns ? first : second, lane, turn, remaining);
		approaching(lowerIdTurns ? second : first, turnLane, next, turning.distanceInNewLane(turnLane));
		AhmedLaneChanging model = new AhmedLaneChanging();
		for (Vehicle car : List.of(first, second)) {
			car.assignNextLane();
			car.setSpeed(3);
		}
		model.decide(first);
		model.decide(second);
		assertTrue(model.limit(second, 1) < 0);
		assertEquals(1, model.limit(first, 1));
		first.updateCoordByDx(8);
		first.setSpeed(0);
		second.setSpeed(0);
		model.decide(first);
		assertTrue(first.isLaneChanging());
	}

	@Test
	void lc2013DoesNotStopThroughTrafficBesideAnImmovableMerger() {
		Road next = makeDownstreamRoad(100).getRoad();
		Lane left = addTurnLane(100);
		Vehicle merging = approaching(left, next, 2.6);
		Vehicle through = approaching(lane, next, 7.59);
		merging.assignNextLane();
		through.assignNextLane();
		Lc2013LaneChanging model = new Lc2013LaneChanging();
		model.prepare(road);
		model.decide(merging);
		assertFalse(merging.isLaneChanging());
		assertSame(through, merging.lagVehicle(lane, 2.6));
		assertEquals(1, model.limit(through, 1));
	}

	@Test
	void lc2013AccumulatesSpeedGainOverTimeAndRestoresItAfterReload() {
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		ParallelLanes pair = parallelLanes();
		road.setSpeedLimit(10);
		Vehicle ahead = new Vehicle(Vehicle.GV, 0, 5);
		road.teleportVehicle(ahead, lane, 75);
		Vehicle car = approaching(lane, pair.straight().getRoad(), 85);
		car.assignNextLane();
		car.setDesiredSpeed(10);
		assertSame(pair.adjacent(), car.leftLane());
		assertNull(car.rightLane());
		Lc2013LaneChanging model = new Lc2013LaneChanging();
		model.decide(car);
		assertFalse(car.isLaneChanging());
		assertTrue(car.laneChange.speedGainLeft > 0);
		assertEquals(0, car.laneChange.speedGainRight);
		var state = new java.util.HashMap<String, Object>();
		car.saveDrivingState(state);
		car.laneChange.leaveRoad();
		assertEquals(0, car.laneChange.speedGainLeft);
		car.restoreDrivingState(state);
		model.decide(car);
		ahead.updateCoordByDx(10); // leaves the road needed to pull out
		finishManeuver(car, pair.adjacent());
		assertEquals(0, car.laneChange.speedGainLeft);
	}

	// Even a difference of 1e-12 m can turn a later decision around, see Wiedemann74CarFollowing.
	@ParameterizedTest
	@CsvSource({"3, false", "31, false", "31, true"})
	void restoredCarMovesExactlyLikeTheSavedOne(int steps, boolean stopAtAWaypoint) {
		lane.setCoords(new Coordinate[] { at(0, 0), at(21.7, 5.3), at(48.1, 2.9), at(73.3, 8.7), at(100, 0) });
		lane.setLength(100);
		Vehicle saved = new Vehicle(Vehicle.GV, 0, 5);
		road.teleportVehicle(saved, lane, 100);
		for (int i = 0; i < steps; i++) saved.updateCoordByDx(1.37);
		var state = new HashMap<String, Object>();
		saved.saveDrivingState(state);
		if (stopAtAWaypoint) { // a step that ends less than a millimeter before it goes all the way
			saved.updateCoordByDx((double) state.get("nextDistance") - 5e-4);
			saved.saveDrivingState(state);
		}
		double distance = saved.getDistanceToNextJunction();
		List<List<Double>> trajectories = new ArrayList<>();
		for (boolean restored : new boolean[] {false, true}) {
			Vehicle car = saved;
			if (restored) {
				saved.removeFromCurrentLane();
				saved.removeFromCurrentRoad();
				car = new Vehicle(Vehicle.GV, 0, 5);
				road.teleportVehicle(car, lane, distance);
				car.restoreDrivingState(state);
			}
			List<Double> trajectory = new ArrayList<>();
			for (int i = 0; i < 200 && car.getDistanceToNextJunction() > 0; i++) {
				car.updateCoordByDx(0.83);
				trajectory.add(car.getDistanceToNextJunction());
			}
			trajectories.add(trajectory);
		}
		assertEquals(trajectories.get(0), trajectories.get(1));
	}

	@Test
	void lc2013SpeedGainCanUseAParallelExitButCannotEnterADeadEnd() {
		ParallelLanes pair = parallelLanes();
		road.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), lane, 65);
		Vehicle car = approaching(lane, pair.straight().getRoad(), 85);
		car.assignNextLane();
		car.setDesiredSpeed(10);
		Lc2013LaneChanging model = new Lc2013LaneChanging();
		double gain = GlobalVariables.LC2013_SPEED_GAIN_PARAM;
		double time = GlobalVariables.LC2013_SPEED_GAIN_REMAIN_TIME;
		double keep = GlobalVariables.LC2013_KEEP_RIGHT_PARAM;
		try {
			GlobalVariables.LC2013_KEEP_RIGHT_PARAM = 0;
			GlobalVariables.LC2013_SPEED_GAIN_PARAM = 10;
			GlobalVariables.LC2013_SPEED_GAIN_REMAIN_TIME = 0;
			pair.adjacent().getDownStreamLanes().clear();
			model.decide(car);
			assertFalse(car.isLaneChanging());
			pair.adjacent().addDownStreamLane(pair.otherStraight().getID());
			model.decide(car);
			finishManeuver(car, pair.adjacent());
			assertSame(pair.otherStraight(), car.getNextLane());
		} finally {
			GlobalVariables.LC2013_KEEP_RIGHT_PARAM = keep;
			GlobalVariables.LC2013_SPEED_GAIN_PARAM = gain;
			GlobalVariables.LC2013_SPEED_GAIN_REMAIN_TIME = time;
		}
	}

	@Test
	void randomFreeSpeedHasARelativeFloorAndStillHonorsRoundaboutCaps() {
		lane.setSpeed(0.54839538);
		assertEquals(0.27419769, lane.getRandomFreeSpeed(-1.091849244), 1e-9);
		assertEquals(0.27419769, lane.getRandomFreeSpeed(-2), 1e-9);
		assertEquals(0.44839538, lane.getRandomFreeSpeed(-0.2), 1e-9);
		lane.setSpeed(0);
		assertEquals(0, lane.getRandomFreeSpeed(-1));
		road.setRoundaboutSpeedCap(2);
		lane.setSpeed(10);
		assertEquals(2, lane.getRandomFreeSpeed(-100));
	}

	@Test
	void desiredSpeedVariationIsConfigurable() {
		double std = GlobalVariables.DESIRED_SPEED_STD;
		assertEquals(0.5, std);
		lane.setSpeed(20);
		try {
			assertEquals(20.5, lane.getRandomFreeSpeed(1), EPS);
			GlobalVariables.DESIRED_SPEED_STD = 2;
			assertEquals(22, lane.getRandomFreeSpeed(1), EPS);
			GlobalVariables.DESIRED_SPEED_STD = 0;
			assertEquals(20, lane.getRandomFreeSpeed(3), EPS);
		} finally {
			GlobalVariables.DESIRED_SPEED_STD = std;
		}
	}

	@Test
	void midManeuverRouteRefreshDoesNotForceAReturnToTheOldLane() {
		installVehicleContext();
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Vehicle car = approaching(lane, next, 60);
		car.assignNextLane();
		assertTrue(car.changeLane(pair.adjacent()));
		car.move();
		assertTrue(car.isLaneChanging());
		List<Road> route = new ArrayList<>(List.of(road, next));
		assertTrue(car.updateRoute(route));
		assertSame(pair.straight(), car.getNextLane());
		finishManeuver(car, pair.adjacent());
		assertSame(pair.otherStraight(), car.getNextLane());
		assertTrue(car.isInCorrectLane());
		assertSame(next, car.getNextRoad());
		assertSame(route, car.getRoadPath());
		assertX(100 - car.getDistanceToNextJunction(), car.getFrontCoord());
	}

	private Road turnAfterStraightLane(ParallelLanes pair) {
		Road next = pair.straight().getRoad();
		Road turn = new Road(30, 100);
		ContextCreator.getRoadContext().put(turn.getID(), turn);
		Lane exit = addLane(turn, 301, 204, 0, 100);
		next.addDownStreamRoad(turn.getID());
		pair.straight().addDownStreamLane(exit.getID());
		return turn;
	}

	private static void setLengths(double length, Lane... lanes) {
		for (Lane each : lanes) each.setLength(length);
	}

	// Only one lane of the next road leads to the turn. A lane change needs 15 m of road.
	@ParameterizedTest
	@CsvSource({
		"100, 100, true", // as early as possible
		"10, 100, false", // no room here
		"100, 10, true",
		"10, 10, true" // no room on either road
	})
	void turnPreparationAvoidsARoadWithoutRoomForIt(double length, double nextLength, boolean onThisRoad) {
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Road turn = turnAfterStraightLane(pair);
		setLengths(length, lane, pair.adjacent());
		setLengths(nextLength, pair.straight(), pair.otherStraight());
		Vehicle car = approaching(pair.adjacent(), next, length);
		car.setRoadPath(new ArrayList<>(List.of(road, next, turn)));
		car.assignNextLane();
		assertSame(onThisRoad ? pair.straight() : pair.otherStraight(), car.getNextLane());
		assertEquals(!onThisRoad, car.isInCorrectLane());
	}

	// The turn is two roads later, and only one lane leads to it. This is New York road 5673363#0 and #1.
	@ParameterizedTest
	@CsvSource({
		"42, 0, true",
		"300, 0, false", // room to change on the next road
		"300, 32, true" // the same road with a queue
	})
	void ahmedPreparesBeforeRoadsWithLittleRoom(double nextLength, int queue, boolean onThisRoad) {
		assumeTrue(Behaviors.laneChanging.looksPastShortRoads());
		assertFalse(new Lc2013LaneChanging().looksPastShortRoads(), "LC2013 has its own look-ahead");
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Road previous = new Road(60, 100);
		Road later = new Road(40, 100);
		Road turn = new Road(50, 100);
		for (Road each : List.of(previous, later, turn)) ContextCreator.getRoadContext().put(each.getID(), each);
		Lane laterStraight = addLane(later, 401, 204, 0, 8);
		Lane laterOther = addLane(later, 402, 204, 3.5, 8);
		pair.straight().addDownStreamLane(laterStraight.getID());
		pair.otherStraight().addDownStreamLane(laterOther.getID());
		laterStraight.addDownStreamLane(addLane(turn, 501, 306, 0, 100).getID());
		setLengths(nextLength, pair.straight(), pair.otherStraight());
		for (int i = 0; i < queue; i++) next.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), pair.straight(), 5 + 9 * i);
		Vehicle car = approaching(pair.adjacent(), next, 90);
		car.setRoadPath(new ArrayList<>(List.of(previous, road, next, later, turn)));
		car.setNextRoad();
		assertSame(onThisRoad ? pair.straight() : pair.otherStraight(), car.getNextLane());
	}

	@ParameterizedTest
	@CsvSource({"8, true", "300, false"})
	void ahmedStartsAtOnceIfTheNextRoadIsTooShortToChangeLater(double nextLength, boolean starts) {
		ParallelLanes pair = parallelLanes();
		pair.adjacent().getDownStreamLanes().clear();
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		setLengths(nextLength, pair.straight(), pair.otherStraight());
		Vehicle car = approaching(pair.adjacent(), pair.straight().getRoad(), 85);
		car.assignNextLane();
		car.setSpeed(2);
		new AhmedLaneChanging().decide(car);
		assertEquals(starts, car.isLaneChanging());
	}

	@ParameterizedTest
	@CsvSource({"100, false", "10, false", "100, true"})
	void blockedTurnPreparationUsesOnlyAccessibleExitsAfterThirtySeconds(double nextLength, boolean restricted) {
		installVehicleContext();
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Road turn = turnAfterStraightLane(pair);
		setLengths(nextLength, pair.straight(), pair.otherStraight());
		double remaining = GlobalVariables.NO_LANECHANGING_LENGTH + 0.1;
		Vehicle car = approaching(pair.adjacent(), next, remaining);
		car.setRoadPath(new ArrayList<>(List.of(road, next, turn)));
		car.assignNextLane();
		assertSame(pair.straight(), car.getNextLane());
		car.restoreStuckState(59, false, 0); // 29.5 seconds at 0.5 s/tick
		car.move();
		ContextCreator.getVehicleContext().executeGlobalTransfers();
		assertSame(pair.straight(), car.getNextLane());
		try {
			if (restricted) LaneAccessControl.configure(pair.otherStraight().getID(), LaneAccessControl.BUS, List.of(), 0);
			car.move();
			ContextCreator.getVehicleContext().executeGlobalTransfers();
			assertSame(pair.adjacent(), car.getLane());
			assertSame(restricted ? pair.straight() : pair.otherStraight(), car.getNextLane());
			assertEquals(!restricted, car.isInCorrectLane());
			assertEquals(List.of(road, next, turn), car.getRoadPath());
			assertFalse(car.getStuckFlag());
		} finally {
			if (restricted) LaneAccessControl.reset();
		}
	}

	@ParameterizedTest
	@CsvSource({"true", "false"})
	void exhaustedPatienceDoesNotCreateAnArrival(boolean hasCheckpoint) {
		installVehicleContext();
		Road next = connectTo(100).getRoad();
		Vehicle car = approaching(lane, next, 1.0);
		ContextCreator.getVehicleContext().registerPrivateGV(42, car);
		car.setDestRoad(next);
		if (hasCheckpoint) car.setLastDeparturableRoad(next);
		car.assignNextLane();
		car.restoreStuckState(GlobalVariables.MAX_ROAD_TRAVERSAL_PATIENCE, true, 0);
		car.move();
		ContextCreator.getVehicleContext().executeGlobalTransfers();
		assertFalse(car.isOnRoad());
		assertFalse(car.isReachDest());
		assertNull(lane.firstVehicle());
		assertEquals(hasCheckpoint, ContextCreator.getRoadContext().isEnteringVehicleRegistered(next, car));
		assertSame(car, ContextCreator.getVehicleContext().getPrivateVehicle(42));
	}

	private static void connectToTheJunction(Road exit) {
		exit.setUpStreamJunction(1);
		ContextCreator.getJunctionContext().get(1).addDownStreamRoad(exit.getID());
		ContextCreator.getRoadContext().rebuildConnectorTopology();
	}

	/** A car that wants to go straight but found no gap, on its last step before patience runs out. */
	private Vehicle stuckInTheTurnLane(double exitLength) {
		installVehicleContext();
		Road straight = makeDownstreamRoad(100).getRoad();
		Lane turnLane = addTurnLane(100);
		Lane exit = ContextCreator.getLaneContext().get(301);
		exit.setCoords(new Coordinate[] { at(102, 3.5), at(102 + exitLength / 2, 3.5), at(102 + exitLength, 3.5) });
		exit.setLength(exitLength);
		exit.getRoad().setCoords(exit.getCoords());
		connectToTheJunction(exit.getRoad());
		Vehicle car = approaching(turnLane, straight, 2.6);
		car.assignNextLane();
		car.setDestRoad(straight);
		car.restoreStuckState(GlobalVariables.MAX_ROAD_TRAVERSAL_PATIENCE - 1, false, 0);
		car.move();
		assertTrue(car.getStuckFlag());
		return car;
	}

	// The exit is shorter than the usual entrance gap of 6 m, or blocked.
	@ParameterizedTest
	@CsvSource({"5.7, false", "100, true"})
	void exhaustedPatienceUsesAnotherExitOfTheLane(double exitLength, boolean blocked) {
		Vehicle car = stuckInTheTurnLane(exitLength);
		Road turn = ContextCreator.getRoadContext().get(30);
		if (blocked) turn.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), turn.getLane(0), exitLength - 3);
		car.setDestRoad(turn);
		// The routing engine is not loaded, so the route comes from the cache.
		var routes = new HashMap<Long, List<Road>>();
		routes.put(((long) turn.getID() << 32) ^ turn.getID(), List.of(turn));
		assertTrue(car.performDeferredRoadRecovery(routes));
		assertTrue(car.isOnRoad());
		assertEquals(List.of(road, turn), car.getRoadPath());
		assertTrue(car.isInCorrectLane());
	}

	// Each of the two cars needs the other one's lane. The first one has the lower ID.
	@ParameterizedTest
	@CsvSource({
		"10, 2.6, 4.4, 0, true, first", // it is in front
		"10, 4.4, 2.6, 0, true, second",
		"10, 2.6, 2.6, 0, true, first", // level
		"10, 2.6, 4.4, 0, false, second", // the car in front has no other route
		// On a longer road only the space that is left counts: 2.6 m, a car of 5 m and the accepted gap of 1.524 m.
		"62, 2.6, 9.0, 0, true, first",
		"62, 2.6, 9.2, 0, true, nobody", // the exchange still fits
		// At this speed the other car needs 1 m to stop with full braking and 1.7 m with normal braking.
		"62, 9.9, 9.9, 2.83, true, first",
		"62, 10.3, 10.3, 2.83, true, nobody"
	})
	void laneExchangeWithoutRoomReroutesTheCarInFrontAtOnce(int length, double distance, double otherDistance,
			double speed, boolean firstHasAnotherRoute, String rerouted) {
		installVehicleContext();
		Road straight = makeDownstreamRoad(100).getRoad();
		Lane turnLane = addTurnLane(length);
		lane.setLength(length);
		Road turn = ContextCreator.getRoadContext().get(30);
		connectToTheJunction(turn);
		Vehicle first = new Vehicle(Vehicle.GV, 0, 5);
		Vehicle second = new Vehicle(Vehicle.GV, 0, 5);
		approaching(first, lane, turn, distance).setDestRoad(straight);
		approaching(second, turnLane, straight, otherDistance).setDestRoad(turn);
		// The routing engine is not loaded, so the routes come from the cache.
		var routes = new HashMap<Long, List<Road>>();
		routes.put(((long) straight.getID() << 32) ^ straight.getID(),
				firstHasAnotherRoute ? List.of(straight) : List.of());
		routes.put(((long) turn.getID() << 32) ^ turn.getID(), List.of(turn));
		List<Vehicle> cars = List.of(first, second);
		for (Vehicle car : cars) {
			car.assignNextLane();
			car.setSpeed(speed);
		}
		// The other car can only take over after the first one has looked for another route.
		for (int tick = 0; tick < (firstHasAnotherRoute ? 1 : 2); tick++) {
			Behaviors.laneChanging.prepare(road);
			for (Vehicle car : cars) car.move();
			for (Vehicle car : cars) car.performDeferredRoadRecovery(routes);
		}
		assertEquals(rerouted.equals("first") ? straight : turn, first.getNextRoad());
		assertEquals(rerouted.equals("second") ? turn : straight, second.getNextRoad());
		assertEquals(rerouted.equals("first"), first.isInCorrectLane());
		assertEquals(rerouted.equals("second"), second.isInCorrectLane());
	}

	// The lane of one car also leads to its next road. It only prepared for the turn after that one.
	@ParameterizedTest
	@CsvSource({"2.6, 4.4", "4.4, 2.6"})
	void carWhoseLaneLeadsToItsNextRoadGivesUpTheExchange(double distance, double otherDistance) {
		installVehicleContext();
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Road later = turnAfterStraightLane(pair);
		Road exit = new Road(40, 100);
		ContextCreator.getRoadContext().put(exit.getID(), exit);
		pair.adjacent().addDownStreamLane(addLane(exit, 401, 102, 7, 100).getID());
		road.addDownStreamRoad(exit.getID());
		connectToTheJunction(exit);
		Vehicle flexible = approaching(pair.adjacent(), next, distance);
		flexible.setRoadPath(new ArrayList<>(List.of(road, next, later)));
		Vehicle bound = approaching(lane, exit, otherDistance);
		for (Vehicle car : List.of(flexible, bound)) {
			car.assignNextLane();
			assertFalse(car.isInCorrectLane());
		}
		Behaviors.laneChanging.prepare(road);
		for (Vehicle car : List.of(bound, flexible)) car.move();
		for (Vehicle car : List.of(bound, flexible)) car.performDeferredRoadRecovery(new HashMap<>());
		assertTrue(flexible.isInCorrectLane());
		assertEquals(List.of(road, next, later), flexible.getRoadPath());
		assertSame(exit, bound.getNextRoad());
		assertFalse(bound.isInCorrectLane(), "it can merge once the other car has left");
	}

	/** Two vehicles that each need the other one's lane, on the NYC approach where such pairs stood for 600 seconds. */
	@Nested
	class LaneExchanges {
		private static final int LENGTH = 62;
		private final double minLag = GlobalVariables.MIN_LAG;
		private final double assertive = GlobalVariables.LC2013_ASSERTIVE;
		private Road straight, turn;
		private Lane turnLane;
		private boolean red;

		@BeforeEach
		void network() {
			installVehicleContext();
			GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
			Lane exit = makeDownstreamRoad(100);
			straight = exit.getRoad();
			turnLane = addTurnLane(LENGTH);
			lane.setLength(LENGTH);
			turn = ContextCreator.getRoadContext().get(30);
			connectToTheJunction(turn);
			for (Lane each : List.of(lane, turnLane, exit, turn.getLane(0))) each.setSpeed(11);
			setLengths(2000, exit, turn.getLane(0)); // nobody arrives during a test
			Junction junction = ContextCreator.getJunctionContext().get(1);
			junction.setControlType(Junction.StaticSignal);
			Signal light = new Signal(7, "test", List.of(15, 5, 20), 0) {
				@Override public int getState() {
					return red ? Signal.Red : Signal.Green;
				}
			};
			junction.setSignal(road.getID(), straight.getID(), light);
			junction.setSignal(road.getID(), turn.getID(), light);
		}

		@AfterEach
		void restoreGaps() {
			GlobalVariables.MIN_LAG = minLag;
			GlobalVariables.LC2013_ASSERTIVE = assertive;
		}

		private Vehicle car(double length, Lane source, Road target, double remaining) {
			Vehicle car = approaching(new Vehicle(Vehicle.GV, 0, length), source, target, remaining);
			car.setState(Vehicle.PRIVATE_TRIP);
			car.assignNextLane();
			car.setDesiredSpeed(11);
			return car;
		}

		/** One tick as in the simulator. The configured model is AHMED, so LC2013 is called directly. */
		private void step(LaneChangingBehavior model) {
			List<Road> roads = new ArrayList<>(List.of(road, straight, turn));
			for (Road next : List.of(straight, turn)) roads.add(ContextCreator.getRoadContext().getConnector(road, next));
			if (model == Behaviors.laneChanging) {
				roads.forEach(Road::stepPart1);
			} else {
				List<Vehicle> cars = new ArrayList<>();
				for (Vehicle v = road.firstVehicle(); v != null; v = v.macroTrailing()) cars.add(v);
				model.prepare(road);
				for (Vehicle v : cars) if (!v.isLaneChanging()) model.decide(v);
				for (Vehicle v : cars) v.controlVehicleAcc(Math.max(-4,
						model.limit(v, v.calcCarFollowingRate(v.vehicleAhead()))));
			}
			roads.forEach(Road::stepPart2);
			ContextCreator.getVehicleContext().executeGlobalTransfers();
			ContextCreator.initTick++;
		}

		/** Runs a tick and compares the distance with the speeds that the vehicle reports. */
		private double accelerationIn(Vehicle car, Runnable tick) {
			double speed = car.currentSpeed(), distance = car.getAccummulatedDistance();
			tick.run();
			double moved = car.getAccummulatedDistance() - distance;
			String at = " differ at " + car.getDistanceToNextJunction() + " on " + car.getRoad().getID() + ": " + speed + " -> "
					+ car.currentSpeed() + ", moved " + moved;
			if (car.currentSpeed() == 0) assertTrue(moved <= 0.1 * speed + 2e-3, at);
			else assertEquals(0.1 * (speed + car.currentSpeed()), moved, 2e-3, at);
			return (car.currentSpeed() - speed) / 0.2;
		}

		// Before, such a car froze for single ticks, while it still reported 6 m/s.
		@ParameterizedTest
		@CsvSource({"60, 5, 2.38", "20, 11, 4"})
		void carWithoutAGapBrakesInTimeForTheLastMergingPoint(double distance, double speed, double braking) {
			Vehicle car = car(5.5, lane, turn, distance);
			car.setSpeed(speed);
			for (int tick = 0; tick < 250; tick++) {
				double acceleration = accelerationIn(car, () -> {
					car.makeAcceleratingDecision(); // without looking for a gap
					car.move();
				});
				assertTrue(acceleration >= -braking - 1e-3, "braked with " + acceleration + " at " + car.getDistanceToNextJunction());
			}
			assertFalse(car.isLaneChanging());
			assertEquals(0, car.currentSpeed());
			assertEquals(2.6, car.getDistanceToNextJunction(), EPS);
		}

		// Entering the maneuver too fast, or accelerating in it, has to show in the reported speed as well.
		@ParameterizedTest
		@CsvSource({"8, 2", "15, 9", "15, 20"})
		void speedMatchesTheMovementDuringALaneChange(double distance, double speed) {
			Vehicle car = car(5.5, lane, turn, distance);
			car.setSpeed(speed);
			assertTrue(car.changeLane(turnLane));
			while (car.isLaneChanging()) {
				double acceleration = accelerationIn(car, () -> step(Behaviors.laneChanging));
				assertTrue(acceleration >= -4 - 1e-3, "braked with " + acceleration);
			}
			assertTrue(car.getLane() == turnLane || car.getRoad() != road);
			assertSame(turn, car.getRoad() == road ? car.getNextRoad() : turn);
		}

		// Before, it entered the short road at full speed and lost it there within one step.
		@ParameterizedTest
		@ValueSource(doubles = {8, 15, 40})
		void carSlowsDownBeforeAShortRoadWithALaneChange(double length) {
			Lane entry = straight.getLane(0), exit = addLane(straight, 202, 102, 3.5, 100);
			Road after = new Road(40, 100);
			ContextCreator.getRoadContext().put(after.getID(), after);
			addLane(after, 401, 204, 3.5, 100);
			straight.addDownStreamRoad(after.getID());
			Junction junction = new Junction(2);
			junction.setCoord(at(203, 0));
			junction.addUpStreamRoad(straight.getID());
			junction.addDownStreamRoad(after.getID());
			ContextCreator.getJunctionContext().put(junction.getID(), junction);
			straight.setDownStreamJunction(junction.getID());
			after.setUpStreamJunction(junction.getID());
			entry.getDownStreamLanes().clear();
			exit.getDownStreamLanes().clear();
			exit.addDownStreamLane(401);
			setLengths(length, entry, exit);
			ContextCreator.getRoadContext().rebuildConnectorTopology();
			Vehicle car = car(5.5, lane, straight, 60);
			car.setRoadPath(new ArrayList<>(List.of(road, straight, after)));
			car.assignNextLane();
			assertSame(entry, car.getNextLane());
			car.setSpeed(11);
			ConnectorRoad between = ContextCreator.getRoadContext().getConnector(road, straight);
			int changing = 0;
			for (int tick = 0; tick < 300 && (car.getRoad() == road || car.getRoad() == between || car.getLane() == entry); tick++) {
				double acceleration = accelerationIn(car, () -> step(Behaviors.laneChanging));
				assertTrue(acceleration >= -2.4, "braked with " + acceleration + " on " + car.getRoad().getID());
				if (car.isLaneChanging()) changing++;
			}
			assertSame(after, car.getRoad() == straight ? car.getNextRoad() : after);
			assertNotSame(entry, car.getLane());
			assertTrue(changing * 0.2 > 3.5 - 0.5, "the change took " + changing + " steps");
		}

		private void assertNoOverlap(Vehicle one, Vehicle other) {
			if (one.getRoad() != road || other.getRoad() != road) return;
			for (Lane each : road.getLanes()) {
				double a = one.getDistanceOnLaneForSafety(each), b = other.getDistanceOnLaneForSafety(each);
				if (!Double.isFinite(a) || !Double.isFinite(b)) continue;
				double space = a > b ? a - b - other.length() : b - a - one.length();
				assertTrue(space > -0.01, "overlap of " + space + " m");
			}
		}

		private boolean hasLane(Vehicle car, Road target) {
			if (car.getRoad() != target) assertSame(target, car.getNextRoad(), "nobody takes another route");
			return car.getRoad() != road || !car.isLaneChanging() && car.isInCorrectLane();
		}

		// The vehicle that has to yield stops about 2.5 m behind the other one if it only follows it.
		// That is less than the gap needed to merge in front of it in several of these cases.
		@ParameterizedTest
		@CsvSource({
			"AHMED, 5, 61, 58, 5.5",
			// The smallest distances in the documentation, from a standstill side by side.
			"AHMED, 1.524, 9.8, 9.8, 5.5",
			"AHMED, 5, 13.3, 13.3, 5.5",
			"LC2013, 2.5, 10.8, 10.8, 5.5",
			"AHMED, 5, 61, 61, 12",
			"AHMED, 5, 14, 15, 12", // the car behind the bus has to go first
			"LC2013, 5, 61, 61, 5.5",
			"LC2013, 5, 20, 20, 5.5",
			"LC2013, 5, 14, 15, 12"
		})
		void bothGetTheirLane(String name, double acceptedGap, double distance, double otherDistance, double length) {
			LaneChangingBehavior model = name.equals("AHMED") ? Behaviors.laneChanging : new Lc2013LaneChanging();
			assertEquals("AHMED", Behaviors.laneChanging.name());
			GlobalVariables.MIN_LAG = acceptedGap;
			GlobalVariables.LC2013_ASSERTIVE = 2.5 / acceptedGap;
			assertEquals(acceptedGap, model.standstillLagGap(), EPS);
			Vehicle one = car(length, lane, turn, distance);
			Vehicle other = car(5.5, turnLane, straight, otherDistance);
			boolean oneDone = false, otherDone = false;
			for (int tick = 0; tick < 300 && !(oneDone && otherDone); tick++) {
				step(model);
				assertNoOverlap(one, other);
				oneDone |= hasLane(one, turn);
				otherDone |= hasLane(other, straight);
			}
			assertTrue(oneDone && otherDone, "one at " + one.getDistanceToNextJunction()
					+ ", other at " + other.getDistanceToNextJunction());
		}

		// A snapshot leaves out reservations, because every tick settles them again from the positions.
		@Test
		void reservationsDoNotDependOnThePreviousTick() {
			GlobalVariables.MIN_LAG = 5;
			List<List<Double>> trajectories = new ArrayList<>();
			for (boolean forget : new boolean[] {false, true}) {
				Vehicle one = car(5.5, lane, turn, 40), other = car(5.5, turnLane, straight, 40);
				one.setID(1);
				other.setID(2);
				one.setRandomCarFollow(new Random(1));
				other.setRandomCarFollow(new Random(2));
				List<Double> values = new ArrayList<>();
				boolean reserved = false;
				for (int tick = 0; tick < 80; tick++) {
					step(Behaviors.laneChanging);
					for (Vehicle car : List.of(one, other)) {
						reserved |= car.laneChange.waitingDistance() > 0;
						values.addAll(List.of(car.getDistanceToNextJunction(), car.currentSpeed(), car.getLinkTravelTime()));
						if (forget) car.laneChange.leaveRoad();
					}
				}
				assertTrue(reserved && one.getRoad() == turn && other.getRoad() == straight);
				trajectories.add(values);
				for (Vehicle car : List.of(one, other)) {
					car.removeFromCurrentLane();
					car.removeFromCurrentRoad();
				}
			}
			assertEquals(trajectories.get(0), trajectories.get(1));
		}

		// A third car needs one of the two lanes as well, but nobody needs its lane. The car that has to wait
		// is behind the other one, so its reservation has to outlast the removal of the old ones.
		@ParameterizedTest
		@CsvSource({"100, true", "100, false", "103, true", "103, false"})
		void onlyNeighborsThatNeedEachOthersLaneReserveSpace(int outerLaneID, boolean exchange) {
			Lane outer = addLane(road, outerLaneID, 0, 7, LENGTH);
			outer.getDownStreamLanes().clear();
			road.sortLanes();
			boolean outerIsRight = road.getLaneIndex(outer) == 0;
			assertEquals(outerIsRight ? 1 : 0, road.getLaneIndex(lane));
			Vehicle first = car(5.5, lane, turn, 40);
			Vehicle third = car(5.5, outer, outerIsRight ? turn : straight, 42);
			Vehicle behind = car(5.5, turnLane, exchange ? straight : turn, 45);
			assertFalse(third.isInCorrectLane());
			for (LaneChangingBehavior model : List.of(Behaviors.laneChanging, new Lc2013LaneChanging())) {
				for (int tick = 0; tick < 2; tick++) {
					model.prepare(road);
					assertEquals(exchange, behind.laneChange.waitingDistance() > 0);
					assertEquals(0, first.laneChange.waitingDistance());
					assertEquals(0, third.laneChange.waitingDistance());
				}
			}
		}

		// The car needs a turn that is not reachable from its lane. Something other than an exchange holds it up.
		@ParameterizedTest
		@CsvSource({"RED_LIGHT", "FULL_ROAD_AHEAD", "QUEUE"})
		void otherReasonsToWaitDoNotCauseAnEarlyDetour(String reason) {
			boolean queue = reason.equals("QUEUE");
			red = reason.equals("RED_LIGHT");
			Vehicle car = car(5.5, lane, turn, queue ? 9.8 : 2.6);
			// Beside it: a car in its own lane, or one that wants to exchange lanes and still has the room for that.
			Vehicle beside = car(5.5, turnLane, queue ? straight : turn, queue ? 9.8 : 2.6);
			List<Vehicle> cars = new ArrayList<>(List.of(car, beside));
			if (queue) cars.addAll(List.of(car(5.5, lane, straight, 1), car(5.5, turnLane, turn, 1)));
			if (reason.equals("FULL_ROAD_AHEAD")) {
				turn.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5.5), turn.getLane(0), 1997);
			}
			car.setDestRoad(straight);
			beside.setDestRoad(queue ? turn : straight);
			var routes = new HashMap<Long, List<Road>>();
			routes.put(((long) straight.getID() << 32) ^ straight.getID(), List.of(straight));
			routes.put(((long) turn.getID() << 32) ^ turn.getID(), List.of(turn));
			for (Vehicle each : cars) each.restoreStuckState(200, false, 0); // 40 seconds
			Behaviors.laneChanging.prepare(road);
			for (Vehicle each : List.of(car, beside)) {
				each.setSpeed(0);
				each.move();
				each.performDeferredRoadRecovery(routes);
			}
			assertSame(turn, car.getNextRoad());
			assertSame(queue ? straight : turn, beside.getNextRoad());
		}

		// AHMED waits for the middle of the road, unless vehicles in the required lane shorten the space to merge.
		@ParameterizedTest
		@CsvSource({"0, false", "3, true"})
		void queueInTheRequiredLaneStartsTheSearchEarlier(int queued, boolean starts) {
			Vehicle car = car(5.5, lane, turn, 40);
			for (int i = 0; i < queued; i++) car(5.5, turnLane, turn, 3 + 8 * i);
			car.setSpeed(2);
			new AhmedLaneChanging().decide(car);
			assertEquals(starts, car.isLaneChanging());
		}
	}

	/** Lane changes at both ends of a road, next to cars that have not reached it yet or have just left it. */
	@Nested
	class LaneChangesNextToAJunction {
		private Road next, elsewhere;
		private Lane parallel, own, needed;
		private ConnectorRoad junction;

		/** Two lanes lead straight on. Only the first lane behind the junction leads to the turn. */
		private void network(double width, double length) {
			network(width, length, false, 2);
		}

		private void network(double width, double length, boolean bothLanesTurn, double exitWidth) {
			GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
			next = new Road(20, length);
			elsewhere = new Road(40, 100);
			Road turn = new Road(30, 100);
			for (Road each : List.of(next, elsewhere, turn)) ContextCreator.getRoadContext().put(each.getID(), each);
			needed = addLane(next, 201, 100 + width, 0, length);
			own = addLane(next, 202, 100 + width, 3.5, length);
			next.setCoords(needed.getCoords());
			turn.setCoords(addLane(turn, 301, 100 + width + length + exitWidth, 0, 100).getCoords());
			elsewhere.setCoords(addLane(elsewhere, 401, 100 + width, -30, 100).getCoords());
			parallel = addLane(road, 102, 0, 3.5, 100);
			for (Lane each : List.of(parallel, needed, own)) each.getDownStreamLanes().clear();
			parallel.addDownStreamLane(own.getID());
			needed.addDownStreamLane(301);
			if (bothLanesTurn) own.addDownStreamLane(301);
			lane.addDownStreamLane(401);
			connect(1, 100 + width / 2, road, next, elsewhere);
			connect(2, 100 + width + length + exitWidth / 2, next, turn);
			for (Lane each : List.of(lane, parallel, needed, own)) each.setSpeed(11);
			ContextCreator.getRoadContext().rebuildConnectorTopology();
			junction = ContextCreator.getRoadContext().getConnector(road, next);
		}

		private void connect(int id, double x, Road from, Road... to) {
			Junction node = new Junction(id);
			node.setCoord(at(x, 0));
			node.addUpStreamRoad(from.getID());
			ContextCreator.getJunctionContext().put(id, node);
			from.setDownStreamJunction(id);
			for (Road each : to) {
				node.addDownStreamRoad(each.getID());
				each.setUpStreamJunction(id);
				from.addDownStreamRoad(each.getID());
			}
		}

		/** A car on the new road that needs the other lane for its next turn. */
		private Vehicle merging(double remaining, double speed) {
			Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
			next.teleportVehicle(car, own, remaining);
			car.setRoadPath(new ArrayList<>(List.of(next, ContextCreator.getRoadContext().get(30))));
			car.setNextRoadDirectly(ContextCreator.getRoadContext().get(30));
			car.assignNextLane();
			assertFalse(car.isInCorrectLane());
			car.setSpeed(speed);
			return car;
		}

		/** Puts the front of the car this far before the entrance of the new road, on the junction or on the road before it. */
		private Vehicle entering(Vehicle car, Lane from, Lane to, double distance, double speed) {
			Lane via = junction.getLane(junction.getPath(from, to));
			approaching(car, from, next, Math.max(0, distance - via.getLength()));
			assertTrue(car.assertNextLaneForCoSimInitialization(next, to));
			if (distance <= via.getLength()) {
				assertTrue(car.executeRoadTransition(to, next));
				car.updateCoordByDx(via.getLength() - distance);
				assertSame(via, car.getLane());
			}
			assertEquals(distance, car.getDistanceToNextJunction() + (car.getLane() == via ? 0 : via.getLength()), EPS);
			car.setSpeed(speed);
			return car;
		}

		private boolean starts(LaneChangingBehavior model, Vehicle car) {
			ContextCreator.initTick--; // the next tick
			model.decide(car);
			boolean started = car.isLaneChanging();
			if (started) car.cancelLaneChangeForRoadLifecycle();
			return started;
		}

		// The arriving car would stand beside the one that needs its lane, on a road without room for both in a row.
		@ParameterizedTest
		@CsvSource({"10, 6, true", "10, 0.5, false", "40, 36, false"})
		void arrivingCarLetsAnotherOneChangeLanesFirstOnAShortRoad(double length, double remaining, boolean waits) {
			network(1, length);
			Vehicle arriving = approaching(lane, next, 0);
			assertTrue(arriving.assertNextLaneForCoSimInitialization(next, needed));
			Vehicle first = merging(remaining, 1);
			assertEquals(!waits, arriving.changeRoad());
			if (!waits) return;
			assertTrue(starts(Behaviors.laneChanging, first), "the waiting car takes no space on the road");
			first.leaveNetwork();
			assertTrue(arriving.changeRoad());
		}

		/** Smallest gap to the other car for which the lane change starts. */
		private double criticalGap(LaneChangingBehavior model, Vehicle car, double largest, DoubleConsumer placeAt) {
			double refused = -4, accepted = largest;
			while (accepted - refused > 1e-4) {
				double gap = (refused + accepted) / 2;
				placeAt.accept(gap);
				if (starts(model, car)) accepted = gap; else refused = gap;
			}
			return accepted;
		}

		@ParameterizedTest
		@CsvSource({
			"AHMED, 20, 10", // the follower is on the junction
			"AHMED, 1, 10", // or on the road before it
			"LC2013, 30, 6", "LC2013, 1, 13"
		})
		void aCarThatIsAboutToEnterGetsTheSameGapAsOneOnTheRoad(String name, double width, double speed) {
			LaneChangingBehavior model = Behaviors.laneChanging(name);
			network(width, 40);
			Vehicle car = merging(39, 10);
			Vehicle follower = new Vehicle(Vehicle.GV, 0, 5);
			double entering = criticalGap(model, car, 60, gap -> {
				if (follower.isOnRoad()) follower.leaveNetwork();
				entering(follower, lane, needed, gap + 4, speed);
			});
			follower.leaveNetwork();
			car.leaveNetwork();

			for (Lane each : List.of(needed, own)) each.setLength(110);
			next.setLength(110);
			Vehicle same = merging(39, 10);
			double onTheRoad = criticalGap(model, same, 60, gap -> {
				if (follower.isOnRoad()) follower.leaveNetwork();
				next.teleportVehicle(follower, needed, 44 + gap);
				follower.setSpeed(speed);
			});
			assertTrue(onTheRoad > 1.5, "no gap needed");
			// The follower sees a car on another road only where it was at the start of the step.
			assertEquals(Math.max(onTheRoad, 0.2 * speed), entering, 1e-3);
		}

		@ParameterizedTest
		@CsvSource({
			"AHMED, 20, 6, 3, 9", // the leader is on the junction
			"AHMED, 1, 6, 10, 14", // or on the road behind it
			"LC2013, 20, 8, 3, 9", "LC2013, 1, 8, 3, 3"
		})
		void aCarThatHasJustLeftGetsTheSameGapAsOneOnTheRoad(String name, double exitWidth, double remaining,
				double speed, double leaderSpeed) {
			LaneChangingBehavior model = Behaviors.laneChanging(name);
			network(20, 40, false, exitWidth);
			Road turn = ContextCreator.getRoadContext().get(30);
			ConnectorRoad exit = ContextCreator.getRoadContext().getConnector(next, turn);
			Lane via = exit.getLane(exit.getPath(needed, turn.getLane(0)));
			Vehicle car = merging(remaining, speed);
			Vehicle leader = new Vehicle(Vehicle.GV, 0, 1);
			double onTheRoad = criticalGap(model, car, remaining - 1, gap -> {
				if (leader.isOnRoad()) leader.leaveNetwork();
				next.teleportVehicle(leader, needed, remaining - gap - 1);
				leader.setSpeed(leaderSpeed);
			});
			leader.leaveNetwork();

			Vehicle leaving = new Vehicle(Vehicle.GV, 0, 12);
			double beyond = criticalGap(model, car, 13, gap -> {
				if (leaving.isOnRoad()) leaving.leaveNetwork();
				double front = gap + 12 - remaining; // beyond the end of the road
				if (front > via.getLength()) {
					turn.teleportVehicle(leaving, turn.getLane(0), 100 + via.getLength() - front);
				} else {
					next.teleportVehicle(leaving, needed, 0);
					leaving.setRoadPath(new ArrayList<>(List.of(next, turn)));
					leaving.setNextRoadDirectly(turn);
					assertTrue(leaving.executeRoadTransition(turn.getLane(0), turn));
					leaving.updateCoordByDx(front);
					assertSame(via, leaving.getLane());
				}
				leaving.setSpeed(leaderSpeed);
			});
			assertTrue(onTheRoad > 0.9, "no gap needed");
			assertEquals(Math.max(onTheRoad, 0.2 * speed), beyond, 1e-3);
		}

		@ParameterizedTest
		@ValueSource(strings = {"AHMED", "LC2013"})
		void carsThatGoElsewhereDoNotDelayTheLaneChange(String name) {
			LaneChangingBehavior model = Behaviors.laneChanging(name);
			network(1, 40);
			Vehicle car = merging(39, 10);
			assertTrue(starts(model, car));
			Vehicle other = entering(new Vehicle(Vehicle.GV, 0, 5), parallel, own, 7, 5); // same lane as the car
			assertTrue(starts(model, car));
			other.leaveNetwork();
			entering(other, lane, needed, 4, 10);
			assertFalse(starts(model, car));
			other.setNextRoadDirectly(elsewhere);
			assertTrue(starts(model, car), "it takes another turn");
		}

		@ParameterizedTest
		@CsvSource({"1, 10, 3.024", "20, 15, 5.774"})
		void optionalChangeAlsoLeavesTheGap(double width, double speed, double critical) {
			network(width, 100, true, 2);
			next.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), needed, 60); // slower car ahead
			Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
			next.teleportVehicle(car, needed, 93);
			car.setRoadPath(new ArrayList<>(List.of(next, ContextCreator.getRoadContext().get(30))));
			car.setNextRoadDirectly(ContextCreator.getRoadContext().get(30));
			car.assignNextLane();
			assertTrue(car.isInCorrectLane());
			car.setSpeed(10);
			GlobalVariables.LANE_CHANGING_PROB_PART1 = 1;
			for (double gap : new double[] {critical - 0.01, critical + 0.01}) {
				Vehicle follower = entering(new Vehicle(Vehicle.GV, 0, 5), parallel, own, gap - 2, speed);
				assertEquals(gap > critical, starts(new AhmedLaneChanging(), car), "gap of " + gap + " m");
				follower.leaveNetwork();
			}
		}

		/** Roads are processed in parallel. The road before the junction may change routes in the same pass. */
		@ParameterizedTest
		@CsvSource({"true", "false"})
		void theDecisionDoesNotDependOnTheOrderOfTheRoads(boolean followerFirst) {
			installVehicleContext();
			network(1, 40);
			Vehicle car = merging(39, 10);
			Vehicle follower = entering(new Vehicle(Vehicle.GV, 0, 5) {
				@Override public void calcLaneChangingState(int tick) {
					setNextRoadDirectly(elsewhere);
				}
			}, lane, needed, 3, 10);
			for (Vehicle each : List.of(car, follower)) each.setState(Vehicle.PRIVATE_TRIP);
			for (Road each : followerFirst ? List.of(road, next) : List.of(next, road)) each.stepPart1();
			assertSame(elsewhere, follower.getNextRoad());
			assertFalse(car.isLaneChanging(), "at the start of the tick the follower was going to enter");
			ContextCreator.initTick--;
			for (Road each : followerFirst ? List.of(road, next) : List.of(next, road)) each.stepPart1();
			assertTrue(car.isLaneChanging());
		}

		/** Another simulator reports positions. The distance along the lane is then out of date. */
		@ParameterizedTest
		@CsvSource({"AHMED, 5, false", "AHMED, 15, true", "LC2013, 5, false", "LC2013, 19, true"})
		void anExternallyControlledCarCountsWhereItWasReported(String name, double distance, boolean starts) {
			network(20, 40);
			Vehicle car = merging(39, 10);
			Vehicle follower = entering(new Vehicle(Vehicle.GV, 0, 5), lane, needed, 20 - distance, 10);
			junction.setControlType(Road.COSIM);
			follower.synchronizeAuthoritativeCoSimObservation(null, null, null, at(120 - distance, 0), 90, 10);
			assertSame(junction, follower.getRoad());
			assertEquals(starts, starts(Behaviors.laneChanging(name), car));
		}

		@ParameterizedTest
		@CsvSource({"true", "false"})
		void aDepartureInTheSameTickDoesNotMatter(boolean departureFirst) {
			installVehicleContext();
			network(1, 40, false, 0.1);
			Road turn = ContextCreator.getRoadContext().get(30);
			Vehicle car = merging(3, 16); // drives 3.2 m in one step
			Vehicle departing = new Vehicle(Vehicle.GV, 0, 5);
			int departureTick = ContextCreator.getCurrentTick();
			Vehicle other = new Vehicle(Vehicle.GV, 0, 5) {
				@Override public void calcLaneChangingState(int tick) {
					if (tick == departureTick) {
						turn.teleportVehicle(departing, turn.getLane(0), 95);
					}
				}
			};
			turn.teleportVehicle(other, turn.getLane(0), 50);
			for (Vehicle each : List.of(car, departing, other)) each.setState(Vehicle.PRIVATE_TRIP);
			List<Road> roads = departureFirst ? List.of(turn, next) : List.of(next, turn);
			roads.forEach(Road::stepPart1);
			assertSame(departing, turn.getLane(0).lastVehicle());
			assertTrue(car.isLaneChanging(), "nobody was there at the start of the tick");
			car.cancelLaneChangeForRoadLifecycle();
			ContextCreator.initTick--;
			roads.forEach(Road::stepPart1);
			assertFalse(car.isLaneChanging());
		}

		/** Two cars cross the junction side by side, and one needs the other's lane at once. */
		@ParameterizedTest
		@CsvSource({"20, 60, 4", "1, 60, 4", "20, 30, 1", "20, 25, 3"})
		void nobodyIsCutOffBehindTheJunction(double width, double length, double ahead) {
			installVehicleContext();
			network(width, length);
			Road turn = ContextCreator.getRoadContext().get(30);
			setLengths(2000, turn.getLane(0)); // nobody arrives during the test
			Vehicle car = entering(new Vehicle(Vehicle.GV, 0, 5), parallel, own, 2, 10);
			Vehicle neighbor = entering(new Vehicle(Vehicle.GV, 0, 5), lane, needed, 2 + ahead, 10);
			for (Vehicle each : List.of(car, neighbor)) {
				each.setRoadPath(new ArrayList<>(List.of(road, next, turn)));
				each.setState(Vehicle.PRIVATE_TRIP);
				each.setDesiredSpeed(10);
			}
			List<Road> roads = List.of(road, junction, next,
					ContextCreator.getRoadContext().getConnector(next, turn), turn);
			double hardest = 0;
			for (int tick = 0; tick < 300 && (car.getRoad() != turn || neighbor.getRoad() != turn); tick++) {
				double before = neighbor.currentSpeed();
				roads.forEach(Road::stepPart1);
				roads.forEach(Road::stepPart2);
				ContextCreator.getVehicleContext().executeGlobalTransfers();
				ContextCreator.initTick--;
				hardest = Math.max(hardest, (before - neighbor.currentSpeed()) / GlobalVariables.SIMULATION_STEP_SIZE);
			}
			assertSame(turn, car.getRoad(), "the car did not get its turn");
			assertSame(turn, neighbor.getRoad());
			assertTrue(hardest < 5, "the neighbor braked with " + hardest + " m/s2");
		}
	}

	@Test
	void stuckVehicleRestartsFromTheNearestRoadThatCanHostIt() {
		Vehicle car = stuckInTheTurnLane(5.7);
		Road straight = ContextCreator.getRoadContext().get(20);
		for (Road exit : List.of(ContextCreator.getRoadContext().get(30), straight)) {
			ContextCreator.getRoadGeography().move(exit,
					new GeometryFactory().createLineString(exit.getCoords().toArray(new Coordinate[0])));
		}
		car.performDeferredRoadRecovery(new HashMap<>());
		assertTrue(ContextCreator.getRoadContext().isEnteringVehicleRegistered(straight, car),
				"the turn starts closer but is too short to depart from");
	}

	@Test
	void completedLaneChangeKeepsAnEarlierTurnPreparation() {
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Road turn = turnAfterStraightLane(pair);
		Vehicle car = approaching(lane, next, 60);
		car.setRoadPath(new ArrayList<>(List.of(road, next, turn)));
		car.assignNextLane();
		assertTrue(car.changeLane(pair.adjacent()));
		finishManeuver(car, pair.adjacent());
		assertSame(pair.straight(), car.getNextLane(), "only this lane feeds the following turn directly");
		assertFalse(car.isInCorrectLane());
		assertEquals(List.of(road, next, turn), car.getRoadPath());
	}

	@Test
	void completedLaneChangeDoesNotSelectARestrictedSuccessor() {
		ParallelLanes pair = parallelLanes();
		Vehicle car = approaching(lane, pair.straight().getRoad(), 60);
		car.assignNextLane();
		assertTrue(car.changeLane(pair.adjacent()));
		try {
			LaneAccessControl.configure(pair.otherStraight().getID(), LaneAccessControl.BUS, List.of(), 0);
			finishManeuver(car, pair.adjacent());
			assertSame(pair.straight(), car.getNextLane());
			assertFalse(car.isInCorrectLane());
		} finally {
			LaneAccessControl.reset();
		}
	}

	@ParameterizedTest
	@CsvSource({"true", "false"})
	void accelerationUsesReservationsFromEitherRoadOrder(boolean sourceFirst) {
		installVehicleContext();
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		Lane target = connectTo(100);
		Road down = target.getRoad();
		Lane other = addLane(down, 202, 102, 3.5, 100);
		Vehicle car = approaching(new W99Vehicle(5), lane, down, 7);
		car.setState(Vehicle.PRIVATE_TRIP);
		car.assignNextLane();
		car.setDesiredSpeed(20);
		car.setSpeed(7);
		car.setAccRate(0);
		Vehicle front = new Vehicle(Vehicle.GV, 0, 6) {
			@Override public void calcLaneChangingState(int tick) {
				changeLane(target);
			}
		};
		down.teleportVehicle(front, other, 99);
		front.setState(Vehicle.PRIVATE_TRIP);
		front.setDesiredSpeed(20);
		front.setSpeed(0);

		if (sourceFirst) road.stepPart1();
		down.stepPart1();
		if (!sourceFirst) road.stepPart1();
		assertTrue(front.isLaneChanging());
		road.stepPart2();
		assertEquals(-4.0, car.currentAcc(), EPS);
	}

	@ParameterizedTest
	@CsvSource({"0.2,true", "0.5,false"})
	void clampUsesPublishedRearEvenAfterDownstreamMoves(float dt, boolean merging) {
		installVehicleContext();
		GlobalVariables.SIMULATION_STEP_SIZE = dt;
		Lane target = connectTo(100);
		Road down = target.getRoad();
		Vehicle car = approaching(lane, down, 4);
		assertTrue(car.assertNextLaneForCoSimInitialization(down, target));
		Vehicle front = new Vehicle(Vehicle.GV, 0, 6);
		down.teleportVehicle(front, merging ? addLane(down, 202, 102, 3.5, 100) : target, 99);
		if (merging) assertTrue(front.restoreLaneChangeManeuver(target, 4, 4, 3.5)); // done in its next step
		front.setState(Vehicle.PRIVATE_TRIP);
		car.setState(Vehicle.PRIVATE_TRIP);
		car.setSpeed(7);
		front.setSpeed(merging ? 0 : 2);
		assertTrue(car.controlVehicleAcc(0));
		assertTrue(front.controlVehicleAcc(0));

		road.stepPart1();
		down.stepPart1();
		double space = car.gapDistance(front);
		assertTrue(space > 0 && space < 7 * dt);
		Vehicle.FollowingLeader frozen = target.publishedEntrance();
		assertEquals(-5, frozen.gap(), EPS);
		down.stepPart2();
		assertFalse(front.isLaneChanging());
		assertSame(target, front.getLane());
		assertSame(frozen, target.publishedEntrance());
		road.stepPart2();
		assertEquals(space, 4 - car.getDistanceToNextJunction(), EPS);

		ContextCreator.initTick--;
		assertNull(target.publishedEntrance());
	}

	@ParameterizedTest
	@CsvSource({"true", "false"})
	void maneuverCompletionRespectsTheRestoredLaneChoiceOrigin(boolean external) {
		installVehicleContext();
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Vehicle car = approaching(lane, next, 60);
		car.assignNextLane();
		if (external) assertTrue(car.assertNextLaneForCoSimInitialization(next, pair.straight()));
		assertTrue(car.restoreLaneChangeManeuver(pair.adjacent(), 3.5, 4, 3.5));
		var state = SnapshotUtil.snapshotVehicle(car);
		assertEquals(!external, state.get("nextLaneFromRoute"));
		// Switch the source of the target so only a successful restore can recover the original choice.
		if (external) car.assignNextLane();
		else assertTrue(car.assertNextLaneForCoSimInitialization(next, pair.straight()));
		car.restoreDrivingState(state);
		finishManeuver(car, pair.adjacent());
		assertSame(external ? pair.straight() : pair.otherStraight(), car.getNextLane());
	}

	@Test
	void driverValuesAndUnconsumedControlSurviveCheckpoint() {
		installVehicleContext();
		Lane target = connectTo(100);
		Vehicle car = approaching(lane, target.getRoad(), 60);
		car.assignNextLane();
		car.setState(Vehicle.PRIVATE_TRIP);
		car.setSpeed(0);
		assertTrue(car.controlVehicleAcc(0.5));
		var saved = mets_r.SnapshotUtil.snapshotVehicle(car);
		var changed = new java.util.HashMap<>(saved);
		for (String key : List.of("wiedemann74Ax", "wiedemann74Z", "wiedemann99Z", "wiedemannOscillationSign")) {
			double value = ((Number) saved.get(key)).doubleValue();
			changed.put(key, key.equals("wiedemannOscillationSign") ? -value : value + 0.25);
		}
		changed.put("hasAccelerationPlan", false);
		changed.put("accDecided", false);
		car.restoreDrivingState(changed);
		assertTrue(car.controlVehicleAcc(1.0));
		car.restoreDrivingState(saved);
		car.restoreDrivingState(java.util.Map.of()); // Legacy files omit the optional fields.
		var actual = new java.util.HashMap<String, Object>();
		car.saveDrivingState(actual);
		assertTrue(saved.entrySet().containsAll(actual.entrySet()));
		assertFalse(car.controlVehicleAcc(1.0));
		car.calcAccState();
		car.move();
		assertEquals(0.5 * GlobalVariables.SIMULATION_STEP_SIZE, car.currentSpeed(), EPS);
		assertTrue(car.controlVehicleAcc(1.0));
	}

	@Test
	void comparesDownstreamGapsOnBothLanesDuringAManeuver() {
		Lane currentExit = makeDownstreamRoad(100);
		Road next = currentExit.getRoad();
		Lane parallel = addLane(road, 102, 0, 3.5, 100);
		Lane otherExit = addLane(next, 202, 102, 3.5, 100);
		parallel.getDownStreamLanes().clear();
		parallel.addDownStreamLane(otherExit.getID());
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		Vehicle car = approaching(lane, next, 24);
		Vehicle far = new Vehicle(Vehicle.GV, 0, 5);
		Vehicle near = new Vehicle(Vehicle.GV, 0, 5);
		next.teleportVehicle(far, currentExit, 55);
		next.teleportVehicle(near, otherExit, 90);
		assertTrue(car.assertNextLaneForCoSimInitialization(next, currentExit));
		assertSame(far, car.vehicleAhead());
		assertTrue(car.restoreLaneChangeManeuver(parallel, 1, 4, 3.5));
		assertSame(near, car.vehicleAhead());
		ConnectorRoad via = ContextCreator.getRoadContext().getConnector(road, next);
		assertEquals(24 + via.getPathLength(via.getPath(parallel, otherExit)) + 10 - 5,
				car.gapDistance(near), EPS);
		assertSame(currentExit, car.getNextLane());
	}

	@Test
	void followsThePreferredSuccessorUnlessAccessIsRestricted() {
		Lane first = makeDownstreamRoad(100);
		Road next = first.getRoad();
		Lane preferred = addLane(next, 202, 102, 3.5, 100);
		lane.addDownStreamLane(preferred.getID());
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		Vehicle car = approaching(lane, next, 20);
		Vehicle closer = new Vehicle(Vehicle.GV, 0, 5);
		Vehicle farther = new Vehicle(Vehicle.GV, 0, 5);
		next.teleportVehicle(closer, first, 90);
		next.teleportVehicle(farther, preferred, 70);
		assertTrue(car.assertNextLaneForCoSimInitialization(next, preferred));
		assertSame(farther, car.vehicleAhead());
		try {
			Lane closed = LaneAccessControl.configure(preferred.getID(), LaneAccessControl.BUS, List.of(), 0);
			assertSame(closer, car.vehicleAhead());
			assertSame(closed, car.getNextLane());
		} finally {
			LaneAccessControl.reset();
		}
	}

	@Test
	void transferRechecksReservedRearEvenWhenPhysicalLaneIsEmpty() {
		Lane receiving = connectTo(100);
		Road next = receiving.getRoad();
		Lane parallel = addLane(next, 202, 102, 3.5, 100);
		Vehicle car = approaching(lane, next, 0);
		assertTrue(car.executeRoadTransition(receiving, next));
		car.updateCoordByDx(10);
		Vehicle leader = new Vehicle(Vehicle.GV, 0, 5);
		next.teleportVehicle(leader, parallel, 99);
		assertTrue(leader.changeLane(receiving));
		assertNull(receiving.lastVehicle());
		assertFalse(car.changeRoad());
		assertInstanceOf(ConnectorRoad.class, car.getRoad());
	}

	@Test
	void brakingBeforeShortConnectorRespectsProtrudingRearAndStopsAtContact() {
		Lane receiving = connectTo(100);
		Road next = receiving.getRoad();
		Vehicle car = approaching(lane, next, 4);
		assertTrue(car.assertNextLaneForCoSimInitialization(next, receiving));
		Vehicle leader = new Vehicle(Vehicle.GV, 0, 6);
		next.teleportVehicle(leader, receiving, 99);
		double available = car.gapDistance(leader);
		assertTrue(available > 0.9 && available < 1.1);
		car.setSpeed(7);
		car.move();
		assertSame(lane, car.getLane());
		assertEquals(4 - available, car.getDistanceToNextJunction(), EPS);
		assertEquals(0, car.currentSpeed(), EPS);
		car.move();
		assertEquals(4 - available, car.getDistanceToNextJunction(), EPS);
		assertEquals(0, car.currentSpeed(), EPS);
	}

	@Test
	void longConnectorAdmitsAtContactButRejectsOverlap() {
		Lane receiving = makeDownstreamRoad(100);
		Road next = receiving.getRoad();
		receiving.setCoords(new Coordinate[] { at(120, 0), at(220, 0) });
		next.setCoords(receiving.getCoords());
		ContextCreator.getJunctionContext().get(1).setCoord(at(110, 0));
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		Vehicle leader = approaching(lane, next, 0);
		assertTrue(leader.executeRoadTransition(receiving, next));
		assertTrue(leader.getLane().getLength() > 19);
		Vehicle car = approaching(lane, next, 0);
		leader.updateCoordByDx(4);
		assertFalse(car.executeRoadTransition(receiving, next));
		leader.updateCoordByDx(1);
		assertTrue(car.executeRoadTransition(receiving, next));
		assertSame(leader.getLane(), car.getLane());
		assertEquals(0, car.gapDistance(leader), EPS);
	}

	@Test
	void shortConnectorStillRequiresExclusiveAdmission() {
		Lane receiving = connectTo(100);
		Road next = receiving.getRoad();
		Vehicle leader = new Vehicle(Vehicle.GV, 0, 1);
		road.teleportVehicle(leader, lane, 0);
		leader.setRoadPath(new ArrayList<>(List.of(road, next)));
		leader.setNextRoadDirectly(next);
		assertTrue(leader.executeRoadTransition(receiving, next));
		leader.updateCoordByDx(1.5);
		Vehicle car = approaching(lane, next, 0);
		assertTrue(car.entranceGap(leader.getLane()) > 0);
		assertFalse(car.executeRoadTransition(receiving, next));
	}

	@Test
	void shortReceivingLaneDoesNotHideTheNextVehiclesRear() {
		Lane receiving = makeDownstreamRoad(2);
		Road next = receiving.getRoad();
		Road end = new Road(30, 100);
		ContextCreator.getRoadContext().put(end.getID(), end);
		Lane last = addLane(end, 301, 106, 0, 100);
		end.setCoords(last.getCoords());
		receiving.getDownStreamLanes().clear();
		receiving.addDownStreamLane(301);
		Junction junction = new Junction(2);
		junction.setCoord(at(105, 0));
		junction.addUpStreamRoad(next.getID());
		junction.addDownStreamRoad(end.getID());
		ContextCreator.getJunctionContext().put(2, junction);
		next.setDownStreamJunction(2);
		next.addDownStreamRoad(end.getID());
		end.setUpStreamJunction(2);
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		Vehicle car = approaching(lane, next, 0);
		car.setRoadPath(new ArrayList<>(List.of(road, next, end)));
		assertTrue(car.executeRoadTransition(receiving, next));
		car.updateCoordByDx(10);
		Vehicle bus = new Vehicle(Vehicle.EBUS, 0, 12);
		end.teleportVehicle(bus, last, 99);
		assertFalse(car.changeRoad());
		assertInstanceOf(ConnectorRoad.class, car.getRoad());
		bus.updateCoordByDx(8);
		assertTrue(car.changeRoad());
		assertSame(receiving, car.getLane());
	}

	@Test
	void shortControlledOriginSelectsAnotherLaneOrRejectsWithoutAttaching() {
		road.setControlType(Road.COSIM);
		lane.setLength(2);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		assertFalse(car.hasViableDepartureLane(road));
		assertFalse(car.enterNetworkByControl(road));
		assertFalse(car.isOnRoad());
		Lane alternate = addLane(road, 102, 0, 3.5, 5);
		assertTrue(car.hasViableDepartureLane(road));
		assertTrue(car.enterNetworkByControl(road));
		assertSame(alternate, car.getLane());
		assertEquals(0, car.getDistanceToNextJunction());
		assertX(5, car.getFrontCoord());
	}

	/** Traffic lights and stop signs at the end of this road or of one behind it. */
	@Nested
	class StopLines {
		private final List<Road> route = new ArrayList<>();
		private Signal light;
		private int signalLookups;

		/** Roads in a row, 2 m apart. The stop line is at the end of the last but one. */
		private Junction roads(double speed, double... lengths) {
			installVehicleContext();
			GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
			lane.setCoords(new Coordinate[] { at(0, 0), at(2, 0), at(lengths[0], 0) });
			lane.setLength(lengths[0]);
			lane.setSpeed(speed);
			lane.getDownStreamLanes().clear();
			route.add(road);
			double end = lengths[0];
			Junction junction = null;
			for (int i = 1; i < lengths.length; i++) {
				Road previous = route.get(i - 1), next = new Road(10 + 10 * i, lengths[i]);
				ContextCreator.getRoadContext().put(next.getID(), next);
				Lane entry = addLane(next, 101 + 100 * i, end + 2, 0, lengths[i]);
				entry.getDownStreamLanes().clear();
				entry.setSpeed(speed);
				next.setCoords(entry.getCoords());
				previous.getLane(0).addDownStreamLane(entry.getID());
				previous.addDownStreamRoad(next.getID());
				junction = new Junction(i) {
					@Override public Signal getSignal(int from, int to) {
						signalLookups++;
						return super.getSignal(from, to);
					}
				};
				junction.setCoord(at(end + 1, 0));
				junction.addUpStreamRoad(previous.getID());
				junction.addDownStreamRoad(next.getID());
				ContextCreator.getJunctionContext().put(junction.getID(), junction);
				previous.setDownStreamJunction(junction.getID());
				next.setUpStreamJunction(junction.getID());
				route.add(next);
				end += 2 + lengths[i];
			}
			ContextCreator.getRoadContext().rebuildConnectorTopology();
			return junction;
		}

		private Road last(int back) {
			return route.get(route.size() - back);
		}

		private void installLight(Junction junction, List<Integer> phases, int offset) {
			light = new Signal(7, "test", phases, offset);
			junction.setControlType(Junction.StaticSignal);
			junction.setSignal(last(2).getID(), last(1).getID(), light);
		}

		private Vehicle car(String model, double remaining, double speed) {
			Vehicle car = new Vehicle(Vehicle.GV, 0, 5.5) {
				@Override protected CarFollowingBehavior carFollowing() {
					return Behaviors.carFollowing(model);
				}
			};
			approaching(car, lane, route.get(1), remaining);
			car.setRoadPath(new ArrayList<>(route));
			car.setDestRoad(last(1));
			car.setState(Vehicle.PRIVATE_TRIP);
			car.assignNextLane();
			car.setDesiredSpeed(speed);
			car.setSpeed(speed);
			return car;
		}

		/** One tick as in the simulator. Returns the acceleration that shows in the speed. */
		private double tick(Vehicle car) {
			double speed = car.currentSpeed();
			car.makeAcceleratingDecision();
			car.move();
			ContextCreator.getVehicleContext().executeGlobalTransfers();
			ContextCreator.initTick--; // the current tick rises
			if (light != null) light.step();
			return (car.currentSpeed() - speed) / 0.2;
		}

		@Test
		void downstreamLightIsResolvedOnceButItsPhaseIsReadEveryStep() {
			installLight(roads(14, 100, 8, 2000), List.of(30, 3, 30), 0);
			Vehicle car = car("HERMAN", 30, 14);
			signalLookups = 0;
			assertEquals(0, tick(car), EPS);
			light.setPhase(Signal.Red, 0);
			assertTrue(tick(car) < -2);
			light.setPhase(Signal.Green, 0);
			assertTrue(tick(car) >= 0);
			assertSame(road, car.getRoad());
			assertEquals(1, signalLookups);
		}

		@Test
		void changingOnlyTheLaterTurnDropsTheOldStopRequirement() {
			Junction junction = roads(14, 100, 8, 2000);
			Road next = route.get(1);
			Road other = new Road(40, 2000);
			ContextCreator.getRoadContext().put(other.getID(), other);
			Lane exit = addLane(other, 401, 112, 3, 2000);
			next.getLane(0).addDownStreamLane(exit.getID());
			next.addDownStreamRoad(other.getID());
			junction.addDownStreamRoad(other.getID());
			other.setUpStreamJunction(junction.getID());
			ContextCreator.getRoadContext().rebuildConnectorTopology();
			installLight(junction, List.of(30, 3, 30), 33);
			Vehicle car = car("HERMAN", 30, 14);
			assertTrue(tick(car) < -2);
			car.getRoadPath().set(2, other);
			assertTrue(tick(car) >= 0);
			assertSame(road, car.getRoad());
			assertSame(next, car.getNextRoad());
		}

		@Test
		void changesToTurnControlsAndLaneLengthsApplyOnTheSameApproach() {
			Junction junction = roads(14, 100, 8, 2000);
			Vehicle car = car("HERMAN", 30, 14);
			assertEquals(0, tick(car), EPS);
			junction.setMandatoryStopDelay(last(2).getID(), last(1).getID(), 5);
			assertTrue(tick(car) < -2);
			last(2).getLane(0).setLength(100);
			assertTrue(tick(car) >= 0);
			assertSame(road, car.getRoad());
		}

		// The roads before the stop line are too short to brake on. Before, a car reacted only on the last one.
		@ParameterizedTest
		@CsvSource({
			"HERMAN, false, 23", "HERMAN, true, 14", "IDM, false, 14", "KRAUSS, false, 14",
			"WIEDEMANN74, false, 14", "WIEDEMANN99, true, 14"
		})
		void carBrakesNormallyForAStopLineBehindShortRoads(String model, boolean stopSign, double speed) {
			Junction junction = roads(speed, 200, 12, 9, 2000);
			if (stopSign) {
				junction.setControlType(Junction.StopSign);
				junction.setMandatoryStopDelay(last(2).getID(), last(1).getID(), 15);
			} else {
				installLight(junction, List.of(10, 3, 60), 13);
			}
			Vehicle car = car(model, 180, speed);
			double strongest = 0;
			int stood = 0;
			for (int i = 0; i < 250; i++) {
				strongest = Math.min(strongest, tick(car));
				if (car.currentSpeed() > 0 || car.getRoad() instanceof ConnectorRoad) continue;
				stood++;
				assertSame(last(2), car.getRoad());
				assertEquals(0, car.getDistanceToNextJunction(), 0.05);
			}
			assertTrue(strongest >= -2.1, "braked with " + strongest);
			assertTrue(stopSign ? stood >= 14 && car.getRoad() == last(1) : stood > 60, "stood for " + stood + " steps");
			for (int i = 0; i < 350 && car.getRoad() != last(1); i++) tick(car);
			assertSame(last(1), car.getRoad(), "it drives on after the stop");
		}

		// Normal braking is about 2 m/s^2. A yellow light allows cars to pass until it turns red.
		@ParameterizedTest
		@CsvSource({
			"60, 10, 3, true, 2.1, false",
			"25, 10, 3, true, 2.1, true",
			// needs 2.5 m/s^2, but gets there within 2 s
			"20, 10, 3, false, 0, false", "20, 10, 3, false, 0, true",
			// too late for that
			"20, 10, 1, true, 2.6, false",
			// 3 s are enough for 42 m, but without a margin of one step
			"41, 14, 3, true, 2.5, true"
		})
		void yellowLightStopsCarsThatCanBrakeNormallyOrWouldComeTooLate(double distance, double speed, int secondsLeft,
				boolean stops, double braking, boolean behindShortRoads) {
			installLight(behindShortRoads ? roads(speed, 100, 5, 4, 2000) : roads(speed, 100, 2000), List.of(30, 3, 30), 33 - secondsLeft);
			assertEquals(Signal.Yellow, light.getState());
			Vehicle car = car("HERMAN", behindShortRoads ? distance - 13 : distance, speed);
			double strongest = 0;
			for (int tick = 0; tick < 100; tick++) strongest = Math.min(strongest, tick(car));
			assertSame(last(stops ? 2 : 1), car.getRoad());
			assertTrue(strongest >= -braking - 1e-3, "braked with " + strongest);
		}

		// It stops after about 3 s. The gate would still let it pass for another 5 s.
		@ParameterizedTest
		@CsvSource({"HERMAN, 8, 5", "IDM, 8, 5", "HERMAN, 0.5, 0"})
		void carThatHasStoppedAtYellowStaysThere(String model, double distance, double speed) {
			installLight(roads(14, 100, 2000), List.of(30, 8, 30), 30);
			Vehicle car = car(model, distance, speed);
			car.setDesiredSpeed(14);
			for (int tick = 0; tick < 5 * 30; tick++) {
				assertTrue(tick(car) >= -2.1, "braked too hard after " + tick + " steps");
				assertSame(last(2), car.getRoad());
			}
			assertEquals(0, car.getDistanceToNextJunction(), 0.05);
			assertEquals(0, car.currentSpeed());
		}

		// At constant speed it would be there after 2.2 of the 3 s.
		@Test
		void yellowLightStopsCarsThatTheNextSpeedLimitMakesTooLate() {
			installLight(roads(12, 100, 2000), List.of(30, 3, 30), 30);
			last(1).setSpeedLimit(5);
			Vehicle car = car("HERMAN", 26, 12);
			double strongest = 0;
			for (int tick = 0; tick < 100; tick++) strongest = Math.min(strongest, tick(car));
			assertSame(last(2), car.getRoad());
			assertEquals(-72 / 26.0, strongest, 0.05);
		}

		// It would just get there in time, but loses some speed on the way. Once it cannot stop, braking is no use.
		@ParameterizedTest
		@ValueSource(ints = {0, 6, 12})
		void carThatIsJustInTimeAtYellowDoesNotEndWithAHardStop(int slowerAfter) {
			installLight(roads(14, 100, 2000), List.of(30, 3, 30), 30);
			Vehicle car = car("HERMAN", 39, 14);
			double strongest = 0;
			for (int tick = 0; tick < 100; tick++) {
				if (tick == slowerAfter) {
					car.setSpeed(car.currentSpeed() - 0.2);
					car.setDesiredSpeed(13.8);
				}
				strongest = Math.min(strongest, tick(car));
			}
			assertTrue(strongest >= -4.05, "braked with " + strongest);
		}

		// The leader has a green light for its own turn.
		@Test
		void hermanDriverDoesNotFollowTheLeaderPastARedLight() {
			installLight(roads(10, 100, 100), List.of(10, 3, 60), 13);
			Vehicle car = car("HERMAN", 30, 10);
			Vehicle leader = car("HERMAN", 16, 10);
			assertSame(leader, car.vehicleAhead());
			assertEquals(-100 / 60.0, tick(car), 0.01);
		}
	}

	/** Needs a routing graph, unlike most other tests here. */
	@Nested
	class TripEnds {
		private final VehicleRouting routing = RouteContext.vbr;

		@BeforeEach
		void network() {
			installVehicleContext();
			city().addSubContext(new NodeContext());
		}

		@AfterEach
		void restoreRouting() {
			RouteContext.vbr = routing;
		}

		private CityContext city() {
			return ContextCreator.getCityContext();
		}

		private Road add(Road added, List<Road> upstream, List<Road> downstream) {
			ContextCreator.getRoadContext().put(added.getID(), added);
			ContextCreator.getRoadGeography().move(added,
					new GeometryFactory().createLineString(added.getCoords().toArray(new Coordinate[0])));
			city().registerAddedRoad(added, upstream, downstream, null, null);
			return added;
		}

		private Road road(int id, double x, double y, double length) {
			Road result = new Road(id, length);
			Lane only = addLane(result, 10 * id + 1, x, y, length);
			only.getDownStreamLanes().clear();
			result.setCoords(only.getCoords());
			return result;
		}

		private void addBusZones(List<Integer> stops) {
			for (int id : stops) {
				Zone zone = new Zone(id, 5, 0);
				zone.setClosestRoad(road.getID(), false);
				ContextCreator.getZoneContext().put(id, zone);
			}
		}

		@ParameterizedTest
		@ValueSource(booleans = {true, false})
		void busServesTheEntranceExceptAtTheLastListedStop(boolean scheduledPath) {
			lane.getDownStreamLanes().clear();
			add(road, List.of(), List.of());
			Road middle = add(road(20, 102, 0, 100), List.of(road), List.of());
			Road last = add(road(30, 204, 0, 100), List.of(middle), List.of(road));
			RouteContext.createRoute();
			var stops = new ArrayList<>(List.of(1, 2, 3));
			addBusZones(stops);
			var times = new ArrayList<>(List.of(0, 20, 40));
			ElectricBus bus = new ElectricBus(7, stops, times, 8);
			var paths = new ArrayList<>(List.of(List.of(road, middle), List.of(middle, last)));
			bus.updateSchedule(new OneBusSchedule(7, stops, times, new ArrayList<>(List.of(road, middle, last)),
					scheduledPath ? paths : null));
			bus.initializePlan(1, road.getID(), 0);
			assertTrue(bus.addToBoardPass(new Request(1, 2, road.getID(), middle.getID(), 1)));
			assertTrue(bus.addToBoardPass(new Request(2, 3, middle.getID(), last.getID(), 2)));
			assertTrue(bus.isNonDrivingBusActivity());
			bus.reachDest();
			assertEquals(0, bus.getCurrentStop());
			assertEquals(road.getStartCoord(), bus.getCurrentCoord());
			assertEquals(1, bus.getPassNum());
			ContextCreator.initTick--;
			assertTrue(bus.enterNetwork(road));
			assertEquals(middle.getStartCoord(), bus.getDestCoord());
			assertEquals(road.getLength() - bus.length(), bus.getDistToTravel(), EPS);

			bus.removeFromCurrentLane();
			road.teleportVehicle(bus, lane, 0);
			assertTrue(bus.changeRoad());
			assertTrue(bus.isOnConnector());
			assertEquals(0, bus.getDropoffRequests());
			assertTrue(bus.changeRoad());
			assertEquals(1, bus.getCurrentStop());
			assertSame(middle, bus.getRoad());
			assertTrue(bus.isOnLane());
			assertEquals(middle.getLength(), bus.getDistanceToNextJunction(), EPS);
			assertEquals(1, bus.getDropoffRequests());
			assertEquals(2, bus.getPassNum());
			assertEquals(20, bus.getDepTime());
			assertTrue(bus.isDormantOnRoad());
			assertFalse(bus.hasPendingRecovery());
			assertEquals(List.of(middle, last), bus.getRoadPath());
			assertEquals(last.getEndCoord(), bus.getDestCoord());
			assertEquals(middle.getLength() + last.getLength(), bus.getDistToTravel(), EPS);
			ContextCreator.initTick -= 19;
			assertFalse(bus.isDormantOnRoad());

			bus.removeFromCurrentLane();
			middle.teleportVehicle(bus, middle.firstLane(), 0);
			assertTrue(bus.changeRoad());
			assertTrue(bus.changeRoad());
			assertSame(last, bus.getRoad());
			assertEquals(1, bus.getCurrentStop());
			assertEquals(2, bus.getPassNum());
			bus.removeFromCurrentLane();
			last.teleportVehicle(bus, last.firstLane(), 0);
			assertEquals(Vehicle.RoadTransitionOutcome.ARRIVED, bus.changeRoadWithOutcome());
			assertEquals(2, bus.getCurrentStop());
			assertEquals(2, bus.getDropoffRequests());
			assertEquals(0, bus.getPassNum());
			assertEquals(0, bus.getDistanceToNextJunction(), EPS);
			assertEquals(40, bus.getDepTime());
			assertFalse(bus.hasPendingRecovery());
		}

		@Test
		void consecutiveBoardingStopsCanShareTheSameEntranceBeforeAnAppendedTerminal() {
			lane.getDownStreamLanes().clear();
			add(road, List.of(), List.of());
			Road shared = add(road(20, 102, 0, 100), List.of(road), List.of(road));
			RouteContext.createRoute();
			addBusZones(List.of(1, 2, 3, 4));
			var stops = new ArrayList<>(List.of(1, 2, 3));
			var times = new ArrayList<>(List.of(0, 20, 40));
			ElectricBus bus = new ElectricBus(7, stops, times, 8);
			var paths = new ArrayList<>(List.of(List.of(road, shared), List.of(shared)));
			bus.updateSchedule(new OneBusSchedule(7, stops, times, new ArrayList<>(List.of(road, shared, shared)), paths));
			bus.initializePlan(1, road.getID(), 0);
			bus.reachDest();
			assertTrue(bus.insertStop(4, shared, 3));
			assertTrue(bus.addToBoardPass(new Request(2, 3, shared.getID(), shared.getID(), 1)));
			assertTrue(bus.addToBoardPass(new Request(3, 4, shared.getID(), shared.getID(), 2)));
			ContextCreator.initTick--;
			assertTrue(bus.enterNetwork(road));
			bus.removeFromCurrentLane();
			road.teleportVehicle(bus, lane, 0);
			assertTrue(bus.changeRoad());
			assertTrue(bus.changeRoad());
			assertEquals(1, bus.getCurrentStop());
			assertEquals(1, bus.getPassNum());
			assertEquals(0, bus.getDistToTravel(), EPS);
			assertTrue(bus.isDormantOnRoad());
			ContextCreator.initTick -= 19;
			bus.calcLaneChangingState(20);
			assertEquals(2, bus.getCurrentStop());
			assertEquals(2, bus.getPassNum());
			assertEquals(40, bus.getDepTime());
			assertEquals(shared.getLength(), bus.getDistanceToNextJunction(), EPS);
			assertEquals(shared.getEndCoord(), bus.getDestCoord());
			ContextCreator.initTick -= 20;
			bus.removeFromCurrentLane();
			shared.teleportVehicle(bus, shared.firstLane(), 0);
			assertEquals(Vehicle.RoadTransitionOutcome.ARRIVED, bus.changeRoadWithOutcome());
			assertEquals(3, bus.getCurrentStop());
			assertEquals(0, bus.getPassNum());
			assertEquals(2, bus.getDropoffRequests());
		}

		@Test
		void scheduledLoopMustReturnToTheEntranceBeforeServingTheSecondStop() {
			lane.getDownStreamLanes().clear();
			add(road, List.of(), List.of());
			Road other = add(road(20, 102, 0, 100), List.of(road), List.of(road));
			RouteContext.createRoute();
			var stops = new ArrayList<>(List.of(1, 2, 3));
			addBusZones(stops);
			var times = new ArrayList<>(List.of(0, 20, 40));
			ElectricBus bus = new ElectricBus(7, stops, times, 8);
			var paths = new ArrayList<>(List.of(List.of(road, other, road), List.of(road, other)));
			bus.updateSchedule(new OneBusSchedule(7, stops, times, new ArrayList<>(List.of(road, road, other)), paths));
			bus.initializePlan(1, road.getID(), 0);
			bus.reachDest();
			assertFalse(bus.isNonDrivingBusActivity());
			ContextCreator.initTick--;
			assertTrue(bus.enterNetwork(road));
			assertEquals(0, bus.getCurrentStop());
			assertEquals(paths.get(0), bus.getRoadPath());
			for (Road leg : List.of(road, other)) {
				bus.removeFromCurrentLane();
				leg.teleportVehicle(bus, leg.firstLane(), 0);
				assertTrue(bus.changeRoad());
				assertTrue(bus.changeRoad());
			}
			assertEquals(1, bus.getCurrentStop());
			assertSame(road, bus.getRoad());
			assertEquals(road.getLength(), bus.getDistanceToNextJunction(), EPS);
			assertEquals(paths.get(1), bus.getRoadPath());
		}

		private ElectricTaxi taxi() {
			var zone = new Zone(1, 5, 0);
			zone.addFutureSupply();
			ContextCreator.getZoneContext().put(1, zone);
			var taxi = new ElectricTaxi(5);
			ContextCreator.getVehicleContext().registerTaxi(taxi);
			taxi.initializePlan(1, road.getID(), 0);
			return taxi;
		}

		// The current road is B. D -> A is the only way back to B's entrance.
		private record Branch(ElectricTaxi taxi, Road exit, Road upstream, Road terminal) {}

		private Branch deadEndBranch() {
			lane.getDownStreamLanes().clear();
			add(road, List.of(), List.of());
			Road exit = add(road(20, 102, 0, 100), List.of(road), List.of());
			Road upstream = add(road(30, 204, 0, 100), List.of(exit), List.of(road));
			Road first = add(road(40, 102, 2, 100), List.of(road), List.of());
			Road terminal = add(road(50, 204, 2, 100), List.of(first), List.of());
			RouteContext.createRoute();
			assertTrue(road.canBeOrigin());
			assertFalse(first.canBeOrigin());
			assertFalse(terminal.canBeOrigin());
			ElectricTaxi taxi = taxi();
			road.teleportVehicle(taxi, lane, 0);
			taxi.removeFromCurrentLane();
			taxi.removeFromCurrentRoad();
			first.teleportVehicle(taxi, first.firstLane(), 0);
			ContextCreator.initTick -= 7;
			taxi.removeFromCurrentLane();
			taxi.removeFromCurrentRoad();
			terminal.teleportVehicle(taxi, terminal.firstLane(), 0);
			ContextCreator.initTick -= 11;
			taxi.setDestRoad(terminal);
			taxi.reachDestButNotLeave();
			taxi.becomeAvailableForExternalControl(ContextCreator.getZoneContext().get(1));
			assertFalse(taxi.isOnRoad());
			assertNull(terminal.firstLane().firstVehicle());
			assertTrue(taxi.needsDeadEndReturn());
			assertEquals(18, taxi.getDeparturableExcursionTicks());
			return new Branch(taxi, exit, upstream, terminal);
		}

		@ParameterizedTest
		@ValueSource(booleans = {true, false})
		void deadEndReturnSkipsTheCompletedRoadAndExcludesIdleTime(boolean parked) {
			Branch branch = deadEndBranch();
			ElectricTaxi taxi = branch.taxi();
			if (parked) taxi.getParked(ContextCreator.getZoneContext().get(1));
			ContextCreator.initTick -= 50;
			taxi.servePassenger(List.of(new Request(1, 1, branch.exit().getID(), road.getID(), 1)));
			assertSame(branch.exit(), taxi.getRecoveryRoad());
			assertEquals(18, taxi.getRecoveryReadyTick() - ContextCreator.getCurrentTick());
			assertFalse(taxi.enterNetwork(road));
			assertFalse(taxi.enterNetwork(branch.exit()));
			ContextCreator.initTick -= 18;
			assertTrue(taxi.enterNetwork(branch.exit()));
			assertEquals(1, taxi.getPickupRequests());
			assertFalse(taxi.needsDeadEndReturn());
			assertFalse(taxi.hasPendingRecovery());
			assertSame(branch.exit(), taxi.getRoad());
		}

		@Test
		void taxiQueryReportsTheDeadEndDelayOnlyUntilReentry() {
			road.setOrigID("B");
			Branch branch = deadEndBranch();
			ElectricTaxi taxi = branch.taxi();
			String ids = "[" + taxi.getID() + "]";
			JsonObject idle = message(false, "taxi", ids).getAsJsonArray("data").get(0).getAsJsonObject();
			assertEquals("B", idle.get("lastDeparturableRoadId").getAsString());
			assertEquals(18 * GlobalVariables.SIMULATION_STEP_SIZE, idle.get("deadEndRecoverySeconds").getAsDouble(), EPS);
			assertFalse(idle.has("returnJunctionRoadId"));
			assertFalse(idle.has("returnWaitSeconds"));
			taxi.servePassenger(List.of(new Request(1, 1, branch.exit().getID(), road.getID(), 1)));
			ContextCreator.initTick -= 18;
			JsonObject ready = message(false, "taxi", ids).getAsJsonArray("data").get(0).getAsJsonObject();
			assertEquals("B", ready.get("lastDeparturableRoadId").getAsString());
			assertEquals(0, ready.get("deadEndRecoverySeconds").getAsDouble(), EPS);
			assertTrue(taxi.enterNetwork(branch.exit()));
			JsonObject active = message(false, "taxi", ids).getAsJsonArray("data").get(0).getAsJsonObject();
			assertFalse(active.has("lastDeparturableRoadId"));
			assertFalse(active.has("deadEndRecoverySeconds"));
			for (JsonObject row : List.of(idle, ready, active)) {
				assertFalse(row.has("pickupAtRoadEntry"));
				assertFalse(row.has("canContinueFromArrival"));
			}
			assertEquals("roadEntry", ContextCreator.getCapabilities().get("taxiPickupLocation"));
		}

		@Test
		void pickupOnTheReturnRoadRequiresDrivingToItsUpstreamRoadFirst() {
			Branch branch = deadEndBranch();
			ElectricTaxi taxi = branch.taxi();
			taxi.servePassenger(List.of(new Request(1, 1, road.getID(), branch.exit().getID(), 1)));
			List<Road> loop = List.of(branch.exit(), branch.upstream(), road);
			assertEquals(loop, taxi.getRecoveryPath());
			ContextCreator.initTick -= 18;
			assertTrue(taxi.enterNetwork(branch.exit()));
			assertEquals(loop, taxi.getRoadPath());
			for (Road leg : List.of(branch.exit(), branch.upstream())) {
				assertEquals(0, taxi.getPickupRequests());
				taxi.removeFromCurrentLane();
				leg.teleportVehicle(taxi, leg.firstLane(), 0);
				assertTrue(taxi.changeRoad());
				assertTrue(taxi.changeRoad());
			}
			assertSame(road, taxi.getRoad());
			assertEquals(1, taxi.getPickupRequests());
			assertEquals(road.getLength(), taxi.getDistanceToNextJunction(), EPS);
		}

		@Test
		void arrivalAtTheReturnJunctionConsumesTheDelayOnlyOnce() {
			Branch branch = deadEndBranch();
			ElectricTaxi taxi = branch.taxi();
			taxi.relocation(1, road.getID());
			assertFalse(taxi.processDeadEndReturn(road));
			ContextCreator.initTick -= 18;
			assertFalse(taxi.enterNetwork(road));
			boolean control = GlobalVariables.REPOSITIONING_CONTROLLED_BY_CONTROL_APIS;
			try {
				GlobalVariables.REPOSITIONING_CONTROLLED_BY_CONTROL_APIS = true;
				GlobalVariables.CHARGING_CONTROLLED_BY_CONTROL_APIS = true;
				assertTrue(taxi.processDeadEndReturn(road));
			} finally {
				GlobalVariables.REPOSITIONING_CONTROLLED_BY_CONTROL_APIS = control;
			}
			assertFalse(taxi.isOnRoad());
			assertEquals(road.getEndCoord(), taxi.getCurrentCoord());
			assertFalse(taxi.hasPendingRecovery());
			assertEquals(0, taxi.getDeparturableExcursionTicks());
			taxi.servePassenger(List.of(new Request(1, 1, road.getID(), branch.exit().getID(), 1)));
			assertEquals(ContextCreator.getCurrentTick(), taxi.getRecoveryReadyTick());
			assertEquals(0.0, taxi.getReturnWaitSeconds(), EPS);
			assertSame(branch.exit(), taxi.getRecoveryRoad());
			assertEquals(List.of(branch.exit(), branch.upstream(), road), taxi.getRecoveryPath());
		}

		@Test
		void unreachablePickupReleasesTaxiWithoutBoardingOrRepeatingReturnDelay() {
			Branch branch = deadEndBranch();
			ElectricTaxi taxi = branch.taxi();
			Request failed = new Request(1, 1, road.getID(), branch.exit().getID(), 1);
			assertTrue(taxi.canServe(failed, true));
			lane.getUpStreamLanes().clear();
			assertFalse(taxi.canServe(failed, true));
			// A previously queued pickup can also become impossible after matching.
			ContextCreator.getVehicleContext().removeAvailableTaxi(taxi, 1);
			taxi.servePassenger(List.of(failed));
			ContextCreator.initTick -= 18;
			assertTrue(taxi.processDeadEndReturn(road));
			assertEquals(0, taxi.getPickupRequests());
			assertEquals(0, taxi.getPassNum());
			assertFalse(taxi.hasPassengerAssignments());
			assertNull(ContextCreator.getVehicleContext().getPickupTaxiForRequest(failed.getID()));
			assertEquals(0, ContextCreator.getZoneContext().get(1).getFutureSupply());
			assertEquals(1, ContextCreator.getVehicleContext().getAvailableTaxiZone(taxi.getID()));
			assertFalse(ContextCreator.getRoadContext().hasEnteringVehicleRegistration(taxi));
			assertEquals(0, taxi.getReturnWaitSeconds(), EPS);
			RouteContext.updateTopology(() -> lane.addUpStreamLane(branch.upstream().firstLane().getID()));
			road.addVehicleToDepartureMap();
			assertNull(road.departureVehicleQueueHead());
			taxi.servePassenger(List.of(new Request(1, 1, branch.exit().getID(), road.getID(), 1)));
			assertEquals(0, taxi.getReturnWaitSeconds(), EPS);
			assertSame(branch.exit(), taxi.getRecoveryRoad());
			ContextCreator.initTick--;
			assertTrue(taxi.enterNetwork(branch.exit()));
			assertEquals(1, taxi.getPickupRequests());
		}

		@Test
		void taxiPickupRequiresBothDirectionsButDropoffCanBeTerminal() {
			Branch branch = deadEndBranch();
			Zone zone = ContextCreator.getZoneContext().get(1);
			zone.setClosestRoad(road.getID(), false);
			zone.addNeighboringLink(road.getID(), false);
			zone.setClosestRoad(branch.terminal().getID(), true);
			zone.addNeighboringLink(branch.terminal().getID(), true);
			road.setCanBeDest(false);
			assertTrue(road.canBeTripOrigin());
			assertFalse(road.canBeTaxiPickup());
			assertFalse(zone.newTaxiRequest(zone, 1, true).hasTaxiEndpoints());
			assertEquals(road.getID(), zone.sampleRoad(false));
			zone.addNeighboringLink(branch.exit().getID(), false);
			for (boolean shared : List.of(true, false)) {
				Request p = zone.newTaxiRequest(zone, 1, shared);
				assertTrue(p.hasTaxiEndpoints());
				assertEquals(branch.exit().getID(), p.getOriginRoad());
				assertEquals(branch.terminal().getID(), p.getDestRoad());
			}
		}

		@Test
		void automaticDispatchSkipsAnUnreachablePartyWithoutConsumingTheTaxi() {
			Branch branch = deadEndBranch();
			ElectricTaxi taxi = branch.taxi();
			Zone zone = ContextCreator.getZoneContext().get(1);
			lane.getUpStreamLanes().clear();
			Request failed = new Request(1, 1, road.getID(), branch.exit().getID(), 2);
			Request valid = new Request(1, 1, branch.exit().getID(), branch.upstream().getID(), 1);
			zone.setNRequestForTaxi(2);
			ContextCreator.getVehicleContext().registerPendingTaxiRequest(failed, 1, "queue");
			assertFalse(zone.assignTaxi(taxi, List.of(failed)));
			assertNull(ContextCreator.getVehicleContext().getPendingTaxiRequest(failed.getID()));
			assertEquals(1, zone.getTaxiRequestNum());
			assertEquals(1, zone.getFutureSupply());
			assertEquals(0, taxi.getMatchedRequests());
			assertEquals(1, ContextCreator.getVehicleContext().getAvailableTaxiZone(taxi.getID()));
			assertTrue(zone.assignTaxi(taxi, List.of(valid)));
			assertEquals(0, zone.getTaxiRequestNum());
			assertEquals(1, taxi.getPassNum());
			assertEquals(1, taxi.getMatchedRequests());
			assertSame(valid, taxi.getToBoardRequests().peek());
			assertSame(branch.exit(), taxi.getRecoveryRoad());
		}

		@Test
		void requestLogDistinguishesFailedPickupsFromUnfinishedRequests(@TempDir Path directory) throws Exception {
			Branch branch = deadEndBranch();
			Zone zone = ContextCreator.getZoneContext().get(1);
			Request failed = new Request(1, 1, road.getID(), branch.exit().getID(), 1);
			Request waiting = new Request(1, 1, branch.exit().getID(), road.getID(), 1);
			Request assigned = new Request(1, 1, branch.exit().getID(), branch.upstream().getID(), 2);
			String previousPath = GlobalVariables.AGG_DEFAULT_PATH;
			AggregatedLogger previous = ContextCreator.agg_logger;
			try {
				GlobalVariables.AGG_DEFAULT_PATH = directory.toString();
				ContextCreator.agg_logger = new AggregatedLogger();
				lane.getUpStreamLanes().clear();
				zone.setNRequestForTaxi(2);
				assertFalse(zone.assignTaxi(branch.taxi(), List.of(failed)));
				assertTrue(zone.assignTaxi(branch.taxi(), List.of(assigned)));
				zone.insertTaxiPass(waiting);
				ContextCreator.agg_logger.recordUnfinishedTrips();
			} finally {
				if (ContextCreator.agg_logger != previous) ContextCreator.agg_logger.close();
				GlobalVariables.AGG_DEFAULT_PATH = previousPath;
				ContextCreator.agg_logger = previous;
			}
			try (var paths = Files.walk(directory)) {
				Path csv = paths.filter(p -> p.getFileName().toString().startsWith("RequestLog-")).findFirst().orElseThrow();
				var rows = Files.readAllLines(csv);
				assertTrue(rows.get(0).endsWith(",vehID,vehType,status"));
				assertEquals(4, rows.size());
				var status = new HashMap<Integer, String>();
				for (String row : rows.subList(1, rows.size())) {
					String[] fields = row.split(",");
					assertEquals(12, fields.length);
					assertEquals("-1", fields[8]);
					status.put(Integer.valueOf(fields[1]), fields[11]);
				}
				assertEquals("not servable", status.get(failed.getID()));
				assertEquals("ongoing", status.get(assigned.getID()));
				assertEquals("waiting", status.get(waiting.getID()));
			}
		}

		private Road passengerRoute() {
			lane.getDownStreamLanes().clear();
			add(road, List.of(), List.of());
			Road next = add(road(20, 102, 0, 100), List.of(road), List.of(road));
			RouteContext.createRoute();
			return next;
		}

		@ParameterizedTest
		@ValueSource(ints = {5, 100})
		void pickupOccursOnConnectorExitAndKeepsTheWholeRoadAhead(int length) {
			lane.getDownStreamLanes().clear();
			add(road, List.of(), List.of());
			Road pickup = add(road(20, 102, 0, length), List.of(road), List.of());
			Road destination = add(road(30, 104 + length, 0, 100), List.of(pickup), List.of(road));
			RouteContext.createRoute();
			ElectricTaxi taxi = taxi();
			road.teleportVehicle(taxi, lane, 0);
			taxi.servePassenger(List.of(new Request(1, 1, pickup.getID(), destination.getID(), 1)));
			assertEquals(0, taxi.getDistToTravel(), EPS);
			assertEquals(pickup.getStartCoord(), taxi.getDestCoord());
			assertEquals(Vehicle.RoadTransitionOutcome.ROAD_CHANGED, taxi.changeRoadWithOutcome());
			assertTrue(taxi.isOnConnector());
			assertEquals(0, taxi.getPickupRequests());
			int trips = taxi.getNumTrips();
			assertEquals(Vehicle.RoadTransitionOutcome.ROAD_CHANGED, taxi.changeRoadWithOutcome());
			assertSame(pickup, taxi.getRoad());
			assertTrue(taxi.isOnLane());
			assertEquals(length, taxi.getDistanceToNextJunction(), EPS);
			assertEquals(1, taxi.getPickupRequests());
			assertEquals(Vehicle.OCCUPIED_TRIP, taxi.getState());
			assertEquals(trips + 1, taxi.getNumTrips());
			assertEquals(0, taxi.getAccummulatedDistance(), EPS);
			assertEquals(length + destination.getLength(), taxi.getDistToTravel(), EPS);
			assertEquals(destination.getEndCoord(), taxi.getDestCoord());
			assertSame(destination, taxi.getNextRoad());
			assertFalse(taxi.hasPendingRecovery());
			assertFalse(ContextCreator.getRoadContext().hasEnteringVehicleRegistration(taxi));
		}

		@ParameterizedTest
		@ValueSource(booleans = {true, false})
		void sameRoadPickupBoardsAtEntryAndDropsOffAtTheFarEnd(boolean queued) {
			Road next = passengerRoute();
			ElectricTaxi taxi = taxi();
			taxi.servePassenger(List.of(new Request(1, 1, road.getID(), road.getID(), 1)));
			ContextCreator.initTick--;
			assertTrue(taxi.enterNetwork(road));
			assertEquals(1, taxi.getPickupRequests());
			assertEquals(0, taxi.getDropoffRequests());
			assertEquals(road.getLength() - taxi.length(), taxi.getDistanceToNextJunction(), EPS);
			Request second = new Request(1, 1, next.getID(), road.getID(), 1);
			if (queued) taxi.queuePassengerAfterCurrentTrip(second);
			taxi.removeFromCurrentLane();
			road.teleportVehicle(taxi, lane, 0);
			boolean dispatch = GlobalVariables.DISPATCHING_CONTROLLED_BY_CONTROL_APIS;
			try {
				GlobalVariables.DISPATCHING_CONTROLLED_BY_CONTROL_APIS = true;
				GlobalVariables.CHARGING_CONTROLLED_BY_CONTROL_APIS = true;
				assertEquals(Vehicle.RoadTransitionOutcome.ARRIVED, taxi.changeRoadWithOutcome());
				if (!queued) {
					assertTrue(taxi.isDormantOnRoad());
					assertTrue(taxi.canContinueFromArrival());
					taxi.servePassenger(List.of(second));
				}
			} finally {
				GlobalVariables.DISPATCHING_CONTROLLED_BY_CONTROL_APIS = dispatch;
			}
			assertEquals(1, taxi.getDropoffRequests());
			assertEquals(Vehicle.PICKUP_TRIP, taxi.getState());
			assertSame(road, taxi.getRoad());
			assertFalse(taxi.hasPendingRecovery());
			assertSame(next, taxi.getNextRoad());
			assertEquals(Vehicle.RoadTransitionOutcome.ROAD_CHANGED, taxi.changeRoadWithOutcome());
		}

		@Test
		void pickupBehindTheTaxiRequiresReturningToTheEntrance() {
			Road next = passengerRoute();
			ElectricTaxi taxi = taxi();
			road.teleportVehicle(taxi, lane, 0);
			taxi.servePassenger(List.of(new Request(1, 1, road.getID(), next.getID(), 1)));
			assertEquals(0, taxi.getPickupRequests());
			assertEquals(List.of(road, next, road), taxi.getRoadPath());
			assertEquals(next.getLength(), taxi.getDistToTravel(), EPS);
		}

		@ParameterizedTest
		@ValueSource(ints = {0, 1, 2})
		void rerouteUsesOnlyReachableExitsWhenTwoLaneChangesWillNotFit(int room) {
			lane.getDownStreamLanes().clear();
			Lane middle = addLane(road, 102, 0, 3.5, 100);
			Lane far = addLane(road, 103, 0, 7, 100);
			middle.getDownStreamLanes().clear();
			far.getDownStreamLanes().clear();
			add(road, List.of(), List.of());
			Road slow = road(20, 102, 0, 100);
			Road fast = road(30, 102, 0, 100);
			Road direct = road(40, 102, 0, 100);
			slow.setSpeedLimit(2);
			fast.setSpeedLimit(10);
			direct.setSpeedLimit(30);
			for (Road exit : List.of(slow, fast, direct)) add(exit, List.of(road), List.of());
			Road destination = add(road(50, 204, 0, 100), List.of(slow, fast, direct), List.of(road));
			lane.getDownStreamLanes().clear();
			lane.addDownStreamLane(slow.firstLane().getID());
			lane.addDownStreamLane(fast.firstLane().getID());
			middle.addDownStreamLane(slow.firstLane().getID());
			far.addDownStreamLane(direct.firstLane().getID());
			ContextCreator.getRoadContext().rebuildConnectorTopology();
			RouteContext.createRoute();

			Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
			double remaining = room * car.laneChangeRoom() + 1;
			road.teleportVehicle(car, lane, remaining);
			car.setDestRoad(destination);
			car.rerouteAndSetNextRoad();
			Road expected = room < 2 ? fast : direct;
			assertEquals(List.of(road, expected, destination), car.getRoadPath());
			assertSame(expected.firstLane(), car.getNextLane());
			assertEquals(room < 2, car.isInCorrectLane());
			assertSame(lane, car.getLane());
			assertEquals(remaining + 200, car.getDistToTravel(), EPS);
		}

		@Test
		void explicitDepartureAfterArrivalStillQueuesANewTraversal() {
			passengerRoute();
			Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
			road.teleportVehicle(car, lane, 0);
			car.reachDestButNotLeave();
			car.departure(road);
			assertFalse(car.isOnRoad());
			assertTrue(car.hasPendingRecovery());
			assertTrue(ContextCreator.getRoadContext().isEnteringVehicleRegistered(road, car));
		}

		// The nearest road starts beside the requested one, but it leads elsewhere.
		@Test
		void carLeavesFromTheFirstLongEnoughRoadOnItsRoute() {
			lane.getDownStreamLanes().clear();
			Road nearest = add(road, List.of(), List.of());
			Road tooShort = add(road(20, 0, 1, 4), List.of(), List.of());
			Road onRoute = add(road(30, 6, 1, 50), List.of(tooShort), List.of());
			Road destination = add(road(40, 58, 1, 50), List.of(onRoute), List.of(tooShort));
			Road back = add(road(50, 110, 1, 50), List.of(destination), List.of(nearest));
			assertTrue(back.canBeDest() && nearest.canBeDest());
			city().registerAddedRoad(road(60, 102, 0, 50), List.of(nearest), List.of(tooShort), null, null);
			assertTrue(nearest.canBeTripOrigin() && onRoute.canBeTripOrigin() && tooShort.canBeTripOrigin());
			RouteContext.createRoute();
			for (Road goal : new Road[] {destination, null}) {
				Vehicle car = new Vehicle(Vehicle.GV, 0, 5.5);
				car.setDestRoad(goal);
				car.setCurrentCoord(tooShort.getStartCoord());
				car.departure(tooShort);
				Road expected = goal == null ? nearest : onRoute;
				assertEquals(expected.getID(), car.getOriginRoad());
				assertTrue(ContextCreator.getRoadContext().isEnteringVehicleRegistered(expected, car));
			}
		}

		// The pocket starts at a junction where other traffic arrives, but only the closed entrance leads into it.
		@Test
		void roadWithoutAnyTurnIntoItCannotBeADestination() {
			lane.getDownStreamLanes().clear();
			Road main = add(road, List.of(), List.of());
			Road loop = add(road(20, 102, 0, 100), List.of(main), List.of(main));
			Road closedEntrance = add(road(30, 0, 5, 100), List.of(), List.of(loop));
			Road pocket = add(road(40, 102, 5, 100), List.of(closedEntrance), List.of());
			Road behind = add(road(50, 204, 5, 100), List.of(pocket), List.of(main));
			assertEquals(main.getDownStreamJunction(), pocket.getUpStreamJunction());
			RouteContext.createRoute();
			for (Road reachable : List.of(main, loop)) assertTrue(reachable.canBeTripDestination());
			for (Road unreachable : List.of(closedEntrance, pocket, behind)) {
				assertFalse(unreachable.canBeTripDestination(), Road.label(unreachable));
				assertNull(RouteContext.shortestPathRoute(main, unreachable, null));
			}
			for (Road each : List.of(main, loop, closedEntrance, pocket, behind)) assertTrue(each.canBeOrigin());
		}
	}

	/** A step that reaches the end of a segment continues on the next one. */
	@Nested
	class StepAcrossSegments {
		// Generated connector lengths assume a sphere. Movement follows the ellipsoid.
		private static final double CONNECTOR_EPS = 0.003;
		private Lane receiving;
		private Road next;

		@BeforeEach
		void network() {
			installVehicleContext();
			GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		}

		private Vehicle carTwoMetersBeforeJunction(double speed) {
			receiving = connectTo(100);
			next = receiving.getRoad();
			Vehicle car = approaching(lane, next, 2);
			car.setState(Vehicle.PRIVATE_TRIP);
			car.assignNextLane();
			car.setSpeed(speed);
			return car;
		}

		private void step(Vehicle car) {
			car.move();
			ContextCreator.getVehicleContext().executeGlobalTransfers();
			ContextCreator.initTick++;
		}

		@Test
		void stepCanEndOnTheConnector() {
			Vehicle car = carTwoMetersBeforeJunction(15); // 3 m per step
			step(car);
			ConnectorRoad connector = assertInstanceOf(ConnectorRoad.class, car.getRoad());
			assertSame(connector, car.getCurrentConnector());
			assertEquals(car.getLane().getLength() - 1, car.getDistanceToNextJunction(), EPS);
			assertEquals(1.0 / 3, car.getLinkTravelTime(), EPS);
		}

		@Test
		void roundingNeverLeavesTheCarBeyondTheConnector() {
			Vehicle car = carTwoMetersBeforeJunction(19.9925); // 1.5 mm before the end of the 2 m connector
			step(car);
			assertInstanceOf(ConnectorRoad.class, car.getRoad());
			assertEquals(0, car.getDistanceToNextJunction());
			step(car);
			assertSame(next, car.getRoad());
			assertEquals(100 - 2 * 3.9985 + 4, car.getDistanceToNextJunction(), CONNECTOR_EPS);
		}

		@Test
		void carThatEndsItsStepAtTheEndOfTheConnectorEntersTheNextRoadInTheSameStep() {
			Vehicle car = carTwoMetersBeforeJunction(19.996); // counts as arrived within 1 mm
			step(car);
			assertSame(next, car.getRoad());
			assertEquals(100, car.getDistanceToNextJunction(), CONNECTOR_EPS);
			step(car);
			assertEquals(100 - 3.9992, car.getDistanceToNextJunction(), CONNECTOR_EPS);
		}

		@Test
		void carDoesNotRunIntoAVehicleThatCrossedEarlierInTheSameTick() {
			Vehicle car = carTwoMetersBeforeJunction(30);
			car.move();
			Vehicle other = new Vehicle(Vehicle.GV, 0, 5);
			next.teleportVehicle(other, receiving, 94); // its rear is 1 m behind the entrance
			ContextCreator.getVehicleContext().executeGlobalTransfers();
			assertSame(receiving, car.getLane());
			assertSame(other, receiving.firstVehicle());
			assertSame(car, receiving.lastVehicle());
			assertEquals(99, car.getDistanceToNextJunction(), CONNECTOR_EPS);
			assertTrue(car.getDistanceToNextJunction() >= 99, "no overlap");
			assertEquals(20, car.currentSpeed(), 0.05); // 5 m in 0.2 s from 30 m/s
		}

		@Test
		void redLightStillStopsTheStep() {
			Vehicle car = carTwoMetersBeforeJunction(30);
			Junction junction = ContextCreator.getJunctionContext().get(1);
			junction.setControlType(Junction.StaticSignal);
			boolean[] red = {true};
			junction.setSignal(road.getID(), next.getID(), new Signal(7, "test", List.of(15, 5, 20), 0) {
				@Override public int getState() {
					return red[0] ? Signal.Red : Signal.Green;
				}
			});
			step(car);
			assertSame(road, car.getRoad());
			assertEquals(0, car.getDistanceToNextJunction(), EPS);
			assertEquals(0, car.currentSpeed(), EPS);
			red[0] = false;
			step(car);
			assertInstanceOf(ConnectorRoad.class, car.getRoad());
			assertEquals(car.getLane().getLength(), car.getDistanceToNextJunction(), EPS, "no movement is left over");
		}

		@Test
		void externallyControlledRoadReceivesTheCarAtItsEntrance() {
			Vehicle car = carTwoMetersBeforeJunction(30);
			next.setControlType(Road.COSIM);
			step(car);
			step(car);
			assertSame(next, car.getRoad());
			assertEquals(100, car.getDistanceToNextJunction(), EPS);
		}
	}

	private void installVehicleContext() {
		String shape = GlobalVariables.ZONES_SHAPEFILE, csv = GlobalVariables.ZONES_CSV;
		try {
			GlobalVariables.ZONES_SHAPEFILE = GlobalVariables.ZONES_CSV = "";
			ContextCreator.getCityContext().addSubContext(new ZoneContext());
		} finally {
			GlobalVariables.ZONES_SHAPEFILE = shape;
			GlobalVariables.ZONES_CSV = csv;
		}
		ContextCreator.getCityContext().addSubContext(new VehicleContext(true));
	}

	@Test
	void connectingAndRestoringReplayTheSameFirstDriver() {
		installVehicleContext();
		String shape = GlobalVariables.CHARGER_SHAPEFILE, csv = GlobalVariables.CHARGER_CSV;
		var background = ContextCreator.background_traffic;
		String expected = SnapshotUtil.serializeRandom(GlobalVariables.RandomGenerator);
		Random noise = BSMDataStream.getRandom();
		try {
			GlobalVariables.CHARGER_SHAPEFILE = GlobalVariables.CHARGER_CSV = "";
			ContextCreator.getCityContext().addSubContext(new ChargingStationContext());
			ContextCreator.getCityContext().addSubContext(new SignalContext());
			var baseline = SnapshotUtil.captureToMemory();
			assertEquals(expected, SnapshotUtil.serializeRandom(GlobalVariables.RandomGenerator));
			// Startup connects after taking the baseline. Reset keeps the same socket.
			new QueryMessageHandler();
			assertEquals(expected, SnapshotUtil.serializeRandom(GlobalVariables.RandomGenerator));
			Vehicle first = new Vehicle(Vehicle.GV, 0, 5);
			ContextCreator.getRoadContext().markRoadActive(road);
			SnapshotUtil.restoreToCurrentContexts(baseline);
			assertEquals(0, ContextCreator.getRoadContext().getActiveRoadCount());
			assertTrue(ContextCreator.getRoadContext().getTravelTimeEstimatorRoadsSnapshot().isEmpty());
			Vehicle replay = new Vehicle(Vehicle.GV, 0, 5);
			assertEquals(first.getID(), replay.getID());
			assertEquals(SnapshotUtil.serializeRandom(first.getRandomCarFollow()),
					SnapshotUtil.serializeRandom(replay.getRandomCarFollow()));
		} finally {
			GlobalVariables.CHARGER_SHAPEFILE = shape;
			GlobalVariables.CHARGER_CSV = csv;
			ContextCreator.background_traffic = background;
			BSMDataStream.setRandom(noise);
		}
	}

	private Vehicle routedCar(Road target) {
		installVehicleContext();
		road.setControlType(Road.COSIM);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		ContextCreator.getVehicleContext().registerPrivateGV(42, car);
		road.teleportVehicle(car, lane, 1);
		car.setRoadPath(new ArrayList<>(List.of(road, target)));
		car.setNextRoadDirectly(target);
		return car;
	}

	@SuppressWarnings("unchecked")
	private JsonObject observe(double x, double y, String fields) {
		Coordinate point = at(x, y);
		JSONObject request = new JSONObject();
		request.put("data", "[{\"vehicleId\":42,\"isPrivate\":true,\"x\":" + point.x +
				",\"y\":" + point.y + ",\"bearing\":90,\"speed\":7" + fields + "}]");
		String response = new ControlMessageHandler().handleMessage("teleportCoSimVeh", request);
		var data = JsonParser.parseString(response).getAsJsonObject().getAsJsonArray("data");
		assertNotNull(data, response);
		return data.get(0).getAsJsonObject();
	}

	private static final String PROJECT = ",\"pos_ref\":\"frontBumper\",\"segmentResolution\":\"routeProjection\"";

	@SuppressWarnings("unchecked")
	private static JsonObject message(boolean control, String operation, String data) {
		JSONObject request = new JSONObject();
		request.put("data", data);
		String result = control ? new ControlMessageHandler().handleMessage(operation, request)
				: new QueryMessageHandler().handleMessage(operation, request);
		return JsonParser.parseString(result).getAsJsonObject();
	}

	@Nested
	class FacilityRemoval {
		private final BusSchedule previousSchedule = ContextCreator.bus_schedule;

		@BeforeEach
		void noScheduledRoutes() {
			ContextCreator.bus_schedule = new BusSchedule() {
				@Override public void readEventFile() {}
			};
		}

		@AfterEach
		void restoreSchedule() {
			ContextCreator.bus_schedule = previousSchedule;
		}

		/** Removal commands are queued until the scheduler reaches a tick boundary. */
		private static JsonObject removalResult(String operation, int id) throws Exception {
			var response = new FutureTask<>(() -> message(true, operation, "[" + id + "]"));
			Thread.startVirtualThread(response);
			var scheduler = new ContextCreator();
			while (!response.isDone()) {
				scheduler.updateLaneAccess();
				Thread.sleep(1);
			}
			var reply = response.get();
			assertTrue(reply.has("data"), reply::toString);
			return reply.getAsJsonArray("data").get(0).getAsJsonObject();
		}

		@Test
		void zoneRemovalChecksIncomingTransfersAssignedPassengersAndVehiclePlans() throws Exception {
			installVehicleContext();
			var origin = new Zone(1, -1, 0);
			var destination = new Zone(2, -1, 0);
			ContextCreator.getZoneContext().put(1, origin);
			ContextCreator.getZoneContext().put(2, destination);
			var request = new Request(1, 2, road.getID(), road.getID(), 1);
			destination.insertBusPass(new Request(1, 3, road.getID(), road.getID(), 1));
			assertZoneRemovalBlocked("pending or assigned requests");
			destination.getToAddBusRequestQueue().clear();
			origin.insertBusPass(request);
			assertZoneRemovalBlocked("pending or assigned requests");
			var taxi = new ElectricTaxi();
			ContextCreator.getVehicleContext().registerTaxi(taxi);
			taxi.getOnBoardRequests().add(origin.getToAddBusRequestQueue().remove());
			assertZoneRemovalBlocked("pending or assigned requests");
			taxi.getOnBoardRequests().clear();
			taxi.addPlan(2, road.getID(), 0);
			assertZoneRemovalBlocked("active vehicle plans");
		}

		private static void assertZoneRemovalBlocked(String reason) throws Exception {
			var result = removalResult("removeZone", 2);
			assertEquals("error", result.get("status").getAsString());
			assertEquals("Zone is referenced by " + reason, result.get("message").getAsString());
			assertNotNull(ContextCreator.getZoneContext().get(2));
		}

		@Test
		void roadRemovalChecksSharedRequestsAndPrivateVehicleRoutes() throws Exception {
			installVehicleContext();
			var city = ContextCreator.getCityContext();
			city.addSubContext(new NodeContext());
			city.registerAddedRoad(road, List.of(), List.of(), null, null);
			var zone = new Zone(1, -1, 0) {
				void share(Request request) { addSharableTaxiPass(request, request.getDestZone()); }
			};
			ContextCreator.getZoneContext().put(1, zone);
			var request = new Request(1, 2, 99, road.getID(), 1);
			request.setMaxWaitingTime(123);
			zone.share(request);
			assertEquals(1, zone.getTaxiRequestNum());
			assertEquals(123, request.getMaxWaitingTime());
			var result = removalResult("removeRoad", road.getID());
			assertEquals("Road is referenced by pending or assigned requests", result.get("message").getAsString());
			zone.getSharableRequestForTaxi().clear();
			var car = new Vehicle(Vehicle.GV, 0);
			car.setRoadPath(List.of(road));
			ContextCreator.getVehicleContext().registerPrivateGV(42, car);
			result = removalResult("removeRoad", road.getID());
			assertEquals("Road is referenced by active vehicle plans", result.get("message").getAsString());
			assertSame(road, ContextCreator.getRoadContext().get(road.getID()));
		}

		@Test
		void stationRemovalChecksFutureStopsEvenBeforeChargingStarts() throws Exception {
			installStations(station(-1, 1, 1));
			var car = carToZone1(80);
			ContextCreator.getVehicleContext().registerPrivateEV(42, car);
			car.addPlan(-1, road.getID(), 0);
			var result = removalResult("removeChargingStation", -1);
			assertEquals("A vehicle is en route to this charging station", result.get("message").getAsString());
			assertNotNull(ContextCreator.getChargingStationContext().get(-1));
		}
	}

	@Test
	void mixedVehicleQueriesUseEachReferenceAndThePreviousHeading() {
		Vehicle car = routedCar(connectTo(100).getRoad());
		car.setBearing(0);
		car.syncPreviousEpochCoord();
		car.setBearing(90);
		var result = message(false, "vehicle", """
				[{"vehicleId":42,"isPrivate":true},
				 {"vehicleId":42,"isPrivate":true,"pos_ref":"center"},
				 {"vehicleId":42,"isPrivate":true,"pos_ref":"rearBumper"},
				 {"vehicleId":42,"isPrivate":true,"pos_ref":"left"}]
				""");
		assertEquals("partial", result.get("status").getAsString(), result.toString());
		var records = result.getAsJsonArray("data");
		String[] names = {"frontBumper", "center", "rearBumper"};
		for (int i = 0; i < names.length; i++) {
			var r = records.get(i).getAsJsonObject();
			assertEquals(names[i], r.get("pos_ref").getAsString());
			assertEquals(99 - 2.5*i, r.get("x").getAsDouble()*METERS_PER_DEGREE, EPS);
			assertEquals(99, r.get("prevX").getAsDouble()*METERS_PER_DEGREE, EPS);
			assertEquals(1 + 2.5*i, r.get("distanceToSegmentEnd").getAsDouble(), EPS);
			assertEquals("10", r.get("segmentId").getAsString());
			assertEquals(records.get(0).getAsJsonObject().get("originX"), r.get("originX"));
		}
		assertEquals("INVALID_POSITION_REFERENCE", records.get(3).getAsJsonObject().get("errorCode").getAsString());
		assertX(99, car.getFrontCoord());
	}

	private JsonObject vehicleRoute() {
		return message(false, "vehicleRoute", "[{\"vehicleId\":42,\"isPrivate\":true}]")
				.getAsJsonArray("data").get(0).getAsJsonObject();
	}

	@Test
	void routeForecastBlendsRedWaitOnlyIntoTheUnobservedApproach() {
		installVehicleContext();
		Road next = connectTo(100).getRoad();
		Vehicle car = approaching(lane, next, 100);
		ContextCreator.getVehicleContext().registerPrivateGV(42, car);
		Junction junction = ContextCreator.getJunctionContext().get(road.getDownStreamJunction());
		junction.setControlType(Junction.StaticSignal);
		JsonObject baseline = vehicleRoute();
		double freeFlow = baseline.get("travelTime").getAsDouble();
		double approach = road.getTravelTime();
		// Half the arrivals see red. Their conditional wait is uniform on [0, 20] seconds.
		Signal signal = new Signal(7, "test", List.of(15, 5, 20), 0);
		junction.setSignal(road.getID(), next.getID(), signal);
		JsonObject forecast = vehicleRoute();
		assertEquals(freeFlow + 5.0, forecast.get("travelTime").getAsDouble(), EPS);
		assertEquals(freeFlow + 5.0 + 1.2815515655446004 * Math.sqrt(200.0 / 3.0 - 25.0),
				forecast.get("travelTimeP90").getAsDouble(), EPS);
		assertEquals(baseline.get("connectorTravelTime"), forecast.get("connectorTravelTime"));
		// A slow car passes only during the first 2 s of yellow, so 23 of 40 s are closed for it.
		assertEquals(23 * 23 / 80.0, signal.redWait(8.16).meanSeconds(), EPS);
		assertEquals(approach, road.getTravelTime(), EPS);
		// Three completed observations carry as much weight as the prior.
		road.restoreTravelTimeEstimatorState(approach, 0, 3, 0, 0, 0.5, 0, 0, 0, 0,
				0, 0, 0, approach, null, null);
		assertEquals(freeFlow + 2.5, vehicleRoute().get("travelTime").getAsDouble(), EPS);
		junction.setControlType(Junction.NoControl);
		assertEquals(freeFlow, vehicleRoute().get("travelTime").getAsDouble(), EPS);
	}

	@Test
	@SuppressWarnings("unchecked")
	void routeQueryHonorsPositionReferencesWithoutChangingTheRoute() {
		routedCar(connectTo(100).getRoad());
		JSONObject request = new JSONObject();
		request.put("pos_ref", "rearBumper");
		request.put("data", """
				[{"vehicleId":42,"isPrivate":true},
				 {"vehicleId":42,"isPrivate":true,"pos_ref":"center"}]
				""");
		var result = JsonParser.parseString(new QueryMessageHandler().handleMessage("vehicleRoute", request))
				.getAsJsonObject();
		var rows = result.getAsJsonArray("data");
		var rear = rows.get(0).getAsJsonObject();
		var center = rows.get(1).getAsJsonObject();
		assertEquals(6, rear.get("distanceToSegmentEnd").getAsDouble(), EPS);
		assertEquals(3.5, center.get("distanceToSegmentEnd").getAsDouble(), EPS);
		assertTrue(rear.has("segmentIds"), result.toString());
		assertEquals(rear.get("segmentIds"), center.get("segmentIds"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void initializationUsesRequestedLengthForOverlapBeforeRegistering() throws Exception {
		Road target = connectTo(100).getRoad();
		Vehicle leader = routedCar(target);
		// Populate the same external road index that the network loader normally builds.
		Field index = CityContext.class.getDeclaredField("origRoadID_RoadID");
		index.setAccessible(true);
		((java.util.Map<String, Integer>) index.get(ContextCreator.cityContext))
				.put(target.getOrigID(), target.getID());
		target.setNeighboringZone(1, true);
		ContextCreator.getZoneContext().put(1, new Zone(1, -1, 0));
		// The leader occupies [94, 99]. The 8 m candidate's center is at 91,
		// so only its translated front (95) reaches the leader.
		var result = message(true, "initializeCoSimVeh", """
				[{"vehicleId":43,"vehicleLength":8,"segmentId":"10","destinationRoadId":"20",
				  "pos_ref":"center","x":%s,"y":0,"bearing":90,"speed":0}]
				""".formatted(at(91, 0).x));
		var record = result.getAsJsonArray("data").get(0).getAsJsonObject();
		assertEquals("POSE_OVERLAP", record.get("errorCode").getAsString(), result.toString());
		assertNull(ContextCreator.getVehicleContext().getPrivateVehicle(43));
		assertX(99, leader.getFrontCoord());
	}

	@Test
	void centerAndRearObservationsCrossBoundariesWithTheFront() {
		Road target = connectTo(100).getRoad();
		Vehicle car = routedCar(target);
		String route = ",\"segmentResolution\":\"routeProjection\"";
		var center = observe(98.5, 0, route + ",\"pos_ref\":\"center\"");
		assertEquals("connector", center.get("segmentType").getAsString(), center.toString());
		assertEquals("center", center.get("pos_ref").getAsString());
		assertX(101, car.getFrontCoord());
		assertX(98.5, car.getCenterCoord());
		assertEquals(3.5, center.get("distanceToSegmentEnd").getAsDouble(), 0.001);
		var rear = observe(98, 0, route + ",\"pos_ref\":\"rearBumper\"");
		assertTrue(rear.get("releasedFromCoSim").getAsBoolean());
		assertSame(target, car.getRoad());
		assertX(103, car.getFrontCoord());
		assertEquals(104, rear.get("distanceToSegmentEnd").getAsDouble(), 0.001);
		assertX(98, car.getRearCoord());
	}

	@Test
	void digitalTwinConvertsBeforeClampingAndBeforeMatching() {
		installVehicleContext();
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		ContextCreator.getVehicleContext().registerPrivateGV(42, car);
		road.teleportVehicle(car, lane, 40);
		JsonObject result = message(true, "teleportDigitalTwinVeh", """
				[{"vehicleId":42,"isPrivate":true,"positionType":"segment","segmentId":"10",
				  "pos_ref":"rearBumper","distanceToSegmentEnd":104},
				 {"vehicleId":42,"isPrivate":true,"positionType":"segment","segmentId":"10",
				  "pos_ref":"center","distanceToSegmentEnd":1}]
				""");
		assertEquals("ok", result.get("status").getAsString(), result.toString());
		var first = result.getAsJsonArray("data").get(0).getAsJsonObject();
		var second = result.getAsJsonArray("data").get(1).getAsJsonObject();
		assertFalse(first.get("distanceClamped").getAsBoolean());
		assertEquals(104, first.get("distanceToSegmentEnd").getAsDouble());
		assertTrue(second.get("distanceClamped").getAsBoolean());
		assertEquals(1, second.get("requestedDistance").getAsDouble());
		assertEquals(2.5, second.get("distanceToSegmentEnd").getAsDouble());
		assertX(100, car.getFrontCoord());
		car.setBearing(270);
		var coordinate = message(true, "teleportDigitalTwinVeh", """
				[{"vehicleId":42,"isPrivate":true,"positionType":"coordinate","x":%s,"y":0,
				  "bearing":90,"pos_ref":"center"}]
				""".formatted(at(12.5, 0).x));
		assertEquals("ok", coordinate.get("status").getAsString(), coordinate.toString());
		assertX(15, car.getFrontCoord());
		assertEquals(87.5, coordinate.getAsJsonArray("data").get(0).getAsJsonObject()
				.get("distanceToSegmentEnd").getAsDouble(), EPS);
	}

	@Test
	@SuppressWarnings("unchecked")
	void invalidFleetReferencesExplainTheFailure() {
		JSONObject request = new JSONObject();
		request.put("data", List.of(1, 2));
		request.put("pos_ref", List.of("center"));
		for (String operation : List.of("taxi", "bus", "availableTaxis", "almostFinishedTaxis")) {
			var result = JsonParser.parseString(new QueryMessageHandler().handleMessage(operation, request))
					.getAsJsonObject();
			assertEquals("error", result.get("status").getAsString(), operation);
			assertEquals("INVALID_POSITION_REFERENCE", result.get("errorCode").getAsString(), operation);
			assertTrue(result.get("message").getAsString().contains("pos_ref"), operation);
		}
	}

	@Test
	void invalidSnapshotReferenceIsRejectedBeforeAdvancing() {
		int tick = ContextCreator.getCurrentTick();
		JsonObject result = message(true, "advanceAndSnapshot", """
				{"commandId":"invalid-ref","taxiIds":[1,2],"pos_ref":["center"]}
				""");
		assertEquals("error", result.get("status").getAsString());
		assertTrue(result.get("message").getAsString().contains("pos_ref"));
		assertEquals(tick, ContextCreator.getCurrentTick());
	}

	@Test
	@SuppressWarnings("unchecked")
	void projectedCoordinatesAndTrailsRoundTripWithoutDoubleOffset(@TempDir Path dir) throws Exception {
		Vehicle car = routedCar(connectTo(100).getRoad());
		SumoXML.data = new SumoXML(Files.writeString(dir.resolve("local.net.xml"), """
				<net><location netOffset="0,0" convBoundary="0,0,200,100"
				projParameter="+proj=tmerc +lat_0=0 +lon_0=0 +k=1"/></net>
				""").toString());
		var response = message(true, "teleportCoSimVeh", """
				[{"vehicleId":42,"isPrivate":true,"pos_ref":"rearBumper",
				 "x":70,"y":0,"z":4,"bearing":90,"speed":3,"transformCoordinates":true,
				 "segmentResolution":"routeProjection"}]
				""");
		assertEquals("ok", response.get("status").getAsString(), response.toString());
		assertX(75, car.getFrontCoord());
		var query = message(false, "vehicle", """
				[{"vehicleId":42,"isPrivate":true,"pos_ref":"rearBumper","transformCoordinates":true}]
				""").getAsJsonArray("data").get(0).getAsJsonObject();
		assertEquals(70, query.get("x").getAsDouble(), EPS);
		assertEquals(70, query.get("prevX").getAsDouble(), EPS);
		assertEquals(4, query.get("z").getAsDouble(), EPS);
		JSONObject request = new JSONObject();
		request.put("pos_ref", "center");
		var bridge = new QueryMessageHandler().handleMessage("coSimVehicle", request);
		var row = JsonParser.parseString(bridge).getAsJsonObject().getAsJsonArray("data").get(0).getAsJsonObject();
		assertEquals(72.5, row.getAsJsonArray("coordinateTrail").get(0).getAsJsonArray().get(0).getAsDouble(), EPS);
		assertEquals(27.5, row.get("distanceToSegmentEnd").getAsDouble(), EPS);
		assertX(75, car.getFrontCoord());
	}

	@Test
	void chargingComesBeforeTripsAlreadyQueued() {
		var station = new ChargingStation(-1, 1, 1, 0, 0.3, 0.5);
		station.setClosestRoad(road.getID(), true);
		var policy = new ChargingVehicleBehavior() {
			@Override
			public String name() { return "TEST"; }
			@Override
			public boolean needsCharging(ElectricVehicle ev, BooleanSupplier canBeSpared) { return true; }
			@Override
			public int chargerType(ElectricVehicle ev) { return ChargingStation.L3; }
			@Override
			public ChargingStation selectStation(ElectricVehicle ev, int chargerType) { return station; }
		};
		var car = new ElectricVehicle(Vehicle.EV, 0) {
			@Override public ChargingVehicleBehavior charging() { return policy; }
		};
		car.initializePlan(1, road.getID(), 0);
		car.addPlan(2, road.getID(), 0);
		car.setNextPlan();
		car.addPlan(3, road.getID(), 0); // requested during the trip to zone 2
		assertTrue(car.enterNetwork(road, lane));

		car.goCharging();
		assertTrue(car.isOnChargingRoute());
		assertEquals(-1, car.getDestID());
		assertEquals(List.of(-1, 2, 3), car.getPlan().stream().map(Plan::getDestZoneID).toList());
	}

	private static void installStations(ChargingStation... stations) {
		String shape = GlobalVariables.CHARGER_SHAPEFILE, csv = GlobalVariables.CHARGER_CSV;
		try {
			GlobalVariables.CHARGER_SHAPEFILE = GlobalVariables.CHARGER_CSV = "";
			ContextCreator.getCityContext().addSubContext(new ChargingStationContext());
		} finally {
			GlobalVariables.CHARGER_SHAPEFILE = shape;
			GlobalVariables.CHARGER_CSV = csv;
		}
		for (ChargingStation station : stations) ContextCreator.getChargingStationContext().put(station.getID(), station);
	}

	private ChargingStation station(int id, int numL2, int numL3) {
		return station(id, numL2, numL3, 0);
	}

	private ChargingStation station(int id, int numL2, int numL3, int numBus) {
		var station = new ChargingStation(id, numL2, numL3, numBus, 0.3, 0.5);
		station.setCoord(at(50, 0));
		station.setClosestRoad(road.getID(), true);
		station.setClosestRoad(road.getID(), false);
		return station;
	}

	private static final class TestEV extends ElectricVehicle {
		boolean forbidChargingPolicy;

		TestEV() { super(Vehicle.EV, 0); }

		@Override public ChargingVehicleBehavior charging() {
			if (forbidChargingPolicy) fail("An explicit charger type must bypass the vehicle's charging policy");
			return super.charging();
		}
	}

	/** A private EV on the road towards zone 1, with its battery at the given percentage. */
	private TestEV carToZone1(double battery) {
		installVehicleContext();
		ContextCreator.getZoneContext().put(1, new Zone(1, -1, 0));
		var car = new TestEV();
		car.setBatteryLevel(battery);
		car.initializePlan(1, road.getID(), 0);
		car.addPlan(1, road.getID(), 0);
		car.setNextPlan();
		car.setState(Vehicle.PRIVATE_TRIP);
		assertTrue(car.enterNetwork(road, lane));
		return car;
	}

	@ParameterizedTest
	@CsvSource({"0,false", "0,true", "5,false", "5,true"}) // short of energy on the way, or low only once there
	void lowCarChargesUnlessTheControllerOwnsCharging(double battery, boolean controlled) {
		GlobalVariables.CHARGING_CONTROLLED_BY_CONTROL_APIS = controlled;
		installStations(station(-1, 1, 1));
		var car = carToZone1(battery);
		if (battery > 0) car.reachDest();
		assertEquals(!controlled, car.isOnChargingRoute());
	}

	@ParameterizedTest
	@CsvSource({"0", "5"}) // charges on the way, or once the trip is over
	void aChargingStopDoesNotCountATripTwice(double battery) {
		installStations(station(-1, 0, 1));
		var car = carToZone1(battery);
		var zone = ContextCreator.getZoneContext().get(1);
		boolean arrivedFirst = battery > 0;
		if (arrivedFirst) car.reachDest();
		assertEquals(arrivedFirst ? 1 : 0, zone.arrivedPrivateEVTrip);

		car.reachDest(); // at the station
		car.setBatteryLevel(90);
		car.finishCharging(-1, "L3");
		assertEquals(arrivedFirst ? Vehicle.CHARGING_TRIP : Vehicle.PRIVATE_TRIP, car.getState());
		ContextCreator.initTick -= 1000; // the way back starts now
		assertTrue(car.enterNetwork(road));
		car.reachDest();
		assertEquals(1, zone.arrivedPrivateEVTrip);
		assertEquals(Vehicle.NONE_OF_THE_ABOVE, car.getState());
		assertFalse(car.isOnRoad());
	}

	@Test
	void chargingStopSurvivesACheckpoint() throws Exception {
		installVehicleContext();
		var restore = SnapshotUtil.class.getDeclaredMethod("restoreEVFields", ElectricVehicle.class, java.util.HashMap.class);
		restore.setAccessible(true);
		var car = new ElectricVehicle(Vehicle.EV, 0);
		car.initializePlan(1, road.getID(), 0);
		car.setState(Vehicle.NONE_OF_THE_ABOVE);
		car.planCharging(station(-1, 1, 1), ChargingStation.L3, 1, road.getID());
		var saved = SnapshotUtil.snapshotVehicle(car);
		var copy = new ElectricVehicle(Vehicle.EV, 0);
		restore.invoke(null, copy, saved);
		assertEquals(ChargingStation.L3, copy.getChargerType());
		assertEquals(Vehicle.NONE_OF_THE_ABOVE, copy.getStateBeforeCharging());

		saved.keySet().removeAll(List.of("chargerType", "stateBeforeCharging")); // as in older files
		var legacy = new ElectricVehicle(Vehicle.EV, 0);
		restore.invoke(null, legacy, saved);
		assertEquals(ChargingStation.NONE_OF_THE_ABOVE, legacy.getChargerType());
		assertEquals(Vehicle.PRIVATE_TRIP, legacy.getStateBeforeCharging());
	}

	@ParameterizedTest
	@CsvSource({"1,true", "1,false", "6,true", "6,false"}) // with a passenger, or on the way to one
	void taxiResumesItsPassengerTripAfterCharging(int state, boolean onRoad) {
		installStations(station(-1, 1, 1));
		installVehicleContext();
		var zone = new Zone(1, 5, 0);
		zone.setClosestRoad(road.getID(), true);
		ContextCreator.getZoneContext().put(1, zone);
		var taxi = new ElectricTaxi(8);
		taxi.initializePlan(1, road.getID(), 0);
		taxi.setState(state);
		(state == Vehicle.OCCUPIED_TRIP ? taxi.getOnBoardRequests() : taxi.getToBoardRequests())
				.add(new Request(1, 1, road.getID(), road.getID(), 1));
		zone.addFutureSupply(); // as when the request was matched
		ContextCreator.getVehicleContext().registerTaxi(taxi);
		// The interrupted taxi has not yet entered its pickup road.
		if (onRoad) road.teleportVehicle(taxi, lane, 50);

		var reply = message(true, "goCharging", "[{\"vehicleId\":" + taxi.getID() + ",\"isPrivate\":false,\"chargingStationId\":-1}]");
		assertEquals("ok", reply.getAsJsonArray("data").get(0).getAsJsonObject().get("status").getAsString());
		ContextCreator.initTick -= 1000;
		if (!onRoad) assertTrue(taxi.enterNetwork(road));
		taxi.reachDest(); // at the station
		taxi.finishCharging(-1, "L3");
		assertEquals(state, taxi.getState());
		ContextCreator.initTick -= 1000;
		assertTrue(taxi.enterNetwork(road));
		if (state == Vehicle.PICKUP_TRIP) assertEquals(1, zone.taxiPickedUpRequest);
		assertEquals(Vehicle.OCCUPIED_TRIP, taxi.getState());
		taxi.reachDest();
		assertEquals(1, zone.taxiServedRequest);
		assertFalse(taxi.hasPassengerAssignments());
		assertEquals(0, zone.getFutureSupply());
	}

	@ParameterizedTest
	@CsvSource({"true", "false"})
	void chargingOnRequestKeepsLaterTrips(boolean onRoad) {
		installStations(station(-1, 1, 1));
		var car = carToZone1(80);
		ContextCreator.getVehicleContext().registerPrivateEV(42, car);
		if (!onRoad) car.leaveNetwork(); // still waiting to depart
		car.addPlan(7, road.getID(), 0);
		message(true, "goCharging", "[{\"vehicleId\":42,\"isPrivate\":true,\"chargingStationId\":-1}]");
		assertEquals(List.of(-1, 1, 7), car.getPlan().stream().map(Plan::getDestZoneID).toList());
	}

	@ParameterizedTest
	@CsvSource({"false", "true"})
	void lowCarFinishesItsTripIfNoChargerIsUsable(boolean stationOffTheNetwork) {
		var remote = new ChargingStation(-1, 1, 1, 0, 0.3, 0.5);
		remote.setCoord(at(50, 0));
		installStations(stationOffTheNetwork ? new ChargingStation[] {remote} : new ChargingStation[0]);
		var car = carToZone1(5);
		car.reachDest();
		assertFalse(car.isOnRoad());
		assertEquals(Vehicle.NONE_OF_THE_ABOVE, car.getState());
	}

	private static int queueJoined(ChargingStation station, int chosen) {
		var car = new ElectricVehicle(Vehicle.EV, 0);
		car.setChargerType(chosen);
		station.receiveEV(car);
		station.processToAddEV();
		return station.getQueuedL2Count() == 1 ? ChargingStation.L2 : ChargingStation.L3;
	}

	@ParameterizedTest
	@CsvSource({"0", "1"})
	void stationAssignsAChargerOnlyIfTheChosenTypeIsMissing(int chosen) {
		int other = 1 - chosen;
		var random = new Random() {
			int draws;
			@Override public double nextDouble() {
				draws++;
				return other == ChargingStation.L2 ? 0.0 : Math.nextDown(1.0);
			}
		};
		var both = station(-1, 1, 1);
		both.setRandom(random);
		assertEquals(chosen, queueJoined(both, chosen));
		var onlyOther = station(-1, chosen, other);
		onlyOther.setRandom(random);
		assertEquals(other, queueJoined(onlyOther, chosen));
		assertEquals(0, random.draws);
		var undecided = station(-1, 1, 1);
		undecided.setRandom(random);
		assertEquals(other, queueJoined(undecided, ChargingStation.NONE_OF_THE_ABOVE));
		assertEquals(1, random.draws);
	}

	@ParameterizedTest
	@CsvSource({"0", "1"})
	void privateCarsAvoidTheTypeWithALongQueue(int busy) {
		var slow = station(-1, 1, 0);
		var fast = station(-2, 0, 1);
		installStations(slow, fast);
		for (int i = 0; i < 100; i++) {
			(busy == ChargingStation.L2 ? slow.getQueueL2() : fast.getQueueL3()).add(new ElectricVehicle(Vehicle.EV, 0));
		}
		var car = new ElectricVehicle(Vehicle.EV, 0);
		car.setCurrentCoord(at(0, 0));
		for (int i = 0; i < 20; i++) assertEquals(1 - busy, new PrivateCharging().chargerType(car));
	}

	@Test
	void invalidChargerTypesFailIndividuallyBeforeChangingTheTrip() {
		installStations(station(-1, 1, 1));
		var car = carToZone1(80);
		ContextCreator.getVehicleContext().registerPrivateEV(42, car);
		car.forbidChargingPolicy = true;
		var reply = message(true, "goCharging", """
				[{"vehicleId":42,"isPrivate":true,"chargerType":-1},
				 {"vehicleId":42,"isPrivate":true,"chargerType":3},
				 {"vehicleId":42,"isPrivate":true,"chargerType":2},
				 {"vehicleId":42,"isPrivate":true,"chargerType":0.5},
				 {"vehicleId":42,"isPrivate":true,"chargerType":"L3"},
				 {"vehicleId":42,"isPrivate":true,"chargerType":null},
				 {"vehicleId":42,"isPrivate":true,"chargerType":1}]
				""");
		assertEquals("partial", reply.get("status").getAsString(), reply.toString());
		var results = reply.getAsJsonArray("data");
		assertEquals(7, results.size());
		for (int i = 0; i < 6; i++) {
			var result = results.get(i).getAsJsonObject();
			assertEquals("error", result.get("status").getAsString());
			assertEquals("INVALID_CHARGER_TYPE", result.get("errorCode").getAsString());
		}
		assertEquals("ok", results.get(6).getAsJsonObject().get("status").getAsString());
		assertEquals(List.of(-1, 1), car.getPlan().stream().map(Plan::getDestZoneID).toList());
	}

	@ParameterizedTest
	@CsvSource({"0,0", "1,0", "0,-2", "1,-2"})
	void explicitChargerTypeBypassesVehicleBehaviorAndDeterminesQueue(int type, int stationId) {
		var near = station(-1, 1, 1);
		var far = station(-2, 1, 1);
		far.setCoord(at(500, 0));
		installStations(near, far);
		var car = carToZone1(80);
		ContextCreator.getVehicleContext().registerPrivateEV(42, car);
		car.forbidChargingPolicy = true;
		var reply = message(true, "goCharging", """
				[{"vehicleId":42,"isPrivate":true,"chargerType":%d,"chargingStationId":%d}]
				""".formatted(type, stationId));
		assertEquals("ok", reply.get("status").getAsString(), reply.toString());
		var selected = stationId == 0 ? near : far;
		assertEquals(selected.getID(), car.getDestID());
		assertEquals(type, car.getChargerType());
		car.reachDest();
		selected.processToAddEV();
		assertSame(car, (type == ChargingStation.L2 ? selected.getQueueL2() : selected.getQueueL3()).peek());
	}

	@ParameterizedTest
	@CsvSource({"0", "-1"})
	void explicitChargerTypeCannotFallBackToAnotherType(int stationId) {
		installStations(station(-1, 1, 0));
		var car = carToZone1(80);
		ContextCreator.getVehicleContext().registerPrivateEV(42, car);
		var reply = message(true, "goCharging", """
				[{"vehicleId":42,"isPrivate":true,"chargerType":1,"chargingStationId":%d}]
				""".formatted(stationId));
		var result = reply.getAsJsonArray("data").get(0).getAsJsonObject();
		assertEquals("error", result.get("status").getAsString());
		assertEquals("CHARGER_TYPE_UNAVAILABLE", result.get("errorCode").getAsString());
		assertFalse(car.isOnChargingRoute());
		assertEquals(List.of(1), car.getPlan().stream().map(Plan::getDestZoneID).toList());
	}

	@Test
	void parkedTaxiStaysAvailableUntilARequestedChargerIsFound() {
		installVehicleContext();
		var fast = station(-2, 0, 1);
		fast.setCoord(at(500, 0));
		installStations(station(-1, 1, 0), fast);
		var zone = new Zone(1, 5, 0);
		zone.setClosestRoad(road.getID(), true);
		zone.setClosestRoad(road.getID(), false);
		ContextCreator.getZoneContext().put(1, zone);
		var taxi = new ElectricTaxi(8);
		taxi.initializePlan(1, road.getID(), 0);
		assertTrue(zone.tryAddParkingVehicle());
		taxi.getParked(zone);
		var vehicles = ContextCreator.getVehicleContext();
		vehicles.registerTaxi(taxi);
		vehicles.addAvailableTaxi(taxi, 1);
		String request = """
				[{"vehicleId":%d,"isPrivate":false,"chargerType":1,"chargingStationId":%d}]
				""";
		var refused = message(true, "goCharging", request.formatted(taxi.getID(), -1));
		assertEquals("error", refused.getAsJsonArray("data").get(0).getAsJsonObject().get("status").getAsString());
		assertEquals(1, vehicles.getAvailableTaxiZone(taxi.getID()));
		assertEquals(1, zone.getParkingVehicleStock());

		var accepted = message(true, "goCharging", request.formatted(taxi.getID(), 0));
		assertEquals("ok", accepted.get("status").getAsString(), accepted.toString());
		assertEquals(fast.getID(), taxi.getDestID());
		assertEquals(ChargingStation.L3, taxi.getChargerType());
		assertNull(vehicles.getAvailableTaxiZone(taxi.getID()));
		assertEquals(0, zone.getParkingVehicleStock());
	}

	@Test
	void onlyBusChargersCanBeRequestedForBuses() {
		installVehicleContext();
		var near = station(-1, 0, 0, 1);
		var far = station(-2, 1, 1, 1);
		far.setCoord(at(500, 0));
		installStations(near, far);
		var bus = new ElectricBus(1, new ArrayList<>(), null);
		bus.initializePlan(1, road.getID(), 0);
		ContextCreator.getVehicleContext().registerBus(bus);
		var reply = message(true, "goCharging", """
				[{"vehicleId":%1$d,"isPrivate":false,"chargerType":0},
				 {"vehicleId":%1$d,"isPrivate":false,"chargerType":2}]
				""".formatted(bus.getID()));
		var results = reply.getAsJsonArray("data");
		assertEquals("INVALID_CHARGER_TYPE", results.get(0).getAsJsonObject().get("errorCode").getAsString());
		assertEquals("ok", results.get(1).getAsJsonObject().get("status").getAsString());
		assertEquals(ChargingStation.BUS, bus.getChargerType());
		assertEquals(near.getID(), bus.getDestID());
	}

	@Test
	void controllerChoosesTheChargerAndCannotPickAStationWithoutOne() {
		installStations(station(-1, 1, 1), station(-2, 0, 0, 1));
		var car = carToZone1(80);
		ContextCreator.getVehicleContext().registerPrivateEV(42, car);
		String request = "[{\"vehicleId\":42,\"isPrivate\":true,\"chargingStationId\":%d%s}]";

		var refused = message(true, "goCharging", request.formatted(-2, ",\"chargerLevel\":1"));
		assertEquals("error", refused.getAsJsonArray("data").get(0).getAsJsonObject().get("status").getAsString());
		assertFalse(car.isOnChargingRoute());
		for (String level : List.of(",\"chargerLevel\":1", "")) {
			car.setOnChargingRoute(false);
			var reply = message(true, "goCharging", request.formatted(-1, level));
			assertEquals("ok", reply.getAsJsonArray("data").get(0).getAsJsonObject().get("status").getAsString(), reply.toString());
			assertEquals(level.isEmpty() ? ChargingStation.NONE_OF_THE_ABOVE : ChargingStation.L3, car.getChargerType());
			car.setDestID(1);
		}
	}

	@Test
	void theNearestOfTheCheapestStationsIsChosen() {
		var near = station(-1, 1, 1);
		var far = station(-2, 1, 1);
		far.setCoord(at(5000, 0));
		installStations(near, far);
		var city = ContextCreator.getCityContext();
		assertSame(near, city.findCheapestChargingStation(at(0, 0), ChargingStation.L2));
		far.setPrice(ChargingStation.L2, 0.1);
		assertSame(far, city.findCheapestChargingStation(at(0, 0), ChargingStation.L2));
		assertSame(near, city.findNearestChargingStation(at(0, 0), ChargingStation.L2));
	}

	@Test
	void stationsAddedOrRemovedDuringTheRunCount() {
		installStations();
		var stations = ContextCreator.getChargingStationContext();
		var city = ContextCreator.getCityContext();
		assertNull(city.findNearestChargingStation(at(0, 0), ChargingStation.L3));
		var added = station(-1, 0, 1);
		stations.put(-1, added);
		assertSame(added, city.findNearestChargingStation(at(0, 0), ChargingStation.L3));
		stations.remove(-1);
		assertFalse(stations.hasCharger(ChargingStation.L3));
	}

	@Test
	@SuppressWarnings("unchecked")
	void taxiIdListsAcceptMixedReferencesAndUseActualLength() {
		installVehicleContext();
		ElectricTaxi taxi = new ElectricTaxi(8);
		ContextCreator.getVehicleContext().registerTaxi(taxi);
		road.teleportVehicle(taxi, lane, 50);
		JSONObject request = new JSONObject();
		request.put("data", List.of(taxi.getID(), taxi.getID()));
		request.put("pos_ref", List.of("center", "rearBumper"));
		var result = JsonParser.parseString(new QueryMessageHandler().handleMessage("taxi", request)).getAsJsonObject();
		assertEquals("ok", result.get("status").getAsString(), result.toString());
		var rows = result.getAsJsonArray("data");
		assertEquals(46, rows.get(0).getAsJsonObject().get("x").getAsDouble()*METERS_PER_DEGREE, EPS);
		assertEquals(58, rows.get(1).getAsJsonObject().get("distanceToSegmentEnd").getAsDouble(), EPS);
	}

	@Test
	void routeProjectionFollowsAnAdjacentLaneButCannotJumpAcrossTwoLanes() {
		Lane adjacent = addLane(road, 102, 0, 3.5, 100);
		Lane far = addLane(road, 103, 0, 7, 100);
		Vehicle car = routedCar(connectTo(100).getRoad());
		assertTrue(observe(95, 7, PROJECT).get("segmentRetained").getAsBoolean());
		assertSame(lane, car.getLane());
		assertTrue(observe(96, 3.5, PROJECT).get("segmentInferred").getAsBoolean());
		assertSame(adjacent, car.getLane());
		assertEquals(4, car.getDistanceToNextJunction(), 0.01);
		assertTrue(observe(97, 7, PROJECT).get("segmentInferred").getAsBoolean());
		assertSame(far, car.getLane());
	}

	@Test
	void legacyPoseWithoutSelectorsDoesNotReleaseToNative() {
		Vehicle car = routedCar(connectTo(100).getRoad());
		JsonObject response = observe(104, 0, "");
		assertTrue(response.get("segmentRetained").getAsBoolean());
		assertFalse(response.get("releasedFromCoSim").getAsBoolean());
		assertSame(road, car.getRoad());
		assertX(104, car.getFrontCoord());
	}

	@Test
	void routeProjectionKeepsExternalPoseAndReleasesOnceAtFrontCrossing() {
		Road target = connectTo(100).getRoad();
		Vehicle car = routedCar(target);
		assertTrue(observe(99, 12, PROJECT).get("segmentRetained").getAsBoolean());
		assertEquals(List.of(road, target), car.getRoadPathSnapshot());
		assertTrue(observe(100.01, 0, PROJECT).get("segmentInferred").getAsBoolean());
		assertSame(road, car.getRoad());
		JsonObject movement = observe(101, 0.25, PROJECT);
		assertEquals("connector", movement.get("segmentType").getAsString());
		assertEquals(1, car.getDistanceToNextJunction(), 0.01);
		assertSame(target, car.getNextRoad());
		assertTrue(at(101, 0.25).equals3D(car.getFrontCoord()));
		ConnectorRoad connector = car.getCurrentConnector();
		assertTrue(connector.hasActiveVehicles());
		assertTrue(observe(102.2, 0, PROJECT).get("releasedFromCoSim").getAsBoolean());
		assertFalse(connector.hasActiveVehicles());
		assertSame(target, car.getRoad());
		assertEquals(List.of(target), car.getRoadPathSnapshot());
		assertEquals(99.8, car.getDistanceToNextJunction(), 0.01);
		assertEquals(7, car.currentSpeed());
		assertEquals("VEHICLE_NOT_COSIM", observe(103, 0, PROJECT).get("errorCode").getAsString());
	}

	@Test
	void singleSampleCanCrossAWholeConnectorOntoAShortRoad() {
		Road target = connectTo(2).getRoad();
		Vehicle car = routedCar(target);
		assertEquals("INVALID_REQUEST", observe(103, 0, PROJECT + ",\"segmentId\":\"wrong\"").get("errorCode").getAsString());
		assertEquals("INVALID_REQUEST", observe(103, 0, ",\"pos_ref\":\"unrecognized\"").get("errorCode").getAsString());
		assertSame(road, car.getRoad());
		assertTrue(observe(103, 0, PROJECT).get("releasedFromCoSim").getAsBoolean());
		assertSame(target, car.getRoad());
		assertX(103, car.getCurrentCoord());
	}

	@Nested
	class FollowingModels {
		private final double sigma = GlobalVariables.KRAUSS_SIGMA;
		private final double action = GlobalVariables.KRAUSS_ACTION_STEP_LENGTH;
		private final double delta = GlobalVariables.IDM_DELTA;
		private final double hermanGap = GlobalVariables.HERMAN_MIN_GAP;
		private Vehicle ego;

		@BeforeEach
		void initialize() {
			GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
			GlobalVariables.KRAUSS_SIGMA = 0;
			GlobalVariables.KRAUSS_ACTION_STEP_LENGTH = 0;
			ego = new Vehicle(Vehicle.GV, 0, 5);
			ego.setDesiredSpeed(20);
			ego.setSpeed(10);
		}

		@AfterEach
		void resetParameters() {
			GlobalVariables.KRAUSS_SIGMA = sigma;
			GlobalVariables.KRAUSS_ACTION_STEP_LENGTH = action;
			GlobalVariables.IDM_DELTA = delta;
			GlobalVariables.HERMAN_MIN_GAP = hermanGap;
		}

		// First speed increment from SUMO 1.18.0 FCD, ballistic steps at 0.2 s.
		// Both vehicles have length 5, minGap 2.5, tau 1, accel 3, decel 4.5,
		// emergencyDecel 9, sigma 0, speedFactor 1, maxSpeed 20 on a level road.
		@ParameterizedTest
		@CsvSource({
			"10,10,12.6, 0.036313525, -0.140069915",
			"10,10,14,   0.538803695,  0.420918365",
			"10,10,16,   1.224179010,  0.981445310",
			"10,10,20,   2.499694910,  1.640625000",
			"10,10,30,   3.000000000,  2.291666665",
			"10, 8,18,   0.538803695,  0.667140840",
			"10,12,17,   3.000000000,  1.819946100",
			" 5, 0,12,   0.999454525,  0.512133115",
			" 0, 0, 5,   2.999142785,  2.250000000",
			"10, 0,60,   3.000000000,  2.244464920",
			"19,19,40,   3.000000000, -0.310237500"
		})
		void firstStepMatchesBallisticReference(double v, double leader, double gap, double krauss, double idm) {
			ego.setSpeed(v);
			var front = new Vehicle.FollowingLeader(gap, leader, 0, 4.5);
			assertEquals(krauss, Behaviors.carFollowing("KRAUSS").acceleration(ego, front), 1e-7);
			assertEquals(idm, Behaviors.carFollowing("IDM").acceleration(ego, front), 1e-7);
		}

		@ParameterizedTest
		@CsvSource({"KRAUSS,334.498994933,10.000002881", "IDM,334.090055410,10.000000312"})
		void thirtySecondsBehindAConstantSpeedLeader(String name, double position, double speed) {
			// Same ballistic trace, this time through Vehicle's leader lookup,
			// acceleration planning and movement rather than just the equations.
			road = new Road(40, 1000);
			ContextCreator.getRoadContext().put(road.getID(), road);
			lane = addLane(road, 401, 0, 0, 1000);
			road.setCoords(lane.getCoords());
			Vehicle leader = new Vehicle(Vehicle.GV, 0, 5);
			road.teleportVehicle(leader, lane, 948);
			leader.setSpeed(10);
			var model = Behaviors.carFollowing(name);
			Vehicle car = new Vehicle(Vehicle.GV, 0, 5) {
				@Override protected CarFollowingBehavior carFollowing() { return model; }
			};
			road.teleportVehicle(car, lane, 985);
			car.setState(Vehicle.PRIVATE_TRIP);
			car.setDesiredSpeed(20);
			car.setSpeed(12);
			for (int tick = 0; tick < 150; tick++) {
				car.calcAccState();
				car.move();
				leader.updateCoordByDx(2);
				leader.setSpeed(10);
				assertTrue(car.gapDistance(leader) >= 2.5);
			}
			assertEquals(position, 1000 - car.getDistanceToNextJunction(), 1e-4);
			assertEquals(speed, car.currentSpeed(), 1e-4);
		}

		@Test
		void kraussRetainsAnActionAcrossReloadAndRechecksEmergencyBraking() {
			GlobalVariables.KRAUSS_ACTION_STEP_LENGTH = 1;
			GlobalVariables.KRAUSS_SIGMA = 0.5;
			var model = Behaviors.carFollowing("KRAUSS");
			double acc = model.acceleration(ego, null);
			assertTrue(acc > 0 && acc < ego.baseMaxAcceleration());
			var state = new java.util.HashMap<String, Object>();
			ego.saveDrivingState(state);
			Vehicle resumed = new Vehicle(Vehicle.GV, 0, 5);
			resumed.setSpeed(10);
			resumed.setDesiredSpeed(20);
			resumed.restoreDrivingState(state);
			assertEquals(acc, model.acceleration(resumed, null));
			assertEquals(-9, model.acceleration(resumed, new Vehicle.FollowingLeader(2, 0, 0, 4.5)));
			for (int i = 0; i < 2; i++) assertEquals(acc, model.acceleration(resumed, null));
			assertNotEquals(acc, model.acceleration(resumed, null));
		}

		@Test
		void idmUsesConfiguredFreeAccelerationExponent() {
			GlobalVariables.IDM_DELTA = 6;
			assertEquals(3 * (1 - Math.pow(0.5, 6)), Behaviors.carFollowing("IDM").acceleration(ego, null), EPS);
		}

		@Test
		void hermanUsesSeparateCalibrationsForClosingAndOpening() {
			var model = Behaviors.carFollowing("HERMAN");
			assertEquals(-GlobalVariables.ALPHA_DEC * Math.pow(10, GlobalVariables.BETA_DEC)
					/ Math.pow(10, GlobalVariables.GAMMA_DEC),
					model.acceleration(ego, new Vehicle.FollowingLeader(10, 9, 0, 4.5)), EPS);
			assertEquals(GlobalVariables.ALPHA_ACC * Math.pow(10, GlobalVariables.BETA_ACC)
					/ Math.pow(10, GlobalVariables.GAMMA_ACC),
					model.acceleration(ego, new Vehicle.FollowingLeader(10, 11, 0, 4.5)), EPS);
			assertEquals(ego.calcFreeFlowRate(), model.acceleration(ego, null));
		}

		@Test
		void hermanLimitsFreeFlowOnlyWhenStoppingSpaceRunsOut() {
			var model = Behaviors.carFollowing("HERMAN");
			ego.setSpeed(30);
			ego.setDesiredSpeed(30);
			GlobalVariables.HERMAN_MIN_GAP = 2.5;
			assertEquals(0, model.acceleration(ego, new Vehicle.FollowingLeader(130, 0, 0, 4)), EPS);
			// 118 m is outside the 1.36 s following regime. Coasting another 6 m
			// would leave less than the 112.5 m braking distance plus clearance.
			assertTrue(model.acceleration(ego, new Vehicle.FollowingLeader(118, 0, 0, 4)) < 0);
			assertEquals(0, model.acceleration(ego, new Vehicle.FollowingLeader(118, 30, 0, 4)), EPS);
			assertEquals(-4, model.acceleration(ego, new Vehicle.FollowingLeader(1, 0, 0, 4)), EPS);
		}

		@ParameterizedTest
		@CsvSource({"30,0.2,2.5", "15,0.5,1.0", "8,0.1,2.5", "25,1.0,2.5"})
		void hermanStopsBeforeAQueueWithoutEmergencyPositionClamping(double speed, float step, double gap) {
			GlobalVariables.SIMULATION_STEP_SIZE = step;
			GlobalVariables.HERMAN_MIN_GAP = gap;
			road = new Road(40, 1000);
			ContextCreator.getRoadContext().put(road.getID(), road);
			lane = addLane(road, 401, 0, 0, 1000);
			road.setCoords(lane.getCoords());
			Vehicle leader = new Vehicle(Vehicle.GV, 0, 5);
			road.teleportVehicle(leader, lane, 575);
			Vehicle car = hermanFollower(980, speed);
			assertEquals(400, car.gapDistance(leader), EPS);
			for (int tick = 0; tick < 90 / step; tick++) {
				double before = car.currentSpeed();
				car.calcAccState();
				car.move();
				assertTrue(car.currentSpeed() >= before - 4 * step - EPS);
				assertTrue(car.gapDistance(leader) >= gap - EPS);
			}
			assertEquals(0, car.currentSpeed(), EPS);
			assertEquals(gap, car.gapDistance(leader), EPS);
		}

		@Test
		void hermanAnticipatesALeaderWithStrongerBrakes() {
			GlobalVariables.HERMAN_MIN_GAP = 2.5;
			Vehicle leader = new Vehicle(3, -6, Vehicle.GV, 0, 5);
			road.teleportVehicle(leader, lane, 65);
			leader.setSpeed(20);
			Vehicle car = hermanFollower(90, 20);
			// Equal speeds and a 20 m gap give a zero GHR response. The leader can
			// stop in only 33.3 m, so even one unbraked step would be too long.
			assertTrue(car.calcCarFollowingRate(leader) < 0);
			double dt = GlobalVariables.SIMULATION_STEP_SIZE;
			for (int tick = 0; tick < 60; tick++) {
				double before = car.currentSpeed();
				double speed = leader.currentSpeed();
				double next = Math.max(0, speed - 6 * dt);
				car.calcAccState();
				car.move();
				leader.updateCoordByDx((speed + next) * dt / 2);
				leader.setSpeed(next);
				assertTrue(car.currentSpeed() >= before - 4 * dt - EPS);
				assertTrue(car.gapDistance(leader) >= 2.5 - EPS);
			}
			assertEquals(0, car.currentSpeed(), EPS);
			assertEquals(2.5, car.gapDistance(leader), EPS);
			leader.updateCoordByDx(1);
			assertTrue(car.calcCarFollowingRate(leader) > 0);
		}

		private Vehicle hermanFollower(double remaining, double speed) {
			var model = Behaviors.carFollowing("HERMAN");
			Vehicle car = new Vehicle(Vehicle.GV, 0, 5) {
				@Override protected CarFollowingBehavior carFollowing() { return model; }
			};
			road.teleportVehicle(car, lane, remaining);
			car.setState(Vehicle.PRIVATE_TRIP);
			car.setDesiredSpeed(speed);
			car.setSpeed(speed);
			return car;
		}

		@Test
		void wiedemann74RespondsToPerceptibleClosingInsideTheFollowingBand() {
			var model = Behaviors.carFollowing("WIEDEMANN74");
			double bx = (2 + 3 * ego.wiedemann74Z()) * Math.sqrt(10);
			double gap = ego.wiedemann74Ax() + 1.05 * bx;
			ego.setAccRate(0.2);
			assertTrue(model.acceleration(ego, new Vehicle.FollowingLeader(gap, 10, 0, 4.5)) > 0);
			assertTrue(model.acceleration(ego, new Vehicle.FollowingLeader(gap, 9, 0, 4.5)) < 0);
		}

		@Test
		void wiedemann74KeepsItsOwnFollowingGapAtHighSpeed() {
			// AX + BX is about 21 m at 30 m/s. The added collision limit must not
			// stretch it toward the 30 m of a one-second reaction time.
			var model = Behaviors.carFollowing("WIEDEMANN74");
			ego.setDesiredSpeed(35);
			ego.setSpeed(30);
			ego.setAccRate(0.2);
			double gap = ego.wiedemann74Ax() + 1.05 * (2 + 3 * ego.wiedemann74Z()) * Math.sqrt(30);
			assertTrue(gap < 28);
			assertTrue(model.acceleration(ego, new Vehicle.FollowingLeader(gap, 30, 0, 4.5)) >= 0);
		}

		@Test
		void wiedemann99StartsBrakingForAStandingVehicleAtTheApproachThreshold() {
			// SUMO 1.18.0 also starts 80 m away from 10 m/s. The rate is
			// 0.5 v^2 / (gap - CC0 + 0.1).
			var model = Behaviors.carFollowing("WIEDEMANN99");
			assertTrue(model.acceleration(ego, new Vehicle.FollowingLeader(84, 0, 0, 4.5)) >= 0);
			assertEquals(-50 / 77.6, model.acceleration(ego, new Vehicle.FollowingLeader(79, 0, 0, 4.5)), 1e-3);
		}

		@Test
		void wiedemann99DistanceSensitivityUsesThePhysicalGapInHundredsOfMetres() {
			var model = Behaviors.carFollowing("WIEDEMANN99");
			ego.setAccRate(0.25);
			// At 13 m the closing threshold is 0.35 + 11.44 * 0.13^2 = 0.5433 m/s.
			assertTrue(model.acceleration(ego, new Vehicle.FollowingLeader(13, 9.5, 0, 4.5)) > 0);
			assertTrue(model.acceleration(ego, new Vehicle.FollowingLeader(13, 9.4, 0, 4.5)) < 0);
		}
	}

	private static final class W99Vehicle extends Vehicle {
		private static final CarFollowingBehavior MODEL = Behaviors.carFollowing("WIEDEMANN99");

		W99Vehicle(double length) { super(Vehicle.GV, 0, length); }

		@Override protected CarFollowingBehavior carFollowing() { return MODEL; }
	}

	private Vehicle w99Car(double remaining, double speed) {
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		Vehicle car = new W99Vehicle(5.5);
		road.teleportVehicle(car, lane, remaining);
		car.setState(Vehicle.PRIVATE_TRIP);
		car.setDesiredSpeed(20);
		car.setSpeed(speed);
		car.setAccRate(0);
		return car;
	}

	@ParameterizedTest
	@CsvSource({"1.501, -1", "5.37, -1", "5.37, 1"})
	void w99SettlesBehindStoppedLeaderWithoutCycling(double gap, int sign) throws Exception {
		Vehicle leader = w99Car(30, 0);
		Vehicle car = w99Car(35.5 + gap, 0);
		Field direction = Vehicle.class.getDeclaredField("wiedemannOscillationSign_");
		direction.setAccessible(true);
		direction.setDouble(car, sign);
		assertSame(leader, car.vehicleAhead());
		int starts = 0;
		for (int tick = 0; tick < 100; tick++) {
			boolean stopped = car.currentSpeed() <= EPS;
			car.calcAccState();
			car.move();
			if (stopped && car.currentSpeed() > EPS) starts++;
			double remaining = car.getDistanceToNextJunction() - leader.getRearDistanceToNextJunction();
			assertTrue(remaining >= GlobalVariables.WIEDEMANN99_CC0 - EPS);
		}
		assertEquals(gap > GlobalVariables.WIEDEMANN99_CC0 ? 1 : 0, starts);
		assertEquals(GlobalVariables.WIEDEMANN99_CC0, car.gapDistance(leader), 0.001);
		assertEquals(0, car.currentSpeed(), 0.001);
	}

	@Test
	void w99RespectsZeroDesiredSpeedAtRest() {
		Vehicle leader = w99Car(30, 0);
		Vehicle car = w99Car(39, 0);
		car.setDesiredSpeed(0);
		assertEquals(0, car.calcCarFollowingRate(leader), EPS);
	}

	@ParameterizedTest
	@CsvSource({"0.05, -1", "0.95, 1"})
	void w99AtMatchedSpeedOpensSmallGapsAndClosesLargeOnes(double fraction, int direction) {
		double speed = 5;
		double gap = GlobalVariables.WIEDEMANN99_CC0 + speed * GlobalVariables.WIEDEMANN99_CC1
				+ fraction * GlobalVariables.WIEDEMANN99_CC2;
		Vehicle leader = w99Car(30, speed);
		Vehicle car = w99Car(35.5 + gap, speed);
		assertTrue(direction * car.calcCarFollowingRate(leader) > 0);
	}

	@Test
	void w99QueueFollowsAndStopsAfterTheLeaderBrakes() {
		Vehicle[] cars = new Vehicle[6];
		for (int i = 0; i < cars.length; i++) cars[i] = w99Car(60 + 7 * i, 0);
		int[] starts = new int[cars.length];
		for (int tick = 1; tick <= 300; tick++) {
			double t = tick / 5.0;
			double speed = Math.max(0, Math.min(5, Math.min(t - 5, 20 - t)));
			for (int i = 1; i < cars.length; i++) cars[i].calcAccState();
			double dx = 0.5 * (cars[0].currentSpeed() + speed) * GlobalVariables.SIMULATION_STEP_SIZE;
			if (dx > 0) cars[0].updateCoordByDx(dx);
			cars[0].setSpeed(speed);
			for (int i = 1; i < cars.length; i++) {
				Vehicle car = cars[i];
				boolean stopped = car.currentSpeed() <= EPS;
				car.move();
				if (stopped && car.currentSpeed() > EPS) starts[i]++;
				assertTrue(car.getDistanceToNextJunction() >= cars[i-1].getRearDistanceToNextJunction() - EPS);
				if (t <= 5) assertEquals(0, starts[i]);
				if (t >= 10) assertEquals(1, starts[i]);
			}
		}
		for (int i = 1; i < cars.length; i++) {
			assertEquals(0, cars[i].currentSpeed(), 0.001);
			assertEquals(GlobalVariables.WIEDEMANN99_CC0, cars[i].gapDistance(cars[i-1]), 0.001);
		}
	}
}
