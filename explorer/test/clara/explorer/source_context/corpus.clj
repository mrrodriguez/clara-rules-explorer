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

(def ^:private expected-position-errors
  #{:not-found :unreadable-source})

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
  "Every UTF-16 index at which `text` contains the cursor marker, as a vector."
  [text]
  (into []
        (keep-indexed (fn [index character]
                        (when (= character cursor-marker)
                          index)))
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
  (let [indexes (find-marker-indexes source)]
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

(defn get-corpus-cases
  "Every corpus case, cursor-resolved and macro-defaulted, in file order."
  []
  (mapv ->resolved-case (:cases (read-corpus))))

(defn ->resolved-position-case
  "One production-position corpus case with its marker resolved to `{:line :column}` and macros
   defaulted. Error cases carry `:expect-error` and no marker."
  [{:keys [id production source expect-error note production-macros]}]
  (let [indexes (find-marker-indexes source)]
    (cond
      (and expect-error (seq indexes))
      (throw (ex-info "position corpus case has both a marker and :expect-error" {:id id}))

      expect-error
      (cond-> {:id id
               :production production
               :source source
               :production-macros (or production-macros default-production-macros)
               :expect-error expect-error}
        note (assoc :note note))

      (= 1 (count indexes))
      (let [index (first indexes)]
        (cond-> {:id id
                 :production production
                 :source (str (subs source 0 index) (subs source (inc index)))
                 :production-macros (or production-macros default-production-macros)
                 :expected (->line-column source index)}
          note (assoc :note note)))

      :else
      (throw (ex-info "position corpus case must have exactly one marker or :expect-error"
                      {:id id :marker-count (count indexes)})))))

(defn get-position-cases
  "Every production-position corpus case, marker-resolved and macro-defaulted, in file order."
  []
  (mapv ->resolved-position-case (:position-cases (read-corpus))))

;; ---------------------------------------------------------------------------
;; Structural validation
;; ---------------------------------------------------------------------------

(defn get-case-errors
  "Every structural problem with one resolved corpus case, as data. Empty means valid.

   Validation covers only what prevents silent mistakes: unknown expectation keys, an unknown
   kind/side/error value, a success map together with an error expectation, and a production name its
   caller namespace does not qualify. Marker count and cursor shape are enforced while resolving a
   case (`->resolved-case` throws), so nothing else needs repeating here."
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
      (conj {:case id :problem :success-and-error-expectations
             :expected expected :error expect-error})

      (and (:production expected)
           (:caller-ns expected)
           (not (str/starts-with? (:production expected)
                                  (format "%s/" (:caller-ns expected)))))
      (conj {:case id :problem :production-not-qualified-by-caller-ns}))))

(defn get-position-case-errors
  "Structural validation for one resolved position corpus case."
  [{:keys [id production expected expect-error]}]
  (cond-> []
    (not (string? production))
    (conj {:case id :problem :missing-production})

    (and expect-error (not (expected-position-errors expect-error)))
    (conj {:case id :problem :unknown-position-expect-error :value expect-error})

    (and (nil? expect-error)
         (not (and (pos-int? (:line expected)) (pos-int? (:column expected)))))
    (conj {:case id :problem :invalid-expected-position :expected expected})))

(defn get-corpus-errors
  "Every structural problem in the corpus, as data. Empty means valid."
  []
  (let [cases (get-corpus-cases)
        pos-cases (get-position-cases)
        duplicate-ids (->> (concat cases pos-cases)
                           (map :id)
                           frequencies
                           (keep (fn [[id n]] (when (> n 1) id)))
                           vec)]
    (into (if (seq duplicate-ids)
            [{:problem :duplicate-ids :ids duplicate-ids}]
            [])
          (concat (mapcat get-case-errors cases)
                  (mapcat get-position-case-errors pos-cases)))))

;; ---------------------------------------------------------------------------
;; Large deterministic sources
;; ---------------------------------------------------------------------------

(def ^:private big-ns-name "big.ns")

(def ^:private big-ns-form
  (format "(ns %s\n  (:require [clara.rules :refer [defrule insert!]]))"
          big-ns-name))

(defn- ->rule-block
  "One realistic production block, 10 lines. `target?` puts the cursor on the accumulator's `:from`
   keyword, which is the fact type the editor should resolve."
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
  "A deterministic namespace with `block-count` production blocks and the cursor in the last one."
  [{:keys [block-count multibyte?]}]
  (str big-ns-form
       "\n"
       (when multibyte?
         ";; café 日本語 λ — a multibyte comment line, so bytes exceed characters.\n")
       (apply str (map (fn [index]
                         (->rule-block index (= index (dec block-count))))
                       (range block-count)))))

(defn- ->big-case
  [{:keys [id target-lines multibyte?]}]
  (let [block-count (->block-count target-lines)
        target-index (dec block-count)
        source (->big-source {:block-count block-count :multibyte? multibyte?})]
    (->resolved-case
     {:id id
      :source source
      :expected {:production (format "%s/rule-%d" big-ns-name target-index)
                 :kind :rule
                 :side :lhs
                 :caller-ns big-ns-name
                 :ns-form big-ns-form
                 :token (format "::item-%d" target-index)}})))

(defn- ->argv-stress-case
  "A source comfortably over typical OS argv limits (about 2 MB)."
  []
  (let [payload (apply str (repeat 2000000 "y"))
        source (format "%s\n\n(comment \"%s\")\n\n%s"
                       big-ns-form
                       payload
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

   The map is rebuilt on every call so a benchmark never reuses a previous fixture; generation is
   pure string building and costs a few milliseconds."
  []
  (array-map
   :realistic-10k (->big-case {:id "large/realistic-10k" :target-lines 10000})
   :multibyte-10k (->big-case {:id "large/multibyte-10k"
                               :target-lines 10000
                               :multibyte? true})
   :argv-stress (->argv-stress-case)))
