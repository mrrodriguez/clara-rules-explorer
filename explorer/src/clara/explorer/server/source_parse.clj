(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.server.source-parse
  "Concrete-syntax-tree parsing and position helpers for the editor source operations.

   Navigation asks which source node is at a position, what its neighbours are, and where a form
   starts. `rewrite-clj`'s concrete syntax tree answers that directly: every token, discard,
   comment, and dispatch form is kept in source order with `:row`/`:col`/`:end-row`/`:end-col`
   metadata (1-based, end-exclusive, UTF-16 columns). Nothing here evaluates a form, registers a
   tagged-literal reader, or selects reader features to produce a value.

   Coordinates on the public boundary are 1-based lines and Unicode code-point columns. The tree's
   native columns are UTF-16 code units, which is also what `subs` needs, so the conversion happens
   once at the cursor boundary and once when returning a found position.

   A whole-buffer parse is the fast path. When it throws — someone is mid-keystroke, or an unrelated
   form is broken — the buffer is split into top-level spans tolerantly, everything outside the kept
   spans is masked to spaces (newlines preserved, so every kept node keeps its row and column),
   missing closers are appended when a kept span is open at end of file, and the masked text is
   parsed once. Every returned slice comes from the original source, so synthetic closers never leak
   into a token or an `ns` form.

   Positions come from node metadata, never from `rewrite-clj.node/string`: that normalizes CRLF to
   LF, so it cannot reproduce the buffer."
  (:require [clojure.string :as str]
            [rewrite-clj.node :as n]
            [rewrite-clj.parser :as parser]))

;; ---------------------------------------------------------------------------
;; Coordinates
;; ---------------------------------------------------------------------------

(defn ->line-starts
  "The zero-based UTF-16 offset at which each line of `source` starts."
  [^String source]
  (let [length (.length source)]
    (loop [index 0
           starts [0]]
      (if (>= index length)
        starts
        (if (= \newline (.charAt source index))
          (recur (inc index) (conj starts (inc index)))
          (recur (inc index) starts))))))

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

   `offset` must be a valid string index; an offset inside a surrogate pair counts as the preceding
   code point, as Java's `codePointCount` does."
  [^String line-text offset]
  (when (and (integer? offset) (<= 0 offset (.length line-text)))
    (inc (.codePointCount line-text 0 offset))))

(defn ->cursor-offset
  "Validate a public `cursor` against `line-starts` and return its absolute UTF-16 offset, or nil.

   `:column` is a code-point column, so it is converted against the cursor's line text; the returned
   offset is what node spans and `subs` use."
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
                         (.length source))]
          (when-let [offset (public-column->utf16-offset (subs source line-start line-end) column)]
            (+ line-start offset)))))))

;; ---------------------------------------------------------------------------
;; Node helpers
;; ---------------------------------------------------------------------------

(defn significant-children
  "`node`'s children minus whitespace, commas, newlines, comments, and `#_` discards.

   A token has no children at all — `rewrite-clj.node/children` throws for non-inner nodes — so
   this answers an empty seq for it."
  [node]
  (if (n/inner? node)
    (remove (fn [child]
              (or (n/whitespace-or-comment? child)
                  (= :uneval (n/tag child))))
            (n/children node))
    ()))

(defn unwrap-meta
  "`node` with any `^` metadata wrappers removed.

   A `:meta` node's value is its last child, and metadata nests (`^:a ^{:b 1} x` is a `:meta` node
   whose value is another `:meta` node), so this repeats until the value is not metadata."
  [node]
  (loop [node node]
    (if (= :meta (n/tag node))
      (if-let [value (last (significant-children node))]
        (recur value)
        node)
      node)))

(defn list-node? [node] (= :list (n/tag node)))
(defn vector-node? [node] (= :vector (n/tag node)))
(defn map-node? [node] (= :map (n/tag node)))

(defn string-node?
  "Whether `node` is a string literal: `:multi-line` for one containing a newline, otherwise a
   `:token` starting with a double quote. Regex literals are `:regex` and stay out."
  [node]
  (case (n/tag node)
    :multi-line true
    (= :token (n/tag node)) (str/starts-with? (n/string node) "\"")
    false))

(defn symbol-named?
  "Whether `node` is a symbol whose source text is exactly `text`."
  [node text]
  (and (n/symbol-node? node) (= text (n/string node))))

(defn keyword-named?
  "Whether `node` is a keyword whose source text is exactly `text` (for example `\":from\"`)."
  [node text]
  (and (n/keyword-node? node) (= text (n/string node))))

