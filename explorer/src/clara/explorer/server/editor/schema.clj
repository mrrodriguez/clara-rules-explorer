(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.server.editor.schema
  "The shapes the editor-navigation namespaces hand each other, in one place.

  The navigate contract — input, targets, results, and the runtime capabilities map — travels
  between `clara.explorer.server.editor.navigate`, its JVM shell (`clara.explorer.server.editor.client`), and the
  babashka client, far enough from where each piece is built that prose in whichever docstring
  happened to receive it would drift silently."
  (:require [schema.core :as s]))

(s/defschema NavigateInput
  {(s/optional-key :production) (s/maybe s/Str)   ; fq "ns/rule"; nil = global path
   (s/optional-key :side)       (s/enum :lhs :rhs)
   (s/optional-key :caller-ns)  s/Str             ; buffer ns, for global path + ctor resolution
   (s/optional-key :ns-form)    s/Str             ; buffer's `(ns …)` text, for static resolution
   :token                       s/Str})

(s/defschema SourceLoc
  "A production source location. `:var?` true carries var metadata
   `:file`/`:line`/`:column`; `:var?` false has none of them, so those three
   keys are optional."
  {:var?                      s/Bool
   (s/optional-key :file)   (s/maybe s/Str)
   (s/optional-key :line)   (s/maybe s/Int)
   (s/optional-key :column) (s/maybe s/Int)})

(s/defschema NavigateTarget
  {:name   s/Str
   :ns     s/Str
   :type   s/Str
   :via    (s/enum :insert :retract)
   (s/optional-key :unit) s/Str          ; composed selection; absent in a live session
   :source SourceLoc})

(s/defschema NavigateResult
  {:direction  (s/enum :producer :consumer :type)
   :production (s/maybe s/Str)
   :type       s/Str
   :targets    [NavigateTarget]})

(s/defschema NavigateError
  {:error s/Str})

