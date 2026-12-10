# synckit server reference

The DSL, configuration, admin UI extensions and deployment of an app server built on synckit-server.
This is part of the `synckit` skill (`integration.md` §4 says when to use what).

## The `syncServer { }` DSL

```kotlin
fun main(args: Array<String>) = syncServer(args) {
    app(id = "pricetracker", schemaVersion = 3)

    entity("product")                                // default rules are enough
    entity("price") { immutable() }                  // append-only history
    entity("shopping_list") { shareable() }
    entity("shopping_list_item") {
        shareable()
        validate { require(it.string("name").isNotBlank()) }
        mergeField<Boolean>("checked") { current, incoming -> current || incoming }
    }
    entity("odometer") { mergeJson("km", Merges.max) }

    hooks {
        afterWrite("price") { rec -> priceIndex.update(connection, rec) }    // runs in the push transaction
        onShare("vehicle") { vehicle, fromSpace ->                           // move child records along
            findRecords(fromSpace, "fuel_entry", "vehicle_id", vehicle.id).forEach { moveRecord(it.type, it.id, vehicle.spaceId) }
        }
        onSpaceUpdate { change ->                                            // rename or feed visibility changed
            if (change.after.feedVisibility == FeedVisibility.NONE) findRecords(change.after.id, "price_copy").forEach { delete(it.type, it.id) }
        }
        onSpaceDelete { space -> /* clean app tables before the space's records go */ }
    }

    jobs {                                           // scheduled work, one transaction per run
        every("price-index", 1.hours) { job -> /* job.scope.findRecords(...), job.scope.connection, job.now */ }
        daily("reminders", at = LocalTime.of(7, 0), zone = ZoneId.of("Europe/Madrid")) { job -> /* ... */ }
    }

    migrations("db/pricetracker")                    // app tables, in their own Flyway history
    upcaster(from = 2) { rec -> rec.rename("qty", "quantity") }
    attachments {
        maxSizeMb = 25; allowedTypes("image/*", "application/pdf")
        reduceImages { maxEdgePx = 1600; jpegQuality = 80 }   // optional: keep a smaller copy of JPEG/PNG uploads
    }

    routes {
        authenticate {
            get("/stats/cheapest-store") {
                val user = call.syncUser()
                call.synckit.db.read { c -> /* query app tables */ }
            }
        }
    }
}
```

- A merge receives `current` (the server copy) and `incoming` (the pushed value). It runs only when
  both sides changed the field since the client's `baseSeq`. Otherwise the newer write wins.
- `validate` sees the merged record. Throw (with `require`, or by reading a missing field with
  `it.string(...)`) to reject the change.
