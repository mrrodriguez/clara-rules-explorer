(ns clara.explorer.ns-deps
  "Static namespace dependencies shared by `core` and `analyze.synth`.

   Data-first builders over a live `Namespace` object: each `->ns-…` fn
   returns plain data (vectors/maps of symbols); `analyze.synth` projects
   that data into `(ns …)` clause syntax, and `core/->rulebase-analysis`
   composes it into the top-level `:ns-deps` entry via `->ns-deps`.

   `parse-ns-source` is the static counterpart: it reads an `ns` form's text
   through `clara.explorer.ns-form-reader` (the shared grammar) and projects
   it onto the same `NsDepEntry`, expanding `:refer :all` against the required
   namespace's live publics.

   The leaf requires only `clojure.java.io`, `clojure.string`, `schema.core`,
   and `clara.explorer.ns-form-reader` — never `analyze` or `core` — so both
   can depend on it without a cycle."
  (:require [clara.explorer.ns-form-reader :as ns-form-reader]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [schema.core :as s]))

(s/defschema NsRequireEntry
  "One `:require` mapping.  `:refers` is the sorted vector of referred
   symbols.  A refer-all spec (`:refer :all`, bare `:use`) is expanded to
   the required namespace's public vars, so the vector is always homogeneous;
   a spec that refers nothing produces no entry at all."
  {:ns-name-sym s/Symbol
   :refers [s/Symbol]})

(s/defschema NsAliasEntry
  {:ns-name-sym s/Symbol
   :alias-sym s/Symbol})

(s/defschema NsDepEntry
  {:require [NsRequireEntry]
   :aliases [NsAliasEntry]
   :imports [s/Symbol]
   :refer-clojure {:excludes [s/Symbol]
                   :renames {s/Symbol s/Symbol}}
   :unmapped-default-imports [s/Symbol]})

(s/defschema NsDepsOptions
  "Options for `->ns-deps` — checked as the function's argument schema
   (test-time via `schema.test/validate-schemas`, not at runtime).
   `:base-source-fn` is `(fn [ns-sym] -> source-str-or-nil)`; when absent
   the classpath (`io/resource`, `.clj`/`.cljc`) is consulted."
  {:ns-syms [s/Symbol]
   (s/optional-key :base-source-fn) (s/maybe (s/=> (s/maybe s/Str) s/Symbol))})

(s/defschema NsDepsMap
  "`->ns-deps` return: `{ns-name-sym NsDepEntry, ...}` as a sorted-map."
  {s/Symbol NsDepEntry})

;; ---------------------------------------------------------------------------
;; var-meta readers
;; ---------------------------------------------------------------------------

(defn- get-var-ns-name
  "Returns the namespace name of a var's metadata `:ns`."
  [v]
  (ns-name (:ns (meta v))))

(defn- get-var-name
  "Returns the name symbol from a var's metadata."
  [v]
  (:name (meta v)))

;; ---------------------------------------------------------------------------
;; data builders (live Namespace object path)
;; ---------------------------------------------------------------------------

(defn ->ns-required
  "Returns a sorted vector of `[{:ns-name-sym … :refers […] } …]` — one entry per namespace with at
  least one referred var (`clojure.core` excluded, as with the `:require` clause projection).
  `:refers` is sorted; an entry exists only when the ns is referred, so it is never empty."
  [nsobj]
  (let [refers (into []
                     (comp (remove #(= 'clojure.core
                                       (get-var-ns-name (val %)))))
                     (ns-refers nsobj))
        refer-groups (group-by (fn [[_ v]] (get-var-ns-name v)) refers)]
    (->> refer-groups
         (mapv (fn [[target kvs]]
                 {:ns-name-sym target
                  :refers (->> kvs (map first) sort vec)}))
         (sort-by (comp str :ns-name-sym))
         vec)))

