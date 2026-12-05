(ns clara.explorer.server.source-context-test
  "Behavioral tests for `clara.explorer.server.source-context`.

   The corpus is the semantic oracle; the other tests pin the reader, recovery, coordinate, and
   diagnostic policies that a final context response cannot observe on its own. This namespace runs
   on the JVM and under babashka (see `bin/source-context-test.bb`)."
  (:require [clara.explorer.server.schema :as schema]
            [clara.explorer.server.source-context :as source-context]
            [clara.explorer.source-context.corpus :as corpus]
            [clojure.test :refer [deftest is testing]]
            [edamame.core :as edamame]
            [schema.core :as s]))

(defn- context-for [case]
  (source-context/->navigation-context
   {:source (:source case)
    :cursor (:cursor case)
    :production-macros (:production-macros case)}))

(defn- expected-for [case]
  (if-let [error (:expect-error case)]
    {:error error}
    (:expected case)))

(deftest corpus-passes
  (doseq [case (corpus/corpus-cases)]
    (testing (:id case)
      (is (= (expected-for case) (context-for case))))))

(deftest large-fixtures-pass
  (doseq [[fixture-name fixture] (corpus/->large-fixtures)]
    (testing (name fixture-name)
      (is (= (:expected fixture) (context-for fixture))))))

(deftest reader-tags-are-seeded-exactly
  (let [source (str "(ns my.ns)\n"
                    ";; #comment/tag\n"
                    "(def a \"not #string/tag\")\n"
                    "(def b #\"not #regex/tag\")\n"
                    "(def c \\#)\n"
                    "(def d #:foo{:a #map/tag 1})\n"
                    "(def e #_#discard/tag 0 (keep #kept/tag 1))\n"
                    "(def f #(inc #fn/tag 1))\n"
                    "(def g #'some-var)\n"
                    "(def h #?(:clj #cond/tag 1 :cljs #cljs/tag 2))\n"
                    "(r/defrule rule [Application] => 1)")]
    (is (= #{'map/tag 'kept/tag 'fn/tag 'cond/tag 'cljs/tag}
           (source-context/find-reader-tags source)))))

(deftest recovery-suffix-obeys-delimiter-safety
  (testing "unmatched delimiters are closable"
    (is (= {:ok? true :suffix "\n])"}
           (source-context/recovery-suffix "(r/defrule foo [Application"))))
  (testing "a trailing comment is terminated before the synthetic delimiters"
    (is (= {:ok? true :suffix "\n])"}
           (source-context/recovery-suffix "(r/defrule foo [Application ; comment"))))
  (testing "an unterminated string is not recoverable"
    (is (= {:ok? false :reason :unterminated-string}
           (source-context/recovery-suffix "(r/defrule foo \"unterminated"))))
  (testing "a mismatched closer is not recoverable"
    (is (= {:ok? false :reason :mismatched-delimiter}
           (source-context/recovery-suffix "(r/defrule foo [Application)")))))

