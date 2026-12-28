package mets_r.facility;

/**
 * A lane's address in its owning road. Resolving it never retains a replaced
 * lane instance. Roads update the index when their lane list is reordered;
 * replacing a lane in the same slot requires no changes to its consumers.
 */
public final class LaneRef {
    private final Road road;
    private int index;

    LaneRef(Road road, int index) {
        this.road = road;
        this.index = index;
    }

    public static LaneRef of(Lane lane) {
        return lane == null ? null : lane.getReference();
    }

    /** Resolve the current occupant of the slot, including any replacement installed at a tick boundary. */
    public Lane get() { return road.getLane(index); }
    public Road getRoad() { return road; }
    public int getIndex() { return index; }

    // Only the owner changes a lane's slot, at construction or a safe boundary.
    void setIndex(int index) { this.index = index; }
}
