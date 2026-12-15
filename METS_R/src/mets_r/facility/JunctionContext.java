package mets_r.facility;

import org.locationtech.jts.geom.Coordinate;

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

	public Junction getJunctionWithCoordinates(Coordinate c) {
		for (Junction junc : getAll()) {
			if (junc.getCoord().equals(c))
				return junc;
		}
		ContextCreator.logger.error("JunctionContext: getJunctionWithCoordinates: error, junction not found. Coordinates: " + c.toString());
		return null;
	}
}
