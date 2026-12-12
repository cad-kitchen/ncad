(ns ncad.cad-model.command
  (:require [clojure.edn :as edn]
            [edamame.core :as reader]
            [ncad.project.document :as document]
            [ncad.project.edit :as edit]
            [ncad.diff :as diff]
            [sci.core :as sci])
  (:import [java.io PushbackReader StringReader]
           [java.util IdentityHashMap]))

;; These first-order operations can also be passed as callbacks.
(def ^:private operations
  '#{get
     get-in
     nth
     count
     first
     second
     peek
     contains?
     nil?
     some?
     number?
     keyword?
     vector?
     map?
     =
     not=
     <
     <=
     >
     >=
     not
     +
     -
     inc
     dec
     assoc
     assoc-in
     dissoc
     conj
     pop
     meta
     with-meta})

(defn- invalid! [message]
  (throw (ex-info message {:reason :invalid-command})))

(def ^:dynamic ^:private *remaining-items* nil)

(defn- vector-operation [op]
  (fn [f items]
    (when-not (and (vector? items) (not (neg? (vswap! *remaining-items* - (count items)))))
      (invalid! "mapv and filterv accept vectors and may visit up to 250000 items per command."))
    (op f items)))

(defn- command-operation [operation callback-index]
  (with-meta
    (fn [_form _env & args]
      (let [callback (nth args callback-index nil)]
        (when-not (or (operations callback)
                      (keyword? callback)
                      (and (seq? callback) (= 'fn (first callback))))
          (invalid! "Use a keyword, an allowed operation or a one-argument fn as a callback.")))
      (cons operation args))
    {:sci/macro true}))

(def ^:private command-operations
  {'update (command-operation update 2)
   'update-in (command-operation update-in 2)
   'vary-meta (command-operation vary-meta 1)
   'mapv (command-operation (vector-operation mapv) 0)
   'filterv (command-operation (vector-operation filterv) 0)})

(def ^:private operation-names
  (into (into operations (keys command-operations)) '[fn if ->]))

(defn- binding-name? [name]
  (and (simple-symbol? name) (not (operation-names name)) (not= '& name)))

(defn- command-fn [_form _env params & body]
  (when-not (and (vector? params) (= 1 (count params)) (= 1 (count body)))
    (invalid! "Expected (fn [name] expression)."))
  (when-not (binding-name? (first params))
    (invalid! "Expected a plain parameter name."))
  (list 'fn* params (first body)))

(defn- command-let [_form _env bindings & body]
  (when-not (and (vector? bindings) (even? (count bindings))
                 (every? binding-name? (take-nth 2 bindings))
                 (= 1 (count body)))
    (invalid! "Expected (let [name expression ...] expression)."))
  (list 'let* bindings (first body)))

(def ^:private context
  (sci/init {:allow (into operation-names '[fn* let let*])
             :namespaces {'clojure.core (assoc command-operations
                                               'fn (with-meta command-fn {:sci/macro true})
                                               'let (with-meta command-let {:sci/macro true}))}}))

(defn- source-error [node]
  ;; Only the trusted command macros emit compiler forms.
  (if (and (seq? node)
           (#{'fn* 'let* 'clojure.core/fn* 'clojure.core/let*} (first node)))
    "Use fn or let in command source."
    (when-let [md (meta node)]
      (when-not (and (or (vector? node) (map? node) (set? node))
                     (not-any? #(or (symbol? %) (seq? %) (meta %)) (tree-seq coll? seq md)))
        "Use literal metadata on data collections."))))

(defn- read-single-form [read-next end]
  (let [form (read-next)]
    (when (or (identical? end form) (not (identical? end (read-next))))
      (invalid! "Send exactly one function."))
    form))

(defn- read-command [source]
  (let [r (reader/reader source)
        end (Object.)
        ;; Edamame accepts additional shorthand and normalizes namespaced keys
        ;; differently. Validate those spellings with the original EDN reader.
        _ (when (re-find #"\^|#[:!]" source)
            (with-open [r (PushbackReader. (StringReader. source))]
              (read-single-form #(edn/read {:eof end} r) end)))
        errors (IdentityHashMap.)
        options (reader/normalize-opts
                 {:eof end
                  :end-location false
                  :postprocess
                  (fn [{:keys [obj]}]
                    ;; A discarded form has no parent in the parsed command.
                    (when-let [error (or (source-error obj)
                                         (when (and (coll? obj) (not (.isEmpty errors)))
                                           (some #(.get errors %)
                                                 (if (map? obj) (mapcat identity obj) obj))))]
                      (.put errors obj error))
                    obj)})
        form (read-single-form #(reader/parse-next r options) end)]
    [form (.get errors form)]))

(defn- interpret [form]
  (when-not (and (list? form) (= 'fn (first form)))
    (invalid! "Expected (fn [name] expression)."))
  (let [edit (sci/eval-form (sci/fork context) form)]
    (fn [document]
      (binding [*remaining-items* (volatile! 250000)]
        (try (edit document)
             (catch StackOverflowError _ (invalid! "The command result is nested too deeply.")))))))

(defn compile-edit
  "Read one pure project transformation, using the same interpreter for live edits and WAL replay."
  [source]
  (when-not (string? source)
    (throw (ex-info "Expected Clojure command source." {:reason :invalid-command})))
  (try
    (let [[form error] (read-command source)]
      (or (edit/encoded-transform form)
          (do
            (when error (invalid! error))
            (interpret form))))
    (catch StackOverflowError _ (invalid! "The command is nested too deeply."))
    (catch Exception e (invalid! (or (ex-message e) "Invalid command function.")))))

(defn- changed-snapshot [{:keys [document revision]} result]
  (when-not (diff/same? document result)
    {:revision (inc revision) :document result}))

(defn try-update
  "Return the next snapshot, or nil if the command preserves the document and its metadata."
  ([before source] (try-update before source document/check-size!))
  ([{:keys [document] :as before} source check-result!]
   (let [transform (compile-edit source)
         result (document/check-document! (transform document))]
     (when-not (identical? document result) (check-result! result))
     (changed-snapshot before result))))
