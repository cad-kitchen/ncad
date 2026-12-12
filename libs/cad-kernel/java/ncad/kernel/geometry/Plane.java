package ncad.kernel.geometry;

import java.util.Objects;

import ncad.kernel.geometry.Coordinates.Point3;
import ncad.kernel.geometry.Coordinates.Vector3;

public record Plane(Point3 origin, Vector3 normal, Vector3 xAxis) {
    public Plane {
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(normal, "normal");
        Objects.requireNonNull(xAxis, "xAxis");
    }
}
