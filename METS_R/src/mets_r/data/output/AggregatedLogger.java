package mets_r.data.output;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.facility.Lane;
import mets_r.facility.Road;
import mets_r.facility.Zone;
import mets_r.mobility.Request;
import mets_r.mobility.ElectricBus;
import mets_r.mobility.ElectricTaxi;
import mets_r.mobility.ElectricVehicle;
import mets_r.mobility.Vehicle;

/** Owns the CSV writers for aggregate reports and trips still active at shutdown. */
public class AggregatedLogger {
	// --- Public fields ---

	public BufferedWriter ev_logger; // EV Trip logger
	public BufferedWriter bus_logger; // EV Bus Trip logger
	public BufferedWriter link_logger; // Link energy logger
	public BufferedWriter network_logger; // Road network vehicle logger
	public BufferedWriter zone_logger; // Zone logger
	public BufferedWriter charger_logger; // Charger logger
	public BufferedWriter request_logger; // Request logger
	public BufferedWriter unfinished_trip_logger; // Trips still active at simulation shutdown

	// --- CSV writer lifecycle ---

	public AggregatedLogger() {
		String outDir = GlobalVariables.AGG_DEFAULT_PATH;
		String timestamp = new SimpleDateFormat("YYYY-MM-dd-hh-mm-ss").format(new Date()); 
		String outpath = outDir + File.separatorChar + GlobalVariables.NUM_OF_EV + "_" + GlobalVariables.NUM_OF_BUS; 
		try {
			Files.createDirectories(Paths.get(outpath));
		} catch (IOException e1) {
			e1.printStackTrace();
		}
		
		try {
			FileWriter fw = new FileWriter(outpath + File.separatorChar + "EVLog-" + timestamp + ".csv", false);
			ev_logger = new BufferedWriter(fw);
			ev_logger.write("tick,vehicleID,tripType,originID,destID,originRoad,destRoad,distance,departureTime,tripEnergy,choice,passOnBoard,matchedRequests,matchedPassengers,pickupRequests,pickupPassengers,dropoffRequests,dropoffPassengers");
			ev_logger.newLine();
			ev_logger.flush();
		} catch (IOException e) {
			e.printStackTrace();
		}
		try {
			FileWriter fw = new FileWriter(outpath + File.separatorChar + "BusLog-" + timestamp + ".csv", false);
			bus_logger = new BufferedWriter(fw);
			bus_logger.write(
					"tick,vehicleID,routeID,tripType,originID,destID,distance,departureTime,tripEnergy,choice,passOnBoard,matchedRequests,matchedPassengers,pickupRequests,pickupPassengers,dropoffRequests,dropoffPassengers");
			bus_logger.newLine();
			bus_logger.flush();
		} catch (IOException e) {
			e.printStackTrace();
		}
		try {
			FileWriter fw = new FileWriter(outpath + File.separatorChar + "LinkLog-" + timestamp + ".csv", false);
			link_logger = new BufferedWriter(fw);
			link_logger.write("tick,linkID,flow,speed,consumption");
			link_logger.newLine();
			link_logger.flush();
		} catch (IOException e) {
			e.printStackTrace();
		}
		try {
			FileWriter fw = new FileWriter(outpath + File.separatorChar + "NetworkLog-" + timestamp + ".csv", false);
			network_logger = new BufferedWriter(fw);
			network_logger.write(
					"tick,vehOnRoad,emptyTrip,chargingTrip,generatedTaxiRequests,generatedBusRequests,"
							+ "taxiMatchedRequests,busMatchedRequests,"
							+ "taxiDropoffRequests,busDropoffRequests,"
							+ "taxiLeftRequests,busLeftRequests,"
							+ "numWaitingTaxiRequests,numWaitingBusRequests,"
							+ "batteryMean,batteryStd,"
							+ "generatedPrivateEVTrip, generatedPrivateGVTrip,"
							+ "arrivedPrivateEVTrip, arrivedPrivateGVTrip,"
							+ "totalEnergyPrivateEV,totalEnergyETaxi,totalEnergyEBus,totalEnergy,"
							+ "timeStamp");
			network_logger.newLine();
			network_logger.flush();
		} catch (IOException e) {
			e.printStackTrace();
		}
		try {
			FileWriter fw = new FileWriter(outpath + File.separatorChar + "ZoneLog-" + timestamp + ".csv", false);
			zone_logger = new BufferedWriter(fw);
			zone_logger.write(
					"tick,zoneID,numTaxiRequests,numBusRequests,vehStock,taxiGeneratedRequests,busGeneratedRequests,"
							+ "taxiMatchedRequests,busMatchedRequests,"
							+ "taxiDropoffRequests,busDropoffRequests,taxiDropoffWaitTicks,busDropoffWaitTicks,"
							+ "taxiLeftRequests,busLeftRequests,taxiLeftWaitTicks,busLeftWaitTicks,"
							+ "taxiParkingTime,taxiCruisingTime,futureDemand,futureSupply,"
							+ "generatedPrivateEVTrip,generatedPrivateGVTrip,arrivedPrivateEVTrip,arrivedPrivateGVTrip");
			zone_logger.newLine();
			zone_logger.flush();
		} catch (IOException e) {
			e.printStackTrace();
		}
		try {
			FileWriter fw = new FileWriter(outpath + File.separatorChar + "ChargerLog-" + timestamp + ".csv", false);
			charger_logger = new BufferedWriter(fw);
			charger_logger
					.write("tick,chargerID,vehID,vehType,chargerType,waitingTime,chargingTime,initialBatteryLevel");
			charger_logger.newLine();
			charger_logger.flush();
		} catch (IOException e) {
			e.printStackTrace();
		}
		try {
			FileWriter fw = new FileWriter(outpath + File.separatorChar + "RequestLog-" + timestamp + ".csv", false);
			request_logger = new BufferedWriter(fw);
			request_logger
					.write("tick,requestID,originZone,destZone,numPeople,generationTime,matchedTime,pickupTime,arriveTime,vehID,vehType,status");
			request_logger.newLine();
			request_logger.flush();
		} catch (IOException e) {
			e.printStackTrace();
		}
		try {
			FileWriter fw = new FileWriter(outpath + File.separatorChar + "UnfinishedTripLog-" + timestamp + ".csv", false);
			unfinished_trip_logger = new BufferedWriter(fw);
			unfinished_trip_logger.write("tick,vehicleID,vehicleClass,privateVID,routeID,tripType,status,"
					+ "originID,destID,originRoad,destRoad,currentRoad,currentLane,distanceToNextJunction,"
					+ "accumulatedDistance,distToTravel,departureTime,elapsedTime,currentSpeed,"
					+ "batteryLevel,tripEnergy,routeChoice,passOnBoard,matchedRequests,matchedPassengers,"
					+ "pickupRequests,pickupPassengers,dropoffRequests,dropoffPassengers");
			unfinished_trip_logger.newLine();
			unfinished_trip_logger.flush();
		} catch (IOException e) {
			e.printStackTrace();
		}
	}

