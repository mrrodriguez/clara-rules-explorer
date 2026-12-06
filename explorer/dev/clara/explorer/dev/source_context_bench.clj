(ns clara.explorer.dev.source-context-bench
  "JVM entry point for the shared source-context operation benchmark.

   Run with `make bench-source-context`, or directly:

       clojure -M:dev:test -m clara.explorer.dev.source-context-bench"
  (:require [clara.explorer.source-context.bench :as bench]
            [clara.explorer.source-context.corpus :as corpus]))

(defn -main
  [& _args]
  (bench/print-run "jvm" (corpus/->large-fixtures) {:reps 5}))
