(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.server.source-parse
  "Concrete-syntax-tree parsing and position helpers for the editor source operations.

   Navigation asks which source node is at a position, what its neighbors are, and where a form
   starts. `rewrite-clj`'s concrete syntax tree answers that directly: every token, discard,
   comment, and dispatch form is kept in source order with position metadata, and nothing is
   evaluated or read through a value reader.

   Public coordinates are 1-based lines and Unicode code-point columns; the tree counts UTF-16 code
   units, so conversion happens once at the cursor boundary and once when a found position is
   returned. A whole-buffer parse is the fast path; `parse-with-spans` documents the single
   broken-buffer fallback. Positions come from node metadata, never from
   `rewrite-clj.node/string`, which normalizes CRLF."
  (:require [clojure.string :as str]
            [rewrite-clj.node :as n]
            [rewrite-clj.parser :as parser]))

;; ---------------------------------------------------------------------------
;; Coordinates
;; ---------------------------------------------------------------------------

(defn ->line-starts
  "The zero-based UTF-16 offset at which each line of `source` starts.

   Substring search rather than a character loop: under babashka the interpreted per-character
   variant dominated the whole operation's time on large buffers."
  [^String source]
  (loop [starts (transient [0])
         index 0]
    (let [newline (.indexOf source "\n" index)]
      (if (neg? newline)
        (persistent! starts)
        (recur (conj! starts (inc newline)) (inc newline))))))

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
    (if (and node (= :meta (n/tag node)))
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
  (or (= :multi-line (n/tag node))
      (and (= :token (n/tag node))
           (str/starts-with? (n/string node) "\""))))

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

(defn ->node-public-position
  "The 1-based `{:line :column}` opening position of `node` in `source` (code-point column),
   or nil when `node` has no position metadata.

   `line-starts` must describe the original `source` (not a masked copy), so astral characters
   earlier on the same line still count as one code point each."
  [^String source line-starts node]
  (let [{:keys [row col]} (meta node)
        line-count (count line-starts)]
    (when (and (pos-int? row)
               (pos-int? col)
               (<= row line-count))
      (let [line-start (nth line-starts (dec row))
            line-end (if (< row line-count)
                       (dec (nth line-starts row))
                       (.length source))
            line-text (subs source line-start line-end)]
        (when-let [public-col (utf16-offset->public-column line-text (dec col))]
          {:line row
           :column public-col})))))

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

(defn get-ns-node-name
  "The declared namespace name string of `ns-node`, or nil."
  [ns-node]
  (when ns-node
    (let [name-node (unwrap-meta (second (significant-children ns-node)))]
      (when (and name-node (n/symbol-node? name-node))
        (n/string name-node)))))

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

