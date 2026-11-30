# Review: fact type provenance (kimi review 2)

Scope: re-check of the review-1 disposition at `d97ecbd` (`pass 7 fixes`),
including the new transport pinning, jump behavior, display-name guard, depth
validation, and tests. Companion to
[`fact-type-provenance-kimi-review-1.md`](./fact-type-provenance-kimi-review-1.md).

## 1. Bottom line

The in-scope review-1 findings are addressed. I found no new blocking defect in
the fixes, and I am not reopening the accepted rebuttals (`:seen?`, `q`/`R`, the
message-row behavior, or the `cond->` style suggestion).

My earlier "no further changes needed" response was too broad: it should have
said **no further changes needed for the review-1 branch fixes**. The deferred
items remain actionable. Two deserve a stronger rationale than review 1 gave
them:

1. The REPL-free plan starts with **existing tuple-token correctness bugs** on
   the current connected/bb paths. That phase is a bug fix, not merely part of
   the larger offline feature.
2. The Neovim request-generation guard prevents **an old response overwriting a
   newer tree**. It is not only about duplicate fetches converging on identical
   cached state.

Neither requires reopening the completed transport/jump/display fixes. The
first is the highest-value follow-up; the second is a small, contained async
correctness fix.

## 2. F1 — Split the existing tuple-token fixes out of the offline feature

**Priority: high-value correctness follow-up; actionable now.**

[`repl-free-navigation-plan.md`](./repl-free-navigation-plan.md) §3.1 already
documents verified current failures for tokens such as `[:previous ::thing]`:

- the shared editor resolve form discards the successfully read tuple and
  returns its raw text;
- JVM `read-token` can resolve a tuple containing `::` against the wrong
  namespace when the caller namespace is not loaded;
- bb can resolve `::` against its own namespace and produce `:user/thing`;
- consequently a tuple containing `::` currently works only over nREPL with the
  caller namespace loaded.

Deferring the whole REPL-free feature also defers these fixes. Phase 0 should be
scheduled independently; it does not require offline command entry, `:ns-form`,
or the static resolver.

### Scope

Implement only the plan's phase 0 / Z-matrix:

- `explorer/resources/clara/explorer/server/editor-resolve-form.clj`
  - return `pr-str` of successfully read vector/map forms;
  - return nil for a token containing `::` when the requested namespace cannot
    be found;
- `explorer/src/clara/explorer/server/client.clj`
  - apply the same "contains `::`" refusal in `read-token`, not just the
    "starts with `::`" check;
- `explorer/bin/editor-client.bb`
  - refuse unresolved tokens containing `::` rather than reading them in bb's
    own namespace;
- add the small shared scanner from the plan so `::` inside strings and
  character literals does not trigger the refusal;
- preserve the JVM test that keeps the editors' resolve-form copies in sync.

Do **not** add static `ns`-form resolution or remove either editor's connection
gate in this slice.

### Acceptance

The plan's Z1–Z8 cases pass, especially:

- `[:previous ::thing]` with the namespace loaded resolves to the serializer's
  `[:previous :my.ns/thing]` form;
- an unloaded namespace yields unresolved, never a type in `:user` or the
  client's namespace;
- `[:x "a::b"]` remains unchanged;
- bb accepts a tuple already resolved by the editor and answers the same tree
  as JVM registry mode;
- existing navigate and provenance behavior is unchanged for literal keywords,
  class names, and tuples without `::`.

Run the normal `explorer` quality targets and both editor suites because the
resolve form is shared. The larger offline feature can then proceed from the
remaining phases of the existing plan.

## 3. F2 — Ignore stale Neovim responses and serialize expansion per row

**Priority: medium; small contained fix in `editor/neovim/lua/clara-explorer/provenance.lua`.**

The review-1 disposition describes this as duplicate identical requests whose
end state is consistent. There are also stale-state cases:

- Open root A, then root B; if B answers before A, A's later callback calls
  `M.load` and replaces B's tree.
- Start an expansion, then press `R`; the old expansion callback can write its
  children and seed nodes into the reset state of the refreshed tree.
