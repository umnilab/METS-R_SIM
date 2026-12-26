package mets_r.facility;


import mets_r.ContextCreator;

/**
 * Inherit from A-RESCUE
 * 
 * Context which holds junction objects
 * 
 * @author Nick Malleson
 */

public class JunctionContext extends FacilityContext<Junction> {

	public JunctionContext() {

		super("JunctionContext");
		ContextCreator.logger.info("JunctionContext creation");

	}

}
