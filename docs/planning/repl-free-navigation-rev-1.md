# Review 1: REPL-free navigation (`repl-free-nav`)

Review of the `repl-free-nav` branch against
[`repl-free-navigation-plan.md`](./repl-free-navigation-plan.md),
[`repl-free-navigation-progress.md`](./repl-free-navigation-progress.md), and the
project's Clojure engineering standards.

---

## 1. Functional Bugs & Behavioral Gaps

### 1.1 Alias-qualified record constructors (`alias/->Foo`, `alias/map->Foo`) fail over `bb` and `->static-runtime`

`clara.explorer.server.ns-form/resolve-token-candidates` resolves `"ab/->Document"` in
isolation (`explorer/test/clara/explorer/server/ns_form_test.clj:148-150`), **but
`->static-runtime` short-circuits before consulting static candidates** on both
`bb-runtime` and `raw-runtime`:

- In `explorer/bin/editor-client.bb:169`, `bb-resolve-token` runs
  `tokens/record-ctor-class-symbol` on `'laf/map->AllGivenDocuments`, turning the
  unexpanded alias into `"laf.AllGivenDocuments"`.
- In `explorer/src/clara/explorer/server/ns_form.clj:329-330`, `resolved-answer?`
  treats any symbol containing a dot (`"laf.AllGivenDocuments"` on `bb-runtime`) or a
  namespace (`"laf/map->AllGivenDocuments"` on `raw-runtime`) as **already resolved**
  (`true`), so `:resolve-token` returns the unexpanded form without consulting
  `candidates`.
- In `explorer/bin/editor-client.bb:173-178`, `bb-token->fq-sym` also returns
  `'laf/map->AllGivenDocuments` because `(namespace form)` is truthy, causing
  `(or ((:token->fq-sym base-runtime) ...) ...)` in
  `explorer/src/clara/explorer/server/ns_form.clj:361-364` to short-circuit as well.
- Meanwhile, the JVM unloaded-namespace path
  (`explorer/src/clara/explorer/server/client.clj:189`) returns
  `"symbol[laf/map->AllGivenDocuments]"`, which `resolved-answer?` rejects (`false`),
  so the JVM resolves it while `bb` fails with
  `{:error "no fact type found under cursor..."}` — breaking bb/JVM parity, global
  `navigate`, and cursor-root provenance (verified against `bin/editor-client.bb` with
  `laf/map->AllGivenDocuments` from
  `explorer/test/clara/explorer/test/rules/loan_doc_rules.clj:109`).

### 1.2 `:resolve-token-candidates` violates N3 ("base answer wins; static is not consulted")

In `explorer/src/clara/explorer/server/ns_form.clj:353-359`:

```clojure
(let [base ((:resolve-token base-runtime) caller-ns-sym token)
      static (into [] (map :token) (candidates caller-ns-sym token))]
  (if (resolved-answer? base)
    (into [base] static)
    static))
```

When `(resolved-answer? base)` is `true` (e.g. a connected REPL or live JVM resolution):

1. `(candidates ...)` still runs eagerly — including creating and removing temporary
   sentinel namespaces if `token` still contains `::`.
2. `(into [base] static)` unions static candidates with `base` on scoped `:rhs` queries
   (`explorer/src/clara/explorer/server/navigate.clj:48-50`), contradicting the
   `->static-runtime` docstring (`ns_form.clj:337-338`),
   `repl-free-navigation-progress.md:128-130`, and test `N3` (which only passed in
   `explorer/test/clara/explorer/server/static_resolution_test.clj:132-138` because it
   tested `navigate-global` on `:lhs` rather than `navigate-rhs`).

### 1.3 `:refer :all` / `:use` drops `:exclude` and mishandles `:rename`

- **`:exclude` discarded:** `clara.explorer.ns-form-reader` records
  `{:ns :exclude :rename}` (`explorer/src/clara/explorer/ns_form_reader.clj:150-152`),
  but `->resolution-model` (`explorer/src/clara/explorer/server/ns_form.clj:151`)
  reduces `:refer-all` to `(mapv :ns (:refer-all model))`. Consequently,
  `(:require [ref.one :refer :all :exclude [->Widget]] [ref.two :refer :all])` still
  resolves `->Widget` to `ref.one.Widget` first.
