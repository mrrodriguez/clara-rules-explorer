(ns clara.explorer.dev.editor-bench
  "JVM entry point for the shared editor navigation-context benchmark.

   Run with `make bench-editor`, or directly:

       clojure -M:dev:test -m clara.explorer.dev.editor-bench"
  (:require [clara.explorer.server.editor.bench :as bench]
            [clara.explorer.server.editor.corpus :as corpus]))

(defn -main
  [& _args]
  (bench/print-run "jvm" (corpus/->large-fixtures) {:reps 5}))
