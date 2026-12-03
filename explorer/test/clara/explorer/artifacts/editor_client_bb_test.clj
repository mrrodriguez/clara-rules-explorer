(ns clara.explorer.artifacts.editor-client-bb-test
  "`bin/editor-client.bb` against the checked-in `rules-annos/` example registry.

  The script is the babashka twin of `clara.explorer.server.client/navigate` over a registry
  selection. It composes the selected units on the fly (`shared.selection` → `shared.compose` →
  `shared.rehydrate`) and answers `clara.explorer.server.navigate` — the same pure namespaces the JVM client
  delegates to — so the two runtimes cannot drift on the navigation body. What that sharing does
  not cover is the bb-side IO and composition wiring: whether the script reads the right parts,
  composes the same analysis the JVM `compose/->composed-analysis` builds, and reaches the same
  producer/consumer closures the `inspect-artifacts.bb` `producers`/`consumers` subcommands
  report. That is what these pin.

  Skipped, loudly, when `bb` is not installed: the script is developer tooling and its absence
  should not fail a build."
  (:require
   [clara.explorer.artifacts.compose :as compose]
   [clara.explorer.artifacts.layout :as layout]
   [clara.explorer.artifacts.registry :as registry]
   [clara.explorer.artifacts.rehydrate :as rehydrate]
   [clara.explorer.artifacts.store :as store]
   [clara.explorer.edn-io :as edn-io]
   [clara.explorer.server.cache :as cache]
   [clara.explorer.server.client :as client]
   ;; Loaded only so fq record/class tokens resolve on the JVM side of the provenance parity
   ;; checks; the composed analysis still comes from the persisted selection on disk.
   [clara.explorer.test.rules.loan-app-rules]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.walk :as walk]))

(set! *warn-on-reflection* true)

(def ^:private editor-client-script
  "Resolved off the `server/` dir, which is the cwd the test runner runs in."
  (io/file "bin" "editor-client.bb"))

(def ^:private inspect-artifacts-script
  (io/file "bin" "inspect-artifacts.bb"))

(defn- runnable?
  "Both halves have to be there: `bb` on PATH, and the scripts where the JVM side
  expects them."
  []
  (and (.isFile ^java.io.File editor-client-script)
       (.isFile ^java.io.File inspect-artifacts-script)
       (try (zero? (:exit (shell/sh "bb" "--version")))
            (catch java.io.IOException _ false))))

(defn- registry-root []
  (-> (io/resource "rules-annos/loan-app-ruleset/rules-inspect-manifest.edn")
      .getPath
      io/file
      .getParentFile
      .getParentFile
      .getPath))

(defn- composed-unit-dir []
  (io/file (registry-root) "_compose" "loan-app-plus-disposition"))

(def ^:private selection
  {:root (registry-root)
   :units [{:repo "loan-app-ruleset"}
           {:repo "loan-disposition-ruleset"}]})

(def ^:private app-approved
  "clara.explorer.test.rules.loan-app-rules/app-outcome-approved?")

(def ^:private notice-approved
  "clara.explorer.test.rules.loan-outcome-notices/notice-approved-app")

(def ^:private keyword-outcome
  ":loan-app/application-outcome")

(def ^:private outcome-record
  "clara.explorer.test.rules.loan_app_rules.ApplicationOutcome")

(def ^:private application-type
  "clara.explorer.test.rules.loan_app_facts.Application")

(def ^:private document-check-type
  "clara.explorer.test.rules.loan_app_facts.DocumentCheck")

(def ^:private app-denied
  "clara.explorer.test.rules.loan-app-rules/app-outcome-denied?")

(defn- jvm-composed
  "The JVM composed + rehydrated analysis over `sel` (default: the two-unit
  selection) — the same value the server's `:registry` mode serves."
  ([]
   (jvm-composed selection))
  ([sel]
   (let [reg (registry/->registry {:root (:root sel)
                                   :units (:units sel)})]
     (rehydrate/rehydrate-analysis
      (compose/->composed-analysis reg (:units sel))))))

