(ns ncad.cad-kernel.interface-test
  (:require [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [ncad.cad-kernel.interface :as k]
            [ncad.cad-kernel.interface.geometry :as geom]
            [ncad.cad-kernel.interface.tree :as forms]
            [ncad.cad-kernel.tree :as tree])
  (:import [ncad.kernel CadKernel Measurements Shape$Body Shape$ClosedWire Shape$Face Shape$Solid Transforms]
           [ncad.kernel.geometry Coordinates$Point3 Coordinates$Vector3 Segment$Line]))

(def xy {:origin [0 0 0] :normal [0 0 1] :x-axis [1 0 0]})
(defn at-z [z] (assoc xy :origin [0 0 z]))
(defn placement [x y z] [[1 0 0 x] [0 1 0 y] [0 0 1 z] [0 0 0 1]])
(def square {:start [0 0 0] :segments [{:kind :line :to [10 0 0]} {:kind :line :to [10 10 0]}
                                         {:kind :line :to [0 10 0]}] :closed? true})
(def disk {:kind :circle :center [5 5 0] :radius 2 :normal [0 0 1]})
(defn box []
  (with-open [p (k/path square) f (k/region p)] (k/extrude f [0 0 4])))
(defn cylinder []
  (with-open [f (k/region disk)] (k/extrude f [0 0 4])))
(defn checked-edges [drawing]
  (is (m/validate k/drawing-schema drawing) (pr-str (m/explain k/drawing-schema drawing)))
  (:edges drawing))
(defn curves [shape plane]
  (mapv :curve (checked-edges (k/section [{:source {:body-id :part} :shape shape}] {:plane plane}))))
(defn approx [a b] (< (abs (- a b)) 1e-6))
(defn endpoints [cs]
  (set (mapv #(mapv (fn [d] (Math/round (double d))) %) (mapcat (juxt :a :b) cs))))

(def mesh-options {:deflection 0.5 :angular-deflection 0.3})

(defn- signed-mesh-volume [{:keys [positions indices]}]
  (let [points (mapv vec (partition 3 positions))]
    (/ (reduce +
               (for [[a b c] (partition 3 indices)
                     :let [[x y z] (points a)
                           [u v w] (points b)
                           [p q r] (points c)]]
                 (+ (* x (- (* v r) (* w q)))
                    (* y (- (* w p) (* u r)))
                    (* z (- (* u q) (* v p))))))
       6.0)))

(deftest tessellation-copies-positions-and-oriented-indices
  (let [{:keys [positions indices vertex-count triangle-count face-count] :as mesh}
        (with-open [body (box)
                    moved (k/transform body (placement 20 -30 15))
                    copy (k/copy-shape moved)]
          (k/tessellate! copy (k/tessellation-options mesh-options)))
        points (set (mapv vec (partition 3 positions)))]
    ;; The arrays still work after all shape handles and native buffers have closed.
    (is (instance? (class (double-array 0)) positions))
    (is (instance? (class (int-array 0)) indices))
    (is (= [24 12 6] [vertex-count triangle-count face-count]))
    (is (every? #(<= 0 % (dec vertex-count)) indices))
    (is (= (set (for [x [20.0 30.0] y [-30.0 -20.0] z [15.0 19.0]] [x y z])) points))
    (is (approx 400 (signed-mesh-volume mesh)))))

(deftest tessellation-precision-and-empty-shapes
  (with-open [body (cylinder)]
    (let [coarse (k/tessellate body {:deflection 1 :angular-deflection 0.8})
          fine (k/tessellate body {:deflection 0.02 :angular-deflection 0.12})]
      (is (< 0 (:triangle-count coarse) (:triangle-count fine))))
    (doseq [options [(dissoc mesh-options :angular-deflection)
                     (assoc mesh-options :deflection 1e-8)
                     (assoc mesh-options :deflection ##Inf)
                     (assoc mesh-options :angular-deflection Math/PI)
                     (assoc mesh-options :angular-deflection 0)]]
      (is (thrown? IllegalArgumentException (k/tessellate! body options)))))
  (with-open [wire (k/path square)]
    (let [{:keys [positions indices face-count]} (k/tessellate wire mesh-options)]
      (is (zero? face-count))
      (is (zero? (alength ^doubles positions)))
      (is (zero? (alength ^ints indices))))))

(deftest sections-and-booleans
  (with-open [slab (box) tool (cylinder) hole (k/cut slab tool)
              filled (k/fuse [hole tool]) single (k/fuse [slab]) empty-body (k/cut slab slab)]
    (let [outline (curves slab (at-z 2))
          cut (curves hole (at-z 2))
          circle (first (filter #(= :circle (:kind %)) cut))]
      (is (= 4 (count outline)))
      (is (= #{[0 0] [10 0] [10 10] [0 10]} (endpoints outline)))
      (is (= {:line 4 :circle 1} (frequencies (map :kind cut))))
      (is (every? true? (map approx (:center circle) [5 5])))
      (is (approx 2 (:radius circle)))
      (is (= outline (curves single (at-z 2))))
      (is (= {:line 4} (frequencies (map :kind (curves filled (at-z 2))))))
      (is (empty? (curves slab (at-z 5))))
      (is (empty? (curves empty-body (at-z 2))))
      (is (= {:edges []} (k/project [{:source {:body-id 1} :shape empty-body}]
                                    {:plane xy :depth {:front 10 :back 1}}))))))

(deftest bounds-cover-placed-shapes-and-are-absent-for-empty-solids
  (with-open [shape (cylinder) moved (k/transform shape (placement 20 -30 15))
              empty-shape (k/cut shape shape)]
    (let [[minimum maximum] (k/bounds moved)]
      (is (every? true? (map #(and (<= %1 %2) (approx %1 %2)) minimum [23 -27 15])))
      (is (every? true? (map #(and (>= %1 %2) (approx %1 %2)) maximum [27 -23 19]))))
    (is (nil? (k/bounds empty-shape)))))

(deftest paths-and-placement
  (let [rotation [[0 -1 0 20] [1 0 0 30] [0 0 1 0] [0 0 0 1]]]
    (with-open [p (k/path square)
                rotated (k/transform p rotation)
                f (k/region rotated)
                elevated (k/transform f (placement 0 0 5))
                s (k/extrude elevated [0 0 10])
                translated (k/transform s (placement 10 0 0))]
      (is (= #{[20 30] [30 30] [20 40] [30 40]} (endpoints (curves translated (at-z 7)))))
      (is (= #{[10 30] [20 30] [10 40] [20 40]} (endpoints (curves s (at-z 7)))))
      (is (empty? (curves translated (at-z 4))))))
  (with-open [outline (k/path {:start [-4 0 0] :closed? true
                               :segments [{:kind :arc :via [0 4 0] :to [4 0 0]}
                                          {:kind :line :to [-4 0 0]}]})
              face (k/region outline) prism (k/extrude face [0 0 5])]
    (let [cs (curves prism (at-z 2)) arc (first (filter #(= :arc (:kind %)) cs))]
      (is (= #{:arc :line} (set (map :kind cs))))
      (is (every? true? (map approx [0 4] (:via arc)))))))

(deftest curved-geometry
  (with-open [spine (k/path {:start [0 0 0]
                             :segments [{:kind :line :to [10 0 0]}
                                        {:kind :arc :via [15 5 0] :to [10 10 0]}
                                        {:kind :line :to [0 10 0]}]})
              bar (k/sweep {:kind :circle :radius 1} spine)]
    (let [cs (curves bar {:origin [5 0 0] :normal [1 0 0] :x-axis [0 1 0]})]
      (is (= [:circle :circle] (mapv :kind cs)))
      (is (every? #(approx 1 (:radius %)) cs))
      (is (= #{0 10} (set (map #(Math/round (double (first (:center %)))) cs))))))
  (with-open [p (k/path {:start [0 0 0]
                         :closed? true
                         :segments [{:kind :bezier 
                                     :controls [[0 6 0] [8 6 0]] 
                                     :to [8 0 0]}]})
              f (k/region p) s (k/extrude f [0 0 2])]
    (let [spans (filter #(= :bezier (:kind %)) (curves s (at-z 1)))
          ends (mapcat (juxt first last) (map :poles spans))]
      ;; Section may split and degree-elevate the source cubic.
      (is (= #{[0.0 0.0] [8.0 0.0]} (set (filter #(zero? (second %)) ends))))
      (is (every? #(= 2 (count %)) (mapcat :poles spans)))
      (is (every? #(nil? (:weights %)) spans))))
  (with-open [s (cylinder)]
    (let [ell (curves s {:origin [5 5 2] :normal [0 0.3 1] :x-axis [1 0 0]})]
      (is (seq ell))
      (is (every? #(and (= :bezier (:kind %)) (= (count (:poles %)) (count (:weights %)))
                        (every? pos? (:weights %))) ell)))))

(deftest transformed-boxes-and-overlap
  (let [matrix [[0 -1 0 7] [1 0 -2 1] [0 0 -1 3] [0 0 0 1]]
        corners (for [x [-2 3] y [1 4] z [5 9]] (geom/transform-point matrix [x y z]))
        box (geom/transformed-bounds [[-2 1 5] [3 4 9]] matrix)]
    (is (= [(apply mapv min corners) (apply mapv max corners)] box))
    (is (geom/overlaps? box [(second box) [10 10 10]]))
    (is (not (geom/overlaps? box [[7 -20 -10] [10 10 10]])))
    (is (not (geom/overlaps? nil box)))))

(deftest placed-axes-and-clipped-polylines
  (let [matrix (geom/placement-matrix [0 1 0 -1 0 0 0 0 1 10 20 30])
        axis (geom/path-points {:start [-5 1 0] :segments [{:kind :line :to [5 1 0]}]})
        [start end] (mapv (partial geom/transform-point matrix) axis)]
    (is (= [[9 15 30] [9 25 30]] [start end]))
    (is (= [[9 18 30] [9 22 30]]
           (geom/clip-segment start end [0 18 30] [10 22 40])))
    (is (nil? (geom/clip-segment start end [10 18 30] [20 22 40]))))
  (let [points (geom/curve-points {:kind :line :a [-1.0 5.0] :b [11.0 5.0]} 0.1)]
    (is (= [[[0.0 5.0] [10.0 5.0]]]
           (geom/clip-polyline points [0 0] [10 10])))
    (is (empty? (geom/clip-polyline [[5 5] [5 5]] [0 0] [10 10])))))

(deftest clipped-edges-keep-visible-segments-and-measurable-extents-by-source
  (let [a {:body-id "bar" :instance-index 0}
        b {:body-id "bar" :instance-index 1}
        line (fn [source p q] {:source source :curve {:kind :line :a (mapv double p) :b (mapv double q)}})
        clip #(geom/clipped-edges % [10 6] 0.1)]
    (testing "A fully visible source keeps both extents, including an edge on the boundary"
      (is (= [{:source a :segments [[[1.0 2.0] [4.0 2.0]] [[4.0 0.0] [10.0 0.0]]]
               :complete-x? true :complete-y? true}]
             (clip [(line a [1 2] [4 2]) (line a [4 0] [10 0])]))))
    (testing "Clipping is independent for each placement and axis"
      (let [result (clip [(line b [8 8] [8 4]) (line a [-5 3] [15 3])])]
        (is (= [{:source a :segments [[[0.0 3.0] [10.0 3.0]]] :complete-x? false :complete-y? true}
                {:source b :segments [[[8.0 6.0] [8.0 4.0]]] :complete-x? true :complete-y? false}]
               (sort-by (comp :instance-index :source) result)))))
    (testing "A source outside the window or touching just one corner has no visible segment"
      (is (= [] (clip [(line a [2 7] [8 7]) (line b [-1 1] [1 -1])]))))
    (testing "An invisible edge of a visible source still limits what can be measured"
      (is (= [{:source a :segments [[[2.0 1.0] [4.0 1.0]]] :complete-x? true :complete-y? false}]
             (clip [(line a [2 1] [4 1]) (line a [2 7] [4 7])]))))))

(deftest sampling-projected-curves
  (let [arc (geom/curve-points {:kind :arc :a [1 0] :via [0 -1] :b [-1 0]} 0.1)
        circle (geom/curve-points {:kind :circle :center [0 0] :radius 2} 0.1)]
    (is (= [[1 0] [-1 0]] [(first arc) (peek arc)]))
    (is (approx -1 (apply min (map second arc))))
    (is (every? (fn [[x y]] (approx 2 (Math/hypot x y))) circle)))
  (let [curve {:kind :bezier :poles [[0 0] [1 2] [2 0]]}]
    (is (some #{[1.0 1.0]} (geom/curve-points curve 0.1)))
    (is (some #{[1.0 1.5]} (geom/curve-points (assoc curve :weights [1 3 1]) 0.1)))))

(deftest circular-drawing-curves-meet-the-paper-tolerance
  (let [chord-error (fn [radius [[ax ay] [bx by]]]
                      (- radius (Math/hypot (* 0.5 (+ ax bx)) (* 0.5 (+ ay by)))))]
    (doseq [radius [15 1000 5000]
            scale [10 50]
            curve [{:kind :circle
                    :center [0 0]
                    :radius radius}
                   {:kind :arc
                    :a [radius 0]
                    :via [0 radius]
                    :b [(- radius) 0]}]]
      (let [tolerance (* 0.04 scale)
            points (geom/curve-points curve tolerance)
            error (apply max (map (partial chord-error radius) (partition 2 1 points)))]
        (is (<= error tolerance) (str (:kind curve) ", radius " radius ", scale 1:" scale))))
    (let [radius 1000
          curve {:kind :circle
                 :center [0 0]
                 :radius radius}
          [{:keys [segments complete-x? complete-y?]}]
          (geom/clipped-edges [{:source {:body-id "circle"}
                                :curve curve}] [radius radius] 0.4)]
      (is (seq segments))
      (is (false? complete-x?))
      (is (false? complete-y?))
      (is (every? #(<= (chord-error radius %) 0.4) segments))
      (is (every? #(<= 0 % radius) (flatten segments)))
      (is (= :curve-tolerance-unreachable
             (try (geom/curve-points curve 1e-10)
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
      (is (= :invalid-curve-tolerance
             (try (geom/curve-points curve 0)
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))
    (let [path (geom/path-points {:start [1 0 0]
                                  :segments [{:via [0 1 0]
                                              :to [-1 0 0]}]})]
      (is (= [[1 0 0] [-1 0 0]] [(first path) (peek path)]))
      (is (= 25 (count path)))
      (is (= 65 (count (geom/circle-points [0 0 0] 1)))))))

(deftest projects-all-targets-together-in-view-coordinates
  (with-open [rear (cylinder) box (box) front (k/transform box (placement 0 0 10))]
    (let [targets [{:source {:body-id "back"} :shape rear} {:source {:body-id "front"} :shape front}]
          plane (assoc (at-z 15) :x-axis [0 1 0])
          view {:plane plane :depth {:front 1 :back 20}}
          visible (checked-edges (k/project targets view))
          all (checked-edges (k/project targets (assoc view :hidden-line? false)))
          near (checked-edges (k/project targets (assoc view :depth {:front 0 :back 3})))]
      (is (= #{{:body-id "front"}} (set (map :source visible))))
      (is (= #{[0 0] [10 0] [0 -10] [10 -10]} (endpoints (map :curve visible))))
      (is (= #{{:body-id "front"} {:body-id "back"}} (set (map :source all))))
      (is (= #{{:body-id "front"}} (set (map :source near))))
      (is (= {:edges []} (k/project targets (assoc view :depth {:front 1 :back 0}))))
      (is (= {:edges []} (k/section [] view))))))

(deftest section-and-projection-share-a-view
  (with-open [body (cylinder)]
    (let [targets [{:source {:body-id :bar} :shape body}]
          view {:plane (at-z 2) :depth {:front 1 :back 1} :name "A-A" :scale 50}
          section (k/section targets view)]
      (is (= [:circle] (mapv (comp :kind :curve) (checked-edges section))))
      (is (seq (checked-edges (k/project targets view))))
      (is (= section (k/section targets (select-keys view [:plane]))))
      (is (= section (k/section targets (assoc view :depth {:front 5 :back 20} :hidden-line? false)))))))

(deftest edges-preserve-the-source-of-each-placement
  (with-open [a (cylinder) b (k/transform a (placement 20 0 0))]
    (let [placements [{:body-id "part" :instance-id [:part 7]}
                      {:body-id "part" :instance-id [:part 2]}]
          targets (mapv (fn [source shape] {:source source :shape shape}) placements [a b])
          view {:plane (at-z 2) :depth {:front 4 :back 4}}]
      (doseq [operation [k/section k/project]]
        (let [edges (checked-edges (operation targets view))]
          (is (= (set placements) (set (map :source edges))))
          (is (every? #(= #{:source :curve} (set (keys %))) edges)))
        (is (thrown-with-msg? IllegalArgumentException #"distinct target IDs"
              (operation (assoc-in targets [1 :source] (first placements)) view)))))))

(deftest rejects-invalid-input-without-crossing-the-native-boundary-unsafely
  (doseq [bad [(assoc square :start [1 2]) (assoc square :closed? :yes) (assoc square :segments [])
               (assoc square :segments [{:kind :spline :to [1 2 3]}])
               (assoc square :segments [{:kind :bezier :to [1 2 3] :controls []}])
               (assoc square :start [0 ##NaN 0])]]
    (is (thrown? IllegalArgumentException (k/path bad))))
  (is (thrown? RuntimeException (k/region (assoc disk :normal [0 0 0]))))
  (is (thrown? IllegalArgumentException (k/region (assoc disk :radius -1))))
  (is (thrown? IllegalArgumentException (k/region :bad)))
  (is (thrown? IllegalArgumentException (k/fuse [])))
  (is (thrown? IllegalArgumentException (k/section [{:source {:body-id "a"}}] {:plane xy})))
  (is (thrown? RuntimeException (k/section [] {:plane (assoc xy :x-axis [0 0 1])})))
  (is (thrown? IllegalArgumentException (k/project [] {:plane xy :depth {:front -1 :back 2}})))
  (with-open [p (k/path {:start [0 0 0] :segments [{:kind :line :to [1 0 0]}]})
              s (box)]
    (is (thrown? RuntimeException (k/region p)))
    (is (thrown? IllegalArgumentException (k/sweep {:kind :square} p)))
    (is (thrown? IllegalArgumentException (k/transform s [[1]])))
    (is (thrown? IllegalArgumentException (k/transform s [[2 0 0 0] [0 1 0 0] [0 0 1 0] [0 0 0 1]]))))
  (let [s (box)]
    (.close s)
    (is (thrown? IllegalArgumentException (k/fuse [s])))))

(deftest rejects-malformed-edn
  (doseq [v [nil {:x 1} [1 "2" 3] [1 ##Inf 3]]]
    (is (thrown? IllegalArgumentException (k/path (assoc square :start v)))))
  (is (thrown? IllegalArgumentException (k/path (assoc square :segments nil))))
  (is (thrown? IllegalArgumentException (k/path {:start [0 0 0] :segments [{:kind :bezier :to [1 1 1]}]})))
  (is (thrown? IllegalArgumentException (k/region (dissoc disk :radius))))
  (is (thrown? IllegalArgumentException (k/fuse nil)))
  (is (thrown? IllegalArgumentException (k/section {} {:plane xy})))
  (is (thrown? IllegalArgumentException (k/section [{:shape nil}] {:plane xy})))
  (is (thrown-with-msg? IllegalArgumentException #"\[:plane\]" (k/section [] xy)))
  (doseq [opts [{:depth {:front 1 :back 2} :hidden-line? :yes}
                {:depth {:back 5}} {:depth {:front 1 :back -1}} {:depth {:front 0 :back 0}}]]
    (is (thrown? IllegalArgumentException (k/project [] (assoc opts :plane xy)))))
  (with-open [s (box)]
    (doseq [m [nil [[1 0 0 0] [0 1 0 0] [0 0 1 0] [0 0 1 1]]
               [[1 0 0 0] [1 0 0 0] [0 0 1 0] [0 0 0 1]]
               [[1 0 0 0] [0 1 0 0] [0 0 -1 0] [0 0 0 1]]]]
      (is (thrown? IllegalArgumentException (k/transform s m))))))

(deftest depth-clips-an-oblique-extrusion
  (with-open [p (k/path square) f (k/region p) s (k/extrude f [10 0 10])]
    (let [query (fn [z] (k/project [{:source {:body-id :slab} :shape s}]
                                   {:plane (at-z z) :depth {:front 1 :back 1}}))
          xs (map first (mapcat (juxt :a :b) (map :curve (:edges (query 5)))))]
      (is (approx 4 (apply min xs)))
      (is (approx 16 (apply max xs)))
      (let [front-cap (map first (mapcat (juxt :a :b) (map :curve (:edges (query 0)))))]
        (is (approx 0 (apply min front-cap)))
        (is (approx 11 (apply max front-cap))))
      (is (= {:edges []} (query -10)))
      (is (= {:edges []} (query 20))))))

(deftest path-contract
  (is (m/validate k/path-schema square))
  (is (m/validate k/path-schema (assoc square :start [1/2 0.0M 3N] :label "slab")))
  (let [arc {:kind :arc :to [4 5 6]}
        invalid (assoc-in square [:segments 2] arc)]
    (is (= [[:segments 2 :via]] (mapv :in (:errors (m/explain k/path-schema invalid)))))
    ;; Even a geometrically degenerate first arc must not reach OCC before this error.
    (is (thrown-with-msg? IllegalArgumentException #"\[:segments 2 :via\]"
          (k/path (assoc-in invalid [:segments 0] {:kind :arc :via [1 0 0] :to [2 0 0]}))))
    (is (thrown-with-msg? IllegalArgumentException #"\[:segments 2 :via 1\]"
          (k/path (assoc-in invalid [:segments 2 :via] [1 ##-Inf 0])))))
  (is (thrown-with-msg? IllegalArgumentException #"\[:segments 1 :kind\]"
        (k/path (assoc-in square [:segments 1 :kind] :spline))))
  (is (thrown-with-msg? IllegalArgumentException #"\[:segments 0 :controls\]"
        (k/path (assoc square :segments [{:kind :bezier :to [1 2 3]
                                          :controls (vec (repeat 25 [1 0 0]))}]))))
  (is (thrown? IllegalArgumentException (k/path (mapcat identity square)))))

(deftest view-and-solid-contracts
  (with-open [face (k/region disk) slab (box)]
    (is (thrown-with-msg? IllegalArgumentException #"\[1\]" (k/extrude face [0 ##NaN 1])))
    (is (thrown-with-msg? IllegalArgumentException #"\[:radius\]"
          (k/region (assoc disk :radius ##Inf))))
    (is (thrown-with-msg? IllegalArgumentException #"distinct target IDs"
          (k/section (vec (repeat 2 {:source {:body-id :slab} :shape slab})) {:plane xy})))
    (is (thrown-with-msg? IllegalArgumentException #"\[:plane :normal 2\]"
          (k/project [] {:plane (assoc xy :normal [0 0 nil]) :depth {:front 1 :back 0}})))
    (is (thrown-with-msg? IllegalArgumentException #"\[:depth :front\]"
          (k/project [] {:plane xy :depth {:front "2" :back 0}})))))

(deftest drawing-contract
  (let [curve {:kind :bezier :poles [[0 0] [1 1] [2 0]]}
        drawing {:edges [{:source {:body-id "slab-1"} :curve curve}]}]
    (is (m/validate k/drawing-schema {:edges []}))
    (is (m/validate k/drawing-schema drawing))
    (is (m/validate k/drawing-schema (assoc-in drawing [:edges 0 :curve :weights] [1 0.5 1])))
    (doseq [weights [[1 1] [1 -1 1] [1 ##NaN 1] nil]]
      (is (false? (m/validate k/drawing-schema (assoc-in drawing [:edges 0 :curve :weights] weights)))))
    (is (false? (m/validate k/drawing-schema (update-in drawing [:edges 0] dissoc :source))))
    (doseq [bad [{} {:instance-id 0} {:body-id nil} {:body-id "a" :instance-id nil} {:body-id "a" :kind :part}]]
      (is (false? (m/validate k/drawing-schema (assoc-in drawing [:edges 0 :source] bad)))))
    (is (false? (m/validate k/drawing-schema (assoc-in drawing [:edges 0 :curve :poles 0] [0 0 0]))))))

(deftest native-modeling-boundaries
  (with-open [disk-face (k/region disk)]
    (is (thrown? RuntimeException (k/extrude disk-face [0 0 0])))
    (is (thrown? RuntimeException (k/extrude disk-face [5 0 0]))))
  (is (thrown? RuntimeException
               (k/path {:start [0 0 0] :segments [{:kind :arc :via [1 0 0] :to [2 0 0]}]})))
  (with-open [axis (k/path {:start [0 0 0] :segments [{:kind :line :to [0 0 8]}]})]
    ;; A bare wire has no faces to contribute to a solid view.
    (is (= {:edges []}
           (k/project [{:source {:body-id :wire} :shape axis}] {:plane xy :depth {:front 10 :back 1}}))))
  (with-open [p (k/path {:start [0 0 0] :closed? true
                         :segments [{:kind :line :to [10 10 0]} {:kind :line :to [0 10 0]}
                                    {:kind :line :to [10 0 0]}]})]
    (is (thrown? RuntimeException (k/region p)))))

(deftest java-shape-types-and-ownership
  (with-open [wire (CadKernel/closedWire (Coordinates$Point3. 0 0 0)
                    [(Segment$Line. (Coordinates$Point3. 10 0 0))
                     (Segment$Line. (Coordinates$Point3. 10 10 0))
                     (Segment$Line. (Coordinates$Point3. 0 10 0))])
              wire-copy (Transforms/copy wire)
              solid (with-open [face (CadKernel/region wire-copy)
                                face-copy (Transforms/copy face)]
                      (is (instance? Shape$Face face-copy))
                      (CadKernel/extrude face-copy (Coordinates$Vector3. 0 0 4)))
              empty-body (CadKernel/cut solid solid)]
    (is (instance? Shape$ClosedWire wire-copy))
    (is (instance? Shape$Solid solid))
    (is (approx 400 (Measurements/volume solid)))
    (is (instance? Shape$Body empty-body))
    (is (.isEmpty (Measurements/bounds empty-body)))))

(deftest hiccup-builds-owned-java-shapes
  (let [slab (forms/extrude-form {:kind :polygon :points [[0 0 0] [10 0 0] [10 10 0] [0 10 0]]}
                                 [0 0 4])
        spine (forms/sweep-form {:kind :circle :radius 2}
                                {:start [0 0 0] :segments [{:kind :line :to [0 0 4]}]})
        circle (dissoc disk :kind)
        cutter [:cylinder (assoc circle :height 4)]]
    (with-open [hole (tree/make-entity [:cut {} slab cutter])
                filled (tree/make-entity
                        [:transform {:matrix (placement 20 0 0)}
                         [:fuse {} [:cut {} slab cutter]
                          (forms/extrude-form disk [0 0 4])]])
                bar (tree/make-entity spine)]
      (is (= [:sweep {:radius 2}
              [:path {:start [0 0 0]} [:line {:to [0 0 4]}]]]
             spine))
      (is (approx (- 400 (* 16 Math/PI)) (k/volume hole)))
      (is (approx 400 (k/volume filled)))
      (is (approx (* 16 Math/PI) (k/volume bar)))
      (is (= "#<ncad/shape>" (pr-str hole)))))
  (doseq [form [nil [0 {}] [:disk nil] [:extrude {:displacement [0 0 4]}]
                [:fuse {}] [:cylinder {:center [0 0 0] :normal [0 0 0] :radius 2 :height 4}]]]
    (is (thrown? IllegalArgumentException (tree/make-entity form))))
  (doseq [contour ['([0 0] [1 0] [0 1]) [[0 0] [1 0]]
                   [[0 0] [1 0] nil] [[0 0] [1 0] [0 1 2]]]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Expected a contour"
          (forms/extrude-form contour [0 0 4])))))

(deftest cutting-a-profile-built-from-tree-forms
  (let [plate (forms/extrude-form [[0 0] [10 0] [10 10] [0 10]] [0 0 4])
        hole (forms/extrude-form disk [0 0 4])]
    (with-open [cut (forms/make-entity (forms/cut-form plate hole))]
      (is (approx (- 400 (* 16 Math/PI)) (k/volume cut))))))

(deftest sampling-limits-and-arc-orientation
  (let [curve {:kind :bezier :poles [[0 0] [2 3] [-2 3] [0 0]]}
        points (geom/curve-points curve 1e-14)]
    (is (= 4097 (count points)))
    (is (every? zero? (concat (first points) (peek points))))
    (is (approx 2.25 (apply max (map second points)))))
  (doseq [sign [1 -1]]
    (let [major (geom/curve-points {:kind :arc :a [1 0] :via [-1 0] :b [0 sign]} 0.1)]
      (is (= [0 sign] (peek major)))
      (is (approx -1 (apply min (map first major))))
      (is (some #(approx (- sign) (second %)) major))))
  (is (thrown? IllegalArgumentException (geom/curve-points {:kind :unknown} 0.1))))

(deftest empty-and-disjoint-boxes
  (let [a [[0 0 0] [2 2 2]], b [[3 0 0] [4 2 2]]]
    (is (false? (geom/overlaps? a nil)))
    (is (false? (geom/overlaps? a b)))
    (is (false? (geom/overlaps? b a)))))
