package ncad.kernel;

import java.util.List;

import ncad.kernel.geometry.Coordinates.Point3;
import ncad.kernel.geometry.Coordinates.Vector3;
import ncad.kernel.geometry.Plane;

import org.bytedeco.javacpp.Loader;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.javacpp.DoublePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.annotation.*;

@Platform(include="kernel.hpp", compiler="cpp17", link={"TKMesh","TKHLR","TKOffset","TKBO","TKBool",
    "TKPrim","TKTopAlgo","TKGeomAlgo","TKBRep","TKGeomBase","TKG3d","TKG2d","TKMath","TKernel"})
@Namespace("ncad")
final class Native {
    private Native() {}
    static { Loader.load(); }

    static double[] coordinates(Point3 point) {
        return new double[]{point.x(), point.y(), point.z()};
    }

    static double[] coordinates(Vector3 vector) {
        return new double[]{vector.x(), vector.y(), vector.z()};
    }

    static double[] coordinates(Plane plane) {
        Point3 origin = plane.origin();
        Vector3 normal = plane.normal();
        Vector3 axis = plane.xAxis();
        return new double[]{origin.x(), origin.y(), origin.z(),
                            normal.x(), normal.y(), normal.z(), axis.x(), axis.y(), axis.z()};
    }

    static double[] coordinates(List<Point3> points) {
        double[] result = new double[3 * points.size()];
        int i = 0;
        for (Point3 point : points) {
            result[i++] = point.x();
            result[i++] = point.y();
            result[i++] = point.z();
        }
        return result;
    }

    static Targets targets(List<? extends ncad.kernel.Shape> shapes) {
        var targets = new Targets();
        try {
            for (var shape : shapes) {
                targets.add(shape.open());
            }
            return targets;
        } catch (RuntimeException | Error failure) {
            targets.close();
            throw failure;
        }
    }

    @Namespace("") @Name("TopoDS_Shape") @NoOffset public static class Shape extends Pointer {
        static { Loader.load(); }
        public Shape(Pointer p) { super(p); }
    }
    @Namespace("") @Name("TopoDS_Wire") @NoOffset public static class Path extends Shape {
        public Path(Pointer p) { super(p); }
        @Name("Closed") public native boolean isClosed();
    }
    @Namespace("") @Name("TopoDS_Face") @NoOffset public static class Face extends Shape {
        public Face(Pointer p) { super(p); }
    }

    @NoOffset public static class PathBuilder extends Pointer {
        static { Loader.load(); }
        public PathBuilder(double[] start) { allocate(start); }
        private native void allocate(@Const double[] start);
        public native void line(@Const double[] to);
        public native void arc(@Const double[] via, @Const double[] to);
        public native void bezier(@StdVector double[] controls, @Const double[] to);
        public native @ByVal Path finish(boolean closed);
    }

    public static native @ByVal Face region(@Const @ByRef Path wire);
    public static native @ByVal Face disk(@Const double[] center, @Const double[] normal, double radius);
    public static native @ByVal Shape extrude(@Const @ByRef Face face, @Const double[] direction);
    public static native @ByVal Shape sweep(double radius, @Const @ByRef Path path);
    public static native @ByVal Shape copyShape(@Const @ByRef Shape shape);
    public static native @ByVal Path copyPath(@Const @ByRef Path path);
    public static native @ByVal Face copyFace(@Const @ByRef Face face);
    public static native @ByVal Shape cut(@Const @ByRef Shape body, @Const @ByRef Shape tool);
    public static native @ByVal Shape transform(@Const @ByRef Shape body, @Const double[] matrix);
    public static native @ByVal Path movePath(@Const @ByRef Path path, @Const double[] matrix);
    public static native @ByVal Face moveFace(@Const @ByRef Face face, @Const double[] matrix);

    @NoOffset public static class MeshBuffers extends Pointer {
        static { Loader.load(); }
        public MeshBuffers(Shape shape, double deflection, double angle) {
            allocate(shape, deflection, angle);
        }
        private native void allocate(@ByRef Shape shape, double deflection, double angle);
        public native int positionCount();
        public native int indexCount();
        public native int faceCount();
        public native @Const DoublePointer positions();
        public native @Const IntPointer indices();
    }

    @NoOffset public static class Drawing extends Pointer {
        static { Loader.load(); }
        public Drawing(Pointer p) { super(p); }
        public native int size();
        public native int source(int i);
        public native @StdString String kind(int i);
        public native @StdVector double[] coords(int i);
        public native @StdVector double[] weights(int i);
    }
    @NoOffset public static class Targets extends Pointer {
        static { Loader.load(); }
        public Targets() { allocate(); }
        private native void allocate();
        public native void add(@Const @ByRef Shape shape);
        public native @ByVal Shape fuse();
        public native @ByVal Drawing section(@Const double[] plane);
        public native @ByVal Drawing project(@Const double[] plane, double front, double back, boolean visibleOnly);
    }
}
