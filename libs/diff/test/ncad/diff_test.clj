(ns ncad.diff-test
  (:require [clojure.test :refer [deftest is]]
            [ncad.diff :as diff]))

(deftest nested-data-and-metadata
  (let [before {:slabs {"s" ^{:drawing/group :bottom} {:thickness 200}}}
        after  {:slabs {"s" ^{:drawing/group :top} {:thickness 250}}}]
    (is (= [{:path [:slabs "s" :thickness] :before 200 :after 250}
            {:path [:slabs "s"] :meta-path [:drawing/group] :before :bottom :after :top}]
           (diff/changes before after))))
  (is (= [{:path [] :meta-path [:style :colors 1] :before :red :after :blue}]
         (diff/changes ^{:style {:colors [:black :red]}} {}
                       ^{:style {:colors [:black :blue]}} {})))
  (is (= [{:path [:v 0] :meta-path [:a] :after nil}]
         (diff/changes {:v [[]]} {:v [^{:a nil} []]})))
  (is (= [{:path [] :meta-path [:a] :before false}]
         (diff/changes ^{:a false} [] []))))

(deftest absence-is-distinct-from-nil
  (is (= [{:path [:deleted] :before nil}
          {:path [:kept] :before nil :after false}
          {:path [:added] :after nil}]
         (diff/changes {:deleted nil :kept nil} {:added nil :kept false})))
  (is (= [{:path [0] :after nil}] (diff/changes [] [nil])))
  (is (= [{:path [0] :before nil}] (diff/changes [nil] []))))

(deftest shifted-sequences
  (let [bars (mapv #(hash-map :id %) (range 10000))
        inserted (into [{:id -1}] bars)]
    (is (= [{:path [0] :after {:id -1}}] (diff/changes bars inserted)))
    (is (= [{:path [0] :before {:id -1}}] (diff/changes inserted bars)))
    (is (= [{:path [9000 :id] :before 9000 :after -1}]
           (diff/changes bars (assoc-in bars [9000 :id] -1)))))
  (is (= [{:path [1] :after 2}] (diff/changes (list 1 3) (list 1 2 3))))
  (is (= [{:path [2] :before 3}] (diff/changes [1 2 3] [1 2]))))

(deftest compare-every-edn-position
  (let [tag #(with-meta % {:tag :v})
        cases [[{} (with-meta {} {}) true]
               [#{nil false} #{false nil} true]
               [{:a (list 1 2)} {:a (list 1 2)} true]
               [(tag ['x]) (tag (list 'x)) false]
               [{'a nil} {(tag 'a) nil} false]
               [#{'a} #{(tag 'a)} false]
               [#{:a} #{:b} false]
               [[:a] [:a nil] false]
               [(tag 'x) 'x false]
               [(with-meta [] {:v (tag {})}) (with-meta [] {:v {}}) false]
               [(with-meta [] (tag {})) [] true]
               [nil false false]]]
    (doseq [[x y expected] cases [a b] [[x y] [y x]]]
      (is (= expected (diff/same? a b) (empty? (diff/changes a b)))))))

(deftest changing-collection-kind-replaces-the-node
  (doseq [before [{:a 1} #{:a} [:a] '(:a)]]
    (is (= [{:path [:item] :before before :after :a}]
           (diff/changes {:item before} {:item :a})))
    (is (not (diff/same? before :a)))))
