# Changelog

Everything app repos need to know when synckit changes. Apps build against the working copy of
`../synckit`, so read this before touching sync code in an app (`/synckit update`, or the skill's
`reference/integration.md` §7):

```
make -C ../synckit changes SINCE=<commit from the app's synckit.integration>
```

## Tags

| Tag | What it means | Apps must act? |
| --- | --- | --- |
| `[breaking]` | An app's build or behaviour breaks unless it follows the **App migration** steps | yes |
| `[protocol]` | The HTTP/JSON protocol changed (openapi.yaml) | yes, for any client outside synckit-android |
| `[schema]` | A new core database migration (runs by itself on server start) | check the notes |
| `[android]` | synckit-android API or behaviour changed | yes, in the sync flavor |
| `[added]` | New feature, nothing to change | optional |
| `[changed]` / `[fixed]` | Behaviour change or fix without action needed | no |

Versions follow 0.x semver: the minor version goes up with breaking changes while synckit is in 0.x.
Unreleased changes are what the working copy contains now.

## [Unreleased]

- `[added]` `[schema]` **Optional server-side image reduction.** `attachments { reduceImages { maxEdgePx = 1600;
  jpegQuality = 80 } }` (off unless declared). A JPEG or PNG upload is stored as sent (its hash is its name) and a
  smaller copy (scaled to `maxEdgePx`, never up; JPEG at `jpegQuality`, PNG lossless) under its own hash; when a push
  attaches the original, the stored ref points at the copy, so other devices pull and verify the small file. Files that
  cannot be decoded, exceed 48 megapixels, are JPEGs with an EXIF rotation, or do not get smaller stay as uploaded. The
  per-file limit (`maxSizeMb` / `MAX_UPLOAD_MB`) still applies to the upload. `V6__blob_aliases.sql`. No wire change:
  the ref a client pulls may carry a different `sha256` than the one it pushed, so an app that compares them (for
  example to detect "a new photo from another phone") sees one extra download of the reduced copy.
- `[changed]` Admin UI: on wide screens the sidebar is sticky and window-tall, so the nav and its footer stay in
  view while a long page scrolls; a nav taller than the window scrolls on its own.
- `[added]` `[protocol]` **Invites, members and feeds tell more.** `GET /spaces/{id}/invites` lists a space's
  unexpired invites (owner only, never their codes: `SpaceInvite` {id, role, createdBy, createdAt, expiresAt, usedBy,
  usedAt}); `DELETE /spaces/{id}/invites/{inviteId}` revokes an unused one (409 when used). `Invite.id` (new invites to
  a space). `Member.joinedAt`. `Feed.followers`, `recordCount`, `typeCounts`, `updatedAt`; `Space.followers` for shared
  spaces the caller owns. All fields are optional: older clients ignore them.
- `[added]` `[schema]` `V5__invite_ids_member_joined.sql`: `invites.id` (backfilled), `invites.created_at`,
  `space_members.joined_at` (null for memberships made before it).
- `[added]` **Branding** for the web pages: `branding { name; version; logo; favicon; showPoweredBy }` in
  `syncServer { }` (unset keeps synckit's default, `""` hides it; logo and favicon are classpath resources served at
  `/branding/logo.<ext>` and `/branding/favicon.<ext>`), public `GET /api/branding` for an app's own pages, and
  `BRAND_NAME` / `BRAND_VERSION` overrides. The admin UI and account page use it (title, mark, favicon, version line);
  the admin title defaults to "<name> admin". The demo server is branded.
- `[added]` `[android]` `SynckitApi.invites` / `revokeInvite`, `SyncSettingsController.invites` / `revokeInvite`.

