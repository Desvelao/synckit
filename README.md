# synckit

A reusable offline-first sync core for self-hosted Android apps. Each app gets its own small server built
on `synckit-server`, and its `sync` flavor uses `synckit-android`. The `offline` flavor stays free of
network code. The design is in [PLAN.md](PLAN.md); this README covers how to use and run it.

| Module | What it is |
| --- | --- |
| `synckit-protocol` | `openapi.yaml`, the protocol's source of truth, plus the Kotlin DTOs generated from it and `Protocol` constants |
| `synckit-gateway` | `SyncGateway` and `NoopSyncGateway`, the only synckit dependency of an app's offline flavor (pure Kotlin) |
| `synckit-server` | Ktor library: `syncServer { }` DSL, auth, devices, spaces, sharing, feeds, sync engine, blobs, admin, jobs |
| `synckit-android` | Android library: outbox, sync engine, WorkManager jobs, attachments, encrypted session, settings controller |
| `synckit-android-ui` | Optional Compose screens for the sync flavor: settings section, shared spaces, feeds, devices |
| `synckit-conformance` | Language-neutral JSON scenarios and a reference client that runs them against a live server |
| `examples/demo-server` | A small app server (notebooks and notes), used by `make dev` and as the conformance target |

## Development (everything runs in Docker)

```bash
make image        # once: build the synckit-dev toolchain image (JDK 17 + Android SDK)
make test         # unit tests; server tests start PostgreSQL with Testcontainers
make dev          # demo server from source on :8080 with PostgreSQL (Ctrl-C to stop)
make conformance  # build the images, start a throwaway stack, run the conformance suite
make help         # every target
```

Useful targets:

| Target | Action |
| --- | --- |
| `make build` | Compile every module, including the Android AAR |
| `make openapi` | Validate the spec and regenerate the DTOs |
| `make test-server`, `make test-android`, `make test-protocol` | Run one module's tests |
| `make test-stack` | Server tests against the compose `db` instead of Testcontainers |
| `make check` | All tests plus Android lint |
| `make conformance-dev` | Conformance suite against a server already running (`make dev`, or `CONFORMANCE_URL`) |
| `make up`, `make down`, `make logs`, `make psql` | Production-like stack (`synckit-base` image plus demo jar) |
| `make admin ARGS="users"` | Admin CLI inside the running server container |
| `make docker-base`, `make docker-image` | Build the runtime base image and the demo image |
| `make publish-local` | `publishToMavenLocal` (lands in the Gradle cache volume) |
| `make shell` | bash in the toolchain container |

Without Docker (CI, or a local JDK and Android SDK), run Gradle on the host: `make test RUN=`.
Server-only builds skip the Android module when there is no SDK, or with `-Psynckit.android=false`.

The toolchain container mounts the Docker socket for Testcontainers. The Makefile passes the
socket's group as `DOCKER_GID`, so run Gradle through `make`, not through a bare
`docker compose run dev`. To reuse an existing Gradle cache volume, put
`GRADLE_CACHE_VOLUME=<volume>` in `.env`.

`make dev` and `make up` share the same database volume. Server settings (sign-up mode, anonymous
feeds, default quota) are seeded from the environment only once, so whichever command ran first sets
them. Change them later with `make admin ARGS="registration invite"` or `PATCH /api/admin/settings`.

## Writing an app server

An app server is a `main()` calling `syncServer(args) { … }`. The reference covers:
- the DSL: entities, merges, hooks, upcasters, attachments, routes;
- every configuration variable;
- the admin UI and its extension pages (`adminUi`, `adminRoutes`);
- deployment.

It lives in the synckit skill: [skills/synckit/reference/server-dsl.md](skills/synckit/reference/server-dsl.md).
[examples/demo-server](examples/demo-server) uses every extension point.

The admin UI is at `http://<server>/admin/`; the first registered user is admin. `ADMIN_UI=false` turns it
off. Every user can sign in at `http://<server>/account/` to create personal API tokens (`skt_...`, sent as
`Authorization: Bearer`) for scripts, and to manage devices and their password. `ACCOUNT_UI=false` turns
that page off.

## Protocol

Every endpoint lives under `/api` (for example `POST /api/sync/push`). The spec's paths are relative to
that base, so a client's base URL is `https://<server>/api`. The rest of the URL space is free for the
admin UI and app pages.

[`synckit-protocol/openapi.yaml`](synckit-protocol/openapi.yaml) is the source of truth. Its header
documents the client contract. In short:

1. Create record IDs as UUIDv7 on the device.
2. Record every local change in an outbox, in the same transaction as the change.
3. Sync in this order: upload missing blobs, push the outbox, then pull from the cursor until
   `hasMore` is false.
