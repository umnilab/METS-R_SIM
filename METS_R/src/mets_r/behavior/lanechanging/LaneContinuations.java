package mets_r.behavior.lanechanging;

import java.util.List;

import mets_r.GlobalVariables;
import mets_r.facility.Lane;
import mets_r.facility.LaneAccessControl;
import mets_r.facility.Road;
import mets_r.mobility.Vehicle;

/**
 * Distance downstream that each lane can traverse on the planned route without
 * another lane change. Only topology and permissions are cached. Occupancy and
 * distance to the junction are evaluated on the deciding road each tick.
 */
final class LaneContinuations {
	private final Road road;
	private final List<Road> path;
	private final int pathSize;
	private final long accessEpoch = LaneAccessControl.getEpoch();
	private final long geometryEpoch = Lane.getArcGeometryEpoch();
	private final long connectivityEpoch = Lane.getConnectivityEpoch();
	private final double horizon = GlobalVariables.LC2013_STRATEGIC_LOOKAHEAD;
	private final double[] continuation;

	static LaneContinuations forVehicle(Vehicle ego) {
		LaneContinuations plan = ego.laneChange.route;
		List<Road> path = ego.getRoadPath();
		if (plan == null || plan.road != ego.getRoad() || plan.path != path
				|| (path != null && plan.pathSize != path.size())
				|| plan.accessEpoch != LaneAccessControl.getEpoch()
				|| plan.geometryEpoch != Lane.getArcGeometryEpoch()
				|| plan.connectivityEpoch != Lane.getConnectivityEpoch()
				|| plan.horizon != GlobalVariables.LC2013_STRATEGIC_LOOKAHEAD) {
			plan = new LaneContinuations(ego, path);
			ego.laneChange.route = plan;
		}
		return plan;
	}

	private LaneContinuations(Vehicle ego, List<Road> path) {
		road = ego.getRoad();
		this.path = path;
		pathSize = path == null ? 0 : path.size();
		double[] distances = new double[road.getNumberOfLanes()];
		if (pathSize >= 2 && path.get(0) == road && path.get(1) == ego.getNextRoad()
				&& ego.getNextRoad() != null) {
			int last = 1;
			double length = path.get(1).getLength();
			while (last + 1 < pathSize && length < horizon && path.get(last + 1) != null) {
				length += path.get(++last).getLength();
			}
			// Work backwards once, including all legal branches of a split.
			distances = new double[path.get(last).getNumberOfLanes()];
			for (int k = last; k > 0; k--) {
				Road from = path.get(k - 1);
				Road to = path.get(k);
				double[] upstream = new double[from.getNumberOfLanes()];
				for (int i = 0; i < upstream.length; i++) {
					Lane lane = from.getLane(i);
					for (int j = 0; j < distances.length; j++) {
						Lane exit = to.getLane(j);
						if (lane.getDownStreamLanes().contains(exit.getID())
								&& exit.isAccessAllowed(ego.getAccessCategory())) {
							upstream[i] = Math.max(upstream[i], to.getLength() + distances[j]);
						}
					}
				}
				distances = upstream;
			}
		}
		continuation = distances;
	}

	double beyond(Lane lane) {
		int index = road.getLaneIndex(lane);
		return index >= 0 && index < continuation.length ? continuation[index] : 0;
	}

	/** Prefer the nearest lane among those with the longest legal continuation. */
	Lane best(Vehicle ego) {
		int here = road.getLaneIndex(ego.getLane());
		int best = here;
		for (int i = 0; i < continuation.length; i++) {
			if (!road.getLane(i).isAccessAllowed(ego.getAccessCategory())) continue;
			if (continuation[i] > continuation[best] || (continuation[i] == continuation[best]
					&& Math.abs(i - here) < Math.abs(best - here))) best = i;
		}
		return road.getLane(best);
	}
}
