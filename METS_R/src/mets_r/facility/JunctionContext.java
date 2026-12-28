package mets_r.facility;

import mets_r.ContextCreator;

/** Registry and spatial index for junctions. Adapted from A-RESCUE. */
public class JunctionContext extends FacilityContext<Junction> {

	public JunctionContext() {

		super("JunctionContext");
		ContextCreator.logger.info("JunctionContext creation");

	}

}
