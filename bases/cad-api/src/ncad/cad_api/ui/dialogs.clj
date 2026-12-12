(ns ncad.cad-api.ui.dialogs
  (:require [ncad.cad-api.ui.i18n :refer [t]]))

(defn token-dialog []
  [:dialog {:id "write-token-dialog" :aria-labelledby "write-token-title"}
   [:form.stack-form {:method "dialog"}
    [:h2 {:id "write-token-title"} (t "Write access")]
    [:label (t "Write token") [:input {:type "password" :id "write-token" :autocomplete "off"}]]
    [:div.dialog-actions
     [:button.primary {:value "save"} (t "Continue")]
     [:button {:value "cancel"} (t "Cancel")]]]])
