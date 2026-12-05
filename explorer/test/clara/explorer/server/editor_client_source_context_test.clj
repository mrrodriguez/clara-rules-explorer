(ns clara.explorer.server.editor-client-source-context-test
  "`bin/editor-client.bb --source-context` over a real babashka process.

  The shared operation is covered in-process on both runtimes; this namespace pins the transport
  shell the editors actually spawn: one EDN request on stdin (never argv), a small EDN answer on
  stdout, and a large payload reaching the same context. A source in argv is refused outright.

  Skipped, loudly, when `bb` is not installed or the script moved: this is editor transport
  tooling, and its absence should not fail a build."
  (:require [clara.explorer.source-context.corpus :as corpus]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.test :refer [deftest is]]))

(def ^:private editor-client-script
  "Resolved off the server directory, which is the test runner's cwd."
  (io/file "bin" "editor-client.bb"))

(defn- runnable?
  "Both halves must be present: `bb` on PATH and the script where the editors look for it."
  []
  (and (.isFile ^java.io.File editor-client-script)
       (try (zero? (:exit (shell/sh "bb" "--version")))
            (catch java.io.IOException _ false))))

(defn- run-source-context
  "Spawn `bb editor-client.bb --source-context`, feeding REQUEST on stdin."
  [request]
  (shell/sh "bb" (str editor-client-script) "--source-context" :in (pr-str request)))

(defn- request-for [case]
  {:source (:source case)
   :cursor (:cursor case)
   :production-macros (:production-macros case)})

(deftest source-context-answers-a-small-source-through-stdin
  (when (runnable?)
    (let [expected {:production "my.ns/foo"
                    :kind :rule
                    :side :lhs
                    :caller-ns "my.ns"
                    :ns-form "(ns my.ns)"
                    :token "Application"}
          {:keys [exit out err]}
          (run-source-context
           {:source (str "(ns my.ns)\n"
                         "(r/defrule foo\n"
                         "  [?x <- Application]\n"
                         "  => (insert! (->Result ?x)))\n")
            :cursor {:line 3 :column 10}
            :production-macros corpus/default-production-macros})]
      (is (zero? exit) err)
      (is (= expected (edn/read-string out))))))

(deftest source-context-answers-a-10k-line-source-through-stdin
  (when (runnable?)
    (let [fixture (get (corpus/->large-fixtures) :realistic-10k)
          {:keys [exit out err]} (run-source-context (request-for fixture))]
      (is (zero? exit) err)
      (is (= (:expected fixture) (edn/read-string out))))))

(deftest source-context-carries-a-hostile-source-unchanged
  (when (runnable?)
    (let [case (corpus/->resolved-case
                {:id "transport/hostile"
                 :source (str "(ns my.ns)\n"
                              ";; \"quoted\" \\\\ backslash \u0001 control \u0002\u0003\n"
                              ";; café 日本語 😀 combining e\u0301\n"
                              "(r/defrule foo {:clara-rules/insert-types [::out]}\n"
                              "  [?x <- \u2038Application]\n"
                              "  => (insert! (->Result ?x \"a\\\"b\")))\n")
                 :expected {:production "my.ns/foo"
                            :kind :rule
                            :side :lhs
                            :caller-ns "my.ns"
                            :ns-form "(ns my.ns)"
                            :token "Application"}})
          {:keys [exit out err]} (run-source-context (request-for case))]
      (is (zero? exit) err)
      (is (= (:expected case) (edn/read-string out))))))

(deftest source-context-accepts-an-argv-stress-payload
  ;; ~2 MB would fail in a shell as an argument; on stdin it is a normal request.
  (when (runnable?)
    (let [fixture (get (corpus/->large-fixtures) :argv-stress)
          {:keys [exit out err]} (run-source-context (request-for fixture))]
      (is (zero? exit) err)
      (is (= (:expected fixture) (edn/read-string out))))))

(deftest source-context-refuses-source-in-argv
  (when (runnable?)
    (let [{:keys [exit err]}
          (shell/sh "bb" (str editor-client-script) "--source-context"
                    "(r/defrule foo [Application] => 1)")]
      (is (not (zero? exit)))
      (is (re-find #"--source-context < request.edn" err)))))

(deftest source-context-reports-an-invalid-cursor
  (when (runnable?)
    (let [{:keys [exit out err]}
          (run-source-context {:source "(ns my.ns)\n(r/defrule foo [Application] => 1)"
                               :cursor {:line 99 :column 1}
                               :production-macros corpus/default-production-macros})]
      (is (zero? exit) err)
      (is (= {:error :invalid-cursor} (edn/read-string out))))))
