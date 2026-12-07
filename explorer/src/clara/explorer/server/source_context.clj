(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.server.source-context
  "Pure source/cursor → editor navigation context.

   The editors send the whole current buffer text and a cursor; this namespace answers which
   production encloses it, which structural side it is on, and which fact-type token is under it. It
   never resolves a token against analysis or a live namespace: that remains
   `clara.explorer.server.ns-form`'s job. The result carries only source-derived evidence, so the
   same operation runs on the JVM and under babashka.

   Parsing, coordinates, and the broken-buffer fallback live in
   `clara.explorer.server.source-parse`; this namespace only selects production, side, and token from
   the resulting concrete syntax tree. Two traversal rules follow from using that tree:

   - reader conditionals are transparent to descent, so a production or token inside `#?(:clj …)` is
     found without selecting features. Feature selection applies only in a condition's *type*
     position, when the cursor is elsewhere in that condition.
   - reader syntax is not selectable: a tagged literal's tag symbol, the `?`/`?@` marker, and a
     conditional's feature keywords never become the token."
  (:require [clara.explorer.server.source-parse :as source-parse]
            [clojure.string :as str]
            [rewrite-clj.node :as n]))

;; ---------------------------------------------------------------------------
;; Node predicates shared by the selectors
;; ---------------------------------------------------------------------------

(defn- contains-offset?
  "Whether `node`'s span contains `:offset` in `ctx`; a node ending at `:offset` does not."
  [{:keys [line-starts offset]} node]
  (when-let [{:keys [start end]} (source-parse/->node-span line-starts node)]
    (and (<= start offset) (< offset end))))

(defn- ends-at-offset?
  "Whether `node`'s span contains or ends at `:offset` in `ctx`, for token selection at end."
  [{:keys [line-starts offset]} node]
  (when-let [{:keys [start end]} (source-parse/->node-span line-starts node)]
    (and (<= start offset) (<= offset end))))

(def ^:private logical-operator-names #{":and" ":or" ":not" ":exists"})

(defn- logical-operator? [node]
  (and (n/keyword-node? node)
       (contains? logical-operator-names (n/string node))))

(def ^:private props-keys
  #{":clara-rules/insert-types"
    ":clara-rules/retract-types"
    ":insert-types"
    ":retract-types"})

(defn- get-unqualified-name
  "The name part of a symbol's source text: `r/defrule` → `defrule`."
  [^String text]
  (if-let [slash (str/last-index-of text "/")]
    (subs text (inc slash))
    text))

;; ---------------------------------------------------------------------------
;; Production detection
;; ---------------------------------------------------------------------------

(defn- extract-production-parts
  "The production's docstring, props map, and remaining body nodes, in source order.

   A string directly after the name is the docstring and a map directly after that (or after the
   name) is the props map; the body keeps the conditions, the `=>`, and the RHS."
  [form]
  (let [children (source-parse/get-significant-children form)
        after-name (subvec children (min 2 (count children)))
        docstring (when (and (seq after-name)
                             (source-parse/string-node? (first after-name)))
                    (first after-name))
        after-docstring (if docstring (subvec after-name 1) after-name)
        props (when (and (seq after-docstring)
                         (source-parse/map-node? (first after-docstring)))
                (first after-docstring))
        body (if props (subvec after-docstring 1) after-docstring)]
    {:docstring docstring
     :props props
     :body body}))

