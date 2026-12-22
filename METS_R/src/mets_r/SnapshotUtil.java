package mets_r;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.*;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.locationtech.jts.geom.Coordinate;

import mets_r.communication.BSMDataStream;
import mets_r.data.input.BackgroundTraffic;
import mets_r.facility.*;
import mets_r.mobility.*;

/**
 * Utility class for serializing and deserializing the simulation state
 * into/from a zip archive. The road network, zones, and charging stations
 * are rebuilt from data.properties; only dynamic runtime state (vehicles,
 * queues, metrics, random seeds, etc.) is persisted.
 */
public class SnapshotUtil {

	private static final Gson gson = new GsonBuilder().serializeSpecialFloatingPointValues().create();
	private static final int SNAPSHOT_FORMAT_VERSION = 2;
	private static final String SNAPSHOT_FORMAT_VERSION_KEY = "snapshotFormatVersion";
	private static final String CONNECTOR_SCHEMA_VERSION_KEY = "connectorTopologySchemaVersion";
	private static final String NETWORK_FILE_KEY = "networkFile";
	private static final String NETWORK_SHA256_KEY = "networkSha256";
	private static final String SWEPT_COLLISION_CHECK_KEY = "intersectionSweptCollisionCheck";
	private static boolean lastLoadFastRestore = false;

	public static boolean wasLastLoadFastRestore() {
		return lastLoadFastRestore;
	}

	private static Path resolveNetworkPath(String configuredPath) throws IOException {
		if (configuredPath == null || configuredPath.trim().isEmpty()) {
			throw new IOException("NETWORK_FILE is empty");
		}
		Path path = Paths.get(configuredPath.trim());
		if (!path.isAbsolute()) {
			path = Paths.get(System.getProperty("user.dir")).resolve(path);
		}
		path = path.normalize();
		if (!Files.isRegularFile(path)) {
			throw new IOException("Network file does not exist: " + path);
		}
		return path;
	}

