package mets_r.communication;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.locationtech.jts.geom.Coordinate;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.facility.ConnectorRoad;
import mets_r.facility.Lane;
import mets_r.facility.Road;
import mets_r.mobility.Vehicle;

/**
 * Deterministic map matching for external vehicle observations.
 *
 * <p>A supplied segment is authoritative: geometry is projected for internal
 * lane/path bookkeeping and diagnostics, but cannot veto the observation.
 * Without a supplied segment, callers provide the eligible control-domain
 * segments and geometry determines the best membership.</p>
 */
final class CoSimMapMatcher {
	// --- Constants ---

	private static final double EARTH_RADIUS_METERS = 6371008.8;
	private static final double MIN_LATERAL_TOLERANCE_METERS = 2.5;
	private static final double MAP_SLACK_METERS = 0.75;
	private static final double MAX_HEADING_ERROR_DEGREES = 100.0;
	private static final double ENDPOINT_TOLERANCE_METERS = 5.0;
	private static final double SCORE_EPSILON = 1.0e-9;

	// --- Matching by segment, route or coordinate ---

	private CoSimMapMatcher() {
	}

	static List<Match> candidates(Vehicle vehicle, Coordinate pose, double bearing,
			String segmentHint, Integer connectorPathHint) {
		if (!finitePose(pose) || !Double.isFinite(bearing)) {
			return Collections.emptyList();
		}
		Road hintedSegment = null;
		String normalizedHint = segmentHint == null ? null : segmentHint.trim();
		if (normalizedHint != null && !normalizedHint.isEmpty()) {
			hintedSegment = ContextCreator.getRoadContext().getQueryableRoad(normalizedHint);
			if (hintedSegment == null || hintedSegment.getControlType() != Road.COSIM) {
				return Collections.emptyList();
			}
		}

		ConnectorRoad.ConnectorPath hintedConnectorPath = null;
		if (connectorPathHint != null) {
			if (!(hintedSegment instanceof ConnectorRoad)) return Collections.emptyList();
			hintedConnectorPath = ((ConnectorRoad) hintedSegment)
					.getPathByID(connectorPathHint.intValue());
			if (hintedConnectorPath == null) return Collections.emptyList();
		} else if (hintedSegment instanceof ConnectorRoad && normalizedHint != null) {
			// An exact SUMO via-lane alias identifies one path even though it resolves
			// to the movement-level connector for ownership.
			hintedConnectorPath = ((ConnectorRoad) hintedSegment).getPath(normalizedHint);
		}
		Collection<Road> eligibleSegments = hintedSegment == null
				? ContextCreator.getRoadContext().getCoSimSegmentsSnapshot()
				: Collections.singletonList(hintedSegment);
		return collectCandidates(eligibleSegments, hintedSegment, null,
				hintedConnectorPath, pose, bearing, hintedSegment != null, true, vehicle);
	}

	/** Match an authoritative pose only against the supplied segment. */
	static List<Match> candidatesOnSegment(Vehicle vehicle, Coordinate pose, double bearing,
			Road segment, String segmentAlias, Integer laneIndex,
			Integer connectorPathHint) {
		if (!finitePose(pose) || !Double.isFinite(bearing) || segment == null) {
			return Collections.emptyList();
		}
		ConnectorRoad.ConnectorPath connectorPath = null;
		if (segment instanceof ConnectorRoad) {
			if (laneIndex != null) return Collections.emptyList();
			ConnectorRoad connector = (ConnectorRoad) segment;
			if (connectorPathHint != null) {
				connectorPath = connector.getPathByID(connectorPathHint.intValue());
				if (connectorPath == null) return Collections.emptyList();
			} else if (segmentAlias != null) {
				connectorPath = connector.getPath(segmentAlias.trim());
			}
		} else if (connectorPathHint != null) {
			return Collections.emptyList();
		}
		return collectCandidates(Collections.singletonList(segment), segment, laneIndex,
				connectorPath, pose, bearing, true, true, vehicle);
	}

