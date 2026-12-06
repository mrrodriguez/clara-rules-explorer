# Plan update: replace the edamame reader with a rewrite-clj CST

Status: **accepted — step 2b, before step 4**. Amends
[`repl-free-navigation-editor-unification-progress.md`](./repl-free-navigation-editor-unification-progress.md)
(the plan and progress log for unifying editor source navigation). Where this file and the earlier
plan disagree, this file wins.

Probes backing every claim below live in
[`probes/source-context-rewrite-clj/`](./probes/source-context-rewrite-clj/):

| Probe | Shows |
| --- | --- |
| `node-shapes.clj` (bb) | every construct that needed custom handling is a plain positioned CST node |
| `masked-fallback.clj` (bb) | the fallback for buffers that do not parse as a whole (§4.3) |
| `parse-cost.cljc` (bb and JVM) | rewrite-clj cost compared with the current operation on the shared large fixtures |

## 1. Decision

The architecture stays: one shared, bb-loaded Clojure implementation, the whole buffer sent once per
user operation, stdin for bb, chunked literals for nREPL, small responses, and no source in logs.
Steps 3–7 of the original plan still apply.

What changes is the parser. `clara.explorer.server.source-context` is rebuilt on
**rewrite-clj's concrete syntax tree** instead of **edamame's reader**. Most of the current
namespace is deleted rather than ported, and so is the test machinery that only existed to police
it.

## 2. Why: the thrash had one root cause

### 2.1 A reader answers the wrong question

Navigation asks “which source node is at this position, and what are its neighbors?”. That needs a
concrete syntax tree: every token, discard, comment, and dispatch form kept in source order with its
position. A reader answers a different question, “what value does this text denote?”, and discards
exactly the information navigation needs. Each gap became a subsystem, and each review found the
next mismatch between what the reader produced and what the source contained:

| Reader behavior | Machinery it forced in `source_context.clj` |
| --- | --- |
| unknown `#tag` needs a registered reader | tag pre-scan, `max-seeded-tags`, up to `max-reader-restarts` operation restarts, `tag-reader` |
| keywords, strings, numbers carry no location (`IObj` only) | a second lexical scanner (`child-spans`, `skip-*`), the `Located` wrapper, `annotate-*` |
| `#_` removes the form | `skip-elided-trivia` |
| `#?` selects a branch, `#?@` splices | `read-cond-features`, `conditional-branch`, recursive `conditional-child-spans` |
| maps and sets iterate in hash order | key/element identity matching to rebuild source order |
| a form's location starts at its `^` metadata | `metadata-stripped-start` |
| `:postprocess` breaks `#?` feature keywords | the “positions without `:postprocess`” workaround |
| `#=` semantics are version-specific | a documented dependence on edamame 1.4.27 not evaluating `#=` |

The last row is already a live problem: a host project REPL with this repo on its classpath
resolves **edamame 1.6.44**, not the 1.4.27 the implementation's notes depend on. A host project
can always override a library version. rewrite-clj never evaluates anything, so no such contract
exists.

The old editor implementations never had these problems, because Emacs sexp movement and
tree-sitter are themselves structural, lexical tools. The backend took on reader semantics that
navigation does not need.

### 2.2 Evidence

**Correctness** (`node-shapes.clj`): unknown tagged literals, matching / non-matching / splicing
reader conditionals, `#_`, metadata on values and on production names, named/octal/Unicode
character literals, maps and sets past array-map size (in source order), `#=`, regex, `#::{}`,
`#()`, `@`, `#'`, and syntax quote all parse into typed nodes with `:row`/`:col`/`:end-row`/
`:end-col` metadata (end-exclusive). Nothing needs to be registered or restarted.

**Cost** (`parse-cost.cljc`, whole-file parse plus cursor lookup; medians after warm-up):

| Fixture (534 KB unless noted) | bb rewrite-clj | bb current op | JVM rewrite-clj 1.3.59 | JVM current op |
| --- | ---: | ---: | ---: | ---: |
| realistic-10k-early | 36 ms | 121 ms | 23 ms / 50 MB | 23 ms / 117 MB |
| realistic-10k-mid | 47 ms | 141 ms | 20 ms / 50 MB | 37 ms / 169 MB |
| realistic-10k (late) | 45 ms | 151 ms | 20 ms / 50 MB | 47 ms / 201 MB |
| multibyte-10k | 40 ms | 151 ms | 21 ms / 50 MB | 48 ms / 201 MB |
| argv-stress (2 MB) | 29 ms | 391 ms | 20 ms / 7 MB | 35 ms / 151 MB |

