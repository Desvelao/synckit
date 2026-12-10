# Integrating synckit into an app

How an app repo (PriceTracker, Garage Manager, …) builds its sync server on synckit and adds the `sync`
flavor to its Android app. It is part of the `synckit` skill and written for coding agents first, so it
gives exact steps, templates and checklists. Its sources live in the synckit repo
(`skills/synckit/`); `make install-skill` there installs the skill into a Claude Code profile.

The other references in this skill:
- `server-dsl.md`: the DSL, configuration, admin UI extensions and deployment.
- `stages.md`: the integration stages.
- `app-spec-template.md`: the per-app spec.
- `app-notes.md`: known per-app decisions.

> **synckit is under development.** Apps build against the working copy of `../synckit`; nothing is
> pinned. Before touching sync code in an app, run the "Keeping up with synckit" procedure (§7).

## 0. Rules for agents working in an app repo

1. **Never copy synckit code into the app.** Use it through the composite build (§2).
2. **Do not edit `../synckit` from an app task** unless the user asks. If the app needs something synckit
   lacks, stop and report it: what is missing, why the app needs it, and a suggested API. Fixes go into the
   core, not the app (PLAN.md, phase 6).
3. **Read `../synckit/CHANGELOG.md` since the commit in the app's `synckit.integration`** before changing
   sync code, and apply its "App migration" notes first (§7).
4. **The protocol is `../synckit/synckit-protocol/openapi.yaml`.** Don't guess endpoints or fields;
   the Kotlin DTOs (`dev.synckit.protocol.model.*`) are generated from it.
5. **Offline flavor stays offline.** It may depend on `synckit-gateway` only, never on `synckit-android`.
   No `INTERNET` permission, no network code.
6. Keep payload field names stable. Renames and removals need an `upcaster` and a `schemaVersion` bump (§4.3).

## 1. How sharing works

```
~/projects/
  synckit/                 ← this repo (working copy, under development)
  price-tracker-app/       ← app repo: uses ../synckit through a Gradle composite build
  garage-manager/
```

- Each app Gradle build calls `includeBuild(<synckit dir>)`. Dependencies on `dev.synckit:<module>` are
  then built from the synckit sources. Every app always uses the current synckit working copy.
- The synckit dir is `SYNCKIT_DIR` if set, else `../synckit` or `../../synckit`. Inside the app's
  Docker containers, mount synckit at `/synckit` and set `SYNCKIT_DIR=/synckit` (§3).
- Modules an app uses:

| Module | Where | Purpose |
| --- | --- | --- |
| `dev.synckit:synckit-server` | app server | `syncServer { }`, everything server-side |
| `dev.synckit:synckit-gateway` | Android, both flavors | `SyncGateway`, `NoopSyncGateway` (pure Kotlin, no network) |
| `dev.synckit:synckit-android` | Android, **sync flavor only** | outbox, engine, workers, attachments, settings controller |
| `dev.synckit:synckit-protocol` | comes with the above | generated DTOs, `Protocol` constants |

- **Keep plugin versions aligned.** In a composite build, the app and synckit share plugin classpaths.
  Use the same AGP, Kotlin and kotlinx.serialization versions as `../synckit/gradle/libs.versions.toml`
  (today AGP 9.2.1, Kotlin 2.4.21, serialization 1.13.0, JDK 17, compileSdk 37). When synckit bumps
  them, the CHANGELOG says so.
- The version in dependency coordinates (`0.1.0-SNAPSHOT`) is nominal. The composite build substitutes
  the project, whatever the version, so you don't need to update it on every synckit change.

## 2. Gradle wiring (each Gradle build that uses synckit)

In every `settings.gradle.kts` that needs synckit (PriceTracker has two builds, `android/` and `server/`;
do both):

```kotlin
// synckit is used from its sibling checkout (composite build): SYNCKIT_DIR, else ../synckit or ../../synckit.
val synckitDir: File = listOfNotNull(System.getenv("SYNCKIT_DIR"), "../synckit", "../../synckit")
    .map { file(it) }
    .firstOrNull { it.resolve("settings.gradle.kts").isFile }
    ?: error("synckit not found: clone it next to this repo (../synckit) or set SYNCKIT_DIR")
includeBuild(synckitDir)
```

