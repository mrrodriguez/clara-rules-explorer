(ns clara.explorer.source-context.corpus
  "The shared source/cursor/expected-context corpus and its large-source fixtures.

   The corpus is check-in data, not code: `test-resources/clara/explorer/source_context/corpus.edn`
   is the single behavioral oracle for `clara.explorer.server.source-context` on the JVM and under
   babashka. This namespace only loads it, turns the human-readable cursor marker into the contract's
   1-based line and character column, and generates the deterministic large sources the transport
   and reader benchmarks use. It must stay runtime-neutral so a bb script can require it too."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def corpus-resource
  "Classpath location of the shared corpus."
  "clara/explorer/source_context/corpus.edn")

(def cursor-marker
  "The single character a corpus `:source` uses to say where the cursor is. It is removed before
   the source is handed to an implementation."
  \u2038)

(def ^:private expected-keys
  #{:production :kind :side :caller-ns :ns-form :token})

(def ^:private expected-kinds
  #{:rule :query})

(def ^:private expected-sides
  #{:lhs :rhs})

(def ^:private expected-errors
  #{:invalid-cursor :unreadable-source})

;; ---------------------------------------------------------------------------
;; Corpus loading and cursor resolution
;; ---------------------------------------------------------------------------

(defn read-corpus
  "The corpus map, read from `resource` or from the bundled corpus."
  ([] (read-corpus (io/resource corpus-resource)))
  ([resource]
   (edn/read-string (slurp resource))))

(def default-production-macros
  "The production-macro table used by a case that does not override it, read from the corpus."
  (:default-production-macros (read-corpus)))
(defn- find-marker-indexes
  "Every UTF-16 index at which `text` contains the cursor marker."
  [text]
  (keep-indexed (fn [index character]
                  (when (= character cursor-marker)
                    index))
                text))

(defn- count-code-points
  "The number of Unicode code points in `text`.

   Java strings count UTF-16 code units; a surrogate pair is one user-perceived character but two
   units. The public contract's column means code points, so the harness uses Java's own
   code-point accounting rather than a regex or handwritten surrogate detection."
  [^String text]
  (.codePointCount text 0 (.length text)))

(defn- ->line-column
  "The 1-based line and code-point column of UTF-16 `index` in `text`."
  [text index]
  (let [lines (str/split (subs text 0 index) #"\n" -1)]
    {:line (count lines)
     :column (inc (count-code-points (peek lines)))}))

(defn- ->source-and-cursor
  "Remove the cursor marker from `source` and return the resulting source with its coordinates.

   Exactly one representation is required: one marker or an explicit `:cursor` map. An explicit
   cursor exists so a case can pin numeric coordinates directly, but the marker is the normal form."
  [{:keys [id source cursor]}]
  (let [indexes (vec (find-marker-indexes source))]
    (cond
      (and (= 1 (count indexes)) (some? cursor))
      (throw (ex-info "corpus case has both a cursor marker and :cursor" {:id id}))

      (= 1 (count indexes))
      (let [index (first indexes)]
        {:source (str (subs source 0 index) (subs source (inc index)))
         :cursor (->line-column source index)})

      (seq indexes)
      (throw (ex-info "corpus case has more than one cursor marker" {:id id :count (count indexes)}))

      (nil? cursor)
      (throw (ex-info "corpus case has no cursor" {:id id}))

      :else
      {:source source
       :cursor cursor})))

(defn ->resolved-case
  "One corpus case with the marker removed, coordinates resolved, and macros defaulted.

   Result keys: `:id`, `:source`, `:cursor`, `:production-macros`, `:expected`, `:expect-error`,
   and `:note` (when the case supplies them)."
  [{:keys [id expected expect-error note production-macros] :as case}]
  (let [{:keys [source cursor]} (->source-and-cursor case)]
    (cond-> {:id id
             :source source
             :cursor cursor
             :production-macros (or production-macros default-production-macros)
             :expected (or expected {})}
      expect-error (assoc :expect-error expect-error)
      note (assoc :note note))))

(defn corpus-cases
  "Every corpus case, cursor-resolved and macro-defaulted, in file order."
  []
  (mapv ->resolved-case (:cases (read-corpus))))

;; ---------------------------------------------------------------------------
;; Structural validation
;; ---------------------------------------------------------------------------

(defn- get-expected-shape-errors
  "Problems with `case`'s success/error expectations."
  [{:keys [id expected expect-error]}]
  (let [unknown (remove expected-keys (keys expected))]
    (cond-> []
      (seq unknown)
      (conj {:case id :problem :unknown-expected-keys :keys (vec unknown)})

      (and (:kind expected) (not (expected-kinds (:kind expected))))
      (conj {:case id :problem :bad-kind :value (:kind expected)})

      (and (:side expected) (not (expected-sides (:side expected))))
      (conj {:case id :problem :bad-side :value (:side expected)})

      (and expect-error (not (expected-errors expect-error)))
      (conj {:case id :problem :unknown-expect-error :value expect-error})

      (and expect-error (seq expected))
      (conj {:case id :problem :success-and-error-expectations :expected expected :error expect-error}))))

(defn- get-source-shape-errors
  "Problems with `case`'s cursor, source substrings, or production/caller-ns agreement.

   A case that expects `:invalid-cursor` deliberately carries an out-of-range cursor, so the bounds
   checks are skipped for it; the operation, not the corpus loader, is what must reject it."
  [{:keys [id source cursor expected expect-error]}]
  (let [lines (str/split source #"\n" -1)
        line-count (count lines)
        line (:line cursor)
        column (:column cursor)
        valid-cursor-shape? (and (map? cursor) (integer? line) (integer? column))
        line-text (if (and (pos-int? line) (<= line line-count))
                    (nth lines (dec line))
                    "")
        line-length (count-code-points line-text)
        invalid-cursor? (= :invalid-cursor expect-error)]
    (cond-> []
      (not valid-cursor-shape?)
      (conj {:case id :problem :invalid-cursor-shape :cursor cursor})

      (and (not invalid-cursor?)
           (or (not (pos-int? line))
               (> line line-count)))
      (conj {:case id :problem :cursor-line-out-of-bounds :cursor cursor :line-count line-count})

      (and (not invalid-cursor?)
           (or (not (pos-int? column))
               (> column (inc line-length))))
      (conj {:case id :problem :cursor-column-out-of-bounds :cursor cursor :line-length line-length})

      (and (string? (:ns-form expected))
           (not (str/includes? source (:ns-form expected))))
      (conj {:case id :problem :ns-form-not-a-substring})

      (and (:production expected) (:caller-ns expected)
           (not (str/starts-with? (:production expected)
                                  (str (:caller-ns expected) "/"))))
      (conj {:case id :problem :production-not-qualified-by-caller-ns})

      (and (:token expected) (not (str/includes? source (:token expected))))
      (conj {:case id :problem :token-not-a-substring :token (:token expected)}))))

(defn get-case-errors
  "Every structural problem with one resolved corpus case, as data. Empty means valid."
  [case]
  (into (get-expected-shape-errors case)
        (get-source-shape-errors case)))

(defn get-corpus-errors
  "Every structural problem in the corpus, as data. Empty means valid."
  []
  (let [cases (corpus-cases)
        duplicate-ids (->> cases
                           (map :id)
                           frequencies
                           (keep (fn [[id n]] (when (> n 1) id)))
                           vec)]
    (into (when (seq duplicate-ids)
            [{:problem :duplicate-ids :ids duplicate-ids}])
          (mapcat get-case-errors cases))))

;; ---------------------------------------------------------------------------
;; Large deterministic sources
;; ---------------------------------------------------------------------------

(defn get-source-bytes
  "The UTF-8 byte length of `text`."
  [^String text]
  (alength (.getBytes text java.nio.charset.StandardCharsets/UTF_8)))

(defn get-request-bytes
  "The UTF-8 byte length of a compact request envelope carrying `case`'s source."
  [case]
  (get-source-bytes (pr-str {:source (:source case)
                             :cursor (:cursor case)
                             :production-macros (:production-macros case)})))

(def ^:private big-ns-name "big.ns")

(def ^:private big-ns-form
  (str "(ns " big-ns-name "\n"
       "  (:require [clara.rules :refer [defrule insert!]]))"))

(defn- ->rule-block
  "One realistic production block, 10 lines. `target?` puts the corpus cursor on the accumulator's
   `:from` keyword, which is the fact type the editor should resolve."
  [n target?]
  (format (str "(defrule rule-%d\n"
               "  \"Matches every applicant in ::item-%d, keeps the details needed by the\n"
               "   downstream underwriting steps, and computes a value for the loan file.\"\n"
               "  {:clara-rules/insert-types [::outcome-%d ::audit-%d]}\n"
               "  [?acc <- (acc/all) :from [::item-%d%s [this] (= ?x (:x this)) (= ?id (:id this))]]\n"
               "  [:not [Excluded-%d (= ?reason :out-of-scope)]]\n"
               "  [?applicant <- Applicant (= ?id (:id ?applicant)) (= ?status (:status ?applicant))]\n"
               "  =>\n"
               "  (insert! (->Outcome-%d {:id ?id :value ?x :status ?status :source ::item-%d})))\n"
               "\n")
          n n n n n (if target? cursor-marker "") n n n))

(defn- ->block-count
  "The number of 10-line blocks needed to reach `target-lines` lines."
  [target-lines]
  (max 1 (quot (+ (- target-lines 3) 9) 10)))

(defn- ->big-source
  "A deterministic namespace with `block-count` production blocks. `target-index` selects the block
   that carries the cursor."
  [{:keys [block-count target-index multibyte?]}]
  (str big-ns-form
       "\n"
       (when multibyte?
         ";; café 日本語 λ — a multibyte comment line, so bytes exceed characters.\n")
       (apply str (map-indexed (fn [index _]
                                 (->rule-block index (= index target-index)))
                               (range block-count)))))

(defn- ->big-case
  [{:keys [id target-lines target-index multibyte?]}]
  (let [block-count (->block-count target-lines)
        target-index (or target-index (dec block-count))
        source (->big-source {:block-count block-count
                              :target-index target-index
                              :multibyte? multibyte?})]
    (->resolved-case
     {:id id
      :source source
      :expected {:production (format "%s/rule-%d" big-ns-name target-index)
                 :kind :rule
                 :side :lhs
                 :caller-ns big-ns-name
                 :ns-form big-ns-form
                 :token (format "::item-%d" target-index)}})))

(defn- ->wide-line-case
  "A ~300 KB single-line `comment` form before a production."
  []
  (let [payload (apply str (repeat 300000 "x"))
        source (str big-ns-form
                    "\n\n(comment \"" payload "\")\n\n"
                    (->rule-block 0 true))]
    (->resolved-case
     {:id "large/wide-line"
      :source source
      :expected {:production "big.ns/rule-0"
                 :kind :rule
                 :side :lhs
                 :caller-ns big-ns-name
                 :ns-form big-ns-form
                 :token "::item-0"}})))

(defn- ->argv-stress-case
  "A source comfortably over typical OS argv limits (about 2 MB)."
  []
  (let [payload (apply str (repeat 2000000 "y"))
        source (str big-ns-form
                    "\n\n(comment \"" payload "\")\n\n"
                    (->rule-block 0 true))]
    (->resolved-case
     {:id "large/argv-stress"
      :source source
      :expected {:production "big.ns/rule-0"
                 :kind :rule
                 :side :lhs
                 :caller-ns big-ns-name
                 :ns-form big-ns-form
                 :token "::item-0"}})))

(defn ->large-fixtures
  "Deterministic large-source cases keyed by name, in a fixed order.

   The map is rebuilt on every call so a test can assert determinism; generation is pure string
   building and costs a few milliseconds."
  []
  (array-map
   :realistic-5k (->big-case {:id "large/realistic-5k" :target-lines 5000})
   :realistic-10k-early (->big-case {:id "large/realistic-10k-early"
                                     :target-lines 10000
                                     :target-index 0})
   :realistic-10k (->big-case {:id "large/realistic-10k" :target-lines 10000})
   :realistic-10k-mid (->big-case {:id "large/realistic-10k-mid"
                                   :target-lines 10000
                                   :target-index 625})
   :multibyte-10k (->big-case {:id "large/multibyte-10k"
                               :target-lines 10000
                               :multibyte? true})
   :wide-line (->wide-line-case)
   :argv-stress (->argv-stress-case)))

(defn ->fixture-report
  "A compact map of measurements for one large fixture."
  [{:keys [id source cursor]}]
  {:id id
   :lines (count (str/split source #"\n" -1))
   :cursor cursor
   :source-bytes (get-source-bytes source)
   :request-bytes (get-request-bytes {:source source :cursor cursor})})