	public void flush() {
		try {
			ev_logger.flush();
			bus_logger.flush();
			link_logger.flush();
			network_logger.flush();
			zone_logger.flush();
			charger_logger.flush();
			request_logger.flush();
			unfinished_trip_logger.flush();
		}
		catch (IOException e) {
			e.printStackTrace();
		}
	}

	public void close() {
		try {
			ev_logger.flush();
			bus_logger.flush();
			link_logger.flush();
			network_logger.flush();
			zone_logger.flush();
			charger_logger.flush();
			request_logger.flush();
			unfinished_trip_logger.flush();
			ev_logger.close();
			bus_logger.close();
			link_logger.close();
			network_logger.close();
			zone_logger.close();
			charger_logger.close();
			request_logger.close();
			unfinished_trip_logger.close();
		}
		catch (IOException e) {
			e.printStackTrace();
		}

	}

	// --- Passenger outcomes ---

	public enum RequestStatus {
		ARRIVED("arrived"), ONGOING("ongoing"), WAITING("waiting"), LEFT("left"), NOT_SERVABLE("not servable");

		final String label;
		RequestStatus(String label) { this.label = label; }
	}

	/** Write each terminal outcome once. Remaining live requests are recorded at shutdown. */
	public static void recordRequest(Request request, int vehicleId, int vehicleType, RequestStatus status) {
		AggregatedLogger logger = ContextCreator.agg_logger;
		if (logger == null || logger.request_logger == null) return;
		int arrival = status == RequestStatus.ARRIVED ? request.arriveTIme : -1;
		int pickup = status == RequestStatus.ARRIVED || request.pickupTime != 0 ? request.pickupTime : -1;
		try {
			logger.request_logger.write(ContextCreator.getCurrentTick() + "," + request.getID() + ","
					+ request.getOriginZone() + "," + request.getDestZone() + "," + request.getNumPeople()
					+ "," + request.generationTime + "," + request.matchedTime + "," + pickup + "," + arrival
					+ "," + vehicleId + "," + vehicleType + "," + status.label + "\r\n");
		} catch (IOException e) {
			ContextCreator.logger.error("Cannot log request " + request.getID(), e);
		}
	}