(def ^:private atom-terminators
  #{\( \) \[ \] \{ \} \" \' \; \@ \^ \` \~ \\ \#})

(defn- whitespace-or-comma? [character]
  (or (= character \,) (Character/isWhitespace (int character))))

(defn- skip-trivia-until
  "Index of the first non-trivia character at or after `index`, bounded by `end`."
  [^String source index end]
  (loop [index (long index)]
    (if (>= index end)
      index
      (let [character (.charAt source index)]
        (cond
          (whitespace-or-comma? character) (recur (inc index))
          (= character \;)
          (let [newline (.indexOf source "\n" (inc index))]
            (if (or (neg? newline) (>= newline end)) end (inc newline)))
          :else index)))))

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

(defn- get-balanced-end
  "Index after the collection opening at `index`, bounded by `end`, or nil when it is unbalanced."
  [^String source index end]
  (let [opening (.charAt source index)]
    (loop [index (inc (long index))
           stack [(closer-for opening)]]
      (cond
        (empty? stack) index
        (>= index end) nil
        :else
        (let [character (.charAt source index)]
          (cond
            (= character \") (if-let [string-end (get-string-end source index)]
                               (recur (long string-end) stack)
                               nil)
            (= character \;) (let [newline (.indexOf source "\n" index)]
                               (recur (if (or (neg? newline) (>= newline end))
                                        (long end)
                                        (inc newline))
                                      stack))
            (= character \\) (recur (long (get-char-literal-end source index)) stack)
            (contains? closer-for character) (recur (inc index) (conj stack (closer-for character)))
            (contains? closer-chars character) (when (= character (char (peek stack)))
                                                 (recur (inc index) (pop stack)))
            :else (recur (inc index) stack)))))))

(defn- get-atom-end
  "Index after the atom starting at `index`, bounded by `end`."
  [^String source index end]
  (loop [index index]
    (if (or (>= index end)
            (whitespace-or-comma? (.charAt source index))
            (contains? atom-terminators (.charAt source index)))
      index
      (recur (inc index)))))

(declare get-form-end)

(defn- get-form-prefix-end
  "Index after the reader prefix at `index`, or nil when that character starts a value form.

   Only the prefix is consumed — plus a metadata payload for `^` — never the form it applies to, so
   a caller can tell a prefix that is still waiting for its form from a complete form."
  [^String source index end]
  (let [character (.charAt source index)]
    (cond
      (contains? #{\' \` \@} character) (inc index)
      (= character \~) (if (and (< (inc index) end) (= \@ (.charAt source (inc index))))
                         (+ index 2)
                         (inc index))
      (= character \^) (get-form-end source (inc index) end)
      (= character \#) (when (< (inc index) end)
                         (let [dispatch (.charAt source (inc index))]
                           (cond
                             (= dispatch \_) (+ index 2)
                             (= dispatch \') (+ index 2)
                             (= dispatch \=) (+ index 2)
                             (= dispatch \?) (if (and (< (+ index 2) end)
                                                      (= \@ (.charAt source (+ index 2))))
                                               (+ index 3)
                                               (+ index 2))
                             (= dispatch \^) (get-form-end source (+ index 2) end)
                             (contains? #{\{ \( \" \! \: \# \<} dispatch) nil
                             (whitespace-or-comma? dispatch) nil
                             :else (get-atom-end source (inc index) end))))
      :else nil)))

(defn- get-form-end
  "Index after the single form starting at `index`, bounded by `end`, or nil."
  [^String source index end]
  (let [index (skip-trivia-until source index end)]
    (when (< index end)
      (let [character (.charAt source index)]
        (cond
          (= character \") (let [string-end (get-string-end source index)]
                             (when (and string-end (<= string-end end)) string-end))
          (= character \\) (let [literal-end (get-char-literal-end source index)]
                             (when (<= literal-end end) literal-end))
          (contains? closer-for character) (get-balanced-end source index end)
          (contains? #{\^ \# \' \` \~ \@} character)
          (when-let [prefix-end (get-form-prefix-end source index end)]
            (get-form-end source prefix-end end))
          :else (get-atom-end source index end))))))

(defn- prefix-only-form?
  "Whether `[start end)` holds only reader prefixes — and their metadata — with no value form.

   A span that whitespace split from its form must continue into the next span; otherwise the
   fallback would parse `#_ (defrule …)` as live code."
  [^String source start end]
  (loop [index (skip-trivia-until source start end)]
    (if (>= index end)
      true
      (if-let [prefix-end (get-form-prefix-end source index end)]
        (recur (skip-trivia-until source prefix-end end))
        false))))

(defn- get-first-form-head
  "The head symbol text of the form starting at `start`, or nil.

   Used only to reject an unclosed `ns` form in the fallback, never to decide readability: parsed
   nodes decide that."
  [^String source start end]
  (let [index (skip-trivia-until source start end)]
    (when (and (< index end) (= \( (.charAt source index)))
      (let [head-start (skip-trivia-until source (inc index) end)
            head-end (get-atom-end source head-start end)]
        (when (< head-start head-end)
          (subs source head-start head-end))))))

(defn split-top-level-spans
  "Tolerant top-level form spans of `source`, in order.

   One linear pass tracking only strings, `;` comments, character literals, and delimiter depth. A
   mismatched closer unwinds to its matching opener, so one broken form cannot swallow the forms
   after it. A final span open at end of file records the closers still missing, and one whose
   string literal runs to end of file is marked unterminated. A span holding only a reader prefix
   continues into the following form instead of ending at whitespace."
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
                (if (and (empty? stack)
                         (not (prefix-only-form? source string-start end)))
                  (recur (long end) nil stack (conj spans {:start string-start :end end}))
                  (recur (long end) string-start stack spans))
                (conj spans {:start string-start :end length :unterminated-string? true})))

            (= character \;)
            (let [newline (.indexOf source "\n" index)]
              (recur (if (neg? newline) length newline) start stack spans))

            (= character \\)
            (recur (long (get-char-literal-end source index)) (or start index) stack spans)

            (contains? closer-for character)
            (recur (inc index) (or start index) (conj stack (closer-for character)) spans)

            (contains? closer-chars character)
            ;; A mismatched closer unwinds through the openers it does not match, so a single
            ;; broken form ends here instead of consuming the rest of the file.
            (let [stack (loop [stack stack]
                          (cond
                            (empty? stack) stack
                            (= character (char (peek stack))) (pop stack)
                            :else (recur (pop stack))))]
              (cond
                (seq stack) (recur (inc index) start stack spans)
                ;; `^{…}` closes its own collection but is still waiting for the form it annotates.
                (prefix-only-form? source (or start index) (inc index))
                (recur (inc index) (or start index) [] spans)
                :else
                (recur (inc index) nil [] (conj spans {:start (or start index) :end (inc index)}))))

            (whitespace-or-comma? character)
            (cond
              (nil? start) (recur (inc index) nil stack spans)
              (seq stack) (recur (inc index) start stack spans)
              (prefix-only-form? source start index) (recur (inc index) start stack spans)
              :else (recur (inc index) nil stack (conj spans {:start start :end index})))

            :else
            (recur (inc index) (or start index) stack spans)))))))

