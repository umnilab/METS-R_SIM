package mets_r.communication;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonElement;
import com.google.gson.annotations.SerializedName;

import mets_r.GlobalVariables;
import mets_r.facility.ChargingStation;
import mets_r.mobility.ElectricVehicle;

public class MessageClass{
	static class PositionOptions {
		@SerializedName("pos_ref")
		String posRef;
	}

	/** Optional creation-only parameters, shared by private EV and fleet requests. */
	static class VehicleCreationParameters extends PositionOptions {
		Double vehicleLength; // m
		Double vehicleMass; // unladen kg
		Double batteryCapacity; // kWh
		Double initialSoc; // fraction [0, 1]
		Double metersPerKwh; // charging-planning range, m/kWh
		ElectricVehicle.EnergyParameters energyParameters;

		String validationError() {
			if (!positive(vehicleLength)) return "vehicleLength must be finite and positive (meters)";
			if (!positive(vehicleMass)) return "vehicleMass must be finite and positive (unladen kg)";
			if (!positive(batteryCapacity)) return "batteryCapacity must be finite and positive (kWh)";
			if (!positive(metersPerKwh)) return "metersPerKwh must be finite and positive (m/kWh)";
			if (initialSoc != null && (!Double.isFinite(initialSoc) || initialSoc < 0 || initialSoc > 1)) {
				return "initialSoc must be a finite fraction between 0 and 1";
			}
			return energyParameters == null ? null : energyParameters.validationError();
		}

		private static boolean positive(Double value) {
			return value == null || Double.isFinite(value) && value > 0;
		}

		double resolvedLength() {
			return vehicleLength == null ? GlobalVariables.DEFAULT_VEHICLE_LENGTH : vehicleLength;
		}

		void applyTo(ElectricVehicle vehicle) {
			String error = validationError();
			if (error != null) throw new IllegalArgumentException(error);
			if (vehicleMass != null) vehicle.setMass_(vehicleMass);
			vehicle.configureInitialBattery(batteryCapacity, initialSoc);
			if (metersPerKwh != null) vehicle.setMetersPerKwh(metersPerKwh);
			vehicle.setEnergyParameters(energyParameters);
		}
	}

	class VehIDVehType extends PositionOptions {
	int vehicleId;
	boolean isPrivate;

	}

	class VehIDVehTypeAttack {
	int vehicleId;
	boolean isPrivate;
	boolean attackEnabled;

	}

	class VehIDVehTypeTran extends PositionOptions {
	int vehicleId;
	boolean isPrivate;
	boolean transformCoordinates;

	}

	class VehIDVehTypeSensorType {
	int vehicleId;
	boolean isPrivate;
	int sensorType;

	}

	class VehIDVehTypeAcc {
	int vehicleId;
	boolean isPrivate;
	double acceleration;

	}

	class CoSimTeleportRequest extends PositionOptions {
	String segmentResolution;
	Integer vehicleId;
	Boolean isPrivate;
	Boolean transformCoordinates;
	Double bearing;
	Double x;
	Double y;
	Double z;
	Double speed;
	String segmentId;
	Integer connectorPathId;
	Integer laneIndex;
	}

	class InitializeCoSimVehRequest extends VehicleCreationParameters {
		int vehicleId;
		Boolean isPrivate;
		boolean transformCoordinates;
		Double x;
		Double y;
		Double z;
		Double bearing;
		Double speed;
		String segmentId;
		Integer connectorPathId;
		String destinationRoadId;
	}

	class DigitalTwinTeleportRequest extends PositionOptions {
	Double bearing;
	Integer vehicleId;
	Boolean isPrivate;
	String positionType;
	String segmentId;
	Integer laneIndex;
	Integer connectorPathId;
	Double distanceToSegmentEnd;
	Double x;
	Double y;
	Double z;
	Boolean transformCoordinates;
	}

    class VehIDOrigDest extends VehicleCreationParameters {
	int vehicleId;
	int originZoneId;
	int destinationZoneId;

    }

