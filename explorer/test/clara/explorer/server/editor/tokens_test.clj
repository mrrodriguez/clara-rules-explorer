(ns clara.explorer.server.editor.tokens-test
  "Pure tests for the token helpers shared by the JVM editor client and the babashka runtime."
  (:require
   [clara.explorer.server.editor.tokens :as tokens]
   [clojure.test :refer [deftest is testing]]))

(def ^:private auto-keyword-cases
  [{:token "::thing" :auto? true}
   {:token "::alias/thing" :auto? true}
   {:token "[:previous ::thing]" :auto? true}
   {:token "[::thing \"x\"]" :auto? true}
   {:token "{:k ::v}" :auto? true}
   {:token "#::{:k 1}" :auto? true}
   {:token "'::thing" :auto? true}
   {:token "[:x [:y ::z]]" :auto? true}
   {:token "\"::thing\"" :auto? false}
   {:token "[:x \"a::b\"]" :auto? false}
   {:token "[:x \"a\\\"::b\"]" :auto? false}
   {:token "[:x \\:]" :auto? false}
   {:token "[:x \\a]" :auto? false}
   {:token "[:x :a:b]" :auto? false}
   {:token "[:x :a/b:c]" :auto? false}
   {:token "[:loan/status \"verified\"]" :auto? false}
   {:token "DocumentCheck" :auto? false}
   {:token "a.b.Foo" :auto? false}
   {:token "->Foo" :auto? false}
   {:token "map->Foo" :auto? false}
   {:token ":loan/status" :auto? false}
   {:token "{:k :a.b}" :auto? false}])

(deftest contains-auto-keyword-matches-the-corpus-test
  (doseq [{:keys [token auto?]} auto-keyword-cases]
    (is (= auto? (tokens/contains-auto-keyword? token)) (pr-str token))))

(deftest contains-auto-keyword-respects-token-boundaries-test
  (testing "a `::` embedded in a longer token is not auto-resolved"
    (doseq [s ["[:x :a::b]"
               "[:x a::b]"
               "[:x :a/b::c]"]]
      (is (false? (tokens/contains-auto-keyword? s)) (pr-str s)))))
