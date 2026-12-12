(ns ncad.cad-api.groups
  (:require [clojure.set :as set]
            [clojure.string :as str]))

(defn- selector? [{:keys [source key]}]
  (and (= "method" source) (string? key) (not (str/blank? key))))

(defn validate-filters! [filters]
  (when-not (and (vector? filters)
                 (every? (fn [{:keys [include exclude] :as rule}]
                           (and (selector? rule)
                                (not= (contains? rule :include) (contains? rule :exclude))
                                (vector? (or include exclude))
                                (every? #(or (nil? %) (string? %)) (or include exclude))))
                         filters))
    (throw (ex-info "Choose a group method and values for each filter."
                    {:status 422 :code :invalid-view-filter})))
  filters)

(defn- rows [make-groups snapshot {:keys [key] :as selector}]
  (when-not (and (selector? selector) make-groups (get-method make-groups key))
    (throw (ex-info "Unknown group method." {:status 422 :code :invalid-group-selector})))
  (let [result (make-groups key snapshot)]
    (when-not (and (vector? result)
                   (every? (fn [{:keys [value label ids]}]
                             (and (string? value) (or (nil? label) (string? label))
                                  (vector? ids) (every? string? ids))) result)
                   (= (count result) (count (set (map :value result)))))
      (throw (ex-info "Return a vector of unique groups with string values and instance IDs."
                      {:status 422 :code :invalid-groups})))
    result))

(defn query [make-groups snapshot selector]
  (if selector
    {:groups (rows make-groups snapshot selector)}
    {:fields (mapv (fn [name] {:source "method" :key name :label name})
                   (when make-groups (sort (keys (methods make-groups)))))}))

(defn matching-ids [make-groups snapshot instance-ids filters]
  (reduce
   (fn [allowed {:keys [include exclude] :as rule}]
     (let [groups (rows make-groups snapshot rule)
           selected (set (or include exclude))
           visible? #(not= (some? exclude) (contains? selected %))
           members (into #{} (mapcat :ids) (filter #(visible? (:value %)) groups))
           base (if (visible? nil) (reduce disj allowed (mapcat :ids groups)) #{})]
       (into base (set/intersection allowed members))))
   (set instance-ids) filters))
