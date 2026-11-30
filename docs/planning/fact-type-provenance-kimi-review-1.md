# Review: fact type provenance branch (kimi review 1)

Scope: everything on `fact-type-provenance` since `ff55bc6`, against
[`fact-type-provenance-progress.md`](./fact-type-provenance-progress.md) (the
contract, source of truth) and
[`fact-type-provenance-nvim-progress.md`](./fact-type-provenance-nvim-progress.md)
(the Neovim port). Read: the full backend diff (`navigate.clj`, `schema.clj`,
`client.clj`, `compose.clj`, `rehydrate.clj`, `editor-client.bb`), the Emacs
provenance view + locate path, the Neovim `provenance.lua` / `conjure.lua` /
`jump.lua` / `structural.lua` / `token.lua` / `init.lua`, and the test files on
both editor sides. Tests were not re-run; this is a code review.

The implementation is in good shape overall. The backend matches the contract
closely, the test matrices are real, and the two renderers are genuinely thin.
The findings below are ordered by severity within each section. Nothing here is
a contract violation on the backend; the most important items are the Emacs
jump-side parity gaps (§2.1–§2.4) and the duplicate availability probe on every
Neovim expansion (§1.1).

## 1. Backend (Clojure + bb)

### 1.1 (Neovim, transport) Every expansion re-probes server availability — filed here because the Emacs side does it too, but it hurts the async client more

`provenance.request` calls `conjure.with_transport` on _every_ request
(`editor/neovim/lua/clara-explorer/provenance.lua`), and in `"auto"` mode that
is a fresh `get-current-system` eval per `<Tab>` and per `R`
(`conjure.server_available`). `M.server_available_cache` is written but only
read by the synchronous `effective_transport`, never by the async path. Emacs
has the mirror-image wart: `--prepare-query` probes once at open, but every
`TAB` expansion calls `--bb-selection`, which prompts for a unit even when the
selection is already cached… actually it does cache (`or cache (setq cache …)`),
so Emacs pays only the one probe at open. Net effect:

- Neovim pays one extra nREPL round trip per expansion (the E5108 fix in §3.2
  of the nvim log made this probe correct, but it is still per-request).
- The probe answer can flip mid-session: a tree opened over nREPL silently
  switches to bb (and prompts for a unit!) on a later `<Tab>` if the probe
  fails once. The stored `origin_bufnr` pins _which_ REPL answers but not
  _which transport_ the view uses. Emacs has the same flip risk in reverse:
  the transport is frozen in the prepared query at open, so a view never
  follows a transport change even after `R`.

Consider pinning the resolved transport in the view state at open (Emacs
already does this via the query) and re-resolving only on `R`. That also makes
the two editors agree.

### 1.2 `FactTypeProvenanceInput` docstring vs. operation: negative depth is schema-expressible

