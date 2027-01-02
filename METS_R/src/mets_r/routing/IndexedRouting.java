package mets_r.routing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Predicate;

import org.jgrapht.Graph;
import org.jheaps.AddressableHeap.Handle;
import org.jheaps.tree.PairingHeap;

import mets_r.facility.Node;

/**
 * Bidirectional Dijkstra for unrestricted routes. The topology is indexed once
 * under the shared graph lock. Travel times are always read from live edges.
 * Preserve JGraphT's adjacency order, pairing heap, alternating expansion and
 * strict comparisons so equal-cost paths select the same sequence of roads.
 * KShortestPaths searches the same index, for restricted routes as well.
 */
final class IndexedRouting {
	// --- Private fields ---

	private final IdentityHashMap<Node, Integer> ids;
	private final Adjacency outgoing;
	private final Adjacency incoming;
	private volatile Reachability reachability;

	// Searches can run concurrently. Retain only a bounded number of workspaces,
	// all owned by this topology so workers never keep an old model alive.
	private final ArrayBlockingQueue<Search> idle = new ArrayBlockingQueue<>(16);
	private final ArrayBlockingQueue<KShortestPaths> idleForPaths = new ArrayBlockingQueue<>(16);

	// --- Package-private fields ---

	final long topologyVersion;

	// --- Topology indexing ---

	IndexedRouting(Graph<Node, RoadEdge<Node>> graph, long topologyVersion) {
		this.topologyVersion = topologyVersion;
		Node[] nodes = graph.vertexSet().toArray(Node[]::new);
		ids = new IdentityHashMap<>(nodes.length);
		for (int i = 0; i < nodes.length; i++) ids.put(nodes[i], i);
		outgoing = new Adjacency(graph, nodes, ids, false);
		incoming = new Adjacency(graph, nodes, ids, true);
	}

	static final class Adjacency {
		final int[] offsets;
		// Reuse the same boxed vertex numbers as heap payloads across searches.
		final Integer[] neighbors;
		final RoadEdge<Node>[] edges;

		@SuppressWarnings("unchecked")
		Adjacency(Graph<Node, RoadEdge<Node>> graph, Node[] nodes,
				IdentityHashMap<Node, Integer> ids, boolean reverse) {
			offsets = new int[nodes.length + 1];
			neighbors = new Integer[graph.edgeSet().size()];
			edges = (RoadEdge<Node>[]) new RoadEdge<?>[neighbors.length];
			int next = 0;
			for (int i = 0; i < nodes.length; i++) {
				var adjacent = reverse ? graph.incomingEdgesOf(nodes[i]) : graph.outgoingEdgesOf(nodes[i]);
				for (var edge : adjacent) {
					edges[next] = edge;
					neighbors[next++] = ids.get(reverse ? graph.getEdgeSource(edge) : graph.getEdgeTarget(edge));
				}
				offsets[i + 1] = next;
			}
		}
	}

	// Most taxi trips cross the same strongly connected part of the network.
	// Two graph walks prove that a path exists via a common vertex. A miss is
	// inconclusive (e.g. a second component) and must use the normal router.
	private record Reachability(boolean[] toPivot, boolean[] fromPivot) {}

	boolean hasPathViaPivot(Node source, Node target) {
		Integer from = ids.get(source), to = ids.get(target);
		if (from == null || to == null) return false;
		Reachability reach = reachability;
		if (reach == null) {
			synchronized (this) {
				reach = reachability;
				if (reach == null) {
					reachability = reach = new Reachability(visit(incoming, from), visit(outgoing, from));
				}
			}
		}
		return reach.toPivot[from] && reach.fromPivot[to];
	}

	private boolean[] visit(Adjacency graph, int start) {
		boolean[] seen = new boolean[ids.size()];
		int[] queue = new int[ids.size()];
		queue[0] = start;
		seen[start] = true;
		int tail = 1;
		for (int head = 0; head < tail; head++) {
			int node = queue[head];
			for (int i = graph.offsets[node]; i < graph.offsets[node + 1]; i++) {
				int next = graph.neighbors[i];
				if (!seen[next]) {
					seen[next] = true;
					queue[tail++] = next;
				}
			}
		}
		return seen;
	}

