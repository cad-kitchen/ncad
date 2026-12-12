(ns ncad.cad-api.program
  (:require [ncad.cad-api.error :as error]
            [ncad.cad-api.groups :as groups]
            [ncad.cad-api.statistics :as statistics]
            [ncad.cad-api.web-drawing :as web-drawing]
            [ncad.cad-drawing.interface :as drawing]
            [ncad.cad-geometry.interface :as geometry]
            [ncad.cad-kernel.interface :as kernel]
            [ncad.cad-kernel.interface.geometry :as geom]
            [ncad.cad-kernel.interface.tree :as tree]
            [ncad.cad-specification.interface :as specification]
            [ncad.runtime.interface :as runtime])
  (:import [java.lang AutoCloseable]
           [java.nio.charset StandardCharsets]
           [java.util UUID]))

(def ^:dynamic ^:private *volume* nil)

(def ^:private api
  {'ncad.kernel {'make-entity geometry/build-shape! 'extrude-form tree/extrude-form
                 'sweep-form tree/sweep-form 'cut-form tree/cut-form
                 'section kernel/section 'project kernel/project
                 'clipped-edges geom/clipped-edges 'circle-points geom/circle-points
                 'clip-segment geom/clip-segment 'path-points geom/path-points
                 'placement-matrix geom/placement-matrix 'transform-point geom/transform-point}
   'ncad.geometry {'wire-id geometry/wire-id
                   'stable-id #(str (UUID/nameUUIDFromBytes (.getBytes ^String % StandardCharsets/UTF_8)))
                   'volume (fn [id]
                             (when-not *volume*
                               (throw (ex-info "Volume is available during a report calculation." {})))
                             (*volume* id))}
   'ncad.drawing {'text-width-mm drawing/text-width-mm}})

(defn- handler [f]
  (try (f)
       (catch Throwable e
         (when (or (instance? ThreadDeath e)
                   (and (instance? VirtualMachineError e) (not (instance? StackOverflowError e)))) (throw e))
         (let [{:keys [status code]} (runtime/error-data e)]
           (throw (ex-info (or (ex-message e) "Repository handler failed.")
                           {:status (if (#{400 404 409 422} status) status 422)
                            :code (if (simple-keyword? code) code :handler-failed)} e))))))

(defn capabilities [program]
  (let [names #(if-let [f (get program %)] (vec (sort (keys (methods f)))) [])]
    {:geometry (boolean (:update-scene program))
     :views (names :make-view) :groups (names :make-groups)
     :specifications (names :make-specification) :dashboards (names :make-dashboard)}))

(defn load!
  "Load a repository program and validate scene dispatch before preparing previews."
  [files directory]
  (let [{:keys [update-scene]
         :as methods} (handler #(runtime/load-program files api))
        _ (when update-scene
            (doseq [kind [:initial :update]]
              (when-not (get-method update-scene kind)
                (error/fail! 422 :invalid-program
                             (str "ncad.geometry/update-scene has no method for " kind
                                  ". Define that method or provide a :default method.")))))
        scene-handler (or update-scene (constantly {}))
        preview (fn []
                  (let [export! (delay (geometry/mesh-exporter directory {:deflection 0.5
                                                                          :angular-deflection 0.3}))]
                    (assoc (geometry/open-preview! scene-handler)
                           :export! #(@export! %))))]
    (assoc methods :live (delay (preview)) :history (delay (preview)))))

(defn close! [{:keys [live history]}]
  (doseq [preview [live history] :when (realized? preview)]
    (.close ^AutoCloseable (:scene @preview))))

(defn- show [program historical snapshot]
  (let [{:keys [show!] :as preview} @(if historical (:history program) (:live program))]
    (show! snapshot)
    preview))

(defn- report [program {:keys [name frame op]}]
  (let [{:keys [live history]} program
        volume (fn [id]
                 (let [measure (fn [{:keys [bodies]}]
                                 (kernel/volume (or (get bodies id) (throw (ex-info "Unknown body." {:id id})))))]
                   (or (when (realized? live)
                         (geometry/with-scene (:scene @live)
                           #(when (= (:revision frame) (get-in % [:snapshot :revision])) (measure %))))
                       (locking history
                         (geometry/with-scene (:scene (show program true frame)) measure)))))]
    (binding [*volume* volume]
      (case op
        :specifications {:name name :table (specification/calculate (:make-specification program) name frame)}
        :statistics (let [f (:make-dashboard program)
                          name (or name (first (:dashboards (capabilities program))))]
                      (when-not (and f (get-method f name))
                        (throw (ex-info "Unknown dashboard." {:code :unknown-dashboard})))
                      {:name name :charts (statistics/calculate f name frame)})))))

(defn- invoke [{:keys [make-groups make-view] :as program}
               {:keys [op frame historical request project-id selector] :as call}]
  (case op
    :groups (groups/query make-groups frame selector)
    (:specifications :statistics) (assoc (report program call) :revision (:revision frame))
    (let [history? (or historical (and (= op :drawing) (not (:update-scene program))))
          preview (if history? (:history program) (:live program))]
      (locking preview
        (let [{:keys [scene export!]} (if (and (= op :drawing) (not history?))
                                        @preview
                                        (show program history? frame))]
          (case op
            (:sync :manifest) (export! scene)
            :drawing
            (web-drawing/draw
             {:make-view make-view :scene scene :expected-revision (:revision frame) :project-id project-id
              :resolve-groups (fn [_ filters]
                                (geometry/with-scene scene
                                  #(groups/matching-ids make-groups frame (keys (:instances %)) filters)))}
             request)))))))

(defn invoke! [program call]
  (handler #(runtime/call! program (fn [] (invoke program call)))))
