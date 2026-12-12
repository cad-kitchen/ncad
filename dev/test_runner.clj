(ns test-runner
  (:require [clojure.java.basis :as basis]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]
            [clojure.tools.namespace.find :as find]))

(defn -main [& _]
  (let [namespaces (->> (:classpath-roots (basis/current-basis))
                        (map io/file)
                        (filter #(and (.isDirectory %) (= "test" (.getName %))))
                        (mapcat find/find-namespaces-in-dir)
                        (filter #(str/ends-with? (str %) "-test"))
                        distinct sort)]
    (when (empty? namespaces) (throw (ex-info "No test namespaces found." {})))
    (run! require namespaces)
    (let [{:keys [fail error]} (apply t/run-tests namespaces)]
      (System/exit (if (zero? (+ fail error)) 0 1)))))
