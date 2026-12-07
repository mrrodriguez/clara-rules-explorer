# Editor Navigation (shared)

Jump between Clara productions directly from a `.clj` / `.cljc` buffer — either
against a live REPL running the explorer server, or offline over persisted
artifacts via babashka (`bb`).

| Capability | What it does |
| --- | --- |
| **Navigate to producer** | From an LHS fact type, jump to the production(s) that insert or retract it |
| **Navigate to consumer** | From an RHS fact type (or outside a rule), jump to downstream consumers |
| **Show producer provenance** | Open an expandable upstream reference tree for the fact type at point |
| **Show consumer provenance** | Open an expandable downstream reference tree for the fact type at point |
| **Refresh** | Re-derive annotations and re-warm analysis after editing rule files (REPL mode) |
| **Swap session** | Hot-swap a rebuilt Clara session into the running server (REPL mode) |

One shared Clojure backend serves both editor clients:

| Editor | Client | Docs |
| --- | --- | --- |
| Emacs | CIDER | [Editor Navigation — Emacs](./explorer-editor-navigation-emacs.md) |
| Neovim | Conjure | [Editor Navigation — Neovim](./explorer-editor-navigation-neovim.md) |

## High-level architecture

Editors stay thin (buffer/cursor snapshot, transport, picker, tree rendering,
windows, and jump history). All source inspection, positioning, file location,
and graph traversal live in shared Clojure (`clara.explorer.server.editor.*`)
and run identically on both transports:

```text
  Emacs (CIDER) / Neovim (Conjure)
        │
        ├──► nREPL (live JVM: editor.client)
        └──► bb    (offline:  bin/editor-client.bb)
                  │
                  ├── Source ops (stateless, no session or artifacts needed)
                  │     • navigation-context   (buffer + cursor → production, side, token, :ns-form)
                  │     • production-position  (buffer + production → exact opening {:line :column})
                  │     • locate-production    (roots + production → {:file :line :column})
                  │
                  └── Graph ops (live registered system on JVM, or composed registry units on bb)
                        • navigate             (fact type → producer/consumer targets)
                        • fact-type-provenance (fact type or production → expandable reference tree)
```

No editor parses Clojure structure, scans `ns` forms, searches files with
regexes, walks source directories, or computes graph closures.

## Transport modes & offline navigation

Both editors default to `auto` transport and always send raw tokens alongside
`:caller-ns` and `:ns-form`:

| Mode | With explorer server on REPL | Plain REPL (no explorer server) | Offline (no REPL) |
| --- | --- | --- | --- |
| `auto` (default) | `nrepl` | `bb` | `bb` |
| `bb` | `bb` | `bb` | `bb` |
| `nrepl` | `nrepl` | error (no server) | refused (explicit error) |

Token resolution runs on the backend in one order:

```text
  raw token + :caller-ns + :ns-form
        │
        ├─► 1. Live JVM runtime (nREPL only): ns-resolve over loaded namespaces
        │
        └─► 2. Static fallback (bb, or unloaded namespaces on JVM):
               resolve from the buffer's :ns-form text against the analysis
```

### Static resolution coverage & limitations

- **Supported:** literal qualified keywords; `::kw` and `::alias/kw` (standalone
  or inside vector/map tuples); imported, auto-imported (`java.lang.*`,
  `BigDecimal`, …), and same-namespace classes/records; Java constructors
  (`Foo.`, `Foo/new`); record constructors (`->Foo`, `map->Foo`, `alias/->Foo`);
  and callsite builder helpers recorded by the analyzer. Unsaved edits to the
  buffer's `(ns …)` form take effect immediately.
- **Best effort:** constructors reachable only via `:refer :all` / `:use`
  (honoring `:exclude` / `:rename`). RHS navigation unions all matching record
  classes; a provenance root picks the first by precedence. A callsite-only
  helper ambiguous across two `:refer :all` namespaces matches the first only.
- **Not supported offline (REPL-only):** aliases/requires created outside the
  `(ns …)` form (top-level `alias`, `require`, `refer`, `in-ns`), and native
  var-backed jumps.

## Fact types recognized at cursor

| Form at cursor | Extracted token |
| --- | --- |
| `[Application …]` / `[?v <- Application]` | `Application` |
| `[?d <- ::supporting-document]` | `::supporting-document` |
| `[?x <- "my-string"]` / `(r/insert! "my-string")` | `"my-string"` |
| `[:loan/status "verified"]` / `[:previous ::thing]` | tuple vector (`pr-str`) |
| Rule props `{:clara-rules/insert-types [T] …}` | `T` (treated as RHS producer) |
| Accumulator `[?a <- (acc/all) :from [[:my-thing] …]]` | `[:my-thing]` (from anywhere inside the condition) |
| Logical wrappers (`:and`, `:or`, `:not`, `:exists`) | inner condition's fact type |

