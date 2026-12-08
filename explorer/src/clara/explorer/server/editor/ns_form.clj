(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.server.editor.ns-form
  "Static resolution of a raw fact-type token against the *text* of a buffer's `(ns …)` form.

   The grammar — prefix lists, `:as` / `:as-alias`, `:refer`, `:rename`, `:use`, `:import`,
   reader conditionals — is `clara.explorer.ns-form-reader`, shared with the analyzer's static
   `:ns-deps` path (`clara.explorer.ns-deps/parse-ns-source`), so the two cannot drift on how an
   `ns` form reads. What differs is the projection and the policy: this namespace resolves tokens
   for an editor with no REPL, keeps `:refer :all` as namespace names (there is no live namespace
   to expand, and the analysis is the symbol table), and expands `::` keywords. Nothing here
   touches the filesystem, loads a namespace, or resolves a var.

   `clara.explorer.server.editor.navigate` decorates a `clara.explorer.server.editor.schema/NavigateRuntime`
   with `->static-runtime` when a query carries `:ns-form`, so a connected REPL's answer stays
   primary and this namespace only fills the tokens it could not resolve."
  (:require [clara.explorer.ns-form-reader :as ns-form-reader]
            [clara.explorer.server.editor.tokens :as tokens]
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

(def ^:private generated-ns-prefix
  "Prefix of every tmp-ns — a temporary namespace this namespace creates. The names are
  unmistakably internal (`clara.explorer.internal.generated.__default-imports__`), so one can never
  be mistaken for — or collide with — a real namespace, including one this project adds later."
  "clara.explorer.internal.generated.")

(defonce ^:private generated-ns-counter
  ;; Distinguishes tmp-ns namespaces that must exist at the same time (concurrent resolutions).
  (atom 0))

(defn- ->generated-ns-sym
  "The name for a tmp-ns: `label` wrapped in double underscores under
  `generated-ns-prefix` — `clara.explorer.internal.generated.__default-imports__`. With
  `distinct?`, a counter goes inside the underscores (`…__ns-form-sentinel-3__`) so two tmp-ns
  namespaces alive at the same time never share a name."
  [label distinct?]
  (let [suffix (if distinct?
                 (format "-%d" (swap! generated-ns-counter inc))
                 "")]
    (symbol (format "%s__%s%s__" generated-ns-prefix label suffix))))

(defn- ->tmp-ns
  "A new, empty namespace with a generated name that no namespace holds yet. The `find-ns` loop is
  a guard, not a race fix: these names are ours, so a hit means a real namespace took the name."
  [label]
  (loop []
    (let [ns-sym (->generated-ns-sym label true)]
      (if (find-ns ns-sym)
        (recur)
        (create-ns ns-sym)))))

(defn- call-with-sentinel-ns
  "Calls `f` with `*ns*` bound to a tmp-ns carrying `aliases` (alias symbol → the namespace it
  names), so the reader expands `::kw` and `::alias/kw` exactly as it would in the buffer's own
  namespace. `f` receives the substitutions that turn what the reader produced back
  into the names the form means: the sentinel's name → `real-ns-name`, and each alias target's
  placeholder name → that target.

  `alias` needs its target to exist, so every alias target is represented by a placeholder of our
  own — never by a namespace named after the buffer's text: that name can be a real namespace, and
  creating or removing it would reach outside this call. Every tmp-ns here is under
  `generated-ns-prefix` and is removed afterwards."
  [real-ns-name aliases f]
  (let [sentinel (->tmp-ns "ns-form-sentinel")
        placeholders (into {}
                           (map (fn [alias-sym] [alias-sym (->tmp-ns "alias-target")]))
                           (keys aliases))]
    (try
      (binding [*ns* sentinel]
        (doseq [[alias-sym placeholder] placeholders]
          (alias alias-sym (ns-name placeholder)))
        (f (into {(str (ns-name sentinel)) (str real-ns-name)}
                 (map (fn [[alias-sym placeholder]]
                        [(str (ns-name placeholder))
                         (str (get aliases alias-sym))]))
                 placeholders)))
      (finally
        (remove-ns (ns-name sentinel))
        (doseq [placeholder (vals placeholders)]
          (remove-ns (ns-name placeholder)))))))

(defn- replace-ns-qualifier
  "Rewrites every keyword whose namespace is a tmp-ns name in `substitutions` to the name it
  stands for. Each generated name is unique, so the rewrite is unambiguous; strings, characters,
  and symbols are left as written."
  [form substitutions]
  (letfn [(walk [x]
            (cond
              (keyword? x) (if-let [real-ns-name (get substitutions (namespace x))]
                             (keyword real-ns-name (name x))
                             x)
              (map? x) (into (empty x) (map (fn [[k v]] [(walk k) (walk v)])) x)
              (vector? x) (mapv walk x)
              (set? x) (into #{} (map walk) x)
              (seq? x) (apply list (map walk x))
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
;; Projecting the shared ns-form model
;; ---------------------------------------------------------------------------

(defn- ->resolution-model*
  "Projects a parsed `ns-form-reader/->ns-form-model` map onto the token-resolution model, falling
  back to `caller-ns` when the form names none."
  [model caller-ns]
  (when model
    {:ns-name (or (:ns-name model)
                  (some-> caller-ns symbol))
     :aliases (merge (:as-aliases model) (:aliases model))
     :refers (:refers model)
     :refer-all (:refer-all model)
     :imports (into {}
                    (map (fn [fq-class-sym]
                           [(ns-form-reader/class-sym->simple-name fq-class-sym)
                            fq-class-sym]))
                    (:imports model))}))

(defn- ->resolution-model
  "The `ns` form model projected onto token resolution, or nil when the text is missing,
  unreadable, or not an `ns` form.

  The grammar itself is `clara.explorer.ns-form-reader` (shared with the analyzer's `:ns-deps`
  path); this projection narrows it to what resolution needs: the namespace name (falling back to
  the caller's), aliases as a lookup table, local refers, the `:refer :all` / `:use` entries to
  check against the analysis, and imports by simple class name.

  `:refer-all` entries keep their own `:exclude` and `:rename`: both apply per clause, and only
  that clause can say whether a local name reaches it."
  [ns-form-text caller-ns]
  (->resolution-model* (ns-form-reader/->ns-form-model ns-form-text) caller-ns))

;; ---------------------------------------------------------------------------
;; Resolution
;; ---------------------------------------------------------------------------

(defn- ->expanded-form
  "Reads `token` under a tmp-ns and returns the form with every tmp-ns qualifier
  replaced by the name it stands for, or nil when the token does not read."
  [model token]
  (when-let [model-ns-name (:ns-name model)]
    (call-with-sentinel-ns
     model-ns-name
     (:aliases model)
     (fn [substitutions]
       (let [form (read-form token)]
         (when-not (= unreadable form)
           (replace-ns-qualifier form substitutions)))))))

(defn- ->auto-keyword-candidates
  [model token]
  (when-let [form (->expanded-form model token)]
    [{:token (->printed-token form)}]))

(def ^:private default-imports
  "The classes every namespace gets without an `:import` clause, keyed by the simple name a buffer
  would write: `java.lang.*` plus a few others (`java.math.BigDecimal` / `BigInteger`,
  `clojure.lang.Compiler`). Derived from the tmp-ns
  `clara.explorer.internal.generated.__default-imports__` rather than from
  `clojure.lang.RT/DEFAULT_IMPORTS`: that is a JVM static field the babashka runtime does not
  expose, and each runtime's own default-import set is exactly what its own namespaces resolve."
  (delay
    (try
      (let [ns-sym (->generated-ns-sym "default-imports" false)
            existing (find-ns ns-sym)
            nsobj (or existing (create-ns ns-sym))]
        (try
          (into {}
                (keep (fn [[simple-name ^Class cls]]
                        (when (class? cls)
                          [simple-name (.getName cls)])))
                (ns-imports nsobj))
          (finally
            (when-not existing
              (remove-ns ns-sym)))))
      (catch Throwable _ {}))))

(defn- ->class-candidate
  "The first class-name candidate the analysis knows as a fact type: the `:import`ed class, the
  same-namespace record, then a class the namespace has by default (see `default-imports`), with a
  literal `java.lang` candidate as the last resort."
  [analysis model class-sym]
  (let [known (set (keys (:fact-types analysis)))
        munged-ns (some-> (:ns-name model) str (str/replace "-" "_"))
        imported (some-> (get (:imports model) class-sym) str)
        default-class (get @default-imports class-sym)
        candidates (cond-> []
                     imported (conj imported)
                     munged-ns (conj (format "%s.%s" munged-ns (name class-sym)))
                     default-class (conj default-class)
                     :always (conj (format "java.lang.%s" (name class-sym))))]
    (when-let [token (first (filter known candidates))]
      {:token token :fq-sym (symbol token)})))

(defn- ->refer-all-name
  "The name `entry` — one `:refer :all` / `:use` clause — contributes for `local`, or nil when the
  clause does not refer it: an `:exclude`d name is absent, and a `:rename`d one is reachable only
  under its local name."
  [{:keys [exclude rename]} local]
  (let [renamed-to (into {} (map (fn [[original renamed]] [renamed original])) rename)]
    (cond
      (contains? exclude local) nil
      (contains? renamed-to local) (get renamed-to local)
      (contains? rename local) nil
      :else local)))

(defn- ->ctor-candidate-pairs
  "The `{:ns :name}` candidates for a constructor symbol, in precedence order: the alias target, an
  explicit refer (possibly renamed), the current namespace, then each `:refer :all` / `:use`
  clause. An alias-qualified symbol with an unknown alias yields no candidates. Each refer-all
  clause applies its own `:exclude` and `:rename`."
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
          :always (into (keep (fn [entry]
                                (when-let [candidate-name (->refer-all-name entry bare-name)]
                                  {:ns (:ns entry) :name candidate-name})))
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
  "The candidates for a record-constructor symbol (`->Foo`, `map->Foo`, `alias/->Foo`). A candidate
  the analysis knows as a class carries its class-name `:token`; one the analysis knows only as a
  callsite `:constructor-sym` carries just its fully-qualified `:fq-sym` — no class of that name
  exists, so no `:token` is invented for it."
  [analysis model ctor-sym]
  (let [known (set (keys (:fact-types analysis)))
        known-ctors (->known-constructor-syms analysis)]
    (into []
          (comp (keep (fn [{target-ns :ns ctor-name :name}]
                        (let [fq-ctor (symbol (str target-ns) (str ctor-name))]
                          (when-let [class-sym (tokens/record-ctor-class-symbol fq-ctor)]
                            (let [class-name (str class-sym)]
                              (cond
                                (contains? known class-name) {:token class-name :fq-sym fq-ctor}
                                (contains? known-ctors (str fq-ctor)) {:fq-sym fq-ctor}))))))
                (distinct))
          (->ctor-candidate-pairs model ctor-sym))))

(defn- ->callsite-ctor-candidates
  "The `{:fq-sym}` candidates for a symbol the analysis records as a dynamic insert/retract
  constructor at a callsite (`:constructor-sym`) without reducing it to a record class — a custom
  builder or a boundary helper such as a `->fact` wrapper. A qualified symbol is already fully
  qualified; a bare one resolves through the same namespace candidates as a record constructor.
  No `:token` is carried: only callsite matching (`:token->fq-sym`) can use such a symbol."
  [analysis model form]
  (let [known-ctors (->known-constructor-syms analysis)
        qualified (namespace form)]
    (cond
      ;; Written fully qualified: the text itself is the symbol to match.
      (and qualified (contains? known-ctors (str form))) [{:fq-sym form}]

      ;; A real namespace qualifier leaves nothing to resolve.
      (and qualified (not (contains? (:aliases model) (symbol qualified)))) []

      :else
      (into []
            (keep (fn [{target-ns :ns var-name :name}]
                    (let [fq-ctor (symbol (str target-ns) (str var-name))]
                      (when (contains? known-ctors (str fq-ctor))
                        {:fq-sym fq-ctor}))))
            (->ctor-candidate-pairs model form)))))

(defn- ->constructor-syntax-candidate
  "The candidate for a symbol written in Java constructor syntax — `Foo.` or `Foo/new` —
  normalized to the class it constructs (`tokens/normalize-ctor-target`) and resolved like a class
  name: a fully qualified target is checked against the analysis as written, a simple one goes
  through the import / same-namespace / default-import precedence. nil when the analysis does not
  know the class."
  [analysis model form]
  (when-let [class-sym (tokens/normalize-ctor-target form)]
    (let [class-name (str class-sym)]
      (if (str/includes? class-name ".")
        (when (contains? (:fact-types analysis) class-name)
          {:token class-name :fq-sym class-sym})
        (->class-candidate analysis model class-sym)))))

(defn- ->symbol-candidates
  [analysis model form]
  (let [form-name (name form)
        ctor? (or (str/starts-with? form-name "->")
                  (str/starts-with? form-name "map->"))
        java-ctor? (some? (tokens/normalize-ctor-target form))]
    (cond
      ctor? (->ctor-candidates analysis model form)

      java-ctor? (or (some-> (->constructor-syntax-candidate analysis model form) vector) [])

      (namespace form) (->callsite-ctor-candidates analysis model form)

      (str/includes? form-name ".") []        ; a dotted class name, already fully qualified

      :else (or (some-> (->class-candidate analysis model form) vector)
                (->callsite-ctor-candidates analysis model form)))))

(defn- ->model-candidates
  "Every static candidate for `token` under `model` (`->resolution-model`), in precedence order,
  as `{:token :fq-sym}` maps (possibly empty). A candidate the analysis knows only through a
  callsite `:constructor-sym` carries its `:fq-sym` and no `:token`."
  [analysis model token]
  (cond
    (nil? model) []

    (tokens/contains-auto-keyword? token)
    (->auto-keyword-candidates model token)

    :else
    (let [form (read-form token)]
      (if (symbol? form)
        (->symbol-candidates analysis model form)
        []))))

(defn- ->static-candidates
  "`->model-candidates` for the `ns` form's text, or `[]` when it is missing or unreadable."
  [analysis ns-form-text caller-ns-sym token]
  (->model-candidates analysis (->resolution-model ns-form-text caller-ns-sym) token))

(defn resolve-token-candidates
  "The fact-type candidate token strings a static reading of `:token` yields under `:ns-form`,
  in precedence order, possibly empty. `:caller-ns` names the buffer's namespace when the form
  names none.

  Only tokens that need resolution produce candidates: an auto-resolved keyword (`::kw`,
  `::alias/kw`) as a whole token or inside a tuple, and an unqualified or alias-qualified symbol
  (`Foo`, `->Foo`, `alias/->Foo`). Literal keywords, dotted class names, strings, symbols inside
  tuples, and `::`-free tuples come back empty — the caller keeps the raw token. A symbol the
  analysis records only as a callsite `:constructor-sym` yields no candidate token either; it is
  reachable through `clara.explorer.server.editor.navigate`'s callsite matching, not as a type name."
  [analysis {:keys [token ns-form caller-ns]}]
  (if (and analysis (string? token))
    (into [] (keep :token) (->static-candidates analysis ns-form caller-ns token))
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

(defn- alias-qualified-form?
  "True when `form` is a symbol qualified by an alias the buffer's `ns` form declares."
  [model form]
  (and (symbol? form)
       (some? (namespace form))
       (contains? (:aliases model) (symbol (namespace form)))))

(defn- untrusted-base-answer?
  "True when `base` cannot be trusted even though it names a fact type. Two cases, both about a
  symbol token: it is qualified by an alias the buffer's `ns` form declares (only this namespace
  has that alias table; a base runtime without it reads the alias as a namespace and answers with a
  class that cannot exist), or `base` is the symbol's own text (no runtime resolves a symbol to its
  unqualified text, so the base did nothing — which is how a REPL-less transport echoes Java
  constructor syntax such as `Foo.`)."
  [get-model token base]
  (let [form (when-not (tokens/contains-auto-keyword? token)
               (read-form token))]
    (and (symbol? form)
         (or (= base token)
             (alias-qualified-form? (get-model) form)))))

(defn- ->token-state
  "The base runtime's answers for `token`, plus the static candidates that may replace or fill them.

  `:base-wins?` is true when the base answer already names a fact type (`resolved-answer?`) and is
  not untrusted (`untrusted-base-answer?`) — then no static work is done and the base answer
  stands. Otherwise `:candidates` holds the static candidates, possibly empty."
  [base-runtime analysis parsed-ns-form-delay caller-ns-sym token]
  (let [base ((:resolve-token base-runtime) caller-ns-sym token)
        model-delay (delay (->resolution-model* @parsed-ns-form-delay caller-ns-sym))
        base-wins? (and (resolved-answer? base)
                        (not (untrusted-base-answer? #(deref model-delay) token base)))]
    {:base base
     :base-fq-sym ((:token->fq-sym base-runtime) caller-ns-sym token)
     :base-wins? base-wins?
     :candidates (if base-wins?
                   []
                   (->model-candidates analysis @model-delay token))}))

(defn ->static-runtime
  "Decorates `base-runtime` (a `clara.explorer.server.editor.schema/NavigateRuntime`) with static
  resolution over `ns-form`, the text of the buffer's `ns` form, against `analysis`.

  Every token fn consults the base runtime first: when its answer already names a fact type
  (`resolved-answer?`) it wins and nothing static is computed, so a connected REPL's answer is
  never second-guessed. Two symbol shapes are set aside because the base cannot have resolved
  them — an alias-qualified token (`untrusted-base-answer?`; only this namespace holds the alias
  table) and one echoed unchanged by the base. Otherwise `:resolve-token` returns the first static
  candidate token and `:token->fq-sym` the first static fully-qualified symbol, falling back to the
  base answer when there is no candidate. `:resolve-token-candidates` exposes the whole static
  set, which RHS resolution unions over an ambiguous `:refer :all` constructor.

  The parsed `ns` form is held in a `delay` and per-token state is memoized on this runtime
  instance, so callers that ask both `:resolve-token` / `:resolve-token-candidates` and
  `:token->fq-sym` for the same token pay parsing and candidate lookup once."
  [base-runtime analysis ns-form]
  (let [parsed-ns-form-delay (delay (ns-form-reader/->ns-form-model ns-form))
        token-state (memoize
                     (fn [caller-ns-sym token]
                       (->token-state base-runtime
                                      analysis
                                      parsed-ns-form-delay
                                      caller-ns-sym
                                      token)))]
    {:resolve-token
     (fn [caller-ns-sym token]
       (let [{:keys [base base-wins? candidates]} (token-state caller-ns-sym token)]
         (if base-wins?
           base
           (or (some->> candidates (keep :token) first)
               base))))

     :resolve-token-candidates
     (fn [caller-ns-sym token]
       (let [{:keys [base base-wins? candidates]} (token-state caller-ns-sym token)]
         (cond
           base-wins? [base]
           (seq candidates) (into [] (keep :token) candidates)
           (resolved-answer? base) [base]
           :else [])))

     :token->fq-sym
     (fn [caller-ns-sym token]
       (let [{:keys [base-fq-sym base-wins? candidates]} (token-state caller-ns-sym token)]
         (if base-wins?
           base-fq-sym
           (or (some->> candidates (keep :fq-sym) first)
               base-fq-sym))))

     :production-source (:production-source base-runtime)}))
