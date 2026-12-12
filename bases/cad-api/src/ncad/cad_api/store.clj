(ns ncad.cad-api.store
  (:require [ncad.git :as git]
            [ncad.postgres :as pg]
            [ncad.postgres.session :as session])
  (:import [java.sql Connection SQLException]))

(defn- prepare [^Connection connection ^String sql values]
  (let [statement (.prepareStatement connection sql)]
    (try
      (doseq [[index value] (map-indexed vector values)]
        (.setObject statement (inc index) value))
      statement
      (catch Throwable error
        (.close statement)
        (throw error)))))

(defn- db-call [{:keys [session]} read? f]
  (try
    (session/call! session {:retry? read?}
      (fn []
        (when (session/closed? session)
          (throw (ex-info "The project store is closed." {:status 503 :code :database-unavailable})))
        (f (session/connection! session))))
    (catch SQLException e
      (if (session/connection-error? e)
        (throw (ex-info "PostgreSQL connection unavailable. Check the saved version before retrying."
                        {:status 503 :code :database-unavailable} e))
        (throw e)))))

(defn execute! [store sql & values]
  (db-call store false
           (fn [c] (with-open [stmt (prepare c sql values)] (.executeUpdate stmt)))))

(defn query [{:keys [workspace] :as store} row sql & values]
  (db-call store true
           (fn [c]
             (with-open [statement (prepare c sql (cons workspace values))
                         result (.executeQuery statement)]
               (loop [rows []]
                 (if (.next result) (recur (conj rows (row result))) rows))))))

(defn open! [{:keys [workspace git-config] :or {workspace "default"} :as config}]
  (let [datasource (pg/datasource config)]
    (pg/migrate! datasource)
    {:session (session/session datasource) :datasource datasource
     :workspace workspace :git-config (merge (git/config) git-config)}))

(defn close! [{:keys [session]}]
  (session/close! session))