Add the coordinates to the app's version catalog (`gradle/libs.versions.toml`):

```toml
[versions]
synckit = "0.1.0-SNAPSHOT"   # nominal: the composite build uses ../synckit whatever this says

[libraries]
synckit-server  = { module = "dev.synckit:synckit-server",  version.ref = "synckit" }
synckit-gateway = { module = "dev.synckit:synckit-gateway", version.ref = "synckit" }
synckit-android = { module = "dev.synckit:synckit-android", version.ref = "synckit" }
synckit-android-ui = { module = "dev.synckit:synckit-android-ui", version.ref = "synckit" }  # optional Compose screens
```

A server-only build must not need the Android SDK. Keep the server in its own Gradle build (as
PriceTracker does), or include Android modules only when `ANDROID_HOME` is set. synckit itself skips its
Android module without an SDK, or with `-Psynckit.android=false`.

## 3. Docker wiring

**Toolchain containers** (the services that run `./gradlew`): mount synckit and tell Gradle where it is.

```yaml
services:
  dev:
    # ... existing settings ...
    environment:
      SYNCKIT_DIR: /synckit
    volumes:
      - .:/repo
      - ${SYNCKIT_DIR_HOST:-../synckit}:/synckit
      - gradle-cache:/gradle
```

Keep Gradle running only in toolchain containers. Gradle processes that share a cache volume coordinate
over the network: a long-running Gradle (for example `./gradlew run`) in a container on a different
network blocks every other build with "Timeout waiting to lock journal cache". To run a server for
development, build it with `installDist` in the toolchain container, then run the binary in a service
with a published port. synckit's own `make dev` works that way.

**Server image**: the app's Docker build context doesn't contain `../synckit`, so pass it as an extra
BuildKit context:

```yaml
  server:
    image: <app>-server
    build:
      context: .
      dockerfile: server/Dockerfile
      additional_contexts:
        synckit: ${SYNCKIT_DIR_HOST:-../synckit}
```

```dockerfile
# server/Dockerfile
FROM eclipse-temurin:17-jdk-jammy AS build
WORKDIR /src/app
COPY . .
COPY --from=synckit . /src/synckit
RUN --mount=type=cache,target=/root/.gradle \
    SYNCKIT_DIR=/src/synckit ./gradlew --no-daemon --console=plain :server:installDist -x test

FROM synckit-base
COPY --from=build --chown=app /src/app/server/build/install/<app>-server /opt/app
ENV APP_NAME=<app>-server
```

Adjust paths to the app's layout. For PriceTracker, whose server build lives in `server/`, run Gradle from
`/src/app/server` and copy `server/build/install/pricetracker-server`.

`synckit-base` is a local image (JRE, non-root user, `/api/health` healthcheck, `/data/blobs`). Build
it before the app image:

```make
SYNCKIT_DIR_HOST ?= ../synckit
image-server:
	$(MAKE) -C $(SYNCKIT_DIR_HOST) docker-base
	docker compose build server
```

Add a `.dockerignore` excluding `**/build`, `**/.gradle`, `**/.kotlin`, keystores and local property files.

## 4. The app server

### 4.1 Module and entry point

```kotlin
// server/build.gradle.kts
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}
kotlin { jvmToolchain(17) }
application {
    mainClass.set("<package>.server.MainKt")
    applicationName = "<app>-server"
}
dependencies {
    implementation(libs.synckit.server)
    testImplementation(kotlin("test"))
}
tasks.test { useJUnitPlatform() }
```

```kotlin
// server/src/main/kotlin/<package>/server/Main.kt
fun main(args: Array<String>) = syncServer(args) {
    app(id = "<app>", schemaVersion = 1)        // bump schemaVersion when payloads change shape (§4.3)

    entity("product")                           // one line per synced type; see the checklist in §4.2
    entity("shopping_list") { shareable() }
    entity("price") { immutable() }

    migrations("db/<app>")                      // app tables: src/main/resources/db/<app>/V1__*.sql
    hooks { afterWrite("price") { rec -> /* update app tables via `connection` */ } }

    adminUi { title = "<App> admin" /* tablePage / scriptPage / link: server-dsl.md "Admin UI" */ }
    adminRoutes { /* admin-only JSON for script pages, at /api/admin/app/... */ }
    routes { /* public or authenticate { } app routes, outside /api */ }
}
```