(deftest reader-restarts-are-bounded
  (let [source (str "(ns my.ns)\n"
                    (apply str (for [i (range 1 10)]
                                 (format "(def x%d #t%d/x %d)\n" i i i)))
                    "(r/defrule foo [Application] => 1)")
        original-scan source-context/scan-source
        diagnostics (atom {})]
    (with-redefs [source-context/scan-source
                  (fn [source-text] (assoc (original-scan source-text) :tags #{}))]
      (binding [source-context/*diagnostics* diagnostics]
        (is (= {:error :unreadable-source}
               (source-context/->navigation-context
                {:source source
                 :cursor {:line 11 :column 20}
                 :production-macros {"defrule" :rule}})))
        (is (= 8 (:reader-restarts @diagnostics)))
        (is (true? (:restart-limit-reached? @diagnostics)))))))

(deftest later-forms-do-not-interfere-with-a-complete-target
  (let [source (str "(ns my.ns)\n"
                    "(r/defrule foo [Application] => 1)\n"
                    "(def later #later/tag 1)\n"
                    "(def broken (")
        result (source-context/->navigation-context
                {:source source
                 :cursor {:line 2 :column 22}
                 :production-macros {"defrule" :rule}})]
    (is (= {:production "my.ns/foo"
            :kind :rule
            :side :lhs
            :caller-ns "my.ns"
            :ns-form "(ns my.ns)"
            :token "Application"}
           result))))

(deftest coordinate-columns-round-trip
  (let [line "a\t😀e\u0301b"
        line-length (.codePointCount ^String line 0 (.length ^String line))]
    (doseq [column (range 1 (inc (inc line-length)))]
      (testing (str "column " column)
        (let [offset (source-context/public-column->utf16-offset line column)]
          (is (integer? offset))
          (is (<= 0 offset (.length ^String line)))
          (is (= column (source-context/utf16-offset->public-column line offset)))
          (is (string? (subs line 0 offset)))
          (is (string? (subs line offset))))))
    (is (nil? (source-context/public-column->utf16-offset line 0)))
    (is (nil? (source-context/public-column->utf16-offset line (+ line-length 2))))))

(deftest reader-elision-is-mirrored-in-source-children
  (let [child-texts (fn [source]
                      (mapv (fn [{:keys [start end]}] (subs source start end))
                            (#'source-context/child-spans source 0 (count source))))]
    (testing "named, octal, and Unicode character literals are one child each"
      (is (= ["\\newline" "\"x\""]
             (child-texts "(\\newline \"x\")")))
      (is (= ["\\u00e9" "b"]
             (child-texts "(\\u00e9 b)")))
      (is (= ["\\o101" "b"]
             (child-texts "(\\o101 b)"))))
    (testing "a discarded form contributes no child"
      (is (= ["::a" "::b"]
             (child-texts "(#_Ignored ::a ::b)"))))
    (testing "a matching conditional contributes its selected branch"
      (is (= ["::a" "::z"]
             (child-texts "(#?(:clj ::a :cljs ::b) ::z)")))
      (is (= ["::a"]
             (child-texts "(#?(:cljs ::b :default ::a))"))))
    (testing "a conditional with no matching feature contributes nothing"
      (is (= ["::a"]
             (child-texts "(#?(:cljs ::b) ::a)"))))
    (testing "a selected branch is recursively refined and stripped of discards"
      (is (= ["::a"]
             (child-texts "(#?(:clj #?(:clj ::a)))")))
      (is (= ["::a"]
             (child-texts "(#?(:clj #_Ignored ::a :cljs ::b))"))))
    (testing "a splicing conditional contributes its branch's children"
      (is (= ["::a" "::b" "::c"]
             (child-texts "(#?@(:clj [::a ::b]) ::c)"))))))

(deftest unprovable-child-correspondence-assigns-no-spans
  (let [source "(:a :b :c)"
        lines (#'source-context/line-starts source)
        opts (edamame/normalize-opts {})
        form (with-meta (edamame/parse-string source {:all true}) {})
        child-ranges (fn [annotated]
                       (mapv (fn [child] (#'source-context/node-range lines child))
                             (rest annotated)))]
    (testing "a span that does not cover every parsed child assigns nothing"
      (is (every? nil? (child-ranges (#'source-context/annotate-node
                                      lines source opts form {:start 0 :end 5})))))
    (testing "a span that does cover every parsed child assigns every child"
      (is (every? some? (child-ranges (#'source-context/annotate-node
                                       lines source opts form
                                       {:start 0 :end (count source)})))))))

(deftest recovery-never-leaks-synthetic-delimiters
  (let [case (first (filter #(= "production/incomplete-enclosing" (:id %))
                            (corpus/corpus-cases)))
        result (context-for case)]
    (is (= "my.ns/foo" (:production result)))
    (is (= "(ns my.ns)" (:ns-form result)))
    (is (= "Application" (:token result)))
    (is (not-any? #{\] \)} (:token result))))
  (is (= "abc" (@#'source-context/slice-exact "abc" 0 99))))

(deftest schema-accepts-context-responses
  (let [case (first (corpus/corpus-cases))
        input {:source (:source case)
               :cursor (:cursor case)
               :production-macros (:production-macros case)}
        success (source-context/->navigation-context input)]
    (is (= input (s/validate schema/NavigationContextInput input)))
    (is (= success (s/validate schema/NavigationContextResponse success)))
    (is (= {:error :invalid-cursor}
           (s/validate schema/NavigationContextResponse
                       (source-context/->navigation-context
                        (assoc input :cursor {:line 0 :column 0})))))))
