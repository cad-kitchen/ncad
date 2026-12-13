(ns ncad.cad-api.migrations-test
  (:require [migratus.core :as migratus]
            [migratus.migrations :as migrations]
            [clojure.test :refer [deftest is use-fixtures]]
            [ncad.cad-api.project-settings :as settings]
            [ncad.cad-api.store :as store]
            [ncad.cad-model.test-postgres :as db]
            [ncad.postgres :as pg]
            [ncad.project :as model]
            [next.jdbc :as jdbc]
            [next.jdbc.plan :as plan])
  (:import [java.sql SQLException]))

(use-fixtures :each db/with-empty-postgres)

(defn- tables [ds]
  (set (plan/select! ds :tablename
                     ["SELECT tablename FROM pg_tables WHERE schemaname = current_schema()"])))

(def initial-tables
  #{"ncad_schema_history" "ncad_project_wal" "ncad_project_settings" "ncad_views"
    "ncad_focus_boxes" "ncad_git_repositories" "ncad_project_git"})

(deftest concurrent-first-start-applies-the-initial-schema-once
  (let [ds (pg/datasource db/*postgres*)
        start (promise)
        migrate (fn [] @start (pg/migrate! ds))]
    (is (= [[1 :pending] [2 :pending]] (mapv (juxt :version :state) (pg/status ds))))
    (is (empty? (tables ds)))
    (let [workers [(future (migrate)) (future (migrate))]]
      (deliver start true)
      (run! deref workers))
    (is (= initial-tables (tables ds)))
    (is (= [[1 :applied] [2 :applied]] (mapv (juxt :version :state) (pg/status ds))))
    (let [rows #(jdbc/execute! ds ["SELECT id, applied FROM ncad_schema_history ORDER BY id"])
          before (rows)]
      (is (= 2 (count before)))
      (pg/migrate! ds)
      (is (= before (rows))))))

(deftest wal-and-settings-share-the-selected-schema
  (let [default-ds (pg/datasource db/*postgres*)
        config (update db/*postgres* :jdbc-url str "?currentSchema=office")
        ds (pg/datasource config)]
    (jdbc/execute! default-ds ["CREATE SCHEMA office"])
    (let [cad (db/start-model config)]
      (try
        (model/create-project! cad "floor" {:n 1})
        (is (= 1 (:revision (model/transact! cad "floor" "(fn [d] (update d :n inc))"))))
        (finally (db/stop-model! cad))))
    (let [store (store/open! config)]
      (try
        (settings/write-project-settings! store "floor" 0 {:scene {:opacity 0.5}})
        (is (= {:version 1 :settings {:scene {:opacity 0.5}}} (settings/project-settings store "floor")))
        (finally (store/close! store))))
    (is (= initial-tables (tables ds)))
    (is (empty? (tables default-ds)))
    (let [cad (db/start-model config)]
      (try
        (is (= {:revision 1 :document {:n 2}} (model/snapshot cad "floor")))
        (finally (db/stop-model! cad))))))

(deftest a-failed-migration-rolls-back-and-can-be-retried
  (let [ds (pg/datasource db/*postgres*)]
    ;; Force the final statement to fail after the other tables have been created.
    (jdbc/execute! ds ["CREATE TABLE ncad_project_git (marker text)"])
    (is (thrown? SQLException (pg/migrate! ds)))
    (is (= [:pending :pending] (mapv :state (pg/status ds))))
    (is (not (contains? (tables ds) "ncad_project_wal")))
    (jdbc/execute! ds ["DROP TABLE ncad_project_git"])
    (pg/migrate! ds)
    (is (= initial-tables (tables ds)))
    (is (= [:applied :applied] (mapv :state (pg/status ds))))))

(deftest postgres-environment-and-datasource
  (is (= (pg/env-config (System/getenv)) (pg/env-config)))
  (is (= {:jdbc-url "jdbc:postgresql://127.0.0.1:5544/ncad" :workspace "default" :user "ncad" :password "ncad"}
         (pg/env-config {})))
  (is (= {:jdbc-url "jdbc:postgresql://127.0.0.1:5545/ncad" :workspace "test" :user "u" :password "p"}
         (pg/env-config {"NCAD_POSTGRES_PORT" "5545" "NCAD_WAL_WORKSPACE" "test"
                         "NCAD_WAL_USER" "u" "NCAD_WAL_PASSWORD" "p"})))
  (let [config (pg/env-config {"NCAD_WAL_JDBC_URL" (:jdbc-url db/*postgres*)})]
    (is (nil? (:user config)))
    (is (nil? (:password config)))
    (let [ds (pg/datasource config)]
      (is (identical? ds (pg/datasource {:datasource ds}))))))

(deftest migration-cli-status-up-and-errors
  (with-redefs [pg/env-config (constantly db/*postgres*)]
    (is (thrown-with-msg? IllegalArgumentException #"Usage" (pg/-main "unknown")))
    (is (re-find #"1 pending" (with-out-str (pg/-main "status"))))
    (with-redefs [migrations/list-migrations (constantly [])]
      (is (thrown-with-msg? Exception #"No SQL migrations" (pg/-main "up"))))
    (with-redefs [migratus/migrate (constantly :failure)]
      (is (= {:result :failure} (try (pg/-main "up") (catch Exception e (ex-data e))))))
    (is (re-find #"1 pending" (with-out-str (pg/-main "status"))))
    (is (re-find #"1 applied" (with-out-str (pg/-main "up"))))
    (is (re-find #"1 applied" (with-out-str (pg/-main "status"))))))
