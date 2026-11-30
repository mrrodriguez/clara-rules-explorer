(ns clara.explorer.server.ns-form-test
  "Pure tests for the auto-resolved-keyword scanner shared by the JVM client and the babashka
  runtime."
  (:require
   [clara.explorer.server.ns-form :as ns-form]
   [clojure.test :refer [deftest is testing]]))

(deftest contains-auto-keyword-detects-only-token-leading-double-colons-test
  (testing "a `::` that starts a token is an auto-resolved keyword"
    (doseq [s ["::thing"
               "::alias/thing"
               "[:previous ::thing]"
               "[::thing \"x\"]"
               "{:k ::v}"
               "#::{:k 1}"
               "'::thing"]]
      (is (true? (ns-form/contains-auto-keyword? s)) (pr-str s))))
  (testing "a `::` inside a string or character literal is data"
    (doseq [s ["\"::thing\""
               "[:x \"a::b\"]"
               "[:x \"a\\\"::b\"]"
               "[:x \\:]"
               "[:x \\a]"]]
      (is (false? (ns-form/contains-auto-keyword? s)) (pr-str s))))
  (testing "a `::` that does not start a token is not auto-resolved"
    (doseq [s ["[:x :a::b]"
               "[:x a::b]"
               "[:x :a/b::c]"]]
      (is (false? (ns-form/contains-auto-keyword? s)) (pr-str s)))))
