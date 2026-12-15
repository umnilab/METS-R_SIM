package mets_r.routing;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.IdentityHashMap;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

import org.jgrapht.alg.shortestpath.BidirectionalDijkstraShortestPath;
import org.jgrapht.alg.shortestpath.DijkstraShortestPath;
import org.jgrapht.alg.shortestpath.YenKShortestPath;
import org.jgrapht.alg.interfaces.ShortestPathAlgorithm;
import org.jgrapht.graph.MaskSubgraph;
import org.jgrapht.Graph;
import org.jgrapht.GraphPath;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.facility.ConnectorRoad;
import mets_r.facility.Lane;
import mets_r.facility.LaneAccessControl;
import mets_r.facility.Node;
import mets_r.facility.Road;
import mets_r.facility.RoadContext;

public class VehicleRouting {
	private final Graph<Node, RoadEdge<Node>> network;
	// Topology, weights and caches share a lock across routing generations.
	private static final ReentrantReadWriteLock SHARED_GRAPH_LOCK = new ReentrantReadWriteLock();
	private static final AtomicLong SHARED_GRAPH_VERSION = new AtomicLong();
	// Guarded by SHARED_GRAPH_LOCK. Weight-only edits do not affect access masks.
	private static long topologyVersion;
	private static final int MAX_DETERMINISTIC_ROUTE_CACHE_ENTRIES = 65536;
	private final Object deterministicRouteCacheLock = new Object();
	private volatile DeterministicRouteCache deterministicRouteCache =
			new DeterministicRouteCache(Long.MIN_VALUE, Long.MIN_VALUE);
	private volatile AccessGraphSnapshot accessGraphSnapshot;
	private final boolean indexedRoutingEnabled =
			Boolean.parseBoolean(System.getProperty("metsr.indexedRouting", "true"));
	private volatile IndexedRouting indexedRouting;

	/** One mask per existing edge, rebuilt only when access changes (not every route). */
	private static final class AccessGraphSnapshot {
		final long epoch;
		final long topology = topologyVersion;
		final Map<RoadEdge<Node>, Integer> masks = new IdentityHashMap<>();
		final Map<RoadEdge<Node>, Integer> exitMasks = new IdentityHashMap<>();
		AccessGraphSnapshot(long epoch) { this.epoch = epoch; }
		boolean matches(long accessEpoch) { return epoch == accessEpoch && topology == topologyVersion; }
	}

	public static int roadAccessMask(Road road) {
		if (road == null) return 0;
		int mask = 0;
		for (Lane lane : road.getLanes()) mask |= lane.getAllowedAccessMask();
		return mask;
	}

	/** Origin occupants may leave a newly restricted lane; subsequent turns require an allowed source lane. */
	public static int movementAccessMask(Road source, Road target, boolean leavingOrigin) {
		if (source == null || target == null) return 0;
		RoadContext roads = ContextCreator.getRoadContext();
		ConnectorRoad connector = roads == null ? null : roads.getConnector(source, target);
		int mask = 0;
		if (connector != null) {
			for (ConnectorRoad.ConnectorPath path : connector.getPaths()) {
				if (path.getSourceLane() == null || path.getTargetLane() == null) continue;
				int candidate = path.getTargetLane().getAllowedAccessMask();
				if (!leavingOrigin) candidate &= path.getSourceLane().getAllowedAccessMask();
				Lane connectorLane = connector.getLane(path);
				if (connectorLane != null) candidate &= connectorLane.getAllowedAccessMask();
				mask |= candidate;
			}
		} else if (ContextCreator.getLaneContext() != null) {
			for (Lane lane : source.getLanes()) {
				for (Integer downstreamID : lane.getDownStreamLanes()) {
					Lane downstream = ContextCreator.getLaneContext().get(downstreamID);
					if (downstream != null && downstream.getRoad() == target) {
						mask |= downstream.getAllowedAccessMask()
								& (leavingOrigin ? LaneAccessControl.ALL : lane.getAllowedAccessMask());
					}
				}
			}
		}
		return mask;
	}

