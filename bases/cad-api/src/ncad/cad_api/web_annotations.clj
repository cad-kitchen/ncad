(ns ncad.cad-api.web-annotations
  "Lay out annotation nodes for the WebGL viewer in paper millimetres."
  (:require [clojure.string :as str]
            [ncad.cad-api.project-settings :as settings]
            [ncad.cad-drawing.interface :as drawing])
  (:import [java.util Locale]))

(defn- label [value style]
  (cond-> (str/replace (String/format Locale/ROOT "%.3f" (object-array [value])) #"\.?0+$" "")
    (= style :gost) (str/replace "." ",")))

(defn- finite-number? [n] (and (number? n) (Double/isFinite (double n))))

(defn- point? [p]
  (and (vector? p) (= 2 (count p)) (every? finite-number? p)))

(defn- extension [point base u v]
  ;; Leave 0.8 mm at the object and extend 1 mm past the dimension line.
  (let [sign (if (< base v) -1.0 1.0)
        length (max 1.0 (- (abs (- base v)) 0.8))]
    (into (point u (- base (* sign length))) (point u (+ base sign)))))

(defn- tick [point base u size]
  (let [d (/ size (Math/sqrt 8))]
    (into (point (- u d) (- base d)) (point (+ u d) (+ base d)))))

(defn- arrow [point base u size]
  (let [tail (+ u size) half (* size 0.18)]
    (into (point u base) (concat (point tail (- base half)) (point tail (+ base half))))))

(defn measure
  "Lay out a linear dimension in paper mm, Y up. A zero span has no layout."
  [{:keys [scale paper-style] :as view} {:keys [axis from to offset text style] :or {style (:style view)}}]
  (when-not (and (#{:x :y} axis) (point? from) (point? to) (finite-number? offset)
                 (or (nil? text) (string? text)) (settings/positive-length? scale)
                 (#{:gost :asme} style))
    (throw (ex-info "Invalid linear dimension or view." {:status 422 :code :invalid-drawing-annotation})))
  ;; Work along the measured axis, with the second coordinate pointing to its left.
  (let [vertical? (= axis :y)
        local (fn [[x y]] (if vertical? [y (- x)] [x y]))
        [a ay] (local from) [b by] (local to)
        value (abs (- (double b) (double a)))]
    (when (pos? value)
      (let [{:keys [text-height-mm tick-length-mm arrow-length-mm] :as paper} paper-style
            mm #(/ (double %) scale)
            lo (mm (min a b)) hi (mm (max a b))
            base (mm (if vertical? (- offset) offset))
            point (fn [u v] (if vertical? [(- v) u] [u v]))
            line (fn [u v] (into (point u base) (point v base)))
            gost? (= style :gost)
            mark (if gost? tick-length-mm arrow-length-mm)
            text (or text (label value style))
            width (+ 1.2 (drawing/text-width-mm text paper))
            height (+ 0.8 text-height-mm)
            rotated? (and vertical? gost?)
            along (if (and vertical? (not gost?)) height width)
            outside? (< (- hi lo) (+ along (* 2 mark) 1))
            center (if outside? (+ hi 4 (/ width 2)) (/ (+ lo hi) 2))
            [x y :as at] (point center (if gost? (+ base (/ height 2) 0.65) base))
            dx (/ (if rotated? height width) 2)
            dy (/ (if rotated? width height) 2)
            start (- center (/ along 2)) end (+ center (/ along 2))
            lines (cond
                    gost? [(if outside? (line (- lo 1) (+ end 0.65)) (line lo hi))
                           (tick point base hi mark) (tick point base lo mark)]
                    outside? [(line (- lo 1) lo) (line hi start)]
                    :else [(line lo start) (line end hi)])
            tail (if outside? (- mark) mark)]
        {:value value :text text :at-mm at :rotation-deg (if rotated? 90 0)
         :label-box-mm [(- x dx) (- y dy) (+ x dx) (+ y dy)]
         :lines-mm (conj lines (extension point base (mm a) (mm ay)) (extension point base (mm b) (mm by)))
         :arrows-mm (if gost? [] [(arrow point base hi (- tail)) (arrow point base lo tail)])}))))

(defn linear
  "Turn one dimension into ordinary drawing primitives. An explicit ID keeps its export metadata."
  ([view spec] (linear view spec (measure view spec)))
  ([{:keys [scale]} spec layout]
   (let [{:keys [value text at-mm rotation-deg lines-mm arrows-mm]} layout
         model (fn [p] (mapv #(* scale %) p))
         points (fn [coords] (mapv model (partition 2 coords)))
         props (cond-> (select-keys spec [:layer :stroke-width-mm])
                 (:id spec) (assoc :annotation (assoc spec :kind :dimension :value value :text text)))]
     (if-not layout
       [:group {}]
       (into [:group props]
             (concat (map #(vector :polyline {:points (points %)}) lines-mm)
                     (map #(vector :polygon {:points (points %) :filled? true}) arrows-mm)
                     [[:text {:at (model at-mm) :text text :text-anchor :middle
                              :baseline :central :rotation-deg rotation-deg}]]))))))

(defn- overlaps? [[l b r t] [x y u v]]
  (and (< l u) (< x r) (< b v) (< y t)))

(defn- place-dimension [view boxes {:keys [axis from to offset placement] :as spec} layout]
  (let [other (if (= axis :x) 1 0)
        midpoint (/ (+ (from other) (to other)) 2)
        step (* (:scale view) (if (< offset midpoint) -1 1)
                (+ (get-in view [:paper-style :text-height-mm]) 1.5))]
    (loop [candidate spec measured layout lane 0]
      (if (and (not= placement :fixed) (< lane 10)
               (some #(overlaps? (:label-box-mm measured) %) boxes))
        (let [shifted (update candidate :offset + step)]
          (recur shifted (measure view shifted) (inc lane)))
        [candidate measured]))))

(defn dimensions
  "Reserve fixed labels before placing the other dimensions in a chain."
  [view items]
  (let [measured (keep (fn [spec] (when-let [layout (measure view spec)] [spec layout])) items)
        fixed (for [[spec layout] measured :when (= :fixed (:placement spec))]
                (:label-box-mm layout))]
    (loop [pending (seq measured) boxes (vec fixed) nodes [:group {}]]
      (if-let [[spec layout] (first pending)]
        (let [[chosen placed] (place-dimension view boxes spec layout)]
          (recur (next pending)
                 (if (= :fixed (:placement spec)) boxes (conj boxes (:label-box-mm placed)))
                 (conj nodes (linear view chosen placed))))
        nodes))))

(defn leader [{:keys [scale paper-style]}
              {:keys [anchor knee shelf-offset-mm above below side shelf-length-mm] :or {side :right} :as props}]
  (when-not (and (point? anchor) (if knee (point? knee) (point? shelf-offset-mm)) (#{:left :right} side)
                 (string? above) (or (nil? below) (string? below))
                 (or (nil? shelf-length-mm) (settings/positive-length? shelf-length-mm)))
    (throw (ex-info "Invalid leader." {:status 422 :code :invalid-drawing-annotation})))
  (let [gap 0.75
        width (or shelf-length-mm (+ (* 2 gap) (max (drawing/text-width-mm above paper-style)
                                                    (drawing/text-width-mm below paper-style))))
        right? (= :right side)
        sign (if right? 1 -1)
        [x y :as knee] (or knee (mapv + anchor (mapv #(* scale %) shelf-offset-mm)))
        end [(+ x (* sign scale width)) y]
        label (fn [text dy]
                [:text {:at [(+ x (* sign scale gap)) (+ y (* scale dy))]
                        :text-anchor (if right? :start :end) :text text}])
        note (assoc props :kind :leader :side side :shelf-length-mm width)]
    (cond-> [:group {:annotation note}
             [:polyline {:points [anchor knee end]}]
             [:circle {:center anchor :radius-mm 0.6 :filled? true}]
             (label above gap)]
      (seq below) (conj (label below (- (+ (:text-height-mm paper-style) gap)))))))
