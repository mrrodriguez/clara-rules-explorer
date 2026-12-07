(ns clara.explorer.server.editor.ns-form-test
  "Static resolution of a raw fact-type token against a buffer's `ns` form text.

  The analysis here is a hand-built map carrying just what the resolver reads — the
  `:fact-types` keys (the symbol table) and the `:rules` / `:queries` summaries whose callsites
  record a `:constructor-sym` — so each precedence rule is tested in isolation. The generated
  path over a real analysis is covered by `clara.explorer.server.editor.static-resolution-test`."
  (:require
   [clara.explorer.server.editor.ns-form :as ns-form]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [schema.test :as st]))

(use-fixtures :once st/validate-schemas)

(def ^:private analysis
  "Fact types the analysis knows, named exactly as `clara.explorer.serialize/resolve-type` would
  name them, plus one callsite-only constructor."
  {:fact-types {"my_ns.Foo" {}
                "my_ns.Bar" {}
                "my_ns.Gadget" {}
                "other.pkg.Gadget" {}
                "a.b.Document" {}
                "a.b.d.Document" {}
                "a.b.c.Document" {}
                "ref.one.Widget" {}
                "ref.two.Widget" {}
                "clara.explorer.test.rules.loan_app_facts.AllGivenDocuments" {}
                "java.time.Instant" {}
                "java.lang.String" {}
                "java.math.BigDecimal" {}
                ":loan/status" {}}
   :rules {"my-ns/r1"
           {:dynamic-insert-types-detected
            {:callsites [{:constructor-sym "my-ns/->Helper"
                          :resolved-types [{:name "shared.Thing"}]}]}}}
   :queries {}})

(defn- resolve-candidate-tokens
  "The candidate token strings for `input` against the fixture analysis."
  [input]
  (ns-form/resolve-token-candidates analysis input))

(def ^:private raw-runtime
  "A runtime with no resolution at all — the shape a REPL-less transport has for a token it cannot
  qualify: the raw text comes back unchanged."
  {:resolve-token (fn [_caller-ns token] token)
   :token->fq-sym (fn [_caller-ns _token] nil)
   :production-source (fn [_name] {:var? false})})

;; ---------------------------------------------------------------------------
;; Keywords
;; ---------------------------------------------------------------------------

(deftest auto-keyword-resolves-against-the-ns-form-name-test
  (testing "`::kw` expands to the form's namespace"
    (is (= [":my-ns/thing"] (resolve-candidate-tokens {:token "::thing" :ns-form "(ns my-ns)"}))))
  (testing "a form with no name falls back to the caller namespace"
    (is (= [":given.ns/thing"]
           (resolve-candidate-tokens {:token "::thing" :ns-form "(ns)" :caller-ns "given.ns"})))))

(deftest auto-keyword-resolves-through-aliases-test
  (testing "`:as` and `:as-alias`"
    (is (= [":other.ns/thing"]
           (resolve-candidate-tokens {:token "::o/thing" :ns-form "(ns my-ns (:require [other.ns :as o]))"})))
    (is (= [":other.ns/thing"]
           (resolve-candidate-tokens {:token "::o/thing"
                                      :ns-form "(ns my-ns (:require [other.ns :as-alias o]))"}))))
  (testing "an unknown alias stays unresolved rather than guessing"
    (is (= [] (resolve-candidate-tokens {:token "::nope/thing" :ns-form "(ns my-ns (:require [other.ns :as o]))"})))))

(deftest auto-keyword-resolves-through-prefix-lists-test
  (testing "`[a.b [c :as c]]` registers alias `c` for `a.b.c`"
    (is (= [":a.b.c/thing"]
           (resolve-candidate-tokens {:token "::c/thing" :ns-form "(ns my-ns (:require [a.b [c :as c]]))"}))))
  (testing "the list form and a nested prefix list read the same way"
    (is (= [":clojure.set/thing"]
           (resolve-candidate-tokens {:token "::set2/thing"
                                      :ns-form "(ns my-ns (:require (clojure [set :as set2])))"})))
    (is (= [":a.b.c.d/thing"]
           (resolve-candidate-tokens {:token "::d/thing"
                                      :ns-form "(ns my-ns (:require [a.b [c [d :as d]]]))"}))))
  (testing "prefix lists also carry refers"
    (is (= ["a.b.d.Document"]
           (resolve-candidate-tokens {:token "->Document"
                                      :ns-form "(ns my-ns (:require [a.b [d :refer [->Document]]]))"})))))

