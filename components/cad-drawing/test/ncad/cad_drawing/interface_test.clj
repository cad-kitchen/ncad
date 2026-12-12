(ns ncad.cad-drawing.interface-test
  (:require [clojure.test :refer [deftest is]]
            [ncad.cad-drawing.interface :as drawing]
            [ncad.cad-drawing.fonts :as fonts]
            [ncad.cad-geometry.interface :as geometry]
            [ncad.cad-kernel.interface :as kernel]))

(defn- update-scene [{:keys [kind after]}]
  (when-not (= 4 (get-in after [:entities "post" :radius])) (throw (ex-info "unexpected" {})))
  (if (= kind :initial)
    {:bodies {:put {"post" (geometry/build-shape! [:cylinder {:center [0 0 0] :normal [0 0 1] :height 20 :radius 4}])}}
     :instances {:put (or (:placements after) {"p" {:body-id "post"}})}}
    {}))

(def ^:private request
  {:method "posts" :name "A-A"
   :plane {:origin [-10 -10 10] :normal [0 0 1] :x-axis [1 0 0]}
   :width-mm 60 :height-mm 20 :depth {:front 15 :back 15}})

(deftest user-tags-and-props-pass-through-unchanged
  (let [node [:client/sheet {:layer :steel :data [[:not-a-node 42]]}
              [:dimension/linear {:id "D" :ref [:row "a"]}]
              [:client/label {:id "L"} [:client/text {:caption "A"}]]]
        view {:make-view (fn [_ _] node)}]
    (is (identical? node (drawing/draw view request)))))

