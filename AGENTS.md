# Clojure style for nCAD

Use the [Clojure Style Guide](https://guide.clojure.style/) and the repository's `cljfmt` settings. Keep formatting changes within the Clojure files you edit.

- Use two spaces for bodies of forms such as `defn`, `let`, and `when`. Align continued arguments and bindings. Collect trailing parentheses on the last line of the form. A REPL `(comment …)` block may put its final parenthesis on its own line.
- Put one element per line in long set literals, such as a list of supported operations. Use the [zprint command in the README](README.md#clojure-style) to split the elements automatically.
- Use `kebab-case` for names, `?` for boolean predicates, and `!` for operations that change state or perform effects such as `transact!` and `subscribe!`.
- Declare dependencies in `ns`. Put each dependency on its own line when there are several. Prefer explicit aliases such as `project/snapshot`. Use narrow `:refer` lists for names that are clearer unqualified, such as `deftest` and `is`.
- Use `->` or `->>` when the operations read as a pipeline. Use `let` when an intermediate value has a meaningful name. In `cad-model`, keep the calculation of the next document, the WAL write, and event publication visible in that order.
- Write public docstrings in English. Describe what a caller gets, relevant effects, and conditions such as when a revision advances. Use `(comment …)` for runnable REPL examples. Include cleanup when an example opens resources or creates subscriptions.

Run the formatting and lint checks on the Clojure files you changed. The commands and Calva setup are in the [README](README.md#clojure-style). For advice on naming and idioms, see [Elements of Clojure](https://elementsofclojure.com/).
