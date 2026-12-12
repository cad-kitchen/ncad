#pragma once

#include <BRepBndLib.hxx>
#include <Bnd_Box.hxx>
#include <TopoDS_Shape.hxx>
#include <vector>

namespace ncad {
inline std::vector<double> shapeBounds(const TopoDS_Shape &shape) {
    Bnd_Box bounds;
    BRepBndLib::AddOptimal(shape, bounds, false, true);
    if (bounds.IsVoid())
        return {};
    double x, y, z, X, Y, Z;
    bounds.Get(x, y, z, X, Y, Z);
    return {x, y, z, X, Y, Z};
}
}
