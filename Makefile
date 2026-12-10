# synckit shortcuts. Locally every command runs inside Docker (the synckit-dev image).
# On CI or with a local JDK + Android SDK, run Gradle on the host instead:  make <target> RUN=

# docker-compose.yml runs containers as $UID:$GID so they can write to the checkout. Shells do not export these.
export UID := $(shell id -u)
export GID := $(shell id -g)
# Group owning the Docker socket, so Testcontainers can start PostgreSQL from inside the dev container.
export DOCKER_GID := $(shell stat -c %g /var/run/docker.sock 2>/dev/null || echo 0)

COMPOSE ?= docker compose
RUN     ?= $(COMPOSE) run --rm dev
GRADLE   = $(RUN) ./gradlew --console=plain
# Gradle without the Android module: faster for server-only work.
GRADLE_JVM = $(GRADLE) -Psynckit.android=false
PORT    ?= 8080
ARGS    ?=
# Throwaway stack for `make conformance`: separate project, ports and volumes, open sign-up.
CONFORMANCE_PORT ?= 18080
CONFORMANCE_STACK = PORT=$(CONFORMANCE_PORT) DB_PORT=15432 REGISTRATION=open $(COMPOSE) -p synckit-conformance

.DEFAULT_GOAL := help
.PHONY: help list modules tasks image shell build assemble openapi test test-protocol test-server test-android \
        test-stack conformance conformance-dev check lint dev dev-down up down logs ps psql docker-image docker-base admin \
        publish-local clean distclean version changes install-skill uninstall-skill

##@ Info
help: ## List the available targets
	@awk 'BEGIN {FS = ":.*## "} /^##@/ {printf "\n\033[1m%s\033[0m\n", substr($$0, 5)} \
	  /^[a-zA-Z_-]+:.*## / {printf "  \033[36m%-15s\033[0m %s\n", $$1, $$2}' $(MAKEFILE_LIST)

list: help ## Alias of help

modules: ## List the Gradle modules
	$(GRADLE) -q projects

tasks: ## List the Gradle tasks (ARGS=--all for everything)
	$(GRADLE) -q tasks $(ARGS)

##@ Sharing with apps (run from an app repo: make -C ../synckit <target>)
SYNCKIT_VERSION = $(shell sed -n 's/^synckitVersion=//p' gradle.properties)

version: ## Print the synckit version and commit, for an app's synckit.integration file
	@echo "version=$(SYNCKIT_VERSION)"
	@echo "commit=$$(git rev-parse --short HEAD 2>/dev/null || echo none)$$(test -z "$$(git status --porcelain 2>/dev/null)" || echo ' (+uncommitted changes)')"
	@echo "date=$$(date +%F)"

changes: ## What changed since an app last integrated: make changes SINCE=<commit>
	@test -n "$(SINCE)" || { echo "usage: make changes SINCE=<commit from the app's synckit.integration>"; exit 2; }
	@git rev-parse -q --verify "$(SINCE)^{commit}" >/dev/null || { echo "unknown commit: $(SINCE)"; exit 2; }
	@echo "synckit $(SYNCKIT_VERSION) at $$(git rev-parse --short HEAD), changes since $(SINCE):"
	@echo; echo "== CHANGELOG.md: added lines (apply every App migration, oldest first) =="
	@git diff --no-color $(SINCE) -- CHANGELOG.md | sed -n 's/^+\([^+]\)/\1/p; s/^+$$//p' | grep . || echo "(no CHANGELOG changes)"
	@echo; echo "== Commits =="
	@git log --oneline --no-decorate $(SINCE)..HEAD | grep . || echo "(none)"
	@echo; echo "== Uncommitted changes in the synckit working copy (apps build against them) =="
	@git status --short | grep . || echo "(none)"

install-skill: ## Install the `synckit` Claude Code skill into your profile (asks to confirm; PROFILE=<dir> to skip)
	@tools/skill.sh install

uninstall-skill: ## Remove the `synckit` skill installed by install-skill (asks to confirm)
	@tools/skill.sh uninstall

##@ Toolchain
image: ## Build the Docker dev image (once, and after docker/dev.Dockerfile changes)
	$(COMPOSE) build dev

shell: ## Open a bash shell in the dev container
	$(COMPOSE) run --rm dev bash

