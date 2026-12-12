(ns ncad.cad-kernel.interface
  "Clojure operations for the Java CAD kernel. Shape results belong to the caller.

  The examples in the function docstrings use this REPL alias:
    (require '[ncad.cad-kernel.interface :as cad])"
  (:require [ncad.cad-kernel.schema :as schema])
  (:import [ncad.kernel CadKernel Drawings Drawings$Curve2$Arc Drawings$Curve2$Bezier Drawings$Curve2$Circle
            Drawings$Curve2$Line Drawings$Drawing Drawings$Drawing$Edge Drawings$Projection
            Measurements Measurements$Bounds3 Shape Shape$Body Shape$ClosedWire Shape$Face Shape$Wire
            Tessellation Tessellation$Mesh Tessellation$MeshOptions Transforms]
           [ncad.kernel.geometry Coordinates$Point2 Coordinates$Point3 Coordinates$Vector3 Plane Radius
            RigidTransform Segment$Arc Segment$Bezier Segment$Line]))

(def path-schema "Malli schema for the argument to path." schema/PathSpec)
(def drawing-schema "Malli schema for the EDN returned by section and project." schema/Drawing)

(defn- expect [^Class klass value]
  (when-not (instance? klass value)
    (throw (IllegalArgumentException. (str "Expected " (.getSimpleName klass)))))
  value)

(defn- point3 [[x y z]]
  (Coordinates$Point3. (double x) (double y) (double z)))

(defn- vector3 [[x y z]]
  (Coordinates$Vector3. (double x) (double y) (double z)))

(defn- radius [value]
  (Radius. (double value)))

(defn- path-segment [{:keys [kind via controls to]}]
  (cond
    (= kind :line) (Segment$Line. (point3 to))
    (= kind :arc) (Segment$Arc. (point3 via) (point3 to))
    :else (Segment$Bezier. (mapv point3 controls) (point3 to))))

(defn path
  "Build an owned wire from :start and :line/:arc/:bezier segments.
  When :closed? is true, add a closing line if needed.

  Example:
    (with-open [wire (cad/path {:start [0 0 0]
                                :segments [{:kind :line
                                            :to [10 0 0]}]})]
      (cad/bounds wire))"
  [spec]
  (schema/check! path-schema spec)
  (let [{:keys [start segments closed?]} spec
        start (point3 start)
        segments (mapv path-segment segments)]
    (if closed?
      (CadKernel/closedWire start segments)
      (CadKernel/wire start segments))))

(defn region
  "Make an owned planar face from a closed wire or a circle description.

  Example:
    (with-open [face (cad/region {:kind :circle
                                  :center [0 0 0]
                                  :normal [0 0 1]
                                  :radius 2})]
      (cad/bounds face))"
  [boundary]
  (if (map? boundary)
    (let [{:keys [center normal] r :radius} boundary]
      (schema/check! schema/CircleBoundary boundary)
      (CadKernel/disk (point3 center) (vector3 normal) (radius r)))
    (CadKernel/region (expect Shape$ClosedWire boundary))))

(defn cylinder
  "Build an owned cylinder with its base at :center and axis along :normal.

  Example:
    (with-open [body (cad/cylinder {:center [0 0 0]
                                    :normal [0 0 1]
                                    :radius 2
                                    :height 10})]
      (cad/volume body))"
  [{:keys [center normal height] r :radius :as props}]
  (schema/check! schema/Cylinder props)
  (CadKernel/cylinder (point3 center) (vector3 normal) (radius r) (double height)))

(defn extrude
  "Extrude a planar face along an XYZ displacement and return an owned body.

  Example:
    (with-open [face (cad/region {:kind :circle
                                  :center [0 0 0]
                                  :normal [0 0 1]
                                  :radius 2})
                body (cad/extrude face [0 0 10])]
      (cad/volume body))"
  [face displacement]
  (schema/check! schema/Point3 displacement)
  (CadKernel/extrude (expect Shape$Face face) (vector3 displacement)))

(defn sweep
  "Sweep a circular profile along a wire and return an owned body.

  Example:
    (with-open [spine (cad/path {:start [0 0 0]
                                 :segments [{:kind :line
                                             :to [10 0 0]}
                                            {:kind :arc
                                             :via [15 5 0]
                                             :to [10 10 0]}]})
                bar (cad/sweep {:kind :circle
                                :radius 1} spine)]
      (cad/volume bar))"
  [profile spine]
  (schema/check! schema/CircleProfile profile)
  (CadKernel/sweep (radius (:radius profile)) (expect Shape$Wire spine)))

(defn body?
  "Return true if shape is an OCC body. This does not check whether it is open.

  Example:
    (with-open [face (cad/region {:kind :circle
                                  :center [0 0 0]
                                  :normal [0 0 1]
                                  :radius 2})
                body (cad/extrude face [0 0 10])]
      (mapv cad/body? [face body]))"
  [shape]
  (instance? Shape$Body shape))

(defn cut
  "Subtract tool from body and return an owned result. The inputs stay open.

  Example:
    (with-open [body (cad/cylinder {:center [0 0 0]
                                    :normal [0 0 1]
                                    :radius 4
                                    :height 10})
                tool (cad/cylinder {:center [0 0 -1]
                                    :normal [0 0 1]
                                    :radius 2
                                    :height 12})
                ring (cad/cut body tool)]
      (cad/volume ring))"
  [body tool]
  (CadKernel/cut (expect Shape$Body body) (expect Shape$Body tool)))

(defn volume
  "Measure an OCC body in cubic millimetres.

  Example:
    (with-open [body (cad/cylinder {:center [0 0 0]
                                    :normal [0 0 1]
                                    :radius 2
                                    :height 10})]
      (cad/volume body))"
  [body]
  (Measurements/volume (expect Shape$Body body)))

(defn- xyz [^Coordinates$Point3 p]
  [(.x p) (.y p) (.z p)])

(defn bounds
  "Return conservative OCC bounds as [min max] XYZ vectors, or nil for an empty shape.

  Example:
    (with-open [wire (cad/path {:start [0 0 0]
                                :segments [{:kind :line
                                            :to [10 20 30]}]})]
      (cad/bounds wire))"
  [shape]
  (when-let [^Measurements$Bounds3 bounds (.orElse (Measurements/bounds (expect Shape shape)) nil)]
    [(xyz (.minimum bounds)) (xyz (.maximum bounds))]))

(defn- mesh-options [options]
  (schema/check! schema/Tessellation options)
  (Tessellation$MeshOptions. (double (:deflection options)) (double (:angular-deflection options))))

(defn- mesh-options-edn [^Tessellation$MeshOptions options]
  {:deflection (.deflection options) :angular-deflection (.angularDeflection options)})

(defn tessellation-options
  "Validate and normalize the linear deflection in mm and angular deflection in radians.

  Example:
    (cad/tessellation-options {:deflection 0.5
                               :angular-deflection 0.3})"
  [options]
  (mesh-options-edn (mesh-options options)))

(defn copy-shape
  "Return an owned OCC copy with geometry and topology independent of the input.

  Example:
    (with-open [copy (with-open [original (cad/path {:start [0 0 0]
                                                      :segments [{:kind :line
                                                                  :to [10 0 0]}]})]
                       (cad/copy-shape original))]
      (cad/bounds copy))"
  [shape]
  (Transforms/copy ^Shape (expect Shape shape)))

(defn- mesh-edn [options ^Tessellation$Mesh mesh]
  (assoc (mesh-options-edn options)
         :positions (.positions mesh)
         :indices (.indices mesh)
         :vertex-count (.vertexCount mesh)
         :triangle-count (.triangleCount mesh)
         :face-count (.faceCount mesh)))

(defn tessellate!
  "Tessellate an exclusively owned shape in place. Return independent JVM primitive arrays and counts.

  Example:
    (with-open [body (cad/cylinder {:center [0 0 0]
                                    :normal [0 0 1]
                                    :radius 2
                                    :height 10})]
      (:triangle-count (cad/tessellate! body {:deflection 0.5
                                             :angular-deflection 0.3})))"
  [shape options]
  (let [options (mesh-options options)]
    (mesh-edn options (Tessellation/meshOwned (expect Shape shape) options))))

(defn tessellate
  "Tessellate a copy of shape without modifying the original.
  Return :positions as double[], :indices as int[], and mesh counts.

  Example:
    (with-open [body (cad/cylinder {:center [0 0 0]
                                    :normal [0 0 1]
                                    :radius 2
                                    :height 10})]
      (let [mesh (cad/tessellate body {:deflection 0.5
                                      :angular-deflection 0.3})]
        (select-keys mesh [:vertex-count :triangle-count])))"
  [shape options]
  (let [options (mesh-options options)]
    (mesh-edn options (Tessellation/mesh (expect Shape shape) options))))

(defn fuse
  "Union a nonempty vector of OCC bodies and return an owned result.

  Example:
    (let [spec {:center [0 0 0]
                :normal [0 0 1]
                :radius 2
                :height 10}]
      (with-open [a (cad/cylinder spec)
                  b (cad/cylinder (assoc spec :center [2 0 0]))
                  joined (cad/fuse [a b])]
        (cad/volume joined)))"
  [bodies]
  (schema/check! schema/Shapes bodies)
  (CadKernel/fuse (mapv #(expect Shape$Body %) bodies)))

(defn rigid-transform
  "Validate a row-major 4x4 matrix and return a Java RigidTransform.
  Put the translation in the last column.

  Example:
    (cad/rigid-transform [[1 0 0 20]
                          [0 1 0 -5]
                          [0 0 1 10]
                          [0 0 0 1]])"
  [matrix]
  (schema/check! schema/TransformMatrix matrix)
  (RigidTransform. (double-array (mapcat identity matrix))))

(defn transform
  "Apply a rigid row-major 4x4 matrix and return an owned shape of the same type.

  Example:
    (with-open [wire (cad/path {:start [0 0 0]
                                :segments [{:kind :line
                                            :to [10 0 0]}]})
                moved (cad/transform wire [[1 0 0 20]
                                           [0 1 0 -5]
                                           [0 0 1 10]
                                           [0 0 0 1]])]
      (cad/bounds moved))"
  [shape matrix]
  (Transforms/apply ^Shape (expect Shape shape) (rigid-transform matrix)))

(defn- plane-value [{:keys [origin normal x-axis]}]
  (Plane. (point3 origin) (vector3 normal) (vector3 x-axis)))

(defn- xy [^Coordinates$Point2 point]
  [(.x point) (.y point)])

(defn- curve-edn [curve]
  (cond
    (instance? Drawings$Curve2$Line curve)
    (let [^Drawings$Curve2$Line line curve]
      {:kind :line :a (xy (.a line)) :b (xy (.b line))})

    (instance? Drawings$Curve2$Arc curve)
    (let [^Drawings$Curve2$Arc arc curve]
      {:kind :arc :a (xy (.a arc)) :via (xy (.via arc)) :b (xy (.b arc))})

    (instance? Drawings$Curve2$Circle curve)
    (let [^Drawings$Curve2$Circle circle curve]
      {:kind :circle :center (xy (.center circle)) :radius (.millimetres (.radius circle))})

    :else
    (let [^Drawings$Curve2$Bezier bezier curve]
      (cond-> {:kind :bezier :poles (mapv xy (.poles bezier))}
        (seq (.weights bezier)) (assoc :weights (vec (.weights bezier)))))))

(defn- view-shapes [targets]
  (schema/check! schema/Targets targets)
  (mapv #(expect Shape (:shape %)) targets))

(defn- drawing-edn [targets ^Drawings$Drawing drawing]
  {:edges (mapv (fn [^Drawings$Drawing$Edge edge]
                  {:source (:source (targets (.sourceIndex edge)))
                   :curve (curve-edn (.curve edge))})
                (.edges drawing))})

(defn section
  "Intersect targets with the view's :plane and return EDN edges with their :source.
  Projection depth does not affect the section.

  Example:
    (with-open [body (cad/cylinder {:center [0 0 0]
                                    :normal [0 0 1]
                                    :radius 2
                                    :height 10})]
      (cad/section [{:source {:body-id :post}
                     :shape body}]
                   {:plane {:origin [0 0 5]
                            :normal [0 0 1]
                            :x-axis [1 0 0]}}))"
  [targets view]
  (schema/check! schema/Section view)
  (drawing-edn targets (Drawings/section (view-shapes targets) (plane-value (:plane view)))))

(defn project
  "Project targets within the view's :depth onto its :plane and return EDN edges with their :source.
  Set :hidden-line? to false to include hidden edges.

  Example:
    (with-open [body (cad/cylinder {:center [0 0 0]
                                    :normal [0 0 1]
                                    :radius 2
                                    :height 10})]
      (cad/project [{:source {:body-id :post}
                     :shape body}]
                   {:plane {:origin [0 0 10]
                            :normal [0 0 1]
                            :x-axis [1 0 0]}
                    :depth {:front 0
                            :back 10}}))"
  [targets view]
  (schema/check! schema/Projection view)
  (let [{:keys [plane hidden-line?] :or {hidden-line? true} {:keys [front back]} :depth} view]
    (drawing-edn targets (Drawings/project (view-shapes targets)
                                           (Drawings$Projection. (plane-value plane)
                                                                 (double front) (double back)
                                                                 hidden-line?)))))

(defmethod print-method Shape
  [_ ^java.io.Writer out]
  (.write out "#<ncad/shape>"))

(comment
  ;; Evaluate one example at a time in the dev REPL after building the JNI library.

  ;; The extruded body remains usable after the input face has been closed.
  (with-open [body (with-open [face (region {:kind :circle
                                             :center [0 0 0]
                                             :normal [0 0 1]
                                             :radius 2})]
                     (extrude face [0 0 10]))]
    {:volume-mm3 (volume body)
     :bounds-mm (bounds body)})

  ;; Make a slab, cut a through-hole, and compare the true section with a projection.
  (let [outline {:start [0 0 0]
                 :closed? true
                 :segments [{:kind :line
                             :to [100 0 0]}
                            {:kind :line
                             :to [100 80 0]}
                            {:kind :line
                             :to [0 80 0]}]}]
    (with-open [wire (path outline)
                face (region wire)
                slab (extrude face [0 0 20])
                tool (cylinder {:center [50 40 -1]
                                :normal [0 0 1]
                                :radius 10
                                :height 22})
                result (cut slab tool)]
      (let [targets [{:source {:body-id "slab"}
                      :shape result}]
            view {:plane {:origin [0 0 10]
                          :normal [0 0 1]
                          :x-axis [1 0 0]}
                  :depth {:front 10
                          :back 10}}]
        {:volume-mm3 (volume result)
         :removed-mm3 (- (volume slab) (volume result))
         :section (:edges (section targets view))
         :projection (:edges (project targets view))})))

  ;; Sweep a round bar and compare mesh densities. The arrays outlive the OCC body.
  (let [{:keys [coarse fine]}
        (with-open [spine (path {:start [0 0 0]
                                 :segments [{:kind :line
                                             :to [10 0 0]}
                                            {:kind :arc
                                             :via [15 5 0]
                                             :to [10 10 0]}
                                            {:kind :line
                                             :to [0 10 0]}]})
                    bar (sweep {:kind :circle
                                :radius 1} spine)]
          {:coarse (tessellate bar {:deflection 0.5
                                    :angular-deflection 0.8})
           :fine (tessellate bar {:deflection 0.05
                                  :angular-deflection 0.2})})]
    {:triangles [(:triangle-count coarse) (:triangle-count fine)]
     :first-vertices (vec (take 3 (partition 3 (:positions fine))))
     :first-triangle (vec (take 3 (:indices fine)))})
  )
