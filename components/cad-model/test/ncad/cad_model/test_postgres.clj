(ns ncad.cad-model.test-postgres
  (:require [clojure.edn :as edn]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [com.stuartsierra.component :as component]
            [honey.sql :as sql]
            [ncad.cad-model.interface :as cad]
            [ncad.project.document :as document]
            [ncad.project :as model]
            [ncad.cad-model.wal :as wal]
            [ncad.postgres :as pg]
            [next.jdbc :as jdbc]
            [next.jdbc.plan :as plan]))

(def ^:dynamic *postgres* nil)

(defn- docker! [& args]
  (let [{:keys [exit out err]} (apply shell/sh "docker" args)]
    (when-not (zero? exit)
      (throw (ex-info (str "Docker " (first args) " failed. " (str/trim err)) {:exit exit})))
    (str/trim out)))

(defn- await-postgres! [container]
  (let [deadline (+ (System/nanoTime) 30000000000)]
    (loop []
      (when-not (zero? (:exit (shell/sh "docker" "exec" container "pg_isready" "-h" "127.0.0.1"
                                       "-U" "postgres" "-d" "ncad_test")))
        (when (>= (System/nanoTime) deadline)
          (throw (ex-info "Test PostgreSQL failed to start." {:logs (docker! "logs" container)})))
        (Thread/sleep 100)
        (recur)))))

(defn with-empty-postgres [tests]
  (let [image (docker! "build" "--quiet" "-f" "Dockerfile.postgres" ".")
        password (str (random-uuid))
        container (docker! "run" "--rm" "--detach" "--publish" "127.0.0.1::5432"
                           "--env" "POSTGRES_DB=ncad_test"
                           "--env" (str "POSTGRES_PASSWORD=" password)
                           image)]
    (try
      (await-postgres! container)
      (let [address (docker! "port" container "5432/tcp")]
        (binding [*postgres* {:jdbc-url (str "jdbc:postgresql://" address "/ncad_test")
                              :user "postgres" :password password}]
          (tests)))
      (finally (docker! "stop" container)))))

(defn with-postgres [tests]
  (with-empty-postgres
    (fn []
      (pg/migrate! (pg/datasource *postgres*))
      (tests))))

(defn config []
  (assoc *postgres* :workspace (str (random-uuid))))

(defn start-model [config]
  (let [journal (component/start (wal/postgres-wal config))]
    (try (component/start (cad/cad-model journal))
         (catch Throwable e (component/stop journal) (throw e)))))

(defn stop-model! [model]
  (try (component/stop model) (finally (component/stop (:journal model)))))

(def ^:dynamic *model* nil)

(defn with-model [test]
  (let [model (start-model (config))]
    (try (binding [*model* model] (test))
         (finally (stop-model! model)))))

(defn edit! [model id transform]
  (let [{:keys [document]} (model/snapshot model id)
        source (document/edn-source (list 'fn '[_] (list 'quote (transform document))))]
    (model/transact! model id source)))

(defn- db-spec [{:keys [jdbc-url] :as config}]
  (assoc (select-keys config [:user :password]) :jdbcUrl jdbc-url))

(defn records [{:keys [workspace] :or {workspace "default"} :as config}]
  (plan/select! (db-spec config) (comp edn/read-string :record_edn)
                (sql/format {:select [:record_edn] :from [:ncad_project_wal]
                             :where [:= :workspace workspace] :order-by [:id]})))

(defn insert-records! [{:keys [workspace] :as config} records]
  (when (seq records)
    (jdbc/execute! (db-spec config)
                   (sql/format {:insert-into :ncad_project_wal
                                :columns [:workspace :record_edn]
                                :values (mapv (fn [text] [workspace text]) records)}))))