	private AccessGraphSnapshot accessSnapshot() {
		long epoch = LaneAccessControl.getEpoch();
		AccessGraphSnapshot snapshot = this.accessGraphSnapshot;
		if (snapshot != null && snapshot.matches(epoch)) return snapshot;
		synchronized (this) {
			snapshot = this.accessGraphSnapshot;
			if (snapshot != null && snapshot.matches(epoch)) return snapshot;
			AccessGraphSnapshot built = new AccessGraphSnapshot(epoch);
			Map<Node, Road> upstream = new IdentityHashMap<>(), downstream = new IdentityHashMap<>();
			for (Road road : ContextCreator.getRoadContext().getAll()) {
				if (road instanceof ConnectorRoad) continue;
				upstream.put(road.getUpStreamNode(), road);
				downstream.put(road.getDownStreamNode(), road);
			}
			for (RoadEdge<Node> edge : this.network.edgeSet()) {
				int roadID = ContextCreator.getCityContext().getRoadIDFromEdge(edge);
				if (roadID >= 0) {
					built.masks.put(edge, roadAccessMask(ContextCreator.getRoadContext().get(roadID)));
				} else {
					Road source = downstream.get(network.getEdgeSource(edge));
					Road target = upstream.get(network.getEdgeTarget(edge));
					built.masks.put(edge, movementAccessMask(source, target, false));
					built.exitMasks.put(edge, movementAccessMask(source, target, true));
				}
			}
			this.accessGraphSnapshot = built;
			return built;
		}
	}

	private Graph<Node, RoadEdge<Node>> accessNetwork(int category, Road origin,
			boolean allowRestrictedOriginExit) {
		if (category == 0 || !LaneAccessControl.hasRestrictions()) return network;
		AccessGraphSnapshot snapshot = accessSnapshot();
		Node originExit = origin == null || !RouteContext.permitsRestrictedOriginExit(origin, category, allowRestrictedOriginExit)
				? null : origin.getDownStreamNode();
		return new MaskSubgraph<Node, RoadEdge<Node>>(network, node -> false, edge -> {
			Integer mask = network.getEdgeSource(edge) == originExit ? snapshot.exitMasks.get(edge) : null;
			if (mask == null) mask = snapshot.masks.get(edge);
			return mask == null || (mask.intValue() & category) == 0;
		});
	}

	public VehicleRouting(SimWeightedGraph<Node, RoadEdge<Node>> roadNetwork) {
		this.network = roadNetwork.routingView();
	}

	public void setEdgeWeight(Node node1, Node node2, double weight) {
//		ContextCreator.logger.info("Node 1" + node1.getID() + " Node 2" + node2.getID() + " Weight " + weight); 
		if (node1 == null || node2 == null || !Double.isFinite(weight)) return;
		SHARED_GRAPH_LOCK.writeLock().lock();
		try {
			RoadEdge<Node> edge = network.getEdge(node1, node2);
			if (edge != null) setSharedEdgeWeightLocked(edge, weight);
		} finally {
			SHARED_GRAPH_LOCK.writeLock().unlock();
		}
	}

	static boolean setSharedEdgeWeight(RoadEdge<Node> edge, double weight) {
		if (edge == null || !Double.isFinite(weight)) return false;
		SHARED_GRAPH_LOCK.writeLock().lock();
		try {
			return setSharedEdgeWeightLocked(edge, weight);
		} finally {
			SHARED_GRAPH_LOCK.writeLock().unlock();
		}
	}

	static int setSharedEdgeWeights(Map<RoadEdge<Node>, Double> updates) {
		if (updates == null || updates.isEmpty()) return 0;
		SHARED_GRAPH_LOCK.writeLock().lock();
		try {
			int applied = 0;
			for (Map.Entry<RoadEdge<Node>, Double> update : updates.entrySet()) {
				RoadEdge<Node> edge = update.getKey();
				Double weight = update.getValue();
				if (edge == null || weight == null || !Double.isFinite(weight.doubleValue())) {
					continue;
				}
				double normalizedWeight = Math.max(1.0e-3, weight.doubleValue());
				if (sameWeight(edge.getWeight(), normalizedWeight)) continue;
				edge.setWeight(normalizedWeight);
				applied++;
			}
			if (applied > 0) SHARED_GRAPH_VERSION.incrementAndGet();
			return applied;
		} finally {
			SHARED_GRAPH_LOCK.writeLock().unlock();
		}
	}

	private static boolean setSharedEdgeWeightLocked(RoadEdge<Node> edge, double weight) {
		double normalizedWeight = Math.max(1.0e-3, weight);
		if (sameWeight(edge.getWeight(), normalizedWeight)) return false;
		edge.setWeight(normalizedWeight);
		SHARED_GRAPH_VERSION.incrementAndGet();
		return true;
	}

