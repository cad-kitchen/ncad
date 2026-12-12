(ns ncad.cad-geometry.targets-test
  (:require [clojure.test :refer [deftest is]]
            [ncad.cad-geometry.interface :as geometry]
            [ncad.cad-kernel.interface :as kernel]))

(deftest placed-targets-keep-their-original-revision-and-indices
  (let [before {:revision 1 :document {:notes "selected posts"}}
        {:keys [scene show!]}
        (geometry/open-preview!
         (fn [{:keys [kind]}]
           (if (= :initial kind)
             {:bodies {:put {"post" (geometry/build-shape! [:cylinder {:center [0 0 0] :normal [0 0 1] :height 8 :radius 1}])}}
              :instances {:put (into {} (map-indexed
                                         (fn [i [id x]]
                                           [id {:body-id "post" :order i
                                                :placement [1 0 0 0 1 0 0 0 1 x 0 0]}])
                                         [["outside" 100] ["a" 0] ["hidden" 10] ["z" 20]]))}}
             {:bodies {:remove #{"post"}} :instances {:remove #{"a" "z" "hidden" "outside"}}})))
        copy kernel/copy-shape
        transform kernel/transform
        copies (atom [])
        placed (atom [])]
    (with-open [_ scene]
      (show! before)
      (with-redefs [kernel/copy-shape (fn [s] (let [c (copy s)] (swap! copies conj c) c))
                    kernel/transform
                    (fn [s matrix]
                      (when (empty? @placed)
                        ;; Replacing the scene closes the original prototype before the first placement.
                        (let [updated (future (show! {:revision 2 :document {:entities {}}}) :done)]
                          (is (= :done (deref updated 5000 :timeout)))))
                      (let [p (transform s matrix)] (swap! placed conj p) p))]
        (geometry/with-targets scene
          {:bounds [[-5 -5 -5] [30 5 10]]
           :select-ids (fn [snapshot]
                         (is (= before snapshot))
                         #{"outside" "a" "z"})}
          (fn [{:keys [snapshot targets]}]
            (is (= before snapshot))
            (is (= 2 (geometry/with-scene scene (comp :revision :snapshot))))
            (is (= [1 3] (mapv (comp :instance-index :source) targets)))
            (is (= ["a" "z"] (mapv (comp :instance-id :source) targets)))
            (is (every? #(pos? (kernel/volume (:shape %))) targets)))))
      (is (= 1 (count @copies)))
      (is (= 2 (count @placed)))
      (doseq [shape (concat @copies @placed)]
        (is (thrown? IllegalArgumentException (kernel/volume shape)))))))

(deftest empty-solids-have-no-drawing-targets
  (let [solid [:cylinder {:center [0 0 0] :normal [0 0 1] :radius 2 :height 4}]
        {:keys [scene show!]} (geometry/open-preview!
                               (fn [_]
                                 {:bodies {:put {"empty" (geometry/build-shape! [:cut {} solid solid])}}
                                  :instances {:put {"i" {:body-id "empty"}}}}))]
    (with-open [_ scene]
      (show! {:revision 0 :document {}})
      (is (= [] (geometry/with-targets scene {:bounds [[-10 -10 -10] [10 10 10]]} :targets))))))