The full DSL, with an example of every extension, is in this skill's `server-dsl.md`. If the synckit
checkout is available, `../synckit/examples/demo-server` is a complete small app server to copy from.

### 4.2 Checklist per entity type

For every table the app syncs, decide and write down (as a comment next to `entity(...)`):

- [ ] **Type name:** lowercase, `[a-z][a-z0-9_]*`, stable forever.
- [ ] **Shared?** `shareable()` if records may live in shared spaces (lists, vehicles). Without it, only
      in personal spaces and published feeds.
- [ ] **History-like?** `immutable()` for create-only records (prices, log lines). Add
      `allowDelete = true` if users may delete them.
- [ ] **Conflicts:** the default is per-field last-write-wins. For a field where that is wrong, add a
      `mergeField<T>("field") { current, incoming -> … }` or `mergeJson("field", Merges.max)`
      (examples: checked → true wins, odometer → max).
- [ ] **Validation:** `validate { … }` for invariants the server must enforce. It sees the merged record.
- [ ] **Children:** if sharing a parent must move children along, add an `onShare(parent)` hook that
      calls `moveRecord` on them.
- [ ] **Files:** attachments go in `Change.attachments`, never inside fields. Set
      `attachments { maxSizeMb; allowedTypes(...) }`.
- [ ] **Server-side queries?** Keep data in synckit's `records` table. Add app tables (`migrations`) only
      for what the server itself must query (stats, search), kept current by hooks.

### 4.3 Changing payloads later

- Adding an optional field: no action.
- Renaming or removing a field:
  1. Bump `schemaVersion`.
  2. Add `upcaster(from = <old>) { rec -> rec.rename("old", "new") }`.
  3. Set the Android app's `SynckitConfig(appSchema = <new>)` in the same release.

  Clients below the oldest unbroken upcaster get `426` and are asked to update.

### 4.4 Configuration, compose, Makefile

- Environment variables: `server-dsl.md` › "Configuration". You need at least `DATABASE_URL`,
  `DATABASE_USER`, `DATABASE_PASSWORD` and `JWT_SECRET` (32+ characters). Typical extras:
  `REGISTRATION`, `PUBLIC_URL`, `ADMIN_UI`.
- Compose: a `db` service (postgres:17-alpine with a healthcheck) plus `server` (above). Publish the
  server port, put HTTPS in front (the reverse proxy must allow large bodies on `/api/blobs`), and add a
  volume for `/data/blobs`.
- Suggested app Makefile targets:
  - `server-test`
  - `image-server`
  - `server-up` / `server-down`
  - `server-dev` (`installDist`, then run the binary)
  - `conformance` (§6)

### 4.5 Server tests

Test app-specific rules (validators, merges, hooks, app routes) with Ktor `testApplication` and
`synckitModule(Synckit.start(config, app))` against PostgreSQL. Testcontainers needs the Docker socket
mounted in the toolchain container. If the synckit checkout is available,
`../synckit/synckit-server/src/test/kotlin/dev/synckit/server/TestKit.kt` shows the harness. Don't re-test synckit's core behaviour; synckit's own suite covers it.

## 5. The Android `sync` flavor

### 5.1 Dependencies and flavors

```kotlin
dependencies {
    implementation(libs.synckit.gateway)            // both flavors: the SyncGateway seam
    "syncImplementation"(libs.synckit.android)      // sync flavor only (brings INTERNET permission)
    "syncImplementation"(libs.synckit.android.ui)   // optional: ready-made Compose sync screens (§5.6)
}
```

### 5.2 Database

- **synckit tables:** create them in the app's Room database (they hold the outbox, cursor and file
  state). The statements are idempotent, so running them on every open covers new installs and upgrades:
  ```kotlin
  Room.databaseBuilder(...)
      .addCallback(object : RoomDatabase.Callback() {
          override fun onOpen(db: SupportSQLiteDatabase) = SynckitSchema.create(db)
      })
  ```
  Only the sync flavor needs them. Put the callback in sync-flavor code, or run it in both flavors; it is
  harmless offline.
