# Stages

Run one stage per session. The usual order for a new app is `spec` → `server` → `android` →
`sharing`, then `update` whenever synckit changes. `status` is safe at any time (read-only).

Every stage except `spec`, `update` and `status` needs the app's spec, `docs/synckit-app.md`. If it is
missing, say so and run `spec` first.

Every stage that changes code:
1. First runs `update` (§7 of `integration.md`) if synckit changed since `synckit.integration`.
2. Writes a plan and waits for the user's approval before editing.
3. Ends with the stage's checks, a "synckit gaps" list (or "none"), an updated `synckit.integration`,
   and a new row in the spec's "Stage log" (stage, date, synckit commit, notes).

---

## `status` (read-only)

Report, without changing anything:
- whether `docs/synckit-app.md` exists, and its Stage log (which stages are done);
- `synckit.integration` vs the current `../synckit` commit;
- the output of `make -s -C ../synckit changes SINCE=<commit>`, summarised: pending App migrations
  (`[breaking]`, `[protocol]`, `[schema]`, `[android]`) and new features;
- whether this skill's `VERSION` matches `../synckit`;
- what is wired: `includeBuild` in the settings files, the `/synckit` mount in compose, server module,
  `syncImplementation` synckit-android, Hilt `SyncGateway` bindings;
- the suggested next stage.

## `spec`: write the app's integration spec

**Goal:** `docs/synckit-app.md` in the app repo, from `app-spec-template.md`. No code changes.

1. Read the app:
   - its synced data (Room entities and DAOs, any existing sync code or protocol module, any existing
     server);
   - its flavors and DI;
   - its AGENTS.md and README.
2. Start from `app-notes.md` if the app is listed there. Its decisions are the user's; don't reopen them.
3. Fill in every section of the template. For each entity, decide using `integration.md` §4.2.
4. Collect choices you could not settle under "Open questions". Present them to the user and fold the
   answers in.
5. Add the AGENTS.md snippet from `integration.md` §7 to the app's AGENTS.md if it is missing.

**Done when:** the user confirmed the spec, and it has no open question blocking `server`.

## `server`: the app's sync server on synckit-server

**Inputs:** the spec, `integration.md` §2–4 and §6, `server-dsl.md`.

1. Wire Gradle (§2) and Docker (§3) for the server build.
2. Write the server module:
   - `Main.kt` with `syncServer(args) { … }` from the spec (entities, rules, hooks, migrations,
     admin UI pages, routes, attachments);
   - app tables as Flyway files.
3. If the app has an existing server: port its app-specific behaviour, and write a one-off migration
   of its data into synckit (accounts, spaces and memberships, records, files). Existing users must
   keep their data and still be able to log in. If that needs synckit support (for example importing
   another password hash format), list it as a gap and stop that part.
4. Compose services and Makefile targets (`server-dev`, `server-test`, `image-server`, `server-up`,
   `conformance`) as in §3–4.
5. Tests for the app's own rules.

**Done when:**
- the server tests pass;
- the image builds and becomes healthy;
- `make -C ../synckit conformance-dev CONFORMANCE_URL=… CONFORMANCE_TYPE=…` passes against it;
- `/admin/` shows the app's types and pages;
- data migration (if any) has been tested on a copy of real or realistic data.

## `android`: the `sync` flavor on synckit-android

**Inputs:** the spec, `integration.md` §2, §3 and §5.

1. Dependencies: `synckit-gateway` for both flavors; `syncImplementation` synckit-android.
2. Database:
   - synckit tables (`SynckitSchema.create` on open);
   - `server_seq` and `space_id` columns with Room migrations;
   - UUIDv7 ids for new rows.
3. Local writes record changes through `Outbox` in the same transaction. If the app has an existing
   outbox mechanism (for example SQLite triggers), propose in the plan whether to replace or adapt it.
4. One `EntityAdapter` per synced type; attachments through `AttachmentStore`.
5. Hilt: `Synckit.init` in the sync flavor; `NoopSyncGateway` in offline. Initialise at app start.
6. Settings screen: in a Compose app, `synckit-android-ui` (`SyncSettingsSection` plus the Spaces, Feeds and
   Devices screens; `integration.md` §5.6). Otherwise draw it on `SyncSettingsController`.
7. If the app has an existing sync flavor: replace it, and make sure existing sync users don't
   re-upload everything as duplicates. Coordinate with the server data migration.
8. Keep the offline manifest check (no INTERNET, no synckit-android).

**Done when:**
- both flavors build and their unit tests pass;
- the offline check passes;
- adapters are tested against an in-memory database;
- a manual two-emulator check against the `server` stage's server converges.

## `sharing`: shared spaces, invites and feeds

**Inputs:** the spec's "Sharing" section, `integration.md` §4.2 and §5.6, `server-dsl.md` (hooks,
`onShare`, admin pages).

Implement what the spec describes:
- **Server side:** `shareable()` types, `onShare` hooks, feed rules, hooks and app tables.
- **Android:** share a space, invite and join by code, the member list, publish and follow feeds, and
  how read-only followed data shows up. `synckit-android-ui`'s `SpacesScreen` and `FeedsScreen` cover the
  generic parts. The app adds its own "share this …" action (moving records into a space) and any feed
  rules.

**Done when:** two users on two devices edit shared data offline, sync, and both see the merged result.
Feeds work as the spec says.

## `update`: keep up with synckit

1. `make -s -C ../synckit changes SINCE=<commit in synckit.integration>`. If there's no
   `synckit.integration`, ask which commit the app was last aligned with.
2. Apply every `[breaking]`, `[protocol]`, `[schema]` and `[android]` entry, and every
   **App migration:** block, oldest first. List the `[added]` entries as opportunities; don't implement
   them unasked.
3. Rebuild, then run the checks of the stages already done (see the spec's Stage log).
4. Update `synckit.integration` and the Stage log.

If something broke without a CHANGELOG entry, report it as a synckit bug (a "gap") instead of patching
around it.
