(ns ncad.cad-api.viewer-test
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [com.stuartsierra.component :as component]
            [clojure.test :refer [deftest is use-fixtures]]
            [ncad.cad-api.http :as routes]
            [reitit.core :as reitit]
            [ncad.cad-api.data-editor :as editor]
            [ncad.cad-api.core :as api]
            [ncad.git :as git]
            [ncad.cache-maintenance :as cache]
            [ncad.cad-api.program :as program]
            [ncad.cad-api.repositories :as repos]
            [ncad.cad-api.builds :as builds]
            [ncad.cad-api.projects :as projects]
            [ncad.cad-geometry.interface :as geometry]
            [ncad.project.document :as document]
            [ncad.project :as model]
            [ncad.cad-model.test-postgres :as db]
            [ncad.cad-api.project-repl :as project-repl])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(use-fixtures :once db/with-postgres)

(def ^:dynamic *mesh-dir* nil)
(use-fixtures :each
  (fn [test]
    (let [dir (.toFile (Files/createTempDirectory "ncad-test-mesh-" (make-array FileAttribute 0)))]
      (try (binding [*mesh-dir* dir] (test))
           (finally (run! #(Files/deleteIfExists (.toPath ^java.io.File %)) (reverse (file-seq dir))))))))

(defn- config [] (assoc (db/config) :mesh-root *mesh-dir* :git-config {:root (io/file *mesh-dir* "git") :allow-local? true}))


(defn- http-client [client service]
  (fn [path & [body]]
    (let [request (HttpRequest/newBuilder (URI/create (str "http://127.0.0.1:" (:port service) path)))
          _ (when body
              (.header request "Content-Type" "application/json")
              (.POST request (HttpRequest$BodyPublishers/ofString (json/write-str body))))
          result (.send ^HttpClient client (.build request) (HttpResponse$BodyHandlers/ofByteArray))
          content (.body result)
          type (.orElse (.firstValue (.headers result) "Content-Type") "")]
      {:status (.statusCode result)
       :headers (.map (.headers result))
       :body (if (str/starts-with? type "application/json")
               (json/read-str (String. ^bytes content "UTF-8") :key-fn keyword)
               content)})))

(deftest viewer-rejects-wildcard-and-public-bind-addresses
  (doseq [host ["0.0.0.0" "::" "203.0.113.1"]]
    (is (thrown-with-msg? IllegalArgumentException #"Set NCAD_HTTP_BIND"
                          (api/start! 0 {:bind-address host})))))

(defn- git-source! [folder source]
  (let [root (io/file *mesh-dir* folder)
        src (io/file root "project/src/example")
        git (fn [& args]
              (let [{:keys [exit out err]} (apply shell/sh "git" (concat args [:dir root]))]
                (when-not (zero? exit) (throw (ex-info err {:args args})))
                (str/trim out)))]
    (.mkdirs src)
    (when-not (.exists (io/file root ".git"))
      (git "init" "-q" "-b" "main")
      (git "config" "user.email" "test@example.test")
      (git "config" "user.name" "Test fixture"))
    (spit (io/file root "project/deps.edn") "{:paths [\"src\"] :aliases {:ncad/app {:ns-default example.core}}}")
    (spit (io/file src "core.clj") source)
    (spit (io/file root "README.MD") "# Example guide\n\n[Example source](project/src/example/core.clj)")
    (with-open [out (io/output-stream (io/file root "Preview 1.png"))]
      (.write out (.decode (java.util.Base64/getDecoder)
                           "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/aN8AAAAASUVORK5CYII=")))
    (git "add" ".")
    (git "commit" "-qm" "fixture")
    {:remote (str (.toUri (.toPath root))) :branch "main" :directory "project"}))

(def ^:private app-source
  "(ns example.core (:require [ncad.geometry :as g] [ncad.kernel :as k] [ncad.drawing :as d]
                               [ncad.specification :as s] [ncad.statistics :as stats]))
   (defmethod g/update-scene :default [{:keys [after]}]
     (if (:fail after) (throw (ex-info \"bad model\" {}))
       {:bodies {:put {\"p\" (k/make-entity [:cylinder {:center [0 0 0] :normal [0 0 1]
                                                        :radius 2 :height (or (:height after) 5)}])}}
        :instances {:put {\"i\" {:body-id \"p\"}}}}))
   (defmethod g/make-groups \"Items\" [_ {:keys [document]}]
     [{:value (str (or (:drawing/group (meta (first (:tree document)))) :initial)) :ids [\"i\"]}])
   (defmethod d/make-view \"top\" [_ {:keys [targets]}] [:drawing {:items (count targets)}])
   (defmethod s/make-specification \"Volume\" [_ snapshot] {:cells [[(:revision snapshot) (g/volume \"p\")]]})
   (defmethod stats/make-dashboard \"Totals\" [_ snapshot]
     [{:id \"n\" :type :bar :title \"Totals\" :labels [\"A\"]
       :series [{:label \"Count\" :values [(:revision snapshot)]}]}])")

(defn- example! [{:keys [session]}]
  (let [project (projects/create! session {:name "Example"})
        service (:service session)
        repo (repos/create-repository! (:store service)
                                        {:name "Example" :gitSource (git-source! "fixture" app-source)})]
    (projects/submit-edit! project {} "(fn [d] (assoc d :types [{:thickness 320}]))")
    (projects/submit-edit! project {} "(fn [d] (assoc d :tree [[:slab {:id \"i\"}]]))")
    (builds/attach! service project (select-keys repo [:repositoryId]))
    project))

(deftest github-https-token-is-private-and-replaceable
  (with-open [client (HttpClient/newHttpClient)]
    (let [service (api/start! 0 (config))
          call (http-client client service)
          source {:remote "https://github.com/example/private.git"
                  :branch "main"}
          expected-token (atom "old-test-token")
          source-tokens (atom [])
          commit (apply str (repeat 40 "a"))
          register (fn [token] (call "/api/repositories" {:name "Private"
                                                          :gitSource source
                                                          :httpsToken token}))]
      (try
        (with-redefs [git/fetch! (fn [config input]
                                   (let [source (git/validate config input)]
                                     (when-not (= @expected-token (:https-token config))
                                       (throw (ex-info "Could not read the Git branch." {:status 422
                                                                                         :code :git-read-failed})))
                                     (assoc source :commit commit)))
                      git/files (fn [config _ _]
                                  (swap! source-tokens conj (:https-token config))
                                  {"deps.edn" "{}"})]
          (is (= 422 (:status (register "bad-test-token"))))
          (is (= "invalid-git-token-remote"
                 (get-in (call "/api/repositories" {:name "Other host"
                                                    :gitSource (assoc source :remote "https://gitlab.com/example/private.git")
                                                    :httpsToken @expected-token})
                         [:body :error :code])))
          (is (= "invalid-git-token" (get-in (register "bad\ntest-token") [:body :error :code])))
          (is (empty? (get-in (call "/api/repositories") [:body :repositories])))
          (let [{:keys [status body]} (register @expected-token)
                repo-url (str "/api/repositories/" (:repositoryId body))
                sync-url (str repo-url "/sync")]
            (is (= 201 status))
            (when (= 201 status)
              (is (= {:name "Private"
                      :repositoryId (:repositoryId body)
                      :git (assoc source :commit commit :directory "")}
                     body))
              (is (= [body] (get-in (call "/api/repositories") [:body :repositories])))
              (is (= {"deps.edn" "{}"} (update-keys (get-in (call repo-url) [:body :sources]) name)))
              (is (= "old-test-token" (peek @source-tokens)))
              (is (= 422 (:status (call sync-url {:httpsToken "bad-test-token"}))))
              (is (= 200 (:status (call sync-url {}))))
              (reset! expected-token "new-test-token")
              (is (= body (:body (call sync-url {:httpsToken @expected-token}))))
              (is (= 200 (:status (call sync-url {}))))
              (is (not (str/includes? (pr-str (call repo-url)) @expected-token)))
              (is (= "new-test-token" (peek @source-tokens))))))
        (finally (api/stop! service))))))

(deftest incomplete-scene-program-cannot-replace-a-working-build
  (with-open [client (HttpClient/newHttpClient)]
    (let [service (api/start! 0 (config))
          call (http-client client service)]
      (try
        (let [project-id (:id (example! service))
              url (str "/api/projects/" project-id)
              build (get-in (call url) [:body :build])]
          (is (= 2 (:meshRevision build)))
          (doseq [[provided missing] [[:initial :update] [:update :initial]]]
            (let [source (str/replace app-source "update-scene :default" (str "update-scene " provided))
                  repo-name (name provided)
                  registered (call "/api/repositories" {:name repo-name
                                                        :gitSource (git-source! repo-name source)})
                  attached (call (str url "/repository") (select-keys (:body registered) [:repositoryId]))]
              (is (= 201 (:status registered)))
              (is (= 422 (:status attached)) (str "Program implements only " provided))
              (is (= "invalid-program" (get-in attached [:body :error :code])))
              (is (str/includes? (get-in attached [:body :error :message] "") (str missing)))
              (is (= (:buildId build) (get-in (call url) [:body :build :buildId]))))))
        (finally (api/stop! service))))))

(deftest incremental-scene-and-volume-match-a-fresh-build
  (let [explicit-methods (str (str/replace app-source "update-scene :default" "update-scene :initial")
                              "\n(defmethod g/update-scene :update [{:keys [before after] :as change}]
                                  (if (= (:height before) (:height after))
                                    {}
                                    (g/update-scene (assoc change :kind :initial))))")
        initial {:revision 1
                 :document {:height 5}}
        edited {:revision 3
                :document {:height 10}}
        labeled (-> edited (assoc :revision 4) (assoc-in [:document :label] "Cylinder"))]
    (doseq [source [app-source explicit-methods]]
      (let [files {"deps.edn" "{:paths [\"src\"] :aliases {:ncad/app {:ns-default example.core}}}"
                   "src/example/core.clj" source}
            render (fn [frames]
                     (let [program (program/load! files *mesh-dir*)]
                       (try
                         (mapv (fn [frame]
                                 (let [scene (program/invoke! program {:op :sync
                                                                       :frame frame})
                                       report (program/invoke! program {:op :specifications
                                                                        :name "Volume"
                                                                        :frame frame})]
                                   {:revision (:revision scene)
                                    :mesh (get-in scene [:bodies 0 :mesh])
                                    :volume (get-in report [:table :cells 0 1])}))
                               frames)
                         (finally (program/close! program)))))
            [before after renamed restored] (render [initial edited labeled initial])]
        (is (= 3 (:revision after)))
        (is (not= (:mesh before) (:mesh after)))
        (is (< (abs (- (* 40 Math/PI) (:volume after))) 1e-9))
        (is (= [after] (render [edited])))
        (is (= (assoc after :revision 4) renamed))
        (is (= before restored))))))

(deftest pinned-git-attachment-is-atomic-and-recoverable
  (let [config (config)]
    (with-open [client (HttpClient/newHttpClient)]
      (let [service (api/start! 0 config)
            call (http-client client service)
            [url link] (try
              (let [id (get-in (call "/api/projects" {:name "Any map"}) [:body :projectId])
                    url (str "/api/projects/" id)
                    tree #(get (call (str url "/tree")) :body)
                    build #(get-in (call url) [:body :build])
                    before (db/records config)
                    remote (git-source! "remote" app-source)
                    register #(call "/api/repositories" {:name "App" :gitSource %})
                    repo (:body (register remote))
                    repo-url (str "/api/repositories/" (:repositoryId repo))
                    attach #(call (str url "/repository") %)
                    target (select-keys repo [:repositoryId])
                    link (:body (attach target))
                    request {:buildId (:buildId link) :revision 0}
                    run #(call (str url "/" %1) (merge request %2))]
                (is (= {} (edn/read-string (:source (tree)))))
                (is (= 0 (:meshRevision link)))
                (is (= ["Totals"] (get-in link [:capabilities :dashboards])))
                (is (= app-source (get-in (call repo-url) [:body :sources (keyword "src/example/core.clj")])))
                (is (= 404 (:status (call repo-url {:sources {}}))))
                (doseq [bad [(assoc remote :remote "https://192.168.88.1/repo")
                             (assoc remote :remote "https://password@github.com/team/repo.git")
                             (assoc remote :branch "main:other") (assoc remote :directory "../project")]]
                  (is (= 422 (:status (register bad)))))
                (is (= 422 (:status (attach {:repositoryId ["a" "b"]}))))
                (is (= 422 (:status (attach (assoc target :repositories [])))))
                (is (= 409 (:status (attach (assoc target :commit "outdated")))))
                (is (= 0.0 (get-in (run "statistics" {:name "Totals"}) [:body :charts 0 :series 0 :values 0])))
                (is (= 404 (:status (run "specifications" {:name "Missing"}))))
                (is (= "Items" (get-in (run "groups" {}) [:body :fields 0 :key])))
                (doseq [[include n] [[[] 0] [[":initial"] 1]]]
                  (let [request {:format "data" :filters [{:source "method" :key "Items" :include include}]
                                 :window {:x -20 :y -20 :width 40 :height 40 :top 10 :depth 20}}]
                    (is (= n (get-in (run "drawing" {:request request}) [:body :drawing 1 :items])))))
                (doseq [bad ["(ns example.core) (require 'java.io)"
                             (str app-source "\n(defmethod g/update-scene :default [_] (throw (ex-info \"broken\" {})))")]]
                  (git-source! "remote" bad)
                  (is (= 200 (:status (call (str repo-url "/sync") {}))))
                  (is (= link (build)))
                  (is (= 422 (:status (attach target))))
                  (is (= link (build)))
                  (is (= 200 (:status (run "specifications" {:name "Volume"})))))
                (is (= before (db/records config)))
                (is (= 1 (get-in (call (str url "/commands") {:source "(fn [d] (assoc d :height 9))"}) [:body :revision])))
                (let [vol #(get-in (run "specifications" {:name "Volume" :revision %}) [:body :table :cells 0 1])]
                  (is (< (vol 0) (vol 1)))
                  (is (= (vol 0) (vol 0))))
                (let [scene (str url "/builds/" (:buildId link) "/history/")]
                  (is (= [1 0 1] (mapv #(get-in (call (str scene %)) [:body :revision]) [1 0 1]))))
                [url link])
              (finally (api/stop! service)))]
        ;; Restart offline, despite a newer broken branch tip in the catalogue.
        (is (.renameTo (io/file *mesh-dir* "remote") (io/file *mesh-dir* "offline")))
        (let [service (api/start! 0 config)
              call (http-client client service)]
          (try
            (is (= (:buildId link) (get-in (call url) [:body :build :buildId])))
            (is (= 1 (get-in (call url) [:body :build :meshRevision])))
            (let [new-source "(ns example.core (:require [ncad.specification :as s]))
                              (defmethod s/make-specification \"Only\" [_ s] {:cells [[(:revision s)]]})"
                  repo (:body (call "/api/repositories" {:name "Only" :gitSource (git-source! "other" new-source)}))
                  before (db/records config)
                  attached (:body (call (str url "/repository") (select-keys repo [:repositoryId])))
                  request {:revision 1 :name "Only" :buildId (:buildId attached)}]
              (is (= {:geometry false :views [] :groups [] :specifications ["Only"] :dashboards []}
                     (:capabilities attached)))
              (is (= [[1]] (get-in (call (str url "/specifications") request) [:body :table :cells])))
              (is (= 409 (:status (call (str url "/specifications") (assoc request :buildId (:buildId link))))))
              (is (= before (db/records config)))
              (is (= 1 (count (repos/attachments (get-in service [:session :service :store]))))))
            (finally (api/stop! service))))))))

(deftest multiple-section-boxes-are-project-local-and-survive-server-restart
  (let [config (config)
        name-a "At the opening"
        a {:name name-a :box {:min [10 20 -15] :max [110 220 140]}}
        b {:name "The far bay" :box {:min [200 200 -9] :max [500 700 340]}}
        id-a (str (random-uuid)), id-b (str (random-uuid))
        edit (assoc-in a [:box :max 2] 75)]
    (with-open [client (HttpClient/newHttpClient)]
      (let [service (api/start! 0 config)
            call (http-client client service)
            [url other]
            (try
              (let [create #(str "/api/projects/" (get-in (call "/api/projects" {:name %}) [:body :projectId]))
                    url (create "With section boxes"), other (create "Without section boxes")
                    endpoint (str url "/focus-boxes")
                    put (fn [id version value] (call endpoint {:id id :expectedVersion version :focusBox value}))]
                (is (= 200 (:status (put id-a 0 a))))
                (is (= 200 (:status (put id-b 0 b))))
                (is (= 422 (:status (put id-a 1 (assoc-in a [:box :max 0] 10)))))
                (is (= 409 (:status (put id-a 0 edit))))
                (is (= 200 (:status (put id-a 1 edit))))
                (is (empty? (get-in (call (str other "/focus-boxes")) [:body :boxes])))
                (is (empty? (get-in (call (str url "/scene-views")) [:body :views])))
                (is (= 0 (get-in (call (str url "/tree")) [:body :revision])))
                [url other])
              (finally (api/stop! service)))
            restarted (api/start! 0 config)
            again (http-client client restarted)]
        (try
          (let [endpoint (str url "/focus-boxes")]
            (is (= [{:id id-a :version 2 :focusBox edit} {:id id-b :version 1 :focusBox b}]
                   (get-in (again endpoint) [:body :boxes])))
            (is (= 200 (:status (again endpoint {:id id-a :expectedVersion 2 :focusBox nil}))))
            (is (= [id-b] (mapv :id (get-in (again endpoint) [:body :boxes]))))
            (is (empty? (get-in (again (str other "/focus-boxes")) [:body :boxes]))))
          (finally (api/stop! restarted)))))))

(deftest project-defaults-persist-and-drawing-overrides-take-precedence
  (let [config (config)
        settings {:scene {:model-color "#b45533" :background-color "#d9e8ef" :opacity 0.75}
                  :drawing {:style "asme" :scale 50 :show-boundary true
                            :paper-style {:font-family "PT Sans" :text-width-factor 0.8}}}]
    (with-open [client (HttpClient/newHttpClient)]
      (let [service (api/start! 0 config)
            url (str "/api/projects/" (:id (example! service)))
            run (http-client client service)
            {:keys [revision build]} (:body (run url))
            endpoint (str url "/settings")
            save #(run endpoint {:settings %1 :expectedVersion %2})]
        (try
          (is (= 0 (get-in (run endpoint) [:body :version])))
          (is (= 422 (:status (save (assoc-in settings [:scene :opacity] 2) 0))))
          (is (= 422 (:status (save (assoc-in settings [:scene :model-color] "bad#b45533") 0))))
          (is (= 422 (:status (save (assoc-in settings [:drawing :paper-style :font-family] "Unknown") 0))))
          (is (= 1 (get-in (save settings 0) [:body :version])))
          (is (= 409 (:status (save settings 0))))
          (let [updated (:body (run url))
                request {:format "data" :window {:x 0 :y 0 :top 400 :width 6000 :height 4000 :depth 400}}
                draw #(get-in (run (str url "/drawing") {:revision revision :buildId (:buildId build)
                                                         :request (merge request %)}) [:body :view])
                inherited (draw {})
                override (draw {:style "gost" :scale nil :paper-style {:text-height-mm 3.5}})]
            (is (= revision (:revision updated)))
            (is (= (:buildId build) (get-in updated [:build :buildId])))
            (is (= (:scene settings) (get-in updated [:settings :settings :scene])))
            (is (= "asme" (:style inherited)))
            (is (== 50 (:scale inherited)))
            (is (= "PT Sans" (get-in inherited [:paper-style :font-family])))
            (is (= "gost" (:style override)))
            (is (== 135 (/ (:width-mm override) (:scale override))))
            (is (= 3.5 (get-in override [:paper-style :text-height-mm])))
            (is (= 0.8 (get-in override [:paper-style :text-width-factor]))))
          (finally (api/stop! service)))
        (let [restarted (api/start! 0 config)]
          (try
            (let [persisted (:body ((http-client client restarted) endpoint))]
              (is (= 1 (:version persisted)))
              (is (= (:scene settings) (get-in persisted [:settings :scene])))
              (is (= "asme" (get-in persisted [:settings :drawing :style]))))
            (finally (api/stop! restarted))))))))

(deftest journal-round-trips-structured-edits-before-and-after-restart
  (let [config (config)
        document {:letter \x
                  :limit ##Inf
                  :unknown ##NaN
                  :id 12
                  "id" 24
                  :tagged (with-meta [:slab] {:drawing/group :bottom})}]
    (with-open [client (HttpClient/newHttpClient)]
      (let [print-form (fn [form] (binding [*print-meta* true] (pr-str form)))
            check-journal (fn [service endpoint command-id expected-source]
                            (let [call (http-client client service)
                                  page (call endpoint)
                                  detail (call (str endpoint "?id=" command-id))
                                  entry (first (get-in page [:body :commands]))]
                              (is (= [200 200] (mapv :status [page detail])))
                              (is (= command-id (:command-id entry)))
                              (doseq [record [entry (:body detail)]]
                                (is (not (contains? (:command record) :form)))
                                (is (= expected-source
                                       (some-> (get-in record [:command :formSource])
                                               edn/read-string print-form))))))
            service (api/start! 0 config)
            [endpoint command-id expected-source]
            (try
              (let [call (http-client client service)
                    project (projects/create! (:session service) {:name "EDN journal"})
                    url (str "/api/projects/" (:id project))
                    endpoint (str url "/commands")]
                (is (= 200 (:status (call (str url "/tree")
                                          {:source (document/edn-source document)
                                           :revision 0}))))
                (let [{:keys [command-id command]} (first (:commands (projects/history project nil)))
                      expected-source (print-form (:form command))]
                  (check-journal service endpoint command-id expected-source)
                  [endpoint command-id expected-source]))
              (finally (api/stop! service)))
            restarted (api/start! 0 config)]
        (try
          (check-journal restarted endpoint command-id expected-source)
          (finally (api/stop! restarted)))))))

(deftest http-tree-functions-commit-against-the-latest-document
  (let [config (config)
        change {:source "(fn [doc] (update-in doc [:types 0 :thickness] + 20))"
                :transactionId "raise-thickness" :expectedRevision 2}]
    (with-open [client (HttpClient/newHttpClient)]
      (let [service (api/start! 0 config)
            url (str "/api/projects/" (:id (example! service)))
            commands (str url "/commands")
            run (http-client client service)
            read-doc #(edn/read-string (get-in (run (str url "/tree")) [:body :source]))]
        (try
          (is (= {:revision 3 :duplicate false} (:body (run commands change))))
          (is (= {:revision 3 :duplicate true} (:body (run commands change))))
          (is (= 409 (:status (run commands (assoc change :source "(fn [x] x)")))))
          (is (= 409 (:status (run commands (dissoc change :transactionId)))))
          (let [calls (mapv (fn [_] (future (run commands (select-keys change [:source])))) (range 2))]
            (is (= #{4 5} (set (map #(get-in @% [:body :revision]) calls)))))
          (is (== 380 (get-in (read-doc) [:types 0 :thickness])))
          (let [source "(fn [d] (assoc d :tree (mapv (fn [n] (if (= :slab (first n)) (vary-meta n assoc :sheet/id :bottom) n)) (:tree d))))"]
            (is (= 6 (get-in (run commands {:source source}) [:body :revision])))
            (is (= :bottom (:sheet/id (meta (get-in (read-doc) [:tree 0])))))
            (is (= source (get-in (run commands) [:body :commands 0 :command :formSource]))))
          (doseq [source ["(fn [x] (inc)" "(fn [x y] x)" "(fn [x] (println x))"
                          "(fn [x] x) (fn [x] x)" "(fn [x] [])"
                          "(fn [x] (filterv :id nil))"]]
            (is (= 422 (:status (run commands {:source source}))) source))
          (is (= 413 (:status (run commands {:source (apply str (repeat 8200 "x"))}))))
          (is (= 422 (:status (run commands {:source "(fn [x] x)" :expectedRevision -1}))))
          (is (= 6 (get-in (run commands {:source "(fn [x] x)"}) [:body :revision])))
          (finally (api/stop! service)))
        (let [restarted (api/start! 0 config)
              run (http-client client restarted)]
          (try
            (is (= {:revision 3 :duplicate true} (:body (run commands change))))
            (let [tree (:body (run (str url "/tree")))]
              (is (= 6 (:revision tree)))
              (is (== 380 (get-in (edn/read-string (:source tree)) [:types 0 :thickness]))))
            (finally (api/stop! restarted))))))))

(deftest a-slow-command-does-not-block-another-project-or-run-twice
  (let [running (api/start! 0 (config))
        session (:session running)
        started (promise)
        resume (promise)
        attempts (atom 0)
        original @#'projects/prepare-command
        slow "(fn [d] (update d :types conj {:id \"slow\"}))"]
    (try
      (let [a (projects/create! session {:name "Concurrent"})
            b (projects/create! session {:name "Concurrent"})]
        (with-redefs [projects/prepare-command
                      (fn [project options source before after]
                        (when (= slow source)
                          (swap! attempts inc)
                          (deliver started true)
                          (deref resume 10000 nil))
                        (original project options source before after))]
          (let [first-write (future (projects/submit-edit! a {:transaction-id "x"} slow))]
            (try
              (is (true? (deref started 3000 false)))
              (let [other (future (projects/submit-edit! b {:transaction-id "x"}
                                                         "(fn [d] (update d :types conj {:id \"other\"}))"))]
                (is (= 1 (:revision (deref other 3000 nil)))))
              (finally (deliver resume true)))
            (is (= 1 (:revision (deref first-write 3000 nil))))
            (is (:duplicate? (projects/submit-edit! a {:transaction-id "x"} slow)))
            (is (= 1 @attempts))
            (is (= 1 (count (:commands (projects/history a nil))))))))
      (finally (deliver resume true) (api/stop! running)))))

(deftest tree-metadata-survives-the-editor-repl-and-server-restart
  (let [config (config)
        doc-from #(edn/read-string (get-in % [:body :source]))
        note {:drawing/group :bottom :label (list 'quote 'slab)}
        metadata-at #(meta (get-in % [:tree 0]))]
    (with-open [client (HttpClient/newHttpClient)]
      (let [service (api/start! 0 config)
            project (example! service)
            id (:id project)
            url (str "/api/projects/" id "/tree")
            run (http-client client service)
            tree (project-repl/project-ref project)]
        (try
          (let [base (run url)
                initial (doc-from base)
                revision (get-in base [:body :revision])
                proposed (update-in initial [:tree 0] with-meta note)
                saved (run url {:revision revision :source (document/edn-source proposed)})]
            (is (= 200 (:status saved)))
            (is (= (inc revision) (get-in saved [:body :revision])))
            (let [groups-url (str "/api/projects/" id "/groups")
                  query (fn [rev & [selector]] (run groups-url {:revision rev :selector selector}))
                  key {:source "method" :key "Items" :label "Items"}
                  rev (inc revision)]
              (is (some #{key} (get-in (query rev) [:body :fields])))
              (is (= [{:value ":bottom" :ids [(get-in initial [:tree 0 1 :id])]}]
                     (get-in (query rev key) [:body :groups])))
              (is (= ":initial" (get-in (query revision key) [:body :groups 0 :value])))
              (is (= 404 (:status (query (+ rev 100) key))))
              (is (= 422 (:status (query rev (assoc key :source "bad"))))))
            (is (= note (metadata-at (doc-from saved)) (metadata-at (doc-from (run url)))))
            (is (= (inc revision) (get-in (run url (:body saved)) [:body :revision])))
            (swap! tree update-in [:tree 0 1] with-meta {:position "P1"})
            (is (= (+ 2 revision) (:revision (project-repl/snapshot tree))))
            (is (= {:position "P1"} (meta (get-in (doc-from (run url)) [:tree 0 1]))))
            (swap! tree update-in [:tree 0] with-meta nil)
            (is (nil? (metadata-at (doc-from (run url))))))
          (finally (api/stop! service)))
        (let [restarted (api/start! 0 config)]
          (try
            (let [response ((http-client client restarted) url)
                  document (doc-from response)
                  revision (get-in response [:body :revision])
                  prior (projects/revision-snapshot (projects/find-project (:projects (:session restarted)) id) (dec revision))]
              (is (= 5 revision))
              (is (nil? (metadata-at document)))
              (is (= {:position "P1"} (meta (get-in document [:tree 0 1]))))
              (is (= note (metadata-at (:document prior)))))
            (finally (api/stop! restarted))))))))

(defn- add-node [document id kind data]
  (-> (merge {:types [] :tree []} document)
      (update :types conj (assoc data :id id))
      (update :tree conj [kind {:id id :type-id id}])))

(defn- encoded-edit [project edit]
  (let [document (:document (projects/project-data project))]
    (editor/command-form document (edit document))))

(defn- error-code [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))

(deftest a-replayable-transaction-splits-one-rod-and-survives-restart
  (let [config (config)
        [original-id left-id right-id] (repeatedly 3 #(str (random-uuid)))
        rod {:type :monolith/rebar :diameter 10 :length 700}
        left (assoc rod :id left-id :length 300)
        right (assoc rod :id right-id :length 400)
        as-type #(assoc (dissoc % :type) :tag :monolith/rebar-type)
        options {:transaction-id "split-rod" :base-revision 1}
        running (api/start! 0 config)
        session (:session running)
        {:keys [id data history project-list form no-op]}
        (try
          (let [{:keys [id] :as project} (projects/create! session {:name "Reinforcement"})
                initial-form (encoded-edit project #(add-node % original-id :monolith/rebar (dissoc rod :type)))]
            (is (= 1 (:revision (projects/submit-edit! project {} initial-form))))
            (let [form (encoded-edit project
                                     #(-> %
                                          (update :types conj (as-type left) (as-type right))
                                          (assoc :tree [[:monolith/rebar {:id left-id :type-id left-id}]
                                                        [:monolith/rebar {:id right-id :type-id right-id}]])))
                  {:keys [revision event duplicate?]} (projects/submit-edit! project options form)
                  no-op (encoded-edit project identity)
                  invalid-edn (encoded-edit project #(update % :types conj {:id :bad :value (Object.)}))]
              (is (= 2 revision))
              (is (false? duplicate?))
              (is (= [1 2] ((juxt :base-revision :revision) event)))
              (is (= :revision-conflict
                     (error-code #(projects/submit-edit! project {:base-revision 1} no-op))))
              (is (= :invalid-edit (error-code #(projects/submit-edit! project {} '(fn [_] [])))))
              (is (= {:revision 2 :event nil :duplicate? false}
                     (projects/submit-edit! project {:transaction-id "no-op"} no-op)))
              (is (= :invalid-edn (error-code #(projects/submit-edit! project {} invalid-edn))))
              (is (= [left-id right-id] (mapv (comp :id second) (get-in (projects/project-data project) [:document :tree]))))
              (is (= [1 2] (mapv :revision (:steps (projects/timeline project)))))
              {:id id :data (projects/project-data project) :form form :no-op no-op
               :history (filterv #(= :applied (:status %)) (:commands (projects/history project nil)))
               :project-list (projects/list-projects (:projects session))}))
          (finally (api/stop! running)))
        records (db/records config)
        sources (into [] (comp (map :entry) (filter #(= id (:project-id %))) (map :source)) records)
        other (db/start-model (db/config))
        replayed (try
                   (model/create-project! other id {})
                   (run! #(model/transact! other id %) sources)
                   (model/snapshot other id)
                   (finally (db/stop-model! other)))]
    (is (= (select-keys data [:revision :document]) replayed))
    (let [running (api/start! 0 config)
          restored (:session running)]
      (try
        (let [again (projects/find-project (:projects restored) id)]
          (is (= records (db/records config)))
          (is (= project-list (projects/list-projects (:projects restored))))
          (is (= data (projects/project-data again)))
          (is (= history (:commands (projects/history again nil))))
          (is (= [2 true] ((juxt :revision :duplicate?) (projects/submit-edit! again options form))))
          (is (= {:revision 2 :event nil :duplicate? true}
                 (projects/submit-edit! again {:transaction-id "no-op"} no-op)))
          (is (= :transaction-id-conflict
                 (error-code #(projects/submit-edit! again (assoc options :base-revision 2) form))))
          (is (= 2 (count (get-in (projects/project-data again) [:document :tree])))))
        (finally (api/stop! running))))))

(deftest journal-keeps-positions-and-retry-keys-across-restarts
  (let [config (config)
        first-edit "(fn [d] (assoc d :n 1))"
        increment "(fn [d] (update d :n inc))"
        noop "(fn [d] d)"
        running (api/start! 0 config)
        session (:session running)
        {:keys [id] :as project} (projects/create! session {:name "History"})
        command-id (try
                     (projects/submit-edit! project {:transaction-id "first"} first-edit)
                     (projects/submit-edit! project {:transaction-id "unchanged"} noop)
                     (:command-id (last (:commands (projects/history project nil))))
                     (finally (api/stop! running)))]
    (let [running (api/start! 0 config)
          session (:session running)
          project (projects/find-project (:projects session) id)]
      (try
        (is (:duplicate? (projects/submit-edit! project {:transaction-id "first"} first-edit)))
        (is (:duplicate? (projects/submit-edit! project {:transaction-id "unchanged"} noop)))
        (dotimes [_ 31] (projects/submit-edit! project {} increment))
        (finally (api/stop! running))))
    (let [running (api/start! 0 config)
        session (:session running)
          project (projects/find-project (:projects session) id)]
      (try
        (let [page (projects/history project nil)
              previous (projects/history project (:nextBefore page))]
          (is (= (range 33 3 -1) (map :position (:commands page))))
          (is (= [3 2 1] (mapv :position (:commands previous))))
          (is (nil? (:nextBefore previous)))
          (is (= first-edit (get-in (projects/command-detail project command-id) [:command :form])))
          (is (= 32 (count (get-in (projects/timeline project) [:steps]))))
          (is (= 32 (get-in (projects/project-data project) [:document :n]))))
        (finally (api/stop! running))))))

(deftest a-custom-project-document-survives-restart
  (let [config (config)
        id (str (random-uuid))
        body-id (str (random-uuid))
        plate {:id body-id :type :plate :contour [[0 0] [30 0] [30 40] [0 40]] :thickness 12}
        document {:parts {body-id plate}}
        cad (db/start-model config)]
    (try
      (model/create-project! cad id {:parts {}})
      (is (= {:document document :revision 1}
             (db/edit! cad id #(assoc-in % [:parts body-id] plate))))
      (finally (db/stop-model! cad)))
    (let [running (api/start! 0 config)
          restored (:session running)]
      (try
        (let [project (projects/find-project (:projects restored) id)
              form (encoded-edit project #(assoc % :label "Plate"))]
          (is (= {:document document :revision 1} (model/snapshot (:model restored) id)))
          (is (= [1] (mapv :revision (:steps (projects/timeline project)))))
          (is (= 2 (:revision (projects/submit-edit! project {:base-revision 1} form))))
          (is (= {:document (assoc document :label "Plate") :revision 2} (model/snapshot (:model restored) id)))
          (is (= 1 (count (:commands (projects/history project nil))))))
        (finally (api/stop! running))))))

(deftest component-restart-reopens-the-model-and-its-projects
  (let [system (component/start (api/system 0 (config)))
        session (get-in system [:http :session])
        {:keys [id]} (projects/create! session {:name "Restart"})
        stopped (do
                  (is (identical? (:cad-model system) (:model session)))
                  (try (model/transact! (:model session) id "(fn [_] {:n 1})")
                       (catch Throwable e (component/stop system) (throw e)))
                  (component/stop system))
        running (component/start stopped)]
    (try
      (let [session (get-in running [:http :session])
            project (projects/find-project (:projects session) id)]
        (is (= {:revision 1 :document {:n 1}} (projects/project-data project)))
        (is (= 2 (:revision (projects/submit-edit! project {} "(fn [d] (update d :n inc))")))))
      (finally (component/stop running)))))

(deftest direct-model-edits-appear-in-the-viewer-and-timeline
  (let [config (config)
        running (api/start! 0 config)
        session (:session running)
        {:keys [id] :as project} (projects/create! session {:name "Direct edits"})
        inspect (fn [project]
                  (is (= {:revision 3 :document {:n 3}} (projects/project-data project)))
                  (is (= [[1 nil] [2 1] [3 nil]]
                         (mapv (juxt :revision :position) (:steps (projects/timeline project)))))
                  (is (= [nil 2] (mapv #(get-in % [:outcome :event :revision])
                                       (:commands (projects/history project nil))))))]
    (try
      (let [notification @(:updates project)]
        (model/transact! (:model session) id "(fn [_] {:n 1})")
        (is (= true (deref notification 1000 false))))
      (projects/submit-edit! project {} "(fn [d] (update d :n inc))")
      (projects/submit-edit! project {} "(fn [d] d)")
      (model/transact! (:model session) id "(fn [d] (update d :n inc))")
      (inspect project)
      (finally (api/stop! running)))
    (let [restored (api/start! 0 config)]
      (try (inspect (projects/find-project (get-in restored [:session :projects]) id))
           (finally (api/stop! restored))))))

(deftest rejected-input-and-command-errors-leave-the-project-writable
  (let [service (api/start! 0 (config))]
    (try
      (with-open [client (HttpClient/newHttpClient)]
        (let [call (http-client client service)
              url (str "/api/projects/" (:id (example! service)))
              tree (str url "/tree")
              commands (str url "/commands")
              original (:body (call tree))
              doc (edn/read-string (:source original))
              nested (nth (iterate vector 1) 129)]
          (is (= 422 (:status (call tree (assoc original :source (pr-str (assoc doc :types [nested])))))))
          (is (= original (:body (call tree))))
          (with-redefs [projects/prepare-command (fn [& _] (throw (AssertionError. "injected command failure")))]
            (is (= 500 (:status (call commands {:source "(fn [d] d)"})))))
          (let [command {:source "(fn [d] (update d :types conj {:id \"unused\"}))" :transactionId "durable"}]
            (is (= 3 (get-in (call commands command) [:body :revision])))
            (is (= {:revision 3 :duplicate true} (:body (call commands command))))
            (is (= 3 (get-in (call tree) [:body :revision]))))
          (is (not (contains? (:body (call url)) :pendingCommandCount)))))
      (finally (api/stop! service)))))

(deftest large-data-editor-round-trip
  (let [service (api/start! 0 (config))]
    (try
      (with-open [client (HttpClient/newHttpClient)]
        (let [call (http-client client service)
              url (str "/api/projects/" (get-in (call "/api/projects" {:name "Large data"}) [:body :projectId]))
              tree (str url "/tree")
              source (pr-str {:notes (.repeat "éøü" 180000) :count 1})
              revision (get-in (call tree) [:body :revision])]
          (is (= 200 (:status (call tree {:source source :revision revision}))))
          (let [saved (:body (call tree))
                updated (assoc (edn/read-string (:source saved)) :count 2)
                result (call tree (assoc saved :source (pr-str updated)))]
            (is (= (edn/read-string source) (edn/read-string (:source saved))))
            (let [pretty (str tree "?format=pretty")
                  opened (:body (call pretty))]
              (is (= opened (:body (call pretty opened))))
              (is (= updated (edn/read-string (:source opened)))))
            (is (= 200 (:status result)))
            (is (= updated (edn/read-string (get-in (call tree) [:body :source]))))
            (is (= 409 (:status (call tree saved)))))
          (is (= 413 (:status (call (str url "/commands") {:source source}))))))
      (finally (api/stop! service)))))

(deftest offline-cache-maintenance-keeps-live-meshes-and-pinned-commits
  (let [cfg (config)
        server (api/start! 0 cfg)
        project (try (example! server)
                     (finally (api/stop! server)))
        {:keys [build-id directory]}
        (let [id (:id project)
              build (.getName (first (.listFiles (io/file *mesh-dir* id))))]
          {:build-id build :directory (io/file *mesh-dir* id build)})
        mesh-dir (io/file directory "meshes")
        live (first (.listFiles mesh-dir))
        stale (io/file mesh-dir (str (.repeat "0" 64) ".ncadmesh"))
        recent (io/file mesh-dir (str (.repeat "1" 64) ".ncadmesh"))]
    (spit stale "old")
    (spit recent "recent")
    (doseq [f [live stale]] (.setLastModified f 1))
    (let [preview (cache/maintain! cfg false)]
      (is (= [(.getName stale)] (get-in preview [:meshes build-id])))
      (is (.exists stale))
      (is (= preview (cache/maintain! cfg true)))
      (is (not (.exists stale)))
      (is (every? #(.isFile %) [live recent])))
    (let [running (api/start! 0 cfg)]
      (try (is (thrown-with-msg? Exception #"Stop the nCAD writer" (cache/maintain! cfg true)))
           (finally (api/stop! running))))))

(deftest project-write-access-and-command-details
  (let [token (str (random-uuid))
        service (api/start! 0 (assoc (config) :write-token token))]
    (try
      (with-open [client (HttpClient/newHttpClient)]
        (let [call (http-client client service)
              url (str "/api/projects/" (:id (example! service)))
              journal (str url "/commands")
              id (get-in (call journal) [:body :commands 0 :command-id])
              details (:body (call (str journal "?id=" id)))
              request (-> (HttpRequest/newBuilder (URI/create (str "http://127.0.0.1:" (:port service) journal)))
                          (.header "Content-Type" "application/json")
                          (.header "Authorization" (str "Bearer " token))
                          (.POST (HttpRequest$BodyPublishers/ofString (json/write-str {:source "(fn [d] d)"})))
                          .build)]
          (is (= 401 (:status (call journal {:source "(fn [d] d)"}))))
          (is (= 401 (:status (call "/api/repositories" {:name "unauthorized"}))))
          (is (= 200 (:status (call (str url "/groups") {:revision 2}))))
          (is (= 200 (.statusCode (.send client request (HttpResponse$BodyHandlers/discarding)))))
          (is (= id (:command-id details)))
          (is (seq (get-in details [:command :formSource])))
          (let [summary (projects/history-summary {:commands [details]})]
            (is (= id (get-in summary [:commands 0 :command-id])))
            (is (not-any? (first (:commands summary)) [:command :outcome])))))
      (finally (api/stop! service)))))

(deftest local-git-is-opt-in-and-an-empty-cache-recovers-the-exact-sha
  (let [source (git-source! "local" app-source)
        config {:local-repository (str (io/file *mesh-dir* "local"))
                :root (io/file *mesh-dir* "cache")}
        pinned (git/fetch! config source)]
    (is (thrown? Exception (git/validate {} source)))
    (is (thrown? Exception (git/validate config (git-source! "outside" app-source))))
    (git-source! "local" "(ns example.core)")
    (let [tip (git/fetch! config source)
          prune #(git/prune-pins! config (:remote source) #{(:commit pinned)} %)]
      (is (= [(:commit tip)] (prune false) (prune true)))
      (is (empty? (prune false)))
      (is (= app-source (get (git/files config pinned #{"src/example/core.clj"}) "src/example/core.clj"))))
    (is (= {"src/example/core.clj" app-source}
           (git/files (assoc config :root (io/file *mesh-dir* "new-cache")) pinned #{"src/example/core.clj"})))))

(deftest replacing-a-build-retires-geometry-and-meshes-after-the-last-reader
  (let [server (api/start! 0 (config))
        session (:session server)
        service (:service session)
        entered (promise) release (promise)]
    (try
      (let [project (example! server)
            original @(:assembly project)
            target (select-keys (:attachment original) [:repositoryId])
            old-id (get-in original [:attachment :buildId])
            directory (:directory original)
            scene (:scene @(get-in original [:program :live]))
            reader (future (builds/with-build service project old-id
                             (fn [_] (deliver entered true) (deref release 10000 nil)
                               (geometry/with-scene scene (comp :revision :snapshot)))))]
        (is (deref entered 3000 false))
        (let [replace-build (future (builds/attach! service project target))]
          (try
            (is (some (fn [_]
                        (if (not= old-id (:buildId (builds/status service project))) true
                            (do (Thread/sleep 20) false)))
                      (range 250)))
            (is (= 2 (:meshRevision (deref replace-build 5000 nil))))
            (is (.isDirectory directory))
            (let [file (io/file directory "scene.json"), saved (slurp file)]
              (#'builds/write-manifest! directory {:revision 99} (:ready original) 99)
              (is (= saved (slurp file))))
            (finally (deliver release true)))
          (is (= 2 (deref reader 5000 nil)))
          (is (not (.exists directory)))
          (is (thrown-with-msg? Exception #"closed" (geometry/with-scene scene identity)))
          (is (= 3 (:revision (projects/submit-edit! project {} "(fn [d] (assoc d :height 19))"))))
          (is (some (fn [_]
                      (if (= 3 (:meshRevision (builds/status service project))) true
                          (do (Thread/sleep 20) false)))
                    (range 250)))
          (is (= 2 (:meshRevision @(:ready original))))))
      (finally (deliver release true) (api/stop! server)))))

(deftest scene-and-report-names-stay-readable-during-a-calculation
  (let [server (api/start! 0 (config)), release (promise)]
    (try
      (let [p (example! server), s (get-in server [:session :service])
            build-id (get-in @(:assembly p) [:attachment :buildId])
            entered (promise), invoke program/invoke!]
        (with-open [client (HttpClient/newHttpClient)]
          (let [get! (http-client client server)
                url (str "/api/projects/" (:id p))]
            (with-redefs [program/invoke! (fn [program call]
                                            (when (= :specifications (:op call))
                                              (deliver entered true) (deref release 5000 nil))
                                            (invoke program call))]
              (let [report (future (builds/specifications! s p {:buildId build-id :revision 2 :name "Volume"}))]
                (is (true? (deref entered 3000 false)))
                (let [read (future [(get-in (get! (str url "/specifications")) [:body :names])
                                    (:status (get! (str url "/builds/" build-id "/scene")))])]
                  (try (is (= [["Volume"] 200] (deref read 2000 nil)))
                       (finally (deliver release true))))
                (is (= 2 (:revision (deref report 3000 nil)))))))))
      (finally (deliver release true) (api/stop! server)))))

(defn- next-model [reader]
  (let [read-frame (future
                     (some (fn [line]
                             (when (str/starts-with? line "data: signals ")
                               (json/read-str (subs line (count "data: signals ")) :key-fn keyword)))
                           (line-seq reader)))]
    (try (deref read-frame 5000 ::timeout)
         (finally (future-cancel read-frame)))))

(deftest server-rendered-project-and-live-updates
  (let [service (api/start! 0 (config))]
    (try
      (with-open [client (HttpClient/newHttpClient)]
        (let [call (http-client client service)
              project (example! service)
              id (:id project)
              ui (str "/ui/projects/" id)
              path (str "/projects/" id)
              project-url (str "/api/projects/" id)
              build (get-in (call project-url) [:body :build])
              request (fn [route] (-> (HttpRequest/newBuilder
                                      (URI/create (str "http://127.0.0.1:" (:port service) route)))
                                     (.header "Cookie" "other=value; ncad.language=ru")
                                     (.timeout (java.time.Duration/ofSeconds 5))
                                     (.build)))
              page (fn [route] (.body (.send client (request route) (HttpResponse$BodyHandlers/ofString))))
              index (page "/projects")
              html (page path)
              repo (page "/repositories")
              repo-path (str "/repositories/" (:repositoryId build))
              detail (page repo-path)
              command-id (get-in (call (str project-url "/commands")) [:body :commands 0 :command-id])]
          (is (str/includes? index (str "href=\"" path "\"")))
          (is (str/includes? index "<html lang=\"en\">"))
          (is (str/includes? index "href=\"/settings\""))
          (is (not (str/includes? index "general-settings-form")))
          (let [preferences (page "/settings")]
            (is (str/includes? preferences "data-screen=\"settings\""))
            (is (str/includes? preferences "Data and code editor"))
            (is (not (str/includes? preferences "interface-language")))
            (is (re-find #"<a\b(?=[^>]*href=\"/settings\")(?=[^>]*aria-current=\"page\")[^>]*>" preferences)))
          (is (not (str/includes? index "scene-canvas")))
          (is (str/includes? (page "/projects/new") "id=\"project-form\""))
          (is (str/includes? repo (str "href=\"" repo-path "\"")))
          (is (not (str/includes? repo "repository-preview")))
          (is (str/includes? detail "<h1 id=\"md-example-guide\">Example guide</h1>"))
          (is (str/includes? detail "data-file=\"project/src/example/core.clj\""))
          (is (str/includes? detail (str "href=\"" repo-path "?file=project%2Fsrc%2Fexample%2Fcore.clj\"")))
          (is (str/includes? (page (str repo-path "?file=project%2Fsrc%2Fexample%2Fcore.clj"))
                             "(ns example.core"))
          (is (= 404 (:status (call (str repo-path "?file=missing.md")))))
          (is (str/includes? (page (str repo-path "?file=Preview+1.png"))
                             (str "src=\"" repo-path "/image?file=Preview+1.png\"")))
          (let [image (call (str repo-path "/image?file=Preview+1.png"))]
            (is (= 200 (:status image)))
            (is (= "PNG" (String. ^bytes (:body image) 1 3 "US-ASCII"))))
          (is (not (str/includes? repo "id=\"project-panes\"")))
          (is (str/includes? html ">Journal</button>"))
          (is (str/includes? html "id=\"scene-canvas\""))
          (is (str/includes? html (str "id=\"detail-" command-id "\"")))
          (is (not (str/includes? html ":slab")))
          (let [forms (page (str ui "/settings"))]
            (is (str/includes? forms "id=\"project-presentation-form\""))
            (is (str/includes? forms (get-in build [:git :commit])))
            (is (str/includes? forms "value=\"Geist Mono\" selected"))
            (is (str/includes? forms "Reattach")))
          (let [detail (page (str ui "/journal/" command-id))]
            (is (str/includes? detail "event: datastar-patch-elements"))
            (is (str/includes? detail "Function"))
            (is (str/includes? detail ":slab")))
          (is (str/includes? (page (str ui "/journal?before=2")) "data-position=\"1\""))
          (is (not (str/includes? (page (str ui "/journal?after=1")) "data-position=\"1\"")))
          (let [report (call (str ui "/specifications")
                             {:name "Volume" :revision 1 :buildId (:buildId build)})]
            (is (= 200 (:status report)))
            (is (str/includes? (String. ^bytes (:body report) "UTF-8") "<caption>Volume</caption>")))
          (let [stream (.send client (request (str ui "/stream")) (HttpResponse$BodyHandlers/ofInputStream))]
            (with-open [reader (io/reader (.body stream))]
              (is (= 200 (.statusCode stream)))
              (is (= 2 (get-in (next-model reader) [:model :revision])))
              (is (= 3 (get-in (call (str project-url "/commands") {:source "(fn [d] (assoc d :height 13))"})
                               [:body :revision])))
              (let [frame (next-model reader)]
                (is (= 3 (get-in frame [:model :revision])))
                (is (= 3 (:position frame)))
                (is (not (contains? frame :history))))))
          (is (= 404 (:status (call (str project-url "/builds/" (:buildId build) "/meshes/other")))))))
      (finally (api/stop! service)))))

(deftest restart-with-a-failed-scene-uses-the-last-published-manifest
  (let [config (config)
        server (api/start! 0 config)
        [id build-id] (try
                        (let [project (example! server)
                              service (get-in server [:session :service])
                              build-id (:buildId (builds/status service project))]
                          (projects/submit-edit! project {} "(fn [d] (assoc d :fail true))")
                          [(:id project) build-id])
                        (finally (api/stop! server)))
        file (io/file *mesh-dir* id build-id "scene.json")
        published (slurp file)
        packet (io/file (.getParentFile file) (get-in (json/read-str published) ["bodies" 0 "mesh"]))
        url (str "/api/projects/" id)]
    (with-open [client (HttpClient/newHttpClient)]
      (doseq [[source expected corrupt?] [[published 2] [published nil true]
                                          [(str published "{}") nil] [nil nil] ["{" nil] ["{\"revision\":\"2\"}" nil]
                                 [(json/write-str {:version 1 :revision "2" :bodies []}) nil]
                                 [(json/write-str {:version 1 :revision 4 :bodies []}) nil]
                                 [(json/write-str {:version 1 :revision 2}) nil]
                                 [(json/write-str {:version 1 :revision 2 :bodies [{}]}) nil]
                                 [(json/write-str {:version 1 :revision 2 :bodies [{:mesh "invalid"}]}) nil]
                                 [(json/write-str {:version 1 :revision 2 :bodies [{:mesh (str "meshes/" (apply str (repeat 64 "a")) ".ncadmesh")}]}) nil]]]
        (when corrupt? (spit packet ""))
        (if source (spit file source) (io/delete-file file true))
        (let [running (api/start! 0 config)
              get! (http-client client running)]
          (try
            (let [{:keys [status body]} (get! url)]
              (is (= 200 status))
              (is (= 3 (:revision body)))
              (is (= 3 (get-in body [:build :failure :revision])))
              (is (= expected (get-in body [:build :sceneRevision]) (get-in body [:build :meshRevision])))
              (let [root (str url "/builds/" build-id "/")
                    manifest (get! (str root "scene"))]
                (if expected
                  (do (is (= expected (get-in manifest [:body :revision])))
                      (is (= 200 (:status (get! (str root (get-in manifest [:body :bodies 0 :mesh])))))))
                  (is (= 404 (:status manifest))))))
            (finally (api/stop! running))))))))

(deftest repl-reference-obeys-atom-contract-across-edit-conflicts
  (let [server (api/start! 0 (config))]
    (try
      (let [p (projects/create! (:session server) {:name "REPL"})
            r (project-repl/project-ref p)
            add (fn [d & xs] (update d :n (fnil + 0) (reduce + xs)))]
        (is (= {} @r))
        (is (= {:n 0} (swap! r add)))
        (is (= {:n 1} (swap! r add 1)))
        (is (= {:n 4} (swap! r add 1 2)))
        (is (= {:n 10} (swap! r add 1 2 3)))
        (is (= [{:n 10} {:n 10}] (swap-vals! r add)))
        (is (= [{:n 10} {:n 11}] (swap-vals! r add 1)))
        (is (= [{:n 11} {:n 14}] (swap-vals! r add 1 2)))
        (is (= [{:n 14} {:n 20}] (swap-vals! r add 1 2 3)))
        (is (= [{:n 20} {}] (reset-vals! r {})))
        (is (= {:name "A"} (reset! r {:name "A"})))
        (is (false? (compare-and-set! r (into (sorted-map) @r) {:name "B"})))
        (is (compare-and-set! r @r {:name "B"}))
        ;; Commit a competing edit after the outer swap has read its base revision.
        (doseq [noop? [true false]]
          (let [calls (atom 0)
                final (swap! r (fn [doc]
                                 (when (= 1 (swap! calls inc))
                                   (swap! r assoc :competing noop?))
                                 (if noop? doc (assoc doc :outer true))))]
            (is (= 2 @calls))
            (is (= noop? (:competing final)))
            (is (= (not noop?) (true? (:outer final))))))
        (is (= @r (:project (project-repl/snapshot r)))))
      (finally (api/stop! server)))))

(deftest drawing-and-camera-view-routes-preserve-independent-project-settings
  (let [service (api/start! 0 (config))]
    (try
      (with-open [client (HttpClient/newHttpClient)]
        (let [run (http-client client service)
              id (get-in (run "/api/projects" {:name "Floor" :description " Main floor "}) [:body :projectId])
              url (str "/api/projects/" id)
              drawings (str url "/views"), cameras (str url "/scene-views")
              view-id (str (random-uuid)), camera-id (str (random-uuid))
              window {:x 0 :y 0 :width 100 :height 40 :top 10 :depth 5}
              view {:mode "top" :name "Plan" :window window}
              camera {:name "Home" :camera {:yaw 0 :pitch 0 :pan [0 0] :center [0 0 0]
                                           :span 10 :zoom 1 :orbitDepth 0 :projection "ortho"
                                           :orbitMode "cursor" :wireframe false}
                      :groups {:field nil :only false :values [] :colors [] :opacity [["steel" 0.3]]}
                      :objects [["floor" 0.5]]}
              save (fn [route id v data] (run route {:id id :expectedVersion v :view data}))]
          (is (= "Main floor" (get-in (run "/api/projects") [:body :projects 0 :description])))
          (is (= [] (get-in (run "/api/repositories") [:body :repositories])))
          (is (= 200 (:status (run (str url "/timeline")))))
          (is (= 400 (:status (run (str url "/timeline?revision=2")))))
          (doseq [[route data] [[drawings view] [cameras camera]]]
            (let [id (if (= route drawings) view-id camera-id)]
              (is (= 200 (:status (save route id 0 data))))
              (is (= data (get-in (run route) [:body :views 0 :view])))
              (is (= 409 (:status (save route id 0 data))))
              (is (= 200 (:status (save route id 1 (assoc data :name "Revised")))))
              (is (= 200 (:status (save route id 2 nil))))
              (is (empty? (get-in (run route) [:body :views])))))
          (doseq [invalid [(assoc view :unknown true) (assoc-in view [:window :extra] 2)
                           (assoc view :paper-style {:unsupported 1})
                           (assoc view :filters [{:source "method" :key "bars" :include [] :extra 1}])]]
            (is (= 422 (:status (save drawings view-id 0 invalid)))))
          (is (= 200 (:status (save drawings view-id 0 (assoc view :paper-style {:text-height-mm 3})))))
          (is (= 200 (:status (save drawings view-id 1 nil))))
          (is (= 200 (:status (save drawings "top" 0 nil))))
          (is (= 200 (:status (save drawings "top" 0 nil))))
          (is (= ["x" "y"] (mapv :id (get-in (run drawings) [:body :defaults]))))
          (doseq [[route data] [[drawings view] [cameras camera]]]
            (doseq [cmd [{:id 3 :view data :expectedVersion 0}
                         {:id view-id :expectedVersion -1 :view data}
                         {:id view-id :expectedVersion 0}
                         {:id "neither" :expectedVersion 0 :view data}
                         {:id view-id :expectedVersion 0 :view nil}]]
              (is (= 422 (:status (run route cmd))) cmd)))
          (doseq [[id v data] [["top" 1 nil] ["top" 0 view] [view-id 0 []]
                                [view-id 0 {}] [view-id 0 {:name ""}]
                                [view-id 0 {:name "Bad mode"}] [view-id 0 {:mode "section" :name "Empty"}]]]
            (is (= 422 (:status (save drawings id v data)))))
          (doseq [p [[:camera :pitch] [:camera :yaw] [:groups :opacity 0 1]]]
            (is (= 422 (:status (save cameras camera-id 0 (assoc-in camera p "invalid"))))))
          (is (= 200 (:status (save drawings view-id 0
                                     {:name "A-A" :mode "section" :depth 4
                                      :section {:line [[0 0] [0 8]] :look "right" :bottom 0 :top 8}}))))
          (is (= 200 (:status (save drawings view-id 1
                                     {:name "Plane" :method "plane" :plane {:origin [0 0 0] :normal [0 0 1] :x-axis [1 0 0]}
                                      :width-mm 5 :height-mm 8 :depth {:front 4 :back 0}}))))
          (let [put-settings #(run (str url "/settings") {:expectedVersion %1 :settings %2})]
            (is (= 1 (get-in (put-settings 0 {}) [:body :version])))
            (is (= 2 (get-in (put-settings 1 {:scene {:opacity 0.4}}) [:body :version])))
            (is (= 409 (:status (put-settings 1 {}))))
            (is (= 422 (:status (put-settings -1 {}))))
            (is (= 422 (:status (run (str url "/settings") {:expectedVersion 0})))))))
      (finally (api/stop! service)))))

(deftest system-pages-and-public-api-discovery
  (let [service (api/start! 0 (config))]
    (try
      (with-open [client (HttpClient/newHttpClient)]
        (let [call (http-client client service)
              status #(get (call "/api/status") :body)
              html #(String. ^bytes (:body (call %)) "UTF-8")
              ref (:body (call "/api/openapi.json"))
              paths (into {} (map (fn [[k v]] [(subs (str k) 1) v])) (:paths ref))
              registered (set (for [[path info] (reitit/routes @#'routes/app-router)
                                    :when (str/starts-with? path "/api/")
                                    method [:get :post :put :patch :delete :head :options :trace]
                                    :when (contains? info method)]
                                [(str/replace path #":([\w-]+)" "{$1}") method]))
              published (set (for [[path methods] paths, method (keys methods)] [path method]))
              operations (for [[_ methods] paths, op (vals methods)] op)
              ids (set (map :operationId operations))
              index (html "/dashboard")
              catalog (html "/api")
              guide (html "/help")
              en (:body (call "/api/help"))
              legacy (call "/api/help?lang=ru")]
          (is (= {:projects 0 :repositories 0 :attachedProjects 0 :database "available"}
                 (select-keys (status) [:projects :repositories :attachedProjects :database])))
          (example! service)
          (is (= [1 1 1] ((juxt :projects :repositories :attachedProjects) (status))))
          (let [{:keys [uptimeMs heapUsedBytes heapCommittedBytes]} (:jvm (status))]
            (is (pos? uptimeMs))
            (is (<= 0 heapUsedBytes heapCommittedBytes)))
          (with-redefs [repos/repository-count
                        (fn [_] (throw (ex-info "offline" {:code :database-unavailable})))]
            (is (= ["unavailable" nil 1] ((juxt :database :repositories :projects) (status))))
            (is (str/includes? (html "/dashboard") "Unavailable")))
          (is (str/includes? (html "/") "data-screen=\"dashboard\""))
          (is (str/includes? index "id=\"system-metrics\""))
          (is (< (.indexOf index "id=\"dashboard-nav\"") (.indexOf index "id=\"projects-nav\"")))
          (is (str/includes? (html "/ui/dashboard") "JVM heap memory"))
          (is (= "3.1.0" (:openapi ref)))
          (is (= registered published))
          (is (= (count operations) (count ids)))
          (doseq [[path methods] paths, [method {:keys [summary description parameters responses requestBody operationId]}] methods]
            (is (str/starts-with? path "/api/"))
            (is (not (str/blank? summary)))
            (is (not (str/blank? description)))
            (is (= (set (map second (re-seq #"\{(\w+)\}" path)))
                   (set (for [p parameters :when (= "path" (:in p)) :when (:required p)] (:name p)))))
            (is (some #(contains? responses %) [:200 :201]))
            (when (= :post method) (is (some? requestBody)))
            (is (str/includes? catalog (str "id=\"" operationId "\""))))
          (is (not (str/includes? catalog "/ui/projects/")))
          (is (some? (get-in paths ["/api/projects/{id}/stream" :get :responses :200 :content :text/event-stream])))
          (is (some? (get-in paths ["/api/projects/{id}/builds/{build}/meshes/{mesh}" :get :responses :200 :content :application/vnd.ncad.mesh])))
          (is (= "en" (:language en)))
          (is (= en (:body (call "/api/help?lang=en"))))
          (is (= en (:body legacy)))
          (is (= "en" (first (get (:headers legacy) "content-language"))))
          (is (= 400 (:status (call "/api/help?lang=es"))))
          (doseq [{:keys [text title operations]} (:sections en)]
            (is (str/includes? guide title))
            (is (str/includes? guide (first (str/split text #"\. "))))
            (is (every? ids operations)))
          (let [sample (:example (first (filter :example (:sections en))))
                project-id (get-in (call "/api/projects" {:name "Guide example"}) [:body :projectId])
                url (str/replace (:path sample) "{id}" project-id)]
            (is (= {:revision 1 :duplicate false} (:body (call url (:body sample)))))
            (is (= {:revision 1 :duplicate true} (:body (call url (:body sample)))))
            (is (= {:height 200} (edn/read-string (get-in (call (str "/api/projects/" project-id "/tree")) [:body :source])))))
          (is (= 400 (:status (call "/api/help?lang=unknown"))))))
      (finally (api/stop! service)))))