- Hooks get a `HookScope`: `connection` (the push transaction), `userId`, `find`, `findRecords`,
  `moveRecord`, `upsert` and `delete`. `onSpaceUpdate` (an owner renamed a space or changed its feed visibility;
  `before`/`after` `SpaceInfo`) and `onSpaceDelete` (before a shared space's records are deleted) run in that
  request's transaction the same way; throwing (e.g. `ValidationException`) rejects the change. Server-side writes get new `server_seq` values, so every device
  pulls them.
- Jobs (`jobs { every(name, interval) / daily(name, at, zone) }`) get a `JobContext`: `scope` (a `HookScope`
  with `userId = null`), `now` and `name`. See "Scheduled jobs" below.
- `call.syncUser()` in app routes is the caller, from a device session or a personal API token
  (`viaApiToken` / `tokenId` tell them apart). `authenticate { }` accepts both; nothing to configure. Use
  `call.requireSession()` for anything a token must not do.
- Upcasters upgrade pushed payloads from older app schemas. Clients older than the oldest unbroken
  upcaster get `426`. Stored data is always at the current schema, so keep schema changes additive
  for old clients that still pull.

## Configuration (environment variables)

| Variable | Default | Meaning |
| --- | --- | --- |
| `DATABASE_URL` | required | JDBC URL (a `postgres://` URL is accepted too) |
| `DATABASE_USER`, `DATABASE_PASSWORD` | none | Credentials |
| `JWT_SECRET` | required | At least 32 characters |
| `PUBLIC_URL` | `http://localhost:$PORT` | Public base URL |
| `PORT` | `8080` | Listen port |
| `BLOB_DIR` | `data/blobs` (`/data/blobs` in the image) | File storage |
| `MAX_UPLOAD_MB` | app's `attachments { maxSizeMb }` | Per-file limit |
| `DEFAULT_USER_QUOTA_MB` | `1024` | Starting default quota (admins change it later). It covers records **and** files of the spaces a user owns (see below) |
| `REGISTRATION` | `invite` | Starting sign-up mode: `invite` or `open` |
| `PUBLIC_FEEDS_ANONYMOUS` | `false` | Starting value: logged-out visitors may read public feeds |
| `ACCESS_TOKEN_TTL_SECONDS` | `900` | JWT lifetime |
| `TOMBSTONE_RETENTION_DAYS` | `90` | Tombstones older than this are purged; older cursors must resync |
| `BLOB_GC_GRACE_HOURS` | `24` | Unreferenced files are deleted after this |
| `MAX_PUSH_MB` | `4` | Push body limit |
| `TRUSTED_PROXY_HEADER` | none | E.g. `X-Forwarded-For`, used for rate limiting behind the reverse proxy |
| `LOG_FORMAT`, `LOG_LEVEL` | `json`, `INFO` | `text` for readable local logs |
| `ADMIN_UI` | the app's `adminUi { enabled }` (default on) | Serve the admin web UI at `/admin/` |
| `ACCOUNT_UI` | the app's `accountUi { enabled }` (default on) | Serve the account page at `/account/` (API tokens, devices, password) |
| `BRAND_NAME` | the app's `branding { name }` | App name on the web pages (non-empty values only) |
| `BRAND_VERSION` | the app's `branding { version }` | Version shown on the web pages (non-empty values only) |

The first user to register becomes admin. Admin endpoints live under `/api/admin/*`. The admin CLI covers
the same ground for when nobody can log in:
`<server> admin users | create-invite [hours] | reset-password <user> <pw> | set-admin <user> | set-quota <user> <mb> | registration [open|invite] | export <user> [file] | tokens <user> | revoke-token <id> | jobs | run-job <name> | maintenance`.

## Scheduled jobs

`jobs { }` declares server work that runs on a schedule: reminders, recalculations, clean-ups.

- `every(name, interval)` runs soon after the first start, then once per `interval` (at least 1 minute).
  `daily(name, at, zone)` runs once a day after `at`; a server that was down then runs it once when it comes back
  that day. The runner checks every minute.
- Each run is **one transaction** with `job.scope`: `find`, `findRecords`, `upsert`, `delete`, `moveRecord` and
  `connection` for app tables. Record writes get new `server_seq` values, so phones pull them, and they run the
  type's `afterWrite` hooks. They skip validators, role checks and quotas, like hook writes.
- Record writes hold synckit's global write lock until the run commits, so pushes wait meanwhile. Keep runs short:
  read first, then write.
- A run that throws is rolled back. Its error is recorded and the run still counts, so the job waits for its next
  slot instead of retrying every minute.
- Only one server instance runs a job at a time (a PostgreSQL advisory lock per job). Last runs live in the core
  table `job_runs`, so restarts neither skip nor repeat a run.
- Admins see jobs on the admin dashboard (last run, result, next run, "Run now"), via `GET /api/admin/jobs` and
  `POST /api/admin/jobs/{name}/run`, and with the CLI commands `jobs` and `run-job <name>`.
- Job names: lowercase letters, digits, `.`, `_`, `-`. They must be unique.

## API tokens and the account page

Users create personal API tokens for scripts and integrations, with `POST /api/me/tokens` (name, optional
`expiresInDays`) or on the account page at `http://<server>/account/`, which any user can sign in to. A token
(`skt_...`) is shown once and stored hashed. Send it as `Authorization: Bearer <token>`. It acts as its user on
every endpoint, app routes under `authenticate { }` included, and an admin's token carries admin rights. It
cannot list, create or revoke tokens, change the password or log out: those need a device session.
It stops working when revoked, expired or when the user is disabled. A password change does not revoke tokens.
Admins see and revoke a user's tokens on the admin Users page, `GET /api/admin/users/{id}/tokens` and
`DELETE /api/admin/tokens/{id}`.

The account page shares the admin UI's files and CSP and also shows devices, storage and a password form. Turn it off with
`accountUi { enabled = false }` or `ACCOUNT_UI=false`; the token API stays either way.

## Storage quota

Each user's usage (`GET /api/me/usage`, admin users list, `UsageService`) is:
- **records:** live records of every space the user owns (`records.size_bytes`, the length of the stored JSON
  with its field versions). A shared space counts against its owner, whoever wrote the records.
- **files:** distinct files attached in spaces the user owns, plus files they uploaded that nothing attaches yet. A
  file attached by two owners counts for both.

Uploads over the quota get 507 `QUOTA_EXCEEDED`. A push from a client that sets `retriesQuotaRejections`
(synckit-android does) gets per-change `QUOTA_EXCEEDED` rejections for changes that grow a space owner's usage
past the quota, counting what hooks write; deletes and shrinking edits always pass. Older clients are never
refused. Nothing to configure in the app.

## Admin UI

`http://<server>/admin/` is a web UI for admins:
- **Dashboard:** health, totals (storage: files and records), records per type.
- **Users:** storage used (records and files) against the quota, admin flag, disable, reset password, JSON export,
  device revocation.
- **Invites & settings:** sign-up invites, sign-up mode, anonymous feeds, default quota.
- **Records:** a read-only browser of all synced data, including attachments.

It ships inside `synckit-server` as plain HTML, CSS and ES modules, with no build step. Its rules:
- Signing in creates a device; logging out revokes it.
- Non-admins are turned away.
- It runs under a strict Content-Security-Policy.
- Every call goes through the admin JSON API under `/api/admin/*`.

Turn it off with `adminUi { enabled = false }` or `ADMIN_UI=false`; the JSON API stays either way.

An app adds pages for its own domain next to the core ones:

```kotlin
adminUi {
    title = "PriceTracker admin"

    // 1. Table page: rows come from Kotlin; the core renders search, paging and buttons. No frontend code.
    tablePage(id = "cheapest", title = "Cheapest stores") {
        description = "From the price index"
        columns("Store", "Products", "Avg price")
        rows { ctx -> ctx.db.read { c -> c.query("SELECT ...") { row(it.getString(1), it.getString(2), it.getLong(3), it.getString(4)) } } }
        action("reindex", label = "Reindex") { ctx, storeId -> priceIndex.rebuild(ctx.db, storeId); "Reindexed" }
        pageAction("reindex-all", label = "Reindex all", confirm = "Rebuild the whole index?") { ctx -> priceIndex.rebuildAll(ctx.db); null }
    }

    // 2. Script page: your own ES module from the classpath (src/main/resources/admin/vehicles.js).
    scriptPage(id = "vehicles", title = "Vehicles", resource = "admin/vehicles.js")

    // 3. A plain menu link.
    link(title = "Stats API", href = "/stats/cheapest-store")
}

// JSON for script pages: GET /api/admin/app/vehicles, admins only.
adminRoutes {
    get("vehicles") { call.respond(call.synckit.db.read { c -> /* ... */ }) }
}
```

**Table pages.**
- `row(id, cells...)` builds a row. Cells are shown as text.
- The core filters rows by the search box and pages them (`pageSize`, default 50).
- Throwing from an action, for example with `require`, shows the message as an error.

**Script pages.** A script page module exports `default function render(el, api)`:
- `el` is the page body.
- `api.get/post/patch/delete(path)` call `/api` + `path` as the signed-in admin.
- `api.h(tag, attrs, ...children)` builds DOM without `innerHTML`.
- `api.toast(msg)` and `api.navigate('#/records')` are available.
- Style it with the UI's classes (`card`, `btn`, `pill`, `tiles`, `inline`, `stack`).

The demo server has one page of each kind (`examples/demo-server`).

## Branding

The admin UI, the account page and `GET /api/branding` (public, for an app's own pages) show synckit's look until
the app brands them:

```kotlin
branding {
    name = "PriceTracker"              // titles and brand text ("PriceTracker admin" unless adminUi { title } is set)
    version = BuildInfo.VERSION        // shown on the login and dashboard
    logo = "branding/logo.svg"         // classpath resource: svg, png, webp or ico; served at /branding/logo.svg
    favicon = "branding/favicon.svg"   // served at /branding/favicon.svg
    showPoweredBy = false              // hide "synckit <version> · protocol <n>"
}
```

Unset values keep synckit's default; `""` hides one (`logo = ""` shows no mark, `version = ""` no version). A
missing resource or an unsupported type fails when the app is built. `BRAND_NAME` and `BRAND_VERSION` override name
and version per deployment. Only the declared logo and favicon are served, with the pages' strict CSP headers.

## Spaces: invites, members and feeds

- `GET /api/spaces/{id}/invites` (owner) lists the space's unexpired invites, open or used, **without codes** (they
  are stored hashed; a code is shown once, by `POST .../invites`, whose answer now has the invite's `id`).
  `DELETE /api/spaces/{id}/invites/{inviteId}` revokes an unused one (409 if used). Android:
  `settings.invites(spaceId)` / `settings.revokeInvite(spaceId, id)`.
- `Member.joinedAt`: when the member joined (absent for memberships older than synckit 0.2).
- `GET /api/feeds` items carry `followers`, `recordCount`, `typeCounts` (live records per type) and `updatedAt`;
  `Space.followers` is filled for shared spaces the caller owns.

## Deploying an app server

App images start from `synckit-base` (JRE, non-root user, `/api/health` healthcheck, `/data/blobs`
volume). Each app's Dockerfile builds `installDist` and copies the result in:

```dockerfile
FROM synckit-base
COPY --chown=app build/install/pricetracker-server /opt/app
ENV APP_NAME=pricetracker-server
```

For a full multi-stage image that builds synckit from source, see `integration.md` §3 (or `../synckit/docker/demo.Dockerfile`). Put the server behind the HTTPS reverse
proxy and allow large request bodies on `/api/blobs`. Back up with `pg_dump` plus the blob volume; the JSON
export is a second backup that apps can read.
