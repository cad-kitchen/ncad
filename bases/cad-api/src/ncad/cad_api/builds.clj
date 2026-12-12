(ns ncad.cad-api.builds
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [ncad.cad-api.error :as error]
            [ncad.cad-api.groups :as groups]
            [ncad.cad-api.program :as program]
            [ncad.cad-api.project-settings :as settings]
            [ncad.cad-api.projects :as projects]
            [ncad.cad-api.repositories :as repos]
            [ncad.project :as model]
            [ncad.runtime.interface :as runtime])
  (:import [java.nio.file CopyOption FileVisitOption Files LinkOption Path StandardCopyOption]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent ExecutorService Executors]
           [java.util.concurrent.locks ReentrantLock]))

(defn- delete-directory! [directory]
  (let [root (.toPath ^java.io.File directory)]
    (when (Files/exists root (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
      (with-open [paths (Files/walk root (make-array FileVisitOption 0))]
        (run! #(Files/deleteIfExists ^Path %) (reverse (iterator-seq (.iterator paths))))))))

(defn- close-build! [{:keys [unsubscribe ready program directory ^ExecutorService executor]} delete?]
  (when ready
    (when unsubscribe (unsubscribe))
    (when executor (.shutdown executor))
    (let [dispose #(do (program/close! program)
                       (when (and delete? directory) (delete-directory! directory)))
          idle? (locking ready
                  (when-not (:closed @ready)
                    (swap! ready assoc :closed true :dispose dispose)
                    (zero? (get @ready :users 0))))]
      (when idle? (dispose)))))

(defn- with-use [ready on-closed f]
  ;; Only the lease count is protected here. The last user owns disposal.
  (if (locking ready
        (when-not (:closed @ready) (swap! ready update :users (fnil inc 0))))
    (try (f)
         (finally
           (when-let [dispose (locking ready
                                (let [state (swap! ready update :users dec)]
                                  (when (zero? (:users state)) (:dispose state))))]
             (dispose))))
    (on-closed)))

(defn- write-manifest! [directory manifest ready revision]
  (let [dir (.toPath directory)
        tmp (Files/createTempFile dir ".manifest-" ".tmp" (make-array FileAttribute 0))]
    (try
      (with-open [writer (io/writer (.toFile tmp) :encoding "UTF-8")]
        (json/write manifest writer))
      ;; A shutdown may return while a native calculation is still finishing.
      ;; Publish the file and its revision together only if we still own them.
      (locking ready
        (when-not (:closed @ready)
          (Files/move tmp (.resolve dir "scene.json")
                      (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
          (swap! ready #(-> % (dissoc :failure)
                            (assoc :attempted revision :sceneRevision revision :meshRevision revision)))))
      (finally (Files/deleteIfExists tmp)))))

(defn- saved-revision [directory latest]
  (let [file (io/file directory "scene.json")]
    (when (.isFile file)
      (try (with-open [r (io/reader file :encoding "UTF-8")]
             (let [{:strs [version revision bodies]} (json/read r :extra-data-fn json/on-extra-throw)]
               (when (and (= 1 version) (nat-int? revision) (<= revision latest) (vector? bodies)
                          (every? (fn [{:strs [mesh]}]
                                    (and (string? mesh) (re-matches #"meshes/[0-9a-f]{64}\.ncadmesh" mesh)
                                         (.isFile (io/file directory mesh))))
                                  bodies))
                 revision)))
           (catch Exception _ nil)))))

(defn- refresh! [{:keys [ready directory stopping] {:keys [live] :as program} :program} project frame]
  (with-use ready (constantly nil)
    (fn []
      (locking live
        (let [revision (:revision frame)]
          (when (> revision (get @ready :attempted -1))
            (try
              (let [manifest (binding [runtime/*cancelled?* #(or @stopping (:closed @ready))]
                               (program/invoke! program {:op :sync :frame frame}))]
                (write-manifest! directory manifest ready revision))
              (catch Exception e
                (swap! ready assoc :attempted revision
                       :failure {:revision revision :code (get (ex-data e) :code :build-failed)
                                 :message (or (ex-message e) "Could not build the scene.")}))
              (finally (projects/wake! project)))))))))

(defn- stage! [{:keys [mesh-root store closed]} {:keys [id model] :as project}
               {:keys [buildId] :as attachment} restoring?]
  (let [directory (.getAbsoluteFile (io/file mesh-root id buildId))
        program (binding [runtime/*cancelled?* #(deref closed)]
                  (program/load! (repos/sources store attachment) directory))
        capabilities (program/capabilities program)
        ready (atom {})
        build {:attachment (assoc attachment :capabilities capabilities) :program program
               :directory directory :ready ready :stopping closed}]
    (if-not (:geometry capabilities)
      build
      (let [executor (Executors/newSingleThreadExecutor (.factory (Thread/ofVirtual)))
            build (assoc build :executor executor)
            latest (atom nil)
            enqueue (fn [{:keys [after]}]
                      (when (nil? (first (swap-vals! latest #(if (> (get % :revision -1) (:revision after)) % after))))
                        (.execute executor
                                  (fn [] (when-let [frame (first (reset-vals! latest nil))]
                                           (refresh! build project frame))))))]
        (try
          (let [unsubscribe (model/subscribe! model id enqueue)]
            (try
              (refresh! build project (model/snapshot model id))
              (locking ready
                (when-let [failure (:failure @ready)]
                  (if restoring?
                    (when-let [revision (saved-revision directory (:revision failure))]
                      (swap! ready assoc :meshRevision revision :sceneRevision revision))
                    (error/fail! 422 :repository-build-failed (:message failure)))))
              (assoc build :unsubscribe unsubscribe)
              (catch Throwable e (unsubscribe) (throw e))))
          (catch Throwable e (close-build! build (not restoring?)) (throw e)))))))

(defn status [{:keys [connections]} {:keys [id assembly warm-error]}]
  (if-let [{:keys [attachment ready]} @assembly]
    (merge attachment (dissoc @ready :attempted :closed :users :dispose))
    (when-let [link (get @connections id)]
      (cond-> link @warm-error (assoc :failure @warm-error)))))

(defn ensure! [{:keys [connections closed] :as service}
               {:keys [id assembly ^ReentrantLock attach-lock] :as project}]
  (or @assembly
      (when (.tryLock attach-lock)
        (try
          (when @closed (error/fail! 503 :service-stopping "nCAD is stopping."))
          (or @assembly
              (when-let [attachment (get @connections id)]
                (let [build (stage! service project attachment true)]
                  (locking assembly
                    (when @closed
                      (close-build! build false)
                      (error/fail! 503 :service-stopping "nCAD is stopping."))
                    (reset! assembly build))
                  (projects/wake! project)
                  build)))
          (finally (.unlock attach-lock))))))

(defn warm! [service {:keys [id assembly warming] :as project}]
  (when (and (nil? @assembly) (get @(:connections service) id)
             (compare-and-set! warming false true))
    (Thread/startVirtualThread
     (fn []
       (try (ensure! service project)
            (catch Exception e
              (reset! (:warm-error project) {:revision (:revision (model/snapshot (:model project) id))
                                             :code :build-unavailable :message (ex-message e)})
              (projects/wake! project))
            (finally (reset! warming false)))))))

(defn- install! [{:keys [store connections closed]} {:keys [id model assembly]} build]
  (let [{:keys [attachment ready]} build]
    (try
      (locking assembly
        (when @closed (error/fail! 503 :service-stopping "nCAD is stopping."))
        (when-let [failure (:failure @ready)]
          (error/fail! 422 :repository-build-failed (:message failure)))
        (when (and (get-in attachment [:capabilities :geometry])
                   (not= (:sceneRevision @ready) (:revision (model/snapshot model id))))
          (error/fail! 409 :revision-conflict "The model changed during attachment. Try again."))
        (repos/save-attachment! store id attachment)
        (swap! connections assoc id (dissoc attachment :capabilities))
        (first (reset-vals! assembly build)))
      (catch Throwable e (close-build! build true) (throw e)))))

(defn attach! [{:keys [store closed] :as service}
               {:keys [^ReentrantLock attach-lock] :as project}
               {:keys [repositoryId commit] :as input}]
  (when-not (and (string? repositoryId) (every? #{:repositoryId :commit} (keys input)))
    (error/fail! 422 :invalid-attachment "Select exactly one Git repository."))
  (when-not (.tryLock attach-lock)
    (error/fail! 409 :build-in-progress "A repository is already being attached to this project."))
  (let [retired (try
                  (when @closed (error/fail! 503 :service-stopping "nCAD is stopping."))
                  (let [repository (repos/repository store repositoryId)]
                    (when (and commit (not= commit (get-in repository [:git :commit])))
                      (error/fail! 409 :git-conflict "The branch was synced. Check the new commit before attaching."))
                    (install! service project
                              (stage! service project (assoc repository :buildId (str (random-uuid))) false)))
                  (finally (.unlock attach-lock)))]
    (projects/wake! project)
    (close-build! retired true)
    (status service project)))

(defn with-build [service project build-id f]
  (let [{:keys [ready] :as build} (or (ensure! service project)
                                      (if (get @(:connections service) (:id project))
                                        (error/fail! 409 :build-in-progress "The repository build is preparing.")
                                        (error/fail! 409 :repository-required "Attach a repository to the project.")))
        conflict #(error/fail! 409 :build-conflict "The project has switched to a different build.")]
    (with-use ready conflict
      (fn []
        (when (or (not (identical? build @(:assembly project)))
                  (and build-id (not= build-id (get-in build [:attachment :buildId]))))
          (conflict))
        (binding [runtime/*cancelled?* #(deref (:closed service))]
          (f build))))))

(defn- calculate! [service project op {:keys [buildId revision historical request name selector]}]
  (when-not (and (or (and (= op :groups) (nil? buildId)) (string? buildId))
                 (nat-int? revision) (or (nil? historical) (boolean? historical)))
    (error/fail! 422 :invalid-build-request "Provide a buildId and a nonnegative revision."))
  (with-build service project buildId
    (fn [{:keys [program ready attachment]}]
      (let [{:keys [sceneRevision failure]} @ready
            current (model/snapshot (:model project) (:id project))
            live? (= revision (:revision current))
            geometry? (:update-scene program)]
        (when (and (= op :drawing) (not historical))
          (when (= revision (:revision failure))
            (error/fail! 422 :revision-build-failed (:message failure)))
          (when-not (and live? (or (not geometry?) (= revision sceneRevision)))
            (error/fail! 409 :revision-conflict "The revision has changed.")))
        (when (and (= op :drawing) (nil? (:make-view program)))
          (error/fail! 422 :unknown-view-method "This repository has no views."))
        (when (and (= op :specifications)
                   (not (and (:make-specification program) (string? name) (not (str/blank? name)))))
          (error/fail! 422 :invalid-specifications-request "Choose a specification."))
        (let [frame (if live? current (model/snapshot (:model project) (:id project) revision))]
          (when-not frame (error/fail! 404 :revision-unavailable "The project revision was not found."))
          (assoc (program/invoke! program {:op op :project-id (:id project) :frame frame :historical historical
                                           :request request :name name :selector selector})
                 :buildId (:buildId attachment) :revision revision))))))

(defn historical-scene! [service project build-id revision]
  (calculate! service project :manifest {:buildId build-id :revision revision :historical true}))

(defn draw! [service project {:keys [request] :as input}]
  (when-not (map? request) (error/fail! 422 :invalid-drawing-request "Provide drawing settings as an object."))
  (groups/validate-filters! (get request :filters []))
  (let [defaults (-> (settings/project-settings (:store service) (:id project)) :settings settings/effective :drawing)]
    (calculate! service project :drawing (assoc input :request (settings/drawing-request defaults request)))))

(defn specification-names [service project]
  (with-build service project nil
    (fn [{:keys [attachment]}]
      {:buildId (:buildId attachment) :names (get-in attachment [:capabilities :specifications])})))

(defn specifications! [service project input] (calculate! service project :specifications input))
(defn statistics! [service project input] (calculate! service project :statistics input))
(defn groups! [service project input] (calculate! service project :groups input))

(defn close! [{:keys [projects closed]}]
  (reset! closed true)
  (run! (fn [{:keys [assembly]}]
          (close-build! (locking assembly (first (reset-vals! assembly nil))) false))
        (vals (locking projects (first (reset-vals! projects nil))))))