- **Metadata on synced tables:** add `serverSeq: Long = 0` (`server_seq`) and `spaceId: String?`
  (`space_id`) to each synced Room entity, with a normal Room migration.
- **IDs:** new rows get UUIDv7 ids made on the device.

### 5.3 Writing data: every local change goes through the outbox

```kotlin
roomDb.withTransaction {
    dao.upsert(product)
    Outbox.record(
        roomDb.openHelper.writableDatabase, type = "product", id = product.id,
        spaceId = product.spaceId ?: personalSpaceId,
        fields = buildJsonObject { put("name", product.name); put("price", product.price) },  // changed fields
        baseSeq = product.serverSeq,
    )
}
gateway.notifyChanged("product", product.id)        // debounced sync; no-op offline
```

Deletes use `Outbox.recordDelete(db, type, id, spaceId, baseSeq)`. Writes in the offline flavor may call
`Outbox` too, since the tables exist and nothing reads them. Simpler is a sync-flavor repository wrapper,
or making the outbox call only when `gateway.isAvailable`.

### 5.4 One adapter per synced type

```kotlin
class ProductAdapter : EntityAdapter {
    override val type = "product"
    override fun applyRemote(db: SupportSQLiteDatabase, record: RemoteRecord) { /* upsert row from record.fields, store record.serverSeq + record.spaceId */ }
    override fun applyDelete(db: SupportSQLiteDatabase, id: String) { /* delete or soft-delete */ }
    override fun deleteSpace(db: SupportSQLiteDatabase, spaceId: String) { /* delete rows of that space */ }
    override fun unsynced(db: SupportSQLiteDatabase): List<LocalRecord> = /* rows with server_seq = 0, full payload */
    override fun meta(db: SupportSQLiteDatabase, id: String): Pair<Long, String?>? = /* (server_seq, space_id) or null */
}
```

Adapters run inside synckit's transaction on the app database: plain SQL through `db`, no Room DAOs
with their own transactions. Pending local edits are already merged into `record.fields`.
In the synckit checkout, `synckit-android/src/test/kotlin/dev/synckit/android/TestSupport.kt`
(`NoteAdapter`) is a working example.

### 5.5 Start-up and DI (Hilt)

```kotlin
// src/sync/.../SyncModule.kt
@Module @InstallIn(SingletonComponent::class)
object SyncModule {
    @Provides @Singleton
    fun gateway(@ApplicationContext ctx: Context, db: AppDatabase): SyncGateway =
        Synckit.init(ctx, SynckitConfig(
            appSchema = 1,                                       // = server schemaVersion
            adapters = listOf(ProductAdapter(), PriceAdapter()),
            database = { db.openHelper.writableDatabase },
            defaultServerUrl = BuildConfig.SYNC_URL,             // optional prefill
        ))
}

// src/offline/.../SyncModule.kt
@Module @InstallIn(SingletonComponent::class)
object SyncModule {
    @Provides @Singleton fun gateway(): SyncGateway = NoopSyncGateway
}
```

Inject `SyncGateway` into the `Application` (or touch it in `onCreate`) so `Synckit.init` runs at process
start. WorkManager may start the process for a background sync, and its workers need the instance.

### 5.6 Settings screen (sync flavor)

**Compose apps: use `synckit-android-ui`** (sync flavor only). It has ready-made Material 3 screens on the
app's theme, with strings in `res/values` (prefix `synckit_`; translate or override them by name). No Hilt and no
Navigation: wire them into the app's own nav graph.

```kotlin
// src/sync/.../SyncScreens.kt
import dev.synckit.android.Synckit
import dev.synckit.android.ui.*

private val account by lazy { Synckit.instance.settings.asSyncAccount() }

/** In the app's settings screen. */
@Composable
fun SyncSettings(nav: NavController) = SyncSettingsSection(
    account,
    onOpenSpaces = { nav.navigate("sync/spaces") },
    onOpenDevices = { nav.navigate("sync/devices") },
    onOpenFeeds = { nav.navigate("sync/feeds") },   // or null when the app has no feeds
)

fun NavGraphBuilder.syncRoutes(nav: NavController) {
    composable("sync/spaces") { SpacesScreen(account, onBack = { nav.popBackStack() }) }
    composable("sync/feeds") { FeedsScreen(account, onBack = { nav.popBackStack() }) }
    composable("sync/devices") { DevicesScreen(account, onBack = { nav.popBackStack() }) }
}
```