	private static boolean sameWeight(double currentWeight, double requestedWeight) {
		return Double.doubleToLongBits(currentWeight)
				== Double.doubleToLongBits(requestedWeight);
	}

	static long getSharedGraphVersion() {
		return SHARED_GRAPH_VERSION.get();
	}

	static void updateTopology(Runnable change) {
		SHARED_GRAPH_LOCK.writeLock().lock();
		try {
			change.run();
		} finally {
			// A failed edit may also have changed part of the graph.
			topologyVersion++;
			SHARED_GRAPH_VERSION.incrementAndGet();
			SHARED_GRAPH_LOCK.writeLock().unlock();
		}
	}

	static <T> T withSharedGraphReadLock(Supplier<T> action) {
		SHARED_GRAPH_LOCK.readLock().lock();
		try {
			return action.get();
		} finally {
			SHARED_GRAPH_LOCK.readLock().unlock();
		}
	}

	public SingleSourcePathCache buildSingleSourcePathCache(Road originRoad) {
		return buildSingleSourcePathCache(originRoad, LaneAccessControl.PRIVATE_GV);
	}

	public SingleSourcePathCache buildSingleSourcePathCache(Road originRoad, int category) {
		return buildSingleSourcePathCache(originRoad, category, false);
	}

	public SingleSourcePathCache buildSingleSourcePathCache(Road originRoad, int category, boolean allowRestrictedOriginExit) {
		if (originRoad == null || !originRoad.canBeOrigin()
				|| originRoad instanceof ConnectorRoad
				|| originRoad.getDownStreamNode() == null) {
			return null;
		}
		SHARED_GRAPH_LOCK.readLock().lock();
		try {
			ShortestPathAlgorithm.SingleSourcePaths<Node, RoadEdge<Node>> paths =
					new DijkstraShortestPath<>(network).getPaths(originRoad.getDownStreamNode());
			return new SingleSourcePathCache(originRoad, paths,
					SHARED_GRAPH_VERSION.get(), LaneAccessControl.getEpoch(), category, allowRestrictedOriginExit, this);
		} finally {
			SHARED_GRAPH_LOCK.readLock().unlock();
		}
	}

	public static final class SingleSourcePathCache {
		private final Road originRoad;
		private final ShortestPathAlgorithm.SingleSourcePaths<Node, RoadEdge<Node>> paths;
		private final long graphVersion;
		private final long accessEpoch;
		private final int category;
		private final VehicleRouting owner;
		private final boolean allowRestrictedOriginExit;

		SingleSourcePathCache(Road originRoad,
				ShortestPathAlgorithm.SingleSourcePaths<Node, RoadEdge<Node>> paths,
				long graphVersion, long accessEpoch, int category, boolean allowRestrictedOriginExit, VehicleRouting owner) {
			this.originRoad = originRoad;
			this.paths = paths;
			this.graphVersion = graphVersion;
			this.accessEpoch = accessEpoch;
			this.category = category;
			this.owner = owner;
			this.allowRestrictedOriginExit = allowRestrictedOriginExit;
		}

		public List<Road> routeTo(Road destinationRoad) {
			if (destinationRoad == null || !destinationRoad.canBeDest()
					|| destinationRoad instanceof ConnectorRoad
					|| destinationRoad.getUpStreamNode() == null) {
				return null;
			}
			SHARED_GRAPH_LOCK.readLock().lock();
			try {
				if (this.graphVersion != SHARED_GRAPH_VERSION.get()
						|| this.accessEpoch != LaneAccessControl.getEpoch()) return null;
				if (this.originRoad.getID() == destinationRoad.getID()) {
					ArrayList<Road> sameRoad = new ArrayList<Road>(1);
					sameRoad.add(this.originRoad);
					return sameRoad;
				}
				GraphPath<Node, RoadEdge<Node>> graphPath =
						this.paths.getPath(destinationRoad.getUpStreamNode());
				if (graphPath == null) return null;
				ArrayList<Road> route =
						new ArrayList<Road>(graphPath.getEdgeList().size() + 2);
				route.add(this.originRoad);
				for (RoadEdge<Node> edge : graphPath.getEdgeList()) {
					int roadID = ContextCreator.getCityContext().getRoadIDFromEdge(edge);
					if (roadID >= 0) {
						Road road = ContextCreator.getRoadContext().get(roadID);
						if (road != null) route.add(road);
					}
				}
				route.add(destinationRoad);
				return RouteContext.isRouteAccessible(route, this.category, this.allowRestrictedOriginExit) ? route
						: this.owner.computeRoute(this.originRoad, destinationRoad,
								this.originRoad.getDownStreamNode(), destinationRoad.getUpStreamNode(),
								null, false, this.category, this.allowRestrictedOriginExit);
			} finally {
				SHARED_GRAPH_LOCK.readLock().unlock();
			}
		}
	}

