;;; clara-explorer-test.el --- ERT unit tests for clara-explorer -*- lexical-binding: t; -*-

(require 'ert)
(require 'cl-lib)
;; Make test/ discoverable for both plain emacs (Makefile adds it) and eldev.
;; eldev loads test files with load-file-name set to the test file itself.
(when load-file-name
  (add-to-list 'load-path (file-name-directory load-file-name)))
;; Fallback when load-file-name is nil (e.g. batch load via -l): add ./test
(add-to-list 'load-path (expand-file-name "test" (file-name-directory (or load-file-name default-directory))))
(add-to-list 'load-path (expand-file-name "." (file-name-directory (or load-file-name default-directory))))
(require 'test-helper)
(require 'clara-explorer)

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defconst test--scratch-dir
  (expand-file-name "target/tmp"
                    (file-name-directory
                     (or load-file-name buffer-file-name default-directory)))
  "Repo-local scratch directory for tests that need a real file.")

(defun test--make-ctx-hash (&rest kvs)
  "Build a parseedn-shaped hash-table from KVS (keyword/value pairs)."
  (let ((h (make-hash-table :test 'equal)))
    (while kvs (puthash (pop kvs) (pop kvs) h))
    h))

;; ---------------------------------------------------------------------------
;; EDN transport
;; ---------------------------------------------------------------------------

(ert-deftest edn-value-strips-text-properties ()
  (should (equal (clara-explorer--edn-value (propertize "hello" 'face 'bold)) "\"hello\""))
  (should (equal (clara-explorer--edn-value (propertize "a/b" 'fontified t)) "\"a/b\"")))

(ert-deftest edn-value-symbol-strips-properties ()
  (should (equal (clara-explorer--edn-value :lhs) ":lhs")))

(ert-deftest edn-value-prints-vectors-element-wise ()
  (should (equal (clara-explorer--edn-value ["a" "b"]) "[\"a\" \"b\"]"))
  (should (equal (clara-explorer--edn-value [:a :b]) "[:a :b]"))
  (should (equal (clara-explorer--edn-value []) "[]"))
  (should (equal (clara-explorer--edn-value (vector (propertize "a" 'face 'bold)))
                 "[\"a\"]")))

(ert-deftest edn-map-propertized-strings-are-clean ()
  (let ((m (clara-explorer--edn-map (list :production (propertize "ns/rule" 'face 'bold) :side :lhs :caller-ns (propertize "ns" 'fontified t) :token "Tok"))))
    (should-not (string-match-p "fontified" m))
    (should-not (string-match-p "#(" m))
    (should (string-match-p ":production \"ns/rule\"" m))))

(ert-deftest choose-target-handles-vector-targets ()
  (let* ((t1 (let ((h (make-hash-table :test 'equal))) (puthash :name "a/b" h) h))
         (t2 (let ((h (make-hash-table :test 'equal))) (puthash :name "c/d" h) h))
         (vec (vector t1 t2)))
    ;; should not signal wrong-type-argument listp
    (should (equal (length (if (vectorp vec) (append vec nil) vec)) 2))
    ;; choose-or-jump single vector and multi vector (mock completing-read for multi)
    (cl-letf (((symbol-function 'clara-explorer--goto) (lambda (_t &optional _no-push) nil))
              ((symbol-function 'completing-read) (lambda (_prompt coll &rest _r) (car coll))))
      (should (progn (clara-explorer--choose-or-jump :consumer "X" vec) t))
      (should (progn (clara-explorer--choose-or-jump :consumer "X" (vector t1)) t)))))

;; ---------------------------------------------------------------------------
;; Cursor conversion, buffer snapshot, and shared navigation-context adapter
;; ---------------------------------------------------------------------------

(ert-deftest cursor-position-counts-code-points-not-bytes-or-display-columns ()
  "Contract: 1-based lines and 1-based Unicode code-point columns."
  (with-temp-buffer
    (insert "abc\n\tApplication\n日本語 😀 e\u0301 End\n")
    ;; Line 1: ASCII start and end-of-line insertion column (count + 1)
    (goto-char (point-min))
    (should (equal '(1 . 1) (clara-explorer--cursor-position)))
    (end-of-line)
    (should (equal '(1 . 4) (clara-explorer--cursor-position)))
    ;; Line 2: tab is 1 code point, not 8 display columns
    (forward-line 1)
    (search-forward "Application")
    (goto-char (match-beginning 0))
    (should (equal '(2 . 2) (clara-explorer--cursor-position)))
    ;; Line 3: 日本語 (3) + space (1) + 😀 (1) + space (1) + e + U+0301 (2) + space (1) = 9
    (forward-line 1)
    (search-forward "End")
    (goto-char (match-beginning 0))
    (should (equal '(3 . 10) (clara-explorer--cursor-position)))
    ;; Round-trip back to Emacs point on the same line
    (let* ((pos (clara-explorer--cursor-position))
           (line (car pos))
           (col (cdr pos)))
      (goto-char (point-min))
      (forward-line (1- line))
      (goto-char (+ (line-beginning-position) (1- col)))
      (should (looking-at-p "End")))))

(ert-deftest buffer-source-and-cursor-snapshot-unsaved-and-narrowed-buffers ()
  "Unsaved edits and text outside narrowing must be included with true line numbers."
  (let* ((file (expand-file-name "snapshot-unsaved.clj" test--scratch-dir))
         (buf nil))
    (make-directory test--scratch-dir t)
    (with-temp-file file
      (insert "(ns disk.ns)\n(r/defrule disk-rule [DiskType] => 1)\n"))
    (unwind-protect
        (progn
          (setq buf (find-file-noselect file))
          (with-current-buffer buf
            ;; Modify without saving and add text properties
            (erase-buffer)
            (insert (propertize "(ns unsaved.ns)\n;; 😀\n(r/defrule live-rule [LiveType] => 1)\n"
                                'face 'bold))
            ;; Narrow to line 3 only
            (goto-char (point-min))
            (forward-line 2)
            (narrow-to-region (point) (line-end-position))
            (search-forward "LiveType")
            (goto-char (match-beginning 0))
            (let ((src (clara-explorer--buffer-source))
                  (pos (clara-explorer--cursor-position)))
              (should (equal "(ns unsaved.ns)\n;; 😀\n(r/defrule live-rule [LiveType] => 1)\n"
                             src))
              (should-not (text-properties-at 0 src))
              (should (equal '(3 . 23) pos)))))
      (when (buffer-live-p buf)
        (with-current-buffer buf (set-buffer-modified-p nil))
        (kill-buffer buf))
      (when (file-exists-p file) (delete-file file)))))

(ert-deftest context-calls-shared-navigation-context-and-unpacks-fields ()
  (with-temp-buffer
    (insert "(ns my.ns)\n(r/defrule my-rule [Application] => 1)\n")
    (goto-char (point-min))
    (search-forward "Application")
    (goto-char (match-beginning 0))
    (let (captured)
      (cl-letf (((symbol-function 'clara-explorer--navigation-context)
                 (lambda (source line column transport conn)
                   (setq captured (list source line column transport conn))
                   (test--make-ctx-hash :production "my.ns/my-rule"
                                        :kind :rule
                                        :side :lhs
                                        :caller-ns "my.ns"
                                        :ns-form "(ns my.ns)"
                                        :token "Application"))))
        (let ((ctx (clara-explorer--context 'nrepl 'conn)))
          (should (equal (list "(ns my.ns)\n(r/defrule my-rule [Application] => 1)\n"
                               2 21 'nrepl 'conn)
                         captured))
          (should (equal "my.ns/my-rule" (plist-get ctx :production)))
          (should (eq :rule (plist-get ctx :kind)))
          (should (eq :lhs (plist-get ctx :side)))
          (should (equal "my.ns" (plist-get ctx :caller-ns)))
          (should (equal "(ns my.ns)" (plist-get ctx :ns-form)))
          (should (equal "Application" (plist-get ctx :token))))))))

(ert-deftest context-uses-caller-ns-from-navigation-context-even-when-connected ()
  "`:caller-ns' and `:ns-form' come from the shared operation, never CIDER ns helpers."
  (with-temp-buffer
    (insert "(ns buffer.ns)\n(r/defrule r [X] => 1)\n")
    (cl-letf (((symbol-function 'cider-current-ns)
               (lambda (&rest _) (error "must not ask CIDER for caller-ns")))
              ((symbol-function 'cider-get-ns-name)
               (lambda (&rest _) (error "must not ask CIDER for ns name")))
              ((symbol-function 'clara-explorer--navigation-context)
               (lambda (&rest _)
                 (test--make-ctx-hash :production "buffer.ns/r"
                                      :kind :rule
                                      :side :lhs
                                      :caller-ns "buffer.ns"
                                      :ns-form "(ns buffer.ns)"
                                      :token "X"))))
      (let ((ctx (clara-explorer--context 'nrepl 'conn)))
        (should (equal "buffer.ns" (plist-get ctx :caller-ns)))
        (should (equal "(ns buffer.ns)" (plist-get ctx :ns-form)))))))

(ert-deftest prepare-query-messages-navigation-context-errors ()
  (dolist (case '((:invalid-cursor . "outside the buffer")
                  (:unreadable-source . "could not be read")
                  (:navigation-context-failed . "navigation-context failed")))
    (let (msg)
      (cl-letf (((symbol-function 'cider-connected-p) (lambda () nil))
                ((symbol-function 'clara-explorer--navigation-context)
                 (lambda (&rest _) (test--make-ctx-hash :error (car case))))
                ((symbol-function 'message)
                 (lambda (fmt &rest args) (setq msg (apply #'format fmt args))))
                (clara-explorer-transport 'bb))
        (should-not (clara-explorer--prepare-query))
        (should (string-match-p (cdr case) msg)))))
  ;; Absent :token is not an error — reports "not on a fact type"
  (let (msg)
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () nil))
              ((symbol-function 'clara-explorer--navigation-context)
               (lambda (&rest _) (test--make-ctx-hash :caller-ns "my.ns" :ns-form "(ns my.ns)")))
              ((symbol-function 'message)
               (lambda (fmt &rest args) (setq msg (apply #'format fmt args))))
              (clara-explorer-transport 'bb))
      (should-not (clara-explorer--prepare-query))
      (should (equal "not on a fact type" msg)))))

(ert-deftest navigate-consumer-rejects-query-from-shared-context ()
  (let (msg dispatched)
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () nil))
              ((symbol-function 'clara-explorer--navigation-context)
               (lambda (&rest _)
                 (test--make-ctx-hash :production "ns/my-q"
                                      :kind :query
                                      :side :lhs
                                      :caller-ns "ns"
                                      :ns-form "(ns ns)"
                                      :token "Application")))
              ((symbol-function 'clara-explorer--op-result)
               (lambda (&rest _) (setq dispatched t) nil))
              ((symbol-function 'message)
               (lambda (fmt &rest args) (setq msg (apply #'format fmt args))))
              (clara-explorer-transport 'bb))
      (clara-explorer--navigate :rhs)
      (should (equal "queries have no RHS" msg))
      (should-not dispatched))))

;; ---------------------------------------------------------------------------
;; Source-context transport (stdin pipe, chunking, redaction)
;; ---------------------------------------------------------------------------

(ert-deftest bb-navigation-context-uses-stdin-not-argv ()
  "The whole-buffer request must arrive on a stdin pipe; argv carries only the op flag."
  (let (captured-command captured-connection captured-coding captured-request)
    (cl-letf (((symbol-function 'clara-explorer--bb-script) (lambda () "/p/editor-client.bb"))
              ((symbol-function 'file-readable-p) (lambda (_f) t))
              ((symbol-function 'make-process)
               (lambda (&rest plist)
                 (setq captured-command (plist-get plist :command))
                 (setq captured-connection (plist-get plist :connection-type))
                 (setq captured-coding (plist-get plist :coding))
                 (with-current-buffer (plist-get plist :buffer)
                   (insert "{:kind :rule}"))
                 'fake-process))
              ((symbol-function 'process-send-string)
               (lambda (_proc string) (setq captured-request string)))
              ((symbol-function 'process-send-eof) (lambda (_proc) t))
              ((symbol-function 'process-live-p) (lambda (_proc) nil))
              ((symbol-function 'process-exit-status) (lambda (_proc) 0))
              ((symbol-function 'parseedn-read-str)
               (lambda (s) (list :decoded s))))
      (should (equal '(:decoded "{:kind :rule}")
                     (clara-explorer--bb-navigation-context "{:source \"…\"}"))))
    (should (equal '("bb" "/p/editor-client.bb" "--navigation-context") captured-command))
    (should (eq 'pipe captured-connection))
    (should (eq 'utf-8-unix captured-coding))
    (should (equal "{:source \"…\"}" captured-request))))

(ert-deftest navigation-context-request-round-trips-hostile-source ()
  "Quotes, backslashes, control characters, CRLF, and multibyte text survive EDN."
  (skip-unless (test-helper--parseedn-real-p))
  (let* ((print-escape-control-characters t)
         (print-escape-nonascii t)
         (source (concat "quote\" backslash\\ newline\ntab\tcontrol\u0001 cr\r\n"
                         "nul\u0000 backspace\u0008 formfeed\u000c\n"
                         "multibyte 日本語 😀 combining e\u0301"))
         (request (clara-explorer--navigation-context-request source 12 34))
         (parsed (parseedn-read-str request))
         (cursor (gethash :cursor parsed))
         (macros (gethash :production-macros parsed)))
    (should (equal source (gethash :source parsed)))
    (should (= 12 (gethash :line cursor)))
    (should (= 34 (gethash :column cursor)))
    (should (eq :rule (gethash "defrule" macros)))
    (should (eq :query (gethash "defquery" macros)))))

(ert-deftest navigation-context-request-accepts-empty-source ()
  (skip-unless (test-helper--parseedn-real-p))
  (let ((parsed (parseedn-read-str
                 (clara-explorer--navigation-context-request "" 1 1))))
    (should (equal "" (gethash :source parsed)))))

(defun clara-explorer-test--large-source (filler-lines)
  "A namespace with FILLER-LINES comment lines before one rule block.
The trailing comment carries transfer-hostile text — quotes, backslashes,
control characters, and multibyte text — so a real bb or nREPL request proves
the whole source survives encoding, not just the prefix the reader reaches."
  (concat "(ns big.ns (:require [clara.rules :refer [defrule insert!]]))\n"
          (mapconcat (lambda (i) (format ";; filler line %d" i))
                     (number-sequence 1 filler-lines) "\n")
          "\n(r/defrule target-rule\n  [?x <- Application]\n  => (insert! ?x))\n"
          ";; hostile \"quote\" \\ backslash tab\t ctrl\u0001"
          " nul\u0000 backspace\u0008 formfeed\u000c 日本語 😀\n"))

(ert-deftest navigation-context-bb-answers-a-10k-line-source ()
  "A real 10K-line request through `bb editor-client.bb --navigation-context'."
  (skip-unless (and (test-helper--parseedn-real-p) (executable-find "bb")))
  (let* ((filler-lines 10000)
         (source (clara-explorer-test--large-source filler-lines))
         ;; Line 1 is the ns form, filler occupies lines 2..10001, the rule opens
         ;; on line 10002, and Application starts at column 10 of line 10003.
         (request (clara-explorer--navigation-context-request
                   source (+ filler-lines 3) 10))
         (ctx (clara-explorer--bb-navigation-context request)))
    (should (hash-table-p ctx))
    (should (equal "big.ns/target-rule" (gethash :production ctx)))
    (should (eq :lhs (gethash :side ctx)))
    (should (equal "Application" (gethash :token ctx)))))

(ert-deftest navigation-context-code-chunks-multibyte-source-in-linear-count ()
  "Multibyte input must not shrink every chunk to one character."
  (let* ((source (apply #'concat (make-list 15000 "日本語😀")))
         (chunks (clara-explorer--source-chunks source)))
    (should (= 7 (length chunks)))
    (should (equal source (apply #'concat chunks)))
    (dolist (chunk chunks)
      (should (<= (string-bytes chunk)
                  clara-explorer--nrepl-source-chunk-bytes)))))

(ert-deftest navigation-context-code-calls-the-client-fn ()
  (let ((code (clara-explorer--navigation-context-code "a\"b" 3 4)))
    (should (string-match-p
             (regexp-quote "clara.explorer.server.editor.client/navigation-context")
             code))
    (should (string-match-p (regexp-quote "a\\\"b") code))
    (should (string-match-p (regexp-quote ":cursor {:line 3 :column 4}") code))))

(ert-deftest navigation-context-code-chunks-a-10k-line-source ()
  "No single literal may exceed the JVM class-file string-constant limit."
  (let* ((source (clara-explorer-test--large-source 10000))
         (chunks (clara-explorer--source-chunks source)))
    (should (> (length chunks) 1))
    (should (equal source (apply #'concat chunks)))
    (dolist (chunk chunks)
      (should (<= (string-bytes chunk)
                  clara-explorer--nrepl-source-chunk-bytes)))
    ;; Astral characters inflate 4 -> 6 bytes in modified UTF-8; the chunk
    ;; bound leaves room for that.
    (should (<= (* 1.5 (string-bytes (car chunks))) 65535))))

(ert-deftest navigation-context-dispatches-by-transport ()
  (let (bb-request nrepl-code nrepl-redact)
    (cl-letf (((symbol-function 'clara-explorer--bb-navigation-context)
               (lambda (request) (setq bb-request request) '(:bb t)))
              ((symbol-function 'clara-explorer--eval-edn)
               (lambda (code _conn &optional redact)
                 (setq nrepl-code code)
                 (setq nrepl-redact redact)
                 '(:nrepl t))))
      (should (equal '(:bb t) (clara-explorer--navigation-context "x" 1 1 'bb)))
      (should (equal '(:nrepl t) (clara-explorer--navigation-context "x" 1 1 'nrepl)))
      (should (string-match-p (regexp-quote ":source \"x\"") bb-request))
      (should (string-match-p (regexp-quote "navigation-context") nrepl-code))
      (should (string-match-p (regexp-quote ":source (str \"x\")") nrepl-code))
      (should (eq t nrepl-redact)))))

(ert-deftest navigation-context-forwards-connection-to-effective-transport ()
  (let (seen-conn)
    (cl-letf (((symbol-function 'clara-explorer--effective-transport)
               (lambda (conn) (setq seen-conn conn) 'bb))
              ((symbol-function 'clara-explorer--bb-navigation-context)
               (lambda (_request) '(:bb t))))
      (should (equal '(:bb t)
                     (clara-explorer--navigation-context "x" 1 1 nil 'conn)))
      (should (eq 'conn seen-conn)))))

(ert-deftest navigation-context-nrepl-failure-redacts-the-source ()
  (let (messages)
    (cl-letf (((symbol-function 'cider-nrepl-sync-request:eval)
               (lambda (_code _conn)
                 (list 'dict
                       "ex" "clojure.lang.Compiler$CompilerException"
                       "err" "boom TOP-SECRET-SOURCE")))
              ((symbol-function 'message)
               (lambda (fmt &rest args) (push (apply #'format fmt args) messages))))
      (let ((failure (should-error
                      (clara-explorer--navigation-context "TOP-SECRET-SOURCE" 1 1 'nrepl))))
        (should-not (string-match-p "TOP-SECRET-SOURCE"
                                    (error-message-string failure))))
      (dolist (msg messages)
        (should-not (string-match-p "TOP-SECRET-SOURCE" msg))))))

(ert-deftest bb-run-stdin-missing-script-allocates-no-temporary-buffers ()
  (let (created)
    (cl-letf (((symbol-function 'clara-explorer--bb-script) (lambda () "/missing/editor-client.bb"))
              ((symbol-function 'file-readable-p) (lambda (_file) nil))
              ((symbol-function 'generate-new-buffer)
               (lambda (name)
                   (let ((buffer (get-buffer-create name)))
                     (push buffer created)
                     buffer))))
      (should-error (clara-explorer--bb-run-stdin '() "request"))
      (should (= 0 (length created)))
      (dolist (buffer created)
        (should-not (buffer-live-p buffer))))))

(ert-deftest bb-run-stdin-send-failure-deletes-live-process ()
  (let ((deleted nil))
    (cl-letf (((symbol-function 'clara-explorer--bb-script) (lambda () "/p/editor-client.bb"))
              ((symbol-function 'file-readable-p) (lambda (_file) t))
              ((symbol-function 'make-process) (lambda (&rest _plist) 'fake-process))
              ((symbol-function 'process-send-string)
               (lambda (_process _request) (error "send failed")))
              ((symbol-function 'process-live-p) (lambda (_process) t))
              ((symbol-function 'delete-process)
               (lambda (_process) (setq deleted t))))
      (should-error (clara-explorer--bb-run-stdin '() "request"))
      (should deleted))))

;; ---------------------------------------------------------------------------
;; Production position transport & cursor placement
;; ---------------------------------------------------------------------------

(ert-deftest goto-position-lands-on-exact-code-point-column-and-widens ()
  (with-temp-buffer
    (insert "(ns my.ns)\n(let [s \"😀 e\u0301\"] (r/defrule my-rule [A] => 1))\n")
    ;; Narrow to line 1 only; jumping to line 2 must widen and land on `(`
    (goto-char (point-min))
    (narrow-to-region (point) (line-end-position))
    ;; "(let [s \"😀 e\u0301\"] " has 16 code points -> `(` is column 17
    (clara-explorer--goto-position 2 17)
    (should (= 2 (line-number-at-pos)))
    (should (looking-at-p "(r/defrule my-rule"))))

(ert-deftest production-position-request-and-code-wire-contract ()
  (let ((req (clara-explorer--production-position-request "(defrule a [] => 1)" "my.ns/a"))
        (code (clara-explorer--production-position-code "a\"b" "my.ns/a")))
    (should (string-match-p (regexp-quote ":production \"my.ns/a\"") req))
    (should (string-match-p (regexp-quote ":source \"(defrule a [] => 1)\"") req))
    (should (string-match-p (regexp-quote "clara.explorer.server.editor.client/production-position") code))
    (should (string-match-p (regexp-quote ":source (str \"a\\\"b\")") code))
    (should (string-match-p (regexp-quote ":production \"my.ns/a\"") code))))

(ert-deftest production-position-dispatches-by-transport-and-redacts ()
  (let (bb-args bb-req nrepl-code nrepl-redact)
    (cl-letf (((symbol-function 'clara-explorer--bb-run-stdin)
               (lambda (args req)
                 (setq bb-args args bb-req req)
                 (test--make-ctx-hash :line 2 :column 3)))
              ((symbol-function 'clara-explorer--eval-edn)
               (lambda (code _conn &optional redact)
                 (setq nrepl-code code nrepl-redact redact)
                 (test--make-ctx-hash :line 4 :column 5))))
      (let ((bb-res (clara-explorer--production-position "src" "ns/r" 'bb)))
        (should (equal '("--production-position") bb-args))
        (should (string-match-p (regexp-quote ":production \"ns/r\"") bb-req))
        (should (= 2 (gethash :line bb-res))))
      (let ((nrepl-res (clara-explorer--production-position "src" "ns/r" 'nrepl 'conn)))
        (should (string-match-p (regexp-quote "client/production-position") nrepl-code))
        (should (eq t nrepl-redact))
        (should (= 4 (gethash :line nrepl-res)))))))

(ert-deftest production-position-bb-answers-modified-buffer-with-multibyte ()
  "Real `bb --production-position' finds a nested rule in an unsaved modified buffer."
  (skip-unless (and (test-helper--parseedn-real-p) (executable-find "bb")))
  (let* ((file (expand-file-name "pos-unsaved.clj" test--scratch-dir))
         (messages '())
         (node (test--prov :kind :production :name "demo.ns/rule-a" :ns "demo.ns"
                           :type "rule" :source (test--prov :var? nil)))
         (buf nil))
    (make-directory test--scratch-dir t)
    (with-temp-file file
      (insert "(ns demo.ns)\n(r/defrule rule-a [] => 1)\n"))
    (unwind-protect
        (progn
          (setq buf (find-file-noselect file))
          (with-current-buffer buf
            ;; Unsaved edit: shift rule-a down and place multibyte text before it on its line
            (erase-buffer)
            (insert "(ns demo.ns)\n\n;; shifted\n(let [s \"😀 e\u0301\"] (r/defrule rule-a [] => 1))\n"))
          (with-temp-buffer
            (let ((clara-explorer-transport 'bb))
              (cl-letf (((symbol-function 'cider-var-info) (lambda (&rest _) nil))
                        ((symbol-function 'cider-sync-request:ns-path) (lambda (&rest _) ""))
                        ((symbol-function 'cider-get-ns-name) (test--demo-ns-name-stub file))
                        ((symbol-function 'clara-explorer--push-jump) (lambda () nil))
                        ((symbol-function 'message)
                         (lambda (fmt &rest args) (push (apply #'format fmt args) messages))))
                (should (clara-explorer--goto node))
                (should (eq (current-buffer) buf))
                (should (= 4 (line-number-at-pos)))
                (should (looking-at-p "(r/defrule rule-a"))))))
      (when (buffer-live-p buf)
        (with-current-buffer buf (set-buffer-modified-p nil))
        (kill-buffer buf))
      (when (file-exists-p file) (delete-file file)))))

(ert-deftest jump-to-production-not-found-has-no-ui-side-effects ()
  "When `find-production-position' answers `:not-found', nothing switches windows,
moves point, or pushes jump history."
  (let* ((file (expand-file-name "pos-not-found.clj" test--scratch-dir))
         (events '())
         (messages '())
         (node (test--prov :kind :production :name "demo.ns/missing" :ns "demo.ns"
                           :type "rule" :source (test--prov :var? nil)))
         (buf nil))
    (test--write-demo-ns file)
    (unwind-protect
        (progn
          (setq buf (find-file-noselect file))
          (with-temp-buffer
            (insert "origin text")
            (goto-char 5)
            (let ((origin-buf (current-buffer)))
              (cl-letf (((symbol-function 'clara-explorer--locate-production)
                         (lambda (&rest _) (list :buffer buf)))
                        ((symbol-function 'clara-explorer--production-position)
                         (lambda (&rest _) (test--make-ctx-hash :error :not-found)))
                        ((symbol-function 'pop-to-buffer)
                         (lambda (&rest _) (push 'pop-to-buffer events)))
                        ((symbol-function 'message)
                         (lambda (fmt &rest args) (push (apply #'format fmt args) messages))))
                (should-not
                 (clara-explorer--jump-to-production
                  node nil (lambda (_b) (push 'before-show events)))))
              (should (eq origin-buf (current-buffer)))
              (should (= 5 (point)))
              (should-not events)
              (should (cl-find-if (lambda (m) (string-match-p "missing not found in demo\\.ns" m))
                                  messages)))))
      (when (buffer-live-p buf) (kill-buffer buf))
      (when (file-exists-p file) (delete-file file)))))

;; ---------------------------------------------------------------------------
;; navigate dispatch — producer outside a rule/query uses the global path
;; ---------------------------------------------------------------------------

(ert-deftest navigate-producer-outside-production-uses-global-path ()
  "Producer navigation outside a defrule/defquery must still reach the server
   (global path) instead of bailing with \"not inside a rule/query\"."
  (with-temp-buffer
    (insert "(ns test) (defn build [] (r/insert! (->LoanApplication {:a 1})))")
    (let (code-seen)
      (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
                ((symbol-function 'cider-current-repl) (lambda (&rest _) 'dummy-conn))
                ((symbol-function 'clara-explorer--navigation-context)
                 (lambda (_src _line _col _transport _conn)
                   (test--make-ctx-hash :caller-ns "test"
                                        :ns-form "(ns test)"
                                        :token "->LoanApplication")))
                ((symbol-function 'clara-explorer--resolve-token)
                 (lambda (_t _ns _c) nil))
                ((symbol-function 'clara-explorer--eval-edn)
                 (lambda (code _conn &optional _redact)
                   (setq code-seen code)
                   (test--make-ctx-hash :error "test-complete")))
                ((symbol-function 'message) (lambda (&rest _) nil))
                (clara-explorer-transport 'nrepl))
        (clara-explorer--navigate :lhs))
      (should code-seen)
      (should (string-match-p ":side :lhs" code-seen))
      (should-not (string-match-p ":production" code-seen))
      (should (string-match-p ":token \"->LoanApplication\"" code-seen)))))

;; ---------------------------------------------------------------------------
;; Tier-2: real-deps coverage (Eldev with cider/parseedn/clojure-mode).
;; These tests are `skip-unless' on bare `emacs -Q --batch' (Tier-1) and
;; exercise the integration surface that the stubbed tier hides:
;;   - parseedn hash-table contract (vectors -> vector, maps -> hash-table)
;;   - clara-explorer--eval-edn + nrepl-dict wiring against real parseedn
;; Tier-3 (live nREPL server) remains deferred to the integration suite.
;; ---------------------------------------------------------------------------

(ert-deftest edn-map-roundtrips-through-real-parseedn ()
  "`clara-explorer--edn-map' output must be valid EDN for `parseedn-read-str'."
  (skip-unless (test-helper--parseedn-real-p))
  (let* ((edn (clara-explorer--edn-map
               (list :production "my.ns/rule" :side :lhs :token "Application")))
         (parsed (parseedn-read-str edn)))
    (should (hash-table-p parsed))
    (should (equal (gethash :production parsed) "my.ns/rule"))
    (should (eq (gethash :side parsed) :lhs))
    (should (equal (gethash :token parsed) "Application"))
    ;; nil values are omitted so :caller-ns absent
    (should-not (gethash :caller-ns parsed)))
  ;; vector/tuple tokens preserve their EDN shape
  (let* ((edn (clara-explorer--edn-map
               (list :production "my.ns/rule" :side :rhs :token "[:loan/status \"verified\"]")))
         (parsed (parseedn-read-str edn)))
    (should (equal (gethash :token parsed) "[:loan/status \"verified\"]"))))

(ert-deftest eval-edn-parses-nrepl-value-with-real-parseedn ()
  "`clara-explorer--eval-edn' must `parseedn-read-str' the nREPL \"value\"."
  (skip-unless (test-helper--parseedn-real-p))
  ;; Mock only the transport; parsing is real.
  (cl-letf (((symbol-function 'cider-nrepl-sync-request:eval)
             (lambda (_code _conn)
               ;; cider's nrepl-dict is a plist with leading `dict'; real
               ;; `nrepl-dict-get' understands this shape.
               (list 'dict "value" "{:direction :consumer :type \"Application\" :targets [{:name \"a/b\"}]}"))))
    (let ((result (clara-explorer--eval-edn "(+ 1 2)" 'dummy-conn)))
      (should (hash-table-p result))
      (should (eq (gethash :direction result) :consumer))
      (should (equal (gethash :type result) "Application"))
      (should (vectorp (gethash :targets result)))
      (let ((t0 (aref (gethash :targets result) 0)))
        (should (equal (gethash :name t0) "a/b"))))))

(ert-deftest eval-edn-handles-vector-targets-real-parseedn ()
  "Real parseedn returns EDN vectors as elisp vectors; our `choose-or-jump' must coerce."
  (skip-unless (test-helper--parseedn-real-p))
  (cl-letf (((symbol-function 'cider-nrepl-sync-request:eval)
             (lambda (_code _conn)
               (list 'dict "value" "{:targets [{:name \"a/b\"} {:name \"c/d\"}]}"))))
    (let* ((result (clara-explorer--eval-edn "code" 'dummy-conn))
           (targets (gethash :targets result)))
      (should (vectorp targets))
      (should (= (length targets) 2))
      ;; coerce as `clara-explorer--choose-or-jump' does
      (should (= (length (if (vectorp targets) (append targets nil) targets)) 2)))))

;; ---------------------------------------------------------------------------
;; Editor-side token resolution (resolve-before-send)
;; ---------------------------------------------------------------------------

(ert-deftest resolve-form-embeds-caller-ns-and-token ()
  (let ((code (clara-explorer--resolve-form "my.ns" "Doc.")))
    (should (string-match-p (regexp-quote "(symbol \"my.ns\")") code))
    (should (string-match-p (regexp-quote "(read-string token-text)") code))
    (should-not (string-match-p "%s" code))))

(ert-deftest resolve-form-escapes-token-text ()
  (let ((code (clara-explorer--resolve-form "ns" "a\"b\\c")))
    ;; still one string literal at the read site: nothing leaks out of it
    (should (string-match-p "read-string" code))
    (should-not (string-match-p "%s" code))))

(ert-deftest resolve-form-matches-canonical-template ()
  "Guard against drift from `clara.explorer.server.editor.tokens/editor-token-resolve-form`: the
   canonical template's shape markers must all be present."
  (let ((code (clara-explorer--resolve-form "ns" "tok")))
    (dolist (frag '("(find-ns ns-sym)"
                    "(auto-keyword? token-text)"
                    "(String/.endsWith n"
                    "(Class/.getName v)"
                    "(ns-resolve the-ns target)"
                    "(keyword? form) (str form)"
                    "(nil? form) nil"
                    "(or (vector? form) (map? form)) (pr-str form)"))
      (should (string-match-p (regexp-quote frag) code)))))

;; `parseedn-read-str' is autoloaded (never stubbed by test-helper), so tests
;; driving `--resolve-token' past the transport stub it with the same
;; `read-from-string' semantics.  Values here are string/nil literals only.
(defmacro test--with-stubbed-transport (eval-fn &rest body)
  "Run BODY with the nREPL transport and scalar EDN parsing stubbed.
EVAL-FN is the canned `cider-nrepl-sync-request:eval' replacement."
  (declare (indent 1))
  `(cl-letf (((symbol-function 'cider-nrepl-sync-request:eval) ,eval-fn)
             ((symbol-function 'nrepl-dict-get)
              (lambda (dict key) (cdr (assoc key dict))))
             ((symbol-function 'parseedn-read-str)
              (lambda (s) (car (read-from-string s)))))
     ,@body))

(ert-deftest resolve-token-returns-fq-on-value ()
  (test--with-stubbed-transport
      (lambda (_code _conn) '(("value" . "\"fq.Name\"")))
    (should (equal (clara-explorer--resolve-token "Doc" "my.ns" 'conn) "fq.Name"))))

(ert-deftest resolve-token-nil-falls-back ()
  (test--with-stubbed-transport
      (lambda (_code _conn) '(("value" . "nil")))
    (should (null (clara-explorer--resolve-token "Doc" "my.ns" 'conn))))
  (cl-letf (((symbol-function 'cider-nrepl-sync-request:eval)
             (lambda (_code _conn) '(("ex" . "boom"))))
            ((symbol-function 'nrepl-dict-get)
             (lambda (dict key) (cdr (assoc key dict)))))
    (should (null (clara-explorer--resolve-token "Doc" "my.ns" 'conn))))
  (should (null (clara-explorer--resolve-token nil "my.ns" 'conn))))

(ert-deftest navigate-sends-resolved-token ()
  (let (captured)
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
              ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
              ((symbol-function 'clara-explorer--context)
               (lambda (&optional _t _c) (list :production "ns/rule" :kind :rule :side :lhs
                                               :caller-ns "ns" :ns-form "(ns ns)" :token "Doc")))
              ((symbol-function 'clara-explorer--resolve-token)
               (lambda (_t _ns _c) "fq.Doc"))
              ((symbol-function 'clara-explorer--eval-edn)
               (lambda (code _conn &optional _redact) (setq captured code) nil))
              ((symbol-function 'message) (lambda (&rest _) nil))
              (clara-explorer-transport 'nrepl))
      (clara-explorer--navigate :lhs)
      (should (string-match-p (regexp-quote ":token \"fq.Doc\"") captured))
      (should (string-match-p (regexp-quote ":caller-ns \"ns\"") captured)))))

(ert-deftest navigate-falls-back-to-raw-token ()
  (let (captured)
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
              ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
              ((symbol-function 'clara-explorer--context)
               (lambda (&optional _t _c) (list :production "ns/rule" :kind :rule :side :lhs
                                               :caller-ns "ns" :ns-form "(ns ns)" :token "Doc")))
              ((symbol-function 'clara-explorer--resolve-token)
               (lambda (_t _ns _c) nil))
              ((symbol-function 'clara-explorer--eval-edn)
               (lambda (code _conn &optional _redact) (setq captured code) nil))
              ((symbol-function 'message) (lambda (&rest _) nil))
              (clara-explorer-transport 'nrepl))
      (clara-explorer--navigate :lhs)
      (should (string-match-p (regexp-quote ":token \"Doc\"") captured)))))

;; ---------------------------------------------------------------------------
;; babashka transport
;; ---------------------------------------------------------------------------

(ert-deftest registry-root-reads-env-var ()
  (let ((clara-explorer-registry-root nil))
    (cl-letf (((symbol-function 'getenv)
               (lambda (k) (when (equal k "CLARA_RULES_EXPLORER_REGISTRY") "/reg"))))
      (should (equal (clara-explorer--registry-root) "/reg")))))

(ert-deftest registry-root-defcustom-wins ()
  (let ((clara-explorer-registry-root "/custom"))
    (should (equal (clara-explorer--registry-root) "/custom"))))

(ert-deftest bb-prompt-selection-builds-edn ()
  (cl-letf (((symbol-function 'clara-explorer--registry-root) (lambda () "/reg"))
            ((symbol-function 'file-directory-p) (lambda (_d) t))
            ((symbol-function 'clara-explorer--bb-list-unit-repos)
             (lambda (_root)
               (list (let ((ht (make-hash-table :test 'equal)))
                       (puthash :key "loan-app-ruleset" ht)
                       (puthash :entry "{:repo \"loan-app-ruleset\"}" ht)
                       ht))))
            ((symbol-function 'completing-read)
             (lambda (_prompt coll _req _match) (car coll))))
    (should (equal (clara-explorer--bb-prompt-selection)
                   "{:root \"/reg\" :units [{:repo \"loan-app-ruleset\"}]}"))))

(ert-deftest bb-prompt-selection-splices-variant-entry ()
  (cl-letf (((symbol-function 'clara-explorer--registry-root) (lambda () "/reg"))
            ((symbol-function 'file-directory-p) (lambda (_d) t))
            ((symbol-function 'clara-explorer--bb-list-unit-repos)
             (lambda (_root)
               (list (let ((ht (make-hash-table :test 'equal)))
                       (puthash :key "loan-disposition-ruleset@ref=feature%2Fnew-tax" ht)
                       (puthash :entry "{:repo \"loan-disposition-ruleset\", :variant [[:ref \"feature/new-tax\"]]}" ht)
                       ht))))
            ((symbol-function 'completing-read)
             (lambda (_prompt coll _req _match) (car coll))))
    (should (equal (clara-explorer--bb-prompt-selection)
                   "{:root \"/reg\" :units [{:repo \"loan-disposition-ruleset\", :variant [[:ref \"feature/new-tax\"]]}]}"))))

(ert-deftest bb-list-unit-repos-shells-out ()
  (cl-letf (((symbol-function 'clara-explorer--bb-script) (lambda () "/p/editor-client.bb"))
            ((symbol-function 'file-readable-p) (lambda (_f) t))
            ((symbol-function 'call-process)
             (lambda (_prog _in _dest _disp script &rest args)
               (should (equal script "/p/editor-client.bb"))
               (should (equal args '("--list-units" "/reg")))
               (insert "ignored")
               0))
            ((symbol-function 'parseedn-read-str)
             (lambda (_s)
               (let ((ht (make-hash-table :test 'equal)))
                 (puthash :key "loan-app-ruleset" ht)
                 (puthash :entry "{:repo \"loan-app-ruleset\"}" ht)
                 (vector ht)))))
    (let ((repos (clara-explorer--bb-list-unit-repos "/reg")))
      (should (= 1 (length repos)))
      (should (equal (clara-explorer--edn-get :key (car repos)) "loan-app-ruleset"))
      (should (equal (clara-explorer--edn-get :entry (car repos)) "{:repo \"loan-app-ruleset\"}")))))

(ert-deftest bb-selection-caches ()
  (let ((clara-explorer--bb-selection-cache nil))
    (cl-letf (((symbol-function 'clara-explorer--bb-prompt-selection)
               (lambda () "{cached}")))
      (should (equal (clara-explorer--bb-selection) "{cached}"))
      (cl-letf (((symbol-function 'clara-explorer--bb-prompt-selection)
                 (lambda () (error "should not re-prompt"))))
        (should (equal (clara-explorer--bb-selection) "{cached}"))))))

(ert-deftest bb-eval-runs-and-parses ()
  (cl-letf (((symbol-function 'clara-explorer--bb-script) (lambda () "/p/editor-client.bb"))
            ((symbol-function 'file-readable-p) (lambda (_f) t))
            ((symbol-function 'call-process)
             (lambda (_prog _in _dest _disp script sel input)
               (should (equal script "/p/editor-client.bb"))
               (should (equal sel "{sel}"))
               (should (equal input "{input}"))
               (insert "{:direction :consumer}")
               0))
            ((symbol-function 'parseedn-read-str)
             (lambda (s) (if (equal s "{:direction :consumer}") 'parsed 'bad))))
    (should (eq (clara-explorer--bb-eval "{sel}" "{input}") 'parsed))))

(ert-deftest bb-script-uses-captured-directory ()
  "`clara-explorer--bb-script' must not depend on the navigation-time buffer."
  (let ((clara-explorer-bb-script nil))
    (should clara-explorer--directory)
    (should (string-suffix-p "editor-client.bb" (clara-explorer--bb-script)))
    (with-temp-buffer
      (setq buffer-file-name "/elsewhere/loan_app_rules.clj")
      (should (string-suffix-p "editor-client.bb" (clara-explorer--bb-script))))))

(ert-deftest effective-transport-auto-probes-server ()
  (let ((clara-explorer-transport 'auto))
    (cl-letf (((symbol-function 'clara-explorer--server-available-p)
               (lambda (&optional _c) t)))
      (should (eq (clara-explorer--effective-transport) 'nrepl)))
    (cl-letf (((symbol-function 'clara-explorer--server-available-p)
               (lambda (&optional _c) nil)))
      (should (eq (clara-explorer--effective-transport) 'bb)))))

(ert-deftest effective-transport-passes-explicit-through ()
  (let ((clara-explorer-transport 'bb))
    (cl-letf (((symbol-function 'clara-explorer--server-available-p)
               (lambda (&optional _c) (error "must not be called"))))
      (should (eq (clara-explorer--effective-transport) 'bb)))))

(ert-deftest server-available-p-parses-probe ()
  (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
            ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
            ((symbol-function 'cider-nrepl-sync-request:eval)
             (lambda (_code _conn) (list 'dict "value" "true"))))
    (should (clara-explorer--server-available-p 'conn))))

(ert-deftest server-available-p-nil-when-absent ()
  (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
            ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
            ((symbol-function 'cider-nrepl-sync-request:eval)
             (lambda (_code _conn) (list 'dict "value" "false"))))
    (should-not (clara-explorer--server-available-p 'conn))))

(ert-deftest transport-status-reports-effective-mode ()
  (let ((clara-explorer-transport 'auto) msg)
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
              ((symbol-function 'clara-explorer--server-available-p)
               (lambda (&optional _c) t))
              ((symbol-function 'message)
               (lambda (fmt &rest args) (setq msg (apply #'format fmt args)))))
      (clara-explorer-transport-status)
      (should (string-match-p "configured=auto" msg))
      (should (string-match-p "connected=yes" msg))
      (should (string-match-p "explorer-server=yes" msg))
      (should (string-match-p "effective=nrepl" msg)))))

(ert-deftest navigate-auto-uses-bb-when-no-server ()
  "Auto transport with a connected repl but no explorer server must use bb."
  (let ((clara-explorer-transport 'auto) captured-input ctx-transport)
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
              ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
              ((symbol-function 'clara-explorer--server-available-p)
               (lambda (&optional _c) nil))
              ((symbol-function 'clara-explorer--context)
               (lambda (&optional transport _conn)
                 (setq ctx-transport transport)
                 (list :production "ns/rule" :kind :rule :side :lhs
                       :caller-ns "ns" :ns-form "(ns ns)" :token "Doc")))
              ((symbol-function 'clara-explorer--resolve-token)
               (lambda (_t _ns _c) "fq.Doc"))
              ((symbol-function 'clara-explorer--bb-selection) (lambda () "{sel}"))
              ((symbol-function 'clara-explorer--bb-eval)
               (lambda (_sel input)
                 (setq captured-input input)
                 (test--make-ctx-hash :error "done")))
              ((symbol-function 'clara-explorer--eval-edn)
               (lambda (_c _conn &optional _redact) (error "should not use nREPL")))
              ((symbol-function 'message) (lambda (&rest _) nil)))
      (clara-explorer--navigate :lhs)
      (should (eq 'bb ctx-transport))
      (should (string-match-p (regexp-quote ":token \"fq.Doc\"") captured-input)))))

(ert-deftest navigate-auto-uses-nrepl-when-server ()
  "Auto transport with a running explorer server must use nREPL."
  (let ((clara-explorer-transport 'auto) captured-code ctx-transport)
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
              ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
              ((symbol-function 'clara-explorer--server-available-p)
               (lambda (&optional _c) t))
              ((symbol-function 'clara-explorer--context)
               (lambda (&optional transport _conn)
                 (setq ctx-transport transport)
                 (list :production "ns/rule" :kind :rule :side :lhs
                       :caller-ns "ns" :ns-form "(ns ns)" :token "Doc")))
              ((symbol-function 'clara-explorer--resolve-token)
               (lambda (_t _ns _c) "fq.Doc"))
              ((symbol-function 'clara-explorer--eval-edn)
               (lambda (code _conn &optional _redact) (setq captured-code code) nil))
              ((symbol-function 'clara-explorer--bb-eval)
               (lambda (_s _i) (error "should not use bb")))
              ((symbol-function 'message) (lambda (&rest _) nil)))
      (clara-explorer--navigate :lhs)
      (should (eq 'nrepl ctx-transport))
      (should (string-match-p (regexp-quote ":token \"fq.Doc\"") captured-code)))))

(ert-deftest navigate-dispatches-to-bb ()
  (let (captured-sel captured-input)
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
              ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
              ((symbol-function 'clara-explorer--context)
               (lambda (&optional _t _c) (list :production "ns/rule" :kind :rule :side :lhs
                                               :caller-ns "ns" :ns-form "(ns ns)" :token "Doc")))
              ((symbol-function 'clara-explorer--resolve-token)
               (lambda (_t _ns _c) "fq.Doc"))
              ((symbol-function 'clara-explorer--bb-selection) (lambda () "{sel}"))
              ((symbol-function 'clara-explorer--bb-eval)
               (lambda (sel input)
                 (setq captured-sel sel captured-input input)
                 (test--make-ctx-hash :error "done")))
              ((symbol-function 'clara-explorer--eval-edn)
               (lambda (_c _conn &optional _redact) (error "should not use nREPL")))
              ((symbol-function 'message) (lambda (&rest _) nil))
              (clara-explorer-transport 'bb))
      (clara-explorer--navigate :lhs)
      (should (equal captured-sel "{sel}"))
      (should (string-match-p (regexp-quote ":token \"fq.Doc\"") captured-input))
      (should (string-match-p (regexp-quote ":production \"ns/rule\"") captured-input)))))

(ert-deftest refresh-noop-in-bb-mode ()
  (let ((clara-explorer-transport 'bb) msg)
    (cl-letf (((symbol-function 'message) (lambda (fmt &rest _) (setq msg fmt))))
      (clara-explorer-refresh)
      (should (string-match-p "no-op" msg)))))

(ert-deftest swap-session-noop-in-bb-mode ()
  (let ((clara-explorer-transport 'bb) msg)
    (cl-letf (((symbol-function 'message) (lambda (fmt &rest _) (setq msg fmt))))
      (clara-explorer-swap-session)
      (should (string-match-p "no-op" msg)))))

(ert-deftest toggle-transport-switches ()
  (let ((clara-explorer-transport 'nrepl) msg)
    (cl-letf (((symbol-function 'message) (lambda (fmt &rest args) (setq msg (apply #'format fmt args)))))
      (clara-explorer-toggle-transport)
      (should (eq clara-explorer-transport 'bb))
      (should (string-match-p "bb" msg))
      (clara-explorer-toggle-transport)
      (should (eq clara-explorer-transport 'nrepl))
      (should (string-match-p "nrepl" msg)))))

(ert-deftest select-unit-warns-under-nrepl ()
  (let ((clara-explorer-transport 'nrepl) msg)
    (cl-letf (((symbol-function 'message) (lambda (fmt &rest args) (setq msg (apply #'format fmt args))))
              ((symbol-function 'clara-explorer--bb-prompt-selection)
               (lambda () (error "should not prompt"))))
      (clara-explorer-select-unit)
      (should (string-match-p "warning" msg)))))

(ert-deftest select-unit-prompts-under-bb ()
  (let ((clara-explorer-transport 'bb) (clara-explorer--bb-selection-cache nil) msg)
    (cl-letf (((symbol-function 'clara-explorer--bb-prompt-selection) (lambda () "{unit}"))
              ((symbol-function 'message) (lambda (fmt &rest args) (setq msg (apply #'format fmt args)))))
      (clara-explorer-select-unit)
      (should (equal clara-explorer--bb-selection-cache "{unit}"))
      (should (string-match-p "bb unit set" msg)))))



;; ---------------------------------------------------------------------------
;; Operation prep and dispatch (`--prepare-query' / `--op-result')
;; ---------------------------------------------------------------------------

(ert-deftest prepare-query-sends-no-operation ()
  (let (sent)
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
              ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
              ((symbol-function 'clara-explorer--effective-transport) (lambda (_c) 'bb))
              ((symbol-function 'clara-explorer--context)
               (lambda (&optional _t _c) (list :production "ns/q" :kind :query :side :lhs
                                               :caller-ns "ns" :ns-form "(ns ns)" :token "Doc")))
              ((symbol-function 'clara-explorer--resolve-token) (lambda (_t _ns _c) "fq.Doc"))
              ((symbol-function 'clara-explorer--bb-eval) (lambda (&rest _) (setq sent 'bb-eval)))
              ((symbol-function 'clara-explorer--bb-run) (lambda (&rest _) (setq sent 'bb-run)))
              ((symbol-function 'clara-explorer--eval-edn) (lambda (&rest _) (setq sent 'nrepl))))
      (let ((query (clara-explorer--prepare-query)))
        (should query)
        (should (eq (plist-get query :transport) 'bb))
        (should (equal (plist-get (plist-get query :input) :production) "ns/q"))
        (should (equal (plist-get (plist-get query :input) :side) :lhs))
        (should (equal (plist-get (plist-get query :input) :caller-ns) "ns"))
        (should (equal (plist-get (plist-get query :input) :ns-form) "(ns ns)"))
        (should (equal (plist-get (plist-get query :input) :token) "fq.Doc"))
        (should (eq (plist-get (plist-get query :ctx) :kind) :query))
        (should (equal (plist-get query :conn) 'conn))))
    (should-not sent)))

(ert-deftest prepare-query-works-inside-a-defquery ()
  (with-temp-buffer
    (insert "(ns test) (r/defquery find-x [?x] [DocumentCheck (= status :pass)])")
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
              ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
              ((symbol-function 'clara-explorer--effective-transport) (lambda (_c) 'nrepl))
              ((symbol-function 'clara-explorer--navigation-context)
               (lambda (&rest _)
                 (test--make-ctx-hash :production "test/find-x"
                                      :kind :query
                                      :side :lhs
                                      :caller-ns "test"
                                      :ns-form "(ns test)"
                                      :token "DocumentCheck")))
              ((symbol-function 'clara-explorer--resolve-token) (lambda (_t _ns _c) nil)))
      (let ((query (clara-explorer--prepare-query)))
        (should query)
        (should (eq (plist-get (plist-get query :ctx) :kind) :query))
        (should (equal (plist-get (plist-get query :input) :production) "test/find-x"))
        (should (equal (plist-get (plist-get query :input) :token) "DocumentCheck"))))))

(ert-deftest op-result-provenance-transports ()
  (let (bb-args nrepl-code
        (input (list :node (list :kind :production :name "ns/p")
                     :direction :producer
                     :depth 0
                     :ancestors ["ns/outer"]))
        (bb-query (list :input (list :token "Doc") :transport 'bb :conn nil))
        (nrepl-query (list :input (list :token "Doc") :transport 'nrepl :conn nil)))
    (cl-letf (((symbol-function 'clara-explorer--bb-selection) (lambda () "{sel}"))
              ((symbol-function 'clara-explorer--bb-run)
               (lambda (args) (setq bb-args args) 'bb-result))
              ((symbol-function 'clara-explorer--eval-edn)
               (lambda (code _conn) (setq nrepl-code code) 'nrepl-result)))
      (should (eq (clara-explorer--op-result bb-query 'fact-type-provenance input) 'bb-result))
      (should (equal (car bb-args) "--provenance"))
      (should (equal (cadr bb-args) "{sel}"))
      (should (string-match-p (regexp-quote ":node {:kind :production :name \"ns/p\"}")
                              (caddr bb-args)))
      (should (string-match-p (regexp-quote ":ancestors [\"ns/outer\"]") (caddr bb-args)))
      (should (eq (clara-explorer--op-result nrepl-query 'fact-type-provenance input)
                  'nrepl-result))
      (should (string-match-p (regexp-quote "client/fact-type-provenance") nrepl-code))
      (should (string-match-p (regexp-quote ":direction :producer") nrepl-code)))))

(ert-deftest op-result-navigate-keeps-the-wire-contract ()
  (let (bb-input
        (query (list :input (list :production "ns/p" :side :lhs :caller-ns "ns" :token "T")
                     :transport 'bb
                     :conn nil)))
    (cl-letf (((symbol-function 'clara-explorer--bb-selection) (lambda () "{sel}"))
              ((symbol-function 'clara-explorer--bb-eval)
               (lambda (_sel input) (setq bb-input input) 'bb-result)))
      (should (eq (clara-explorer--op-result query 'navigate) 'bb-result))
      (should (string-match-p (regexp-quote ":side :lhs") bb-input))
      (should (string-match-p (regexp-quote ":token \"T\"") bb-input)))))

;; ---------------------------------------------------------------------------
;; Provenance view (tabulated-list-mode, no packages)
;; ---------------------------------------------------------------------------

;; ERT has no clojure.test-style grouping form; this names a group of assertions
;; without changing how failures are reported (the enclosing deftest is the unit).
(defmacro test--group (_string &rest body)
  (declare (indent 1))
  `(progn ,@body))

(defun test--prov (&rest kvs)
  "A provenance node shaped as parseedn returns one: a hash-table, vectors for lists."
  (let ((h (make-hash-table :test 'equal)))
    (while kvs (puthash (pop kvs) (pop kvs) h))
    h))

(defun test--prov-labels (entries)
  "The plain-text label of each tabulated-list ENTRY."
  (mapcar (lambda (row) (substring-no-properties (aref (cadr row) 0))) entries))

(defun test--prov-ids (entries)
  (mapcar #'car entries))

(defconst test--provenance-label-fixture
  (expand-file-name
   "../../test-resources/fact-type-provenance/labels.edn"
   (file-name-directory (or load-file-name default-directory)))
  "Response and expected rows shared with the Neovim provenance suite.")

(defun test--read-provenance-label-fixture ()
  "Read the shared label fixture with real parseedn (Tier 2)."
  (with-temp-buffer
    (insert-file-contents test--provenance-label-fixture)
    (parseedn-read-str (buffer-string))))

(ert-deftest provenance-labels-match-shared-cross-editor-fixture-test ()
  (skip-unless (test-helper--parseedn-real-p))
  (let* ((fixture (test--read-provenance-label-fixture))
         (root (clara-explorer--edn-get
                :node (clara-explorer--edn-get :response fixture)))
         (direction (clara-explorer--edn-get :direction fixture))
         (expected (clara-explorer--edn-get :rows fixture)))
    (with-temp-buffer
      (should (equal (append expected nil)
                     (test--prov-labels
                      (clara-explorer--provenance-load root direction nil nil)))))))

(ert-deftest provenance-row-labels-render-the-contract-test ()
  (let* ((matches (vector (test--prov :name ":loan-app/application-outcome"
                                      :short ":loan-app/application-outcome")))
         (root (test--prov
                :kind :fact-type
                :type "clara.explorer.test.rules.loan_app_rules.ApplicationOutcome"
                :type-short "ApplicationOutcome"
                :children
                (vector
                 (test--prov :kind :production
                             :name "clara.explorer.test.rules.loan-outcome-notices/notice-approved-app"
                             :ns "clara.explorer.test.rules.loan-outcome-notices"
                             :type "rule"
                             :unit "loan-disposition-ruleset"
                             :via :consume
                             :matches matches
                             :bridge? t
                             :children [])
                 (test--prov :kind :production
                             :name "clara.explorer.test.rules.loan-app-rules/find-app-outcome"
                             :ns "clara.explorer.test.rules.loan-app-rules"
                             :type "query"
                             :children [])
                 (test--prov :kind :production
                             :name "clara.explorer.test.rules.loan-app-rules/app-outcome-approved-args-demo"
                             :ns "clara.explorer.test.rules.loan-app-rules"
                             :type "rule"
                             :children [])
                 (test--prov :kind :production
                             :name "clara.explorer.test.rules.loan-app-rules/unresolved"
                             :ns "clara.explorer.test.rules.loan-app-rules"
                             :type "rule"
                             :outputs :unknown
                             :children []))))
         (labels (with-temp-buffer
                   (test--prov-labels (clara-explorer--provenance-load root :consumer nil nil)))))
    (test--group "the fact type shows its contract short name"
      (should (string-match-p "^ApplicationOutcome" (car labels))))
    (test--group "a bridge production says via <short match>"
      (should (cl-find-if (lambda (l) (string-match-p "via :loan-app/application-outcome" l))
                          labels)))
    (test--group "the unit and the kind markers"
      (should (cl-find-if (lambda (l) (string-match-p "@loan-disposition-ruleset" l)) labels))
      (should (cl-find-if (lambda (l) (string-match-p "(query)" l)) labels)))
    (test--group "leaf kinds"
      (should (cl-find-if (lambda (l) (string-match-p "(no outputs)" l)) labels))
      (should (cl-find-if (lambda (l) (string-match-p "(outputs unknown)" l)) labels)))))

(ert-deftest provenance-labels-use-contract-short-names-and-markers-test ()
  (test--group "the short name is the contract's :type-short, never derived from :type"
    (let* ((node (test--prov :kind :fact-type
                             :type "some.deep.Klass"
                             :type-short "SHORT"
                             :children []))
           (label (substring-no-properties
                   (clara-explorer--provenance-fact-type-label node))))
      (should (string-prefix-p "SHORT" label))
      (should (string-match-p "some\\.deep\\.Klass" label))))
  (test--group "cycle and already-shown markers"
    (let ((cycle (test--prov :kind :production :name "ns/a" :ns "ns" :type "rule"
                             :cycle? t :children []))
          (seen (test--prov :kind :production :name "ns/b" :ns "ns" :type "rule"
                            :seen? t :children [])))
      (should (string-match-p "↻ cycle"
                              (clara-explorer--provenance-production-label cycle :producer)))
      (should (string-match-p "↑ shown above"
                              (clara-explorer--provenance-production-label seen :producer)))
      (test--group "an expanded seen row drops the marker"
        (should-not (string-match-p
                     "↑ shown above"
                     (clara-explorer--provenance-production-label seen :producer t))))))
  (test--group "a retract edge is marked in each shape the backend emits"
    (let ((producer-retract (test--prov :kind :production :name "ns/r" :ns "ns"
                                        :type "rule" :via :retract :children []))
          (producer-both (test--prov :kind :production :name "ns/r" :ns "ns" :type "rule"
                                     :via :retract :vias [:insert :retract] :children []))
          (consumer-retract (test--prov :kind :fact-type :type "T" :type-short "T"
                                        :vias [:retract] :children []))
          (consumer-both (test--prov :kind :fact-type :type "T" :type-short "T"
                                     :vias [:insert :retract] :children [])))
      (should (string-match-p "(retract)"
                              (clara-explorer--provenance-production-label
                               producer-retract :producer)))
      (should (string-match-p (regexp-quote "(insert+retract)")
                              (clara-explorer--provenance-production-label
                               producer-both :producer)))
      (should (string-match-p "(retract)"
                              (clara-explorer--provenance-fact-type-label
                               consumer-retract)))
      (should (string-match-p (regexp-quote "(insert+retract)")
                              (clara-explorer--provenance-fact-type-label
                               consumer-both))))))

(ert-deftest provenance-toggle-is-keyed-by-full-path-test ()
  (let* ((q-node (test--prov :kind :production :name "ns/q" :ns "ns" :type "rule"))
         (ft-a (test--prov :kind :fact-type :type "A" :type-short "A"
                           :children (vector q-node)))
         (ft-b (test--prov :kind :fact-type :type "B" :type-short "B"
                           :children (vector q-node)))
         (p (test--prov :kind :production :name "ns/p" :ns "ns" :type "rule"
                        :children (vector ft-a ft-b)))
         (root (test--prov :kind :fact-type :type "T" :type-short "T"
                           :children (vector p))))
    (with-temp-buffer
      (clara-explorer--provenance-load root :producer nil nil)
      (cl-letf (((symbol-function 'clara-explorer--provenance-request)
                 (lambda (&rest _)
                   (test--prov :kind :production :name "ns/q" :ns "ns" :type "rule"
                               :children (vector (test--prov :kind :fact-type
                                                             :type "A2" :type-short "A2"
                                                             :children []))))))
        (should (clara-explorer--provenance-toggle-path
                 (vector "T" "ns/p" "A" "ns/q")))
        (let ((labels (test--prov-labels
                       (clara-explorer--provenance-entries root :producer))))
          (should (= 1 (length (cl-remove-if-not
                                (lambda (l) (string-match-p "A2" l)) labels))))))
      (test--group "the sibling path stays collapsed"
        (should (= 7 (length (clara-explorer--provenance-entries root :producer))))))))

(ert-deftest provenance-pre-expanded-depth-needs-no-fetch-test ()
  (let* ((grandchild (test--prov :kind :production :name "ns/r" :ns "ns" :type "rule"
                                 :children []))
         (child-ft (test--prov :kind :fact-type :type "U" :type-short "U"
                               :children (vector grandchild)))
         (p (test--prov :kind :production :name "ns/p" :ns "ns" :type "rule"
                        :children (vector child-ft)))
         (root (test--prov :kind :fact-type :type "T" :type-short "T"
                           :children (vector p))))
    (with-temp-buffer
      (cl-letf (((symbol-function 'clara-explorer--provenance-request)
                 (lambda (&rest _) (error "must not fetch"))))
        (let ((ids (test--prov-ids (clara-explorer--provenance-load root :producer nil nil))))
          (should (cl-find-if (lambda (id) (equal id (vector "T" "ns/p" "U" "ns/r")))
                              ids)))))))

(ert-deftest provenance-tab-request-shape-test ()
  (test--group "the root layer has no ancestors"
    (let* ((p1 (test--prov :kind :production :name "ns/p1" :ns "ns" :type "rule"))
           (root (test--prov :kind :fact-type :type "T" :type-short "T"
                             :children (vector p1)))
           captured)
      (with-temp-buffer
        (clara-explorer--provenance-load root :producer 'query nil)
        (cl-letf (((symbol-function 'clara-explorer--provenance-request)
                   (lambda (_q input)
                     (setq captured input)
                     (test--prov :kind :production :name "ns/p1" :ns "ns" :type "rule"
                                 :children []))))
          (should (clara-explorer--provenance-toggle-path (vector "T" "ns/p1"))))
        (should (equal (plist-get captured :node)
                       (list :kind :production :name "ns/p1")))
        (should (equal (plist-get captured :depth) 0))
        (should (eq (plist-get captured :direction) :producer))
        (should (equal (plist-get captured :ancestors) [])))))
  (test--group "a nested production sends the production names above it, minus self"
    (let* ((p2 (test--prov :kind :production :name "ns/p2" :ns "ns" :type "rule"))
           (u (test--prov :kind :fact-type :type "U" :type-short "U"
                          :children (vector p2)))
           (p1 (test--prov :kind :production :name "ns/p1" :ns "ns" :type "rule"
                           :children (vector u)))
           (root (test--prov :kind :fact-type :type "T" :type-short "T"
                             :children (vector p1)))
           captured)
      (with-temp-buffer
        (clara-explorer--provenance-load root :producer 'query nil)
        (cl-letf (((symbol-function 'clara-explorer--provenance-request)
                   (lambda (_q input)
                     (setq captured input)
                     (test--prov :kind :production :name "ns/p2" :ns "ns" :type "rule"
                                 :children []))))
          (should (clara-explorer--provenance-toggle-path
                   (vector "T" "ns/p1" "U" "ns/p2"))))
        (should (equal (plist-get captured :ancestors) ["ns/p1"])))))
  (test--group "a :seen? row is fetched on demand at depth 0"
    (let* ((seen (test--prov :kind :production :name "ns/seen" :ns "ns" :type "rule"
                             :seen? t))
           (root (test--prov :kind :fact-type :type "T" :type-short "T"
                             :children (vector seen)))
           captured)
      (with-temp-buffer
        (clara-explorer--provenance-load root :producer 'query nil)
        (cl-letf (((symbol-function 'clara-explorer--provenance-request)
                   (lambda (_q input)
                     (setq captured input)
                     (test--prov :kind :production :name "ns/seen" :ns "ns" :type "rule"
                                 :children []))))
          (should (clara-explorer--provenance-toggle-path (vector "T" "ns/seen"))))
        (should (equal (plist-get captured :node)
                       (list :kind :production :name "ns/seen")))
        (should (equal (plist-get captured :depth) 0))
        (should (equal (plist-get captured :ancestors) [])))))
  (test--group "cycle, leaf, outputs-unknown, and message rows do not fetch"
    (let* ((leaf (test--prov :kind :production :name "ns/leaf" :ns "ns" :type "rule"
                             :children []))
           (cycle (test--prov :kind :production :name "ns/cycle" :ns "ns" :type "rule"
                              :cycle? t))
           (unknown (test--prov :kind :production :name "ns/unknown" :ns "ns" :type "rule"
                                :outputs :unknown :children []))
           (message (clara-explorer--provenance-message-node "boom"))
           (ft (test--prov :kind :fact-type :type "A" :type-short "A"
                           :children (vector leaf cycle unknown message)))
           (p (test--prov :kind :production :name "ns/p" :ns "ns" :type "rule"
                          :children (vector ft)))
           (root (test--prov :kind :fact-type :type "T" :type-short "T"
                             :children (vector p))))
      (with-temp-buffer
        (cl-letf (((symbol-function 'clara-explorer--provenance-request)
                   (lambda (&rest _) (error "must not fetch")))
                  ((symbol-function 'message) (lambda (&rest _) nil)))
          (clara-explorer--provenance-load root :producer nil nil)
          (dolist (path (list (vector "T" "ns/p" "A" "ns/leaf")
                              (vector "T" "ns/p" "A" "ns/cycle")
                              (vector "T" "ns/p" "A" "ns/unknown")
                              (vector "T" "ns/p" "A" "boom")))
            (should-not (clara-explorer--provenance-toggle-path path))))))))

(ert-deftest provenance-ancestors-come-from-node-kinds-test ()
  (test--group "a fact-type root keeps the production names above the row"
    (with-temp-buffer
      (setq clara-explorer--provenance-nodes (make-hash-table :test 'equal))
      (puthash ["T"] (test--prov :kind :fact-type :type "T")
               clara-explorer--provenance-nodes)
      (puthash ["T" "ns/p1"] (test--prov :kind :production :name "ns/p1")
               clara-explorer--provenance-nodes)
      (should (equal []
                     (clara-explorer--provenance-production-ancestors
                      ["T" "ns/p1"])))))
  (test--group "a :production root sends productions, never the fact type between them"
    (with-temp-buffer
      (setq clara-explorer--provenance-nodes (make-hash-table :test 'equal))
      (puthash ["ns/p0"] (test--prov :kind :production :name "ns/p0")
               clara-explorer--provenance-nodes)
      (puthash ["ns/p0" "T"] (test--prov :kind :fact-type :type "T")
               clara-explorer--provenance-nodes)
      (puthash ["ns/p0" "T" "ns/p1"] (test--prov :kind :production :name "ns/p1")
               clara-explorer--provenance-nodes)
      (should (equal ["ns/p0"]
                     (clara-explorer--provenance-production-ancestors
                      ["ns/p0" "T" "ns/p1"]))))))

(ert-deftest provenance-request-turns-errors-into-message-nodes-test ()
  (test--group "a backend error map"
    (cl-letf (((symbol-function 'clara-explorer--op-result)
               (lambda (&rest _) (test--prov :error "no fact type found"))))
      (let ((node (clara-explorer--provenance-request nil nil)))
        (should (eq (clara-explorer--edn-get :kind node) :message))
        (should (equal (clara-explorer--edn-get :text node) "no fact type found")))))
  (test--group "a transport failure (bb exit) becomes a message node"
    (cl-letf (((symbol-function 'clara-explorer--op-result)
               (lambda (&rest _) (user-error "editor-client.bb exited 1"))))
      (let ((node (clara-explorer--provenance-request nil nil)))
        (should (string-match-p "exited 1" (clara-explorer--edn-get :text node))))))
  (test--group "a nil result and a message root render as one message row"
    (cl-letf (((symbol-function 'clara-explorer--op-result) (lambda (&rest _) nil)))
      (should (eq (clara-explorer--edn-get :kind (clara-explorer--provenance-request nil nil))
                  :message)))
    (with-temp-buffer
      (should (equal (test--prov-labels
                      (clara-explorer--provenance-load
                       (clara-explorer--provenance-message-node "boom") :producer nil nil))
                     '("boom"))))))

(ert-deftest provenance-visit-reports-why-it-does-not-jump-test ()
  (let* ((prod (test--prov :kind :production :name "ns/p" :ns "ns" :type "rule"
                           :source (test--prov :var? t)))
         (ft (test--prov :kind :fact-type :type "T" :type-short "T"
                         :children (vector prod)))
         (messages '())
         (goto-called nil))
    (with-temp-buffer
      (clara-explorer--provenance-load ft :producer nil nil)
      (cl-letf (((symbol-function 'message)
                 (lambda (fmt &rest args) (push (apply #'format fmt args) messages)))
                ((symbol-function 'clara-explorer--jump-to-production)
                 (lambda (&rest _) (setq goto-called t))))
        (test--group "a fact-type row explains itself"
          (cl-letf (((symbol-function 'tabulated-list-get-id)
                     (lambda (&optional _) (vector "T"))))
            (clara-explorer-provenance-visit))
          (should (cl-find-if (lambda (m) (string-match-p "not a production row" m))
                              messages)))
        (test--group "an ID with no node asks for a refresh"
          (cl-letf (((symbol-function 'tabulated-list-get-id)
                     (lambda (&optional _) (vector "T" "gone"))))
            (clara-explorer-provenance-visit))
          (should (cl-find-if (lambda (m) (string-match-p "stale row" m)) messages)))
        (test--group "a production row jumps"
          (cl-letf (((symbol-function 'tabulated-list-get-id)
                     (lambda (&optional _) (vector "T" "ns/p"))))
            (clara-explorer-provenance-visit))
          (should goto-called))))))

(ert-deftest provenance-collapse-then-expand-uses-the-cache-test ()
  (let* ((child (test--prov :kind :fact-type :type "U" :type-short "U" :children []))
         (p (test--prov :kind :production :name "ns/p" :ns "ns" :type "rule"))
         (root (test--prov :kind :fact-type :type "T" :type-short "T"
                           :children (vector p)))
         (fetches 0))
    (with-temp-buffer
      (clara-explorer--provenance-load root :producer 'query nil)
      (cl-letf (((symbol-function 'clara-explorer--provenance-request)
                 (lambda (&rest _)
                   (setq fetches (1+ fetches))
                   (test--prov :kind :production :name "ns/p" :ns "ns" :type "rule"
                               :children (vector child)))))
        (should (clara-explorer--provenance-toggle-path (vector "T" "ns/p")))
        (should (clara-explorer--provenance-toggle-path (vector "T" "ns/p")))
        (should (clara-explorer--provenance-toggle-path (vector "T" "ns/p")))
        (should (= 1 fetches))   ; re-expanding reads the cached children
        (should (= 3 (length (clara-explorer--provenance-entries root :producer))))))))

(ert-deftest provenance-header-shows-the-direction-test ()
  (with-temp-buffer
    (clara-explorer-provenance-mode)
    (clara-explorer--provenance-load
     (test--prov :kind :fact-type :type "T" :type-short "T" :children [])
     :consumer nil nil)
    (should (equal (car (aref tabulated-list-format 0)) "Consumer Provenance"))
    (should-not (nth 2 (aref tabulated-list-format 0)))
    (should-error (tabulated-list-sort 0))))

(defun test--tier1-production-position-stub (source production &optional _transport _conn)
  "Tier-1 stub for `clara-explorer--production-position' when real parseedn/bb are absent.
In Tier 2 (real parseedn + bb), `test--with-repl-lookup' runs the real bb operation."
  (let ((rule-name (clara-explorer--unqualified-name production)))
    (with-temp-buffer
      (insert source)
      (goto-char (point-min))
      (if (re-search-forward (concat "(r/defrule " (regexp-quote rule-name) "\\_>") nil t)
          (progn
            (goto-char (match-beginning 0))
            (let ((pos (clara-explorer--cursor-position)))
              (test--make-ctx-hash :line (car pos) :column (cdr pos))))
        (test--make-ctx-hash :error :not-found)))))

(defun test--tier1-locate-production-stub (roots ns production &optional _transport _conn)
  "Minimal Tier-1 stand-in for `clara-explorer--locate-production-in-roots'
when `parseedn-read-str' is stubbed under plain `emacs -Q'."
  (let* ((rel (string-replace "-" "_" (string-replace "." "/" ns)))
         (scratch (file-name-as-directory (expand-file-name test--scratch-dir)))
         (found nil))
    (dolist (root roots)
      (let ((expanded (expand-file-name root)))
        (when (and (not found)
                   (string-prefix-p scratch (file-name-as-directory expanded))
                   (file-directory-p expanded))
          (dolist (file (directory-files-recursively expanded "\\.cljc?\\'"))
            (when (and (not found)
                       (or (string-suffix-p (concat "/" rel ".clj") file)
                           (string-suffix-p (concat "/" rel ".cljc") file)))
              (let ((text (with-temp-buffer
                            (insert-file-contents file)
                            (buffer-string))))
                (when (string-match-p (concat "(ns\\s-+" (regexp-quote ns) "\\_>") text)
                  (let ((pos (test--tier1-production-position-stub text production)))
                    (setq found
                          (if-let* ((err (gethash :error pos)))
                              (test--make-ctx-hash :file file :position-error err)
                            (test--make-ctx-hash :file file
                                                 :line (gethash :line pos)
                                                 :column (gethash :column pos))))))))))))
    (or found (test--make-ctx-hash :error :not-found))))

(defmacro test--with-repl-lookup (var-info-fn ns-path-fn &rest body)
  "Run BODY with the REPL's var lookup and `cider/ns-path' answered by stubs.
`cider-find-file' visits the path as is, and messages and jump pushes are
silenced.  Messages are collected in `messages', which BODY's caller binds.
In Tier 2, target positioning and source-root lookup run through real `bb'; in
Tier 1 (where `parseedn-read-str' is stubbed), local test stubs answer."
  (declare (indent 2))
  `(let ((clara-explorer-transport 'bb)
         (real-pos-fn (symbol-function 'clara-explorer--production-position))
         (real-loc-fn (symbol-function 'clara-explorer--locate-production-in-roots)))
     (cl-letf (((symbol-function 'cider-var-info) ,var-info-fn)
               ((symbol-function 'cider-sync-request:ns-path) ,ns-path-fn)
               ((symbol-function 'cider-find-file) #'find-file-noselect)
               ((symbol-function 'clara-explorer--production-position)
                (if (and (test-helper--parseedn-real-p) (executable-find "bb"))
                    real-pos-fn
                  #'test--tier1-production-position-stub))
               ((symbol-function 'clara-explorer--locate-production-in-roots)
                (if (and (test-helper--parseedn-real-p) (executable-find "bb"))
                    real-loc-fn
                  #'test--tier1-locate-production-stub))
               ((symbol-function 'message)
                (lambda (fmt &rest args) (push (apply #'format fmt args) messages)))
               ((symbol-function 'clara-explorer--push-jump) (lambda () nil))
               ((symbol-function 'clara-explorer--log) (lambda (&rest _) nil)))
       ,@body)))

(defun test--write-demo-ns (file)
  "Write a demo.ns source to FILE: the ns form on line 1, rule-a on line 3."
  (make-directory (file-name-directory file) t)
  (with-temp-file file
    (insert "(ns demo.ns)\n\n(r/defrule rule-a [] => 1)\n")))

(defun test--demo-ns-name-stub (file)
  "A `cider-get-ns-name' stub: \"demo.ns\" in the buffer visiting FILE only."
  (lambda (&rest _) (and (equal (buffer-file-name) file) "demo.ns")))

(ert-deftest provenance-goto-fallback-reports-a-missing-namespace-test ()
  "An unloaded namespace off the classpath is reported, and the empty
`cider/ns-path' answer never reaches `cider-find-file' — which would expand it
to `default-directory' and open that directory in dired."
  (let ((messages '())
        (find-file-args '())
        (node (test--prov :kind :production :name "demo.ns/rule-a" :ns "demo.ns"
                          :type "rule" :source (test--prov :var? nil))))
    (with-temp-buffer
      (test--with-repl-lookup (lambda (&rest _) nil) (lambda (&rest _) "")
        (cl-letf (((symbol-function 'cider-find-file)
                   (lambda (file) (push file find-file-args) nil)))
          (should-not (clara-explorer--goto node))))
      (should-not find-file-args)
      (should (cl-find-if (lambda (m) (string-match-p "classpath" m)) messages))
      (should (cl-find-if (lambda (m) (string-match-p "demo\\.ns" m)) messages)))))

(ert-deftest provenance-goto-fallback-reports-from-a-file-buffer-visiting-another-ns-test ()
  (let* ((file (expand-file-name "provenance-goto-other-ns.clj" test--scratch-dir))
         (messages '())
         (node (test--prov :kind :production :name "demo.ns/rule-a" :ns "demo.ns"
                           :type "rule" :source (test--prov :var? nil)))
         (buffer nil))
    (make-directory test--scratch-dir t)
    (with-temp-file file
      (insert "(ns other.ns)\n\n(r/defrule other-rule [] => 1)\n"))
    (unwind-protect
        (with-current-buffer (find-file-noselect file)
          (setq buffer (current-buffer))
          (goto-char (point-max))
          (let ((point-before (point)))
            (test--with-repl-lookup (lambda (&rest _) nil) (lambda (&rest _) "")
              (cl-letf (((symbol-function 'cider-get-ns-name)
                         (lambda (&rest _) "other.ns")))
                (should-not (clara-explorer--goto node))))
            ;; point is not clobbered in the wrong buffer
            (should (= point-before (point)))
            ;; the classpath diagnostic fires instead of a bogus search of other.ns
            (should (cl-find-if (lambda (m) (string-match-p "classpath" m)) messages))
            (should (cl-find-if (lambda (m) (string-match-p "demo\\.ns" m)) messages))
            (should-not (cl-find-if (lambda (m) (string-match-p "not found in" m)) messages))))
      (when (buffer-live-p buffer) (kill-buffer buffer))
      (delete-file file))))

(ert-deftest provenance-goto-fallback-ignores-the-connections-namespace-test ()
  "A buffer that merely shares the REPL's ns is never searched.
`cider-current-ns' answers with the connection's namespace for non-Clojure
buffers, so with the REPL sitting in the target ns an unrelated buffer (the
REPL itself, `*scratch*', a log) used to pass the guard: point moved to the top
of that buffer and the rule search ran there."
  (let ((messages '())
        (node (test--prov :kind :production :name "demo.ns/rule-a" :ns "demo.ns"
                          :type "rule" :source (test--prov :var? nil))))
    (with-temp-buffer
      (insert "unrelated notes\n\nthe rule-a line is a red herring\n")
      (goto-char (point-max))
      (let ((point-before (point)))
        (test--with-repl-lookup (lambda (&rest _) nil) (lambda (&rest _) "")
          (cl-letf (((symbol-function 'cider-current-ns)
                     (lambda (&rest _) "demo.ns"))   ; the connection's ns
                    ((symbol-function 'cider-get-ns-name)
                     (lambda (&rest _) nil)))        ; this buffer has no ns form
            (should-not (clara-explorer--goto node))))
        (should (= point-before (point)))
        (should (cl-find-if (lambda (m) (string-match-p "classpath" m)) messages))
        (should-not (cl-find-if (lambda (m) (string-match-p "not found in" m)) messages))))))

(ert-deftest provenance-goto-fallback-returns-nil-when-cider-signals-test ()
  (let ((messages '())
        (node (test--prov :kind :production :name "demo.ns/rule-a" :ns "demo.ns"
                          :type "rule" :source (test--prov :var? nil))))
    (with-temp-buffer
      (goto-char (point-max))
      (let ((point-before (point)))
        (test--with-repl-lookup
            (lambda (&rest _) (user-error "No linked CIDER sessions"))
            (lambda (&rest _) (error "ns-path must not run after the REPL failed"))
          (should-not (clara-explorer--goto node)))
        (should (= point-before (point))))   ; point is not moved after the error
      (should (cl-find-if (lambda (m)
                            (string-match-p "could not open demo\\.ns (No linked CIDER sessions)" m))
                          messages))
      (should-not (cl-find-if (lambda (m) (string-match-p "not found in" m)) messages)))))

(ert-deftest provenance-navigation-window-prefers-the-sources-own-window-test ()
  "RET runs in the window showing the production's source, not the MRU window.
Two windows are open — the rules file and an unrelated buffer — and the caller
is in the provenance view.  The source's window must win, so the jump neither
clobbers nor searches the unrelated one; with no such window the MRU one is
used."
  (let* ((file (expand-file-name "provenance-nav-window.clj" test--scratch-dir))
         (src nil)
         (other nil))
    (test--write-demo-ns file)
    (unwind-protect
        (progn
          (setq src (find-file-noselect file))
          (setq other (get-buffer-create " *clara-unrelated*"))
          (delete-other-windows)
          (let ((src-win (selected-window))
                (other-win (split-window)))
            (set-window-buffer src-win src)
            (set-window-buffer other-win other)
            (cl-letf (((symbol-function 'cider-get-ns-name) (test--demo-ns-name-stub file))
                      ((symbol-function 'get-mru-window)
                       (lambda (&rest _) other-win)))
              (select-window other-win)
              (should (eq (clara-explorer--ns-source-buffer "demo.ns") src))
              (should (eq (clara-explorer--navigation-window src) src-win))
              (set-window-buffer src-win other)
              (should (eq (clara-explorer--navigation-window src) other-win)))))
      (when (buffer-live-p src) (kill-buffer src))
      (when (buffer-live-p other) (kill-buffer other))
      (delete-other-windows)
      (delete-file file))))

(ert-deftest provenance-visit-changes-nothing-when-the-production-is-not-found-test ()
  "A failed RET selects no window and pushes no jump: the user stays in the view,
and the MRU window keeps whatever it showed (a failed jump used to leave a dired
buffer there, whose missing session then broke the next jump)."
  (let* ((prod (test--prov :kind :production :name "ns/p" :ns "ns" :type "rule"
                           :source (test--prov :var? nil)))
         (ft (test--prov :kind :fact-type :type "T" :type-short "T"
                         :children (vector prod)))
         (events '())
         (messages '()))
    (with-temp-buffer
      (clara-explorer--provenance-load ft :producer nil nil)
      (test--with-repl-lookup (lambda (&rest _) nil) (lambda (&rest _) "")
        (cl-letf (((symbol-function 'tabulated-list-get-id)
                   (lambda (&optional _) (vector "T" "ns/p")))
                  ((symbol-function 'clara-explorer--push-jump)
                   (lambda () (push 'push-jump events)))
                  ((symbol-function 'select-window)
                   (lambda (window &rest _) (push (list 'select window) events) window))
                  ((symbol-function 'pop-to-buffer)
                   (lambda (buffer &rest _) (push (list 'display buffer) events) buffer)))
          (clara-explorer-provenance-visit)))
      (should-not events)
      (should (cl-find-if (lambda (m) (string-match-p "classpath" m)) messages)))))

(ert-deftest provenance-visit-pushes-the-jump-before-changing-windows-test ()
  "C-o returns to the provenance view, not to the window the jump ran in."
  (let* ((prod (test--prov :kind :production :name "ns/p" :ns "ns" :type "rule"
                           :source (test--prov :var? nil)))
         (ft (test--prov :kind :fact-type :type "T" :type-short "T"
                         :children (vector prod)))
         (events '()))
    (with-temp-buffer
      (clara-explorer--provenance-load ft :producer nil nil)
      (cl-letf (((symbol-function 'tabulated-list-get-id)
                 (lambda (&optional _) (vector "T" "ns/p")))
                ((symbol-function 'clara-explorer--locate-production)
                 (lambda (&rest _) (list :buffer 'source-buffer)))
                ((symbol-function 'clara-explorer--find-buffer-position)
                 (lambda (&rest _) (list :line 3 :column 1)))
                ((symbol-function 'clara-explorer--navigation-window)
                 (lambda (buffer) (list 'window-for buffer)))
                ((symbol-function 'clara-explorer--push-jump)
                 (lambda () (push 'push-jump events)))
                ((symbol-function 'select-window)
                 (lambda (window &rest _) (push (list 'select window) events) window))
                ((symbol-function 'clara-explorer--show-production)
                 (lambda (buffer &rest _)
                   (push (list 'show buffer) events)
                   t)))
        (clara-explorer-provenance-visit))
      (should (equal (reverse events)
                     '(push-jump
                       (select (window-for source-buffer))
                       (show source-buffer)))))))

(ert-deftest provenance-goto-fallback-finds-the-form-test ()
  "With nothing loaded, NS's classpath path is visited and positioned on its opening paren."
  (let* ((file (expand-file-name "provenance-goto-fallback.clj" test--scratch-dir))
         (messages '())
         (node (test--prov :kind :production :name "demo.ns/rule-a" :ns "demo.ns"
                           :type "rule" :source (test--prov :var? nil))))
    (test--write-demo-ns file)
    (unwind-protect
        (with-temp-buffer
          (test--with-repl-lookup (lambda (&rest _) nil) (lambda (&rest _) file)
            (cl-letf (((symbol-function 'cider-get-ns-name) (test--demo-ns-name-stub file)))
              (should (clara-explorer--goto node))
              (should (equal (buffer-file-name) file))
              (should (= 3 (line-number-at-pos)))
              (should (looking-at-p "(r/defrule rule-a")))))
      (when-let* ((visited (find-buffer-visiting file))) (kill-buffer visited))
      (delete-file file))))

(ert-deftest provenance-visit-jumps-to-a-loaded-var-off-the-classpath-test ()
  "The reported bug: a namespace loaded from a linked repo outside the classpath.
`cider/ns-path' answers \"\", but the loaded var's metadata names the file and
line, so RET lands on the rule.  Every REPL request runs in the REPL the view
was opened from — not in the buffer the target window shows, which may have no
linked session — and the opened file is pinned to that REPL like a CIDER jump."
  (let* ((file (expand-file-name "provenance-loaded-var.clj" test--scratch-dir))
         (repl (get-buffer-create " *clara-fake-repl*"))
         (unlinked (get-buffer-create " *clara-unlinked*"))
         (prod (test--prov :kind :production :name "demo.ns/rule-a" :ns "demo.ns"
                           :type "rule" :source (test--prov :var? nil)))
         (ft (test--prov :kind :fact-type :type "T" :type-short "T"
                         :children (vector prod)))
         (request-buffers '())
         (pinned nil)
         (messages '()))
    (test--write-demo-ns file)
    (unwind-protect
        (progn
          (delete-other-windows)
          (set-window-buffer (selected-window) unlinked)
          (with-temp-buffer
            (clara-explorer--provenance-load ft :producer (list :conn repl) nil)
            (test--with-repl-lookup
                (lambda (name &rest _)
                  (push (current-buffer) request-buffers)
                  (and (equal name "demo.ns/rule-a")
                       (list (quote dict) "file" file "line" 3)))
                (lambda (&rest _) (push (current-buffer) request-buffers) "")
              (cl-letf (((symbol-function 'tabulated-list-get-id)
                         (lambda (&optional _) (vector "T" "demo.ns/rule-a")))
                        ((symbol-function 'get-mru-window)
                         (lambda (&rest _) (get-buffer-window unlinked)))
                        ((symbol-function 'cider-get-ns-name)
                         (test--demo-ns-name-stub file))
                        ((symbol-function 'cider--pin-repl-if-out-of-project)
                         (lambda (r) (setq pinned (list r (buffer-file-name))))))
                (clara-explorer-provenance-visit))))
          (should (equal request-buffers (list repl)))
          (should (equal (buffer-file-name (window-buffer (selected-window))) file))
          (with-current-buffer (window-buffer (selected-window))
            (should (= 3 (line-number-at-pos)))
            (should (looking-at-p "(r/defrule rule-a")))
          (should (equal pinned (list repl file))))
      (when-let* ((visited (find-buffer-visiting file))) (kill-buffer visited))
      (kill-buffer repl)
      (kill-buffer unlinked)
      (delete-other-windows)
      (delete-file file))))

(ert-deftest provenance-goto-searches-when-the-reported-line-drifted-test ()
  "An edited buffer can drift from the loaded var's line: the form is searched."
  (let* ((file (expand-file-name "provenance-drifted-line.clj" test--scratch-dir))
         (messages '())
         (node (test--prov :kind :production :name "demo.ns/rule-a" :ns "demo.ns"
                           :type "rule" :source (test--prov :var? nil))))
    (test--write-demo-ns file)
    (unwind-protect
        (with-temp-buffer
          (test--with-repl-lookup
              (lambda (&rest _) (list (quote dict) "file" file "line" 1))
              (lambda (&rest _) "")
            (cl-letf (((symbol-function 'cider-get-ns-name) (test--demo-ns-name-stub file)))
              (should (clara-explorer--goto node))
              (should (= 3 (line-number-at-pos))))))
      (when-let* ((visited (find-buffer-visiting file))) (kill-buffer visited))
      (delete-file file))))

(ert-deftest provenance-goto-uses-an-open-source-buffer-when-the-repl-fails-test ()
  "A source file the user has open is reachable without a working session."
  (let* ((file (expand-file-name "provenance-open-buffer.clj" test--scratch-dir))
         (messages '())
         (node (test--prov :kind :production :name "demo.ns/rule-a" :ns "demo.ns"
                           :type "rule" :source (test--prov :var? nil)))
         (src nil))
    (test--write-demo-ns file)
    (unwind-protect
        (progn
          (setq src (find-file-noselect file))
          (with-temp-buffer
            (test--with-repl-lookup
                (lambda (&rest _) (user-error "No linked CIDER sessions"))
                (lambda (&rest _) "")
              (cl-letf (((symbol-function 'cider-get-ns-name)
                         (test--demo-ns-name-stub file)))
                (should (clara-explorer--goto node))
                (should (eq (current-buffer) src))
                (should (= 3 (line-number-at-pos)))))))
      (when (buffer-live-p src) (kill-buffer src))
      (delete-file file))))

(defun test--ns-form-name-stub (&rest _)
  "A `cider-get-ns-name' stub that reads the current buffer's own ns form."
  (save-excursion
    (goto-char (point-min))
    (and (re-search-forward "(ns \\([^ )\n]+\\)" nil t)
         (match-string-no-properties 1))))

(defmacro test--with-source-root (bindings files &rest body)
  "Run BODY with a fresh scratch root bound to the first of BINDINGS.
FILES is a list of (RELATIVE-PATH . CONTENT) written under the root first.  The
root and any buffers visiting its files are removed afterwards."
  (declare (indent 2))
  (let ((root (car bindings)))
    `(let ((,root (file-name-as-directory
                   (make-temp-file (expand-file-name "roots-" test--scratch-dir) t))))
       (unwind-protect
           (progn
             (dolist (file ,files)
               (let ((path (expand-file-name (car file) ,root)))
                 (make-directory (file-name-directory path) t)
                 (with-temp-file path (insert (cdr file)))))
             ,@body)
         (dolist (buffer (buffer-list))
           (when (and (buffer-file-name buffer)
                      (string-prefix-p ,root (buffer-file-name buffer)))
             (kill-buffer buffer)))
         (delete-directory ,root t)))))

(ert-deftest locate-production-request-and-dispatch-test ()
  "Source-root requests serialize expanded roots, skip dirs (including empty []),
and macros, and dispatch to bb stdin or nREPL."
  (let ((clara-explorer-source-roots-skip-directories '("target" "out"))
        (clara-explorer-production-macros '(("defrule" . :rule))))
    (let ((req (clara-explorer--locate-production-request '("/a" "/b") "demo.ns" "demo.ns/r")))
      (should (string-match-p ":roots \\[\"/a\" \"/b\"\\]" req))
      (should (string-match-p ":ns \"demo\\.ns\"" req))
      (should (string-match-p ":production \"demo\\.ns/r\"" req))
      (should (string-match-p ":skip-directories \\[\"target\" \"out\"\\]" req)))
    (let ((clara-explorer-source-roots-skip-directories nil))
      (should (string-match-p
               ":skip-directories \\[\\]"
               (clara-explorer--locate-production-request '("/a") "demo.ns" "demo.ns/r"))))
    (let ((code (clara-explorer--locate-production-code '("/a") "demo.ns" "demo.ns/r")))
      (should (string-match-p "clara\\.explorer\\.server\\.editor\\.client/locate-production" code)))
    (let (bb-args bb-req nrepl-code)
      (cl-letf (((symbol-function 'clara-explorer--bb-run-stdin)
                 (lambda (args req)
                   (setq bb-args args bb-req req)
                   (test--make-ctx-hash :file "/a/demo/ns.clj" :line 2 :column 1)))
                ((symbol-function 'clara-explorer--eval-edn)
                 (lambda (code _conn &optional _redact)
                   (setq nrepl-code code)
                   (test--make-ctx-hash :file "/a/demo/ns.clj" :line 2 :column 1))))
        (clara-explorer--locate-production-in-roots '("/a") "demo.ns" "demo.ns/r" 'bb)
        (should (equal bb-args '("--locate-production")))
        (should (string-match-p ":production \"demo\\.ns/r\"" bb-req))
        (clara-explorer--locate-production-in-roots '("/a") "demo.ns" "demo.ns/r" 'nrepl 'fake-conn)
        (should (string-match-p "client/locate-production" nrepl-code))))))

(ert-deftest source-roots-default-to-the-repls-parent-directory-test ()
  (let ((repl (get-buffer-create " *clara-roots-repl*")))
    (unwind-protect
        (progn
          (with-current-buffer repl
            (setq-local nrepl-project-dir "/checkouts/main-repo/"))
          (let ((clara-explorer-source-roots nil))
            (should (equal (clara-explorer--source-root-dirs repl) '("/checkouts/"))))
          (let ((clara-explorer-source-roots '("/elsewhere/")))
            (should (equal (clara-explorer--source-root-dirs repl) '("/elsewhere/")))))
      (kill-buffer repl))))

(ert-deftest source-roots-accept-only-a-file-whose-ns-form-matches-test ()
  "A file at the right path with another ns form is skipped by the shared locator
without opening it as an Emacs buffer, and a missing production leaves no buffer."
  (skip-unless (test-helper--parseedn-real-p))
  (skip-unless (executable-find "bb"))
  (make-directory test--scratch-dir t)
  (test--with-source-root (root)
      '(("repo-a/src/demo_ns/core.clj" . "(ns not-demo.core)\n(r/defrule rule-a [] => 1)\n")
        ("repo-b/src/demo_ns/core.clj" . "(ns demo-ns.core)\n\n  (r/defrule rule-a [] => 1)\n"))
    (let ((clara-explorer-source-roots (list root))
          (clara-explorer-transport 'bb)
          (rejected (expand-file-name "repo-a/src/demo_ns/core.clj" root))
          (expected (expand-file-name "repo-b/src/demo_ns/core.clj" root)))
      (let ((loc (clara-explorer--source-root-location "demo-ns.core/rule-a" "demo-ns.core" nil 'bb)))
        (should (equal (plist-get loc :file) expected))
        (should (= (plist-get loc :line) 3))
        (should (= (plist-get loc :column) 3))
        (should-not (find-buffer-visiting rejected))
        (should-not (find-buffer-visiting expected)))
      (let ((miss (clara-explorer--source-root-location "demo-ns.core/no-such" "demo-ns.core" nil 'bb)))
        (should (equal (plist-get miss :file) expected))
        (should (eq (plist-get miss :position-error) :not-found))
        (should-not (find-buffer-visiting expected))))))

(ert-deftest provenance-goto-finds-an-unloaded-namespace-under-the-source-roots-test ()
  "No REPL answer and no open buffer: the shared locator finds file, line, and column."
  (make-directory test--scratch-dir t)
  (test--with-source-root (root)
      '(("other-repo/src/demo_ns/core.clj"
         . "(ns demo-ns.core)\n\n(let [x 1]\n  (r/defrule rule-a [] => x))\n"))
    (let ((messages '())
          (clara-explorer-source-roots (list root))
          (node (test--prov :kind :production :name "demo-ns.core/rule-a" :ns "demo-ns.core"
                            :type "rule" :source (test--prov :var? nil))))
      (with-temp-buffer
        (test--with-repl-lookup (lambda (&rest _) nil) (lambda (&rest _) "")
          (cl-letf (((symbol-function 'cider-get-ns-name) #'test--ns-form-name-stub))
            (should (clara-explorer--goto node))
            (should (equal (buffer-file-name)
                           (expand-file-name "other-repo/src/demo_ns/core.clj" root)))
            (should (= 4 (line-number-at-pos)))
            (should (looking-at-p "(r/defrule rule-a"))))))))

(ert-deftest provenance-mode-uses-the-standard-keys-test ()
  (test--group "g and q come from the parent mode, not from us"
    (with-temp-buffer
      (clara-explorer-provenance-mode)
      (should (eq revert-buffer-function #'clara-explorer-provenance-refresh))
      (should (eq (lookup-key clara-explorer-provenance-mode-map (kbd "g"))
                  #'revert-buffer))
      (should (eq (lookup-key clara-explorer-provenance-mode-map (kbd "q"))
                  #'quit-window))
      (test--group "the view's own keys are bound in the mode map"
        (should (eq (lookup-key clara-explorer-provenance-mode-map (kbd "TAB"))
                    #'clara-explorer-provenance-toggle))
        (should (eq (lookup-key clara-explorer-provenance-mode-map (kbd "RET"))
                    #'clara-explorer-provenance-visit))))))

(ert-deftest provenance-revert-reruns-the-root-call-test ()
  (let* ((root (test--prov :kind :fact-type :type "T" :type-short "T" :children []))
         (new-root (test--prov :kind :fact-type :type "T2" :type-short "T2"
                               :children []))
         (calls 0))
    (with-temp-buffer
      (clara-explorer-provenance-mode)
      (setq tabulated-list-entries
            (clara-explorer--provenance-load root :producer
                                             (list :transport 'bb :conn nil
                                                   :input (list :token "T"))
                                             (list :direction :producer)))
      (tabulated-list-print t)
      (cl-letf (((symbol-function 'clara-explorer--provenance-request)
                 (lambda (_q _input)
                   (setq calls (1+ calls))
                   new-root)))
        (revert-buffer t t))
      (should (= 1 calls))
      (should (equal (test--prov-labels tabulated-list-entries) '("T2"))))))

(ert-deftest provenance-revert-reresolves-the-transport-test ()
  "The view pins its transport at open, and `g' is where a change is picked up."
  (let* ((root (test--prov :kind :fact-type :type "T" :type-short "T" :children []))
         (seen nil))
    (with-temp-buffer
      (clara-explorer-provenance-mode)
      (setq tabulated-list-entries
            (clara-explorer--provenance-load root :producer
                                             (list :transport 'bb :conn 'repl
                                                   :input (list :token "T"))
                                             (list :direction :producer)))
      (tabulated-list-print t)
      (cl-letf (((symbol-function 'clara-explorer--effective-transport)
                 (lambda (&optional _conn) 'nrepl))
                ((symbol-function 'clara-explorer--provenance-request)
                 (lambda (query _input)
                   (setq seen (plist-get query :transport))
                   root)))
        (revert-buffer t t))
      (should (eq 'nrepl seen))
      (should (eq 'nrepl (plist-get clara-explorer--provenance-query :transport))))))

;; ---------------------------------------------------------------------------
;; Offline mode and per-transport navigate / cursor-provenance smoke tests
;; ---------------------------------------------------------------------------

(defmacro with-offline-repl (ns-form &rest body)
  "Run BODY as if no CIDER session were connected.
The shared navigation-context operation supplies NS-FORM and a local auto-keyword
token; every nREPL entry point is stubbed to an error, so a body that reaches
for the REPL fails loudly."
  (declare (indent 1))
  `(cl-letf (((symbol-function 'cider-connected-p) (lambda () nil))
             ((symbol-function 'cider-current-repl) (lambda (&rest _) (error "no REPL offline")))
             ((symbol-function 'cider-nrepl-sync-request:eval)
              (lambda (&rest _) (error "no eval offline")))
             ((symbol-function 'clara-explorer--navigation-context)
              (lambda (_src _line _col transport _conn)
                (unless (eq transport 'bb)
                  (error "offline navigation-context must use bb, got %S" transport))
                (test--make-ctx-hash :production "my.ns/r"
                                     :kind :rule
                                     :side :lhs
                                     :caller-ns "my.ns"
                                     :ns-form ,ns-form
                                     :token "::thing")))
             ((symbol-function 'clara-explorer--resolve-token)
              (lambda (&rest _) (error "offline must not resolve over the REPL"))))
     ,@body))

(ert-deftest prepare-query-offline-sends-the-raw-token-and-ns-form ()
  "E1 — no connection plus bb: the raw token and `:ns-form', and no REPL call."
  (let ((clara-explorer-transport 'auto))
    (with-temp-buffer
      (with-offline-repl "(ns my.ns)"
        (let ((query (clara-explorer--prepare-query)))
          (should query)
          (should (eq (plist-get query :transport) 'bb))
          (should-not (plist-get query :conn))
          (should (equal (plist-get (plist-get query :input) :token) "::thing"))
          (should (equal (plist-get (plist-get query :input) :ns-form) "(ns my.ns)"))
          (should (eq (plist-get query :origin) (current-buffer))))))))

(ert-deftest offline-commands-run-over-bb ()
  "E2 — navigate and both provenance commands over a stubbed bb, no nREPL."
  (let ((clara-explorer-transport 'auto) sent provenance-inputs)
    (with-temp-buffer
      (with-offline-repl "(ns my.ns)"
        (cl-letf (((symbol-function 'clara-explorer--bb-selection) (lambda () "{sel}"))
                  ((symbol-function 'clara-explorer--bb-eval)
                   (lambda (_sel input)
                     (setq sent input)
                     (test--make-ctx-hash :error "done")))
                  ((symbol-function 'clara-explorer--provenance-display)
                   (lambda (_query direction input)
                     (push (list direction input) provenance-inputs)))
                  ((symbol-function 'message) (lambda (&rest _) nil)))
          (clara-explorer-navigate-producer)
          (should sent)
          (should (string-match-p (regexp-quote ":token \"::thing\"") sent))
          (should (string-match-p (regexp-quote ":ns-form \"(ns my.ns)\"") sent))
          (clara-explorer-show-producer-provenance)
          (clara-explorer-show-consumer-provenance)
          (should (= 2 (length provenance-inputs)))
          (should (equal (mapcar #'car provenance-inputs) '(:consumer :producer)))
          (let* ((root-input (cadr (car provenance-inputs)))
                 (cursor-input (plist-get (plist-get root-input :node) :input)))
            (should (equal (plist-get cursor-input :token) "::thing"))
            (should (equal (plist-get cursor-input :ns-form) "(ns my.ns)"))))))))

(ert-deftest nrepl-commands-wire-navigation-context-to-navigate-and-provenance ()
  "nREPL smoke: navigate and cursor-provenance flow through shared navigation-context."
  (let ((clara-explorer-transport 'nrepl) nav-code prov-inputs source-calls)
    (with-temp-buffer
      (insert "(ns my.ns)\n(r/defrule r [?x <- Doc] => 1)\n")
      (goto-char (point-min))
      (search-forward "Doc")
      (goto-char (match-beginning 0))
      (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
                ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
                ((symbol-function 'clara-explorer--navigation-context)
                 (lambda (src line col transport conn)
                   (push (list src line col transport conn) source-calls)
                   (test--make-ctx-hash :production "my.ns/r"
                                        :kind :rule
                                        :side :lhs
                                        :caller-ns "my.ns"
                                        :ns-form "(ns my.ns)"
                                        :token "Doc")))
                ((symbol-function 'clara-explorer--resolve-token)
                 (lambda (tok ns conn)
                   (should (equal "Doc" tok))
                   (should (equal "my.ns" ns))
                   (should (eq 'conn conn))
                   "fq.Doc"))
                ((symbol-function 'clara-explorer--eval-edn)
                 (lambda (code _conn &optional _redact)
                   (setq nav-code code)
                   (test--make-ctx-hash :error "done")))
                ((symbol-function 'clara-explorer--provenance-display)
                 (lambda (query direction input)
                   (push (list (plist-get query :transport) direction input) prov-inputs)))
                ((symbol-function 'message) (lambda (&rest _) nil)))
        (clara-explorer-navigate-producer)
        (should nav-code)
        (should (string-match-p (regexp-quote ":production \"my.ns/r\"") nav-code))
        (should (string-match-p (regexp-quote ":token \"fq.Doc\"") nav-code))
        (should (string-match-p (regexp-quote ":ns-form \"(ns my.ns)\"") nav-code))
        (clara-explorer-show-producer-provenance)
        (should (= 2 (length source-calls)))
        (should (equal (list "(ns my.ns)\n(r/defrule r [?x <- Doc] => 1)\n" 2 21 'nrepl 'conn)
                       (car source-calls)))
        (should (= 1 (length prov-inputs)))
        (let* ((entry (car prov-inputs))
               (cursor-input (plist-get (plist-get (caddr entry) :node) :input)))
          (should (eq 'nrepl (car entry)))
          (should (eq :producer (cadr entry)))
          (should (equal "my.ns/r" (plist-get cursor-input :production)))
          (should (eq :lhs (plist-get cursor-input :side)))
          (should (equal "fq.Doc" (plist-get cursor-input :token)))
          (should (equal "(ns my.ns)" (plist-get cursor-input :ns-form))))))))

(ert-deftest prepare-query-refuses-a-forced-nrepl-with-no-connection ()
  "E3 — a forced nREPL transport offline refuses with a clear message."
  (let ((clara-explorer-transport 'nrepl))
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () nil)))
      (should-error (clara-explorer--prepare-query) :type 'user-error))))

(ert-deftest prepare-query-connected-resolves-and-keeps-ns-form ()
  "E4 — a connected REPL resolves the token and `:ns-form' rides along."
  (let ((clara-explorer-transport 'nrepl))
    (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
              ((symbol-function 'cider-current-repl) (lambda (&rest _) 'conn))
              ((symbol-function 'clara-explorer--context)
               (lambda (&optional _t _c) (list :production "my.ns/r" :kind :rule :side :lhs
                                               :caller-ns "my.ns" :ns-form "(ns my.ns)" :token "Doc")))
              ((symbol-function 'clara-explorer--resolve-token)
               (lambda (_token _ns _conn) "fq.Doc")))
      (let ((query (clara-explorer--prepare-query)))
        (should (eq (plist-get query :transport) 'nrepl))
        (should (eq (plist-get query :conn) 'conn))
        (should (equal (plist-get (plist-get query :input) :token) "fq.Doc"))
        (should (equal (plist-get (plist-get query :input) :ns-form) "(ns my.ns)"))))))

(ert-deftest prepare-query-offline-real-bb-roundtrip-with-multibyte-and-local-keyword ()
  "End-to-end offline query preparation through real `bb --navigation-context' on LHS and RHS."
  (skip-unless (and (test-helper--parseedn-real-p) (executable-find "bb")))
  (let ((clara-explorer-transport 'auto))
    (with-temp-buffer
      (insert "(ns my.ns\n  (:require [clara.rules :as r]))\n\n"
              ";; 日本語 😀 e\u0301\n"
              "(r/defrule x => (r/insert! (with-meta {:x 2} {:type ::thing})))\n\n"
              "(r/defrule y [?t <- ::thing] => (println ?t))\n")
      (cl-letf (((symbol-function 'cider-connected-p) (lambda () nil)))
        (goto-char (point-min))
        (search-forward "[?t <- ::thing")
        (backward-char 3)
        (let* ((query (clara-explorer--prepare-query))
               (input (plist-get query :input)))
          (should query)
          (should (eq (plist-get query :transport) 'bb))
          (should (equal (plist-get input :production) "my.ns/y"))
          (should (eq (plist-get input :side) :lhs))
          (should (equal (plist-get input :caller-ns) "my.ns"))
          (should (equal (plist-get input :token) "::thing"))
          (should (equal (plist-get input :ns-form)
                         "(ns my.ns\n  (:require [clara.rules :as r]))")))
        (goto-char (point-min))
        (search-forward "{:type ::thing")
        (backward-char 3)
        (let* ((query (clara-explorer--prepare-query))
               (input (plist-get query :input)))
          (should query)
          (should (equal (plist-get input :production) "my.ns/x"))
          (should (eq (plist-get input :side) :rhs))
          (should (equal (plist-get input :token) "::thing"))
          (should (equal (plist-get input :ns-form)
                         "(ns my.ns\n  (:require [clara.rules :as r]))")))))))

(ert-deftest prepare-query-connected-without-matching-repl-falls-back-to-bb ()
  "When `cider-connected-p' is non-nil yet `cider-current-repl' returns nil,
`auto' falls back to bb and does not attempt token resolution over a nil conn."
  (let ((clara-explorer-transport 'auto))
    (with-temp-buffer
      (insert "(ns my.ns)\n(r/defrule y [?t <- ::thing] => 1)\n")
      (cl-letf (((symbol-function 'cider-connected-p) (lambda () t))
                ((symbol-function 'cider-current-repl) (lambda (&rest _) nil))
                ((symbol-function 'clara-explorer--navigation-context)
                 (lambda (_src _line _col transport _conn)
                   (should (eq 'bb transport))
                   (test--make-ctx-hash :production "my.ns/y"
                                        :kind :rule
                                        :side :lhs
                                        :caller-ns "my.ns"
                                        :ns-form "(ns my.ns)"
                                        :token "::thing")))
                ((symbol-function 'clara-explorer--resolve-token)
                 (lambda (&rest _) (error "must not resolve over nil conn"))))
        (let ((query (clara-explorer--prepare-query)))
          (should query)
          (should (eq (plist-get query :transport) 'bb))
          (should-not (plist-get query :conn))
          (should (equal (plist-get (plist-get query :input) :token) "::thing")))))))

(ert-deftest source-root-dirs-offline-uses-the-origin-project-root ()
  "E5 — the default root is the parent of the origin buffer's project root."
  (let ((clara-explorer-source-roots nil))
    (with-temp-buffer
      (cl-letf (((symbol-function 'cider-current-repl) (lambda (&rest _) nil))
                ((symbol-function 'clara-explorer--buffer-project-root)
                 (lambda (&optional buffer)
                   (when (eq buffer (current-buffer)) "/checkouts/a-repo/"))))
        (let ((clara-explorer--origin-buffer (current-buffer)))
          (should (equal (clara-explorer--source-root-dirs nil) '("/checkouts/"))))))))

(provide 'clara-explorer-test)
;;; clara-explorer-test.el ends here
