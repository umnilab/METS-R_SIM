package mets_r.facility;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import mets_r.mobility.Vehicle;

/** Precomputed, directed SUMO right-of-way; no network search during admission. */
final class JunctionPriority {
    // --- Constants ---

    private static final double SAFETY_SECONDS = 2.0;
    private static final double LOOKBACK_METERS = 120.0;
    private static final int MAX_LOOKBACK_SEGMENTS = 8;
    private static final int MAX_APPROACHES = 64;

    // --- Build right-of-way rules ---

    private JunctionPriority() {}

    static void configure(Collection<ConnectorRoad> connectors) {
        Map<Integer, Map<Integer, Movement>> junctions = new HashMap<Integer, Map<Integer, Movement>>();
        Map<Integer, List<Movement>> incoming = new HashMap<Integer, List<Movement>>();
        for (ConnectorRoad connector : connectors) {
            for (ConnectorRoad.ConnectorPath path : connector.getPaths()) {
                path.priorityRule = Rule.EMPTY;
                Movement movement = new Movement(connector, path);
                incoming.computeIfAbsent(path.getTargetLane().getID(), id -> new ArrayList<Movement>())
                        .add(movement);
                if (path.getRequestIndex() >= 0) {
                    junctions.computeIfAbsent(connector.getIntersectionID(), id -> new HashMap<Integer, Movement>())
                            .put(path.getRequestIndex(), movement);
                }
            }
        }
        for (Map<Integer, Movement> junction : junctions.values()) {
            for (Movement entrant : junction.values()) {
                List<Movement> foes = new ArrayList<Movement>();
                List<Approach> approaches = new ArrayList<Approach>();
                boolean unsignalized = entrant.path.getTrafficLightID() == null
                        || entrant.path.getTrafficLightID().trim().isEmpty();
                for (Map.Entry<Integer, Movement> other : junction.entrySet()) {
                    if (other.getValue() == entrant) continue;
                    if (bit(entrant.path.getFoes(), other.getKey())
                            || bit(entrant.path.getResponse(), other.getKey())) foes.add(other.getValue());
                    if (unsignalized && bit(entrant.path.getResponse(), other.getKey())) {
                        Movement priority = other.getValue();
                        addApproaches(priority.path.getSourceLane(), priority.connector.getTargetRoad(),
                                0.0, 0, incoming, new HashSet<Integer>(), approaches);
                    }
                }
                if (!foes.isEmpty() || !approaches.isEmpty()) {
                    entrant.path.priorityRule = new Rule(foes, approaches);
                }
            }
        }
    }

    // SUMO request strings are bitsets with index zero at the RIGHT edge.
    static boolean bit(String bits, int index) {
        return bits != null && index >= 0 && index < bits.length()
                && bits.charAt(bits.length() - index - 1) == '1';
    }

    private static void addApproaches(Lane lane, Road nextRoad, double offset, int depth,
            Map<Integer, List<Movement>> incoming, Set<Integer> visited, List<Approach> result) {
        if (lane == null || offset > LOOKBACK_METERS || depth > MAX_LOOKBACK_SEGMENTS
                || result.size() >= MAX_APPROACHES || !visited.add(lane.getID())) return;
        result.add(new Approach(lane, nextRoad, offset));
        double upstreamOffset = offset + Math.max(0.0, lane.getLength());
        if (upstreamOffset > LOOKBACK_METERS) return;
        for (Movement predecessor : incoming.getOrDefault(lane.getID(), Collections.<Movement>emptyList())) {
            // Follow continuing priority traffic across short ring segments, not joining side roads.
            if (ConnectorRoad.movementPriorityForState(predecessor.path.getState())
                    != ConnectorRoad.MovementPriority.MAJOR) continue;
            Lane internal = predecessor.connector.getLane(predecessor.path);
            if (internal != null && result.size() < MAX_APPROACHES) {
                result.add(new Approach(internal, predecessor.connector.getTargetRoad(), upstreamOffset));
            }
            addApproaches(predecessor.path.getSourceLane(), predecessor.connector.getTargetRoad(),
                    upstreamOffset + Math.max(0.0, predecessor.connector.getPathLength(predecessor.path)),
                    depth + 1, incoming, visited, result);
        }
    }