	/** Apply a connector's measured mean to its existing turn edge. */
	public void setConnectorWeight(ConnectorRoad connector) {
		if (connector == null) return;
		Node sourceNode = connector.getSourceRoad().getDownStreamNode();
		Node targetNode = connector.getTargetRoad().getUpStreamNode();
		if (sourceNode == null || targetNode == null) return;
		setEdgeWeight(sourceNode, targetNode,
				Math.max(1.0e-3, connector.getTravelTime()));
	}

	public List<List<Road>> computeKRoute(int K, Road currentRoad, Road destRoad, Node currNode,
			Node destNode) {
		return computeKRoute(K, currentRoad, destRoad, currNode, destNode, LaneAccessControl.PRIVATE_GV);
	}

	public List<List<Road>> computeKRoute(int K, Road currentRoad, Road destRoad, Node currNode,
			Node destNode, int category) {
		return computeKRoute(K, currentRoad, destRoad, currNode, destNode, category, false);
	}

	public List<List<Road>> computeKRoute(int K, Road currentRoad, Road destRoad, Node currNode,
			Node destNode, int category, boolean allowRestrictedOriginExit) {
		SHARED_GRAPH_LOCK.readLock().lock();
		try {
			return computeKRouteLocked(K, currentRoad, destRoad, currNode, destNode, category, allowRestrictedOriginExit);
		} finally {
			SHARED_GRAPH_LOCK.readLock().unlock();
		}
	}

	private List<List<Road>> computeKRouteLocked(int K, Road currentRoad, Road destRoad, Node currNode,
			Node destNode, int category, boolean allowRestrictedOriginExit) {
		List<List<Road>> roadPath_ = new ArrayList<List<Road>>();
		YenKShortestPath<Node, RoadEdge<Node>> ksp = new YenKShortestPath<Node, RoadEdge<Node>>(
				accessNetwork(category, currentRoad, allowRestrictedOriginExit));
		List<GraphPath<Node, RoadEdge<Node>>> kshortestPath = ksp.getPaths(currNode, destNode, K);
		for (int k = 0; k < kshortestPath.size(); k++) {
			List<RoadEdge<Node>> shortestPath = kshortestPath.get(k).getEdgeList();
			// Find the roads which are associated with these edges
			if (shortestPath != null) { // Found the shortest path
				List<Road> oneRoadPath_ = new ArrayList<Road>(); // Save this path as a list of road and store it in
																	// oneRoadPath_
				oneRoadPath_.add(currentRoad);
				for (RoadEdge<Node> edge : shortestPath) {
					int roadID = ContextCreator.getCityContext().getRoadIDFromEdge(edge);
					if(roadID > 0) {
						oneRoadPath_.add(ContextCreator.getRoadContext().get(roadID));
					}
				}
				// Add the destination road
				oneRoadPath_.add(destRoad);
				// Add the whole path into roadPaths
				roadPath_.add(oneRoadPath_);
			}
		}
		
		return roadPath_;
	}
 
	/* Perform the routing computation */
	public List<Road> computeRoute(Road currentRoad, Road destRoad, Node currNode, Node destNode, Random rand) {
		return computeRoute(currentRoad, destRoad, currNode, destNode, rand, true);
	}

	List<Road> computeRoute(Road currentRoad, Road destRoad, Node currNode, Node destNode,
			Random rand, boolean logFailure) {
		return computeRoute(currentRoad, destRoad, currNode, destNode, rand, logFailure, LaneAccessControl.PRIVATE_GV);
	}

	List<Road> computeRoute(Road currentRoad, Road destRoad, Node currNode, Node destNode,
			Random rand, boolean logFailure, int category) {
		return computeRoute(currentRoad, destRoad, currNode, destNode, rand, logFailure, category, false);
	}

