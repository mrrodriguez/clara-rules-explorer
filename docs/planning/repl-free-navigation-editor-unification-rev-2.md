# Review 2: Editor source-navigation unification

Follow-up review of the staged response to
[`repl-free-navigation-editor-unification-rev-1.md](./repl-free-navigation-editor-unification-rev-1.md)
and the updated implementation log in
[`repl-free-navigation-editor-unification-progress.md](./repl-free-navigation-editor-unification-progress.md).
No implementation code was changed in this review.

## 1. Overall assessment

The review-1 response addresses the requested coordinate coverage, corpus validation, semantic
sign-offs, and unknown-tag policy. There are no semantic reversals to request. Step 2 can proceed
with the coordinate and cursor decisions already accepted.

The main remaining design refinement is to keep the whole-file unknown-tag pre-scan
**best-effort and non-authoritative**. It must not reintroduce failures in later forms that streaming
`parse-next` is intended to ignore. The other items are staged-file cleanup, documentation
consistency, corpus-harness hardening, and implementation-time tests.

## 2. Unknown-tag pre-scan must not decide readability

### 2.1 Preserve the streaming guarantee

The accepted streaming design allows a complete production containing the cursor to resolve even
when a later top-level form is incomplete. A whole-file tag pre-scan must not break that guarantee.

For example:

```clojure
(ns my.ns)
(r/defrule foo [Application] => 1) ; complete; cursor is here

;; Later irrelevant text:
"unterminated ...
```

A later form could also contain more than the reader-map limit of 256 distinct tags. If either case
causes the pre-scan itself to return `:unreadable-source`, the pre-scan has made later irrelevant
text authoritative again, despite streaming being chosen specifically to avoid that behavior.

The implementation contract should therefore state:

- The pre-scan only seeds likely `:readers`.
- Scanner failure returns the readers collected so far; it does **not** return
  `:unreadable-source` on its own.
- Edamame determines whether the forms actually needed for navigation are readable.
- Reader limits should apply to tags needed by the operation where practical, not to arbitrary tags
  in later irrelevant forms.
- The pre-scan is an optimization, not a second Clojure parser on which correctness depends.
- The bounded on-demand restart path remains the correctness fallback when the scan misses a tag.

If making the pre-scan correctly understand reader conditionals, nested discards, namespaced maps,
and all dispatch forms causes it to grow into another parser, prefer the simpler bounded on-demand
restart path over maintaining that complexity.

### 2.2 Test the collected reader set directly

`ns-form/unknown-tags-before-production` proves the final navigation answer, but it cannot prove
that the tag inside `#_` was excluded from the seeded reader map. Registering that tag unnecessarily
would produce the same successful response.

Add focused tests for the scanner/reader-seeding function itself:

- `#beta/tag` and `#gamma/tag` are collected.
- `#alpha/tag` inside `#_` is not collected.
- Nested discarded forms are skipped correctly.
- Strings, comments, regex literals, and character literals do not produce false tags.
- Namespaced maps and dispatch forms such as `#?`, `#?@`, `#'`, `#{`, `#(`, `#=`, and `#_` are not
  misread as tagged literals.
- Unknown tags inside another tagged literal's value are handled deliberately.
- The 256/257-tag boundary produces the intended bounded behavior.
- The fallback restart limit is tested, using injection if a natural pre-scan miss is impractical.
- Malformed text after a complete target form does not break navigation.
- More than 256 tags after a complete target form does not break navigation merely because a
  whole-file pre-scan saw them.

A small instrumented test can also pin the normal path as one linear scan plus streaming parse,
with no operation restart when the scan succeeds.

## 3. Restore the unrelated staged review deletion

The staged response deletes:

```text
docs/planning/repl-free-navigation-rev-1.md
```

That is the older review for the original REPL-free-navigation branch, not the new
`repl-free-navigation-editor-unification-rev-1.md` review. It remains linked from
`docs/planning/repl-free-navigation-progress.md`, whose review-1 section points to that exact file.

Restore the older review unless its retirement is intentional. If retirement is intentional, update
the older progress document's link and review-history prose in the same change so it does not point
to a deleted artifact.

