package mets_r.routing;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.Predicate;

import mets_r.facility.Node;

/**
 * Loopless k-shortest paths: Yen's algorithm, with Lawler's rule against
 * duplicates. A backward search from the target first gives a lower bound on
 * every remaining travel time. The bounds rank the possible detours, so only
 * a few are ever searched, and lead those searches straight to the target.
 */
final class KShortestPaths {
	// --- Private fields ---

	private final IndexedRouting.Adjacency outgoing, incoming;
	private final VertexHeap heap = new VertexHeap();

	// Work arrays per vertex. A stamp marks the entries of the current search, so nothing needs clearing.
	private int stamp;
	private final int[] reached, closed, bounded;
	private final double[] cost, toTarget;
	private final int[] from, via;

	private int source, target, serial;
	private double farthestBound;
	private int boundStamp;
	private Predicate<RoadEdge<Node>> hidden;

	// --- Path enumeration ---

	KShortestPaths(IndexedRouting.Adjacency outgoing, IndexedRouting.Adjacency incoming) {
		this.outgoing = outgoing;
		this.incoming = incoming;
		int size = outgoing.offsets.length - 1;
		reached = new int[size];
		closed = new int[size];
		bounded = new int[size];
		cost = new double[size];
		toTarget = new double[size];
		from = new int[size];
		via = new int[size];
	}

	/** Up to k paths, shortest first. Hidden edges are not used; null hides none. */
	List<Path> find(int source, int target, int k, Predicate<RoadEdge<Node>> hidden) {
		List<Path> found = new ArrayList<Path>();
		if (k <= 0) return found;
		if (source == target) {
			found.add(new Path(List.of(), 0.0));
			return found;
		}
		this.source = source;
		this.target = target;
		this.hidden = hidden;
		this.serial = 0;
		if (!searchBackward()) return found;

		PriorityQueue<Detour> open = new PriorityQueue<Detour>(Detour::compare);
		open.add(new Detour(new int[0], 0, 0.0, new int[0], farthestBound, serial++)); // the shortest path itself
		while (!open.isEmpty()) {
			Detour next = open.poll();
			if (next.arcs == null) {
				if (complete(next)) open.add(next); // it may cost more than its bound
				continue;
			}
			found.add(toPath(next));
			if (found.size() == k) break;
			addDetours(next, open);
		}
		return found;
	}

	// --- Backward search and lower bounds ---

	/** Travel times to the target for every vertex up to the distance of the source. */
	private boolean searchBackward() {
		int mark = boundStamp = ++stamp;
		heap.clear();
		reached[target] = mark;
		cost[target] = 0.0;
		heap.push(0.0, target);
		while (!heap.isEmpty()) {
			int vertex = heap.pop();
			if (bounded[vertex] == mark) continue;
			bounded[vertex] = mark;
			toTarget[vertex] = cost[vertex];
			if (vertex == source) {
				farthestBound = cost[vertex];
				return true;
			}
			for (int i = incoming.offsets[vertex]; i < incoming.offsets[vertex + 1]; i++) {
				int next = incoming.neighbors[i];
				if (bounded[next] == mark || isHidden(incoming.edges[i])) continue;
				double candidate = cost[vertex] + incoming.edges[i].getWeight();
				if (reached[next] != mark || candidate < cost[next]) {
					reached[next] = mark;
					cost[next] = candidate;
					heap.push(candidate, next);
				}
			}
		}
		return false;
	}

	/** Never more than the actual travel time to the target, also when vertices or arcs are excluded. */
	private double bound(int vertex) {
		return bounded[vertex] == boundStamp ? toTarget[vertex] : farthestBound;
	}

	// --- Candidate detours and completion ---

	/** The next path in line leaves one of the known paths, at or after the place where that path left its parent. */
	private void addDetours(Detour path, PriorityQueue<Detour> open) {
		int mark = ++stamp;
		int vertex = source;
		double sharedCost = 0.0;
		for (int position = 0; position < path.arcs.length; position++) {
			int taken = path.arcs[position];
			closed[vertex] = mark;
			if (position >= path.position) {
				int[] banned = position == path.position ? append(path.banned, taken) : new int[] {taken};
				double best = Double.POSITIVE_INFINITY;
				for (int i = outgoing.offsets[vertex]; i < outgoing.offsets[vertex + 1]; i++) {
					int next = outgoing.neighbors[i];
					if (closed[next] == mark || contains(banned, i) || isHidden(outgoing.edges[i])) continue;
					best = Math.min(best, outgoing.edges[i].getWeight() + bound(next));
				}
				if (best < Double.POSITIVE_INFINITY) {
					open.add(new Detour(path.arcs, position, sharedCost, banned, sharedCost + best, serial++));
				}
			}
			sharedCost += outgoing.edges[taken].getWeight();
			vertex = outgoing.neighbors[taken];
		}
	}

