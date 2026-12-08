# Editor Navigation — Neovim (Conjure)

Neovim client (`editor/neovim/`) for [Editor Navigation (shared)](./explorer-editor-navigation.md).
See the shared doc for architecture, transport/offline resolution, jump
semantics, fact-type provenance, and REPL bootstrap/swap workflows.

## Commands

| Command | Action |
| --- | --- |
| `:ClaraExplorerNavigateProducer` | Jump from an LHS fact type to its producer(s) |
| `:ClaraExplorerNavigateConsumer` | Jump from an RHS fact type (or outside a rule) to its consumer(s) |
| `:ClaraExplorerShowProducerProvenance` | Open the upstream provenance tree for the fact type at cursor |
| `:ClaraExplorerShowConsumerProvenance` | Open the downstream provenance tree for the fact type at cursor |
| `:ClaraExplorerRefresh` | Re-derive annotations and re-warm analysis (nREPL mode) |
| `:ClaraExplorerSwapSession` | Hot-swap a rebuilt session (`!` re-prompts; nREPL mode) |
| `:ClaraExplorerToggleTransport` | Toggle between `nrepl` and `bb` transports |
| `:ClaraExplorerTransportStatus` | Show effective/configured transport and server probe in a scratch buffer |
| `:ClaraExplorerSelectUnit` | Re-prompt for the babashka registry unit selection |
| `:ClaraExplorerLastError` | Open the last redacted nREPL error in a scratch buffer |
| `:ClaraExplorerToggleDebug` | Toggle transport debug logging |
| `:ClaraExplorerDebugLog` | Open the debug log in a scratch buffer |

Single-target navigation jumps immediately; multiple targets open
`vim.ui.select` (delegating to Telescope, snacks, or fzf-lua if configured).

## Provenance view

Opens in a regular split. All keys are buffer-local and backed by `<Plug>`
mappings for rebinding:

| Key | `<Plug>` | Action |
| --- | --- | --- |
| `<Tab>` | `<Plug>(ClaraExplorerProvenanceToggle)` | Expand or collapse a production row |
| `<CR>` | `<Plug>(ClaraExplorerProvenanceVisit)` | Jump to the production (preserves the provenance split) |
| `R` | `<Plug>(ClaraExplorerProvenanceRefresh)` | Re-run the root query and re-resolve transport |
| `q` | `<Plug>(ClaraExplorerProvenanceClose)` | Close and wipe the view buffer |

- Failed expansions render inline as message rows and retry on `<Tab>`.
- `<CR>` prefers an existing window showing the target file (or the previous
  window so the split stays open), keeps unsaved buffers intact, opens jar
  entries via Neovim's zip plugin, and leaves windows/cursor/jump list untouched
  on failure.

## Configuration

All globals are read per call (no reload required):

| Variable | Default | Purpose |
| --- | --- | --- |
| `g:clara_explorer_transport` | `"auto"` | `"auto"`, `"nrepl"`, or `"bb"` |
| `g:clara_explorer_registry_root` | `$CLARA_RULES_EXPLORER_REGISTRY` | Persisted artifact registry root for `bb` mode |
| `g:clara_explorer_bb_script` | bundled `editor-client.bb` | Path override for the babashka client script |
| `g:clara_explorer_provenance_depth` | `0` | Initial expansion depth (`0`, positive int, or `"full"`) |
| `g:clara_explorer_production_macros` | `{ defrule = "rule", defquery = "query" }` | Unqualified macro name → `"rule"` / `"query"` (replaces defaults) |
| `g:clara_explorer_source_roots` | parent of project root | List of checkout directories searched on fallback jumps (replaces default) |
| `g:clara_explorer_source_roots_skip_directories` | `{ "node_modules", "target", "out" }` | Directory names skipped during source-root lookup (dot-dirs always skipped) |

`:ClaraExplorerRefresh` clears the cached REPL project directory. In `bb` mode,
`:ClaraExplorerRefresh` and `:ClaraExplorerSwapSession` are no-ops.

## Requirements & install

- **Neovim 0.10+** (tested on 0.12).
- **`bb` (babashka)** on `PATH` for offline mode and shared source operations.
- **`conjure`** (optional) for live nREPL transport and native `def-str` jumps.
- **No Clojure tree-sitter parser required** — source parsing runs in shared Clojure.

Set `CLARA_RULES_EXPLORER_HOME` to your checkout root and load via lazy.nvim /
AstroNvim:

```sh
export CLARA_RULES_EXPLORER_HOME="$HOME/Projects/clara-rules-explorer"
```

```lua
-- ~/.config/nvim/lua/plugins/clara-explorer.lua
local plugins = { "Olical/conjure" }

local clara_root = vim.env.CLARA_RULES_EXPLORER_HOME
if clara_root then
  plugins[#plugins + 1] = {
    dir = clara_root .. "/editor/neovim",
    init = function()
      vim.api.nvim_create_autocmd("FileType", {
        pattern = "clojure",
        callback = function(args)
          -- Note: gp/gc shadow standard Vim bindings; consider <localleader>gp / <localleader>gc.
          vim.keymap.set("n", "gp", "<Cmd>ClaraExplorerNavigateProducer<CR>", { buffer = args.buf, desc = "Navigate to Producer (Clara)" })
          vim.keymap.set("n", "gc", "<Cmd>ClaraExplorerNavigateConsumer<CR>", { buffer = args.buf, desc = "Navigate to Consumer (Clara)" })
        end,
      })
    end,
  }
end

return plugins
```

## Plugin layout

```text
editor/neovim/lua/clara-explorer/
├── init.lua       (user commands, guards, result dispatch)
├── conjure.lua    (nREPL & bb transports, cursor adapters, shared source-op calls)
├── edn.lua        (dependency-free EDN subset decoder for backend responses)
├── picker.lua     (vim.ui.select target picker)
├── provenance.lua (provenance split: rendering, path-keyed toggling, caching)
└── jump.lua       (atomic locate → show, jar/buffer handling, jump history)
```

## Testing & troubleshooting

Source-structure, positioning, and source-root semantics are tested once in the
shared Clojure corpus (`explorer/test-resources/clara/explorer/server/editor/corpus.edn`)
and `locate_test.clj`. The Neovim suite tests the Lua adapter, transport, and UX
layers:

```bash
cd editor/neovim
make check   # stylua format-check + selene lint + headless plenary suite
make format  # apply stylua formatting
make lint    # selene (std = "neovim", vendored in neovim.yml)
make test    # plenary suite only
```

| Tier | Spec files | Scope |
| --- | --- | --- |
| 1 | `edn_spec.lua` | Pure Lua EDN decoding |
| 2 | `transport_spec.lua`, `bb_transport_spec.lua`, `source_ops_spec.lua`, `jump_spec.lua`, `provenance_spec.lua` | Transport wiring, cursor conversion, jump UX, provenance view, and real `bb` smoke tests |
| 3 | *(deferred)* | Live nREPL integration |

Dev-only formatting/linting uses `stylua` and `selene` (managed via `mise install`
from `editor/neovim/.mise.toml`, or installed directly on `PATH`).

For runtime issues, inspect `:ClaraExplorerTransportStatus`,
`:ClaraExplorerLastError`, or enable `:ClaraExplorerToggleDebug` and open
`:ClaraExplorerDebugLog`.
