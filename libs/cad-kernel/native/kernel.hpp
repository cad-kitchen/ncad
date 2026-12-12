// Instances returned by value are owned by JavaCPP. All builders and handles below use OCCT RAII.
#pragma once
#include <BRepAdaptor_Curve.hxx>
#include <BRepAdaptor_Surface.hxx>
#include <BRepAlgoAPI_Common.hxx>
#include <BRepAlgoAPI_Cut.hxx>
#include <BRepAlgoAPI_Fuse.hxx>
#include <BRepAlgoAPI_Section.hxx>
#include <BRepBndLib.hxx>
#include <BRepBuilderAPI_Copy.hxx>
#include <BRepBuilderAPI_MakeEdge.hxx>
#include <BRepBuilderAPI_MakeFace.hxx>
#include <BRepBuilderAPI_MakeWire.hxx>
#include <BRepBuilderAPI_Transform.hxx>
#include <BRepCheck_Analyzer.hxx>
#include <BRepLib.hxx>
#include <BRepMesh_IncrementalMesh.hxx>
#include <BRepOffsetAPI_MakePipeShell.hxx>
#include <BRepPrimAPI_MakeBox.hxx>
#include <BRepPrimAPI_MakePrism.hxx>
#include <BRepTools_WireExplorer.hxx>
#include <BRep_Tool.hxx>
#include <GC_MakeArcOfCircle.hxx>
#include <GeomConvert.hxx>
#include <GeomConvert_BSplineCurveToBezierCurve.hxx>
#include <Geom_BezierCurve.hxx>
#include <Geom_TrimmedCurve.hxx>
#include <HLRAlgo_Projector.hxx>
#include <HLRBRep_Algo.hxx>
#include <HLRBRep_HLRToShape.hxx>
#include <Poly_Triangulation.hxx>
#include <TopExp_Explorer.hxx>
#include <TopoDS.hxx>
#include <algorithm>
#include <cmath>
#include <gp_Circ.hxx>
#include <gp_Pln.hxx>
#include <limits>
#include <stdexcept>
#include <string>
#include <vector>

namespace ncad {
inline gp_Pnt point(const double *p) {
    return {p[0], p[1], p[2]};
}
inline gp_Dir direction(const double *p) {
    return {p[0], p[1], p[2]};
}
inline void require(bool ok, const char *message) {
    if (!ok)
        throw std::invalid_argument(message);
}

inline TopoDS_Shape copyShape(const TopoDS_Shape& shape) {
    return BRepBuilderAPI_Copy(shape, true, false).Shape();
}
inline TopoDS_Wire copyPath(const TopoDS_Wire &path) {
    return TopoDS::Wire(copyShape(path));
}
inline TopoDS_Face copyFace(const TopoDS_Face &face) {
    return TopoDS::Face(copyShape(face));
}

// Triangulates an owned shape and packs its faces into contiguous buffers.
// Owns both buffers; Java copies them in bulk before this object is destroyed.
class MeshBuffers {
  std::vector<double> positions_;
  std::vector<int> indices_;
  int faces_ = 0;

public:
  MeshBuffers(const TopoDS_Shape& shape, double deflection, double angle) {
    require(!shape.IsNull(), "Cannot mesh a null shape");
    BRepMesh_IncrementalMesh mesher(shape, deflection, false, angle, false);
    require(mesher.IsDone(), "OCC tessellation failed");
    std::size_t nodes = 0, triangles = 0;
    // Count first to allocate each buffer once and reject JVM array size overflow.
    for (TopExp_Explorer it(shape, TopAbs_FACE); it.More(); it.Next()) {
      TopLoc_Location location;
      const auto mesh = BRep_Tool::Triangulation(TopoDS::Face(it.Current()), location);
      require(!mesh.IsNull(), "A face has no triangulation");
      nodes += static_cast<std::size_t>(mesh->NbNodes());
      triangles += static_cast<std::size_t>(mesh->NbTriangles());
      require(std::max(nodes, triangles) <= std::numeric_limits<int>::max() / 3,
              "Mesh exceeds JVM array size limit");
      ++faces_;
    }
    positions_.reserve(nodes * 3);
    indices_.reserve(triangles * 3);
    for (TopExp_Explorer it(shape, TopAbs_FACE); it.More(); it.Next()) {
      const TopoDS_Face face = TopoDS::Face(it.Current());
      TopLoc_Location location;
      const auto mesh = BRep_Tool::Triangulation(face, location);
      const gp_Trsf transform = location.Transformation();
      const int offset = static_cast<int>(positions_.size() / 3);
      for (int i = 1; i <= mesh->NbNodes(); ++i) {
        gp_Pnt point = mesh->Node(i);
        point.Transform(transform);
        positions_.insert(positions_.end(), {point.X(), point.Y(), point.Z()});
      }
      const bool reversed = face.Orientation() == TopAbs_REVERSED;
      for (int i = 1; i <= mesh->NbTriangles(); ++i) {
        const Poly_Triangle& triangle = mesh->Triangle(i);
        indices_.push_back(offset + triangle.Value(1) - 1);
        indices_.push_back(offset + triangle.Value(reversed ? 3 : 2) - 1);
        indices_.push_back(offset + triangle.Value(reversed ? 2 : 3) - 1);
      }
    }
  }