(defn- bb-navigate
  "The script's EDN answer for one navigate input over `sel` (default: the two-unit selection)."
  ([input]
   (bb-navigate selection input))
  ([sel input]
   (let [{:keys [exit out err]}
         (shell/sh "bb" (str editor-client-script) (pr-str sel) (pr-str input))]
     (is (zero? exit) (format "editor-client.bb exited %d: %s" exit err))
     (edn/read-string out))))

(defn- bb-provenance
  "The script's `--provenance` EDN answer for one provenance input over `sel`."
  [sel input]
  (let [{:keys [exit out err]}
        (shell/sh "bb" (str editor-client-script)
                  "--provenance" (pr-str sel) (pr-str input))]
    (is (zero? exit) (str "editor-client.bb --provenance exited " exit ": " err))
    (edn/read-string out)))

(defn- strip-sources
  "`answer` with every production `:source` removed: bb always reports `{:var? false}`, and the
  JVM sources depend on whether the rule namespaces happen to be loaded."
  [answer]
  (walk/postwalk (fn [x]
                   (if (and (map? x) (contains? x :source)) (dissoc x :source) x))
                 answer))

(defn- with-jvm-registry
  "Call `operation` with the JVM client registered over `sel`, returning its answer with sources
  stripped for comparison with bb."
  [sel operation]
  (client/register! {:state-atom (atom {:rulebase-analysis (jvm-composed sel)})
                     :cache (cache/->cache)})
  (try
    (strip-sources (operation))
    (finally
      (client/register! nil))))

(defn- jvm-navigate
  "The JVM registry-mode answer over `sel` for one navigate input, sources stripped."
  [sel input]
  (with-jvm-registry sel #(client/navigate input)))

(defn- jvm-provenance
  "The JVM registry-mode answer over `sel` for one provenance input, sources stripped."
  [sel input]
  (with-jvm-registry sel #(client/fact-type-provenance input)))

(defn- count-nodes
  [node]
  (inc (reduce + 0 (map count-nodes (:children node)))))

(def ^:private caller-ns "clara.explorer.test.rules.loan-app-rules")

(defn- ->provenance-input
  "A cursor provenance input. `:caller-ns` is ignored by the bb runtime (tokens arrive fq) and
  lets the JVM side `ns-resolve` a fq class token."
  [token direction depth]
  {:node {:kind :cursor :input {:token token :caller-ns caller-ns}}
   :direction direction
   :depth depth
   :ancestors []})

(defn- run-inspect
  "The `inspect-artifacts.bb` stdout for one subcommand over the composed unit."
  [& args]
  (let [{:keys [exit out err]}
        (apply shell/sh "bb" (str inspect-artifacts-script) (str (composed-unit-dir)) args)]
    (is (zero? exit) (str "inspect-artifacts.bb exited " exit ": " err))
    out))

(deftest editor-client-dispatch-usage-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (do
      (testing "no arguments: the unflagged usage, non-zero exit"
        (let [{:keys [exit err]} (shell/sh "bb" (str editor-client-script))]
          (is (not (zero? exit)))
          (is (str/includes? err "usage: bb editor-client.bb '<selection-edn>' '<navigate-input-edn>'")
              err)))

      (testing "--list-units without a root: its own usage, non-zero exit"
        (let [{:keys [exit err]} (shell/sh "bb" (str editor-client-script) "--list-units")]
          (is (not (zero? exit)))
          (is (str/includes? err "usage: bb editor-client.bb --list-units '<registry-root>'")
              err)))

      (testing "--provenance without its input: its own usage, non-zero exit"
        (let [{:keys [exit err]} (shell/sh "bb" (str editor-client-script)
                                           "--provenance" (pr-str selection))]
          (is (not (zero? exit)))
          (is (str/includes? err "usage: bb editor-client.bb --provenance")
              err))))))

(deftest editor-client-lists-unit-repos-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [{:keys [exit out err]}
          (shell/sh "bb" (str editor-client-script) "--list-units" (registry-root))]
      (is (zero? exit) (str "editor-client.bb --list-units exited " exit ": " err))
      (is (= [{:key "_compose/loan-app-plus-disposition"
               :entry "{:repo \"_compose/loan-app-plus-disposition\"}"}
              {:key "loan-app-ruleset"
               :entry "{:repo \"loan-app-ruleset\"}"}
              {:key "loan-disposition-ruleset"
               :entry "{:repo \"loan-disposition-ruleset\"}"}
              {:key "loan-disposition-ruleset@ref=feature%2Fnew-tax"
               :entry "{:repo \"loan-disposition-ruleset\", :variant [[:ref \"feature/new-tax\"]]}"}]
             (edn/read-string out))))))

(deftest editor-client-composes-multi-unit-selection-and-matches-rehydrate-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [composed (jvm-composed)
          jvm-producers (set (map :name (get-in composed [:fact-types keyword-outcome
                                                          :inserted-by-rules])))
          jvm-consumers (set (map :name (concat (get-in composed [:fact-types keyword-outcome
                                                                  :used-by-rules])
                                                (get-in composed [:fact-types keyword-outcome
                                                                  :used-by-queries]))))
          producer-answer (bb-navigate {:production nil :side :lhs :token keyword-outcome})
          consumer-answer (bb-navigate {:production nil :side :rhs :token keyword-outcome})]
      (testing "the bb producer closure agrees with the JVM rehydrated composition"
        (is (not (contains? producer-answer :error)) producer-answer)
        (is (= jvm-producers (set (map :name (:targets producer-answer))))))
      (testing "the bb consumer closure agrees with the JVM rehydrated composition"
        (is (not (contains? consumer-answer :error)) consumer-answer)
        (is (= jvm-consumers (set (map :name (:targets consumer-answer))))))
      (testing "the cross-unit producer edge is visible from the downstream unit"
        (let [scoped (bb-navigate {:production notice-approved
                                   :side :lhs
                                   :token keyword-outcome})]
          (is (not (contains? scoped :error)) scoped)
          (is (contains? (set (map :name (:targets scoped))) app-approved))))
      (testing "the bb producer answer agrees with the `producers` subcommand"
        (let [out (run-inspect "producers" keyword-outcome)]
          (doseq [p (map :name (:targets producer-answer))]
            (is (str/includes? out p)))))
      (testing "the bb consumer answer agrees with the `consumers` subcommand"
        (let [out (run-inspect "consumers" keyword-outcome)]
          (doseq [c (map :name (:targets consumer-answer))]
            (is (str/includes? out c))))))))

