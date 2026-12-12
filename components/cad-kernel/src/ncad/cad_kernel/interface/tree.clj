(ns ncad.cad-kernel.interface.tree
  (:require [ncad.cad-kernel.interface :as cad]
            [ncad.cad-kernel.schema :as schema]
            [ncad.cad-kernel.tree :as tree]))

(defn make-entity [form]
  (tree/make-entity form))

(defn- profile-form [profile]
  (if (= :circle (:kind profile))
    [:disk (dissoc profile :kind)]
    (let [points (if (= :polygon (:kind profile))
                   (:points profile)
                   (do
                     (when-not (and (vector? profile) (<= 3 (count profile))
                                    (every? #(and (vector? %) (= 2 (count %))) profile))
                       (throw (ex-info "Expected a contour with at least three XY points" {:contour profile})))
                     (mapv #(conj % 0) profile)))
          [start & more] points]
      [:region {} (into [:path {:start start
                                :closed? true}]
                        (map (fn [point] [:line {:to point}]))
                        more)])))

(defn extrude-form [profile direction]
  [:extrude {:displacement direction} (profile-form profile)])

(defn cut-form [body tool]
  [:cut {} body tool])

(defn sweep-form [profile path]
  (schema/check! schema/CircleProfile profile)
  (schema/check! cad/path-schema path)
  [:sweep {:radius (:radius profile)}
   (into [:path (dissoc path :segments)]
         (map (fn [{:keys [kind]
                    :as segment}] [kind (dissoc segment :kind)]))
         (:segments path))])

(comment
  ;; The same disk and extrusion as in the direct API, expressed as a tree.
  ;; make-entity closes the intermediate face. The caller owns the final body.
  (with-open [body (make-entity
                    [:extrude {:displacement [0 0 10]}
                     [:disk {:center [0 0 0]
                             :normal [0 0 1]
                             :radius 2}]])]
    {:volume-mm3 (cad/volume body)
     :bounds-mm (cad/bounds body)})

  ;; Compose forms as plain data and inspect the tree before building it.
  (def demo-slab-form
    (cut-form
     (extrude-form [[0 0] [100 0] [100 80] [0 80]] [0 0 20])
     [:cylinder {:center [50 40 -1]
                 :normal [0 0 1]
                 :radius 10
                 :height 22}]))
  demo-slab-form

  ;; Translation is the last column of the row-major 4x4 matrix.
  (with-open [body (make-entity
                    [:transform {:matrix [[1 0 0 200] [0 1 0 0] [0 0 1 0] [0 0 0 1]]}
                     demo-slab-form])]
    {:volume-mm3 (cad/volume body)
     :bounds-mm (cad/bounds body)}))
