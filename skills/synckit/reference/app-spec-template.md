# <App> synckit integration spec

<!-- Lives in the app repo at docs/synckit-app.md. Written by the `spec` stage and confirmed by the user.
     Later stages follow it. Keep it current when decisions change. -->

## App

| | |
| --- | --- |
| App id (`app(id = …)`) | `<app>` |
| Payload schema version | 1 (bump with an upcaster when a field is renamed or removed) |
| Server module / Gradle build | e.g. `server/` (separate Gradle build) |
| Android flavors | `offline` (default, no network) and `sync` |
| Existing sync to migrate | none / describe the existing server, protocol and sync flavor |

## Entities

One row per synced type. Type names are permanent.

| Type | Local table | Shareable | Immutable | Merges | Validation | Attachments | Notes |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `example` | `example` | no | no | per-field LWW | `name` not blank | none | |

- **Children moved on share** (an `onShare` hook): e.g. sharing a `vehicle` moves its `fuel_entry` rows
  (matched by `vehicle_id`).
- **Field renames planned:** none.

## Sharing and feeds

- **Shared spaces:** what users share (lists, vehicles…), with which roles, and how others join
  (username, invite code).
- **Feeds:** what can be published, who chooses what goes in, how followers see it (read-only,
  never copied), and what happens when a source disappears.
- **References into private data:** how shared records refer to records others can't read (e.g. a
  snapshot of fields plus an optional id).

## Server extras

- **App tables** (Flyway, `db/<app>`): name, purpose, which hook keeps them current.
- **Hooks:** `beforeWrite`, `afterWrite`, `onShare`, per type.
- **Admin UI:** title; table pages (id, title, columns, actions); script pages; links.
- **App routes:** public and authenticated routes outside `/api`; `adminRoutes`.
- **Attachments:** allowed types and size limit.
- **Configuration:** sign-up mode, anonymous feeds, quotas, `PUBLIC_URL`.

## Android extras

- **Write path:** where `Outbox.record` is called (repositories, DAOs, triggers).
- **Settings screen:** where it lives and what it shows.
- **First sync:** behaviour for existing offline installs, and for installs migrating from an old sync
  flavor.

## Migration from existing sync (if any)

- **Data:** what moves where (accounts, spaces, records, files).
- **Passwords and sessions:** how existing users keep logging in.
- **Clients:** how already-syncing installs switch without duplicates.

## Open questions

- [ ] …

## Stage log

| Stage | Date | synckit commit | Notes |
| --- | --- | --- | --- |
