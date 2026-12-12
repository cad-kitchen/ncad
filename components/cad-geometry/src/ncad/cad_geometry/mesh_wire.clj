(ns ncad.cad-geometry.mesh-wire
  "NCADMESH/1. Float64 positions and Int32 indices in little-endian order."
  (:import [java.nio ByteBuffer ByteOrder]
           [java.nio.charset StandardCharsets]))

(def ^:private magic (.getBytes "NCADMESH" StandardCharsets/US_ASCII))
(def ^:private metadata (.getBytes "{}" StandardCharsets/UTF_8))
(def max-packet-bytes
  "Maximum size of an encoded NCADMESH/1 packet in bytes."
  (* 64 1024 1024))

(defn encode ^bytes [{:keys [^doubles positions ^ints indices vertex-count triangle-count]}]
  (let [text-size (alength ^bytes metadata)
        position-offset (* 8 (quot (+ 32 text-size 7) 8))
        index-offset (+ position-offset (* 8 (long (alength positions))))
        total (+ index-offset (* 4 (long (alength indices))))]
    (when (> total max-packet-bytes)
      (throw (ex-info "The mesh exceeds the maximum packet size." {:status 422 :code :mesh-too-large})))
    (let [buffer (doto (ByteBuffer/allocate (int total)) (.order ByteOrder/LITTLE_ENDIAN))]
      (.put buffer ^bytes magic)
      (run! #(.putInt buffer (int %))
            [1 text-size vertex-count triangle-count position-offset index-offset])
      (.put buffer ^bytes metadata)
      (.position buffer (int position-offset))
      (.put (.asDoubleBuffer buffer) positions)
      (.position buffer (int index-offset))
      (.put (.asIntBuffer buffer) indices)
      (.array buffer))))
