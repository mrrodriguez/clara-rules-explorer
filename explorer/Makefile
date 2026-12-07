.PHONY: test test-source-context-bb bb-smoke-test lint clean reflection-check format format-check regen-fixture regen-artifacts demo-setup demo-run hierarchy-run repl bench-source-context bench-source-context-bb

SHELL := /bin/bash

test:
	clojure -M:test:run-tests

# Run the shared source-context corpus and policy tests under bb.
test-source-context-bb:
	bb bin/source-context-test.bb

# Verify every :clara-rules-explorer/bb-loaded namespace requires under bb.
bb-smoke-test:
	bb bin/bb-shared-smoke-test.bb

# Measure the shared source-context operation over the shared large fixtures (JVM).
bench-source-context:
	clojure -M:dev:test -m clara.explorer.dev.source-context-bench

# Same measurement under babashka.
bench-source-context-bb:
	bb bin/source-context-bench.bb

# Start a headless nREPL server with dev and test dependencies loaded (for Conjure, CIDER, etc.)
repl:
	clojure -M:dev:test:nrepl

# Serialize the demo session (loan-app rules) to demo-data/session.bin.
demo-setup:
	clojure -M:demo-setup

# Start the demo explorer server (loan-app rules session) on port 9001.
demo-run:
	clojure -M:demo-run -s demo-data/session.bin \
	  --annotations '{:enrichment :auto-detect}' \
	  -l test-resources/clara/explorer/annotations/loan-doc-rules-annotations.edn

# Start the loan-hierarchy-rules explorer server (keyword hierarchy, tuple
# fact types) on port 9201 — used by the hierarchy e2e project and for
# exploring hierarchy-specific features.  Override the port with PORT=NNNN.
hierarchy-run:
	clojure -M:hierarchy-run $(PORT)

# Regenerate test-resources/.../loan-doc-rules-annotations.edn (the
# annotation layer fixture used by core/api/smoke/source-sink tests).
regen-fixture:
	clojure -M:test -i dev/clara/explorer/dev/regen_fixture.clj -e "(clara.explorer.dev.regen-fixture/-main)"

# Regenerate test-resources/rules-annos/ (the checked-in persistence example).
regen-artifacts:
	clojure -M:test -i dev/clara/explorer/dev/regen_artifacts.clj -e "(clara.explorer.dev.regen-artifacts/-main)"

lint:
	clojure -M:lint --lint src test dev

format:
	cljfmt fix src test dev

format-check:
	cljfmt check src test dev

clean:
	rm -rf target .cpcache

reflection-check:
	./bin/ci/check-reflection.sh
