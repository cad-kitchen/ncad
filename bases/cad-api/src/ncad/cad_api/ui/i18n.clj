(ns ncad.cad-api.ui.i18n
  (:require [clojure.string :as str]))

(defn t
  ([message] message)
  ([message params]
   (str/replace message #"\{(\w+)\}" (fn [[_ key]] (str (get params (keyword key)))))))