	List<Road> computeRoute(Road currentRoad, Road destRoad, Node currNode, Node destNode,
			Random rand, boolean logFailure, int category, boolean allowRestrictedOriginExit) {
		SHARED_GRAPH_LOCK.readLock().lock();
		try {
			return computeRouteLocked(currentRoad, destRoad, currNode, destNode, rand, logFailure, category, allowRestrictedOriginExit);
		} finally {
			SHARED_GRAPH_LOCK.readLock().unlock();
		}
	}

	private List<Road> computeRouteLocked(Road currentRoad, Road destRoad, Node currNode,
			Node destNode, Random rand, boolean logFailure, int category, boolean allowRestrictedOriginExit) {
		// An unrestricted optimum is still the optimum when every movement is legal.
		// Most trips do not touch a controlled lane, so preserve their ordinary cached
		// Dijkstra path and only pay for the filtered view on an affected route.
		if (category != 0 && LaneAccessControl.hasRestrictions()
				&& !(GlobalVariables.K_SHORTEST_PATH && rand != null)) {
			List<Road> unrestricted = computeRouteLocked(currentRoad, destRoad,
					currNode, destNode, rand, false, 0, false);
			if (unrestricted == null || RouteContext.isRouteAccessible(unrestricted, category, allowRestrictedOriginExit)) return unrestricted;
		}
		List<Road> roadPath_ = null;
		List<RoadEdge<Node>> shortestPath = null;

		// Get the edges that make up the shortest path
		int K = GlobalVariables.K_VALUE;
		double theta = GlobalVariables.THETA_LOGIT;
		
		if (currentRoad.getID() == destRoad.getID()) { // Origin and destination road is the same
			roadPath_ = new ArrayList<Road>();
			roadPath_.add(currentRoad);
		}
		else {
			if (GlobalVariables.K_SHORTEST_PATH && rand != null) { // rand is null when this is used merely for travel time estimation
				// Find the k-shortest path
				YenKShortestPath<Node, RoadEdge<Node>> ksp = new YenKShortestPath<Node, RoadEdge<Node>>(
						accessNetwork(category, currentRoad, allowRestrictedOriginExit));
				List<GraphPath<Node, RoadEdge<Node>>> kshortestPath = ksp.getPaths(currNode, destNode, K);
				if (kshortestPath == null || kshortestPath.isEmpty()) {
					if (logFailure) logNoPath(currentRoad, destRoad);
					return null;
				}
	
				List<Double> pathLength = new ArrayList<Double>();
				List<Double> pathProb = new ArrayList<Double>();
				List<Double> cumProb = new ArrayList<Double>();
				double total = 0.0;
	
				for (GraphPath<Node, RoadEdge<Node>> kpath : kshortestPath) {
					pathLength.add(kpath.getWeight());
				}
				for (int i = 0; i < kshortestPath.size(); i++) {
					total = total + Math.exp(-theta * pathLength.get(i));
				}
	
				// Calculate the probability
				for (int i = 0; i < kshortestPath.size(); i++) {
					double prob = Math.exp(-theta * pathLength.get(i)) / total;
					pathProb.add(prob);
					if (i == 0)
						cumProb.add(i, prob);
					else
						cumProb.add(i, cumProb.get(i - 1) + prob);
				}
	
				// Find the path to go
				int k = 0;
				double random = rand.nextDouble();
				for (int i = 0; i < kshortestPath.size(); i++) {
					if (random < cumProb.get(i)) {
						k = i;
						break;
					}
				}
				shortestPath = kshortestPath.get(k).getEdgeList();
	
			} else { // Single shortest path
				CachedShortestPath cachedPath = getOrComputeDeterministicPath(currNode, destNode, category, currentRoad, allowRestrictedOriginExit);
				if (cachedPath != null) {
					if (cachedPath.intermediateRoadIDs == null) {
						if (logFailure) logNoPath(currentRoad, destRoad);
						return null;
					}
					return materializeCachedPath(currentRoad, destRoad,
							cachedPath.intermediateRoadIDs);
				}
				try {
					BidirectionalDijkstraShortestPath<Node, RoadEdge<Node>> sp = new BidirectionalDijkstraShortestPath<Node, RoadEdge<Node>>(
							accessNetwork(category, currentRoad, allowRestrictedOriginExit));
					GraphPath<Node, RoadEdge<Node>> graphPath = sp.getPath(currNode, destNode);
					if (graphPath == null) {
						if (logFailure) logNoPath(currentRoad, destRoad);
						return null;
					}
					shortestPath = graphPath.getEdgeList();
				}
				catch(Exception e) {
					if (logFailure) {
						ContextCreator.logger.warn("Routing engine error between " + roadLabel(currentRoad) + ", "
								+ roadLabel(destRoad) + ": " + e.getMessage());
					}
				}
			}
	
			// Find the roads which are associated with these edges
			if (shortestPath != null) { // Found the shortest path
				roadPath_ = new ArrayList<Road>();
				roadPath_.add(currentRoad);
				for (RoadEdge<Node> edge : shortestPath) {
					int roadID = ContextCreator.getCityContext().getRoadIDFromEdge(edge);
					if(roadID >= 0) {
						roadPath_.add(ContextCreator.getRoadContext().get(roadID));
					}
				}
				roadPath_.add(destRoad);
			}
		}
		return roadPath_;
	}

