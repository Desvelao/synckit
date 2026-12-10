# Synckit: Shared Sync Server Core — Design & Plan

Dec 4, 2026 · @Desvelao

## Context & goals

Build one reusable sync core, **synckit**, and give each offline Android app (PriceTracker, Garage Manager, later others) its own small server built on it. PriceTracker already has `offline` and `sync` flavors, a Ktor + PostgreSQL server and a `shared/protocol` module; synckit extracts the generic parts of that work so the next app gets sync in days, not weeks.

**Goals**

- The offline flavor stays fully offline: no `INTERNET` permission, no network code.
- The sync flavor works offline first and syncs whenever the self-hosted server is reachable.
- One server per app, each a thin layer over the shared core. A phone may connect to several servers of the same
  app at once (accounts, or public feeds without one); each record still lives on one server.
- Sharing between users (shopping lists, vehicles, public price feeds) is a core feature, not rebuilt per app.
- Photos and documents sync from the first version.
- Each app can add entities, merge rules, hooks and its own API endpoints.
- Kotlin + Room apps come first, but the protocol must allow clients built with other technologies later.

**Non-goals (for now)**

- Real-time collaboration (live cursors, websockets). Polling plus sync-on-change is enough.
- End-to-end encryption. The server is self-hosted; revisit later.
- A single multi-tenant server for all apps.

## Architecture

&#91;embedded content: synckit architecture · phone to app server to PostgreSQL\]

Only the highlighted layer is written per app; the phone library, the protocol and the server core are shared by every app.

## Repository & module layout

synckit lives in its own repo with three Gradle modules; each app repo consumes them and keeps only app-specific code.

| Module | Type | Used by | Contents |
| --- | --- | --- | --- |
| `synckit-protocol` | Kotlin/JVM library (kotlinx.serialization) | server + Android | Push/pull DTOs, change record, error codes, protocol version |
| `synckit-server` | Ktor library (not an app) | each app server | Auth, devices, spaces, sync engine, admin, migrations, extension DSL |
| `synckit-android` | Android library | `sync` flavor only | Outbox, sync worker, server settings, login, conflict callbacks |

**Clients in other technologies.** The protocol is plain JSON over HTTPS, described by an OpenAPI 3 spec (`synckit-protocol/openapi.yaml`) that is the source of truth. The Kotlin DTOs are generated from it. A Flutter, React Native, web or desktop app generates its own client from the same spec and follows the client contract in the Android client section; `synckit-android` is just the first implementation.

App repos keep today's shape:

```
pricetracker/
  android/   # depends on synckit-android in the sync flavor only
  server/    # small Ktor app: syncServer { ... } + app routes
  shared/    # app entity DTOs (replaces shared/protocol)
```

**How apps consume synckit:** a Gradle composite build (`includeBuild("../synckit")`) while it changes often, then versioned releases on GitHub Packages once the API settles. Builds keep running in the existing Docker toolchain.

## Core features (shared by every app)

Everything below ships in `synckit-server` and works without app code beyond registering entity types.

**Users & devices**

- Accounts with username + password (Argon2id hashes); the first user becomes admin.
- Sign-up mode is a server setting: `invite` (an invite code is required) or `open` (anyone who can reach the server). Admins can change it without a redeploy.
- Each phone registers as a device and gets a long-lived refresh token plus short-lived access tokens.
- Revoke a device (lost phone) without touching the others.

**Sync engine**

- Generic push/pull of change records for any registered entity type.
- Client-generated IDs, server-assigned sequence numbers, tombstones for deletes.
- Per-field last-write-wins by default; apps can override per entity.

**Spaces & sharing**

- Every record belongs to a space. Each user gets a personal space; shared spaces are created on demand.
- Members have a role: `owner`, `editor` or `viewer`. The server checks roles on every push and pull.
- Invite by username or by a one-time link/code.
- **Feeds:** a space can be published as a read-only feed with visibility `members` (only the users the owner picks) or `public` (every user on the server; a server setting can also open public feeds read-only to visitors who are not logged in). Other users subscribe to a feed and pull it like any space they can view.
- This is how PriceTracker shares shopping lists and price feeds, and Garage Manager shares vehicles, with no extra server code.

