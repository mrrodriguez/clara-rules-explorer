(ns clara.explorer.test.rules.navigate-provenance-rules
  "Real rules whose analyzed rulebase backs `clara.explorer.server.editor.navigate-test`.

   Every graph shape the provenance contract tests needs — direct edges, super/subtype bridges,
   insert-and-retract, path cycles, a chained diamond, leaf kinds, ordering, and a shared
   constructor token — is expressed as an actual `defrule`/`defquery` here. The test builds the
   analysis from this namespace with the production generator, so the production summaries,
   hierarchy closures, and callsite linkage cannot drift from what the real analyzer emits.

   Each scenario owns its own `:nN/...` fact types, so the rules coexist in one session without
   creating edges between scenarios."
  (:require
   [clara.explorer.test.rules.helpers :as h]
   [clara.rules :as r]))

(defrecord DocumentCheck [status])

(defn fact-type-fn
  "Session fact-type fn honoring `with-meta` `:type`, keyword-led tuple types, and the fact's
   class — the same shape `clara.explorer.test.rules.loan-hierarchy-rules/fact-type-fn` uses, so
   the display-shortening rules can declare string, vector, and map fact types."
  [fact]
  (or (:type (meta fact))
      (and (vector? fact) (seq fact) (keyword? (first fact)) fact)
      (class fact)))

(def side-effect-counter (atom 0))

;; A fact builder local to this fixture, so N13's shared constructor token resolves to only these
;; rules rather than every `helpers/->fact` callsite in the namespace.
(defn n13-constructor
  [fact-type fact-data]
  (with-meta fact-data {:type fact-type}))

