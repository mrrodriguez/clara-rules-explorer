(ns clara.explorer.server.source-locate-test
  "Shared source-root locator tests; runs on both the JVM (`make test`) and babashka
   (`make test-source-context-bb`)."
  (:require [clara.explorer.server.schema :as schema]
            [clara.explorer.server.source-locate :as source-locate]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [schema.core :as s])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- delete-tree!
  [^File f]
  (when (.exists f)
    (when (and (.isDirectory f)
               (not (Files/isSymbolicLink (.toPath f))))
      (doseq [^File child (.listFiles f)]
        (delete-tree! child)))
    (.delete f)))

(defn- make-scratch-dir
  "Create a fresh scratch directory under `target/tmp/source-locate-test/`."
  [label]
  (let [base (io/file "target" "tmp" "source-locate-test")
        dir (io/file base (format "%s-%d" label (System/nanoTime)))]
    (.mkdirs dir)
    dir))

(defn- write-fixture!
  [^File root rel-path content]
  (let [f (io/file root rel-path)]
    (.mkdirs (.getParentFile f))
    (spit f content)
    (.getPath f)))

(deftest ns-munging-turns-dots-into-slashes-and-hyphens-into-underscores
  (is (= "example_ruleset/reports/memory/core"
         (source-locate/ns->relative-path "example-ruleset.reports.memory.core")))
  (is (= "single" (source-locate/ns->relative-path "single"))))

