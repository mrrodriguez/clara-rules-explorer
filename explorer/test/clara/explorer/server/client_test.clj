(ns clara.explorer.server.client-test
  (:require [clara.rules :as r]
            [clara.explorer.server.cache :as cache]
            [clara.explorer.server.client :as client]
            [clara.explorer.server.navigate :as navigate]
            [clara.explorer.server.serve :as server]
            [clara.explorer.server.source-context :as source-context]
            [clara.explorer.server.source-locate :as source-locate]
            [clara.explorer.analyze :as analyze]
            [clara.explorer.annotation-fixtures :as fixtures]
            [clara.explorer.annotations.merge :as ann.merge]
            [clara.explorer.analyze.ctor :as ctor]
            [clara.explorer.test.rules.analyze-test-rules]
            [clara.explorer.test.rules.loan-app-rules]
            [clara.explorer.test.rules.loan-doc-rules]
            [clara.explorer.test.rules.loan-hierarchy-rules :as lhr]
            [clara.explorer.server.tokens :as tokens]
            [clara.explorer.server.token-scan-fixtures :as scan-fixtures]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.tools.logging :as log]
            [clojure.tools.logging.impl :as log-impl]
            [schema.test :as st]))

(use-fixtures :once st/validate-schemas)

(def ^:private rules-prefix "clara.explorer.test.rules")
(def ^:private loan-app "clara.explorer.test.rules.loan-app-rules")
(def ^:private atr "clara.explorer.test.rules.analyze-test-rules")

;; ---------------------------------------------------------------------------
;; System helpers — the client only needs :state-atom and :cache; no Jetty.
;; ---------------------------------------------------------------------------

(defn- ->system [session annotations]
  ;; Bare annotations + :analyze-cache make the state schema-valid (ServerState),
  ;; so `server/swap-session!` / `reload-annotations!` also accept it.
  {:state-atom (atom {:session session
                      :annotations (ann.merge/->bare-annotations annotations)
                      :analyze-cache {}})
   :cache (cache/->cache)})

(defn- register! [session annotations]
  (client/register! (->system session annotations)))

;; ---------------------------------------------------------------------------
;; Fixtures (computed once per namespace load)
;; ---------------------------------------------------------------------------

