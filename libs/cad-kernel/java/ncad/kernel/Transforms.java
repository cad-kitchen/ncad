package ncad.kernel;

import ncad.kernel.Shape.Body;
import ncad.kernel.Shape.ClosedWire;
import ncad.kernel.Shape.Face;
import ncad.kernel.Shape.Solid;
import ncad.kernel.Shape.Wire;
import ncad.kernel.geometry.RigidTransform;

/** Copies and rigid transformations return independently owned geometry. */
public final class Transforms {
    private Transforms() {}

    public static Shape copy(Shape shape) {
        return switch (shape) {
            case Wire wire -> copy(wire);
            case Face face -> copy(face);
            case Body body -> copy(body);
        };
    }

    public static Wire copy(Wire wire) {
        return wire instanceof ClosedWire closed ? copy(closed) : new Wire(Native.copyPath(wire.open()));
    }

    public static ClosedWire copy(ClosedWire wire) {
        return new ClosedWire(Native.copyPath(wire.open()));
    }

    public static Face copy(Face face) {
        return new Face(Native.copyFace(face.open()));
    }

    public static Body copy(Body body) {
        return body instanceof Solid solid ? copy(solid) : new Body(Native.copyShape(body.open()));
    }

    public static Solid copy(Solid solid) {
        return new Solid(Native.copyShape(solid.open()));
    }

    public static Shape apply(Shape shape, RigidTransform transform) {
        return switch (shape) {
            case Wire wire -> apply(wire, transform);
            case Face face -> apply(face, transform);
            case Body body -> apply(body, transform);
        };
    }

    public static Wire apply(Wire wire, RigidTransform transform) {
        return wire instanceof ClosedWire closed
            ? apply(closed, transform)
            : new Wire(Native.movePath(wire.open(), transform.toArray()));
    }

    public static ClosedWire apply(ClosedWire wire, RigidTransform transform) {
        return new ClosedWire(Native.movePath(wire.open(), transform.toArray()));
    }

    public static Face apply(Face face, RigidTransform transform) {
        return new Face(Native.moveFace(face.open(), transform.toArray()));
    }

    public static Body apply(Body body, RigidTransform transform) {
        return body instanceof Solid solid
            ? apply(solid, transform)
            : new Body(Native.transform(body.open(), transform.toArray()));
    }

    public static Solid apply(Solid solid, RigidTransform transform) {
        return new Solid(Native.transform(solid.open(), transform.toArray()));
    }
}