    // --- Check approaching traffic ---

    static final class Rule {
        static final Rule EMPTY = new Rule(Collections.<Movement>emptyList(), Collections.<Approach>emptyList());
        final Movement[] foes;
        final Approach[] approaches;

        Rule(List<Movement> foes, List<Approach> approaches) {
            this.foes = foes.toArray(new Movement[foes.size()]);
            this.approaches = approaches.toArray(new Approach[approaches.size()]);
        }

        boolean canEnter(Vehicle vehicle, ConnectorRoad connector, ConnectorRoad.ConnectorPath path) {
            for (Movement foe : this.foes) {
                Lane occupied = foe.connector.getLane(foe.path);
                if (occupied != null && occupied.firstVehicle() != null) return false;
            }
            if (this.approaches.length == 0) return true;
            double speed = Math.max(0.0, vehicle.currentSpeed());
            double acceleration = vehicle.maxAcceleration();
            if (!Double.isFinite(acceleration) || acceleration < 0.5) acceleration = 0.5;
            double clearance = Math.max(0.0, connector.getPathLength(path)) + 1.2 * vehicle.length();
            double clearSeconds = travelSeconds(clearance, speed, acceleration,
                    Math.max(1.0, connector.getSpeedLimit())) + SAFETY_SECONDS;
            for (Approach approach : this.approaches) {
                Lane approachLane = approach.lane.get();
                Vehicle other = approachLane.firstVehicle();
                if (other == null || other == vehicle || other.getNextRoad() != approach.nextRoad) continue;
                double distance = approach.offset + Math.max(0.0, other.getDistanceToNextJunction());
                // Stationary traffic farther upstream can accelerate; a stopped front at the
                // conflict point still has priority. This avoids a zero-speed divide-by-zero.
                double otherAcceleration = other.maxAcceleration();
                if (!Double.isFinite(otherAcceleration) || otherAcceleration < 0.0) otherAcceleration = 0.0;
                double otherSpeed = Math.max(0.0, other.currentSpeed());
                // Observed overspeed traffic cannot be assumed to brake instantly to the limit.
                double arrivalSeconds = travelSeconds(distance, otherSpeed,
                        otherAcceleration, Math.max(otherSpeed, Math.max(1.0, approachLane.getSpeed())));
                if (arrivalSeconds <= clearSeconds) return false;
            }
            return true;
        }
    }

    static double travelSeconds(double distance, double speed, double acceleration, double limit) {
        if (distance <= 0.0) return 0.0;
        speed = Math.min(speed, limit);
        if (acceleration <= 1.0e-9) return speed > 1.0e-9 ? distance / speed : Double.POSITIVE_INFINITY;
        double acceleratingDistance = Math.max(0.0, (limit * limit - speed * speed) / (2.0 * acceleration));
        if (distance <= acceleratingDistance) {
            return (Math.sqrt(speed * speed + 2.0 * acceleration * distance) - speed) / acceleration;
        }
        return (limit - speed) / acceleration + (distance - acceleratingDistance) / limit;
    }

    // --- Precomputed movements and approaches ---

    private static final class Movement {
        final ConnectorRoad connector;
        final ConnectorRoad.ConnectorPath path;
        Movement(ConnectorRoad connector, ConnectorRoad.ConnectorPath path) {
            this.connector = connector;
            this.path = path;
        }
    }

    private static final class Approach {
        final LaneRef lane;
        final Road nextRoad;
        final double offset;
        Approach(Lane lane, Road nextRoad, double offset) {
            this.lane = LaneRef.of(lane);
            this.nextRoad = nextRoad;
            this.offset = offset;
        }
    }
}