(deftest find-candidates-orders-by-root-depth-and-path-and-respects-skip-dirs
  (let [base (make-scratch-dir "candidates")]
    (try
      (let [first-root (io/file base "first")
            second-root (io/file base "second")
            deep (write-fixture! first-root "repo/modules/src/my_ns/core.clj" "(ns my-ns.core)")
            shallow-b (write-fixture! first-root "b-repo/src/my_ns/core.clj" "(ns my-ns.core)")
            shallow-a (write-fixture! first-root "a-repo/src/my_ns/core.cljc" "(ns my-ns.core)")
            built (write-fixture! first-root "repo/target/my_ns/core.clj" "(ns my-ns.core)")
            _out (write-fixture! first-root "repo/out/my_ns/core.clj" "(ns my-ns.core)")
            _nm (write-fixture! first-root "repo/node_modules/my_ns/core.clj" "(ns my-ns.core)")
            _dot (write-fixture! first-root "repo/.cpcache/my_ns/core.clj" "(ns my-ns.core)")
            _other (write-fixture! first-root "repo/src/not_my_ns/core.clj" "(ns not-my-ns.core)")
            in-second (write-fixture! second-root "src/my_ns/core.clj" "(ns my-ns.core)")]
        (testing "default skips build/vendor and dot-directories; root order beats depth"
          (is (= [shallow-a shallow-b deep in-second]
                 (source-locate/find-candidates
                  "my-ns.core"
                  [(.getPath first-root) (.getPath second-root)]
                  nil))))
        (testing "empty skip-directories includes target/out/node_modules but still skips dot-dirs"
          (let [found (set (source-locate/find-candidates "my-ns.core" [(.getPath first-root)] []))]
            (is (contains? found built))
            (is (not (some #(.contains ^String % ".cpcache") found)))))
        (testing "custom skip-directories replaces defaults"
          (let [found (set (source-locate/find-candidates "my-ns.core" [(.getPath first-root)] ["b-repo"]))]
            (is (contains? found built))
            (is (not (contains? found shallow-b)))))
        (testing "missing or non-directory roots are ignored"
          (is (= [] (source-locate/find-candidates
                     "my-ns.core"
                     [(.getPath (io/file base "missing")) shallow-a]
                     nil)))))
      (finally
        (delete-tree! base)))))

(deftest find-candidates-skips-symlinked-subdirectories-but-enters-symlinked-root
  (let [base (make-scratch-dir "symlinks")]
    (try
      (let [real-root (io/file base "real")
            outside (io/file base "outside")
            real-file (write-fixture! real-root "src/my/ns.clj" "(ns my.ns)")
            _outside-file (write-fixture! outside "src/my/ns.clj" "(ns my.ns)")
            sub-link (io/file real-root "linked-sub")
            root-link (io/file base "linked-root")
            attrs (make-array FileAttribute 0)]
        (Files/createSymbolicLink (.toPath sub-link) (.toAbsolutePath (.toPath outside)) attrs)
        (Files/createSymbolicLink (.toPath root-link) (.toAbsolutePath (.toPath real-root)) attrs)
        (is (= [real-file]
               (source-locate/find-candidates "my.ns" [(.getPath real-root)] nil)))
        (is (= [(.getPath (io/file root-link "src/my/ns.clj"))]
               (source-locate/find-candidates "my.ns" [(.getPath root-link)] nil))))
      (finally
        (delete-tree! base)))))

(deftest locate-production-validates-ns-form-and-returns-opening-position
  (let [base (make-scratch-dir "locate")]
    (try
      (let [root (io/file base "roots")
            _wrong (write-fixture! root "a-wrong/src/demo_ns/core.clj"
                                   "(ns other.ns)\n(r/defrule rule-a [A] => 1)\n")
            _commented (write-fixture! root "b-commented/src/demo_ns/core.clj"
                                       ";; (ns demo-ns.core)\n(comment (ns demo-ns.core))\n#_(ns demo-ns.core)\n(ns still-other.ns)\n")
            right (write-fixture! root "c-right/modules/src/demo_ns/core.clj"
                                  (str "(ns ^:no-doc demo-ns.core)\n"
                                       "(def broken [1 2)\n"
                                       "(let [s \"日本語 😀\"] (r/defrule rule-a [A] => 1))\n"))
            cond-ns (write-fixture! root "d-cond/src/cond_ns/core.cljc"
                                    "#?(:clj (clojure.core/ns cond-ns.core))\n(d/defdata rule-b [A] => 1)\n")
            ns-only (write-fixture! root "e-only/src/empty_ns/core.clj"
                                    "(ns empty-ns.core)\n(def x 1)\n")]
        (testing "skips shallower wrong-ns files and returns exact file, line, and code-point column"
          (let [res (source-locate/locate-production
                     {:roots [(.getPath root)]
                      :production "demo-ns.core/rule-a"})]
            (is (= {:file right :line 3 :column 18} res))
            (is (nil? (s/check schema/LocateProductionResponse res)))))
        (testing "supports reader-conditional clojure.core/ns and custom production macros"
          (let [res (source-locate/locate-production
                     {:roots [(.getPath root)]
                      :production "cond-ns.core/rule-b"
                      :production-macros {"defdata" :rule}})]
            (is (= {:file cond-ns :line 2 :column 1} res))
            (is (nil? (s/check schema/LocateProductionResponse res)))))
        (testing "distinguishes a matching namespace file with a missing production from an unlocated namespace"
          (let [res (source-locate/locate-production
                     {:roots [(.getPath root)]
                      :production "empty-ns.core/missing-rule"})]
            (is (= {:file ns-only :position-error :not-found} res))
            (is (nil? (s/check schema/LocateProductionResponse res)))))
        (testing "supports ns-only lookup when :production is omitted"
          (let [res (source-locate/locate-production
                     {:roots [(.getPath root)]
                      :ns "empty-ns.core"})]
            (is (= {:file ns-only} res))
            (is (nil? (s/check schema/LocateProductionResponse res)))))
        (testing "returns :not-found when no file declares the namespace"
          (let [res (source-locate/locate-production
                     {:roots [(.getPath root)]
                      :production "no.such.ns/rule-a"})]
            (is (= {:error :not-found} res))
            (is (nil? (s/check schema/LocateProductionResponse res))))))
      (finally
        (delete-tree! base)))))
