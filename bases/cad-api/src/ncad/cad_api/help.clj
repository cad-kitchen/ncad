(ns ncad.cad-api.help
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]))

(def ^:private topics
  (edn/read-string (slurp (io/resource "ncad/cad_api/help.edn") :encoding "UTF-8")))

(defn guide []
  {:language "en" :openapi "/api/openapi.json" :sections topics})
