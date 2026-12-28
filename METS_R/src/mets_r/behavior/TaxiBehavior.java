package mets_r.behavior;

import mets_r.facility.Zone;

/** Dispatch and relocation at a zone refresh. The controller can take over either decision independently. */
public interface TaxiBehavior extends Behavior {
	/** Matches waiting requests with zone.assignTaxi(...). Skipped if the control API owns dispatching. */
	void dispatch(Zone zone);

	/** Sends idle taxis elsewhere with zone.relocateTaxi(...). Skipped if the control API owns repositioning. */
	void relocate(Zone zone);
}
