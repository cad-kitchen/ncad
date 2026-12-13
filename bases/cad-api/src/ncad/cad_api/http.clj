(ns ncad.cad-api.http
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [malli.core :as m]
            [reitit.ring :as ring]
            [ncad.cad-api.api-reference :as reference]
            [ncad.cad-api.dashboard :as dashboard]
            [ncad.cad-api.help :as help]
            [ncad.cad-api.error :as error]
            [ncad.cad-api.ui.sse :as sse]
            [ncad.cad-api.ui.pages :as pages]
            [ncad.cad-api.ui.system :as system-ui]
            [ncad.cad-api.ui.repository :as repository-ui]
            [ncad.cad-api.ui.project.journal :as journal]
            [ncad.cad-api.ui.project.settings :as settings-ui]
            [ncad.cad-api.ui.project.specifications :as specs]
            [ncad.cad-api.data-editor :as editor]
            [ncad.cad-api.groups :as groups]
            [ncad.cad-api.builds :as builds]
            [ncad.cad-api.repositories :as repos]
            [ncad.cad-api.project-settings :as settings]
            [ncad.cad-api.projects :as projects]
            [ncad.cad-drawing.interface :as drawing]
            [ncad.git :as git]
            [ncad.project.document :as document])
  (:import [java.security MessageDigest]
           [java.io File PushbackReader StringReader]
           [java.net InetAddress]
           [java.nio ByteBuffer]
           [java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets]))

(set! *warn-on-reflection* true)

(def ^:private body-limit (* 600 1024))