- `[added]` `[android]` **Several servers on one phone** (synckit-android). `Synckit` is now a hub of `SyncConnection`s,
  each with its own session (`EncryptedSessionStore("synckit_session_<id>")`), outbox rows, cursor, known spaces, file
  upload records, workers and `SyncSettingsController`. A connection is an account (`ConnectionMode.ACCOUNT`) or
  public feeds only (`ConnectionMode.PUBLIC`: follows public feeds anonymously with `settings.followPublic(id)` /
  `unfollowPublic` / `followedPublic()`; the follow list stays on the phone; unfollowing, or a feed that stops being
  public, deletes its copies through `deleteSpace`).
  - New: `Synckit.instance.connections` / `connectionsFlow` / `connection(id)` / `addConnection(mode)` /
    `removeConnection(id)` (signs out, drops its outbox and state; synced rows stay, except public feed copies),
    `ServerRef` (`id`, `mode`; `ServerRef.DEFAULT`), `SynckitApi.feedRecords`, `Synckit.forTests(...)`.
  - Every install has the **default connection** (`ServerRef.DEFAULT_ID`). `Synckit.instance.settings`, `engine`,
    `api`, `attachments`, `scheduler` and `sessions` are its, with the same session, work names and storage as
    before, so single-server apps (and `synckit-android-ui`) need no change. `Synckit.syncNow()` / `notifyChanged`
    now cover every active connection; `settings.syncNow()` syncs that connection.
  - `Outbox.record` / `recordDelete` / `get` / `pending` / `drop` take an optional trailing `server` (default
    connection when omitted); `Outbox.Entry.server` is new. **Changed:** `Outbox.count(db)` counts the default
    connection's changes; `count(db, null)` counts all.
  - `EntityAdapter` gains overloads that name the server (`applyRemote(db, server, record)`, `applyDelete`,
    `deleteSpace`, `unsynced`, `meta`). Their default bodies call the existing methods (and `unsynced` returns
    rows for the default connection only), so existing adapters compile. An app with several connections overrides
    them and keeps its bookkeeping per server.
  - `[schema]` (synckit's own tables in the app database): `SynckitSchema.VERSION = 2`. `synckit_outbox` and
    `synckit_state` are keyed by `server_id`, and the new `synckit_file_upload` records which server has which file.
    `SynckitSchema.create(db)` upgrades version 1 tables in place (rows become the default connection's) and stays
    idempotent; apps that already call it (at start-up or in a migration) need nothing else.
  - A sync only drops spaces of its own server: before, a second server's spaces would have been deleted.
  - Files: the store is shared (content-addressed); a file goes only to the servers whose pending changes attach it
    (plus, for the default connection, saved files nothing attaches yet), never to another server.
  - **App migration** (only to use several servers): add connections with `addConnection`, route each local change
    to one server with `Outbox.record(..., server = connection.id)`, override the server-aware adapter methods and
    keep `server_seq` / space per server; see the skill's `integration.md` §5.9.

- `[added]` `[android]` **`synckit-android-ui`: ready-made Compose sync screens** (optional module, sync flavor only).
  - `SyncSettingsSection` covers setup (server, custom CA, sign in, register), status ("Sync now", errors, quota and update
    warnings), storage, Wi-Fi-only files and sign out. `SpacesScreen` covers shared spaces, members, invite codes, join and leave.
    `FeedsScreen` covers publishing and following. `DevicesScreen` lists devices and signs out the others.
  - Material 3, no Hilt, no Navigation. Strings in `res/values` (`synckit_*`). The screens take a `SyncAccount`:
    `Synckit.instance.settings.asSyncAccount()`, or a fake in tests.
  - Add it with `"syncImplementation"(libs.synckit.android.ui)` and the catalog line
    `synckit-android-ui = { module = "dev.synckit:synckit-android-ui", version.ref = "synckit" }`; see the skill's
    `integration.md` §5.6.
  - The shared plugin classpath now has the Kotlin Compose plugin (`org.jetbrains.kotlin.plugin.compose`, at the
    Kotlin version) and Compose BOM `2026.09.00` / lifecycle `2.11.0`, the versions the apps use. Keep them in step.
- `[android]` `SyncSettingsController.syncNow()` and `attachmentsUnmeteredOnly` (read the Wi-Fi-only setting).
  Additive.

- `[added]` `[schema]` **Scheduled jobs:** `syncServer { jobs { every("name", 1.hours) { job -> … }; daily("name",
  at = LocalTime.of(7, 0), zone = …) { job -> … } } }`.
  - Each run is one transaction with `job.scope` (a `HookScope` without a user: `find`, `findRecords`, `upsert`,
    `delete`, `moveRecord`, `connection`), `job.now` and `job.name`. Record writes get new `server_seq` values.
  - A run that throws is rolled back and its error kept. One instance runs a job at a time. Last runs are stored in the new
    core table `job_runs` (migration `V4__job_runs.sql`), so restarts neither skip nor repeat runs.
  - Admins: a jobs card on the dashboard with "Run now", `GET /api/admin/jobs`, `POST /api/admin/jobs/{name}/run`
    (`[protocol]`: `AdminJob`, `AdminJobList`), CLI `jobs` and `run-job <name>`.
  - Nothing to migrate. The demo server has a `recount-notes` job.
- `[fixed]` Server-side record writes outside a push (in `onSpaceUpdate` / `onSpaceDelete` hooks, and now jobs) take the
  records write lock before getting a `server_seq`, so a pull can no longer skip them.
- `[added]` `[protocol]` `[schema]` **Personal API tokens and the account page.**
  - Users create long-lived tokens for scripts and integrations: `POST /api/me/tokens` (`CreateApiTokenRequest`:
    `name`, optional `expiresInDays`) returns `CreatedApiToken` with the token (`skt_...`) once; `GET /api/me/tokens`
    lists them (`ApiTokenList` of `ApiToken`: `id`, `name`, `prefix`, `createdAt`, `expiresAt?`, `lastUsedAt?`) and
    `DELETE /api/me/tokens/{id}` revokes one. Admins: `GET /api/admin/users/{id}/tokens`, `DELETE /api/admin/tokens/{id}`,
    CLI `tokens <user>` and `revoke-token <id>`. New table `api_tokens` (migration `V3__api_tokens.sql`).
  - A token is sent as `Authorization: Bearer <token>`, like an access token, and acts as its user on every
    endpoint, app routes under `authenticate { }` included. It cannot manage tokens, change the password or log
    out (403). Revoking, expiry or disabling the user stops it. Wrong tokens are rate-limited per address.
  - `SyncUser` gains `tokenId` and `viaApiToken` (defaults keep existing code compiling); `call.requireSession()`
    refuses token callers. The default auth provider is now synckit's own bearer provider instead of Ktor's
    `jwt { }`; `authenticate { }` and `authenticate(optional = true) { }` work as before.
  - New page `/account/` for every user: API tokens, devices, storage, password. `accountUi { enabled }` or
    `ACCOUNT_UI` turn it off. The admin Users page lists and revokes a user's tokens.
  - Nothing to migrate. If the app's reverse proxy only forwards `/api` and `/admin`, add `/account`.

- `[breaking]` `[schema]` `[protocol]` `[android]` **The storage quota now counts records as well as files, and charges
  everything in a space to the space's owner.**
  - Usage = live records of every space the user owns (their stored JSON size, new generated column
    `records.size_bytes`, migration `V2__storage_usage.sql`) + distinct files attached in those spaces + files they
    uploaded that nothing attaches yet. A shared space (household) counts against its owner, not the member who
    wrote it. A file attached by two owners counts for both. Before, a file counted only against whoever uploaded
    it first, and records never counted.
  - `GET /api/me/usage` returns `StorageUsage` (`recordCount`, `recordBytes`, `fileCount`, `fileBytes`, `usedBytes`,
    `quotaBytes`). `AdminUser.storageUsedBytes` is now the total, with new `recordBytes` / `fileBytes`;
    `AdminStats.recordBytes` is new. The admin UI shows the breakdown.
  - Push: with the new `PushRequest.retriesQuotaRejections = true`, a change that would grow a space owner's usage
    past their quota (hook writes included) is rejected with `QUOTA_EXCEEDED`. Deletes and shrinking edits always
    pass, so users can free space. Clients that do not set the flag are never refused (their usage still counts),
    so older app builds keep syncing.
  - Uploads: the 507 check uses the new total, so records now count too.
  - synckit-android sets the flag and keeps a `QUOTA_EXCEEDED` change in the outbox with its local copy (it used to
    drop rejected changes); a file refused with 507 stays pending without stopping the sync. New:
    `SyncStatus.quotaExceeded`, `SyncReport.quotaBlocked`, `SyncSettingsController.usage()` / `SynckitApi.usage()`,
    and `AttachmentStore.uploadPending(onQuotaExceeded)`.
  - Conformance: the reference client follows the same rules; new `quota` scenario (needs an admin:
    `CONFORMANCE_ADMIN=user:password`, or a fresh server; skipped otherwise).

  **App migration:**
  1. Nothing breaks at build time. Rebuild the server so the migration runs (it rewrites `records` once).
  2. Usage numbers rise, because records now count and shared spaces count against their owner. Check that the
     default quota (`DEFAULT_USER_QUOTA_MB`, admin settings) and per-user quotas still leave room.
  3. In the sync flavor's settings screen, show `settings.status.value.quotaExceeded` (for example "Storage full:
     some changes wait until you delete data") and, if useful, `settings.usage()` as "Storage used".

- `[added]` Server hooks on spaces: `hooks { onSpaceUpdate { change -> … } }` runs when an owner renames a space or
  changes its feed visibility (`change.before` / `change.after`: `SpaceInfo(id, kind, name, ownerId, feedVisibility)`),
  and `onSpaceDelete { space -> … }` runs before a shared space and its records are deleted. Both run in the request's
  transaction with a `HookScope` (`find`, `findRecords`, `upsert`, `delete`, `moveRecord`); throwing rejects the change.
  Use them to drop or rebuild what an app publishes in a feed when it is unpublished. Nothing to migrate.
- `[android]` `SyncSettingsController.deleteSpace(spaceId)` (and `SynckitApi.deleteSpace`): deletes a shared space
  (owner only, `DELETE /api/spaces/{id}`, already in the protocol). The next sync removes its data from every member's
  phone through the adapters' `deleteSpace`. Additive: nothing to migrate.

### 0.1.0 (initial)

The first version shared with app repos. Nothing to migrate: integrate from scratch with the `synckit`
skill (`make install-skill`, then `/synckit spec` in the app repo).

- `[added]` **Protocol v1** (`synckit-protocol/openapi.yaml`, DTOs generated from it):
  - All endpoints under `/api`.
  - Headers `X-Synckit-Protocol: 1` and `X-App-Schema: <n>`.
  - Push/pull with a global `server_seq` cursor, per-field merge, tombstones, `410 RESYNC_REQUIRED`.
  - `GET /api/sync/spaces` with backfill by `space=`.
- `[added]` **Server core** (`syncServer { }`):
  - Accounts with Argon2id, JWT access tokens, rotating refresh tokens per device, device revocation.
  - Sign-up modes `invite` and `open`; the first user becomes admin.
  - Personal and shared spaces, roles, invites, feeds (`members` and `public`), anonymous public feeds.
  - Content-addressed files with resumable uploads, quotas and garbage collection.
  - Admin API under `/api/admin/*`, an admin command-line tool, and maintenance jobs.
- `[added]` **Extension DSL:**
  - `entity { shareable, immutable, validate, mergeField, mergeJson, merge }`
  - `hooks { beforeWrite, afterWrite, onShare }`
  - `migrations`, `upcaster`, `attachments`, `routes`, `adminRoutes`
- `[added]` **Admin web UI** at `/admin/`:
  - On by default; `adminUi { enabled }` or `ADMIN_UI` turns it off.
  - App pages: `adminUi { tablePage, scriptPage, link }`.
- `[added]` **synckit-android:**
  - `Synckit.init`, `SynckitConfig`, `SynckitSchema`, `Outbox`, `EntityAdapter`
  - WorkManager scheduling, `AttachmentStore`, encrypted session, custom CA
  - `SyncSettingsController`
- `[added]` **synckit-gateway:** `SyncGateway` plus `NoopSyncGateway` for the offline flavor.
- `[added]` **Conformance suite:** JSON scenarios and a reference client
  (`make conformance`, `make conformance-dev`).
- `[added]` **Sharing with app repos:**
  - Composite build from `../synckit`, mounted at `/synckit` in containers.
  - The `synckit` Claude Code skill (`skills/synckit/`, installed with `make install-skill`). It holds
    the integration guide, the server DSL reference, the stages (`spec`, `server`, `android`, `sharing`,
    `update`, `status`), the per-app spec template, and known app decisions.
  - `make version` and `make changes`.
- `[changed]` **`make dev`:** builds the demo server with `installDist` in the toolchain container and
  runs the binary in `server-dev`, with a published port and no Gradle. A long-running Gradle in another
  network namespace used to block other builds on the shared Gradle cache lock.
