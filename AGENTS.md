# AGENTS.md: working on synckit

synckit is the shared sync core used by several app repos (price-tracker-app, garage-manager, …). The
apps build against this working copy through a Gradle composite build (`../synckit`). So **every change
here reaches every app at once**, and apps learn what changed only from CHANGELOG.md.

The design is in PLAN.md and usage in README.md. App integration lives in the `synckit` skill,
`skills/synckit/`: SKILL.md plus `reference/` (integration guide, server DSL reference, stages, app spec
template, app notes).

## Commands (everything runs in Docker; `make help` lists all)

| Command | Use |
| --- | --- |
| `make image` | Build the toolchain image (once) |
| `make build` | Compile all modules, the Android AAR included |
| `make test` | Unit tests (server on Testcontainers PostgreSQL, Android with Robolectric) |
| `make check` | Tests + Android lint: run before finishing any change |
| `make conformance` | Conformance suite against a fresh demo stack: run after protocol or engine changes |
| `make openapi` | Validate the spec and regenerate DTOs |
| `make dev` | Demo server on :8080 (admin UI at /admin/) |
| `make version`, `make changes SINCE=<commit>` | What app repos record and read |
| `make install-skill`, `make uninstall-skill` | Install or remove the `synckit` skill in your Claude Code profile |

Run Gradle through `make`. A bare `docker compose run dev` lacks Docker socket access, so Testcontainers
fails.

## Module map

| Module | Contents |
| --- | --- |
| `synckit-protocol` | `openapi.yaml` (**source of truth**) → generated DTOs; `Protocol` constants |
| `synckit-gateway` | `SyncGateway`, `NoopSyncGateway` (offline flavor dependency: keep it network-free) |
| `synckit-server` | Ktor library: `dsl/` (syncServer DSL, admin UI DSL), `auth/`, `spaces/`, `records/` (engine), `blobs/`, `admin/` (service, CLI, UI routes), `http/` (module, routes); UI in `resources/synckit-admin/`; core migrations in `resources/db/synckit/` |
| `synckit-android` | Outbox, engine, workers, attachments, session, settings controller |
| `synckit-android-ui` | Optional Compose screens on `SyncSettingsController` (via `SyncAccount`); strings `synckit_*` |
| `synckit-conformance` | JSON scenarios + reference client |
| `examples/demo-server` | Example app server; keep it using every extension point |

## Rules

1. **CHANGELOG first.** Any change an app can notice goes under `## [Unreleased]` in CHANGELOG.md, with
   tags (see its table). Apps can notice changes to the protocol, the DSL, synckit-android or gateway
   APIs, configuration, Docker or Gradle wiring, plugin or SDK versions, and core migrations.
   - A `[breaking]` entry must carry an **App migration:** block with exact steps an app agent can follow
     (before/after code, commands).
   - Internal refactors with no visible effect need no entry.
2. **Protocol changes start in `synckit-protocol/openapi.yaml`.**
   - Run `make openapi`. Never hand-edit generated DTOs.
   - Never break wire compatibility silently: add optional fields with defaults.
   - Breaking wire changes need `Protocol.VERSION` thought through and a `[protocol][breaking]` entry.
3. **Core database changes** are new Flyway files `V<n>__*.sql` in `synckit-server/src/main/resources/db/synckit/`.
   Never edit an applied migration. Tag them `[schema]`.
4. **Keep the skill true.** `skills/synckit/` is the integration guide and the server reference. When an
   integration step, template, DSL feature, configuration variable, stage or troubleshooting fact
   changes, update it in the same change.
   - Templates must compile: when unsure, build a scratch consumer (`reference/integration.md` §2–3).
   - The installed skill is a copy: after committing, run `make install-skill` to refresh your
     profile.
   - New per-app decisions go in `reference/app-notes.md`.
5. **Versions:** `synckitVersion` in gradle.properties. On a release, move `[Unreleased]` entries under
   `## [x.y.z] (date)` and bump the version; while in 0.x, breaking changes bump the minor version.
6. **Plugin and SDK versions** (`gradle/libs.versions.toml`, compileSdk) must stay in step with the apps
   (they share the composite build's plugin classpath). Bumping them is an app-visible change.
7. **Tests:**
   - Every engine, protocol or DSL change gets a server test; `TestKit.kt` is the harness.
   - Client behaviour gets Android tests (`FakeServer` in `TestSupport.kt`).
   - Changes to the client contract get a conformance scenario.
8. **Admin UI:**
   - Plain ES modules, no build step.
   - Build the DOM with `h()` (never `innerHTML` with data).
   - Keep the CSP strict: no inline scripts or styles in HTML, no third-party URLs.
9. Fixes that an app needs belong here, not in the app (PLAN.md, phase 6). No app-specific code in core
   modules: apps extend through the DSL.
