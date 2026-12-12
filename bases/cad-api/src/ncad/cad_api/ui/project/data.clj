(ns ncad.cad-api.ui.project.data
  (:require [ncad.cad-api.ui.i18n :refer [t]]))

(defn panel []
  [:div {:id "tree-view" :role "tabpanel" :aria-labelledby "tree-tab" :hidden true}
   [:form {:id "tree-form"}
    [:p.error {:id "tree-error" :role "alert" :hidden true}]
    [:div {:id "tree-source" :data-ignore true}]
    [:div.view-footer
     [:div.tools {:role "group" :aria-label (t "Tree folding")}
      [:button {:type "button" :id "collapse-tree" :disabled true} (t "Collapse sections")]
      [:button {:type "button" :id "expand-tree" :disabled true} (t "Expand all")]]
     [:div.tools.tree-state
      [:span.read-only {:id "tree-revision" :role "status"}]
      [:select {:id "saved-tree-drafts"
                :aria-label (t "Saved drafts")
                :hidden true}]
      [:button {:type "button" :id "load-latest-tree" :hidden true} (t "Load latest revision")]
      [:button {:type "button" :id "restore-tree-draft" :hidden true} (t "Apply saved draft to this revision")]
      [:button.primary {:type "submit" :id "save-tree" :disabled true} (t "Save data")]]]]])
