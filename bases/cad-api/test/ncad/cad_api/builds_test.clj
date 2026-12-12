(ns ncad.cad-api.builds-test
  (:require [clojure.test :refer [deftest is]]
            [ncad.cad-api.builds :as builds]
            [ncad.cad-api.program :as program]
            [ncad.cad-api.project-settings :as settings]
            [ncad.cad-api.repositories :as repos]
            [ncad.runtime.interface :as runtime]
            [ncad.project :as model])
  (:import [java.util.concurrent.locks ReentrantLock]))

(defn- project []
  {:id "p" :assembly (atom nil) :warming (atom false) :warm-error (atom nil)
   :attach-lock (ReentrantLock.) :updates (atom (promise))
   ;; Warming only reads snapshots from this model.
   :model #_{:clj-kondo/ignore [:missing-protocol-method]}
   (reify model/Model
     (snapshot [_ _] {:document {} :revision 2})
     (snapshot [_ _ _] nil))})

(defn- service []
  {:connections (atom {"p" {:repositoryId "r" :buildId "b"}}) :closed (atom false)})

(defn- code [f]
  (try (f) (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))

(deftest warming-publishes-status-and-allows-retry
  (let [p (project), s (service), link (get @(:connections s) "p")
        entered (promise), release (promise)]
    (is (= link (builds/status s p)))
    (is (nil? (builds/warm! (assoc s :connections (atom {})) p)))
    (reset! (:assembly p) {:attachment link})
    (is (nil? (builds/warm! s p)))
    (reset! (:assembly p) nil)
    (with-redefs [repos/sources (fn [_ _]
                                  (deliver entered true)
                                  (deref release 3000 nil)
                                  (throw (ex-info "Git unavailable" {})))]
      (let [thread (builds/warm! s p)]
        (try
          (is (= true (deref entered 3000 false)))
          (is (nil? (builds/warm! s p)))
          (is (nil? (builds/ensure! s p)))
          (is (= :build-in-progress (code #(builds/specification-names s p))))
          (is (= :build-in-progress (code #(builds/attach! s p {:repositoryId "r"}))))
          (finally (deliver release true) (.join ^Thread thread 5000))))
      (is (false? @(:warming p)))
      (is (= {:revision 2 :code :build-unavailable :message "Git unavailable"} (:failure (builds/status s p)))))
    (reset! (:closed s) true)
    (is (= :service-stopping (code #(builds/ensure! s p))))
    (is (= :service-stopping (code #(builds/attach! s p {:repositoryId "r"}))))))

(deftest stopping-during-staging-keeps-the-project-detached
  (doseq [start [builds/ensure! #(builds/attach! %1 %2 {:repositoryId "r"})]]
    (let [p (project), s (assoc (service) :projects (atom {"p" p}))
          ready (atom {})]
      (with-redefs-fn {#'repos/repository (constantly {})
                       #'builds/stage! (fn [& _]
                                         (builds/close! s)
                                         {:ready ready :program {:live (delay nil) :history (delay nil)}})}
        (fn []
          (is (= :service-stopping (code #(start s p))))
          (is (:closed @ready))
          (is (nil? @(:assembly p))))))))

(deftest retired-or-stopping-build-cancels-a-running-refresh
  (doseq [stop-service? [false true]]
    (let [p (project), stopping (atom false), ready (atom {}), released (atom 0)
          build {:stopping stopping :program {:live (delay nil)} :ready ready}]
      (with-redefs [program/close! (fn [_] (swap! released inc))
                    program/invoke! (fn [_ _]
                                      (when stop-service? (reset! stopping true))
                                      (#'builds/close-build! build false)
                                      (#'builds/close-build! build false)
                                      (runtime/call! {} identity))]
        (#'builds/refresh! build p {:revision 1})
        (is (= :handler-timeout (get-in @ready [:failure :code])))
        (is (= 1 @released))))))

(deftest retirement-and-attachment-races
  (let [s (service), p (project), ready (atom {}), attachment {:buildId "b" :capabilities {:geometry true}}
        build {:attachment attachment :ready ready :program {:live (delay nil) :history (delay nil)}}]
    (reset! (:connections s) {})
    (is (= :repository-required (code #(builds/with-build s p nil identity))))
    (with-redefs-fn {#'builds/stage! (fn [& _] build)
                     #'repos/repository (fn [_ _] {})
                     #'repos/save-attachment! (fn [& _] (throw (ex-info "write failed" {})))}
      (fn []
        (doseq [[state expected] [[{:failure {:message "broken"}} :repository-build-failed]
                                  [{:sceneRevision 1} :revision-conflict]]]
          (reset! ready state)
          (is (= expected (code #(builds/attach! s p {:repositoryId "r"}))))
          (is (:closed @ready))
          (is (nil? @(:assembly p))))
        (reset! ready {:sceneRevision 2})
        (is (thrown-with-msg? Exception #"write failed" (builds/attach! s p {:repositoryId "r"})))
        (is (nil? @(:assembly p)))))
    (reset! (:assembly p) build)
    (is (= :build-conflict (code #(builds/with-build s p "b" identity))))
    (reset! ready {})
    (with-redefs [builds/ensure! (fn [_ _] (assoc build :attachment {:buildId "retired"}))]
      (is (= :build-conflict (code #(builds/with-build s p nil identity)))))))

(deftest build-requests-select-the-required-revision-and-method
  (let [s (service), p (project), ready (atom {:sceneRevision 1})
        build {:ready ready :program {:update-scene identity :make-specification identity}
               :attachment {:buildId "b" :capabilities {:specifications ["Parts"]}}}
        options {:buildId "b" :revision 2}
        query {:method "plan" :plane {:origin [0 0 0] :normal [0 0 1] :x-axis [1 0 0]}
               :height-mm 2 :width-mm 3 :depth {:front 4 :back 0}}
        drawing #(builds/draw! s p (merge options {:request query} %))]
    (reset! (:assembly p) build)
    (is (= {:buildId "b" :names ["Parts"]} (builds/specification-names s p)))
    (doseq [input [(dissoc options :buildId) (assoc options :revision -1) (assoc options :historical 1)]]
      (is (= :invalid-build-request (code #(builds/statistics! s p input)))))
    (doseq [name [nil " "]]
      (is (= :invalid-specifications-request (code #(builds/specifications! s p (assoc options :name name))))))
    (swap! (:assembly p) update :program dissoc :make-specification)
    (is (= :invalid-specifications-request (code #(builds/specifications! s p (assoc options :name "Parts")))))
    (with-redefs [settings/project-settings (fn [& _] {:settings {}})]
      (is (= :invalid-drawing-request (code #(drawing {:request 12}))))
      (is (= :revision-conflict (code #(drawing {}))))
      (is (= :revision-conflict (code #(drawing {:revision 1}))))
      (swap! ready assoc :failure {:revision 2 :message "no mesh"})
      (is (= :revision-build-failed (code #(drawing {}))))
      (reset! ready {:sceneRevision 2})
      (is (= :unknown-view-method (code #(drawing {}))))
      (swap! (:assembly p) assoc :program {:make-view identity})
      (with-redefs [program/invoke! (fn [_ {:keys [op]}] {:op op})]
        (is (= :drawing (:op (drawing {}))))))
    (is (= :revision-unavailable (code #(builds/historical-scene! s p "b" 9))))))

(deftest stale-frames-cannot-overwrite-a-newer-scene
  (let [p (project), s (assoc (service) :mesh-root "."), listener (atom nil)
        entered (promise), release (promise), published (promise), seen (atom [])
        emit! #(when-let [f @listener] (f {:after {:revision % :document {}}}))
        ;; The test supplies its own frames through the captured subscription.
        p (assoc p :model
                 #_{:clj-kondo/ignore [:missing-protocol-method]}
                 (reify model/Model
                   (snapshot [_ _] {:revision 0 :document {}})
                   (snapshot [_ _ _] nil)
                   (subscribe! [_ _ f] (reset! listener f) #(reset! listener nil))))
        fake {:live (delay nil) :history (delay nil) :update-scene identity}]
    (with-redefs-fn {#'repos/sources (constantly {})
                     #'program/load! (constantly fake)
                     #'builds/write-manifest! (fn [_ _ ready revision]
                                                (swap! ready assoc :attempted revision :meshRevision revision)
                                                (when (= revision 4) (deliver published true)))
                     #'program/invoke! (fn [_ {:keys [frame]}]
                                         (swap! seen conj (:revision frame))
                                         (case (:revision frame)
                                           1 (do (deliver entered true) (deref release 3000 false))
                                           2 (throw (Exception.))
                                           nil)
                                         frame)}
      (fn []
        (let [{:keys [ready] :as build} (builds/ensure! s p)]
          (try
            (emit! 1)
            (is (true? (deref entered 3000 false)))
            (emit! 4)
            (emit! 3)
            (deliver release true)
            (is (true? (deref published 3000 false)))
            (locking ready
              (is (= 4 (:meshRevision (builds/status s p)))))
            (#'builds/refresh! build p {:revision 2})
            (is (= [0 1 4] @seen))
            (reset! (:ready build) {})
            (#'builds/refresh! build p {:revision 2})
            (is (= "Could not build the scene." (get-in (builds/status s p) [:failure :message])))
            (finally
              (deliver release true)
              (builds/close! (assoc s :projects (atom {"p" p})))))
          (#'builds/refresh! build p {:revision 5})
          (is (= [0 1 4 2] @seen))
          (is (nil? @listener)))))))

(deftest ensure-rechecks-assembly-after-acquiring-the-attachment-lock
  (let [p (project)
        installed {:ready (atom {})}
        lock (proxy [ReentrantLock] []
               (tryLock [] (reset! (:assembly p) installed) (proxy-super tryLock)))]
    (is (identical? installed (builds/ensure! (service) (assoc p :attach-lock lock))))))
