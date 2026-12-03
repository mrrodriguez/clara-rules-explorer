# Plan & Progress: Unify editor source navigation in shared Clojure

Status: **proposed; implementation not started**. This is a follow-up to
[`repl-free-navigation-plan.md`](./repl-free-navigation-plan.md) and
[`repl-free-navigation-progress.md](./repl-free-navigation-progress.md). The REPL-free token-resolution work is
complete; this plan moves the remaining duplicated source-structure and target-position logic out of
Emacs Lisp and Lua.

## Status

| Step | State |
| --- | --- |
| 0 — characterize current behavior and large-buffer costs | **pending** |
| 1 — choose and prove the shared source reader | **pending** |
| 2 — shared navigation-context operation | **pending** |
| 3 — bb and JVM transport shells | **pending** |
| 4 — migrate both editors and delete their structural parsers | **pending** |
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
| nREPL | **Expected to be viable, but must be integration-tested in both CIDER and Conjure.** The request is an eval form containing one correctly escaped source string. nREPL has no small application-level source limit relevant here, but encoding time, process-filter behavior, HUD/logging behavior, and total parse latency need measurement. |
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

A failure uses a small structured result with a stable code such as `:not-on-fact-type`,
`:unreadable-source`, or `:invalid-cursor`. User-facing wording remains an editor concern initially.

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

**Done when:** the entire shared corpus passes on the JVM and under bb, including large-source and
coordinate cases.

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
character column, failed searches have no UI side effects, and the old regex searchers are gone.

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
make bb-smoke-test   # use the documented CLJ_CONFIG workaround if sandboxed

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
