package ncad.kernel;

import org.bytedeco.javacpp.Loader;
import org.bytedeco.javacpp.annotation.*;

@Platform(include = "bounds.hpp", compiler = "cpp17", library = "jniBounds",
          link = {"TKTopAlgo", "TKBRep", "TKMath", "TKernel"})
@Namespace("ncad")
final class Bounds {
    static { Loader.load(); }
    private Bounds() {}

    @Name("shapeBounds")
    public static native @StdVector double[] measure(@Const @ByRef Native.Shape shape);
}
