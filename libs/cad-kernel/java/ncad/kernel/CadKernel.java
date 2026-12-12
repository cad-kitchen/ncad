package ncad.kernel;

import java.util.List;

import ncad.kernel.Shape.Body;
import ncad.kernel.Shape.ClosedWire;
import ncad.kernel.Shape.Face;
import ncad.kernel.Shape.Solid;
import ncad.kernel.Shape.Wire;
import ncad.kernel.geometry.Coordinates.Point3;
import ncad.kernel.geometry.Coordinates.Vector3;
import ncad.kernel.geometry.Radius;
import ncad.kernel.geometry.Segment;
import ncad.kernel.geometry.Segment.Arc;
import ncad.kernel.geometry.Segment.Bezier;
import ncad.kernel.geometry.Segment.Line;

/** Open CASCADE modeling operations. Callers close returned shapes. */
public final class CadKernel {
    private CadKernel() {}

    public static Wire wire(Point3 start, List<? extends Segment> segments) {
        return buildWire(start, segments, false);
    }

    public static ClosedWire closedWire(Point3 start, List<? extends Segment> segments) {
        Wire wire = buildWire(start, segments, true);
        if (wire instanceof ClosedWire closed) {
            return closed;
        }
        wire.close();
        throw new IllegalArgumentException("Expected a closed wire");
    }

    private static Wire buildWire(Point3 start, List<? extends Segment> segments, boolean close) {
        List<? extends Segment> steps = List.copyOf(segments);
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("Expected at least one path segment");
        }
        try (var builder = new Native.PathBuilder(Native.coordinates(start))) {
            for (Segment step : steps) {
                switch (step) {
                    case Line(var to) -> builder.line(Native.coordinates(to));
                    case Arc(var via, var to) -> builder.arc(Native.coordinates(via), Native.coordinates(to));
                    case Bezier(var controls, var to) ->
                        builder.bezier(Native.coordinates(controls), Native.coordinates(to));
                }
            }
            Native.Path result = builder.finish(close);
            return result.isClosed() ? new ClosedWire(result) : new Wire(result);
        }
    }

    public static Face region(ClosedWire boundary) {
        return new Face(Native.region(boundary.open()));
    }

    public static Face disk(Point3 center, Vector3 normal, Radius radius) {
        return new Face(Native.disk(Native.coordinates(center), Native.coordinates(normal), radius.millimetres()));
    }

    public static Solid extrude(Face face, Vector3 displacement) {
        return new Solid(Native.extrude(face.open(), Native.coordinates(displacement)));
    }

    public static Solid cylinder(Point3 center, Vector3 normal, Radius radius, double height) {
        if (!Double.isFinite(height) || height <= 0) {
            throw new IllegalArgumentException("Height must be positive and finite");
        }
        double scale = Math.max(Math.abs(normal.x()), Math.max(Math.abs(normal.y()), Math.abs(normal.z())));
        if (scale == 0) {
            throw new IllegalArgumentException("Cylinder normal must be nonzero");
        }
        double x = normal.x() / scale;
        double y = normal.y() / scale;
        double z = normal.z() / scale;
        double length = Math.sqrt(x * x + y * y + z * z);
        var axis = new Vector3(x / length, y / length, z / length);
        try (Face profile = disk(center, axis, radius)) {
            return extrude(profile, new Vector3(height * axis.x(), height * axis.y(), height * axis.z()));
        }
    }

    public static Solid sweep(Radius radius, Wire spine) {
        return new Solid(Native.sweep(radius.millimetres(), spine.open()));
    }

    public static Body cut(Body body, Body tool) {
        return new Body(Native.cut(body.open(), tool.open()));
    }

    public static Body fuse(List<? extends Body> bodies) {
        if (bodies.isEmpty()) {
            throw new IllegalArgumentException("Expected at least one body");
        }
        try (Native.Targets targets = Native.targets(bodies)) {
            return new Body(targets.fuse());
        }
    }
}
