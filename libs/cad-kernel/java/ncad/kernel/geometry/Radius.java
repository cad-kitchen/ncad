package ncad.kernel.geometry;

public record Radius(double millimetres) {
    public Radius {
        if (!Double.isFinite(millimetres) || millimetres <= 0) {
            throw new IllegalArgumentException("Radius must be positive and finite");
        }
    }
}
