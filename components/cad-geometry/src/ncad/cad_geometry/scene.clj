(ns ncad.cad-geometry.scene
  (:require [ncad.cad-geometry.bodies :as owned]
            [ncad.cad-geometry.patch :as patch]
            [ncad.project :as model]
            [ncad.diff :as diff])
  (:import [java.lang AutoCloseable]
           [java.util.concurrent ExecutorService Executors]))

(defn- apply-patch [values {:keys [put remove]}]
  (into (reduce dissoc values remove) put))

(defn- next-frame [frame snapshot {:keys [bodies instances]}]
  (let [shapes (apply-patch (:bodies frame) bodies)
        placed (apply-patch (:instances frame) instances)]
    ;; Removing a prototype can invalidate unchanged instances too.
    (run! (fn [[id {:keys [body-id]}]]
            (when-not (contains? shapes body-id)
              (throw (ex-info "Instance references a missing body." {:id id :body-id body-id}))))
          (if (seq (:remove bodies)) placed (:put instances)))
    {:snapshot snapshot :bodies shapes :instances placed
     :body-versions (into (reduce dissoc (:body-versions frame) (:remove bodies))
                          (map #(vector % (:revision snapshot))) (keys (:put bodies)))}))

(defn- sync-scene! [state update-scene {:keys [revision document] :as snapshot} accepts?]
  (locking state
    (when-let [{previous :snapshot :as frame} @state]
      (when (or (nil? previous) (accepts? revision (:revision previous)))
        (let [before (:document previous)
              change (if previous
                       {:kind :update :before before :after document :edits (diff/changes before document)}
                       {:kind :initial :after document})
              {:keys [bodies] :as patch} (patch/build update-scene change)
              updated (try (next-frame frame snapshot patch)
                           (catch Throwable error
                             (owned/close-all! (vals (:put bodies)))
                             (throw error)))]
          (reset! state updated)
          (owned/close-all! (keep (:bodies frame) (concat (:remove bodies) (keys (:put bodies))))))))))

(deftype Scene [state ^ExecutorService worker unsubscribe]
  AutoCloseable
  (close [_]
    (when-let [stop (some-> unsubscribe deref)] (stop))
    (when worker (.shutdown worker))
    (let [[previous] (locking state (reset-vals! state nil))]
      (owned/close-all! (vals (:bodies previous))))))

(defn- initial-state []
  (atom {:snapshot nil :bodies {} :instances {} :body-versions {}}))

(defn open-preview! [update-scene]
  (let [state (initial-state)]
    {:scene (->Scene state nil nil)
     :show! #(sync-scene! state update-scene % not=)}))

(defn open! [model project-id update-scene]
  (let [state (initial-state)
        worker (Executors/newSingleThreadExecutor)
        unsubscribe (volatile! nil)
        scene (->Scene state worker unsubscribe)]
    (try
      (vreset! unsubscribe
               (model/subscribe! model project-id
                 (fn [{:keys [after]}]
                   (.execute worker
                             (bound-fn []
                               (try
                                 (sync-scene! state update-scene after >)
                                 (catch Exception error
                                   (binding [*out* *err*]
                                     (println "Cannot update CAD scene" (ex-message error))))))))))
      (sync-scene! state update-scene (model/snapshot model project-id) >)
      scene
      (catch Throwable error
        (.close scene)
        (throw error)))))

(defn with-frame [^Scene scene f]
  (let [state (.-state scene)]
    (locking state
      (f (or @state (throw (ex-info "The CAD scene is closed." {})))))))

(defn subscribe! [^Scene scene on-published]
  (let [state (.-state scene)
        key (Object.)]
    (locking state
      (when-not @state
        (throw (ex-info "The CAD scene is closed." {})))
      (add-watch state key
                 (fn [_ _ _ after]
                   (when after
                     (try
                       (on-published (get-in after [:snapshot :revision]))
                       (catch Exception error
                         (binding [*out* *err*]
                           (println "Cannot notify CAD scene subscriber" (ex-message error)))))))))
    (fn []
      (locking state
        (remove-watch state key))
      nil)))
