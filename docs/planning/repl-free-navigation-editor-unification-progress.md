# Plan & Progress: Unify editor source navigation in shared Clojure

Status: **complete — all steps (0–8, 2b, and 7b review cleanup) done**. This is a follow-up to
[`repl-free-navigation-plan.md`](./repl-free-navigation-plan.md) and
[`repl-free-navigation-progress.md](./repl-free-navigation-progress.md). The REPL-free token-resolution work is
complete; this plan moves the remaining duplicated source-structure and target-position logic out of
Emacs Lisp and Lua.

The parser decision was revised after step 2: the operation is built on rewrite-clj's concrete
syntax tree (step 2b, §14.4). The reasoning is in §14.2, and the probe evidence backing it lives under
[`probes/source-context-rewrite-clj/`](./probes/source-context-rewrite-clj/).

## Status

| Step | State |
| --- | --- |
| 0 — characterize current behavior and large-buffer costs | **done; the live transport measurement moved to step 3 and is recorded in §14.9** |
| 1 — choose and prove the shared source reader | **superseded — edamame was spiked and adopted here, then replaced in step 2b** |
| 2 — shared navigation-context operation | **done; parser replaced in 2b (§14.4). The decisions in §14.3 still bind** |
| 2b — replace the reader with a rewrite-clj CST | **done — corpus, transports, and both editor suites pass on the rewritten parser (§14.4)** |
| 3 — bb and JVM transport shells | **done — real 10K-line requests through bb, CIDER, and Conjure (§14.9); nREPL sources are chunked below the JVM string-constant limit** |
| 4 — migrate both editors and delete their structural parsers | **done — both editors run on shared `source-context`; Elisp/Lua structural walkers, tree-sitter finder, and `:ns-form` scanners deleted (§14.11)** |
| 5 — shared production-position lookup | **done — `find-production-position` shared across JVM and bb, 32 target-position corpus cases, both editors migrated and old regex searchers deleted (§14.12)** |
| 6 — optional source-root unification | **done — `clara.explorer.server.source-locate` shared across JVM and bb (`--locate-production`), both editors' filesystem walkers deleted (§14.13)** |
| 7 — documentation and full verification | **done — shared and editor docs updated, benchmarks and full JVM/bb/Emacs/Neovim gates green (§14.14)** |
| 7b — review cleanup (`server.editor.*`, `test/bin/`, `--navigation-context`) | **done — editor-only namespaces grouped under `clara.explorer.server.editor.*`, test/bench bb scripts moved to `explorer/test/bin/`, CLI flag & error aligned on `--navigation-context` (§14.15)** |
| 8 — send raw tokens end to end (§12) | **done — editors send raw tokens directly with `:ns-form`; `resolve-form.clj`, editor symlinks, duplicated scanner, and pre-resolution round trips retired (§14.16)** |

All planned steps (including Step 8 / §12) are complete.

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
3. **No new regex parser, and no reader.** Parse the buffer into a concrete syntax tree with
   rewrite-clj. Step 1 spiked a location-aware reader (edamame) first; step 2b replaces it because a
   reader discards exactly the trivia, dispatch forms, and source order that navigation needs (plan
   update, §2).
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
| Parser cost | **A whole-file parse is accepted; streaming bought nothing.** In the step-2b probe a whole-file rewrite-clj parse of the 10K fixture takes 36–47 ms on bb and ~20 ms on the JVM — faster than the streaming reader it replaces — and the 2 MB fixture parses in ~30 ms on bb. Benchmark before adding caching complexity. |

This plan therefore does **not** require temp files, base64, file-path-only requests, or a persistent
daemon. Temp files would add cleanup and privacy concerns; file paths cannot represent unsaved
buffers; base64 increases payload size; a daemon adds lifecycle and stale-state complexity.

If measurements show a problem at realistic sizes, optimize in this order:

1. eliminate accidental duplicate requests and logging;
2. combine backend stages only when that removes measured process/eval overhead;
3. only then evaluate a content-digest cache on the long-lived JVM. A fresh bb process cannot benefit
   from an in-memory parse cache, so caching is not a general solution.

Falling back to independently extracted editor snippets is not an acceptable optimization: it would
recreate the duplicated structural logic this plan removes.

## 4. Step 0 — characterization and benchmarks (done)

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

## 5. Step 1 — parser selection (done; superseded by step 2b)

Step 1 spiked a location-aware reader and chose edamame. Its decisions about coordinates, containment,
and recovery still bind where §14.3 records them; the library choice did not hold, and step 2b
replaces it (§6, step 2b).

Requirements a parser must meet on both runtimes:

- positions on every node — 1-based rows, end-exclusive UTF-16 columns — without evaluation and
  without a reader dispatch that can fail on an unregistered `#tag`;
- every construct kept in source order: comments, `#_`, `#?`/`#?@`, tagged literals, metadata,
  character/regex/string literals, syntax quote, `#=`;
- exact token text recoverable by slicing the original source with those positions, CRLF included;
- a documented fallback for buffers that do not parse as a whole (§6, step 2b);
- acceptable 10K-line and 2 MB behavior on the JVM and under bb.

Do not proceed with two runtime-specific parsers, and do not weaken existing behavior merely to fit a
library.

## 6. Step 2 — shared navigation-context operation (done on edamame; replaced in 2b)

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

The implementation tests prove the policies that the final context responses cannot observe on their
own, and nothing more. Behavior lives in the corpus; a direct unit test is justified only for a
public helper with its own contract — coordinate conversion, and the fallback splitter and masker —
or for a property the corpus cannot see, such as masking leaving every kept node's position unchanged
(including after an astral character). No test reaches into private functions with `#'` or
`with-redefs` to count internal events.

**Done when:** the entire shared corpus passes on the JVM and under bb, including large-source and
coordinate cases.

### Step 2b — replace the reader with a rewrite-clj CST (done — §14.4)

Step 2's operation is rebuilt on `rewrite-clj`'s concrete syntax tree. Rationale: §14.2. Probe
evidence: [`probes/source-context-rewrite-clj/`](./probes/source-context-rewrite-clj/).

- **Dependency.** Replace `borkdude/edamame` with `rewrite-clj/rewrite-clj` (Maven group
  `rewrite-clj`). At implementation time pick the current stable release — the probe validated
  1.3.59, and the plan requires ≥ 1.3.59 because 1.1.49 was both slower and allocation-heavy — and
  prefer bb's bundled version when it is the same or newer, so bb and the JVM agree. Pin the version
  explicitly on the JVM; a host project can otherwise resolve something else.
- **API surface.** `rewrite-clj.parser/parse-string-all` plus `rewrite-clj.node` predicates only.
  bb exposes no `rewrite-clj.reader` and no streaming parse, so whole-file parse it is. No zippers:
  plain child walking keeps the JVM and bb code identical.
- **Parse with one fallback.** Parse the whole buffer; when that throws, split top-level spans
  tolerantly (strings, `;` comments, character literals with their alphanumeric run, delimiter depth,
  mismatched closers unwinding to their opener), mask every UTF-16 unit outside the `ns` span and the
  cursor's top-level span to a space while keeping `\n`, append missing closers if the cursor's span
  is open at EOF, and parse once more. A second failure is `:unreadable-source`.
- **Node helpers.** `significant-children`, `unwrap-meta`, `node-span`, `node-text` (always a slice of
  the original source, never `n/string`, which normalizes CRLF), string/symbol/conditional predicates,
  and branch selection for a conditional in type position.
- **Namespace split.** New bb-loaded `clara.explorer.server.source-parse` owns coordinate conversion,
  `line-starts`, cursor validation, the parse-with-fallback, and the node helpers; the rewritten
  `clara.explorer.server.source-context` owns production, side, and token selection plus
  `->navigation-context`. Step 5's position lookup uses `source-parse`, not `source-context`.
- **Delete.** The tag pre-scan and seeded readers, the restart loop and its diagnostics var, the
  second lexical scanner and its annotation machinery, the `#_`/`#?`/`#?@` reconciliation code,
  metadata-prefix stripping, and the tests that only policed them. Also the edamame comments in
  `bin/editor-client.bb` and `bin/source-context-bench.bb`, and the reader-only benchmark table.
- **Corpus.** The existing cases are the gate. Add only: cursor on a tagged-literal tag, cursor on a
  reader-conditional feature keyword, a splicing conditional in condition type position, a mismatched
  closer in an earlier top-level form, and the moved later-forms case.

Commit order, each green on `make test test-source-context-bb lint reflection-check format-check`:
add the dependency and `source-parse` with its own tests; rewrite `source-context` against it until
the corpus passes on both runtimes; delete the edamame code, dependency, and dead tests; clean up the
corpus harness and benchmarks; update the documents.

**Done when:** the corpus passes on the JVM and bb, the transport tests and both editor suites pass
unchanged, no edamame dependency or reference remains, and `make bench-source-context-bb` lands near
the probe's figures.

## 7. Step 3 — transport shells (done; see §14.9)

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

Step 2b is done (§14.4); this step runs against the rewritten operation and the shared corpus it
gates on.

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
parser, span helpers, and macro table as navigation-context.

On the rewrite-clj parser this reduces to `source-parse` plus a walk over top-level significant nodes
(descending through conditionals), matching the head symbol, the configured macro table, and the
`unwrap-meta`'d production name, then returning the opening `:list` node's start converted to a
code-point column. It uses the same parse fallback, so a production in a buffer with an unrelated
broken form is still found. No shared namespace beyond `clara.explorer.server.source-parse` is added
for it.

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
make test-editor-bb           # the same corpus and helper tests under babashka
make bb-smoke-test            # use the documented CLJ_CONFIG workaround if sandboxed
make bench-editor bench-editor-bb

cd ../editor/emacs
make test-tier1
make test
make check-elisp

cd ../editor/neovim
mise exec -- make check
```

Add real-editor/nREPL large-buffer smoke coverage manually if Tier 3 remains deferred. Record the
10K-line and 2 MB measurements and any platform-specific limits in this file.

## 12. Step 8 (done — §14.16) — send raw tokens end to end

Open item required before closing out this plan: investigate removing
`explorer/resources/clara/explorer/server/editor/resolve-form.clj` (and its editor symlinks) from
editor command flow. `clara.explorer.server.editor.client` already has live `ns-resolve` behavior,
and `clara.explorer.server.editor.ns-form` supplies the static fallback, so editor-side
pre-resolution may be redundant (verify the hybrid case where a plain project REPL without explorer
on the classpath is connected while `bb` serves persisted artifacts).

Prove parity over the existing Z/S/N/B matrices before changing anything. If successful, raw tokens
would allow compact high-level `navigate-at` and cursor-based `provenance-at` operations, remove an
nREPL round trip, and retire the symlinked resolve template and its duplicated auto-keyword scanner.

This was deliberately decoupled from the parser migration in steps 2–5 (which preserved resolution
order and transport call count), and now sits as Step 8 prior to final closeout.

## 13. Completion criteria

This unification is complete when:

- one pure Clojure editor inspection/location implementation serves bb and nREPL for both editors;
- that implementation parses a concrete syntax tree: no reader shim, tag seeding, operation restart
  loop, or second lexical scanner remains;
- the Lua and Emacs Lisp sexp walkers, `ns` scanners, and production-search regexes are deleted;
- shared production positioning works against current buffer text;
- one shared semantic corpus replaces the parallel grammar suites;
- 10K-line source requests work over bb stdin, CIDER, and Conjure without argv use or source logging;
- Step 8 (§12 raw tokens end to end / `resolve-form.clj` disposition) is resolved and closed out;
- all server/editor quality checks pass, and measured large-buffer results are recorded above.

---

## 14. Implementation log

### 14.1 Parser history (edamame spiked, implemented, then replaced)

Step 0 produced the shared corpus
(`explorer/test-resources/clara/explorer/source_context/corpus.edn`) plus deterministic large
fixtures and the initial large-buffer measurements. Step 1 spiked edamame 1.4.27 and step 2
implemented `->navigation-context` on it: streaming `parse-next`, a best-effort reader
tag pre-scan with a seeded-reader cap, bounded operation restarts behind a `*diagnostics*` var, a
second lexical scanner to position values that are not `IObj`s, and `#_`/`#?`/`#?@` reconciliation.
The corpus, the coordinate contract, and the containment decisions survive that implementation
(§14.3); the machinery does not.

Step 2b rebuilds the same operation on rewrite-clj's concrete syntax tree and deletes the machinery.
The rationale is summarized in §14.2, the probe evidence lives under
[`probes/source-context-rewrite-clj/`](./probes/source-context-rewrite-clj/), and what landed is
recorded in §14.4.

Sections 14.5–14.8 (formerly that implementation's policy tests and per-round measurements) were
removed with it rather than kept as a case ledger, and the separate review notes are deleted rather
than carried forward. The transport sections (§14.9–§14.10) are unaffected.

### 14.2 Why the reader was replaced

A reader answers “what value does this text denote?” and discards exactly what navigation needs:
trivia, dispatch forms, and source order. Each mismatch became a subsystem:

| Reader behavior | Machinery it forced |
| --- | --- |
| unknown `#tag` needs a registered reader | tag pre-scan, seeded-reader cap, operation restarts |
| keywords, strings, and numbers carry no location | a second lexical scanner and its annotation helper |
| `#_` removes a form; `#?`/`#?@` select or splice | elision, branch selection, and splice reconciliation |
| maps and sets iterate in hash order | key/element identity reconstruction of source order |
| a form's location starts at its `^` metadata | metadata-prefix stripping |
| `#=` semantics are version-specific | a documented dependence on edamame 1.4.27 |

The deleted editor implementations never had these problems: Emacs sexp movement and tree-sitter are
themselves structural, lexical tools, and rewrite-clj is the same kind of tool on the backend side. It
also removes the reason to stream: a whole-file parse of the 10K fixture takes 36–47 ms on bb and
~20 ms on the JVM, against 121–151 ms for the streaming reader, and allocates less.

### 14.3 Decisions that still bind (settled during steps 1–2)

1. **Public columns are Unicode code points; internal coordinates stay UTF-16.** One conversion at
   each boundary, not one per metadata position:

   ```text
   editor native cursor
           │ editor adapter
           ▼
   public code-point line/column
           │ shared source-context
           ▼
   parser UTF-16 line/column  ← range checks and exact `subs` use this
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
   Both work on the JVM and in babashka. No surrogate fast path initially. Both candidate parsers
   count Java `char`s — UTF-16 units — which is why the boundary conversion exists at all.

   Emacs uses character offsets, never visual columns:
   ```elisp
   (- (point) (line-beginning-position))
   (goto-char (+ (line-beginning-position) column-offset))
   ```
   Neovim uses `vim.fn.charidx(line_text, byte_column, true)` (`countcc = true`) and
   `vim.fn.byteidxcomp(line_text, character_column)`, adding one when crossing to or from the public
   1-based column (default `charidx` / `byteidx` collapse combining characters into their base
   character rather than counting code points).

   Contract wording: 1-based lines; columns count Unicode code points — not bytes, UTF-16 units,
   grapheme clusters, or display cells. A tab is one code point; `😀` is one code point; `e` plus a
   combining acute is two code points; a ZWJ family is several. `line-code-point-count + 1` is the
   valid end-of-line insertion column. The corpus helper uses `String.codePointCount`.
2. **Cursor on a production's opening paren counts as inside.** Emacs currently says outside
   (`backward-up-list` from `(`), tree-sitter includes it. Include it: the parsed form's range
   contains the cursor, which is the simplest and most useful rule.
3. **No symbol look-back over whitespace.** Emacs's `cider-symbol-at-point 'look-back` skips back over
   whitespace to the previous symbol; Lua only looks one character back. Use the Lua rule: a token
   must contain the cursor or end immediately before it; whitespace/comments/brackets yield no token.
   This makes “not on a fact type” predictable.
4. **Incomplete enclosing form**: parse the whole buffer; when that throws, mask everything outside
   the `ns` form and the cursor's top-level form, append missing closers at EOF, and parse once more
   (§6, step 2b). Synthetic closers are analysis-only: they never leak into `:token` or `:ns-form`,
   because every returned slice comes from the original source and is clamped to it. An unterminated
   string is `:unreadable-source`. `#=(…)` is not an error: it is read as a marker form and never
   evaluated.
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
9. **Reader syntax is not selectable.** The tag of a tagged literal, the `?`/`?@` marker, and a
   conditional's feature keywords are never the token or the production.
10. **Conditionals are transparent to descent.** A production or token inside `#?(:clj …)` is found
    without selecting features. Feature selection applies only in a condition's type position;
    a splicing conditional there, with the cursor elsewhere in the condition, yields no token.

All settled decisions above are ordinary corpus assertions. The corpus is frozen at what the old
editors handled plus these changes; new cases need a reproduced user-visible bug, not a parser
corner.

### 14.4 Step 2b — parser replacement (done)

Landed:

- **Dependency.** `borkdude/edamame` is gone; `rewrite-clj/rewrite-clj` 1.3.59 is pinned in
  `explorer/deps.edn` for the JVM. bb bundles the library, so `bin/bootstrap.bb` needs no change and
  the source-context path still loads nothing but `src` plus the bundled tree.
- **`clara.explorer.server.source-parse` (new).** Coordinate conversion, `->line-starts`,
  cursor validation, the parse-with-fallback, and the node helpers: `significant-children`
  (trivia, commas, comments, and `#_` removed), `unwrap-meta`, `->node-span`, `get-node-text`,
  `slice-source`, `find-node-at`, `find-ns-node`, `conditional-node?`,
  `splicing-conditional-node?`, `conditional-pairs`, `select-conditional-branch`, and
  `navigation-children` (reader syntax removed from descent).
- **Fallback.** A whole-buffer parse is the fast path. On failure: one tolerant top-level split
  (strings, comments, character literals with their alphanumeric run, delimiter depth, mismatched
  closers unwinding to their opener), mask everything outside the `ns` span and the cursor's span to
  spaces while keeping `\n`, append the missing closers when the cursor's span is open at EOF, and
  parse once more. An unterminated string in the cursor's form, or an `ns` form that is itself open
  at EOF, is `:unreadable-source`. Node spans are read from the parsed text (masked plus closers), so
  a recovered form ends beyond the original text and still contains a cursor at end of file; every
  returned slice is clamped to the original source.
- **`clara.explorer.server.source-context` (rewritten).** Same public operation, schemas, and
  response shape; only production, side, and token selection remain. The semantic layer is ported to
  node predicates, with map entries taken as consecutive source-ordered children. Reader conditionals
  are transparent to descent; in a condition's type position a branch is resolved by the cursor when
  it is inside the conditional and by `:clj`/`:default` otherwise; a splicing conditional there fails
  closed instead of falling through to a constraint symbol.
- **Deleted.** `max-seeded-tags`, `max-reader-restarts`, `*diagnostics*`, the tag pre-scan, the
  scanner and `Located` annotation machinery, `#_`/`#?`/`#?@` reconciliation, metadata-prefix
  stripping, the streaming reader loop, the edamame comments in `bin/editor-client.bb` and
  `bin/source-context-bench.bb`, and the reader-only benchmark table.
- **Tests.** `clara.explorer.server.source-parse-test` (new) covers the coordinate round trip, the
  splitter, masking preserving positions including after an astral character, and which parse path
  ran. `source_context_test.clj` keeps only the corpus, the large fixtures, and schema acceptance; the
  reader-policy, elision, and correspondence tests went with the machinery they policed.
  `corpus_test.clj` now validates structure and pins the marker helper; the group/count and
  validator meta-tests are gone. The bench has one operation table and no restart/seeded columns.
- **Corpus.** 169 cases. Added: cursor on a tagged-literal tag, cursor on a reader-conditional
  feature keyword, a splicing conditional in type position with the cursor in a constraint, a
  mismatched closer before the target, and the moved later-forms case. Notes that named reader
  mechanics (tag seeding, restarts, streaming, `#=` reading) now describe the tree instead. One
  expectation changed: `rhs/nested-conditional-elided` now yields the string under the cursor, where
  the reader-era annotation failed closed for the whole collection.

Measurements after the review-4 follow-up (one representative run; medians move by roughly
±15 % with load):

| Fixture | Source bytes | JVM op median | bb op median | Result |
| --- | ---: | ---: | ---: | --- |
| realistic-10k | 534 184 | 22.4 ms | 55.1 ms (min 31.6) | expected |
| multibyte-10k | 534 264 | 22.4 ms | 51.9 ms (min 49.6) | expected |
| argv-stress | 2 000 598 | 18.8 ms | 28.0 ms (min 27.9) | expected |

bb's minima are at or below the probe's parse-plus-lookup figures, down from 85/92/174 ms before the
optional work moved into native string operations; its medians are load-sensitive on this machine.
JVM time is unchanged.

Interop in these namespaces follows one rule: a plain `(.method x …)` call when `x` is already hinted
or inferable in its lexical scope, and `Class/.method` only when it is not (for example
`String/.getBytes` on an unhinted `source` in `client.clj`). The qualified form adds nothing on the
JVM once the receiver is known, and under babashka it is about 5–6× slower than a plain call in
character loops (243 ms vs. 43 ms over 534K characters). A blanket conversion had tripled
`split-top-level-spans` (107 → 364 ms at 10K lines) and slowed the bb fallback to ~470 ms; with the
rule applied, the bb fallback is ~174 ms at 10K lines. The same pass removed reflection and
loop-boxing warnings in `source-parse` (boxed `indexOf` offsets, `char` comparisons against stack
entries, and `recur` arguments that were not `long`). `make reflection-check` does not catch those,
because it only loads namespaces reachable from `clara.explorer.server.api`.

Verification: `make test` (630 tests, 4 482 assertions), `make test-source-context-bb` (12 tests,
385 assertions), `make lint`, `make reflection-check`, `make format-check`, `make bb-smoke-test`,
`make bench-source-context`, and `make bench-source-context-bb` all pass. The explorer transport
tests are unchanged. Emacs Tier 1 and Tier 2 (including a real 10K-line bb request) and
`make check-elisp` pass, and Neovim `make check` passes with 0 failures.

Known limits, unchanged or inherited:

- the fallback keeps only the `ns` form and the cursor's form, so a broken buffer resolves the
  cursor's production but not arbitrary other forms;
- an incomplete first form stays `:unreadable-source` (§14.3 item 5), and aliases created outside
  the `ns` form are still not modeled;
- splitter cost in the fallback and `find-innermost` descent are unoptimised; both wait for step 4's
  real editor use to show whether fallback latency matters.

#### 14.4.1 Post-implementation feedback (done)

Review of the landed parser replacement confirmed the commit and raised four things: two fallback
defects (a reader prefix split from its form, which made a discarded production resolve; and a
conditional `ns` form lost on the masked path), a bb performance problem (character loops rather than
parsing dominated the time), and missing fallback coverage. All are addressed:

- **A discarded prefix split from its form.** Whitespace closed a span even when that span held only
  a reader prefix, so `#_ (defrule …)` became `#_` plus a live production span and the fallback
  resolved the discarded rule. `prefix-only-form?` now keeps prefixes (`#_`, `#'`, `#=`, `#?`/`#?@`,
  `#tag`, `^…` metadata, `'`, `` ` ``, `~`, `~@`, `@`) attached to the form they apply to. The same
  fix removes the “cursor on top-level metadata is unreadable” symptom.
- **A conditional `ns` form was lost in the fallback.** The namespace span is now the first complete
  span that *parses* to an `ns` form, so `#?(:clj (ns …))` and a metadata-wrapped `ns` form survive
  masking. The lexical head check remains only for the “unclosed `ns` is unreadable” rule, and the
  conditional-`ns` limit is gone.
- **bb time was character-loop bound, not parse bound.** `->line-starts` uses native substring
  search and masking replaces runs with native regex replacement that preserves UTF-16 length (a
  per-code-point replacement would shorten astral characters and shift every following node). The
  splitter speed-up and `find-innermost` pruning are deferred as the review recommended.
- **Fallback equivalence is now a test.** `corpus-passes-through-the-fallback-too` runs every
  success case with `"\n(def zz-broken ("` appended and asserts the same answer, so whole-file and
  masked paths cannot diverge silently.
- **Corpus additions.** A discarded production before a broken form (no production), a cursor on
  top-level metadata before a broken form (token, not unreadable), and a conditional `ns` form before
  a broken form (qualified production).
- **Cleanup.** `string-node?` no longer relies on a list inside `case`; parse failures catch
  `Exception` rather than every `Throwable`; docstrings stop enumerating parse-map keys and the
  request shape points to `schema/NavigationContextInput`; the production's docstring, props, and
  body are computed once in `production-node`; the splitter test helper asserts its marker.

One thing from that feedback is not split out: the `clj-kondo/clj-kondo` version bump (2026.10.26 →
2026.12.01) that rode along with the parser change. It is unrelated to this work, so it can be
separated into its own commit later if that is preferred.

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
settled at 108–139 ms, so it is treated as load/GC noise rather than transport cost. These numbers
include the edamame-era operation; step 2b re-measures them on the rewrite-clj parser and the
transport latency should only improve, since that parse is faster on both runtimes.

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
`line-beginning-position`, Neovim `charidx(..., true)`/`byteidxcomp`, and tab + astral + combining
round-trip tests. Those adapters were not part of the step-3 transport primitives.

### 14.11 Step 4 — editor migration and parser deletion (done)

Landed:

- **Emacs (`editor/emacs/clara-explorer.el`).**
  - Added `clara-explorer--cursor-position` (1-based line and code-point column over the widened
    buffer), `clara-explorer--buffer-source` (whole widened buffer text without properties, unsaved
    edits included), and `clara-explorer--source-context-error-message`.
  - Replaced `clara-explorer--context` with a thin wrapper around `clara-explorer--source-context`.
    `clara-explorer--prepare-query` resolves transport once, forwards it to `--context`, reads
    `:caller-ns` and `:ns-form` from the shared response even when connected, surfaces
    `:invalid-cursor` / `:unreadable-source` / `:source-context-failed`, and keeps the existing
    `"not on a fact type"` and `"queries have no RHS"` guards (the latter now matching `:query`).
  - Deleted the entire Elisp structural parser (`clara-explorer--skip-ws`,
    `--enclosing-production`, `--top-level-=>`, `--side-at-point`, `--lhs-type-at-point`,
    `--props-type-at-point`, `--docstring-*`, `--vector-fact-at-point`, `--string-at-point`,
    `--token-at-point`, `--type-bounds-*`, `--accumulator-type-bounds`, `--wrapper-inner-type-bounds`,
    and `--ns-form-text`). Jump fallback regexes and `cider-get-ns-name` remain until step 5/6.
- **Neovim (`editor/neovim/lua/clara-explorer/`).**
  - Added `conjure.production_macros`, `conjure.byte_col_to_column` (`vim.fn.charidx(s, col, true)`),
    `conjure.column_to_byte_col` (`vim.fn.byteidxcomp(s, col - 1)`), `conjure.buffer_snapshot`,
    `conjure.source_context_error_message`, and `conjure.navigation_context` (synchronous whole-buffer
    snapshot, single `with_transport` probe, safe debug logging that never logs source or `:ns-form`).
  - Note on Neovim cursor conversion: default `vim.fn.charidx(s, col)` omits combining marks
    (`countcc = false`), which disagrees with the code-point contract on combining sequences such as
    `e\u0301`; passing `countcc = true` and pairing with `vim.fn.byteidxcomp` makes the round trip
    exact for ASCII, tabs, CJK, astral emoji, combining marks, and ZWJ sequences.
  - Migrated `init.navigate` and `provenance.open` onto `conjure.navigation_context` (removing the
    second transport probe; `provenance.open_root` now accepts and pins the already-resolved
    `opts.transport`). Kept Neovim's existing command guards (`not on a fact type`,
    `queries have no RHS`, `not inside a rule/query`).
  - Deleted `token.lua`, `structural.lua`, `token_spec.lua`, `structural_spec.lua`,
    `conjure.current_ns`, and `jump.ns_form_from_text` / `jump.ns_form_of_buffer`. Neovim no longer
    depends on a Clojure tree-sitter parser. `jump.ns_name_from_text` / `jump.ns_name_of_file` and
    jump fallback regexes stay for `jump.locate`/`jump.show` until steps 5–6.
- **Editor tests.** Deleted the parallel Elisp and Lua structural grammar tests now covered by the
  shared corpus and retained/added adapter tests in both editors covering multibyte/tab/combining/EOL
  cursor conversion, unsaved/narrowed whole-buffer snapshots, transport wiring and redaction, error
  display and command guards, and navigate + cursor-provenance smoke cases on both bb (including real
  `bb --source-context` round trips) and nREPL.

Verification:

- Emacs: `make test-tier1` (99 tests, 91 passed, 8 Tier-2 skipped), `make test` / Eldev Tier 2
  (99 tests, 99 passed, 0 skipped), `make check-elisp` passed.
- Neovim: `mise exec -- make check` (`stylua --check`, `selene` 0 errors/0 warnings, plenary suite:
  224 tests across 5 spec files, 0 failures, 0 errors).
- Explorer: `make test` (630 tests, 4 490 assertions), `make test-source-context-bb` (12 tests, 393
  assertions), `make lint`, `make reflection-check`, and `make format-check` all pass.

Step 5 is next.

### 14.12 Step 5 — shared production-position lookup (done)

Landed:

- **Shared Clojure operation (`explorer/src/clara/explorer/server/`).**
  - Extended `source_parse.clj` with nil-safe `unwrap-meta`, `->node-public-position` (converts a CST
    node's `(meta node)` UTF-16 `:row`/`:col` against the original source and `line-starts` into
    1-based `{:line :column}` code-point coordinates), and `find-in-source` (whole-buffer parse fast
    path; on failure splits top-level spans, filters to spans containing the target production name,
    masks each candidate in place + appends missing `:open` closers, and short-circuits on the first
    match).
  - Added `find-production-position` to `source_context.clj` (no new namespace added): walks
    significant CST nodes skipping `#_` discards, `(comment …)`/`(clojure.core/comment …)`, `:quote`,
    and `:syntax-quote`; orders `:clj`/`:default` branches ahead of other reader-conditional branches;
    descends into wrapping forms (`let`/`do`/splicing conditionals); matches configured
    `:production-macros` and `unwrap-meta`'d symbol names; returns `{:line L :column C}` at the
    opening `(` or `{:error :not-found | :unreadable-source}`.
  - Added Malli schemas (`ProductionPositionInput`, `ProductionPosition`, `ProductionPositionError`,
    `ProductionPositionResponse`) in `schema.clj`.
- **Transport shells.**
  - JVM (`explorer/src/clara/explorer/server/client.clj`): added system-free `production-position`
    mirroring `navigation-context` with redacted logging and `{:error :production-position-failed}` on
    unexpected failures.
  - Babashka (`explorer/bin/editor-client.bb`): factored stdin source-op dispatch into
    `run-stdin-source-op` and added `--production-position` before `bootstrap.bb` (reads one EDN map
    from stdin, refuses positional argv, never echoes source).
- **Shared corpus & Clojure tests.**
  - Added 32 `:position-cases` to `explorer/test-resources/clara/explorer/source_context/corpus.edn`
    (aliased/unaliased/custom macros, metadata, nested forms, reader conditionals, comments/discards/
    quotes/strings, multibyte/astral/combining prefixes, CRLF, broken unrelated forms, and
    `:not-found`), verified on both JVM and bb (including forcing every case through the fallback
    path and 10K-line fixtures).
  - Added unit/shell tests in `source_context_test.clj`, `client_test.clj`, and
    `editor_client_source_context_test.clj`.
- **Emacs (`editor/emacs/clara-explorer.el`, `editor/emacs/test/clara-explorer-test.el`).**
  - Added `clara-explorer--production-position-request`, `--production-position-code` (chunked),
    `--bb-production-position` (stdin), `--production-position`, `--goto-position` (exact code-point
    column, widens only when target is outside narrowing), `--find-buffer-position`, and
    `--report-position-error`.
  - Updated `clara-explorer--jump-to-production` and `--show-production` to resolve the target
    position against the authoritative displayed/unsaved buffer text *before* calling `before-show`
    or switching windows, keeping native CIDER var jumps first and guaranteeing zero UI side effects
    on `:not-found` or errors.
  - Deleted `--fallback-head-regexp`, `--symbol-chars`, `--symbol-boundary-rx`, `--fallback-regexp`,
    `--whole-symbol-regexp`, `--search-production-form`, and `--goto-reported-line`.
- **Neovim (`editor/neovim/lua/clara-explorer/`).**
  - Factored `bb_run_stdin` and `source_str_expr` in `conjure.lua`, and added
    `production_position_request`, `production_position_code`, `bb_production_position`,
    `production_position_error_message`, and `production_position` (redacted, stdin/chunked).
  - Rewrote `jump.show` to read authoritative buffer/file text (unsaved buffer edits win over disk)
    and call `conjure.production_position` *before* pushing the jump list or changing windows, then
    land on `{ target_line, conjure.column_to_byte_col(line_text, pos.column) }`. Native Conjure
    `def-str` stays first for var-backed targets; `init.lua` and `provenance.lua` forward transport
    and origin buffer.
  - Deleted `SYMBOL_CHARS`, `NON_SYMBOL`, `head_alternation`, `jump.fallback_regex`,
    `jump.symbol_token_regex`, `current_line_holds_name`, `first_nonblank_col`, and the
    `vim.fn.search` fallback.

Verification:

- Explorer: `make test` (637 tests, 4 569 assertions), `make test-source-context-bb` (16 tests, 457
  assertions), `make bb-smoke-test` (20 namespaces), `make lint` (0 errors, 0 warnings),
  `make reflection-check`, and `make format-check` all pass.
- Emacs: `make test-tier1` (102 tests, 93 passed, 9 Tier-2 skipped), `make test` / Eldev Tier 2
  (102 tests, 102 passed, 0 skipped), `make check-elisp` passed (0 byte-compile diagnostics).
- Neovim: `mise exec -- make check` (`stylua --check`, `selene` 0 errors/0 warnings, plenary suite:
  218 tests across 5 spec files, 0 failures, 0 errors).

Step 6 (optional source-root unification) or Step 7 (documentation and full verification) is next.

### 14.14 Step 7 — documentation and full verification (done)

Documentation updated to reflect the unified rewrite-clj CST architecture and deleted editor-local
parsers/searchers/walkers:

- `docs/explorer-editor-navigation.md`: documented the shared `source-parse` / `source-context` /
  `source-locate` operations on both JVM (`client/*`) and babashka (`--source-context`,
  `--production-position`, `--locate-production` over stdin), stdin/chunked transport and redaction,
  exact code-point positioning on both transports, and the thinned editor boundary.
- `docs/explorer-editor-navigation-emacs.md`: updated `RET` locate/position steps (shared
  `locate-production` + `production-position` against live buffer text) and `clara-explorer-production-macros`
  (removed the deleted whole-symbol regex fallback).
- `docs/explorer-editor-navigation-neovim.md`: removed `nvim-treesitter` / `clojure` parser from
  requirements and install snippet, removed deleted `structural.lua`, `token.lua`,
  `structural_spec.lua`, and `token_spec.lua` from the architecture/testing sections, and documented
  the shared `production-position` / `locate-production` flow and current 5-spec suite.
- `editor/AGENTS.md`: updated the shared operation list and clarified that `--source-context`,
  `--production-position`, and `--locate-production` exit before `bootstrap.bb` (requiring no
  `add-deps` or `$HOME` writes).

Final verification across all projects:

- **Explorer (JVM & babashka):**
  - `make test`: **643 tests, 4 601 assertions, 0 failures, 0 errors**
  - `make test-source-context-bb`: **20 tests, 477 assertions, 0 failures, 0 errors**
  - `make bb-smoke-test`: **21/21 bb-loaded namespaces ok**
  - `make lint`: **0 errors, 0 warnings**
  - `make reflection-check`: **passed (no warnings in project code)**
  - `make format-check`: **all source files formatted correctly**
- **Large-buffer benchmarks (`make bench-source-context` & `make bench-source-context-bb`):**

  | Fixture | Size (bytes) | JVM median (min–max) | bb median (min–max) | OK |
  | --- | ---: | ---: | ---: | --- |
  | `realistic-10k` | 534 184 | 23.44 ms (22.15–27.93) | 38.51 ms (26.49–58.43) | yes |
  | `multibyte-10k` | 534 264 | 21.87 ms (21.17–28.31) | 33.47 ms (26.73–53.15) | yes |
  | `argv-stress` | 2 000 598 | 19.28 ms (19.23–19.60) | 27.00 ms (26.52–42.26) | yes |

- **Emacs (`editor/emacs/`):**
  - `make test-tier1`: **101 tests, 91 passed, 0 unexpected, 10 Tier-2 skipped**
  - `make test` (Tier 2 Eldev): **101 tests, 101 passed, 0 skipped, 0 unexpected**
  - `make check-elisp`: **passed (0 byte-compile diagnostics)**
- **Neovim (`editor/neovim/`):**
  - `mise exec -- make check`: `stylua --check` passed, `selene` **0 errors / 0 warnings**, plenary
    suite **221 tests passing** (21 `edn_spec`, 46 `transport_spec`, 35 `provenance_spec`, 81
    `bb_transport_spec`, 38 `jump_spec`), 0 failed, 0 errors.

All completion criteria in §13 are satisfied except Step 8 (§12 raw tokens end to end), which was
promoted to an open required step prior to closeout during the review cleanup (§14.15).

### 14.13 Step 6 — shared source-root unification (done)

Landed:

- **Shared Clojure source-root locator (`explorer/src/clara/explorer/server/`).**
  - Added `get-ns-node-name` and `find-ns-name` to `source_parse.clj` (parses only the top-level
    `ns` span via `split-top-level-spans`, so large files avoid a full parse and an unrelated broken
    form later in the file does not block namespace validation); reused `get-ns-node-name` in
    `source_context.clj`.
  - Added bb-loaded `clara.explorer.server.source-locate` (`source_locate.clj`):
    - `ns->relative-path` (`.` → `/`, `-` → `_`), `default-skip-directories`
      (`["node_modules" "target" "out"]`), and `find-candidates` (walks explicit `:roots` in order,
      shallowest-first then lexicographical path within each root; skips dot-directories, configured
      `:skip-directories`, symlinked subdirectories, and unreadable directories; enters symlinked
      roots).
    - `locate-production` validates each candidate's `ns` form via `source-parse/find-ns-name` and
      stops at the first match, returning `{:file path :line L :column C}` when `:production` is
      found via `source-context/find-production-position`, `{:file path :position-error :not-found |
      :unreadable-source}` when the namespace file exists under `:roots` but the production form is
      missing/unreadable, `{:file path}` when `:production` is omitted, or `{:error :not-found}`
      when no file under `:roots` declares the namespace.
  - Added `LocateProductionInput`, `LocatedProduction`, `LocateProductionError`, and
    `LocateProductionResponse` schemas in `schema.clj`.
- **Transport shells & Clojure tests.**
  - JVM (`client.clj`): added system-free `locate-production` with safe logging and
    `{:error :locate-production-failed}` on unexpected throw.
  - Babashka (`bin/editor-client.bb`): added `--locate-production` before `bootstrap.bb` (reads one
    EDN map on stdin via `run-stdin-source-op`, refuses positional argv).
  - Added `source_locate_test.clj` (runs on both JVM via `make test` and bb via
    `bin/source-context-test.bb`), plus JVM shell tests in `client_test.clj` and bb subprocess tests
    in `editor_client_source_context_test.clj`.
- **Emacs migration (`editor/emacs/clara-explorer.el`, `editor/emacs/test/clara-explorer-test.el`).**
  - Added `clara-explorer--locate-production-request`, `--locate-production-code`,
    `--bb-locate-production`, `--locate-production-in-roots`, and `--source-root-location`.
  - Replaced Emacs's filesystem walker so rejected candidates are never opened as buffers and
    unvisited files under source roots land directly at `{:line :column}` in a single round trip
    (while open modified buffers still take the Step 5 live-text `production-position` path, and
    `:position-error` reports with zero UI side effects and without opening a buffer).
  - Deleted `--ns->relative-path`, `--source-root-descend-p`, `--source-root-files`,
    `--source-root-candidates`, and `--source-root-buffer`. Kept project-root discovery, configured
    roots, open-buffer enumeration, and UI behavior.
- **Neovim migration (`editor/neovim/lua/clara-explorer/{conjure,jump,provenance}.lua`).**
  - Added `conjure.locate_production_request`, `conjure.locate_production_code`,
    `conjure.bb_locate_production`, and `conjure.locate_production`.
  - Updated `jump.locate` to call `conjure.locate_production` for the source-roots tier (passing
    `transport` from `provenance.visit` as well), and updated `jump.show` to use pre-resolved
    `{line, column}` / `position_error` directly for unvisited files while keeping Step 5 live
    buffer `production_position` authoritative whenever a buffer is already loaded.
  - Deleted `read_head`, `jump.ns_name_of_file`, `jump.ns_relative_path`,
    `DEFAULT_SKIP_DIRECTORIES`, `ends_with`, `path_depth`, `root_candidates`,
    `jump.source_root_candidates`, and `source_root_file`. Kept project-root discovery, configured
    roots, open-buffer enumeration (`jump.ns_name_from_text`), jar opening, and UI behavior.

Verification:

- Explorer: `make test` (643 tests, 4 601 assertions), `make test-source-context-bb` (20 tests, 477
  assertions), `make bb-smoke-test` (21/21 bb-loaded namespaces), `make lint` (0 errors, 0 warnings),
  `make reflection-check`, and `make format-check` all pass.
- Emacs: `make test-tier1` (101 tests, 91 passed, 10 Tier-2 skipped), `make test` / Eldev Tier 2
  (101 tests, 101 passed, 0 skipped), `make check-elisp` passed (0 byte-compile diagnostics).
- Neovim: `mise exec -- make check` (`stylua --check`, `selene` 0 errors/0 warnings, plenary suite:
  221 tests across 5 spec files, 0 failures, 0 errors).

Step 7 (documentation and full verification) is next.

### 14.14 Step 7 — documentation and full verification (done)

Documentation updated to reflect the unified rewrite-clj CST architecture and deleted editor-local
parsers/searchers/walkers:

- `docs/explorer-editor-navigation.md`: documented the shared `source-parse` / `source-context` /
  `source-locate` operations on both JVM (`client/*`) and babashka (`--source-context`,
  `--production-position`, `--locate-production` over stdin), stdin/chunked transport and redaction,
  exact code-point positioning on both transports, and the thinned editor boundary.
- `docs/explorer-editor-navigation-emacs.md`: updated `RET` locate/position steps (shared
  `locate-production` + `production-position` against live buffer text) and `clara-explorer-production-macros`
  (removed the deleted whole-symbol regex fallback).
- `docs/explorer-editor-navigation-neovim.md`: removed `nvim-treesitter` / `clojure` parser from
  requirements and install snippet, removed deleted `structural.lua`, `token.lua`,
  `structural_spec.lua`, and `token_spec.lua` from the architecture/testing sections, and documented
  the shared `production-position` / `locate-production` flow and current 5-spec suite.
- `editor/AGENTS.md`: updated the shared operation list and clarified that `--source-context`,
  `--production-position`, and `--locate-production` exit before `bootstrap.bb` (requiring no
  `add-deps` or `$HOME` writes).

Final verification across all projects:

- **Explorer (JVM & babashka):**
  - `make test`: **643 tests, 4 601 assertions, 0 failures, 0 errors**
  - `make test-source-context-bb`: **20 tests, 477 assertions, 0 failures, 0 errors**
  - `make bb-smoke-test`: **21/21 bb-loaded namespaces ok**
  - `make lint`: **0 errors, 0 warnings**
  - `make reflection-check`: **passed (no warnings in project code)**
  - `make format-check`: **all source files formatted correctly**
- **Large-buffer benchmarks (`make bench-source-context` & `make bench-source-context-bb`):**

  | Fixture | Size (bytes) | JVM median (min–max) | bb median (min–max) | OK |
  | --- | ---: | ---: | ---: | --- |
  | `realistic-10k` | 534 184 | 23.44 ms (22.15–27.93) | 38.51 ms (26.49–58.43) | yes |
  | `multibyte-10k` | 534 264 | 21.87 ms (21.17–28.31) | 33.47 ms (26.73–53.15) | yes |
  | `argv-stress` | 2 000 598 | 19.28 ms (19.23–19.60) | 27.00 ms (26.52–42.26) | yes |

- **Emacs (`editor/emacs/`):**
  - `make test-tier1`: **101 tests, 91 passed, 0 unexpected, 10 Tier-2 skipped**
  - `make test` (Tier 2 Eldev): **101 tests, 101 passed, 0 skipped, 0 unexpected**
  - `make check-elisp`: **passed (0 byte-compile diagnostics)**
- **Neovim (`editor/neovim/`):**
  - `mise exec -- make check`: `stylua --check` passed, `selene` **0 errors / 0 warnings**, plenary
    suite **221 tests passing** (21 `edn_spec`, 46 `transport_spec`, 35 `provenance_spec`, 81
    `bb_transport_spec`, 38 `jump_spec`), 0 failed, 0 errors.

All completion criteria in §13 are satisfied except Step 8 (§12 raw tokens end to end), which was
promoted to an open required step prior to closeout during the review cleanup (§14.15).

### 14.15 Step 7b — review cleanup (`server.editor.*`, `test/bin/`, `--navigation-context`) (done)

Addressed review feedback to separate editor-only code, test/bench scripts, and naming:

- **Separated editor namespaces under `clara.explorer.server.editor.*`:**
  - Moved the 8 editor-only namespaces from `clara.explorer.server.*` into
    `clara.explorer.server.editor.{client,navigate,ns-form,schema,tokens,parse,inspect,locate}`
    (renaming `source-parse` → `parse`, `source-context` → `inspect`, `source-locate` → `locate`),
    leaving only the 4 HTTP API / shared runtime namespaces (`api`, `serve`, `cache`, `main`) directly
    under `clara.explorer.server.*`.
  - Moved `explorer/resources/clara/explorer/server/editor-resolve-form.clj` →
    `explorer/resources/clara/explorer/server/editor/resolve-form.clj` and updated both editor
    symlinks (`editor/emacs/editor-resolve-form.clj` and
    `editor/neovim/lua/clara-explorer/editor-resolve-form.clj`).
  - Mirrored all editor test namespaces, corpus, and benchmark helpers under
    `explorer/test/clara/explorer/server/editor/` and
    `explorer/test-resources/clara/explorer/server/editor/corpus.edn`; renamed
    `explorer/dev/clara/explorer/dev/source_context_bench.clj` → `editor_bench.clj`.
- **Moved test and benchmark scripts out of `explorer/bin/` into `explorer/test/bin/`:**
  - Relocated `source-context-test.bb` → `test/bin/editor-bb-test.bb`,
    `source-context-bench.bb` → `test/bin/editor-bench.bb`, and
    `bb-shared-smoke-test.bb` → `test/bin/bb-shared-smoke-test.bb`.
  - Updated `explorer/Makefile` targets: `test-editor-bb`, `bb-smoke-test`, `bench-editor`,
    `bench-editor-bb`.
- **Aligned wire flags, error codes, and editor transports:**
  - Renamed `bin/editor-client.bb` flag `--source-context` → `--navigation-context` and error code
    `:source-context-failed` → `:navigation-context-failed` to match `editor.client/navigation-context`,
    `--production-position`, and `--locate-production`.
  - Updated `editor/emacs/clara-explorer.el`, `editor/spacemacs/clara-explorer/funcs.el`,
    `editor/neovim/lua/clara-explorer/{init,conjure,provenance}.lua`, and both editor test suites.
- **Promoted §12 to Step 8 (open):** Sending raw tokens end to end and evaluating retirement of
  `resolve-form.clj` is now tracked in the top status table and §13 completion criteria as an open
  prerequisite before closing out.

Verification:

- **Explorer:** `make test` (642 tests, 4 603 assertions, 0 failures), `make test-editor-bb`
  (20 tests, 468 assertions, 0 failures), `make bb-smoke-test` (21/21 bb-loaded namespaces ok),
  `make lint` (0 errors, 0 warnings), `make reflection-check` (passed, 157 namespaces),
  `make format-check` (passed), `make bench-editor` and `make bench-editor-bb` (all 3 large fixtures
  ok).
- **Emacs:** `make test-tier1` (101 tests, 91 passed, 10 Tier-2 skipped, 0 unexpected), `make test`
  (Tier 2 Eldev: 101/101 passed, 0 skipped), `make check-elisp` (0 diagnostics).
- **Neovim:** `mise exec -- make check` (`stylua --check` passed, `selene` 0 errors / 0 warnings,
  plenary suite passed across all 6 spec files, 0 failed / 0 errors).

### 14.16 Step 8 — raw tokens end to end & retiring `resolve-form.clj` (done)

Removed editor-side pre-resolution and the symlinked `resolve-form.clj` template so both editors
always send raw tokens with `:caller-ns` and `:ns-form` directly:

- **Deleted:**
  - `explorer/resources/clara/explorer/server/editor/resolve-form.clj`,
    `editor/emacs/editor-resolve-form.clj`, and
    `editor/neovim/lua/clara-explorer/editor-resolve-form.clj`.
  - `clara.explorer.server.editor.tokens/editor-token-resolve-form` and the separate
    `clara.explorer.server.editor.token-scan-fixtures` parity fixture (its corpus now lives directly
    in `clara.explorer.server.editor.tokens-test`).
  - `clara-explorer--resolve-template-file`, `--load-resolve-template`, `--resolve-form-template`,
    `--resolve-form`, and `--resolve-token` in `editor/emacs/clara-explorer.el`.
  - `resolve_template`, `conjure.resolve_code`, and `conjure.resolve_token` in
    `editor/neovim/lua/clara-explorer/conjure.lua`, plus the pre-resolve calls in `init.lua` and
    `provenance.lua`.
- **Backend alignment & caching:**
  - `clara.explorer.server.editor.client/resolve-token-type` now prints non-keyword/string/symbol
    forms (tuples/maps) via `pr-str`, matching `ns-form` and `serialize/resolve-type`, and
    `client-test` pins raw-token resolution + navigate parity directly without `resolve-form.clj`.
  - `clara.explorer.server.editor.ns-form/->static-runtime` now holds the parsed `ns-form` in a
    `delay` and memoizes per-token state on the runtime instance, so callers querying both
    `:resolve-token` / `:resolve-token-candidates` and `:token->fq-sym` for the same token avoid
    re-parsing `ns-form`, re-scanning callsites, and re-creating sentinel namespaces.
- **Docs updated:** `AGENTS.md`, `editor/AGENTS.md`, `docs/explorer-editor-navigation.md`, and this
  progress doc.
- **Verification:**
  - **Explorer:** `make test` (640 tests, 4 557 assertions, 0 failures), `make lint` (0 errors,
    0 warnings), `make reflection-check` (passed, 156 namespaces), `make format-check` (passed),
    `make test-editor-bb` (20 tests, 468 assertions, 0 failures), `make bb-smoke-test` (21/21
    bb-loaded namespaces ok).
  - **Emacs:** `make test-tier1` (95 tests, 85 passed, 10 Tier-2 skipped, 0 unexpected), `make test`
    (Tier 2 Eldev: 95/95 passed, 0 skipped), `make check-elisp` (0 diagnostics).
  - **Neovim:** `mise exec -- make check` (`stylua --check` passed, `selene` 0 errors / 0 warnings,
    plenary suite passed across all 6 spec files, 0 failed / 0 errors).
