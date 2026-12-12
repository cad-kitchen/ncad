# cad-kernel

Builds and measures Open CASCADE geometry. It takes coordinates in millimeters, validates its inputs, and calls the Java kernel through JavaCPP. In JVM code, the caller owns the returned OCC shape and closes it with `with-open`. [Java kernel](../../libs/cad-kernel)

## API

| Functions | Input and result |
| --- | --- |
| `path`, `region` | `path` builds a wire from a start point and segments. `region` builds a face from a closed wire or a circle description. |
| `cylinder`, `extrude`, `sweep`, `cut`, `fuse` | Return an OCC body. For example, `extrude` takes a face and a displacement vector, and `cut` takes a body and a tool. |
| `transform`, `copy-shape`, `volume`, `bounds` | `transform` and `copy-shape` return a new shape. `volume` measures a body in mm³. `bounds` returns two XYZ points or `nil` for an empty shape. |
| `section`, `project` | Take a vector of targets such as `{:source {:body-id "bar" :instance-id "bar-1"} :shape shape}` and a view with `:plane`. `section` intersects the plane, and `project` uses `:depth`. Each item in `:edges` keeps the original `:source` map and a planar `:curve`. |
| `tessellate`, `tessellate!` | Take a shape and `{:deflection mm :angular-deflection radians}`. `tessellate` meshes a copy. `tessellate!` requires exclusive ownership of the shape. Both return `:positions` (`double[]`), `:indices` (`int[]`), and counts. |
| `body?`, `rigid-transform`, `tessellation-options` | Check the body type, a 4×4 rigid transform, and mesh options, respectively. The Malli schemas `path-schema` and `drawing-schema` describe the `path` input and `section` and `project` outputs. |

For declarative geometry, `tree/make-entity` accepts a Hiccup form. The following JVM REPL example extrudes a disk and measures the volume of the cylinder.

```clojure
(require '[ncad.cad-kernel.interface :as k]
         '[ncad.cad-kernel.interface.tree :as tree])

(with-open [body (tree/make-entity
                  [:extrude {:displacement [0 0 10]}
                   [:disk {:center [0 0 0] :normal [0 0 1] :radius 2}]])]
  (k/volume body)) ; ≈ 125.66 mm³
```

In `ncad.cad-kernel.interface.geometry`, `clipped-edges` takes a vector of edges, the viewport size `[width height]`, and an approximation tolerance. It returns visible line segments grouped by `:source`. The `:complete-x?` and `:complete-y?` flags indicate whether all approximated geometry for a source fits inside the window along each axis. [JVM operations](src/ncad/cad_kernel/interface.clj) · [Hiccup API](src/ncad/cad_kernel/interface/tree.clj) · [Coordinate operations](src/ncad/cad_kernel/interface/geometry.clj)

Circular edges use the tolerance as a maximum chord error in model units. When a single circular edge needs more than 4096 segments, drawing generation reports `curve-tolerance-unreachable`.