(deftest editor-client-single-unit-resolves-record-ctor-token-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [single-selection {:root (registry-root)
                            :units [{:repo "loan-app-ruleset"}]}
          ctor-token "clara.explorer.test.rules.loan_app_rules/->ApplicationOutcome"
          input {:production app-approved
                 :side :rhs
                 :token ctor-token}
          {:keys [exit out err]}
          (shell/sh "bb" (str editor-client-script)
                    (pr-str single-selection) (pr-str input))
          answer (edn/read-string out)]
      (is (zero? exit) (str "editor-client.bb exited " exit ": " err))
      (testing "a record-ctor token normalizes to its class type and finds consumers"
        (is (not (contains? answer :error)) answer)
        (is (= "clara.explorer.test.rules.loan_app_rules.ApplicationOutcome"
               (:type answer)))
        (is (contains? (set (map :name (:targets answer)))
                       "clara.explorer.test.rules.loan-app-rules/app-outcome-denied?"))))))

(deftest editor-client-raw-tuple-token-is-unresolved-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (testing "a raw tuple still carrying `::` is unresolved, never a bb-namespace type"
      (let [answer (bb-navigate {:production nil :side :lhs :token "[:previous ::thing]"})]
        (is (contains? answer :error) answer)
        (is (not (contains? answer :type)) answer)))))

;; ---------------------------------------------------------------------------
;; Resolved tuple token parity, over an isolated temporary registry
;; ---------------------------------------------------------------------------

(def ^:private tuple-type "[:previous :tuple.example/thing]")

