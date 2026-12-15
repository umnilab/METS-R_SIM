package mets_r.routing;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Random;

import org.jgrapht.Graph;
import org.jgrapht.GraphPath;
import org.jgrapht.alg.shortestpath.BidirectionalDijkstraShortestPath;
import org.jgrapht.alg.shortestpath.DijkstraShortestPath;
import org.jgrapht.alg.shortestpath.YenKShortestPath;
import org.jgrapht.graph.EdgeReversedGraph;
import org.jgrapht.graph.MaskSubgraph;
import org.junit.jupiter.api.Test;

import mets_r.facility.Node;

class RoutingGraphTest {
	@Test
	void routingViewPreservesPathOrderAndLiveTopology() {
		var graph = new SimWeightedGraph<Node, RoadEdge<Node>>();
		Node[] nodes = new Node[25];
		for (int i = 0; i < nodes.length; i++) nodes[i] = new Node(i);
		var random = new Random(42);
		for (int i = 0; i < nodes.length; i++) {
			for (int j = 0; j < nodes.length; j++) {
				// A directed ring guarantees connectivity. Small weights create equal-cost paths.
				if (i != j && (j == (i + 1) % nodes.length || random.nextInt(8) == 0)) {
					assertTrue(graph.addEdge(new RoadEdge<>(nodes[i], nodes[j], 1 + random.nextInt(5))));
				}
			}
		}

		var view = graph.routingView();
		compareAll(graph, view, nodes);
		compareAll(new EdgeReversedGraph<>(graph), new EdgeReversedGraph<>(view), nodes);
		compareAll(new MaskSubgraph<>(graph, n -> false, e -> e.getTarget() == nodes[7]),
				new MaskSubgraph<>(view, n -> false, e -> e.getTarget() == nodes[7]), nodes);

		for (var edge : graph.edgeSet()) graph.setEdgeWeight(edge, edge.getWeight() * 1.7 + 0.25);
		compareAll(graph, view, nodes);
		for (int i = 0; i < 8; i++) {
			var expected = new YenKShortestPath<>(graph).getPaths(nodes[i], nodes[20], 3);
			var actual = new YenKShortestPath<>(view).getPaths(nodes[i], nodes[20], 3);
			assertEquals(expected.size(), actual.size());
			for (int j = 0; j < expected.size(); j++) comparePath(expected.get(j), actual.get(j));
		}
		assertNotNull(graph.removeEdge(nodes[0], nodes[1]));
		assertNull(view.getEdge(nodes[0], nodes[1]));
		compareAll(graph, view, nodes);
	}

	@Test
	void graphEndpointsTakePrecedenceOverEdgeMetadata() {
		var graph = new SimWeightedGraph<Node, RoadEdge<Node>>();
		Node a = new Node(0), b = new Node(1);
		graph.addVertex(a);
		graph.addVertex(b);
		var view = graph.routingView();
		var mismatched = new RoadEdge<>(new Node(2), new Node(3), 1);
		assertTrue(graph.addEdge(a, b, mismatched));
		assertSame(a, view.getEdgeSource(mismatched));
		assertSame(b, view.getEdgeTarget(mismatched));
		compareAll(graph, view, new Node[] { a, b });
	}

	@Test
	void routingUpdatesAffectTheSameGraphAndInvalidatePaths() {
		var graph = new SimWeightedGraph<Node, RoadEdge<Node>>();
		Node a = new Node(0), b = new Node(1), c = new Node(2);
		var direct = new RoadEdge<>(a, c, 1);
		graph.addEdge(direct);
		graph.addEdge(new RoadEdge<>(a, b, 1));
		graph.addEdge(new RoadEdge<>(b, c, 1));
		var routes = new VehicleRouting(graph);
		var search = new DijkstraShortestPath<>(graph.routingView());
		assertEquals(List.of(a, c), search.getPath(a, c).getVertexList());
		long version = VehicleRouting.getSharedGraphVersion();
		routes.setEdgeWeight(a, c, 3);
		assertTrue(VehicleRouting.getSharedGraphVersion() > version);
		assertEquals(3.0, graph.getEdgeWeight(direct));
		assertEquals(List.of(a, b, c), search.getPath(a, c).getVertexList());
		assertTrue(graph.removeVertex(b));
		assertEquals(List.of(a, c), search.getPath(a, c).getVertexList());
	}

	private static void compareAll(Graph<Node, RoadEdge<Node>> graph,
			Graph<Node, RoadEdge<Node>> view, Node[] nodes) {
		for (Node from : nodes) {
			var expected = new DijkstraShortestPath<>(graph).getPaths(from);
			var actual = new DijkstraShortestPath<>(view).getPaths(from);
			for (Node to : nodes) {
				comparePath(expected.getPath(to), actual.getPath(to));
				comparePath(new BidirectionalDijkstraShortestPath<>(graph).getPath(from, to),
						new BidirectionalDijkstraShortestPath<>(view).getPath(from, to));
			}
		}
	}

	private static void comparePath(GraphPath<Node, RoadEdge<Node>> expected,
			GraphPath<Node, RoadEdge<Node>> actual) {
		if (expected == null) {
			assertNull(actual);
			return;
		}
		assertNotNull(actual);
		assertEquals(expected.getEdgeList(), actual.getEdgeList());
		assertEquals(expected.getVertexList(), actual.getVertexList());
		assertEquals(expected.getWeight(), actual.getWeight());
	}
}