	private void recordWaiting(Iterable<Request> requests, int vehicleType) {
		for (Request r : requests) recordRequest(r, -1, vehicleType, RequestStatus.WAITING);
	}

	private void recordOngoing(Iterable<Request> requests, Vehicle vehicle) {
		for (Request r : requests) recordRequest(r, vehicle.getID(), vehicle.getVehicleClass(), RequestStatus.ONGOING);
	}

	private void recordUnfinishedRequests() {
		for (Zone zone : ContextCreator.getZoneContext().getAll()) {
			recordWaiting(zone.getTaxiRequestQueue(), Vehicle.ETAXI);
			recordWaiting(zone.getToAddTaxiRequestQueue(), Vehicle.ETAXI);
			for (var queue : zone.getSharableRequestForTaxi().values()) recordWaiting(queue, Vehicle.ETAXI);
			recordWaiting(zone.getBusRequestQueue(), Vehicle.EBUS);
			recordWaiting(zone.getToAddBusRequestQueue(), Vehicle.EBUS);
		}
		for (ElectricTaxi taxi : ContextCreator.getVehicleContext().getTaxis()) {
			recordOngoing(taxi.getToBoardRequests(), taxi);
			recordOngoing(taxi.getOnBoardRequests(), taxi);
		}
		for (ElectricBus bus : ContextCreator.getVehicleContext().getBuses()) {
			for (var queue : bus.getToBoardRequests()) recordOngoing(queue, bus);
			for (var queue : bus.getOnBoardRequests()) recordOngoing(queue, bus);
		}
	}

	// --- Unfinished trips at shutdown ---

	/**
	 * Record trips that are still in progress, queued, or otherwise active when the
	 * simulation terminates. Completed trip loggers are called from each vehicle's
	 * arrival logic, so shutdown needs this separate census to avoid silently losing
	 * censored trip observations.
	 */
	public void recordUnfinishedTrips() {
		if (unfinished_trip_logger == null || ContextCreator.getVehicleContext() == null) {
			return;
		}

		recordUnfinishedRequests();
		int tick = ContextCreator.getCurrentTick();
		List<Vehicle> vehicles = new ArrayList<Vehicle>();
		vehicles.addAll(ContextCreator.getVehicleContext().getTaxis());
		vehicles.addAll(ContextCreator.getVehicleContext().getBuses());
		vehicles.addAll(ContextCreator.getVehicleContext().getPrivateEVs());
		vehicles.addAll(ContextCreator.getVehicleContext().getPrivateGVs());
		vehicles.sort(Comparator.comparingInt(Vehicle::getVehicleClass).thenComparingInt(Vehicle::getID));

		int count = 0;
		for (Vehicle v : vehicles) {
			if (!hasUnfinishedTrip(v)) {
				continue;
			}
			try {
				unfinished_trip_logger.write(formatUnfinishedTrip(v, tick));
				unfinished_trip_logger.newLine();
				count++;
			} catch (IOException e) {
				e.printStackTrace();
			}
		}
		try {
			unfinished_trip_logger.flush();
			ContextCreator.logger.info("Recorded " + count + " unfinished trip(s) at shutdown.");
		} catch (IOException e) {
			e.printStackTrace();
		}
	}

	private boolean hasUnfinishedTrip(Vehicle v) {
		if (v == null) {
			return false;
		}
		if (v.isOnRoad()) {
			return true;
		}
		if (v instanceof ElectricBus && ((ElectricBus) v).getRouteID() >= 0) {
			return true;
		}
		int state = v.getState();
		return state != Vehicle.NONE_OF_THE_ABOVE && state != Vehicle.PARKING;
	}

