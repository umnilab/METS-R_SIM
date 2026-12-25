package mets_r.routing;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.DoubleSupplier;
import java.util.function.Predicate;

import org.jgrapht.alg.shortestpath.YenKShortestPath;
import org.jgrapht.graph.MaskSubgraph;
import org.junit.jupiter.api.Test;

import mets_r.facility.Node;

class KShortestPathsTest {
	@Test
	void matchesJGraphTWhenCostsDiffer() {
		for (int seed = 0; seed < 6; seed++) {
			var random = new Random(seed);
			var graph = randomGraph(random, 14, () -> 1 + random.nextDouble());
			// With and without a restriction that closes about one road in five.
			Set<RoadEdge<Node>> closed = new HashSet<>();
			for (var edge : graph.edgeSet()) if (random.nextInt(5) == 0) closed.add(edge);
			for (Predicate<RoadEdge<Node>> hidden : List.<Predicate<RoadEdge<Node>>>of(edge -> false, closed::contains)) {
				var index = new IndexedRouting(graph.routingView(), 0);
				var reference = new YenKShortestPath<>(new MaskSubgraph<>(graph, node -> false, hidden));
				for (Node source : graph.vertexSet()) {
					for (Node target : graph.vertexSet()) {
						if (source == target) continue;
						var expected = reference.getPaths(source, target, 6);
						var actual = index.findPaths(source, target, 6, hidden);
						assertEquals(expected.size(), actual.size());
						for (int i = 0; i < expected.size(); i++) {
							assertEquals(expected.get(i).getEdgeList(), actual.get(i).edges());
							assertEquals(expected.get(i).getWeight(), actual.get(i).cost(), 1e-9);
						}
					}
				}
			}
		}
	}

	/** JGraphT 1.4.0 can miss a path or fail when costs are equal, so this compares with every path there is. */
	@Test
	void findsTheShortestPathsWhenCostsAreEqual() {
		var random = new Random(3);
		var graph = randomGraph(random, 11, () -> random.nextInt(4));
		var index = new IndexedRouting(graph.routingView(), 0);
		for (Node source : graph.vertexSet()) {
			for (Node target : graph.vertexSet()) {
				if (source == target) continue;
				var all = new ArrayList<Double>();
				collectCosts(graph, new ArrayList<>(List.of(source)), target, 0, all);
				Collections.sort(all);
				var found = index.findPaths(source, target, 8, null);
				assertEquals(all.subList(0, Math.min(8, all.size())), found.stream().map(KShortestPaths.Path::cost).toList());
				assertEquals(found.size(), found.stream().map(KShortestPaths.Path::edges).distinct().count());
				for (var path : found) {
					var visited = new ArrayList<Node>(List.of(source));
					for (var edge : path.edges()) {
						assertSame(visited.get(visited.size() - 1), graph.getEdgeSource(edge));
						assertFalse(visited.contains(graph.getEdgeTarget(edge)));
						visited.add(graph.getEdgeTarget(edge));
					}
					assertSame(target, visited.get(visited.size() - 1));
				}
			}
		}
	}

	private static void collectCosts(SimWeightedGraph<Node, RoadEdge<Node>> graph, List<Node> visited, Node target,
			double cost, List<Double> costs) {
		Node last = visited.get(visited.size() - 1);
		if (last == target) {
			costs.add(cost);
			return;
		}
		for (var edge : graph.outgoingEdgesOf(last)) {
			Node next = graph.getEdgeTarget(edge);
			if (visited.contains(next)) continue;
			visited.add(next);
			collectCosts(graph, visited, target, cost + edge.getWeight(), costs);
			visited.remove(visited.size() - 1);
		}
	}

	@Test
	void handlesTrivialRequests() {
		var graph = new SimWeightedGraph<Node, RoadEdge<Node>>();
		Node a = new Node(1), b = new Node(2);
		var ab = new RoadEdge<>(a, b, 2);
		graph.addEdge(ab);
		var index = new IndexedRouting(graph.routingView(), 0);
		assertEquals(List.of(), index.findPaths(b, a, 3, null));
		assertEquals(List.of(), index.findPaths(a, b, 0, null));
		assertEquals(List.of(), index.findPaths(a, b, 3, edge -> true));
		assertEquals(List.of(new KShortestPaths.Path(List.of(ab), 2)), index.findPaths(a, b, 3, null));
		assertEquals(List.of(new KShortestPaths.Path(List.of(), 0)), index.findPaths(a, a, 3, null));
		assertThrows(IllegalArgumentException.class, () -> index.findPaths(a, new Node(2), 3, null));
	}

	private static SimWeightedGraph<Node, RoadEdge<Node>> randomGraph(Random random, int size,
			DoubleSupplier weight) {
		var graph = new SimWeightedGraph<Node, RoadEdge<Node>>();
		var nodes = new Node[size];
		for (int i = 0; i < size; i++) graph.addVertex(nodes[i] = new Node(i % 5));
		for (int i = 0; i < size; i++) {
			for (int j = 0; j < size; j++) {
				if (i != j && random.nextInt(size) < 3) graph.addEdge(new RoadEdge<>(nodes[i], nodes[j], weight.getAsDouble()));
			}
		}
		return graph;
	}
}
