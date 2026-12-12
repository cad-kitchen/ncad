package ncad.kernel.geometry;

public final class Coordinates {
    private Coordinates() {}

    public record Point2(double x, double y) {}

    public record Point3(double x, double y, double z) {
        public Point3 {
            requireFinite(x, y, z);
        }
    }

    public record Vector3(double x, double y, double z) {
        public Vector3 {
            requireFinite(x, y, z);
        }
    }

    private static void requireFinite(double x, double y, double z) {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            throw new IllegalArgumentException("Expected a finite number");
        }
    }
}
