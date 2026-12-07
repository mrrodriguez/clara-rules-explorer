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
            [clojure.test :refer [deftest is testing]]))

(def ^:private editor-client-script
  "Resolved off the server directory, which is the test runner's cwd."
  (io/file "bin" "editor-client.bb"))

(def ^:private runnable?
  "Memoized availability check. Prints once when these transport tests cannot run."
  (delay
    (let [available (and (java.io.File/.isFile editor-client-script)
                         (try (zero? (:exit (shell/sh "bb" "--version")))
                              (catch java.io.IOException _ false)))]
      (when-not available
        (println "Skipping editor-client.bb --source-context tests: bb or script unavailable"))
      available)))

(defn- run-source-context
  "Spawn `bb editor-client.bb --source-context`, feeding `request` on stdin."
  [request]
  (shell/sh "bb" (str editor-client-script) "--source-context" :in (pr-str request)))

(defn- ->request [corpus-case]
  {:source (:source corpus-case)
   :cursor (:cursor corpus-case)
   :production-macros (:production-macros corpus-case)})

(deftest source-context-answers-a-small-source-through-stdin
  (when (force runnable?)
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
  (when (force runnable?)
    (let [fixture (get (corpus/->large-fixtures) :realistic-10k)
          {:keys [exit out err]} (run-source-context (->request fixture))]
      (is (zero? exit) err)
      (is (= (:expected fixture) (edn/read-string out))))))

(deftest source-context-carries-a-hostile-source-unchanged
  (when (force runnable?)
    (let [corpus-case (corpus/->resolved-case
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
          {:keys [exit out err]} (run-source-context (->request corpus-case))]
      (is (zero? exit) err)
      (is (= (:expected corpus-case) (edn/read-string out))))))

(deftest source-context-accepts-an-argv-stress-payload
  ;; ~2 MB would fail in a shell as an argument; on stdin it is a normal request.
  (when (force runnable?)
    (let [fixture (get (corpus/->large-fixtures) :argv-stress)
          {:keys [exit out err]} (run-source-context (->request fixture))]
      (is (zero? exit) err)
      (is (= (:expected fixture) (edn/read-string out))))))

(deftest source-context-refuses-source-in-argv
  (when (force runnable?)
    (let [{:keys [exit err]}
          (shell/sh "bb" (str editor-client-script) "--source-context"
                    "(r/defrule foo [Application] => 1)")]
      (is (not (zero? exit)))
      (is (re-find #"--source-context < request.edn" err)))))

(deftest source-context-reports-an-invalid-cursor
  (when (force runnable?)
    (let [{:keys [exit out err]}
          (run-source-context {:source "(ns my.ns)\n(r/defrule foo [Application] => 1)"
                               :cursor {:line 99 :column 1}
                               :production-macros corpus/default-production-macros})]
      (is (zero? exit) err)
      (is (= {:error :invalid-cursor} (edn/read-string out))))))

(deftest source-context-rejects-malformed-or-non-map-stdin-without-leaking-it
  (when (force runnable?)
    (testing "malformed EDN fails non-zero and quotes neither input nor parser message"
      (let [marker "TOP-SECRET-SOURCE"
            {:keys [exit out err]} (shell/sh "bb" (str editor-client-script) "--source-context"
                                             :in (format "{:source \"%s" marker))]
        (is (not (zero? exit)))
        (is (not-any? #(.contains ^String % marker) [out err]))))
    (testing "empty and scalar stdin are not accepted as request maps"
      (doseq [payload ["" "42"]]
        (let [{:keys [exit out err]} (shell/sh "bb" (str editor-client-script) "--source-context"
                                               :in payload)]
          (is (not (zero? exit)))
          (is (empty? out))
          (is (re-find #"one EDN map" err)))))))

(defn- run-production-position
  "Spawn `bb editor-client.bb --production-position`, feeding `request` on stdin."
  [request]
  (shell/sh "bb" (str editor-client-script) "--production-position" :in (pr-str request)))

(deftest production-position-answers-through-stdin
  (when (force runnable?)
    (testing "finds a nested rule after multibyte text"
      (let [{:keys [exit out err]}
            (run-production-position
             {:source "(ns my.ns)\n(let [s \"😀\"] (r/defrule foo [A] => 1))\n"
              :production "my.ns/foo"
              :production-macros corpus/default-production-macros})]
        (is (zero? exit) err)
        (is (= {:line 2 :column 14} (edn/read-string out)))))
    (testing "finds a target in the 10K-line fixture"
      (let [fixture (get (corpus/->large-fixtures) :realistic-10k)
            {:keys [exit out err]}
            (run-production-position
             {:source (:source fixture)
              :production "big.ns/rule-999"
              :production-macros corpus/default-production-macros})]
        (is (zero? exit) err)
        (is (= {:line 9993 :column 1} (edn/read-string out)))))
    (testing "returns :not-found when absent"
      (let [{:keys [exit out err]}
            (run-production-position
             {:source "(ns my.ns)\n(r/defrule other [A] => 1)"
              :production "my.ns/missing"
              :production-macros corpus/default-production-macros})]
        (is (zero? exit) err)
        (is (= {:error :not-found} (edn/read-string out)))))
    (testing "refuses positional arguments in argv"
      (let [{:keys [exit err]}
            (shell/sh "bb" (str editor-client-script) "--production-position"
                      "(r/defrule foo [A] => 1)")]
        (is (not (zero? exit)))
        (is (re-find #"--production-position < request.edn" err))))))

(defn- run-locate-production
  "Spawn `bb editor-client.bb --locate-production`, feeding `request` on stdin."
  [request]
  (shell/sh "bb" (str editor-client-script) "--locate-production" :in (pr-str request)))

(deftest locate-production-answers-through-stdin
  (when (force runnable?)
    (let [root (io/file "target" "tmp" (format "bb-locate-%d" (System/nanoTime)))
          file (io/file root "repo" "src" "demo_ns" "core.clj")]
      (try
        (.mkdirs (.getParentFile file))
        (spit file "(ns demo-ns.core)\n(let [x \"😀\"] (r/defrule foo [A] => 1))\n")
        (testing "locates the file and returns opening line and code-point column"
          (let [{:keys [exit out err]}
                (run-locate-production
                 {:roots [(.getPath root)]
                  :production "demo-ns.core/foo"
                  :production-macros corpus/default-production-macros})]
            (is (zero? exit) err)
            (is (= {:file (.getPath file) :line 2 :column 14}
                   (edn/read-string out)))))
        (testing "returns :file with :position-error when production is absent"
          (let [{:keys [exit out err]}
                (run-locate-production
                 {:roots [(.getPath root)]
                  :production "demo-ns.core/missing"
                  :production-macros corpus/default-production-macros})]
            (is (zero? exit) err)
            (is (= {:file (.getPath file) :position-error :not-found}
                   (edn/read-string out)))))
        (testing "returns :not-found when no file declares the namespace"
          (let [{:keys [exit out err]}
                (run-locate-production
                 {:roots [(.getPath root)]
                  :production "missing.ns/foo"})]
            (is (zero? exit) err)
            (is (= {:error :not-found} (edn/read-string out)))))
        (testing "refuses positional arguments in argv"
          (let [{:keys [exit err]}
                (shell/sh "bb" (str editor-client-script) "--locate-production" "{:roots []}")]
            (is (not (zero? exit)))
            (is (re-find #"--locate-production < request.edn" err))))
        (finally
          (when (.exists root)
            (doseq [^java.io.File f (reverse (file-seq root))]
              (.delete f))))))))