  int positionCount() const { return static_cast<int>(positions_.size()); }
  int indexCount() const { return static_cast<int>(indices_.size()); }
  int faceCount() const { return faces_; }
  const double* positions() const { return positions_.data(); }
  const int* indices() const { return indices_.data(); }
};

class PathBuilder {
    gp_Pnt first, last;
    BRepBuilderAPI_MakeWire wire;

  public:
    explicit PathBuilder(const double *p) : first(point(p)), last(first) {}
    void line(const double *to) {
        gp_Pnt next = point(to);
        wire.Add(BRepBuilderAPI_MakeEdge(last, next).Edge());
        last = next;
    }
    void arc(const double *via, const double *to) {
        gp_Pnt next = point(to);
        auto curve = GC_MakeArcOfCircle(last, point(via), next).Value();
        wire.Add(BRepBuilderAPI_MakeEdge(curve).Edge());
        last = next;
    }
    void bezier(const std::vector<double> &controls, const double *to) {
        gp_Pnt next = point(to);
        NCollection_Array1<gp_Pnt> poles(1, int(controls.size() / 3) + 2);
        poles.SetValue(1, last);
        for (int i = 0; i < poles.Length() - 2; ++i)
            poles.SetValue(i + 2, point(&controls[3 * i]));
        poles.SetValue(poles.Upper(), next);
        occ::handle<Geom_BezierCurve> curve = new Geom_BezierCurve(poles);
        wire.Add(BRepBuilderAPI_MakeEdge(curve).Edge());
        last = next;
    }
    TopoDS_Wire finish(bool closed) {
        if (closed && !last.IsEqual(first, Precision::Confusion()))
            wire.Add(BRepBuilderAPI_MakeEdge(last, first).Edge());
        return wire.Wire();
    }
};

inline TopoDS_Face region(const TopoDS_Wire &wire) {
    require(wire.Closed(), "region requires a closed path");
    auto face = BRepBuilderAPI_MakeFace(wire, true).Face();
    require(BRepCheck_Analyzer(face).IsValid(), "invalid planar boundary");
    return face;
}
inline TopoDS_Wire circle(const gp_Ax2 &axis, double radius) {
    return BRepBuilderAPI_MakeWire(BRepBuilderAPI_MakeEdge(gp_Circ(axis, radius)).Edge()).Wire();
}
inline TopoDS_Face disk(const double *center, const double *normal, double radius) {
    return region(circle(gp_Ax2(point(center), direction(normal)), radius));
}
inline TopoDS_Shape extrude(const TopoDS_Face &face, const double *v) {
    gp_Vec vector(v[0], v[1], v[2]);
    auto normal = BRepAdaptor_Surface(face).Plane().Axis().Direction();
    require(std::abs(vector.Dot(normal)) > Precision::Confusion(),
            "extrusion must leave the profile plane");
    return BRepPrimAPI_MakePrism(face, vector).Shape();
}
inline TopoDS_Shape sweep(double radius, const TopoDS_Wire &path) {
    BRepTools_WireExplorer edges(path);
    BRepAdaptor_Curve first(edges.Current());
    gp_Pnt start;
    gp_Vec tangent;
    first.D1(first.FirstParameter(), start, tangent);
    BRepOffsetAPI_MakePipeShell pipe(path);
    pipe.SetMode(false);
    pipe.SetTransitionMode(BRepBuilderAPI_RightCorner);
    pipe.Add(circle(gp_Ax2(start, gp_Dir(tangent)), radius));
    pipe.Build();
    pipe.Check();
    require(pipe.MakeSolid(), "could not close the sweep into a solid");
    return pipe.Shape();
}
template <class Op> TopoDS_Shape booleanShape(const TopoDS_Shape &left, const TopoDS_Shape &right) {
    NCollection_List<TopoDS_Shape> arguments, tools;
    arguments.Append(left);
    tools.Append(right);
    Op op;
    op.SetArguments(arguments);
    op.SetTools(tools);
    op.SetNonDestructive(true);
    op.Build();
    return op.Shape();
}
inline TopoDS_Shape cut(const TopoDS_Shape &a, const TopoDS_Shape &b) {
    return booleanShape<BRepAlgoAPI_Cut>(a, b);
}
inline TopoDS_Shape transform(const TopoDS_Shape &shape, const double *m) {
    gp_Trsf tr;
    tr.SetValues(m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7], m[8], m[9], m[10], m[11]);
    return BRepBuilderAPI_Transform(shape, tr, true).Shape();
}
inline TopoDS_Wire movePath(const TopoDS_Wire &path, const double *m) {
    return TopoDS::Wire(transform(path, m));
}
inline TopoDS_Face moveFace(const TopoDS_Face &face, const double *m) {
    return TopoDS::Face(transform(face, m));
}

