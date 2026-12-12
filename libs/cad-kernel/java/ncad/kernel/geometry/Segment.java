package ncad.kernel.geometry;

import java.util.List;
import java.util.Objects;

import ncad.kernel.geometry.Coordinates.Point3;

public sealed interface Segment {
    record Line(Point3 to) implements Segment {
        public Line {
            Objects.requireNonNull(to, "to");
        }
    }

    record Arc(Point3 via, Point3 to) implements Segment {
        public Arc {
            Objects.requireNonNull(via, "via");
            Objects.requireNonNull(to, "to");
        }
    }

    record Bezier(List<Point3> controls, Point3 to) implements Segment {
        public Bezier {
            controls = List.copyOf(controls);
            Objects.requireNonNull(to, "to");
            if (controls.isEmpty() || controls.size() > 24) {
                throw new IllegalArgumentException("Expected 1 to 24 Bezier control points");
            }
        }
    }
}