	static String sha256NetworkFile(String configuredPath) throws IOException {
		MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is unavailable", e);
		}
		Path path = resolveNetworkPath(configuredPath);
		try (InputStream input = Files.newInputStream(path)) {
			byte[] buffer = new byte[64 * 1024];
			int count;
			while ((count = input.read(buffer)) >= 0) {
				if (count > 0) digest.update(buffer, 0, count);
			}
		}
		StringBuilder result = new StringBuilder(64);
		for (byte value : digest.digest()) {
			result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
		}
		return result.toString();
	}

	private static void putNetworkTopologyState(HashMap<String, Object> globalState)
			throws IOException {
		globalState.put(SNAPSHOT_FORMAT_VERSION_KEY, SNAPSHOT_FORMAT_VERSION);
		globalState.put(CONNECTOR_SCHEMA_VERSION_KEY,
				RoadContext.CONNECTOR_TOPOLOGY_SCHEMA_VERSION);
		globalState.put(NETWORK_FILE_KEY, GlobalVariables.NETWORK_FILE);
		globalState.put(NETWORK_SHA256_KEY,
				sha256NetworkFile(GlobalVariables.NETWORK_FILE));
		globalState.put(SWEPT_COLLISION_CHECK_KEY,
				GlobalVariables.ENABLE_INTERSECTION_SWEPT_COLLISION_CHECK);
	}

	public static class SimulationSnapshot {
		HashMap<String, Object> globalState;
		ArrayList<HashMap<String, Object>> vehicleSnapshots;
		ArrayList<HashMap<String, Object>> zoneSnapshots;
		ArrayList<HashMap<String, Object>> chargingStationSnapshots;
		ArrayList<HashMap<String, Object>> signalSnapshots;
		ArrayList<HashMap<String, Object>> roadSnapshots;
		ArrayList<HashMap<String, Object>> laneSnapshots;
	}

	// ------------------------------------------------------------------ //
	//                          SAVE helpers                               //
	// ------------------------------------------------------------------ //

	/** Serialize a java.util.Random to a Base64 string. */
	public static String serializeRandom(Random rand) {
		try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
			 ObjectOutputStream oos = new ObjectOutputStream(baos)) {
			oos.writeObject(rand);
			oos.flush();
			return Base64.getEncoder().encodeToString(baos.toByteArray());
		} catch (IOException e) {
			ContextCreator.logger.error("Failed to serialize Random: " + e.getMessage());
			return "";
		}
	}

	/** Deserialize a java.util.Random from a Base64 string. */
	public static Random deserializeRandom(String base64) {
		if (base64 == null || base64.isEmpty()) return new Random();
		try (ByteArrayInputStream bais = new ByteArrayInputStream(Base64.getDecoder().decode(base64));
			 ObjectInputStream ois = new ObjectInputStream(bais)) {
			ois.setObjectInputFilter(info -> {
				if (info.serialClass() == null) return ObjectInputFilter.Status.UNDECIDED;
				return info.serialClass() == Random.class
						? ObjectInputFilter.Status.ALLOWED : ObjectInputFilter.Status.REJECTED;
			});
			return (Random) ois.readObject();
		} catch (IOException | ClassNotFoundException e) {
			ContextCreator.logger.error("Failed to deserialize Random: " + e.getMessage());
			return new Random();
		}
	}

	// --------------- Request snapshot ---------------
	public static HashMap<String, Object> snapshotRequest(Request r) {
		HashMap<String, Object> m = new HashMap<>();
		m.put("id", r.getID());
		m.put("origin", r.getOriginZone());
		m.put("dest", r.getDestZone());
		m.put("originRoad", r.getOriginRoad());
		m.put("destRoad", r.getDestRoad());
		m.put("numPeople", r.getNumPeople());
		m.put("maxWaitingTime", r.getMaxWaitingTime());
		m.put("maxWaitingTimeExplicit", r.hasExplicitMaxWaitingTime());
		m.put("currentWaitingTime", r.getCurrentWaitingTime());
		m.put("willingToShare", r.isShareable());
		m.put("busRouteID", r.getBusRoute());
		m.put("generationTime", r.generationTime);
		m.put("matchedTime", r.matchedTime);
		m.put("pickupTime", r.pickupTime);
		m.put("arriveTime", r.arriveTIme);
		// Activity plan
		ArrayList<HashMap<String, Object>> plans = new ArrayList<>();
		if (r.getActivityPlan() != null) {
			for (Plan p : r.getActivityPlan()) {
				HashMap<String, Object> pm = new HashMap<>();
				pm.put("zoneID", p.getDestZoneID());
				pm.put("roadID", p.getDestRoadID());
				pm.put("departureTime", p.getDepartureTime());
				plans.add(pm);
			}
		}
		m.put("activityPlan", plans);
		return m;
	}

	public static ArrayList<HashMap<String, Object>> snapshotRequestQueue(Queue<Request> q) {
		ArrayList<HashMap<String, Object>> list = new ArrayList<>();
		if (q != null) {
			for (Request r : q) {
				list.add(snapshotRequest(r));
			}
		}
		return list;
	}

	// --------------- Vehicle snapshot ---------------
	static int restoredStuckTime(Map<String, Object> snapshot) {
		return snapshot.containsKey("stuckTime")
				? Math.max(0, toInt(snapshot.get("stuckTime"))) : 0;
	}

	static boolean restoredStuckFlag(Map<String, Object> snapshot,
			int restoredStuckTime, int threshold) {
		boolean savedFlag = snapshot.containsKey("stuckFlag")
				&& toBool(snapshot.get("stuckFlag"));
		return savedFlag || restoredStuckTime >= threshold;
	}

	private static void restoreVehicleStuckState(Vehicle vehicle,
			Map<String, Object> snapshot) {
		int stuckTime = restoredStuckTime(snapshot);
		vehicle.restoreStuckState(stuckTime,
				restoredStuckFlag(snapshot, stuckTime,
						GlobalVariables.MAX_ROAD_TRAVERSAL_PATIENCE),
				snapshot.containsKey("stopLineWaitTicks")
						? toInt(snapshot.get("stopLineWaitTicks")) : 0);
	}

	public static HashMap<String, Object> snapshotVehicle(Vehicle v) {
		synchronized (v) {
		HashMap<String, Object> m = new HashMap<>();
		m.put("id", v.getID());
		m.put("vehicleClass", v.getVehicleClass());
		m.put("vehicleSensorType", v.getVehicleSensorType());
		m.put("vehicleState", v.getState());
		m.put("length", v.length());
		v.saveDrivingState(m);
		m.put("coordX", v.getCurrentCoord().x);
		m.put("coordY", v.getCurrentCoord().y);
		m.put("coordZ", v.getCurrentCoord().z);
		m.put("roadID", v.getRoad() != null ? v.getRoad().getID() : -1);
		m.put("laneIndex", (v.getLane() != null && v.getRoad() != null) ? v.getRoad().getLaneIndex(v.getLane()) : -1);
		m.put("distance", v.getDistanceToNextJunction());
		m.put("speed", v.currentSpeed());
		m.put("desiredSpeed", v.getDesiredSpeed());
		m.put("accRate", v.currentAcc());
		m.put("bearing", v.getBearing());
		m.put("originID", v.getOriginID());
		m.put("destID", v.getDestID());
		m.put("depTime", v.getDepTime());
		m.put("accumulatedDistance", v.getAccummulatedDistance());
		m.put("numTrips", v.getNumTrips());
		m.put("onRoad", v.isOnRoad());
		m.put("onLane", v.isOnLane());
		m.put("movingFlag", v.getMovingFlag());
		m.put("stuckTime", v.getStuckTime());
		m.put("stuckFlag", v.getStuckFlag());
		m.put("stopLineWaitTicks", v.getStopLineWaitTicks());
		m.put("laneChangeActive", v.isLaneChanging());
		m.put("laneChangeTargetLaneIndex",
				v.isLaneChanging() && v.getRoad() != null
						? v.getRoad().getLaneIndex(v.getLaneChangeTargetLane()) : -1);
		m.put("laneChangeElapsedSeconds", v.getLaneChangeElapsedSeconds());
		m.put("laneChangeDurationSeconds", v.getLaneChangeDurationSeconds());
		m.put("laneChangeLateralDistanceMeters", v.getLaneChangeLateralDistanceMeters());
		m.put("currentParkingRoad", v.getCurrentParkingRoad());
		addTaxiPoolSnapshotFields(m, v);
		addConnectorSnapshotFields(m, v.getConnectorPersistenceSnapshot());

		// Origin road
		try {
			m.put("originRoadID", v.getOriginRoad());
		} catch (Exception e) {
			m.put("originRoadID", -1);
		}
		m.put("lastDeparturableRoadID", v.getLastDeparturableRoad());
		m.put("recoveryRoadID", v.hasPendingRecovery() ? v.getRecoveryRoad().getID() : -1);
		m.put("recoveryReadyTick", v.getRecoveryReadyTick());
		if (v.isWaitingForLaneAccess()) m.put("waitingForLaneAccess", true);
		m.put("lastDeparturableRoadExitTick", v.getLastDeparturableRoadExitTick());
		m.put("departurableExcursionTicks", v.getAccumulatedDeparturableExcursionTicks());
		m.put("departurableExcursionStartTick", v.getDeparturableExcursionStartTick());

		// Dest road
		try {
			m.put("destRoadID", v.getDestRoad());
		} catch (Exception e) {
			m.put("destRoadID", -1);
		}

		// Routing state
		ArrayList<Integer> roadPathIDs = new ArrayList<>();
		if (v.getRoadPath() != null) {
			for (Road r : v.getRoadPath()) {
				roadPathIDs.add(r.getID());
			}
		}
		m.put("roadPath", roadPathIDs);
		m.put("distToTravel", v.getDistToTravel());
		m.put("atOrigin", v.isAtOrigin());
		m.put("isReachDest", v.isReachDest());
		m.put("linkTravelTime", v.getLinkTravelTime());
		m.put("nextRoadID", v.getNextRoad() != null ? v.getNextRoad().getID() : -1);

		// Activity plan
		ArrayList<HashMap<String, Object>> plans = new ArrayList<>();
		if (v.getPlan() != null) {
			for (Plan p : v.getPlan()) {
				HashMap<String, Object> pm = new HashMap<>();
				pm.put("zoneID", p.getDestZoneID());
				pm.put("roadID", p.getDestRoadID());
				pm.put("departureTime", p.getDepartureTime());
				plans.add(pm);
			}
		}
		m.put("plans", plans);

		// Random seeds
		m.put("rand", serializeRandom(v.getRandom()));
		m.put("randRoute", serializeRandom(v.getRandomRoute()));
		m.put("randRelocate", serializeRandom(v.getRandomRelocate()));
		m.put("randCarFollow", serializeRandom(v.getRandomCarFollow()));

		// EV-specific fields
		if (v instanceof ElectricVehicle) {
			ElectricVehicle ev = (ElectricVehicle) v;
			m.put("batteryLevel", ev.getBatteryLevel());
			m.put("batteryCapacity", ev.getBatteryCapacity());
			m.put("onChargingRoute", ev.isOnChargingRoute());
			m.put("totalConsume", ev.getTotalConsume());
			m.put("tripConsume", ev.getTripConsume());
			m.put("linkConsume", ev.getLinkConsume());
			m.put("mass", ev.getMass_());
			m.put("lowerRechargeLevel", ev.getLowerRechargeLevel());
			m.put("higherRechargeLevel", ev.getHigherRechargeLevel());
			m.put("metersPerKwh", ev.getMetersPerKwh());
			ElectricVehicle.EnergyParameters energy = ev.getEnergyParameters();
			if (energy != null) {
				HashMap<String, Object> parameters = new HashMap<>();
				if (energy.frontalArea != null) parameters.put("frontalArea", energy.frontalArea);
				if (energy.dragCoefficient != null) parameters.put("dragCoefficient", energy.dragCoefficient);
				if (energy.rollingCoefficient != null) parameters.put("rollingCoefficient", energy.rollingCoefficient);
				if (energy.rollingC1 != null) parameters.put("rollingC1", energy.rollingC1);
				if (energy.rollingC2 != null) parameters.put("rollingC2", energy.rollingC2);
				if (energy.motorEfficiency != null) parameters.put("motorEfficiency", energy.motorEfficiency);
				if (energy.gearEfficiency != null) parameters.put("gearEfficiency", energy.gearEfficiency);
				if (energy.auxiliaryPower != null) parameters.put("auxiliaryPower", energy.auxiliaryPower);
				if (energy.regenCoefficient != null) parameters.put("regenCoefficient", energy.regenCoefficient);
				m.put("energyParameters", parameters);
			}
			m.put("chargingTime", ev.getChargingTime());
			m.put("chargingWaitingTime", ev.getChargingWaitingTime());
			m.put("initialChargingState", ev.getInitialChargingState());
		}

		// Taxi-specific
		if (v instanceof ElectricTaxi) {
			ElectricTaxi taxi = (ElectricTaxi) v;
			m.put("passNum", taxi.getPassNum());
			m.put("currentZone", taxi.getCurrentZone());
			m.put("cruisingTime", taxi.getCruisingTime());
			m.put("matchedRequests", taxi.getMatchedRequests());
			m.put("matchedPassengers", taxi.getMatchedPassengers());
			m.put("pickupRequests", taxi.getPickupRequests());
			m.put("pickupPassengers", taxi.getPickupPassengers());
			m.put("dropoffRequests", taxi.getDropoffRequests());
			m.put("dropoffPassengers", taxi.getDropoffPassengers());
			m.put("toBoardRequests", snapshotRequestQueue(taxi.getToBoardRequests()));
			m.put("onBoardRequests", snapshotRequestQueue(taxi.getOnBoardRequests()));
		}

		// Bus-specific
		if (v instanceof ElectricBus) {
			ElectricBus bus = (ElectricBus) v;
			m.put("serviceType", bus.getServiceType().name());
			m.put("routeID", bus.getRouteID());
			m.put("passNum", bus.getPassNum());
			m.put("nextStop", bus.getNextStop());
			m.put("matchedRequests", bus.getMatchedRequests());
			m.put("matchedPassengers", bus.getMatchedPassengers());
			m.put("pickupRequests", bus.getPickupRequests());
			m.put("pickupPassengers", bus.getPickupPassengers());
			m.put("dropoffRequests", bus.getDropoffRequests());
			m.put("dropoffPassengers", bus.getDropoffPassengers());
			m.put("stopZones", bus.getStopZones());
			m.put("departureTimes", bus.getDepartureTimes());
			// Bus request queues (per-stop)
			ArrayList<Object> tbr = new ArrayList<>();
			for (Queue<Request> q : bus.getToBoardRequests()) {
				tbr.add(snapshotRequestQueue(q));
			}
			m.put("busToBoardRequests", tbr);
			ArrayList<Object> obr = new ArrayList<>();
			for (Queue<Request> q : bus.getOnBoardRequests()) {
				obr.add(snapshotRequestQueue(q));
			}
			m.put("busOnBoardRequests", obr);
		}

		return m;
	}
	}

	private static void addTaxiPoolSnapshotFields(HashMap<String, Object> target,
			Vehicle vehicle) {
		if (!(vehicle instanceof ElectricTaxi)) return;
		VehicleContext vehicleContext = ContextCreator.getVehicleContext();
		if (vehicleContext == null) return;

		// The version distinguishes exact empty membership from a legacy snapshot.
		target.put("taxiPoolStateVersion", 1);
		Integer availableZone = vehicleContext.getAvailableTaxiZone(vehicle.getID());
		if (availableZone != null) {
			target.put("availableTaxiZoneID", availableZone);
		}
		Integer relocationZone = vehicleContext.getRelocationTaxiZone(vehicle.getID());
		if (relocationZone != null) {
			target.put("relocationTaxiZoneID", relocationZone);
		}
	}

	private static void restoreTaxiPoolMembership(HashMap<String, Object> snapshot,
			ElectricTaxi taxi, VehicleContext vehicleContext, int vehicleState) {
		if (snapshot.containsKey("taxiPoolStateVersion")) {
			int version = toInt(snapshot.get("taxiPoolStateVersion"));
			if (version != 1) {
				throw new IllegalStateException("Unsupported taxi pool snapshot version "
						+ version + " for taxi " + taxi.getID());
			}
			if (snapshot.containsKey("availableTaxiZoneID")) {
				vehicleContext.addAvailableTaxi(taxi,
						toInt(snapshot.get("availableTaxiZoneID")));
			}
			if (snapshot.containsKey("relocationTaxiZoneID")) {
				vehicleContext.addRelocationTaxi(taxi,
						toInt(snapshot.get("relocationTaxiZoneID")));
			}
			return;
		}

		// Legacy snapshots inferred membership from operational state.
		if (vehicleState == Vehicle.PARKING || vehicleState == Vehicle.CRUISING_TRIP) {
			vehicleContext.addAvailableTaxi(taxi, taxi.getCurrentZone());
		} else if (vehicleState == Vehicle.ACCESSIBLE_RELOCATION_TRIP) {
			vehicleContext.addRelocationTaxi(taxi, taxi.getCurrentZone());
		} else if (vehicleState == Vehicle.NONE_OF_THE_ABOVE
				&& toBool(snapshot.get("onRoad"))
				&& (GlobalVariables.DISPATCHING_CONTROLLED_BY_CONTROL_APIS
						|| GlobalVariables.REPOSITIONING_CONTROLLED_BY_CONTROL_APIS)) {
			// Pre-fix snapshots did not persist the pool entry created by
			// becomeAvailableForExternalControl(). Its distinctive on-road NONE state
			// is safe to recover only while external fleet control is enabled.
			vehicleContext.addAvailableTaxi(taxi, taxi.getCurrentZone());
		}
	}

	private static void restoreDesiredSpeed(HashMap<String, Object> snapshot,
			Vehicle vehicle) {
		if (snapshot.containsKey("desiredSpeed")) {
			vehicle.setDesiredSpeed(toDouble(snapshot.get("desiredSpeed")));
		} else {
			vehicle.initializeDesiredSpeedAfterLegacyRestore();
		}
	}

	// --------------- Zone snapshot (dynamic state only) ---------------
	public static HashMap<String, Object> snapshotZone(Zone z) {
		HashMap<String, Object> m = new HashMap<>();
		m.put("id", z.getID());
		m.put("publicTripTimeIndex", z.getPublicTripTimeIndex());
		m.put("privateTripTimeIndex", z.getPrivateTripTimeIndex());
		m.put("lastDemandUpdateHour", z.getLastDemandUpdateHour());
		m.put("parkingVehicleStock", z.getParkingVehicleStock());
		m.put("futureDemand", z.getFutureDemand());
		m.put("futureSupply", z.getFutureSupply());
		m.put("vehicleSurplus", z.getVehicleSurplus());
		m.put("vehicleDeficiency", z.getVehicleDeficiency());

		// Metrics
		m.put("numberOfGeneratedTaxiRequest", z.numberOfGeneratedTaxiRequest);
		m.put("numberOfGeneratedBusRequest", z.numberOfGeneratedBusRequest);
		m.put("numberOfGeneratedPrivateEVTrip", z.numberOfGeneratedPrivateEVTrip);
		m.put("numberOfGeneratedPrivateGVTrip", z.numberOfGeneratedPrivateGVTrip);
		m.put("arrivedPrivateEVTrip", z.arrivedPrivateEVTrip);
		m.put("arrivedPrivateGVTrip", z.arrivedPrivateGVTrip);
		m.put("taxiPickupRequest", z.taxiPickupRequest);
		m.put("busPickupRequest", z.busPickupRequest);
		m.put("taxiPickupPassengers", z.taxiPickupPassengers);
		m.put("busPickupPassengers", z.busPickupPassengers);
		m.put("taxiPickedUpRequest", z.taxiPickedUpRequest);
		m.put("busPickedUpRequest", z.busPickedUpRequest);
		m.put("taxiPickedUpPassengers", z.taxiPickedUpPassengers);
		m.put("busPickedUpPassengers", z.busPickedUpPassengers);
		m.put("taxiServedRequest", z.taxiServedRequest);
		m.put("busServedRequest", z.busServedRequest);
		m.put("taxiServedPassengers", z.taxiServedPassengers);
		m.put("busServedPassengers", z.busServedPassengers);
		m.put("numberOfLeavedTaxiRequest", z.numberOfLeavedTaxiRequest);
		m.put("numberOfLeavedBusRequest", z.numberOfLeavedBusRequest);
		m.put("numberOfLeavedTaxiPassengers", z.numberOfLeavedTaxiPassengers);
		m.put("numberOfLeavedBusPassengers", z.numberOfLeavedBusPassengers);
		m.put("numberOfRelocatedVehicles", z.numberOfRelocatedVehicles);
		m.put("taxiServedPassWaitingTime", z.taxiServedPassWaitingTime);
		m.put("busServedPassWaitingTime", z.busServedPassWaitingTime);
		m.put("taxiLeavedPassWaitingTime", z.taxiLeavedPassWaitingTime);
		m.put("busLeavedPassWaitingTime", z.busLeavedPassWaitingTime);
		m.put("taxiParkingTime", z.taxiParkingTime);
		m.put("taxiCruisingTime", z.taxiCruisingTime);
		m.put("nRequestForTaxi", z.getTaxiRequestNum());
		m.put("nRequestForBus", z.getBusRequestNum());

		// Passenger queues
		m.put("taxiRequests", snapshotRequestQueue(z.getTaxiRequestQueue()));
		m.put("busRequests", snapshotRequestQueue(z.getBusRequestQueue()));
		m.put("pendingTaxiRequests", snapshotRequestQueue(z.getToAddTaxiRequestQueue()));
		m.put("pendingBusRequests", snapshotRequestQueue(z.getToAddBusRequestQueue()));

		// Sharable requests
		HashMap<String, Object> sharableMap = new HashMap<>();
		if (z.getSharableRequestForTaxi() != null) {
			for (Map.Entry<Integer, Queue<Request>> entry : z.getSharableRequestForTaxi().entrySet()) {
				sharableMap.put(String.valueOf(entry.getKey()), snapshotRequestQueue(entry.getValue()));
			}
		}
		m.put("sharableRequests", sharableMap);

		// Random seeds
		m.put("rand", serializeRandom(z.getRandom()));
		m.put("randDemand", serializeRandom(z.getRandomDemand()));
		m.put("randDiffusion", serializeRandom(z.getRandomDiffusion()));
		m.put("randMode", serializeRandom(z.getRandomMode()));
		m.put("randShare", serializeRandom(z.getRandomShare()));
		m.put("randRelocate", serializeRandom(z.getRandomRelocate()));

		return m;
	}

	// --------------- ChargingStation snapshot ---------------
	public static HashMap<String, Object> snapshotChargingStation(ChargingStation cs) {
		HashMap<String, Object> m = new HashMap<>();
		m.put("id", cs.getID());
		m.put("priceL2", cs.getPriceL2());
		m.put("priceL3", cs.getPriceL3());
		m.put("numChargedCar", cs.numChargedCar);
		m.put("numChargedBus", cs.numChargedBus);
		m.put("rand", serializeRandom(cs.getRandom()));

		// Queues: store vehicle IDs
		m.put("queueL2", vehicleIDList(cs.getQueueL2()));
		m.put("queueL3", vehicleIDList(cs.getQueueL3()));
		m.put("queueBus", vehicleIDList(cs.getQueueBus()));
		m.put("chargingL2", vehicleIDList(cs.getChargingL2()));
		m.put("chargingL3", vehicleIDList(cs.getChargingL3()));
		m.put("chargingBus", vehicleIDList(cs.getChargingBus()));

		return m;
	}

	private static ArrayList<Integer> vehicleIDList(Collection<? extends Vehicle> vehicles) {
		ArrayList<Integer> ids = new ArrayList<>();
		if (vehicles != null) {
			for (Vehicle v : vehicles) {
				ids.add(v.getID());
			}
		}
		return ids;
	}

	// --------------- Signal snapshot ---------------
	public static HashMap<String, Object> snapshotSignal(Signal s) {
		HashMap<String, Object> m = new HashMap<>();
		m.put("id", s.getID());
		m.put("state", s.getState());
		m.put("nextUpdateTick", s.getNextUpdateTick());
		m.put("phaseTick", s.getPhaseTick());
		return m;
	}

	// --------------- Road snapshot (dynamic state only) ---------------
	public static HashMap<String, Object> snapshotRoad(Road r) {
		HashMap<String, Object> m = new HashMap<>();
		m.put("id", r.getID());
		m.put("travelTime", r.getTravelTime());
		m.put("travelTimeP90", r.getTravelTimeP90());
		m.put("travelTimeEstimatorVersion", 2);
		m.put("completedTravelTimeMean", r.getCompletedTravelTimeMean());
		m.put("completedTravelTimeVariance", r.getCompletedTravelTimeVariance());
		m.put("effectiveTravelTimeSampleCount", r.getTravelTimeEffectiveSampleCount());
		m.put("lastTravelTimeSampleTick", r.getLastTravelTimeSampleTick());
		m.put("lastTravelTimeUpdateTick", r.getLastTravelTimeUpdateTick());
		m.put("travelTimeConfidence", r.getTravelTimeConfidence());
		m.put("liveTravelTimeVehicleCount", r.getTravelTimeLiveVehicleCount());
		m.put("liveTravelTimeStoppedCount", r.getTravelTimeLiveStoppedCount());
		m.put("liveTravelTimeLowerBound", r.getTravelTimeLiveLowerBound());
		m.put("liveTravelTimeMeanSpeed", r.getTravelTimeLiveMeanSpeed());
		m.put("pendingTravelTimeSum", r.getPendingTravelTimeSum());
		m.put("pendingTravelTimeSquareSum", r.getPendingTravelTimeSquareSum());
		m.put("pendingTravelTimeCount", r.getPendingTravelTimeCount());
		m.put("completedTravelTimeHistogram",
				r.getCompletedTravelTimeHistogramSnapshot());
		m.put("pendingTravelTimeHistogram",
				r.getPendingTravelTimeHistogramSnapshot());
		m.put("speedLimit", r.getSpeedLimit());
		m.put("lastBackgroundSpeedHour", r.getLastBackgroundSpeedHour());
		m.put("controlType", r.getControlType());
		m.put("currentEnergy", r.currentEnergy);
		m.put("totalEnergy", r.totalEnergy);
		m.put("currentFlow", r.currentFlow);
		m.put("totalFlow", r.totalFlow);
		m.put("prevFlow", r.prevFlow);
		m.put("parkingCapacity", r.getParkingCapacity());
		m.put("parkedNum", r.getParkedNum());
		ArrayList<Integer> enteringVehicleIDs = new ArrayList<>();
		for (Vehicle v : r.getEnteringVehicleQueueSnapshot()) {
			enteringVehicleIDs.add(v.getID());
		}
		m.put("enteringVehicleQueue", enteringVehicleIDs);
		return m;
	}

	private static void restoreRoadTravelTimeEstimator(Road road, HashMap<String, Object> state) {
		if (road == null || state == null || !state.containsKey("travelTimeEstimatorVersion")) return;
		road.restoreTravelTimeEstimatorState(
				toDouble(state.get("completedTravelTimeMean")),
				toDouble(state.get("completedTravelTimeVariance")),
				toDouble(state.get("effectiveTravelTimeSampleCount")),
				toInt(state.get("lastTravelTimeSampleTick")),
				toInt(state.get("lastTravelTimeUpdateTick")),
				toDouble(state.get("travelTimeConfidence")),
				toInt(state.get("liveTravelTimeVehicleCount")),
				toInt(state.get("liveTravelTimeStoppedCount")),
				toDouble(state.get("liveTravelTimeLowerBound")),
				toDouble(state.get("liveTravelTimeMeanSpeed")),
				toDouble(state.get("pendingTravelTimeSum")),
				toDouble(state.get("pendingTravelTimeSquareSum")),
				toInt(state.get("pendingTravelTimeCount")),
				state.containsKey("travelTimeP90")
						? toDouble(state.get("travelTimeP90")) : Double.NaN,
				toFloatArray(state.get("completedTravelTimeHistogram")),
				toFloatArray(state.get("pendingTravelTimeHistogram")));
	}

	private static void addConnectorSnapshotFields(HashMap<String, Object> target,
			Vehicle.ConnectorPersistenceSnapshot connectorState) {
		if (connectorState == null) return;
		ConnectorRoad connector = connectorState.getConnector();
		ConnectorRoad.ConnectorPath connectorPath = connectorState.getConnectorPath();
		target.put("connectorStateVersion", 4);
		target.put("connectorActive", true);
		target.put("connectorOrigID", connector.getOrigID());
		target.put("connectorPathId", connectorPath.getConnectorPathID());
		target.put("connectorPathSourceLaneID", connectorPath.getSourceLane().getID());
		target.put("connectorPathTargetLaneID", connectorPath.getTargetLane().getID());
		target.put("connectorPathViaLaneIDs",
				new ArrayList<String>(connectorPath.getViaLaneIDs()));
		target.put("connectorPathInternalEdgeIDs",
				new ArrayList<String>(connectorPath.getInternalEdgeIDs()));
		target.put("connectorSourceRoadID", connector.getSourceRoad().getID());
		target.put("connectorTargetRoadID", connector.getTargetRoad().getID());
		target.put("connectorIntersectionID", connector.getIntersectionID());
		target.put("connectorDistance", connectorState.getDistance());
		target.put("connectorNextDistance", connectorState.getNextDistance());
		target.put("connectorSegmentIndex", connectorState.getSegmentIndex());
		target.put("connectorLaneSlope", connectorState.getLaneSlope());
		ArrayList<ArrayList<Double>> coordinates = new ArrayList<ArrayList<Double>>();
		for (Coordinate coordinate : connectorState.getRemainingCoordinates()) {
			ArrayList<Double> point = new ArrayList<Double>(3);
			point.add(coordinate.x);
			point.add(coordinate.y);
			point.add(Double.isNaN(coordinate.z) ? 0.0 : coordinate.z);
			coordinates.add(point);
		}
		target.put("connectorCoordMap", coordinates);
	}

	public static HashMap<String, Object> snapshotLane(Lane l) {
		HashMap<String, Object> m = new HashMap<>();
		m.put("id", l.getID());
		m.put("speed", l.getSpeed());
		m.put("rand", serializeRandom(l.getRandom()));
		if (l instanceof AccessControlledLane) {
			m.put("accessPolicy", LaneAccessControl.snapshotPolicy((AccessControlledLane) l));
		}
		return m;
	}

	// A reset can restore different settings from the last ZIP's on-disk Data.properties.
	private static void putRuntimeSettings(HashMap<String, Object> globalState) {
		globalState.put("chargingTaperStartSoc", GlobalVariables.CHARGING_TAPER_START_SOC);
		globalState.put("chargingTargetSoc", GlobalVariables.CHARGING_TARGET_SOC);
		putBackgroundTrafficState(globalState);
	}

	private static void restoreRuntimeSettings(HashMap<String, Object> globalState) {
		// Older ZIPs use the values read from their Data.properties.
		GlobalVariables.restoreChargingConfig(
				toDouble(globalState.getOrDefault("chargingTaperStartSoc", GlobalVariables.CHARGING_TAPER_START_SOC)),
				toDouble(globalState.getOrDefault("chargingTargetSoc", GlobalVariables.CHARGING_TARGET_SOC)));
		restoreBackgroundTrafficState(globalState);
	}

	private static void putBackgroundTrafficState(HashMap<String, Object> globalState) {
		BackgroundTraffic profile = ContextCreator.background_traffic;
		if (globalState == null || profile == null) return;
		int currentTick = ContextCreator.getCurrentTick();
		BackgroundTraffic.ProfileStateSnapshot profileState =
				profile.snapshotProfileState(currentTick);
		globalState.put("backgroundSpeedEventFile", profileState.getEventFilePath());
		globalState.put("backgroundSpeedStdFile", profileState.getStdFilePath());
		globalState.put("backgroundSpeedHourOffset", profileState.getProfileHourOffset());
		globalState.put("backgroundSpeedCurrentHour",
				profileState.getCurrentProfileHour());
	}

	private static void restoreBackgroundTrafficState(HashMap<String, Object> globalState) {
		if (globalState == null) return;
		String eventFile = globalState.containsKey("backgroundSpeedEventFile")
				? (String) globalState.get("backgroundSpeedEventFile") : GlobalVariables.BT_EVENT_FILE;
		String stdFile = globalState.containsKey("backgroundSpeedStdFile")
				? (String) globalState.get("backgroundSpeedStdFile") : GlobalVariables.BT_STD_FILE;
		int savedTick = globalState.containsKey("currentTick")
				? toInt(globalState.get("currentTick")) : 0;
		boolean hasSavedHourOffset = globalState.containsKey("backgroundSpeedHourOffset");
		int hourOffset = hasSavedHourOffset
				? toInt(globalState.get("backgroundSpeedHourOffset")) : GlobalVariables.BT_START_HOUR;
		// The saved offset is the authoritative clock anchor. Current-hour-only
		// snapshots can reconstruct it, but must not override an exact offset by
		// using this process's potentially different refresh interval.
		if (!hasSavedHourOffset && globalState.containsKey("backgroundSpeedCurrentHour")) {
			int elapsedHours = Math.floorDiv(Math.max(0, savedTick),
					Math.max(1, GlobalVariables.SIMULATION_SPEED_REFRESH_INTERVAL));
			hourOffset = toInt(globalState.get("backgroundSpeedCurrentHour")) - elapsedHours;
		}
		GlobalVariables.restoreBackgroundTrafficConfig(eventFile, stdFile, hourOffset);
		if (ContextCreator.background_traffic == null) {
			ContextCreator.background_traffic = new BackgroundTraffic(eventFile, stdFile, hourOffset);
		} else {
			ContextCreator.background_traffic.restoreProfileState(eventFile, stdFile, hourOffset);
		}
	}

	public static SimulationSnapshot captureToMemory() {
		SimulationSnapshot snapshot = new SimulationSnapshot();

		HashMap<String, Object> globalState = new HashMap<>();
		globalState.put("currentTick", ContextCreator.getCurrentTick());
		globalState.put("agentID", getAgentIDCounter());
		globalState.put("globalRandom", serializeRandom(GlobalVariables.RandomGenerator));
		globalState.put("bsmRandom", serializeRandom(BSMDataStream.getRandom()));
		globalState.put("initTick", ContextCreator.initTick);
		globalState.put("zoneNum", ContextCreator.getZoneContext().ZONE_NUM);
		globalState.put("hubIndexes", new ArrayList<Integer>(ContextCreator.getZoneContext().HUB_INDEXES));
		putRuntimeSettings(globalState);
		try {
			putNetworkTopologyState(globalState);
		} catch (IOException e) {
			ContextCreator.logger.warn("Tick-0 snapshot cannot fingerprint the network: "
					+ e.getMessage());
		}
		snapshot.globalState = globalState;

		snapshot.vehicleSnapshots = new ArrayList<>();
		for (ElectricTaxi taxi : ContextCreator.getVehicleContext().getTaxis()) {
			snapshot.vehicleSnapshots.add(snapshotVehicle(taxi));
		}
		for (ElectricBus bus : ContextCreator.getVehicleContext().getBuses()) {
			snapshot.vehicleSnapshots.add(snapshotVehicle(bus));
		}
		for (int vid : ContextCreator.getVehicleContext().getPrivateVehicleIDList()) {
			Vehicle v = ContextCreator.getVehicleContext().getPrivateVehicle(vid);
			if (v != null) {
				HashMap<String, Object> snap = snapshotVehicle(v);
				snap.put("privateVID", vid);
				snapshot.vehicleSnapshots.add(snap);
			}
		}

		snapshot.zoneSnapshots = new ArrayList<>();
		for (Zone z : ContextCreator.getZoneContext().getAll()) {
			snapshot.zoneSnapshots.add(snapshotZone(z));
		}

		snapshot.chargingStationSnapshots = new ArrayList<>();
		for (ChargingStation cs : ContextCreator.getChargingStationContext().getAll()) {
			snapshot.chargingStationSnapshots.add(snapshotChargingStation(cs));
		}

		snapshot.signalSnapshots = new ArrayList<>();
		for (Signal s : ContextCreator.getSignalContext().getAll()) {
			snapshot.signalSnapshots.add(snapshotSignal(s));
		}

		snapshot.roadSnapshots = new ArrayList<>();
		for (Road r : ContextCreator.getRoadContext().getAllSteppableRoads()) {
			snapshot.roadSnapshots.add(snapshotRoad(r));
		}

		snapshot.laneSnapshots = new ArrayList<>();
		for (Lane l : ContextCreator.getLaneContext().getAll()) {
			snapshot.laneSnapshots.add(snapshotLane(l));
		}

		return snapshot;
	}

	public static boolean matchesCurrentFacilityMembership(SimulationSnapshot snapshot) {
		ArrayList<Integer> roadIDs = new ArrayList<Integer>();
		for (Road road : ContextCreator.getRoadContext().getAllSteppableRoads()) {
			roadIDs.add(road.getID());
		}
		return sameIDs(snapshot.roadSnapshots, roadIDs)
				&& sameIDs(snapshot.laneSnapshots, ContextCreator.getLaneContext().getIDList())
				&& sameIDs(snapshot.zoneSnapshots, ContextCreator.getZoneContext().getIDList())
				&& sameIDs(snapshot.chargingStationSnapshots, ContextCreator.getChargingStationContext().getIDList())
				&& sameIDs(snapshot.signalSnapshots, ContextCreator.getSignalContext().getIDList());
	}

	private static String currentTopologyMismatchReason(
			HashMap<String, Object> globalState) throws IOException {
		if (globalState == null
				|| !globalState.containsKey(CONNECTOR_SCHEMA_VERSION_KEY)
				|| !globalState.containsKey(NETWORK_SHA256_KEY)
				|| !globalState.containsKey(SWEPT_COLLISION_CHECK_KEY)) {
			return "snapshot predates topology fingerprints";
		}
		int savedSchema = toInt(globalState.get(CONNECTOR_SCHEMA_VERSION_KEY));
		if (savedSchema != RoadContext.CONNECTOR_TOPOLOGY_SCHEMA_VERSION) {
			return "connector schema " + savedSchema + " differs from runtime schema "
					+ RoadContext.CONNECTOR_TOPOLOGY_SCHEMA_VERSION;
		}
		String savedPath = normalizedConfiguredPath(globalState.get(NETWORK_FILE_KEY));
		String currentPath = normalizedConfiguredPath(GlobalVariables.NETWORK_FILE);
		if (savedPath.isEmpty() || !savedPath.equals(currentPath)) {
			return "configured network path differs";
		}
		String savedHash = String.valueOf(globalState.get(NETWORK_SHA256_KEY));
		String currentHash = sha256NetworkFile(GlobalVariables.NETWORK_FILE);
		if (!savedHash.equalsIgnoreCase(currentHash)) {
			return "network SHA-256 differs";
		}
		boolean savedSweptCollision =
				toBool(globalState.get(SWEPT_COLLISION_CHECK_KEY));
		if (savedSweptCollision
				!= GlobalVariables.ENABLE_INTERSECTION_SWEPT_COLLISION_CHECK) {
			return "intersection conflict configuration differs";
		}
		return null;
	}

	private static String normalizedConfiguredPath(Object path) {
		return path == null ? "" : path.toString().trim().replace('\\', '/');
	}

	private static void prepareNetworkForFullReload(
			HashMap<String, Object> globalState) throws IOException {
		GlobalVariables.reloadNetworkConfig();
		if (globalState == null) {
			throw new IOException("Snapshot global state is unavailable");
		}
		if (globalState.containsKey(SNAPSHOT_FORMAT_VERSION_KEY)
				&& toInt(globalState.get(SNAPSHOT_FORMAT_VERSION_KEY))
						> SNAPSHOT_FORMAT_VERSION) {
			throw new IOException("Snapshot format "
					+ toInt(globalState.get(SNAPSHOT_FORMAT_VERSION_KEY))
					+ " is newer than supported format " + SNAPSHOT_FORMAT_VERSION);
		}
		if (!globalState.containsKey(CONNECTOR_SCHEMA_VERSION_KEY)
				|| !globalState.containsKey(NETWORK_SHA256_KEY)) {
			ContextCreator.logger.warn("Legacy snapshot has no network fingerprint; "
					+ "performing a full network rebuild without content validation.");
			return;
		}
		int savedSchema = toInt(globalState.get(CONNECTOR_SCHEMA_VERSION_KEY));
		if (savedSchema != RoadContext.CONNECTOR_TOPOLOGY_SCHEMA_VERSION) {
			throw new IOException("Snapshot connector schema " + savedSchema
					+ " is incompatible with runtime schema "
					+ RoadContext.CONNECTOR_TOPOLOGY_SCHEMA_VERSION);
		}
		String savedPath = normalizedConfiguredPath(globalState.get(NETWORK_FILE_KEY));
		String configuredPath = normalizedConfiguredPath(GlobalVariables.NETWORK_FILE);
		if (!savedPath.isEmpty() && !savedPath.equals(configuredPath)) {
			throw new IOException("Snapshot network path " + savedPath
					+ " does not match restored Data.properties path " + configuredPath);
		}
		String savedHash = String.valueOf(globalState.get(NETWORK_SHA256_KEY));
		String configuredHash = sha256NetworkFile(GlobalVariables.NETWORK_FILE);
		if (!savedHash.equalsIgnoreCase(configuredHash)) {
			throw new IOException("Network file SHA-256 does not match the snapshot: "
					+ GlobalVariables.NETWORK_FILE);
		}
		if (globalState.containsKey(SWEPT_COLLISION_CHECK_KEY)
				&& toBool(globalState.get(SWEPT_COLLISION_CHECK_KEY))
						!= GlobalVariables.ENABLE_INTERSECTION_SWEPT_COLLISION_CHECK) {
			throw new IOException("Restored intersection conflict configuration "
					+ "does not match the snapshot");
		}
	}

	private static boolean canRestoreToCurrentFacilities(SimulationSnapshot snapshot) {
		try {
			String topologyMismatch =
					currentTopologyMismatchReason(snapshot.globalState);
			if (topologyMismatch != null) {
				ContextCreator.logger.info("Fast load disabled: " + topologyMismatch);
				return false;
			}
			return ContextCreator.getRoadContext() != null
					&& ContextCreator.getLaneContext() != null
					&& ContextCreator.getZoneContext() != null
					&& ContextCreator.getChargingStationContext() != null
					&& ContextCreator.getSignalContext() != null
					&& matchesCurrentFacilityMembership(snapshot);
		} catch (Exception e) {
			ContextCreator.logger.warn("Fast load facility check failed; will reload network: " + e.getMessage());
			return false;
		}
	}

	private static boolean sameIDs(ArrayList<HashMap<String, Object>> snapshots, List<Integer> currentIDs) {
		if (snapshots == null || currentIDs == null || snapshots.size() != currentIDs.size()) {
			return false;
		}
		HashSet<Integer> expected = new HashSet<>();
		for (HashMap<String, Object> snap : snapshots) {
			expected.add(toInt(snap.get("id")));
		}
		return expected.equals(new HashSet<Integer>(currentIDs));
	}

	private static void restoreZoneSnapshot(Zone z, HashMap<String, Object> zs) {
		z.setPublicTripTimeIndex(zs.containsKey("publicTripTimeIndex") ? toInt(zs.get("publicTripTimeIndex")) : -1);
		z.setPrivateTripTimeIndex(zs.containsKey("privateTripTimeIndex") ? toInt(zs.get("privateTripTimeIndex")) : 0);
		z.setLastDemandUpdateHour(zs.containsKey("lastDemandUpdateHour") ? toInt(zs.get("lastDemandUpdateHour")) : -1);
		z.invalidateModeSplitCache();

		z.setParkingVehicleStock(toInt(zs.get("parkingVehicleStock")));
		z.setFutureDemand(toDouble(zs.get("futureDemand")));
		z.setFutureSupply(toInt(zs.get("futureSupply")));
		z.setVehicleSurplus(toDouble(zs.get("vehicleSurplus")));
		z.setVehicleDeficiency(toDouble(zs.get("vehicleDeficiency")));

		z.numberOfGeneratedTaxiRequest = toInt(zs.get("numberOfGeneratedTaxiRequest"));
		z.numberOfGeneratedBusRequest = toInt(zs.get("numberOfGeneratedBusRequest"));
		z.numberOfGeneratedPrivateEVTrip = toInt(zs.get("numberOfGeneratedPrivateEVTrip"));
		z.numberOfGeneratedPrivateGVTrip = toInt(zs.get("numberOfGeneratedPrivateGVTrip"));
		z.arrivedPrivateEVTrip = toInt(zs.get("arrivedPrivateEVTrip"));
		z.arrivedPrivateGVTrip = toInt(zs.get("arrivedPrivateGVTrip"));
		z.taxiPickupRequest = toInt(zs.get("taxiPickupRequest"));
		z.busPickupRequest = toInt(zs.get("busPickupRequest"));
		z.taxiPickupPassengers = toInt(zs.get("taxiPickupPassengers"));
		z.busPickupPassengers = toInt(zs.get("busPickupPassengers"));
		z.taxiPickedUpRequest = toInt(zs.get("taxiPickedUpRequest"));
		z.busPickedUpRequest = toInt(zs.get("busPickedUpRequest"));
		z.taxiPickedUpPassengers = toInt(zs.get("taxiPickedUpPassengers"));
		z.busPickedUpPassengers = toInt(zs.get("busPickedUpPassengers"));
		z.taxiServedRequest = toInt(zs.get("taxiServedRequest"));
		z.busServedRequest = toInt(zs.get("busServedRequest"));
		z.taxiServedPassengers = toInt(zs.get("taxiServedPassengers"));
		z.busServedPassengers = toInt(zs.get("busServedPassengers"));
		z.numberOfLeavedTaxiRequest = toInt(zs.get("numberOfLeavedTaxiRequest"));
		z.numberOfLeavedBusRequest = toInt(zs.get("numberOfLeavedBusRequest"));
		z.numberOfLeavedTaxiPassengers = toInt(zs.get("numberOfLeavedTaxiPassengers"));
		z.numberOfLeavedBusPassengers = toInt(zs.get("numberOfLeavedBusPassengers"));
		z.numberOfRelocatedVehicles = toInt(zs.get("numberOfRelocatedVehicles"));
		z.taxiServedPassWaitingTime = toInt(zs.get("taxiServedPassWaitingTime"));
		z.busServedPassWaitingTime = toInt(zs.get("busServedPassWaitingTime"));
		z.taxiLeavedPassWaitingTime = toInt(zs.get("taxiLeavedPassWaitingTime"));
		z.busLeavedPassWaitingTime = toInt(zs.get("busLeavedPassWaitingTime"));
		z.taxiParkingTime = toInt(zs.get("taxiParkingTime"));
		z.taxiCruisingTime = toInt(zs.get("taxiCruisingTime"));
		z.setNRequestForTaxi(toInt(zs.get("nRequestForTaxi")));
		z.setNRequestForBus(toInt(zs.get("nRequestForBus")));

		restoreRequestQueue(z.getTaxiRequestQueue(), (List<?>) zs.get("taxiRequests"));
		restoreRequestQueue(z.getBusRequestQueue(), (List<?>) zs.get("busRequests"));
		restoreRequestQueue(z.getToAddTaxiRequestQueue(), (List<?>) zs.get("pendingTaxiRequests"));
		restoreRequestQueue(z.getToAddBusRequestQueue(), (List<?>) zs.get("pendingBusRequests"));

		Map<?, ?> sharableMap = (Map<?, ?>) zs.get("sharableRequests");
		if (sharableMap != null) {
			for (Map.Entry<?, ?> entry : sharableMap.entrySet()) {
				int destZone = toInt(entry.getKey());
				Queue<Request> queue = z.getSharableRequestForTaxi().get(destZone);
				if (queue == null) {
					queue = new LinkedList<Request>();
					z.getSharableRequestForTaxi().put(destZone, queue);
				}
				restoreRequestQueue(queue, (List<?>) entry.getValue());
			}
		}

		z.setRandom(deserializeRandom((String) zs.get("rand")));
		z.setRandomDemand(deserializeRandom((String) zs.get("randDemand")));
		z.setRandomDiffusion(deserializeRandom((String) zs.get("randDiffusion")));
		z.setRandomMode(deserializeRandom((String) zs.get("randMode")));
		z.setRandomShare(deserializeRandom((String) zs.get("randShare")));
		z.setRandomRelocate(deserializeRandom((String) zs.get("randRelocate")));
	}

	public static void restoreToCurrentContexts(SimulationSnapshot snapshot) {
		if (snapshot == null) {
			throw new IllegalArgumentException("Cannot restore a null simulation snapshot");
		}
		ContextCreator.getCityContext().resetConnectorTravelTimeRefresh();
		if (ContextCreator.getRoadContext() != null) {
			ContextCreator.getRoadContext().resetConnectorRuntimeState();
		}
		restoreRuntimeSettings(snapshot.globalState);

		String globalRandomStr = (String) snapshot.globalState.get("globalRandom");
		String bsmRandomStr = (String) snapshot.globalState.get("bsmRandom");
		int savedAgentID = toInt(snapshot.globalState.get("agentID"));

		LaneAccessControl.restorePolicies(snapshot.laneSnapshots,
				toInt(snapshot.globalState.get("currentTick")));
		HashMap<Integer, HashMap<String, Object>> laneStateMap = mapByID(snapshot.laneSnapshots);
		for (Lane l : ContextCreator.getLaneContext().getAll()) {
			HashMap<String, Object> ls = laneStateMap.get(l.getID());
			if (ls != null) {
				l.restoreRuntimeState(toDouble(ls.get("speed")), deserializeRandom((String) ls.get("rand")));
			} else {
				l.restoreRuntimeState(l.getSpeed(), null);
			}
		}

		HashMap<Integer, HashMap<String, Object>> roadStateMap = mapByID(snapshot.roadSnapshots);
		ContextCreator.coSimRoads.clear();
		for (Road r : ContextCreator.getRoadContext().getAllSteppableRoads()) {
			HashMap<String, Object> rs = roadStateMap.get(r.getID());
			if (rs != null) {
				r.restoreRuntimeState(
						toDouble(rs.get("travelTime")),
						toDouble(rs.get("speedLimit")),
						toDouble(rs.get("currentEnergy")),
						toDouble(rs.get("totalEnergy")),
						toInt(rs.get("currentFlow")),
						toInt(rs.get("totalFlow")),
						toInt(rs.get("prevFlow")),
						rs.containsKey("controlType") ? toInt(rs.get("controlType")) : Road.NONE_OF_THE_ABOVE,
						rs.containsKey("parkingCapacity") ? toInt(rs.get("parkingCapacity")) : toInt(rs.get("parking_capacity")),
						rs.containsKey("parkedNum") ? toInt(rs.get("parkedNum")) : toInt(rs.get("parked_num")),
						rs.containsKey("lastBackgroundSpeedHour")
								? toInt(rs.get("lastBackgroundSpeedHour")) : -1);
				restoreRoadTravelTimeEstimator(r, rs);
				if (!(r instanceof ConnectorRoad) && r.getControlType() == Road.COSIM) {
					ContextCreator.coSimRoads.put(r.getOrigID(), r);
				}
			}
		}
		ContextCreator.getCityContext().refreshRoadNetworkWeights();

		HashMap<Integer, HashMap<String, Object>> signalStateMap = mapByID(snapshot.signalSnapshots);
		for (Signal s : ContextCreator.getSignalContext().getAll()) {
			HashMap<String, Object> ss = signalStateMap.get(s.getID());
			if (ss != null) {
				s.restoreState(toInt(ss.get("state")), toInt(ss.get("nextUpdateTick")),
						toIntList((List<?>) ss.get("phaseTick")));
			}
		}

		HashMap<Integer, HashMap<String, Object>> zoneStateMap = mapByID(snapshot.zoneSnapshots);
		for (Zone z : ContextCreator.getZoneContext().getAll()) {
			z.clearRuntimeState();
			HashMap<String, Object> zs = zoneStateMap.get(z.getID());
			if (zs == null) continue;
			restoreZoneSnapshot(z, zs);
		}

		ContextCreator.getZoneContext().ZONE_NUM = toInt(snapshot.globalState.get("zoneNum"));
		ContextCreator.getZoneContext().HUB_INDEXES.clear();
		ContextCreator.getZoneContext().HUB_INDEXES.addAll(toIntList((List<?>) snapshot.globalState.get("hubIndexes")));

		HashMap<Integer, HashMap<String, Object>> csStateMap = mapByID(snapshot.chargingStationSnapshots);
		for (ChargingStation cs : ContextCreator.getChargingStationContext().getAll()) {
			cs.clearRuntimeState();
			HashMap<String, Object> css = csStateMap.get(cs.getID());
			if (css == null) continue;
			cs.setPrice(ChargingStation.L2, toDouble(css.get("priceL2")));
			cs.setPrice(ChargingStation.L3, toDouble(css.get("priceL3")));
			cs.numChargedCar.set(toInt(css.get("numChargedCar")));
			cs.numChargedBus.set(toInt(css.get("numChargedBus")));
			cs.setRandom(deserializeRandom((String) css.get("rand")));
		}

		HashMap<Integer, Vehicle> restoredVehicleMap = restoreVehicles(snapshot.vehicleSnapshots);
		restoreRoadEnteringQueues(snapshot.roadSnapshots, restoredVehicleMap);
		restoreLaneChangeStates(snapshot.vehicleSnapshots, restoredVehicleMap);
		restoreConnectorStates(snapshot.vehicleSnapshots, restoredVehicleMap);
		restoreDrivingStates(snapshot.vehicleSnapshots, restoredVehicleMap);
		ContextCreator.getVehicleContext().rebuildPendingTaxiRequestIndex();

		for (ChargingStation cs : ContextCreator.getChargingStationContext().getAll()) {
			HashMap<String, Object> css = csStateMap.get(cs.getID());
			if (css == null) continue;
			restoreChargingQueue(cs.getQueueL2(), (List<?>) css.get("queueL2"), restoredVehicleMap, false);
			restoreChargingQueue(cs.getQueueL3(), (List<?>) css.get("queueL3"), restoredVehicleMap, false);
			restoreChargingBusQueue(cs.getQueueBus(), (List<?>) css.get("queueBus"), restoredVehicleMap);
			restoreChargingList(cs.getChargingL2(), (List<?>) css.get("chargingL2"), restoredVehicleMap, false);
			restoreChargingList(cs.getChargingL3(), (List<?>) css.get("chargingL3"), restoredVehicleMap, false);
			restoreChargingBusList(cs.getChargingBus(), (List<?>) css.get("chargingBus"), restoredVehicleMap);
			cs.updateCapacity();
		}

		// The previous run's active roads and travel-time observations must not
		// leak into tick zero. Serial routing uses these indexes too.
		ContextCreator.getRoadContext().rebuildActiveRoadsFromState();
		GlobalVariables.RandomGenerator = deserializeRandom(globalRandomStr);
		BSMDataStream.setRandom(deserializeRandom(bsmRandomStr));
		setAgentIDCounter(savedAgentID);
	}

	private static HashMap<Integer, HashMap<String, Object>> mapByID(ArrayList<HashMap<String, Object>> snapshots) {
		HashMap<Integer, HashMap<String, Object>> stateMap = new HashMap<>();
		if (snapshots != null) {
			for (HashMap<String, Object> snap : snapshots) {
				stateMap.put(toInt(snap.get("id")), snap);
			}
		}
		return stateMap;
	}

	// ------------------------------------------------------------------ //
	//                     Top-level SAVE                                  //
	// ------------------------------------------------------------------ //
	public static void saveToZip(String zipPath) throws IOException {
		ContextCreator.logger.info("Saving simulation state to: " + zipPath);

		// 1. Build global state
		HashMap<String, Object> globalState = new HashMap<>();
		globalState.put("currentTick", ContextCreator.getCurrentTick());
		globalState.put("agentID", getAgentIDCounter());
		globalState.put("globalRandom", serializeRandom(GlobalVariables.RandomGenerator));
		globalState.put("bsmRandom", serializeRandom(BSMDataStream.getRandom()));
		globalState.put("initTick", ContextCreator.initTick);
		globalState.put("zoneNum", ContextCreator.getZoneContext().ZONE_NUM);
		globalState.put("hubIndexes", new ArrayList<Integer>(ContextCreator.getZoneContext().HUB_INDEXES));
		putRuntimeSettings(globalState);
		putNetworkTopologyState(globalState);

		// 2. Collect all vehicle snapshots
		ArrayList<HashMap<String, Object>> vehicleSnapshots = new ArrayList<>();
		// Taxis
		for (ElectricTaxi taxi : ContextCreator.getVehicleContext().getTaxis()) {
			vehicleSnapshots.add(snapshotVehicle(taxi));
		}
		// Buses
		for (ElectricBus bus : ContextCreator.getVehicleContext().getBuses()) {
			vehicleSnapshots.add(snapshotVehicle(bus));
		}
		// Private EVs and GVs
		for (int vid : ContextCreator.getVehicleContext().getPrivateVehicleIDList()) {
			Vehicle v = ContextCreator.getVehicleContext().getPrivateVehicle(vid);
			if (v != null) {
				HashMap<String, Object> snap = snapshotVehicle(v);
				snap.put("privateVID", vid);
				vehicleSnapshots.add(snap);
			}
		}

		// 3. Zone snapshots
		ArrayList<HashMap<String, Object>> zoneSnapshots = new ArrayList<>();
		for (Zone z : ContextCreator.getZoneContext().getAll()) {
			zoneSnapshots.add(snapshotZone(z));
		}

		// 4. Charging station snapshots
		ArrayList<HashMap<String, Object>> csSnapshots = new ArrayList<>();
		for (ChargingStation cs : ContextCreator.getChargingStationContext().getAll()) {
			csSnapshots.add(snapshotChargingStation(cs));
		}

		// 5. Signal snapshots
		ArrayList<HashMap<String, Object>> signalSnapshots = new ArrayList<>();
		for (Signal s : ContextCreator.getSignalContext().getAll()) {
			signalSnapshots.add(snapshotSignal(s));
		}

		// 6. Road snapshots (dynamic state only)
		ArrayList<HashMap<String, Object>> roadSnapshots = new ArrayList<>();
		for (Road r : ContextCreator.getRoadContext().getAllSteppableRoads()) {
			roadSnapshots.add(snapshotRoad(r));
		}

		// 7. Lane snapshots (dynamic state only)
		ArrayList<HashMap<String, Object>> laneSnapshots = new ArrayList<>();
		for (Lane l : ContextCreator.getLaneContext().getAll()) {
			laneSnapshots.add(snapshotLane(l));
		}

		// 8. Write everything to a zip
		File zipFile = new File(zipPath);
		if (zipFile.getParentFile() != null) {
			zipFile.getParentFile().mkdirs();
		}

		try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
			// data.properties
			String propsPath = System.getProperty("user.dir") + "/data/Data.properties";
			writeZipEntry(zos, "Data.properties", Files.readAllBytes(Paths.get(propsPath)));

			// simulation_state.json
			writeZipEntry(zos, "simulation_state.json", gson.toJson(globalState).getBytes("UTF-8"));

			// vehicles.json
			writeZipEntry(zos, "vehicles.json", gson.toJson(vehicleSnapshots).getBytes("UTF-8"));

			// zones.json
			writeZipEntry(zos, "zones.json", gson.toJson(zoneSnapshots).getBytes("UTF-8"));

			// charging_stations.json
			writeZipEntry(zos, "charging_stations.json", gson.toJson(csSnapshots).getBytes("UTF-8"));

			// signals.json
			writeZipEntry(zos, "signals.json", gson.toJson(signalSnapshots).getBytes("UTF-8"));

			// roads.json
			writeZipEntry(zos, "roads.json", gson.toJson(roadSnapshots).getBytes("UTF-8"));

			// lanes.json
			writeZipEntry(zos, "lanes.json", gson.toJson(laneSnapshots).getBytes("UTF-8"));
		}

		ContextCreator.logger.info("Simulation state saved successfully to: " + zipPath);
	}

	private static void writeZipEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
		zos.putNextEntry(new ZipEntry(name));
		zos.write(data);
		zos.closeEntry();
	}

	private static int getAgentIDCounter() {
		// Access the static agentID field via reflection since it's private
		try {
			java.lang.reflect.Field f = ContextCreator.class.getDeclaredField("agentID");
			f.setAccessible(true);
			return f.getInt(null);
		} catch (Exception e) {
			ContextCreator.logger.error("Failed to read agentID: " + e.getMessage());
			return 0;
		}
	}

	private static void setAgentIDCounter(int value) {
		try {
			java.lang.reflect.Field f = ContextCreator.class.getDeclaredField("agentID");
			f.setAccessible(true);
			f.setInt(null, value);
		} catch (Exception e) {
			ContextCreator.logger.error("Failed to set agentID: " + e.getMessage());
		}
	}

	// ------------------------------------------------------------------ //
	//                     Top-level LOAD                                  //
	// ------------------------------------------------------------------ //
	public static void loadFromZip(String zipPath) throws IOException {
		loadFromZip(zipPath, false);
	}

	public static void loadFromZip(String zipPath, boolean reloadNetwork) throws IOException {
		ContextCreator.logger.info("Loading simulation state from: " + zipPath);

		// Read all entries from the zip
		HashMap<String, byte[]> entries = new HashMap<>();
		try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zipPath))) {
			ZipEntry entry;
			while ((entry = zis.getNextEntry()) != null) {
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				byte[] buffer = new byte[8192];
				int len;
				while ((len = zis.read(buffer)) > 0) {
					baos.write(buffer, 0, len);
				}
				entries.put(entry.getName(), baos.toByteArray());
				zis.closeEntry();
			}
		}

		// 1. Restore data.properties
		if (entries.containsKey("Data.properties")) {
			String propsPath = System.getProperty("user.dir") + "/data/Data.properties";
			Files.write(Paths.get(propsPath), entries.get("Data.properties"));
			// Reload GlobalVariables config
			GlobalVariables.config = null;
			// Existing static fields retain their pre-load values unless explicitly
			// refreshed. This targeted reload supplies the correct fallback profile
			// for older snapshots which predate background-speed state in JSON.
			GlobalVariables.reloadBackgroundTrafficConfig();
			GlobalVariables.reloadChargingConfig();
			ContextCreator.logger.info("Data.properties restored");
		}
		
		ContextCreator.logger.info("Loaded properties");

		// 2. Parse JSON data
		HashMap<String, Object> globalState = gson.fromJson(
				new String(entries.get("simulation_state.json"), "UTF-8"),
				new TypeToken<HashMap<String, Object>>() {}.getType());
		
		

		ArrayList<HashMap<String, Object>> vehicleSnapshots = gson.fromJson(
				new String(entries.get("vehicles.json"), "UTF-8"),
				new TypeToken<ArrayList<HashMap<String, Object>>>() {}.getType());
		
		

		ArrayList<HashMap<String, Object>> zoneSnapshots = gson.fromJson(
				new String(entries.get("zones.json"), "UTF-8"),
				new TypeToken<ArrayList<HashMap<String, Object>>>() {}.getType());
		
		

		ArrayList<HashMap<String, Object>> csSnapshots = gson.fromJson(
				new String(entries.get("charging_stations.json"), "UTF-8"),
				new TypeToken<ArrayList<HashMap<String, Object>>>() {}.getType());
		
		
		ArrayList<HashMap<String, Object>> signalSnapshots = gson.fromJson(
				new String(entries.get("signals.json"), "UTF-8"),
				new TypeToken<ArrayList<HashMap<String, Object>>>() {}.getType());

		ArrayList<HashMap<String, Object>> roadSnapshots = gson.fromJson(
				new String(entries.get("roads.json"), "UTF-8"),
				new TypeToken<ArrayList<HashMap<String, Object>>>() {}.getType());

		ArrayList<HashMap<String, Object>> laneSnapshots = entries.containsKey("lanes.json")
				? gson.fromJson(new String(entries.get("lanes.json"), "UTF-8"),
						new TypeToken<ArrayList<HashMap<String, Object>>>() {}.getType())
				: new ArrayList<HashMap<String, Object>>();

		SimulationSnapshot snapshot = new SimulationSnapshot();
		snapshot.globalState = globalState;
		snapshot.vehicleSnapshots = vehicleSnapshots;
		snapshot.zoneSnapshots = zoneSnapshots;
		snapshot.chargingStationSnapshots = csSnapshots;
		snapshot.signalSnapshots = signalSnapshots;
		snapshot.roadSnapshots = roadSnapshots;
		snapshot.laneSnapshots = laneSnapshots;
		lastLoadFastRestore = false;

		// 3. Restore global state
		int savedTick = toInt(globalState.get("currentTick"));
		int savedAgentID = toInt(globalState.get("agentID"));
		int savedInitTick = toInt(globalState.get("initTick"));
		String globalRandomStr = (String) globalState.get("globalRandom");

		// Restore the global random generator
		GlobalVariables.RandomGenerator = deserializeRandom(globalRandomStr);
		BSMDataStream.setRandom(deserializeRandom((String) globalState.get("bsmRandom")));
		
