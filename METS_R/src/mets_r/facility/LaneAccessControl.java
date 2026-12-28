package mets_r.facility;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;

import com.google.gson.Gson;
import mets_r.ContextCreator;
import mets_r.GlobalVariables;

/** Boundary-driven lane permissions. Mutations run only while road workers are quiescent. */
public final class LaneAccessControl {
    // --- Constants ---

    public static final int PRIVATE_GV = 1, PRIVATE_EV = 2, TAXI = 4, BUS = 8, MICROTRANSIT = 16;
    public static final int ALL = PRIVATE_GV | PRIVATE_EV | TAXI | BUS | MICROTRANSIT;
    private static final Map<Integer, LaneRef> lanes = new LinkedHashMap<Integer, LaneRef>();
    private static final PriorityQueue<Boundary> boundaries = new PriorityQueue<Boundary>();

    // --- Private fields ---

    private static volatile long epoch;
    private static volatile boolean restricted;
    private static int lastTick = Integer.MIN_VALUE;

    // --- Current access state ---

    private LaneAccessControl() { }
    public static long getEpoch() { return epoch; }
    public static boolean hasRestrictions() { return restricted; }

    public static synchronized List<AccessControlledLane> getControlledLanes() {
        ArrayList<AccessControlledLane> result = new ArrayList<AccessControlledLane>(lanes.size());
        for (LaneRef lane : lanes.values()) result.add(controlled(lane));
        return Collections.unmodifiableList(result);
    }

    private static AccessControlledLane controlled(LaneRef lane) {
        return (AccessControlledLane) lane.get();
    }

    // --- Configuration files and lane lookup ---

    /** Optional startup file; parse and validate the whole file before changing any lane. */
    public static void loadConfiguredFile(int tick) {
        // SUMO caches lane instances across network rebuilds. Runtime API rules must
        // not leak into the next run when the optional configuration file is absent.
        for (Lane lane : ContextCreator.getLaneContext().getAll()) {
            if (lane instanceof AccessControlledLane) {
                ((AccessControlledLane) lane).installRules(ALL, Collections.emptyList(), tick);
            }
        }
        rebuild(ContextCreator.getLaneContext().getAll(), tick);
        String path = GlobalVariables.config.getProperty("LANE_ACCESS_FILE", "").trim();
        try {
            loadFromFile(path, tick);
        } catch (IOException failure) {
            throw new IllegalArgumentException("Cannot read LANE_ACCESS_FILE: " + path, failure);
        }
    }

    public static void loadFromFile(String path, int tick) throws IOException {
        if (path == null || path.trim().isEmpty()) return;
        PolicyConfig[] configs;
        try (Reader reader = Files.newBufferedReader(Paths.get(path.trim()), StandardCharsets.UTF_8)) {
            configs = new Gson().fromJson(reader, PolicyConfig[].class);
        }
        if (configs == null) throw new IllegalArgumentException("Lane access file must contain a JSON array");
        Map<Integer, PreparedPolicy> prepared = new LinkedHashMap<Integer, PreparedPolicy>();
        for (PolicyConfig config : configs) {
            PreparedPolicy policy = new PreparedPolicy(resolveLane(config),
                    maskForNames(config.defaultAllowedVehicles), rulesFromConfig(config));
            if (prepared.put(policy.lane.getID(), policy) != null) {
                throw new IllegalArgumentException("Duplicate lane access configuration: " + policy.lane.getID());
            }
        }
        validateBatch(prepared);
        for (PreparedPolicy policy : prepared.values()) install(policy, tick);
    }

    /** Shared file/control payload. An empty rules list installs only the default permission. */
    public static final class PolicyConfig {
        public Integer laneId;
        public String laneOrigId;
        public List<String> defaultAllowedVehicles;
        public List<RuleConfig> rules;
    }

    public static final class RuleConfig {
        public Integer beginTick;
        public Integer endTick;
        public List<String> allowedVehicles;
    }

    private static List<AccessControlledLane.Rule> rulesFromConfig(PolicyConfig config) {
        if (config == null) throw new IllegalArgumentException("Lane access configuration is required");
        ArrayList<AccessControlledLane.Rule> rules = new ArrayList<AccessControlledLane.Rule>();
        if (config.rules != null) for (RuleConfig rule : config.rules) {
            if (rule == null || rule.beginTick == null || rule.endTick == null) {
                throw new IllegalArgumentException("Each access rule requires beginTick and endTick");
            }
            rules.add(new AccessControlledLane.Rule(rule.beginTick, rule.endTick, maskForNames(rule.allowedVehicles)));
        }
        return AccessControlledLane.validatedRules(maskForNames(config.defaultAllowedVehicles), rules);
    }