(def ^:private loan-app-session
  (r/mk-session 'clara.explorer.test.rules.loan-doc-rules
                'clara.explorer.test.rules.loan-app-rules))

(def ^:private loan-app-annotations
  (fixtures/loan-doc-merged-annotations loan-app-session))

;; analyze-test-rules + loan-doc-rules: DocumentCheck is retracted by the
;; edge-case rules and consumed by loan-doc-rules, so retract coupling and
;; global-consumer paths have real targets.
(def ^:private combined-session
  (r/mk-session 'clara.explorer.test.rules.analyze-test-rules
                'clara.explorer.test.rules.loan-doc-rules))

(def ^:private combined-analysis
  (analyze/->rule-source-analysis
   {:session-or-rulebase combined-session
    :include-ns-prefixes [rules-prefix]}))

(def ^:private combined-annotations
  (analyze/->annotations-from-rule-source-analysis
   {:rule-source-analysis combined-analysis
    :session-or-rulebase combined-session}))

(def ^:private hierarchy-session
  (r/mk-session 'clara.explorer.test.rules.loan-hierarchy-rules
                :fact-type-fn lhr/fact-type-fn))

(def ^:private hierarchy-annotations
  (ann.merge/merge-layers [(ann.merge/->props-layer hierarchy-session)]))

;; ---------------------------------------------------------------------------
;; Producer path (LHS)
;; ---------------------------------------------------------------------------

(deftest test-producer-single-target
  (register! loan-app-session loan-app-annotations)
  (let [result (client/navigate {:production (str loan-app "/app-outcome-approved?")
                                 :side :lhs
                                 :token "DocumentCheck"})]
    (is (= :producer (:direction result)))
    (is (= "clara.explorer.test.rules.loan_app_facts.DocumentCheck"
           (:type result)))
    (is (= ["clara.explorer.test.rules.loan-doc-rules/app-has-all-required-docs"]
           (mapv :name (:targets result))))
    (let [target (first (:targets result))]
      (is (= "rule" (:type target)))
      (is (= :insert (:via target)))
      (is (not (contains? target :unit))
          "a live session has no unit identity; only a composed selection tags one")
      (is (true? (:var? (:source target))))
      (is (str/ends-with? (:file (:source target)) "loan_doc_rules.clj")))))

(deftest test-producer-zero-targets-errors
  (register! loan-app-session loan-app-annotations)
  (let [result (client/navigate {:production (str loan-app "/app-outcome-pending?")
                                 :side :lhs
                                 :token "Application"})]
    (is (str/includes? (:error result) "no producer of"))
    (is (str/includes? (:error result)
                       "clara.explorer.test.rules.loan_app_facts.Application"))
    (is (str/includes? (:error result)
                       (str loan-app "/app-outcome-pending?")))))

(deftest test-producer-auto-resolved-keyword
  (register! hierarchy-session hierarchy-annotations)
  (let [result (client/navigate
                {:production "clara.explorer.test.rules.loan-hierarchy-rules/review-supporting-document"
                 :side :lhs
                 :token "::supporting-document"})]
    (is (= :producer (:direction result)))
    (is (= ":clara.explorer.test.rules.loan-hierarchy-rules/supporting-document"
           (:type result)))
    (is (= ["clara.explorer.test.rules.loan-hierarchy-rules/insert-income-document"]
           (mapv :name (:targets result))))))

(deftest test-unloaded-caller-namespace-resolves-from-the-ns-form
  (register! hierarchy-session hierarchy-annotations)
  (let [hierarchy-ns "clara.explorer.test.rules.loan-hierarchy-rules"
        loaded {:production (str hierarchy-ns "/review-supporting-document")
                :side :lhs
                :caller-ns hierarchy-ns
                :token "::supporting-document"}
        static (assoc loaded
                      :caller-ns "not.loaded.anywhere"
                      :ns-form (format "(ns %s)" hierarchy-ns))]
    (testing "a namespace the JVM never loaded still resolves, from the ns form text"
      (is (= (client/navigate loaded) (client/navigate static))))
    (testing "without the ns form the same query cannot resolve, so the fallback is what answered"
      (is (contains? (client/navigate (dissoc static :ns-form)) :error)))
    (testing "provenance takes the same path"
      (let [provenance (fn [input]
                         (client/fact-type-provenance
                          {:node {:kind :cursor :input input}
                           :direction :producer
                           :depth 0
                           :ancestors []}))]
        (is (= (provenance loaded) (provenance static)))))))

;; ---------------------------------------------------------------------------
;; Consumer path (RHS)
;; ---------------------------------------------------------------------------

(deftest test-consumer-multi-target-deterministic-ordering
  (register! loan-app-session loan-app-annotations)
  (let [result (client/navigate {:production (str loan-app "/app-outcome-approved?")
                                 :side :rhs
                                 :token "map->ApplicationOutcome"})]
    (is (= :consumer (:direction result)))
    (is (= "clara.explorer.test.rules.loan_app_rules.ApplicationOutcome"
           (:type result)))
    (let [names (mapv :name (:targets result))]
      (is (= (sort names) names) "targets sorted by fq name")
      (is (contains? (set names)
                     "clara.explorer.test.rules.loan-app-rules/app-outcome-denied?"))
      (is (contains? (set names)
                     "clara.explorer.test.rules.loan-app-rules/find-app-outcome"))
      (is (< 1 (count names)) "multi-target case"))))

(deftest test-consumer-retract-via-flag
  (register! combined-session combined-annotations)
  (let [result (client/navigate {:production (str atr "/rule-retract-java-dot")
                                 :side :rhs
                                 :token "DocumentCheck."})]
    (is (= :consumer (:direction result)))
    (is (seq (:targets result)))
    (is (every? #(= :retract (:via %)) (:targets result)))))

(deftest test-consumer-java-ctor-tokens
  (register! combined-session combined-annotations)
  (doseq [token ["DocumentCheck." "DocumentCheck/new"]]
    (testing (str "token " token)
      (let [result (client/navigate {:production (str atr "/rule-java-constructor-dot")
                                     :side :rhs
                                     :token token})]
        (is (= :consumer (:direction result)))
        (is (= "clara.explorer.test.rules.loan_app_facts.DocumentCheck"
               (:type result)))
        (is (seq (:targets result)))))))

;; ---------------------------------------------------------------------------
;; Global path (outside a defrule/defquery)
;; ---------------------------------------------------------------------------

(deftest test-global-consumers-callsite-linked-ctor
  (register! combined-session combined-annotations)
  (let [result (client/navigate {:production nil
                                 :caller-ns atr
                                 :token "laf/map->DocumentCheck"})]
    (is (= :type (:direction result)))
    (is (nil? (:production result)))
    (is (= "clara.explorer.test.rules.loan_app_facts.DocumentCheck"
           (:type result)))
    (is (seq (:targets result)))
    (is (contains? (set (map :name (:targets result)))
                   "clara.explorer.test.rules.loan-doc-rules/find-document-check"))))

(deftest test-global-unresolvable-token-errors
  (register! combined-session combined-annotations)
  (let [result (client/navigate {:production nil
                                 :caller-ns atr
                                 :token "map->DocumentCheck"})]
    ;; Unqualified "map->DocumentCheck" is not resolvable in analyze-test-rules
    ;; (the helper uses the laf/ alias), so no fact type is found.
    (is (str/includes? (:error result) "no fact type found"))))

(deftest test-global-unknown-keyword-token-errors
  (register! combined-session combined-annotations)
  ;; A keyword token resolves to a kind-explicit name with no ns-resolve, so
  ;; the global path's candidates must still be a set — an unknown keyword must
  ;; reach the clean "no fact type found" error, not a set/intersection cast.
  (let [result (client/navigate {:production nil
                                 :caller-ns atr
                                 :token ":no/such-type"})]
    (is (str/includes? (:error result) "no fact type found"))))

;; ---------------------------------------------------------------------------
;; Error paths
;; ---------------------------------------------------------------------------

(deftest test-query-has-no-rhs
  (register! loan-app-session loan-app-annotations)
  (let [result (client/navigate {:production (str loan-app "/find-app-outcome")
                                 :side :rhs
                                 :token "ApplicationOutcome"})]
    (is (str/includes? (:error result) "queries have no RHS"))))

(deftest test-unknown-production-errors
  (register! loan-app-session loan-app-annotations)
  (let [result (client/navigate {:production (str loan-app "/no-such-rule")
                                 :side :lhs
                                 :token "Application"})]
    (is (str/includes? (:error result) "no production named"))))

(deftest test-no-system-registered-errors
  (with-redefs [client/get-current-system (constantly nil)]
    (is (= {:error "no explorer system registered"}
           (client/navigate {:production (str loan-app "/find-app-outcome")
                             :side :lhs
                             :token "Application"})))))

;; ---------------------------------------------------------------------------
;; get-production-source
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scoped navigation answers from the global closure minus self (the dep-graph
;; carries no self-edges). app-outcome-denied? both consumes and produces
;; ApplicationOutcome, so it pins both directions excluding the querying
;; production itself.
;; ---------------------------------------------------------------------------

(deftest test-scoped-navigation-excludes-self
  (register! loan-app-session loan-app-annotations)
  (let [denied? (str loan-app "/app-outcome-denied?")]
    (testing "LHS"
      (let [result (client/navigate {:production denied?
                                     :side :lhs
                                     :token "map->ApplicationOutcome"})]
        (is (= :producer (:direction result)))
        (is (= "clara.explorer.test.rules.loan_app_rules.ApplicationOutcome"
               (:type result)))
        (is (= ["clara.explorer.test.rules.loan-app-rules/app-outcome-approved?"
                "clara.explorer.test.rules.loan-app-rules/app-outcome-pending?"]
               (mapv :name (:targets result))))))
    (testing "RHS"
      (let [result (client/navigate {:production denied?
                                     :side :rhs
                                     :token "map->ApplicationOutcome"})]
        (is (= :consumer (:direction result)))
        (is (= ["clara.explorer.test.rules.loan-app-rules/app-outcome-approved-args-demo"
                "clara.explorer.test.rules.loan-app-rules/app-outcome-pending?"
                "clara.explorer.test.rules.loan-app-rules/find-app-outcome"]
               (mapv :name (:targets result))))))))

(defn- eval-editor-resolve
  "Evals the editor resolve form for CALLER-NS + TOKEN as the editors would.
  Binds `*ns*` explicitly: the suite evals `(ns …)` forms elsewhere (synth
  round-trip), which re-root `*ns*`, and the template's unqualified
  `read-string` must compile against a full clojure.core refer."
  [caller-ns token]
  (binding [*ns* (the-ns 'clara.explorer.server.client-test)]
    (eval (read-string (tokens/editor-token-resolve-form caller-ns token)))))

(deftest test-read-token-refuses-auto-keywords-without-the-caller-namespace
  (let [unreadable @#'client/unreadable]
    (testing "a token carrying `::` is unreadable when the caller namespace is missing"
      (is (= unreadable (#'client/read-token 'no.such.ns "[:previous ::thing]")))
      (is (= unreadable (#'client/read-token nil "::thing"))))
    (testing "the `::` scan is lexical, so string contents do not trigger it"
      (is (= [:x "a::b"] (#'client/read-token nil "[:x \"a::b\"]"))))
    (testing "with the caller namespace loaded, the tuple reads and expands"
      (is (= [:previous :clara.explorer.test.rules.loan-app-rules/thing]
             (#'client/read-token (symbol loan-app) "[:previous ::thing]"))))))

(deftest test-editor-resolve-form-agrees-with-the-token-scanner
  (doseq [{:keys [token auto?]} scan-fixtures/cases]
    (is (= auto? (tokens/contains-auto-keyword? token))
        (str "tokens scanner: " (pr-str token)))
    (is (= (not auto?) (some? (eval-editor-resolve nil token)))
        (str "resolve form with no caller ns: " (pr-str token)))))

(deftest test-editor-resolve-form-resolves-aliased-auto-keywords
  (is (= ":clara.explorer.test.rules.loan-app-facts/document-check"
         (eval-editor-resolve "clara.explorer.test.rules.loan-doc-rules"
                              "::laf/document-check"))))

(deftest test-record-ctor-class-symbol
  (let [ns-sym 'clara.explorer.test.rules.loan-app-rules]
    (doseq [ctor-name ["->ApplicationOutcome" "map->ApplicationOutcome"]]
      (is (= (ctor/resolve-record-type ns-sym (symbol ctor-name))
             (tokens/record-ctor-class-symbol (symbol (str ns-sym) ctor-name)))
          ctor-name)))
  ;; The pure form does not class-load; a constructor-named helper degrades to its
  ;; syntactic class symbol, which the callsite linkage / known-types filter out.
  (is (= 'clara.explorer.test.rules.helpers.fact
         (tokens/record-ctor-class-symbol
          'clara.explorer.test.rules.helpers/->fact))))

(deftest test-editor-resolve-form
  (testing "exact values mirror the JVM client"
    (doseq [[caller-ns token expected]
            [[loan-app "DocumentCheck"
              "clara.explorer.test.rules.loan_app_facts.DocumentCheck"]
             [loan-app "DocumentCheck."
              "clara.explorer.test.rules.loan_app_facts.DocumentCheck"]
             [loan-app "NoSuchThingXYZ" "NoSuchThingXYZ"]
             [loan-app "\"a string\"" "\"a string\""]
             [loan-app "(((" nil]
             ["clara.explorer.test.rules.loan-hierarchy-rules"
              "::supporting-document"
              ":clara.explorer.test.rules.loan-hierarchy-rules/supporting-document"]
             [nil "::supporting-document" nil]
             [loan-app "[:previous ::thing]"
              "[:previous :clara.explorer.test.rules.loan-app-rules/thing]"]
             [nil "[:previous ::thing]" nil]
             [nil "[:x \"a::b\"]" "[:x \"a::b\"]"]
             [loan-app "{:k ::v}"
              "{:k :clara.explorer.test.rules.loan-app-rules/v}"]
             [loan-app "[:loan/status \"verified\"]"
              "[:loan/status \"verified\"]"]]]
      (is (= expected (eval-editor-resolve caller-ns token))
          (str "token " (pr-str token)))))
  (testing "fq results are fixpoints"
    (doseq [[caller-ns token]
            [[loan-app "map->ApplicationOutcome"]
             [atr "laf/map->DocumentCheck"]]]
      (let [once (eval-editor-resolve caller-ns token)]
        (is (string? once) (str "token " (pr-str token)))
        (is (= once (eval-editor-resolve caller-ns once))
            (str "token " (pr-str token))))))
  (testing "pre-resolution preserves navigate answers"
    (register! combined-session combined-annotations)
    (let [raw "laf/map->DocumentCheck"
          resolved (eval-editor-resolve atr raw)]
      (is (string? resolved))
      (is (= (client/navigate {:production nil :caller-ns atr :token raw})
             (client/navigate {:production nil :caller-ns atr :token resolved}))))
    (register! loan-app-session loan-app-annotations)
    (doseq [{:keys [production side token]}
            [{:production (str loan-app "/app-outcome-approved?")
              :side :lhs
              :token "DocumentCheck"}
             {:production (str loan-app "/app-outcome-approved?")
              :side :rhs
              :token "map->ApplicationOutcome"}]]
      (let [resolved (eval-editor-resolve loan-app token)]
        (is (= (client/navigate {:production production :side side :token token})
               (client/navigate {:production production :side side :token resolved}))
            (str "token " (pr-str token)))))))

(defn- repo-root
  "Repo root, found by walking up from the JVM cwd while `explorer/` + `editor/`
   are both absent. `make test` runs with cwd=explorer/."
  []
  (loop [dir (io/file (System/getProperty "user.dir"))]
    (if (and (.exists (io/file dir "explorer")) (.exists (io/file dir "editor")))
      dir
      (if-let [parent (.getParentFile dir)]
        (recur parent)
        (throw (ex-info "repo root (explorer/+editor/) not found above user.dir" {}))))))

(deftest test-editor-resolve-form-stays-in-sync
  (let [root (repo-root)
        canonical (slurp (io/file root "explorer/resources/clara/explorer/server/editor-resolve-form.clj"))
        el (slurp (io/file root "editor/emacs/editor-resolve-form.clj"))
        lua (slurp (io/file root "editor/neovim/lua/clara-explorer/editor-resolve-form.clj"))]
    (is (= canonical el)
        "emacs resolve template differs from the canonical resource")
    (is (= canonical lua)
        "neovim resolve template differs from the canonical resource")))

(deftest test-get-production-source-var-metadata
  (is (true? (:var? (client/get-production-source
                     "clara.explorer.test.rules.loan-app-rules/app-outcome-approved?"))))
  (is (false? (:var? (client/get-production-source "no.such.ns/not-a-rule")))))

(deftest test-session-swap-reflected-in-navigation
  (let [sys (->system combined-session combined-annotations)]
    (client/register! sys)
    (is (= :consumer
           (:direction (client/navigate {:production (str atr "/rule-retract-java-dot")
                                         :side :rhs
                                         :token "DocumentCheck."}))))
    ;; Swap to a session without analyze-test-rules; the production is gone.
    (server/swap-session! sys {:session loan-app-session
                               :annotations loan-app-annotations})
    (is (str/includes?
         (:error (client/navigate {:production (str atr "/rule-retract-java-dot")
                                   :side :rhs
                                   :token "DocumentCheck."}))
         "no production named"))))

;; ---------------------------------------------------------------------------
;; Fact type provenance (live session)
;; ---------------------------------------------------------------------------

(def ^:private outcome-record
  "clara.explorer.test.rules.loan_app_rules.ApplicationOutcome")

(def ^:private outcome-keyword ":loan-app/application-outcome")

(defn- ->provenance-input
  [input direction depth]
  {:node {:kind :cursor :input input}
   :direction direction
   :depth depth
   :ancestors []})

(deftest test-fact-type-provenance-live-session
  (register! loan-app-session loan-app-annotations)
  (testing "a producer tree roots on the keyword and crosses to the record"
    (let [root (:node (client/fact-type-provenance
                       (->provenance-input {:token outcome-keyword} :producer 0)))]
      (is (= :fact-type (:kind root)))
      (is (= [(str loan-app "/app-outcome-approved?")
              (str loan-app "/app-outcome-denied?")
              (str loan-app "/app-outcome-pending?")]
             (mapv :name (:children root))))
      (testing "a live session has no unit identity"
        (is (every? #(not (contains? % :unit)) (:children root))))
      (testing "each producer reaches the keyword through the record"
        (doseq [p (:children root)]
          (is (= [outcome-record] (mapv :name (:matches p))))
          (is (true? (:bridge? p)))))))
  (testing "a production root marks its own self-loop"
    (let [root (:node (client/fact-type-provenance
                       {:node {:kind :production :name (str loan-app "/app-outcome-denied?")}
                        :direction :producer
                        :depth 0
                        :ancestors []}))
          outcome-node (first (filter #(= outcome-record (:type %)) (:children root)))
          by-name (into {} (map (juxt :name identity)) (:children outcome-node))]
      (is (not (contains? root :matches)) "a root production has no parent type")
      (is (true? (:cycle? (by-name (str loan-app "/app-outcome-denied?")))))
      (is (not (contains? (by-name (str loan-app "/app-outcome-denied?")) :children)))
      (is (not (contains? (by-name (str loan-app "/app-outcome-approved?")) :children))
          "a non-cycle producer stays expandable at depth 0"))))

(deftest test-fact-type-provenance-scoped-rhs-keeps-the-production-type
  (register! loan-app-session loan-app-annotations)
  (let [root (:node (client/fact-type-provenance
                     (->provenance-input {:production (str loan-app "/app-outcome-approved?")
                                          :side :rhs
                                          :caller-ns loan-app
                                          :token "map->ApplicationOutcome"}
                                         :consumer
                                         0)))]
    (is (= outcome-record (:type root))
        "the production's own RHS resolution wins over a global scan")
    (is (contains? (set (map :name (:children root))) (str loan-app "/find-app-outcome")))))

(deftest test-fact-type-provenance-inside-a-defquery
  (register! loan-app-session loan-app-annotations)
  (let [root (:node (client/fact-type-provenance
                     (->provenance-input {:production (str loan-app "/find-app-outcome")
                                          :side :lhs
                                          :caller-ns loan-app
                                          :token outcome-record}
                                         :consumer
                                         0)))
        query (first (filter #(= (str loan-app "/find-app-outcome") (:name %))
                             (:children root)))]
    (is (= :fact-type (:kind root)) "a token inside a defquery still roots a tree")
    (is (some? query))
    (is (= "query" (:type query)))
    (is (= [] (:children query)))))

(deftest test-fact-type-provenance-carries-var-source
  (register! loan-app-session loan-app-annotations)
  (let [root (:node (client/fact-type-provenance
                     (->provenance-input {:token outcome-keyword} :producer 0)))
        source (:source (first (:children root)))]
    (is (true? (:var? source)))
    (is (str/ends-with? (:file source) "loan_app_rules.clj"))))

(deftest test-fact-type-provenance-errors
  (let [input (->provenance-input {:token outcome-keyword} :producer 0)]
    (testing "no registered system"
      (with-redefs [client/get-current-system (constantly nil)]
        (is (= {:error "no explorer system registered"}
               (client/fact-type-provenance input)))))
    (testing "an internal exception becomes an error map"
      (register! loan-app-session loan-app-annotations)
      (with-redefs [navigate/fact-type-provenance
                    (fn [& _] (throw (ex-info "boom" {})))]
        (is (str/starts-with? (:error (client/fact-type-provenance input))
                              "internal error:"))))))

;; ---------------------------------------------------------------------------
;; Capturing logger factory — exercises real `tools.logging` macro expansion
;; ---------------------------------------------------------------------------

(defn- write-captured-log!
  [{:keys [events-atom logger-ns]} level throwable message]
  (swap! events-atom conj {:ns logger-ns
                           :level level
                           :throwable throwable
                           :message (str message)}))

(defrecord ^:private CapturingLogger [events-atom logger-ns]
  log-impl/Logger
  (enabled? [_this _level] true)
  (write! [this level throwable message]
    (write-captured-log! this level throwable message)))

(defn- get-capturing-logger
  [{:keys [events-atom]} logger-ns]
  (->CapturingLogger events-atom logger-ns))

(defrecord ^:private CapturingLoggerFactory [events-atom]
  log-impl/LoggerFactory
  (name [_this] "clara.explorer.server.client-test/capturing")
  (get-logger [this logger-ns]
    (get-capturing-logger this logger-ns)))

(defn- run-with-captured-logs
  "Execute `f` with `log/*logger-factory*` bound to an enabled capturing factory.
   Returns `{:result ... :events [{:ns :level :throwable :message} ...]}`."
  [f]
  (let [events (atom [])]
    (binding [log/*logger-factory* (->CapturingLoggerFactory events)]
      {:result (f)
       :events @events})))

;; ---------------------------------------------------------------------------
;; Source navigation context — no registered system required
;; ---------------------------------------------------------------------------

(def ^:private source-context-macros
  {"defrule" :rule
   "defquery" :query})

(deftest navigation-context-answers-from-source-alone
  (client/register! nil)
  (with-redefs [server/get-current-system (constantly nil)]
    (is (nil? (client/get-current-system)))
    (let [source (str "(ns my.ns)\n"
                      "(r/defrule foo\n"
                      "  [?x <- Application]\n"
                      "  => (insert! (->Result ?x)))\n")]
      (is (= {:production "my.ns/foo"
              :kind :rule
              :side :lhs
              :caller-ns "my.ns"
              :ns-form "(ns my.ns)"
              :token "Application"}
             (client/navigation-context
              {:source source
               :cursor {:line 3 :column 10}
               :production-macros source-context-macros}))))))

(deftest navigation-context-reports-stable-errors
  (testing "an out-of-range cursor"
    (is (= {:error :invalid-cursor}
           (client/navigation-context
            {:source "(ns my.ns)"
             :cursor {:line 99 :column 1}
             :production-macros source-context-macros}))))
  (testing "a malformed source does not fail before the operation or allocate byte arrays"
    (is (= {:error :unreadable-source}
           (client/navigation-context
            {:source nil
             :cursor {:line 1 :column 1}
             :production-macros source-context-macros}))))
  (testing "an unexpected throw never surfaces a source-bearing message"
    (with-redefs [source-context/->navigation-context
                  (fn [_] (throw (ex-info "source fragment: (r/defrule secret" {})))]
      (let [{:keys [result events]}
            (run-with-captured-logs
             #(client/navigation-context
               {:source "(ns my.ns)"
                :cursor {:line 1 :column 1}
                :production-macros source-context-macros}))]
        (is (= {:error :source-context-failed} result))
        (is (some #(= :error (:level %)) events))))))

(deftest navigation-context-logs-never-carry-source-or-exception-text
  (let [secret "TOP-SECRET-SOURCE"]
    (testing "success logs emit safe metadata only"
      (let [{:keys [result events]}
            (run-with-captured-logs
             #(client/navigation-context
               {:source (format "(ns my.ns)\n;; %s\n(r/defrule foo [Application] => 1)" secret)
                :cursor {:line 3 :column 18}
                :production-macros source-context-macros}))]
        (is (= "Application" (:token result)))
        (is (= [:info :info] (mapv :level events)))
        (is (every? #(not (str/includes? (:message %) secret)) events))
        (is (every? #(not (str/includes? (:message %) ":ns-form")) events))))
    (testing "error logs emit exception class without source or exception message"
      (with-redefs [source-context/->navigation-context
                    (fn [_] (throw (ex-info secret {})))]
        (let [{:keys [result events]}
              (run-with-captured-logs
               #(client/navigation-context
                 {:source secret
                  :cursor {:line 1 :column 1}
                  :production-macros source-context-macros}))
              error-events (filterv #(= :error (:level %)) events)]
          (is (= {:error :source-context-failed} result))
          (is (= 1 (count error-events)))
          (is (str/includes? (:message (first error-events)) "clojure.lang.ExceptionInfo"))
          (is (every? #(not (str/includes? (:message %) secret)) events))
          (is (every? #(not (str/includes? (:message %) "{:source")) events)))))))

;; ---------------------------------------------------------------------------
;; Production position lookup — no registered system required
;; ---------------------------------------------------------------------------

(deftest production-position-answers-from-source-alone
  (client/register! nil)
  (with-redefs [server/get-current-system (constantly nil)]
    (is (nil? (client/get-current-system)))
    (is (= {:line 3 :column 3}
           (client/production-position
            {:source "(ns my.ns)\n(let [x 1]\n  (r/defrule foo [A] => x))\n"
             :production "my.ns/foo"
             :production-macros source-context-macros})))))

(deftest production-position-reports-stable-errors-and-redacts-logs
  (is (= {:error :not-found}
         (client/production-position
          {:source "(ns my.ns)\n(r/defrule other [A] => 1)"
           :production "my.ns/missing"
           :production-macros source-context-macros})))
  (is (= {:error :unreadable-source}
         (client/production-position
          {:source nil
           :production "my.ns/foo"
           :production-macros source-context-macros})))
  (let [secret "TOP-SECRET-POSITION-SOURCE"]
    (with-redefs [source-context/find-production-position
                  (fn [_] (throw (ex-info secret {})))]
      (let [{:keys [result events]}
            (run-with-captured-logs
             #(client/production-position
               {:source secret
                :production "my.ns/foo"
                :production-macros source-context-macros}))
            error-events (filterv #(= :error (:level %)) events)]
        (is (= {:error :production-position-failed} result))
        (is (= 1 (count error-events)))
        (is (str/includes? (:message (first error-events)) "clojure.lang.ExceptionInfo"))
        (is (every? #(not (str/includes? (:message %) secret)) events))
        (is (every? #(not (str/includes? (:message %) "{:source")) events))))))

;; ---------------------------------------------------------------------------
;; Source-root locator — no registered system required
;; ---------------------------------------------------------------------------

(deftest locate-production-answers-from-roots-without-a-system
  (client/register! nil)
  (let [root (io/file "target" "tmp"
                      (format "client-locate-%d" (System/nanoTime)))
        file (io/file root "repo" "src" "demo_ns" "core.clj")]
    (try
      (.mkdirs (.getParentFile file))
      (spit file "(ns demo-ns.core)\n\n  (r/defrule foo [A] => 1)\n")
      (with-redefs [server/get-current-system (constantly nil)]
        (is (nil? (client/get-current-system)))
        (is (= {:file (.getPath file) :line 3 :column 3}
               (client/locate-production
                {:roots [(.getPath root)]
                 :production "demo-ns.core/foo"
                 :production-macros source-context-macros})))
        (is (= {:error :not-found}
               (client/locate-production
                {:roots [(.getPath root)]
                 :production "no.such.ns/foo"}))))
      (with-redefs [source-locate/locate-production
                    (fn [_] (throw (ex-info "secret-boom" {})))]
        (let [{:keys [result events]}
              (run-with-captured-logs
               #(client/locate-production
                 {:roots [(.getPath root)]
                  :production "demo-ns.core/foo"}))
              error-events (filterv #(= :error (:level %)) events)]
          (is (= {:error :locate-production-failed} result))
          (is (= 1 (count error-events)))
          (is (str/includes? (:message (first error-events)) "clojure.lang.ExceptionInfo"))
          (is (every? #(not (str/includes? (:message %) "secret-boom")) events))))
      (finally
        (when (.exists root)
          (doseq [^java.io.File f (reverse (file-seq root))]
            (.delete f)))))))
