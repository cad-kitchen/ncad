(ns ncad.cad-api.ui.project.viewer
  (:require [ncad.cad-api.ui.i18n :refer [t]]))

(defn- camera []
  [:details {:id "scene-camera" :name "scene-tools" :hidden true}
   [:summary.button (t "Camera")]
   [:div.floating-panel.camera-options
    [:fieldset
     [:legend (t "Projection")]
     [:label [:input {:type "radio" :name "projection" :value "ortho" :checked true}] " " (t "Orthographic")]
     [:label [:input {:type "radio" :name "projection" :value "perspective"}] " " (t "Perspective")]]
    [:fieldset
     [:legend (t "Orbit center")]
     [:label [:input {:type "radio" :name "orbitMode" :value "cursor" :checked true}] " " (t "Under cursor")]
     [:label [:input {:type "radio" :name "orbitMode" :value "screen"}] " " (t "Screen center")]]]])

(defn- navigation []
  [:div.scene-navigation
   [:div.tools
    (camera)
    [:div.tools {:role "group" :aria-label (t "Drawing edit history")}
     [:button.icon-button {:id "undo-view-edit" :type "button" :aria-label (t "Undo view edit") :title (t "Undo view edit (Ctrl/⌘+Z)") :disabled true}
      [:svg.control-icon {:viewBox "0 0 24 24" :aria-hidden "true"}
       [:path {:d "m9 6-5 5 5 5M4 11h10a5 5 0 0 1 5 5v2"}]]]
     [:button.icon-button {:id "redo-view-edit" :type "button" :aria-label (t "Redo view edit") :title (t "Redo view edit (Ctrl/⌘+Shift+Z)") :disabled true}
      [:svg.control-icon {:viewBox "0 0 24 24" :aria-hidden "true"}
       [:path {:d "m15 6 5 5-5 5m5-5H10a5 5 0 0 0-5 5v2"}]]]]
    [:button {:type "button" :data-camera "iso"} (t "Isometric")]
    [:button {:type "button" :id "fit-scene"} (t "Fit")]]
   [:svg {:id "view-cube" :viewBox "0 0 108 108" :role "group" :aria-label (t "Model orientation cube")}]])

(defn- viewport []
  [:div.scene {:id "scene-viewport" :data-ignore true}
   [:canvas {:id "scene-canvas" :tabindex "0" :aria-label (t "3D model")}]
   [:svg {:id "gizmo" :width "80" :height "80" :viewBox "0 0 100 100" :aria-hidden "true"}]
   [:svg {:id "scene-orbit" :aria-hidden "true" :hidden true}
    [:g [:circle {:r "6"}] [:path {:d "M-10 0h6m8 0h6M0-10v6m0 8v6"}]]]
   [:svg {:id "view-region" :aria-label (t "Drawing region")}]
   [:svg {:id "scene-focus-box" :role "group" :aria-label (t "Section box handles") :hidden true}
    [:path.focus-outline {:aria-hidden "true"}]
    [:g {:id "scene-focus-handles"}]]
   (navigation)
   [:p.loading-status {:id "scene-message" :role "status"} (t "Loading scene…")]])

(defn- groups []
  [:details {:id "scene-groups" :name "scene-tools"}
   [:summary.button (t "Groups")]
   [:div.group-panel
    [:label (t "Group by") " " [:select {:id "group-field"} [:option {:value ""} (t "None")]]]
    [:p {:id "group-status" :role "status"}]
    [:div {:id "group-list"}]
    [:button {:type "button" :id "group-reset" :hidden true} (t "Show all")]]])