**Attachments (v1)**

- Photos and documents are blobs linked to a record (`record_type`, `record_id`) and follow that record's space and permissions.
- Content-addressed by SHA-256: the same file is stored once, and an upload the server already has is skipped.
- Upload and download are separate from push/pull, so record sync never waits for a large file; resumable chunked upload for slow connections.
- Stored on a disk volume (S3-compatible storage optional later); size and type limits are set per app, and each user has a storage quota (default set on the server, admins can override it per user). The quota counts records and files of the spaces a user owns, so a shared space counts against its owner; pushes that would grow usage past it are refused per change and retried by the client, while deletes always pass.
- Deleting the last record that uses a blob marks it for garbage collection.

**Operations**

- `/health` and `/version` endpoints, structured logs.
- Flyway migrations for core tables; apps add their own migration folder.
- Rate limiting on auth endpoints, request size limits on push.
- Admin CLI/endpoint: list users, reset password, create invite, export a user's data as JSON.

## Data model & sync protocol

The server stores app data as JSON payloads in one generic table, so the core never needs to know an app's schema.

**Core tables**

| Table | Key columns | Purpose |
| --- | --- | --- |
| `users` | id, username, password\_hash, is\_admin | Accounts |
| `devices` | id, user\_id, name, refresh\_token\_hash, last\_seen | Phones and revocation |
| `spaces` | id, kind (`personal` / `shared`), name, feed\_visibility (`none` / `members` / `public`) | Ownership, sharing and feed unit |
| `space_members` | space\_id, user\_id, role | Access control |
| `feed_subscriptions` | space\_id, user\_id | Feeds a user follows |
| `records` | space\_id, type, id, server\_seq, deleted, field\_versions, payload (jsonb), updated\_by | All synced app data |
| `blobs` | sha256, size, mime\_type, storage\_path, created\_by | Stored files |
| `attachments` | blob\_sha256, space\_id, record\_type, record\_id, name | Which record uses which file |
| `invites` | code, space\_id, role, expires\_at | Sharing links |
| `server_settings` | key, value | Sign-up mode and other admin settings |

**Rules**

- IDs: UUIDv7 created on the phone, so records made offline never collide.
- `server_seq`: one global Postgres sequence, bumped on every write. It is the pull cursor; phone clocks are never trusted for ordering.
- Deletes set `deleted = true` and keep the row (tombstone) so other devices learn about them. Tombstones older than 90 days can be purged; a device whose cursor is older does a full resync.
- `field_versions`: per-field `server_seq` of the last change, used for per-field merges.

**Endpoints**

1. `POST /sync/push` — the client sends a batch of changes `{type, id, space_id, base_seq, fields, deleted}`. The server checks the role, validates, merges and returns the new `server_seq` per record plus any rejects.
2. `GET /sync/pull?since=<seq>&limit=500` — returns changed records in every space the user belongs to or subscribes to, plus `next` and `has_more`.
3. `GET /sync/spaces` — the user's spaces, roles and subscribed feeds, so the app knows what it can edit.
4. `GET /feeds?visibility=public` and `POST /feeds/{space}/subscribe` — discover and follow feeds.
5. `HEAD /blobs/{sha256}`, `PUT /blobs/{sha256}` (chunked), `GET /blobs/{sha256}` — check, upload and download attachments; access is checked through the attachment's space.

**Conflicts**

- If `base_seq` is older than the server's field version, that field conflicts.
- Default resolution: the change that reaches the server last wins, per field (a price edit and a name edit on the same product both survive).
- Apps can register a custom merge per entity (see Extension points). Rejected changes come back to the client, which overwrites its local copy and can tell the user.

**Versioning**

- Every request sends `X-Synckit-Protocol: 1` and `X-App-Schema: <n>`.
- The server accepts old app schemas for a while and upgrades payloads with registered upcasters; it answers `426` when an app is too old.

## Extension points

