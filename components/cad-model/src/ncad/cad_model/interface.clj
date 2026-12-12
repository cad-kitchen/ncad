(ns ncad.cad-model.interface
  (:require [ncad.cad-model.model :as impl]
            [ncad.cad-model.wal :as wal]))

(defn cad-model
  "Use an open, caller-owned WAL or let the model manage PostgreSQL.
   The optional replay callbacks reconstruct application state during startup."
  ([storage]
   (if (satisfies? wal/Wal storage)
     (impl/map->CadModel {:journal storage})
     (cad-model storage nil)))
  ([config replay]
   (impl/map->CadModel {:journal (wal/postgres-wal config) :managed? true :replay replay})))

(comment
  ;; Evaluate one form at a time with the development PostgreSQL running.
  (require '[com.stuartsierra.component :as component]
           '[ncad.postgres :as pg]
           '[ncad.project :as project])

  ;; A fresh workspace keeps the example separate from the running app.
  (def demo-config (assoc (pg/env-config) :workspace (str "repl-" (random-uuid))))
  (def demo-model (component/start (cad-model demo-config)))
  (def demo-id "slab")

  (project/create-project! demo-model demo-id {:thickness 200})

  (def demo-events (atom []))
  (def unsubscribe! (project/subscribe! demo-model demo-id
                                        (fn [event] (swap! demo-events conj event))))

  ;; Commands are source strings for functions from a document to a document.
  (project/transact! demo-model demo-id "(fn [doc] (assoc doc :thickness 240))")
  (project/snapshot demo-model demo-id)
  (project/snapshot demo-model demo-id 0)
  @demo-events

  ;; Returning the same document leaves the revision and the event list unchanged.
  (project/transact! demo-model demo-id "(fn [doc] doc)")
  (unsubscribe!)
  (def demo-model (component/stop demo-model))

  ;; Restart with the same workspace to recover the document from the WAL.
  (def demo-model (component/start (cad-model demo-config)))
  (project/snapshot demo-model demo-id)
  (def demo-model (component/stop demo-model)))