(defn ->ns-aliases
  "Returns a sorted vector of `[{:ns-name-sym … :alias-sym …} …]` from
   `ns-aliases`, sorted by `(str alias-sym)`."
  [nsobj]
  (->> (ns-aliases nsobj)
       (mapv (fn [[a target]]
               {:ns-name-sym (ns-name target)
                :alias-sym a}))
       (sort-by (comp str :alias-sym))
       vec))

(defn- default-import?
  "True when `simple-name` resolves to exactly `cls` in
   `RT/DEFAULT_IMPORTS`.  Compares the fully-qualified class (package
   included) rather than the simple name alone, so an explicitly imported
   class whose simple name collides with a default import is preserved."
  [simple-name ^Class cls]
  (when-let [^Class default-cls (get clojure.lang.RT/DEFAULT_IMPORTS simple-name)]
    (= default-cls cls)))

(defn ->ns-imports
  "Returns a sorted vector of fully-qualified class-name symbols imported by
   the namespace, *after* excluding exactly the `RT/DEFAULT_IMPORTS` set
   (full-class comparison, so explicitly imported non-default classes —
   e.g. `java.lang.StackWalker`, or any class whose simple name collides
   with a default — are preserved)."
  [nsobj]
  (->> (ns-imports nsobj)
       (remove (fn [[simple-name ^Class cls]] (default-import? simple-name cls)))
       (mapv (fn [[_ ^Class c]] (symbol (.getName ^Class c))))
       sort
       vec))