##@ Build & test
build: ## Compile every module and assemble jars + the Android AAR
	$(GRADLE) assemble

openapi: ## Regenerate the Kotlin DTOs from synckit-protocol/openapi.yaml (also validates the spec)
	$(GRADLE) :synckit-protocol:openApiValidate :synckit-protocol:openApiGenerate

test: ## All unit tests (server tests start PostgreSQL with Testcontainers)
	$(GRADLE) :synckit-protocol:test :synckit-gateway:test :synckit-server:test :synckit-android:testDebugUnitTest \
	  :synckit-android-ui:testDebugUnitTest

test-protocol: ## Protocol module tests
	$(GRADLE_JVM) :synckit-protocol:test

test-server: ## Server core tests on PostgreSQL (Testcontainers)
	$(GRADLE_JVM) :synckit-server:test

test-android: ## Android library unit tests (Robolectric + MockWebServer; Compose screens)
	$(GRADLE) :synckit-android:testDebugUnitTest :synckit-android-ui:testDebugUnitTest

test-stack: ## Server tests against the compose `db` instead of Testcontainers
	$(COMPOSE) up -d --wait db
	$(COMPOSE) run --rm -e TEST_JDBC_URL=jdbc:postgresql://localhost:$${DB_PORT:-5432}/synckit \
	  -e TEST_JDBC_USER=synckit -e TEST_JDBC_PASSWORD=$${POSTGRES_PASSWORD:-synckit} dev \
	  ./gradlew --console=plain -Psynckit.android=false :synckit-server:cleanTest :synckit-server:test

conformance: docker-base ## Run the conformance suite against a fresh demo stack (own project and port 18080)
	$(CONFORMANCE_STACK) up -d --build --wait server
	$(RUN) env CONFORMANCE_URL=http://localhost:$(CONFORMANCE_PORT) ./gradlew --console=plain -Psynckit.android=false \
	  :synckit-conformance:conformanceTest; status=$$?; $(CONFORMANCE_STACK) down -v; exit $$status

conformance-dev: ## Run the conformance suite against the server of `make dev` (or CONFORMANCE_URL)
	$(GRADLE_JVM) :synckit-conformance:conformanceTest

check: ## Every test plus Android lint
	$(GRADLE) check

lint: ## Android lint only
	$(GRADLE) :synckit-android:lintDebug :synckit-android-ui:lintDebug

##@ Run
# `run` containers outlive a closed terminal; one left behind would hold the port, so `make dev` replaces it.
STOP_DEV_SERVER = docker ps -q --filter label=com.docker.compose.project=synckit --filter label=com.docker.compose.service=server-dev | xargs -r docker stop >/dev/null

dev: ## Run the demo app server from source on :8080 (PORT=...) with PostgreSQL (Ctrl-C to stop)
	@$(STOP_DEV_SERVER)
	$(GRADLE_JVM) :examples:demo-server:installDist
	$(COMPOSE) up -d --wait db
	$(COMPOSE) run --rm --service-ports server-dev

dev-down: ## Stop the dev server (if left running) and the dev database
	@$(STOP_DEV_SERVER)
	$(COMPOSE) stop db

up: docker-base ## Build and start the demo server image + PostgreSQL in the background
	$(COMPOSE) up -d --build --wait server

down: ## Stop the stack (data volumes are kept)
	$(COMPOSE) down

logs: ## Follow the stack logs
	$(COMPOSE) logs -f

ps: ## Show the stack's containers
	$(COMPOSE) ps

psql: ## Open psql on the stack database
	$(COMPOSE) exec db psql -U synckit synckit

admin: ## Run the admin CLI in the server container, e.g. make admin ARGS="users"
	$(COMPOSE) exec server synckit-entrypoint admin $(ARGS)

##@ Images & release
docker-base: ## Build the synckit-base runtime image (app server images start FROM it)
	docker build -f docker/base.Dockerfile -t synckit-base:latest .

docker-image: docker-base ## Build synckit-base and the synckit-demo app image
	$(COMPOSE) build server

publish-local: ## Publish synckit modules to Maven local (/gradle/.m2 in the cache volume)
	$(GRADLE) publishToMavenLocal

clean: ## Remove build outputs
	$(GRADLE) clean

distclean: clean ## Also remove the stack's volumes (database, blobs) and local data
	$(COMPOSE) down -v
	rm -rf data
