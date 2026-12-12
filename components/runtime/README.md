# runtime

Loads Clojure code from one repository version into an isolated SCI environment. The application supplies the source files and the nCAD functions available to them. Each load creates its own multimethods, so projects can attach different implementations under the same names.

## API

`(ncad.runtime.interface/load-program files api)` takes a map of `{"relative/path" "file contents"}` and a map of permitted functions of the form `{'namespace {'symbol host-fn}}`. It reads source roots from `:paths` and the entry point from `:aliases {:ncad/app {:ns-default ...}}` in `deps.edn`. The loader resolves namespaces from the supplied source files and rejects external dependencies.

The result includes only multimethods with at least one method defined by the repository.

| Repository method | Result key | Handler arguments |
| --- | --- | --- |
| `ncad.geometry/update-scene` | `:update-scene` | Document change. Dispatches on `:kind` (`:initial` or `:update`). A handler can define a shared `:default` method. |
| `ncad.geometry/make-groups` | `:make-groups` | Grouping method name and project snapshot. |
| `ncad.drawing/make-view` | `:make-view` | View method name and drawing context. |
| `ncad.specification/make-specification` | `:make-specification` | Specification name and project snapshot. |
| `ncad.statistics/make-dashboard` | `:make-dashboard` | Dashboard name and project snapshot. |

The following JVM REPL example loads a program and invokes its method.

```clojure
(require '[ncad.runtime.interface :as runtime])

(let [files {"deps.edn" (pr-str {:paths ["src"]
                                 :aliases {:ncad/app {:ns-default 'example.core}}})
             "src/example/core.clj"
             "(ns example.core (:require [ncad.specification :as s]))
              (defmethod s/make-specification \"Count\" [_ snapshot]
                {:cells [[(count (:items (:document snapshot)))]]})"}
      program (runtime/load-program files {})]
  ((:make-specification program) "Count" {:revision 1 :document {:items [:a :b]}}))
;; => {:cells [[2]]}
```

`(runtime/error-data exception)` extracts `ex-data` from the original error, including errors wrapped by SCI. `program.clj` lists the functions the web application exposes to repositories. [Web application API](../../bases/cad-api/src/ncad/cad_api/program.clj) · [Loader interface](src/ncad/runtime/interface.clj)
