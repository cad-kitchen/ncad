(ns ncad.cad-api.project-settings
  (:require [clojure.edn :as edn]
            [malli.core :as m]
            [ncad.cad-api.error :as error]
            [ncad.cad-api.store :as db]
            [ncad.cad-drawing.interface :as drawing])
  (:import [java.sql ResultSet]))

(def ^:private paper-defaults
  {:text-height-mm 2.5 :tick-length-mm 2.0 :arrow-length-mm 2.0
   :font-family "Geist Mono" :text-width-factor 1.0})

(defn positive-length? [x]
  (and (number? x) (Double/isFinite (double x)) (pos? (double x))))

(defn- effective-paper-style [options]
  (when-not (or (nil? options)
                (and (map? options)
                     (every? #(contains? paper-defaults %) (keys options))
                     (every? positive-length? (vals (dissoc options :font-family)))
                     (or (not (contains? options :font-family))
                         (= "Arial Narrow" (:font-family options))
                         (contains? drawing/font-files (:font-family options)))))
    (throw (ex-info "Choose a supported font and positive paper dimensions and text width factor."
                    {:status 422 :code :invalid-paper-style})))
  (merge paper-defaults options))

(def ^:private valid-settings?
  (let [finite [:fn #(and (number? %) (Double/isFinite (double %)))]
        color [:re #"^#[0-9a-fA-F]{6}$"]]
    (m/validator
     [:map {:closed true}
      [:scene {:optional true} [:map {:closed true}
                              [:model-color {:optional true} color]
                              [:background-color {:optional true} color]
                              [:opacity {:optional true} [:and finite [:fn #(<= 0 % 1)]]]]]
      [:drawing {:optional true} [:map {:closed true}
                                [:style {:optional true} [:enum "gost" "asme"]]
                                [:scale {:optional true} [:maybe [:and finite pos?]]]
                                [:show-boundary {:optional true} :boolean]
                                [:paper-style {:optional true} :map]]]])))

(defn effective [settings]
  (when-not (valid-settings? settings)
    (throw (ex-info "Provide valid 3D colors, opacity, drawing standard and scale."
                    {:status 422 :code :invalid-project-settings})))
  (let [{:keys [scene drawing]} settings]
    {:scene (merge {:model-color "#fcfcf7" :background-color "#f8f8f5" :opacity 1} scene)
     :drawing (assoc (merge {:style "gost" :scale nil :show-boundary false} drawing)
                     :paper-style (effective-paper-style (:paper-style drawing)))}))

(defn- region-plane
  "Resolve the viewer's rectangle or section handles to a plane. The method is independent of the handles."
  [{:keys [mode window section depth] :as request}]
  (let [{:keys [x y width height top]} window
        {:keys [line look bottom]} section
        coordinate? #(and (number? %) (Double/isFinite (double %)) (<= (abs %) 1e9))
        invalid! #(throw (ex-info "Invalid drawing region." {:status 422 :code :invalid-drawing-window}))
        section? (case mode (nil "top" :top) false ("section" :section) true (invalid!))
        [origin normal horizontal w h d]
        (if (and section? (contains? section :line))
          (do
            (when-not (and (vector? line) (= 2 (count line)) (#{"right" "left"} look)
                           (every? #(and (vector? %) (= 2 (count %)) (every? coordinate? %)) line)
                           (every? coordinate? [bottom (:top section)]))
              (invalid!))
            (let [[[ax ay] [bx by]] (if (= "right" look) (rseq line) line)
                  length (Math/hypot (- bx ax) (- by ay))]
              (when (< length 0.01) (invalid!))
              (let [ux (/ (- bx ax) length) uy (/ (- by ay) length)]
                [[ax ay bottom] [uy (- ux) 0] [ux uy 0] length (- (:top section) bottom) depth])))
          (do
            (when-not (and (every? coordinate? [x y width height top]) (<= 0.1 width 1e7) (<= 0.1 height 1e7))
              (invalid!))
            (let [d (:depth window) h (get section :height d)]
              (if-not section?
                [[x y top] [0 0 1] [1 0 0] width height d]
                (do
                  (when-not (coordinate? h) (invalid!))
                  (case (:axis section)
                    (nil "x" :x) [[x (+ y (/ height 2)) (- top h)] [0 -1 0] [1 0 0] width h d]
                    ("y" :y) [[(+ x (/ width 2)) y (- top h)] [1 0 0] [0 1 0] height h d]
                    (invalid!)))))))]
    (assoc request :method (get request :method (if section? "section" "top"))
           :plane {:origin origin :normal normal :x-axis horizontal}
           :width-mm w :height-mm h :depth {:front 0 :back d})))

(defn drawing-request [defaults request]
  (let [{:keys [format style scale show-boundary paper-style] :as options} (merge defaults request)
        format (case format (nil "data" :data) :data ("webgl" :webgl) :webgl
                     (throw (ex-info "Unknown drawing format." {:status 422 :code :invalid-drawing-format})))
        style (get {"gost" :gost "asme" :asme :gost :gost :asme :asme} (or style :gost))
        paper (if (or (nil? paper-style) (map? paper-style))
                (merge (:paper-style defaults) paper-style)
                paper-style)
        {:keys [method width-mm height-mm] :as view}
        (drawing/check-view! (if (contains? request :plane) options (region-plane options)))]
    (when-not style
      (throw (ex-info "Unknown drawing style." {:status 422 :code :invalid-drawing-window})))
    (when-not (or (nil? scale) (positive-length? scale))
      (throw (ex-info "View scale must be a positive numeric denominator." {:status 422 :code :invalid-view-scale})))
    (when-not (or (nil? show-boundary) (boolean? show-boundary))
      (throw (ex-info "show-boundary must be a boolean." {:status 422 :code :invalid-view-boundary})))
    {:format format
     :view (assoc (select-keys view [:method :plane :width-mm :height-mm :depth :hidden-line?])
                  :name (or (:name view) method) :style style :filters (or (:filters view) [])
                  :paper-style (effective-paper-style paper)
                  :scale (if scale (double scale) (max 1.0 (/ (max width-mm height-mm) 135.0))))}))

(def default-views
  [{:id "top" :name "Top view"} {:id "x" :name "Section A–A"} {:id "y" :name "Section B–B"}])

(def default-view-ids (set (map :id default-views)))

(def saved-view?
  (let [n [:fn #(and (number? %) (Double/isFinite (double %)))]
        point [:tuple n n n]
        plan [:map {:closed true} [:origin point] [:normal point] [:x-axis point]]
        window [:map {:closed true} [:x n] [:y n] [:width n] [:height n] [:top n] [:depth n]]
        section [:map {:closed true} [:line [:tuple [:tuple n n] [:tuple n n]]]
                 [:top n] [:bottom n] [:look [:enum "left" "right"]]]
        values [:vector [:maybe :string]]
        opt {:optional true}]
    (m/validator
     [:map {:closed true} [:name :string] [:method opt :string] [:mode opt [:enum "top" "section"]]
      [:plane opt plan] [:width-mm opt n] [:height-mm opt n] [:window opt window] [:section opt section]
      [:depth opt [:or n [:map {:closed true} [:front n] [:back n]]]]
      [:hidden-line? opt :boolean] [:format opt [:enum "data" "webgl"]]
      [:style opt [:enum "gost" "asme"]] [:scale opt [:maybe n]]
      [:show-boundary opt :boolean] [:paper-style opt [:fn #(try (effective-paper-style %) true
                                                                 (catch clojure.lang.ExceptionInfo _ false))]]
      [:filters opt [:vector [:map {:closed true} [:source [:= "method"]] [:key :string]
                              [:label opt :string] [:include opt values] [:exclude opt values]]]]])))

(defn scene-views [store project-id]
  (db/query store (fn [^ResultSet row]
                 {:id (.getString row 1) :version (.getInt row 2) :view (edn/read-string (.getString row 3))})
         "SELECT substr(id,7), version, definition FROM ncad_views
          WHERE workspace=? AND project_id=? AND id LIKE 'scene:%' ORDER BY created_at,id" project-id))

(defn views [store project-id]
  ;; A nil definition records that this project removed one of the implicit defaults.
  (let [rows (db/query store (fn [^ResultSet row]
                              (let [entry {:id (.getString row 1) :version (.getInt row 2)}
                                    text (.getString row 3)]
                                (try (assoc entry :view (edn/read-string text))
                                     (catch RuntimeException _ (assoc entry :invalid true)))))
                    "SELECT id, version, definition FROM ncad_views WHERE workspace=? AND project_id=? AND id NOT LIKE 'scene:%' ORDER BY created_at,id"
                    project-id)
        removed (into #{} (comp (filter #(contains? % :view)) (remove :view) (map :id)) rows)
        invalid (filterv :invalid rows)]
    (cond-> {:defaults (filterv #(not (removed (:id %))) default-views)
             :views (filterv :view rows)}
      (seq invalid) (assoc :invalidViews invalid))))

(defn write-view! [store project-id {:keys [id expectedVersion view]}]
  (let [changed (cond
                  (zero? expectedVersion)
                  (db/execute! store "INSERT INTO ncad_views(workspace, project_id, id, version, definition)
                                   VALUES (?,?,?,1,?) ON CONFLICT DO NOTHING" (:workspace store) project-id id (pr-str view))
                  view
                  (db/execute! store "UPDATE ncad_views SET version=version+1, definition=?
                                   WHERE workspace=? AND project_id=? AND id=? AND version=?"
                            (pr-str view) (:workspace store) project-id id expectedVersion)
                  :else
                  (db/execute! store "DELETE FROM ncad_views WHERE workspace=? AND project_id=? AND id=? AND version=?"
                            (:workspace store) project-id id expectedVersion))]
    (when (and (zero? changed) (not (default-view-ids id)))
      (error/fail! 409 :view-conflict "This view changed in another session. Reload the saved views."))
    {:id id :version (inc expectedVersion) :view view}))

(defn focus-boxes [store project-id]
  (db/query store (fn [^ResultSet row]
                 {:id (.getString row 1) :version (.getInt row 2)
                  :focusBox (edn/read-string (.getString row 3))})
         "SELECT id, version, definition FROM ncad_focus_boxes
          WHERE workspace=? AND project_id=? ORDER BY created_at,id" project-id))

(defn write-focus-box! [store project-id {:keys [id expectedVersion focusBox]}]
  (let [changed (cond
                  (zero? expectedVersion)
                  (db/execute! store "INSERT INTO ncad_focus_boxes(workspace, project_id, id, version, definition)
                                   VALUES (?,?,?,1,?) ON CONFLICT DO NOTHING"
                            (:workspace store) project-id id (pr-str focusBox))
                  focusBox
                  (db/execute! store "UPDATE ncad_focus_boxes SET version=version+1, definition=?
                                   WHERE workspace=? AND project_id=? AND id=? AND version=?"
                            (pr-str focusBox) (:workspace store) project-id id expectedVersion)
                  :else
                  (db/execute! store "DELETE FROM ncad_focus_boxes WHERE workspace=? AND project_id=? AND id=? AND version=?"
                            (:workspace store) project-id id expectedVersion))]
    (when (zero? changed)
      (error/fail! 409 :focus-box-conflict "This section box changed in another session."))
    {:id id :version (inc expectedVersion) :focusBox focusBox}))

(defn project-settings [store project-id]
  (or (first (db/query store (fn [^ResultSet row]
                            {:version (.getInt row 1) :settings (edn/read-string (.getString row 2))})
                    "SELECT version, definition FROM ncad_project_settings WHERE workspace=? AND project_id=?"
                    project-id))
      {:version 0 :settings {}}))

(defn write-project-settings! [store project-id expected-version settings]
  (let [changed (if (zero? expected-version)
                  (db/execute! store "INSERT INTO ncad_project_settings(workspace, project_id, version, definition)
                                   VALUES (?,?,1,?) ON CONFLICT DO NOTHING"
                            (:workspace store) project-id (pr-str settings))
                  (db/execute! store "UPDATE ncad_project_settings SET version=version+1, definition=?
                                   WHERE workspace=? AND project_id=? AND version=?"
                            (pr-str settings) (:workspace store) project-id expected-version))]
    (when (zero? changed)
      (error/fail! 409 :settings-conflict "Project settings changed in another session. Reopen Project settings."))
    {:version (inc expected-version) :settings settings}))