4. Apply pulled records by `serverSeq`. A tombstone means a local delete, unless the record is live
   in another space (that is what a move looks like). Keep pending local edits on top of pulled
   copies.
5. Send `X-Synckit-Protocol: 1` and `X-App-Schema: <n>`. On `426`, ask the user to update.
6. After `GET /api/sync/spaces`, backfill spaces that are new to the device with
   `/api/sync/pull?space=<id>&since=0`, and delete local records of spaces that are gone.
7. On `410 RESYNC_REQUIRED`, pull everything again from 0.

To prove a client in another technology works, implement `ClientAdapter`
(`synckit-conformance/src/main/kotlin/.../ClientAdapter.kt`) in that client's test harness and replay
`synckit-conformance/src/main/resources/scenarios/*.json`. `ReferenceClient` is the executable version
of the contract. The conformance target must register a `shareable()` type (default `note`, set
`CONFORMANCE_TYPE`) that accepts a string field `title`, and allow open sign-up (or set
`CONFORMANCE_INVITE`).

## Android integration (sync flavor)

How the sync flavor uses synckit-android (outbox, adapters, `Synckit.init`, settings controller,
attachments) is in [skills/synckit/reference/integration.md](skills/synckit/reference/integration.md) §5.

## Using synckit from an app repo

Apps build against this working copy: their Gradle builds call `includeBuild("../synckit")`, and their
Docker containers mount it at `/synckit`.

The integration knowledge ships as a self-contained Claude Code skill, `synckit`
([skills/synckit/](skills/synckit/SKILL.md)). Install it once into your profile:

```bash
make install-skill      # finds your Claude Code profile, says which, asks to confirm (PROFILE=<dir> to skip)
make uninstall-skill
```

Then, in Claude Code inside an app repo:

| Command | Does |
| --- | --- |
| `/synckit status` | Read-only report: spec, stages done, pending synckit changes |
| `/synckit spec` | Writes the app's integration spec `docs/synckit-app.md` (entities, sharing, migration) with you |
| `/synckit server` | Builds the app's sync server on synckit (and migrates an existing one) |
| `/synckit android` | Moves the Android `sync` flavor to synckit-android |
| `/synckit sharing` | Shared spaces, invites and feeds, as the spec says |
| `/synckit update` | Applies synckit's CHANGELOG App migrations since the app's `synckit.integration` |

The skill is a copy. After changing it (`skills/synckit/`), run `make install-skill` again; `/synckit
status` warns when the installed copy is older than the checkout. Its references
(`skills/synckit/reference/`) are also the human docs:
- `integration.md`: Gradle and Docker wiring, server and Android templates, checks, keeping up,
  troubleshooting;
- `server-dsl.md`: the DSL, configuration, admin UI, deployment;
- `stages.md`;
- `app-spec-template.md`;
- `app-notes.md`.

Apps keep up through [CHANGELOG.md](CHANGELOG.md), `make version` and `make changes SINCE=<commit>`.
Working on synckit itself: [AGENTS.md](AGENTS.md).

## Implementation notes

These are decisions made while building PLAN.md:

- **Ordering.** Every transaction that writes records takes one advisory lock before `nextval`, so
  records commit in `server_seq` order and a pull cursor never skips a slow writer. Write throughput
  is serialized, which is fine for a self-hosted server.
- **Moves.** A record that changes space leaves a tombstone in the old space and gets a new row in
  the new one. Readers of only the old space see a delete; readers of both see a move.
- **`merged` in push results.** It is true when the stored record differs from the client's copy plus
  its change: a custom merge decided, or other fields changed since `baseSeq`. Clients clear the
  outbox on accept and take the stored version from the pull that follows.
- **Delete against edit.** If a record was deleted on the server after the client's `baseSeq`, the
  edit is rejected with `CONFLICT` and the tombstone. The delete wins.
- **Feeds.** Following is opt-in. Viewers of a `members` feed, and any user for a `public` feed, read
  it only after subscribing. Owners and editors always read it. Unpublishing removes the
  subscriptions. A type without `shareable()` may live in a personal space or in a published feed,
  never in a plain shared space.
- **Sign-up invites.** In `invite` mode only admin invites (`/api/admin/invites`) admit new accounts.
  Space invites add existing users to spaces.
- **File access.** The uploader, readers of any space with a record that attaches the file, and
  anonymous visitors for files in public feeds (when allowed). Dedup means knowing a file's SHA-256 is
  treated as having the file.
- **Android cursor storage.** The pull cursor is kept in the app's database (`synckit_state`), not in
  preferences, so it commits atomically with the records it covers. Tokens stay in
  EncryptedSharedPreferences.
- **Signing out** keeps local data and the outbox. Signing in as a different user on the same
  install is not supported without clearing app data.
