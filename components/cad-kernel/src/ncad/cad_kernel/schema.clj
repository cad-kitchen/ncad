(ns ncad.cad-kernel.schema
  (:require [malli.core :as m]
            [malli.error :as error]))

(def Finite
  [:fn {:error/message "expected a finite number"}
   #(and (number? %) (Double/isFinite (double %)))])
(def Point2 [:tuple Finite Finite])
(def Point3 (m/schema [:tuple Finite Finite Finite]))
(def PositiveFinite [:and Finite [:> 0]])

(def Segment
  [:multi {:dispatch :kind}
   [:line [:map [:kind [:= :line]] [:to Point3]]]
   [:arc [:map [:kind [:= :arc]] [:via Point3] [:to Point3]]]
   [:bezier [:map [:kind [:= :bezier]]
             [:controls [:vector {:min 1 :max 24} Point3]] [:to Point3]]]])

(def PathSpec
  (m/schema [:map [:start Point3] [:segments [:vector {:min 1} Segment]]
             [:closed? {:optional true} :boolean]]))

(def CircleProfile (m/schema [:map [:kind [:= :circle]] [:radius PositiveFinite]]))
(def CircleBoundary
  (m/schema [:map [:kind [:= :circle]] [:radius PositiveFinite] [:center Point3] [:normal Point3]]))

(def Cylinder
  (m/schema [:map [:center Point3] [:normal Point3] [:radius PositiveFinite] [:height PositiveFinite]]))

(def TransformMatrix
  (let [row [:tuple Finite Finite Finite Finite]]
    (m/schema [:tuple row row row row])))

(def Plane (m/schema [:map [:origin Point3] [:normal Point3] [:x-axis Point3]]))
(def Section (m/schema [:map [:plane Plane]]))
(def Projection
  (let [distance [:and Finite [:>= 0]]]
    (m/schema
     [:map [:plane Plane]
      [:depth [:and [:map [:front distance] [:back distance]]
               [:fn {:error/message "expected a positive total depth"}
                (fn [{:keys [front back]}] (or (pos? front) (pos? back)))]]]
      [:hidden-line? {:optional true} :boolean]])))

(def SourceId [:fn {:error/message "expected a source ID"} boolean])
(def DrawingSource
  [:map {:closed true} [:body-id SourceId] [:instance-id {:optional true} SourceId]
   [:instance-index {:optional true} nat-int?] [:entity-id {:optional true} SourceId]])
(def Targets
  (m/schema [:and [:vector [:map [:source DrawingSource] [:shape :some]]]
             [:fn {:error/message "expected distinct target IDs"}
              #(= (count %) (count (into #{} (map (comp (juxt :body-id :instance-id) :source)) %)))]]))
(def Shapes (m/schema [:vector {:min 1} :some]))
(def Tessellation
  (m/schema [:map
             [:deflection [:and Finite [:> 1e-7]]]
             [:angular-deflection [:and Finite [:> 0] [:< Math/PI]]]]))

(def Curve2
  [:multi {:dispatch :kind}
   [:line [:map [:kind [:= :line]] [:a Point2] [:b Point2]]]
   [:arc [:map [:kind [:= :arc]] [:a Point2] [:via Point2] [:b Point2]]]
   [:circle [:map [:kind [:= :circle]] [:center Point2] [:radius PositiveFinite]]]
   [:bezier [:and [:map [:kind [:= :bezier]] [:poles [:vector {:min 2} Point2]]
                   [:weights {:optional true} [:vector PositiveFinite]]]
             [:fn {:error/message "expected one weight per pole"}
              (fn [{:keys [poles weights]}] (or (nil? weights) (= (count poles) (count weights))))]]]])

(def Drawing (m/schema [:map [:edges [:vector [:map [:source DrawingSource] [:curve Curve2]]]]]))

(defn check! [spec value]
  ;; Compiled schemas cache their validators. Construct diagnostics only on failure.
  (when-not (m/validate spec value)
    (let [problem (first (:errors (m/explain spec value)))]
      (throw (IllegalArgumentException.
              (str "Invalid CAD input at " (pr-str (:in problem)) ": " (error/error-message problem)))))))
