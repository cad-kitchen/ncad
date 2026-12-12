(ns ncad.cad-api.ui.project.drawing
  (:require [ncad.cad-api.ui.i18n :refer [t]]
            [ncad.cad-api.ui.components :as ui]))

(defn- scale-picker []
  [:details {:id "view-scale" :name "drawing-tools" :hidden true}
   [:summary.button (t "Drawing scale") " " [:strong {:id "scale-value"} (t "Auto")]]
   [:div.floating-panel.scale-panel
    [:p {:id "scale-description"}]
    [:div.inline-actions {:role "group" :aria-label (t "Drawing scales")}
     [:button {:type "button" :data-scale ""} (t "Auto")]
     [:button {:type "button" :data-scale "25"} "1:25"]
     [:button {:type "button" :data-scale "50"} "1:50"]
     [:button {:type "button" :data-scale "100"} "1:100"]]
    [:div.custom-scale
     [:label
      (t "Custom scale") " "
      [:span "1:"]
      [:input {:id "custom-scale" :type "text" :inputmode "decimal" :placeholder "55" :autocomplete "off"}]]
     [:button {:type "button" :id "apply-scale"} (t "Apply")]]]])

(defn- filters []
  [:details {:id "view-groups" :name "drawing-tools" :hidden true}
   [:summary.button (t "Filters") [:span {:id "view-filter-count"}]]
   [:div.floating-panel.drawing-filter-panel
    [:div.inline-actions
     [:select {:aria-label (t "Filter field") :id "view-filter-field"}]
     [:button {:type "button" :id "view-add-filter"} (t "Add filter")]
     [:button {:type "button" :id "view-copy-filter"} (t "Use 3D filter")]]
    [:div {:id "view-filter-rules"}]]])

(defn- settings []
  [:details {:name "drawing-tools"}
   [:summary.button (t "Settings")]
   [:div.floating-panel
    [:div {:id "view-properties" :hidden true}
     [:label (t "Name") " " [:input {:id "view-name" :maxlength "100"}]]
     [:label (t "Top, mm") " " [:input {:type "number" :step "any" :id "view-top"}]]
     [:label {:id "view-bottom-label"}
      (t "Bottom, mm") " "
      [:input {:type "number" :step "any" :id "view-bottom"}]]
     [:label (t "Depth, mm") " " [:input {:type "number" :step "any" :min "0.01" :id "view-depth"}]]
     [:button {:type "button" :id "flip-section"} (t "Flip direction")]]
    [:label (t "View method") " " [:select {:id "view-method"}]]
    [:label {:id "section-offset-label" :hidden true}
     (t "Offset, mm") " "
     [:input {:type "number" :step "any" :name "offset" :value "0"}]]
    [:label (t "Standard") " " (ui/standard-picker nil)]
    [:label [:input {:id "view-boundary" :type "checkbox"}] " " (t "View boundary")]
    [:fieldset
     [:legend (t "Paper style")]
     [:label (t "Font") " " (ui/font-picker nil)]
     [:label
      (t "Text width factor") " "
      [:input {:name "text-width-factor" :type "number" :step "any" :placeholder "1.0"}]]
     [:label
      (t "Text, mm") " "
      [:input {:name "text-height-mm" :type "number" :step "any" :placeholder "2.5"}]]
     [:label (t "Tick, mm") " " [:input {:name "tick-length-mm" :type "number" :step "any" :placeholder "2"}]]
     [:label
      (t "Arrow, mm") " "
      [:input {:name "arrow-length-mm" :type "number" :step "any" :placeholder "2"}]]]
    [:button {:type "button" :id "use-project-drawing-defaults"} (t "Use project defaults")]]])

(defn- actions []
  [:details {:id "view-actions" :name "drawing-tools"}
   [:summary.button.icon-button {:aria-label (t "Manage views") :title (t "Manage views")} "⋯"]
   [:div.floating-panel.view-actions
    [:button {:type "button" :id "new-top-view"} (t "+ View")]
    [:button {:type "button" :id "new-section"} (t "+ Section")]
    [:button {:type "button" :id "delete-view" :disabled true} (t "Delete view")]]])

(defn panel []
  [:div {:id "drawing-view" :role "tabpanel" :aria-labelledby "drawing-tab" :hidden true}
   [:form.drawing-bar {:id "drawing-form"}
    [:select {:name "view" :aria-label (t "View or section") :disabled true}]
    (scale-picker)
    (filters)
    (settings)
    (actions)
    [:button {:type "button" :id "cancel-region" :hidden true} (t "Cancel")]]
   [:div {:id "view-feedback" :role "status"} [:span] [:button {:type "button" :hidden true} (t "Retry")]]
   [:div.drawing-preview {:id "drawing-preview" :data-ignore true :tabindex "0" :aria-label (t "Drawing")}
    [:svg {:id "drawing-sheet" :aria-hidden "true"}]
    [:canvas {:id "drawing-canvas"}]
    [:svg {:id "drawing-annotations" :aria-hidden "true"}]]
   [:div.view-footer
    [:span.read-only {:id "drawing-status" :role "status"}]
    [:button {:type "button" :id "fit-drawing"} (t "Fit")]]
   [:p.error {:id "drawing-error" :role "alert" :hidden true}]])
