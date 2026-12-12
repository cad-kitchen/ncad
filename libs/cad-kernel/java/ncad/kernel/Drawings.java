package ncad.kernel;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import ncad.kernel.geometry.Coordinates.Point2;
import ncad.kernel.geometry.Plane;
import ncad.kernel.geometry.Radius;

public final class Drawings {
    private Drawings() {}

    public static Drawing section(List<? extends Shape> shapes, Plane plane) {
        try (Native.Targets targets = Native.targets(shapes);
             Native.Drawing drawing = targets.section(Native.coordinates(plane))) {
            return read(drawing);
        }
    }

    public static Drawing project(List<? extends Shape> shapes, Projection options) {
        try (Native.Targets targets = Native.targets(shapes);
             Native.Drawing drawing = targets.project(Native.coordinates(options.plane()), options.front(),
                                                       options.back(), options.visibleOnly())) {
            return read(drawing);
        }
    }

    private static Drawing read(Native.Drawing drawing) {
        int size = drawing.size();
        var edges = new ArrayList<Drawing.Edge>(size);
        for (int i = 0; i < size; i++) {
            double[] xy = drawing.coords(i);
            Curve2 curve = switch (drawing.kind(i)) {
                case "line" -> new Curve2.Line(point(xy, 0), point(xy, 2));
                case "arc" -> new Curve2.Arc(point(xy, 0), point(xy, 2), point(xy, 4));
                case "circle" -> new Curve2.Circle(point(xy, 0), new Radius(xy[2]));
                case "bezier" -> bezier(xy, drawing.weights(i));
                default -> throw new IllegalStateException("Unexpected native drawing curve");
            };
            edges.add(new Drawing.Edge(drawing.source(i), curve));
        }
        return new Drawing(edges);
    }

    private static Point2 point(double[] xy, int i) {
        return new Point2(xy[i], xy[i + 1]);
    }

    private static Curve2.Bezier bezier(double[] xy, double[] weights) {
        var poles = new ArrayList<Point2>(xy.length / 2);
        for (int i = 0; i < xy.length; i += 2) {
            poles.add(point(xy, i));
        }
        if (weights == null) {
            return new Curve2.Bezier(poles, List.of());
        }
        var values = new ArrayList<Double>(weights.length);
        for (double weight : weights) {
            values.add(weight);
        }
        return new Curve2.Bezier(poles, values);
    }

    public record Projection(Plane plane, double front, double back, boolean visibleOnly) {
        public Projection {
            Objects.requireNonNull(plane, "plane");
            if (!Double.isFinite(front) || !Double.isFinite(back)) {
                throw new IllegalArgumentException("Expected a finite number");
            }
            if (front < 0 || back < 0 || (front == 0 && back == 0)) {
                throw new IllegalArgumentException("Expected nonnegative depths with a positive total");
            }
        }
    }

    /** Curves in view coordinates, indexed by the order of the input shapes. */
    public record Drawing(List<Drawing.Edge> edges) {
        public Drawing {
            edges = List.copyOf(edges);
        }

        public record Edge(int sourceIndex, Curve2 curve) {}
    }

    public sealed interface Curve2 {
        record Line(Point2 a, Point2 b) implements Curve2 {}

        record Arc(Point2 a, Point2 via, Point2 b) implements Curve2 {}

        record Circle(Point2 center, Radius radius) implements Curve2 {}

        record Bezier(List<Point2> poles, List<Double> weights) implements Curve2 {
            public Bezier {
                poles = List.copyOf(poles);
                weights = List.copyOf(weights);
            }
        }
    }
}
