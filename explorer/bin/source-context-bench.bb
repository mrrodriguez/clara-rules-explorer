#!/usr/bin/env bb
;; Babashka twin of `make bench-source-context`: measure the shared
;; `->navigation-context` operation over the large fixtures with the same code
;; the JVM entry point uses.
;;
;; The shared corpus and benchmark live under `test/` and `test-resources/`, so
;; this script adds both to the classpath before requiring them. Source data is
;; small enough to put on the classpath; the benchmark never transfers a request.
;;
;;   bb bin/source-context-bench.bb

(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs])

(load-file (str (fs/file (fs/parent (fs/canonicalize *file*)) "bootstrap.bb")))

(def ^:private server-root
  (fs/parent (fs/parent (fs/canonicalize *file*))))

(cp/add-classpath (str (fs/path server-root "test")))
(cp/add-classpath (str (fs/path server-root "test-resources")))

(require '[clara.explorer.source-context.bench :as bench]
         '[clara.explorer.source-context.corpus :as corpus])

(bench/print-run "bb" (corpus/->large-fixtures) {:reps 5})
