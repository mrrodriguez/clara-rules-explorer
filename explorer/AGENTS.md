# Explorer (`explorer/`) Agent Instructions

General repo layout, quality `Makefile` targets, temporary-file rules, and `CLARA_HOME` / gateless fork resolution live in [`../AGENTS.md`](../AGENTS.md). General Clojure style, docstrings, and interop conventions live in the `clojure-engineering` skill. This file covers only `explorer/`-specific rules and where to find deeper docs on demand.

## Workflow & Verification

- **Formatting:** Run `make format` after code changes (`make format-check` is a CI gate).
- **Fast feedback:** Prefer `clj-nrepl-eval` when a REPL is running (`clj-nrepl-eval --discover-ports`), or targeted `clojure -M:test -e "(require '[clojure.test :as t] '<ns>) (t/run-tests '<ns>)"` and `clojure -M:lint --lint <path>`, before running the full `Makefile` gates (`make test`, `make test-source-context-bb`, `make bb-smoke-test`, `make lint`, `make reflection-check`, `make format-check`).
- **Local `clara-rules` override:** Use `clj-local -M:...` in the terminal (CIDER detects `CLARA_HOME` via `.dir-locals.el`).

## Testing & Schemas

- **Schema validation (Prismatic Schema, not Malli):** Every test namespace exercising `s/defn` or `s/defschema` MUST install `(use-fixtures :once schema.test/validate-schemas)` (compose multiple `:once` fixtures in one form). `s/defn` does not validate at runtime without it, and there is no `schema.test/instrument`.
- **Assertions:** Prefer `(is (match? expected actual))` from `matcher-combinators.test` for partial nested data checks. Maps default to subset (`embeds`) matching and sequences to exact (`equals`) matching — only require `matcher-combinators.matchers` when you need non-default semantics.
- **Dynamic Clara sessions in tests:** `clara.rules/mk-session` takes sources followed by keyword option pairs (not a map). Because `defrule`/`defquery` are compile-time macros, pass plain production maps when generating rules/queries at runtime (see `test/clara/explorer/test/rules/perf_gen_helpers.clj`).

## Code & Interop Rules

- **Server state:** Consolidated into one `state-atom` per system instance (`clara.explorer.server.serve/ServerState` is the single source of truth). Do not add per-domain atoms; keep transitions pure and side effects outside `swap!`.
- **Reflection & babashka interop:** Always verify with `make reflection-check` (never rely on `dev/user.clj` or a single entry namespace, since `clojure.main` rebinds `*warn-on-reflection*` and bb-loaded namespaces are not all reachable from `server.api`).
  - Do not convert interop style to `Class/.method` wholesale: in `^{:clara-rules-explorer/bb-loaded true}` namespaces, `Class/.method` is ~5–6× slower than plain `(.method x)` on a hinted receiver. Keep plain calls on typed receivers in hot loops; use `Class/.method` only for one-off unhinted receivers.
  - Common reflection traps: coerce loop indices to `long` when calling overloaded methods; coerce `(char ...)` when comparing primitive `char` with untyped values; rebind hinted `this` inside `proxy-super`; hint `^java.io.Closeable` in `with-open` when an interface lacks `close`.
- **Schema-first docstrings:** Point to `s/defschema` vars (backticked, resolvable) instead of enumerating map keys in docstrings, and do not repeat a callee's internal mechanism in a caller's docstring.

## Reference Docs (read only when working in that area)

| Topic | Reference |
| --- | --- |
| Rule annotations, layer merging, callsites, type representation | [`docs/rule-annotations.md`](docs/rule-annotations.md) |
| Static analysis pipeline & passes | [`docs/analyze-pipeline-concepts.md`](docs/analyze-pipeline-concepts.md) |
| clj-kondo integration notes | [`docs/analyze-clj-kondo-notes.md`](docs/analyze-clj-kondo-notes.md) |
| Internal analysis models | [`docs/internal-analysis-models.md`](docs/internal-analysis-models.md) |
| Persisted artifacts & on-disk layout | [`docs/persisted-artifacts.md`](docs/persisted-artifacts.md) |
| Multi-unit registry architecture | [`docs/registry-architecture.md`](docs/registry-architecture.md) |
| HTTP graph API contract | [`../docs/explorer-graph-api.md`](../docs/explorer-graph-api.md) |
| Shared editor navigation (bb / nREPL / source-context) | [`../docs/explorer-editor-navigation.md`](../docs/explorer-editor-navigation.md) and [`../editor/AGENTS.md`](../editor/AGENTS.md) |
| Server lifecycle & `ServerState` schema | `src/clara/explorer/server/serve.clj` |
