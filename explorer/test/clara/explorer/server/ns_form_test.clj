(ns clara.explorer.server.ns-form-test
  "Static resolution of a raw fact-type token against a buffer's `ns` form text.

  The analysis here is a hand-built map carrying just what the resolver reads — the
  `:fact-types` keys (the symbol table) and the `:rules` / `:queries` summaries whose callsites
  record a `:constructor-sym` — so each precedence rule is tested in isolation. The generated
  path over a real analysis is covered by `clara.explorer.server.static-resolution-test`."
  (:require
   [clara.explorer.server.ns-form :as ns-form]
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
                "java.time.Instant" {}
                "java.lang.String" {}
                "java.math.BigDecimal" {}
                ":loan/status" {}}
   :rules {"my-ns/r1"
           {:dynamic-insert-types-detected
            {:callsites [{:constructor-sym "my-ns/->Helper"
                          :resolved-types [{:name "shared.Thing"}]}]}}}
   :queries {}})

(defn- static-candidates
  "The candidate token strings for INPUT against the fixture analysis."
  [input]
  (ns-form/resolve-token-candidates analysis input))

;; ---------------------------------------------------------------------------
;; Keywords
;; ---------------------------------------------------------------------------

(deftest auto-keyword-resolves-against-the-ns-form-name-test
  (testing "S1 — `::kw` expands to the form's namespace"
    (is (= [":my-ns/thing"] (static-candidates {:token "::thing" :ns-form "(ns my-ns)"}))))
  (testing "S1 — a form with no name falls back to the caller namespace"
    (is (= [":given.ns/thing"]
           (static-candidates {:token "::thing" :ns-form "(ns)" :caller-ns "given.ns"})))))

(deftest auto-keyword-resolves-through-aliases-test
  (testing "S2 — `:as` and `:as-alias`"
    (is (= [":other.ns/thing"]
           (static-candidates {:token "::o/thing" :ns-form "(ns my-ns (:require [other.ns :as o]))"})))
    (is (= [":other.ns/thing"]
           (static-candidates {:token "::o/thing"
                               :ns-form "(ns my-ns (:require [other.ns :as-alias o]))"}))))
  (testing "S2 — an unknown alias stays unresolved rather than guessing"
    (is (= [] (static-candidates {:token "::nope/thing" :ns-form "(ns my-ns (:require [other.ns :as o]))"})))))

(deftest auto-keyword-resolves-through-prefix-lists-test
  (testing "S3 — `[a.b [c :as c]]` registers alias `c` for `a.b.c`"
    (is (= [":a.b.c/thing"]
           (static-candidates {:token "::c/thing" :ns-form "(ns my-ns (:require [a.b [c :as c]]))"}))))
  (testing "S3 — the list form and a nested prefix list read the same way"
    (is (= [":clojure.set/thing"]
           (static-candidates {:token "::set2/thing"
                               :ns-form "(ns my-ns (:require (clojure [set :as set2])))"})))
    (is (= [":a.b.c.d/thing"]
           (static-candidates {:token "::d/thing"
                               :ns-form "(ns my-ns (:require [a.b [c [d :as d]]]))"}))))
  (testing "S3 — prefix lists also carry refers"
    (is (= ["a.b.d.Document"]
           (static-candidates {:token "->Document"
                               :ns-form "(ns my-ns (:require [a.b [d :refer [->Document]]]))"})))))

(deftest ns-form-honors-reader-conditionals-test
  (testing "S4 — the `:clj` branch is used and the `:cljs` branch ignored"
    (is (= [":a.b/thing"]
           (static-candidates {:token "::ab/thing"
                               :ns-form "(ns my-ns (:require #?(:clj [a.b :as ab] :cljs [c.d :as ab])))"})))))

