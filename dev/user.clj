(ns user)

(comment
  (require '[ncad.repl :as repl])
  (repl/list-projects)
  (def p (repl/project "PROJECT_ID"))
  (repl/snapshot p)
  (swap! p assoc :title "Example"))
