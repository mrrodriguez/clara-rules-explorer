# Review 3: Editor source-navigation unification

Review of the staged step-2 implementation of
`clara.explorer.server.source-context/->navigation-context` against
[`repl-free-navigation-editor-unification-progress.md](./repl-free-navigation-editor-unification-progress.md).
No implementation code was changed in this review.

## 1. Overall assessment

The streaming architecture, public code-point coordinate contract, diagnostics, schemas, and shared
JVM/bb test setup are sound. The operation benchmarks provide useful evidence for the transport work
in step 3.

One correctness issue should block editor migration: fallback source spans can be assigned to the
wrong parsed node, causing incorrect tokens rather than a clean navigation miss. A second,
lower-severity streaming issue makes buffer namespace information depend on whether the cursor's
form precedes the first `ns` form. Performance observations should guide step-3 measurement but do
not require a redesign.

## 2. Blocker: fallback spans do not always identify the parsed node

### 2.1 Root cause

`annotate-children` pairs two sequences positionally:

- `child-values` traverses the **parsed** children;
- `child-spans` traverses the **lexical** children.

Those sequences are not always one-to-one:

- `#_`-discarded forms exist in source but not in the parsed value;
- reader conditionals contain multiple source branches but only the selected parsed branch;
- map iteration order is not guaranteed to remain source order as maps grow.

Symbols often conceal the problem because they implement `IObj` and already carry edamame
locations. Keywords, strings, numbers, and other non-`IObj` values depend on the fallback span and
are therefore exposed to any sequence mismatch.

The existing `#_` corpus case uses the symbol `Application`. Its native edamame location is correct,
so it does not exercise the vulnerable fallback path.

### 2.2 Reproduced behavior

The following results were reproduced against the staged implementation:

| Source situation | Actual result | Expected result |
| --- | --- | --- |
| LHS `[#_Ignored ::thing]` | `:token "#_Ignored"` | `:token "::thing"` |
| LHS string after `#_Ignored` | `:token "#_Ignored"` | the selected string token |
| RHS string after `#_Ignored` | no token | the selected string token |
| Props keyword after `#_Ignored` | `:side :lhs` and the whole props vector as token | `:side :rhs` and the selected keyword |
| `#?(:clj ::a :cljs ::b)` | the entire `#?` form as token | `::a` |
| String/keyword in a sufficiently large map | no token | the selected atom |

The props failure is especially important: an incorrect span first prevents the props element from
matching, after which fallback behavior returns a different token and structural side. This is a
wrong navigation request, not merely a less precise location.

### 2.3 Required design correction

Do not patch only `#_`. Establish this invariant:

> A fallback span may be assigned only when the source-child sequence is proven to correspond
> exactly to the parsed-child sequence.

Viable directions include:

- make span discovery account for reader elision and conditional selection, and stop relying on map
  iteration order;
- avoid eagerly annotating the whole tree and instead locate non-`IObj` nodes on demand within a
  known parent span;
- use another source-node representation that preserves exact positions for every value, if the
  current approach cannot establish the invariant without becoming a second parser.

If correspondence cannot be established for a collection, fail closed with no token rather than
returning text from a different source span. A missed navigation is recoverable; a wrong navigation
is misleading.

### 2.4 Required regression coverage

Add cases for non-`IObj` values in every token-selection path affected by the mismatch:

- discarded keyword and string fact types on the LHS;
- discarded string and keyword fact types on the RHS;
- discarded props elements, asserting both `:side` and `:token`;
- reader-conditional keyword and string fact types, including cursor positions in the selected
  branch;
- maps large enough to lose insertion-order iteration, with keyword and string targets;
- duplicate values, so a proposed value-based lookup cannot silently associate a span with the wrong
  occurrence;
- nested collections, ensuring a parent fallback cannot accidentally select a child or sibling span.

Run all of these on both JVM and bb. The expected assertion is exact source text and structural side,
not merely successful completion.

## 3. Namespace context can depend on cursor position

### 3.1 Behavior

Streaming stops when it finds the form containing the cursor. If that form precedes the first `ns`
form, the namespace is never read.

For example:

```clojure
"not an ns:
(ns fake.ns)"
(ns my.ns)
(defn f [] 1)
```

With the cursor in the first string, the staged operation returned the string token without
`:caller-ns` or `:ns-form`.

A cursor inside `(comment …)` before `(ns my.ns)` similarly returned no namespace context. A line
comment does reach the `ns` form through trivia scanning, so the two comment styles behave
differently.

`:caller-ns` and `:ns-form` are buffer-level facts in both current editors. Making them depend on
whether the cursor precedes the namespace is a behavioral regression and can also leave a production
unqualified when its form precedes a later `ns` form.

### 3.2 Recommendation and coverage

When the target form precedes the namespace, continue streaming only until the first `ns` form is
found, without retaining intervening ASTs. Alternatively, locate the namespace independently before
target-form analysis. Preserve the rule that a later incomplete form is irrelevant once both the
namespace evidence and target context have been obtained.

Add cases for:

- a top-level string before `ns`;
- `(comment …)` before `ns`;
- cursor in whitespace between an earlier form and `ns`;
- a production before a later `ns`, if that source layout is intended to remain supported;
- a complete target before `ns`, followed by an incomplete form after `ns`, proving that acquiring
  the missing namespace does not force analysis of the rest of the file.

## 4. Performance interpretation for step 3

The bb operation timings are acceptable for a first implementation but should not yet be described
as proof of the complete interactive budget:

- the 10K-line operation takes roughly 170–200 ms in the representative run;
- the 2 MB operation takes roughly 570 ms;
- step 3 will additionally pay source encoding, process startup/transport, and response handling.

Measure the real stdin path before drawing a stronger latency conclusion. After correctness is
fixed, useful profiling targets include:

- `->cursor-offset` splitting the entire source into lines;
- `line-starts` being recomputed during analysis and restarts;
- repeated whole-source traversal;
- annotating collections whose spans are not needed for token selection.

Do not introduce a daemon or parser cache to address these numbers. Some annotation cost may
naturally disappear when the span correctness issue is fixed with a more targeted approach.

## 5. Recommendation

Pause step 3 until the fallback-span invariant in §2 is corrected and covered on both runtimes.
Address the pre-namespace cursor behavior at the same time because it belongs to the same streaming
contract.

After those corrections, rerun the full JVM and bb suites and the operation benchmarks, then proceed
to the stdin/nREPL transport shells and real CIDER/Conjure measurements. The performance observations
are follow-up profiling guidance, not a reason to abandon the shared architecture.
