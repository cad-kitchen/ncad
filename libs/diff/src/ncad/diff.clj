(ns ncad.diff)

(declare same?)

(defn- same-members? [a b]
  (and (= (count a) (count b))
       (every? #(and (contains? b %) (same? % (get b %))) a)))

(defn- same-sequence-kind? [a b]
  (and (sequential? b) (= (vector? a) (vector? b))))

(defn- replace-node? [a b]
  ;; A map key or a set member has no separate value path.
  (cond
    (map? a) (or (not (map? b))
                 (some (fn [k] (when-let [entry (find b k)] (not (same? k (key entry)))))
                       (keys a)))
    (set? a) (not (and (set? b) (same-members? a b)))
    (sequential? a) (not (same-sequence-kind? a b))
    :else (not= a b)))

(defn same?
  "EDN equality including nested metadata, map keys and set members.
   Empty metadata is equivalent to absent metadata."
  [a b]
  (or (identical? a b)
      (and (same? (not-empty (meta a)) (not-empty (meta b)))
           (cond
             (map? a) (and (map? b) (= (count a) (count b))
                           (every? (fn [[k v]]
                                     (when-let [entry (find b k)]
                                       (and (same? k (key entry)) (same? v (val entry)))))
                                   a))
             (set? a) (and (set? b) (same-members? a b))
             (sequential? a) (and (same-sequence-kind? a b) (= (count a) (count b))
                                  (every? true? (map same? a b)))
             :else (= a b)))))

(defn- common-end [a b start]
  (loop [i (count a) j (count b)]
    (if (and (> i start) (> j start) (same? (nth a (dec i)) (nth b (dec j))))
      (recur (dec i) (dec j))
      [i j])))

(defn changes
  "Describe data changes at :path and metadata changes at :path + :meta-path.
   Missing :before means insertion, missing :after means removal. Indices refer
   to the respective snapshot. This is a change report, not a replay script."
  [before after]
  (let [edits (volatile! [])]
    (letfn [(emit [owner path edit]
              (vswap! edits conj (if owner
                                   (assoc edit :path owner :meta-path path)
                                   (assoc edit :path path))))
            (visit-map [owner path a b]
              (run! (fn [[k v]]
                      (if-let [entry (find b k)]
                        (visit owner (conj path k) v (val entry))
                        (emit owner (conj path k) {:before v})))
                    a)
              (run! (fn [[k v]]
                      (when-not (contains? a k)
                        (emit owner (conj path k) {:after v})))
                    b))
            (visit-seq [owner path a b]
              ;; On insertion or deletion, leave the shared suffix at its new offset.
              (let [shift? (not= (count a) (count b))
                    start (if shift? (count (take-while true? (map same? a b))) 0)
                    [i j] (if shift? (common-end a b start) [(count a) (count b)])
                    end (min i j)]
                (run! #(visit owner (conj path %) (nth a %) (nth b %)) (range start end))
                (run! #(emit owner (conj path %) {:before (nth a %)}) (range end i))
                (run! #(emit owner (conj path %) {:after (nth b %)}) (range end j))))
            (visit [owner path a b]
              (when-not (identical? a b)
                (let [ma (not-empty (meta a)) mb (not-empty (meta b))]
                  (if (or (and owner (not (same? ma mb))) (replace-node? a b))
                    (emit owner path {:before a :after b})
                    (do
                      (cond (map? a) (visit-map owner path a b)
                            (sequential? a) (visit-seq owner path (vec a) (vec b)))
                      (when (and (nil? owner) (not (identical? ma mb)))
                        (visit path [] (or ma (hash-map)) (or mb (hash-map)))))))))]
      (visit nil [] before after)
      @edits)))
