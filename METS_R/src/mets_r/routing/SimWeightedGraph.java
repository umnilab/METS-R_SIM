package mets_r.routing;

import org.jgrapht.Graph;
import org.jgrapht.graph.DefaultDirectedWeightedGraph;
import org.jgrapht.graph.GraphDelegator;

/** A directed graph whose road and turn edges carry their current routing weights. */
@SuppressWarnings("serial")
public class SimWeightedGraph<V, E extends RoadEdge<V>> extends DefaultDirectedWeightedGraph<V, E> {
	private boolean endpointsMatch = true;

	public SimWeightedGraph() {
		super(null, null);
	}

	/** Register endpoints as roads are loaded or added at runtime. */
	public boolean addEdge(E edge) {
		addVertex(edge.getSource());
		addVertex(edge.getTarget());
		return addEdge(edge.getSource(), edge.getTarget(), edge);
	}

	@Override
	public boolean addEdge(V source, V target, E edge) {
		boolean added = super.addEdge(source, target, edge);
		if (added) {
			// Nonstandard callers may attach an edge at different endpoints. Retain
			// ordinary graph lookup for that graph.
			this.endpointsMatch &= edge.getSource() == source && edge.getTarget() == target;
		}
		return added;
	}

	@Override
	public void setEdgeWeight(E e, double weight) {
		e.setWeight(weight);
	}

	@Override
	public double getEdgeWeight(E e) {
		return e.getWeight();
	}

	/** Read endpoints directly while they agree with those registered in the graph. */
	Graph<V, E> routingView() {
		// Search algorithms obtain edges from this graph's adjacency sets. Each
		// edge stores its endpoints, so avoid JGraphT's duplicate map lookup.
		// Keep the public graph API (including membership validation) unchanged.
		return new GraphDelegator<V, E>(this) {
			@Override public V getEdgeSource(E edge) {
				return endpointsMatch ? edge.getSource() : super.getEdgeSource(edge);
			}
			@Override public V getEdgeTarget(E edge) {
				return endpointsMatch ? edge.getTarget() : super.getEdgeTarget(edge);
			}
		};
	}
}
