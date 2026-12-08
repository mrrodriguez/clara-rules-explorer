# Review 4: step 2b (rewrite-clj parser replacement)

Reviews commit `9ec2115` (“pass 8 ed uni”) against
[`repl-free-navigation-editor-unification-plan-updates.md`](./repl-free-navigation-editor-unification-plan-updates.md)
and the step-2b log in
[`repl-free-navigation-editor-unification-progress.md`](./repl-free-navigation-editor-unification-progress.md)
§14.4.

## 1. Verdict

**On track.** The commit implements the updated plan:

- edamame is removed;
- the parser layer is split into `clara.explorer.server.source-parse` (521 lines) and
  `clara.explorer.server.source-context` (450 lines), replacing 1 173 lines in one namespace;
- the tests now cover behavior, not reader internals;
- the corpus changes are the planned additions plus one sensible intentional change
  (`rhs/nested-conditional-elided`).

Land one small follow-up commit (§4), then start step 4. Nothing below changes the editor contract.

## 2. Verification performed

| Check | Result |
| --- | --- |
| `make test-source-context-bb` | 11 tests, 219 assertions, 0 failures |
| JVM: `source-parse-test`, `source-context-test`, `corpus-test`, `editor-client-source-context-test` (real bb stdin) | 18 tests, 239 assertions, 0 failures |
| `make lint`, `make format-check`, `make reflection-check` | clean |
| Whole corpus forced through the fallback (each success case with `\n(def zz-broken (` appended) | **0 mismatches across 160 success cases** |

The full `make test` and the editor suites were not rerun, because nothing on the editor side
changed in this commit.

## 3. Findings

Ordered by importance.

### 3.1 A discarded top-level form becomes live in the fallback (correctness)

`split-top-level-spans` (`explorer/src/clara/explorer/server/source_parse.clj`, the
whitespace-or-comma branch) closes a span at whitespace whenever the delimiter stack is empty. A
top-level reader prefix separated by whitespace from its form therefore becomes its own span:
`#_ (r/defrule foo …)` splits into `#_` and `(r/defrule foo …)`. The fallback keeps only the
cursor's span, so the discarded production is parsed as live code.

Reproduction (cursor on `A`):

| Source | Path | Result |
| --- | --- | --- |
| `(ns my.ns)\n#_ (r/defrule foo [A] => 1)` | whole | `{:ns-form "(ns my.ns)" :caller-ns "my.ns"}` (correct: no production) |
| same, plus `\n(def b (` | masked | `{… :kind :rule :production "my.ns/foo" :side :lhs :token "A"}` |

This affects broken buffers only. It still matters before step 5, which reuses the same fallback:
a discarded rule could become a jump target.

**Fix.** A span that consists only of a reader prefix continues into the next form instead of
ending at whitespace. Prefixes: `#_`, `^…` metadata, `'`, `` ` ``, `~`, `~@`, `@`, `#'`, and
`#tag`. Add a corpus case: the discarded production with a later broken form, expecting no
production.

A related, lower-impact symptom of the same split: in the fallback, a cursor on top-level
metadata such as `^:no-doc` keeps only the metadata span. That masked text does not parse, so the
result is `:unreadable-source`. The same fix covers it.

### 3.2 A conditional `ns` form is lost in the fallback

`get-ns-candidate-span` keeps a span only when its first form's head text is `ns` or
`clojure.core/ns`. `#?(:clj (ns my.ns))` therefore passes on the whole-file path, where
`find-ns-node` resolves the conditional, and fails on the masked path:

| Source (cursor on `A`) | Path | Result |
| --- | --- | --- |
| `#?(:clj (ns my.ns))\n(r/defrule foo [A] => 1)` | whole | `:caller-ns "my.ns"`, `:production "my.ns/foo"` |
| same, plus `\n(def b (` | masked | `{:kind :rule :side :lhs :token "A"}`: no namespace, unqualified production |

§14.4 already records this as a known limit.

**Fix.** It is cheap, so not worth carrying as a limit. Confirm the `ns` candidate by parsing
complete top-level spans in order and taking the first one `find-ns-node` accepts; for a
production file this is usually the first span. Keep the lexical head check only for the
“unclosed or unterminated `ns` → `:unreadable-source`” rule. Add the conditional-`ns` case to the
corpus.

### 3.3 bb time is dominated by character loops, not parsing

The bb whole-file operation runs at about 85 ms for `realistic-10k` and 174 ms for `argv-stress`;
the masked fallback takes about 300 ms at 10K lines. Timed in bb on the large fixtures:

