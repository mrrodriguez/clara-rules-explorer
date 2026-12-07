#!/usr/bin/env bb
;; The babashka analogue of `clara.explorer.server.editor.client/navigate` and
;; `clara.explorer.server.editor.client/fact-type-provenance`: read a registry selection of persisted
;; artifact units, compose them into one slim analysis, rehydrate it, and answer an EDN
;; navigation query.
;;
;;   bb bin/editor-client.bb '<selection-edn>' '<navigate-input-edn>'
;;   bb bin/editor-client.bb --provenance '<selection-edn>' '<provenance-input-edn>'
;;   bb bin/editor-client.bb --list-units '<registry-root>'
;;   bb bin/editor-client.bb --navigation-context   # request EDN on stdin
;;   bb bin/editor-client.bb --production-position  # request EDN on stdin
;;   bb bin/editor-client.bb --locate-production    # request EDN on stdin
;;
;; `--list-units` prints `[{:key :entry} …]` for every unit under the root, sorted by key:
;; `:key` is the display unit-key (`repo`, or `repo@<variant path>` for a variant), `:entry` the
;; serialized `UnitRef` EDN ready to splice into a `:units` selection for either the bb client
;; or a running server's `:registry` config.
;;
;; `--provenance` answers `clara.explorer.server.editor.navigate/fact-type-provenance` — a producer or
;; consumer reference tree around one fact type or production, carrying the display short names
;; (`:type-short`, `:matches` `:short`) and bridge flags the editors render, so no client derives
;; them. <provenance-input-edn> is a `clara.explorer.server.editor.schema/FactTypeProvenanceInput`.
;;
;; <selection-edn> is a registry selection `{:root "…" :units [{:repo "…"}]}` — the same shape the
;; server's `:registry` mode takes; the editor resolves the `CLARA_RULES_EXPLORER_REGISTRY` root
;; itself and passes it explicitly. <navigate-input-edn> is a
;; `clara.explorer.server.editor.schema/NavigateInput` map, e.g. `{:production "ns/rule" :side
;; :lhs :token "com.example.Loan"}`.
;;
;; A single unit and a multi-unit selection take the same path:
;; `clara.explorer.artifacts.shared.selection/->selection` →
;; `clara.explorer.artifacts.shared.compose/->composed-analysis` →
;; `clara.explorer.artifacts.shared.rehydrate/rehydrate-analysis` →
;; `clara.explorer.server.editor.navigate/navigate` (or `.../fact-type-provenance`). This mirrors the
;; server's `:registry` mode, so the bb answer and the nREPL answer over the same selection agree.
;;
;; Tokens arrive raw from the editors alongside `:ns-form` (the buffer's `ns` form text):
;; `clara.explorer.server.editor.navigate` decorates the bb runtime with static resolution when the
;; input carries `:ns-form`, so `::kw`, `::alias/kw`, class, and record-constructor tokens resolve
;; from that form here just as they do in the JVM client. Already-qualified tokens (and tokens the
;; form cannot place) pass through via pure normalization + callsite string matching. Source
;; locations are always `:var? false` — bb loads no rule namespaces.
;;
;; `--navigation-context`, `--production-position`, and `--locate-production` answer the shared
;; editor operations in `clara.explorer.server.editor.inspect` and
;; `clara.explorer.server.editor.locate`:
;; no registry unit, no composed analysis. Requests arrive as one EDN map on stdin — never argv,
;; where whole-buffer payloads would hit `ARG_MAX` and appear in the process list — and are printed
;; on neither stdout nor stderr. Responses stay small; unexpected failures answer a stable error
;; keyword plus only the exception class on stderr.
(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs]
         '[clojure.edn :as edn])

(def ^:private server-root
  (-> *file* fs/canonicalize fs/parent fs/parent))

(cp/add-classpath (str (fs/path server-root "src")))

(require '[clara.explorer.server.editor.inspect :as inspect]
         '[clara.explorer.server.editor.locate :as locate])

(defn- die [& msg]
  (binding [*out* *err*] (apply println msg))
  (System/exit 1))

(defn- print-error [e]
  (prn {:error (or (.getMessage e) (str e))}))

(defn- read-stdin-request
  "Read one EDN map from stdin. The payload can be an entire buffer, so neither it nor a reader
  error message is printed: `what` names the safe thing to report instead."
  [what]
  (try
    (let [input (edn/read-string (slurp *in*))]
      (when-not (map? input)
        (die (format "%s must be one EDN map" what)))
      input)
    (catch Throwable e
      (die (format "Could not read %s from stdin: %s" what (.getName (class e)))))))

(defn- run-stdin-source-op
  "Answer a pure source-bearing operation from one EDN map on stdin without printing the request."
  [op label failure-code]
  (let [input (read-stdin-request (format "%s request" label))]
    (try
      (prn (op input))
      (catch Throwable e
        (binding [*out* *err*]
          (println (format "%s failed: %s" label (.getName (class e)))))
        (prn {:error failure-code})))))

;; Pure source operations need only bb's built-in rewrite-clj and these source files. Handle them
;; before bootstrap.bb and the artifact/navigation requires, avoiding add-deps and its cache writes.
(case (first *command-line-args*)
  "--navigation-context"
  (do
    (when (next *command-line-args*)
      (die "usage: bb editor-client.bb --navigation-context < request.edn"))
    (run-stdin-source-op inspect/->navigation-context
                         "navigation-context"
                         :navigation-context-failed)
    (System/exit 0))

  "--production-position"
  (do
    (when (next *command-line-args*)
      (die "usage: bb editor-client.bb --production-position < request.edn"))
    (run-stdin-source-op inspect/find-production-position
                         "production-position"
                         :production-position-failed)
    (System/exit 0))

  "--locate-production"
  (do
    (when (next *command-line-args*)
      (die "usage: bb editor-client.bb --locate-production < request.edn"))
    (run-stdin-source-op locate/locate-production
                         "locate-production"
                         :locate-production-failed)
    (System/exit 0))

  nil)

(-> server-root (fs/file "bin" "bootstrap.bb") str load-file)

(require '[clara.explorer.artifacts.layout :as layout]
         '[clara.explorer.artifacts.shared.compose :as shared-compose]
         '[clara.explorer.artifacts.shared.rehydrate :as shared-rehydrate]
         '[clara.explorer.artifacts.shared.registry :as shared-registry]
         '[clara.explorer.server.editor.navigate :as navigate]
         '[clara.explorer.server.editor.tokens :as tokens])

(defn- ->unit-dir
  "The persistence dir of one unit, mirroring `clara.explorer.artifacts.store/get-out-dir`:
  `<:root>/<:repo>/`, or `<:root>/_variants/<:repo>/<variant path>` for a variant."
  [root {:keys [repo variant]}]
  (layout/->unit-dir {:root (str root) :repo repo :variant variant}))

(defn- ->unit-entry
  "A unit's registry-relative path segments → `{:key entry}`: `:key` is the
  display unit-key (`repo` or `repo@variant path`), `:entry` the serialized
  `UnitRef` map for a `:units` selection entry. nil for a path that does not
  parse as a unit.

  The split is `layout/segments->unit-ref` — the same function the JVM
  `clara.explorer.artifacts.registry` walk uses — so the two runtimes cannot
  drift on how `_variants/` is read."
  [segments]
  (when-let [ref (layout/segments->unit-ref segments)]
    {:key (shared-registry/unit-key ref)
     :entry (pr-str ref)}))

(defn- list-unit-repos
  "Every unit under `root`, as `[{:key entry}]` maps sorted by key. `:key` is
  the display unit-key (`repo` or `repo@variant path`); `:entry` the serialized
  `UnitRef` EDN for a `:units` selection entry — ready to splice into
  `{:root … :units […]}` for either the babashka client or a running server's
  `:registry` config.

  The walk is `layout/find-unit-dirs` and the address split
  `layout/segments->unit-ref`, the same pair the JVM registry uses; this script
  supplies only the EDN serialization."
  [root]
  (->> (layout/find-unit-dirs root)
       (keep (comp ->unit-entry :segments))
       (sort-by :key)
       vec))

(defn- read-part-or-nil
  "One part of the unit's split `merged-rulebase-analysis/` directory, or nil when the part is
  absent — a missing part is an absent artifact, not an error, the same posture the JVM store
  takes."
  [dir part-key]
  (let [f (fs/file dir (:rulebase-analysis layout/artifact-files) (layout/part-files part-key))]
    (when (fs/exists? f)
      (edn/read-string {:default (fn [_tag v] v)} (slurp f)))))

(defn- read-slim-analysis
  "The unit's slim analysis re-joined from the parts navigation and composition read: the scan
  index (`:rules` / `:queries` projections), `:fact-types`, `:dep-graph`, and the `:meta` block
  (`:slim` / `:unresolved`). Nil when the unit has no analysis to read."
  [root unit]
  (let [dir (->unit-dir root unit)
        index (read-part-or-nil dir :index)
        meta (read-part-or-nil dir :meta)]
    (when (and index meta)
      {:rules (:rules index)
       :queries (:queries index)
       :fact-types (read-part-or-nil dir :fact-types)
       :dep-graph (read-part-or-nil dir :dep-graph)
       :unresolved (:unresolved meta)
       :slim (:slim meta)})))

(defn- unit-slim-dropped
  "A unit's slim `:dropped` shape, or nil when the unit has no analysis to merge (no `:slim`
  block). The one vocabulary the compatibility check compares across units."
  [root unit]
  (let [meta (read-part-or-nil (->unit-dir root unit) :meta)]
    (when (some? (:slim meta))
      (set (get-in meta [:slim :dropped])))))

(defn- assert-compatible!
  "Throws when `selection` is not mergeable — some units have no analysis to merge, or the analyzed
  units do not share one slim shape. The bb twin of
  `clara.explorer.artifacts.registry/assert-compatible!`, over the parts on disk."
  [root selection]
  (let [dropped (mapv #(unit-slim-dropped root %) selection)
        no-analysis (->> (map vector selection dropped)
                         (keep (fn [[unit d]] (when (nil? d) unit)))
                         vec)]
    (when (seq no-analysis)
      (throw (ex-info (format "%d unit(s) have no merged-rulebase-analysis to merge: %s"
                              (count no-analysis)
                              (pr-str (mapv shared-registry/unit-key no-analysis)))
                      {:no-analysis no-analysis})))
    (when-not (apply = dropped)
      (throw (ex-info (format "Cannot merge registry units with differing slim shapes: %s"
                              (pr-str (mapv shared-registry/unit-key selection)))
                      {:dropped (into {} (map (fn [unit d]
                                                [(shared-registry/unit-key unit) d])
                                              selection dropped))})))))

(defn- read-token
  "The raw token text as one Clojure form, or nil when unreadable. A token that still contains an
  auto-resolved keyword (`::…`) is unresolvable in this base runtime: bb has no caller namespace to
  read it in, and reading it in bb's own namespace would silently produce the wrong keyword. The
  `:ns-form` static decorator fills those in."
  [token]
  (when-not (tokens/contains-auto-keyword? token)
    (binding [*read-eval* false]
      (try (read-string token) (catch Throwable _ nil)))))

(defn- bb-resolve-token
  "Pure, fq-assuming token resolution: keyword → `str`, string → `pr-str`, record
  ctor → its fq class name, anything else → its text. No `ns-resolve`."
  [_caller-ns-sym token]
  (let [form (read-token token)]
    (when form
      (cond
        (keyword? form) (str form)
        (string? form) (pr-str form)
        (symbol? form) (or (some-> form tokens/record-ctor-class-symbol str)
                           (str form))
        :else (str form)))))

(defn- bb-token->fq-sym
  "The fq symbol of an already-qualified symbol token, for callsite matching."
  [_caller-ns-sym token]
  (let [form (read-token token)]
    (when (and (symbol? form) (namespace form))
      form)))

(def ^:private bb-runtime
  {:resolve-token bb-resolve-token
   :token->fq-sym bb-token->fq-sym
   :production-source (fn [_fq-name] {:var? false})})

(defn- run
  "Composes and rehydrates `selection`, then answers `input` by calling `op` with the
  rehydrated analysis, `bb-runtime`, and `input`. `op` is any pure operation from
  `clara.explorer.server.editor.navigate`, so the script's dispatch decides which one; this fn
  stays op-agnostic."
  [op selection input]
  (let [{:keys [root units]} selection]
    (when-not (and root (seq units))
      (throw (ex-info "editor-client.bb needs :root and a non-empty :units selection"
                      {:selection selection})))
    (let [caps {:read-analysis #(read-slim-analysis root %)
                :assert-compatible! #(assert-compatible! root %)}
          analysis (shared-compose/->composed-analysis caps units)
          rehydrated (shared-rehydrate/rehydrate-analysis analysis)]
      (op rehydrated bb-runtime input))))

(defn- read-args-and-run
  "Reads the selection and input EDN strings and prints `op`'s answer."
  [op selection-edn input-edn usage]
  (when-not (and selection-edn input-edn)
    (die usage))
  (let [selection (try (edn/read-string selection-edn)
                       (catch Throwable e
                         (die "Could not read selection-edn:" (.getMessage e))))
        input (try (edn/read-string input-edn)
                   (catch Throwable e
                     (die "Could not read input-edn:" (.getMessage e))))]
    (try
      (prn (run op selection input))
      (catch Throwable e
        (print-error e)))))

(let [args *command-line-args*
      flag (first args)]
  (cond
    (= flag "--provenance")
    (let [[_ selection-edn input-edn] args]
      (read-args-and-run navigate/fact-type-provenance selection-edn input-edn
                         "usage: bb editor-client.bb --provenance '<selection-edn>' '<provenance-input-edn>'"))

    ;; Registry discovery: the editors shell out here rather than walking the tree themselves.
    (= flag "--list-units")
    (let [[_ root] args]
      (when-not root
        (die "usage: bb editor-client.bb --list-units '<registry-root>'"))
      (try
        (prn (list-unit-repos root))
        (catch Throwable e
          (print-error e))))

    ;; Unflagged invocation: the first two positional arguments are the selection and the
    ;; operation input, in that order.
    :else
    (let [[selection-edn input-edn] args]
      (read-args-and-run navigate/navigate selection-edn input-edn
                         "usage: bb editor-client.bb '<selection-edn>' '<navigate-input-edn>'"))))
