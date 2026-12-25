package mets_r.behavior;

import mets_r.GlobalVariables;
import mets_r.behavior.carfollowing.HermanCarFollowing;
import mets_r.behavior.carfollowing.IdmCarFollowing;
import mets_r.behavior.carfollowing.KraussCarFollowing;
import mets_r.behavior.carfollowing.Wiedemann74CarFollowing;
import mets_r.behavior.carfollowing.Wiedemann99CarFollowing;
import mets_r.behavior.lanechanging.AhmedLaneChanging;
import mets_r.behavior.lanechanging.Lc2013LaneChanging;
import mets_r.behavior.routechoice.LogitPathChoice;
import mets_r.behavior.routechoice.ShortestPathChoice;

/** The behaviors in use, chosen once from Data.properties. */
public final class Behaviors {
	private Behaviors() {
	}

	public static CarFollowingBehavior carFollowing = carFollowing(GlobalVariables.CAR_FOLLOWING_MODEL);
	public static LaneChangingBehavior laneChanging = laneChanging(GlobalVariables.LANE_CHANGING_MODEL);
	public static RouteChoiceBehavior routeChoice = GlobalVariables.K_SHORTEST_PATH
			? new LogitPathChoice() : new ShortestPathChoice();

	public static CarFollowingBehavior carFollowing(String name) {
		return switch (name) {
			case "KRAUSS" -> new KraussCarFollowing();
			case "IDM" -> new IdmCarFollowing();
			case "WIEDEMANN74", "WIEDEMANN_74", "W74" -> new Wiedemann74CarFollowing();
			case "WIEDEMANN99", "WIEDEMANN_99", "W99" -> new Wiedemann99CarFollowing();
			default -> new HermanCarFollowing(); // same fallback as before
		};
	}

	public static LaneChangingBehavior laneChanging(String name) {
		return "LC2013".equals(name) ? new Lc2013LaneChanging() : new AhmedLaneChanging();
	}
}
