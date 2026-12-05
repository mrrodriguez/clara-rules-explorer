(ns clara.explorer.source-context.corpus-test
  "Contract tests for the shared source/cursor/expected-context corpus.

   This namespace does not test an implementation yet: it is the executable shape check for the
   data every implementation will be measured against, plus the deterministic large-source fixtures.
   The behavioral run against `clara.explorer.server.source-context` lands with that namespace."
  (:require [clara.explorer.source-context.corpus :as corpus]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest corpus-is-structurally-valid
  (let [errors (corpus/get-corpus-errors)]
    (is (empty? errors) (pr-str (take 5 errors)))))

(deftest corpus-covers-the-known-behavior-groups
  (let [ids (map :id (corpus/corpus-cases))
        groups (set (map #(first (str/split % #"/" 2)) ids))]
    (is (> (count ids) 80))
    (is (every? #(contains? groups %)
                ["production" "macros" "side" "lhs" "acc" "logical"
                 "props" "docstring" "rhs" "global" "coordinates" "ns-form"
                 "ns-before-target" "malformed"]))))

(deftest every-case-resolves-to-a-cursor-and-source
  (doseq [{:keys [id source cursor expect-error]} (corpus/corpus-cases)]
    (testing id
      (is (string? source))
      (is (integer? (:line cursor)))
      (is (integer? (:column cursor)))
      (when-not (= :invalid-cursor expect-error)
        (is (pos-int? (:line cursor)))
        (is (pos-int? (:column cursor))))
      (is (not (str/includes? source (str corpus/cursor-marker)))))))

(defn- cursor-of
  [source]
  (:cursor (corpus/->resolved-case
            {:id "synthetic/cursor" :source source :expected {}})))

(deftest cursor-columns-are-code-points-not-utf16-units
  (testing "a single astral character counts once"
    (is (= {:line 1 :column 2} (cursor-of "😀‸x"))))
  (testing "a base character plus a combining mark counts twice"
    (is (= {:line 1 :column 3} (cursor-of "e\u0301‸x"))))
  (testing "a tab and an astral character each count once"
    (is (= {:line 1 :column 4} (cursor-of "a\t😀‸x"))))
  (testing "a ZWJ sequence counts its code points, not its grapheme clusters"
    (is (= {:line 1 :column 8} (cursor-of "👨‍👩‍👧‍👦‸x")))))

(deftest expected-ns-form-is-actually-validated
  (let [case (assoc-in (first (corpus/corpus-cases))
                       [:expected :ns-form]
                       "(ns not.in.the.source)")
        errors (corpus/get-case-errors case)]
    (is (some #(= :ns-form-not-a-substring (:problem %)) errors))))

(deftest invalid-cursor-expectation-suppresses-the-bounds-check
  (let [base (assoc (first (corpus/corpus-cases)) :expected {})
        invalid (assoc base
                       :cursor {:line 0 :column 0}
                       :expect-error :invalid-cursor)]
    (is (empty? (corpus/get-case-errors invalid)))
    (is (some #(#{:cursor-line-out-of-bounds :cursor-column-out-of-bounds}
                (:problem %))
              (corpus/get-case-errors (dissoc invalid :expect-error))))))

(deftest error-expectations-are-structurally-validated
  (let [base (assoc (first (corpus/corpus-cases)) :expected {})]
    (testing "an unknown error keyword"
      (let [errors (corpus/get-case-errors (assoc base :expect-error :unknown-error))]
        (is (some #(= :unknown-expect-error (:problem %)) errors))))
    (testing "success and error expectations together"
      (let [case (assoc (first (corpus/corpus-cases)) :expect-error :unreadable-source)
            errors (corpus/get-case-errors case)]
        (is (some #(= :success-and-error-expectations (:problem %)) errors))))
    (testing "a malformed explicit cursor is not hidden by an invalid-cursor expectation"
      (let [case (assoc base
                        :cursor {:line nil :column "1"}
                        :expect-error :invalid-cursor)
            errors (corpus/get-case-errors case)]
        (is (some #(= :invalid-cursor-shape (:problem %)) errors))
        (is (not-any? #(#{:cursor-line-out-of-bounds :cursor-column-out-of-bounds}
                        (:problem %))
                      errors))))))

(deftest production-cases-have-a-consistent-expected-shape
  (doseq [{:keys [id expected]} (corpus/corpus-cases)
          :when (:production expected)]
    (testing id
      (is (contains? expected :kind))
      (is (contains? expected :side))
      (is (contains? expected :caller-ns))
      (is (contains? expected :ns-form))
      (is (str/starts-with? (:production expected) (str (:caller-ns expected) "/"))
          "a qualified production name starts with the caller namespace"))))

(deftest large-fixtures-are-deterministic
  (is (= (corpus/->large-fixtures) (corpus/->large-fixtures))))

(deftest large-fixtures-reach-their-intended-shape
  (let [fixtures (corpus/->large-fixtures)
        report (into {} (map (juxt key (comp corpus/->fixture-report val))) fixtures)]
    (testing "5K and 10K realistic namespaces"
      (is (<= 5000 (:lines (:realistic-5k report))))
      (is (<= 10000 (:lines (:realistic-10k report))))
      (is (< (:source-bytes (:realistic-5k report))
             (:source-bytes (:realistic-10k report))))
      (is (< 200000 (:source-bytes (:realistic-10k report)))))
    (testing "mid-file cursor is not the last block"
      (is (not= (:cursor (:realistic-10k report))
                (:cursor (:realistic-10k-mid report)))))
    (testing "multibyte text makes bytes exceed the ASCII fixture"
      (is (< (:source-bytes (:realistic-10k report))
             (:source-bytes (:multibyte-10k report)))))
    (testing "a single wide line"
      (is (some #(< 250000 (corpus/get-source-bytes %))
                (str/split (:source (:wide-line fixtures)) #"\n"))))
    (testing "a source over typical argv limits"
      (is (< 1500000 (:source-bytes (:argv-stress report)))))))
