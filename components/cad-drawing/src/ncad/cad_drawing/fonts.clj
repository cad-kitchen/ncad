(ns ncad.cad-drawing.fonts
  (:require [clojure.java.io :as io])
  (:import [java.awt Font GraphicsEnvironment RenderingHints]
           [java.awt.font FontRenderContext TextLayout]
           [java.util Locale]))

(def font-files {"Geist Mono" "geist-mono-regular.ttf" "Liberation Sans Narrow" "liberation-sans-narrow.ttf"
                 "PT Sans" "pt-sans.ttf" "PT Sans Narrow" "pt-sans-narrow.ttf"
                 "PT Serif" "pt-serif.ttf" "IBM Plex Mono" "ibm-plex-mono.ttf"})

(def ^:private bundled
  (update-vals font-files
               (fn [file]
                 (delay
                   (with-open [in (io/input-stream (io/resource (str "ncad/cad_drawing/fonts/" file)))]
                     (.deriveFont (Font/createFont Font/TRUETYPE_FONT in) (float 1000)))))))

(defn- installed-arial [families]
  (when (some #{"Arial Narrow"} families)
    (Font. "Arial Narrow" Font/PLAIN 1000)))

(def ^:private local-arial
  (delay (installed-arial (.getAvailableFontFamilyNames (GraphicsEnvironment/getLocalGraphicsEnvironment) Locale/ROOT))))

(defn- bundled-family [family]
  (if (= family "Arial Narrow") "Liberation Sans Narrow" family))

(defn metrics-family [family]
  (if (and (= family "Arial Narrow") @local-arial) family (bundled-family family)))

(def ^:private render-context (FontRenderContext. nil RenderingHints/VALUE_TEXT_ANTIALIAS_ON RenderingHints/VALUE_FRACTIONALMETRICS_ON))

(defn- natural-width [text {:keys [text-height-mm font-family]}]
  (if (seq text)
    (let [font (or (when (= font-family "Arial Narrow") @local-arial)
                   (if-let [font (get bundled (bundled-family font-family))]
                     @font
                     (throw (ex-info "Unknown drawing font." {:status 422 :code :invalid-paper-style}))))]
      (* (/ text-height-mm 1000.0) (.getAdvance (TextLayout. ^String text ^Font font render-context))))
    0.0))

(defn text-width-mm
  "Measure a string in paper millimetres using the supplied font and height."
  [text {:keys [text-width-factor] :or {text-width-factor 1.0} :as style}]
  (* (natural-width text style) text-width-factor))
