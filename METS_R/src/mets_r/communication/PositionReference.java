package mets_r.communication;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.locationtech.jts.geom.Coordinate;

import mets_r.mobility.Vehicle;

/** API reference point on a rigid vehicle. Simulation state always uses its front. */
public enum PositionReference {
	FRONT("frontBumper", 0.0), CENTER("center", 0.5), REAR("rearBumper", 1.0);

	/** Negotiated at connection time so clients can reject unsupported references. */
	public static final List<String> WIRE_VALUES = java.util.Arrays.stream(values())
			.map(ref -> ref.name).toList();

	final String name;
	private final double fraction;

	PositionReference(String name, double fraction) {
		this.name = name;
		this.fraction = fraction;
	}

	static final class Invalid extends IllegalArgumentException {
		private static final long serialVersionUID = 1L;

		Invalid(String message) {
			super(message);
		}
	}

	static PositionReference parse(Object value) {
		if (value == null) return FRONT;
		for (PositionReference ref : values()) {
			if (ref.name.equals(value)) return ref;
		}
		throw new Invalid("pos_ref must be frontBumper, center or rearBumper");
	}

	static PositionReference of(Map<?, ?> message, String perVehicle) {
		return parse(perVehicle == null ? message.get("pos_ref") : perVehicle);
	}

	/** Flat ID arrays use a scalar or a parallel list. Validate before advancing time. */
	static List<PositionReference> batch(Map<?, ?> message, int count) {
		Object value = message.get("pos_ref");
		if (!(value instanceof List<?> list)) return Collections.nCopies(count, parse(value));
		if (list.size() != count) throw new Invalid("pos_ref must match the ID count");
		List<PositionReference> refs = new ArrayList<>(count);
		for (Object item : list) refs.add(parse(item));
		return refs;
	}

	double offset(Vehicle vehicle) {
		return fraction * vehicle.length();
	}

	Coordinate coordinate(Vehicle vehicle) {
		return switch (this) {
			case FRONT -> vehicle.getFrontCoord();
			case CENTER -> vehicle.getCenterCoord();
			case REAR -> vehicle.getRearCoord();
		};
	}

	Coordinate front(Coordinate point, double bearing, double length, double slope) {
		return Vehicle.offsetAlongBody(point, bearing, slope, fraction * length);
	}
}