	private CachedShortestPath getOrComputeDeterministicPath(Node currNode, Node destNode, int category,
			Road origin, boolean allowRestrictedOriginExit) {
		long graphVersion = SHARED_GRAPH_VERSION.get();
		DeterministicRouteCache cache = deterministicRouteCacheFor(graphVersion, LaneAccessControl.getEpoch());
		// Dijkstra depends only on the two graph nodes. Current and destination roads
		// are materialized around the cached intermediate road IDs after the lookup.
		RouteCacheKey key = new RouteCacheKey(currNode, destNode,
				LaneAccessControl.hasRestrictions() ? category : LaneAccessControl.ALL,
				category != 0 && LaneAccessControl.hasRestrictions() && allowRestrictedOriginExit);
		CachedShortestPath cached = cache.paths.get(key);
		if (cached != null) return cached;
		if (cache.paths.size() >= MAX_DETERMINISTIC_ROUTE_CACHE_ENTRIES) {
			return computeDeterministicPath(currNode, destNode, category, origin, allowRestrictedOriginExit);
		}

		CompletableFuture<CachedShortestPath> pending = new CompletableFuture<CachedShortestPath>();
		CompletableFuture<CachedShortestPath> existing = cache.inFlight.putIfAbsent(key, pending);
		if (existing != null) return existing.join();
		try {
			// Keep the expensive graph traversal outside a ConcurrentHashMap bin lock.
			CachedShortestPath computed = computeDeterministicPath(currNode, destNode, category, origin, allowRestrictedOriginExit);
			if (computed != null && cache.paths.size() < MAX_DETERMINISTIC_ROUTE_CACHE_ENTRIES) {
				CachedShortestPath raced = cache.paths.putIfAbsent(key, computed);
				if (raced != null) computed = raced;
			}
			pending.complete(computed);
			return computed;
		} catch (RuntimeException | Error failure) {
			pending.completeExceptionally(failure);
			throw failure;
		} finally {
			cache.inFlight.remove(key, pending);
		}
	}

	private DeterministicRouteCache deterministicRouteCacheFor(long graphVersion, long accessEpoch) {
		DeterministicRouteCache cache = this.deterministicRouteCache;
		if (cache.graphVersion == graphVersion && cache.accessEpoch == accessEpoch) return cache;
		synchronized (this.deterministicRouteCacheLock) {
			cache = this.deterministicRouteCache;
			if (cache.graphVersion != graphVersion || cache.accessEpoch != accessEpoch) {
				cache = new DeterministicRouteCache(graphVersion, accessEpoch);
				this.deterministicRouteCache = cache;
			}
			return cache;
		}
	}

	// Called under SHARED_GRAPH_LOCK's read lock. Weight changes invalidate
	// cached paths but the adjacency arrays still refer to the same live edges.
	private IndexedRouting routingIndex() {
		IndexedRouting index = indexedRouting;
		if (index != null && index.topologyVersion == topologyVersion) return index;
		synchronized (this) {
			index = indexedRouting;
			if (index == null || index.topologyVersion != topologyVersion) {
				indexedRouting = index = new IndexedRouting(network, topologyVersion);
			}
			return index;
		}
	}

	List<RoadEdge<Node>> deterministicPathEdges(Node currNode, Node destNode, int category,
			Road origin, boolean allowRestrictedOriginExit) {
		var graph = accessNetwork(category, origin, allowRestrictedOriginExit);
		if (indexedRoutingEnabled && graph == network) return routingIndex().findPath(currNode, destNode);
		var path = new BidirectionalDijkstraShortestPath<>(graph).getPath(currNode, destNode);
		return path == null ? null : path.getEdgeList();
	}

