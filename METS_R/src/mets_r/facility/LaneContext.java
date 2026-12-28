package mets_r.facility;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Geometry;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.data.input.SumoXML;
import mets_r.spatial.ShapefileRows;
import mets_r.spatial.Geography;

/** Loads lane geometry and keeps lane replacements consistent across the road and spatial indexes. */
public class LaneContext extends FacilityContext<Lane> {
	// --- Loading lanes ---

	public LaneContext() {
		super("LaneContext");
		String fileName = GlobalVariables.NETWORK_FILE.isEmpty()
				? GlobalVariables.LANES_CSV : GlobalVariables.NETWORK_FILE;
		if (fileName.endsWith(".csv")) {
			ShapefileRows.read(GlobalVariables.LANES_SHAPEFILE, fileName, 5, (row, geometry, fields) -> {
				Lane lane = setAttribute(new Lane(Integer.parseInt(fields[0])), fields);
				lane.setCoords(geometry.getCoordinates());
				put(lane.getID(), lane);
				getGeography().move(lane, geometry);
			});
		} else {
			SumoXML sxml = SumoXML.getData(fileName);
			GeometryFactory geomFac = new GeometryFactory();
			for (Lane l : sxml.getLane().values()) {
				this.put(l.getID(), l);
				getGeography().move(l, geomFac.createLineString(l.getCoords().toArray(new Coordinate[l.getCoords().size()])));
			}
		}
	}

	/** CSV columns after the road ID list up to three downstream lanes. Zero indicates an unused slot. */
	public Lane setAttribute(Lane l, String[] att) {
		l.setRoad(Integer.parseInt(att[1]));
		if(Integer.parseInt(att[2])!=0)
			l.addDownStreamLane(Integer.parseInt(att[2]));
		if(Integer.parseInt(att[3])!=0)
			l.addDownStreamLane(Integer.parseInt(att[3]));
		if(Integer.parseInt(att[4])!=0)
			l.addDownStreamLane(Integer.parseInt(att[4]));
		return l;
	}

	// --- Changes to the live network ---

	/**
	 * Convert an existing physical lane at a scheduler barrier. No vehicle is removed,
	 * admitted, or moved: its owning road slot and registries change while occupancy
	 * and random state are transferred verbatim. LaneRef readers resolve that slot on
	 * demand. Connector lanes have their own subclass and are excluded.
	 */
	public synchronized AccessControlledLane convertToAccessControlled(int laneID) {
		Lane previous = get(laneID);
		if (previous == null) throw new IllegalArgumentException("Unknown lane: " + laneID);
		if (previous instanceof AccessControlledLane) return (AccessControlledLane) previous;
		if (previous.getClass() != Lane.class) {
			throw new IllegalArgumentException("Only physical Lane instances can be converted: " + laneID);
		}
		Road road = previous.getRoad();
		if (road == null || road instanceof ConnectorRoad || !road.getLanes().contains(previous)) {
			throw new IllegalArgumentException("Lane does not belong to a physical road: " + laneID);
		}
		Geography<Lane> geography = ContextCreator.getLaneGeography();
		Geometry geometry = geography == null ? null : geography.getGeometry(previous);
		AccessControlledLane replacement = new AccessControlledLane(previous);
		road.replaceLaneReference(previous, replacement);
		super.remove(laneID);
		put(laneID, replacement);
		if (geography != null && geometry != null) geography.move(replacement, geometry);
		if (SumoXML.data != null && SumoXML.data.getLane().get(laneID) == previous) {
			SumoXML.data.getLane().put(laneID, replacement);
		}
		return replacement;
	}

	@Override public void remove(int laneID) {
		LaneAccessControl.remove(laneID);
		super.remove(laneID);
	}
}
