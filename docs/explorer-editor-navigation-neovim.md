# Editor Navigation — Neovim (Conjure)

The Neovim client for the shared editor-navigation feature. See
[Editor Navigation (shared)](./explorer-editor-navigation.md) for the contract,
REPL bootstrap, fact-type resolution, jump semantics, and refresh/swap
workflow — those are identical across editors. This page is the
Neovim-specific surface: install, requirements, and testing.

The client is `editor/neovim/` (a clean Lua plugin).

## Commands

| Command                             | Action                                                                |
| ----------------------------------- | --------------------------------------------------------------------- |
| `:ClaraExplorerNavigateProducer`    | jump from an **LHS** fact type to the production that inserts it       |
| `:ClaraExplorerNavigateConsumer`    | jump from an **RHS** fact type to the downstream productions (or the global consumers when outside a rule) |
| `:ClaraExplorerShowProducerProvenance` | open the upstream provenance tree for the fact type at point        |
| `:ClaraExplorerShowConsumerProvenance` | open the downstream provenance tree for the fact type at point      |
| `:ClaraExplorerRefresh`             | re-derive annotations and re-warm the analysis                        |
| `:ClaraExplorerSwapSession`         | swap in a rebuilt session (`!` re-prompts)                            |
| `:ClaraExplorerToggleTransport`     | toggle between the nREPL and babashka transports                      |
| `:ClaraExplorerTransportStatus`     | open the effective + configured transport (and the explorer-server probe) in a scratch buffer |
| `:ClaraExplorerLastError`           | open the full last nREPL error (stack trace + code) in a scratch buffer |
| `:ClaraExplorerSelectUnit`          | re-prompt for the babashka transport's registry unit                  |
| `:ClaraExplorerToggleDebug`         | toggle debug logging for the nREPL transport                          |
| `:ClaraExplorerDebugLog`            | open the debug log in a scratch buffer                                |

Direct jump when exactly one candidate; `vim.ui.select` picker when more than
one (delegates to Telescope/snacks/fzf-lua if you have a `ui-select`
integration configured).

### Fact type provenance

