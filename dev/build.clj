(ns build
  (:require [clojure.java.io :as io])
  (:import [javax.tools ToolProvider]
           [org.bytedeco.javacpp Loader]
           [org.bytedeco.javacpp.tools Builder]))

(defn occ-prefix []
  (.getCanonicalFile (io/file (or (System/getenv "OCC_PREFIX")
                                  ".cache/occt-8.0.1/install"))))

(defn- javac! [classes & sources]
  (when-not (zero? (.run (ToolProvider/getSystemJavaCompiler) nil nil nil
                         (into-array String (into ["--release" "21" "-classpath"
                                                   (str classes java.io.File/pathSeparator (System/getProperty "java.class.path"))
                                                   "-d" (str classes)]
                                                  (map str sources)))))
    (throw (ex-info "javac failed" {:sources sources}))))

(defn -main [& [instrument]]
  (let [root (io/file "libs/cad-kernel")
        prefix (occ-prefix)
        include (io/file prefix "include/opencascade")
        lib (io/file prefix "lib")
        classes (io/file root "target/classes")
        output (io/file classes "ncad/kernel" (Loader/getPlatform))
        sources (filter #(.endsWith (.getName %) ".java") (file-seq (io/file root "java")))]
    (when-not (.isFile (io/file include "HLRBRep_Algo.hxx"))
      (throw (ex-info "Set OCC_PREFIX to the OCCT 8 installation with TKHLR" {:prefix prefix})))
    (.mkdirs output)
    (apply javac! classes sources)
    (let [builder (doto (Builder.)
                    (.classPaths (into-array String [(str classes)]))
                    (.classesOrPackages (into-array String ["ncad.kernel.Native" "ncad.kernel.Volume" "ncad.kernel.Bounds"]))
                    (.property "platform.includepath" (str include java.io.File/pathSeparator
                                                           (.getCanonicalPath (io/file root "native"))))
                    (.property "platform.linkpath" (str lib))
                    (.outputDirectory output))]
      (when (= "--coverage" instrument)
        (.property builder "platform.compiler" "clang++"))
      (.compilerOptions builder
                        (into-array String (cond-> [(str "-Wl,-rpath," lib)]
                                             (= "--coverage" instrument)
                                             (into ["-O0" "-fprofile-instr-generate" "-fcoverage-mapping"]))))
      (.build builder))))