`schema.clj` documents "the operation answers `{:error …}` only for what the
schema cannot express (unknown names, a depth that is neither a non-negative
integer nor `:full`)". `:depth` is `(s/cond-pre s/Int (s/eq :full))`, which
accepts `-1`; the operation rejects it. The docstring's parenthetical is
self-contradictory (a negative depth _is_ expressible by the schema). Cosmetic;
N12 pins the behavior, so only the prose needs a tweak ("a negative depth" is
the operation's job, and the schema stays permissive deliberately — say so).

### 1.3 `type-name->short-name` shortens more than "class-like" names

`navigate.clj`'s `type-name->short-name` shortens any string not starting with
`:`/`[`/`{`/`"` that contains a dot. A _string fact type_ is caught by the `"`
guard, but any dotted string that is not a class name — e.g. a keyword was
excluded, yet a dotted symbol used as a fact-type name, or a map/tuple printed
in an unexpected shape — gets its prefix dropped. The plan says "only the
class-like ones shorten". In practice the serialized names are exactly the five
kinds the plan lists and the regex covers them, so this is a latent surprise,
not a live bug. A one-line comment noting that dotted non-class names do not
occur in serialized analyses (or a stricter guard) would close it.

### 1.4 `:seen?` is per-response global, and a cursor root's own type is not pre-seen — matches the contract, but note the asymmetry

`fact-type-provenance` seeds `seen` as `(volatile! #{})` and never adds the
root fact type or the root production's _siblings_; only expanded productions
are added. That matches §2.1/§2.3.1. One asymmetry worth recording: a
`:production` root adds itself to `seen` before expanding, so the same
production appearing under two of its own children in the _same_ `:depth :full`
response is `:seen?` on the second occurrence even when the user never expanded
anything. That is the documented bound; no action, just confirm it is intended
that `:seen?` means "expanded earlier in this response _including the root_".

### 1.6 bb `run` docstring is good; `read-args-and-run` duplicates the usage string shape

No defect. `editor-client.bb`'s dispatch now cleanly shares
compose/rehydrate/print across both ops, and `--provenance` sits beside
`--list-units` without disturbing the unflagged navigate path. Noting it as
verified.

## 2. Emacs vs. Neovim semantic mismatches

These are the findings the review asked for most. The two clients agree on the
_tree_ semantics (path keys, seeding, `:ancestors` from node kinds, leaf/cycle/
`:seen?` handling, message rows, cached-error retry). They disagree on the
_jump_ and on a handful of UX behaviors.

### 2.1 Navigate var-backed jumps diverge: Emacs locates first, Neovim keeps `def-str`

`docs/explorer-editor-navigation.md` now says the shared jump semantics are
"ask the REPL for the loaded var's location first". Emacs honors that for
`RET` in the provenance view (`--goto-production` always locates), but for
**navigate** it still branches: `var? t` → `cider-find-var`, `var? nil` →
locate (`--goto`). Neovim does the same split (`jump.jump`: `var?` →
`def-str`, else locate), and the shared doc explicitly blesses the Neovim
split ("navigate's var-backed targets keep Conjure's `def-str`") while the
Emacs doc says the locate order applies to "`RET`" only. So on the _navigate_
path both editors still have two locate behaviors, and the "one locate path
beats two" decision recorded in nvim-progress §3 applies only to the
provenance view. This is consistent between the editors as shipped, but the
shared doc overstates convergence: it describes the provenance behavior as if
it were the navigate behavior. Either narrow the shared doc or route Emacs
navigate var-backed targets through `--jump-to-production` too (Emacs's own
`--goto` already has the machinery).

### 2.2 Jump failure reporting differs: Emacs reports the remedy, Neovim only sometimes

Emacs `--report-unlocated` always names the namespace, the REPL error if any,
and the three remedies. Neovim `M.show` can _also_ fail after a successful
locate (`openable` false, or the production name not found in the file), and
then the user gets only "cannot open <path>" or "production X not found in Y"
with no remedy and — for the not-found case — point left at the top of the
file (`vim.cmd.normal({ "gg", bang = true })` runs before the search, and a
failed search leaves point wherever the search stopped). Emacs's
`--search-production-form` restores point on a miss; Neovim does not. Two
small parity gaps:

- `jump.show` should save/restore the cursor (or `winsaveview`/`winrestview`)
  when neither the line nor either search finds the production, matching
  Emacs's "a failed jump leaves the buffer as it found it".
- The final "not found in file" notify could carry the same remedy hint Emacs
  carries, or at least not be presented as a hard failure when the file _was_
  opened successfully (the user did get to the namespace).

### 2.3 `q` buries in Emacs, closes in Neovim — documented, but the buffer lifetimes differ

Emacs `q` is `quit-window` (buffer stays, `g` reuses it); Neovim `q` is
`M.close`, and the buffer is `bufhidden=wipe`, so closing wipes it and the
`views[bufnr]` entry is dropped by the `BufWipeout` autocmd. That is a
deliberate difference (nvim log §1), but it means Neovim loses the cached
children/expansions on every close while Emacs keeps them. Fine as a decision;
flag it only because the shared doc says "`q` buries" in the Emacs page and
"close" in the Neovim page with no cross-reference, so a user reading one page
assumes the other behaves the same.

### 2.4 `R` (Neovim) vs `g` (Emacs): different key _and_ different reset scope

Both re-run the root call. Emacs `revert-buffer-function` keeps
`--provenance-query` and re-uses the stored input — good. Neovim `M.refresh`
also reuses `state.input`. Equivalent. The only mismatch is the key, which is
documented and justified (`g` is a prefix). No action.

### 2.5 `M.request` refuses bb-only use without a Conjure connection; Emacs bb works REPL-less

`provenance.open` and `provenance.request` both hard-gate on
`conjure.connected()`. With `g:clara_explorer_transport = "bb"` the operation
needs no REPL at all (bb shells out), yet Neovim refuses to open the view and
renders "not connected to a Conjure REPL" when Conjure is disconnected. Emacs
`--prepare-query` _also_ requires `cider-connected-p`, so both editors share
the limitation — but it is a real functional gap against the bb transport's
purpose ("offline, over persisted artifacts"), and it is now baked into both
clients' entry points. The bb path also resolves the token via the REPL
(`conjure.resolve_token`) before choosing the transport, so even lifting the
gate is not quite enough; token resolution would need a raw-token fallback
when disconnected (it already falls back to the raw token on error, so this
may just work). Worth a follow-up ticket rather than a branch fix, but it
should be recorded: today "bb mode" still means "REPL connected, no explorer
system on it", not "no REPL".

### 2.6 Message-row interaction parity is good; one Neovim gap on stale cached paths

Emacs `--provenance-toggle-path` and Neovim `M.toggle` agree on cached-error
retry, `:seen?` on-demand expansion, and non-expandable notifications. One
asymmetry: Emacs keys its node table by full path and rebuilds it every
render, so a `TAB` on a row whose path is stale hits the "stale row" branch;
Neovim keys `line_paths` by line number and `nodes` by path key, and after a
refresh the two are rebuilt together — equivalent. No defect; verified.

### 2.7 Depth parsing differs slightly

Emacs `clara-explorer-provenance-depth` is a defcustom with three choices, so
an invalid value is impossible by construction. Neovim `M.depth()` accepts
`2.7` and floors it, and silently maps anything invalid to `0`. Harmless, but
`depth_entry` in `conjure.lua` _also_ clamps with
`math.max(math.floor(depth or 0), 0)`, so a negative configured depth becomes
`0` rather than an error — the backend would have rejected it, and silently
clamping hides a misconfiguration. Minor; consider notifying once on an
invalid configured depth instead of silently coercing.

## 3. Gaps and smaller defects

### 3.1 Neovim `M.show` searches with `gg` even when the reported line was valid for a _different_ buffer state

`current_line_holds_name` checks the displayed buffer; on a stale line it
falls through to `gg` + search. Correct. But when `location.line` is valid
_and_ holds the name, `show` jumps with `nvim_win_set_cursor(0, {line, 0})` —
column 0, whereas Emacs `--goto-reported-line` does `back-to-indentation`.
Cosmetic parity nit: Neovim lands on column 0, Emacs on the first
non-whitespace char.

### 3.2 `provenance.request` has no in-flight guard; rapid `<Tab>` can interleave renders

Neovim requests are async; `M.toggle` sets `state.expanded[key] = true` only
in the callback, so two quick `<Tab>`s on the same row issue two fetches. Both
callbacks write the same cache key and re-render, so the end state is
consistent (idempotent), but a slower first response can overwrite a newer
one for the _root_ (`M.refresh`/`M.open_root` have no request generation
counter). Emacs is synchronous so it cannot hit this. Low severity in
practice; a monotonically increasing request id per view, checked in the
callback, would make refreshes safe against out-of-order nREPL answers.

### 3.3 `conjure.eval_edn`'s `settled` flag is per-call, but `record_error` can fire for a later stderr message after success — verified safe

`cb` returns early when `settled`, and `failed` requires `ex`/`eval-error`,
so INFO logs on stderr do not swallow values. The new `pcall` around
`eval-str` correctly routes synchronous throws to `on_error`. No defect; the
E5108 fix is well tested (the spec's stub throws exactly like Conjure).

### 3.4 Test-coverage gaps

- **No cross-editor fixture for the rendered labels.** Emacs E2 and Neovim P1
  each assert their own label strings from hand-built nodes. They agree today
  (`via …`, `@unit`, `(query)`, `(no outputs)`, `(outputs unknown)`,
  `↻ cycle`, `↑ shown above`, `(retract)`, `(insert+retract)`), but nothing
  stops one side drifting. A shared EDN/JSON fixture of one composed response
  plus the expected label rows per editor would pin the parity this review had
  to check by eye.
- **Neovim `M.refresh` is untested** (no spec exercises `R`); Emacs's refresh
  is exercised only through `revert-buffer-function` indirectly. The one real
  risk in refresh — out-of-order responses, §3.2 — is untested on both sides.
- **`open_source`'s `file:` branch strips the scheme but `openable` checked
  the stripped path** — fine, but `zipfile_url` gating on
  `g:loaded_zipPlugin` version `> 31` has no test and no fallback when the
  plugin is absent (Neovim then cannot open jar sources; Emacs/CIDER can).
  Worth a documented limitation, since registry trees over library jars will
  hit it.

### 3.5 Engineering-standards nits

- `provenance.lua`'s module docstring says "progress §3" — a cross-file
  section reference, which the Clojure skill forbids in prose and which drifts;
  the other Lua files already dropped such references (e.g. `edn.lua`'s diff
  removed "§5.1 of the plan"). Same for `token.lua`'s "the routing order"
  (harmless) and `conjure.lua`'s references to Emacs function names (those are
  fine — they are fully-qualified identities, not file paths).
- `conjure.lua` line >100 chars in a few spots (`bb_eval` debug lines,
  `server_available` code string) — within the repo's existing style, no
  action.
- Emacs `--edn-map`/`--edn-value` drop `nil`-valued entries, so a boolean
  `false` in an input would serialize as absent. Today no provenance input key
  is boolean, so this is latent; the docstring's "optional keys collapse
  naturally" should note the false/nil conflation before someone adds a
  boolean flag to an operation input.

## 4. Documentation

- `docs/explorer-editor-navigation.md` §Jump semantics now describes the
  locate-first flow as shared; per §2.1 it is only shared for the provenance
  view. Tighten the wording or finish the convergence.
- The progress log's "Status: implemented; ready to merge" is consistent with
  what I read. The two known-accepted limitations (no `:polarity`, no
  REPL-less bb) are documented in the plan but only the polarity one made it
  into the user-facing docs; add the bb-still-needs-a-connection note to
  `docs/explorer-editor-navigation.md` (both editor pages imply bb works
  offline).
- `fact-type-provenance-nvim-progress.md` §3.2 is an excellent defect write-up;
  keep it.

## 5. Suggested disposition

| #                     | Item                                                       | Suggested action                                    |
| --------------------- | ---------------------------------------------------------- | --------------------------------------------------- |
| 1.1                   | per-request transport probe / transport flip               | fix on this branch (pin transport in view state)    |
| 2.1                   | shared doc overstates jump convergence                     | doc wording, or route Emacs navigate through locate |
| 2.2                   | nvim failed-search leaves point moved                      | save/restore cursor in `jump.show`                  |
| 2.5                   | bb requires a Conjure connection                           | follow-up ticket + doc note                         |
| 2.7 / 3.1             | depth clamp; column-0 vs back-to-indentation               | micro-fixes, optional                               |
| 3.2                   | no in-flight/request-generation guard                      | follow-up, low priority                             |
| 3.4                   | shared label fixture; `R` untested; jar/zipfile limitation | follow-up tests + doc note                          |
| 1.2 / 1.3 / 1.5 / 3.5 | docstring + style nits                                     | trivial edits                                       |
