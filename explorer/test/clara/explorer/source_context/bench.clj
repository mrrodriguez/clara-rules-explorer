(ns clara.explorer.source-context.bench
  "Measurement helper for the shared source-context operation.

   The same namespace runs on the JVM (`clojure -M:dev:test -m
   clara.explorer.dev.source-context-bench`) and under babashka
   (`bb bin/source-context-bench.bb`), so the two runtimes are measured by one implementation rather
   than two copied loops.

   One table: the real `->navigation-context` operation per fixture, with a correctness column. A
   whole-file parse is the accepted shape, so there is no reader-only baseline, no restart counter,
   and no seeded-tag count to report."
  (:require [clara.explorer.server.source-context :as source-context]
            [clojure.string :as str]))

(defn- measure-elapsed-ms
  "Call `f`, force its result, and return elapsed milliseconds."
  [f]
  (let [start (System/nanoTime)]
    (f)
    (/ (double (- (System/nanoTime) start)) 1e6)))

(defn- calc-median
  "The median of the numbers in `xs`."
  [xs]
  (let [sorted (vec (sort xs))
        n (count sorted)]
    (if (odd? n)
      (nth sorted (quot n 2))
      (/ (+ (nth sorted (dec (quot n 2)))
            (nth sorted (quot n 2)))
         2.0))))

(defn- ->input
  [{:keys [source cursor production-macros]}]
  {:source source
   :cursor cursor
   :production-macros production-macros})

(defn measure
  "Run one fixture `reps` times and return a measurement row."
  [{:keys [id source expected] :as fixture} {:keys [reps] :or {reps 5}}]
  (let [input (->input fixture)
        _warmup (measure-elapsed-ms #(source-context/->navigation-context input))
        timings (vec (repeatedly reps
                                 (fn []
                                   (measure-elapsed-ms
                                    (fn [] (source-context/->navigation-context input))))))]
    {:id id
     :source-bytes (alength (String/.getBytes source java.nio.charset.StandardCharsets/UTF_8))
     :context-ms-min (apply min timings)
     :context-ms-median (calc-median timings)
     :context-ms-max (apply max timings)
     :ok? (= expected (source-context/->navigation-context input))}))

(defn measure-all
  "Measure every `[name fixture]` in `fixtures`, in order."
  [fixtures & [opts]]
  (mapv (fn [[name fixture]]
          (assoc (measure fixture opts) :fixture name))
        fixtures))

(defn ->header-line
  "The table header for `format-row`."
  []
  (str/join "\t" ["fixture" "source-bytes" "min-ms" "median-ms" "max-ms" "ok"]))

(defn format-row
  [{:keys [fixture source-bytes context-ms-min context-ms-median context-ms-max ok?]}]
  (format "%s\t%d\t%.2f\t%.2f\t%.2f\t%s"
          (name fixture) source-bytes
          (double context-ms-min) (double context-ms-median) (double context-ms-max)
          (if ok? "yes" "no")))

(defn print-run
  "Print the benchmark report. `runtime` is a short label such as \"jvm\" or \"bb\"."
  [runtime fixtures & [opts]]
  (println (format "# ->navigation-context benchmark (%s)" runtime))
  (println (->header-line))
  (doseq [row (measure-all fixtures opts)]
    (println (format-row row))))
