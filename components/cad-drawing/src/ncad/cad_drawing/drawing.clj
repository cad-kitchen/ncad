(ns ncad.cad-drawing.drawing
  (:require [clojure.string :as str]
            [ncad.cad-geometry.interface :as scene]
            [ncad.cad-kernel.interface.geometry :as geom])
  (:import [clojure.lang MultiFn]))

(defn- dispatch-method [method _ctx] method)

(defmulti make-view
  "Build a Hiccup tree by the saved method name."
  dispatch-method)

(defn- method-name? [s]
  (and (string? s) (not (str/blank? s))))

(defn- finite? [x]
  (and (number? x) (Double/isFinite (double x)) (<= (abs x) 1e9)))

(defn- extent? [v] (and (finite? v) (<= 0.01 v 1e7)))

(defn- valid-plane? [{:keys [origin normal x-axis]}]
  (let [dot #(reduce + (map * %1 %2))]
    (and (every? #(and (vector? %) (= 3 (count %)) (every? finite? %)) [origin normal x-axis])
         (every? #(< (abs (- (dot % %) 1.0)) 1e-8) [normal x-axis])
         (< (abs (dot normal x-axis)) 1e-8))))

(defn check-view! [{:keys [method plane width-mm height-mm depth] :as view}]
  (let [{:keys [front back]} depth]
    (when-not (method-name? method)
      (throw (ex-info "Provide a nonblank view method name." {:status 422 :code :invalid-view-method})))
    (when-not (and (valid-plane? plane) (extent? width-mm) (extent? height-mm)
                   (every? #(and (finite? %) (<= 0 %)) [front back]) (extent? (+ front back)))
      (throw (ex-info "Provide an orthonormal view plane, positive width, height and total depth."
                      {:status 422 :code :invalid-drawing-window})))
    view))

(defn- view-bounds [{{:keys [origin normal x-axis]} :plane {:keys [front back]} :depth
                     :keys [width-mm height-mm]}]
  (let [y-axis (geom/cross normal x-axis)]
    (geom/transformed-bounds [[0 0 (- back)] [width-mm height-mm front]]
                             (mapv vector x-axis y-axis normal origin))))

(defn- selected-ids [resolve-groups view expected-revision {:keys [revision document]}]
  (when (and (some? expected-revision) (not= revision expected-revision))
    (throw (ex-info "The scene has changed. Request the latest revision."
                    {:status 409 :code :revision-conflict})))
  (when (seq (:filters view))
    (when-not resolve-groups
      (throw (ex-info "No group resolver is configured for this drawing." {:status 422 :code :invalid-view-filter})))
    (resolve-groups document (:filters view))))

(defn- check-tree! [root]
  ;; Force lazy properties before the borrowed OCC shapes expire.
  ;; A vector inside props is data, never another drawing node.
  (let [budget (volatile! 16000000)]
    (letfn [(visit [v depth node?]
              (when (or (> depth 128) (neg? (vswap! budget - (if (string? v) (inc (count v)) 1))))
                (throw (ex-info "Drawing exceeds the size or nesting limit." {:status 422 :code :invalid-drawing})))
              (cond
                node?
                (do
                  (when-not (and (vector? v) (keyword? (first v)) (map? (second v)))
                    (throw (ex-info "Expected [tag props & children]." {:status 422 :code :invalid-drawing})))
                  (visit (second v) (inc depth) false)
                  (run! #(visit % (inc depth) true) (subvec v 2)))

                (and (coll? v) (not (record? v)))
                (run! #(visit % (inc depth) false) v)

                (not (or (nil? v) (boolean? v) (string? v) (ident? v) (uuid? v)
                         (and (number? v) (Double/isFinite (double v)))))
                (throw (ex-info "Drawing properties must contain data." {:status 422 :code :invalid-drawing}))))]
      (visit root 0 true)
      root)))

(defn draw
  "Run make-view on one scene revision and return its Hiccup tree."
  [{:keys [scene project-id resolve-groups expected-revision] :as drawing} view]
  (check-view! view)
  (let [method (:method view)
        build (get drawing :make-view make-view)
        render (fn [selection]
                 (check-tree! (build method (assoc selection :project-id project-id :view view))))]
    (when (and (instance? MultiFn build) (not (get-method build method)))
      (throw (ex-info (str "Unknown view method: " method) {:status 422 :code :unknown-view-method})))
    (if scene
      (scene/with-targets scene {:bounds (view-bounds view)
                                 :select-ids (partial selected-ids resolve-groups view expected-revision)}
        render)
      (render {:snapshot nil :targets []}))))