	private CachedShortestPath computeDeterministicPath(Node currNode, Node destNode, int category,
			Road origin, boolean allowRestrictedOriginExit) {
		List<RoadEdge<Node>> edges;
		try {
			edges = deterministicPathEdges(currNode, destNode, category, origin, allowRestrictedOriginExit);
		} catch (Exception e) {
			// Preserve the existing error path and logging by falling through to the
			// uncached computation in computeRouteLocked.
			return null;
		}
		if (edges == null) return CachedShortestPath.noPath();

		int[] roadIDs = new int[edges.size()];
		int roadCount = 0;
		for (RoadEdge<Node> edge : edges) {
			int roadID = ContextCreator.getCityContext().getRoadIDFromEdge(edge);
			if (roadID >= 0) roadIDs[roadCount++] = roadID;
		}
		if (roadCount != roadIDs.length) roadIDs = Arrays.copyOf(roadIDs, roadCount);
		return CachedShortestPath.found(roadIDs);
	}

	private List<Road> materializeCachedPath(Road currentRoad, Road destRoad,
			int[] intermediateRoadIDs) {
		ArrayList<Road> roadPath = new ArrayList<Road>(intermediateRoadIDs.length + 2);
		roadPath.add(currentRoad);
		RoadContext roadContext = ContextCreator.getRoadContext();
		for (int roadID : intermediateRoadIDs) roadPath.add(roadContext.get(roadID));
		roadPath.add(destRoad);
		return roadPath;
	}

	private void logNoPath(Road currentRoad, Road destRoad) {
		ContextCreator.logger.warn("No routing path between " + roadLabel(currentRoad) + ", "
				+ roadLabel(destRoad) + " originAllowed=" + currentRoad.canBeOrigin()
				+ " destAllowed=" + destRoad.canBeDest());
	}

	private static final class DeterministicRouteCache {
		final long graphVersion;
		final long accessEpoch;
		final ConcurrentHashMap<RouteCacheKey, CachedShortestPath> paths =
				new ConcurrentHashMap<RouteCacheKey, CachedShortestPath>(4096);
		final ConcurrentHashMap<RouteCacheKey, CompletableFuture<CachedShortestPath>> inFlight =
				new ConcurrentHashMap<RouteCacheKey, CompletableFuture<CachedShortestPath>>(64);

		DeterministicRouteCache(long graphVersion, long accessEpoch) {
			this.graphVersion = graphVersion;
			this.accessEpoch = accessEpoch;
		}
	}

	private static final class RouteCacheKey {
		final Node currNode;
		final Node destNode;
		final int category;
		final boolean allowRestrictedOriginExit;
		final int hashCode;

		RouteCacheKey(Node currNode, Node destNode, int category, boolean allowRestrictedOriginExit) {
			this.currNode = currNode;
			this.destNode = destNode;
			this.category = category;
			this.allowRestrictedOriginExit = allowRestrictedOriginExit;
			int hash = System.identityHashCode(currNode);
			hash = 31 * hash + System.identityHashCode(destNode);
			hash = 31 * hash + category;
			hash = 31 * hash + (allowRestrictedOriginExit ? 1 : 0);
			this.hashCode = hash;
		}

		@Override
		public int hashCode() {
			return this.hashCode;
		}

		@Override
		public boolean equals(Object other) {
			if (this == other) return true;
			if (!(other instanceof RouteCacheKey)) return false;
			RouteCacheKey key = (RouteCacheKey) other;
			return this.currNode == key.currNode
					&& this.destNode == key.destNode && this.category == key.category
					&& this.allowRestrictedOriginExit == key.allowRestrictedOriginExit;
		}
	}

	private static final class CachedShortestPath {
		final int[] intermediateRoadIDs;

		private CachedShortestPath(int[] intermediateRoadIDs) {
			this.intermediateRoadIDs = intermediateRoadIDs;
		}

		static CachedShortestPath found(int[] intermediateRoadIDs) {
			return new CachedShortestPath(intermediateRoadIDs);
		}

		static CachedShortestPath noPath() {
			return new CachedShortestPath(null);
		}
	}

	private String roadLabel(Road road) {
		if (road == null) return "null";
		return road.getOrigID() + "(" + road.getID() + ")";
	}
}
