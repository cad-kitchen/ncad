package ncad.kernel;

public final class Tessellation {
    private Tessellation() {}

    /** Tessellate a copy to leave the input topology unchanged. */
    public static Mesh mesh(Shape shape, MeshOptions options) {
        try (Native.Shape copy = Native.copyShape(shape.open())) {
            return packMesh(copy, options);
        }
    }

    /** Tessellate an exclusively owned shape in place. */
    public static Mesh meshOwned(Shape shape, MeshOptions options) {
        return packMesh(shape.open(), options);
    }

    private static Mesh packMesh(Native.Shape shape, MeshOptions options) {
        try (var packed = new Native.MeshBuffers(shape, options.deflection(), options.angularDeflection())) {
            double[] positions = new double[packed.positionCount()];
            int[] indices = new int[packed.indexCount()];
            if (positions.length > 0) {
                packed.positions().get(positions, 0, positions.length);
            }
            if (indices.length > 0) {
                packed.indices().get(indices, 0, indices.length);
            }
            return new Mesh(positions, indices, packed.faceCount());
        }
    }

    public record MeshOptions(double deflection, double angularDeflection) {
        public MeshOptions {
            if (!Double.isFinite(deflection) || deflection <= 1e-7 ||
                !(angularDeflection > 0 && angularDeflection < Math.PI)) {
                throw new IllegalArgumentException("Expected linear deflection > 1e-7 and angular deflection in (0, pi)");
            }
        }
    }

    /** JVM buffers owned by the caller, in XYZ and triangle index order. */
    public record Mesh(double[] positions, int[] indices, int faceCount) {
        public int vertexCount() {
            return positions.length / 3;
        }

        public int triangleCount() {
            return indices.length / 3;
        }
    }
}