- Repeated `<Tab>` while an expansion is pending issues duplicate fetches
  because `expanded[key]` is only set when a response arrives.

The new `on_transport` callback shares the same view state, so a stale root
probe can also repin the transport after a newer root request. A request guard
should cover both the response and transport callbacks.

### Suggested implementation

Keep the state per view; no transport changes are needed:

- add `state.epoch`, incremented by every `open_root` and `refresh`;
- add `state.pending`, keyed by expansion path, holding a unique request id;
- capture the epoch (and request id for expansions) when issuing a request;
- in every response callback, require the buffer to be valid, the captured
  epoch to equal `state.epoch`, and — for expansions — the pending id to still
  be current before changing `children`, `expanded`, `root`, or `transport`;
- clear a row's pending entry when its current response settles, and do not
  issue another expansion while that row is pending.

`R` and a new root invalidate all older callbacks by advancing the epoch.
Collapsing an already expanded row remains synchronous and needs no request
state.

### Acceptance specs

Use manually captured callbacks rather than immediate stubs:

1. A then B, answered B then A: B's root and transport remain displayed.
2. Expansion started, then `R`, then the old expansion answers: no old child is
   inserted and the old expansion does not reopen a row.
3. Two `<Tab>`s on one collapsed row while pending: one backend request.
4. Two different expansions remain independent; each applies only to its own
   path.
5. Buffer wipe with a pending response remains a no-op.

Run `mise exec -- make check` in `editor/neovim`.

## 4. F3 — Add one shared plain-text label fixture for both editors

**Priority: low; parity regression protection, actionable now.**

Emacs E2 and Neovim P1 independently construct similar nodes and assert similar
labels. A shared fixture would make renderer drift visible without adding a
backend integration dependency.

### Suggested implementation

Add one EDN fixture, for example
`editor/test-resources/fact-type-provenance/labels.edn`, containing:

- one representative response tree;
- the expected plain-text rows in render order.

Include rows covering `:type-short` plus dim full type, `via …` from
`:matches`/`:bridge?`, `@unit`, `(query)`, `(no outputs)`, `(outputs unknown)`,
`(retract)`, `(insert+retract)`, `↻ cycle`, and `↑ shown above`.

Have `editor/emacs/test/clara-explorer-test.el` render the response with text
properties stripped, and `editor/neovim/test/clara-explorer/provenance_spec.lua`
render the same response to buffer lines. Both compare against the same
expected vector. Highlight faces/extmarks stay editor-specific and outside the
shared assertion.

### Acceptance

Changing a label on only one editor fails that editor's suite against the
shared fixture. Existing editor-specific highlight and interaction tests remain
in place. No backend or production-code change is required.

## 5. F4 — Pin and document jar-source URL handling

**Priority: low; isolated Neovim test/doc follow-up.**

`jump.lua`'s local `zipfile_url` has no direct test for its two URL forms or its
rejection of non-jar input. This is not a demonstrated runtime bug; it is a
small unprotected platform boundary.

### Scope and acceptance

- Test `jar:file:/…!/entry` with the zip plugin version above and below the
  syntax boundary, asserting `zipfile://…::entry` versus
  `zipfile:…::entry` respectively.
- Test malformed/non-jar input returns nil.
- Document that opening a production inside a jar uses Neovim's zip plugin and
  that ordinary filesystem/source-root jumps do not depend on it.

Expose the pure conversion narrowly for the spec, or exercise it through an
existing test seam; do not change URL selection behavior as part of this item.
Run `mise exec -- make check`.

## 6. Recommended order

1. **F1 phase-0 tuple fixes** — current wrong-answer/unresolved cases on shipped
   paths; independently releasable.
2. **F2 stale-response guard** — small async correctness fix with deterministic
   callback-order tests.
3. **F3 shared label fixture** — prevents future editor parity drift.
4. **F4 jar URL tests/docs** — low-cost boundary coverage.

The full REPL-free navigation feature remains governed by its existing plan;
this review only recommends releasing its phase-0 correctness fixes earlier.
