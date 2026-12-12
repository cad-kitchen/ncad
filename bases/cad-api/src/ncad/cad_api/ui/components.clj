(ns ncad.cad-api.ui.components
  (:require [ncad.cad-api.ui.i18n :refer [t]]))

(defn gear [class]
  [:svg {:class class :viewBox "0 0 24 24" :aria-hidden "true"}
   [:path {:d "M10 3h4l.5 2.5 1.6.9 2.4-.8 2 3.5-1.9 1.7v1.9l1.9 1.7-2 3.5-2.4-.8-1.6.9-.5 2.5h-4L9.5 18l-1.6-.9-2.4.8-2-3.5 1.9-1.7v-1.9L3.5 9.1l2-3.5 2.4.8 1.6-.9Z"}]
   [:circle {:cx 12 :cy 12 :r 3}]])

(defn version [repo]
  (str (:name repo) " · " (subs (get-in repo [:git :commit]) 0 10)))

(defn attachment [build]
  [:span.read-only.attachment-summary {:id "attachment-summary" :hidden (nil? build)}
   (when build (version build))])

(defn current-repository [build]
  [:p.read-only {:id "current-project-repository"}
   (if build (t "Connected: {repository}" {:repository (version build)}) (t "No repository connected"))])

(defn font-picker [selected]
  [:select {:name "font-family" :required (some? selected)}
   (when-not selected [:option {:value ""} (t "Project default")])
   (for [font ["Geist Mono" "Arial Narrow" "Liberation Sans Narrow" "PT Sans" "PT Sans Narrow"
               "PT Serif" "IBM Plex Mono"]]
     [:option {:value font :selected (= font selected)} font])])

(defn standard-picker [selected]
  [:select {:name "style" :aria-label (t "Drawing standard")}
   [:option {:value "gost" :selected (= selected "gost")} "GOST"]
   [:option {:value "asme" :selected (= selected "asme")} "ASME"]])

(defn project-tabs []
  [:header.pane-header
   [:div.pane-tabs {:role "tablist" :aria-label (t "Project workspace")}
    (for [[id title] [["model" "3D"] ["tree" "Data"] ["commands" "Journal"]
                      ["drawing" "Views and sections"] ["specifications" "Specifications"] ["statistics" "Statistics"]]]
      [:button {:type "button" :id (str id "-tab") :role "tab" :data-tool id
                :aria-selected (str (= id "model"))
                :aria-controls (str id (if (= id "commands") "-panel" "-view"))}
       (t title)])]
   [:div.pane-actions
    (for [[action label path] [["right" "Split right" "M3 4h18v16H3z M12 4v16"]
                               ["down" "Split below" "M3 4h18v16H3z M3 12h18"]
                               ["close" "Close pane" "m6 6 12 12 M18 6 6 18"]]]
      [:button.icon-button.quiet {:type "button" :data-pane-action action :aria-label (t label)
                                  :title (t label) :hidden (= action "close")}
       [:svg.control-icon {:viewBox "0 0 24 24" :aria-hidden "true"} [:path {:d path}]]])]])
