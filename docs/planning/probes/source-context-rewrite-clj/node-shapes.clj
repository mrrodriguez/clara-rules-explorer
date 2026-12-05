;; Probe: rewrite-clj gives every construct that the edamame-based
;; `clara.explorer.server.source-context` needed custom machinery for as an
;; ordinary positioned CST node.
;;
;; Supports docs/planning/repl-free-navigation-editor-unification-plan-updates.md
;; §2. Each case prints the significant children with their `:row`/`:col`/
;; `:end-col` metadata (end-exclusive, UTF-16 columns), or the parse error.
;;
;; Run from explorer/ (bb bundles rewrite-clj; no classpath needed):
;;   bb ../docs/planning/probes/source-context-rewrite-clj/node-shapes.clj

(require '[rewrite-clj.node :as n]
         '[rewrite-clj.parser :as p])

(defn- position [node]
  (select-keys (meta node) [:row :col :end-row :end-col]))

(defn- print-tree [node depth]
  (println (apply str (repeat depth "  "))
           (n/tag node) (pr-str (n/string node)) (position node))
  (when (n/inner? node)
    (doseq [child (n/children node)
            :when (not (n/whitespace-or-comment? child))]
      (print-tree child (inc depth)))))

(defn- show [source]
  (println "\n;;" (pr-str source))
  (try
    (doseq [child (n/children (p/parse-string-all source))
            :when (not (n/whitespace-or-comment? child))]
      (print-tree child 1))
    (catch Exception e
      (println "  THROWS:" (ex-message e)))))

(println "bb node predicates:"
         (sort (filter #(re-find #"\?$" (str %)) (keys (ns-publics 'rewrite-clj.node)))))
(println "bb parser fns:" (sort (keys (ns-publics 'rewrite-clj.parser))))

;; Unknown tagged literal: no reader registration, no restarts.
(show "[#foo/bar {:a 1} ::a]")
;; Reader conditionals: no feature selection needed to locate a child.
(show "[#?(:cljs ::b) ::a]")
(show "[#?@(:clj [::x ::y]) ::a]")
(show "#?(:clj (defrule r [A]) :cljs x)")
;; Discard: an `:uneval` node, not an elided child.
(show "[#_Ignored Application]")
;; Metadata: the value is a child of the `:meta` node.
(show "[^{:a 1} Thing]")
(show "(defrule ^:no-doc ^{:x 1} r [A])")
;; Named/octal/Unicode character literals are single tokens.
(show "(\\newline \\o101 \\u00e9 \"x\")")
;; Maps and sets keep source order (no hash-order reconstruction).
(show "{:z 1 :y 2 :x 3 :w 4 :v 5 :u 6 :t 7 :s 8 :r 9 ::q 10}")
(show "#{::c ::b ::a}")
;; Other dispatch syntax, including `#=`, which is never evaluated.
(show "[#=(foo) #\"re\" #::{:a 1} #(inc %) @x #'v `(a ~b)]")
;; Strings: single-line strings are `:token`, multi-line strings `:multi-line`.
(show "[\"one\" \"multi\nline\" ::a :b sym 12 \\c]")
;; Columns are UTF-16 units: `😀a` spans col 2..5, the same as edamame.
(show "(😀a)")
;; CRLF: rows/cols are right, but node strings normalize to `\n`, so returned
;; text must be sliced from the original source.
(let [source "(ns a)\r\n(defrule r\r\n\t[::x])"]
  (show source)
  (println "  n/string round-trips CRLF?" (= source (n/string (p/parse-string-all source)))))
;; Incomplete input still throws; recovery stays our job.
(show "(defrule r [A (= x 1)")
(show "(defrule r [A \"unterminated")
