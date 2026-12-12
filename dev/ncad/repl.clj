(ns ncad.repl
  (:require [ncad.cad-api.core :as api]
            [ncad.cad-api.projects :as projects]
            [ncad.cad-api.project-repl :as project-repl]
            [ncad.postgres :as pg]
            [nrepl.cmdline :as nrepl]))

(defonce service (atom nil))

(defn- session []
  (or (:session @service)
      (throw (IllegalStateException. "Start nCAD with clojure -M:dev:repl."))))

(defn list-projects []
  (projects/list-projects (:projects (session))))

(defn project
  "Get a live editable reference by project ID."
  [id]
  (project-repl/project-ref (projects/find-project (:projects (session)) id)))

(defn snapshot
  "Read the stored project and its revision together."
  [project]
  (project-repl/snapshot project))

(defn revision [project]
  (:revision (snapshot project)))

(defn reload!
  "Reload the HTTP and project functions while keeping the running service and its state."
  []
  (locking service
    (require 'ncad.git :reload)
    (require 'ncad.cad-api.error :reload)
    (require 'ncad.cad-api.groups :reload)
    (require 'ncad.cad-drawing.interface :reload)
    (require 'ncad.cad-api.store :reload)
    (require 'ncad.cad-api.repositories :reload)
    (require 'ncad.cad-api.project-settings :reload)
    (require 'ncad.cad-api.projects :reload)
    (require 'ncad.cad-api.program :reload)
    (require 'ncad.cad-api.builds :reload)
    (when-let [ds (get-in @service [:system :postgres :store :datasource])]
      (pg/migrate! ds))
    (doseq [ns '[ncad.cad-api.ui.i18n ncad.cad-api.ui.components ncad.cad-api.ui.dialogs
                 ncad.cad-api.ui.layout ncad.cad-api.ui.sse ncad.cad-api.ui.projects
                 ncad.cad-api.ui.markdown ncad.cad-api.ui.repository ncad.cad-api.ui.project.data ncad.cad-api.ui.project.viewer
                 ncad.cad-api.ui.project.drawing ncad.cad-api.ui.project.settings
                 ncad.cad-api.ui.project.journal ncad.cad-api.ui.project.specifications
                 ncad.cad-api.api-reference ncad.cad-api.help ncad.cad-api.dashboard
                 ncad.cad-api.ui.system ncad.cad-api.ui.pages ncad.cad-api.http ncad.cad-api.core]]
      (require ns :reload))
    (select-keys @service [:port])))

(defn- stop! []
  (when-let [running (first (reset-vals! service nil))]
    (api/stop! running)))

(defn -main [& [port]]
  (let [running (if port (api/start! (Integer/parseInt port)) (api/start!))]
    (reset! service running)
    (try
      (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop!))
      (println (str "nCAD viewer · http://127.0.0.1:" (:port running)))
      (nrepl/-main "--bind" "127.0.0.1" "--port" "0"
                   "--middleware" "[cider.nrepl/cider-middleware]")
      (finally (stop!)))))
