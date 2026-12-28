package mets_r.spatial;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.geotools.api.referencing.FactoryException;
import org.geotools.api.referencing.operation.TransformException;
import org.geotools.data.shapefile.ShapefileDataStore;
import org.geotools.geometry.jts.JTS;
import org.geotools.referencing.CRS;
import org.geotools.referencing.crs.DefaultGeographicCRS;
import org.locationtech.jts.geom.Geometry;

import au.com.bytecode.opencsv.CSVReader;

/** Stream geometries in file order, paired with the corresponding CSV rows. */
public final class ShapefileRows {
    private ShapefileRows() {}

    @FunctionalInterface
    public interface RowConsumer {
        void accept(int rowNumber, Geometry geometry, String[] attributes);
    }

    /** Pair each feature with one data row after the CSV header. Both paths may be empty for dynamic scenarios. */
    public static void read(String shapefile, String csv, int minColumns, RowConsumer consumer) {
        // Dynamic scenarios may start with no facilities of a given type.
        if ((shapefile == null || shapefile.isBlank()) && (csv == null || csv.isBlank())) return;
        if (shapefile == null || shapefile.isBlank() || csv == null || csv.isBlank()) {
            throw new IllegalArgumentException("Expected both shapefile and CSV paths: " + shapefile + ", " + csv);
        }
        int row = 0;
        try (CSVReader reader = new CSVReader(Files.newBufferedReader(Path.of(csv)))) {
            if (reader.readNext() == null) throw new IOException("Missing CSV header");
            ShapefileDataStore store = new ShapefileDataStore(Path.of(shapefile).toUri().toURL());
            try {
                var source = store.getFeatureSource();
                var sourceCRS = source.getSchema().getCoordinateReferenceSystem();
                if (sourceCRS == null) throw new IOException("Missing shapefile coordinate system (.prj)");
                var transform = CRS.findMathTransform(sourceCRS, DefaultGeographicCRS.WGS84, true);
                try (var features = source.getFeatures().features()) {
                    while (features.hasNext()) {
                        row++;
                        String[] fields = reader.readNext();
                        if (fields == null || fields.length < minColumns) {
                            throw new IOException("Expected a CSV row with at least " + minColumns + " fields");
                        }
                        Geometry geometry = (Geometry) features.next().getDefaultGeometry();
                        if (geometry == null || geometry.isEmpty()) throw new IOException("Empty geometry");
                        consumer.accept(row, JTS.transform(geometry, transform), fields);
                    }
                }
                String[] extra;
                while ((extra = reader.readNext()) != null) {
                    if (extra.length != 1 || !extra[0].isBlank()) throw new IOException("CSV has extra rows");
                }
            } finally {
                store.dispose();
            }
        } catch (IOException | FactoryException | TransformException | RuntimeException error) {
            throw new IllegalArgumentException("Cannot load " + shapefile + " with " + csv
                    + " at feature " + row + ": " + error.getMessage(), error);
        }
    }
}
