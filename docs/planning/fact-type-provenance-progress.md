# Plan: fact type provenance (producer + consumer)

Status: **implemented; reviews 1 and 2 folded in — ready to merge**. Steps 1–17
in §7 are done and the full verification in §8 is green (see the final
checkpoint in §7). The Neovim renderer landed on the same branch; its log is
[`fact-type-provenance-nvim-progress.md`](./fact-type-provenance-nvim-progress.md).
This doc is the single source of truth for the work: both plan-review rounds and
the post-implementation reviews are folded in, including the concrete test
matrix in §6.1. Nothing else needs reading to start.

Replaces the POC on `clara-explorer-producer-hierarchy`. The POC's
`lhs-producers`, elisp tree builder, and `lsp-treemacs` view are throwaway. The
idea is kept; the implementation is not. Nothing below is committed to because
the POC wrote it.

## 1. What this is

A fact type's **provenance** is the reference tree around its facts:

- **producer provenance** — upstream: which productions insert or retract this
  type (or a subtype of it), and what those productions consume.
- **consumer provenance** — downstream: which productions consume this type (or
  a supertype of it), and what those productions insert or retract.

Both directions answer the same question in opposite directions, so they share
one operation and one node shape. The feature is not the **fact type
hierarchy**: `:ancestors` / `:descendants` and the subtype closures stay
exactly what they are. Provenance *uses* the hierarchy; it does not replace or
rename it.

The repo already uses `:provenance` for annotation/unit origin
(`artifacts/schema.clj`, the provenance manifest). Code and prose therefore say
**`fact-type-provenance`** whenever the two could be confused. UI titles may
say "Fact Type Provenance".

### 1.1 Terminology

| Term | Meaning | Never means |
| --- | --- | --- |
| fact type hierarchy | `derive` relationships, `:ancestors` / `:descendants` | the provenance tree |
| producer provenance | upstream references to a fact type | — |
| consumer provenance | downstream references to a fact type | — |
| provenance node | one `:fact-type`, `:production`, or `:message` node | a `TypeReference` |
| bridge type | the exact type that makes a production reach a node through the hierarchy | — |

Rename every "hierarchy" that means provenance: `clara-explorer-producer-hierarchy`,
`--lhs-producers`, `lhs-producers`, `LhsProducers*`, `hierarchy-*` tests, and
the elisp `clara-explorer--hierarchy-*` helpers. Keep "hierarchy" only in the
subtype sense.

## 2. The one contract

A pure, lazy, direction-aware operation in
`explorer/src/clara/explorer/server/navigate.clj`, answered by both transports.
The editor asks for one node's expansion; the backend does all graph work.

### 2.1 Input

```clojure
{:node {:kind :cursor
        :input {:production "ns/rule"    ; enclosing production or nil (for RHS callsite scoping)
                :side :lhs               ; structural side at cursor (:lhs | :rhs | absent)
                :caller-ns "ns"
                :token "DocumentCheck"}}
 :direction :producer                    ; :producer | :consumer
 :depth 0                                ; extra production levels to inline,
                                         ; or :full to expand with :cycle? + :seen?
 :ancestors []}                          ; production names strictly above the root
```

or, expanding a rendered production node:

```clojure
{:node {:kind :production :name "ns/rule"}
 :direction :producer
 :depth 0
 :ancestors []}                          ; production names strictly above the root
```

- **Validation and errors.** `:node :kind` is `:cursor` or `:production`
  (`:fact-type` is output-only and refused). `:direction` is required
  (`:producer` | `:consumer`). `:depth` is required: a non-negative integer or
  `:full`. `:ancestors` is required (a vector of production names, `[]` at a
  root); an entry naming no production is an error, not silence. **Shape**
  violations are the schema's job (the test fixture throws, the JVM shell turns
  an exception into `{:error "…"}`); what the schema cannot express — an unknown
  production name, an ancestor that names nothing, a negative depth, a token
  resolving to nothing — comes back as `{:error "…"}` from the operation itself.
- **Cursor token resolution (`resolve-cursor-fact-type`):** decoupled from
  `navigate`'s non-empty-target check, so a consumer or producer tree can root
  from any token — LHS (including inside `:not`, `:exists`, `:and`, `:or`, or
  accumulator `:from`), RHS, props, docstring, or outside a rule — and still
  succeeds with `:children []` when the resolved type has zero producers or
  zero consumers.
- **Scoped RHS callsite priority:** `:cursor :input` preserves the enclosing
  `:production` and structural `:side` from `clara-explorer--context`
  (`clara-explorer--edn-map` omits nil entries, so an absent side is simply an
  absent key). When `:production` is non-nil and structural `:side` is `:rhs`,
  token resolution checks that production's `:dynamic-insert-types-detected` /
  `:dynamic-retract-types-detected` callsites first before falling back to
  global resolution, avoiding cross-rule constructor collisions. Target lookup
  always uses the **global** closures (no self-exclusion).
- **`:input :side` is structural, never a direction.** The `:cursor :input` map
  reuses the `NavigateInput` shape, but `:side` there means "where the cursor
  sits in the form" (`:lhs` / `:rhs` / absent), not "which way to walk" — that
  is the top-level `:direction` and nothing else. `FactTypeProvenanceInput`'s
  docstring must say so, so the two meanings never blur.
- **Ghost and supertype roots are valid.** Any token resolving to a known fact
  type roots a tree, including hierarchy-only types (`java.lang.Object`,
  interfaces) whose producer set is large and mostly uninteresting. Nothing
  special-cases them; the tree shows what the closures say.
- **`:depth` and `:seen?`:**
  - For a `:cursor` root (returns a `:fact-type` node), `:depth 0` returns its
    immediate `:production` children with their `:children` omitted (except leaf
    productions, which always carry `:children []`).
  - For a `:production` root (`TAB` expansion), `:depth 0` always expands that
    root production's `:fact-type` children and one layer of their `:production`
    children (passing `depth = 0` to those child productions). So `:depth n`
    shows `n + 1` production levels below the requested root, for both root
    kinds.
  - `:depth n` (`n > 0`) inlines `n` additional production levels; `:depth :full`
    expands until either a production repeats on the current `:ancestors` path
    (`:cycle? true`) or was already expanded earlier in the same response
    (`:seen? true`). `:seen?` bounds `:full` to $O(\text{productions} \times \text{fan-in})$
    across diamond DAGs while keeping `:cycle?` strictly for path cycles. There
    is no node budget: `:seen?` is the bound.
  - **`:ancestors` at a `:production` root:** the backend checks
    `(contains? (set ancestors) P)` for the root `P` itself — if true, the root
    comes back `:cycle? true` with no `:children` — otherwise it expands `P`'s
    `:fact-type` children with `(conj (set ancestors) P)`, so a direct
    self-loop (`P → T → P`) is marked `:cycle? true` on the child production.

### 2.2 Output

```clojure
{:node {:kind :fact-type
        :type "com.example.DocumentCheck"     ; full serialized fact-type name
        :type-short "DocumentCheck"           ; display form; editors never derive it
        :vias [:insert]                        ; consumer direction only: how the parent
                                               ; production's RHS produces this type
        :children [<production node> ...]}}    ; [] = no references in this direction

{:node {:kind :production
        :name "ns/app-has-all-required-docs"
        :ns "ns"
        :type "rule"                           ; "rule" | "query"
        :unit "loan-app-ruleset"               ; absent for live single sessions
        :via :insert | :retract | :consume     ; edge kind from parent type (absent at root)
        :vias [:insert :retract]               ; when a producer both inserts & retracts
        :matches [{:name "com.example.DocumentCheck" :short "DocumentCheck"}]
                                               ; bridge type(s) from the parent type
                                               ; (absent at root), name-sorted
        :bridge? false                         ; :matches differs from the parent type
        :outputs :unknown                      ; present when :unlinked-rule
        :source {...}
        :cycle? false
        :seen? false                           ; true when already expanded in this response
        :children [<fact-type node> ...]}}     ; [] = leaf; absent = unexpanded, cycle, or seen

{:node {:kind :message :text "..."}}
```

- `:children` absent = expandable (or stopped by `:cycle?` / `:seen?`); `[]` =
  known empty leaf, populated eagerly even at `:depth 0` for queries,
  `:no-output-types` rules, `:unlinked-rule` rules, and zero-LHS rules so the UI
  never wastes a `TAB` round-trip on a leaf.
- `:cycle?` and `:seen?` are always present (booleans) on `:production` nodes;
  `:via`, `:matches`, and `:bridge?` are not (they need a parent fact type).
- `:external?` is **not** part of the contract. Whether anything inserts a
  type is read off its producer children's `:via` / `:vias`: a producer-direction
  `:fact-type` node with no insert edge is only retracted (or has no producers at
  all, in which case it carries `:children []`). A flag restating that was
  tried and removed — it read as "external" on every session-fed input type and
  duplicated the edges (`…loan_app_facts.Application`, `GivenDocument`, and
  `RequiredDocument` are exactly the leaf producer-direction nodes).
- `:vias` on a consumer `:fact-type` child records `[:insert]`, `[:retract]`, or
  `[:insert :retract]`. On a producer `:production` child that both inserts and
  retracts (subtypes of) parent type `T`, the production is deduplicated into
  one node with `:via :retract` and `:vias [:insert :retract]`, and `:matches`
  unions both its matching insert and retract types. `:vias` is absent at a
  root, and on producer-direction LHS `:fact-type` children (there the edge
  means "consumes").
