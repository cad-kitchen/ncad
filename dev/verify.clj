(ns verify
  (:require [clojure.java.basis :as basis] [clojure.java.io :as io] [clojure.data.json :as json]
            [build :as build])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [org.bytedeco.javacpp Loader]))

(defn- run-command! [command & {:keys [profile output allowed-exits] :or {allowed-exits #{0}}}]
  (let [pb (doto (ProcessBuilder. ^java.util.List (mapv str command)) (.inheritIO))]
    (when profile (.put (.environment pb) "LLVM_PROFILE_FILE" (str profile)))
    (when output (.redirectOutput pb (io/file output)))
    (let [exit (.waitFor (.start pb))]
      (when-not (contains? allowed-exits exit)
        (throw (ex-info "Verification command failed" {:command command :exit exit})))
      exit)))

(defn- dependency-jar [lib]
  (first (get-in (basis/current-basis) [:libs lib :paths])))

(defn- check-native! [json-file headers]
  (let [files (get-in (json/read-str (slurp json-file)) ["data" 0 "files"])
        names (set (map #(.getName (io/file (get % "filename"))) files))]
    (when-not (= names (set (map #(.getName %) headers)))
      (throw (ex-info "Native coverage report has missing source files." {:files names})))
    (doseq [{:strs [filename summary]} files, metric ["lines" "functions" "regions" "branches"]]
      (let [{:strs [count covered]} (get summary metric)]
        (when-not (and (nat-int? count) (= count covered) (or (pos? count) (= metric "branches")))
          (throw (ex-info "Native coverage below 100%" {:file filename :metric metric :covered covered :total count})))))))

(defn -main [& args]
  (when-not (or (empty? args) (= ["--strict-clojure"] (vec args)))
    (throw (ex-info "Usage: clojure -M:verify [--strict-clojure]" {:args args})))
  (let [root (.getCanonicalFile (io/file "libs/cad-kernel"))
        classes (io/file root "target/classes")
        library #(io/file classes "ncad/kernel" (Loader/getPlatform) (System/mapLibraryName %))
        headers (filter #(.endsWith (.getName %) ".hpp") (file-seq (io/file root "native")))
        report (io/file "target/coverage")
        _ (.mkdirs report)
        tmp (.toFile (Files/createTempDirectory (.toPath report) "llvm-" (make-array FileAttribute 0)))
        prefix (build/occ-prefix)
        lib (io/file prefix "lib")
        exe (io/file tmp "test-poles")
        jvm (io/file tmp "jvm-%m.profraw")
        jacoco (io/file tmp "jacoco.exec")
        agent (str "-J-javaagent:" (dependency-jar 'org.jacoco/org.jacoco.agent$runtime)
                   "=includes=ncad.kernel.*,destfile=" (.getCanonicalPath jacoco))
        native (io/file tmp "poles.profraw")
        merged (io/file tmp "kernel.profdata")
        json-file (io/file report "native.json")
        llvm (if (.startsWith (Loader/getPlatform) "macosx") ["xcrun"] [])]
    (try
      (run-command! ["clojure" "-M:build" "--coverage"])
      ;; Cloverage exits with -3 (253) when tests pass but coverage misses the threshold.
      (let [coverage-exit (run-command! (cond-> ["clojure" agent "-M:dev:coverage"]
                                            (seq args) (into ["--fail-threshold" "100"]))
                                          :profile jvm :allowed-exits #{0 253})]
        (run-command! ["clang++" "-std=c++17" "-O0" "-fprofile-instr-generate" "-fcoverage-mapping"
               (str "-I" (io/file root "native")) (str "-I" (io/file prefix "include/opencascade"))
               (io/file root "test-native/degenerate_edge.cpp") "-o" exe (str "-L" lib)
               (str "-Wl,-rpath," lib) "-lTKPrim" "-lTKTopAlgo" "-lTKBRep" "-lTKGeomBase"
               "-lTKG3d" "-lTKMath" "-lTKernel"])
        (run-command! [exe] :profile native)
        (let [profiles (filter #(.endsWith (.getName %) ".profraw") (.listFiles tmp))]
          (run-command! (concat llvm ["llvm-profdata" "merge" "-sparse"] profiles ["-o" merged])))
        (let [args (concat [(library "jniNative") "-object" (library "jniBounds") "-object" (library "jniVolume")
                            (str "-instr-profile=" merged) "-sources"] headers)]
          (run-command! (into llvm (concat ["llvm-cov" "report"] args)))
          (run-command! (into llvm (concat ["llvm-cov" "export" "--summary-only"] args)) :output json-file))
        (check-native! json-file headers)
        (run-command! ["java" "-jar" (dependency-jar 'org.jacoco/org.jacoco.cli$nodeps)
                       "report" jacoco "--classfiles" (io/file classes "ncad/kernel")
                       "--sourcefiles" (io/file root "java") "--html" (io/file report "java")
                       "--xml" (io/file report "java.xml")])
        (run-command! ["npm" "--prefix" "dev" "ci" "--ignore-scripts" "--no-audit" "--no-fund"])
        (let [web "bases/cad-api/resources/ncad/cad_api/web"
              tests (sort (filter #(.endsWith (.getName %) ".test.mjs") (file-seq (io/file "bases/cad-api/test"))))]
          (run-command! (concat ["node" "dev/node_modules/c8/bin/c8.js" "--all" "--src" web
                                 "--include" (str web "/**/*.mjs") "--exclude" "**/codemirror.mjs"
                                 "--reporter" "html" "--reporter" "text-summary" "--report-dir" (io/file report "javascript")
                                 "node" "--test"] tests)))
        (when-not (zero? coverage-exit)
          (throw (ex-info "Clojure coverage below threshold" {:report (str (io/file report "index.html"))}))))
      (finally
        (try (run-command! ["clojure" "-M:build"])
             (finally (run! io/delete-file (reverse (file-seq tmp)))))))))
