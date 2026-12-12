(ns ncad.cad-geometry.mesh
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [ncad.cad-geometry.bodies :as bodies :refer [close-all! wire-id]]
            [ncad.cad-geometry.mesh-wire :as wire]
            [ncad.cad-geometry.scene :as scene]
            [ncad.cad-kernel.interface :as kernel])
  (:import [java.io IOException OutputStream]
           [java.lang AutoCloseable]
           [java.nio.charset StandardCharsets]
           [java.nio.file CopyOption Files LinkOption OpenOption Path StandardCopyOption]
           [java.nio.file.attribute FileAttribute]
           [java.security DigestInputStream MessageDigest]
           [java.util HexFormat]
           [java.util.concurrent Executors]))

(defn- atomic-write! [^Path file ^bytes bytes]
  (let [temp (Files/createTempFile (.getParent file) ".ncad-" ".tmp" (make-array FileAttribute 0))]
    (try
      (Files/write temp bytes (make-array OpenOption 0))
      (Files/move temp file (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                                                   StandardCopyOption/REPLACE_EXISTING]))
      (finally (Files/deleteIfExists temp)))))

(defn- picking-data [id group]
  (let [source-ids (mapv (comp :source-id val) group)]
    (cond-> {:id (wire-id id)
             :entityId (if (= 1 (count group)) (key (first group)) (wire-id id))
             :instances (mapv #(or (:placement (val %)) bodies/identity-placement) group)
             :instanceIds (mapv key group)}
      (some some? source-ids) (assoc :sourceInstanceIds source-ids))))

(def ^:private no-links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- hash-file [^Path file]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (with-open [in (DigestInputStream. (Files/newInputStream file no-links) digest)
                out (OutputStream/nullOutputStream)]
      (.transferTo in out))
    (.formatHex (HexFormat/of) (.digest digest))))

(defn- matches-digest? [^Path file expected]
  (try
    (and (Files/isRegularFile file no-links)
         (<= 32 (Files/size file) wire/max-packet-bytes)
         (= expected (hash-file file)))
    (catch IOException _ false)))

(defn cached-mesh-valid?
  "Check a cached packet path and verify that its contents match its name."
  [directory mesh]
  (boolean
   (when-let [[_ digest] (and (string? mesh) (re-matches #"meshes/([a-f0-9]{64})\.ncadmesh" mesh))]
     (matches-digest? (.toPath (io/file directory mesh)) digest))))

(defn- write-mesh! [^Path directory {:keys [vertex-count triangle-count]
                                     :as mesh}]
  (let [packet (wire/encode mesh)
        digest (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") packet))
        name (str digest ".ncadmesh")
        file (.resolve directory name)]
    (when-not (matches-digest? file digest)
      (atomic-write! file packet))
    {:mesh (str "meshes/" name)
     :vertexCount vertex-count
     :triangleCount triangle-count}))

(defn- capture! [scene previous copies]
  (scene/with-frame scene
    (fn [{:keys [snapshot instances bodies body-versions]}]
      (when (not= (:revision snapshot) (:revision previous))
        (let [groups (bodies/by-body instances)]
          (run! (fn [id]
                  (when (not= (body-versions id) (get-in previous [:meshes id :version]))
                    (vswap! copies assoc id (kernel/copy-shape (bodies id)))))
                (keys groups))
          {:revision (:revision snapshot) :groups groups :versions body-versions})))))

(defn- publish! [scene ^Path directory options state on-published]
  (locking state
    (when-let [previous @state]
      (let [copies (volatile! {})]
        (try
          (if-let [{:keys [revision groups versions]} (capture! scene previous copies)]
            (let [mesh-dir (.resolve directory "meshes")
                  meshes (reduce-kv
                          (fn [meshes id version]
                            (if-let [shape (get @copies id)]
                              (with-open [^AutoCloseable body shape]
                                (vswap! copies dissoc id)
                                (assoc meshes id {:version version
                                                  :mesh (write-mesh! mesh-dir (kernel/tessellate! body options))}))
                              (let [cached (get-in previous [:meshes id])]
                                (cond-> meshes (= version (:version cached)) (assoc id cached)))))
                          {} versions)
                  manifest {:version 1 :revision revision :tessellation options
                            :bodies (mapv (fn [[id group]]
                                            (merge (picking-data id group) (get-in meshes [id :mesh])))
                                          (sort-by key groups))}]
              (when on-published
                (atomic-write! (.resolve directory "scene.json")
                               (.getBytes ^String (json/write-str manifest) StandardCharsets/UTF_8)))
              (reset! state {:revision revision :meshes meshes :manifest manifest})
              (when on-published (on-published revision))
              manifest)
            (:manifest previous))
          (finally (close-all! (vals @copies))))))))

(defn exporter [directory options]
  (let [options (kernel/tessellation-options options)
        directory (.toPath (io/file directory))
        _ (Files/createDirectories (.resolve directory "meshes") (make-array FileAttribute 0))
        state (atom {:revision -1 :meshes {}})]
    #(publish! % directory options state nil)))

(defn open! [scene directory options on-published]
  (let [options (kernel/tessellation-options options)
        ^Path directory (if (instance? Path directory) directory (.toPath (io/file directory)))
        _ (Files/createDirectories (.resolve directory "meshes") (make-array FileAttribute 0))
        state (atom {:revision -1 :meshes {}})
        worker (Executors/newSingleThreadExecutor)
        unsubscribe (volatile! nil)
        store (reify AutoCloseable
                (close [_]
                  (when-let [stop @unsubscribe] (stop))
                  (.shutdown worker)
                  (locking state (reset! state nil))))]
    (try
      (vreset! unsubscribe
               (scene/subscribe! scene
                 (fn [_]
                   (.execute worker
                             (bound-fn []
                               (try
                                 (publish! scene directory options state on-published)
                                 (catch Exception error
                                   (binding [*out* *err*]
                                     (println "Cannot export CAD meshes" (ex-message error))))))))))
      (publish! scene directory options state on-published)
      store
      (catch Throwable error
        (.close store)
        (throw error)))))