	/** A* from the place where the detour begins. Returns false if it does not lead to the target. */
	private boolean complete(Detour detour) {
		int mark = ++stamp;
		int start = source;
		for (int i = 0; i < detour.position; i++) {
			closed[start] = mark;
			start = outgoing.neighbors[detour.parent[i]];
		}
		heap.clear();
		cost[start] = detour.sharedCost;
		int vertex = start;
		while (vertex != target) {
			closed[vertex] = mark;
			for (int i = outgoing.offsets[vertex]; i < outgoing.offsets[vertex + 1]; i++) {
				int next = outgoing.neighbors[i];
				if (closed[next] == mark || vertex == start && contains(detour.banned, i)
						|| isHidden(outgoing.edges[i])) continue;
				double candidate = cost[vertex] + outgoing.edges[i].getWeight();
				if (reached[next] != mark || candidate < cost[next]) {
					reached[next] = mark;
					cost[next] = candidate;
					from[next] = vertex;
					via[next] = i;
					heap.push(candidate + bound(next), next);
				}
			}
			do {
				if (heap.isEmpty()) return false;
				vertex = heap.pop();
			} while (closed[vertex] == mark); // an outdated entry
		}
		int length = detour.position;
		for (int v = target; v != start; v = from[v]) length++;
		detour.arcs = Arrays.copyOf(detour.parent, length);
		for (int v = target; v != start; v = from[v]) detour.arcs[--length] = via[v];
		detour.cost = cost[target];
		return true;
	}

	// --- Path construction and exclusions ---

	private Path toPath(Detour detour) {
		List<RoadEdge<Node>> edges = new ArrayList<RoadEdge<Node>>(detour.arcs.length);
		for (int arc : detour.arcs) edges.add(outgoing.edges[arc]);
		return new Path(edges, detour.cost);
	}

	private boolean isHidden(RoadEdge<Node> edge) {
		return hidden != null && hidden.test(edge);
	}

	private static boolean contains(int[] arcs, int arc) {
		for (int other : arcs) if (other == arc) return true;
		return false;
	}

	private static int[] append(int[] arcs, int arc) {
		int[] longer = Arrays.copyOf(arcs, arcs.length + 1);
		longer[arcs.length] = arc;
		return longer;
	}

	// --- Paths, detours and search heap ---

	record Path(List<RoadEdge<Node>> edges, double cost) {
	}

	/** A way to leave a known path. Its cost is a lower bound until the arcs are known. */
	private static final class Detour {
		final int[] parent; // arcs of the path it leaves
		final int position; // number of arcs shared with the parent
		final double sharedCost;
		final int[] banned; // arcs other paths already take from here
		final int serial; // keeps the order of equal costs reproducible
		double cost;
		int[] arcs;

		Detour(int[] parent, int position, double sharedCost, int[] banned, double cost, int serial) {
			this.parent = parent;
			this.position = position;
			this.sharedCost = sharedCost;
			this.banned = banned;
			this.cost = cost;
			this.serial = serial;
		}

		static int compare(Detour a, Detour b) {
			int byCost = Double.compare(a.cost, b.cost);
			return byCost != 0 ? byCost : Integer.compare(a.serial, b.serial);
		}
	}

	/** Binary heap of vertices by key. A vertex may occur several times; its lowest key comes out first. */
	private static final class VertexHeap {
		private double[] keys = new double[1024];
		private int[] vertices = new int[1024];
		private int size;

		void clear() {
			size = 0;
		}

		boolean isEmpty() {
			return size == 0;
		}

		void push(double key, int vertex) {
			if (size == keys.length) {
				keys = Arrays.copyOf(keys, 2 * size);
				vertices = Arrays.copyOf(vertices, 2 * size);
			}
			int hole = size++;
			while (hole > 0 && key < keys[(hole - 1) / 2]) {
				keys[hole] = keys[(hole - 1) / 2];
				vertices[hole] = vertices[(hole - 1) / 2];
				hole = (hole - 1) / 2;
			}
			keys[hole] = key;
			vertices[hole] = vertex;
		}

		int pop() {
			int top = vertices[0];
			double key = keys[--size];
			int vertex = vertices[size];
			int hole = 0;
			for (int child = 1; child < size; child = 2 * hole + 1) {
				if (child + 1 < size && keys[child + 1] < keys[child]) child++;
				if (key <= keys[child]) break;
				keys[hole] = keys[child];
				vertices[hole] = vertices[child];
				hole = child;
			}
			keys[hole] = key;
			vertices[hole] = vertex;
			return top;
		}
	}
}
