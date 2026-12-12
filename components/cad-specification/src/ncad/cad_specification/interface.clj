(ns ncad.cad-specification.interface
  (:require [malli.core :as m])
  (:import [java.util BitSet]))

(defn- dispatch-name [spec-name _snapshot] spec-name)

(defmulti make-specification
  "Build one table from a project snapshot, dispatching on the specification name."
  dispatch-name)

(defn specification-names [builder]
  (vec (sort (keys (methods builder)))))

(def ^:private finite-number [:fn #(and (number? %) (Double/isFinite (double %)))])
(def ^:private cell-range [:tuple nat-int? nat-int? pos-int? pos-int?])
(def ^:private style
  [:map {:closed true}
   [:font-family {:optional true} :string]
   [:font-size-mm {:optional true} [:and finite-number [:fn pos?]]]
   [:bold? {:optional true} :boolean]
   [:align {:optional true} [:enum :left :center :right]]
   [:valign {:optional true} [:enum :top :middle :bottom]]
   [:padding-mm {:optional true} [:and finite-number [:fn #(<= 0 %)]]]
   [:wrap? {:optional true} :boolean]])

(def ^:private table?
  (m/validator
   [:map [:cells [:vector [:vector [:maybe [:or :string finite-number]]]]]
    [:merges {:optional true} [:vector cell-range]]
    [:formats {:optional true} [:vector [:map [:range cell-range] [:style style]]]]
    [:default-style {:optional true} style]
    [:row-targets {:optional true} [:vector [:maybe [:map-of :string [:maybe [:vector nat-int?]]]]]]]))

(defn- check-table! [{:keys [cells merges formats row-targets] :as table}]
  (let [invalid! #(throw (ex-info % {:code :invalid-specification}))]
    (when-not (table? table) (invalid! "Expected a table with a :cells matrix and valid formatting."))
    (let [width (count (first cells)), height (count cells), covered (BitSet.)]
      (when-not (every? #(= width (count %)) cells) (invalid! "All table rows must have the same width."))
      (when (and row-targets (not= height (count row-targets)))
        (invalid! ":row-targets must have one entry per matrix row."))
      (run! (fn [[r c h w]]
              (when (or (> (+ r h) height) (> (+ c w) width))
                (invalid! "Cell range outside the table.")))
            (concat merges (map :range formats)))
      (run! (fn [[r c h w]]
              (dotimes [dy h]
                (dotimes [dx w]
                  (let [y (+ r dy), x (+ c dx), offset (+ (* width y) x)]
                    (when (.get covered offset) (invalid! "Overlapping merged cells."))
                    (when (and (not (and (zero? dy) (zero? dx))) (some? (get-in cells [y x])))
                      (invalid! "Only the top-left cell of a merge may have a value."))
                    (.set covered offset)))))
            merges))
    table))

(defn calculate [builder spec-name snapshot]
  (when-not (get-method builder spec-name)
    (throw (ex-info (str "Unknown specification: " spec-name) {:status 404 :code :unknown-specification})))
  (check-table! (builder spec-name snapshot)))
