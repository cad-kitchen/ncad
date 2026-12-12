(ns ncad.cad-model.wal
  (:require [clojure.edn :as edn]
            [com.stuartsierra.component :as component]
            [honey.sql :as sql]
            [ncad.cad-model.command :as command]
            [ncad.project.document :as document]
            [ncad.diff :as diff]
            [ncad.postgres :as pg]
            [ncad.postgres.session :as session]
            [next.jdbc :as jdbc]
            [next.jdbc.plan :as plan])
  (:import [java.io PushbackReader StringReader]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
           [java.sql Connection SQLException]))

(defprotocol Wal
  (create-project! [wal id initial] [wal id initial metadata])
  (append! [wal entry])
  (transaction [wal id transaction-id])
  (recover [wal])
  (snapshot-at [wal id revision]))

(defn signature [source base-revision]
  ;; Only the digest and the committed revision need to stay resident for retries.
  (let [bytes (.getBytes (str base-revision "\n" source) StandardCharsets/UTF_8)]
    (.formatHex (java.util.HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") bytes))))

(defn- index-transaction! [wal id transaction-id revision digest]
  (when transaction-id
    (swap! (get-in wal [:handle :transactions]) assoc [id transaction-id]
           {:signature digest :revision revision})))

(defn- read-record [text]
  (with-open [reader (PushbackReader. (StringReader. text))]
    (let [eof (Object.)
          options {:eof eof}
          entry (edn/read options reader)]
      (when-not (and (map? entry) (identical? eof (edn/read options reader)))
        (throw (ex-info "Expected one project WAL record." {})))
      entry)))

(def ^:private wal-table :ncad_project_wal)

(defn- lock-workspace! [connection workspace]
  (let [lock-key [:hashtextextended [:concat "ncad.project-wal:" [:current_schema] ":" workspace] 0]
        query {:select [[[:pg_try_advisory_lock lock-key] :locked]]}]
    (when-not (plan/select-one! connection :locked (sql/format query))
      (throw (ex-info "The project WAL is already open." {:workspace workspace :reason :wal-lock-busy})))))

(defn- insert-record! [connection workspace text]
  (plan/select-one! connection :id
                    (sql/format {:insert-into wal-table
                                 :columns [:workspace :record_edn]
                                 :values [[workspace text]]
                                 :returning [:id]})))

(defn- latest [connection workspace]
  (or (plan/select-one! connection :id
                        (sql/format {:select [:id] :from [wal-table]
                                     :where [:= :workspace workspace]
                                     :order-by [[:id :desc]] :limit 1}))
      0))

(defn- initialize-writer! [connection workspace]
  (lock-workspace! connection workspace)
  (jdbc/execute! connection ["SET synchronous_commit = on"]))

(defn- connection! [{:keys [session tail workspace closed]} expected-pending-id]
  (when @closed (throw (ex-info "The project WAL is closed." {:reason :wal-unavailable})))
  (session/connection! session
    (fn [c]
      (initialize-writer! c workspace)
      (let [tip (latest c workspace)]
        (when-not (or (= tip @tail) (= tip expected-pending-id))
          (throw (ex-info "Another writer advanced the project WAL. Restore the workspace before writing."
                          {:reason :wal-diverged})))))))

(defn- select! [{:keys [session] :as db} row query]
  (let [statement (sql/format query)]
    (session/call! session {:retry? true}
      #(plan/select! (connection! db nil) row statement))))

(defn- read-records [{:keys [workspace] :as db}]
  (select! db
           (fn [{:keys [id record_edn]}]
             (with-meta (read-record record_edn) {:wal-id id}))
           {:select [:id :record_edn] :from [wal-table]
            :where [:= :workspace workspace] :order-by [:id]}))

(defn- read-selected [{:keys [workspace] :as db} ids]
  (select! db :record_edn
           {:select [:record_edn] :from [wal-table]
            :where [:and [:= :workspace workspace]
                    [:= :id [:any [:lift (long-array ids)]]]]
            :order-by [:id]}))

(defn- resolve-commit! [{:keys [session workspace closed] :as db} row-id]
  ;; INSERT already returned its unique ID. Once we hold the workspace advisory lock
  ;; again, the previous session has ended and its COMMIT has a definitive outcome.
  (loop []
    (when @closed (throw (ex-info "The project WAL is closing." {:reason :wal-unavailable})))
    (let [result (try
                   (= row-id (latest (connection! db row-id) workspace))
                   (catch SQLException _ (session/disconnect! session) ::unavailable)
                   (catch clojure.lang.ExceptionInfo e
                     (if (= :wal-lock-busy (:reason (ex-data e))) ::unavailable (throw e))))]
      (if (= ::unavailable result)
        (do (Thread/sleep 250) (recur))
        result))))

(defn- write-record! [{:keys [session workspace tail] :as db} text]
  (session/call! session {:retry? true}
    (fn []
      (let [^Connection c (connection! db nil)]
        (try
          (.setAutoCommit c false)
          (let [row-id (insert-record! c workspace text)]
            (try
              (.commit c)
              (try (.setAutoCommit c true) (catch SQLException _ (session/disconnect! session)))
              (catch SQLException e
                (session/disconnect! session)
                (when-not (resolve-commit! db row-id) (throw e))))
            (reset! tail row-id)
            row-id)
          (catch Throwable e
            ;; Discard the transaction before another operation can use this session.
            (session/disconnect! session)
            (throw e)))))))

(defn- index-record [index {:keys [type project entry]} row-id]
  (case type
    :create-project (assoc index (:id project) [row-id])
    :edit (if (:unchanged? entry) index (update index (:project-id entry) conj row-id))))

(defn- index! [{:keys [row-ids]} records]
  (vreset! row-ids (reduce #(index-record %1 %2 (:wal-id (meta %2))) {} records)))

(defn- project-index [{:keys [row-ids] :as handle}]
  ;; The model normally builds the index in recover. A standalone WAL may be
  ;; opened for appending or reading a historical snapshot first.
  (or @row-ids (index! handle (read-records handle))))

(defn- record-text [record]
  (let [round-trips? (fn [text]
                       (try (diff/same? record (read-record text)) (catch Exception _ false)))
        compact (binding [*print-length* nil *print-level* nil *print-meta* true
                          *print-readably* true *print-dup* false *print-namespace-maps* false]
                  (pr-str record))]
    (if (round-trips? compact)
      compact
      ;; pr-str abbreviates :tag metadata, which can change its EDN meaning.
      (let [explicit (document/edn-source record)]
        (if (round-trips? explicit)
          explicit
          (throw (ex-info "Project edits and metadata must be EDN values." {:reason :invalid-edn})))))))

(defn- append-record! [{:keys [session row-ids] :as handle} record]
  (let [line (record-text record)]
    (locking session
      (try
        (let [row-id (write-record! handle line)]
          (vswap! row-ids index-record record row-id))
        (catch Exception error
          (throw (ex-info "Could not write the project WAL." {:reason :wal-unavailable} error)))))))

(defn- create-with-metadata! [{{:keys [session] :as journal} :handle} id initial metadata]
  (when-not (string? id)
    (throw (ex-info "Expected a string project ID." {:reason :invalid-project})))
  (document/check-document! initial)
  (locking session
    (when (contains? (project-index journal) id)
      (throw (ex-info "Project already exists." {:reason :project-exists :project-id id})))
    (append-record! journal {:type :create-project :project (assoc metadata :id id)
                             :initial-document initial})))

(defn- append-command! [{{:keys [session] :as handle} :handle :as wal}
                        {:keys [project-id revision source metadata
                                transaction-id signature unchanged?] :as entry}]
  (locking session
    (let [ids (get (project-index handle) project-id)
          base (dec (count ids))]
      (when-not ids
        (throw (ex-info "Project not found." {:reason :project-not-found :project-id project-id})))
      (when-not (= revision (if unchanged? base (inc base)))
        (throw (ex-info "The project revision has changed." {:reason :revision-conflict})))
      (when-not (string? source)
        (throw (ex-info "Expected Clojure command source." {:reason :invalid-command})))
      (append-record! handle (cond-> {:type :edit :entry (dissoc entry :metadata)}
                               metadata (assoc :metadata metadata)))
      (index-transaction! wal project-id transaction-id revision signature))))

(defn- replay-entry [id snapshot {:keys [project-id revision source unchanged?]}]
  (when-not (and (= id project-id) (string? source))
    (throw (ex-info "Invalid project WAL edit." {:project-id id :revision revision})))
  ;; A new admission limit must not invalidate previously committed revisions.
  (let [updated (command/try-update snapshot source document/check-structure!)
        after (or updated snapshot)]
    (when-not (and (= revision (:revision after)) (= (nil? updated) (boolean unchanged?)))
      (throw (ex-info "Invalid project WAL revision." {:project-id id :revision revision})))
    after))

(defn- initial-snapshot [document]
  {:revision 0 :document (document/check-document! document)})

(defn- recover-records [wal records {:keys [init step]}]
  (reduce
      (fn [projects {:keys [type project initial-document entry metadata]}]
        (case type
          :create-project
          (let [id (:id project)]
            (when (or (not (string? id)) (contains? projects id))
              (throw (ex-info "Invalid project WAL creation entry." {:project-id id})))
            (let [initial (initial-snapshot initial-document)]
              (assoc projects id {:metadata project :snapshot initial :replay (init project initial)})))
          :edit
          (let [id (:project-id entry)]
            (when-not (contains? projects id)
              (throw (ex-info "Project WAL edit before project creation." {:project-id id})))
            (let [current (get projects id)
                  after (replay-entry id (:snapshot current) entry)]
              (index-transaction! wal id (:transaction-id entry) (:revision entry) (:signature entry))
              (assoc projects id (-> current
                                     (assoc :snapshot after)
                                     (update :replay step {:before (:snapshot current) :after after :source (:source entry)
                                                           :metadata metadata})))))
          (throw (ex-info "Unknown project WAL record." {:type type}))))
      {} records))

(def ^:private history-limit 4)

(defn- closest-snapshot [history id revision]
  (reduce (fn [best [project candidate]]
            (if (and (= id project) (<= (:revision candidate) revision)
                     (> (:revision candidate) (get best :revision -1)))
              candidate
              best))
          nil history))

(defn- replay-row [id snapshot text]
  (let [{:keys [type initial-document entry]} (read-record text)]
    (case type
      :create-project (initial-snapshot initial-document)
      :edit (replay-entry id snapshot entry))))

(defn- read-snapshot [{:keys [session history] :as handle} id revision]
  (let [checkpoint (closest-snapshot @history id revision)
        offset (inc (get checkpoint :revision -1))
        texts (when (< (get checkpoint :revision -1) revision)
                (locking session
                  (let [ids (get (project-index handle) id)]
                    (when (< revision (count ids))
                      (read-selected handle (subvec ids offset (inc revision)))))))
        snapshot (reduce (partial replay-row id) checkpoint texts)]
    (when (= revision (:revision snapshot))
      (swap! history (fn [snapshots]
                       (->> (conj (filterv (fn [[project frame]]
                                            (not (and (= project id) (= revision (:revision frame)))))
                                          snapshots)
                                  [id snapshot])
                            (take-last history-limit)
                            vec)))
      snapshot)))

(defn recover-with [{{:keys [session] :as handle} :handle :as wal} replay]
  (locking session
    (let [records (read-records handle)
          projects (recover-records wal records replay)]
      (index! handle records)
      projects)))

(defn stop-writes! [wal]
  (when-let [closed (get-in wal [:handle :closed])]
    (reset! closed true)))

(defrecord PostgresWal [config handle]
  component/Lifecycle
  (start [this]
    (if handle
      this
      (let [datasource (or (:migrated-datasource config) (doto (pg/datasource config) pg/migrate!))
            workspace (get config :workspace "default")
            session (session/session datasource)]
        (try
          (let [writer (session/connection! session #(initialize-writer! % workspace))]
            (assoc this :handle {:session session :workspace workspace :closed (atom false)
                                 :tail (atom (latest writer workspace))
                                 :row-ids (volatile! nil) :transactions (atom {}) :history (atom [])}))
          (catch Throwable e (session/disconnect! session) (throw e))))))
  (stop [this]
    (when handle
      (stop-writes! this)
      (try (session/close! (:session handle)) (catch SQLException _)))
    (assoc this :handle nil))

  Wal
  (create-project! [this id initial]
    (create-project! this id initial nil))
  (create-project! [this id initial metadata]
    (create-with-metadata! this id initial metadata)
    nil)
  (append! [this entry]
    (append-command! this entry)
    nil)
  (transaction [_ id transaction-id]
    (get @(:transactions handle) [id transaction-id]))
  (recover [this]
    (update-vals (recover-with this {:init (constantly nil) :step (constantly nil)}) :snapshot))
  (snapshot-at [_ id revision]
    (when (nat-int? revision) (read-snapshot handle id revision))))

(defn postgres-wal [config] (->PostgresWal config nil))
