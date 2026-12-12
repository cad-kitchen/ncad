PORT ?= 8097

.PHONY: help install build dev test lint verify package

help:
	@echo "make install   Build OCCT in .cache (skip when using an external OCC_PREFIX)"
	@echo "make build     Compile the Java and JNI kernel"
	@echo "make dev       Start PostgreSQL, the HTTP server and nREPL (PORT=$(PORT))"
	@echo "make test      Check Polylith and run Clojure and JavaScript tests"
	@echo "make lint      Index dependencies and lint Clojure sources"
	@echo "make verify    Run the full suite with coverage"
	@echo "make package   Build target/ncad.jar for this platform"

install:
	./scripts/install-occ.sh

build:
	clojure -M:build

dev: build
	@if [ -z "$$NCAD_WAL_JDBC_URL" ]; then docker compose up -d --wait --no-recreate postgres; fi
	clojure -M:dev:repl $(PORT)

test: build
	clojure -M:poly check
	clojure -M:dev:test
	node --test bases/cad-api/test/ncad/cad_api/*.test.mjs

lint:
	@classpath="$$(clojure -Spath -M:dev:test)" && \
		clojure -M:lint --lint "$$classpath" --dependencies --parallel --copy-configs
	clojure -M:lint --parallel --lint bases components dev libs deps.edn workspace.edn

verify:
	clojure -M:verify

package: build
	clojure -T:package uber