## Jump behavior

Jumps are two-phase (**locate**, then **position**) and atomic: if a target file
or production form cannot be found, no window changes, point stays put, and
nothing is pushed to jump history.

```text
  target selected
        │
        ├─► Var-backed navigate target (connected REPL)?
        │     └─► Native editor jump (CIDER find-var / Conjure def-str)
        │
        └─► Otherwise (non-var target, offline jump, or any provenance RET):
              1. Locate source:
                   REPL var metadata ─► already-open matching buffer ─► shared locate-production (source roots)
              2. Position on authoritative text:
                   unsaved/open buffers use shared production-position on live buffer text
              3. Push jump history (C-o returns), preserve provenance split, land on opening `(`
```

With no REPL, the default source root is the parent directory of the origin
buffer's project, so jumps into sibling checkouts work out of the box.

## Fact type provenance

A fact type's **provenance** is the reference tree around its facts:

- **Producer provenance (upstream):** which productions insert or retract the
  type (or a subtype), and what those productions consume.
- **Consumer provenance (downstream):** which productions consume the type (or a
  supertype), and what those productions insert or retract.

```text
  :loan-app/application-outcome          (:fact-type)
  ├── loan-app-rules/app-outcome-approved?   (:production — expand with TAB, jump with RET)
  │   ├── DocumentCheck
  │   └── Application
  └── loan-app-rules/app-outcome-denied? [cycle]
```

### Key behaviors & v1 limitations

- **Expansion & depth:** Default depth (`0`) fetches one production layer; `TAB`
  expands one level at a time. Full depth (`:full`) expands until a path cycles
  (`:cycle?`) or repeats an already-expanded production (`:seen?`).
- **Transport pinning:** A provenance view keeps the transport it opened with
  across `TAB` expansions; an explicit refresh re-evaluates transport selection.
- **Polarity not labelled (v1):** Negation (`:not`), `:exists`, and accumulators
  appear as ordinary consumers/upstream inputs without polarity badges.
- **Errors stay inline:** Failed root or expansion queries render as message
  rows inside the tree rather than breaking the buffer.

### Provenance EDN contract (summary)

- **Request:** `{:node {:kind :cursor :input <NavigateInput>} | {:kind :production :name "ns/rule"}, :direction :producer | :consumer, :depth <int | :full>, :ancestors ["ns/parent" …]}`
- **Response:** `{:node <tree>}` with three node kinds:
  - `:fact-type` (`:type`, `:type-short`, `:children`, optional `:vias`)
  - `:production` (`:name`, `:ns`, `:type`, `:source`, `:cycle?`, `:seen?`, optional `:unit`, `:via`/`:vias`, `:matches`, `:bridge?`, `:outputs`, `:children`)
  - `:message` (`:text`)

## REPL bootstrap, refresh, and session swap

Start and register the server in your REPL:

```clojure
(require '[clara.explorer.server.serve :as server]
         '[clara.explorer.server.editor.client :as client])

(def explorer-system
  (server/start! {:session my-session :port 9999}))
(client/register! explorer-system) ; optional — falls back to most recently started server
```

| What changed | Action |
| --- | --- |
| Rule source on disk / annotations | Run **refresh** (no-op in `bb` mode; re-persist artifacts instead) |
| Rules re-evaluated in the REPL | Rebuild session (e.g. `(def s2 (mk-session …))`), then run **swap session** with `{:session s2}` |
| `clara.explorer.server.*` source edited | `(require 'clara.explorer.server.editor.client :reload)` or restart REPL |

**Caveat:** Swapping with only `{:session s2}` re-derives annotations from rule
`:props` alone, dropping any sidecar/`:enrichment` annotations configured at
startup. Call `server/swap-session!` with the full `:annotations` opts (or
restart the server) to retain them.

## Testing model

Source structure, positioning, and source-root behavior are pinned once in the
shared Clojure corpus (`explorer/test-resources/clara/explorer/server/editor/corpus.edn`)
and run on both the JVM and babashka. Editor suites test only the thin adapter,
transport, and UX layers across three tiers:

| Tier | Scope | Network / JVM | CI |
| --- | --- | --- | --- |
| 1 | Pure unit (stubbed editor deps) | no | yes |
| 2 | Real editor modules + mocked nREPL + real `bb` smoke | `bb` only | yes |
| 3 | Live nREPL integration | yes | deferred |
