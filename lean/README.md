# nCAD contracts in Lean 4

These types describe the intended APIs of the nCAD components. The implementation is in Clojure.

| Component | Contract |
|---|---|
| [cad-model](NCad/Model.lean) | Owns project documents and revisions. Takes a `Document → Document` command, commits changes to the PostgreSQL WAL, and notifies subscribers. |
| [cad-geometry](NCad/Geometry.lean) | Owns the OCC scene. Passes document changes to the user's `update-scene` function and applies the returned additions, replacements, and removals of bodies and instances. |
| [cad-specification](NCad/Specification.lean) | Takes a specification name and a project snapshot and returns a matrix of cells with merges and formatting. |
| [cad-drawing](NCad/Drawing.lean) | Selects a `make-view` method using the selected view's `method` field. Uses the project snapshot and OCC scene at the same revision with the attached build. |

A saved view has a display name and a repository method name. For example, sections A–A and B–B can use the same Slab reinforcement method with different planes. nCAD retrieves the snapshot from the WAL and builds its scene when needed. `ctx.targets` contains OCC bodies that pass the view filters, with their body and instance IDs.

`MakeView` takes a method name and view context and returns a tree of arbitrary nodes. The method can build a section, a projection, or both. Each `DrawingNode` corresponds to `[tag props & children]`. `DrawingNodeProps` describes node properties, and `DrawingNodeProps.Value` describes a single property value.

In the example, the section returns slab geometry and a custom `:rebar/distribution` node. The node records the annotation ID, a reference to the array, and the endpoints of the line in model millimeters.

```lean
import NCad.Drawing
open NCad

def arrayMark : DrawingNode :=
  { tag := "rebar/distribution",
    props := [("id", .text "dist-17"), ("source", .text "array-17"),
              ("from", .vector #[.number 0, .number 0]), ("to", .vector #[.number 1800, .number 0])] }

def slabSection : MakeView := fun _ ctx => do
  let edges ← Kernel.section ctx.targets ctx.view
  return { tag := "drawing", children := #[{ tag := "section", props := [("edges", .edges edges)] }, arrayMark] }

def slabProjection : MakeView := fun _ ctx => do
  let edges ← Kernel.project ctx.targets ctx.view
  return { tag := "drawing", children := #[{ tag := "projection", props := [("edges", .edges edges)] }] }
```

The consumer interprets the tags. The `data` format sends the custom node as `"rebar/distribution"` with all its properties. To render it in the web viewer, define a corresponding `render-node` method in `cad-api`. For built-in annotations, use nodes such as `:line`, `:leader`, or `:dimension/linear` directly.

Geometry receives `initial` on its first build and when a new repository version attaches. It receives `update` for an existing scene. If the scene was published for revision 10 and the next request is for revision 13, `cad-geometry` calls `ncad.diff/changes` on documents 10 and 13. In each change, `path` points to the data and optional `metaPath` points into the node's metadata. The user handler decides which bodies to rebuild.

`Scene` associates a model snapshot with local `bodies` and their `instances`. `ScenePatch` updates both collections atomically, each with its own `put` and `remove`. Moving an instance changes only its `placement` and reuses the body mesh. Visible instances receive the same index in the mesh and drawing before filtering.

`Wal.createProject` stores the project ID and initial document in PostgreSQL. Once the write succeeds, `cad-model` publishes revision 0 in memory. Creating the same ID again returns an error. For each later revision, `Wal.append` stores the project ID, revision number, and command source. `Wal.recover` starts from the saved document and runs the commands in order. A project with no commands recovers at revision 0.

Run the command below from `lean` to type-check all modules.

```sh
lake build
```
