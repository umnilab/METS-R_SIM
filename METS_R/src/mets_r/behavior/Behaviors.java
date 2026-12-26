package mets_r.behavior;

import mets_r.GlobalVariables;
import mets_r.behavior.carfollowing.HermanCarFollowing;
import mets_r.behavior.carfollowing.IdmCarFollowing;
import mets_r.behavior.carfollowing.KraussCarFollowing;
import mets_r.behavior.carfollowing.Wiedemann74CarFollowing;
import mets_r.behavior.carfollowing.Wiedemann99CarFollowing;
import mets_r.behavior.charging.FleetCharging;
import mets_r.behavior.charging.PrivateCharging;
import mets_r.behavior.charging.TaperedCharging;
import mets_r.behavior.lanechanging.AhmedLaneChanging;
import mets_r.behavior.lanechanging.Lc2013LaneChanging;
import mets_r.behavior.passenger.LogitPassenger;
import mets_r.behavior.routechoice.LogitPathChoice;
import mets_r.behavior.routechoice.ShortestPathChoice;
import mets_r.behavior.taxi.ZoneBasedTaxi;
import mets_r.facility.ChargingStation;

/** The behaviors in use, chosen once from Data.properties. */
public final class Behaviors {
	private Behaviors() {
	}

	public static CarFollowingBehavior carFollowing = carFollowing(GlobalVariables.CAR_FOLLOWING_MODEL);
	public static LaneChangingBehavior laneChanging = laneChanging(GlobalVariables.LANE_CHANGING_MODEL);
	public static RouteChoiceBehavior routeChoice = GlobalVariables.K_SHORTEST_PATH
			? new LogitPathChoice() : new ShortestPathChoice();
	public static PassengerBehavior passenger = new LogitPassenger();
	public static TaxiBehavior taxi = new ZoneBasedTaxi();
	public static ChargingVehicleBehavior privateCharging = new PrivateCharging();
	public static ChargingVehicleBehavior taxiCharging = new FleetCharging(ChargingStation.L3);
	public static ChargingVehicleBehavior busCharging = new FleetCharging(ChargingStation.BUS);
	public static ChargingStationBehavior chargingStation = new TaperedCharging();

	public static CarFollowingBehavior carFollowing(String name) {
		return switch (name) {
			case "HERMAN" -> new HermanCarFollowing();
			case "KRAUSS" -> new KraussCarFollowing();
			case "IDM" -> new IdmCarFollowing();
			case "WIEDEMANN74", "WIEDEMANN_74", "W74" -> new Wiedemann74CarFollowing();
			case "WIEDEMANN99", "WIEDEMANN_99", "W99" -> new Wiedemann99CarFollowing();
			default -> throw new IllegalArgumentException("Unknown CAR_FOLLOWING_MODEL '" + name
					+ "'. Use HERMAN, KRAUSS, IDM, WIEDEMANN74 or WIEDEMANN99.");
		};
	}

	public static LaneChangingBehavior laneChanging(String name) {
		return switch (name) {
			case "AHMED" -> new AhmedLaneChanging();
			case "LC2013" -> new Lc2013LaneChanging();
			default -> throw new IllegalArgumentException("Unknown LANE_CHANGING_MODEL '" + name
					+ "'. Use AHMED or LC2013.");
		};
	}
}