	// --- Single and multiple path queries ---

	List<RoadEdge<Node>> findPath(Node source, Node target) {
		Integer from = ids.get(source), to = ids.get(target);
		if (from == null || to == null) throw new IllegalArgumentException("Unknown routing endpoint");
		if (source == target) return List.of();
		Search search = idle.poll();
		if (search == null) search = new Search(outgoing, incoming);
		try {
			return search.run(from, to);
		} finally {
			search.forward.clear();
			search.backward.clear();
			idle.offer(search);
		}
	}

	/** Up to k loopless paths, shortest first. Hidden edges are not used; null hides none. */
	List<KShortestPaths.Path> findPaths(Node source, Node target, int k, Predicate<RoadEdge<Node>> hidden) {
		Integer from = ids.get(source), to = ids.get(target);
		if (from == null || to == null) throw new IllegalArgumentException("Unknown routing endpoint");
		KShortestPaths search = idleForPaths.poll();
		if (search == null) search = new KShortestPaths(outgoing, incoming);
		try {
			return search.find(from, to, k, hidden);
		} finally {
			idleForPaths.offer(search);
		}
	}

	// --- Bidirectional search state ---

	private static final class Search {
		final Frontier forward, backward;

		Search(Adjacency outgoing, Adjacency incoming) {
			forward = new Frontier(outgoing);
			backward = new Frontier(incoming);
		}

		List<RoadEdge<Node>> run(Integer source, Integer target) {
			Frontier active = forward, other = backward;
			forward.relax(source, 0.0, -1, -1);
			backward.relax(target, 0.0, -1, -1);
			double best = Double.POSITIVE_INFINITY;
			int meeting = -1;
			while (!active.heap.isEmpty() && !other.heap.isEmpty()) {
				if (active.heap.findMin().getKey() + other.heap.findMin().getKey() >= best) break;
				var current = active.heap.deleteMin();
				int vertex = current.getValue();
				double distance = current.getKey();
				Adjacency arcs = active.arcs;
				for (int i = arcs.offsets[vertex]; i < arcs.offsets[vertex + 1]; i++) {
					Integer next = arcs.neighbors[i];
					double candidate = distance + arcs.edges[i].getWeight();
					active.relax(next, candidate, vertex, i);
					var opposite = other.seen[next];
					if (opposite != null) {
						double through = candidate + opposite.getKey();
						if (through < best) {
							// Use the current arc's candidate even if relaxation did
							// not lower this vertex's previous distance.
							best = through;
							meeting = next;
						}
					}
				}
				Frontier swap = active;
				active = other;
				other = swap;
			}
			if (meeting < 0) return null;
			var path = new ArrayList<RoadEdge<Node>>();
			forward.appendToRoot(meeting, path);
			Collections.reverse(path);
			backward.appendToRoot(meeting, path);
			return path;
		}
	}

	private static final class Frontier {
		final Adjacency arcs;
		final PairingHeap<Double, Integer> heap = new PairingHeap<>();
		final Handle<Double, Integer>[] seen;
		final int[] parent, parentArc, touched;
		int count;

		@SuppressWarnings("unchecked")
		Frontier(Adjacency arcs) {
			this.arcs = arcs;
			int size = arcs.offsets.length - 1;
			seen = (Handle<Double, Integer>[]) new Handle<?, ?>[size];
			parent = new int[size];
			parentArc = new int[size];
			touched = new int[size];
		}

		void relax(Integer vertex, double distance, int from, int arc) {
			var entry = seen[vertex];
			if (entry == null) {
				seen[vertex] = heap.insert(distance, vertex);
				touched[count++] = vertex;
			} else if (distance < entry.getKey()) {
				entry.decreaseKey(distance);
			} else {
				return;
			}
			parent[vertex] = from;
			parentArc[vertex] = arc;
		}

		void appendToRoot(int vertex, List<RoadEdge<Node>> path) {
			while (parent[vertex] >= 0) {
				path.add(arcs.edges[parentArc[vertex]]);
				vertex = parent[vertex];
			}
		}

		void clear() {
			heap.clear();
			while (count > 0) seen[touched[--count]] = null;
		}
	}
}
