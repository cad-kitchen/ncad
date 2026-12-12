# cad-specification

Calculates a named table from a project snapshot. The repository handler defines rows and values. The component validates the result and returns the table to the caller. To calculate a historical table, pass the corresponding snapshot.

## API

| Call in `ncad.cad-specification.interface` | Result |
| --- | --- |
| `(make-specification name snapshot)` | Multimethod dispatched by specification name. The snapshot contains `:revision` and `:document`. |
| `(specification-names builder)` | Returns the registered multimethod's names in sorted order. |
| `(calculate builder name snapshot)` | Calls the handler and validates the table. Error codes include `:unknown-specification` and `:invalid-specification`. |

The required `:cells` field is a rectangular matrix of strings, finite numbers, and `nil`. A range is a zero-based `[row column row-count column-count]` vector. The top-left cell holds the value of a range in `:merges`. Set the table style with `:default-style` and style individual ranges with `:formats` entries containing `:range` and `:style`. For selection in 3D, return a `:row-targets` vector with one entry per row. An entry of `{"bar" [0 2]}` selects two instances of the body, while `nil` leaves the row unlinked.

The following SCI repository method expects a `:bars` collection in the document.

```clojure
(ns example.specification
  (:require [ncad.specification :as s]))

(defmethod s/make-specification "Bars" [_ {:keys [document]}]
  {:cells [["Reinforcement" nil]
           ["Count" (count (:bars document))]]
   :merges [[0 0 1 2]]
   :formats [{:range [0 0 1 2] :style {:bold? true :align :center}}]})
```

[Interface and style schema](src/ncad/cad_specification/interface.clj)
