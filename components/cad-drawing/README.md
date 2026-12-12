# cad-drawing

Builds a view or section at one revision as a tree of `[tag props & children]` nodes. The component selects scene instances using the view bounds and filters, then calls the repository method identified by the view's method name. That method chooses what to project, where to cut the section, and which annotations to add.

## API

| Call in `ncad.cad-drawing.interface` | Input and result |
| --- | --- |
| `(check-view! view)` | Validates `:method`, the plane `{:origin xyz :normal xyz :x-axis xyz}`, the dimensions `:width-mm` and `:height-mm`, and depth `{:front mm :back mm}`. Returns the original view. |
| `(draw context view)` | Returns a drawing tree. The context can provide `:scene`, `:project-id`, the `:make-view` multimethod, `:expected-revision`, and a `:resolve-groups` function for filters. |
| `(make-view name context)` | Extension point. The handler receives `:view`, `:project-id`, `:snapshot`, and `:targets`. Each selected instance contains `:source` and a temporary OCC `:shape` that is valid during the call. |
| `(text-width-mm text style)` | Measures a string in paper millimeters using `:font-family`, `:text-height-mm`, and optional `:text-width-factor`. `font-files` and `metrics-family` describe the bundled fonts and select the font used for measurement. |

The following method runs in an SCI repository. A view with `:method "A-A"` gets the section edges formed where its plane intersects the selected bodies. Each edge keeps its source so viewers can select the corresponding objects.

```clojure
(ns example.drawing
  (:require [ncad.drawing :as d]
            [ncad.kernel :as k]))

(defmethod d/make-view "A-A" [_ {:keys [view targets]}]
  [:drawing {}
   [:section (k/section targets view)]])
```

[Interface](src/ncad/cad_drawing/interface.clj) · [Target selection and method calls](src/ncad/cad_drawing/drawing.clj) · [Web renderer](../../bases/cad-api/src/ncad/cad_api/web_drawing.clj)
