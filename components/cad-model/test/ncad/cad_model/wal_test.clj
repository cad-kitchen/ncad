(ns ncad.cad-model.wal-test
  (:require [com.stuartsierra.component :as component]
            [clojure.test :refer [deftest is use-fixtures]]
            [ncad.project :as model]
            [ncad.cad-model.test-postgres :as db]
            [ncad.cad-model.wal :as wal]
            [ncad.postgres.session :as session]
            [next.jdbc.plan :as plan])
  (:import [java.lang.reflect InvocationHandler InvocationTargetException Proxy]
           [java.sql Connection SQLException]))

(use-fixtures :once db/with-postgres)

(defn- intercept-commit [commit!]
  (let [acquire session/connection!]
    (fn [session initialize!]
      (let [connection (acquire session initialize!)]
        (Proxy/newProxyInstance
          (.getClassLoader Connection) (into-array Class [Connection])
          (reify InvocationHandler
            (invoke [_ _ method args]
              (if (= "commit" (.getName method))
                (commit! connection)
                (try (.invoke method connection args)
                     (catch InvocationTargetException e (throw (.getCause e))))))))))))

(deftest selected-records-use-one-array-and-follow-journal-order
  (let [store (component/start (wal/postgres-wal (db/config)))
        journal (:handle store)]
    (try
      (let [first-id (#'wal/write-record! journal "first")
            last-id (#'wal/write-record! journal "last")]
        (is (= [] (#'wal/read-selected journal [])))
        ;; More IDs than PostgreSQL allows as individual bind parameters.
        (is (= ["first" "last"]
               (#'wal/read-selected journal (cons last-id (repeat 65536 first-id))))))
      (finally (component/stop store)))))

(deftest postgres-commits-before-publishing-and-replays-each-workspace
  (let [postgres db/*postgres*
        initial {:parts []}
        expected {:revision 1 :document {:parts [:plate]}}
        id (str (random-uuid))
        other-id (str (random-uuid))
        other-config {:jdbc-url (str (:jdbc-url postgres) "?user=postgres&password=" (:password postgres))
                      :workspace "other"}
        observed (atom [])
        store (db/start-model postgres)
        projects (wal/recover (:journal store))]
    (try
      (is (= {} projects))
      (model/create-project! store id initial)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already open" (db/start-model postgres)))
      (model/subscribe! store id (fn [{:keys [after]}] (swap! observed conj [after (count (db/records postgres))])))
      (is (= expected (model/transact! store id "(fn [d] (update d :parts conj :plate))")))
      (is (= [[expected 2]] @observed))
      (let [other-store (db/start-model other-config)
            other-projects (wal/recover (:journal other-store))]
        (try
          (is (= {} other-projects))
          (model/create-project! other-store other-id {:other true})
          (finally (db/stop-model! other-store))))
      (finally (db/stop-model! store)))
    (let [store (db/start-model postgres)
          projects (wal/recover (:journal store))]
      (try
        (is (= #{id} (set (keys projects))))
        (is (= expected (get projects id)))
        (is (= {:revision 0 :document initial} (wal/snapshot-at (:journal store) id 0)))
        (is (= expected (model/snapshot store id)))
        (finally (db/stop-model! store))))
    (let [store (db/start-model other-config)
          projects (wal/recover (:journal store))]
      (try
        (is (= #{other-id} (set (keys projects))))
        (is (= {:revision 0 :document {:other true}} (model/snapshot store other-id)))
        (finally (db/stop-model! store))))))

(deftest lost-commit-response-is-reconciled-under-the-workspace-lock
  (let [config (db/config)
        id (str (random-uuid))
        store (db/start-model config)]
    (try
      (model/create-project! store id {:n 0})
      (with-redefs-fn {#'session/connection!
                       (intercept-commit (fn [^Connection c]
                                           (.commit c)
                                           (throw (SQLException. "response lost" "08006"))))}
        #(is (= {:revision 1 :document {:n 1}} (model/transact! store id "(fn [d] (update d :n inc))"))))
      (is (= 2 (count (db/records config))))
      (is (= 2 (:revision (model/transact! store id "(fn [d] (update d :n inc))"))))
      (finally (component/stop store)))))

(deftest wal-reconnects-to-an-empty-workspace-and-retries-a-rolled-back-commit
  (let [config (db/config)
        store (component/start (wal/postgres-wal config))
        journal (:handle store)
        insert-record! (var-get #'wal/insert-record!)
        first-connection? (atom true)
        first-commit? (atom true)]
    (try
      (with-redefs-fn {#'wal/insert-record!
                       (fn [& args]
                         (when (compare-and-set! first-connection? true false)
                           (throw (SQLException. "connection reset" "08006")))
                         (apply insert-record! args))}
        #(is (pos? (#'wal/write-record! journal "{}"))))
      (with-redefs-fn {#'session/connection!
                       (intercept-commit
                         (fn [^Connection c]
                           (if (compare-and-set! first-commit? true false)
                             (throw (SQLException. "restart before commit" "57P01"))
                             (do (.commit c) (.close c)))))}
        #(is (pos? (#'wal/write-record! journal "{}"))))
      (is (= 2 (count (db/records config))))
      (with-redefs-fn {#'wal/insert-record! (fn [& _] (throw (SQLException. "invalid value")))}
        #(is (thrown-with-msg? SQLException #"invalid value" (#'wal/write-record! journal "{}"))))
      (finally (component/stop store)))))

(deftest lost-ack-waits-for-the-lock-and-returns-the-original-row
  (let [config (db/config)
        store (component/start (wal/postgres-wal config))
        journal (:handle store)
        connect! (var-get #'wal/connection!)
        attempts (atom 0)]
    (try
      (with-redefs-fn {#'session/connection!
                       (intercept-commit (fn [^Connection c]
                                           (.commit c)
                                           (throw (SQLException. "response lost"))))
                       #'wal/connection!
                       (fn [db pending]
                         (when pending
                           (case (swap! attempts inc)
                             1 (throw (SQLException. "temporarily unavailable"))
                             2 (throw (ex-info "session ending" {:reason :wal-lock-busy}))
                             nil))
                         (connect! db pending))}
        #(is (pos? (#'wal/write-record! journal "{}"))))
      (is (= 3 @attempts))
      (is (= 1 (count (db/records config))))
      (finally (component/stop store)))))

(deftest changed-wal-tip-requires-restore-and-shutdown-cancels-reconciliation
  (let [config (db/config)
        store (component/start (wal/postgres-wal config))
        journal (:handle store)
        original (#'wal/write-record! journal "{}")
        reader plan/select!
        fail-once (atom true)]
    (try
      (with-redefs-fn {#'plan/select!
                       (fn [& args]
                         (when (compare-and-set! fail-once true false)
                           (throw (SQLException. "connection reset" "08006")))
                         (apply reader args))}
        #(is (= ["{}"] (#'wal/read-selected journal [original]))))
      (with-redefs-fn {#'session/connection!
                       (intercept-commit (fn [^Connection c]
                                           (.commit c)
                                           (db/insert-records! config ["{}"])
                                           (throw (SQLException. "response lost"))))}
        #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"Another writer advanced" (#'wal/write-record! journal "{}"))))
      (wal/stop-writes! store)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"closing"
                            (#'wal/resolve-commit! {:closed (atom true)} original)))
      (finally (component/stop store)))))

(deftest closing-a-wal-can-interrupt-a-writer-holding-the-session-lock
  (let [store (component/start (wal/postgres-wal (db/config)))
        journal (:handle store)
        reconnecting (promise)
        connection! (var-get #'wal/connection!)]
    (try
      (with-redefs-fn {#'session/connection!
                       (intercept-commit (fn [_] (throw (SQLException. "response lost" "08006"))))
                       #'wal/connection!
                       (fn [db pending]
                         (if pending
                           (do (deliver reconnecting true)
                               (throw (ex-info "session ending" {:reason :wal-lock-busy})))
                           (connection! db pending)))}
        (fn []
          (let [write (future (try (#'wal/write-record! journal "{}")
                                   (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
            (is (= true (deref reconnecting 5000 :timeout)))
            (is (= (assoc store :handle nil) (deref (future (component/stop store)) 5000 :timeout)))
            (is (= :wal-unavailable (deref write 5000 :timeout))))))
      (finally (wal/stop-writes! store) (component/stop store)))))

(deftest postgres-write-errors-do-not-advance-the-model
  (let [config (db/config)
        cad (db/start-model config)]
    (try
      (model/create-project! cad "project" {})
      (with-redefs-fn {#'wal/insert-record! (fn [& _] (throw (SQLException. "write rejected")))}
        #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"Could not write"
               (model/transact! cad "project" "(fn [doc] (assoc doc :n 1))"))))
      (is (= {:revision 0 :document {}} (model/snapshot cad "project")))
      (is (= 1 (count (db/records config))))
      (wal/stop-writes! (:journal cad))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Could not write"
            (model/transact! cad "project" "(fn [doc] (assoc doc :n 1))")))
      (finally (db/stop-model! cad)))
    (with-redefs-fn {#'wal/latest (fn [& _] (throw (SQLException. "cannot read WAL tip")))}
      #(is (thrown-with-msg? SQLException #"cannot read WAL tip" (db/start-model config))))
    (let [restored (db/start-model config)]
      (try (is (= 0 (:revision (model/snapshot restored "project"))))
           (finally (db/stop-model! restored))))))
