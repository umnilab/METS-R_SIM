package mets_r.facility;

import java.util.ArrayList;
import java.util.List;

import org.locationtech.jts.geom.Coordinate;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.spatial.ShapefileRows;

/** Loads demand zones and keeps hub IDs available for trip generation. */
public class ZoneContext extends FacilityContext<Zone> {
	public List<Integer> HUB_INDEXES = new ArrayList<>();
	// Zone 0 is reserved for scenarios without explicit zones.
	public int ZONE_NUM = 1;

	public ZoneContext() {
		super("ZoneContext");
		ShapefileRows.read(GlobalVariables.ZONES_SHAPEFILE, GlobalVariables.ZONES_CSV, 4,
				(id, geometry, fields) -> {
					Zone zone = new Zone(id, (int) Math.round(Double.parseDouble(fields[2])),
							Integer.parseInt(fields[3]));
					Coordinate centroid = geometry.getCentroid().getCoordinate();
					centroid.z = 0.0;
					zone.setCoord(centroid);
					put(id, zone);
					getGeography().move(zone, geometry);
					if (zone.getZoneType() == Zone.HUB) HUB_INDEXES.add(id);
				});
		ZONE_NUM = size() + 1;
		ContextCreator.logger.info("Zones generated: " + size());
	}
}
