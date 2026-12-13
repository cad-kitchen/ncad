(ns ncad.cad-api.api-reference
  (:require [clojure.string :as str]
            [reitit.core :as reitit]))

(def ^:private tags
  [{:name "System" :description "Instance metrics and API discovery."}
   {:name "Projects" :description "Project documents, commands, history and settings."}
   {:name "Repositories" :description "Git sources and pinned project attachments."}
   {:name "Views and geometry" :description "Drawing views, instance groups, scenes and mesh files."}
   {:name "Reports" :description "Specifications and statistics produced by repository methods."}])

(def ^:private string-schema {:type "string"})
(def ^:private uuid {:type "string" :format "uuid"})
(def ^:private natural {:type "integer" :minimum 0})
(def ^:private object-schema {:type "object"})
(def ^:private nullable-object {:type ["object" "null"]})
(def ^:private https-token-schema
  {:type ["string" "null"]
   :maxLength 2048
   :writeOnly true
   :description "A read-only GitHub token for this HTTPS repository. Send null or an empty string to use anonymous access."})

(defn- object [required properties]
  (cond-> {:type "object" :properties properties}
    (seq required) (assoc :required required)))

(def ^:private nullable-size {:type ["integer" "null"] :minimum 0})
(def ^:private status-schema
  (object ["sampledAt" "database" "projects" "repositories" "attachedProjects" "jvm" "systemMemory"]
          {:sampledAt {:type "string" :format "date-time"} :database {:enum ["available" "unavailable"]}
           :projects natural :repositories nullable-size :attachedProjects natural
           :systemMemory {:type ["object" "null"] :properties {:totalBytes natural :freeBytes natural}}
           :jvm (object ["uptimeMs" "heapUsedBytes" "heapCommittedBytes" "heapMaxBytes"]
                        {:uptimeMs natural :heapUsedBytes natural :heapCommittedBytes natural :heapMaxBytes nullable-size})}))

(def ^:private guide-schema
  (object ["language" "openapi" "sections"]
          {:language {:const "en"} :openapi string-schema
           :sections {:type "array" :items (object ["id" "title" "text" "operations"]
                                                  {:id string-schema :title string-schema :text string-schema
                                                   :operations {:type "array" :items string-schema}
                                                   :example object-schema})}}))

(defn- query [key schema description]
  {:name key :in "query" :schema schema :description description})

(defn- save-settings [property schema]
  (object ["id" "expectedVersion" property] {"id" string-schema "expectedVersion" natural property schema}))

