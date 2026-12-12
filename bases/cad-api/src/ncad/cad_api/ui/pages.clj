(ns ncad.cad-api.ui.pages
  (:require [clojure.string :as str]
            [dev.onionpancakes.chassis.core :as c]
            [ncad.cad-api.ui.components :as ui]
            [ncad.cad-api.ui.i18n :refer [t]]
            [ncad.cad-api.ui.layout :as layout]
            [ncad.cad-api.ui.project.data :as data]
            [ncad.cad-api.ui.project.drawing :as drawing]
            [ncad.cad-api.ui.project.journal :as journal]
            [ncad.cad-api.ui.project.settings :as settings]
            [ncad.cad-api.ui.project.specifications :as specs]
            [ncad.cad-api.ui.project.viewer :as viewer]
            [ncad.cad-api.ui.projects :as projects]
            [ncad.cad-api.ui.repository :as repository]
            [ncad.cad-api.ui.sse :as sse]))

(defn fragment [node]
  {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"} :body (c/html node)})

(defn projects [items]
  (layout/page {:screen :projects :title (t "Projects") :content (projects/index items)}))

(defn new-project []
  (layout/page {:screen :new-project :title (t "New project") :content (projects/form)}))

(defn general-settings []
  (layout/page
   {:screen :settings :title (t "General settings")
    :content [:form.pane {:id "general-settings-form"}
              [:fieldset
               [:legend (t "Data and code editor")]
               [:label.preference (t "Font size, px")
                [:input {:name "fontSize" :type "number" :min 10 :max 32 :step 1 :value 13 :required true}]]
               [:label.preference (t "Wrap long lines")
                [:select {:name "wrap"}
                 [:option {:value "auto"} (t "Only in the journal")]
                 [:option {:value "on"} (t "Always")]
                 [:option {:value "off"} (t "Never")]]]
               [:label.preference (t "Fold Clojure and EDN on open")
                [:select {:name "fold"}
                 [:option {:value "never"} (t "Never")]
                 [:option {:value "large"} (t "From 200 lines")]
                 [:option {:value "always"} (t "Always")]]]]
              [:p.error {:id "general-settings-error" :role "alert" :hidden true}]
              [:div.preferences-actions
               [:span.read-only {:role "status"}]
               [:button.primary {:type "submit" :disabled true} (t "Apply")]]]}))

(defn repositories [items]
  (layout/page {:screen :repositories :title (t "Repositories")
                :content (repository/index items) :dialog (repository/dialog)}))

(defn repository [repo paths selected content]
  (layout/page {:screen :repository :title (:name repo)
                :content (repository/detail repo paths selected content)}))

(defn- build-error [{:keys [build assemblyError]}]
  (let [{:keys [failure meshRevision]} build
        message (if failure
                  (str/join " " (remove nil? [(t "Could not build saved revision {revision}." failure)
                                              (when meshRevision
                                                (t "Last available 3D revision: {revision}." {:revision meshRevision}))
                                              (:message failure)]))
                  assemblyError)]
    [:p.error {:id "build-error" :role "alert" :hidden (str/blank? message)} message]))

(defn- statistics []
  [:div {:id "statistics-view" :role "tabpanel" :aria-labelledby "statistics-tab" :hidden true}
   [:select {:id "dashboard-method" :aria-label (t "Dashboard") :hidden true}]
   [:p.read-only {:id "statistics-status" :role "status"}]
   [:p.error {:id "statistics-error" :role "alert" :hidden true}]
   [:div {:id "statistics-charts"}]])

(defn- workspace [{:keys [projectId] :as project} history]
  [:section {:id "project-screen" :aria-label (t "Project workspace")}
   (build-error project)
   [:div {:id "project-panes"}
    [:section.pane.work-pane
     (ui/project-tabs)
     (viewer/panel) (data/panel) (journal/panel projectId history)
     (drawing/panel) (specs/panel) (statistics)]]
   [:div {:id "project-stream" :hidden true
          :data-signals "{model: {}, position: 0}"
          :data-effect "window.ncadDashboard.update($model, $position)"
          :data-init (str "@get('/ui/projects/" projectId "/stream', "
                          "{filterSignals:{include:/^$/},retry:'always',retryMaxCount:Infinity})")}]])

(defn project [project history]
  (layout/page {:screen :project :title (:name project) :project project
                :content (workspace project history) :dialog (settings/dialog (:build project))}))

(defn update! [stream previous {:keys [project history]}]
  (let [build (:build project)
        old (:project previous)]
    (when (or (nil? old) (not= (get-in old [:build :buildId]) (:buildId build)))
      (sse/elements! stream (ui/attachment build))
      (sse/elements! stream (ui/current-repository build)))
    (when (or (nil? old) (not= (:assemblyError old) (:assemblyError project))
              (not= (get-in old [:build :failure]) (:failure build)))
      (sse/elements! stream (build-error project)))
    ;; Null fields clear previous values under JSON Merge Patch.
    (sse/signals! stream
                  {:position (or (:position (first (:commands history))) 0)
                   :model {:revision (:revision project) :assemblyError (:assemblyError project)
                           :build (when build (merge {:failure nil :meshRevision nil :sceneRevision nil
                                                      :capabilities nil} build))
                           :settings (:settings project)}})))