- `SyncSettingsSection`: set up sync (server URL, optional custom CA, sign in, register with an invite code). It
  also shows the account, status ("Sync now", last sync, errors, `quotaExceeded`, `updateRequired`), storage, links
  to the screens, the "Files on Wi-Fi only" switch and sign out.
- `SpacesScreen`: shared spaces, including create, rename, delete, members (add as editor or viewer, remove), invite codes
  (shown and shared), join and leave. Moving the app's data into a space ("share this list") stays an app action.
- `FeedsScreen`: publish an owned shared space (members or public, read-only) and follow other users' feeds. Apps
  whose feeds have their own rules (PriceTracker's price feed) keep their own feed screen.
- `DevicesScreen`: devices and their last seen time; sign out the others.
- `SyncAccount` is the seam the screens use. Tests and previews pass a fake.

**Otherwise**, draw the screens with the app's UI toolkit on top of `Synckit.instance.settings` (`SyncSettingsController`):

- `setServer(url, customCaPem)`: checks `/api/version` (the user enters the server root URL; the
  library adds `/api`).
- `register` / `login` / `logout`.
- `status: StateFlow<SyncStatus>`: last sync, errors, `updateRequired`, `quotaExceeded` (changes or files held
  back because the user's quota, or a shared space owner's, is full; they stay queued and go up once deleting
  data frees space).
- `usage()`: storage used against the quota (`StorageUsage`: records, files, total, quota). Records and files of a
  shared space count against its owner.
- Spaces: `spaces`, `createSpace`, `members`, `addMember`, `invite`, `join`, `leave`, `deleteSpace` (owner).
- Feeds: `publishFeed`, `feeds`, `follow`, `unfollow`.
- Devices: `devices`, `revokeDevice`.
- `attachmentsUnmeteredOnly` / `setAttachmentsUnmeteredOnly`.
- A "Sync now" button calls `gateway.syncNow()` (or `settings.syncNow()`).

### 5.7 Attachments

```kotlin
val ref = Synckit.instance.attachments.save(inputStream, "image/jpeg", name = "photo")   // stored locally, queued
Outbox.record(db, "receipt", id, spaceId, fields, baseSeq, attachments = listOf(ref))   // full list
val file = Synckit.instance.attachments.file(ref)                                       // downloads on demand
```

If the server declares `reduceImages`, a pulled record's ref may have a different `sha256` than the one pushed (the
reduced copy). Do not treat that as a new file from another device unless a download is acceptable: it costs one
download and nothing is re-uploaded.

### 5.8 Offline flavor check

Keep (or add) a build check that the merged offline manifest has no `INTERNET` permission, and that
offline code doesn't reference `dev.synckit.android`. PriceTracker's `check-manifests.sh` is the
pattern.

### 5.9 Several servers (optional)

`Synckit` is a hub of connections. Every install has the default one (`ServerRef.DEFAULT_ID`), which is all a
single-server app uses: `Synckit.instance.settings` and friends are its. To connect to more servers:

```kotlin
val kit = Synckit.instance
val home = kit.addConnection(ConnectionMode.ACCOUNT)            // then home.settings.setServer(url); login/register
val shop = kit.addConnection(ConnectionMode.PUBLIC)             // public feeds only, no account
shop.settings.setServer("https://prices.example.org")
shop.settings.feeds()                                           // public feeds (anonymous)
shop.settings.followPublic(feedId)                              // pulled on its next sync, read-only
Outbox.record(db, type, id, spaceId, fields, baseSeq, server = home.id)   // a change goes to one server
kit.syncNow()                                                   // every active connection
kit.removeConnection(shop.id)                                   // drops its feed copies and state
```