    public static Lane resolveLane(PolicyConfig config) {
        if (config == null || (config.laneId == null) == (config.laneOrigId == null)) {
            throw new IllegalArgumentException("Provide exactly one of laneId or laneOrigId");
        }
        Lane lane = null;
        if (config.laneId != null) lane = ContextCreator.getLaneContext().get(config.laneId);
        else for (Lane candidate : ContextCreator.getLaneContext().getAll()) {
            if (config.laneOrigId.equals(candidate.getOrigID())) { lane = candidate; break; }
        }
        if (lane == null) throw new IllegalArgumentException("Unknown lane: "
                + (config.laneId != null ? config.laneId : config.laneOrigId));
        if (!(lane instanceof AccessControlledLane) && lane.getClass() != Lane.class) {
            throw new IllegalArgumentException("Only physical lanes support access rules");
        }
        return lane;
    }

    // --- Policy validation and installation ---

    public static AccessControlledLane configure(PolicyConfig config, int tick) {
        List<AccessControlledLane.Rule> rules = rulesFromConfig(config);
        Lane lane = resolveLane(config);
        return configure(lane.getID(), maskForNames(config.defaultAllowedVehicles), rules, tick);
    }

    /** Validate everything before converting or changing an existing lane. Caller holds the scheduler barrier. */
    public static synchronized AccessControlledLane configure(int laneID, int defaultMask,
            List<AccessControlledLane.Rule> rules, int tick) {
        List<AccessControlledLane.Rule> validated = AccessControlledLane.validatedRules(defaultMask, rules);
        Lane previous = ContextCreator.getLaneContext().get(laneID);
        if (previous == null) throw new IllegalArgumentException("Unknown lane: " + laneID);
        PreparedPolicy policy = new PreparedPolicy(previous, defaultMask, validated);
        validateBatch(Collections.singletonMap(laneID, policy));
        return install(policy, tick);
    }

    /** Register a subclass constructed by an importer, or a lane restored from a snapshot. */
    public static synchronized void configure(AccessControlledLane lane, int defaultMask,
            List<AccessControlledLane.Rule> rules, int tick) {
        if (lane == null) throw new IllegalArgumentException("Lane is required");
        lane.installRules(defaultMask, AccessControlledLane.validatedRules(defaultMask, rules), tick);
        register(lane, tick);
    }

    private static AccessControlledLane install(PreparedPolicy policy, int tick) {
        AccessControlledLane lane = ContextCreator.getLaneContext().convertToAccessControlled(policy.lane.getID());
        lane.installRules(policy.defaultMask, policy.rules, tick);
        register(lane, tick);
        return lane;
    }

    private static final class PreparedPolicy {
        final Lane lane;
        final int defaultMask;
        final List<AccessControlledLane.Rule> rules;
        PreparedPolicy(Lane lane, int defaultMask, List<AccessControlledLane.Rule> rules) {
            if (lane == null || (!(lane instanceof AccessControlledLane) && lane.getClass() != Lane.class)) {
                throw new IllegalArgumentException("Only physical lanes support access rules");
            }
            this.lane = lane; this.defaultMask = defaultMask; this.rules = rules;
        }
        int maskAt(int tick) {
            for (AccessControlledLane.Rule rule : this.rules) {
                if (rule.beginTick > tick) break;
                if (tick < rule.endTick) return rule.allowedMask;
            }
            return this.defaultMask;
        }
    }

    private static void validateBatch(Map<Integer, PreparedPolicy> policies) {
        java.util.HashSet<Road> roads = new java.util.HashSet<Road>();
        for (PreparedPolicy policy : policies.values()) {
            Road road = policy.lane.getRoad();
            if (road == null || road instanceof ConnectorRoad || !road.getLanes().contains(policy.lane)) {
                throw new IllegalArgumentException("Lane does not belong to a physical road: " + policy.lane.getID());
            }
            if (roads.add(road)) validateConnectedAccess(road, policies);
        }
    }

