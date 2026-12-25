package mets_r.behavior;

import mets_r.facility.Zone;

/** How the taxis available in a zone are used. Both methods run for every zone at each zone refresh. */
public interface TaxiBehavior extends Behavior {
	/** Matches waiting requests with zone.assignTaxi(...). Skipped if the control API owns dispatching. */
	void dispatch(Zone zone);

	/** Sends idle taxis elsewhere with zone.relocateTaxi(...). Skipped if the control API owns repositioning. */
	void relocate(Zone zone);
}