(defn- blank-text
  "`text` with every character except `\\n` replaced by a space, preserving UTF-16 length.

   Native replacement per run rather than a per-character loop; replacing one code point at a time
   would shorten the text for astral characters and shift every following node."
  [^String text]
  (str/replace text #"[^\n]+"
               (fn [^String run] (.repeat " " (.length run)))))

(defn mask-kept-spans
  "`source` with every character outside `spans` replaced by a space, keeping newlines.

   A masked character still occupies its UTF-16 position, so every kept node keeps its row and
   column and node offsets need no adjustment."
  [^String source spans]
  (let [length (.length source)
        kept (->> spans
                  (map (fn [{:keys [start end]}]
                         {:start (max 0 (min start length))
                          :end (max 0 (min end length))}))
                  (sort-by :start))
        builder (StringBuilder.)]
    (loop [index 0
           spans kept]
      (cond
        (>= index length) (str builder)

        (empty? spans) (do (.append builder (blank-text (subs source index)))
                           (str builder))

        :else
        (let [{:keys [start end]} (first spans)]
          (cond
            (< index start) (do (.append builder (blank-text (subs source index start)))
                                (recur (long start) spans))
            (< index end) (do (.append builder (subs source index end))
                              (recur (long end) spans))
            :else (recur index (rest spans))))))))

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

(defn- get-unclosed-ns-span
  "The first span whose first form is headed by `ns` and that is not closed, or nil.

   Only the “an unclosed `ns` form is unreadable” rule uses this lexical check; which span really
   carries the namespace is decided from parsed nodes by `get-ns-span`."
  [^String source spans]
  (first (filter (fn [{:keys [start end] :as span}]
                   (and (or (:open span) (:unterminated-string? span))
                        (contains? #{"ns" "clojure.core/ns"}
                                   (get-first-form-head source start end))))
                 spans)))

(defn- get-ns-span
  "The first complete top-level span that parses to an `ns` form, or nil.

   Confirmed by parsing rather than by a text prefix, so `#?(:clj (ns …))` and a metadata-wrapped
   `ns` form are found. A span that does not parse cannot be the namespace and is skipped."
  [^String source spans]
  (some (fn [{:keys [start end] :as span}]
          (when-not (or (:open span) (:unterminated-string? span))
            (when (try
                    (some? (find-ns-node (parse-nodes (subs source start end))))
                    (catch Exception _ false))
              span)))
        spans))