(defn ->ns-refer-clojure
  "Returns `{:excludes [...] :renames {...}}` describing how the given
   namespace deviates from the default `clojure.core` mappings. Excludes
   are `clojure.core` publics not present in the ns; renames map the local
   symbol to the fully-qualified core var symbol (e.g. `{my-map
   clojure.core/map}`). Both halves always present (empty vec / empty map
   when no deviation)."
  [nsobj]
  (let [core-publics (->> 'clojure.core ns-publics keys set)
        core-entries (into {}
                           (filter (fn [[_ v]]
                                     (and (var? v)
                                          (= 'clojure.core (get-var-ns-name v)))))
                           (ns-map nsobj))
        present-core-names (into #{} (map (comp get-var-name val)) core-entries)]
    {:excludes (->> core-publics (remove present-core-names) sort vec)
     :renames (into {}
                    (comp (remove (fn [[sym v]] (= sym (get-var-name v))))
                          (map (fn [[sym v]]
                                 [sym (symbol (str (get-var-ns-name v))
                                              (str (get-var-name v)))])))
                    core-entries)}))

(defn ->ns-unmapped-default-imports
  "Returns the sorted vector of default `java.lang.*` import symbols missing
   from the given namespace (possible only via dynamic `ns-unmap`)."
  [nsobj]
  (let [imported (-> nsobj ns-imports keys set)]
    (->> clojure.lang.RT/DEFAULT_IMPORTS
         keys
         (remove imported)
         sort
         vec)))

(s/defn ->ns-deps-entry :- NsDepEntry
  "Composes the five data fns into one `NsDepEntry` for a live `Namespace`
   object (the runtime-object path of `->ns-deps`)."
  [nsobj]
  {:require (->ns-required nsobj)
   :aliases (->ns-aliases nsobj)
   :imports (->ns-imports nsobj)
   :refer-clojure (->ns-refer-clojure nsobj)
   :unmapped-default-imports (->ns-unmapped-default-imports nsobj)})

;; ---------------------------------------------------------------------------
;; ns-header parser (classpath-source path)
;; ---------------------------------------------------------------------------

(defn- ns->resource-base
  "Maps a namespace symbol to a classpath resource path (dots to slashes,
   hyphens to underscores — how Clojure resolves ns to file)."
  [ns-sym]
  (-> (name ns-sym)
      (str/replace "-" "_")
      (str/replace "." "/")))

(defn- find-ns-resource
  "Finds the classpath resource for a namespace symbol (`.clj`/`.cljc`)."
  [ns-sym]
  (let [base (ns->resource-base ns-sym)]
    (or (io/resource (str base ".clj"))
        (io/resource (str base ".cljc")))))

(defn- default-base-source-fn
  "Reads the classpath source for `ns-sym`, or nil when absent/unreadable
   (the caller falls back to the runtime path)."
  [ns-sym]
  (try
    (some-> (find-ns-resource ns-sym) slurp)
    (catch Exception _ nil)))

(defn- apply-rename
  "Applies a `:rename {orig new}` map to a refer sym vector. Rename keys
   outside the refer set are ignored — without `:refer` the spec refers
   nothing."
  [rename-map refers]
  (if (map? rename-map)
    (mapv (fn [s] (get rename-map s s)) refers)
    (vec refers)))

(defn- ->ns-public-syms
  "Sorted public var symbols of the loaded namespace named `ns-sym`; empty
   when that namespace is not loaded.  This is how a refer-all spec
   (`:refer :all`, bare `:use`) is expanded: `:all` *means* the required
   namespace's publics, so both the source and runtime paths yield the same
   concrete refer set."
  [ns-sym]
  (if-let [nsobj (find-ns ns-sym)]
    (->> (ns-publics nsobj) keys sort vec)
    []))

(defn- merge-requires
  "Merges require entries by ns (union of refers) and sorts by ns name."
  [entries]
  (->> entries
       (group-by :ns-name-sym)
       (mapv (fn [[target es]]
               {:ns-name-sym target
                :refers (->> es (mapcat :refers) distinct sort vec)}))
       (sort-by (comp str :ns-name-sym))
       vec))

(defn- model->require-entries
  "The `:require` vector for a parsed `ns` model: explicit refers grouped by
   target namespace, plus each refer-all spec expanded to that namespace's
   live publics (minus `:exclude`, with `:rename` applied).  Refer-all is the
   one policy this projection adds over `clara.explorer.ns-form-reader`, which
   cannot know a namespace's publics from text alone."
  [{:keys [refers refer-all]}]
  (let [by-ns (reduce-kv (fn [m local {:keys [ns]}]
                           (update m ns (fnil conj []) local))
                         {}
                         refers)
        explicit (into []
                       (map (fn [[target locals]]
                              {:ns-name-sym target :refers (vec (sort locals))}))
                       by-ns)
        expanded (into []
                       (map (fn [{:keys [ns exclude rename]}]
                              {:ns-name-sym ns
                               :refers (->> (->ns-public-syms ns)
                                            (remove (set exclude))
                                            (apply-rename rename)
                                            sort
                                            vec)}))
                       refer-all)]
    (merge-requires (into explicit expanded))))

(defn- model->aliases
  "The `:aliases` vector for a parsed `ns` model, sorted by alias name."
  [aliases]
  (->> aliases
       (map (fn [[alias-sym target]] {:ns-name-sym target :alias-sym alias-sym}))
       (sort-by (comp str :alias-sym))
       vec))

(defn- model->refer-clojure
  "Folds the parsed `:refer-clojure` clauses into `{:excludes :renames}`.
   `:only` becomes the complement over live `clojure.core` publics — the same
   set the runtime path derives — and `:rename {orig local}` inverts to
   `{local clojure.core/orig}`."
  [clause-opts]
  (let [{:keys [excludes renames]}
        (reduce (fn [acc {:keys [exclude only rename]}]
                  (let [excluded (if (sequential? only)
                                   (->> (ns-publics 'clojure.core)
                                        keys
                                        (remove (set only)))
                                   [])]
                    (cond-> (update acc :excludes into (concat excluded exclude))
                      (map? rename)
                      (update :renames merge
                              (into {}
                                    (map (fn [[orig local]]
                                           [local (symbol "clojure.core" (name orig))]))
                                    rename)))))
                {:excludes [] :renames {}}
                clause-opts)]
    {:excludes (->> excludes distinct sort vec)
     :renames renames}))

(s/defn parse-ns-source :- (s/maybe NsDepEntry)
  "Parses an ns header source string into an `NsDepEntry` — the static
   counterpart of `->ns-deps-entry`. The grammar lives in
   `clara.explorer.ns-form-reader`; this projects it: `:as` specs feed
   `:aliases`, explicit refers feed `:require`, both `:import` shapes feed a
   flat `:imports` vector, and `:refer-clojure` feeds `{:excludes :renames}`.
   A refer-all spec (`:refer :all`, bare `:use`) is expanded to the required
   namespace's public vars (its live `ns-publics`); a spec that refers
   nothing (bare `:require`, `:refer []`) produces no `:require` entry.
   `:unmapped-default-imports` is always empty here (a header cannot express
   dynamic `ns-unmap`); `->ns-deps` fills it from the live ns when present.
   Returns nil when the source does not start with an `(ns …)` form.

   `.cljc` note: headers read with `:features #{:clj}`, matching kondo's
   effective `:lang :clj` view; deps expressed only for other platforms are
   skipped, shared (unconditional) specs are included as-is."
  [source-str :- s/Str]
  (when-let [model (ns-form-reader/->ns-form-model source-str)]
    {:require (model->require-entries model)
     :aliases (model->aliases (:aliases model))
     :imports (->> (:imports model) distinct sort vec)
     :refer-clojure (model->refer-clojure (:refer-clojure model))
     :unmapped-default-imports []}))

(def ^:private empty-entry
  {:require []
   :aliases []
   :imports []
   :refer-clojure {:excludes [] :renames {}}
   :unmapped-default-imports []})

(s/defn ^:private runtime-or-missing :- NsDepEntry
  "Runtime-path entry for `ns-sym`, or an empty entry plus a `tap>` report
   when the ns is not loaded either."
  [ns-sym :- s/Symbol]
  (if-let [nsobj (find-ns ns-sym)]
    (->ns-deps-entry nsobj)
    (do (tap> {:event :clara-rules/ns-deps-missing
               :ns ns-sym})
        empty-entry)))

(defn- unmapped-default-imports-for
  "`:unmapped-default-imports` for `ns-sym` from the live namespace, or an
   empty vector when it is not loaded."
  [ns-sym]
  (if-let [nsobj (find-ns ns-sym)]
    (->ns-unmapped-default-imports nsobj)
    []))

(s/defn ^:private ns-dep-for-ns :- NsDepEntry
  "One `NsDepEntry` for `ns-sym`: the parsed classpath source when present
   (with `:unmapped-default-imports` from the live ns when loaded), else the
   runtime path. An unparseable source falls back to the runtime path."
  [ns-sym :- s/Symbol
   base-source-fn :- (s/=> (s/maybe s/Str) s/Symbol)]
  (let [source (try (base-source-fn ns-sym)
                    (catch Exception _ nil))]
    (if (nil? source)
      (runtime-or-missing ns-sym)
      (if-let [parsed (parse-ns-source source)]
        (assoc parsed :unmapped-default-imports
               (unmapped-default-imports-for ns-sym))
        (runtime-or-missing ns-sym)))))

(s/defn ->ns-deps :- NsDepsMap
  "Maps `ns-syms` to `NsDepEntry` (a sorted-map by ns name): the parsed
   classpath source when present, else the live `Namespace` object, else an
   empty entry with a `:clara-rules/ns-deps-missing` `tap>` report."
  [{:keys [ns-syms base-source-fn]} :- NsDepsOptions]
  (let [base-source-fn (or base-source-fn default-base-source-fn)]
    (into (sorted-map)
          (map (fn [ns-sym] [ns-sym (ns-dep-for-ns ns-sym base-source-fn)]))
          ns-syms)))