(defn- ->tuple-analysis
  "A minimal slim analysis whose tuple fact type has one producer and one consumer. Persisting this
  to an isolated root exercises the real artifact/compose path without changing `rules-annos`."
  []
  {:rules {"tuple.example/produce" {:name "tuple.example/produce"
                                    :ns "tuple.example"
                                    :lhs-types []
                                    :insert-types [tuple-type]
                                    :retract-types []}
           "tuple.example/consume" {:name "tuple.example/consume"
                                    :ns "tuple.example"
                                    :lhs-types [tuple-type]
                                    :insert-types []
                                    :retract-types []}}
   :queries {}
   :fact-types {tuple-type {:name tuple-type :ns nil :ancestors []}}
   :dep-graph {}
   :unresolved []
   :slim {:written-by 'clara.explorer.artifacts.slim/slim-rulebase-analysis
          :dropped #{}
          :unknown-fact-types #{}}})

(defn- create-temp-registry-root
  "A unique temporary registry root under the project's `target/` directory."
  []
  (let [target (io/file "target" "editor-client-tuple-test")]
    (.mkdirs target)
    (str (java.nio.file.Files/createTempDirectory
          (.toPath target)
          "registry-"
          (into-array java.nio.file.attribute.FileAttribute [])))))

(defn- delete-tree
  "Delete ROOT recursively, tolerating files already removed."
  [root]
  (doseq [file (reverse (file-seq (io/file root)))]
    (io/delete-file file true)))

(defn- write-tuple-registry!
  "Write one complete tuple-bearing unit under ROOT and return its one-unit selection."
  [root]
  (let [dir (io/file root "tuple-ruleset")
        manifest-file (io/file dir (:manifest layout/artifact-files))]
    (io/make-parents manifest-file)
    (edn-io/write-edn-file!
     manifest-file
     {:repo "tuple-ruleset"
      :generated-by "editor-client-bb-test"
      :created "2025-01-01"
      :analysis-run {:layer-ids store/layer-artifacts}
      :history [{:date "2025-01-01" :change "tuple parity fixture"}]})
    (store/write-analysis-parts! {:dir (str dir)} (->tuple-analysis))
    {:root root :units [{:repo "tuple-ruleset"}]}))

(deftest editor-client-resolved-tuple-matches-jvm-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [root (create-temp-registry-root)]
      (try
        (let [sel (write-tuple-registry! root)]
          (doseq [side [:lhs :rhs]]
            (testing (format "an editor-resolved tuple finds its %ss over bb, exactly as on the JVM"
                             (if (= :lhs side) "producer" "consumer"))
              (let [input {:production nil :side side :token tuple-type}
                    bb-answer (strip-sources (bb-navigate sel input))]
                (is (not (contains? bb-answer :error)) bb-answer)
                (is (seq (:targets bb-answer)) bb-answer)
                (is (= (jvm-navigate sel input) bb-answer)))))
          (doseq [direction [:producer :consumer]]
            (testing (format "an editor-resolved tuple roots %s provenance over bb, exactly as on the JVM"
                             (name direction))
              (let [input {:node {:kind :cursor :input {:token tuple-type}}
                           :direction direction
                           :depth 0
                           :ancestors []}
                    bb-answer (strip-sources (bb-provenance sel input))]
                (is (not (contains? bb-answer :error)) bb-answer)
                (is (seq (get-in bb-answer [:node :children])) bb-answer)
                (is (= (jvm-provenance sel input) bb-answer))))))
        (finally
          (delete-tree root))))))

(deftest editor-client-variant-unit-matches-mainline-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [mainline {:root (registry-root) :units [{:repo "loan-disposition-ruleset"}]}
          variant {:root (registry-root)
                   :units [{:repo "loan-disposition-ruleset" :variant [[:ref "feature/new-tax"]]}]}
          input {:production nil :side :rhs :token keyword-outcome}
          run (fn [selection]
                (let [{:keys [exit out err]}
                      (shell/sh "bb" (str editor-client-script)
                                (pr-str selection) (pr-str input))]
                  (is (zero? exit) (str "editor-client.bb exited " exit ": " err))
                  (edn/read-string out)))]
      (testing "a variant unit is read from _variants/<repo>/<variant path> and answers like the mainline"
        (let [mainline-answer (run mainline)
              variant-answer (run variant)]
          (is (not (contains? variant-answer :error)) variant-answer)
          (is (= (set (map :name (:targets mainline-answer)))
                 (set (map :name (:targets variant-answer))))))))))