- **Display names are contract data, not editor logic.** `:type-short` on a
  fact-type node and `:short` on each `:matches` entry are the backend's short
  forms of those names; `:bridge?` is the backend's answer to "does this edge
  reach the parent type through the hierarchy". Fact-type names have several
  kinds (class/record, keyword, string, tuple, map) and only the class-like ones
  shorten, so deriving this per editor would duplicate a fact-type rule in
  Emacs, Neovim, and anything else. No editor computes or shortens a fact-type
  name.
- `:outputs :unknown` is present exactly when a **consumer-direction**
  production carries `:unlinked-rule` — the one "RHS effects exist but none
  resolved" signal that survives slimming. Its `:children` is then `[]`, and
  the renderer labels it `(outputs unknown)` rather than `(no outputs)`:
  nothing was resolved to show, but the node is not known to be a sink. A
  producer-direction node expands its LHS types instead, so the flag would be
  misleading there. (`:resolution` on the dynamic detections is richer, but
  `compose` drops `:dynamic-*-detected` from slim analyses, so using it would
  make bb and registry-mode disagree with live sessions. Not in v1.)
- `:polarity` is **not** part of v1: a production node does not say whether it
  matches the parent type positively, negated, or through an accumulator. See
  §2.3 and §10.
- `:unit` arrives on the `ProductionDep` itself: `shared.rehydrate/->production-ref`
  copies it from the referred rule/query, and `dep->target` copies it onto a
  navigate target; the provenance node builders read the same value from the
  production's summary entry. It is present whenever the selection was composed
  (a single-unit registry selection still composes, so it carries `:unit`) and
  absent for a live session with no unit identity.
