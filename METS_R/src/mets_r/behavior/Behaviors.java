package mets_r.behavior;

import mets_r.GlobalVariables;
import mets_r.behavior.carfollowing.HermanCarFollowing;
import mets_r.behavior.carfollowing.IdmCarFollowing;
import mets_r.behavior.carfollowing.KraussCarFollowing;
import mets_r.behavior.carfollowing.Wiedemann74CarFollowing;
import mets_r.behavior.carfollowing.Wiedemann99CarFollowing;

/** The behaviors in use, chosen once from Data.properties. */
public final class Behaviors {
	private Behaviors() {
	}

	public static CarFollowingBehavior carFollowing = carFollowing(GlobalVariables.CAR_FOLLOWING_MODEL);

	public static CarFollowingBehavior carFollowing(String name) {
		return switch (name) {
			case "KRAUSS" -> new KraussCarFollowing();
			case "IDM" -> new IdmCarFollowing();
			case "WIEDEMANN74", "WIEDEMANN_74", "W74" -> new Wiedemann74CarFollowing();
			case "WIEDEMANN99", "WIEDEMANN_99", "W99" -> new Wiedemann99CarFollowing();
			default -> new HermanCarFollowing(); // same fallback as before
		};
	}
}