	private String formatUnfinishedTrip(Vehicle v, int tick) {
		int privateVID = ContextCreator.getVehicleContext().getPrivateVID(v.getID());
		int routeID = v instanceof ElectricBus ? ((ElectricBus) v).getRouteID() : -1;
		int routeChoice = v instanceof ElectricTaxi ? ((ElectricTaxi) v).routeChoice : -1;
		int passNum = passengerCount(v);
		int matchedRequests = matchedRequests(v);
		int matchedPassengers = matchedPassengers(v);
		int pickupRequests = pickupRequests(v);
		int pickupPassengers = pickupPassengers(v);
		int dropoffRequests = dropoffRequests(v);
		int dropoffPassengers = dropoffPassengers(v);
		double batteryLevel = v instanceof ElectricVehicle ? ((ElectricVehicle) v).getBatteryLevel() : -1.0;
		double tripEnergy = v instanceof ElectricVehicle ? ((ElectricVehicle) v).getTripConsume() : -1.0;
		int depTime = v.getDepTime();
		int elapsedTime = Math.max(0, tick - depTime);
		Road currentRoad = v.getRoad();
		Lane currentLane = v.getLane();

		return tick + "," + v.getID() + "," + v.getVehicleClass() + "," + privateVID + "," + routeID + ","
				+ v.getState() + "," + unfinishedStatus(v, tick) + "," + v.getOriginID() + "," + v.getDestID()
				+ "," + safeOriginRoad(v) + "," + safeDestRoad(v) + ","
				+ (currentRoad == null ? -1 : currentRoad.getID()) + ","
				+ (currentLane == null ? -1 : currentLane.getID()) + ","
				+ v.getDistanceToNextJunction() + "," + v.getAccummulatedDistance() + ","
				+ v.getDistToTravel() + "," + depTime + "," + elapsedTime + "," + v.currentSpeed() + ","
				+ batteryLevel + "," + tripEnergy + "," + routeChoice + "," + passNum + ","
				+ matchedRequests + "," + matchedPassengers + "," + pickupRequests + "," + pickupPassengers + ","
				+ dropoffRequests + "," + dropoffPassengers;
	}

	private String unfinishedStatus(Vehicle v, int tick) {
		if (v.isOnRoad()) {
			return "ON_ROAD";
		}
		if (v instanceof ElectricVehicle && ((ElectricVehicle) v).isOnChargingRoute()) {
			return "CHARGING_OR_WAITING";
		}
		if (v.getDepTime() > tick) {
			return "PENDING_DEPARTURE";
		}
		return "OFF_ROAD_ACTIVE";
	}

	private int safeOriginRoad(Vehicle v) {
		try {
			return v.getOriginRoad();
		} catch (RuntimeException e) {
			return -1;
		}
	}

	private int safeDestRoad(Vehicle v) {
		try {
			return v.getDestRoad();
		} catch (RuntimeException e) {
			return -1;
		}
	}

	// --- Passenger counts by vehicle type ---

	private int passengerCount(Vehicle v) {
		if (v instanceof ElectricTaxi) {
			return ((ElectricTaxi) v).getPassNum();
		}
		if (v instanceof ElectricBus) {
			return ((ElectricBus) v).getPassNum();
		}
		return 0;
	}

	private int matchedRequests(Vehicle v) {
		if (v instanceof ElectricTaxi) {
			return ((ElectricTaxi) v).getMatchedRequests();
		}
		if (v instanceof ElectricBus) {
			return ((ElectricBus) v).getMatchedRequests();
		}
		return 0;
	}

	private int matchedPassengers(Vehicle v) {
		if (v instanceof ElectricTaxi) {
			return ((ElectricTaxi) v).getMatchedPassengers();
		}
		if (v instanceof ElectricBus) {
			return ((ElectricBus) v).getMatchedPassengers();
		}
		return 0;
	}

	private int pickupRequests(Vehicle v) {
		if (v instanceof ElectricTaxi) {
			return ((ElectricTaxi) v).getPickupRequests();
		}
		if (v instanceof ElectricBus) {
			return ((ElectricBus) v).getPickupRequests();
		}
		return 0;
	}

	private int pickupPassengers(Vehicle v) {
		if (v instanceof ElectricTaxi) {
			return ((ElectricTaxi) v).getPickupPassengers();
		}
		if (v instanceof ElectricBus) {
			return ((ElectricBus) v).getPickupPassengers();
		}
		return 0;
	}

	private int dropoffRequests(Vehicle v) {
		if (v instanceof ElectricTaxi) {
			return ((ElectricTaxi) v).getDropoffRequests();
		}
		if (v instanceof ElectricBus) {
			return ((ElectricBus) v).getDropoffRequests();
		}
		return 0;
	}

	private int dropoffPassengers(Vehicle v) {
		if (v instanceof ElectricTaxi) {
			return ((ElectricTaxi) v).getDropoffPassengers();
		}
		if (v instanceof ElectricBus) {
			return ((ElectricBus) v).getDropoffPassengers();
		}
		return 0;
	}
}
