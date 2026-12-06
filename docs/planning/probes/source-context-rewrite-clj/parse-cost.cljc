;; Probe: cost of a whole-file rewrite-clj parse plus cursor lookup, against the
;; current edamame-based `->navigation-context`, over the shared large fixtures.
;;
;; Supports docs/planning/repl-free-navigation-editor-unification-progress.md
;; §14.2 and §14.4. The JVM run also reports bytes allocated per call (short-lived garbage,
;; not retained memory).
;;
;; Run from explorer/:
;;   bb --classpath src:test:test-resources \
;;     ../docs/planning/probes/source-context-rewrite-clj/parse-cost.cljc
;;
;;   clojure -Sdeps '{:deps {rewrite-clj/rewrite-clj {:mvn/version "1.3.59"}}}' -M:test \
;;     -e '(load-file "../docs/planning/probes/source-context-rewrite-clj/parse-cost.cljc")'
;;
;; The edamame column disappears once step 2b deletes that implementation.

(require '[clara.explorer.server.source-context :as source-context]
         '[clara.explorer.source-context.corpus :as corpus]
         '[rewrite-clj.node :as n]
         '[rewrite-clj.parser :as p])

(defn- covers? [node line column]
  (let [{:keys [row col end-row end-col]} (meta node)]
    (and row
         (or (< row line) (and (= row line) (<= col column)))
         (or (> end-row line) (and (= end-row line) (<= column end-col))))))

(defn- innermost-at
  "Innermost node covering the 1-based `line`/UTF-16 `column`. The fixtures'
   cursors are ASCII, so the public column is also the UTF-16 column here."
  [root line column]
  (loop [node root]
    (if-let [child (when (n/inner? node)
                     (some #(when (covers? % line column) %) (n/children node)))]
      (recur child)
      node)))

(defn- allocated-bytes []
  #?(:bb nil
     :clj (let [bean (java.lang.management.ManagementFactory/getThreadMXBean)]
            (.getThreadAllocatedBytes ^com.sun.management.ThreadMXBean bean
                                      (.getId (Thread/currentThread))))))

(defn- measure [f]
  (let [before (allocated-bytes)
        start (System/nanoTime)
        result (f)
        elapsed-ms (/ (- (System/nanoTime) start) 1e6)
        after (allocated-bytes)]
    {:ms elapsed-ms
     :alloc-mb (when before (/ (- after before) 1e6))
     :result result}))

(defn- median-run [f]
  (dotimes [_ 10] (f))
  (let [runs (sort-by :ms (repeatedly 7 #(measure f)))]
    (nth runs 3)))

(defn- fmt [{:keys [ms alloc-mb]}]
  (if alloc-mb
    (format "%6.1f ms %6.0f MB" ms alloc-mb)
    (format "%6.1f ms" ms)))

(let [fixtures (corpus/->large-fixtures)
      macros {"defrule" :rule "defquery" :query}]
  (println #?(:bb "runtime: bb" :clj "runtime: JVM"))
  (doseq [k [:realistic-10k-early :realistic-10k-mid :realistic-10k :multibyte-10k :argv-stress]]
    (let [{:keys [source cursor]} (get fixtures k)
          {:keys [line column]} cursor
          rewrite (median-run #(n/string (innermost-at (p/parse-string-all source) line column)))
          current (median-run #(:token (source-context/->navigation-context
                                        {:source source :cursor cursor :production-macros macros})))]
      (println (format "%-20s %9d bytes | rewrite-clj %s -> %-12s | edamame op %s -> %s"
                       (name k) (count source)
                       (fmt rewrite) (:result rewrite)
                       (fmt current) (:result current))))))