    /** The existing road-level router can represent one connected usable lane block per category. */
    private static void validateConnectedAccess(Road road, Map<Integer, PreparedPolicy> policies) {
        if (road.getLanes().size() < 3) return;
        java.util.TreeSet<Integer> ticks = new java.util.TreeSet<Integer>();
        ticks.add(0);
        for (Lane lane : road.getLanes()) {
            PreparedPolicy policy = policies.get(lane.getID());
            List<AccessControlledLane.Rule> candidateRules = policy != null ? policy.rules
                    : lane instanceof AccessControlledLane ? ((AccessControlledLane) lane).getRules() : Collections.emptyList();
            for (AccessControlledLane.Rule rule : candidateRules) {
                ticks.add(rule.beginTick);
                ticks.add(rule.endTick);
            }
        }
        for (int tick : ticks) for (int category = 1; category <= MICROTRANSIT; category <<= 1) {
            boolean seenAllowed = false, endedAllowed = false;
            for (Lane lane : road.getLanes()) {
                int mask = ALL;
                PreparedPolicy policy = policies.get(lane.getID());
                if (policy != null) {
                    mask = policy.maskAt(tick);
                } else if (lane instanceof AccessControlledLane) {
                    mask = ((AccessControlledLane) lane).allowedMaskAt(tick);
                }
                if ((mask & category) != 0) {
                    if (endedAllowed) throw new IllegalArgumentException("Access rules split the usable lane group on road "
                            + road.getOrigID() + " at tick " + tick + " for " + namesForMask(category).get(0));
                    seenAllowed = true;
                } else if (seenAllowed) endedAllowed = true;
            }
        }
    }

    // --- Scheduled changes ---
    // Only lanes with a due boundary need to recompute their permissions.

    private static void register(AccessControlledLane lane, int tick) {
        lanes.put(lane.getID(), LaneRef.of(lane));
        boundaries.removeIf(boundary -> boundary.lane.get().getID() == lane.getID());
        schedule(lane, tick);
        restricted = false;
        for (LaneRef candidate : lanes.values()) restricted |= controlled(candidate).hasRestrictions();
        lastTick = tick;
        epoch++;
    }

    private static void schedule(AccessControlledLane lane, int tick) {
        int next = lane.nextChangeAfter(tick);
        if (next != Integer.MAX_VALUE) boundaries.add(new Boundary(next, lane));
    }

    /** Called once before movement. With no due boundary this performs only an empty/peek check. */
    public static synchronized void updateAtTick(int tick) {
        if (tick < lastTick) {
            rebuild(new ArrayList<Lane>(getControlledLanes()), tick);
            return;
        }
        lastTick = tick;
        boolean changed = false;
        while (!boundaries.isEmpty() && boundaries.peek().tick <= tick) {
            AccessControlledLane lane = controlled(boundaries.remove().lane);
            changed |= lane.updateAtTick(tick);
            schedule(lane, tick);
        }
        if (changed) epoch++;
    }

    private static final class Boundary implements Comparable<Boundary> {
        final int tick;
        final LaneRef lane;
        Boundary(int tick, AccessControlledLane lane) { this.tick = tick; this.lane = LaneRef.of(lane); }
        @Override public int compareTo(Boundary other) {
            int result = Integer.compare(this.tick, other.tick);
            return result != 0 ? result : Integer.compare(this.lane.get().getID(), other.lane.get().getID());
        }
    }

    // --- Reset, rebuild and removal ---

    /** Clear registrations before constructing a new simulation. */
    public static synchronized void reset() {
        lanes.clear();
        boundaries.clear();
        restricted = false;
        lastTick = Integer.MIN_VALUE;
        epoch++;
    }

    /** Recompute masks and future boundaries from logical time, without serializing event queues. */
    public static synchronized void rebuild(Collection<Lane> allLanes, int tick) {
        reset();
        for (Lane lane : allLanes) {
            if (lane instanceof AccessControlledLane) {
                AccessControlledLane controlled = (AccessControlledLane) lane;
                controlled.updateAtTick(tick);
                lanes.put(controlled.getID(), LaneRef.of(controlled));
                schedule(controlled, tick);
                restricted |= controlled.hasRestrictions();
            }
        }
        lastTick = tick;
    }

    public static synchronized void remove(int laneID) {
        if (lanes.remove(laneID) == null) return;
        boundaries.removeIf(boundary -> boundary.lane.get().getID() == laneID);
        restricted = false;
        for (LaneRef lane : lanes.values()) restricted |= controlled(lane).hasRestrictions();
        epoch++;
    }

    // --- Policy inspection and snapshot restoration ---