	/** Match a front bumper only along the assigned route. A native connector
	 * entry keeps [source, target, ...], whereas an explicit entry can have
	 * [connector, target, ...]. Normalize the occupied segment before walking. */
	static Match onRoute(Vehicle vehicle, Coordinate pose, double bearing) {
		Road current = vehicle.getRoad();
		if (current == null || !finitePose(pose) || !Double.isFinite(bearing)) return null;
		List<Road> route = vehicle.getRoadPathSnapshot();
		if (route.isEmpty()) {
			route.add(current);
			if (vehicle.getNextRoad() != null) route.add(vehicle.getNextRoad());
		} else if (current instanceof ConnectorRoad
				&& route.get(0) == ((ConnectorRoad) current).getSourceRoad()) {
			route.set(0, current);
		}
		if (route.get(0) != current) return null;

		// Include the next crossing even on a sparse observation. Look farther
		// only for short links within the observed displacement, never through
		// unrelated junction branches or around an entire route loop.
		double budget = ContextCreator.getCityContext().getDistance(
				vehicle.getCurrentCoord(), pose) + lateralToleranceMeters();
		LinkedHashSet<Road> segments = new LinkedHashSet<>();
		segments.add(current);
		for (int i = 1; i < route.size() && budget >= 0; i++) {
			Road source = route.get(i - 1), target = route.get(i);
			if (source instanceof ConnectorRoad) {
				if (((ConnectorRoad) source).getTargetRoad() != target) break;
			} else {
				ConnectorRoad connector = ContextCreator.getRoadContext().getConnector(source, target);
				if (connector != null) {
					if (!segments.add(connector)) break;
					budget -= connector.getLength();
				} else if (!source.getDownStreamRoads().contains(target.getID())) break;
			}
			if (!segments.add(target)) break;
			budget -= target.getLength();
		}

		Match best = null;
		double margin = Math.max(0.0, GlobalVariables.COSIM_SEGMENT_HYSTERESIS);
		Set<Lane> reachable = new HashSet<>();
		if (!(current instanceof ConnectorRoad)) {
			int index = current.getLaneIndex(vehicle.getLane());
			if (index < 0) return null;
			// A lane change can put the next observation on either neighbour.
			for (int i = Math.max(0, index - 1); i <= Math.min(index + 1, current.getNumberOfLanes() - 1); i++) {
				reachable.add(current.getLane(i));
			}
		}
		for (Road segment : segments) {
			ConnectorRoad.ConnectorPath pinned = segment == current
					? vehicle.getCurrentConnectorPath() : null;
			Set<Lane> eligible = new HashSet<>();
			if (segment instanceof ConnectorRoad) {
				ConnectorRoad connector = (ConnectorRoad) segment;
				Set<Lane> exits = new HashSet<>();
				for (ConnectorRoad.ConnectorPath path : connector.getPaths()) {
					if (segment == current ? path != pinned : !reachable.contains(path.getSourceLane())) continue;
					if (path.getTargetLane() == null || connector.getLane(path) == null) continue;
					eligible.add(connector.getLane(path));
					exits.add(path.getTargetLane());
				}
				reachable = exits;
			} else {
				for (Lane lane : reachable) {
					if (lane.getRoad() == segment) eligible.add(lane);
					else for (Lane candidate : segment.getLanes()) {
						if (lane.getDownStreamLanes().contains(candidate.getID())) eligible.add(candidate);
					}
				}
				reachable = eligible;
			}
			if (eligible.isEmpty()) break;
			// No generic continuity bonus here. Its several-metre penalty
			// would delay a release or hide a short connector completely.
			List<Match> matches = collectCandidates(Collections.singleton(segment), segment,
					null, pinned, pose, bearing, false, true, null);
			Match match = null;
			for (Match candidate : matches) {
				if (eligible.contains(candidate.matchedLane())) {
					match = candidate;
					break;
				}
			}
			if (match == null) continue;
			if (segment != current) {
				Lane lane = match.matchedLane();
				double progress = lane.getLength() - match.downstreamDistance;
				// A clamped upstream projection isn't evidence of entry.
				if (progress <= SCORE_EPSILON) continue;
				if (best != null && progress <= Math.min(margin, lane.getLength() * 0.25)) continue;
			}
			if (best == null || match.score < best.score - SCORE_EPSILON
					|| best.downstreamDistance <= SCORE_EPSILON
						&& match.endpointOvershootMeters < best.endpointOvershootMeters) {
				best = match;
			}
			if (best.downstreamDistance > margin) break;
		}
		return best;
	}

	/** Match a coordinate-only Digital Twin observation against native segments. */
	static List<Match> nativeCandidates(Vehicle vehicle, Coordinate pose) {
		if (!finitePose(pose)) return Collections.emptyList();
		LinkedHashSet<Road> eligibleSegments = new LinkedHashSet<Road>();
		for (Road road : ContextCreator.getRoadContext().getAll()) {
			if (road != null && road.getControlType() != Road.COSIM) eligibleSegments.add(road);
		}
		for (ConnectorRoad connector : ContextCreator.getRoadContext().getAllConnectors()) {
			if (connector != null && connector.getControlType() != Road.COSIM) {
				eligibleSegments.add(connector);
			}
		}
		return collectCandidates(eligibleSegments, null, null, null,
				pose, Double.NaN, false, false, vehicle);
	}

