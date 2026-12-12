(ns ncad.cad-api.ui.sse
  (:require [clojure.data.json :as json]
            [dev.onionpancakes.chassis.core :as c]
            [starfederation.datastar.clojure.adapter.http-kit :as adapter]
            [starfederation.datastar.clojure.api :as d*]))

(defn response [request send!]
  (adapter/->sse-response
   request {:headers {"Cache-Control" "no-store" "X-Content-Type-Options" "nosniff"}
            adapter/on-open (fn [stream]
                              (d*/with-open-sse stream (send! stream)))}))

(defn elements! [stream node]
  (d*/patch-elements! stream (c/html node)))

(defn signals! [stream data]
  (d*/patch-signals! stream (json/write-str data :escape-unicode false)))

(defn subscribe [request updates snapshot send!]
  ;; Each HTTP handler runs on a virtual thread. Don't leave a listener behind on disconnect.
  (let [worker (Thread/currentThread)
        running (atom true)]
    (adapter/->sse-response
     request
     {:headers {"Cache-Control" "no-store" "X-Content-Type-Options" "nosniff"}
      adapter/on-close (fn [_ _] (when (compare-and-set! running true false) (.interrupt worker)))
      adapter/on-open
      (fn [stream]
        (d*/with-open-sse stream
          (try
            (loop [previous nil]
              (let [changed @updates
                    current (snapshot)]
                (when (and @running
                           (if (= current previous)
                             (signals! stream {})
                             (send! stream previous current)))
                  (deref changed 15000 nil)
                  (recur current))))
            (catch InterruptedException _ nil)
            (finally (reset! running false)))))})))
