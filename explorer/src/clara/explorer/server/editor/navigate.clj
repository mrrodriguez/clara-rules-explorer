(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.server.editor.navigate
  "Pure editor navigation over a rehydrated rulebase-analysis map, answering two operations: given
  an analysis and a `schema/NavigateInput`, `navigate` says which productions produce or consume the
  type under the cursor; given a `schema/FactTypeProvenanceInput`, `fact-type-provenance` answers an
  expandable producer or consumer reference tree around one fact type or production.

   Runtime-provided capabilities arrive as a `schema/NavigateRuntime`, so this namespace
  stays free of namespace resolution, class-loading, and var metadata.
  `clara.explorer.server.editor.client/navigate` and `clara.explorer.server.editor.client/fact-type-provenance`
  supply the JVM implementations (live `ns-resolve` over the editor's namespaces, source locations
  from var metadata); the babashka client supplies a pure base runtime with an always-absent source,
  and `->effective-runtime` decorates either one with static `:ns-form` resolution."
  (:require [clara.explorer.server.editor.ns-form :as ns-form]
            [clara.explorer.server.editor.schema :as schema]
            [clara.explorer.server.editor.tokens :as tokens]
            [clojure.set :as set]
            [schema.core :as s]))

;; ---------------------------------------------------------------------------
;; Analysis access helpers
;; ---------------------------------------------------------------------------

(defn- get-production-summary
  [analysis production]
  (or (get-in analysis [:rules production])
      (get-in analysis [:queries production])))