(deftest check-only-structure-and-transfer-safety
  (doseq [node [nil {} [:sheet] ["sheet" {}] [:sheet []] [:sheet {} [:child 1]]
                [:sheet {:fn identity}] [:sheet {:n ##Inf}]
                (nth (iterate #(vector :x {} %) [:x {}]) 130)]]
    (is (= :invalid-drawing
           (try (drawing/draw {:make-view (fn [_ _] node)} request)
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))

(deftest nested-properties-are-evaluated-before-targets-expire
  (let [{:keys [scene show!]} (geometry/open-preview! update-scene)]
    (with-open [_ scene]
      (show! {:revision 1 :document {:entities {"post" {:type :post :radius 4}}}})
      (let [view {:make-view (fn [_ {:keys [view targets]}]
                               [:group {} [:custom {:data {:curves (map #(kernel/section [%] view) targets)}}]])}
            tree (drawing/draw (assoc view :scene scene) request)]
        (is (seq (:edges (first (get-in tree [2 1 :data :curves]))))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must contain data"
                            (drawing/draw {:scene scene :make-view (fn [_ ctx] [:tag {:leak (:targets ctx)}])}
                                          request))))))

(deftest draw-uses-only-the-requested-frame
  (let [{:keys [scene show!]} (geometry/open-preview! update-scene)
        document {:entities {"post" {:type :post :radius 4}}
                  :placements {"a" {:body-id "post"}
                               "b" {:body-id "post" :placement [1 0 0 0 1 0 0 0 1 30 0 0]}}}
        seen (atom [])
        handler (fn [method {:keys [project-id snapshot view targets]}]
                  (is (= "p" project-id))
                  (is (= "posts" method (:method view)))
                  (is (not (contains? view :kind)))
                  (is (= document (dissoc (:document snapshot) :selected)))
                  (is (= #{:source :shape} (set (keys (first targets)))))
                  (is (= [{:body-id "post" :instance-id (:selected (:document snapshot))}]
                         (mapv #(select-keys (:source %) [:body-id :instance-id]) targets)))
                  (swap! seen conj (:revision snapshot))
                  [:drawing {} [:projection (kernel/project targets view)]])
        opts {:scene scene :project-id "p" :make-view handler
              :resolve-groups (fn [doc _] #{(:selected doc)})}]
    (with-open [_ scene]
      (doseq [[revision selected] [[2 "a"] [1 "b"] [2 "a"]]]
        (show! {:revision revision :document (assoc document :selected selected)})
        (let [node (drawing/draw (assoc opts :expected-revision revision) (assoc request :filters [:selected]))
              edges (get-in node [2 1 :edges])]
          (is (seq edges))
          (is (= #{[selected ({"a" 0 "b" 1} selected)]}
                 (set (map (comp (juxt :instance-id :instance-index) :source) edges))))))
      (is (= :revision-conflict
             (try (drawing/draw (assoc opts :expected-revision 3) request)
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
      (is (= [2 1 2] @seen)))))

(deftest borrowed-targets-expire-on-return-and-on-error
  (let [{:keys [scene show!]} (geometry/open-preview! update-scene)
        captured (atom nil)]
    (with-open [_ scene]
      (show! {:revision 1 :document {:entities {"post" {:type :post :radius 4}}}})
      (doseq [fail? [false true]]
        (let [handler (fn [_ {:keys [targets view]}]
                        (reset! captured (:shape (first targets)))
                        (is (pos? (kernel/volume @captured)))
                        (when fail? (throw (ex-info "Handler failed" {})))
                        [:drawing {} [:section (kernel/section targets view)]])
              draw #(drawing/draw {:scene scene :make-view handler} request)]
          (if fail?
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Handler failed" (draw)))
            (is (seq (get-in (draw) [2 1 :edges]))))
          (is (thrown? IllegalArgumentException (kernel/volume @captured)))
          (geometry/with-scene scene #(is (pos? (kernel/volume (get-in % [:bodies "post"]))))))))))

(defmulti test-view (fn [method _] method))

(defmethod test-view "posts" [_ {:keys [targets view]}]
  [:drawing {} [:section (kernel/section targets view)]])

(defmethod test-view "both" [_ {:keys [targets view]}]
  [:drawing {}
   [:projection (assoc (kernel/project targets view) :layer :outline :stroke-width-mm 0.42 :pick-priority 5)]
   [:section (kernel/section targets view)]])

(deftest method-selects-the-geometry-independently-of-the-view-name
  (let [{:keys [scene show!]} (geometry/open-preview! update-scene)
        methods {:make-view test-view}
        other {:make-view (fn [_ _] [:drawing {}])}
        draw #(drawing/draw (assoc %1 :scene scene) (merge request %2))]
    (with-open [_ scene]
      (show! {:revision 1 :document {:entities {"post" {:type :post :radius 4}}}})
      (is (= [:drawing {}] (draw other {})))
      (is (= (draw methods {}) (draw methods {:name "B-B"})))
      (let [[_ _ projection section] (draw methods {:method "both"})]
        (is (= [:projection :section] (mapv first [projection section])))
        (is (= [:outline 0.42 5] ((juxt :layer :stroke-width-mm :pick-priority) (second projection))))
        (doseq [node [projection section]]
          (is (= #{"post"} (set (map (comp :body-id :source) (:edges (second node))))))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown view method" (draw methods {:method "unknown"})))
      (is (thrown? clojure.lang.ExceptionInfo (draw methods {:method " "})))
      (is (thrown? clojure.lang.ExceptionInfo (draw methods {:plane (assoc (:plane request) :normal [1 0 0])}))))))

(deftest default-view-dispatch-and-edn-properties
  (let [node [:drawing {:values [nil false (random-uuid) 'symbol]}]]
    (defmethod drawing/make-view "test/edn" [_ _] node)
    (try
      (is (identical? node (drawing/draw {} (assoc request :method "test/edn"))))
      (finally (remove-method drawing/make-view "test/edn")))))

(deftest invalid-view-parameters-report-which-contract-failed
  (doseq [[path value code]
          [[[:method] :posts :invalid-view-method]
           [[:width-mm] nil :invalid-drawing-window]
           [[:width-mm] 0 :invalid-drawing-window]
           [[:height-mm] 0 :invalid-drawing-window]
           [[:plane :origin] '(1 2 3) :invalid-drawing-window]
           [[:plane :origin] [1 2] :invalid-drawing-window]
           [[:plane :origin] [##Inf 0 0] :invalid-drawing-window]
           [[:plane :origin] [1e10 0 0] :invalid-drawing-window]
           [[:plane :normal] [0 0 2] :invalid-drawing-window]
           [[:depth :front] -1 :invalid-drawing-window]
           [[:depth :back] nil :invalid-drawing-window]
           [[:depth] {:front 0 :back 0} :invalid-drawing-window]]]
    (is (= code (try (drawing/check-view! (assoc-in request path value))
                     (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))
        (str path " " value))))

(deftest filtered-view-requires-a-group-resolver
  (let [{:keys [scene show!]} (geometry/open-preview! (constantly {}))]
    (with-open [_ scene]
      (show! {:document {} :revision 0})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No group resolver"
            (drawing/draw {:scene scene :make-view (fn [_ _] [:drawing {}])}
                          (assoc request :filters [:group])))))))

(deftest arial-metrics-match-the-font-selected-for-the-view
  (let [measure #(drawing/text-width-mm "2340 (10 pcs)" {:font-family % :text-height-mm 2.5})]
    (with-redefs-fn {#'fonts/local-arial (delay (#'fonts/installed-arial []))}
      #(do (is (= "Liberation Sans Narrow" (drawing/metrics-family "Arial Narrow")))
           (is (= (measure "Liberation Sans Narrow") (measure "Arial Narrow")))))
    (with-redefs-fn {#'fonts/local-arial (delay (#'fonts/installed-arial ["Arial Narrow"]))}
      #(do (is (= "Arial Narrow" (drawing/metrics-family "Arial Narrow")))
           (is (pos? (measure "Arial Narrow")))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown drawing font" (measure "missing")))))
