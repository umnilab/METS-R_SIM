package mets_r.communication;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.locationtech.jts.geom.Coordinate;

import com.google.gson.Gson;

import mets_r.GlobalVariables;
import mets_r.communication.MessageClass.CoSimTeleportRequest;
import mets_r.communication.MessageClass.DigitalTwinTeleportRequest;
import mets_r.facility.ConnectorRoad;
import mets_r.facility.Lane;
import mets_r.facility.Road;
import mets_r.routing.RouteContext;

/** Contract tests for externally supplied poses, using only in-memory roads and lanes. */
@Isolated
class TeleportRequestContractTest {
	private final Random originalRandom = GlobalVariables.RandomGenerator;
	private final boolean network = GlobalVariables.ENABLE_NETWORK;
	private final boolean v2x = GlobalVariables.V2X;

	@BeforeEach
	void useOfflineFixture() {
		// Lane construction draws a seed from the shared simulation generator.
		GlobalVariables.RandomGenerator = new Random(42);
		GlobalVariables.ENABLE_NETWORK = false;
		GlobalVariables.V2X = false;
	}

	@AfterEach
	void restoreSettings() {
		GlobalVariables.RandomGenerator = originalRandom;
		GlobalVariables.ENABLE_NETWORK = network;
		GlobalVariables.V2X = v2x;
	}

	@Test
	void preservesMissingFieldsForValidation() {
		var request = new Gson().fromJson("""
				{"vehicleId":7, "isPrivate":true, "x":1, "y":2, "bearing":90}
				""", CoSimTeleportRequest.class);
		assertEquals(7, request.vehicleId);
		assertNull(request.speed, "missing CoSim speed");
		assertNull(request.z, "optional CoSim z");
		assertNull(request.transformCoordinates, "optional coordinate transform");
	}

	@Test
	void rejectsRemovedDigitalTwinRoadIdAlias() {
		var request = new Gson().fromJson("""
				{"vehicleId":8, "isPrivate":false, "positionType":"segment",
				 "roadId":"legacy", "distanceToSegmentEnd":12}
				""", DigitalTwinTeleportRequest.class);
		assertEquals(12.0, request.distanceToSegmentEnd);
		assertNull(request.segmentId, "removed roadId alias");
	}

	@Test
	void selectsAnExactPhysicalLane() {
		Road road = physicalRoad(101, 40.0);
		addLane(1010, road, -86.0, 40.0);
		Lane second = addLane(1011, road, -86.0, 40.0001);

		var matches = CoSimMapMatcher.candidatesOnSegment(
				null, new Coordinate(-86.0, 40.00005, 0.0), 0.0, road, road.getOrigID(), 1, null);
		assertEquals(1, matches.size());
		assertSame(second, matches.getFirst().lane);
		assertTrue(CoSimMapMatcher.candidatesOnSegment(null, new Coordinate(-86.0, 40.0, 0.0),
				0.0, road, road.getOrigID(), null, 0).isEmpty(), "physical road rejects connectorPathId");
	}

	@Test
	void selectsAnExactConnectorPath() throws ReflectiveOperationException {
		Road source = physicalRoad(201, 40.0);
		Road target = physicalRoad(202, 40.0002);
		Lane sourceLane = addLane(2010, source, -86.0, 40.0);
		Lane firstTarget = addLane(2020, target, -85.9999, 40.0002);
		Lane secondTarget = addLane(2021, target, -86.0001, 40.0002);

		var constructor = ConnectorRoad.class.getDeclaredConstructor(
				int.class, long.class, Road.class, Road.class, int.class, List.class);
		constructor.setAccessible(true);
		ConnectorRoad connector = constructor.newInstance(-500, 1L, source, target, 9, List.of(
				path(sourceLane, firstTarget, ":junction_0_0", -85.9999),
				path(sourceLane, secondTarget, ":junction_0_1", -86.0001)));

		var pose = new Coordinate(-86.0, 40.0001, 0.0);
		var byId = CoSimMapMatcher.candidatesOnSegment(null, pose, 0.0,
				connector, connector.getOrigID(), null, 1);
		assertEquals(1, byId.size());
		assertEquals(1, byId.getFirst().connectorPath.getConnectorPathID());

		var byAlias = CoSimMapMatcher.candidatesOnSegment(null, pose, 0.0,
				connector, ":junction_0_0", null, null);
		assertEquals(1, byAlias.size());
		assertEquals(0, byAlias.getFirst().connectorPath.getConnectorPathID());
		assertTrue(CoSimMapMatcher.candidatesOnSegment(null, pose, 0.0,
				connector, connector.getOrigID(), 0, null).isEmpty(), "connector rejects laneIndex");

		List<Road> route = RouteContext.shortestPathRoute(connector, target, new Random(1L));
		assertEquals(2, route.size());
		assertSame(connector, route.getFirst());
		assertSame(target, route.getLast());
	}

	private static Road physicalRoad(int id, double latitude) {
		Road road = new Road(id);
		road.setCoords(new ArrayList<>(List.of(
				new Coordinate(-86.0002, latitude, 0.0),
				new Coordinate(-85.9998, latitude, 0.0))));
		return road;
	}

	private static Lane addLane(int id, Road road, double longitude, double latitude) {
		Lane lane = new Lane(id);
		lane.setRoad(road.getID());
		lane.setCoords(new ArrayList<>(List.of(
				new Coordinate(longitude, latitude, 0.0),
				new Coordinate(longitude, latitude + 0.0001, 0.0))));
		lane.setGeometricLength(11.0);
		lane.setLength(11.0);
		road.addLane(lane);
		return lane;
	}

	private static ConnectorRoad.ConnectorPath path(Lane source, Lane target,
			String alias, double longitude) {
		return new ConnectorRoad.ConnectorPath(source, target,
				List.of(new Coordinate(longitude, 40.00005, 0.0),
						new Coordinate(longitude, 40.00015, 0.0)),
				List.of(alias), List.of(), Map.of(), null, null, null, null,
				Double.NaN, Double.NaN, true);
	}
}
