(ns ncad.cad-geometry.targets
  (:require [ncad.cad-geometry.bodies :as bodies]
            [ncad.cad-geometry.scene :as scene]
            [ncad.cad-kernel.interface :as kernel]
            [ncad.cad-kernel.interface.geometry :as geom]))

(defn- capture [own! {:keys [bounds select-ids]} {:keys [snapshot instances bodies]}]
  (let [allowed (when select-ids (select-ids snapshot))]
    {:snapshot snapshot
     :placements
     (vec
      (for [[body-id group] (bodies/by-body instances)
            :let [shape (get bodies body-id)
                  prototype (delay (own! (kernel/copy-shape shape)))
                  box (delay (kernel/bounds shape))]
            [index [id {:keys [placement]}]] (map-indexed vector group)
            :when (or (nil? allowed) (contains? allowed id))
            :let [matrix (when placement (geom/placement-matrix placement))]
            :when (and @box (geom/overlaps? bounds (if matrix (geom/transformed-bounds @box matrix) @box)))]
        {:source {:body-id body-id :instance-id id :instance-index index}
         :prototype @prototype :matrix matrix}))}))

(defn with-targets
  "Copy each selected prototype once. Transform outside the lock and release on return."
  [scene options f]
  (let [owned (volatile! [])
        own! (fn [shape] (vswap! owned conj shape) shape)]
    (try
      (let [{:keys [snapshot placements]} (scene/with-frame scene (partial capture own! options))
            targets (mapv (fn [{:keys [source prototype matrix]}]
                            {:source source
                             :shape (if matrix (own! (kernel/transform prototype matrix)) prototype)})
                          placements)]
        (f {:snapshot snapshot :targets targets}))
      (finally (bodies/close-all! (rseq @owned))))))
