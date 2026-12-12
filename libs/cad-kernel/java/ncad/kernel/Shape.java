package ncad.kernel;

import java.util.Objects;

/** An owned Open CASCADE shape. Close it after its last use. */
public abstract sealed class Shape implements AutoCloseable permits Shape.Wire, Shape.Face, Shape.Body {
    private final Native.Shape handle;

    Shape(Native.Shape handle) {
        this.handle = Objects.requireNonNull(handle, "handle");
    }

    Native.Shape open() {
        if (handle.isNull()) {
            throw new IllegalArgumentException("Expected an open " + getClass().getSimpleName());
        }
        return handle;
    }

    @Override
    public final void close() {
        handle.close();
    }

    public static sealed class Wire extends Shape permits ClosedWire {
        Wire(Native.Path handle) {
            super(handle);
        }

        @Override
        final Native.Path open() {
            return (Native.Path) super.open();
        }
    }

    public static final class ClosedWire extends Wire {
        ClosedWire(Native.Path handle) {
            super(handle);
        }
    }

    public static final class Face extends Shape {
        Face(Native.Face handle) {
            super(handle);
        }

        @Override
        final Native.Face open() {
            return (Native.Face) super.open();
        }
    }

    /** A volumetric result, possibly empty or containing several solids. */
    public static sealed class Body extends Shape permits Solid {
        Body(Native.Shape handle) {
            super(handle);
        }
    }

    public static final class Solid extends Body {
        Solid(Native.Shape handle) {
            super(handle);
        }
    }
}