(def n13-constructor-spec
  "The `clara.explorer.analyze/FactConstructorSpec` for `n13-constructor`: `(n13-constructor
   <type> <data>)` resolves to its first argument."
  {:match-fn (fn [sym]
               (= sym 'clara.explorer.test.rules.navigate-provenance-rules/n13-constructor))
   :type-resolver-fn (fn [{:keys [arg-form]}]
                       (when (and (seq? arg-form)
                                  (= 3 (count arg-form)))
                         {:resolved-types [(second arg-form)]}))})

;; ---------------------------------------------------------------------------
;; Hierarchy edges
;; ---------------------------------------------------------------------------

(derive :n2/sub :n2/super)
(derive :n3/sub :n3/super)
(derive :n4/inserted :n4/t)
(derive :n4/retracted :n4/t)
(derive :n11/sub :n11/sup)

;; ---------------------------------------------------------------------------
;; N1 — direct producer, and a class-like type for display shortening
;; ---------------------------------------------------------------------------

(r/defrule n1-direct-producer
  [?s <- :n1/in]
  =>
  (r/insert! (h/->fact :n1/out {:from ?s})))

(r/defrule n1-class-producer
  [?s <- :n1/in]
  =>
  (r/insert! (map->DocumentCheck {:status ?s})))

(r/defrule n1-string-producer
  [?s <- :n1/in]
  =>
  (r/insert! (h/->fact "a.b" {:s ?s})))

(r/defrule n1-tuple-producer
  [?s <- :n1/in]
  =>
  (r/insert! (h/->fact [:loan/status "verified"] {:s ?s})))

(r/defrule n1-map-producer
  [?s <- :n1/in]
  =>
  (r/insert! (h/->fact {:k :a.b} {:s ?s})))

;; ---------------------------------------------------------------------------
;; N2 — subtype bridge, producer direction
;; ---------------------------------------------------------------------------

(r/defrule n2-subtype-producer
  [?v <- :n2/other]
  =>
  (r/insert! (h/->fact :n2/sub {:v ?v})))

;; ---------------------------------------------------------------------------
;; N3 — supertype bridge, consumer direction
;; ---------------------------------------------------------------------------

(r/defrule n3-supertype-consumer
  [?t <- :n3/super]
  =>
  (r/insert! (h/->fact :n3/out {:t ?t})))

;; ---------------------------------------------------------------------------
;; N4 — one production inserting and retracting one parent type
;; ---------------------------------------------------------------------------

(r/defrule n4-insert-and-retract
  [?t <- :n4/t]
  =>
  (r/insert! (h/->fact :n4/inserted {:t ?t}))
  (r/retract! (h/->fact :n4/retracted {:t ?t})))

;; ---------------------------------------------------------------------------
;; N5/N6 — self-loop and cross-type cycle
;; ---------------------------------------------------------------------------

(r/defrule n5-self-loop
  [?t <- :n5/t]
  =>
  (r/insert! (h/->fact :n5/t {:t ?t})))

(r/defrule n6-a
  [?t <- :n6/t]
  =>
  (r/insert! (h/->fact :n6/u {:t ?t})))

(r/defrule n6-b
  [?u <- :n6/u]
  =>
  (r/insert! (h/->fact :n6/t {:u ?u})))

;; ---------------------------------------------------------------------------
;; N7 — six chained diamonds: T0 → {pN, qN} → TN
;; ---------------------------------------------------------------------------

(r/defrule n7-p1
  [?t <- :n7/t0]
  =>
  (r/insert! (h/->fact :n7/t1 {:t ?t})))

(r/defrule n7-q1
  [?t <- :n7/t0]
  =>
  (r/insert! (h/->fact :n7/t1 {:t ?t})))

(r/defrule n7-p2
  [?t <- :n7/t1]
  =>
  (r/insert! (h/->fact :n7/t2 {:t ?t})))

(r/defrule n7-q2
  [?t <- :n7/t1]
  =>
  (r/insert! (h/->fact :n7/t2 {:t ?t})))

(r/defrule n7-p3
  [?t <- :n7/t2]
  =>
  (r/insert! (h/->fact :n7/t3 {:t ?t})))

(r/defrule n7-q3
  [?t <- :n7/t2]
  =>
  (r/insert! (h/->fact :n7/t3 {:t ?t})))

(r/defrule n7-p4
  [?t <- :n7/t3]
  =>
  (r/insert! (h/->fact :n7/t4 {:t ?t})))

(r/defrule n7-q4
  [?t <- :n7/t3]
  =>
  (r/insert! (h/->fact :n7/t4 {:t ?t})))

(r/defrule n7-p5
  [?t <- :n7/t4]
  =>
  (r/insert! (h/->fact :n7/t5 {:t ?t})))

(r/defrule n7-q5
  [?t <- :n7/t4]
  =>
  (r/insert! (h/->fact :n7/t5 {:t ?t})))

(r/defrule n7-p6
  [?t <- :n7/t5]
  =>
  (r/insert! (h/->fact :n7/t6 {:t ?t})))

(r/defrule n7-q6
  [?t <- :n7/t5]
  =>
  (r/insert! (h/->fact :n7/t6 {:t ?t})))

;; ---------------------------------------------------------------------------
;; N8 — a three-production chain for depth semantics
;; ---------------------------------------------------------------------------

(r/defrule n8-p1
  [?a <- :n8/a]
  =>
  (r/insert! (h/->fact :n8/b {:a ?a})))

(r/defrule n8-p2
  [?b <- :n8/b]
  =>
  (r/insert! (h/->fact :n8/c {:b ?b})))

(r/defrule n8-p3
  [?c <- :n8/c]
  =>
  (r/insert! (h/->fact :n8/d {:c ?c})))

;; ---------------------------------------------------------------------------
;; N9 — leaf kinds
;; ---------------------------------------------------------------------------

(r/defquery n9-find
  []
  [?t <- :n9/t])

(r/defrule n9-no-output
  [?t <- :n9/t]
  =>
  (swap! side-effect-counter inc))

(defn- n9-opaque-fact
  [t]
  (with-meta {:t t} {:type (keyword (str "n9/" "opaque-out"))}))

(r/defrule n9-unlinked
  [?t <- :n9/t]
  =>
  (r/insert! (n9-opaque-fact ?t)))

(r/defrule n9-zero-lhs
  [:test (= 1 1)]
  =>
  (r/insert! (h/->fact :n9/x {})))

;; A repeated leaf: the same zero-LHS production inserts both parents of one type.
(r/defrule n9-leaf-x
  [?a <- :n9/leaf-a]
  [?b <- :n9/leaf-b]
  =>
  (r/insert! (h/->fact :n9/leaf-x {:a ?a :b ?b})))

(r/defrule n9-leaf-z
  [:test (= 1 1)]
  =>
  (r/insert! (h/->fact :n9/leaf-a {})
             (h/->fact :n9/leaf-b {})))

;; ---------------------------------------------------------------------------
;; N10 — retract-only producer
;; ---------------------------------------------------------------------------

(r/defrule n10-retract-only
  [?s <- :n10/s]
  =>
  (r/retract! (h/->fact :n10/t {:s ?s})))

;; ---------------------------------------------------------------------------
;; N11 — ordering, insert-and-retract ordering, and bridges
;; ---------------------------------------------------------------------------

(r/defquery n11-ab
  []
  [?t <- :n11/t])

(r/defrule n11-p
  [?t <- :n11/t]
  =>
  (r/insert! (h/->fact :n11/z {:t ?t})
             (h/->fact :n11/a {:t ?t}))
  (r/retract! (h/->fact :n11/m {:t ?t})
              (h/->fact :n11/a {:t ?t})))

(r/defrule n11-lhs
  [?z <- :n11/z]
  [?a <- :n11/a]
  =>
  (r/insert! (h/->fact :n11/w {:z ?z :a ?a})))

(r/defrule n11-zz
  [?v <- :n11/v]
  =>
  (r/insert! (h/->fact :n11/t {:v ?v})))

(r/defrule n11-aa
  [?v <- :n11/v]
  =>
  (r/insert! (h/->fact :n11/t {:v ?v})))

(r/defrule n11-bridge
  [?sup <- :n11/sup]
  [?sub <- :n11/sub]
  =>
  (r/insert! (h/->fact :n11/u {:sup ?sup :sub ?sub})))

;; ---------------------------------------------------------------------------
;; N13 — two rules sharing a constructor token, resolving to different types
;; ---------------------------------------------------------------------------

(r/defrule n13-a
  [?s <- :n13/in]
  =>
  (r/insert! (n13-constructor :n13/x {:s ?s})))

(r/defrule n13-b
  [?s <- :n13/in]
  =>
  (r/insert! (n13-constructor :n13/y {:s ?s})))

(r/defrule n13-c
  [?s <- :n13/in]
  =>
  (r/insert! (map->DocumentCheck {:status ?s})))
