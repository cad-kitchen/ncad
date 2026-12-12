package ncad.kernel;

import java.util.Optional;

import ncad.kernel.Shape.Body;
import ncad.kernel.geometry.Coordinates.Point3;

public final class Measurements {
    private Measurements() {}

    /** Volume in cubic millimetres, measured on the OCC boundary representation. */
    public static double volume(Body body) {
        return Volume.measure(body.open());
    }

    /** Conservative bounds in millimetres. Empty shapes have no bounds. */
    public static Optional<Bounds3> bounds(Shape shape) {
        double[] bounds = Bounds.measure(shape.open());
        if (bounds == null || bounds.length == 0) {
            return Optional.empty();
        }
        return Optional.of(new Bounds3(new Point3(bounds[0], bounds[1], bounds[2]),
                                       new Point3(bounds[3], bounds[4], bounds[5])));
    }

    public record Bounds3(Point3 minimum, Point3 maximum) {}
}