Rules for the app:
- Each record lives on **one** server, through its space. The app decides where a new local change goes
  (for example: its space's server, else the user's home connection, else nowhere) and passes `server` to
  `Outbox.record` / `recordDelete`.
- Override the server-aware adapter methods (`applyRemote(db, server, record)`, `applyDelete`, `deleteSpace`,
  `unsynced`, `meta`) and keep `server_seq`, space and pending state per `(server, type, id)`. Space ids are UUIDs,
  but a row synced with one server must not be overwritten by another server's bookkeeping.
- Records of a public connection are copies of someone's feed: keep them read-only, like followed feeds.
- Each connection has its own status (`connection.settings.status`), storage (`usage()`) and sign-out.

## 6. Verify an integration

- [ ] The app builds in both flavors, and the offline manifest has no INTERNET permission.
- [ ] Server tests pass.
- [ ] The conformance suite passes against the app's server. Run it from synckit with the app server
      running (its sign-up open, and a `shareable()` type that accepts a string field `title`):
      `make -C ../synckit conformance-dev CONFORMANCE_URL=http://localhost:<port> CONFORMANCE_TYPE=<type>`.
      The `quota` scenario is skipped unless `CONFORMANCE_ADMIN=<user>:<password>` names an admin (or the
      server is fresh); it writes 600 KB titles.
- [ ] Admin UI: `http://localhost:<port>/admin/` (the first registered user is admin) shows the app's
      types on the Dashboard.
- [ ] Manual: two emulators on the `sync` flavor edit the same data offline, go online, and both
      converge.
- [ ] `synckit.integration` is updated (§7).

## 7. Keeping up with synckit

Each app repo keeps a `synckit.integration` file at its root, recording the synckit state it was last
integrated with:

```bash
make -C ../synckit version > synckit.integration     # version=…, commit=…, date=…
```

Whenever you start work on an app's sync code, or the user says synckit changed:

1. `make -C ../synckit changes SINCE=<commit from synckit.integration>`. It prints:
   - the CHANGELOG lines added since then (including uncommitted ones);
   - the commits;
   - uncommitted synckit files.
2. Apply every entry, oldest first. Mandatory: `[breaking]`, `[protocol]`, `[schema]` and `[android]`
   entries, and each **App migration:** block. `[added]` entries are opportunities, not obligations.
3. Rebuild and run §6's checks.
4. Update `synckit.integration` with `make -C ../synckit version > synckit.integration`, and commit it
   with the migration.

If something in the app breaks after a synckit change without a CHANGELOG entry, that is a synckit bug:
report it rather than working around it in the app.

### Snippet for the app's AGENTS.md

```markdown
## Sync (synckit)
This app syncs through synckit, used from the sibling checkout `../synckit` (composite build, mounted at
/synckit in containers). Its integration spec is `docs/synckit-app.md`; the synckit commit it is
integrated with is in `synckit.integration`. Use the `synckit` skill (`/synckit <stage>`) for sync work.
Before changing sync code, run `/synckit update`. Never copy synckit code into this repo or edit
../synckit unless asked: report what synckit is missing instead.
```

## 8. Troubleshooting

| Symptom | Fix |
| --- | --- |
| `synckit not found` at configuration | Clone synckit next to the app, or set `SYNCKIT_DIR`; in Docker, check the `/synckit` volume. |
| Plugin or classpath errors mentioning AGP/Kotlin versions | Align the app's plugin versions with `../synckit/gradle/libs.versions.toml`. |
| `SDK location not found` in a server-only build or image | Don't configure Android modules there; pass `-Psynckit.android=false` if needed. |
| `Timeout waiting to lock journal cache` | A Gradle process in another container (different network) holds the shared cache. Stop it; run Gradle only in toolchain containers (§3). |
| `COPY --from=synckit` fails in the image build | Add `additional_contexts: { synckit: ../synckit }` (Compose 2.17+ / BuildKit). |
| Image build: `synckit-base` not found | `make -C ../synckit docker-base` first. |
| Client gets `426 CLIENT_TOO_OLD` | `SynckitConfig.appSchema` is below the server's oldest upcaster: update the app. |
| Port 8080 already allocated | Another dev server is running: `make dev-down` (synckit) or the app's equivalent. |
