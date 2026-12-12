(ns ncad.cad-drawing.interface
  (:require [ncad.cad-drawing.drawing :as drawing]
            [ncad.cad-drawing.fonts :as fonts]))

(def make-view drawing/make-view)
(def check-view! drawing/check-view!)
(def draw drawing/draw)

(def font-files fonts/font-files)
(def metrics-family fonts/metrics-family)
(def text-width-mm fonts/text-width-mm)
