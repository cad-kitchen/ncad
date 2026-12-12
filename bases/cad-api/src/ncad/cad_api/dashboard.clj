(ns ncad.cad-api.dashboard
  (:require [ncad.cad-api.repositories :as repos])
  (:import [com.sun.management OperatingSystemMXBean]
           [java.lang.management ManagementFactory]
           [java.time Instant]))

(defn- system-memory [os]
  (when (instance? OperatingSystemMXBean os)
    (let [total (.getTotalMemorySize ^OperatingSystemMXBean os)
          free (.getFreeMemorySize ^OperatingSystemMXBean os)]
      (when (and (pos? total) (<= 0 free total))
        {:totalBytes total :freeBytes free}))))

(defn status [{:keys [projects store service]}]
  (let [repositories (try (repos/repository-count store)
                          (catch clojure.lang.ExceptionInfo e
                            (when-not (= :database-unavailable (:code (ex-data e))) (throw e))
                            nil))
        heap (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean))]
    {:sampledAt (str (Instant/now))
     :database (if (some? repositories) "available" "unavailable")
     :projects (count @projects)
     :repositories repositories
     :attachedProjects (count @(:connections service))
     :systemMemory (system-memory (ManagementFactory/getOperatingSystemMXBean))
     :jvm {:uptimeMs (.getUptime (ManagementFactory/getRuntimeMXBean))
           :heapUsedBytes (.getUsed heap)
           :heapCommittedBytes (.getCommitted heap)
           :heapMaxBytes (when (pos? (.getMax heap)) (.getMax heap))}}))
