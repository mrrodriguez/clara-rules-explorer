;; Probe: the fallback for a buffer that does not parse as a whole.
;;
;; Supports docs/planning/repl-free-navigation-editor-unification-progress.md
;; (step 2b in §6, landed in §14.4). bb exposes only `parse-string`/`parse-string-all`, so there is no
;; streaming parse that could stop before later broken text. Instead:
;;
;;   1. a tolerant top-level splitter (strings, comments, char literals,
;;      delimiter depth — nothing else) finds top-level form spans; a
;;      mismatched closer unwinds to its matching opener;
;;   2. every character outside the `ns` span and the cursor's span becomes a
;;      space (newlines kept), so rows and UTF-16 columns are unchanged;
;;   3. if the cursor's span is still open at EOF, the missing closers are
;;      appended after a newline;
;;   4. the masked text is parsed once.
;;
;; This is deliberately minimal probe code, not the implementation.
;;
;; Run from explorer/:
;;   bb ../docs/planning/probes/source-context-rewrite-clj/masked-fallback.clj

(require '[clojure.string :as str]
         '[rewrite-clj.node :as n]
         '[rewrite-clj.parser :as p])

(def ^:private closer {\( \) \[ \] \{ \}})

(defn- top-level-spans
  "Vector of {:start :end :open} top-level spans. `:open` is the closer stack
   still unmatched at EOF (nil when complete). An unterminated string ends the
   scan with `:unterminated-string`."
  [^String s]
  (let [len (.length s)]
    (loop [i 0, start nil, stack [], spans []]
      (if (>= i len)
        (cond-> spans start (conj {:start start :end len :open (seq (rseq stack))}))
        (let [c (.charAt s i)]
          (cond
            (= c \")
            (let [end (loop [j (inc i)]
                        (cond (>= j len) nil
                              (= (.charAt s j) \\) (recur (+ j 2))
                              (= (.charAt s j) \") (inc j)
                              :else (recur (inc j))))]
              (if end
                (let [start (or start i)]
                  (if (empty? stack)
                    (recur end nil stack (conj spans {:start start :end end}))
                    (recur end start stack spans)))
                (conj spans {:start (or start i) :end len :unterminated-string true})))

            (= c \;)
            (recur (or (str/index-of s "\n" i) len) start stack spans)

            (= c \\)
            (recur (loop [j (+ i 2)]
                     (if (and (< j len) (Character/isLetterOrDigit (.charAt s j))) (recur (inc j)) j))
                   (or start i) stack spans)

            (contains? closer c)
            (recur (inc i) (or start i) (conj stack (closer c)) spans)

            (#{\) \] \}} c)
            ;; A mismatched closer unwinds to its matching opener (or to top
            ;; level), so one broken form cannot swallow the forms after it.
            (let [stack (loop [stack stack]
                          (cond (empty? stack) stack
                                (= c (peek stack)) (pop stack)
                                :else (recur (pop stack))))]
              (if (empty? stack)
                (recur (inc i) nil [] (conj spans {:start (or start i) :end (inc i)}))
                (recur (inc i) start stack spans)))

            (or (Character/isWhitespace c) (= c \,))
            (if (and start (empty? stack))
              (recur (inc i) nil stack (conj spans {:start start :end i}))
              (recur (inc i) start stack spans))

            :else
            (recur (inc i) (or start i) stack spans)))))))

(defn- mask [^String s keep-spans]
  (let [sb (StringBuilder. s)]
    (dotimes [i (.length s)]
      (when-not (or (= \newline (.charAt s i))
                    (some (fn [{:keys [start end]}] (and (<= start i) (< i end))) keep-spans))
        (.setCharAt sb i \space)))
    (str sb)))

(defn- fallback-parse [source cursor-offset]
  (let [spans (top-level-spans source)
        ns-span (first (filter #(str/starts-with? (subs source (:start %)) "(ns") spans))
        target (first (filter #(and (<= (:start %) cursor-offset) (<= cursor-offset (:end %))) spans))
        masked (mask source (remove nil? [ns-span target]))
        suffix (when (:open target) (str "\n" (apply str (:open target))))]
    (if (:unterminated-string target)
      :unreadable-source
      (try
        (->> (n/children (p/parse-string-all (str masked suffix)))
             (remove n/whitespace-or-comment?)
             (mapv (fn [node] [(str/trim (n/string node)) (select-keys (meta node) [:row :col])])))
        (catch Exception e (str "THROWS " (ex-message e)))))))

(doseq [[label source cursor-text]
        [["incomplete later form"
          "(ns a)\n(defrule r [A] => 1)\n(def broken [\n" "A]"]
         ["unterminated string after target"
          "(ns a)\n(defrule r [A] => 1)\n(def s \"unterminated\n" "A]"]
         ["mismatched closer in an earlier form"
          "(ns a)\n(def bad [1)\n(defrule r [😀B] => 1)\n" "B]"]
         ["incomplete form containing the cursor"
          "(ns a)\n(defrule r [A (= x 1)" "A ("]
         ["cursor form precedes ns; garbage between"
          "(defrule r [A] => 1)\n(def bad ])\n(ns a)\n" "A]"]
         ["unterminated string in the cursor form"
          "(ns a)\n(defrule r [A \"oops" "A \""]]]
  (let [cursor-offset (str/index-of source cursor-text)]
    (println label "=>" (pr-str (fallback-parse source cursor-offset)))))
