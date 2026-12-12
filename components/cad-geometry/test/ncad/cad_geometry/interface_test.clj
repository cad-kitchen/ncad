(ns ncad.cad-geometry.interface-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [ncad.cad-geometry.interface :as geometry]
            [ncad.cad-geometry.bodies :as bodies]
            [ncad.cad-kernel.interface :as kernel]
            [ncad.cad-kernel.interface.tree :as tree]
            [ncad.project :as model]
            [ncad.cad-model.test-postgres :as db])
  (:import [java.io StringWriter]
           [java.lang AutoCloseable]))

(use-fixtures :once db/with-postgres)
(use-fixtures :each db/with-model)

(defn- await-revision [scene revision]
  (let [deadline (+ (System/nanoTime) 3000000000)]
    (loop []
      (let [frame (geometry/with-scene scene identity)]
        (if (or (= revision (get-in frame [:snapshot :revision])) (>= (System/nanoTime) deadline))
          frame
          (do (Thread/sleep 1) (recur)))))))

(deftest metadata-only-commit-reaches-the-user-builder
  (let [id (str (random-uuid))
        update-scene (fn [{:keys [kind before after edits]}]
                       (let [height (if (= kind :initial) 1
                                      (when (and (= :a (:group (meta (:part before))))
                                                 (= :b (:group (meta (:part after))))
                                                 (= edits [{:path [:part] :meta-path [:group]
                                                            :before :a :after :b}]))
                                        2))
                             form (tree/extrude-form [[0 0] [2 0] [2 2] [0 2]] [0 0 height])]
                         {:bodies {:put {"p" (geometry/build-shape! form)} :remove #{}}}))
        edit "(fn [doc] (update-in doc [:part] with-meta {:group :b}))"]
    (model/create-project! db/*model* id {:part ^{:group :a} []})
    (with-open [scene (geometry/open-scene! db/*model* id update-scene)]
      (let [volume #(geometry/with-scene scene (fn [s] (kernel/volume (get-in s [:bodies "p"]))))]
        (is (< (abs (- (volume) 4)) 1e-8))
        (is (= 1 (:revision (model/transact! db/*model* id edit))))
        (is (= 1 (get-in (await-revision scene 1) [:snapshot :revision])))
        (is (< (abs (- (volume) 8)) 1e-8))
        (is (= 1 (:revision (model/transact! db/*model* id edit))))))))

(deftest document-builder-compares-to-the-last-published-scene
  (let [update-scene (fn [{:keys [after] :as change}]
                       (if (:value after)
                         (let [shape (geometry/build-shape! change)]
                           {:bodies (case (:value after)
                                      2 {:put {"p" shape "q" shape} :remove #{}}
                                      3 {:put {"p" shape} :remove #{"p"}}
                                      {:put {"p" shape} :remove #{}})})
                         {:bodies {:remove #{"p"}}}))
        changes (atom [])
        closed (atom [])
        frame (fn [n] {:revision n :document {:value n}})
        {:keys [scene show!]} (geometry/open-preview! update-scene)]
    (with-redefs [kernel/body? (constantly true)
                  tree/make-entity
                  (fn [change]
                    (swap! changes conj change)
                    (reify AutoCloseable (close [_] (swap! closed conj (get-in change [:after :value])))))]
      (with-open [_ scene]
        (show! (frame 1))
        (is (= [{:kind :initial :after {:value 1}}] @changes))
        (is (thrown-with-msg? Exception #"exactly once" (show! (frame 2))))
        (is (thrown-with-msg? Exception #"disjoint" (show! (frame 3))))
        (is (= [2 3] @closed))
        (is (= 1 (geometry/with-scene scene (comp :revision :snapshot))))
        (show! (frame 5))
        (is (= {:kind :update :before {:value 1} :after {:value 5}
                :edits [{:path [:value] :before 1 :after 5}]} (peek @changes)))
        (show! (frame 4))
        (is (= [{:path [:value] :before 5 :after 4}] (:edits (peek @changes))))
        (show! {:revision 0 :document {}})
        (is (= {} (geometry/with-scene scene :bodies))))
      (is (= [2 3 1 5 4] @closed)))))

(def ^:private empty-scene (constantly {}))

(deftest invalid-reference-does-not-publish-or-leak
  (let [update-scene (fn [{:keys [after]}]
                       (case (:op after)
                         :create {:bodies {:put {"a" (geometry/build-shape! :original)}}
                                  :instances {:put {"i" {:body-id "a"}}}}
                         :orphan {:bodies {:remove #{"a"} :put {"b" (geometry/build-shape! :unused)}}}
                         :move {:bodies {:remove #{"a"} :put {"b" (geometry/build-shape! :new)}}
                                :instances {:put {"i" {:body-id "b"}}}}
                         :clear {:bodies {:remove #{"b"}} :instances {:remove #{"i"}}}))
        closed (atom [])
        {:keys [scene show!]} (geometry/open-preview! update-scene)
        show (fn [n op] (show! {:revision n :document {:op op}}))]
    (with-redefs [kernel/body? (constantly true)
                  tree/make-entity (fn [v] (reify AutoCloseable (close [_] (swap! closed conj v))))]
      (with-open [_ scene]
        (show 0 :create)
        (let [first-frame (geometry/with-scene scene identity)]
          (is (thrown-with-msg? Exception #"missing body" (show 1 :orphan)))
          (is (= first-frame (geometry/with-scene scene identity)))
          (is (= [:unused] @closed)))
        (show 2 :move)
        (is (= {"i" {:body-id "b"}} (geometry/with-scene scene :instances)))
        (is (= [:unused :original] @closed))
        (show 3 :clear)
        (is (empty? (geometry/with-scene scene :bodies)))
        (is (empty? (geometry/with-scene scene :instances))))
      (is (= [:unused :original :new] @closed)))))

(deftest scene-lifecycle
  (let [project (str (random-uuid))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Project not found"
          (geometry/open-scene! db/*model* project empty-scene)))
    (model/create-project! db/*model* project {})
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"scene patch"
          (geometry/open-scene! db/*model* project (constantly {:put {}}))))
    (let [scene (geometry/open-scene! db/*model* project empty-scene)]
      (.close scene)
      (.close scene)
      (db/edit! db/*model* project #(assoc % :label "Closed"))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"scene is closed"
            (geometry/with-scene scene identity))))))

(deftest scene-publication-notifies-subscribers-and-isolates-errors
  (let [project (str (random-uuid))
        log (StringWriter.)
        notifications (atom [])]
    (model/create-project! db/*model* project {:entities {}})
    (with-open [scene (geometry/open-scene! db/*model* project empty-scene)]
      (let [stop-failing (geometry/subscribe! scene (fn [_] (throw (Exception. "listener failed"))))
            stop (geometry/subscribe! scene #(swap! notifications conj %))]
        (binding [*err* log]
          (db/edit! db/*model* project #(assoc % :label "first")))
        (is (= 1 (get-in (await-revision scene 1) [:snapshot :revision])))
        (is (= [1] @notifications))
        (is (re-find #"Cannot notify CAD scene subscriber listener failed" (str log)))
        (stop)
        (stop-failing)
        (db/edit! db/*model* project #(assoc % :label "second"))
        (is (= 2 (get-in (await-revision scene 2) [:snapshot :revision])))
        (is (= [1] @notifications))))))

(deftest scene-releases-unreturned-shapes
  (let [closed (atom [])
        show (fn [build]
               (let [{:keys [scene show!]} (geometry/open-preview! (fn [_] (build)))]
                 (with-open [_ scene] (show! {:revision 1 :document {}}))))]
    (with-redefs [kernel/body? (constantly true)
                  tree/make-entity
                  (fn [form] (reify AutoCloseable (close [_] (swap! closed conj form))))]
      (show #(do (geometry/build-shape! :temp) {:bodies {:put {"ok" (geometry/build-shape! :ok)}}}))
      (is (thrown-with-msg? Exception #"exactly once"
            (show #(do (geometry/build-shape! :invalid) {:bodies {:put {"a" {}}}}))))
      (is (thrown-with-msg? Exception #"builder failed"
            (show #(do (geometry/build-shape! :failed) (throw (ex-info "builder failed" {}))))))
      (is (thrown-with-msg? Exception #"inside update-scene" (geometry/build-shape! :top)))
      (is (= [:temp :ok :invalid :failed] @closed)))))

(deftest malformed-scene-patches-leave-the-frame-intact
  (let [{:keys [scene show!]} (geometry/open-preview! (fn [{:keys [after]}] (:patch after)))
        show #(show! {:document {:patch %} :revision 1})]
    (with-open [_ scene]
      (doseq [patch (concat [nil {:unknown {}}
                             {:bodies 42} {:bodies {:drop #{}}} {:instances {:put []}}
                             {:bodies {:remove []}} {:bodies {:put {:bad nil}}}
                             {:instances {:remove #{4}}} {:instances {:put {"x" {}} :remove #{"x"}}}]
                            (map #(hash-map :instances {:put {"i" %}})
                                 [42 {:extra true} {:body-id 42} {:body-id "a" :order -1}
                                  {:body-id "a" :source-id :invalid}]))]
        (is (thrown? clojure.lang.ExceptionInfo (show patch)) (pr-str patch))
        (is (nil? (geometry/with-scene scene :snapshot)))))))

(deftest scene-rejects-a-face-as-a-body
  (let [held (atom nil)
        {:keys [scene show!]}
        (geometry/open-preview!
         (fn [_]
           (let [face (geometry/build-shape! [:disk {:center [0 0 0] :normal [0 0 1] :radius 1}])]
             (reset! held face)
             {:bodies {:put {"face" face}}})))]
    (with-open [_ scene]
      (is (thrown-with-msg? Exception #"exactly once" (show! {:revision 0 :document {}})))
      (is (thrown? IllegalArgumentException (kernel/bounds @held))))))

(deftest wire-identifiers-and-independent-resource-cleanup
  (is (= ["rod" "edn::rod" "edn:\"edn::rod\""] (mapv bodies/wire-id ["rod" :rod "edn::rod"])))
  (let [closed (atom false)
        errors (StringWriter.)]
    (binding [*err* errors]
      (bodies/close-all! [(reify AutoCloseable (close [_] (throw (Exception. "first handle failed"))))
                          (reify AutoCloseable (close [_] (reset! closed true)))]))
    (is @closed)
    (is (re-find #"Cannot release CAD body first handle failed" (str errors)))))

(deftest failed-update-recovers-from-the-last-published-revision
  (let [project "scene-recovery"
        errors (StringWriter.)
        changes (atom [])
        update-scene (fn [{:keys [after] :as change}]
                       (swap! changes conj change)
                       (when (= :invalid (:state after)) (throw (ex-info "invalid shape" {})))
                       {})]
    (model/create-project! db/*model* project {})
    (with-open [scene (geometry/open-scene! db/*model* project update-scene)]
      (binding [*err* errors]
        (db/edit! db/*model* project #(assoc % :state :invalid))
        (db/edit! db/*model* project #(assoc % :state :valid)))
      (is (= 2 (get-in (await-revision scene 2) [:snapshot :revision])))
      (is (= {} (:before (last @changes))))
      (is (= :valid (get-in (last @changes) [:after :state])))
      (is (re-find #"Cannot update CAD scene invalid shape" (str errors))))))
