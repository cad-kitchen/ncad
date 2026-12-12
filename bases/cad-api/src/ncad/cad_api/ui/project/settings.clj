(ns ncad.cad-api.ui.project.settings
  (:require [ncad.cad-api.ui.components :as ui]
            [ncad.cad-api.ui.i18n :refer [t]]))

(defn dialog [build]
  [:dialog {:id "project-settings-dialog" :aria-labelledby "project-settings-title"}
   [:header.dialog-header
    [:h2 {:id "project-settings-title"} (t "Project settings")]
    [:button.icon-button.quiet {:type "button" :id "close-project-settings" :aria-label (t "Close settings")} "×"]]
   (ui/current-repository build)
   [:div {:id "project-settings-content"}]
   [:p.error {:id "project-settings-error" :role "alert" :hidden true}]])

(defn- attachment [build repositories]
  (let [selected (or (some #(when (= (:repositoryId %) (:repositoryId build)) %) repositories)
                     (first repositories))]
    [:section.project-setting-section {:aria-labelledby "project-repository-title"}
     [:h3 {:id "project-repository-title"} (t "Repository")]
     [:form.settings-grid {:id "attachment-form"}
      [:label (t "Available repositories")
       [:select {:name "repository" :id "attachment-select" :required true}
        (for [{:keys [name repositoryId git]} repositories]
          [:option {:value repositoryId :selected (= repositoryId (:repositoryId selected))
                    :data-commit (:commit git) :data-branch (:branch git)} name])]]
      [:button.primary {:type "submit" :id "attach-button" :disabled (nil? selected)}
       (t (if build "Reattach" "Attach"))]]
     [:p.read-only {:id "latest-project-repository"}
      (if-let [git (:git selected)] (str (:branch git) " · " (:commit git)) (t "No repositories yet."))]
     [:p.error {:id "attachment-error" :role "alert" :hidden true}]]))

(defn- scene-fields [scene]
  [:fieldset.project-setting-section {:id "project-scene-settings"}
   [:legend (t "3D defaults")]
   [:div.settings-grid
    [:label (t "Model color") [:input {:type "color" :name "model-color" :value (:model-color scene)}]]
    [:label (t "Background") [:input {:type "color" :name "background-color" :value (:background-color scene)}]]
    [:label (t "Opacity, %")
     [:input {:type "number" :name "opacity" :min 0 :max 100 :step "any"
              :value (* 100 (:opacity scene)) :required true}]]]])

(defn- drawing-fields [{:keys [style scale show-boundary paper-style]}]
  [:fieldset.project-setting-section {:id "project-drawing-settings"}
   [:legend (t "Drawing defaults")]
   [:div.settings-grid
    [:label (t "Standard") (ui/standard-picker style)]
    [:label (t "Scale 1:")
     [:input {:type "number" :name "scale" :value scale :min 0 :step "any" :placeholder (t "Auto")}]]
    [:label.settings-checkbox [:input {:type "checkbox" :name "show-boundary" :checked show-boundary}]
     " " (t "Show view boundary")]
    [:label (t "Font") (ui/font-picker (:font-family paper-style))]
    (for [[key label] [[:text-width-factor "Text width factor"] [:text-height-mm "Text height, mm"]
                       [:tick-length-mm "Tick length, mm"] [:arrow-length-mm "Arrow length, mm"]]]
      [:label (t label)
       [:input {:name (name key) :type "number" :min 0 :step "any" :required true
                :value (get paper-style key)}]])]])

(defn forms [build repositories {:keys [version settings]}]
  (list
   (attachment build repositories)
   [:form {:id "project-presentation-form" :data-version version}
    (scene-fields (:scene settings))
    (drawing-fields (:drawing settings))
    [:div.view-footer
     [:span.read-only {:id "project-settings-status" :role "status"}]
     [:button.primary {:type "submit" :id "save-project-settings"} (t "Save defaults")]]]))