//		ContextCreator.logger.info("Loaded global states");

		if (!reloadNetwork && canRestoreToCurrentFacilities(snapshot)) {
			ContextCreator.restoreForLoadWithoutNetworkRebuild(snapshot, savedTick);
			lastLoadFastRestore = true;
			ContextCreator.logger.info("Simulation state fast-loaded successfully from: " + zipPath);
			return;
		}
		if (!reloadNetwork) {
			ContextCreator.logger.warn("Fast load requested but saved facilities do not match current contexts; "
					+ "falling back to full network reload.");
		}
		prepareNetworkForFullReload(globalState);

		boolean useSharedRestorePath = !Boolean.getBoolean("metsr.snapshot.legacyLoadRestore");
		if (useSharedRestorePath) {
			ContextCreator.rebuildForLoad(savedInitTick, savedTick);
			restoreToCurrentContexts(snapshot);
			ContextCreator.logger.info("Simulation state loaded successfully from: " + zipPath);
			return;
		}

		// 4. Rebuild the road network and zone/charging station from data.properties
		// (similar to reset, but we'll restore dynamic state afterwards)
		ContextCreator.rebuildForLoad(savedInitTick, savedTick);
		restoreRuntimeSettings(globalState);

		// 5. Restore agent ID counter
		setAgentIDCounter(savedAgentID);
		if (globalState.containsKey("zoneNum")) {
			ContextCreator.getZoneContext().ZONE_NUM = toInt(globalState.get("zoneNum"));
		}
		if (globalState.containsKey("hubIndexes")) {
			ContextCreator.getZoneContext().HUB_INDEXES.clear();
			ContextCreator.getZoneContext().HUB_INDEXES.addAll(toIntList((List<?>) globalState.get("hubIndexes")));
		}

		// 6. Restore lane dynamic state
		LaneAccessControl.restorePolicies(laneSnapshots, savedTick);
		HashMap<Integer, HashMap<String, Object>> laneStateMap = new HashMap<>();
		for (HashMap<String, Object> ls : laneSnapshots) {
			laneStateMap.put(toInt(ls.get("id")), ls);
		}
		for (Lane l : ContextCreator.getLaneContext().getAll()) {
			HashMap<String, Object> ls = laneStateMap.get(l.getID());
			if (ls != null) {
				l.restoreRuntimeState(toDouble(ls.get("speed")), deserializeRandom((String) ls.get("rand")));
			}
		}

		// 7. Restore road dynamic state
		HashMap<Integer, HashMap<String, Object>> roadStateMap = new HashMap<>();
		for (HashMap<String, Object> rs : roadSnapshots) {
			roadStateMap.put(toInt(rs.get("id")), rs);
		}
		ContextCreator.coSimRoads.clear();
		for (Road r : ContextCreator.getRoadContext().getAllSteppableRoads()) {
			HashMap<String, Object> rs = roadStateMap.get(r.getID());
			if (rs != null) {
				r.restoreRuntimeState(
						toDouble(rs.get("travelTime")),
						toDouble(rs.get("speedLimit")),
						toDouble(rs.get("currentEnergy")),
						toDouble(rs.get("totalEnergy")),
						toInt(rs.get("currentFlow")),
						toInt(rs.get("totalFlow")),
						toInt(rs.get("prevFlow")),
						rs.containsKey("controlType") ? toInt(rs.get("controlType")) : Road.NONE_OF_THE_ABOVE,
						rs.containsKey("parkingCapacity") ? toInt(rs.get("parkingCapacity")) : toInt(rs.get("parking_capacity")),
						rs.containsKey("parkedNum") ? toInt(rs.get("parkedNum")) : toInt(rs.get("parked_num")),
						rs.containsKey("lastBackgroundSpeedHour")
								? toInt(rs.get("lastBackgroundSpeedHour")) : -1);
				restoreRoadTravelTimeEstimator(r, rs);
				if (!(r instanceof ConnectorRoad) && r.getControlType() == Road.COSIM) {
					ContextCreator.coSimRoads.put(r.getOrigID(), r);
				}
			}
		}
		ContextCreator.getCityContext().refreshRoadNetworkWeights();
		
