(ns clara.explorer.source-context.bench
  "Measurement helpers for the shared source-context reader.

   The same namespace runs on the JVM (`clojure -M:dev:test -m
   clara.explorer.dev.source-context-bench`) and under babashka
   (`bb bin/source-context-bench.bb`), so the two runtimes are measured by one
   implementation rather than two copied loops.

   Two things are measured over the same fixtures: the real
   `->navigation-context` operation (with reader-restart diagnostics) and the
   full-file `parse-string-all` reader baseline, so operation cost is never
   confused with a reader-only number."
  (:require [clara.explorer.server.source-context :as source-context]
            [clojure.string :as str]
            [edamame.core :as edamame]))

(def ^:private parse-options
  "Reader options for the large fixtures: read the full Clojure surface (`:all`),
   pick the `:clj` branch of reader conditionals, and expand `::kw` against the
   fixture namespace.

   `:all` enables edamame's `:read-eval` option. In edamame that option does not
   evaluate the form: it reads `#=(…)` as `(edamame.core/read-eval …)`, so it is
   safe for source analysis."
  {:all true
   :read-cond :allow
   :features #{:clj}
   :auto-resolve (fn [_alias] 'big.ns)})

(defn- get-used-bytes
  "Bytes currently retained by the runtime."
  []
  (let [runtime (Runtime/getRuntime)]
    (- (.totalMemory runtime) (.freeMemory runtime))))

(defn- measure-elapsed-ms
  "Call `f`, force its result, and return elapsed milliseconds."
  [f]
  (let [start (System/nanoTime)]
    (f)
    (/ (double (- (System/nanoTime) start)) 1e6)))

(defn- median-of
  "The median of the numbers in `xs`."
  [xs]
  (let [sorted (vec (sort xs))
        n (count sorted)]
    (if (odd? n)
      (nth sorted (quot n 2))
      (/ (+ (nth sorted (dec (quot n 2)))
            (nth sorted (quot n 2)))
         2.0))))

(defn- parse-once
  "Parse every top-level form in `source` with the benchmark reader options."
  [source]
  (edamame/parse-string-all source parse-options))

(defn measure
  "Parse one fixture `reps` times and return a measurement row.

   `:forms` counts the top-level forms in the parsed source; `:retained-kb` is
   the retained-memory delta while holding the parsed forms. The row is
   intentionally data, so a caller can print it or assert on it."
  [{:keys [id source] :or {id "<unnamed>"}} {:keys [reps] :or {reps 5}}]
  (let [_warmup (parse-once source)
        timings (vec (repeatedly reps #(measure-elapsed-ms (fn [] (count (parse-once source))))))
        before (do (System/gc)
                   (get-used-bytes))
        forms (parse-once source)
        after (do (System/gc)
                  (get-used-bytes))]
    {:id id
     :source-bytes (alength (.getBytes ^String source java.nio.charset.StandardCharsets/UTF_8))
     :forms (count forms)
     :parse-ms-min (apply min timings)
     :parse-ms-median (median-of timings)
     :parse-ms-max (apply max timings)
     :retained-kb (long (/ (max 0 (- after before)) 1024.0))}))

(defn measure-all
  "Measure every `[name fixture]` in `fixtures`, in order."
  [fixtures & [opts]]
  (mapv (fn [[name fixture]]
          (assoc (measure (assoc fixture :id (name fixture)) opts)
                 :fixture name))
        fixtures))

(defn header-line
  "The table header for `format-row`."
  []
  (str/join "\t" ["fixture" "source-bytes" "forms" "min-ms" "median-ms" "max-ms" "retained-kb"]))

(defn format-row
  [{:keys [fixture source-bytes forms parse-ms-min parse-ms-median parse-ms-max retained-kb]}]
  (format "%s\t%d\t%d\t%.2f\t%.2f\t%.2f\t%d"
          (name fixture) source-bytes forms
          (double parse-ms-min) (double parse-ms-median) (double parse-ms-max)
          retained-kb))

(defn- print-reader-run [runtime fixtures opts]
  (println (format "# source-context reader benchmark (%s, edamame)" runtime))
  (println (header-line))
  (doseq [row (measure-all fixtures opts)]
    (println (format-row row))))

(defn- invoke-once [fixture diagnostics]
  (reset! diagnostics {})
  (binding [source-context/*diagnostics* diagnostics]
    (source-context/->navigation-context
     {:source (:source fixture)
      :cursor (:cursor fixture)
      :production-macros (:production-macros fixture)})))

(defn- measure-context
  [{:keys [id source cursor expected production-macros] :or {id "<unnamed>"}}
   {:keys [reps] :or {reps 5}}]
  (let [fixture {:source source
                 :cursor cursor
                 :production-macros production-macros
                 :expected expected}
        diagnostics (atom {})
        _warmup (invoke-once fixture diagnostics)
        timings (vec (repeatedly reps
                                 #(measure-elapsed-ms
                                   (fn [] (invoke-once fixture diagnostics)))))
        result (invoke-once fixture diagnostics)]
    {:id id
     :source-bytes (alength (.getBytes ^String source java.nio.charset.StandardCharsets/UTF_8))
     :context-ms-min (apply min timings)
     :context-ms-median (median-of timings)
     :context-ms-max (apply max timings)
     :reader-restarts (or (:reader-restarts @diagnostics) 0)
     :seeded-tags (or (:seeded-tags @diagnostics) 0)
     :recovered? (true? (:recovered? @diagnostics))
     :ok? (= expected result)}))

(defn- measure-contexts
  [fixtures opts]
  (mapv (fn [[name fixture]] (assoc (measure-context fixture opts) :fixture name))
        fixtures))

(defn- context-header-line []
  (str/join "\t" ["fixture" "source-bytes" "min-ms" "median-ms" "max-ms"
                  "restarts" "seeded" "recovered" "ok"]))

(defn- context-format-row
  [{:keys [fixture source-bytes context-ms-min context-ms-median context-ms-max
           reader-restarts seeded-tags recovered? ok?]}]
  (format "%s\t%d\t%.2f\t%.2f\t%.2f\t%d\t%d\t%s\t%s"
          (name fixture) source-bytes
          (double context-ms-min) (double context-ms-median) (double context-ms-max)
          reader-restarts seeded-tags (if recovered? "yes" "no") (if ok? "yes" "no")))

(defn- print-context-run [runtime fixtures opts]
  (println (format "# ->navigation-context benchmark (%s)" runtime))
  (println (context-header-line))
  (doseq [row (measure-contexts fixtures opts)]
    (println (context-format-row row))))

(defn print-run
  "Print both benchmark reports. `runtime` is a short label such as \"jvm\" or \"bb\"."
  [runtime fixtures & [opts]]
  (print-context-run runtime fixtures opts)
  (println)
  (print-reader-run runtime fixtures opts))
