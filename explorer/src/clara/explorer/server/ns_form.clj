(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.server.ns-form
  "Static resolution of a raw fact-type token against the *text* of a buffer's `(ns …)` form.

   Contrast with `clara.explorer.ns-deps`: that namespace reads dependencies off a live
   `Namespace` object, while this one reads a static `ns` form an editor sends — the buffer's own
   text, which still counts when the namespace was never loaded (a sibling repo in a composed
   registry, or an editor with no REPL at all). Nothing here touches the filesystem, loads a
   namespace, or resolves a var: the analysis is the symbol table.

   `clara.explorer.server.navigate` decorates a `clara.explorer.server.schema/NavigateRuntime`
   with `->static-runtime` when a query carries `:ns-form`, so a connected REPL's answer stays
   primary and this namespace only fills the tokens it could not resolve."
  (:require [clara.explorer.server.tokens :as tokens]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Reading
;; ---------------------------------------------------------------------------

(def ^:private unreadable
  "Sentinel returned by `read-form` when the text is not one readable Clojure form."
  ::unreadable)

(defn- read-form
  "Reads `text` as one Clojure form, or `unreadable` when it is not readable.

   Auto-resolved keywords expand against whatever `*ns*` is bound to, so a token carrying `::` must
   only be read inside `call-with-sentinel-ns`."
  [text]
  (binding [*read-eval* false]
    (try
      (read-string {:read-cond :allow :features #{:clj}} text)
      (catch Throwable _ unreadable))))

(def ^:private sentinel-ns-prefix "clara.explorer.static-ns-form")

(defn- call-with-sentinel-ns
  "Calls `f` with `*ns*` bound to a uniquely named throwaway namespace carrying `aliases` (a map of
  alias symbol to target namespace symbol), so the reader expands `::kw` and `::alias/kw` exactly
  as it would in the buffer's own namespace.

  `alias` requires its target to exist, so an empty namespace is created for a target that is not
  loaded; every namespace this function created — the sentinel and any such target — is removed
  afterwards. An alias target that was already loaded is left untouched."
  [aliases f]
  (let [sentinel (create-ns (gensym (str sentinel-ns-prefix ".")))
        created (volatile! [])]
    (try
      (binding [*ns* sentinel]
        (doseq [[alias-sym target] aliases]
          (when-not (find-ns target)
            (create-ns target)
            (vswap! created conj target))
          (alias alias-sym target))
        (f sentinel))
      (finally
        (remove-ns (ns-name sentinel))
        (doseq [target @created]
          (remove-ns target))))))

(defn- replace-ns-qualifier
  "Replaces the sentinel namespace qualifier on every keyword in `form` with `real-ns-name`. The
  sentinel name is unique, so the replacement is unambiguous; strings, characters, and symbols are
  left as written."
  [form sentinel-name real-ns-name]
  (letfn [(walk [x]
            (cond
              (keyword? x) (if (= sentinel-name (namespace x))
                             (keyword real-ns-name (name x))
                             x)
              (map? x) (into (empty x) (map (fn [[k v]] [(walk k) (walk v)])) x)
              (vector? x) (mapv walk x)
              (set? x) (into #{} (map walk) x)
              (seq? x) (map walk x)
              :else x))]
    (walk form)))

(defn- ->printed-token
  "The kind-explicit token string for a read form, matching `clara.explorer.serialize/resolve-type`:
  keywords and symbols via `str`, everything else (strings, tuples, maps) via `pr-str`."
  [form]
  (if (or (keyword? form) (symbol? form))
    (str form)
    (pr-str form)))

;; ---------------------------------------------------------------------------
;; Parsing the ns form
;; ---------------------------------------------------------------------------

(defn- ->libspec-options
  "The options of one `:require` / `:use` libspec tail: `:as` / `:as-alias` as `:alias`, `:refer` /
  `:only` as `:refer` (`:all` or a vector of symbols), and `:rename` as a local → original map."
  [opts]
  (reduce (fn [acc [k v]]
            (case k
              (:as :as-alias) (assoc acc :alias v)
              (:refer :only) (assoc acc :refer v)
              :rename (assoc acc :rename v)
              acc))
          {}
          (partition 2 opts)))

(defn- ->libspecs
  "Expands one `:require` / `:use` libspec into `{:ns :alias :refer :rename}` maps. Handles a bare
  symbol, `[lib …opts]`, and prefix lists (`[a.b [c :as c] [d :refer [x]]]`), including a nested
  prefix list."
  ([spec] (->libspecs nil spec))
  ([prefix spec]
   (cond
     (symbol? spec) [{:ns (if prefix (symbol (str prefix "." spec)) spec)}]

     (not (and (sequential? spec) (symbol? (first spec)))) []

     :else
     (let [[head & tail] spec
           lib (if prefix (symbol (str prefix "." head)) head)]
       (if (and (seq tail) (every? sequential? tail))
         (into [] (mapcat #(->libspecs lib %)) tail)
         [(assoc (->libspec-options tail) :ns lib)])))))

(defn- ->model-with-libspec
  "Adds one parsed libspec to `model`: its alias, its explicit refers (honoring `:rename`), and
  either a `:refer :all` namespace or the rename-only refers of a `:use`."
  [model {:keys [ns alias refer rename]}]
  (let [rename (or rename {})
        refer-all? (= :all refer)
        explicit (if (or refer-all? (not (sequential? refer))) [] refer)
        explicit-refers (into {}
                              (map (fn [original]
                                     [(get rename original original)
                                      {:ns ns :name original}]))
                              explicit)
        all-refers (when refer-all?
                     (into {}
                           (map (fn [[original local]]
                                  [local {:ns ns :name original}]))
                           rename))]
    (cond-> model
      alias (assoc-in [:aliases alias] ns)
      (seq explicit-refers) (update :refers merge explicit-refers)
      refer-all? (update :refer-all (fnil conj []) ns)
      (seq all-refers) (update :refers merge all-refers))))

(defn- ->import-pairs
  "The `[simple-name fq-class-symbol]` pairs of one `:import` spec: a dotted class symbol, or a
  `(pkg Class …)` list."
  [spec]
  (cond
    (symbol? spec)
    (let [segments (str/split (name spec) #"\.")]
      [[(symbol (last segments)) spec]])

    (and (sequential? spec) (seq spec) (every? symbol? spec))
    (let [[package & classes] spec]
      (mapv (fn [class-sym] [class-sym (symbol (str package "." class-sym))]) classes))

    :else []))

(defn- ->model-with-clause
  [model clause]
  (let [[kind & specs] clause]
    (case kind
      :require (reduce (fn [m spec] (reduce ->model-with-libspec m (->libspecs spec)))
                       model specs)

      :use (reduce (fn [m spec]
                     (reduce (fn [m libspec]
                               (->model-with-libspec m (update libspec :refer #(or % :all))))
                             m
                             (->libspecs spec)))
                   model specs)

      :import (reduce (fn [m spec]
                        (update m :imports merge (into {} (->import-pairs spec))))
                      model specs)

      model)))

(defn- ->ns-form-model
  "The parsed shape of `ns-form-text`, or nil when the text is missing, unreadable, or not an `ns`
  form.

  `:ns-name` falls back to `caller-ns` when the form names no namespace. `:aliases` maps an alias
  symbol to its target namespace symbol, `:refers` maps a local name to `{:ns :name}`, `:refer-all`
  lists referred namespaces in form order, and `:imports` maps a simple class name to its
  fully-qualified symbol."
  [ns-form-text caller-ns]
  (let [form (when (and (string? ns-form-text) (not (str/blank? ns-form-text)))
               (read-form ns-form-text))]
    (when (and (seq? form) (= 'ns (first form)))
      (let [ns-name (let [candidate (second form)]
                      (if (symbol? candidate)
                        candidate
                        (some-> caller-ns symbol)))]
        (reduce ->model-with-clause
                {:ns-name ns-name
                 :aliases {}
                 :refers {}
                 :refer-all []
                 :imports {}}
                (->> (rest form)
                     (filter seq?)
                     (filter #(keyword? (first %)))))))))

;; ---------------------------------------------------------------------------
;; Resolution
;; ---------------------------------------------------------------------------

(defn- ->expanded-form
  "Reads `token` under the model's sentinel namespace and returns the form with the sentinel
  qualifier replaced by the buffer's real namespace name, or nil when the token does not read."
  [model token]
  (when-let [model-ns-name (:ns-name model)]
    (call-with-sentinel-ns
     (:aliases model)
     (fn [sentinel]
       (let [form (read-form token)]
         (when-not (= unreadable form)
           (replace-ns-qualifier form (str (ns-name sentinel)) (str model-ns-name))))))))

(defn- ->auto-keyword-candidates
  [model token]
  (when-let [form (->expanded-form model token)]
    [{:token (->printed-token form)}]))

(defn- ->class-candidate
  "The first class-name candidate the analysis knows as a fact type: the `:import`ed class, the
  same-namespace record, then `java.lang`."
  [analysis model class-sym]
  (let [known (set (keys (:fact-types analysis)))
        munged-ns (some-> (:ns-name model) str (str/replace "-" "_"))
        imported (some-> (get (:imports model) class-sym) str)
        candidates (cond-> []
                     imported (conj imported)
                     munged-ns (conj (format "%s.%s" munged-ns (name class-sym)))
                     :always (conj (str "java.lang." (name class-sym))))]
    (when-let [token (first (filter known candidates))]
      {:token token :fq-sym (symbol token)})))

(defn- ->ctor-candidate-pairs
  "The `{:ns :name}` candidates for a constructor symbol, in precedence order: the alias target, an
  explicit refer (possibly renamed), the current namespace, then each `:refer :all` / `:use`
  namespace. An alias-qualified symbol with an unknown alias yields no candidates."
  [model ctor-sym]
  (let [qualified (namespace ctor-sym)
        bare-name (symbol (name ctor-sym))]
    (if qualified
      (when-let [target (get (:aliases model) (symbol qualified))]
        [{:ns target :name bare-name}])
      (let [referred (get (:refers model) bare-name)]
        (cond-> []
          referred (conj referred)
          (:ns-name model) (conj {:ns (:ns-name model) :name bare-name})
          :always (into (map (fn [target] {:ns target :name bare-name}))
                        (:refer-all model)))))))

(defn- ->known-constructor-syms
  "Every `:constructor-sym` the analysis recorded at a dynamic insert/retract callsite. A shared
  constructor can name a fact type that the class-name check alone would miss."
  [analysis]
  (into #{}
        (comp (mapcat (fn [summary]
                        [(get summary :dynamic-insert-types-detected)
                         (get summary :dynamic-retract-types-detected)]))
              (mapcat :callsites)
              (keep :constructor-sym))
        (concat (vals (:rules analysis)) (vals (:queries analysis)))))

(defn- ->ctor-candidates
  [analysis model ctor-sym]
  (let [known (set (keys (:fact-types analysis)))
        known-ctors (->known-constructor-syms analysis)]
    (into []
          (comp (keep (fn [{:keys [ns name]}]
                        (let [fq-ctor (symbol (str ns) (str name))]
                          (when-let [class-sym (tokens/record-ctor-class-symbol fq-ctor)]
                            (when (or (contains? known (str class-sym))
                                      (contains? known-ctors (str fq-ctor)))
                              {:token (str class-sym) :fq-sym fq-ctor})))))
                (distinct))
          (->ctor-candidate-pairs model ctor-sym))))

(defn- ->symbol-candidates
  [analysis model form]
  (let [form-name (name form)
        ctor? (or (str/starts-with? form-name "->")
                  (str/starts-with? form-name "map->"))]
    (cond
      ctor? (->ctor-candidates analysis model form)

      (namespace form) []                     ; already qualified, or an unknown alias

      (str/includes? form-name ".") []        ; a dotted class name, already fully qualified

      :else (when-let [candidate (->class-candidate analysis model form)]
              [candidate]))))

(defn- ->static-candidates
  "Every static candidate for `token` in precedence order, as `{:token :fq-sym}` maps (possibly
  empty)."
  [analysis ns-form-text caller-ns-sym token]
  (let [model (->ns-form-model ns-form-text caller-ns-sym)]
    (cond
      (nil? model) []

      (tokens/contains-auto-keyword? token)
      (->auto-keyword-candidates model token)

      :else
      (let [form (read-form token)]
        (if (symbol? form)
          (->symbol-candidates analysis model form)
          [])))))

(defn resolve-token-candidates
  "The fact-type candidate token strings a static reading of `:token` yields under `:ns-form`,
  in precedence order, possibly empty. `:caller-ns` names the buffer's namespace when the form
  names none.

  Only tokens that need resolution produce candidates: an auto-resolved keyword (`::kw`,
  `::alias/kw`) as a whole token or inside a tuple, and an unqualified or alias-qualified symbol
  (`Foo`, `->Foo`, `alias/->Foo`). Literal keywords, dotted class names, strings, symbols inside
  tuples, and `::`-free tuples come back empty — the caller keeps the raw token."
  [analysis {:keys [token ns-form caller-ns]}]
  (if (and analysis (string? token))
    (into [] (map :token) (->static-candidates analysis ns-form caller-ns token))
    []))

;; ---------------------------------------------------------------------------
;; Runtime decoration
;; ---------------------------------------------------------------------------

(defn- resolved-answer?
  "True when a runtime's `resolve-token` answer already names a fact type on its own: a namespaced
  keyword, a namespace-qualified or dotted symbol, a string literal, or a printed tuple/map. An
  unqualified symbol, a bare keyword, the `symbol[…]` wrapper, and any answer still carrying a
  `::` are exactly the shapes static resolution fills in."
  [answer]
  (boolean
   (when answer
     (cond
       (tokens/contains-auto-keyword? answer) false
       (str/starts-with? answer "symbol[") false
       :else
       (let [form (read-form answer)]
         (cond
           (= unreadable form) true
           (keyword? form) (some? (namespace form))
           (symbol? form) (or (some? (namespace form))
                              (str/includes? (name form) "."))
           :else true))))))

(defn ->static-runtime
  "Decorates `base-runtime` (a `clara.explorer.server.schema/NavigateRuntime`) with static
  resolution over `ns-form`, the text of the buffer's `ns` form, against `analysis`.

  Both token fns call the base first: when the base answer is already qualified (`resolved-answer?`)
  it wins, so a connected REPL's answer is never second-guessed. Otherwise `:resolve-token` returns
  the first static candidate and `:token->fq-sym` its fully-qualified symbol, and an empty candidate
  set leaves the base answer alone. `:resolve-token-candidates` exposes the whole set, which RHS
  resolution unions over an ambiguous `:refer :all` constructor."
  [base-runtime analysis ns-form]
  (let [candidates (fn [caller-ns-sym token]
                     (->static-candidates analysis ns-form caller-ns-sym token))]
    {:resolve-token
     (fn [caller-ns-sym token]
       (let [base ((:resolve-token base-runtime) caller-ns-sym token)]
         (if (resolved-answer? base)
           base
           (or (some-> (candidates caller-ns-sym token) first :token)
               base))))

     :resolve-token-candidates
     (fn [caller-ns-sym token]
       (let [base ((:resolve-token base-runtime) caller-ns-sym token)
             static (into [] (map :token) (candidates caller-ns-sym token))]
         (if (resolved-answer? base)
           (into [base] static)
           static)))

     :token->fq-sym
     (fn [caller-ns-sym token]
       (or ((:token->fq-sym base-runtime) caller-ns-sym token)
           (some-> (candidates caller-ns-sym token) first :fq-sym)))

     :production-source (:production-source base-runtime)}))
