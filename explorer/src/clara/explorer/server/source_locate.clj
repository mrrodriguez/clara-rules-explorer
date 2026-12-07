(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.server.source-locate
  "Shared source-root file locator for JVM and babashka.

   Walks explicit root directories in order for namespace-munged `.clj`/`.cljc` candidates,
   validates each candidate's top-level `ns` form via `clara.explorer.server.source-parse`, and
   positions the target production via `clara.explorer.server.source-context`.

   Project-root discovery, configured roots, open-buffer enumeration, jar opening, and UI behavior
   stay in the editors; open modified buffers continue to use `source-context/find-production-position`
   on their live buffer text."
  (:require [clara.explorer.server.source-context :as source-context]
            [clara.explorer.server.source-parse :as source-parse]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io File)
           (java.nio.file Files)))

(def default-skip-directories
  "Directory names skipped by default during source-root walks (compile output and vendor trees)."
  ["node_modules" "target" "out"])

(def default-production-macros
  "Built-in production macros used when a request omits `:production-macros`."
  {"defrule" :rule
   "defquery" :query})

(defn ns->relative-path
  "`ns-name`'s source path relative to a source directory, without an extension.
   Dots become `/` separators and hyphens become `_`, as Clojure munges namespaces."
  [ns-name]
  (-> ns-name
      (str/replace "." "/")
      (str/replace "-" "_")))

(defn- production->ns
  "The namespace part of a qualified production name (`\"my.ns/my-rule\"` → `\"my.ns\"`), or nil."
  [production]
  (when (string? production)
    (when-let [slash (str/index-of production "/")]
      (when (pos? slash)
        (subs production 0 slash)))))

(defn- normalize-path
  "Path string with `/` separators for suffix matching and depth counting."
  [^String path]
  (if (= File/separator "/")
    path
    (str/replace path File/separator "/")))

(defn- count-path-depth
  "Number of `/` separators in `normalized-path`, for shallowest-first ordering."
  [^String normalized-path]
  (let [n (.length normalized-path)]
    (loop [i 0
           slashes 0]
      (if (>= i n)
        slashes
        (recur (inc i)
               (if (= \/ (.charAt normalized-path i))
                 (inc slashes)
                 slashes))))))

(defn- descend-directory?
  "Whether the walk should enter subdirectory `dir`. Dot-directories, names in `skip-set`,
   symlinked subdirectories, and unreadable directories are skipped."
  [^File dir skip-set]
  (let [name (.getName dir)]
    (and (not (str/starts-with? name "."))
         (not (contains? skip-set name))
         (not (Files/isSymbolicLink (.toPath dir)))
         (.canRead dir))))

(defn- matches-ns-suffix?
  "Whether `normalized-path` ends with `/<rel>.clj` or `/<rel>.cljc`."
  [^String normalized-path ^String clj-suffix ^String cljc-suffix]
  (or (str/ends-with? normalized-path clj-suffix)
      (str/ends-with? normalized-path cljc-suffix)))

(defn- step-dir-entry
  "Advance `[stack found]` for one directory entry `child` under `walk-cfg`."
  [{:keys [skip-set clj-suffix cljc-suffix]} [stack found] ^File child]
  (cond
    (.isDirectory child)
    (if (descend-directory? child skip-set)
      [(conj stack child) found]
      [stack found])

    (.isFile child)
    (let [path (.getPath child)
          norm (normalize-path path)]
      (if (matches-ns-suffix? norm clj-suffix cljc-suffix)
        [stack (conj! found path)]
        [stack found]))

    :else
    [stack found]))

(defn- sort-candidates
  "Sort candidate paths shallowest first, then lexicographically by normalized path."
  [paths]
  (->> paths
       (sort-by (fn [path]
                  (let [norm (normalize-path path)]
                    [(count-path-depth norm) norm])))
       vec))

(defn- walk-root-candidates
  "Files at any depth under `root` matching `rel`.clj or `rel`.cljc, sorted shallowest first
   then lexicographically by path."
  [root rel skip-set]
  (when (and (string? root) (not (str/blank? root)))
    (let [^File root-file (io/file root)]
      (when (and (.isDirectory root-file) (.canRead root-file))
        (let [walk-cfg {:skip-set skip-set
                        :clj-suffix (format "/%s.clj" rel)
                        :cljc-suffix (format "/%s.cljc" rel)}]
          (loop [stack [root-file]
                 found (transient [])]
            (if (empty? stack)
              (-> found persistent! sort-candidates)
              (let [^File dir (peek stack)
                    rest-stack (pop stack)
                    entries (.listFiles dir)]
                (if-not entries
                  (recur rest-stack found)
                  (let [[next-stack next-found]
                        (reduce #(step-dir-entry walk-cfg %1 %2)
                                [rest-stack found]
                                entries)]
                    (recur next-stack next-found)))))))))))

(defn find-candidates
  "Candidate files under `roots` that could hold `ns-name`: `roots` in order, shallowest first
   then lexicographical path within each root.

   When `skip-directories` is nil, `default-skip-directories` applies; an empty collection skips
   nothing except dot-directories."
  [ns-name roots skip-directories]
  (if (or (not (string? ns-name)) (str/blank? ns-name) (empty? roots))
    []
    (let [rel (ns->relative-path ns-name)
          skip-set (set (if (nil? skip-directories)
                          default-skip-directories
                          skip-directories))]
      (into []
            (mapcat #(walk-root-candidates % rel skip-set))
            roots))))

(defn- read-source-file
  "Read UTF-8 text of `path`, or nil when unreadable."
  [^String path]
  (try
    (slurp path :encoding "UTF-8")
    (catch Exception _ nil)))

(defn locate-production
  "Locate `production`'s source file under `roots` and find its opening position.

   The request is `clara.explorer.server.schema/LocateProductionInput`: `:roots` (in priority
   order), optional `:ns` (defaults to `:production`'s namespace), optional `:production`, optional
   `:production-macros`, and optional `:skip-directories` (nil uses `default-skip-directories`;
   empty skips only dot-directories).

   Stops at the first candidate whose top-level `ns` form declares the target namespace:
   - `{:file path :line L :column C}` when `:production` is found in that file;
   - `{:file path :position-error :not-found | :unreadable-source}` when the namespace's file
     exists under `:roots` but `:production` cannot be positioned in it;
   - `{:file path}` when `:production` is omitted;
   - `{:error :not-found}` when no file under `:roots` declares the target namespace."
  [{:keys [roots ns production production-macros skip-directories]}]
  (let [target-ns (or (when (and (string? ns) (not (str/blank? ns))) ns)
                      (production->ns production))]
    (if (or (nil? target-ns) (empty? roots))
      {:error :not-found}
      (let [candidates (find-candidates target-ns roots skip-directories)]
        (or (some (fn [path]
                    (when-let [source (read-source-file path)]
                      (when (= target-ns (source-parse/find-ns-name source))
                        (if (and (string? production) (not (str/blank? production)))
                          (let [macros (if (nil? production-macros)
                                         default-production-macros
                                         production-macros)
                                pos (source-context/find-production-position
                                     {:source source
                                      :production production
                                      :production-macros macros})]
                            (if-let [err (:error pos)]
                              {:file path :position-error err}
                              {:file path
                               :line (:line pos)
                               :column (:column pos)}))
                          {:file path}))))
                  candidates)
            {:error :not-found})))))
