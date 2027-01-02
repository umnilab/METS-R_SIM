package mets_r.routing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.locationtech.jts.geom.Coordinate;

import mets_r.ContextCreator;
import mets_r.facility.*;

/** Resolves trip endpoints and coordinates access to the active routing graph. */
public class RouteContext {
	// --- Shared routing state ---

	private static final Set<Integer> roadAdjacencyFallbackOrigins =
			Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());

	// --- Public fields ---

	public static volatile VehicleRouting vbr;

	// --- Graph construction and updates ---

	/** Publish the routing graph and connector weights together under the graph write lock. */
	public static void createRoute() {
		updateTopology(() -> {
			VehicleRouting rebuilt = new VehicleRouting(ContextCreator.getRoadNetwork());
			for (ConnectorRoad connector : ContextCreator.getRoadContext().getAllConnectors()) {
				rebuilt.setConnectorWeight(connector);
			}
			vbr = rebuilt;
		});
	}

	/** Keep live graph edits and their road/turn indexes under the same write lock. */
	public static void updateTopology(Runnable change) {
		VehicleRouting.updateTopology(() -> {
			roadAdjacencyFallbackOrigins.clear();
			change.run();
		});
	}

	public static void setEdgeWeight(Node node1, Node node2, double weight) {
		VehicleRouting routing = vbr;
		if (routing != null) routing.setEdgeWeight(node1, node2, weight);
	}

	public static boolean setRoadNetworkEdgeWeight(RoadEdge<Node> edge, double weight) {
		return VehicleRouting.setSharedEdgeWeight(edge, weight);
	}

	public static int setRoadNetworkEdgeWeights(
			Map<RoadEdge<Node>, Double> updates) {
		return VehicleRouting.setSharedEdgeWeights(updates);
	}

	/** Reachability changes with road connections and lane permissions, not travel times. */
	public static long getConnectivityVersion() {
		return VehicleRouting.getTopologyVersion() + LaneAccessControl.getEpoch();
	}

	/** Monotonically increasing version of routing topology / edge weights. */
	public static long getRoutingGraphVersion() {
		return VehicleRouting.getSharedGraphVersion() + LaneAccessControl.getEpoch();
	}

	// --- Shortest routes by road or coordinate ---

	public static List<Road> shortestPathRoute(Road originRoad, Road destRoad, Random rand){
		return shortestPathRoute(originRoad, destRoad, rand, LaneAccessControl.PRIVATE_GV);
	}

	/** Attach an authoritative external observation; future native admissions still enforce access. */
	public static List<Road> shortestPathRouteIgnoringAccess(Road originRoad, Road destRoad, Random rand) {
		return shortestPathRoute(originRoad, destRoad, rand, 0);
	}

	public static List<Road> shortestPathRoute(Road originRoad, Road destRoad, Random rand, int category){
		return shortestPathRoute(originRoad, destRoad, rand, category, false);
	}

	public static List<Road> shortestPathRoute(Road originRoad, Road destRoad, Random rand,
			int category, boolean allowRestrictedOriginExit){
		if (originRoad == null || destRoad == null) {
			ContextCreator.logger.warn("shortestPathRoute skipped because origin or destination road is null: origin="
					+ Road.label(originRoad) + ", destination=" + Road.label(destRoad));
			return null;
		}
		if (destRoad instanceof ConnectorRoad) {
			ContextCreator.logger.debug("shortestPathRoute skipped because a connector cannot be a destination: "
					+ Road.label(destRoad));
			return null;
		}
		if (originRoad instanceof ConnectorRoad) {
			ConnectorRoad connector = (ConnectorRoad) originRoad;
			Road targetRoad = connector.getTargetRoad();
			List<Road> suffix;
			if (targetRoad.getID() == destRoad.getID()) {
				suffix = new ArrayList<Road>();
				suffix.add(targetRoad);
			} else {
				suffix = shortestPathRoute(targetRoad, destRoad, rand, category, allowRestrictedOriginExit);
			}
			if (suffix == null || suffix.isEmpty()) return null;
			ArrayList<Road> connectorPath = new ArrayList<Road>(suffix.size() + 1);
			connectorPath.add(connector);
			connectorPath.addAll(suffix);
			return connectorPath;
		}
		if (vbr == null) {
			ContextCreator.logger.warn("shortestPathRoute skipped because the routing engine is not initialized.");
			return null;
		}
		if (originRoad.getID() == destRoad.getID()) {
			List<Road> sameRoadPath = new ArrayList<Road>();
			sameRoadPath.add(originRoad);
			return sameRoadPath;
		}
		if (!originRoad.canBeOrigin() || !destRoad.canBeDest()) {
			ContextCreator.logger.debug("shortestPathRoute skipped for non-routable endpoint: origin="
					+ Road.label(originRoad) + " originAllowed=" + originRoad.canBeOrigin()
					+ ", destination=" + Road.label(destRoad) + " destAllowed=" + destRoad.canBeDest());
			return null;
		}
		Node originDownStreamNode = originRoad.getDownStreamNode();
		Node destUpStreamNode = destRoad.getUpStreamNode();
		if (originDownStreamNode == null || destUpStreamNode == null) {
			ContextCreator.logger.warn("shortestPathRoute skipped because origin or destination node is null: origin="
					+ Road.label(originRoad) + ", destination=" + Road.label(destRoad));
			return null;
		}
		if (roadAdjacencyFallbackOrigins.contains(originRoad.getID())) {
			List<Road> fallback = roadAdjacencyShortestPath(originRoad, destRoad, category, allowRestrictedOriginExit);
			if (fallback != null) return fallback;
			roadAdjacencyFallbackOrigins.remove(originRoad.getID());
		}

		VehicleRouting routing = vbr;
		List<Road> graphRoute = computeGraphRouteQuietly(routing, originRoad, destRoad,
				originDownStreamNode, destUpStreamNode, rand, category, allowRestrictedOriginExit);
		if (graphRoute != null) return graphRoute;

		// Road.downStreamRoads is the movement authority used by vehicle physics.
		// A concurrent topology update may have published a fresh routing object.
		// Otherwise retrying the same shared graph would repeat the failed search.
		VehicleRouting current = vbr;
		if (current != routing) {
			graphRoute = computeGraphRouteQuietly(current, originRoad, destRoad,
					originDownStreamNode, destUpStreamNode, rand, category, allowRestrictedOriginExit);
			if (graphRoute != null) return graphRoute;
		}
		List<Road> fallback = roadAdjacencyShortestPath(originRoad, destRoad, category, allowRestrictedOriginExit);
		if (fallback != null) {
			if (roadAdjacencyFallbackOrigins.add(originRoad.getID())) {
				ContextCreator.logger.warn("Routing graph remains inconsistent at origin "
						+ Road.label(originRoad) + "; using road-adjacency routing for that origin.");
			}
			return fallback;
		}

		ContextCreator.logger.warn("No routing path between " + Road.label(originRoad) + ", "
				+ Road.label(destRoad) + " originAllowed=" + originRoad.canBeOrigin()
				+ " destAllowed=" + destRoad.canBeDest());
		return null;
	}

	public static List<Road> shortestPathRoute(Coordinate origin, Coordinate destination, Random rand) {
		return shortestPathRoute(origin, destination, rand, LaneAccessControl.PRIVATE_GV);
	}

	public static List<Road> shortestPathRoute(Coordinate origin, Coordinate destination, Random rand, int category) {
		return shortestPathRoute(origin, destination, rand, category, false);
	}

	public static List<Road> shortestPathRoute(Coordinate origin, Coordinate destination, Random rand,
			int category, boolean allowRestrictedOriginExit) {
		if (origin == null || destination == null) {
			ContextCreator.logger.warn("shortestPathRoute skipped because origin or destination coordinate is null.");
			return null;
		}
		Road originRoad = ContextCreator.getCityContext().findRoadAtCoordinates(origin, false);
		Road destRoad = ContextCreator.getCityContext().findRoadAtCoordinates(destination, true);
		return shortestPathRoute(originRoad, destRoad, rand, category, allowRestrictedOriginExit);
	}

	// --- Alternative routes ---

	public static List<List<Road>> kShortestPathRoute(int K, Road originRoad, Road destRoad) {
		return kShortestPathRoute(K, originRoad, destRoad, LaneAccessControl.PRIVATE_GV);
	}

	public static List<List<Road>> kShortestPathRoute(int K, Road originRoad, Road destRoad, int category) {
		return kShortestPathRoute(K, originRoad, destRoad, category, false);
	}

	public static List<List<Road>> kShortestPathRoute(int K, Road originRoad, Road destRoad,
			int category, boolean allowRestrictedOriginExit) {
		if (originRoad == null || destRoad == null || vbr == null) return null;
		if (destRoad instanceof ConnectorRoad) return null;
		if (!originRoad.canBeOrigin() || !destRoad.canBeDest()) return null;
		if (originRoad instanceof ConnectorRoad) {
			ConnectorRoad connector = (ConnectorRoad) originRoad;
			Road targetRoad = connector.getTargetRoad();
			List<List<Road>> suffixes;
			if (targetRoad.getID() == destRoad.getID()) {
				ArrayList<Road> suffix = new ArrayList<Road>();
				suffix.add(targetRoad);
				suffixes = new ArrayList<List<Road>>();
				suffixes.add(suffix);
			} else {
				suffixes = kShortestPathRoute(K, targetRoad, destRoad, category, allowRestrictedOriginExit);
			}
			if (suffixes == null || suffixes.isEmpty()) return suffixes;
			ArrayList<List<Road>> connectorPaths = new ArrayList<List<Road>>(suffixes.size());
			for (List<Road> suffix : suffixes) {
				ArrayList<Road> connectorPath = new ArrayList<Road>(suffix.size() + 1);
				connectorPath.add(connector);
				connectorPath.addAll(suffix);
				connectorPaths.add(connectorPath);
			}
			return connectorPaths;
		}
		Node originDownStreamNode = originRoad.getDownStreamNode();
		Node destUpStreamNode = destRoad.getUpStreamNode();
		if (originDownStreamNode == null || destUpStreamNode == null) return null;
		return vbr.computeKRoute(K, originRoad, destRoad, originDownStreamNode, destUpStreamNode, category, allowRestrictedOriginExit);
	}

	public static List<List<Road>> kShortestPathRoute(int K, Coordinate origin, Coordinate destination) {
		return kShortestPathRoute(K, origin, destination, LaneAccessControl.PRIVATE_GV);
	}

	public static List<List<Road>> kShortestPathRoute(int K, Coordinate origin, Coordinate destination, int category) {
		return kShortestPathRoute(K, origin, destination, category, false);
	}

	public static List<List<Road>> kShortestPathRoute(int K, Coordinate origin, Coordinate destination,
			int category, boolean allowRestrictedOriginExit) {
		Road originRoad = ContextCreator.getCityContext().findRoadAtCoordinates(origin, false);
		Road destRoad = ContextCreator.getCityContext().findRoadAtCoordinates(destination, true);
		if (originRoad == null || destRoad == null) return null;
		return kShortestPathRoute(K, originRoad, destRoad, category, allowRestrictedOriginExit);
	}

	// --- Access checks for a movement or route ---

	public static boolean isTransitionAccessible(Road source, Road target, int category, boolean leavingOrigin) {
		return category == 0 || !LaneAccessControl.hasRestrictions()
				|| (VehicleRouting.movementAccessMask(source, target, leavingOrigin) & category) != 0;
	}

	/** Current-state access validation; the first segment is already occupied or separately queued for entry. */
	public static boolean isRouteAccessible(List<Road> route, int category) {
		return isRouteAccessible(route, category, false);
	}

	/** Full closure waits at departure; partial closure must use an allowed source lane. */
	static boolean permitsRestrictedOriginExit(Road origin, int category, boolean requested) {
		return requested || (VehicleRouting.roadAccessMask(origin) & category) == 0;
	}

	public static boolean isRouteAccessible(List<Road> route, int category, boolean allowRestrictedOriginExit) {
		if (route == null || route.isEmpty()) return false;
		if (category == 0 || !LaneAccessControl.hasRestrictions()) return true;
		Road previous = null;
		boolean leavingOrigin = false;
		for (Road road : route) {
			if (road == null) return false;
			if (road instanceof ConnectorRoad) {
				// The first connector is a committed movement and may finish after closure.
				if (previous != null) {
					Road target = ((ConnectorRoad) road).getTargetRoad();
					if (!isTransitionAccessible(previous, target, category, leavingOrigin)) return false;
				}
				continue;
			}
			if (previous != null) {
				if (!isTransitionAccessible(previous, road, category, leavingOrigin)) return false;
				leavingOrigin = false;
			}
			else leavingOrigin = permitsRestrictedOriginExit(road, category, allowRestrictedOriginExit);
			previous = road;
		}
		return true;
	}

	// --- Graph search and road adjacency fallback ---

	private static List<Road> computeGraphRouteQuietly(VehicleRouting routing,
			Road originRoad, Road destRoad, Node originNode, Node destNode, Random rand, int category,
			boolean allowRestrictedOriginExit) {
		if (routing == null) return null;
		try {
			return routing.computeRoute(originRoad, destRoad, originNode, destNode, rand, category, allowRestrictedOriginExit);
		} catch (Exception ex) {
			return null;
		}
	}

	private static List<Road> roadAdjacencyShortestPath(Road originRoad, Road destRoad, int category,
			boolean allowRestrictedOriginExit) {
		return VehicleRouting.withSharedGraphReadLock(
				() -> roadAdjacencyShortestPathLocked(originRoad, destRoad, category, allowRestrictedOriginExit));
	}

	private static List<Road> roadAdjacencyShortestPathLocked(Road originRoad, Road destRoad, int category,
			boolean allowRestrictedOriginExit) {
		RoadContext roadContext = ContextCreator.getRoadContext();
		if (roadContext == null) return null;
		PriorityQueue<RoadCost> frontier = new PriorityQueue<RoadCost>(
				Comparator.comparingDouble((RoadCost state) -> state.cost)
						.thenComparingInt(state -> state.road.getID()));
		Map<Integer, Double> bestCost = new HashMap<Integer, Double>();
		Map<Integer, Integer> predecessor = new HashMap<Integer, Integer>();
		Set<Integer> settled = new HashSet<Integer>();
		bestCost.put(originRoad.getID(), 0.0);
		frontier.add(new RoadCost(originRoad, 0.0));

		while (!frontier.isEmpty()) {
			RoadCost state = frontier.poll();
			Road current = state.road;
			if (!settled.add(current.getID())) continue;
			if (current.getID() == destRoad.getID()) break;
			for (Integer downstreamID : current.getDownStreamRoads()) {
				if (downstreamID == null) continue;
				Road downstream = roadContext.get(downstreamID);
				if (downstream == null || downstream instanceof ConnectorRoad) continue;
				if (!isTransitionAccessible(current, downstream, category, current == originRoad
						&& permitsRestrictedOriginExit(originRoad, category, allowRestrictedOriginExit))) continue;
				double candidate = state.cost + transitionCost(current, downstream,
						downstream.getID() == destRoad.getID());
				Double previous = bestCost.get(downstream.getID());
				if (previous == null || candidate < previous) {
					bestCost.put(downstream.getID(), candidate);
					predecessor.put(downstream.getID(), current.getID());
					frontier.add(new RoadCost(downstream, candidate));
				}
			}
		}
		if (!bestCost.containsKey(destRoad.getID())) return null;

		LinkedList<Road> path = new LinkedList<Road>();
		Road cursor = destRoad;
		path.addFirst(cursor);
		while (cursor.getID() != originRoad.getID()) {
			Integer predecessorID = predecessor.get(cursor.getID());
			if (predecessorID == null) return null;
			cursor = roadContext.get(predecessorID);
			if (cursor == null) return null;
			path.addFirst(cursor);
		}
		return path;
	}

	/** Feasibility queries never consume a stochastic route choice. */
	public static boolean canReach(Road origin, Road destination, int category, boolean allowRestrictedOriginExit) {
		if (origin == null || destination == null) return false;
		VehicleRouting routing = vbr;
		if (routing != null && !(origin instanceof ConnectorRoad) && origin.canBeOrigin()
				&& destination.canBeTripDestination()
				&& routing.hasKnownPath(origin.getDownStreamNode(), destination.getUpStreamNode())) return true;
		return shortestPathRoute(origin, destination, null, category, allowRestrictedOriginExit) != null;
	}

	/** From a road's downstream end, return to its entrance via a legal incoming lane. */
	public static List<Road> shortestReturnToEntry(Road origin, int category) {
		List<Road> best = null;
		double bestCost = Double.POSITIVE_INFINITY;
		Set<Road> seen = new HashSet<>();
		for (Lane lane : origin.getLanes()) {
			for (int id : lane.getUpStreamLanes()) {
				Lane incoming = ContextCreator.getLaneContext().get(id);
				if (incoming == null) continue;
				Road upstream = incoming.getRoad();
				if (upstream == null || upstream == origin || upstream instanceof ConnectorRoad
						|| !seen.add(upstream) || !upstream.getDownStreamRoads().contains(origin.getID())) continue;
				List<Road> approach = shortestPathRoute(origin, upstream, null, category);
				if (approach == null || approach.size() < 2) continue;
				List<Road> loop = new ArrayList<>(approach);
				loop.add(origin);
				if (!isRouteAccessible(loop, category)) continue;
				double cost = pathCost(loop);
				if (cost < bestCost || (cost == bestCost && best != null
						&& upstream.getID() < best.get(best.size() - 2).getID())) {
					best = loop;
					bestCost = cost;
				}
			}
		}
		return best;
	}

	private static double pathCost(List<Road> path) {
		double cost = 0;
		for (int i = 1; i < path.size(); i++) {
			cost += transitionCost(path.get(i - 1), path.get(i), i == path.size() - 1);
		}
		return cost;
	}

	/** Shortest legal suffix through a lane's actual exits, including the first turn cost. */
	public static List<Road> shortestPathViaExits(Road origin, List<Lane> exits, Road destination,
			int category, boolean allowRestrictedOriginExit) {
		List<Road> best = null;
		double bestCost = Double.POSITIVE_INFINITY;
		Set<Road> seen = new HashSet<>();
		for (Lane lane : exits) {
			Road next = lane.getRoad();
			if (next == origin || !seen.add(next)) continue;
			// A null RNG selects the shortest route even under stochastic route choice.
			List<Road> suffix = shortestPathRoute(next, destination, null, category);
			if (suffix == null || suffix.isEmpty()) continue;
			List<Road> path = new ArrayList<>(suffix.size() + 1);
			path.add(origin);
			path.addAll(suffix);
			if (!isRouteAccessible(path, category, allowRestrictedOriginExit)) continue;
			double cost = pathCost(path);
			if (cost < bestCost || (cost == bestCost && best != null && next.getID() < best.get(1).getID())) {
				best = path;
				bestCost = cost;
			}
		}
		return best;
	}

	private static double transitionCost(Road source, Road target, boolean targetIsDestination) {
		double movementCost = 1.0e-3;
		Node sourceNode = source.getDownStreamNode();
		Node targetNode = target.getUpStreamNode();
		if (sourceNode != null && targetNode != null && ContextCreator.getRoadNetwork() != null) {
			RoadEdge<Node> movementEdge = ContextCreator.getRoadNetwork().getEdge(sourceNode, targetNode);
			if (movementEdge != null && Double.isFinite(movementEdge.getWeight())) {
				movementCost = Math.max(1.0e-3, movementEdge.getWeight());
			} else {
				ConnectorRoad connector = ContextCreator.getRoadContext().getConnector(source, target);
				if (connector != null && Double.isFinite(connector.getTravelTime())) {
					movementCost = Math.max(1.0e-3, connector.getTravelTime());
				}
			}
		}
		double roadCost = targetIsDestination || !Double.isFinite(target.getTravelTime())
				? 0.0 : Math.max(1.0e-3, target.getTravelTime());
		return movementCost + roadCost;
	}

	private static final class RoadCost {
		final Road road;
		final double cost;

		RoadCost(Road road, double cost) {
			this.road = road;
			this.cost = cost;
		}
	}
}
