;; Canonical editor resolve-form template. Slurped (never loaded) by
;; `clara.explorer.server.editor.tokens/editor-token-resolve-form`, which
;; fills the two slots in order: caller-ns string, token string. clojure.core
;; plus `String` interop only — no explorer dependency, so it evals on a plain
;; project repl. Symlinked beside the Emacs/Neovim transports, which read it
;; at load; keep every copy byte-identical (the JVM sync test enforces it).
(let [ns-sym (symbol %s)
      the-ns (find-ns ns-sym)
      token-text %s
      ;; Inlined (rather than required from clara.explorer.server.editor.tokens) because this template
      ;; must eval on a plain project repl with no explorer on the classpath. The body is kept
      ;; line-for-line with `clara.explorer.server.editor.tokens/contains-auto-keyword?`; a shared parity
      ;; corpus pins the two copies.
      auto-keyword? (fn [s]
                      (let [^String s (str s)
                            n (.length s)
                            boundary? (fn [i]
                                        (or (zero? i)
                                            (let [p (.charAt s (dec i))]
                                              (or (Character/isWhitespace p)
                                                  (contains? #{\[ \{ \( \) \] \} \" \' \` \~ \@
                                                               \^ \, \; \# \\}
                                                             p)))))
                            skip-string (fn [i]
                                         (loop [j (inc i)]
                                           (cond
                                             (>= j n) n
                                             (= \\ (.charAt s j)) (recur (+ j 2))
                                             (= \" (.charAt s j)) (inc j)
                                             :else (recur (inc j)))))]
                        (loop [i 0]
                          (if (>= i n)
                            false
                            (let [c (.charAt s i)]
                              (cond
                                (= c \") (recur (skip-string i))
                                (= c \\) (recur (min n (+ i 2)))
                                (and (= c \:)
                                     (< (inc i) n)
                                     (= \: (.charAt s (inc i)))
                                     (boundary? i)) true
                                :else (recur (inc i))))))))
      form (binding [*read-eval* false *ns* (or the-ns *ns*)]
             (try (read-string token-text) (catch Exception _ nil)))]
  (cond
    (and (nil? the-ns) (auto-keyword? token-text)) nil
    (symbol? form)
    (let [n (name form)
          ns-part (namespace form)
          target (cond (String/.endsWith n ".")
                       (let [s (subs n 0 (dec (count n)))]
                         (if ns-part (symbol ns-part s) (symbol s)))
                       (and (= n "new") ns-part)
                       (symbol ns-part)
                       :else form)
          v (when the-ns
              (try (ns-resolve the-ns target) (catch Exception _ nil)))]
      (cond (class? v) (Class/.getName v)
            (var? v) (str (symbol (str (ns-name (:ns (meta v)))) (name target)))
            :else (str form)))
    (keyword? form) (str form)
    (nil? form) nil
    (or (vector? form) (map? form)) (pr-str form)
    :else token-text))
