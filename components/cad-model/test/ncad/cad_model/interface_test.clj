(ns ncad.cad-model.interface-test
  (:require [com.stuartsierra.component :as component]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is use-fixtures]]
            [ncad.cad-model.command :as command]
            [ncad.project.edit :as edit]
            [ncad.project.document :as document]
            [ncad.cad-model.interface :as cad]
            [ncad.cad-model.model :as impl]
            [ncad.diff :as diff]
            [ncad.project :as model]
            [ncad.cad-model.test-postgres :as db]
            [ncad.cad-model.wal :as wal]
            [sci.core :as sci])
  (:import [java.io StringWriter]))

(use-fixtures :once db/with-postgres)

(defn- reason [f]
  (try (f) (catch clojure.lang.ExceptionInfo error (:reason (ex-data error)))))

(deftest serialized-budget-includes-metadata-and-utf8-and-preserves-history
  (let [data {:part (with-meta [#{:a} '(x) "é🧱"] {:tag :floor})}
        source (document/document-source data)
        bytes (alength (.getBytes source java.nio.charset.StandardCharsets/UTF_8))
        config (db/config)
        cad (db/start-model config)]
    (try
      (is (diff/same? data (edn/read-string source)))
      (binding [document/*max-document-bytes* bytes]
        (model/create-project! cad "p" data)
        (is (= :invalid-document (reason #(model/transact! cad "p" "(fn [d] (assoc d :more 1))"))))
        (is (= :invalid-document (reason #(model/create-project! cad "too-big" (assoc data :v 1)))))
        (is (= 0 (:revision (model/snapshot cad "p"))))
        (is (= 1 (count (db/records config)))))
      (model/transact! cad "p" "(fn [d] (assoc d :more 1))")
      (finally (db/stop-model! cad)))
    (binding [document/*max-document-bytes* (dec bytes)]
      (let [restored (db/start-model config)]
        (try
          (is (= 1 (:revision (model/snapshot restored "p"))))
          (is (= :invalid-document (reason #(document/document-source data))))
          (is (= {} (:document (model/transact! restored "p" "(fn [d] {})"))))
          (finally (db/stop-model! restored)))))))

(deftest running-model-obeys-the-lean-contract
  (let [initial {:bars [^{:group :bottom} [:bar 1]]}
        zero {:document initial :revision 0}
        source "(fn [doc] (update-in doc [:bars 0] (fn [bar] (vary-meta bar assoc :group :top))))"
        writing (promise)
        committed (promise)
        creates (atom [])
        appends (atom 0)
        journal (reify
                  component/Lifecycle
                  (start [_] (throw (AssertionError. "The caller owns the WAL lifecycle.")))
                  (stop [_] (throw (AssertionError. "The caller owns the WAL lifecycle.")))
                  wal/Wal
                  (create-project! [_ id doc] (swap! creates conj [id doc]) nil)
                  (create-project! [this id doc _metadata] (wal/create-project! this id doc))
                  (append! [_ entry]
                    (swap! appends inc)
                    (deliver writing entry)
                    (when-not (true? (deref committed 5000 :timeout))
                      (throw (ex-info "Commit timed out" {}))))
                  (transaction [_ _ _] nil)
                  (recover [_] {"recovered" zero})
                  (snapshot-at [_ _ _] nil))
        cad (component/start (cad/cad-model journal))
        seen (atom [])]
    (try
      (is (= '#{cad-model} (set (keys (ns-publics 'ncad.cad-model.interface)))))
      (is (satisfies? model/Model cad))
      (is (= {"recovered" zero} @(:projects cad)))
      (is (nil? (model/snapshot cad "floor")))
      (let [before (model/create-project! cad "floor" initial)
            unsubscribe (model/subscribe! cad "floor" #(swap! seen conj %))
            transaction (future (model/transact! cad "floor" source))]
        (is (= zero before))
        (is (= [["floor" initial]] @creates))
        (is (= {:project-id "floor" :revision 1 :source source} (deref writing 5000 :timeout)))
        (is (identical? before (model/snapshot cad "floor")))
        (is (empty? @seen))
        (deliver committed true)
        (let [after (deref transaction 5000 :timeout)]
          (is (= 1 (:revision after)))
          (is (= :top (:group (meta (get-in after [:document :bars 0])))))
          (is (= [{:before before :after after}] @seen))
          ;; A freshly allocated document with the same nested metadata is a no-op.
          (is (identical? after (model/transact! cad "floor" "(fn [doc] {:bars (:bars doc)})")))
          (is (= 1 @appends))
          (is (= 1 (count @seen)))
          (is (nil? (unsubscribe)))
          (model/transact! cad "floor" "(fn [doc] (assoc doc :done true))")
          (is (= 1 (count @seen)))))
      (finally (deliver committed true) (component/stop cad)))))

(deftest component-owns-its-projects-and-replays-source
  (let [a-config (db/config)
        b-config (db/config)
        id "floor"
        initial {:slabs []}
        source "(fn [doc]  (update doc :slabs conj ^{:group :lower} {:id 1}))"
        cad (db/start-model a-config)
        other (db/start-model b-config)
        seen (atom [])]
    (try
      (is (identical? cad (component/start cad)))
      (is (nil? (model/snapshot cad id)))
      (is (= {:revision 0 :document initial} (model/create-project! cad id initial)))
      (model/create-project! other id {:independent true})
      (is (= :project-exists (reason #(model/create-project! cad id {}))))
      (doseq [id [nil (random-uuid) :floor 1]]
        (is (= :invalid-project (reason #(model/create-project! cad id {})))))
      (is (= :invalid-project (reason #(model/create-project! cad "bad" []))))
      (let [unsubscribe (model/subscribe! cad id #(swap! seen conj %))
            initial-snapshot (model/snapshot cad id)
            after (model/transact! cad id source)]
        (is (= [{:before initial-snapshot :after after}] @seen))
        (is (= source (get-in (second (db/records a-config)) [:entry :source])))
        (is (= :lower (:group (meta (first (:slabs (:document after)))))))
        (is (identical? after (model/transact! cad id "(fn [doc] doc)")))
        (is (= 2 (count (db/records a-config))))
        (unsubscribe)
        (model/transact! cad id "(fn [d] (assoc d :done true))")
        (is (= 1 (count @seen)))
        (is (= initial-snapshot (wal/snapshot-at (:journal cad) id 0)))
        (is (= after (wal/snapshot-at (:journal cad) id 1)))
        (is (= {:independent true} (:document (model/snapshot other id)))))
      (finally (db/stop-model! cad) (db/stop-model! other)))
    (let [restarted (db/start-model a-config)
          zero-only (db/start-model b-config)]
      (try
        (is (= {:revision 0 :document {:independent true}} (wal/snapshot-at (:journal zero-only) id 0)))
        (is (= {:revision 2 :document {:slabs [{:id 1}] :done true}} (model/snapshot restarted id)))
        (is (= :lower (:group (meta (get-in (wal/snapshot-at (:journal restarted) id 1) [:document :slabs 0])))))
        (finally (db/stop-model! restarted) (db/stop-model! zero-only))))))

(deftest failed-commands-do-not-publish-and-writes-are-serialized
  (let [config (db/config)
        cad (db/start-model config)
        events (atom [])
        id "counter"
        increment "(fn [d] (update d :value inc))"]
    (try
      (model/create-project! cad id {:value 0})
      (model/subscribe! cad id #(swap! events conj (:revision (:after %))))
      (is (= :project-not-found (reason #(model/transact! cad "absent" increment))))
      (is (= :invalid-project (reason #(model/transact! cad id "(fn [d] [])"))))
      (is (= :invalid-command (reason #(model/transact! cad id identity))))
      (with-redefs-fn {#'wal/append-record! (fn [& _] (throw (ex-info "offline" {:reason :wal-unavailable})))}
        (fn []
          (is (= :wal-unavailable (reason #(model/transact! cad id increment))))
          (is (= :wal-unavailable (reason #(model/create-project! cad "new" {}))))))
      (is (= {:revision 0 :document {:value 0}} (model/snapshot cad id)))
      (is (nil? (model/snapshot cad "new")))
      (is (empty? @events))
      (run! deref (mapv (fn [_] (future (model/transact! cad id increment))) (range 12)))
      (is (= (range 1 13) @events))
      (is (= {:revision 12 :document {:value 12}} (model/snapshot cad id)))
      (is (= 13 (count (db/records config))))
      (is (= :project-exists (reason #(model/create-project! cad id {}))))
      (finally (db/stop-model! cad)))
    (is (= :wal-unavailable (reason #(model/create-project! cad "new" {}))))))

(deftest transaction-retries-are-serialized-with-the-project-and-survive-recovery
  (let [config (db/config)
        source "(fn [d] (update d :n inc))"
        request {:transaction-id "one" :base-revision 0}
        noop {:transaction-id "noop" :base-revision 1}
        cad (db/start-model config)
        seen (atom [])]
    (try
      (model/create-project! cad "p" {:n 0})
      (model/subscribe! cad "p" #(swap! seen conj (:revision (:after %))))
      (let [start (promise)
            calls (mapv (fn [_] (future @start (model/transact! cad "p" source request))) (range 8))]
        (deliver start true)
        (is (= {false 1 true 7} (frequencies (map (comp :duplicate? deref) calls)))))
      (is (= :revision-conflict (reason #(model/transact! cad "p" source {:base-revision 0}))))
      (is (= :transaction-id-conflict (reason #(model/transact! cad "p" "(fn [d] d)" request))))
      (is (= 1 (:revision (model/transact! cad "p" "(fn [d] d)" noop))))
      (is (= [1] @seen))
      (is (= 2 (:revision (model/transact! cad "p" source))))
      (finally (db/stop-model! cad)))
    (let [restored (db/start-model config)]
      (try
        (is (= {:revision 1 :duplicate? true} (model/transact! restored "p" source request)))
        (is (= {:revision 1 :duplicate? true} (model/transact! restored "p" "(fn [d] d)" noop)))
        (is (= {:revision 2 :document {:n 2}} (model/snapshot restored "p")))
        (is (= {:revision 1 :document {:n 1}} (wal/snapshot-at (:journal restored) "p" 1)))
        (finally (db/stop-model! restored))))))

(deftest historical-snapshots-replay-source-in-either-direction
  (let [config (db/config)
        id "floor"
        zero {:n 0}
        one {:n 1}
        tag "(fn [doc] (vary-meta doc assoc :group :slabs))"
        cad (db/start-model config)]
    (try
      (model/create-project! cad id zero)
      (is (= one (:document (model/transact! cad id "(fn [d] (update d :n inc))"))))
      (is (= 2 (:revision (model/transact! cad id tag))))
      (finally (db/stop-model! cad)))
    (let [cad (db/start-model config)]
      (try
        (doseq [r [2 0 1 0 2]]
          (let [{:keys [document revision]} (model/snapshot cad id r)]
            (is (= r revision))
            (is (= (if (zero? r) zero one) document))
            (is (= (when (= r 2) {:group :slabs}) (meta document)))))
        (doseq [r [-1 3 "latest"]] (is (nil? (model/snapshot cad id r))))
        (is (= 3 (count (db/records config))))
        (finally (db/stop-model! cad))))))

(deftest rejects-invalid-wal-without-registering-projects-or-leaking-the-lock
  (let [id (str (random-uuid))
        project {:type :create-project :project {:id id} :initial-document {:parts []}}
        entry {:project-id id :revision 1 :source "(fn [d] (assoc d :parts [:plate]))"}
        with-entry #(mapv pr-str [project {:type :edit :entry %}])]
    (doseq [[message records]
            [[#"one project WAL record" ["[]"]]
             [#"one project WAL record" ["{} {}"]]
             [#"creation entry" [(pr-str {:type :create-project})]]
             [#"creation entry" [(pr-str (assoc-in project [:project :id] (random-uuid)))]]
             [#"creation entry" (mapv pr-str [project project])]
             [#"before project creation" [(pr-str {:type :edit :entry entry})]]
             [#"Unknown project WAL record" ["{:type :unknown}"]]
             [#"before project creation" (with-entry (assoc entry :project-id :other))]
             [#"Invalid project WAL edit" (with-entry (dissoc entry :source))]
             [#"Invalid project WAL edit" (with-entry (assoc entry :source {}))]
             [#"Invalid project WAL revision" (with-entry (assoc entry :revision 2))]
             [#"Invalid project WAL revision" (with-entry (assoc entry :unchanged? true))]
             [#"Invalid project WAL revision" (with-entry (assoc entry :revision 0 :source "(fn [d] d)"))]
             [#"eval is not allowed" (with-entry (assoc entry :source "(fn [d] (eval d))"))]]]
      (let [config (db/config)]
        (db/insert-records! config records)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo message (db/start-model config)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo message (db/start-model config)))))
    (let [config (db/config)
          _ (db/insert-records! config (with-entry entry))
          cad (db/start-model config)]
      (try
        (is (= {:revision 1 :document {:parts [:plate]}} (model/snapshot cad id)))
        (finally (db/stop-model! cad))))))

(deftest invalid-result-and-subscriber-failure
  (let [cad (db/start-model (db/config))
        id "listeners"
        errors (StringWriter.)]
    (try
      (is (nil? (wal/snapshot-at (:journal cad) id 0)))
      (model/create-project! cad id {:n 0})
      (is (= :invalid-document (reason #(model/transact! cad id
                                                         (str "(fn [d] (assoc d :v " (pr-str (nth (iterate vector 1) 130)) "))")))))
      (doseq [problem [(AssertionError. "listener") (StackOverflowError. "listener")
                       (InternalError. "fatal listener") (ThreadDeath.)]]
        (let [unsubscribe (model/subscribe! cad id (fn [_] (throw problem)))
              submit #(model/transact! cad id "(fn [d] (update d :n inc))")]
          (try
            (cond
              (instance? InternalError problem) (is (thrown? InternalError (submit)))
              (instance? ThreadDeath problem) (is (thrown? ThreadDeath (submit)))
              :else (binding [*err* errors] (submit)))
            (finally (unsubscribe)))))
      (is (= 4 (:revision (model/snapshot cad id))))
      (is (re-find #"listener" (str errors)))
      (finally (db/stop-model! cad)))))

(deftest historical-index-and-snapshot-reject-an-unknown-record-type
  (let [row {:initial-document {} :type :unknown}]
    (is (thrown? IllegalArgumentException (#'wal/index! {:row-ids (volatile! {})} [row])))
    (is (thrown? IllegalArgumentException (#'wal/replay-row "p" nil (pr-str row))))
    (is (thrown-with-msg? Exception #"Invalid project WAL edit"
                          (#'wal/replay-row "p" {:revision 0 :document {}}
                                            (pr-str {:type :edit :entry {:project-id "other" :source "(fn [d] d)" :revision 0}}))))))

(deftest standalone-wal-starts-at-the-durable-tip
  (let [config (db/config)
        id "journal"
        wal (component/start (wal/postgres-wal config))
        entry {:project-id id :revision 1 :source "(fn [d] (assoc d :n 1))"}]
    (try
      (is (identical? wal (component/start wal)))
      (is (= :project-not-found (reason #(wal/append! wal entry))))
      (is (= :invalid-project (reason #(wal/create-project! wal :invalid {}))))
      (wal/create-project! wal id {:n 0})
      (is (= :revision-conflict (reason #(wal/append! wal (assoc entry :revision 3)))))
      (is (= :invalid-command (reason #(wal/append! wal (assoc entry :source nil)))))
      (is (= :revision-conflict (reason #(wal/append! wal (assoc entry :revision 0)))))
      (is (= :invalid-edn (reason #(wal/append! wal (assoc entry :metadata {:value (Object.)})))))
      (wal/append! wal entry)
      (is (= {id {:document {:n 1} :revision 1}} (wal/recover wal)))
      (is (nil? (wal/snapshot-at wal id -1)))
      (is (nil? (wal/snapshot-at wal id 100)))
      (finally (component/stop wal)))
    (let [wal (component/start (wal/postgres-wal config))]
      (try
        (is (= :project-exists (reason #(wal/create-project! wal id {}))))
        (is (= {:revision 0 :document {:n 0}} (wal/snapshot-at wal id 0)))
        (finally (component/stop wal))))))

(deftest restarted-component-retains-tagged-edn-and-rejects-unserializable-creation
  (let [config (db/config)
        journal (component/start (wal/postgres-wal config))
        stopped (cad/cad-model journal)
        id "materials"
        initial {:v (with-meta [] {:tag :rods})}]
    (is (= stopped (component/stop stopped)))
    (is (nil? (model/snapshot stopped id)))
    (is (= :project-not-found (reason #(model/subscribe! stopped id identity))))
    (is (= :wal-unavailable (reason #(model/create-project! stopped id {}))))
    (let [cad (component/start stopped)]
      (try
        (is (= :invalid-edn (reason #(model/create-project! cad id {:v (Object.)}))))
        (is (nil? (model/snapshot cad id)))
        (model/create-project! cad id initial)
        (let [stopped-again (component/stop cad)
              restarted (component/start stopped-again)]
          (try
            (is (= {:tag :rods} (meta (get-in (model/snapshot restarted id) [:document :v]))))
            (finally (component/stop restarted))))
        (finally (db/stop-model! cad))))))

(deftest command-language-checks-forms-in-sci
  (let [run (fn [source] ((command/compile-edit source) {:xs [1 2]}))]
    (is (= {:xs [1 2] :n 4} (run "(fn [d] (assoc d :n (-> (:xs d) count (+ 2))))")))
    (is (= {:xs [1 2]} (run "(fn [let] let)")))
    (is (= {:xs [2 3]} (run "(fn [d] (update d :xs (fn [xs] (mapv inc xs))))")))
    (is (= {:xs [1 2] :v :one} (run "(fn [d] (assoc d :v (if (= (first (:xs d)) 1) :one :two)))")))
    (is (= :invalid-command (reason #(run "(fn [d] (filterv :id nil))"))))
    (is (= :invalid-command (reason #(run "(fn [d] d) (fn [d] d)"))))
    (is (= {:xs [1 2] :n 1.5} (run "(fn [d] (assoc d :n 1.5))")))
    (is (= {:xs [1 2] :half 3/2}
           (run "(fn [d] (let [n (+ (count (:xs d)) 1)
                                 half (get {3 3/2} n)]
                             (assoc d :half half)))")))
    (is (= ##Inf (:v (run "(fn [d] (assoc d :v ##Inf))"))))
    (is (= {:xs [2 3]} (run "(fn [d] (update d :xs (fn [xs] (clojure.core/mapv inc xs))))")))
    (is (= {:sheet :a} (meta (:set (run "(fn [d] (assoc d :set ^{:sheet :a} #{1}))")))))
    (is (= {:xs [1 2] :v {:part/id 1}}
           (run "(fn [d] (assoc d :v #:part{:id 1 #_^{:note sample} ignored}))")))
    (doseq [source ["" "nil" "(fn)" "(wrong [d] d)" "(fn [p] p p)" "(fn [0] {})"
                    "(fn [project] (-> project (unknown)))" "(fn [p] (unsupported p))"
                    "(fn [d] (require (quote project.drawing)))" "(fn [d] (eval d))"
                    "(fn [d] (ncad.cad-kernel.interface.tree/make-entity d))"
                    "()" "(fn args {})" "(fn [p q] {})" "(fn [&] {})" "(fn [inc] {})"
                    "(fn [p] missing)" "(fn [p] (assoc p :v ^:flag value))"
                    "(fn [p] (let x p))" "(fn [p] (let [x] p))"
                    "(fn [p] (let [[x] [1]] p))" "(fn [p] (let [inc 1] p))"
                    "(fn [p] (let [x p] x p))" "(fn [p] (update p :x 42))"
                    "(fn [p] (let* [] p))"
                    "(fn [p] (assoc p :v #:a{:k 1 :a/k 2}))"
                    "(fn [p] (assoc p :v ^[] []))" "(fn [p] p) #! comment"
                    "(fn [p] (assoc p :v #?(:clj 1)))"
                    "(fn [p] (assoc p :v ^{:x sym} {}))" "(fn [p] (assoc p :v ^{:x (a)} []))"
                    "(fn [p] (assoc p :v ^{:x ^:tag []} #{}))"]]
      (is (= :invalid-command (reason #(run source))) source))
    (is (= :invalid-edn
           (reason #(command/try-update {:revision 0 :document {}} "(fn [d] (assoc d :f inc))"))))
    (let [literals [nil false \a 1N 2M 3/2 #inst "2026-01-01" #uuid "74fdfa66-4444-40e9-a51b-86a476845adf"]
          source (str "(fn [d] (assoc d :literals " (pr-str literals) "))")]
      (is (= {:revision 1 :document {:literals literals}}
             (command/try-update {:revision 0 :document {}} source))))
    (let [data {:xs (vec (repeat 125001 1))}
          command (command/compile-edit "(fn [d] (let [xs (:xs d) ys (mapv inc xs)] (assoc d :xs (mapv inc ys))))")]
      (is (= :invalid-command (reason #(command data)))))
    (with-redefs [sci/eval-form (fn [& _] (throw (StackOverflowError.)))]
      (is (= :invalid-command (reason #(run "(fn [d] d)")))))
    (with-redefs [sci/eval-form (fn [& _] (fn [_] (throw (StackOverflowError.))))]
      (is (= :invalid-command (reason #(run "(fn [d] d)")))))
    (with-redefs [sci/eval-form (fn [& _] (throw (Exception.)))]
      (is (= :invalid-command (reason #(run "(fn [d] d)")))))))

(deftest unchanged-commands-create-no-wal-entries
  (let [config (db/config)
        cad (db/start-model config)
        id "seed"
        step "(fn [doc] (update doc :parts conj :bar))"
        noop "(fn [doc] doc)"
        zero {:parts []}]
    (try
      (model/create-project! cad id zero)
      (doseq [source [step noop step noop]] (model/transact! cad id source))
      (is (= [{:project-id id :revision 1 :source step} {:project-id id :revision 2 :source step}]
             (mapv :entry (rest (db/records config)))))
      (model/create-project! cad "other" {})
      (model/transact! cad "other" "(fn [doc] (assoc doc :id 42))")
      (model/transact! cad id step)
      (doseq [[project r expected] [[id 1 {:parts [:bar]}] ["other" 0 {}] [id 2 {:parts [:bar :bar]}]
                                    [id 0 zero] [id 1 {:parts [:bar]}] [id 2 {:parts [:bar :bar]}]]]
        (is (= expected (:document (wal/snapshot-at (:journal cad) project r)))))
      (is (nil? (command/try-update {:revision 0 :document zero} noop)))
      (is (not (diff/same? [1] [1 2])))
      (is (not (diff/same? [1] :scalar)))
      (is (= "Floor" (get-in (model/transact! cad "other" "(fn [d] (assoc d :label \"Floor\"))")
                             [:document :label])))
      (let [snapshot (model/transact! cad "other" "(fn [d] (let [ratio 3/2] (assoc d :ratio ratio)))")]
        (is (= 3/2 (get-in snapshot [:document :ratio])))
        (is (= snapshot (wal/snapshot-at (:journal cad) "other" (:revision snapshot)))))
      (doseq [form ['(fn [_] {}) '(fn [_] (quote {} :extra)) '(fn [_] (quote [])) '(fn [project] {})
                    '(fn [project] (-> project (assoc-in [:x] 2))) '(fn [project] (-> project unknown))]]
        (is (= :invalid-edit (reason #(edit/form-source form)))))
      (is (= :invalid-edn (reason #(edit/form-source (list 'fn '[_] (list 'quote {:v (Object.)}))))))
      (let [data {:form (with-meta '(part 1) {:description 'shape})
                  :nested ^{:label ^:caption []} [:part]}
            source (edit/form-source (list 'fn '[_] (list 'quote data)))]
        (is (diff/same? data ((command/compile-edit source) {}))))
      (finally (db/stop-model! cad)))))

(deftest pending-operations-recheck-the-project-after-stop
  (let [cad (db/start-model (db/config))
        id "unload"
        _ (model/create-project! cad id {})
        state (get @(:project-locks cad) id)
        results (atom [])
        waiting (fn [f] (Thread. #(swap! results conj (reason f))))
        edit (waiting #(model/transact! cad id "(fn [d] (assoc d :stale true))"))
        subscribe (waiting #(model/subscribe! cad id identity))]
    (try
      (locking state
        (doseq [thread [edit subscribe]]
          (.start thread)
          (let [limit (+ (System/nanoTime) 2000000000)]
            (while (and (not= Thread$State/BLOCKED (.getState thread)) (< (System/nanoTime) limit))
              (Thread/sleep 1))
            (is (= Thread$State/BLOCKED (.getState thread)))))
        (component/stop cad))
      (.join edit 2000)
      (.join subscribe 2000)
      (is (= [:project-not-found :project-not-found] @results))
      (is (nil? (model/snapshot cad id)))
      (finally (db/stop-model! cad)))))

(deftest managed-journal-is-released-if-recovery-fails
  (let [config (db/config)
        cad (component/start (cad/cad-model config))]
    (try
      (model/create-project! cad "one" {:n 1})
      (finally (component/stop cad)))
    (let [recover {:init (constantly nil) :step (constantly nil)
                   :restore! (fn [_ _ _] (throw (ex-info "restore failed" {})))}]
      (is (thrown-with-msg? Exception #"restore failed"
                            (component/start (cad/cad-model config recover)))))
    (let [restored (component/start (cad/cad-model config))]
      (try
        (is (= {:revision 0 :document {:n 1}} (model/snapshot restored "one")))
        (finally (component/stop restored))))))

(deftest unrelated-project-edits-do-not-notify-subscribers
  (let [cad (component/start (cad/cad-model (db/config)))
        changes (atom [])]
    (try
      (model/create-project! cad "first" {})
      (let [cancel (model/subscribe! cad "first" #(swap! changes conj %))]
        (try
          (model/create-project! cad "second" {})
          (model/transact! cad "second" "(fn [d] (assoc d :n 1))")
          (is (empty? @changes))
          (finally (cancel))))
      (finally (component/stop cad)))))

(deftest data-editor-detects-only-its-canonical-constant-command
  (doseq [form ['(fn [_] {}) '(fn [_] (hash-map)) '(fn [_] (quote {} extra))]]
    (is (nil? (edit/encoded-transform form))))
  (is (= {:n 2} ((edit/encoded-transform '(fn [_] (quote {:n 2}))) {:n 1}))))

(deftest project-watch-publishes-only-transitions-of-an-existing-project
  (let [seen (atom [])
        projects (atom {})
        initial {:document {} :revision 0}
        next-snapshot {:document {:n 1} :revision 1}]
    (add-watch projects ::watch (#'impl/project-watch "p" #(swap! seen conj %)))
    (swap! projects assoc "p" initial)
    (is (empty? @seen))
    (swap! projects assoc "p" next-snapshot)
    (swap! projects dissoc "p")
    (swap! projects assoc "p" initial)
    (swap! projects assoc "p" next-snapshot)
    (is (= [{:before initial :after next-snapshot}] @seen))))
