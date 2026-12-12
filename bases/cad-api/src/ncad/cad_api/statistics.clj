(ns ncad.cad-api.statistics
  (:require [malli.core :as m]))

(def ^:private chart?
  (m/validator
   [:map {:closed true}
    [:id [:string {:min 1}]] [:title [:string {:min 1}]]
    [:type [:enum :bar :grouped-bar :line :pie :doughnut]]
    [:unit {:optional true} :string]
    [:labels [:vector :string]]
    [:series [:vector {:min 1}
              [:map {:closed true}
               [:label :string] [:values [:vector [:fn #(and (number? %) (Double/isFinite (double %)))]]]]]]]))

(defn- invalid! [message]
  (throw (ex-info message {:status 422 :code :invalid-statistics})))

(defn calculate [dashboard name snapshot]
  (let [charts (try (dashboard name snapshot)
                    (catch Exception e (invalid! (str name ": " (ex-message e)))))]
    (when-not (vector? charts) (invalid! "The dashboard must return a vector of charts."))
    (run! (fn [[i {:keys [id labels series type] :as chart}]]
            (when-not (chart? chart) (invalid! (str "Invalid chart at index " i ". Check its type, labels and numeric series.")))
            (when-not (every? #(= (count labels) (count (:values %))) series)
              (invalid! (str id ": each series needs one value per label.")))
            (when (and (#{:pie :doughnut} type)
                       (or (not= 1 (count series)) (some neg? (:values (first series)))))
              (invalid! (str id ": circular charts require one nonnegative series."))))
          (map-indexed vector charts))
    (when-not (= (count charts) (count (set (map :id charts))))
      (invalid! "Chart IDs must be unique within the dashboard."))
    ;; JSON has no ratios. Normalize numbers before the HTTP encoder sees them.
    (mapv #(update % :series (fn [series] (mapv (fn [s] (update s :values (partial mapv double))) series))) charts)))