JVM MB is bytes allocated per call (short-lived garbage), not retained memory.

- bb bundles rewrite-clj as compiled code, so it does not pay the interpretation cost that the
  current scanner pays.
- **Streaming bought nothing.** The current implementation streams `parse-next` to avoid holding
  a whole-file AST, yet it allocates more than a full rewrite-clj parse. Whole-file parsing is
  accepted.
- **Pin rewrite-clj ≥ 1.3.59 on the JVM.** The same probe with 1.1.49 took 57–70 ms and allocated
  285 MB per call.

### 2.3 What does not change

- **Columns are still UTF-16 internally.** rewrite-clj, like edamame, counts Java `char`s
  (`(😀a)` → `end-col 5`). The public code-point contract and its two conversion functions stay
  exactly as they are.
- **Incomplete input still throws.** Recovery remains ours, but becomes a small, separate fallback
  (§4.3) instead of a mode of the main reader loop.
- **CRLF.** Rows and columns are correct, but `n/string` normalizes `\r\n` to `\n`. All returned
  text is therefore sliced from the original source by position (§4.2), never taken from
  `n/string`.

## 3. What remains as is

| Area | Files | Notes |
| --- | --- | --- |
| Public operation and contract | `->navigation-context` signature; `NavigationContextInput`, `NavigationContext`, `NavigationContextError`, `NavigationContextResponse` in `server/schema.clj` | unchanged; editors cannot tell the parser changed |
| Behavioral corpus | `test-resources/clara/explorer/source_context/corpus.edn` | the semantic oracle; every case is source + cursor → result and does not depend on the parser. One small addition and some note edits in §5.3 |
| Coordinate contract | `public-column->utf16-offset`, `utf16-offset->public-column` | keep; freeze the scope (§6) |
| bb transport | `bin/editor-client.bb --source-context` | only the edamame comment changes |
| JVM transport | `server/client.clj` `navigation-context`, `:source-context-failed` | unchanged |
| Emacs transport | `clara-explorer--source-context`, `--bb-run-stdin`, `--source-chunks`, `--eval-edn` redaction | unchanged |
| Neovim transport | `conjure.source_context`, `bb_source_context`, `source_chunks`, redaction | unchanged |
| Transport tests | `editor_client_source_context_test.clj`, `client_test.clj` source-context cases, the Emacs/Neovim transport specs | proportionate; keep |
| bb test runner | `bin/source-context-test.bb`, `make test-source-context-bb` | keep: running the same tests on both runtimes is the parity guarantee |
| Static resolution | `clara.explorer.ns-form-reader`, `clara.explorer.server.ns-form` | untouched; they read the short `:ns-form` text with the Clojure reader, which is appropriate there |
| Steps 4–7 | progress doc §8–§11 | still valid; step 5 gets simpler (§7) |

## 4. Implementation path (step 2b)

### 4.1 Dependency and API surface

- `explorer/deps.edn`: replace `borkdude/edamame {:mvn/version "1.4.27"}` with
  `rewrite-clj/rewrite-clj` (the Maven group is `rewrite-clj`, not `org.clj-commons`). **Pick the
  newest stable release at implementation time** — check Maven Central rather than copying the
  version below, which is only the one the probe validated — and prefer the version bundled by the
  minimum supported babashka when it is the same or newer, checking babashka's dependency file at
  that release tag. Pin the JVM version explicitly (a host project can otherwise resolve something
  else) and require **1.3.59 or newer**: 1.1.49 took 57–70 ms and allocated 285 MB per call in the
  probe. Update the dependency comment accordingly.
- Use **only** `rewrite-clj.parser/parse-string-all` and `rewrite-clj.node` (`tag`, `children`,
  `inner?`, `string`, `whitespace-or-comment?`, `symbol-node?`, `keyword-node?`, `sexpr` on
  symbol/keyword tokens only). babashka exposes just `parse-string`, `parse-string-all`,
  `parse-file`, and `parse-file-all` from the parser namespace and does not expose
  `rewrite-clj.reader`, so there is no streaming parse and no reader-level API to rely on. Do not use
  zippers; plain child walking is enough and keeps the JVM and bb paths identical.