(deftest generated-tmp-ns-names-test
  (testing "tmp-ns names are `clara.explorer.internal.generated.__<label>__`, never after the buffer"
    (is (= 'clara.explorer.internal.generated.__default-imports__
           (#'ns-form/->generated-ns-sym "default-imports" false)))
    (is (re-matches #"clara\.explorer\.internal\.generated\.__token-sentinel-\d+__"
                    (str (#'ns-form/->generated-ns-sym "token-sentinel" true)))
        "a name that must be distinct carries a counter inside the underscores")))

(deftest auto-keyword-expansion-leaves-the-ambient-ns-alone-test
  (testing "S11 — `::` is expanded under a tmp-ns, never the caller's `*ns*`, and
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
               (static-candidates {:token "::nl/thing"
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
  (testing "S5 — an `:import` list, and the dotted-symbol form"
    (is (= ["java.time.Instant"]
           (static-candidates {:token "Instant" :ns-form "(ns my-ns (:import (java.time Instant)))"})))
    (is (= ["java.time.Instant"]
           (static-candidates {:token "Instant" :ns-form "(ns my-ns (:import java.time.Instant))"}))))
  (testing "S5 — a record in the same namespace"
    (is (= ["my_ns.Foo"] (static-candidates {:token "Foo" :ns-form "(ns my-ns)"}))))
  (testing "S5 — a class every namespace auto-imports, with no `:import` clause"
    (is (= ["java.lang.String"] (static-candidates {:token "String" :ns-form "(ns my-ns)"})))
    (is (= ["java.math.BigDecimal"]
           (static-candidates {:token "BigDecimal" :ns-form "(ns my-ns)"}))
        "the default imports are more than `java.lang`")
    (is (= [] (static-candidates {:token "BigInteger" :ns-form "(ns my-ns)"}))
        "auto-imported is not enough: the analysis must know the type"))
  (testing "S5 — an import wins over a same-namespace record"
    (is (= ["other.pkg.Gadget"]
           (static-candidates {:token "Gadget"
                               :ns-form "(ns my-ns (:import (other.pkg Gadget)))"}))))
  (testing "S8 — a name the analysis does not know yields no candidate"
    (is (= [] (static-candidates {:token "Unknown" :ns-form "(ns my-ns)"})))))

;; ---------------------------------------------------------------------------
;; Constructors
;; ---------------------------------------------------------------------------

(deftest constructor-precedence-test
  (testing "S6 — an alias-qualified constructor"
    (is (= ["a.b.Document"]
           (static-candidates {:token "ab/->Document" :ns-form "(ns my-ns (:require [a.b :as ab]))"}))))
  (testing "S6 — an explicit refer honors `:rename`"
    (is (= ["a.b.Document"]
           (static-candidates {:token "->Doc"
                               :ns-form "(ns my-ns (:require [a.b :refer [->Document] :rename {->Document ->Doc}]))"}))))
  (testing "S6 — the current namespace"
    (is (= ["my_ns.Foo"] (static-candidates {:token "map->Foo" :ns-form "(ns my-ns)"}))))
  (testing "S6 — `:refer :all`, and `:use` as its synonym"
    (is (= ["ref.one.Widget"]
           (static-candidates {:token "->Widget" :ns-form "(ns my-ns (:require [ref.one :refer :all]))"})))
    (is (= ["ref.one.Widget"]
           (static-candidates {:token "->Widget" :ns-form "(ns my-ns (:use [ref.one]))"})))))

(deftest ambiguous-refer-all-returns-every-candidate-test
  (testing "S7 — two referred namespaces, both returned in form order"
    (is (= ["ref.one.Widget" "ref.two.Widget"]
           (static-candidates {:token "->Widget"
                               :ns-form "(ns my-ns (:require [ref.one :refer :all] [ref.two :refer :all]))"})))))

(deftest constructor-kept-when-only-a-callsite-knows-it-test
  (testing "a constructor whose class is only linked by a recorded `:constructor-sym` still resolves"
    (is (= ["my_ns.Helper"] (static-candidates {:token "->Helper" :ns-form "(ns my-ns)"}))))
  (testing "S8 — a constructor the analysis does not know yields no candidate"
    (is (= [] (static-candidates {:token "->Nope" :ns-form "(ns my-ns)"})))))

;; ---------------------------------------------------------------------------
;; Pass-through and bad input
;; ---------------------------------------------------------------------------

(deftest tokens-that-need-no-resolution-pass-through-test
  (testing "S9 — literal keywords, dotted class names, strings, and `::`-free tuples"
    (doseq [token [":loan/status" "a.b.Foo" "\"::thing\"" "[:x :y]" "[:x \"a::b\"]"]]
      (is (= [] (static-candidates {:token token :ns-form "(ns my-ns)"})) (pr-str token))))
  (testing "symbols inside a tuple are never resolved (the serializer prints them as written)"
    (is (= [] (static-candidates {:token "[:x Foo]" :ns-form "(ns my-ns)"})))))

(deftest missing-or-unreadable-ns-form-resolves-nothing-test
  (testing "S10 — missing, unreadable, and non-`ns` text yield no candidates and no exception"
    (doseq [ns-form [nil "" "{:a 1}" "(foo bar)" "(ns" (pr-str '(defn f []))]]
      (is (= [] (static-candidates {:token "::thing" :ns-form ns-form})) (pr-str ns-form)))))

;; ---------------------------------------------------------------------------
;; Tuple tokens (plan §3.7)
;; ---------------------------------------------------------------------------

(deftest tuple-tokens-expand-at-any-position-test
  (testing "T1 — a `::` keyword in a non-first position"
    (is (= ["[:previous :my-ns/thing]"]
           (static-candidates {:token "[:previous ::thing]" :ns-form "(ns my-ns)"}))))
  (testing "T2 — first position, and a mix of alias forms and literal keywords"
    (is (= ["[:my-ns/thing \"x\"]"]
           (static-candidates {:token "[::thing \"x\"]" :ns-form "(ns my-ns)"})))
    (is (= ["[:other.ns/thing :b/c]"]
           (static-candidates {:token "[::a/thing :b/c]"
                               :ns-form "(ns my-ns (:require [other.ns :as a]))"}))))
  (testing "T4 — the read-and-print step normalizes whitespace to the serializer's form"
    (is (= ["[:previous :my-ns/thing]"]
           (static-candidates {:token "[:previous\n   ::thing]" :ns-form "(ns my-ns)"})))))

;; ---------------------------------------------------------------------------
;; Runtime decoration
;; ---------------------------------------------------------------------------

(def ^:private raw-runtime
  "A runtime with no resolution at all — the shape a REPL-less transport has for a token it cannot
  qualify: the raw text comes back unchanged."
  {:resolve-token (fn [_caller-ns token] token)
   :token->fq-sym (fn [_caller-ns _token] nil)
   :production-source (fn [_name] {:var? false})})

(def ^:private ns-text "(ns my-ns (:require [a.b :refer [->Document]]) (:import (java.time Instant)))")

(deftest static-runtime-fills-what-the-base-could-not-resolve-test
  (let [runtime (ns-form/->static-runtime raw-runtime analysis ns-text)]
    (is (= "java.time.Instant" ((:resolve-token runtime) 'my-ns "Instant")))
    (is (= "a.b.Document" ((:resolve-token runtime) 'my-ns "->Document")))
    (is (= 'a.b/->Document ((:token->fq-sym runtime) 'my-ns "->Document")))
    (is (= "my_ns.Foo" ((:resolve-token runtime) 'my-ns "->Foo"))
        "the buffer's own namespace resolves a bare constructor")))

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
