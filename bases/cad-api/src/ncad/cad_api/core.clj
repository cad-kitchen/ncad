(ns ncad.cad-api.core
  (:require [com.stuartsierra.component :as component]
            [ncad.cad-api.builds :as builds]
            [ncad.cad-api.http :as routes]
            [ncad.cad-api.projects :as projects]
            [ncad.cad-api.repositories :as repos]
            [ncad.cad-api.store :as store]
            [ncad.cad-model.interface :as cad]
            [ncad.postgres :as pg]
            [org.httpkit.server :as http])
  (:import [java.net Inet4Address InetAddress]
           [java.util.concurrent CountDownLatch ExecutorService Executors TimeUnit])
  (:gen-class))

(set! *warn-on-reflection* true)

(defn- bind-address ^InetAddress [host]
  (let [^InetAddress address (when (re-matches #"(?:[0-9]{1,3}\.){3}[0-9]{1,3}" host)
                               (InetAddress/getByName host))]
    (when-not (and (instance? Inet4Address address)
                   (or (= host "127.0.0.1") (.isSiteLocalAddress address)))
      (throw (IllegalArgumentException. "Set NCAD_HTTP_BIND to 127.0.0.1 or a private IPv4 address.")))
    address))

(defrecord Postgres [config store]
  component/Lifecycle
  (start [this] (if store this (assoc this :store (store/open! config))))
  (stop [this] (when store (store/close! store)) (assoc this :store nil)))

(defrecord Builds [postgres projects service]
  component/Lifecycle
  (start [this]
    (if service this
        (let [{:keys [config store]} postgres]
          (swap! projects #(or % {}))
          (assoc this :service {:store store :projects projects
                                :connections (atom (repos/attachments store)) :closed (atom false)
                                :mesh-root (or (:mesh-root config) (System/getenv "NCAD_MESH_DIR") ".ncad/meshes")}))))
  (stop [this] (when service (builds/close! service)) (assoc this :service nil)))

(defrecord Http [address port write-token cad-model builds server executor session]
  component/Lifecycle
  (start [this]
    (if server this
        (let [session {:model cad-model :projects (:projects builds) :service (:service builds)
                       :write-token write-token :require-token? (or (some? write-token) (not (.isLoopbackAddress ^InetAddress address)))}
              bound-port (promise)
              executor (Executors/newVirtualThreadPerTaskExecutor)]
          (try
            (let [server (http/run-server
                          #(routes/handle session address @bound-port %)
                          {:ip (.getHostAddress ^InetAddress address) :port port
                           :max-body (max (* 600 1024) (routes/tree-request-limit))
                           :worker-pool executor :legacy-return-value? false})]
              (deliver bound-port (http/server-port server))
              (assoc this :server server :executor executor :session session))
            (catch Throwable e (.shutdownNow executor) (throw e))))))
  (stop [this]
    (when server
      (when-let [stopped (http/server-stop! server {:timeout 1000})]
        (deref stopped 1500 nil))
      (.shutdownNow ^ExecutorService executor)
      (.awaitTermination ^ExecutorService executor 1 TimeUnit/SECONDS))
    (assoc this :server nil :executor nil :session nil)))

(defn system [port config]
  (let [address (bind-address (or (:bind-address config) "127.0.0.1"))
        datasource (pg/datasource config)
        projects (atom {})
        token (not-empty (or (:write-token config) (System/getenv "NCAD_WRITE_TOKEN")))]
    (component/system-map
     :postgres (map->Postgres {:config (assoc config :datasource datasource)})
     ;; The shared datasource is migrated by Postgres before the model opens its WAL.
     :cad-model (component/using (cad/cad-model (assoc config :migrated-datasource datasource)
                                                (projects/replay projects)) [:postgres])
     :builds (component/using (map->Builds {:projects projects}) [:postgres :cad-model])
     :http (component/using (map->Http {:address address :port port :write-token token}) [:cad-model :builds]))))

(defn start!
  ([] (start! 8092))
  ([port] (start! port (assoc (pg/env-config) :bind-address (System/getenv "NCAD_HTTP_BIND"))))
  ([port config]
   (try
     (let [running (component/start (system port config))
           {:keys [server ^InetAddress address session]} (:http running)]
       {:system running :server server :session session
        :host (.getHostAddress address) :port (http/server-port server)})
     (catch clojure.lang.ExceptionInfo e
       (when-let [partial (:system (ex-data e))] (component/stop partial))
       (throw (or (ex-cause e) e))))))

(defn stop! [{:keys [system]}]
  (component/stop system)
  nil)

(defn -main [& [port]]
  (let [service (start! (if port (Integer/parseInt port) 8092))
        done (CountDownLatch. 1)]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. ^Runnable (fn [] (try (stop! service) (finally (.countDown done))))))
    (println (str "nCAD viewer · http://" (:host service) ":" (:port service)))
    (.await done)))
