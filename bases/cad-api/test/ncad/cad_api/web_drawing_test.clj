(ns ncad.cad-api.web-drawing-test
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]
            [ncad.cad-api.http :as http]
            [ncad.cad-api.project-settings :as settings]
            [ncad.cad-drawing.interface :as drawing]
            [ncad.cad-api.web-annotations :as dim]
            [ncad.cad-api.web-drawing :as web]))

(def ^:private request
  {:format :webgl :method "posts" :name "A-A"
   :plane {:origin [-10 -10 10] :normal [0 0 1] :x-axis [1 0 0]}
   :width-mm 60 :height-mm 20 :depth {:front 15 :back 15}})

(defn- error-code [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))

(defn- draw-region [opts request & args]
  (apply web/draw opts (settings/drawing-request {} request) args))

(defn- paper-view [build]
  {:make-view (fn [_ ctx] (build ctx))})

(deftest paper-text-factors-apply-in-local-text-coordinates
  (let [above "2340 (10 pcs)" below "spacing 200"
        dim (fn [axis]
              {:id (name axis) :axis axis :from [0 0] :to [5000 4000] :offset -500 :placement :fixed :text above})
        leader {:id "auto" :anchor [500 500] :above above :below below :shelf-offset-mm [18 8]}
        observed (atom nil)
        view (paper-view
               (fn [{:keys [view]}]
                 (reset! observed {:width (drawing/text-width-mm above (:paper-style view))
                                   :boxes (mapv #(get (dim/measure view (dim %)) :label-box-mm) [:x :y])})
                 [:drawing {}
                  [:leader leader]
                  [:leader (assoc leader :id "manual" :shelf-length-mm 27)]
                  [:dimension/chain {} [:dimension/linear (dim :x)] [:dimension/linear (dim :y)]]]))
        render (fn [family factor scale]
                 (:drawing (draw-region view {:format :webgl :scale scale
                                               :window {:x 0 :y 0 :width 6000 :height 6000 :top 320 :depth 320}
                                               :paper-style {:font-family family :text-width-factor factor}})))
        near? (fn [a b] (< (abs (- a b)) 1e-6))]
    (doseq [scale [50 100]
            family ["Geist Mono" "Arial Narrow" "Liberation Sans Narrow" "PT Sans" "PT Sans Narrow" "PT Serif" "IBM Plex Mono"]]
      (render family 1.0 scale)
      (let [wide @observed
            result (render family 0.8 scale)
            {:keys [width boxes]} @observed
            shelf (get-in result [:annotations 0 :shelf-length-mm])]
        (is (= [family 0.8] ((juxt :font-family :text-width-factor) (:paper-style result))))
        (is (near? width (* 0.8 (:width wide))))
        (is (near? shelf (+ 1.5 width)))
        (is (= 27 (get-in result [:annotations 1 :shelf-length-mm])))
        (is (near? width (* 0.8 (get-in result [:graphics 2 :natural-width-mm]))))
        (doseq [[axis box] (map-indexed vector boxes)]
          (is (near? (+ 1.2 width) (- (box (+ axis 2)) (box axis)))))
        (let [labels (filter #(and (= :text (:kind %)) (#{"x" "y"} (:annotation-id %))) (:graphics result))]
          (is (= [0 -90] (mapv :rotation-deg labels)))
          (is (every? #(near? width (* 0.8 (:natural-width-mm %))) labels)))))
    (doseq [[family factor] [["Unknown" 1.0] ["Arial Narrow" 0] ["Arial Narrow" ##NaN]]]
      (is (= :invalid-paper-style (error-code #(render family factor 50)))))))

(deftest section-leaders-use-view-coordinates-and-paper-offsets
  (let [leader {:id "callout's ID" :source-array-id "A"
                :anchor [100 200] :shelf-offset-mm [-20 8] :side :left
                :above "Ø10 <A&B>" :below "spacing 200"}
        request {:mode :section :section {:axis :y :height 600}
                 :window {:x 20 :y 30 :width 800 :height 1350 :top 400 :depth 50}}
        draw (fn [items format]
               (draw-region (paper-view (fn [_] (into [:drawing {}] (map #(vector :leader %) items))))
                             (assoc request :format format)))
        {:keys [bounds annotations graphics]} (:drawing (draw [leader] :webgl))
        [{[dot knee end] :points} marker & labels] graphics
        {:keys [scale units plane]} (:view (draw [leader] :data))]
    (is (= [10.0 :mm] [scale units]))
    (is (= {:origin [420 30 -200] :normal [1 0 0] :x-axis [0 1 0]} plane))
    (is (= [[10.0 -20.0] [-10.0 -28.0] :end] [dot knee (:text-anchor (first labels))]))
    (is (= dot (:center marker)))
    (is (= "A" (:source-array-id (first annotations))))
    (is (every? #(= (:id leader) (:annotation-id %)) graphics))
    (is (< (first bounds) (first end) (first knee)))
    (is (< (second (:at (first labels))) (second knee) (second (:at (second labels)))))
    (is (= [:drawing {} [:leader leader]] (:drawing (draw [leader] :data))))
    (doseq [items [[leader leader] [(assoc leader :anchor [1 nil])]
                   [(assoc leader :shelf-length-mm 0)] [(assoc leader :side :up)]]]
      (is (= :invalid-drawing-annotation (error-code #(draw items :webgl)))))))

(deftest repository-measures-its-fixed-dimension-in-view-axes
  (doseq [axis [:x :y] style [:asme :gost] scale [50 100]]
    (let [fixed {:axis axis :from [100 100] :to [500 550] :offset 30 :placement :fixed}
          measured (atom nil)
          view (paper-view
                (fn [{:keys [view]}]
                  (reset! measured (dim/measure view fixed))
                  (is (nil? (dim/measure view (assoc fixed :to (:from fixed)))))
                  [:drawing {} [:dimension/chain {}
                               [:dimension/linear (dissoc fixed :placement)]
                               [:dimension/linear (assoc fixed :id "dim/1")]]]))
          request {:format :webgl :style style :scale scale
                   :window {:x 0 :y 0 :width 1000 :height 1000 :top 10 :depth 5}}
          graphics (get-in (draw-region view request) [:drawing :graphics])
          [auto [x y :as rendered]] (keep :at graphics)
          coords (fn [kind] (for [g graphics :when (and (= kind (:kind g)) (= "dim/1" (:annotation-id g)))]
                              (vec (mapcat identity (:points g)))))
          [l b r t] (:label-box-mm @measured)
          screen (fn [coordinates] (vec (mapcat (fn [[a b]] [a (- b)]) (partition 2 coordinates))))
          matches? (fn [kind expected]
                     (let [actual (coords kind)]
                       (and (= (count actual) (count expected))
                            (every? #(< (abs %) 1e-8)
                                    (map - (flatten actual) (mapcat screen expected))))))]
      (is (< (abs (- x (/ (+ l r) 2))) 1e-8))
      (is (< (abs (+ y (/ (+ b t) 2))) 1e-8))
      (is (matches? :polyline (:lines-mm @measured)))
      (is (matches? :polygon (:arrows-mm @measured)))
      (is (not= auto rendered)))))

(deftest reinforcing-plan-paper-layout
  (let [leader {:id "position" :anchor [500 400] :shelf-offset-mm [4 8]
                :above "2340 (10 pcs)" :below "spacing 200"}
        view (paper-view
              (fn [{:keys [view]}]
                (let [props leader]
                  [:drawing {}
                   [:dimension/linear {:id "width" :axis :x :from [0 0] :to [1000 0] :offset -150}]
                   [:line {:from [0 0] :to [300 400] :source-array-id "A"
                           :start {:kind :open-arrow} :end {:kind :open-arrow}}]
                   [:leader props]
                   [:leader (assoc props :id "long lower" :above "A" :below (:above leader))]
                   [:leader (assoc props :id "override" :shelf-length-mm 13)]
                   [:leader (assoc props :id "computed" :shelf-length-mm (+ 1.5 (drawing/text-width-mm (:above leader) (:paper-style view))))]])))
        render #(draw-region view (merge {:window {:x 0 :y 0 :width 1500 :height 1200 :top 100 :depth 50}
                                           :format :webgl} %))
        half (:drawing (render {:scale 50}))
        full (:drawing (render {:scale 100}))
        custom (:drawing (render {:scale 100 :paper-style {:arrow-length-mm 4 :tick-length-mm 3 :text-height-mm 5}}))
        span (fn [d]
               (let [{:keys [start count]} (first (filter #(= :line (:kind %)) (:paths d)))]
                 (partition 4 (subvec (:positions d) (* 4 start) (* 4 (+ start count))))))
        arrow-length (fn [d] (let [[_ _ x1 y1] (nth (span d) 1)
                                   [_ _ x2 y2] (nth (span d) 2)]
                               (Math/hypot (/ (+ x1 x2) 2) (/ (+ y1 y2) 2))))
        tick-length (fn [d] (let [[[ax ay] [bx by]] (get-in d [:graphics 1 :points])]
                              (Math/hypot (- bx ax) (- by ay))))
        lengths #(vec (keep :shelf-length-mm (:annotations %)))
        raw (:drawing (render {:scale 100 :format :data}))]
    (is (= [30.0 24.0] (:paper-size-mm half) (mapv #(* 2 %) (:paper-size-mm full))))
    (is (= (take 4 (:positions half)) (map #(* 2 %) (take 4 (:positions full)))))
    (is (= [0.0 -0.0 6.0 -8.0] (first (span half))))
    (is (= 5 (count (span half))))
    (is (= {:from [0 0] :to [300 400] :source-array-id "A" :start {:kind :open-arrow} :end {:kind :open-arrow}}
           (select-keys (get-in raw [3 1]) [:from :to :source-array-id :start :end])))
    (is (every? #(< (abs (- 2.0 %)) 1e-8) (mapcat (juxt tick-length arrow-length) [half full])))
    (is (< (abs (- 4 (arrow-length custom))) 1e-8))
    (is (< (abs (- 3 (tick-length custom))) 1e-8))
    (is (= [21.0 21.0 13 21.0] (lengths half) (lengths full)))
    (is (= [40.5 40.5 13 40.5] (lengths custom)))
    (is (= [2.5 2.5 5] (mapv #(get-in % [:paper-style :text-height-mm]) [half full custom])))
    (is (not-any? :filled? (filter #(= "width" (:annotation-id %)) (:graphics half))))
    (is (= 2 (count (filter #(= :polygon (:kind %)) (get-in (render {:scale 100 :style :asme}) [:drawing :graphics])))))
    (is (= :invalid-view-boundary (error-code #(render {:show-boundary "false"}))))
    (doseq [scale [0 -1 "50" ##Inf ##NaN]]
      (is (= :invalid-view-scale (error-code #(render {:scale scale})))))
    (is (= :invalid-paper-style (error-code #(render {:paper-style {:text-height-mm -1}}))))
    (is (= :invalid-drawing
           (error-code #(draw-region (paper-view (constantly [:drawing {} [:line {:from [1 2] :to [1.0 2.0]}]]))
                                      {:format :webgl :window {:x 0 :y 0 :width 100 :height 80 :top 10 :depth 5}}))))))

(deftest short-dimensions-flip-arrows-and-move-the-label-outside
  (let [view {:style :asme :scale 50.0 :paper-style (get-in (settings/effective {}) [:drawing :paper-style])}
        spec {:axis :x :from [0 0] :to [200 0] :offset 500}
        layout (dim/measure view spec)
        long-layout (dim/measure view (assoc spec :to [5000 0]))]
    (is (= [[-1.0 10.0 0.0 10.0] [4.0 10.0 8.0 10.0]] (take 2 (:lines-mm layout))))
    (is (= [6.0 -2.0] (mapv #(nth % 2) (:arrows-mm layout))))
    (is (> (first (:label-box-mm layout)) 4))
    (is (= [98.0 2.0] (mapv #(nth % 2) (:arrows-mm long-layout))))
    (is (= [50.0 10.0] (:at-mm long-layout)))
    (is (= "2,125" (:text (dim/measure (assoc view :style :gost) (assoc spec :to [2.125 1])))))
    (is (= [:group {}] (dim/linear view (assoc spec :to [0 1]))))
    (doseq [invalid [{:axis :z} {:offset ##NaN} {:from [0]} {:to [##Inf 0]} {:text 2}]]
      (is (thrown? clojure.lang.ExceptionInfo (dim/measure view (merge spec invalid)))))))

(deftest lines-can-have-independent-endings
  (let [draw (fn [props]
               (draw-region {:make-view (fn [_ _]
                                           [:drawing {} [:line (merge {:from [0 0] :to [20 0]} props)]])}
                             (assoc request :format :webgl :scale 1)))]
    (is (= 1 (get-in (draw {}) [:drawing :paths 0 :count])))
    (is (= 3 (get-in (draw {:end {:kind :open-arrow}}) [:drawing :paths 0 :count])))
    (doseq [props [{:to [0 0]} {:start {:kind :unknown}} {:end {:kind :open-arrow :size-mm 0}}]]
      (is (thrown? clojure.lang.ExceptionInfo (draw props))))))

(deftest graphic-primitives-use-view-coordinates-and-paper-sizes
  (let [note {:id "detail-1" :custom [1 2]}
        view {:make-view (fn [_ _]
                           [:drawing {}
                            [:group {:annotation note :stroke-width-mm 0.3}
                             [:polyline {:points [[0 0] [40 30] [80 30]]}]
                             [:circle {:center [40 30] :radius-mm 2}]
                             [:text {:at [60 40] :text-anchor :middle :text "A&B"}]]])}
        draw #(draw-region view (assoc request :format % :scale 2))
        data (:drawing (draw :data))
        web (:drawing (draw :webgl))
        [line circle text] (:graphics web)]
    (is (= [note] [(get-in data [2 1 :annotation])] (:annotations web)))
    (is (= [40 30] (get-in data [2 3 1 :center])))
    (is (= [[0.0 0.0] [20.0 -15.0] [40.0 -15.0]] (:points line)))
    (is (= [[20.0 -15.0] 2] ((juxt :center :radius-mm) circle)))
    (is (= [[30.0 -20.0] :middle] ((juxt :at :text-anchor) text)))
    (is (every? #(= "detail-1" (:annotation-id %)) (:graphics web)))
    (is (<= 44.0 (nth (:bounds web) 2)))
    (is (every? #(= 0.3 (:stroke-width-mm %)) (:graphics web)))))

(deftest malformed-graphics-fail-before-export
  (doseq [node [[:polyline {:points [[0 0]]}]
                [:polygon {:points [[0 0] [3 2]]}]
                [:polygon {:points [[0 0] [3 2] [2 1]] :filled? :yes}]
                [:text {:at [0 0] :text "a" :rotation-deg ##Inf}]
                [:text {:at [0 0] :text "a" :baseline :unknown}]
                [:text {:at [0 ##NaN] :text "oops"}]
                [:text {:at [0 0] :text "x" :text-anchor :unknown}]
                [:circle {:center [0 0] :radius-mm -1}]
                [:group {:annotation "invalid"}]
                [:group {:annotation {:id " "}}]]]
    (is (= 422 (try (draw-region {:make-view (fn [_ _] [:drawing {} node])} request)
                    (catch clojure.lang.ExceptionInfo e (:status (ex-data e))))))))

(deftest raw-drawing-preserves-user-vocabulary
  (let [node [:drawing {:custom/workspace :plan/one}
              [:custom/object {:marks [:custom/label :custom/text]}]
              [:dimension/linear {:id "W" :dwg/style "custom"}]]
        opts (paper-view (constantly node))
        result (draw-region opts (dissoc request :format))
        json (json/read-str (#'http/json-text result))]
    (is (= node (:drawing result)))
    (is (= ["drawing" {"custom/workspace" "plan/one"}
            ["custom/object" {"marks" ["custom/label" "custom/text"]}]
            ["dimension/linear" {"id" "W" "dwg/style" "custom"}]]
           (get json "drawing")))
    (is (= :unsupported-drawing-node (error-code #(draw-region opts request))))
    (is (= :invalid-drawing-format (error-code #(draw-region opts (assoc request :format "svg")))))))

(deftest explicit-knee-is-in-model-coordinates
  (let [view (paper-view (constantly [:drawing {} [:leader {:id "a" :anchor [0 0] :knee [50 100] :above "A"}]]))]
    (is (= [1.0 -2.0] (get-in (draw-region view (assoc request :scale 50))
                               [:drawing :graphics 0 :points 1])))))

(deftest web-leaves-cannot-silently-discard-children
  (let [tree [:drawing {} [:line {:from [0 0] :to [1 1]} [:custom/mark {}]]]
        opts (paper-view (constantly tree))]
    (is (= tree (:drawing (draw-region opts (assoc request :format :data)))))
    (is (= :unsupported-drawing-node (error-code #(draw-region opts request))))))
