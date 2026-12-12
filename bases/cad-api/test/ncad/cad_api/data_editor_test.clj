(ns ncad.cad-api.data-editor-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [fipp.edn :as printer]
            [clojure.test :refer [deftest is]]
            [ncad.cad-api.data-editor :as editor]
            [ncad.project.edit :as edit]
            [ncad.project.document :as document]
            [ncad.diff :as diff]))

(deftest edit-form-replaces-a-nested-map-whose-keys-change
  (is (= '(fn [project] (-> project (assoc-in [:parts] (quote {:label :new}))))
         (editor/command-form {:parts {:id :old} :same (String. "equal")}
                              {:parts {:label :new} :same (String. "equal")})))
  (is (= '(fn [project] (-> project (assoc-in [:parts] (quote [:new]))))
         (editor/command-form {:parts {:id :old}} {:parts [:new]}))))

(deftest tree-edits-preserve-metadata-through-splices-and-replacements
  (let [tag #(with-meta % {:layer :lower})
        a (tag ['a 'b 'c])
        b (tag [(tag 'a) 'x 'b (tag 'c)])
        cases [[{:v a} {:v b}]
               [{:v a} {:v (with-meta (pop a) nil)}]
               [{:v a} {:v []}]
               [{'key :v} {(tag 'key) :v}]
               [{:v {'key 0}} {:v {(tag 'key) 0}}]
               [{:v #{'x nil}} {:v #{(tag 'x) nil}}]
               [{:v #{1 2}} {:v #{1 3}}] [{:v #{1}} {:v #{}}]
               [{:v [1]} {:v '(1)}] [{:v '(1)} {:v [1]}]
               [{:v #{1}} {:v [1]}] [{:v [1]} {:v 1}]
               [{:v (list 'quote 'x)} {:v (tag (list 'quote (tag 'x)))}]
               [{} (tag {})] [(tag {}) {}]]]
    (doseq [[before after] cases]
      (let [form (editor/command-form before after)
            source (edit/form-source form)
            replayed ((edit/encoded-transform (edn/read-string source)) before)]
        (is (diff/same? form (edn/read-string source)))
        (is (diff/same? after replayed))
        (is (= (document/edn-source after) (document/edn-source replayed)))))
    (is (= '(fn [project] (-> project (update-in [:v] with-meta (quote {:layer :lower}))))
           (editor/command-form {:v [1 2]} {:v (tag [1 2])})))))

(deftest editor-layout-preserves-edn-and-fits-the-save-budget
  (let [segments (mapv (fn [i] {:kind :line :start i :end (inc i)}) (range 4))
        profile {:points [[0 0] [6000 0] [6000 4000] [0 4000]] :segments segments}
        document {:types [{:id "floor" :profile (with-meta profile {:tag :floor})}]
                  :tree [^{:drawing/group :bottom} [:slab {:id "floor"}]]}
        pretty (document/editor-source document)
        canonical (document/document-source document)]
    (is (str/includes? pretty ":points [[0 0] [6000 0] [6000 4000] [0 4000]]"))
    (is (re-find #"\n +\{:kind :line, :start 1, :end 2\}" pretty))
    (is (diff/same? document (edn/read-string pretty)))
    (binding [document/*max-document-bytes* (alength (.getBytes canonical "UTF-8"))]
      (is (= canonical (document/editor-source document))))
    (with-redefs [printer/pprint (fn [& _] (throw (ex-info "printer failed" {})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"printer failed"
                            (document/editor-source document))))))
