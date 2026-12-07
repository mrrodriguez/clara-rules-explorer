(ns clara.explorer.ns-form-reader-test
  "The shared `(ns …)` grammar. Both projections — `clara.explorer.ns-deps/parse-ns-source` and
  `clara.explorer.server.editor.ns-form` — are tested through this reader, so the cases here are the
  grammar itself: libspec shapes, options, imports, `:refer-clojure`, and the text-level edge
  cases."
  (:require
   [clara.explorer.ns-form-reader :as reader]
   [clojure.test :refer [deftest is testing]]))

(defn- ->model [source] (reader/->ns-form-model source))

(deftest reads-the-namespace-name-test
  (is (= 'my.ns (:ns-name (->model "(ns my.ns)"))))
  (is (= 'my.ns (:ns-name (->model "(clojure.core/ns my.ns)"))))
  (is (nil? (:ns-name (->model "(ns)"))) "a form with no name leaves it nil")
  (testing "docstring and attr-map are skipped, clauses still read"
    (is (= {:ns-name 'my.ns
            :aliases {'s 'clojure.set}
            :as-aliases {}
            :refers {}
            :refer-all []
            :imports []
            :refer-clojure []}
           (->model "(ns ^:no-doc my.ns \"A doc.\" {:author \"x\"} (:require [clojure.set :as s]))"))))
  (testing "unknown tagged literals in metadata or discards do not prevent reading clauses"
    (is (= {'s 'clojure.set}
           (:aliases (->model "(ns my.ns {:meta #custom/tag \"v\"} (:require [clojure.set :as s]))"))))))

(deftest libspec-shapes-test
  (testing "a bare symbol requires without aliasing or referring"
    (is (= [] (:imports (->model "(ns h (:require clojure.set))")))
        "no imports from a require")
    (is (= {} (:aliases (->model "(ns h (:require clojure.set))")))))
  (testing "a `[lib …opts]` vector"
    (is (= {'s 'clojure.set} (:aliases (->model "(ns h (:require [clojure.set :as s]))"))))
    (is (= {'u 'union}
           (-> (->model "(ns h (:require [clojure.set :refer [union] :rename {union u}]))")
               :refers
               (update-vals :name)))
        "a renamed refer maps the local name to the original"))
  (testing "a prefix list written as a list or a vector"
    (doseq [src ["(ns h (:require (clojure [string :as st] [set :as s2])))"
                 "(ns h (:require [clojure [string :as st] [set :as s2]]))"]]
      (is (= {'st 'clojure.string 's2 'clojure.set} (:aliases (->model src))) (pr-str src))))
  (testing "a prefix list whose sub-spec is a bare symbol"
    (is (= {'st 'clojure.string}
           (:aliases (->model "(ns h (:require (clojure [string :as st] map)))"))))
    (is (= [{:ns 'clojure.map :exclude #{} :rename {}}]
           (:refer-all (->model "(ns h (:use (clojure map)))")))
        "the bare symbol becomes a whole-namespace refer, which is where it is observable"))
  (testing "a nested prefix list"
    (is (= {'d 'a.b.c.d} (:aliases (->model "(ns h (:require [a.b [c [d :as d]]]))")))))
  (testing "a plain libspec whose option values are vectors is not a prefix list"
    (is (= {'s 'clojure.set}
           (:aliases (->model "(ns h (:require [clojure.set :as s :refer [union difference]]))"))))))

(deftest refer-forms-test
  (testing "explicit refers map local name to its original"
    (is (= {'union {:ns 'clojure.set :name 'union}
            'difference {:ns 'clojure.set :name 'difference}}
           (:refers (->model "(ns h (:require [clojure.set :refer [union difference]]))")))))
  (testing "`:refer :all` is kept as a namespace, with `:exclude` and `:rename`"
    (is (= [{:ns 'clojure.set :exclude #{} :rename {}}]
           (:refer-all (->model "(ns h (:require [clojure.set :refer :all]))"))))
    (is (= [{:ns 'clojure.set :exclude #{'union} :rename {'difference 'diff}}]
           (:refer-all (->model "(ns h (:require [clojure.set :refer :all :exclude [union] :rename {difference diff}]))")))))
  (testing "a bare `:use` is a refer-all; `:use` with `:only` is an explicit refer"
    (is (= [{:ns 'my.helpers :exclude #{} :rename {}}]
           (:refer-all (->model "(ns h (:use my.helpers))"))))
    (is (= {'join {:ns 'clojure.string :name 'join}}
           (:refers (->model "(ns h (:use [clojure.string :only [join]]))")))))
  (testing "`:as-alias` is recorded apart from `:as`"
    (is (= {'o 'other.ns}
           (:as-aliases (->model "(ns h (:require [other.ns :as-alias o]))"))))
    (is (= {} (:aliases (->model "(ns h (:require [other.ns :as-alias o]))"))))))

(deftest imports-test
  (testing "both `:import` shapes, as written"
    (is (= ['java.util.ArrayList 'java.util.HashMap 'java.lang.StackWalker]
           (:imports (->model "(ns h (:import (java.util ArrayList HashMap) java.lang.StackWalker))"))))
    (is (= ['java.util.zip.ZipFile]
           (:imports (->model "(ns h (:import java.util.zip.ZipFile))"))))))

(deftest refer-clojure-test
  (testing "each clause's option map is kept raw and in form order"
    (is (= [{:exclude ['read-string]}]
           (:refer-clojure (->model "(ns h (:refer-clojure :exclude [read-string]))"))))
    (is (= [{:only ['map]} {:rename {'filter 'f}}]
           (:refer-clojure (->model "(ns h (:refer-clojure :only [map]) (:refer-clojure :rename {filter f}))"))))))

(deftest reader-conditionals-and-bad-input-test
  (testing "the `:clj` branch of a reader conditional is read"
    (is (= {'s 'clojure.set}
           (:aliases (->model "(ns h (:require #?(:clj [clojure.set :as s] :cljs [goog.string :as s])))")))))
  (testing "missing, unreadable, and non-`ns` text yield nil"
    (doseq [src [nil "" "{:a 1}" "(comment leading form)" "(ns h (:require" 42]]
      (is (nil? (->model src)) (pr-str src))))
  (testing "a whole source file reads: only its first form is the ns form"
    (is (= 'my.ns (:ns-name (->model "(ns my.ns)\n(defn f [] 1)\n"))))))

(deftest class-name-helpers-test
  (is (= "java.util" (reader/class-sym->package 'java.util.Date)))
  (is (= "" (reader/class-sym->package 'Date)))
  (is (= 'Date (reader/class-sym->simple-name 'java.util.Date)))
  (is (= 'Date (reader/class-sym->simple-name 'Date))))
