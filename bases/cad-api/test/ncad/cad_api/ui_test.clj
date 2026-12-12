(ns ncad.cad-api.ui-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [ncad.cad-api.api-reference :as reference]
            [ncad.cad-api.dashboard :as dashboard]
            [ncad.cad-api.repositories :as repos]
            [ncad.cad-api.ui.system :as system-ui]
            [reitit.ring :as ring]
            [ncad.cad-api.ui.pages :as pages]
            [ncad.cad-api.ui.repository :as repository]
            [ncad.cad-api.ui.project.specifications :as specs]))

(deftest repository-markdown-and-file-selection
  (is (= "ReadMe.Md" (repository/default-file ["a.clj" "docs/README.md" "ReadMe.Md"])))
  (is (= "deps.edn" (repository/default-file ["a.clj" "deps.edn" "docs/README.md"])))
  (is (nil? (repository/default-file [])))
  (let [source "# Notes\n\n| Id | Name |\n|---|---|\n| 1 | **Slab** |\n\n[Example](../examples/a%20b.edn)\n\n![Slab](slab.png)\n\n<div>literal HTML</div>"
        html (:body (pages/fragment (repository/preview "demo" "docs/notes.md" {:source source})))]
    (doseq [expected ["<table>" "<strong>Slab</strong>" "&lt;div&gt;" "id=\"md-notes\""
                      "/repositories/demo?file=examples%2Fa+b.edn" "/repositories/demo/image?file=docs%2Fslab.png"]]
      (is (str/includes? html expected)))))

(deftest user-text-is-not-markup-or-a-datastar-expression
  (let [payload "</script><img src=x data-init='alert(1)'>"
        project {:name payload :projectId (str (random-uuid))}
        html (:body (pages/project project {:commands []}))]
    (is (not (str/includes? html "<img")))
    (is (str/includes? html "&lt;img"))
    (is (str/includes? html "\\u003cimg"))
    (is (not (str/includes? html "id=\"project-form\"")))
    (is (not (str/includes? html "id=\"repository-editor\"")))))

(deftest specification-layout-preserves-merges-styles-and-picking
  (let [table {:cells [["<Head>" nil] [0 "Text"]] :merges [[0 0 1 2]]
               :default-style {:align :left}
               :formats [{:range [1 0 1 1] :style {:align :right :bold? true}}]
               :row-targets [nil {"body" [0 3]}]}
        html (:body (pages/fragment (specs/sheet {:name "Steel" :table table :revision 1 :buildId "build"})))]
    (is (= 3 (count (re-seq #"<td\b" html))))
    (is (str/includes? html "colspan=\"2\""))
    (is (str/includes? html "&lt;Head&gt;"))
    (is (str/includes? html "data-targets="))
    (is (str/includes? html "right"))
    (is (str/includes? html ">0</button>"))))

(deftest api-discovery-requires-descriptions-for-public-operations
  (let [router #(ring/router [[% {:name :undocumented :get identity}]])]
    (is (empty? (:paths (reference/openapi (router "/ui/preview")))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no API documentation"
                          (reference/openapi (router "/api/new-operation"))))))

(deftest dashboard-handles-unavailable-metrics
  (doseq [[total free] [[-1 0] [100 -1] [100 101]]]
    (is (nil? (#'dashboard/system-memory
               (proxy [com.sun.management.OperatingSystemMXBean] []
                 (getTotalMemorySize [] total)
                 (getFreeMemorySize [] free))))))
  (is (nil? (#'dashboard/system-memory nil)))
  (with-redefs [repos/repository-count (fn [_] (throw (ex-info "unexpected" {})))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unexpected" #_{:clj-kondo/ignore [:type-mismatch]}
                                                                   (dashboard/status {}))))
  (let [html (:body (system-ui/dashboard
                     {:sampledAt "2026-01-01T00:00:00Z" :database "unavailable"
                      :projects 0 :attachedProjects 0 :repositories nil
                      :jvm {:uptimeMs 0 :heapUsedBytes 0 :heapCommittedBytes 0 :heapMaxBytes nil}}))]
    (is (str/includes? html "Unavailable"))
    (is (str/includes? html "—"))
    (is (not (str/includes? html "<meter")))))
