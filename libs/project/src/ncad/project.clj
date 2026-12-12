(ns ncad.project)

(defprotocol Model
  (create-project! [model id initial] [model id initial metadata])
  (snapshot [model id] [model id revision]
    "Read the current or a historical snapshot. Missing projects and revisions return nil.")
  (transact! [model id source] [model id source options]
    "The basic call returns a snapshot. With options, return the committed revision and
     duplicate flag. A fresh command also returns its snapshot and preparation result.
     prepare runs under the project lock, before WAL append. Only its :metadata is durable.")
  (subscribe! [model id notify]
    "Receive {:before snapshot :after snapshot} on commit. Return an unsubscribe function."))