(deftest ns-form-honors-reader-conditionals-test
  (testing "the `:clj` branch is used and the `:cljs` branch ignored"
    (is (= [":a.b/thing"]
           (resolve-candidate-tokens {:token "::ab/thing"
                                      :ns-form "(ns my-ns (:require #?(:clj [a.b :as ab] :cljs [c.d :as ab])))"})))))

(deftest generated-tmp-ns-names-test
  (testing "tmp-ns names are `clara.explorer.internal.generated.__<label>__`, never after the buffer"
    (is (= 'clara.explorer.internal.generated.__default-imports__
           (#'ns-form/->generated-ns-sym "default-imports" false)))
    (is (re-matches #"clara\.explorer\.internal\.generated\.__ns-form-sentinel-\d+__"
                    (str (#'ns-form/->generated-ns-sym "ns-form-sentinel" true)))
        "a name that must be distinct carries a counter inside the underscores")))

(deftest auto-keyword-expansion-leaves-the-ambient-ns-alone-test
  (testing "`::` is expanded under a tmp-ns, never the caller's `*ns*`, and
            every tmp-ns the expansion created is removed again"
    (let [ambient (clojure.core/ns-name *ns*)
          before (count (all-ns))
          prefix @#'ns-form/generated-ns-prefix
          created (atom [])
          removed (atom [])
          core-create clojure.core/create-ns
          core-remove clojure.core/remove-ns]
      (with-redefs [clojure.core/create-ns (fn [ns-sym] (swap! created conj ns-sym) (core-create ns-sym))
                    clojure.core/remove-ns (fn [ns-sym] (swap! removed conj ns-sym) (core-remove ns-sym))]
        (is (= [":never.loaded/thing"]
               (resolve-candidate-tokens {:token "::nl/thing"
                                          :ns-form "(ns my-ns (:require [never.loaded :as nl]))"}))))
      (is (= ambient (clojure.core/ns-name *ns*)))
      (is (seq @created) "the expansion created its own namespaces")
      (is (every? #(str/starts-with? (str %) prefix) @created)
          "every tmp-ns is under the generated prefix — no namespace named from the buffer")
      (is (= (set @created) (set @removed)) "and every one of them was removed")
      (is (nil? (find-ns 'never.loaded)) "notably, no `never.loaded` namespace was created")
      (is (= before (count (all-ns)))))))

;; ---------------------------------------------------------------------------
;; Classes
;; ---------------------------------------------------------------------------

(deftest class-symbol-resolves-through-imports-and-namespaces-test
  (testing "an `:import` list, and the dotted-symbol form"
    (is (= ["java.time.Instant"]
           (resolve-candidate-tokens {:token "Instant" :ns-form "(ns my-ns (:import (java.time Instant)))"})))
    (is (= ["java.time.Instant"]
           (resolve-candidate-tokens {:token "Instant" :ns-form "(ns my-ns (:import java.time.Instant))"}))))
  (testing "a record in the same namespace"
    (is (= ["my_ns.Foo"] (resolve-candidate-tokens {:token "Foo" :ns-form "(ns my-ns)"}))))
  (testing "a class every namespace auto-imports, with no `:import` clause"
    (is (= ["java.lang.String"] (resolve-candidate-tokens {:token "String" :ns-form "(ns my-ns)"})))
    (is (= ["java.math.BigDecimal"]
           (resolve-candidate-tokens {:token "BigDecimal" :ns-form "(ns my-ns)"}))
        "the default imports are more than `java.lang`")
    (is (= [] (resolve-candidate-tokens {:token "BigInteger" :ns-form "(ns my-ns)"}))
        "auto-imported is not enough: the analysis must know the type"))
  (testing "an import wins over a same-namespace record"
    (is (= ["other.pkg.Gadget"]
           (resolve-candidate-tokens {:token "Gadget"
                                      :ns-form "(ns my-ns (:import (other.pkg Gadget)))"}))))
  (testing "a name the analysis does not know yields no candidate"
    (is (= [] (resolve-candidate-tokens {:token "Unknown" :ns-form "(ns my-ns)"})))))

;; ---------------------------------------------------------------------------
;; Constructors
;; ---------------------------------------------------------------------------

(deftest constructor-precedence-test
  (testing "an alias-qualified constructor"
    (is (= ["a.b.Document"]
           (resolve-candidate-tokens {:token "ab/->Document" :ns-form "(ns my-ns (:require [a.b :as ab]))"}))))
  (testing "an explicit refer honors `:rename`"
    (is (= ["a.b.Document"]
           (resolve-candidate-tokens {:token "->Doc"
                                      :ns-form "(ns my-ns (:require [a.b :refer [->Document] :rename {->Document ->Doc}]))"}))))
  (testing "the current namespace"
    (is (= ["my_ns.Foo"] (resolve-candidate-tokens {:token "map->Foo" :ns-form "(ns my-ns)"}))))
  (testing "`:refer :all`, and `:use` as its synonym"
    (is (= ["ref.one.Widget"]
           (resolve-candidate-tokens {:token "->Widget" :ns-form "(ns my-ns (:require [ref.one :refer :all]))"})))
    (is (= ["ref.one.Widget"]
           (resolve-candidate-tokens {:token "->Widget" :ns-form "(ns my-ns (:use [ref.one]))"})))))

(deftest ambiguous-refer-all-returns-every-candidate-test
  (testing "two referred namespaces, both returned in form order"
    (is (= ["ref.one.Widget" "ref.two.Widget"]
           (resolve-candidate-tokens {:token "->Widget"
                                      :ns-form "(ns my-ns (:require [ref.one :refer :all] [ref.two :refer :all]))"})))))

(deftest refer-all-exclude-and-rename-apply-to-their-own-clause-test
  (testing "an `:exclude`d constructor is not contributed by that clause"
    (is (= ["ref.two.Widget"]
           (resolve-candidate-tokens
            {:token "->Widget"
             :ns-form "(ns my-ns (:require [ref.one :refer :all :exclude [->Widget]] [ref.two :refer :all]))"}))))
  (testing "a `:rename`d constructor is reachable only under its local name"
    (let [ns-text "(ns my-ns (:require [ref.one :refer :all :rename {->Widget ->Gizmo}]))"
          resolve (fn [token] (resolve-candidate-tokens {:token token :ns-form ns-text}))]
      (is (= ["ref.one.Widget"] (resolve "->Gizmo")))
      (is (= [] (resolve "->Widget")) "the original name is renamed away")))
  (testing "a `:refer :all` rename stays behind the current namespace in precedence"
    (is (= ["my_ns.Gadget" "ref.one.Widget"]
           (ns-form/resolve-token-candidates
            {:fact-types {"my_ns.Gadget" {} "ref.one.Widget" {}}
             :rules {}
             :queries {}}
            {:token "->Gadget"
             :ns-form "(ns my-ns (:require [ref.one :refer :all :rename {->Widget ->Gadget}]))"})))))

(deftest callsite-only-constructor-exposes-its-fq-symbol-test
  (testing "a constructor known only through a recorded `:constructor-sym` has no class name to
            offer, but its fq symbol still resolves"
    (is (= [] (resolve-candidate-tokens {:token "->Helper" :ns-form "(ns my-ns)"}))
        "no class of that name exists, so no token is invented")
    (is (= 'my-ns/->Helper
           ((:token->fq-sym (ns-form/->static-runtime raw-runtime analysis "(ns my-ns)"))
            'my-ns "->Helper"))))
  (testing "a custom builder the analysis records at a callsite resolves to that callsite's fq symbol"
    (let [custom-analysis
          (assoc analysis
                 :fact-types (assoc (:fact-types analysis) "my_doc_rules.Review" {})
                 :rules {"my-doc-rules/rule"
                         {:dynamic-insert-types-detected
                          {:callsites [{:constructor-sym "my-doc-rules/build-review"
                                        :resolved-types [{:name "my_doc_rules.Review"}]}]}}})
          unresolving (assoc raw-runtime
                             :resolve-token (fn [_caller-ns token] (str "symbol[" token "]")))
          runtime (ns-form/->static-runtime unresolving custom-analysis "(ns my-doc-rules)")]
      (is (= 'my-doc-rules/build-review ((:token->fq-sym runtime) 'my-doc-rules "build-review")))
      (is (= 'my-doc-rules/build-review
             ((:token->fq-sym runtime) 'unrelated "my-doc-rules/build-review"))
          "a fully-qualified token is its own fq symbol"))))

(deftest java-constructor-syntax-resolves-as-a-class-test
  (testing "`Foo.` and `Foo/new` normalize to the class they construct"
    (let [ns-text "(ns my-ns (:import (java.time Instant)))"]
      (is (= ["java.time.Instant"] (resolve-candidate-tokens {:token "Instant." :ns-form ns-text})))
      (is (= ["java.time.Instant"] (resolve-candidate-tokens {:token "Instant/new" :ns-form ns-text})))))
  (testing "a fully qualified target is checked as written"
    (is (= ["java.time.Instant"]
           (resolve-candidate-tokens {:token "java.time.Instant/new" :ns-form "(ns my-ns)"}))))
  (testing "an unknown class yields no candidate"
    (is (= [] (resolve-candidate-tokens {:token "Nope." :ns-form "(ns my-ns)"})))))

(deftest unknown-constructor-yields-no-candidate-test
  (testing "a constructor the analysis does not know yields no candidate"
    (is (= [] (resolve-candidate-tokens {:token "->Nope" :ns-form "(ns my-ns)"})))))

(deftest echoed-token-does-not-block-static-resolution-test
  (testing "a base runtime that returns the token unchanged did no work, so static resolution runs"
    (let [runtime (ns-form/->static-runtime
                   raw-runtime analysis "(ns my-ns (:import (java.time Instant)))")]
      (is (= "java.time.Instant" ((:resolve-token runtime) 'my-ns "Instant.")))))
  (testing "a literal token still comes back unchanged"
    (let [runtime (ns-form/->static-runtime raw-runtime analysis "(ns my-ns)")]
      (is (= "[:x :y]" ((:resolve-token runtime) 'my-ns "[:x :y]")))
      (is (= ":loan/status" ((:resolve-token runtime) 'my-ns ":loan/status"))))))

;; ---------------------------------------------------------------------------
;; Pass-through and bad input
;; ---------------------------------------------------------------------------

(deftest tokens-that-need-no-resolution-pass-through-test
  (testing "literal keywords, dotted class names, strings, and `::`-free tuples"
    (doseq [token [":loan/status" "a.b.Foo" "\"::thing\"" "[:x :y]" "[:x \"a::b\"]"]]
      (is (= [] (resolve-candidate-tokens {:token token :ns-form "(ns my-ns)"})) (pr-str token))))
  (testing "symbols inside a tuple are never resolved (the serializer prints them as written)"
    (is (= [] (resolve-candidate-tokens {:token "[:x Foo]" :ns-form "(ns my-ns)"})))))

(deftest missing-or-unreadable-ns-form-resolves-nothing-test
  (testing "missing, unreadable, and non-`ns` text yield no candidates and no exception"
    (doseq [ns-form [nil "" "{:a 1}" "(foo bar)" "(ns" (pr-str '(defn f []))]]
      (is (= [] (resolve-candidate-tokens {:token "::thing" :ns-form ns-form})) (pr-str ns-form)))))

;; ---------------------------------------------------------------------------
;; Tuple tokens
;; ---------------------------------------------------------------------------

(deftest tuple-tokens-expand-at-any-position-test
  (testing "a `::` keyword in a non-first position"
    (is (= ["[:previous :my-ns/thing]"]
           (resolve-candidate-tokens {:token "[:previous ::thing]" :ns-form "(ns my-ns)"}))))
  (testing "first position, and a mix of alias forms and literal keywords"
    (is (= ["[:my-ns/thing \"x\"]"]
           (resolve-candidate-tokens {:token "[::thing \"x\"]" :ns-form "(ns my-ns)"})))
    (is (= ["[:other.ns/thing :b/c]"]
           (resolve-candidate-tokens {:token "[::a/thing :b/c]"
                                      :ns-form "(ns my-ns (:require [other.ns :as a]))"}))))
  (testing "the read-and-print step normalizes whitespace to the serializer's form"
    (is (= ["[:previous :my-ns/thing]"]
           (resolve-candidate-tokens {:token "[:previous\n   ::thing]" :ns-form "(ns my-ns)"})))))

;; ---------------------------------------------------------------------------
;; Runtime decoration
;; ---------------------------------------------------------------------------

(def ^:private ns-text "(ns my-ns (:require [a.b :refer [->Document]]) (:import (java.time Instant)))")

(def ^:private alias-ctor-ns-text
  "(ns my-ns (:require [clara.explorer.test.rules.loan-app-facts :as laf]))")

(deftest static-runtime-fills-what-the-base-could-not-resolve-test
  (let [runtime (ns-form/->static-runtime raw-runtime analysis ns-text)]
    (is (= "java.time.Instant" ((:resolve-token runtime) 'my-ns "Instant")))
    (is (= "a.b.Document" ((:resolve-token runtime) 'my-ns "->Document")))
    (is (= 'a.b/->Document ((:token->fq-sym runtime) 'my-ns "->Document")))
    (is (= "my_ns.Foo" ((:resolve-token runtime) 'my-ns "->Foo"))
        "the buffer's own namespace resolves a bare constructor")))

(deftest alias-qualified-constructor-beats-a-fabricated-base-answer-test
  (testing "a runtime without the alias table reads the alias as a namespace; the `ns` form wins"
    (let [bb-like (assoc raw-runtime
                         :resolve-token (fn [_caller-ns token]
                                          (case token
                                            "laf/map->AllGivenDocuments" "laf.AllGivenDocuments"
                                            token))
                         :token->fq-sym (fn [_caller-ns token]
                                          (when (str/includes? token "/")
                                            (symbol token))))
          runtime (ns-form/->static-runtime bb-like analysis alias-ctor-ns-text)]
      (is (= "clara.explorer.test.rules.loan_app_facts.AllGivenDocuments"
             ((:resolve-token runtime) 'my-ns "laf/map->AllGivenDocuments")))
      (is (= 'clara.explorer.test.rules.loan-app-facts/map->AllGivenDocuments
             ((:token->fq-sym runtime) 'my-ns "laf/map->AllGivenDocuments")))))
  (testing "an alias-qualified token the analysis cannot place keeps the base answer"
    (let [bb-like (assoc raw-runtime
                         :resolve-token (fn [_caller-ns _token] "laf.Nope"))
          runtime (ns-form/->static-runtime bb-like analysis alias-ctor-ns-text)]
      (is (= "laf.Nope" ((:resolve-token runtime) 'my-ns "laf/->Nope"))))))

(deftest resolved-base-answer-is-kept-and-static-work-is-skipped-test
  (testing "candidates are the base answer alone, and static resolution never runs"
    (let [runtime (ns-form/->static-runtime
                   (assoc raw-runtime :resolve-token (fn [_caller-ns _token] ":app.ns/out"))
                   analysis
                   "(ns app.ns)")]
      (with-redefs [clojure.core/create-ns
                    (fn [& _] (throw (ex-info "static resolution must not run" {})))]
        (is (= [":app.ns/out"] ((:resolve-token-candidates runtime) 'app.ns "::known")))
        (is (= ":app.ns/out" ((:resolve-token runtime) 'app.ns "::known")))))))

(deftest static-runtime-never-overrides-a-qualified-answer-test
  (let [resolving-runtime (assoc raw-runtime
                                 :resolve-token (fn [_caller-ns _token] "already.Resolved")
                                 :token->fq-sym (fn [_caller-ns _token] 'already/Resolved))
        runtime (ns-form/->static-runtime resolving-runtime analysis ns-text)]
    (is (= "already.Resolved" ((:resolve-token runtime) 'my-ns "Instant")))
    (is (= 'already/Resolved ((:token->fq-sym runtime) 'my-ns "->Document")))))

(deftest static-runtime-leaves-unknown-tokens-alone-test
  (let [runtime (ns-form/->static-runtime raw-runtime analysis ns-text)]
    (is (= "->Unknown" ((:resolve-token runtime) 'my-ns "->Unknown")))
    (is (= [] ((:resolve-token-candidates runtime) 'my-ns "->Unknown")))))

(deftest static-runtime-caches-token-state-across-capabilities-test
  (let [calls (atom 0)
        counting-runtime (assoc raw-runtime
                                :resolve-token (fn [_caller-ns token]
                                                 (swap! calls inc)
                                                 token))
        runtime (ns-form/->static-runtime counting-runtime analysis ns-text)]
    (is (= ["a.b.Document"] ((:resolve-token-candidates runtime) 'my-ns "->Document")))
    (is (= 'a.b/->Document ((:token->fq-sym runtime) 'my-ns "->Document")))
    (is (= "a.b.Document" ((:resolve-token runtime) 'my-ns "->Document")))
    (is (= 1 @calls) "same [caller-ns token] computes token state only once")))