    public static synchronized Map<String, Object> describe(Lane lane) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("laneId", lane.getID());
        result.put("laneOrigId", lane.getOrigID());
        result.put("accessControlled", lane instanceof AccessControlledLane);
        result.put("allowedVehicles", namesForMask(lane.getAllowedAccessMask()));
        result.put("defaultAllowedVehicles", namesForMask(lane instanceof AccessControlledLane
                ? ((AccessControlledLane) lane).getDefaultAllowedMask() : ALL));
        ArrayList<Map<String, Object>> rules = new ArrayList<Map<String, Object>>();
        if (lane instanceof AccessControlledLane) for (AccessControlledLane.Rule rule : ((AccessControlledLane) lane).getRules()) {
            Map<String, Object> value = new LinkedHashMap<String, Object>();
            value.put("beginTick", rule.beginTick);
            value.put("endTick", rule.endTick);
            value.put("allowedVehicles", namesForMask(rule.allowedMask));
            rules.add(value);
        }
        result.put("rules", rules);
        return result;
    }

    /** Compact persisted policy; active mask/events are derived from restored logical time. */
    public static synchronized Map<String, Object> snapshotPolicy(AccessControlledLane lane) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("defaultAllowedMask", lane.getDefaultAllowedMask());
        ArrayList<Map<String, Object>> rules = new ArrayList<Map<String, Object>>();
        for (AccessControlledLane.Rule rule : lane.getRules()) {
            Map<String, Object> value = new LinkedHashMap<String, Object>();
            value.put("beginTick", rule.beginTick);
            value.put("endTick", rule.endTick);
            value.put("allowedMask", rule.allowedMask);
            rules.add(value);
        }
        result.put("rules", rules);
        return result;
    }

    /** Missing policies are unrestricted, matching legacy snapshots and clearing later API changes. */
    public static synchronized void restorePolicies(List<? extends Map<String, Object>> states, int tick) {
        Map<Integer, PreparedPolicy> prepared = new LinkedHashMap<Integer, PreparedPolicy>();
        for (Lane lane : ContextCreator.getLaneContext().getAll()) {
            if (lane instanceof AccessControlledLane) {
                prepared.put(lane.getID(), new PreparedPolicy(lane, ALL, Collections.emptyList()));
            }
        }
        if (states != null) for (Map<String, Object> state : states) {
            Object raw = state.get("accessPolicy");
            if (!(raw instanceof Map)) continue;
            Map<?, ?> policy = (Map<?, ?>) raw;
            ArrayList<AccessControlledLane.Rule> rules = new ArrayList<AccessControlledLane.Rule>();
            Object rawRules = policy.get("rules");
            if (rawRules instanceof List) for (Object rawRule : (List<?>) rawRules) {
                Map<?, ?> rule = (Map<?, ?>) rawRule;
                rules.add(new AccessControlledLane.Rule(((Number) rule.get("beginTick")).intValue(),
                        ((Number) rule.get("endTick")).intValue(), ((Number) rule.get("allowedMask")).intValue()));
            }
            int laneID = ((Number) state.get("id")).intValue();
            Lane lane = ContextCreator.getLaneContext().get(laneID);
            if (lane == null) throw new IllegalArgumentException("Saved access policy references unknown lane: " + laneID);
            int defaultMask = ((Number) policy.get("defaultAllowedMask")).intValue();
            prepared.put(laneID, new PreparedPolicy(lane, defaultMask,
                    AccessControlledLane.validatedRules(defaultMask, rules)));
        }
        validateBatch(prepared);
        reset();
        for (PreparedPolicy policy : prepared.values()) install(policy, tick);
        rebuild(ContextCreator.getLaneContext().getAll(), tick);
    }

    // --- Vehicle categories and access masks ---

    public static void validateMask(int mask) {
        if (mask < 0 || (mask & ~ALL) != 0) throw new IllegalArgumentException("Unknown lane access category bits: " + mask);
    }

    public static int maskForNames(List<String> names) {
        if (names == null) throw new IllegalArgumentException("allowedVehicles is required (use [] to close a lane)");
        int mask = 0;
        for (String name : names) {
            if (name == null) throw new IllegalArgumentException("Vehicle category cannot be null");
            switch (name.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_')) {
                case "private_gv": mask |= PRIVATE_GV; break;
                case "private_ev": mask |= PRIVATE_EV; break;
                case "taxi": mask |= TAXI; break;
                case "bus": mask |= BUS; break;
                case "microtransit": mask |= MICROTRANSIT; break;
                case "all": mask |= ALL; break;
                default: throw new IllegalArgumentException("Unknown vehicle category: " + name);
            }
        }
        return mask;
    }

    public static List<String> namesForMask(int mask) {
        validateMask(mask);
        ArrayList<String> names = new ArrayList<String>();
        if ((mask & PRIVATE_GV) != 0) names.add("private_gv");
        if ((mask & PRIVATE_EV) != 0) names.add("private_ev");
        if ((mask & TAXI) != 0) names.add("taxi");
        if ((mask & BUS) != 0) names.add("bus");
        if ((mask & MICROTRANSIT) != 0) names.add("microtransit");
        return names;
    }
}
