(ns ncad.cad-api.error)

(defn fail! [status code message]
  (throw (ex-info message {:status status :code code})))

(defn command-error! [error]
  (let [reason (some (comp :reason ex-data) (take-while some? (iterate ex-cause error)))]
    (fail! (case reason
             (:revision-conflict :transaction-id-conflict) 409
             :wal-unavailable 503
             422)
           (or reason :invalid-edit) (ex-message error))))
