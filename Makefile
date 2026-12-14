PORT ?= 8097

.PHONY: help install web kernel build dev test lint verify package

help:
	@echo "make install   Build OCCT in .cache (skip when using an external OCC_PREFIX)"
	@echo "make web       Bundle the browser libraries from the npm lockfile"
	@echo "make kernel    Build the Java/JNI kernel"
	@echo "make build     Build the browser libraries and Java/JNI kernel"
	@echo "make dev       Start PostgreSQL, the HTTP server and nREPL (PORT=$(PORT))"
	@echo "make test      Check Polylith and run Clojure and JavaScript tests"
	@echo "make lint      Index dependencies and lint Clojure sources"
	@echo "make verify    Run the full suite with coverage"
	@echo "make package   Build target/ncad.jar for this platform"

install:
	./scripts/install-occ.sh

node_modules/.ncad-deps: package.json package-lock.json
	npm ci --ignore-scripts --no-audit --no-fund
	touch $@

web: node_modules/.ncad-deps
	npm run build

kernel:
	clojure -M:build

build: web kernel

dev: build
	@if [ -z "$$NCAD_WAL_JDBC_URL" ]; then docker compose up -d --wait --no-recreate postgres; fi
	clojure -M:dev:repl $(PORT)

test: kernel node_modules/.ncad-deps
	clojure -M:poly check
	clojure -M:dev:test
	npm test

lint:
	@classpath="$$(clojure -Spath -M:dev:test)" && \
		clojure -M:lint --lint "$$classpath" --dependencies --parallel --copy-configs
	clojure -M:lint --parallel --lint bases components dev libs deps.edn workspace.edn

verify:
	clojure -M:verify

package: kernel
	clojure -T:package uber
