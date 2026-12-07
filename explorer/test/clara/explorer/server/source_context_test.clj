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

(defn- get-context-for [case]
  (source-context/->navigation-context
   {:source (:source case)
    :cursor (:cursor case)
    :production-macros (:production-macros case)}))

(defn- get-expected-for [case]
  (if-let [error (:expect-error case)]
    {:error error}
    (:expected case)))

(deftest corpus-passes
  (let [errors (corpus/get-corpus-errors)]
    (is (empty? errors) (pr-str (take 5 errors)))
    (doseq [case (corpus/get-corpus-cases)]
      (testing (:id case)
        (is (= (get-expected-for case) (get-context-for case)))))))

(deftest corpus-passes-through-the-fallback-too
  (testing "a broken form after the cursor's form must not change any success case's answer"
    (doseq [case (corpus/get-corpus-cases)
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
      (is (= (:expected fixture) (get-context-for fixture))))))

(deftest schema-accepts-context-responses
  (let [case (first (corpus/get-corpus-cases))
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

(defn- get-position-for [case]
  (source-context/find-production-position
   {:source (:source case)
    :production (:production case)
    :production-macros (:production-macros case)}))

(deftest position-corpus-passes
  (doseq [case (corpus/get-position-cases)]
    (testing (:id case)
      (is (= (get-expected-for case) (get-position-for case))))))

(deftest position-corpus-passes-through-the-fallback-too
  (testing "a broken form appended at EOF must not change any position success case"
    (doseq [case (corpus/get-position-cases)
            :when (nil? (:expect-error case))]
      (testing (:id case)
        (is (= (:expected case)
               (source-context/find-production-position
                {:source (str (:source case) "\n(def zz-broken (")
                 :production (:production case)
                 :production-macros (:production-macros case)})))))))

(deftest position-finds-target-in-large-fixtures
  (let [realistic (get (corpus/->large-fixtures) :realistic-10k)
        multibyte (get (corpus/->large-fixtures) :multibyte-10k)]
    ;; `(ns big.ns\n  (:require ...))\n` = 2 lines, then 999 * 10 = 9990 lines -> rule-999 opens on line 9993
    (is (= {:line 9993 :column 1}
           (source-context/find-production-position
            {:source (:source realistic)
             :production "big.ns/rule-999"
             :production-macros corpus/default-production-macros})))
    ;; multibyte-10k adds 1 comment line before the blocks -> rule-999 opens on line 9994
    (is (= {:line 9994 :column 1}
           (source-context/find-production-position
            {:source (:source multibyte)
             :production "big.ns/rule-999"
             :production-macros corpus/default-production-macros})))))

(deftest schema-accepts-position-responses
  (let [case (first (corpus/get-position-cases))
        input {:source (:source case)
               :production (:production case)
               :production-macros (:production-macros case)}
        success (source-context/find-production-position input)]
    (is (= input (s/validate schema/ProductionPositionInput input)))
    (is (= success (s/validate schema/ProductionPositionResponse success)))
    (is (= {:error :not-found}
           (s/validate schema/ProductionPositionResponse
                       (source-context/find-production-position
                        (assoc input :production "my.ns/missing")))))
    (is (= {:error :unreadable-source}
           (s/validate schema/ProductionPositionResponse
                       (source-context/find-production-position
                        (assoc input :source nil)))))))