(defn- ->type-name-set
  [type-refs]
  (into #{} (keep :name) type-refs))

(defn- ->declared-lhs-type-names [summary]
  (->type-name-set (:lhs-types summary)))

(defn- ->declared-rhs-type-names [summary]
  (->type-name-set (concat (:insert-types summary) (:retract-types summary))))

(defn- resolve-rhs-types
  "Resolves the RHS token to a set of candidate kind-explicit type names, combining direct
  (kind/ctor) resolution with the production's serialized dynamic-insert/retract callsite linkage.

  A runtime that can answer with several candidates (`:resolve-token-candidates`, the static
  resolver under an ambiguous `:refer :all`) contributes all of them, so navigation shows every
  match rather than the first."
  [runtime summary caller-ns-sym token]
  (let [{:keys [resolve-token token->fq-sym resolve-token-candidates]} runtime
        {:keys [dynamic-insert-types-detected dynamic-retract-types-detected]} summary
        direct (if resolve-token-candidates
                 (into #{} (filter tokens/real-type-name?)
                       (resolve-token-candidates caller-ns-sym token))
                 (let [name (resolve-token caller-ns-sym token)]
                   (if (tokens/real-type-name? name) #{name} #{})))
        fq-sym (token->fq-sym caller-ns-sym token)
        callsite-types
        (->> [dynamic-insert-types-detected dynamic-retract-types-detected]
             (keep :callsites)
             (apply concat)
             (filter #(when fq-sym (tokens/callsite-matches-token? (str fq-sym) %)))
             (mapcat :resolved-types)
             (keep :name)
             set)]
    (into callsite-types direct)))

(defn- exclude-querying-production
  "Transducer dropping navigate targets that name `production` itself. The dep-graph carries no
  self-edges — both dep-graph builders refuse producer = consumer — so scoped navigation excludes
  the querying production from the global closure."
  [production]
  (remove #(= (:name %) production)))

(defn- dedupe-targets
  "Merges same-name navigate targets with `:retract` winning: one production can both insert and
  retract (a hierarchy reach of) one type, reaching the global closure twice. Answers one row per
  production, name-sorted like the closures."
  [targets]
  (->> targets
       (group-by :name)
       (sort-by key)
       (mapv (fn [[_ rows]]
               (assoc (first rows)
                      :via (if (some #(= :retract (:via %)) rows)
                             :retract
                             :insert))))))

(defn- dep->target
  "Builds a `schema/NavigateTarget` from a serialized production dep plus `via`, with the
  source location from the runtime. `:unit` rides along when the composition tagged the dep."
  [{:keys [production-source] :as _runtime}
   {dep-name :name
    dep-ns :ns
    dep-type :type
    dep-unit :unit :as _dep}
   via]
  (cond-> {:name   dep-name
           :ns     dep-ns
           :type   dep-type
           :via    via
           :source (production-source dep-name)}
    dep-unit (assoc :unit dep-unit)))

;; ---------------------------------------------------------------------------
;; Global closures (hierarchy-aware production refs per fact type)
;; ---------------------------------------------------------------------------

(defn- ->global-producer-targets
  "Builds navigate targets from a fact type's `inserted-by-rules` / `retracted-by-rules` production
  refs (hierarchy-aware producers)."
  [runtime analysis type-name]
  (let [{:keys [inserted-by-rules retracted-by-rules]}
        (get-in analysis [:fact-types type-name])]
    (->> (concat (map #(dep->target runtime % :insert) inserted-by-rules)
                 (map #(dep->target runtime % :retract) retracted-by-rules))
         (sort-by :name)
         vec)))

(defn- ->global-consumer-targets
  "Builds navigate targets from a fact type's `used-by-rules` / `used-by-queries` production refs
  (hierarchy-aware consumers)."
  [runtime analysis type-name]
  (let [{:keys [used-by-rules used-by-queries]}
        (get-in analysis [:fact-types type-name])]
    (->> (concat used-by-rules used-by-queries)
         (map #(dep->target runtime % :insert))
         (sort-by :name)
         vec)))

(defn- ->scoped-producer-targets
  "Producer targets for `type-name` in `production`'s scope: the global
   producer closure minus the querying production itself, deduped with
   `:retract` winning. A dep-graph edge exists exactly when the global closure
   reaches, and `:via` comes from the same inserted/retracted split."
  [runtime analysis production type-name]
  (dedupe-targets
   (into []
         (exclude-querying-production production)
         (->global-producer-targets runtime analysis type-name))))

(defn- ->scoped-consumer-targets
  "Consumer targets for `matched-types` in `production`'s scope: per-type
   consumers from the global closure, tagged `:retract` when the type is in
   this production's retract set, minus the querying production itself, deduped
   with `:retract` winning."
  [runtime analysis summary production matched-types]
  (let [retract-names (->type-name-set (:retract-types summary))]
    (dedupe-targets
     (into []
           (comp (mapcat (fn [type-name]
                           (let [via (if (contains? retract-names type-name)
                                       :retract
                                       :insert)]
                             (map #(assoc % :via via)
                                  (->global-consumer-targets runtime analysis type-name)))))
                 (exclude-querying-production production))
           matched-types))))

;; ---------------------------------------------------------------------------
;; Scoped navigation (inside a defrule/defquery)
;; ---------------------------------------------------------------------------

(defn- navigate-lhs
  [runtime analysis summary production resolve-ns token]
  (let [{:keys [resolve-token]} runtime
        token-name (resolve-token resolve-ns token)]
    (cond
      (nil? token-name)
      {:error (format "no fact type found under cursor in %s" production)}

      (contains? (->declared-lhs-type-names summary) token-name)
      (let [targets (->scoped-producer-targets runtime analysis production token-name)]
        (if (empty? targets)
          (let [global (->global-producer-targets runtime analysis token-name)]
            (if (seq global)
              {:direction  :producer
               :production production
               :type       token-name
               :targets    global}
              {:error (format "no producer of %s for %s" token-name production)}))
          {:direction  :producer
           :production production
           :type       token-name
           :targets    targets}))

      :else
      (if (contains? (:fact-types analysis) token-name)
        (let [global (->global-producer-targets runtime analysis token-name)]
          (if (seq global)
            {:direction  :producer
             :production production
             :type       token-name
             :targets    global}
            {:error (format "no producer of %s for %s" token-name production)}))
        {:error (format "no fact type found under cursor in %s" production)}))))

(defn- navigate-rhs
  [runtime analysis summary production resolve-ns token]
  (let [candidates (resolve-rhs-types runtime summary resolve-ns token)
        matched-types (set/intersection candidates (->declared-rhs-type-names summary))]
    (if (seq matched-types)
      (let [targets (->scoped-consumer-targets runtime analysis summary production matched-types)
            type-name (first (sort matched-types))]
        (if (empty? targets)
          (let [global (->> matched-types
                            (mapcat #(->global-consumer-targets runtime analysis %))
                            (sort-by :name)
                            vec)]
            (if (seq global)
              {:direction  :consumer
               :production production
               :type       type-name
               :targets    global}
              {:error (format "no consumer of %s for %s" type-name production)}))
          {:direction  :consumer
           :production production
           :type       type-name
           :targets    targets}))
      (let [known-types (set (keys (:fact-types analysis)))
            global-candidates (set/intersection candidates known-types)]
        (if (seq global-candidates)
          (let [type-name (first (sort global-candidates))
                global (->> global-candidates
                            (mapcat #(->global-consumer-targets runtime analysis %))
                            (sort-by :name)
                            vec)]
            (if (seq global)
              {:direction  :consumer
               :production production
               :type       type-name
               :targets    global}
              {:error (format "no fact type found under cursor in %s" production)}))
          {:error (format "no fact type found under cursor in %s" production)})))))

(defn- navigate-scoped
  [runtime analysis production side caller-ns-sym token]
  (let [prod-ns (some-> production symbol namespace symbol)
        resolve-ns (or caller-ns-sym prod-ns)
        summary (get-production-summary analysis production)]
    (cond
      (nil? summary)
      {:error (format "no production named %s" production)}

      (and (= :rhs side)
           (not (contains? (:rules analysis) production)))
      {:error (format "%s has no RHS (queries have no RHS)" production)}

      (= :lhs side) (navigate-lhs runtime analysis summary production resolve-ns token)

      (= :rhs side) (navigate-rhs runtime analysis summary production resolve-ns token)

      :else {:error "a :side is required for scoped navigation"})))

;; ---------------------------------------------------------------------------
;; Global navigation (outside a defrule/defquery)
;; ---------------------------------------------------------------------------

(defn- ->global-callsite-resolved-types
  "Across every production, finds callsites whose `:constructor-sym` /
   `:fact-type` matches the fq token symbol and collects their resolved type
   names."
  [analysis fq-sym]
  (when fq-sym
    (let [fq-str (str fq-sym)
          detections
          (fn [summary]
            [(get summary :dynamic-insert-types-detected)
             (get summary :dynamic-retract-types-detected)])]
      (->> (concat (vals (:rules analysis)) (vals (:queries analysis)))
           (mapcat detections)
           (keep :callsites)
           (apply concat)
           (filter #(tokens/callsite-matches-token? fq-str %))
           (mapcat :resolved-types)
           (keep :name)
           set))))

(defn- navigate-global
  [runtime analysis caller-ns-sym token side]
  (let [{:keys [resolve-token token->fq-sym]} runtime
        direct (resolve-token caller-ns-sym token)
        fq-sym (token->fq-sym caller-ns-sym token)
        callsite-names (->global-callsite-resolved-types analysis fq-sym)
        ;; `callsite-names` is nil when the token is not a symbol (keyword/string/
        ;; vector), so conjing onto nil would produce a list and
        ;; `set/intersection` would throw for a non-matching type. Start from a
        ;; set so the fall-through below reaches the clean error path.
        candidates (cond-> (or callsite-names #{})
                     (tokens/real-type-name? direct) (conj direct))
        known-types (set (keys (:fact-types analysis)))
        matched (set/intersection candidates known-types)]
    (cond
      (empty? matched)
      {:error (format "no fact type found under cursor for token %s" (pr-str token))}

      :else
      (let [type-name (first (sort matched))
            producer? (= :lhs side)
            targets (if producer?
                      (dedupe-targets
                       (->> matched
                            (mapcat #(->global-producer-targets runtime analysis %))
                            vec))
                      (dedupe-targets
                       (->> matched
                            (mapcat #(->global-consumer-targets runtime analysis %))
                            vec)))
            direction (if producer? :producer :type)]
        (if (empty? targets)
          {:error (format "no %s of %s" (if producer? "producer" "consumer") type-name)}
          {:direction  direction
           :production nil
           :type       type-name
           :targets    targets})))))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn- ->effective-runtime
  "`runtime` decorated with static token resolution when `input` carries the buffer's `:ns-form`
  text, otherwise `runtime` itself. Both operations build their runtime here, so the transports
  cannot drift on where the fallback lives."
  [runtime analysis input]
  (if-let [ns-form-text (:ns-form input)]
    (ns-form/->static-runtime runtime analysis ns-form-text)
    runtime))

(s/defn navigate :- schema/NavigateResponse
  "Resolves editor navigation for a fact-type token over `analysis`, answering a
   `schema/NavigateResponse`. `input` is a `schema/NavigateInput` (`:production` nil
   selects the global path). Performs no input validation and no logging —
   `clara.explorer.server.editor.client/navigate` is the validating, logging JVM entry point."
  [analysis :- s/Any runtime :- schema/NavigateRuntime input :- schema/NavigateInput]
  (let [{:keys [production side caller-ns token]} input
        caller-ns-sym (some-> caller-ns symbol)
        runtime (->effective-runtime runtime analysis input)]
    (if (nil? production)
      (navigate-global runtime analysis caller-ns-sym token side)
      (navigate-scoped runtime analysis production side caller-ns-sym token))))

;; ---------------------------------------------------------------------------
;; Fact type provenance (producer / consumer trees)
;; ---------------------------------------------------------------------------

(def ^:private provenance-directions #{:producer :consumer})

(declare ->fact-type-node ->production-children)

(def ^:private class-like-type-name
  "A serialized JVM class name: dot-separated Java identifier segments. Deliberately stricter than
   \"contains a dot\", so the `symbol[...]` wrapper, keywords, strings, tuples, maps, and
   namespace-qualified var names never match."
  #"^[A-Za-z_$][A-Za-z0-9_$]*(\.[A-Za-z_$][A-Za-z0-9_$]*)+$")

(defn- type-name->short-name
  "The display form of a serialized fact-type name: a class-like name keeps only its last dotted
   segment (`a.b.DocumentCheck` -> `DocumentCheck`); keywords, strings, tuples, maps, and
   `symbol[...]` names are already their own best short form and come back unchanged."
  [type-name]
  (if (and (string? type-name) (re-matches class-like-type-name type-name))
    (or (second (re-find #"\.([^./]+)$" type-name)) type-name)
    type-name))

(defn- ->vias
  "The documented `:vias` order: `[:insert]`, `[:retract]`, or both."
  [via-set]
  (cond-> []
    (contains? via-set :insert) (conj :insert)
    (contains? via-set :retract) (conj :retract)))

(defn- ->type-matches
  "The name-sorted `{:name :short}` entries for the types a production references that reach the
   parent type, i.e. those in `allowed` (`{T} ∪ descendants(T)` for producers,
   `{T} ∪ ancestors(T)` for consumers)."
  [referenced allowed]
  (->> referenced
       (filter allowed)
       distinct
       sort
       (mapv (fn [type-name]
               {:name type-name :short (type-name->short-name type-name)}))))

(defn- hierarchy-bridge?
  "True when the edge reaches `parent-type` through the hierarchy rather than directly."
  [matches parent-type]
  (and (seq matches) (not= (mapv :name matches) [parent-type])))

(defn- ->producer-targets
  "The productions that insert or retract `type-name` (or a descendant), one entry per
   production: `:via` is `:retract` when it also retracts, `:vias` keeps both, and `:matches`
   unions the insert- and retract-side bridge types."
  [analysis type-name]
  (let [{:keys [descendants inserted-by-rules retracted-by-rules]}
        (get-in analysis [:fact-types type-name])
        allowed (into #{type-name} (keep :name) descendants)
        deps (concat (map #(assoc % :via :insert) inserted-by-rules)
                     (map #(assoc % :via :retract) retracted-by-rules))]
    (->> deps
         (group-by :name)
         (sort-by key)
         (mapv (fn [[p-name rows]]
                 (let [vias (into #{} (map :via) rows)
                       {:keys [insert-types retract-types]}
                       (get-production-summary analysis p-name)
                       matches (->type-matches
                                (cond-> []
                                  (contains? vias :insert)
                                  (into (keep :name) insert-types)
                                  (contains? vias :retract)
                                  (into (keep :name) retract-types))
                                allowed)]
                   {:name     p-name
                    :via      (if (contains? vias :retract) :retract :insert)
                    :vias     (when (> (count vias) 1) (->vias vias))
                    :matches  matches
                    :bridge?  (hierarchy-bridge? matches type-name)}))))))

(defn- ->consumer-targets
  "The productions that consume `type-name` (or an ancestor), one entry per production, with the
   `:matches` that made it reach the type."
  [analysis type-name]
  (let [{:keys [ancestors used-by-rules used-by-queries]}
        (get-in analysis [:fact-types type-name])
        allowed (into #{type-name} (keep :name) ancestors)
        deps (concat used-by-rules used-by-queries)]
    (->> deps
         (group-by :name)
         (sort-by key)
         (mapv (fn [[p-name _rows]]
                 (let [matches (->type-matches
                                (keep :name (:lhs-types (get-production-summary analysis p-name)))
                                allowed)]
                   {:name     p-name
                    :via      :consume
                    :matches  matches
                    :bridge?  (hierarchy-bridge? matches type-name)}))))))

(defn- get-production-type
  "`\"rule\"` or `\"query\"` — which map the analysis keeps the production in."
  [analysis p-name]
  (if (contains? (:queries analysis) p-name) "query" "rule"))

(defn- ->producer-leaf
  "`{:children []}` for a production with no LHS types, else nil."
  [summary]
  (when (empty? (:lhs-types summary)) {:children []}))

(defn- ->consumer-leaf
  "`{:children []}` (plus `:outputs :unknown` for an unlinked rule) when a consumer production
   resolves nothing downstream, else nil."
  [analysis
   {:keys [no-output-types unlinked-rule insert-types retract-types]}
   p-name]
  (cond
    (= "query" (get-production-type analysis p-name)) {:children []}
    no-output-types {:children []}
    unlinked-rule {:children [] :outputs :unknown}
    (and (empty? insert-types) (empty? retract-types)) {:children []}
    :else nil))

(defn- ->production-leaf
  "The terminal map for a production that has nothing to expand in `direction`: `{:children []}`,
   plus `:outputs :unknown` for a consumer-direction unlinked rule. nil when expandable."
  [analysis direction summary p-name]
  (if (= :producer direction)
    (->producer-leaf summary)
    (->consumer-leaf analysis summary p-name)))

(defn- ->production-node*
  "Assemble one production node. `ctx` supplies the analysis and runtime; `dep` the edge's
   `:via` / `:vias` / `:matches` / `:bridge?` (all absent at a root); `extra` the `:cycle?` /
   `:seen?` and, when known, `:children` or `:outputs`."
  [{:keys [analysis runtime]}
   {dep-name :name
    dep-via :via
    dep-vias :vias
    dep-matches :matches
    dep-bridge? :bridge?}
   extra]
  (let [{summary-ns :ns summary-unit :unit}
        (get-production-summary analysis dep-name)]
    (merge
     (cond-> {:kind   :production
              :name   dep-name
              :ns     summary-ns
              :type   (get-production-type analysis dep-name)
              :source ((:production-source runtime) dep-name)}
       summary-unit (assoc :unit summary-unit)
       dep-via (assoc :via dep-via)
       (seq dep-vias) (assoc :vias dep-vias)
       (some? dep-matches) (assoc :matches dep-matches :bridge? dep-bridge?))
     extra)))

(defn- ->production-node
  "One production child node. A leaf is answered as such before `:seen?` / depth are consulted, so
   a repeated leaf never loses `:outputs :unknown` or gains a misleading `:seen?`. Otherwise the
   node is expanded (and marked seen) when the remaining depth allows and it is neither a true
   path cycle nor already expanded in this response; an expandable node at `:depth 0` omits
   `:children`."
  [{:keys [analysis direction ancestors seen remaining] :as ctx} {p-name :name :as dep}]
  (let [summary (get-production-summary analysis p-name)
        cycle? (contains? ancestors p-name)
        leaf (when-not cycle?
               (->production-leaf analysis direction summary p-name))
        seen? (and (not cycle?) (nil? leaf) (contains? @seen p-name))
        expand? (and (not cycle?)
                     (nil? leaf)
                     (not seen?)
                     (or (= :full remaining) (and (integer? remaining) (pos? remaining))))]
    (if expand?
      (do
        (vswap! seen conj p-name)
        (->production-node*
         ctx dep
         {:cycle? false
          :seen?  false
          :children (->production-children
                     (assoc ctx
                            :ancestors (conj ancestors p-name)
                            :remaining (if (= :full remaining) :full (dec remaining)))
                     p-name)}))
      (->production-node* ctx dep (merge {:cycle? cycle? :seen? seen?} leaf)))))

(defn- ->consumer-child-types
  "A consumer production's children: `:insert-types` order, then the remaining `:retract-types`,
   each with its `:vias`."
  [{:keys [insert-types retract-types]}]
  (let [inserted (keep :name insert-types)
        retracted (keep :name retract-types)
        inserted? (set inserted)
        retracted? (set retracted)]
    (into []
          (comp (distinct)
                (map (fn [type-name]
                       [type-name (->vias (cond-> #{}
                                            (inserted? type-name) (conj :insert)
                                            (retracted? type-name) (conj :retract)))])))
          (concat inserted retracted))))

(defn- ->production-children
  "The fact-type children of production `p-name` — its LHS types upstream, its insert/retract
   types downstream. `ctx`'s `:remaining` budget applies to the production layer those children
   expose."
  [{:keys [analysis direction] :as ctx} p-name]
  (let [summary (get-production-summary analysis p-name)]
    (if (= :producer direction)
      (into []
            (comp (keep :name) (distinct) (map #(->fact-type-node ctx % nil)))
            (:lhs-types summary))
      (mapv (fn [[type-name vias]] (->fact-type-node ctx type-name vias))
            (->consumer-child-types summary)))))

(defn- ->fact-type-node
  "One fact-type node: its production children in `direction`, plus `:vias` when it is a
   consumer production's child. Whether anything inserts the type is read off those children's
   `:via` / `:vias`, so the node carries no separate flag for it."
  [{:keys [analysis direction] :as ctx} type-name vias]
  (let [targets (if (= :producer direction)
                  (->producer-targets analysis type-name)
                  (->consumer-targets analysis type-name))]
    (cond-> {:kind :fact-type
             :type type-name
             :type-short (type-name->short-name type-name)
             :children (mapv #(->production-node ctx %) targets)}
      (seq vias) (assoc :vias vias))))

(defn- ->production-root-node
  "The requested `{:kind :production}` root: expanded unless `p-name` already appears in
   `:ancestors` (a path cycle) or the production is a leaf in `direction`, and absent `:via` /
   `:matches` because there is no parent type."
  [{:keys [analysis direction ancestors seen] :as ctx} p-name]
  (let [summary (get-production-summary analysis p-name)]
    (cond
      (nil? summary)
      {:error (format "no production named %s" p-name)}

      (contains? ancestors p-name)
      (->production-node* ctx {:name p-name} {:cycle? true :seen? false})

      :else
      (if-let [leaf (->production-leaf analysis direction summary p-name)]
        (->production-node* ctx {:name p-name} (merge {:cycle? false :seen? false} leaf))
        (let [ctx (assoc ctx :ancestors (conj ancestors p-name))]
          (vswap! seen conj p-name)
          (->production-node* ctx {:name p-name}
                              {:cycle? false
                               :seen? false
                               :children (->production-children ctx p-name)}))))))

;; --- cursor token resolution ---------------------------------------------

(defn- ->global-candidates
  "Known fact types the token resolves to globally: direct resolution plus every production's
   callsite linkage."
  [runtime analysis caller-ns-sym token]
  (let [{:keys [resolve-token token->fq-sym]} runtime
        direct (resolve-token caller-ns-sym token)
        known (set (keys (:fact-types analysis)))]
    (set/intersection
     known
     (cond-> (or (->global-callsite-resolved-types analysis (token->fq-sym caller-ns-sym token)) #{})
       (tokens/real-type-name? direct) (conj direct)))))

(defn- ->scoped-rhs-candidates
  "Known fact types the token resolves to inside `production`'s RHS: its own callsites and the
   declared RHS types win over the global scan, so a shared helper stays rule-local. Resolves in
   `resolve-ns`, the caller's namespace or the production's own."
  [runtime analysis production resolve-ns token]
  (let [summary (get-production-summary analysis production)
        candidates (resolve-rhs-types runtime summary resolve-ns token)
        declared (->declared-rhs-type-names summary)
        known (set (keys (:fact-types analysis)))]
    (or (not-empty (set/intersection candidates declared))
        (set/intersection candidates known))))

(defn- resolve-cursor-fact-type
  "The fact-type name a `:cursor` input points at, or nil. Deliberately independent of
   `navigate`'s non-empty-target rule, so a type with zero producers or zero consumers still
   roots a tree. Scoped RHS callsites win when the input names an enclosing production and a
   structural `:rhs` side, falling back to the global resolution when that production's callsites
   resolve nothing; everything else resolves globally. An omitted `:caller-ns` falls back to the
   enclosing production's namespace, as `navigate-scoped` does."
  [runtime analysis {:keys [production side caller-ns token]}]
  (let [caller-ns-sym (some-> caller-ns symbol)
        resolve-ns (or caller-ns-sym (some-> production symbol namespace symbol))
        scoped? (and production (= :rhs side) (get-production-summary analysis production))
        candidates (if scoped?
                     (or (not-empty (->scoped-rhs-candidates
                                     runtime analysis production resolve-ns token))
                         (->global-candidates runtime analysis resolve-ns token))
                     (->global-candidates runtime analysis resolve-ns token))]
    (first (sort candidates))))

(s/defn fact-type-provenance :- schema/FactTypeProvenanceResponse
  "Answers one `schema/FactTypeProvenanceInput` over `analysis`: a producer (upstream) or consumer
   (downstream) reference tree around one fact type or one production.

   `:depth` is how many production levels below the requested root to inline (`:full` expands
   until a path cycle repeats, `:cycle?`, or a production was already expanded in this response,
   `:seen?`). A `:cursor` root resolves any token to its fact type; a `:production` root expands
   that production one layer. Performs no input validation beyond what the schema cannot express —
   `clara.explorer.server.editor.client/fact-type-provenance` is the validating, logging JVM entry point."
  [analysis :- s/Any runtime :- schema/NavigateRuntime input :- schema/FactTypeProvenanceInput]
  (let [{:keys [node direction depth ancestors]} input
        {node-kind :kind node-name :name node-input :input} node
        runtime (->effective-runtime runtime analysis node-input)
        missing-ancestor (first (remove #(get-production-summary analysis %) ancestors))]
    (cond
      (not (contains? provenance-directions direction))
      {:error (format "unknown :direction %s" (pr-str direction))}

      (not (or (= :full depth) (and (integer? depth) (not (neg? depth)))))
      {:error (format ":depth must be a non-negative integer or :full, got %s" (pr-str depth))}

      (some? missing-ancestor)
      {:error (format "no production named %s" missing-ancestor)}

      :else
      (let [ctx {:runtime   runtime
                 :analysis  analysis
                 :direction direction
                 :ancestors (set ancestors)
                 :seen      (volatile! #{})
                 :remaining depth}]
        (case node-kind
          :cursor
          (if-let [type-name (resolve-cursor-fact-type runtime analysis node-input)]
            {:node (->fact-type-node ctx type-name nil)}
            {:error (format "no fact type found under cursor for token %s"
                            (pr-str (:token node-input)))})

          :production
          (let [root (->production-root-node ctx node-name)]
            (if (:error root) root {:node root}))

          {:error (format "unknown :node kind %s" (pr-str node-kind))})))))