//		ContextCreator.logger.info("Loaded road snapshots");


		// 8. Restore signal state
		HashMap<Integer, HashMap<String, Object>> signalStateMap = new HashMap<>();
		for (HashMap<String, Object> ss : signalSnapshots) {
			signalStateMap.put(toInt(ss.get("id")), ss);
		}
		for (Signal s : ContextCreator.getSignalContext().getAll()) {
			HashMap<String, Object> ss = signalStateMap.get(s.getID());
			if (ss != null) {
				int state = toInt(ss.get("state"));
				int nextUpdateTick = toInt(ss.get("nextUpdateTick"));
				ArrayList<Integer> phaseTick = toIntList((List<?>) ss.get("phaseTick"));
				s.restoreState(state, nextUpdateTick, phaseTick);
			}
		}
		
//		ContextCreator.logger.info("Loaded signal snapshots");


		// 9. Restore zone dynamic state
		HashMap<Integer, HashMap<String, Object>> zoneStateMap = new HashMap<>();
		for (HashMap<String, Object> zs : zoneSnapshots) {
			zoneStateMap.put(toInt(zs.get("id")), zs);
		}
		for (Zone z : ContextCreator.getZoneContext().getAll()) {
			z.clearRuntimeState();
			HashMap<String, Object> zs = zoneStateMap.get(z.getID());
			if (zs == null) continue;
			restoreZoneSnapshot(z, zs);
		}

