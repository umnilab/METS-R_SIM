package mets_r.spatial;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.geotools.api.data.Transaction;
import org.geotools.data.shapefile.ShapefileDataStore;
import org.geotools.feature.simple.SimpleFeatureTypeBuilder;
import org.geotools.referencing.crs.DefaultGeographicCRS;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;

import mets_r.runtime.ModelContext;

class GeographyTest {
    private final GeometryFactory factory = new GeometryFactory();

    @Test
    void registryReflectsChildCreationAndRemovalOnReset() {
        var root = new ModelContext<>();
        var city = new ModelContext<>("city");
        var lanes = new ModelContext<>("lanes");
        root.addSubContext(city);
        city.addSubContext(lanes);
        assertSame(lanes, root.findContext("lanes"));
        assertThrows(IllegalArgumentException.class, () -> root.addSubContext(new ModelContext<>("lanes")));
        root.removeSubContext(city);
        assertNull(root.findContext("lanes"));
        var replacement = new ModelContext<>("city");
        root.addSubContext(replacement);
        assertSame(replacement, root.findContext("city"));
    }

    @Test
    void spatialIndexMaintainsStrictContainmentAndExactTypeAfterUpdates() {
        var geography = new Geography<Object>();
        var bounds = new Envelope(0, 10, 0, 10);
        geography.move(1, factory.createPoint(new Coordinate(5, 5)));
        geography.move(2, factory.createPoint(new Coordinate(5, 0)));
        geography.move(3, factory.createLineString(new Coordinate[] {new Coordinate(-1, 5), new Coordinate(5, 5)}));
        assertEquals(List.of(1), geography.getObjectsWithin(bounds, Integer.class));
        assertTrue(geography.getObjectsWithin(bounds, Number.class).isEmpty());
        geography.move(1, factory.createPoint(new Coordinate(20, 20)));
        geography.move(2, factory.createPoint(new Coordinate(1, 1)));
        assertEquals(List.of(2), geography.getObjectsWithin(bounds, Integer.class));
        geography.remove(2);
        assertNull(geography.getGeometry(2));
        assertTrue(geography.getObjectsWithin(bounds, Integer.class).isEmpty());
    }

    @Test
    void shapefileCoordinatesStayPairedWithCsvRows(@TempDir Path directory) throws Exception {
        Path shape = directory.resolve("zones.shp");
        Path csv = directory.resolve("zones.csv");
        var schema = new SimpleFeatureTypeBuilder();
        schema.setName("zones");
        schema.setCRS(DefaultGeographicCRS.WGS84);
        schema.add("the_geom", Point.class);
        schema.add("id", Integer.class);
        var store = new ShapefileDataStore(shape.toUri().toURL());
        try {
            store.createSchema(schema.buildFeatureType());
            try (var writer = store.getFeatureWriterAppend(Transaction.AUTO_COMMIT)) {
                for (int i = 1; i <= 2; i++) {
                    var feature = writer.next();
                    feature.setDefaultGeometry(factory.createPoint(new Coordinate(-70 - i, 40 + i)));
                    feature.setAttribute("id", i);
                    writer.write();
                }
            }
        } finally {
            store.dispose();
        }
        Files.writeString(csv, "name,capacity\n\"A, East\",10\nB,20\n");
        List<String> names = new ArrayList<>();
        ShapefileRows.read(shape.toString(), csv.toString(), 2, (row, geometry, fields) -> {
            names.add(fields[0]);
            assertEquals(-70 - row, geometry.getCoordinate().x, 1e-9);
            assertEquals(40 + row, geometry.getCoordinate().y, 1e-9);
            assertEquals(10 * row, Integer.parseInt(fields[1]));
        });
        assertEquals(List.of("A, East", "B"), names);
        Files.writeString(csv, "name,capacity\nA,10\n");
        assertThrows(IllegalArgumentException.class,
                () -> ShapefileRows.read(shape.toString(), csv.toString(), 2, (row, geometry, fields) -> {}));
    }
}