(defn tree-request-limit []
  ;; A JSON string can encode one source byte as a six-byte Unicode escape.
  (min (dec Integer/MAX_VALUE) (+ 1024 (* 6 document/*max-document-bytes*))))

(def ^:private assets
  {"/app.css" ["app.css" "text/css"]
   "/brand.png" ["brand.png" "image/png"]
   "/fonts/geist-regular.ttf" ["fonts/geist-regular.ttf" "font/ttf"]
   "/fonts/geist-medium.ttf" ["fonts/geist-medium.ttf" "font/ttf"]
   "/fonts/geist-semibold.ttf" ["fonts/geist-semibold.ttf" "font/ttf"]
   "/app.mjs" ["app.mjs" "text/javascript"]
   "/datastar.js" ["datastar.js" "text/javascript"]
   "/chart-LICENSE.txt" ["vendor/chart-LICENSE.txt" "text/plain"]
   "/datastar-LICENSE.txt" ["datastar-LICENSE.txt" "text/plain"]
   "/codemirror-LICENSE.txt" ["vendor/codemirror-LICENSE.txt" "text/plain"]
   "/three-LICENSE.txt" ["vendor/three-LICENSE.txt" "text/plain"]
   "/workspace.css" ["workspace.css" "text/css"]})

(def ^:private drawing-font-assets
  (into {} (map (fn [file] [(str "/fonts/" file) [file "font/ttf" "ncad/cad_drawing/fonts/"]]))
        (vals drawing/font-files)))

(def ^:private modules
  #{"data-draft.mjs"
    "drawing-viewer.mjs"
    "editor-preferences.mjs"
    "editor.mjs"
    "groups.mjs"
    "i18n.mjs"
    "journal.mjs"
    "loading.mjs"
    "mesh-client.mjs"
    "project-panes.mjs"
    "project.mjs"
    "repositories.mjs"
    "scene-focus.mjs"
    "scene-views.mjs"
    "specifications.mjs"
    "statistics.mjs"
    "system.mjs"
    "vendor/chart.mjs"
    "vendor/codemirror.mjs"
    "vendor/three.mjs"
    "view-cube.mjs"
    "view-region.mjs"
    "viewer-camera.mjs"
    "viewer-clip.mjs"
    "viewer-picking.mjs"
    "viewer-scene.mjs"
    "viewer.mjs"
    "views.mjs"
    "workspace.mjs"})

(defn- utf8 ^bytes [^String text] (.getBytes text StandardCharsets/UTF_8))
(defn- response [status media body]
  {:status status :headers {"Content-Type" media} :body body})

(defn- qualified-name [value]
  (if (keyword? value) (subs (str value) 1) (str value)))

(defn- json-text [data]
  ;; data.json skips :value-fn for vector elements, including Hiccup tags.
  (json/write-str (if (vector? (:drawing data))
                    (walk/postwalk #(if (qualified-keyword? %) (qualified-name %) %) data)
                    data)
                  :escape-unicode false :key-fn qualified-name
                  :value-fn (fn [_ value] (if (keyword? value) (qualified-name value) value))))

(defn- json-response [status data]
  (response status "application/json; charset=utf-8" (utf8 (json-text data))))

(defn- limit-reader-depth! [^String text format]
  ;; Bound recursive reader work before decoding. EDN also allows comments and character literals.
  (let [edn? (= :edn format)]
    (loop [i 0 depth 0 state :data]
      (when (< i (.length text))
        (let [c (.charAt text i)]
          (cond
            (= :comment state) (recur (inc i) depth (if (#{\newline \return} c) :data :comment))
            (and (= c \\) (or (= state :string) edn?)) (recur (+ i 2) depth state)
            (= c \") (recur (inc i) depth (if (= state :string) :data :string))
            (= state :string) (recur (inc i) depth state)
            (and edn? (= c \;)) (recur (inc i) depth :comment)
            (or (#{\{ \[} c) (and edn? (= c \())) (if (< depth 129)
                                                     (recur (inc i) (inc depth) state)
                                                     (if edn?
                                                       (error/fail! 422 :invalid-document "EDN nesting exceeds the document limit.")
                                                       (error/fail! 400 :invalid-json "JSON nesting exceeds the request limit.")))
            :else (recur (inc i) (if (or (#{\} \]} c) (and edn? (= c \)))) (max 0 (dec depth)) depth) state)))))))

(defn- read-json!
  ([request] (read-json! request body-limit))
  ([request limit]
   (let [media (some-> (get-in request [:headers "content-type"])
                       (str/split #";" 2) first str/trim str/lower-case)]
     (when-not (= media "application/json")
       (error/fail! 415 :unsupported-media-type "Expected application/json.")))
   (let [bytes (if-let [^java.io.InputStream body (:body request)] (.readNBytes body (inc limit)) (byte-array 0))]
     (when (> (alength bytes) limit)
       (error/fail! 413 :request-too-large "The request body is too large."))
     (let [text (try
                  (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                                  (.onMalformedInput CodingErrorAction/REPORT)
                                  (.onUnmappableCharacter CodingErrorAction/REPORT))
                                (ByteBuffer/wrap bytes)))
                  (catch CharacterCodingException _
                    (error/fail! 400 :invalid-utf8 "Expected UTF-8 text.")))
           _ (limit-reader-depth! text :json)
           data (try
                  (json/read-str text :key-fn keyword :extra-data-fn json/on-extra-throw)
                  (catch Exception _
                    (error/fail! 400 :invalid-json "Expected a JSON object.")))]
       (when-not (map? data)
         (error/fail! 400 :invalid-json "Expected a JSON object."))
       data))))

(defn- drawing-input [request query]
  (let [input (read-json! request)]
    (if (nil? query)
      input
      (let [scale (some->> (re-matches #"scale=([^&]+)" query) second parse-double)
            body-scale (get-in input [:request :scale])]
        (when-not (and scale (or (nil? body-scale) (and (number? body-scale) (== scale body-scale))))
          (error/fail! 422 :invalid-view-scale "Supply one numeric drawing scale."))
        (when-not (map? (:request input))
          (error/fail! 422 :invalid-drawing-request "Provide drawing settings as an object."))
        (assoc-in input [:request :scale] scale)))))

(defn- resource-response [[file media prefix]]
  (with-open [stream (io/input-stream (io/resource (str (or prefix "ncad/cad_api/web/") file)))]
    (response 200 (if (str/starts-with? media "text/") (str media "; charset=utf-8") media)
              (.readAllBytes stream))))

(defn- with-source [{:keys [command]
                     :as record}]
  (if-let [form (:form command)]
    (assoc record :command
           (if (string? form)
             (assoc command :formSource form)
             (-> command
                 (dissoc :form)
                 (assoc :formSource (document/edn-source form)))))
    record))

(defn- project-settings [store {:keys [id settings-cache]}]
  (or @settings-cache
      (locking settings-cache
        (or @settings-cache (reset! settings-cache (update (settings/project-settings store id)
                                                           :settings settings/effective))))))

(defn- write-project-settings! [store project {:keys [expectedVersion settings] :as input}]
  (when-not (and (= #{:expectedVersion :settings} (set (keys input))) (nat-int? expectedVersion))
    (error/fail! 422 :invalid-project-settings "Provide project settings and their version."))
  (let [cache (:settings-cache project)
        saved (locking cache
                (reset! cache (settings/write-project-settings! store (:id project) expectedVersion
                                                                   (settings/effective settings))))]
    (projects/wake! project)
    saved))

(defn- project-detail [service project async?]
  (let [problem (try (if async? (builds/warm! service project) (builds/ensure! service project)) nil
                     (catch clojure.lang.ExceptionInfo error (ex-message error)))
        build (builds/status service project)]
    (assoc (projects/describe project) :build build :assemblyError (or problem (get-in build [:failure :message]))
           :settings (project-settings (:store service) project))))

(defn- project-document [{:keys [project query-string]}]
  (let [{:keys [document revision]} (projects/project-data project)]
    {:revision revision :source (if (= "format=pretty" query-string)
                                  (document/editor-source document)
                                  (document/document-source document))}))

(defn- submit-command! [project {:keys [source transactionId expectedRevision] :as input}]
  (when-not (and (every? #{:source :transactionId :expectedRevision} (keys input))
                 (string? source) (not (str/blank? source))
                 (or (not (contains? input :transactionId))
                     (and (string? transactionId) (not (str/blank? transactionId)) (<= (count transactionId) 128)))
                 (or (not (contains? input :expectedRevision)) (nat-int? expectedRevision)))
    (error/fail! 422 :invalid-command "Provide source and optionally a transactionId and a nonnegative expectedRevision."))
  (when (> (count (utf8 source)) 8192)
    (error/fail! 413 :command-too-large "Command source exceeds 8 KiB."))
  (let [options (cond-> {} transactionId (assoc :transaction-id transactionId)
                           expectedRevision (assoc :base-revision expectedRevision))
        {:keys [revision duplicate?]} (projects/submit-edit! project options source)]
    {:revision revision :duplicate duplicate?}))

(defn- submit-document! [{:keys [project] :as request} {:keys [source revision]}]
  (when-not (and (string? source) (integer? revision) (not (neg? revision)))
    (error/fail! 422 :invalid-document "Provide the EDN tree and its project revision."))
  (when (> (alength (utf8 source)) document/*max-document-bytes*)
    (error/fail! 413 :document-too-large "The EDN source exceeds the project document limit."))
  (limit-reader-depth! source :edn)
  (let [document (try
                   (with-open [reader (PushbackReader. (StringReader. source))]
                     (let [end (Object.)
                           document (edn/read {:eof end} reader)]
                       (when-not (identical? end (edn/read {:eof end} reader))
                         (error/fail! 422 :invalid-document "Expected a single EDN document."))
                       (document/check-size! document)
                       (document/check-document! document)
                       document))
                   (catch StackOverflowError _
                     (error/fail! 422 :invalid-document "EDN nesting exceeds the document limit."))
                   (catch Exception error
                     (if (= :document-too-large (:code (ex-data error)))
                       (throw error)
                       (error/fail! 422 :invalid-document (ex-message error)))))
        current (projects/project-data project)]
    (when-not (= revision (:revision current))
      (error/fail! 409 :revision-conflict "The tree has changed. Open the current revision."))
    (when-not (projects/try-project! project revision (editor/command-form (:document current) document))
      (error/fail! 409 :revision-conflict "The tree has changed. Open the current revision."))
    (project-document request)))

(defn- write-view! [store project {:keys [id expectedVersion view] :as command}]
  (when-not (and (= #{:id :expectedVersion :view} (set (keys command))) (string? id) (nat-int? expectedVersion)
                 (if (settings/default-view-ids id)
                   (and (nil? view) (zero? expectedVersion))
                   (and (parse-uuid id) (or (map? view) (and (nil? view) (pos? expectedVersion))))))
    (error/fail! 422 :invalid-view "Supply a view ID and its saved version."))
  (when (some? view)
    (when-not (and (settings/saved-view? view) (<= 1 (count (str/trim (:name view))) 100)
                   (or (map? (:plane view))
                       (= "top" (:mode view))
                       (and (= "section" (:mode view)) (get-in view [:section :line]))))
      (error/fail! 422 :invalid-view "Name the view and specify a plane, window or section line."))
    (settings/drawing-request {} view)
    (groups/validate-filters! (get view :filters [])))
  (settings/write-view! store (:id project) command))

(def ^:private finite-number [:fn #(and (number? %) (Double/isFinite (double %)))])
(def ^:private model-point [:tuple finite-number finite-number finite-number])
(def ^:private display-name [:and [:string {:min 1 :max 100}] [:fn (complement str/blank?)]])
(def ^:private model-box
  [:and [:map {:closed true} [:min model-point] [:max model-point]]
   [:fn (fn [{:keys [min max]}]
          (every? (fn [[low high]] (and (< low high) (Double/isFinite (- (double high) (double low)))))
                  (map vector min max)))]])

(def ^:private scene-view?
  (let [finite finite-number
        positive [:and finite pos?]
        alpha [:and finite [:fn #(<= 0 % 1)]]
        group-value [:maybe :string]
        vec2 [:tuple finite finite]]
    (m/validator
     [:map {:closed true}
      [:name display-name]
      [:camera [:map {:closed true} [:yaw finite] [:pitch [:and finite [:fn #(<= (- (/ Math/PI 2)) % (/ Math/PI 2))]]]
                [:pan vec2] [:center model-point] [:span positive] [:zoom [:and finite [:fn #(<= 0.01 % 1000)]]]
                [:orbitDepth finite] [:projection [:enum "ortho" "perspective"]] [:orbitMode [:enum "cursor" "screen"]] [:wireframe :boolean]]]
      [:groups [:map {:closed true}
                [:field [:maybe [:tuple [:enum "method"] :string]]]
                [:only :boolean] [:values [:vector group-value]]
                [:colors [:vector [:tuple group-value [:re #"^#[0-9a-fA-F]{6}$"]]]]
                [:opacity [:vector [:tuple group-value alpha]]]]]
      [:objects [:vector [:tuple :string alpha]]]
      [:focus {:optional true} model-box]])))

(defn- write-scene-view! [store project {:keys [id expectedVersion view] :as command}]
  (when-not (and (string? id) (parse-uuid id) (nat-int? expectedVersion) (contains? command :view)
                 (if (nil? view) (pos? expectedVersion) (scene-view? view)))
    (error/fail! 422 :invalid-scene-view "Supply a named 3D view with its camera, grouping and saved version."))
  (assoc (settings/write-view! store (:id project) (assoc command :id (str "scene:" id))) :id id))

(def ^:private focus-box?
  (m/validator [:map {:closed true} [:name display-name] [:box model-box]]))

(defn- write-focus-box! [store project {:keys [id expectedVersion focusBox] :as command}]
  (when-not (and (= #{:id :expectedVersion :focusBox} (set (keys command)))
                 (string? id) (parse-uuid id) (nat-int? expectedVersion)
                 (if (nil? focusBox) (pos? expectedVersion) (focus-box? focusBox)))
    (error/fail! 422 :invalid-focus-box "Supply a named section box with valid bounds and its saved version."))
  (settings/write-focus-box! store (:id project)
                                 (cond-> command focusBox (update-in [:focusBox :name] str/trim))))

(defn- not-found! [& _]
  (error/fail! 404 :not-found "The requested resource was not found."))

(defn- id-param [request key]
  (let [id (get-in request [:path-params key])]
    (if (and (= 36 (count id)) (parse-uuid id)) id (not-found!))))

(defn- build-file [{:keys [service project path-params] :as request}]
  (let [mesh (:mesh path-params)]
    (when (and mesh (not (re-matches #"[a-f0-9]{64}\.ncadmesh" mesh))) (not-found!))
    (builds/with-build service project (id-param request :build)
      (fn [{:keys [directory ready]}]
        (when (and (nil? mesh) (nil? (:meshRevision @ready)))
          (error/fail! 404 :asset-unavailable "There is no published scene for this build."))
        (let [^File file (io/file directory (if mesh (str "meshes/" mesh) "scene.json"))]
          (when-not (.isFile file)
            (error/fail! 404 :asset-unavailable "The build file was not found."))
          (if mesh
            ;; Open the file while the build is leased. http-kit can send this
            ;; buffer even if a reattach retires the directory immediately after.
            (assoc-in (response 200 "application/vnd.ncad.mesh" (org.httpkit.HttpUtils/readAll file))
                      [:headers "Cache-Control"] "private, max-age=31536000, immutable")
            (response 200 "application/json; charset=utf-8" (java.nio.file.Files/readAllBytes (.toPath file)))))))))

(defn- project-list [{:keys [projects service]}]
  (mapv #(assoc % :build (builds/status service (get @projects (:projectId %))))
        (projects/list-projects projects)))

(defn- api-project [{:keys [service project query-string]}]
  (json-response 200 (project-detail service project (= "prepare=async" query-string))))

(defn- commands [{:keys [project query-string]}]
  (let [id (some->> query-string (re-matches #"id=([0-9a-f-]{36})") second)
        before (some->> query-string (re-matches #"before=(\d+)") second parse-long)]
    (when (and query-string (nil? id) (nil? before))
      (error/fail! 400 :invalid-query "The before parameter must be an integer."))
    (json-response 200 (if id
                         (with-source (projects/command-detail project id))
                         (update (projects/history project before) :commands #(mapv with-source %))))))

(defn- project-stream [send!]
  (fn [{:keys [service project] :as request}]
    (sse/subscribe
     request (:updates project)
     (fn []
       (let [{summary :project history :history} (projects/snapshot project)
             build (builds/status service project)]
         {:project (assoc summary :build build :assemblyError (get-in build [:failure :message])
                          :settings (project-settings (:store service) project))
          :history (projects/history-summary history)}))
     send!)))

(defn- add-project [handler]
  (fn [{:keys [projects] :as request}]
    (handler (assoc request :project (projects/find-project projects (id-param request :id))))))

(defn- project-api []
  ["/api/projects/:id" {:middleware [add-project]}
   ["" {:name :project :get api-project}]
   ["/tree" {:name :tree :get #(json-response 200 (project-document %))
             :post #(json-response 200 (submit-document! % (read-json! % (tree-request-limit))))}]
   ["/commands" {:name :commands :get commands
                 :post #(json-response 200 (submit-command! (:project %) (read-json! %)))}]
   ["/settings" {:name :settings :get #(json-response 200 (project-settings (:store %) (:project %)))
                 :post #(json-response 200 (write-project-settings! (:store %) (:project %) (read-json! %)))}]
   ["/views" {:name :views :get #(json-response 200 (settings/views (:store %) (:id (:project %))))
              :post #(json-response 200 (write-view! (:store %) (:project %) (read-json! %)))}]
   ["/scene-views" {:name :scene-views :get #(json-response 200 {:views (settings/scene-views (:store %) (:id (:project %)))})
                    :post #(json-response 200 (write-scene-view! (:store %) (:project %) (read-json! %)))}]
   ["/focus-boxes" {:name :focus-boxes :get #(json-response 200 {:boxes (settings/focus-boxes (:store %) (:id (:project %)))})
                    :post #(json-response 200 (write-focus-box! (:store %) (:project %) (read-json! %)))}]
   ["/repository" {:name :attach :post #(json-response 200 (builds/attach! (:service %) (:project %) (read-json! %)))}]
   ["/groups" {:name :groups :post #(json-response 200 (builds/groups! (:service %) (:project %) (read-json! %)))}]
   ["/drawing" {:name :drawing :post #(json-response 200 (builds/draw! (:service %) (:project %) (drawing-input % (:query-string %))))}]
   ["/specifications" {:name :specifications :get #(json-response 200 (builds/specification-names (:service %) (:project %)))
                       :post #(json-response 200 (builds/specifications! (:service %) (:project %) (read-json! %)))}]
   ["/statistics" {:name :statistics :post #(json-response 200 (builds/statistics! (:service %) (:project %) (read-json! %)))}]
   ["/timeline" {:name :timeline :get (fn [{:keys [project query-string]}]
                        (when query-string (error/fail! 400 :invalid-query "Read historical geometry from the project's build."))
                        (json-response 200 (projects/timeline project)))}]
   ["/stream" {:name :stream :get (project-stream (fn [stream _ snapshot] (sse/signals! stream snapshot)))}]
   ["/builds/:build"
    ["/scene" {:name :scene :get build-file}]
    ["/meshes/:mesh" {:name :mesh :get build-file}]
    ["/history/:revision"
     {:name :history :get (fn [{:keys [project service path-params] :as request}]
             (let [revision (parse-long (:revision path-params))]
               (when-not (nat-int? revision) (not-found!))
               (json-response 200 (builds/historical-scene! service project (id-param request :build) revision))))}]]])

(defn- repositories-page [{:keys [store query-string]}]
  (if-let [[_ id] (and query-string (re-matches #"id=([0-9a-f-]{36})" query-string))]
    {:status 302 :headers {"Location" (str "/repositories/" id)} :body ""}
    (pages/repositories (repos/list-repositories store))))

(def ^:private image-types
  {"png" "image/png" "jpg" "image/jpeg" "jpeg" "image/jpeg" "gif" "image/gif"
   "webp" "image/webp" "avif" "image/avif"})

(defn- repository-page [{:keys [store query-string headers] :as request} image?]
  (let [id (id-param request :repo)
        repo (repos/repository store id)
        config (repos/git-config store repo)
        source (assoc (:git repo) :directory "")
        entries (git/entries config source)
        file (if (nil? query-string)
               (repository-ui/default-file (keys entries))
               (when-let [[_ encoded] (re-matches #"file=([^&]*)" query-string)]
                 (try (java.net.URLDecoder/decode ^String encoded StandardCharsets/UTF_8)
                      (catch IllegalArgumentException _ nil))))
        entry (get entries file)
        image-type (some->> file (re-find #"(?i)\.([a-z0-9]+)$") second str/lower-case image-types)]
    (when (and (or query-string image?) (not entry)) (not-found!))
    (if image?
      (if-let [bytes (when image-type (git/blob config source entry))]
        {:status 200 :headers {"Content-Type" image-type} :body (java.io.ByteArrayInputStream. bytes)}
        (not-found!))
      (let [content (cond
                      (nil? entry) {:message "No files in this repository."}
                      (not (:regular? entry)) {:message "Preview is unavailable for this Git entry."}
                      (not (git/readable? entry)) {:message "This file exceeds the 2 MiB preview limit."}
                      image-type {:image? true}
                      :else (let [text (git/text-content (git/blob config source entry))]
                              (if (and text (not (str/includes? text "\u0000")))
                                {:source text}
                                {:message "Binary file. Preview unavailable."})))]
        (if (= (get headers "x-ncad-preview") (:commit source))
          (pages/fragment (repository-ui/preview id file content))
          (pages/repository repo (keys entries) file content))))))

(defn- journal-page [{:keys [project query-string]}]
  (let [[_ direction pos] (re-matches #"(before|after)=(\d+)" (or query-string ""))
        position (some-> pos parse-long)]
    (when-not position (error/fail! 400 :invalid-query "Expected a journal position."))
    (pages/fragment
     (journal/rows (:id project)
                   (if (= "before" direction)
                     (projects/history project position)
                     (projects/newer-commands project position))))))

(defn- routes []
  (let [index #(pages/projects (project-list %))]
    [["/" {:get #(system-ui/dashboard (dashboard/status %))}]
     ["/dashboard" {:get #(system-ui/dashboard (dashboard/status %))}]
     ["/api" {:get #(system-ui/api (:api-reference %))}]
     ["/help" {:get #(system-ui/help (help/guide) (:api-reference %))}]
     ["/ui/dashboard" {:get #(pages/fragment (system-ui/dashboard-metrics (dashboard/status %)))}]
     ["/api/status" {:name :status :get #(json-response 200 (dashboard/status %))}]
     ["/api/openapi.json" {:name :openapi :get #(json-response 200 (:api-reference %))}]
     ["/api/help" {:name :help
                   :get (fn [{:keys [query-string]}]
                          (when-not (contains? #{nil "lang=en" "lang=ru"} query-string)
                            (error/fail! 400 :invalid-language "The guide is available in English (en)."))
                          (assoc-in (json-response 200 (help/guide)) [:headers "Content-Language"] "en"))}]
     ["/settings" {:get (fn [_] (pages/general-settings))}]
     ["/projects" {:get index}]
     ["/projects/new" {:conflicting true :get (fn [_] (pages/new-project))}]
     ["/projects/:id"
      {:conflicting true :middleware [add-project]
       :get (fn [{:keys [service project]}]
              (pages/project (project-detail service project true) (projects/history project nil)))}]
     ["/repositories" {:get repositories-page}]
     ["/repositories/:repo" {:get #(repository-page % false)}]
     ["/repositories/:repo/image" {:get #(repository-page % true)}]
     ["/ui/projects/:id" {:middleware [add-project]}
      ["/stream" {:get (project-stream pages/update!)}]
      ["/settings" {:get (fn [{:keys [service project store]}]
                           (pages/fragment (settings-ui/forms (builds/status service project)
                                                              (repos/list-repositories store)
                                                              (project-settings store project))))}]
      ["/journal" {:get journal-page}]
      ["/journal/:command"
       {:get (fn [{:keys [project] :as request}]
               (let [record (projects/command-detail project (id-param request :command))
                     detail (journal/detail (with-source record))]
                 (sse/response request #(sse/elements! % detail))))}]
      ["/specifications" {:post #(pages/fragment (specs/sheet (builds/specifications! (:service %) (:project %) (read-json! %))))}]]
     ["/api/projects"
      {:name :projects :get #(json-response 200 {:projects (project-list %)})
       :post (fn [{:keys [session] :as request}]
               (let [{:keys [name] :as input} (read-json! request)]
                 (when-not (string? name) (error/fail! 422 :invalid-name "Enter a project name."))
                 (json-response 201 (projects/describe (projects/create! session input)))))}]
     (project-api)
     ["/api/repositories"
      ["" {:name :repositories :get #(json-response 200 {:repositories (repos/list-repositories (:store %))})
           :post #(json-response 201 (repos/create-repository! (:store %) (read-json! %)))}]
      ["/:repo" {:name :repository :get (fn [{:keys [store] :as request}]
                        (let [repo (repos/repository store (id-param request :repo))]
                          (json-response 200 (assoc repo :sources (repos/sources store repo)))))}]
      ["/:repo/sync" {:name :sync
                      :post (fn [{:keys [store]
                                  :as request}]
                              (json-response 200 (repos/sync-git! store (id-param request :repo) (read-json! request))))}]]]))

(defn- asset [{:keys [request-method uri]}]
  (if-let [file (when (= :get request-method)
                  (or (get assets uri) (get drawing-font-assets uri)
                      (when-let [module (modules (subs uri 1))] [module "text/javascript"])))]
    (resource-response file)
    (not-found!)))

(def ^:private app-router (ring/router (routes)))
(def ^:private api-reference (reference/openapi app-router))
(def ^:private router (ring/ring-handler app-router asset))

(defn- authorize! [{:keys [require-token? write-token]} ^InetAddress address port request]
  (let [{:strs [host origin authorization]} (:headers request)]
    (when-not (or (= host (str (.getHostAddress address) ":" port))
                  (and (.isLoopbackAddress address) (= host (str "localhost:" port))))
      (error/fail! 403 :invalid-host "Open the viewer using this server's address."))
    (when (and origin (not= origin (str "http://" host)))
      (error/fail! 403 :invalid-origin "Open the viewer using this server's address."))
    (when (and require-token? (= :post (:request-method request))
               (not (re-matches #"/(?:api|ui)/projects/[^/]+/(?:drawing|groups|statistics|specifications)" (:uri request))))
      (when-not write-token
        (error/fail! 403 :read-only "Writes are disabled. Configure NCAD_WRITE_TOKEN on the server."))
      (when-not (and authorization (MessageDigest/isEqual (utf8 (str "Bearer " write-token)) (utf8 authorization)))
        (error/fail! 401 :write-token-required "A write token is required.")))))

(defn- secure-response [{:keys [style-nonce] :as result}]
  (update result :headers
          #(merge {"Cache-Control" "no-store" "X-Content-Type-Options" "nosniff"
                   "Content-Security-Policy"
                   (str "default-src 'self'; script-src 'self' 'unsafe-eval'; style-src 'self'"
                        (when style-nonce (str " 'nonce-" style-nonce "'"))
                        "; img-src 'self' blob:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'")}
                  %)))

(defn handle [{:keys [projects service] :as session} address port request]
  (secure-response
   (try
     (authorize! session address port request)
     (router (assoc request :api-reference api-reference :session session :projects projects :service service :store (:store service)))
     (catch Exception e
       (let [{:keys [status code] :or {status 500 code :internal-error}} (ex-data e)]
         (when (= 500 status) (.printStackTrace e System/err))
         (json-response status {:error {:code code :message (if (= status 500) "Internal server error." (ex-message e))}}))))))
