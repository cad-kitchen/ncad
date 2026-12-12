(ns ncad.cad-api.data-editor
  (:require [ncad.project.edit :as edit]
            [ncad.project.document :as document]
            [ncad.diff :as diff]))

(defn- same-keys? [a b]
  (diff/same? (set (keys a)) (set (keys b))))

(defn- metadata-change [path previous after]
  (when-not (diff/same? (not-empty previous) (not-empty (meta after)))
    [[:meta path (meta after)]]))

(defn- mutations [path before after]
  (cond
    (identical? before after) nil
    (and (map? before) (map? after) (same-keys? before after))
    (concat (metadata-change path (meta before) after)
            (mapcat (fn [[key value]] (mutations (conj path key) (get before key) value)) after))

    (and (vector? before) (vector? after))
    (if (= (count before) (count after))
      (concat (metadata-change path (meta before) after)
              (mapcat (fn [index] (mutations (conj path index) (nth before index) (nth after index)))
                      (range (count after))))
      (let [start (count (take-while true? (map diff/same? before after)))
            suffix (count (take-while true? (map diff/same? (rseq (subvec before start)) (rseq (subvec after start)))))]
        ;; subvec in the existing splice form produces a vector without metadata.
        (cons [:splice path start (- (count before) suffix) (subvec after start (- (count after) suffix))]
              (metadata-change path nil after))))

    (not (diff/same? before after)) [[:set path after]]))

(defn command-form
  "Encode a change made in the data editor as a replayable project command."
  [before after]
  (document/check-document! after)
  (if (same-keys? before after)
    (edit/steps->form (mutations [] before after))
    (list 'fn '[_] (list 'quote after))))
