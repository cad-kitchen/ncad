(ns ncad.cad-geometry.interface
  (:require [ncad.cad-geometry.bodies :as bodies]
            [ncad.cad-geometry.mesh :as mesh]
            [ncad.cad-geometry.patch :as patch]
            [ncad.cad-geometry.scene :as scene]
            [ncad.cad-geometry.targets :as targets]))

(def build-shape!
  "Build a shape owned by the current update-scene invocation."
  patch/build-shape!)

(def open-scene!
  "Build a project scene and subscribe to snapshots. Close it to release the OCC bodies."
  scene/open!)

(def open-preview!
  "Build a scene from explicit snapshots, in either revision order."
  scene/open-preview!)

(defn with-scene
  "Borrow {:snapshot ... :bodies {id shape} :instances {id instance}} during f."
  [scene f]
  (scene/with-frame scene #(f (select-keys % [:snapshot :bodies :instances]))))

(def with-targets
  "Call f with :snapshot and :targets for one revision.
   Supply world :bounds and optionally :select-ids, a function from snapshot to wire IDs.
   The selected shapes are borrowed only for the duration of f."
  targets/with-targets)

(defn subscribe!
  "Notify on-published of the revision number while publishing the scene. Return an unsubscribe function.
   Callbacks should enqueue any work that may block."
  [scene on-published]
  (scene/subscribe! scene on-published))

(defn open-mesh-store!
  "Export the current scene and subscribe to later revisions. Returns an AutoCloseable.
   on-published receives the revision after its manifest has been written."
  ([scene directory options]
   (open-mesh-store! scene directory options (constantly nil)))
  ([scene directory options on-published]
   (mesh/open! scene directory options on-published)))

(def wire-id
  "The string identifying a project entity or instance in a mesh manifest."
  bodies/wire-id)

(defn mesh-exporter
  "Return a synchronous mesh exporter with a cache of the last exported frame."
  [directory options]
  (mesh/exporter directory options))

(def cached-mesh-valid?
  "Check that a cached mesh packet matches the content hash in its relative path."
  mesh/cached-mesh-valid?)

(comment
  ;; Evaluate the following forms in order in the dev REPL.
  (require '[ncad.cad-kernel.interface :as kernel])

  ;; A repository handler can keep one prototype and place it twice.
  ;; Rebuild the prototype when its radius changes. Moving an instance only updates its placement.
  (defn demo-update-scene [{:keys [before after]}]
    (let [{:keys [radius right-x]} after]
      (cond-> {}
        (not= radius (:radius before))
        (assoc :bodies {:put {"post" (build-shape!
                                      [:cylinder {:center [0 0 0]
                                                  :normal [0 0 1]
                                                  :radius radius
                                                  :height 10}])}})

        (nil? before)
        (assoc-in [:instances :put "left"] {:body-id "post"})

        (not= right-x (:right-x before))
        (assoc-in [:instances :put "right"]
                  {:body-id "post"
                   :placement [1 0 0 0 1 0 0 0 1 right-x 0 0]}))))

  (def demo-initial {:revision 0
                     :document {:radius 2
                                :right-x 20}})
  (def demo-moved {:revision 1
                   :document {:radius 2
                              :right-x 35}})
  (def demo-wider {:revision 2
                   :document {:radius 4
                              :right-x 35}})

  ;; No database needed. Try revising the snapshots and stepping backward.
  (let [{:keys [scene show!]} (open-preview! demo-update-scene)]
    (with-open [^java.lang.AutoCloseable scene scene]
      (mapv (fn [frame]
              (show! frame)
              (with-scene scene
                (fn [{:keys [snapshot bodies instances]}]
                  {:revision (:revision snapshot)
                   :volume-mm3 (kernel/volume (get bodies "post"))
                   :instances instances})))
            [demo-initial demo-moved demo-wider demo-initial])))

  ;; Borrow the selected, placed instance for an OCC section. Only EDN leaves the callback.
  (let [{:keys [scene show!]} (open-preview! demo-update-scene)]
    (with-open [^java.lang.AutoCloseable scene scene]
      (show! demo-moved)
      (with-targets scene {:bounds [[25 -6 -1] [50 6 11]]
                           :select-ids (constantly #{"right"})}
        (fn [{:keys [targets]}]
          (kernel/section targets {:plane {:origin [0 0 5]
                                           :normal [0 0 1]
                                           :x-axis [1 0 0]}})))))

  ;; Live scene and mesh export. This example needs the dev PostgreSQL.
  (require '[clojure.data.json :as json]
           '[clojure.java.io :as io]
           '[com.stuartsierra.component :as component]
           '[ncad.cad-model.interface :as cad-model]
           '[ncad.postgres :as pg]
           '[ncad.project :as project])

  (let [config (assoc (pg/env-config) :workspace (str "repl-geometry-" (random-uuid)))
        directory (.toFile (java.nio.file.Files/createTempDirectory
                            "ncad-repl-mesh-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (let [model (component/start (cad-model/cad-model config))]
        (try
          (project/create-project! model "posts" (:document demo-initial))
          (let [published (promise)
                manifest #(json/read-str (slurp (io/file directory "scene.json")) :key-fn keyword)]
            (with-open [scene (open-scene! model "posts" demo-update-scene)
                        _store (open-mesh-store! scene directory
                                                 {:deflection 0.5
                                                  :angular-deflection 0.3}
                                                 #(when (pos? %) (deliver published %)))]
              (let [before (manifest)]
                (project/transact! model "posts" "(fn [doc] (assoc doc :right-x 35))")
                (if-let [revision (deref published 5000 nil)]
                  (let [after (manifest)]
                    {:revision revision
                     :same-mesh? (= (mapv :mesh (:bodies before)) (mapv :mesh (:bodies after)))
                     :bodies (mapv #(select-keys % [:id :mesh :instanceIds :instances]) (:bodies after))})
                  :mesh-export-timed-out))))
          (finally (component/stop model))))
      (finally (run! io/delete-file (reverse (file-seq directory))))))
  )
