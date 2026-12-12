(ns ncad.cache-maintenance
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [ncad.git :as git]
            [ncad.postgres :as pg]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import [java.nio.file Files LinkOption Path]))

(def ^:private no-links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private week-ms (* 7 24 60 60 1000))

(defn prune-meshes! [root project-id build-id cutoff apply?]
  (when-not (every? #(and (string? %) (= % (some-> % parse-uuid str))) [project-id build-id])
    (throw (ex-info "Invalid persisted project or build ID" {})))
  (let [project (.toPath (io/file root project-id))
        build (.resolve project ^String build-id)
        manifest (.resolve build "scene.json")
        meshes (.resolve build "meshes")]
    (if-not (and (every? #(Files/isDirectory % no-links) [project build meshes])
                 (Files/isRegularFile manifest no-links))
      []
      (with-open [r (io/reader (.toFile manifest) :encoding "UTF-8")
                  files (Files/newDirectoryStream meshes "*.ncadmesh")]
        (let [{:strs [version bodies]} (json/read r :extra-data-fn json/on-extra-throw)
              paths (map #(get % "mesh") bodies)]
          (when-not (and (= version 1) (vector? bodies)
                         (every? #(and (string? %) (re-matches #"meshes/[a-f0-9]{64}\.ncadmesh" %)) paths))
            (throw (ex-info "Cannot prune meshes with an invalid scene manifest" {:build build-id})))
          (let [keep (set paths)]
            (vec (for [^Path path files
                       :let [name (str (.getFileName path))]
                       :when (and (re-matches #"[a-f0-9]{64}\.ncadmesh" name)
                                  (Files/isRegularFile path no-links)
                                  (not (keep (str "meshes/" name)))
                                  (< (.toMillis (Files/getLastModifiedTime path no-links)) cutoff))]
                   (do (when apply? (Files/delete path)) name)))))))))

(defn maintain! [config apply?]
  (let [opts {:builder-fn rs/as-unqualified-lower-maps}
        mesh-root (or (:mesh-root config) (System/getenv "NCAD_MESH_DIR") ".ncad/meshes")
        cutoff (- (System/currentTimeMillis) week-ms)]
    (jdbc/with-transaction [tx (pg/datasource config)]
      (when apply?
        (jdbc/execute! tx ["LOCK TABLE ncad_git_repositories, ncad_project_git IN SHARE MODE NOWAIT"]))
      (let [repos (jdbc/execute! tx ["SELECT workspace, remote, commit_sha FROM ncad_git_repositories"] opts)
            links (jdbc/execute! tx ["SELECT p.workspace, r.remote, p.commit_sha, p.project_id, p.build_id
                                      FROM ncad_project_git p JOIN ncad_git_repositories r USING (workspace, repository_id)"] opts)
            refs (group-by :remote (concat repos links))]
        (when apply?
          (doseq [workspace (conj (set (map :workspace repos)) (:workspace config))]
            (when-not (:locked (jdbc/execute-one! tx ["SELECT pg_try_advisory_xact_lock(
              hashtextextended(concat('ncad.project-wal:', current_schema(), ':', ?::text), 0)) AS locked" workspace] opts))
              (throw (ex-info "Stop the nCAD writer before pruning its caches." {:workspace workspace})))))
        {:meshes (into {} (for [{:keys [project_id build_id]} links
                                :let [stale (prune-meshes! mesh-root project_id build_id cutoff apply?)]
                                :when (seq stale)] [build_id stale]))
         :git-pins (into {} (for [[remote rows] refs
                                  :let [stale (git/prune-pins! (:git-config config) remote (set (map :commit_sha rows)) apply?)]
                                  :when (seq stale)] [remote stale]))}))))

(defn -main [& args]
  (when-not (#{[] ["--apply"]} (vec args))
    (throw (ex-info "Usage: clojure -M:dev -m ncad.cache-maintenance [--apply]" {})))
  (prn (maintain! (pg/env-config) (= ["--apply"] (vec args)))))
