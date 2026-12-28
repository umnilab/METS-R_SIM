package mets_r.routing;

/**
 * A directed road or turn. Edge identity stays stable when travel times change.
 * Live model updates go through RouteContext so path caches are invalidated.
 */
public final class RoadEdge<V> {
	private final V source;
	private final V target;
	private volatile double weight;

	public RoadEdge(V source, V target, double weight) {
		this.source = source;
		this.target = target;
		this.weight = weight;
	}

	public V getSource() { return source; }
	public V getTarget() { return target; }
	public double getWeight() { return weight; }

	// RouteContext coordinates updates that also invalidate cached paths.
	void setWeight(double weight) { this.weight = weight; }
}
