(ns ncad.cad-api.repositories
  (:require [clojure.string :as str]
            [ncad.cad-api.error :as error]
            [ncad.cad-api.store :as db]
            [ncad.git :as git])
  (:import [java.sql ResultSet]))

(defn- repository-row [^ResultSet row]
  {:repositoryId (.getString row 1) :name (.getString row 2)
   :git {:remote (.getString row 3) :branch (.getString row 4)
         :directory (.getString row 5) :commit (.getString row 6)}})

(defn list-repositories [store]
  (db/query store repository-row
         "SELECT repository_id,name,remote,branch,directory,commit_sha
          FROM ncad_git_repositories WHERE workspace=? ORDER BY name,repository_id"))

(defn repository-count [store]
  (first (db/query store #(.getLong ^ResultSet % 1)
                   "SELECT count(*) FROM ncad_git_repositories WHERE workspace=?")))

(defn repository [store id]
  (or (first (db/query store repository-row
                    "SELECT repository_id,name,remote,branch,directory,commit_sha
                     FROM ncad_git_repositories WHERE workspace=? AND repository_id=?" id))
      (error/fail! 404 :repository-not-found "Repository not found.")))

(defn sources [{:keys [git-config]} {:keys [git]}]
  (git/files git-config git #(or (= "deps.edn" %) (str/ends-with? % ".clj"))))

(defn- fetch! [store source]
  (let [git (git/fetch! (:git-config store) source)]
    (when-not (contains? (sources store {:git git}) "deps.edn")
      (error/fail! 422 :git-file-missing "Missing deps.edn in the selected directory."))
    git))

(defn create-repository! [{:keys [workspace] :as store} {:keys [name gitSource]}]
  (when-not (and (string? name) (<= 1 (count (str/trim name)) 100))
    (error/fail! 422 :invalid-name "Enter a repository name between 1 and 100 characters."))
  (let [id (str (random-uuid))
        {:keys [remote branch directory commit]} (fetch! store gitSource)]
    (db/execute! store "INSERT INTO ncad_git_repositories
                     (workspace,repository_id,name,remote,branch,directory,commit_sha) VALUES (?,?,?,?,?,?,?)"
              workspace id (str/trim name) remote branch directory commit)
    (repository store id)))

(defn sync-git! [{:keys [workspace] :as store} id]
  (let [source (:git (repository store id))
        {:keys [commit]} (fetch! store source)]
    (when (zero? (db/execute! store "UPDATE ncad_git_repositories SET commit_sha=?
                                  WHERE workspace=? AND repository_id=? AND commit_sha=?"
                           commit workspace id (:commit source)))
      (error/fail! 409 :git-conflict "The branch was synced concurrently. Refresh the repository."))
    (repository store id)))

(defn attachments [store]
  (into {} (db/query store (fn [^ResultSet row]
                          [(.getString row 7) (assoc (repository-row row) :buildId (.getString row 8))])
                  "SELECT r.repository_id,r.name,r.remote,r.branch,r.directory,p.commit_sha,p.project_id,p.build_id
                   FROM ncad_project_git p JOIN ncad_git_repositories r USING (workspace,repository_id)
                   WHERE p.workspace=?")))

(defn save-attachment! [{:keys [workspace] :as store} project-id {:keys [repositoryId git buildId]}]
  (db/execute! store "INSERT INTO ncad_project_git (workspace,project_id,repository_id,commit_sha,build_id)
                   VALUES (?,?,?,?,?) ON CONFLICT (workspace,project_id) DO UPDATE SET
                   repository_id=EXCLUDED.repository_id,commit_sha=EXCLUDED.commit_sha,build_id=EXCLUDED.build_id"
            workspace project-id repositoryId (:commit git) buildId))