	// --- Candidate generation and continuity ---

	private static List<Match> collectCandidates(Collection<Road> eligibleSegments,
			Road exactSegment, Integer laneIndex,
			ConnectorRoad.ConnectorPath connectorPath, Coordinate pose, double bearing,
			boolean authoritativeSegment, boolean useHeading, Vehicle vehicle) {
		ArrayList<Match> matches = new ArrayList<Match>();
		for (Road segment : eligibleSegments) {
			if (exactSegment != null && segment != exactSegment) continue;
			if (segment instanceof ConnectorRoad) {
				addConnectorCandidates(matches, vehicle, (ConnectorRoad) segment,
						pose, bearing, authoritativeSegment, connectorPath, useHeading);
			} else {
				addPhysicalRoadCandidates(matches, vehicle, segment, pose, bearing,
						authoritativeSegment, laneIndex, useHeading);
			}
		}
		matches.sort(new Comparator<Match>() {
			@Override
			public int compare(Match first, Match second) {
				int byScore = Double.compare(first.score, second.score);
				if (byScore != 0) return byScore;
				int bySegment = first.segment.getOrigID().compareTo(second.segment.getOrigID());
				if (bySegment != 0) return bySegment;
				return Integer.compare(first.laneSortKey(), second.laneSortKey());
			}
		});
		return Collections.unmodifiableList(matches);
	}

	private static void addPhysicalRoadCandidates(List<Match> matches, Vehicle vehicle,
			Road road, Coordinate pose, double bearing, boolean authoritativeSegment,
			Integer laneIndex, boolean useHeading) {
		for (Lane lane : road.getLanes()) {
			if (laneIndex != null && road.getLaneIndex(lane) != laneIndex.intValue()) continue;
			Projection projection = project(pose, lane.getCoords());
			if (projection == null
					|| !authoritativeSegment
							&& !usableProjection(projection, bearing, useHeading)) continue;
			double continuity = authoritativeSegment
					? 0.0 : continuityBonus(vehicle, road, lane, null);
			double headingError = useHeading ? headingError(bearing, projection.bearing) : 0.0;
			double score = projection.lateralDistanceMeters
					+ 0.03 * headingError
					+ continuity;
			matches.add(new Match(road, lane, null,
					lane.toLogicalDistance(projection.downstreamDistance),
					projection.lateralDistanceMeters, headingError,
					projection.endpointOvershootMeters, score));
		}
	}

	private static void addConnectorCandidates(List<Match> matches, Vehicle vehicle,
			ConnectorRoad connector, Coordinate pose, double bearing,
			boolean authoritativeSegment,
			ConnectorRoad.ConnectorPath hintedConnectorPath, boolean useHeading) {
		for (ConnectorRoad.ConnectorPath path : connector.getPaths()) {
			if (hintedConnectorPath != null && path != hintedConnectorPath) continue;
			// A geometry-only fallback connector is useful for visualization, but it
			// cannot provide the lane pair required for a safe state transition.
			if (path.getSourceLane() == null || path.getTargetLane() == null) continue;
			Projection projection = project(pose, path.getCenterLine());
			if (projection == null
					|| !authoritativeSegment
							&& !usableProjection(projection, bearing, useHeading)) continue;
			double continuity = authoritativeSegment
					? 0.0 : continuityBonus(vehicle, connector, null, path);
			double headingError = useHeading ? headingError(bearing, projection.bearing) : 0.0;
			double score = projection.lateralDistanceMeters
					+ 0.03 * headingError
					+ continuity;
			Lane connectorLane = connector.getLane(path);
			double downstreamDistance = connectorLane == null
					? projection.downstreamDistance
					: connectorLane.toLogicalDistance(projection.downstreamDistance);
			matches.add(new Match(connector, null, path, downstreamDistance,
					projection.lateralDistanceMeters, headingError,
					projection.endpointOvershootMeters, score));
		}
	}

	private static double continuityBonus(Vehicle vehicle, Road segment, Lane lane,
			ConnectorRoad.ConnectorPath path) {
		if (vehicle == null) return 0.0;
		if (segment == vehicle.getRoad()) {
			if (segment instanceof ConnectorRoad) {
				return path != null && path == vehicle.getCurrentConnectorPath()
						? -4.0 : -2.0;
			}
			return lane == vehicle.getLane() ? -4.0 : -2.0;
		}
		if (segment instanceof ConnectorRoad && path != null
				&& path.getSourceLane() == vehicle.getLane()) return -3.0;
		if (segment == vehicle.getNextRoad()) return -2.0;
		return 0.0;
	}

