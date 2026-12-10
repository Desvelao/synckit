---
name: synckit
description: Integrate synckit (the shared offline-first sync core) into an app repo, or keep an app up to date with it. Covers the app's sync server built on synckit-server and the Android `sync` flavor on synckit-android. Use when the user runs /synckit <stage> (spec, server, android, sharing, update, status), asks to add sync, port a sync server or sync flavor to synckit, or to apply synckit changes to an app.
---

# synckit integration

You are working in an **app repo** (e.g. price-tracker-app, garage-manager) that uses synckit from its
sibling checkout `../synckit` through a Gradle composite build. Everything you need is in this skill's
folder (next to this file):

| File | Read it for |
| --- | --- |
| `reference/integration.md` | How sharing, Gradle, Docker, the server, the Android flavor, verification, keeping up and troubleshooting work |
| `reference/server-dsl.md` | The `syncServer { }` DSL, configuration variables, admin UI extensions, deployment |
| `reference/stages.md` | What each stage does, its inputs, deliverables and definition of done |
| `reference/app-spec-template.md` | The template for the app's `docs/synckit-app.md` |
| `reference/app-notes.md` | Decisions already taken for known apps (PriceTracker, Garage Manager) |
| `VERSION` | The synckit version and commit this copy of the skill was installed from |

## What to do

1. **Pick the stage.** It is the argument of `/synckit` (e.g. `/synckit server` → `server`); with no
   argument, run `status`. Map a plain-language request to the closest stage and say which you chose.
   Stages: `spec`, `server`, `android`, `sharing`, `update`, `status`.
2. **Read `reference/stages.md` for that stage**, then the parts of `reference/integration.md` (and
   `server-dsl.md`) it names. Read them fully before acting.
3. **Check freshness.** If `../synckit` (or `$SYNCKIT_DIR`) exists, run `make -s -C ../synckit version`
   and compare its commit with this skill's `VERSION`. If they differ, tell the user: "this skill was
   installed from an older synckit; run `make -C ../synckit install-skill`". Then continue with what
   you have.
4. **Run the stage** as `stages.md` describes.

## Rules (always)

- **Never copy synckit code into the app.** Use it through the composite build.
- **Never edit `../synckit`** unless the user explicitly asks. If the app needs something synckit lacks,
  don't work around it in the app. Add it to a **"synckit gaps"** list in your final message:
  - what is missing;
  - why the app needs it;
  - a suggested API.
- **Code-writing stages start with a plan the user approves.**
- **Apply pending synckit changes first:** the `update` procedure, `reference/integration.md` §7.
- **The protocol is `../synckit/synckit-protocol/openapi.yaml`.** Never guess endpoints or fields.
- **The offline flavor stays offline:** `synckit-gateway` only, no `INTERNET` permission, no network code.
- **App-specific decisions live in the app's `docs/synckit-app.md`.** When code and spec disagree,
  ask; don't silently pick one.
- **Every stage that changes the app** ends by updating `synckit.integration`
  (`make -s -C ../synckit version > synckit.integration`) and the spec's "Stage log".
- **The user's repo rules win** (their AGENTS.md, commit policy, Docker-only builds). Don't commit
  unless the user's rules or the user say so.
