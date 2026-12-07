(ns clara.explorer.server.source-parse-test
  "Direct tests for `clara.explorer.server.source-parse`.

   Behavior belongs in the shared corpus; this namespace only covers the helpers with their own
   contracts that a final context response cannot observe: public code-point ↔ UTF-16 conversion, the
   tolerant top-level splitter, masking preserving node positions, and which parse path ran."
  (:require [clara.explorer.server.source-parse :as source-parse]
            [clojure.test :refer [deftest is testing]]
            [rewrite-clj.parser :as parser]))

(defn- parse-for
  "Parse `source` with the cursor at the first occurrence of `marker`."
  [^String source ^String marker]
  (let [offset (.indexOf source marker)]
    (assert (not (neg? offset)) (format "marker not found: %s" (pr-str marker)))
    (source-parse/parse-with-spans
     {:source source
      :cursor-offset offset
      :line-starts (source-parse/->line-starts source)})))

(defn- ->span-texts [source]
  (let [spans (source-parse/split-top-level-spans source)]
    (mapv (fn [{:keys [start end]}] (subs source start end)) spans)))

(deftest coordinate-columns-round-trip
  (let [line "a\t😀e\u0301b"
        line-length (.codePointCount line 0 (.length line))]
    (doseq [column (range 1 (inc (inc line-length)))]
      (testing (format "column %d" column)
        (let [offset (source-parse/public-column->utf16-offset line column)]
          (is (integer? offset))
          (is (<= 0 offset (.length line)))
          (is (= column (source-parse/utf16-offset->public-column line offset))))))
    (is (nil? (source-parse/public-column->utf16-offset line 0)))
    (is (nil? (source-parse/public-column->utf16-offset line (+ line-length 2))))))

(deftest splitter-finds-top-level-forms
  (is (= ["(ns a)" "(defrule r [A] => 1)"]
         (->span-texts "(ns a)\n(defrule r [A] => 1)\n")))
  (testing "a mismatched closer unwinds to its matching opener"
    (is (= ["(a ]" "(b )"]
           (->span-texts "(a ]\n(b )"))))
  (testing "reader prefixes stay attached to the form they apply to"
    (is (= ["#_ (a)" "(b)"]
           (->span-texts "#_ (a)\n(b)")))
    (is (= ["^:k (a)" "(b)"]
           (->span-texts "^:k (a)\n(b)")))
    (is (= ["^{:a [1 \"}\"]} (a)" "(b)"]
           (->span-texts "^{:a [1 \"}\"]} (a)\n(b)")))
    (is (= ["#_ ^{:a 1} (a)" "(b)"]
           (->span-texts "#_ ^{:a 1} (a)\n(b)")))
    (is (= ["^\"T\" (a)" "(b)"]
           (->span-texts "^\"T\" (a)\n(b)")))
    (is (= ["#_ \"x\"" "(b)"]
           (->span-texts "#_ \"x\"\n(b)")))))

(deftest splitter-records-an-open-tail
  (testing "unmatched openers list their closers innermost first"
    (let [[span] (source-parse/split-top-level-spans "(a [b")]
      (is (= "])" (apply str (:open span))))
      (is (= (.length "(a [b") (:end span)))))
  (testing "a trailing comment cannot swallow the synthetic closers"
    (let [[span] (source-parse/split-top-level-spans "(a [b ; comment")]
      (is (= "])" (apply str (:open span)))))))

(deftest splitter-records-an-unterminated-string
  (let [[span] (source-parse/split-top-level-spans "(a \"x")]
    (is (true? (:unterminated-string? span)))
    (is (= 0 (:start span)))))

(deftest masking-preserves-kept-node-positions
  (let [source "(ns my.ns)\n(r/defrule r [😀B] => 1)\n(def broken ("
        [ns-span target] (source-parse/split-top-level-spans source)
        masked (source-parse/mask-kept-spans source [ns-span target])
        line-starts (source-parse/->line-starts masked)
        nodes (-> masked parser/parse-string-all source-parse/get-significant-children)]
    (testing "the masked text keeps every character position"
      (is (= (count source) (count masked)))
      (is (= (count (filter #{\newline} source))
             (count (filter #{\newline} masked))))
      (is (nil? (re-find #"\(def broken" masked))))
    (testing "a kept node slices back to its original source text, astral character included"
      (is (= "(r/defrule r [😀B] => 1)"
             (source-parse/get-node-text source line-starts (second nodes)))))))

(deftest parse-selects-the-whole-or-the-masked-path
  (testing "a buffer that parses whole takes the fast path"
    (let [parsed (parse-for "(ns a)\n(defrule r [A] => 1)" "defrule")]
      (is (= :whole (:path parsed)))
      (is (= 2 (count (:nodes parsed))))))
  (testing "a later broken form falls back to a masked parse of the ns form and the cursor's form"
    (let [parsed (parse-for "(ns a)\n(defrule r [A] => 1)\n(def broken (" "defrule")]
      (is (= :masked (:path parsed)))
      (is (= 2 (count (:nodes parsed))))))
  (testing "an unterminated string in the cursor's form is unreadable"
    (is (= {:error :unreadable-source}
           (parse-for "(ns a)\n(defrule r [A \"oops" "oops"))))
  (testing "an unclosed ns form is unreadable rather than guessing a namespace"
    (is (= {:error :unreadable-source}
           (parse-for "(ns unclosed.ns (:require [a.b :as b])" "unclosed")))))
