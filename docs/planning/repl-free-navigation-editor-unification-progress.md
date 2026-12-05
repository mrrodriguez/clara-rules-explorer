# Plan & Progress: Unify editor source navigation in shared Clojure

Status: **in progress — steps 0–3 complete and review 3 incorporated; step 4 unblocked**. This is a
follow-up to
[`repl-free-navigation-plan.md`](./repl-free-navigation-plan.md) and
[`repl-free-navigation-progress.md](./repl-free-navigation-progress.md). The REPL-free token-resolution work is
complete; this plan moves the remaining duplicated source-structure and target-position logic out of
Emacs Lisp and Lua.

## Status

| Step | State |
| --- | --- |
| 0 — characterize current behavior and large-buffer costs | **done; live transport measurement moved to step 3 and recorded in §14.9** |
| 1 — choose and prove the shared source reader | **spike done: edamame 1.4.27 chosen; review 1 accepted; decisions recorded in §14.3** |
| 2 — shared navigation-context operation | **done, review 3 corrections landed (§14.7) — corpus passes on JVM and bb; policy and operation benchmarks recorded** |
| 3 — bb and JVM transport shells | **done — real 10K-line requests through bb, CIDER, and Conjure (§14.9); nREPL sources are chunked below the JVM string-constant limit** |
| 4 — migrate both editors and delete their structural parsers | **pending — next** |
| 5 — shared production-position lookup | **pending** |
| 6 — optional source-root unification | **pending; separate slice** |
| 7 — documentation and full verification | **pending** |

The raw-token simplification in §12 is a separate follow-up, not a prerequisite for this plan.

## 1. Problem and goal

The graph operations are already shared, but both editors still interpret Clojure source independently:

- `editor/neovim/lua/clara-explorer/token.lua` ports production layout, LHS/RHS detection, logical
  wrappers, accumulators, props, docstrings, tuples, strings, and symbol selection into a byte-based
  sexp walker.
- `editor/neovim/lua/clara-explorer/structural.lua` independently finds the enclosing production
  through tree-sitter.
- `editor/emacs/clara-explorer.el` implements the same semantics with Emacs syntax movement.
- `editor/neovim/test/clara-explorer/token_spec.lua` explicitly ports the Emacs structural corpus.
- `editor/neovim/lua/clara-explorer/jump.lua` and `editor/emacs/clara-explorer.el` separately scan
  `ns` forms, construct definition-search regexes, validate reported lines, and search source roots.

The recent `ns`-form extraction fixes demonstrate the cost: equivalent grammar and cursor behavior
had to be diagnosed, implemented, and tested twice. Sharing only token *semantic resolution* did not
remove divergence in token *selection* or production *source positioning*.

**Goal:** one bb-loaded, pure Clojure implementation answers source-structure questions on both the
bb and nREPL transports. The editors retain buffer access, transport callbacks, file opening, window
management, pickers, rendering, and jump history.

**Non-goals for the first slice:**

- changing producer/consumer or provenance graph semantics;
- changing the existing REPL-first token-resolution order;
- requiring persisted source coordinates or changing artifact shapes;
- replacing native CIDER/Conjure var jumps that already work;
- introducing a persistent bb daemon, a parser cache, or an editor-independent UI layer.

## 2. Settled design decisions

1. **One implementation on both transports.** A bb-only source parser would leave connected and
   offline behavior on different grammars. The pure namespace runs directly under bb and through
   `clara.explorer.server.client` on the JVM.
2. **Whole source text, not editor-selected snippets.** Correctly choosing an enclosing-production or
   top-level snippet would require the very parser being removed. The backend receives the complete
   current buffer text, including unsaved edits.
3. **No new regex parser.** Use a location-aware Clojure reader if the step-1 spike proves it
   suitable. A shared scanner is the fallback, not independent Vim/Emacs regexes.
4. **Source-bearing bb calls use stdin, never argv.** Small options may remain arguments, but the
   source-bearing EDN envelope goes over stdin. This avoids OS argument-length limits and avoids
   exposing source text in the process list.
5. **Responses stay small.** Context and position responses contain names, tokens, and coordinates;
   they never echo the source or a parsed AST.
6. **One source transfer per user operation.** The initial context call carries source; the existing
   navigate/provenance call continues to carry only the compact input derived from it. A target
   position lookup is a separate operation after target selection. No design may resend the same
   buffer merely to move between internal stages.
7. **Coordinates are 1-based lines and character columns.** Neovim converts between its byte-oriented
   cursor columns and the contract's character columns. Byte offsets are not part of the shared API.
8. **Current text is authoritative for positioning.** For an open modified target buffer, parse its
   displayed text rather than trusting an artifact or REPL line. A reported line is only an optional
   hint, never a substitute for finding the production form.
9. **Production-macro configuration is request data.** Each editor passes its existing configured
   macro-name → `:rule`/`:query` table. The shared namespace reads no editor global and keeps no
   project-specific mutable configuration.
10. **No source in logs or error payloads.** Existing transport debug statements must be redacted for
    source-bearing requests. Errors identify a failure code and safe context such as production name,
    byte count, or cursor, not the source itself.

## 3. Will 5–10K-line namespaces be a problem?

Not inherently. A 10K-line file at roughly 80–100 bytes per line is about 0.8–1.0 MB; 5K lines is
about half that. Escaping newlines and quotes increases the encoded request, and each runtime may
hold a few temporary copies, but payloads of this order are reasonable for a local editor backend.
Very wide generated lines can make a file much larger, so byte size—not line count—is the benchmark
input that matters.

The transport-specific answer is:

| Path | Assessment and requirement |
| --- | --- |
| bb | **Safe by design once stdin is used.** Putting a 1 MB source string in argv would risk `ARG_MAX` and is explicitly forbidden. Emacs uses a region-to-stdin process API; Neovim uses `vim.system`'s stdin support. stdout remains a small EDN result. |
| nREPL | **Viable with chunked literals; integration-tested in CIDER and Conjure at 10K lines (§14.9).** A single string literal above the JVM class-file constant limit (65 535 modified-UTF-8 bytes) fails to compile, so source travels as bounded `(str …)` chunks in one eval form. Encoding time, process-filter behavior, and total parse latency are recorded there. |
| Editor memory | Manageable at the expected sizes, but avoid unnecessary concatenated copies. Neovim currently joins buffer lines into one string; the transport then creates an encoded request. Do not additionally base64-encode the payload or include it in diagnostic strings. |
| Parser cost | Likely to dominate transport cost. Location metadata and a full-file AST can cost more than the source transfer. Benchmark before adding caching or streaming complexity. |

This plan therefore does **not** require temp files, base64, file-path-only requests, or a persistent
daemon. Temp files would add cleanup and privacy concerns; file paths cannot represent unsaved
buffers; base64 increases payload size; a daemon adds lifecycle and stale-state complexity.

If measurements show a problem at realistic sizes, optimize in this order:

1. eliminate accidental duplicate requests and logging;
2. combine backend stages only when that removes measured process/eval overhead;
3. consider a streaming reader that reads the `ns` form and only the top-level forms needed around
   the cursor, without asking either editor to find form boundaries;
4. only then evaluate a content-digest cache on the long-lived JVM. A fresh bb process cannot benefit
   from an in-memory parse cache, so caching is not a general solution.

Falling back to independently extracted editor snippets is not an acceptable optimization: it would
recreate the duplicated structural logic this plan removes.

## 4. Step 0 — characterization and benchmarks

Before moving code:

1. Convert the existing Emacs and `token_spec.lua` cases into one source/cursor/expected-context
   corpus. Include the pass-6 `ns` regressions, metadata, docstrings, props, logical wrappers,
   accumulators, tuple tokens, malformed input, and custom production macros.
2. Record any intentional current behavior that looks odd. Do not silently combine a parser rewrite
   with unrelated semantic improvements.
3. Add deterministic large-source fixtures or generators:
   - realistic 5K- and 10K-line namespaces containing nested Clara productions;
   - multibyte text before the cursor and before a target form;
   - a wide-line/byte-heavy stress case;
   - a source payload comfortably larger than typical argv limits, used to prove the stdin path.
4. Measure source bytes, encoded request bytes, total operation latency, and—where practical—peak
   memory on the pure parser, bb, CIDER/nREPL, and Conjure/nREPL paths. Keep measurements in the
   progress log; do not invent a latency budget before obtaining a baseline.
5. Run at least one real 10K-line request through each editor transport. Stubbed editor tests cannot
   detect argv, process-stdin, nREPL framing, or logging problems.

**Done when:** the behavioral corpus is executable without depending on the old implementations as
its expected output, and large-buffer baseline results are recorded.

## 5. Step 1 — reader feasibility spike

Spike a location-aware reader, with edamame as the leading candidate. bb already provides
`edamame.core` in the development environment; the JVM must declare any chosen library directly
rather than relying on clj-kondo's transitive dependencies.

The spike must demonstrate:

- start/end line and character-column metadata sufficient to recover exact source token text;
- sequential reading of top-level forms without evaluation and with reader evaluation disabled;
- comments, strings, regex literals, character literals, metadata (including map metadata), reader
  conditionals, `#_`, syntax quote, namespaced maps, and auto-resolved keywords;
- the shared `ns`-form reader's unknown-tagged-literal behavior;
- useful behavior for incomplete forms while the user is typing;
- cursor-at-token-end and collection-boundary rules matching the characterization corpus;
- correct handling of UTF-8/multibyte text and CRLF;
- acceptable 10K-line behavior from step 0.

If edamame cannot recover adequately from incomplete buffers, compare one alternative reader or a
small shared lexer. Do not proceed with two runtime-specific parsers, and do not weaken existing
behavior merely to fit a library.

**Done when:** the reader choice and incomplete-buffer policy are recorded, with parity and
large-buffer results.

## 6. Step 2 — shared navigation-context operation

Add a pure bb-loaded namespace, provisionally `clara.explorer.server.source-context`, with a builder
along these lines:

```clojure
(source-context/->navigation-context
  {:source source-text
   :cursor {:line line :column column}
   :production-macros {"defrule" :rule
                       "defquery" :query}})
```

Successful result:

```clojure
{:production "my.ns/my-rule"       ; absent outside a production
 :kind :rule                       ; absent outside a production
 :side :lhs                        ; structural side, as today
 :caller-ns "my.ns"
 :ns-form "(ns my.ns ...)"
 :token "Application"}
```

A cursor on no fact type is a **success with no `:token`**, not a failure: the editors already turn
that absence into their own “not on a fact type” wording. The only operation failures are
`{:error :invalid-cursor}` and `{:error :unreadable-source}`.

This operation owns:

- first top-level `ns` form extraction and namespace naming;
- enclosing production detection, aliases, metadata, and kind;
- top-level `=>` and structural side;
- docstring and props fact-type selection;
- plain/bound LHS types and nested `:and`/`:or`/`:not`/`:exists` wrappers;
- accumulator `:from`, including nested tuple fact types;
- tuple, string, and symbol fallback outside LHS-specific handling.

It does not resolve the token against analysis or a live namespace. The existing
`clara.explorer.server.ns-form` layer remains responsible for that.

Add schemas for the request and response. Keep this operation independent of registry selection and
analysis composition: it should be fast to invoke and test with source text alone.

The implementation tests must also prove the policies that the final context responses cannot observe
on their own:

- reader seeding returns the exact expected tag set, excluding tags in strings, comments, regex and
  character literals, namespaced maps, dispatch forms, and nested `#_` forms;
- reader-map and fallback-restart bounds hold, while malformed text or excess tags after a complete
  target form do not affect navigation;
- every insertion position in the coordinate fixtures round-trips from public code points to internal
  UTF-16 and back, with exact source slices at each boundary;
- recovered forms never leak synthetic delimiters or out-of-range source slices into results;
- benchmarks exercise `->navigation-context` itself at early, middle, and late cursor positions and
  record operation restarts, not only full-file `parse-string-all` timings.

**Done when:** the entire shared corpus passes on the JVM and under bb, including large-source and
coordinate cases, and the policy tests above pass.

## 7. Step 3 — transport shells

### Babashka

Add a source-context entry point to `explorer/bin/editor-client.bb` (or a small sibling entry point
if that keeps dispatch clearer). It reads one EDN request envelope from stdin and prints one small
EDN response. It does not read registry artifacts or compose an analysis.

Extend both editors' bb process helpers with a source-safe stdin path:

- Emacs supplies the request through process stdin rather than `call-process` arguments;
- Neovim supplies `stdin` to `vim.system` rather than appending the request to `argv`;
- both decode the same response and redact request contents from debug output.

### JVM/nREPL

Expose a thin `clara.explorer.server.client` function that calls the same pure operation. It needs no
registered explorer system beyond access to the shared namespace, although normal editor transport
selection may continue to require the existing server.

Both editors serialize the request as a real EDN string, with tests for quotes, backslashes, control
characters, multibyte text, and large input. Responses remain the current small EDN maps; no source
is printed by the JVM function or included in logs.

**Done when:** one real source request succeeds through bb, CIDER, and Conjure at 10K lines, and the
source-bearing payload is absent from argv, stdout, debug logs, and error logs.

## 8. Step 4 — migrate the editors

For each navigate or cursor-root provenance command:

1. Read the whole current buffer and cursor.
2. Call shared navigation-context on the selected transport.
3. Convert the returned keyword/string fields to the editor's local representation only as needed.
4. Preserve the current token-resolution and navigate/provenance flow for this slice.
5. Keep existing command guards (`queries have no RHS`, producer navigation outside a production)
   driven by the returned `:kind` and `:production`.

Delete, rather than permanently bypass:

- Neovim's `token.lua` structural implementation and tree-sitter production finder;
- both editors' `ns`-form source scanners;
- the corresponding Emacs structural functions;
- semantic editor tests now covered by the shared corpus.

Retain editor tests for:

- line/character-column ↔ native cursor conversion, including multibyte text;
- whole-buffer snapshot and unsaved-text behavior;
- request/response wiring on both transports;
- error display and command guards;
- one navigate and one cursor-provenance smoke case per transport.

Neovim no longer requires a Clojure tree-sitter parser for this feature once migration is complete.

**Done when:** both editor suites pass without the deleted implementations, and there is one shared
semantic corpus rather than parallel Lua and Elisp grammar suites.

## 9. Step 5 — shared production-position lookup

Add a second pure operation, provisionally `find-production-position`, over the same parsed-source
model:

```clojure
{:source source-text
 :production "my.ns/my-rule"
 :production-macros {"defrule" :rule
                     "defquery" :query}}
;; => {:line 42 :column 1}
```

It returns the opening form's position, not an arbitrary occurrence of the rule name. It handles
aliases, metadata, nested production forms, comments/strings, and configured macros using the same
reader and macro table as navigation-context.

Use it after an editor has chosen a target and obtained source text:

- for an open modified buffer, send the current buffer text;
- for a file opened from disk, send the text actually displayed;
- keep native var-backed CIDER/Conjure jumps as the first choice where they already work;
- if no matching production form exists, return not-found without moving point or pushing history.

Remove the Vim/Emacs fallback-head regexes, whole-symbol search fallback, and stale-line name checks
once parity is established. Source location still has the existing order: live REPL metadata/native
jump, open buffer, then source roots. This step changes form positioning, not that location order.

**Done when:** target-position cases run in the shared corpus, both editors land on the same form and
code-point column, failed searches have no UI side effects, and the old regex searchers are gone.

## 10. Step 6 — optional source-root unification

Only after steps 2–5 land, consider a bb/JVM source-file locator that accepts explicit roots and a
production name, walks namespace-munged `.clj`/`.cljc` candidates, validates the `ns` form, and
returns `{:file … :line … :column …}`.

Project-root discovery, configured roots, open-buffer enumeration, jar opening, and UI behavior stay
in the editors. Open modified buffers still use the text-based path from step 5.

This is optional because it removes additional duplicated filesystem walking but is not necessary to
solve token-selection drift. Do not couple it to the initial migration.

## 11. Testing and verification

### Shared behavior matrix

Run the same source/cursor corpus on JVM and bb for:

- every existing Emacs/Lua structural case;
- custom production macros and aliased heads;
- missing, malformed, and incomplete forms;
- global RHS and production-scoped LHS/RHS tokens;
- cursor at token start/end, brackets, strings, comments, and whitespace;
- multibyte characters before the cursor, tabs, CRLF, and final-newline variations;
- 5K/10K-line and byte-heavy sources.

Keep transport integration tests for actual stdin and nREPL behavior. Unit tests with mocked
transports are necessary but cannot establish payload safety.

### Editor behavior

Each editor retains only adapter/UX tests:

- text and cursor conversion;
- source-safe request encoding and stdin use;
- no source logging;
- target selection, file opening, cursor placement, window preservation, and jump history;
- provenance expansion behavior unchanged;
- forced-nREPL offline refusal and bb auto-selection unchanged.

### Quality commands

```bash
cd explorer
make test lint reflection-check format-check
make test-source-context-bb   # the same corpus/policy tests under babashka
make bb-smoke-test            # use the documented CLJ_CONFIG workaround if sandboxed
make bench-source-context bench-source-context-bb

cd ../editor/emacs
make test-tier1
make test
make check-elisp

cd ../editor/neovim
mise exec -- make check
```

Add real-editor/nREPL large-buffer smoke coverage manually if Tier 3 remains deferred. Record the
5K/10K-line measurements and any platform-specific limits in this file.

## 12. Separate follow-up: send raw tokens end to end

After source-context unification, investigate removing `editor-resolve-form.clj` from editor command
flow. `clara.explorer.server.client` already has live `ns-resolve` behavior, and
`clara.explorer.server.ns-form` supplies the static fallback, so editor-side pre-resolution may be
redundant.

Prove parity over the existing Z/S/N/B matrices before changing anything. If successful, raw tokens
would allow compact high-level `navigate-at` and cursor-based `provenance-at` operations, remove an
nREPL round trip, and retire the symlinked resolve template and its duplicated auto-keyword scanner.

This is deliberately not bundled with the source-parser migration: it changes resolution order and
transport call count, while steps 2–5 are intended to preserve behavior.

## 13. Completion criteria

This unification is complete when:

- one pure Clojure source-context implementation serves bb and nREPL for both editors;
- the Lua and Emacs Lisp sexp walkers, `ns` scanners, and production-search regexes are deleted;
- shared production positioning works against current buffer text;
- one shared semantic corpus replaces the parallel grammar suites;
- 10K-line source requests work over bb stdin, CIDER, and Conjure without argv use or source logging;
- all server/editor quality checks pass, and measured large-buffer results are recorded above.

---

## 14. Implementation log

### 14.1 Step 0 — shared corpus and reader baseline (done)

What landed:

- **One corpus**, `explorer/test-resources/clara/explorer/source_context/corpus.edn`,
  covering production detection (aliases, metadata, queries, nested forms, reader conditionals),
  custom production-macro tables, LHS/RHS side, plain/bound/accumulator/logical conditions, props,
  docstrings, tuple and string tokens, RHS/global fallbacks, `ns`-form extraction, coordinates
  (token boundaries, CRLF, tabs, multibyte), malformed/incomplete input, and — since §14.7 —
  reader elision (`#_` discards, non-matching and splicing reader conditionals), map/set identity,
  and cursors whose form precedes the `ns` form. A case is
  `:source` with a `‸` cursor marker plus `:expected`, optional explicit `:cursor`,
  `:production-macros`, `:note`, or `:expect-error`.
- **Loading and fixtures**, `explorer/test/clara/explorer/source_context/corpus.clj`: marker →
  1-based line and code-point column, default macros, structural validation, and deterministic
  5K/10K-line, multibyte, wide-line, and ~2 MB argv-stress fixtures.
- **Contract test**, `explorer/test/clara/explorer/source_context/corpus_test.clj`: corpus shape,
  unique ids, marker/cursor bounds, production/caller-ns consistency, `ns`-form and token
  substrings, success/error shape, and large-fixture shape/determinism.
- **Benchmark**, `explorer/test/clara/explorer/source_context/bench.clj` with a JVM entry point
  (`clara.explorer.dev.source-context-bench`) and the bb twin
  `explorer/bin/source-context-bench.bb`. Targets: `make bench-source-context` and
  `make bench-source-context-bb`.
- `borkdude/edamame` 1.4.27 is a **`:dev` extra-dependency only** for the spike. It moves to the
  main `:deps` when the shared namespace lands, or disappears with the reader if the decision is
  reversed.

Corpus cross-check against the existing editors (temporary scripts under `target/tmp`, not
committed). With every settled case now an ordinary assertion, the current editors differ exactly
where §14.3 says behavior changes:

| Editor | Result |
| --- | --- |
| Emacs (`Tier 2`, real `clojure-mode`/`cider`) | Matches except the accepted changes to opening-paren containment, incomplete-form recovery, `#_`, `DocumentCheck.`, whitespace look-back, comments, closing brackets, and missing/string production names |
| Neovim `token.lua` | Matches except the accepted token-semantic changes to `#_`, comments, closing brackets, and missing/string production names |

Those are the accepted step-4 changes, not regressions. The Neovim opening-paren case is not counted
because the temporary form finder is not tree-sitter; the real plugin’s tree-sitter production
finder already includes the opening paren, and `structural_spec.lua` remains the coverage for it.
Numeric-cursor and `:expect-error` cases are skipped by the editor scripts because they have no
marker. Live CIDER/Conjure source-bearing requests do not exist yet, so their transport cost is
recorded in step 3.

**Reader baseline** (edamame 1.4.27, `parse-string-all`, median of 5 after one warm-up; one
representative run — medians move by roughly ±20% between runs). Retained-memory figures are
directional, not exact: GC and JIT noise dominate them, and the architectural conclusion — stream
rather than hold the whole AST — does not depend on a precise byte count.

| Fixture | Lines | Source bytes | Forms | JVM median ms | bb median ms | JVM retained |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| realistic-5k | 5 003 | 266 684 | 501 | 15.66 | 12.32 | noisy (0 reported) |
| realistic-10k | 10 003 | 534 184 | 1 001 | 26.23 | 39.13 | ~11.7 MB |
| realistic-10k-mid | 10 003 | 534 184 | 1 001 | 25.28 | 50.77 | ~11.7 MB |
| multibyte-10k | 10 004 | 534 264 | 1 001 | 28.33 | 49.22 | ~11.7 MB |
| wide-line | 16 | 300 598 | 3 | 4.26 | 6.22 | ~0.3 MB |
| argv-stress | 16 | 2 000 598 | 3 | 27.27 | 40.97 | ~2 MB |

Transport envelope measurements (bb):

| Envelope | Source bytes | Request bytes | `edn/read-string` | `pr-str` | Note |
| --- | ---: | ---: | ---: | ---: | --- |
| realistic-10k | 534 184 | 546 256 | 4.6 ms | 12.1 ms | exact round-trip |
| argv-stress | 2 000 598 | 2 000 685 | 17.6 ms | 45.9 ms | exact round-trip |

- `bb -e nil` starts in about 10 ms warm; piping 2 MB through stdin costs about the same.
- A 534 KB argument still fits macOS `ARG_MAX`; the 2 MB fixture fails in the shell with
  `Argument list too long`. This is the concrete argv evidence §2.4 asks for.
- **Reader cost is not the problem; retaining the full AST is.** `parse-string-all` holds
  ~11.7 MB for a 534 KB namespace. Step 2 should stream top-level forms with
  `edamame/parse-next` and keep only the `ns` form plus the form containing the cursor. That also
  makes a later incomplete top-level form irrelevant.

### 14.2 Step 1 — reader spike (edamame)

Demonstrated on both the JVM and bb, with the same results:

- **Location metadata** is present by default on every `IObj`: 1-based `:row`/`:col`, end-exclusive
  `:end-row`/`:end-col`. Slicing the original source by that range recovers the exact token text
  (a tuple vector, a string with escapes, a keyword, a symbol) — no second tokenizer.
- **Columns are UTF-16 code units**, not Unicode code points: edamame gives `(😀a)` `end-col 6`
  where the visible column is 5. See the decision in §14.3.
- **`:location?` is a predicate, not a boolean.** Passing `true` throws
  `Boolean cannot be cast to clojure.lang.IFn`; omit it and every form gets locations.
- **Use `:all true` for the Clojure reader surface**, plus `:read-cond :allow :features #{:clj}`
  and an `:auto-resolve` function for `::kw`. `:all` enables `:quote`, `:deref`, `:fn`, `:regex`,
  `:var`, `:syntax-quote`, and `:read-eval`; without them ordinary rule RHS code (`#(...)`, `@x`,
  `#'`, regex literals, syntax quote) makes the whole enclosing form unreadable.
  Crucially, edamame's `:read-eval` **does not evaluate**: it reads `#=(…)` as
  `(edamame.core/read-eval …)`. That is safe for source analysis and avoids rejecting a whole file
  because of an unrelated `#=` form. Pinned to 1.4.27; if a future edamame changed that contract,
  the option would need revisiting.
- **Unknown tags have no catch-all option** in 1.4.27. Step-2 policy: one linear, best-effort
  pre-scan — the same scanner used for incomplete-form recovery — collects likely `#tag` readers
  outside strings, comments, regex literals, character literals, and `#_`-discarded forms, then
  seeds `:readers {<tag> (fn [v] (tagged-literal <tag> v))}` before parsing. The scan is an
  optimization, never a readability decision: scanner failure or its 256-reader seed limit returns
  the readers collected so far, and edamame alone decides whether the forms needed for navigation
  are readable. Later malformed text or excess tags therefore cannot fail a complete target form
  merely because the whole-file scan saw them. If the scan misses a needed tag and edamame reports
  it, restart the operation at most 8 times, preserving discovered readers; only a needed tag that
  still cannot be registered within those bounds yields `:unreadable-source`. Tags inside `#_` are
  skipped by the scanner and, even if one were registered, edamame's suppress path discards the
  form before dispatch. Direct scanner tests must inspect the collected tag set; the corpus proves
  the final context but cannot prove which readers were seeded.
- **Streaming works**: `(edamame/parse-next (edamame/reader source) (edamame/normalize-opts opts))`
  reads one top-level form at a time. `parse-next` requires *normalized* options. A complete
  production followed by an unterminated later form resolves without ever reading the later form.
- **`parse-next+string` is not the `ns`-form extractor**: on a `source-reader` it returns leading
  comments as part of the string (`";; header\n  (ns …)"`). Slice by form metadata instead.
- **Incomplete enclosing form needs recovery.** Edamame throws at EOF. A small string/comment/char-
  literal-aware scan of unmatched open delimiters plus synthetic closing delimiters was verified to
  recover: a missing `]`/`)`, an incomplete constraint form, an incomplete syntax quote, and an
  incomplete `#(…)` function literal. An unterminated string cannot be recovered and should be
  `:unreadable-source`.

### 14.3 Decisions (accepted in review 1; implementation follows in step 2)

1. **Public columns are Unicode code points; internal coordinates stay UTF-16.** One conversion at
   each boundary, not one per metadata position:

   ```text
   editor native cursor
           │ editor adapter
           ▼
   public code-point line/column
           │ shared source-context
           ▼
   edamame UTF-16 line/column  ← range checks and exact `subs` use this
           │
           │ only when returning a target position (step 5)
           ▼
   public code-point line/column
           │ editor adapter
           ▼
   editor native cursor
   ```

   Shared conversion on the affected line:
   ```clojure
   ;; public 1-based code-point column -> zero-based UTF-16 line offset
   (.offsetByCodePoints ^String line-text 0 (dec column))

   ;; zero-based UTF-16 line offset -> public 1-based code-point column
   (inc (.codePointCount ^String line-text 0 utf16-offset))
   ```
   Both work on the JVM and in babashka. No surrogate fast path initially.

   Emacs uses character offsets, never visual columns:
   ```elisp
   (- (point) (line-beginning-position))
   (goto-char (+ (line-beginning-position) column-offset))
   ```
   Neovim uses `vim.fn.charidx(line_text, byte_column)` and
   `vim.fn.byteidx(line_text, character_column)`, adding one when crossing to or from the public
   1-based column.

   Contract wording: 1-based lines; columns count Unicode code points — not bytes, UTF-16 units,
   grapheme clusters, or display cells. A tab is one code point; `😀` is one code point; `e` plus a
   combining acute is two code points; a ZWJ family is several. `line-code-point-count + 1` is the
   valid end-of-line insertion column. The corpus helper now uses `String.codePointCount`.
2. **Cursor on a production's opening paren counts as inside.** Emacs currently says outside
   (`backward-up-list` from `(`), tree-sitter includes it. Include it: the parsed form's range
   contains the cursor, which is the simplest and most useful rule.
3. **No symbol look-back over whitespace.** Emacs's `cider-symbol-at-point 'look-back` skips back over
   whitespace to the previous symbol; Lua only looks one character back. Use the Lua rule: a token
   must contain the cursor or end immediately before it; whitespace/comments/brackets yield no token.
   This makes “not on a fact type” predictable.
4. **Incomplete enclosing form**: recover by closing unmatched delimiters; otherwise return
   `:unreadable-source`. Synthetic delimiters are analysis-only: they never leak into `:token` or
   `:ns-form`, and returned ranges are clamped to the original source. An unterminated string is
   `:unreadable-source`. `#=(…)` is not an error: edamame reads it as a marker form without
   evaluating it.
5. **Unreadable first form**: no `:ns-form`/`:caller-ns`; the operation returns
   `:unreadable-source` rather than guessing.
6. **A production name must be a symbol.** `(defrule "foo" …)` is not a production (Emacs currently
   accepts any form as the name; tree-sitter requires a symbol).
7. **Intentional behavior changes**, recorded rather than smuggled in:
   - a `#_`-discarded form before a fact type is skipped, so the token is `Application`, not
     `#_Ignored`;
   - the full source symbol is used for Java constructor syntax, so `DocumentCheck.` keeps its dot
     (Emacs currently drops it; the backend already normalizes it);
   - `:caller-ns` comes from the buffer's `ns` form, not a connected REPL, because the shared
     operation receives source text only. The editors should use the returned `:caller-ns` after
     step 4 even when a REPL is connected.
8. **Keep the odd docstring fallback for this slice.** A cursor on a non-fact word inside a
   docstring currently yields the whole docstring string as the token. It is preserved while the
   parser moves, and belongs in a separate small follow-up; changing it here would mix a semantic
   fix into a parser migration.

All settled decisions above are ordinary corpus assertions. The current-editor differences are
enumerated in §14.1.


### 14.4 Review 1 incorporation

[`repl-free-navigation-editor-unification-rev-1.md`](./repl-free-navigation-editor-unification-rev-1.md)
accepted the spike and listed pre-step-2 items. All are addressed:

| Review item | State |
| --- | --- |
| §2 coordinate design: public code points, internal UTF-16, one conversion at each boundary | recorded in §14.3 item 1; corpus helper uses `String.codePointCount` |
| §3 astral / code-point corpus coverage | added astral-before-token, astral-before-nested-production, combining sequence, ZWJ family, tab+astral, token-start-after-astral, token-end-at-line-end, numeric min/max columns, and invalid-cursor expectations; focused unit tests pin code-point columns |
| §3 editor adapter conversion (tab+emoji) | design and recipes recorded in §14.3 item 1; adapter tests land with the transport/migration steps, since no adapter exists yet |
| §4.1 opening paren | accepted: production found, no token; corpus case is ordinary |
| §4.2 no whitespace look-back / closing bracket | accepted: no token; corpus cases are ordinary |
| §4.3 incomplete-form recovery | accepted with synthetic-delimiter and range-clamping constraints; corpus cases are ordinary |
| §4.4 `#=` | accepted as inert, non-evaluating reader syntax; `malformed/read-eval-marker` is ordinary |
| §4.5 unreadable first form | accepted: `:unreadable-source`, no guessed namespace; corpus case is ordinary |
| §4.6 production names | accepted: symbol-only; missing/string names are not productions but keep the global token fallback |
| §4.7 intentional changes | accepted: `#_` skip, `DocumentCheck.` dot, buffer `ns` source of `:caller-ns` |
| §4.8 docstring fallback | accepted for this migration; separate follow-up |
| §5.1 `ns-form` validation was inert | fixed to read `[:expected :ns-form]`; `expected-ns-form-is-actually-validated` proves a bad value is rejected |
| §5.2 unknown-tag policy | recorded in §14.2: one pre-scan, bounded reader map, bounded fallback restarts; multiple-tag corpus case added |
| §5.3 pending accounting | all settled cases are ordinary assertions; the now-unused `:pending` mechanism was removed |
| §6 benchmark reading | retained figures treated as directional; streaming is the chosen step-2 shape; live CIDER/Conjure remains step 3 |

### 14.5 Corpus and reader-policy hardening (done)

The corpus and roadmap now close the remaining policy gaps before step 2:

- Error expectations accept only supported error codes, cannot coexist with a success map, and retain
  integer cursor shape checks even when an invalid cursor is expected. Negative tests pin each rule.
- The unused `:pending` case mechanism is removed instead of being simultaneously supported and
  forbidden. Every corpus case is an ordinary assertion.
- Default production macros have one source: the corpus EDN's `:default-production-macros` value.
- The unknown-tag pre-scan is explicitly best-effort and non-authoritative, so it cannot make later
  malformed forms or excess irrelevant tags break a complete target. Direct scanner, bounds,
  non-interference, coordinate round-trip, recovery-range, and real-operation benchmark requirements
  are step-2 completion criteria in §6.
- Progress prose describes behavior and verification without maintaining corpus/test-case totals.

Step 2 is ready to start.


### 14.6 Step 2 implementation (done)

Landed:

- `clara.explorer.server.source-context/->navigation-context`, a pure, bb-loaded operation. It takes
  `{:source :cursor :production-macros}` and returns the context map or one of the two stable error
  codes. Schemas `NavigationContextInput`, `NavigationContext`, `NavigationContextError`, and
  `NavigationContextResponse` live in `clara.explorer.server.schema`.
- Streaming `edamame/parse-next` (not `parse-string-all`): only the first `ns` form and the form
  containing the cursor are retained. Earlier/later forms are parsed or skipped as needed; a later
  incomplete form is never read once the target form is found.
- **Positions without `:postprocess`.** Edamame attaches location metadata only to `IObj` values, so
  keywords, strings, and numbers — common fact types — would have no position. Edamame's
  `:postprocess` hook cannot be used for this: it also wraps reader-conditional feature keywords and
  breaks `:read-cond :allow`. Instead, after a top-level form is found to contain the cursor, it is
  annotated once: `IObj` values use edamame locations; non-`IObj` values are wrapped in `Located`
  with spans computed from the parent's source text by the shared lexical scanner.
- The scanner is shared by reader-tag seeding, `#_` skipping, child-span discovery, and incomplete
  form recovery. It returns the exact seed tag set, the delimiter stack, a synthetic recovery suffix,
  or a reason recovery is unsafe. Recovery appends delimiters after a newline (so a trailing comment
  cannot swallow them), rejects unterminated strings and mismatched closers, and clamps every source
  slice to the original text.
- Unknown-tag policy: one best-effort pre-scan seeds up to `max-seeded-tags` readers; a missed tag
  restarts the operation at most `max-reader-restarts` times with accumulated readers. Diagnostics in
  `*diagnostics*` record seeded count, restarts, recovery, and limit failure.
- Public code-point ↔ internal UTF-16 conversion lives in `public-column->utf16-offset` and
  `utf16-offset->public-column`; range checks and `subs` use UTF-16 throughout.

Tests and verification:

- `clara.explorer.server.source-context-test` runs the entire corpus and the large fixtures (early,
  middle, and late cursors, multibyte, wide line, and the ~2 MB argv-stress source), plus direct
  policy tests for reader seeds, recovery safety, restart bounds, later-form non-interference,
  coordinate round-trips, synthetic-delimiter non-leakage, and schema validation.
- `clara.explorer.source-context.corpus-test` continues to validate the corpus/fixture shape.
- `make test` (JVM), `make test-source-context-bb` (same tests under bb), `make lint`,
  `make reflection-check`, and `make format-check` pass.
- The operation benchmark now exercises `->navigation-context` itself at early/middle/late cursors
  and records restarts, seeded readers, recovery, and correctness. Representative medians:

| Fixture | Source bytes | JVM op median | bb op median | Restarts |
| --- | ---: | ---: | ---: | ---: |
| realistic-5k (late) | 266 684 | 28.5 ms | 98.6 ms | 0 |
| realistic-10k-early | 534 184 | 26.9 ms | 167.2 ms | 0 |
| realistic-10k (late) | 534 184 | 52.5 ms | 198.3 ms | 0 |
| realistic-10k-mid | 534 184 | 41.8 ms | 190.2 ms | 0 |
| multibyte-10k | 534 264 | 52.7 ms | 199.1 ms | 0 |
| wide-line | 300 598 | 5.4 ms | 87.3 ms | 0 |
| argv-stress | 2 000 598 | 34.2 ms | 572.9 ms | 0 |

The reader-only `parse-string-all` table remains in the benchmark output as a baseline; the
operation table is the one that matters for editor latency. bb is slower because the scanner and
streaming loop run in interpreted babashka, but remains within an interactive budget for the tested
sizes. End-to-end CIDER/Conjure transport and logging safety are measured in §14.9. Native cursor
conversion belongs to the step-4 editor adapters.

### 14.7 Review 3 incorporation (done)

[`repl-free-navigation-editor-unification-rev-3.md`](./repl-free-navigation-editor-unification-rev-3.md)
found two defects in the staged step-2 implementation: fallback spans could be assigned to the wrong
parsed node, and namespace evidence depended on the cursor following the `ns` form. Both reproduced
and both are fixed. The review's analysis was incomplete, though, and one of its reproducers was
malformed; §14.7.1 records where its direction had to be corrected, and §14.7.2 what it missed.

| Review item | State |
| --- | --- |
| §2.1 root cause: positional pairing of parsed children with lexical spans | accepted — replaced by a correspondence invariant (§14.7.3) |
| §2.2 reproduced table | accepted and reproduced, with one correction to its props snippet (§14.7.1) |
| §2.3 required design correction | accepted in substance; "make span discovery account for map iteration order" is not implementable — maps and sets are matched by identity instead (§14.7.1) |
| §2.4 regression coverage | added for every listed case, on JVM and bb; sets, named character literals, and metadata-prefixed types added beyond the list |
| §3.1 pre-namespace cursor loses `:caller-ns` | accepted; fixed by acquiring namespace evidence and the cursor's form independently |
| §3.2 coverage | all five listed layouts added, plus "no `ns` form at all" and "unknown tag between the cursor's form and the `ns` form" |
| §4 performance guidance | `->cursor-offset` no longer splits the whole source into lines; `line-starts` is computed once per source and reused across attempts. Deeper profiling stays a follow-up; no daemon or cache was added |

#### 14.7.1 Where the review's direction had to be corrected

- **Its props reproducer is not valid Clara syntax.** Props precede the LHS conditions, so
  `(r/defrule foo [A] {:clara-rules/insert-types […] } => 1)` puts that map in *condition* position,
  and the report of `:side :lhs` plus the whole vector describes that, not props handling. The
  conclusion still holds: with the props map after the name
  (`(r/defrule foo {:clara-rules/insert-types [#_Ignored ::thing]} [?x <- ::a] => 1)`), the same
  defect produced a wrong side and the whole props vector as the token. The corpus case uses the
  valid layout.
- **"Stop relying on map iteration order" cannot be done from the source side.** The parsed map does
  not carry source order, and reordering the source spans cannot be reconciled with a map whose
  iteration order is a hash order. The two workable directions were re-reading each entry or matching
  entries by key. Key identity is used: map keys and set elements are unique, so the key read back
  from its own span identifies exactly one parsed entry — which is precisely the property that makes
  duplicate *values* safe, as §2.4 demands. Rebuilding the collection from slice reads was rejected
  because a slice read carries locations relative to the slice, and any annotation that trusted those
  would place nested nodes at whole-file positions they do not own.

#### 14.7.2 What the review missed

- **Named, octal, and Unicode character literals.** The shared scanner treated every character
  literal as two characters, so `\newline`, `\o101`, and `\u00e9` left their tail behind and shifted
  every following sibling span. `(\newline "x")` returned no token for `"x"`; `\a` worked, which is
  why no existing case caught it. `skip-char-literal` now consumes the alphanumeric run.
- **Sets.** A hash set's parsed iteration order never matches source order, not only for maps and not
  only past eight entries.
- **Non-matching reader conditionals are elided, not just misaligned.** Edamame drops a conditional
  with no matching feature, so `[#?(:cljs ::b) ::a]` loses a source child; the old code also reported
  the whole `#?(…)` dispatch as the token.
- **`#?@` splicing is the mirror case.** One source child becomes several parsed children, so elision
  handling alone cannot fix it; the selected branch's own children are enumerated instead.
- **Metadata on a fact type produced a wrong token.** Edamame's location for a form with metadata
  starts at the `^`, so `[^{:a 1} Thing]` returned `^{:a 1} Thing`. That is a wrong token in the same
  sense the review blocks on, and it would have failed token resolution in step 4. Token text now
  skips leading metadata prefixes.
- **The pre-namespace fix needs two rules the review did not state.** A cursor whose form precedes
  the `ns` form must return the pending context when the rest of the file is unreadable or has no
  `ns` form at all — otherwise acquiring the namespace turns a working navigation into
  `:unreadable-source`. And an unknown tag after the cursor's form must still trigger a seeding
  restart rather than being swallowed, because the restart is how the namespace gets found.
- **The review's reason for avoiding `:postprocess` was untested.** It is still avoided, but for a
  verified reason: post-processing wraps the reader-conditional *feature keywords*, and edamame then
  rejects `#?(…)` with a feature-must-be-a-keyword error. That is now recorded in the namespace
  docstring rather than left as folklore.

#### 14.7.3 The invariant that replaced positional pairing

> A fallback span is assigned only when the source children provably correspond to the parsed
> children; otherwise that collection's children get no spans and token selection fails closed.

Source order is now *established* rather than assumed, so the correspondence is reachable:

- `#_` discards contribute no child (`skip-elided-trivia`);
- a reader conditional contributes its selected branch, none when no feature matches, and its
  branch's children when it splices (`conditional-branch`, `conditional-child-spans`), using the same
  `read-cond-features` set the reader is configured with;
- maps and sets are matched by key/element identity, rebuilt in source order;
- sequential collections are paired positionally only after the counts agree, so any unmodelled
  elision declines the annotation instead of shifting every following sibling.

`IObj` nodes keep their own edamame location throughout, so failing closed is subtree-local: a
collection that cannot be annotated loses non-`IObj` leaves only, which is why a nested conditional
that is itself elided yields no token rather than a wrong one.

Corpus and policy additions (`explorer/test-resources/.../corpus.edn`,
`explorer/test/clara/explorer/server/source_context_test.clj`):

- LHS: discarded keyword and string types, metadata-prefixed type, matching / `:default` /
  elided / string reader conditionals, a nested tuple that must not take a sibling's span;
- props: discarded element, a map past array-map order, and the corrected props layout;
- RHS: discarded string, named and Unicode character literals, a map past array-map order, set
  element, splicing conditional, duplicate sibling values, and a nested elided conditional that must
  yield no token;
- namespace: top-level string, `(comment …)`, whitespace, production-before-`ns`, an incomplete form
  after `ns`, an unknown tag between the production and `ns`, and no `ns` form at all;
- direct policy tests: `child-texts` pins the elision/conditional/splice enumeration, and
  `unprovable-child-correspondence-assigns-no-spans` pins fail-closed both ways (a span that does not
  cover every child assigns nothing; one that does assigns every child).

`explorer/test/clara/explorer/source_context/corpus_test.clj` no longer hardcodes the corpus's
namespace names: a qualified production name must start with its `:caller-ns`.

#### 14.7.4 Verification and measurements

`make test`, `make test-source-context-bb`, `make lint`, `make reflection-check`,
`make format-check`, and `make bb-smoke-test` all pass. Operation medians after the fix (same
fixtures as §14.6; medians move by roughly ±10 % between runs):

| Fixture | Source bytes | JVM op median | bb op median | Restarts |
| --- | ---: | ---: | ---: | ---: |
| realistic-5k (late) | 266 684 | 30.0 ms | 75.3 ms | 0 |
| realistic-10k-early | 534 184 | 28.0 ms | 124.0 ms | 0 |
| realistic-10k (late) | 534 184 | 56.4 ms | 151.0 ms | 0 |
| realistic-10k-mid | 534 184 | 44.6 ms | 137.9 ms | 0 |
| multibyte-10k | 534 264 | 55.8 ms | 150.2 ms | 0 |
| wide-line | 300 598 | 5.2 ms | 58.7 ms | 0 |
| argv-stress | 2 000 598 | 31.2 ms | 389.0 ms | 0 |

The added correctness work costs no measurable JVM latency: conditional refinement and key reads only
run on forms that contain such constructs. bb did move, and it moved further than the `str/split`
removal alone can explain (an earlier run of the same implementation was ~25 % slower across every
fixture), so treat the bb delta as load-dependent rather than as a measured speed-up. As §4 of the
review says, this is not yet the interactive budget — step 3 still owes end-to-end stdin/nREPL
measurement and logging safety; native cursor conversion remains a step-4 adapter responsibility.

Remaining known limits, deliberately not fixed here:

- a first form that is itself incomplete (including an in-progress `ns` form) stays
  `:unreadable-source`, per §14.3 item 5;
- a nested conditional whose selected branch is itself elided fails closed (§14.7.3);
- map entries whose key cannot be read as one form — an identity-equality `Pattern` key, for
  example — fail closed for that map;
- `line-starts` is recomputed for the recovered variant, and restarts re-enter `analyze`; both are
  bounded and unmeasured, so they stay on the profiling list rather than being optimised blind.

### 14.8 Conditional-refinement follow-up (done)

The non-splicing conditional path now applies the correspondence invariant to the selected branch
itself, not only to the conditional's parent. A selected branch may be another conditional or may
contain discarded forms, so its raw text is not automatically the parsed node's token.

- `conditional-branch` skips reader-elided forms while looking for features and branch forms.
- `conditional-child-spans` recursively refines a selected branch that is itself a conditional and
  preserves the outer dispatch boundary when control returns to the parent.
- A branch that still cannot be proven to correspond fails closed; the existing nested-elided case
  retains that behavior.
- Corpus and direct scanner tests cover nested matching conditionals, nested `:default` selection,
  and discarded keyword/string forms in selected branches on the LHS and RHS.
- The full JVM and bb source-context suites, lint, reflection, formatting, and bb smoke checks pass.

### 14.9 Step 3 — transport shells (done)

Landed:

- **bb entry point.** `bin/editor-client.bb --source-context` reads one
  `NavigationContextInput` EDN map from **stdin** and prints one small EDN response. It needs no registry
  selection and composes no analysis, so the editors spawn it without the unit prompt. A positional
  argument after the flag is refused; `--list-units`, `--provenance`, and navigate are unchanged.
- **JVM shell.** `clara.explorer.server.client/navigation-context` calls the same pure operation. It
  needs no registered explorer system. Diagnostics log the cursor, source byte count, and macro
  count on entry, then production/kind/side/token-presence — never source or `:ns-form`. An
  unexpected throw answers `{:error :source-context-failed}`, a shell-level code added to
  `schema/NavigationContextError`, so a bug cannot surface an exception message that quotes source.
- **Emacs.** `clara-explorer--source-context` dispatches to
  `clara-explorer--bb-source-context` or `clara-explorer--eval-edn`. The bb path uses
  `make-process` with a **stdin pipe** (`process-send-string` + `process-send-eof`), not
  `call-process-region`: the latter writes its region to a temp file, which would put buffer text on
  disk. `clara-explorer--eval-edn` gained a `redact` flag used by the source-context path, so neither
  the request nor the nREPL stack trace is written to *Messages* on failure.
- **Neovim.** `conjure.bb_source_context` passes `stdin = request_edn` to `vim.system`; argv is exactly
  `{bb, script, --source-context}`. `conjure.source_context` dispatches to it or to `conjure.eval_edn`
  with `redact = true`, which keeps request text out of `:ClaraExplorerLastError`, the notify message,
  and debug tracing (which records only request/response byte counts and exit status).

#### 14.9.1 The nREPL string-constant limit (a real finding)

A live CIDER request with a single 534 KB string literal failed with
`Syntax error (IllegalArgumentException) compiling fn*`: the JVM class-file constant pool caps one
modified-UTF-8 string at 65 535 bytes, so the source cannot be one literal in the eval form. The nREPL
binding is otherwise fine — the same request succeeded once the source was sent as `(str chunk …)`.

- Both editors now split source into character-aligned chunks whose **UTF-8** length is at most
  30 000 bytes, then send them as separate literals in the one eval form. 30 000 leaves room for the
  two growth cases in modified UTF-8: NUL doubles, and an astral character grows from 4 to 6 bytes.
- This is one request, not one per chunk: the chunked literals are arguments to one `str`. bb keeps a
  single EDN literal on stdin, where no compiler limit applies.
- The first live CIDER failure also confirmed the old diagnostic path leaked the whole request into
  *Messages*; that is what the `redact` flag now blocks. Conjure's error record had the same shape and
  is redacted the same way.

#### 14.9.2 Verification

All explorer gates pass on JVM and bb. New
`clara.explorer.server.editor-client-source-context-test` spawns a real bb process for: a small
source, the 10K-line `realistic-10k` fixture, a hostile source (quotes, backslashes, control
characters, and multibyte combining/astral text), the ~2 MB `argv-stress` fixture, an invalid cursor,
and refusal of source passed in argv. New `client-test` cases pin the system-free JVM shell and the
redacted failure code.

Editors:

- Emacs Tier 1 and Tier 2 pass, including the hostile round-trip, chunk bounds, transport dispatch,
  redaction, and a real 10K-line bb request. `make check-elisp` passes.
- Neovim `make check` passes; new specs cover request round-trip, chunk bounds, character-safe
  splitting, stdin/argv separation, decode/error paths, redaction, and a real 10K-line bb request.

Real editor transports, `realistic-10k` (10 003 lines, 534 184 source bytes, cursor on
`::item-999`), one representative run each; medians move with machine load:

| Editor | Transport | Request | Wall time | Result |
| --- | --- | --- | ---: | --- |
| Emacs (CIDER 2.0.1, Eldev) | bb subprocess | EDN on stdin | 446 ms | `big.ns/rule-999`, `:lhs`, `::item-999` |
| Emacs (CIDER 2.0.1, Eldev) | nREPL 1.7.0 | chunked literals, one eval | 135 ms | same |
| Neovim (Conjure, nvim 0.12) | bb subprocess | EDN on stdin | 238–243 ms | same |
| Neovim (Conjure, nvim 0.12) | nREPL 1.7.0 | chunked literals, one eval | 108–139 ms | same |

One Conjure nREPL run took ~2.5 s immediately after a CIDER run on the same server; repeated runs
settled at 108–139 ms, so it is treated as load/GC noise rather than transport cost. The earlier
per-stage operation table (§14.7.4) still holds for pure parse time.

Source safety evidence:

- argv: Emacs and Neovim unit tests assert the exact subprocess command contains only the flag; the
  explorer test shows a positional source argument is refused.
- stdout/stderr and server logs: after the live runs the nREPL console log contains no source marker
  and no source lines; the bb response is a small context map.
- editor logs/error buffers: redaction tests drive a failing nREPL eval and assert the source text is
  absent from *Messages*, the notify text, and `:ClaraExplorerLastError`.

Remaining known limit: a single editor-level request still carries the whole buffer, as §2.6
requires; the nREPL path's chunking fixes the compiler limit without adding round trips. Step 4 is
next.

### 14.10 Transport hardening and handoff (done)

The transport shells now cover the failure modes found in their first integration pass:

- Emacs chunk scaling uses each chunk's length, so multibyte input produces a small bounded set of
  literals rather than thousands of one-character chunks. Both editors' multibyte suites assert the
  expected chunk count and exact source reconstruction.
- Both editors serialize every C0 control as EDN-safe text (`\u0008` and `\u000c` included),
  independent of Emacs printer settings. The bb pipe explicitly uses UTF-8 without EOL translation,
  and empty/NUL-containing sources have coverage.
- Neovim chunking is a linear UTF-8 byte-boundary walk, and synchronous nREPL throws are redacted
  from debug logs as well as callbacks and `:ClaraExplorerLastError`.
- JVM diagnostics compute source byte length only for string input and only once; client argument
  schema validation cannot throw a source-bearing error before the safe shell. Tests prove the
  system-free path, malformed-input behavior, and log redaction.
- bb `--source-context` exits before `bootstrap.bb` and artifact/navigation loading, adds only
  `explorer/src` to bb's classpath, and requires one EDN map on stdin. Empty, scalar, and malformed
  input fail non-zero without quoting the payload.
- Emacs allocates bb buffers only after validating the script, cleans up a live process on every
  exit path, and forwards the connection when resolving transport.
- Redacted nREPL diagnostics use source-bearing wording rather than naming navigation-context, so
  the step-5 position operation can share the same eval helpers. Neovim's source-context form uses
  `requiring-resolve`, matching the other JVM calls.

Step 4 explicitly owns the native cursor adapters: Emacs point offsets from
`line-beginning-position`, Neovim `charidx`/`byteidx`, and tab + astral round-trip tests. Those
adapters were not part of the step-3 transport primitives.

Step 4 is next.
