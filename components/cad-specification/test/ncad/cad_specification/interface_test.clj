(ns ncad.cad-specification.interface-test
  (:require [clojure.test :refer [deftest is]]
            [ncad.cad-specification.interface :as spec]))

(deftest named-method-uses-the-requested-snapshot
  (defmethod spec/make-specification "test/schedule" [_ {:keys [revision document]}]
    {:cells [["Bars" nil] [revision (:bars document)]]
     :merges [[0 0 1 2]]
     :formats [{:range [0 0 1 2] :style {:align :center :valign :middle :bold? true}}]
     :default-style {:font-size-mm 2.5 :font-family "PT Sans" :padding-mm 0 :wrap? false}
     :row-targets [nil {"floor" [0 2]}]})
  (try
    (is (some #{"test/schedule"} (spec/specification-names spec/make-specification)))
    (doseq [[revision bars] [[2 7] [1 3]]]
      (is (= [revision bars]
             (second (:cells (spec/calculate spec/make-specification "test/schedule"
                                             {:revision revision :document {:bars bars}}))))))
    (is (= :unknown-specification
           (try (spec/calculate spec/make-specification "test/missing" {})
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
    (finally (remove-method spec/make-specification "test/schedule"))))

(deftest invalid-tables-report-the-contract-error
  (defmethod spec/make-specification "test/table" [_ table] table)
  (try
    (doseq [table [{:cells [[##Inf]]}
                   {:cells [[1] []]}
                   {:cells [[1]] :row-targets []}
                   {:cells [[1]] :formats [{:range [0 1 1 1] :style {}}]}
                   {:cells [[1 nil]] :merges [[0 0 1 2] [0 1 1 1]]}
                   {:cells [[1 2]] :merges [[0 0 1 2]]}]]
      (is (= :invalid-specification
             (try (spec/calculate spec/make-specification "test/table" table)
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))
          (pr-str table)))
    (finally (remove-method spec/make-specification "test/table"))))

(deftest checks-every-row-of-a-merged-range
  (defmethod spec/make-specification "test/merge" [_ table] table)
  (try
    (let [table {:cells [["header" nil] [nil nil]] :merges [[0 0 2 2]]}
          calculate #(spec/calculate spec/make-specification "test/merge" %)]
      (is (= table (calculate table)))
      (is (thrown-with-msg? Exception #"top-left" (calculate (assoc-in table [:cells 1 0] 4))))
      (is (thrown-with-msg? Exception #"outside" (calculate (assoc table :merges [[0 0 3 2]]))))
      (is (thrown-with-msg? Exception #"matrix" (calculate {:cells [[true]]}))))
    (finally (remove-method spec/make-specification "test/merge"))))
