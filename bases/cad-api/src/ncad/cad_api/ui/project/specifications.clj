(ns ncad.cad-api.ui.project.specifications
  (:require [clojure.data.json :as json]
            [ncad.cad-api.ui.i18n :refer [t]]))

(defn panel []
  [:div {:id "specifications-view" :role "tabpanel" :aria-labelledby "specifications-tab" :hidden true}
   [:div.drawing-bar {:id "specification-picker" :hidden true}
    [:select {:id "specification-select" :aria-label (t "Schedule")}]]
   [:p.read-only {:id "specification-status" :role "status"}]
   [:p.error {:id "specification-error" :role "alert" :hidden true}]
   [:div {:id "specification-tables"}]])

(defn- merged-cells [merges]
  (into {} (for [[r c height width] merges
                 y (range r (+ r height)) x (range c (+ c width))]
             [[y x] (if (and (= y r) (= x c)) {:rowspan height :colspan width} :covered)])))

(defn- cell-style [{:keys [default-style formats]} r c]
  (reduce (fn [acc {[y x h w] :range style :style}]
            (if (and (<= y r) (< r (+ y h)) (<= x c) (< c (+ x w))) (merge acc style) acc))
          default-style formats))

(defn- row [title table spans r values]
  (let [targets (get (:row-targets table) r)
        cells (for [[c value] (map-indexed vector values)
                    :let [span (get spans [r c])]
                    :when (not= :covered span)
                    :let [style (cell-style table r c)]]
                [:td (cond-> (or span {}) (seq style) (assoc :data-cell-style (json/write-str style))) value])]
    (if (and (seq targets) (seq cells))
      [:tr.selectable-row {:data-targets (json/write-str targets)}
       (update (first cells) 2
               (fn [value] [:button.specification-row-button
                            {:type "button" :aria-pressed "false"
                             :aria-label (t "{title}. Row {number}" {:title title :number (inc r)})} value]))
       (rest cells)]
      [:tr cells])))

(defn sheet [{:keys [name table revision buildId]}]
  (let [spans (merged-cells (:merges table))]
    [:section.specification-sheet {:data-build buildId :data-revision revision}
     [:table.specification-grid
      [:caption name]
      [:tbody (map-indexed (partial row name table spans) (:cells table))]]]))
