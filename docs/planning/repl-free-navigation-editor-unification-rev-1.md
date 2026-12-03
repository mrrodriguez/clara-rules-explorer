# Review 1: Editor source-navigation unification

Review of the staged step-0 corpus and step-1 edamame spike against
[`repl-free-navigation-editor-unification-progress.md](./repl-free-navigation-editor-unification-progress.md),
especially §14. No implementation code was changed in this review.

## 1. Overall assessment

The spike supports proceeding to step 2 after the pre-implementation items in §5 are addressed:

- The measured payload and reader costs are acceptable for the intended 5–10K-line namespaces.
- Streaming top-level forms is the right response to the full-AST retention cost.
- One shared reader on JVM and bb avoids creating another runtime-specific grammar.
- The UTF-16/code-point discrepancy can be contained at the public API boundary; it does not require
  conversions throughout the parser or editor-specific reader logic.

The public contract should use **1-based lines and Unicode code-point columns**. Internally, source
analysis should retain edamame's native UTF-16 coordinates for range checks and exact source slicing.

## 2. Coordinate design

### 2.1 One public unit, one internal unit

Use this pipeline:

```text
Editor native cursor
        │
        │ editor adapter
        ▼
Public code-point line/column
        │
        │ one conversion in shared Clojure
        ▼
Edamame UTF-16 line/column
        │
        ├─ all structural navigation
        ├─ all range comparisons
        └─ all exact source slicing
        │
        │ only when returning a target position
        ▼
Public code-point line/column
        │
        │ editor adapter
        ▼
Editor native cursor
```

Consequences:

- Do **not** convert every edamame metadata position.
- Do **not** use public code-point columns for `subs`: Clojure/Java string indexes are UTF-16, so
  edamame's native coordinates are already the correct ones for exact source slicing.
- Step 2 needs only one input conversion. Step 5 adds one output conversion when returning a
  production position.
- Neither editor needs any knowledge of UTF-16.

### 2.2 Shared conversion functions

Use Java's code-point operations on the relevant line rather than handwritten surrogate detection:

```clojure
;; Public 1-based code-point column → zero-based UTF-16 line offset
(.offsetByCodePoints ^String line-text 0 (dec column))

;; Zero-based UTF-16 line offset → public 1-based code-point column
(inc (.codePointCount ^String line-text 0 utf16-offset))
```

These operations work under both JVM Clojure and babashka. A conditional fast path for lines without
surrogates is unnecessary initially: converting one line is cheap, and the unconditional version is
simpler and less error-prone.

The schema and adapter documentation must define the terms precisely:

- Lines and columns are **1-based**.
- Columns count **Unicode code points**, not bytes, UTF-16 code units, grapheme clusters, or display
  cells.
- A tab counts as one code point.
- `😀` counts as one code point.
- `e` followed by a combining acute accent counts as two code points.
- A ZWJ-family emoji counts as several code points, not one user-perceived grapheme.
- Column `line-code-point-count + 1` is the valid end-of-line insertion position.

“Character” alone is too ambiguous. Use “code point” in the contract and tests.

### 2.3 Emacs adapter

Use buffer-character offsets, **not `current-column` or `move-to-column`**, which are
display-oriented:

```elisp
;; Native point → zero-based code-point offset from line start
(- (point) (line-beginning-position))

;; Zero-based code-point offset from line start → native point
(goto-char (+ (line-beginning-position) column-offset))
```

A direct Emacs probe demonstrated the distinction: after a tab, `current-column` was 8 while the
character offset was 1; after the following emoji, it was 10 while the character offset was 2.

### 2.4 Neovim adapter

Use `charidx` and `byteidx`:

```lua
-- Zero-based cursor byte column → zero-based code-point column
local character_column = vim.fn.charidx(line_text, byte_column)

-- Zero-based code-point column → byte column for nvim_win_set_cursor
local byte_column = vim.fn.byteidx(line_text, character_column)
```

A direct Neovim probe with `😀a` verified:

| Byte offset | Code-point offset |
| ---: | ---: |
| 0 | 0 |
| 4 | 1 |
| 5 | 2 |

`byteidx` converted the code-point offsets back to the original byte offsets. Add one when crossing
to or from the contract's 1-based columns.

## 3. Required coordinate corpus additions

The current multibyte cases test byte-versus-character behavior, but not UTF-16-versus-code-point
behavior. `café`, `日本語`, and `λ` are BMP text, so their UTF-16 and code-point counts are identical.

Before step 2, add cases for:

1. `😀` before the cursor on the same line.
2. `😀` before a nested target production, to exercise returned-position conversion in step 5.
3. A combining sequence such as `e\u0301`, proving the contract is code points rather than graphemes.
4. A ZWJ emoji sequence, proving there is no hidden display-character or grapheme-cluster semantics.
5. Tab + emoji in both editor adapters, preventing accidental use of visual columns.
6. Cursor at token start, immediately after an astral character, and at end of line.
7. Explicit numeric cursor maps at the minimum and maximum valid columns, plus out-of-range rejection.

The corpus helper's regular-expression-based `count-code-points` was probed with an astral character,
a combining sequence, and a ZWJ family; its counts agreed with Java's `codePointCount`. The issue is
missing checked-in coverage, not a demonstrated helper defect.

## 4. Semantic decisions

The proposed decisions are accepted with the following clarifications.

### 4.1 Opening parenthesis

A cursor on a production's opening `(` is inside that production. Return the production context but
no token at that position.

This is consistent with parsed range containment and with tree-sitter's current behavior. It removes
the Emacs `backward-up-list` discrepancy rather than preserving it.

### 4.2 Symbol look-back and closing delimiters

Do not look back across whitespace. A token may contain the cursor or end immediately before it;
otherwise whitespace, comments, and brackets produce no token.

The pending closing-`]` case is therefore: **production found, no token**. Cursor immediately after a
symbol but before whitespace still selects that symbol; cursor after intervening whitespace does not.

### 4.3 Incomplete enclosing forms

Recover an incomplete enclosing form by closing unmatched delimiters when the recovery scanner can do
so safely. Otherwise return `:unreadable-source`. An unterminated string remains unrecoverable.

Constraints on recovery:

- Synthetic delimiters are analysis-only and must never leak into returned `:token` or `:ns-form`.
- Returned source ranges must be clamped to the original source, never to synthetic text.
- A complete production before a later incomplete top-level form still resolves through streaming.
- The scanner must distinguish strings, comments, character literals, and regex literals before
  deciding which delimiters are unmatched.

### 4.4 `#=` / read-eval syntax — settled

**Accept `#=` as inert reader syntax. Do not return `:unreadable-source` merely because it appears.**

Edamame 1.4.27 with `:all true` reads `#=(…)` as a marker form and does not evaluate it. Rejecting an
otherwise readable production because it contains this syntax would add an unnecessary navigation
failure. `malformed/read-eval-marker` pins the intended behavior and the non-evaluation safety
requirement.

This settles the discrepancy between the inline implementation summary, which listed `#=` as
unreadable, and §14.2/§14.3 plus the corpus, which accept it. The accepted behavior is the latter.

### 4.5 Unreadable first form

Return `:unreadable-source` when the first top-level form cannot be read; do not guess `:ns-form` or
`:caller-ns` from later text. An unclosed `ns` form likewise produces no guessed namespace context.

### 4.6 Production names

A production name must be a symbol. A missing or non-symbol name means the form is not a production
for this operation.

For `(r/defrule "foo" [Application] …)` or a missing name, the global token fallback may still return
`Application`, along with buffer namespace information, but the result has no `:production`, `:kind`,
or structural `:side`.

### 4.7 Intentional behavior changes

The three recorded changes are accepted:

- **Discard `#_` forms.** In `[#_Ignored Application]`, the token is `Application`.
- **Preserve Java constructor syntax.** `DocumentCheck.` retains its trailing dot; backend
  normalization already understands it.
- **Use the buffer namespace.** `:caller-ns` comes from the buffer's `ns` form on both transports,
  including connected sessions. A REPL's ambient namespace must not override source-local evidence.

### 4.8 Docstring fallback

Preserve the current odd docstring fallback for this migration: a cursor on a non-fact word in a
docstring may fall back to the whole docstring string token. Fix that behavior separately so the
reader migration does not also become an unrelated semantic redesign.

## 5. Pre-step-2 findings

### 5.1 Corpus `ns-form` validation is currently inert

`clara.explorer.source-context.corpus/get-source-shape-errors` destructures `ns-form` from the
top-level case:

```clojure
[{:keys [id source cursor expected ns-form]}]
```

Corpus cases store the expected namespace form under `[:expected :ns-form]`, and `->resolved-case`
does not copy it to the top level. Therefore this check never sees a string:

```clojure
(and (string? ns-form) (not (str/includes? source ns-form)))
```

Fix the lookup before relying on the corpus contract test. Add a negative validation test proving a
malformed expected `:ns-form` is actually rejected; otherwise the same destructuring mistake could
recur without a failing test.

### 5.2 Unknown-tag retry needs a bounded, tested algorithm

The spike's “catch unknown tag, register it, retry” approach needs an implementation policy before
step 2:

- Specify whether parsing resumes at the failing top-level form or restarts the operation.
- Bound retries so malformed or adversarial input cannot cause an unbounded loop.
- Avoid an accidental full-file reparse for every distinct tag, which can become quadratic.
- Preserve already discovered readers across retries.
- Add a case containing several distinct unknown tags, including one before the cursor's production.
- Ensure a tag inside `#_` remains discarded without registration, as the spike demonstrated.

This is not a reason to abandon edamame; it is a correctness and performance detail that should not
be left to incidental control flow in `clara.explorer.server.source-context`.

### 5.3 Pending-case accounting should include all settled boundaries

The pending cases include opening-paren containment, whitespace look-back, closing-bracket behavior,
incomplete forms, unreadable first forms, and production-name validation. When unpending them, check
that each has an explicit expectation and that no additional “pending” note still asks for a policy
that §14.3 claims is settled.

In particular, the missing-production-name case should explicitly assert no `:production`, `:kind`,
or structural `:side`, while retaining the global token and namespace fallback described in §4.6.

## 6. Benchmark interpretation

The baseline answers the original large-buffer concern sufficiently for this stage:

- A 534 KB / 10K-line source parses quickly enough to proceed with a real implementation.
- A 2 MB source demonstrates why source-bearing bb calls must use stdin rather than argv.
- EDN envelope round trips are exact and small relative to interactive command budgets measured so
  far.
- Full AST retention, not source transmission, is the clearest avoidable cost.

Treat the retained-memory figures as directional rather than exact because GC/JIT measurements are
noisy. The architectural conclusion does not depend on a precise retained-byte count: streaming and
retaining only the `ns` form plus the cursor's top-level form is strictly less speculative than
building the full AST on every command.

Live CIDER and Conjure transport measurements remain necessary in step 3. The current benchmark does
not prove their end-to-end behavior, logging safety, or editor cursor conversion.

## 7. Recommendation to proceed

Proceed to `clara.explorer.server.source-context/->navigation-context` after:

1. adding the astral/code-point corpus cases in §3;
2. fixing and negatively testing the corpus `:ns-form` validation in §5.1;
3. recording the bounded unknown-tag retry policy in §5.2;
4. updating the progress notes so `#=` is consistently described as accepted, inert, and
   non-evaluating;
5. making all settled pending expectations ordinary assertions.

Implementation should use streaming `parse-next`, metadata-based UTF-16 source slicing, one public
code-point-to-UTF-16 cursor conversion, and the recovery policy in §4.3. No editor should implement
surrogate-pair handling or visual-column conversion.