| Function | 534 KB | 2 MB | Native alternative (bb) |
| --- | ---: | ---: | --- |
| `->line-starts` (per-char loop) | 43 ms | 161 ms | `.indexOf source "\n" from` loop into a transient vector: ~1 ms / ~0 ms |
| `mask-kept-spans` (per-char `setCharAt`) | 75 ms | 291 ms | blank each gap with `(str/replace gap #"[^\n]" " ")`: 12 ms / 48 ms for the whole text |
| `split-top-level-spans` | 107 ms | 313 ms | optional: use a regex `Matcher` to skip runs of ordinary token characters |

- **`->line-starts`** runs on every request. It is about half of bb's whole-file time at 10K lines
  and most of `argv-stress`. Replace it.
- **Masking** runs only in the fallback. The regex replacement also preserves UTF-16 positions,
  because it replaces one `char` with one space and does not touch surrogates differently.
  Replace it.
- **Splitting** runs only in the fallback. Defer until real use shows the latency matters.

The fallback's answers were correct in every scenario probed, including an unclosed form typed in
the middle of a 10K-line file, with the cursor on that form or on a later rule. Only the speed is
at issue.

The JVM is unaffected: about 22–24 ms per operation, and none of these loops matter there.

### 3.4 Missing test: fallback equivalence over the corpus

The corpus exercises the fallback only through its handful of malformed cases. Every other case
takes the whole-file path, so the fallback could diverge silently. Add one test to
`source_context_test.clj`:

> For every corpus case without `:expect-error`, append `"\n(def zz-broken ("` to the source and
> assert the result equals the case's `:expected`.

It passes today (§2), costs one more corpus pass on each runtime, and would have caught §3.1 and
§3.2 once their cases are in the corpus. It is the one fallback property the corpus cannot check
by itself, and it follows the plan's principle that behavior lives in the corpus.

Caveat: a case whose cursor is at end of file would move relative to the appended text. If such a
case appears, place the broken form before the cursor's form for that case, or skip it with a
comment. None exists today.

### 3.5 Cleanup

| Location | Issue | Change |
| --- | --- | --- |
| `source_parse.clj` `string-node?` | `(case (n/tag node) :multi-line true (= :token (n/tag node)) … false)` uses a list as a `case` test. `case` reads that list as three literal alternatives (`=`, `:token`, and the list itself), so it works only because `:token` is one of them | `:token (str/starts-with? (n/string node) "\"")` |
| `source_parse.clj` `parse-with-spans`, `parse-masked` | `catch Throwable` also swallows `StackOverflowError` and `OutOfMemoryError` | `catch Exception` |
| `source_parse.clj` `parse-with-spans`, `split-top-level-spans`; `source_context.clj` `production-body` | docstrings list map keys, which `explorer/AGENTS.md` forbids (“Never enumerate a data structure's keys in a docstring”) | define small schemas (for example `ParsedSource`, `TopLevelSpan`) and point to them, or drop the key lists |
| `source_context.clj` `->navigation-context` | inlines the input map in its docstring | point to `` `schema/NavigationContextInput` `` (pre-existing) |
| `source_parse.clj` ns docstring | “neighbours” (British spelling) | “neighbors” |
| `source_context.clj` | `production-body` is recomputed up to four times per request (docstring, props, side, conditions) | compute it once in `production-node` and carry `:docstring`/`:props`/`:body` on the production map |
| `source_context.clj` `find-innermost` | descends into every child regardless of position. Correct, but in the fallback a swallowed rest-of-file form is walked up to three times | optional: descend only into children whose span contains or ends at the offset |
| `source_parse_test.clj` `parse-for` | `(or (.indexOf …) 0)` never falls through, because `.indexOf` returns -1, not nil | drop the `or`, or assert the marker exists |
| progress doc status table | step 4 still reads “pending — blocked on 2b” although 2b is done | “pending — next” |
| `explorer/deps.edn` | the clj-kondo bump (2026.10.26 → 2026.12.01) rides along in this commit | fine if intentional; otherwise land separately |

## 4. Recommended follow-up (one commit, before step 4)

1. Fix the prefix-span split (§3.1) and the conditional-`ns` candidate (§3.2), and add both corpus
   cases.
2. Add the fallback-equivalence test (§3.4).
3. Replace `->line-starts` and masking with native string operations (§3.3). Rerun
   `make bench-source-context-bb` and update the §14.4 table.
4. Apply the §3.5 cleanup and drop the conditional-`ns` known limit from §14.4.

**Done when:**

- the corpus, including the new cases, passes on both runtimes along both the whole-file and
  forced-fallback paths;
- the bb whole-file median for `realistic-10k` drops to roughly the parse-only figure plus
  selection;
- `make test test-source-context-bb lint reflection-check format-check` stays green.

Defer the splitter speed-up (§3.3, last row) and the `find-innermost` pruning until step 4's real
editor use shows whether fallback latency matters.
