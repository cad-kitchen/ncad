(ns ncad.cad-api.projects
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [ncad.cad-api.error :as error]
            [ncad.project :as model]
            [ncad.project.edit :as edit])
  (:import [java.time Instant]
           [java.util.concurrent.locks ReentrantLock]))

(defn- revision-event [id before after]
  (when (not= (:revision before) (:revision after))
    {:project-id id :base-revision (:revision before) :revision (:revision after)}))

(defn wake! [{:keys [updates]}]
  (deliver (first (reset-vals! updates (promise))) true))

(defn- register! [projects model descriptor journal]
  (let [project (assoc descriptor :model model :journal (atom journal)
                       :updates (atom (promise)) :settings-cache (atom nil)
                       :warming (atom false) :warm-error (atom nil)
                       :assembly (atom nil) :attach-lock (ReentrantLock.))]
    (model/subscribe! model (:id project) (fn [_] (wake! project)))
    (swap! projects assoc (:id project) project)
    project))

(defn find-project [projects id]
  (or (get @projects id) (error/fail! 404 :project-not-found "Project not found.")))

(defn- summary [{:keys [id name description created-at]}]
  (cond-> {:projectId id :name name :createdAt created-at}
    description (assoc :description description)))

(defn list-projects [projects]
  (mapv summary (sort-by (juxt :created-at :id) (vals @projects))))

(defn project-data [{:keys [model id]}]
  (model/snapshot model id))

(defn revision-snapshot [{:keys [model id]} revision]
  (model/snapshot model id revision))

(defn describe [project]
  (assoc (summary project) :revision (:revision (project-data project)) :error ""))

(defn timeline [{:keys [journal] :as project}]
  (let [[last-revision records] (locking journal
                                  [(:revision (project-data project)) (:revisions @journal)])]
    {:steps (mapv (fn [revision]
                    (let [{:keys [position created-at]} (get records revision)]
                      {:revision revision :position position :receivedAt created-at
                       :time created-at :action :edit}))
                  (range 1 (inc last-revision)))}))

(def ^:private page-size 30)

(defn history [{:keys [journal]} before]
  (let [records (:history @journal)
        entries (if before (rsubseq records < before) (rseq records))
        page (mapv val (take page-size entries))]
    {:commands page
     :nextBefore (when (nth entries page-size nil) (:position (peek page)))}))

(defn newer-commands [{:keys [journal]} position]
  (let [entries (subseq (:history @journal) > position)]
    {:commands (vec (reverse (map val (take page-size entries))))}))

(defn command-detail [{:keys [journal]} command-id]
  (let [{:keys [history positions]} @journal]
    (or (some->> (positions command-id) (get history))
        (error/fail! 404 :command-not-found "Command not found."))))

(defn history-summary [page]
  (update page :commands #(mapv (fn [record] (select-keys record [:command-id :position :created-at :status])) %)))

(defn snapshot [{:keys [journal] :as project}]
  (locking journal
    {:project (describe project) :history (history project nil)}))

(def ^:private empty-journal {:history (sorted-map) :positions {} :revisions {}})

(defn- record-command [journal {:keys [command-id position] :as record} event]
  (let [record (assoc record :status :applied :outcome {:status :applied :event event})]
    (cond-> (-> journal
                (assoc-in [:positions command-id] position)
                (assoc-in [:history position] record))
      event (assoc-in [:revisions (:revision event)] record))))

(defn- original-event [{:keys [revisions]} revision transaction-id]
  (let [record (get revisions revision)]
    (when (= transaction-id (get-in record [:command :transaction-id]))
      (get-in record [:outcome :event]))))

(defn- prepare-command [{:keys [id journal]} options form before after]
  (let [record {:command-id (str (random-uuid)) :project-id id
                :position (inc (or (ffirst (rseq (:history @journal))) 0))
                :created-at (str (Instant/now)) :command options}
        event (revision-event id before after)]
    {:metadata {:command record :encoded? (not (string? form))}
     :journal (record-command @journal (assoc-in record [:command :form] form) event)
     :event event}))

(defn- execute! [{:keys [id journal model] :as project} options form]
  (locking journal
    (try
      (let [source (if (string? form) form (edit/form-source form))
            {:keys [revision duplicate? snapshot prepared]}
            (model/transact! model id source (assoc options :prepare (partial prepare-command project options form)))
            {next-journal :journal event :event} prepared]
        (when next-journal
          (reset! journal next-journal)
          (wake! project))
        {:revision revision :duplicate? duplicate?
         :event (if duplicate? (original-event @journal revision (:transaction-id options)) event)
         :document (:document snapshot)})
      (catch Exception error (error/command-error! error))
      (catch AssertionError error (error/fail! 500 :command-failed (ex-message error)))
      (catch StackOverflowError _ (error/fail! 422 :invalid-edit "The command is nested too deeply.")))))

(defn submit-edit! [project options form]
  (select-keys (execute! project (select-keys options [:base-revision :transaction-id]) form)
               [:revision :event :duplicate?]))

(defn try-project!
  "Return the committed document, or nil if another edit won the race."
  [project base-revision form]
  (try
    (:document (execute! project {:base-revision base-revision} form))
    (catch clojure.lang.ExceptionInfo e
      (when-not (= :revision-conflict (:code (ex-data e))) (throw e)))))

(defn create! [{:keys [projects model]} {:keys [name description]}]
  (let [name (when (string? name) (str/trim name))]
    (when-not (and (string? name) (<= 1 (count name) 100))
      (error/fail! 422 :invalid-name "Enter a project name between 1 and 100 characters."))
    (when-not (or (nil? description) (and (string? description) (<= (count description) 500)))
      (error/fail! 422 :invalid-description "Enter a project description of up to 500 characters."))
    (locking projects
      (when-not @projects (error/fail! 503 :service-stopping "nCAD is stopping."))
      (let [id (str (random-uuid))
            descriptor {:id id :name name :description (some-> description str/trim not-empty)
                        :created-at (str (Instant/now))}]
        (model/create-project! model id {} descriptor)
        (register! projects model descriptor empty-journal)))))

(defn replay [projects]
  {:init (fn [_ _] empty-journal)
   :step (fn [journal {:keys [before after source metadata]}]
           (if-let [record (:command metadata)]
             (record-command journal
                             (assoc-in record [:command :form] (if (:encoded? metadata) (edn/read-string source) source))
                             (revision-event (:project-id record) before after))
             journal))
   :restore! (partial register! projects)})
