package ncad.kernel.geometry;

/** Row-major 4x4 rotation and translation. */
public final class RigidTransform {
    private static final double TOLERANCE = 1e-9;
    private final double[] matrix;

    public RigidTransform(double... matrix) {
        this.matrix = matrix.clone();
        if (this.matrix.length != 16) {
            throw new IllegalArgumentException("Expected a 4x4 matrix");
        }
        for (double value : this.matrix) {
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException("Expected a finite number");
            }
        }
        double[] m = this.matrix;
        if (m[12] != 0 || m[13] != 0 || m[14] != 0 || m[15] != 1 ||
            !near(dot(m, 0, 0), 1) || !near(dot(m, 4, 4), 1) || !near(dot(m, 8, 8), 1) ||
            !near(dot(m, 0, 4), 0) || !near(dot(m, 0, 8), 0) || !near(dot(m, 4, 8), 0) ||
            !near(determinant(m), 1)) {
            throw new IllegalArgumentException("Expected a rigid rotation and translation");
        }
    }

    /** Return a copy of the row-major matrix. */
    public double[] toArray() {
        return matrix.clone();
    }

    private static boolean near(double actual, double expected) {
        return Math.abs(actual - expected) < TOLERANCE;
    }

    private static double dot(double[] m, int a, int b) {
        return m[a] * m[b] + m[a + 1] * m[b + 1] + m[a + 2] * m[b + 2];
    }

    private static double determinant(double[] m) {
        return (m[1] * m[6] - m[2] * m[5]) * m[8] +
               (m[2] * m[4] - m[0] * m[6]) * m[9] +
               (m[0] * m[5] - m[1] * m[4]) * m[10];
    }
}
