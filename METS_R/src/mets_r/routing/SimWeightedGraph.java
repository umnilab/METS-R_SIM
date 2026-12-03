package mets_r.routing;

import org.jgrapht.graph.*;

import repast.simphony.space.graph.RepastEdge;

@SuppressWarnings("serial")
public class SimWeightedGraph<V, E> extends DefaultDirectedWeightedGraph<V, E> {
	private boolean endpointsMatch = true;

	public SimWeightedGraph(Class<? extends E> edgeClass) {
		super(edgeClass);
	}

	org.jgrapht.Graph<V, E> routingView() {
		// Search algorithms obtain edges from this graph's adjacency sets. Repast
		// already stores their endpoints, so avoid JGraphT's duplicate map lookup.
		// Keep the public graph API (including membership validation) unchanged.
		return new GraphDelegator<V, E>(this) {
			@SuppressWarnings("unchecked")
			@Override public V getEdgeSource(E edge) {
				return endpointsMatch ? ((RepastEdge<V>) edge).getSource() : super.getEdgeSource(edge);
			}
			@SuppressWarnings("unchecked")
			@Override public V getEdgeTarget(E edge) {
				return endpointsMatch ? ((RepastEdge<V>) edge).getTarget() : super.getEdgeTarget(edge);
			}
		};
	}

	@Override
	public boolean addEdge(V source, V target, E edge) {
		boolean added = super.addEdge(source, target, edge);
		if (added) {
			RepastEdge<?> repast = (RepastEdge<?>) edge;
			// Nonstandard callers may attach an edge at different endpoints. Retain
			// ordinary graph lookup for that graph rather than change its meaning.
			this.endpointsMatch &= repast.getSource() == source && repast.getTarget() == target;
		}
		return added;
	}


	@SuppressWarnings("rawtypes")
	@Override
	public void setEdgeWeight(E e, double weight) {
		((RepastEdge) e).setWeight(weight);
	}

	@SuppressWarnings("rawtypes")
	@Override
	public double getEdgeWeight(E e) {
		// super.setEdgeWeight(e, weight);
		return ((RepastEdge) e).getWeight();
	}
}