struct Curve {
    int source;
    std::string kind;
    std::vector<double> coords, weights;
};
struct Drawing {
    std::vector<Curve> edges;
    int size() const { return int(edges.size()); }
    int source(int i) const { return edges.at(i).source; }
    std::string kind(int i) const { return edges.at(i).kind; }
    std::vector<double> coords(int i) const { return edges.at(i).coords; }
    std::vector<double> weights(int i) const { return edges.at(i).weights; }

    void append(const TopoDS_Shape &shape, int source, const gp_Ax2 &frame) {
        if (shape.IsNull())
            return;
        BRepLib::BuildCurves3d(shape);
        auto xy = [&](Curve &curve, const gp_Pnt &p) {
            gp_Vec delta(frame.Location(), p);
            curve.coords.push_back(delta.Dot(frame.XDirection()));
            curve.coords.push_back(delta.Dot(frame.YDirection()));
        };
        for (TopExp_Explorer it(shape, TopAbs_EDGE); it.More(); it.Next()) {
            auto edge = TopoDS::Edge(it.Current());
            if (BRep_Tool::Degenerated(edge))
                continue;
            BRepAdaptor_Curve c(edge);
            double a = c.FirstParameter(), b = c.LastParameter();
            auto start = c.Value(a), end = c.Value(b);
            Curve out{source, "", {}, {}};
            if (c.GetType() == GeomAbs_Line) {
                out.kind = "line";
                xy(out, start);
                xy(out, end);
            } else if (c.GetType() == GeomAbs_Circle) {
                if (std::abs((b - a) - 2 * std::acos(-1.0)) < Precision::Angular()) {
                    out.kind = "circle";
                    xy(out, c.Circle().Location());
                    out.coords.push_back(c.Circle().Radius());
                } else {
                    out.kind = "arc";
                    xy(out, start);
                    xy(out, c.Value((a + b) / 2));
                    xy(out, end);
                }
            } else {
                // Preserve trimmed domains and rational conics; one output edge per Bezier span.
                auto spatialCurve = BRep_Tool::Curve(edge, a, b);
                auto spline =
                    GeomConvert::CurveToBSplineCurve(new Geom_TrimmedCurve(spatialCurve, a, b));
                GeomConvert_BSplineCurveToBezierCurve spans(spline);
                for (int i = 1; i <= spans.NbArcs(); ++i) {
                    auto arc = spans.Arc(i);
                    Curve bezier{source, "bezier", {}, {}};
                    for (int j = 1; j <= arc->NbPoles(); ++j) {
                        xy(bezier, arc->Pole(j));
                        if (arc->IsRational())
                            bezier.weights.push_back(arc->Weight(j));
                    }
                    edges.push_back(std::move(bezier));
                }
                continue;
            }
            edges.push_back(std::move(out));
        }
    }
};

