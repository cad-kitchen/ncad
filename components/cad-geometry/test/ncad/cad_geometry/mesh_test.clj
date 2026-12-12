(ns ncad.cad-geometry.mesh-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is use-fixtures]]
            [ncad.cad-geometry.interface :as geometry]
            [ncad.cad-geometry.mesh :as mesh]
            [ncad.cad-geometry.mesh-wire :as wire]
            [ncad.cad-kernel.interface :as kernel]
            [ncad.project :as model]
            [ncad.cad-model.test-postgres :as db])
  (:import [java.io IOException StringWriter]
           [java.nio ByteBuffer ByteOrder]
           [java.nio.file Files OpenOption]
           [java.nio.file.attribute FileAttribute]))

(use-fixtures :once db/with-postgres)

(def ^:private options {:deflection 0.5 :angular-deflection 0.3})
(def ^:dynamic ^:private *directory* nil)

(use-fixtures :each db/with-model
  (fn [test]
    (let [directory (.toFile (Files/createTempDirectory "ncad-mesh-test-" (make-array FileAttribute 0)))]
      (try
        (binding [*directory* directory] (test))
        (finally
          (run! io/delete-file (reverse (file-seq directory))))))))

(defn- manifest []
  (json/read-str (slurp (io/file *directory* "scene.json")) :key-fn keyword))

(defn- await-manifest [revision]
  (let [deadline (+ (System/nanoTime) 5000000000)]
    (loop []
      (let [current (manifest)]
        (if (or (= revision (:revision current)) (>= (System/nanoTime) deadline))
          current
          (do (Thread/sleep 2) (recur)))))))

(defn- placements [x]
  [1 0 0 0 1 0 0 0 1 x 0 0])

