package mets_r.behavior;

/**
 * A decision rule for one kind of agent. Implementations keep no state: one
 * instance serves every worker thread, and per-agent values stay on the agent.
 */
public interface Behavior {
	/** The setting in Data.properties that selects this behavior. */
	String name();
}
