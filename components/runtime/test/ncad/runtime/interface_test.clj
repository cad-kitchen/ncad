(ns ncad.runtime.interface-test
  (:require [clojure.test :refer [deftest is]]
            [ncad.runtime.interface :as runtime]))

(defn- files [source]
  {"deps.edn" "{:paths [\"lib\" \"src\"] :aliases {:ncad/app {:ns-default sample.core}}}"
   "src/sample/core.clj" source
   "lib/sample/shared_code.clj" "(ns sample.shared-code) (defn count-up [n] (inc n))"})

(deftest methods-and-mutable-data-belong-to-one-load
  (let [source (files "(ns sample.core (:require [ncad.geometry :as g] [sample.shared-code :as shared]))
                       (def calls (atom 0))
                       (defmethod g/update-scene :initial [_] (swap! calls shared/count-up))
                       (defmethod g/update-scene :update [{:keys [edits]}] edits)
                       (defmethod g/make-groups \"Size\" [_ s] [(:revision s)])")
        a (runtime/load-program source {})
        b (runtime/load-program source {})
        initial #((:update-scene %) {:kind :initial})]
    (is (= [1 2 1] [(initial a) (initial a) (initial b)]))
    (is (= [1] ((:update-scene a) {:kind :update :edits [1]})))
    (is (= [4] ((:make-groups a) "Size" {:revision 4})))
    (is (empty? (runtime/load-program (files "(ns sample.core)") {})))))

(deftest optional-methods-have-string-names
  (doseq [[ns method] [["ncad.drawing" "make-view"] ["ncad.statistics" "make-dashboard"]
                       ["ncad.geometry" "make-groups"] ["ncad.specification" "make-specification"]]]
    (let [source #(files (str "(ns sample.core (:require [" ns " :as api]))
                               (defmethod api/" method " " (pr-str %) " [_ s] (:revision s))"))
          program (runtime/load-program (source "A") {})]
      (is (= #{(keyword method)} (set (keys program))))
      (is (= 5 (((keyword method) program) "A" {:revision 5})))
      (doseq [id ["" " " :bad]]
        (is (thrown? Exception (runtime/load-program (source id) {})))))))

(deftest repository-deadlines-cover-loading-and-each-invocation
  (let [cancelled (atom false)
        api {'ncad.kernel {'cancel (fn [] (reset! cancelled true))}}
        program (runtime/load-program
                 (files "(ns sample.core (:require [ncad.geometry :as g] [ncad.kernel :as k]))
                         (defmethod g/make-groups \"count\" [_ n]
                           (k/cancel) (reduce + (range n)))") api)
        failure (fn [f] (try (f) (catch Exception e (:code (runtime/error-data e)))))]
    (binding [runtime/*timeout-ms* 0]
      (is (= :handler-timeout (failure #(runtime/load-program (files "(ns sample.core)") {})))))
    (binding [runtime/*cancelled?* #(deref cancelled)]
      (is (= :handler-timeout (failure #((:make-groups program) "count" 12)))))
    (is (= 66 ((:make-groups program) "count" 12)))))

(deftest only-local-source-and-the-public-api-are-visible
  (let [input (files "(ns sample.core)")]
    (doseq [config ["{}" "{:paths [\"../escape\"] :aliases {:ncad/app {:ns-default sample.core}}}"
                    "{:paths [\"src\"] :deps {evil/dep {}} :aliases {:ncad/app {:ns-default sample.core}}}"
                    "{:paths [\"src\"] :aliases {:ncad/app {:ns-default sample.core :extra-deps {x/y {}}}}}"]]
      (is (thrown? Exception (runtime/load-program (assoc input "deps.edn" config) {}))))
    (doseq [source ["(require 'ncad.cad-kernel.interface)" "(require 'clojure.java.io)"
                    "(slurp \"deps.edn\")" "(java.lang.System/getenv)" "(java.io.File. \"x\")"
                    "(require '[ncad.geometry :as g]) (defmethod g/update-scene :other [_] {})"]]
      (is (thrown? Exception (runtime/load-program (files (str "(ns sample.core) " source)) {})) source))))

(deftest preserve-host-error-data
  (let [data {:status 409 :code :revision-conflict}
        fail (fn [] (throw (ex-info "wrong revision" data)))
        dashboard (:make-dashboard
                   (runtime/load-program
                    (files "(ns sample.core (:require [ncad.statistics :as s] [ncad.kernel :as k]))
                            (defmethod s/make-dashboard \"Stats\" [_ _] (k/fail))")
                    {'ncad.kernel {'fail fail}}))]
    (is (= data (try (dashboard "Stats" {}) (catch Exception e (runtime/error-data e)))))
    (is (= data (runtime/error-data (ex-info "plain" data))))))

(deftest manifest-requires-one-map-of-local-paths-and-a-user-namespace
  (let [input (files "(ns sample.core)")
        base {:paths ["src"] :aliases {:ncad/app {:ns-default 'sample.core}}}]
    (doseq [text (concat ["[] {}" (str (pr-str base) " {}")]
                         (map pr-str [(assoc base :aliases [])
                                      (assoc-in base [:aliases :dev] :invalid)
                                      (assoc base :paths '("src"))
                                      (assoc base :paths [])
                                      (assoc base :paths [:src])
                                      (assoc-in base [:aliases :ncad/app :ns-default] "sample.core")
                                      (assoc-in base [:aliases :ncad/app :ns-default] 'sample/core)
                                      (assoc-in base [:aliases :ncad/app :ns-default] 'ncad.core)]))]
      (is (= :invalid-program
             (try (runtime/load-program (assoc input "deps.edn" text) {})
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))
          text))))