### 4.2 Node model

One parsed tree per request. All selection works on nodes, with a few small helpers:

| Helper | Rule |
| --- | --- |
| `significant-children` | children minus whitespace, commas, newlines, comments, and `:uneval` (`#_`) nodes |
| `unwrap-meta` | a `:meta` node's value is its last significant child; apply repeatedly (`^:a ^{:b 1} x`) |
| `node-span` | `{:start :end}` UTF-16 offsets from `:row`/`:col`/`:end-row`/`:end-col` using one `line-starts` vector per source, clamped to the original source length. A node with no position (the synthetic `?` token inside `#?`) has no span and is never selectable |
| `node-text` | `(subs source start end)` of the original source, never `n/string` |
| `string-node?` | tag `:multi-line`, or a `:token` whose source text starts with `"` (no `sexpr`) |
| `symbol-named?` | `n/symbol-node?` and `n/string` equals the name (`=>`, `<-`, `ns`, `clojure.core/ns`) |
| `reader-conditional?` | `:reader-macro` whose first child token is `?` or `?@` |
| `select-branch` | for a non-splicing conditional whose cursor is *not* inside it: the first feature/form pair whose feature is `:clj` or `:default`, in source order, recursing when the selected form is itself a conditional. Returns nil when nothing matches |

Port the semantic layer (current lines ~745–990: `production-node`, `find-production`,
`->ns-info`, `docstring-node`, `props-node`, `condition-nodes`, `props-token`, `docstring-token`,
`side-of`, `condition-elements`, `wrapper-type-token`, `condition-type-token`, `lhs-token`,
`tuple-token?`, `find-innermost`, `string-token`, `symbol-token`, `token-at`, `context-base`,
`context-for-form`) as follows:

| Current value predicate | Node predicate |
| --- | --- |
| `(seq? v)` / `(vector? v)` / `(map? v)` | tag `:list` / `:vector` / `:map` |
| `(string? v)` | `string-node?` |
| `(symbol? v)`, `(keyword? v)` | `n/symbol-node?`, `n/keyword-node?` |
| `(= '=> v)`, `(= '<- v)` | `symbol-named?` |
| `(logical-operator? v)` | keyword node whose text is `:and`, `:or`, `:not`, or `:exists` |
| `(first value)`, `(second value)`, `(drop 2 value)` | the same over `significant-children`, with `unwrap-meta` on the production name |
| map entries `[k v]` | consecutive pairs of `significant-children`, already in source order |
| production head `(name head-value)` | text after the last `/` of the head symbol's text |

Two rules are new in name only, because the reader used to make them implicit:

