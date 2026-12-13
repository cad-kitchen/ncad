(ns ncad.git
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.lang ProcessBuilder ProcessBuilder$Redirect ProcessHandle]
           [java.io IOException]
           [java.net URI]
           [java.nio ByteBuffer]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.nio.file Files]
           [java.util Base64]
           [java.util.concurrent Semaphore TimeUnit]))

(def ^:private public-hosts #{"github.com" "gitlab.com" "bitbucket.org"})
(def ^:private fetch-slots (Semaphore. 2))
(def ^:private max-file-bytes (* 2 1024 1024))

(defn- fail! [status code message]
  (throw (ex-info message {:status status :code code})))

(defn config []
  {:local-repository (not-empty (System/getenv "NCAD_GIT_LOCAL_REPOSITORY"))
   :ssh-key (not-empty (System/getenv "NCAD_GIT_SSH_KEY_PATH"))
   :known-hosts (not-empty (System/getenv "NCAD_GIT_KNOWN_HOSTS_PATH"))
   :allowed-hosts (into public-hosts (comp (map str/trim) (remove empty?) (map str/lower-case))
                        (str/split (or (System/getenv "NCAD_GIT_ALLOWED_HOSTS") "") #","))})

(defn- path-parts? [s]
  (and (seq s)
       (every? #(and (re-matches #"[A-Za-z0-9_][A-Za-z0-9_.-]*" %)
                     (not (str/ends-with? % ".lock"))
                     (not (str/includes? % ".."))
                     (not (str/ends-with? % ".")))
               (str/split s #"/" -1))))

(defn github-https?
  "Whether a remote is a GitHub HTTPS repository URL eligible for token authentication."
  [remote]
  (let [[_ repository] (when (string? remote)
                         (re-matches #"https://(?i:github\.com)(?::443)?/[A-Za-z0-9-]+/([A-Za-z0-9_.-]+)/?" remote))]
    (and (some? repository) (not (#{"." ".."} repository)))))

(defn validate [{:keys [allowed-hosts allow-local? local-repository ssh-key known-hosts https-token]} {:keys [remote branch directory]}]
  (when-not (and (string? remote) (<= 1 (count remote) 1500))
    (fail! 422 :invalid-git-remote "Enter a Git repository URL."))
  (let [remote (str/trim remote)
        uri (try (URI. remote) (catch java.net.URISyntaxException _ nil))
        [scp host] (re-matches #"git@([A-Za-z0-9.-]+):[A-Za-z0-9_./-]+" remote)
        protocol (if scp "ssh" (some-> uri .getScheme))
        host (some-> (or host (some-> uri .getHost)) str/lower-case)
        allowed-port? (#{-1 (if (= "ssh" protocol) 22 443)} (some-> uri .getPort))]
    (when-not (or (and (or allow-local? local-repository) (= "file" protocol) (nil? (.getRawAuthority uri))
                       (nil? (.getRawQuery uri)) (nil? (.getRawFragment uri))
                       (some-> (.getPath uri) (str/starts-with? "/"))
                       (or allow-local? (= (.getCanonicalFile (io/file local-repository))
                                           (.getCanonicalFile (io/file uri)))))
                  (and host (contains? (or allowed-hosts public-hosts) host)
                       (or scp
                           (and allowed-port? (nil? (.getRawQuery uri)) (nil? (.getRawFragment uri))
                                (re-matches #"/[A-Za-z0-9_./-]+" (or (.getRawPath uri) ""))
                                (case protocol
                                  "https" (nil? (.getRawUserInfo uri))
                                  "ssh" (= "git" (.getRawUserInfo uri))
                                  false)))))
      (fail! 422 :invalid-git-remote "Use an HTTPS or Git SSH URL on a configured Git host, without credentials in the URL."))
    (when (and (= "ssh" protocol) (not (and ssh-key known-hosts)))
      (fail! 422 :git-ssh-unconfigured "Set the server's Git SSH key and known_hosts before connecting an SSH source."))
    (when (some? https-token)
      (when-not (github-https? remote)
        (fail! 422 :invalid-git-token-remote "Use a GitHub HTTPS repository URL with a token."))
      (when-not (and (string? https-token) (re-matches #"[\x21-\x7e]{1,2048}" https-token))
        (fail! 422 :invalid-git-token "Enter a valid GitHub access token.")))
    (when-not (and (string? branch) (<= (count branch) 200) (path-parts? branch))
      (fail! 422 :invalid-git-branch "Enter a valid branch name."))
    (when-not (or (nil? directory) (and (string? directory) (<= (count directory) 250)
                                       (or (empty? directory) (path-parts? directory))))
      (fail! 422 :invalid-git-directory "Enter a repository-relative directory or leave it empty."))
    {:remote remote :branch branch :directory (or directory "")}))

(defn- shell-quote [s]
  (str "'" (str/replace s "'" "'\"'\"'") "'"))

(defn- git! [{:keys [allow-local? ssh-key known-hosts https-token https-remote]} root output timeout max-output & args]
  (let [command (into ["git" "-c" "core.hooksPath=/dev/null" "-c" "http.followRedirects=false"] args)
        builder (doto (ProcessBuilder. ^java.util.List command)
                  (.directory root)
                  (.redirectOutput output)
                  (.redirectError ProcessBuilder$Redirect/DISCARD))
        env (.environment builder)]
    (.clear env)
    (.putAll env {"PATH" "/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin"
                  "GIT_CONFIG_NOSYSTEM" "1" "GIT_CONFIG_GLOBAL" "/dev/null" "GIT_TERMINAL_PROMPT" "0"
                  "GIT_ALLOW_PROTOCOL" (if allow-local? "https:ssh:file" "https:ssh")})
    (.put env "GIT_SSH_COMMAND"
          (str "ssh -F /dev/null -o BatchMode=yes -o StrictHostKeyChecking=yes -o GlobalKnownHostsFile=/dev/null"
               (when (and ssh-key known-hosts)
                 (str " -o IdentitiesOnly=yes -i " (shell-quote ssh-key)
                      " -o UserKnownHostsFile=" (shell-quote known-hosts)))))
    (when (and https-token (= "fetch" (first args)))
      (let [credentials (.getBytes (str "x-access-token:" https-token) StandardCharsets/UTF_8)
            authorization (str "Authorization: Basic " (.encodeToString (Base64/getEncoder) credentials))]
        ;; Scope the header to this repository and keep it in the child process environment.
        (.putAll env {"GIT_CONFIG_COUNT" "1"
                      "GIT_CONFIG_KEY_0" (str "http." https-remote ".extraHeader")
                      "GIT_CONFIG_VALUE_0" authorization})))
    (let [process (try (.start builder)
                       (catch IOException _ (fail! 503 :git-unavailable "Git is not available on the server.")))]
      (try
        (.close (.getOutputStream process))
        (when-not (.waitFor process timeout TimeUnit/SECONDS)
          (fail! 504 :git-timeout "The Git operation timed out."))
        (when-not (zero? (.exitValue process))
          (fail! 422 :git-read-failed "Could not read the Git branch. Check the URL, branch and server credentials."))
        (when (> (.length output) max-output)
          (fail! 422 :git-file-too-large "A Git file exceeds the size limit."))
        (finally
          (when (.isAlive process)
            (with-open [children (.descendants (.toHandle process))]
              (.forEach children (reify java.util.function.Consumer
                                   (accept [_ child] (.destroyForcibly ^ProcessHandle child)))))
            (.destroyForcibly process))))))
  (Files/readAllBytes (.toPath output)))

(defn text-content [^bytes content]
  (try
    (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                    (.onMalformedInput CodingErrorAction/REPORT))
                  (ByteBuffer/wrap content)))
    (catch java.nio.charset.CharacterCodingException _ nil)))

(defn- repository [config remote]
  (let [hash (.formatHex (java.util.HexFormat/of)
                         (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                  (.getBytes ^String remote StandardCharsets/UTF_8)))]
    (io/file (or (:root config) (System/getenv "NCAD_GIT_DIR") ".ncad/git") hash)))

(defn- with-repository [config remote operation]
  (let [root (repository config remote)
        output (java.io.File/createTempFile "ncad-git-" ".out")]
    (try
      (.mkdirs root)
      (operation (fn [seconds limit & args] (apply git! config root output seconds limit args)))
      (finally (io/delete-file output true)))))

(defn- pin! [config source revision]
  (let [{:keys [remote branch]
         :as source} (validate config source)
        config (assoc config :allow-local? (str/starts-with? remote "file:") :https-remote remote)]
    (when-not (.tryAcquire fetch-slots)
      (fail! 503 :git-busy "Git sync is busy. Try again shortly."))
    (try
      (with-repository config remote
        (fn [run]
          (let [ref (str "refs/tmp/" (random-uuid))]
            (run 5 4096 "init" "--quiet" "--bare" "--template=" ".")
            (run 45 4096 "fetch" "--quiet" "--depth=1" "--no-tags" "--no-write-fetch-head"
                 "--no-auto-maintenance" "--" remote (str (or revision (str "refs/heads/" branch)) ":" ref))
            (let [sha (str/trim (text-content (run 5 4096 "rev-parse" (str ref "^{commit}"))))]
              (run 5 4096 "update-ref" (str "refs/pins/" sha) sha)
              (run 5 4096 "update-ref" "-d" ref)
              (assoc source :commit sha)))))
      (finally (.release fetch-slots)))))

(defn fetch!
  "Fetch a branch into the bare cache without checkout or hooks."
  [config source]
  (pin! config source nil))

(defn entries
  "Use the pinned commit offline. Restore the exact SHA if the cache is missing."
  [config {:keys [remote directory commit] :as source}]
  (when-not (and (string? commit) (re-matches #"[a-f0-9]{40,64}" commit)
                 (or (empty? directory) (path-parts? directory)))
    (fail! 422 :invalid-git-revision "Invalid Git revision or directory."))
  (when-not (.isFile (io/file (repository config remote) "HEAD"))
    (pin! config source commit))
  (with-repository config remote
    (fn [run]
      (let [tree (str commit ":" directory)
            listing (try (run 10 (* 2 1024 1024) "ls-tree" "-rlz" tree)
                         (catch clojure.lang.ExceptionInfo e
                           (when-not (= :git-read-failed (:code (ex-data e))) (throw e))
                           (pin! config source commit)
                           (run 10 (* 2 1024 1024) "ls-tree" "-rlz" tree)))
            paths (or (text-content listing)
                      (fail! 422 :invalid-git-encoding "Git paths must contain UTF-8 text."))]
        (into (sorted-map)
              (for [line (str/split paths #"\u0000") :when (seq line)
                    :let [[info path] (str/split line #"\t" 2)
                          [mode _ sha size] (str/split info #"\s+")]]
                [path {:sha sha :size (parse-long size) :regular? (boolean (#{"100644" "100755"} mode))}]))))))

(defn readable? [{:keys [regular? size]}]
  (and regular? (<= size max-file-bytes)))

(defn blob [config {:keys [remote]} entry]
  (when (readable? entry)
    (with-repository config remote #(% 5 max-file-bytes "cat-file" "blob" (:sha entry)))))

(defn files [config source include?]
  (let [selected (filter (comp include? key) (entries config source))]
    (doseq [[path entry] selected]
      (when-not (:regular? entry)
        (fail! 422 :invalid-git-file (str path " must be a regular file."))))
    (when (or (> (count selected) 256)
              (> (reduce + 0 (map (comp :size val) selected)) (* 8 1024 1024))
              (some (complement (comp readable? val)) selected))
      (fail! 422 :git-file-too-large "Repository source files exceed the size limit."))
    (with-repository config (:remote source)
      (fn [run]
        (into {} (for [[path {:keys [sha]}] selected]
                   [path (or (text-content (run 5 max-file-bytes "cat-file" "blob" sha))
                             (fail! 422 :invalid-git-encoding "Git files must contain UTF-8 text."))]))))))

(defn prune-pins!
  "Offline cache maintenance. Only nCAD commit pins in an existing bare repository are eligible."
  [config remote retained apply?]
  (if-not (.isFile (io/file (repository config remote) "HEAD"))
    []
    (with-repository config remote
      (fn [run]
        (let [refs (text-content (run 15 (* 8 1024 1024) "for-each-ref" "--format=%(refname) %(objectname)" "refs/pins"))
              stale (vec (for [line (str/split-lines refs)
                               :let [[_ sha target] (re-matches #"refs/pins/([a-f0-9]{40,64}) ([a-f0-9]{40,64})" line)]
                               :when (and sha (= sha target) (not (retained sha)))]
                           sha))]
          (when apply?
            (doseq [sha stale] (run 5 4096 "update-ref" "-d" (str "refs/pins/" sha) sha))
            (run 300 65536 "gc" "--quiet" "--prune=2.weeks.ago"))
          stale)))))