    class VehIDOrigRoadDestRoad extends VehicleCreationParameters {
	int vehicleId;
	String originRoadId;
	String destinationRoadId;

    }

    // For dispatchTaxi / dispTaxiBwRoads: pair an available taxi with an
    // already-pending request (added via addTaxiRequests or addTaxiReqBwRoads).
    class VehIDReqID extends PositionOptions {
	int vehicleId;
	int requestId;
		Integer originZoneId;

    }

    // For assignRequestToBus: pair a bus with an already-pending bus request.
    class BusIDReqID{
        Integer busId;
        Integer requestId;

        public int getBusID() {
            if (this.busId != null) return this.busId;
            return -1;
        }
    }

    // For repositionTaxi and goParking: send an idle taxi to a target zone/road.
    class VehIDZoneRoad{
        int vehicleId;
        Integer zoneId;
        String roadId;

    }

    /** Taxi request payload for {@code addTaxiRequests}. */
    class OriginDestNumMaxW{
        int originZoneId;
        int destinationZoneId;
        int passengerCount;
        int maxWaitTicks;

    }


    class OrigRoadDestRoadNumMaxW{
	String originRoadId;
	String destinationRoadId;
	int passengerCount;
	int maxWaitTicks;

    }

	static class RouteAccessParameters {
		String accessCategory;
		int resolvedAccessCategory() {
			if (accessCategory == null) return mets_r.facility.LaneAccessControl.PRIVATE_GV;
			int category = mets_r.facility.LaneAccessControl.maskForNames(java.util.Collections.singletonList(accessCategory));
			if (Integer.bitCount(category) != 1) throw new IllegalArgumentException("Specify one accessCategory");
			return category;
		}
	}

    class OrigRoadDestRoad extends RouteAccessParameters {
        String originRoadId;
        String destinationRoadId;
		// Optional vehicle context adds entry wait and a partial origin segment.
		Integer vehicleId;
		boolean isPrivate = false;

    }

    class OrigRoadDestRoadK extends RouteAccessParameters {
        String originRoadId;
        String destinationRoadId;
        int routeCount;

    }

    class OriginCoordDestCoordTransform extends RouteAccessParameters {
        double originX;
        double originY;
        double originZ = 0.0;
        double destinationX;
        double destinationY;
        double destinationZ = 0.0;
        boolean transformCoordinates;

    }

    class OriginCoordDestCoordTransformK extends RouteAccessParameters {
        double originX;
        double originY;
        double originZ = 0.0;
        double destinationX;
        double destinationY;
        double destinationZ = 0.0;
        boolean transformCoordinates;
        int routeCount;

    }

    class VehIDVehTypeRoute{
	int vehicleId;
	boolean isPrivate;
	List<String> routeRoadIds;

    }

    class RoadIDWeight{
	String roadId;
		double routingWeight;

    }

    class RoadIDTargetSpeed{
	String roadId;
	Double targetSpeed;

    }

    class RoadParkingCapacity{
	String roadId;
	Integer parkingCapacity;

    }

    class RoadIDLaneIndexTransform{
		String segmentId;
        int laneIndex;
        boolean transformCoordinates;

    }

    class RouteNameZonesRoadsPath{
	String routeName;
	ArrayList<Integer> stopZoneIds;
	ArrayList<String> stopRoadIds;
	ArrayList<List<String>> pathRoadIds;

    }

    class RouteNameZonesRoads{
	String routeName;
	ArrayList<Integer> stopZoneIds;
	ArrayList<String> stopRoadIds;

    }

    class BusIDRouteNameZoneRoadStopIndex{
	int busId;
	String routeName;
	int stopZoneId;
	String stopRoadId;
	int stopIndex;

    }

    class BusIDRouteNameStopIndex{
	int busId;
	String routeName;
	int stopIndex;

    }

    class RouteNameDepartTime{
	String routeName;
	ArrayList<Integer> departureTicks;

    }

    class ChargerIDChargerTypeWeight{
	int chargingStationId;
	int chargerLevel;
		double price;

    }

