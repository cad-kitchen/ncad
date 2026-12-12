(ns ncad.postgres
  (:require [migratus.core :as migratus]
            [migratus.migrations :as migrations]
            [next.jdbc :as jdbc]
            [next.jdbc.plan :as plan])
  (:import [javax.sql DataSource]))

(defn env-config
  ([] (env-config (System/getenv)))
  ([env]
   (let [url (not-empty (get env "NCAD_WAL_JDBC_URL"))
         port (or (not-empty (get env "NCAD_POSTGRES_PORT")) "5544")]
     {:jdbc-url (or url (str "jdbc:postgresql://127.0.0.1:" port "/ncad"))
      :workspace (or (not-empty (get env "NCAD_WAL_WORKSPACE")) "default")
      :user (or (get env "NCAD_WAL_USER") (when-not url "ncad"))
      :password (or (get env "NCAD_WAL_PASSWORD") (when-not url "ncad"))})))

(defn datasource ^DataSource [{:keys [datasource jdbc-url user password]}]
  (or datasource
      (jdbc/get-datasource
       (cond-> {:jdbcUrl jdbc-url :connectTimeout 5 :socketTimeout 30 :tcpKeepAlive true}
         user (assoc :user user)
         password (assoc :password password)))))

(defn- migration-config [connection]
  {:store :database
   :db {:connection connection :managed-connection? true}
   :tx-handles-ddl? true
   :migration-dir "ncad/migrations"
   :migration-table-name "ncad_schema_history"})

(defn- scripts [config]
  (or (seq (sort-by :id (migrations/list-migrations config)))
      (throw (ex-info "No SQL migrations found on the classpath." (select-keys config [:migration-dir])))))

(defn migrate! [ds]
  (with-open [connection (jdbc/get-connection ds)]
    (let [config (migration-config connection)]
      (scripts config)
      ;; Serialize first-time history table creation as well as migrations from competing starts.
      ;; Closing this dedicated session releases the lock, including on failure.
      (jdbc/execute! connection ["SELECT pg_advisory_lock(184732095, 1)"])
      (when-let [result (migratus/migrate config)]
        (throw (ex-info "Database migrations did not finish." {:result result}))))))

(defn status [ds]
  (with-open [connection (jdbc/get-connection ds)]
    (let [{table :migration-table-name :as config} (migration-config connection)
          applied (when (plan/select-one! connection :history ["SELECT to_regclass(?) AS history" table])
                    (plan/select! connection :id [(str "SELECT id FROM " table)] {:into #{}}))]
      (mapv (fn [{:keys [id name]}]
              {:version id :description name :state (if (contains? applied id) :applied :pending)})
            (scripts config)))))

(defn -main [& args]
  (when-not (#{["up"] ["status"]} (vec args))
    (throw (IllegalArgumentException. "Usage: clojure -M:migrate up|status")))
  (let [ds (datasource (env-config))]
    (when (= "up" (first args)) (migrate! ds))
    (run! (fn [{:keys [version state description]}] (println version (name state) description))
          (status ds))))
