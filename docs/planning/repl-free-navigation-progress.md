# Progress: REPL-free navigation (static token resolution)

Tracks [`repl-free-navigation-plan.md`](./repl-free-navigation-plan.md) step by step. The plan is
authoritative for design; this doc records the decisions taken, what landed, the deviations, and
the verification. Branch: `repl-free-nav`.

## Status

| Plan step | State |
| --- | --- |
| 0 — phase 0 tuple-token fixes | **done before this branch** (merged with `fact-type-provenance`, #42) |
| 1 — settle §6 open decisions | **done** — recorded below |
| 2 — static resolver `server/ns_form.clj` | **done** — S-matrix green |
| 3 — contract `:ns-form` + runtime wiring | **done** — N-matrix green |
| 4 — Emacs offline mode | **done** — E-matrix green (Tier 1 + Tier 2 + `check-elisp`) |
| 5 — Neovim offline mode | **done** — V-matrix green (`make check`) |
| 6 — bb/JVM parity | **done** — B-matrix green |
| 7 — tuple tokens in static resolution | **done with step 2** — the keyword path reads the whole token, so T1–T4 are covered; T5/T6 green with B1 and E2/V1 |
| 8 — docs | **done** — shared doc, both editor docs, `editor/AGENTS.md`, this progress doc |
| 9 — verification | **green** (§4), manual offline smoke per editor left to the reviewer |

## 1. Decisions (§6 of the plan)

1. **Field name** — `:ns-form`. It is literally the form's text, and it sits beside `:caller-ns`
   without pretending to be a namespace.
2. **Several candidates at a single-type root** — the first candidate by precedence order (alias,
   explicit `:refer`, current ns, then each `:refer :all` in form order). It is deterministic, it
   matches the serializer's "resolve in the production's namespace" posture, and it keeps a
   provenance root a single type. Ambiguity is still visible on an RHS, where every candidate is
   unioned.
3. **Offline with a forced `nrepl` transport** — refuse, with a message naming the fix. Silently
   switching transports would hide a misconfiguration.
4. **Where the editors' offline check lives** — one shared helper per editor:
   `conjure.require_transport` in Neovim, and the transport resolution at the top of
   `clara-explorer--prepare-query` in Emacs. Every command gates through it.
5. **`::` expansion** — the sentinel namespace. `server/ns_form.clj` creates a uniquely named
   namespace, registers the parsed `:as` / `:as-alias` aliases on it, reads the token with `*ns*`
   bound to it, and rewrites what the reader produced back to the names the form means (the
   sentinel's name → the buffer's namespace, each placeholder's name → its target). `alias` needs
   its target to exist, so every alias target is represented by a **placeholder of our own**,
   never by a namespace named after the buffer's text — that name can be a real namespace, and
   creating or removing it would reach outside the call. The reader's own string, character,
   number, and alias handling does the rest, so there is no tokenizer.

   **tmp-ns names are generated, never derived:** every namespace this creates is
   `clara.explorer.internal.generated.__<label>[-<n>]__` (e.g.
   `…__default-imports__`, `…__ns-form-sentinel-7__`, `…__alias-target-3__`), under a prefix no real
   namespace would occupy, and each is removed in a `finally`. `server/ns_form_test` pins that
   every name `create-ns` sees carries the prefix (so no buffer text ever becomes a namespace) and
   that every created name is removed again.

## 2. What landed

### Step 2 — `clara.explorer.server.ns_form`

**Post-implementation review changed the layout: the grammar is shared.** The first version of
`server/ns_form.clj` carried its own `ns`-form parser. `clara.explorer.ns-deps` had already grown
one for the same grammar (its classpath-source path: `parse-ns-source`, prefix lists, `:refer
:all`, both `:import` shapes, `:refer-clojure`), so there were two readers that had already
drifted — the older one read a symbol sub-spec in a prefix list, the new one did not. The plan's
premise ("`ns-deps` reads dependencies from a live `Namespace` object") was only half true.

Fixed by extracting the grammar into a policy-free leaf, `clara.explorer.ns-form-reader`
(bb-loaded, pure, no live-namespace lookups), with two projections on top:

| | `ns-deps/parse-ns-source` | `server/ns-form` |
| --- | --- | --- |
| purpose | analysis `:ns-deps`, synth reconstruction | offline token resolution |
| `:refer :all` | expanded from the target's live `ns-publics` (minus `:exclude`, `:rename` applied) | kept as `{:ns :exclude :rename}` entries, applied per clause against the analysis |
| output | `NsDepEntry` (sorted vectors, flat imports, `:refer-clojure` resolved) | resolution model (alias table, local → `{:ns :name}`, imports by simple name) |

The reader's model is `{:ns-name :aliases :as-aliases :refers :refer-all :imports :refer-clojure}`;
`:as-alias` is kept separate from `:as` because it requires nothing, so a dependency projection
must not record it as one. `analyze.synth` now uses the reader's `class-sym->package` /
`class-sym->simple-name` instead of its own private copies.

Behavior was diffed against a pre-refactor baseline (`ns-deps/parse-ns-source` over every `(ns …)`
form in `src/` and `test/` plus ~30 hand-written edge cases, in a fixed loaded-namespace set):
identical except two grammar fixes the unification inherited — a **vector** prefix list
(`[clojure [string :as st]]`) and a **nested** prefix list (`[a.b [c [d :as d]]]`) now read, where
the old `ns-deps` parser only handled the list form one level deep. Both are legal enough to
want, and both projections now agree on them by construction.

`server/ns_form.clj` itself:

New bb-loadable namespace (`^{:clara-rules-explorer/bb-loaded true}`), pure: it takes text and the
analysis, and never touches the filesystem or loads anything. Three layers:

- **Reading** — `read-form` (one form, `*read-eval*` off, `:read-cond :allow` with `:clj`) and
  `call-with-sentinel-ns` (decision 5): the sentinel plus one placeholder per alias target, all
  named `clara.explorer.internal.generated.__…__` and all removed in a `finally`.
- **Projection** — `->resolution-model` reads the shared model
  (`ns-form-reader/->ns-form-model`) into `{:ns-name :aliases :refers :refer-all :imports}`, merging
  `:as` and `:as-alias`, keying imports by simple class name, and keeping each `:refer :all` /
  `:use` entry with its own `:exclude` and `:rename` — both apply to that clause alone. Missing,
  unreadable, or non-`ns` text yields nil, and then nothing is resolved.
- **Resolution** — `->model-candidates` / `->static-candidates` / `resolve-token-candidates` return
  `{:token :fq-sym}` maps in precedence order, possibly empty:
  - auto-resolved keywords (`::kw`, `::alias/kw`) — a whole token or anywhere inside a tuple or
    map — read under the sentinel and printed with `pr-str` so it matches
    `clara.explorer.serialize/resolve-type`;
  - class symbols: `:import` first, then the same-namespace record (`<munged-ns>.Foo`), then a
    class the namespace has **by default** without an `:import` clause (`java.lang.*` plus
    `java.math.BigDecimal` / `BigInteger` etc.), with a literal `java.lang.Foo` last — the first
    candidate the analysis knows as a fact type. Java constructor syntax (`Foo.`, `Foo/new`)
    normalizes to the class it constructs (`tokens/normalize-ctor-target`) and resolves the same
    way. The default set comes from `ns-imports` of a tmp-ns, because
    `clojure.lang.RT/DEFAULT_IMPORTS` is a JVM static field babashka does not expose; that keeps
    the static path in step with `ns-resolve` on the REPL path, which already resolved
    auto-imported classes such as `BigDecimal`;
  - constructor symbols (`->Foo`, `map->Foo`, `alias/->Foo`): alias, explicit `:refer` (honoring
    `:rename`), the current namespace, then each `:refer :all` / `:use` clause (honoring its
    `:exclude` / `:rename`, and after the current namespace). Each is mapped through
    `tokens/record-ctor-class-symbol`; a class the analysis knows yields a `:token`, one only a
    callsite `:constructor-sym` knows yields just its `:fq-sym` (no class of that name exists).
  - any other symbol the analysis records as a callsite constructor (a custom builder, a
    `->fact`-style boundary helper) yields its `:fq-sym` only, so callsite matching resolves it the
    way the REPL does.
  Everything else — literal `:ns/kw`, dotted class names, strings, `::`-free tuples, symbols inside
  tuples — returns `[]` and passes through untouched.

Tuple tokens (plan step 7) came with step 2: the keyword path reads the whole token, not just the
leading keyword, so `[:previous ::thing]` expands at any position and whitespace normalizes to the
serializer's form.

### Step 3 — contract and wiring

- `schema/NavigateInput` gains `(s/optional-key :ns-form) s/Str`; `FactTypeProvenanceInput`'s cursor
  `:input` inherits it. Optional and additive — no response shape changes.
- `navigate.clj` builds its runtime through one `->effective-runtime`, which decorates with
  `ns_form/->static-runtime` when the input carries `:ns-form`. `navigate` reads it from the input,
  `fact-type-provenance` from `[:node :input]`. Because the decoration happens there, bb and the JVM
  share it and cannot drift.
- `->static-runtime` consults the base first: a base answer that already names a fact type (a
  namespaced keyword, a qualified or dotted symbol, a string literal, a printed tuple/map) wins, so
  a connected REPL is never second-guessed. `symbol[…]`, a bare keyword, an unqualified symbol, and
  anything still carrying `::` fall through to the static candidates. Two answers are not trusted:
  one that merely echoes the token (the base did nothing), and one for a token qualified by an
  `ns`-form alias — a runtime without the alias table reads the alias as a namespace, and only the
  static resolver can place it. Neither case computes static candidates when the base did resolve
  something.
- **`NavigateRuntime` gained an optional `:resolve-token-candidates`.** §3.5 wants an RHS to union
  *every* candidate (an ambiguous `:refer :all` constructor); a single `resolve-token` answer cannot
  express that. `resolve-rhs-types` consumes the set when the runtime offers one and otherwise
  behaves exactly as before, so the JVM and bb base runtimes are untouched.

### Steps 4–5 — editors

Emacs:

- `clara-explorer--prepare-query` resolves the transport before requiring a connection. `auto` with
  no connection resolves to bb without probing (`clara-explorer--server-available-p` returns nil
  without one), `bb` runs the command with `:conn` nil, and a forced `nrepl` without a REPL buffer
  raises a `user-error`. Token resolution runs only when a REPL buffer resolved, so a connected
  session without one falls back to bb instead of resolving over nil.
- `clara-explorer--ns-form-text` sends the buffer's first top-level `(ns …)` form (an indented
  header and `(clojure.core/ns …)` both count; a match inside a string, comment, or nested form does
  not) as `:ns-form` on every query. It scans hook-free — see §8 for why that matters under a
  structural-editing mode.
- `clara-explorer--context` falls back to `cider-get-ns-name` (the buffer's own `ns` form) when no
  REPL is connected, so an offline query still names its namespace and enclosing production.
- The query carries `:origin` (the buffer). `clara-explorer--origin-buffer` is bound around result
  handling in `clara-explorer--navigate`, around `clara-explorer--show-provenance`, and in
  `clara-explorer--goto-production`; `clara-explorer--source-root-dirs` falls back to
  `clara-explorer--project-dir`, whose offline answer is the origin buffer's project root
  (`project-current`, else `clojure-project-dir`).

Neovim:

- `conjure.require_transport` is the one offline gate (`init.navigate`, `provenance.open`).
  `conjure.with_transport` returns `"bb"` for `auto` with no session instead of probing — Conjure
  never calls back without a connection, which is the hang §2 recorded. An explicit `"nrepl"`
  resolves as `"nrepl"` so `require_transport` can refuse it.
- `init.navigate` and `provenance.open` skip `resolve_token` offline and send the raw token with
  `:ns-form`; `provenance.request` allows bb offline per request, so a view opened before the
  connection dropped still renders.
- `jump.ns_form_from_text` / `jump.ns_form_of_buffer` extract the form with `skip_form` (now
  comment- and character-literal-aware, since an `ns` form may carry both).
- `conjure.navigate_entries` and `cursor_input_entry` serialize `:ns-form`.

### Step 6 — bb/JVM parity

`bin/editor-client.bb` needed no runtime change (the decoration lives in `navigate`); its header
now says tokens need not arrive fully qualified. `editor_client_bb_test.clj` adds the parity cases
below, including an unloaded caller namespace on the JVM (B2).

## 3. Deviations from the plan

- **N-matrix file.** The plan puts the wiring matrix in `navigate_test.clj` over the real generated
  analysis. It lives in a new `server/static_resolution_test.clj` over a hand-built analysis
  instead: the subject is the decoration and how it meets `navigate`'s global, scoped-RHS, and
  cursor-root paths, not the analyzer, and `navigate_test.clj`'s docstring commits it to a single
  real analysis. The JVM shell over a real analysis (unloaded namespace, both operations) is in
  `client_test.clj`, and the real-analysis parity cases are in `editor_client_bb_test.clj`.
- **`:resolve-token-candidates`** (see step 3) is a small addition to `NavigateRuntime` the plan
  implies but does not name.
- **`skip_form` hardening.** Adding `;` comment and character-literal skipping touched a helper
  `ns_name_from_text` shares; it only makes that more correct, and its existing tests still pass.

## 4. Verification

| Check | Result |
| --- | --- |
| `ns-form-reader-test` (the shared grammar) | 7 tests / 36 assertions green |
| `ns-form-test` (the S-matrix) | 22 tests / 78 assertions green |
| `static-resolution-test` (the N-matrix) | 7 tests / 16 assertions green |
| `navigate-test`, `client-test` (+ the unloaded-namespace case) | green |
| `editor-client-bb-test` (class, constructor, `::alias/kw`, alias-qualified constructor, static `::` tuple, same-ns and cross-ns `::` over `rules-annos/loan-app-ruleset`) | green |
| `cd explorer && make test` | **608 tests / 4068 assertions, 0 failures** |
| `make lint` | 0 errors, 0 warnings |
| `make reflection-check` | passed |
| `make format-check` | passed |
| `CLJ_CONFIG=… make bb-smoke-test` | passed; `clara.explorer.ns-form-reader` and `clara.explorer.server.ns-form` both load under bb |
| `cd editor/emacs && make test` (Tier 2, real deps) | 156 / 156 |
| `make test-tier1` | 150 expected, 6 skipped (real-deps only) |
| `make check-elisp` | passed |
| `cd editor/neovim && mise exec -- make check` | format-check + lint (0 errors, 0 warnings) + 7 spec files green |

Still to do by a human (cannot be done here): the plan's manual smoke — no REPL started, bb
transport over a composed registry, then the same commands with a REPL connected to confirm the
REPL resolution still wins.

## 5. Test matrix coverage

- **Z (phase 0)** — landed earlier on the merged branch; `client_test`'s resolve-form/unreadable
  cases and `tokens_test`'s scanner corpus still pin it.
- **S** — `ns_form_test.clj`: S1 (name, `caller-ns` fallback), S2 (`:as`, `:as-alias`, unknown
  alias), S3 (prefix lists for aliases and refers, in list, vector, and nested form), S4 (`:clj`
  branch), S5 (import list, dotted import, same-ns record, `java.lang`, import precedence, an
  auto-imported `BigDecimal` with no `:import` clause), S6 (alias, `:refer` + `:rename`, current
  ns, `:refer :all`, `:use`), S7 (two refer-all namespaces, form order), S8 (unknown class and
  unknown constructor), S9 (pass-through shapes), S10 (missing/unreadable/non-`ns` text), S11 (`::`
  never read in the ambient ns; every temporary namespace removed). Added by review 1: refer-all
  `:exclude` / `:rename` per clause and the rename's precedence behind the current namespace;
  callsite-only constructors expose their `:fq-sym` and invent no class token; custom callsite
  builders resolve; Java constructor syntax (`Foo.`, `Foo/new`); an echoed base answer does not
  block static resolution.
- **T** — same file: T1–T4 (positions, mixed alias and literal keywords, whitespace normalization);
  T3's string-with-`::` case is in the pass-through test. T5 (a static `::` tuple through both
  operations, bb = JVM) and T6 (offline tuple extraction in both editors) are in
  `editor_client_bb_test.clj`, `clara-explorer-test.el`, and `bb_transport_spec.lua`.
- **N** — `static_resolution_test.clj`: N1 (both operations), N2, N3 (global and scoped RHS: the base
  answer wins and the static set is not unioned in), N4 (RHS union without and with `:ns-form`), N5
  (first candidate), N6 (schema optional/rejected). Plus the runtime-level cases in
  `ns_form_test.clj` (base answer wins, no static work when it does, unknown tokens pass through).
- **B** — `editor_client_bb_test.clj`: imported class, same-ns record constructor, `::alias/kw`,
  an alias-qualified constructor, and a static `::` tuple, each compared against the
  qualified-token answer in both runtimes; provenance for the keyword, tuple, and
  alias-constructor cases; the JVM
  unloaded-namespace path in `client_test.clj`; and, over `rules-annos/loan-app-ruleset`,
  a same-ns `::` keyword on the LHS and the RHS and a cross-ns `::alias/kw` on a query LHS,
  again bb = JVM and static = qualified.
- **E** — `clara-explorer-test.el`: E1, E2 (navigate + both provenance commands over a stubbed bb,
  `:ns-form` present, no nREPL call), E3, E4, E5, plus the `ns-form-text` extraction test, an
  offline `clara-explorer--context` case (buffer `ns` form + whole tuple token), and the
  extraction/`::` cases under a match-data-clobbering `forward-sexp-function` (see pass 6).
- **V** — `bb_transport_spec.lua` (V1 navigate and provenance offline, V2 no probe offline, V3 raw
  token + `:ns-form`, V4 forced-nREPL refusal, `require_transport` unit cases, a stale probe result
  no longer outliving the session, offline `init.context` namespace fallback, the navigate result
  handler receiving the source buffer) and `jump_spec.lua` (V5: metadata, docstring, reader
  conditionals, and a commented-out form, plus an indented header, a `(clojure.core/ns …)` header,
  and rejection of a match inside a string, a comment, a nested form, or an unclosed form; plus
  the offline first jump locating a file that is not already open from the origin buffer's
  project, `project_dir`'s `file_path`-guarded fallback and connection-gated cache, and `show`
  keeping navigate in the current split while `keep_window` preserves the provenance split).
- **Grammar** — `ns_form_reader_test.clj` pins the shared reader directly (libspec shapes incl.
  symbol subs and nesting, refer forms, both `:import` shapes, `:refer-clojure` clauses,
  docstring/attr-map, `:clj` reader conditionals, bad input, class-name helpers). Both projections
  are then tested over the same grammar from their own side, so a re-duplicated parser would fail
  the reader's cases first.

## 6. What is still REPL-only

As the plan says: exact jump lines (a static jump searches the file for the production form), and
aliases created outside the `ns` form (`require` / `alias` / `refer` / `in-ns` at the top level of
the file). Both are documented in the shared doc so nobody is surprised by them.

One narrower limitation, also documented there: a callsite-only constructor reachable under the
same name from two `:refer :all` namespaces is matched through the first candidate's `:fq-sym`
only. A record *class* in that position already unions every candidate through
`:resolve-token-candidates`; doing the same for callsite-only helpers would need a second
multi-answer runtime capability, which this pass did not add.

## 7. Review 1 fixes

[`repl-free-navigation-rev-1.md`](./repl-free-navigation-rev-1.md) was reviewed and its findings
were vetted before any change. What landed:

- **Alias-qualified constructors** (`alias/->Foo`, `alias/map->Foo`) now beat a base answer that
  read the alias as a namespace, in `:resolve-token` and `:token->fq-sym` alike. This was the
  bb/JVM parity break: bb fabricated `alias.Class` and `resolved-answer?` accepted it.
- **`:resolve-token-candidates`** no longer computes or unions static candidates when the base
  answer is trusted; N3 is now tested on a scoped RHS too, which is where the union was visible.
- **`:refer :all` / `:use`** keep each clause's `:exclude` and `:rename`; a renamed local is
  consulted after the current namespace, and the renamed-away original no longer resolves.
- **Callsite constructors**: any symbol the analysis records as a `:constructor-sym` (a custom
  builder or boundary helper, not only `->`/`map->`) now yields its `:fq-sym` for callsite matching;
  a constructor known only from a callsite no longer invents a class-name `:token`.
- **Java constructor syntax** (`Foo.`, `Foo/new`) resolves offline like the REPL path, and an
  answer that merely echoes the token is no longer treated as resolved.
- **Neovim**: `effective_transport` reads the probe cache only while a session is connected (a
  stale `"nrepl"` no longer outlives a disconnect), and `init.context` falls back to the buffer's
  own `ns` form when Conjure is unloaded.
- **Neovim offline first jump** (found while closing rev-1 3.2's T6 gap): `init.handle_result` never
  forwarded the source buffer, so an offline jump had no origin for its default source root and
  could only find a production whose file was already open — the first jump to another file failed
  with "cannot locate". `navigate` now passes the buffer, and `jump.locate` defaults
  `origin_bufnr` to the current buffer (the picker runs from the source buffer). `jump.project_dir`
  gates its cached REPL directory on an active connection and derives its fallback root from
  `file_path` of the buffer name (`vim.fs.root` answers the process cwd both for a buffer with a
  non-empty `buftype` and for a URI buffer name such as `clara-explorer://…` or `zipfile:…`).
  Finally, `jump.show` only falls back to `winnr("#")` when `keep_window` is set (from
  `provenance.visit`), so an offline `navigate` jump opens in the current window instead of
  clobbering a neighbor split.
- **Standards and docs**: bare-noun test helpers renamed; lazy sequences and a lazy `filter`
  returned as concrete collections; dead `ns`-clause guards removed; core-var shadowing, an inverted
  binding, `str` vs `format`, and a type-hint placement fixed; plan matrix labels and cross-file
  references removed from tests; stale docstrings corrected; the planning docs made standalone.

Deliberately not changed: the single-`:fq-sym` limitation recorded in §6 (needs a new runtime
capability for an obscure ambiguity, so it is documented instead), and `resolved-answer?` keeps its
shape-based contract — the untrusted shapes are decided one level up, in
`untrusted-base-answer?` / `->token-state`.

## 8. Pass 6 fixes

### The Emacs `:ns-form` was truncated under a structural-editing mode

Reported from a Spacemacs session: offline `::` fact types resolved to nothing. The cause was
`clara-explorer--ns-form-text` reading `(match-beginning 0)` *after* `(forward-sexp 1)`. Match data
is global Emacs state, and `forward-sexp` consults `forward-sexp-function` — under smartparens,
`sp-forward-sexp` → `sp-get-thing`, whose `looking-at` / `sp--looking-back` / `match-string` calls
leave match data on their own last hit. The extracted form was therefore truncated — reproducibly
to `")"` under smartparens; a stale offset past the form's end signals `args-out-of-range` instead
— so `clara.explorer.server.ns-form` read nothing, `::kw` stayed raw, and `navigate` answered "no
fact type found under cursor …".

Fixed by removing both dependencies: the `(` position is captured before any scanning, and the
`ns` form is scanned with `forward-sexp-function` bound to nil (the same grammar `down-list` /
`backward-up-list` use everywhere else in the file), while `syntax-ppss` rejects a match that is
inside a string, inside a comment, or nested in another form. Indented headers and
`(clojure.core/ns …)` are accepted. `clara-explorer--context` binds `forward-sexp-function` once
around its whole body for the same reason, and `clara-explorer--prepare-query` gates token
resolution on `conn` rather than on `cider-connected-p`, so a connected session with no REPL buffer
falls back to bb instead of resolving over nil.

The backend learned the other half: `clara.explorer.ns-form-reader/->ns-form` accepts
`(clojure.core/ns …)`, and that namespace's private `read-first-form` binds
`*default-data-reader-fn*` so an unknown tag in the `ns` metadata (or in a form `#_` discards)
reads as a `tagged-literal` instead of failing the whole form — the same posture as
`clara.explorer.artifacts.render`.

### Neovim's extractor was brought to the same grammar

`jump.ns_form_from_text` found the literal bytes `(ns` at column 0, so it missed
`(clojure.core/ns …)` and indented headers, and took a `(ns` at column 0 inside a multi-line string
for the form. It now shares one scanner with `jump.ns_name_from_text`: a single pass over the text
tracks collection depth, strings, character literals, and `;` comments, and a candidate `(` must
open its line. `ns_name_from_text` loses its `gsub(";.-\n", …)` comment strip in the process, which
could truncate a docstring's own semicolon.

### Double-colon fixtures

The demo rulesets and their checked-in artifacts now exercise the keyword path end to end:
`loan-doc-rules` has a same-ns `::doc-verification-summary` producer (`summarize-doc-verification`,
inserted through `with-meta`) and consumer (`record-doc-verification-summary`), and
`loan-app-rules` a cross-ns `::ldr/doc-verification-summary` consumer
(`find-doc-verification-summary`). The consumer is deliberately also a producer: it inserts
`::doc-verification-audit`, which nothing consumes yet, so one rule is a consumer and a sink
producer at once and the fact-type index carries an unconsumed keyword type.
`make regen-artifacts` / `make regen-fixture` were re-run and the composition, graph, and API
snapshot expectations updated. Those are fixtures, not a fix: navigation
matches the expanded keyword in both the analysis and the editor's token, so a project whose own
unit carries no `:inserted-by-rules` for the expanded type still reports "no producer of
`:<ns>/<name>`" — which is a provenance/annotation gap, not a `::` resolution one. An error naming
the expanded keyword proves the token resolved.

### Test harness

`test-helper.el` no longer carries a `clojure-mode` stub: both batch recipes and `check-elisp.sh`
`provide` that feature before loading anything, so the stub could never be defined, and Tier 1
structural tests actually run in `emacs-lisp-mode`. The `with-clara-buffer` docstring now says so
(`emacs-lisp-mode` treats `"` as a string delimiter and `;` as a comment, which is what the ns-form
and production scans need).
