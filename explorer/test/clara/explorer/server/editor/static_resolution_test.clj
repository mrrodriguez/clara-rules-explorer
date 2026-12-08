(ns clara.explorer.server.editor.static-resolution-test
  "Backend wiring for static token resolution: `navigate/navigate` and
  `navigate/fact-type-provenance` decorate the runtime with
  `clara.explorer.server.editor.ns-form/->static-runtime` when the input carries `:ns-form`.

  The analysis is hand-built here rather than generated: what is under test is the decoration and
  its interaction with `navigate/navigate`'s existing resolution paths (global, scoped RHS, cursor
  root), not the analyzer. The static resolver itself is covered by
  `clara.explorer.server.editor.ns-form-test`, and the JVM shell over a real analysis by
  `clara.explorer.server.editor.client-test`."
  (:require
   [clara.explorer.server.editor.navigate :as navigate]
   [clara.explorer.server.editor.schema :as schema]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [schema.core :as s]
   [schema.test :as st]))

(use-fixtures :once st/validate-schemas)

(defn- ->dep
  "One serialized production dep."
  [production]
  {:name production :ns "app.ns" :type "rule"})

(defn- ->fact-type
  "One serialized `:fact-types` entry, from the edges the traversal reads."
  [{:keys [inserted used ancestors descendants]}]
  {:inserted-by-rules (mapv ->dep inserted)
   :retracted-by-rules []
   :used-by-rules (mapv ->dep used)
   :used-by-queries []
   :ancestors (mapv (fn [name] {:name name}) ancestors)
   :descendants (mapv (fn [name] {:name name}) descendants)})

(def ^:private analysis
  {:rules
   {"app.ns/producer"
    {:ns "app.ns"
     :unit "app"
     :lhs-types [{:name ":app.ns/in"}]
     :insert-types [{:name ":app.ns/known"}]
     :retract-types []}

    "app.ns/consumer"
    {:ns "app.ns"
     :unit "app"
     :lhs-types [{:name ":app.ns/known"}]
     :insert-types [{:name ":app.ns/out"}]
     :retract-types []}

    "app.ns/ambiguous-producer"
    {:ns "app.ns"
     :unit "app"
     :lhs-types [{:name ":app.ns/in"}]
     :insert-types [{:name "ref.one.Thing"} {:name "ref.two.Thing"}]
     :retract-types []}

    "ref.one/eats-thing"
    {:ns "ref.one"
     :unit "ref"
     :lhs-types [{:name "ref.one.Thing"}]
     :insert-types []
     :retract-types []}

    "ref.two/eats-thing"
    {:ns "ref.two"
     :unit "ref"
     :lhs-types [{:name "ref.two.Thing"}]
     :insert-types []
     :retract-types []}}

   :queries {}

   :fact-types
   {":app.ns/in" (->fact-type {:used ["app.ns/producer" "app.ns/ambiguous-producer"]})
    ":app.ns/known" (->fact-type {:inserted ["app.ns/producer"]
                                  :used ["app.ns/consumer"]})
    ":app.ns/out" (->fact-type {:inserted ["app.ns/consumer"]})
    "ref.one.Thing" (->fact-type {:inserted ["app.ns/ambiguous-producer"]
                                  :used ["ref.one/eats-thing"]})
    "ref.two.Thing" (->fact-type {:inserted ["app.ns/ambiguous-producer"]
                                  :used ["ref.two/eats-thing"]})}})

(def ^:private ns-text "(ns app.ns (:require [ref.one :refer :all] [ref.two :refer :all]))")

(def ^:private raw-runtime
  "The REPL-less posture: the token arrives as written and nothing is resolved."
  {:resolve-token (fn [_caller-ns token] token)
   :token->fq-sym (fn [_caller-ns _token] nil)
   :production-source (fn [_name] {:var? false})})

(defn- navigate-global
  ([input] (navigate-global raw-runtime input))
  ([runtime input]
   (navigate/navigate analysis runtime (merge {:production nil
                                               :side :lhs
                                               :caller-ns "app.ns"}
                                              input))))

(defn- answer-provenance
  ([input] (answer-provenance raw-runtime input))
  ([runtime input]
   (navigate/fact-type-provenance analysis runtime input)))

