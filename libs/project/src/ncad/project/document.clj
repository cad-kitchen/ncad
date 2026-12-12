(ns ncad.project.document
  (:require [fipp.edn :as edn-printer])
  (:import [java.io BufferedWriter ByteArrayOutputStream OutputStream OutputStreamWriter]
           [java.nio.charset StandardCharsets]))

(defn edn-source [value]
  (with-out-str (edn-printer/pprint value {:print-meta true :print-length nil :print-level nil})))

(defn check-structure! [document]
  ;; A short function can reuse the same large subtree in many places. Bound
  ;; its expanded size before comparing the document or printing it to the WAL.
  (let [remaining (volatile! 16000000)]
    (letfn [(visit [v depth]
              (when (or (> depth 128)
                        (neg? (vswap! remaining - (cond
                                                    (string? v) (inc (count v))
                                                    (ident? v) (+ 2 (count (namespace v)) (count (name v)))
                                                    (or (coll? v) (nil? v) (boolean? v) (char? v)
                                                        (number? v) (inst? v) (uuid? v)) 1
                                                    :else (throw (ex-info "Project documents must contain EDN values."
                                                                          {:reason :invalid-edn}))))))
                (throw (ex-info "The document exceeds the project size or nesting limit." {:reason :invalid-document})))
              (when-let [md (meta v)] (visit md (inc depth)))
              (when (coll? v) (run! #(visit % (inc depth)) v)))]
      (visit document 0))))

(def ^:dynamic *max-document-bytes* (Long/getLong "ncad.document.maxBytes" (long (* 8 1024 1024))))

(defn- write-bounded! [^OutputStream destination render!]
  (let [remaining (volatile! *max-document-bytes*)
        sink (proxy [OutputStream] []
               (write [buf off len]
                 (when (neg? (vswap! remaining - len))
                   (throw (ex-info "The serialized project document exceeds its byte limit."
                                   {:reason :invalid-document :code :document-too-large :status 413})))
                 (.write destination ^bytes buf (int off) (int len))))]
    (with-open [out (BufferedWriter. (OutputStreamWriter. sink StandardCharsets/UTF_8))]
      (binding [*out* out *print-meta* false *print-readably* true *print-dup* false
                *print-length* nil *print-level* nil *print-namespace-maps* false]
        (render! out)))))

(defn- emit-document! [document ^java.io.Writer out]
  (letfn [(emit [v]
            (when-let [md (not-empty (meta v))]
              (.write out "^") (emit md) (.write out " "))
            (if (coll? v)
              (let [[start end] (cond (map? v) ["{" "}"] (vector? v) ["[" "]"]
                                      (set? v) ["#{" "}"] :else ["(" ")"])]
                (.write out ^String start)
                (loop [items (seq v) first? true]
                  (when items
                    (let [item (first items)]
                      (when-not first? (.write out (if (or (map? v) (coll? item)) "\n" " ")))
                      (if (map? v)
                        (do (emit (key item)) (.write out " ") (emit (val item)))
                        (emit item)))
                    (recur (next items) false)))
                (.write out ^String end))
              (print-method v out)))]
    (emit document)))

(defn document-source [document]
  (let [out (ByteArrayOutputStream.)]
    (write-bounded! out #(emit-document! document %))
    (.toString out StandardCharsets/UTF_8)))

(defn editor-source
  "Lay out EDN for reading. At the byte limit use the canonical form, so the editor
   can always save back the document it received."
  [document]
  (let [out (ByteArrayOutputStream.)]
    (try
      (write-bounded! out #(edn-printer/pprint document {:writer % :width 88 :print-meta true}))
      (.toString out StandardCharsets/UTF_8)
      (catch clojure.lang.ExceptionInfo e
        (if (= :document-too-large (:code (ex-data e)))
          (document-source document)
          (throw e))))))

(defn check-size! [document]
  (check-structure! document)
  (write-bounded! (OutputStream/nullOutputStream) #(emit-document! document %)))

(defn check-document! [document]
  (when-not (map? document)
    (throw (ex-info "Expected a project state map." {:reason :invalid-project})))
  document)
