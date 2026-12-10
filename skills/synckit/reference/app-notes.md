# Known apps: decisions already taken

The user made these decisions while designing synckit (synckit PLAN.md, "Per-app customization" and
"Decisions"). The `spec` stage starts from them. Don't reopen them unless the user asks; anything not
covered here is an open question.

## PriceTracker (`price-tracker-app`)

**Repo facts** (check, they may have changed):
- **Gradle builds:** two separate builds, `android/` (modules `:core:domain`, `:core:data`, `:app`) and
  `server/`. Both include `shared/protocol` (`:protocol`) via `projectDir`.
- **Flavors:** dimension `mode`, `offline` (default) and `sync`. The seam is `SyncGate`
  (`app/src/main/.../SyncHooks.kt`), with `SyncBootstrap` and `SyncSettingsSection` per flavor.
- **Existing sync flavor:**
  - `app/src/sync/...`: `SyncApi` (HttpURLConnection), `SyncEngine`, `SyncWork`, `SyncSettings*`.
  - Outbox: SQLite triggers write to `sync_outbox(seq, tbl, rowId)` (`core/data/.../AppDatabase.kt`,
    `createSyncTriggers()`). Soft deletes are UPDATEs; an `applying` flag stops pulled rows being
    re-queued. State lives in `sync_state`.
- **Existing server** (`server/`):
  - Ktor 3.6, plain JDBC + Hikari + Flyway, a single package.
  - Tables `account`, `session`, `space`, `membership`, `invite`, `row_state` (per-space `seq`, `row_json`)
    and `photo` (BYTEA).
  - PBKDF2-SHA256 password hashes; opaque session tokens.
  - Routes under `/v1`.
  - LWW on `updatedAt`; validation in `Store.validate()` (price, purchase, purchase_line).
  - `price` rows get `recordedBy`/`deviceName` attribution.
  - A product photo is deleted with its product.
- **Synced tables** (`shared/protocol` `TABLES`): `product`, `store`, `price`, `barcode`, `tag`,
  `list`, `item`, `purchase`, `purchase_line`, `alias`, `parser`.
- **Tooling:** `make check-manifests` (offline flavor: no INTERNET, no network code). Docker dev image
  `android-dev`; external Gradle cache volume.

**Shared screens:** `app/src/sync/.../SharingScreens.kt` and `SyncSettings.kt` were the model for
`synckit-android-ui`. The app can replace its `SpacesScreen` and `SyncSettingsSection` with the library's (or keep
them). It keeps `ShareListAction` (moving a list into a household) and its own `FeedsScreen`, which has price-feed rules
(per store and product).

**Decisions:**
- **Type names:** keep the current table names as synckit types (`list`/`item`, not
  `shopping_list`/`shopping_list_item`; `purchase`/`purchase_line` play the "receipt" role), so the
  Android side needs no renames.
- **Immutable:** `price` and `purchase_line` (history).
- **Shareable:** `list` and `item` (shopping lists and their items).
- **Merges:** `item.checked` uses true-wins (`mergeField<Boolean>`); `item.quantity` uses the incoming
  value (last write).
- **Shared item snapshot:** a shared list item stores `product_name`, `unit`, `last_price` and
  `store_name` next to an optional `product_id`. Members see the snapshot; the owner's app links it to
  the full price history.
- **Price feeds:**
  - Each user chooses who sees their prices: nobody (default), selected users (`members` feed) or
    everyone on the server (`public` feed).
  - Prices are copied into a feed space with that visibility. The user picks per store or per product
    what goes in, and can stop sharing at any time (the server removes the feed's records).
  - Followed prices are read-only and never copied into the follower's data. Edits and deletes by the
    author show up; unfollowing removes them.
- **Matching remote products:** by a shared property (barcode, automatically), or by an explicit link
  stored as a synced `product_link` record (`local_product_id`, `source_user`, `remote_product_id`;
  remote id shown as `<username>_<productId>`) in the user's personal space.
- **Product history:** merges local and remote prices; each entry shows its source ("You" or the
  author's username). Remote entries can't be edited and can be included in or excluded from the
  cheapest-store calculation.
- **Attachments:** receipt photos and product photos.
- **Server extras:** a price index (app table kept current by an `afterWrite("price")` hook) for
  cheapest-store stats, including followed feeds; routes `/stats/cheapest-store`, `/feeds/prices`.
- **Migration:** existing sync users must upgrade without losing data: a one-off migration of the old
  server's data into synckit.
- **Expected synckit gap:** synckit verifies only Argon2id hashes, but existing accounts have
  PBKDF2-SHA256 hashes. Report this as a gap (e.g. accept legacy hashes once, then rehash); don't
  implement it in the app.

**Open question** (from PLAN.md): what happens to a `product_link` when the remote product is deleted
or its author stops sharing it: hide the link, or keep it and show "source unavailable"? Ask the user.

## Garage Manager (`garage-manager`)

**Repo facts** (check, they may have changed):
- A single Gradle build with modules `:core` and `:app`; Kotlin + Room, Hilt.
- No server, no flavors and no sync code yet: add the `offline`/`sync` flavors (PLAN.md Phase 6).
- Docker dev image `android-dev`, mounted at `/workspace`.

**Decisions:**
- **Types:** `vehicle`, `fuel_entry`, `service_entry`, `reminder`, `expense`, `document`.
- **Shared:** vehicles and their entries. Sharing a vehicle moves the vehicle and all its entries into
  the shared space together, with an `onShare("vehicle")` hook calling `moveRecord` on child records,
  so family members see the full history.
- **Merges:** odometer uses highest-value-wins (`mergeJson("odometer", Merges.max)` on the field that
  holds it).
- **Immutable:** `fuel_entry`. Edits create a correction entry instead.
- **Attachments:** invoices, insurance and registration documents, vehicle photos.
- **Server extras:** a next-service calculation (hook + app table); later, reminder push or email. Periodic
  work (recomputing next-service dates, finding due reminders) goes in `jobs { daily(...) / every(...) }`.
- **Screens:** use `synckit-android-ui` (`SyncSettingsSection`, `SpacesScreen`, `DevicesScreen`; feeds only if
  the spec wants them). Add a "Share vehicle" action that moves the vehicle into a space.
- **Reuse test:** Garage Manager must sync and share a vehicle with no code copied from PriceTracker.
  Fix anything missing in synckit (report it as a gap).