(defn- parse-masked
  [^String source cursor-offset]
  (let [source-length (.length source)
        spans (split-top-level-spans source)
        target (containing-span spans cursor-offset source-length)]
    (cond
      (and target (:unterminated-string? target))
      {:error :unreadable-source}

      ;; An unclosed `ns` form cannot be recovered into a namespace; guessing one would qualify a
      ;; production with a namespace the buffer does not have.
      (some? (get-unclosed-ns-span source spans))
      {:error :unreadable-source}

      :else
      (let [kept (->> [(get-ns-span source spans) target] (remove nil?) distinct)
            masked (mask-kept-spans source kept)
            suffix (when-let [open (:open target)]
                     (str "\n" (apply str open)))
            analysis-text (str masked suffix)]
        (try
          {:path :masked
           :nodes (parse-nodes analysis-text)
           :line-starts (->line-starts analysis-text)}
          (catch Exception _
            {:error :unreadable-source}))))))

(defn parse-with-spans
  "Parse `source`, falling back to a masked copy when the whole buffer fails to parse.

   `cursor-offset` is the buffer's UTF-16 cursor offset and decides which broken top-level form to
   keep; `line-starts` describes `source` and is reused when the whole buffer parses. A success
   carries the parsed top-level nodes and the line index of the text that was actually parsed —
   masked, plus any synthetic closers — so offsets for original characters equal the original
   offsets and a recovered last form ends beyond the original text. Failure answers an `:error` of
   `:unreadable-source`."
  [{:keys [^String source cursor-offset line-starts]}]
  (try
    {:path :whole
     :nodes (parse-nodes source)
     :line-starts line-starts}
    (catch Exception _
      (parse-masked source cursor-offset))))

(defn find-ns-name
  "The namespace name declared by `source`'s top-level `ns` form, or nil.

   Parses only the top-level `ns` span (via `split-top-level-spans`), so an unrelated broken form
   later in the file does not prevent namespace identification and large files avoid a full parse."
  [^String source]
  (when (string? source)
    (let [spans (split-top-level-spans source)]
      (when-let [{:keys [start end]} (get-ns-span source spans)]
        (try
          (-> (subs source start end)
              parse-nodes
              find-ns-node
              get-ns-node-name)
          (catch Exception _ nil))))))

(defn find-in-source
  "Parse `source` and apply `finder` to its top-level nodes; on a whole-buffer parse failure,
   fall back to splitting top-level spans and applying `finder` to each span containing `needle`
   (masked in place so original positions survive).

   `finder` receives `{:nodes [...] :line-starts [...]}` and returns a truthy result or nil.
   Answers `{:found value}`, `{:error :unreadable-source}` when no match is found and a candidate
   span could not parse, or `{:error :not-found}`."
  [{:keys [^String source ^String needle line-starts]} finder]
  (let [whole (try
                {:nodes (parse-nodes source)
                 :line-starts line-starts}
                (catch Exception _ nil))]
    (if whole
      (if-let [found (finder whole)]
        {:found found}
        {:error :not-found})
      (let [spans (split-top-level-spans source)
            matching (filter (fn [{:keys [start end]}]
                               (str/includes? (subs source start end) needle))
                             spans)]
        (loop [remaining matching
               unreadable? false]
          (if-let [{:keys [open unterminated-string?] :as span} (first remaining)]
            (if unterminated-string?
              (recur (rest remaining) true)
              (let [masked (mask-kept-spans source [span])
                    suffix (when open (str "\n" (apply str open)))
                    analysis-text (str masked suffix)
                    parsed (try
                             {:nodes (parse-nodes analysis-text)
                              :line-starts (->line-starts analysis-text)}
                             (catch Exception _ nil))]
                (if-not parsed
                  (recur (rest remaining) true)
                  (if-let [found (finder parsed)]
                    {:found found}
                    (recur (rest remaining) unreadable?)))))
            (if unreadable?
              {:error :unreadable-source}
              {:error :not-found})))))))