(defn- ->production-node
  "`node` as a configured production containing `:offset` in `ctx`, or nil.

   The docstring, props map, and body are computed once here and carried on the result, so token and
   side selection do not re-walk the form for each part."
  [{:keys [production-macros] :as ctx} node]
  (when (and (source-parse/list-node? node)
             (contains-offset? ctx node))
    (let [children (source-parse/get-significant-children node)
          head (first children)
          name-node (source-parse/unwrap-meta (second children))
          head-text (when (and head (n/symbol-node? head)) (n/string head))
          kind (when head-text (get production-macros (get-unqualified-name head-text)))]
      (when (and (contains? #{:rule :query} kind)
                 (n/symbol-node? name-node))
        (merge {:form node
                :kind kind
                :name (n/string name-node)}
               (extract-production-parts node))))))

(defn- find-production
  "The innermost configured production containing `:offset` in `ctx`, or nil."
  [ctx node]
  (when (contains-offset? ctx node)
    (or (some #(find-production ctx %)
              (source-parse/get-navigation-children node))
        (->production-node ctx node))))

;; ---------------------------------------------------------------------------
;; Production parts: docstring, props, conditions, side
;; ---------------------------------------------------------------------------

(defn- get-condition-nodes
  "The production's condition nodes, in source order, up to the top-level `=>`."
  [production]
  (take-while #(not (source-parse/symbol-named? % "=>"))
              (:body production)))

(defn- get-props-token
  "The props fact type containing `:offset` in `ctx`, or nil.

   Map entries are consecutive significant children of the source-ordered map node, so entries past
   array-map size still pair correctly."
  [{:keys [line-starts source] :as ctx} production]
  (when-let [props (:props production)]
    (some (fn [[key-node value-node]]
            (when (and key-node
                       value-node
                       (n/keyword-node? key-node)
                       (contains? props-keys (n/string key-node))
                       (source-parse/vector-node? value-node))
              (some (fn [element]
                      (when (ends-at-offset? ctx element)
                        (source-parse/get-node-text source line-starts element)))
                    (source-parse/get-significant-children value-node))))
          (partition 2 (source-parse/get-significant-children props)))))

(defn- get-side
  "The structural side of `:offset` in `ctx`: `:rhs` when a props map is present (it forces RHS),
   otherwise relative to the first top-level `=>`."
  [{:keys [line-starts offset]} production props]
  (if props
    :rhs
    (let [arrow (some #(when (source-parse/symbol-named? % "=>") %)
                      (:body production))]
      (if-let [arrow-start (when arrow
                             (:start (source-parse/->node-span line-starts arrow)))]
        (if (< offset arrow-start) :lhs :rhs)
        :lhs))))

;; ---------------------------------------------------------------------------
;; Condition type position
;; ---------------------------------------------------------------------------

(def ^:private unresolved
  "Returned when a condition's type position cannot be resolved, so the generic token fallbacks must
   not be tried for that condition. Distinct from nil, which means “keep looking”."
  ::unresolved)

(declare select-conditional-branch-at)

(defn- get-type-node
  "The node carrying the fact type in a condition's type position.

   Metadata is unwrapped, and a reader conditional is resolved to a branch: the branch containing the
   cursor when the cursor is inside the conditional, otherwise the `:clj`/`:default` branch. A
   splicing conditional that the cursor is not inside has no selectable type, so this answers
   `unresolved` rather than nil."
  [ctx node]
  (let [node (source-parse/unwrap-meta node)]
    (if (source-parse/conditional-node? node)
      (if-let [branch (select-conditional-branch-at ctx node)]
        (get-type-node ctx branch)
        (when (and (source-parse/splicing-conditional-node? node)
                   (not (contains-offset? ctx node)))
          unresolved))
      node)))

(defn- select-conditional-branch-at
  "The reader-conditional branch form that applies at `:offset` in `ctx`, or nil."
  [ctx node]
  (if (contains-offset? ctx node)
    (some (fn [{:keys [form]}]
            (when (and form (contains-offset? ctx form))
              form))
          (source-parse/get-conditional-pairs node))
    (source-parse/select-conditional-branch node)))

(defn- get-type-token
  "The token text for a condition's type node, without metadata prefixes."
  [{:keys [source line-starts] :as ctx} node]
  (let [node (get-type-node ctx node)]
    (cond
      (nil? node) nil
      (= unresolved node) unresolved
      :else (source-parse/get-node-text source line-starts node))))

(defn- get-condition-elements
  "The condition's significant children, with a leading `?binding <-` removed."
  [condition]
  (let [elements (source-parse/get-significant-children condition)]
    (if (and (>= (count elements) 2)
             (let [first-node (first elements)]
               (and (n/symbol-node? first-node)
                    (str/starts-with? (n/string first-node) "?")))
             (source-parse/symbol-named? (second elements) "<-"))
      (subvec elements 2)
      elements)))

(declare get-condition-type-token)

(defn- get-wrapper-type-token
  "The fact type of the first nested condition of a `:and`/`:or`/`:not`/`:exists` wrapper.

   A cursor on the operator or the opening bracket precedes the first child, so that child supplies
   the type."
  [{:keys [line-starts offset] :as ctx} condition]
  (some (fn [child]
          (when (source-parse/vector-node? child)
            (when-let [{:keys [start end]} (source-parse/->node-span line-starts child)]
              (when (or (and (<= start offset) (< offset end))
                        (< offset start))
                (get-condition-type-token ctx child)))))
        (rest (source-parse/get-significant-children condition))))

(defn- get-condition-type-token
  "The fact-type token of one condition vector, or nil, or `unresolved`."
  [ctx condition]
  (let [elements (get-condition-elements condition)]
    (cond
      (empty? elements) nil

      (and (>= (count elements) 3)
           (source-parse/keyword-named? (nth elements 1) ":from")
           (source-parse/vector-node? (nth elements 2)))
      (when-let [type-node (-> elements (nth 2) source-parse/get-significant-children first)]
        (get-type-token ctx type-node))

      (n/keyword-node? (first elements))
      (if (logical-operator? (first elements))
        (get-wrapper-type-token ctx condition)
        (get-type-token ctx (first elements)))

      :else
      (get-type-token ctx (first elements)))))

(defn- get-lhs-token
  "The LHS fact-type token for `:offset` in `ctx`, or nil, or `unresolved`."
  [ctx production side]
  (when (= side :lhs)
    (some (fn [condition]
            (when (and (source-parse/vector-node? condition)
                       (contains-offset? ctx condition))
              (get-condition-type-token ctx condition)))
          (get-condition-nodes production))))

;; ---------------------------------------------------------------------------
;; Docstring token
;; ---------------------------------------------------------------------------

(defn- token-character? [character]
  (boolean
   (when character
     (or (<= (int \a) (int character) (int \z))
         (<= (int \A) (int character) (int \Z))
         (<= (int \0) (int character) (int \9))
         (contains? #{\_ \. \: \/ \! \? \* \+ \< \> \-} character)))))

(defn- fact-type-shaped? [^String token]
  (or (re-find #"[:/.]" token)
      (and (pos? (.length token))
           (<= (int \A) (int (.charAt token 0)) (int \Z)))
      (str/includes? token "->")))

(defn- extract-word-at-offset
  "The token-character word in `content` containing or ending at `inner-offset`, or nil."
  [^String content inner-offset]
  (let [content-length (.length content)
        adjusted (if (and (pos? inner-offset)
                          (<= inner-offset content-length)
                          (or (= inner-offset content-length)
                              (not (token-character? (.charAt content inner-offset))))
                          (token-character? (.charAt content (dec inner-offset))))
                   (dec inner-offset)
                   inner-offset)]
    (when (and (<= 0 adjusted)
               (< adjusted content-length)
               (token-character? (.charAt content adjusted)))
      (let [token-start (loop [index adjusted]
                          (if (and (pos? index)
                                   (token-character? (.charAt content (dec index))))
                            (recur (dec index))
                            index))
            token-end (loop [index (inc adjusted)]
                        (if (and (< index content-length)
                                 (token-character? (.charAt content index)))
                          (recur (inc index))
                          index))]
        (subs content token-start token-end)))))

(defn- get-docstring-token
  "A fact-type-shaped word inside the docstring at `:offset` in `ctx`, or nil.

   The whole docstring is the token when the word is not fact-type-shaped: that odd fallback is
   current editor behavior and is preserved while the parser changes."
  [{:keys [line-starts offset source]} production]
  (when-let [docstring (:docstring production)]
    (when-let [{:keys [start end]} (source-parse/->node-span line-starts docstring)]
      (when (and (< start offset) (< offset end))
        (let [content-start (inc start)
              ^String content (source-parse/slice-source source content-start (dec end))]
          (when (and content (pos? (.length content)))
            (when-let [token (extract-word-at-offset content (- offset content-start))]
              (when (fact-type-shaped? token)
                token))))))))

;; ---------------------------------------------------------------------------
;; Fallback tokens
;; ---------------------------------------------------------------------------

(defn- tuple-token?
  "Whether `node` is a vector fact type containing `:offset` in `ctx`, with no parens, bindings,
   or `=` in its text."
  [{:keys [line-starts source] :as ctx} node]
  (let [children (source-parse/get-significant-children node)]
    (and (source-parse/vector-node? node)
         (seq children)
         (n/keyword-node? (first children))
         (not (logical-operator? (first children)))
         (contains-offset? ctx node)
         (let [text (source-parse/get-node-text source line-starts node)]
           (and text (not (re-find #"[()?=]" text)))))))

(defn- find-innermost
  "The innermost node at or below `node` satisfying `predicate`."
  [node predicate]
  (or (some #(find-innermost % predicate)
            (source-parse/get-navigation-children node))
      (when (predicate node) node)))

(defn- get-tuple-token [{:keys [source line-starts] :as ctx} root]
  (when-let [node (find-innermost root #(tuple-token? ctx %))]
    (source-parse/get-node-text source line-starts node)))

(defn- get-string-token [{:keys [source line-starts] :as ctx} root]
  (when-let [node (find-innermost root
                                  (fn [candidate]
                                    (and (source-parse/string-node? candidate)
                                         (contains-offset? ctx candidate))))]
    (source-parse/get-node-text source line-starts node)))

(defn- get-symbol-token [{:keys [source line-starts] :as ctx} root]
  (when-let [node (find-innermost root
                                  (fn [candidate]
                                    (and (or (n/symbol-node? candidate)
                                             (n/keyword-node? candidate))
                                         (ends-at-offset? ctx candidate))))]
    (source-parse/get-node-text source line-starts node)))

;; ---------------------------------------------------------------------------
;; Context assembly
;; ---------------------------------------------------------------------------

(defn- get-token
  [ctx {:keys [production root-form side props]}]
  (let [root (or (:form production) root-form)
        lhs (when production (get-lhs-token ctx production side))]
    (if (= unresolved lhs)
      nil
      (or (when production (get-docstring-token ctx production))
          props
          lhs
          (get-tuple-token ctx root)
          (get-string-token ctx root)
          (get-symbol-token ctx root)))))

(defn- ->ns-info
  "The `ns` form's text and namespace name, or an empty map when there is no readable `ns` form."
  [{:keys [source line-starts]} ns-node]
  (if-not ns-node
    {}
    (let [caller (source-parse/get-ns-node-name ns-node)
          text (source-parse/get-node-text source line-starts ns-node)]
      (cond-> {}
        text (assoc :ns-form text)
        caller (assoc :caller-ns caller)))))

(defn- ->context-base [ns-info production side]
  (cond-> {}
    (:ns-form ns-info) (assoc :ns-form (:ns-form ns-info))
    (:caller-ns ns-info) (assoc :caller-ns (:caller-ns ns-info))
    production (assoc :kind (:kind production))
    (and production (:caller-ns ns-info))
    (assoc :production (format "%s/%s" (:caller-ns ns-info) (:name production)))
    side (assoc :side side)))

(defn- ->context-for-form
  [ctx root-form ns-info]
  (let [production (find-production ctx root-form)
        props (when production (get-props-token ctx production))
        side (when production (get-side ctx production props))
        token (get-token ctx {:production production
                              :root-form root-form
                              :side side
                              :props props})]
    (cond-> (->context-base ns-info production side)
      token (assoc :token token))))

(defn- get-navigation-context
  "Answer the context for `cursor-offset` from an already parsed buffer."
  [{:keys [source cursor-offset production-macros parsed]}]
  (let [{:keys [nodes line-starts]} parsed
        ctx {:source source
             :line-starts line-starts
             :offset cursor-offset
             :production-macros production-macros}
        ns-info (->ns-info ctx (source-parse/find-ns-node nodes))
        cursor-node (source-parse/find-node-at line-starts nodes cursor-offset)]
    (if cursor-node
      (->context-for-form ctx cursor-node ns-info)
      (->context-base ns-info nil nil))))

(defn ->navigation-context
  "Answer the navigation context for `source` at `cursor`.

   The request is `clara.explorer.server.schema/NavigationContextInput`: the whole buffer text, a
   cursor of 1-based lines and Unicode code-point columns, and the editor's production-macro table.
   The macro table is request data, so this namespace reads no editor global; `:ns-form` and
   `:caller-ns` come from the buffer's own `ns` form, never from a connected REPL.

   A success returns a `clara.explorer.server.schema/NavigationContext` map with only the keys the
   source proves. Failures are `{:error :invalid-cursor}` or `{:error :unreadable-source}`; a
   cursor on no fact type is a success with no `:token`, which is what the editors use to show “not
   on a fact type”."
  [{:keys [source cursor production-macros]}]
  (if-not (string? source)
    {:error :unreadable-source}
    (let [line-starts (source-parse/->line-starts source)]
      (if-let [cursor-offset (source-parse/->cursor-offset source line-starts cursor)]
        (let [parsed (source-parse/parse-with-spans {:source source
                                                     :cursor-offset cursor-offset
                                                     :line-starts line-starts})]
          (if (:error parsed)
            parsed
            (get-navigation-context {:source source
                                     :cursor-offset cursor-offset
                                     :production-macros production-macros
                                     :parsed parsed})))
        {:error :invalid-cursor}))))

;; ---------------------------------------------------------------------------
;; Production position lookup
;; ---------------------------------------------------------------------------

(defn- comment-form?
  "Whether `node` is a `(comment …)` / `(clojure.core/comment …)` list."
  [node]
  (and (source-parse/list-node? node)
       (let [head (first (source-parse/get-significant-children node))]
         (and (n/symbol-node? head)
              (contains? #{"comment" "clojure.core/comment"} (n/string head))))))

(defn- matching-production-node?
  "Whether `node` is a configured production list defining `:target-name` (or `:production`)."
  [{:keys [production-macros production target-name]} node]
  (when (source-parse/list-node? node)
    (let [children (source-parse/get-significant-children node)
          head (first children)
          head-text (when (and head (n/symbol-node? head)) (n/string head))
          kind (when head-text (get production-macros (get-unqualified-name head-text)))]
      (when (contains? #{:rule :query} kind)
        (when-let [name-node (source-parse/unwrap-meta (second children))]
          (and (n/symbol-node? name-node)
               (let [name-text (n/string name-node)]
                 (or (= name-text target-name)
                     (= name-text production)))))))))

(defn- preferred-conditional-feature? [feature]
  (or (source-parse/keyword-named? feature ":clj")
      (source-parse/keyword-named? feature ":default")))

(defn- get-position-search-children
  "Child nodes to descend into when locating a production definition, skipping quoted and
   `(comment …)` forms and ordering `:clj`/`:default` branches ahead of other conditional branches."
  [node]
  (cond
    (contains? #{:quote :syntax-quote} (n/tag node)) []
    (comment-form? node) []

    (source-parse/conditional-node? node)
    (let [pairs (source-parse/get-conditional-pairs node)
          preferred (into []
                          (keep (fn [{:keys [feature form]}]
                                  (when (and form (preferred-conditional-feature? feature))
                                    form)))
                          pairs)
          others (into []
                       (keep (fn [{:keys [feature form]}]
                               (when (and form (not (preferred-conditional-feature? feature)))
                                 form)))
                       pairs)]
      (into preferred others))

    :else (source-parse/get-navigation-children node)))

(defn- find-production-node
  "The first configured production `:list` node matching `target` in `node`, in source order."
  [target node]
  (if (matching-production-node? target node)
    node
    (some #(find-production-node target %)
          (get-position-search-children node))))

(defn find-production-position
  "Find the opening position (`{:line :column}`, 1-based line and Unicode code-point column) of
   `production`'s defining form in `source`.

   The request is `clara.explorer.server.schema/ProductionPositionInput`: the whole buffer text,
   the target production name (`\"ns/rule\"` or `\"rule\"`), and the editor's production-macro
   table. Matches only an actual production definition — skipping comments, strings, `#_` discards,
   `(comment …)`, and quoted forms — and descends through wrappers (`let`, `do`, reader
   conditionals). Uses `source-parse/find-in-source`, so an unrelated broken form elsewhere in the
   buffer does not hide the target.

   Answers `{:line L :column C}`, `{:error :not-found}`, or `{:error :unreadable-source}`."
  [{:keys [source production production-macros]}]
  (cond
    (not (string? source))
    {:error :unreadable-source}

    (or (not (string? production))
        (str/blank? production))
    {:error :not-found}

    :else
    (let [target-name (get-unqualified-name production)]
      (if (or (str/blank? target-name) (empty? production-macros))
        {:error :not-found}
        (let [line-starts (source-parse/->line-starts source)
              target {:production-macros production-macros
                      :production production
                      :target-name target-name}
              outcome (source-parse/find-in-source
                       {:source source
                        :needle target-name
                        :line-starts line-starts}
                       (fn [{:keys [nodes]}]
                         (some #(find-production-node target %) nodes)))]
          (if-let [node (:found outcome)]
            (or (source-parse/->node-public-position source line-starts node)
                {:error :unreadable-source})
            outcome))))))
