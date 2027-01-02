package mets_r.routing;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.jgrapht.alg.shortestpath.BidirectionalDijkstraShortestPath;
import org.jgrapht.alg.shortestpath.DijkstraShortestPath;
import org.junit.jupiter.api.Test;

import mets_r.facility.Node;

class IndexedRoutingTest {
	@Test
	void matchesJGraphTForDirectedGraphsWithTiesAndDisconnectedVertices() {
		for (int seed = 0; seed < 8; seed++) {
			var graph = randomGraph(seed, 24);
			var index = new IndexedRouting(graph.routingView(), 0);
			var reference = new BidirectionalDijkstraShortestPath<>(graph);
			for (Node source : graph.vertexSet()) {
				for (Node target : graph.vertexSet()) {
					var expected = reference.getPath(source, target);
					if (index.hasPathViaPivot(source, target)) assertNotNull(expected);
					assertEquals(expected == null ? null : expected.getEdgeList(), index.findPath(source, target));
				}
			}
		}
	}

	@Test
	void respectsGraphEndpointsAndReusesIndexAcrossWeightChanges() {
		var graph = new SimWeightedGraph<Node, RoadEdge<Node>>();
		Node a = new Node(1), b = new Node(2), c = new Node(3), d = new Node(4);
		var ab = new RoadEdge<>(a, b, 1);
		var bd = new RoadEdge<>(b, d, 1);
		var ac = new RoadEdge<>(a, c, 1);
		var cd = new RoadEdge<>(new Node(-1), new Node(-2), 1);
		graph.addEdge(ab);
		graph.addEdge(bd);
		graph.addEdge(ac);
		graph.addEdge(c, d, cd);
		var index = new IndexedRouting(graph.routingView(), 0);
		assertEquals(new BidirectionalDijkstraShortestPath<>(graph).getPath(a, d).getEdgeList(),
				index.findPath(a, d));
		assertTrue(index.hasPathViaPivot(a, d));
		assertFalse(index.hasPathViaPivot(d, a));
		assertNull(index.findPath(d, a));
		assertEquals(List.of(), index.findPath(b, b));
		assertThrows(IllegalArgumentException.class, () -> index.findPath(a, new Node(4)));
		graph.setEdgeWeight(ab, 2);
		assertEquals(List.of(ac, cd), index.findPath(a, d));
		graph.setEdgeWeight(cd, 3);
		assertEquals(List.of(ab, bd), index.findPath(a, d));
	}

	@Test
	void routingViewAndIndexTrackWeightChangesAndSameSizeTopologyChanges() {
		var graph = new SimWeightedGraph<Node, RoadEdge<Node>>();
		Node a = new Node(1), b = new Node(2), c = new Node(3), d = new Node(4);
		var direct = new RoadEdge<>(a, c, 1);
		var ab = new RoadEdge<>(a, b, 1);
		var bc = new RoadEdge<>(b, c, 1);
		graph.addEdge(direct);
		graph.addEdge(ab);
		graph.addEdge(bc);
		var routing = new VehicleRouting(graph);
		var search = new DijkstraShortestPath<>(graph.routingView());
		assertEquals(List.of(a, c), search.getPath(a, c).getVertexList());
		assertEquals(List.of(direct), route(routing, a, c));

		long version = VehicleRouting.getSharedGraphVersion();
		routing.setEdgeWeight(a, c, 4);
		assertTrue(VehicleRouting.getSharedGraphVersion() > version);
		assertEquals(4.0, graph.getEdgeWeight(direct));
		assertEquals(List.of(a, b, c), search.getPath(a, c).getVertexList());
		assertEquals(List.of(ab, bc), route(routing, a, c));

		// Replace the detour without changing either the vertex count or the edge count.
		var ad = new RoadEdge<>(a, d, 1);
		var dc = new RoadEdge<>(d, c, 1);
		VehicleRouting.updateTopology(() -> {
			assertTrue(graph.removeVertex(b));
			graph.addEdge(ad);
			graph.addEdge(dc);
		});
		assertEquals(List.of(a, d, c), search.getPath(a, c).getVertexList());
		assertEquals(List.of(ad, dc), route(routing, a, c));
		VehicleRouting.updateTopology(() -> graph.removeVertex(d));
		assertEquals(List.of(a, c), search.getPath(a, c).getVertexList());
		assertEquals(List.of(direct), route(routing, a, c));
		VehicleRouting.updateTopology(() -> graph.removeEdge(direct));
		assertNull(search.getPath(a, c));
		assertNull(route(routing, a, c));
	}

	@Test
	void concurrentReadersReturnIndependentPaths() throws Exception {
		var graph = randomGraph(42, 140);
		var nodes = graph.vertexSet().toArray(Node[]::new);
		var reference = new BidirectionalDijkstraShortestPath<>(graph);
		var expected = new ArrayList<List<RoadEdge<Node>>>();
		for (int i = 0; i < nodes.length; i++) {
			var path = reference.getPath(nodes[i], nodes[nodes.length - 1 - i]);
			expected.add(path == null ? null : path.getEdgeList());
		}
		var routing = new VehicleRouting(graph);
		try (var workers = Executors.newFixedThreadPool(8)) {
			var results = new ArrayList<Future<?>>();
			for (int j = 0; j < 16; j++) {
				int offset = j;
				results.add(workers.submit(() -> {
					for (int k = 0; k < nodes.length; k++) {
						int i = (k + offset) % nodes.length;
						assertEquals(expected.get(i), route(routing, nodes[i], nodes[nodes.length - 1 - i]));
					}
				}));
			}
			for (var result : results) result.get();
		}
	}

	private static List<RoadEdge<Node>> route(VehicleRouting routing, Node source, Node target) {
		return VehicleRouting.withSharedGraphReadLock(
				() -> routing.deterministicPathEdges(source, target, 0, null, false));
	}

	private static SimWeightedGraph<Node, RoadEdge<Node>> randomGraph(int seed, int size) {
		var random = new Random(seed);
		var graph = new SimWeightedGraph<Node, RoadEdge<Node>>();
		var nodes = new Node[size];
		for (int i = 0; i < size; i++) {
			// Node IDs need not be dense or unique.
			nodes[i] = new Node(i % 7 - 3);
			graph.addVertex(nodes[i]);
		}
		// Leave the final vertex isolated. Zero weights, self loops and repeated
		// costs exercise tie-breaking and fractional weights test roundoff.
		for (int i = 0; i < size - 1; i++) {
			for (int j = 0; j < size - 1; j++) {
				if (random.nextInt(size) < 5) {
					double weight = random.nextInt(5) / (seed % 2 == 0 ? 1.0 : 3.0);
					graph.addEdge(new RoadEdge<>(nodes[i], nodes[j], weight));
				}
			}
		}
		return graph;
	}
}
