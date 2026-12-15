package mets_r.facility;

import org.locationtech.jts.geom.Coordinate;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.spatial.ShapefileRows;

/**
 * Initializing charging facilities
 * @author Zengxiang Lei
 */
public class ChargingStationContext extends FacilityContext<ChargingStation> {
	private int numL2;
	private int numL3;
	private int numBusCharger;

	public ChargingStationContext() {
		super("ChargingStationContext");
		ShapefileRows.read(GlobalVariables.CHARGER_SHAPEFILE, GlobalVariables.CHARGER_CSV, 6,
				(row, geometry, fields) -> {
					// Charging stations use negative IDs, starting at -1.
					int id = -row;
					ChargingStation station = new ChargingStation(id,
							(int) Math.round(Double.parseDouble(fields[3])),
							(int) Math.round(Double.parseDouble(fields[4])),
							(int) Math.round(Double.parseDouble(fields[5])),
							fields.length >= 8 ? Double.parseDouble(fields[6]) : GlobalVariables.CHARGING_FEE_L2,
							fields.length >= 8 ? Double.parseDouble(fields[7]) : GlobalVariables.CHARGING_FEE_DCFC);
					numL2 += station.numCharger(ChargingStation.L2);
					numL3 += station.numCharger(ChargingStation.L3);
					numBusCharger += station.numCharger(ChargingStation.BUS);
					Coordinate centroid = geometry.getCentroid().getCoordinate();
					if (Double.isNaN(centroid.z)) centroid.z = 0.0;
					station.setCoord(centroid);
					put(id, station);
					getGeography().move(station, geometry);
				});
		ContextCreator.logger.info("Charging stations generated: " + size());
	}

	public int numCharger(int chargerType) {
		return switch (chargerType) {
			case ChargingStation.L2 -> numL2;
			case ChargingStation.L3 -> numL3;
			case ChargingStation.BUS -> numBusCharger;
			default -> 0;
		};
	}
}
