package mets_r.facility;

import mets_r.ContextCreator;

/** Registers the nodes used to construct the routing graph. */
public class NodeContext extends FacilityContext<Node> {
	public NodeContext() {
		super("NodeContext");
		ContextCreator.logger.info("NodeContext creation");
	}
}