(defn- update-scene [{:keys [before after]}]
  (let [old (:radii before) new (:radii after)
        column (fn [r] (geometry/build-shape! [:cylinder {:center [0 0 0] :normal [0 0 1] :height 10 :radius r}]))]
    {:bodies {:put (into {} (for [[id r] new :when (not= r (get old id))] [id (column r)]))
              :remove (set (remove #(contains? new %) (keys old)))}
     :instances {:put (:placements after {})
                 :remove (set (remove #(contains? (:placements after) %) (keys (:placements before))))}}))

(deftest stores-local-meshes-once-and-updates-instance-metadata
  (let [project (str (random-uuid))
        tally (atom 0)
        tessellate! kernel/tessellate!
        a {:body-id "group" :placement (placements 3) :order 0 :source-id "imported-rod"}
        b {:body-id "group" :placement (placements 11) :order 1}]
    (model/create-project! db/*model* project
      {:radii {"group" 2 "single" 2}
       :placements {"first" a "second" b "solo" {:body-id "single"}}})
    (with-redefs [kernel/tessellate! (fn [body tolerances]
                                     (swap! tally inc)
                                     (tessellate! body tolerances))]
      (with-open [scene (geometry/open-scene! db/*model* project update-scene)
                  _store (geometry/open-mesh-store! scene (.toPath *directory*) options)]
        (let [{:keys [revision bodies]} (manifest)
              [group single] bodies
              prototype (geometry/with-scene scene #(get-in % [:bodies "group"]))
              initial-file (io/file *directory* (:mesh group))
              buffer (doto (ByteBuffer/wrap (Files/readAllBytes (.toPath initial-file)))
                       (.order ByteOrder/LITTLE_ENDIAN))]
          (is (= 0 revision))
          (is (= ["group" "single"] (mapv :id bodies)))
          (is (= ["first" "second"] (:instanceIds group)))
          (is (= ["imported-rod" nil] (:sourceInstanceIds group)))
          (is (= "solo" (:entityId single)))
          (is (= [(placements 0)] (:instances single)))
          (is (= (:mesh group) (:mesh single)))
          (is (= 1 (count (.list (io/file *directory* "meshes")))))
          (is (= 2 @tally))
          (is (= "NCADMESH" (String. (.array buffer) 0 8 "US-ASCII")))
          (is (= [1 (:vertexCount group) (:triangleCount group)]
                 (mapv #(.getInt buffer (int %)) [8 16 20])))
          (is (pos? (:triangleCount group)))
          (db/edit! db/*model* project
                    #(assoc-in % [:placements "first"] (assoc a :order 2 :placement (placements 50))))
          (let [moved (first (:bodies (await-manifest 1)))]
            (is (= [(placements 11) (placements 50)] (:instances moved)))
            (is (= ["second" "first"] (:instanceIds moved)))
            (is (= (:mesh group) (:mesh moved)))
            (geometry/with-scene scene #(is (identical? prototype (get-in % [:bodies "group"]))))
            (is (= 2 @tally)))
          (db/edit! db/*model* project #(assoc-in % [:radii "group"] 4))
          (let [[wider same] (:bodies (await-manifest 2))]
            (is (not= (:mesh group) (:mesh wider)))
            (is (= (:mesh single) (:mesh same)))
            (is (= 3 @tally)))
          (db/edit! db/*model* project #(update % :placements dissoc "first" "second"))
          (is (= [single] (:bodies (await-manifest 3))))
          (db/edit! db/*model* project #(assoc-in % [:placements "again"] b))
          (is (= ["again"] (-> (await-manifest 4) :bodies first :instanceIds)))
          (is (= 3 @tally))
          (is (.exists initial-file)))))))

(deftest a-failed-mesh-export-keeps-the-published-manifest-and-retries
  (let [project (str (random-uuid))
        fail? (atom false)
        attempted (promise)
        log (StringWriter.)
        tessellate! kernel/tessellate!]
    (model/create-project! db/*model* project
      {:radii {"column" 2} :placements {"one" {:body-id "column"}}})
    (with-redefs [kernel/tessellate! (fn [body tolerances]
                                     (if @fail?
                                       (do
                                         (deliver attempted true)
                                         (throw (Exception. "triangulation failed")))
                                       (tessellate! body tolerances)))]
      (with-open [scene (geometry/open-scene! db/*model* project update-scene)
                  _store (geometry/open-mesh-store! scene *directory* options)]
        (let [initial (manifest)]
          (is (= ["one"] (-> initial :bodies first :instanceIds)))
          (reset! fail? true)
          (binding [*err* log]
            (db/edit! db/*model* project #(assoc-in % [:radii "column"] 4)))
          (is (= true (deref attempted 5000 nil)))
          (is (= initial (manifest)))
          (reset! fail? false)
          (db/edit! db/*model* project #(assoc % :retry true))
          (let [recovered (await-manifest 2)]
            (is (= 2 (:revision recovered)))
            (is (not= (-> initial :bodies first :mesh) (-> recovered :bodies first :mesh))))
          (is (re-find #"Cannot export CAD meshes triangulation failed" (str log))))))))

(deftest invalid-placements-are-rejected-before-publication
  (let [{:keys [scene show!]} (geometry/open-preview! update-scene)]
    (with-open [_ scene]
      (doseq [placement [(list 1 2) [1 2 3] (assoc (placements 0) 9 "x")
                         (assoc (placements 0) 9 ##NaN) (assoc (placements 0) 0 2)]]
        (is (thrown? Exception
              (show! {:revision 1 :document {:radii {"a" 2}
                                             :placements {"one" {:body-id "a" :placement placement}}}})))
        (is (nil? (geometry/with-scene scene :snapshot)))))
    (is (thrown-with-msg? Exception #"scene is closed"
          (geometry/open-mesh-store! scene *directory* options)))))

(deftest bounds-the-size-of-a-mesh-packet
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"maximum packet size"
        (wire/encode {:positions (double-array (* 8 1024 1024))
                      :indices (int-array 0) :vertex-count 0 :triangle-count 0}))))

(deftest preview-export-follows-the-selected-frame-and-reuses-an-unchanged-mesh
  (let [{:keys [scene show!]} (geometry/open-preview! update-scene)
        export! (geometry/mesh-exporter *directory* options)]
    (with-open [_ scene]
      (show! {:revision 1 :document {:radii {"column" 2} :placements {"one" {:body-id "column"}}}})
      (let [manifest (export! scene)]
        (is (= ["column"] (mapv :id (:bodies manifest))))
        (is (= manifest (export! scene)))
        (show! {:revision 0 :document {}})
        (is (= [] (:bodies (export! scene))))))))

(deftest rebuilding-a-scene-repairs-corrupt-packets
  (let [{:keys [scene show!]} (geometry/open-preview! update-scene)
        rebuild #((geometry/mesh-exporter *directory* options) scene)]
    (with-open [_ scene]
      (show! {:revision 1
              :document {:radii {"column" 2}
                         :placements {"one" {:body-id "column"}}}})
      (let [initial (rebuild)
            mesh-path (-> initial :bodies first :mesh)
            path (.toPath (io/file *directory* mesh-path))
            original (Files/readAllBytes path)
            modified (aclone original)]
        (is (geometry/cached-mesh-valid? *directory* mesh-path))
        (with-redefs-fn {#'mesh/hash-file (fn [_] (throw (IOException. "Packet was removed")))}
          #(is (false? (geometry/cached-mesh-valid? *directory* mesh-path))))
        (aset-byte modified (dec (alength modified))
                   (unchecked-byte (bit-xor 1 (aget modified (dec (alength modified))))))
        (doseq [damaged [(byte-array 0) modified]]
          (Files/write path damaged (make-array OpenOption 0))
          (is (= initial (rebuild)))
          (is (java.util.Arrays/equals ^bytes original ^bytes (Files/readAllBytes path))
              (str "Repair packet of " (alength damaged) " bytes")))))))

(deftest a-prototype-without-instances-is-tessellated-on-first-placement
  (let [{:keys [scene show!]} (geometry/open-preview! update-scene)
        export! (geometry/mesh-exporter *directory* options)
        doc {:radii {"column" 2}}
        files #(seq (.listFiles (io/file *directory* "meshes")))]
    (with-open [_ scene]
      (show! {:revision 0 :document doc})
      (is (empty? (:bodies (export! scene))))
      (is (empty? (files)))
      (show! {:revision 1 :document (assoc doc :placements {"first" {:body-id "column"}})})
      (is (= ["first"] (-> (export! scene) :bodies first :instanceIds)))
      (is (= 1 (count (files)))))))
