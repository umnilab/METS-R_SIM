package mets_r.mobility;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;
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
import mets_r.behavior.charging.PrivateCharging;
import mets_r.behavior.lanechanging.AhmedLaneChanging;
import mets_r.behavior.lanechanging.Lc2013LaneChanging;
import mets_r.communication.BSMDataStream;
import mets_r.facility.ChargingStation;
import mets_r.facility.ChargingStationContext;
import mets_r.facility.Signal;
import mets_r.facility.SignalContext;
import mets_r.data.input.BusSchedule;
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
	@CsvSource({"201, false", "301, false", "201, true", "301, true"})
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
	@CsvSource({"0, 3", "0, 1", "0.3, 0", "0.6, 0", "1, 0", "6, 0", "15, 0"})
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
	void carThatStopsHalfwayWaitsThereAtItsAngle() throws Exception {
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

		// Loading a checkpoint first puts the car straight in its lane.
		var saved = mets_r.SnapshotUtil.snapshotVehicle(car);
		double remaining = car.getDistanceToNextJunction();
		finishManeuver(car, target);
		car.leaveNetwork();
		Vehicle loaded = new Vehicle(Vehicle.GV, 0, 5.5);
		loaded.setState(Vehicle.PRIVATE_TRIP);
		road.teleportVehicle(loaded, lane, remaining);
		assertEquals(90, loaded.getBearing(), EPS);
		var load = mets_r.SnapshotUtil.class.getDeclaredMethod("restoreLaneChangeStates",
				ArrayList.class, java.util.HashMap.class);
		load.setAccessible(true);
		load.invoke(null, new ArrayList<>(List.of(saved)),
				new java.util.HashMap<>(java.util.Map.of(car.getID(), loaded)));
		assertEquals(0, ContextCreator.getCityContext().getDistance(stop, loaded.getCurrentCoord()), 1e-3);
		assertEquals(bearing, loaded.getBearing(), EPS);
		finishManeuver(loaded, target);
	}

	@ParameterizedTest
	@CsvSource({"0.3", "0.6", "2", "5", "15"})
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

	// Before, this car raced to the stop line and slid across while standing there.
	@Test
	void fastCarOnAShortRoadSlowsDownToChangeLanes() {
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		Lane target = addLane(road, 102, 0, 3.5, 100);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5.5);
		car.setState(Vehicle.PRIVATE_TRIP);
		road.teleportVehicle(car, lane, 9);
		car.setSpeed(12);
		assertTrue(car.changeLane(target));
		int steps = 0;
		for (; car.isLaneChanging(); steps++) moveWithoutSliding(car);
		assertTrue(steps * 0.2 > 3.5 - EPS, "the change keeps its normal duration");
		assertSame(target, car.getLane());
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
		assertTrue(car.changeLane(pair.adjacent()));
		finishManeuver(car, pair.adjacent());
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
	void followsThroughEmptyConnectorUsingItsLengthAndTheLeadersRearBumper() {
		Lane receiving = connectTo(100);
		Road next = receiving.getRoad();
		Vehicle car = approaching(lane, next, 12);
		assertNull(car.vehicleAhead());
		Vehicle bus = new Vehicle(Vehicle.EBUS, 0, 12);
		next.teleportVehicle(bus, receiving, 80);
		ConnectorRoad via = ContextCreator.getRoadContext().getConnector(road, next);
		double length = via.getPathLength(via.getPath(lane, receiving));
		assertTrue(length > 0);
		assertSame(bus, car.vehicleAhead());
		assertEquals(12 + length + 20 - 12, car.gapDistance(bus), EPS);
		assertNull(car.getNextLane(), "preview must not change the route-prepared lane");
		Vehicle local = approaching(lane, next, 4);
		assertSame(local, car.vehicleAhead());
		assertEquals(3, car.gapDistance(local), EPS);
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
		float probability = GlobalVariables.LANE_CHANGING_PROB_PART1;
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
			GlobalVariables.LANE_CHANGING_PROB_PART1 = probability;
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

	@ParameterizedTest
	@CsvSource({"85,1", "60,2"})
	void passingCanSelectAnotherReceivingLaneOnTheSameRoad(double remaining, int quarter) {
		ParallelLanes pair = parallelLanes();
		road.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), lane, remaining - 20);
		Vehicle car = approaching(lane, pair.straight().getRoad(), remaining);
		car.assignNextLane();
		assertSame(pair.straight(), car.getNextLane());
		float first = GlobalVariables.LANE_CHANGING_PROB_PART1;
		float second = GlobalVariables.LANE_CHANGING_PROB_PART2;
		try {
			GlobalVariables.LANE_CHANGING_PROB_PART1 = quarter == 1 ? 1 : 0;
			GlobalVariables.LANE_CHANGING_PROB_PART2 = quarter == 2 ? 1 : 0;
			new AhmedLaneChanging().decide(car);
			assertSame(pair.straight(), car.getNextLane(), "preview must not change the route");
			finishManeuver(car, pair.adjacent());
			assertSame(pair.otherStraight(), car.getNextLane());
			assertTrue(car.isInCorrectLane());
		} finally {
			GlobalVariables.LANE_CHANGING_PROB_PART1 = first;
			GlobalVariables.LANE_CHANGING_PROB_PART2 = second;
		}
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
		float probability = GlobalVariables.LANE_CHANGING_PROB_PART1;
		try {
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
		} finally {
			GlobalVariables.LANE_CHANGING_PROB_PART1 = probability;
		}
	}

	// Critical gaps from Yang (1997), equations 3.19 and 3.20 with Table C.10, in meters.
	@ParameterizedTest
	@CsvSource({
		"lag,   5, 1.524", "lag,  10, 3.024", "lag,  15, 5.774", "lag, 20, 8.524",
		"lead,  5, 2.164", "lead, 10, 1.414", "lead, 15, 0.914"
	})
	void ahmedOptionalChangesUseThePublishedGaps(String side, double otherSpeed, double critical) {
		ParallelLanes pair = parallelLanes();
		road.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), lane, 65);
		Vehicle car = approaching(lane, pair.straight().getRoad(), 85);
		car.assignNextLane();
		car.setSpeed(10);
		float probability = GlobalVariables.LANE_CHANGING_PROB_PART1;
		try {
			GlobalVariables.LANE_CHANGING_PROB_PART1 = 1;
			checkCriticalGap(car, pair.adjacent(), side, otherSpeed, critical);
		} finally {
			GlobalVariables.LANE_CHANGING_PROB_PART1 = probability;
		}
	}

	// The speed terms fade toward the junction: 42% remain at 45 m and 22% at 30 m.
	// A car that found no gap waits 2.6 m before the junction.
	@ParameterizedTest
	@CsvSource({
		"45, 10, lag,  5, 1.524", "45, 10, lag, 10, 2.154", "45, 10, lag, 20, 4.465", "45, 10, lead, 5, 1.440",
		"30,  5, lag,  5, 1.685", "30,  5, lag, 10, 2.277", "30,  5, lag, 15, 2.868",
		"2.6, 0, lag,  0, 1.524", "2.6, 0, lag, 10, 1.534"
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
		"100, 100, 14, false", "100, 100, 14, true",
		"100, 99, 14, false", "100, 93, 11.7, true", "100, 97, 13.1, false", "100, 91, 12.9, true",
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

	@Test
	void restoredManeuverAlsoRechecksThePreparedLaneAtCompletion() {
		ParallelLanes pair = parallelLanes();
		Vehicle car = approaching(pair.adjacent(), pair.straight().getRoad(), 18);
		car.assignNextLane();
		assertSame(pair.otherStraight(), car.getNextLane());
		assertTrue(car.restoreLaneChangeManeuver(lane, 3.5, 4, 3.5));
		finishManeuver(car, lane);
		assertSame(pair.straight(), car.getNextLane());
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

	// The turn is two roads later. Roads without room for a lane change do not count as an opportunity.
	@ParameterizedTest
	@CsvSource({"5, 9, true", "100, 9, false", "5, 100, false"})
	void turnPreparationLooksPastRoadsWithoutRoomForIt(double nextLength, double laterLength, boolean onThisRoad) {
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Road later = new Road(40, 100);
		Road turn = new Road(50, 100);
		for (Road each : List.of(later, turn)) ContextCreator.getRoadContext().put(each.getID(), each);
		Lane laterStraight = addLane(later, 401, 204, 0, laterLength);
		Lane laterOther = addLane(later, 402, 204, 3.5, laterLength);
		pair.straight().addDownStreamLane(laterStraight.getID());
		pair.otherStraight().addDownStreamLane(laterOther.getID());
		laterStraight.addDownStreamLane(addLane(turn, 501, 306, 0, 100).getID());
		setLengths(nextLength, pair.straight(), pair.otherStraight());
		Vehicle car = approaching(pair.adjacent(), next, 90);
		car.setRoadPath(new ArrayList<>(List.of(road, next, later, turn)));
		car.assignNextLane();
		assertSame(onThisRoad ? pair.straight() : pair.otherStraight(), car.getNextLane());
	}

	// Also in front of a road without room for a lane change. Two cars could block each other here.
	@ParameterizedTest
	@CsvSource({"100", "10"})
	void blockedTurnPreparationUsesAnAccessibleExitOnTheSameRouteAfterThirtySeconds(double nextLength) {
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
		car.move();
		ContextCreator.getVehicleContext().executeGlobalTransfers();
		assertSame(pair.adjacent(), car.getLane());
		assertSame(pair.otherStraight(), car.getNextLane());
		assertTrue(car.isInCorrectLane());
		assertEquals(List.of(road, next, turn), car.getRoadPath());
		assertFalse(car.getStuckFlag());
	}

	@Test
	void blockedTurnPreparationCannotUseARestrictedExit() {
		installVehicleContext();
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Road turn = turnAfterStraightLane(pair);
		Vehicle car = approaching(pair.adjacent(), next, GlobalVariables.NO_LANECHANGING_LENGTH + 0.1);
		car.setRoadPath(new ArrayList<>(List.of(road, next, turn)));
		car.assignNextLane();
		car.restoreStuckState(60, false, 0);
		try {
			LaneAccessControl.configure(pair.otherStraight().getID(), LaneAccessControl.BUS, List.of(), 0);
			car.move();
			ContextCreator.getVehicleContext().executeGlobalTransfers();
			assertSame(pair.straight(), car.getNextLane());
			assertEquals(List.of(road, next, turn), car.getRoadPath());
		} finally {
			LaneAccessControl.reset();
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
		"10, 2.6, 4.4, 60, true, first", // it is in front
		"10, 4.4, 2.6, 60, true, second",
		"10, 2.6, 2.6, 60, true, first", // level
		"10, 2.6, 4.4, 60, false, second", // the car in front has no other route
		"10, 2.6, 4.4, 58, true, nobody", // not 30 seconds yet, at 0.5 s/tick
		"19, 2.6, 4.4, 60, true, first",
		"20, 2.6, 4.4, 60, true, nobody" // long enough: 5 m for the cars and 15 m for a lane change
	})
	void blockedLaneExchangeOnAShortRoadReroutesTheCarInFront(int length, double distance, double otherDistance,
			int stuckTicks, boolean firstHasAnotherRoute, String rerouted) {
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
			car.restoreStuckState(stuckTicks, false, 0);
		}
		for (int tick = 0; tick < 2; tick++) {
			for (Vehicle car : cars) car.move();
			for (Vehicle car : cars) car.performDeferredRoadRecovery(routes);
		}
		assertEquals(rerouted.equals("first") ? straight : turn, first.getNextRoad());
		assertEquals(rerouted.equals("second") ? turn : straight, second.getNextRoad());
		assertEquals(rerouted.equals("first"), first.isInCorrectLane());
		assertEquals(rerouted.equals("second"), second.isInCorrectLane());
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
	@CsvSource({"0.2,true", "0.5,true", "0.2,false", "0.5,false"})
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
		assertTrue(4 - car.getDistanceToNextJunction() <= space + EPS);

		ContextCreator.initTick--;
		assertNull(target.publishedEntrance());
	}

	@ParameterizedTest
	@CsvSource({"true", "false"})
	void checkpointKeepsLaneChoiceOriginAcrossAnActiveManeuver(boolean external) {
		installVehicleContext();
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Vehicle car = approaching(lane, next, 60);
		car.assignNextLane();
		assertTrue(car.restoreLaneChangeManeuver(pair.adjacent(), 3.5, 4, 3.5));
		if (external) assertTrue(car.assertNextLaneForCoSimInitialization(next, pair.straight()));
		var state = mets_r.SnapshotUtil.snapshotVehicle(car);
		assertEquals(!external, state.get("nextLaneFromRoute"));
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
	void completingAManeuverDoesNotReplaceAnExternallyAssertedTarget() {
		ParallelLanes pair = parallelLanes();
		Road next = pair.straight().getRoad();
		Vehicle car = approaching(lane, next, 60);
		car.assignNextLane();
		assertTrue(car.assertNextLaneForCoSimInitialization(next, pair.straight()));
		assertTrue(car.restoreLaneChangeManeuver(pair.adjacent(), 3.5, 4, 3.5));
		finishManeuver(car, pair.adjacent());
		assertSame(pair.straight(), car.getNextLane());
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
	void overlappingRearBumperClampsGapWithoutBypassingExitClearance() {
		Lane receiving = connectTo(100);
		Road next = receiving.getRoad();
		Vehicle car = approaching(lane, next, 0);
		assertTrue(car.executeRoadTransition(receiving, next));
		car.updateCoordByDx(10);
		Vehicle leader = new Vehicle(Vehicle.GV, 0, 5);
		next.teleportVehicle(leader, receiving, 99);
		assertSame(leader, car.vehicleAhead());
		assertEquals(0, car.gapDistance(leader), EPS);
		assertFalse(car.changeRoad());
		assertInstanceOf(ConnectorRoad.class, car.getRoad());
	}

	@Test
	void frontMayExitWithLessThanOneVehicleLengthFree() {
		Lane receiving = connectTo(100);
		Road next = receiving.getRoad();
		Vehicle car = approaching(lane, next, 0);
		assertTrue(car.executeRoadTransition(receiving, next));
		car.updateCoordByDx(10);
		next.teleportVehicle(new Vehicle(Vehicle.GV, 0, 5), receiving, 94);
		assertTrue(car.changeRoad());
		assertSame(receiving, car.getLane());
		assertEquals(100, car.getDistanceToNextJunction(), EPS);
		assertEquals(1, car.gapDistance(car.vehicleAhead()), EPS);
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

	@Test
	void crossingShortConnectorDoesNotSkipAnyOfTheReceivingLane() {
		checkCrossing(100);
	}

	@Test
	void throughTrafficCanEnterAPhysicalLaneShorterThanTheVehicle() {
		checkCrossing(2);
	}

	private void checkCrossing(int length) {
		Lane receiving = connectTo(length);
		Road target = receiving.getRoad();
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		road.teleportVehicle(car, lane, 0);
		car.setRoadPath(new ArrayList<>(List.of(road, target)));
		car.setNextRoadDirectly(target);
		assertTrue(car.executeRoadTransition(receiving, target));
		assertInstanceOf(ConnectorRoad.class, car.getRoad());
		assertX(100, car.getFrontCoord());
		assertEquals(car.getLane().getLength(), car.getDistanceToNextJunction());
		car.updateCoordByDx(10);
		assertTrue(car.changeRoad());
		assertSame(receiving, car.getLane());
		assertEquals(length, car.getDistanceToNextJunction());
		assertEquals(length + 5, car.getRearDistanceToNextJunction());
		assertX(102, car.getFrontCoord());
		assertX(97, car.getRearCoord());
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
		if (onRoad) assertTrue(taxi.enterNetwork(road, lane));

		var reply = message(true, "goCharging", "[{\"vehicleId\":" + taxi.getID() + ",\"isPrivate\":false,\"chargingStationId\":-1}]");
		assertEquals("ok", reply.getAsJsonArray("data").get(0).getAsJsonObject().get("status").getAsString());
		ContextCreator.initTick -= 1000;
		if (!onRoad) assertTrue(taxi.enterNetwork(road));
		taxi.reachDest(); // at the station
		taxi.finishCharging(-1, "L3");
		assertEquals(state, taxi.getState());
		ContextCreator.initTick -= 1000;
		assertTrue(taxi.enterNetwork(road));
		taxi.reachDest();
		if (state == Vehicle.PICKUP_TRIP) {
			assertEquals(1, zone.taxiPickedUpRequest);
			taxi.reachDest();
		}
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
	@CsvSource({"1.5, -1", "1.501, -1", "2.833333, -1", "5.37, -1", "5.37, 1", "6.0, -1"})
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
