package mets_r.runtime;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Named model components. The simulation thread changes the hierarchy at
 * startup and reset boundaries. Readers see an immutable lookup table, so
 * looking up a road or lane context during a tick requires no tree traversal.
 */
public class ModelContext<T> {
    private final String id;
    private ModelContext<?> parent;
    private final Map<String, ModelContext<?>> children = new LinkedHashMap<>();
    private volatile Map<String, ModelContext<?>> index;

    public ModelContext() {
        this("METS_R");
    }

    public ModelContext(String id) {
        this.id = Objects.requireNonNull(id);
        this.index = Map.of(id, this);
    }

    public ModelContext<?> findContext(String name) {
        return index.get(name);
    }

    public void addSubContext(ModelContext<?> child) {
        if (child.parent != null || child.index.containsValue(this)) {
            throw new IllegalArgumentException("Already attached or cyclic context " + child.id);
        }
        ModelContext<?> root = this;
        while (root.parent != null) root = root.parent;
        for (String name : child.index.keySet()) {
            if (root.index.containsKey(name)) {
                throw new IllegalArgumentException("Duplicate context " + name);
            }
        }
        children.put(child.id, child);
        child.parent = this;
        rebuildIndex();
    }

    public void removeSubContext(ModelContext<?> child) {
        if (child != null && children.remove(child.id, child)) {
            child.parent = null;
            rebuildIndex();
        }
    }

    /** Rebuild the lookup index after a child is added or removed. */
    private void rebuildIndex() {
        Map<String, ModelContext<?>> updated = new LinkedHashMap<>();
        updated.put(id, this);
        for (ModelContext<?> child : children.values()) updated.putAll(child.index);
        index = Map.copyOf(updated);
        if (parent != null) parent.rebuildIndex();
    }
}
