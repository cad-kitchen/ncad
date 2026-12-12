(ns ncad.cad-geometry.bodies
  (:require [clojure.string :as str])
  (:import [java.lang AutoCloseable]))

(defn wire-id [id]
  (if (and (string? id) (not (str/starts-with? id "edn:")))
    id
    (str "edn:" (pr-str id))))

(def identity-placement [1 0 0 0 1 0 0 0 1 0 0 0])

(defn by-body
  "Use the same unfiltered order for mesh picking and drawing indices."
  [instances]
  (update-vals (group-by (comp :body-id val) instances)
               #(sort-by (fn [[id instance]] [(get instance :order 0) id]) %)))

(defn close-all! [bodies]
  (run! (fn [^AutoCloseable body]
          (try
            (.close body)
            (catch Exception error
              (binding [*out* *err*]
                (println "Cannot release CAD body" (ex-message error))))))
        bodies))