(def ^:private calculation {:buildId uuid :revision natural :historical {:type "boolean"} :name string-schema})
(def ^:private operations
  {:status ["System"
            {:get ["Read system status" "Workspace counts, PostgreSQL availability, system memory, JVM uptime and heap usage in bytes. Unavailable metrics are null." {:result status-schema}]}]
   :openapi ["System"
             {:get ["Read the OpenAPI definition" "The machine-readable contract for the public HTTP API."]}]
   :help ["System"
          {:get ["Read the system guide" "Structured help topics, examples and a link to the OpenAPI definition."
                  {:result guide-schema :query [(query "lang" {:enum ["en" "ru"]} "The guide is in English. The legacy ru value also returns English.")]}]}]
   :projects ["Projects"
              {:get ["List projects" "Project summaries with their current repository attachment."]
               :post ["Create a project" "Create an empty EDN document at revision zero."
                      {:status "201" :body (object ["name"] {:name {:type "string" :minLength 1 :maxLength 100}
                                                            :description {:type "string" :maxLength 500}})
                       :example {:name "Floor 1"}}]}]
   :project ["Projects"
             {:get ["Read a project" "Current revision, settings, build ID, capabilities and latest assembly error."
                    {:query [(query "prepare" {:type "string" :enum ["async"]} "Prepare the attached scene in the background.")]}]}]
   :tree ["Projects"
          {:get ["Read project data" "Returns revision and source. Source is the EDN document, including metadata."
                 {:query [(query "format" {:type "string" :enum ["pretty"]} "Format the returned EDN for reading.")]}]
           :post ["Replace project data" "Submit one EDN map against its current revision. A stale revision returns 409."
                  {:query [(query "format" {:type "string" :enum ["pretty"]} "Format the returned EDN for reading.")]
                   :body (object ["revision" "source"] {:revision natural :source string-schema})
                   :example {:revision 0 :source "{:height 200}"}}]}]
   :commands ["Projects"
              {:get ["Read the command journal" "Read the latest page, an earlier page, or a single command. Read its source from command.formSource. Structured edits are encoded as EDN text. Use at most one query parameter."
                     {:query [(query "before" natural "Return commands before this journal position.")
                              (query "id" uuid "Read one command by its ID.")]}]
               :post ["Apply a command" "Apply one Clojure function to the document. Returns revision and duplicate. Reuse transactionId when retrying the same edit."
                      {:body (object ["source"] {:source {:type "string" :description "One (fn [doc] ...) form, up to 8 KiB UTF-8."}
                                                 :expectedRevision natural :transactionId {:type "string" :minLength 1 :maxLength 128}})
                       :example {:source "(fn [doc] (assoc doc :height 200))" :expectedRevision 0 :transactionId "set-height-1"}}]}]
   :settings ["Projects"
              {:get ["Read project settings" "Effective scene and drawing settings with their version."]
               :post ["Save project settings" "Set the project defaults against the current settings version."
                      {:body (object ["expectedVersion" "settings"] {:expectedVersion natural :settings object-schema})}]}]
   :timeline ["Projects" {:get ["Read the timeline" "Project revisions with the originating commands and timestamps."]}]
   :stream ["Projects" {:get ["Subscribe to project changes" "A Datastar event stream carrying project and journal updates."
                              {:media "text/event-stream"}]}]
   :repositories ["Repositories"
                  {:get ["List repositories" "Registered Git sources and the commit last synchronized for each."]
                   :post ["Register a Git repository" "Fetch the selected Git source and register its application directory."
                          {:status "201"
                           :body (object ["name" "gitSource"]
                                         {:name string-schema
                                          :gitSource (object ["remote" "branch"] {:remote string-schema
                                                                                  :branch string-schema
                                                                                  :directory string-schema})
                                          :httpsToken https-token-schema})
                           :example {:name "Floor application"
                                     :gitSource {:remote "https://github.com/example/floor.git"
                                                 :branch "main"}}}]}]
   :repository ["Repositories" {:get ["Read repository sources" "Repository metadata and application source files from the pinned commit."]}]
   :sync ["Repositories" {:post ["Sync from Git" "Fetch the branch head. Existing project attachments keep their pinned commits."
                                 {:body (object [] {:httpsToken (update https-token-schema :description str " Omit it to keep the saved token.")})
                                  :example {}}]}]
   :attach ["Repositories" {:post ["Attach a repository" "Load one repository into the project. Supply commit to guard against a concurrent sync. Returns the new build and capabilities."
                                   {:body (object ["repositoryId"] {:repositoryId uuid :commit string-schema})}]}]
   :views ["Views and geometry"
           {:get ["List drawing views" "Saved projections and sections with versions."]
            :post ["Save or delete a drawing view" "Use expectedVersion 0 to create a named view, or send null for view to delete it."
                   {:body (save-settings "view" nullable-object)}]}]
   :scene-views ["Views and geometry"
                 {:get ["List saved 3D views" "Named camera, group, opacity and focus settings."]
                  :post ["Save or delete a 3D view" "Save a named camera and display settings, or send null for view to delete it."
                         {:body (save-settings "view" nullable-object)}]}]
   :focus-boxes ["Views and geometry"
                 {:get ["List section boxes" "Named 3D clipping boxes."]
                  :post ["Save or delete a section box" "Save the name and model-space min/max bounds, or send null for focusBox to delete it."
                         {:body (save-settings "focusBox" nullable-object)}]}]
   :groups ["Views and geometry"
            {:post ["Calculate instance groups" "Omit selector to list grouping methods. Supply a method selector to obtain group values and instance IDs."
                    {:body (object ["revision"] {:revision natural :buildId uuid :historical {:type "boolean"}
                                                 :selector (object ["source" "key"] {:source {:const "method"} :key string-schema})})
                     :example {:revision 0}}]}]
   :drawing ["Views and geometry"
             {:post ["Build a view or section" "Run a named view for a build and revision. Set request.format to data or webgl and historical to true for a past revision."
                     {:query [(query "scale" {:type "number" :exclusiveMinimum 0} "Paper scale denominator. Must agree with request.scale if both are supplied.")]
                      :body (object ["buildId" "revision" "request"]
                                    (assoc (dissoc calculation :name) :request object-schema))}]}]
   :scene ["Views and geometry" {:get ["Read the scene manifest" "Latest published mesh revision with body meshes, transforms and instance IDs."]}]
   :mesh ["Views and geometry" {:get ["Download a mesh" "Binary mesh packet referenced by the scene manifest."
                                      {:media "application/vnd.ncad.mesh"}]}]
   :history ["Views and geometry" {:get ["Build a historical scene" "Mesh manifest for this build at the requested model revision."]}]
   :specifications ["Reports"
                    {:get ["List specifications" "Returns the build ID and the names of registered specifications."]
                     :post ["Calculate a specification" "Run the named repository method and return its table for this revision."
                            {:body (object ["buildId" "revision" "name"] calculation)}]}]
   :statistics ["Reports" {:post ["Calculate charts" "Run a repository dashboard and return its chart series. Omitting name selects the first registered dashboard."
                                  {:body (object ["buildId" "revision"] calculation)}]}]})

