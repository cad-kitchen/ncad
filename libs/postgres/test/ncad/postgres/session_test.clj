(ns ncad.postgres.session-test
  (:require [clojure.test :refer [deftest is]]
            [ncad.postgres.session :as session])
  (:import [java.sql Connection SQLException]
           [javax.sql DataSource]))

(defn- datasource [on-close]
  (reify DataSource
    (getConnection [_]
      (reify Connection (close [c] (on-close c))))))

(deftest initialize-once-per-physical-connection
  (let [opened (atom [])
        released (atom [])
        s (session/session (datasource #(swap! released conj %)))
        acquire #(session/connection! s (fn [c] (swap! opened conj c)))
        workers (mapv (fn [_] (future (acquire))) (range 8))
        connections (mapv deref workers)
        first-c (first connections)]
    (is (every? #(identical? first-c %) connections))
    (is (= [first-c] @opened))
    (session/disconnect! s)
    (let [second-c (acquire)]
      (is (not (identical? first-c second-c)))
      (is (= [first-c second-c] @opened))
      (session/close! s)
      (session/disconnect! s)
      (session/close! s)
      (is (= [first-c second-c] @released))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"closed" (session/connection! s))))))

(deftest failed-initialization-releases-the-connection-and-preserves-the-error
  (let [released (atom [])
        close-error (SQLException. "closing")
        s (session/session (datasource (fn [c] (swap! released conj c) (throw close-error))))
        error (ex-info "initializing" {})]
    (is (identical? error (try (session/connection! s (fn [_] (throw error)))
                               (catch Exception e e))))
    (is (= [close-error] (vec (.getSuppressed error))))
    (let [replacement (session/connection! s)]
      (is (not (identical? (first @released) replacement)))
      (session/disconnect! s)
      (session/close! s)
      (is (= 2 (count @released))))))

(deftest a-retry-discards-broken-connections-and-stops-after-the-second-attempt
  (let [released (atom [])
        s (session/session (datasource #(swap! released conj %)))
        fail (fn [] (session/connection! s) (throw (SQLException. "shutdown" "57P01")))]
    (is (thrown? SQLException (session/call! s {:retry? true} fail)))
    (is (= 2 (count @released)))
    (is (thrown? SQLException (session/call! s {:retry? false} fail)))
    (is (= 3 (count @released)))
    (let [c (session/connection! s)]
      (is (thrown? SQLException (session/call! s {:retry? true} #(throw (SQLException. "bad query")))))
      (is (identical? c (session/connection! s))))
    (session/close! s)))
