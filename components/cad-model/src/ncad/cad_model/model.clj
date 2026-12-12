(ns ncad.cad-model.model
  (:require [com.stuartsierra.component :as component]
            [ncad.cad-model.command :as command]
            [ncad.project :as project]
            [ncad.project.document :as document]
            [ncad.cad-model.wal :as wal]))

(defn- with-locked-snapshot [{:keys [projects project-locks]} id f]
  ;; Each project has one stable lock, including across revisions.
  (if-let [lock (and project-locks (get @project-locks id))]
    (locking lock
      (when-not (identical? lock (get @project-locks id))
        (throw (ex-info "Project is closed." {:reason :project-not-found :project-id id})))
      (f (get @projects id) lock))
    (throw (ex-info "Project not found." {:reason :project-not-found :project-id id}))))

(defn- project-watch [id callback]
  (fn [key projects previous current]
    (let [before (get previous id)
          after (get current id)]
      (when (and before (not (identical? before after)))
        (if (nil? after)
          (remove-watch projects key)
          (try
            (callback {:before before :after after})
            (catch Throwable error
              (when (or (instance? ThreadDeath error)
                        (and (instance? VirtualMachineError error) (not (instance? StackOverflowError error))))
                (throw error))
              (binding [*out* *err*] (println "Cannot notify project subscriber" (ex-message error))))))))))

(defn- commit! [{:keys [journal projects]} id source before
                {:keys [base-revision transaction-id prepare]} signature]
  (when (and (some? base-revision) (not= base-revision (:revision before)))
    (throw (ex-info "The project revision has changed." {:reason :revision-conflict})))
  (let [after (or (command/try-update before source) before)
        changed? (not (identical? before after))
        {:keys [metadata] :as prepared} (when prepare (prepare before after))]
    (when (or changed? transaction-id metadata)
      (wal/append! journal
        (cond-> {:project-id id :revision (:revision after) :source source}
          transaction-id (assoc :transaction-id transaction-id :signature signature)
          metadata (assoc :metadata metadata)
          (not changed?) (assoc :unchanged? true))))
    (when changed? (swap! projects assoc id after))
    {:snapshot after :revision (:revision after) :duplicate? false :prepared prepared}))

(defn- start-model [{:keys [journal managed? replay] :as model}]
  (let [journal (if managed? (component/start journal) journal)]
    (try
      (let [recovered (when replay (wal/recover-with journal replay))
            snapshots (if replay (update-vals recovered :snapshot) (wal/recover journal))
            started (assoc model :journal journal :projects (atom snapshots)
                           :project-locks (atom (update-vals snapshots (fn [_] (Object.)))))]
        (run! (fn [{:keys [metadata] state :replay}]
                ((:restore! replay) started metadata state))
              (vals recovered))
        started)
      (catch Throwable error
        (when managed? (component/stop journal))
        (throw error)))))

(defrecord CadModel [journal managed? replay projects project-locks]
  component/Lifecycle
  (start [this]
    (if projects this (start-model this)))
  (stop [this]
    (when managed? (wal/stop-writes! journal))
    (when project-locks
      (let [locks (locking project-locks (first (reset-vals! project-locks nil)))]
        ;; Wait for active transactions before clearing the snapshots and their watches.
        (run! #(locking % nil) (vals locks))
        (reset! projects {})))
    (assoc this :projects nil :project-locks nil
                :journal (if managed? (component/stop journal) journal)))

  project/Model
  (snapshot [_ id]
    (when projects (get @projects id)))
  (snapshot [_ id revision]
    (when projects (wal/snapshot-at journal id revision)))

  (create-project! [this id initial]
    (project/create-project! this id initial nil))
  (create-project! [_ id initial metadata]
    (when-not (string? id)
      (throw (ex-info "Expected a string project ID." {:reason :invalid-project})))
    (document/check-document! initial)
    (document/check-size! initial)
    (when-not project-locks
      (throw (ex-info "The model is stopped." {:reason :wal-unavailable})))
    (locking project-locks
      (when-not @project-locks
        (throw (ex-info "The model is stopped." {:reason :wal-unavailable})))
      (let [initial-snapshot {:revision 0 :document initial}
            lock (Object.)]
        (if metadata
          (wal/create-project! journal id initial metadata)
          (wal/create-project! journal id initial))
        (locking lock
          (swap! project-locks assoc id lock)
          (swap! projects assoc id initial-snapshot))
        initial-snapshot)))

  (transact! [this id source]
    (:snapshot (project/transact! this id source {})))

  (transact! [this id source {:keys [base-revision transaction-id] :as options}]
    (with-locked-snapshot this id
      (fn [before _]
        (let [signature (when transaction-id (wal/signature source base-revision))]
          ;; On retry the original base revision may already be stale.
          (if-let [receipt (when transaction-id (wal/transaction journal id transaction-id))]
            (do
              (when-not (= signature (:signature receipt))
                (throw (ex-info "Transaction ID was already committed with different data."
                                {:reason :transaction-id-conflict})))
              {:revision (:revision receipt) :duplicate? true})
            (commit! this id source before options signature))))))

  (subscribe! [this id callback]
    (with-locked-snapshot this id
      (fn [_ lock]
        (let [key (Object.)]
          (add-watch projects key (project-watch id callback))
          (fn [] (locking lock (remove-watch projects key)) nil))))))