(s/defschema NavigateResponse
  "A `navigate` result: either a `NavigateResult` or an error map."
  (s/conditional #(contains? % :error) NavigateError
                 #(contains? % :direction) NavigateResult))

(s/defschema NavigateRuntime
  "Runtime-provided capabilities for `clara.explorer.server.editor.navigate`: resolution and source location, which differ
   per runtime. The JVM resolves aliased and bare symbols over the editor's live namespaces and
   reads var metadata; the babashka base runtime handles already-qualified tokens directly and
   reports every source as absent.

   `clara.explorer.server.editor.ns-form/->static-runtime` decorates either one when the input carries
   `:ns-form`, resolving raw tokens from the buffer's `ns` form text whenever the base could not.
   `:resolve-token-candidates` is optional: a runtime that can answer with several candidates
   (an ambiguous `:refer :all` constructor) provides it, and RHS resolution then shows every
   match instead of the first."
  {:resolve-token      (s/=> (s/maybe s/Str) (s/maybe s/Symbol) s/Str)
   (s/optional-key :resolve-token-candidates) (s/=> [s/Str] (s/maybe s/Symbol) s/Str)
   :token->fq-sym      (s/=> (s/maybe s/Symbol) (s/maybe s/Symbol) s/Str)
   :production-source  (s/=> SourceLoc s/Str)})

;; ---------------------------------------------------------------------------
;; Editor source navigation context
;; ---------------------------------------------------------------------------

(s/defschema NavigationContextInput
  "Input for `clara.explorer.server.editor.inspect/->navigation-context`.
   `:cursor` is 1-based lines and Unicode code-point columns; the operation, not the schema,
   rejects out-of-range coordinates. `:production-macros` maps an unqualified macro name to its
   kind and is supplied by the editor, so the operation reads no editor global."
  {:source s/Str
   :cursor {:line s/Int
            :column s/Int}
   :production-macros {s/Str (s/enum :rule :query)}})

(s/defschema NavigationContext
  "A successful navigation-context result. A key is present only when the source proves it: absent
   `:production`/`:kind`/`:side` outside a production, absent `:token` when the cursor is on no
   fact type, and absent `:caller-ns`/`:ns-form` when the source has no readable `ns` form."
  {(s/optional-key :production) s/Str
   (s/optional-key :kind) (s/enum :rule :query)
   (s/optional-key :side) (s/enum :lhs :rhs)
   (s/optional-key :caller-ns) s/Str
   (s/optional-key :ns-form) s/Str
   (s/optional-key :token) s/Str})

(s/defschema NavigationContextError
  "A failed navigation-context response. `clara.explorer.server.editor.inspect/->navigation-context`
   itself answers only `:invalid-cursor` and `:unreadable-source`; a transport shell adds
   `:navigation-context-failed` when the operation throws unexpectedly, so a bug cannot surface a
   source-bearing exception message."
  {:error (s/enum :invalid-cursor :unreadable-source :navigation-context-failed)})

(s/defschema NavigationContextResponse
  "A `clara.explorer.server.editor.inspect/->navigation-context` result: a `NavigationContext`
   or a stable error code."
  (s/conditional #(contains? % :error) NavigationContextError
                 #(not (contains? % :error)) NavigationContext))

(s/defschema ProductionPositionInput
  "Input for `clara.explorer.server.editor.inspect/find-production-position`.
   `:production` is the target production's name (`\"ns/rule\"` or `\"rule\"`); `:production-macros`
   maps an unqualified macro name to its kind and is supplied by the editor."
  {:source s/Str
   :production s/Str
   :production-macros {s/Str (s/enum :rule :query)}})

(s/defschema ProductionPosition
  "A found production form's opening position: 1-based line and 1-based Unicode code-point column."
  {:line s/Int
   :column s/Int})

(s/defschema ProductionPositionError
  "A failed production-position response. `clara.explorer.server.editor.inspect/find-production-position`
   itself answers only `:not-found` and `:unreadable-source`; a transport shell adds
   `:production-position-failed` when the operation throws unexpectedly, so a bug cannot surface a
   source-bearing exception message."
  {:error (s/enum :not-found :unreadable-source :production-position-failed)})

(s/defschema ProductionPositionResponse
  "A `clara.explorer.server.editor.inspect/find-production-position` result: a `ProductionPosition`
   or a stable error code."
  (s/conditional #(contains? % :error) ProductionPositionError
                 #(not (contains? % :error)) ProductionPosition))

(s/defschema LocateProductionInput
  "Input for `clara.explorer.server.editor.locate/locate-production`.
   Walks `:roots` in order for namespace-munged `.clj`/`.cljc` files, validates the file's
   top-level `ns` form against `:ns` (or `:production`'s namespace), and — when `:production` is
   supplied — finds the production form's opening position in that file."
  {:roots [s/Str]
   (s/optional-key :ns) s/Str
   (s/optional-key :production) s/Str
   (s/optional-key :production-macros) {s/Str (s/enum :rule :query)}
   (s/optional-key :skip-directories) [s/Str]})

(s/defschema LocatedProduction
  "A located source file under `:roots`, plus the production's opening position when found.
   When the namespace's file exists under `:roots` but `:production` could not be positioned inside
   it, `:file` is still returned alongside `:position-error` (`:not-found` or `:unreadable-source`)
   so callers distinguish an unlocated namespace from a missing form."
  {:file s/Str
   (s/optional-key :line) s/Int
   (s/optional-key :column) s/Int
   (s/optional-key :position-error) (s/enum :not-found :unreadable-source)})

(s/defschema LocateProductionError
  "A failed source-root lookup: no file declaring the target namespace exists under `:roots`, or
   the transport shell caught an unexpected error."
  {:error (s/enum :not-found :locate-production-failed)})

(s/defschema LocateProductionResponse
  "A `clara.explorer.server.editor.locate/locate-production` result: a `LocatedProduction` or a
   stable error code."
  (s/conditional #(contains? % :error) LocateProductionError
                 #(contains? % :file) LocatedProduction))

;; ---------------------------------------------------------------------------
;; Fact type provenance (producer / consumer trees)
;; ---------------------------------------------------------------------------

(s/defschema FactTypeProvenanceCursor
  "The cursor root: the `:input` shape is a `NavigateInput`, but `:side` there is the
   *structural* side at the cursor (`:lhs` / `:rhs` / absent), not a traversal direction —
   that is the top-level `:direction`."
  {:kind (s/eq :cursor)
   :input NavigateInput})

(s/defschema FactTypeProvenanceProductionRoot
  "The rendered-production root: expand this production one layer."
  {:kind (s/eq :production)
   :name s/Str})

(s/defschema FactTypeProvenanceInput
  "Input for `clara.explorer.server.editor.navigate/fact-type-provenance`. `:depth` is extra production
   levels to inline (`0` is the root's immediate production layer) or `:full`; `:ancestors` names
   the productions strictly above the root. Shape violations are the schema's job — the operation
   answers `{:error …}` only for what the schema cannot express (unknown names, an ancestor that
   names no production). `:depth` deliberately stays permissive (`s/Int` or `:full`) so a negative
   integer reaches the operation, which rejects it with `{:error …}`."
  {:node (s/conditional
          #(= :cursor (:kind %)) FactTypeProvenanceCursor
          #(= :production (:kind %)) FactTypeProvenanceProductionRoot)
   :direction (s/enum :producer :consumer)
   :depth (s/cond-pre s/Int (s/eq :full))
   :ancestors [s/Str]})

(s/defschema TypeShortRef
  "A bridge type as the renderer shows it: the full serialized name plus its display form."
  {:name s/Str
   :short s/Str})

(s/defschema FactTypeProvenanceNode
  "One provenance node. `:children` absent means expandable (or stopped by `:cycle?` /
   `:seen?`); `[]` means a known leaf. `:via`, `:vias`, `:matches`, and `:bridge?` need a parent
   fact type, so they are absent at a root production. Nodes are recursive: a fact-type node's
   children are production nodes, and vice versa."
  (s/conditional
   #(= :message (:kind %)) {:kind (s/eq :message)
                            :text s/Str}

   #(= :fact-type (:kind %)) {:kind (s/eq :fact-type)
                              :type s/Str
                              :type-short s/Str
                              (s/optional-key :vias) [(s/enum :insert :retract)]
                              :children [(s/recursive #'FactTypeProvenanceNode)]}

   :else {:kind (s/eq :production)
          :name s/Str
          :ns s/Str
          :type s/Str
          (s/optional-key :unit) s/Str
          (s/optional-key :via) (s/enum :insert :retract :consume)
          (s/optional-key :vias) [(s/enum :insert :retract)]
          (s/optional-key :matches) [TypeShortRef]
          (s/optional-key :bridge?) s/Bool
          (s/optional-key :outputs) (s/eq :unknown)
          :source SourceLoc
          :cycle? s/Bool
          :seen? s/Bool
          (s/optional-key :children) [(s/recursive #'FactTypeProvenanceNode)]}))

(s/defschema FactTypeProvenanceResult
  {:node FactTypeProvenanceNode})

(s/defschema FactTypeProvenanceResponse
  "A `clara.explorer.server.editor.navigate/fact-type-provenance` result: either a
   `FactTypeProvenanceResult` or an error map."
  (s/conditional #(contains? % :error) NavigateError
                 #(contains? % :node) FactTypeProvenanceResult))
