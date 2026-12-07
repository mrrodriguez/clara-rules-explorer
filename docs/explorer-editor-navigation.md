# Editor Navigation (shared)

Jump between Clara productions from a `.clj` buffer — with a live REPL running
the explorer server, or with no REPL at all over the persisted artifacts (see
[Offline navigation](#offline-navigation-no-repl)). Point at a fact type in a
`defrule`/`defquery`:

- **navigate to producer** — jump from an **LHS** fact type to the production
  that inserts (or retracts) a fact satisfying it.
- **navigate to consumer** — jump from an **RHS** fact type to the downstream
  productions whose LHS consumes it (or the global consumers when point is
  outside a rule).
- **show producer provenance** — open an expandable tree of everything upstream
  of the fact type at point.
- **show consumer provenance** — open an expandable tree of everything
  downstream of the fact type at point.
- **refresh** — re-derive annotations and re-warm the analysis after editing
  rule files without re-evaluating.
- **swap session** — swap in a rebuilt session after re-evaluating rules in
  the REPL.

The same feature ships as two clients over one shared contract:

| Editor | Client | Docs                                                                 |
| ------ | ------ | -------------------------------------------------------------------- |
| Emacs  | CIDER  | [Editor Navigation — Emacs](./explorer-editor-navigation-emacs.md)   |
| Neovim | Conjure | [Editor Navigation — Neovim](./explorer-editor-navigation-neovim.md) |

All navigation and source-structure semantics live in shared Clojure — pure EDN
in, EDN out, no HTTP, no transport-specific types:

- **Graph queries:** `clara.explorer.server.editor.navigate` (`navigate` and
  `fact-type-provenance`), served by `clara.explorer.server.editor.client` on the JVM
  and `bb bin/editor-client.bb` over persisted artifacts offline.
- **Source structure, positioning, and source-root lookup:**
  `clara.explorer.server.editor.parse` (rewrite-clj CST),
  `clara.explorer.server.editor.inspect` (`->navigation-context` and
  `find-production-position`), and `clara.explorer.server.editor.locate`
  (`locate-production`), served system-free by
  `clara.explorer.server.editor.client/{navigation-context,production-position,locate-production}`
  on the JVM and `bb bin/editor-client.bb --navigation-context | --production-position | --locate-production`
  (EDN map on stdin) under babashka.

Each editor is a thin buffer/cursor adapter + transport + UX shell. No absolute
paths or ports are hard-coded anywhere in the shipped files.

## REPL bootstrap (shared)

Start the server in your REPL and register it:

```clojure
(require '[clara.explorer.server.serve :as server]
         '[clara.explorer.server.editor.client :as client])

(def explorer-system
  (server/start! {:session my-session :port 9999}))
(client/register! explorer-system)
```

`client/register!` is optional — `navigate` falls back to
`server/get-current-system` (the most recently started server).

## Fact types and LHS structure (shared)

`navigate` resolves the token under point to a kind-explicit type string
(`conditions/extract-lhs-fact-types` contract) — class name, keyword,
`pr-str`'d string/tuple/map. Both editors send the whole current buffer text
(unsaved edits included) and a 1-based line + Unicode code-point column to
shared `clara.explorer.server.editor.inspect/->navigation-context`, which
extracts `:production`, `:kind`, `:side`, `:caller-ns`, `:ns-form`, and
`:token` from one rewrite-clj CST model:

- **Plain / record / class** — `[Application ...]` or `[?v <- Application]` → `Application`
- **Keyword** — `[?d <- ::supporting-document]` → `::supporting-document` (fully-qualified via `*ns*`)
- **String** — `[?x <- "my-string"]` or `(r/insert! "my-string")` → `"my-string"` (quoted)
- **Vector tuple** — `[:loan/status "verified"]`, `[:my-thing]`, `[:my-thing :qual]` → `pr-str`'d vector
- **Props `{:clara-rules/insert-types [T] :clara-rules/retract-types [T]}`** — the optional rule map (second form after the name) is parsed; point inside its `[T]` vector is treated as an **RHS** producer fact type (the same `insert-types`/`retract-types` the server advertises), so consumer navigation finds its consumers.
- **Accumulator `:from`** — the LHS condition vector is walked to its fact type:
  - `[?acc <- (acc/all) :from [:my-thing ...]]` → `:my-thing`
  - `[?acc <- (acc/all) :from [[:my-thing]]]` → `[:my-thing]`
  - `[?acc <- (acc/all) :from [[:my-thing] [this] (= ?x ...)]]` → `[:my-thing]`
  - `[?acc <- (acc/all) :from [[:my-thing :qual]]]` → `[:my-thing :qual]`
  - any point inside the condition (including `[this]` or a constraint) returns its fact type

Source-bearing requests go over stdin under babashka (never argv) and as
bounded `(str ...)` chunks under nREPL (staying below the JVM 65535-byte
string-constant limit), with source text redacted from all logs and error
messages. The server resolves the selected token against the production's
declared types and the serialized dynamic-insert/retract callsite linkage.

## Offline navigation (no REPL)

Both operations run with **no REPL at all** when the effective transport is
babashka: the editor gathers context through `bb editor-client.bb --navigation-context`
(which returns the raw token, `:caller-ns`, and the buffer's top-level
`(ns …)` form as `:ns-form`), then shells out to `bb editor-client.bb` over the
persisted artifacts. The backend resolves the token from `:ns-form`
(`clara.explorer.server.editor.ns-form`). A `(clojure.core/ns …)` header, reader
conditional (`#?(:clj (ns …))`), and an indented `ns` form all count; a
`(ns …)` inside a string, comment, `(comment …)`, `#_` discard, or another form
does not. Neither editor carries a local `ns`-form scanner for navigation.

| No connection, transport … | Behaviour |
| --- | --- |
| `auto` (default), or `bb` | the command runs over babashka; no token resolution and no transport probe is attempted |
| `nrepl` (forced) | refused with a clear message — silently switching transports would hide a misconfiguration |

Resolution order, the same in both editors:

1. **Connected REPL** — the editor resolves the token over the REPL
   (`editor-resolve-form.clj`) and sends it already qualified. This stays
   primary: static resolution only fills what it could not.
2. **Live JVM runtime** (nREPL transport only) — `ns-resolve` over the loaded
   namespaces.
3. **Static** (either runtime) — the buffer's `ns` form, when the steps above
   produced nothing qualified. This also covers a namespace from another repo
   that the JVM never loaded: no `find-ns`, but the `ns` form is right there.
   A base answer is trusted only when it resolved something: a token qualified
   by an alias from the `ns` form, or an answer that merely echoes the token
   (babashka does that for syntax it cannot place), is resolved statically.

What static resolution supports:

- **Supported** — literal qualified keywords; `::kw` and `::alias/kw`, as a
  whole token and inside a tuple token; imported, auto-imported (`java.lang.*`,
  `BigDecimal`, …), or same-namespace record classes, and Java constructor
  syntax for them (`Foo.`, `Foo/new`); explicitly referred, alias-qualified, or
  same-namespace record constructors; and a builder the analysis recorded as a
  callsite constructor (`:constructor-sym`), such as a `->fact` boundary helper.
- **Best effort** — a constructor reachable only through `:refer :all` /
  `:use`, honoring that clause's `:exclude` and `:rename`: every candidate the
  analysis knows is checked, navigation shows all of them, and a provenance root
  takes the first by precedence. One case stays single-candidate: a
  callsite-only constructor reachable under the same name from two
  `:refer :all` namespaces is matched under the first candidate only.
- **REPL-only** — native var-backed jumps (`cider-find-var` / Conjure `def-str`)
  and aliases created outside the `ns` form. Offline jumps still land on the
  exact opening `(` line and Unicode code-point column via shared
  `production-position` / `locate-production`.

`:ns-form` is optional and additive (`NavigateInput`), so an older editor keeps
working without it. The editor sends the **text**, so an unsaved `ns` form
counts. Ordinary navigate queries accept it too; the backend ignores it when
the token is already qualified.

Not read: `require` / `alias` / `refer` / `in-ns` calls outside the `ns` form,
and symbols inside a tuple (the serializer prints those as written, so
resolving them would break the match).

## Jump semantics (shared)

Targets are productions. Jump to a target means opening the file at the
`(defrule …)` / `(defquery …)` form:

1. **Var-backed navigate targets** (`:var? true`, the common case) — reuse
   the editor's own definition lookup (CIDER `cider-find-var` / Conjure
   `def-str`, an nREPL `info` op). It resolves `file:`/`jar:` to absolute
   paths and reads a loaded var's off-classpath `:file` from its metadata.
2. **Non-var navigate targets, and every provenance-view jump** — locate the
   source first, then position and show it. The editor checks in this order:
   1. Connected REPL var metadata (`:file`) / classpath resource.
   2. An already-open buffer whose `ns` form names the namespace.
   3. Explicit/default source roots via shared
      `clara.explorer.server.editor.locate/locate-production` (walks
      namespace-munged `.clj`/`.cljc` candidates, validates each candidate's
      top-level `ns` form, and returns `{:file :line :column}` in one call).

   With no REPL the default source root is the origin buffer's project —
   specifically its parent directory — so a jump still finds a file that is
   not open yet, whether it lives in the current checkout or a sibling one.
   For any open/modified buffer, REPL-located buffer, or `jar:` source,
   positioning runs through shared
   `clara.explorer.server.editor.inspect/find-production-position` against the
   authoritative displayed buffer text (unsaved edits included), returning the
   opening `(`'s 1-based line and Unicode code-point column — never trusting a
   stale REPL line and without per-editor regex searchers. Only when both the
   file and the production form are found is anything displayed, selected, or
   pushed.

Both editors push the jump list (evil/xref in Emacs, tag stack in Neovim)
before jumping so `C-o` returns, and choose a window that keeps a provenance
split in place. A jump that cannot find its target leaves point where it was,
changes no window, pushes nothing, and reports the remedy.

## Fact type provenance (shared)

A fact type's **provenance** is the reference tree around its facts, walked in
either direction:

- **producer provenance** — upstream: which productions insert or retract the
  type (or a subtype of it), and what those productions consume.
- **consumer provenance** — downstream: which productions consume the type (or
  a supertype of it), and what those productions insert or retract.

This is *not* the fact type hierarchy: `:ancestors` / `:descendants` stay
as they are, and provenance uses them. The repo already spends `:provenance`
on annotation/unit origin, so the operation and the UI are always called
**fact type provenance**.

The contract is one pure operation,
`clara.explorer.server.editor.navigate/fact-type-provenance`, answered by
`clara.explorer.server.editor.client/fact-type-provenance` on the JVM and by
`bb bin/editor-client.bb --provenance '<selection>' '<input>'` offline. The
editor asks for one node's expansion; the backend does all graph work.

The babashka answer needs no Clara session and no Jetty server. With a
connected REPL, the editor resolves the token first; with none, the token is
sent raw with `:ns-form` and resolved from the buffer's own `ns` form (see
[Offline navigation](#offline-navigation-no-repl)).

### Input

```clojure
{:node {:kind :cursor
        :input {:production "ns/rule"   ; enclosing production, or absent
                :side :lhs              ; structural side at point
                :caller-ns "ns"
                :ns-form "(ns ns (:require [other :as o]))" ; optional, for offline resolution
                :token "DocumentCheck"}}
 :direction :producer                   ; :producer | :consumer
 :depth 0                               ; non-negative integer, or :full
 :ancestors []}                         ; production names strictly above the root
```

or, expanding a rendered production row:

```clojure
{:node {:kind :production :name "ns/rule"}
 :direction :producer
 :depth 0
 :ancestors ["ns/outer"]}               ; productions above this one
```

`:side` inside `:input` is **structural** (where point sits in the form), never
the traversal direction — that is the top-level `:direction`. `:depth 0` shows
one production level below the requested root; `:depth n` shows `n + 1` levels;
`:depth :full` expands until a path repeats (`:cycle? true`) or a production
was already expanded in the same response (`:seen? true`). A production root
already present in `:ancestors` comes back as a cycle.

### Output

Three node kinds, all plain EDN:

| Kind | Fields |
| --- | --- |
| `:fact-type` | `:type`, `:type-short`, `:children`; `:vias` on a consumer production's child |
| `:production` | `:name`, `:ns`, `:type`, `:unit` (composed selections only), `:via`, `:vias`, `:matches` (`[{:name :short}]`), `:bridge?`, `:outputs :unknown`, `:source`, `:cycle?`, `:seen?`, `:children` |
| `:message` | `:text` — a renderer-built error row |

- `:children` **absent** means expandable, and is also absent when the node was
  stopped by `:cycle? true` or `:seen? true`; `[]` means a known leaf (query,
  `:no-output-types` rule, `:unlinked-rule` with `:outputs :unknown`, or a
  zero-LHS production).
- Display names are contract data, not editor logic: `:type-short` on a
  fact-type node, `:short` on each `:matches` entry, and `:bridge?` for the
  `via …` decision. Only class-like names shorten; keywords, strings, tuples,
  and maps stay whole. No editor computes or shortens a fact-type name.
- Whether anything inserts a type is read off its producer children's `:via` /
  `:vias`: a producer-direction `:fact-type` node with no insert edge is only
  retracted (or has no producers at all), and a truly empty one carries
  `:children []`. No separate flag restates it.
- Backend errors are `{:error "…"}`; a renderer turns them into `:message`
  rows.

**Polarity is not labelled in v1.** A rule matching `T` inside `[:not [T …]]`,
`:exists`, or an accumulator `:from [T]` is drawn as an ordinary consumer of
`T` (and as an upstream LHS child in the producer tree); it *is* a consumer
for provenance purposes. Point on a wrapper head (`:not`, `:exists`, `:and`,
`:or`) or its bracket resolves the first child condition's type. Labelling
negation/accumulation would need the persisted `production-conditions.edn`
part, which the offline babashka client does not read, so it is deferred.

A view pins the transport it opened with, so an expansion never silently
switches between nREPL and babashka mid-tree; an explicit refresh (Emacs `g` /
Neovim `R`) is the one place a transport change is picked up.

### The editor stays thin

The editor snapshots buffer text and cursor coordinates, converts between
native cursor positions and 1-based Unicode code-point columns, resolves
aliases over a connected REPL (offline it forwards `:ns-form`), chooses the
transport, supplies configured production macros and source roots, enumerates
open buffers, opens files/jars, caches returned provenance children, renders
labels from the contract's fields, and manages windows and jump history. It
does **not** parse Clojure source structure, scan for production definitions,
walk source-root directories, read analysis maps, compute closures, detect
cycles, compute bridge types, or shorten fact-type names. Source semantics live
in `editor/parse.clj` / `editor/inspect.clj` / `editor/locate.clj`; graph
semantics live in `editor/navigate.clj`.

## Refresh workflow (shared)

| What changed                                             | Fix                                    |
| -------------------------------------------------------- | -------------------------------------- |
| Rule source on disk / annotations                        | refresh                                 |
| Rules re-evaluated in the REPL (session stale)           | rebuild the session, then swap session |
| `clara.explorer.server.*` source changed (namespace stale)  | `(require 'clara.explorer.server.editor.client :reload)` in the REPL, or restart it |

A plain `require` is a no-op for already-loaded namespaces, so after the
`clara.explorer.server.editor.client` / `server` sources change, a running REPL must
reload them (`:reload`) or be restarted — otherwise a freshly-evaluated form
can fail to compile with a `CompilerException` ("No such var …") against the
stale namespace.

## Swap the session (shared)

The swap command hot-swaps a rebuilt session into the running server. It
prompts for a single EDN **opts map** (the argument to
`clara.explorer.server.editor.client/swap-session!`), e.g. `{:session s2}`. The simplest
workflow: rebuild the session in the REPL and bind it to a var, then enter
`{:session s2}` at the prompt.

```clojure
;; in the REPL, after re-evaluating the rules:
(def s2 (clara.rules/mk-session 'clara.explorer.test.rules.loan-doc-rules
                                'clara.explorer.test.rules.loan-app-rules))
```

The opts map is read as EDN in the REPL's current namespace, so a bare var
like `s2` inside it must be resolvable there. The rule namespaces must already
be loaded. The last opts map is remembered per connection/buffer; a prefix arg
/ bang re-prompts.

`swap-session!` with only `:session` re-derives annotations from rule `:props`
alone, dropping any sidecar / `:enrichment` annotations the server was
started with. To keep those, call `server/swap-session!` directly with the
same `:annotations` options, or restart the server.

## Testing (shared tier model)

Both editors use the same three-tier model (see the per-editor docs for
commands and details):

| Tier | Scope                          | Network/JVM | CI           |
| ---- | ------------------------------ | ----------- | ------------ |
| 1    | pure unit (stubbed deps)       | no          | yes          |
| 2    | real modules, mocked transport | no          | yes          |
| 3    | live nREPL integration         | yes         | deferred     |

Tier 3 runs the **same `client/navigate` inputs** against the demo rules for
both editors — the point is one contract, two editors.
