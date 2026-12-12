(ns ncad.cad-kernel.cylinder-property-test
  (:require [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.properties :as prop]
            [malli.core :as m]
            [malli.generator :as mg]
            [ncad.cad-kernel.interface :as cad]))

(def cylinder-cases
  (let [dimension [:int {:min 1 :max 500}]
        coordinate [:int {:min -500 :max 500}]]
    (mg/generator [:map [:center [:tuple coordinate coordinate]]
                   [:radius dimension] [:height dimension]
                   [:slice-percent [:int {:min 1 :max 99}]]])))

(defspec cylinder-section-preserves-circle 100
  (prop/for-all [{:keys [center radius height slice-percent]} cylinder-cases]
    (with-open [disk (cad/region {:kind :circle :center (conj center 0)
                                  :normal [0 0 1] :radius radius})
                body (cad/extrude disk [0 0 height])]
      (let [z (* height (/ slice-percent 100.0))
            drawing (cad/section [{:source {:body-id :bar} :shape body}]
                                 {:plane {:origin [0 0 z] :normal [0 0 1] :x-axis [1 0 0]}})
            [{:keys [curve source]}] (:edges drawing)]
        (and (m/validate cad/drawing-schema drawing)
             (= 1 (count (:edges drawing)))
             (= {:body-id :bar} source)
             (= :circle (:kind curve))
             (every? #(< (abs %) 1e-6) (map - center (:center curve)))
             (< (abs (- radius (:radius curve))) 1e-6))))))