(defn- bookmarks []
  [:details {:id "scene-bookmarks" :name "scene-tools"}
   [:summary.button (t "Saved views")]
   [:div.group-panel
    [:label (t "View") " " [:select {:id "camera-list" :aria-label (t "Saved 3D view")}]]
    [:div.inline-actions
     [:button {:type "button" :id "camera-restore"} (t "Restore")]
     [:button {:type "button" :id "camera-update"} (t "Update")]
     [:button {:type "button" :id "camera-delete"} (t "Delete")]]
    [:form {:id "camera-create"}
     [:label
      (t "Name") " "
      [:input {:id "camera-name" :required true :maxlength "100" :placeholder (t "New view name")}]]
     [:button.primary {:type "submit"} (t "Save new")]]
    [:p {:id "camera-status" :role "status"}]]])

(defn- timeline []
  [:details {:id "scene-history" :name "scene-tools" :hidden true}
   [:summary.button {:aria-controls "construction-timeline"} [:span {:id "scene-history-revision"}]]
   [:section.group-panel {:id "construction-timeline" :aria-label (t "Model history")}
    [:label.timeline-heading {:for "timeline-range"} (t "Model history")]
    [:input {:type "range" :id "timeline-range" :min "0" :max "0" :value "0"}]
    [:div.timeline-caption
     [:output {:id "timeline-revision" :for "timeline-range"}]
     [:time {:id "timeline-time"}]]]])

(defn- focus-controls []
  [:div {:id "scene-focus-controls" :hidden true}
   [:div.scene-focus-actions
    [:p.read-only {:id "scene-focus-status" :role "status"}]
    [:button {:type "button" :id "scene-focus-retry" :hidden true} (t "Retry")]
    [:button {:type "button" :id "scene-focus-cancel" :hidden true} (t "Cancel")]]
   [:div.scene-focus-tools {:id "scene-focus-tools" :hidden true}
    [:select {:id "scene-focus-list" :aria-label (t "Section boxes")}]
    [:button {:type "button" :id "scene-focus-choose" :aria-label (t "New section box") :title (t "New section box")}
     "+"]
    [:button {:type "button" :id "scene-focus-rename" :aria-label (t "Rename section box") :title (t "Rename section box")}
     [:svg.control-icon {:viewBox "0 0 24 24" :aria-hidden "true"}
      [:path {:d "m14 5 5 5M4 20l5-1 11-11a1.4 1.4 0 0 0 0-2l-2-2a1.4 1.4 0 0 0-2 0L5 15Z"}]]]
    [:button {:type "button" :id "scene-focus-delete" :aria-label (t "Delete section box") :title (t "Delete section box")}
     [:svg.control-icon {:viewBox "0 0 24 24" :aria-hidden "true"}
      [:path {:d "M4 7h16M9 7V4h6v3m3 0-1 13H7L6 7m4 3v7m4-7v7"}]]]]
   [:form.scene-focus-tools {:id "scene-focus-name-form" :hidden true}
    [:input {:id "scene-focus-name" :type "text" :aria-label (t "Section box name") :maxlength "100" :required true}]
    [:button.primary {:type "submit"} (t "Save")]
    [:button {:type "button" :id "scene-focus-cancel-name"} (t "Cancel")]]])

(defn panel []
  [:div {:id "model-view" :role "tabpanel" :aria-labelledby "model-tab"}
   (viewport)
   [:div.view-footer
    [:div.tools
     [:button {:type "button" :id "scene-focus-toggle" :aria-pressed "false" :aria-controls "scene-focus-controls" :disabled true}
      (t "Focus")]
     (groups)
     (bookmarks)
     [:div.scene-opacity {:id "scene-opacity-controls" :hidden true}
      [:label {:for "scene-opacity"} (t "Opacity")]
      [:input {:type "range" :id "scene-opacity" :min "0" :max "100" :value "100" :aria-valuetext "100%"}]
      [:output {:id "scene-opacity-value" :for "scene-opacity"} "100%"]]
     [:button {:type "button" :id "reset-scene-opacity" :hidden true} (t "Reset opacity")]]
    [:div.tools.scene-history
     [:span.read-only {:id "scene-revision"}]
     (timeline)
     [:button {:type "button" :id "timeline-live" :hidden true} (t "Back to live")]]]
   (focus-controls)])
