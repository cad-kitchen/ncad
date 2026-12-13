(ns ncad.cad-api.ui.repository
  (:require [clojure.string :as str]
            [ncad.cad-api.ui.markdown :as md]
            [ncad.cad-api.ui.i18n :refer [t]]
            [ncad.git :as git]))

(defn- token-field [label required?]
  [:div
   [:label label
    [:input {:name "httpsToken"
             :type "password"
             :autocomplete "new-password"
             :maxlength "2048"
             :required required?}]]
   [:a.form-hint {:href "https://github.com/settings/personal-access-tokens/new?name=nCAD%20repository&contents=read"
                  :target "_blank"
                  :rel "noopener noreferrer"}
    (t "Create a read-only GitHub token")]])

(defn dialog []
  [:dialog {:id "repository-settings-dialog" :aria-labelledby "repository-dialog-title"}
   [:header.dialog-header
    [:div
     [:h2 {:id "repository-dialog-title"} (t "Add repository")]
     [:p.read-only {:id "repository-dialog-name" :hidden true}]]
    [:button.icon-button.quiet {:type "button" :id "close-repository-dialog" :aria-label (t "Close settings")}
     "×"]]
   [:form {:id "repository-form"
           :method "post"}
    [:label {:id "repository-name-field"}
     (t "Repository name")
     [:input {:name "name" :maxlength "100" :autocomplete "off" :required true}]]
    [:fieldset {:id "repository-git-fields"}
     [:label
      (t "Repository URL")
      [:input {:name "remote" :placeholder "https://github.com/team/cad-code.git" :maxlength "1500" :autocomplete "off" :spellcheck "false" :required true}]]
     [:div.repository-git-location
      [:label
       (t "Branch")
       [:input {:name "branch" :value "main" :maxlength "200" :autocomplete "off" :spellcheck "false" :required true}]]
      [:label
       (t "Handler folder")
       [:input {:name "directory"
                :placeholder (t "Repository root")
                :maxlength "250"
                :autocomplete "off"
                :spellcheck "false"}]]]
     (token-field (t "GitHub HTTPS token (optional)") false)
     [:p.form-hint (t "Sync fetches the latest commit. Reattach a project to use it.")]]
    [:p.error {:id "repository-dialog-error" :role "alert" :hidden true}]
    [:div.dialog-actions
     [:button {:type "button" :id "cancel-repository"} (t "Cancel")]
     [:button.primary {:type "submit" :id "save-repository-settings"} (t "Connect repository")]]]])

(defn- token-dialog []
  [:dialog {:id "repository-token-dialog"
            :aria-labelledby "repository-token-title"}
   [:header.dialog-header [:h2 {:id "repository-token-title"} (t "Change HTTPS token")]]
   [:form {:id "repository-token-form"
           :method "post"}
    (token-field (t "GitHub HTTPS token") true)
    [:p.error {:id "repository-token-error"
               :role "alert"
               :hidden true}]
    [:div.dialog-actions
     [:button {:type "button"
               :id "cancel-repository-token"} (t "Cancel")]
     [:button.primary {:type "submit"} (t "Save and sync")]]]])

(defn index [items]
  [:section.pane.project-index {:id "repository-list" :aria-label (t "Repositories")}
   [:table.project-table
    [:thead [:tr [:th {:scope "col"} (t "Repository")]
             [:th.project-description {:scope "col"} (t "Repository URL")]
             [:th {:scope "col"} (t "Branch")]]]
    [:tbody
     (for [{:keys [name repositoryId git]} items
           :let [href (str "/repositories/" repositoryId)]]
       [:tr {:data-row-href href}
        [:td [:a {:href href} name]]
        [:td.project-description.repo-url {:title (:remote git)} (:remote git)]
        [:td [:code (:branch git)]]])
     (when (empty? items) [:tr [:td.read-only {:colspan 3} (t "No repositories yet.")]])]]])

(defn default-file [paths]
  (or (some #(when (= "readme.md" (str/lower-case %)) %) paths)
      (some #{"deps.edn"} paths)
      (first paths)))

(defn- file-icon [folder?]
  [:svg.repo-icon {:viewBox "0 0 16 16" :aria-hidden "true" :fill "none" :stroke "currentColor"}
   [:path {:d (if folder? "M1.5 4V3h5l1.5 2h6.5v8H1.5V4Z" "M4 1.5h5.5L13 5v9.5H4z M9 1.5v4h4")}]])

(defn- branches [repo-id parent nodes selected]
  [:ul
   (for [[name children] (sort-by (fn [[label sub]] [(if sub 0 1) (str/lower-case label) label]) nodes)
         :let [path (str parent name)]]
     [:li
      (if children
        [:details {:open (str/starts-with? (or selected "") (str path "/"))}
         [:summary (file-icon true) name]
         (branches repo-id (str path "/") children selected)]
        [:a {:href (md/file-url repo-id path) :data-file path :aria-current (when (= selected path) "page")}
         (file-icon false) name])])])

(defn preview [repo-id path {:keys [source image? message]}]
  [:section.pane.repo-preview {:id "repository-preview" :aria-label (t "Repository source") :data-file path}
   (when path [:header.repo-pane-title [:span.mono path]])
   (cond
     message [:p.read-only.repo-notice (t message)]
     image? [:div.repo-image [:img {:src (md/image-url repo-id path) :alt path}]]
     (re-find #"(?i)\.(md|markdown)$" path)
     [:article.repo-markdown (md/render repo-id path source)]
     :else
     [:div {:id "repository-editor" :data-clojure (when (re-find #"(?i)\.(clj[cs]?|edn|bb)$" path) "true")}
      [:pre.repo-source [:code source]]])])

(defn detail [{:keys [repositoryId git]} paths selected content]
  (let [tree (reduce #(assoc-in %1 (str/split %2 #"/") nil) {} paths)
        token-supported? (git/github-https? (:remote git))]
    [:section {:id "repository-detail"
               :data-repository-id repositoryId
               :data-commit (:commit git)}
     [:header.repo-revision
      [:span.repository-remote {:title (:remote git)} (:remote git)]
      [:span.mono (:branch git)]
      [:code {:title (:commit git)} (subs (:commit git) 0 10)]
      (when token-supported?
        [:button {:type "button"
                  :id "change-repository-token"} (t "Change HTTPS token")])
      [:button {:type "button"
                :id "repository-sync"} (t "Sync from Git")]]
     (when token-supported? (token-dialog))
     [:p.error {:id "repository-error"
                :role "alert"
                :hidden true}]
     [:div.repository-layout
      [:nav.pane.repo-tree {:aria-label (t "Files")}
       [:header.repo-pane-title (t "Files")]
       (branches repositoryId "" tree selected)]
      (preview repositoryId selected content)]]))