- **`:rename` leaks original name & alters precedence:** Folding `:refer :all`
  `:rename` into `:refers` (`ns_form.clj:141-150`) (a) leaves the target namespace in
  `:refer-all` for the unrenamed original symbol, and (b) places `:refer :all :rename`
  ahead of the current namespace in `->ctor-candidate-pairs` (`ns_form.clj:230-235`),
  contrary to Decision §1.2 ("alias, explicit `:refer`, current ns, then each
  `:refer :all`").

### 1.4 Callsite-linked constructors & Java constructor syntax gaps

- **Non-`->`/`map->` callsite constructors:** `->symbol-candidates`
  (`explorer/src/clara/explorer/server/ns_form.clj:263-269`) restricts constructor
  lookup to symbols prefixed with `->` or `map->`. Custom `:fact-constructors` /
  dynamic builders (e.g. `build-compliance-via-metadata` in
  `explorer/test/clara/explorer/test/rules/loan_doc_rules.clj:79` or
  `acme.facts/make-fact` in
  `explorer/test/clara/explorer/annotations_merge_test.clj:26`) never reach
  `->known-constructor-syms`, so `:token->fq-sym` returns `nil` and callsite matching
  fails offline.
- **Fabricated class names & single `:fq-sym` for callsite-only `->*` helpers:** When
  `my-ns/->Helper` is known *only* via `:constructor-sym` (resolving to
  `"shared.Thing"`, with no `my_ns.Helper` record), `->ctor-candidates`
  (`ns_form.clj:256-259`) still emits a nonexistent `:token "my_ns.Helper"`. Moreover,
  if two `:refer :all` namespaces define callsite-only `->Helper` functions,
  `resolve-rhs-types` (`explorer/src/clara/explorer/server/navigate.clj:53`) only
  checks the single `first` `:fq-sym` from `token->fq-sym`, dropping the second
  namespace's `:resolved-types`.
- **Java constructor forms (`Foo.`, `Foo/new`):** Normalized on the REPL/JVM path via
  `tokens/normalize-ctor-target` (`explorer/src/clara/explorer/server/tokens.clj:66-83`)
  and `explorer/resources/clara/explorer/server/editor-resolve-form.clj:50-55`, but
  treated as already-qualified by `resolved-answer?` and ignored by
  `->symbol-candidates` offline (neither supported nor noted as unsupported in the
  navigation docs).

### 1.5 Neovim offline edge cases

- **Stale `server_available_cache` breaks `"auto"` offline after disconnect:**
  `M.effective_transport()` (`editor/neovim/lua/clara-explorer/conjure.lua:505-509`)
  checks `M.server_available_cache == true` without checking `M.connected()`. In
  `editor/neovim/lua/clara-explorer/provenance.lua:236-240`, `M.request` computes
  `local pinned = opts.transport or conjure.effective_transport()` and aborts if
  `pinned ~= "bb" and not conjure.connected()`. If a user previously connected to an
  explorer REPL and later disconnected, opening a new provenance view
  (`opts.transport == nil`) or pressing `R` in `"auto"` mode fails with
  `"clara-explorer: not connected to a Conjure REPL"` instead of falling back to `"bb"`.
- **No buffer `ns` fallback in `init.context` when Conjure is unloaded:** `M.context`
  (`editor/neovim/lua/clara-explorer/init.lua:27`) obtains `caller_ns` only from
  `conjure.current_ns()` (`conjure.lua:28-37`). Without `conjure.extract` loaded (e.g.
  lazy-loaded Conjure or pure REPL-free usage), `caller_ns` is `nil` even though
  `jump.ns_name_from_text(src)` is available — turning `production` into `nil` and
  silently degrading scoped rule/query navigation to global navigation.
  (`conjure.current_ns()` also inspects the current buffer rather than `bufnr`.)

---

## 2. Clojure Engineering Standards Violations

### 2.1 Bare-noun function names (`Avoid Bare-Noun Function Names`)

- `explorer/test/clara/explorer/ns_form_reader_test.clj:10`: `(defn- model [source] ...)`
- `explorer/test/clara/explorer/server/ns_form_test.clj:38`: `(defn- static-candidates [input] ...)`
- `explorer/test/clara/explorer/server/static_resolution_test.clj:20-31`:
  `(defn- dep [production] ...)` and `(defn- fact-type [& {:keys ...}] ...)` (also uses
  keyword varargs `[& {:keys ...}]` rather than a map argument).

### 2.2 Lazy sequences returned across boundaries (`Still control the return type`)

- `explorer/src/clara/explorer/server/ns_form.clj:112`: `replace-ns-qualifier` uses
  lazy `(map walk x)` for `(seq? x)`, allowing an unrealized `LazySeq` to escape
  `call-with-sentinel-ns`'s `try`/`finally` block (`->expanded-form`, lines 166-173),
  whereas vectors, maps, and sets are realized eagerly.
- `explorer/src/clara/explorer/ns_form_reader.clj:53`: `->ns-clauses` returns a lazy
  `filter` seq rather than a concrete collection or transducer.

### 2.3 Docstrings & Comments (`Qualified References` & `No Cross-File Section Numbers`)

- **Unqualified external code references:**
  `explorer/test/clara/explorer/server/static_resolution_test.clj:2-7` refers to bare
  `` `navigate` `` and `` `fact-type-provenance` `` in prose despite requiring
  `[clara.explorer.server.navigate :as navigate]` (should be `` `navigate/navigate` ``
  and `` `navigate/fact-type-provenance` ``). Pre-existing stale `` `shared.navigate` ``
  also remains in touched
  `explorer/test/clara/explorer/artifacts/editor_client_bb_test.clj:5-6`.
- **Cross-file plan section & matrix IDs in code/tests:** Plan references and ad-hoc
  matrix labels appear throughout comments and test descriptions:
  `;; Tuple tokens (plan §3.7)` and `S1`–`S11` / `T1`–`T4` in
  `explorer/test/clara/explorer/server/ns_form_test.clj:48-207`, `(plan step 3)` and
  `N1`–`N6` in `explorer/test/clara/explorer/server/static_resolution_test.clj:4-175`,
  and `B1`/`B2` in
  `explorer/test/clara/explorer/artifacts/editor_client_bb_test.clj:450-502`.
- **Stale / inconsistent docstrings:**
  - `explorer/src/clara/explorer/server/ns_form.clj:51`: `->generated-ns-sym` cites
    `…__token-sentinel-3__` (and `ns_form_test.clj:90-91` tests `"token-sentinel"`),
    whereas `call-with-sentinel-ns` (`ns_form.clj:81`) uses `"ns-form-sentinel"`.
  - `explorer/src/clara/explorer/ns_form_reader.clj:15`: typo `"or expands a refer-all"`
    → `"or expand a refer-all"`.
  - `explorer/test/clara/explorer/server/ns_form_test.clj:39`: Elisp-style `INPUT`
    instead of `` `input` ``.

### 2.4 Code Design, Naming, Interop & String Formatting

- **Dead guards in `->ns-clauses`:** In
  `explorer/src/clara/explorer/ns_form_reader.clj:50-53`, `args` is `(rest ns-form)`,
  whose first element on any named `(ns my.ns "doc" {:attr 1} ...)` form is the symbol
  `'my.ns` — never the docstring or attr-map. Thus the `(string? (first args))` and
  `(map? (first args))` steps are dead on named `ns` forms (only the final
  `sequential?` filter skips them).
- **Inverted local binding name in `model->refer-clojure`:** In
  `explorer/src/clara/explorer/ns_deps.clj:266-271`, `kept` is bound to
  `(->> (ns-publics 'clojure.core) keys (remove (set only)))` — the *excluded* symbols,
  which are immediately concatenated into `:excludes`.
- **Core var shadowing:** `explorer/src/clara/explorer/server/ns_form.clj:254`
  destructures `{:keys [ns name]}`, shadowing both `clojure.core/ns` and
  `clojure.core/name`.
- **String formatting (`Placeholder Pattern`):** `str` with dynamic parts is mixed with
  `format`, e.g. `explorer/src/clara/explorer/server/ns_form.clj:214-216` (`format` on
  line 214, `(str "java.lang." (name class-sym))` on line 216) and
  `explorer/src/clara/explorer/ns_form_reader.clj:83-86,166`.
- **Type hint placement:** `explorer/src/clara/explorer/server/ns_form.clj:194-196`
  hints the callsite expression `(.getName ^Class cls)` rather than the parameter
  binding `[simple-name ^Class cls]`.

---

## 3. Test & Documentation Inconsistencies

### 3.1 Vacuous / typoed assertion in `ns_form_reader_test.clj`

In `explorer/test/clara/explorer/ns_form_reader_test.clj:41-44`:

```clojure
(testing "a prefix list whose sub-spec is a bare symbol"
  (is (= {'st 'clojure.string}
         (:aliases (model "(ns h (:require (clojure [string :as st] map)))"))
         {'st 'clojure.string})))
```

1. Passes `{'st 'clojure.string}` twice to `=`.
2. Asserts only `:aliases`, where a bare symbol in `:require` (`map`) is a complete
   no-op on the model — deleting `(symbol? sub)` from `->prefixed-libspec` would still
   pass this test. Bare-symbol sub-specs in a prefix list are only observable in
   `->ns-form-model` via `:use` (`:refer-all`).

### 3.2 Uncovered matrix items vs progress claims (`T5`, `T6`, Emacs offline `context`)

- **`T5` (Static `::` tuple through `navigate` and `fact-type-provenance`, `bb = JVM`):**
  Claimed covered at `docs/planning/repl-free-navigation-progress.md:18`, but `B1`
  (`explorer/test/clara/explorer/artifacts/editor_client_bb_test.clj:478-504`) tests
  only a scalar `::ld/document-check-input` keyword, and
  `editor_client_bb_test.clj:332-358` (`Z7`) tests an already-qualified tuple with no
  `:ns-form`.
- **`T6` (Offline tuple extraction in both editors) & Emacs offline
  `clara-explorer--context`:** Both
  `editor/emacs/test/clara-explorer-test.el:2247-2249` (`with-offline-repl`) and
  `editor/neovim/test/clara-explorer/bb_transport_spec.lua:198-215` stub `context` with
  hardcoded `"::thing"`, leaving `T6` and Emacs's new offline `(cider-get-ns-name)`
  branch in `clara-explorer--context` (`editor/emacs/clara-explorer.el:829-833`)
  untested. *(Minor nit: `clara-explorer-test.el:2239` says `"no Conjure session"`
  instead of `"no CIDER session"`.)*

### 3.3 Make `docs/planning/repl-free-navigation-*.md` standalone & remove stale statements

The earlier `fact-type-provenance-*` planning and progress docs have been archived, so
the `repl-free-navigation` planning docs should stand alone without referring to them:

- `docs/planning/repl-free-navigation-plan.md:7-12`: Drop the links and `"§10 of the
  first"` reference to the archived `fact-type-provenance-progress.md` and
  `fact-type-provenance-nvim-progress.md` files (and drop `"progress §10"` from Step 8
  at line 335).
- `docs/planning/repl-free-navigation-progress.md:19`: Remove `"both progress docs"`
  from the Step 8 summary.
- `docs/planning/repl-free-navigation-plan.md:36`: Remove `"the remaining phases are
  still to do"`, which contradicts `Status: **implemented**` on line 3.
- `docs/planning/repl-free-navigation-plan.md:367`: Update `S11` (`":: tokens are
  expanded by the scanner, never passed to read-string"`) to match the settled
  sentinel-namespace `read-string` design in §3.3 and §6.5.
