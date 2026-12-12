(ns ncad.cad-api.reports-test
  (:require [clojure.test :refer [deftest is]]
            [ncad.cad-api.groups :as groups]
            [ncad.cad-api.statistics :as statistics]))

(deftest dashboards-preserve-data-and-reject-inconsistent-series
  (let [chart {:id "steel" :title "Steel" :type :pie :labels ["A"] :series [{:label "mass" :values [1/2]}]}
        render #(statistics/calculate (constantly %) "Totals" {})]
    (is (= [0.5] (get-in (render [chart]) [0 :series 0 :values])))
    (doseq [result [nil [chart chart] [(assoc chart :labels [])]
                    [(update chart :series into (:series chart))]
                    [(assoc-in chart [:series 0 :values] [-1])]
                    [(assoc-in chart [:series 0 :values] [true])]
                    [(assoc-in chart [:series 0 :values] [##NaN])]]]
      (is (= :invalid-statistics (try (render result) (catch Exception e (:code (ex-data e)))))))
    (is (thrown-with-msg? Exception #"Totals: missing mass"
          (statistics/calculate (fn [_ _] (throw (Exception. "missing mass"))) "Totals" {})))))

(defmulti group-by-name (fn [k _] k))
(defmethod group-by-name "Floor" [_ snapshot] (:rows snapshot))

(deftest group-selectors-and-ungrouped-instances
  (let [selector {:source "method" :key "Floor"}
        doc {:rows [{:value "lower" :label "Lower floor" :ids ["bar" "slab"]}]}
        select #(groups/matching-ids group-by-name doc ["bar" "slab" "other"]
                                     (groups/validate-filters! [(merge selector %)]))]
    (is (= #{"bar" "slab"} (select {:include ["lower"]})))
    (is (= #{"other"} (select {:exclude ["lower"]})))
    (is (= #{"other"} (select {:include [nil]})))
    (is (= [] (:fields (groups/query nil doc nil))))
    (doseq [rule [nil (assoc selector :key 3) (assoc selector :key " ") selector
                  (assoc selector :include nil :exclude [])
                  (assoc selector :exclude :x) (assoc selector :include [2])]]
      (is (thrown? Exception (groups/validate-filters! [rule]))))
    (is (thrown? Exception (groups/validate-filters! {})))
    (doseq [[f k] [[nil selector] [group-by-name (assoc selector :key "Unknown")]]]
      (is (thrown-with-msg? Exception #"Unknown group" (groups/query f doc k))))
    (doseq [rows [42 [{}] [{:value "x" :label 42 :ids []}]
                  [{:value "x" :ids 1}] [{:value "x" :ids [1]}]
                  (vec (repeat 2 {:value "x" :ids []}))]]
      (is (thrown-with-msg? Exception #"unique groups" (groups/query group-by-name {:rows rows} selector))))))
