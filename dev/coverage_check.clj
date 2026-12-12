(ns coverage-check
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [cloverage.report :as report]))

(def ^:private required-api
  '#{ncad.cad-api.api-reference ncad.cad-api.dashboard ncad.cad-api.help ncad.cad-api.ui.system
     ncad.cad-api.builds ncad.cad-api.data-editor ncad.cad-api.groups ncad.cad-api.project-repl
     ncad.cad-api.project-settings ncad.cad-api.statistics ncad.cad-api.ui.components
     ncad.cad-api.ui.dialogs ncad.cad-api.ui.i18n ncad.cad-api.ui.layout
     ncad.cad-api.ui.project.data ncad.cad-api.ui.project.drawing ncad.cad-api.ui.project.viewer})

(defn check! [{:keys [forms]}]
  (let [stats (report/file-stats forms)
        measured (set (map (comp symbol str :lib) stats))
        missing (set/difference (conj required-api 'ncad.postgres) measured)
        required (filter (fn [{:keys [lib]}]
                           (let [n (str lib)]
                             (or (required-api (symbol n))
                                 (and (not= n "ncad.git") (not (str/starts-with? n "ncad.cad-api."))))))
                         stats)]
    (when (seq missing)
      (throw (ex-info "Required coverage namespaces missing." {:namespaces missing})))
    (doseq [{:keys [lib forms covered-forms]} required]
      (when-not (and (pos? forms) (= forms covered-forms))
        (throw (ex-info "Clojure coverage below 100%." {:namespace lib :forms forms :covered covered-forms}))))
    (println (count required) "of" (count stats) "namespaces checked at 100% of forms.")))
