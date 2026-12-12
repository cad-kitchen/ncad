(ns ncad.cad-api.ui.project.journal
  (:require [clojure.data.json :as json]
            [ncad.cad-api.ui.i18n :refer [t]]))

(defn- result [{:keys [status outcome]}]
  (let [{:keys [base-revision revision]} (:event outcome)]
    (cond
      (= :rejected status) (or (get-in outcome [:error :message]) (t "Rejected"))
      (nil? revision) (t "Project data is unchanged.")
      (some? base-revision) (t "Revision {before} → {after}" {:before base-revision :after revision})
      :else (t "Revision {revision}" {:revision revision}))))

(defn- preview [value]
  [:pre.command-preview {:tabindex 0} [:code value]])

(defn detail [{:keys [command-id command outcome status] :as record}]
  (let [source (:formSource command)
        group (str "disclosure-" command-id)
        rejected? (= :rejected status)]
    [:div.command-detail {:id (str "detail-" command-id) :data-loaded true}
     [:p {:class (if rejected? "command-result is-rejected" "command-result")} (result record)]
     (when source
       [:details.command-disclosure.command-function {:name group}
        [:summary (t "Function")]
        [:div.command-disclosure-body
         [:div.command-function-tools
          [:button.quiet {:type "button"} (t "Copy original")]
          [:span.read-only {:role "status"}]]
         [:div.command-source-code (preview source)]]])
     [:details.command-disclosure.command-technical {:name group}
      [:summary (t "Technical details")]
      [:div.command-disclosure-body.command-payload
       (for [[label value] [[(if source "Parameters" "Command") (dissoc command :form :formSource)]
                            (if rejected? ["Error" (:error outcome)] ["Event" (:event outcome)])]]
         [:section [:h3 (t label)] (preview (json/write-str value :escape-unicode false :indent true))])]]]))

(defn- row [project-id {:keys [command-id created-at position status]}]
  [:details.command-row
   {:data-position position
    :data-on:toggle (str "el.open && !el.querySelector('[data-loaded]') && @get('/ui/projects/"
                         project-id "/journal/" command-id "', {filterSignals:{include:/^$/}})")}
   [:summary.command-summary
    [:span.command-number "#" position]
    [:span.command-title (t "Edit tree")]
    [:time {:datetime created-at} created-at]
    [:span {:class (str "badge " (name status))} (t (if (= status :applied) "Applied" "Rejected"))]]
   [:div.command-detail.loading-status {:id (str "detail-" command-id)} (t "Loading…")]])

(defn rows [id {:keys [commands nextBefore]}]
  [:div {:data-before nextBefore}
   (for [command commands] (row id command))])

(defn panel [id history]
  [:div.command-journal {:id "commands-panel" :role "tabpanel" :aria-labelledby "commands-tab" :hidden true}
   [:div.history-scroll
    [:div.history-labels {:aria-hidden "true"}
     (for [label ["No." "Command" "Time" "Status"]] [:span (t label)])]
    [:div {:id "command-list"} (rows id history)]
    [:p.empty {:id "journal-empty" :hidden (boolean (seq (:commands history)))}
     (t "No commands have been submitted yet.")]
    [:button {:type "button" :id "older-commands" :hidden (nil? (:nextBefore history))}
     (t "Show older commands")]
    [:p.error {:id "history-error" :role "alert" :hidden true}]]])
