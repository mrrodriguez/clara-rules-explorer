#!/usr/bin/env bb
;; Run the shared source-context corpus and policy tests under babashka.
;;
;; The namespaces live under `test/` and the corpus under `test-resources/`, so this script adds
;; both to the classpath. `bootstrap.bb` supplies `src` and the schema dependency. The same test
;; namespaces run on the JVM through `make test`.
;;
;;   bb bin/source-context-test.bb

(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs]
         '[clojure.test :as test])

(load-file (str (fs/file (fs/parent (fs/canonicalize *file*)) "bootstrap.bb")))

(def ^:private server-root
  (fs/parent (fs/parent (fs/canonicalize *file*))))

(cp/add-classpath (str (fs/path server-root "test")))
(cp/add-classpath (str (fs/path server-root "test-resources")))

(require 'clara.explorer.server.source-parse-test
         'clara.explorer.server.source-context-test
         'clara.explorer.server.source-locate-test
         'clara.explorer.source-context.corpus-test)

(let [{:keys [fail error] :as summary}
      (test/run-tests 'clara.explorer.server.source-parse-test
                      'clara.explorer.server.source-context-test
                      'clara.explorer.server.source-locate-test
                      'clara.explorer.source-context.corpus-test)]
  (prn summary)
  (System/exit (if (zero? (+ (or fail 0) (or error 0))) 0 1)))
