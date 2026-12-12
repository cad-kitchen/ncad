(ns ncad.cad-api.ui.system
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [ncad.cad-api.ui.i18n :refer [t]]
            [ncad.cad-api.ui.layout :as layout]))

(defn- metric [label value & [url]]
  [:div [:dt (if url [:a {:href url} (t label)] (t label))] [:dd value]])

(defn dashboard-metrics [{:keys [database sampledAt projects repositories attachedProjects systemMemory jvm]}]
  (let [{:keys [uptimeMs heapUsedBytes heapCommittedBytes heapMaxBytes]} jvm
        mib #(if % (str (quot % 1048576) " MiB") "—")
        minutes (quot uptimeMs 60000)]
    [:div {:id "system-metrics"}
     [:section.info-panel.pane [:h2 (t "Workspace")]
      [:dl.metric-grid (metric "Projects" projects "/projects")
       (metric "Repositories" (or repositories "—") "/repositories")
       (metric "Projects with a repository" attachedProjects)]]
     [:section.info-panel.pane [:h2 (t "Server")]
      [:dl.metric-grid (metric "PostgreSQL" (if (= "available" database) (t "Connected") (t "Unavailable")))
       (metric "JVM uptime" (t "{days}d {hours}h {minutes}m"
                                {:days (quot minutes 1440) :hours (mod (quot minutes 60) 24) :minutes (mod minutes 60)}))
       (metric "Sample time (UTC)" [:time {:datetime sampledAt} (subs sampledAt 11 19)])]]
     (when systemMemory
       (let [{:keys [totalBytes freeBytes]} systemMemory]
         [:section.info-panel.pane [:h2 (t "System memory")]
          [:dl.metric-grid (metric "Used" (mib (- totalBytes freeBytes))) (metric "Free" (mib freeBytes))
           (metric "Total memory" (mib totalBytes))]]))
     [:section.info-panel.pane [:h2 (t "JVM heap memory")]
      [:dl.metric-grid (metric "Used" (mib heapUsedBytes)) (metric "Committed" (mib heapCommittedBytes))
       (metric "Limit" (mib heapMaxBytes))]
      (when heapMaxBytes
        [:meter.heap-meter {:aria-label (t "JVM heap memory") :max heapMaxBytes :value heapUsedBytes}])]]))

(defn dashboard [status]
  (layout/page {:screen :dashboard :title (t "Dashboard")
                :content [:div.system-page
                          [:div.reference-bar [:span.read-only (t "Refreshes every 15 seconds")]
                           [:a.button {:id "refresh-status" :href "/dashboard"} (t "Refresh")]]
                          (dashboard-metrics status)
                          [:p.error {:id "status-error" :role "status" :hidden true}
                           (t "Refresh failed. Showing the last sample.")]]}))

(defn- formatted-json [x]
  [:pre.reference-code [:code (with-out-str (json/pprint x :escape-unicode false))]])

(defn- operation [method path {:keys [operationId summary description parameters requestBody responses security]}]
  (let [payload (get-in requestBody [:content "application/json"])
        [code success] (first (dissoc responses "default"))]
    [:details.api-operation {:id operationId}
     [:summary [:span.api-verb (str/upper-case (name method))] [:code path] [:span (t summary)]]
     [:div.operation-info
      [:p (t description)]
      (when security [:p.read-only (t "Writes may require a bearer token.")])
      (when (seq parameters)
        [:dl.api-parameters
         (for [{:keys [in name description schema]} parameters]
           (list [:dt [:code name] " · " (t (if (= in "path") "Path parameter" "Query parameter"))]
                 [:dd (if description (t description) (or (:format schema) (:type schema)))]))])
      (when payload
        (list [:h3 (t "Request body")] (formatted-json (:schema payload))
              (when (contains? payload :example) (list [:h3 (t "Example")] (formatted-json (:example payload))))))
      [:p [:strong (t "Response")] " " [:code code " · " (first (keys (:content success)))]]
      (let [schema (:schema (first (vals (:content success))))]
        (when (:properties schema) (formatted-json schema)))]]))

(defn api [{:keys [tags paths]}]
  (layout/page
   {:screen :api :title "API"
    :content [:div.reference-page
              [:div.reference-bar
               [:input {:type "search" :id "api-search" :aria-label (t "Filter endpoints")
                        :placeholder (t "Filter endpoints")}]
               [:a.button {:href "/api/openapi.json"} "OpenAPI JSON"]]
              (for [{group :name} tags]
                [:section.info-panel.pane.api-group [:h2 (t group)]
                 (for [[path methods] paths, [method info] methods :when (= group (first (:tags info)))]
                   (operation method path info))])
              [:p.empty {:id "no-endpoints" :hidden true} (t "No matching endpoints.")]]}))

(defn help [{:keys [sections language]} {:keys [paths]}]
  (let [titles (into {} (map (juxt :operationId (comp t :summary))) (mapcat vals (vals paths)))]
    (layout/page
     {:screen :help :title (t "Help")
      :content [:div.guide-page
                [:nav.pane.guide-index {:aria-label (t "Contents")}
                 [:h2 (t "Contents")]
                 (for [{:keys [id title]} sections] [:a {:href (str "#" id)} title])
                 [:a {:href (str "/api/help?lang=" language)} (t "Guide as JSON")]]
                [:article.pane.guide-content
                 (for [{:keys [id title text example operations]} sections]
                   [:section {:id id}
                    [:h2 title] [:p text]
                    (when example
                      (list [:code (:method example) " " (:path example)] (formatted-json (:body example))))
                    [:div.guide-links
                     (for [op operations] [:a {:href (str "/api#" op)} (titles op)])]])]]})))