- **Production display names stay editor-side.** A `:production` node carries
  `:name` (fq `ns/var`) and `:ns`; the unqualified var name is the suffix after
  `ns/`, so a renderer derives it mechanically and the contract carries no
  separate key. (If one is ever added it is `:unqualified-name` — never
  `:name-short`, since Clojure's `name` already means the unqualified part.)
  Contrast `:type-short`: fact-type names come in several kinds and only the
  class-like ones shorten, so that rule is non-trivial and belongs in the
  backend, where both transports and every editor share it.
- **Ordering is deterministic** and every exact-vector assertion depends on it:
  the `:production` children of a `:fact-type` node follow the closure's
  name-sorted production refs; a producer production's `:fact-type` children are
  its `:lhs-types` in declaration order (already `distinct` in
  `clara.explorer.conditions/extract-lhs-fact-types`); a consumer production's
  children are `:insert-types` then the remaining `:retract-types`, both in
  declaration order; `:matches` is name-sorted; `:vias` is `[:insert]`, `[:retract]`,
  or `[:insert :retract]`.
- Errors (`no fact type found`, `no production named …`) come back as
  `{:error "…"}`, the same shape `navigate` uses.

### 2.3 Direction and `:not` negation semantics

The rehydrated closures already encode the hierarchy and LHS condition polarity
for provenance:

- **producer:** `inserted-by-rules[T]` / `retracted-by-rules[T]` include P iff P
  inserts/retracts `T` or a **descendant** of `T` (ancestor closure). A
  production node's children are its `:lhs-types` in declaration order.
- **consumer:** `used-by-rules[T]` / `used-by-queries[T]` include P iff P's LHS
  contains `T` or an **ancestor** of `T` (descendant closure). A production
  node's children are its `:insert-types` **and** `:retract-types`, merged by
  type in declaration order (`insert-types` then remaining `retract-types`),
  with `:vias` recording `[:insert]`, `[:retract]`, or `[:insert :retract]`.
- **`:not` negation nodes (and `:exists` / accumulator `:from`) are consumers:**
  A rule whose LHS has `[:not [T ...]]` (such as `app-outcome-denied?` and
  `app-outcome-pending?` on `ApplicationOutcome`) depends on `T` in working
  memory and **is** a consumer of `T` for provenance purposes; symmetrically,
  `T` is an upstream LHS fact-type child of that rule in the producer tree.
  Cursor extraction on `[:not [T ...]]` — including when point is on the `:not`
  operator or wrapper brackets — resolves to `T`.
- **Polarity is not labelled in v1.** The same rules that match `T` inside
  `[:not …]` are drawn exactly like positive consumers, and an accumulator
  `:from [T]` is drawn like a plain condition. This is a deliberate, documented
  limitation (§10), not an oversight: labelling it would mean reading the
  persisted `production-conditions.edn` part, which `bin/editor-client.bb`
  currently does not (it reads only `:index`, `:fact-types`, `:dep-graph`, and
  `:meta`), so it would break bb/JVM parity until that I/O grows too.

Leaves in either direction:
- A query (`:type "query"`) has no RHS, so its `:children` are `[]` (`(query)`).
- A rule with `:no-output-types true` has `:children []` (`(no outputs)`).
- A rule with `:unlinked-rule` has `:children []` **and** `:outputs :unknown`
  (`(outputs unknown)`); it is not known to be a sink.
- A rule with an empty `:lhs-types` is a leaf in the producer direction.
- A retract-only production has retracted-type children and is not a leaf.

Deliberate choice: use the **global** closures, not the scoped `navigate`
self-exclusion, and let `:cycle?` + `:seen?` stop repetition. See §2.3.1.

### 2.3.1 Why global closures, not scoped self-exclusion

`navigate` drops the production the cursor is inside from the target set. That
is right for a jump (answering "you" is not useful), but wrong for a tree.

`app-outcome-denied?` both consumes and produces `ApplicationOutcome`: its LHS
has `[:not [ApplicationOutcome ...]]`, its RHS inserts `ApplicationOutcome`.

- **Producer tree, scoped:** opened on `ApplicationOutcome` from inside that
  rule, the rule is removed from its own targets, so the tree never shows that
  it also produces the type. The self-loop is invisible.
- **Producer tree, global + `:cycle?`:** opened on `ApplicationOutcome` (`:cursor`
  root with `:ancestors []`), `app-outcome-denied?` appears at Level 1 as a
  producer of `ApplicationOutcome` — expandable, because nothing is on the path
  yet; expanding `app-outcome-denied?` reveals its LHS `ApplicationOutcome`
  child, under which `app-outcome-denied?` appears with `:cycle? true`
  (`↻ cycle`) and is not expandable. (When `{:kind :production
  :name ".../app-outcome-denied?"}` is expanded directly as the root, the cycle
  marker appears immediately under its `ApplicationOutcome` child, per §2.1.)

The consumer direction makes the same point the other way. Opening a consumer
tree on `ApplicationOutcome` from inside `app-outcome-approved-args-demo`,
which consumes it, shows that rule as the first downstream consumer at Level 1
(not excluded, and not prematurely marked as a cycle at Level 1 because
`:ancestors` at a `:cursor` root is `[]`).

Cross-rule cycles (A consumes T and inserts U; B consumes U and inserts T) are
not stopped by scoped exclusion either, because it only drops the one
production being expanded. `:cycle?` is needed regardless. So the tree uses
the global closure and one cycle termination rule, plus `:seen?` to avoid
re-expanding shared DAG subtrees in a single response.

### 2.4 Composed `:unknown-fact-types` fix (`shared/compose.clj`)

In `clara.explorer.artifacts.shared.compose/->composed-slim`, `:unknown-fact-types`
currently takes the union of the units' `:unknown-fact-types` sets without
removing types that are directly referenced (`:lhs-types`, `:insert-types`,
`:retract-types`) by productions in the composed rulebase. As a result, a
cross-unit bridge type like `ApplicationOutcome` (known in `loan-app-ruleset`,
hierarchy-only in `loan-disposition-ruleset`) or `:loan-app/application-outcome`
(known in `loan-disposition-ruleset`, ancestor-only in `loan-app-ruleset`) was
left in `:unknown-fact-types` and rehydrated with `:known false`. The checked-in
`_compose` fixture currently lists both in its `:slim :unknown-fact-types`.

Fix `->composed-slim` to subtract the composed productions' directly-referenced
type names from the unioned set. That means passing the already-merged `:rules`
and `:queries` into `->composed-slim` in
`->composed-analysis-from-selection` and deriving the names the same way
`compose_test.clj`'s `->direct-type-names` already does. Then regenerate the
checked-in `_compose` fixture (`make regen-artifacts`) and pin `:known true` on
both bridge types in `compose_test.clj`.

### 2.5 Backend surface

| File | Change |
| --- | --- |
| `explorer/src/clara/explorer/artifacts/shared/compose.clj` | `->composed-slim` takes the merged rules/queries and subtracts the productions' direct types from the unioned `:unknown-fact-types` |
| `explorer/src/clara/explorer/artifacts/shared/rehydrate.clj` | propagate `:unit` onto `ProductionDep` in `->production-ref` |
| `explorer/src/clara/explorer/server/api.clj` | `(s/optional-key :unit) s/Str` on `ProductionDep`, so rehydrated dep vectors stay schema-valid |
| `explorer/src/clara/explorer/server/schema.clj` | `:unit` optional on `NavigateTarget`; delete `LhsProducers*`; add `FactTypeProvenanceInput` (`:depth` as `(s/cond-pre s/Int (s/eq :full))`; the `:cursor :input` is a `NavigateInput` with `:side` omitted when there is no structural side), recursive `FactTypeProvenanceNode` (`s/recursive` over its own var, since schema 1.4.1 does not resolve a bare self-reference; includes `:type-short`, `:matches` entries as `{:name :short}`, and `:bridge?`), `FactTypeProvenanceResult/Response` |
| `explorer/src/clara/explorer/server/navigate.clj` | delete `lhs-producers`; add `fact-type-provenance`, `resolve-cursor-fact-type`, a `type-name->short-name` helper (class-like names only; keywords/strings/tuples/maps stay whole), and their direction-aware `->*` helpers; attach `:unit` in `dep->target` |
| `explorer/src/clara/explorer/server/client.clj` | replace `lhs-producers` with `fact-type-provenance` (same system/cache/log shell as `navigate`) |
| `explorer/bin/editor-client.bb` | replace `--lhs-producers` with `--provenance` |
| `explorer/test/.../server/navigate_test.clj` | **new** — pure unit tests over a real generated analysis (N1–N13) |
| `explorer/test/.../server/registry_server_test.clj` | registry-mode composed tests (R1–R7) over the existing `->registry-config` two-unit fixture |
| `explorer/test/.../server/client_test.clj` | live-session tests (L1–L5); the POC's `test-lhs-producers` is replaced |
| `explorer/test/.../artifacts/compose_test.clj` | pin `:known true` on the cross-unit bridge types |
| `explorer/test/.../artifacts/editor_client_bb_test.clj` | bb/JVM parity for `--provenance` (B1–B3) |

`navigate_test.clj` is the seam for the hard cases. Its rules live in
`clara.explorer.test.rules.navigate-provenance-rules`, and the test generates the
analysis through `clara.explorer.artifacts.flow/generate` — the same kondo +
fact-constructor pipeline the persistence example uses — then passes a stub
`NavigateRuntime`. The graph shapes are real `defrule`/`defquery` forms, so the
production summaries, hierarchy closures, leaf flags, and callsite linkage cannot
drift from the analyzer. The fixture namespace is not a checked-in registry unit,
so it does not shift any `rules-annos` count.

Helpers stay small and follow repo naming conventions (`->` prefix for
builders): `resolve-cursor-fact-type`, `type-name->short-name`,
`->producer-targets`, `->consumer-targets`, `->type-matches`,
`->fact-type-node`, `->production-node` / `->production-node*`,
`->production-children`, plus the small leaf/vias helpers. Mutual recursion via
`declare`, not one monolithic expander.

## 3. The editor stays thin

This is the rule that keeps a Neovim client (and any future client) a renderer,
not a second implementation:

- **The editor may:** gather structural context (enclosing production, side,
  token text), resolve aliases/`::` to fq, choose the transport, build the
  cursor input, call the op, cache returned children, render labels from the
  contract's fields, and dispatch `RET` / toggle.
- **The editor may not:** read `:inserted-by-rules`, `:used-by-rules`,
  `:descendants`, `:ancestors`, `:dep-graph`, or `:lhs-types`; compute
  closures; dedupe targets; decide which productions match a type; detect
  cycles; compute bridge types; derive short display names from fact-type
  names (the contract carries `:type-short`, `:matches`' `:short`, and
  `:bridge?`). Deriving a production's unqualified name from `:ns` is fine — it
  is prefix removal on two contract fields, not a fact-type rule.

If a change makes the editor inspect analysis data, it belongs in
`navigate.clj`. The contract is plain EDN over both transports; no
Emacs-specific field may enter it.

Neovim seam, no code in this branch: a future `:ClaraExplorerShowProvenance`
only needs to build the same cursor input, shell to `--provenance`, and render
`:fact-type` / `:production` / `:message` nodes. No Clojure change should be
needed to add it. The single-file Emacs choice (§5) is a packaging decision for
people trying the checkout by hand; the layering inside the file must still
match the backend contract so a future split is mechanical.

## 4. "via T" for hierarchy bridges

Every child production node carries `:matches` (name-sorted vector of
`{:name <full> :short <short>}`) and `:bridge?`, computed in shared code:

```
producer: (P's insert-types when :insert, ∪ P's retract-types when :retract)
          ∩ ({T} ∪ descendants(T))
consumer: P's lhs-types
          ∩ ({T} ∪ ancestors(T))
```

`:bridge?` is true exactly when `:matches` is not `[{:name T …}]` — that is,
when the edge reaches the parent type through the hierarchy rather than
directly. The backend decides it because it already holds both sides; an
editor only renders `via <shorts>` when `:bridge?` is true, joining the
`:short` forms. No name comparison or shortening happens in the editor.
`:matches` is a distinct key alongside `:type` because `NavigateTarget:type` is
`"rule"`/`"query"`, not a fact type.

Only class-like names shorten (`java.lang.Object` → `Object`); keywords,
strings, tuples (`[:loan/status "verified"]`), and maps stay whole, because
only the class form has a disposable package prefix. That rule lives in
`navigate.clj` once, beside the node builders.

Two cases this must show on the composed `loan-app-ruleset` +
`loan-disposition-ruleset` registry:

- producer node `:loan-app/application-outcome` → `app-outcome-approved?`
  inserts `...ApplicationOutcome`, so the node reads **via ApplicationOutcome**;
- consumer node `...ApplicationOutcome` → `notice-approved-app` matches the
  keyword supertype, so the node reads **via :loan-app/application-outcome**.

Both of these only exist on a **composed** selection. `client_test`'s
`loan-app-session` does not load `loan-outcome-notices`, so they are covered by
the registry-mode tests (R1–R2, R7) and the bb parity test (B1), never by a
live-session test. Live-session tests can only assert that `:unit` is *absent*.

## 5. Emacs: single file, built-in tree

Per the decision to keep one loadable file until packaging exists, all Emacs
work stays in `editor/emacs/clara-explorer.el`. No new file, no
`lsp-treemacs`, no new package. The file grows; that is accepted for now.

- Update `clara-explorer--wrapper-inner-type-bounds` so when point is on a
  logical wrapper head (`:not`, `:exists`, `:and`, `:or`) before the first child
  vector, it falls back to the first child condition's type bounds rather than
  returning `nil`.
- Finish the POC's `--query-at-point` split as `clara-explorer--prepare-query`:
  resolves transport, context, and token, returning `(:input :ctx :transport
  :conn)` **without** sending an operation. Token resolution may itself hit the
  REPL; what it must not do is call `navigate` / `fact-type-provenance`.
  The `"queries have no RHS"` guard moves out of the shared path and into the
  consumer navigate command (`clara-explorer--navigate` when direction is
  consumer); provenance allows any token inside a `defquery`.
- Add `clara-explorer--op-result QUERY OP &optional INPUT`: `navigate` → bb no
  flag / nREPL `client/navigate`; `fact-type-provenance` → bb `--provenance` /
  nREPL `client/fact-type-provenance`. `clara-explorer--edn-value` learns to
  print keyword-keyed plists as nested maps, so a provenance input's `:node` /
  `:input` maps serialize for both wires without a second printer.
- Two autoloaded commands sharing one implementation:
  `clara-explorer-show-producer-provenance` and
  `clara-explorer-show-consumer-provenance`.
- View: `tabulated-list-mode` (built-in, zero packages).
  - buffer-locals: direction, root node, query, `expanded-set`, and `child-cache`
    keyed by the **full tree path** (alternating fact-type and production names,
    so the same production under two sibling fact types toggles independently);
  - any returned `:production` node that already carries non-empty `:children`
    (from `:depth > 0` or `:depth :full`) seeds `child-cache` and `expanded-set`
    on receipt;
  - root: `{:node {:kind :cursor :input <prepared>} :direction D :depth <custom>
    :ancestors []}` — one backend call, no separate navigate;
  - `TAB` on a production: fetch `{:node {:kind :production :name …}
    :direction D :depth 0 :ancestors <production names on path minus self>}`,
    cache, re-render; `:cycle?`, `:message`, `:outputs :unknown`, and empty-leaf
    (`:children []`) nodes do not toggle; `:seen?` nodes can be expanded on
    demand at `:depth 0`;
  - query errors (`{:error …}` or process/eval failure) render as `:message`
    rows so a failed expansion does not break the buffer — for the root call
    and for a `TAB` expansion alike;
  - `RET` on a production: `clara-explorer--goto-production` →
    `clara-explorer--jump-to-production`, which locates the source first (see
    §7.3) and only then pushes the jump, selects the navigation window, and
    shows the buffer. `cider-find-ns` is not used: an empty namespace path is
    never opened, and a loaded var's `:file`/`:line` reaches a production whose
    namespace lives outside the classpath. A production that cannot be located
    changes nothing and reports the namespace plus the remedy (load it, open
    its file, or add its checkout's parent directory to
    `clara-explorer-source-roots`);
  - labels: `:type-short` + dim `:type`, rule name + dim ns, `@unit`,
    `(retract)` on producer edges, an insert/retract aside for consumer
    children, `↻ cycle`, `↑ shown above` (for `:seen?`), `(query)`,
    `(no outputs)`, `(outputs unknown)`, and `via <:matches :short>` when
    `:bridge?`;
  - depth defcustom with three choices: `0`, an integer, or `full` (passes
    `:depth :full`);
  - keys follow the parent mode's seams instead of claiming them: `g` is
    `revert-buffer` (from `special-mode`) and the mode sets
    `revert-buffer-function` to `clara-explorer-provenance-refresh`, so any
    binding of `revert-buffer` — or `M-x revert-buffer` — re-runs the root
    call; `q` is `quit-window` from the same parent. Only `TAB` / `<tab>` /
    `RET` / `<return>` are bound in the mode map, which is the one customization
    point. No evil (or any other) state is claimed, so a setup that shadows `g`
    (evil's `g` prefix, for example) is configured by the user, not overridden
    here;
  - `g` re-runs the root from the stored query, `q` buries;
  - keep the side-window defcustom.

Delete the POC's `declare-function lsp-treemacs-render`, the runtime `require`,
its defcustoms, node builders, and all `hierarchy-*` tests.

## 6. Work breakdown, in dependency order

| # | Step | Where | Done when |
| --- | --- | --- | --- |
| 1 | Rename/delete POC vocabulary; no behavior change | backend + editor + docs | `git grep` shows no provenance-as-hierarchy names |
| 2 | Fix composed `:unknown-fact-types`; attach `:unit` on `ProductionDep` / `NavigateTarget` | `shared/compose.clj`, `shared/rehydrate.clj`, `api.clj`, `schema.clj`, `navigate.clj` | `compose_test` pins `:known true` on both bridge types; R7 green |
| 3 | Direction-aware `fact-type-provenance` with `:cycle?`, `:seen?`, `:not` consumer support; delete `lhs-producers` | `navigate.clj`, `navigate_test.clj` | N1–N13 green |
| 4 | Schemas for input/node/response | `schema.clj` | N1–N13 pass under `st/validate-schemas` |
| 5 | JVM wrapper + live & registry tests | `client.clj`, `client_test.clj`, `registry_server_test.clj` | R1–R7 and L1–L5 green |
| 6 | bb `--provenance` + parity test | `editor-client.bb`, `editor_client_bb_test.clj` | B1–B3 green |
| 7 | Emacs `:not` wrapper fallback, `--prepare-query` + generic op runner | `clara-explorer.el`, `clara-explorer-test.el` | E1, E7, E8 green (existing navigate tests untouched) |
| 8 | Emacs provenance view, both commands | `clara-explorer.el`, `clara-explorer-test.el` | E2–E6 green |
| 9 | Docs | `docs/explorer-editor-navigation*.md`, `editor/AGENTS.md`, bb header | terminology consistent everywhere; §2.3 polarity limitation and the bootstrap/sandbox note recorded |
| 10 | Full verification | both projects | commands in §8 green |

### 6.1 Test matrix

This is the authoritative "done when" for steps 3–8. Expected values come from
the checked-in two-unit composition (`loan-app-ruleset` +
`loan-disposition-ruleset`). `la/` = `clara.explorer.test.rules.loan-app-rules/`,
`ldr/` = `…loan-doc-rules/`, `AO` = `…loan_app_rules.ApplicationOutcome`,
`KW` = `:loan-app/application-outcome`. Below, `:matches [X]` means
`(mapv :name (:matches node))` = `[X]` — the node's `:matches` itself is a
vector of `{:name … :short …}` maps, and each fact-type node also carries
`:type-short`.

#### N — pure `navigate_test.clj` (real generated analysis)

| # | Case | Input | Must assert |
| --- | --- | --- | --- |
| N1 | Direct producer | `P` inserts `T`; cursor on `T`, producer | one `:production` child `P`, `:via :insert`, `:matches [T]`, `:bridge? false` |
| N2 | Subtype bridge (producer) | `S ⊂ T`; `P` inserts `S` | `P` under `T` with `:matches [S]`, `:bridge? true`, `:short` on the match |
| N3 | Supertype bridge (consumer) | `S ⊂ T`; `C` consumes `T`; root `S` | `C` under `S` with `:matches [T]`, `:bridge? true` |
| N4 | Insert + retract one type | `P` inserts `T` and retracts `T` | `P` appears **once** under `T`; `:via :retract`, `:vias [:insert :retract]`; `:matches` unions both sides, not just the retract side |
| N5 | Self-loop | `P` consumes and inserts `T`; also a `:production` root `P` with `P` in `:ancestors` | `P` at level 1 is expandable; expanding it lists `P` under its `T` child with `:cycle? true` and no `:children`; a root already on the path comes back `:cycle? true` with no `:children` |
| N6 | Cross-type cycle | `A: T→U`, `B: U→T` | `:depth :full` terminates; the second `A` is `:cycle? true` |
| N7 | Diamond / `:full` growth | `A→{B,C}→D` repeated k levels | node count stays linear in k; repeats carry `:seen? true` and `:cycle? false` |
| N8 | Depth semantics | chain of 3 productions | levels *below the requested root*: `:depth 0` / `1` / `:full` give 1 / 2 / 3, for both `:cursor` and `:production` roots |
| N9 | Leaf kinds | a query; a `:no-output-types` rule; an `:unlinked-rule` rule; a zero-LHS rule | `[]` + `:type "query"`; `[]` + no-outputs; `[]` + `:outputs :unknown` (not plain leaf); `[]` — all present **at `:depth 0`** |
| N10 | Retract-only producer | `T` with only a retracting producer | the `T` node has one child with `:via :retract` (retract-only is not a leaf; no `:external?` flag restates it) |
| N11 | Ordering | several producers/consumers, both directions | exact vectors match §2.2: name-sorted production children, declaration-order `:fact-type` children, name-sorted `:matches`, `:vias` order |
| N12 | Errors | unknown production; empty token; `:depth -1`; `:ancestors ["nope/nope"]`; plus `:direction :sideways` / `:node :kind :fact-type` as shape cases | `{:error …}` from the operation for what the schema cannot express; `s/check` rejects the shape cases |
| N13 | Scoped RHS callsites | two rules share a constructor token but resolve it to different types | global root = first name-sorted global type; scoped inside a rule = that rule's type |

There is no `:polarity` test: v1 emits none (§2.3).

#### R — JVM registry mode (`registry_server_test.clj`; `server/start-system! {:registry …}` + `client/fact-type-provenance`)

| # | Root | Expected |
| --- | --- | --- |
| R1 | producer, cursor `KW` | children `la/app-outcome-approved?`, `la/app-outcome-denied?`, `la/app-outcome-pending?`; each `:via :insert`, `:matches [AO]`, `:bridge? true`, `:unit "loan-app-ruleset"` |
| R2 | consumer, cursor `AO` | includes `notice-approved-app` / `notice-denied-app` with `:matches [KW]`, `:bridge? true`, `:unit "loan-disposition-ruleset"`; includes `la/app-outcome-denied?` and `la/app-outcome-pending?` (the `:not`-as-consumer decision); `la/find-app-outcome` has `:type "query"` and `:children []`; `la/app-outcome-approved-args-demo` has `:children []` (no outputs) |
| R3 | producer, cursor `…loan_app_facts.Application` | **no error**; `:children []` |
| R4 | consumer, cursor `…loan_app_facts.DocumentCheck` | includes `ldr/dynamic-retract-stale-notice`, whose `…StaleDocumentNotice` child has `:vias [:retract]` (retract-only is not a leaf) |
| R5 | producer, `{:kind :production :name "la/app-outcome-denied?"}` `:ancestors []` | its `AO` child lists `la/app-outcome-denied?` `:cycle? true`; `approved?` / `pending?` present and expandable |
| R6 | consumer, cursor `AO` from **inside** `la/app-outcome-approved-args-demo` | that rule appears as a consumer and is not hidden (the §2.3.1 claim) |
| R7 | `navigate` regression | ordinary navigate targets carry `:unit` in registry mode |

#### L — JVM live session (`client_test.clj`)

| # | Case | Expected |
| --- | --- | --- |
| L1 | R1/R5 equivalents over `loan-app-session` | same names, **no `:unit` key** |
| L2 | Scoped RHS resolution (live) | a cursor on an RHS ctor token inside production `P` roots at `P`'s declared type, proving the scoped path works live; the divergent-callsite precedence itself is N13, because no fixture rule resolves one token to two types |
| L3 | Cursor inside a `defquery` | consumer provenance works (no "queries have no RHS") |
| L4 | `:source :var? true` | production nodes carry var metadata like `navigate` targets |
| L5 | No system registered / internal exception | `{:error …}`, same as `client/navigate` |

#### B — bb parity (`editor_client_bb_test.clj`)

| # | Case | Expected |
| --- | --- | --- |
| B1 | R1–R5 over the same selection via `--provenance` | `=` to the JVM registry answer after stripping `:source` (bb is always `:var? false`) |
| B2 | Variant unit | variant answers match mainline, as the existing navigate variant test does |
| B3 | `:full` guard | the R2 root at `:depth :full` finishes, and its node count equals the JVM count |

#### E — Emacs (`clara-explorer-test.el`)

| # | Case | Expected |
| --- | --- | --- |
| E1 | `--prepare-query` | sends no op; returns `:input` carrying `:production` + structural `:side`; works inside a `defquery` |
| E2 | Render from recorded EDN | given a stored R2-shaped response, the rows/labels are right: `via :loan-app/application-outcome` from `:matches`/`:bridge?`, `:type-short` beside dim `:type`, `@loan-disposition-ruleset`, `(query)`, `↻ cycle` — no fact-type name shortening in the elisp |
| E3 | Sibling key collision | the same production under two fact types toggles independently |
| E4 | Pre-expanded depth | a `:depth 1` response renders expanded with no extra fetch |
| E5 | `TAB` request shape | sends `:ancestors` = path production names minus self; sends nothing for cycle, `:message`, `:outputs :unknown`, or empty-leaf rows; a `:seen?` row expands on demand |
| E6 | Errors | `{:error …}` and bb non-zero exit render as message rows, for the root and for an expansion |
| E7 | Transports | provenance op → `--provenance` on bb and `client/fact-type-provenance` on nREPL (the POC's `hierarchy-lhs-producers-transports`, renamed) |
| E8 | Navigate unchanged | the existing `navigate-*` tests pass untouched after step 7 |

Step 7 additionally pins the wrapper-head fallback: point on `:not`/`:and` or on
the wrapper's opening bracket resolves to the first child condition's type
(`lhs-type-not-wrapper-head-…`, `…-bracket-…`, `lhs-type-and-wrapper-head-…`).

Step 8 implements this matrix as `provenance-row-labels-render-the-contract-test`
and `provenance-labels-use-contract-short-names-and-markers-test` (E2),
`provenance-toggle-is-keyed-by-full-path-test` (E3),
`provenance-pre-expanded-depth-needs-no-fetch-test` (E4),
`provenance-tab-request-shape-test` (E5), and
`provenance-request-turns-errors-into-message-nodes-test` (E6). The automated
tests exercise the row/label/request seams; the interactive view (side window,
`RET` jump) is smoke-tested by loading the file in a real Emacs.

## 7. Progress log

Checkpoints, not a diary. Update in place as work lands.

- [x] Audit the POC and separate the idea from its implementation
- [x] Decide terminology: fact type provenance, with producer/consumer directions
- [x] Decide both directions ship; consumer semantics validated from the
      rehydrated closures
- [x] Decide no `lsp-treemacs`; built-in `tabulated-list-mode`
- [x] Decide single-file Emacs implementation for now
- [x] Decide `:matches` drives `via <type>` only when it differs from the node
- [x] Decide short fact-type display names are contract data, not editor logic:
      `:type-short` on fact-type nodes, `{:name :short}` entries in `:matches`,
      and `:bridge?` for the `via` decision; the elisp shortener is deleted
- [x] Decide consumer children are inserts **and** retracts, distinguished by
      `:vias`; a query has no children, a retract-only production is not a leaf
- [x] Decide default depth `0`, with `:full` bounded by `:cycle?` + `:seen?`
- [x] Decide global closures + `:cycle?` + `:seen?`; example in §2.3.1
- [x] Decide `:not` negation nodes are treated as consumers (and cursor on `:not` resolves inner type)
- [x] Decide to fix composed `:unknown-fact-types` defect in `shared/compose.clj` as part of this work
- [x] No Neovim in this branch; contract and editor layering keep it a renderer
- [x] Fold both review rounds into this doc: `:seen?`, `:unit` plumbing, cursor
      resolution, root `:production` semantics, producer dedupe, leaf kinds,
      Emacs path keys, and the concrete test matrix (§6.1). This doc now stands
      alone; the review docs are superseded.
- [x] 1 Rename/delete POC vocabulary — `lhs-producers` (navigate, schema, client,
      bb `--lhs-producers`, its tests) and the elisp treemacs view are gone;
      only subtype-sense "hierarchy" names remain
- [x] 2 Fix composed `:unknown-fact-types` + `:unit` on `ProductionDep` /
      `NavigateTarget` — `->composed-slim` now subtracts directly-referenced
      types; `_compose` `meta.edn` regenerated (manifest churn reverted, only the
      slim block kept); `compose_test` pins both bridge types `:known true` and
      dep `:unit`; registry-mode `navigate` carries `:unit`, live mode omits it
- [x] 3 Shared `fact-type-provenance` (both directions, bridge, `:cycle?`, `:seen?`, depth) —
      `resolve-cursor-fact-type` + `type-name->short-name` + direction-aware builders in
      `navigate.clj`; `navigate_test.clj` pins N1–N13 over an analysis generated from the real
      `clara.explorer.test.rules.navigate-provenance-rules` rulebase
- [x] 4 Provenance schemas — `FactTypeProvenanceInput` / recursive node / result+response in
      `schema.clj`, N1–N13 run under `st/validate-schemas`
- [x] 5 JVM `client/fact-type-provenance` (live + registry tests) — same system/cache/log
      shell as `navigate`; R1–R6 + the existing R7 regression in `registry_server_test.clj`
      (composed two-unit selection, class tokens resolved via loaded fixture namespaces), and
      L1–L5 in `client_test.clj`
- [x] 6 bb `--provenance` + parity test — `--provenance '<selection>' '<input>'` answers
      `navigate/fact-type-provenance`; B1 compares the five registry-mode trees to the JVM answer
      (sources stripped), B2 compares a variant unit to its mainline, B3 pins the `:full` node
      count against the JVM and the process finishing
- [x] 7 Emacs `:not` wrapper fallback + `--prepare-query` + op runner refactor —
      `--prepare-query` gathers context/transport/token and sends nothing (the query
      guard now lives in the consumer navigate command); `--op-result` +
      `--op-code`/`--bb-provenance` dispatch both ops; `--edn-value` prints nested
      plists as maps; wrapper heads and brackets resolve the first child
- [x] 8 Emacs provenance view, both commands, built-in tree —
      `clara-explorer-provenance-mode` (`tabulated-list-mode`), two autoloaded
      commands, full-path-keyed `expanded`/`children` tables, inline seeding at
      `:depth > 0`/`:full`, `TAB` fetch at `:depth 0`, `RET` → `--goto`, `g`
      re-runs the stored root input, message rows for backend/transport errors;
      `RET`/`<return>` jump, stale rows ask for a refresh, the ns fallback
      reports a namespace that is not on the REPL's classpath, and `g` re-runs
      the root through `revert-buffer-function` rather than a private binding
- [x] 9 Docs + bb header + `editor/AGENTS.md` — the provenance contract, node
      kinds, depth/cycle semantics, thin-editor rule, and the v1 no-polarity
      limitation are in `docs/explorer-editor-navigation.md`; the Emacs
      commands + `tabulated-list-mode` view/keys/defcustoms are in
      `docs/explorer-editor-navigation-emacs.md`; the Neovim doc records that
      the contract is ready and a renderer is the only remaining work;
      `editor/AGENTS.md` gains the transport table, the provenance section, and
      the babashka `.cpcache` sandbox note; the `editor-client.bb` header already
      documents `--provenance`
- [x] 10 Full verification — `explorer` `make test` / `lint` / `format-check` /
      `reflection-check` / `bb-smoke-test` and `editor/emacs` `make test`
      (Tier 2), `make test-tier1`, `make check-elisp` all green; the §8
      production-root and `:depth :full` consumer smokes match the expected
      shapes
- [x] 11 Review 1 folded in (`fact-type-provenance-neom-review-1.md`) — see §7.1
      for the per-item disposition. Correctness bugs 1.1–1.8 fixed on both
      backends plus the Emacs view; the test-matrix gaps in §2 closed; the
      `clojure-engineering` and Elisp cleanups in §3–§4 applied; the docs in §5
      resynced (including `ProductionDep :unit` in the graph API and the UI
      types); the §1.9 sandbox note was rewritten around a verified
      `CLJ_CONFIG` workaround

- [x] 12 `clara.explorer.server.navigate` naming audit — the provenance half was
      already `->`/`get-` shaped, but the older `navigate` half was not:
      `get-production-summary` (accessor), `->type-name-set`,
      `->declared-lhs-type-names`, `->declared-rhs-type-names`,
      `->global-producer-targets`, `->global-consumer-targets`,
      `->scoped-producer-targets`, `->scoped-consumer-targets`,
      `->global-callsite-resolved-types`, and `navigate-lhs` / `navigate-rhs` for
      verb-first consistency with `navigate-scoped` / `navigate-global`. Also
      converted the remaining `str` placeholder errors in that half to `format`
      and named the `t` mapcat parameter `type-name`. Output-identical; all
      suites, lint, formatting and the bb smoke test stay green. Left alone on
      purpose: the 4–5 arity helpers keep positional `(runtime analysis …)`
      arguments (they are private, called twice each, and a map-arg refactor
      would add construction for no clarity gain over the existing `ctx` maps in
      the provenance half).

- [x] 13 Review 2 remaining findings closed
      (`fact-type-provenance-neom-review-1.md`) — the two test gaps (assertions
      on the file-buffer fallback's messages; the §1.7 scoped-RHS global
      fallback and the omitted-`:caller-ns` namespace fallback) plus the three
      micro-nits (`error` on both transports for an unknown `op`,
      `->scoped-rhs-candidates` taking `resolve-ns`, `format` in the bb node
      message). Each new assertion was confirmed to fail with the fix reverted.
      `explorer` `make test`, `lint`, `reflection-check`, `format-check`, and
      `bb-smoke-test` all green (with `CLJ_CONFIG`), and
      `editor-client-bb-test` ran rather than skipping; `editor/emacs` Tier 1 and
      Tier 2 both green.

- [x] 14 Reported bug: provenance `RET` could search and move point in an
      unrelated buffer — see §7.2. `editor/emacs` Tier 1 and Tier 2 green,
      byte-compile clean.

- [x] 15 Reported bug: provenance `RET` into a namespace loaded from a
      sesman-linked repo opened a dired buffer, and later jumps failed with "No
      linked CIDER sessions" — see §7.3.

- [x] 16 Emacs `clara-explorer-production-macros` (alist macro name → `rule` |
      `query`, default `defrule`/`defquery`) replaces the hardcoded heads in
      cursor context (`--production-kind`, `--def-head-p`) and in the jump
      search (`--fallback-head-regexp`). The jump head is now an optional alias
      plus an exact listed name, so a customized list replaces the defaults
      instead of matching any head that ends in a listed name. The anywhere-in-file
      whole-symbol fallback is unchanged and stays last. Neovim gained the same
      table as `g:clara_explorer_production_macros` in its port (item 17's
      companion log), so neither editor hardcodes the heads.

- [x] 17 Emacs `clara-explorer-source-roots` — the last step of
      `--locate-production`, after the REPL and open buffers: the namespace is
      munged to `<ns path>.clj[c]` and searched at any depth under each root
      (`directory-files-recursively`, shallowest first). Dot-directories and
      `clara-explorer-source-roots-skip-directories` (default `node_modules`,
      `target`, `out`) are not entered, since compiled `.cljc` copies share the
      source's `ns` form. A candidate is used only when its `ns` form names the
      namespace (rejected candidates' buffers are killed). `nil` (default) means
      the parent of the REPL's `nrepl-project-dir`; a list replaces it. Nothing is
      evaluated, and the registry artifacts stay free of file locations. About
      0.6s warm across over a hundred sibling checkouts, paid once per namespace (the open
      buffer answers afterwards). An earlier fixed two-level glob (0.05s) was
      dropped because rulesets nest deeper than `<checkout>/<source dir>`. The
      jump search's head regexp is built with `rx-to-string`. The Neovim port of
      items 14–17 plus the provenance view landed separately on the same branch;
      see `fact-type-provenance-nvim-progress.md`.

- [x] 18 Branch verification after the Neovim port — the full §8 sequence is
      green on the branch as it stands: `explorer` `make test`, `lint`,
      `reflection-check`, `format-check`, and `bb-smoke-test` (with
      `CLJ_CONFIG=explorer/target/cljconf`); `editor/emacs` `make test-tier1`,
      `make test` (Tier 2 via eldev), and `make check-elisp`; `editor/neovim`
      `make check`. The `editor-client-bb-test` provenance parity tests run
      rather than skip when `bb` is on `PATH`.

- [x] 19 Kimi review 1 disposition — see §7.4. Transport pinning on both
      editors, Neovim's failed-search cursor restore and first-non-blank
      landing, the class-like short-name guard, `:depth` reporting, and the
      doc/style nits; the REPL-free entry gate and the async request guards are
      recorded as deferred rather than pulled into this branch.

- [x] 20 Kimi review 2 follow-ups — see §7.5. Phase 0 of the REPL-free plan
      (tuple tokens on the existing connected/bb paths) landed as an
      independently useful correctness slice, together with the Neovim
      stale-response guard and the jar-URL boundary tests/docs. The isolated
      tuple-registry parity test and shared cross-editor label fixture close
      the two remaining test gaps.

### 7.1 Review 1 disposition

Review: `docs/planning/fact-type-provenance-neom-review-1.md`.

Accepted and fixed:

- 1.1 bb variant test — `->>` put `get-in`'s map last, so both sides were
  `#{}`. Now reads `[:node :children]` off each answer, asserts neither answer
  is an error, and asserts the mainline layer is non-empty.
- 1.2 leaf handling — a leaf is now decided before `:seen?`/depth
  (`->production-leaf`), so `:outputs :unknown` survives `:depth > 0` / `:full`
  and repeated leaves never gain `:seen?`; `->production-root-node` applies the
  same leaf rule. Pinned at `:depth 0/1/:full`, with a repeated zero-LHS
  producer leaf, and with leaf `:production` roots.
- 1.3 `--goto-fallback` — the `condition-case` error handler now returns early,
  and a still-current origin buffer is only searched when it actually visits the
  target namespace (`--buffer-visits-ns-p`). Pinned with a file buffer visiting
  another ns (point unmoved, classpath message) and with a signalling
  `cider-find-ns`. (§7.3 later removed `cider-find-ns` entirely; the guard and
  its pinned behaviour survive on the `cider-var-info` / `cider/ns-path`
  stubs.)
- 1.4 `TAB` re-expand — `--provenance-toggle-path` re-expands from
  `clara-explorer--provenance-children` (cached message rows still retry).
- 1.5 `--edn-value` — vectors print element-wise (before plist handling, so a
  vector of keywords is not mistaken for a plist).
- 1.6 tree buffer — the column cannot sort (`SORT` is `nil`) and the header
  names the direction (`Producer`/`Consumer Provenance`).
- 1.7 cursor resolution — scoped RHS callsites fall back to the global
  resolution, and an omitted `:caller-ns` falls back to the production's ns.
- 1.8 depth guard — anything that is neither `:full` nor a non-negative integer
  is refused. Verified that `st/validate-schemas` really is on in
  `navigate_test.clj` (a bad `:depth` throws `ExceptionInfo` there), so the test
  pins `s/fn-validation?` first, switches validation off around the guard
  (the bb/JVM-shell posture) and restores it afterwards.
- §2 test gaps — shortening/bridge-short test, chained k-level diamond,
  ordering additions (LHS declaration order, rules/queries interleaved,
  insert+retract child), B3 full equality plus a node-count guard that trips on
  the blow-up a path-only cycle regression would produce, E5
  `:seen?` fetch, realistic `:vias` label shapes, and the leaked visited buffer
  is killed.
- §3 `clojure-engineering` — docstring qualifiers/accuracy, `format` over `str`
  in the provenance errors and the client's internal-error maps, transducer
  `into`, fully-threaded `->producer-targets`, `p-name` instead of shadowing
  `name`, concrete vectors and `get-`/`->`/collect- helper names in tests, the
  misplaced bb comment, the unused `_production` binding, `empty?` on both
  type vectors, the empty-`matches` guard, and required `:children` on
  `:fact-type`.
- §4 Elisp — `plist-put` return value, `cl-loop collect` for ancestors, one
  serialization per call (`--op-code` takes the EDN), `pcase` on the op,
  `natnum`/`0` Custom types, one `--provenance-show` for refresh and display,
  no `shown above` marker while a seen row is expanded, and `<tab>` beside
  `TAB`.
- §5 docs — `ProductionDep :unit` in `docs/explorer-graph-api.md` and
  `ProductionReference.unit` in `ui/src/lib/types/api.ts`; editor-navigation
  header/`:children` notes; Emacs testing table; the
  `--provenance`/`--list-units` invocations in `persisted-artifacts.md`; the
  Commentary/transport/ns/bb header summaries.

Vetoed or corrected (handed back to the reviewer in
`fact-type-provenance-neom-review-1.md`):

- **1.4's "(even for rows seeded from `:depth 1` / `:depth :full`)" is wrong.**
  `clara-explorer--provenance-seed` puts every populated production path into
  both `children` and `expanded`, so the first `TAB` on a seeded row collapses it
  and sends nothing; the wasted re-fetch only happens after a collapse. The fix
  (cache check before fetching) covers all rows and is pinned by the new
  collapse-then-re-expand test.
- **1.2's prescription, applied literally, breaks termination.** Gating
  `seen?`/depth on the leaf result is right, but `expand?` must keep
  `(not cycle?)`: with the leaf short-circuit in place, dropping it let an
  on-path production expand forever (an immediate `StackOverflowError` in
  `provenance-cross-type-cycle-terminates-test`). Shipped form keeps the cycle
  guard.
- **1.2's "queries / `:no-output-types` rules are not gated by `->consumer-leaf`
  either" has no observable effect.** Both already answered `:children []`
  through `->production-children`, so the only real losses were `:unlinked-rule`'s
  `:outputs :unknown` and the spurious `:seen?` on repeated leaves. All leaf
  kinds are gated now anyway.
- **§3.5's `hierarchy-bridge?` guard is defensive, not a bug fix.** No reachable
  case makes `:matches` empty (the closure that produced the edge is exactly
  what `->type-matches` intersects), so the guard changes no behaviour; kept as
  belt-and-braces.
- **§6's branch-scope note needs no code change.** Widening the diff of
  `8d52e00` (stripping old plan-section labels from unrelated tests and Neovim
  files) was intentional; the edits are clean and the PR stays as one branch.

Also corrected in this doc's own bookkeeping: §3.3's four 2-arity `into` sites
were all genuinely 2-arity, so that critique was accepted in full (an earlier
note here wrongly called part of it a false positive). §1.9/§5.2 was likewise
accepted: the review's "redirect cache/home" hint is what shipped
(`CLJ_CONFIG=<writable dir>`), since `bin/bootstrap.bb`'s unconditional
`deps/add-deps` runs before any classpath override could matter.

Verification after review 1 (all green):

- `explorer`: `make test`, `make lint`, `make reflection-check`,
  `make format-check`, and `make bb-smoke-test` (with
  `CLJ_CONFIG=explorer/target/cljconf`) all green.
- `editor/emacs`: `make test-tier1`, `make test` (Tier 2 via eldev), and
  `make check-elisp` all green.
- `ui`: `svelte-check` clean over the `ProductionReference.unit` addition.
  (`ui/Makefile`'s `pnpm` invocation fails in this environment with a
  `mise`/pnpm `ENOENT: lstat /private/tmp/claude` error before it reaches the
  project — an environment fault, so the local `node_modules/.bin` binaries were
  used instead.)
- Smokes from §8: the `app-outcome-denied?` producer root carries
  `:unit "loan-app-ruleset"`, no `:matches`/`:via`, and `:cycle? true` on its own
  `ApplicationOutcome` child; the consumer `:full` tree is 25 nodes with five
  `:seen?` markers, `notice-approved-app`/`notice-denied-app` carrying
  `:matches [:loan-app/application-outcome]` + `:bridge? true` +
  `:unit "loan-disposition-ruleset"`, and both `find-*-outcome` queries as `[]`
  leaves.

### 7.2 Post-review bug: provenance `RET` picked the wrong buffer

**Reported:** with two windows open (the rules and something unrelated), `RET`
from the provenance view jumped correctly only while the rules window had been
visited last. After focusing the unrelated buffer and returning to the view,
`RET` moved point in the unrelated buffer, to a line that was not the rule.

**Root cause.** The `var? nil` fallback decided whether it may search the
current buffer with `clara-explorer--buffer-visits-ns-p`, which read
`cider-current-ns`. That function is connection-aware: for any buffer without
its own `ns` form it falls back to the connection's `cider-buffer-ns`, so while
the REPL sits in the target namespace **every** buffer answers the target ns.
`provenance-visit` had also re-selected the most recently used window before
jumping, so with the unrelated window most recent, the fallback searched *that*
buffer: `goto-char (point-min)` plus a whole-symbol search for the rule name,
landing on point-min or on a stray mention of the name. Reproduced end-to-end in
a scratch harness with a silently-failing `cider-find-ns`: the pre-fix build left
the selected window on `*unrelated*` with point moved onto the line
`rule-b appears here too`; the fixed build jumps to `(r/defrule rule-b …)` in the
rules file and leaves the unrelated buffer's point alone.

**Fix (all in `editor/emacs/clara-explorer.el`):**

- `clara-explorer--buffer-visits-ns-p` now takes an optional buffer and uses only
  buffer-local evidence: a Clojure file buffer whose own `ns` form names NS
  (`cider-get-ns-name`), never `cider-current-ns`. A doc buffer quoting
  `(ns NS)` is excluded by the Clojure-file test.
- `clara-explorer--goto-fallback` dropped its `origin` buffer: after asking
  CIDER to open the ns, it searches only when the now-current buffer really is
  NS's source, and reports the classpath hint (plus CIDER's own error, when it
  signalled) without touching point otherwise. It also no longer refuses to
  search when `cider-find-ns` signals but the buffer already is the source.
- `clara-explorer--navigation-window` (new) prefers the window already showing
  NS's source (found by `clara-explorer--ns-source-buffer`), else the MRU
  window; `clara-explorer--goto-production` (new) re-selects it, pushes the jump
  *before* the selection moves, and restores the selection when the jump fails,
  so a production the REPL cannot open leaves the user in the provenance view.
- `clara-explorer--goto` returns whether the jump happened and takes a `NO-PUSH`
  argument; `clara-explorer--search-production-form` (new) restores point when
  the form is not found.

**Tests:** `provenance-goto-fallback-ignores-the-connections-namespace-test`
(fails on the pre-fix guard),
`provenance-visit-jumps-from-the-sources-own-window-test` (two real windows; the
MRU window is explicitly the unrelated one),
`provenance-visit-restores-the-selection-when-the-jump-fails-test`, and
`provenance-visit-pushes-the-jump-before-changing-windows-test`; the two
existing file-buffer fallback tests now stub `cider-get-ns-name`. Reverting the
guard and the window choice fails three of them.

### 7.3 Post-review bug: `RET` into a sesman-linked repo

**Reported:** in a composed registry tree, `RET` on a production whose namespace
came from another repo opened a dired buffer of the right source directory,
even though that namespace was loaded into the session (`cider-load-buffer` from
the linked repo). Afterwards, jumps into the main repo sometimes failed with
`could not open …: No linked CIDER sessions`, until the user revisited a buffer
from the main repo.

**Root cause** (confirmed against the live REPL):

- The namespace was loaded from a checkout that is not on the REPL's classpath.
  `io/resource` and orchard's `canonical-source` are empty for it, so
  `cider/ns-path` answers `""`. `cider-find-ns` passes that to
  `cider-find-file`, which expands it to `default-directory` and visits the
  directory in dired. The loaded var's metadata does carry the absolute
  `:file` and `:line`.
- `--goto-production` selected the MRU window *before* calling CIDER, so
  `cider-find-ns` resolved its session from that window's buffer. After one bad
  jump that buffer was the dired buffer, which has no linked session, hence the
  intermittent "No linked CIDER sessions". Restoring the selected window did not
  undo the buffer switch, so the dired buffer stayed in the window.

**Fix (`editor/emacs/clara-explorer.el`):**

- The source is located before anything is displayed
  (`--locate-production`). The order is: the loaded var's `info` (`cider-var-info`,
  for any node, not only `:var? true`); then `cider/ns-path`, with empty paths,
  REPL buffer names, and missing files refused before `cider-find-file`; then an
  already-open buffer whose `ns` form names the namespace.
- REPL requests run with the view's stored REPL (`:conn` on the query) current
  (`--call-with-repl`), never the target window's buffer.
- Only a found source pushes the jump, selects the window, and displays the
  buffer (`--jump-to-production`). A reported line is trusted only when the rule
  name is on it; otherwise the buffer is searched. The opened buffer is pinned to
  the REPL via `cider--pin-repl-if-out-of-project` when that exists, as
  `cider-jump-to` does.
- `cider-find-ns` is no longer used. `--navigation-window` takes the found buffer
  instead of the node.

**Tests:** `provenance-visit-jumps-to-a-loaded-var-off-the-classpath-test` (the
reported case: ns-path `""`, var info names the file, an unlinked buffer in the
MRU window, every request made in the stored REPL, the buffer pinned),
`provenance-visit-changes-nothing-when-the-production-is-not-found-test`
(replaces `…-restores-the-selection-…`),
`provenance-goto-searches-when-the-reported-line-drifted-test`,
`provenance-goto-uses-an-open-source-buffer-when-the-repl-fails-test`, and
`provenance-navigation-window-prefers-the-sources-own-window-test` (renamed from
`provenance-visit-jumps-from-…`). The `cider-find-ns` stubs in the existing
fallback tests became `cider-var-info`/`cider/ns-path` stubs, and the
missing-namespace test asserts that `""` never reaches `cider-find-file`.

### 7.4 Kimi review 1 disposition

Review: `docs/planning/fact-type-provenance-kimi-review-1.md`.

Accepted and fixed:

- **1.1 transport probe per expansion / silent flip.** A view now pins the
  transport resolved when it opens, and re-resolves only on an explicit
  refresh (Neovim `R`, Emacs `g`). Neovim's `provenance.request` takes
  `opts.transport` / `opts.on_transport`; `open_root` and `refresh` pin the
  answer, `toggle` reuses it. Emacs `clara-explorer--provenance-refresh-query`
  re-resolves the stored query's transport (falling back to the stored one if
  the probe signals). New tests: `provenance.request` reuses a pinned transport
  and reports the resolved one; the view pins at open and reuses it on `<Tab>`;
  `R` clears and re-resolves; Emacs `provenance-revert-reresolves-the-transport-test`.
- **1.2 schema docstring.** `FactTypeProvenanceInput` now says the schema cannot
  express unknown names / unknown ancestors, that `:depth` stays permissive on
  purpose, and that the operation rejects a negative depth.
- **1.3 dotted names.** `type-name->short-name` shortens only a
  `class-like-type-name` (dot-separated Java identifier segments), so the
  `symbol[...]` diagnostic wrapper is never mangled (`symbol[com.example.Foo]`
  no longer becomes `Foo]`). `provenance-display-short-names-test` pins it.
- **2.1 shared jump doc.** `docs/explorer-editor-navigation.md` now separates
  var-backed *navigate* targets (each editor's definition lookup) from non-var
  navigate targets and every provenance jump (locate first, then show). No
  behavior change: both editors were already consistent.
- **2.2 failed Neovim search.** `jump.show` saves `winsaveview()` before `gg`
  and restores it when neither search finds the form, so a failed jump leaves
  point where it was. New test `restores the view when neither the line nor the
  search finds the form`.
  *Partially rebutted:* Emacs's own search-miss message
  (`clara-explorer--search-production-form`) carries no remedy either — only the
  locate-failure path (`--report-unlocated`) does — so Neovim's message is at
  parity. Neovim's separate "cannot open" refusal (a located path it cannot
  display) has no Emacs counterpart and stays a deliberate guard.
- **2.7 depth parsing.** `provenance.depth()` reports an invalid configured
  value once (`vim.notify_once`) and uses `0`; a fractional value is no longer
  silently floored. Pinned in `provenance.depth`.
- **3.1 first non-blank.** A trusted reported line lands on the first
  non-blank column, matching Emacs's `back-to-indentation`. Pinned in
  `jump.show`.
- **3.4 `R` untested.** The Neovim view now tests that `R` re-runs the stored
  input and re-resolves the transport.
- **3.5 docstrings.** `provenance.lua` dropped the cross-file "progress §3"
  reference; `clara-explorer--edn-map`'s docstring records the nil/false
  conflation (elisp has one value for both).

Verified, no code change:

- **1.4 `:seen?` scope.** `:seen?` is per-response and deliberately includes the
  root production (it *was* expanded in this response) and excludes a cursor
  root's own fact type (only productions are tracked). That is the documented
  bound; the root-kind asymmetry is intended. (§1.5 has no section in the
  review; §1.6 is the verified bb-dispatch note.)
- **1.6 / 2.6 / 3.3.** bb dispatch shape, message-row parity, and the
  `settled` flag are correct as reviewed.
- **2.3 / 2.4.** The `q` vs `R` differences are deliberate and now stated per
  editor page (buffer/cache lifetime included), and `R`/`g` reset scope matches.

Recorded as deferred (not this branch):

- **2.5 bb requires a connection.** Entry (`provenance.open` / `--prepare-query`),
  transport probing, and token resolution all need a REPL today. The
  user-facing docs now say so; making it REPL-free is the separate
  [`repl-free-navigation-plan.md`](./repl-free-navigation-plan.md) item.
- **3.2 no in-flight / request-generation guard.** Two quick `<Tab>`s can issue
  two fetches, and a slow refresh can overwrite a newer one. The end state is
  consistent (same input, idempotent cache), so this stays a low-priority
  follow-up rather than adding concurrency state here. *(Closed later by F2 in
  §7.5.)*
- **3.4 cross-editor label fixture and the jar/zipfile test.** A shared
  rendered-response fixture spanning the Emacs and Neovim suites, plus a test
  for `zipfile_url`'s version gate, is follow-up test work. Neovim's zip plugin
  is present in supported versions and `zipfile_url` already selects the
  supported URL syntax, so no runtime gap is open today. *(Both test items
  were closed later in §7.5.)*

### 7.5 Kimi review 2 disposition

Review: `docs/planning/fact-type-provenance-kimi-review-2.md`.

Accepted and fixed:

- **F1 phase-0 tuple-token correctness.** Implemented as an independently
  releasable slice (no offline command entry, no static `ns`-form resolver, no
  editor connection-gate changes):
  - `server/tokens.clj` now carries the shared `contains-auto-keyword?` scanner
    (strings and character literals skipped, token boundaries respected);
    `tokens` is `:clara-rules-explorer/bb-loaded` and therefore part of
    `make bb-smoke-test`.
  - The canonical `editor-resolve-form.clj` returns `pr-str` for successfully
    read vectors/maps, and returns nil for a token carrying `::` when the
    caller namespace is missing. Its inline scanner is deliberately
    dependency-free (the template must eval on a plain project REPL) and is
    kept line-for-line with `tokens/contains-auto-keyword?`; the sync test still
    keeps the Emacs/Neovim copies byte-identical.
  - `client/read-token` applies the same scanner instead of the old
    starts-with-only check; `bb editor-client.bb` treats any auto-keyword token
    as unresolvable rather than reading it in bb's own namespace.
  - Tests: `tokens_test` (scanner), a shared
    `token-scan-fixtures` corpus run through both the scanner and the resolve
    form, an aliased-`::` test (`::laf/document-check` through the loaded ns),
    extended `test-editor-resolve-form` (`[:previous ::thing]` loaded/unloaded,
    `[:x "a::b"]`, maps, literal-keyword tuples), a direct `read-token` test,
    and the bb raw-tuple test. Z7 is pinned by
    `editor-client-resolved-tuple-matches-jvm-test`: a one-unit temporary
    registry under `explorer/target/`, written through the real artifact parts
    and compose path, compares bb and JVM answers for navigate and provenance
    in both directions without changing the checked-in `rules-annos` counts.
- **F2 stale Neovim responses.** `provenance.lua` now carries an epoch per view
  (bumped by `open_root`, `refresh`, and `load`) and a per-path pending request
  id. Root/expansion/transport callbacks require the buffer's view, the epoch,
  and (for expansions) the pending id to still be current; a second `<Tab>` on
  a pending row sends nothing. Five specs pin out-of-order roots, an expansion
  superseded by `R`, duplicate `<Tab>`s, independent paths, and a wiped buffer.
- **F4 jar URL boundary.** `jump_spec` now covers both `zipfile://` and the
  older `zipfile:` syntax and a malformed `jar:` URL, and the Neovim doc records
  that jar sources go through the zip plugin while filesystem/source-root jumps
  do not.
- **F3 shared label fixture.** `editor/test-resources/fact-type-provenance/labels.edn`
  carries one consumer response and its expected plain-text rows. Emacs Tier 2
  and the Neovim suite both render that response and compare the complete row
  vector, covering bridge/unit/leaf/retract/cycle/seen markers and pre-expanded
  fact-type children. The Emacs case uses the existing real-parseedn gate;
  Tier 1 skips it, and the tier banner no longer hardcodes a skip count.

## 8. Verification

```bash
cd explorer
make test
make lint
make reflection-check
make format-check
make bb-smoke-test

cd ../editor/emacs
make test-tier1
make test
make check-elisp

cd ../editor/neovim
make check
```

Then a direct smoke check of the new contract over the composed two-unit
registry — producer root on `app-outcome-denied?` (the rule that self-loops
through `ApplicationOutcome`):

```bash
bb explorer/bin/editor-client.bb --provenance \
  '{:root "explorer/test-resources/rules-annos" :units [{:repo "loan-app-ruleset"} {:repo "loan-disposition-ruleset"}]}' \
  '{:node {:kind :production :name "clara.explorer.test.rules.loan-app-rules/app-outcome-denied?"}
    :direction :producer :depth 0 :ancestors []}'
```

Expect: a root `:production` node with `:unit "loan-app-ruleset"` and **no**
`:matches` / `:via` / `:bridge?` (no parent type); its `ApplicationOutcome`
fact-type child carries a `:production` child `…/app-outcome-denied?` with
`:cycle? true`; the `app-outcome-approved?` / `app-outcome-pending?` siblings
are expandable, with `:matches` naming the record (`:bridge? true`).

And the consumer `:cursor` form at `:depth :full`:

```bash
bb explorer/bin/editor-client.bb --provenance \
  '{:root "explorer/test-resources/rules-annos" :units [{:repo "loan-app-ruleset"} {:repo "loan-disposition-ruleset"}]}' \
  '{:node {:kind :cursor
           :input {:caller-ns "clara.explorer.test.rules.loan-app-rules"
                   :token "clara.explorer.test.rules.loan_app_rules.ApplicationOutcome"}}
    :direction :consumer :depth :full :ancestors []}'
```

Expect: `…/notice-approved-app` and `…/notice-denied-app` with
`:matches` naming `:loan-app/application-outcome` (`:bridge? true`), the
fact-type nodes carrying `:type-short`, and `:unit "loan-disposition-ruleset"`;
`la/find-app-outcome` as a `(query)` leaf; `:seen?` markers where the DAG
reconverges.

The `:depth :full` run is also the size guard: it must finish well inside the
bb process budget, and B3 pins its node count so a regression that reintroduces
path-only cycle detection shows up as a count blow-up rather than a timeout.

If `make bb-smoke-test` fails because `bin/bootstrap.bb` cannot read
`~/.clojure/.cpcache` (a sandbox restriction, not a code defect), say so and run
the CLI against an explicit classpath instead; record the workaround in
`editor/AGENTS.md` as part of step 9.

## 9. Decisions (all resolved)

- Umbrella name: `fact-type-provenance`.
- Unbounded depth spelling: `:depth :full`, bounded by `:cycle?` (same path) and
  `:seen?` (already expanded earlier in the same response). No node budget.
- Input is strict: `:depth` required (integer ≥ 0, or `:full`), `:ancestors`
  required, `:node :kind` limited to `:cursor` / `:production`.
- Consumer-child presentation: one `:fact-type` node per type with `:vias`.
- Producer-child presentation: one `:production` node per production, `:via
  :retract` when it both inserts and retracts, `:vias` keeping both.
- Consumer leaves: query `[]` (`(query)`), `:no-output-types` rule `[]`
  (`(no outputs)`), `:unlinked-rule` `[]` + `:outputs :unknown`
  (`(outputs unknown)`), retract-only has retracted-type children.
- `:not`/`:exists`/accumulator matches: treated as consumers (and as upstream
  LHS children in the producer tree); cursor on a logical wrapper resolves the
  inner type. v1 emits no `:polarity` label and documents that limitation.
- Composed `:unknown-fact-types` defect: fixed in `shared/compose.clj` in Step 2.
- `:matches` shown only when `:bridge?` is true, which the backend decides;
  short names ride in the contract (`:type-short`, `:matches` `:short`), never
  derived in an editor. Production unqualified names are the exception: they
  are mechanical prefix removal from `:ns`, so v1 keeps that in the editors.
- Ghost / hierarchy-only types are valid roots; nothing special-cases them.

## 10. Deferred

- **Neovim renderer** — done; see
  [`fact-type-provenance-nvim-progress.md`](./fact-type-provenance-nvim-progress.md).
  It is a renderer only: no Clojure change was required.
- **LSP integration** — explicitly out of scope for this work.
- **REPL-free bb token resolution** — the enabling change for running without
  CIDER/Conjure at all. Not needed for this feature; it remains a separate
  follow-up.
- **`:unqualified-name` on navigate targets and production nodes** — additive
  and response-only: `ProductionDep`s are rebuilt from name strings on
  rehydrate and never persisted (`dep-graph.edn` holds fq-name sets,
  `production-index.edn` holds production summaries, and slim drops the
  fact-type usage vectors). The editors derive the value from `:ns` today, so
  v1 leaves it there; adopt the field when the second renderer is touched.
- **`:name` semantic cleanup** — on production shapes `:name` holds the
  *qualified* name while Clojure's `name` is the unqualified part, and `:type`
  is the production kind. Renaming (`:name` → `:fq-name`, `:name` for the local
  part, `:type` → `:kind`) touches persisted artifacts (`production-index.edn`,
  `dep-graph.edn` keys), the HTTP graph API, the UI types, both editors, and
  `route-id` inputs — its own change, with a migration path.
- **`:polarity` labels** (`:positive` / `:negated` / `:exists` / `:accumulated`)
  on production nodes — §2.3 ships without them. Adding them means reading the
  persisted `production-conditions.edn` part in `bin/editor-client.bb`, which is
  its own change with its own parity test.
