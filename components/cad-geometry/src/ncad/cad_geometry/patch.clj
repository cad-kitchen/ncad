(ns ncad.cad-geometry.patch
  (:require [ncad.cad-geometry.bodies :as bodies]
            [ncad.cad-kernel.interface :as kernel]
            [ncad.cad-kernel.interface.geometry :as geom]
            [ncad.cad-kernel.interface.tree :as tree])
  (:import [java.util IdentityHashMap]))

(def ^:dynamic ^:private ^IdentityHashMap *allocated* nil)

(defn build-shape! [form]
  (when-not *allocated*
    (throw (ex-info "Build OCC shapes inside update-scene." {})))
  (let [shape (tree/make-entity form)]
    (.put *allocated* shape false)
    shape))

(defn- check-patch! [kind patch]
  (let [{:keys [put remove] :or {put {} remove #{}}} patch]
    (when-not (and (map? patch) (every? #{:put :remove} (keys patch))
                   (map? put) (set? remove)
                   (every? string? (keys put)) (every? string? remove)
                   (not-any? #(contains? put %) remove))
      (throw (ex-info "Expected disjoint string IDs in :put and :remove." {:patch kind})))))

(defn- check-instance! [id {:keys [body-id placement order source-id] :as instance}]
  (when-not (and (map? instance) (every? #{:body-id :placement :order :source-id} (keys instance))
                 (string? body-id) (or (nil? order) (nat-int? order))
                 (or (nil? source-id) (string? source-id))
                 (or (nil? placement) (and (vector? placement) (= 12 (count placement)))))
    (throw (ex-info "Invalid scene instance." {:instance-id id})))
  (when placement
    (kernel/rigid-transform (geom/placement-matrix placement))))

(defn- check-result! [patch]
  (when-not (and (map? patch) (every? #{:bodies :instances} (keys patch)))
    (throw (ex-info "Expected a scene patch with :bodies and/or :instances." {})))
  (run! (fn [[kind changes]] (check-patch! kind changes)) patch)
  (run! (fn [[id instance]] (check-instance! id instance)) (get-in patch [:instances :put]))
  (run! (fn [[id shape]]
          (when-not (and (.replace *allocated* shape false true) (kernel/body? shape))
            (throw (ex-info "Return each new OCC body exactly once." {:body-id id}))))
        (get-in patch [:bodies :put])))

(defn build [update-scene change]
  (binding [*allocated* (IdentityHashMap.)]
    (try
      (let [patch (update-scene change)]
        (check-result! patch)
        (bodies/close-all! (remove #(.get *allocated* %) (.keySet *allocated*)))
        patch)
      (catch Throwable error
        (bodies/close-all! (.keySet *allocated*))
        (throw error)))))
