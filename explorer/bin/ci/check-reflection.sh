#!/bin/bash
set -euo pipefail

# Compile every namespace under src/, test/, and dev/ with *warn-on-reflection* true and fail on any
# reflection warning in project code.
#
# *warn-on-reflection* must be set inside the evaluated form. dev/user.clj also `set!`s it, but
# clojure.main rebinds it to false around `-e`, so relying on user.clj silently checks nothing.
# Requiring a single entry namespace is not enough either: bb-loaded and editor-only namespaces
# are not reachable from clara.explorer.server.api.
echo "Running reflection check on every namespace under src/, test/, and dev/..."

mkdir -p target
LOG_FILE="target/reflection.log"

clojure -M:dev:test -e '
(set! *warn-on-reflection* true)
(require (quote [clojure.java.io :as io]))
(defn- file-ns [file]
  (with-open [reader (java.io.PushbackReader. (io/reader file))]
    (binding [*read-eval* false]
      (let [form (read {:read-cond :allow :eof nil} reader)]
        (when (and (seq? form) (= (quote ns) (first form)))
          (second form))))))
(def namespaces
  (->> ["src" "test" "dev"]
       (mapcat (comp file-seq io/file))
       (filter (fn [file] (re-find #"\.cljc?$" (str file))))
       (keep file-ns)
       (remove #{(quote user)})
       sort))
(println "Compiling" (count namespaces) "namespaces")
(doseq [ns-sym namespaces]
  (try
    (require ns-sym)
    (catch Throwable e
      (println "LOAD FAILURE" ns-sym (.getMessage e)))))
(shutdown-agents)' 2>&1 | tee "$LOG_FILE"

if grep -q "LOAD FAILURE" "$LOG_FILE"; then
  echo "Error: some namespaces failed to load, so their reflection was not checked."
  grep "LOAD FAILURE" "$LOG_FILE"
  exit 1
fi

# Only reflection warnings in OUR code fail the check; dependencies are not ours to fix.
if grep "Reflection warning" "$LOG_FILE" | grep -q "clara/explorer/"; then
  echo "Error: Reflection warnings detected in project code!"
  grep "Reflection warning" "$LOG_FILE" | grep "clara/explorer/"
  exit 1
fi

echo "Reflection check passed (no warnings in project code)."
