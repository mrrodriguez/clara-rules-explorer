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
                 "props" "docstring" "rhs" "global" "coordinates" "ns-form" "malformed"]))))

(deftest every-case-resolves-to-a-cursor-and-source
  (doseq [{:keys [id source cursor]} (corpus/corpus-cases)]
    (testing id
      (is (string? source))
      (is (pos-int? (:line cursor)))
      (is (pos-int? (:column cursor)))
      (is (not (str/includes? source (str corpus/cursor-marker)))))))

(deftest pending-cases-carry-a-note
  (doseq [{:keys [id pending note]} (corpus/corpus-cases)
          :when pending]
    (testing id
      (is (string? note))
      (is (not (str/blank? note))))))

(deftest production-cases-have-a-consistent-expected-shape
  (doseq [{:keys [id expected]} (corpus/corpus-cases)
          :when (:production expected)]
    (testing id
      (is (contains? expected :kind))
      (is (contains? expected :side))
      (is (contains? expected :caller-ns))
      (is (contains? expected :ns-form))
      (is (contains? #{"my.ns" "big.ns"}
                     (first (str/split (:production expected) #"/" 2)))))))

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
