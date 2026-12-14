(ns package
  (:require [clojure.tools.build.api :as build]))

(defn uber [_]
  (let [{:keys [exit]} (build/process {:command-args ["make" "web"]})]
    (when-not (zero? exit)
      (throw (ex-info "Browser library build failed" {:exit exit}))))
  (let [basis (build/create-basis {:dir "projects/ncad"})
        class-dir "target/uber/classes"
        main 'ncad.cad-api.core]
    (build/delete {:path class-dir})
    (build/compile-clj {:basis basis :class-dir class-dir :ns-compile [main]})
    (build/uber {:basis basis :class-dir class-dir :main main
                 :uber-file "target/ncad.jar"})))
