(ns clara.explorer.dev.check-reflection
  "Compile every project namespace under `src/`, `test/`, and `dev/` with
   `*warn-on-reflection*` bound to `true`, failing on any namespace load
   failure or reflection warning in project code.

   Run via the `:check-reflection` alias in `deps.edn`:

     clojure -X:dev:test:check-reflection

   Or override options on the command line:

     clojure -X:dev:test:check-reflection :dirs '[\"src\"]' :verbose true

   `*warn-on-reflection*` must be bound in-process before requiring project
   namespaces: `user` sets it during `RT/doInit`, whose binding frame is
   popped before main/exec runs, and Clojure has no JVM property for it.
   This namespace intentionally requires no project namespaces so none are
   pre-compiled before `check!` binds `*warn-on-reflection*`."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.namespace.find :as ns-find])
  (:import [java.io PrintWriter StringWriter]))

(set! *warn-on-reflection* true)

(def ^:private default-dirs
  ["src" "test" "dev"])

(def ^:private default-path-prefix
  "clara/explorer/")

(def ^:private default-exclude
  #{'user})

(def ^:private self-ns
  (ns-name *ns*))

(defn- ->project-namespaces
  "Returns a sorted vector of namespace symbols found under `dirs`, excluding
   any symbols in `exclude`."
  [dirs exclude]
  (->> dirs
       (map io/file)
       (mapcat ns-find/find-namespaces-in-dir)
       (remove exclude)
       distinct
       sort
       vec))

(defn- load-namespaces!
  "Requires every symbol in `namespaces` with `*warn-on-reflection*` bound to
   `true` and `*err*` captured. Reloads `self-ns` so this namespace is
   recompiled under the same capture. Returns `{:failures [...] :err-output ...}`."
  [namespaces self-ns]
  (let [sw (StringWriter.)
        err-writer (PrintWriter. sw true)
        failures
        (binding [*warn-on-reflection* true
                  *err* err-writer]
          (reduce
           (fn [acc ns-sym]
             (try
               (if (= ns-sym self-ns)
                 (require ns-sym :reload)
                 (require ns-sym))
               acc
               (catch Throwable e
                 (conj acc {:ns ns-sym
                            :error (or (.getMessage e) (str e))}))))
           []
           namespaces))]
    (.flush err-writer)
    {:failures failures
     :err-output (str sw)}))

(defn- ->reflection-warnings
  "Extracts reflection warning lines from `err-output`, partitioned into
   `:project` (matching `path-prefix`) and `:external`."
  [err-output path-prefix]
  (let [warning-lines (into []
                            (filter #(str/includes? % "Reflection warning"))
                            (str/split-lines err-output))]
    {:project (into [] (filter #(str/includes? % path-prefix)) warning-lines)
     :external (into [] (remove #(str/includes? % path-prefix)) warning-lines)}))

(defn check!
  "Checks all namespaces under `:dirs` for load failures and reflection
   warnings matching `:path-prefix`. Throws `ex-info` (non-zero exit under
   `clojure -X`) if any load failure or project reflection warning is found.

   Options (all optional):
     :dirs        - source root directories to scan (default `[\"src\" \"test\" \"dev\"]`)
     :path-prefix - substring identifying project source paths (default `\"clara/explorer/\"`)
     :exclude     - set of namespace symbols to skip (default `#{user}`)
     :verbose     - when truthy, also print third-party reflection warnings"
  ([] (check! {}))
  ([{:keys [dirs path-prefix exclude verbose]
     :or {dirs default-dirs
          path-prefix default-path-prefix
          exclude default-exclude
          verbose false}}]
   (let [namespaces (->project-namespaces dirs exclude)]
     (when (empty? namespaces)
       (throw (ex-info (format "No namespaces found under %s" (pr-str dirs))
                       {:dirs dirs})))
     (println (format "Checking reflection across %d namespaces under %s..."
                      (count namespaces)
                      (str/join ", " dirs)))
     (let [{:keys [failures err-output]} (load-namespaces! namespaces self-ns)
           {:keys [project external]} (->reflection-warnings err-output path-prefix)]
       (when (and verbose (seq external))
         (println (format "External reflection warnings (%d, ignored):" (count external)))
         (doseq [line external]
           (println " " line)))
       (when (seq failures)
         (println "Error: some namespaces failed to load, so their reflection was not checked:")
         (doseq [{:keys [ns error]} failures]
           (println (format "  %s: %s" ns error)))
         (throw (ex-info (format "%d namespace(s) failed to load" (count failures))
                         {:failures failures})))
       (when (seq project)
         (println "Error: reflection warnings detected in project code:")
         (doseq [line project]
           (println " " line))
         (throw (ex-info (format "%d reflection warning(s) detected in project code"
                                 (count project))
                         {:warnings project})))
       (println (format "Reflection check passed (%d namespaces, 0 warnings in project code)."
                        (count namespaces)))
       {:ok true
        :checked (count namespaces)
        :external-warnings (count external)}))))
