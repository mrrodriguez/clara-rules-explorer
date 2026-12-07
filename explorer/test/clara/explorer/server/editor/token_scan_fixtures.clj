(ns clara.explorer.server.editor.token-scan-fixtures
  "Shared corpus for the two copies of the auto-keyword scanner: the one in
  `clara.explorer.server.editor.tokens` and the one inlined in the editor resolve-form template. The
  template cannot require `tokens` (it evals on a REPL with no explorer on the classpath), so the
  copies are pinned behaviourally by running both against this list.")

(def cases
  "Each `:token` is readable as Clojure. `:auto?` is true when it contains an auto-resolved keyword
  outside strings and character literals."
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
