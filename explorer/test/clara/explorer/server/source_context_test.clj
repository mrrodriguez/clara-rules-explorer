(ns clara.explorer.server.source-context-test
  "Behavioral tests for `clara.explorer.server.source-context`.

   The shared corpus is the semantic oracle, and the large fixtures prove the operation still answers
   them at realistic sizes. Parser internals — coordinates, the tolerant splitter, masking — are
   covered by `clara.explorer.server.source-parse-test`. This namespace runs on the JVM and under
   babashka (see `bin/source-context-test.bb`)."
  (:require [clara.explorer.server.schema :as schema]
            [clara.explorer.server.source-context :as source-context]
            [clara.explorer.source-context.corpus :as corpus]
            [clojure.test :refer [deftest is testing]]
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
  (let [errors (corpus/get-corpus-errors)]
    (is (empty? errors) (pr-str (take 5 errors)))
    (doseq [case (corpus/corpus-cases)]
      (testing (:id case)
        (is (= (expected-for case) (context-for case)))))))

(deftest corpus-passes-through-the-fallback-too
  (testing "a broken form after the cursor's form must not change any success case's answer"
    (doseq [case (corpus/corpus-cases)
            :when (nil? (:expect-error case))]
      (testing (:id case)
        (is (= (:expected case)
               (source-context/->navigation-context
                {:source (str (:source case) "\n(def zz-broken (")
                 :cursor (:cursor case)
                 :production-macros (:production-macros case)})))))))

(deftest large-fixtures-pass
  (doseq [[fixture-name fixture] (corpus/->large-fixtures)]
    (testing (name fixture-name)
      (is (= (:expected fixture) (context-for fixture))))))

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
