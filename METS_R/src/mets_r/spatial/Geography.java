package mets_r.spatial;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.geotools.api.referencing.crs.CoordinateReferenceSystem;
import org.geotools.referencing.crs.DefaultGeographicCRS;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.index.quadtree.Quadtree;

/** WGS84 (longitude, latitude) geometries, updated only at simulation boundaries. */
public final class Geography<T> {
    private static final GeometryFactory FACTORY = new GeometryFactory();

    private final Map<T, Geometry> geometries = new LinkedHashMap<>();
    private final Quadtree index = new Quadtree();

    public CoordinateReferenceSystem getCRS() {
        return DefaultGeographicCRS.WGS84;
    }

    public Geometry getGeometry(T object) {
        return geometries.get(object);
    }

    public Iterable<T> getAllObjects() {
        return Collections.unmodifiableSet(geometries.keySet());
    }

    /** Preserve exact-class and strict within semantics, including points on the boundary. */
    public <R> List<R> getObjectsWithin(Envelope bounds, Class<R> type) {
        Geometry window = FACTORY.toGeometry(bounds);
        List<R> matches = new ArrayList<>();
        index.query(bounds, candidate -> {
            if (candidate.getClass() == type && geometries.get(candidate).within(window)) {
                matches.add(type.cast(candidate));
            }
        });
        return matches;
    }

    /** Replace the old index entry, removing the object entirely for a missing or empty geometry. */
    public void move(T object, Geometry geometry) {
        Objects.requireNonNull(object);
        if (geometry == null || geometry.isEmpty()) {
            remove(object);
            return;
        }
        Geometry old = geometries.put(object, geometry);
        if (old != null) index.remove(old.getEnvelopeInternal(), object);
        index.insert(geometry.getEnvelopeInternal(), object);
    }

    public void remove(T object) {
        Geometry old = geometries.remove(object);
        if (old != null) index.remove(old.getEnvelopeInternal(), object);
    }
}