;; ---------------------------------------------------------------------------
;; Fact type provenance parity
;; ---------------------------------------------------------------------------

(deftest editor-client-provenance-matches-jvm-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [inputs [{:label "producer on the keyword"
                   :input (->provenance-input keyword-outcome :producer 0)}
                  {:label "consumer on the record"
                   :input (->provenance-input outcome-record :consumer 0)}
                  {:label "fact type with no producer"
                   :input (->provenance-input application-type :producer 0)}
                  {:label "retract-only production one level down"
                   :input (->provenance-input document-check-type :consumer 1)}
                  {:label "production root and its self-loop"
                   :input {:node {:kind :production :name app-denied}
                           :direction :producer
                           :depth 0
                           :ancestors []}}]]
      (doseq [{:keys [label input]} inputs]
        (testing label
          (is (= (jvm-provenance selection input)
                 (strip-sources (bb-provenance selection input)))))))))

(deftest editor-client-provenance-variant-unit-matches-mainline-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [mainline {:root (registry-root)
                    :units [{:repo "loan-disposition-ruleset"}]}
          variant {:root (registry-root)
                   :units [{:repo "loan-disposition-ruleset"
                            :variant [[:ref "feature/new-tax"]]}]}
          input (->provenance-input keyword-outcome :consumer 0)
          mainline-answer (bb-provenance mainline input)
          variant-answer (bb-provenance variant input)
          production-names (fn [answer]
                             (into #{} (map :name) (get-in answer [:node :children])))]
      (is (not (contains? mainline-answer :error)) mainline-answer)
      (is (not (contains? variant-answer :error)) variant-answer)
      (is (seq (production-names mainline-answer)) "the root layer is not empty")
      (testing "a variant unit is read from _variants/<repo>/<variant path> and answers like the mainline"
        (is (= (production-names mainline-answer) (production-names variant-answer)))))))

(deftest editor-client-provenance-full-depth-guard-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [input (->provenance-input outcome-record :consumer :full)
          bb-answer (strip-sources (bb-provenance selection input))
          jvm-answer (jvm-provenance selection input)
          nodes (count-nodes (:node bb-answer))]
      (testing "the full consumer tree terminates and matches the JVM answer exactly"
        (is (not (contains? bb-answer :error)) bb-answer)
        (is (< 1 nodes 50) (format "the checked-in selection answers %s nodes" nodes))
        (is (= jvm-answer bb-answer))))))

;; ---------------------------------------------------------------------------
;; Static token resolution (REPL-free navigation)
;; ---------------------------------------------------------------------------

(def ^:private static-ns-form
  "(ns clara.explorer.test.rules.loan-app-rules
     (:require [clara.explorer.test.rules.loan-doc-rules])
     (:import (clara.explorer.test.rules.loan_app_facts DocumentCheck)))")

(def ^:private unloaded-caller
  "A caller namespace that is not loaded in either runtime, so only `:ns-form`
  can answer."
  "not.loaded.on.the.jvm")

(deftest editor-client-static-resolution-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (doseq [{:keys [label token qualified-token]}
            [{:label "an imported class"
              :token "DocumentCheck"
              :qualified-token document-check-type}
             {:label "a same-namespace record constructor"
              :token "map->ApplicationOutcome"
              :qualified-token outcome-record}]]
      (testing label
        (let [qualified {:production nil :side :lhs
                         :token qualified-token
                         :caller-ns caller-ns}
              static {:production nil :side :lhs
                      :token token
                      :caller-ns unloaded-caller
                      :ns-form static-ns-form}]
          (is (= (jvm-navigate selection qualified)
                 (strip-sources (bb-navigate selection static)))
              "bb over the composed registry answers like JVM registry mode")
          (is (= (jvm-navigate selection qualified)
                 (jvm-navigate selection static))
              "the JVM's unloaded-namespace fallback answers like the loaded path")
          (is (= (strip-sources (bb-navigate selection qualified))
                 (strip-sources (bb-navigate selection static)))
              "bb itself resolves the raw token to the same type"))))))