An app server is a `main()` that calls `syncServer { }`; everything app-specific is declared there.

```kotlin
fun main() = syncServer {
    app(id = "pricetracker", schemaVersion = 3)

    entity("product")        // default rules are enough
    entity("store")
    entity("price") {
        immutable()          // prices are append-only history
    }
    entity("shopping_list") { shareable() }
    entity("shopping_list_item") {
        validate { require(it.string("name").isNotBlank()) }
        mergeField("checked") { local, remote -> local || remote }
        mergeField("quantity") { _, remote -> remote }
    }

    hooks {
        afterWrite("price") { rec -> priceIndex.update(rec) }
    }

    migrations("db/pricetracker")   // app tables, e.g. a price index
    upcaster(from = 2) { rec -> rec.rename("qty", "quantity") }

    routes {
        authenticate { get("/stats/cheapest-store") { /* app-only API */ } }
    }
}
```

| Extension | What it does | Default |
| --- | --- | --- |
| `entity(type)` | Registers a syncable type | Required for every type |
| `validate` | Rejects bad payloads on push | No validation |
| `mergeField` / `merge` | Custom conflict rule per field or per record | Last write wins per field |
| `immutable()` | Create-only records (history, logs) | Off |
| `shareable()` | Type may live in shared spaces | Personal space only |
| `hooks` | `beforeWrite`, `afterWrite`, `onShare` callbacks | None |
| `migrations` | App-owned tables (indexes, aggregates) | None |
| `upcaster` | Upgrades payloads from old app schemas | None |
| `routes` | Extra Ktor routes with synckit auth | None |

Rule of thumb: keep data in `records`. Add typed tables only when the server itself must query the data (stats, search, reminders).

## Android client library

`synckit-android` is added only to the `sync` flavor; the `offline` flavor keeps a no-op implementation of the same interface, so app code never checks the flavor.

- **Sync interface in app code:** `interface SyncGateway { fun notifyChanged(type, id); suspend fun syncNow() }`. Offline flavor: empty methods. Sync flavor: the synckit implementation.
- **Outbox:** every local write also adds a row to an `outbox` table (type, id, changed fields, base\_seq) inside the same transaction. Push sends the outbox in batches and clears what the server accepted.
- **Local metadata:** each synced table gets `server_seq`, `space_id` and `deleted` columns; the library stores the pull cursor and the token in encrypted preferences.
- **Sync worker:** WorkManager, runs on app start, after local changes (debounced \~10 s), periodically (15 min, network required) and from a "Sync now" button. Order: push, then pull.
- **Entity adapters:** the app writes one small adapter per type (`toPayload` / `applyRemote`), so synckit never depends on Room or the app's schema.
- **Settings screen pieces:** server URL, login/register, device name, last sync time and errors, list of spaces and members, invite/join. Supports custom CA certificates for a self-hosted HTTPS server.
- **First sync of an existing offline install:** uploads all local data into the personal space; same application ID, so switching flavors keeps the data, as today.

**Attachments on the phone:** files are saved locally first and referenced by SHA-256. A separate WorkManager job uploads pending files on unmetered or any network (user setting) and downloads other users' files on demand, with a size-limited cache.

**Client contract (any technology)**

Any client, in any language, that follows these rules can sync with a synckit server:

1. Create record IDs as UUIDv7 on the device.
2. Record every local change in an outbox in the same transaction as the change.
3. Sync in order: upload missing blobs, push the outbox, then pull from the stored cursor until `has_more` is false.
4. Apply pulled records by `server_seq`; treat `deleted` as a local delete.
5. Send `X-Synckit-Protocol` and `X-App-Schema` headers; handle `426` by asking the user to update.

A conformance test suite in the synckit repo runs these rules against a test server, so a new client (Flutter, web, desktop) can prove it behaves correctly.

## Per-app customization

Both apps use the full core; the table shows only what each adds on top.

