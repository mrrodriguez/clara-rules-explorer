#!/usr/bin/env bb
;; Babashka twin of `make bench-editor`: measure the shared
;; `clara.explorer.server.editor.inspect/->navigation-context` operation over the large fixtures
;; with the same code the JVM entry point uses.
;;
;; The shared corpus and benchmark live under `test/` and `test-resources/`, so
;; this script adds both to the classpath before requiring them. Source data is
;; small enough to put on the classpath; the benchmark never transfers a request.
;;
;;   bb test/bin/editor-bench.bb

(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs])

(def ^:private server-root
  (-> *file* fs/canonicalize fs/parent fs/parent fs/parent))

(-> server-root (fs/file "bin" "bootstrap.bb") str load-file)

(cp/add-classpath (str (fs/path server-root "test")))
(cp/add-classpath (str (fs/path server-root "test-resources")))

(require '[clara.explorer.server.editor.bench :as bench]
         '[clara.explorer.server.editor.corpus :as corpus])

(bench/print-run "bb" (corpus/->large-fixtures) {:reps 5})
