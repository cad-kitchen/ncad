(ns ncad.cad-api.project-settings-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [ncad.cad-api.project-settings :as settings]
            [ncad.cad-api.repositories :as repos]
            [ncad.cad-api.store :as store]
            [ncad.cad-model.test-postgres :as db]
            [ncad.postgres.session :as session]))

(use-fixtures :once db/with-empty-postgres)

(deftest unreadable-view-does-not-hide-its-neighbors
  (let [store (store/open! (db/config))
        view {:mode "top" :name "Plan"}]
    (try
      (settings/write-view! store "floor" {:id "good" :view view :expectedVersion 0})
      (store/execute! store "INSERT INTO ncad_views(workspace, project_id, id, version, definition)
                             VALUES (?,?,?,1,?)" (:workspace store) "floor" "broken" "{")
      (let [{:keys [views invalidViews defaults]} (settings/views store "floor")]
        (is (= [view] (mapv :view views)))
        (is (= [{:id "broken" :version 1 :invalid true}] invalidViews))
        (is (= settings/default-views defaults)))
      (finally (store/close! store)))))

(deftest settings-reads-reconnect-and-writes-require-an-explicit-retry
  (let [store (store/open! (db/config))
        s (:session store)]
    (try
      (.close (session/connection! s))
      (is (= {:version 0 :settings {}} (settings/project-settings store "floor")))
      (.close (session/connection! s))
      (is (= {:status 503 :code :database-unavailable}
             (try (settings/write-project-settings! store "floor" 0 {:color :blue})
                  (catch clojure.lang.ExceptionInfo e (ex-data e)))))
      (is (= {:version 0 :settings {}} (settings/project-settings store "floor")))
      (is (= {:version 1 :settings {:color :blue}}
             (settings/write-project-settings! store "floor" 0 {:color :blue})))
      (finally (store/close! store)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"store is closed" (repos/list-repositories store)))))

(deftest section-handles-determine-the-plane-and-depth
  (let [section {:mode :section :depth 5 :section {:line [[2 3] [5 7]] :bottom 2 :top 10 :look "left"}}
        view #(:view (settings/drawing-request {} %))
        window {:mode :section :window {:x 10 :y 20 :width 60 :height 20 :top 6 :depth 4}}]
    (doseq [[look origin axis normal] [["left" [2 3 2] [0.6 0.8 0] [0.8 -0.6 0]]
                                      ["right" [5 7 2] [-0.6 -0.8 0] [-0.8 0.6 0]]]]
      (let [result (view (assoc-in section [:section :look] look))]
        (is (= {:origin origin :normal normal :x-axis axis} (:plane result)))
        (is (== 5 (:width-mm result)))
        (is (= 8 (:height-mm result)))))
    (doseq [mode [nil "top" :top "section" :section]]
      (is (= (if (#{"section" :section} mode) "section" "top")
             (:method (view (assoc window :mode mode))))))
    (doseq [[axis origin] [[nil [10 30 2]] ["x" [10 30 2]] [:x [10 30 2]]
                           ["y" [40 20 2]] [:y [40 20 2]]]]
      (is (= origin (get-in (view (assoc window :section {:axis axis})) [:plane :origin]))))
    (doseq [[path value] [[[:mode] "unknown"] [[:section :look] :unknown] [[:section :line] 0]
                          [[:section :line] [[0 0]]] [[:section :line] [[0 0] 1]]
                          [[:section :line] [[0 0] [1]]] [[:section :line] [[0 0] [1 ##NaN]]]
                          [[:section :line] [[1 2] [1 2]]] [[:section :bottom] nil]]]
      (is (thrown? clojure.lang.ExceptionInfo (view (assoc-in section path value)))))
    (doseq [[path value] [[[:window :width] 0] [[:window :height] 0] [[:window :x] 2e9]
                          [[:section :height] "no"] [[:section :axis] :z] [[:style] "unknown"]
                          [[:paper-style] :invalid] [[:paper-style] {:unexpected true}]]]
      (is (thrown? clojure.lang.ExceptionInfo (view (assoc-in window path value)))))
    (doseq [format [nil "data" :data "webgl" :webgl]]
      (is (= (keyword (or format "data"))
             (:format (settings/drawing-request {} (assoc window :format format))))))
    (is (thrown? Exception (settings/effective {:scene {:opacity "1"}})))))