The shared contract (see
[Fact type provenance (shared)](./explorer-editor-navigation.md#fact-type-provenance-shared))
is rendered by `lua/clara-explorer/provenance.lua`:
`:ClaraExplorerShowProducerProvenance` and `:ClaraExplorerShowConsumerProvenance`
open a tree in a regular split, and `<Tab>` expands one more production level
with a fresh backend call. Both directions accept a cursor inside a `defquery`.

The view is thin. It gathers the cursor context, builds the operation input,
calls `client/fact-type-provenance` (nREPL) or `--provenance` (bb), caches the
children it is given, and renders the contract's fields — `:type-short`,
`:matches[].short`, and `:bridge?` all arrive from the backend, so no fact-type
name is shortened in Lua.

**Keys** (buffer-local, each also on a `<Plug>` target so it can be rebound):

| Key | `<Plug>` | Action |
| --- | --- | --- |
| `<Tab>` | `<Plug>(ClaraExplorerProvenanceToggle)` | expand / collapse a production row |
| `<CR>` | `<Plug>(ClaraExplorerProvenanceVisit)` | jump to the production on the row |
| `R` | `<Plug>(ClaraExplorerProvenanceRefresh)` | re-run the root call, re-resolving the transport |
| `q` | `<Plug>(ClaraExplorerProvenanceClose)` | close the view (its buffer is wiped, so cached expansions are discarded) |

`<Plug>` is the
customization point. A row whose node is gone asks for `R`, a cached error row
retries on `<Tab>`, and an error response becomes a `:message` row instead of
breaking the buffer.

**Settings**:

- **`g:clara_explorer_provenance_depth`** — `0` (default: the root's immediate
  production layer), a non-negative integer, or `"full"` (sent as `:depth
  :full`, bounded by the backend's `:cycle?` / `:seen?`). Anything else is
  reported once and treated as `0`.
- **`g:clara_explorer_production_macros`** — table of unqualified macro name →
  `"rule"` or `"query"`, default `{ defrule = "rule", defquery = "query" }`.
  Setting it **replaces** the defaults. It is sent as `:production-macros`
  request data to the shared Clojure operations (`navigation-context`,
  `production-position`, `locate-production`). Each listed macro must take the
  production name as its first argument, after any metadata. Only actual
  production definitions match; a miss leaves windows, cursor, and jump history
  untouched.
- **`g:clara_explorer_source_roots`** — directories that hold checkouts, used
  by the jump when the REPL cannot answer and no buffer visits the namespace.
  Unset means the parent of the REPL's project directory (`user.dir` from the
  JVM, falling back to the origin buffer's project root). A list replaces that.
  The `ns` form of a candidate decides whether it is used, so a compiled
  `.cljc` copy is rejected.
- **`g:clara_explorer_source_roots_skip_directories`** — directory names the
  source-root walk never enters; default `{ "node_modules", "target", "out" }`
  (dot-directories are always skipped). A list replaces the defaults; an empty
  list skips nothing else. Candidates come in root order, then shallowest
  first, then by path.

The `:depth` setting, the macros, and the source roots are read per call, so a
change applies without reloading the plugin. `:ClaraExplorerRefresh` drops the
cached REPL project directory.

**Jumping from the view.** `<CR>` locates before it displays anything, in the
same order as Emacs: the loaded var's `:file` from the REPL (which reaches a
namespace loaded from a checkout that is not on the classpath), then an open
buffer whose own `ns` form names the namespace, then the source roots through
the shared Clojure `locate-production` operation (which validates the file's
top-level `ns` form and returns `{file, line, column}` in one call). For any
already-loaded buffer, REPL-located file, or jar entry, `jump.show` resolves
the opening `(` through shared `production-position` against the authoritative
displayed text (unsaved edits win over disk) and converts its 1-based code-point
column to Neovim's byte column via `conjure.column_to_byte_col` (`byteidxcomp`).
A file that already has a buffer is shown as that buffer, not re-edited, so
unsaved changes are kept. Without a Conjure connection the REPL step is skipped
rather than waited on. A located path that cannot actually be opened — a
relative path, a missing file, an unreadable one, or a `jar:` URL Neovim cannot
show — is refused before anything moves. A production inside a jar is opened
through Neovim's zip plugin (`zipfile://…::entry`, or the older
`zipfile:…::entry` form on older versions); ordinary filesystem and source-root
jumps do not depend on it. The window already showing the file wins, else the
previous window, so the provenance split stays in place. A failed jump (whether
unlocated or missing production form) changes no window, moves no cursor,
pushes no jump-list entry, and names the remedy. Every REPL request made from
the view runs with the origin buffer current (`nvim_buf_call`), the Lua
counterpart of Emacs's `clara-explorer--call-with-repl`: Conjure resolves its
client from the current buffer, and a `nofile` view is not a Clojure buffer.

## Requirements

- **Neovim 0.10+** (developed and tested on 0.12; uses `vim.system` and `vim.ui.select`).
- **`bb` (babashka)** on `PATH` — for offline navigation and shared source
  operations when no explorer nREPL server is connected.
- **`conjure`** — optional; required for the nREPL transport (`eval-str`,
  `def-str`, live token resolution).

No Clojure tree-sitter parser (`nvim-treesitter`) is required: source structure,
production positioning, and source-root lookup all run in shared Clojure.

Conjure is a consumer-facing Neovim plugin, installed via lazy.nvim /
AstroNvim — not mise/brew.

## Babashka transport (offline artifacts)

Navigation queries default to the `"auto"` transport: nREPL
(`client/navigate` over Conjure) when the connected session has a running
explorer system, otherwise the babashka transport (shelling out to
`bb editor-client.bb` over the persisted artifact set — no Clara session is
loaded and no Jetty server is started on the repl). Set
`vim.g.clara_explorer_transport = "bb"` (or `"nrepl"`) to force one, or
toggle it with `:ClaraExplorerToggleTransport`.

**No Conjure session is required in bb mode.** Every command gates on
`conjure.require_transport`: bb reads persisted artifacts and runs with no
session, `auto` resolves to bb without probing (a probe needs a session, and
Conjure silently drops an eval without one), and a forced `"nrepl"` transport
refuses with a clear message. With a session, the token is resolved over
Conjure first; without one it is sent raw together with `:ns-form` (the
buffer's `ns` form text), and the backend resolves it — see
[Offline navigation](./explorer-editor-navigation.md#offline-navigation-no-repl).

- **`g:clara_explorer_transport`** — `"auto"` (default), `"nrepl"`, or `"bb"`.
- **`g:clara_explorer_registry_root`** — the registry root (the `rules-annos/`
  tree). When unset, `CLARA_RULES_EXPLORER_REGISTRY` is read from the
  environment.
- **`g:clara_explorer_bb_script`** — path to `editor-client.bb`. When unset,
  the `editor-client.bb` symlink shipped beside `conjure.lua` is used (the
  plugin build step must materialize that repo-relative symlink into the
  plugin-local directory before release).

With a connected session the bb transport still resolves aliased/`::` symbols
to fully-qualified form over `eval-str` before the query, exactly like the
nREPL transport; offline it sends the raw token with `:ns-form` instead.
`:ClaraExplorerSelectUnit` prompts for the single-unit registry selection and
caches it; `:ClaraExplorerRefresh` and `:ClaraExplorerSwapSession` are no-ops
in bb mode (re-persist the artifacts to pick up changes).

## Development dependencies

`make format` and `make lint` need two dev-only Lua tools (end users do **not**
need them):

- **`stylua`** — Lua formatter.
- **`selene`** — Lua linter (`std = "neovim"`).

The project manages them with **mise** — `cd editor/neovim && mise install`
reads `editor/neovim/.mise.toml` (`stylua` + `aqua:Kampfkarren/selene`) and
installs pinned copies. If you don't use mise, bring your own `stylua` and
`selene` on `PATH` instead (e.g. `brew install stylua selene`); the Makefile
just invokes `stylua`/`selene`. The selene `neovim` std is vendored as
`editor/neovim/neovim.yml` (selene does not bundle it) — no download needed.

## Install (lazy.nvim / AstroNvim)

The plugin is loaded from a local checkout located via the
`CLARA_RULES_EXPLORER_HOME` environment variable (the repo root). The spec derives
the plugin directory as `$CLARA_RULES_EXPLORER_HOME/editor/neovim`. If the variable
is unset, the plugin is skipped and a warning is emitted — no hard failure.
The variable is read once at Neovim startup; change it and restart.

```sh
# per machine — the repo root of your clara-rules-explorer checkout
export CLARA_RULES_EXPLORER_HOME="$HOME/Projects/clara-rules-explorer"
```

```lua
-- ~/.config/nvim/lua/plugins/clara-explorer.lua
local plugins = {
  "Olical/conjure",
}

local clara_root = vim.env.CLARA_RULES_EXPLORER_HOME
if clara_root then
  plugins[#plugins + 1] = {
    dir = clara_root .. "/editor/neovim",
    init = function()
      -- Map keys strictly in Clojure buffers so they don't clash elsewhere
      vim.api.nvim_create_autocmd("FileType", {
        pattern = "clojure",
        callback = function(args)
          -- Note: gp and gc are standard Vim bindings (paste/comment). 
          -- If you use those, consider changing these to <localleader> mappings like ",gp".
          vim.keymap.set("n", "gp", "<Cmd>ClaraExplorerNavigateProducer<CR>", { buffer = args.buf, desc = "Navigate to Producer (Clara)" })
          vim.keymap.set("n", "gc", "<Cmd>ClaraExplorerNavigateConsumer<CR>", { buffer = args.buf, desc = "Navigate to Consumer (Clara)" })
        end,
      })
    end
  }
else
  vim.notify("CLARA_RULES_EXPLORER_HOME is not set — clara-explorer not loaded", vim.log.levels.WARN)
end

return plugins
```

AstroNvim users add the same spec to their `lua/plugins/` directory; the
plugin loads automatically and registers the four user commands. The plugin
does not hard-code any machine-specific paths, home directories, or ports —
the checkout location comes from `CLARA_RULES_EXPLORER_HOME`.

## Architecture

```
lua/clara-explorer/
├── init.lua       (commands, dispatcher, command guards, result handling)
├── edn.lua        (EDN subset reader — the only module that knows the wire format)
├── conjure.lua    (nREPL/bb transports, cursor code-point adapters, shared source ops)
├── picker.lua     (vim.ui.select)
├── provenance.lua (the fact type provenance view: rendering, toggling, caching)
└── jump.lua       (locate → show: var metadata, open buffers, shared source-root/position)
```

- **`edn.lua`** is dependency-free and parses the closed response grammars
  (`NavigateResponse`, `NavigationContextResponse`, `ProductionPositionResponse`,
  `LocateProductionResponse`, and the provenance node tree) into plain Lua
  tables (keyword keys/values → strings, `nil` → absent key).
- **`conjure.lua`** owns both transports (Conjure nREPL with bounded `(str ...)`
  chunking + log redaction, and `vim.system` babashka with stdin for
  source-bearing operations), the production-macro config table, and Unicode
  code-point ↔ UTF-8 byte column conversion (`charidx(..., true)` /
  `byteidxcomp`).
- **`jump.lua`** is split into *locate* (REPL var metadata → open buffer →
  shared `locate-production` over source roots, no display) and *show*
  (shared `production-position` on authoritative buffer/file text → jump-list
  push, window choice, exact code-point cursor placement), so a failed jump
  leaves every window, cursor, and the jump list untouched.
- **`provenance.lua`** keeps its state buffer-local and keyed by the **full tree
  path** (alternating fact-type and production names), so the same production
  under two sibling fact types toggles independently.

## Testing

`make -C editor/neovim test` runs the plenary suite headless
(`nvim --headless --noplugin -u test/minimal_init.lua`). Source-structure,
production-positioning, and source-root walking semantics are tested once in
the shared Clojure corpus (`explorer/test-resources/clara/explorer/source_context/corpus.edn`)
and `source_locate_test.clj` on both JVM and babashka; the Neovim specs cover
the Lua adapter, transport, and UX layer:

| Tier | Scope                          | Files              | Deps                                        |
| ---- | ------------------------------ | ------------------ | ------------------------------------------- |
| 1    | pure-Lua unit                  | `edn_spec.lua`     | none                                        |
| 2    | real modules, mocked transport + real bb smoke | `transport_spec.lua`, `bb_transport_spec.lua`, `source_ops_spec.lua`, `jump_spec.lua`, `provenance_spec.lua` | stubbed `conjure.eval`/`vim.system`/`vim.ui.select`/`provenance.request`/`vim.cmd.edit` plus real `bb` integration tests; scratch fixtures under `target/` |
| 3    | live nREPL integration         | (future)           | headless `server` + a live Conjure nREPL    |

- `transport_spec.lua` asserts nREPL payload encoding, EDN decoding, 0/1/N
  dispatch, command guards, token resolution, error surfacing, and a smoke flow
  through shared `navigation-context`.
- `bb_transport_spec.lua` asserts transport selection (`auto`/`bb`/`nrepl`),
  registry-root and unit selection, `bb_eval` error handling, and offline
  navigate/provenance dispatch.
- `source_ops_spec.lua` asserts Unicode code-point ↔ byte cursor conversion
  (ASCII, tabs, CJK, astral, combining, ZWJ), whole-buffer unsaved snapshots,
  configured production macros, source chunking and redaction, stdin-only bb
  transport, and real `bb` integration tests (10K-line `--navigation-context` and
  `--production-position`, offline navigate/provenance smoke, and
  `--locate-production`).
- `jump_spec.lua` asserts locate order (REPL var metadata → open buffer →
  shared `locate-production` over source roots), origin project-root derivation,
  code-point cursor placement after multibyte text, unsaved-buffer precedence,
  pre-resolved position fast paths, `jar:` / `file:` URL handling, and zero UI
  side effects on miss (including real `bb` end-to-end tests).
- `provenance_spec.lua` asserts contract labels and markers (`via …` only when
  `:bridge?`, no Lua shortening), path-keyed sibling toggling, pre-expanded
  `:depth 1` responses, `<Tab>` request shapes (`:ancestors` minus self, no-ops
  for cycle/leaf/outputs-unknown rows, `:seen?` on-demand expansion), error rows
  at the root and on expansion (with retry), collapse/re-expand caching, stale
  rows, and `defquery` cursors.
- Tier 3 is reserved for a future `make test-integration`; not required for CI.

On an nREPL error the full stack trace is appended to the Conjure log buffer
(with `; (err) ` prefixes) and stored for `:ClaraExplorerLastError` (with
source-bearing requests redacted); `:ClaraExplorerTransportStatus` opens the
effective transport plus the explorer-server probe result in a scratch buffer.
Plain stderr output (e.g. the INFO logs `client/navigate` writes) is not
treated as a navigation error, so it cannot swallow the `value` message that
follows.

```bash
cd editor/neovim
make check   # format-check + lint + test (one-command gate)
make format  # stylua (apply)
make lint    # selene (std = "neovim")
make clean
```
