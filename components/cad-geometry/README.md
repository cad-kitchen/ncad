# cad-geometry

Converts project snapshots into a 3D scene. The repository handler chooses which bodies and instances to add, replace, or remove. The component applies the changes, owns the OCC bodies, and releases replaced shapes. Multiple instances can share a prototype body, each with its own ID and placement matrix.

The first call to `update-scene` receives `{:kind :initial :after doc}`. Later calls receive `{:kind :update :before old-doc :after doc :edits [...]}`. The handler returns a map with optional `:bodies` and `:instances`. Each collection supports `:put` (a map keyed by string IDs) and `:remove` (a set of IDs). An empty map preserves the scene.

An attached SCI program with geometry must handle both `:initial` and `:update`. The `:default` method below covers both for a document such as `{:radius 5}`.

```clojure
(ns example.geometry
  (:require [ncad.geometry :as g]
            [ncad.kernel :as k]))

(defmethod g/update-scene :default [{:keys [after]}]
  {:bodies {:put {"post" (k/make-entity
                          [:cylinder {:center [0 0 0] :normal [0 0 1]
                                      :radius (:radius after) :height 100}])}}
   :instances {:put {"post-1" {:body-id "post"}}}})
```

## Application API

| Call in `ncad.cad-geometry.interface` | Purpose |
| --- | --- |
| `(open-scene! model project-id update-scene)` | Builds the initial scene and subscribes it to the model. The owner closes the scene. |
| `(open-preview! update-scene)` | Returns `{:scene scene :show! f}`. Call `(f snapshot)` to display the given revision, including earlier revisions. |
| `(build-shape! form)`, `(wire-id id)` | `build-shape!` builds a shape during the handler call and tracks its lifetime. `wire-id` encodes an ID for mesh export and object selection. |
| `(with-scene scene f)`, `(with-targets scene options f)` | Calls `f` with the scene frame or selected instances. In `options`, pass world-space `:bounds` and optional `:select-ids`. Shapes are valid during the call. |
| `(subscribe! scene f)` | Calls `f` with each published revision number and returns a function that unsubscribes. |
| `(open-mesh-store! scene dir options)` | Writes `scene.json` and mesh files, then updates them on publication. Close the returned store to unsubscribe. An optional fourth argument receives publication events. |
| `(mesh-exporter dir options)` | Returns a function that writes mesh files for a scene, reuses meshes for the same body version, and returns a manifest with instance IDs. |

[Interface](src/ncad/cad_geometry/interface.clj) · [Scene patch format](src/ncad/cad_geometry/patch.clj)