## 4. Documentation consistency cleanup

Two stale statements remain in `repl-free-navigation-editor-unification-progress.md`:

1. §14.1 still describes the corpus as **118 cases**; the review-1 response expanded it to **132**.
2. §14.3 still says current editors should differ on “exactly those two cases,” while §14.1 now
   correctly records **9 Emacs differences and 5 Lua token-semantic differences**.

Replace the second count with a reference to the §14.1 cross-check so the document does not maintain
two independently drifting totals.

The corpus defaults also have a small duplication:

- `corpus.edn` declares `:default-production-macros`.
- `clara.explorer.source-context.corpus` separately defines and uses
  `default-production-macros` when resolving cases.

Use the EDN value when loading the corpus, or remove the unused EDN key. Keeping both as independent
sources invites the same configuration drift this unification is intended to remove.

## 5. Corpus-harness hardening

### 5.1 Validate error-case shape

Add structural validation for the error side of the corpus contract:

- `:expect-error` must be one of the supported values, currently `:invalid-cursor` or
  `:unreadable-source`.
- An error case must not also carry a non-empty `:expected` success map.
- `:invalid-cursor` suppresses only the loader's cursor-bounds checks, as it does now; it must not
  suppress unrelated source, expected-key, or namespace-form validation.
- Explicit cursors must contain integer `:line` and `:column` values, including on error cases.
- Add negative tests demonstrating that malformed explicit cursor shapes are rejected even when
  `:expect-error :invalid-cursor` is present.

The existing integer checks already cover some of this. The refinement is to make the contract
explicit and pin it with negative tests rather than relying on incidental behavior.

### 5.2 Reconcile the pending-case policy

`no-reviewed-case-remains-pending` currently asserts that **no corpus case can ever be pending**,
while the corpus header reserves `:pending` for future use.

Choose one of these policies:

- Keep pending cases supported and scope the review assertion to the review-1 case IDs; or
- Remove the `:pending` mechanism and its now-unreachable tests/documentation if pending cases are
  no longer allowed.

The current combination works for this exact snapshot but is contradictory as a long-lived corpus
contract.

## 6. Implementation-time refinements for step 2 and later

### 6.1 Benchmark the real operation

Once `clara.explorer.server.source-context/->navigation-context` exists, point the shared benchmark
at it rather than relying only on `parse-string-all` measurements.

Measure:

- early, middle, and late cursors in the 10K-line fixture;
- elapsed time for pre-scan plus streaming parse plus context construction;
- retention for the `ns` form and selected top-level form rather than the full AST;
- operation restart counts in both normal and fallback cases.

This will demonstrate whether the implementation actually obtains the memory and streaming benefits
that motivated the design.

### 6.2 Add coordinate round-trip properties

For every insertion position in lines containing BMP text, astral characters, combining marks, ZWJ
sequences, and tabs, assert:

```text
public code-point position → internal UTF-16 position → public code-point position
```

is an identity. At each boundary, also assert that the resulting UTF-16 offset slices at the
expected source boundary.

These properties complement the example corpus by checking every valid column rather than only one
column per string. Keep invalid positions as explicit error tests.

### 6.3 Test recovery non-leakage directly

For every incomplete-form recovery case, assert more than the selected token:

- Returned `:ns-form` is byte-for-byte text from the original source.
- Returned tokens never contain synthetic closers.
- Every metadata-derived slice is within the original UTF-16 source length.
- Any clamped range still identifies the intended original form.
- A complete form before a later incomplete form never requires recovery of that later form.

These assertions pin the review-1 recovery constraints directly instead of relying on successful
context output to imply them.

## 7. Recommendation

Proceed with step 2 using the accepted public code-point/private UTF-16 design and the settled
semantic corpus. Before finalizing the unknown-tag implementation, record the pre-scan as
best-effort and non-authoritative as described in §2, with direct scanner tests and later-form
non-interference cases.

The staged review deletion and stale documentation counts should be corrected independently. The
remaining items can be implemented as focused test and benchmark hardening without another semantic
sign-off.
