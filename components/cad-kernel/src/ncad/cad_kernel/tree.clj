(ns ncad.cad-kernel.tree
  "Build owned OCC shapes from nested [kind props & children] forms."
  (:require [ncad.cad-kernel.interface :as cad])
  (:import [java.lang AutoCloseable]))

(defn- entity-kind [form]
  (when-not (and (vector? form) (keyword? (first form)) (map? (second form)))
    (throw (IllegalArgumentException. "Expected a CAD form [kind props & children].")))
  (first form))

(defmulti make-entity
  "Build an owned OCC object from [kind props & children]. The caller closes the result."
  #'entity-kind)

(defn- children [form expected]
  (let [actual (- (count form) 2)]
    (when-not (= expected actual)
      (throw (IllegalArgumentException.
              (str (first form) " expects " expected " child forms, got " actual "."))))
    (subvec form 2)))

(defmethod make-entity :disk [[_ props :as form]]
  (children form 0)
  (cad/region (assoc props :kind :circle)))

(defmethod make-entity :path [[_ props & segments]]
  (cad/path (assoc props :segments
                   (mapv (fn [segment]
                           (let [kind (entity-kind segment)]
                             (children segment 0)
                             (assoc (second segment) :kind kind)))
                         segments))))

(defmethod make-entity :region [form]
  (let [[boundary] (children form 1)]
    (with-open [wire (make-entity boundary)]
      (cad/region wire))))

(defmethod make-entity :extrude [[_ {:keys [displacement]} :as form]]
  (let [[profile] (children form 1)]
    (with-open [face (make-entity profile)]
      (cad/extrude face displacement))))

(defmethod make-entity :cylinder [[_ props :as form]]
  (children form 0)
  (cad/cylinder props))

(defmethod make-entity :sweep [[_ {:keys [radius]} :as form]]
  (let [[spine] (children form 1)]
    (with-open [wire (make-entity spine)]
      (cad/sweep {:kind :circle :radius radius} wire))))

(defmethod make-entity :cut [form]
  (let [[source operand] (children form 2)]
    (with-open [body (make-entity source)
                tool (make-entity operand)]
      (cad/cut body tool))))

(defmethod make-entity :fuse [[_ _ & operands]]
  (let [built (volatile! [])]
    (try
      (run! #(vswap! built conj (make-entity %)) operands)
      (cad/fuse @built)
      (finally
        (run! (fn [^AutoCloseable shape] (.close shape)) (rseq @built))))))

(defmethod make-entity :transform [[_ {:keys [matrix]} :as form]]
  (let [[source] (children form 1)]
    (with-open [shape (make-entity source)]
      (cad/transform shape matrix))))

(comment
  (with-open [cylinder (make-entity
                        [:cylinder {:center [5 5 0]
                                    :normal [0 0 1]
                                    :radius 2
                                    :height 4}])]
    {:bounds (cad/bounds cylinder) :volume (cad/volume cylinder)}))