(def ^:private dispatch-markers #{"?" "?@"})

(defn conditional-node?
  "Whether `node` is a `#?(…)` or `#?@(…)` reader conditional.

   A tagged literal is also a `:reader-macro` node, distinguished by its first child: a tag symbol
   rather than the `?`/`?@` marker."
  [node]
  (and (= :reader-macro (n/tag node))
       (contains? dispatch-markers (some-> (first (significant-children node)) n/string))))

(defn splicing-conditional-node?
  "Whether `node` is a splicing `#?@(…)` reader conditional."
  [node]
  (and (conditional-node? node)
       (= "?@" (n/string (first (significant-children node))))))

(defn conditional-pairs
  "The `{:feature :form}` pairs of a reader conditional, in source order.

   A `#_` discard inside the dispatch list is elided first, so `#?(:clj #_Ignored ::a)` pairs
   `:clj` with `::a`, exactly as the reader does. An unpaired trailing feature is dropped."
  [node]
  (when (conditional-node? node)
    (when-let [dispatch (second (significant-children node))]
      (mapv (fn [[feature form]] {:feature feature :form form})
            (partition 2 (significant-children dispatch))))))

(defn select-conditional-branch
  "The form node a non-splicing reader conditional selects here: the first pair whose feature is
   `:clj` or `:default`, recursing when that form is itself a conditional.

   `:clj` is the only feature either editor can select, so the choice is request-independent and
   needs no build-target input. Returns nil when nothing matches or when the conditional splices."
  [node]
  (when (and (conditional-node? node) (not (splicing-conditional-node? node)))
    (loop [node node]
      (if-let [form (some (fn [{:keys [feature form]}]
                            (when (or (keyword-named? feature ":clj")
                                      (keyword-named? feature ":default"))
                              form))
                          (conditional-pairs node))]
        (if (conditional-node? form) (recur form) form)
        nil))))

(defn navigation-children
  "The children navigation may descend into, with reader syntax removed.

   A tagged literal contributes only its value, never its tag symbol; a reader conditional
   contributes only its branch forms, never the `?`/`?@` marker or the feature keywords; `#_`
   discards contribute nothing. Everything else is an ordinary significant child, so a production or
   token inside any wrapper is still reachable."
  [node]
  (if (= :reader-macro (n/tag node))
    (let [[marker & values] (significant-children node)]
      (if (contains? dispatch-markers (n/string marker))
        (keep :form (conditional-pairs node))
        values))
    (significant-children node)))

(defn ->node-span
  "The absolute UTF-16 `{:start :end}` offsets of `node`, or nil when it has no position.

   `end` is exclusive and is *not* clamped to the source: recovery appends synthetic closers, so a
   node that spans to end of file ends beyond the original text, and containment must see that.
   Callers that slice use `get-node-text`, which clamps. The synthetic `?` token of a reader
   conditional carries no position and is never selectable."
  [line-starts node]
  (let [{:keys [row col end-row end-col]} (meta node)
        line-count (count line-starts)]
    (when (and (pos-int? row)
               (pos-int? col)
               (pos-int? end-row)
               (pos-int? end-col)
               (<= row line-count)
               (<= end-row line-count))
      (let [start (+ (nth line-starts (dec row)) (dec col))
            end (+ (nth line-starts (dec end-row)) (dec end-col))]
        (when (<= 0 start end)
          {:start start :end end})))))

(defn slice-source
  "`source` from `start` to `end`, clamped to it; nil when `start` is past the end.

   This is the only place text leaves this namespace, so synthetic recovery delimiters — which are
   appended after the original text — can never appear in a result."
  [^String source start end]
  (let [length (.length source)]
    (when (and (integer? start) (integer? end) (<= 0 start end) (< start length))
      (subs source start (min end length)))))

(defn get-node-text
  "The original-source text of `node`, or nil when its span lies outside it.

   `line-starts` must describe the text that was parsed (masked, plus any synthetic closers). Its
   offsets match the original source for every original character, because masking preserves
   positions and the closers only extend the text."
  [^String source line-starts node]
  (when-let [{:keys [start end]} (->node-span line-starts node)]
    (slice-source source start end)))

(defn find-node-at
  "The first of `nodes` whose span contains `offset`, or nil.

   A node ending exactly at `offset` does not contain it, so a cursor immediately after a form is
   not placed inside it."
  [line-starts nodes offset]
  (first (filter (fn [node]
                   (when-let [{:keys [start end]} (->node-span line-starts node)]
                     (and (<= start offset) (< offset end))))
                 nodes)))

(defn- get-symbol-text [node]
  (when (n/symbol-node? node) (n/string node)))

(defn find-ns-node
  "The first top-level `nodes` entry that is an `ns` form, or nil.

   A reader conditional is resolved to its selected branch first, so `#?(:clj (ns my.ns))` counts
   and `(comment (ns fake.ns))`, a discarded form, and a string never do."
  [nodes]
  (some (fn [node]
          (let [node (loop [node node]
                       (if-let [branch (select-conditional-branch node)]
                         (recur branch)
                         node))]
            (when (and (list-node? node)
                       (let [head (get-symbol-text (first (significant-children node)))]
                         (contains? #{"ns" "clojure.core/ns"} head)))
              node)))
        nodes))

;; ---------------------------------------------------------------------------
;; Tolerant top-level split
;; ---------------------------------------------------------------------------

(def ^:private closer-for {\( \) \[ \] \{ \}})
(def ^:private closer-chars #{\) \] \}})

(defn- whitespace-or-comma? [character]
  (or (= character \,) (Character/isWhitespace (int character))))

(defn- skip-trivia
  "Index of the first non-trivia character at or after `index`: whitespace, commas, and `;`
   comments ending at a newline."
  [^String source index]
  (let [length (.length source)]
    (loop [index index]
      (if (>= index length)
        index
        (let [character (.charAt source index)]
          (cond
            (whitespace-or-comma? character) (recur (inc index))
            (= character \;)
            (let [newline (.indexOf source "\n" (inc index))]
              (if (neg? newline) length (inc newline)))
            :else index))))))

(defn- get-first-form-head
  "The head symbol text of the form starting at `start`, or nil.

   Used only to decide which broken span is worth keeping in the fallback, never to decide
   readability: the parsed nodes decide that afterwards."
  [^String source start end]
  (let [index (skip-trivia source start)]
    (when (and (< index end) (= \( (.charAt source index)))
      (let [head-start (skip-trivia source (inc index))]
        (when (< head-start end)
          (let [head-end (loop [index head-start]
                           (if (or (>= index end)
                                   (whitespace-or-comma? (.charAt source index))
                                   (contains? #{\( \) \[ \] \{ \} \" \' \; \@ \^ \` \~ \\ \#}
                                              (.charAt source index)))
                             index
                             (recur (inc index))))]
            (when (< head-start head-end)
              (subs source head-start head-end))))))))

(defn- get-string-end
  "Index just past the string literal opening at `index`, or nil when it runs to end of file."
  [^String source index]
  (let [length (.length source)]
    (loop [index (inc index)]
      (cond
        (>= index length) nil
        (= \\ (.charAt source index)) (recur (+ index 2))
        (= \" (.charAt source index)) (inc index)
        :else (recur (inc index))))))

(defn- get-char-literal-end
  "Index after the character literal starting at `index` (its backslash).

   A literal is a backslash plus one character, or plus an alphanumeric run for named, octal, and
   Unicode literals such as `\\newline`, `\\o101`, and `\\u00e9`. Consuming the run keeps the
   literal a single token, so its tail cannot shift a following sibling."
  [^String source index]
  (let [length (.length source)
        first-character (inc index)]
    (if (>= first-character length)
      length
      (if (Character/isLetterOrDigit (int (.charAt source first-character)))
        (loop [index (inc first-character)]
          (if (and (< index length)
                   (Character/isLetterOrDigit (int (.charAt source index))))
            (recur (inc index))
            index))
        (inc first-character)))))

(defn split-top-level-spans
  "Tolerant top-level form spans of `source`, in order.

   One linear pass tracking only strings, `;` comments, character literals, and delimiter depth. A
   mismatched closer unwinds to its matching opener, so one broken form cannot swallow the forms
   after it. Each span is `{:start :end}`, plus:

   - `:open` — the closers still missing at end of file, innermost first (only a final span can
     have this);
   - `:unterminated-string?` — a final span whose string literal runs to end of file."
  [^String source]
  (let [length (.length source)]
    (loop [index 0
           start nil
           stack []
           spans []]
      (if (>= index length)
        (if (some? start)
          (conj spans {:start start :end length :open (seq (rseq stack))})
          spans)
        (let [character (.charAt source index)]
          (cond
            (= character \")
            (let [string-start (or start index)
                  end (get-string-end source index)]
              (if end
                (if (empty? stack)
                  (recur end nil stack (conj spans {:start string-start :end end}))
                  (recur end string-start stack spans))
                (conj spans {:start string-start :end length :unterminated-string? true})))

            (= character \;)
            (let [newline (.indexOf source "\n" index)]
              (recur (if (neg? newline) length newline) start stack spans))

            (= character \\)
            (recur (get-char-literal-end source index) (or start index) stack spans)

            (contains? closer-for character)
            (recur (inc index) (or start index) (conj stack (closer-for character)) spans)

            (contains? closer-chars character)
            ;; A mismatched closer unwinds through the openers it does not match, so a single
            ;; broken form ends here instead of consuming the rest of the file.
            (let [stack (loop [stack stack]
                          (cond
                            (empty? stack) stack
                            (= character (peek stack)) (pop stack)
                            :else (recur (pop stack))))]
              (if (empty? stack)
                (recur (inc index) nil [] (conj spans {:start (or start index) :end (inc index)}))
                (recur (inc index) start stack spans)))

            (whitespace-or-comma? character)
            (if (and (some? start) (empty? stack))
              (recur (inc index) nil stack (conj spans {:start start :end index}))
              (recur (inc index) start stack spans))

            :else
            (recur (inc index) (or start index) stack spans)))))))

(defn- blank-range!
  "Overwrite `[start end)` of `builder` with spaces, keeping newlines so rows do not move."
  [^StringBuilder builder start end]
  (loop [index start]
    (when (< index end)
      (when-not (= \newline (.charAt builder index))
        (.setCharAt builder index \space))
      (recur (inc index)))))

(defn mask-kept-spans
  "`source` with every character outside `spans` replaced by a space, keeping newlines.

   A masked character still occupies its UTF-16 position, so every kept node keeps its row and
   column and node offsets need no adjustment. `\\r` outside a kept span is masked too: it is not a
   line break to the parser, and leaving it would not help."
  [^String source spans]
  (let [length (.length source)
        builder (StringBuilder. source)
        kept (sort-by :start spans)]
    (loop [index 0
           spans kept]
      (cond
        (>= index length) nil

        (empty? spans)
        (blank-range! builder index length)

        :else
        (let [{:keys [start end]} (first spans)
              start (max 0 (min start length))
              end (max start (min end length))]
          (cond
            (< index start) (do (blank-range! builder index start)
                                (recur start spans))
            (< index end) (recur end spans)
            :else (recur index (rest spans))))))
    (str builder)))

;; ---------------------------------------------------------------------------
;; Parse, with one fallback
;; ---------------------------------------------------------------------------

(defn- parse-nodes
  "The significant top-level nodes of `text`."
  [^String text]
  (vec (significant-children (parser/parse-string-all text))))

(defn- containing-span
  "The top-level span containing `offset`, or nil.

   A cursor exactly at end of file belongs to the final span, so an incomplete last form still
   becomes the cursor's span. Everywhere else a span's end is exclusive."
  [spans offset source-length]
  (or (first (filter (fn [{:keys [start end]}]
                       (and (<= start offset) (< offset end)))
                     spans))
      (first (filter (fn [{:keys [end]}]
                       (and (= offset end) (= offset source-length)))
                     spans))))

(defn- get-ns-candidate-span
  "The first span whose first form is headed by `ns`, or nil.

   This only decides which broken text to keep in the fallback; `find-ns-node` still decides from
   parsed nodes whether an `ns` form is really there."
  [^String source spans]
  (first (filter (fn [{:keys [start end]}]
                   (contains? #{"ns" "clojure.core/ns"}
                              (get-first-form-head source start end)))
                 spans)))

(defn- parse-masked
  [^String source cursor-offset]
  (let [source-length (.length source)
        spans (split-top-level-spans source)
        target (containing-span spans cursor-offset source-length)
        ns-candidate (get-ns-candidate-span source spans)]
    (cond
      (and target (:unterminated-string? target))
      {:error :unreadable-source}

      (and ns-candidate
           (or (:unterminated-string? ns-candidate) (:open ns-candidate)))
      ;; An unclosed or unterminated `ns` form cannot be recovered into a namespace; guessing one
      ;; would qualify a production with a namespace the buffer does not have.
      {:error :unreadable-source}

      :else
      (let [kept (->> [ns-candidate target] (remove nil?) distinct)
            masked (mask-kept-spans source kept)
            suffix (when-let [open (:open target)]
                     (str "\n" (apply str open)))
            analysis-text (str masked suffix)]
        (try
          {:path :masked
           :nodes (parse-nodes analysis-text)
           :line-starts (->line-starts analysis-text)}
          (catch Throwable _
            {:error :unreadable-source}))))))

(defn parse-with-spans
  "Parse `source`, falling back to a masked copy when the whole buffer does not parse.

   Input: `{:source text :cursor-offset utf16 :line-starts vector}`. The `:line-starts` value
   describes `source` and is reused when the whole buffer parses.

   Returns `{:path :whole|:masked :nodes [top-level node …] :line-starts vector}`, or
   `{:error :unreadable-source}`. `:line-starts` describes the text that was parsed — masked, plus
   any synthetic closers — so offsets for original characters equal the original offsets and a
   recovered last form's end lies beyond the original text."
  [{:keys [^String source cursor-offset line-starts]}]
  (try
    {:path :whole
     :nodes (parse-nodes source)
     :line-starts line-starts}
    (catch Throwable _
      (parse-masked source cursor-offset))))