inline gp_Ax2 frame(const double *p) {
    auto n = direction(p + 3), x = direction(p + 6);
    require(n.IsNormal(x, 1e-8), "plane x-axis must be perpendicular to normal");
    return gp_Ax2(point(p), n, x);
}
inline TopoDS_Shape clip(const TopoDS_Shape &shape, const gp_Ax2 &f, double front, double back) {
    // Bounds in view coordinates let us construct a finite clipping solid in any plane.
    gp_Trsf toLocal;
    toLocal.SetTransformation(gp_Ax3(f));
    auto local = shape.Moved(TopLoc_Location(toLocal));
    Bnd_Box box;
    BRepBndLib::AddOptimal(local, box, false, false);
    if (box.IsVoid())
        return {};
    double x, y, z, X, Y, Z;
    box.Get(x, y, z, X, Y, Z);
    if (Z < -back || z > front)
        return {};
    if (z >= -back && Z <= front)
        return shape;
    double margin = 1.0 + Precision::Confusion();
    auto window = BRepPrimAPI_MakeBox(gp_Pnt(x - margin, y - margin, -back),
                                      gp_Pnt(X + margin, Y + margin, front))
                      .Shape();
    return booleanShape<BRepAlgoAPI_Common>(shape,
                                            window.Moved(TopLoc_Location(toLocal.Inverted())));
}

struct Targets {
    std::vector<TopoDS_Shape> shapes;
    void add(const TopoDS_Shape &shape) { shapes.push_back(shape); }
    TopoDS_Shape fuse() const {
        auto result = shapes.at(0);
        for (size_t i = 1; i < shapes.size(); ++i)
            result = booleanShape<BRepAlgoAPI_Fuse>(result, shapes[i]);
        return result;
    }
    Drawing section(const double *p) const {
        auto f = frame(p);
        Drawing result;
        for (int i = 0; i < int(shapes.size()); ++i) {
            BRepAlgoAPI_Section section(shapes[i], gp_Pln(f), false);
            section.SetNonDestructive(true);
            section.Approximation(true);
            section.Build();
            result.append(section.Shape(), i, f);
        }
        return result;
    }
    Drawing project(const double *p, double front, double back, bool visibleOnly) const {
        auto f = frame(p);
        occ::handle<HLRBRep_Algo> hlr = new HLRBRep_Algo;
        std::vector<std::pair<int, TopoDS_Shape>> active;
        for (int i = 0; i < int(shapes.size()); ++i) {
            auto shape = clip(shapes[i], f, front, back);
            if (!shape.IsNull() && TopExp_Explorer(shape, TopAbs_FACE).More()) {
                active.emplace_back(i, shape);
                hlr->Add(shape);
            }
        }
        Drawing result;
        if (active.empty())
            return result;
        hlr->Projector(HLRAlgo_Projector(f));
        hlr->Update();
        hlr->Hide();
        HLRBRep_HLRToShape lines(hlr);
        // HLR has already mapped these edges into the view's XY coordinate system.
        gp_Ax2 xy(gp::XOY());
        for (const auto &[id, s] : active) {
            result.append(lines.VCompound(s), id, xy);
            result.append(lines.Rg1LineVCompound(s), id, xy);
            result.append(lines.OutLineVCompound(s), id, xy);
            if (!visibleOnly) {
                result.append(lines.HCompound(s), id, xy);
                result.append(lines.Rg1LineHCompound(s), id, xy);
                result.append(lines.OutLineHCompound(s), id, xy);
            }
        }
        return result;
    }
};
} // namespace ncad