//		ContextCreator.logger.info("Loaded zone snapshots");
		
		// 10. Restore charging station state (after vehicles are created)
		// We'll do this in two phases: first restore pricing/metrics/random, then queues

		HashMap<Integer, HashMap<String, Object>> csStateMap = new HashMap<>();
		for (HashMap<String, Object> css : csSnapshots) {
			csStateMap.put(toInt(css.get("id")), css);
		}
		for (ChargingStation cs : ContextCreator.getChargingStationContext().getAll()) {
			cs.clearRuntimeState();
			HashMap<String, Object> css = csStateMap.get(cs.getID());
			if (css == null) continue;
			cs.setPrice(ChargingStation.L2, toDouble(css.get("priceL2")));
			cs.setPrice(ChargingStation.L3, toDouble(css.get("priceL3")));
			cs.numChargedCar.set(toInt(css.get("numChargedCar")));
			cs.numChargedBus.set(toInt(css.get("numChargedBus")));
			cs.setRandom(deserializeRandom((String) css.get("rand")));
		}
		
//		ContextCreator.logger.info("Loaded cs snapshots");

		// 11. Restore vehicles
		// rebuildForLoad already created an empty VehicleContext, so no cleanup needed
		HashMap<Integer, Vehicle> restoredVehicleMap = new HashMap<>();
		VehicleContext vc = ContextCreator.getVehicleContext();

		// Now restore each vehicle from snapshot
		for (HashMap<String, Object> vs : vehicleSnapshots) {
			int vClass = toInt(vs.get("vehicleClass"));
			int vState = toInt(vs.get("vehicleState"));
			int vSensor = toInt(vs.get("vehicleSensorType"));
			int vID = toInt(vs.get("id"));

			Vehicle v;
			switch (vClass) {
				case Vehicle.ETAXI:
					v = restoreTaxi(vs);
					break;
				case Vehicle.EBUS:
					v = restoreBus(vs);
					break;
				case Vehicle.EV:
					v = restoreElectricVehicle(vs);
					break;
				default: // GV
					v = restoreBaseVehicle(vs);
					break;
			}

			// Set common fields
			v.setID(vID);
			v.setVehicleSensorType(vSensor);
			v.setState(vState);
			v.setCurrentCoord(new Coordinate(
					toDouble(vs.get("coordX")), toDouble(vs.get("coordY")),
					vs.containsKey("coordZ") ? toDouble(vs.get("coordZ")) : 0.0));
			v.setSpeed(toDouble(vs.get("speed")));
			v.setAccRate(toDouble(vs.get("accRate")));
			v.setBearing(toDouble(vs.get("bearing")));
			v.setOriginID(toInt(vs.get("originID")));
			v.setDestID(toInt(vs.get("destID")));
			v.setDepTime(toInt(vs.get("depTime")));
			v.setAccumulatedDistance(toDouble(vs.get("accumulatedDistance")));
			v.setNumTrips(toInt(vs.get("numTrips")));
			v.setMovingFlag(toBool(vs.get("movingFlag")));
			v.setCurrentParkingRoad(vs.containsKey("currentParkingRoad") ? toInt(vs.get("currentParkingRoad")) : -1);

			// Restore origin road
			int originRoadID = toInt(vs.get("originRoadID"));
			if (originRoadID >= 0) {
				Road originRoad = ContextCreator.getRoadContext().get(originRoadID);
				if (originRoad != null) v.setOriginRoad(originRoad);
			}
			int lastDeparturableRoadID = vs.containsKey("lastDeparturableRoadID") ? toInt(vs.get("lastDeparturableRoadID")) : -1;
			if (lastDeparturableRoadID >= 0) {
				Road lastDeparturableRoad = ContextCreator.getRoadContext().get(lastDeparturableRoadID);
				if (lastDeparturableRoad != null) v.setLastDeparturableRoad(lastDeparturableRoad);
			}

			// Resolve dest road (but don't set it yet -- setting it before
			// teleportVehicle would cause appendToRoad to trigger
			// rerouteAndSetNextRoad before the vehicle has a lane)
			int destRoadID = toInt(vs.get("destRoadID"));
			Road destRoad = null;
			if (destRoadID >= 0) {
				destRoad = ContextCreator.getRoadContext().get(destRoadID);
			}

			// Restore activity plan
			ArrayList<Plan> plans = new ArrayList<>();
			List<?> planList = (List<?>) vs.get("plans");
			if (planList != null) {
				for (Object po : planList) {
					Map<?, ?> pm = (Map<?, ?>) po;
					plans.add(new Plan(toInt(pm.get("zoneID")), toInt(pm.get("roadID")),
							toDouble(pm.get("departureTime"))));
				}
			}
			v.setActivityPlan(plans);

			// Restore random seeds
			v.setRandom(deserializeRandom((String) vs.get("rand")));
			v.setRandomRoute(deserializeRandom((String) vs.get("randRoute")));
			v.setRandomRelocate(deserializeRandom((String) vs.get("randRelocate")));
			v.setRandomCarFollow(deserializeRandom((String) vs.get("randCarFollow")));

			restoredVehicleMap.put(vID, v);

			// Register in appropriate maps
			if (v instanceof ElectricTaxi) {
				vc.registerTaxi((ElectricTaxi) v);
				ElectricTaxi taxi = (ElectricTaxi) v;
				restoreTaxiPoolMembership(vs, taxi, vc, vState);
			} else if (v instanceof ElectricBus) {
				vc.registerBus((ElectricBus) v);
			} else if (vs.containsKey("privateVID")) {
				int privateVID = toInt(vs.get("privateVID"));
				if (v instanceof ElectricVehicle) {
					vc.registerPrivateEV(privateVID, (ElectricVehicle) v);
				} else {
					vc.registerPrivateGV(privateVID, v);
				}
			}

			// Place vehicle on road if it was on road
			boolean wasOnRoad = toBool(vs.get("onRoad"));
			int roadID = toInt(vs.get("roadID"));
			int laneIndex = toInt(vs.get("laneIndex"));
			double distance = toDouble(vs.get("distance"));
			if (wasOnRoad && roadID != -1) {
				Road road = ContextCreator.getRoadContext().get(roadID);
				if (road != null) {
					Lane lane = null;
					if (laneIndex >= 0 && laneIndex < road.getNumberOfLanes()) {
						lane = road.getLane(laneIndex);
					} else if (road.getNumberOfLanes() > 0) {
						lane = road.getLane(0);
					}
					if (lane != null) {
						road.teleportVehicle(v, lane, Math.min(distance, lane.getLength()));
					}
				}
			}
			restoreDesiredSpeed(vs, v);

			// Restore dest road
			if (destRoad != null) {
				v.setDestRoad(destRoad);
			}

			// Restore routing state
			v.setAtOrigin(toBool(vs.get("atOrigin")));
			v.setReachDest(toBool(vs.get("isReachDest")));
			v.setLinkTravelTime(toDouble(vs.get("linkTravelTime")));
			v.setDistToTravel(toDouble(vs.get("distToTravel")));

			// Restore road path
			// Restore connector routing only after its saved path is attached.
			// Normal rerouting here can detach the vehicle and requeue it on the
			// source road before restoreConnectorStates validates its attachment.
			boolean restoringConnector = toBool(vs.get("connectorActive"))
					&& v.getRoad() instanceof ConnectorRoad;
			// A saved idle taxi deliberately has no successor, even if its last
			// destination is elsewhere. Loading must not start a new trip for it.
			boolean restoringDormantVehicle = v.isDormantOnRoad()
					&& vs.containsKey("nextRoadID") && toInt(vs.get("nextRoadID")) == -1;
			List<?> roadPathData = (List<?>) vs.get("roadPath");
			if (roadPathData != null && !roadPathData.isEmpty()) {
				ArrayList<Road> restoredPath = new ArrayList<>();
				boolean pathValid = true;
				for (Object idObj : roadPathData) {
					int rpId = toInt(idObj);
					Road rpRoad = ContextCreator.getRoadContext().get(rpId);
					if (rpRoad != null) {
						restoredPath.add(rpRoad);
					} else {
						pathValid = false;
						break;
					}
				}
				if (pathValid && !restoredPath.isEmpty()) {
					v.setRoadPath(restoredPath);
					if (restoredPath.size() >= 2 && !restoringConnector && !restoringDormantVehicle) {
						v.setNextRoadDirectly(restoredPath.get(1));
						v.assignNextLane();
					}
					v.setShadowImpact();
				} else if (v.isOnRoad() && destRoad != null
					&& !restoringConnector && !restoringDormantVehicle) {
					v.rerouteAndSetNextRoad();
				}
			} else if (v.isOnRoad() && destRoad != null
					&& !restoringConnector && !restoringDormantVehicle) {
				v.rerouteAndSetNextRoad();
			}
			restoreVehicleRecoveryState(v, vs);
			restoreVehicleStuckState(v, vs);
		}