(deftest editor-client-static-resolution-auto-keyword-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [alias-ns-form
          "(ns clara.explorer.test.rules.loan-doc-rules
             (:require [loan-doc-rules :as ld]))"
          qualified {:production nil :side :lhs
                     :token ":loan-doc-rules/document-check-input"}
          static {:production nil :side :lhs
                  :token "::ld/document-check-input"
                  :caller-ns unloaded-caller
                  :ns-form alias-ns-form}
          provenance (fn [input]
                       {:node {:kind :cursor :input input}
                        :direction :producer
                        :depth 0
                        :ancestors []})]
      (testing "`::alias/kw` expands through the ns form's alias, identically in bb and on the JVM"
        (is (= (jvm-navigate selection qualified)
               (strip-sources (bb-navigate selection static))))
        (is (= (jvm-navigate selection qualified) (jvm-navigate selection static))))
      (testing "provenance takes the same path"
        (is (= (jvm-provenance selection (provenance qualified))
               (strip-sources (bb-provenance selection (provenance static))))
            "the bb answer is not from a REPL: the token needed static resolution")
        (is (= (jvm-provenance selection (provenance qualified))
               (jvm-provenance selection (provenance static))))))))

(deftest editor-client-static-resolution-local-and-aliased-loan-auto-keyword-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [single-selection {:root (registry-root)
                            :units [{:repo "loan-app-ruleset"}]}
          loan-doc-ns "clara.explorer.test.rules.loan-doc-rules"
          loan-app-ns "clara.explorer.test.rules.loan-app-rules"
          loan-doc-ns-form "(ns clara.explorer.test.rules.loan-doc-rules)"
          loan-app-ns-form "(ns clara.explorer.test.rules.loan-app-rules
                              (:require [clara.explorer.test.rules.loan-doc-rules :as ldr]))"
          producer (str loan-doc-ns "/summarize-doc-verification")
          consumer (str loan-doc-ns "/record-doc-verification-summary")
          query (str loan-app-ns "/find-doc-verification-summary")
          fq-type (str ":" loan-doc-ns "/doc-verification-summary")]
      (testing "same-ns local `::` keyword on LHS resolves to its producer, bb = JVM"
        (let [qualified {:production consumer :side :lhs :token fq-type}
              static {:production consumer
                      :side :lhs
                      :caller-ns unloaded-caller
                      :ns-form loan-doc-ns-form
                      :token "::doc-verification-summary"}
              bb-answer (strip-sources (bb-navigate single-selection static))]
          (is (= :producer (:direction bb-answer)) bb-answer)
          (is (= fq-type (:type bb-answer)))
          (is (= [producer] (mapv :name (:targets bb-answer))))
          (is (= (jvm-navigate single-selection qualified) bb-answer))
          (is (= (jvm-navigate single-selection qualified)
                 (jvm-navigate single-selection static)))))
      (testing "same-ns local `::` keyword on RHS resolves to its consumers, bb = JVM"
        (let [qualified {:production producer :side :rhs :token fq-type}
              static {:production producer
                      :side :rhs
                      :caller-ns unloaded-caller
                      :ns-form loan-doc-ns-form
                      :token "::doc-verification-summary"}
              bb-answer (strip-sources (bb-navigate single-selection static))]
          (is (= :consumer (:direction bb-answer)) bb-answer)
          (is (= fq-type (:type bb-answer)))
          (is (= [query consumer] (mapv :name (:targets bb-answer))))
          (is (= (jvm-navigate single-selection qualified) bb-answer))
          (is (= (jvm-navigate single-selection qualified)
                 (jvm-navigate single-selection static)))))
      (testing "cross-ns aliased `::ldr/` keyword on query LHS resolves to its producer, bb = JVM"
        (let [qualified {:production query :side :lhs :token fq-type}
              static {:production query
                      :side :lhs
                      :caller-ns unloaded-caller
                      :ns-form loan-app-ns-form
                      :token "::ldr/doc-verification-summary"}
              bb-answer (strip-sources (bb-navigate single-selection static))]
          (is (= :producer (:direction bb-answer)) bb-answer)
          (is (= fq-type (:type bb-answer)))
          (is (= [producer] (mapv :name (:targets bb-answer))))
          (is (= (jvm-navigate single-selection qualified) bb-answer))
          (is (= (jvm-navigate single-selection qualified)
                 (jvm-navigate single-selection static))))))))

