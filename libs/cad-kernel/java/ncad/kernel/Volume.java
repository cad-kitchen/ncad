package ncad.kernel;

import org.bytedeco.javacpp.Loader;
import org.bytedeco.javacpp.annotation.ByRef;
import org.bytedeco.javacpp.annotation.Const;
import org.bytedeco.javacpp.annotation.Name;
import org.bytedeco.javacpp.annotation.Namespace;
import org.bytedeco.javacpp.annotation.Platform;

@Platform(include = "volume.hpp", compiler = "cpp17", library = "jniVolume",
          link = {"TKTopAlgo", "TKBRep", "TKMath", "TKernel"})
@Namespace("ncad")
final class Volume {
    static { Loader.load(); }
    private Volume() {}

    @Name("shapeVolume")
    public static native double measure(@Const @ByRef Native.Shape shape);
}
