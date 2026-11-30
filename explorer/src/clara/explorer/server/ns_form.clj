(ns ^{:clara-rules-explorer/bb-loaded true} clara.explorer.server.ns-form
  "Lexical helpers for editor tokens that carry auto-resolved keywords (`::name`, `::alias/name`).

  A `::` keyword only reads correctly when the caller's namespace is available: the reader expands
  it against `*ns*`, so reading it anywhere else silently produces a keyword in the wrong
  namespace. Both the JVM client and the babashka runtime therefore need to recognize the
  situation without invoking a reader, which is what `contains-auto-keyword?` is for. Strings and
  character literals are skipped so `[:x \"a::b\"]` is not mistaken for an auto-resolved keyword.

  Only the scanner lives here; the static `ns`-form resolver is not implemented yet.")

(def ^:private token-boundary-chars
  "Characters that end a token, so a following `::` starts an auto-resolved keyword: whitespace
  plus the reader's terminating macros and collection delimiters."
  #{\( \) \[ \] \{ \} \" \' \` \~ \@ \^ \, \; \# \\})

(defn- skip-string
  "Index after the string literal whose opening quote is at I, or N when unterminated."
  ^long [^String s ^long i]
  (let [n (.length s)]
    (loop [j (inc i)]
      (cond
        (>= j n) n
        (= \\ (.charAt s j)) (recur (+ j 2))
        (= \" (.charAt s j)) (inc j)
        :else (recur (inc j))))))

(defn- token-start?
  "True when a `::` at I starts a token: at the start of S, after whitespace, or after one of the
  reader's terminating macros/delimiters."
  [^String s ^long i]
  (or (zero? i)
      (let [previous (.charAt s (dec i))]
        (or (Character/isWhitespace previous)
            (contains? token-boundary-chars previous)))))

(defn contains-auto-keyword?
  "True when S contains an auto-resolved keyword (`::name` / `::alias/name`) outside string and
  character literals. The `::` must start a token, so a `::` embedded in a longer token is not
  reported."
  [s]
  (let [^String s (str s)
        n (.length s)]
    (loop [i 0]
      (if (>= i n)
        false
        (let [c (.charAt s i)]
          (cond
            (= c \") (recur (skip-string s i))

            ;; Character literal: skip the character it denotes (`\x`, `\newline`, `\u0041`).
            (= c \\) (recur (min n (+ i 2)))

            (and (= c \:)
                 (< (inc i) n)
                 (= \: (.charAt s (inc i)))
                 (token-start? s i))
            true

            :else (recur (inc i))))))))