(defn- operation [path route method tag]
  (let [[summary description {:keys [status media query body example result]}] (get-in operations [route 1 method])
        media (or media "application/json")
        params (for [[_ key] (re-seq #"\{(\w+)\}" path)]
                 {:in "path" :name key :required true
                  :schema (case key "revision" natural "mesh" {:type "string" :pattern "^[a-f0-9]{64}\\.ncadmesh$"} uuid)})]
    (when-not summary
      (throw (ex-info "Public route has no API documentation" {:path path :method method})))
    (cond-> {:operationId (str (name route) "-" (name method)) :tags [tag] :summary summary :description description
             :responses {(or status "200")
                         {:description description :content {media {:schema (case media
                                                               "text/event-stream" string-schema
                                                               "application/vnd.ncad.mesh" {:type "string" :format "binary"}
                                                               (or result object-schema))}}}
                         "default" {:$ref "#/components/responses/Error"}}}
      (or (seq params) (seq query)) (assoc :parameters (into (vec params) query))
      body (assoc :requestBody {:required true :content {"application/json" (cond-> {:schema body} (some? example) (assoc :example example))}})
      (and (= method :post) (not (#{:groups :drawing :specifications :statistics} route)))
      (assoc :security [{:writeToken []} {}]))))

(defn openapi [router]
  {:openapi "3.1.0" :info {:title "nCAD HTTP API" :version "1"}
   :tags tags :servers [{:url "/"}] :security []
   :externalDocs {:description "nCAD system guide" :url "/help"}
   :components {:securitySchemes {:writeToken {:type "http" :scheme "bearer"
                                               :description "Required for writes on LAN or when NCAD_WRITE_TOKEN is configured. LAN writes are disabled without a configured token."}}
                :responses {:Error {:description "Request failed. Inspect error.code and error.message."
                                    :content {"application/json" {:schema (object ["error"] {:error (object ["code" "message"] {:code string-schema :message string-schema})})}}}}}
   :paths (into (sorted-map)
                (for [[raw data] (reitit/routes router) :when (str/starts-with? raw "/api/")
                      :let [path (str/replace raw #":([\w-]+)" "{$1}")
                            route (:name data)
                            tag (first (operations route))]]
                  [path (into (sorted-map)
                              (for [m [:get :post :put :patch :delete :head :options :trace] :when (contains? data m)]
                                [m (operation path route m tag)]))]))})
