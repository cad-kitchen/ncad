(ns ncad.cad-api.ui.markdown
  (:require [clojure.string :as str]
            [dev.onionpancakes.chassis.core :as chassis])
  (:import [java.net URI URLEncoder]
           [java.nio.charset StandardCharsets]
           [org.commonmark.ext.gfm.tables TablesExtension]
           [org.commonmark.node Heading]
           [org.commonmark.parser Parser]
           [org.commonmark.renderer.html AttributeProvider AttributeProviderFactory HtmlRenderer]
           [org.commonmark.renderer.text TextContentRenderer]))

(def ^:private extensions [(TablesExtension/create)])
(def ^:private parser (.build (.extensions (Parser/builder) extensions)))
(def ^:private plain-text (.build (TextContentRenderer/builder)))

(defn file-url [repository-id path]
  (str "/repositories/" repository-id "?file=" (URLEncoder/encode ^String path StandardCharsets/UTF_8)))

(defn image-url [repository-id path]
  (str "/repositories/" repository-id "/image?file=" (URLEncoder/encode ^String path StandardCharsets/UTF_8)))

(defn- destination [repository-id ^URI base raw image?]
  (try
    (let [uri (URI. (str/replace raw " " "%20"))
          fragment (.getRawFragment uri)]
      (cond
        (.isAbsolute uri) (when (and (not image?) (#{"http" "https" "mailto"} (str/lower-case (.getScheme uri)))) raw)
        (.getRawAuthority uri) nil
        (and fragment (empty? (.getRawPath uri))) (str "#md-" fragment)
        (seq (.getRawPath uri))
        (let [path (str/replace-first (.getPath (.normalize (.resolve base uri))) #"^/" "")]
          (str ((if image? image-url file-url) repository-id path)
               (when fragment (str "#md-" fragment))))))
    (catch java.net.URISyntaxException _ nil)))

(defn- heading-id [used heading]
  (let [slug (-> (.render plain-text heading) str/trim str/lower-case
                 (str/replace #"[^\p{L}\p{M}\p{N}\s_-]" "")
                 (str/replace #"\s+" "-"))]
    (loop [n (get @used slug 0)]
      (let [id (if (zero? n) slug (str slug "-" n))]
        (if (contains? @used id)
          (recur (inc n))
          (do (vswap! used assoc id 1 slug (inc n))
              (str "md-" id)))))))

(defn render [repository-id path source]
  (let [base (URI. nil nil (str "/" path) nil)
        used (volatile! {})
        attrs (reify AttributeProvider
                (setAttributes [_ node tag attributes]
                  (if (instance? Heading node)
                    (.put attributes "id" (heading-id used node))
                    (when-let [key ({"a" "href" "img" "src"} tag)]
                      (when-let [raw (.remove attributes key)]
                        (when-let [url (destination repository-id base raw (= tag "img"))]
                          (.put attributes key url)))))))
        renderer (-> (HtmlRenderer/builder) (.extensions extensions) (.escapeHtml true) (.sanitizeUrls true)
                     (.attributeProviderFactory (reify AttributeProviderFactory (create [_ _] attrs))) .build)]
    (chassis/raw-string (.render renderer (.parse parser source)))))
