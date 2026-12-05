(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.server.source-context
  "Pure source/cursor → editor navigation context.

   The editors send the whole current buffer text and a cursor; this namespace answers which
   production encloses it, which structural side it is on, and which fact-type token is under it.
   It never resolves a token against analysis or a live namespace: that remains
   `clara.explorer.server.ns-form`'s job. The result carries only source-derived evidence, so the
   same operation runs on the JVM and under babashka.

   Coordinates on the public boundary are 1-based lines and Unicode code-point columns. Edamame's
   native coordinates are UTF-16 code units, which is also what `subs` needs; conversion happens
   once at the cursor boundary, and step 5 will convert once when returning a found position.

   Reading is streamed top-level form by top-level form. Only the first `ns` form and the form
   containing the cursor are retained, so a long file's AST is never held and a later incomplete
   form is not read at all. A form that is incomplete but contains the cursor is retried once with
   synthetic closing delimiters; those delimiters are analysis-only and are clamped out of every
   returned source slice.

   Edamame attaches location metadata only to `IObj` values, so keywords, strings, and numbers —
   the most common fact types — arrive without a position. After each top-level form is read, this
   namespace annotates it: `IObj` values keep their metadata location, and non-`IObj` values are
   wrapped in `Located` with a source span derived from the source text. Structural helpers go
   through `node-value`/`node-range`, so the rest of the namespace is independent of which
   representation a node uses. Edamame's own `:postprocess` hook is deliberately not used: it also
   post-processes reader-conditional feature keywords, and wrapping those makes edamame reject
   `#?(…)` with a feature-must-be-a-keyword reader error.

   A fallback span is assigned only when the source children provably correspond to the parsed
   children. Source order is established instead of assumed: `#_` discards and non-matching reader
   conditionals contribute no child, a matching conditional contributes its selected branch (its
   branch's own children when it splices), and maps and sets are matched by key/element identity
   because their parsed iteration order is not their source order. When enumeration cannot prove
   the correspondence, that collection's children get no spans and token selection fails closed for
   them rather than returning text from a different source span. `IObj` nodes are unaffected: they
   carry their own edamame location —

   Namespace context and the cursor's form are acquired independently. The stream stops as soon as
   both are known, and when the cursor's form precedes the `ns` form it keeps reading only until the
   namespace is found, without retaining the forms in between."
  (:require [clojure.string :as str]
            [edamame.core :as edamame]))

;; ---------------------------------------------------------------------------
;; Public limits and diagnostics
;; ---------------------------------------------------------------------------

(def max-seeded-tags
  "Upper bound on the best-effort unknown-tag pre-scan. A source with more distinct tags still
   parses; tags beyond this bound are discovered by the bounded fallback restarts instead."
  256)

(def max-reader-restarts
  "Upper bound on full-operation restarts for tags the pre-scan missed."
  8)

(def ^:dynamic *diagnostics*
  "When bound to an atom, receives `merge`d diagnostics about one operation.

   This is measurement/test support only. It is never part of the response and is nil in normal
   calls: `:seeded-tags`, `:tag-limit-reached?`, `:scan-recoverable?`, `:reader-restarts`,
   `:recovered?`, and `:restart-limit-reached?`."
  nil)

(defn- record-diagnostics! [values]
  (when *diagnostics*
    (swap! *diagnostics* merge values)))

;; ---------------------------------------------------------------------------
;; Public coordinate conversion
;; ---------------------------------------------------------------------------

(defn public-column->utf16-offset
  "Convert a 1-based public code-point `column` in `line-text` to a zero-based UTF-16 offset.

   `column` may be `line-code-point-count + 1`, the end-of-line insertion position. Returns nil
   when the column is outside the valid range."
  [^String line-text column]
  (let [line-length (.codePointCount line-text 0 (.length line-text))]
    (when (and (pos-int? column) (<= column (inc line-length)))
      (.offsetByCodePoints line-text 0 (dec column)))))

(defn utf16-offset->public-column
  "Convert a zero-based UTF-16 offset in `line-text` to a 1-based public code-point column.

   `offset` must be a valid string index; conversion of an offset inside a surrogate pair treats
   it as the preceding code point, as Java's `codePointCount` does."
  [^String line-text offset]
  (when (and (integer? offset) (<= 0 offset (.length line-text)))
    (inc (.codePointCount line-text 0 offset))))

;; ---------------------------------------------------------------------------
;; Lexical scanner: tags, delimiters, and recovery
;; ---------------------------------------------------------------------------

(def ^:private open-chars
  #{\( \[ \{})

(def ^:private close-for
  {\( \)
   \[ \]
   \{ \}})

(def ^:private close-chars
  (set (vals close-for)))

(def ^:private tag-delimiter-chars
  #{\( \) \[ \] \{ \} \" \' \; \@ \^ \` \~ \\ \#})

(def ^:private tag-dispatch-chars
  "Characters that make `#` a reader-dispatch prefix rather than an unknown tag."
  #{\_ \? \= \' \# \: \< \! \^ \" \( \{ \@ \~ \` \, \; \) \] \} \\})

(defn- whitespace-or-comma? [c]
  (or (= c \,) (Character/isWhitespace (int c))))

(defn- tag-terminator? [c]
  (or (whitespace-or-comma? c)
      (contains? tag-delimiter-chars c)))

(defn- tag-start? [c]
  (and (some? c)
       (not (tag-terminator? c))
       (not (contains? tag-dispatch-chars c))))

(declare skip-form)

(defn- skip-string
  "Index after the string starting at `i`, or nil when it is unterminated."
  [^String source i]
  (let [n (.length source)]
    (loop [j (inc i)]
      (if (>= j n)
        nil
        (let [c (.charAt source j)]
          (cond
            (= c \\) (recur (+ j 2))
            (= c \") (inc j)
            :else (recur (inc j))))))))

(defn- skip-comment
  "Index after the comment beginning at `i`, or end of source."
  [^String source i]
  (let [n (.length source)
        newline (.indexOf source "\n" (inc i))]
    (if (neg? newline) n (inc newline))))

(defn- skip-trivia
  "Index of the first non-whitespace, non-comma, non-comment character at or after `i`."
  [^String source i]
  (let [n (.length source)]
    (loop [j i]
      (if (>= j n)
        j
        (let [c (.charAt source j)]
          (cond
            (whitespace-or-comma? c) (recur (inc j))
            (= c \;) (recur (skip-comment source j))
            :else j))))))

(defn- skip-atom
  "Index after the atom starting at `i`."
  [^String source i]
  (let [n (.length source)]
    (loop [j i]
      (if (or (>= j n) (tag-terminator? (.charAt source j)))
        j
        (recur (inc j))))))

(defn- skip-char-literal
  "Index after the character literal starting at `i` (its backslash).

   A character literal is a backslash plus one character, or plus an alphanumeric run for named,
   octal, and Unicode literals such as `\\newline`, `\\o101`, and `\\u00e9`. Treating every literal as
   two characters would leave the tail of a named literal behind and shift every following sibling
   span, so this has to match the reader."
  [^String source i]
  (let [n (.length source)
        j (inc i)]
    (if (>= j n)
      n
      (if (Character/isLetterOrDigit (int (.charAt source j)))
        (loop [k (inc j)]
          (if (and (< k n) (Character/isLetterOrDigit (int (.charAt source k))))
            (recur (inc k))
            k))
        (inc j)))))

(defn- skip-balanced
  "Index after the collection opening at `i`, or nil when it is unbalanced or unterminated."
  [^String source i]
  (let [n (.length source)
        opening (.charAt source i)]
    (loop [j (inc i) stack [opening]]
      (if (>= j n)
        nil
        (let [c (.charAt source j)]
          (cond
            (= c \") (if-let [k (skip-string source j)] (recur k stack) nil)
            (= c \;) (recur (skip-comment source j) stack)
            (= c \\) (recur (skip-char-literal source j) stack)
            (= c \#) (if (and (< (inc j) n) (= \_ (.charAt source (inc j))))
                       (if-let [k (skip-form source (+ j 2))] (recur k stack) nil)
                       (recur (inc j) stack))
            (contains? open-chars c) (recur (inc j) (conj stack c))
            (contains? close-chars c) (if (= c (get close-for (peek stack)))
                                        (if (= 1 (count stack))
                                          (inc j)
                                          (recur (inc j) (pop stack)))
                                        nil)
            :else (recur (inc j) stack)))))))

(defn- skip-prefix-end
  "Index after a quote/deref/unquote prefix at `i`."
  [^String source i]
  (if (and (= \~ (.charAt source i))
           (< (inc i) (.length source))
           (= \@ (.charAt source (inc i))))
    (+ i 2)
    (inc i)))

(defn- skip-dispatch
  "Index after the reader-dispatch form starting at `i` (the first `#`), or nil."
  [^String source i]
  (let [n (.length source)
        j (inc i)]
    (if (>= j n)
      n
      (let [c (.charAt source j)]
        (cond
          (= c \_) (skip-form source (+ j 1))
          (= c \") (skip-string source j)
          (= c \{) (skip-balanced source j)
          (= c \() (skip-balanced source j)
          (= c \?) (skip-form source (if (and (< (inc j) n) (= \@ (.charAt source (inc j))))
                                       (+ j 2)
                                       (+ j 1)))
          (= c \') (skip-form source (+ j 1))
          (= c \=) (skip-form source (+ j 1))
          (= c \^) (skip-form source (skip-form source (+ j 1)))
          (= c \#) (skip-atom source (+ j 1))
          (= c \!) (skip-comment source j)
          :else (skip-form source (skip-atom source j)))))))

(defn- skip-form
  "Index after the form starting at `i`, or nil when the form is incomplete.

   This is a best-effort skipper for `#_`-discarded forms, not a validator: it only has to find
   the end of the discarded text without collecting tags or delimiters from inside it."
  [^String source i]
  (when (some? i)
    (let [i (skip-trivia source i)
          n (.length source)]
      (when (< i n)
        (let [c (.charAt source i)]
          (cond
            (= c \") (skip-string source i)
            (= c \\) (skip-char-literal source i)
            (contains? open-chars c) (skip-balanced source i)
            (= c \#) (skip-dispatch source i)
            (contains? #{\' \` \~ \@} c) (skip-form source (skip-prefix-end source i))
            (= c \^) (when-let [metadata-end (skip-form source (inc i))]
                       (skip-form source metadata-end))
            :else (skip-atom source i)))))))

(defn- add-reader-tag [tags tag-limit? tag]
  (cond
    (nil? tag) [tags tag-limit?]
    (contains? tags tag) [tags tag-limit?]
    (< (count tags) max-seeded-tags) [(conj tags tag) tag-limit?]
    :else [tags true]))

(defn- scan-result [tags tag-limit? stack complete? reason]
  (cond-> {:tags tags
           :tag-limit-reached? tag-limit?
           :open-delimiters stack}
    complete?
    (assoc :recoverable? true
           :recovery-suffix (if (seq stack)
                              (str "\n" (apply str (map close-for (reverse stack))))
                              ""))

    (not complete?)
    (assoc :recoverable? false
           :recovery-suffix nil
           :reason reason)))

(defn scan-source
  "Lexically scan `source` without reading forms.

   Returns `{:tags #{symbol …} :tag-limit-reached? bool :open-delimiters [char …]
   :recoverable? bool :recovery-suffix string-or-nil :reason keyword}`. Tags are the best-effort
   reader seeds found outside strings, comments, regex and character literals, and `#_`-discarded
   forms. Reader-dispatch and namespaced-map prefixes are not mistaken for tags, while real tags
   nested inside those forms are still collected. The scan never decides readability: the parser
   does."
  [^String source]
  (let [n (.length source)]
    (loop [i 0 stack [] tags #{} tag-limit? false]
      (if (>= i n)
        (scan-result tags tag-limit? stack true nil)
        (let [c (.charAt source i)]
          (cond
            (= c \") (if-let [j (skip-string source i)]
                       (recur j stack tags tag-limit?)
                       (scan-result tags tag-limit? stack false :unterminated-string))

            (= c \;) (recur (skip-comment source i) stack tags tag-limit?)

            (= c \\) (recur (skip-char-literal source i) stack tags tag-limit?)

            (contains? open-chars c) (recur (inc i) (conj stack c) tags tag-limit?)

            (contains? close-chars c)
            (if (= c (get close-for (peek stack)))
              (recur (inc i) (pop stack) tags tag-limit?)
              (scan-result tags tag-limit? stack false :mismatched-delimiter))

            (= c \#)
            (let [j (inc i)
                  c2 (when (< j n) (.charAt source j))]
              (cond
                (= c2 \_) (if-let [k (skip-form source (+ j 1))]
                            (recur k stack tags tag-limit?)
                            (scan-result tags tag-limit? stack false :incomplete-discard))

                (= c2 \#) (recur (skip-atom source (+ j 1)) stack tags tag-limit?)

                (tag-start? c2)
                (let [k (skip-atom source j)
                      tag (try (symbol (subs source j k)) (catch Throwable _ nil))
                      [tags tag-limit?] (add-reader-tag tags tag-limit? tag)]
                  (recur k stack tags tag-limit?))

                :else (recur (inc i) stack tags tag-limit?)))

            :else (recur (inc i) stack tags tag-limit?)))))))

(defn find-reader-tags
  "The best-effort unknown-tag seed set for `source`, bounded by [[max-seeded-tags]]."
  [^String source]
  (:tags (scan-source source)))

(defn recovery-suffix
  "The synthetic delimiter suffix that makes `source` readable, or a failure reason.

   Returns `{:ok? true :suffix \"\\n])\"}` when closing the unmatched delimiters is safe, or
   `{:ok? false :reason :unterminated-string|:mismatched-delimiter|:incomplete-discard}`."
  [^String source]
  (let [{:keys [recoverable? recovery-suffix reason]} (scan-source source)]
    (if recoverable?
      {:ok? true :suffix recovery-suffix}
      {:ok? false :reason reason})))

;; ---------------------------------------------------------------------------
;; Reader-conditional selection
;; ---------------------------------------------------------------------------

(def read-cond-features
  "The features the shared reader selects for a reader conditional.

   This is request-independent: the backend reads buffer text, not a build target, and `:clj` is the
   only feature either editor can select. Child-span enumeration uses the same set, so a conditional
   is either refined to the branch edamame selected or elided exactly as edamame elides it."
  #{:clj})

(defn- reader-conditional-prefix
  "The reader conditional whose `#` is at `i`, as `{:open <index of ( > :splicing? bool}`, or nil."
  [^String source i]
  (let [n (.length source)
        j (inc i)]
    (when (and (< j n) (= \? (.charAt source j)))
      (let [after-question (skip-trivia source (inc j))
            splicing? (and (< after-question n) (= \@ (.charAt source after-question)))
            open (skip-trivia source (if splicing? (inc after-question) after-question))]
        (when (and (< open n) (= \( (.charAt source open)))
          {:open open :splicing? splicing?})))))

(declare skip-elided-trivia)

(defn- conditional-branch
  "The span of the branch a reader conditional selects, `:elided`, or nil when unreadable.

   `open` is the index of the conditional's opening parenthesis. Selection mirrors the reader: the
   first feature in [[read-cond-features]] or `:default` wins, and a conditional with no matching
   branch contributes no form to its parent at all."
  [^String source open]
  (let [n (.length source)]
    (loop [i (skip-elided-trivia source (inc open) n)]
      (cond
        (nil? i) nil
        (>= i n) nil

        (= \) (.charAt source i)) :elided

        :else
        (let [feature-end (skip-atom source i)
              feature (when (and (= \: (.charAt source i)) (< i feature-end))
                        (try (keyword (subs source (inc i) feature-end))
                             (catch Throwable _ nil)))
              form-start (skip-elided-trivia source feature-end n)]
          (cond
            (or (nil? feature) (nil? form-start) (>= form-start n)) nil
            (= \) (.charAt source form-start)) nil
            :else
            (when-let [form-end (skip-form source form-start)]
              (if (or (contains? read-cond-features feature) (= :default feature))
                {:start form-start :end form-end}
                (recur (skip-elided-trivia source form-end n))))))))))

(declare child-spans)

(defn- conditional-child-spans
  "The child spans a reader conditional contributes, or nil when it cannot be enumerated.

   A matching conditional stands for its selected branch; a matching `#?@` stands for that branch's
   own children, which is what the reader splices in; a non-matching conditional stands for
   nothing."
  [^String source i {:keys [open splicing?]}]
  (when-let [dispatch-end (skip-form source i)]
    (let [branch (conditional-branch source open)]
      (cond
        (nil? branch) nil
        (= :elided branch) {:span-end dispatch-end :spans []}
        splicing? (when-let [spliced (child-spans source (:start branch) (:end branch))]
                    {:span-end dispatch-end :spans spliced})
        :else
        (if-let [nested-prefix (reader-conditional-prefix source (:start branch))]
          (when-let [nested (conditional-child-spans source (:start branch) nested-prefix)]
            {:span-end dispatch-end :spans (:spans nested)})
          {:span-end dispatch-end :spans [(select-keys branch [:start :end])]})))))

;; ---------------------------------------------------------------------------
;; Location-aware nodes
;; ---------------------------------------------------------------------------

(defrecord Located [value range])

(defn- located? [x]
  (instance? Located x))

(defn- node-value [x]
  (if (located? x) (:value x) x))

(defn- line-starts [^String source]
  (let [n (.length source)]
    (loop [i 0 starts [0]]
      (if (>= i n)
        starts
        (if (= \newline (.charAt source i))
          (recur (inc i) (conj starts (inc i)))
          (recur (inc i) starts))))))

(defn- loc->range
  "Convert a `{:row :col :end-row :end-col}` location to absolute UTF-16 offsets."
  [line-starts loc]
  (let [line-count (count line-starts)]
    (when (and loc
               (= 4 (count (select-keys loc [:row :col :end-row :end-col])))
               (<= 1 (:row loc) line-count)
               (<= 1 (:end-row loc) line-count)
               (pos-int? (:col loc))
               (pos-int? (:end-col loc)))
      {:start (+ (nth line-starts (dec (:row loc))) (dec (:col loc)))
       :end (+ (nth line-starts (dec (:end-row loc))) (dec (:end-col loc)))})))

(defn- node-range [line-starts node]
  (if (located? node)
    (:range node)
    (loc->range line-starts (meta node))))

(defn- collection-inner-bounds
  "The inner start/end of the collection whose outer range is `[start end)`."
  [^String source start end]
  (let [limit (min end (.length source))]
    (loop [i start]
      (cond
        (>= i limit) nil
        (contains? open-chars (.charAt source i)) {:inner-start (inc i) :inner-end (dec end)}
        :else (recur (inc i))))))

(defn- skip-elided-trivia
  "Index of the next child form at or after `i`, skipping trivia and `#_`-discarded forms.

   A `#_` form is elided by the reader, so it is elided here too. Returns nil when a discarded form
   is incomplete or runs past `limit`."
  [^String source i limit]
  (let [n (.length source)]
    (loop [j i]
      (let [j (skip-trivia source j)]
        (cond
          (>= j limit) j

          (and (< (inc j) n)
               (= \# (.charAt source j))
               (= \_ (.charAt source (inc j))))
          (when-let [discard-end (skip-form source (+ j 2))]
            (when (<= discard-end limit)
              (recur discard-end)))

          :else j)))))

(defn- child-spans
  "Source spans of the children inside the collection range `[start end)`, in source order.

   Edamame elides `#_` forms and non-matching reader conditionals and selects a single branch of a
   matching one, so the source children are enumerated the same way; otherwise the positional
   pairing in `annotate-children` would hand a node a span that belongs to a sibling. Returns nil
   when a child cannot be enumerated, so the caller can decline to assign spans rather than
   mis-associate them."
  [^String source start end]
  (if-let [{:keys [inner-start inner-end]} (collection-inner-bounds source start end)]
    (loop [i (skip-elided-trivia source inner-start inner-end)
           spans []]
      (cond
        (nil? i)
        nil

        (>= i inner-end)
        (vec spans)

        :else
        (let [prefix (reader-conditional-prefix source i)
              child (if prefix
                      (conditional-child-spans source i prefix)
                      (when-let [form-end (skip-form source i)]
                        (when (<= form-end inner-end)
                          {:span-end form-end :spans [{:start i :end form-end}]})))]
          (if (nil? child)
            nil
            (recur (skip-elided-trivia source (:span-end child) inner-end)
                   (into spans (:spans child)))))))
    []))

(defn- slice-exact
  "A source slice clamped to the original source. Synthetic recovery delimiters never leak."
  [^String source start end]
  (when (and (integer? start) (integer? end) (<= 0 start end))
    (let [n (.length source)
          start (min start n)
          end (min end n)]
      (when (< start n)
        (subs source start end)))))

(defn- metadata-stripped-start
  "The start of `[start end)` with any leading `^` metadata prefixes removed.

   Edamame's location for a form with metadata starts at the `^`, but the form's own text — the text
   a token must be — starts after it."
  [^String source start end]
  (loop [i (skip-trivia source start)]
    (if (and (< i end) (= \^ (.charAt source i)))
      (if-let [metadata-end (skip-form source (inc i))]
        (let [next-start (skip-trivia source metadata-end)]
          (if (< next-start end) (recur next-start) start))
        start)
      i)))

(defn- node-text [^String source line-starts node]
  (when-let [{:keys [start end]} (node-range line-starts node)]
    (slice-exact source (metadata-stripped-start source start end) end)))

(defn- contains-node-offset? [line-starts node offset]
  (when-let [{:keys [start end]} (node-range line-starts node)]
    (and (<= start offset) (< offset end))))

(defn- token-contains-offset? [line-starts node offset]
  (when-let [{:keys [start end]} (node-range line-starts node)]
    (and (<= start offset) (<= offset end))))

(defn- rebuild-sequential
  "`children` as the same kind of collection as `value`: a vector stays a vector, and everything
   else — a list or a lazy seq — becomes a list."
  [value children]
  (if (vector? value)
    (vec children)
    (apply list children)))

(defn- read-source-form
  "The single form occupying `span`, as `{:form value}`, or nil when unreadable.

   Positions on the returned nodes are relative to the slice, so callers use this only to identify
   the corresponding parsed node — never for its locations. A `nil` or `false` form is a legitimate
   value, which is why the result is wrapped rather than returned directly."
  [^String source opts {:keys [start end]}]
  (when-let [text (slice-exact source start end)]
    (try
      (let [form (edamame/parse-next (edamame/reader text) opts)]
        (when-not (= form ::eof) {:form form}))
      (catch Throwable _ nil))))

(declare annotate-node)

(defn- annotate-map-children
  "Annotate a map's children from its source-ordered key/value spans.

   A map's iteration order stops matching its source order once it grows past an array map, so
   entries cannot be paired positionally. Keys are unique in a map, so the key read back from its
   own span identifies its parsed entry exactly, and matching by value instead of by key could
   associate a span with the wrong occurrence of a duplicated value."
  [line-starts ^String source opts value range]
  (let [spans (child-spans source (:start range) (:end range))]
    (when (and spans
               (even? (count spans))
               (= (count spans) (* 2 (count value))))
      (let [entries (mapv (fn [[key-span value-span]]
                            (when-let [{:keys [form]} (read-source-form source opts key-span)]
                              (when-let [[key-node value-node] (find value form)]
                                [(annotate-node line-starts source opts key-node key-span)
                                 (annotate-node line-starts source opts value-node value-span)])))
                          (partition 2 spans))]
        (when (every? some? entries)
          (into {} entries))))))

(defn- annotate-set-children
  "Annotate a set's children from its source-ordered element spans.

   Like a map, a set's parsed iteration order is not its source order, and its elements are unique,
   so each element read back from its span identifies exactly one parsed member."
  [line-starts ^String source opts value range]
  (let [spans (child-spans source (:start range) (:end range))]
    (when (and spans (= (count spans) (count value)))
      (let [elements (mapv (fn [span]
                             (when-let [{:keys [form]} (read-source-form source opts span)]
                               (when (contains? value form)
                                 (annotate-node line-starts source opts (get value form) span))))
                           spans)]
        (when (every? some? elements)
          (into #{} elements))))))

(defn- annotate-sequential-children
  "Annotate a list's or vector's children by pairing source order with parsed order.

   The two orders are the same only when every source child produced exactly one parsed child, so a
   count mismatch — an unmodelled elision, or a splice the scanner could not expand — declines to
   assign spans at all instead of shifting every following sibling."
  [line-starts ^String source opts value range]
  (let [spans (child-spans source (:start range) (:end range))
        children (vec value)]
    (when (and spans (= (count spans) (count children)))
      (rebuild-sequential value
                          (mapv (fn [child span]
                                  (annotate-node line-starts source opts child span))
                                children
                                spans)))))

(defn- annotate-children
  "The annotated collection, or nil when its children's spans cannot be assigned safely."
  [line-starts ^String source opts value range]
  (cond
    (map? value) (annotate-map-children line-starts source opts value range)
    (set? value) (annotate-set-children line-starts source opts value range)
    :else (annotate-sequential-children line-starts source opts value range)))

(defn- annotate-node
  "Give every node in a parsed form a range.

   `IObj` collections and symbols use edamame's metadata; keywords, strings, numbers, and other
   non-`IObj` values are wrapped in `Located` with a span from their parent's source text. A
   collection whose children cannot be matched to source spans keeps its parsed value and leaves
   its children unannotated, so token selection inside it yields nothing rather than the wrong text.

   Edamame's `:postprocess` hook is not used for this: it also post-processes reader-conditional
   feature keywords, and wrapping those makes edamame reject `#?(…)`."
  [line-starts ^String source opts node fallback-span]
  (if (instance? clojure.lang.IObj node)
    (if (coll? node)
      (if-let [range (or (loc->range line-starts (meta node)) fallback-span)]
        (if-let [annotated (annotate-children line-starts source opts node range)]
          (with-meta annotated (or (meta node) {}))
          node)
        node)
      node)
    (->Located node fallback-span)))

(defn- child-nodes [node]
  (let [value (node-value node)]
    (cond
      (map? value) (mapcat (fn [[k v]] [k v]) value)
      (coll? value) (seq value)
      :else nil)))

;; ---------------------------------------------------------------------------
;; Reader failure classification
;; ---------------------------------------------------------------------------

(defn- unknown-tag [^Throwable error]
  (when-let [message (.getMessage error)]
    (when-let [[_ tag] (re-find #"No reader function for tag (.+)$" message)]
      (try (symbol (str/trim tag)) (catch Throwable _ nil)))))

(defn- eof-error? [^Throwable error]
  (let [message (or (.getMessage error) "")
        data (ex-data error)]
    (or (contains? data :edamame/expected-delimiter)
        (str/includes? message "EOF while reading")
        (str/includes? message "Unexpected EOF"))))

(defn- form-head-symbol
  "The head symbol of the list beginning at `offset`, or nil."
  [^String source offset]
  (let [n (.length source)
        i (skip-trivia source offset)]
    (when (and (< i n) (= \( (.charAt source i)))
      (let [j (skip-trivia source (inc i))
            end (skip-atom source j)]
        (when (< j end)
          (try (symbol (subs source j end)) (catch Throwable _ nil)))))))

(defn- ns-form-head? [^String source offset]
  (contains? #{'ns 'clojure.core/ns} (form-head-symbol source offset)))

(defn- reader-options [readers]
  {:all true
   :read-cond :allow
   :features read-cond-features
   :auto-resolve (fn [alias]
                   (if (= :current alias)
                     'clara.explorer.source-context.sentinel
                     (symbol (name alias))))
   :readers readers
   :eof ::eof})

(defn- read-next!
  [reader normalized-opts ^String source form-start forms-read]
  (try
    (edamame/parse-next reader normalized-opts)
    (catch Throwable error
      (let [tag (unknown-tag error)]
        (throw
         (cond
           tag (ex-info "unknown reader tag" {:code :unknown-tag :tag tag} error)
           (eof-error? error) (ex-info "incomplete source form"
                                       {:code :eof
                                        :forms-read forms-read
                                        :form-start form-start
                                        :ns-form? (ns-form-head? source form-start)}
                                       error)
           :else (ex-info "unreadable source" {:code :unreadable} error)))))))

;; ---------------------------------------------------------------------------
;; Production, side, and token selection
;; ---------------------------------------------------------------------------

(defn- production-node
  [node line-starts offset production-macros]
  (let [value (node-value node)]
    (when (and (seq? value) (contains-node-offset? line-starts node offset))
      (let [head (first value)
            name-node (second value)
            head-value (node-value head)
            name-value (node-value name-node)
            kind (when (symbol? head-value)
                   (get production-macros (name head-value)))]
        (when (and (contains? #{:rule :query} kind)
                   (symbol? name-value))
          {:form node
           :form-value value
           :kind kind
           :name (str name-value)})))))

(defn- find-production [node line-starts offset production-macros]
  (when (contains-node-offset? line-starts node offset)
    (let [self (production-node node line-starts offset production-macros)
          child (some #(find-production % line-starts offset production-macros)
                      (child-nodes node))]
      (or child self))))

(defn- ->ns-info [form line-starts ^String source]
  (let [value (node-value form)]
    (when (and (seq? value)
               (contains? #{'ns 'clojure.core/ns} (node-value (first value))))
      (let [name-node (second value)
            name-value (node-value name-node)
            caller (when (symbol? name-value) (str name-value))
            text (node-text source line-starts form)]
        (cond-> {}
          text (assoc :ns-form text)
          caller (assoc :caller-ns caller))))))

(defn- docstring-node [production]
  (let [doc (first (drop 2 (:form-value production)))]
    (when (string? (node-value doc)) doc)))

(defn- props-node [production]
  (let [after (drop 2 (:form-value production))
        after (if (string? (node-value (first after))) (rest after) after)
        props (first after)]
    (when (map? (node-value props)) props)))

(defn- condition-nodes [production]
  (let [after (drop 2 (:form-value production))
        after (if (string? (node-value (first after))) (rest after) after)
        after (if (map? (node-value (first after))) (rest after) after)]
    (take-while #(not= '=> (node-value %)) after)))

(def ^:private props-keys
  #{:clara-rules/insert-types
    :clara-rules/retract-types
    :insert-types
    :retract-types})

(defn- props-token [production line-starts offset ^String source]
  (when-let [props (props-node production)]
    (some (fn [[k v]]
            (when (contains? props-keys (node-value k))
              (let [value (node-value v)]
                (when (vector? value)
                  (some (fn [element]
                          (when (token-contains-offset? line-starts element offset)
                            (node-text source line-starts element)))
                        value)))))
          (node-value props))))

(defn- token-char? [c]
  (boolean
   (when c
     (or (<= (int \a) (int c) (int \z))
         (<= (int \A) (int c) (int \Z))
         (<= (int \0) (int c) (int \9))
         (contains? #{\_ \. \: \/ \! \? \* \+ \< \> \-} c)))))

(defn- fact-type-shaped? [^String token]
  (or (re-find #"[:/.]" token)
      (and (pos? (.length token))
           (<= (int \A) (int (.charAt token 0)) (int \Z)))
      (str/includes? token "->")))

(defn- docstring-token [production line-starts offset ^String source]
  (when-let [doc (docstring-node production)]
    (when-let [{:keys [start end]} (node-range line-starts doc)]
      (when (and (< start offset) (< offset end))
        (let [content-start (inc start)
              content-end (dec end)
              content (slice-exact source content-start content-end)]
          (when (and content (pos? (.length ^String content)))
            (let [content-length (.length ^String content)
                  inner-offset (- offset content-start)
                  inner-offset (cond-> inner-offset
                                 (and (pos? inner-offset)
                                      (<= inner-offset content-length)
                                      (or (= inner-offset content-length)
                                          (not (token-char? (.charAt ^String content inner-offset))))
                                      (token-char? (.charAt ^String content (dec inner-offset))))
                                 dec)]
              (when (and (<= 0 inner-offset) (< inner-offset content-length)
                         (token-char? (.charAt ^String content inner-offset)))
                (let [token-start (loop [i inner-offset]
                                    (if (and (pos? i)
                                             (token-char? (.charAt ^String content (dec i))))
                                      (recur (dec i))
                                      i))
                      token-end (loop [i (inc inner-offset)]
                                  (if (and (< i content-length)
                                           (token-char? (.charAt ^String content i)))
                                    (recur (inc i))
                                    i))
                      token (subs content token-start token-end)]
                  (when (fact-type-shaped? token) token))))))))))

(defn- side-of [production props line-starts offset]
  (if props
    :rhs
    (let [arrow (some #(when (= '=> (node-value %)) %) (drop 2 (:form-value production)))
          arrow-start (when arrow (some-> (node-range line-starts arrow) :start))]
      (cond
        (nil? arrow-start) :lhs
        (< offset arrow-start) :lhs
        :else :rhs))))

(defn- condition-elements [condition]
  (let [elements (vec (node-value condition))]
    (if (and (>= (count elements) 2)
             (let [first-value (node-value (first elements))]
               (and (symbol? first-value)
                    (str/starts-with? (str first-value) "?")))
             (= '<- (node-value (second elements))))
      (subvec elements 2)
      elements)))

(defn- logical-operator? [value]
  (contains? #{:and :or :not :exists} value))

(declare condition-type-token)

(defn- wrapper-type-token [condition line-starts offset ^String source]
  (some (fn [child]
          (when (vector? (node-value child))
            (let [range (node-range line-starts child)]
              (cond
                (nil? range) nil
                (contains-node-offset? line-starts child offset)
                (condition-type-token child line-starts offset source)
                (< offset (:start range))
                (condition-type-token child line-starts offset source)
                :else nil))))
        (rest (node-value condition))))

(defn- condition-type-token [condition line-starts offset ^String source]
  (let [elements (condition-elements condition)]
    (cond
      (empty? elements) nil

      (and (>= (count elements) 3)
           (= :from (node-value (nth elements 1)))
           (vector? (node-value (nth elements 2))))
      (let [from-vector (nth elements 2)]
        (node-text source line-starts (first (node-value from-vector))))

      (keyword? (node-value (first elements)))
      (if (logical-operator? (node-value (first elements)))
        (wrapper-type-token condition line-starts offset source)
        (node-text source line-starts (first elements)))

      :else
      (node-text source line-starts (first elements)))))

(defn- lhs-token [production side line-starts offset ^String source]
  (when (= side :lhs)
    (some (fn [condition]
            (when (and (vector? (node-value condition))
                       (contains-node-offset? line-starts condition offset))
              (condition-type-token condition line-starts offset source)))
          (condition-nodes production))))

(defn- tuple-token? [node line-starts offset ^String source]
  (let [value (node-value node)]
    (and (vector? value)
         (seq value)
         (keyword? (node-value (first value)))
         (not (logical-operator? (node-value (first value))))
         (contains-node-offset? line-starts node offset)
         (let [text (node-text source line-starts node)]
           (and text (not (re-find #"[()?=]" text)))))))

(defn- find-innermost [node line-starts offset predicate]
  (let [self (when (predicate node) node)
        child (some #(find-innermost % line-starts offset predicate)
                    (child-nodes node))]
    (or child self)))

(defn- tuple-token [root line-starts offset ^String source]
  (when-let [node (find-innermost root line-starts offset
                                  #(tuple-token? % line-starts offset source))]
    (node-text source line-starts node)))

(defn- string-token [root line-starts offset ^String source]
  (when-let [node (find-innermost root line-starts offset
                                  (fn [candidate]
                                    (and (string? (node-value candidate))
                                         (contains-node-offset? line-starts candidate offset))))]
    (node-text source line-starts node)))

(defn- symbol-token [root line-starts offset ^String source]
  (when-let [node (find-innermost root line-starts offset
                                  (fn [candidate]
                                    (let [value (node-value candidate)]
                                      (and (or (symbol? value) (keyword? value))
                                           (token-contains-offset? line-starts candidate offset)))))]
    (node-text source line-starts node)))

(defn- token-at
  [production root-form side props line-starts offset ^String source]
  (let [root (or (:form production) root-form)]
    (or (when production (docstring-token production line-starts offset source))
        props
        (when production (lhs-token production side line-starts offset source))
        (tuple-token root line-starts offset source)
        (string-token root line-starts offset source)
        (symbol-token root line-starts offset source))))

(defn- context-base [ns-info production side]
  (cond-> {}
    (:ns-form ns-info) (assoc :ns-form (:ns-form ns-info))
    (:caller-ns ns-info) (assoc :caller-ns (:caller-ns ns-info))
    production (assoc :kind (:kind production))
    (and production (:caller-ns ns-info))
    (assoc :production (str (:caller-ns ns-info) "/" (:name production)))
    side (assoc :side side)))

(defn- context-for-form
  [root-form line-starts offset ^String source ns-info production-macros]
  (let [production (find-production root-form line-starts offset production-macros)
        props (when production (props-token production line-starts offset source))
        side (when production (side-of production props line-starts offset))
        token (token-at production root-form side props line-starts offset source)]
    (cond-> (context-base ns-info production side)
      token (assoc :token token))))

;; ---------------------------------------------------------------------------
;; Cursor validation and streaming analysis
;; ---------------------------------------------------------------------------

(defn- ->cursor-offset
  "Validate a public cursor against `line-starts` and return its absolute UTF-16 offset, or nil."
  [^String source line-starts cursor]
  (when (map? cursor)
    (let [{:keys [line column]} cursor]
      (when (and (integer? line)
                 (integer? column)
                 (pos-int? line)
                 (pos-int? column)
                 (<= line (count line-starts)))
        (let [line-start (nth line-starts (dec line))
              line-end (if (< line (count line-starts))
                         (dec (nth line-starts line))
                         (.length source))
              line-text (subs source line-start line-end)]
          (when-let [offset (public-column->utf16-offset line-text column)]
            (+ line-start offset)))))))

(defn- reader-offset [reader line-starts]
  (when-let [row (edamame/get-line-number reader)]
    (when-let [column (edamame/get-column-number reader)]
      (when (<= 1 row (count line-starts))
        (+ (nth line-starts (dec row)) (dec column))))))

(defn- finish-context
  [located line-starts source cursor-offset ns-info production-macros]
  (if-let [form (:form located)]
    (context-for-form form line-starts cursor-offset source ns-info production-macros)
    (context-base ns-info nil nil)))

(defn- analyze
  "Answer the context for `cursor-offset` in `analysis-source`.

   `located` records where the cursor's own context comes from: `{:form …}` once the cursor's
   top-level form has been read and annotated, `{:absent true}` when the cursor provably precedes
   every remaining form, or nil while still searching. Namespace evidence is collected
   independently, so a cursor in a form that precedes the `ns` form still carries `:caller-ns`.
   Once both are known the stream stops without retaining the forms read to acquire the namespace,
   and a read failure after the cursor's context is established returns that context rather than
   failing the request.

   `source-line-starts` is the line index for the unmodified source, which the cursor validation
   already computed; it is reused unless recovery appended synthetic delimiters."
  [{:keys [analysis-source source cursor-offset production-macros readers source-line-starts]}]
  (let [line-starts (if (identical? analysis-source source)
                      source-line-starts
                      (line-starts analysis-source))
        normalized-opts (edamame/normalize-opts (reader-options readers))
        reader (edamame/reader analysis-source)]
    (loop [forms-read 0
           ns-info nil
           located nil]
      (let [position (reader-offset reader line-starts)
            next-start (when position (skip-trivia analysis-source position))]
        (cond
          (or (nil? next-start)
              (>= next-start (.length ^String analysis-source)))
          (finish-context located line-starts source cursor-offset ns-info production-macros)

          (and located ns-info)
          (finish-context located line-starts source cursor-offset ns-info production-macros)

          (and (nil? located) (pos? forms-read) (< cursor-offset next-start))
          (recur forms-read ns-info {:absent true})

          :else
          (let [form (try
                       (read-next! reader normalized-opts analysis-source next-start forms-read)
                       (catch clojure.lang.ExceptionInfo error
                         ;; A tag the pre-scan missed is recoverable by seeding it, so it is worth
                         ;; restarting even when the cursor's context is already known: the restart
                         ;; can still find the namespace, which an early return could not.
                         (if (and located
                                  (not= :unknown-tag (:code (ex-data error))))
                           ::located-context
                           (throw error))))]
            (if (or (= form ::located-context) (= form ::eof))
              (finish-context located line-starts source cursor-offset ns-info production-macros)
              (let [raw-range (if (instance? clojure.lang.IObj form)
                                (loc->range line-starts (meta form))
                                {:start next-start
                                 :end (or (skip-form analysis-source next-start)
                                          (.length ^String analysis-source))})
                    ns-info (or ns-info (->ns-info form line-starts source))
                    located (or located
                                (cond
                                  (and raw-range
                                       (<= (:start raw-range) cursor-offset)
                                       (< cursor-offset (:end raw-range)))
                                  {:form (annotate-node line-starts analysis-source
                                                        normalized-opts form raw-range)}

                                  (and raw-range (< cursor-offset (:start raw-range)))
                                  {:absent true}))]
                (recur (inc forms-read) ns-info located)))))))))

(defn- tag-reader [tag]
  (fn [value] (tagged-literal tag value)))

(defn ->navigation-context
  "Answer the navigation context for `source` at `cursor`.

   Input:

   ```clojure
   {:source \"…\"
    :cursor {:line 1 :column 1}
    :production-macros {\"defrule\" :rule \"defquery\" :query}}
   ```

   `:cursor` is 1-based lines and Unicode code-point columns. The production-macro table is request
   data; this namespace reads no editor global.

   A success returns a `NavigationContext` map with only the keys the source proves. Failures are
   `{:error :invalid-cursor}` or `{:error :unreadable-source}`; a cursor on no fact type is a
   success with no `:token`, which is what the editors use to show “not on a fact type”."
  [{:keys [source cursor production-macros]}]
  (if-not (string? source)
    {:error :unreadable-source}
    (let [source-line-starts (line-starts source)]
      (if-let [cursor-offset (->cursor-offset source source-line-starts cursor)]
        (let [scan (scan-source source)
              seeds (take max-seeded-tags (:tags scan))
              initial-readers (into {} (map (fn [tag] [tag (tag-reader tag)])) seeds)
              recovery-suffix (:recovery-suffix scan)]
          (record-diagnostics! {:seeded-tags (count initial-readers)
                                :tag-limit-reached? (:tag-limit-reached? scan)
                                :scan-recoverable? (:recoverable? scan)})
          (loop [readers initial-readers
                 restarts 0
                 recovered? false]
            (let [attempt
                  (try
                    (let [analysis-source (if recovered?
                                            (str source "\n" recovery-suffix)
                                            source)
                          result (analyze {:analysis-source analysis-source
                                           :source source
                                           :source-line-starts source-line-starts
                                           :cursor-offset cursor-offset
                                           :production-macros production-macros
                                           :readers readers})]
                      {:status :ok :result result})
                    (catch clojure.lang.ExceptionInfo error
                      (let [{:keys [code tag forms-read ns-form?]} (ex-data error)]
                        (case code
                          :unknown-tag
                          (if (< restarts max-reader-restarts)
                            {:status :restart :tag tag}
                            {:status :error
                             :result {:error :unreadable-source}
                             :diagnostics {:reader-restarts restarts
                                           :restart-limit-reached? true}})

                          :eof
                          (if (and (not recovered?)
                                   (pos? forms-read)
                                   (not ns-form?)
                                   (:recoverable? scan)
                                   (seq recovery-suffix))
                            {:status :recover}
                            {:status :error
                             :result {:error :unreadable-source}
                             :diagnostics {:reader-restarts restarts
                                           :recovered? recovered?}})

                          {:status :error
                           :result {:error :unreadable-source}}))))]
              (record-diagnostics! (:diagnostics attempt))
              (case (:status attempt)
                :ok (do
                      (record-diagnostics! {:reader-restarts restarts
                                            :recovered? recovered?})
                      (:result attempt))
                :restart (recur (assoc readers (:tag attempt) (tag-reader (:tag attempt)))
                                (inc restarts)
                                recovered?)
                :recover (recur readers restarts true)
                (:result attempt)))))
        {:error :invalid-cursor}))))
