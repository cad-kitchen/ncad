# cad-model

Stores each project document as an EDN map. A command is the source of a one-argument function that takes the document and returns an updated one. The model executes commands in order within a project, compares results including metadata, and records changes in the PostgreSQL WAL. After a successful write it publishes a `{:revision n :document doc}` snapshot. At startup it restores projects from the WAL.

## API

`ncad.cad-model.interface/cad-model` creates the component from PostgreSQL configuration or an open WAL. The form `(cad-model config replay)` also takes the recovery handlers `:init`, `:step`, and `:restore!`. `component/start` and `component/stop` manage the lifecycle. The `ncad.project/Model` protocol defines the running model's operations.

| Call | Result |
| --- | --- |
| `(create-project! model id doc)` | Creates a project with a string ID and returns its revision 0 snapshot. An optional argument provides metadata for the creation record. |
| `(snapshot model id)`, `(snapshot model id revision)` | Returns the current or historical snapshot. Missing projects and revisions return `nil`. |
| `(transact! model id source)` | Returns a snapshot. If data and metadata match, it keeps the current revision. |
| `(transact! model id source options)` | Returns a receipt with `:revision` and `:duplicate?`. Use `:base-revision` for the expected revision and `:transaction-id` as a retry key. |
| `(subscribe! model id f)` | Calls `f` with `{:before snapshot :after snapshot}` when the document changes. Returns a zero-argument unsubscribe function. |

Run this example with a running `model` in a JVM REPL.

```clojure
(require '[ncad.project :as p])

(let [id (str (random-uuid))]
  (p/create-project! model id {:height 100})
  (p/transact! model id "(fn [d] (assoc d :height 150))")
  (p/snapshot model id 0)) ; {:revision 0 :document {:height 100}}
```

[Constructor](src/ncad/cad_model/interface.clj) · [Model protocol](../../libs/project/src/ncad/project.clj) · [WAL](src/ncad/cad_model/wal.clj)
