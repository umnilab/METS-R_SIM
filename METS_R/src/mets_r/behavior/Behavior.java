package mets_r.behavior;

/**
 * A decision rule for one kind of agent. Implementations keep no state: one
 * instance serves every worker thread, and per-agent values stay on the agent.
 */
public interface Behavior {
	/** Identifies the behavior in Data.properties and in messages. */
	String name();
}