	// --- Projection and pose tolerances ---

	private static Projection project(Coordinate pose, List<Coordinate> line) {
		if (!finitePose(pose) || line == null || line.size() < 2) return null;
		double longitudeScale = EARTH_RADIUS_METERS
				* Math.cos(Math.toRadians(pose.y));
		double latitudeScale = EARTH_RADIUS_METERS;
		double[] segmentLengths = new double[line.size() - 1];
		double totalLength = 0.0;
		for (int i = 0; i < line.size() - 1; i++) {
			double[] start = local(line.get(i), pose, longitudeScale, latitudeScale);
			double[] end = local(line.get(i + 1), pose, longitudeScale, latitudeScale);
			double localLength = Math.hypot(end[0] - start[0], end[1] - start[1]);
			double networkLength = ContextCreator.cityContext == null
					? localLength : ContextCreator.cityContext.getDistance(
							line.get(i), line.get(i + 1));
			segmentLengths[i] = Double.isFinite(networkLength) && networkLength > 0.0
					? networkLength : localLength;
			totalLength += segmentLengths[i];
		}

		double bestLateral = Double.POSITIVE_INFINITY;
		double bestDownstream = Double.NaN;
		double bestBearing = Double.NaN;
		double bestOvershoot = Double.POSITIVE_INFINITY;
		double traversed = 0.0;
		for (int i = 0; i < line.size() - 1; i++) {
			double[] start = local(line.get(i), pose, longitudeScale, latitudeScale);
			double[] end = local(line.get(i + 1), pose, longitudeScale, latitudeScale);
			double dx = end[0] - start[0];
			double dy = end[1] - start[1];
			double length = segmentLengths[i];
			double localSquaredLength = dx * dx + dy * dy;
			if (length <= SCORE_EPSILON || localSquaredLength <= SCORE_EPSILON) continue;
			double raw = -(start[0] * dx + start[1] * dy) / localSquaredLength;
			double clamped = Math.max(0.0, Math.min(1.0, raw));
			double projectedX = start[0] + clamped * dx;
			double projectedY = start[1] + clamped * dy;
			double lateral = Math.hypot(projectedX, projectedY);
			double overshoot = raw < 0.0 ? -raw * length
					: raw > 1.0 ? (raw - 1.0) * length : 0.0;
			if (lateral + SCORE_EPSILON < bestLateral
					|| Math.abs(lateral - bestLateral) <= SCORE_EPSILON
							&& overshoot < bestOvershoot) {
				bestLateral = lateral;
				bestOvershoot = overshoot;
				bestDownstream = Math.max(0.0,
						totalLength - (traversed + clamped * length));
				bestBearing = normalizeBearing(Math.toDegrees(Math.atan2(dx, dy)));
			}
			traversed += length;
		}
		return Double.isFinite(bestDownstream)
				? new Projection(bestDownstream, bestLateral, bestBearing, bestOvershoot)
				: null;
	}

	private static boolean usableProjection(Projection projection, double observedBearing,
			boolean useHeading) {
		if (projection == null) return false;
		return projection.lateralDistanceMeters <= lateralToleranceMeters()
				&& projection.endpointOvershootMeters <= ENDPOINT_TOLERANCE_METERS
				&& (!useHeading || headingError(observedBearing, projection.bearing)
						<= MAX_HEADING_ERROR_DEGREES);
	}

	private static double lateralToleranceMeters() {
		return Math.max(MIN_LATERAL_TOLERANCE_METERS,
				Math.max(0.0, GlobalVariables.LANE_WIDTH) * 0.5 + MAP_SLACK_METERS);
	}

	private static double[] local(Coordinate coordinate, Coordinate anchor,
			double longitudeScale, double latitudeScale) {
		return new double[] {
				Math.toRadians(coordinate.x - anchor.x) * longitudeScale,
				Math.toRadians(coordinate.y - anchor.y) * latitudeScale
		};
	}

	private static boolean finitePose(Coordinate pose) {
		return pose != null && Double.isFinite(pose.x) && Double.isFinite(pose.y)
				&& Double.isFinite(pose.z);
	}

	private static double headingError(double first, double second) {
		double difference = Math.abs(normalizeBearing(first) - normalizeBearing(second));
		return difference > 180.0 ? 360.0 - difference : difference;
	}

	private static double normalizeBearing(double bearing) {
		double result = bearing % 360.0;
		return result < 0.0 ? result + 360.0 : result;
	}

