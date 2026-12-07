# Editor integrations

Two editor clients speak the same EDN contract to the explorer: `navigate`
(jump to producer/consumer), `fact-type-provenance` (an expandable
upstream/downstream reference tree), `navigation-context` (cursor/source
structure), `production-position` (opening form positioning in live buffer
text), and `locate-production` (source-root walking + `ns`-form validation +
positioning). Each has its own `Makefile`, which is the authoritative source
for its quality commands.

| Directory | Editor         | Language   | Tests                                  |
| --------- | -------------- | ---------- | -------------------------------------- |
| `emacs/`  | Emacs + CIDER  | Emacs Lisp | `make test` (see the tier split below) |
| `neovim/` | Neovim+Conjure | Lua        | `make test`                            |

The shared Clojure-side contract lives under
`explorer/src/clara/explorer/server/editor/` (`navigate.clj`, `parse.clj`,
`inspect.clj`, `locate.clj`, and `schema.clj` — all bb-loaded and tested on
both JVM and babashka via `make test` and `make test-editor-bb`). Neither
client needs a REPL when the transport is babashka: both shell out to
`bin/editor-client.bb` (using stdin for `--navigation-context`,
`--production-position`, and `--locate-production`, and arguments for artifact
navigation / `--provenance` / `--list-units`) and send the `:ns-form` returned
by `--navigation-context` for static token resolution
(`clara.explorer.server.editor.ns-form`). A connected REPL stays primary — the editor
resolves the token first and the backend ignores `:ns-form` when it is already
qualified — and a transport forced to `nrepl` refuses offline instead of
silently switching. See
[`docs/explorer-editor-navigation.md`](../docs/explorer-editor-navigation.md#offline-navigation-no-repl)
for the resolution order and its support levels.

The editor resolve-form template is a single source of truth at
`explorer/resources/clara/explorer/server/editor/resolve-form.clj`, symlinked beside
each editor transport. Never hand-edit a symlinked copy; edit the resource and
keep every copy byte-identical (a JVM sync test enforces this).

## Emacs (`emacs/`)

```bash
cd editor/emacs
make test          # auto-tier: eldev (Tier 2) when installed, else Tier 1
make test-tier1    # Tier 1 — plain `emacs -Q --batch`, stubbed cider/parseedn
make check-elisp   # byte-compile against stubbed APIs (also `make lint`)
```

**Tier split — do not report only `make test`.** `make test` selects the Eldev
Tier 2 when `eldev` is on `PATH` (real `cider`/`parseedn`/`clojure-mode`). CI
and machines without `eldev` fall back to Tier 1, which stubs those deps. Both
tiers must be green:

```bash
make test        # Tier 2 (or Tier 1 fallback)
make test-tier1  # Tier 1 explicitly — the CI/no-eldev path
make check-elisp # byte-compile
```

The Tier 1 stubs live in `test/test-helper.el`. The `(autoload …)` forms there
make symbols `fboundp` without loading the real library, so stub guards use
`test-helper--real-fn-p` (checks for a non-autoload function), not bare
`fboundp`.

## Neovim (`neovim/`)

```bash
cd editor/neovim
make test          # headless plenary suite (all spec files)
make format-check  # stylua
make lint          # selene
make check         # format-check + lint + test
```

`stylua`/`selene` are required for `format-check`/`lint`; if they are not
installed, say so rather than skipping silently.

## Working on the shared resolve form

The editor resolve form is generated as a string by
`clara.explorer.server.editor.tokens/editor-token-resolve-form`, which slurps the
resource `clara/explorer/server/editor/resolve-form.clj`. The Emacs/Neovim copies
are repo-relative symlinks into `explorer/resources/...`. A package/plugin build
must materialize the symlinked file into the package-local directory before
release.

## Babashka sandbox note

The pure/filesystem source flags in `bin/editor-client.bb` (`--navigation-context`,
`--production-position`, `--locate-production`) exit **before** loading
`bin/bootstrap.bb`, so they need no `add-deps` and no writes under `$HOME`.
The artifact-reading entry points (unflagged navigate, `--provenance`,
`--list-units`), `test/bin/bb-shared-smoke-test.bb`, and `test/bin/editor-bb-test.bb`
load `bin/bootstrap.bb`, which calls `babashka.deps/add-deps` to put the
`prismatic/schema` version from `explorer/deps.edn` on the classpath and records
the resolved basis under the tools.deps cache (`~/.clojure/.cpcache`). In a
sandbox that denies writes there, those commands fail with
`java.io.IOException: Operation not permitted` from `add-deps`. That is an
environment restriction, not a code defect.

A `BABASHKA_CLASSPATH` override does **not** help: `bootstrap.bb` calls
`add-deps` unconditionally, so the classpath never gets a chance to matter.
Point the tools.deps cache at a writable directory instead and rerun the same
command:

```bash
cd explorer
mkdir -p target/cljconf
CLJ_CONFIG="$PWD/target/cljconf" make bb-smoke-test
```

`CLJ_CONFIG` is what `add-deps` honours, so resolution needs no write access
under `$HOME` (the maven artifacts still come from the local `~/.m2`, or the
network on a cold cache). Report the workaround rather than treating the smoke
test as a failure.
