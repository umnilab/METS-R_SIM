package mets_r.facility;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** A physical lane whose admission permissions change at configured simulation ticks. */
public final class AccessControlledLane extends Lane {
    /** Half-open interval [beginTick, endTick); times are simulation ticks, not wall-clock time. */
    public static final class Rule {
        public final int beginTick;
        public final int endTick;
        public final int allowedMask;

        public Rule(int beginTick, int endTick, int allowedMask) {
            if (beginTick < 0 || endTick <= beginTick) {
                throw new IllegalArgumentException("Lane access interval must satisfy 0 <= beginTick < endTick");
            }
            LaneAccessControl.validateMask(allowedMask);
            this.beginTick = beginTick;
            this.endTick = endTick;
            this.allowedMask = allowedMask;
        }
    }

    private int defaultAllowedMask = LaneAccessControl.ALL;
    private List<Rule> rules = Collections.emptyList();
    private volatile int allowedMask = LaneAccessControl.ALL;

    public AccessControlledLane(int id) { super(id); }
    AccessControlledLane(Lane source) { super(source); }

    public int getDefaultAllowedMask() { return this.defaultAllowedMask; }
    public List<Rule> getRules() { return this.rules; }
    @Override public int getAllowedAccessMask() { return this.allowedMask; }
    @Override public boolean isAccessAllowed(int category) { return (this.allowedMask & category) != 0; }

    static List<Rule> validatedRules(int defaultMask, List<Rule> input) {
        LaneAccessControl.validateMask(defaultMask);
        ArrayList<Rule> result = new ArrayList<Rule>();
        if (input != null) {
            for (Rule rule : input) {
                if (rule == null) throw new IllegalArgumentException("Lane access rules cannot contain null");
                result.add(rule);
            }
        }
        result.sort(Comparator.comparingInt(rule -> rule.beginTick));
        for (int i = 1; i < result.size(); i++) {
            if (result.get(i).beginTick < result.get(i - 1).endTick) {
                throw new IllegalArgumentException("Lane access intervals must not overlap");
            }
        }
        return Collections.unmodifiableList(result);
    }

    void installRules(int defaultMask, List<Rule> validated, int tick) {
        this.defaultAllowedMask = defaultMask;
        this.rules = validated;
        updateAtTick(tick);
    }

    boolean hasRestrictions() {
        if (this.defaultAllowedMask != LaneAccessControl.ALL) return true;
        for (Rule rule : this.rules) if (rule.allowedMask != LaneAccessControl.ALL) return true;
        return false;
    }

    /** Binary search is used only at configuration/boundary/queue events, never for ordinary admission. */
    private int intervalAtOrAfter(int tick) {
        int low = 0, high = this.rules.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (this.rules.get(mid).endTick <= tick) low = mid + 1;
            else high = mid;
        }
        return low;
    }

    boolean updateAtTick(int tick) {
        int mask = allowedMaskAt(tick);
        boolean changed = mask != this.allowedMask;
        this.allowedMask = mask;
        return changed;
    }

    int allowedMaskAt(int tick) {
        int index = intervalAtOrAfter(tick);
        int mask = this.defaultAllowedMask;
        if (index < this.rules.size() && this.rules.get(index).beginTick <= tick) {
            mask = this.rules.get(index).allowedMask;
        }
        return mask;
    }

    int nextChangeAfter(int tick) {
        int index = intervalAtOrAfter(tick);
        if (index == this.rules.size()) return Integer.MAX_VALUE;
        Rule rule = this.rules.get(index);
        return tick < rule.beginTick ? rule.beginTick : rule.endTick;
    }

    /** Integer.MAX_VALUE means no future permitted admission. */
    @Override public int nextAllowedTick(int category, int notBefore) {
        int candidate = Math.max(0, notBefore);
        int index = intervalAtOrAfter(candidate);
        while (index < this.rules.size()) {
            Rule rule = this.rules.get(index);
            if (candidate < rule.beginTick) {
                if ((this.defaultAllowedMask & category) != 0) return candidate;
                candidate = rule.beginTick;
            }
            if ((rule.allowedMask & category) != 0) return candidate;
            candidate = rule.endTick;
            index++;
        }
        return (this.defaultAllowedMask & category) != 0 ? candidate : Integer.MAX_VALUE;
    }
}
