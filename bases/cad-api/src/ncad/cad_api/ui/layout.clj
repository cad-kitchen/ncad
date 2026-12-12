(ns ncad.cad-api.ui.layout
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [dev.onionpancakes.chassis.core :as c]
            [ncad.cad-api.ui.components :as ui]
            [ncad.cad-api.ui.dialogs :as dialogs]
            [ncad.cad-api.ui.i18n :refer [t]]))

(defn- navigation [screen]
  [:nav.app-rail {:aria-label (t "Sections")}
   (for [[id icon label screens] [["dashboard" "▦" "Dashboard" #{:dashboard}]
                                 ["projects" "▤" "Projects" #{:projects :new-project :project}]
                                 ["repositories" "</>" "Repositories" #{:repositories :repository}]
                                 ["api" "{}" "API" #{:api}]
                                 ["help" "?" "Help" #{:help}]
                                 ["settings" (ui/gear "control-icon") "General settings" #{:settings}]]]
     [:a.button.quiet {:id (str id "-nav") :href (str "/" id) :aria-label (t label)
                       :aria-current (when (screens screen) "page")}
      [:span.rail-icon {:aria-hidden "true"} icon]
      [:span.rail-label {:aria-hidden "true"} (t label)]])])

(defn- header [screen title build]
  [:header.app-bar
   [:a.app-brand {:href "/dashboard"} "nCAD"]
   [:span.crumb-divider {:aria-hidden "true"} "/"]
   (when (#{:new-project :project} screen)
     (list [:a.crumb {:href "/projects"} (t "Projects")]
           [:span.crumb-divider {:aria-hidden "true"} "/"]))
   (when (= :repository screen)
     (list [:a.crumb {:href "/repositories"} (t "Repositories")]
           [:span.crumb-divider {:aria-hidden "true"} "/"]))
   [:h1 {:id "workspace-title"} title]
   [:div.app-actions
    [:span.read-only.loading-status {:id "app-loading" :role "status" :hidden true} (t "Loading…")]
    (case screen
      :projects [:a.button.primary {:id "new-project" :href "/projects/new"} (t "+ New project")]
      :repositories [:button.primary {:type "button" :id "new-repository" :aria-haspopup "dialog"}
                     (t "+ Add repository")]
      :project (list (ui/attachment build)
                     [:button.icon-button {:type "button" :id "open-project-settings"
                                           :aria-label (t "Project settings")
                                           :title (t "Project settings") :aria-haspopup "dialog"}
                      (ui/gear "control-icon")])
      nil)]])

(defn- json-data [id data]
  ;; JSON script elements use raw text. Never allow a literal closing script tag in data.
  [:script {:id id :type "application/json"}
   (c/raw-string (str/replace (json/write-str data :escape-unicode false) "<" "\\u003c"))])

(defn page [{:keys [screen title content dialog project]}]
  (let [nonce (str (random-uuid))
        html [:html {:lang "en"}
              [:head
               [:meta {:charset "utf-8"}]
               [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
               [:meta {:name "theme-color" :content "#f2f2ef"}]
               [:meta {:name "ncad-style-nonce" :content nonce}]
               [:title title " · nCAD"]
               [:link {:rel "stylesheet" :href "/app.css"}]
               [:link {:rel "stylesheet" :href "/workspace.css"}]
               [:script {:type "module" :src "/app.mjs"}]]
              [:body {:data-screen (name screen)}
               [:a.skip-link {:href "#main"} (t "Skip to content")]
               (header screen title (:build project))
               [:div.app-body
                (navigation screen)
                [:main.app-work {:id "main"}
                 [:p.error {:id "startup-error" :role "alert" :hidden true}]
                 content]]
               dialog (dialogs/token-dialog)
               (when project (json-data "initial-project" project))]]]
    {:status 200 :headers {"Content-Type" "text/html; charset=utf-8" "Content-Language" "en"}
     :style-nonce nonce :body (str "<!doctype html>" (c/html html))}))
