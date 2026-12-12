(ns ncad.cad-api.ui.projects
  (:require [ncad.cad-api.ui.components :as ui]
            [ncad.cad-api.ui.i18n :refer [t]]))

(defn form []
  [:section {:id "new-project-screen"}
   [:form.stack-form {:id "project-form"}
    [:h2 (t "Create project")]
    [:label (t "Project name") [:input {:name "name" :maxlength "100" :autofocus true :required true}]]
    [:label
     (t "Short description") " "
     [:span.read-only (t "Optional")]
     [:textarea {:name "description" :maxlength "500" :rows "4"}]]
    [:p.error {:id "project-error" :role "alert" :hidden true}]
    [:div.inline-actions
     [:button.primary {:type "submit"} (t "Create")]
     [:a.button {:href "/projects"} (t "Cancel")]]]])

(defn index [items]
  [:section {:id "projects-screen" :aria-label (t "Projects")}
   [:div.pane.project-index
    [:table.project-table
     [:thead [:tr [:th {:scope "col"} (t "Project")]
              [:th.project-description {:scope "col"} (t "Description")]
              [:th {:scope "col"} (t "Repository")]]]
     [:tbody {:id "project-list"}
      (for [{:keys [projectId name description build]} items
            :let [href (str "/projects/" projectId)]]
        [:tr {:data-row-href href}
         [:td [:a {:href href} name] (when description [:span.small-description description])]
         [:td.project-description (or description "—")]
         [:td (if build (ui/version build) "—")]])]]]])
