(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.ns-form-reader
  "The `(ns …)` grammar, read once as plain data.

   Different consumers need to read an `(ns …)` form's text for different purposes, eg.

   - `clara.explorer.ns-deps/parse-ns-source` projects it into an `NsDepEntry` for the analysis
  (`:ns-deps`) and for `clara.explorer.analyze.synth`, expanding `:refer :all` against the required
  namespace's live publics;

   - `clara.explorer.server.editor.ns-form` projects it into a token-resolution model, keeping `:refer
  :all` as namespace names — offline there is no live namespace to expand, and the analysis is the
  symbol table.

   The 'grammar' of the parsed form is therefore parsed here once. This namespace is pure form
  reading. It does not load a namespace, interact with the filesystem, or expand a refer-all;
  those policies belong to the projections."
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Reading
;; ---------------------------------------------------------------------------

(def ^:private read-options
  {:read-cond :allow :features #{:clj} :eof ::eof})

(defn- read-first-form
  "The first form of `text`, or nil when `text` is blank, unreadable, or empty. `:features #{:clj}`
  picks the `:clj` branch of a reader conditional, matching kondo's effective `:lang :clj` view,
  and `*default-data-reader-fn*` reads an unknown tag as a `tagged-literal` data value instead of
  throwing, so a custom tag in the `ns` metadata — or inside a form `#_` discards — never prevents
  reading the clauses."
  [text]
  (binding [*read-eval* false
            *default-data-reader-fn* tagged-literal]
    (try
      (let [form (read-string read-options text)]
        (when-not (= form ::eof)
          form))
      (catch Throwable _ nil))))

(defn- ->ns-form
  "The `(ns …)` form that starts `source-str`, or nil when the first readable form is not one. A
  whole source file works as well as the form's own text: only the first form is read."
  [source-str]
  (when (string? source-str)
    (let [form (read-first-form source-str)]
      (when (and (seq? form) (#{'ns 'clojure.core/ns} (first form)))
        form))))

(defn- ->ns-clauses
  "The clause seqs of an `ns` form (`(:require …)`, `(:import …)`, …), skipping the name, an
  optional docstring, and an optional attr-map."
  [ns-form]
  (let [forms (rest ns-form)
        forms (if (symbol? (first forms)) (rest forms) forms)
        forms (if (string? (first forms)) (rest forms) forms)
        forms (if (map? (first forms)) (rest forms) forms)]
    (filterv #(and (sequential? %) (keyword? (first %))) forms)))

;; ---------------------------------------------------------------------------
;; Libspecs
;; ---------------------------------------------------------------------------

(defn- ->libspec-options
  "The flat option map of one libspec tail (`:as a :refer [...] …`) or of a `:refer-clojure`
  clause body. Only keyword-headed pairs are read, so `:as` / `:refer` / `:only` / `:exclude` /
  `:rename` survive as written."
  [opts]
  (into {}
        (comp (map vec) (filter (fn [[k _]] (keyword? k))))
        (partition 2 opts)))

(defn- libspec-tail?
  "True when a spec's tail is made of libspecs — symbols or collections — which is what tells a
  prefix list (`[a.b [c :as c]]`, `(a.b c)`) from a plain `[lib …opts]` libspec, whose tail is
  keywords and option values."
  [tail]
  (and (seq tail)
       (every? #(or (symbol? %) (sequential? %)) tail)))

(declare ->libspecs)

(defn- ->prefixed-libspec
  "One sub-libspec of a prefix list, resolved against `prefix`: a bare symbol, a `[sub …opts]`
  vector, or a nested prefix list."
  [prefix sub]
  (cond
    (symbol? sub) [[(symbol (format "%s.%s" prefix (name sub))) nil]]

    (and (sequential? sub) (symbol? (first sub)))
    (let [head (symbol (format "%s.%s" prefix (name (first sub))))
          tail (rest sub)]
      (if (libspec-tail? tail)
        (into [] (mapcat #(->prefixed-libspec head %)) tail)
        [[head (->libspec-options tail)]]))

    :else nil))

(defn- ->libspecs
  "Yields `[target options]` pairs for one `:require` / `:use` spec: a bare symbol, a
  `[target …opts]` vector, or a prefix list — `(prefix sub …)` / `[prefix sub …]`, where each sub
  is a symbol or a `[sub …opts]` vector and the target is `prefix.sub`."
  [spec]
  (cond
    (symbol? spec) [[spec nil]]

    (and (sequential? spec) (symbol? (first spec)))
    (let [[head & tail] spec]
      (if (libspec-tail? tail)
        (into [] (mapcat #(->prefixed-libspec head %)) tail)
        [[head (->libspec-options tail)]]))

    :else []))

;; ---------------------------------------------------------------------------
;; The model
;; ---------------------------------------------------------------------------

(defn- ->refer-candidates
  "The refer list a libspec names, before renames: an explicit `:refer` list, `:all` for
  `:refer :all`, the `:only` list (`:use`'s spelling of an explicit refer), else the clause's
  `default-refers` (`nil` for `:require`, `:all` for `:use`)."
  [{:keys [refer only]} default-refers]
  (cond
    (sequential? refer) refer
    (= :all refer) :all
    (sequential? only) only
    :else default-refers))

(defn- ->model-with-libspec
  "Adds one resolved libspec (`{:ns target :as … :refer …}`, see `->resolved-libspec`) to `model`:

  - `:as` → one `:aliases` entry, `:as-alias` → one `:as-aliases` entry (kept apart because
    `:as-alias` does not require the namespace, so a dependency projection must not treat it as
    one);
  - an explicit refer list, with `:rename` applied → one `:refers` entry per local name;
  - a refer-all spec (an explicit `:refer :all`, or a bare `:use`) → one `:refer-all` entry
    carrying the namespace plus its `:exclude` and `:rename`, which the consumer applies to
    whatever it expands the namespace to."
  [model libspec default-refers]
  (let [{:keys [ns as as-alias rename exclude]} libspec
        rename (or rename {})
        raw-refers (->refer-candidates libspec default-refers)
        explicit (when (sequential? raw-refers)
                   (into {}
                         (keep (fn [original]
                                 (when (symbol? original)
                                   [(get rename original original)
                                    {:ns ns :name original}])))
                         raw-refers))]
    (cond-> model
      (symbol? as) (assoc-in [:aliases as] ns)
      (symbol? as-alias) (assoc-in [:as-aliases as-alias] ns)
      (seq explicit) (update :refers merge explicit)
      (= :all raw-refers) (update :refer-all conj {:ns ns
                                                   :exclude (set (filter symbol? exclude))
                                                   :rename rename}))))

(defn- ->import-specs
  "The fully-qualified class symbols of one `:import` spec: a lone dotted class symbol, or a
  `(package Class …)` list."
  [spec]
  (cond
    (symbol? spec) [spec]

    (and (sequential? spec) (seq spec))
    (let [[package & classes] spec]
      (when (symbol? package)
        (into []
              (comp (filter symbol?)
                    (map (fn [class-sym] (symbol (format "%s.%s" (name package)
                                                         (name class-sym))))))
              classes)))

    :else nil))

(defn- ->resolved-libspec
  "One `[target options]` pair from `->libspecs`, with the target folded in as `:ns`."
  [[target options]]
  (assoc (or options {}) :ns target))

(defn- ->model-with-clause
  [model clause]
  (let [[head & specs] clause]
    (case head
      :require (reduce (fn [m libspec] (->model-with-libspec m libspec nil))
                       model
                       (into [] (comp (mapcat ->libspecs) (map ->resolved-libspec)) specs))

      :use (reduce (fn [m libspec] (->model-with-libspec m libspec :all))
                   model
                   (into [] (comp (mapcat ->libspecs) (map ->resolved-libspec)) specs))

      :import (update model :imports into (mapcat ->import-specs specs))

      :refer-clojure (update model :refer-clojure conj (->libspec-options specs))

      model)))

(defn ->ns-form-model
  "The parsed shape of an `(ns …)` form's text, or nil when the text is missing, unreadable, or not
  an `ns` form. A whole source file works as well as the form's own text.

  `:ns-name` is the namespace the form names (nil when it names none — a consumer may fall back).
  `:aliases` maps an `:as` alias symbol to its target namespace symbol; `:as-aliases` does the
  same for `:as-alias`, kept separate because that form requires nothing. `:refers` maps a local
  name, after renames, to `{:ns target-ns-sym :name original-sym}`. `:refer-all` lists, in form
  order, `{:ns :exclude :rename}` entries for specs whose refer set cannot be known from the text
  alone. `:imports` is every imported class symbol as written. `:refer-clojure` is the raw option
  map of each `(:refer-clojure …)` clause, in form order (`:only` is not resolved here; that needs
  the live `clojure.core` publics)."
  [source-str]
  (when-let [form (->ns-form source-str)]
    (let [ns-name (let [candidate (second form)]
                    (when (symbol? candidate) candidate))]
      (reduce ->model-with-clause
              {:ns-name ns-name
               :aliases {}
               :as-aliases {}
               :refers {}
               :refer-all []
               :imports []
               :refer-clojure []}
              (->ns-clauses form)))))

;; ---------------------------------------------------------------------------
;; Class-name helpers
;; ---------------------------------------------------------------------------

(defn class-sym->package
  "The package portion of a fully-qualified class-name symbol — everything before its last dot —
  or the empty string for a class in the default package."
  [fq-sym]
  (let [n (name fq-sym)
        idx (str/last-index-of n ".")]
    (if idx (subs n 0 idx) "")))

(defn class-sym->simple-name
  "The simple name symbol of a fully-qualified class-name symbol."
  [fq-sym]
  (let [n (name fq-sym)
        idx (str/last-index-of n ".")]
    (symbol (if idx (subs n (inc idx)) n))))