1. **Conditionals are transparent to descent.** When finding the innermost node at the cursor,
   descend into `:reader-macro` nodes like any other inner node. A production inside
   `#?(:clj (defrule …))` and a token inside any branch are found without selecting features. The
   only place feature selection matters is the *type position* of a condition (the first element,
   or a wrapper's child) when the cursor is elsewhere in that condition. That is `select-branch`. A
   splicing conditional in type position, with the cursor outside it, yields no token (fail
   closed). The corpus has no such case today; add one (§5.3).
2. **Reader syntax is not selectable.** The tag symbol of a tagged literal, the `?`/`?@` marker,
   and the feature keywords of a conditional are not tokens. Today they never become nodes, so this
   preserves current behavior. Add corpus cases for cursor-on-tag and cursor-on-feature-keyword
   (§5.3).

Unchanged semantics: cursor containment (a token contains the cursor or ends immediately before
it; no whitespace look-back), the opening-paren rule, symbol-only production names, the docstring
inner-word fallback, tuple/string/symbol fallbacks, and qualifying the production with the buffer's
`ns` name.

### 4.3 Parse, with one fallback

```text
parse-string-all(source)
  ├─ ok ──────────────▶ select ns node + cursor's top-level node
  └─ throws ──▶ split top-level spans tolerantly
                mask every char outside {ns span, cursor span} to a space (newlines kept)
                append missing closers if the cursor span is open at EOF
                parse-string-all(masked) once
                  ├─ ok ──▶ same selection
                  └─ throws ──▶ {:error :unreadable-source}
```

- **Fast path.** Most buffers parse whole. The `ns` node is the first *top-level significant*
  `:list` whose head is `ns` or `clojure.core/ns` (so `#_ (ns …)`, `(comment (ns …))`, and
  strings never count). The cursor's node is the top-level significant node whose span contains
  the cursor. A cursor between top-level forms gets the namespace-only context, as today.
- **Fallback splitter.** One linear pass that tracks only strings, `;` comments, character
  literals (consuming the alphanumeric run, so `\newline`/`é` are single tokens), and
  delimiter depth. A mismatched closer unwinds to its matching opener, so one broken form cannot
  swallow the following ones. An unterminated string ends the scan. This replaces `scan-source`,
  `find-reader-tags`, `recovery-suffix`, `skip-form`, `skip-dispatch`, `skip-balanced`, and the
  rest of the current scanner, with no tag collection and no child spans.
- **Masking** replaces each UTF-16 unit outside the kept spans with a space and keeps `\n`, so
  every kept node's row and UTF-16 column are unchanged and no offset arithmetic is needed. One
  `StringBuilder` pass.
- **Policies** (all already corpus assertions, except where noted):
  - cursor span unterminated string → `:unreadable-source` (`malformed/unclosed-string`);
  - `ns` span open at EOF or unterminated → `:unreadable-source`, no guessed namespace
    (`ns-form/unclosed`, and §14.3 item 5 of the progress doc);
  - broken text outside the kept spans never matters (`ns-before-target/*incomplete*`,
    `…-absent`, and the probe's mismatched-closer case; add that last one to the corpus);
  - synthetic closers are clamped out of every returned slice (`production/incomplete-enclosing`).
- The probe implementation is intentionally rough (for example, it detects `ns` by text prefix).
  The real one detects `ns` from parsed nodes after masking, exactly as the fast path does.

### 4.4 Namespace shape

Split along what step 5 will reuse:

- `clara.explorer.server.source-parse` (new, bb-loaded, pure): coordinate conversion,
  `line-starts`, cursor validation, parse-with-fallback, and the node helpers in §4.2. Step 5's
  position lookup uses this namespace, not `source-context`.
- `clara.explorer.server.source-context` (rewritten): production, side, and token selection plus
  `->navigation-context`. Shrink the namespace docstring to the contract and the two rules in §4.2.
  The current docstring is mostly an explanation of the deleted workarounds.

Expected size: roughly 400–500 lines across both namespaces, compared with 1 173 today. Treat that
as an estimate, not a target.

### 4.5 Delete

From `source_context.clj`: `max-seeded-tags`, `max-reader-restarts`, `*diagnostics*` and
`record-diagnostics!`, all tag-related scanner code, `scan-source`, `find-reader-tags`,
`recovery-suffix`, `read-cond-features`, `reader-conditional-prefix`, `conditional-branch`,
`conditional-child-spans`, `Located`, `located?`, `node-value`, `child-spans`,
`skip-elided-trivia`, `metadata-stripped-start`, `rebuild-sequential`, `read-source-form`,
`annotate-*`, `child-nodes`, `unknown-tag`, `eof-error?`, `reader-options`, `read-next!`,
`reader-offset`, `tag-reader`, and the restart/recover loop in `->navigation-context`.

Elsewhere: the edamame comment in `bin/editor-client.bb` (around line 91) and
`bin/source-context-bench.bb`, and the edamame reader-only table in `source_context/bench.clj`.

### 4.6 Sequence

Each commit leaves `make test test-source-context-bb lint reflection-check format-check` green.

1. Add the dependency and `source-parse` with its direct tests (§5.2). Nothing calls it yet.
2. Rewrite `source-context` on `source-parse`. The unchanged corpus is the gate; it must pass on
   the JVM and bb before anything else is touched. Add the new corpus cases from §5.3.
3. Delete the edamame code, dependency, diagnostics, and now-dead tests (§5.1).
4. Clean up the corpus harness and benchmarks (§5.2).
5. Update documents (§8).

**Done when:** the corpus (including the §5.3 additions) passes on the JVM and bb; the transport
tests, Emacs Tier 1/2, and Neovim `make check` pass unchanged; the repo has no edamame dependency
or reference; and `make bench-source-context-bb` shows the 10K fixtures near the probe's figures.

## 5. Testing: where it went off the rails, and the cleanup

### 5.1 What went wrong

- **Tests pinned implementation internals rather than behavior.** `reader-tags-are-seeded-exactly`,
  `reader-restarts-are-bounded` (`with-redefs` on `scan-source` plus `*diagnostics*` counters),
  `reader-elision-is-mirrored-in-source-children` (private `child-spans` via `#'`), and
  `unprovable-child-correspondence-assigns-no-spans` (private `annotate-node` with hand-built
  edamame forms) test machinery that only existed because of the reader. Each review added
  another, so the suite grew with the workaround count rather than with behavior.
- **A production dynamic var existed for tests and benchmarks.** `*diagnostics*` is
  measurement-only state threaded through the operation.
- **Tests of test data.** `corpus_test.clj` largely tests the corpus validator:
  `expected-ns-form-is-actually-validated`, `invalid-cursor-expectation-suppresses-the-bounds-check`,
  and `error-expectations-are-structurally-validated` assert that the validator rejects bad
  hand-built cases. `corpus-covers-the-known-behavior-groups` asserts a case count (`> 80`). Its
  namespace docstring still says it “does not test an implementation yet”.
- **Redundant assertions.** `recovery-never-leaks-synthetic-delimiters` re-asserts what the
  `production/incomplete-enclosing` corpus case already compares exactly. The
  `token-not-a-substring` and `ns-form-not-a-substring` validator checks duplicate the exact
  `corpus-passes` comparison.
- **Fixtures sized for the streaming design.** Early/middle/late cursor variants existed to
  measure how far the stream read. With a whole-file parse, cursor position barely changes cost.
- **Documentation as a test-case ledger.** The progress doc repeats corpus contents per review
  round (§14.4, §14.5, §14.7), so the doc grows with every case.

**Principle going forward:** behavior goes in the corpus. A direct unit test is justified only for
a public helper with its own contract (coordinate conversion, the fallback splitter/masker) or a
transport property the corpus cannot observe (stdin, argv, redaction, chunking). No tests reach
into private functions with `#'` or `with-redefs` to count internal events.

### 5.2 Concrete changes

`test/clara/explorer/server/source_context_test.clj`:

| Test | Action |
| --- | --- |
| `corpus-passes`, `large-fixtures-pass`, `schema-accepts-context-responses` | keep |
| `coordinate-columns-round-trip` | keep; move to `source-parse-test`; drop the `(string? (subs …))` assertions, which can only fail by throwing |
| `recovery-suffix-obeys-delimiter-safety` | replace with `source-parse-test` cases for the splitter: open-at-EOF closers, trailing comment, unterminated string, mismatched closer unwinding |
| `later-forms-do-not-interfere-with-a-complete-target` | move into the corpus as a `malformed/` case; delete the test |
| `reader-tags-are-seeded-exactly`, `reader-restarts-are-bounded`, `reader-elision-is-mirrored-in-source-children`, `unprovable-child-correspondence-assigns-no-spans`, `recovery-never-leaks-synthetic-delimiters` | delete |

New `test/clara/explorer/server/source_parse_test.clj`: the coordinate round trip, the splitter
cases above, one masking test asserting kept-node positions are unchanged (including after an
astral character), and a fast-path/fallback selection test that calls the public parse function
and inspects its result. No diagnostics var is needed to tell the paths apart: the parse
function's return value can say which path ran. Add it to `bin/source-context-test.bb`.

`test/clara/explorer/source_context/corpus_test.clj` and `corpus.clj`:

- Run validation once as a precondition: `corpus-passes` first asserts `(empty?
  (corpus/get-corpus-errors))`. Delete `corpus_test.clj`'s validator meta-tests and the group/count
  test.
- Shrink the validator to what prevents silent mistakes: unique ids, exactly one marker or an
  explicit cursor, known keys only, known `:kind`/`:side`/error values, and no success map
  together with `:expect-error`. Drop the substring checks.
- Keep one small marker-helper test (an astral character and a combining sequence count as code
  points), because the helper and the implementation would otherwise share a blind spot.
- Large fixtures: keep `realistic-10k`, `multibyte-10k`, and `argv-stress`. Drop `realistic-5k`,
  `realistic-10k-early`, `realistic-10k-mid`, and `wide-line`, unless a benchmark run shows one of
  them behaving differently under rewrite-clj. Delete the fixture-shape and determinism tests: the
  generators are deterministic by construction, and `large-fixtures-pass` exercises them.
- Move `get-request-bytes` and `->fixture-report` into `bench.clj` if only the benchmark uses them.

`test/clara/explorer/source_context/bench.clj`: one operation table (ms per fixture, both
runtimes), no reader-only table, no restart or seeded-tag columns. Keep both `make` targets.

Editors: no change in this step. The transport specs are proportionate. Step 4 still deletes the
editor-side structural suites (`token_spec.lua`, `structural_spec.lua`, the Emacs structural ERT
cases) as planned.

### 5.3 Corpus edits

- **Add:** cursor on a tagged-literal tag (no token); cursor on a reader-conditional feature
  keyword (no token); a splicing conditional in condition type position with the cursor in a
  constraint (no token); a mismatched closer in an earlier top-level form (the target still
  resolves); and the moved later-forms case.
- **Edit notes** that name reader mechanics: `malformed/read-eval-marker` (“edamame reads `#=` as
  a marker form”) and `ns-before-target/unknown-tag-between-production-and-namespace` (“worth a
  restart”). Their expected results stay; only the explanation changes.
- **Freeze** the corpus at what the old editors handled plus the settled changes in the progress
  doc's §14.3. New cases need a reproduced user-visible bug, not a parser corner.

## 6. Unicode: keep the contract, stop expanding it

The code-point column contract is correct and cheap. The cost so far came from specifying and
re-testing it, not from code. What exists, and all that should exist:

- two shared conversion functions (§3);
- step 4's editor adapters: Emacs `(- (point) (line-beginning-position))` and Neovim
  `charidx`/`byteidx`, each with one tab + astral round-trip test;
- step 5's conversion of a found position back to a code-point column.

The 22 existing `coordinates/` corpus cases already cover tabs, astral characters, combining
sequences, ZWJ sequences, CRLF, and line-end insertion. Add no more without a reproduced bug.

## 7. Effect on later steps

- **Step 4 (editor migration):** unchanged. It must still own the native cursor adapters, and
  Neovim still loses its tree-sitter dependency.
- **Step 5 (production position):** reduces to `source-parse` plus a walk over top-level
  significant nodes (descending through conditionals), matching head symbol, macro table, and
  `unwrap-meta`'d name, then returning the list node's start converted to a code-point column. It
  uses the same fallback, so a production in a buffer with an unrelated broken form is still
  found.
- **Step 6 (optional source roots):** unaffected.

## 8. Documentation cleanup (progress-doc plan and log updated; remaining items at the end of step 2b)

Already done, before the code work, so the plan reads correctly from here on:

- **Progress doc:** the step-2 status row says “done on edamame; the parser is replaced in step 2b”,
  step 2b is the next row, and step 4 is marked blocked on it. §14.1–§14.8 are replaced by a short
  history paragraph and a root-cause summary, with links here; only the decisions that still bind
  (§14.3) are kept, and §14.9–§14.10 (transport) are untouched. The case inventories are gone.
- **Progress doc §5–§6:** the reader-specific step-1 requirements and the step-2 policy bullets
  (reader seeding, restart bounds, every-insertion-position round trips, early/middle/late restart
  benchmarks) are replaced by §4.3 and §5.1 here, and step 2b now has its own subsection there.

Remaining for the last commit of step 2b:

- **Delete** `repl-free-navigation-editor-unification-rev-3.md` once its incorporated items are
  confirmed moot or covered, following the earlier practice of removing completed reviews.
- This file and `probes/source-context-rewrite-clj/` are ephemeral planning material and are
  archived with the rest of the planning docs when the feature completes.

## 9. Risks and open points

- **rewrite-clj version skew between bb and the JVM.** bb's bundled version is fixed per bb
  release, and host projects may resolve a different JVM version. The node shapes used here (tags,
  children, position metadata, token predicates) have been stable across 1.x. Running the corpus on
  both runtimes is the guard.
- **No streaming in bb.** Accepted; measured in §2.2. A 2 MB source parses in about 30 ms in bb.
- **Fallback quality on badly broken buffers.** The splitter is a heuristic. When it cannot isolate
  the cursor's form, the result is `:unreadable-source`, which the editors already display. That
  is no worse than today and better than the pre-unification editors in some cases (mismatched
  closers elsewhere in the file).
- **Pre-existing limits** carry over unchanged: an incomplete first form is unreadable, and aliases
  created outside the `ns` form are not modeled.