|  | PriceTracker | Garage Manager |
| --- | --- | --- |
| Client stack | Kotlin + Room | Kotlin + Room |
| Entities | product, store, price, category, tag, shopping\_list, shopping\_list\_item, receipt, receipt\_line | vehicle, fuel\_entry, service\_entry, reminder, expense, document |
| Shared | Shopping lists (and their items); price feeds | Vehicles (and their entries) |
| Attachments | Receipt photos, product photos | Invoices, insurance and registration documents, vehicle photos |
| Custom merges | Item `checked`: true wins; `quantity`: last write | Odometer: highest value wins |
| Immutable | price, receipt\_line | fuel\_entry (edits create a correction) |
| Hooks / tables | Price index for cheapest-store stats, including followed feeds | Next-service calculation |
| Extra routes | `/stats/cheapest-store`, `/feeds/prices` | Later: reminder push or email |

**Sharing a list that points to private products.** A shared list item references a product in the owner's personal space, which other members cannot read. Decision: each item stores a snapshot (`product_name`, `unit`, `last_price`, `store_name`) next to the optional `product_id`. Members see the snapshot; the owner's app can still link it to full price history.

**Sharing a vehicle.** The vehicle and all its entries move into a shared space together (`onShare` hook moves child records), so family members see the full history.

**Price feeds.** Each user chooses who sees their prices: nobody (default), selected users, or everyone on the server. Under the hood, the user's prices are copied into a feed space with that visibility, and other users follow it. Users can choose per store or per product what goes into the feed, and stop sharing at any time (the server removes the feed's records).

**Followed prices are read-only.** They stay the author's records: if the author edits or deletes a price, followers see the change, and unfollowing removes them. Followers never copy them into their own data.

**Matching remote products to your own.** A remote price is shown on one of your products when they match by either:

- **A shared property**, such as the barcode, matched automatically.
- **An explicit link** the user makes once, by remote ID `<username>_<productId>` (e.g. `bob_0193f2…`). Links are stored as a synced `product_link` record (local\_product\_id, source\_user, remote\_product\_id) in the user's personal space.

**Product history.** A product's history merges the local feed (prices the user entered) with remote feeds (followed users' prices). Each entry shows its source: "You" or the author's username. Remote entries can't be edited, and they can be included or excluded from the cheapest-store calculation.

## Deployment

Each app server runs as its own Docker Compose stack on the home server, behind the existing HTTPS reverse proxy.

- **One stack per app:** `pricetracker-server` + `pricetracker-db`, `garage-server` + `garage-db`. Separate databases keep apps isolated and easy to back up or move.
- **Shared base image:** synckit publishes a base image (JRE + healthcheck + config loading); app images only add their jar.
- **Config by env vars:** `DATABASE_URL`, `JWT_SECRET`, `PUBLIC_URL`, `BLOB_DIR`, `MAX_UPLOAD_MB`, DEFAULT\_USER\_QUOTA\_MB, PUBLIC\_FEEDS\_ANONYMOUS=true|false, and `REGISTRATION=invite|open` as the starting sign-up mode (admins can change it later).
- **Blob storage:** a Docker volume per app mounted at `BLOB_DIR`; the reverse proxy must allow large request bodies on `/blobs`.
- **HTTPS:** the reverse proxy terminates TLS with the private CA certificate; apps trust it through the custom CA setting.
- **Backups:** nightly `pg_dump` per database plus an rsync of the blob volume to the backup disk, keep 14 days; the admin JSON export is a second, app-readable backup.
- **Tests:** Testcontainers PostgreSQL for synckit's core tests (jsonb and sequences behave differently on H2); app servers can keep H2 for fast tests.

## Implementation plan

Six phases. PriceTracker is the first consumer because its server already exists; Garage Manager proves the core is really reusable.

### Phase 1 — Extract the core from PriceTracker

- [x] Create the `synckit` repo with the three modules and the Docker build toolchain
- [x] Write the OpenAPI spec for protocol v1 and generate the Kotlin DTOs from it
- [x] Move generic code from `pricetracker/server` and `shared/protocol` into synckit
- [x] Core auth: users, devices, tokens, invite codes, configurable sign-up mode

