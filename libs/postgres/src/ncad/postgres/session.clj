(ns ncad.postgres.session
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc])
  (:import [java.sql Connection SQLException]))

(defn session
  "Own one lazily opened JDBC connection. Use call! to serialize work on it."
  [datasource]
  {:datasource datasource :state (atom nil)})

(defn closed? [{:keys [state]}]
  (= ::closed @state))

(defn connection!
  "Reuse the current connection. Initialize each new one before making it available."
  (^Connection [session] (connection! session identity))
  (^Connection [{:keys [datasource state] :as session} initialize!]
   (locking session
     (when (closed? session)
       (throw (ex-info "The PostgreSQL session is closed." {:reason ::closed})))
     (or @state
         (let [c (jdbc/get-connection datasource)]
           (try
             (initialize! c)
             (reset! state c)
             (catch Throwable e
               (try (.close c) (catch SQLException closing (.addSuppressed e closing)))
               (throw e))))))))

(defn- release! [{:keys [state] :as session} next-state]
  (locking session
    (when-not (closed? session)
      (when-let [^Connection c (first (reset-vals! state next-state))]
        (.close c)))))

(defn disconnect!
  "Discard the current connection so that the next call opens a fresh one."
  [session]
  (try (release! session nil) (catch SQLException _)))

(defn close! [session]
  (release! session ::closed))

(defn connection-error? [^SQLException e]
  (let [state (.getSQLState e)]
    (or (str/starts-with? (or state "") "08")
        (contains? #{"57P01" "57P02" "57P03"} state))))

(defn call!
  "Run a zero-argument operation under the session lock. Discard broken connections.
   Set :retry? only for operations which can safely be attempted once more."
  [session {:keys [retry?]} operation]
  (locking session
    (letfn [(attempt [retry?]
              (try
                (operation)
                (catch SQLException e
                  (when-not (connection-error? e) (throw e))
                  (disconnect! session)
                  (if retry? (attempt false) (throw e)))))]
      (attempt retry?))))
