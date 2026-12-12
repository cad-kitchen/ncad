(ns ncad.cad-api.web-drawing
  (:require [clojure.string :as str]
            [ncad.cad-api.project-settings :as settings]
            [ncad.cad-api.web-annotations :as annotations]
            [ncad.cad-drawing.interface :as drawing]
            [ncad.cad-geometry.interface :as scene]
            [ncad.cad-kernel.interface.geometry :as geom]))

(defn- point? [p]
  (and (vector? p) (= 2 (count p))
       (every? #(and (number? %) (Double/isFinite (double %))) p)))

(defn- line-segments [[ax ay :as a] [bx by :as b] start-length end-length]
  (let [span (Math/hypot (- bx ax) (- by ay))
        dx (/ (- bx ax) span) dy (/ (- by ay) span)
        wings (fn [[x y] sign arrow-length]
                (let [cx (+ x (* sign dx arrow-length))
                      cy (+ y (* sign dy arrow-length))
                      half-width (* 0.18 arrow-length)]
                  [[x y (+ cx (* dy half-width)) (- cy (* dx half-width))]
                   [x y (- cx (* dy half-width)) (+ cy (* dx half-width))]]))]
    (cond-> [[ax ay bx by]]
      start-length (into (wings a 1 start-length))
      end-length (into (wings b -1 end-length)))))

(defn- line-path-data [{:keys [scale paper-style]} {:keys [from to start end] :as props}]
  (let [length (fn [mark]
                 (when (some? mark)
                   (let [size (get mark :size-mm (:arrow-length-mm paper-style))]
                     (when-not (and (= :open-arrow (:kind mark)) (settings/positive-length? size))
                       (throw (ex-info "Expected an open arrow with a positive paper size."
                                       {:status 422 :code :invalid-drawing})))
                     (* scale size))))]
    (when-not (and (point? from) (point? to) (not (every? zero? (map - from to))))
      (throw (ex-info "A line needs two distinct points." {:status 422 :code :invalid-drawing})))
    (assoc props :kind :line
           :segments (mapv (fn [[x y u v]] [[x y] [u v]])
                           (line-segments from to (length start) (length end))))))

(defn- graphic [tag {:keys [points center radius-mm filled? text at text-anchor stroke-width-mm
                            rotation-deg baseline] :as props}]
  (when-not (and (or (nil? stroke-width-mm) (settings/positive-length? stroke-width-mm))
                 (or (nil? filled?) (and (#{:circle :polygon} tag) (boolean? filled?)))
                 (case tag
                   (:polyline :polygon) (and (vector? points) (<= (if (= tag :polygon) 3 2) (count points))
                                              (every? point? points))
                   :circle (and (point? center) (settings/positive-length? radius-mm))
                   :text (and (point? at) (string? text)
                              (or (nil? text-anchor) (#{:start :middle :end} text-anchor))
                              (or (nil? baseline) (#{:central :alphabetic} baseline))
                              (or (nil? rotation-deg) (and (number? rotation-deg) (Double/isFinite (double rotation-deg)))))))
    (throw (ex-info (str "Invalid " tag " drawing primitive.") {:status 422 :code :invalid-drawing})))
  (assoc props :kind tag))

(defmulti render-node
  "Interpret a drawing tag for this viewer only."
  (fn [_view _result [tag]] tag))

(defmethod render-node :default [_ _ [tag]]
  (throw (ex-info (str "The web viewer does not support drawing tag " tag ".")
                  {:status 422 :code :unsupported-drawing-node :tag tag})))

(defmethod render-node :group [view result [_ {:keys [annotation] :as props} & children]]
  (when-not (or (nil? annotation) (map? annotation))
    (throw (ex-info "Expected an annotation map." {:status 422 :code :invalid-drawing-annotation})))
  (let [attrs (select-keys props [:layer :stroke-width-mm :pick-priority :source :id :annotation-id])
        inherited (cond-> attrs annotation (assoc :annotation-id (:id annotation)))]
    (reduce (fn [acc child]
              (render-node view acc (update child 1 #(merge inherited %))))
            (cond-> result annotation (update :annotations conj (merge (select-keys attrs [:layer]) annotation)))
            children)))

(defmethod render-node :drawing [view result node]
  (render-node view result (assoc node 0 :group)))

(defn- leaf-props [[tag props & children]]
  (when (seq children)
    (throw (ex-info (str "The web viewer cannot draw " (ffirst children) " inside " tag ".")
                    {:status 422 :code :unsupported-drawing-node})))
  props)

(defmethod render-node :dimension/chain [view result [_ props & children]]
  (when-not (every? #(= :dimension/linear (first %)) children)
    (throw (ex-info "A dimension chain needs linear dimensions." {:status 422 :code :invalid-drawing-annotation})))
  (render-node view result (annotations/dimensions view (map #(merge props (leaf-props %)) children))))

(defmethod render-node :dimension/linear [view result node]
  (render-node view result (annotations/linear view (leaf-props node))))

(defmethod render-node :leader [view result node]
  (render-node view result (annotations/leader view (leaf-props node))))

(defmethod render-node :line [view result node]
  (update result :paths conj (line-path-data view (leaf-props node))))

(doseq [tag [:polyline :polygon :circle :text]]
  (defmethod render-node tag [_ result node]
    (update result :graphics conj (graphic tag (leaf-props node)))))

(doseq [tag [:section :projection]]
  (defmethod render-node tag [{:keys [width-mm height-mm scale]} result node]
    (let [{:keys [edges] :as props} (leaf-props node)
          attrs (dissoc props :edges)]
      (when-not (vector? edges)
        (throw (ex-info "Expected OCC edges." {:status 422 :code :invalid-drawing})))
      (update result :paths into
              (map (fn [{:keys [source segments]}]
                     (merge attrs {:segments segments :cut? (= :section tag) :id (:body-id source)}
                            (dissoc source :body-id))))
              (geom/clipped-edges edges [width-mm height-mm] (* scale 0.04))))))

(defn- stroke-width [{:keys [stroke-width-mm cut?]}]
  (if (settings/positive-length? stroke-width-mm) stroke-width-mm (if cut? 0.35 0.18)))

(defn- layout-graphic [screen style {:keys [kind text text-anchor rotation-deg] :as g}]
  (case kind
    (:polyline :polygon) (update g :points #(mapv screen %))
    :circle (update g :center screen)
    :text (assoc g :at (screen (:at g)) :text-anchor (or text-anchor :start)
                 :rotation-deg (- (or rotation-deg 0))
                 :natural-width-mm (drawing/text-width-mm text (assoc style :text-width-factor 1.0)))))

(defn- graphic-points [style {:keys [kind points center radius-mm at text-anchor natural-width-mm
                                    rotation-deg baseline]}]
  (case kind
    (:polyline :polygon) points
    :circle (let [[x y] center]
              [[(- x radius-mm) (- y radius-mm)] [(+ x radius-mm) (+ y radius-mm)]])
    :text (let [[x y] at
                width (* natural-width-mm (:text-width-factor style))
                height (:text-height-mm style)
                left (case text-anchor :start 0 :middle (/ width -2) :end (- width))
                top (if (= :central baseline) (/ height -2) (- height))
                angle (Math/toRadians rotation-deg)
                c (Math/cos angle) s (Math/sin angle)]
            (for [u [left (+ left width)] v [top (+ top height)]]
              [(+ x (* u c) (- (* v s))) (+ y (* u s) (* v c))]))))

(defn- drawing-coordinates [points]
  (into [] (mapcat (fn [[x y]] [x (- y)])) points))

(defn- webgl-drawing [bounds w h scale paper paths graphics annotations]
  (let [[positions descriptors]
        (reduce (fn [[coords descriptors] {:keys [segments marker-radius] :as path}]
                  (let [start (quot (count coords) 4)
                        descriptor (if (= :line (:kind path))
                                     (dissoc path :from :to :start :end)
                                     (assoc path :mesh-id (scene/wire-id (or (:body-id path) (:id path)))))
                        packed (drawing-coordinates (map paper (mapcat identity segments)))]
                    [(into coords packed)
                     (conj descriptors (cond-> (assoc (dissoc descriptor :segments :marker-radius :complete-x? :complete-y?)
                                                      :stroke-width-mm (stroke-width path)
                                                      :start start :count (count segments))
                                         marker-radius (assoc :marker-diameter (/ (* 2 marker-radius) scale))))]))
                [[] []] paths)]
    {:bounds bounds :sheet [0 (- h) w h]
     :positions positions :paths descriptors
     :graphics graphics :annotations annotations}))

(defn- pack [{:keys [width-mm height-mm paper-style scale]} {:keys [paths graphics annotations]}]
  (let [paper (fn [p] (mapv #(/ % scale) p))
        screen (fn [[x y]] [(/ x scale) (- (/ y scale))])
        w (/ width-mm scale) h (/ height-mm scale)
        graphics (mapv (partial layout-graphic screen paper-style) graphics)
        line-points (for [path paths :when (= :line (:kind path)) segment (:segments path) point segment]
                      (screen point))
        [left top right bottom] (reduce (fn [[l t r b] [x y]]
                                         [(min l x) (min t y) (max r x) (max b y)])
                                       [0 (- h) w 0] (concat line-points (mapcat (partial graphic-points paper-style) graphics)))
        bounds [(- left 4) (- top 4) (+ 8 (- right left)) (+ 8 (- bottom top))]
        paths (sort-by (juxt (comp boolean :cut?) (comp boolean :marker-radius) stroke-width) paths)]
    (webgl-drawing bounds w h scale paper paths graphics annotations)))

(defn- webgl [{:keys [scale width-mm height-mm paper-style] :as view} node]
  (let [result (render-node view {:paths [] :graphics [] :annotations []} node)
        ids (map :id (:annotations result))]
    (when-not (and (every? #(and (string? %) (not (str/blank? %))) ids)
                   (= (count ids) (count (set ids))))
      (throw (ex-info "Each annotation group needs a unique nonblank string ID."
                      {:status 422 :code :invalid-drawing-annotation})))
    {:drawing (assoc (pack view result) :scale scale :paper-style paper-style
                     :paper-size-mm [(/ width-mm scale) (/ height-mm scale)])
     :annotation-count (count ids) :path-count (count (:paths result))}))

(defn draw
  [runtime {:keys [view format]}]
  (let [revision (or (:expected-revision runtime)
                     (when-let [scene (:scene runtime)] (scene/with-scene scene (comp :revision :snapshot))))
        node (drawing/draw (assoc runtime :expected-revision revision) view)
        result (case format
                 :data {:drawing node :view (assoc view :units :mm)}
                 :webgl (webgl view node))]
    (assoc result :revision revision
                  :method (:method view) :paper-style (:paper-style view)
                  :font-metrics-family (drawing/metrics-family (get-in view [:paper-style :font-family])))))
