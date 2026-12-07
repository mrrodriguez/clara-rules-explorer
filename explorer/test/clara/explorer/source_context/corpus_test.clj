(ns clara.explorer.source-context.corpus-test
  "Contract tests for the shared source/cursor/expected-context corpus.

   The corpus itself is the semantic oracle and is exercised by
   `clara.explorer.server.source-context-test`; this namespace only checks that the data stays
   well-formed and pins the cursor helper, whose answer the implementation would otherwise share a
   blind spot with."
  (:require [clara.explorer.source-context.corpus :as corpus]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest corpus-is-structurally-valid
  (let [errors (corpus/get-corpus-errors)]
    (is (empty? errors) (pr-str (take 5 errors)))))

(defn- get-cursor-of
  [source]
  (:cursor (corpus/->resolved-case
            {:id "synthetic/cursor" :source source :expected {}})))

(deftest cursor-columns-are-code-points-not-utf16-units
  (testing "a single astral character counts once"
    (is (= {:line 1 :column 2} (get-cursor-of "😀‸x"))))
  (testing "a base character plus a combining mark counts twice"
    (is (= {:line 1 :column 3} (get-cursor-of "e\u0301‸x"))))
  (testing "a tab and an astral character each count once"
    (is (= {:line 1 :column 4} (get-cursor-of "a\t😀‸x"))))
  (testing "a ZWJ sequence counts its code points, not its grapheme clusters"
    (is (= {:line 1 :column 8} (get-cursor-of "👨‍👩‍👧‍👦‸x"))))
  (testing "the marker is removed from the resolved source"
    (is (not (str/includes? (:source (corpus/->resolved-case
                                      {:id "synthetic/cursor" :source "a‸b" :expected {}}))
                            (str corpus/cursor-marker))))))