	// --- Overlap with existing and planned vehicle poses ---

	static boolean overlapsAnyVehicle(Vehicle subject, Coordinate pose, double bearing,
			List<PlannedPose> alreadyAccepted) {
		if (!finitePose(pose)) return true;
		Set<Vehicle> visited = new HashSet<Vehicle>();
		for (Road road : ContextCreator.getRoadContext().getAll()) {
			Vehicle vehicle = road.firstVehicle();
			while (vehicle != null && visited.add(vehicle)) {
				Vehicle next = vehicle.macroTrailing();
				if (vehicle != subject && overlaps(subject, pose, bearing,
						vehicle, vehicle.getCurrentCoord(), vehicle.getBearing())) return true;
				vehicle = next;
			}
		}
		for (ConnectorRoad connector : ContextCreator.getRoadContext().getAllConnectors()) {
			for (Vehicle vehicle : connector.getActiveVehiclesSnapshot()) {
				if (!visited.add(vehicle) || vehicle == subject) continue;
				if (overlaps(subject, pose, bearing,
						vehicle, vehicle.getCurrentCoord(), vehicle.getBearing())) return true;
			}
		}
		if (alreadyAccepted != null) {
			for (PlannedPose planned : alreadyAccepted) {
				if (planned.vehicle == subject) continue;
				if (overlaps(subject, pose, bearing, planned.vehicle,
						planned.pose, planned.bearing)) return true;
			}
		}
		return false;
	}

	private static boolean overlaps(Vehicle first, Coordinate firstPose, double firstBearing,
			Vehicle second, Coordinate secondPose, double secondBearing) {
		if (first == null || second == null || !finitePose(firstPose)
				|| !finitePose(secondPose)) return false;
		double longitudeScale = EARTH_RADIUS_METERS
				* Math.cos(Math.toRadians(firstPose.y));
		double latitudeScale = EARTH_RADIUS_METERS;
		double[] secondLocal = local(secondPose, firstPose, longitudeScale, latitudeScale);
		double width = Math.max(0.1, GlobalVariables.DEFAULT_VEHICLE_WIDTH) + 0.02;
		return ConnectorRoad.footprintsOverlap(0.0, 0.0, firstBearing,
				first.length(), width, secondLocal[0], secondLocal[1], secondBearing,
				second.length(), width);
	}

	// --- Match results and intermediate geometry ---

	static final class Match {
		final Road segment;
		final Lane lane;
		final ConnectorRoad.ConnectorPath connectorPath;
		final double downstreamDistance;
		final double lateralDistanceMeters;
		final double headingErrorDegrees;
		final double endpointOvershootMeters;
		final double score;

		Match(Road segment, Lane lane, ConnectorRoad.ConnectorPath connectorPath,
				double downstreamDistance, double lateralDistanceMeters,
				double headingErrorDegrees, double endpointOvershootMeters, double score) {
			this.segment = segment;
			this.lane = lane;
			this.connectorPath = connectorPath;
			this.downstreamDistance = downstreamDistance;
			this.lateralDistanceMeters = lateralDistanceMeters;
			this.headingErrorDegrees = headingErrorDegrees;
			this.endpointOvershootMeters = endpointOvershootMeters;
			this.score = score;
		}

		boolean isConnector() {
			return this.segment instanceof ConnectorRoad;
		}

		Lane matchedLane() {
			return isConnector() ? ((ConnectorRoad) segment).getLane(connectorPath) : lane;
		}

		int laneSortKey() {
			if (this.lane != null) return this.lane.getID();
			if (this.connectorPath != null && this.connectorPath.getTargetLane() != null) {
				return this.connectorPath.getTargetLane().getID();
			}
			return Integer.MAX_VALUE;
		}
	}

	static final class PlannedPose {
		final Vehicle vehicle;
		final Coordinate pose;
		final double bearing;

		PlannedPose(Vehicle vehicle, Coordinate pose, double bearing) {
			this.vehicle = vehicle;
			this.pose = new Coordinate(pose);
			this.bearing = bearing;
		}
	}

	private static final class Projection {
		final double downstreamDistance;
		final double lateralDistanceMeters;
		final double bearing;
		final double endpointOvershootMeters;

		Projection(double downstreamDistance, double lateralDistanceMeters,
				double bearing, double endpointOvershootMeters) {
			this.downstreamDistance = downstreamDistance;
			this.lateralDistanceMeters = lateralDistanceMeters;
			this.bearing = bearing;
			this.endpointOvershootMeters = endpointOvershootMeters;
		}
	}
}
