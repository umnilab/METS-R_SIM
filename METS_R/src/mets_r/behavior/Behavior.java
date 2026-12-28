package mets_r.behavior;

/**
 * A decision rule shared across worker threads. Keep per-agent state on the agent
 * so that one model instance can serve the whole simulation.
 */
public interface Behavior {
	/** Identifies the behavior in Data.properties and in messages. */
	String name();
}
