(ns clara.explorer.server.tokens-test
  "Pure tests for the token helpers shared by the JVM editor client and the babashka runtime."
  (:require
   [clara.explorer.server.token-scan-fixtures :as scan-fixtures]
   [clara.explorer.server.tokens :as tokens]
   [clojure.test :refer [deftest is testing]]))

(deftest contains-auto-keyword-matches-the-shared-corpus-test
  (doseq [{:keys [token auto?]} scan-fixtures/cases]
    (is (= auto? (tokens/contains-auto-keyword? token)) (pr-str token))))

(deftest contains-auto-keyword-respects-token-boundaries-test
  (testing "a `::` embedded in a longer token is not auto-resolved (these tokens are not readable
            Clojure, so they stay on the scanner-only side of the parity corpus)"
    (doseq [s ["[:x :a::b]"
               "[:x a::b]"
               "[:x :a/b::c]"]]
      (is (false? (tokens/contains-auto-keyword? s)) (pr-str s)))))
