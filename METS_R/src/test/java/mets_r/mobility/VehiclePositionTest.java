package mets_r.mobility;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.List;
import java.util.ArrayList;
import org.json.simple.JSONObject;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mets_r.communication.ControlMessageHandler;
import mets_r.communication.QueryMessageHandler;
import mets_r.facility.ZoneContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.locationtech.jts.geom.Coordinate;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.data.input.SumoXML;
import mets_r.facility.CityContext;
import mets_r.facility.ConnectorRoad;
import mets_r.facility.Junction;
import mets_r.facility.JunctionContext;
import mets_r.facility.Lane;
import mets_r.facility.LaneContext;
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

	@Test
	void stationaryLaneChangeKeepsBodyAndSnapshotFacingDownstream() {
		Lane target = addLane(road, 102, 0, 3.5, 100);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		car.setState(Vehicle.PRIVATE_TRIP);
		assertTrue(car.enterNetwork(road, lane));
		assertTrue(car.changeLane(target));
		assertFalse(new Vehicle(Vehicle.GV, 0, 5).enterNetwork(road, target));
		Coordinate start = car.getCurrentCoord();
		for (int i = 0; i < 100 && car.isLaneChanging(); i++) {
			car.move();
			assertEquals(90, car.getBearing(), EPS);
			assertEquals(90, car.getSnapshotBearing(start.x, start.y, car.getCurrentCoord()), EPS);
			assertX(5, car.getFrontCoord());
			assertX(0, car.getRearCoord());
		}
		assertSame(target, car.getLane());
		assertEquals(3.5, car.getFrontCoord().y * METERS_PER_DEGREE, EPS);
		assertEquals(95, car.getDistanceToNextJunction(), EPS);
	}

	@Test
	void restoredLaneChangeFacesDownstreamWhileCreepingAndFollowsMotionAtSpeed() {
		Lane target = addLane(road, 102, 0, 3.5, 100);
		Vehicle car = new Vehicle(Vehicle.GV, 0, 5);
		car.setState(Vehicle.PRIVATE_TRIP);
		road.teleportVehicle(car, lane, 60);
		assertTrue(car.restoreLaneChangeManeuver(target, 1.5, 4, 3.5));
		assertEquals(90, car.getBearing(), EPS);
		car.setSpeed(0.05);
		car.move();
		assertEquals(90, car.getBearing(), 1.0);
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
		ContextCreator.getRoadContext().rebuildConnectorTopology();
		return receiving;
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

	private static final String PROJECT = ",\"positionReference\":\"frontBumper\",\"segmentResolution\":\"routeProjection\"";

	@SuppressWarnings("unchecked")
	private static JsonObject message(boolean control, String operation, String data) {
		JSONObject request = new JSONObject();
		request.put("data", data);
		String result = control ? new ControlMessageHandler().handleMessage(operation, request)
				: new QueryMessageHandler().handleMessage(operation, request);
		return JsonParser.parseString(result).getAsJsonObject();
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

	@Test
	@SuppressWarnings("unchecked")
	void routeQueryHonorsTheAdvertisedReferencesWithoutChangingTheRoute() {
		routedCar(connectTo(100).getRoad());
		var capabilities = message(false, "capabilities", "{}");
		assertEquals(JsonParser.parseString("[\"frontBumper\",\"center\",\"rearBumper\"]"),
				capabilities.get("positionReferences"));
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
}
