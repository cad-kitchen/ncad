(ns ncad.runtime.interface
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [sci.core :as sci]
            [sci.ctx-store :as ctx-store]
            [sci.interrupt :as interrupt])
  (:import [clojure.lang MultiFn]
           [java.io PushbackReader StringReader]))

(defn- check! [ok message]
  (when-not ok (throw (ex-info message {:status 422 :code :invalid-program}))))

(def ^:dynamic *timeout-ms* (Long/getLong "ncad.repository.timeoutMs" (long 30000)))
(def ^:dynamic *cancelled?* (constantly false))
(def ^:dynamic ^:private *deadline* nil)

(defn- checkpoint! []
  (when (or (*cancelled?*) (>= (System/nanoTime) (long *deadline*)))
    (interrupt/interrupt! "Repository execution was cancelled or exceeded its time limit."
                          {:status 422 :code :handler-timeout})))

(defn call!
  "Keep a single deadline through nested calls and realization of lazy results."
  [program f]
  (binding [*deadline* (or *deadline* (+ (System/nanoTime) (* 1000000 *timeout-ms*)))]
    (ctx-store/with-ctx (::context (meta program))
      (checkpoint!)
      (let [result (f)] (checkpoint!) result))))

(defn- local-path? [s]
  (and (string? s) (every? #(re-matches #"[a-zA-Z0-9_-][a-zA-Z0-9_.-]*" %)
                           (str/split s #"/" -1))))

(defn- ns-name? [sym]
  (and (symbol? sym) (re-matches #"[A-Za-z_][\w-]*(?:\.[A-Za-z_][\w-]*)*" (str sym))
       (not (#{"clojure" "ncad" "sci" "java"} (first (str/split (str sym) #"\."))))))

(defn- manifest [source]
  (check! source "Missing deps.edn in the selected directory.")
  (with-open [r (PushbackReader. (StringReader. source))]
    (let [{:keys [paths aliases] :as config} (edn/read r)
          main (get-in aliases [:ncad/app :ns-default])]
      (check! (and (map? config) (identical? r (edn/read {:eof r} r))
                   (every? #{:paths :aliases} (keys config))
                   (map? aliases) (every? #(and (map? %) (every? #{:ns-default :extra-paths} (keys %))) (vals aliases)))
              "Only local paths and namespace aliases are supported. External dependencies are disabled.")
      (check! (and (vector? paths) (seq paths) (every? local-path? paths))
              "Use repository-relative :paths in deps.edn.")
      (check! (ns-name? main) "Set :aliases {:ncad/app {:ns-default your.core}} in deps.edn.")
      [paths main])))

(def ^:private extensions
  {'ncad.geometry '[update-scene make-groups]
   'ncad.drawing '[make-view]
   'ncad.specification '[make-specification]
   'ncad.statistics '[make-dashboard]})

(defn- bindings [api]
  (reduce-kv
   (fn [api ns names]
     (reduce (fn [api sym]
               (let [dispatch (if (= sym 'update-scene) :kind (fn [name _] name))
                     method (MultiFn. (name sym) dispatch :default (atom (make-hierarchy)))]
                 (assoc-in api [ns sym] (sci/new-var sym method))))
             api names))
   api extensions))

(defn load-program
  "Load one pinned source tree into a fresh SCI context. Only repository text is resolved."
  [files api]
  (let [[paths main] (manifest (get files "deps.edn"))
        namespaces (bindings api)
        loader (fn [{:keys [namespace]}]
                 (when (ns-name? namespace)
                   (let [file (str (str/replace (str namespace) "." "/") ".clj")
                         file (str/replace file "-" "_")]
                     (some (fn [root]
                             (let [path (str root "/" file)]
                               (when-let [source (get files path)] {:file path :source source})))
                           paths))))
        ctx (sci/init {:classes {'Math java.lang.Math} :interrupt-fn checkpoint!
                       :namespaces (assoc namespaces 'clojure.core
                                          (merge interrupt/clojure-core
                                                 {'update-vals update-vals 'parse-uuid parse-uuid
                                                  'parse-long parse-long 'parse-double parse-double}))
                       :load-fn loader
                       :deny '[clojure.core/load-file clojure.core/slurp clojure.core/spit
                               clojure.core/eval clojure.core/load-string]})
        program (with-meta {} {::context ctx})]
    (check! (loader {:namespace main}) (str "Cannot find entry namespace " main "."))
    (call! program #(sci/eval-string* ctx (str "(require '" main ")")))
    (into program
          (for [[ns names] extensions, sym names
                :let [f @(get-in namespaces [ns sym]) ids (keys (methods f))]
                :when (seq ids)]
            (do
              (check! (if (= sym 'update-scene)
                        (every? #{:initial :update :default} ids)
                        (every? #(and (string? %) (not (str/blank? %))) ids))
                      (str "Invalid dispatch value for " ns "/" sym "."))
              (run! (fn [[id method]]
                      (.addMethod ^MultiFn f id (fn [& args] (call! program #(apply method args)))))
                    (methods f))
              [(keyword sym) f])))))

(defn error-data [error]
  (if (= :sci/error (:type (ex-data error)))
    (ex-data (ex-cause error))
    (ex-data error)))