    // Message class for querying signal by road connection (upstream road -> downstream road)
    class UpStreamRoadDownStreamRoad {
        String upstreamRoadId;
        String downstreamRoadId;

    }

    // Message class for updating signal phase
    // signalId: the ID of the signal
    // targetPhase: 0 (Green), 1 (Yellow), 2 (Red)
    // phaseTime: time offset in seconds from the start of the phase (optional, default 0)
    class SignalIDPhase {
        int signalId;
        int phase;
        int phaseOffsetSeconds;

    }

    // Message class for updating signal phase timing
    // signalId: the ID of the signal
    // greenTime, yellowTime, redTime: duration in seconds for each phase
    class SignalIDPhaseTiming {
        int signalId;
        int greenSeconds;
        int yellowSeconds;
        int redSeconds;

    }

    // Message class for setting a complete phase plan (phase timing + starting state)
    // signalId: the ID of the signal
    // greenTime, yellowTime, redTime: duration in seconds for each phase
    // startPhase: the phase to start from (0=Green, 1=Yellow, 2=Red)
    // phaseOffset: time offset in seconds from the start of the startPhase (optional, defaults to 0)
    class SignalPhasePlan {
        int signalId;
        int greenSeconds;
        int yellowSeconds;
        int redSeconds;
        int startPhase;
        int phaseOffsetSeconds;

    }

    // Message class for setting phase plan with tick-level precision
    // signalId: the ID of the signal
    // greenTicks, yellowTicks, redTicks: duration in simulation ticks for each phase
    // startPhase: the phase to start from (0=Green, 1=Yellow, 2=Red)
    // tickOffset: tick offset from the start of the startPhase (optional, defaults to 0)
    class SignalPhasePlanTicks {
        int signalId;
        int greenTicks;
        int yellowTicks;
        int redTicks;
        int startPhase;
        int phaseOffsetTicks;

    }

    class ZoneParams {
	double x;
	double y;
	double z = 0.0;
	boolean transformCoordinates;
	int capacity;
	int zoneType;

    }

    class ChargingStationParams {
	double x;
	double y;
	double z = 0.0;
	boolean transformCoordinates;
	int level2ChargerCount;
	int level3ChargerCount;
	int busChargerCount;
	double level2Price;
	double level3Price;

    }

    class RoadParams {
        String roadId;
        ArrayList<ArrayList<Double>> centerline;
        boolean transformCoordinates;
        ArrayList<String> upstreamRoadIds;
        ArrayList<String> downstreamRoadIds;
        Integer roadType;
        String controlMode;
        String upstreamControlMode;
        String downstreamControlMode;
        Integer laneCount;
        Double laneWidth;
        Integer parkingCapacity;

    }

    class AddTaxiToZone extends VehicleCreationParameters {
	int zoneId;
	int vehicleCount;

    }

    class RouteNameNum extends VehicleCreationParameters {
	String routeName;
	int vehicleCount;
	String serviceType;
	@Override
	String validationError() {
		String error = super.validationError();
		if (error != null) return error;
		if (serviceType != null && !serviceType.equals("FIXED_ROUTE") && !serviceType.equals("MICROTRANSIT"))
			return "serviceType must be FIXED_ROUTE or MICROTRANSIT";
		return null;
	}

    }

	static class VehIDVehTypeChargerTypeCSID {
		int vehicleId;
		boolean isPrivate;
		int chargingStationId;
		Integer chargerLevel; // Legacy preference, used only when chargerType is omitted.
		JsonElement chargerType; // Parse per vehicle so a malformed type cannot reject the whole batch.

		int parseChargerType() {
			if (chargerType.isJsonPrimitive() && chargerType.getAsJsonPrimitive().isNumber()) {
				try {
					return chargerType.getAsBigDecimal().intValueExact();
				} catch (ArithmeticException | NumberFormatException invalid) {
					// A fractional or out-of-range number is not a charger type.
				}
			}
			return ChargingStation.NONE_OF_THE_ABOVE;
		}
	}

}