//		ContextCreator.logger.info("Loaded vehicle snapshots");

		vc.rebuildTaxiRequestMaps();

		restoreRoadEnteringQueues(roadSnapshots, restoredVehicleMap);
		restoreLaneChangeStates(vehicleSnapshots, restoredVehicleMap);
		restoreConnectorStates(vehicleSnapshots, restoredVehicleMap);
		restoreDrivingStates(vehicleSnapshots, restoredVehicleMap);

		// 12. Restore charging station queues (now that vehicles are created)
		for (ChargingStation cs : ContextCreator.getChargingStationContext().getAll()) {
			HashMap<String, Object> css = csStateMap.get(cs.getID());
			if (css == null) continue;

			restoreChargingQueue(cs.getQueueL2(), (List<?>) css.get("queueL2"), restoredVehicleMap, false);
			restoreChargingQueue(cs.getQueueL3(), (List<?>) css.get("queueL3"), restoredVehicleMap, false);
			restoreChargingBusQueue(cs.getQueueBus(), (List<?>) css.get("queueBus"), restoredVehicleMap);
			restoreChargingList(cs.getChargingL2(), (List<?>) css.get("chargingL2"), restoredVehicleMap, false);
			restoreChargingList(cs.getChargingL3(), (List<?>) css.get("chargingL3"), restoredVehicleMap, false);
			restoreChargingBusList(cs.getChargingBus(), (List<?>) css.get("chargingBus"), restoredVehicleMap);
			cs.updateCapacity();
		}

		setAgentIDCounter(savedAgentID);
		ContextCreator.logger.info("Simulation state loaded successfully from: " + zipPath);
	}

	// ------------------------------------------------------------------ //
	//                     Vehicle restore helpers                         //
	// ------------------------------------------------------------------ //

	private static HashMap<Integer, Vehicle> restoreVehicles(ArrayList<HashMap<String, Object>> vehicleSnapshots) {
		HashMap<Integer, Vehicle> restoredVehicleMap = new HashMap<>();
		VehicleContext vc = ContextCreator.getVehicleContext();
		if (vehicleSnapshots == null) return restoredVehicleMap;

		for (HashMap<String, Object> vs : vehicleSnapshots) {
			int vClass = toInt(vs.get("vehicleClass"));
			int vState = toInt(vs.get("vehicleState"));
			int vSensor = toInt(vs.get("vehicleSensorType"));
			int vID = toInt(vs.get("id"));

			Vehicle v;
			switch (vClass) {
				case Vehicle.ETAXI:
					v = restoreTaxi(vs);
					break;
				case Vehicle.EBUS:
					v = restoreBus(vs);
					break;
				case Vehicle.EV:
					v = restoreElectricVehicle(vs);
					break;
				default:
					v = restoreBaseVehicle(vs);
					break;
			}

			v.setID(vID);
			v.setVehicleSensorType(vSensor);
			v.setState(vState);
			v.setCurrentCoord(new Coordinate(
					toDouble(vs.get("coordX")), toDouble(vs.get("coordY")),
					vs.containsKey("coordZ") ? toDouble(vs.get("coordZ")) : 0.0));
			v.setSpeed(toDouble(vs.get("speed")));
			v.setAccRate(toDouble(vs.get("accRate")));
			v.setBearing(toDouble(vs.get("bearing")));
			v.setOriginID(toInt(vs.get("originID")));
			v.setDestID(toInt(vs.get("destID")));
			v.setDepTime(toInt(vs.get("depTime")));
			v.setAccumulatedDistance(toDouble(vs.get("accumulatedDistance")));
			v.setNumTrips(toInt(vs.get("numTrips")));
			v.setMovingFlag(toBool(vs.get("movingFlag")));
			v.setCurrentParkingRoad(vs.containsKey("currentParkingRoad") ? toInt(vs.get("currentParkingRoad")) : -1);

			int originRoadID = toInt(vs.get("originRoadID"));
			if (originRoadID >= 0) {
				Road originRoad = ContextCreator.getRoadContext().get(originRoadID);
				if (originRoad != null) v.setOriginRoad(originRoad);
			}
			int lastDeparturableRoadID = vs.containsKey("lastDeparturableRoadID") ? toInt(vs.get("lastDeparturableRoadID")) : -1;
			if (lastDeparturableRoadID >= 0) {
				Road lastDeparturableRoad = ContextCreator.getRoadContext().get(lastDeparturableRoadID);
				if (lastDeparturableRoad != null) v.setLastDeparturableRoad(lastDeparturableRoad);
			}

			int destRoadID = toInt(vs.get("destRoadID"));
			Road destRoad = null;
			if (destRoadID >= 0) {
				destRoad = ContextCreator.getRoadContext().get(destRoadID);
			}

			ArrayList<Plan> plans = new ArrayList<>();
			List<?> planList = (List<?>) vs.get("plans");
			if (planList != null) {
				for (Object po : planList) {
					Map<?, ?> pm = (Map<?, ?>) po;
					plans.add(new Plan(toInt(pm.get("zoneID")), toInt(pm.get("roadID")),
							toDouble(pm.get("departureTime"))));
				}
			}
			v.setActivityPlan(plans);

			v.setRandom(deserializeRandom((String) vs.get("rand")));
			v.setRandomRoute(deserializeRandom((String) vs.get("randRoute")));
			v.setRandomRelocate(deserializeRandom((String) vs.get("randRelocate")));
			v.setRandomCarFollow(deserializeRandom((String) vs.get("randCarFollow")));

			restoredVehicleMap.put(vID, v);

			if (v instanceof ElectricTaxi) {
				vc.registerTaxi((ElectricTaxi) v);
				ElectricTaxi taxi = (ElectricTaxi) v;
				restoreTaxiPoolMembership(vs, taxi, vc, vState);
			} else if (v instanceof ElectricBus) {
				vc.registerBus((ElectricBus) v);
			} else if (vs.containsKey("privateVID")) {
				int privateVID = toInt(vs.get("privateVID"));
				if (v instanceof ElectricVehicle) {
					vc.registerPrivateEV(privateVID, (ElectricVehicle) v);
				} else {
					vc.registerPrivateGV(privateVID, v);
				}
			}

			boolean wasOnRoad = toBool(vs.get("onRoad"));
			int roadID = toInt(vs.get("roadID"));
			int laneIndex = toInt(vs.get("laneIndex"));
			double distance = toDouble(vs.get("distance"));
			if (wasOnRoad && roadID != -1) {
				Road road = ContextCreator.getRoadContext().get(roadID);
				if (road != null) {
					Lane lane = null;
					if (laneIndex >= 0 && laneIndex < road.getNumberOfLanes()) {
						lane = road.getLane(laneIndex);
					} else if (road.getNumberOfLanes() > 0) {
						lane = road.getLane(0);
					}
					if (lane != null) {
						road.teleportVehicle(v, lane, Math.min(distance, lane.getLength()));
					}
				}
			}
			restoreDesiredSpeed(vs, v);

			if (destRoad != null) {
				v.setDestRoad(destRoad);
			}

			v.setAtOrigin(toBool(vs.get("atOrigin")));
			v.setReachDest(toBool(vs.get("isReachDest")));
			v.setLinkTravelTime(toDouble(vs.get("linkTravelTime")));
			v.setDistToTravel(toDouble(vs.get("distToTravel")));

			// Restore connector routing only after its saved path is attached.
			// Normal rerouting here can detach the vehicle and requeue it on the
			// source road before restoreConnectorStates validates its attachment.
			boolean restoringConnector = toBool(vs.get("connectorActive"))
					&& v.getRoad() instanceof ConnectorRoad;
			// A saved idle taxi deliberately has no successor, even if its last
			// destination is elsewhere. Loading must not start a new trip for it.
			boolean restoringDormantVehicle = v.isDormantOnRoad()
					&& vs.containsKey("nextRoadID") && toInt(vs.get("nextRoadID")) == -1;
			List<?> roadPathData = (List<?>) vs.get("roadPath");
			if (roadPathData != null && !roadPathData.isEmpty()) {
				ArrayList<Road> restoredPath = new ArrayList<>();
				boolean pathValid = true;
				for (Object idObj : roadPathData) {
					int rpId = toInt(idObj);
					Road rpRoad = ContextCreator.getRoadContext().get(rpId);
					if (rpRoad != null) {
						restoredPath.add(rpRoad);
					} else {
						pathValid = false;
						break;
					}
				}
				if (pathValid && !restoredPath.isEmpty()) {
					v.setRoadPath(restoredPath);
					if (restoredPath.size() >= 2 && !restoringConnector && !restoringDormantVehicle) {
						v.setNextRoadDirectly(restoredPath.get(1));
						v.assignNextLane();
					}
					v.setShadowImpact();
				} else if (v.isOnRoad() && destRoad != null
					&& !restoringConnector && !restoringDormantVehicle) {
					v.rerouteAndSetNextRoad();
				}
			} else if (v.isOnRoad() && destRoad != null
					&& !restoringConnector && !restoringDormantVehicle) {
				v.rerouteAndSetNextRoad();
			}
			restoreVehicleRecoveryState(v, vs);
			restoreVehicleStuckState(v, vs);
		}

		vc.rebuildTaxiRequestMaps();

		return restoredVehicleMap;
	}

	private static ElectricTaxi restoreTaxi(HashMap<String, Object> vs) {
		ElectricTaxi taxi = new ElectricTaxi(restoredVehicleLength(vs));
		restoreEVFields(taxi, vs);
		taxi.setPassNum(toInt(vs.get("passNum")));
		taxi.setCurrentZone(toInt(vs.get("currentZone")));
		taxi.setCruisingTime(toInt(vs.get("cruisingTime")));
		taxi.setMatchedRequests(toInt(vs.get("matchedRequests")));
		taxi.setMatchedPassengers(vs.containsKey("matchedPassengers")
				? toInt(vs.get("matchedPassengers")) : toInt(vs.get("servedPass")));
		taxi.setPickupRequests(toInt(vs.get("pickupRequests")));
		taxi.setPickupPassengers(toInt(vs.get("pickupPassengers")));
		taxi.setDropoffRequests(toInt(vs.get("dropoffRequests")));
		taxi.setDropoffPassengers(toInt(vs.get("dropoffPassengers")));

		// Restore request queues
		LinkedList<Request> toBoard = new LinkedList<>();
		restoreRequestQueue(toBoard, (List<?>) vs.get("toBoardRequests"));
		taxi.setToBoardRequests(toBoard);

		LinkedList<Request> onBoard = new LinkedList<>();
		restoreRequestQueue(onBoard, (List<?>) vs.get("onBoardRequests"));
		taxi.setOnBoardRequests(onBoard);

		return taxi;
	}

	private static ElectricBus restoreBus(HashMap<String, Object> vs) {
		ArrayList<Integer> stopZones = toIntList((List<?>) vs.get("stopZones"));
		ArrayList<Integer> departureTimes = toIntList((List<?>) vs.get("departureTimes"));
		int routeID = toInt(vs.get("routeID"));

		ElectricBus bus = new ElectricBus(
				routeID, stopZones, departureTimes, restoredVehicleLength(vs));
		bus.setServiceType(vs.containsKey("serviceType")
				? ElectricBus.ServiceType.valueOf((String) vs.get("serviceType")) : ElectricBus.ServiceType.FIXED_ROUTE);
		restoreEVFields(bus, vs);
		bus.setPassNum(toInt(vs.get("passNum")));
		bus.setNextStop(toInt(vs.get("nextStop")));
		bus.setMatchedRequests(toInt(vs.get("matchedRequests")));
		bus.setMatchedPassengers(vs.containsKey("matchedPassengers")
				? toInt(vs.get("matchedPassengers")) : toInt(vs.get("servedPass")));
		bus.setPickupRequests(toInt(vs.get("pickupRequests")));
		bus.setPickupPassengers(toInt(vs.get("pickupPassengers")));
		bus.setDropoffRequests(toInt(vs.get("dropoffRequests")));
		bus.setDropoffPassengers(toInt(vs.get("dropoffPassengers")));

		// Restore per-stop request queues
		List<?> busTBR = (List<?>) vs.get("busToBoardRequests");
		if (busTBR != null) {
			ArrayList<Queue<Request>> tbr = bus.getToBoardRequests();
			for (int i = 0; i < Math.min(busTBR.size(), tbr.size()); i++) {
				restoreRequestQueue(tbr.get(i), (List<?>) busTBR.get(i));
			}
		}
		List<?> busOBR = (List<?>) vs.get("busOnBoardRequests");
		if (busOBR != null) {
			ArrayList<Queue<Request>> obr = bus.getOnBoardRequests();
			for (int i = 0; i < Math.min(busOBR.size(), obr.size()); i++) {
				restoreRequestQueue(obr.get(i), (List<?>) busOBR.get(i));
			}
		}

		return bus;
	}

	private static ElectricVehicle restoreElectricVehicle(HashMap<String, Object> vs) {
		ElectricVehicle ev = new ElectricVehicle(Vehicle.EV,
				Vehicle.NONE_OF_THE_ABOVE, restoredVehicleLength(vs));
		restoreEVFields(ev, vs);
		return ev;
	}

	private static Vehicle restoreBaseVehicle(HashMap<String, Object> vs) {
		return new Vehicle(Vehicle.GV,
				Vehicle.NONE_OF_THE_ABOVE, restoredVehicleLength(vs));
	}

	private static void restoreVehicleRecoveryState(Vehicle vehicle, Map<String, Object> snapshot) {
		vehicle.restoreWaitingForLaneAccess(Boolean.TRUE.equals(snapshot.get("waitingForLaneAccess")));
		int recoveryRoadID = snapshot.containsKey("recoveryRoadID")
				? toInt(snapshot.get("recoveryRoadID")) : -1;
		Road recoveryRoad = recoveryRoadID < 0 ? null : ContextCreator.getRoadContext().get(recoveryRoadID);
		if (recoveryRoadID >= 0 && recoveryRoad == null) {
			throw new IllegalStateException("Missing recovery road " + recoveryRoadID);
		}
		vehicle.restoreRecoveryState(recoveryRoad,
				snapshot.containsKey("recoveryReadyTick") ? toInt(snapshot.get("recoveryReadyTick")) : -1,
				snapshot.containsKey("lastDeparturableRoadExitTick") ? toInt(snapshot.get("lastDeparturableRoadExitTick")) : -1,
				snapshot.containsKey("departurableExcursionTicks") ? toInt(snapshot.get("departurableExcursionTicks")) : 0,
				snapshot.containsKey("departurableExcursionStartTick") ? toInt(snapshot.get("departurableExcursionStartTick")) : -1);
	}

	private static double restoredVehicleLength(HashMap<String, Object> vs) {
		return vs != null && vs.containsKey("length")
				? toDouble(vs.get("length")) : GlobalVariables.DEFAULT_VEHICLE_LENGTH;
	}

	private static void restoreEVFields(ElectricVehicle ev, HashMap<String, Object> vs) {
		ev.setEnergyParameters(vs.get("energyParameters") == null ? null
				: gson.fromJson(gson.toJsonTree(vs.get("energyParameters")),
						ElectricVehicle.EnergyParameters.class));
		if (vs.containsKey("batteryLevel")) ev.setBatteryLevelDirectly(toDouble(vs.get("batteryLevel")));
		if (vs.containsKey("batteryCapacity")) ev.setBatteryCapacity(toDouble(vs.get("batteryCapacity")));
		if (vs.containsKey("onChargingRoute")) ev.setOnChargingRoute(toBool(vs.get("onChargingRoute")));
		if (vs.containsKey("totalConsume")) ev.setTotalConsume(toDouble(vs.get("totalConsume")));
		if (vs.containsKey("tripConsume")) ev.setTripConsume(toDouble(vs.get("tripConsume")));
		if (vs.containsKey("linkConsume")) ev.setLinkConsume(toDouble(vs.get("linkConsume")));
		if (vs.containsKey("mass")) ev.setMass_(toDouble(vs.get("mass")));
		if (vs.containsKey("lowerRechargeLevel")) ev.setLowerRechargeLevel(toDouble(vs.get("lowerRechargeLevel")));
		if (vs.containsKey("higherRechargeLevel")) ev.setHigherRechargeLevel(toDouble(vs.get("higherRechargeLevel")));
		if (vs.containsKey("metersPerKwh")) ev.setMetersPerKwh(toDouble(vs.get("metersPerKwh")));
		if (vs.containsKey("chargingTime")) ev.setChargingTime(toInt(vs.get("chargingTime")));
		if (vs.containsKey("chargingWaitingTime")) ev.setChargingWaitingTime(toInt(vs.get("chargingWaitingTime")));
		if (vs.containsKey("initialChargingState")) ev.setInitialChargingState(toDouble(vs.get("initialChargingState")));
	}

	private static void restoreLaneChangeStates(
			ArrayList<HashMap<String, Object>> vehicleSnapshots,
			HashMap<Integer, Vehicle> restoredVehicleMap) {
		if (vehicleSnapshots == null || restoredVehicleMap == null) return;
		for (HashMap<String, Object> vs : vehicleSnapshots) {
			if (vs == null || !vs.containsKey("laneChangeActive")
					|| !toBool(vs.get("laneChangeActive"))) continue;
			Vehicle vehicle = restoredVehicleMap.get(toInt(vs.get("id")));
			if (vehicle == null || vehicle.getRoad() == null || vehicle.getLane() == null) continue;
			int targetIndex = vs.containsKey("laneChangeTargetLaneIndex")
					? toInt(vs.get("laneChangeTargetLaneIndex")) : -1;
			Road road = vehicle.getRoad();
			if (targetIndex < 0 || targetIndex >= road.getNumberOfLanes()) continue;
			vehicle.restoreLaneChangeManeuver(road.getLane(targetIndex),
					vs.containsKey("laneChangeElapsedSeconds")
							? toDouble(vs.get("laneChangeElapsedSeconds")) : 0.0,
					vs.containsKey("laneChangeDurationSeconds")
							? toDouble(vs.get("laneChangeDurationSeconds")) : 0.0,
					vs.containsKey("laneChangeLateralDistanceMeters")
							? toDouble(vs.get("laneChangeLateralDistanceMeters")) : 0.0);
		}
	}

	private static void restoreDrivingStates(ArrayList<HashMap<String, Object>> records,
			HashMap<Integer, Vehicle> vehicles) {
		if (records == null) return;
		for (HashMap<String, Object> state : records) {
			Vehicle vehicle = vehicles.get(toInt(state.get("id")));
			if (vehicle != null) vehicle.restoreDrivingState(state);
		}
	}

	private static void restoreConnectorStates(
			ArrayList<HashMap<String, Object>> vehicleSnapshots,
			HashMap<Integer, Vehicle> restoredVehicleMap) {
		RoadContext roadContext = ContextCreator.getRoadContext();
		if (roadContext == null || vehicleSnapshots == null || restoredVehicleMap == null) return;
		for (HashMap<String, Object> vs : vehicleSnapshots) {
			if (!toBool(vs.get("connectorActive"))) continue;
			int stateVersion = toInt(vs.get("connectorStateVersion"));
			if (stateVersion != 4) {
				throw new IllegalStateException("Unsupported connector snapshot version "
						+ stateVersion + " for vehicle " + toInt(vs.get("id")));
			}
			Vehicle vehicle = restoredVehicleMap.get(toInt(vs.get("id")));
			if (vehicle == null) {
				throw new IllegalStateException("Missing restored connector vehicle "
						+ toInt(vs.get("id")));
			}
			int sourceRoadID = toInt(vs.get("connectorSourceRoadID"));
			int targetRoadID = toInt(vs.get("connectorTargetRoadID"));
			ConnectorRoad connector = roadContext.getConnector(sourceRoadID, targetRoadID);
			if (connector == null) {
				throw new IllegalStateException("Saved connector topology is unavailable for vehicle "
						+ vehicle.getID() + ": " + sourceRoadID + " -> " + targetRoadID);
			}
			// Older snapshots may retain connector overlap after entering the target
			// road. The road attachment is already restored; discard that reservation.
			if (toBool(vs.get("connectorFrontCleared"))
					&& vehicle.getRoad() == connector.getTargetRoad()
					&& vehicle.getLane() != null
					&& vehicle.getLane().getRoad() == vehicle.getRoad()) {
				continue;
			}
			Object savedOrigID = vs.get("connectorOrigID");
			if (savedOrigID != null && !connector.getOrigID().equals(savedOrigID.toString())) {
				throw new IllegalStateException("Saved connector ID does not match rebuilt topology for vehicle "
						+ vehicle.getID());
			}
			ConnectorRoad.ConnectorPath connectorPath = connector.getPathByID(
					toInt(vs.get("connectorPathId")));
			if (connectorPath == null) {
				throw new IllegalStateException("Saved connector path is unavailable for vehicle "
						+ vehicle.getID());
			}
			Lane sourceLane = ContextCreator.getLaneContext().get(
					toInt(vs.get("connectorPathSourceLaneID")));
			if (sourceLane == null || sourceLane.getRoad() != connector.getSourceRoad()
					|| connectorPath.getSourceLane() != sourceLane
					|| connectorPath.getTargetLane().getID()
							!= toInt(vs.get("connectorPathTargetLaneID"))
					|| !connectorPath.getViaLaneIDs().equals(
							toStringList(vs.get("connectorPathViaLaneIDs")))
					|| !connectorPath.getInternalEdgeIDs().equals(
							toStringList(vs.get("connectorPathInternalEdgeIDs")))) {
				throw new IllegalStateException("Saved connector path index does not match "
						+ "rebuilt topology for vehicle " + vehicle.getID());
			}
			if (vs.containsKey("connectorIntersectionID")
					&& connector.getIntersectionID()
							!= toInt(vs.get("connectorIntersectionID"))) {
				throw new IllegalStateException("Saved connector intersection does not match "
						+ "rebuilt topology for vehicle " + vehicle.getID());
			}
			ArrayList<Coordinate> remainingCoordinates = new ArrayList<Coordinate>();
			Object rawCoordinates = vs.get("connectorCoordMap");
			if (rawCoordinates instanceof List<?>) {
				for (Object rawPoint : (List<?>) rawCoordinates) {
					if (!(rawPoint instanceof List<?>)) continue;
					List<?> point = (List<?>) rawPoint;
					if (point.size() < 2) continue;
					remainingCoordinates.add(new Coordinate(toDouble(point.get(0)),
							toDouble(point.get(1)),
							point.size() >= 3 ? toDouble(point.get(2)) : 0.0));
				}
			}
			vehicle.restoreConnectorPersistenceState(connector, connectorPath,
					remainingCoordinates, toDouble(vs.get("connectorDistance")),
					toDouble(vs.get("connectorNextDistance")),
					toInt(vs.get("connectorSegmentIndex")),
					toDouble(vs.get("connectorLaneSlope")),
					new Coordinate(toDouble(vs.get("coordX")),
							toDouble(vs.get("coordY")),
							vs.containsKey("coordZ") ? toDouble(vs.get("coordZ")) : 0.0),
					toDouble(vs.get("bearing")));
			// Occupancy and an active trip are independent: an idle native taxi
			// can retain its connector path while waiting for a new assignment.
			if (vs.containsKey("nextRoadID") && toInt(vs.get("nextRoadID")) == -1) {
				vehicle.setNextRoadDirectly(null);
				vehicle.assignNextLane();
			}
		}
		roadContext.finishConnectorStateRestore();
	}

	private static void restoreRoadEnteringQueues(ArrayList<HashMap<String, Object>> roadSnapshots,
			HashMap<Integer, Vehicle> restoredVehicleMap) {
		if (roadSnapshots == null || restoredVehicleMap == null) return;
		HashMap<Integer, Integer> selectedRoadByVehicle = new HashMap<Integer, Integer>();
		for (HashMap<String, Object> rs : roadSnapshots) {
			if (rs == null) continue;
			int roadID = toInt(rs.get("id"));
			for (int vehicleID : toIntList((List<?>) rs.get("enteringVehicleQueue"))) {
				Vehicle vehicle = restoredVehicleMap.get(vehicleID);
				if (vehicle == null || vehicle.isOnRoad()) continue;
				Integer selectedRoadID = selectedRoadByVehicle.get(vehicleID);
				int preferredRoadID = vehicle.hasPendingRecovery()
						? vehicle.getRecoveryRoad().getID() : vehicle.getOriginRoad();
				if (preferredRoadID < 0) {
					preferredRoadID = vehicle.getLastDeparturableRoad();
				}
				if (selectedRoadID == null || roadID == preferredRoadID) {
					selectedRoadByVehicle.put(vehicleID, roadID);
				}
			}
		}
		for (HashMap<String, Object> rs : roadSnapshots) {
			if (rs == null) continue;
			int roadID = toInt(rs.get("id"));
			Road road = ContextCreator.getRoadContext().get(roadID);
			if (road == null) continue;
			ArrayList<Vehicle> queue = new ArrayList<Vehicle>();
			HashSet<Integer> localVehicleIDs = new HashSet<Integer>();
			for (int vehicleID : toIntList((List<?>) rs.get("enteringVehicleQueue"))) {
				Vehicle vehicle = restoredVehicleMap.get(vehicleID);
				Integer selectedRoadID = selectedRoadByVehicle.get(vehicleID);
				if (vehicle != null && !vehicle.isOnRoad()
						&& selectedRoadID != null && selectedRoadID.intValue() == roadID
						&& localVehicleIDs.add(vehicleID)) {
					queue.add(vehicle);
				}
			}
			road.restoreEnteringVehicleQueue(queue);
		}
	}

	// ------------------------------------------------------------------ //
	//               Request and queue restore helpers                     //
	// ------------------------------------------------------------------ //

	private static void restoreRequestQueue(Queue<Request> queue, List<?> data) {
		if (queue == null) return;
		queue.clear();
		if (data == null) return;
		for (Object obj : data) {
			Map<?, ?> rm = (Map<?, ?>) obj;
			Request r = new Request(
					toInt(rm.get("origin")),
					toInt(rm.get("dest")),
					toInt(rm.get("originRoad")),
					toInt(rm.get("destRoad")),
					toInt(rm.get("numPeople")));
			r.setID(toInt(rm.get("id")));
			int maxWaitingTime = toInt(rm.get("maxWaitingTime"));
			if (rm.containsKey("maxWaitingTimeExplicit") && toBool(rm.get("maxWaitingTimeExplicit"))) {
				r.setMaxWaitingTime(maxWaitingTime);
			} else {
				r.setGeneratedMaxWaitingTime(maxWaitingTime);
			}
			r.setCurrentWaitingTime(toInt(rm.get("currentWaitingTime")));
			r.setWillingToShare(toBool(rm.get("willingToShare")));
			r.setBusRoute(toInt(rm.get("busRouteID")));
			r.generationTime = toInt(rm.get("generationTime"));
			r.matchedTime = toInt(rm.get("matchedTime"));
			r.pickupTime = toInt(rm.get("pickupTime"));
			r.arriveTIme = toInt(rm.get("arriveTime"));

			// Restore activity plan for requests
			List<?> planList = (List<?>) rm.get("activityPlan");
			if (planList != null && !planList.isEmpty()) {
				LinkedList<Plan> plans = new LinkedList<>();
				for (Object po : planList) {
					Map<?, ?> pm = (Map<?, ?>) po;
					plans.add(new Plan(toInt(pm.get("zoneID")), toInt(pm.get("roadID")),
							toDouble(pm.get("departureTime"))));
				}
				r.clearActivityPlan();
				r.getActivityPlan().addAll(plans);
			}

			queue.add(r);
		}
	}

	private static void restoreChargingQueue(LinkedList<ElectricVehicle> queue, List<?> idList,
			HashMap<Integer, Vehicle> vehicleMap, boolean dummy) {
		if (queue == null) return;
		queue.clear();
		if (idList == null) return;
		for (Object idObj : idList) {
			int vid = toInt(idObj);
			Vehicle v = vehicleMap.get(vid);
			if (v instanceof ElectricVehicle) {
				queue.add((ElectricVehicle) v);
			}
		}
	}

	private static void restoreChargingBusQueue(LinkedList<ElectricBus> queue, List<?> idList,
			HashMap<Integer, Vehicle> vehicleMap) {
		if (queue == null) return;
		queue.clear();
		if (idList == null) return;
		for (Object idObj : idList) {
			int vid = toInt(idObj);
			Vehicle v = vehicleMap.get(vid);
			if (v instanceof ElectricBus) {
				queue.add((ElectricBus) v);
			}
		}
	}

	private static void restoreChargingList(ArrayList<ElectricVehicle> list, List<?> idList,
			HashMap<Integer, Vehicle> vehicleMap, boolean dummy) {
		if (list == null) return;
		list.clear();
		if (idList == null) return;
		for (Object idObj : idList) {
			int vid = toInt(idObj);
			Vehicle v = vehicleMap.get(vid);
			if (v instanceof ElectricVehicle) {
				list.add((ElectricVehicle) v);
			}
		}
	}

	private static void restoreChargingBusList(ArrayList<ElectricBus> list, List<?> idList,
			HashMap<Integer, Vehicle> vehicleMap) {
		if (list == null) return;
		list.clear();
		if (idList == null) return;
		for (Object idObj : idList) {
			int vid = toInt(idObj);
			Vehicle v = vehicleMap.get(vid);
			if (v instanceof ElectricBus) {
				list.add((ElectricBus) v);
			}
		}
	}

	// ------------------------------------------------------------------ //
	//                     Type conversion helpers                         //
	// ------------------------------------------------------------------ //

	private static int toInt(Object obj) {
		if (obj == null) return 0;
		if (obj instanceof Number) return ((Number) obj).intValue();
		return Integer.parseInt(obj.toString());
	}

	private static double toDouble(Object obj) {
		if (obj == null) return 0.0;
		if (obj instanceof Number) return ((Number) obj).doubleValue();
		return Double.parseDouble(obj.toString());
	}

	private static boolean toBool(Object obj) {
		if (obj == null) return false;
		if (obj instanceof Boolean) return (Boolean) obj;
		return Boolean.parseBoolean(obj.toString());
	}

	private static float[] toFloatArray(Object obj) {
		if (obj instanceof float[]) return ((float[]) obj).clone();
		if (obj instanceof double[]) {
			double[] values = (double[]) obj;
			float[] result = new float[values.length];
			for (int i = 0; i < values.length; i++) result[i] = (float) values[i];
			return result;
		}
		if (!(obj instanceof List<?>)) return null;
		List<?> values = (List<?>) obj;
		float[] result = new float[values.size()];
		for (int i = 0; i < values.size(); i++) {
			Object value = values.get(i);
			result[i] = value instanceof Number
					? ((Number) value).floatValue() : Float.parseFloat(value.toString());
		}
		return result;
	}

	private static ArrayList<Integer> toIntList(List<?> list) {
		ArrayList<Integer> result = new ArrayList<>();
		if (list != null) {
			for (Object obj : list) {
				result.add(toInt(obj));
			}
		}
		return result;
	}

	private static ArrayList<String> toStringList(Object value) {
		ArrayList<String> result = new ArrayList<String>();
		if (!(value instanceof List<?>)) return result;
		for (Object item : (List<?>) value) {
			if (item != null) result.add(item.toString());
		}
		return result;
	}
}
