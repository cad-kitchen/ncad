// OCCT sphere poles are genuine degenerate edges with no spatial curve.
#include "kernel.hpp"
#include <BRepPrimAPI_MakeSphere.hxx>
#include <iostream>

int main() {
    const double start[] = {0, 0, 0}, end[] = {1, 0, 0};
    ncad::PathBuilder path(start);
    path.line(end);
    try {
        ncad::region(path.finish(false));
        std::cerr << "Expected the kernel to reject an open wire\n";
        return 1;
    } catch (const std::invalid_argument &) {
    }

    const auto sphere = BRepPrimAPI_MakeSphere(2.0).Shape();
    int poles = 0;
    ncad::Drawing drawing;
    for (TopExp_Explorer it(sphere, TopAbs_EDGE); it.More(); it.Next()) {
        const auto edge = TopoDS::Edge(it.Current());
        if (BRep_Tool::Degenerated(edge)) {
            ++poles;
            drawing.append(edge, 0, gp::XOY());
        }
    }
    if (poles == 0 || drawing.size() != 0) {
        std::cerr << "Expected sphere poles to produce no drawing edges\n";
        return 1;
    }
}
