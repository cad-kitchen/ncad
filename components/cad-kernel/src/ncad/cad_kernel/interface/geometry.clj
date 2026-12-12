(ns ncad.cad-kernel.interface.geometry
  "Operations on EDN coordinates, bounding boxes, curves and polylines.")

(defn- add [a b] (mapv + a b))
(defn- sub [a b] (mapv - a b))
(defn- mul [a k] (mapv #(* % k) a))
(defn- dot [a b] (reduce + (map * a b)))
(defn cross [[x y z] [a b c]]
  [(- (* y c) (* z b)) (- (* z a) (* x c)) (- (* x b) (* y a))])

(defn path-points
  "Sample the circular arcs of an XYZ path. Straight segments keep their endpoints."
  [{:keys [start segments]}]
  (reduce (fn [points {:keys [to via]}]
            (if via
              (let [a (peek points)
                    u (sub via a) v (sub to a) n (cross u v) n2 (dot n n)
                    center (add a (mul (add (mul (cross v n) (dot u u))
                                           (mul (cross n u) (dot v v))) (/ 1.0 (* 2 n2))))
                    x (sub a center) y (cross (mul n (/ 1.0 (Math/sqrt n2))) x)
                    ;; The angle between the two successive chords is half the arc sweep.
                    sweep (* 2 (Math/atan2 (Math/sqrt n2) (dot u (sub to via))))
                    samples (max 2 (int (Math/ceil (/ sweep (/ Math/PI 24)))))]
                (into points (concat (for [i (range 1 samples)
                                            :let [t (* sweep (/ (double i) samples))]]
                                        (add center (add (mul x (Math/cos t)) (mul y (Math/sin t)))))
                                      [to])))
              (conj points to)))
          [start] segments))

(defn circle-points [[x y z] radius]
  (mapv (fn [i]
          (let [angle (* 2 Math/PI (/ i 64.0))]
            [(+ x (* radius (Math/cos angle))) (+ y (* radius (Math/sin angle))) z]))
        (range 65)))

(defn- midpoint [a b]
  (mapv #(* 0.5 (+ %1 %2)) a b))

(defn- bezier-points [{:keys [poles weights]} tolerance]
  (let [homogeneous (mapv (fn [[x y] w] [(* x w) (* y w) w]) poles (or weights (repeat 1.0)))
        xy (fn [[x y w]] [(/ x w) (/ y w)])
        split (fn [controls]
                (let [rows (take (count controls) (iterate #(mapv midpoint % (next %)) controls))]
                  [(mapv first rows) (mapv peek (reverse rows))]))
        flat? (fn [points]
                (let [[ax ay] (first points) [bx by] (peek points)
                      dx (- bx ax) dy (- by ay) length2 (+ (* dx dx) (* dy dy))]
                  (every? (fn [[x y]]
                            (let [x (- x ax) y (- y ay)
                                  t (if (pos? length2) (max 0 (min 1 (/ (+ (* x dx) (* y dy)) length2))) 0)]
                              (<= (Math/hypot (- x (* t dx)) (- y (* t dy))) tolerance)))
                          points)))]
    (letfn [(sample [acc controls depth]
              (let [points (mapv xy controls)]
                (if (or (= depth 12) (flat? points))
                  (conj acc (peek points))
                  (let [[left right] (split controls)]
                    (sample (sample acc left (inc depth)) right (inc depth))))))]
      (sample [(first poles)] homogeneous 0))))

(defn curve-points [{:keys [kind a b via center radius] :as curve} tolerance]
  (case kind
    :line [a b]
    :arc (mapv #(subvec % 0 2)
               (path-points {:start (conj a 0) :segments [{:to (conj b 0) :via (conj via 0)}]}))
    :circle (mapv #(subvec % 0 2) (circle-points (conj center 0) radius))
    :bezier (bezier-points curve tolerance)))

(defn placement-matrix
  "Convert a flat instance placement (X, Y, Z, origin) to a row-major 4x4 matrix."
  [placement]
  (conj (mapv (fn [i] (mapv #(nth placement (+ i %)) [0 3 6 9])) [0 1 2]) [0 0 0 1]))

(defn transform-point [matrix [x y z]]
  (mapv (fn [[a b c offset]] (+ (* x a) (* y b) (* z c) offset))
        (take 3 matrix)))

(defn transformed-bounds
  "Axis-aligned bounds of a box after an affine transformation, including rotations and reflections."
  [[minimum maximum] matrix]
  (let [intervals (mapv (fn [[a b c offset]]
                          (let [row [a b c]
                                low (mapv * row minimum)
                                high (mapv * row maximum)]
                            [(reduce + offset (map min low high))
                             (reduce + offset (map max low high))]))
                        (take 3 matrix))]
    [(mapv first intervals) (mapv second intervals)]))

(defn overlaps?
  "Closed boxes overlap even when they only touch. Empty shapes have nil bounds."
  [[lo-a hi-a] [lo-b hi-b]]
  (and (some? lo-a) (some? lo-b)
       (every? true? (map (fn [a b x y] (and (<= a y) (<= x b))) lo-a hi-a lo-b hi-b))))

(defn clip-segment
  "Return the portion of a segment inside an axis-aligned box, or nil."
  [a b lows highs]
  (let [delta (sub b a)]
    ;; Intersections may be exact ratios when the input coordinates are integers.
    (loop [axis 0 lo (Double/valueOf 0.0) hi (Double/valueOf 1.0)]
      (if (= axis (count a))
        [(add a (mul delta lo)) (add a (mul delta hi))]
        (let [v (a axis) d (delta axis)]
          (if (< (abs d) 1e-12)
            (when (<= (lows axis) v (highs axis)) (recur (inc axis) lo hi))
            (let [p (/ (- (lows axis) v) d)
                  q (/ (- (highs axis) v) d)
                  lo (max lo (min p q))
                  hi (min hi (max p q))]
              (when (<= lo hi) (recur (inc axis) lo hi)))))))))

(defn clip-polyline
  "Clip a polyline to a box and discard zero-length segments."
  [points lows highs]
  (into []
        (keep (fn [[a b]]
                (when-let [[p q] (clip-segment a b lows highs)]
                  (let [delta (sub p q)]
                    (when (> (dot delta delta) 1.0e-16) [p q])))))
        (partition 2 1 points)))

(defn clipped-edges
  "Approximate planar edges by source and clip to [0,0]–[width,height].
   Completeness flags say which extents can still be measured after clipping."
  [edges [width height :as size] tolerance]
  (into []
        (keep (fn [[source entries]]
                (let [lines (mapv #(curve-points (:curve %) tolerance) entries)
                      segments (into [] (mapcat #(clip-polyline % [0 0] size)) lines)
                      complete? (fn [axis limit]
                                  (every? #(<= -1.0e-7 (axis %) (+ limit 1.0e-7)) (mapcat identity lines)))]
                  (when (seq segments)
                    {:source source :segments segments
                     :complete-x? (complete? first width) :complete-y? (complete? second height)}))))
        (group-by :source edges)))
