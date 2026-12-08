# Editor Navigation — Emacs (CIDER)

Emacs client (`editor/emacs/clara-explorer.el`) for
[Editor Navigation (shared)](./explorer-editor-navigation.md). See the shared
doc for architecture, transport/offline resolution, jump semantics, fact-type
provenance, and REPL bootstrap/swap workflows.

## Commands

| Command | Action |
| --- | --- |
| `clara-explorer-navigate-producer` | Jump from an LHS fact type to its producer(s) |
| `clara-explorer-navigate-consumer` | Jump from an RHS fact type (or outside a rule) to its consumer(s) |
| `clara-explorer-show-producer-provenance` | Open the upstream provenance tree in a side window |
| `clara-explorer-show-consumer-provenance` | Open the downstream provenance tree in a side window |
| `clara-explorer-refresh` | Re-derive annotations and re-warm analysis (nREPL mode) |
| `clara-explorer-swap-session` | Hot-swap a rebuilt session (`C-u` re-prompts; nREPL mode) |
| `clara-explorer-toggle-transport` | Toggle between `nrepl` and `bb` transports |
| `clara-explorer-transport-status` | Report effective and configured transport |
| `clara-explorer-select-unit` | Re-prompt for the babashka registry unit selection |

## Install

- **Quick try:** open `editor/emacs/clara-explorer.el`, run `M-x eval-buffer`,
  and invoke the commands via `M-x`.
- **Spacemacs layer** (live from checkout, or copy/symlink `editor/spacemacs/clara-explorer` into `~/.spacemacs.d/layers/`):

```elisp
;; ~/.spacemacs
(add-to-list 'dotspacemacs-configuration-layer-path
             "~/src/clara-rules-explorer/editor/spacemacs/")

;; inside dotspacemacs-configuration-layers
'((clara-explorer :variables clara-explorer-root "~/src/clara-rules-explorer"))
```

- **Plain Emacs (`use-package` or tarball via `make -C editor/emacs package`):**

```elisp
(use-package clara-explorer
  :load-path "~/src/clara-rules-explorer/editor/emacs"
  :commands (clara-explorer-navigate-producer
             clara-explorer-navigate-consumer
             clara-explorer-show-producer-provenance
             clara-explorer-show-consumer-provenance
             clara-explorer-refresh
             clara-explorer-swap-session
             clara-explorer-toggle-transport
             clara-explorer-transport-status
             clara-explorer-select-unit))
```

Requires `cider`, `parseedn`, and `clojure-mode` for the package/nREPL path, and
`bb` on `PATH` for offline mode and shared source operations.

## Provenance view

Rendered in a built-in `tabulated-list-mode` side window (no extra packages):

| Key | Action |
| --- | --- |
| `TAB` / `<tab>` | Expand or collapse the production on the row |
| `RET` / `<return>` | Jump to the production (reuses a window showing the file, else other window) |
| `g` / `M-x revert-buffer` | Refresh from root and re-resolve transport |
| `q` | Bury the view (buffer and cached expansions survive) |

- Only `TAB`/`RET` are bound in the mode map (`g`/`q` inherit from `special-mode`,
  so setups shadowing `g` like Evil can bind `clara-explorer-provenance-refresh`).
- Files opened outside the REPL's project are pinned to the view's REPL session
  so `cider-eval-buffer` works without manual sesman linking.
- Backend/transport errors render as inline message rows; failed `RET` jumps
  report the remedy without moving point, changing windows, or pushing history.

## Configuration

| Variable (`defcustom`) | Default | Purpose |
| --- | --- | --- |
| `clara-explorer-transport` | `'auto` | `'auto`, `'nrepl`, or `'bb'` |
| `clara-explorer-registry-root` | `$CLARA_RULES_EXPLORER_REGISTRY` | Persisted artifact registry root for `bb` mode |
| `clara-explorer-provenance-depth` | `0` | Initial expansion depth (`0`, int, or `'full`) |
| `clara-explorer-provenance-window-params` | `nil` | `display-buffer-in-side-window` parameters |
| `clara-explorer-production-macros` | `'(("defrule" . rule) ("defquery" . query))` | Unqualified macro name → `rule`/`query` (replaces defaults) |
| `clara-explorer-source-roots` | `nil` (parent of project root) | List of checkout directories for fallback jumps (replaces default) |
| `clara-explorer-source-roots-skip-directories` | `'("node_modules" "target" "out")` | Directory names skipped during source-root lookup |
| `clara-explorer-debug` | `nil` | Verbose navigation logging to `*Messages*` |

Example custom macro and source-root config:

```elisp
(setq clara-explorer-production-macros
      '(("defrule" . rule)
        ("defquery" . query)
        ("rule" . rule)))

(setq clara-explorer-source-roots
      '("~/src/team-a/" "~/src/team-b/"))
```

In `bb` mode, `clara-explorer-refresh` and `clara-explorer-swap-session` are
no-ops.

## Jump history & debugging

Every jump pushes the origin onto both the **evil** (`C-o` / `C-i`) and **xref**
(`M-.` / `M-*`) jump lists before moving.

For troubleshooting:
- Set `(setq clara-explorer-debug t)` and inspect `*Messages*` (a `fallback:`
  entry indicates a non-var / offline jump path).
- Check `M-x clara-explorer-transport-status` and `*nrepl-messages*` for nREPL
  errors (source-bearing payloads are redacted).

## Testing

```bash
cd editor/emacs
make test-tier1   # Tier 1: plain emacs -Q --batch (stubbed deps; CI path)
make test         # Tier 2: Eldev with real cider/parseedn/clojure-mode (or Tier 1 fallback)
make check-elisp  # byte-compile check
```

| Tier | Command | Deps |
| --- | --- | --- |
| 1 — stubbed unit | `make test-tier1` | Stubbed `cider`/`parseedn`/`clojure-mode` (`test/test-helper.el`) |
| 2 — real-deps unit + `bb` smoke | `eldev test` / `make test` | Real `cider`/`parseedn`/`clojure-mode` via Eldev + `bb` |
| 3 — live nREPL | *(deferred)* | Running `clara.explorer.server.main` + `cider-connect-clj` |