(defn- ->cursor-input
  [token direction & [input]]
  {:node {:kind :cursor :input (merge {:token token} input)}
   :direction direction
   :depth 0
   :ancestors []})

;; ---------------------------------------------------------------------------
;; A token the base cannot qualify
;; ---------------------------------------------------------------------------

(deftest auto-keyword-navigate-matches-the-qualified-answer-test
  (testing "`::known` with `:ns-form` navigates exactly like `:app.ns/known`"
    (is (= (navigate-global {:token ":app.ns/known"})
           (navigate-global {:token "::known" :ns-form ns-text})))))

(deftest auto-keyword-provenance-matches-the-qualified-answer-test
  (testing "the cursor root agrees for provenance too"
    (is (= (answer-provenance (->cursor-input ":app.ns/known" :producer))
           (answer-provenance (->cursor-input "::known" :producer {:ns-form ns-text})))))
  (testing "a root the base could not resolve at all"
    (is (= {:error "no fact type found under cursor for token \"::known\""}
           (answer-provenance (->cursor-input "::known" :producer))))))

(deftest qualified-token-ignores-the-ns-form-test
  (testing "static resolution is a no-op for an already qualified token"
    (is (= (navigate-global {:token ":app.ns/known"})
           (navigate-global {:token ":app.ns/known" :ns-form ns-text})))))

(deftest base-answer-wins-over-static-resolution-test
  (testing "a runtime that already resolved the token is not second-guessed"
    (let [resolving-runtime (assoc raw-runtime
                                   :resolve-token (fn [_caller-ns _token] ":app.ns/out"))]
      (is (= ":app.ns/out"
             (:type (navigate-global resolving-runtime {:token "::known" :ns-form ns-text})))
          "the base's `:app.ns/out` wins over the static `:app.ns/known`")))
  (testing "the static candidates are not unioned in on a scoped RHS either"
    (let [resolving-runtime (assoc raw-runtime
                                   :resolve-token (fn [_caller-ns _token] "ref.one.Thing"))
          result (navigate-global resolving-runtime
                                  {:production "app.ns/ambiguous-producer"
                                   :side :rhs
                                   :token "->Thing"
                                   :ns-form ns-text})]
      (is (= ["ref.one/eats-thing"] (mapv :name (:targets result)))
          "only the base answer's type is navigated, not both refer-all candidates"))))

;; ---------------------------------------------------------------------------
;; Several candidates
;; ---------------------------------------------------------------------------

(deftest rhs-constructor-unions-every-refer-all-candidate-test
  (testing "`->Thing` is defined in two `:refer :all` namespaces, and both are navigated"
    (let [result (navigate-global {:production "app.ns/ambiguous-producer"
                                   :side :rhs
                                   :token "->Thing"
                                   :ns-form ns-text})]
      (is (= :consumer (:direction result)))
      (is (= ["ref.one/eats-thing" "ref.two/eats-thing"]
             (mapv :name (:targets result))))
      (is (= "ref.one.Thing" (:type result)) "the reported type is the first candidate")))
  (testing "without `:ns-form` nothing resolves, so the answer is the clean error"
    (is (= {:error "no fact type found under cursor in app.ns/ambiguous-producer"}
           (navigate-global {:production "app.ns/ambiguous-producer"
                             :side :rhs
                             :token "->Thing"})))))

(deftest provenance-root-takes-the-first-candidate-test
  (testing "a cursor root with several candidates uses the first by precedence"
    (let [root (:node (answer-provenance
                       (->cursor-input "->Thing" :consumer {:ns-form ns-text})))]
      (is (= "ref.one.Thing" (:type root)))
      (is (= ["ref.one/eats-thing"] (mapv :name (:children root)))))))

;; ---------------------------------------------------------------------------
;; Schema
;; ---------------------------------------------------------------------------

(deftest ns-form-is-an-optional-string-test
  (testing "the field is optional and additive, so old editors keep working"
    (is (nil? (s/check schema/NavigateInput {:token "x"})))
    (is (nil? (s/check schema/NavigateInput {:token "x" :ns-form "(ns a)"}))))
  (testing "a non-string is rejected"
    (is (some? (s/check schema/NavigateInput {:token "x" :ns-form 42})))
    (is (thrown? Exception
                 (navigate/navigate analysis raw-runtime {:token "::known" :ns-form 42})))))