**Done when:** synckit core tests pass on PostgreSQL (Testcontainers). ✅ `make test-server`

### Phase 2 — Generic sync engine

- [x] Push and pull endpoints with `server_seq` cursor and paging
- [x] Tombstones and per-field last-write-wins
- [x] Blob endpoints: content-addressed storage, chunked upload, permission checks, garbage collection
- [x] Extension DSL: `entity`, `validate`, `merge`, `immutable`, `hooks`, `routes`, `migrations`
- [x] Client conformance test suite

**Done when:** a test app with two simulated devices converges after offline edits, deletes and conflicts. ✅ `ConvergenceTest`, `make conformance`

### Phase 3 — Android client library

- [x] `SyncGateway` interface with no-op offline implementation
- [x] Outbox, entity adapters, WorkManager sync worker
- [x] Attachment upload/download jobs and local file cache
- [x] Settings pieces: server URL, login, sync status, custom CA

**Done when:** two emulators running PriceTracker `dev-sync` sync products and prices both ways, including edits made offline. (Library done and unit-tested with `make test-android`; the emulator check needs Phase 4.)

### Phase 4 — Port PriceTracker to synckit

- [ ] Rewrite `pricetracker/server` as a thin `syncServer { }` app
- [ ] Migrate existing server data into `records` (one-off script)
- [ ] Check the offline flavor still has no `INTERNET` permission

**Done when:** existing sync users upgrade without losing data.

### Phase 5 — Spaces, sharing & feeds

- [x] Shared spaces, roles, invites, `/sync/spaces`
- [x] Feeds: `members` / `public` visibility, discovery and subscriptions
- [ ] Android UI: share a list, join by code, member list, follow a feed
- [ ] PriceTracker shopping-list snapshots and merge rules
- [ ] PriceTracker price feed: visibility setting, per-store/product choice, feed view

**Done when:** two users edit the same shopping list offline and both see the merged result.

### Phase 6 — Garage Manager server

- [ ] Add the `sync` flavor to Garage Manager
- [ ] `garage-server` with entities, odometer merge and vehicle sharing
- [ ] Note every change synckit needed; fix them in the core, not in the app

**Done when:** Garage Manager syncs and shares a vehicle with no copied code from PriceTracker.

## Risks & open questions

| Risk | Impact | Mitigation |
| --- | --- | --- |
| Core designed around PriceTracker only | Garage Manager needs hacks | Phase 6 is the reuse test; fixes go into synckit |
| Protocol leaks Kotlin-specific details | Other technologies cannot sync | OpenAPI spec is the source of truth; conformance tests run against the spec, not the Kotlin client |
| JSON payloads drift from app schema | Bad data, crashes on pull | `X-App-Schema` header, validators, upcasters |
| Local DB and outbox get out of step | Lost or duplicated changes | Write outbox row in the same Room transaction; idempotent push by record id + base\_seq |
| Attachments fill the disk | Server stops accepting writes | Per-app and per-user size limits, garbage collection, disk usage on `/health` |
| Public feeds expose more than intended | Privacy leak | Feeds off by default, explicit per-store/product choice, preview before publishing |
| Tombstone purge vs. long-offline phone | Deleted data comes back | Full resync when cursor is older than purge window |
| Composite build friction across repos | Slow iteration | Switch to published versions once the API is stable |

**Decisions**

- PriceTracker prices can be shared as a feed, with selected users or with everyone on the server; the user decides.
- Followed prices are read-only for now; they are never copied into the follower's data.
- Remote products match local ones by a shared property (barcode) or by a user-made link to `<username>_<productId>`; a product's history shows local and remote prices marked by source.
- Sign-up mode (invite-only or open) is configurable on each server.
- Whether visitors who are not logged in can read public feeds is configurable on each server.
- Photos and documents are part of the first version; the default per-user storage quota is configurable on each server.
- Garage Manager uses Kotlin + Room like PriceTracker; clients in other technologies must be possible later.

**Open questions**

- [ ] What happens to a product link when the remote product is deleted or the author stops sharing it: hide the link, or keep it and show "source unavailable"?
