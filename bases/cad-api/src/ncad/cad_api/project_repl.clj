(ns ncad.cad-api.project-repl
  (:require [ncad.cad-api.data-editor :as editor]
            [ncad.cad-api.projects :as projects]
            [ncad.diff :as diff])
  (:import [clojure.lang IAtom2 IDeref]))

(defn- commit! [project {:keys [revision document]} proposed]
  (if-not (diff/same? document proposed)
    (projects/try-project! project revision (editor/command-form document proposed))
    (let [current (projects/project-data project)]
      (when (= revision (:revision current))
        (:document current)))))

(defn- swap-project! [project f args]
  (loop []
    (let [{:keys [document] :as snapshot} (projects/project-data project)
          proposed (apply f document args)]
      (if-let [committed (commit! project snapshot proposed)]
        [document committed]
        (recur)))))

(deftype LiveProject [project]
  IDeref
  (deref [_] (:document (projects/project-data project)))
  IAtom2
  (swap [_ f] (peek (swap-project! project f [])))
  (swap [_ f x] (peek (swap-project! project f [x])))
  (swap [_ f x y] (peek (swap-project! project f [x y])))
  (swap [_ f x y args] (peek (swap-project! project f (list* x y args))))
  (swapVals [_ f] (swap-project! project f []))
  (swapVals [_ f x] (swap-project! project f [x]))
  (swapVals [_ f x y] (swap-project! project f [x y]))
  (swapVals [_ f x y args] (swap-project! project f (list* x y args)))
  (reset [_ proposed] (peek (swap-project! project (constantly proposed) [])))
  (resetVals [_ proposed] (swap-project! project (constantly proposed) []))
  (compareAndSet [_ expected proposed]
    (let [{:keys [document] :as snapshot} (projects/project-data project)]
      (boolean (and (identical? expected document) (commit! project snapshot proposed))))))

(defn snapshot [^LiveProject reference]
  (let [{:keys [revision document]} (projects/project-data (.-project reference))]
    {:revision revision :project document}))

(defn project-ref
  "An atom-compatible reference to the stored project tree."
  [project]
  (->LiveProject project))