(deftest editor-client-static-resolution-alias-constructor-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [alias-ns-form
          "(ns clara.explorer.test.rules.loan-doc-rules
             (:require [clara.explorer.test.rules.loan-app-facts :as laf]))"
          qualified {:production nil :side :lhs
                     :token "clara.explorer.test.rules.loan-app-facts/map->AllGivenDocuments"
                     :caller-ns caller-ns}
          static {:production nil :side :lhs
                  :token "laf/map->AllGivenDocuments"
                  :caller-ns unloaded-caller
                  :ns-form alias-ns-form}]
      (testing "an alias-qualified constructor resolves through the ns form's alias, not as a namespace"
        (is (= (jvm-navigate selection qualified)
               (strip-sources (bb-navigate selection static)))
            "bb reads `laf` as a namespace unless the ns form's alias wins")
        (is (= (jvm-navigate selection qualified)
               (jvm-navigate selection static))))
      (testing "provenance takes the same path"
        (let [provenance-input (fn [input]
                                 {:node {:kind :cursor :input input}
                                  :direction :producer
                                  :depth 0
                                  :ancestors []})]
          (is (= (jvm-provenance selection (provenance-input qualified))
                 (strip-sources (bb-provenance selection (provenance-input static)))))
          (is (= (jvm-provenance selection (provenance-input qualified))
                 (jvm-provenance selection (provenance-input static)))))))))

(deftest editor-client-static-tuple-resolution-test
  (if-not (runnable?)
    (println "SKIPPING editor-client-bb-test — babashka is not on PATH, or a script moved")
    (let [root (create-temp-registry-root)
          tuple-ns-form "(ns tuple.example)"]
      (try
        (let [sel (write-tuple-registry! root)
              static-input (fn [side]
                             {:production nil :side side
                              :token "[:previous ::thing]"
                              :caller-ns unloaded-caller
                              :ns-form tuple-ns-form})]
          (doseq [side [:lhs :rhs]]
            (testing (format "a `::` tuple token resolves from the ns form and finds its %ss, bb = JVM"
                             (if (= :lhs side) "producer" "consumer"))
              (let [qualified {:production nil :side side :token tuple-type}
                    bb-answer (strip-sources (bb-navigate sel (static-input side)))]
                (is (not (contains? bb-answer :error)) bb-answer)
                (is (= (jvm-navigate sel qualified) bb-answer))
                (is (= (jvm-navigate sel qualified) (jvm-navigate sel (static-input side)))))))
          (doseq [direction [:producer :consumer]]
            (testing (format "the same `::` tuple token roots %s provenance, bb = JVM"
                             (name direction))
              (let [qualified (->provenance-input tuple-type direction 0)
                    static (update-in qualified [:node :input]
                                      merge {:token "[:previous ::thing]"
                                             :caller-ns unloaded-caller
                                             :ns-form tuple-ns-form})
                    bb-answer (strip-sources (bb-provenance sel static))]
                (is (not (contains? bb-answer :error)) bb-answer)
                (is (seq (get-in bb-answer [:node :children])) bb-answer)
                (is (= (jvm-provenance sel qualified) bb-answer))
                (is (= (jvm-provenance sel qualified) (jvm-provenance sel static)))))))
        (finally
          (delete-tree root))))))
